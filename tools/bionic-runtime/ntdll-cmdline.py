#!/usr/bin/env python3
"""Keeps the space after the program name in the command line of a program the bionic layer starts without arguments.

Windows launchers leave that space ('"C:\\game.exe" '), and some programs cut their own name off the command line by it:
the Plants vs. Zombies launcher keeps the closing quote without it and hands the game a parameter it refuses. The end of
build_command_line in Wine's dlls/ntdll/unix/env.c always removes the space; here it stays when wargv[1] is NULL. Drop
this step once the layer's ntdll.so keeps the space itself.
"""
import struct
import sys

# x13 is the end of the line, x20 its start, x21 wargv.
OLD = struct.pack(
    "<7I",
    0xEB1401BF,  # cmp   x13, x20
    0x528FFFEA,  # mov   w10, #0x7fff
    0xDA9F93E8,  # csetm x8, hi
    0x8B0805A9,  # add   x9, x13, x8, lsl #1
    0xCB140128,  # sub   x8, x9, x20
    0x7900013F,  # strh  wzr, [x9]
    0xEB88055F,  # cmp   x10, x8, asr #1
)
NEW = struct.pack(
    "<7I",
    0xF94006A8,  # ldr   x8, [x21, #8]
    0x528FFFEA,  # mov   w10, #0x7fff
    0xF100011F,  # cmp   x8, #0
    0xDA9F03E8,  # csetm x8, ne
    0x782879BF,  # strh  wzr, [x13, x8, lsl #1]
    0xCB1401A8,  # sub   x8, x13, x20
    0xEB88055F,  # cmp   x10, x8, asr #1
)


def main(path):
    with open(path, "rb") as f:
        elf = f.read()
    old, new = elf.count(OLD), elf.count(NEW)
    if not old and new == 1:
        print(f"{path}: already keeps the space")
        return
    if old != 1 or new:
        sys.exit(f"{path}: expected the end of build_command_line once, found {old}")
    offset = elf.index(OLD)
    with open(path, "wb") as f:
        f.write(elf.replace(OLD, NEW))
    print(f"{path}: command line without arguments keeps its space (at {offset:#x})")


if __name__ == "__main__":
    main(sys.argv[1])
