"""Check a completed live V2 run and exercise failure cases against its captured events."""
import re
import sys
from pathlib import Path

from lab import check_memory_trace


def verify(log):
    if 'CROWN_MEMORY_KEYBOARD_V2 enabled=1 repeatMs=500 hz=24.9' not in log:
        raise AssertionError('Missing default repeat configuration')
    if 'PASS streaming, disconnect and recovery' not in log or 'result=PASS stages=7' not in log:
        raise AssertionError('Incomplete live test')
    records = log.split('In-process events through reconnect:\n', 1)[1].splitlines()
    trace = []
    for line in records:
        if not line.startswith('CROWN_'):
            break
        trace.append(line)
    repeats = check_memory_trace('done', trace)
    phases = re.findall(r'^Live keyboard pid (\d+) (\w+) .* threeFingerRepeats=(\d+)$', log, re.M)
    if len({pid for pid, _, _ in phases}) != 1 or [step for _, step, _ in phases] != [
            'first', 'partial', 'released', 'cut', 'restore', 'clean', 'done']:
        raise AssertionError('Missing checkpoints or a change of host PID')
    counts = [int(count) for _, _, count in phases]
    if not 2 <= counts[3] < len(repeats) or counts[4:] != [len(repeats)] * 3:
        raise AssertionError('Unexpected repeat counts across the cut and reconnect')
    print(f'PID {phases[0][0]}: {counts[3]} A repeats before cut, {len(repeats)} before reset, 0 stale callbacks')

    cancel = trace.index('CROWN_CANCEL removed=1')
    start = cancel - len(repeats)
    end = next(i for i, line in enumerate(trace) if line.startswith('CROWN_STATE reset_end '))
    up = trace.index('CROWN_EMIT 65 up', cancel)
    cases = {
        'no three-finger repeats': (start, cancel, []),
        'wrong repeat key': (start, start + 1, [trace[start].replace('65 ', '87 ')]),
        'ordinary duplicate down': (start, start, ['CROWN_EMIT 65 down']),
        'failed cancellation': (cancel, cancel + 1, ['CROWN_CANCEL removed=0']),
        'missing A release': (up, up + 1, []),
        'duplicate A release': (up, up, [trace[up]]),
        'stuck key table': (end, end + 1, [trace[end].replace('pressed=0', 'pressed=1')]),
        'stale repeat': (end + 1, end + 1, [trace[cancel - 1]]),
        'stale idle callback': (end + 1, end + 1, ['CROWN_IDLE 65']),
        'late macro Q': (end + 1, end + 1, ['CROWN_EMIT 81 down']),
    }
    for name, (first, last, replacement) in cases.items():
        try:
            check_memory_trace('done', trace[:first] + replacement + trace[last:])
        except AssertionError:
            print('Rejected', name)
        else:
            raise AssertionError('Accepted ' + name)


if __name__ == '__main__':
    verify(Path(sys.argv[1]).read_text(encoding='utf-8-sig'))
