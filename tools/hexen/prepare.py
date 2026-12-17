"""Build private Android V79 libraries and export one user-supplied model."""
import argparse
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys

HERE = Path(__file__).resolve().parent
PIN = "3f64f6ed9a6f9a13b930db56ffda63b446951026"


def build(args):
    repo, sdk, out = args.hexen.resolve(), args.qairt.resolve(), args.out.resolve()
    if out.is_relative_to(HERE.parents[1]) or out.is_relative_to(repo):
        raise ValueError("Use a new private output directory outside both checkouts")
    head = subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=repo, text=True)
    if head.strip() != PIN:
        raise ValueError(f"Check out HexEn {PIN}")
    out.mkdir(parents=True, exist_ok=False)
    native = repo / "native"
    bench = out / "bench.cpp"
    bench.write_text((native / "teacher_v35_unified_bench.cpp").read_text(encoding="utf8"),
                     encoding="utf8", newline="\n")
    patch = (HERE / "v79.patch").read_text(encoding="utf8")
    subprocess.run(["git", "apply", "--ignore-space-change", "-"],
                   cwd=out, check=True, input=patch.encode("utf8"))
    jni = out / "jni/arm64-v8a"
    jni.mkdir(parents=True)
    target = out / "device"
    target.mkdir()
    for lib in ("QnnHtp", "QnnSystem", "QnnHtpV79Stub", "QnnHtpPrepare"):
        source = sdk / f"lib/aarch64-android/lib{lib}.so"
        shutil.copyfile(source, target / source.name)
        if lib != "QnnHtpPrepare":
            shutil.copyfile(source, jni / source.name)
    skel = sdk / "lib/hexagon-v79/unsigned/libQnnHtpV79Skel.so"
    for folder in (jni, target):
        shutil.copyfile(skel, folder / skel.name)
    clang = args.clang.resolve()
    flags = [str(clang), "-std=c++20", "-O2", "-static-libstdc++", "-ldl",
             f"-I{sdk / 'include/QNN'}", f"-I{native / 'third_party'}", f"-I{native}", f"-I{out}"]
    subprocess.run(flags + [str(bench), "-o", str(target / "bench")], check=True)
    gpu = out / "gpu.cpp"
    shutil.copyfile(bench, gpu)
    subprocess.run(["git", "apply", "--ignore-space-change", "-"], cwd=out,
                   check=True, input=(HERE / "gpu.patch").read_text().encode())
    subprocess.run(flags + [str(gpu), "-o", str(target / "gpu")], check=True)
    for folder in (target, jni):
        shutil.copyfile(sdk / "lib/aarch64-android/libQnnGpu.so", folder / "libQnnGpu.so")
    subprocess.run(flags + ["-march=armv8.2-a+fp16", "-shared", "-fPIC", "-llog",
                            "-Wl,-z,max-page-size=16384", "-Wl,--build-id=none",
                            f"-ffile-prefix-map={native}=hexen", f"-ffile-prefix-map={out}=out",
                            str(HERE / "preview.cpp"),
                            "-o", str(jni / "libhexpreview.so")], check=True)
    # Export-only mode still searches for Windows DLLs. Compilation runs on Android.
    subprocess.run([sys.executable, "-c",
                    "from scripts import convert_dlss5_weights as c; "
                    "c.discover_qnn_sdk=lambda _:None; c.main()",
                    "--skip-dep-check", "--weights", str(args.weights.resolve()),
                    "--preset", "preset-a", "--resolutions", "320", "--export-only",
                    "--output", str(out / "export")], cwd=repo, check=True,
                   env={**os.environ, "OPENBLAS_NUM_THREADS": "6"})
    export = out / "export"
    session = json.loads((export / "session.json").read_text())
    session["graph_options"]["opt_level"] = args.opt
    session["graphs"][0]["graph_options"]["opt_level"] = args.opt
    (target / "session.json").write_text(json.dumps(session, indent=2))
    shutil.copytree(export / "graphs", target / "graphs")
    shutil.copy(export / "cpu_front_back_weights.bin", target)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    for name in ("hexen", "qairt", "weights", "clang", "out"):
        parser.add_argument("--" + name, type=Path, required=True)
    parser.add_argument("--opt", type=int, choices=[2, 3], default=2)
    build(parser.parse_args())
