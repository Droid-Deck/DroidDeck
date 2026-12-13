from pathlib import Path
import subprocess
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[2]
PATCH = ROOT / 'tools/dxvk/patches/0006-keyed-mutex-release-flushes-pending-work.patch'
CHECK = ROOT / 'tools/dxvk/check_keyed_mutex_release_flush.py'
TARGET = 'src/d3d11/d3d11_resource.cpp'
SOURCE = '''namespace dxvk {
  HRESULT STDMETHODCALLTYPE D3D11DXGIKeyedMutex::ReleaseSync(
          UINT64                  Key) {
    D3D11CommonTexture* texture = GetCommonTexture(m_resource);
    Rc<DxvkDevice> dxvkDevice = m_device->GetDXVKDevice();

    {
      D3D11ImmediateContext* context = m_device->GetContext();
      D3D10Multithread& multithread = context->GetMultithread();
      static bool s_errorShown = false;

      if (!multithread.GetMultithreadProtected() && !std::exchange(s_errorShown, true))
        Logger::warn("D3D11DXGIKeyedMutex::ReleaseSync: Called without context locking enabled.");

      D3D10DeviceLock lock = context->LockContext();
      context->WaitForResource(*texture->GetImage(), DxvkCsThread::SynchronizeAll, D3D11_MAP_READ_WRITE, 0);
    }

    auto keyedMutex = texture->GetImage()->getKeyedMutex();
    if (keyedMutex)
      return keyedMutex->ReleaseSync(Key);

    return S_OK;
  }
}
'''


def hunk_context(patch):
    lines = []
    for line in patch.read_text().splitlines():
        if line[:1] in (' ', '-') and not line.startswith('---'):
            lines.append(line[1:])
    return lines


class KeyedMutexReleaseFlushTest(unittest.TestCase):
    def run_check(self, source):
        with tempfile.TemporaryDirectory() as temporary:
            path = Path(temporary) / 'd3d11_resource.cpp'
            path.write_text(source)
            return subprocess.run(['python3', '-I', str(CHECK), str(path)],
                                  capture_output=True, text=True, timeout=60)

    def patched(self):
        with tempfile.TemporaryDirectory() as temporary:
            tree = Path(temporary)
            (tree / 'src/d3d11').mkdir(parents=True)
            (tree / TARGET).write_text(SOURCE)
            subprocess.run(['git', 'apply', '--unsafe-paths', '--directory', str(tree), '-C1', str(PATCH)],
                           check=True, cwd=tree, capture_output=True)
            return (tree / TARGET).read_text()

    def test_patch_matches_pinned_release_sync(self):
        for line in hunk_context(PATCH):
            self.assertIn(line, SOURCE.splitlines())

    def test_patched_source_flushes_before_release(self):
        result = self.run_check(self.patched())
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertIn('PASS', result.stdout)

    def test_unpatched_source_is_rejected(self):
        result = self.run_check(SOURCE)
        self.assertNotEqual(result.returncode, 0)
        self.assertIn('FAIL', result.stderr)

    def test_flush_after_wait_is_rejected(self):
        source = SOURCE.replace(
            '      context->WaitForResource(*texture->GetImage(), DxvkCsThread::SynchronizeAll, D3D11_MAP_READ_WRITE, 0);\n',
            '      context->WaitForResource(*texture->GetImage(), DxvkCsThread::SynchronizeAll, D3D11_MAP_READ_WRITE, 0);\n'
            '      context->ExecuteFlush(GpuFlushType::ExplicitFlush, nullptr, true);\n')
        result = self.run_check(source)
        self.assertNotEqual(result.returncode, 0)


if __name__ == '__main__':
    unittest.main()
