use std::{
    fs::{self, File, OpenOptions},
    io::{self, BufWriter, Write},
    os::unix::fs::{MetadataExt, OpenOptionsExt},
    path::{Path, PathBuf},
};

use anyhow::{Context, Result, bail, ensure};
use pocketusb_engine::image::{ImageVolume, create_ventoy};

const SHARED: &str = "/storage/emulated/0";
const STAGING: &str = "/storage/emulated/0/PocketUSB";
const PRIVATE_CACHE: &str = "/data/user/0/io.pocketusb.app/cache";

fn regular_file(path: &Path, writable: bool) -> Result<File> {
    ensure!(path == fs::canonicalize(path)?, "IMAGE_INVALID_PATH");
    let file = OpenOptions::new()
        .read(true).write(writable)
        .custom_flags(libc::O_NONBLOCK | libc::O_NOFOLLOW)
        .open(path).context("IMAGE_OPEN_FAILED")?;
    ensure!(file.metadata()?.is_file(), "IMAGE_NOT_FILE");
    Ok(file)
}

fn storage_relative(path: &Path) -> Option<&Path> {
    [SHARED, "/sdcard", "/data/media/0", "/mnt/user/0/emulated/0", "/mnt/pass_through/0/emulated/0",
        "/mnt/runtime/default/emulated/0", "/mnt/runtime/read/emulated/0",
        "/mnt/runtime/write/emulated/0", "/mnt/runtime/full/emulated/0"]
        .iter().find_map(|prefix| path.strip_prefix(prefix).ok())
}

fn same_inode(first: &fs::Metadata, second: &fs::Metadata) -> bool {
    first.dev() == second.dev() && first.ino() == second.ino()
}

fn ensure_unplugged(path: &Path, file: &File) -> Result<()> {
    let gadget = super::UsbGadget::new(super::GADGET_ROOT, super::CONFIGS_NAME)
        .context("IMAGE_USB_UNKNOWN")?;
    let info = file.metadata()?;
    for function in gadget.functions().context("IMAGE_USB_UNKNOWN")? {
        if !function.to_string_lossy().starts_with(super::FUNCTION_PREFIX) { continue }
        let Some(storage) = gadget.open_mass_storage_function(&function).context("IMAGE_USB_UNKNOWN")? else {
            continue;
        };
        for lun in storage.luns().context("IMAGE_USB_UNKNOWN")? {
            if let (Some(attached), _, _) = storage.get_lun(lun).context("IMAGE_USB_UNKNOWN")? {
                let attached = fs::canonicalize(&attached).unwrap_or(attached);
                if attached == path
                    || storage_relative(&attached).is_some_and(|p| Some(p) == storage_relative(path))
                    || fs::metadata(&attached).is_ok_and(|meta| same_inode(&info, &meta))
                {
                    bail!("IMAGE_USB_ACTIVE");
                }
            }
        }
    }
    Ok(())
}

pub fn run(command: &str, args: Vec<String>) -> Result<()> {
    let [path, rest @ ..] = args.as_slice() else { bail!("Missing image"); };
    let path = PathBuf::from(path);
    ensure!(
        path.starts_with(SHARED) && path.extension().and_then(|e| e.to_str())
            .is_some_and(|e| e.eq_ignore_ascii_case("img") ||
                (command == "image-delete" && e.eq_ignore_ascii_case("iso"))),
        "IMAGE_INVALID_PATH"
    );
    let file = regular_file(&path, matches!(command, "image-format-ventoy" | "image-put" | "image-mkdir" | "image-remove"))?;
    if command == "image-format-ventoy" {
        let [size, id] = rest else { bail!("Invalid Ventoy arguments"); };
        ensure!(path.parent() == Some(Path::new(STAGING))
            && path.file_name().is_some_and(|name| name.to_string_lossy().starts_with(".pocket-")),
            "VENTOY_EXPECTED_NEW_IMAGE");
        let serial = decode_hex(id)?;
        return create_ventoy(file, size.parse()?, serial.try_into().map_err(|_| anyhow::anyhow!("Invalid disk ID"))?,
            &mut io::stdin().lock());
    }

    ensure_unplugged(&path, &file)?;
    if command == "image-delete" {
        ensure!(rest.is_empty(), "Invalid delete arguments");
        ensure!(same_inode(&file.metadata()?, &fs::symlink_metadata(&path)?), "IMAGE_INVALID_PATH");
        return Ok(fs::remove_file(path)?);
    }

    let mut volume = ImageVolume::open(file)?;
    match (command, rest) {
        ("image-list", [folder]) => {
            let (fs, total, free) = volume.space()?;
            let mut out = BufWriter::new(io::stdout().lock());
            writeln!(out, "{fs} {total} {free}")?;
            for entry in volume.list(folder)? {
                let name: String = entry.name.as_bytes().iter().map(|b| format!("{b:02x}")).collect();
                writeln!(out, "{} {} {}", if entry.directory { "D" } else { "F" }, entry.bytes, name)?;
            }
            out.flush()?;
        }
        ("image-read", [entry]) => volume.read_to(entry, &mut io::stdout().lock())?,
        ("image-mkdir", [entry]) => volume.mkdir(entry)?,
        ("image-remove", [entry]) => volume.remove(entry)?,
        ("image-put", [entry, size]) => volume.put(entry, &mut io::stdin().lock(), size.parse()?, None)?,
        ("image-put", [entry, size, backup]) => {
            let backup = Path::new(backup);
            ensure!(backup.parent() == Some(fs::canonicalize(PRIVATE_CACHE)?.as_path())
                && backup.file_name().is_some_and(|name| name.to_string_lossy().starts_with("replace-")),
                "IMAGE_INVALID_PATH");
            let mut backup = regular_file(backup, true)?;
            ensure!(backup.metadata()?.len() == 0, "IMAGE_INVALID_PATH");
            volume.put(entry, &mut io::stdin().lock(), size.parse()?, Some(&mut backup))?;
        }
        _ => bail!("Unknown image operation"),
    }
    Ok(())
}

fn decode_hex(value: &str) -> Result<Vec<u8>> {
    ensure!(value.is_ascii() && value.len() == 32, "Invalid disk ID");
    (0..value.len()).step_by(2).map(|i| Ok(u8::from_str_radix(&value[i..i+2], 16)?)).collect()
}
