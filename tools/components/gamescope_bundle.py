"""Check a gamescope.tzst holds exactly the gamescope bundle, and extract only that."""
import argparse
import hashlib
import io
from pathlib import Path, PurePosixPath
import subprocess
import tarfile

MEMBERS = ('usr/local/bin/gamescope', 'usr/lib/libVkLayer_FROG_gamescope_wsi_aarch64.so',
           'usr/local/share/droiddeck/gamescope-producer-acquire-v1')
DIRECTORIES = {str(parent) for name in MEMBERS for parent in PurePosixPath(name).parents if str(parent) != '.'}


def read(data):
    payload = subprocess.run(['zstd', '-dc'], input=data, capture_output=True, check=True).stdout
    files = {}
    with tarfile.open(fileobj=io.BytesIO(payload)) as archive:
        for member in archive:
            name = member.name.removeprefix('./').rstrip('/')
            if member.isdir() and name in DIRECTORIES | {'', '.'}:
                continue
            if name not in MEMBERS or not member.isfile() or name in files:
                raise ValueError('Unexpected gamescope bundle member: ' + member.name)
            files[name] = archive.extractfile(member).read()
    missing = [name for name in MEMBERS if name not in files]
    if missing:
        raise ValueError('Gamescope bundle is missing: ' + ', '.join(missing))
    return files


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('archive', type=Path)
    parser.add_argument('--extract', type=Path, help='runtime tree to write the bundle into')
    args = parser.parse_args()
    data = args.archive.read_bytes()
    files = read(data)
    if args.extract:
        for name, content in files.items():
            target = args.extract / name
            target.parent.mkdir(parents=True, exist_ok=True)
            target.write_bytes(content)
            target.chmod(0o755 if name == MEMBERS[0] else 0o644)
    print(f'gamescope bundle sha256 {hashlib.sha256(data).hexdigest()}: {len(files)} files')


if __name__ == '__main__':
    main()
