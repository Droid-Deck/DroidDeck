import importlib.util
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest


ROOT = Path(__file__).resolve().parents[2]
spec = importlib.util.spec_from_file_location("mesa_ahb", ROOT / "tools/ubuntu/mesa-ahb.py")
mesa_ahb = importlib.util.module_from_spec(spec)
spec.loader.exec_module(mesa_ahb)

IMPORT = """
static VkResult
wsi_dma_buf_import_sync_file(int dma_buf_fd, int sync_file_fd)
{
   struct dma_buf_import_sync_file import = {
      .flags = DMA_BUF_SYNC_RW,
      .fd = sync_file_fd,
   };
   int ret = drmIoctl(dma_buf_fd, DMA_BUF_IOCTL_IMPORT_SYNC_FILE, &import);
   if (ret) {
      if (errno == ENOTTY || errno == EBADF || errno == ENOSYS) {
         return VK_ERROR_FEATURE_NOT_PRESENT;
      } else {
         mesa_loge("MESA: failed to import sync file '%s'", strerror(errno));
         return VK_ERROR_OUT_OF_HOST_MEMORY;
      }
   }
   return VK_SUCCESS;
}
"""

HARNESS = r"""
#include <assert.h>
#include <errno.h>
#include <fcntl.h>
#include <stdint.h>
#include <string.h>
#include <unistd.h>
typedef int VkResult;
enum { VK_SUCCESS, VK_ERROR_FEATURE_NOT_PRESENT, VK_ERROR_OUT_OF_HOST_MEMORY };
#define DMA_BUF_SYNC_RW 3
#define DMA_BUF_IOCTL_IMPORT_SYNC_FILE 123
struct dma_buf_import_sync_file { uint32_t flags; int32_t fd; };
static int calls, failure, dma_fd_seen, sync_fd_seen;
static int drmIoctl(int fd, unsigned long request, void *arg)
{
   struct dma_buf_import_sync_file *import = arg;
   calls++;
   assert(request == DMA_BUF_IOCTL_IMPORT_SYNC_FILE);
   assert(import->flags == DMA_BUF_SYNC_RW);
   dma_fd_seen = fd;
   sync_fd_seen = import->fd;
   if (failure) { errno = failure; return -1; }
   return 0;
}
#define mesa_loge(...) ((void)0)
%s
int main(void)
{
   int fd = open("/dev/null", O_RDONLY);
   assert(fd >= 0);
   failure = EINVAL;
   assert(wsi_dma_buf_import_sync_file(fd, -1) == VK_SUCCESS);
   assert(calls == 0);
   assert(fcntl(fd, F_GETFD) >= 0);

   failure = 0;
   assert(wsi_dma_buf_import_sync_file(fd, fd) == VK_SUCCESS);
   assert(calls == 1 && dma_fd_seen == fd && sync_fd_seen == fd);
   assert(fcntl(fd, F_GETFD) >= 0);

   int errors[] = {ENOTTY, EBADF, ENOSYS, EINVAL, ENOMEM, EIO};
   for (unsigned i = 0; i < sizeof(errors) / sizeof(errors[0]); i++) {
      failure = errors[i];
      VkResult expected = i < 3 ? VK_ERROR_FEATURE_NOT_PRESENT : VK_ERROR_OUT_OF_HOST_MEMORY;
      assert(wsi_dma_buf_import_sync_file(fd, fd) == expected);
      assert(calls == (int)i + 2);
   }
   failure = EINVAL;
   assert(wsi_dma_buf_import_sync_file(fd, -2) == VK_ERROR_OUT_OF_HOST_MEMORY);
   assert(sync_fd_seen == -2 && calls == 8);
   assert(close(fd) == 0);
   return 0;
}
"""


class MesaWsiSyncTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        self.source = self.root / "src/vulkan/wsi/wsi_common_drm.c"
        self.source.parent.mkdir(parents=True)
        self.source.write_text(IMPORT)

    def test_patch_is_idempotent(self):
        mesa_ahb.apply_wsi_sync(self.root)
        first = self.source.read_bytes()
        mesa_ahb.apply_wsi_sync(self.root)
        self.assertEqual(first, self.source.read_bytes())

    def test_incompatible_source_is_rejected(self):
        self.source.write_text("unrecognized Mesa source")
        with self.assertRaises(ValueError):
            mesa_ahb.apply_wsi_sync(self.root)
        self.assertEqual(self.source.read_text(), "unrecognized Mesa source")

    @unittest.skipUnless(shutil.which("cc") and shutil.which("patch"), "C compiler and patch required")
    def test_signaled_payload_and_import_errors(self):
        patch = ROOT / "tools/ubuntu/patches/mesa/0004-wsi-handle-signaled-sync-fd.patch"
        result = subprocess.run(
            ["patch", "-d", str(self.root), "-p1", "--batch", "--forward"],
            input=patch.read_text(), capture_output=True, text=True,
        )
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        patched = self.source.read_bytes()
        mesa_ahb.apply_wsi_sync(self.root)
        self.assertEqual(patched, self.source.read_bytes())
        harness = self.root / "sync.c"
        harness.write_text(HARNESS % self.source.read_text())
        executable = self.root / "sync"
        result = subprocess.run(
            ["cc", "-std=c11", "-Wall", "-Wextra", "-Werror", str(harness), "-o", str(executable)],
            capture_output=True, text=True,
        )
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        subprocess.run([str(executable)], check=True)


if __name__ == "__main__":
    unittest.main()
