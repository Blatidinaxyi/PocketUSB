use super::{Event, MAX_DISK, MIB, Progress, STORAGE_RESERVE};
use anyhow::{Context, Result, ensure};
use sha2::{Digest, Sha256};
use std::{
    fs::File,
    io::{Read, Seek, Write},
};

/// Copy a disk image with its original boot sectors and partition table.
pub fn write(
    mut source: File,
    mut image: File,
    report: &mut dyn FnMut(Event),
    check_space: &mut dyn FnMut(u64) -> Result<()>,
) -> Result<()> {
    let mut progress = Progress::new(report);
    progress.stage("raw_analysis", 0);
    let bytes = disk_size(&mut source)?;
    let output = image.metadata()?;
    ensure!(
        output.is_file() && output.len() == 0,
        "WINDOWS_EXPECTED_NEW_IMAGE"
    );
    source.rewind()?;
    progress.stage("space", 0);
    (progress.report)(Event::Space {
        image: bytes,
        temporary: 0,
    });
    check_space(bytes + STORAGE_RESERVE)?;

    let mut buffer = vec![0; MIB as usize];
    progress.stage("raw_write", bytes);
    let mut expected = Sha256::new();
    for offset in (0..bytes).step_by(buffer.len()) {
        let count = (bytes - offset).min(buffer.len() as u64) as usize;
        source
            .read_exact(&mut buffer[..count])
            .context("RAW_SOURCE_CHANGED")?;
        image.write_all(&buffer[..count])?;
        expected.update(&buffer[..count]);
        progress.advance(count);
    }
    ensure!(source.read(&mut buffer[..1])? == 0, "RAW_SOURCE_CHANGED");
    image.sync_all()?;
    image.rewind()?;
    progress.stage("verify", bytes);
    let mut actual = Sha256::new();
    for offset in (0..bytes).step_by(buffer.len()) {
        let count = (bytes - offset).min(buffer.len() as u64) as usize;
        image
            .read_exact(&mut buffer[..count])
            .context("RAW_VERIFY")?;
        actual.update(&buffer[..count]);
        progress.advance(count);
    }
    ensure!(actual.finalize() == expected.finalize(), "RAW_VERIFY");
    progress.stage("save", 0);
    Ok(())
}

pub(super) fn disk_size(source: &mut File) -> Result<u64> {
    let meta = source.metadata()?;
    let bytes = meta.len();
    ensure!(
        meta.is_file() && (512..=MAX_DISK).contains(&bytes) && bytes.is_multiple_of(512),
        "RAW_BAD_IMAGE"
    );
    source.rewind()?;
    let mut mbr = [0; 512];
    source.read_exact(&mut mbr).context("RAW_BAD_IMAGE")?;
    let is_disk = mbr[510..] == [0x55, 0xaa]
        && mbr[446..510].chunks_exact(16).any(|p| {
            let start = u32::from_le_bytes(p[8..12].try_into().unwrap()) as u64;
            let count = u32::from_le_bytes(p[12..16].try_into().unwrap()) as u64;
            (p[0] == 0x80 || (p[0] == 0 && p[4] != 0)) && count != 0 && start + count <= bytes / 512
        });
    ensure!(is_disk, "RAW_NO_DISK_LAYOUT");
    Ok(bytes)
}
