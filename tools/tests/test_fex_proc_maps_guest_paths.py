import re
import shutil
import subprocess
import tempfile
import unittest
from pathlib import Path

REPO = Path(__file__).resolve().parents[2]
PATCH = REPO / "tools/fex/patches/0032-proc-maps-guest-paths.patch"
EMULATED = "Source/Tools/LinuxEmulation/LinuxSyscalls/EmulatedFiles/EmulatedFiles.cpp"
ROOT = "/data/data/com.droiddeck.launcher/files/linuxfs"

HOST_MAPS = f"""6ffabf0000-6ffabf1000 r--p 00000000 fe:36 1389335                    {ROOT}/root/.local/share/Steam/steamapps/common/rocketleague/Binaries/Win64/RocketLeague.exe
6ffabf1000-6ffb000000 r-xp 00001000 fe:36 1389335                    {ROOT}/root/.local/share/Steam/steamapps/common/rocketleague/Binaries/Win64/RocketLeague.exe
6fffe50000-6fffe60000 r--p 00000000 fe:36 1779483                    {ROOT}/usr/lib/wine/x86_64-windows/kernel32.dll (deleted)
7000000000-7000100000 rw-p 00000000 00:00 0                          [anon:wine]
7000100000-7000200000 rw-s 00000000 00:01 77                         /memfd:wine-mapping (deleted)
7000200000-7000300000 r--p 00000000 fe:30 12                         /apex/com.android.runtime/lib64/bionic/libc.so
7000300000-7000400000 rw-p 00000000 00:00 0
7000400000-7000500000 r--p 00000000 fe:36 99                         {ROOT}/usr/lib/last.so"""

HARNESS = r"""
#include <climits>
#include <cstdio>
#include <cstring>
#include <dlfcn.h>
#include <string>
namespace fextl {
using string = std::string;
}
extern "C" __attribute__((visibility("default"))) const char* ddnatv_guest_path(const char* Host, char* Out, size_t Size) {
  static const char Root[] = "ROOT";
  const size_t Len = sizeof(Root) - 1;
  if (std::strncmp(Host, Root, Len) != 0 || Host[Len] != '/' || std::strlen(Host + Len) >= Size) {
    return nullptr;
  }
  std::strcpy(Out, Host + Len);
  return Out;
}
HELPERS
int main() {
  std::string In;
  char Buf[4096];
  size_t Len;
  while ((Len = std::fread(Buf, 1, sizeof(Buf), stdin)) > 0) {
    In.append(Buf, Len);
  }
  std::string Out;
  size_t Pos = 0;
  while (Pos < In.size()) {
    size_t Eol = In.find('\n', Pos);
    const size_t End = Eol == std::string::npos ? In.size() : Eol + 1;
    AppendMapsLineWithGuestPath(Out, In, Pos, End);
    Pos = End;
  }
  std::fputs(Out.c_str(), stdout);
  return 0;
}
"""


def added():
    return [line[1:] for line in PATCH.read_text().splitlines() if line.startswith("+") and not line.startswith("+++")]


def helpers():
    body = added()
    start = body.index("static const char* GuestPathOf(const char* HostPath, char* Buf, size_t Size) {")
    end = body.index("static void AppendMapsLineWithGuestPath(fextl::string& Out, const fextl::string& In, size_t Pos, size_t End) {")
    end = body.index("}", end) + 1
    return "\n".join(body[start:end])


class FexProcMapsGuestPathsTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.tmp = tempfile.TemporaryDirectory()
        cls.binary = None
        compiler = shutil.which("g++") or shutil.which("clang++")
        if compiler:
            source = Path(cls.tmp.name) / "maps.cpp"
            source.write_text(HARNESS.replace("HELPERS", helpers()).replace("ROOT", ROOT))
            binary = Path(cls.tmp.name) / "maps"
            subprocess.run([compiler, "-std=c++20", "-O1", "-rdynamic", "-o", str(binary), str(source), "-ldl"], check=True)
            cls.binary = binary

    @classmethod
    def tearDownClass(cls):
        cls.tmp.cleanup()

    def rewrite(self, text):
        if not self.binary:
            self.skipTest("no C++ compiler")
        return subprocess.run([str(self.binary)], input=text, capture_output=True, text=True, check=True).stdout

    def test_only_the_emulated_files_change(self):
        files = re.findall(r"^diff --git a/(\S+) ", PATCH.read_text(), re.M)
        self.assertEqual([EMULATED], files)

    def test_kept_lines_of_maps_go_through_the_rewrite(self):
        body = added()
        self.assertIn("      AppendMapsLineWithGuestPath(Out, In, Pos, End);", body)
        removed = [line[1:] for line in PATCH.read_text().splitlines() if line.startswith("-") and not line.startswith("---") and line != "-- "]
        self.assertEqual(["      Out.append(In, Pos, End - Pos);"], removed)

    def test_rootfs_files_get_guest_paths_and_everything_else_stays(self):
        expected = HOST_MAPS.replace(ROOT + "/", "/")
        self.assertEqual(expected + "\n", self.rewrite(HOST_MAPS + "\n"))
        self.assertEqual(expected, self.rewrite(HOST_MAPS))

    def test_columns_before_the_path_are_kept(self):
        out = self.rewrite(HOST_MAPS + "\n").splitlines()
        for before, after in zip(HOST_MAPS.splitlines(), out):
            cut = before.find(ROOT)
            self.assertEqual(before[:cut] if cut >= 0 else before, after[:cut] if cut >= 0 else after)

    def test_anonymous_names_are_not_paths(self):
        lines = (
            f"7000000000-7000100000 rw-p 00000000 00:00 0                          [anon:{ROOT}/usr/lib/x.so]\n"
            f"7000100000-7000200000 rw-p 00000000 00:00 0                          [anon:a {ROOT}/usr/lib/x.so]\n"
            "7000200000-7000300000 rw-p 00000000 00:00 0\n"
        )
        self.assertEqual(lines, self.rewrite(lines))

    def test_many_lines_without_a_path_stay_fast(self):
        lines = "7000200000-7000300000 rw-p 00000000 00:00 0\n" * 64000
        self.assertEqual(lines, self.rewrite(lines))

    def test_no_comments_are_added(self):
        self.assertFalse([line for line in added() if line.strip().startswith(("//", "/*"))])


if __name__ == "__main__":
    unittest.main()
