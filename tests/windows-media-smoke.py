#!/usr/bin/env python3
"""Exercise the native installer builder with ISO9660 and UDF fixtures on Linux."""

import argparse
import binascii
from pathlib import Path
import shutil
import struct
import subprocess
import tempfile


def efi_header(machine=0x8664):
    pe = bytearray(158)
    pe[:2] = b"MZ"
    struct.pack_into("<I", pe, 60, 64)
    pe[64:68] = b"PE\0\0"
    struct.pack_into("<H", pe, 68, machine)
    struct.pack_into("<H", pe, 84, 112)
    struct.pack_into("<H", pe, 88, 0x20b)
    struct.pack_into("<H", pe, 156, 10)
    return pe


def use_nonzero_udf_partition(iso):
    """Reproduce the physical partition number in the Windows 10 ISO."""
    block_size = 2048
    with iso.open("r+b") as disc:
        disc.seek(256 * block_size)
        anchor = disc.read(block_size)
        assert struct.unpack_from("<H", anchor)[0] == 2
        for size, first in struct.iter_unpack("<II", anchor[16:32]):
            changed = set()
            for lba in range(first, first + size // block_size):
                position = lba * block_size
                disc.seek(position)
                descriptor = bytearray(disc.read(block_size))
                tag = struct.unpack_from("<H", descriptor)[0]
                if tag == 5:
                    number_offset = 22
                elif tag == 6:
                    assert descriptor[440:442] == bytes([1, 6])
                    number_offset = 444
                else:
                    continue
                struct.pack_into("<H", descriptor, number_offset, 0x0BAD)
                crc_length = struct.unpack_from("<H", descriptor, 10)[0]
                struct.pack_into("<H", descriptor, 8, binascii.crc_hqx(descriptor[16:16 + crc_length], 0))
                descriptor[4] = (sum(descriptor[:4]) + sum(descriptor[5:16])) % 256
                disc.seek(position)
                disc.write(descriptor)
                changed.add(tag)
            assert changed == {5, 6}


def build_and_check(builder, iso, image, scratch, filesystem, phase=None):
    result = subprocess.run([builder, iso, image, scratch, "0"], text=True, capture_output=True)
    if result.returncode:
        raise RuntimeError(f"Builder exited with {result.returncode}\n{result.stdout}\n{result.stderr}")
    log = result.stdout.splitlines()
    assert f"SOURCE {filesystem}" in log, log
    assert "STAGE verify" in log and "STAGE save" in log, log
    if phase:
        assert f"STAGE {phase}" in log, log
    with image.open("rb") as disk:
        disk.seek(512)
        assert disk.read(8) == b"EFI PART"
        disk.seek(2048 * 512 + 82)
        assert disk.read(8) == b"FAT32   "
        disk.seek(-512, 2)
        assert disk.read(8) == b"EFI PART"
    print(f"{filesystem} verified: {image.name}", flush=True)
    return log


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("builder", type=Path)
    parser.add_argument("--large-wim", action="store_true", help="Also test a WIM over 4 GiB (requires 25 GiB free)")
    args = parser.parse_args()
    with tempfile.TemporaryDirectory(prefix="pocketusb-media-") as directory:
        base = Path(directory)
        root = base / "disc"
        sources = root / "sources"
        payload = base / "payload"
        scratch = base / "scratch"
        for folder in (sources, root / "EFI/BOOT", root / "EFI/Microsoft/Boot", root / "boot", payload, scratch):
            folder.mkdir(parents=True, exist_ok=True)
        (root / "EFI/BOOT/BOOTX64.EFI").write_bytes(efi_header())
        (root / "EFI/Microsoft/Boot/BCD").write_bytes(b"regf")
        for name in ("boot/boot.sdi", "bootmgr", "bootmgr.efi", "setup.exe"):
            (root / name).write_bytes(b"fixture")
        (payload / "test.txt").write_text("PocketUSB\n")
        wim = sources / "install.wim"
        wimlib = shutil.which("wimlib-imagex") or "wimlib-imagex"
        subprocess.run([wimlib, "capture", payload, wim, "Setup", "--compress=none"], check=True)
        shutil.copyfile(wim, sources / "boot.wim")
        iso = base / "test.iso"
        image = base / "test.img"
        geniso = ["genisoimage", "-quiet", "-iso-level", "3", "-J", "-o", iso]
        subprocess.run([*geniso, root], check=True)
        build_and_check(args.builder.resolve(), iso, image, scratch, "ISO9660")

        wim.unlink()
        subprocess.run([wimlib, "capture", payload, sources / "install.esd", "Setup",
                        "--compress=LZMS", "--solid"], check=True)
        image.unlink()
        subprocess.run([*geniso, "-udf", root], check=True)
        use_nonzero_udf_partition(iso)
        build_and_check(args.builder.resolve(), iso, image, scratch, "UDF")

        # A native helper must never replace a file supplied as the output.
        original_size = image.stat().st_size
        existing = subprocess.run([args.builder.resolve(), iso, image, scratch, "0"],
                                  capture_output=True, text=True)
        assert existing.returncode != 0 and "WINDOWS_CREATE_IMG" in existing.stderr
        assert image.stat().st_size == original_size
        image.unlink()
        if shutil.disk_usage(base).free < (200 << 30):
            low_space = subprocess.run([args.builder.resolve(), iso, image, scratch, "200"],
                                       capture_output=True, text=True)
            assert low_space.returncode != 0 and "WINDOWS_NO_SPACE" in low_space.stderr
            assert not image.exists()

        # Recovery from the WinPE WIM when the ISO's EFI files are absent.
        efi = root / "EFI/BOOT/BOOTX64.EFI"
        bcd = root / "EFI/Microsoft/Boot/BCD"
        efi.unlink()
        bcd.unlink()
        winpe = base / "winpe"
        manager = winpe / "Windows/Boot/EFI/bootmgfw.efi"
        dvd_bcd = winpe / "Windows/Boot/DVD/EFI/BCD"
        manager.parent.mkdir(parents=True)
        dvd_bcd.parent.mkdir(parents=True)
        manager.write_bytes(efi_header())
        dvd_bcd.write_bytes(b"regf" + (
            "\\sources\\boot.wim\0\\windows\\system32\\boot\\winload.efi\0"
        ).encode("utf-16le"))
        (sources / "boot.wim").unlink()
        subprocess.run([wimlib, "capture", winpe, sources / "boot.wim", "PE", "--boot"], check=True)
        subprocess.run([*geniso, "-udf", root], check=True)
        recovered = build_and_check(args.builder.resolve(), iso, image, scratch, "UDF", "boot_recovery")
        assert "BOOT boot manager from boot.wim" in recovered and "BOOT UEFI BCD from boot.wim" in recovered
        image.unlink()
        bcd.write_bytes(b"regf")

        (root / "EFI/BOOT/BOOTX64.EFI").write_bytes(efi_header(machine=0x14c))
        subprocess.run([*geniso, "-udf", root], check=True)
        invalid = subprocess.run([args.builder.resolve(), iso, image, scratch, "0"],
                                 capture_output=True, text=True)
        assert invalid.returncode != 0 and "WINDOWS_NOT_X64" in invalid.stderr
        assert not image.exists()

        if args.large_wim:
            (root / "EFI/BOOT/BOOTX64.EFI").write_bytes(efi_header())
            (sources / "install.esd").unlink()
            for index in range(3):
                with (payload / f"large{index}.bin").open("wb") as stream:
                    stream.write(bytes([index + 1]))
                    stream.truncate(1500 << 20)
            subprocess.run([wimlib, "capture", payload, wim, "Large setup", "--compress=none"], check=True)
            assert wim.stat().st_size >= 1 << 32
            subprocess.run([*geniso, "-udf", "-allow-limited-size", root], check=True)
            build_and_check(args.builder.resolve(), iso, image, scratch, "UDF", "split")
            assert not list(scratch.iterdir())


if __name__ == "__main__":
    main()
