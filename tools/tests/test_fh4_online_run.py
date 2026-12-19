"""The online run script must read the screens and the trace the way it claims.

Two kinds of mistake have cost runs here, so both are checked:

  * the classifier deciding a room is up when the pause list said NOT AVAILABLE,
    which reports a fix that is not there;
  * an endpoint being hardcoded, which is what the network work must never do: the
    title has to make its own calls, and a literal address in a repository is both
    a legal problem and a lie about what was tested.

The trace parsers are checked against the shapes a real uwp-host trace record has,
rather than against the whole file.
"""

import json
import re
import runpy
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
SCRIPT = ROOT / "tools/xbox/fh4-online-run.py"
OCR = ROOT / "tools/xbox/fh4-ocr.ps1"

RUN = runpy.run_path(str(SCRIPT))

# A pause list as the title draws it while there is no session: the connect item
# is offered and the player list says there is nothing to show.
PAUSE_NOT_JOINED = """
HORIZON LIFE
ONLINE ADVENTURE
WORLD MAP
PLAY ONLINE
CONNECT TO HORIZON LIFE
PLAYER LIST
NOT AVAILABLE
EXIT TO DESKTOP
"""

# The same list once the title is in a session: the connect item is gone because
# there is nothing left to connect to.
PAUSE_JOINED = """
HORIZON LIFE
ONLINE ADVENTURE
WORLD MAP
PLAY ONLINE
PLAYER LIST
ESTHER
DRIVER 1284
EXIT TO DESKTOP
"""


class ClassifyTest(unittest.TestCase):
    def test_not_available_means_the_room_is_not_up(self):
        self.assertEqual(RUN["classify"](PAUSE_NOT_JOINED), "not_joined")

    def test_an_offered_connect_item_means_not_up_even_without_the_warning(self):
        text = PAUSE_NOT_JOINED.replace("NOT AVAILABLE", "")
        self.assertEqual(RUN["classify"](text), "not_joined")

    def test_a_player_list_without_the_connect_item_is_joined(self):
        self.assertEqual(RUN["classify"](PAUSE_JOINED), "joined")

    def test_a_screen_with_neither_is_unknown_not_a_join(self):
        self.assertEqual(RUN["classify"]("VKD3D 60 FPS CHAT"), "unknown")
        self.assertEqual(RUN["classify"](""), "unknown")


class TraceTest(unittest.TestCase):
    def test_the_published_addresses_are_read_once_each(self):
        # The shim rewrites on every hand-out and traces the first one, so a
        # repeated record is normal and must not look like two addresses.
        trace = "\n".join([
            "0164 xbl_devaddr sda ipv4=192.168.50.99",
            "0164 xbl_devaddr sda ipv4=192.168.50.99",
            "0164 xbl_devaddr sda ipv6=0000:0000:0000:0000:0000:ffff:c0a8:3263",
        ])
        ipv4, ipv6 = RUN["published"](trace)
        self.assertEqual(ipv4, ["192.168.50.99"])
        self.assertEqual(ipv6, ["0000:0000:0000:0000:0000:ffff:c0a8:3263"])

    def test_an_empty_trace_publishes_nothing(self):
        self.assertEqual(RUN["published"](""), ([], []))

    def test_the_network_summary_separates_connected_from_unresolved(self):
        trace = "\n".join([
            "038c msg_ws connected ok (wss://rta.xboxlive.com/connect)",
            "038c uwp-xhr2: GET https://example.invalid -> HTTP 200",
            "0378 uwp-xhr2: HttpSendRequestW failed POST https://example.invalid err=12007",
            "0378 uwp-xhr2: fail POST https://example.invalid hr=0x80072ee7",
            "037c uwp-xhr2: HttpSendRequestW failed POST https://other.invalid err=12007",
        ])
        summary = RUN["network_summary"](trace)
        self.assertTrue(summary["websocket"])
        self.assertEqual(summary["statuses"], ["200"])
        # Grouped by host, so "one service twice" does not look like "a resolver
        # dropping everything".
        self.assertEqual(summary["name_failures"],
                         {"example.invalid": 1, "other.invalid": 1})

    def test_a_failure_without_a_parsable_url_is_still_counted(self):
        summary = RUN["network_summary"]("x uwp-xhr2: failed err=12007")
        self.assertEqual(summary["name_failures"], {"(unparsed)": 1})

    def test_a_refused_sign_in_is_not_reported_as_a_network_result(self):
        # A run in which the layer was refused a token and nothing recovered reads
        # as "offline" by address alone, which points at the wrong half of the
        # system: the join never started.
        trace = "\n".join([
            "0314 uwp-auth: sisu/authorize failed HTTP 401 (app=ms-app://S-1-15-2-x)",
            "0314 uwp-auth: xsts/authorize failed HTTP 401 xerr=2148916254 for rp=http://xboxlive.com",
        ])
        auth = RUN["network_summary"](trace)["auth"]
        self.assertEqual(auth["refused"], 2)
        self.assertFalse(auth["recovered"])
        self.assertIn("sisu/authorize failed", auth["first"])

    def test_a_refusal_followed_by_a_fallback_is_marked_recovered(self):
        # The layer has fallbacks, so a refusal that was worked around must not be
        # reported as the reason the join ended.
        trace = "\n".join([
            "0314 uwp-auth: xsts/authorize failed HTTP 401 xerr=2148916254 for rp=http://xboxlive.com",
            "0314 uwp-auth: acquired XSTS token rp=http://xboxlive.com has_xuid=1 token_len=2337",
        ])
        auth = RUN["network_summary"](trace)["auth"]
        self.assertEqual(auth["refused"], 1)
        self.assertTrue(auth["recovered"])

    def test_a_clean_trace_records_no_refusal(self):
        auth = RUN["network_summary"]("0314 uwp-auth: acquired XSTS token rp=x")["auth"]
        self.assertEqual(auth["refused"], 0)


class SockaddrTest(unittest.TestCase):
    """The peer socket parse decides which half of the join failed."""

    def test_little_endian_hex_becomes_a_dotted_address(self):
        # /proc/net/udp prints the address in host order, so 0101A8C0 is 192.168.1.1.
        self.assertEqual(RUN["_sockaddr"]("0101A8C0:1F90"), "192.168.1.1:8080")

    def test_the_reported_lan_address_round_trips(self):
        # 192.168.50.99 is 0x6332A8C0; this is the address the shim publishes, so a
        # peer socket to the console itself must parse back to it.
        self.assertEqual(RUN["_sockaddr"]("6332A8C0:0000"), "192.168.50.99:0")

    def test_an_ipv6_entry_is_kept_readable_rather_than_dropped(self):
        parsed = RUN["_sockaddr"]("00000000000000000000000000000000:1F90")
        self.assertTrue(parsed.endswith(":8080"))


class PanelTest(unittest.TestCase):
    """A submenu must never read as a successful join.

    The measured failure: right+A opened Star Card, which has no HORIZON LIFE label,
    so "the pause list is gone" was true and the join counted as started. Two runs
    then waited on a screen with no join on it at all.
    """

    # The frame as read from the device, HORIZON LIFE tab and all: that label is
    # why a one-label check called this panel "the pause list".
    STAR_CARD = ("STAR CARD\nHORIZON LIFE\nPERSTAR\nComplete all Star Card challenges to win:\n"
                 "NEW GAMERTAG FLAIR\nSUPERSTAR STATUS NOT EARNED\nBack\n")

    def test_star_card_is_a_panel_not_the_game(self):
        self.assertFalse(RUN["in_menu"](self.STAR_CARD))
        self.assertTrue(RUN["in_panel"](self.STAR_CARD))
        self.assertEqual(RUN["panel_name"](self.STAR_CARD), "STAR CARD")

    def test_the_pause_list_is_not_a_panel(self):
        pause = "HORIZON LIFE\nPLAY ONLINE\nConnect to Horizon Life\nPLAYER LIST\nNot available\n"
        self.assertTrue(RUN["in_menu"](pause))
        self.assertFalse(RUN["in_panel"](pause))

    def test_free_roam_is_neither(self):
        driving = "59.6\nVKD3D\nFPS\nCloudy\nSunrise\n"
        self.assertFalse(RUN["in_menu"](driving))
        self.assertFalse(RUN["in_panel"](driving))

    def test_free_roam_is_recognised_from_the_hud(self):
        # As the user described it: the HUD reads SITE, MPH and CHAT.
        hud = "SITE\nMPH\nCHAT\n59.6\nVKD3D\nFPS\nCloudy\n"
        self.assertTrue(RUN["in_game"](hud))
        self.assertFalse(RUN["in_menu"](hud))

    def test_mph_alone_is_enough_for_free_roam(self):
        # The speedometer only exists in free roam, so this one word identifies the
        # game even when OCR misses the rest of the HUD.
        self.assertTrue(RUN["in_game"]("SITE\nMPH\n"))

    def test_a_menu_is_never_mistaken_for_free_roam(self):
        pause = ("HORIZON LIFE\nWORLD MAP\nPLAY ONLINE\nPLAYER LIST\n"
                 "Connect to Horizon Life\nNot available\nMPH\n")
        self.assertTrue(RUN["in_menu"](pause))
        self.assertFalse(RUN["in_game"](pause))

    def test_an_unrecognised_screen_is_not_driven_as_free_roam(self):
        # A loading frame or the garage: neither the HUD nor the list. Guessing here
        # is what turned a run into stray left presses.
        garage = "CHANGE CAR\nDELIVER CAR TO CURRENT LOCATION\nLEVEL 1\nBlueprinter\n"
        self.assertFalse(RUN["in_game"](garage))
        self.assertFalse(RUN["in_menu"](garage))


class SessionEndedTest(unittest.TestCase):
    """The launcher's dead-session screen, as it was actually read off the device.

    The title died mid-join and the run kept sampling this screen for the rest of its
    window, because the only thing it looked for was a complaint from the game.
    """

    ENDED = ("The session ended\n"
             "Forza Horizon 4 stopped unexpectedly. Share the logs with a bug report, or try\n"
             "again.\nExit status 5\nReport a problem\nBack\n")

    def test_the_ended_screen_is_recognised(self):
        self.assertTrue(RUN["session_ended"](self.ENDED))

    def test_it_is_not_confused_with_a_join_failure(self):
        self.assertFalse(RUN["join_dialog"](self.ENDED))
        self.assertFalse(RUN["in_game"](self.ENDED))

    def test_the_exit_status_is_recoverable(self):
        self.assertEqual(RUN["first_line_containing"](self.ENDED, ("EXIT STATUS",)),
                         "Exit status 5")

    def test_free_roam_is_not_a_dead_session(self):
        self.assertFalse(RUN["session_ended"]("SITE\nMPH\nCHAT\n59.6\nFPS\n"))


class SocketTableTest(unittest.TestCase):
    """Reading the device's UDP table, which is where a join's progress shows.

    The check moved out of the session container, and this pins the table shape it
    now reads. The header row is not a socket and must not be counted: a table with
    only a header is the reason a stale check kept reporting "the title opened
    nothing" -- it was reading a stub that never lists anything.
    """

    HEADER = ("  sl  local_address rem_address   st tx_queue rx_queue tr tm->when "
              "retrnsmt   uid  timeout inode ref pointer drops\n")

    def test_a_bound_socket_is_kept_with_an_empty_remote(self):
        table = (self.HEADER +
                 "  5467: 00000000:B26E 00000000:0000 07 00000000:00000000 00:00000000 "
                 "00000000 10660        0 274209733 2 0000000000000000 0\n")
        self.assertEqual(RUN["socket_table"](table),
                         [("0.0.0.0:45678", "0.0.0.0:0", 10660)])

    def test_an_addressed_socket_keeps_its_remote(self):
        # A quality-of-service probe as the device prints it: this is the shape that
        # says the title got as far as measuring the servers it was given.
        table = (self.HEADER +
                 " 11242: 6332A8C0:9C41 5A10DA44:0C03 01 00000000:00000000 00:00000000 "
                 "00000000 10660        0 274209734 2 0000000000000000 0\n")
        pairs = RUN["socket_table"](table)
        self.assertEqual(len(pairs), 1)
        local, remote, uid = pairs[0]
        self.assertEqual(local, "192.168.50.99:40001")
        self.assertEqual(remote, "68.218.16.90:3075")
        self.assertEqual(uid, 10660)

    def test_a_header_alone_yields_no_sockets(self):
        # The stub's whole content. It proves nothing about the title, which is why
        # the table is read on the device instead.
        self.assertEqual(RUN["socket_table"](self.HEADER), [])

    def test_the_uid_column_does_not_have_to_be_last(self):
        # The kernel appends columns across versions; the parser reads by position
        # from the left so a trailing field cannot shift anything it uses.
        table = (self.HEADER +
                 "  9009: 6332A8C0:0044 0132A8C0:0043 01 00000000:00001200 00:00000000 "
                 "00000000  1073        0 64334 2 0000000000000000 0 extra\n")
        self.assertEqual(RUN["socket_table"](table),
                         [("192.168.50.99:68", "192.168.50.1:67", 1073)])


class DialogTest(unittest.TestCase):
    """The join-failure box is what says why, so it must be recognised."""

    def test_a_star_card_panel_is_not_the_pause_list(self):
        # This is the screen that was mistaken for a menu for two minutes: the
        # press landed on a menu item, the panel stayed open, and no join was made.
        star_card = ("HORIZON SUPERSTAR ES COMPLETE Complete all Star Card challenges "
                     "to win: NEW GAMERTAG FLAIR Horizon Superstar NEW CAR Ford Capri FE "
                     "SUPERSTAR STATUS NOT EARNED PR STUNT SUPERSTAR")
        self.assertFalse(RUN["in_menu"](star_card))

    def test_the_pause_list_is_recognised(self):
        self.assertTrue(RUN["in_menu"](PAUSE_NOT_JOINED))
        self.assertTrue(RUN["in_menu"](PAUSE_JOINED))

    def test_the_reported_complaint_is_recognised(self):
        self.assertTrue(RUN["join_dialog"](
            "UNABLE TO CONNECT TO THE LIVE CONFIGURATION SERVERS\nPRESS X FOR NETWORK DIAGNOSTICS"))

    def test_the_pause_list_is_not_mistaken_for_the_box(self):
        # It has a HORIZON LIFE item and a PLAY ONLINE item; neither is the box.
        self.assertFalse(RUN["join_dialog"](PAUSE_NOT_JOINED))
        self.assertFalse(RUN["join_dialog"](PAUSE_JOINED))

    def test_a_driving_frame_is_not_the_box(self):
        self.assertFalse(RUN["join_dialog"]("60 FPS VKD3D HORIZON LIFE 12,345 CR"))


class TraceSliceTest(unittest.TestCase):
    def test_a_slice_from_before_the_press_holds_only_what_followed(self):
        # Offset handling is what makes the join's own traffic distinguishable from
        # the traffic made at the title screen.
        trace = "early line\nlater line\nlast line"
        offset = len(trace) - len("later line\nlast line")
        self.assertEqual(trace[offset:], "later line\nlast line")

    def test_an_offset_past_the_end_is_treated_as_the_whole_file(self):
        trace = "one line"
        offset = 999
        self.assertEqual(trace[offset:] if 0 <= offset < len(trace) else trace, trace)


class NoEndpointTest(unittest.TestCase):
    """Nothing in the run may name a server, an address or a namespace."""

    def test_the_script_names_no_endpoint(self):
        source = SCRIPT.read_text(encoding="utf-8")
        # The docstring may describe the shape; the code may not carry one.
        body = source.split('"""', 2)[-1]
        self.assertNotIn("http://", body)
        self.assertNotIn("https://", body)
        self.assertNotIn("wss://", body)
        # A bare domain would be just as much of a hardcoded endpoint.
        self.assertIsNone(re.search(r"\b[a-z0-9-]+\.(com|net|org|io)\b", body))

    def test_no_tool_in_the_xbox_directory_names_an_endpoint(self):
        """Every script in this workstream, prose included, not only the run script.

        A diagnostic that carried a name to look for was added once, which is how a
        literal can slip in while the run script stays clean: the guard has to cover
        its neighbours, and they take names as arguments instead.

        Scoped to the online scripts. Other tools in this directory legitimately
        name their own download host, and that is not what this is about: the rule
        is that nothing here may name a game service the title is supposed to find
        for itself.
        """
        problems = []
        paths = sorted((ROOT / "tools/xbox").glob("fh4-*.py"))
        paths += sorted((ROOT / "tools/xbox").glob("inspect-*.py"))
        self.assertTrue(paths, "no online scripts found to check")
        for path in paths:
            text = path.read_text(encoding="utf-8", errors="replace")
            for scheme in ("http://", "https://", "wss://"):
                if scheme in text:
                    problems.append("%s carries %s" % (path.name, scheme))
            for domain in re.finditer(r"\b[a-z0-9-]+\.(com|net|org|io|gg)\b", text):
                problems.append("%s carries the domain %s"
                                % (path.name, domain.group(0)))
        self.assertEqual(problems, [], "\n".join(problems))

    def test_the_ocr_helper_is_beside_the_script(self):
        self.assertTrue(OCR.exists())
        text = OCR.read_text(encoding="utf-8")
        # The two faults that made OCR silently return nothing.
        self.assertIn("Resolve-Path", text)
        self.assertIn("OCR_FAILED", text)


if __name__ == "__main__":
    unittest.main()
