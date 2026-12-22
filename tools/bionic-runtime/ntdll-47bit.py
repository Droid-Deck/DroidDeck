#!/usr/bin/env python3
"""Sets the bionic layer ntdll.so's Win64 address limits back to Windows' 47-bit 0x7fffffff0000.

The412Banner/proton-wine's Android virtual.c patch sets address_space_limit, user_space_limit and working_set_limit
to 0x7fffff0000, so GetSystemInfo reports a 512 GB address space and Chromium 148's V8 (Electron 42) aborts before its
first window. Wine's host_addr_space_limit still keeps real mappings inside a 39-bit host. Drop this step once the
layer's ntdll.so reports these limits itself.
"""
import struct
import sys

OLD = struct.pack("<Q", 0x7FFFFF0000)
NEW = struct.pack("<Q", 0x7FFFFFFF0000)
LIMITS = 3


def data_section(elf):
    if elf[:4] != b"\x7fELF" or elf[4] != 2 or elf[5] != 1:
        sys.exit("not a little-endian ELF64 file")
    shoff, = struct.unpack_from("<Q", elf, 0x28)
    shentsize, shnum, shstrndx = struct.unpack_from("<HHH", elf, 0x3A)
    def header(i):
        return struct.unpack_from("<IIQQQQ", elf, shoff + i * shentsize)
    names = header(shstrndx)[4]
    for i in range(shnum):
        name, _, _, _, offset, size = header(i)
        if elf[names + name:elf.index(b"\0", names + name)] == b".data":
            return offset, size
    sys.exit("no .data section")


def main(path):
    elf = bytearray(open(path, "rb").read())
    start, size = data_section(elf)
    def at(value):
        return [o for o in range(start, start + size - 7, 8) if elf[o:o + 8] == value]
    old, new = at(OLD), at(NEW)
    if not old and len(new) >= LIMITS:
        print(f"{path}: already 47-bit")
        return
    if len(old) != LIMITS:
        sys.exit(f"{path}: expected {LIMITS} limits of 0x7fffff0000 in .data, found {len(old)}")
    for o in old:
        elf[o:o + 8] = NEW
    open(path, "wb").write(elf)
    print(f"{path}: Win64 address limits at {', '.join(hex(o) for o in old)} set to 0x7fffffff0000")


if __name__ == "__main__":
    main(sys.argv[1])
