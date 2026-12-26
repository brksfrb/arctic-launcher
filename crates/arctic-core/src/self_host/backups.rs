//! World backups: `backups/<time>.zip` in the server's folder.

use std::fs::{self, File};
use std::io::{BufReader, BufWriter, Write};
use std::path::{Path, PathBuf};

use serde::Serialize;
use zip::write::SimpleFileOptions;

use super::addons::plain_name;
use super::properties;
use crate::error::IoContext;
use crate::{Error, Result};

const FOLDER: &str = "backups";
/// Marks the ones made before a start; only those are cleaned up by themselves.
const AUTO: &str = "-auto";
/// `2026-12-26_10-30-00`.
const STAMP_LEN: usize = 19;
const KEPT_AUTO: usize = 5;

#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
pub struct Backup {
    /// The file's name, `.zip` included.
    pub name: String,
    pub size: u64,
    /// Unix seconds.
    pub created_at: u64,
    pub auto: bool,
}

/// The world folders of the server in `dir`: `world*`, and the level name's own.
fn worlds(dir: &Path) -> Vec<String> {
    let level = properties::level_name(dir);
    let nether = format!("{level}_nether");
    let end = format!("{level}_the_end");
    let Ok(entries) = fs::read_dir(dir) else {
        return Vec::new();
    };
    let mut out: Vec<String> = entries
        .flatten()
        .filter(|e| e.file_type().is_ok_and(|t| t.is_dir()))
        .filter_map(|e| e.file_name().into_string().ok())
        .filter(|n| n.starts_with("world") || *n == level || *n == nether || *n == end)
        // A server named its world after one of its other folders.
        .filter(|n| !matches!(n.as_str(), FOLDER | "plugins" | "mods" | "libraries"))
        .collect();
    out.sort();
    out
}

/// A world folder of the server.
#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
pub struct World {
    pub name: String,
    pub size: u64,
}

/// The world folders with what they take on the disk.
pub(super) fn world_sizes(dir: &Path) -> Vec<World> {
    worlds(dir)
        .into_iter()
        .map(|name| World {
            size: super::files::folder_size(&dir.join(&name)),
            name,
        })
        .collect()
}

pub(super) fn has_worlds(dir: &Path) -> bool {
    !worlds(dir).is_empty()
}

pub(super) fn list(dir: &Path) -> Vec<Backup> {
    let Ok(entries) = fs::read_dir(dir.join(FOLDER)) else {
        return Vec::new();
    };
    let mut out: Vec<(std::time::SystemTime, Backup)> = entries
        .flatten()
        .filter_map(|e| {
            let name = e.file_name().into_string().ok()?;
            let meta = e.metadata().ok().filter(|m| m.is_file())?;
            let modified = meta.modified().ok()?;
            let stem = name.strip_suffix(".zip")?;
            let backup = Backup {
                auto: stem.contains(AUTO),
                size: meta.len(),
                created_at: modified
                    .duration_since(std::time::UNIX_EPOCH)
                    .map_or(0, |d| d.as_secs()),
                name,
            };
            Some((modified, backup))
        })
        .collect();
    // Newest first, by the time in the name; the file's own time tells those of one second apart.
    out.sort_by(|(at, a), (bt, b)| {
        let stamp = |b: &Backup| b.name.get(..STAMP_LEN).unwrap_or(&b.name).to_owned();
        (stamp(b), bt).cmp(&(stamp(a), at))
    });
    out.into_iter().map(|(_, backup)| backup).collect()
}

/// Zip the worlds. The file only gets its name once it is complete.
pub(super) fn create(dir: &Path, auto: bool) -> Result<Backup> {
    let worlds = worlds(dir);
    if worlds.is_empty() {
        return Err(Error::Other(
            "There is no world to back up yet. Start the server once first.".into(),
        ));
    }
    let folder = dir.join(FOLDER);
    fs::create_dir_all(&folder).at(&folder)?;
    let mut part = tempfile::NamedTempFile::new_in(&folder).at(&folder)?;
    {
        let mut zip = zip::ZipWriter::new(BufWriter::new(part.as_file_mut()));
        for world in &worlds {
            add_tree(&mut zip, &dir.join(world), world)?;
        }
        zip.finish().map_err(zip_error)?.flush().at(&folder)?;
    }
    part.as_file().sync_all().at(&folder)?;
    let stamp = chrono::Local::now().format("%Y-%m-%d_%H-%M-%S");
    let suffix = if auto { AUTO } else { "" };
    let mut name = format!("{stamp}{suffix}.zip");
    let mut n = 2;
    while folder.join(&name).exists() {
        name = format!("{stamp}{suffix}_{n}.zip");
        n += 1;
    }
    let dest = folder.join(&name);
    part.persist(&dest).map_err(|e| Error::io(&dest, e.error))?;
    if auto {
        for old in list(dir).iter().filter(|b| b.auto).skip(KEPT_AUTO) {
            let _ = fs::remove_file(folder.join(&old.name));
        }
    }
    list(dir)
        .into_iter()
        .find(|b| b.name == name)
        .ok_or_else(|| Error::Other("The backup disappeared right after it was made.".into()))
}

fn add_tree<W: Write + std::io::Seek>(
    zip: &mut zip::ZipWriter<W>,
    path: &Path,
    name: &str,
) -> Result<()> {
    let options = SimpleFileOptions::default();
    zip.add_directory(name, options).map_err(zip_error)?;
    for entry in fs::read_dir(path).at(path)? {
        let entry = entry.at(path)?;
        let from = entry.path();
        // Links are left out: they may lead anywhere on the PC.
        let kind = entry.file_type().at(&from)?;
        let Ok(file_name) = entry.file_name().into_string() else {
            continue;
        };
        let inner = format!("{name}/{file_name}");
        if kind.is_dir() {
            add_tree(zip, &from, &inner)?;
        } else if kind.is_file() && file_name != "session.lock" {
            // A running server may delete a file between the listing and here.
            let file = match File::open(&from) {
                Ok(file) => file,
                Err(e) if e.kind() == std::io::ErrorKind::NotFound => continue,
                Err(e) => return Err(Error::io(&from, e)),
            };
            let large = file.metadata().at(&from)?.len() >= u64::from(u32::MAX) / 2;
            zip.start_file(&inner, options.large_file(large))
                .map_err(zip_error)?;
            std::io::copy(&mut BufReader::new(file), zip).at(&from)?;
        }
    }
    Ok(())
}

fn zip_error(e: zip::result::ZipError) -> Error {
    Error::Other(format!("The backup could not be written or read: {e}"))
}

fn path_of(dir: &Path, name: &str) -> Result<PathBuf> {
    plain_name(name)?;
    let path = dir.join(FOLDER).join(name);
    if name.ends_with(".zip") && path.is_file() {
        Ok(path)
    } else {
        Err(Error::Other("That backup no longer exists.".into()))
    }
}

/// An open backup and its size, to send it.
pub(super) fn open(dir: &Path, name: &str) -> Result<(File, u64)> {
    let path = path_of(dir, name)?;
    let file = File::open(&path).at(&path)?;
    let size = file.metadata().at(&path)?.len();
    Ok((file, size))
}

pub(super) fn delete(dir: &Path, name: &str) -> Result<()> {
    let path = path_of(dir, name)?;
    fs::remove_file(&path).at(&path)
}

/// Put the worlds of a backup back. It is unpacked completely before anything is replaced, and the
/// current worlds return when the swap fails.
pub(super) fn restore(dir: &Path, name: &str) -> Result<()> {
    let path = path_of(dir, name)?;
    let mut zip =
        zip::ZipArchive::new(BufReader::new(File::open(&path).at(&path)?)).map_err(zip_error)?;
    let fresh = tempfile::Builder::new()
        .prefix(".restore-")
        .tempdir_in(dir)
        .at(dir)?;
    for i in 0..zip.len() {
        let mut entry = zip.by_index(i).map_err(zip_error)?;
        let Some(inside) = entry.enclosed_name() else {
            return Err(Error::Other("That backup is damaged.".into()));
        };
        let to = fresh.path().join(inside);
        if entry.is_dir() {
            fs::create_dir_all(&to).at(&to)?;
        } else {
            if let Some(parent) = to.parent() {
                fs::create_dir_all(parent).at(parent)?;
            }
            let mut out = File::create(&to).at(&to)?;
            std::io::copy(&mut entry, &mut out).at(&to)?;
        }
    }
    let restored: Vec<String> = fs::read_dir(fresh.path())
        .at(fresh.path())?
        .flatten()
        .filter(|e| e.path().is_dir())
        .filter_map(|e| e.file_name().into_string().ok())
        .collect();
    if restored.is_empty() {
        return Err(Error::Other("That backup is damaged.".into()));
    }
    let old = tempfile::Builder::new()
        .prefix(".replaced-")
        .tempdir_in(dir)
        .at(dir)?;
    // Worlds made after the backup go too, so the server is as it was then.
    let mut away = worlds(dir);
    away.extend(restored.iter().filter(|w| dir.join(w).exists()).cloned());
    away.sort();
    away.dedup();
    let mut moves: Vec<(PathBuf, PathBuf)> = Vec::new();
    let swapped = away
        .iter()
        .map(|w| (dir.join(w), old.path().join(w)))
        .chain(restored.iter().map(|w| (fresh.path().join(w), dir.join(w))))
        .try_for_each(|(from, to)| {
            fs::rename(&from, &to).at(&from)?;
            moves.push((from, to));
            Ok(())
        });
    if swapped.is_err() {
        for (from, to) in moves.iter().rev() {
            if let Err(e) = fs::rename(to, from) {
                // Never delete what could not be put back.
                log::error!("restore: {} stays at {}: {e}", from.display(), to.display());
                let _ = old.keep();
                break;
            }
        }
    }
    swapped
}

#[cfg(test)]
mod tests {
    use super::*;

    fn write(dir: &Path, file: &str, text: &str) {
        let path = dir.join(file);
        fs::create_dir_all(path.parent().unwrap()).unwrap();
        fs::write(path, text).unwrap();
    }

    fn read(dir: &Path, file: &str) -> Option<String> {
        fs::read_to_string(dir.join(file)).ok()
    }

    #[test]
    fn a_backup_restores_the_worlds_and_nothing_else() {
        let tmp = tempfile::tempdir().unwrap();
        let dir = tmp.path();
        assert!(create(dir, false).is_err());
        write(dir, "world/level.dat", "one");
        write(dir, "world/region/r.0.0.mca", "chunks");
        write(dir, "world/session.lock", "x");
        write(dir, "world_nether/level.dat", "n");
        write(dir, "plugins/a.jar", "jar");
        let backup = create(dir, false).unwrap();
        assert!(!backup.auto && backup.size > 0);

        write(dir, "world/level.dat", "two");
        write(dir, "world/new.dat", "later");
        write(dir, "world_the_end/level.dat", "later");
        write(dir, "plugins/a.jar", "newer jar");
        restore(dir, &backup.name).unwrap();
        assert_eq!(read(dir, "world/level.dat").as_deref(), Some("one"));
        assert_eq!(
            read(dir, "world/region/r.0.0.mca").as_deref(),
            Some("chunks")
        );
        assert_eq!(read(dir, "world_nether/level.dat").as_deref(), Some("n"));
        assert_eq!(read(dir, "world/new.dat"), None);
        assert_eq!(read(dir, "world/session.lock"), None);
        assert!(!dir.join("world_the_end").exists());
        assert_eq!(read(dir, "plugins/a.jar").as_deref(), Some("newer jar"));
        // No temporary folders stay.
        assert!(
            fs::read_dir(dir)
                .unwrap()
                .flatten()
                .all(|e| !e.file_name().to_string_lossy().starts_with('.'))
        );
        delete(dir, &backup.name).unwrap();
        assert!(list(dir).is_empty());
    }

    #[test]
    fn a_renamed_world_is_backed_up() {
        let tmp = tempfile::tempdir().unwrap();
        write(tmp.path(), "server.properties", "level-name=islands\n");
        write(tmp.path(), "islands/level.dat", "x");
        write(tmp.path(), "logs/latest.log", "x");
        assert_eq!(worlds(tmp.path()), ["islands"]);
    }

    #[test]
    fn automatic_backups_are_limited_and_manual_ones_stay() {
        let tmp = tempfile::tempdir().unwrap();
        write(tmp.path(), "world/level.dat", "x");
        let manual = create(tmp.path(), false).unwrap();
        for _ in 0..KEPT_AUTO + 3 {
            create(tmp.path(), true).unwrap();
        }
        let all = list(tmp.path());
        assert_eq!(all.iter().filter(|b| b.auto).count(), KEPT_AUTO);
        assert!(all.iter().any(|b| b.name == manual.name));
    }

    #[test]
    fn names_from_outside_and_damaged_backups_change_nothing() {
        let tmp = tempfile::tempdir().unwrap();
        let dir = tmp.path();
        write(dir, "world/level.dat", "x");
        write(dir, "server.json", "{}");
        for name in [
            "../server.json",
            "..",
            "server.json",
            "/etc/passwd",
            "a.zip",
        ] {
            assert!(restore(dir, name).is_err() && delete(dir, name).is_err());
        }
        write(dir, "backups/bad.zip", "not a zip");
        assert!(restore(dir, "bad.zip").is_err());

        let mut zip = zip::ZipWriter::new(File::create(dir.join("backups/evil.zip")).unwrap());
        zip.start_file("../../evil.txt", SimpleFileOptions::default())
            .unwrap();
        zip.finish().unwrap();
        assert!(restore(dir, "evil.zip").is_err());
        assert_eq!(read(dir, "world/level.dat").as_deref(), Some("x"));
        assert!(dir.join("server.json").is_file());
    }

    #[cfg(unix)]
    #[test]
    fn links_are_not_followed() {
        let tmp = tempfile::tempdir().unwrap();
        let outside = tempfile::tempdir().unwrap();
        write(outside.path(), "secret.txt", "x");
        write(tmp.path(), "world/level.dat", "x");
        std::os::unix::fs::symlink(outside.path(), tmp.path().join("world/link")).unwrap();
        let backup = create(tmp.path(), false).unwrap();
        let file = File::open(tmp.path().join(FOLDER).join(backup.name)).unwrap();
        let zip = zip::ZipArchive::new(file).unwrap();
        assert!(zip.file_names().all(|n| !n.contains("secret")));
    }
}
