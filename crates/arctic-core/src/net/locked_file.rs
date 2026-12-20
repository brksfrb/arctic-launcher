//! Replacing a file that Windows holds open (a DLL loaded by a still-running `javaw.exe`, or a
//! file an antivirus is scanning). That is a local problem, not a network one: downloading the
//! same bytes again from another mirror cannot help.

use std::ffi::OsString;
use std::fs;
use std::io;
use std::path::{Path, PathBuf};
use std::time::{Duration, SystemTime, UNIX_EPOCH};

use crate::{Error, Result};

/// Infix of the names a locked file is renamed to: `ucrtbase.dll.old-<unix seconds>`.
const ASIDE: &str = ".old-";
/// Leftovers younger than this may still belong to a launch that is running right now.
const STALE_AFTER: Duration = Duration::from_secs(60);

/// `ERROR_ACCESS_DENIED` and `ERROR_SHARING_VIOLATION`.
fn is_lock_code(code: i32) -> bool {
    matches!(code, 5 | 32)
}

/// True when `e` says the file is held by something else (or may not be touched), not that it is
/// missing or the disk failed.
pub(crate) fn is_locked(e: &io::Error) -> bool {
    e.kind() == io::ErrorKind::PermissionDenied
        || (cfg!(windows) && e.raw_os_error().is_some_and(is_lock_code))
}

/// A failure that retrying, or another mirror, cannot fix.
pub(crate) fn is_local_lock(e: &Error) -> bool {
    match e {
        Error::FileLocked { .. } => true,
        Error::Io { source, .. } => is_locked(source),
        _ => false,
    }
}

fn sha1_matches(path: &Path, expected: &str) -> bool {
    super::sha1_file(path).is_ok_and(|sha| sha.eq_ignore_ascii_case(expected))
}

fn aside_name(dest: &Path, stamp: u64) -> PathBuf {
    let mut name: OsString = dest.file_name().unwrap_or_default().to_owned();
    name.push(format!("{ASIDE}{stamp}"));
    dest.with_file_name(name)
}

fn now_secs() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map_or(0, |d| d.as_secs())
}

/// Move the finished `part` over `dest`. When Windows refuses because `dest` is in use:
/// 1. `dest` already has the expected SHA-1: keep it and drop `part`;
/// 2. otherwise rename `dest` aside (allowed even for a loaded DLL), move `part` in, and leave
///    the old file for [`sweep_stale`];
/// 3. otherwise [`Error::FileLocked`].
///
/// A file whose hash does not match is never accepted. `rename` is injectable for tests.
pub(crate) fn place(
    part: &Path,
    dest: &Path,
    expected_sha1: Option<&str>,
    rename: &dyn Fn(&Path, &Path) -> io::Result<()>,
) -> Result<()> {
    let Err(first) = rename(part, dest) else {
        return Ok(());
    };
    if !is_locked(&first) {
        return Err(Error::io(dest, first));
    }
    log::warn!("{} is in use ({first}); trying to recover", dest.display());
    if expected_sha1.is_some_and(|sha| sha1_matches(dest, sha)) {
        log::info!("{} already has the expected content", dest.display());
        let _ = fs::remove_file(part);
        return Ok(());
    }
    let aside = aside_name(dest, now_secs());
    if let Err(e) = rename(dest, &aside) {
        log::warn!("couldn't move {} aside: {e}", dest.display());
        let _ = fs::remove_file(part);
        return Err(Error::FileLocked {
            path: dest.to_path_buf(),
        });
    }
    match rename(part, dest) {
        Ok(()) => {
            log::info!(
                "replaced {}; old copy kept as {}",
                dest.display(),
                aside.display()
            );
            Ok(())
        }
        Err(e) => {
            let _ = rename(&aside, dest);
            let _ = fs::remove_file(part);
            if is_locked(&e) {
                Err(Error::FileLocked {
                    path: dest.to_path_buf(),
                })
            } else {
                Err(Error::io(dest, e))
            }
        }
    }
}

/// [`place`] with the real file system.
pub(crate) fn place_file(part: &Path, dest: &Path, expected_sha1: Option<&str>) -> Result<()> {
    #[cfg(test)]
    if let Some(hook) = tests::HOOK.with(|h| h.borrow().clone()) {
        return place(part, dest, expected_sha1, &*hook);
    }
    place(part, dest, expected_sha1, &|from, to| fs::rename(from, to))
}

/// Best-effort removal of `*.old-<ts>` files left by [`place`], in `dir` and (when `deep`) all
/// folders under it. Files still locked, or younger than a minute, stay.
pub(crate) fn sweep_stale(dir: &Path, deep: bool) {
    sweep_older_than(dir, deep, STALE_AFTER);
}

pub(crate) fn sweep_older_than(dir: &Path, deep: bool, min_age: Duration) {
    let Ok(entries) = fs::read_dir(dir) else {
        return;
    };
    for entry in entries.flatten() {
        let path = entry.path();
        let Ok(kind) = entry.file_type() else {
            continue;
        };
        if kind.is_dir() {
            if deep {
                sweep_older_than(&path, deep, min_age);
            }
            continue;
        }
        let name = entry.file_name().to_string_lossy().into_owned();
        let Some((base, stamp)) = name.rsplit_once(ASIDE) else {
            continue;
        };
        let Ok(stamp) = stamp.parse::<u64>() else {
            continue;
        };
        if base.is_empty() || now_secs().saturating_sub(stamp) < min_age.as_secs() {
            continue;
        }
        if let Err(e) = fs::remove_file(&path) {
            log::debug!("{} is still in use: {e}", path.display());
        }
    }
}

#[cfg(test)]
pub(crate) mod tests {
    use super::*;
    use sha1::{Digest, Sha1};
    use std::cell::RefCell;
    use std::rc::Rc;

    type Rename = Rc<dyn Fn(&Path, &Path) -> io::Result<()>>;

    thread_local! {
        /// Replaces `fs::rename` in [`place_file`] on this thread.
        pub(crate) static HOOK: RefCell<Option<Rename>> = const { RefCell::new(None) };
    }

    /// Fails with `code` (Windows "access denied" / "sharing violation") for any rename that
    /// would replace a file named `locked`, like Windows does for a loaded DLL.
    pub(crate) fn lock_renames_of(locked: &'static str, code: i32) -> Rename {
        Rc::new(move |from, to| {
            let name = |p: &Path| p.file_name().unwrap().to_string_lossy().into_owned();
            if name(from) == locked || (name(to) == locked && to.exists()) {
                return Err(locked_error(code));
            }
            fs::rename(from, to)
        })
    }

    /// What a locked file looks like on any platform. Windows reports codes 5 and 32 (see
    /// `is_lock_code`); only code 5 maps to a portable kind, so tests use that kind for both.
    pub(crate) fn locked_error(_code: i32) -> io::Error {
        io::Error::from(io::ErrorKind::PermissionDenied)
    }

    fn sha(data: &[u8]) -> String {
        hex::encode(Sha1::digest(data))
    }

    fn files(dir: &Path) -> Vec<String> {
        let mut names: Vec<_> = fs::read_dir(dir)
            .unwrap()
            .map(|e| e.unwrap().file_name().to_string_lossy().into_owned())
            .collect();
        names.sort();
        names
    }

    #[test]
    fn recognises_lock_errors() {
        assert!(is_lock_code(5) && is_lock_code(32));
        assert!(!is_lock_code(2) && !is_lock_code(112));
        assert!(is_locked(&io::Error::from(io::ErrorKind::PermissionDenied)));
        assert!(!is_locked(&io::Error::from(io::ErrorKind::NotFound)));
        assert_eq!(is_locked(&io::Error::from_raw_os_error(32)), cfg!(windows));
        let io = Error::io("a", io::Error::from(io::ErrorKind::PermissionDenied));
        assert!(is_local_lock(&io));
        assert!(is_local_lock(&Error::FileLocked { path: "a".into() }));
        assert!(!is_local_lock(&Error::Http("503".into())));
        assert!(!is_local_lock(&Error::io(
            "a",
            io::ErrorKind::NotFound.into()
        )));
    }

    #[test]
    fn plain_rename_needs_no_recovery() {
        let dir = tempfile::tempdir().unwrap();
        let (part, dest) = (dir.path().join("a.dll.part"), dir.path().join("a.dll"));
        fs::write(&part, b"new").unwrap();
        fs::write(&dest, b"old").unwrap();
        place_file(&part, &dest, Some(&sha(b"new"))).unwrap();
        assert_eq!(fs::read(&dest).unwrap(), b"new");
        assert_eq!(files(dir.path()), ["a.dll"]);
    }

    #[test]
    fn locked_file_with_the_expected_hash_is_accepted() {
        for code in [5, 32] {
            let dir = tempfile::tempdir().unwrap();
            let (part, dest) = (dir.path().join("a.dll.part"), dir.path().join("a.dll"));
            fs::write(&part, b"good").unwrap();
            fs::write(&dest, b"good").unwrap();
            let rename = lock_renames_of("a.dll", code);
            place(&part, &dest, Some(&sha(b"good").to_uppercase()), &*rename).unwrap();
            assert_eq!(fs::read(&dest).unwrap(), b"good");
            assert_eq!(
                files(dir.path()),
                ["a.dll"],
                "part removed, nothing set aside"
            );
        }
    }

    #[test]
    fn locked_file_with_another_hash_is_renamed_aside() {
        let dir = tempfile::tempdir().unwrap();
        let (part, dest) = (dir.path().join("a.dll.part"), dir.path().join("a.dll"));
        fs::write(&part, b"new").unwrap();
        fs::write(&dest, b"old").unwrap();
        // Only replacing the file is refused, as for a loaded DLL; renaming it is allowed.
        let rename: Rename = Rc::new(|from, to| {
            if to.file_name().unwrap() == "a.dll" && to.exists() {
                return Err(locked_error(5));
            }
            fs::rename(from, to)
        });
        place(&part, &dest, Some(&sha(b"new")), &*rename).unwrap();
        assert_eq!(fs::read(&dest).unwrap(), b"new");
        let names = files(dir.path());
        assert_eq!(names.len(), 2, "{names:?}");
        let aside = dir.path().join(&names[1]);
        assert!(names[1].starts_with("a.dll.old-"));
        assert_eq!(fs::read(aside).unwrap(), b"old");
    }

    #[test]
    fn hash_mismatch_is_never_accepted_and_a_locked_file_reports_clearly() {
        for expected in [Some(sha(b"new")), None] {
            let dir = tempfile::tempdir().unwrap();
            let (part, dest) = (dir.path().join("a.dll.part"), dir.path().join("a.dll"));
            fs::write(&part, b"new").unwrap();
            fs::write(&dest, b"old").unwrap();
            let rename = lock_renames_of("a.dll", 32);
            let e = place(&part, &dest, expected.as_deref(), &*rename).unwrap_err();
            assert!(matches!(e, Error::FileLocked { .. }), "{e:?}");
            let text = e.to_string();
            assert!(text.contains("a.dll"), "{text}");
            assert!(text.contains("javaw.exe"), "{text}");
            assert!(text.contains("antivirus"), "{text}");
            assert!(text.contains("Repair Java runtime"), "{text}");
            assert_eq!(fs::read(&dest).unwrap(), b"old", "old file untouched");
            assert_eq!(files(dir.path()), ["a.dll"]);
        }
    }

    #[test]
    fn failed_move_after_aside_restores_the_old_file() {
        let dir = tempfile::tempdir().unwrap();
        let (part, dest) = (dir.path().join("a.dll.part"), dir.path().join("a.dll"));
        fs::write(&part, b"new").unwrap();
        fs::write(&dest, b"old").unwrap();
        let rename: Rename = Rc::new(|from, to| {
            if from.extension().is_some_and(|e| e == "part") {
                return Err(locked_error(5));
            }
            fs::rename(from, to)
        });
        let e = place(&part, &dest, None, &*rename).unwrap_err();
        assert!(matches!(e, Error::FileLocked { .. }));
        assert_eq!(fs::read(&dest).unwrap(), b"old");
        assert_eq!(files(dir.path()), ["a.dll"]);
    }

    #[test]
    fn other_rename_errors_are_plain_io_errors() {
        let dir = tempfile::tempdir().unwrap();
        let (part, dest) = (dir.path().join("a.part"), dir.path().join("a"));
        fs::write(&part, b"x").unwrap();
        let rename: Rename = Rc::new(|_, _| Err(io::ErrorKind::NotFound.into()));
        assert!(matches!(
            place(&part, &dest, None, &*rename),
            Err(Error::Io { .. })
        ));
    }

    #[test]
    fn sweep_removes_old_leftovers_only() {
        let dir = tempfile::tempdir().unwrap();
        let sub = dir.path().join("bin");
        fs::create_dir(&sub).unwrap();
        let fresh = format!("b.dll.old-{}", now_secs());
        for (folder, name) in [
            (dir.path(), "a.dll.old-100"),
            (dir.path(), "keep.txt"),
            (dir.path(), "odd.old-x"),
            (dir.path(), fresh.as_str()),
            (&sub, "c.dll.old-100"),
        ] {
            fs::write(folder.join(name), b"x").unwrap();
        }
        sweep_stale(dir.path(), false);
        assert!(
            sub.join("c.dll.old-100").exists(),
            "shallow sweep stays out of folders"
        );
        let mut left = vec!["bin", "keep.txt", fresh.as_str(), "odd.old-x"];
        left.sort();
        assert_eq!(files(dir.path()), left);
        sweep_stale(dir.path(), true);
        assert!(!sub.join("c.dll.old-100").exists());
        assert!(dir.path().join(&fresh).exists());
    }

    #[test]
    fn sweep_ignores_files_it_cannot_delete() {
        let dir = tempfile::tempdir().unwrap();
        // A folder with an old-looking name cannot be removed as a file; nothing may panic.
        fs::create_dir(dir.path().join("x.old-100")).unwrap();
        sweep_stale(dir.path(), true);
        assert!(dir.path().join("x.old-100").exists());
    }
}
