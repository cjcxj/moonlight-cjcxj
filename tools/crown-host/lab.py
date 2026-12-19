"""Disposable loopback Sunshine and encrypted snapshot receiver for Crown instrumentation."""
import argparse
import hashlib
import http.client
import json
import re
import secrets
import select
import shutil
import socket
import socketserver
import subprocess
import tempfile
import threading
import time
import uuid
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from statistics import median
from urllib.parse import unquote
from xml.etree import ElementTree

import psutil

APP = 'com.limelight.crown_host_test'
SUITE = 'com.limelight.binding.input.advance_setting.element.'
DEVICE = 'emulator-5574'
BASE = 49389
SERVICE = 49732
LOOPBACK = '127.0.0.1'
BACKEND = '127.0.0.2'


class TcpRelay(socketserver.BaseRequestHandler):
    """Forward stream setup traffic only while the test network is up."""
    def handle(self):
        if self.server.offline.is_set():
            return
        port = self.server.server_address[1]
        with socket.create_connection((BACKEND, port), timeout=5) as peer:
            self.request.settimeout(10)
            peer.settimeout(10)
            sockets = {peer: self.request, self.request: peer}
            while True:
                readable, _, _ = select.select(list(sockets), [], [], 30)
                if not readable:
                    return
                for source in readable:
                    data = source.recv(65536)
                    if self.server.offline.is_set() or not data:
                        return
                    sockets[source].sendall(data)


def relay_udp(sock, relay):
    # One client per isolated host. Preserve all ENet and RTP datagrams verbatim.
    client = None
    target = (BACKEND, sock.getsockname()[1])
    sock.settimeout(.25)
    while not relay.stopping.is_set():
        try:
            data, sender = sock.recvfrom(65535)
            if relay.offline.is_set():
                relay.dropped[target[1]] += 1
                client = None
                continue
            if sender == target:
                if client:
                    sock.sendto(data, client)
            elif sender[0] == LOOPBACK:
                client = sender
                sock.sendto(data, target)
        except (socket.timeout, ConnectionResetError):
            continue


class LoopbackRelay:
    def __init__(self):
        self.stopping = threading.Event()
        self.offline = threading.Event()
        self.dropped = {}
        self.tcp = []
        self.udp = []

    def start(self):
        for port in (BASE-5, BASE, BASE+21):
            listener = socketserver.ThreadingTCPServer((LOOPBACK, port), TcpRelay)
            listener.daemon_threads = True
            listener.offline = self.offline
            self.tcp.append(listener)
            threading.Thread(target=listener.serve_forever, daemon=True).start()
        for port in (BASE+9, BASE+10, BASE+11):
            sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
            sock.bind((LOOPBACK, port))
            self.dropped[port] = 0
            worker = threading.Thread(target=relay_udp, args=(sock, self), daemon=True)
            self.udp.append((sock, worker))
            worker.start()

    def close(self):
        self.stopping.set()
        for listener in self.tcp:
            listener.shutdown()
            listener.server_close()
        for sock, worker in self.udp:
            worker.join(timeout=2)
            sock.close()


def adb(*args, timeout=45):
    return subprocess.check_output(['adb', '-s', DEVICE, *args], timeout=timeout).decode('utf-8', 'replace').strip()


def instrument(method, **kwargs):
    start = adb('shell', 'date', '+%s.%3N')
    args = ['shell', 'am', 'instrument', '-w', '-e', 'class', SUITE + method]
    for key, value in kwargs.items():
        args.extend(['-e', key, value])
    try:
        result = adb(*args, APP + '.test/androidx.test.runner.AndroidJUnitRunner', timeout=180)
    except subprocess.SubprocessError:
        raise RuntimeError(method + ' instrumentation interrupted') from None
    logs = adb('logcat', '-d', '-v', 'brief', '-T', start, 'CrownHostTest:I', '*:S')
    print('\n'.join(l for l in logs.splitlines() if 'CrownHostTest' in l))
    print(result[:2000].replace('\r', ''), flush=True)
    if 'OK (1 test)' not in result:
        raise RuntimeError(method + ' failed')
    if method.endswith('AcrossDisconnect'):
        pid = re.search(r'CrownHostTest\(\s*(\d+)\): phase=profile', logs)[1]
        verify_disconnect(pid, start)


def verify_disconnect(pid, start):
    logs = adb('logcat', '-d', '--pid=' + pid, '-T', start, '-v', 'brief',
               'WindowManager:W', 'moonlight-common-c:I', 'com.limelight.LimeLog:E', 'CrownHostTest:I', '*:S')
    if 'RTSP SO_OOBINLINE failed' in logs or 'Rejecting partial encrypted RTSP' in logs:
        raise AssertionError('RTSP socket or frame integrity failure')
    if 'WindowLeaked' in logs:
        raise AssertionError('The disconnected activity leaked a window')
    video = re.findall(r'Received first video packet after \d+ ms', logs)
    frames = logs.split('firstFrameDelivered=true')
    if len(video) != 2 or len(frames) != 3:
        raise AssertionError('Expected two actual streams and two rendered first frames')
    # Both receive loops time out at 10 s. Either can notify Game first.
    code = re.findall(r'Connection terminated: (-?\d+)', frames[1])
    causes = {'-1': 'Control stream received unexpected disconnect event',
              '-100': 'Terminating connection due to lack of video traffic'}
    if len(code) != 1 or code[0] not in causes or causes[code[0]] not in frames[1]:
        raise AssertionError('Missing native disconnect and matching Game error between streams: ' + str(code))
    print('Native:', video, causes[code[0]], 'Game error', code[0], 'WindowLeaked=0')


class Sunshine:
    def __init__(self, root, installation, client, address=BACKEND, memory_host=None):
        self.root = root
        self.address = address
        self.process = None
        self.uuid = str(uuid.uuid4())
        self.memory_host = memory_host
        binary = memory_host or (installation / 'sunshine.exe')
        shutil.copy2(binary, root / 'sunshine.exe')
        if memory_host:
            image = (root / 'sunshine.exe').read_bytes()
            if b'CROWN_MEMORY_KEYBOARD_V2 enabled=' not in image:
                raise ValueError('Expected a Crown memory host with repeat tracing (V2)')
            print('Memory host SHA256', hashlib.sha256(image).hexdigest())
        if (installation / 'zlib1.dll').exists():
            shutil.copy2(installation / 'zlib1.dll', root)
        shutil.copytree(installation / 'assets', root / 'assets')
        (root / 'config').mkdir()
        devices = [] if not client else [dict(name='CrownTest', uuid=str(uuid.uuid4()), cert=client+'\n', enabled=True)]
        (root / 'state.json').write_text(json.dumps({'root': {'uniqueid': self.uuid, 'named_devices': devices}}))
        (root / 'auth.json').write_text(json.dumps({'username': 'lab', 'salt': secrets.token_hex(16),
                                                   'password': secrets.token_hex(32)}))
        (root / 'apps.json').write_text(json.dumps({'env': {}, 'apps': [{'name': 'Desktop'}]}))
        options = dict(port=BASE, bind_address=address, sunshine_name='CrownLab',
                       min_log_level='debug', system_tray='disabled', upnp='disabled',
                       keyboard='enabled' if memory_host else 'disabled',
                       mouse='disabled', controller='disabled',
                       stream_audio='disabled', install_steam_audio_drivers='disabled',
                       dd_configuration_option='disabled', encoder='software',
                       file_state=root/'state.json', file_apps=root/'apps.json',
                       cert=root/'host.crt', pkey=root/'host.key', credentials_file=root/'auth.json',
                       log_path=root/'sunshine.log')
        (root / 'lab.conf').write_text(''.join(f'{k} = {str(v).replace(chr(92), "/")}\n' for k, v in options.items()))

    @property
    def log(self):
        path = self.root / 'sunshine.log'
        return path.read_text(encoding='utf-8', errors='replace') if path.exists() else ''

    def start(self):
        if (self.root/'sunshine.log').exists():
            (self.root/'sunshine.log').unlink()
        with (self.root/'console.log').open('wb') as out:
            self.process = subprocess.Popen([self.root/'sunshine.exe', self.root/'lab.conf'],
                                            cwd=self.root, stdout=out, stderr=subprocess.STDOUT)
        limit = time.monotonic() + 25
        while time.monotonic() < limit and self.process.poll() is None:
            try:
                conn = http.client.HTTPConnection(self.address, BASE, timeout=1)
                conn.request('GET', '/serverinfo?uniqueid=0123456789abcdef')
                info = ElementTree.fromstring(conn.getresponse().read())
                if info.findtext('uniqueid') != self.uuid:
                    raise RuntimeError('Unexpected test server identity')
                if self.memory_host:
                    marker = 'CROWN_MEMORY_KEYBOARD_V2 enabled=1 repeatMs=500 hz=24.9'
                    if not any(line.endswith(marker) for line in self.log.splitlines()):
                        raise RuntimeError('In-memory keyboard not confirmed by running host')
                    print(marker, flush=True)
                print('Isolated Sunshine', info.findtext('hostname'), info.findtext('appversion'),
                      'pid', self.process.pid, 'port', BASE, flush=True)
                return
            except OSError:
                time.sleep(.25)
            finally:
                conn.close()
        raise RuntimeError('Sunshine startup failed')

    def stop(self):
        if self.process and self.process.poll() is None:
            self.process.terminate()
            self.process.wait(timeout=10)

    def events(self):
        # Sunshine logs decrypted input before applying its OS injection policy.
        packets = re.findall(r'keyAction \[(\w+)\]\s+keyCode \[(\w+)\]', self.log)
        events = []
        for action, code in packets:
            vk = int(code, 16) & 255
            if vk in (65, 81, 87):
                events.append(chr(vk) + {3: '+', 4: '-'}[int(action, 16)])
        return events

    def check_keyboard(self, phase):
        # Wait for the three-finger hold's own timer, excluding the earlier shared A.
        # After the new taps, the fresh W timer must retire without emitting a key.
        deadline = time.monotonic() + 3
        while True:
            log = self.log
            trace = memory_events(log)
            if phase == 'cut':
                ready = (any(line.startswith('CROWN_STATE packet pressed=2 ') for line in trace)
                         and all(line.startswith('CROWN_REPEAT 65 ') for line in trace[-2:]))
            elif phase == 'done':
                ready = 'CROWN_IDLE 87' in trace
            else:
                ready = True
            if ready or time.monotonic() >= deadline:
                break
            time.sleep(.02)
        if phase == 'done' and ready:
            # Observe another complete default delay after the new W timer retired.
            time.sleep(.55)
            log = self.log
            trace = memory_events(log)
        if self.process.poll() is not None:
            raise AssertionError('Memory host exited')
        if 'CROWN_UNEXPECTED_UNICODE' in log:
            raise AssertionError('Unexpected text input')
        repeats = check_memory_trace(phase, trace)
        snapshot = next(line for line in reversed(trace) if line.startswith('CROWN_STATE '))
        print('Live keyboard pid', self.process.pid, phase, snapshot, f'threeFingerRepeats={len(repeats)}', flush=True)
        if phase == 'cut':
            self.pre_cut = trace
            self.pre_cut_count = len(repeats)
            print('Before cut, A repeat times (ms)', repeats, flush=True)
        if phase == 'restore':
            if trace[:len(self.pre_cut)] != self.pre_cut or len(repeats) <= self.pre_cut_count:
                raise AssertionError('No continued timer activity between cut and cancellation')
            self.reset_trace = trace
            print(f'Median A repeat interval {median(b - a for a, b in zip(repeats, repeats[1:]))} ms')
            print(f'Last A repeat at {repeats[-1]} ms. Live reset trace:', *trace[-5:], sep='\n', flush=True)
        if phase in ('clean', 'done') and trace[:len(self.reset_trace)] != self.reset_trace:
            raise AssertionError('Lost repeat history across reconnect')
        if phase == 'done':
            print('In-process events through reconnect:', *trace, sep='\n', flush=True)

    def replay_keyboard(self, executable):
        # Mirror the decrypted keyboard packets and the real session reset in log order.
        # The stock host suppresses OS input. The separate C++ probe runs with a recording sink.
        packet = (r'keyAction \[(\w+)\]\s+keyCode \[(\w+)\]\s+'
                  r'modifiers \[(\w+)\]\s+flags \[(\w+)\]')
        records = []
        for match in re.finditer(packet + r'|Resetting Input\.\.\.', self.log):
            if match[1] is None:
                records.append('0 0 0 0')
            else:
                action, code, mods, flags = (int(value, 16) for value in match.groups())
                records.append(f'{action} {code & 255} {mods} {flags}')
        if len(records) != len(self.events()) + 1:
            raise AssertionError('Expected all decrypted packets and exactly one reset')
        output = subprocess.check_output([str(executable.resolve())], input='\n'.join(records) + '\n',
                                         text=True, timeout=5).split()
        print('Sunshine source replay, recording sink:', *output, flush=True)
        if (output[:5] != [*HELD, 'reset'] or sorted(output[5:7]) != ['A-', 'W-'] or
                output[7:] != ['idle', *STEPS['done'], 'idle']):
            raise AssertionError('Incorrect key state after Sunshine reset or reconnect')


STEPS = {'first': ['A+'], 'partial': ['A+'], 'released': ['A+', 'A-'],
         'cut': ['A+', 'A-', 'W+'], 'clean': [], 'done': ['A+', 'A-', 'W+', 'W-']}
HELD = ['A+', 'A-', 'W+', 'A+']
NETWORK_STEPS = {**{k: STEPS[k] for k in ('first', 'partial', 'released')},
                 'cut': HELD, 'restore': HELD, 'clean': [], 'done': STEPS['done']}


def memory_events(log):
    return re.findall(r'CROWN_(?:STATE|EMIT|REPEAT|IDLE|CANCEL) [^\r\n]+(?=\r?\n)', log)


def check_memory_trace(phase, trace):
    # The first normal A release is already in the counters when the network goes down.
    # Validate the entire history so an extra up, a lost owner or a stale Q cannot be hidden.
    expected = []
    held = set()
    ups = {'A': 0, 'W': 0}

    def state(label):
        expected.append(f'CROWN_STATE {label} pressed={len(held)} sink={len(held)} '
                        f'A={int("A" in held)} W={int("W" in held)} Aup={ups["A"]} Wup={ups["W"]} invalid=0')

    def packet(event):
        key, action = event
        if action == '+':
            held.add(key)
        else:
            held.remove(key)
            ups[key] += 1
        expected.append(f'CROWN_EMIT {ord(key)} {"down" if action == "+" else "up"}')
        state('packet')

    def a_repeats():
        times = []
        for line in trace[len(expected):]:
            match = re.fullmatch(r'CROWN_REPEAT 65 elapsedMs=(\d+)', line)
            if not match:
                break
            elapsed = int(match[1])
            if elapsed < 500 or (times and elapsed <= times[-1]):
                raise AssertionError(f'Unexpected A repeat time {elapsed} ms')
            times.append(elapsed)
            expected.append(line)
        return times

    reset = phase in ('restore', 'clean', 'done')
    repeats = []
    packet('A+')
    a_repeats()
    if phase not in ('first', 'partial'):
        packet('A-')
        # The next scheduled callback can observe the normal release and exit.
        if len(trace) > len(expected) and trace[len(expected)] == 'CROWN_IDLE 65':
            expected.append('CROWN_IDLE 65')
    if phase == 'cut' or reset:
        packet('W+')
        packet('A+')
        repeats = a_repeats()
        if len(repeats) < 2:
            raise AssertionError('Missing automatic A repeats while both keys are down')
        # Allow for Windows timer jitter. Use the median across the outage so a
        # single scheduling stall does not obscure a change in the repeat rate.
        if repeats[0] > 750:
            raise AssertionError(f'First repeat too late: {repeats[0]} ms')
        if reset:
            interval = median(b - a for a, b in zip(repeats, repeats[1:]))
            if not 39 <= interval <= 60:
                raise AssertionError(f'Unexpected repeat interval: {interval} ms')
    if reset:
        expected.append('CROWN_CANCEL removed=1')
        state('reset_begin')
        start = len(expected)
        # Sunshine iterates an unordered_map. Both releases must occur inside the reset.
        if sorted(trace[start:start + 2]) != ['CROWN_EMIT 65 up', 'CROWN_EMIT 87 up']:
            raise AssertionError(f'Expected one A-up and one W-up during reset, got {trace[start:]}')
        expected.extend(trace[start:start + 2])
        for key in held:
            ups[key] += 1
        held.clear()
        state('reset_end')
    if phase == 'done':
        for event in STEPS['done']:
            packet(event)
        expected.append('CROWN_IDLE 87')
    if trace != expected:
        first = next((i for i, (a, b) in enumerate(zip(trace, expected)) if a != b), min(len(trace), len(expected)))
        raise AssertionError(f'{phase} event {first}: got {trace[first:first+3]}, expected {expected[first:first+3]}')
    return repeats


def transitions(events):
    # Retries of A-up can arrive after W-down. Track each key independently,
    # keeping the original order of transitions, including any unmatched up.
    last, edges = {}, []
    for event in events:
        key = event[0]
        previous, count = last.get(key, (None, 0))
        if previous != event:
            edges.append(event)
            count = 0
        if count >= 3:
            raise AssertionError('More than two retries for ' + event)
        last[key] = event, count + 1
    return edges


class Lab(ThreadingHTTPServer):
    def __init__(self, host, relay=None, probe=None):
        self.host = host
        self.probe = probe
        self.relay = relay
        self.steps = NETWORK_STEPS if relay else STEPS
        self.before_cut = []
        self.checked = []
        self.first_packets = None
        self.cut_time = None
        self.files = {}
        self.reads = set()
        self.uploads = 0
        self.lock = threading.Lock()
        super().__init__(('127.0.0.1', SERVICE), Request)

    def check(self, phase):
        if phase != list(self.steps)[len(self.checked)]:
            raise ValueError('Unexpected phase ' + phase)
        if self.relay and self.cut_time is not None:
            if self.host.process.poll() is not None or self.host.process.pid != self.pid:
                raise AssertionError('Sunshine did not survive the outage')
            if phase == 'restore':
                deadline = self.cut_time + 19
                while True:
                    tail = self.host.log[self.cut_offset:]
                    if (re.search(r'Resetting Input\.\.\..*Session ended', tail, re.S) and
                            (not self.host.memory_host or 'CROWN_STATE reset_end' in tail)):
                        break
                    if time.monotonic() > deadline:
                        raise AssertionError('No Sunshine session input reset before reconnect')
                    time.sleep(.1)
                if not all(self.relay.dropped[p] for p in (BASE + 9, BASE + 10)):
                    raise AssertionError('Expected video and control packet loss')
                print('Sunshine pid', self.pid, 'Resetting Input... Session ended, drops', self.relay.dropped)
        # A Crown key edge can be retransmitted at 50 and 75 ms. Verify the
        # complete sequence of state transitions and retain raw packet counts.
        if phase == 'clean':
            # Observe beyond the original 30 s macro deadline, even on a fast reconnect.
            elapsed = time.monotonic() - self.cut_time
            if elapsed >= 29:
                raise AssertionError('Reconnected too late to observe the pending macro deadline')
            print('New session ready %.1fs after cut' % elapsed, flush=True)
            time.sleep(max(0, self.cut_time + 31 - time.monotonic()))
            print('Checked new session %.1fs after cut' % (time.monotonic() - self.cut_time), flush=True)
        deadline = time.monotonic() + 4
        time.sleep(.35)
        while True:
            events = self.host.events()
            if self.before_cut:
                if events[:len(self.before_cut)] != self.before_cut:
                    raise AssertionError('Lost Sunshine packet history')
                events = events[len(self.before_cut):]
            edges = transitions(events)
            if edges == self.steps[phase]:
                break
            if time.monotonic() >= deadline:
                raise AssertionError(f'{phase} expected {self.steps[phase]} got {events}')
            time.sleep(.1)
        print('Sunshine', phase, 'raw', events, 'edges', edges, flush=True)
        if self.host.memory_host:
            self.host.check_keyboard(phase)
        if phase == 'first':
            self.first_packets = events
        if phase == 'partial' and events != self.first_packets:
            raise AssertionError('Releasing the first owner generated additional packets')
        if phase == 'cut':
            self.cut_time = time.monotonic()
            if self.relay:
                self.pid = self.host.process.pid
                self.cut_offset = len(self.host.log)
                self.cut_packets = events
                self.relay.offline.set()
                print('Network down, Sunshine still running pid', self.pid, flush=True)
            else:
                self.host.stop()
                print('Closed isolated host during held W, restarting with same identity', flush=True)
                self.host.start()
        if phase == 'restore':
            if events != self.cut_packets:
                raise AssertionError('Extra packets during blackout')
            self.before_cut = events
            self.relay.offline.clear()
            print('Network restored %.1fs after cut' % (time.monotonic() - self.cut_time))
        if phase == 'done' and self.probe:
            self.host.replay_keyboard(self.probe)
        self.checked.append(phase)


class Request(BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def respond(self, data=b'OK', status=200):
        self.send_response(status)
        self.send_header('Content-Length', str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def do_GET(self):
        with self.server.lock:
            if self.path.startswith('/check/'):
                try:
                    self.server.check(self.path.split('/')[-1])
                except Exception as exc:
                    print('Host check failed:', exc, flush=True)
                    return self.respond(b'Failed', 409)
                return self.respond()
            if self.path == '/files':
                items = [dict(name=k, size=len(v), modified=t) for k, (v, t) in self.server.files.items()]
                return self.respond(json.dumps(items).encode())
            name = unquote(self.path.removeprefix('/files/'))
            if not self.path.startswith('/files/') or name not in self.server.files:
                return self.respond(b'', 404)
            data, _ = self.server.files[name]
            if data:
                self.server.reads.add((name, hashlib.sha256(data).digest()))
                print('GET encrypted snapshot', len(data), hashlib.sha256(data).hexdigest()[:16], flush=True)
            self.respond(data)

    def do_PUT(self):
        name = unquote(self.path.removeprefix('/files/'))
        length = int(self.headers.get('Content-Length', '-1'))
        if not self.path.startswith('/files/') or not re.fullmatch(r'[a-zA-Z0-9_.-]+', name) or not 0 <= length <= 16777216:
            return self.respond(b'', 400)
        data = self.rfile.read(length)
        if data:
            envelope = json.loads(data)
            if (envelope.get('format') != 'moonlight-vplus-config-sync-encrypted' or
                    not all(envelope.get(k) for k in ('iv', 'ciphertext', 'tag', 'salt')) or
                    any(s in data for s in (b'CMAC:', b'crownProfiles', b'DCS:'))):
                return self.respond(b'', 422)
            print('PUT encrypted snapshot', len(data), hashlib.sha256(data).hexdigest()[:16], flush=True)
        with self.server.lock:
            if data:
                self.server.uploads += 1
            self.server.files[name] = (data, int(time.time() * 1000))
        self.respond()


def run_sync(lab):
    instrument('CrownNetworkSyncTest#encryptedDirectoryRoundTrip')
    if lab.uploads != 2 or len(lab.files) != 2 or any(
            (k, hashlib.sha256(v).digest()) not in lab.reads for k, (v, _) in lab.files.items()):
        raise RuntimeError('Both encrypted files must be read back byte-for-byte')
    print('PASS two encrypted network snapshots written and fetched')


def run_stream(lab):
    host = lab.host
    host.start()
    # Desktop without custom art uses abs(signed_crc32("Desktop")).
    cert = ''.join(l for l in (host.root/'host.crt').read_text().splitlines() if not l.startswith('-'))
    instrument('CrownLiveStreamTest#sharedKeysAndHeldMacroAcrossDisconnect', uuid=host.uuid,
               appId='958645192', cert=cert, outage='network' if lab.relay else 'restart')
    if lab.checked != list(lab.steps):
        raise RuntimeError('Incomplete host assertions')
    if host.memory_host:
        if host.process.poll() is not None or host.process.pid != lab.pid:
            raise AssertionError('Memory host did not survive both sessions')
        print('PASS live Sunshine pid', lab.pid, 'repeatCancelled=1 staleCallbacks=0 reset A-up=1 W-up=1 pressed=0 sink=0 reconnect=ok')
    print('PASS streaming, disconnect and recovery')


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--sunshine', type=Path, help='Windows Sunshine installation with sunshine.exe and assets/')
    parser.add_argument('--mode', choices=['sync', 'stream', 'both'], default='both')
    parser.add_argument('--network-cut', action='store_true', help='Drop stream traffic while Sunshine stays alive')
    parser.add_argument('--keyboard-probe', type=Path, help='Replay the network cut through a local Sunshine source build')
    parser.add_argument('--memory-host', type=Path, help='Run a Sunshine executable built with sunshine-memory.patch')
    parser.add_argument('--direct', action='store_true', help='Connect directly without a relay')
    parser.add_argument('--fresh', action='store_true', help='Reset only the dedicated com.limelight.crown_host_test app')
    args = parser.parse_args()
    if args.network_cut and args.direct:
        parser.error('Network interruption requires the relay')
    if args.memory_host and (not args.network_cut or args.keyboard_probe or not args.memory_host.is_file()):
        parser.error('Use the patched --memory-host with --network-cut and without the offline probe')
    if args.keyboard_probe and (not args.network_cut or not args.keyboard_probe.is_file()):
        parser.error('Supply the compiled keyboard probe and --network-cut')
    if args.mode == 'sync' and (args.network_cut or args.direct):
        parser.error('Stream options require --mode stream or --mode both')
    ports = {SERVICE}
    if args.mode != 'sync':
        if not args.sunshine or not (args.sunshine/'sunshine.exe').is_file():
            parser.error('Supply --sunshine with the Windows Sunshine installation directory')
        ports.update({BASE-5, BASE, BASE+1, BASE+9, BASE+10, BASE+11, BASE+21})
    if any(c.laddr.port in ports
           for c in psutil.net_connections(kind='inet') if c.status in ('LISTEN', 'NONE')):
        raise RuntimeError('Test ports occupied')
    if adb('shell', 'getprop', 'ro.kernel.qemu') != '1' or adb('shell', 'getprop', 'sys.boot_completed') != '1':
        raise RuntimeError('Booted test emulator required')
    if 'tcp:' + str(SERVICE) in adb('reverse', '--list'):
        raise RuntimeError('Existing reverse mapping')
    if args.fresh and adb('shell', 'pm', 'clear', APP) != 'Success':
        raise RuntimeError('Could not prepare the isolated test application')
    client = ''
    if args.mode != 'sync':
        instrument('CrownLiveStreamTest#prepareIdentity')
        client = adb('exec-out', 'run-as', APP, 'cat', 'files/client.crt')
        if not client.startswith('-----BEGIN CERTIFICATE-----'):
            raise RuntimeError('No test identity')
    with tempfile.TemporaryDirectory(prefix='crown-sunshine-') as tmp:
        host = Sunshine(Path(tmp), args.sunshine, client, LOOPBACK if args.direct else BACKEND,
                        args.memory_host) if client else None
        relay = LoopbackRelay()
        lab = Lab(host, relay if args.network_cut else None, args.keyboard_probe)
        adb('reverse', '--no-rebind', f'tcp:{SERVICE}', f'tcp:{SERVICE}')
        threading.Thread(target=lab.serve_forever, daemon=True).start()
        try:
            if args.mode != 'stream':
                run_sync(lab)
            if host:
                if not args.direct:
                    relay.start()
                run_stream(lab)
        except Exception:
            if host:
                if host.memory_host:
                    print('Last recorded keyboard events:', *memory_events(host.log)[-8:], sep='\n')
                for line in host.log.splitlines():
                    if re.search(r'^key(Action|Code) |(Error:|Warning:|CLIENT CONNECTED|CLIENT DISCONNECTED|Executing \[|Found H.264)', line) and not re.search(r'cert|key=|token|password|https?:', line, re.I):
                        print(line[:180])
            raise
        finally:
            lab.shutdown()
            lab.server_close()
            relay.close()
            with lab.lock:
                if host:
                    host.stop()
            adb('reverse', '--remove', f'tcp:{SERVICE}')


if __name__ == '__main__':
    main()
