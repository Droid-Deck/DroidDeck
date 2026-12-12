#pragma once
#include <fcntl.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/stat.h>
#include <unistd.h>

#define DROIDDECK_SHARED_IMAGES_NAME "shared-images"
#define DROIDDECK_SHARED_IMAGE_SLOTS 64
#define DROIDDECK_SHARED_IMAGE_VIEW_FORMATS 8

struct droiddeck_shared_image {
    uint64_t device, inode, allocation_size;
    uint32_t memory_type, format, width, height, flags, usage, mip_levels, array_layers;
    uint32_t view_format_count;
    uint32_t view_formats[DROIDDECK_SHARED_IMAGE_VIEW_FORMATS];
};

struct droiddeck_shared_image_slot {
    uint32_t sequence, reserved;
    struct droiddeck_shared_image image;
};

struct droiddeck_shared_images {
    uint32_t next, reserved;
    struct droiddeck_shared_image_slot slots[DROIDDECK_SHARED_IMAGE_SLOTS];
};

static inline void droiddeck_shared_image_store(struct droiddeck_shared_image_slot *slot, const struct droiddeck_shared_image *image) {
    uint32_t sequence = __atomic_load_n(&slot->sequence, __ATOMIC_RELAXED);
    __atomic_store_n(&slot->sequence, sequence | 1u, __ATOMIC_RELAXED);
    __atomic_thread_fence(__ATOMIC_RELEASE);
    memcpy(&slot->image, image, sizeof(*image));
    __atomic_store_n(&slot->sequence, (sequence | 1u) + 1u, __ATOMIC_RELEASE);
}

static inline int droiddeck_shared_image_load(const struct droiddeck_shared_image_slot *slot, struct droiddeck_shared_image *out) {
    uint32_t before = __atomic_load_n(&slot->sequence, __ATOMIC_ACQUIRE);
    if (before & 1u) return 0;
    memcpy(out, &slot->image, sizeof(*out));
    __atomic_thread_fence(__ATOMIC_ACQUIRE);
    return __atomic_load_n(&slot->sequence, __ATOMIC_RELAXED) == before;
}

static inline void droiddeck_shared_images_clear(struct droiddeck_shared_images *table) {
    struct droiddeck_shared_image empty;
    memset(&empty, 0, sizeof(empty));
    for (int i = 0; i < DROIDDECK_SHARED_IMAGE_SLOTS; i++) droiddeck_shared_image_store(&table->slots[i], &empty);
}

static inline int droiddeck_shared_images_slot(const struct droiddeck_shared_images *table, uint64_t device, uint64_t inode) {
    struct droiddeck_shared_image current;
    for (int i = 0; i < DROIDDECK_SHARED_IMAGE_SLOTS; i++)
        if (droiddeck_shared_image_load(&table->slots[i], &current) && current.inode == inode && current.device == device) return i;
    return -1;
}

static inline void droiddeck_shared_images_put(struct droiddeck_shared_images *table, const struct droiddeck_shared_image *image) {
    if (!image->inode) return;
    int index = droiddeck_shared_images_slot(table, image->device, image->inode);
    if (index < 0) index = droiddeck_shared_images_slot(table, 0, 0);
    if (index < 0) index = (int)(__atomic_fetch_add(&table->next, 1u, __ATOMIC_RELAXED) % DROIDDECK_SHARED_IMAGE_SLOTS);
    droiddeck_shared_image_store(&table->slots[index], image);
}

static inline void droiddeck_shared_images_remove(struct droiddeck_shared_images *table, uint64_t device, uint64_t inode) {
    if (!inode) return;
    int index = droiddeck_shared_images_slot(table, device, inode);
    if (index < 0) return;
    struct droiddeck_shared_image empty;
    memset(&empty, 0, sizeof(empty));
    droiddeck_shared_image_store(&table->slots[index], &empty);
}

static inline int droiddeck_shared_images_find(const struct droiddeck_shared_images *table, uint64_t device, uint64_t inode,
                                               struct droiddeck_shared_image *out) {
    if (!inode) return 0;
    for (int i = 0; i < DROIDDECK_SHARED_IMAGE_SLOTS; i++) {
        for (int attempt = 0; attempt < 4; attempt++) {
            if (!droiddeck_shared_image_load(&table->slots[i], out)) continue;
            if (out->inode == inode && out->device == device) return 1;
            break;
        }
    }
    return 0;
}

static inline int droiddeck_shared_images_path(char *path, size_t capacity) {
    const char *runtime = getenv("XDG_RUNTIME_DIR");
    int length = snprintf(path, capacity, "%s/droiddeck-steamvr/%s", runtime && *runtime ? runtime : "/run/droiddeck",
                          DROIDDECK_SHARED_IMAGES_NAME);
    return length > 0 && (size_t)length < capacity;
}

static inline void *droiddeck_shared_images_map(int writable) {
    char path[512];
    if (!droiddeck_shared_images_path(path, sizeof(path))) return NULL;
    int fd = writable ? open(path, O_RDWR | O_CREAT | O_CLOEXEC, 0600) : open(path, O_RDONLY | O_CLOEXEC);
    if (fd < 0) return NULL;
    const off_t size = (off_t)sizeof(struct droiddeck_shared_images);
    struct stat metadata;
    int sized = fstat(fd, &metadata) == 0 && (metadata.st_size >= size || (writable && ftruncate(fd, size) == 0));
    void *mapping = sized ? mmap(NULL, (size_t)size, writable ? PROT_READ | PROT_WRITE : PROT_READ, MAP_SHARED, fd, 0) : MAP_FAILED;
    close(fd);
    return mapping == MAP_FAILED ? NULL : mapping;
}
