//! Windows: paths Java can't read.
//!
//! `java.exe` takes its command line (and the text of an `@argfile`) from Windows as UTF-16 and converts it to
//! `char*` with the active ANSI code page (`WideCharToMultiByte(CP_ACP, ...)` in OpenJDK's `JLI_Launch` /
//! `args.c`). A character the code page lacks (an emoji in the user folder under code page 1252, say) becomes
//! `?`, the classpath, `-javaagent`, `-D...` paths and `--gameDir` no longer name real files, and the JVM
//! exits with code 2 before it logs anything. Rust hands the arguments over as UTF-16 (`CreateProcessW`), so
//! the loss happens inside Java. A UTF-8 code page (65001, "Beta: Use Unicode UTF-8") represents everything.
//!
//! A second loss is independent of the code page: Java turns every class path entry into a `file:` URL
//! (`ParseUtil.encodePath`) one UTF-16 unit at a time, so a character outside the Basic Multilingual Plane
//! (an emoji, a surrogate pair) gives a URL it can't decode again. Java 8 to 21 die with "Error decoding percent
//! encoded characters", Java 25 (JDK-8344908) drops the entry without a word and reports the main class as
//! missing. The UTF-8 code page does not help there, so on Windows such a path is never handed to Java raw.
//!
//! What Java canonicalizes must be a REAL ANSI-safe path. `File.getCanonicalFile` expands an 8.3 name back to
//! the long one in every version, and since Java 24 (JDK-8003887) it also resolves junctions and symbolic
//! links (`GetFinalPathNameByHandleW`). That covers class path and agent jars, and every native library Java
//! loads (`NativeLibraries.loadLibrary` calls `getCanonicalPath`, then `LoadLibrary` with an ANSI path),
//! Java's own `jimage.dll`, `net.dll`, ... under `java.home` included. `java.home` itself is not canonicalized:
//! the JVM derives it from the file name `jvm.dll` was loaded by (`GetModuleFileName`), that is from the path
//! Java was started as. So these are exposed as hard links (copies where linking fails) in a real folder tree
//! under an ANSI-safe root (`%PUBLIC%`, `%ProgramData%`; no administrator rights): a hard link is no reparse
//! point, and Windows answers with the name the file was opened by. The tree mirrors the place below the lost
//! folder (a manifest `Class-Path` of sibling names keeps working):
//!
//! * the Java runtime (`bin`'s parent), so the executable, `java.home` and Java's own libraries are real;
//! * jars, zips, DLLs and the log4j configuration named in the arguments;
//! * the folders natives are loaded from or unpacked into.
//!
//! When that fails there is no weaker fallback for them, because none works: the launch is refused.
//!
//! Folders the game writes its own data in (game folder, assets, log files) must stay the real ones. They
//! go through a directory junction, else an 8.3 name, else a path relative to the working directory: Java only
//! opens files through them, with UTF-16 calls, so what they canonicalize to does not matter, and a PC
//! where no junction can be made still works. The working directory is a junction, else an 8.3 name, else it
//! stays as it is: `user.dir` comes from `GetCurrentDirectoryW` and is never converted, so that is harmless
//! (and logged).
//!
//! The originals are never touched; a link whose size or time differs from the original (an update, a repair)
//! is made again. The decisions are pure functions over [`AnsiPaths`], tested on every platform; the Windows
//! API sits behind `cfg(windows)`.

use crate::{Error, Result};
use std::collections::HashMap;

/// What the platform says about the active ANSI code page.
pub(crate) trait AnsiPaths {
    /// The active ANSI code page (`GetACP()`); 0 where there is none.
    fn code_page(&self) -> u32;
    /// Whether `text` converts to the code page with no replacement character and no best-fit
    /// substitution (so "é" to "e" counts as lost too).
    fn representable(&self, text: &str) -> bool;
    /// The 8.3 short form of an existing path, if there is one.
    fn short_path(&self, path: &str) -> Option<String>;

    /// Folders that may hold a directory link, best first (`%PUBLIC%`, `%ProgramData%`); none by default.
    fn link_roots(&self) -> Vec<String> {
        Vec::new()
    }
    /// Creates `path` as a folder if it is missing (one level, the parent must exist). `true` when it is a
    /// folder afterwards.
    fn ensure_folder(&self, _path: &str) -> bool {
        false
    }
    /// What `path` is, without following it.
    fn link_state(&self, _path: &str) -> LinkState {
        LinkState::Other
    }
    /// Creates the directory junction `link` pointing at the existing folder `target`.
    fn create_junction(&self, _link: &str, _target: &str) -> bool {
        false
    }
    /// Removes the junction `link` itself (never what it points at, never a real folder).
    fn remove_junction(&self, _link: &str) -> bool {
        false
    }
    /// Whether `path` is an existing folder (a junction needs one to point at).
    fn is_dir(&self, _path: &str) -> bool {
        true
    }
    /// Whether `path` is an existing regular file (hard links are made for these).
    fn is_file(&self, _path: &str) -> bool {
        false
    }
    /// Size and last-write time of the file `path` (followed), if it exists.
    fn file_stamp(&self, _path: &str) -> Option<(u64, u64)> {
        None
    }
    /// Makes `link` a hard link to the file `source` (the folder of `link` exists).
    fn hard_link(&self, _link: &str, _source: &str) -> bool {
        false
    }
    /// Makes `link` a copy of the file `source` (keeping its write time).
    fn copy_file(&self, _link: &str, _source: &str) -> bool {
        false
    }
    /// Removes the regular file `link` (never a folder, never a link to a folder, never what a link points at).
    fn remove_file(&self, _link: &str) -> bool {
        false
    }
    /// The entries of the folder `path` (name, is a real folder), links to folders left out.
    fn list_dir(&self, _path: &str) -> Vec<(String, bool)> {
        Vec::new()
    }
}

/// What a path is, for the junction fallback (only Windows creates one; the tests do everywhere).
#[cfg_attr(not(windows), allow(dead_code))]
#[derive(Debug, Clone, PartialEq, Eq)]
pub(crate) enum LinkState {
    Missing,
    /// A directory junction and the folder it points at.
    Junction(String),
    /// Anything else (a real folder, a file, a symbolic link): never touched.
    Other,
}

/// The real thing: Windows' code page and short names. Elsewhere nothing is ever lost.
pub(crate) struct Native;

#[cfg(not(windows))]
impl AnsiPaths for Native {
    fn code_page(&self) -> u32 {
        0
    }
    fn representable(&self, _: &str) -> bool {
        true
    }
    fn short_path(&self, _: &str) -> Option<String> {
        None
    }
}

#[cfg(windows)]
impl AnsiPaths for Native {
    fn code_page(&self) -> u32 {
        // SAFETY: no arguments, no pointers.
        unsafe { windows_sys::Win32::Globalization::GetACP() }
    }

    fn representable(&self, text: &str) -> bool {
        use windows_sys::Win32::Globalization::{WC_NO_BEST_FIT_CHARS, WideCharToMultiByte};
        // Only these two hold all of Unicode. For every other code page `WC_NO_BEST_FIT_CHARS` is valid
        // and Windows is asked; where a code page rejects the flag the call fails (0 written) and the
        // text counts as lost, which errs on the safe side (a rewrite or a refusal).
        if matches!(self.code_page(), UTF_8 | 54936) || text.is_ascii() {
            return true;
        }
        let wide: Vec<u16> = text.encode_utf16().collect();
        let (Ok(len), Some(capacity)) = (i32::try_from(wide.len()), wide.len().checked_mul(4))
        else {
            return false;
        };
        let Ok(capacity_i32) = i32::try_from(capacity) else {
            return false;
        };
        let mut out = vec![0u8; capacity];
        let mut used_default = 0i32;
        // SAFETY: `wide` and `out` are live for the call and their lengths are passed with them.
        let written = unsafe {
            WideCharToMultiByte(
                self.code_page(),
                WC_NO_BEST_FIT_CHARS,
                wide.as_ptr(),
                len,
                out.as_mut_ptr(),
                capacity_i32,
                std::ptr::null(),
                &mut used_default,
            )
        };
        written > 0 && used_default == 0
    }

    fn short_path(&self, path: &str) -> Option<String> {
        use windows_sys::Win32::Storage::FileSystem::GetShortPathNameW;
        let wide: Vec<u16> = path.encode_utf16().chain(Some(0)).collect();
        // SAFETY: `wide` is NUL-terminated; a null buffer of length 0 asks for the size.
        let needed = unsafe { GetShortPathNameW(wide.as_ptr(), std::ptr::null_mut(), 0) };
        if needed == 0 {
            return None;
        }
        let mut buffer = vec![0u16; needed as usize];
        // SAFETY: `buffer` holds `needed` units.
        let written =
            unsafe { GetShortPathNameW(wide.as_ptr(), buffer.as_mut_ptr(), buffer.len() as u32) };
        if written == 0 || written as usize >= buffer.len() {
            return None;
        }
        String::from_utf16(&buffer[..written as usize]).ok()
    }

    fn link_roots(&self) -> Vec<String> {
        ["PUBLIC", "ProgramData"]
            .iter()
            .filter_map(|name| std::env::var(name).ok())
            .filter(|v| !v.is_empty())
            .collect()
    }

    fn ensure_folder(&self, path: &str) -> bool {
        match std::fs::create_dir(path) {
            Ok(()) => true,
            // A junction or symbolic link is no `is_dir` here (std counts both as links). Not
            // `junction::exists`: it reports an ordinary folder as an error, which once made every
            // second use of a folder fail (ARC-VG74BS).
            Err(e) if e.kind() == std::io::ErrorKind::AlreadyExists => {
                let real = std::fs::symlink_metadata(path).is_ok_and(|m| m.is_dir());
                if !real {
                    log::warn!("{path} is in the way: not a real folder");
                }
                real
            }
            Err(e) => {
                log::warn!("could not create the ANSI-safe folder {path}: {e}");
                false
            }
        }
    }

    fn link_state(&self, path: &str) -> LinkState {
        match std::fs::symlink_metadata(path) {
            Err(e) if e.kind() == std::io::ErrorKind::NotFound => LinkState::Missing,
            Ok(m) if m.is_symlink() => match std::fs::read_link(path) {
                Ok(target) => LinkState::Junction(target.to_string_lossy().into_owned()),
                Err(e) => {
                    log::warn!("could not read the link {path}: {e}");
                    LinkState::Other
                }
            },
            _ => LinkState::Other,
        }
    }

    fn create_junction(&self, link: &str, target: &str) -> bool {
        match junction::create(target, link) {
            Ok(()) => true,
            Err(e) => {
                log::warn!("could not create the junction {link}: {e}");
                // It makes the folder first: an empty one left behind would block the name for good. A
                // name that was taken (another launch was faster) is not ours to remove.
                if e.kind() != std::io::ErrorKind::AlreadyExists {
                    let _ = std::fs::remove_dir(link);
                }
                false
            }
        }
    }

    fn remove_junction(&self, link: &str) -> bool {
        // `remove_dir` on a junction removes the link, never what it points at.
        std::fs::symlink_metadata(link).is_ok_and(|m| m.is_symlink())
            && std::fs::remove_dir(link).is_ok()
    }

    fn is_dir(&self, path: &str) -> bool {
        std::path::Path::new(path).is_dir()
    }

    fn is_file(&self, path: &str) -> bool {
        std::path::Path::new(path).is_file()
    }

    fn file_stamp(&self, path: &str) -> Option<(u64, u64)> {
        let meta = std::fs::metadata(path).ok()?;
        if !meta.is_file() {
            return None;
        }
        let nanos = meta
            .modified()
            .ok()?
            .duration_since(std::time::UNIX_EPOCH)
            .ok()?
            .as_nanos();
        Some((meta.len(), u64::try_from(nanos).ok()?))
    }

    fn hard_link(&self, link: &str, source: &str) -> bool {
        std::fs::hard_link(source, link)
            .inspect_err(|e| log::debug!("no hard link {link}, copying: {e}"))
            .is_ok()
    }

    fn copy_file(&self, link: &str, source: &str) -> bool {
        // Next to the destination, then renamed: a launch that reads the half-written copy never happens.
        let part = format!("{link}.part");
        let _ = std::fs::remove_file(&part);
        if let Err(e) = std::fs::copy(source, &part) {
            log::warn!("could not copy to {link}: {e}");
            let _ = std::fs::remove_file(&part);
            return false;
        }
        if let Err(e) = std::fs::rename(&part, link) {
            log::warn!("could not put the copy at {link}: {e}");
            let _ = std::fs::remove_file(&part);
            return false;
        }
        true
    }

    fn remove_file(&self, link: &str) -> bool {
        // symlink_metadata does not follow: a symbolic link (a reparse point) is not a regular file here.
        std::fs::symlink_metadata(link).is_ok_and(|m| m.file_type().is_file())
            && std::fs::remove_file(link).is_ok()
    }

    fn list_dir(&self, path: &str) -> Vec<(String, bool)> {
        let Ok(entries) = std::fs::read_dir(path) else {
            return Vec::new();
        };
        entries
            .flatten()
            .filter_map(|e| {
                let kind = e.file_type().ok()?;
                let name = e.file_name().into_string().ok()?;
                // `is_dir` is false for a junction or a symbolic link: those are skipped.
                (kind.is_dir() || kind.is_file()).then_some((name, kind.is_dir()))
            })
            .collect()
    }
}

/// What was rewritten, for the launcher log. Holds counts only, never a path.
#[derive(Debug, Default, Clone, PartialEq, Eq)]
pub(crate) struct Rewrites {
    pub code_page: u32,
    pub shortened: usize,
    pub relative: usize,
    /// Paths (the executable and the working directory included) reached through a directory junction.
    pub junctioned: usize,
    /// Files exposed as a hard link or a copy in a real ANSI-safe folder.
    pub linked: usize,
    /// Non-ANSI paths that stayed as they are (only the working directory can).
    pub kept: usize,
    /// How the Java executable / the working directory were rewritten.
    pub exe: Option<&'static str>,
    pub cwd: Option<&'static str>,
}

/// The log line that records it: the fact the crash report's diagnosis looks for.
pub(crate) const LOG_PREFIX: &str = "[Arctic diagnostics] non-ANSI launch paths: ";

impl Rewrites {
    pub(crate) fn is_empty(&self) -> bool {
        self.shortened + self.relative + self.junctioned + self.linked + self.kept == 0
    }

    pub(crate) fn merge(&mut self, other: &Self) {
        self.shortened += other.shortened;
        self.relative += other.relative;
        self.junctioned += other.junctioned;
        self.linked += other.linked;
        self.kept += other.kept;
        self.exe = self.exe.or(other.exe);
        self.cwd = self.cwd.or(other.cwd);
    }

    pub(crate) fn log_line(&self) -> String {
        // Every one of these is a path that wanted a junction and could not get one.
        let without = self.shortened + self.relative + self.kept;
        let junctions = if without > 0 {
            format!("; no junction could be made for {without} path(s)")
        } else {
            String::new()
        };
        format!(
            "{LOG_PREFIX}ANSI code page {}; {} path(s) rewritten ({} through a directory junction, {} to 8.3 short names, {} relative to the game folder, {} hard-linked or copied into an ANSI-safe folder); exe rewritten={}; cwd rewritten={}{junctions}",
            self.code_page,
            self.shortened + self.relative + self.junctioned + self.linked,
            self.junctioned,
            self.shortened,
            self.relative,
            self.linked,
            self.exe.unwrap_or("no"),
            self.cwd.unwrap_or("no")
        )
    }
}

/// The error for a path nothing can make readable. No path in it; `why` goes to the launcher log.
pub(crate) fn refusal(code_page: u32, why: &str) -> Error {
    log::warn!(
        "launch refused, a non-ANSI path stays unreadable (ANSI code page {code_page}): {why}"
    );
    let cause = if code_page == UTF_8 {
        "contains an emoji or another special character that Java can't use in a file path"
            .to_owned()
    } else {
        format!(
            "contains characters that Windows' ANSI code page {code_page} can't hold or Java can't use"
        )
    };
    Error::Other(format!(
        "Java can't read one of this PC's file paths: a folder name in it (usually the Windows user \
         folder) {cause}, and Arctic could not make the files reachable through a plain \
         folder. Move the data folder to a plain path like C:\\ArcticData (Settings > Storage), then press Play again."
    ))
}

const UTF_8: u32 = 65001;

/// Whether Java on this PC can use `text` as a path: the code page holds it and it has no character outside
/// the Basic Multilingual Plane (see the module's notes on `file:` URLs). Always true where there is no ANSI
/// code page (not Windows).
pub(crate) fn readable(env: &dyn AnsiPaths, text: &str) -> bool {
    env.code_page() == 0 || (!has_supplementary(text) && env.representable(text))
}

fn has_supplementary(text: &str) -> bool {
    text.chars().any(|c| u32::from(c) > 0xFFFF)
}

fn is_separator(c: char) -> bool {
    c == '\\' || c == '/'
}

/// Whether `text` can go to Java as it is. In an `@argfile` the bytes are UTF-8 whatever the code page,
/// and Java reads them in the code page, so only ASCII (or a UTF-8 code page) survives there.
fn fits(env: &dyn AnsiPaths, text: &str, in_argfile: bool) -> bool {
    if in_argfile && !matches!(env.code_page(), 0 | UTF_8) {
        text.is_ascii()
    } else {
        readable(env, text)
    }
}

/// Whether `text` reads as a file path: a drive or UNC prefix, or a piece that ends in `.jar` or `.dll`.
fn looks_like_path(text: &str) -> bool {
    let bytes = text.as_bytes();
    let prefixed = (0..bytes.len())
        .any(|i| (i == 0 || !bytes[i - 1].is_ascii_alphanumeric()) && starts_path(bytes, i));
    prefixed
        || text.split([';', ',']).any(|piece| {
            let piece = piece.trim_end_matches(['"', '\'']).to_ascii_lowercase();
            piece.ends_with(".jar") || piece.ends_with(".dll")
        })
}

/// Whether a path (drive `C:\` or UNC `\\`) starts at byte `i`.
fn starts_path(bytes: &[u8], i: usize) -> bool {
    let drive = bytes[i].is_ascii_alphabetic()
        && bytes.get(i + 1) == Some(&b':')
        && bytes.get(i + 2).is_some_and(|c| matches!(c, b'\\' | b'/'));
    drive || (bytes[i] == b'\\' && bytes.get(i + 1) == Some(&b'\\'))
}

/// Byte ranges of the absolute Windows paths in one argument: `C:\...`, `\\server\...`, found at the start
/// or after `=`, `:`, `;`, `,`, `@`, a quote or `file:///`, and running to the next `;` (a classpath
/// separator) or to a `,` that starts another path (a list of paths). A `-javaagent:` value stops after
/// `.jar`, where the agent's options start.
fn path_spans(arg: &str) -> Vec<(usize, usize)> {
    let bytes = arg.as_bytes();
    let agent = arg.starts_with("-javaagent:");
    let mut spans = Vec::new();
    let mut i = 0;
    while i < bytes.len() {
        let after_boundary = i == 0
            || matches!(bytes[i - 1], b'=' | b':' | b';' | b',' | b'@' | b'"')
            || bytes[..i].ends_with(b"file:///");
        if !(after_boundary && starts_path(bytes, i)) {
            i += 1;
            continue;
        }
        let mut end = (i..bytes.len())
            .find(|&j| {
                bytes[j] == b';'
                    || (bytes[j] == b',' && j + 1 < bytes.len() && starts_path(bytes, j + 1))
            })
            .unwrap_or(arg.len());
        if agent && let Some(n) = arg[i..end].to_ascii_lowercase().find(".jar=") {
            end = i + n + ".jar".len();
        }
        spans.push((i, end));
        i = end;
    }
    spans
}

/// `path` as the short form of its longest existing part plus the rest (a file about to be written has no
/// short name of its own).
fn shorten(path: &str, env: &dyn AnsiPaths) -> Option<String> {
    let mut rest: Vec<&str> = Vec::new();
    let mut current = path.trim_end_matches(is_separator);
    loop {
        if let Some(short) = env.short_path(current) {
            let mut out = short.trim_end_matches(is_separator).to_owned();
            for part in rest.iter().rev() {
                out.push('\\');
                out.push_str(part);
            }
            return Some(out);
        }
        let at = current.rfind(is_separator)?;
        rest.push(&current[at + 1..]);
        current = &current[..at];
        if current.is_empty() || current.ends_with(':') {
            return None;
        }
    }
}

/// `path` relative to the directory `base` (both absolute, on the same drive, no `.` or `..` inside).
fn relative(path: &str, base: &str) -> Option<String> {
    let split = |s: &str| -> Vec<String> {
        s.split(is_separator)
            .filter(|p| !p.is_empty())
            .map(str::to_owned)
            .collect()
    };
    let drive = |s: &str| s.len() >= 3 && s.as_bytes()[1] == b':';
    if !drive(path) || !drive(base) {
        return None;
    }
    let (path, base) = (split(path), split(base));
    if path.iter().chain(&base).any(|p| p == "." || p == "..") {
        return None;
    }
    if !path[0].eq_ignore_ascii_case(&base[0]) {
        return None;
    }
    let common = path
        .iter()
        .zip(&base)
        // NTFS folds case with its own table: count a part as shared only when both foldings agree, so a
        // doubtful letter yields a longer (still correct) path, never a wrong one.
        .take_while(|(a, b)| {
            a.to_lowercase() == b.to_lowercase() && a.to_uppercase() == b.to_uppercase()
        })
        .count();
    let mut out: Vec<&str> = vec![".."; base.len() - common];
    out.extend(path[common..].iter().map(String::as_str));
    if out.is_empty() {
        out.push(".");
    }
    Some(out.join("\\"))
}

enum Fix {
    Junction(String),
    Linked(String),
    Short(String),
    Relative(String),
}

/// Junctions made or found during one pass, by target folder (lowercased): the same folder is linked once.
type Links = HashMap<String, Option<String>>;

/// `path` split at the deepest folder whose own name is lost: the folder to link and the rest of the path
/// (`\a\b`, plain). `None` for a path with a drive that has no lost part, a UNC or device path, or one with
/// `.` / `..` in it. The last part may be the lost one (a folder named with an emoji, linked as a whole).
fn link_split(path: &str, env: &dyn AnsiPaths, in_argfile: bool) -> Option<(String, String)> {
    let p = path.strip_prefix("\\\\?\\").unwrap_or(path);
    let b = p.as_bytes();
    if b.len() < 3 || !b[0].is_ascii_alphabetic() || b[1] != b':' || !is_separator(b[2] as char) {
        return None;
    }
    let parts: Vec<&str> = p[3..]
        .split(is_separator)
        .filter(|c| !c.is_empty())
        .collect();
    if parts.iter().any(|c| *c == "." || *c == "..") {
        return None;
    }
    let lost = parts.iter().rposition(|c| !fits(env, c, in_argfile))?;
    let join = |items: &[&str]| items.iter().map(|c| format!("\\{c}")).collect::<String>();
    let target = format!("{}{}", &p[..2], join(&parts[..=lost]));
    let mut rest = join(&parts[lost + 1..]);
    if p.ends_with(is_separator) && !parts[lost + 1..].is_empty() {
        rest.push('\\');
    }
    Some((target, rest))
}

/// `path` through a directory junction to its lost part, when one can be made and the result is readable.
fn through_junction(
    path: &str,
    env: &dyn AnsiPaths,
    in_argfile: bool,
    links: &mut Links,
) -> Option<String> {
    let (target, rest) = link_split(path, env, in_argfile)?;
    let link = links
        .entry(target.to_lowercase())
        .or_insert_with(|| {
            if env.is_dir(&target) {
                junction_to(&target, env)
            } else {
                None
            }
        })
        .clone()?;
    let through = format!("{link}{rest}");
    fits(env, &through, in_argfile).then_some(through)
}

/// What Java does with a path argument, which decides how it is made readable.
#[derive(Clone, Copy, PartialEq, Eq)]
enum Kind {
    /// A file Java only reads and may canonicalize (jar, zip, library, log configuration): a hard link or copy.
    File,
    /// A folder native libraries are loaded from or unpacked into: a real folder of hard links.
    Natives,
    /// Anything else (the game's folders, files it writes): writes must land in the real folder.
    Other,
}

/// Properties whose value is a folder of native libraries; Java loads each library by its canonical path.
/// The last three are where LWJGL, JNA and Netty unpack theirs (Minecraft 1.19+ sets them).
const NATIVES_KEYS: [&str; 7] = [
    "-Djava.library.path=",
    "-Dorg.lwjgl.librarypath=",
    "-Djna.boot.library.path=",
    "-Djna.library.path=",
    "-Dorg.lwjgl.system.SharedLibraryExtractPath=",
    "-Djna.tmpdir=",
    "-Dio.netty.native.workdir=",
];

fn kind_of(arg: &str, path: &str) -> Kind {
    let lower = path.to_ascii_lowercase();
    if [".jar", ".zip", ".dll"].iter().any(|e| lower.ends_with(e))
        || (arg.starts_with("-Dlog4j") && lower.ends_with(".xml"))
    {
        Kind::File
    } else if NATIVES_KEYS.iter().any(|k| arg.starts_with(k)) {
        Kind::Natives
    } else {
        Kind::Other
    }
}

fn fix_path(
    path: &str,
    base: &str,
    env: &dyn AnsiPaths,
    in_argfile: bool,
    allow_relative: bool,
    kind: Kind,
    links: &mut Links,
) -> std::result::Result<Fix, &'static str> {
    match kind {
        Kind::File if env.is_file(path) => {
            if let Some(linked) = through_hard_link(path, env, in_argfile) {
                return Ok(Fix::Linked(linked));
            }
            // Whatever else names it, Java ends up with the real path: that is only usable for a file it
            // opens itself (UTF-16) and can build a URL from.
            if has_supplementary(path) || path.to_ascii_lowercase().ends_with(".dll") {
                return Err(
                    "a file Java loads could be neither linked nor copied into an ANSI-safe folder",
                );
            }
        }
        Kind::Natives => {
            return natives_mirror(path, env, in_argfile)
                .map(Fix::Linked)
                .ok_or("the natives folder could not be mirrored in an ANSI-safe folder");
        }
        Kind::File | Kind::Other => {}
    }
    if let Some(through) = through_junction(path, env, in_argfile, links) {
        return Ok(Fix::Junction(through));
    }
    if let Some(short) = shorten(path, env)
        && fits(env, &short, in_argfile)
    {
        return Ok(Fix::Short(short));
    }
    if allow_relative
        && let Some(relative) = relative(path, base)
        && fits(env, &relative, in_argfile)
    {
        return Ok(Fix::Relative(relative));
    }
    Err("no junction, 8.3 short name or relative path names one of the game's folders")
}

/// How [`rewrite_args`] treats the arguments.
#[derive(Clone, Copy, PartialEq, Eq)]
pub(crate) enum Use {
    /// Java's command line: jars and natives are only read.
    Launch,
    /// The same for the text of an `@argfile`.
    ArgFile,
    /// A tool's own arguments: a jar may be its output, so no file is ever replaced by a link to it.
    Tool,
}

/// `args` with every path the code page can't represent made readable. `base` is the game folder Java runs
/// in. Arguments that are fine come back untouched.
pub(crate) fn rewrite_args(
    args: &[String],
    base: &str,
    env: &dyn AnsiPaths,
    usage: Use,
) -> Result<(Vec<String>, Rewrites)> {
    let in_argfile = usage == Use::ArgFile;
    let mut total = Rewrites {
        code_page: env.code_page(),
        ..Rewrites::default()
    };
    let mut out = Vec::with_capacity(args.len());
    let mut links = Links::new();
    for arg in args {
        if fits(env, arg, in_argfile) {
            out.push(arg.clone());
            continue;
        }
        let mut text = arg.clone();
        let mut done = Rewrites::default();
        for (start, end) in path_spans(arg).into_iter().rev() {
            let path = &arg[start..end];
            if fits(env, path, in_argfile) {
                continue;
            }
            // A `file:///` URI can't hold a relative path.
            let uri = arg[..start].ends_with("file:///");
            let kind = if usage == Use::Tool {
                Kind::Other
            } else {
                kind_of(arg, path)
            };
            match fix_path(path, base, env, in_argfile, !uri, kind, &mut links) {
                Ok(Fix::Linked(p)) => {
                    done.linked += 1;
                    text.replace_range(start..end, &p);
                }
                Ok(Fix::Junction(p)) => {
                    done.junctioned += 1;
                    text.replace_range(start..end, &p);
                }
                Ok(Fix::Short(p)) => {
                    done.shortened += 1;
                    text.replace_range(start..end, &p);
                }
                Ok(Fix::Relative(p)) => {
                    done.relative += 1;
                    text.replace_range(start..end, &p);
                }
                Err(why) => return Err(refusal(total.code_page, why)),
            }
        }
        // Text the spans missed (a relative path, a path in the middle of a value) is still lost in Java if
        // it looks like a path: refuse. A name, title or JSON with a slash in it is not one; a `?` does no harm.
        if !fits(env, &text, in_argfile) && looks_like_path(&text) {
            return Err(refusal(
                total.code_page,
                "an argument holds a path in a form that can't be rewritten",
            ));
        }
        total.merge(&done);
        out.push(text);
    }
    Ok((out, total))
}

/// A stable name for a folder (FNV-1a 64 of its lowercased path), so the same folder always gets the same
/// junction and two folders never share one.
fn link_name(dir: &str) -> String {
    format!("dir-{}", dir_hash(dir))
}

fn dir_hash(dir: &str) -> String {
    let mut hash: u64 = 0xcbf2_9ce4_8422_2325;
    for byte in dir.trim_end_matches(is_separator).to_lowercase().bytes() {
        hash ^= u64::from(if byte == b'/' { b'\\' } else { byte });
        hash = hash.wrapping_mul(0x0100_0000_01b3);
    }
    format!("{hash:016x}")
}

/// Whether two Windows folder paths name the same place (case, separators, `\\?\` prefix, trailing `\`).
fn same_folder(a: &str, b: &str) -> bool {
    let norm = |s: &str| {
        s.trim_start_matches("\\\\?\\")
            .replace('/', "\\")
            .trim_end_matches('\\')
            .to_lowercase()
    };
    norm(a) == norm(b)
}

/// An ANSI-safe junction to the folder `dir`, created or reused. `None` when there is no place for one. A
/// junction that points elsewhere is replaced; a real folder or file in the way is left alone and skipped.
fn junction_to(dir: &str, env: &dyn AnsiPaths) -> Option<String> {
    let name = link_name(dir);
    for root in env.link_roots() {
        // A second folder name per runtime: the first may be one another Windows user made and we can't write in.
        for folder in [
            "ArcticLauncher".to_owned(),
            format!("ArcticLauncher-{name}"),
        ] {
            let folder = format!("{}\\{folder}", root.trim_end_matches(is_separator));
            let link = format!("{folder}\\{name}");
            if !readable(env, &link) || !env.ensure_folder(&folder) {
                continue;
            }
            match env.link_state(&link) {
                LinkState::Junction(target) if same_folder(&target, dir) => return Some(link),
                LinkState::Junction(_) if !env.remove_junction(&link) => continue,
                LinkState::Junction(_) | LinkState::Missing => {}
                LinkState::Other => continue,
            }
            // Asked again whatever it says: another launch may have made it in the meantime.
            env.create_junction(&link, dir);
            if matches!(env.link_state(&link), LinkState::Junction(t) if same_folder(&t, dir)) {
                return Some(link);
            }
        }
    }
    None
}

/// Real folders for the mirror of `dir`'s lost part: `<root>\ArcticLauncher[-dir-<hash>]\files-<hash>`, each
/// created if missing. Never a junction (see [`AnsiPaths::ensure_folder`]).
fn mirror_bases<'a>(dir: &str, env: &'a dyn AnsiPaths) -> impl Iterator<Item = String> + 'a {
    let hash = dir_hash(dir);
    // One at a time: the next place is only touched when the one before it did not work out.
    env.link_roots()
        .into_iter()
        .flat_map(|root| [(root.clone(), false), (root, true)])
        .filter_map(move |(root, own)| {
            let root = root.trim_end_matches(is_separator);
            let folder = if own {
                format!("{root}\\ArcticLauncher-dir-{hash}")
            } else {
                format!("{root}\\ArcticLauncher")
            };
            let base = format!("{folder}\\files-{hash}");
            (readable(env, &base) && env.ensure_folder(&folder) && env.ensure_folder(&base))
                .then_some(base)
        })
}

/// Makes `dest`'s parent folders (below `base`) real folders. `false` when one is in the way.
fn ensure_parents(base: &str, rest: &str, env: &dyn AnsiPaths) -> bool {
    let parts: Vec<&str> = rest.split(is_separator).filter(|p| !p.is_empty()).collect();
    let mut current = base.to_owned();
    for part in parts.iter().take(parts.len().saturating_sub(1)) {
        current = format!("{current}\\{part}");
        if !env.ensure_folder(&current) {
            return false;
        }
    }
    true
}

/// `link` is a current hard link (or copy) of the file `source` afterwards. A link whose size or time
/// differs (the original was replaced by an update or a repair) is removed, only if it is a regular file,
/// and made again; one that matches is left alone. The original is only ever read.
fn place_file(link: &str, source: &str, env: &dyn AnsiPaths) -> bool {
    let Some(stamp) = env.file_stamp(source) else {
        return false;
    };
    let current = env.file_stamp(link);
    if current == Some(stamp) {
        return true;
    }
    if current.is_some() && !env.remove_file(link) {
        return false;
    }
    (env.hard_link(link, source) || env.copy_file(link, source))
        && env.file_stamp(link) == Some(stamp)
}

/// The existing file `path` as a hard link (or copy) in a real ANSI-safe folder that mirrors its place below
/// the deepest lost folder, so `File.getCanonicalFile` keeps the ANSI-safe name.
fn through_hard_link(path: &str, env: &dyn AnsiPaths, in_argfile: bool) -> Option<String> {
    let (target, rest) = link_split(path, env, in_argfile)?;
    if rest.is_empty() || !env.is_file(path) {
        return None;
    }
    for base in mirror_bases(&target, env) {
        let dest = format!("{base}{rest}");
        if fits(env, &dest, in_argfile)
            && ensure_parents(&base, &rest, env)
            && place_file(&dest, path, env)
        {
            return Some(dest);
        }
    }
    None
}

/// How big a folder may be to be mirrored: a runtime has a few hundred files, a mistaken folder (a whole
/// home) many more.
const MAX_DEPTH: usize = 12;
const MAX_ENTRIES: usize = 20_000;

/// The files and folders (path below `dir`, is a folder) of `dir`, parents first, without the entries of
/// `dir` itself that `skip` names. `None` when it is too big.
fn walk(dir: &str, env: &dyn AnsiPaths, skip: fn(&str) -> bool) -> Option<Vec<(String, bool)>> {
    let dir = dir.trim_end_matches(is_separator);
    let mut out = Vec::new();
    let mut todo = vec![(String::new(), 0usize)];
    while let Some((rel, depth)) = todo.pop() {
        if depth > MAX_DEPTH {
            return None;
        }
        for (name, is_folder) in env.list_dir(&format!("{dir}{rel}")) {
            if depth == 0 && skip(&name) {
                continue;
            }
            let item = format!("{rel}\\{name}");
            if is_folder {
                todo.push((item.clone(), depth + 1));
            }
            out.push((item, is_folder));
        }
        if out.len() > MAX_ENTRIES {
            return None;
        }
    }
    out.sort();
    Some(out)
}

/// The folder `path` as a real ANSI-safe folder holding hard links (or copies) of its files. `prune`: files
/// that are only in the mirror are removed (an update dropped them). `None` when a file can't be placed.
fn mirror(
    path: &str,
    env: &dyn AnsiPaths,
    in_argfile: bool,
    skip: fn(&str) -> bool,
    prune: bool,
) -> Option<String> {
    let (target, rest) = link_split(path, env, in_argfile)?;
    let entries = walk(path, env, skip)?;
    let source = path.trim_end_matches(is_separator);
    mirror_bases(&target, env).find_map(|base| {
        let dest = format!("{base}{rest}");
        let root = dest.trim_end_matches(is_separator);
        let placed = fits(env, &dest, in_argfile)
            && ensure_parents(&base, &format!("{rest}\\x"), env)
            && entries.iter().all(|(item, folder)| {
                let to = format!("{root}{item}");
                if *folder {
                    env.ensure_folder(&to)
                } else {
                    fits(env, &to, in_argfile) && place_file(&to, &format!("{source}{item}"), env)
                }
            });
        if !placed {
            return None;
        }
        if prune {
            let wanted: std::collections::HashSet<&str> =
                entries.iter().map(|(item, _)| item.as_str()).collect();
            for (item, folder) in walk(root, env, |_| false).unwrap_or_default() {
                if !folder && !wanted.contains(item.as_str()) {
                    env.remove_file(&format!("{root}{item}"));
                }
            }
        }
        Some(dest)
    })
}

/// A natives folder, mirrored. An empty or missing one gives an empty real folder: the game unpacks its
/// libraries into it and loads them from there. What it unpacks stays (nothing is pruned).
fn natives_mirror(path: &str, env: &dyn AnsiPaths, in_argfile: bool) -> Option<String> {
    if env.is_file(path) {
        return None;
    }
    mirror(path, env, in_argfile, |_| false, false)
}

/// Parts of a runtime Java does not need to run.
fn not_for_running(name: &str) -> bool {
    [
        "legal", "src.zip", "jmods", "include", "demo", "sample", "man",
    ]
    .iter()
    .any(|n| name.eq_ignore_ascii_case(n))
        || crate::java::is_runtime_control_file(name.as_ref())
}

/// The Java executable `<home>\bin\<name>` in a mirror of its runtime.
fn mirrored_exe(exe: &str, env: &dyn AnsiPaths) -> std::result::Result<String, &'static str> {
    let split = |s: &str| s.rfind(is_separator);
    let name_at = split(exe).ok_or("the Java executable has no folder")?;
    let bin_at = split(&exe[..name_at]).ok_or("the Java executable is not in a bin folder")?;
    if !exe[bin_at + 1..name_at].eq_ignore_ascii_case("bin") {
        return Err("the Java executable is not in a bin folder");
    }
    let home = mirror(&exe[..bin_at], env, false, not_for_running, true)
        .ok_or("the Java runtime could not be mirrored in an ANSI-safe folder")?;
    let run = format!(
        "{}\\bin\\{}",
        home.trim_end_matches(is_separator),
        &exe[name_at + 1..]
    );
    let stamp = env.file_stamp(&run);
    if !readable(env, &run) || stamp.is_none() || stamp != env.file_stamp(exe) {
        return Err("the mirrored Java runtime lacks the executable");
    }
    Ok(run)
}

/// The Java executable as a path Java can run its own runtime from: the path itself, or the same file in a
/// real ANSI-safe mirror of the runtime (see the module's notes), or a refusal. A junction or 8.3 name starts
/// Java too, and even passes `java -version`, but Java then can't load its own libraries.
pub(crate) fn rewrite_exe(exe: &str, env: &dyn AnsiPaths) -> Result<(String, Rewrites)> {
    let mut rewrites = Rewrites {
        code_page: env.code_page(),
        ..Rewrites::default()
    };
    if readable(env, exe) {
        return Ok((exe.to_owned(), rewrites));
    }
    let run = mirrored_exe(exe, env).map_err(|why| refusal(rewrites.code_page, why))?;
    rewrites.linked = 1;
    rewrites.exe = Some("hard-linked runtime");
    Ok((run, rewrites))
}

/// The folder Java is started in: through a junction when its path is lost, else by its 8.3 name, else as
/// it is. All three are the real folder, so everything the game writes lands there.
pub(crate) fn rewrite_dir(dir: &str, env: &dyn AnsiPaths) -> (String, Rewrites) {
    let mut rewrites = Rewrites {
        code_page: env.code_page(),
        ..Rewrites::default()
    };
    if readable(env, dir) {
        return (dir.to_owned(), rewrites);
    }
    if let Some(through) = through_junction(dir, env, false, &mut Links::new()) {
        rewrites.junctioned = 1;
        rewrites.cwd = Some("junction");
        return (through, rewrites);
    }
    if let Some(short) = env.short_path(dir)
        && readable(env, &short)
    {
        rewrites.shortened = 1;
        rewrites.cwd = Some("8.3 short name");
        return (short, rewrites);
    }
    rewrites.kept = 1;
    rewrites.cwd = Some("no (kept, Java reads it as UTF-16)");
    (dir.to_owned(), rewrites)
}

/// A real ANSI-safe folder for temporary files when `temp` is not one (`real`: what it canonicalizes to;
/// `%TEMP%` is often an 8.3 name). Mods unpack native libraries there and load them by their canonical path.
pub(crate) fn temp_folder(temp: &str, real: &str, env: &dyn AnsiPaths) -> Option<String> {
    let lost = [real, temp].into_iter().find(|p| !readable(env, p))?;
    let (target, _) = link_split(lost, env, false)?;
    mirror_bases(&target, env)
        .map(|base| format!("{base}\\tmp"))
        .find(|dir| env.ensure_folder(dir))
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::collections::HashMap;

    /// The two uses the game's own command line has.
    fn rewrite_args(
        args: &[String],
        base: &str,
        env: &dyn AnsiPaths,
        in_argfile: bool,
    ) -> Result<(Vec<String>, Rewrites)> {
        let usage = if in_argfile {
            Use::ArgFile
        } else {
            Use::Launch
        };
        super::rewrite_args(args, base, env, usage)
    }

    /// A code page holding ASCII and "é" only, and a volume with the given short names.
    struct Fake {
        unicode: bool,
        short: HashMap<&'static str, &'static str>,
    }

    impl Fake {
        fn latin(short: &[(&'static str, &'static str)]) -> Self {
            Self {
                unicode: false,
                short: short.iter().copied().collect(),
            }
        }
    }

    impl AnsiPaths for Fake {
        fn code_page(&self) -> u32 {
            if self.unicode { 65001 } else { 1252 }
        }
        fn representable(&self, text: &str) -> bool {
            self.unicode || text.chars().all(|c| c.is_ascii() || c == 'é')
        }
        fn short_path(&self, path: &str) -> Option<String> {
            self.short
                .get(path.replace('/', "\\").as_str())
                .map(|s| (*s).to_owned())
        }
    }

    use std::cell::RefCell;

    /// [`Fake`] plus a volume where junctions can be made under `C:\\Users\\Public`.
    struct Linking {
        base: Fake,
        roots: Vec<&'static str>,
        /// Folders that can't be written in (create fails).
        locked: Vec<&'static str>,
        links: RefCell<HashMap<String, LinkState>>,
        made: RefCell<Vec<String>>,
        removed: RefCell<Vec<String>>,
    }

    impl Linking {
        fn new(roots: &[&'static str]) -> Self {
            Self {
                base: Fake::latin(&[]),
                roots: roots.to_vec(),
                locked: Vec::new(),
                links: RefCell::new(HashMap::new()),
                made: RefCell::new(Vec::new()),
                removed: RefCell::new(Vec::new()),
            }
        }
    }

    impl AnsiPaths for Linking {
        fn code_page(&self) -> u32 {
            self.base.code_page()
        }
        fn representable(&self, text: &str) -> bool {
            self.base.representable(text)
        }
        fn short_path(&self, path: &str) -> Option<String> {
            self.base.short_path(path)
        }
        fn link_roots(&self) -> Vec<String> {
            self.roots.iter().map(|r| (*r).to_owned()).collect()
        }
        fn ensure_folder(&self, path: &str) -> bool {
            !self.locked.iter().any(|l| path.starts_with(l))
        }
        fn link_state(&self, path: &str) -> LinkState {
            self.links
                .borrow()
                .get(path)
                .cloned()
                .unwrap_or(LinkState::Missing)
        }
        fn create_junction(&self, link: &str, target: &str) -> bool {
            if self.locked.iter().any(|l| link.starts_with(l)) {
                return false;
            }
            self.made.borrow_mut().push(link.to_owned());
            self.links
                .borrow_mut()
                .insert(link.to_owned(), LinkState::Junction(target.to_owned()));
            true
        }
        fn remove_junction(&self, link: &str) -> bool {
            self.removed.borrow_mut().push(link.to_owned());
            self.links.borrow_mut().remove(link).is_some()
        }
    }

    const RT_EXE: &str = "C:\\Users\\TestUser🌹\\AppData\\Local\\ArcticLauncher\\runtimes\\.named\\java-runtime-epsilon\\Arctic Client\\bin\\Arctic Client.exe";
    const PUBLIC: &str = "C:\\Users\\Public";

    #[test]
    fn a_readable_java_path_and_folder_are_left_alone_even_with_links_available() {
        let env = Linking::new(&[PUBLIC]);
        for exe in [
            "C:\\jre\\bin\\javaw.exe",
            "C:\\Users\\José\\rt\\bin\\java.exe",
        ] {
            let (run, rewrites) = rewrite_exe(exe, &env).unwrap();
            assert_eq!(run, exe);
            assert!(rewrites.is_empty());
        }
        let (dir, rewrites) = rewrite_dir("C:\\Users\\José\\g", &env);
        assert_eq!(dir, "C:\\Users\\José\\g");
        assert!(rewrites.is_empty() && env.made.borrow().is_empty());
    }

    #[test]
    fn a_correct_junction_is_reused_and_a_stale_one_replaced() {
        let env = Linking::new(&[PUBLIC]);
        let (first, _) = rewrite_dir(BASE, &env);
        let (second, _) = rewrite_dir(BASE, &env);
        assert_eq!(first, second);
        assert_eq!(env.made.borrow().len(), 1);
        assert!(env.removed.borrow().is_empty());
        // The same name pointing elsewhere (a moved data folder, a hash clash) is replaced, once.
        let link = env.made.borrow()[0].clone();
        env.links
            .borrow_mut()
            .insert(link.clone(), LinkState::Junction("D:\\old".into()));
        let (third, _) = rewrite_dir(BASE, &env);
        assert_eq!(third, first);
        assert_eq!(*env.removed.borrow(), [link.as_str()]);
        assert_eq!(env.link_state(&link), LinkState::Junction(HOME.to_owned()));
        // Case, separators and the \\?\ prefix of the stored target don't make it "stale".
        env.links.borrow_mut().insert(
            link,
            LinkState::Junction(HOME.to_uppercase().replace('\\', "/")),
        );
        env.removed.borrow_mut().clear();
        rewrite_dir(BASE, &env);
        assert!(env.removed.borrow().is_empty());
    }

    #[test]
    fn a_real_folder_in_the_way_is_never_touched() {
        let env = Linking::new(&[PUBLIC]);
        let (first, _) = rewrite_dir(BASE, &env);
        let link = env.made.borrow()[0].clone();
        env.links.borrow_mut().insert(link, LinkState::Other);
        // The link name in the first folder is taken by something real: the second folder name is used.
        let (next, rewrites) = rewrite_dir(BASE, &env);
        assert_ne!(next, first);
        assert!(next.contains("ArcticLauncher-dir-"), "{next}");
        assert_eq!(rewrites.junctioned, 1);
        assert!(env.removed.borrow().is_empty());
    }

    #[test]
    fn two_folders_get_two_junctions_and_a_locked_place_falls_through_to_the_next() {
        let env = Linking::new(&[PUBLIC]);
        let (a, _) = rewrite_dir(BASE, &env);
        let (b, _) = rewrite_dir(&BASE.replace("TestUser", "Other"), &env);
        assert_ne!(a, b);
        assert_eq!(env.made.borrow().len(), 2);
        let mut env = Linking::new(&[PUBLIC, "C:\\ProgramData"]);
        env.locked = vec![PUBLIC];
        let (dir, rewrites) = rewrite_dir(BASE, &env);
        assert!(
            dir.starts_with("C:\\ProgramData\\ArcticLauncher\\dir-"),
            "{dir}"
        );
        assert_eq!(rewrites.junctioned, 1);
    }

    /// The runtime of [`RT_EXE`] and one stray file of an older build in its mirror.
    fn runtime_files() -> Vec<(String, (u64, u64))> {
        let home = RT_EXE.strip_suffix("\\bin\\Arctic Client.exe").unwrap();
        [
            "bin\\Arctic Client.exe",
            "bin\\server\\jvm.dll",
            "bin\\jimage.dll",
            "lib\\modules",
            "lib\\security\\cacerts",
            "conf\\security\\java.security",
            "release",
            "legal\\java.base\\LICENSE",
        ]
        .iter()
        .enumerate()
        .map(|(i, f)| (format!("{home}\\{f}"), (i as u64 + 1, 7)))
        .collect()
    }

    fn runtime_disk() -> Filing {
        let files = runtime_files();
        let files: Vec<(&str, (u64, u64))> = files.iter().map(|(p, s)| (p.as_str(), *s)).collect();
        Filing::new(&files)
    }

    #[test]
    fn the_runtime_is_mirrored_in_a_real_folder_without_any_junction() {
        let env = runtime_disk();
        let (run, rewrites) = rewrite_exe(RT_EXE, &env).unwrap();
        assert!(
            run.starts_with("C:\\Users\\Public\\ArcticLauncher\\files-") && run.is_ascii(),
            "{run}"
        );
        assert!(
            run.ends_with("\\.named\\java-runtime-epsilon\\Arctic Client\\bin\\Arctic Client.exe")
        );
        // Everything Java loads lies next to it; what it does not need is left out.
        let home = run.strip_suffix("\\bin\\Arctic Client.exe").unwrap();
        for (file, there) in [
            ("bin\\server\\jvm.dll", true),
            ("bin\\jimage.dll", true),
            ("lib\\modules", true),
            ("lib\\security\\cacerts", true),
            ("release", true),
            ("legal\\java.base\\LICENSE", false),
        ] {
            assert_eq!(
                env.files.borrow().contains_key(&format!("{home}\\{file}")),
                there,
                "{file}"
            );
        }
        assert!(env.base.made.borrow().is_empty());
        assert_eq!((rewrites.linked, rewrites.junctioned), (1, 0));
        let line = rewrites.log_line();
        assert!(
            line.contains("; exe rewritten=hard-linked runtime;"),
            "{line}"
        );
        assert!(!line.contains("TestUser") && !line.contains("no junction"));
        // Again: nothing is made. An updated runtime: its file follows, a file it dropped goes.
        let made = env.hard_made.borrow().len();
        assert_eq!(rewrite_exe(RT_EXE, &env).unwrap().0, run);
        assert_eq!(env.hard_made.borrow().len(), made);
        let source = RT_EXE.replace("bin\\Arctic Client.exe", "lib\\modules");
        env.files.borrow_mut().insert(source, (99, 9));
        let gone = RT_EXE.replace("Arctic Client.exe", "jimage.dll");
        env.files.borrow_mut().remove(&gone);
        rewrite_exe(RT_EXE, &env).unwrap();
        let files = env.files.borrow();
        assert_eq!(files.get(&format!("{home}\\lib\\modules")), Some(&(99, 9)));
        assert!(!files.contains_key(&format!("{home}\\bin\\jimage.dll")));
    }

    #[test]
    fn a_runtime_that_cannot_be_mirrored_is_refused_never_started_by_a_junction_or_short_name() {
        let mut locked = runtime_disk();
        locked.base.locked = vec![PUBLIC];
        let mut no_place = runtime_disk();
        no_place.base.roots = Vec::new();
        let mut lost_place = runtime_disk();
        lost_place.base.roots = vec!["C:\\Users\\TestUser🌹\\Public"];
        let mut no_links = runtime_disk();
        no_links.hard = false;
        no_links.copy = false;
        for mut env in [locked, no_place, lost_place, no_links] {
            env.base.base = Fake::latin(&[(RT_EXE, "C:\\Users\\TESTUS~1\\x\\ARCTIC~1.EXE")]);
            let err = rewrite_exe(RT_EXE, &env).unwrap_err().to_string();
            assert!(
                err.contains("C:\\ArcticData") && err.contains("1252"),
                "{err}"
            );
            assert!(
                !err.contains("TestUser") && !err.contains('\u{2014}'),
                "{err}"
            );
            assert!(env.base.made.borrow().is_empty());
        }
        // A copy does where a hard link can't be made.
        let mut copied = runtime_disk();
        copied.hard = false;
        assert!(rewrite_exe(RT_EXE, &copied).is_ok());
        // Not a runtime's bin folder: its surroundings are not mirrored.
        let odd = "C:\\Users\\TestUser🌹\\java.exe";
        assert!(rewrite_exe(odd, &Filing::new(&[(odd, (1, 1))])).is_err());
    }

    #[test]
    fn an_emoji_path_is_rewritten_on_a_utf8_code_page_too() {
        // ARC-QC9ZED: the code page holds an emoji, Java's class path URLs do not.
        let mut env = runtime_disk();
        env.base.base.unicode = true;
        env.files.borrow_mut().insert(LIB.to_owned(), (3, 3));
        let (run, _) = rewrite_exe(RT_EXE, &env).unwrap();
        assert!(run.is_ascii());
        let args = strings(&["-cp", LIB, "--gameDir", BASE]);
        for in_file in [false, true] {
            let (out, rewrites) = rewrite_args(&args, BASE, &env, in_file).unwrap();
            assert!(out.iter().all(|a| a.is_ascii()), "{out:?}");
            assert_eq!((rewrites.linked, rewrites.junctioned), (1, 1));
            assert!(rewrites.log_line().contains("ANSI code page 65001;"));
        }
        assert!(rewrite_dir(BASE, &env).0.is_ascii());
        // Other letters are fine there, in an argfile as well.
        let args = strings(&["-cp", "C:\\Users\\Жора\\a.jar"]);
        for in_file in [false, true] {
            assert_eq!(rewrite_args(&args, BASE, &env, in_file).unwrap().0, args);
        }
        let err = refusal(65001, "test").to_string();
        assert!(err.contains("emoji") && !err.contains("65001"), "{err}");
    }

    #[test]
    fn without_an_ansi_code_page_nothing_is_ever_rewritten() {
        struct Unix;
        impl AnsiPaths for Unix {
            fn code_page(&self) -> u32 {
                0
            }
            fn representable(&self, _: &str) -> bool {
                true
            }
            fn short_path(&self, _: &str) -> Option<String> {
                None
            }
        }
        let args = strings(&["-cp", LIB]);
        assert_eq!(rewrite_args(&args, BASE, &Unix, false).unwrap().0, args);
        assert_eq!(rewrite_exe(RT_EXE, &Unix).unwrap().0, RT_EXE);
        assert_eq!(rewrite_dir(BASE, &Unix).0, BASE);
    }

    #[test]
    fn a_jar_that_cannot_be_staged_is_refused_when_java_could_not_use_its_real_path() {
        let mut env = Filing::new(&[(LIB, (10, 1))]);
        (env.hard, env.copy) = (false, false);
        env.base.base = Fake::latin(&[(HOME, HOME_SHORT)]);
        assert!(rewrite_args(&strings(&["-cp", LIB]), BASE, &env, false).is_err());
        // Letters the code page lacks are no problem in a URL: another name for the same file does.
        let jar = "C:\\Users\\Жора\\lib\\a.jar";
        env.files.borrow_mut().insert(jar.to_owned(), (1, 1));
        let (out, rewrites) = rewrite_args(&strings(&["-cp", jar]), BASE, &env, false).unwrap();
        assert!(out[1].contains("\\dir-"), "{out:?}");
        assert_eq!(rewrites.junctioned, 1);
        // Not for a library: Java loads it by its canonical path, in the code page.
        let dll = jar.replace(".jar", ".dll");
        env.files.borrow_mut().insert(dll.clone(), (1, 1));
        assert!(rewrite_args(&strings(&[&format!("-Dx={dll}")]), BASE, &env, false).is_err());
    }

    #[test]
    fn a_launch_without_any_junction_keeps_java_files_real_and_game_folders_in_place() {
        // ARC-VG74BS: no junction can be made or reused.
        let mut env = runtime_disk();
        env.files.borrow_mut().insert(LIB.to_owned(), (3, 3));
        env.junctions = false;
        let (run, mut all) = rewrite_exe(RT_EXE, &env).unwrap();
        assert!(run.is_ascii());
        let (cwd, kept) = rewrite_dir(BASE, &env);
        assert_eq!((cwd.as_str(), kept.kept), (BASE, 1));
        assert!(!kept.is_empty());
        let assets = "C:\\Users\\TestUser🌹\\AppData\\Roaming\\Arctic\\assets";
        let args = strings(&["-cp", LIB, "--gameDir", BASE, "--assetsDir", assets]);
        let (out, rewrites) = rewrite_args(&args, &cwd, &env, false).unwrap();
        assert!(out[1].starts_with("C:\\Users\\Public\\ArcticLauncher\\files-"));
        assert_eq!(out[3], ".");
        assert_eq!(out[5], "..\\..\\assets");
        all.merge(&kept);
        all.merge(&rewrites);
        let line = all.log_line();
        assert!(
            line.contains("cwd rewritten=no (kept")
                && line.ends_with("; no junction could be made for 3 path(s)"),
            "{line}"
        );
        // With 8.3 names, those: writes land in the real folder just the same.
        env.base.base = Fake::latin(&[(HOME, HOME_SHORT), (BASE, "C:\\Users\\TESTUS~1\\one")]);
        let (cwd, rewrites) = rewrite_dir(BASE, &env);
        assert_eq!(cwd, "C:\\Users\\TESTUS~1\\one");
        assert_eq!(rewrites.cwd, Some("8.3 short name"));
        let (out, _) = rewrite_args(&args, &cwd, &env, false).unwrap();
        assert_eq!(
            out[5],
            "C:\\Users\\TESTUS~1\\AppData\\Roaming\\Arctic\\assets"
        );
    }

    #[test]
    fn a_tools_own_jars_are_not_replaced_by_links() {
        let env = Filing::new(&[(LIB, (10, 1))]);
        let args = strings(&["--output", LIB]);
        let (out, rewrites) = super::rewrite_args(&args, BASE, &env, Use::Tool).unwrap();
        assert!(out[1].contains("\\dir-"), "{out:?}");
        assert_eq!((rewrites.linked, rewrites.junctioned), (0, 1));
    }

    #[test]
    fn a_temp_folder_is_only_replaced_when_java_cannot_use_it() {
        let env = Filing::new(&[]);
        let plain = "C:\\Users\\José\\Temp";
        assert_eq!(temp_folder(plain, plain, &env), None);
        // `%TEMP%` as an 8.3 name of the emoji folder.
        let dir = temp_folder(
            "C:\\Users\\TESTUS~1\\Temp",
            "\\\\?\\C:\\Users\\TestUser🌹\\Temp",
            &env,
        )
        .unwrap();
        assert!(
            dir.starts_with("C:\\Users\\Public\\ArcticLauncher\\files-") && dir.ends_with("\\tmp")
        );
    }

    const HOME: &str = "C:\\Users\\TestUser🌹";
    const HOME_SHORT: &str = "C:\\Users\\TESTUS~1";
    const BASE: &str = "C:\\Users\\TestUser🌹\\AppData\\Roaming\\Arctic\\instances\\one";

    fn strings(items: &[&str]) -> Vec<String> {
        items.iter().map(|s| (*s).to_owned()).collect()
    }

    #[test]
    fn the_representable_check_tells_ascii_accents_and_emoji_apart() {
        let env = Fake::latin(&[]);
        assert!(env.representable("C:\\Users\\Jane"));
        assert!(env.representable("C:\\Users\\José"));
        assert!(!env.representable("C:\\Users\\Jane Doe🌹"));
    }

    #[test]
    fn representable_paths_are_left_as_they_are() {
        let env = Fake::latin(&[]);
        let args = strings(&[
            "-cp",
            "C:\\Users\\José\\lib\\a.jar;C:\\Users\\José\\lib\\b.jar",
            "-Dfoo=C:\\Users\\José\\x",
        ]);
        let (out, rewrites) = rewrite_args(&args, BASE, &env, false).unwrap();
        assert_eq!(out, args);
        assert!(rewrites.is_empty());
    }

    #[test]
    fn an_unrepresentable_user_folder_goes_through_its_short_name() {
        let env = Fake::latin(&[(HOME, HOME_SHORT)]);
        let args = strings(&[
            "-javaagent:C:\\Users\\TestUser🌹\\a\\arctic.jar=port=1",
            "-Dsome.folder=C:\\Users\\TestUser🌹\\natives",
            "-cp",
            "C:\\Users\\TestUser🌹\\lib\\a.jar;D:\\plain\\b.jar",
            "--gameDir",
            "C:/Users/TestUser🌹/game",
        ]);
        // Nothing but the home folder has a short name: the parts below it are found by walking up.
        let (out, rewrites) = rewrite_args(&args, BASE, &env, false).unwrap();
        assert_eq!(
            out,
            strings(&[
                "-javaagent:C:\\Users\\TESTUS~1\\a\\arctic.jar=port=1",
                "-Dsome.folder=C:\\Users\\TESTUS~1\\natives",
                "-cp",
                "C:\\Users\\TESTUS~1\\lib\\a.jar;D:\\plain\\b.jar",
                "--gameDir",
                "C:\\Users\\TESTUS~1\\game",
            ])
        );
        assert_eq!((rewrites.shortened, rewrites.relative), (4, 0));
        assert_eq!(rewrites.code_page, 1252);
        assert!(!rewrites.log_line().contains("TestUser"));
        assert!(rewrites.log_line().starts_with(LOG_PREFIX));
    }

    #[test]
    fn a_short_name_that_is_itself_unrepresentable_is_not_used() {
        let env = Fake::latin(&[(HOME, "C:\\Users\\TESTUS~1🌹")]);
        let args = strings(&[
            "--gameDir",
            "C:\\Users\\TestUser🌹\\AppData\\Roaming\\Arctic\\instances\\one\\game",
        ]);
        // Falls back to the path relative to the game folder (the game folder's own parent chain).
        let (out, rewrites) = rewrite_args(&args, BASE, &env, false).unwrap();
        assert_eq!(out, strings(&["--gameDir", "game"]));
        assert_eq!((rewrites.shortened, rewrites.relative), (0, 1));
    }

    #[test]
    fn without_short_names_paths_become_relative_to_the_game_folder() {
        let env = Fake::latin(&[]);
        let args = strings(&[
            "-cp",
            "C:\\Users\\TestUser🌹\\AppData\\Roaming\\Arctic\\libraries\\a.jar;C:\\Users\\TestUser🌹\\AppData\\Roaming\\Arctic\\instances\\one\\mods\\m.jar",
        ]);
        let (out, rewrites) = rewrite_args(&args, BASE, &env, false).unwrap();
        assert_eq!(out[1], "..\\..\\libraries\\a.jar;mods\\m.jar");
        assert_eq!((rewrites.shortened, rewrites.relative), (0, 2));
    }

    #[test]
    fn a_path_on_another_drive_with_no_short_name_is_refused() {
        let env = Fake::latin(&[]);
        let args = strings(&["-cp", "D:\\Spiele🌹\\lib\\a.jar"]);
        let err = rewrite_args(&args, BASE, &env, false)
            .unwrap_err()
            .to_string();
        assert!(err.contains("C:\\ArcticData"), "{err}");
        assert!(err.contains("Settings > Storage"), "{err}");
        assert!(err.contains("1252"), "{err}");
        assert!(!err.contains("Spiele") && !err.contains("🌹"), "{err}");
    }

    #[test]
    fn a_new_file_is_shortened_through_its_folder() {
        let env = Fake::latin(&[(HOME, HOME_SHORT)]);
        let args = strings(&["-XX:ErrorFile=C:\\Users\\TestUser🌹\\g\\hs_err_pid%p.log"]);
        let (out, _) = rewrite_args(&args, BASE, &env, false).unwrap();
        assert_eq!(
            out[0],
            "-XX:ErrorFile=C:\\Users\\TESTUS~1\\g\\hs_err_pid%p.log"
        );
    }

    #[test]
    fn an_argfile_needs_ascii_even_where_the_code_page_has_the_accent() {
        let env = Fake::latin(&[("C:\\Users\\José", "C:\\Users\\JOS~1")]);
        let args = strings(&["-cp", "C:\\Users\\José\\lib\\a.jar"]);
        let (direct, _) = rewrite_args(&args, BASE, &env, false).unwrap();
        assert_eq!(direct, args);
        let (in_file, rewrites) = rewrite_args(&args, BASE, &env, true).unwrap();
        assert_eq!(in_file[1], "C:\\Users\\JOS~1\\lib\\a.jar");
        assert_eq!(rewrites.shortened, 1);
    }

    #[test]
    fn non_path_arguments_are_not_mistaken_for_paths() {
        let env = Fake::latin(&[]);
        let args = strings(&["--version", "1.21", "--title", "Wörld🌹 C:", "--x=a:b🌹"]);
        let (out, rewrites) = rewrite_args(&args, BASE, &env, false).unwrap();
        assert_eq!(out, args);
        assert!(rewrites.is_empty());
    }

    #[test]
    fn a_path_the_scan_missed_is_refused_but_a_plain_name_is_not() {
        let env = Fake::latin(&[]);
        let missed = strings(&["-Dx=mods\\Wörld🌹\\a.jar"]);
        assert!(rewrite_args(&missed, BASE, &env, false).is_err());
        let name = strings(&["--username", "Wörld🌹"]);
        assert_eq!(rewrite_args(&name, BASE, &env, false).unwrap().0, name);
    }

    #[test]
    fn a_non_path_with_a_slash_and_an_accent_is_not_refused_in_an_argfile() {
        let env = Fake::latin(&[]);
        let args = strings(&[
            "-Dsome.value=Wörld/Städte",
            "{\"name\":\"Zoë\",\"url\":\"a/b\"}",
        ]);
        for in_file in [false, true] {
            let (out, rewrites) = rewrite_args(&args, BASE, &env, in_file).unwrap();
            assert_eq!(out, args);
            assert!(rewrites.is_empty());
        }
        // Still refused: a drive path, a UNC path and a jar the scan did not find at a boundary.
        for bad in ["x C:\\Wörld🌹\\a", "x \\\\srv🌹\\a", "-Dx=Wörld🌹/a.jar"] {
            assert!(
                rewrite_args(&strings(&[bad]), BASE, &env, true).is_err(),
                "{bad}"
            );
        }
    }

    #[test]
    fn a_comma_list_and_a_file_uri_are_handled_per_path() {
        let env = Fake::latin(&[(HOME, HOME_SHORT)]);
        let list = "-Dx=C:\\Users\\TestUser🌹\\a,C:\\Users\\TestUser🌹\\b";
        let spans = path_spans(list);
        assert_eq!(spans.len(), 2, "{spans:?}");
        let (out, rewrites) = rewrite_args(&strings(&[list]), BASE, &env, false).unwrap();
        assert_eq!(out[0], "-Dx=C:\\Users\\TESTUS~1\\a,C:\\Users\\TESTUS~1\\b");
        assert_eq!(rewrites.shortened, 2);
        let uri = "-Dlog4j.configurationFile=file:///C:/Users/TestUser🌹/log.xml";
        let (out, _) = rewrite_args(&strings(&[uri]), BASE, &env, false).unwrap();
        assert_eq!(
            out[0],
            "-Dlog4j.configurationFile=file:///C:\\Users\\TESTUS~1\\log.xml"
        );
        // No short name: a URI is never made relative, the launch is refused.
        let bare = Fake::latin(&[]);
        assert!(rewrite_args(&strings(&[uri]), BASE, &bare, false).is_err());
    }

    #[test]
    fn the_launchers_own_path_arguments_are_rewritten() {
        let env = Fake::latin(&[(HOME, HOME_SHORT)]);
        let h = "C:\\Users\\TestUser🌹\\AppData\\Roaming\\Arctic";
        let args = strings(&[
            &format!("-Dlog4j.configurationFile={h}\\log4j2.xml"),
            "-DFabricMcEmu= net.minecraft.client.main.Main "
                .to_owned()
                .as_str(),
            &format!("-Dfabric.gameJarPath={h}\\versions\\1.21\\1.21.jar"),
            &format!("-Dsome.folder={h}\\natives"),
            &format!("-Darctic.diagnostics.hangFile={h}\\instances\\one\\arctic-hang.txt"),
        ]);
        let (out, _) = rewrite_args(&args, BASE, &env, true).unwrap();
        assert!(out.iter().all(|a| a.is_ascii()), "{out:?}");
    }

    #[test]
    fn lost_paths_go_through_one_junction_to_the_lost_folder() {
        let env = Linking::new(&[PUBLIC]);
        let h = "C:\\Users\\TestUser🌹\\AppData\\Roaming\\Arctic";
        let args = strings(&[
            &format!("-javaagent:{h}\\a\\arctic.jar=port=1,x=C:\\plain"),
            &format!("-Dsome.folder={h}\\natives\\"),
            "-cp",
            &format!("{h}\\libraries\\a.jar;D:\\plain\\b.jar;{h}\\libraries\\b.jar"),
            "--gameDir",
            "C:/Users/TestUser🌹/game",
            &format!("-Dx={h}\\a,{h}\\b"),
            "-Dlog4j.configurationFile=file:///C:/Users/TestUser🌹/log.xml",
            "--assetsDir",
            "\\\\?\\C:\\Users\\TestUser🌹\\assets",
        ]);
        let (out, rewrites) = rewrite_args(&args, BASE, &env, false).unwrap();
        // One folder, one junction.
        assert_eq!(env.made.borrow().len(), 1);
        let link = env.made.borrow()[0].clone();
        assert!(
            link.starts_with("C:\\Users\\Public\\ArcticLauncher\\dir-"),
            "{link}"
        );
        assert_eq!(env.link_state(&link), LinkState::Junction(HOME.to_owned()));
        let want = strings(&[
            &format!(
                "-javaagent:{link}\\AppData\\Roaming\\Arctic\\a\\arctic.jar=port=1,x=C:\\plain"
            ),
            &format!("-Dsome.folder={link}\\AppData\\Roaming\\Arctic\\natives\\"),
            "-cp",
            &format!(
                "{link}\\AppData\\Roaming\\Arctic\\libraries\\a.jar;D:\\plain\\b.jar;{link}\\AppData\\Roaming\\Arctic\\libraries\\b.jar"
            ),
            "--gameDir",
            &format!("{link}\\game"),
            &format!("-Dx={link}\\AppData\\Roaming\\Arctic\\a,{link}\\AppData\\Roaming\\Arctic\\b"),
            &format!("-Dlog4j.configurationFile=file:///{link}\\log.xml"),
            "--assetsDir",
            &format!("{link}\\assets"),
        ]);
        assert_eq!(out, want);
        assert!(out.iter().all(|a| env.representable(a)));
        assert_eq!(
            (rewrites.junctioned, rewrites.shortened, rewrites.relative),
            (9, 0, 0)
        );
        let line = rewrites.log_line();
        assert!(line.starts_with(LOG_PREFIX) && line.contains("ANSI code page 1252;"));
        assert!(
            line.contains("9 path(s) rewritten (9 through a directory junction, 0 to 8.3"),
            "{line}"
        );
        assert!(!line.contains("TestUser"));
    }

    #[test]
    fn an_argfile_junction_path_is_ascii_and_a_lost_folder_below_the_user_folder_is_linked_itself()
    {
        let env = Linking::new(&[PUBLIC]);
        // "é" is fine on the command line but not in an argfile: the deepest lost folder is linked.
        let args = strings(&["-cp", "C:\\Users\\José\\x\\Spiele🌹\\lib\\a.jar"]);
        let (out, _) = rewrite_args(&args, BASE, &env, false).unwrap();
        assert!(out[1].starts_with("C:\\Users\\Public\\") && out[1].ends_with("\\lib\\a.jar"));
        assert_eq!(
            env.link_state(&env.made.borrow()[0]),
            LinkState::Junction("C:\\Users\\José\\x\\Spiele🌹".to_owned())
        );
        let env = Linking::new(&[PUBLIC]);
        let args = strings(&["-cp", "C:\\Users\\José\\lib\\a.jar"]);
        let (out, _) = rewrite_args(&args, BASE, &env, true).unwrap();
        assert!(
            out[1].is_ascii() && out[1].starts_with("C:\\Users\\Public\\"),
            "{out:?}"
        );
        assert_eq!(
            env.link_state(&env.made.borrow()[0]),
            LinkState::Junction("C:\\Users\\José".to_owned())
        );
    }

    #[test]
    fn without_a_junction_paths_fall_back_to_short_names_then_relative_then_refusal() {
        let args = strings(&["-cp", "C:\\Users\\TestUser🌹\\lib\\a.jar"]);
        // Junction impossible (locked), short name there.
        let mut env = Linking {
            locked: vec![PUBLIC],
            ..Linking::new(&[PUBLIC])
        };
        env.base = Fake::latin(&[(HOME, HOME_SHORT)]);
        let (out, rewrites) = rewrite_args(&args, BASE, &env, false).unwrap();
        assert_eq!(out[1], "C:\\Users\\TESTUS~1\\lib\\a.jar");
        assert_eq!((rewrites.junctioned, rewrites.shortened), (0, 1));
        // The target is not a folder: no junction either.
        struct NotAFolder(Linking);
        impl AnsiPaths for NotAFolder {
            fn code_page(&self) -> u32 {
                1252
            }
            fn representable(&self, t: &str) -> bool {
                self.0.representable(t)
            }
            fn short_path(&self, _: &str) -> Option<String> {
                None
            }
            fn link_roots(&self) -> Vec<String> {
                self.0.link_roots()
            }
            fn ensure_folder(&self, p: &str) -> bool {
                self.0.ensure_folder(p)
            }
            fn link_state(&self, p: &str) -> LinkState {
                self.0.link_state(p)
            }
            fn create_junction(&self, l: &str, t: &str) -> bool {
                self.0.create_junction(l, t)
            }
            fn is_dir(&self, _: &str) -> bool {
                false
            }
        }
        let env = NotAFolder(Linking::new(&[PUBLIC]));
        let under = strings(&["--assetsDir", &format!("{BASE}\\assets")]);
        let (out, rewrites) = rewrite_args(&under, BASE, &env, false).unwrap();
        assert_eq!(out[1], "assets");
        assert_eq!((rewrites.junctioned, rewrites.relative), (0, 1));
        assert!(env.0.made.borrow().is_empty());
        // Nothing at all: refused, with the advice and no path.
        let bare = Linking::new(&[]);
        let err = rewrite_args(
            &strings(&["-cp", "D:\\Spiele🌹\\a.jar"]),
            BASE,
            &bare,
            false,
        )
        .unwrap_err()
        .to_string();
        assert!(
            err.contains("C:\\ArcticData") && !err.contains("Spiele"),
            "{err}"
        );
    }

    #[test]
    fn unc_and_device_paths_are_not_linked_and_representable_paths_are_untouched() {
        let env = Linking::new(&[PUBLIC]);
        let unc = strings(&["-cp", "\\\\srv🌹\\share\\a.jar"]);
        assert!(rewrite_args(&unc, BASE, &env, false).is_err());
        assert!(env.made.borrow().is_empty());
        let fine = strings(&[
            "-cp",
            "C:\\José\\a.jar;\\\\srv\\share\\b.jar",
            "--gameDir",
            "D:\\g/",
        ]);
        let (out, rewrites) = rewrite_args(&fine, BASE, &env, false).unwrap();
        assert_eq!(out, fine);
        assert!(rewrites.is_empty() && env.made.borrow().is_empty());
    }

    #[test]
    fn the_working_directory_goes_through_the_junction_and_keeps_relative_paths_readable() {
        let env = Linking::new(&[PUBLIC]);
        let (cwd, rewrites) = rewrite_dir(BASE, &env);
        assert!(
            cwd.starts_with("C:\\Users\\Public\\ArcticLauncher\\dir-"),
            "{cwd}"
        );
        assert!(
            cwd.ends_with("\\AppData\\Roaming\\Arctic\\instances\\one"),
            "{cwd}"
        );
        assert_eq!(rewrites.junctioned, 1);
        // A game path below it is made through the same junction (one link in all), so a path relative to the
        // junction working directory would be ANSI-safe too.
        let args = strings(&["--gameDir", &format!("{BASE}\\game")]);
        let (out, _) = rewrite_args(&args, &cwd, &env, false).unwrap();
        assert_eq!(env.made.borrow().len(), 1);
        assert_eq!(out[1], format!("{cwd}\\game"));
        // Unchanged: a readable folder, no place for a junction (the real folder is kept), the folder itself lost.
        let (same, rewrites) = rewrite_dir("C:\\g", &env);
        assert_eq!((same.as_str(), rewrites.is_empty()), ("C:\\g", true));
        let (same, rewrites) = rewrite_dir(BASE, &Linking::new(&[]));
        assert_eq!((same.as_str(), rewrites.kept), (BASE, 1));
        let (whole, _) = rewrite_dir(HOME, &env);
        assert!(whole.starts_with("C:\\Users\\Public\\") && !whole.contains("TestUser"));
    }

    #[test]
    fn path_spans_find_classpath_entries_and_agent_options() {
        let arg = "C:\\a b\\x.jar;\\\\srv\\share\\y.jar;rel\\z.jar";
        let spans = path_spans(arg);
        let found: Vec<&str> = spans.iter().map(|&(s, e)| &arg[s..e]).collect();
        assert_eq!(found, ["C:\\a b\\x.jar", "\\\\srv\\share\\y.jar"]);
        let agent = "-javaagent:C:\\a\\arctic.JAR=a=C:\\b";
        let spans = path_spans(agent);
        assert_eq!(&agent[spans[0].0..spans[0].1], "C:\\a\\arctic.JAR");
    }

    /// [`Linking`] plus a file system with files (size, time), folders and a choice of what can be linked.
    struct Filing {
        base: Linking,
        files: RefCell<HashMap<String, (u64, u64)>>,
        folders: RefCell<Vec<String>>,
        hard: bool,
        copy: bool,
        hard_made: RefCell<Vec<String>>,
        copied: RefCell<Vec<String>>,
        removed_files: RefCell<Vec<String>>,
        junctions: bool,
    }

    impl Filing {
        fn new(sources: &[(&str, (u64, u64))]) -> Self {
            Self {
                base: Linking::new(&[PUBLIC]),
                files: RefCell::new(sources.iter().map(|(p, s)| ((*p).to_owned(), *s)).collect()),
                folders: RefCell::new(Vec::new()),
                hard: true,
                copy: true,
                hard_made: RefCell::new(Vec::new()),
                copied: RefCell::new(Vec::new()),
                removed_files: RefCell::new(Vec::new()),
                junctions: true,
            }
        }
    }

    impl AnsiPaths for Filing {
        fn code_page(&self) -> u32 {
            self.base.code_page()
        }
        fn representable(&self, t: &str) -> bool {
            self.base.representable(t)
        }
        fn short_path(&self, p: &str) -> Option<String> {
            self.base.short_path(p)
        }
        fn link_roots(&self) -> Vec<String> {
            self.base.link_roots()
        }
        fn ensure_folder(&self, p: &str) -> bool {
            self.folders.borrow_mut().push(p.to_owned());
            self.base.ensure_folder(p)
        }
        fn link_state(&self, p: &str) -> LinkState {
            self.base.link_state(p)
        }
        fn create_junction(&self, l: &str, t: &str) -> bool {
            self.junctions && self.base.create_junction(l, t)
        }
        fn is_file(&self, p: &str) -> bool {
            self.files.borrow().contains_key(p)
        }
        fn is_dir(&self, p: &str) -> bool {
            !self.is_file(p)
        }
        fn file_stamp(&self, p: &str) -> Option<(u64, u64)> {
            self.files.borrow().get(p).copied()
        }
        fn hard_link(&self, link: &str, source: &str) -> bool {
            let stamp = self.files.borrow().get(source).copied();
            if let (true, Some(stamp)) = (self.hard, stamp) {
                self.files.borrow_mut().insert(link.to_owned(), stamp);
                self.hard_made.borrow_mut().push(link.to_owned());
                return true;
            }
            false
        }
        fn copy_file(&self, link: &str, source: &str) -> bool {
            let stamp = self.files.borrow().get(source).copied();
            if let (true, Some(stamp)) = (self.copy, stamp) {
                self.files.borrow_mut().insert(link.to_owned(), stamp);
                self.copied.borrow_mut().push(link.to_owned());
                return true;
            }
            false
        }
        fn remove_file(&self, link: &str) -> bool {
            self.removed_files.borrow_mut().push(link.to_owned());
            self.files.borrow_mut().remove(link).is_some()
        }
        fn list_dir(&self, p: &str) -> Vec<(String, bool)> {
            let files = self.files.borrow();
            let below = files
                .keys()
                .filter_map(|f| f.strip_prefix(p)?.strip_prefix('\\'));
            let found: std::collections::BTreeSet<(String, bool)> = below
                .map(|rest| match rest.split_once('\\') {
                    Some((folder, _)) => (folder.to_owned(), true),
                    None => (rest.to_owned(), false),
                })
                .collect();
            found.into_iter().collect()
        }
    }

    const LIB: &str = "C:\\Users\\TestUser🌹\\AppData\\Roaming\\Arctic\\libraries\\a\\a.jar";
    const CLIENT: &str =
        "C:\\Users\\TestUser🌹\\AppData\\Roaming\\Arctic\\versions\\1.21\\1.21.jar";

    fn cp_args() -> Vec<String> {
        strings(&["-cp", &format!("{LIB};D:\\plain\\b.jar;{CLIENT}")])
    }

    #[test]
    fn class_path_jars_are_hard_links_in_a_real_ascii_folder_not_junctions() {
        let env = Filing::new(&[(LIB, (10, 1)), (CLIENT, (20, 2))]);
        let (out, rewrites) = rewrite_args(&cp_args(), BASE, &env, false).unwrap();
        let entries: Vec<&str> = out[1].split(';').collect();
        let root = "C:\\Users\\Public\\ArcticLauncher\\files-";
        assert!(entries[0].starts_with(root), "{entries:?}");
        assert!(entries[0].ends_with("\\AppData\\Roaming\\Arctic\\libraries\\a\\a.jar"));
        assert_eq!(entries[1], "D:\\plain\\b.jar");
        assert!(entries[2].ends_with("\\versions\\1.21\\1.21.jar"));
        // Both come from one lost folder, so they share one mirror tree (relative layout kept).
        let tree = |e: &str| e.split("\\AppData").next().unwrap().to_owned();
        assert_eq!(tree(entries[0]), tree(entries[2]));
        assert!(out[1].is_ascii());
        // Hard links, never a junction.
        assert!(env.base.made.borrow().is_empty());
        assert_eq!(env.hard_made.borrow().len(), 2);
        assert!(env.copied.borrow().is_empty());
        assert_eq!((rewrites.linked, rewrites.junctioned), (2, 0));
        assert!(rewrites.log_line().contains("2 hard-linked or copied"));
        // The mirror folders were made one level at a time (real folders).
        let folders = env.folders.borrow();
        assert!(
            folders
                .iter()
                .any(|f| f.ends_with("\\AppData\\Roaming\\Arctic\\libraries\\a"))
        );
        // The original is never touched.
        assert_eq!(env.files.borrow().get(LIB), Some(&(10, 1)));
        assert!(env.removed_files.borrow().is_empty());
    }

    #[test]
    fn a_current_link_is_kept_and_a_stale_one_is_made_again() {
        let env = Filing::new(&[(LIB, (10, 1)), (CLIENT, (20, 2))]);
        let (first, _) = rewrite_args(&cp_args(), BASE, &env, false).unwrap();
        let made = env.hard_made.borrow().len();
        // Same launch again: nothing is linked or removed.
        let (second, _) = rewrite_args(&cp_args(), BASE, &env, false).unwrap();
        assert_eq!(first, second);
        assert_eq!(env.hard_made.borrow().len(), made);
        assert!(env.removed_files.borrow().is_empty());
        // The jar was replaced by an update: the link at the same ASCII name follows the new file.
        env.files.borrow_mut().insert(LIB.to_owned(), (11, 5));
        let (third, _) = rewrite_args(&cp_args(), BASE, &env, false).unwrap();
        assert_eq!(first, third);
        let link = first[1].split(';').next().unwrap().to_owned();
        assert_eq!(*env.removed_files.borrow(), std::slice::from_ref(&link));
        assert_eq!(env.hard_made.borrow().len(), made + 1);
        assert_eq!(env.files.borrow().get(&link), Some(&(11, 5)));
        assert_eq!(env.files.borrow().get(LIB), Some(&(11, 5)));
    }

    #[test]
    fn a_copy_replaces_the_hard_link_when_linking_fails_and_is_refreshed() {
        let mut env = Filing::new(&[(LIB, (10, 1))]);
        env.hard = false;
        let args = strings(&["-cp", LIB]);
        let (out, rewrites) = rewrite_args(&args, BASE, &env, false).unwrap();
        assert!(out[1].starts_with("C:\\Users\\Public\\ArcticLauncher\\files-"));
        assert_eq!(env.copied.borrow().len(), 1);
        assert_eq!((rewrites.linked, rewrites.junctioned), (1, 0));
        // Unchanged source: no second copy.
        rewrite_args(&args, BASE, &env, false).unwrap();
        assert_eq!(env.copied.borrow().len(), 1);
        // Changed source: copied again.
        env.files.borrow_mut().insert(LIB.to_owned(), (12, 9));
        rewrite_args(&args, BASE, &env, false).unwrap();
        assert_eq!(env.copied.borrow().len(), 2);
    }

    #[test]
    fn a_class_path_entry_that_does_not_exist_yet_goes_through_a_junction() {
        let missing = Filing::new(&[]);
        let (out, rewrites) = rewrite_args(&strings(&["-cp", LIB]), BASE, &missing, false).unwrap();
        assert!(out[1].contains("\\dir-"));
        assert_eq!(rewrites.linked, 0);
    }

    #[test]
    fn agent_jars_keep_their_options_and_representable_jars_are_untouched() {
        let agent = "C:\\Users\\TestUser🌹\\AppData\\Roaming\\Arctic\\a\\arctic.jar";
        let env = Filing::new(&[(agent, (5, 5)), ("D:\\plain\\b.jar", (1, 1))]);
        let args = strings(&[
            &format!("-javaagent:{agent}=port=1"),
            "-cp",
            "D:\\plain\\b.jar",
        ]);
        let (out, rewrites) = rewrite_args(&args, BASE, &env, true).unwrap();
        assert!(out[0].starts_with("-javaagent:C:\\Users\\Public\\ArcticLauncher\\files-"));
        assert!(out[0].ends_with("\\a\\arctic.jar=port=1"), "{}", out[0]);
        assert!(out[0].is_ascii());
        assert_eq!(out[2], "D:\\plain\\b.jar");
        assert_eq!(rewrites.linked, 1);
        assert_eq!(env.hard_made.borrow().len(), 1);
    }

    #[test]
    fn written_files_and_game_folders_stay_junctions() {
        let hang =
            "C:\\Users\\TestUser🌹\\AppData\\Roaming\\Arctic\\instances\\one\\arctic-hang.txt";
        let env = Filing::new(&[(hang, (1, 1))]);
        let args = strings(&[
            &format!("-Darctic.diagnostics.hangFile={hang}"),
            "--gameDir",
            BASE,
        ]);
        let (out, rewrites) = rewrite_args(&args, BASE, &env, false).unwrap();
        assert!(out[0].contains("\\ArcticLauncher\\dir-") && out[2].contains("\\dir-"));
        assert_eq!((rewrites.linked, rewrites.junctioned), (0, 2));
        assert!(env.hard_made.borrow().is_empty() && env.copied.borrow().is_empty());
    }

    #[test]
    fn the_natives_folder_becomes_a_real_folder_of_links() {
        let natives = "C:\\Users\\TestUser🌹\\AppData\\Roaming\\Arctic\\natives\\1.21";
        let env = Filing::new(&[
            (&format!("{natives}\\lwjgl.dll"), (9, 9)),
            (&format!("{natives}\\sub\\x.dll"), (8, 8)),
        ]);
        let args = strings(&[&format!("-Djava.library.path={natives}")]);
        let (out, rewrites) = rewrite_args(&args, BASE, &env, false).unwrap();
        let dir = out[0].strip_prefix("-Djava.library.path=").unwrap();
        assert!(
            dir.starts_with("C:\\Users\\Public\\ArcticLauncher\\files-"),
            "{dir}"
        );
        assert!(dir.ends_with("\\natives\\1.21"));
        assert_eq!(env.hard_made.borrow().len(), 2);
        let files = env.files.borrow();
        assert!(files.contains_key(&format!("{dir}\\lwjgl.dll")));
        assert!(files.contains_key(&format!("{dir}\\sub\\x.dll")));
        assert_eq!((rewrites.linked, rewrites.junctioned), (1, 0));
        // An empty one, and the folders libraries are unpacked into, are real folders too.
        let empty = Filing::new(&[]);
        for key in NATIVES_KEYS {
            let args = strings(&[&format!("{key}{natives}")]);
            let (out, rewrites) = rewrite_args(&args, BASE, &empty, false).unwrap();
            assert!(out[0].contains("\\files-") && out[0].ends_with("\\natives\\1.21"));
            assert_eq!((rewrites.linked, rewrites.junctioned), (1, 0));
            assert!(empty.folders.borrow().iter().any(|f| out[0].ends_with(f)));
        }
    }

    #[test]
    fn the_log_line_names_how_the_exe_and_the_cwd_were_rewritten() {
        let env = runtime_disk();
        let (_, mut rewrites) = rewrite_exe(RT_EXE, &env).unwrap();
        let (_, cwd) = rewrite_dir(BASE, &env);
        rewrites.merge(&cwd);
        let line = rewrites.log_line();
        assert!(line.starts_with(LOG_PREFIX) && line.contains("ANSI code page 1252;"));
        assert!(
            line.ends_with("; exe rewritten=hard-linked runtime; cwd rewritten=junction"),
            "{line}"
        );
        assert!(
            Rewrites::default()
                .log_line()
                .ends_with("exe rewritten=no; cwd rewritten=no")
        );
    }

    /// Real junctions in a temp folder: no administrator rights, removal leaves the target alone.
    #[cfg(windows)]
    #[test]
    fn a_real_junction_is_created_checked_replaced_and_removed_without_touching_the_target() {
        let env = Native;
        let temp = tempfile::tempdir().unwrap();
        let (a, b) = (temp.path().join("a"), temp.path().join("b"));
        for dir in [&a, &b] {
            std::fs::create_dir_all(dir.join("bin")).unwrap();
            std::fs::write(dir.join("bin").join("java.exe"), b"x").unwrap();
        }
        let link = temp.path().join("link");
        let (link_s, a_s, b_s) = (
            link.to_str().unwrap(),
            a.to_str().unwrap(),
            b.to_str().unwrap(),
        );
        assert_eq!(env.link_state(link_s), LinkState::Missing);
        assert!(env.create_junction(link_s, a_s));
        assert!(matches!(env.link_state(link_s), LinkState::Junction(t) if same_folder(&t, a_s)));
        assert!(link.join("bin").join("java.exe").exists());
        // A stale junction is replaced; a real folder is never a junction and can't be removed by it.
        assert!(env.remove_junction(link_s));
        assert_eq!(env.link_state(link_s), LinkState::Missing);
        assert!(env.create_junction(link_s, b_s));
        assert!(matches!(env.link_state(link_s), LinkState::Junction(t) if same_folder(&t, b_s)));
        assert!(env.remove_junction(link_s));
        assert!(a.join("bin").join("java.exe").exists() && b.join("bin").join("java.exe").exists());
        assert_eq!(env.link_state(a_s), LinkState::Other);
        assert!(!env.remove_junction(a_s));
        assert!(a.join("bin").join("java.exe").exists());
    }

    /// ARC-VG74BS: the second use of a folder has to work like the first.
    #[cfg(windows)]
    #[test]
    fn an_existing_real_folder_is_reused_and_a_junction_in_its_place_is_not() {
        let env = Native;
        let temp = tempfile::tempdir().unwrap();
        let (dir, link) = (temp.path().join("d"), temp.path().join("l"));
        let (dir, link) = (dir.to_str().unwrap(), link.to_str().unwrap());
        assert!(env.ensure_folder(dir) && env.ensure_folder(dir) && env.ensure_folder(dir));
        assert!(env.create_junction(link, dir));
        assert!(!env.ensure_folder(link));
        // A junction that can't be made (its name is taken) leaves what is there.
        std::fs::write(std::path::Path::new(dir).join("f"), b"x").unwrap();
        assert!(!env.create_junction(dir, link));
        assert!(std::path::Path::new(dir).join("f").exists());
        assert!(env.remove_junction(link));
    }

    #[cfg(windows)]
    #[test]
    fn the_real_code_page_check_agrees_with_windows() {
        let env = Native;
        assert!(env.representable("C:\\Users\\Jane"));
        let cp = env.code_page();
        assert!(cp != 0);
        // An emoji is lost in every single-byte and double-byte code page; only UTF-8/GB18030 hold it.
        assert_eq!(env.representable("Jane Doe🌹"), matches!(cp, UTF_8 | 54936));
        assert!(!readable(&env, "Jane Doe🌹"));
        // A folder that exists has a short path (or none when 8.3 names are off); it is never wrong.
        let temp = std::env::temp_dir();
        if let Some(short) = env.short_path(temp.to_str().unwrap()) {
            assert!(std::path::Path::new(&short).exists());
        }
    }
}
