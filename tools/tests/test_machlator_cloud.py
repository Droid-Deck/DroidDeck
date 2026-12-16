import contextlib
import hashlib
import http.server
import io
import importlib.machinery
import importlib.util
import json
import os
import shutil
import signal
import tempfile
import threading
import time
import unittest
from pathlib import Path
from unittest import mock

BIN = Path(__file__).resolve().parents[1] / "linuxfs" / "overlay" / "usr" / "local" / "bin"
loader = importlib.machinery.SourceFileLoader("machlator_cloud", str(BIN / "droiddeck-machlator-cloud"))
spec = importlib.util.spec_from_loader("machlator_cloud", loader)
MC = importlib.util.module_from_spec(spec)
loader.exec_module(MC)

APP = 1091500
PREFIX = "%WinSavedGames%CD Projekt Red/Cyberpunk 2077/"
SAVES = "Library/Application Support/CD Projekt Red/Cyberpunk 2077/saves"


class FakeCloud:
    """The Cloud service methods the helper calls, over files kept in memory; uploads arrive over HTTP like Steam's."""

    def __init__(self, tmp):
        self.files, self.calls, self.blobs = {}, [], tmp / "blobs"
        self.paths, self.serial, self.platforms = {}, 0, {}
        self.blobs.mkdir()
        cloud = self

        class Put(http.server.BaseHTTPRequestHandler):
            def do_PUT(self):
                cloud.received = self.rfile.read(int(self.headers["Content-Length"]))
                self.send_response(500 if cloud.refuse_transfers else 200)
                self.end_headers()

            def log_message(self, *a):
                pass

        self.server = http.server.HTTPServer(("127.0.0.1", 0), Put)
        threading.Thread(target=self.server.serve_forever, daemon=True).start()

    def put(self, name, data, ts=1000, platforms=("Windows",)):
        # Steam's download URLs stop working once the file is replaced.
        if name in self.paths:
            self.paths[name].unlink(missing_ok=True)
        self.serial += 1
        blob = self.paths[name] = self.blobs / str(self.serial)
        blob.write_bytes(data)
        self.files[name] = (data, ts, blob.as_uri())
        self.platforms[name] = list(platforms)

    @staticmethod
    def named(mask):
        return ["Windows"] if mask == 1 else ["All"]

    steam_id = "76561198000000001"
    refuse_transfers = False
    open_batch = begun = kill_at = None
    kill_with = MC.Stopped
    batches = busy = 0

    def enabled(self, appid):
        return True

    def account(self):
        return self.steam_id

    def evaluate(self, expression):
        self.evaluated = getattr(self, "evaluated", []) + [expression]
        return False

    def call(self, method, body):
        req = MC.unpb(body)
        self.calls.append(method)
        if method == "Cloud.EnumerateUserFiles#1":
            out = b""
            for name, (data, ts, url) in sorted(self.files.items()):
                out += MC.pb((1, MC.pb((3, name), (4, ts), (5, len(data)), (6, url), (9, self.platforms[name]),
                                       (10, hashlib.sha1(data).hexdigest()))))
            return MC.unpb(out + MC.pb((2, len(self.files))))
        if method == "Cloud.BeginAppUploadBatch#1":
            # One upload at a time: a batch left open, or a file begun and never committed, refuses the next.
            if self.open_batch or self.begun or self.busy > 0:
                self.busy -= 1
                error = MC.SteamError("too many pending")
                error.eresult = 108
                raise error
            self.batch = [MC.text({1: [n]}, 1) for n in req.get(3, [])]
            self.batches += 1
            self.open_batch = 76 + self.batches
            return {1: [self.open_batch]}
        if method == "Cloud.ClientBeginFileUpload#1":
            self.uploading = MC.text(req, 6)
            self.ts = MC.first(req, 5)
            self.mask = MC.first(req, 7)
            held = self.files.get(self.uploading)
            # A file the cloud already holds is refused as a duplicate, and its platform tags still change.
            if held and hashlib.sha1(held[0]).digest() == MC.first(req, 4):
                self.platforms[self.uploading] = self.named(self.mask)
                error = MC.SteamError("duplicate")
                error.eresult = 29
                raise error
            block = MC.pb((1, "127.0.0.1:%d" % self.server.server_port), (2, "/blob"), (3, False), (4, 4),
                          (6, 0), (7, MC.first(req, 2)))
            self.begun = self.uploading
            if self.kill_at == self.uploading:
                raise self.kill_with("stopped")
            return MC.unpb(MC.pb((2, block)))
        if method == "Cloud.ClientCommitFileUpload#1":
            if self.begun == MC.text(req, 4):
                self.begun = None
            if not MC.first(req, 1):
                return {1: [0]}
            self.put(self.uploading, self.received, self.ts, self.named(self.mask))
            return {1: [1]}
        if method == "Cloud.ClientDeleteFile#1":
            self.files.pop(MC.text(req, 2))
            return {}
        if method == "Cloud.CompleteAppUploadBatchBlocking#1":
            self.completed = MC.first(req, 3)
            if MC.first(req, 2) == self.open_batch:
                self.open_batch = None
            return {}
        raise AssertionError(method)


class SyncTest(unittest.TestCase):
    def setUp(self):
        self.tmp = Path(tempfile.mkdtemp())
        self.addCleanup(shutil.rmtree, self.tmp, ignore_errors=True)
        self.cloud = FakeCloud(self.tmp)
        self.addCleanup(self.cloud.server.server_close)
        self.addCleanup(self.cloud.server.shutdown)
        self.data = self.tmp / "machlator"
        (self.data / "windows-cloud").mkdir(parents=True)
        (self.data / "windows-cloud/account").write_text(self.cloud.steam_id)
        self.saves = self.data / "home" / SAVES
        self.log = io.StringIO()

    def sync(self):
        self.cloud.calls.clear()
        self.log = io.StringIO()
        with contextlib.redirect_stdout(self.log):
            MC.Sync(self.data, APP, self.cloud).run()

    def test_the_pcs_saves_are_linked_into_the_mac_home_and_left_out_of_its_cloud_copy(self):
        self.cloud.put(PREFIX + "ManualSave-1/sav.dat", b"pc save")
        self.cloud.put(PREFIX + "user.gls", b"pc user")
        self.cloud.put("machlator-home.mlrcloud", b"home")
        self.saves.mkdir(parents=True)
        (self.saves / "user.gls").write_bytes(b"first run")
        self.sync()
        save = self.saves / "ManualSave-1" / "sav.dat"
        self.assertTrue(save.is_symlink())
        self.assertEqual(save.read_bytes(), b"pc save")
        # Files beside the save folders are each platform's own settings: neither side's replaces the other's.
        self.assertEqual((self.saves / "user.gls").read_bytes(), b"first run")
        self.assertEqual(self.cloud.files[PREFIX + "user.gls"][0], b"pc user")
        self.assertNotIn("Cloud.BeginAppUploadBatch#1", self.cloud.calls)
        self.assertNotIn(PREFIX + "machlator-home.mlrcloud", self.cloud.files)

    def test_reading_saves_does_not_retag_saves_or_settings(self):
        everywhere = ("All",)
        self.cloud.put(PREFIX + "ManualSave-1/sav.dat", b"pc save", 1234, everywhere)
        self.cloud.put(PREFIX + "user.gls", b"pc user", 1234, everywhere)
        self.cloud.put("machlator-home.mlrcloud", b"home", 1234, everywhere)
        self.cloud.received = None
        self.sync()
        self.assertTrue(all(tags == ["All"] for tags in self.cloud.platforms.values()))
        self.assertNotIn("Cloud.BeginAppUploadBatch#1", self.cloud.calls)
        (self.saves / "ManualSave-1/sav.dat").write_bytes(b"edited")
        self.sync()
        self.assertEqual(self.cloud.platforms[PREFIX + "ManualSave-1/sav.dat"], ["All"])

    def test_a_save_not_fetched_yet_keeps_its_tags_so_steam_still_shows_it_waiting(self):
        self.cloud.put(PREFIX + "ManualSave-1/sav.dat", b"pc save", 1234, ("All",))
        self.cloud.paths[PREFIX + "ManualSave-1/sav.dat"].unlink()
        self.sync()
        self.assertFalse((self.saves / "ManualSave-1" / "sav.dat").exists())
        self.assertEqual(self.cloud.platforms[PREFIX + "ManualSave-1/sav.dat"], ["All"])

    def test_a_save_made_here_is_tagged_for_windows(self):
        self.saves.mkdir(parents=True)
        new = self.saves / "ManualSave-2" / "sav.dat"
        new.parent.mkdir()
        new.write_bytes(b"made on the handheld")
        self.sync()
        self.assertEqual(self.cloud.platforms[PREFIX + "ManualSave-2/sav.dat"], ["Windows"])

    def test_a_save_made_here_goes_to_the_cloud_under_its_windows_name(self):
        self.cloud.put(PREFIX + "ManualSave-1/sav.dat", b"pc save")
        self.sync()
        new = self.saves / "ManualSave-2" / "sav.dat"
        new.parent.mkdir()
        new.write_bytes(b"made on the handheld")
        self.sync()
        self.assertEqual(self.cloud.files[PREFIX + "ManualSave-2/sav.dat"][0], b"made on the handheld")
        self.assertEqual(self.cloud.completed, MC.EOK)
        self.assertTrue(new.is_symlink())
        self.sync()
        self.assertNotIn("Cloud.BeginAppUploadBatch#1", self.cloud.calls)

    def test_a_save_overwritten_here_through_its_link_or_replaced_goes_up(self):
        self.cloud.put(PREFIX + "AutoSave-0/sav.dat", b"pc 1")
        self.cloud.put(PREFIX + "AutoSave-1/sav.dat", b"pc 2")
        self.sync()
        (self.saves / "AutoSave-0" / "sav.dat").write_bytes(b"written through")
        replaced = self.saves / "AutoSave-1" / "sav.dat"
        replaced.unlink()
        replaced.write_bytes(b"replaced")
        self.sync()
        self.assertEqual(self.cloud.files[PREFIX + "AutoSave-0/sav.dat"][0], b"written through")
        self.assertEqual(self.cloud.files[PREFIX + "AutoSave-1/sav.dat"][0], b"replaced")
        self.assertEqual((self.saves / "AutoSave-0" / "sav.dat").read_bytes(), b"written through")
        self.assertEqual(replaced.read_bytes(), b"replaced")
        self.assertNotIn("fetching", self.log.getvalue())

    def test_a_newer_pc_save_replaces_the_one_here(self):
        self.cloud.put(PREFIX + "AutoSave-0/sav.dat", b"pc 1")
        self.sync()
        self.cloud.put(PREFIX + "AutoSave-0/sav.dat", b"pc 2", ts=2000)
        self.sync()
        self.assertEqual((self.saves / "AutoSave-0" / "sav.dat").read_bytes(), b"pc 2")
        self.assertNotIn("Cloud.BeginAppUploadBatch#1", self.cloud.calls)

    def test_changed_on_both_sides_the_newer_wins_and_the_other_is_kept(self):
        self.cloud.put(PREFIX + "AutoSave-0/sav.dat", b"pc 1")
        self.sync()
        save = self.saves / "AutoSave-0" / "sav.dat"
        save.write_bytes(b"handheld")
        os.utime(save, (5000, 5000))
        self.cloud.put(PREFIX + "AutoSave-0/sav.dat", b"pc 2", ts=2000)
        self.sync()
        self.assertEqual(self.cloud.files[PREFIX + "AutoSave-0/sav.dat"][0], b"handheld")
        kept = list((self.data / "windows-cloud" / "conflicts").rglob("sav.dat.*"))
        self.assertEqual([k.read_bytes() for k in kept], [b"pc 2"])

    def test_an_older_copy_put_back_over_the_link_never_replaces_the_clouds(self):
        self.cloud.put(PREFIX + "QuickSave-1/sav.dat", b"pc 2", ts=3000)
        self.sync()
        # Machlator's home archive from another device restores the save that device made before the PC's.
        save = self.saves / "QuickSave-1" / "sav.dat"
        save.unlink()
        save.write_bytes(b"handheld 1")
        os.utime(save, (2000, 2000))
        self.sync()
        self.assertEqual(self.cloud.files[PREFIX + "QuickSave-1/sav.dat"][0], b"pc 2")
        self.assertEqual(save.read_bytes(), b"pc 2")
        self.assertTrue(save.is_symlink())
        kept = list((self.data / "windows-cloud" / "conflicts").rglob("sav.dat.*"))
        self.assertEqual([k.read_bytes() for k in kept], [b"handheld 1"])
        self.sync()
        self.assertIn(PREFIX + "QuickSave-1/sav.dat", self.cloud.files)

    def test_a_save_stays_in_its_slot_until_the_clouds_newer_copy_is_here(self):
        name = PREFIX + "QuickSave-1/sav.dat"
        self.cloud.put(name, b"pc 1", ts=1000)
        self.sync()
        save = self.saves / "QuickSave-1" / "sav.dat"
        save.unlink()
        save.write_bytes(b"handheld")
        os.utime(save, (2000, 2000))
        self.cloud.put(name, b"pc 2", ts=3000)
        self.cloud.paths[name].unlink()
        self.sync()
        self.sync()
        self.assertEqual(save.read_bytes(), b"handheld")
        self.assertFalse((self.data / "windows-cloud" / "conflicts").exists())
        self.cloud.put(name, b"pc 2", ts=3000)
        self.sync()
        self.assertEqual(save.read_bytes(), b"pc 2")
        kept = list((self.data / "windows-cloud" / "conflicts").rglob("sav.dat.*"))
        self.assertEqual([k.read_bytes() for k in kept], [b"handheld"])

    def test_a_refused_transfer_leaves_the_clouds_copy_as_it_was(self):
        self.cloud.put(PREFIX + "ManualSave-1/sav.dat", b"one")
        self.sync()
        save = self.saves / "ManualSave-1" / "sav.dat"
        save.write_bytes(b"played")
        self.cloud.refuse_transfers = True
        with self.assertRaises(MC.SteamError):
            self.sync()
        self.assertEqual(self.cloud.files[PREFIX + "ManualSave-1/sav.dat"][0], b"one")
        self.cloud.refuse_transfers = False
        self.sync()
        self.assertEqual(self.cloud.files[PREFIX + "ManualSave-1/sav.dat"][0], b"played")

    def test_a_cloud_name_that_would_leave_the_cache_is_not_synced(self):
        sync = MC.Sync(self.data, APP, self.cloud)
        for bad in ("../sav.dat", "ManualSave-1/..", "./sav.dat", "ManualSave-1//sav.dat", "sav.dat"):
            self.assertIsNone(sync.home_path(PREFIX + bad), bad)
        # A save's own "%" stays in its cache name, so no part can turn into "." or ".." there.
        files = self.data / "windows-cloud" / "files"
        for name in (".%./sav.dat", "ManualSave-1/%.%.%", "ManualSave-1/100%.dat"):
            self.assertIsNotNone(sync.home_path(PREFIX + name), name)
            self.assertEqual(os.path.normpath(sync.cache_path(PREFIX + name)), str(sync.cache_path(PREFIX + name)))
            self.assertTrue(str(sync.cache_path(PREFIX + name)).endswith(name.replace("/", os.sep)))
            self.assertIn(files, sync.cache_path(PREFIX + name).parents)

    def test_saves_whose_names_differ_only_by_a_percent_sign_keep_their_own_copies(self):
        for name, data in (("100%.dat", b"with"), ("100.dat", b"without")):
            path = self.saves / "ManualSave-1" / name
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_bytes(data)
        self.sync()
        self.sync()
        self.assertEqual(self.cloud.files[PREFIX + "ManualSave-1/100%.dat"][0], b"with")
        self.assertEqual(self.cloud.files[PREFIX + "ManualSave-1/100.dat"][0], b"without")
        self.assertEqual((self.saves / "ManualSave-1" / "100%.dat").read_bytes(), b"with")
        self.assertEqual((self.saves / "ManualSave-1" / "100.dat").read_bytes(), b"without")

    def test_a_newer_cloud_copy_that_cannot_be_linked_leaves_the_save_in_its_slot(self):
        name = PREFIX + "QuickSave-1/sav.dat"
        self.cloud.put(name, b"pc 1", ts=1000)
        self.sync()
        save = self.saves / "QuickSave-1" / "sav.dat"
        save.unlink()
        save.write_bytes(b"handheld")
        os.utime(save, (2000, 2000))
        self.cloud.put(name, b"pc 2", ts=3000)
        with mock.patch.object(MC.os, "symlink", side_effect=OSError("links unavailable")):
            self.sync()
        self.assertEqual(save.read_bytes(), b"handheld")
        self.assertEqual(list((self.data / "windows-cloud" / "conflicts").rglob("sav.dat.*")), [])
        self.sync()
        self.assertEqual(save.read_bytes(), b"pc 2")
        kept = list((self.data / "windows-cloud" / "conflicts").rglob("sav.dat.*"))
        self.assertEqual([k.read_bytes() for k in kept], [b"handheld"])

    def test_a_save_dated_before_1970_still_goes_up(self):
        with self.assertRaises(ValueError):
            MC.varint(-1)
        self.assertEqual(MC.varint(0), bytes([0]))
        save = self.saves / "ManualSave-1" / "sav.dat"
        save.parent.mkdir(parents=True)
        save.write_bytes(b"old clock")
        os.utime(save, (-1, -1))
        self.sync()
        self.assertEqual(self.cloud.files[PREFIX + "ManualSave-1/sav.dat"][:2], (b"old clock", 0))

    def test_links_work_when_the_data_folder_is_named_relatively(self):
        self.cloud.put(PREFIX + "ManualSave-1/sav.dat", b"one")
        here = os.getcwd()
        self.addCleanup(os.chdir, here)
        os.chdir(self.tmp)
        with contextlib.redirect_stdout(self.log):
            MC.Sync("machlator", APP, self.cloud).run()
        os.chdir(here)
        self.assertEqual((self.saves / "ManualSave-1" / "sav.dat").read_bytes(), b"one")

    def new_save(self):
        self.cloud.put(PREFIX + "ManualSave-1/sav.dat", b"one")
        self.sync()
        for name, data in (("metadata.9.json", b"{}"), ("sav.dat", b"played")):
            path = self.saves / "ManualSave-2" / name
            path.parent.mkdir(exist_ok=True)
            path.write_bytes(data)
        return PREFIX + "ManualSave-2/sav.dat"

    def test_a_sync_killed_while_sending_is_closed_at_steam_by_the_next_one(self):
        name = self.new_save()

        class Killed(BaseException):
            pass

        self.cloud.kill_at, self.cloud.kill_with = name, Killed
        with mock.patch.object(MC.Sync, "close_open", lambda *a: None), self.assertRaises(Killed):
            self.sync()
        self.assertTrue(self.cloud.open_batch and self.cloud.begun)
        self.cloud.kill_at = None
        self.sync()
        self.assertIn("an earlier sync was stopped while sending", self.log.getvalue())
        self.assertEqual(self.cloud.files[name][0], b"played")
        self.assertEqual((self.cloud.open_batch, self.cloud.begun), (None, None))
        self.assertFalse((self.data / "windows-cloud" / "upload").exists())

    def test_a_sync_stopped_while_sending_leaves_nothing_open_at_steam(self):
        name = self.new_save()
        self.cloud.kill_at = name
        with self.assertRaises(MC.Stopped):
            self.sync()
        self.assertEqual((self.cloud.open_batch, self.cloud.begun), (None, None))
        self.assertFalse((self.data / "windows-cloud" / "upload").exists())
        self.assertNotIn(name, self.cloud.files)
        self.cloud.kill_at = None
        self.sync()
        self.assertEqual(self.cloud.files[name][0], b"played")

    def test_a_batch_that_cannot_be_recorded_is_closed_at_once(self):
        name = self.new_save()

        def full(*a):
            raise OSError("no space")

        with mock.patch.object(MC.Sync, "note_open", full), self.assertRaises(OSError):
            self.sync()
        self.assertEqual((self.cloud.open_batch, self.cloud.begun), (None, None))
        self.assertFalse(MC.UPLOAD_OPEN[0])
        self.sync()
        self.assertEqual(self.cloud.files[name][0], b"played")

    def test_a_batch_is_closed_though_what_was_sent_cannot_be_written_down(self):
        name = self.new_save()
        real = MC.Sync.save_state

        def full(sync):
            if "Cloud.ClientCommitFileUpload#1" in self.cloud.calls:
                raise OSError("no space")
            real(sync)

        with mock.patch.object(MC.Sync, "save_state", full), self.assertRaises(OSError):
            self.sync()
        self.assertEqual((self.cloud.open_batch, self.cloud.begun), (None, None))
        self.assertEqual(self.cloud.files[name][0], b"played")

    def test_unowned_legacy_home_cannot_overwrite_the_first_account_to_launch(self):
        (self.data / "windows-cloud/account").unlink()
        name = PREFIX + "ManualSave-1/sav.dat"
        self.cloud.put(name, b"account B")
        save = self.saves / "ManualSave-1/sav.dat"
        save.parent.mkdir(parents=True)
        save.write_bytes(b"legacy A")
        self.sync()
        self.assertEqual(self.cloud.calls, [])
        self.assertEqual(save.read_bytes(), b"legacy A")
        self.assertEqual(self.cloud.files[name][0], b"account B")
        self.assertFalse((self.data / "windows-cloud/account").exists())

    def test_disabled_cloud_does_not_transfer_or_change_saves(self):
        self.cloud.put(PREFIX + "ManualSave-1/sav.dat", b"cloud")
        with mock.patch.object(self.cloud, "enabled", return_value=False):
            self.sync()
        self.assertFalse(self.saves.exists())
        self.assertEqual(self.cloud.calls, [])

    def test_newer_partial_cloud_slot_does_not_remove_local_files(self):
        name = PREFIX + "QuickSave-1/"
        for file in ("sav.dat", "metadata.9.json"):
            self.cloud.put(name + file, b"original")
        self.sync()
        self.cloud.put(name + "sav.dat", b"remote", 5000)
        del self.cloud.files[name + "metadata.9.json"]
        sync = MC.Sync(self.data, APP, self.cloud)
        sync.run()
        self.assertTrue(sync.incomplete)
        for file in ("sav.dat", "metadata.9.json"):
            self.assertEqual(sync.home_path(name + file).read_bytes(), b"original")

        shutil.rmtree(self.saves)
        sync = MC.Sync(self.data, APP, self.cloud)
        sync.run()
        self.assertTrue(sync.incomplete)
        self.assertFalse(self.saves.exists())

    def test_a_partial_batch_resumes_when_its_committed_member_is_newer(self):
        name = self.new_save()
        os.utime(self.saves / "ManualSave-2/sav.dat", (100, 100))
        self.cloud.kill_at = name
        with self.assertRaises(MC.Stopped):
            self.sync()
        self.assertIn(PREFIX + "ManualSave-2/metadata.9.json", self.cloud.files)
        self.cloud.kill_at = None
        self.sync()
        self.assertEqual(self.cloud.files[name][0], b"played")

    def test_partial_overwrite_does_not_pair_new_metadata_with_old_game_data(self):
        names = [PREFIX + "ManualSave-1/" + n for n in ("metadata.9.json", "sav.dat")]
        for name in names:
            self.cloud.put(name, b"old", ts=2500)
        self.sync()
        for name, ts in zip(names, (3000, 2000)):
            path = self.saves / "ManualSave-1" / name.split("/")[-1]
            path.write_bytes(b"new")
            os.utime(path, (ts, ts))
        self.cloud.kill_at = names[1]
        with self.assertRaises(MC.Stopped):
            self.sync()
        self.assertEqual([self.cloud.files[n][0] for n in names], [b"new", b"old"])
        self.cloud.kill_at = None
        other = self.saves / "ManualSave-2/sav.dat"
        other.parent.mkdir()
        other.write_bytes(b"other")
        local_sha = MC.Sync.local_sha
        with mock.patch.object(MC.Sync, "local_sha", lambda s, p: None if p == path else local_sha(s, p)):
            self.sync()
        self.assertEqual(self.cloud.files[PREFIX + "ManualSave-2/sav.dat"][0], b"other")
        self.assertEqual(self.cloud.files[names[1]][0], b"old")
        self.sync()
        self.assertEqual([self.cloud.files[n][0] for n in names], [b"new", b"new"])
        self.assertEqual((self.saves / "ManualSave-1/sav.dat").read_bytes(), b"new")

    def test_a_failed_initial_bind_can_retry_in_the_same_id_directory(self):
        data = self.tmp / ("machlator-" + self.cloud.steam_id)
        (data / "windows-cloud").mkdir(parents=True)
        (data / "home").mkdir()
        sync = MC.Sync(data, APP, self.cloud)
        sync.run()
        self.assertFalse(sync.incomplete)
        self.assertEqual(sync.owner_path.read_text().strip(), self.cloud.steam_id)

    def test_disabling_cloud_before_an_upload_prevents_the_batch(self):
        name = self.new_save()
        with mock.patch.object(self.cloud, "enabled", side_effect=[True, False]), self.assertRaises(MC.SteamError):
            self.sync()
        self.assertNotIn(name, self.cloud.files)
        self.assertNotIn("Cloud.BeginAppUploadBatch#1", self.cloud.calls)

    def test_new_account_home_cannot_be_claimed_after_an_account_switch(self):
        data = self.tmp / ("machlator-" + self.cloud.steam_id)
        self.cloud.steam_id = "76561198000000002"
        sync = MC.Sync(data, APP, self.cloud)
        sync.run()
        self.assertTrue(sync.incomplete)
        self.assertFalse(data.exists())

    def test_a_slot_with_a_failed_transfer_is_retried_as_a_unit(self):
        names = [PREFIX + "QuickSave-1/" + f for f in ("sav.dat", "metadata.9.json")]
        for name in names:
            self.cloud.put(name, b"old")
        self.sync()
        for name in names:
            self.cloud.put(name, b"new", 2000)
        self.cloud.paths[names[1]].unlink()
        sync = MC.Sync(self.data, APP, self.cloud)
        sync.run()
        self.assertTrue(sync.incomplete)
        self.assertEqual([sync.home_path(n).read_bytes() for n in names], [b"old", b"old"])
        self.cloud.put(names[1], b"new", 2000)
        self.sync()
        self.assertEqual([sync.home_path(n).read_bytes() for n in names], [b"new", b"new"])

    def test_a_newer_cloud_copy_of_a_save_written_through_its_link_keeps_this_devices_copy(self):
        name = PREFIX + "ManualSave-1/sav.dat"
        self.cloud.put(name, b"one")
        self.sync()
        save = self.saves / "ManualSave-1" / "sav.dat"
        save.write_bytes(b"written through")
        os.utime(save, (2000, 2000), follow_symlinks=False)
        os.utime(save, (2000, 2000))
        self.cloud.put(name, b"pc again", ts=3000)

        def no_links(*a):
            raise OSError("no links here")

        with mock.patch.object(MC.Sync, "link", no_links):
            self.sync()
        self.assertEqual(save.read_bytes(), b"pc again")
        kept = [p.read_bytes() for p in (self.data / "windows-cloud" / "conflicts").rglob("*") if p.is_file()]
        self.assertEqual(kept, [b"written through"])

    def test_a_stop_while_steam_opens_a_batch_waits_for_its_id_then_closes_it(self):
        name = self.new_save()
        real = self.cloud.call

        def stopped_meanwhile(method, body):
            reply = real(method, body)
            if method == "Cloud.BeginAppUploadBatch#1":
                MC.stop(signal.SIGTERM, None)
                self.assertTrue(self.cloud.open_batch)
            return reply

        handlers = {each: signal.getsignal(each) for each in (signal.SIGTERM, signal.SIGINT, signal.SIGHUP)}
        self.addCleanup(lambda: [signal.signal(each, handler) for each, handler in handlers.items()])
        with mock.patch.object(self.cloud, "call", stopped_meanwhile), self.assertRaises(MC.Stopped):
            self.sync()
        self.assertEqual((self.cloud.open_batch, self.cloud.begun), (None, None))
        self.assertNotIn(name, self.cloud.files)
        self.assertEqual(MC.STOP_HELD[0], False)

    def test_a_sync_that_left_something_for_later_says_so_to_whoever_asked(self):
        name = self.new_save()
        real = self.cloud.call

        def unconfirmed(method, body):
            if method == "Cloud.CompleteAppUploadBatchBlocking#1":
                raise MC.SteamError("Steam's UI did not answer in 60s")
            return real(method, body)

        with mock.patch.object(self.cloud, "call", unconfirmed), contextlib.redirect_stdout(io.StringIO()):
            sync = MC.Sync(self.data, APP, self.cloud)
            sync.run()
        self.assertTrue(sync.incomplete)
        self.assertTrue((self.data / "windows-cloud" / "upload").exists())
        with contextlib.redirect_stdout(io.StringIO()):
            sync = MC.Sync(self.data, APP, self.cloud)
            sync.run()
        self.assertFalse(sync.incomplete)
        self.assertEqual((self.cloud.open_batch, self.cloud.files[name][0]), (None, b"played"))

    def test_a_stop_ends_the_process_at_once_unless_an_upload_is_open(self):
        with mock.patch.object(MC.os, "kill") as kill, mock.patch.object(MC.signal, "signal"):
            MC.stop(MC.signal.SIGTERM, None)
            kill.assert_called_once_with(os.getpid(), MC.signal.SIGTERM)
            MC.UPLOAD_OPEN[0] = True
            self.addCleanup(MC.UPLOAD_OPEN.__setitem__, 0, False)
            with self.assertRaises(MC.Stopped):
                MC.stop(MC.signal.SIGTERM, None)

    def test_the_sync_waits_while_steam_has_an_upload_of_its_own_open(self):
        name = self.new_save()
        self.cloud.busy = 3
        with mock.patch.object(MC, "PENDING_WAIT", 0):
            self.sync()
            self.assertEqual(self.cloud.files[name][0], b"played")
            (self.saves / "ManualSave-2" / "sav.dat").unlink()
            (self.saves / "ManualSave-2" / "sav.dat").write_bytes(b"played on")
            self.cloud.busy = 99
            with self.assertRaises(MC.SteamError):
                self.sync()
        self.assertEqual(self.cloud.files[name][0], b"played")

    def test_a_mac_save_newer_than_the_pcs_goes_up_on_the_first_sync(self):
        self.cloud.put(PREFIX + "ManualSave-1/sav.dat", b"pc", ts=1000)
        save = self.saves / "ManualSave-1" / "sav.dat"
        save.parent.mkdir(parents=True)
        save.write_bytes(b"played on the mac build")
        self.sync()
        self.assertEqual(self.cloud.files[PREFIX + "ManualSave-1/sav.dat"][0], b"played on the mac build")
        kept = list((self.data / "windows-cloud" / "conflicts").rglob("sav.dat.*"))
        self.assertEqual([k.read_bytes() for k in kept], [b"pc"])

    def test_local_removals_never_delete_cloud_saves(self):
        for slot in ("ManualSave-1", "ManualSave-2"):
            self.cloud.put(PREFIX + slot + "/sav.dat", b"saved")
        self.sync()
        for path in (self.saves / "ManualSave-1", self.data / "home"):
            shutil.rmtree(path)
            self.sync()
            self.assertNotIn("Cloud.ClientDeleteFile#1", self.cloud.calls)
            self.assertEqual(len(self.cloud.files), 2)
            self.assertEqual((self.saves / "ManualSave-1/sav.dat").read_bytes(), b"saved")

    def test_a_save_copied_in_before_is_turned_into_a_link_without_an_upload(self):
        self.cloud.put(PREFIX + "ManualSave-1/sav.dat", b"pc save")
        copy = self.saves / "ManualSave-1" / "sav.dat"
        copy.parent.mkdir(parents=True)
        copy.write_bytes(b"pc save")
        self.sync()
        self.assertTrue(copy.is_symlink())
        self.assertNotIn("Cloud.BeginAppUploadBatch#1", self.cloud.calls)

    @unittest.skipUnless(hasattr(os, "fork"), "needs fork")
    def test_past_its_budget_the_fetch_goes_on_in_the_background_until_the_next_sync(self):
        for i in range(20):
            self.cloud.put(PREFIX + "ManualSave-%d/sav.dat" % i, b"save %d" % i, ts=1000 + i)
        self.cloud.put(PREFIX + "user.gls", b"pc user")
        self.cloud.calls.clear()
        gate = self.tmp / "gate"
        test = os.getpid()
        sync = MC.Sync(self.data, APP, self.cloud)
        real = sync.try_download

        def held_back(*a, **k):
            # The worker waits for the test, and ends with it.
            while not gate.exists():
                if os.getppid() != test:
                    os._exit(1)
                time.sleep(0.01)
            return real(*a, **k)

        sync.try_download = held_back
        sync.run(budget=0)
        pid = int((self.data / "windows-cloud" / "fetch.pid").read_text().split()[0])
        # The game runs meanwhile and saves into a slot still waiting for its download.
        played = self.saves / "ManualSave-19" / "sav.dat"
        played.parent.mkdir(parents=True, exist_ok=True)
        played.write_bytes(b"written in game")
        gate.touch()
        os.waitpid(pid, 0)
        self.assertFalse((self.data / "windows-cloud" / "fetch.pid").exists())
        # While the game runs, nothing it can see changes.
        self.assertFalse((self.saves / "ManualSave-0").exists())
        self.assertEqual(played.read_bytes(), b"written in game")
        # The sync after the game puts the downloads in place without fetching them again.
        self.sync()
        self.assertNotIn("fetching", self.log.getvalue())
        for i in range(19):
            self.assertEqual((self.saves / ("ManualSave-%d" % i) / "sav.dat").read_bytes(), b"save %d" % i)
        self.assertEqual(played.read_bytes(), b"written in game")
        self.assertEqual(self.cloud.files[PREFIX + "ManualSave-19/sav.dat"][0], b"written in game")
        self.assertFalse((self.saves / "user.gls").exists())
        self.assertFalse((self.data / "windows-cloud" / "staged").exists())

    def test_another_steam_accounts_saves_are_left_alone(self):
        self.cloud.put(PREFIX + "ManualSave-1/sav.dat", b"first account")
        self.sync()
        mine = self.saves / "ManualSave-2" / "sav.dat"
        mine.parent.mkdir()
        mine.write_bytes(b"not synced yet")
        self.cloud.steam_id = "76561198000000002"
        self.cloud.files.clear()
        self.cloud.put(PREFIX + "ManualSave-1/sav.dat", b"second account")
        self.sync()
        self.assertNotIn("Cloud.BeginAppUploadBatch#1", self.cloud.calls)
        self.assertEqual((self.saves / "ManualSave-1" / "sav.dat").read_bytes(), b"first account")
        self.assertIn("left alone", self.log.getvalue())

    def test_nothing_is_sent_once_the_signed_in_account_changes_during_a_sync(self):
        self.cloud.put(PREFIX + "ManualSave-1/sav.dat", b"one")
        self.sync()
        new = self.saves / "ManualSave-2" / "sav.dat"
        new.parent.mkdir()
        new.write_bytes(b"made on the handheld")
        answers = iter([self.cloud.steam_id])
        with mock.patch.object(self.cloud, "account", lambda: next(answers, "76561198000000002")):
            with self.assertRaises(MC.SteamError):
                self.sync()
        self.assertNotIn(PREFIX + "ManualSave-2/sav.dat", self.cloud.files)
        self.assertNotIn("Cloud.BeginAppUploadBatch#1", self.cloud.calls)

    @unittest.skipUnless(hasattr(os, "fork"), "needs flock")
    def test_a_sync_asked_for_in_steam_is_left_out_while_a_launch_holds_the_saves(self):
        import fcntl
        (self.data / "logs").mkdir(parents=True)
        self.cloud.put(PREFIX + "ManualSave-1/sav.dat", b"one")
        asked = ["x", "sync", "--if-free", str(self.data), str(APP)]
        with mock.patch.object(MC, "devtools_port", lambda: 1), mock.patch.object(MC, "DevTools", lambda port: self.cloud):
            with open(self.data / "logs" / "windows-cloud.lock", "a") as held:
                fcntl.flock(held, fcntl.LOCK_EX)
                with contextlib.redirect_stdout(self.log):
                    self.assertEqual(MC.main(asked), MC.BUSY)
                self.assertEqual(self.cloud.calls, [])
                self.assertIn("left to that", self.log.getvalue())
            with contextlib.redirect_stdout(self.log):
                self.assertEqual(MC.main(asked), 0)
        self.assertEqual((self.saves / "ManualSave-1" / "sav.dat").read_bytes(), b"one")
        self.assertEqual(self.cloud.evaluated, [MC.SETTLE_JS % APP])

    def test_auto_return_waits_for_the_same_folders_successful_post_game_sync(self):
        pending = self.tmp / "machlator-cloud-pending"
        pending.write_text(str(self.data))
        name = PREFIX + "ManualSave-1/sav.dat"
        self.cloud.put(name, b"saved")
        self.cloud.paths[name].unlink()
        with mock.patch.dict(os.environ, DD_LAUNCH_DIR=str(self.tmp)), mock.patch.object(MC, "devtools_port", return_value=1), \
                mock.patch.object(MC, "DevTools", return_value=self.cloud), contextlib.redirect_stdout(self.log):
            self.assertEqual(MC.sync_once(self.data, APP, None, True), 1)
            self.assertTrue(pending.exists())
            self.cloud.put(name, b"saved")
            self.assertEqual(MC.sync_once(self.data, APP, 60, False), 0)
            self.assertTrue(pending.exists())
            pending.write_text(str(self.tmp))
            self.assertEqual(MC.sync_once(self.data, APP, None, True), 0)
            self.assertTrue(pending.exists())
            pending.write_text(str(self.data))
            self.assertEqual(MC.sync_once(self.data, APP, None, True), 0)
            self.assertFalse(pending.exists())

    def test_a_sync_asked_for_in_steam_stops_fetching_once_a_launch_waits(self):
        self.cloud.put(PREFIX + "ManualSave-1/sav.dat", b"one", 1000, ("All",))
        (self.data / "logs").mkdir(parents=True)
        waiting = self.data / "logs" / "windows-cloud.waiting"
        waiting.write_text("%d\n" % os.getpid())
        sync = MC.Sync(self.data, APP, self.cloud)
        sync.yields = True
        with mock.patch.object(MC.os.path, "exists", lambda path: True), contextlib.redirect_stdout(self.log):
            sync.run()
        self.assertFalse((self.saves / "ManualSave-1" / "sav.dat").exists())
        self.assertEqual(self.cloud.platforms[PREFIX + "ManualSave-1/sav.dat"], ["All"])
        waiting.unlink()
        sync = MC.Sync(self.data, APP, self.cloud)
        sync.yields = True
        with contextlib.redirect_stdout(self.log):
            sync.run()
        self.assertEqual((self.saves / "ManualSave-1" / "sav.dat").read_bytes(), b"one")
        self.assertEqual(self.cloud.platforms[PREFIX + "ManualSave-1/sav.dat"], ["All"])

    def test_a_sync_stopped_while_it_puts_the_clouds_newer_copy_back_deletes_nothing(self):
        self.cloud.put(PREFIX + "QuickSave-1/sav.dat", b"pc 2", ts=3000)
        self.cloud.put(PREFIX + "ManualSave-1/sav.dat", b"other")
        self.sync()
        save = self.saves / "QuickSave-1" / "sav.dat"
        save.unlink()
        save.write_bytes(b"handheld 1")
        os.utime(save, (2000, 2000))
        sync = MC.Sync(self.data, APP, self.cloud)
        with mock.patch.object(sync, "save_state", side_effect=[None, KeyboardInterrupt]), self.assertRaises(KeyboardInterrupt):
            sync.run()
        self.assertEqual(save.read_bytes(), b"pc 2")
        self.sync()
        self.assertEqual(self.cloud.files[PREFIX + "QuickSave-1/sav.dat"][0], b"pc 2")
        self.assertEqual(save.read_bytes(), b"pc 2")

    def test_a_folder_that_cannot_be_read_deletes_nothing(self):
        self.cloud.put(PREFIX + "ManualSave-1/sav.dat", b"one")
        self.cloud.put(PREFIX + "ManualSave-2/sav.dat", b"two")
        self.sync()
        walk = os.walk
        unreadable = str(self.saves / "ManualSave-1")

        def partial(root, onerror=None):
            for entry in walk(root):
                if entry[0] == unreadable:
                    onerror(PermissionError(13, "Permission denied", unreadable))
                    continue
                yield entry

        with mock.patch.object(MC.os, "walk", partial):
            self.sync()
        self.assertEqual(len(self.cloud.files), 2)

    def test_a_save_whose_link_cannot_be_made_stays_in_the_home(self):
        self.sync()
        new = self.saves / "ManualSave-3" / "sav.dat"
        new.parent.mkdir(parents=True)
        new.write_bytes(b"made here")
        new.with_name("sav.dat.dd-part").mkdir()  # the link's temporary name is taken
        with self.assertRaises(OSError):
            self.sync()
        self.assertFalse(new.is_symlink())
        self.assertEqual(new.read_bytes(), b"made here")
        new.with_name("sav.dat.dd-part").rmdir()
        self.sync()
        self.assertEqual(self.cloud.files[PREFIX + "ManualSave-3/sav.dat"][0], b"made here")
        self.assertTrue(new.is_symlink())

    def test_a_leftover_worker_record_does_not_stop_the_sync(self):
        cache = self.data / "windows-cloud"
        (cache / "fetch.pid").write_text("999999999\n")
        self.cloud.put(PREFIX + "ManualSave-1/sav.dat", b"pc")
        self.sync()
        self.assertEqual((self.saves / "ManualSave-1" / "sav.dat").read_bytes(), b"pc")
        self.assertFalse((cache / "fetch.pid").exists())

    @unittest.skipUnless(hasattr(os, "fork"), "needs /proc")
    def test_a_leftover_record_whose_pid_is_now_another_process_stops_nothing(self):
        import subprocess
        import sys
        other = subprocess.Popen([sys.executable, "-c", "import time; time.sleep(30)", "droiddeck-machlator-cloud"])
        self.addCleanup(other.wait)
        self.addCleanup(other.kill)
        cache = self.data / "windows-cloud"
        (cache / "fetch.pid").write_text("%d 1\n" % other.pid)
        self.cloud.put(PREFIX + "ManualSave-1/sav.dat", b"pc")
        self.sync()
        self.assertIsNone(other.poll())
        self.assertFalse((cache / "fetch.pid").exists())
        # Its own worker is still stopped.
        (cache / "fetch.pid").write_text("%d %s\n" % (other.pid, MC.Sync.process_start(other.pid)))
        self.sync()
        self.assertIsNotNone(other.wait(timeout=10))

    def test_a_newer_save_here_stays_when_the_other_copy_cannot_be_kept(self):
        self.cloud.put(PREFIX + "AutoSave-0/sav.dat", b"pc 1")
        self.sync()
        save = self.saves / "AutoSave-0" / "sav.dat"
        save.write_bytes(b"handheld")
        os.utime(save, (5000, 5000))
        self.cloud.put(PREFIX + "AutoSave-0/sav.dat", b"pc 2", ts=2000)
        sync = MC.Sync(self.data, APP, self.cloud)
        real = sync.download

        def no_conflict_copies(name, info, target=None):
            if target is not None:
                raise OSError("disk full")
            return real(name, info, target)

        sync.download = no_conflict_copies
        sync.run()
        self.assertEqual(save.read_bytes(), b"handheld")
        self.assertEqual(self.cloud.files[PREFIX + "AutoSave-0/sav.dat"][0], b"pc 2")
        self.sync()
        self.assertEqual(self.cloud.files[PREFIX + "AutoSave-0/sav.dat"][0], b"handheld")

    def test_the_fetch_starts_with_the_newest_save_folders(self):
        self.cloud.put(PREFIX + "ManualSave-1/sav.dat", b"old", ts=1000)
        self.cloud.put(PREFIX + "ManualSave-2/sav.dat", b"new", ts=3000)
        order = []
        sync = MC.Sync(self.data, APP, self.cloud)
        real = sync.try_download
        sync.try_download = lambda n, i, t=None: (order.append(n), real(n, i, t))[1]

        class Serial:
            def __init__(self, workers):
                pass

            def __enter__(self):
                return self

            def __exit__(self, *a):
                return False

            def map(self, fn, items):
                return [fn(i) for i in items]

        with mock.patch.object(MC, "ThreadPoolExecutor", Serial):
            sync.run()
        self.assertEqual(order, [PREFIX + "ManualSave-2/sav.dat", PREFIX + "ManualSave-1/sav.dat"])

    def test_other_games_are_left_alone(self):
        self.assertEqual(MC.main(["x", "sync", str(self.data), "1562430"]), 0)
        self.assertFalse(self.saves.exists())


if __name__ == "__main__":
    unittest.main()
