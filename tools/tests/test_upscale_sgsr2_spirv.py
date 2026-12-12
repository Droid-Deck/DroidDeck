"""The SGSR 2 SPIR-V that sgsr2_gpu.c builds its passes from (sgsr2_spv.h) must come from the committed sources."""
from pathlib import Path
import hashlib
import re
import shutil
import struct
import subprocess
import sys
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[2]
HEADER = ROOT / 'tools/upscale/layer/shaders/sgsr2_spv.h'
GENERATOR = ROOT / 'tools/upscale/layer/shaders/gen_sgsr2_spv.py'
GPU_C = ROOT / 'tools/upscale/layer/sgsr2_gpu.c'
SOURCES = {
    'sgsr2_convert': ROOT / 'tools/upscale/layer/shaders/sgsr2_convert.comp',
    'sgsr2_activate': ROOT / 'tools/upscale/layer/shaders/sgsr2_activate.comp',
    'sgsr2_upscale': ROOT / 'tools/upscale/layer/shaders/sgsr2_upscale.comp',
}
LAYOUTS = {'sgsr2_convert': 'b_conv', 'sgsr2_activate': 'b_act', 'sgsr2_upscale': 'b_up'}
STALE = 'sgsr2_spv.h is stale: run python3 tools/upscale/layer/shaders/gen_sgsr2_spv.py and commit the header'
# Capabilities upstream's downloaded sgsr2_*.spv already need (Shader, ImageGatherExtended, ImageQuery).
ALLOWED_CAPABILITIES = {1, 25, 50}


def header_modules(text: str) -> dict[str, list[int]]:
    modules = {}
    for name, count, body in re.findall(r'static const uint32_t (\w+)_spv\[(\d+)\] = \{(.*?)\};', text, re.S):
        words = [int(w, 16) for w in re.findall(r'0x[0-9a-f]{8}', body)]
        if len(words) != int(count):
            raise AssertionError(f'{name}: declared {count} words, has {len(words)}')
        modules[name] = words
    return modules


def instructions(words: list[int]):
    i = 5
    while i < len(words):
        count, opcode = words[i] >> 16, words[i] & 0xffff
        if count == 0:
            raise AssertionError('zero-length instruction')
        yield opcode, words[i + 1:i + count]
        i += count


def descriptor_bindings(words: list[int]) -> dict[int, str]:
    """binding -> Vulkan descriptor type name, for set 0."""
    types, pointers, variables, bindings, sets = {}, {}, {}, {}, {}
    for op, args in instructions(words):
        if op == 71 and args[1] == 33:    # OpDecorate Binding
            bindings[args[0]] = args[2]
        elif op == 71 and args[1] == 34:  # OpDecorate DescriptorSet
            sets[args[0]] = args[2]
        elif op == 25:                    # OpTypeImage: id, sampled type, dim, depth, arrayed, ms, sampled
            types[args[0]] = ('image', args[6])
        elif op == 27:                    # OpTypeSampledImage
            types[args[0]] = ('sampled_image', None)
        elif op == 30:                    # OpTypeStruct
            types[args[0]] = ('struct', None)
        elif op == 32:                    # OpTypePointer: id, storage class, type
            pointers[args[0]] = (args[1], args[2])
        elif op == 59:                    # OpVariable: type, id, storage class
            variables[args[1]] = (args[2], args[0])
    out = {}
    for var, binding in bindings.items():
        if sets.get(var) != 0:
            raise AssertionError(f'variable %{var} is not in descriptor set 0')
        storage, pointer = variables[var]
        kind, sampled = types[pointers[pointer][1]]
        if storage == 2 and kind == 'struct':
            out[binding] = 'UNIFORM_BUFFER'
        elif storage == 0 and kind == 'sampled_image':
            out[binding] = 'COMBINED_IMAGE_SAMPLER'
        elif storage == 0 and kind == 'image' and sampled == 2:
            out[binding] = 'STORAGE_IMAGE'
        else:
            raise AssertionError(f'binding {binding}: unexpected storage class {storage} / {kind}')
    return out


class Sgsr2SpirvHeaderTest(unittest.TestCase):
    def setUp(self):
        self.text = HEADER.read_text()
        self.modules = header_modules(self.text)

    def test_recorded_source_hashes_match_the_sources(self):
        recorded = dict(re.findall(r'/\* source: (\w+)\.comp sha256 ([0-9a-f]{64}) \*/', self.text))
        self.assertEqual(set(SOURCES), set(recorded), STALE)
        self.assertEqual(set(SOURCES), set(self.modules), STALE)
        for name, src in SOURCES.items():
            self.assertEqual(hashlib.sha256(src.read_bytes()).hexdigest(), recorded[name], f'{src.name}: {STALE}')

    def test_modules_need_nothing_upstream_did_not(self):
        for name, words in self.modules.items():
            self.assertEqual(0x07230203, words[0], name)
            self.assertEqual(0x00010300, words[1], f'{name}: SPIR-V 1.3 (Vulkan 1.1) like upstream')
            ops = list(instructions(words))
            capabilities = {args[0] for op, args in ops if op == 17}
            self.assertLessEqual(capabilities, ALLOWED_CAPABILITIES, name)
            self.assertFalse([args for op, args in ops if op == 10], f'{name}: no OpExtension')
            self.assertFalse([args for op, args in ops if op == 59 and args[2] == 9], f'{name}: no push constants')

    def test_bindings_match_the_descriptor_set_layouts_in_sgsr2_gpu_c(self):
        code = GPU_C.read_text()
        for name, array in LAYOUTS.items():
            block = re.search(rf'VkDescriptorSetLayoutBinding {array}\[\d+\] = \{{(.*?)\}};', code, re.S)
            self.assertIsNotNone(block, array)
            c_layout = {int(b): t for b, t in re.findall(r'\{(\d+), VK_DESCRIPTOR_TYPE_(\w+),', block.group(1))}
            self.assertEqual(c_layout, descriptor_bindings(self.modules[name]), f'{name} vs {array}')
            call = re.search(rf's2_create_layout\(vk, {array},\s*(\d+),\s*(\d+),', code)
            self.assertIsNotNone(call, array)
            self.assertEqual((len(c_layout), 0), (int(call.group(1)), int(call.group(2))), array)

    @unittest.skipUnless(shutil.which('spirv-val'), 'needs spirv-val')
    def test_modules_validate_for_vulkan_1_1(self):
        with tempfile.TemporaryDirectory() as folder:
            for name, words in self.modules.items():
                spv = Path(folder) / f'{name}.spv'
                spv.write_bytes(struct.pack(f'<{len(words)}I', *words))
                result = subprocess.run(['spirv-val', '--target-env', 'vulkan1.1', str(spv)], capture_output=True, text=True)
                self.assertEqual(0, result.returncode, f'{name}: {result.stdout}{result.stderr}')

    @unittest.skipUnless(shutil.which('glslangValidator'), 'needs glslangValidator')
    def test_rebuild_matches_the_committed_header(self):
        recorded = re.search(r'/\* compiler: glslangValidator (\S+) ', self.text).group(1)
        first = subprocess.run(['glslangValidator', '--version'], capture_output=True, text=True, check=True).stdout
        installed = first.splitlines()[0].split(':', 1)[1].strip()
        if installed != recorded:
            self.skipTest(f'header built with glslang {recorded}, this host has {installed}')
        with tempfile.TemporaryDirectory() as folder:
            out = Path(folder) / 'sgsr2_spv.h'
            subprocess.run([sys.executable, str(GENERATOR), '--out', str(out)], check=True, capture_output=True)
            self.assertEqual(out.read_text(), self.text, STALE)


if __name__ == '__main__':
    unittest.main()
