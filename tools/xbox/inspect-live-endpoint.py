#!/usr/bin/env python3
"""Where a hostname sits in a title's own binary, and what it is used for.

On every run the shim trace shows one name failing to resolve, over and over, and it
is easy to spend a session trying to fix it. It is not fixable from here, and this
script exists to establish that in seconds.

The point it establishes is deliberately narrow, and it holds for any name:

  * whether the name is a literal inside the title's own executable, which means no
    environment, resolver or configuration on our side produces it; and
  * what the strings around it declare -- a route template, a content type, an
    endpoint table entry -- which says whether a failure there could affect
    matchmaking at all.

Nothing here knows any address. The name is an argument, so the repository carries
no endpoint, and the surrounding strings are printed as the binary holds them rather
than matched against anything we assert.

    tools/xbox/inspect-live-endpoint.py <title-executable> <hostname>

Exit status is 0 when the name is found as a literal, 1 when it is absent (wrong
build or wrong name), 2 when the file cannot be read.
"""
from __future__ import annotations

import argparse
import re
import sys

# Wide enough to carry a route template and its content type on either side.
SPAN = 150


def printable(data, offset, width, span=SPAN):
    """The printable run around an offset, one character per `width` bytes."""
    chunk = data[max(0, offset - span * width):offset + span * width]
    out = []
    for i in range(0, len(chunk) - width + 1, width):
        c = chunk[i]
        if width == 1:
            out.append(chr(c) if 32 <= c < 127 else " ")
        else:
            out.append(chr(c) if 32 <= c < 127 and chunk[i + 1] == 0 else " ")
    return re.sub(r"\s+", " ", "".join(out)).strip()


def occurrences(data, text):
    """Every offset where `text` appears, as bytes and as UTF-16.

    Windows binaries keep both, and the endpoint tables are usually wide.
    """
    found = []
    for width, encoded in ((1, text.encode("ascii", "replace")),
                           (2, text.encode("utf-16-le", "replace"))):
        start = 0
        while True:
            at = data.find(encoded, start)
            if at < 0:
                break
            found.append((at, width))
            start = at + 1
    return sorted(found)


def main(argv=None):
    parser = argparse.ArgumentParser(
        description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("title", help="the title's executable, a local file")
    parser.add_argument("host", help="the name to look for, never stored in the repo")
    args = parser.parse_args(argv)

    try:
        data = open(args.title, "rb").read()
    except OSError as exc:
        print("cannot read %s: %s" % (args.title, exc))
        return 2

    hits = occurrences(data, args.host)
    print("title: %s (%d bytes)" % (args.title, len(data)))
    print("name:  %s" % args.host)
    print("found: %d occurrence(s)\n" % len(hits))

    if not hits:
        print("verdict: this name is not a literal in this build, so whatever")
        print("         produced it came from somewhere else -- do not conclude")
        print("         anything about the network from it.")
        return 1

    seen = set()
    for offset, width in hits:
        run = printable(data, offset, width)
        if run in seen:
            continue
        seen.add(run)
        print("%-8s %s" % ("UTF-16" if width == 2 else "ASCII", run[:260]))
        print()

    print("verdict: the name is written into the title itself (%d distinct contexts)."
          % len(seen))
    print("         No resolver, environment or configuration on this side supplies it,")
    print("         so read the contexts above for what it is used for before spending")
    print("         time on it.")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
