/* SPDX-License-Identifier: GPL-3.0-only */
#ifndef POCKETUSB_ANDROID_GLOB_H
#define POCKETUSB_ANDROID_GLOB_H

#include_next <glob.h>

/* Bionic exports glob starting with API 28. PocketUSB supplies explicit
 * filenames to wimlib and never calls its wildcard reference API. */
static inline int pocketusb_glob(const char *pattern, int flags,
                                int (*on_error)(const char *, int), glob_t *result)
{
    (void) pattern;
    (void) flags;
    (void) on_error;
    (void) result;
    return GLOB_NOMATCH;
}

static inline void pocketusb_globfree(glob_t *result)
{
    (void) result;
}

#define glob pocketusb_glob
#define globfree pocketusb_globfree
#endif
