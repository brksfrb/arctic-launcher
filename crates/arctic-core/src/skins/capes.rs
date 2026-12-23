//! Capes you made yourself, kept so you can switch between them: each image is
//! saved once in the profile's `capes` folder, named by the hash the cosmetics
//! server knows it by (`texture_hash`).

use std::path::{Path, PathBuf};

use crate::{Error, Result};

const DIR: &str = "capes";

/// The folder of a profile's own capes.
pub fn dir(profile_root: &Path) -> PathBuf {
    profile_root.join(DIR)
}

/// Keep `png`; returns its hash. Saving the same image again changes nothing.
pub fn save(dir: &Path, png: &[u8]) -> Result<String> {
    let hash = crate::cosmetics::texture_hash(png);
    let path = dir.join(format!("{hash}.png"));
    if !path.is_file() {
        std::fs::create_dir_all(dir).map_err(|e| Error::io(dir, e))?;
        std::fs::write(&path, png).map_err(|e| Error::io(&path, e))?;
    }
    Ok(hash)
}

/// The capes kept, newest first.
pub fn list(dir: &Path) -> Vec<String> {
    let Ok(entries) = std::fs::read_dir(dir) else {
        return Vec::new();
    };
    let mut found: Vec<(std::time::SystemTime, String)> = entries
        .flatten()
        .filter_map(|e| {
            let name = e.file_name().into_string().ok()?;
            let hash = name.strip_suffix(".png")?;
            let modified = e.metadata().and_then(|m| m.modified()).ok()?;
            is_hash(hash).then(|| (modified, hash.to_owned()))
        })
        .collect();
    found.sort_by_key(|a| std::cmp::Reverse(a.0));
    found.into_iter().map(|(_, hash)| hash).collect()
}

/// Whether `hash` is a texture hash (40 hex digits): the only names kept in the folder.
pub fn is_hash(hash: &str) -> bool {
    hash.len() == 40 && hash.bytes().all(|b| b.is_ascii_hexdigit())
}

/// One kept cape's image. (Hashes can come from the server: anything else is refused.)
pub fn read(dir: &Path, hash: &str) -> Result<Vec<u8>> {
    if !is_hash(hash) {
        return Err(Error::io(
            dir,
            std::io::Error::new(std::io::ErrorKind::InvalidInput, "not a cape hash"),
        ));
    }
    let path = dir.join(format!("{hash}.png"));
    std::fs::read(&path).map_err(|e| Error::io(&path, e))
}

/// The kept capes for the in-game Cosmetics menu: `[{"hash": "...", "png": "<base64>"}, ...]`, newest first.
pub fn for_game(dir: &Path) -> Result<String> {
    use base64::Engine as _;
    let mut out = Vec::new();
    for hash in list(dir).into_iter().take(32) {
        if let Ok(bytes) = read(dir, &hash) {
            out.push(serde_json::json!({
                "hash": hash,
                "png": base64::engine::general_purpose::STANDARD.encode(&bytes),
            }));
        }
    }
    serde_json::to_string(&out).map_err(|e| Error::Other(e.to_string()))
}

/// Forget one (what's worn stays worn).
pub fn remove(dir: &Path, hash: &str) -> Result<()> {
    if !is_hash(hash) {
        return Ok(());
    }
    let path = dir.join(format!("{hash}.png"));
    match std::fs::remove_file(&path) {
        Err(e) if e.kind() != std::io::ErrorKind::NotFound => Err(Error::io(&path, e)),
        _ => Ok(()),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn capes_are_kept_once_newest_first_and_removed() {
        let tmp = tempfile::tempdir().unwrap();
        let dir = dir(tmp.path());
        assert!(list(&dir).is_empty());
        let first = save(&dir, b"first cape").unwrap();
        std::thread::sleep(std::time::Duration::from_millis(20));
        let second = save(&dir, b"second cape").unwrap();
        assert_eq!(save(&dir, b"first cape").unwrap(), first);
        assert_eq!(list(&dir), vec![second.clone(), first.clone()]);
        assert_eq!(read(&dir, &first).unwrap(), b"first cape");
        // Other files in the folder are no capes.
        std::fs::write(dir.join("notes.txt"), "x").unwrap();
        remove(&dir, &second).unwrap();
        remove(&dir, &second).unwrap();
        assert_eq!(list(&dir), vec![first]);
    }

    #[test]
    fn only_texture_hashes_are_read_or_removed() {
        let tmp = tempfile::tempdir().unwrap();
        let dir = dir(tmp.path());
        let outside = tmp.path().join("secret.png");
        std::fs::write(&outside, "x").unwrap();
        std::fs::create_dir_all(&dir).unwrap();
        for bad in ["../secret", "", "abc", &"g".repeat(40), &"a".repeat(41)] {
            assert!(read(&dir, bad).is_err(), "{bad}");
            remove(&dir, bad).unwrap();
        }
        assert!(outside.is_file());
        assert!(is_hash(&"aF09".repeat(10)));
    }
}
