// SPDX-FileCopyrightText: 2024-2026 Andrew Gunnerson
// SPDX-License-Identifier: GPL-3.0-only
// Modified for PocketUSB (2026-11-29): run one root-authorized command per operation.
mod usb;
mod util;
mod image_cli;
use std::{collections::BTreeMap, ffi::{OsStr, OsString}, fs::{self,File}, io, os::fd::{AsFd,AsRawFd,OwnedFd}, path::{Path,PathBuf}, sync::Mutex};
use anyhow::{Context,Result,bail,anyhow};
use rustix::fs::{FileType,Mode};
use tracing::{debug,warn};
use usb::UsbGadget;
use util::{ProcessIter,ProcessStopper};
#[derive(Debug)]
struct MassStorageDevice { fd: OwnedFd, cdrom: bool, ro: bool }
struct SetMassStorageRequest { devices: Vec<MassStorageDevice> }
struct ActiveMassStorageDevice { file: PathBuf, cdrom: bool, ro: bool }
// AOSP hardcodes these.
const GADGET_ROOT: &str = "/config/usb_gadget/g1";
const CONFIGS_NAME: &str = "b.1";

const FUNCTION_PREFIX: &str = "mass_storage.";
const FUNCTION_NAME_DEFAULT: &str = "mass_storage.msd";
const CONFIG_NAME: &str = "msd";

const GADGET_HAL_PROCESS: &str = "android.hardware.usb.gadget-service";

#[cfg(target_os = "android")]
fn usb_controller() -> Result<Option<String>> {
    const PROPERTY: &str = "sys.usb.controller";

    let output = std::process::Command::new("/system/bin/getprop").arg(PROPERTY).output()
        .context("Cannot read USB controller property")?;
    anyhow::ensure!(output.status.success(), "getprop failed for {PROPERTY}");
    let id = std::str::from_utf8(&output.stdout)?.trim();
    if !id.is_empty() {
        return Ok(Some(id.to_owned()));
    }

    // Some firmware leaves sys.usb.controller unset but already has a bound UDC.
    let bound = fs::read_to_string(format!("{GADGET_ROOT}/UDC"))
        .context("Cannot read the currently bound USB controller")?;
    let id = bound.trim();
    if !id.is_empty() {
        return Ok(Some(id.to_owned()));
    }

    // AOSP can leave UDC unbound in charge-only mode. Only infer the
    // controller when the kernel exposes a single unambiguous choice.
    let mut controllers = fs::read_dir("/sys/class/udc")?;
    let only = controllers.next().transpose()?;
    if controllers.next().transpose()?.is_some() {
        return Ok(None);
    }
    Ok(only.and_then(|entry| entry.file_name().into_string().ok()))
}

#[cfg(target_os = "linux")]
fn usb_controller() -> Result<Option<String>> {
    Ok(None)
}

/// Find existing mass storage gadget function or return the default.
///
/// Samsung devices have a kernel bug where creating a new mass storage gadget
/// function fails with:
///
/// ```
/// sysfs: cannot create duplicate filename '/devices/virtual/android_usb/android0/f_mass_storage'
/// ```
///
/// This happens even if all pre-existing mass storage gadget functions are
/// deleted first.
fn detect_function_name(gadget: &UsbGadget) -> Result<OsString> {
    for function in gadget.functions()? {
        let Some(name) = function.to_str() else {
            warn!("Ignoring non-UTF-8 function: {function:?}");
            continue;
        };

        if name.starts_with(FUNCTION_PREFIX) {
            debug!("Found preexisting mass storage gadget function: {name:?}");
            return Ok(function);
        }
    }

    Ok(FUNCTION_NAME_DEFAULT.into())
}

fn handle_get_functions_request() -> Result<BTreeMap<OsString, OsString>> {
    let gadget = UsbGadget::new(GADGET_ROOT, CONFIGS_NAME)?;

    gadget.configs()
}

fn handle_set_mass_storage_request(request: &SetMassStorageRequest) -> Result<()> {
    static LOCK: Mutex<()> = Mutex::new(());
    let _lock = LOCK.lock().unwrap();

    for device in &request.devices {
        debug!("Checking device request: {device:?}");

        let fd_path = format!("/proc/self/fd/{}", device.fd.as_raw_fd());

        match fs::read_link(&fd_path) {
            Ok(p) => debug!("- Path: {p:?}"),
            Err(e) => warn!("- Path: <Unknown>: {e:?}"),
        }

        match util::fd_get_label(device.fd.as_fd()) {
            Ok(l) => debug!("- Label: {l:?}"),
            Err(e) => warn!("- Label: <Unknown>: {e:?}"),
        }

        let stat = rustix::fs::fstat(&device.fd)
            .with_context(|| format!("Failed to stat file: {:?}", device.fd))?;
        let file_type = FileType::from_raw_mode(stat.st_mode);

        debug! {"- Type: {file_type:?}"};
        debug! {"- Mode: {:o}", Mode::from_raw_mode(stat.st_mode)};
        debug! {"- UID: {}", stat.st_uid};
        debug! {"- GID: {}", stat.st_gid};
        debug! {"- Size: {}", stat.st_size};

        if file_type != FileType::RegularFile {
            bail!("Not a regular file: {:?}: {file_type:?}", device.fd);
        }
    }

    let config_name = OsStr::new(CONFIG_NAME);
    let gadget = UsbGadget::new(GADGET_ROOT, CONFIGS_NAME)?;
    let function_name = detect_function_name(&gadget)?;

    for (link, function) in gadget.configs()? {
        anyhow::ensure!(link != config_name || function == function_name, "Config link is owned by another function");
        anyhow::ensure!(link == config_name || function != function_name, "Mass storage already used by another USB configuration");
    }
    // We need to SIGSTOP this process while we make our changes to prevent it
    // from constantly trying to ensure that UDC is set to the expected value.
    // Stopping the `vendor.usb-gadget-hal` init service would be cleaner, but
    // does not work because the HAL fails restore its state properly after it
    // starts back up, causing UDC to be cleared every time the device is
    // unplugged.
    let gadget_hal_stoppers = ProcessIter::new()
        .context("Failed to search running processes")?
        .filter(|result| {
            if let Ok((_, name)) = result {
                // The Pixel 6 Pro has a ".gs101" suffix. If the naming becomes
                // too convoluted in the future, we can filter by SELinux label.
                if let Some(name) = name.to_str() {
                    name.starts_with(GADGET_HAL_PROCESS)
                } else {
                    false
                }
            } else {
                true
            }
        })
        .map(|r| r.and_then(|(fd, _)| ProcessStopper::new(fd).map_err(io::Error::from)))
        // Older kernels can lack pidfd support. In this case no HAL process is paused.
        .filter(|r| {
            !r.as_ref()
                .is_err_and(|e| e.kind() == io::ErrorKind::Unsupported)
        })
        .collect::<io::Result<Vec<_>>>()
        .context("Failed to search for gadget HAL process")?;
    if gadget_hal_stoppers.is_empty() {
        warn!("No gadget HAL process found: {GADGET_HAL_PROCESS}*");
    }

    let controller = usb_controller()?;
    if !request.devices.is_empty() && controller.is_none() {
        bail!("Cannot determine ID of USB controller");
    }

    debug!("Disassociating gadget config from controller");
    let previous = fs::read_to_string(format!("{GADGET_ROOT}/UDC"))?;
    gadget.set_controller(None)?;
    let apply = || -> Result<()> {

    if gadget.delete_config(config_name)? {
        debug!("Deleted old mass storage config");
    }

    // Extra LUNs must be deleted first, but lun.0 cannot be deleted.
    if let Some(function) = gadget.open_mass_storage_function(&function_name)? {
        for lun in function.luns()? {
            if lun == 0 {
                function.clear_lun(lun)?;
                debug!("Unregistered LUN #{lun}");
            } else if function.delete_lun(lun)? {
                debug!("Deleted LUN #{lun}");
            }
        }
    }

    // On Samsung devices, mass storage gadget functions cannot be recreated.
    if function_name == FUNCTION_NAME_DEFAULT && gadget.delete_function(&function_name)? {
        debug!("Deleted old mass storage function");
    }

    if !request.devices.is_empty() {
        if gadget.create_function(&function_name)? {
            debug!("Created mass storage function");
        }

        let function = gadget
            .open_mass_storage_function(&function_name)?
            .ok_or_else(|| anyhow!("Newly created function does not exist: {function_name:?}"))?;
        for (lun, device) in request.devices.iter().enumerate() {
            // lun.0 exists by default.
            if lun > 0 && function.create_lun(lun as u8)? {
                debug!("Created LUN #{lun}");
            }

            debug!("Associating LUN #{lun} with {device:?}");
            function.set_lun(lun as u8, device.fd.as_fd(), device.cdrom, device.ro)?;
        }

        if gadget.create_config(config_name, &function_name)? {
            debug!("Created mass storage config");
        }
    }

    // With no remaining function the kernel cannot bind the configuration.
    // Leave charge-only mode unbound after ejecting the last drive.
    if !gadget.configs()?.is_empty() {
        debug!("Applying config to USB controller: {controller:?}");
        gadget.set_controller(controller.as_deref())?;
    }
    Ok(())
    };
    if let Err(err) = apply() {
        let cleanup = gadget.delete_config(config_name);
        if let Err(cleanup_error) = cleanup {
            eprintln!("USB cleanup failed: {cleanup_error:#}");
        }
        if !previous.trim().is_empty() {
            gadget.set_controller(Some(previous.trim())).context(format!("USB update failed: {err:#}; rebind failed"))?;
        }
        return Err(err);
    }

    Ok(())
}

fn handle_get_mass_storage_request() -> Result<Vec<ActiveMassStorageDevice>> {
    let gadget = UsbGadget::new(GADGET_ROOT, CONFIGS_NAME)?;
    let function_name = detect_function_name(&gadget)?;
    let mut devices = vec![];
    if gadget.configs()?.get(OsStr::new(CONFIG_NAME)) != Some(&function_name)
        || fs::read_to_string(format!("{GADGET_ROOT}/UDC"))?.trim().is_empty()
    {
        return Ok(devices);
    }

    if let Some(function) = gadget.open_mass_storage_function(&function_name)? {
        for lun in function.luns()? {
            let (file, cdrom, ro) = function.get_lun(lun)?;

            // On Samsung devices, the mass storage gadget function cannot be
            // recreated, so we leave it in an unconfigured state.
            if let Some(file) = file {
                devices.push(ActiveMassStorageDevice { file, cdrom, ro });
            }
        }
    }

    Ok(devices)
}


fn main() -> Result<()> {
    let exe = File::open("/proc/self/exe")?;
    exe.try_lock().context("USB engine busy")?;
    let mut args = std::env::args().skip(1);
    match args.next().as_deref() {
        Some(command) if command.starts_with("image-") => image_cli::run(command, args.collect())?,
        Some("get-functions") => for (k,v) in handle_get_functions_request()? { println!("{k:?} -> {v:?}"); },
        Some("get-mass-storage") => for d in handle_get_mass_storage_request()? {
            let mode = if d.cdrom {"cdrom"} else if d.ro {"disk-ro"} else {"disk-rw"};
            println!("{mode} -> {:?}",d.file);
        },
        Some("set-mass-storage") => {
            tracing_subscriber::fmt().with_writer(std::io::stderr).with_ansi(false).with_max_level(tracing::Level::DEBUG).init();
            anyhow::ensure!(fs::read("/sys/fs/selinux/enforce")?.first()==Some(&b'1'), "SELinux Enforcing required");
            let mut devices = Vec::new();
            while let Some(flag) = args.next() {
                anyhow::ensure!(flag=="-t" && devices.len()<16,"Invalid image arguments");
                let mode = args.next().context("Missing mode")?;
                anyhow::ensure!(matches!(mode.as_str(),"disk-ro"|"disk-rw"|"cdrom") && args.next().as_deref()==Some("-f"),"Invalid mode");
                let path = PathBuf::from(args.next().context("Missing image")?);
                anyhow::ensure!(path.starts_with("/storage/emulated/0") && fs::canonicalize(&path)? == path, "Invalid shared-storage path");
                use std::os::unix::fs::OpenOptionsExt;
                let file = fs::OpenOptions::new().read(true).custom_flags(libc::O_NONBLOCK | libc::O_NOFOLLOW).open(&path).with_context(||format!("Open {path:?}"))?;
                let actual = fs::read_link(format!("/proc/self/fd/{}",file.as_raw_fd()))?;
                anyhow::ensure!(actual.starts_with(Path::new("/storage/emulated/0")) || actual.starts_with(Path::new("/data/media/0")) || actual.starts_with(Path::new("/mnt/user/0/emulated/0")), "Unsupported backing path: {actual:?}");
                anyhow::ensure!(file.metadata()?.is_file() && file.metadata()?.len()>0,"Expected nonempty image");
                devices.push(MassStorageDevice {fd:file.into(),cdrom:mode=="cdrom",ro:mode!="disk-rw"});
            }
            handle_set_mass_storage_request(&SetMassStorageRequest{devices})?;
        }
        _ => bail!("Unknown PocketUSB operation"),
    }
    Ok(())
}
