//! Test-only wing-art override. Personal builds made with `ARCTIC_TEXTURE_OVERRIDE_ZIP` carry a zip
//! of `<old SHA-1>.png` files; they are unpacked into the data folder and the game gets
//! `-Darctic.texture.override=<folder>`, so the mod shows them instead of downloading the texture
//! with that hash. Release builds (no zip, `PERSONAL_BUILD` false) contain none of this.

use crate::storage::DataDirs;

/// The JVM flag, after unpacking the override if it is missing or out of date.
pub fn jvm_flag(dirs: &DataDirs) -> Option<String> {
    if !crate::update::is_personal_build() {
        return None;
    }
    imp(dirs)
}

#[cfg(not(texture_override))]
fn imp(_dirs: &DataDirs) -> Option<String> {
    None
}

#[cfg(texture_override)]
fn imp(dirs: &DataDirs) -> Option<String> {
    static ZIP: &[u8] = include_bytes!(env!("ARCTIC_TEXTURE_OVERRIDE_PATH"));
    let dir = dirs.root().join("texture-override");
    match extract(ZIP, &dir) {
        Ok(()) => Some(format!("-Darctic.texture.override={}", dir.display())),
        Err(e) => {
            log::warn!("texture override not unpacked: {e}");
            None
        }
    }
}

/// Unpacks `zip` into `dir` unless `dir/.stamp` already names these exact bytes.
#[cfg_attr(not(texture_override), allow(dead_code))]
fn extract(zip: &[u8], dir: &std::path::Path) -> std::io::Result<()> {
    use sha1::Digest;
    let stamp = hex::encode(sha1::Sha1::digest(zip));
    let stamp_file = dir.join(".stamp");
    if std::fs::read_to_string(&stamp_file).is_ok_and(|s| s == stamp) {
        return Ok(());
    }
    let _ = std::fs::remove_dir_all(dir);
    std::fs::create_dir_all(dir)?;
    let mut archive =
        zip::ZipArchive::new(std::io::Cursor::new(zip)).map_err(std::io::Error::other)?;
    for i in 0..archive.len() {
        let mut entry = archive.by_index(i).map_err(std::io::Error::other)?;
        let name = entry.name().to_owned();
        // Only flat `<40 hex>.png` names: nothing can land outside the folder.
        let ok = name.len() == 44
            && name.ends_with(".png")
            && name[..40].bytes().all(|b| b.is_ascii_hexdigit());
        if !ok {
            continue;
        }
        let mut out = std::fs::File::create(dir.join(&name))?;
        std::io::copy(&mut entry, &mut out)?;
    }
    std::fs::write(stamp_file, stamp)
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::io::Write;

    fn zip_of(files: &[(&str, &[u8])]) -> Vec<u8> {
        let mut w = zip::ZipWriter::new(std::io::Cursor::new(Vec::new()));
        for (n, b) in files {
            w.start_file(*n, zip::write::SimpleFileOptions::default())
                .unwrap();
            w.write_all(b).unwrap();
        }
        w.finish().unwrap().into_inner()
    }

    #[test]
    fn extracts_once_and_refreshes_when_stale() {
        let name = format!("{}.png", "ab".repeat(20));
        let dir = tempfile::tempdir().unwrap();
        let out = dir.path().join("o");
        let a = zip_of(&[(&name, b"one"), ("../evil.png", b"x")]);
        extract(&a, &out).unwrap();
        assert_eq!(std::fs::read(out.join(&name)).unwrap(), b"one");
        assert!(!dir.path().join("evil.png").exists());
        let b = zip_of(&[(&name, b"two")]);
        extract(&b, &out).unwrap();
        assert_eq!(std::fs::read(out.join(&name)).unwrap(), b"two");
    }

    #[test]
    fn release_builds_add_no_flag() {
        assert!(!crate::update::is_personal_build());
        assert!(jvm_flag(&DataDirs::new("/nonexistent")).is_none());
    }
}
