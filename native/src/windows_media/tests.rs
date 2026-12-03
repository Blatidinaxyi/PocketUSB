use super::*;
use crate::image::FormatFile;
use fstool::part::{Gpt, PartitionKind};
use std::{
    fs::OpenOptions,
    io::{Seek, SeekFrom},
    time::{SystemTime, UNIX_EPOCH},
};

struct Scratch(PathBuf);

impl Scratch {
    fn new() -> Result<Self> {
        let id = SystemTime::now().duration_since(UNIX_EPOCH)?.as_nanos();
        let path =
            std::env::temp_dir().join(format!("pocket-windows-test-{}-{id}", std::process::id()));
        fs::create_dir(&path)?;
        Ok(Self(path))
    }

    fn create(&self, name: &str) -> Result<File> {
        Ok(OpenOptions::new()
            .read(true)
            .write(true)
            .create_new(true)
            .open(self.0.join(name))?)
    }
}

impl Drop for Scratch {
    fn drop(&mut self) {
        let _ = fs::remove_dir_all(&self.0);
    }
}

fn fixture(scratch: &Scratch, image_name: &str, machine: [u8; 2]) -> Result<File> {
    fixture_with_boot(scratch, image_name, machine, false)
}

fn fixture_with_boot(
    scratch: &Scratch,
    image_name: &str,
    machine: [u8; 2],
    alternate: bool,
) -> Result<File> {
    let mut file = scratch.create("setup.iso")?;
    file.set_len(128 * 2048)?;
    let mut efi = [0; 158];
    efi[..2].copy_from_slice(b"MZ");
    efi[60] = 64;
    efi[64..68].copy_from_slice(b"PE\0\0");
    efi[68..70].copy_from_slice(&machine);
    efi[84] = 112;
    efi[88..90].copy_from_slice(&[0x0b, 0x02]);
    efi[156] = 10;
    let mut wim = [0; 209];
    wim[..8].copy_from_slice(b"MSWIM\0\0\0");
    wim[8] = 208;
    wim[40] = 1;
    wim[42] = 1;
    let bcd: Vec<u8> = if alternate {
        b"regf"
            .iter()
            .copied()
            .chain(
                r"\Sources\boot.wim|\Windows\System32\Boot\winload.exe"
                    .encode_utf16()
                    .chain([0])
                    .flat_map(u16::to_le_bytes),
            )
            .collect()
    } else {
        b"regf".to_vec()
    };
    let directories = [
        "",
        "EFI",
        "EFI/BOOT",
        "EFI/Microsoft",
        "EFI/Microsoft/Boot",
        "boot",
        "sources",
    ];
    let mut listings = [(); 7].map(|_| Vec::<u8>::new());
    for (i, path) in directories.iter().enumerate().skip(1) {
        let (parent, name) = path.rsplit_once('/').unwrap_or(("", path));
        let parent = directories.iter().position(|dir| *dir == parent).unwrap();
        let name = joliet(name);
        listings[parent].extend(record(i as u32 + 32, 2048, 2, &name));
    }
    for (i, (path, data)) in [
        (
            if alternate {
                "EFI/Microsoft/Boot/BOOTMGFW.EFI"
            } else {
                "EFI/BOOT/BOOTX64.EFI"
            },
            efi.as_slice(),
        ),
        (
            if alternate {
                "boot/BCD"
            } else {
                "EFI/Microsoft/Boot/BCD"
            },
            bcd.as_slice(),
        ),
        ("boot/boot.sdi", b"sdi"),
        ("bootmgr", b"boot"),
        ("bootmgr.efi", b"boot"),
        ("setup.exe", b"setup"),
        ("sources/boot.wim", wim.as_slice()),
        (image_name, wim.as_slice()),
        ("sources/Empty.txt", b""),
        ("sources/Français.txt", b"accented name"),
    ]
    .into_iter()
    .enumerate()
    {
        if alternate && path == "setup.exe" {
            continue;
        }
        let (parent, name) = path.rsplit_once('/').unwrap_or(("", path));
        let parent = directories.iter().position(|dir| *dir == parent).unwrap();
        let lba = 64 + i as u32;
        file.seek(SeekFrom::Start(u64::from(lba) * 2048))?;
        file.write_all(data)?;
        listings[parent].extend(record(lba, data.len() as u32, 0, &joliet(name)));
    }
    for (i, listing) in listings.into_iter().enumerate() {
        file.seek(SeekFrom::Start((32 + i as u64) * 2048))?;
        file.write_all(&listing)?;
    }
    for (lba, kind) in [(16, 1), (17, 2), (18, 255)] {
        let mut descriptor = [0u8; 2048];
        descriptor[0] = kind;
        descriptor[1..7].copy_from_slice(b"CD001\x01");
        both_u32(&mut descriptor[80..88], 128);
        descriptor[128..132].copy_from_slice(&[0, 8, 8, 0]);
        descriptor[156..190].copy_from_slice(&record(32, 2048, 2, &[0]));
        if kind == 2 {
            descriptor[88..91].copy_from_slice(b"%/E");
        }
        file.seek(SeekFrom::Start(lba * 2048))?;
        file.write_all(&descriptor)?;
    }
    Ok(file)
}

#[test]
fn recovers_windows_boot_manager_and_setup_bcd_from_alternate_paths() -> Result<()> {
    let scratch = Scratch::new()?;
    let source = fixture_with_boot(&scratch, "sources/install.wim", [0x64, 0x86], true)?;
    let image = scratch.create("windows.img")?;
    let mut recovered = Vec::new();
    build(
        source,
        image.try_clone()?,
        &scratch.0,
        &scratch.0,
        0,
        &mut |event| {
            if let Event::Boot(origin) = event {
                recovered.push(origin)
            }
        },
        &mut |_, _, _, _| Ok(()),
    )?;
    assert_eq!(recovered.len(), 2);
    let mut volume = ImageVolume::open(image)?;
    let mut efi = Vec::new();
    volume.read_to("/EFI/BOOT/BOOTX64.EFI", &mut efi)?;
    validate_efi(&mut efi.as_slice())?;
    let mut bcd = Vec::new();
    volume.read_to("/EFI/Microsoft/Boot/BCD", &mut bcd)?;
    let efi_suffix = b".\x00e\x00f\x00i\x00\x00\x00";
    assert!(bcd.windows(efi_suffix.len()).any(|s| s == efi_suffix));
    Ok(())
}

#[test]
fn raw_keeps_the_partition_table_and_image_bytes() -> Result<()> {
    let scratch = Scratch::new()?;
    let mut source = scratch.create("source.iso")?;
    let image = scratch.create("linux.img")?;
    let mut original = vec![0x67; 2050 * 512];
    original[446..510].fill(0);
    original[446] = 0x80;
    original[450] = 0x83;
    original[454..458].copy_from_slice(&2048u32.to_le_bytes());
    original[458..462].copy_from_slice(&2u32.to_le_bytes());
    original[510..512].copy_from_slice(&[0x55, 0xaa]);
    source.write_all(&original)?;
    let mut verified = false;
    write_raw(
        source,
        image.try_clone()?,
        &mut |event| verified |= matches!(event, Event::Stage("verify")),
        &mut |_| Ok(()),
    )?;
    let mut image = image;
    image.rewind()?;
    let mut written = Vec::new();
    image.read_to_end(&mut written)?;
    assert!(verified && original == written);
    let optical = fixture(&scratch, "sources/install.wim", [0x64, 0x86])?;
    let denied = scratch.create("optical.img")?;
    assert!(
        write_raw(optical, denied.try_clone()?, &mut |_| {}, &mut |_| Ok(()))
            .unwrap_err()
            .to_string()
            .contains("RAW_NO_DISK_LAYOUT")
    );
    assert_eq!(denied.metadata()?.len(), 0);
    Ok(())
}

fn joliet(name: &str) -> Vec<u8> {
    name.encode_utf16().flat_map(u16::to_be_bytes).collect()
}

fn both_u32(field: &mut [u8], value: u32) {
    field[..4].copy_from_slice(&value.to_le_bytes());
    field[4..8].copy_from_slice(&value.to_be_bytes());
}

fn record(lba: u32, bytes: u32, flags: u8, name: &[u8]) -> Vec<u8> {
    let length = 33 + name.len() + usize::from(name.len().is_multiple_of(2));
    let mut record = vec![0; length];
    record[0] = length as u8;
    both_u32(&mut record[2..10], lba);
    both_u32(&mut record[10..18], bytes);
    record[25] = flags;
    record[28..32].copy_from_slice(&[1, 0, 0, 1]);
    record[32] = name.len() as u8;
    record[33..33 + name.len()].copy_from_slice(name);
    record
}

#[test]
fn extracts_wim_and_esd_to_gpt_fat32() -> Result<()> {
    for (name, installed) in [
        ("sources/install.wim", "/sources/INSTALL.WIM"),
        ("sources/install.esd", "/sources/INSTALL.ESD"),
    ] {
        let scratch = Scratch::new()?;
        let source = fixture(&scratch, name, [0x64, 0x86])?;
        let image = scratch.create("windows.img")?;
        let mut space_checked = false;
        let mut verified = false;
        build(
            source,
            image.try_clone()?,
            &scratch.0,
            &scratch.0,
            0,
            &mut |event| verified |= matches!(event, Event::Stage("verify")),
            &mut |_, _, bytes, temporary| {
                assert_eq!(bytes, GIB + STORAGE_RESERVE);
                assert_eq!(temporary, 0);
                space_checked = true;
                Ok(())
            },
        )?;
        assert!(space_checked && verified);
        let mut disk = FormatFile(image.try_clone()?, GIB);
        let gpt = Gpt::read(&mut disk)?;
        assert_eq!(gpt.partitions.len(), 1);
        assert_eq!(gpt.partitions[0].kind, PartitionKind::MicrosoftBasicData);
        let mut header = [0; 8];
        disk.0.seek(SeekFrom::Start(GIB - 512))?;
        disk.0.read_exact(&mut header)?;
        assert_eq!(&header, b"EFI PART");
        let mut image = ImageVolume::open(image)?;
        assert_eq!(image.space()?.0, "FAT32");
        assert!(
            image
                .list("/sources")?
                .iter()
                .any(|e| e.name == "Français.txt")
        );
        let mut contents = Vec::new();
        image.read_to(installed, &mut contents)?;
        assert_eq!(&contents[..8], b"MSWIM\0\0\0");
    }
    Ok(())
}

#[test]
fn rejects_bad_media_before_formatting() -> Result<()> {
    for (install, machine, error) in [
        ("sources/missing.wim", [0x64, 0x86], "WINDOWS_MISSING"),
        ("sources/install.wim", [0x4c, 1], "WINDOWS_NOT_X64"),
        ("sources/install.wim", [0x64, 0x86], "WINDOWS_NO_SPACE"),
    ] {
        let scratch = Scratch::new()?;
        let source = fixture(&scratch, install, machine)?;
        let image = scratch.create("windows.img")?;
        let result = build(
            source,
            image.try_clone()?,
            &scratch.0,
            &scratch.0,
            0,
            &mut |_| {},
            &mut |_, _, _, _| bail!("WINDOWS_NO_SPACE"),
        );
        assert!(format!("{:#}", result.unwrap_err()).contains(error));
        assert_eq!(image.metadata()?.len(), 0);
    }
    let scratch = Scratch::new()?;
    let mut bad = scratch.create("broken.iso")?;
    bad.write_all(b"broken")?;
    let image = scratch.create("windows.img")?;
    assert!(
        format!(
            "{:#}",
            build(
                bad,
                image,
                &scratch.0,
                &scratch.0,
                0,
                &mut |_| {},
                &mut |_, _, _, _| Ok(())
            )
            .unwrap_err()
        )
        .contains("WINDOWS_BAD_ISO")
    );
    Ok(())
}

#[test]
fn image_size_includes_fat_overhead() {
    assert_eq!(choose_size(5 * GIB, 1500, 0).unwrap(), 6 * GIB);
    assert!(choose_size(5 * GIB, 1500, 5).is_err());
    assert_eq!(choose_size(5 * GIB, 1500, 9).unwrap(), 9 * GIB);
}
