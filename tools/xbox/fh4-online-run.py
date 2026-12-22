#!/usr/bin/env python3
"""Put Forza Horizon 4 into Horizon Life and report whether the room came up.

This is the one entry point for online verification. It replaces the pile of
one-off drivers that each knew a different fragment of the sequence, which is how
runs kept "losing" the menu: one driver pressed start four times, another assumed
the title screen, a third pressed A on whatever the cursor happened to sit on and
opened the exit confirmation instead.

The sequence, which is the only one that has worked:

    1. wake, pin the display awake, and make sure a session with a real window is up
    2. title screen  -> A
    3. welcome panel -> A
    4. back out of the garage (B twice) and let the world load
    5. start until the pause list is on screen
    6. identify the selected tile from screenshot evidence before pressing A
    7. read the screen after a verified Connect to Horizon Life selection; a failed
       join raises a box saying why, and its own network diagnostics are opened on X
    8. start again, and read what PLAYER LIST says

The auto-join sequence was verified in game from the driving HUD: start, right,
A on PLAY ONLINE. Do not change this setup sequence; stop rather than guessing
when the expected screens are not visible.

The run then answers two independent questions and prints both:

  * did the room come up -- read off the pause list, which says NOT AVAILABLE while
    the title is not in a session and lists players once it is;
  * what did the shim tell peers -- read off the uwp-host trace, which records the
    addresses it actually published, plus whether the RTA websocket and the
    name lookups went through.

Either answer alone is misleading. A room that says "not available" while the
published address is a stranger's is a different bug from one that says "not
available" with the right address out.

Runs inside WSL, next to the repo and droiddeckctl. The OCR step calls the Windows
OCR engine through powershell.exe, because that is the only OCR on this machine;
everything else is droiddeckctl and adb.

    tools/xbox/fh4-online-run.py                     # launch, join, report, tidy up
    tools/xbox/fh4-online-run.py --no-launch          # already in game: just join
    tools/xbox/fh4-online-run.py --keep               # leave the session running
    tools/xbox/fh4-online-run.py --out /tmp/fh4-run   # where the screenshots go
    tools/xbox/fh4-online-run.py --expect-dll build/uwp-host.dll

Exit status: 0 when the room came up and the published address is this device's,
1 when it did not, 2 when the run could not be carried out at all.
"""
from __future__ import annotations

import argparse
import json
import os
import re
import shutil
import subprocess
import sys
import tempfile
import time
from pathlib import Path

HERE = Path(__file__).resolve().parent
CTL = HERE.parent / "droiddeckctl"
OCR_PS1 = HERE / "fh4-ocr.ps1"
HIGHLIGHT_PS1 = HERE / "fh4-highlight.ps1"

# The library id of Forza Horizon 4 (Xbox source), not a URL: droiddeckctl takes
# it to pick the right title out of a library that also holds Forza Horizon 6.
GAME = "13788888191970836480"
LAUNCHER = "com.droiddeck.launcher"

# Labels printed by the game. These are screen text, never network endpoints.
TITLE = ("START GAM", "START GEM", "ACCESSIBILITY")
# The first-run/welcome panel's own wording. OCR loses letters here -- a capture of
# it read "WELSOME" -- so the misspellings are listed as well as the label; without
# this the run sat on the panel until its unknown-screen bound expired.
WELCOME = ("CONTINUE", "WELCOME", "WELSOME")
MARKETPLACE_ERROR = ("MARKETPLACE ERROR", "FAILED TO DOWNLOAD REQUIRED MARKETPLACE DATA")
PAUSE = ("HORIZON LIFE", "WORLD MAP", "PLAY ONLINE", "CONNECT TO HORIZON LIFE")
# Enough to know the pause list is on screen after a join. CONNECT TO HORIZON LIFE
# is deliberately not among them: once the room is up that item is gone.
LIST_MARKS = ("HORIZON LIFE", "WORLD MAP", "PLAY ONLINE", "PLAYER LIST")
NOT_IN_SESSION = ("NOT AVAILABLE", "CONNECT TO HORIZON LIFE")
# Free roam, as OCR reads it: the HUD's own words, plus MPH from the speedometer.
# This matters because a direction press in free roam does nothing useful and, when
# the user is driving, takes the car away from them. Nothing may press a direction
# unless the pause list is confirmed on screen first. MPH is the reliable marker but
# the speedometer is small and the overlay sits over it on some captures, so a read
# that finds CHAT without MPH is still free roam -- the taps that follow are the
# same ones, and refusing there would mean pressing nothing on a screen the title
# has already put the player in.
IN_GAME_MARKS = ("MPH", "CHAT", "SITE")

# Wording that only a full-screen pause submenu shows: Star Card, the map, an
# event's own page. The list and the game show none of it. A submenu used to read
# as "the menu closed", so a run that opened Star Card counted as a join.
PANEL_MARKS = ("STAR CARD", "SUPERSTAR", "COMPLETE ALL", "Back")
# Wording of the join-failure box. Only the complaint contains these.
DIALOG_MARKS = ("UNABLE TO CONNECT", "LIVE CONFIGURATION", "NETWORK DIAGNOSTICS")
# The launcher's own screen for a session that died. It is not the game and it is
# not a join failure: the title process is gone, so no press can help and the run
# has to stop and collect the logs instead of sampling a dead screen for a minute.
SESSION_ENDED_MARKS = ("THE SESSION ENDED", "STOPPED UNEXPECTEDLY", "EXIT STATUS",
                       "REPORT A PROBLEM")

# Trace markers written by the shim and the compatible sockets layer.
TRACE_IPV4 = re.compile(r"xbl_devaddr sda ipv4=(\d+\.\d+\.\d+\.\d+)")
TRACE_IPV6 = re.compile(r"xbl_devaddr sda ipv6=([0-9a-f:]{8,})")
TRACE_NET = re.compile(r"msg_ws connected ok|msg_ws ConnectAsync")
TRACE_STATUS = re.compile(r"-> HTTP (\d{3})")
TRACE_NAMEFAIL = re.compile(r"err=12007")
# The host of whichever URL the failing line mentions, without hardcoding any.
TRACE_HOST = re.compile(r"https?://([^/\s\"]+)")

# Sign-in that the platform layer was refused, and sign-in it did manage. The layer
# has fallbacks, so these are reported separately rather than as one verdict.
AUTH_REFUSED = ("sisu/authorize failed", "xsts/authorize failed",
                "device/authenticate failed")
AUTH_RECOVERED = ("acquired XSTS token", "acquired Xbox Live TitleToken",
                  "acquired Xbox Live user token")

# Where the shim writes its trace inside the guest, and where the launcher keeps
# the shim it loads. Both are launcher-internal paths, not endpoints.
TRACE_IN_GUEST = ("/data/user/0/com.droiddeck.launcher/files/linuxfs/root/.local/share/Steam/"
                  "steamapps/compatdata/3210475713/pfx/drive_c/uwp-host-trace.log")
DLL_IN_GUEST = ("/data/user/0/com.droiddeck.launcher/files/linuxfs/usr/local/lib/"
                "droiddeck-xbox/compat/uwp-host.dll")


class Run:
    """Everything the steps need: a serial, an adb, a place to put screenshots."""

    def __init__(self, args):
        self.args = args
        self.out = Path(args.out or tempfile.mkdtemp(prefix="fh4-online-run-"))
        self.out.mkdir(parents=True, exist_ok=True)
        self.step = 0
        self._win_temp = None
        # Filled in by the join step, reported afterwards.
        self.dialog = ""
        self.diag = ""
        self.delta = None
        self.peers = {}
        self.tcp_seen = {}
        self.watch_verified = False
        self.session_ended = ""

    # ---- plumbing -------------------------------------------------------

    def say(self, message):
        print(message, flush=True)

    def ddctl(self, *argv, timeout=240):
        cmd = [sys.executable, str(CTL)]
        if self.args.adb:
            cmd += ["--adb", self.args.adb]
        if self.args.serial:
            cmd += ["--serial", self.args.serial]
        return subprocess.run(cmd + [str(a) for a in argv],
                              capture_output=True, text=True, timeout=timeout)

    def adb(self, *argv, timeout=90):
        exe = self.args.adb or shutil.which("adb")
        if not exe:
            raise SystemExit("no adb on PATH; pass --adb or set ADB")
        cmd = [exe]
        if self.args.serial:
            cmd += ["-s", self.args.serial]
        return subprocess.run(cmd + [str(a) for a in argv],
                              capture_output=True, text=True, timeout=timeout)

    def pad(self, button):
        self.ddctl("input", "pad", button, timeout=90)

    def session(self):
        result = self.ddctl("state", timeout=120)
        start = result.stdout.find("{")
        if start < 0:
            return {}
        import json
        try:
            return json.loads(result.stdout[start:]).get("session") or {}
        except ValueError:
            return {}

    def running(self):
        """A session counts as running only when the title's window exists.

        Phase READY on its own is not enough: the session runner outlives the
        title, which leaves READY with an empty focusable-app list and a black
        screen. Waiting on the window is what catches that.
        """
        session = self.session()
        window = (session.get("focus") or {}).get("focusableApps") or []
        return bool(window), session.get("phase")

    def shot(self, name):
        self.step += 1
        path = self.out / ("%02d-%s.png" % (self.step, name))
        self.ddctl("screenshot", str(path), timeout=120)
        return path if path.exists() else None

    def ocr(self, path):
        """Read the screen. A failed OCR is reported, never treated as empty text.

        Two things make this more than one call:

          * OCR runs on Windows and WinRT cannot open a wsl.localhost path, so the
            screenshot is staged into Windows' own temp directory first;
          * the engine faults intermittently and returns nothing, and an empty
            string is indistinguishable from "this screen has no text" -- which is
            how earlier runs reported NO TITLE on a screen that plainly had one.
            Two attempts and an explicit failure marker keep that honest.
        """
        if path is None:
            return ""
        staged = self.stage(path)
        if staged is None:
            return ""
        for _ in range(2):
            result = subprocess.run(
                ["powershell.exe", "-NoProfile", "-ExecutionPolicy", "Bypass",
                 "-File", wsl_to_windows(OCR_PS1), "-Path", staged],
                capture_output=True, text=True, timeout=120,
                # The screen text is not always ASCII: a trademark sign in the boot
                # logos reached the decoder as 0x99 and raised, which ended a run
                # that had otherwise worked. Undecodable bytes are not worth failing
                # over in a report about what the screen says.
                encoding="utf-8", errors="replace")
            text = result.stdout
            if "OCR_FAILED" not in text and "NO_OCR_ENGINE" not in text:
                return text.upper()
            time.sleep(0.5)
        self.say("  (ocr failed on %s)" % path.name)
        return ""

    def stage(self, path):
        """Copy a screenshot to a native Windows path and return it, or None.

        WinRT's StorageFile cannot open a wsl.localhost path: the async call fails
        and surfaces as a null task. Anything that reads a screenshot with a
        Windows API therefore has to go through here first.
        """
        holder = self.windows_temp()
        if holder is None:
            self.say("  (no Windows temp directory; cannot read the screen)")
            return None
        staged = str(Path(holder)) + os.sep + path.name
        copy = subprocess.run(
            ["powershell.exe", "-NoProfile", "-Command",
             "Copy-Item -LiteralPath {} -Destination {} -Force".format(
                 ps_quote(wsl_to_windows(path)), ps_quote(staged))],
            capture_output=True, text=True, timeout=120)
        if copy.returncode != 0:
            self.say("  (could not stage %s)" % path.name)
            return None
        return staged

    def luma(self, phrase, path):
        """Mean brightness of the menu row labelled `phrase`, or None.

        This is how the driver knows the cursor is on the item before pressing A:
        the label alone cannot say so, because the row is on screen whether or not
        the highlight is behind it.
        """
        if path is None:
            return None
        staged = self.stage(path)
        if staged is None:
            return None
        result = subprocess.run(
            ["powershell.exe", "-NoProfile", "-ExecutionPolicy", "Bypass",
             "-File", wsl_to_windows(HIGHLIGHT_PS1),
             "-Path", staged, "-Phrase", phrase],
            capture_output=True, text=True, timeout=120,
            encoding="utf-8", errors="replace")
        found = re.search(r"luma=([0-9.]+)", result.stdout or "")
        return float(found.group(1)) if found else None

    def windows_temp(self):
        """A native Windows directory, for handing files to the OCR engine.

        WinRT's StorageFile cannot open a wsl.localhost path: the async call fails
        and surfaces as a null task, which the helper reports as OCR_FAILED.
        Screenshots therefore have to cross onto a real Windows path before they can
        be read, so this asks Windows for its own temp directory instead of
        deriving one.
        """
        if self._win_temp is None:
            result = subprocess.run(["powershell.exe", "-NoProfile", "-Command", "$env:TEMP"],
                                    capture_output=True, text=True, timeout=60)
            self._win_temp = result.stdout.strip() or None
        return self._win_temp


def wsl_to_windows(path):
    result = subprocess.run(["wslpath", "-w", str(path)], capture_output=True, text=True)
    return result.stdout.strip() or str(path)


def ps_quote(text):
    """Single-quote a literal for PowerShell, which doubles an inner quote."""
    return "'" + str(text).replace("'", "''") + "'"


# ---- the sequence ---------------------------------------------------------


def ensure_session(run):
    """Get a session with the title's window up, launching it if needed."""
    alive, phase = run.running()
    run.say("session: window=%s phase=%s" % (alive, phase))
    if alive:
        return True
    if run.args.no_launch:
        run.say("no window and --no-launch was given; nothing to attach to")
        return False

    # A launcher stuck on an earlier failed session will not start a new one: it
    # answers the launch and then never leaves FAILED, which looks like the game
    # refusing to boot. Restarting the app clears that.
    if phase not in ("IDLE", None):
        run.adb("shell", "am", "force-stop", LAUNCHER)
        time.sleep(4)
    run.ddctl("wake", timeout=120)
    time.sleep(3)
    result = run.ddctl("launch", "--game", GAME, timeout=240)
    if '"ok": true' not in result.stdout:
        run.say("launch refused: %s" % (result.stdout or result.stderr)[-300:])
        return False

    deadline = time.time() + run.args.launch_timeout
    while time.time() < deadline:
        time.sleep(10)
        alive, phase = run.running()
        if alive:
            run.say("session up: window=%s phase=%s" % (alive, phase))
            return True
    run.say("no window after %ss (phase=%s)" % (run.args.launch_timeout, phase))
    return False


def reach_pause(run):
    """Walk whatever screen is up until the pause list is showing.

    Bounded by time, not by a count of reads. A cold boot spends most of a minute
    getting from "Getting the desktop ready" through the logos to the title, and a
    count of reads then expires just as the welcome panel appears -- which is
    exactly how a run that had reached the game reported "the pause list never
    appeared" two presses short of it.
    """
    deadline = time.time() + run.args.reach_timeout
    step = 0
    opened_from_hud = False
    # A screen that reads as nothing at all is normal while the title boots: the
    # Playground Games logo and the engine's own loading frames carry no HUD, no
    # menu and no launcher wording, so OCR returns a handful of stray glyphs. That
    # is a screen to wait on, not a reason to end the run -- a cold boot passed
    # through it three seconds in and the run stopped there, forty seconds before
    # the title screen would have appeared. The wait is bounded, and nothing is
    # ever pressed on an unrecognised screen, so a genuinely stuck screen still
    # fails instead of being driven blind.
    unknown_since = None
    welcome_acked = False
    backed_out = False
    closed_menu = 0
    while time.time() < deadline:
        path = run.shot("reach")
        text = run.ocr(path)
        if in_menu(text):
            if not opened_from_hud and run.args.no_launch and closed_menu < 2:
                # Attaching to a session someone else left on the pause list: the
                # menu was not opened by this run, so the guard below would refuse
                # every attach run. Back out to free roam and let the sequence open
                # it from the HUD, which is the state the guard is there to require.
                run.say("pause list was already open on attach; backing out to free roam")
                run.pad("b")
                time.sleep(4)
                closed_menu += 1
                step += 1
                continue
            if not opened_from_hud:
                run.say("pause menu was not opened from the driving HUD; refusing auto-join")
                return False
            run.say("pause list opened from driving HUD")
            return True
        if session_ended(text):
            run.say("the session ended: %s" % first_line_containing(text, SESSION_ENDED_MARKS))
            run.session_ended = first_line_containing(text, ("EXIT STATUS",))
            return False
        if in_panel(text):
            # The session resumes wherever it was left, and a submenu is a common
            # place for that: the game was left in Star Card once and every run
            # after it started from that panel, three presses away from the list.
            run.say("  backing out of the %s panel" % panel_name(text))
            run.pad("b")
            time.sleep(3)
            step += 1
            continue
        if any(mark in text for mark in TITLE):
            # The splash carries the accessibility notice, so this is not always
            # the real title screen; pressing A early is harmless, waiting is not.
            unknown_since = None
            run.say("title screen; pressing A")
            run.pad("a")
            time.sleep(9)
        elif any(mark in text for mark in IN_GAME_MARKS):
            # AUTO-JOIN SETUP: DO NOT MODIFY. Verified in game: MPH -> start -> right -> A.
            unknown_since = None
            run.say("%s HUD confirmed; opening the pause menu"
                    % next(mark for mark in IN_GAME_MARKS if mark in text))
            run.pad("start")
            opened_from_hud = True
            time.sleep(3)
        elif any(mark in text for mark in WELCOME):
            unknown_since = None
            welcome_acked = True
            run.say("welcome panel; pressing A")
            run.pad("a")
            time.sleep(10)
        elif "GETTING THE DESKTOP READY" in text or "STARTING FORZA" in text:
            # Nothing here accepts a pad press; pressing only wastes the wait.
            unknown_since = None
            time.sleep(8)
        elif welcome_acked and not backed_out:
            # The welcome panel hands over to the garage, whose screen carries no
            # wording this reader can key on: a car, a dim frame, no labels. The
            # documented way out is B twice, and reaching free roam is what makes
            # the rest of the sequence possible. Pressed once per run and only after
            # the welcome panel was acknowledged, so a screen that is merely slow is
            # never driven blind.
            backed_out = True
            unknown_since = None
            run.say("backing out of the garage (B twice)")
            run.pad("b")
            time.sleep(3)
            run.pad("b")
            time.sleep(10)
        elif (unknown_since is not None
              and time.time() - unknown_since > run.args.unknown_timeout):
            run.say("unrecognised screen for %ds; stopping rather than sending speculative inputs"
                    % run.args.unknown_timeout)
            return False
        else:
            if unknown_since is None:
                unknown_since = time.time()
                run.say("unrecognised screen; waiting for the title to draw")
            time.sleep(8)
        step += 1
    return False


def play_online_highlighted(path):
    """Fail closed unless the HOME Play Online tile has its selection border.

    The game draws a pink/orange frame around the selected tile. Its HOME tile
    occupies the upper-right region; OCR alone sees the label even when unselected.
    Scale coordinates with the capture and require both horizontal frame edges.
    """
    try:
        from PIL import Image
        with Image.open(path) as image:
            image = image.convert("RGB")
            width, height = image.size
            def edge(y0, y1):
                for y in range(int(height * y0), int(height * y1)):
                    count = 0
                    for x in range(int(width * .69), int(width * .91)):
                        r, g, b = image.getpixel((x, y))
                        if r > 200 and g < 150 and (b > 90 or g > 45):
                            count += 1
                    if count > width * .08:
                        return True
                return False
            return edge(.30, .36) and edge(.52, .58)
    except (ImportError, OSError, TypeError):
        return False


def start_join(run):
    """Start the verified in-game Play Online sequence from the driving HUD."""
    # AUTO-JOIN SETUP: DO NOT MODIFY. Verified on the device: MPH HUD -> start,
    # HOME pause menu -> right -> A on PLAY ONLINE (Connect to Horizon Life).
    text = run.ocr(run.shot("before-join"))
    if not in_menu(text) or "PLAY ONLINE" not in text or any(mark in text for mark in MARKETPLACE_ERROR):
        run.say("expected HOME pause menu and PLAY ONLINE not visible; refusing input")
        return False
    run.pad("right")
    time.sleep(2)
    selected = run.shot("play-online-selected")
    text = run.ocr(selected)
    if ("PLAY ONLINE" not in text or any(mark in text for mark in MARKETPLACE_ERROR)
            or not play_online_highlighted(selected)):
        run.say("PLAY ONLINE selection not verified after right; refusing confirm")
        return False
    run.say("PLAY ONLINE selection verified; starting join")
    run.pad("a")
    return True


def read_join_screen(run):
    """Read the screen straight after the join, before anything dismisses it.

    A failed join raises an error box -- "Unable to connect to the Live
    configuration servers" -- and that box, not the pause list afterwards, is the
    only place the title says what went wrong. Opening the pause list first hides
    it, which is what an earlier version of this script did and why several runs
    reported a bare "not joined" with no reason attached.

    The box also offers the title's own network diagnostics on X, so those are
    opened and read as well: they name the service that did not come up.
    """
    dialog = ""
    # The box is not instant: the title tries to reach the service first, so give
    # it up to about 45 seconds before concluding there was nothing to complain
    # about. Reading too early reported "no join error" on an attempt that simply
    # had not failed yet.
    deadline = time.time() + run.args.dialog_timeout
    while time.time() < deadline:
        time.sleep(5)
        path = run.shot("join")
        text = run.ocr(path)
        if session_ended(text):
            # The title died while the join was in flight. Waiting out the rest of
            # the window would only produce reads of a dead screen, and the exit
            # status in this message is the one useful thing the launcher prints.
            run.say("  the session ended during the join: %s"
                    % first_line_containing(text, SESSION_ENDED_MARKS))
            run.session_ended = first_line_containing(text, ("EXIT STATUS",))
            return text, ""
        if join_dialog(text):
            dialog = text
            run.say("  join error on screen: %s" % first_line_containing(text, DIALOG_MARKS))
            break
    if not dialog:
        run.say("  no join error after %ds" % run.args.dialog_timeout)
        return "", ""

    # The box's own diagnostics are worth more than the one-line complaint.
    run.pad("x")
    time.sleep(5)
    path = run.shot("diagnostics")
    diag = run.ocr(path)
    if diag.strip():
        run.say("  diagnostics read (%d lines)" % len(diag.splitlines()))
    else:
        run.say("  diagnostics did not read")
    # Back out to the game; the box and the diagnostics both answer to B.
    run.pad("b")
    time.sleep(2)
    run.pad("b")
    time.sleep(2)
    return dialog, diag


def in_menu(text):
    """Whether the pause list itself is on screen.

    Two independent labels are required, and no submenu wording is allowed. A single
    label is not enough: the Star Card panel keeps the HORIZON LIFE tab visible, so
    a one-label check called that panel "the pause list" and drove from there.
    """
    if in_panel(text):
        return False
    return sum(1 for mark in LIST_MARKS if mark in text) >= 2


def in_panel(text):
    """Whether a full-screen pause submenu is up instead of the list or the game."""
    return any(mark in text for mark in PANEL_MARKS)


def in_game(text):
    """Whether the screen is free roam rather than any menu.

    One marker is enough, and MPH is the reliable one: the speedometer only exists in
    free roam, so a screen that reads MPH is the game. CHAT and SITE are HUD hints
    that usually come with it.

    Used as a guard: a direction press here is at best wasted and at worst takes the
    car from whoever is driving it, so every direction press in this file is gated on
    in_menu(). Reaching free roam means start, then nothing but the list.
    """
    if in_menu(text) or in_panel(text):
        return False
    return any(mark in text for mark in IN_GAME_MARKS)


def panel_name(text):
    for mark in PANEL_MARKS:
        if mark in text:
            return mark
    return "a pause"


def session_ended(text):
    """Whether the launcher is reporting a dead session.

    This has to be checked before anything waits: the title can die during a join,
    leaving a screen that has no HUD, no menu and no complaint from the game itself,
    so a sampler that only looks for a join dialog spends its whole window reading a
    screen whose process is gone. The wording is the launcher's, not the game's.

    Two markers are required so that a stray word in a HUD cannot end a run.
    """
    text = text.upper()
    return sum(1 for mark in SESSION_ENDED_MARKS if mark in text) >= 2


def first_line_containing(text, marks):
    """The first line carrying one of `marks`.

    Matched without regard to case, because a screen read is uppercased before the
    markers see it but a caller can also pass the raw text.
    """
    for line in text.splitlines():
        upper = line.upper()
        if any(mark in upper for mark in marks):
            return line.strip()
    return ""


def join_dialog(text):
    """Whether the screen is the join-failure box rather than the game.

    Matched on the box's own wording. A bare "LIVE" is not enough: the pause list
    has a HORIZON LIFE item and the HUD can show event names, so the check needs a
    word that only the complaint contains.
    """
    return any(mark in text for mark in DIALOG_MARKS)


def read_outcome(run):
    """Open the pause list again and read what PLAYER LIST says.

    The start press cannot be sent once and trusted: right after the join the title
    is in a transition, and a press landing there is swallowed, which reads back as
    an ordinary driving frame and looks like "unknown". Press and read until the
    list is actually on screen.
    """
    for attempt in range(run.args.attempts):
        run.pad("start")
        time.sleep(4)
        path = run.shot("outcome")
        text = run.ocr(path)
        marks = [mark for mark in LIST_MARKS if mark in text]
        if marks:
            run.say("  read %d: %s" % (attempt + 1, marks))
            return classify(text), text, path
        # Not the pause list. A sub-panel (the Star Card screen, for instance) does
        # not answer to start, so back out before trying again rather than pressing
        # start into it repeatedly.
        run.say("  read %d: no menu, backing out" % (attempt + 1))
        run.pad("b")
        time.sleep(2)
    return "unknown", "", None


def socket_table(text):
    """Every UDP socket in a /proc/net/udp dump, as (local, remote, uid).

    The column header is not hex and is skipped; a socket row starts with its slot
    number followed by a colon. Unconnected sockets are kept: a quality-of-service
    probe binds before it addresses anything, so an empty remote is the shape that
    proves a probe was prepared.
    """
    sockets = []
    for line in text.splitlines():
        if line.startswith("#"):
            continue
        fields = line.split()
        if len(fields) < 8 or not fields[0].endswith(":"):
            continue
        if not re.match(r"^[0-9A-Fa-f]+:$", fields[0]):
            continue
        if not re.match(r"^[0-9A-Fa-f]{8,32}:[0-9A-Fa-f]{4}$", fields[1]):
            continue
        try:
            uid = int(fields[7])
        except ValueError:
            uid = -1
        sockets.append((_sockaddr(fields[1]), _sockaddr(fields[2]), uid))
    return sockets


class SocketWatch(object):
    """Record the device's UDP sockets for the whole of a join attempt.

    Read on the device, in one loop, rather than over adb from here: a probe socket
    lives for well under a second, and each round trip costs about two, so polling
    from outside samples the gaps and reports "no sockets" for a title that probed
    happily. The loop runs until a sentinel file appears, so nothing has to be timed.

    Read from Android, not from inside the session. The container's /proc/net is a
    stub: it lists no sockets at all, not even one bound by a program running in it,
    and /sys/class/net is unreadable there. A check that landed in that stub is what
    reported "the title never prepared a probe" while the title was fine -- the
    container shares Android's network namespace, which is why a socket bound inside
    it is visible in the table read out here, from another uid entirely.

    The loop is pushed as a file instead of being passed on the command line. Sent
    as arguments it was word-split by the device shell, the redirect landed on the
    wrong word, no file was ever written, and the run then reported a confident
    "no sockets" from an empty read -- the same silent blind spot as before, one
    layer down. `verified` is what stops that: the file is checked for growth before
    any conclusion is drawn from what it holds.
    """

    SCRIPT = ("while [ ! -f %(stop)s ]; do\n"
              "  echo '#udp'\n"
              "  cat /proc/net/udp\n"
              "  cat /proc/net/udp6\n"
              "  echo '#tcp'\n"
              "  cat /proc/net/tcp\n"
              "  cat /proc/net/tcp6\n"
              "  sleep 0.2\n"
              "done >> %(file)s 2>&1\n")

    def __init__(self, run):
        self.run = run
        self.file = "/data/local/tmp/udpwatch.txt"
        self.stop = "/data/local/tmp/udpwatch-stop"
        self.script = "/data/local/tmp/udpwatch.sh"
        self.verified = False

    def start(self):
        self.run.adb("shell", "rm -f %s %s" % (self.file, self.stop))
        local = self.run.out / "udpwatch.sh"
        local.write_text("#!/system/bin/sh\n"
                         + self.SCRIPT % {"file": self.file, "stop": self.stop})
        self.run.adb("push", str(local), self.script)
        self.run.adb("shell", "nohup sh %s > /dev/null 2>&1 &" % self.script)
        # Growth, not existence: an empty file also exists, and an empty read is
        # exactly the answer that must never be trusted. The first sample is usually
        # 0 because the loop has not reached its first write yet, which is why the
        # test is growth between the two reads rather than a non-zero size.
        first = self._bytes()
        time.sleep(1.5)
        second = self._bytes()
        self.verified = second > first and second > 0
        return self

    def _bytes(self):
        result = self.run.adb("shell", "wc", "-c", self.file)
        text = (result.stdout or "").strip().splitlines()
        if not text:
            return 0
        try:
            return int(text[-1].split()[0])
        except (ValueError, IndexError):
            return 0

    def read(self):
        """Stop the loop and return (udp pairs seen, {(table, uid): count}).

        The TCP rows are the proof that this instrument can see sockets it is not
        the one creating: whatever the title's HTTPS connections look like, they
        appear here under the container's own uid. If TCP is visible and UDP is not,
        the title really is not sending datagrams; if neither were visible, the
        answer would be unknown rather than "none".
        """
        self.run.adb("shell", "touch", self.stop)
        time.sleep(1.5)
        result = self.run.adb("exec-out", "cat", self.file)
        text = result.stdout or ""
        peers, tcp = {}, {}
        section = "?"
        for line in text.splitlines():
            if line.startswith("#"):
                section = line.strip("#").strip()
                continue
            fields = line.split()
            if len(fields) < 8 or not fields[0].endswith(":"):
                continue
            if not re.match(r"^[0-9A-Fa-f]+:$", fields[0]):
                continue
            if not re.match(r"^[0-9A-Fa-f]{8,32}:[0-9A-Fa-f]{4}$", fields[1]):
                continue
            try:
                uid = int(fields[7])
            except ValueError:
                uid = -1
            if section.startswith("udp"):
                pair = (_sockaddr(fields[1]), _sockaddr(fields[2]))
                peers[pair] = peers.get(pair, 0) + 1
            else:
                tcp[(section, uid)] = tcp.get((section, uid), 0) + 1
        return peers, tcp


def _sockaddr(text):
    """Turn /proc/net/udp's little-endian hex into address:port."""
    if ":" not in text:
        return text
    addr, _, port = text.rpartition(":")
    try:
        number = int(port, 16)
    except ValueError:
        return text
    if len(addr) == 8:
        octets = [int(addr[i:i + 2], 16) for i in range(0, 8, 2)][::-1]
        return "%d.%d.%d.%d:%d" % (*octets, number)
    return "%s:%d" % (addr, number)


def classify(text):
    """joined / not_joined / unknown, from the pause list's own wording.

    NOT AVAILABLE next to PLAYER LIST is the title saying it is not in a session;
    CONNECT TO HORIZON LIFE only exists while there is somewhere to connect to.
    Either one means the room is not up, whatever the network counters did.
    """
    if any(mark in text for mark in NOT_IN_SESSION):
        return "not_joined"
    if "PLAYER LIST" in text:
        return "joined"
    return "unknown"


# ---- what the shim published ---------------------------------------------


def published(trace_text):
    ipv4 = sorted(set(TRACE_IPV4.findall(trace_text)))
    ipv6 = sorted(set(TRACE_IPV6.findall(trace_text)))
    return ipv4, ipv6


def device_addresses(run):
    """This device's own IPv4 addresses, for comparison with what was published."""
    result = run.adb("shell", "ip", "-4", "addr", "show")
    return sorted(set(re.findall(r"inet (\d+\.\d+\.\d+\.\d+)/", result.stdout)))


def network_summary(trace_text):
    return {
        "websocket": bool(TRACE_NET.search(trace_text)),
        "statuses": sorted(set(TRACE_STATUS.findall(trace_text))),
        "name_failures": failures_by_host(trace_text),
        "auth": auth_summary(trace_text),
    }


def auth_summary(trace_text):
    """Whether the platform layer's own sign-in was refused during the run.

    The layer asks for tokens on the title's behalf, and it has fallbacks: a refused
    sisu call can still leave a usable title token, and a refused xsts call a usable
    user token. So a refusal is not automatically fatal, but a run where tokens were
    refused must not be reported as a networking result. One such run got as far as
    a verdict of "the published address is right, so this is not the address path"
    while the title had never reached the quality-of-service stage at all -- it was
    stopped earlier, at sign-in, and the report pointed at the wrong half of the
    system.
    """
    refused = [line for line in trace_text.splitlines()
               if any(mark in line for mark in AUTH_REFUSED)]
    recovered = any(mark in trace_text for mark in AUTH_RECOVERED)
    return {
        "refused": len(refused),
        "recovered": recovered,
        "first": refused[0].split("uwp-auth:")[-1].strip()[:120] if refused else "",
    }


def failures_by_host(trace_text):
    """Group unresolved-name failures by host.

    A count alone says little: one host failing is a service that moved, while
    dozens spread over many hosts is a resolver problem. The host is taken from the
    failing line itself so the report names what failed instead of only tallying it.
    """
    counts = {}
    for line in trace_text.splitlines():
        if not TRACE_NAMEFAIL.search(line):
            continue
        host = TRACE_HOST.search(line)
        name = host.group(1) if host else "(unparsed)"
        counts[name] = counts.get(name, 0) + 1
    return counts


def trace_size(run):
    """How much of the guest trace has been written so far.

    Taking the length before the join and again after it is what ties network
    activity to the press: the trace has no timestamps, so without this the calls
    that answer the join are indistinguishable from the ones made at the title
    screen.
    """
    result = run.adb("exec-out", "run-as", LAUNCHER, "wc", "-c", TRACE_IN_GUEST)
    match = re.search(r"(\d+)", result.stdout)
    return int(match.group(1)) if match else 0


def trace_delta(run, trace_path, offset):
    """The part of the trace written since the join started."""
    if trace_path is None:
        return None
    text = trace_path.read_text(encoding="utf-8", errors="replace")
    # A rotated or truncated trace leaves an offset past the end; the whole file is
    # then the honest answer rather than an empty slice.
    delta = text[offset:] if 0 <= offset < len(text) else text
    path = run.out / "uwp-host-join.log"
    path.write_text(delta, encoding="utf-8", errors="replace")
    run.delta = delta
    return path


def pull_trace(run):
    """Copy the shim trace out of the guest, if it is readable.

    "exec-out" is an adb verb, not a shell command: passing "shell" first makes adb
    run the word exec-out inside the device shell, which fails and reads back as an
    unreadable trace.
    """
    path = run.out / "uwp-host-trace.log"
    result = run.adb("exec-out", "run-as", LAUNCHER, "cat", TRACE_IN_GUEST)
    if result.returncode != 0 or len(result.stdout) < 200:
        return None
    path.write_text(result.stdout, encoding="utf-8", errors="replace")
    return path


# ---- report --------------------------------------------------------------


def report(run, outcome, text, trace_path):
    run.say("")
    run.say("--- pause list ---")
    words = [w.strip() for w in text.splitlines() if w.strip()]
    run.say("  " + (" | ".join(words)[:600] if words else "(nothing read)"))
    run.say("  outcome: %s" % outcome)

    run.say("")
    run.say("--- join attempt ---")
    if run.session_ended:
        run.say("  THE SESSION DIED during the join, so this is a crash, not a")
        run.say("  refusal: the title process is gone and no press can recover it.")
        if run.session_ended:
            run.say("  launcher said: %s" % run.session_ended.strip()[:110])
        run.say("  the trace below is what the title wrote before it died.")
    elif run.dialog:
        for line in run.dialog.splitlines():
            if line.strip():
                run.say("  said: %s" % line.strip()[:110])
    else:
        run.say("  no error box: the title did not complain about the join")
    if run.diag:
        run.say("  its own diagnostics:")
        for line in run.diag.splitlines()[:14]:
            if line.strip():
                run.say("    %s" % line.strip()[:110])
    if run.delta is not None:
        lines = [l for l in run.delta.splitlines() if l.strip()]
        run.say("  trace written during the attempt: %d lines" % len(lines))
        hosts = {}
        for line in lines:
            host = TRACE_HOST.search(line)
            if host:
                hosts[host.group(1)] = hosts.get(host.group(1), 0) + 1
        for host, count in sorted(hosts.items(), key=lambda item: -item[1])[:6]:
            run.say("    %4dx %s" % (count, host))
        if not lines:
            run.say("    (nothing at all: the press may not have reached the title)")

    run.say("")
    run.say("--- udp sockets during the attempt ---")
    # The TCP rows are what make an empty UDP answer mean something. The title's
    # HTTPS connections are its own sockets, in the container's uid, and they always
    # appear; a watch that showed TCP but no UDP has watched the title and seen it
    # send nothing. Without that, "no datagrams" and "blind instrument" look alike.
    tcp_total = sum(run.tcp_seen.values()) if run.tcp_seen else 0
    if tcp_total:
        by_uid = {}
        for (_table, uid), n in run.tcp_seen.items():
            by_uid[uid] = by_uid.get(uid, 0) + n
        busiest = sorted(by_uid.items(), key=lambda kv: -kv[1])[:3]
        run.say("  the watch also saw %d TCP entries (uid %s), so it was reading the"
                % (tcp_total, ", ".join("%d:%d" % kv for kv in busiest)))
        run.say("  device's real table and not an empty one")
    if not run.watch_verified:
        # No conclusion at all is better than a confident wrong one. An unverified
        # watch reads as empty whether the title probed or not.
        run.say("  UNKNOWN: the socket watch never recorded a sample, so this says")
        run.say("  nothing about the title. Fix the watch before reading anything")
        run.say("  into a join that failed.")
    elif run.peers:
        bound = [pair for pair in run.peers if pair[1].endswith(":0")]
        talking = [pair for pair in run.peers if not pair[1].endswith(":0")]
        run.say("  distinct UDP sockets seen: %d" % len(run.peers))
        run.say("    bound, not yet addressed: %d" % len(bound))
        run.say("    addressed to somewhere: %d" % len(talking))
        for pair, samples in sorted(run.peers.items(), key=lambda kv: -kv[1])[:12]:
            run.say("    %-22s -> %-22s in %d samples" % (pair[0], pair[1], samples))
        if bound and not talking:
            run.say("  the title opened sockets and never addressed them: probes were")
            run.say("  set up and then abandoned, so it stopped before reaching peers.")
    else:
        run.say("  no UDP sockets at all")
        run.say("    (read on the device for the whole attempt, so this is not a")
        run.say("     sampling gap: the title never prepared a probe and stopped")
        run.say("     earlier, in the HTTP half of the join)")

    run.say("")
    run.say("--- what the shim published ---")
    local = device_addresses(run)
    run.say("  device addresses: %s" % (", ".join(local) or "none found"))
    trace_path = trace_path or pull_trace(run)
    if trace_path is None:
        run.say("  trace: not readable")
        return False
    trace_text = trace_path.read_text(encoding="utf-8", errors="replace")
    ipv4, ipv6 = published(trace_text)
    net = network_summary(trace_text)
    run.say("  sda ipv4: %s" % (", ".join(ipv4) or "none recorded"))
    run.say("  sda ipv6: %s" % (", ".join(ipv6) or "none recorded"))
    run.say("  rta websocket: %s" % ("connected" if net["websocket"] else "no connect seen"))
    run.say("  http statuses: %s" % (", ".join(net["statuses"]) or "none"))
    failures = net["name_failures"]
    run.say("  unresolved names: %d" % sum(failures.values()))
    for host, count in sorted(failures.items(), key=lambda item: -item[1])[:5]:
        run.say("    %4dx %s" % (count, host))

    # The point of publishing an address is that peers can reach it, so the one
    # that matters is whether it is this device's rather than a stranger's.
    matches = bool(local) and any(addr in local for addr in ipv4)
    foreign = [addr for addr in ipv4 if local and addr not in local]
    run.say("  published address is this device's: %s" % ("yes" if matches else "NO"))
    if foreign:
        run.say("  addresses that are not this device: %s" % ", ".join(foreign))
    auth = net["auth"]
    if auth["refused"]:
        run.say("  sign-in refused: %d call(s), %s"
                % (auth["refused"],
                   "later recovered by a fallback" if auth["recovered"]
                   else "no fallback succeeded"))

    run.say("")
    run.say("--- verdict ---")
    if outcome == "joined" and matches:
        run.say("  online: room joined, peers were given this device's address")
        return True
    if outcome == "joined" and not matches:
        run.say("  online: room joined, but the published address is not this device")
        return False
    # A refused sign-in is reported before the address, because it is upstream of
    # everything the address could explain: the title never got as far as asking for
    # a session, so nothing in the network path was exercised.
    if auth["refused"] and not auth["recovered"]:
        run.say("  BLOCKED AT SIGN-IN, not on the network: the platform layer was")
        run.say("  refused a token and no fallback succeeded, so the join never")
        run.say("  started. First refusal: %s" % auth["first"])
        return False
    if not matches:
        run.say("  offline: the room did not come up and the address published is wrong")
        return False
    if auth["refused"]:
        run.say("  offline, and sign-in was refused before a fallback token was used:")
        run.say("  the join may have been cut short by that rather than by the network.")
        run.say("  First refusal: %s" % auth["first"])
        return False
    run.say("  offline: the address published is right, so this is not the address path")
    return False


def tidy(run):
    """End of a run: battery first, then park the device.

    Skipped entirely by read-only mode, which must leave the session exactly as it
    found it.
    """
    info = run.adb("shell", "dumpsys", "battery").stdout
    fields = {}
    for line in info.splitlines():
        if ":" in line:
            key, _, value = line.partition(":")
            fields[key.strip()] = value.strip()
    if fields.get("level"):
        # dumpsys reports the Android battery status code, not a word.
        state = {"1": "unknown", "2": "charging", "3": "discharging",
                 "4": "not charging", "5": "full"}.get(fields.get("status", ""), "?")
        power = [name for name, key in (("AC", "AC powered"), ("USB", "USB powered"),
                                        ("wireless", "Wireless powered"))
                 if fields.get(key) == "true"]
        run.say("battery: %s%% %s on %s" % (fields["level"], state,
                                            "+".join(power) or "battery"))
    run.adb("shell", "svc", "power", "stayon", "false")
    if run.args.keep:
        run.say("session left running (--keep)")
        return
    run.adb("shell", "am", "force-stop", LAUNCHER)
    run.adb("shell", "input", "keyevent", "223")
    run.say("launcher stopped, device asleep")


def detect(run):
    """Read the screen and say which state it is in. Presses nothing, changes nothing.

    This is the check that the classifier is right before it is trusted with the
    pad, and it is safe to run while someone else is using the machine.
    """
    path = run.shot("detect")
    text = run.ocr(path)
    if in_menu(text):
        state = "pause list"
    elif in_panel(text):
        state = "pause submenu: %s" % panel_name(text)
    elif in_game(text):
        state = "free roam"
    elif session_ended(text):
        state = "session ended (launcher: %s)" % first_line_containing(text, SESSION_ENDED_MARKS)
    elif any(mark in text for mark in TITLE):
        state = "title screen"
    else:
        state = "unrecognised"
    run.say("state: %s" % state)
    run.say("  hud marks: %s" % (", ".join(
        mark for mark in IN_GAME_MARKS if mark in text) or "none"))
    run.say("  list marks: %s" % (", ".join(
        mark for mark in LIST_MARKS if mark in text) or "none"))
    run.say("  a join would press: %s" % (
        "start, then the list only" if state == "free roam" else
        "the list only" if state == "pause list" else "nothing"))
    return 0


def check_dll(run):
    """Optionally confirm the device carries the build this run is meant to test."""
    if not run.args.expect_dll:
        return True
    import hashlib
    local = Path(run.args.expect_dll).read_bytes()
    want = hashlib.md5(local).hexdigest()
    result = run.adb("shell", "run-as", LAUNCHER, "md5sum", DLL_IN_GUEST)
    got = (result.stdout.split() or [""])[0]
    if got != want:
        run.say("device uwp-host.dll is %s, expected %s" % (got or "unreadable", want))
        return False
    run.say("device uwp-host.dll matches the build")
    return True


# ---- entry ---------------------------------------------------------------


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__,
                                     formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--adb", help="adb executable (default: ADB, PATH, or the Android SDK)")
    parser.add_argument("--serial", help="device serial (default: ADB_SERIAL or the only device)")
    parser.add_argument("--out", help="where screenshots and the trace are written")
    parser.add_argument("--no-launch", action="store_true", help="attach to a running session")
    parser.add_argument("--keep", action="store_true", help="leave the session running")
    parser.add_argument("--expect-dll", help="verify the device's uwp-host.dll is this build")
    parser.add_argument("--launch-timeout", type=int, default=420,
                        help="seconds to wait for the title's window")
    parser.add_argument("--reach-timeout", type=int, default=300,
                        help="seconds to spend getting from the current screen to the pause list")
    parser.add_argument("--unknown-timeout", type=int, default=150,
                        help="seconds to wait on a screen with no recognisable text before giving up")
    parser.add_argument("--attempts", type=int, default=12, help="pause-list reads before giving up")
    parser.add_argument("--dialog-timeout", type=int, default=45,
                        help="seconds to wait for the join-failure box to appear")
    parser.add_argument("--session-retries", type=int, default=2,
                        help="launches to try if the session dies during a join")
    parser.add_argument("--detect", action="store_true",
                        help="read the screen and say which state it is in, pressing nothing")
    args = parser.parse_args(argv)

    if not CTL.exists():
        print("droiddeckctl not found at %s" % CTL)
        return 2

    run = Run(args)
    run.say("artifacts: %s" % run.out)
    if not check_dll(run):
        return 2

    # Read-only mode exists so a screen someone else is using can be classified
    # without the run taking anything away from them -- no presses, and no teardown
    # either. It once shared the normal path's finally block and put the device to
    # sleep in the middle of a session.
    if args.detect:
        return detect(run)

    # A pad press does not reach the power manager, so the display can time out
    # mid-run; the session runner treats that as the end of the session.
    run.adb("shell", "svc", "power", "stayon", "usb")
    run.ddctl("wake", timeout=120)

    try:
        # A session can die mid-join -- it did, guest exit status 5, with no crash
        # buffer and a trace that simply stops -- and the whole run then has nothing
        # to read. Relaunching and going again is the difference between one dead
        # session and a run that answers the question, so the attempt is bounded and
        # repeated rather than abandoned.
        for attempt in range(1, args.session_retries + 1):
            if attempt > 1:
                run.say("")
                run.say("=== attempt %d of %d ===" % (attempt, args.session_retries))
            code, crashed = attempt_join(run, attempt)
            if not crashed:
                return code
            if attempt < args.session_retries:
                run.say("the session died during the join; starting a new one")
                run.adb("shell", "am", "force-stop", LAUNCHER)
                time.sleep(5)
        run.say("every attempt ended with a dead session")
        return 1
    finally:
        tidy(run)


def attempt_join(run, attempt):
    """One launch-to-join attempt. Returns (exit code, whether the session died)."""
    if not ensure_session(run):
        return 2, False
    if not reach_pause(run):
        if run.session_ended:
            return 2, True
        run.say("the pause list never appeared")
        return 2, False
    before = trace_size(run)
    # Started before the press that begins the join: the probe sockets appear within
    # a second of it, and anything started afterwards is already late.
    watch = SocketWatch(run).start()
    run.watch_verified = watch.verified
    if not start_join(run):
        run.peers, run.tcp_seen = watch.read()
        run.say("no option in the pause list started a join")
        outcome, text, _ = read_outcome(run)
        trace_path = pull_trace(run)
        trace_delta(run, trace_path, before)
        report(run, outcome, text, trace_path)
        return 2, run.session_ended != ""
    run.dialog, run.diag = read_join_screen(run)
    run.peers, run.tcp_seen = watch.read()
    run.watch_verified = run.watch_verified or watch.verified
    trace_path = pull_trace(run)
    trace_delta(run, trace_path, before)
    if run.session_ended:
        # Nothing to read off the game: its process is gone. The trace and the
        # launcher's exit status are the whole story.
        report(run, "crashed", run.dialog, trace_path)
        return 1, True
    outcome, text, _ = read_outcome(run)
    return (0 if report(run, outcome, text, trace_path) else 1), False


if __name__ == "__main__":
    raise SystemExit(main())
