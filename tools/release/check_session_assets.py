from pathlib import Path
import os
import importlib.util
import re
import shutil
import sys
from zipfile import ZipFile


OVERLAY = Path(__file__).resolve().parents[1] / 'linuxfs/overlay'
SESSION_FILES = OVERLAY.parents[2] / 'app/src/main/java/com/droiddeck/launcher/session/SessionFiles.kt'


def check_extraction(overlay, source):
    # Session helpers live in usr/local/bin or on the private PATH of Steam or KWin.
    deployed = set(re.findall(
        r'"(usr/local/bin/droiddeck-[^"]+)"\s+to\s+"usr/local/(?:bin|libexec/droiddeck-(?:steam|kwin))/[^"/]+"', source))
    return ['not extracted at session start: ' + path.relative_to(overlay).as_posix()
            for path in sorted((overlay / 'usr/local/bin').glob('droiddeck-*'))
            if path.relative_to(overlay).as_posix() not in deployed]


def helper_assets(overlay=OVERLAY):
    sources = list((overlay / 'usr/local/bin').glob('droiddeck-*'))
    sources += [path for path in [overlay / 'usr/local/bin/steam-compatibility'] if path.is_file()]
    sources += [path for path in (overlay / 'usr/bin').rglob('*') if path.is_file()]
    sources += [path for path in (overlay / 'usr/local/lib/droiddeck-snapshot').glob('*') if path.is_file()]
    result = {source: 'assets/linuxfs/' + source.relative_to(overlay).as_posix() for source in sources}
    if overlay == OVERLAY:
        desktop = overlay.parent / 'desktop'
        for name in ['droiddeck-desktop', 'droiddeck-gpu', 'droiddeck-desktop-gpu', 'droiddeck-device-info',
                     'kwin_wayland_wrapper']:
            result[desktop / name] = 'assets/linuxfs/usr/local/bin/' + name
        result[desktop / 'firefox-droiddeck.js'] = 'assets/linuxfs/usr/lib/firefox/defaults/pref/droiddeck.js'
        result[desktop / 'droiddeck-clipboard.desktop'] = 'assets/linuxfs/etc/xdg/autostart/droiddeck-clipboard.desktop'
        result[desktop / 'droiddeck-return-gaming.desktop'] = 'assets/linuxfs/usr/share/applications/droiddeck-return-gaming.desktop'
        for name, folder in [('files', 'kio/servicemenus'), ('menu', 'plasma/kickeractions')]:
            result[desktop / ('droiddeck-add-to-steam-%s.desktop' % name)] = 'assets/linuxfs/usr/share/' + folder + '/droiddeck-add-to-steam.desktop'
        result[desktop / 'fastfetch.jsonc'] = 'assets/linuxfs/etc/xdg/fastfetch/config.jsonc'
        result[overlay.parent.parent / 'mangoapp/mangoapp'] = 'assets/linuxfs/usr/local/bin/mangoapp'
    return result


def mali_component():
    # The member list is static. Reading it must not resolve a release or touch the cache.
    spec = importlib.util.spec_from_file_location('mali_assets', Path(__file__).resolve().parents[1] / 'mali-xwayland/assets.py')
    component = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(component)
    return component


def source_assets(overlay=OVERLAY, *, materialize=False):
    result = helper_assets(overlay)
    if overlay == OVERLAY:
        component = mali_component()
        root = overlay.parents[2]
        result.update(component.assets(root, component.read_release(root),
                                      os.getenv('DROIDDECK_MALI_XWAYLAND_ARCHIVE'), materialize=materialize))
    return result


def generated(source, overlay):
    return source.is_relative_to(overlay.parents[2] / 'build/mali-xwayland')


def stage(target=OVERLAY.parents[2] / 'app/src/main', overlay=OVERLAY, *, helpers_only=False):
    files = helper_assets(overlay) if helpers_only else source_assets(overlay, materialize=True)
    for source, asset in files.items():
        path = target / asset
        if generated(source, overlay):
            # Gradle reads the verified zip. Migrate only byte-identical copies left by earlier PR builds.
            if path.exists() or path.is_symlink():
                if (path.resolve() != target.resolve() / asset or not path.is_file()
                        or path.stat().st_size != source.stat().st_size or path.read_bytes() != source.read_bytes()):
                    raise ValueError('Check obsolete Mali component in source assets: ' + str(path))
                path.unlink()
            continue
        if not path.is_file() or path.read_bytes() != source.read_bytes():
            path.parent.mkdir(parents=True, exist_ok=True)
            shutil.copyfile(source, path)


def check(apk, overlay=OVERLAY):
    errors = check_extraction(overlay, SESSION_FILES.read_text()) if overlay == OVERLAY else []
    with ZipFile(apk) as package:
        names = set(package.namelist())
        for source, asset in source_assets(overlay, materialize=True).items():
            if generated(source, overlay):
                if asset in names:
                    errors.append('packed component still in APK: ' + asset)
                continue
            try:
                content = package.read(asset)
            except KeyError:
                errors.append('missing ' + asset)
                continue
            if content != source.read_bytes():
                errors.append('stale ' + asset)
        if overlay == OVERLAY:
            spec = importlib.util.spec_from_file_location('powervr_fetch',
                    OVERLAY.parents[1] / 'powervr/fetch.py')
            runtime = importlib.util.module_from_spec(spec)
            spec.loader.exec_module(runtime)
            try:
                bundle = OVERLAY.parents[2] / 'app/src/main/assets/hybris'
                runtime.verify_archive((bundle / 'runtime.tzst').read_bytes(),
                                       (bundle / 'version.txt').read_text('ascii'))
            except (ValueError, OSError) as error:
                errors.append('invalid PowerVR runtime: ' + str(error))
    return errors


if __name__ == '__main__':
    if sys.argv[1:] == ['--stage']:
        stage()
        sys.exit()
    errors = check(sys.argv[1])
    if errors:
        sys.exit('\n'.join(errors))
    print('APK session helpers match source')
