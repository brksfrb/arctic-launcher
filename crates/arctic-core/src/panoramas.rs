//! Title-screen panoramas captured in game (the Arctic Client's "Capture panorama" key): every
//! instance's `screenshots/panoramas/<timestamp>/panorama_0..5.png`, newest first.

use std::path::{Path, PathBuf};
use std::time::SystemTime;

use crate::instances;
use crate::storage::DataDirs;

/// Where the Arctic Client saves captures, under the game folder (its `PanoramaCapture.ROOT`).
pub const ROOT: &str = "screenshots/panoramas";
/// Face files: `panorama_0.png` (front) .. `panorama_5.png` (down), as vanilla.
pub const FACES: usize = 6;

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Panorama {
    /// The capture's folder (holds the six faces).
    pub dir: PathBuf,
    pub instance_id: String,
    pub instance_name: String,
    /// When it was taken: the newest face's time.
    pub taken: SystemTime,
}

impl Panorama {
    /// The folder's name: the capture's timestamp, e.g. `2026-12-09_17.49.05`.
    pub fn name(&self) -> String {
        self.dir
            .file_name()
            .map(|n| n.to_string_lossy().into_owned())
            .unwrap_or_default()
    }

    pub fn face(&self, i: usize) -> PathBuf {
        face(&self.dir, i)
    }
}

pub fn face(dir: &Path, i: usize) -> PathBuf {
    dir.join(format!("panorama_{i}.png"))
}

/// Whether `dir` holds all six faces (a capture still being written doesn't yet).
pub fn complete(dir: &Path) -> bool {
    (0..FACES).all(|i| face(dir, i).is_file())
}

/// Every instance's finished captures, newest first.
pub fn list(dirs: &DataDirs) -> Vec<Panorama> {
    let mut instances: Vec<instances::Instance> = instances::list_custom(dirs).unwrap_or_default();
    if let Ok(vanilla) = instances::load_default(dirs) {
        instances.insert(0, vanilla);
    }
    let mut all = Vec::new();
    for instance in instances {
        let root = instance.game_dir(dirs).join(ROOT);
        let Ok(entries) = std::fs::read_dir(&root) else {
            continue;
        };
        for e in entries.flatten() {
            let dir = e.path();
            if !dir.is_dir() || !complete(&dir) {
                continue;
            }
            let taken = (0..FACES)
                .filter_map(|i| std::fs::metadata(face(&dir, i)).ok()?.modified().ok())
                .max()
                .unwrap_or(SystemTime::UNIX_EPOCH);
            all.push(Panorama {
                dir,
                instance_id: instance.id.clone(),
                instance_name: instance.name.clone(),
                taken,
            });
        }
    }
    all.sort_by_key(|p| std::cmp::Reverse(p.taken));
    all
}

/// The listed capture at `path` (as the game names it), or `None` when `path` isn't one: anything
/// else on disk is refused (the game's requests name folders, and only captures may be opened).
pub fn find(dirs: &DataDirs, path: &Path) -> Option<Panorama> {
    let wanted = std::fs::canonicalize(path).ok()?;
    list(dirs)
        .into_iter()
        .find(|p| std::fs::canonicalize(&p.dir).is_ok_and(|d| d == wanted))
}

#[cfg(test)]
mod tests {
    use super::*;

    fn capture(root: &Path, name: &str, faces: usize) -> PathBuf {
        let dir = root.join(ROOT).join(name);
        std::fs::create_dir_all(&dir).unwrap();
        for i in 0..faces {
            std::fs::write(face(&dir, i), b"png").unwrap();
        }
        dir
    }

    #[test]
    fn lists_complete_captures_newest_first() {
        let root = tempfile::tempdir().unwrap();
        let dirs = DataDirs::new(root.path().to_path_buf());
        let game = instances::load_default(&dirs).unwrap().game_dir(&dirs);
        let old = capture(&game, "2026-12-09_17.49.05", 6);
        std::thread::sleep(std::time::Duration::from_millis(20));
        let new = capture(&game, "2026-12-10_08.00.00", 6);
        capture(&game, "2026-12-10_09.00.00", 4);
        std::fs::write(game.join(ROOT).join("stray.png"), b"x").unwrap();
        let found = list(&dirs);
        assert_eq!(
            found.iter().map(|p| p.dir.clone()).collect::<Vec<_>>(),
            vec![new.clone(), old]
        );
        assert_eq!(found[0].name(), "2026-12-10_08.00.00");
        assert_eq!(find(&dirs, &new).map(|p| p.dir), Some(new.clone()));
        // Not a capture: half-written, outside, or a face file instead of the folder.
        assert!(find(&dirs, &game.join(ROOT).join("2026-12-10_09.00.00")).is_none());
        assert!(find(&dirs, root.path()).is_none());
        assert!(find(&dirs, &face(&new, 0)).is_none());
    }
}
