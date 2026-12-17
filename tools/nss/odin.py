"""Run an isolated Qualcomm graph with the same NCHW file interface on both targets."""

import argparse
import csv
import subprocess
import uuid
from pathlib import Path

import yaml

ROOT = "/data/local/tmp/dd-nss-39ed"


def adb(args, *cmd):
    if not args.serial:
        raise ValueError("Specify the Odin's --serial")
    return subprocess.check_output(
        [args.adb, "-s", args.serial, *cmd], text=True, timeout=240
    )


def execute(args, frame, count=1):
    run = "run-" + uuid.uuid4().hex
    path = f"{ROOT}/{run}"
    target = args.out / f"{args.backend}-{frame}"
    target.mkdir(parents=True, exist_ok=True)
    adb(args, "shell", f"mkdir {path}")
    try:
        adb(
            args,
            "push",
            "-z",
            "zstd",
            str(args.out / f"{frame}.raw"),
            path + "/input.raw",
        )
        command = (
            f"cd {path} && export LD_LIBRARY_PATH={ROOT} ADSP_LIBRARY_PATH={ROOT} && "
            f"echo input.raw > list && {ROOT}/qnn-net-run --backend libQnn{args.backend}.so "
            f"--model libQnnModelDlc.so --dlc_path {ROOT}/{args.backend.lower()}.dlc "
            f"--input_list list --output_dir output --num_inferences {count} "
            "--keep_num_outputs 1 --perf_profile burst --profiling_level basic"
        )
        if count > 1:
            command += (
                f" && {ROOT}/qnn-profile-viewer --input_log "
                "output/qnn-profiling-data_0.log --output output/profile.csv"
            )
        adb(args, "shell", command)
        files = ["Result_0", "execution_metadata.yaml"]
        if count > 1:
            files.append("profile.csv")
        adb(
            args,
            "pull",
            "-z",
            "zstd",
            *(path + "/output/" + f for f in files),
            str(target),
        )
        metadata = yaml.safe_load((target / "execution_metadata.yaml").read_text())
        if metadata["inferences_completed"] != count:
            raise RuntimeError("Incomplete QNN run")
        tensor = metadata["graphs"][0]["input_tensors"][0]
        expected = "UFIXED_POINT_8" if args.backend == "Htp" else "FLOAT_16"
        if tensor["datatype"] != "QNN_DATATYPE_" + expected:
            raise ValueError("Unexpected graph precision")
        _, channels, height, width = tensor["dimensions"]
        if (
            channels != 12
            or (args.out / f"{frame}.raw").stat().st_size != 48 * height * width
        ):
            raise ValueError("Expected a matching NCHW graph")
        return target / "Result_0"
    finally:
        adb(args, "shell", f"rm -rf {path}")


def times(profile):
    with profile.open() as f:
        return [
            int(row[2])
            for row in csv.reader(f)
            if len(row) >= 7
            and row[1] == "EXECUTE"
            and row[3:6] == ["US", "NETRUN", "ROOT"]
        ]


if __name__ == "__main__":
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("out", type=Path)
    p.add_argument("--serial", required=True)
    p.add_argument("--adb", default="adb")
    args = p.parse_args()
    with (args.out / "timings.csv").open("w", newline="") as f:
        writer = csv.writer(f)
        writer.writerow(["backend", "frame", "run", "execute_us"])
        for frame in (0, 3):
            for args.backend in ("Htp", "Gpu") if frame == 0 else ("Gpu", "Htp"):
                folder = execute(args, frame, 110)
                samples = times(folder.parent / "profile.csv")
                if len(samples) != 110:
                    raise RuntimeError(f"Expected 110 samples, got {len(samples)}")
                for i, t in enumerate(samples):
                    writer.writerow([args.backend, frame, i, t])
                f.flush()
