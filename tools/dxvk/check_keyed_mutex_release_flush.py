#!/usr/bin/env python3
import argparse
from pathlib import Path
import re
import sys


def function(text, signature):
    start = text.index(signature)
    opening = text.index('{', start)
    stripped = re.sub(r'//[^\n]*|/\*.*?\*/|"(?:\\.|[^"\\])*"|\'(?:\\.|[^\'\\])*\'',
                      lambda m: ' ' * len(m.group()), text, flags=re.S)
    depth = 0
    for index in range(opening, len(stripped)):
        depth += (stripped[index] == '{') - (stripped[index] == '}')
        if depth == 0:
            return stripped[start:index + 1]
    raise ValueError('Unterminated source function: ' + signature)


def check(text):
    body = function(text, 'D3D11DXGIKeyedMutex::ReleaseSync(')
    lock = body.find('LockContext()')
    flush = re.search(r'context->ExecuteFlush\(\s*GpuFlushType::ExplicitFlush\s*,\s*nullptr\s*,\s*true\s*\)', body)
    wait = body.find('WaitForResource(')
    release = body.find('ReleaseSync(Key)')
    if lock < 0 or not flush or wait < 0 or release < 0:
        return 'ReleaseSync does not flush pending work before waiting for the shared image'
    if not lock < flush.start() < wait < release:
        return 'ReleaseSync flushes out of order'
    return None


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('source', type=Path)
    error = check(parser.parse_args().source.read_text())
    if error:
        print('FAIL: ' + error, file=sys.stderr)
        return 1
    print('PASS')
    return 0


if __name__ == '__main__':
    sys.exit(main())
