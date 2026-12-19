"""Compare emulator TCP reads with and without inline delivery of urgent data."""
from collections import Counter
import os
from pathlib import Path
import socket
import subprocess
import tempfile
import threading
import uuid

from lab import adb, DEVICE


def trial(binary, size, inline, count=500):
    data = bytes(j % 251 + 1 for j in range(size))
    with socket.socket() as server:
        server.bind(('127.0.0.1', 49756))
        server.listen(4)
        server.settimeout(5)

        def send():
            for _ in range(count):
                conn, _ = server.accept()
                with conn:
                    conn.settimeout(4)
                    with conn.makefile('rb') as stream:
                        if stream.read(160) != bytes(160):
                            raise ValueError('Unexpected probe request')
                    conn.sendall(data)
                    conn.shutdown(socket.SHUT_RDWR)

        worker = threading.Thread(target=send, daemon=True)
        worker.start()
        result = adb('shell', binary, str(count), str(inline), str(size))
        worker.join(5)
        rows = [tuple(map(int, line.split())) for line in result.splitlines() if line.strip()]
        if worker.is_alive() or len(rows) != count:
            raise RuntimeError('Incomplete TCP run')
        print('inline', inline, 'sent', size, 'last byte', data[-1],
              'received (length, OOB byte)', Counter(rows), flush=True)
        return sum(n != size for n, _ in rows)


def main():
    if adb('shell', 'getprop', 'ro.kernel.qemu') != '1':
        raise RuntimeError('Requires the dedicated emulator')
    ndk = Path(os.environ['ANDROID_HOME']) / 'ndk/28.2.13676358/toolchains/llvm/prebuilt/windows-x86_64/bin'
    remote = '/data/local/tmp/crown-tcp-' + uuid.uuid4().hex
    with tempfile.TemporaryDirectory() as tmp:
        binary = Path(tmp) / 'probe'
        subprocess.run([ndk / 'x86_64-linux-android30-clang.cmd', Path(__file__).with_suffix('.c'),
                        '-o', binary], check=True)
        subprocess.run(['adb', '-s', DEVICE, 'push', binary, remote], check=True)
        try:
            adb('shell', 'chmod', '700', remote)
            misses = [0, 0]
            for size in (52, 155, 368):
                for inline in (0, 1):
                    misses[inline] += trial(remote, size, inline)
            print('Short reads per 1500 responses, default / inline:', *misses)
            if misses[1]:
                raise RuntimeError('Incomplete response with inline urgent data')
        finally:
            adb('shell', 'rm', '-f', remote)


if __name__ == '__main__':
    main()
