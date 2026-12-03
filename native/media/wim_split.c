/* SPDX-License-Identifier: GPL-3.0-only */
#include "wimlib.h"

struct reporter {
    void (*update)(uint64_t, uint64_t, void *);
    void *context;
    uint64_t completed;
    uint64_t total;
};

static enum wimlib_progress_status
report(enum wimlib_progress_msg message, union wimlib_progress_info *info, void *opaque)
{
    struct reporter *r = opaque;
    if (message == WIMLIB_PROGRESS_MSG_SPLIT_BEGIN_PART ||
        message == WIMLIB_PROGRESS_MSG_SPLIT_END_PART) {
        r->completed = info->split.completed_bytes;
        r->total = info->split.total_bytes;
        r->update(r->completed, r->total, r->context);
    } else if (message == WIMLIB_PROGRESS_MSG_WRITE_STREAMS && r->total != 0) {
        uint64_t done = r->completed + info->write_streams.completed_compressed_bytes;
        r->update(done > r->total ? r->total : done, r->total, r->context);
    }
    return WIMLIB_PROGRESS_STATUS_CONTINUE;
}

int pocket_split_wim(const char *source, const char *destination, uint64_t limit,
                     void (*update)(uint64_t, uint64_t, void *), void *context)
{
    WIMStruct *wim = NULL;
    int status = wimlib_open_wim(source, 0, &wim);
    if (status != 0)
        return status;
    struct reporter r = {update, context, 0, 0};
    wimlib_register_progress_function(wim, report, &r);
    status = wimlib_split(wim, destination, limit, 0);
    wimlib_free(wim);
    return status;
}

static int small_regular_file(const struct wimlib_dir_entry *entry, void *unused)
{
    (void) unused;
    return (entry->attributes & (WIMLIB_FILE_ATTRIBUTE_DIRECTORY |
                                 WIMLIB_FILE_ATTRIBUTE_REPARSE_POINT |
                                 WIMLIB_FILE_ATTRIBUTE_DEVICE)) != 0 ||
           entry->streams[0].resource.uncompressed_size > 8 * 1024 * 1024;
}

int pocket_extract_boot(const char *source, const char *destination, int flags)
{
    if (wimlib_global_init(WIMLIB_INIT_FLAG_DEFAULT_CASE_INSENSITIVE) != 0)
        return 0;
    WIMStruct *wim = NULL;
    if (wimlib_open_wim(source, 0, &wim) != 0)
        return 0;
    struct wimlib_wim_info info;
    int result = 0;
    if (wimlib_get_wim_info(wim, &info) == 0) {
        const char *paths[] = {"/Windows/Boot/EFI/bootmgfw.efi", "/Windows/Boot/DVD/EFI/bcd"};
        int image = info.boot_index == 0 ? 1 : (int) info.boot_index;
        for (int i = 0; i < 2; i++) {
            if ((flags & (1 << i)) &&
                wimlib_iterate_dir_tree(wim, image, paths[i], 0, small_regular_file, NULL) == 0 &&
                wimlib_extract_paths(wim, image, destination, &paths[i], 1,
                    WIMLIB_EXTRACT_FLAG_NO_ACLS | WIMLIB_EXTRACT_FLAG_NO_PRESERVE_DIR_STRUCTURE) == 0)
                result |= 1 << i;
        }
    }
    wimlib_free(wim);
    return result;
}
