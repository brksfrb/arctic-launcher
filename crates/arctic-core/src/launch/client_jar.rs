//! An unsigned twin of a signed client jar, for the class path.
//!
//! From 26.1 Mojang signs the client jar: its manifest lists a SHA-384 digest for each of its
//! ~30 000 files (a 4.7 MB manifest, and a 4.7 MB signature file beside it). Java checks a
//! signed jar on the class path as it reads it: it parses those files when the jar is first
//! opened and hashes every class the game loads from it. On 26.2 with the Arctic Client that is
//! about 200 ms of the start, before the window opens. The launcher already checks the jar
//! against Mojang's SHA-1 before every start, so the class path gets a copy with the signature
//! files left out and the manifest cut to its main section; the jar Mojang shipped stays where
//! it is, untouched, for everything else (the file check, repairs, the language files).
//!
//! Entries are copied as they are stored (not unpacked and packed again), so the copy takes a
//! moment once per version. A copy that no longer matches its source (the game updated or
//! repaired the jar) or itself (cut off, changed) is made again; when it can't be made, the
//! signed jar is used as before.

use std::fs;
use std::io::{Read, Write};
use std::path::{Path, PathBuf};

/// Beside the client jar: `versions/<id>/unsigned/<id>.jar` (the same file name, which some
/// loaders read the version from).
const DIR: &str = "unsigned";
/// What the copy was made from, and the copy itself: `size|modified` of each, one per line.
const STAMP_SUFFIX: &str = ".from";
const MANIFEST: &str = "META-INF/MANIFEST.MF";

/// The jar to put on the class path in place of `jar`: its unsigned copy when `jar` is signed,
/// else `jar` itself.
pub(super) fn for_classpath(jar: &Path) -> PathBuf {
    let Some(name) = jar.file_name() else {
        return jar.to_path_buf();
    };
    let Some(dir) = jar.parent().map(|p| p.join(DIR)) else {
        return jar.to_path_buf();
    };
    let copy = dir.join(name);
    let stamp_path = dir.join(format!("{}{STAMP_SUFFIX}", name.to_string_lossy()));
    let Some(source) = stamp(jar) else {
        return jar.to_path_buf();
    };
    if let Ok(saved) = fs::read_to_string(&stamp_path)
        && let Some((from, made)) = saved.split_once('\n')
        && from == source
        && stamp(&copy).is_some_and(|now| now == made.trim_end())
    {
        return copy;
    }
    match make(jar, &dir, &copy) {
        Ok(false) => {
            // Not signed: nothing to gain. A copy left from an earlier jar is not needed.
            let _ = fs::remove_file(&copy);
            let _ = fs::remove_file(&stamp_path);
            jar.to_path_buf()
        }
        Ok(true) => match stamp(&copy) {
            Some(made) if fs::write(&stamp_path, format!("{source}\n{made}")).is_ok() => {
                log::info!("class path: unsigned copy of {}", jar.display());
                copy
            }
            _ => jar.to_path_buf(),
        },
        Err(e) => {
            log::info!(
                "class path: no unsigned copy of {} ({e}); using it as it is",
                jar.display()
            );
            jar.to_path_buf()
        }
    }
}

/// `size|modified (ns)` of a file, if it is there.
fn stamp(path: &Path) -> Option<String> {
    let meta = fs::metadata(path).ok().filter(fs::Metadata::is_file)?;
    let modified = meta
        .modified()
        .ok()
        .and_then(|t| t.duration_since(std::time::UNIX_EPOCH).ok())
        .map_or(0, |d| d.as_nanos());
    Some(format!("{}|{modified}", meta.len()))
}

/// A signature file of a signed jar (what makes Java check it).
fn is_signature(name: &str) -> bool {
    let Some(file) = name.strip_prefix("META-INF/") else {
        return false;
    };
    if file.contains('/') {
        return false;
    }
    let upper = file.to_ascii_uppercase();
    [".SF", ".RSA", ".DSA", ".EC"]
        .iter()
        .any(|ext| upper.ends_with(ext))
}

/// The manifest's main section (up to the first empty line), without the per-file digests.
fn main_section(manifest: &[u8]) -> Vec<u8> {
    let text = String::from_utf8_lossy(manifest);
    let mut out = String::new();
    for line in text.split_inclusive('\n') {
        if line.trim_end_matches(['\r', '\n']).is_empty() {
            break;
        }
        out.push_str(line);
    }
    if !out.ends_with('\n') {
        out.push_str("\r\n");
    }
    out.push_str("\r\n");
    out.into_bytes()
}

/// Write the unsigned copy of `jar` to `copy`. `Ok(false)`: `jar` isn't signed (nothing written).
fn make(jar: &Path, dir: &Path, copy: &Path) -> std::io::Result<bool> {
    let mut archive = zip::ZipArchive::new(fs::File::open(jar)?).map_err(std::io::Error::other)?;
    if !archive.file_names().any(is_signature) {
        return Ok(false);
    }
    fs::create_dir_all(dir)?;
    // A name of its own: another launch of the same version may be making one too.
    let temp = dir.join(format!(
        ".{}.{}.tmp",
        copy.file_name().unwrap_or_default().to_string_lossy(),
        std::process::id()
    ));
    let result = (|| -> std::io::Result<()> {
        let mut out = zip::ZipWriter::new(std::io::BufWriter::new(fs::File::create(&temp)?));
        for i in 0..archive.len() {
            let name = archive.name_for_index(i).unwrap_or_default().to_owned();
            if is_signature(&name) {
                continue;
            }
            if name == MANIFEST {
                let mut bytes = Vec::new();
                archive
                    .by_index(i)
                    .map_err(std::io::Error::other)?
                    .read_to_end(&mut bytes)?;
                let options = zip::write::SimpleFileOptions::default()
                    .compression_method(zip::CompressionMethod::Deflated);
                out.start_file(MANIFEST, options)
                    .map_err(std::io::Error::other)?;
                out.write_all(&main_section(&bytes))?;
                continue;
            }
            let entry = archive.by_index_raw(i).map_err(std::io::Error::other)?;
            out.raw_copy_file(entry).map_err(std::io::Error::other)?;
        }
        out.finish()
            .map_err(std::io::Error::other)?
            .into_inner()
            .map_err(std::io::IntoInnerError::into_error)?
            .sync_all()
    })();
    if let Err(e) = result.and_then(|()| fs::rename(&temp, copy)) {
        let _ = fs::remove_file(&temp);
        return Err(e);
    }
    Ok(true)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn write_jar(path: &Path, entries: &[(&str, &[u8])]) {
        let mut zip = zip::ZipWriter::new(fs::File::create(path).unwrap());
        for (name, bytes) in entries {
            zip.start_file(*name, zip::write::SimpleFileOptions::default())
                .unwrap();
            zip.write_all(bytes).unwrap();
        }
        zip.finish().unwrap();
    }

    fn names(path: &Path) -> Vec<String> {
        let archive = zip::ZipArchive::new(fs::File::open(path).unwrap()).unwrap();
        archive.file_names().map(str::to_owned).collect()
    }

    fn read(path: &Path, name: &str) -> Vec<u8> {
        let mut archive = zip::ZipArchive::new(fs::File::open(path).unwrap()).unwrap();
        let mut bytes = Vec::new();
        archive
            .by_name(name)
            .unwrap()
            .read_to_end(&mut bytes)
            .unwrap();
        bytes
    }

    const MANIFEST_TEXT: &[u8] = b"Manifest-Version: 1.0\r\nMain-Class: net.minecraft.client.Main\r\n\r\nName: a/B.class\r\nSHA-384-Digest: xyz\r\n\r\n";

    fn signed(dir: &Path) -> PathBuf {
        let jar = dir.join("26.2.jar");
        write_jar(
            &jar,
            &[
                (MANIFEST, MANIFEST_TEXT),
                ("META-INF/MOJANGCS.SF", b"sig"),
                ("META-INF/MOJANGCS.RSA", b"cert"),
                ("META-INF/LICENSE", b"license"),
                ("a/B.class", b"\xca\xfe\xba\xbe class"),
                ("assets/x.json", b"{}"),
            ],
        );
        jar
    }

    #[test]
    fn a_signed_jar_gets_an_unsigned_copy_with_everything_else() {
        let dir = tempfile::tempdir().unwrap();
        let jar = signed(dir.path());
        let before = fs::read(&jar).unwrap();
        let copy = for_classpath(&jar);
        assert_eq!(copy, dir.path().join("unsigned").join("26.2.jar"));
        assert_eq!(
            names(&copy),
            [MANIFEST, "META-INF/LICENSE", "a/B.class", "assets/x.json"]
        );
        assert_eq!(read(&copy, "a/B.class"), b"\xca\xfe\xba\xbe class");
        assert_eq!(
            read(&copy, MANIFEST),
            b"Manifest-Version: 1.0\r\nMain-Class: net.minecraft.client.Main\r\n\r\n"
        );
        // The jar Mojang shipped is left as it was.
        assert_eq!(fs::read(&jar).unwrap(), before);
        // Made once: the next start uses the same copy.
        let made = fs::metadata(&copy).unwrap().modified().unwrap();
        assert_eq!(for_classpath(&jar), copy);
        assert_eq!(fs::metadata(&copy).unwrap().modified().unwrap(), made);
    }

    #[test]
    fn an_unsigned_jar_is_used_as_it_is() {
        let dir = tempfile::tempdir().unwrap();
        let jar = dir.path().join("1.21.11.jar");
        write_jar(
            &jar,
            &[
                (MANIFEST, b"Manifest-Version: 1.0\r\n\r\n"),
                ("a/B.class", b"x"),
            ],
        );
        assert_eq!(for_classpath(&jar), jar);
        assert!(!dir.path().join("unsigned").join("1.21.11.jar").exists());
    }

    #[test]
    fn a_changed_jar_or_copy_is_copied_again() {
        let dir = tempfile::tempdir().unwrap();
        let jar = signed(dir.path());
        let copy = for_classpath(&jar);
        // The copy was cut off (or changed by something else): made again.
        fs::write(&copy, b"cut").unwrap();
        assert_eq!(for_classpath(&jar), copy);
        assert_eq!(read(&copy, "assets/x.json"), b"{}");
        // The source jar changed (an update or a repair): made again from it.
        write_jar(
            &jar,
            &[
                (MANIFEST, MANIFEST_TEXT),
                ("META-INF/MOJANGCS.SF", b"sig"),
                ("assets/x.json", b"{\"new\":1}"),
            ],
        );
        assert_eq!(for_classpath(&jar), copy);
        assert_eq!(read(&copy, "assets/x.json"), b"{\"new\":1}");
        // Now unsigned: the copy is removed and the jar used as it is.
        write_jar(&jar, &[(MANIFEST, MANIFEST_TEXT), ("assets/x.json", b"{}")]);
        assert_eq!(for_classpath(&jar), jar);
        assert!(!copy.exists());
    }

    #[test]
    fn a_jar_that_cannot_be_read_is_used_as_it_is() {
        let dir = tempfile::tempdir().unwrap();
        let jar = dir.path().join("broken.jar");
        fs::write(&jar, b"not a zip").unwrap();
        assert_eq!(for_classpath(&jar), jar);
        let missing = dir.path().join("missing.jar");
        assert_eq!(for_classpath(&missing), missing);
    }

    #[test]
    fn only_top_level_signature_files_count() {
        assert!(is_signature("META-INF/MOJANGCS.SF"));
        assert!(is_signature("META-INF/mojangcs.rsa"));
        assert!(is_signature("META-INF/X.EC"));
        assert!(!is_signature("META-INF/MANIFEST.MF"));
        assert!(!is_signature("META-INF/versions/9/A.SF"));
        assert!(!is_signature("a/B.SF"));
    }

    #[test]
    fn the_main_section_is_kept_with_either_line_ending() {
        assert_eq!(
            main_section(b"Manifest-Version: 1.0\nMain-Class: M\n\nName: x\nSHA: y\n"),
            b"Manifest-Version: 1.0\nMain-Class: M\n\r\n"
        );
        assert_eq!(
            main_section(b"Manifest-Version: 1.0\r\n"),
            b"Manifest-Version: 1.0\r\n\r\n"
        );
    }
}
