"""Package a private prepare.py export with its finalized Android context."""
import argparse
import hashlib
from pathlib import Path
from zipfile import ZipFile

parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument("export", type=Path)
parser.add_argument("context", type=Path)
parser.add_argument("destination", type=Path)
parser.add_argument("--gpu", action="store_true")
args = parser.parse_args()
if args.destination.resolve().is_relative_to(Path(__file__).resolve().parents[2]):
    parser.error("Choose a private location outside the checkout")
with ZipFile(args.destination, "x") as archive:
    arch = "V73" if (args.export / "jni/arm64-v8a/libQnnHtpV73Stub.so").exists() else "V79"
    backend = ("QnnGpu",) if args.gpu else ("QnnHtp", f"QnnHtp{arch}Stub", f"QnnHtp{arch}Skel")
    for name in ("hexpreview", "QnnSystem", *backend):
        lib = args.export / "jni/arm64-v8a" / f"lib{name}.so"
        archive.write(lib, lib.name)
    device = args.export / "device"
    archive.write(device / "cpu_front_back_weights.bin", "cpu_front_back_weights.bin")
    tensors = (device / "graphs/g_320/tensors.txt").read_text().splitlines()
    # Static and intermediate tensors are already in the compiled context.
    endpoints = [line for line in tensors if line and line.split()[1] in ("1", "2")]
    if len(endpoints) != 2:
        raise ValueError("Expected one input and one output")
    archive.writestr("tensors.txt", "\n".join(endpoints) + "\n")
    archive.write(args.context, "context.bin")
    archive.writestr("context.sha256", hashlib.sha256(args.context.read_bytes()).hexdigest())
