#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""Compile the NPU frame generation compute shaders into npu_fg_spv.hpp."""
import os
from pathlib import Path
import struct
import subprocess
import tempfile

ROOT = Path(__file__).resolve().parents[2]
NPU = ROOT / "app/src/main/cpp/framegen/npu"
SHADERS = NPU / "shaders"
OUT = NPU / "npu_fg_spv.hpp"
NDK_VERSION = next(line.split("=", 1)[1] for line in (ROOT / "tools/ci/toolchains.env").read_text().splitlines()
                   if line.startswith("CI_ANDROID_NDK_VERSION="))


def ndk_glslc():
    roots = [Path(os.environ[key]) for key in ("ANDROID_NDK_HOME", "ANDROID_NDK_ROOT") if os.environ.get(key)]
    roots += [Path(os.environ[key]) / "ndk" / NDK_VERSION
              for key in ("ANDROID_HOME", "ANDROID_SDK_ROOT") if os.environ.get(key)]
    for root in roots:
        properties = root / "source.properties"
        if properties.is_file() and f"Pkg.Revision = {NDK_VERSION}" in properties.read_text().splitlines():
            name = "glslc.exe" if os.name == "nt" else "glslc"
            for compiler in (root / "shader-tools").glob(f"*/{name}"):
                if compiler.is_file() and os.access(compiler, os.X_OK):
                    return compiler.resolve()
    return None


def compile_spv(compiler: Path, src: Path, dst: Path) -> list[int]:
    subprocess.run([str(compiler), "--target-env=vulkan1.1", "-O", str(src), "-o", str(dst)], check=True)
    raw = dst.read_bytes()
    if len(raw) % 4 != 0:
        raise ValueError(f"{dst} size {len(raw)} is not a multiple of 4")
    return list(struct.unpack(f"<{len(raw) // 4}I", raw))


def format_array(name: str, words: list[int]) -> str:
    lines = [f"inline constexpr uint32_t {name}[{len(words)}] = {{"]
    for i in range(0, len(words), 8):
        chunk = ", ".join(f"0x{w:08x}u" for w in words[i : i + 8])
        comma = "," if i + 8 < len(words) else ""
        lines.append(f"    {chunk}{comma}")
    lines.append("};")
    return "\n".join(lines)


def main() -> None:
    compiler = ndk_glslc()
    if not compiler:
        raise SystemExit(f"Set ANDROID_NDK_HOME or ANDROID_HOME to use glslc from Android NDK {NDK_VERSION}")
    names = ("npu_fg_pack", "npu_fg_decode", "npu_fg_warp")
    words = {}
    with tempfile.TemporaryDirectory(prefix="npu-fg-spv-") as td:
        for name in names:
            words[name] = compile_spv(compiler, SHADERS / f"{name}.comp", Path(td) / f"{name}.spv")
    text = (
        "// SPDX-License-Identifier: GPL-3.0-or-later\n"
        "// Precompiled Vulkan 1.1 SPIR-V for the NPU frame generation compositor engine.\n"
        "// Generated from app/src/main/cpp/framegen/npu/shaders/ via tools/npu-fg/gen_spv.py.\n"
        "#pragma once\n"
        "#include <cstdint>\n\n"
        "namespace npufg {\n\n"
        + format_array("kPackSpv", words["npu_fg_pack"])
        + "\n\n"
        + format_array("kDecodeSpv", words["npu_fg_decode"])
        + "\n\n"
        + format_array("kWarpSpv", words["npu_fg_warp"])
        + "\n\n}  // namespace npufg\n"
    )
    OUT.write_text(text, encoding="utf-8", newline="\n")
    print(f"Wrote {OUT}")


if __name__ == "__main__":
    main()
