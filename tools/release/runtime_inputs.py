import hashlib
import gzip
import importlib.util
import json
import os
from pathlib import Path
import subprocess
import sys
import tarfile
from zipfile import ZipFile


ROOT = Path(__file__).resolve().parents[2]
MANIFEST = Path('app/build/runtime-inputs.json')
PACKS = Path('app/build/packs')
PACKED = {'assets/linuxfs/usr/local/lib/droiddeck-xbox/': 'xbox', 'assets/linuxfs/usr/local/lib/droiddeck-comet/': 'comet',
          'assets/linuxfs/usr/local/lib/droiddeck-ubisoft/': 'ubisoft', 'assets/linuxfs/usr/local/lib/droiddeck-rockstar/': 'rockstar',
          'assets/linuxfs/usr/local/lib/droiddeck-dirt/': 'dirt', 'assets/linuxfs/usr/local/lib/droiddeck-epic/': 'epic',
          'assets/linuxfs/usr/local/lib/droiddeck-upscale/': 'upscale', 'assets/linuxfs/usr/local/lib/droiddeck-vr/': 'vr',
          'assets/directaudio/': 'directaudio', 'assets/hybris/': 'powervr',
          'assets/desktop-removal/': 'desktop-removal', 'assets/graphics_driver/': 'turnip'}
IME_PREFIXES = (
    'assets/linuxfs/usr/local/lib/droiddeck-ime/',
    'assets/linuxfs/usr/share/pyzy/',
    'assets/linuxfs/usr/share/ibus-pinyin/',
    'assets/linuxfs/usr/share/ibus/',
    'assets/linuxfs/usr/local/share/licenses/droiddeck-ime/',
)
IME_FILES = (
    'assets/linuxfs/usr/local/share/droiddeck/ime-files.json',
    'assets/linuxfs/usr/local/share/droiddeck/ibus.profile',
)
# DrWeb flags proot itself as Tool.Linux.Proot; the app runs the pack's copy through Android's linker.
PACKED_FILES = {'lib/arm64-v8a/libproot.so': ('proot', 'libproot.so')}
# The loader is execve'd, which targetSdk 29+ allows only from the APK's native library directory.
PROOT_LOADER = {'lib/arm64-v8a/libproot-loader.so': 'libproot-loader.so'}
PACKED_LIBRARIES = {
    'lib/arm64-v8a/libopencv_java4.so': 'tracking',
    'lib/arm64-v8a/libmediapipe_tasks_jni.so': 'tracking',
    'lib/arm64-v8a/libjingle_peerconnection_so.so': 'webrtc',
    'lib/arm64-v8a/libsyncthingnative.so': 'syncthing',
}
TEGRA_LIBRARIES = ['libdroiddeck_tegra_vtest.so', 'libdroiddeck_tegra_virgl.so', 'libdroiddeck_tegra_epoxy.so']
PACK_NAMES = ['proot', 'directaudio', 'tracking', 'xbox', 'comet', 'butler', 'powervr', 'ubisoft', 'rockstar', 'dirt', 'epic',
              'upscale', 'machlator', 'syncthing', 'webrtc', 'turnip', 'mali-xwayland', 'desktop-removal', 'vr', 'ime']
MALI_SOURCE_PATHS = ['tools/venus/layer', 'tools/venus/build-layer.sh']
SOURCE_PATHS = ['app/build.gradle', 'app/src/main/cpp/fakeinput_steam.cpp', 'app/src/main/assets/pulseaudio.tzst',
                'tools/linuxfs', 'tools/proot', 'tools/aaudio-sink', 'tools/directaudio', 'tools/packs',
                'tools/gamescope/release.env', 'tools/droiddeck-esync/release.env',
                'tools/mangoapp', 'tools/msitools', 'tools/pipewire', 'tools/comet', 'tools/xbox', 'tools/dirt-ws2', 'tools/upscale', 'tools/fossilize', 'tools/lsfg-npu', 'tools/ubisoft-launcher', 'tools/rockstar-launcher', 'tools/epic-launcher', 'tools/components', 'tools/ci', 'tools/build_local.sh',
                *MALI_SOURCE_PATHS,
                'tools/ime', 'tools/powervr', 'tools/hybris', 'tools/dxvk', 'tools/vulkan-wsi', 'tools/tegra',
                'tools/release/runtime_inputs.py', 'app/src/main/assets/desktop-removal',
                'tools/quest', 'xr-core/src/main/cpp', 'tools/vr/src', 'tools/vr/driver_droiddeck', 'tools/vr/layer', 'tools/vr/build.sh',
                'tools/gpuload', 'app/src/main/resources/rockstar/legacy-cipher.bin',
                'app/src/main/cpp/waylandcomp/src/headpose_shm.h',
                'app/src/main/cpp/venc/venc_proto.h',
                'app/src/main/cpp/waylandcomp/src/spatialpose_shm.h',
                'app/src/main/cpp/adrenotools/src/hook/kgsl.h',
                'app/src/main/assets/graphics_driver/adrenotools-turnip25.1.0.tzst']


def digest(path):
    with path.open('rb') as source:
        result = hashlib.file_digest(source, 'sha256') if hasattr(hashlib, 'file_digest') else None
        if result is None:
            result = hashlib.sha256()
            for block in iter(lambda: source.read(1024 * 1024), b''):
                result.update(block)
    return result.hexdigest()


def copied(root):
    # Helper scripts are staged verbatim on every Gradle build and checked against the APK by
    # check_session_assets.py, so they are neither preparation inputs nor prepared outputs.
    if str(Path(__file__).resolve().parent) not in sys.path:
        sys.path.insert(0, str(Path(__file__).resolve().parent))
    from check_session_assets import OVERLAY, helper_assets
    overlay = root / OVERLAY.relative_to(ROOT)
    return {source.relative_to(root).as_posix(): 'app/src/main/' + asset
            for source, asset in helper_assets(overlay).items()}


def sources(root, paths=SOURCE_PATHS):
    files, builds = [], set()
    skipped = set(copied(root))
    for name in paths:
        path = root / name
        files.extend(path.rglob('*') if path.is_dir() else [path])
        if path.is_dir():
            builds.update(manifest.parent / 'target' for manifest in path.rglob('Cargo.toml'))
    return {path.relative_to(root).as_posix(): digest(path) for path in sorted(set(files))
            if path.is_file() and '__pycache__' not in path.parts and path.suffix != '.pyc'
            and path.relative_to(root).as_posix() not in skipped
            and not any(build in path.parents for build in builds)}


def mali_sources(inputs):
    return {name: value for name, value in inputs.items()
            if any(name == path or name.startswith(path + '/') for path in MALI_SOURCE_PATHS)}


def staged_paths(copies):
    # APK staging migrates old component copies out of src/main. Do not attest them as
    # runtime outputs even if record runs before staging in a reused worktree.
    from check_session_assets import mali_component
    return set(copies.values()) | {'app/src/main/assets/' + name for name in mali_component().MEMBERS}


def outputs(root):
    result = {}
    skipped = staged_paths(copied(root))
    for tree in ['linuxfs', 'directaudio', 'droiddeck-esync', 'desktop-removal', 'hybris']:
        base = root / 'app/src/main/assets' / tree
        for path in base.rglob('*'):
            if path.relative_to(root).as_posix() in skipped:
                continue
            if path.is_file() and not any(part.startswith('.') for part in path.relative_to(base).parts):
                result['assets/' + tree + '/' + path.relative_to(base).as_posix()] = path.relative_to(root).as_posix()
    for library in ['libproot.so', 'libproot-loader.so', 'libdirectaudiorelay.so']:
        result['lib/arm64-v8a/' + library] = 'app/src/main/jniLibs/arm64-v8a/' + library
    tegra_paths = [root / 'app/src/main/jniLibs/arm64-v8a' / library for library in TEGRA_LIBRARIES]
    if any(path.is_file() for path in tegra_paths):
        for library in TEGRA_LIBRARIES:
            result['lib/arm64-v8a/' + library] = 'app/src/main/jniLibs/arm64-v8a/' + library
    result['assets/pulseaudio.tzst'] = 'app/build/prepared-assets/pulseaudio.tzst'
    result['assets/lsfg-npu/libthorflow_skel.so'] = 'app/build/prepared-assets/lsfg-npu/libthorflow_skel.so'
    result['assets/graphics_driver/adrenotools-turnip25.1.0-quest1.tzst'] = \
        'app/build/prepared-assets/graphics_driver/adrenotools-turnip25.1.0-quest1.tzst'
    for name in ['turnip26.3.0-a6xx', 'turnip26.3.0-quest2']:
        result[f'assets/graphics_driver/adrenotools-{name}.tzst'] = \
            f'app/build/prepared-assets/graphics_driver/adrenotools-{name}.tzst'
    return result


def required():
    paths = ['assets/graphics_driver/adrenotools-turnip25.1.0-quest1.tzst']
    paths += [f'assets/graphics_driver/adrenotools-{name}.tzst'
              for name in ['turnip26.3.0-a6xx', 'turnip26.3.0-quest2']]
    paths += ['assets/linuxfs/' + name for name in ['libfakeinput.so', 'libddsession.so',
             'libddfastpath.so', 'libddnatv-hook.so', 'libssbs.so', 'usr/local/bin/droiddeck-clipboard',
             'usr/local/bin/droiddeck-log-writer',
             'usr/local/bin/gamescope', 'usr/local/lib/droiddeck/uruntime', 'usr/local/lib/droiddeck/dwarfsextract',
             'usr/local/lib/droiddeck-pipewire.tzst']]
    for arch in ['x86_64', 'i386']:
        paths += ['assets/linuxfs/' + arch + '/' + lib for lib in ['libfakeinput.so', 'libddsession.so']]
    paths += ['assets/linuxfs/x86_64/' + lib for lib in
              ['libfaultreport.so', 'libvulkan-thunk.so', 'libwebkitinput.so']]
    paths += ['assets/linuxfs/i386/libfaultreport.so']
    paths += ['assets/linuxfs/usr/local/lib/droiddeck-msitools/' + name for name in
              ['msiinfo', 'cabextract', '7z', '7z.so', 'libmsi-1.0.so.0', 'libgsf-1.so.114', 'libgcab-1.0.so.0']]
    paths += ['assets/linuxfs/usr/local/lib/droiddeck-xclipse/' + name for name in
              ['libVkLayer_droiddeck_xclipse.so', 'VkLayer_droiddeck_xclipse.json']]
    paths += ['assets/linuxfs/usr/local/lib/droiddeck-mali/libVkLayer_droiddeck_mali_compat.so',
              'assets/linuxfs/usr/local/share/vulkan/implicit_layer.d/VkLayer_droiddeck_mali_compat.json']
    paths += ['assets/linuxfs/usr/local/lib/droiddeck-lse/liblse_emu.so']
    paths += ['assets/linuxfs/usr/local/' + name for name in
              ['bin/ddsnap', 'bin/ddwlrelay', 'lib/droiddeck-snapshot/libvkshim.so']]
    paths += ['assets/linuxfs/usr/local/bin/droiddeck-fossilize-replay']
    paths += ['assets/linuxfs/usr/local/share/doc/droiddeck-fossilize/' + name for name in
              ['LICENSE', 'LICENSE.miniz', 'LICENSE.rapidjson', 'LICENSE.volk']]
    paths += ['assets/linuxfs/usr/local/lib/droiddeck-vr/' + name for name in
              ['droiddeck/bin/linuxarm64/driver_droiddeck.so', 'droiddeck/bin/linuxarm64/xr-display-mode',
               'droiddeck/driver.vrdrivermanifest',
               'droiddeck/resources/settings/default.vrsettings', 'layer/libVkLayer_droiddeck_vr.so',
               'layer/VK_LAYER_DROIDDECK_vr.json', 'layer/VK_LAYER_DROIDDECK_vr_implicit.json',
               'layer/libdroiddeck_vr_scheduling.so']]
    paths += ['assets/linuxfs/usr/local/lib/droiddeck-gpuload/' + name for name in
              ['libVkLayer_droiddeck_gpuload.so', 'VK_LAYER_DROIDDECK_gpu_load.json',
               'libVkLayer_droiddeck_vramcap.so', 'VK_LAYER_DROIDDECK_vram_cap.json']]
    for side in ['left', 'right']:
        paths += [f'assets/linuxfs/usr/local/lib/droiddeck-vr/droiddeck/resources/rendermodels/droiddeck_hand_{side}/{name}'
                  for name in [f'droiddeck_hand_{side}.json', 'hand.mtl', 'hand.png', 'hand_open.obj', 'hand_fist.obj',
                               'thumb_index_open.obj', 'thumb_index_pinch.obj']]
    for side in ['left', 'right']:
        paths += [f'assets/linuxfs/usr/local/lib/droiddeck-vr/droiddeck/resources/rendermodels/droiddeck_hand_{side}_xr/droiddeck_hand_{side}_xr.json']
    paths += ['assets/linuxfs/usr/local/lib/mangoapp/' + name for name in
              ['mangoapp', 'libfmt.so.10', 'libspdlog.so.1.13', 'libglfw.so.3', 'libtraceevent.so.1', 'libtracefs.so.1']]
    paths += ['assets/linuxfs/usr/local/lib/droiddeck-comet/' + name for name in
              ['comet', 'GalaxyCommunication.exe', 'update-permissions.exe', 'LICENSE', 'version']]
    paths += ['assets/linuxfs/usr/local/lib/droiddeck-xbox/' + name for name in
              ['xodus-cli', 'xodus-service', 'version', 'backend.lock.json', 'runtime.lock.json', 'LICENSE.xodus', 'LICENSE.nexus', 'LICENSE.LGPL-2.1', 'LICENSE.nghttp2',
               'windows/xgameruntime.dll', 'windows/winhttp.dll', 'windows/windows.web.dll', 'windows/twinapi.appcore.dll', 'windows/libnghttp2.dll',
               'compat/PlayFabGameSave.dll', 'LICENSE.runtime-compat']]
    paths += ['assets/linuxfs/' + name for name in
              ['usr/local/share/droiddeck/ime-files.json', 'usr/local/share/droiddeck/ibus.profile',
               'usr/local/lib/droiddeck-ime/ibus-engine-pinyin', 'usr/local/lib/droiddeck-ime/libpyzy-1.0.so.0',
               'usr/local/lib/droiddeck-ime/liblua-5.4.so', 'usr/share/pyzy/db/android.db']]
    for driver in ['linux-wine11', 'linux-wine11-systhread']:
        paths += ['assets/directaudio/' + driver + '/' + name for name in
                  ['aarch64-unix/winedirectaudio.so', 'aarch64-windows/winedirectaudio.drv',
                   'i386-windows/winedirectaudio.drv', 'version.txt']]
    paths += ['assets/droiddeck-esync/index.json', 'assets/droiddeck-esync/index.json.sig',
              'lib/arm64-v8a/libproot.so', 'lib/arm64-v8a/libproot-loader.so',
              'lib/arm64-v8a/libdirectaudiorelay.so', 'assets/pulseaudio.tzst',
              'assets/lsfg-npu/libthorflow_skel.so']
    paths += ['assets/desktop-removal/' + name for name in
              ['lxqt-r1.tsv.gzip', 'kde-remove.tsv.gzip', 'kde-keep.txt.gzip',
               'emulators-keep.txt.gzip', 'versions.txt', 'sources.json']]
    paths += ['assets/hybris/runtime.tzst', 'assets/hybris/version.txt']
    return paths


def verify_powervr(root):
    spec = importlib.util.spec_from_file_location('powervr_fetch', ROOT / 'tools/powervr/fetch.py')
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    module.verify(root)


def record(root=ROOT, *, expected_mali=None):
    if root == ROOT:
        from check_session_assets import stage
        stage(helpers_only=True)
    paths = outputs(root)
    missing = [name for name in required() if name not in paths or not (root / paths[name]).is_file()]
    if missing:
        raise ValueError('Missing runtime inputs:\n' + '\n'.join(missing))
    verify_powervr(root)
    for name, path in paths.items():
        if name.startswith('assets/desktop-removal/') and name.endswith('.gzip'):
            try:
                gzip.decompress((root / path).read_bytes())
            except (OSError, EOFError) as error:
                raise ValueError('Invalid desktop removal inventory: ' + name) from error
    process = subprocess.Popen(['zstd', '-dc', str(root / paths['assets/pulseaudio.tzst'])], stdout=subprocess.PIPE)
    try:
        with tarfile.open(fileobj=process.stdout, mode='r|') as archive:
            names = {member.name.removeprefix('./') for member in archive}
    finally:
        process.stdout.close()
    if process.wait():
        raise ValueError('Invalid audio bundle')
    for name in ['pactl', 'modules/arm64/module-aaudio-sink.so', 'modules/arm64/module-directaudio-native-sink.so']:
        if name not in names:
            raise ValueError('Audio bundle missing ' + name)
    current = sources(root)
    if expected_mali is not None and mali_sources(current) != expected_mali:
        raise ValueError('Mali layer sources changed during preparation. Run tools/build_local.sh again.')
    data = {'version': 1, 'sources': current, 'outputs': {
        name: {'path': path, 'sha256': digest(root / path)} for name, path in sorted(paths.items())}}
    (root / MANIFEST).write_text(json.dumps(data, sort_keys=True, indent=2) + '\n')


def verify(root=ROOT, stale_sources_ok=False):
    try:
        data = json.loads((root / MANIFEST).read_text())
    except (OSError, ValueError):
        raise ValueError('Runtime inputs have not been prepared. Run tools/build_local.sh.')
    if data.get('version') != 1:
        raise ValueError('Runtime sources changed since preparation. Run tools/build_local.sh.')
    copies = copied(root)
    staged = staged_paths(copies)
    data['sources'] = {name: value for name, value in (data.get('sources') or {}).items() if name not in copies}
    data['outputs'] = {name: output for name, output in (data.get('outputs') or {}).items()
                       if output.get('path') not in staged}
    current = sources(root)
    if data.get('sources') != current:
        if not stale_sources_ok:
            raise ValueError('Runtime sources changed since preparation. Run tools/build_local.sh.')
        recorded = data.get('sources') or {}
        changed = sorted(name for name in recorded.keys() | current.keys() if recorded.get(name) != current.get(name))
        print('Warning: reusing runtime assets prepared from other sources (run tools/build_local.sh if these matter):\n  '
              + '\n  '.join(changed[:20]) + ('\n  ...' if len(changed) > 20 else ''), file=sys.stderr)
    for name in required():
        if name not in data['outputs']:
            raise ValueError('Runtime manifest missing ' + name)
    for name, output in data['outputs'].items():
        path = root / output['path']
        if not path.is_file() or digest(path) != output['sha256']:
            raise ValueError('Missing or changed runtime input: ' + name + '. Run tools/build_local.sh.')
    if outputs(root) != {name: output['path'] for name, output in data['outputs'].items()}:
        raise ValueError('Runtime file set changed. Run tools/build_local.sh.')
    for source, asset in copies.items():
        path = root / asset
        if not path.is_file() or path.read_bytes() != (root / source).read_bytes():
            raise ValueError(asset + ' is not a current copy of ' + source
                             + '. Run python3 tools/release/check_session_assets.py --stage.')
    return data


def pack_digests(root, name):
    path = root / PACKS / (name + '.tar.zst')
    if not path.is_file():
        raise ValueError('Missing add-on pack ' + name + '. Run tools/packs/build.sh app/build/packs.')
    process = subprocess.Popen(['zstd', '-dc', str(path)], stdout=subprocess.PIPE)
    digests = {}
    try:
        with tarfile.open(fileobj=process.stdout, mode='r|') as archive:
            for member in archive:
                if member.isfile():
                    digests[member.name] = hashlib.sha256(archive.extractfile(member).read()).hexdigest()
        while process.stdout.read(1 << 16):
            pass
    finally:
        process.stdout.close()
    if process.wait():
        raise ValueError('Invalid add-on pack ' + name)
    return digests


def windows_binaries(package):
    found = []
    for info in package.infolist():
        if info.is_dir():
            continue
        with package.open(info) as entry:
            if entry.read(2) == b'MZ':
                found.append(info.filename)
    return found


def ime_packed_member(name):
    if name in IME_FILES or name.startswith(IME_PREFIXES):
        return name[len('assets/linuxfs/'):]
    return None


def mali_expected_digests(root):
    if str(Path(__file__).resolve().parent) not in sys.path:
        sys.path.insert(0, str(Path(__file__).resolve().parent))
    from check_session_assets import mali_component
    mali = mali_component()
    pin = mali.read_release(root)
    files = mali.assets(root, pin, os.getenv('DROIDDECK_MALI_XWAYLAND_ARCHIVE'), materialize=True)
    return {asset.removeprefix('assets/'): digest(source) for source, asset in files.items()}


def check_apk(apk, root=ROOT):
    data = verify(root)
    packs = {name: pack_digests(root, name) for name in PACK_NAMES
             if name not in ('ubisoft', 'rockstar', 'dirt', 'epic', 'upscale') or (root / PACKS / (name + '.tar.zst')).is_file()}
    for name, rel in PROOT_LOADER.items():
        if packs['proot'].get(rel) != data['outputs'][name]['sha256']:
            raise ValueError('Add-on pack proot is missing or has a stale ' + rel)
    with ZipFile(apk) as package:
        names = set(package.namelist())
        for name in sorted(names):
            prefix = next((p for p in PACKED if name.startswith(p)), None)
            if prefix:
                raise ValueError('APK still carries ' + name + ', which the ' + PACKED[prefix] + ' pack provides')
            if ime_packed_member(name) is not None:
                raise ValueError('APK still carries ' + name + ', which the ime pack provides')
        for library, pack in PACKED_LIBRARIES.items():
            if library in names:
                raise ValueError('APK still carries ' + library + ', which the ' + pack + ' pack provides')
            if library.rsplit('/', 1)[1] not in packs[pack]:
                raise ValueError(pack.capitalize() + ' pack missing ' + library)
        expected_mali = mali_expected_digests(root)
        for member in sorted(expected_mali):
            if 'assets/' + member in names:
                raise ValueError('APK still carries assets/' + member + ', which the mali-xwayland pack provides')
        actual_mali = packs['mali-xwayland']
        if actual_mali != expected_mali:
            missing = sorted(set(expected_mali) - set(actual_mali))
            extra = sorted(set(actual_mali) - set(expected_mali))
            stale = sorted(m for m in expected_mali if m in actual_mali and actual_mali[m] != expected_mali[m])
            raise ValueError(f'Add-on pack mali-xwayland mismatch (missing={missing}, extra={extra}, stale={stale})')
        for name, output in data['outputs'].items():
            if name in PACKED_FILES:
                pack, rel = PACKED_FILES[name]
                if name in names:
                    raise ValueError('APK still carries ' + name + ', which the ' + pack + ' pack provides')
                if packs[pack].get(rel) != output['sha256']:
                    raise ValueError('Add-on pack ' + pack + ' is missing or has a stale ' + name)
                continue
            ime_rel = ime_packed_member(name)
            if ime_rel is not None:
                if name in names:
                    raise ValueError('APK still carries ' + name + ', which the ime pack provides')
                if packs.get('ime', {}).get(ime_rel) != output['sha256']:
                    raise ValueError('Add-on pack ime is missing or has a stale ' + name)
                continue
            prefix = next((p for p in PACKED if name.startswith(p)), None)
            if prefix:
                if name in names:
                    raise ValueError('APK still carries ' + name + ', which the ' + PACKED[prefix] + ' pack provides')
                if packs.get(PACKED[prefix], {}).get(name[len(prefix):]) != output['sha256']:
                    raise ValueError('Add-on pack ' + PACKED[prefix] + ' is missing or has a stale ' + name)
                continue
            try:
                content = package.read(name)
            except KeyError:
                raise ValueError('APK missing ' + name)
            if hashlib.sha256(content).hexdigest() != output['sha256']:
                raise ValueError('APK has stale runtime input: ' + name)
        found = windows_binaries(package)
        if found:
            raise ValueError('APK carries Windows executables, which ship in add-on packs: ' + ', '.join(found))


if __name__ == '__main__':
    try:
        command, *args = sys.argv[1:]
        if command == 'mali-sources' and len(args) == 1:
            Path(args[0]).write_text(json.dumps(sources(ROOT, MALI_SOURCE_PATHS), sort_keys=True))
        elif command == 'record' and not args:
            record()
        elif command == 'record' and len(args) == 1:
            selected = json.loads(Path(args[0]).read_text())
            if not isinstance(selected, dict) or not selected:
                raise ValueError('Invalid Mali source snapshot')
            record(expected_mali=selected)
        elif command == 'verify':
            verify(stale_sources_ok='--allow-stale-sources' in args)
        elif command == 'apk' and len(args) == 1:
            check_apk(args[0])
        else:
            raise ValueError('Expected mali-sources <path>, record [mali-sources], verify or apk <path>')
    except (ValueError, OSError) as error:
        sys.exit(str(error))
    print('Runtime inputs verified')
