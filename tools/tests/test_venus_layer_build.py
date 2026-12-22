import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[2]
SCRIPT = ROOT / "tools/venus/build-layer.sh"
LAYER = ROOT / "tools/venus/layer"
WORKFLOW = ROOT / ".github/workflows/build.yml"
SESSION_FILES = ROOT / "app/src/main/java/com/droiddeck/launcher/session/SessionFiles.kt"

COMPILER = """#!/bin/sh
printf '%s\\n' "$@" > "$CALLS/cc"
while [ $# -gt 0 ]; do
    if [ "$1" = -o ]; then printf 'layer' > "$2"; fi
    shift
done
"""

STRIP = """#!/bin/sh
printf '%s\\n' "$@" > "$CALLS/strip"
"""

FETCH_GIT = """#!/bin/sh
printf '%s\\n' "$@" >> "$CALLS/git"
for argument in "$@"; do destination=$argument; done
case "$destination" in
    */vulkan) header=include/vulkan/vk_layer.h ;;
    */spirv) header=include/spirv/unified1/spirv.h ;;
esac
mkdir -p "$destination/$(dirname "$header")"
printf header > "$destination/$header"
"""

FETCH_CURL = """#!/bin/sh
printf '%s\\n' "$@" > "$CALLS/curl"
while [ $# -gt 0 ]; do
    if [ "$1" = -o ]; then printf header > "$2"; fi
    shift
done
"""


REFUSE = """#!/bin/sh
echo "$0 must not run" >&2
exit 1
"""


def staged_layer_paths():
    text = SESSION_FILES.read_text()
    start = text.index("val maliCompat")
    block = text[start:text.index(".map { it to it }", start)]
    return re.findall(r'"(usr/local/[^"]+)"', block)


def workflow_step(name):
    text = WORKFLOW.read_text()
    start = text.index("      - name: " + name)
    end = text.find("\n      - name: ", start + 1)
    return text[start:end if end >= 0 else len(text)]


class VenusLayerBuildTest(unittest.TestCase):
    def setUp(self):
        self.tmp = Path(tempfile.mkdtemp(prefix="droiddeck-venus-layer-"))
        self.addCleanup(shutil.rmtree, self.tmp)
        self.script = self.tmp / "build-layer.sh"
        (self.tmp / "layer").symlink_to(LAYER, target_is_directory=True)
        script = SCRIPT.read_text()
        for variable, name in (("VULKAN", "vulkan/vk_layer.h"), ("SPIRV", "spirv/unified1/spirv.h"), ("BCDEC", "bcdec.h")):
            digest = hashlib.sha256(name.encode() + b"\0" + hashlib.sha256(b"header").digest()).hexdigest()
            script = re.sub(rf"^{variable}_SHA256=.+$", f"{variable}_SHA256={digest}", script, flags=re.MULTILINE)
        self.script.write_text(script)
        self.bin = self.tmp / "bin"
        self.calls = self.tmp / "calls"
        self.bin.mkdir()
        self.calls.mkdir()
        for name, body in (("cc", COMPILER), ("strip", STRIP), ("git", REFUSE), ("curl", REFUSE)):
            path = self.bin / name
            path.write_text(body)
            path.chmod(0o755)

    def run_script(self, *args, script=None):
        environment = dict(os.environ, CC=str(self.bin / "cc"), STRIP=str(self.bin / "strip"),
                           CALLS=str(self.calls), PATH=str(self.bin) + os.pathsep + os.environ["PATH"])
        return subprocess.run(["bash", str(script or self.script), *args], env=environment, capture_output=True, text=True)

    def prepare_headers(self):
        deps = self.tmp / "deps"
        for name in ("vulkan/include/vulkan/vk_layer.h", "spirv/include/spirv/unified1/spirv.h", "bcdec/bcdec.h"):
            (deps / name).parent.mkdir(parents=True, exist_ok=True)
            (deps / name).write_text("header")
        pins = re.findall(r"^(?:SDK|BCDEC)=(.+)$", SCRIPT.read_text(), re.MULTILINE)
        (deps / ".headers-version").write_text("\n".join(pins) + "\n")
        return deps

    def test_build_installs_the_layer_where_the_session_stages_it(self):
        deps = self.prepare_headers()
        out = self.tmp / "linuxfs"
        result = self.run_script("build", str(deps), str(out))
        self.assertEqual(result.returncode, 0, result.stderr)

        library, manifest = staged_layer_paths()
        self.assertTrue((out / library).is_file())
        self.assertEqual((out / manifest).read_bytes(), (LAYER / "VkLayer_droiddeck_mali_compat.json").read_bytes())
        self.assertEqual(json.loads((out / manifest).read_text())["layer"]["library_path"], "/" + library)

        arguments = (self.calls / "cc").read_text().splitlines()
        sources = sorted(Path(a).name for a in arguments if a.endswith(".c"))
        self.assertEqual(sources, sorted(p.name for p in LAYER.glob("*.c")))
        for include in ("vulkan/include", "spirv/include", "bcdec"):
            self.assertIn("-I" + str(deps / include), arguments)
        self.assertIn(str(out / library), (self.calls / "strip").read_text().splitlines())

    def test_headers_already_present_are_not_fetched_again(self):
        deps = self.prepare_headers()
        result = self.run_script("headers", str(deps))
        self.assertEqual(result.returncode, 0, result.stderr)

    def test_missing_headers_fail_the_build(self):
        result = self.run_script("headers", str(self.tmp / "deps"))
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("must not run", result.stderr)

    def test_build_refuses_missing_headers_before_compiling(self):
        deps = self.prepare_headers()
        (deps / "bcdec/bcdec.h").unlink()
        result = self.run_script("build", str(deps), str(self.tmp / "linuxfs"))
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("Missing Mali compatibility layer header:", result.stderr)
        self.assertFalse((self.calls / "cc").exists())

    def test_failed_header_download_leaves_no_cached_partial_file(self):
        deps = self.prepare_headers()
        (deps / "bcdec/bcdec.h").unlink()
        curl = self.bin / "curl"
        curl.write_text(FETCH_CURL + "exit 22\n")
        result = self.run_script("headers", str(deps))
        self.assertNotEqual(result.returncode, 0)
        self.assertFalse((deps / "bcdec/bcdec.h").exists())
        self.assertEqual(list(deps.glob(".headers.*")), [])

    def test_downloads_pinned_headers_and_reuses_them(self):
        (self.bin / "git").write_text(FETCH_GIT)
        (self.bin / "curl").write_text(FETCH_CURL)
        deps = self.tmp / "deps"
        result = self.run_script("headers", str(deps))
        self.assertEqual(result.returncode, 0, result.stderr)
        git_arguments = (self.calls / "git").read_text().splitlines()
        self.assertEqual(git_arguments.count("vulkan-sdk-1.4.357.0"), 2)
        self.assertIn("https://github.com/KhronosGroup/Vulkan-Headers.git", git_arguments)
        self.assertIn("https://github.com/KhronosGroup/SPIRV-Headers.git", git_arguments)
        self.assertIn("https://raw.githubusercontent.com/iOrange/bcdec/80859ed3b7afb1c527a2a99d70c61457bea72d0c/bcdec.h",
                      (self.calls / "curl").read_text().splitlines())
        (self.bin / "git").write_text(REFUSE)
        (self.bin / "curl").write_text(REFUSE)
        result = self.run_script("headers", str(deps))
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(list(deps.glob(".headers.*")), [])

    def test_moved_sdk_tag_cannot_stamp_changed_headers(self):
        (self.bin / "git").write_text(FETCH_GIT.replace("printf header", "printf changed"))
        (self.bin / "curl").write_text(FETCH_CURL)
        deps = self.tmp / "deps"
        result = self.run_script("headers", str(deps))
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("checksum mismatch: vulkan/include", result.stderr)
        self.assertFalse((deps / ".headers-version").exists())
        (self.bin / "git").write_text(FETCH_GIT)
        result = self.run_script("headers", str(deps))
        self.assertEqual(result.returncode, 0, result.stderr)

    def test_build_checks_cached_include_trees_even_with_matching_stamp(self):
        deps = self.prepare_headers()
        for name in ("vulkan/include/vulkan/vulkan_core.h", "spirv/include/spirv/unified1/spirv.h", "bcdec/bcdec.h"):
            with self.subTest(name=name):
                header = deps / name
                original = header.read_bytes() if header.exists() else None
                header.write_text("changed")
                result = self.run_script("build", str(deps), str(self.tmp / "linuxfs"))
                self.assertNotEqual(result.returncode, 0)
                self.assertIn("checksum mismatch", result.stderr)
                self.assertFalse((self.calls / "cc").exists())
                if original is None:
                    header.unlink()
                else:
                    header.write_bytes(original)

    def test_failed_clone_does_not_poison_the_next_attempt(self):
        deps = self.tmp / "deps"
        (self.bin / "git").write_text(FETCH_GIT + "exit 1\n")
        result = self.run_script("headers", str(deps))
        self.assertNotEqual(result.returncode, 0)
        self.assertFalse((deps / "vulkan").exists())
        self.assertEqual(list(deps.glob(".headers.*")), [])
        (self.bin / "git").write_text(FETCH_GIT)
        (self.bin / "curl").write_text(FETCH_CURL)
        result = self.run_script("headers", str(deps))
        self.assertEqual(result.returncode, 0, result.stderr)

    def changed_pins_script(self, variable):
        source = self.tmp / "changed-pins"
        (source / "layer").mkdir(parents=True, exist_ok=True)
        script = source / "build-layer.sh"
        script.write_text(re.sub(r"^(" + variable + r"=.+)$", r"\1-updated", self.script.read_text(), flags=re.MULTILINE))
        return script

    def test_changed_header_pins_refetch_all_dependencies(self):
        for variable in ("SDK", "BCDEC"):
            with self.subTest(variable=variable):
                deps = self.prepare_headers()
                (self.bin / "git").write_text(FETCH_GIT)
                (self.bin / "curl").write_text(FETCH_CURL)
                (self.calls / "git").unlink(missing_ok=True)
                (self.calls / "curl").unlink(missing_ok=True)
                script = self.changed_pins_script(variable)
                result = self.run_script("headers", str(deps), script=script)
                self.assertEqual(result.returncode, 0, result.stderr)
                self.assertEqual((self.calls / "git").read_text().count("clone"), 2)
                self.assertTrue((self.calls / "curl").is_file())
                self.assertIn("-updated", (deps / ".headers-version").read_text())
                (self.bin / "git").write_text(REFUSE)
                (self.bin / "curl").write_text(REFUSE)
                result = self.run_script("headers", str(deps), script=script)
                self.assertEqual(result.returncode, 0, result.stderr)

    def test_unstamped_headers_are_refetched(self):
        deps = self.prepare_headers()
        (deps / ".headers-version").unlink()
        (self.bin / "git").write_text(FETCH_GIT)
        (self.bin / "curl").write_text(FETCH_CURL)
        result = self.run_script("headers", str(deps))
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual((self.calls / "git").read_text().count("clone"), 2)
        self.assertTrue((self.calls / "curl").is_file())

    def test_failed_pin_refresh_leaves_no_valid_stamp(self):
        deps = self.prepare_headers()
        (self.bin / "git").write_text(FETCH_GIT)
        (self.bin / "curl").write_text(FETCH_CURL + "exit 22\n")
        script = self.changed_pins_script("SDK")
        result = self.run_script("headers", str(deps), script=script)
        self.assertNotEqual(result.returncode, 0)
        self.assertFalse((deps / ".headers-version").exists())
        self.assertEqual(list(deps.glob(".headers.*")), [])
        result = self.run_script("build", str(deps), str(self.tmp / "linuxfs"), script=script)
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("Stale Mali compatibility layer header pins:", result.stderr)
        self.assertFalse((self.calls / "cc").exists())

    def test_build_refuses_headers_stamped_with_different_pins(self):
        deps = self.prepare_headers()
        script = self.changed_pins_script("BCDEC")
        result = self.run_script("build", str(deps), str(self.tmp / "linuxfs"), script=script)
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("Stale Mali compatibility layer header pins:", result.stderr)
        self.assertFalse((self.calls / "cc").exists())

    def test_wrong_arguments_print_usage(self):
        for args in ((), ("build", "deps"), ("headers",), ("pack", "a", "b"), ("extract", "archive")):
            result = self.run_script(*args)
            self.assertEqual(result.returncode, 2, args)
            self.assertIn("usage:", result.stderr)

    def test_the_apk_takes_the_layer_from_the_tree_not_the_pinned_bundle(self):
        components = workflow_step("Build the non-Adreno test additions")
        self.assertIn('bash tools/venus/build-layer.sh build build/layer-deps "$D"', components)
        self.assertIn("D=app/src/main/assets/linuxfs", components)

        fetch = workflow_step("Fetch the Mali (Venus) component")
        self.assertIn("bash tools/venus/build-layer.sh extract venus.tzst app/src/main", fetch)

        self.assertNotIn("/venus/layer", (ROOT / "tools/venus/ci-build.sh").read_text())
        local = (ROOT / "tools/build_local.sh").read_text()
        self.assertIn('bash tools/venus/build-layer.sh build build/layer-deps "$d"', local)


if __name__ == "__main__":
    unittest.main()
