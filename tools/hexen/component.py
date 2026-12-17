"""Build DroidDeck's conversion tools without accepting weights or bundling runtimes."""
import argparse
from hashlib import sha256
import json
from pathlib import Path
import struct
import subprocess
import urllib.request
import zipfile
from prepare import HERE, build

parser = argparse.ArgumentParser()
for arg in ("hexen", "qairt", "sdk-zip", "clang", "out"):
    parser.add_argument("--" + arg, type=Path, required=True)
parser.add_argument("--tag", required=True)
args = parser.parse_args()
args.htp = 79
args.weights = None
build(args)
root = args.out.resolve()
repo = args.hexen.resolve()
device = root / "device"
manifest = []
maven = "https://repo.maven.apache.org/maven2/com/chaquo/python/target/3.13.9-0/target-3.13.9-0-"
index = "https://chaquo.com/pypi-13.1/"
wheels = [
    "numpy/numpy-1.26.2-0-cp313-cp313-android_24_arm64_v8a.whl",
    "pillow/pillow-11.0.0-0-cp313-cp313-android_24_arm64_v8a.whl",
    "chaquopy-openblas/chaquopy_openblas-0.2.20-5-py3-none-android_21_arm64_v8a.whl",
    "chaquopy-libcxx/chaquopy_libcxx-180000-0-py3-none-android_24_arm64_v8a.whl",
    "chaquopy-libgfortran/chaquopy_libgfortran-4.9-0-py3-none-android_21_arm64_v8a.whl",
    "chaquopy-libjpeg/chaquopy_libjpeg-1.5.3-1-py3-none-android_21_arm64_v8a.whl",
]

def archive(path, url):
    manifest.append(dict(url=url, size=path.stat().st_size, hash=sha256(path.read_bytes()).hexdigest()))

for url in [maven+"arm64-v8a.zip", maven+"stdlib.zip"] + [index+w for w in wheels]:
    target = root / url.split("/")[-1]
    urllib.request.urlretrieve(url, target)
    archive(target, url)
    if url == maven+"arm64-v8a.zip":
        with zipfile.ZipFile(target) as z:
            z.extract("jniLibs/arm64-v8a/libpython3.13.so", root)

cc = str(args.clang.resolve()).replace("clang++", "clang")
flags = [cc, "-O2", "-Wl,-z,max-page-size=16384"]
subprocess.run(flags + [str(HERE/"python_main.c"), "-L"+str(root/"jniLibs/arm64-v8a"),
                        "-lpython3.13", "-o", str(root/"python")], check=True)
subprocess.run(flags + ["-fPIC", "-shared", str(HERE/"hexmath.c"), "-lm",
                        "-o", str(root/"libhexmath.so")], check=True)
package = root / "hexen-tools.zip"
with zipfile.ZipFile(package, "x", compression=zipfile.ZIP_DEFLATED) as z:
    for path in [root/"python", root/"libhexmath.so", device/"bench", device/"gpu",
                 root/"jni/arm64-v8a/libhexpreview.so", HERE/"erf_android.py", HERE/"export_android.py",
                 repo/"LICENSE", repo/"NOTICE", repo/"licenses/nlohmann-json-MIT.txt"]:
        z.write(path, path.name)
    paths = subprocess.check_output(["git", "ls-files", "scripts/*.py", "nrprobe/*.py"], cwd=repo, text=True)
    for rel in paths.splitlines():
        source = (repo/rel).read_text(encoding="utf8")
        if rel == "scripts/export_teacher_v35_exact.py":
            source = source.replace("from scipy.special import erf", "from erf_android import erf")
        z.writestr(rel, source)
archive(package, f"https://github.com/Droid-Deck/DroidDeck-Components/releases/download/{args.tag}/{package.name}")

# Only the compressed byte ranges of the selected runtime are fetched at setup.
sdk_url = "https://softwarecenter.qualcomm.com/api/download/software/sdks/Qualcomm_AI_Runtime_Community/All/2.53.0.261127/v2.53.0.261127.zip"
with zipfile.ZipFile(args.sdk_zip) as z, args.sdk_zip.open("rb") as f:
    for name, targets in {
        "QnnSystem": "gpu v73 v79", "QnnGpu": "gpu", "QnnHtp": "v73 v79",
        "QnnHtpPrepare": "v73 v79", "QnnHtpV73Stub": "v73", "QnnHtpV79Stub": "v79",
        "QnnHtpV73Skel": "v73", "QnnHtpV79Skel": "v79",
    }.items():
        folder = f"hexagon-{targets}/unsigned" if name.endswith("Skel") else "aarch64-android"
        lib = f"lib{name}.so"
        info = z.getinfo(f"qairt/2.53.0.261127/lib/{folder}/{lib}")
        assert info.compress_type == zipfile.ZIP_DEFLATED
        f.seek(info.header_offset + 26)
        offset = f.tell() + 4 + sum(struct.unpack("<HH", f.read(4)))
        f.seek(offset)
        manifest.append(dict(url=sdk_url, name=lib, targets=targets.split(), offset=offset,
                             size=info.compress_size, hash=sha256(f.read(info.compress_size)).hexdigest()))
(root/"hexen.json").write_text(json.dumps(manifest, indent=2)+"\n")
