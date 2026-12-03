use std::{
    fs::{self, File, OpenOptions},
    io::{self, IoSliceMut, Write},
    os::unix::{
        fs::{MetadataExt, OpenOptionsExt},
        net::UnixListener,
    },
    path::{Path, PathBuf},
    time::Duration,
};

use anyhow::{Context, Result, ensure};
use pocketusb_engine::windows_media::{Event, build, inspect, write_raw};
use rustix::net::{RecvAncillaryBuffer, RecvAncillaryMessage, RecvFlags, recvmsg};

fn main() -> Result<()> {
    let args: Vec<_> = std::env::args_os().skip(1).collect();
    match args.as_slice() {
        [flag, file] if flag == "--inspect" => {
            println!("{}", inspect(File::open(file)?)?);
            return Ok(());
        }
        [flag, socket, parent] if flag == "--inspect-socket" => {
            watch_parent(parent)?;
            println!("{}", inspect(receive_iso(Path::new(socket))?)?);
            return Ok(());
        }
        _ => {}
    }
    let raw = args.first().is_some_and(|arg| arg == "--raw");
    let (source, output, scratch, gib) = match &args[usize::from(raw)..] {
        [iso, output, scratch, gib] => (File::open(iso)?, output, scratch, gib),
        [flag, socket, output, scratch, gib, parent] if flag == "--socket" => {
            watch_parent(parent)?;
            (receive_iso(Path::new(socket))?, output, scratch, gib)
        }
        _ => anyhow::bail!(
            "Usage: pocketusb-windows [--raw] SOURCE NEW-IMG SCRATCH SIZE-GIB (0 for auto)"
        ),
    };
    let output = PathBuf::from(output);
    let parent = output
        .parent()
        .filter(|p| !p.as_os_str().is_empty())
        .unwrap_or(Path::new("."));
    let scratch = Path::new(scratch);
    ensure!(scratch.is_dir(), "WINDOWS_INVALID_SCRATCH");
    let gib = gib.to_string_lossy().parse::<u64>()?;
    let image = OpenOptions::new()
        .read(true)
        .write(true)
        .create_new(true)
        .custom_flags(libc::O_NOFOLLOW)
        .open(&output)
        .context("WINDOWS_CREATE_IMG")?;
    let result = if raw {
        write_raw(source, image, &mut print_event, &mut |bytes| {
            check_space(parent, scratch, bytes, 0)
        })
    } else {
        build(
            source,
            image,
            parent,
            scratch,
            gib,
            &mut print_event,
            &mut check_space,
        )
    };
    if result.is_err() {
        let _ = fs::remove_file(output);
    }
    result
}

fn watch_parent(parent: &std::ffi::OsStr) -> Result<()> {
    #[cfg(target_os = "android")]
    {
        let expected = parent.to_string_lossy().parse::<i32>()?;
        let configured = unsafe { libc::prctl(libc::PR_SET_PDEATHSIG, libc::SIGKILL, 0, 0, 0) };
        ensure!(configured == 0 && unsafe { libc::getppid() } == expected, "WINDOWS_PARENT_EXITED");
    }
    #[cfg(not(target_os = "android"))]
    let _ = parent;
    Ok(())
}

fn receive_iso(socket: &Path) -> Result<File> {
    let listener = UnixListener::bind(socket).context("WINDOWS_ISO_SOCKET")?;
    listener.set_nonblocking(true)?;
    println!("FD");
    io::stdout().flush()?;
    let deadline = std::time::Instant::now() + Duration::from_secs(30);
    let stream = loop {
        match listener.accept() {
            Ok((stream, _)) => break stream,
            Err(error)
                if error.kind() == io::ErrorKind::WouldBlock
                    && std::time::Instant::now() < deadline =>
            {
                std::thread::sleep(Duration::from_millis(20));
            }
            Err(error) => return Err(error).context("WINDOWS_ISO_SOCKET"),
        }
    };
    fs::remove_file(socket)?;
    stream.set_read_timeout(Some(Duration::from_secs(30)))?;
    let mut buffer = [0u8; 1];
    let mut control = [std::mem::MaybeUninit::uninit(); rustix::cmsg_space!(ScmRights(1))];
    let mut ancillary = RecvAncillaryBuffer::new(&mut control);
    let message = recvmsg(
        &stream,
        &mut [IoSliceMut::new(&mut buffer)],
        &mut ancillary,
        RecvFlags::CMSG_CLOEXEC,
    )?;
    ensure!(
        message.bytes == 1 && buffer[0] == 1,
        "WINDOWS_ISO_DESCRIPTOR"
    );
    let descriptor = ancillary
        .drain()
        .find_map(|message| match message {
            RecvAncillaryMessage::ScmRights(mut fds) => fds.next(),
            _ => None,
        })
        .context("WINDOWS_ISO_DESCRIPTOR")?;
    Ok(descriptor.into())
}

fn print_event(event: Event) {
    // A closed pipe merely means the activity stopped reading; the service
    // owns cancellation and Android terminates the child if its parent dies.
    let mut out = io::stdout().lock();
    let _ = match event {
        Event::Stage(name) => writeln!(out, "STAGE {name}"),
        Event::Source(format) => writeln!(out, "SOURCE {format}"),
        Event::Boot(origin) => writeln!(out, "BOOT {origin}"),
        Event::Progress(done, total) => writeln!(out, "PROGRESS {done} {total}"),
        Event::Space { image, temporary } => writeln!(out, "SPACE {image} {temporary}"),
    };
    let _ = out.flush();
}

fn check_space(image_dir: &Path, scratch: &Path, image: u64, temporary: u64) -> Result<()> {
    let available = |path| -> Result<u64> {
        let usage = rustix::fs::statvfs(path)?;
        Ok(usage.f_frsize.saturating_mul(usage.f_bavail))
    };
    // Android's emulated shared storage and /data can expose the same free
    // blocks through separate mounts.
    let shared = cfg!(target_os = "android")
        || fs::metadata(image_dir)?.dev() == fs::metadata(scratch)?.dev();
    let required = if shared { image + temporary } else { image };
    ensure!(
        available(image_dir)? >= required && (temporary == 0 || available(scratch)? >= temporary),
        "WINDOWS_NO_SPACE: {required} {temporary}"
    );
    Ok(())
}
