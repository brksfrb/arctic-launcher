//! Software OpenGL (Mesa3D `llvmpipe`) fallback for older GPUs that lack OpenGL 3.2+
//! (Minecraft 1.17–26.4 crash with GLFW 65542 / 65543).
//!
//! On Windows x64, downloads `pal1000/mesa-dist-win` once into `<cache>/mesa/<version>/`,
//! extracts `opengl32.dll` + `libgallium_wgl.dll`, and injects them per-instance via
//! `-Dorg.lwjgl.opengl.libname` + `PATH` + `GALLIUM_DRIVER=llvmpipe` without touching the
//! shared Java runtime folder. On Linux, sets `LIBGL_ALWAYS_SOFTWARE=1` + `GALLIUM_DRIVER=llvmpipe`.

#[cfg(windows)]
use std::fs;
use std::path::{Path, PathBuf};

#[cfg(windows)]
use crate::error::IoContext;
use crate::storage::DataDirs;
#[cfg(windows)]
use crate::{Error, ProgressInfo};
use crate::{Progress, Result};

const MESA_VERSION: &str = "26.3.3";
#[cfg(windows)]
const MESA_ARCHIVE_URL: &str =
    "https://github.com/pal1000/mesa-dist-win/releases/download/26.3.3/mesa3d-26.3.3-release-msvc.7z";
#[cfg(windows)]
const MESA_ARCHIVE_SIZE: u64 = 66_311_245;

/// Ensure Mesa3D software OpenGL libraries are ready in `<cache>/mesa/<version>/` (Windows)
/// or return a marker directory (Linux, where system Mesa is used via env vars).
pub fn ensure(dirs: &DataDirs, progress: Progress) -> Result<PathBuf> {
    let dir = dirs.cache().join("mesa").join(MESA_VERSION);
    #[cfg(not(windows))]
    {
        let _ = progress;
        return Ok(dir);
    }
    #[cfg(windows)]
    {
        let opengl = dir.join("opengl32.dll");
        let gallium = dir.join("libgallium_wgl.dll");
        if opengl.is_file() && gallium.is_file() {
            return Ok(dir);
        }
        fs::create_dir_all(&dir).at(&dir)?;
        let archive = dir.join(format!("mesa3d-{MESA_VERSION}-release-msvc.7z"));
        if !archive.is_file() {
            let part = dir.join(format!("mesa.part-{}", std::process::id()));
            let _ = fs::remove_file(&part);
            let res = crate::update::download_file_verified(
                MESA_ARCHIVE_URL,
                MESA_ARCHIVE_SIZE,
                "",
                &part,
                "Downloading Software OpenGL (Mesa)",
                progress,
            );
            if let Err(e) = res {
                let _ = fs::remove_file(&part);
                return Err(e);
            }
            fs::rename(&part, &archive).at(&archive)?;
        }
        progress(ProgressInfo::stage("Extracting Software OpenGL (Mesa)"));
        extract_windows_dlls(&archive, &dir)?;
        let _ = fs::remove_file(&archive);
        if !opengl.is_file() || !gallium.is_file() {
            return Err(Error::Other(
                "Could not extract opengl32.dll and libgallium_wgl.dll from Mesa archive.".into(),
            ));
        }
        Ok(dir)
    }
}

#[cfg(windows)]
fn extract_windows_dlls(archive: &Path, dir: &Path) -> Result<()> {
    // Pure-Rust .7z extraction via sevenz-rust2 (works on Windows 7/8/10/11 with no 7-Zip needed).
    let file = fs::File::open(archive).at(archive)?;
    let len = file.metadata().at(archive)?.len();
    let mut reader = sevenz_rust2::ArchiveReader::new(file, sevenz_rust2::Password::empty())
        .map_err(|e| Error::Other(format!("Could not read Mesa .7z archive ({len} B): {e}")))?;
    reader
        .for_each_entries(|entry, reader| {
            let norm = entry.name().replace('\\', "/").to_ascii_lowercase();
            let target_name = if norm == "x64/opengl32.dll" {
                Some("opengl32.dll")
            } else if norm == "x64/libgallium_wgl.dll" {
                Some("libgallium_wgl.dll")
            } else {
                None
            };
            if let Some(name) = target_name {
                let mut out = fs::File::create(dir.join(name))?;
                std::io::copy(reader, &mut out)?;
            } else {
                std::io::copy(reader, &mut std::io::sink())?;
            }
            Ok(true)
        })
        .map_err(|e| Error::Other(format!("Could not extract Mesa DLLs: {e}")))?;
    Ok(())
}

/// JVM flags to load Mesa's `opengl32.dll` directly in LWJGL without touching the shared JRE.
pub fn jvm_flags(mesa_dir: &Path) -> Vec<String> {
    #[cfg(windows)]
    {
        vec![format!(
            "-Dorg.lwjgl.opengl.libname={}",
            mesa_dir.join("opengl32.dll").display()
        )]
    }
    #[cfg(not(windows))]
    {
        let _ = mesa_dir;
        Vec::new()
    }
}

/// Process environment overrides for Mesa `llvmpipe` software OpenGL.
pub fn env(mesa_dir: &Path) -> Vec<(String, String)> {
    let mut vars = vec![
        ("ARCTIC_MESA_DIR".to_owned(), mesa_dir.to_string_lossy().into_owned()),
        ("GALLIUM_DRIVER".to_owned(), "llvmpipe".to_owned()),
        ("MESA_GL_VERSION_OVERRIDE".to_owned(), "4.5".to_owned()),
        ("MESA_GLSL_VERSION_OVERRIDE".to_owned(), "450".to_owned()),
    ];
    #[cfg(windows)]
    {
        let existing = std::env::var("PATH").unwrap_or_default();
        let joined = if existing.is_empty() {
            mesa_dir.display().to_string()
        } else {
            format!("{};{existing}", mesa_dir.display())
        };
        vars.push(("PATH".to_owned(), joined));
    }
    #[cfg(not(windows))]
    {
        let _ = mesa_dir;
        vars.push(("LIBGL_ALWAYS_SOFTWARE".to_owned(), "1".to_owned()));
    }
    vars
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn env_sets_llvmpipe_and_gl_override() {
        let vars = env(Path::new("/tmp/mesa"));
        assert!(vars.iter().any(|(k, v)| k == "GALLIUM_DRIVER" && v == "llvmpipe"));
        assert!(vars.iter().any(|(k, v)| k == "MESA_GL_VERSION_OVERRIDE" && v == "4.5"));
    }
}
