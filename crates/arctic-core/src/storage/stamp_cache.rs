//! What was worked out from a file's bytes (its checksums), kept between launcher runs by path:
//! a file whose size and modification time (and on Unix its change time, which nothing can set
//! back) are what they were is not read again. Any difference reads it again.
//!
//! A file changed within [`SETTLE`] of being looked at is never kept: a second write in the
//! same tick of a coarse clock (FAT keeps two seconds) would leave the same stamp on other bytes.

use std::collections::BTreeMap;
use std::fs::Metadata;
use std::path::{Path, PathBuf};
use std::time::{Duration, SystemTime, UNIX_EPOCH};

use serde::de::DeserializeOwned;
use serde::{Deserialize, Serialize};

use super::{load_json, save_json};

/// Files changed more recently than this are worked out every time.
const SETTLE: Duration = Duration::from_secs(3);
/// Entries kept at most; a cache that grows past it starts over.
const MAX_ENTRIES: usize = 8192;

/// A file's size and times, as far as they tell whether its bytes changed.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct Stamp {
    size: u64,
    modified: u128,
    changed: Option<i128>,
}

impl Stamp {
    /// `None`: the file can't be trusted to its stamp (no modification time, or changed just now).
    pub fn of(meta: &Metadata) -> Option<Self> {
        #[cfg(test)]
        if let Some(later) = tests::LATER.get() {
            return Self::at(meta, SystemTime::now() + later);
        }
        Self::at(meta, SystemTime::now())
    }

    fn at(meta: &Metadata, now: SystemTime) -> Option<Self> {
        let modified = meta.modified().ok()?;
        let changed = change_time(meta);
        // Also a time in the future (a clock that was put back): not settled.
        let settled = |at: SystemTime| now.duration_since(at).is_ok_and(|age| age >= SETTLE);
        if !settled(modified) {
            return None;
        }
        if let Some(nanos) = changed {
            let at = UNIX_EPOCH + Duration::from_nanos(u64::try_from(nanos).ok()?);
            if !settled(at) {
                return None;
            }
        }
        Some(Self {
            size: meta.len(),
            modified: modified.duration_since(UNIX_EPOCH).ok()?.as_nanos(),
            changed,
        })
    }
}

/// The inode's change time: renaming another file over this one, or setting its modification
/// time back, moves it on.
#[cfg(unix)]
fn change_time(meta: &Metadata) -> Option<i128> {
    use std::os::unix::fs::MetadataExt;
    Some(i128::from(meta.ctime()) * 1_000_000_000 + i128::from(meta.ctime_nsec()))
}

#[cfg(not(unix))]
fn change_time(_: &Metadata) -> Option<i128> {
    None
}

#[derive(Clone, Serialize, Deserialize)]
struct Entry<V> {
    size: u64,
    /// Nanoseconds since 1970 (strings: JSON numbers lose precision past 2^53).
    modified: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    changed: Option<String>,
    value: V,
}

impl<V> Entry<V> {
    fn matches(&self, stamp: &Stamp) -> bool {
        self.size == stamp.size
            && self.modified == stamp.modified.to_string()
            && self.changed == stamp.changed.map(|c| c.to_string())
    }
}

#[derive(Serialize, Deserialize)]
struct Stored<V> {
    /// What the values mean ([`StampCache::load`]'s `version`); another one is thrown away.
    version: u32,
    files: BTreeMap<String, Entry<V>>,
}

/// Values worked out from files, by path, kept in a JSON file.
pub struct StampCache<V> {
    file: PathBuf,
    version: u32,
    files: BTreeMap<String, Entry<V>>,
    changed: bool,
}

impl<V: Clone + Serialize + DeserializeOwned> StampCache<V> {
    /// The cache kept in `file`, empty if it is missing, unreadable or was written for another
    /// `version` of the values (raise it whenever what is kept is worked out differently).
    pub fn load(file: &Path, version: u32) -> Self {
        let files = load_json::<Stored<V>>(file)
            .ok()
            .flatten()
            .filter(|stored| stored.version == version)
            .map(|stored| stored.files)
            .unwrap_or_default();
        Self {
            file: file.to_owned(),
            version,
            files,
            changed: false,
        }
    }

    /// The value kept for `path`, if the file still has this stamp.
    pub fn get(&self, path: &Path, stamp: &Stamp) -> Option<&V> {
        self.files
            .get(&key(path))
            .filter(|entry| entry.matches(stamp))
            .map(|entry| &entry.value)
    }

    /// Keep `value` for `path` as it is at `stamp`.
    pub fn insert(&mut self, path: &Path, stamp: &Stamp, value: V) {
        self.files.insert(
            key(path),
            Entry {
                size: stamp.size,
                modified: stamp.modified.to_string(),
                changed: stamp.changed.map(|c| c.to_string()),
                value,
            },
        );
        self.changed = true;
    }

    /// Forget `path` (it changed, or what was kept for it is no longer wanted).
    pub fn remove(&mut self, path: &Path) {
        self.changed |= self.files.remove(&key(path)).is_some();
    }

    /// Forget every file under `dir` that `keep` doesn't want (files gone from a folder).
    pub fn retain_in(&mut self, dir: &Path, keep: impl Fn(&Path) -> bool) {
        let before = self.files.len();
        self.files.retain(|path, _| {
            let path = Path::new(path);
            !path.starts_with(dir) || keep(path)
        });
        self.changed |= self.files.len() != before;
    }

    /// Write the cache back if anything changed. Best effort: a cache that can't be written
    /// only means the files are read again next time.
    pub fn save(&mut self) {
        if !self.changed {
            return;
        }
        if self.files.len() > MAX_ENTRIES {
            self.files.clear();
        }
        let stored = Stored {
            version: self.version,
            files: std::mem::take(&mut self.files),
        };
        if let Err(e) = save_json(&self.file, &stored) {
            log::debug!("couldn't keep {}: {e}", self.file.display());
        }
        self.files = stored.files;
        self.changed = false;
    }
}

fn key(path: &Path) -> String {
    path.to_string_lossy().into_owned()
}

/// Files on this thread count as written long ago, so a test needn't wait for them to settle.
#[cfg(test)]
pub(crate) fn settle_files_for_test() {
    tests::LATER.set(Some(Duration::from_secs(3600)));
}

#[cfg(test)]
pub(crate) mod tests {
    use super::*;

    thread_local! {
        pub(super) static LATER: std::cell::Cell<Option<Duration>> = const { std::cell::Cell::new(None) };
    }

    fn settled(path: &Path) -> Stamp {
        let meta = std::fs::metadata(path).unwrap();
        Stamp::at(&meta, SystemTime::now() + SETTLE * 2).unwrap()
    }

    #[test]
    fn a_kept_value_is_used_until_the_file_changes() {
        let dir = tempfile::tempdir().unwrap();
        let file = dir.path().join("a.jar");
        std::fs::write(&file, b"one").unwrap();
        let store = dir.path().join("cache.json");
        let mut cache = StampCache::<String>::load(&store, 1);
        let stamp = settled(&file);
        assert_eq!(cache.get(&file, &stamp), None);
        cache.insert(&file, &stamp, "hash-one".to_owned());
        cache.save();

        let cache = StampCache::<String>::load(&store, 1);
        assert_eq!(cache.get(&file, &settled(&file)).unwrap(), "hash-one");
        // Other bytes of another size.
        std::fs::write(&file, b"three").unwrap();
        assert_eq!(cache.get(&file, &settled(&file)), None);
    }

    #[test]
    fn same_size_with_the_old_modification_time_put_back_is_not_trusted_on_unix() {
        let dir = tempfile::tempdir().unwrap();
        let file = dir.path().join("a.jar");
        std::fs::write(&file, b"one").unwrap();
        let old = std::fs::metadata(&file).unwrap().modified().unwrap();
        let mut cache = StampCache::<String>::load(&dir.path().join("c.json"), 1);
        cache.insert(&file, &settled(&file), "hash-one".to_owned());
        std::thread::sleep(Duration::from_millis(20));
        std::fs::write(&file, b"two").unwrap();
        std::fs::File::options()
            .write(true)
            .open(&file)
            .unwrap()
            .set_modified(old)
            .unwrap();
        let now = settled(&file);
        if cfg!(unix) {
            assert_eq!(cache.get(&file, &now), None);
        }
    }

    #[test]
    fn a_file_changed_just_now_is_not_stamped() {
        let dir = tempfile::tempdir().unwrap();
        let file = dir.path().join("a.jar");
        std::fs::write(&file, b"one").unwrap();
        let meta = std::fs::metadata(&file).unwrap();
        let modified = meta.modified().unwrap();
        assert!(Stamp::at(&meta, modified + Duration::from_secs(1)).is_none());
        // A modification time ahead of the clock.
        assert!(Stamp::at(&meta, modified - Duration::from_secs(60)).is_none());
        assert!(Stamp::at(&meta, modified + SETTLE * 2).is_some());
    }

    #[test]
    fn another_version_or_a_broken_file_starts_empty() {
        let dir = tempfile::tempdir().unwrap();
        let file = dir.path().join("a.jar");
        std::fs::write(&file, b"one").unwrap();
        let store = dir.path().join("cache.json");
        let mut cache = StampCache::<String>::load(&store, 1);
        cache.insert(&file, &settled(&file), "v1".to_owned());
        cache.save();
        assert!(
            StampCache::<String>::load(&store, 2)
                .get(&file, &settled(&file))
                .is_none()
        );
        std::fs::write(&store, b"{ not json").unwrap();
        assert!(
            StampCache::<String>::load(&store, 1)
                .get(&file, &settled(&file))
                .is_none()
        );
    }

    #[test]
    fn files_gone_from_a_folder_are_forgotten() {
        let dir = tempfile::tempdir().unwrap();
        let mods = dir.path().join("mods");
        std::fs::create_dir_all(&mods).unwrap();
        let (a, b) = (mods.join("a.jar"), mods.join("b.jar"));
        let other = dir.path().join("other.jar");
        for f in [&a, &b, &other] {
            std::fs::write(f, b"x").unwrap();
        }
        let mut cache = StampCache::<String>::load(&dir.path().join("c.json"), 1);
        for f in [&a, &b, &other] {
            cache.insert(f, &settled(f), "h".to_owned());
        }
        cache.retain_in(&mods, |p| p == a);
        assert!(cache.get(&a, &settled(&a)).is_some());
        assert!(cache.get(&b, &settled(&b)).is_none());
        assert!(cache.get(&other, &settled(&other)).is_some());
        cache.remove(&a);
        assert!(cache.get(&a, &settled(&a)).is_none());
    }
}
