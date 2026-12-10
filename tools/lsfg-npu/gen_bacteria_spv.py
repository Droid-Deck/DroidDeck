#!/usr/bin/env python3
# SPDX-License-Identifier: MIT
"""Compile BacterIA Tier 1 GLSL compute shaders into lsfg_bacteria_spv.hpp."""
from pathlib import Path
import shutil
import struct
import subprocess
import tempfile

ROOT = Path(__file__).resolve().parents[2]
LSFG = ROOT / "app/src/main/cpp/framegen/lsfg"
SHADERS = LSFG / "shaders"
OUT = LSFG / "lsfg_bacteria_spv.hpp"


def compile_spv(src: Path, dst: Path) -> list[int]:
    glslc = shutil.which("glslc")
    glslang = shutil.which("glslangValidator")
    if glslc:
        subprocess.run([glslc, "--target-env=vulkan1.1", "-O", str(src), "-o", str(dst)], check=True)
    elif glslang:
        subprocess.run([glslang, "-V", "--target-env", "vulkan1.1", str(src), "-o", str(dst)], check=True)
    else:
        raise SystemExit("glslc or glslangValidator is required on PATH")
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
    with tempfile.TemporaryDirectory(prefix="bacteria-spv-") as td:
        pack = compile_spv(SHADERS / "bac_pack.comp", Path(td) / "bac_pack.spv")
        blend = compile_spv(SHADERS / "bac_blend.comp", Path(td) / "bac_blend.spv")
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
