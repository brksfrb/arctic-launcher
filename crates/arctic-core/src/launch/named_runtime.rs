//! The Windows runtime path that recorders use to name their clips.

use std::cell::RefCell;
use std::collections::{HashMap, HashSet};
use std::ffi::{OsStr, OsString};
use std::fs::{self, File};
use std::io::{self, Read};
use std::path::{Path, PathBuf};
use std::time::Duration;

use super::runtime_identity::Identity;
use crate::java::{
    ensure_directory, file_metadata, is_link, is_runtime_control_file, require_directory,
};
use crate::storage::stamp::{FileStamp, StampCache};

include!(concat!(env!("OUT_DIR"), "/javaw.rs"));

pub(super) const FOLDER: &str = "Arctic Client";
/// Kept as `javaw.exe` so Discord's Minecraft game detection & playtime tracking
/// recognize the process, while the custom `arctic-javaw.exe` PE metadata sets
/// Task Manager's Processes tab name to "Arctic Client" with the Arctic icon.
const EXE: &str = "javaw.exe";
const LEGACY_EXE: &str = "Arctic Client.exe";
const STAGING: &str = ".staging-";
/// Next to the named copy: pairs of files (not hard links of each other, like the branded
/// executable and the runtime's own) whose contents were compared and found the same.
const COMPARED: &str = "compared.json";
/// A pair with a file written more recently than this is compared again next time.
const SETTLE: Duration = Duration::from_secs(120);

/// By the named file: the runtime's file it was the same as.
struct Compared(RefCell<StampCache<FileStamp>>);

impl Compared {
    fn load(parent: &Path) -> Self {
        Self::with_settle(parent, SETTLE)
    }

    fn with_settle(parent: &Path, settle: Duration) -> Self {
        Self(RefCell::new(StampCache::load(
            parent.join(COMPARED),
            "1",
            settle,
        )))
    }

    /// Whether `a` and `b` have the same bytes: read only if one of them is not the file it was
    /// when they were last compared.
    fn same(
        &self,
        a: &Path,
        b: &Path,
        compare: impl FnOnce() -> io::Result<bool>,
    ) -> io::Result<bool> {
        let stamps = || FileStamp::of(a).zip(FileStamp::of(b));
        let before = stamps();
        if let Some((a, b_stamp)) = &before
            && self.0.borrow().get(b, b_stamp) == Some(a)
        {
            return Ok(true);
        }
        let same = compare()?;
        if same
            && let Some((a, b_stamp)) = before
            && stamps() == before
            && a.settled(self.0.borrow().settle())
        {
            self.0.borrow_mut().insert(b, b_stamp, a);
        }
        Ok(same)
    }

    fn save(&self) {
        self.0.borrow_mut().save();
    }
}

/// Keep the existing copy until a complete replacement has been staged. The caller holds the
/// runtime lock, so the source won't be updated and another launch can't publish at the same time.
///
/// The second value is why the copy was rebuilt, `None` when the existing one was reused.
pub(super) fn prepare(runtime: &Path, java: &Path) -> io::Result<(PathBuf, Option<String>)> {
    #[cfg(windows)]
    let omit_system_dlls = crate::system::windows::can_use_system_ucrt();
    #[cfg(not(windows))]
    let omit_system_dlls = true;
    let custom_javaw = resolve_custom_javaw(runtime);
    prepare_detailed(runtime, java, omit_system_dlls, custom_javaw.as_deref())
}

/// Locate the signed `arctic-javaw.exe` shim (sibling next to launcher -> cached -> embedded ->
/// one-shot release download). Returns `None` on non-Windows or if unavailable (falls back cleanly
/// to stock `javaw.exe`, which still preserves Discord Minecraft detection).
/// True when a Windows PE binary targets x86_64 (`IMAGE_FILE_MACHINE_AMD64 = 0x8664`).
/// Returns false for ARM64 (`0xAA64`) or unreadable files so we never wrap an ARM64 JRE
/// with our x86_64 `arctic-javaw.exe` launcher (which would fail LoadLibrary on ARM64 jli.dll).
fn pe_is_x64(path: &Path) -> bool {
    let Ok(mut f) = File::open(path) else {
        return false;
    };
    let mut head = [0u8; 64];
    if f.read_exact(&mut head).is_err() || &head[0..2] != b"MZ" {
        return false;
    }
    let pe_off = u32::from_le_bytes([head[60], head[61], head[62], head[63]]) as u64;
    use std::io::Seek;
    if f.seek(io::SeekFrom::Start(pe_off)).is_err() {
        return false;
    }
    let mut pe = [0u8; 6];
    if f.read_exact(&mut pe).is_err() || &pe[0..4] != b"PE\0\0" {
        return false;
    }
    u16::from_le_bytes([pe[4], pe[5]]) == 0x8664
}

fn resolve_custom_javaw(runtime: &Path) -> Option<Vec<u8>> {
    // Only substitute our x86_64 branded javaw.exe when the target JRE is itself x86_64.
    let target_javaw = runtime.join("bin").join(EXE);
    if target_javaw.exists() && !pe_is_x64(&target_javaw) {
        return None;
    }
    if !cfg!(windows) {
        return None;
    }
    if let Ok(exe) = std::env::current_exe()
        && let Some(dir) = exe.parent()
    {
        let sibling = dir.join("arctic-javaw.exe");
        if let Ok(bytes) = fs::read(&sibling)
            && bytes.starts_with(b"MZ")
        {
            return Some(bytes);
        }
    }
    let version = env!("CARGO_PKG_VERSION");
    let cache = runtime
        .parent()
        .map(|r| r.join(".named").join(format!("arctic-javaw-{version}.exe")));
    if let Some(path) = &cache
        && let Ok(bytes) = fs::read(path)
        && bytes.starts_with(b"MZ")
    {
        return Some(bytes);
    }
    if let Some(embedded) = EMBEDDED_JAVAW
        && embedded.starts_with(b"MZ")
    {
        return Some(embedded.to_vec());
    }
    // One-shot best-effort download from the matching GitHub Release (signed with Azure Artifact Signing).
    let url = format!(
        "https://github.com/{}/releases/download/v{version}/arctic-javaw.exe",
        crate::update::GITHUB_REPO
    );
    let agent = ureq::Agent::config_builder()
        .timeout_global(Some(Duration::from_secs(5)))
        .build()
        .new_agent();
    if let Ok(mut resp) = agent.get(&url).call()
        && resp.status() == 200
        && let Ok(bytes) = resp.body_mut().read_to_vec()
        && bytes.starts_with(b"MZ")
    {
        if let Some(path) = &cache {
            if let Some(parent) = path.parent() {
                let _ = fs::create_dir_all(parent);
            }
            let _ = fs::write(path, &bytes);
        }
        return Some(bytes);
    }
    None
}

#[cfg(test)]
fn prepare_mirror(
    runtime: &Path,
    java: &Path,
    omit_system_dlls: bool,
) -> io::Result<(PathBuf, bool)> {
    prepare_detailed(runtime, java, omit_system_dlls, None).map(|(exe, why)| (exe, why.is_some()))
}

fn prepare_detailed(
    runtime: &Path,
    java: &Path,
    omit_system_dlls: bool,
    custom_javaw: Option<&[u8]>,
) -> io::Result<(PathBuf, Option<String>)> {
    if java.parent() != Some(runtime.join("bin").as_path()) {
        return Err(io::Error::other(
            "Java executable is outside the runtime's bin directory",
        ));
    }
    let runtimes = runtime.parent().unwrap();
    let namespace = runtimes.join(".named");
    let parent = namespace.join(runtime.file_name().unwrap());
    require_directory(runtimes)?;
    require_directory(runtime)?;
    ensure_directory(&namespace)?;
    ensure_directory(&parent)?;

    // A killed launcher or a locked executable may have left an earlier staging directory.
    for entry in fs::read_dir(&parent)?.flatten() {
        if entry.file_name().to_string_lossy().starts_with(STAGING)
            && require_directory(&entry.path()).is_ok()
        {
            let _ = fs::remove_dir_all(entry.path());
        }
    }

    let named = parent.join(FOLDER);
    let branded = Path::new("bin").join(EXE);
    remove_control_stamps(&named);
    let compared = Compared::load(&parent);
    let checked = check_mirror(
        runtime,
        &named,
        java,
        &branded,
        omit_system_dlls,
        &compared,
        custom_javaw,
    );
    let why = match checked {
        Ok(()) => {
            compared.save();
            return Ok((named.join(branded), None));
        }
        Err(e) => {
            log::info!("rebuilding named Java runtime {}: {e}", named.display());
            e.to_string()
        }
    };
    let staging = tempfile::Builder::new()
        .prefix(STAGING)
        .tempdir_in(&parent)?;
    let replacement = staging.path().join(FOLDER);
    copy_tree(runtime, &replacement, true, omit_system_dlls)?;
    let target_exe = replacement.join(&branded);
    if let Some(bytes) = custom_javaw {
        fs::write(&target_exe, bytes)?;
    } else {
        copy_with_mtime(java, &target_exe)?;
    }
    check_mirror(
        runtime,
        &replacement,
        java,
        &branded,
        omit_system_dlls,
        &compared,
        custom_javaw,
    )?;

    let previous = staging.path().join("previous");
    // Renaming a junction or symlink moves the link itself. Removal of the temporary tree
    // does not follow junctions or symlinks.
    let had_previous = match fs::rename(&named, &previous) {
        Ok(()) => true,
        Err(e) if e.kind() == io::ErrorKind::NotFound => false,
        Err(e) => return Err(e),
    };
    if let Err(e) = fs::rename(&replacement, &named) {
        if had_previous {
            let _ = fs::rename(&previous, &named);
        }
        return Err(e);
    }
    if let Err(e) = staging.close() {
        log::info!("cleaning up the previous named Java runtime: {e}");
    }
    Ok((named.join(branded), Some(why)))
}

/// Drop the named copy so the next launch builds it again (after a crash that points at the
/// runtime's files). Best effort: a copy a running game holds stays, and is checked as usual.
pub(super) fn invalidate(runtime: &Path) {
    let (Some(runtimes), Some(name)) = (runtime.parent(), runtime.file_name()) else {
        return;
    };
    let parent = runtimes.join(".named").join(name);
    let named = parent.join(FOLDER);
    if require_directory(&parent).is_err() || require_directory(&named).is_err() {
        return;
    }
    let gone = parent.join(format!("{STAGING}invalidated-{}", std::process::id()));
    match fs::rename(&named, &gone) {
        Ok(()) => {
            let _ = fs::remove_dir_all(&gone);
            log::info!("dropped the named Java runtime {}", named.display());
        }
        Err(e) => log::info!("keeping the named Java runtime {}: {e}", named.display()),
    }
}

/// Copies made by launchers before the runtime's own stamps were left out of the mirror still
/// hold them. They are no part of Java: taking them out gives the tree a rebuild would, without
/// the seconds a rebuild takes (it used to cost one whole rebuild per runtime after updating).
fn remove_control_stamps(named: &Path) {
    // Never through a link: the mirror is rebuilt then.
    if require_directory(named).is_err() {
        return;
    }
    let Ok(entries) = fs::read_dir(named) else {
        return;
    };
    for entry in entries.flatten() {
        let path = entry.path();
        if is_runtime_control_file(&entry.file_name())
            && matches!(file_metadata(&path), Ok(Some(_)))
            && fs::remove_file(&path).is_ok()
        {
            log::info!("removed the old runtime stamp {}", path.display());
        }
    }
}

fn check_mirror(
    src: &Path,
    dst: &Path,
    java: &Path,
    branded: &Path,
    omit_system_dlls: bool,
    compared: &Compared,
    custom_javaw: Option<&[u8]>,
) -> io::Result<()> {
    // The build first: the same JAVA_VERSION can be another build, and its name says which.
    let (source_build, copy_build) = (
        Identity::of_java(java),
        Identity::of_java(&dst.join(branded)),
    );
    if let Some(difference) = copy_build.difference(&source_build) {
        return Err(mismatch(
            dst,
            &format!("different Java build: {difference}"),
        ));
    }
    // Validate the bin directory before accessing the branded executable.
    check_tree(src, dst, true, omit_system_dlls, compared)?;
    let exe = dst.join(branded);
    if let Some(expected) = custom_javaw {
        if let Ok(actual) = fs::read(&exe)
            && actual == expected
        {
            return Ok(());
        }
        return Err(mismatch(
            &exe,
            "custom Arctic javaw executable missing or outdated",
        ));
    }
    if let Some(source) = file_metadata(java)?
        && same_file(java, &source, &exe, compared)?
    {
        return Ok(());
    }
    Err(mismatch(
        &exe,
        "branded executable missing or size, mtime or contents changed",
    ))
}

fn mismatch(path: &Path, reason: &str) -> io::Error {
    io::Error::other(format!("{reason}: {}", path.display()))
}

fn check_tree(
    src: &Path,
    dst: &Path,
    root: bool,
    omit_system_dlls: bool,
    compared: &Compared,
) -> io::Result<()> {
    require_directory(src)?;
    require_directory(dst).map_err(|e| mismatch(dst, &e.to_string()))?;
    let mut remaining: HashSet<_> = fs::read_dir(dst)?
        .map(|entry| entry.map(|e| e.file_name()))
        .collect::<io::Result<_>>()?;
    if in_bin(dst) {
        remaining.remove(OsStr::new(EXE));
    }
    // Nearly every file of the mirror is a hard link to the runtime's: the two folders' own
    // listings prove that without opening the files.
    let linked = hard_links(src, dst);
    for entry in fs::read_dir(src)? {
        let entry = entry?;
        let name = entry.file_name();
        if excluded(src, &name, root, omit_system_dlls) {
            continue;
        }
        let to = dst.join(&name);
        if !remaining.remove(&name) {
            return Err(mismatch(&to, "missing named entry"));
        }
        let from = entry.path();
        if linked.contains(&name) {
            continue;
        }
        let meta = fs::symlink_metadata(&from)?;
        if is_link(&meta) {
            return Err(mismatch(&from, "source entry is a link"));
        }
        if meta.is_dir() {
            check_tree(&from, &to, false, omit_system_dlls, compared)?;
        } else if !meta.is_file() || !same_file(&from, &meta, &to, compared)? {
            return Err(mismatch(&to, "file size, mtime or contents changed"));
        }
    }
    if let Some(extra) = remaining.into_iter().next() {
        return Err(mismatch(&dst.join(extra), "unexpected named entry"));
    }
    Ok(())
}

/// One regular file of a folder as the folder's listing gives it: which file it is.
#[derive(PartialEq, Eq)]
struct Listed {
    volume: u64,
    file: [u8; 16],
}

/// Names that are the same regular file (one file with two names) in both folders. A name
/// left out is not known to differ: it is compared the long way. Empty where the listing can't
/// tell (other systems than Windows, file systems without file IDs).
///
/// "Regular" is as the folders' entries say (not a folder, not a reparse point). An entry can
/// be behind the file itself for a file changed under its other name; the two names are the
/// one file all the same, which is all the mirror needs of them.
fn hard_links(src: &Path, dst: &Path) -> HashSet<OsString> {
    let (Some(src), Some(dst)) = (list_files(src), list_files(dst)) else {
        return HashSet::new();
    };
    src.into_iter()
        .filter(|(name, file)| dst.get(name) == Some(file))
        .map(|(name, _)| name)
        .collect()
}

/// The regular files of `dir` (no folders, no links of any kind) with their file IDs, read
/// from the folder in one go: no file is opened, which with a few hundred files, each looked
/// at by the antivirus when opened, was most of the seconds before Java started.
#[cfg(windows)]
fn list_files(dir: &Path) -> Option<HashMap<OsString, Listed>> {
    use std::os::windows::ffi::OsStringExt;
    use std::os::windows::fs::OpenOptionsExt;
    use std::os::windows::io::AsRawHandle;
    use windows_sys::Win32::Storage::FileSystem::{
        FILE_ATTRIBUTE_DIRECTORY, FILE_ATTRIBUTE_REPARSE_POINT, FILE_FLAG_BACKUP_SEMANTICS,
        FILE_FLAG_OPEN_REPARSE_POINT, FILE_ID_EXTD_DIR_INFO, FileIdExtdDirectoryInfo,
        GetFileInformationByHandleEx,
    };

    // The folder itself, never what a link in its place points to.
    let handle = File::options()
        .read(true)
        .custom_flags(FILE_FLAG_BACKUP_SEMANTICS | FILE_FLAG_OPEN_REPARSE_POINT)
        .open(dir)
        .ok()?;
    let (volume, _) = file_id(&handle)?;
    let mut files = HashMap::new();
    // u64s: the records need 8-byte alignment.
    let mut buffer = vec![0u64; 8 * 1024];
    let bytes = buffer.len() * std::mem::size_of::<u64>();
    let name_at = std::mem::offset_of!(FILE_ID_EXTD_DIR_INFO, FileName);
    loop {
        // SAFETY: the handle stays open, and the buffer is writable for `bytes` bytes.
        let filled = unsafe {
            GetFileInformationByHandleEx(
                handle.as_raw_handle(),
                FileIdExtdDirectoryInfo,
                buffer.as_mut_ptr().cast(),
                bytes as u32,
            )
        };
        if filled == 0 {
            // The end of the folder; anything else means the listing can't be relied on.
            const ERROR_NO_MORE_FILES: i32 = 18;
            let done = io::Error::last_os_error().raw_os_error() == Some(ERROR_NO_MORE_FILES);
            return done.then_some(files);
        }
        let base = buffer.as_ptr().cast::<u8>();
        let mut at = 0usize;
        loop {
            // A record's fixed part, then its name: both inside the buffer before they are read.
            if at.checked_add(name_at)? > bytes {
                return None;
            }
            // SAFETY: `at + offset + 4 <= at + name_at <= bytes` for these fields (checked above).
            let number = |offset: usize| unsafe {
                std::ptr::read_unaligned(base.add(at + offset).cast::<u32>())
            };
            let next = number(std::mem::offset_of!(FILE_ID_EXTD_DIR_INFO, NextEntryOffset));
            let attributes = number(std::mem::offset_of!(FILE_ID_EXTD_DIR_INFO, FileAttributes));
            let name_bytes =
                number(std::mem::offset_of!(FILE_ID_EXTD_DIR_INFO, FileNameLength)) as usize;
            // SAFETY: the 16 bytes of the id end before the name starts, inside the buffer.
            let file = unsafe {
                std::ptr::read_unaligned(
                    base.add(at + std::mem::offset_of!(FILE_ID_EXTD_DIR_INFO, FileId))
                        .cast::<[u8; 16]>(),
                )
            };
            if (at + name_at).checked_add(name_bytes)? > bytes {
                return None;
            }
            let name: Vec<u16> = (0..name_bytes / 2)
                // SAFETY: inside the buffer (checked above); read unaligned, two bytes at a time.
                .map(|i| unsafe {
                    std::ptr::read_unaligned(base.add(at + name_at + 2 * i).cast::<u16>())
                })
                .collect();
            let plain = attributes & (FILE_ATTRIBUTE_DIRECTORY | FILE_ATTRIBUTE_REPARSE_POINT) == 0;
            if plain && file != [0; 16] {
                files.insert(OsString::from_wide(&name), Listed { volume, file });
            }
            if next == 0 {
                break;
            }
            at = at.checked_add(next as usize)?;
        }
    }
}

#[cfg(not(windows))]
fn list_files(_dir: &Path) -> Option<HashMap<OsString, Listed>> {
    None
}

fn copy_tree(src: &Path, dst: &Path, root: bool, omit_system_dlls: bool) -> io::Result<()> {
    require_directory(src)?;
    fs::create_dir(dst)?;
    for entry in fs::read_dir(src)? {
        let entry = entry?;
        let name = entry.file_name();
        if excluded(src, &name, root, omit_system_dlls) {
            continue;
        }
        let from = entry.path();
        let to = dst.join(name);
        let meta = fs::symlink_metadata(&from)?;
        if is_link(&meta) {
            return Err(io::Error::other(format!(
                "Java runtime contains a link: {}",
                from.display()
            )));
        }
        if meta.is_dir() {
            copy_tree(&from, &to, false, omit_system_dlls)?;
        } else if meta.is_file() {
            if fs::hard_link(&from, &to).is_err() {
                copy_with_mtime(&from, &to)?;
            }
        } else {
            return Err(io::Error::other(format!(
                "Unsupported runtime entry: {}",
                from.display()
            )));
        }
    }
    Ok(())
}

fn copy_with_mtime(from: &Path, to: &Path) -> io::Result<()> {
    let modified = fs::metadata(from)?.modified()?;
    fs::copy(from, to)?;
    if fs::metadata(to)?.modified()? != modified {
        File::options()
            .write(true)
            .open(to)?
            .set_modified(modified)?;
    }
    Ok(())
}

fn excluded(dir: &Path, name: &OsStr, root: bool, omit_system_dlls: bool) -> bool {
    // Older Windows can need the bundled UCRT and API-set forwarders beside the executable.
    (root && is_runtime_control_file(name))
        || (in_bin(dir)
            && (name.eq_ignore_ascii_case(EXE)
                || name.eq_ignore_ascii_case(LEGACY_EXE)
                || (omit_system_dlls && is_system_dll(name))))
}

fn in_bin(dir: &Path) -> bool {
    dir.file_name()
        .is_some_and(|name| name.eq_ignore_ascii_case("bin"))
}

pub(super) fn is_system_dll(name: &OsStr) -> bool {
    let name = name.to_string_lossy().to_ascii_lowercase();
    name == "ucrtbase.dll" || (name.starts_with("api-ms-win-") && name.ends_with(".dll"))
}

#[cfg(any(windows, test))]
pub(super) fn missing_bin_files(source: &Path, named: &Path) -> io::Result<Vec<PathBuf>> {
    fn collect(
        source: &Path,
        named: &Path,
        relative: &Path,
        missing: &mut Vec<PathBuf>,
    ) -> io::Result<()> {
        for entry in fs::read_dir(source.join(relative))? {
            let entry = entry?;
            let path = relative.join(entry.file_name());
            let kind = entry.file_type()?;
            if kind.is_dir() {
                collect(source, named, &path, missing)?;
            } else if kind.is_file() {
                let present = match fs::metadata(named.join(&path)) {
                    Ok(meta) => meta.is_file(),
                    Err(error)
                        if matches!(
                            error.kind(),
                            io::ErrorKind::NotFound | io::ErrorKind::NotADirectory
                        ) =>
                    {
                        false
                    }
                    Err(error) => return Err(error),
                };
                if !present {
                    missing.push(path);
                }
            }
        }
        Ok(())
    }

    let mut missing = Vec::new();
    collect(source, named, Path::new(""), &mut missing)?;
    missing.sort_unstable();
    Ok(missing)
}

fn matching_metadata(a: &fs::Metadata, b: &fs::Metadata) -> io::Result<bool> {
    Ok(a.len() == b.len() && a.modified()? == b.modified()?)
}

fn same_file(a: &Path, a_meta: &fs::Metadata, b: &Path, compared: &Compared) -> io::Result<bool> {
    let Some(b_meta) = file_metadata(b)? else {
        return Ok(false);
    };
    if !matching_metadata(a_meta, &b_meta)? {
        return Ok(false);
    }
    #[cfg(unix)]
    {
        use std::os::unix::fs::MetadataExt;
        if a_meta.dev() == b_meta.dev() && a_meta.ino() == b_meta.ino() {
            return Ok(true);
        }
    }
    compared.same(a, b, || same_content(a, b, a_meta.len()))
}

fn same_content(a: &Path, b: &Path, len: u64) -> io::Result<bool> {
    #[cfg(test)]
    OPENED.with(|opened| opened.set(opened.get() + 1));
    let (mut a, mut b) = (File::open(a)?, File::open(b)?);
    #[cfg(windows)]
    if file_id(&a).zip(file_id(&b)).is_some_and(|(a, b)| a == b) {
        return Ok(true);
    }
    // Ordinary copies and filesystems without IDs still need content comparison.
    let (mut left, mut right) = ([0; 64 * 1024], [0; 64 * 1024]);
    let mut remaining = len;
    while remaining > 0 {
        let chunk = remaining.min(left.len() as u64) as usize;
        a.read_exact(&mut left[..chunk])?;
        b.read_exact(&mut right[..chunk])?;
        if left[..chunk] != right[..chunk] {
            return Ok(false);
        }
        remaining -= chunk as u64;
    }
    Ok(true)
}

#[cfg(windows)]
fn file_id(file: &File) -> Option<(u64, [u8; 16])> {
    use std::os::windows::io::AsRawHandle;
    use windows_sys::Win32::Storage::FileSystem::{
        FILE_ID_INFO, FileIdInfo, GetFileInformationByHandleEx,
    };

    let mut id = FILE_ID_INFO::default();
    // SAFETY: The file handle stays open and id has the documented size for FileIdInfo.
    let found = unsafe {
        GetFileInformationByHandleEx(
            file.as_raw_handle(),
            FileIdInfo,
            (&raw mut id).cast(),
            std::mem::size_of::<FILE_ID_INFO>() as u32,
        )
    };
    (found != 0 && id.FileId.Identifier != [0; 16])
        .then_some((id.VolumeSerialNumber, id.FileId.Identifier))
}

#[cfg(test)]
thread_local! {
    /// Pairs of files opened to compare them (this thread's).
    static OPENED: std::cell::Cell<usize> = const { std::cell::Cell::new(0) };
}

#[cfg(test)]
mod tests {
    use super::*;

    fn prepare(runtime: &Path, java: &Path) -> io::Result<(PathBuf, bool)> {
        super::prepare(runtime, java).map(|(exe, why)| (exe, why.is_some()))
    }

    /// Checking an unchanged mirror opens no file but the branded executable (a copy, so
    /// compared by content): hard links are told by the folders' listings on Windows and by
    /// their inode elsewhere.
    #[test]
    fn an_unchanged_mirror_is_checked_without_opening_its_files() {
        let temp = tempfile::tempdir().unwrap();
        let (runtime, java, _) = runtime(temp.path());
        // Where files can't have two names the mirror is made of copies, compared by content.
        if fs::hard_link(&java, temp.path().join("probe")).is_err() {
            return;
        }
        fs::create_dir_all(runtime.join("lib/security")).unwrap();
        for i in 0..40 {
            fs::write(runtime.join(format!("lib/file{i}.jar")), b"lib").unwrap();
        }
        fs::write(runtime.join("lib/security/cacerts"), b"certs").unwrap();
        assert!(prepare(&runtime, &java).unwrap().1);
        OPENED.with(|opened| opened.set(0));
        assert!(!prepare(&runtime, &java).unwrap().1);
        assert_eq!(OPENED.with(|opened| opened.get()), 1);
    }

    #[test]
    fn a_compared_pair_is_opened_again_only_after_a_change() {
        let temp = tempfile::tempdir().unwrap();
        let (a, b) = (temp.path().join("a.exe"), temp.path().join("b.exe"));
        fs::write(&a, b"java").unwrap();
        copy_with_mtime(&a, &b).unwrap();
        // What a launch does: load, compare, save. Whether the files were opened, and the answer.
        let check = |settle| {
            OPENED.with(|opened| opened.set(0));
            let compared = Compared::with_settle(temp.path(), settle);
            let same = same_file(&a, &fs::metadata(&a).unwrap(), &b, &compared).unwrap();
            compared.save();
            (OPENED.with(|opened| opened.get()), same)
        };
        // Written just now: not taken on trust yet.
        assert_eq!(check(SETTLE), (1, true));
        assert_eq!(check(Duration::ZERO), (1, true));
        assert_eq!(check(Duration::ZERO), (0, true));
        // Other bytes with the size and time of before, in either file.
        let modified = fs::metadata(&a).unwrap().modified().unwrap();
        for file in [&b, &a] {
            std::thread::sleep(Duration::from_millis(30));
            fs::write(file, b"evil").unwrap();
            let open = File::options().write(true).open(file).unwrap();
            open.set_modified(modified).unwrap();
            drop(open);
            assert_eq!(check(Duration::ZERO), (1, file == &a));
        }
    }

    #[cfg(windows)]
    #[test]
    fn folder_listings_tell_hard_links_from_copies() {
        let temp = tempfile::tempdir().unwrap();
        let (a, b) = (temp.path().join("a"), temp.path().join("b"));
        fs::create_dir_all(a.join("folder")).unwrap();
        fs::create_dir_all(b.join("folder")).unwrap();
        fs::write(a.join("linked.dll"), b"same").unwrap();
        fs::hard_link(a.join("linked.dll"), b.join("linked.dll")).unwrap();
        fs::write(a.join("copied.dll"), b"same").unwrap();
        fs::copy(a.join("copied.dll"), b.join("copied.dll")).unwrap();
        fs::write(a.join("only-here.dll"), b"same").unwrap();
        // Enough names for more than one buffer of the listing.
        for i in 0..3000 {
            let name = format!("a-rather-long-file-name-to-fill-the-listing-buffer-{i}.bin");
            fs::write(a.join(&name), b"x").unwrap();
            fs::hard_link(a.join(&name), b.join(&name)).unwrap();
        }
        let listed = list_files(&a).unwrap();
        assert_eq!(listed.len(), 3003);
        assert!(!listed.contains_key(OsStr::new("folder")));
        let linked = hard_links(&a, &b);
        assert_eq!(linked.len(), 3001);
        assert!(linked.contains(OsStr::new("linked.dll")));
        assert!(!linked.contains(OsStr::new("copied.dll")));
        // A junction in place of the folder is not listed through.
        let outside = temp.path().join("outside");
        fs::create_dir(&outside).unwrap();
        fs::hard_link(a.join("linked.dll"), outside.join("linked.dll")).unwrap();
        junction::create(&outside, temp.path().join("link")).unwrap();
        assert!(list_files(&temp.path().join("link")).is_none_or(|files| files.is_empty()));
    }

    fn runtime(root: &Path) -> (PathBuf, PathBuf, PathBuf) {
        let runtime = root.join("java-runtime-epsilon");
        let bin = runtime.join("bin");
        fs::create_dir_all(bin.join("server")).unwrap();
        let java = bin.join("javaw.exe");
        fs::write(&java, b"java").unwrap();
        fs::write(bin.join("server/jvm.dll"), b"old jvm").unwrap();
        fs::write(bin.join("management.dll"), b"old management").unwrap();
        fs::write(runtime.join("release"), "JAVA_VERSION=\"25.0.1\"\n").unwrap();
        let named = root.join(".named/java-runtime-epsilon").join(FOLDER);
        (runtime, java, named)
    }

    #[test]
    fn replaces_stale_tree_and_same_size_files_with_the_same_timestamp() {
        let temp = tempfile::tempdir().unwrap();
        let (runtime, java, named) = runtime(temp.path());
        assert_eq!(
            prepare(&runtime, &java).unwrap(),
            (named.join("bin").join(EXE), true)
        );
        assert!(!prepare(&runtime, &java).unwrap().1);

        let dll = runtime.join("bin/server/jvm.dll");
        let old = fs::metadata(&dll).unwrap().modified().unwrap();
        let new = runtime.join("jvm-replacement");
        fs::write(&new, b"new jvm").unwrap();
        File::options()
            .write(true)
            .open(&new)
            .unwrap()
            .set_modified(old)
            .unwrap();
        fs::rename(new, &dll).unwrap();
        assert_eq!(fs::metadata(&dll).unwrap().modified().unwrap(), old);
        assert_eq!(
            fs::read(named.join("bin/server/jvm.dll")).unwrap(),
            b"old jvm"
        );
        assert!(prepare(&runtime, &java).unwrap().1);
        assert_eq!(
            fs::read(named.join("bin/server/jvm.dll")).unwrap(),
            b"new jvm"
        );

        fs::remove_file(runtime.join("bin/management.dll")).unwrap();
        fs::create_dir(named.join("stale")).unwrap();
        fs::write(named.join("stale/old.dll"), b"old").unwrap();
        assert!(prepare(&runtime, &java).unwrap().1);
        assert!(!named.join("bin/management.dll").exists());
        assert!(!named.join("stale").exists());
        assert!(!prepare(&runtime, &java).unwrap().1);

        let new = runtime.join("release.new");
        fs::write(&new, "JAVA_VERSION=\"25.0.2\"\n").unwrap();
        fs::rename(new, runtime.join("release")).unwrap();
        assert!(prepare(&runtime, &java).unwrap().1);
        assert_eq!(
            fs::read(named.join("release")).unwrap(),
            b"JAVA_VERSION=\"25.0.2\"\n"
        );
    }

    #[test]
    fn removes_legacy_control_stamps_from_the_mirror_and_reuses_it() {
        let temp = tempfile::tempdir().unwrap();
        let (runtime, java, named) = runtime(temp.path());
        let stamps = [
            ".arctic-runtime",
            ".arctic-runtime-repair",
            ".arctic-runtime-repair-ack",
        ];
        assert!(prepare(&runtime, &java).unwrap().1);
        for stamp in stamps {
            fs::write(runtime.join(stamp), "old").unwrap();
            fs::hard_link(runtime.join(stamp), named.join(stamp)).unwrap();
        }

        // The stamps go without rebuilding the mirror, and the runtime keeps its own.
        assert!(!prepare(&runtime, &java).unwrap().1);
        for stamp in stamps {
            assert!(!named.join(stamp).exists());
            assert_eq!(fs::read_to_string(runtime.join(stamp)).unwrap(), "old");
            fs::write(runtime.join(stamp), "updated").unwrap();
        }
        assert!(!prepare(&runtime, &java).unwrap().1);
    }

    #[test]
    fn repairs_the_branded_executable_and_leaves_bundled_system_names_in_source() {
        let temp = tempfile::tempdir().unwrap();
        let (runtime, java, named) = runtime(temp.path());
        let bin = runtime.join("bin");
        fs::write(bin.join("UCRTBASE.dll"), b"source").unwrap();
        fs::write(bin.join("api-ms-win-core-file-l1-1-0.dll"), b"source").unwrap();
        fs::write(bin.join(LEGACY_EXE), b"old branded").unwrap();
        let (exe, _) = prepare_mirror(&runtime, &java, true).unwrap();
        fs::write(&exe, b"copy").unwrap();
        assert!(prepare_mirror(&runtime, &java, true).unwrap().1);
        assert_eq!(fs::read(&exe).unwrap(), b"java");
        fs::hard_link(bin.join("UCRTBASE.dll"), named.join("bin/UCRTBASE.dll")).unwrap();
        fs::write(named.join("bin/API-MS-WIN-core-x.DLL"), b"old").unwrap();
        assert!(prepare_mirror(&runtime, &java, true).unwrap().1);
        assert_eq!(fs::read(bin.join("UCRTBASE.dll")).unwrap(), b"source");
        assert_eq!(fs::read(bin.join(LEGACY_EXE)).unwrap(), b"old branded");
        assert!(!named.join("bin/UCRTBASE.dll").exists());
        assert!(!named.join("bin/API-MS-WIN-core-x.DLL").exists());
        assert!(!named.join("bin/api-ms-win-core-file-l1-1-0.dll").exists());
    }

    #[test]
    fn restores_bundled_ucrt_on_a_host_that_can_need_it() {
        let temp = tempfile::tempdir().unwrap();
        let (runtime, java, named) = runtime(temp.path());
        let bundled = [
            "UCRTBASE.dll",
            "api-ms-win-crt-runtime-l1-1-0.dll",
            "vcruntime140.dll",
        ];
        for name in bundled {
            fs::write(runtime.join("bin").join(name), name).unwrap();
        }
        assert!(prepare_mirror(&runtime, &java, true).unwrap().1);
        assert!(!named.join("bin").join(bundled[0]).exists());
        assert!(!named.join("bin").join(bundled[1]).exists());
        assert!(prepare_mirror(&runtime, &java, false).unwrap().1);
        for name in bundled {
            assert_eq!(
                fs::read_to_string(named.join("bin").join(name)).unwrap(),
                name
            );
        }
        assert!(!prepare_mirror(&runtime, &java, false).unwrap().1);
        let (source_bin, named_bin) = (runtime.join("bin"), named.join("bin"));
        assert!(
            missing_bin_files(&source_bin, &named_bin)
                .unwrap()
                .is_empty()
        );
        fs::remove_file(named_bin.join("server/jvm.dll")).unwrap();
        fs::remove_file(named_bin.join(bundled[0])).unwrap();
        fs::create_dir(named_bin.join(bundled[0])).unwrap();
        assert_eq!(
            missing_bin_files(&source_bin, &named_bin).unwrap(),
            [
                PathBuf::from(bundled[0]),
                Path::new("server").join("jvm.dll")
            ]
        );
    }

    #[cfg(windows)]
    use junction::create as directory_link;
    #[cfg(unix)]
    use std::os::unix::fs::symlink as directory_link;

    #[test]
    fn failed_staging_preserves_the_previous_tree() {
        let temp = tempfile::tempdir().unwrap();
        let (runtime, java, named) = runtime(temp.path());
        let (exe, _) = prepare(&runtime, &java).unwrap();
        let outside = temp.path().join("outside");
        fs::create_dir(&outside).unwrap();
        directory_link(&outside, runtime.join("link")).unwrap();
        fs::write(runtime.join("bin/new.dll"), b"new").unwrap();
        assert!(prepare(&runtime, &java).is_err());
        assert!(!named.join("bin/new.dll").exists());
        assert_eq!(fs::read(&exe).unwrap(), b"java");
        assert_eq!(fs::read_dir(named.parent().unwrap()).unwrap().count(), 1);
    }

    #[test]
    fn never_uses_or_cleans_through_a_linked_named_directory() {
        let temp = tempfile::tempdir().unwrap();
        let (runtime, java, named) = runtime(temp.path());
        let outside = temp.path().join("outside");
        fs::create_dir_all(outside.join("bin")).unwrap();
        fs::write(outside.join("bin/UCRTBASE.dll"), b"untouched").unwrap();
        fs::create_dir_all(named.parent().unwrap()).unwrap();
        directory_link(&outside, &named).unwrap();
        assert!(prepare(&runtime, &java).unwrap().1);
        assert_eq!(
            fs::read(outside.join("bin/UCRTBASE.dll")).unwrap(),
            b"untouched"
        );

        fs::rename(temp.path().join(".named"), temp.path().join("old-named")).unwrap();
        directory_link(&outside, temp.path().join(".named")).unwrap();
        assert!(prepare(&runtime, &java).is_err());
        assert_eq!(fs::read_dir(outside).unwrap().count(), 1);
    }

    #[test]
    fn another_build_of_the_same_java_version_rebuilds_the_copy() {
        let temp = tempfile::tempdir().unwrap();
        let (runtime, java, named) = runtime(temp.path());
        let release = |build: &str| {
            let new = runtime.join("release.new");
            fs::write(
                &new,
                format!("JAVA_VERSION=\"25.0.1\"\nJAVA_RUNTIME_VERSION=\"{build}\"\n"),
            )
            .unwrap();
            fs::rename(new, runtime.join("release")).unwrap();
        };
        fs::create_dir_all(runtime.join("lib")).unwrap();
        fs::write(runtime.join("lib/modules"), b"modules of build 8").unwrap();
        release("25.0.1+8-LTS");
        assert!(super::prepare(&runtime, &java).unwrap().1.is_some());
        assert!(super::prepare(&runtime, &java).unwrap().1.is_none());

        // The release file names another build; JAVA_VERSION is as it was.
        release("25.0.1+9-LTS");
        let why = super::prepare(&runtime, &java).unwrap().1.unwrap();
        assert!(why.contains("25.0.1+9-LTS"), "{why}");
        assert!(super::prepare(&runtime, &java).unwrap().1.is_none());

        // The class library is replaced by another build's.
        let new = runtime.join("lib/modules.new");
        fs::write(&new, b"modules of the build 9, longer").unwrap();
        fs::rename(new, runtime.join("lib/modules")).unwrap();
        let why = super::prepare(&runtime, &java).unwrap().1.unwrap();
        assert!(
            why.contains("different Java build: lib/modules differs"),
            "{why}"
        );
        assert_eq!(
            fs::read(named.join("lib/modules")).unwrap(),
            b"modules of the build 9, longer"
        );

        // So is the JVM library.
        let new = runtime.join("jvm.new");
        fs::write(&new, b"jvm of build 9, longer").unwrap();
        fs::rename(new, runtime.join("bin/server/jvm.dll")).unwrap();
        assert!(super::prepare(&runtime, &java).unwrap().1.is_some());
        assert_eq!(
            fs::read(named.join("bin/server/jvm.dll")).unwrap(),
            b"jvm of build 9, longer"
        );
        assert!(super::prepare(&runtime, &java).unwrap().1.is_none());
    }

    #[test]
    fn a_mixed_copy_is_never_used_and_invalidating_removes_it() {
        let temp = tempfile::tempdir().unwrap();
        let (runtime, java, named) = runtime(temp.path());
        fs::create_dir_all(runtime.join("lib")).unwrap();
        fs::write(runtime.join("lib/modules"), b"new modules").unwrap();
        assert!(super::prepare(&runtime, &java).unwrap().1.is_some());
        // The copy's class library is another build's (a copy, not a link to the runtime's).
        fs::remove_file(named.join("lib/modules")).unwrap();
        fs::write(named.join("lib/modules"), b"old modules, longer").unwrap();
        assert!(super::prepare(&runtime, &java).unwrap().1.is_some());
        assert_eq!(fs::read(named.join("lib/modules")).unwrap(), b"new modules");

        invalidate(&runtime);
        assert!(!named.exists());
        assert_eq!(fs::read_dir(named.parent().unwrap()).unwrap().count(), 0);
        assert!(super::prepare(&runtime, &java).unwrap().1.is_some());
    }
}
