#!/usr/bin/env python3
# SPDX-License-Identifier: MIT
"""Compile BacterIA Tier 1 GLSL compute shaders into lsfg_bacteria_spv.hpp."""
import os
from pathlib import Path
import struct
import subprocess
import tempfile

ROOT = Path(__file__).resolve().parents[2]
LSFG = ROOT / "app/src/main/cpp/framegen/lsfg"
SHADERS = LSFG / "shaders"
OUT = LSFG / "lsfg_bacteria_spv.hpp"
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
    subprocess.run([compiler, "--target-env=vulkan1.1", "-O", src, "-o", dst], check=True)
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
    with tempfile.TemporaryDirectory(prefix="bacteria-spv-") as td:
        pack = compile_spv(compiler, SHADERS / "bac_pack.comp", Path(td) / "bac_pack.spv")
        blend = compile_spv(compiler, SHADERS / "bac_blend.comp", Path(td) / "bac_blend.spv")
    text = (
        "// SPDX-License-Identifier: MIT\n"
        "// Precompiled Vulkan 1.1 SPIR-V for BacterIA Tier 1 GPU pack & blend passes.\n"
        "// Generated from app/src/main/cpp/framegen/lsfg/shaders/bac_{pack,blend}.comp\n"
        "// via tools/lsfg-npu/gen_bacteria_spv.py.\n"
        "// Attribution: BacterIA HUD-hold formulation Copyright (c) 2026 hy300leosquizz-ctrl (ZeroFG) [MIT].\n"
        "#pragma once\n"
        "#include <cstdint>\n\n"
        "namespace lsfg {\n\n"
        + format_array("kBacPackSpv", pack)
        + "\n\n"
        + format_array("kBacBlendSpv", blend)
        + "\n\n}  // namespace lsfg\n"
    )
    OUT.write_text(text, encoding="utf-8", newline="\n")
    print(f"Wrote {OUT} (pack={len(pack)} words, blend={len(blend)} words)")


if __name__ == "__main__":
    main()
