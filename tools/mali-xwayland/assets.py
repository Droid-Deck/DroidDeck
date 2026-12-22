"""Stage the release-built Mali Xwayland component for normal and offline APK builds."""
import hashlib
import io
import json
import os
from pathlib import Path
import re
import stat
import tempfile
from urllib.request import urlopen
from zipfile import ZipFile


MESA = 'linuxfs/usr/local/lib/droiddeck-x11-mesa-26.0.8/'
MEMBERS = {MESA + path for path in (
    'dri/zink_dri.so', 'gbm/dri_gbm.so', 'libEGL_mesa.so.0', 'libGLX_mesa.so.0',
    'libdroiddeck-server-env.so', 'libgallium-26.0.8.so', 'libgbm.so.1')}
MEMBERS.update({'linuxfs/usr/local/libexec/droiddeck-panvk-x11/Xwayland',
                'licenses/mesa-26.0.8-dri3.zip', 'licenses/xwayland-panvk.zip'})
BUNDLE = 'mali-xwayland-arm64.zip'


def checked(data, pin):
    return len(data) == pin['size'] and hashlib.sha256(data).hexdigest() == pin['sha256']


def write_atomic(path, data):
    path.parent.mkdir(parents=True, exist_ok=True)
    fd, temporary = tempfile.mkstemp(dir=path.parent)
    try:
        with os.fdopen(fd, 'wb') as output:
            output.write(data)
        os.replace(temporary, path)
    finally:
        Path(temporary).unlink(missing_ok=True)


def read_release(root):
    pin = json.loads((root / 'tools/mali-xwayland/release.json').read_bytes())
    if not (re.fullmatch(r'mali-xwayland-r[1-9][0-9]*', pin['tag'])
            and re.fullmatch(r'[0-9a-f]{64}', pin['sha256']) and 0 < pin['size'] <= 32 * 1024 * 1024):
        raise ValueError('Invalid Mali Xwayland release pin')
    for name, digest in pin['inputs'].items():
        content = (root / name).read_bytes().replace(b'\r\n', b'\n')
        if hashlib.sha256(content).hexdigest() != digest:
            raise ValueError('Mali Xwayland source changed; update its component release: ' + name)
    return pin


def download(pin):
    url = ('https://github.com/Droid-Deck/DroidDeck-Components/releases/download/'
           + pin['tag'] + '/' + BUNDLE)
    with urlopen(url, timeout=60) as source:
        return source.read(pin['size'] + 1)


def assets(root, pin, local=None, *, materialize=True):
    cache = root / 'build/mali-xwayland' / pin['sha256']
    paths = {cache / 'unpacked' / name: 'assets/' + name for name in sorted(MEMBERS)}
    if not materialize:
        return paths
    archive = cache / BUNDLE
    cached = archive.read_bytes() if archive.is_file() and archive.stat().st_size == pin['size'] else b''
    valid_cache = checked(cached, pin)
    if local is not None:
        with Path(local).open('rb') as source:
            data = source.read(pin['size'] + 1)
    elif valid_cache:
        data = cached
    else:
        data = download(pin)
    if not checked(data, pin):
        raise ValueError('Mali Xwayland archive size or SHA-256 mismatch')

    with ZipFile(io.BytesIO(data)) as package:
        entries = package.infolist()
        if sorted(package.namelist()) != sorted(MEMBERS):
            raise ValueError('Mali Xwayland archive has missing, duplicate or unexpected members')
        if (sum(entry.file_size for entry in entries) > 96 * 1024 * 1024
                or any(not stat.S_ISREG(entry.external_attr >> 16) for entry in entries)):
            raise ValueError('Invalid Mali Xwayland archive member')
        files = {entry.filename: package.read(entry) for entry in entries}

    if not valid_cache:
        write_atomic(archive, data)
    for path, asset in paths.items():
        content = files[asset.removeprefix('assets/')]
        if not path.is_file() or path.read_bytes() != content:
            write_atomic(path, content)
    return paths
