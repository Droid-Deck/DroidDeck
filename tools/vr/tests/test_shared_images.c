#define _GNU_SOURCE
#include <assert.h>
#include <errno.h>
#include "../src/vk_layer_droiddeck_vr.c"

static VkImage next_image;
static unsigned allocations;

static VkResult VKAPI_CALL mock_image(VkDevice device, const VkImageCreateInfo *info,
                                      const VkAllocationCallbacks *allocator, VkImage *output) {
    (void)device; (void)info; (void)allocator;
    *output = next_image;
    return VK_SUCCESS;
}

static VkResult VKAPI_CALL mock_allocate(VkDevice device, const VkMemoryAllocateInfo *info,
                                         const VkAllocationCallbacks *allocator, VkDeviceMemory *output) {
    (void)device; (void)allocator;
    for (const VkBaseInStructure *p = info->pNext; p; p = p->pNext)
        if (p->sType == VK_STRUCTURE_TYPE_IMPORT_MEMORY_FD_INFO_KHR) close(((const VkImportMemoryFdInfoKHR *)p)->fd);
    *output = (VkDeviceMemory)(uintptr_t)++allocations;
    return VK_SUCCESS;
}

static PFN_vkVoidFunction VKAPI_CALL mock_proc(VkDevice device, const char *name) {
    (void)device;
    if (!strcmp(name, "vkCreateImage")) return (PFN_vkVoidFunction)mock_image;
    if (!strcmp(name, "vkAllocateMemory")) return (PFN_vkVoidFunction)mock_allocate;
    assert(0);
    return NULL;
}

static struct droiddeck_shared_image sample(uint64_t inode, uint32_t width) {
    struct droiddeck_shared_image image;
    memset(&image, 0, sizeof(image));
    image.device = 7; image.inode = inode; image.format = 43; image.width = width; image.height = 1440;
    return image;
}

static void check_table(void) {
    static struct droiddeck_shared_images table;
    struct droiddeck_shared_image found, image = sample(11, 1536);
    assert(!droiddeck_shared_images_find(&table, 7, 11, &found));
    droiddeck_shared_images_put(&table, &image);
    assert(droiddeck_shared_images_find(&table, 7, 11, &found) && found.width == 1536);
    assert(!droiddeck_shared_images_find(&table, 8, 11, &found));
    image.width = 1024;
    droiddeck_shared_images_put(&table, &image);
    assert(table.next == 1);
    assert(droiddeck_shared_images_find(&table, 7, 11, &found) && found.width == 1024);
    struct droiddeck_shared_image nothing = sample(0, 1);
    droiddeck_shared_images_put(&table, &nothing);
    assert(table.next == 1 && !droiddeck_shared_images_find(&table, 7, 0, &found));
    for (uint64_t inode = 100; inode < 100 + DROIDDECK_SHARED_IMAGE_SLOTS; inode++) {
        image = sample(inode, (uint32_t)inode);
        droiddeck_shared_images_put(&table, &image);
    }
    assert(!droiddeck_shared_images_find(&table, 7, 11, &found));
    assert(droiddeck_shared_images_find(&table, 7, 100 + DROIDDECK_SHARED_IMAGE_SLOTS - 1, &found));
    uint32_t sequence = table.slots[5].sequence;
    table.slots[5].sequence = sequence | 1u;
    assert(!droiddeck_shared_image_load(&table.slots[5], &found));
    table.slots[5].sequence = sequence;
    assert(droiddeck_shared_image_load(&table.slots[5], &found));
    droiddeck_shared_images_clear(&table);
    assert(!droiddeck_shared_images_find(&table, 7, 100 + DROIDDECK_SHARED_IMAGE_SLOTS - 1, &found));
}

static int temporary_file(const char *directory, const char *name, off_t size) {
    char path[512];
    snprintf(path, sizeof(path), "%s/%s", directory, name);
    int fd = open(path, O_RDWR | O_CREAT | O_TRUNC | O_CLOEXEC, 0600);
    assert(fd >= 0 && ftruncate(fd, size) == 0);
    return fd;
}

static int lookup(const struct droiddeck_shared_images *table, int fd, struct droiddeck_shared_image *out) {
    struct stat metadata;
    assert(fstat(fd, &metadata) == 0);
    return droiddeck_shared_images_find(table, (uint64_t)metadata.st_dev, (uint64_t)metadata.st_ino, out);
}

static void import_image(VkDevice device, const VkImageCreateInfo *info, VkImage image, int fd, int dedicated_import) {
    PFN_vkAllocateMemory allocate = (PFN_vkAllocateMemory)shared_image_hook("vkAllocateMemory");
    VkImage created = VK_NULL_HANDLE;
    next_image = image;
    if (info) assert(CreateImage(device, info, NULL, &created) == VK_SUCCESS && created == image);
    int descriptor = dup(fd);
    VkImportMemoryFdInfoKHR import = {VK_STRUCTURE_TYPE_IMPORT_MEMORY_FD_INFO_KHR, NULL,
                                      VK_EXTERNAL_MEMORY_HANDLE_TYPE_OPAQUE_FD_BIT, descriptor};
    VkMemoryDedicatedAllocateInfo dedicated = {VK_STRUCTURE_TYPE_MEMORY_DEDICATED_ALLOCATE_INFO, &import, image, VK_NULL_HANDLE};
    VkMemoryAllocateInfo allocation = {VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO, dedicated_import ? (const void *)&dedicated : &import, 4096, 0};
    VkDeviceMemory memory = VK_NULL_HANDLE;
    assert(allocate(device, &allocation, NULL, &memory) == VK_SUCCESS && memory);
    assert(fcntl(descriptor, F_GETFD) == -1 && errno == EBADF);
}

int main(void) {
    setenv("DROIDDECK_VR_LAYER_QUIET", "1", 1);
    check_table();

    char directory[] = "/tmp/droiddeck-shared-images-XXXXXX";
    assert(mkdtemp(directory));
    setenv("XDG_RUNTIME_DIR", directory, 1);
    char runtime[512];
    snprintf(runtime, sizeof(runtime), "%s/droiddeck-steamvr", directory);
    assert(mkdir(runtime, 0700) == 0);
    assert(!droiddeck_shared_images_map(0));
    close(temporary_file(runtime, DROIDDECK_SHARED_IMAGES_NAME, 16));
    assert(!droiddeck_shared_images_map(0));
    struct droiddeck_shared_images *stale = droiddeck_shared_images_map(1);
    assert(stale);
    struct droiddeck_shared_image old = sample(5, 99);
    droiddeck_shared_images_put(stale, &old);
    const struct droiddeck_shared_images *table = droiddeck_shared_images_map(0);
    struct droiddeck_shared_image found;
    assert(table && droiddeck_shared_images_find(table, 7, 5, &found));

    program_invocation_short_name = "vrwebhelper";
    assert(!shared_image_hook("vkAllocateMemory") && !images_wanted());
    program_invocation_short_name = "vrcompositor";
    assert(shared_image_hook("vkAllocateMemory") == (PFN_vkVoidFunction)AllocateMemory);
    assert(!shared_image_hook("vkCreateSemaphore"));

    void *dispatch = &dispatch;
    VkDevice device = (VkDevice)&dispatch;
    g_dev[0] = (struct dev){device, mock_proc, NULL, 1, 0, 0, 0};

    VkFormat formats[] = {VK_FORMAT_R8G8B8A8_SRGB, VK_FORMAT_R8G8B8A8_UNORM, VK_FORMAT_B8G8R8A8_UNORM};
    VkImageFormatListCreateInfo list = {VK_STRUCTURE_TYPE_IMAGE_FORMAT_LIST_CREATE_INFO, NULL, 3, formats};
    VkExternalMemoryImageCreateInfo external = {VK_STRUCTURE_TYPE_EXTERNAL_MEMORY_IMAGE_CREATE_INFO, &list,
                                                VK_EXTERNAL_MEMORY_HANDLE_TYPE_OPAQUE_FD_BIT};
    VkImageCreateInfo info = {VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO, &external, VK_IMAGE_CREATE_MUTABLE_FORMAT_BIT,
                              VK_IMAGE_TYPE_2D, VK_FORMAT_R8G8B8A8_SRGB, {1536, 1440, 1}, 1, 1, VK_SAMPLE_COUNT_1_BIT,
                              VK_IMAGE_TILING_OPTIMAL, VK_IMAGE_USAGE_TRANSFER_SRC_BIT | VK_IMAGE_USAGE_SAMPLED_BIT,
                              VK_SHARING_MODE_EXCLUSIVE, 0, NULL, VK_IMAGE_LAYOUT_UNDEFINED};

    int game = temporary_file(directory, "game-image", 8192);
    import_image(device, &info, (VkImage)(uintptr_t)0x100, game, 1);
    assert(!droiddeck_shared_images_find(table, 7, 5, &found));
    assert(lookup(table, game, &found));
    assert(found.format == VK_FORMAT_R8G8B8A8_SRGB && found.width == 1536 && found.height == 1440);
    assert(found.flags == VK_IMAGE_CREATE_MUTABLE_FORMAT_BIT && found.usage == (VK_IMAGE_USAGE_TRANSFER_SRC_BIT | VK_IMAGE_USAGE_SAMPLED_BIT));
    assert(found.mip_levels == 1 && found.array_layers == 1 && found.view_format_count == 3);
    assert(found.view_formats[0] == 43 && found.view_formats[1] == 37 && found.view_formats[2] == 44);

    int again = temporary_file(directory, "same-handle-again", 8192);
    import_image(device, NULL, (VkImage)(uintptr_t)0x100, again, 1);
    assert(!lookup(table, again, &found));

    int shared = temporary_file(directory, "not-dedicated", 8192);
    import_image(device, &info, (VkImage)(uintptr_t)0x200, shared, 0);
    assert(!lookup(table, shared, &found));

    external.handleTypes = VK_EXTERNAL_MEMORY_HANDLE_TYPE_DMA_BUF_BIT_EXT;
    int dmabuf = temporary_file(directory, "dma-buf", 8192);
    import_image(device, &info, (VkImage)(uintptr_t)0x300, dmabuf, 1);
    assert(!lookup(table, dmabuf, &found));
    external.handleTypes = VK_EXTERNAL_MEMORY_HANDLE_TYPE_OPAQUE_FD_BIT;

    info.samples = VK_SAMPLE_COUNT_4_BIT;
    int multisampled = temporary_file(directory, "multisampled", 8192);
    import_image(device, &info, (VkImage)(uintptr_t)0x400, multisampled, 1);
    assert(!lookup(table, multisampled, &found));
    info.samples = VK_SAMPLE_COUNT_1_BIT;

    next_image = (VkImage)(uintptr_t)0x500;
    VkImage created = VK_NULL_HANDLE;
    assert(CreateImage(device, &info, NULL, &created) == VK_SUCCESS);
    info.pNext = NULL;
    int reused = temporary_file(directory, "handle-reused-without-sharing", 8192);
    import_image(device, &info, (VkImage)(uintptr_t)0x500, reused, 1);
    assert(!lookup(table, reused, &found));
    info.pNext = &external;

    list.pNext = NULL;
    external.pNext = NULL;
    int plain = temporary_file(directory, "no-format-list", 8192);
    import_image(device, &info, (VkImage)(uintptr_t)0x600, plain, 1);
    assert(lookup(table, plain, &found) && found.view_format_count == 0);
    assert(lookup(table, game, &found) && found.view_format_count == 3);

    puts("shared images: vrcompositor records the images it imports, skips what the presenter cannot import, stale entries are cleared");
    return 0;
}
