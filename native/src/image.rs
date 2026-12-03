//! FAT/exFAT access to an ordinary image file. This module never opens devices.
use std::{
    fs::File,
    io::{self, Read, Seek, SeekFrom, Write},
};

use anyhow::{Context, Result, anyhow, bail, ensure};
use fstool::{
    block::{BlockDevice, SlicedBackend},
    device::SectorDriver,
    fs::{
        exfat::{
            Exfat,
            format::{FormatOpts, boot_checksum},
        },
        volume::{self, AnyVolume, FsType, Volume, VolumeDirIter, VolumeError, VolumeFile},
    },
};

const SECTOR: u64 = 512;
const DATA_LBA: u64 = 2048;
const EFI_SECTORS: u64 = 65536;
pub(crate) const FAT_MAX_FILE: u64 = u32::MAX as u64;

struct FileSectors {
    file: File,
    start: u64,
    size: u64,
}

impl FileSectors {
    fn seek_sectors(&mut self, lba: u64, len: usize) -> io::Result<()> {
        let offset = lba.checked_mul(SECTOR).filter(|start| {
            start.checked_add(len as u64).is_some_and(|end| end <= self.size)
        }).ok_or_else(|| io::Error::other("image I/O outside partition"))?;
        self.file.seek(SeekFrom::Start(self.start + offset))?;
        Ok(())
    }
}

impl SectorDriver for FileSectors {
    type Error = io::Error;

    fn sector_size(&self) -> u32 { SECTOR as u32 }
    fn sector_count(&self) -> u64 { self.size / SECTOR }

    fn read_sectors(&mut self, lba: u64, bytes: &mut [u8]) -> io::Result<()> {
        self.seek_sectors(lba, bytes.len())?;
        self.file.read_exact(bytes)
    }

    fn write_sectors(&mut self, lba: u64, bytes: &[u8]) -> io::Result<()> {
        self.seek_sectors(lba, bytes.len())?;
        self.file.write_all(bytes)
    }

    fn flush(&mut self) -> io::Result<()> { self.file.sync_data() }
}

pub struct ImageVolume(AnyVolume<FileSectors, 4096, 512>);

pub struct DirectoryEntry {
    pub name: String,
    pub directory: bool,
    pub bytes: u64,
}

impl ImageVolume {
    pub fn open(file: File) -> Result<Self> {
        let meta = file.metadata()?;
        ensure!(meta.is_file() && meta.len() >= SECTOR, "IMAGE_NOT_FILE");
        let mut sectors = FileSectors { file, start: 0, size: meta.len() };
        let found = volume::probe::<_, 4096>(&mut sectors)?.context("IMAGE_UNSUPPORTED")?;
        let image_lba = found.start_lba;
        ensure!(image_lba.checked_add(found.sectors).is_some_and(|end| end <= sectors.sector_count()),
            "IMAGE_BAD_PARTITION");
        sectors.start = image_lba * SECTOR;
        sectors.size = found.sectors * SECTOR;

        let mut header = [0; 512];
        sectors.read_sectors(0, &mut header)?;
        // Never select Ventoy's FAT16 boot partition if the data partition is missing or unsupported.
        ensure!(found.fs == FsType::Exfat ||
            (header[17..19] == [0, 0] && header[22..24] == [0, 0]), "IMAGE_UNSUPPORTED");

        Ok(Self(volume::mount_found(sectors, volume::Found { start_lba: 0, ..found })?))
    }

    pub fn space(&mut self) -> Result<(&'static str, u64, u64)> {
        let format = if self.0.fs_type() == FsType::Exfat { "exFAT" } else { "FAT32" };
        Ok((format, self.0.total_bytes(), self.0.free_bytes()?))
    }

    pub fn list(&mut self, path: &str) -> Result<Vec<DirectoryEntry>> {
        validate_path(path)?;
        let dir = self.0.open_dir(path)?;
        let mut entries = self.0.iter_dir(dir);
        let mut result = Vec::new();
        while let Some(entry) = entries.next()? {
            let Some(name) = entry.name_str() else { continue };
            if name == "." || name == ".." { continue }
            ensure!(result.len() < 16000, "IMAGE_DIRECTORY_TOO_LARGE");
            result.push(DirectoryEntry {
                name: name.to_owned(),
                directory: entry.is_dir(),
                bytes: entry.len(),
            });
        }
        Ok(result)
    }

    pub fn mkdir(&mut self, path: &str) -> Result<()> {
        validate_item(path)?;
        self.0.create_dir(path)?;
        self.0.flush()?;
        Ok(())
    }

    pub fn remove(&mut self, path: &str) -> Result<()> {
        validate_item(path)?;
        if self.0.metadata(path)?.is_dir() {
            self.0.remove_dir(path)?;
        } else {
            self.0.remove_file(path)?;
        }
        self.0.flush()?;
        Ok(())
    }

    pub fn read_to(&mut self, path: &str, output: &mut dyn Write) -> Result<()> {
        validate_item(path)?;
        let mut file = self.0.open_file(path)?;
        let mut buffer = vec![0; 1024 * 1024];
        loop {
            let n = file.read(&mut self.0, &mut buffer)?;
            if n == 0 { break }
            output.write_all(&buffer[..n])?;
        }
        output.flush()?;
        Ok(())
    }

    // The entire new image is discarded on failure. Avoid a free-space scan,
    // per-file sync, and replacement recovery for each installer file.
    pub(crate) fn put_new(&mut self, path: &str, input: &mut dyn Read, len: u64) -> Result<()> {
        validate_item(path)?;
        ensure!(len <= FAT_MAX_FILE, "IMAGE_FAT_LIMIT");
        ensure!(!self.0.exists(path)?, "IMAGE_FILE_EXISTS");
        self.transfer_file(path, input, len, false)
    }

    pub(crate) fn mkdir_new(&mut self, path: &str) -> Result<()> {
        validate_item(path)?;
        self.0.create_dir(path)?;
        Ok(())
    }

    pub(crate) fn sync(&mut self) -> Result<()> {
        Ok(self.0.flush()?)
    }

    pub fn put(
        &mut self, path: &str, input: &mut dyn Read, bytes: u64, mut backup: Option<&mut File>,
    ) -> Result<()> {
        validate_item(path)?;
        ensure!(self.0.fs_type() != FsType::Fat || bytes <= FAT_MAX_FILE, "IMAGE_FAT_LIMIT");
        let old = match self.0.metadata(path) {
            Ok(meta) => {
                ensure!(meta.is_file() && backup.is_some(), "IMAGE_FILE_EXISTS");
                Some(meta.len())
            }
            Err(err) if err.is_not_found() => None,
            Err(err) => return Err(err.into()),
        };
        // An existing file is overwritten in place, so its allocation still counts toward capacity.
        let needed = bytes.saturating_sub(old.unwrap_or(0));
        ensure!(needed <= self.0.free_bytes()?, "IMAGE_NO_SPACE");
        if old.is_some() {
            let recovery = backup.as_deref_mut().expect("checked replacement");
            self.read_to(path, recovery).context("IMAGE_BACKUP_FAILED")?;
            recovery.sync_all().context("IMAGE_BACKUP_FAILED")?;
            recovery.rewind()?;
        }

        let result = self.write_file(path, input, bytes, old.is_some());
        if let Err(error) = result {
            let recovery = match (old, backup) {
                (Some(len), Some(old_file)) => self.write_file(path, old_file, len, true),
                (None, _) => match self.0.exists(path) {
                    Ok(true) => self.remove(path),
                    Ok(false) => Ok(()),
                    Err(err) => Err(err.into()),
                },
                _ => unreachable!(),
            };
            if let Err(restore) = recovery {
                bail!("IMAGE_RESTORE_FAILED: {error:#}; {restore:#}");
            }
            return Err(error);
        }
        Ok(())
    }

    fn write_file(&mut self, path: &str, input: &mut dyn Read, len: u64, exists: bool) -> Result<()> {
        let transfer = self.transfer_file(path, input, len, exists);
        let flush = self.0.flush();
        transfer.and_then(|_| flush.map_err(Into::into))
    }

    fn transfer_file(&mut self, path: &str, input: &mut dyn Read, len: u64, exists: bool) -> Result<()> {
        let mut file = if exists { self.0.open_file(path)? } else { self.0.create_file(path)? };
        let mut buffer = vec![0; 1024 * 1024];
        let mut left = len;
        let transfer = (|| {
            while left > 0 {
                let next = left.min(buffer.len() as u64) as usize;
                input.read_exact(&mut buffer[..next]).context("IMAGE_INPUT_INCOMPLETE")?;
                file.write_all(&mut self.0, &buffer[..next])?;
                left -= next as u64;
            }
            ensure!(input.read(&mut buffer[..1])? == 0, "IMAGE_INPUT_LENGTH");
            file.set_len(&mut self.0, len)?;
            Ok(())
        })();
        // Publish the length of data written even after a short input so cleanup can identify
        // and release clusters added during this attempt.
        let flush = file.flush(&mut self.0);
        transfer.and_then(|_| flush.map_err(Into::into))
    }
}

pub(crate) fn validate_path(path: &str) -> Result<()> {
    ensure!(path.starts_with('/') && path.len() <= 4096, "IMAGE_INVALID_NAME");
    if path != "/" {
        for segment in path[1..].split('/') {
            ensure!(
                !segment.is_empty() && segment != "." && segment != ".."
                    && segment.encode_utf16().count() <= 255
                    && !segment.ends_with(['.', ' '])
                    && !segment.chars().any(|c| c.is_control() || r#"\/:*?"<>|"#.contains(c)),
                "IMAGE_INVALID_NAME"
            );
        }
    }
    Ok(())
}

fn validate_item(path: &str) -> Result<()> {
    ensure!(path != "/", "IMAGE_INVALID_NAME");
    validate_path(path)
}

pub(crate) struct FormatFile(pub File, pub u64);

impl Read for FormatFile {
    fn read(&mut self, dst: &mut [u8]) -> io::Result<usize> { self.0.read(dst) }
}
impl Write for FormatFile {
    fn write(&mut self, src: &[u8]) -> io::Result<usize> { self.0.write(src) }
    fn flush(&mut self) -> io::Result<()> { self.0.flush() }
}
impl Seek for FormatFile {
    fn seek(&mut self, pos: SeekFrom) -> io::Result<u64> { self.0.seek(pos) }
}
impl BlockDevice for FormatFile {
    fn block_size(&self) -> u32 { SECTOR as u32 }
    fn total_size(&self) -> u64 { self.1 }
    fn sync(&mut self) -> fstool::Result<()> { Ok(self.0.sync_all()?) }
}

fn partition(slot: &mut [u8], boot: bool, kind: u8, start: u64, sectors: u64) {
    slot[0] = if boot { 0x80 } else { 0 };
    slot[1..4].copy_from_slice(&[0xfe, 0xff, 0xff]);
    slot[4] = kind;
    slot[5..8].copy_from_slice(&[0xfe, 0xff, 0xff]);
    slot[8..12].copy_from_slice(&(start as u32).to_le_bytes());
    slot[12..16].copy_from_slice(&(sectors as u32).to_le_bytes());
}

pub(crate) fn partition_windows(file: &File, size: u64) -> Result<()> {
    use fstool::part::{Gpt, Partition, PartitionKind, PartitionTable, gpt};
    let meta = file.metadata()?;
    ensure!(meta.is_file() && meta.len() == 0, "WINDOWS_EXPECTED_NEW_IMAGE");
    ensure!((1 << 30..=200 << 30).contains(&size) && size.is_multiple_of(1 << 30),
        "WINDOWS_SIZE");
    file.set_len(size)?;
    let sectors = size / SECTOR - DATA_LBA - gpt::ENTRIES_LBAS - 1;
    // Microsoft's basic-data type keeps the setup volume accessible in WinPE.
    // UEFI removable-media boot uses the standard fallback path on its FAT volume.
    let mut part = Partition::new(DATA_LBA, sectors, PartitionKind::MicrosoftBasicData);
    part.name = Some("Windows Setup".to_owned());
    Gpt::build(vec![part])?.write(&mut FormatFile(file.try_clone()?, size))?;
    Ok(())
}

pub(crate) fn format_windows(file: &File) -> Result<()> {
    use fstool::fs::fat::{FatKind, FormatOpts, Volume};
    let size = file.metadata()?.len();
    let mut disk = FormatFile(file.try_clone()?, size);
    let table = fstool::part::Gpt::read(&mut disk)?;
    let [part] = table.partitions.as_slice() else { bail!("WINDOWS_BAD_GPT"); };
    let opts = FormatOpts {
        kind: Some(FatKind::Fat32),
        volume_id: u32::from_le_bytes(table.disk_guid.as_bytes()[..4].try_into()?),
        label: *b"WINSETUP   ",
        ..Default::default()
    };
    let sectors = FileSectors { file: file.try_clone()?, start: 0, size };
    Volume::<_, 4096>::format_at(sectors, part.start_lba, part.size_lba, &opts)?.flush()?;
    Ok(())
}

/// Reproduce the MBR layout from Ventoy v1.1.18's installer in a new image.
/// Payloads are the release's boot sector, post-MBR core, and VTOYEFI partition.
pub fn create_ventoy(file: File, size: u64, id: [u8; 16], payloads: &mut dyn Read) -> Result<()> {
    let meta = file.metadata()?;
    ensure!(meta.is_file() && meta.len() == 0, "VENTOY_EXPECTED_NEW_IMAGE");
    ensure!((1 << 30..=200 << 30).contains(&size) && size.is_multiple_of(1 << 30), "VENTOY_SIZE");
    let mut boot = [0u8; 512];
    payloads.read_exact(&mut boot)?;
    let end = size / SECTOR;
    let efi = end - EFI_SECTORS;
    boot[384..400].copy_from_slice(&id);
    boot[440..444].copy_from_slice(&id[12..]);
    boot[446..510].fill(0);
    partition(&mut boot[446..462], true, 0x07, DATA_LBA, efi - DATA_LBA);
    partition(&mut boot[462..478], false, 0xef, efi, EFI_SECTORS);
    boot[510..].copy_from_slice(&[0x55, 0xaa]);

    file.set_len(size)?;
    let mut disk = FormatFile(file, size);
    disk.write_at(0, &boot)?;
    disk.seek(SeekFrom::Start(SECTOR))?;
    copy_exact(payloads, &mut disk, (DATA_LBA - 1) * SECTOR)?;
    disk.seek(SeekFrom::Start(efi * SECTOR))?;
    copy_exact(payloads, &mut disk, EFI_SECTORS * SECTOR)?;
    ensure!(payloads.read(&mut [0; 1])? == 0, "VENTOY_PAYLOAD_LENGTH");
    let mut data = SlicedBackend::new(&mut disk, DATA_LBA * SECTOR, (efi - DATA_LBA) * SECTOR)?;
    Exfat::format(&mut data, &FormatOpts {
        bytes_per_sector_shift: 9,
        sectors_per_cluster_shift: if size > 32 << 30 { 8 } else { 6 },
        volume_serial_number: u32::from_le_bytes(id[0..4].try_into()?),
        volume_label: "Ventoy".into(),
    }).context("VENTOY_EXFAT")?;
    // The formatter operates on a slice and writes PartitionOffset=0 by default. Set the
    // real LBA and fix the checksum in both copies of the boot record.
    for lba in [0, 12] {
        let offset = lba * SECTOR;
        let mut region = vec![0; 11 * SECTOR as usize];
        data.read_at(offset, &mut region)?;
        region[64..72].copy_from_slice(&DATA_LBA.to_le_bytes());
        let checksum = boot_checksum(&region, SECTOR as usize).to_le_bytes();
        let checksum_sector: Vec<_> = checksum.into_iter().cycle().take(SECTOR as usize).collect();
        data.write_at(offset, &region)?;
        data.write_at(offset + 11 * SECTOR, &checksum_sector)?;
    }
    data.sync()?;
    Ok(())
}

fn copy_exact(input: &mut dyn Read, dest: &mut dyn Write, bytes: u64) -> Result<()> {
    let n = io::copy(&mut input.take(bytes), dest)?;
    if n != bytes {
        return Err(anyhow!("VENTOY_PAYLOAD_LENGTH: expected {bytes}, got {n}"));
    }
    Ok(())
}
