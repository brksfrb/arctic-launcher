//! The built-in Arctic instance takes no mods of the player's: Arctic Client and the Performance
//! mods are all it runs. Mods that were already in its folder are kept (never deleted) but put
//! aside at launch as `*.jar.disabled`, which loaders ignore.

use std::path::{Path, PathBuf};

use super::files;
use crate::Result;
use crate::error::IoContext;
use crate::instances::Instance;

/// Why a mod can't be added, for CLI and API errors (the app shows a localized note instead).
pub const BLOCKED: &str = "The built-in Arctic instance doesn't take mods. Make a Fabric instance with Arctic Client on to use your own.";

/// Refuses anything that would add a mod to `instance` when it is the built-in Arctic instance.
pub fn ensure_allows_user_mods(instance: &Instance) -> Result<()> {
    if instance.is_default() {
        Err(crate::Error::Other(BLOCKED.to_owned()))
    } else {
        Ok(())
    }
}

fn is_ours(base: &str, ours: &[String]) -> bool {
    base == crate::arctic_mod::FILE_NAME
        || base == super::polarium::FILE_NAME
        || base == super::slim_api::STUB
        || ours.iter().any(|f| f == base)
}

/// The launcher's own jars in `game_dir`: the Performance set (with its dependencies) and the
/// Fabric API modules the cut-down API put beside it (those are written fresh at every start,
/// so they must never be mistaken for the player's).
fn launcher_files(game_dir: &Path) -> Vec<String> {
    let mut ours = super::performance::installed_files(game_dir);
    ours.extend(super::slim_api::generated_files(&game_dir.join("mods")));
    ours
}

/// Whether the jar `file_name` (with or without `.disabled`) is the launcher's own in `game_dir`:
/// the Arctic Client, Polarium, the slimmed API's stand-in and modules or a Performance mod.
pub fn is_launcher_file(game_dir: &Path, file_name: &str) -> bool {
    is_ours(files::base_name(file_name), &launcher_files(game_dir))
}

/// What of `files` (a scan of `game_dir`'s `mods/`) is the player's: the launcher's own jars left out.
pub fn user_mods(game_dir: &Path, files: Vec<super::ModFile>) -> Vec<super::ModFile> {
    let ours = launcher_files(game_dir);
    files
        .into_iter()
        .filter(|f| !is_ours(&f.file_name, &ours))
        .collect()
}

/// Where copies that differ from the one already put aside go (outside `mods/`, so loaders never
/// see them and nothing is lost).
pub fn backup_dir(game_dir: &Path) -> PathBuf {
    game_dir.join(".arctic").join("disabled-backup")
}

fn same_content(a: &Path, b: &Path) -> bool {
    let (Ok(ma), Ok(mb)) = (std::fs::metadata(a), std::fs::metadata(b)) else {
        return false;
    };
    if ma.len() != mb.len() {
        return false;
    }
    match (std::fs::read(a), std::fs::read(b)) {
        (Ok(x), Ok(y)) => x == y,
        _ => false,
    }
}

/// Moves `from` into the backup folder under a name that is free there.
fn back_up(game_dir: &Path, from: &Path) -> Result<()> {
    let dir = backup_dir(game_dir);
    std::fs::create_dir_all(&dir).at(&dir)?;
    let name = from
        .file_name()
        .map(|n| n.to_string_lossy().into_owned())
        .unwrap_or_default();
    let mut to = dir.join(&name);
    let mut n = 1;
    while to.exists() {
        n += 1;
        to = dir.join(format!("{n}-{name}"));
    }
    std::fs::rename(from, &to).at(&to)
}

/// `x.jar.7.disabled` -> `x.jar`: the numbered copies older launchers piled up.
fn numbered_copy_of(name: &str) -> Option<&str> {
    let rest = name.strip_suffix(".disabled")?;
    let (base, n) = rest.rsplit_once('.')?;
    (base.ends_with(".jar") && !n.is_empty() && n.bytes().all(|b| b.is_ascii_digit()))
        .then_some(base)
}

/// A file's size and the SHA-1 of its bytes.
type SizeAndDigest = (u64, [u8; 20]);

/// A file's size and the SHA-1 of its bytes, read once and never held in memory whole.
fn size_and_digest(path: &Path) -> Option<SizeAndDigest> {
    use sha1::{Digest, Sha1};
    use std::io::Read;
    let mut file = std::fs::File::open(path).ok()?;
    let mut hasher = Sha1::new();
    let mut chunk = vec![0u8; 64 * 1024];
    let mut size = 0u64;
    loop {
        let read = file.read(&mut chunk).ok()?;
        if read == 0 {
            break;
        }
        hasher.update(&chunk[..read]);
        size += read as u64;
    }
    Some((size, hasher.finalize().into()))
}

/// Gives `copy` the name `plain` only if nothing has that name (a hard link never replaces a
/// file, a rename would): another thread may have put a file there meanwhile.
fn take_free_name(copy: &Path, plain: &Path) -> std::io::Result<()> {
    match std::fs::hard_link(copy, plain) {
        Ok(()) => std::fs::remove_file(copy),
        Err(e) if e.kind() == std::io::ErrorKind::AlreadyExists => Err(e),
        // A file system without hard links (exFAT): the name was free a moment ago.
        Err(_) if !plain.exists() => std::fs::rename(copy, plain),
        Err(e) => Err(e),
    }
}

/// Folders being tidied right now, so two starts never work on one at once.
static TIDYING: std::sync::Mutex<Vec<PathBuf>> = std::sync::Mutex::new(Vec::new());

/// [`tidy_numbered_copies`] on a thread of its own, when there is something to tidy.
///
/// It reads every piled-up copy, and a folder old launchers used for weeks holds hundreds of
/// them, each one also looked at by a virus scanner as it is opened: done before the start it
/// held Play for 20 seconds (464 copies) under a label of the step before it. Nothing a start
/// does depends on it, since loaders never look at `.disabled` files.
pub fn tidy_numbered_copies_later(game_dir: &Path) {
    let mods_dir = game_dir.join("mods");
    let any = std::fs::read_dir(&mods_dir).is_ok_and(|entries| {
        entries
            .flatten()
            .any(|e| numbered_copy_of(&e.file_name().to_string_lossy()).is_some())
    });
    if !any {
        return;
    }
    let game_dir = game_dir.to_path_buf();
    {
        let mut tidying = TIDYING.lock().unwrap_or_else(|e| e.into_inner());
        if tidying.contains(&game_dir) {
            return;
        }
        tidying.push(game_dir.clone());
    }
    let work = move || {
        let started = std::time::Instant::now();
        if let Err(e) = tidy_numbered_copies(&game_dir) {
            log::warn!("tidying disabled jar copies failed: {e}");
        }
        let took = started.elapsed();
        if took >= std::time::Duration::from_millis(500) {
            log::info!(
                "tidying disabled jar copies took {} ms (in the background, the start did not wait for it)",
                took.as_millis()
            );
        }
        TIDYING
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .retain(|dir| dir != &game_dir);
    };
    if let Err(e) = std::thread::Builder::new()
        .name("tidy-disabled-jars".into())
        .spawn(work)
    {
        log::warn!("tidying disabled jar copies not started: {e}");
    }
}

/// Settles the numbered `.jar.N.disabled` piles old launchers left: a copy with exactly the
/// same bytes as the plain `.jar.disabled` is a provable duplicate and is deleted; one that
/// differs (or has no plain copy to compare with) is moved to [`backup_dir`], never deleted.
/// Returns (deleted duplicates, moved to the backup).
///
/// Each file is read once at most: the plain copy once for all of its numbered ones, and a
/// numbered one only when its size is the plain one's (another size is another file).
///
/// Purely cosmetic, so it never fails a start: an entry that can't be handled (a file locked by
/// Windows or an antivirus) is logged and left for the next start.
pub fn tidy_numbered_copies(game_dir: &Path) -> Result<(usize, usize)> {
    let mods_dir = game_dir.join("mods");
    let Ok(entries) = std::fs::read_dir(&mods_dir) else {
        return Ok((0, 0));
    };
    let mut numbered: Vec<(String, String)> = entries
        .flatten()
        .filter(|e| e.path().is_file())
        .filter_map(|e| {
            let name = e.file_name().to_string_lossy().into_owned();
            let base = numbered_copy_of(&name)?.to_owned();
            Some((base, name))
        })
        .collect();
    numbered.sort();
    let (mut deleted, mut moved) = (0, 0);
    // The plain copy of the base being worked on (the list is sorted by base), read once.
    let mut plain_of: Option<(String, Option<SizeAndDigest>)> = None;
    for (base, name) in numbered {
        let copy = mods_dir.join(&name);
        let plain = mods_dir.join(format!("{base}.disabled"));
        if !plain.exists() {
            // Nothing to compare with: the first one becomes the plain copy.
            if let Err(e) = take_free_name(&copy, &plain).at(&plain) {
                log::warn!("disabled jar copy left as is: {e}");
            }
            plain_of = None;
            continue;
        }
        if plain_of.as_ref().is_none_or(|(known, _)| *known != base) {
            let read = plain.is_file().then(|| size_and_digest(&plain)).flatten();
            plain_of = Some((base.clone(), read));
        }
        let plain_read = plain_of.as_ref().and_then(|(_, read)| *read);
        let same = plain_read.is_some_and(|(size, digest)| {
            std::fs::metadata(&copy).is_ok_and(|meta| meta.len() == size)
                && size_and_digest(&copy) == Some((size, digest))
        });
        if same {
            match std::fs::remove_file(&copy).at(&copy) {
                Ok(()) => deleted += 1,
                Err(e) => log::warn!("disabled jar copy left as is: {e}"),
            }
        } else {
            match back_up(game_dir, &copy) {
                Ok(()) => moved += 1,
                Err(e) => log::warn!("disabled jar copy left as is: {e}"),
            }
        }
    }
    if deleted + moved > 0 {
        log::info!(
            "Arctic instance: {deleted} duplicate disabled jar(s) removed, {moved} different one(s) moved to {}",
            backup_dir(game_dir).display()
        );
    }
    Ok((deleted, moved))
}

/// Puts aside every jar in `game_dir`'s `mods/` that isn't the launcher's own (renamed to
/// `*.jar.disabled`, nothing deleted). Returns the file names put aside by this call.
///
/// A `.disabled` copy of the same name never piles up: an identical one just lets the new jar
/// go (it is a duplicate), a different one is moved to [`backup_dir`] and replaced.
pub fn disable_user_mods(game_dir: &Path) -> Result<Vec<String>> {
    let mods_dir = game_dir.join("mods");
    let Ok(entries) = std::fs::read_dir(&mods_dir) else {
        return Ok(Vec::new());
    };
    let ours = launcher_files(game_dir);
    let mut put_aside = Vec::new();
    for entry in entries.flatten() {
        let name = entry.file_name().to_string_lossy().into_owned();
        if !name.ends_with(".jar") || is_ours(&name, &ours) || !entry.path().is_file() {
            continue;
        }
        let aside = mods_dir.join(format!("{name}.disabled"));
        if aside.exists() {
            if same_content(&entry.path(), &aside) {
                std::fs::remove_file(entry.path()).at(entry.path())?;
                put_aside.push(name);
                continue;
            }
            back_up(game_dir, &aside)?;
        }
        std::fs::rename(entry.path(), &aside).at(&aside)?;
        put_aside.push(name);
    }
    put_aside.sort();
    if !put_aside.is_empty() {
        log::info!(
            "Arctic instance: {} of the player's mods put aside (kept as .disabled): {}",
            put_aside.len(),
            put_aside.join(", ")
        );
    }
    Ok(put_aside)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn jar(dir: &Path, name: &str, body: &str) {
        std::fs::create_dir_all(dir).unwrap();
        std::fs::write(dir.join(name), body).unwrap();
    }

    #[test]
    fn only_the_builtin_instance_refuses_user_mods() {
        let arctic = Instance::arctic_default();
        assert!(ensure_allows_user_mods(&arctic).is_err());
        let mut plain = arctic.clone();
        plain.builtin = false;
        assert!(ensure_allows_user_mods(&plain).is_ok());
    }

    #[test]
    fn users_mods_are_put_aside_and_kept_and_the_launchers_stay() {
        let game = tempfile::tempdir().unwrap();
        let mods = game.path().join("mods");
        jar(&mods, crate::arctic_mod::FILE_NAME, "client");
        jar(&mods, super::super::polarium::FILE_NAME, "polarium");
        jar(&mods, "sodium-fabric.jar", "perf");
        jar(&mods, "player-mod.jar", "theirs");
        jar(&mods, "other.jar", "theirs too");
        jar(&mods, "already.jar.disabled", "off");
        jar(&mods, "notes.txt", "x");
        std::fs::write(
            game.path().join("arctic-performance.json"),
            r#"{"mods":[{"project_id":"AANobbMI","version_id":"v","title":"Sodium","version_number":"1","file_name":"sodium-fabric.jar"}]}"#,
        )
        .unwrap();

        let aside = disable_user_mods(game.path()).unwrap();
        assert_eq!(aside, ["other.jar", "player-mod.jar"]);
        for kept in [
            crate::arctic_mod::FILE_NAME,
            super::super::polarium::FILE_NAME,
            "sodium-fabric.jar",
            "notes.txt",
            "already.jar.disabled",
            "player-mod.jar.disabled",
            "other.jar.disabled",
        ] {
            assert!(mods.join(kept).is_file(), "{kept}");
        }
        assert_eq!(
            std::fs::read_to_string(mods.join("player-mod.jar.disabled")).unwrap(),
            "theirs"
        );
        assert!(!mods.join("player-mod.jar").exists());
        // Nothing left to put aside the second time.
        assert!(disable_user_mods(game.path()).unwrap().is_empty());
    }

    #[test]
    fn a_different_disabled_copy_is_backed_up_not_overwritten_or_numbered() {
        let game = tempfile::tempdir().unwrap();
        let mods = game.path().join("mods");
        jar(&mods, "twice.jar", "new");
        jar(&mods, "twice.jar.disabled", "old");
        assert_eq!(disable_user_mods(game.path()).unwrap(), ["twice.jar"]);
        assert_eq!(
            std::fs::read_to_string(mods.join("twice.jar.disabled")).unwrap(),
            "new"
        );
        assert!(!mods.join("twice.jar.2.disabled").exists());
        assert!(!mods.join("twice.jar").exists());
        assert_eq!(
            std::fs::read_to_string(backup_dir(game.path()).join("twice.jar.disabled")).unwrap(),
            "old"
        );
    }

    #[test]
    fn repeated_syncs_never_pile_up_numbered_copies() {
        let game = tempfile::tempdir().unwrap();
        let mods = game.path().join("mods");
        for _ in 0..6 {
            jar(&mods, "player.jar", "same bytes");
            disable_user_mods(game.path()).unwrap();
        }
        let names: Vec<_> = std::fs::read_dir(&mods)
            .unwrap()
            .flatten()
            .map(|e| e.file_name().to_string_lossy().into_owned())
            .collect();
        assert_eq!(names, ["player.jar.disabled"]);
    }

    #[test]
    fn the_cut_down_api_modules_are_the_launchers_and_stay_put() {
        // The cut-down Fabric API writes module jars (named fabric-api-*) beside the stand-in
        // and records them: they are not the player's, whatever they are called.
        let game = tempfile::tempdir().unwrap();
        let mods = game.path().join("mods");
        jar(&mods, "fabric-api-base-0.4.jar", "module");
        jar(&mods, "player-mod.jar", "theirs");
        std::fs::write(
            mods.join(".arctic-slim-api.json"),
            r#"{"original":"fabric-api-0.1.jar","added":["fabric-api-base-0.4.jar","fabric-api-stub.jar"],"signature":"","stub_version":4}"#,
        )
        .unwrap();
        assert_eq!(disable_user_mods(game.path()).unwrap(), ["player-mod.jar"]);
        assert!(mods.join("fabric-api-base-0.4.jar").is_file());
        assert!(is_launcher_file(game.path(), "fabric-api-base-0.4.jar"));
    }

    #[test]
    fn a_start_does_not_wait_for_the_pile_and_it_is_settled_in_the_background() {
        let game = tempfile::tempdir().unwrap();
        let mods = game.path().join("mods");
        jar(&mods, "fabric-api-base-0.4.jar.disabled", "module");
        for n in 2..=40 {
            jar(
                &mods,
                &format!("fabric-api-base-0.4.jar.{n}.disabled"),
                "module",
            );
        }
        jar(&mods, "fabric-api-base-0.4.jar.41.disabled", "different");
        let numbered = || {
            std::fs::read_dir(&mods)
                .unwrap()
                .flatten()
                .filter(|e| numbered_copy_of(&e.file_name().to_string_lossy()).is_some())
                .count()
        };
        // What a start runs before the game: the pile is not its business.
        assert!(disable_user_mods(game.path()).unwrap().is_empty());
        assert_eq!(numbered(), 40);
        tidy_numbered_copies_later(game.path());
        // A second request while the first is at work is fine.
        tidy_numbered_copies_later(game.path());
        let waited = std::time::Instant::now();
        while numbered() > 0 && waited.elapsed().as_secs() < 20 {
            std::thread::sleep(std::time::Duration::from_millis(10));
        }
        assert_eq!(numbered(), 0);
        assert_eq!(
            std::fs::read_to_string(mods.join("fabric-api-base-0.4.jar.disabled")).unwrap(),
            "module"
        );
        assert_eq!(
            std::fs::read_to_string(
                backup_dir(game.path()).join("fabric-api-base-0.4.jar.41.disabled")
            )
            .unwrap(),
            "different"
        );
    }

    #[test]
    fn a_numbered_copy_never_takes_a_name_that_is_in_use() {
        let dir = tempfile::tempdir().unwrap();
        let (copy, plain) = (
            dir.path().join("a.jar.2.disabled"),
            dir.path().join("a.jar.disabled"),
        );
        std::fs::write(&copy, "copy").unwrap();
        std::fs::write(&plain, "already here").unwrap();
        assert!(take_free_name(&copy, &plain).is_err());
        assert_eq!(std::fs::read_to_string(&plain).unwrap(), "already here");
        assert_eq!(std::fs::read_to_string(&copy).unwrap(), "copy");
        std::fs::remove_file(&plain).unwrap();
        take_free_name(&copy, &plain).unwrap();
        assert_eq!(std::fs::read_to_string(&plain).unwrap(), "copy");
        assert!(!copy.exists());
    }

    #[test]
    fn an_existing_pile_is_cleaned_safely() {
        let game = tempfile::tempdir().unwrap();
        let mods = game.path().join("mods");
        jar(&mods, "fabric-api-base-0.4.jar.disabled", "module");
        for n in 2..=25 {
            jar(
                &mods,
                &format!("fabric-api-base-0.4.jar.{n}.disabled"),
                "module",
            );
        }
        // A numbered copy that differs from the plain one might be something else: kept.
        jar(&mods, "fabric-api-base-0.4.jar.26.disabled", "different");
        // A numbered copy with nothing plain to compare with becomes the plain one.
        jar(&mods, "lonely.jar.3.disabled", "alone");
        // Things that only look similar are not touched.
        jar(&mods, "notes.2.disabled", "x");
        jar(&mods, "mod-1.2.jar", "player jar, handled as a player mod");
        let (deleted, moved) = tidy_numbered_copies(game.path()).unwrap();
        assert_eq!((deleted, moved), (24, 1));
        let mut names: Vec<_> = std::fs::read_dir(&mods)
            .unwrap()
            .flatten()
            .map(|e| e.file_name().to_string_lossy().into_owned())
            .collect();
        names.sort();
        assert_eq!(
            names,
            [
                "fabric-api-base-0.4.jar.disabled",
                "lonely.jar.disabled",
                "mod-1.2.jar",
                "notes.2.disabled"
            ]
        );
        assert_eq!(
            std::fs::read_to_string(
                backup_dir(game.path()).join("fabric-api-base-0.4.jar.26.disabled")
            )
            .unwrap(),
            "different"
        );
        // Run again: nothing more to do.
        assert_eq!(tidy_numbered_copies(game.path()).unwrap(), (0, 0));
    }

    #[test]
    fn a_cleanup_entry_that_fails_does_not_fail_the_launch_prep() {
        let game = tempfile::tempdir().unwrap();
        let mods = game.path().join("mods");
        jar(&mods, "player-mod.jar", "theirs");
        jar(&mods, "old.jar.disabled", "one");
        jar(&mods, "old.jar.2.disabled", "two");
        // The backup folder can't be made (a file is in its way): moving the differing
        // numbered copy fails, which must only be logged.
        std::fs::create_dir_all(game.path().join(".arctic")).unwrap();
        std::fs::write(backup_dir(game.path()), "in the way").unwrap();
        assert_eq!(tidy_numbered_copies(game.path()).unwrap(), (0, 0));
        assert_eq!(disable_user_mods(game.path()).unwrap(), ["player-mod.jar"]);
        // The put-aside itself still happened; the copy stays for a later start.
        assert!(mods.join("player-mod.jar.disabled").is_file());
        assert!(mods.join("old.jar.2.disabled").is_file());
    }

    #[test]
    fn the_listing_leaves_out_the_launchers_own_jars() {
        let game = tempfile::tempdir().unwrap();
        let mods = game.path().join("mods");
        jar(&mods, crate::arctic_mod::FILE_NAME, "client");
        jar(&mods, "sodium-fabric.jar", "perf");
        jar(&mods, "player-mod.jar.disabled", "theirs");
        std::fs::write(
            game.path().join("arctic-performance.json"),
            r#"{"mods":[{"project_id":"AANobbMI","version_id":"v","title":"Sodium","version_number":"1","file_name":"sodium-fabric.jar"}]}"#,
        )
        .unwrap();
        let listed = super::super::list(&mods, &game.path().join("none.json")).unwrap();
        let names: Vec<_> = user_mods(game.path(), listed)
            .into_iter()
            .map(|f| f.file_name)
            .collect();
        assert_eq!(names, ["player-mod.jar"]);
    }

    #[test]
    fn the_slimmed_fabric_api_modules_stay() {
        let game = tempfile::tempdir().unwrap();
        let mods = game.path().join("mods");
        jar(&mods, super::super::slim_api::STUB, "stub");
        jar(&mods, "fabric-api-base-2.0.5.jar", "module");
        jar(&mods, "player-mod.jar", "theirs");
        std::fs::write(
            mods.join(".arctic-slim-api.json"),
            r#"{"original":"fabric-api-0.1.jar","added":["fabric-api-base-2.0.5.jar","fabric-api-stub.jar"],"signature":"s","stub_version":4}"#,
        )
        .unwrap();
        assert_eq!(disable_user_mods(game.path()).unwrap(), ["player-mod.jar"]);
        assert!(mods.join("fabric-api-base-2.0.5.jar").is_file());
        assert!(is_launcher_file(game.path(), "fabric-api-base-2.0.5.jar"));
        // A second start finds nothing more to put aside.
        assert!(disable_user_mods(game.path()).unwrap().is_empty());
    }

    #[test]
    fn a_missing_mods_folder_is_fine() {
        let game = tempfile::tempdir().unwrap();
        assert!(disable_user_mods(game.path()).unwrap().is_empty());
    }
}
