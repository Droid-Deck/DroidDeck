import tempfile
import unittest
import zipfile
from pathlib import Path

from tools.release.check_play_bundle import bundle_problems, manifest_problems


class CheckPlayBundleTest(unittest.TestCase):
    def test_clean_manifest(self):
        text = '<manifest><uses-permission android:name="android.permission.INTERNET"/>' \
               '<application><service android:name="com.droiddeck.launcher.session.SessionService"/></application></manifest>'
        self.assertEqual(manifest_problems(text), [])

    def test_flags_permissions_and_components(self):
        text = '<manifest><uses-permission android:name="android.permission.MANAGE_EXTERNAL_STORAGE"/>' \
               '<uses-permission android:name="android.permission.REQUEST_INSTALL_PACKAGES" />' \
               '<application><service android:name="com.droiddeck.launcher.update.UpdateWatch"/></application></manifest>'
        self.assertEqual(len(manifest_problems(text)), 3)

    def test_flags_bundled_apk(self):
        with tempfile.TemporaryDirectory() as d:
            path = Path(d) / "app.aab"
            with zipfile.ZipFile(path, "w") as z:
                z.writestr("base/assets/shortcuts.apk", b"x")
                z.writestr("base/assets/other.bin", b"x")
            self.assertEqual(bundle_problems(path), ["asset base/assets/shortcuts.apk"])


if __name__ == "__main__":
    unittest.main()
