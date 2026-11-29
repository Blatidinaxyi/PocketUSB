use std::{
    fs::{self, File, OpenOptions},
    io::{self, Read, Seek, SeekFrom},
    path::{Path, PathBuf},
    time::{SystemTime, UNIX_EPOCH},
};
use anyhow::Result;
use fstool::{
    block::{BlockDevice, FileBackend, SlicedBackend},
    fs::fat::{Fat32, FatFormatOpts},
};

use crate::image::{ImageVolume, create_ventoy};

struct Scratch(PathBuf);

impl Scratch {
    fn new(suffix: &str) -> Self {
        let id = SystemTime::now().duration_since(UNIX_EPOCH).unwrap().as_nanos();
        Self(std::env::temp_dir().join(format!("pocketusb-{}-{id}-{suffix}", std::process::id())))
    }

    fn open(&self, create: bool) -> Result<File> {
        Ok(OpenOptions::new().read(true).write(true).create_new(create).open(&self.0)?)
    }
}

impl Drop for Scratch {
    fn drop(&mut self) {
        let _ = fs::remove_file(&self.0);
    }
}

fn read_file(volume: &mut ImageVolume, path: &str) -> Result<Vec<u8>> {
    let mut data = Vec::new();
    volume.read_to(path, &mut data)?;
    Ok(data)
}

fn exercise_files(path: &Path, format: &str) -> Result<()> {
    let reopen = || ImageVolume::open(OpenOptions::new().read(true).write(true).open(path)?);
    let mut fs = reopen()?;
    let (name, total, free) = fs.space()?;
    assert_eq!(name, format);
    assert!(free <= total && free > 100 * 1024 * 1024);
    fs.mkdir("/Фото")?;
    let entry = "/Фото/Новый файл.txt";
    let first = vec![0x3b; 130_000];
    fs.put(entry, &mut first.as_slice(), first.len() as u64, None)?;
    assert!(fs.space()?.2 < free);
    drop(fs);
    let mut fs = reopen()?;
    let ls = fs.list("/Фото")?;
    assert_eq!(ls.len(), 1);
    assert_eq!(ls[0].name, "Новый файл.txt");
    assert_eq!(ls[0].bytes, first.len() as u64);
    assert_eq!(read_file(&mut fs, entry)?, first);
    assert!(fs.put(entry, &mut &b"duplicate"[..], 9, None).is_err());

    let backup = Scratch::new("backup");
    let mut backup_file = backup.open(true)?;
    // The first 1 MiB gets accepted before the stream ends early. The old
    // bytes and length must survive that interruption.
    let mut short = io::repeat(0x55).take(1024 * 1024 + 8);
    assert!(format!("{:#}", fs.put(entry, &mut short, 2 * 1024 * 1024,
        Some(&mut backup_file)).unwrap_err()).contains("IMAGE_INPUT_INCOMPLETE"));
    drop(fs);
    let mut fs = reopen()?;
    assert_eq!(read_file(&mut fs, entry)?, first);
    backup_file.set_len(0)?;
    backup_file.rewind()?;

    let mut small = &b"new version"[..];
    fs.put(entry, &mut small, 11, Some(&mut backup_file))?;
    assert_eq!(read_file(&mut fs, entry)?, b"new version");
    fs.remove(entry)?;
    fs.remove("/Фото")?;
    assert!(reopen()?.list("/")?.is_empty());
    Ok(())
}

#[test]
fn fat32_mbr_file_manager_can_recover_short_overwrite() -> Result<()> {
    let img = Scratch::new("fat32.img");
    let total = 1024 * 1024 * 1024;
    let lba: u32 = 2048;
    let data_start = u64::from(lba) * 512;
    let mut file = FileBackend::create(&img.0, total)?;
    let mut mbr = [0; 512];
    mbr[450] = 0x0c;
    mbr[454..458].copy_from_slice(&lba.to_le_bytes());
    mbr[458..462].copy_from_slice(&((total - data_start) as u32 / 512).to_le_bytes());
    mbr[510..512].copy_from_slice(&[0x55, 0xaa]);
    file.write_at(0, &mbr)?;
    let opts = FatFormatOpts {
        total_sectors: ((total - data_start) / 512).try_into()?,
        ..FatFormatOpts::default()
    };
    Fat32::format(&mut SlicedBackend::new(&mut file, data_start, total - data_start)?, &opts)?;
    file.sync()?;
    drop(file);
    exercise_files(&img.0, "FAT32")?;
    let mut fs = ImageVolume::open(img.open(false)?)?;
    let too_large = fs.put("/huge.iso", &mut io::empty(), 1 << 32, None).unwrap_err();
    assert!(too_large.to_string().contains("IMAGE_FAT_LIMIT"));
    Ok(())
}

#[test]
fn ventoy_geometry_and_exfat_file_manager() -> Result<()> {
    let img = Scratch::new("ventoy.img");
    let size: u64 = 1 << 30;
    let payload = std::env::var_os("POCKETUSB_TEST_VENTOY_PAYLOAD").map(File::open).transpose()?;
    let actual_release = payload.is_some();
    let mut source: Box<dyn Read> = match payload {
        Some(file) => Box::new(file),
        None => Box::new(io::repeat(0).take(2048 * 512 + 32 * 1024 * 1024)),
    };
    create_ventoy(img.open(true)?, size, [0x42; 16], &mut source)?;
    let mut file = img.open(false)?;
    let mut mbr = [0; 512];
    file.read_exact(&mut mbr)?;
    assert_eq!(mbr[384..400], [0x42; 16]);
    assert_eq!(mbr[446], 0x80);
    assert_eq!(mbr[450], 0x07);
    assert_eq!(mbr[466], 0xef);
    assert_eq!(mbr[510..512], [0x55, 0xaa]);
    let efi_lba = u32::from_le_bytes(mbr[470..474].try_into()?);
    assert_eq!(u64::from(efi_lba) * 512, size - 32 * 1024 * 1024);
    for lba in [2048, 2060] {
        file.seek(SeekFrom::Start(lba * 512 + 64))?;
        let mut offset = [0; 8];
        file.read_exact(&mut offset)?;
        assert_eq!(u64::from_le_bytes(offset), 2048);
    }
    if actual_release {
        let mut whole = FileBackend::open_read_only(&img.0)?;
        let mut efi = SlicedBackend::new(&mut whole, u64::from(efi_lba) * 512, 32 * 1024 * 1024)?;
        let boot_fs = Fat32::open(&mut efi)?;
        let entries = boot_fs.list_path(&mut efi, "/EFI/BOOT")?;
        assert!(entries.iter().any(|e| e.name.eq_ignore_ascii_case("bootx64.efi")));
        eprintln!("Verified EFI loader in the actual official Ventoy payload");
    }
    drop(file);
    exercise_files(&img.0, "exFAT")?;
    if let Some(iso) = std::env::var_os("POCKETUSB_TEST_ISO") {
        let mut payload = File::open(iso)?;
        let length = payload.metadata()?.len();
        let mut image = ImageVolume::open(img.open(false)?)?;
        image.put("/PocketUSB-Smoke.iso", &mut payload, length, None)?;
        assert_eq!(image.list("/")?[0].bytes, length);
    }
    if let Some(destination) = std::env::var_os("POCKETUSB_TEST_SAVE_VENTOY") {
        let destination = PathBuf::from(destination);
        ensure_new_copy(&img.0, &destination)?;
    }
    Ok(())
}

fn ensure_new_copy(source: &Path, target: &Path) -> Result<()> {
    let mut file = File::create_new(target)?;
    io::copy(&mut File::open(source)?, &mut file)?;
    Ok(())
}
