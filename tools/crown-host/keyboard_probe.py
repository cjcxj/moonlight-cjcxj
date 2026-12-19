"""Compile Sunshine's keyboard path with an in-memory sink, without injecting desktop input."""
import argparse
import hashlib
from pathlib import Path
import subprocess
import tempfile


def build(source, zig, output):
    code = (source / 'src/input.cpp').read_text(encoding='utf-8')

    def definition(signature):
        start = code.index('  ' + signature)
        end = code.index('\n  }', start) + 4
        return code[start:end] + '\n'

    # Select complete definitions verbatim. Unknown source layouts fail the build.
    signatures = ['key_press_id_t make_kpid(', 'uint16_t vk_from_kpid(',
                  'uint8_t flags_from_kpid(', 'short map_keycode(',
                  'void send_key_and_modifiers(',
                  'void passthrough(std::shared_ptr<input_t> &input, PNV_KEYBOARD_PACKET packet)',
                  'void reset_keyboard_keys()', 'void reset_input_state(',
                  'void reset(std::shared_ptr<input_t> &input)']
    state = code[code.index('  struct key_press_state_t {'):code.index('  static std::array<std::uint8_t, 5> mouse_press')]
    selected = state + ''.join(definition(s) for s in signatures)
    template = Path(__file__).with_name('keyboard_probe.cpp.in').read_text(encoding='utf-8')
    with tempfile.TemporaryDirectory() as tmp:
        cpp = Path(tmp) / 'probe.cpp'
        cpp.write_text(template.replace('// SUNSHINE_INPUT', selected), encoding='utf-8')
        subprocess.run([zig, 'c++', '-std=c++20', '-O1', str(cpp), '-o', str(output.absolute())], check=True)
    print('Compiled Sunshine keyboard functions SHA256', hashlib.sha256(selected.encode()).hexdigest())


if __name__ == '__main__':
    parser = argparse.ArgumentParser()
    parser.add_argument('source', type=Path)
    parser.add_argument('output', type=Path)
    parser.add_argument('--zig', default='zig')
    args = parser.parse_args()
    build(args.source, args.zig, args.output)
