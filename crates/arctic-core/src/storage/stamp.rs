//! What was worked out from a file's bytes (its checksums, that it is a whole jar), kept between
//! launches: a file that is provably the one it was is not opened and read again.
//!
//! "The one it was" is its size, its modification time and the file system's own change time.
//! The last one is what makes this safe to go by: any write, rename or attribute change moves
//! it on, also when the modification time is put back afterwards, as archive and copy tools do.
//! A file system without one (FAT, exFAT) gets nothing kept: its files are read every time.

use std::collections::BTreeMap;
use std::fs::File;
use std::path::{Path, PathBuf};
use std::time::{Duration, SystemTime, UNIX_EPOCH};

use serde::de::DeserializeOwned;
use serde::{Deserialize, Serialize};

use super::{load_json, save_json};

/// Entries kept at most; a cache that grows past it starts over.
const MAX_ENTRIES: usize = 16 * 1024;

/// A regular file's size and times (nanoseconds since 1970).
#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize, Deserialize)]
pub struct FileStamp {
    size: u64,
    modified: u64,
    changed: u64,
}

impl FileStamp {
    /// The stamp of the file at `path` (through links). `None`: not a regular file, or its file
    /// system doesn't tell what is needed. The file's content is not opened.
    pub fn of(path: &Path) -> Option<Self> {
        #[cfg(windows)]
        {
            use std::os::windows::fs::OpenOptionsExt;
            // Asking for no more than its attributes: antivirus programs scan a file when its
            // content is opened, which is what makes a mods folder slow to go through.
            const FILE_READ_ATTRIBUTES: u32 = 0x80;
            let file = File::options()
                .access_mode(FILE_READ_ATTRIBUTES)
                .open(path)
                .ok()?;
            Self::of_open(&file)
        }
        #[cfg(not(windows))]
        Self::from_metadata(&std::fs::metadata(path).ok()?)
    }

    /// [`Self::of`] for a file that is open.
    pub fn of_open(file: &File) -> Option<Self> {
        let meta = file.metadata().ok()?;
        #[cfg(windows)]
        {
            let changed = windows_change_time(file)?;
            Self::new(&meta, changed)
        }
        #[cfg(not(windows))]
        Self::from_metadata(&meta)
    }

    #[cfg(not(windows))]
    fn from_metadata(meta: &std::fs::Metadata) -> Option<Self> {
        #[cfg(unix)]
        {
            use std::os::unix::fs::MetadataExt;
            let changed = u64::try_from(meta.ctime())
                .ok()?
                .checked_mul(1_000_000_000)?
                .checked_add(u64::try_from(meta.ctime_nsec()).ok()?)?;
            Self::new(meta, changed)
        }
        #[cfg(not(unix))]
        {
            let _ = meta;
            None
        }
    }

    fn new(meta: &std::fs::Metadata, changed: u64) -> Option<Self> {
        if !meta.is_file() || changed == 0 {
            return None;
        }
        Some(Self {
            size: meta.len(),
            modified: nanos(meta.modified().ok()?)?,
            changed,
        })
    }

    /// Whether the file was last touched at least `age` ago. Right after a write a second one can
    /// land in the same tick of the clock. A time ahead of the clock is never settled.
    pub fn settled(&self, age: Duration) -> bool {
        let Some(now) = nanos(SystemTime::now()) else {
            return false;
        };
        let age = u64::try_from(age.as_nanos()).unwrap_or(u64::MAX);
        now.checked_sub(self.modified.max(self.changed))
            .is_some_and(|since| since >= age)
    }
}

fn nanos(at: SystemTime) -> Option<u64> {
    u64::try_from(at.duration_since(UNIX_EPOCH).ok()?.as_nanos()).ok()
}

/// NTFS' change time, in nanoseconds since 1970.
#[cfg(windows)]
fn windows_change_time(file: &File) -> Option<u64> {
    use std::os::windows::io::AsRawHandle;
    use windows_sys::Win32::Storage::FileSystem::{
        FILE_BASIC_INFO, FileBasicInfo, GetFileInformationByHandleEx,
    };
    /// 100 ns ticks from 1601 (Windows) to 1970.
    const TO_1970: i64 = 116_444_736_000_000_000;

    let mut info = FILE_BASIC_INFO::default();
    // SAFETY: the handle stays open, and the size is that of the structure FileBasicInfo fills.
    let found = unsafe {
        GetFileInformationByHandleEx(
            file.as_raw_handle(),
            FileBasicInfo,
            (&raw mut info).cast(),
            std::mem::size_of::<FILE_BASIC_INFO>() as u32,
        )
    };
    if found == 0 || info.ChangeTime <= TO_1970 {
        return None;
    }
    u64::try_from(info.ChangeTime - TO_1970)
        .ok()?
        .checked_mul(100)
}

#[derive(Clone, Serialize, Deserialize)]
struct Entry<V> {
    stamp: FileStamp,
    value: V,
}

#[derive(Serialize, Deserialize)]
struct Stored<V> {
    /// What the values mean; those of another version are thrown away.
    version: String,
    files: BTreeMap<String, Entry<V>>,
}

/// Values worked out from files, by path, kept in a JSON file.
pub struct StampCache<V> {
    file: PathBuf,
    version: String,
    settle: Duration,
    files: BTreeMap<String, Entry<V>>,
    changed: bool,
}

impl<V: Clone + Serialize + DeserializeOwned> StampCache<V> {
    /// The cache kept in `file`: empty if it is missing, unreadable or of another `version`
    /// (change that whenever a value is worked out differently). Files touched within `settle`
    /// of being looked at are not kept.
    pub fn load(file: PathBuf, version: &str, settle: Duration) -> Self {
        let files = load_json::<Stored<V>>(&file)
            .ok()
            .flatten()
            .filter(|stored| stored.version == version)
            .map(|stored| stored.files)
            .unwrap_or_default();
        Self {
            file,
            version: version.to_owned(),
            settle,
            files,
            changed: false,
        }
    }

    pub fn file(&self) -> &Path {
        &self.file
    }

    #[cfg(any(windows, test))]
    pub fn settle(&self) -> Duration {
        self.settle
    }

    /// The value kept for `path`, if the file is still the one it was worked out from.
    pub fn get(&self, path: &Path, stamp: &FileStamp) -> Option<&V> {
        self.files
            .get(path.to_str()?)
            .filter(|entry| entry.stamp == *stamp)
            .map(|entry| &entry.value)
    }

    /// Keep `value`, worked out from `path` while it had `stamp`.
    pub fn insert(&mut self, path: &Path, stamp: FileStamp, value: V) {
        // A path that isn't text would share its replacement text with others.
        let Some(path) = path.to_str().filter(|_| stamp.settled(self.settle)) else {
            return;
        };
        self.files.insert(path.to_owned(), Entry { stamp, value });
        self.changed = true;
    }

    /// Forget the files directly in `dir` that `keep` doesn't want (gone from the folder).
    pub fn retain_in(&mut self, dir: &Path, keep: impl Fn(&Path) -> bool) {
        let before = self.files.len();
        self.files.retain(|path, _| {
            let path = Path::new(path);
            path.parent() != Some(dir) || keep(path)
        });
        self.changed |= self.files.len() != before;
    }

    /// Forget everything.
    pub fn clear(&mut self) {
        self.changed |= !self.files.is_empty();
        self.files.clear();
    }

    /// Write the cache back if anything changed. Best effort: one that can't be written only
    /// means the files are read again next time.
    pub fn save(&mut self) {
        if !std::mem::take(&mut self.changed) {
            return;
        }
        if self.files.len() > MAX_ENTRIES {
            self.files.clear();
        }
        let stored = Stored {
            version: self.version.clone(),
            files: std::mem::take(&mut self.files),
        };
        if let Err(e) = save_json(&self.file, &stored) {
            log::debug!("couldn't keep {}: {e}", self.file.display());
        }
        self.files = stored.files;
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn cache(dir: &Path, version: &str) -> StampCache<String> {
        StampCache::load(dir.join("cache.json"), version, Duration::ZERO)
    }

    #[test]
    fn a_value_is_kept_between_runs_until_the_file_changes() {
        let dir = tempfile::tempdir().unwrap();
        let file = dir.path().join("a.jar");
        std::fs::write(&file, b"one").unwrap();
        let stamp = FileStamp::of(&file).unwrap();
        assert_eq!(FileStamp::of_open(&File::open(&file).unwrap()), Some(stamp));
        let mut first = cache(dir.path(), "1");
        assert_eq!(first.get(&file, &stamp), None);
        first.insert(&file, stamp, "one".into());
        first.save();

        let later = cache(dir.path(), "1");
        assert_eq!(later.get(&file, &stamp).unwrap(), "one");
        std::fs::write(&file, b"three").unwrap();
        assert_eq!(later.get(&file, &FileStamp::of(&file).unwrap()), None);
        // Values of another version, or a damaged file: nothing is known.
        assert!(cache(dir.path(), "2").get(&file, &stamp).is_none());
        std::fs::write(dir.path().join("cache.json"), b"{ no").unwrap();
        assert!(cache(dir.path(), "1").get(&file, &stamp).is_none());
    }

    #[test]
    fn same_size_and_modification_time_do_not_hide_a_change() {
        let dir = tempfile::tempdir().unwrap();
        let file = dir.path().join("a.jar");
        std::fs::write(&file, b"one").unwrap();
        let stamp = FileStamp::of(&file).unwrap();
        std::thread::sleep(Duration::from_millis(30));
        std::fs::write(&file, b"two").unwrap();
        let open = File::options().write(true).open(&file).unwrap();
        open.set_modified(UNIX_EPOCH + Duration::from_nanos(stamp.modified))
            .unwrap();
        drop(open);
        let now = FileStamp::of(&file).unwrap();
        assert_eq!((now.size, now.modified), (stamp.size, stamp.modified));
        assert_ne!(now, stamp);
    }

    #[test]
    fn a_file_touched_just_now_is_not_kept_nor_is_a_folder_stamped() {
        let dir = tempfile::tempdir().unwrap();
        let file = dir.path().join("a.jar");
        std::fs::write(&file, b"one").unwrap();
        let stamp = FileStamp::of(&file).unwrap();
        let mut cache = StampCache::<String>::load(
            dir.path().join("cache.json"),
            "1",
            Duration::from_secs(3600),
        );
        cache.insert(&file, stamp, "one".into());
        assert_eq!(cache.get(&file, &stamp), None);
        assert_eq!(FileStamp::of(dir.path()), None);
        assert_eq!(FileStamp::of(&dir.path().join("missing")), None);
    }

    #[test]
    fn files_gone_from_a_folder_are_forgotten() {
        let dir = tempfile::tempdir().unwrap();
        let mods = dir.path().join("mods");
        std::fs::create_dir(&mods).unwrap();
        let files = [
            mods.join("a.jar"),
            mods.join("b.jar"),
            dir.path().join("c.jar"),
        ];
        let mut cache = cache(dir.path(), "1");
        for file in &files {
            std::fs::write(file, b"x").unwrap();
            cache.insert(file, FileStamp::of(file).unwrap(), "x".into());
        }
        cache.retain_in(&mods, |path| path == files[0]);
        let known = files.map(|f| cache.get(&f, &FileStamp::of(&f).unwrap()).is_some());
        assert_eq!(known, [true, false, true]);
    }
}
