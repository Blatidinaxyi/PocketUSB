//! Build a Windows installer on a new file-backed GPT/FAT32 disk.
mod boot;
mod disc;
mod raw;
pub use raw::write as write_raw;
#[cfg(test)]
mod tests;

use std::{
    collections::HashMap,
    fs::{self, File},
    io::{self, Read, Write},
    path::{Path, PathBuf},
    time::{Duration, Instant},
};

use anyhow::{Context, Result, bail, ensure};
use sha2::{Digest, Sha256};

use crate::image::{FAT_MAX_FILE, ImageVolume, format_windows, partition_windows};
use disc::{Disc, Entry};

const MIB: u64 = 1 << 20;
const GIB: u64 = 1 << 30;
const MAX_DISK: u64 = 200 * GIB;
#[cfg(feature = "media-native")]
const SPLIT_SIZE: u64 = 3800 * MIB;
const STORAGE_RESERVE: u64 = 128 * MIB;

pub enum Event {
    Stage(&'static str),
    Source(&'static str),
    Boot(&'static str),
    Progress(u64, u64),
    Space { image: u64, temporary: u64 },
}

pub fn inspect(mut source: File) -> Result<&'static str> {
    if raw::disk_size(&mut source).is_ok() {
        return Ok("RAW");
    }
    let (mut disc, entries) = Disc::scan(source)?;
    let find = |path: &str| entries.iter()
        .find(|entry| entry.data.is_some() && entry.path.eq_ignore_ascii_case(path));
    if ["/i386/txtsetup.sif", "/amd64/txtsetup.sif"].into_iter().any(|path| find(path).is_some()) {
        return Ok("OPTICAL");
    }
    if disc::has_windows_payload(&entries) {
        for path in ["/efi/boot/bootx64.efi", "/efi/microsoft/boot/bootmgfw.efi", "/bootmgr.efi"] {
            if let Some(entry) = find(path)
                && validate_efi(&mut *disc.open(entry)?).is_ok()
            {
                return Ok("WINDOWS");
            }
        }
        // Some installers expose their x64 boot files only through the EFI
        // image or WinPE. Ventoy also handles BIOS and 32-bit Windows media.
    }
    Ok("VENTOY")
}

/// Iso is read-only. The caller owns a private work directory and a fresh,
/// unpublished image and cleans both if the process is stopped.
pub fn build(
    iso: File,
    image: File,
    image_dir: &Path,
    scratch: &Path,
    requested_gib: u64,
    report: &mut dyn FnMut(Event),
    check_space: &mut dyn FnMut(&Path, &Path, u64, u64) -> Result<()>,
) -> Result<()> {
    ensure!(
        iso.metadata()?.is_file() && iso.metadata()?.len() > 0,
        "WINDOWS_BAD_ISO"
    );
    let mut progress = Progress::new(report);
    progress.stage("analysis", 0);
    let (mut disc, mut entries) = Disc::scan(iso.try_clone()?)?;
    (progress.report)(Event::Source(disc.format()));
    ensure!(disc::has_windows_payload(&entries), "WINDOWS_NOT_INSTALLER");
    boot::complete(
        &mut disc,
        &mut entries,
        iso,
        scratch,
        image_dir,
        &mut progress,
        check_space,
    )?;
    let plan = Plan::new(&entries)?;
    plan.check_headers(&mut disc, &entries)?;

    progress.stage("space", 0);
    let size = choose_size(plan.bytes, entries.len(), requested_gib)?;
    let temporary = if plan.split_bytes == 0 {
        0
    } else {
        plan.split_bytes * 2 + STORAGE_RESERVE
    };
    (progress.report)(Event::Space {
        image: size,
        temporary,
    });
    check_space(image_dir, scratch, size + STORAGE_RESERVE, temporary)?;

    progress.stage("partition", 0);
    partition_windows(&image, size)?;
    progress.stage("format", 0);
    format_windows(&image)?;
    let mut volume = ImageVolume::open(image.try_clone()?)?;
    let (_, _, free) = volume.space()?;
    ensure!(free >= plan.bytes, "WINDOWS_SIZE_TOO_SMALL");

    let mut expected = Vec::new();
    progress.stage("extract", plan.bytes - plan.split_bytes);
    for (index, entry) in entries.iter().enumerate() {
        if Some(index) == plan.split {
            continue;
        }
        if let Some(data) = &entry.data {
            let mut reader = disc.open(entry)?;
            expected.push(write_checked(
                &mut volume,
                entry.path.clone(),
                &mut *reader,
                data.bytes,
                &mut progress,
            )?);
        } else {
            volume
                .mkdir_new(&entry.path)
                .with_context(|| format!("Create {}", entry.path))?;
        }
    }

    if let Some(index) = plan.split {
        let entry = &entries[index];
        let input_path = scratch.join("install.wim");
        progress.stage("wim_stage", plan.split_bytes);
        let mut input = disc.open(entry)?;
        let mut staging = File::create_new(&input_path)?;
        let mut buf = vec![0; MIB as usize];
        let mut copied = 0u64;
        loop {
            let n = input.read(&mut buf)?;
            if n == 0 {
                break;
            }
            copied += n as u64;
            ensure!(copied <= plan.split_bytes, "WINDOWS_WIM_TRUNCATED");
            staging.write_all(&buf[..n])?;
            progress.advance(n);
        }
        ensure!(copied == plan.split_bytes, "WINDOWS_WIM_TRUNCATED");
        drop(staging);

        progress.stage("split", plan.split_bytes);
        split_wim(&input_path, &scratch.join("install.swm"), &mut progress)?;
        fs::remove_file(input_path)?;
        let parts = split_files(scratch)?;
        let total = parts.iter().map(|(_, _, bytes)| *bytes).sum();
        progress.stage("install_parts", total);
        for (path, file, bytes) in parts {
            expected.push(write_checked(
                &mut volume,
                path,
                &mut File::open(&file)?,
                bytes,
                &mut progress,
            )?);
            fs::remove_file(file)?;
        }
    }

    volume.sync()?;
    drop(volume);
    progress.stage("verify", expected.iter().map(|file| file.bytes).sum());
    let mut written = ImageVolume::open(image.try_clone()?)?;
    for file in expected {
        let mut digest = Sha256::new();
        let mut size = 0u64;
        written
            .read_to(
                &file.path,
                &mut HashOutput {
                    digest: &mut digest,
                    size: &mut size,
                    progress: &mut progress,
                },
            )
            .with_context(|| format!("WINDOWS_VERIFY: {}", file.path))?;
        ensure!(
            size == file.bytes && digest.finalize()[..] == file.sha256,
            "WINDOWS_VERIFY: {}",
            file.path
        );
    }
    progress.stage("save", 0);
    image.sync_all()?;
    Ok(())
}

fn choose_size(bytes: u64, entries: usize, requested_gib: u64) -> Result<u64> {
    let metadata = entries as u64 * 32 * 1024 + STORAGE_RESERVE;
    let required = bytes
        .checked_add(bytes / 50 + metadata)
        .context("WINDOWS_SIZE")?;
    let auto_gib = required.div_ceil(GIB).max(1);
    let gib = if requested_gib == 0 {
        auto_gib
    } else {
        requested_gib
    };
    ensure!(gib <= MAX_DISK / GIB, "WINDOWS_SIZE");
    ensure!(gib >= auto_gib, "WINDOWS_SIZE_TOO_SMALL: {auto_gib}");
    Ok(gib * GIB)
}

struct Plan {
    bytes: u64,
    split_bytes: u64,
    split: Option<usize>,
    efi: usize,
    bcd: usize,
    boot_wim: usize,
    setup: Vec<(usize, u16)>,
}

impl Plan {
    fn new(entries: &[Entry]) -> Result<Self> {
        let mut paths = HashMap::new();
        let mut bytes = 0u64;
        let mut split = None;
        let mut split_bytes = 0u64;
        let mut parts = Vec::new();
        for (i, entry) in entries.iter().enumerate() {
            let key = entry.path.to_uppercase();
            ensure!(
                paths
                    .insert(key.clone(), (i, entry.data.is_some()))
                    .is_none(),
                "WINDOWS_DUPLICATE_PATH: {}",
                entry.path
            );
            let Some(data) = &entry.data else { continue };
            if let Some(number) = swm_number(&key) {
                parts.push((i, number));
            }
            if data.bytes > FAT_MAX_FILE {
                match key.as_str() {
                    "/SOURCES/INSTALL.WIM" => {
                        split = Some(i);
                        split_bytes = data.bytes;
                    }
                    "/SOURCES/INSTALL.ESD" => bail!("WINDOWS_ESD_TOO_LARGE"),
                    _ => bail!("WINDOWS_FILE_TOO_LARGE: {}", entry.path),
                }
            }
            bytes = bytes.checked_add(data.bytes).context("WINDOWS_SIZE")?;
            ensure!(bytes <= MAX_DISK, "WINDOWS_SIZE");
        }
        let required = |key| -> Result<usize> {
            let &(i, is_file) = paths
                .get(key)
                .with_context(|| format!("WINDOWS_MISSING: {key}"))?;
            ensure!(
                is_file && entries[i].data.as_ref().is_some_and(|d| d.bytes > 0),
                "WINDOWS_MISSING: {key}"
            );
            Ok(i)
        };
        let efi = required("/EFI/BOOT/BOOTX64.EFI")?;
        let bcd = required("/EFI/MICROSOFT/BOOT/BCD")?;
        let boot_wim = required("/SOURCES/BOOT.WIM")?;
        required("/BOOT/BOOT.SDI")?;

        let regular: Vec<_> = ["/SOURCES/INSTALL.WIM", "/SOURCES/INSTALL.ESD"]
            .into_iter()
            .filter_map(|key| paths.get(key))
            .filter(|(_, file)| *file)
            .map(|&(i, _)| (i, 1))
            .collect();
        ensure!(
            regular.len() <= 1 && (regular.is_empty() || parts.is_empty()),
            "WINDOWS_AMBIGUOUS_INSTALL"
        );
        parts.sort_by_key(|&(_, number)| number);
        let setup = if regular.is_empty() {
            ensure!(
                !parts.is_empty(),
                "WINDOWS_MISSING: /SOURCES/INSTALL.WIM|ESD|SWM"
            );
            ensure!(
                parts
                    .iter()
                    .enumerate()
                    .all(|(i, &(_, number))| i + 1 == usize::from(number)),
                "WINDOWS_SWM_SET"
            );
            parts
        } else {
            regular
        };
        Ok(Self {
            bytes,
            split_bytes,
            split,
            efi,
            bcd,
            boot_wim,
            setup,
        })
    }

    fn check_headers(&self, disc: &mut Disc, entries: &[Entry]) -> Result<()> {
        validate_efi(&mut *disc.open(&entries[self.efi])?)?;
        let mut bcd = [0; 4];
        disc.open(&entries[self.bcd])?
            .read_exact(&mut bcd)
            .context("WINDOWS_BAD_BCD")?;
        ensure!(&bcd == b"regf", "WINDOWS_BAD_BCD");
        let boot_header = wim_header(&mut *disc.open(&entries[self.boot_wim])?)?;
        ensure!(
            boot_header.part == 1 && boot_header.total == 1,
            "WINDOWS_WIM_HEADER"
        );

        let mut guid = None;
        for &(i, number) in &self.setup {
            let header = wim_header(&mut *disc.open(&entries[i])?)?;
            ensure!(
                header.part == number
                    && usize::from(header.total) == self.setup.len()
                    && *guid.get_or_insert(header.guid) == header.guid,
                "WINDOWS_SWM_SET"
            );
        }
        Ok(())
    }
}

fn validate_efi(reader: &mut dyn Read) -> Result<()> {
    let mut dos = [0u8; 64];
    reader.read_exact(&mut dos).context("WINDOWS_BAD_EFI")?;
    ensure!(&dos[..2] == b"MZ", "WINDOWS_BAD_EFI");
    let offset = u64::from(u32::from_le_bytes(dos[60..64].try_into()?));
    ensure!((64..=MIB).contains(&offset), "WINDOWS_BAD_EFI");
    let skip = offset - 64;
    ensure!(
        io::copy(&mut reader.take(skip), &mut io::sink())? == skip,
        "WINDOWS_BAD_EFI"
    );
    let mut pe = [0u8; 94];
    reader.read_exact(&mut pe).context("WINDOWS_BAD_EFI")?;
    ensure!(
        &pe[..4] == b"PE\0\0" && u16::from_le_bytes(pe[20..22].try_into()?) >= 70,
        "WINDOWS_BAD_EFI"
    );
    ensure!(
        pe[4..6] == [0x64, 0x86] && pe[24..26] == [0x0b, 0x02],
        "WINDOWS_NOT_X64"
    );
    ensure!(pe[92..94] == [10, 0], "WINDOWS_BAD_EFI");
    Ok(())
}

struct WimHeader {
    guid: [u8; 16],
    part: u16,
    total: u16,
}

fn wim_header(reader: &mut dyn Read) -> Result<WimHeader> {
    let mut header = [0u8; 208];
    reader
        .read_exact(&mut header)
        .context("WINDOWS_WIM_HEADER")?;
    ensure!(
        &header[..8] == b"MSWIM\0\0\0" && u32::from_le_bytes(header[8..12].try_into()?) >= 208,
        "WINDOWS_WIM_HEADER"
    );
    Ok(WimHeader {
        guid: header[24..40].try_into()?,
        part: u16::from_le_bytes(header[40..42].try_into()?),
        total: u16::from_le_bytes(header[42..44].try_into()?),
    })
}

fn swm_number(upper: &str) -> Option<u16> {
    let suffix = upper
        .strip_prefix("/SOURCES/INSTALL")?
        .strip_suffix(".SWM")?;
    if suffix.is_empty() {
        return Some(1);
    }
    let part: u16 = suffix.parse().ok()?;
    (part > 1 && suffix == part.to_string()).then_some(part)
}

fn split_files(scratch: &Path) -> Result<Vec<(String, PathBuf, u64)>> {
    let mut files = Vec::new();
    for entry in fs::read_dir(scratch)? {
        let entry = entry?;
        let name = entry.file_name().to_string_lossy().to_ascii_lowercase();
        let path = format!("/sources/{name}");
        let Some(number) = swm_number(&path.to_ascii_uppercase()) else {
            continue;
        };
        let bytes = entry.metadata()?.len();
        ensure!(
            bytes <= FAT_MAX_FILE,
            "WINDOWS_WIM_RESOURCE_TOO_LARGE: {name}"
        );
        let header = wim_header(&mut File::open(entry.path())?)?;
        files.push((number, path, entry.path(), bytes, header));
    }
    files.sort_by_key(|entry| entry.0);
    let &(.., ref first) = files.first().context("WINDOWS_SWM_SET")?;
    for (i, (number, _, _, _, header)) in files.iter().enumerate() {
        ensure!(
            usize::from(*number) == i + 1
                && header.part == *number
                && usize::from(header.total) == files.len()
                && header.guid == first.guid,
            "WINDOWS_SWM_SET"
        );
    }
    Ok(files
        .into_iter()
        .map(|(_, path, file, bytes, _)| (path, file, bytes))
        .collect())
}

#[cfg(feature = "media-native")]
fn split_wim(input: &Path, output: &Path, progress: &mut Progress<'_>) -> Result<()> {
    use std::{
        ffi::{CStr, CString, c_char, c_int, c_void},
        os::unix::ffi::OsStrExt,
    };
    unsafe extern "C" {
        fn pocket_split_wim(
            input: *const c_char,
            output: *const c_char,
            limit: u64,
            update: extern "C" fn(u64, u64, *mut c_void),
            context: *mut c_void,
        ) -> c_int;
        fn wimlib_get_error_string(code: c_int) -> *const c_char;
    }
    extern "C" fn update(done: u64, total: u64, context: *mut c_void) {
        // wimlib dispatches split progress synchronously during pocket_split_wim.
        let progress = unsafe { &mut *context.cast::<Progress<'_>>() };
        progress.total = total;
        progress.done = done;
        progress.emit();
    }
    let input = CString::new(input.as_os_str().as_bytes())?;
    let output = CString::new(output.as_os_str().as_bytes())?;
    let status = unsafe {
        pocket_split_wim(
            input.as_ptr(),
            output.as_ptr(),
            SPLIT_SIZE,
            update,
            std::ptr::from_mut(progress).cast(),
        )
    };
    if status != 0 {
        let reason = unsafe { CStr::from_ptr(wimlib_get_error_string(status)) }.to_string_lossy();
        bail!("WINDOWS_WIM_SPLIT: {reason}");
    }
    Ok(())
}

#[cfg(not(feature = "media-native"))]
fn split_wim(_: &Path, _: &Path, _: &mut Progress<'_>) -> Result<()> {
    bail!("WINDOWS_WIM_SPLIT_UNAVAILABLE")
}

struct FileHash {
    path: String,
    bytes: u64,
    sha256: [u8; 32],
}

fn write_checked(
    volume: &mut ImageVolume,
    path: String,
    input: &mut dyn Read,
    bytes: u64,
    progress: &mut Progress<'_>,
) -> Result<FileHash> {
    let mut input = Tracking {
        inner: input,
        progress,
        hash: Sha256::new(),
    };
    volume
        .put_new(&path, &mut input, bytes)
        .with_context(|| format!("Write {path}"))?;
    Ok(FileHash {
        path,
        bytes,
        sha256: input.hash.finalize().into(),
    })
}

struct Tracking<'a, 'b> {
    inner: &'a mut dyn Read,
    progress: &'a mut Progress<'b>,
    hash: Sha256,
}

impl Read for Tracking<'_, '_> {
    fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
        let n = self.inner.read(buf)?;
        self.hash.update(&buf[..n]);
        self.progress.advance(n);
        Ok(n)
    }
}

struct HashOutput<'a, 'b> {
    digest: &'a mut Sha256,
    size: &'a mut u64,
    progress: &'a mut Progress<'b>,
}

impl Write for HashOutput<'_, '_> {
    fn write(&mut self, data: &[u8]) -> io::Result<usize> {
        self.digest.update(data);
        *self.size += data.len() as u64;
        self.progress.advance(data.len());
        Ok(data.len())
    }

    fn flush(&mut self) -> io::Result<()> {
        Ok(())
    }
}

struct Progress<'a> {
    report: &'a mut dyn FnMut(Event),
    done: u64,
    total: u64,
    last: Instant,
}

impl<'a> Progress<'a> {
    fn new(report: &'a mut dyn FnMut(Event)) -> Self {
        Self {
            report,
            done: 0,
            total: 0,
            last: Instant::now(),
        }
    }

    fn stage(&mut self, name: &'static str, total: u64) {
        self.done = 0;
        self.total = total;
        self.last = Instant::now();
        (self.report)(Event::Stage(name));
    }

    fn advance(&mut self, bytes: usize) {
        if bytes != 0 {
            self.done += bytes as u64;
            self.emit();
        }
    }

    fn emit(&mut self) {
        if self.total > 0
            && (self.done == self.total || self.last.elapsed() >= Duration::from_millis(250))
        {
            (self.report)(Event::Progress(self.done, self.total));
            self.last = Instant::now();
        }
    }
}
