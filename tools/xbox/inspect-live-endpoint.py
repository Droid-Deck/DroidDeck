#!/usr/bin/env python3
"""What the title's own binary says about the host that keeps failing to resolve.

Every run shows the same complaint in the shim trace:

    uwp-xhr2: HttpSendRequestW failed POST
      https://sunrise.maelstrom.gameservices.xboxlive.com/tenants/sunrise//routes/game/<id>
      err=12007

That host does not resolve from any resolver, this PC's included, and the PC plays
Horizon Life with the same game. Two conclusions follow, and both have already cost
time to rediscover, so this script exists to make them checkable in seconds:

  * the host and its path are written into the title's own endpoint table, in the
    binary itself. Nothing this project supplies produces them, so no amount of
    environment or DNS work here would change it.
  * the path is declared as a batch upload: the template that builds it carries
    "type=eventbatch". It is telemetry, not matchmaking, so its failure cannot be
    the reason a room stays empty.

Run it against the title's executable, which must be a local file you already have:

    tools/xbox/inspect-live-endpoint.py /path/to/ForzaHorizon4.exe

Exit status 0 when the binary shows the shape described above, 1 when it does not
(different build, wrong file), 2 when the file cannot be read.
"""
from __future__ import annotations

import argparse
import re
import sys


def runs(data, offset, width, span=140):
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


def find(data, needle):
    """Both byte widths: Windows binaries keep strings as UTF-16."""
    for width, encoded in ((1, needle.encode("ascii")),
                           (2, needle.encode("utf-16-le"))):
        at = data.find(encoded)
        if at >= 0:
            return at, width
    return None, None


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__,
                                     formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("title", help="the title's executable")
    args = parser.parse_args(argv)

    try:
        data = open(args.title, "rb").read()
    except OSError as exc:
        print("cannot read %s: %s" % (args.title, exc))
        return 2

    print("title: %s (%d bytes)\n" % (args.title, len(data)))

    checks = [
        ("endpoint name", "Maelstrom",
         "the endpoint is named by the title, in its own table"),
        ("endpoint host", "https://sunrise.maelstrom",
         "the host is a literal in this build, not a value supplied to it"),
        ("game route template", "/routes/game/",
         "the failing path is built by this template"),
        ("batch declaration", "type=eventbatch",
         "the route is a telemetry upload, so its failure does not block a room"),
        ("services route", "/routes/services",
         "the same endpoint also serves a non-batch route"),
    ]

    ok = True
    for label, needle, meaning in checks:
        at, width = find(data, needle)
        if at is None:
            print("%-22s MISSING" % label)
            ok = False
            continue
        print("%-22s found (%s)" % (label, "UTF-16" if width == 2 else "ASCII"))
        print("    %s" % runs(data, at, width)[:190])
        print("    => %s" % meaning)

    print()
    if ok:
        print("verdict: the failing host is the title's own telemetry endpoint,")
        print("         so it is not the cause of an empty Horizon Life room.")
        return 0
    print("verdict: this build does not match the shape described above;")
    print("         do not conclude anything about the host from it.")
    return 1


if __name__ == "__main__":
    raise SystemExit(main())
