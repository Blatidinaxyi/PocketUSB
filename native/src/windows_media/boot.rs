use std::{
    fs::File,
    io::{self, Read, Seek, SeekFrom},
    path::Path,
};

use anyhow::Result;
use fstool::{
    device::SectorDriver,
    fs::{fat, iso9660::BootCatalog},
};

use super::disc::Data;
use super::{Disc, Entry, Event, MIB, Progress, validate_efi};
use crate::image::FormatFile;

const EFI: &str = "/efi/boot/bootx64.efi";
const BCD: &str = "/efi/microsoft/boot/bcd";
const MAX_BOOT_FILE: u64 = 8 * MIB;
const MAX_EFI_IMAGE: u64 = 16 * MIB;

pub(super) fn complete(
    disc: &mut Disc,
    entries: &mut Vec<Entry>,
    mut iso: File,
    scratch: &Path,
    image_dir: &Path,
    progress: &mut Progress<'_>,
    check_space: &mut dyn FnMut(&Path, &Path, u64, u64) -> Result<()>,
) -> Result<()> {
    if full_file(entries, EFI) && full_file(entries, BCD) {
        return Ok(());
    }

    let mut efi = None;
    let mut bcd = None;
    if !full_file(entries, EFI) {
        for path in ["/efi/microsoft/boot/bootmgfw.efi", "/bootmgr.efi"] {
            if let Some(bytes) = read_entry(disc, entries, path, MAX_BOOT_FILE)?
                && validate_efi(&mut bytes.as_slice()).is_ok()
            {
                efi = Some(bytes);
                (progress.report)(Event::Boot("boot manager from ISO"));
                break;
            }
        }
    }
    if !full_file(entries, BCD) {
        bcd = read_entry(disc, entries, "/efi/boot/bcd", MAX_BOOT_FILE)?
            .filter(|bytes| setup_bcd(bytes, false).is_some());
        if bcd.is_some() {
            (progress.report)(Event::Boot("UEFI BCD from alternate ISO path"));
        }
    }

    let need_efi = !full_file(entries, EFI) && efi.is_none();
    let need_bcd = !full_file(entries, BCD) && bcd.is_none();
    if need_efi || need_bcd {
        let optical = optical_ranges(&mut iso)?.into_iter().map(|(offset, size)| {
            iso.seek(SeekFrom::Start(offset))?;
            let mut data = vec![0; size as usize];
            iso.read_exact(&mut data)?;
            Ok(Some(data))
        });
        let named = [
            "/efi/microsoft/boot/efisys_noprompt.bin",
            "/efi/microsoft/boot/efisys.bin",
        ]
        .into_iter()
        .map(|path| read_entry(disc, entries, path, MAX_EFI_IMAGE));
        for bytes in optical.chain(named) {
            let Some(bytes) = bytes? else { continue };
            let Ok(mut fat) = fat::Volume::<_, 512>::mount(BootSectors(bytes)) else {
                continue;
            };
            if need_efi && efi.is_none() {
                efi = read_fat(&mut fat, EFI)
                    .filter(|bytes| validate_efi(&mut bytes.as_slice()).is_ok());
                if efi.is_some() {
                    (progress.report)(Event::Boot("boot manager from El Torito EFI image"));
                }
            }
            if need_bcd && bcd.is_none() {
                bcd = read_fat(&mut fat, BCD)
                    .or_else(|| read_fat(&mut fat, "/efi/boot/bcd"))
                    .filter(|bytes| bytes.starts_with(b"regf"));
                if bcd.is_some() {
                    (progress.report)(Event::Boot("BCD from El Torito EFI image"));
                }
            }
            if (!need_efi || efi.is_some()) && (!need_bcd || bcd.is_some()) {
                break;
            }
        }
    }

    if !full_file(entries, BCD) && bcd.is_none() {
        if let Some(bytes) = read_entry(disc, entries, "/boot/bcd", MAX_BOOT_FILE)?
            && let Some(bytes) = setup_bcd(&bytes, true)
        {
            bcd = Some(bytes);
            (progress.report)(Event::Boot("setup BCD from /boot/bcd"));
        }
    }

    #[cfg(feature = "media-native")]
    {
        let need_efi = !full_file(entries, EFI) && efi.is_none();
        let need_bcd = !full_file(entries, BCD) && bcd.is_none();
        if need_efi || need_bcd {
            let (manager, store) = from_wim(
                disc,
                entries,
                scratch,
                image_dir,
                progress,
                check_space,
                need_efi,
                need_bcd,
            )?;
            if manager.is_some() {
                efi = manager;
                (progress.report)(Event::Boot("boot manager from boot.wim"));
            }
            if store.is_some() {
                bcd = store;
                (progress.report)(Event::Boot("UEFI BCD from boot.wim"));
            }
        }
    }
    #[cfg(not(feature = "media-native"))]
    let _ = (scratch, image_dir, check_space);

    if let Some(bytes) = efi {
        insert(entries, EFI, bytes);
    }
    if let Some(bytes) = bcd {
        insert(entries, BCD, bytes);
    }
    Ok(())
}

fn file<'a>(entries: &'a [Entry], path: &str) -> Option<&'a Entry> {
    entries
        .iter()
        .find(|e| e.path.eq_ignore_ascii_case(path) && e.data.as_ref().is_some_and(|d| d.bytes > 0))
}

fn full_file(entries: &[Entry], path: &str) -> bool {
    file(entries, path).is_some()
}

fn read_entry(
    disc: &mut Disc,
    entries: &[Entry],
    path: &str,
    limit: u64,
) -> Result<Option<Vec<u8>>> {
    let Some(entry) = file(entries, path) else {
        return Ok(None);
    };
    let size = entry.data.as_ref().unwrap().bytes;
    if size > limit {
        return Ok(None);
    }
    let mut bytes = vec![0; size as usize];
    disc.open(entry)?.read_exact(&mut bytes)?;
    Ok(Some(bytes))
}

fn insert(entries: &mut Vec<Entry>, path: &str, bytes: Vec<u8>) {
    if let Some(entry) = entries
        .iter_mut()
        .find(|e| e.path.eq_ignore_ascii_case(path) && e.data.is_some())
    {
        entry.data = Some(Data::inline(bytes));
        return;
    }
    for (end, _) in path.match_indices('/').skip(1) {
        let name = &path[..end];
        if !entries.iter().any(|e| e.path.eq_ignore_ascii_case(name)) {
            entries.push(Entry {
                path: name.to_owned(),
                data: None,
            });
        }
    }
    entries.push(Entry {
        path: path.to_owned(),
        data: Some(Data::inline(bytes)),
    });
}

/// The legacy setup hive already has the RAM-disk device and SDI options.
/// Update only the same-length OS loader path in the copy written to the IMG.
fn setup_bcd(input: &[u8], allow_legacy: bool) -> Option<Vec<u8>> {
    if !input.starts_with(b"regf") {
        return None;
    }
    let wide = |text: &str| {
        text.encode_utf16()
            .flat_map(u16::to_le_bytes)
            .collect::<Vec<_>>()
    };
    if !has_wide(input, &wide(r"\sources\boot.wim")) {
        return None;
    }
    let mut result = input.to_vec();
    let mut patched = false;
    for base in [
        r"\windows\system32\boot\winload.",
        r"\windows\system32\winload.",
    ] {
        let legacy = wide(&format!("{base}exe\0"));
        let uefi = wide(&format!("{base}efi\0"));
        if allow_legacy {
            let offsets: Vec<_> = (0..=input.len().saturating_sub(legacy.len()))
                .step_by(2)
                .filter(|&i| {
                    input
                        .get(i..i + legacy.len())
                        .is_some_and(|b| b.eq_ignore_ascii_case(&legacy))
                })
                .collect();
            for i in offsets {
                let start = i + legacy.len() - 8;
                result[start..start + 6].copy_from_slice(&wide("efi"));
                patched = true;
            }
        }
        if has_wide(input, &uefi) {
            patched = true;
        }
    }
    patched.then_some(result)
}

fn has_wide(bytes: &[u8], text: &[u8]) -> bool {
    bytes
        .windows(text.len())
        .step_by(2)
        .any(|window| window.eq_ignore_ascii_case(text))
}

fn optical_ranges(iso: &mut File) -> Result<Vec<(u64, u64)>> {
    let length = iso.metadata()?.len();
    let mut block = [0; 2048];
    let mut images = Vec::new();
    for lba in 16..(length / 2048).min(272) {
        iso.seek(SeekFrom::Start(lba * 2048))?;
        iso.read_exact(&mut block)?;
        if block[0] != 0
            || &block[1..7] != b"CD001\x01"
            || !block[7..39].starts_with(b"EL TORITO SPECIFICATION")
        {
            continue;
        }
        let catalog_lba = u32::from_le_bytes(block[71..75].try_into().unwrap());
        let Ok(catalog) = BootCatalog::load(&mut FormatFile(iso.try_clone()?, length), catalog_lba)
        else {
            continue;
        };
        for entry in std::iter::once(catalog.default_entry)
            .chain(catalog.additional)
            .filter(|e| e.platform == 0xef && e.bootable && e.media_type == 0)
            .take(4)
        {
            let offset = u64::from(entry.load_rba) * 2048;
            if offset < 16 * 2048 || offset + 512 > length {
                continue;
            }
            let mut bpb = [0u8; 512];
            iso.seek(SeekFrom::Start(offset))?;
            iso.read_exact(&mut bpb)?;
            let sectors = u64::from(u16::from_le_bytes([bpb[19], bpb[20]]));
            let sectors = if sectors == 0 {
                u64::from(u32::from_le_bytes(bpb[32..36].try_into().unwrap()))
            } else {
                sectors
            };
            let bytes = sectors * u64::from(u16::from_le_bytes([bpb[11], bpb[12]]));
            if bpb[510..] != [0x55, 0xaa]
                || !(512..=MAX_EFI_IMAGE).contains(&bytes)
                || offset + bytes > length
                || !bytes.is_multiple_of(512)
            {
                continue;
            }
            images.push((offset, bytes));
        }
        break;
    }
    Ok(images)
}

struct BootSectors(Vec<u8>);

impl SectorDriver for BootSectors {
    type Error = io::Error;
    fn sector_size(&self) -> u32 {
        512
    }
    fn sector_count(&self) -> u64 {
        self.0.len() as u64 / 512
    }
    fn read_sectors(&mut self, lba: u64, output: &mut [u8]) -> io::Result<()> {
        let start = lba.checked_mul(512).and_then(|n| usize::try_from(n).ok());
        let data = start
            .and_then(|start| {
                start
                    .checked_add(output.len())
                    .and_then(|end| self.0.get(start..end))
            })
            .ok_or_else(|| io::Error::other("EFI image read outside FAT"))?;
        output.copy_from_slice(data);
        Ok(())
    }
    fn write_sectors(&mut self, _: u64, _: &[u8]) -> io::Result<()> {
        Err(io::Error::other("EFI image is read-only"))
    }
}

fn read_fat(volume: &mut fat::Volume<BootSectors, 512>, path: &str) -> Option<Vec<u8>> {
    let mut file = volume.open_file(path).ok()?;
    if u64::from(file.len()) > MAX_BOOT_FILE {
        return None;
    }
    let mut data = vec![0; file.len() as usize];
    file.read_exact(volume, &mut data).ok()?;
    Some(data)
}

#[cfg(feature = "media-native")]
fn from_wim(
    disc: &mut Disc,
    entries: &[Entry],
    scratch: &Path,
    image_dir: &Path,
    progress: &mut Progress<'_>,
    check_space: &mut dyn FnMut(&Path, &Path, u64, u64) -> Result<()>,
    efi: bool,
    bcd: bool,
) -> Result<(Option<Vec<u8>>, Option<Vec<u8>>)> {
    use super::{FAT_MAX_FILE, STORAGE_RESERVE};
    use anyhow::{Context, ensure};
    use std::{
        ffi::{CString, c_char, c_int},
        fs,
        io::Write,
        os::unix::ffi::OsStrExt,
    };
    unsafe extern "C" {
        fn pocket_extract_boot(
            source: *const c_char,
            destination: *const c_char,
            flags: c_int,
        ) -> c_int;
    }
    let entry = file(entries, "/sources/boot.wim").context("WINDOWS_MISSING: /sources/boot.wim")?;
    let bytes = entry.data.as_ref().unwrap().bytes;
    ensure!(
        bytes <= FAT_MAX_FILE,
        "WINDOWS_FILE_TOO_LARGE: /sources/boot.wim"
    );
    check_space(
        image_dir,
        scratch,
        STORAGE_RESERVE,
        bytes + 2 * MAX_BOOT_FILE,
    )?;
    let staging = scratch.join("recovery");
    fs::create_dir(&staging)?;
    let path = staging.join("boot.wim");
    progress.stage("boot_recovery", bytes);
    {
        let mut input = disc.open(entry)?;
        let mut output = File::create_new(&path)?;
        let mut buffer = vec![0; MIB as usize];
        for offset in (0..bytes).step_by(buffer.len()) {
            let count = (bytes - offset).min(buffer.len() as u64) as usize;
            input
                .read_exact(&mut buffer[..count])
                .context("WINDOWS_WIM_TRUNCATED")?;
            output.write_all(&buffer[..count])?;
            progress.advance(count);
        }
    }
    progress.stage("boot_recovery", 0);
    let source = CString::new(path.as_os_str().as_bytes())?;
    let destination = CString::new(staging.as_os_str().as_bytes())?;
    let flags = i32::from(efi) | (i32::from(bcd) << 1);
    let result = unsafe { pocket_extract_boot(source.as_ptr(), destination.as_ptr(), flags) };
    let read = |name| -> Option<Vec<u8>> {
        let path = fs::read_dir(&staging)
            .ok()?
            .filter_map(Result::ok)
            .find(|entry| {
                entry
                    .file_name()
                    .to_string_lossy()
                    .eq_ignore_ascii_case(name)
            })?
            .path();
        let meta = fs::symlink_metadata(&path).ok()?;
        if !meta.is_file() || meta.len() > MAX_BOOT_FILE {
            return None;
        }
        fs::read(path).ok()
    };
    let manager = (result & 1 != 0)
        .then(|| read("bootmgfw.efi"))
        .flatten()
        .filter(|bytes| validate_efi(&mut bytes.as_slice()).is_ok());
    let store = (result & 2 != 0)
        .then(|| read("bcd"))
        .flatten()
        .and_then(|bytes| setup_bcd(&bytes, false));
    fs::remove_dir_all(staging)?;
    Ok((manager, store))
}
