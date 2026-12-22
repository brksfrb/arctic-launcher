//! Pre-launch repair of the loader's own jar caches (`.fabric/remappedJars`, `.fabric/processedMods`
//! for Fabric; `.cache/quilt_loader/...` and the older `.quilt_loader/...` for Quilt).
//!
//! Fabric Loader writes remapped jars there and reuses them on every later launch without
//! checking them. A launch killed mid-write leaves a truncated jar, and every launch after that
//! fails with `ZipException: zip END header not found` (crash #1155). Deleting the damaged jar
//! makes Fabric regenerate it.

use std::fs;
use std::path::Path;
use std::time::{Duration, SystemTime};

/// A jar changed this recently may be being written by a game that is running right now.
const RECENT: Duration = Duration::from_secs(10);
const MAX_DEPTH: usize = 4;

/// Cache roots under the game dir, as path components: Fabric / Legacy Fabric, current Quilt
/// (`.cache/quilt_loader`) and older Quilt (`.quilt_loader`).
const CACHE_ROOTS: [&[&str]; 3] = [
    &[".fabric"],
    &[".cache", "quilt_loader"],
    &[".quilt_loader"],
];

/// Delete damaged jars in the loader caches under `game_dir`. Best effort: never fails the launch.
/// Every path component is checked with `symlink_metadata`; a symlink is never followed.
pub(super) fn repair(game_dir: &Path) -> usize {
    let now = SystemTime::now();
    let mut removed = 0;
    for components in CACHE_ROOTS {
        let mut root = game_dir.to_path_buf();
        let mut real = true;
        for c in components {
            root.push(c);
            if !is_real_dir(&root) {
                real = false;
                break;
            }
        }
        if !real {
            continue;
        }
        for name in ["remappedJars", "processedMods"] {
            let dir = root.join(name);
            if is_real_dir(&dir) {
                removed += scan(&dir, now, 0);
            }
        }
    }
    removed
}

/// A directory that is not a symlink (a symlink is never followed).
fn is_real_dir(path: &Path) -> bool {
    fs::symlink_metadata(path).is_ok_and(|m| m.file_type().is_dir())
}

fn scan(dir: &Path, now: SystemTime, depth: usize) -> usize {
    let Ok(entries) = fs::read_dir(dir) else {
        return 0;
    };
    let mut removed = 0;
    for entry in entries.flatten() {
        // `DirEntry::file_type` does not follow symlinks.
        let Ok(kind) = entry.file_type() else {
            continue;
        };
        let path = entry.path();
        if kind.is_dir() {
            if depth < MAX_DEPTH {
                removed += scan(&path, now, depth + 1);
            }
        } else if kind.is_file() && is_jar(&path) && remove_if_damaged(&path, now) {
            removed += 1;
        }
    }
    removed
}

fn is_jar(path: &Path) -> bool {
    path.extension()
        .is_some_and(|e| e.eq_ignore_ascii_case("jar"))
}

fn remove_if_damaged(path: &Path, now: SystemTime) -> bool {
    let Ok(meta) = fs::symlink_metadata(path) else {
        return false;
    };
    if !meta.file_type().is_file() {
        return false;
    }
    // Trade-off: a jar written in the last few seconds may belong to a game that is running right
    // now (a second instance on this directory), and deleting it would break that game. The cost
    // is that a jar truncated by a crash seconds ago is only repaired on the launch after this one.
    if meta
        .modified()
        .ok()
        .and_then(|m| now.duration_since(m).ok())
        .is_some_and(|age| age < RECENT)
    {
        log::debug!(
            "skipped loader cache jar {}: modified in the last {} s",
            path.display(),
            RECENT.as_secs()
        );
        return false;
    }
    let Ok(file) = fs::File::open(path) else {
        return false;
    };
    let valid = zip::ZipArchive::new(file).is_ok();
    if valid {
        return false;
    }
    match fs::remove_file(path) {
        Ok(()) => {
            log::warn!(
                "removed damaged loader cache jar {} so the loader regenerates it",
                path.display()
            );
            true
        }
        Err(e) => {
            log::warn!(
                "could not remove damaged loader cache jar {}: {e}",
                path.display()
            );
            false
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::io::Write;

    fn valid_jar(path: &Path) {
        fs::create_dir_all(path.parent().unwrap()).unwrap();
        let mut zip = zip::ZipWriter::new(fs::File::create(path).unwrap());
        zip.start_file("a.txt", zip::write::SimpleFileOptions::default())
            .unwrap();
        zip.write_all(b"hello world hello world").unwrap();
        zip.finish().unwrap();
    }

    fn broken(path: &Path) {
        fs::create_dir_all(path.parent().unwrap()).unwrap();
        let tmp = path.with_extension("tmp-src");
        valid_jar(&tmp);
        let bytes = fs::read(&tmp).unwrap();
        fs::remove_file(&tmp).unwrap();
        fs::write(path, &bytes[..bytes.len() / 2]).unwrap();
    }

    fn age(path: &Path) {
        let old = SystemTime::now() - Duration::from_secs(3600);
        fs::File::options()
            .write(true)
            .open(path)
            .unwrap()
            .set_modified(old)
            .unwrap();
    }

    #[test]
    fn removes_truncated_jars_only() {
        let t = tempfile::tempdir().unwrap();
        let f = t.path().join(".fabric");
        let bad1 = f.join("remappedJars/minecraft-1.20.1-0.20.1/client-intermediary.jar");
        let bad2 = f.join("processedMods/Some.JAR");
        let empty = f.join("processedMods/empty.jar");
        let good1 = f.join("remappedJars/minecraft-1.20.1-0.20.1/client-named.jar");
        let good2 = f.join("processedMods/ok.jar");
        let text = f.join("remappedJars/readme.txt");
        let other = f.join("other/broken.jar");
        broken(&bad1);
        broken(&bad2);
        fs::write(&empty, b"").unwrap();
        valid_jar(&good1);
        valid_jar(&good2);
        fs::write(&text, b"not a jar").unwrap();
        broken(&other);
        let outside = t.path().join("mods/broken.jar");
        broken(&outside);
        for p in [&bad1, &bad2, &empty, &good1, &good2, &other, &outside] {
            age(p);
        }
        assert_eq!(repair(t.path()), 3);
        assert!(!bad1.exists() && !bad2.exists() && !empty.exists());
        assert!(good1.exists() && good2.exists() && text.exists());
        assert!(other.exists() && outside.exists());
    }

    #[test]
    fn missing_dirs_are_fine() {
        let t = tempfile::tempdir().unwrap();
        assert_eq!(repair(t.path()), 0);
        fs::create_dir_all(t.path().join(".fabric")).unwrap();
        assert_eq!(repair(t.path()), 0);
    }

    #[test]
    fn recently_written_jar_is_kept() {
        let t = tempfile::tempdir().unwrap();
        let jar = t.path().join(".fabric/remappedJars/v/client.jar");
        broken(&jar);
        assert_eq!(repair(t.path()), 0);
        assert!(jar.exists());
    }

    #[cfg(unix)]
    #[test]
    fn symlinks_are_not_followed() {
        use std::os::unix::fs::symlink;
        let t = tempfile::tempdir().unwrap();
        let outside = t.path().join("outside");
        let corrupt = outside.join("corrupt.jar");
        let inner = outside.join("dir/inner.jar");
        broken(&corrupt);
        broken(&inner);
        age(&corrupt);
        age(&inner);
        let game = t.path().join("game");
        let remapped = game.join(".fabric/remappedJars");
        fs::create_dir_all(&remapped).unwrap();
        symlink(&corrupt, remapped.join("link.jar")).unwrap();
        symlink(outside.join("dir"), remapped.join("linkdir")).unwrap();
        // The whole processedMods dir is a symlink.
        symlink(&outside, game.join(".fabric/processedMods")).unwrap();
        assert_eq!(repair(&game), 0);
        assert!(corrupt.exists() && inner.exists());
        assert!(fs::symlink_metadata(remapped.join("link.jar")).is_ok());
        assert!(fs::symlink_metadata(remapped.join("linkdir")).is_ok());
        // A symlinked .fabric is skipped too.
        let game2 = t.path().join("game2");
        fs::create_dir_all(&game2).unwrap();
        symlink(game.join(".fabric"), game2.join(".fabric")).unwrap();
        assert_eq!(repair(&game2), 0);
    }

    #[test]
    fn quilt_caches_are_repaired() {
        let t = tempfile::tempdir().unwrap();
        let q = t.path().join(".cache/quilt_loader");
        let old = t.path().join(".quilt_loader");
        let bad1 = q.join("remappedJars/minecraft-1.20.1/client.jar");
        let bad2 = q.join("processedMods/m.jar");
        let bad3 = old.join("remappedJars/v/client.jar");
        let good1 = q.join("remappedJars/minecraft-1.20.1/ok.jar");
        let good2 = old.join("processedMods/ok.jar");
        let other = q.join("other/broken.jar");
        let cache_other = t.path().join(".cache/remappedJars/broken.jar");
        for p in [&bad1, &bad2, &bad3, &other, &cache_other] {
            broken(p);
        }
        valid_jar(&good1);
        valid_jar(&good2);
        for p in [&bad1, &bad2, &bad3, &good1, &good2, &other, &cache_other] {
            age(p);
        }
        assert_eq!(repair(t.path()), 3);
        assert!(!bad1.exists() && !bad2.exists() && !bad3.exists());
        assert!(good1.exists() && good2.exists() && other.exists() && cache_other.exists());
    }

    #[cfg(unix)]
    #[test]
    fn symlinked_quilt_dirs_are_not_followed() {
        use std::os::unix::fs::symlink;
        let t = tempfile::tempdir().unwrap();
        let outside = t.path().join("outside");
        let a = outside.join("quilt_loader/remappedJars/a.jar");
        let b = outside.join("remappedJars/b.jar");
        broken(&a);
        broken(&b);
        age(&a);
        age(&b);
        // `.cache` itself is a symlink.
        let g1 = t.path().join("g1");
        fs::create_dir_all(&g1).unwrap();
        symlink(&outside, g1.join(".cache")).unwrap();
        assert_eq!(repair(&g1), 0);
        // `.cache/quilt_loader` is a symlink.
        let g2 = t.path().join("g2");
        fs::create_dir_all(g2.join(".cache")).unwrap();
        symlink(outside.join("quilt_loader"), g2.join(".cache/quilt_loader")).unwrap();
        assert_eq!(repair(&g2), 0);
        // `.quilt_loader` is a symlink.
        let g3 = t.path().join("g3");
        fs::create_dir_all(&g3).unwrap();
        symlink(&outside, g3.join(".quilt_loader")).unwrap();
        assert_eq!(repair(&g3), 0);
        assert!(a.exists() && b.exists());
    }
}
