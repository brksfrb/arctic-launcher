//! Windows: paths Java can't read.
//!
//! `java.exe` takes its command line (and the text of an `@argfile`) from Windows as UTF-16 and converts it to
//! `char*` with the active ANSI code page (`WideCharToMultiByte(CP_ACP, ...)` in OpenJDK's `JLI_Launch` /
//! `args.c`). A character the code page lacks (an emoji in the user folder under code page 1252, say) becomes
//! `?`, the classpath, `-javaagent`, `-D...` paths and `--gameDir` no longer name real files, and the JVM
//! exits with code 2 before it logs anything. Rust hands the arguments over as UTF-16 (`CreateProcessW`), so
//! the loss happens inside Java. A UTF-8 code page (65001, "Beta: Use Unicode UTF-8") represents everything.
//!
//! Only paths that the code page can't represent are touched. The first choice is a directory junction
//! under an ANSI-safe folder (`%PUBLIC%`, `%ProgramData%`; no administrator rights) to the deepest folder
//! whose own name Java can't read: the path then starts with the junction's name and the rest is plain. A
//! junction is preferred over an 8.3 short name because Java canonicalizes class path entries and its own
//! home (`File.getCanonicalFile`, `canonicalize_md.c`): that walks the path with `FindFirstFileW` and
//! appends the real (long) name of every part, so a short name comes back as the emoji folder (and an emoji,
//! a surrogate pair, can't be turned into a `file:` URL: "Error decoding percent encoded characters"),
//! while `FindFirstFileW` on a junction answers with the junction's own name. Fallbacks, in order: the 8.3
//! short name, then a path relative to the game folder (Java resolves it against its working directory,
//! which it gets as UTF-16), and when nothing works the launch is refused before Java starts. The Java
//! executable and the working directory go through a junction the same way (the executable's 8.3 name
//! is the last resort, a working directory that can't be linked stays as it is). The decisions are pure
//! functions over [`AnsiPaths`], so they are tested on every platform; the Windows API sits behind
//! `cfg(windows)`.
//!
//! Files that Java canonicalizes (class path jars, `-javaagent` jars, the libraries in the natives folder)
//! are the exception: since Java 24 (JDK-8003887) `File.getCanonicalFile` also resolves junctions and
//! symbolic links (`GetFinalPathNameByHandleW`), so a jar reached through a junction becomes the real path
//! with the emoji again, and `URLClassPath` can't turn that into a URL (it drops the entry, and the game
//! dies with "Could not find or load main class"). `GetFinalPathNameByHandleW` answers with the name the
//! file was opened by when it has several hard links, and a hard link is no reparse point. So such a file is
//! exposed as a hard link (a copy when that fails: other volume, FAT) in a REAL folder tree under the same
//! ANSI-safe roots, mirroring its place below the lost folder (a manifest `Class-Path` of relative sibling
//! names keeps working). The originals are never touched; a link whose size or time differs from the
//! original (the jar was replaced) is replaced. Folders that the game writes into stay junctions.

use crate::{Error, Result};
use std::collections::HashMap;

/// What the platform says about the active ANSI code page.
pub(crate) trait AnsiPaths {
    /// The active ANSI code page (`GetACP()`); 0 where there is none.
    fn code_page(&self) -> u32;
    /// Whether the code page holds every Unicode character (UTF-8, GB18030).
    fn is_unicode(&self) -> bool;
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
    /// Whether the file `path` exists.
    fn exists(&self, _path: &str) -> bool {
        true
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
    fn is_unicode(&self) -> bool {
        true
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

    fn is_unicode(&self) -> bool {
        // Only these two hold all of Unicode. For every other code page `WC_NO_BEST_FIT_CHARS` is valid
        // and `representable` asks Windows; where a code page rejects the flag the call fails (0 written)
        // and the text counts as lost, which errs on the safe side (a rewrite or a refusal).
        matches!(self.code_page(), 65001 | 54936)
    }

    fn representable(&self, text: &str) -> bool {
        use windows_sys::Win32::Globalization::{WC_NO_BEST_FIT_CHARS, WideCharToMultiByte};
        if self.is_unicode() || text.is_ascii() {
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
            Err(e) if e.kind() == std::io::ErrorKind::AlreadyExists => {
                std::fs::symlink_metadata(path)
                    .is_ok_and(|m| m.is_dir() && !junction::exists(path).unwrap_or(true))
            }
            Err(_) => false,
        }
    }

    fn link_state(&self, path: &str) -> LinkState {
        match std::fs::symlink_metadata(path) {
            Err(e) if e.kind() == std::io::ErrorKind::NotFound => LinkState::Missing,
            Err(_) => LinkState::Other,
            Ok(_) => match junction::exists(path) {
                Ok(true) => junction::get_target(path)
                    .map(|t| LinkState::Junction(t.to_string_lossy().into_owned()))
                    .unwrap_or(LinkState::Other),
                _ => LinkState::Other,
            },
        }
    }

    fn create_junction(&self, link: &str, target: &str) -> bool {
        junction::create(target, link).is_ok()
    }

    fn remove_junction(&self, link: &str) -> bool {
        // Removes the reparse point (not the target), then the empty folder it leaves: `remove_dir` fails
        // on a folder with anything in it, so a real folder is never emptied.
        junction::delete(link).is_ok() && std::fs::remove_dir(link).is_ok()
    }

    fn exists(&self, path: &str) -> bool {
        std::path::Path::new(path).exists()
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
        std::fs::hard_link(source, link).is_ok()
    }

    fn copy_file(&self, link: &str, source: &str) -> bool {
        // Next to the destination, then renamed: a launch that reads the half-written copy never happens.
        let part = format!("{link}.part");
        let _ = std::fs::remove_file(&part);
        if std::fs::copy(source, &part).is_err() {
            let _ = std::fs::remove_file(&part);
            return false;
        }
        if std::fs::rename(&part, link).is_err() {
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
    /// How the Java executable / the working directory were rewritten (`junction`, `8.3 short name`).
    pub exe: Option<&'static str>,
    pub cwd: Option<&'static str>,
}

/// The log line that records it: the fact the crash report's diagnosis looks for.
pub(crate) const LOG_PREFIX: &str = "[Arctic diagnostics] non-ANSI launch paths: ";

impl Rewrites {
    pub(crate) fn is_empty(&self) -> bool {
        self.shortened + self.relative + self.junctioned + self.linked == 0
    }

    pub(crate) fn merge(&mut self, other: &Self) {
        self.shortened += other.shortened;
        self.relative += other.relative;
        self.junctioned += other.junctioned;
        self.linked += other.linked;
        self.exe = self.exe.or(other.exe);
        self.cwd = self.cwd.or(other.cwd);
    }

    pub(crate) fn log_line(&self) -> String {
        format!(
            "{LOG_PREFIX}ANSI code page {}; {} path(s) rewritten ({} through a directory junction, {} to 8.3 short names, {} relative to the game folder, {} hard-linked or copied into an ANSI-safe folder); exe rewritten={}; cwd rewritten={}",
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

/// The error for a path nothing can make readable. No path in it.
pub(crate) fn refusal(code_page: u32) -> Error {
    Error::Other(format!(
        "Java can't read one of this PC's file paths: a folder name in it (usually the Windows user \
         folder) contains characters that Windows' ANSI code page {code_page} can't hold, and Windows has no \
         short name for it. Move the data folder to a plain path like C:\\ArcticData (Settings > Storage), then press Play again."
    ))
}

fn is_separator(c: char) -> bool {
    c == '\\' || c == '/'
}

/// Whether `text` can go to Java as it is. In an `@argfile` the bytes are UTF-8 whatever the code page,
/// and Java reads them in the code page, so only ASCII (or a UTF-8 code page) survives there.
fn fits(env: &dyn AnsiPaths, text: &str, in_argfile: bool) -> bool {
    if in_argfile {
        text.is_ascii() || env.is_unicode()
    } else {
        env.representable(text)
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
    /// A jar, zip or library file Java canonicalizes: needs a hard link or a copy.
    File,
    /// A folder of native libraries (read only): a real folder of hard links.
    Natives,
    /// Anything else (the game's folders, files it writes): a junction keeps writes in the real folder.
    Other,
}

/// Properties whose value is a folder of native libraries; Java loads each library by its canonical path.
const NATIVES_KEYS: [&str; 4] = [
    "-Djava.library.path=",
    "-Dorg.lwjgl.librarypath=",
    "-Djna.boot.library.path=",
    "-Djna.library.path=",
];

fn kind_of(arg: &str, path: &str) -> Kind {
    let lower = path.to_ascii_lowercase();
    if [".jar", ".zip", ".dll"].iter().any(|e| lower.ends_with(e)) {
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
) -> std::result::Result<Fix, ()> {
    let linked = match kind {
        Kind::File => through_hard_link(path, env, in_argfile),
        Kind::Natives => through_mirror(path, env, in_argfile),
        Kind::Other => None,
    };
    if let Some(linked) = linked {
        return Ok(Fix::Linked(linked));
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
    Err(())
}

/// `args` with every path the code page can't represent made readable. `base` is the game folder Java runs
/// in. Arguments that are fine come back untouched.
pub(crate) fn rewrite_args(
    args: &[String],
    base: &str,
    env: &dyn AnsiPaths,
    in_argfile: bool,
) -> Result<(Vec<String>, Rewrites)> {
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
            let kind = kind_of(arg, path);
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
                Err(()) => return Err(refusal(total.code_page)),
            }
        }
        // Text the spans missed (a relative path, a path in the middle of a value) is still lost in Java if
        // it looks like a path: refuse. A name, title or JSON with a slash in it is not one; a `?` does no harm.
        if !fits(env, &text, in_argfile) && looks_like_path(&text) {
            return Err(refusal(total.code_page));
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
            if !env.representable(&link) || !env.ensure_folder(&folder) {
                continue;
            }
            match env.link_state(&link) {
                LinkState::Junction(target) if same_folder(&target, dir) => return Some(link),
                LinkState::Junction(_) if !env.remove_junction(&link) => continue,
                LinkState::Junction(_) | LinkState::Missing => {}
                LinkState::Other => continue,
            }
            if env.create_junction(&link, dir)
                && matches!(env.link_state(&link), LinkState::Junction(t) if same_folder(&t, dir))
            {
                return Some(link);
            }
        }
    }
    None
}

/// Real folders for the mirror of `dir`'s lost part: `<root>\ArcticLauncher[-dir-<hash>]\files-<hash>`, each
/// created if missing. Never a junction (see [`AnsiPaths::ensure_folder`]).
fn mirror_bases(dir: &str, env: &dyn AnsiPaths) -> Vec<String> {
    let hash = dir_hash(dir);
    let mut out = Vec::new();
    for root in env.link_roots() {
        for folder in [
            "ArcticLauncher".to_owned(),
            format!("ArcticLauncher-dir-{hash}"),
        ] {
            let folder = format!("{}\\{folder}", root.trim_end_matches(is_separator));
            let base = format!("{folder}\\files-{hash}");
            if env.representable(&base) && env.ensure_folder(&folder) && env.ensure_folder(&base) {
                out.push(base);
            }
        }
    }
    out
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

/// Files (relative paths, at most three folders deep, at most 512) under `dir`.
fn walk_files(dir: &str, env: &dyn AnsiPaths) -> Vec<(String, bool)> {
    let mut out = Vec::new();
    let mut todo = vec![(String::new(), 0usize)];
    while let Some((rel, depth)) = todo.pop() {
        let here = if rel.is_empty() {
            dir.trim_end_matches(is_separator).to_owned()
        } else {
            format!("{}\\{rel}", dir.trim_end_matches(is_separator))
        };
        for (name, is_folder) in env.list_dir(&here) {
            let item = if rel.is_empty() {
                name
            } else {
                format!("{rel}\\{name}")
            };
            if is_folder {
                if depth < 3 {
                    todo.push((item.clone(), depth + 1));
                }
                out.push((item, true));
            } else {
                out.push((item, false));
            }
        }
        if out.len() > 512 {
            break;
        }
    }
    out
}

/// A folder of native libraries as a real ANSI-safe folder holding hard links (or copies) of its files:
/// Java loads each library by `File.getCanonicalPath`, which a junction would turn back into the lost folder.
/// Only for folders the game reads from. `None` for an empty folder or when a file can't be placed.
fn through_mirror(path: &str, env: &dyn AnsiPaths, in_argfile: bool) -> Option<String> {
    let (target, rest) = link_split(path, env, in_argfile)?;
    if !env.is_dir(path) {
        return None;
    }
    let entries = walk_files(path, env);
    if !entries.iter().any(|(_, folder)| !folder) {
        return None;
    }
    for base in mirror_bases(&target, env) {
        let dest = format!("{base}{rest}");
        if !fits(env, &dest, in_argfile) {
            continue;
        }
        let root = dest.trim_end_matches(is_separator);
        let mut ok = ensure_parents(&base, &format!("{rest}\\x"), env);
        let mut sorted = entries.clone();
        sorted.sort();
        for (item, folder) in &sorted {
            if !ok {
                break;
            }
            let to = format!("{root}\\{item}");
            let from = format!("{}\\{item}", path.trim_end_matches(is_separator));
            ok = if *folder {
                env.ensure_folder(&to)
            } else {
                fits(env, &to, in_argfile) && place_file(&to, &from, env)
            };
        }
        if ok {
            return Some(dest);
        }
    }
    None
}

/// The Java executable as a path Java can find its own runtime from (it locates it by its own file name,
/// read through the ANSI API, and canonicalizes it): the path itself, or the same file through a directory
/// junction to its lost folder (so `java.home` is ANSI-safe and survives canonicalization), or its 8.3 form,
/// or a refusal.
pub(crate) fn rewrite_exe(exe: &str, env: &dyn AnsiPaths) -> Result<(String, Rewrites)> {
    let mut rewrites = Rewrites {
        code_page: env.code_page(),
        ..Rewrites::default()
    };
    if env.representable(exe) {
        return Ok((exe.to_owned(), rewrites));
    }
    // A file name Java can't read can't be rescued by linking its folder: the link must leave a rest.
    if let Some((_, rest)) = link_split(exe, env, false)
        && !rest.is_empty()
        && let Some(through) = through_junction(exe, env, false, &mut Links::new())
        && env.exists(&through)
    {
        rewrites.junctioned = 1;
        rewrites.exe = Some("junction");
        return Ok((through, rewrites));
    }
    if let Some(short) = shorten(exe, env)
        && env.representable(&short)
    {
        rewrites.shortened = 1;
        rewrites.exe = Some("8.3 short name");
        return Ok((short, rewrites));
    }
    Err(refusal(rewrites.code_page))
}

/// The folder Java is started in, through a junction when its path is lost (relative paths and `user.dir`
/// then stay readable). Unchanged when it is fine or can't be linked; an 8.3 name is no use here, Java
/// canonicalizes it back.
pub(crate) fn rewrite_dir(dir: &str, env: &dyn AnsiPaths) -> (String, Rewrites) {
    let mut rewrites = Rewrites {
        code_page: env.code_page(),
        ..Rewrites::default()
    };
    if !env.representable(dir)
        && let Some(through) = through_junction(dir, env, false, &mut Links::new())
    {
        rewrites.junctioned = 1;
        rewrites.cwd = Some("junction");
        return (through, rewrites);
    }
    (dir.to_owned(), rewrites)
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::collections::HashMap;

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
        fn is_unicode(&self) -> bool {
            self.unicode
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
        fn is_unicode(&self) -> bool {
            self.base.is_unicode()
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
    fn a_representable_java_path_is_left_alone_even_with_links_available() {
        let env = Linking::new(&[PUBLIC]);
        let (exe, rewrites) = rewrite_exe("C:\\jre\\bin\\javaw.exe", &env).unwrap();
        assert_eq!(exe, "C:\\jre\\bin\\javaw.exe");
        assert!(rewrites.is_empty());
        assert!(env.made.borrow().is_empty());
        let utf8 = Linking {
            base: Fake {
                unicode: true,
                short: HashMap::new(),
            },
            ..Linking::new(&[PUBLIC])
        };
        let (exe, rewrites) = rewrite_exe(RT_EXE, &utf8).unwrap();
        assert_eq!(exe, RT_EXE);
        assert!(rewrites.is_empty() && utf8.made.borrow().is_empty());
    }

    #[test]
    fn a_junction_wins_over_a_short_name_because_java_expands_short_names() {
        let mut env = Linking::new(&[PUBLIC]);
        env.base = Fake::latin(&[(RT_EXE, "C:\\Users\\TESTUS~1\\x\\ARCTIC~1.EXE")]);
        let (exe, rewrites) = rewrite_exe(RT_EXE, &env).unwrap();
        assert!(exe.starts_with(PUBLIC), "{exe}");
        assert_eq!((rewrites.shortened, rewrites.junctioned), (0, 1));
        // No junction possible: the short name is the fallback.
        let mut locked = Linking {
            locked: vec![PUBLIC],
            ..Linking::new(&[PUBLIC])
        };
        locked.base = Fake::latin(&[(RT_EXE, "C:\\Users\\TESTUS~1\\x\\ARCTIC~1.EXE")]);
        let (exe, rewrites) = rewrite_exe(RT_EXE, &locked).unwrap();
        assert_eq!(exe, "C:\\Users\\TESTUS~1\\x\\ARCTIC~1.EXE");
        assert_eq!((rewrites.shortened, rewrites.junctioned), (1, 0));
    }

    #[test]
    fn without_a_short_name_the_runtime_is_reached_through_a_junction() {
        let env = Linking::new(&[PUBLIC]);
        let (exe, rewrites) = rewrite_exe(RT_EXE, &env).unwrap();
        assert!(
            exe.starts_with("C:\\Users\\Public\\ArcticLauncher\\dir-"),
            "{exe}"
        );
        assert!(exe.ends_with("\\bin\\Arctic Client.exe"), "{exe}");
        assert!(env.representable(&exe));
        assert_eq!((rewrites.shortened, rewrites.junctioned), (0, 1));
        // The link points at the deepest folder with a lost name (the user folder), so java.home is ANSI-safe too.
        let made = env.made.borrow();
        assert_eq!(made.len(), 1);
        assert_eq!(
            env.link_state(&made[0]),
            LinkState::Junction(HOME.to_owned())
        );
        assert!(exe.contains("\\runtimes\\.named\\java-runtime-epsilon\\Arctic Client\\bin\\"));
        let line = rewrites.log_line();
        assert!(
            line.starts_with(LOG_PREFIX)
                && line
                    .contains("(1 through a directory junction, 0 to 8.3 short names, 0 relative")
        );
        assert!(line.contains("1 path(s) rewritten") && !line.contains("TestUser"));
    }

    #[test]
    fn a_correct_junction_is_reused_and_a_stale_one_replaced() {
        let env = Linking::new(&[PUBLIC]);
        let (first, _) = rewrite_exe(RT_EXE, &env).unwrap();
        let (second, _) = rewrite_exe(RT_EXE, &env).unwrap();
        assert_eq!(first, second);
        assert_eq!(env.made.borrow().len(), 1);
        assert!(env.removed.borrow().is_empty());
        // The same name pointing elsewhere (a moved data folder, a hash clash) is replaced, once.
        let link = env.made.borrow()[0].clone();
        env.links
            .borrow_mut()
            .insert(link.clone(), LinkState::Junction("D:\\old".into()));
        let (third, _) = rewrite_exe(RT_EXE, &env).unwrap();
        assert_eq!(third, first);
        assert_eq!(*env.removed.borrow(), [link.as_str()]);
        assert_eq!(env.link_state(&link), LinkState::Junction(HOME.to_owned()));
        // Case, separators and the \\?\ prefix of the stored target don't make it "stale".
        env.links.borrow_mut().insert(
            link,
            LinkState::Junction(HOME.to_uppercase().replace('\\', "/")),
        );
        env.removed.borrow_mut().clear();
        rewrite_exe(RT_EXE, &env).unwrap();
        assert!(env.removed.borrow().is_empty());
    }

    #[test]
    fn a_real_folder_in_the_way_is_never_touched() {
        let env = Linking::new(&[PUBLIC]);
        let (first, _) = rewrite_exe(RT_EXE, &env).unwrap();
        let link = env.made.borrow()[0].clone();
        env.links.borrow_mut().insert(link, LinkState::Other);
        // The link name in the first folder is taken by something real: the second folder name is used.
        let (next, rewrites) = rewrite_exe(RT_EXE, &env).unwrap();
        assert_ne!(next, first);
        assert!(next.contains("ArcticLauncher-dir-"), "{next}");
        assert_eq!(rewrites.junctioned, 1);
        assert!(env.removed.borrow().is_empty());
    }

    #[test]
    fn two_runtimes_get_two_junctions() {
        let env = Linking::new(&[PUBLIC]);
        let other = RT_EXE.replace("TestUser", "Other");
        let (a, _) = rewrite_exe(RT_EXE, &env).unwrap();
        let (b, _) = rewrite_exe(&other, &env).unwrap();
        assert_ne!(a, b);
        assert_eq!(env.made.borrow().len(), 2);
    }

    #[test]
    fn an_unwritable_first_location_falls_through_to_the_next() {
        let mut env = Linking::new(&[PUBLIC, "C:\\ProgramData"]);
        env.locked = vec![PUBLIC];
        let (exe, rewrites) = rewrite_exe(RT_EXE, &env).unwrap();
        assert!(
            exe.starts_with("C:\\ProgramData\\ArcticLauncher\\dir-"),
            "{exe}"
        );
        assert_eq!(rewrites.junctioned, 1);
    }

    #[test]
    fn no_place_for_a_junction_is_the_refusal_with_the_move_advice() {
        for env in [
            Linking::new(&[]),
            // The location itself is not ANSI-safe.
            Linking::new(&["C:\\Users\\TestUser🌹\\Public"]),
            Linking {
                locked: vec![PUBLIC],
                ..Linking::new(&[PUBLIC])
            },
        ] {
            let err = rewrite_exe(RT_EXE, &env).unwrap_err().to_string();
            assert!(
                err.contains("C:\\ArcticData") && err.contains("1252"),
                "{err}"
            );
            assert!(!err.contains("TestUser"), "{err}");
            assert!(env.made.borrow().is_empty());
        }
        // The defaults of the trait (a platform without links) refuse too.
        assert!(rewrite_exe(RT_EXE, &Fake::latin(&[])).is_err());
    }

    #[test]
    fn a_junction_name_that_is_not_ansi_safe_is_refused() {
        let env = Linking::new(&[PUBLIC]);
        // A file name Java can't read can't be rescued by linking its folder.
        let exe = "C:\\Users\\TestUser🌹\\rt\\bin\\java🌹.exe";
        assert!(rewrite_exe(exe, &env).is_err());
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
    fn a_utf8_code_page_changes_nothing() {
        let env = Fake {
            unicode: true,
            short: HashMap::new(),
        };
        let args = strings(&[
            "-cp",
            "C:\\Users\\TestUser🌹\\lib\\a.jar",
            "--gameDir",
            BASE,
        ]);
        let (out, rewrites) = rewrite_args(&args, BASE, &env, false).unwrap();
        assert_eq!(out, args);
        assert!(rewrites.is_empty());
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
            "-Djava.library.path=C:\\Users\\TestUser🌹\\natives",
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
                "-Djava.library.path=C:\\Users\\TESTUS~1\\natives",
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
            &format!("-Djava.library.path={h}\\natives"),
            &format!("-Darctic.diagnostics.hangFile={h}\\instances\\one\\arctic-hang.txt"),
        ]);
        let (out, _) = rewrite_args(&args, BASE, &env, true).unwrap();
        assert!(out.iter().all(|a| a.is_ascii()), "{out:?}");
    }

    #[test]
    fn the_java_executable_is_shortened_or_refused() {
        let java = "C:\\Users\\TestUser🌹\\rt\\bin\\javaw.exe";
        let env = Fake::latin(&[(HOME, HOME_SHORT)]);
        let (exe, rewrites) = rewrite_exe(java, &env).unwrap();
        assert_eq!(exe, "C:\\Users\\TESTUS~1\\rt\\bin\\javaw.exe");
        assert_eq!(rewrites.shortened, 1);
        let (same, rewrites) = rewrite_exe("C:\\jre\\bin\\javaw.exe", &env).unwrap();
        assert_eq!(same, "C:\\jre\\bin\\javaw.exe");
        assert!(rewrites.is_empty());
        assert!(rewrite_exe(java, &Fake::latin(&[])).is_err());
    }

    #[test]
    fn lost_paths_go_through_one_junction_to_the_lost_folder() {
        let env = Linking::new(&[PUBLIC]);
        let h = "C:\\Users\\TestUser🌹\\AppData\\Roaming\\Arctic";
        let args = strings(&[
            &format!("-javaagent:{h}\\a\\arctic.jar=port=1,x=C:\\plain"),
            &format!("-Djava.library.path={h}\\natives\\"),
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
            &format!("-Djava.library.path={link}\\AppData\\Roaming\\Arctic\\natives\\"),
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
            fn is_unicode(&self) -> bool {
                false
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
        // A UTF-8 code page links nothing.
        let utf8 = Linking {
            base: Fake {
                unicode: true,
                short: HashMap::new(),
            },
            ..Linking::new(&[PUBLIC])
        };
        let lost = strings(&["-cp", "C:\\Users\\TestUser🌹\\a.jar"]);
        assert_eq!(rewrite_args(&lost, BASE, &utf8, false).unwrap().0, lost);
        assert!(utf8.made.borrow().is_empty());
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
        assert_eq!((same.as_str(), rewrites.is_empty()), (BASE, true));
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
        listing: HashMap<String, Vec<(String, bool)>>,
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
                listing: HashMap::new(),
            }
        }
    }

    impl AnsiPaths for Filing {
        fn code_page(&self) -> u32 {
            1252
        }
        fn is_unicode(&self) -> bool {
            false
        }
        fn representable(&self, t: &str) -> bool {
            self.base.representable(t)
        }
        fn short_path(&self, _: &str) -> Option<String> {
            None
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
            self.base.create_junction(l, t)
        }
        fn is_file(&self, p: &str) -> bool {
            p.starts_with("C:\\Users\\TestUser") && self.files.borrow().contains_key(p)
        }
        fn is_dir(&self, p: &str) -> bool {
            self.listing.contains_key(p) || !self.files.borrow().contains_key(p)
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
            self.listing.get(p).cloned().unwrap_or_default()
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
    fn without_links_or_copies_the_junction_path_is_still_the_fallback() {
        let mut env = Filing::new(&[(LIB, (10, 1))]);
        env.hard = false;
        env.copy = false;
        let (out, rewrites) = rewrite_args(&strings(&["-cp", LIB]), BASE, &env, false).unwrap();
        assert!(
            out[1].starts_with("C:\\Users\\Public\\ArcticLauncher\\dir-"),
            "{out:?}"
        );
        assert_eq!((rewrites.linked, rewrites.junctioned), (0, 1));
        // A file that does not exist (a classpath entry yet to be made) is not linked either.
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
        let mut env = Filing::new(&[
            (&format!("{natives}\\lwjgl.dll"), (9, 9)),
            (&format!("{natives}\\sub\\x.dll"), (8, 8)),
        ]);
        env.listing.insert(
            natives.to_owned(),
            vec![("lwjgl.dll".into(), false), ("sub".into(), true)],
        );
        env.listing
            .insert(format!("{natives}\\sub"), vec![("x.dll".into(), false)]);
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
        // An empty natives folder keeps the junction.
        let empty = Filing::new(&[]);
        let (out, rewrites) = rewrite_args(&args, BASE, &empty, false).unwrap();
        assert!(out[0].contains("\\dir-"));
        assert_eq!((rewrites.linked, rewrites.junctioned), (0, 1));
    }

    #[test]
    fn the_log_line_names_how_the_exe_and_the_cwd_were_rewritten() {
        let env = Linking::new(&[PUBLIC]);
        let (_, mut rewrites) = rewrite_exe(RT_EXE, &env).unwrap();
        let (_, cwd) = rewrite_dir(BASE, &env);
        rewrites.merge(&cwd);
        let line = rewrites.log_line();
        assert!(line.starts_with(LOG_PREFIX) && line.contains("ANSI code page 1252;"));
        assert!(
            line.ends_with("; exe rewritten=junction; cwd rewritten=junction"),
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

    #[cfg(windows)]
    #[test]
    fn the_real_code_page_check_agrees_with_windows() {
        let env = Native;
        assert!(env.representable("C:\\Users\\Jane"));
        let cp = env.code_page();
        assert!(cp != 0);
        // An emoji is lost in every single-byte and double-byte code page; only UTF-8/GB18030 hold it.
        assert_eq!(env.representable("Jane Doe🌹"), env.is_unicode());
        // A folder that exists has a short path (or none when 8.3 names are off); it is never wrong.
        let temp = std::env::temp_dir();
        if let Some(short) = env.short_path(temp.to_str().unwrap()) {
            assert!(std::path::Path::new(&short).exists());
        }
    }
}
