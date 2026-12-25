//! Keep a mod update from needing a newer Java than the instance runs (crash #1194: a file
//! tagged for 1.20.1 was built for Java 21, and Java 17 could not load it).
//!
//! Two signals, both read from the downloaded jar: the `depends.java` of `fabric.mod.json`, and the
//! class-file version of the mod's own classes (its entrypoints when named, else every class
//! outside `META-INF/`). Multi-release entries under `META-INF/versions/` are for newer Javas
//! only and never count. A jar that can't be read says nothing, so it never blocks an update.

use std::io::Read;
use std::path::Path;

use serde_json::Value;

/// Classes looked at at most, so a hostile jar can't keep the updater busy.
const MAX_CLASSES: usize = 20_000;

/// The Java a Minecraft version's own runtime is (what Mojang's version json asks for), or `None`
/// for ids that aren't plain release numbers (snapshots): those are never guarded.
pub fn default_major(game_version: &str) -> Option<u32> {
    let mut parts = game_version.split('.');
    let first: u32 = parts.next()?.parse().ok()?;
    if first >= 26 {
        return Some(25);
    }
    if first != 1 {
        return None;
    }
    let minor: u32 = parts.next()?.parse().ok()?;
    let patch: u32 = parts.next().map_or(Some(0), |p| p.parse().ok())?;
    Some(match minor {
        0..=16 => 8,
        17 => 16,
        18 | 19 => 17,
        20 if patch < 5 => 17,
        _ => 21,
    })
}

/// The Java major an instance runs: its custom Java's (`None` when that can't be told) or else
/// its Minecraft version's own runtime.
pub fn instance_major(game_version: &str, custom: Option<&Path>) -> Option<u32> {
    match custom {
        Some(java) => crate::launch::process::runtime_major_version(java),
        None => default_major(game_version),
    }
}

/// The Java major a jar needs, if it says. The larger of what its metadata asks for and what its
/// own classes were compiled for.
pub fn required_major(jar: &Path) -> Option<u32> {
    let file = std::fs::File::open(jar).ok()?;
    let mut zip = zip::ZipArchive::new(file).ok()?;
    let declared = fabric_declared(&mut zip);
    let compiled = compiled_major(&mut zip);
    declared.max(compiled)
}

/// `depends.java` of `fabric.mod.json`: the lowest Java major any alternative allows.
fn fabric_declared<R: Read + std::io::Seek>(zip: &mut zip::ZipArchive<R>) -> Option<u32> {
    let json = read_json(zip, "fabric.mod.json")?;
    declared_from(&json)
}

fn declared_from(json: &Value) -> Option<u32> {
    match json.get("depends")?.get("java")? {
        Value::String(s) => predicate_floor(s),
        Value::Array(alternatives) => alternatives
            .iter()
            .map(|a| a.as_str().and_then(predicate_floor))
            // One alternative with no floor (or an odd shape) means any Java may do.
            .collect::<Option<Vec<u32>>>()?
            .into_iter()
            .min(),
        _ => None,
    }
}

/// The lowest major a space-separated Fabric predicate (`>=21`, `^17`, `17.x`, `*`) allows.
fn predicate_floor(predicate: &str) -> Option<u32> {
    predicate
        .split_whitespace()
        .filter_map(|term| {
            let digits = term.strip_prefix(">=").or_else(|| term.strip_prefix('^'));
            let digits = digits
                .or_else(|| term.strip_prefix('~'))
                .or_else(|| term.strip_prefix('='))
                .unwrap_or(term);
            let end = digits
                .find(|c: char| !c.is_ascii_digit())
                .unwrap_or(digits.len());
            // `>21` and `<=21` are not floors worth enforcing.
            if term.starts_with('<') || (term.starts_with('>') && !term.starts_with(">=")) {
                return None;
            }
            digits[..end].parse::<u32>().ok().filter(|v| *v > 0)
        })
        .max()
}

fn read_json<R: Read + std::io::Seek>(zip: &mut zip::ZipArchive<R>, name: &str) -> Option<Value> {
    let entry = zip.by_name(name).ok()?;
    if entry.size() > 4 << 20 {
        return None;
    }
    let mut text = String::new();
    entry.take(4 << 20).read_to_string(&mut text).ok()?;
    serde_json::from_str(text.trim_start_matches('\u{feff}')).ok()
}

/// Java major of a class file's header, `None` unless it is one.
fn class_java(header: &[u8; 8]) -> Option<u32> {
    if header[..4] != [0xCA, 0xFE, 0xBA, 0xBE] {
        return None;
    }
    let major = u32::from(u16::from_be_bytes([header[6], header[7]]));
    major.checked_sub(44).filter(|v| *v >= 1)
}

fn entry_java<R: Read + std::io::Seek>(zip: &mut zip::ZipArchive<R>, name: &str) -> Option<u32> {
    let mut header = [0u8; 8];
    zip.by_name(name).ok()?.read_exact(&mut header).ok()?;
    class_java(&header)
}

/// Entrypoint class names of `fabric.mod.json` (`a.b.C` or `a.b.C::member`, plain or `{value}`).
fn entrypoint_classes(json: &Value) -> Vec<String> {
    let Some(entrypoints) = json.get("entrypoints").and_then(Value::as_object) else {
        return Vec::new();
    };
    entrypoints
        .values()
        .filter_map(Value::as_array)
        .flatten()
        .filter_map(|e| match e {
            Value::String(s) => Some(s.as_str()),
            Value::Object(o) => o.get("value").and_then(Value::as_str),
            _ => None,
        })
        .map(|s| s.split("::").next().unwrap_or(s).replace('.', "/") + ".class")
        .collect()
}

fn compiled_major<R: Read + std::io::Seek>(zip: &mut zip::ZipArchive<R>) -> Option<u32> {
    if let Some(json) = read_json(zip, "fabric.mod.json") {
        let from_entrypoints = entrypoint_classes(&json)
            .iter()
            .filter_map(|class| entry_java(zip, class))
            .max();
        if from_entrypoints.is_some() {
            return from_entrypoints;
        }
    }
    let names: Vec<String> = zip
        .file_names()
        .filter(|n| n.ends_with(".class") && !n.starts_with("META-INF/"))
        .take(MAX_CLASSES)
        .map(str::to_owned)
        .collect();
    names.iter().filter_map(|n| entry_java(zip, n)).max()
}

#[cfg(test)]
mod tests {
    use std::io::Write;

    use super::*;

    fn class(major: u16) -> Vec<u8> {
        let mut bytes = vec![0xCA, 0xFE, 0xBA, 0xBE, 0, 0];
        bytes.extend(major.to_be_bytes());
        bytes.extend([0; 16]);
        bytes
    }

    fn jar(dir: &Path, entries: &[(&str, Vec<u8>)]) -> std::path::PathBuf {
        let path = dir.join("m.jar");
        let mut zip = zip::ZipWriter::new(std::fs::File::create(&path).unwrap());
        for (name, data) in entries {
            zip.start_file(*name, zip::write::SimpleFileOptions::default())
                .unwrap();
            zip.write_all(data).unwrap();
        }
        zip.finish().unwrap();
        path
    }

    #[test]
    fn java_21_class_is_detected() {
        let dir = tempfile::tempdir().unwrap();
        let path = jar(dir.path(), &[("a/Main.class", class(65))]);
        assert_eq!(required_major(&path), Some(21));
    }

    #[test]
    fn multi_release_entries_do_not_count() {
        let dir = tempfile::tempdir().unwrap();
        let path = jar(
            dir.path(),
            &[
                ("a/Main.class", class(61)),
                ("META-INF/versions/21/a/Main.class", class(65)),
                ("META-INF/versions/21/a/Other.class", class(65)),
            ],
        );
        assert_eq!(required_major(&path), Some(17));
    }

    #[test]
    fn entrypoints_decide_over_bundled_classes() {
        let dir = tempfile::tempdir().unwrap();
        let meta = br#"{"entrypoints":{"main":["a.Main"],"client":[{"value":"a.Client::init"}]}}"#;
        let path = jar(
            dir.path(),
            &[
                ("fabric.mod.json", meta.to_vec()),
                ("a/Main.class", class(61)),
                ("a/Client.class", class(61)),
                ("lib/Shaded.class", class(65)),
            ],
        );
        assert_eq!(required_major(&path), Some(17));
    }

    #[test]
    fn depends_java_is_read() {
        let dir = tempfile::tempdir().unwrap();
        let meta = br#"{"depends":{"java":">=21"}}"#;
        let path = jar(
            dir.path(),
            &[
                ("fabric.mod.json", meta.to_vec()),
                ("a/Main.class", class(61)),
            ],
        );
        assert_eq!(required_major(&path), Some(21));
        for (text, want) in [
            (r#"">=17""#, Some(17)),
            (r#"[">=21", ">=17"]"#, Some(17)),
            (r#"[">=21", "*"]"#, None),
            (r#""*""#, None),
            (r#""21""#, Some(21)),
            (r#"">=17 <21""#, Some(17)),
            (r#"5"#, None),
        ] {
            let json: Value =
                serde_json::from_str(&format!(r#"{{"depends":{{"java":{text}}}}}"#)).unwrap();
            assert_eq!(declared_from(&json), want, "{text}");
        }
    }

    #[test]
    fn unreadable_jars_say_nothing() {
        let dir = tempfile::tempdir().unwrap();
        let bad = dir.path().join("bad.jar");
        std::fs::write(&bad, b"not a zip").unwrap();
        assert_eq!(required_major(&bad), None);
        assert_eq!(required_major(&dir.path().join("missing.jar")), None);
        let short = jar(dir.path(), &[("a/B.class", vec![0xCA, 0xFE])]);
        assert_eq!(required_major(&short), None);
        let junk = jar(dir.path(), &[("fabric.mod.json", b"{oops".to_vec())]);
        assert_eq!(required_major(&junk), None);
    }

    #[test]
    fn default_java_follows_the_game_version() {
        for (version, want) in [
            ("1.8.9", Some(8)),
            ("1.16.5", Some(8)),
            ("1.17.1", Some(16)),
            ("1.18.2", Some(17)),
            ("1.20.1", Some(17)),
            ("1.20.4", Some(17)),
            ("1.20.5", Some(21)),
            ("1.21.4", Some(21)),
            ("26.1", Some(25)),
            ("24w14a", None),
            ("1.21-pre1", None),
        ] {
            assert_eq!(default_major(version), want, "{version}");
        }
    }
}
