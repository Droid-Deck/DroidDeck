#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""Fail when any supplied AArch64 ELF/PE module contains ARM LSE atomics.

Usage:
  python3 tools/bionic-runtime/check_armv8_a.py --objdump llvm-objdump \
      path/to/files/lib/wine/aarch64-unix \
      path/to/files/lib/wine/aarch64-windows \
      path/to/files/lib/wine/aarch64-unix/libwow64fex.so
"""
from __future__ import annotations

import argparse
import re
import subprocess
import sys
from pathlib import Path
from typing import Iterable

# LSE atomic mnemonics and their acquire/release / size aliases:
# CAS, CASP, SWP, LD{ADD,CLR,EOR,SET,SMAX,SMIN,UMAX,UMIN},
# and ST aliases of the same RMW families.
LSE_MNEMONIC = re.compile(
    r"^(?:cas|casp|swp|ld(?:add|clr|eor|set|smax|smin|umax|umin)|"
    r"st(?:add|clr|eor|set|smax|smin|umax|umin))[a-z0-9]*$",
    re.IGNORECASE,
)

# llvm-objdump normally prints one 32-bit word before the mnemonic for AArch64.
# Accept byte-oriented output too, while avoiding address/label lines.
DISASSEMBLY_LINE = re.compile(
    r"^\s*([0-9a-f]+):\s+(?:[0-9a-f]{2,8}\s+)+([a-z][a-z0-9.]*)\b",
    re.IGNORECASE,
)


def parse_lse_instructions(disassembly: str) -> list[tuple[int, str]]:
    """Return (line number, mnemonic) for LSE atomic instructions."""
    found: list[tuple[int, str]] = []
    for line_number, line in enumerate(disassembly.splitlines(), 1):
        match = DISASSEMBLY_LINE.match(line)
        if match and LSE_MNEMONIC.fullmatch(match.group(2)):
            found.append((line_number, match.group(2).lower()))
    return found


def is_binary(path: Path) -> bool:
    try:
        with path.open("rb") as stream:
            magic = stream.read(4)
    except OSError:
        return False
    return magic.startswith(b"\x7fELF") or magic[:2] == b"MZ"


def modules_from(paths: Iterable[Path]) -> list[Path]:
    modules: list[Path] = []
    seen: set[Path] = set()
    for supplied in paths:
        if supplied.is_dir():
            candidates = sorted(p for p in supplied.rglob("*") if p.is_file())
        elif supplied.is_file():
            candidates = [supplied]
        else:
            raise FileNotFoundError(f"input does not exist: {supplied}")
        for candidate in candidates:
            resolved = candidate.resolve()
            if resolved not in seen and is_binary(candidate):
                seen.add(resolved)
                modules.append(candidate)
    if not modules:
        raise ValueError("no ELF or PE modules found in the supplied paths")
    return modules


def run_objdump(objdump: str, module: Path) -> tuple[str, str]:
    header = subprocess.run(
        [objdump, "-f", str(module)], check=False, capture_output=True, text=True
    )
    if header.returncode:
        raise RuntimeError(f"{objdump} -f {module} failed: {header.stderr.strip()}")
    architecture = header.stdout.lower()
    if not any(token in architecture for token in ("aarch64", "arm64")):
        raise RuntimeError(f"{module}: not identified as an AArch64/ARM64 module")
    result = subprocess.run(
        [objdump, "-d", str(module)], check=False, capture_output=True, text=True
    )
    if result.returncode:
        raise RuntimeError(f"{objdump} -d {module} failed: {result.stderr.strip()}")
    return architecture, result.stdout


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--objdump", default="llvm-objdump", help="LLVM or GNU objdump executable")
    parser.add_argument("paths", nargs="+", type=Path, help="AArch64 module files or directories")
    args = parser.parse_args(argv)

    try:
        modules = modules_from(args.paths)
        failures: list[tuple[Path, int, str]] = []
        for module in modules:
            _, disassembly = run_objdump(args.objdump, module)
            failures.extend((module, line, mnemonic)
                            for line, mnemonic in parse_lse_instructions(disassembly))
    except (FileNotFoundError, OSError, RuntimeError, ValueError) as error:
        print(f"armv8.0-check: error: {error}", file=sys.stderr)
        return 2

    if failures:
        for module, line, mnemonic in failures:
            print(f"{module}: disassembly line {line}: forbidden {mnemonic}")
        print(f"armv8.0-check: FAILED ({len(failures)} LSE instruction(s))", file=sys.stderr)
        return 1

    print(f"armv8.0-check: PASS ({len(modules)} AArch64 module(s), no LSE atomics found)")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
