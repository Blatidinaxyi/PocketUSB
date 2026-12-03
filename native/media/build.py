#!/usr/bin/env python3
"""Verify upstream sources and build the libraries linked into PocketUSB's media helper."""

import argparse
from concurrent.futures import ThreadPoolExecutor
import hashlib
import os
from pathlib import Path
import re
import subprocess
import tarfile
from urllib.request import urlopen

HERE = Path(__file__).resolve().parent
ROOT = HERE.parent.parent
SOURCES = {
    "libudfread-1.2.0": (
        "https://download.videolan.org/pub/videolan/libudfread/libudfread-1.2.0.tar.xz",
        "bb477cbd4cfbfc7787d9d05b71ee5e70430f5cfebf1297497f7e83547958050f",
    ),
    "wimlib-1.14.5": (
        "https://wimlib.net/downloads/wimlib-1.14.5.tar.gz",
        "84221a3abd5b91228f15f8e6065c335a336237b5738197b75bf419eea561a194",
    ),
}
ANDROID_TARGETS = {
    "aarch64-linux-android": "aarch64-linux-android26",
    "armv7-linux-androideabi": "armv7a-linux-androideabi26",
}


def source(name, directory):
    url, expected = SOURCES[name]
    archive = directory / url.rsplit("/", 1)[-1]
    if not archive.is_file():
        with urlopen(url, timeout=60) as response:
            data = response.read()
        if hashlib.sha256(data).hexdigest() != expected:
            raise RuntimeError(f"Checksum mismatch: {url}")
        archive.write_bytes(data)
    if hashlib.sha256(archive.read_bytes()).hexdigest() != expected:
        raise RuntimeError(f"Checksum mismatch: {archive}")
    path = directory / name
    with tarfile.open(archive, "r:*") as upstream:
        upstream.extractall(directory, filter="data")
    return path


def build(udf, wim, cache, target, ndk):
    output = cache / target
    output.mkdir(parents=True, exist_ok=True)
    android = target in ANDROID_TARGETS
    if android:
        host = "windows-x86_64" if os.name == "nt" else "linux-x86_64"
        suffix = ".exe" if os.name == "nt" else ""
        tools = ndk / "toolchains" / "llvm" / "prebuilt" / host / "bin"
        compiler = [str(tools / f"clang{suffix}"), f"--target={ANDROID_TARGETS[target]}"]
        archiver = str(tools / f"llvm-ar{suffix}")
    else:
        compiler = [os.environ.get("CC", "cc")]
        archiver = os.environ.get("AR", "ar")
    flags = ["-O2", "-fPIC", "-ffunction-sections", "-fdata-sections", "-D_GNU_SOURCE",
             "-D_FILE_OFFSET_BITS=64"]

    version = (udf / "src" / "udfread-version.h.in").read_text()
    for field, value in zip(("MAJOR", "MINOR", "MICRO"), ("1", "2", "0")):
        version = version.replace(f"@UDFREAD_VERSION_{field}@", value)
    (output / "udfread-version.h").write_text(version)
    udf_flags = ["-I", str(output), "-I", str(udf / "src"),
                 "-DHAVE_UDFREAD_VERSION_H=1", "-DHAVE_UNISTD_H=1",
                 "-DHAVE_FCNTL_H=1", "-DHAVE_PTHREAD_H=1", "-DHAVE_SYS_TYPES_H=1"]

    # Library source list and POSIX feature switches from the pinned release's
    # Makefile.am and configure.ac. FUSE and NTFS-3G are outside this helper.
    makefile = (wim / "Makefile.am").read_text()
    core = makefile.split("libwim_la_SOURCES =", 1)[1].split("if WITH_NTFS_3G", 1)[0]
    objects = re.findall(r"^\s*(src/[\w-]+\.c)\s*\\", core, re.MULTILINE)
    if len(objects) < 60:
        raise RuntimeError("Unexpected wimlib source layout")
    objects += ["src/unix_apply.c", "src/unix_capture.c"]
    macros = (
        "ALLOCA_H BYTESWAP_H ENDIAN_H FDOPENDIR FLOCK FSETXATTR FSTATAT FUTIMENS "
        "LGETXATTR LLISTXATTR LSETXATTR OPENAT POSIX_FALLOCATE PTHREAD READLINKAT "
        "STAT_NANOSECOND_PRECISION SYS_FILE_H SYS_SYSCALL_H SYS_XATTR_H UTIMENSAT UTIME_H"
    )
    (output / "config.h").write_text('#define PACKAGE_VERSION "1.14.5"\n' +
                                    "".join(f"#define HAVE_{k} 1\n" for k in macros.split()))
    wim_flags = ["-DHAVE_CONFIG_H", "-I", str(output), "-I", str(wim / "include")]
    if android:
        wim_flags += ["-I", str(HERE / "android")]
        # Clang rejects a pointer comparison as a C static assertion.
        blob_table = wim / "src" / "blob_table.c"
        patched = re.sub(
            r"STATIC_ASSERT\(\(void\*\)&blob->file_on_disk ==\s*\(void\*\)&blob->attached_buffer\);",
            "STATIC_ASSERT(offsetof(struct blob_descriptor, file_on_disk) ==\n"
            "                              offsetof(struct blob_descriptor, attached_buffer));",
            blob_table.read_text(),
        )
        blob_table.write_text(patched)

    inputs = [(udf / "src" / f, udf_flags) for f in
              ("udfread.c", "ecma167.c", "default_blockinput.c", "udfread-version.c")]
    inputs += [(wim / f, wim_flags) for f in objects]
    inputs.append((HERE / "wim_split.c", wim_flags))

    def compile_one(item):
        path, options = item
        object_file = output / f"{path.stem}.o"
        subprocess.run(compiler + flags + options + ["-c", str(path), "-o", str(object_file)], check=True)
        return str(object_file)

    with ThreadPoolExecutor(max_workers=min(8, os.cpu_count() or 1)) as workers:
        object_files = list(workers.map(compile_one, inputs))
    archive = output / "libpocketmedia.a"
    temporary_archive = output / "libpocketmedia.new.a"
    temporary_archive.unlink(missing_ok=True)
    subprocess.run([archiver, "rcs", str(temporary_archive), *object_files], check=True)
    temporary_archive.replace(archive)
    print(f"Built libpocketmedia.a for {target}", flush=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--ndk", type=Path)
    parser.add_argument("--host", action="store_true", help="Build for Linux host tests")
    parser.add_argument("--cache", type=Path, default=ROOT / ".tools" / "media")
    arguments = parser.parse_args()
    if arguments.host == bool(arguments.ndk):
        parser.error("Choose either --host or --ndk")
    cache = arguments.cache.resolve()
    upstream = cache / "sources"
    upstream.mkdir(parents=True, exist_ok=True)
    udf, wim = (source(name, upstream) for name in SOURCES)
    # UDF physical partition numbers come from the logical volume's Type 1
    # map. Microsoft's disc authoring tool can assign a nonzero number.
    # Select the physical descriptor without assuming its number.
    # libudfread still checks that the Type 1 map refers to that descriptor.
    udf_source = udf / "src" / "udfread.c"
    code = udf_source.read_text(encoding="utf-8")
    call = "if (_read_vds(input, 0, &vds) < 0) {"
    if code.count(call) != 1:
        raise RuntimeError("Unexpected libudfread volume descriptor lookup")
    code = code.replace(call, "if (_read_vds(input, -1, &vds) < 0) {", 1)
    udf_source.write_text(code, encoding="utf-8")
    for target in (["host"] if arguments.host else ANDROID_TARGETS):
        build(udf, wim, cache, target, arguments.ndk)


if __name__ == "__main__":
    main()
