import importlib.util
import gzip
import hashlib
import io
import json
from pathlib import Path, PureWindowsPath
import subprocess
import tarfile
import tempfile
import unittest
from unittest.mock import patch
from unittest import mock
from zipfile import ZipFile


spec = importlib.util.spec_from_file_location('runtime_inputs', Path(__file__).resolve().parents[1] / 'release/runtime_inputs.py')
runtime = importlib.util.module_from_spec(spec)
spec.loader.exec_module(runtime)


class RuntimeInputsTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        # Component archive validation has its own binary/archive fixtures.
        component_check = patch.object(runtime, 'verify_powervr')
        component_check.start()
        self.addCleanup(component_check.stop)
        self.mali_fixture = {
            'linuxfs/usr/local/lib/droiddeck-x11-mesa-26.0.8/libgallium-26.0.8.so': b'mesa',
            'linuxfs/usr/local/libexec/droiddeck-panvk-x11/Xwayland': b'xwayland',
            'linuxfs/usr/local/lib/droiddeck-x11-mesa-26.0.8/libEGL_mesa.so.0': b'egl',
        }
        mali_digests = {k: hashlib.sha256(v).hexdigest() for k, v in self.mali_fixture.items()}
        mali_check = patch.object(runtime, 'mali_expected_digests', return_value=mali_digests)
        mali_check.start()
        self.addCleanup(mali_check.stop)
        paths = runtime.outputs(self.root)
        for name in runtime.required():
            path = self.root / paths.get(name, 'app/src/main/' + name)
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_bytes(gzip.compress(b'inventory') if path.suffix == '.gzip' else b'prepared runtime')
        self.source = self.root / 'tools/linuxfs/preload/test.c'
        self.source.parent.mkdir(parents=True)
        self.source.write_text('current source')
        service = self.root / 'app/src/main/assets/linuxfs/usr/local/lib/droiddeck-ubisoft/droiddeck-upc.exe'
        service.parent.mkdir(parents=True)
        service.write_bytes(b'MZ service')
        rockstar = self.root / 'app/src/main/assets/linuxfs/usr/local/lib/droiddeck-rockstar'
        rockstar.mkdir(parents=True)
        (rockstar / 'Launcher32.exe').write_bytes(b'MZ launcher 32')
        (rockstar / 'Launcher64.exe').write_bytes(b'MZ launcher 64')
        self.audio(['pactl', 'modules/arm64/module-aaudio-sink.so', 'modules/arm64/module-directaudio-native-sink.so'])
        self.packs()

    def pack(self, name, files):
        stream = io.BytesIO()
        with tarfile.open(fileobj=stream, mode='w') as archive:
            for rel, content in files.items():
                entry = tarfile.TarInfo(rel)
                entry.size = len(content)
                archive.addfile(entry, io.BytesIO(content))
        path = self.root / runtime.PACKS / (name + '.tar.zst')
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_bytes(subprocess.run(['zstd', '-q', '-c'], input=stream.getvalue(), capture_output=True, check=True).stdout)

    def packs(self):
        by_pack = {}
        for library, pack_name in runtime.PACKED_LIBRARIES.items():
            by_pack.setdefault(pack_name, {})[library.rsplit('/', 1)[1]] = b'library'
        for pack_name, files in by_pack.items():
            self.pack(pack_name, files)
        proot = {}
        for name, (pack, rel) in runtime.PACKED_FILES.items():
            proot[rel] = (self.root / runtime.outputs(self.root)[name]).read_bytes()
        for name, rel in runtime.PROOT_LOADER.items():
            proot[rel] = (self.root / runtime.outputs(self.root)[name]).read_bytes()
        self.pack('proot', proot)
        self.pack('butler', {'butler': b'butler', '7z.so': b'7z', 'libc7zip.so': b'c7zip', 'version': b'15.32.0'})
        self.pack('machlator', {'machlator': b'machlator', 'version': b'linux-0.3.58-1'})
        self.pack('mali-xwayland', self.mali_fixture)
        out = runtime.outputs(self.root)
        ime_files = {}
        for name, rel_path in out.items():
            ime_rel = runtime.ime_packed_member(name)
            if ime_rel is not None:
                ime_files[ime_rel] = (self.root / rel_path).read_bytes()
        self.pack('ime', ime_files)
        for prefix, name in runtime.PACKED.items():
            files = {k[len(prefix):]: (self.root / v).read_bytes() for k, v in out.items() if k.startswith(prefix)}
            self.pack(name, files)

    @staticmethod
    def in_apk(name):
        return (name not in runtime.PACKED_FILES
                and runtime.ime_packed_member(name) is None
                and not any(name.startswith(prefix) for prefix in runtime.PACKED))

    def audio(self, names):
        stream = io.BytesIO()
        with tarfile.open(fileobj=stream, mode='w') as archive:
            for name in names:
                entry = tarfile.TarInfo('./' + name)
                entry.size = 1
                archive.addfile(entry, io.BytesIO(b'x'))
        path = self.root / 'app/build/prepared-assets/pulseaudio.tzst'
        path.write_bytes(subprocess.run(['zstd', '-q', '-c'], input=stream.getvalue(), capture_output=True, check=True).stdout)

    def test_an_apk_still_carrying_proot_is_rejected(self):
        apk = self.current_apk(self.root / 'bundled.apk', {'lib/arm64-v8a/libproot.so': b'prepared runtime'})
        with self.assertRaisesRegex(ValueError, 'proot pack provides'):
            runtime.check_apk(apk, self.root)

    def test_a_stale_proot_loader_in_the_pack_is_rejected(self):
        apk = self.current_apk(self.root / 'current.apk')
        loader = (self.root / 'app/src/main/jniLibs/arm64-v8a/libproot-loader.so').read_bytes()
        self.pack('proot', {'libproot.so': (self.root / 'app/src/main/jniLibs/arm64-v8a/libproot.so').read_bytes(),
                            'libproot-loader.so': loader + b'older'})
        with self.assertRaisesRegex(ValueError, 'proot is missing or has a stale libproot-loader.so'):
            runtime.check_apk(apk, self.root)

    def test_only_the_proot_loader_ships_in_the_apk(self):
        self.assertFalse(self.in_apk('lib/arm64-v8a/libproot.so'))
        self.assertTrue(self.in_apk('lib/arm64-v8a/libproot-loader.so'))
        runtime.check_apk(self.current_apk(self.root / 'current.apk'), self.root)

    def test_missing_proot_cannot_be_attested(self):
        (self.root / 'app/src/main/jniLibs/arm64-v8a/libproot.so').unlink()
        with self.assertRaisesRegex(ValueError, 'libproot.so'):
            runtime.record(self.root)

    def test_base_audio_without_compiled_sinks_is_rejected(self):
        self.audio(['pactl'])
        with self.assertRaisesRegex(ValueError, 'module-aaudio-sink'):
            runtime.record(self.root)

    def test_changed_native_source_rejects_old_outputs(self):
        runtime.record(self.root)
        self.source.write_text('new implementation')
        with self.assertRaisesRegex(ValueError, 'sources changed'):
            runtime.verify(self.root)

    def test_changed_mali_layer_inputs_reject_old_outputs(self):
        for name in ('tools/venus/layer/mali_compat.c', 'tools/venus/layer/new_shader.c',
                     'tools/venus/layer/VkLayer_droiddeck_mali_compat.json', 'tools/venus/build-layer.sh'):
            with self.subTest(name=name):
                source = self.root / name
                source.parent.mkdir(parents=True, exist_ok=True)
                source.write_text('current source')
                runtime.record(self.root)
                source.write_text('changed source')
                with self.assertRaisesRegex(ValueError, 'sources changed'):
                    runtime.verify(self.root)

    def test_local_record_rejects_mali_edits_after_component_selection(self):
        layer = self.root / 'tools/venus/layer'
        layer.mkdir(parents=True)
        source = layer / 'mali_compat.c'
        builder = layer.parent / 'build-layer.sh'
        source.write_text('compiled source')
        builder.write_text('original build flags')
        selected = runtime.sources(self.root, runtime.MALI_SOURCE_PATHS)
        self.assertEqual(selected, runtime.mali_sources(runtime.sources(self.root)))
        runtime.record(self.root, expected_mali=selected)
        manifest = self.root / runtime.MANIFEST
        original = manifest.read_bytes()
        for path in (source, layer / 'new.c', builder):
            with self.subTest(path=path):
                previous = path.read_bytes() if path.exists() else None
                path.write_text('edited after the layer was built')
                with self.assertRaisesRegex(ValueError, 'Mali layer sources changed'):
                    runtime.record(self.root, expected_mali=selected)
                self.assertEqual(original, manifest.read_bytes())
                if previous is None:
                    path.unlink()
                else:
                    path.write_bytes(previous)
        source.unlink()
        with self.assertRaisesRegex(ValueError, 'Mali layer sources changed'):
            runtime.record(self.root, expected_mali=selected)

    def test_missing_mali_layer_payload_cannot_be_attested(self):
        for name in ('assets/linuxfs/usr/local/lib/droiddeck-mali/libVkLayer_droiddeck_mali_compat.so',
                     'assets/linuxfs/usr/local/share/vulkan/implicit_layer.d/VkLayer_droiddeck_mali_compat.json'):
            with self.subTest(name=name):
                path = self.root / 'app/src/main' / name
                content = path.read_bytes()
                path.unlink()
                with self.assertRaisesRegex(ValueError, 'Missing runtime inputs:'):
                    runtime.record(self.root)
                path.write_bytes(content)

    def test_stale_or_missing_mali_layer_in_apk_is_rejected(self):
        for name in ('assets/linuxfs/usr/local/lib/droiddeck-mali/libVkLayer_droiddeck_mali_compat.so',
                     'assets/linuxfs/usr/local/share/vulkan/implicit_layer.d/VkLayer_droiddeck_mali_compat.json'):
            for content in (None, b'stale layer'):
                with self.subTest(name=name, content=content):
                    apk = self.current_apk(self.root / 'current.apk')
                    modified = self.root / 'stale.apk'
                    with ZipFile(apk) as source, ZipFile(modified, 'w') as package:
                        for entry in source.namelist():
                            if entry != name:
                                package.writestr(entry, source.read(entry))
                            elif content is not None:
                                package.writestr(entry, content)
                    with self.assertRaisesRegex(ValueError, 'APK missing|stale runtime input'):
                        runtime.check_apk(modified, self.root)

    def test_dev_loop_can_reuse_assets_from_other_sources(self):
        runtime.record(self.root)
        self.source.write_text('new implementation')
        with mock.patch('sys.stderr', new_callable=io.StringIO) as stderr:
            runtime.verify(self.root, stale_sources_ok=True)
        self.assertIn('tools/linuxfs/preload/test.c', stderr.getvalue())

    def helper(self, content):
        source = self.root / 'tools/linuxfs/overlay/usr/local/bin/droiddeck-test-helper'
        source.parent.mkdir(parents=True, exist_ok=True)
        source.write_text(content)
        staged = self.root / 'app/src/main/assets/linuxfs/usr/local/bin/droiddeck-test-helper'
        staged.parent.mkdir(parents=True, exist_ok=True)
        staged.write_text(content)
        return source, staged

    def test_an_edited_helper_script_needs_no_new_preparation(self):
        self.helper('old helper')
        runtime.record(self.root)
        self.helper('new helper')
        runtime.verify(self.root)

    def test_record_and_verify_do_not_resolve_desktop_components(self):
        source, staged = self.helper('local helper')
        staged.write_text('old helper')
        runtime.copied(self.root)
        import check_session_assets
        overlay = self.root / 'tools/linuxfs/overlay'
        stage = check_session_assets.stage
        copies = check_session_assets.helper_assets(overlay)
        with patch.object(runtime, 'ROOT', self.root), \
                patch.object(check_session_assets, 'OVERLAY', overlay), \
                patch.object(check_session_assets, 'helper_assets', return_value=copies), \
                patch.object(check_session_assets, 'stage', side_effect=lambda **kw: stage(
                    self.root / 'app/src/main', overlay, **kw)), \
                patch.object(check_session_assets, 'source_assets', side_effect=AssertionError('read component pin')):
            runtime.record(self.root)
            self.assertEqual(source.read_bytes(), staged.read_bytes())
            runtime.verify(self.root)
            self.source.write_text('changed native source')
            with self.assertRaisesRegex(ValueError, 'sources changed'):
                runtime.verify(self.root)
            with patch('sys.stderr', new_callable=io.StringIO):
                runtime.verify(self.root, stale_sources_ok=True)

    def test_record_before_migrating_the_old_component_survives_apk_staging(self):
        import check_session_assets
        target = self.root / 'app/src/main'
        asset = 'assets/linuxfs/usr/local/libexec/droiddeck-panvk-x11/Xwayland'
        old = target / asset
        old.parent.mkdir(parents=True)
        old.write_bytes(b'private server')
        other = old.with_name('another-runtime-file')
        other.write_bytes(b'keep checking this')
        extracted = self.root / 'build/mali-xwayland/pin/unpacked' / asset.removeprefix('assets/')
        extracted.parent.mkdir(parents=True)
        extracted.write_bytes(old.read_bytes())

        with patch.object(check_session_assets, 'source_assets', side_effect=AssertionError('read component pin')):
            runtime.record(self.root)
            self.assertTrue(old.is_file())
        with patch.object(check_session_assets, 'source_assets', return_value={extracted: asset}):
            check_session_assets.stage(target, self.root / 'tools/linuxfs/overlay')
        self.assertFalse(old.exists())
        self.assertNotIn(asset, runtime.verify(self.root)['outputs'])
        other.write_bytes(b'changed')
        with self.assertRaisesRegex(ValueError, 'Missing or changed runtime input'):
            runtime.verify(self.root, stale_sources_ok=True)

    def test_a_staged_helper_that_lags_its_source_is_rejected(self):
        source, _ = self.helper('old helper')
        runtime.record(self.root)
        source.write_text('new helper')
        with self.assertRaisesRegex(ValueError, 'not a current copy'):
            runtime.verify(self.root, stale_sources_ok=True)

    def test_a_manifest_that_hashed_helper_scripts_still_verifies(self):
        source, staged = self.helper('old helper')
        runtime.record(self.root)
        manifest = self.root / runtime.MANIFEST
        data = json.loads(manifest.read_text())
        data['sources']['tools/linuxfs/overlay/usr/local/bin/droiddeck-test-helper'] = 'old'
        data['outputs']['assets/linuxfs/usr/local/bin/droiddeck-test-helper'] = {
            'path': 'app/src/main/assets/linuxfs/usr/local/bin/droiddeck-test-helper', 'sha256': 'old'}
        manifest.write_text(json.dumps(data))
        self.helper('new helper')
        runtime.verify(self.root)

    def test_dev_loop_still_rejects_changed_outputs(self):
        runtime.record(self.root)
        (self.root / 'app/src/main/jniLibs/arm64-v8a/libproot.so').write_bytes(b'old APK binary')
        with self.assertRaisesRegex(ValueError, 'changed runtime input'):
            runtime.verify(self.root, stale_sources_ok=True)

    def test_changed_quest_source_rejects_old_outputs(self):
        source = self.root / 'tools/quest/kgsl_compat.c'
        source.parent.mkdir(parents=True)
        source.write_text('old compatibility code')
        runtime.record(self.root)
        source.write_text('new compatibility code')
        with self.assertRaisesRegex(ValueError, 'sources changed'):
            runtime.verify(self.root)

    def test_cargo_output_beside_a_windows_helper_is_not_a_source(self):
        crate = self.root / 'tools/epic-launcher'
        (crate / 'src').mkdir(parents=True)
        (crate / 'Cargo.toml').write_text('[package]\n')
        (crate / 'src/lib.rs').write_text('old')
        runtime.record(self.root)
        (crate / 'target/debug').mkdir(parents=True)
        (crate / 'target/debug/build.log').write_text('local cargo test')
        runtime.verify(self.root)
        (crate / 'src/lib.rs').write_text('new')
        with self.assertRaisesRegex(ValueError, 'sources changed'):
            runtime.verify(self.root)

    def test_missing_quest_driver_cannot_be_attested(self):
        (self.root / 'app/build/prepared-assets/graphics_driver/adrenotools-turnip25.1.0-quest1.tzst').unlink()
        with self.assertRaisesRegex(ValueError, 'quest1.tzst'):
            runtime.record(self.root)

    def test_changed_powervr_wrapper_rejects_old_outputs(self):
        wrapper = self.root / 'tools/hybris/run-proton.py'
        wrapper.parent.mkdir(parents=True)
        wrapper.write_text('current wrapper')
        runtime.record(self.root)
        wrapper.write_text('changed wrapper')
        with self.assertRaisesRegex(ValueError, 'sources changed'):
            runtime.verify(self.root)

    def test_missing_powervr_bundle_cannot_be_attested(self):
        (self.root / 'app/src/main/assets/hybris/runtime.tzst').unlink()
        with self.assertRaisesRegex(ValueError, 'assets/hybris/runtime.tzst'):
            runtime.record(self.root)

    def test_modified_prebuilt_binary_is_rejected(self):
        runtime.record(self.root)
        (self.root / 'app/src/main/jniLibs/arm64-v8a/libproot.so').write_bytes(b'old APK binary')
        with self.assertRaisesRegex(ValueError, 'changed runtime input'):
            runtime.verify(self.root)

    def test_an_old_apk_is_rejected_even_when_staging_is_current(self):
        runtime.record(self.root)
        data = runtime.verify(self.root)
        apk = self.root / 'old.apk'
        with ZipFile(apk, 'w') as package:
            for name, output in data['outputs'].items():
                if not self.in_apk(name):
                    continue
                content = b'stale' if name == 'assets/linuxfs/libssbs.so' else (self.root / output['path']).read_bytes()
                package.writestr(name, content)
        with self.assertRaisesRegex(ValueError, 'stale runtime input'):
            runtime.check_apk(apk, self.root)

    def test_complete_current_payload_passes(self):
        runtime.record(self.root)
        data = runtime.verify(self.root)
        apk = self.root / 'current.apk'
        with ZipFile(apk, 'w') as package:
            for name, output in data['outputs'].items():
                if self.in_apk(name):
                    package.writestr(name, (self.root / output['path']).read_bytes())
        runtime.check_apk(apk, self.root)

    def current_apk(self, path, extra=None):
        runtime.record(self.root)
        data = runtime.verify(self.root)
        with ZipFile(path, 'w') as package:
            for name, output in data['outputs'].items():
                if self.in_apk(name):
                    package.writestr(name, (self.root / output['path']).read_bytes())
            for name, content in (extra or {}).items():
                package.writestr(name, content)
        return path

    def test_an_apk_still_carrying_a_packed_tree_is_rejected(self):
        apk = self.current_apk(self.root / 'bundled.apk', {'assets/linuxfs/usr/local/lib/droiddeck-xbox/xodus-cli': b'prepared runtime'})
        with self.assertRaisesRegex(ValueError, 'xbox pack provides'):
            runtime.check_apk(apk, self.root)

    def test_an_apk_still_carrying_the_ubisoft_service_is_rejected(self):
        name = 'assets/linuxfs/usr/local/lib/droiddeck-ubisoft/droiddeck-upc.exe'
        self.assertIn(name, runtime.outputs(self.root))
        apk = self.current_apk(self.root / 'bundled.apk', {name: b'MZ service'})
        with self.assertRaisesRegex(ValueError, 'ubisoft pack provides'):
            runtime.check_apk(apk, self.root)

    def test_an_apk_still_carrying_the_rockstar_service_is_rejected(self):
        name = 'assets/linuxfs/usr/local/lib/droiddeck-rockstar/Launcher32.exe'
        self.assertIn(name, runtime.outputs(self.root))
        apk = self.current_apk(self.root / 'bundled.apk', {name: b'MZ launcher 32'})
        with self.assertRaisesRegex(ValueError, 'rockstar pack provides'):
            runtime.check_apk(apk, self.root)

    def test_a_packed_file_the_manifest_does_not_list_is_rejected(self):
        name = 'assets/linuxfs/usr/local/lib/droiddeck-rockstar/Unlisted.bin'
        self.assertNotIn(name, runtime.outputs(self.root))
        apk = self.current_apk(self.root / 'bundled.apk', {name: b'helper data'})
        with self.assertRaisesRegex(ValueError, 'Unlisted.bin, which the rockstar pack provides'):
            runtime.check_apk(apk, self.root)

    def test_a_stale_rockstar_pack_is_rejected(self):
        apk = self.current_apk(self.root / 'current.apk')
        self.pack('rockstar', {'Launcher32.exe': b'MZ older launcher', 'Launcher64.exe': b'MZ launcher 64'})
        with self.assertRaisesRegex(ValueError, 'rockstar is missing or has a stale'):
            runtime.check_apk(apk, self.root)

    def test_an_apk_carrying_any_windows_executable_is_rejected(self):
        for name in ('assets/linuxfs/usr/local/lib/new-helper/helper.exe', 'assets/anything/renamed.bin', 'res/raw/x.dll'):
            with self.subTest(name=name):
                apk = self.current_apk(self.root / 'windows.apk', {name: b'MZ helper'})
                with self.assertRaisesRegex(ValueError, 'Windows executables.*' + name):
                    runtime.check_apk(apk, self.root)

    def test_an_apk_still_carrying_the_dirt_stand_in_is_rejected(self):
        dirt = self.root / 'app/src/main/assets/linuxfs/usr/local/lib/droiddeck-dirt'
        dirt.mkdir(parents=True)
        (dirt / 'ws2_32.dll').write_bytes(b'MZ droiddeck-dirt-ws2_32')
        self.packs()
        name = 'assets/linuxfs/usr/local/lib/droiddeck-dirt/ws2_32.dll'
        self.assertIn(name, runtime.outputs(self.root))
        self.assertEqual('dirt', runtime.PACKED['assets/linuxfs/usr/local/lib/droiddeck-dirt/'])
        apk = self.current_apk(self.root / 'bundled.apk', {name: b'MZ droiddeck-dirt-ws2_32'})
        with self.assertRaisesRegex(ValueError, 'dirt pack provides'):
            runtime.check_apk(apk, self.root)
        runtime.check_apk(self.current_apk(self.root / 'current.apk'), self.root)

    def test_an_apk_still_carrying_the_epic_parent_stand_in_is_rejected(self):
        epic = self.root / 'app/src/main/assets/linuxfs/usr/local/lib/droiddeck-epic'
        epic.mkdir(parents=True)
        (epic / 'EpicGamesLauncher.exe').write_bytes(b'MZ parent')
        self.packs()
        name = 'assets/linuxfs/usr/local/lib/droiddeck-epic/EpicGamesLauncher.exe'
        self.assertIn(name, runtime.outputs(self.root))
        apk = self.current_apk(self.root / 'bundled.apk', {name: b'MZ parent'})
        with self.assertRaisesRegex(ValueError, 'epic pack provides'):
            runtime.check_apk(apk, self.root)
        runtime.check_apk(self.current_apk(self.root / 'current.apk'), self.root)
        self.pack('epic', {'EpicGamesLauncher.exe': b'MZ older parent'})
        with self.assertRaisesRegex(ValueError, 'epic is missing or has a stale'):
            runtime.check_apk(self.current_apk(self.root / 'current.apk'), self.root)

    def test_an_apk_still_carrying_the_powervr_runtime_is_rejected(self):
        apk = self.current_apk(self.root / 'bundled.apk', {'assets/hybris/runtime.tzst': b'runtime'})
        with self.assertRaisesRegex(ValueError, 'powervr pack provides'):
            runtime.check_apk(apk, self.root)

    def test_an_apk_still_carrying_tracking_libraries_is_rejected(self):
        for library, pack in runtime.PACKED_LIBRARIES.items():
            with self.subTest(library=library):
                apk = self.current_apk(self.root / 'bundled.apk', {library: b'library'})
                with self.assertRaisesRegex(ValueError, f'{pack} pack provides'):
                    runtime.check_apk(apk, self.root)

    def test_an_apk_still_carrying_newly_packed_assets_is_rejected(self):
        cases = [
            ('assets/graphics_driver/adrenotools-turnip25.1.0.tzst', 'turnip'),
            ('assets/desktop-removal/kde-remove.tsv.gzip', 'desktop-removal'),
            ('assets/linuxfs/usr/local/lib/droiddeck-vr/droiddeck/bin/linuxarm64/driver_droiddeck.so', 'vr'),
            ('assets/linuxfs/usr/local/lib/droiddeck-ime/ibus-engine-pinyin', 'ime'),
            ('assets/linuxfs/usr/local/lib/droiddeck-x11-mesa-26.0.8/libgallium-26.0.8.so', 'mali-xwayland'),
        ]
        for name, pack in cases:
            with self.subTest(name=name):
                apk = self.current_apk(self.root / 'bundled.apk', {name: b'payload'})
                with self.assertRaisesRegex(ValueError, f'{pack} pack provides'):
                    runtime.check_apk(apk, self.root)

    def test_a_stale_pack_is_rejected(self):
        apk = self.current_apk(self.root / 'current.apk')
        self.pack('comet', {'comet': b'old build', 'version': b'old'})
        with self.assertRaisesRegex(ValueError, 'comet is missing or has a stale'):
            runtime.check_apk(apk, self.root)

    def test_a_missing_pack_is_rejected(self):
        apk = self.current_apk(self.root / 'current.apk')
        (self.root / runtime.PACKS / 'xbox.tar.zst').unlink()
        with self.assertRaisesRegex(ValueError, 'Missing add-on pack xbox'):
            runtime.check_apk(apk, self.root)

    def test_a_pack_padded_past_its_last_entry_is_read_to_the_end(self):
        self.pack('padded', {'one.exe': b'MZ'})
        path = self.root / runtime.PACKS / 'padded.tar.zst'
        archive = subprocess.run(['zstd', '-dc', str(path)], check=True, capture_output=True).stdout
        subprocess.run(['zstd', '-q', '-f', '-o', str(path)], input=archive + bytes(1 << 20), check=True)
        self.assertEqual({'one.exe': hashlib.sha256(b'MZ').hexdigest()}, runtime.pack_digests(self.root, 'padded'))

    def test_a_pack_with_a_damaged_checksum_is_rejected(self):
        self.pack('damaged', {'one.exe': b'MZ'})
        path = self.root / runtime.PACKS / 'damaged.tar.zst'
        archive = subprocess.run(['zstd', '-dc', str(path)], check=True, capture_output=True).stdout
        subprocess.run(['zstd', '-q', '-f', '--check', '-o', str(path)], input=archive + bytes(1 << 20), check=True)
        data = bytearray(path.read_bytes())
        data[-1] ^= 1
        path.write_bytes(data)
        with self.assertRaisesRegex(ValueError, 'Invalid add-on pack damaged'):
            runtime.pack_digests(self.root, 'damaged')

    def test_windows_manifest_matches_portable_apk_paths(self):
        path_type = type(self.root)
        original_relative_to = path_type.relative_to

        def windows_relative_to(path, *args, **kwargs):
            return PureWindowsPath(original_relative_to(path, *args, **kwargs))

        with mock.patch.object(path_type, 'relative_to', windows_relative_to):
            runtime.record(self.root)
        data = runtime.verify(self.root)
        self.assertIn('tools/linuxfs/preload/test.c', data['sources'])
        nested_asset = 'assets/linuxfs/usr/local/bin/gamescope'
        self.assertEqual(data['outputs'][nested_asset]['path'], 'app/src/main/' + nested_asset)
        for name in data['sources']:
            self.assertNotIn('\\', name)
        apk = self.root / 'portable.apk'
        with ZipFile(apk, 'w') as package:
            for name, output in data['outputs'].items():
                if not self.in_apk(name):
                    continue
                self.assertNotIn('\\', name)
                self.assertNotIn('\\', output['path'])
                package.writestr(name, (self.root / output['path']).read_bytes())
        runtime.check_apk(apk, self.root)

    def test_android_expanding_or_renaming_a_compressed_inventory_is_rejected(self):
        apk = self.current_apk(self.root / 'expanded.apk', {'assets/desktop-removal/kde-remove.tsv': b'inventory'})
        with self.assertRaisesRegex(ValueError, 'desktop-removal pack provides'):
            runtime.check_apk(apk, self.root)

    def test_malformed_removal_inventory_cannot_be_attested(self):
        path = self.root / 'app/src/main/assets/desktop-removal/kde-remove.tsv.gzip'
        path.write_bytes(b'not a gzip stream')
        with self.assertRaisesRegex(ValueError, 'Invalid desktop removal inventory'):
            runtime.record(self.root)

    def test_incomplete_stale_or_extra_mali_pack_is_rejected(self):
        apk = self.current_apk(self.root / 'current.apk')
        missing = {k: v for k, v in self.mali_fixture.items() if not k.endswith('libEGL_mesa.so.0')}
        self.pack('mali-xwayland', missing)
        with self.assertRaisesRegex(ValueError, 'mali-xwayland mismatch'):
            runtime.check_apk(apk, self.root)
        stale = dict(self.mali_fixture, **{'linuxfs/usr/local/libexec/droiddeck-panvk-x11/Xwayland': b'older'})
        self.pack('mali-xwayland', stale)
        with self.assertRaisesRegex(ValueError, 'mali-xwayland mismatch'):
            runtime.check_apk(apk, self.root)
        extra = dict(self.mali_fixture, **{'linuxfs/usr/local/lib/droiddeck-x11-mesa-26.0.8/extra.so': b'unexpected'})
        self.pack('mali-xwayland', extra)
        with self.assertRaisesRegex(ValueError, 'mali-xwayland mismatch'):
            runtime.check_apk(apk, self.root)
