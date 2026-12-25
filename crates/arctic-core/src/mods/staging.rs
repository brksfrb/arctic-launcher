//! A staging folder for mod downloads that is checked before they reach the mods folder.
//!
//! It is a hidden sibling of `mods/` (never inside it, so the game never loads from it) and so
//! lives on the same filesystem as the mods folder, also when the game folder is a custom one.

use std::io;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicUsize, Ordering};

use crate::error::{Error, Result};

const PREFIX: &str = ".arctic-mod-staging";
/// Where the files replaced by a move wait; named like the file they replaced.
const REPLACED: &str = "replaced";
/// Files of a crashed run that could not go back to the mods folder.
const RECOVERED: &str = "staging-recovered";

static COUNTER: AtomicUsize = AtomicUsize::new(0);

/// The staging folder of one install. Removed when dropped, on every path.
pub(super) struct Staging {
    dir: PathBuf,
}

impl Staging {
    /// Clear what a crashed run left next to `mods_dir`, then make a fresh folder.
    /// `backup` receives files that cannot be put back.
    pub(super) fn open(mods_dir: &Path, backup: &Path) -> Result<Self> {
        let parent = mods_dir
            .parent()
            .filter(|p| !p.as_os_str().is_empty())
            .unwrap_or(Path::new("."));
        recover_stale(parent, mods_dir, backup);
        let own = format!(
            "{PREFIX}-{}-{}",
            std::process::id(),
            COUNTER.fetch_add(1, Ordering::Relaxed)
        );
        let dir = parent.join(own);
        std::fs::create_dir_all(&dir).map_err(|e| Error::io(&dir, e))?;
        Ok(Self { dir })
    }

    pub(super) fn path(&self) -> &Path {
        &self.dir
    }

    pub(super) fn replaced(&self) -> PathBuf {
        self.dir.join(REPLACED)
    }
}

impl Drop for Staging {
    fn drop(&mut self) {
        if let Err(e) = std::fs::remove_dir_all(&self.dir) {
            log::warn!("could not remove {}: {e}", self.dir.display());
        }
    }
}

/// Staging folders of other (dead) runs: put set-aside jars back where they belong, keep any that
/// cannot go back, delete the rest.
fn recover_stale(parent: &Path, mods_dir: &Path, backup: &Path) {
    let Ok(entries) = std::fs::read_dir(parent) else {
        return;
    };
    let live = format!("{PREFIX}-{}-", std::process::id());
    for entry in entries.flatten() {
        let name = entry.file_name().to_string_lossy().into_owned();
        let is_dir = entry.file_type().is_ok_and(|t| t.is_dir());
        if !is_dir || !name.starts_with(PREFIX) || name.starts_with(&live) {
            continue;
        }
        let stale = entry.path();
        if let Ok(files) = std::fs::read_dir(stale.join(REPLACED)) {
            for f in files.flatten() {
                let to = mods_dir.join(f.file_name());
                let target = if to.exists() {
                    backup.join(RECOVERED).join(f.file_name())
                } else {
                    to
                };
                if let Err(e) = move_file(&f.path(), &target) {
                    log::warn!("could not recover {}: {e}", f.path().display());
                    // Keep the folder: the jar is still in it.
                    continue;
                }
            }
        }
        // Only what is left unrecovered stops the removal.
        let kept = std::fs::read_dir(stale.join(REPLACED)).is_ok_and(|mut d| d.next().is_some());
        if !kept {
            let _ = std::fs::remove_dir_all(&stale);
        }
    }
}

/// Move a file, across filesystems too (copy, then remove the original).
pub(super) fn move_file(from: &Path, to: &Path) -> io::Result<()> {
    if let Some(dir) = to.parent() {
        std::fs::create_dir_all(dir)?;
    }
    if std::fs::rename(from, to).is_ok() {
        return Ok(());
    }
    if let Err(e) = std::fs::copy(from, to) {
        let _ = std::fs::remove_file(to);
        return Err(e);
    }
    std::fs::remove_file(from)
}

/// One file to put in place.
pub(super) struct Put {
    pub from: PathBuf,
    pub dest: PathBuf,
    /// Whether a file already at `dest` is the one being replaced (it is then dropped with the
    /// staging folder). Any other file there is kept in the backup folder.
    pub replaces_own: bool,
}

/// Move every `from` to its `dest`, setting aside what is at `dest` in `aside`. All or nothing:
/// on a failure the moved files are removed and the set-aside ones put back, and the error
/// names the file that failed. Files that were not the replaced mod's own go to `backup`.
pub(super) fn put_all(
    puts: &[Put],
    aside: &Path,
    backup: &Path,
) -> std::result::Result<(), (PathBuf, io::Error)> {
    let mut moved: Vec<&Path> = Vec::new();
    let mut set_aside: Vec<(&Put, PathBuf)> = Vec::new();
    for put in puts {
        let step = (|| -> io::Result<()> {
            if put.dest.exists() {
                let held = aside.join(put.dest.file_name().unwrap_or_default());
                move_file(&put.dest, &held)?;
                set_aside.push((put, held));
            }
            moved.push(&put.dest);
            move_file(&put.from, &put.dest)
        })();
        if let Err(e) = step {
            for f in &moved {
                let _ = std::fs::remove_file(f);
            }
            for (put, held) in set_aside.iter().rev() {
                if let Err(undo) = move_file(held, &put.dest) {
                    log::warn!("could not put {} back: {undo}", put.dest.display());
                }
            }
            return Err((put.dest.clone(), e));
        }
    }
    let stamp = chrono::Local::now().format("%Y%m%d-%H%M%S").to_string();
    for (put, held) in set_aside.iter().filter(|(p, _)| !p.replaces_own) {
        let name = put.dest.file_name().unwrap_or_default();
        let to = backup.join(&stamp).join(name);
        if let Err(e) = move_file(held, &to) {
            log::warn!("could not keep {}: {e}", held.display());
        }
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    fn put(root: &Path, name: &str, body: &str, own: bool) -> Put {
        let from = root.join("stage").join(name);
        std::fs::create_dir_all(from.parent().unwrap()).unwrap();
        std::fs::write(&from, body).unwrap();
        Put {
            from,
            dest: root.join("mods").join(name),
            replaces_own: own,
        }
    }

    fn read(p: PathBuf) -> String {
        std::fs::read_to_string(p).unwrap()
    }

    #[test]
    fn replaces_own_file_and_keeps_foreign_one() {
        let d = tempfile::tempdir().unwrap();
        let r = d.path();
        std::fs::create_dir_all(r.join("mods")).unwrap();
        std::fs::write(r.join("mods/a.jar"), "old-a").unwrap();
        std::fs::write(r.join("mods/b.jar"), "hand-b").unwrap();
        let puts = [
            put(r, "a.jar", "new-a", true),
            put(r, "b.jar", "new-b", false),
        ];
        put_all(&puts, &r.join("aside"), &r.join("backup")).unwrap();
        assert_eq!(read(r.join("mods/a.jar")), "new-a");
        assert_eq!(read(r.join("mods/b.jar")), "new-b");
        let kept: Vec<_> = std::fs::read_dir(r.join("backup"))
            .unwrap()
            .flatten()
            .collect();
        assert_eq!(kept.len(), 1);
        assert_eq!(read(kept[0].path().join("b.jar")), "hand-b");
        assert!(
            !r.join("backup")
                .read_dir()
                .unwrap()
                .flatten()
                .any(|e| e.path().join("a.jar").exists())
        );
    }

    #[test]
    fn failure_puts_everything_back() {
        let d = tempfile::tempdir().unwrap();
        let r = d.path();
        std::fs::create_dir_all(r.join("mods")).unwrap();
        std::fs::write(r.join("mods/a.jar"), "old-a").unwrap();
        let mut puts = vec![
            put(r, "a.jar", "new-a", true),
            put(r, "b.jar", "new-b", true),
        ];
        std::fs::remove_file(&puts[1].from).unwrap(); // the second move fails
        let (failed, _) = put_all(&puts, &r.join("aside"), &r.join("backup")).unwrap_err();
        assert_eq!(failed, puts.pop().unwrap().dest);
        assert_eq!(read(r.join("mods/a.jar")), "old-a");
        assert!(!r.join("mods/b.jar").exists());
    }

    #[test]
    fn staging_is_removed_and_stale_runs_are_recovered() {
        let d = tempfile::tempdir().unwrap();
        let r = d.path();
        let mods = r.join("game/mods");
        std::fs::create_dir_all(&mods).unwrap();
        // A crashed run: one jar was set aside and never put back, another has a new copy.
        let stale = r.join("game").join(format!("{PREFIX}-1-0/{REPLACED}"));
        std::fs::create_dir_all(&stale).unwrap();
        std::fs::write(stale.join("gone.jar"), "old-gone").unwrap();
        std::fs::write(stale.join("there.jar"), "old-there").unwrap();
        std::fs::write(mods.join("there.jar"), "new-there").unwrap();
        let backup = r.join("backup");
        let path = {
            let s = Staging::open(&mods, &backup).unwrap();
            assert_eq!(s.path().parent().unwrap(), r.join("game"));
            assert!(!r.join("game").join(format!("{PREFIX}-1-0")).exists());
            s.path().to_path_buf()
        };
        assert!(!path.exists());
        assert_eq!(read(mods.join("gone.jar")), "old-gone");
        assert_eq!(read(mods.join("there.jar")), "new-there");
        assert_eq!(read(backup.join(RECOVERED).join("there.jar")), "old-there");
    }
}
