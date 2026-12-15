//! Startup-only fallback for Windows x64 when all hardware GL attempts fail.

use std::io::{self, Read, Seek, Write};
use std::path::Path;

use sevenz_rust2::{ArchiveReader, Password};
use sha2::{Digest, Sha256};

#[cfg(all(windows, target_arch = "x86_64"))]
const URL: &str = "https://github.com/pal1000/mesa-dist-win/releases/download/26.3.1/mesa3d-26.3.1-release-msvc.7z";
const ARCHIVE_SIZE: u64 = 66_270_373;
const ARCHIVE_SHA256: &str = "64e84cf13d67dd354640bf443ed0445e6a83afd06a5729f0750b3744d633b3f1";

// Publish the dependency first, so the OpenGL entry point is only visible with both DLLs ready.
// Deleting opengl32.dll and libgallium_wgl.dll next to the exe restores hardware GL.
const DLLS: [(&str, &str, u64); 2] = [
    ("x64/libgallium_wgl.dll", "libgallium_wgl.dll", 61_728_256),
    ("x64/opengl32.dll", "opengl32.dll", 139_264),
];

fn should_install(all_steps_failed: bool, dlls_present: bool, already_tried: bool) -> bool {
    all_steps_failed && !dlls_present && !already_tried
}

fn verify_copy(
    input: impl Read,
    mut output: impl Write,
    expected_size: u64,
    expected_hash: &str,
) -> io::Result<()> {
    let mut input = input.take(expected_size.saturating_add(1));
    let mut hash = Sha256::new();
    let mut size = 0;
    let mut buffer = [0; 32 * 1024];
    loop {
        let read = input.read(&mut buffer)?;
        if read == 0 {
            break;
        }
        let bytes = &buffer[..read];
        output.write_all(bytes)?;
        hash.update(bytes);
        size += read as u64;
    }
    if size != expected_size
        || hash
            .finalize()
            .iter()
            .map(|b| format!("{b:02x}"))
            .collect::<String>()
            != expected_hash
    {
        return Err(io::Error::other("archive size or SHA-256 did not match")); // i18n-ignore
    }
    Ok(())
}

fn install(archive: &mut std::fs::File, dir: &Path) -> io::Result<()> {
    archive.rewind()?;
    let mut reader = ArchiveReader::new(archive, Password::empty()).map_err(io::Error::other)?;
    // The pinned solid archive uses LZMA, LZMA2 and BCJ2. Walk it once and write only the DLLs.
    reader.set_thread_count(1);
    let mut staged = [None, None];
    reader
        .for_each_entries(|entry, input| {
            if let Some(index) = DLLS.iter().position(|&(path, _, _)| entry.name() == path) {
                let (_, name, size) = DLLS[index];
                if entry.size() != size || entry.is_directory() || staged[index].is_some() {
                    return Err(io::Error::other("unexpected DLL entry").into()); // i18n-ignore
                }
                let mut part = tempfile::Builder::new()
                    .prefix(name)
                    .suffix(".part")
                    .tempfile_in(dir)?;
                if io::copy(input, &mut part)? != size {
                    return Err(io::Error::other("incomplete DLL entry").into()); // i18n-ignore
                }
                part.as_file().sync_all()?;
                staged[index] = Some(part);
            }
            Ok(true)
        })
        .map_err(io::Error::other)?;

    let [Some(gallium), Some(opengl)] = staged else {
        return Err(io::Error::other(
            "required DLLs were missing from the archive", // i18n-ignore
        ));
    };
    let gallium_path = dir.join(DLLS[0].1);
    gallium.persist_noclobber(&gallium_path)?;
    if let Err(error) = opengl.persist_noclobber(dir.join(DLLS[1].1)) {
        std::fs::remove_file(gallium_path)?;
        return Err(error.into());
    }
    Ok(())
}

#[cfg(all(windows, target_arch = "x86_64"))]
pub fn install_and_relaunch(all_steps_failed: bool) -> Result<(), String> {
    use std::process::Command;

    const TRIED: &str = "ARCTIC_SOFTWARE_GL_TRIED";
    let exe = std::env::current_exe().map_err(|e| e.to_string())?;
    let dir = exe.parent().ok_or("launcher directory is unavailable")?; // i18n-ignore
    let dlls_present = DLLS.iter().any(|&(_, name, _)| dir.join(name).exists());
    let already_tried = std::env::var(TRIED).as_deref() == Ok("1");
    if !should_install(all_steps_failed, dlls_present, already_tried) {
        return Err(if dlls_present {
            "renderer DLLs are already present beside the launcher" // i18n-ignore
        } else if already_tried {
            "the launcher already attempted the software renderer" // i18n-ignore
        } else {
            "the window event loop failed before all graphics attempts could run" // i18n-ignore
        }
        .into());
    }

    log::info!("installing the software OpenGL renderer");
    {
        let mut archive = tempfile::tempfile_in(dir).map_err(|e| format!("temporary file: {e}"))?; // i18n-ignore
        let mut response = arctic_core::net::agent()
            .get(URL)
            .call()
            .map_err(|e| format!("download failed: {e}"))?; // i18n-ignore
        verify_copy(
            response.body_mut().as_reader(),
            &mut archive,
            ARCHIVE_SIZE,
            ARCHIVE_SHA256,
        )
        .map_err(|e| format!("download verification failed: {e}"))?; // i18n-ignore
        install(&mut archive, dir).map_err(|e| format!("DLL installation failed: {e}"))?; // i18n-ignore
    }
    // Use the updater's takeover flag since the current process still owns the listener.
    Command::new(exe)
        .arg(crate::single_instance::REPLACE_FLAG)
        .args(std::env::args_os().skip(1))
        .env(TRIED, "1")
        .spawn()
        .map_err(|e| format!("renderer installed but relaunch failed: {e}"))?; // i18n-ignore
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn install_decision() {
        for failed in [false, true] {
            for present in [false, true] {
                for tried in [false, true] {
                    assert_eq!(
                        should_install(failed, present, tried),
                        (failed, present, tried) == (true, false, false)
                    );
                }
            }
        }
    }

    #[test]
    fn verification_checks_size_and_hash() {
        let sample = &b"abc"[..];
        let hash = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad";
        let mut output = Vec::new();
        verify_copy(sample, &mut output, 3, hash).unwrap();
        assert_eq!(output, sample);
        assert!(verify_copy(sample, io::sink(), 2, hash).is_err());
        assert!(verify_copy(sample, io::sink(), 4, hash).is_err());
        assert!(verify_copy(sample, io::sink(), 3, ARCHIVE_SHA256).is_err());
    }

    #[test]
    fn only_x64_renderer_dlls_are_selected() {
        assert_eq!(
            DLLS.map(|(entry, _, _)| entry),
            ["x64/libgallium_wgl.dll", "x64/opengl32.dll"]
        );
    }

    #[test]
    #[ignore = "requires the pinned Mesa archive"]
    fn extracts_pinned_mesa_archive() {
        let work = Path::new("/home/claude/work-tmp");
        let Ok(input) = std::fs::File::open(work.join("mesa/m.7z")) else {
            return;
        };
        let dir = tempfile::tempdir_in(work).unwrap();
        let mut archive = tempfile::tempfile_in(dir.path()).unwrap();
        verify_copy(input, &mut archive, ARCHIVE_SIZE, ARCHIVE_SHA256).unwrap();
        install(&mut archive, dir.path()).unwrap();
        assert_eq!(std::fs::read_dir(dir.path()).unwrap().count(), DLLS.len());
        for (_, name, size) in DLLS {
            assert_eq!(
                std::fs::metadata(dir.path().join(name)).unwrap().len(),
                size
            );
        }
    }
}
