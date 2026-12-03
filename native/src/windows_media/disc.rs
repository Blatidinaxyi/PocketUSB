use std::{
    fs::File,
    io::{self, Read, Seek, SeekFrom},
};

use anyhow::{Context, Result, ensure};
use fstool::fs::iso9660::{DirRecord, VolumeDescriptor};

use crate::image::validate_path;

const BLOCK: u64 = 2048;
const MAX_ENTRIES: usize = 32_000;
const MAX_DEPTH: usize = 32;

pub(super) struct Entry {
    pub path: String,
    pub data: Option<Data>,
}

pub(super) struct Data {
    pub bytes: u64,
    source: DataSource,
}

enum DataSource {
    Iso(Vec<(u64, u64)>),
    #[cfg(feature = "media-native")]
    Udf,
    Inline(Vec<u8>),
}

impl Data {
    pub fn inline(bytes: Vec<u8>) -> Self {
        Self {
            bytes: bytes.len() as u64,
            source: DataSource::Inline(bytes),
        }
    }
}

pub(super) enum Disc {
    Iso(File),
    #[cfg(feature = "media-native")]
    Udf(udf::Udf),
}

impl Disc {
    pub fn format(&self) -> &'static str {
        match self {
            Self::Iso(_) => "ISO9660",
            #[cfg(feature = "media-native")]
            Self::Udf(_) => "UDF",
        }
    }

    pub fn scan(mut file: File) -> Result<(Self, Vec<Entry>)> {
        let length = file.metadata()?.len();
        let mut block = [0; BLOCK as usize];
        let mut udf_present = false;
        let (mut primary, mut joliet, mut terminated) = (None, None, false);
        for lba in 16..(length / BLOCK).min(272) {
            file.seek(SeekFrom::Start(lba * BLOCK))?;
            file.read_exact(&mut block).context("WINDOWS_BAD_ISO")?;
            if matches!(&block[1..6], b"NSR02" | b"NSR03") {
                udf_present = true;
            }
            if terminated || &block[1..6] != b"CD001" {
                continue;
            }
            // Some discs combine ISO9660 and UDF descriptors. Retain the
            // usable ISO tree even when optional descriptors are unfamiliar.
            match VolumeDescriptor::probe(&block) {
                Ok(VolumeDescriptor::Primary(v)) if v.logical_block_size as u64 == BLOCK => {
                    primary = Some(v.root);
                }
                Ok(VolumeDescriptor::Supplementary(v))
                    if v.is_joliet() && v.logical_block_size as u64 == BLOCK =>
                {
                    joliet = Some(v.root);
                }
                Ok(VolumeDescriptor::Terminator) => terminated = true,
                _ => {}
            }
            if terminated && udf_present {
                break;
            }
        }
        #[cfg(feature = "media-native")]
        if udf_present && let Some(mut udf) = udf::Udf::open(file.try_clone()?)? {
            let mut entries = Vec::new();
            match udf.walk("", &mut entries, 0) {
                Ok(()) if has_windows_payload(&entries) || primary.is_none() => {
                    return Ok((Self::Udf(udf), entries));
                }
                Err(error) if primary.is_none() => return Err(error),
                _ => {}
            }
        }
        ensure!(
            terminated && primary.is_some(),
            "WINDOWS_BAD_ISO: ISO9660={} UDF={udf_present}",
            primary.is_some()
        );
        if let Some(root) = joliet {
            let mut entries = Vec::new();
            let scanned = IsoScan {
                file: &mut file,
                length,
                unicode: true,
                entries: &mut entries,
            }
            .walk("", &root, 0);
            if scanned.is_ok() && has_windows_payload(&entries) {
                return Ok((Self::Iso(file), entries));
            }
        }
        let mut entries = Vec::new();
        IsoScan {
            file: &mut file,
            length,
            unicode: false,
            entries: &mut entries,
        }
        .walk("", &primary.context("WINDOWS_BAD_ISO")?, 0)?;
        Ok((Self::Iso(file), entries))
    }

    pub fn open<'a>(&'a mut self, entry: &'a Entry) -> Result<Box<dyn Read + 'a>> {
        let data = entry
            .data
            .as_ref()
            .context("Expected an installation file")?;
        match (self, &data.source) {
            (_, DataSource::Inline(bytes)) => Ok(Box::new(bytes.as_slice())),
            (Self::Iso(file), DataSource::Iso(extents)) => Ok(Box::new(Extents {
                file,
                remaining: extents.iter(),
                left: 0,
            })),
            #[cfg(feature = "media-native")]
            (Self::Udf(udf), DataSource::Udf) => {
                udf.open_file(&entry.path).map(|file| Box::new(file) as _)
            }
            #[cfg(feature = "media-native")]
            _ => anyhow::bail!("WINDOWS_BAD_ISO"),
        }
    }
}

pub(super) fn has_windows_payload(entries: &[Entry]) -> bool {
    let has_file = |path| {
        entries
            .iter()
            .any(|entry| entry.path.eq_ignore_ascii_case(path) && entry.data.is_some())
    };
    has_file("/sources/boot.wim")
        && [
            "/setup.exe",
            "/sources/setup.exe",
            "/sources/install.wim",
            "/sources/install.esd",
            "/sources/install.swm",
        ]
        .into_iter()
        .any(has_file)
}

fn child_path(parent: &str, name: &str) -> Result<String> {
    ensure!(
        !name.is_empty() && !name.contains('/'),
        "IMAGE_INVALID_NAME"
    );
    let stem = name
        .split('.')
        .next()
        .unwrap_or_default()
        .trim_end()
        .to_ascii_uppercase();
    ensure!(
        !matches!(stem.as_str(), "CON" | "NUL" | "AUX" | "PRN")
            && !["COM", "LPT"].iter().any(|prefix| {
                stem.strip_prefix(prefix).is_some_and(|suffix| {
                    matches!(
                        suffix,
                        "0" | "1" | "2" | "3" | "4" | "5" | "6" | "7" | "8" | "9" | "¹" | "²" | "³"
                    )
                })
            }),
        "IMAGE_INVALID_NAME"
    );
    let path = format!("{parent}/{name}");
    validate_path(&path)?;
    Ok(path)
}

fn check_tree(entries: &[Entry], depth: usize) -> Result<()> {
    ensure!(
        depth <= MAX_DEPTH && entries.len() < MAX_ENTRIES,
        "WINDOWS_ISO_TREE_LIMIT"
    );
    Ok(())
}

struct IsoScan<'a> {
    file: &'a mut File,
    length: u64,
    unicode: bool,
    entries: &'a mut Vec<Entry>,
}

impl IsoScan<'_> {
    fn walk(&mut self, parent: &str, directory: &DirRecord, depth: usize) -> Result<()> {
        check_tree(self.entries, depth)?;
        let start = u64::from(directory.extent_lba) * BLOCK;
        ensure!(
            directory.is_dir()
                && directory.length <= 8 << 20
                && start + directory.length <= self.length,
            "WINDOWS_BAD_ISO"
        );
        let mut pending = None::<Entry>;
        let mut block = [0; BLOCK as usize];
        for offset in (0..directory.length).step_by(BLOCK as usize) {
            let count = (directory.length - offset).min(BLOCK) as usize;
            self.file.seek(SeekFrom::Start(start + offset))?;
            self.file.read_exact(&mut block[..count])?;
            let mut tail = &block[..count];
            while let Some(&size) = tail.first().filter(|&&size| size != 0) {
                let raw = tail.get(..size as usize).context("WINDOWS_BAD_ISO")?;
                let record = DirRecord::decode(raw).context("WINDOWS_BAD_ISO")?;
                tail = &tail[size as usize..];
                if matches!(record.identifier.as_slice(), [0] | [1]) {
                    continue;
                }
                ensure!(
                    raw[1] == 0 && raw[26..28] == [0, 0],
                    "WINDOWS_ISO_UNSUPPORTED_LAYOUT"
                );
                check_tree(self.entries, depth)?;
                let name = if self.unicode {
                    ensure!(record.identifier.len().is_multiple_of(2), "WINDOWS_BAD_ISO");
                    let words: Vec<_> = record
                        .identifier
                        .chunks_exact(2)
                        .map(|pair| u16::from_be_bytes([pair[0], pair[1]]))
                        .collect();
                    String::from_utf16(&words).context("WINDOWS_BAD_ISO")?
                } else {
                    String::from_utf8(record.identifier.clone()).context("WINDOWS_BAD_ISO")?
                };
                let name = name
                    .rsplit_once(';')
                    .filter(|(_, suffix)| {
                        !suffix.is_empty() && suffix.bytes().all(|c| c.is_ascii_digit())
                    })
                    .map_or(name.as_str(), |(name, _)| name)
                    .trim_end_matches('.');
                let path = child_path(parent, name)?;
                let continued = record.flags & 0x80 != 0;
                if record.is_dir() {
                    ensure!(pending.is_none() && !continued, "WINDOWS_BAD_ISO");
                    self.entries.push(Entry {
                        path: path.clone(),
                        data: None,
                    });
                    self.walk(&path, &record, depth + 1)?;
                } else {
                    let extent = u64::from(record.extent_lba) * BLOCK;
                    ensure!(extent + record.length <= self.length, "WINDOWS_BAD_ISO");
                    let entry = pending.get_or_insert_with(|| Entry {
                        path: path.clone(),
                        data: Some(Data {
                            bytes: 0,
                            source: DataSource::Iso(Vec::new()),
                        }),
                    });
                    ensure!(entry.path == path, "WINDOWS_BAD_ISO");
                    let data = entry.data.as_mut().expect("file extent");
                    let DataSource::Iso(extents) = &mut data.source else {
                        unreachable!()
                    };
                    ensure!(extents.len() < 1024, "WINDOWS_ISO_UNSUPPORTED_LAYOUT");
                    data.bytes += record.length;
                    extents.push((extent, record.length));
                    if !continued {
                        self.entries.push(pending.take().expect("file extent"));
                    }
                }
            }
        }
        ensure!(pending.is_none(), "WINDOWS_BAD_ISO");
        Ok(())
    }
}

struct Extents<'a> {
    file: &'a mut File,
    remaining: std::slice::Iter<'a, (u64, u64)>,
    left: u64,
}

impl Read for Extents<'_> {
    fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
        while self.left == 0 {
            let Some(&(offset, bytes)) = self.remaining.next() else {
                return Ok(0);
            };
            self.file.seek(SeekFrom::Start(offset))?;
            self.left = bytes;
        }
        let count = self.left.min(buf.len() as u64) as usize;
        self.file.read_exact(&mut buf[..count])?;
        self.left -= count as u64;
        Ok(count)
    }
}

#[cfg(feature = "media-native")]
mod udf {
    use super::*;
    use std::{
        ffi::{CStr, CString, c_char, c_int, c_void},
        marker::PhantomData,
        ptr::NonNull,
    };

    #[repr(C)]
    struct Callbacks {
        close: Option<unsafe extern "C" fn(*mut Input) -> c_int>,
        read: unsafe extern "C" fn(*mut Input, u32, *mut c_void, u32, c_int) -> c_int,
        size: unsafe extern "C" fn(*mut Input) -> u32,
    }

    #[repr(C)]
    struct Input {
        callbacks: Callbacks,
        file: File,
        blocks: u32,
    }

    #[repr(C)]
    struct DirEntry {
        kind: u32,
        name: *const c_char,
    }

    #[link(name = "pocketmedia", kind = "static")]
    unsafe extern "C" {
        fn udfread_init() -> *mut c_void;
        fn udfread_open_input(udf: *mut c_void, input: *mut c_void) -> c_int;
        fn udfread_close(udf: *mut c_void);
        fn udfread_opendir(udf: *mut c_void, path: *const c_char) -> *mut c_void;
        fn udfread_readdir(dir: *mut c_void, entry: *mut DirEntry) -> *mut DirEntry;
        fn udfread_closedir(dir: *mut c_void);
        fn udfread_file_open(udf: *mut c_void, path: *const c_char) -> *mut c_void;
        fn udfread_file_close(file: *mut c_void);
        fn udfread_file_size(file: *mut c_void) -> i64;
        fn udfread_file_read(file: *mut c_void, buf: *mut c_void, size: usize) -> isize;
    }

    unsafe extern "C" fn read_blocks(
        input: *mut Input,
        lba: u32,
        buf: *mut c_void,
        count: u32,
        _: c_int,
    ) -> c_int {
        // The callback is synchronous and the C library keeps the boxed input stable.
        let input = unsafe { &mut *input };
        let count = count.min(input.blocks.saturating_sub(lba));
        let bytes = u64::from(count) * BLOCK;
        if bytes == 0 || bytes > isize::MAX as u64 {
            return 0;
        }
        let buf = unsafe { std::slice::from_raw_parts_mut(buf.cast::<u8>(), bytes as usize) };
        let result = input
            .file
            .seek(SeekFrom::Start(u64::from(lba) * BLOCK))
            .and_then(|_| input.file.read_exact(buf));
        if result.is_ok() { count as c_int } else { -1 }
    }

    unsafe extern "C" fn size(input: *mut Input) -> u32 {
        unsafe { (*input).blocks }
    }

    pub(in crate::windows_media) struct Udf {
        handle: NonNull<c_void>,
        _input: Box<Input>,
    }

    impl Udf {
        pub fn open(file: File) -> Result<Option<Self>> {
            let blocks = u32::try_from(file.metadata()?.len() / BLOCK)?;
            let callbacks = Callbacks {
                close: None,
                read: read_blocks,
                size,
            };
            let mut input = Box::new(Input {
                callbacks,
                file,
                blocks,
            });
            let handle = NonNull::new(unsafe { udfread_init() }).context("WINDOWS_UDF_INIT")?;
            let status = unsafe {
                udfread_open_input(handle.as_ptr(), std::ptr::from_mut(&mut *input).cast())
            };
            let reader = Self {
                handle,
                _input: input,
            };
            Ok((status == 0).then_some(reader))
        }

        pub fn walk(&mut self, parent: &str, entries: &mut Vec<Entry>, depth: usize) -> Result<()> {
            check_tree(entries, depth)?;
            let path = udf_path(if parent.is_empty() { "/" } else { parent })?;
            let dir = Directory(
                NonNull::new(unsafe { udfread_opendir(self.handle.as_ptr(), path.as_ptr()) })
                    .context("WINDOWS_BAD_ISO")?,
            );
            let mut item = DirEntry {
                kind: 0,
                name: std::ptr::null(),
            };
            while !unsafe { udfread_readdir(dir.0.as_ptr(), &mut item) }.is_null() {
                let name = decode_name(unsafe { CStr::from_ptr(item.name) }.to_bytes())?;
                if name == "." || name == ".." {
                    continue;
                }
                check_tree(entries, depth)?;
                let path = child_path(parent, &name)?;
                match item.kind {
                    1 => {
                        entries.push(Entry {
                            path: path.clone(),
                            data: None,
                        });
                        self.walk(&path, entries, depth + 1)?;
                    }
                    2 => {
                        let file = self.open_file(&path)?;
                        let bytes =
                            u64::try_from(unsafe { udfread_file_size(file.handle.as_ptr()) })?;
                        entries.push(Entry {
                            path,
                            data: Some(Data {
                                bytes,
                                source: DataSource::Udf,
                            }),
                        });
                    }
                    _ => anyhow::bail!("WINDOWS_ISO_UNSUPPORTED_LAYOUT"),
                }
            }
            Ok(())
        }

        pub(super) fn open_file<'a>(&'a mut self, path: &str) -> Result<UdfFile<'a>> {
            let path = udf_path(path)?;
            let handle =
                NonNull::new(unsafe { udfread_file_open(self.handle.as_ptr(), path.as_ptr()) })
                    .context("WINDOWS_BAD_ISO")?;
            Ok(UdfFile {
                handle,
                owner: PhantomData,
            })
        }
    }

    // libudfread passes supplementary characters as pairs of UTF-8 encoded
    // UTF-16 surrogates. Windows filenames still need valid Unicode.
    fn decode_name(bytes: &[u8]) -> Result<String> {
        if let Ok(name) = std::str::from_utf8(bytes) {
            return Ok(name.to_owned());
        }
        let mut words = Vec::new();
        let mut remaining = bytes;
        while let Some(&head) = remaining.first() {
            let width = match head {
                0..=0x7f => 1,
                0xc2..=0xdf => 2,
                0xe0..=0xef => 3,
                _ => 0,
            };
            ensure!(width > 0 && remaining.len() >= width, "WINDOWS_BAD_ISO");
            let seq = &remaining[..width];
            let word = if width == 3 && head == 0xed && (0xa0..=0xbf).contains(&seq[1]) {
                ensure!((0x80..=0xbf).contains(&seq[2]), "WINDOWS_BAD_ISO");
                0xd000 | u16::from(seq[1] & 63) << 6 | u16::from(seq[2] & 63)
            } else {
                std::str::from_utf8(seq)?
                    .chars()
                    .next()
                    .context("WINDOWS_BAD_ISO")? as u16
            };
            words.push(word);
            remaining = &remaining[width..];
        }
        Ok(String::from_utf16(&words)?)
    }

    fn udf_path(path: &str) -> Result<CString> {
        let mut bytes = Vec::new();
        for word in path.encode_utf16() {
            if (0xd800..=0xdfff).contains(&word) {
                bytes.extend([
                    0xed,
                    (0x80 | (word >> 6) & 63) as u8,
                    (0x80 | word & 63) as u8,
                ]);
            } else {
                let ch = char::from_u32(u32::from(word)).expect("non-surrogate");
                bytes.extend_from_slice(ch.encode_utf8(&mut [0; 4]).as_bytes());
            }
        }
        Ok(CString::new(bytes)?)
    }

    impl Drop for Udf {
        fn drop(&mut self) {
            unsafe { udfread_close(self.handle.as_ptr()) }
        }
    }

    struct Directory(NonNull<c_void>);

    impl Drop for Directory {
        fn drop(&mut self) {
            unsafe { udfread_closedir(self.0.as_ptr()) }
        }
    }

    pub(super) struct UdfFile<'a> {
        handle: NonNull<c_void>,
        owner: PhantomData<&'a mut Udf>,
    }

    impl Read for UdfFile<'_> {
        fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
            let bytes = unsafe {
                udfread_file_read(self.handle.as_ptr(), buf.as_mut_ptr().cast(), buf.len())
            };
            usize::try_from(bytes).map_err(|_| io::Error::other("UDF file read failed"))
        }
    }

    impl Drop for UdfFile<'_> {
        fn drop(&mut self) {
            unsafe { udfread_file_close(self.handle.as_ptr()) }
        }
    }
}
