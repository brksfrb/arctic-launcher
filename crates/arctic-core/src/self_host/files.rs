//! The file manager's view of a server's folder. Nothing outside the folder can be reached: names
//! are checked first, and what they lead to is resolved (links included) and compared afterwards.

use std::fs;
use std::io::Read;
use std::path::{Path, PathBuf};

use serde::Serialize;

use crate::error::IoContext;
use crate::{Error, Result};

/// The largest file the editor opens and saves.
pub const MAX_TEXT_BYTES: u64 = 2 * 1024 * 1024;
pub const MAX_FILE_BYTES: u64 = 4 * 1024 * 1024 * 1024;
/// An upload until it is whole.
const PART: &str = ".upload-";
/// The launcher's own record of the server, at the top of its folder.
const OWN: [&str; 2] = ["server.json", "server.json.bak"];
const TEXT: &[&str] = &[
    "yml",
    "yaml",
    "toml",
    "json",
    "json5",
    "properties",
    "txt",
    "log",
    "cfg",
    "conf",
    "ini",
    "md",
    "csv",
    "xml",
    "sk",
    "lang",
    "mcmeta",
    "mcfunction",
    "sh",
    "bat",
];

#[derive(Debug, Clone, Copy, PartialEq, Eq, PartialOrd, Ord, Serialize)]
#[serde(rename_all = "lowercase")]
pub enum Kind {
    Folder,
    File,
    /// A link that leads out of the server's folder, or nowhere.
    Link,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
pub struct Entry {
    pub name: String,
    pub kind: Kind,
    pub size: u64,
    /// Unix seconds.
    pub modified: u64,
    /// The editor can open it.
    pub text: bool,
}

fn bad_path() -> Error {
    Error::Other("That path can't be used.".into())
}

fn missing() -> Error {
    Error::Other("That file or folder no longer exists.".into())
}

/// Windows opens a device for these, in any folder and with any extension.
fn is_device(name: &str) -> bool {
    let stem = name.split('.').next().unwrap_or_default().trim_end();
    let stem = stem.to_ascii_uppercase();
    matches!(stem.as_str(), "CON" | "PRN" | "AUX" | "NUL")
        || (stem.len() == 4
            && (stem.starts_with("COM") || stem.starts_with("LPT"))
            && stem.ends_with(|c: char| c.is_ascii_digit()))
}

/// The names in a path like `plugins/Essentials/config.yml` (empty: the server's folder itself).
fn parts(path: &str) -> Result<Vec<&str>> {
    if path.is_empty() {
        return Ok(Vec::new());
    }
    let good = |name: &&str| {
        !name.is_empty()
            && name.len() <= 255
            // Also covers "." and "..".
            && !name.ends_with(['.', ' '])
            && !name
                .chars()
                .any(|c| c.is_control() || r#"\:*?"<>|"#.contains(c))
            && !is_device(name)
    };
    let parts: Vec<&str> = path.split('/').collect();
    if parts.iter().all(good) {
        Ok(parts)
    } else {
        Err(bad_path())
    }
}

/// `path` with every link followed, when that is still inside `dir`.
fn inside(dir: &Path, path: &Path) -> Result<PathBuf> {
    let root = dir.canonicalize().at(dir)?;
    let real = path.canonicalize().map_err(|e| match e.kind() {
        std::io::ErrorKind::NotFound | std::io::ErrorKind::NotADirectory => missing(),
        _ => Error::io(path, e),
    })?;
    if real.starts_with(&root) {
        Ok(real)
    } else {
        Err(bad_path())
    }
}

/// Something that is there, for reading.
fn existing(dir: &Path, path: &str) -> Result<PathBuf> {
    let full = parts(path)?.iter().fold(dir.to_owned(), |p, n| p.join(n));
    inside(dir, &full)
}

/// Where `path` is or would be, for changing it: its folder is resolved, the last name is not, so a
/// link is changed itself and not what it leads to.
fn place(dir: &Path, path: &str) -> Result<PathBuf> {
    let parts = parts(path)?;
    let Some((name, folders)) = parts.split_last() else {
        return Err(bad_path());
    };
    let folder = inside(dir, &folders.iter().fold(dir.to_owned(), |p, n| p.join(n)))?;
    let place = folder.join(name);
    // Compared resolved as well: Windows knows the same file by a second, short name.
    let root = dir.canonicalize().at(dir)?;
    let own = |path: &Path| {
        path.parent() == Some(&root)
            && path
                .file_name()
                .is_some_and(|n| OWN.iter().any(|own| n.eq_ignore_ascii_case(own)))
    };
    if own(&place) || place.canonicalize().is_ok_and(|real| own(&real)) {
        return Err(Error::Other(
            "Arctic Launcher needs that file. Change the server in its settings instead.".into(),
        ));
    }
    Ok(place)
}

fn there(path: &Path) -> bool {
    path.symlink_metadata().is_ok()
}

/// Where a file's new contents go: through a link when it stays inside.
fn target(dir: &Path, path: &str) -> Result<PathBuf> {
    let place = place(dir, path)?;
    let target = if there(&place) {
        inside(dir, &place)?
    } else {
        place
    };
    if target.is_dir() {
        return Err(Error::Other(
            "A folder with that name is in the way.".into(),
        ));
    }
    Ok(target)
}

fn is_text(name: &str) -> bool {
    name.rsplit_once('.')
        .is_some_and(|(_, end)| TEXT.iter().any(|t| end.eq_ignore_ascii_case(t)))
}

pub(super) fn list(dir: &Path, path: &str) -> Result<Vec<Entry>> {
    let folder = existing(dir, path)?;
    if !folder.is_dir() {
        return Err(Error::Other("That is not a folder.".into()));
    }
    let mut out: Vec<Entry> = fs::read_dir(&folder)
        .at(&folder)?
        .flatten()
        .filter_map(|entry| {
            let name = entry.file_name().into_string().ok()?;
            if name.starts_with(PART) {
                return None;
            }
            let link = entry.file_type().ok()?.is_symlink();
            let meta = if link {
                inside(dir, &entry.path())
                    .ok()
                    .and_then(|real| real.metadata().ok())
            } else {
                Some(entry.metadata().ok()?)
            };
            let kind = match &meta {
                None => Kind::Link,
                Some(meta) if meta.is_dir() => Kind::Folder,
                Some(_) => Kind::File,
            };
            let size = meta
                .as_ref()
                .filter(|_| kind == Kind::File)
                .map_or(0, |m| m.len());
            Some(Entry {
                kind,
                size,
                modified: meta
                    .and_then(|m| m.modified().ok())
                    .and_then(|t| t.duration_since(std::time::UNIX_EPOCH).ok())
                    .map_or(0, |d| d.as_secs()),
                text: kind == Kind::File && size <= MAX_TEXT_BYTES && is_text(&name),
                name,
            })
        })
        .collect();
    out.sort_by_cached_key(|e| (e.kind, e.name.to_lowercase(), e.name.clone()));
    Ok(out)
}

/// An open file and its size, to send it.
pub(super) fn open(dir: &Path, path: &str) -> Result<(fs::File, u64)> {
    let path = existing(dir, path)?;
    let meta = path.metadata().at(&path)?;
    // Also not pipes and the like, which would block.
    if !meta.is_file() {
        return Err(Error::Other("That is not a file.".into()));
    }
    Ok((fs::File::open(&path).at(&path)?, meta.len()))
}

pub(super) fn read_text(dir: &Path, path: &str) -> Result<String> {
    let (file, _) = open(dir, path)?;
    let mut bytes = Vec::new();
    // The size may have grown since: a running server writes its log.
    file.take(MAX_TEXT_BYTES + 1)
        .read_to_end(&mut bytes)
        .at(dir)?;
    if bytes.len() as u64 > MAX_TEXT_BYTES {
        return Err(Error::Other(
            "That file is too large for the editor. Download it instead.".into(),
        ));
    }
    match String::from_utf8(bytes) {
        Ok(text) if !text.contains('\0') => Ok(text),
        _ => Err(Error::Other(
            "That is not a text file. Download it instead.".into(),
        )),
    }
}

pub(super) fn write_text(dir: &Path, path: &str, text: &str) -> Result<()> {
    if text.len() as u64 > MAX_TEXT_BYTES {
        return Err(too_large());
    }
    receive(dir, path, &mut text.as_bytes())?.keep()
}

fn too_large() -> Error {
    Error::Other("That file is too large.".into())
}

/// A file that has arrived whole and is not in its place yet.
pub(super) struct Received {
    part: tempfile::NamedTempFile,
    target: PathBuf,
}

impl Received {
    /// Put it in its place; what was there is replaced at once or not at all.
    pub fn keep(self) -> Result<()> {
        let target = self.target;
        #[cfg(unix)]
        {
            use std::os::unix::fs::PermissionsExt;
            let mode = target.metadata().map_or(0o644, |m| m.permissions().mode());
            self.part
                .as_file()
                .set_permissions(fs::Permissions::from_mode(mode))
                .at(&target)?;
        }
        self.part
            .persist(&target)
            .map_err(|e| Error::io(&target, e.error))?;
        Ok(())
    }
}

/// Read a file's new contents from `from` into a file next to `path`.
pub(super) fn receive(dir: &Path, path: &str, from: &mut dyn Read) -> Result<Received> {
    let target = target(dir, path)?;
    let folder = target.parent().ok_or_else(bad_path)?;
    let mut part = tempfile::Builder::new()
        .prefix(PART)
        .tempfile_in(folder)
        .at(folder)?;
    let size = std::io::copy(&mut from.take(MAX_FILE_BYTES + 1), &mut part).at(&target)?;
    if size > MAX_FILE_BYTES {
        return Err(too_large());
    }
    Ok(Received { part, target })
}

pub(super) fn exists(dir: &Path, path: &str) -> Result<bool> {
    Ok(there(&place(dir, path)?))
}

pub(super) fn make_folder(dir: &Path, path: &str) -> Result<()> {
    let place = place(dir, path)?;
    if there(&place) {
        return Err(taken());
    }
    fs::create_dir(&place).at(&place)
}

fn taken() -> Error {
    Error::Other("Something with that name is already there.".into())
}

/// Rename or move inside the server's folder.
pub(super) fn rename(dir: &Path, from: &str, to: &str) -> Result<()> {
    let (from, to) = (place(dir, from)?, place(dir, to)?);
    if !there(&from) {
        return Err(missing());
    }
    // Only upper and lower case may differ on Windows and macOS: the same file.
    let same = || matches!((from.canonicalize(), to.canonicalize()), (Ok(a), Ok(b)) if a == b);
    if there(&to) && !(from != to && same() && !from.is_symlink() && !to.is_symlink()) {
        return Err(taken());
    }
    fs::rename(&from, &to).at(&from)
}

/// Delete a file, or a folder with everything in it. A link goes, not what it leads to.
pub(super) fn delete(dir: &Path, path: &str) -> Result<()> {
    let place = place(dir, path)?;
    let meta = place.symlink_metadata().map_err(|_| missing())?;
    if meta.is_symlink() {
        // Windows removes a link to a folder like a folder.
        fs::remove_file(&place).or_else(|_| fs::remove_dir(&place))
    } else if meta.is_dir() {
        fs::remove_dir_all(&place)
    } else {
        fs::remove_file(&place)
    }
    .at(&place)
}

/// How much a folder's files take. Links are not followed.
pub(super) fn folder_size(folder: &Path) -> u64 {
    let Ok(entries) = fs::read_dir(folder) else {
        return 0;
    };
    entries
        .flatten()
        .filter_map(|e| Some((e.path(), e.metadata().ok()?)))
        .map(|(path, meta)| match meta.is_dir() {
            true => folder_size(&path),
            false => meta.len(),
        })
        .sum()
}

#[cfg(test)]
mod tests {
    use super::*;

    /// `<tmp>/secret.txt` next to the server's folder `<tmp>/server`.
    fn server() -> (tempfile::TempDir, PathBuf) {
        let tmp = tempfile::tempdir().unwrap();
        let dir = tmp.path().join("server");
        fs::create_dir_all(dir.join("plugins/Demo")).unwrap();
        fs::write(tmp.path().join("secret.txt"), "secret").unwrap();
        fs::write(dir.join("server.json"), "{}").unwrap();
        fs::write(dir.join("plugins/Demo/config.yml"), "a: 1\n").unwrap();
        (tmp, dir)
    }

    /// Every operation refuses `path`.
    fn refused(dir: &Path, path: &str) {
        assert!(list(dir, path).is_err(), "list {path:?}");
        assert!(read_text(dir, path).is_err(), "read {path:?}");
        assert!(open(dir, path).is_err(), "open {path:?}");
        assert!(write_text(dir, path, "x").is_err(), "write {path:?}");
        assert!(
            receive(dir, path, &mut &b"x"[..]).is_err(),
            "upload {path:?}"
        );
        assert!(make_folder(dir, path).is_err(), "mkdir {path:?}");
        assert!(rename(dir, path, "new.txt").is_err(), "from {path:?}");
        assert!(rename(dir, "plugins", path).is_err(), "to {path:?}");
        assert!(delete(dir, path).is_err(), "delete {path:?}");
    }

    #[test]
    fn nothing_outside_the_folder_can_be_reached() {
        let (tmp, dir) = server();
        for path in [
            "..",
            "../secret.txt",
            "plugins/../../secret.txt",
            "plugins/..",
            "./secret.txt",
            ".",
            "/etc/passwd",
            "//host/share",
            "plugins//Demo",
            "plugins/",
            "..\\secret.txt",
            "plugins\\..\\..\\secret.txt",
            "C:\\Windows",
            "C:/Windows",
            "C:secret.txt",
            "config.yml:stream",
            "...",
            ".. /secret.txt",
            "a\0b",
            "a\nb",
            "NUL",
            "con.txt",
            "plugins/COM1",
        ] {
            refused(&dir, path);
        }
        let secret = fs::read_to_string(tmp.path().join("secret.txt")).unwrap();
        assert_eq!(secret, "secret");
        assert!(dir.join("plugins/Demo/config.yml").is_file());
        assert_eq!(fs::read_dir(tmp.path()).unwrap().count(), 2);
    }

    #[cfg(unix)]
    #[test]
    fn links_out_of_the_folder_lead_nowhere() {
        use std::os::unix::fs::symlink;
        let (tmp, dir) = server();
        let secret = tmp.path().join("secret.txt");
        symlink(tmp.path(), dir.join("out")).unwrap();
        symlink(&secret, dir.join("file")).unwrap();
        for path in ["out", "file"] {
            assert!(list(&dir, path).is_err() && read_text(&dir, path).is_err());
            assert!(write_text(&dir, path, "x").is_err());
        }
        refused(&dir, "out/secret.txt");
        // Out and back in again is still inside, and still the launcher's own file.
        assert!(delete(&dir, "out/server/server.json").is_err());
        let kinds: Vec<Kind> = list(&dir, "")
            .unwrap()
            .into_iter()
            .filter(|e| e.name == "out" || e.name == "file")
            .map(|e| e.kind)
            .collect();
        assert_eq!(kinds, [Kind::Link, Kind::Link]);
        // Deleting takes the link and leaves what it led to.
        delete(&dir, "out").unwrap();
        delete(&dir, "file").unwrap();
        assert_eq!(fs::read_to_string(&secret).unwrap(), "secret");
        // A link that stays inside works.
        symlink(dir.join("plugins/Demo"), dir.join("demo")).unwrap();
        write_text(&dir, "demo/config.yml", "a: 2\n").unwrap();
        assert_eq!(
            read_text(&dir, "plugins/Demo/config.yml").unwrap(),
            "a: 2\n"
        );
        // Deleting a folder does not follow the links in it.
        symlink(tmp.path(), dir.join("plugins/out")).unwrap();
        delete(&dir, "plugins").unwrap();
        assert!(secret.is_file() && !dir.join("plugins").exists());
    }

    #[test]
    fn files_are_made_changed_moved_and_deleted() {
        let (_tmp, dir) = server();
        make_folder(&dir, "plugins/New").unwrap();
        assert!(make_folder(&dir, "plugins/New").is_err());
        write_text(&dir, "plugins/New/ünï ❄.txt", "one").unwrap();
        write_text(&dir, "plugins/New/ünï ❄.txt", "two").unwrap();
        rename(&dir, "plugins/New/ünï ❄.txt", "plugins/moved.txt").unwrap();
        assert_eq!(read_text(&dir, "plugins/moved.txt").unwrap(), "two");
        assert!(rename(&dir, "plugins/moved.txt", "plugins/New").is_err());
        assert!(write_text(&dir, "plugins/New", "x").is_err());
        assert!(write_text(&dir, "nowhere/x.txt", "x").is_err());
        assert!(delete(&dir, "").is_err() && delete(&dir, "gone").is_err());
        let names: Vec<(String, Kind, bool)> = list(&dir, "plugins")
            .unwrap()
            .into_iter()
            .map(|e| (e.name, e.kind, e.text))
            .collect();
        assert_eq!(
            names,
            [
                ("Demo".into(), Kind::Folder, false),
                ("New".into(), Kind::Folder, false),
                ("moved.txt".into(), Kind::File, true),
            ]
        );
        assert_eq!(folder_size(&dir.join("plugins")), 3 + 5);
        delete(&dir, "plugins").unwrap();
        assert!(!dir.join("plugins").exists());
    }

    #[test]
    fn the_launchers_own_file_is_left_alone() {
        let (_tmp, dir) = server();
        fs::write(dir.join("x.json"), "x").unwrap();
        for own in ["server.json", "SERVER.JSON", "server.json.bak"] {
            assert!(write_text(&dir, own, "x").is_err(), "{own}");
            assert!(delete(&dir, own).is_err() && rename(&dir, own, "y").is_err());
            assert!(rename(&dir, "x.json", own).is_err());
        }
        assert_eq!(read_text(&dir, "server.json").unwrap(), "{}");
        // Only at the top: a plugin may call its file that.
        write_text(&dir, "plugins/server.json", "x").unwrap();
    }

    #[test]
    fn the_editor_refuses_what_it_would_damage() {
        let (_tmp, dir) = server();
        fs::write(dir.join("a.txt"), b"\xff\xfe").unwrap();
        fs::write(dir.join("b.txt"), b"a\0b").unwrap();
        fs::write(dir.join("c.log"), vec![b'x'; MAX_TEXT_BYTES as usize + 1]).unwrap();
        for name in ["a.txt", "b.txt", "c.log"] {
            assert!(read_text(&dir, name).is_err(), "{name}");
        }
        let entries = list(&dir, "").unwrap();
        assert!(entries.iter().any(|e| e.name == "c.log" && !e.text));
    }

    #[test]
    fn an_unfinished_upload_leaves_nothing() {
        struct Broken;
        impl Read for Broken {
            fn read(&mut self, _: &mut [u8]) -> std::io::Result<usize> {
                Err(std::io::ErrorKind::UnexpectedEof.into())
            }
        }
        let (_tmp, dir) = server();
        assert!(receive(&dir, "plugins/a.bin", &mut Broken).is_err());
        assert_eq!(fs::read_dir(dir.join("plugins")).unwrap().count(), 1);
    }
}
