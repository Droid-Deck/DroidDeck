#!/usr/bin/env python3
"""Check that DXVK creates a device on Turnip Adreno 6xx and keeps 8/16-bit storage elsewhere."""
import argparse
from pathlib import Path
import re
import sys

ADRENO_6XX_MISSING = ('storageBuffer8BitAccess', 'storageBuffer16BitAccess')
ENTRY = re.compile(r'ENABLE_(?:FEATURE|EXT_FEATURE)\(\s*[\w.]+\s*,\s*(\w+)\s*,\s*(true|false)\s*\)')


def required(source):
    entries = {}
    for name, flag in ENTRY.findall(source):
        entries.setdefault(name, []).append(flag == 'true')
    return entries


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('source', type=Path, help='src/dxvk/dxvk_device_info.cpp')
    args = parser.parse_args()
    entries = required(args.source.read_text())
    failures = []
    for name in ADRENO_6XX_MISSING:
        if name not in entries:
            failures.append(f'FAIL {name} is not listed, so no driver gets it enabled')
        elif any(entries[name]):
            failures.append(f'FAIL {name} is required, so Turnip Adreno 6xx cannot create a device')
    for failure in failures:
        print(failure, file=sys.stderr)
    if failures:
        return 1
    print('PASS 8-bit and 16-bit storage buffer access are optional and still enabled where supported')
    return 0


if __name__ == '__main__':
    sys.exit(main())
