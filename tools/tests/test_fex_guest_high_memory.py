import re
import shutil
import subprocess
import tempfile
import unittest
from pathlib import Path

REPO = Path(__file__).resolve().parents[2]
PATCH = REPO / "tools/fex/patches/0027-fixed-guest-memory-above-host-address-limit.patch"

HARNESS = r"""
#include <cstdint>
#include <cstdio>
#include <sys/mman.h>
namespace FEXCore {
namespace Utils { constexpr uint64_t FEX_PAGE_SIZE = 4096; }
constexpr uint64_t AlignUp(uint64_t V, uint64_t A) { return (V + A - 1) & ~(A - 1); }
}
static uint64_t HostLimit() { return 1ULL << 39; }
static constexpr uint64_t TaskTop = 1ULL << 47;
bool Contains(uint64_t Address) {
  return Address >= HostLimit() && Address < TaskTop;
}
CLAIMS
int main() {
  const uint64_t High = 0x7ffffffff000ULL;
  const uint64_t Low = 0x140000000ULL;
  std::printf("%d %d %d %d\n",
    ClaimsMapping(High, 4096, MAP_PRIVATE | MAP_ANONYMOUS | MAP_FIXED),
    ClaimsMapping(High, 4096, MAP_PRIVATE | MAP_ANONYMOUS | MAP_FIXED_NOREPLACE),
    ClaimsMapping(Low, 4096, MAP_PRIVATE | MAP_ANONYMOUS | MAP_FIXED),
    ClaimsMapping(High, 4096, MAP_PRIVATE | MAP_ANONYMOUS));
  return 0;
}
"""


def added_function(text, signature):
    lines = [line[1:] for line in text.splitlines() if line.startswith("+")]
    start = next(i for i, line in enumerate(lines) if line.startswith(signature))
    end = next(i for i in range(start, len(lines)) if lines[i] == "}")
    return "\n".join(lines[start:end + 1])


class GuestHighMemoryTest(unittest.TestCase):
    def test_only_fixed_mappings_above_the_host_limit_are_relocated(self):
        compiler = shutil.which("c++") or shutil.which("g++") or shutil.which("clang++")
        if not compiler:
            self.skipTest("no C++ compiler")
        claims = added_function(PATCH.read_text(), "bool ClaimsMapping(")
        with tempfile.TemporaryDirectory() as tmp:
            source = Path(tmp) / "claims.cpp"
            binary = Path(tmp) / "claims"
            source.write_text(HARNESS.replace("CLAIMS", claims))
            subprocess.run([compiler, "-std=c++17", "-o", str(binary), str(source)], check=True)
            result = subprocess.run([str(binary)], capture_output=True, text=True, check=True)
        self.assertEqual(result.stdout.split(), ["1", "0", "0", "0"])

    def test_no_replace_probes_reach_the_host(self):
        text = PATCH.read_text()
        self.assertIsNone(re.search(r"^\+.*Flags & \(MAP_FIXED \| MAP_FIXED_NOREPLACE\)", text, re.M))
        self.assertNotIn("OverlapsLocked", text)


if __name__ == "__main__":
    unittest.main()
