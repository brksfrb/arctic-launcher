//! The build identity of a managed Java runtime: which Java build its files belong to.
//!
//! `JAVA_VERSION` alone ("25.0.1") is the same for two builds of one release, so a runtime whose
//! JVM library comes from one build and whose class library (`lib/modules`) from another looks
//! sound by version. The identity adds the whole `release` file and the size and time of the two
//! files that carry the build: the JVM library and `lib/modules`.

use std::fs;
use std::path::{Path, PathBuf};
use std::time::UNIX_EPOCH;

use crate::java::file_metadata;

const JVM_LIBRARIES: [&str; 3] = [
    "bin/server/jvm.dll",
    "lib/server/libjvm.so",
    "lib/server/libjvm.dylib",
];
const MODULES: &str = "lib/modules";

/// A file's size and modification time (whole seconds and nanoseconds since the epoch).
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
struct Stamp {
    len: u64,
    modified: Option<(u64, u32)>,
}

impl Stamp {
    fn of(path: &Path) -> Option<Self> {
        let meta = file_metadata(path).ok()??;
        meta.is_file().then(|| Self {
            len: meta.len(),
            modified: meta
                .modified()
                .ok()
                .and_then(|at| at.duration_since(UNIX_EPOCH).ok())
                .map(|d| (d.as_secs(), d.subsec_nanos())),
        })
    }

    fn describe(stamp: Option<Self>) -> String {
        match stamp {
            None => "missing".into(),
            Some(s) => format!(
                "{} bytes @{}",
                s.len,
                s.modified.map_or(0, |(secs, _)| secs)
            ),
        }
    }
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub(super) struct Identity {
    /// The `release` file with line ends and surrounding blanks normalised; `None` when missing.
    release: Option<String>,
    jvm_library: Option<PathBuf>,
    jvm: Option<Stamp>,
    modules_path: PathBuf,
    modules: Option<Stamp>,
}

impl Identity {
    /// The identity of the runtime a java executable (`<home>/bin/java`) belongs to (on macOS the
    /// Home of the bundle).
    pub(super) fn of_java(java: &Path) -> Self {
        match java.parent().and_then(Path::parent) {
            Some(home) => Self::of_home(home),
            None => Self::of_home(Path::new("")),
        }
    }

    fn of_home(home: &Path) -> Self {
        let release = fs::read_to_string(home.join("release"))
            .ok()
            .map(|text| normalize(&text));
        let jvm_library = JVM_LIBRARIES
            .iter()
            .map(|library| home.join(library))
            .find(|path| matches!(file_metadata(path), Ok(Some(_))));
        Self {
            release,
            jvm: jvm_library.as_deref().and_then(Stamp::of),
            jvm_library,
            modules_path: home.join(MODULES),
            modules: Stamp::of(&home.join(MODULES)),
        }
    }

    pub(super) fn version(&self) -> String {
        self.field("JAVA_VERSION")
    }

    pub(super) fn runtime_version(&self) -> String {
        self.field("JAVA_RUNTIME_VERSION")
    }

    fn field(&self, key: &str) -> String {
        self.release
            .as_deref()
            .and_then(|release| release_field(release, key))
            .map_or_else(|| "unknown".into(), str::to_owned)
    }

    /// One line for logs and crash reports.
    pub(super) fn summary(&self) -> String {
        format!(
            "JAVA_VERSION={}; JAVA_RUNTIME_VERSION={}; IMPLEMENTOR_VERSION={}; jvm library: {}; lib/modules: {}",
            self.version(),
            self.runtime_version(),
            self.field("IMPLEMENTOR_VERSION"),
            Stamp::describe(self.jvm),
            Stamp::describe(self.modules),
        )
    }

    #[cfg(any(windows, test))]
    /// Why two identities are not one build, or `None` if they are the same.
    pub(super) fn difference(&self, other: &Self) -> Option<String> {
        if self.release != other.release {
            return Some(format!(
                "release file differs (JAVA_RUNTIME_VERSION {} vs {})",
                self.runtime_version(),
                other.runtime_version()
            ));
        }
        if !same_file(
            self.jvm_library.as_deref(),
            self.jvm,
            other.jvm_library.as_deref(),
            other.jvm,
        ) {
            return Some(format!(
                "JVM library differs ({} vs {})",
                Stamp::describe(self.jvm),
                Stamp::describe(other.jvm)
            ));
        }
        if !same_file(
            Some(&self.modules_path),
            self.modules,
            Some(&other.modules_path),
            other.modules,
        ) {
            return Some(format!(
                "lib/modules differs ({} vs {})",
                Stamp::describe(self.modules),
                Stamp::describe(other.modules)
            ));
        }
        None
    }

    /// A key that changes whenever any part of the identity does.
    fn fingerprint(&self) -> String {
        use sha2::{Digest, Sha256};
        let digest = Sha256::digest(format!("{self:?}").as_bytes());
        digest[..12].iter().map(|b| format!("{b:02x}")).collect()
    }

    /// `Some(reason)` when the `release` file names one build and the JVM library another.
    ///
    /// The library embeds its own version string ("25.0.1+8"). Only a clearly different string of
    /// the same major version counts: a library that shows none is not called damaged.
    ///
    /// Known limit: `lib/modules` is not checked. Its jimage resources are compressed in the
    /// runtimes Mojang ships, so no build string can be read from it cheaply and reliably. A
    /// `lib/modules` of another build than both `release` and the JVM library is therefore only
    /// found after a crash (`Reference.get0` / `@IntrinsicCandidate`, see `runtime_repair`).
    fn inconsistency(&self) -> Option<String> {
        let release = self.release.as_deref()?;
        let runtime_version = release_field(release, "JAVA_RUNTIME_VERSION")?;
        let wanted = runtime_version.split('-').next()?;
        let major = wanted.split('.').next()?;
        if major.is_empty() || !major.bytes().all(|b| b.is_ascii_digit()) {
            return None;
        }
        let bytes = fs::read(self.jvm_library.as_deref()?).ok()?;
        match embedded_builds(&bytes, major).as_slice() {
            [] => None,
            found if found.iter().any(|build| build == wanted) => None,
            found => Some(format!(
                "release says {wanted} but the JVM library is {}",
                found.join(", ")
            )),
        }
    }
}

/// Whether two files are one: the same size and time, or, when only the time differs (a copy
/// on a filesystem with coarser timestamps, such as FAT's two seconds), the same bytes.
#[cfg(any(windows, test))]
fn same_file(
    a: Option<&Path>,
    a_stamp: Option<Stamp>,
    b: Option<&Path>,
    b_stamp: Option<Stamp>,
) -> bool {
    match (a_stamp, b_stamp) {
        (None, None) => true,
        (Some(x), Some(y)) if x == y => true,
        (Some(x), Some(y)) if x.len == y.len => match (a, b) {
            (Some(a), Some(b)) => same_content(a, b).unwrap_or(false),
            _ => false,
        },
        _ => false,
    }
}

#[cfg(any(windows, test))]
fn same_content(a: &Path, b: &Path) -> std::io::Result<bool> {
    use std::io::Read;
    let (mut a, mut b) = (fs::File::open(a)?, fs::File::open(b)?);
    let (mut left, mut right) = (vec![0u8; 1 << 16], vec![0u8; 1 << 16]);
    loop {
        let n = a.read(&mut left)?;
        if n == 0 {
            return Ok(b.read(&mut right)? == 0);
        }
        match b.read_exact(&mut right[..n]) {
            Ok(()) => {}
            Err(e) if e.kind() == std::io::ErrorKind::UnexpectedEof => return Ok(false),
            Err(e) => return Err(e),
        }
        if left[..n] != right[..n] {
            return Ok(false);
        }
    }
}

fn normalize(release: &str) -> String {
    release
        .lines()
        .map(str::trim)
        .filter(|line| !line.is_empty())
        .collect::<Vec<_>>()
        .join("\n")
}

fn release_field<'a>(release: &'a str, key: &str) -> Option<&'a str> {
    release.lines().find_map(|line| {
        line.trim()
            .strip_prefix(key)?
            .strip_prefix('=')
            .map(|v| v.trim().trim_matches('"'))
    })
}

/// Distinct "<major>.<n>.<n>+<n>" strings in `bytes` (at most a few are kept).
fn embedded_builds(bytes: &[u8], major: &str) -> Vec<String> {
    let pattern = format!(r"(?-u){}\.\d+\.\d+\+\d+", regex::escape(major));
    let Ok(re) = regex::bytes::Regex::new(&pattern) else {
        return Vec::new();
    };
    let mut found: Vec<String> = Vec::new();
    for m in re.find_iter(bytes) {
        // A longer number run is some other string ("125.0.1+8", "25.0.1+81"): not a match.
        let before = m.start().checked_sub(1).map(|i| bytes[i]);
        let after = bytes.get(m.end()).copied();
        if before.is_some_and(|b| b.is_ascii_digit() || b == b'.')
            || after.is_some_and(|b| b.is_ascii_digit())
        {
            continue;
        }
        let build = String::from_utf8_lossy(m.as_bytes()).into_owned();
        if !found.contains(&build) {
            found.push(build);
            if found.len() == 4 {
                break;
            }
        }
    }
    found
}

/// What checking a runtime's own consistency found.
#[derive(Debug, PartialEq, Eq)]
pub(super) enum Source {
    Consistent,
    /// Damaged, and a repair was queued just now: this launch must not use it.
    Damaged(String),
}

/// Check that the managed runtime's `release` file and JVM library are one build. Reading the
/// library is skipped while the runtime's files are the ones last found consistent. The caller
/// holds the runtime lock. A runtime found damaged once is not refused again for the same files if
/// the queued verification left them as they were (the check can't be trusted then).
pub(super) fn check_source(
    runtime: &Path,
    java: &Path,
    request_repair: impl FnOnce() -> crate::Result<()>,
) -> Source {
    let identity = Identity::of_java(java);
    let fingerprint = identity.fingerprint();
    let stamp = stamp_path(runtime);
    let known = stamp
        .as_deref()
        .and_then(|path| fs::read_to_string(path).ok())
        .unwrap_or_default();
    let known = known.trim();
    if known == format!("{fingerprint} ok") {
        return Source::Consistent;
    }
    let remember = |state: &str| {
        if let Some(path) = &stamp
            && let Err(e) = fs::write(path, format!("{fingerprint} {state}"))
        {
            log::debug!("saving the runtime check result: {e}");
        }
    };
    let Some(reason) = identity.inconsistency() else {
        remember("ok");
        return Source::Consistent;
    };
    if known == format!("{fingerprint} repair") {
        log::warn!(
            "Java runtime {} still looks mixed after verification ({reason}); using it",
            runtime.display()
        );
        return Source::Consistent;
    }
    log::warn!("Java runtime {} is damaged: {reason}", runtime.display());
    remember("repair");
    if let Err(e) = request_repair() {
        log::warn!("queueing Java runtime verification: {e}");
    }
    Source::Damaged(reason)
}

fn stamp_path(runtime: &Path) -> Option<PathBuf> {
    let name = runtime.file_name()?.to_string_lossy();
    Some(runtime.parent()?.join(format!(".{name}.identity")))
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::cell::Cell;

    fn runtime(root: &Path, release_build: &str, jvm_build: &str) -> (PathBuf, PathBuf) {
        let runtime = root.join("java-runtime-epsilon");
        fs::create_dir_all(runtime.join("bin/server")).unwrap();
        fs::create_dir_all(runtime.join("lib")).unwrap();
        fs::write(
            runtime.join("release"),
            format!("JAVA_VERSION=\"25.0.1\"\nJAVA_RUNTIME_VERSION=\"{release_build}\"\n"),
        )
        .unwrap();
        let mut jvm = vec![0u8; 64];
        jvm.extend_from_slice(format!("OpenJDK 64-Bit Server VM {jvm_build}").as_bytes());
        fs::write(runtime.join("bin/server/jvm.dll"), jvm).unwrap();
        fs::write(runtime.join("lib/modules"), b"modules").unwrap();
        (runtime.clone(), runtime.join("bin/javaw.exe"))
    }

    #[test]
    fn a_runtime_of_one_build_is_consistent() {
        let temp = tempfile::tempdir().unwrap();
        let (runtime, java) = runtime(temp.path(), "25.0.1+8-LTS", "25.0.1+8-LTS");
        let asked = Cell::new(false);
        let result = check_source(&runtime, &java, || {
            asked.set(true);
            Ok(())
        });
        assert_eq!(result, Source::Consistent);
        assert!(!asked.get());
    }

    #[test]
    fn a_jvm_library_of_another_build_than_the_release_file_is_damaged_once() {
        let temp = tempfile::tempdir().unwrap();
        let (runtime, java) = runtime(temp.path(), "25.0.2+10-LTS", "25.0.1+8-LTS");
        let asks = Cell::new(0);
        let ask = || {
            asks.set(asks.get() + 1);
            Ok(())
        };
        match check_source(&runtime, &java, ask) {
            Source::Damaged(reason) => assert!(reason.contains("25.0.2+10"), "{reason}"),
            other => panic!("{other:?}"),
        }
        assert_eq!(asks.get(), 1);
        // Verification left the files as they were: the check is not trusted over it again.
        assert_eq!(check_source(&runtime, &java, ask), Source::Consistent);
        assert_eq!(asks.get(), 1);
        // Changed files are checked again.
        fs::write(
            runtime.join("bin/server/jvm.dll"),
            b"OpenJDK 64-Bit Server VM 25.0.3+9-LTS and more",
        )
        .unwrap();
        assert!(matches!(
            check_source(&runtime, &java, ask),
            Source::Damaged(_)
        ));
        assert_eq!(asks.get(), 2);
    }

    #[test]
    fn a_library_without_a_version_string_is_not_called_damaged() {
        let temp = tempfile::tempdir().unwrap();
        let (runtime, java) = runtime(temp.path(), "25.0.1+8-LTS", "nothing");
        assert_eq!(
            check_source(&runtime, &java, || panic!("no repair")),
            Source::Consistent
        );
        // Lookalikes are no versions.
        assert!(embedded_builds(b"x125.0.1+8 9.25.0.1+8", "25").is_empty());
    }

    #[test]
    fn identities_of_one_version_but_different_builds_differ() {
        let temp = tempfile::tempdir().unwrap();
        let a = temp.path().join("a");
        let b = temp.path().join("b");
        fs::create_dir_all(&a).unwrap();
        fs::create_dir_all(&b).unwrap();
        let (ra, ja) = runtime(&a, "25.0.1+8-LTS", "25.0.1+8-LTS");
        let (rb, jb) = runtime(&b, "25.0.1+8-LTS", "25.0.1+8-LTS");
        let (ia, ib) = (Identity::of_java(&ja), Identity::of_java(&jb));
        assert_eq!(ia.version(), "25.0.1");
        assert_eq!(ia.runtime_version(), "25.0.1+8-LTS");
        assert!(ia.summary().contains("JAVA_RUNTIME_VERSION=25.0.1+8-LTS"));
        // Same release text with other line ends and blanks is the same build.
        fs::write(
            rb.join("release"),
            "\r\nJAVA_VERSION=\"25.0.1\"\r\nJAVA_RUNTIME_VERSION=\"25.0.1+8-LTS\"\r\n",
        )
        .unwrap();
        assert_eq!(Identity::of_java(&jb).difference(&ia), None);

        fs::write(
            rb.join("release"),
            "JAVA_VERSION=\"25.0.1\"\nJAVA_RUNTIME_VERSION=\"25.0.1+9-LTS\"\n",
        )
        .unwrap();
        assert!(
            Identity::of_java(&jb)
                .difference(&ia)
                .unwrap()
                .contains("release")
        );
        fs::copy(ra.join("release"), rb.join("release")).unwrap();
        fs::write(rb.join("lib/modules"), b"other modules").unwrap();
        assert!(
            Identity::of_java(&jb)
                .difference(&ia)
                .unwrap()
                .contains("modules")
        );
        fs::copy(ra.join("lib/modules"), rb.join("lib/modules")).unwrap();
        fs::write(rb.join("bin/server/jvm.dll"), b"other jvm").unwrap();
        assert!(
            Identity::of_java(&jb)
                .difference(&ia)
                .unwrap()
                .contains("JVM")
        );
        // Same bytes with another modification time (a copy on a coarse-timestamp filesystem)
        // is one file; the same size with other bytes is not.
        fs::copy(ra.join("bin/server/jvm.dll"), rb.join("bin/server/jvm.dll")).unwrap();
        let file = fs::File::options()
            .write(true)
            .open(rb.join("bin/server/jvm.dll"))
            .unwrap();
        let old = file.metadata().unwrap().modified().unwrap();
        file.set_modified(old - std::time::Duration::from_millis(1500))
            .unwrap();
        drop(file);
        assert_eq!(Identity::of_java(&jb).difference(&ia), None);
        let mut bytes = fs::read(rb.join("bin/server/jvm.dll")).unwrap();
        *bytes.last_mut().unwrap() ^= 1;
        fs::write(rb.join("bin/server/jvm.dll"), bytes).unwrap();
        // (A coarse clock can give both files one time; make the times differ.)
        let file = fs::File::options()
            .write(true)
            .open(rb.join("bin/server/jvm.dll"))
            .unwrap();
        let now = file.metadata().unwrap().modified().unwrap();
        file.set_modified(now - std::time::Duration::from_millis(1500))
            .unwrap();
        drop(file);
        assert!(
            Identity::of_java(&jb)
                .difference(&ia)
                .unwrap()
                .contains("JVM")
        );
        fs::copy(ra.join("bin/server/jvm.dll"), rb.join("bin/server/jvm.dll")).unwrap();
        assert_eq!(ib.fingerprint(), ib.fingerprint());
        assert_ne!(Identity::of_java(&jb).fingerprint(), ia.fingerprint());
    }
}
