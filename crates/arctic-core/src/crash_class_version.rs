//! `UnsupportedClassVersionError`: name the mod whose class is too new for the game's Java and,
//! when Arctic's own update history shows it replaced that mod's file, say how to go back.

use std::path::Path;
use std::sync::OnceLock;

use regex::Regex;

use crate::crash::Diagnosis;
use crate::crash_conflicts::InstalledMod;
use crate::mods::history::Change;

/// `(class, needed major, supported major)` of the first too-new class in `text`.
fn offender(text: &str) -> Option<(String, u32, u32)> {
    static RE: OnceLock<Regex> = OnceLock::new();
    let re = RE.get_or_init(|| {
        Regex::new(
            r"UnsupportedClassVersionError: (\S+) has been compiled by a more recent version of the Java Runtime \(class file version (\d+)\.\d+\), this version of the Java Runtime only recognizes class file versions up to (\d+)\.\d+",
        )
        .expect("class version pattern")
    });
    let c = re.captures(text)?;
    let java = |v: &str| v.parse::<u32>().ok().map(|v| v.saturating_sub(44));
    Some((c[1].to_owned(), java(&c[2])?, java(&c[3])?))
}

fn squash(s: &str) -> String {
    s.chars()
        .filter(char::is_ascii_alphanumeric)
        .map(|c| c.to_ascii_lowercase())
        .collect()
}

/// Whether `name` (a mod id, title or file stem) shows up in the class path.
fn in_class(class: &str, name: &str) -> bool {
    let name = squash(name);
    name.len() >= 4 && squash(class).contains(&name)
}

fn stem(file: &str) -> &str {
    let file = file.strip_suffix(".disabled").unwrap_or(file);
    let file = file.strip_suffix(".jar").unwrap_or(file);
    // "veinminer-2.0.7": the name part is what's before the first "-<digit>".
    file.char_indices()
        .find(|(i, c)| *c == '-' && file[i + 1..].starts_with(|n: char| n.is_ascii_digit()))
        .map_or(file, |(i, _)| &file[..i])
}

/// Make the Java-version diagnosis name the mod, if one can be told from `mods` and `history`.
pub(crate) fn annotate(
    diagnosis: Diagnosis,
    text: &str,
    mods: &[InstalledMod],
    history: &[Change],
) -> Diagnosis {
    if !diagnosis.title.starts_with("This needs Java") {
        return diagnosis;
    }
    let Some((class, needed, have)) = offender(text) else {
        return diagnosis;
    };
    let installed = mods
        .iter()
        .find(|m| in_class(&class, &m.id) || in_class(&class, &stem(&m.file)))
        .or_else(|| {
            // An exact `.jar` name in the log is the strongest hint.
            mods.iter()
                .find(|m| !m.file.is_empty() && text.contains(m.file.as_str()))
        });
    let changed = history
        .iter()
        .rev()
        .find(|c| in_class(&class, &c.title) || in_class(&class, stem(&c.to_file)));
    let name = installed
        .map(|m| {
            if m.name.is_empty() {
                m.id.clone()
            } else {
                m.name.clone()
            }
        })
        .or_else(|| changed.map(|c| c.title.clone()));
    let Some(name) = name else {
        return diagnosis;
    };
    let file = installed
        .map(|m| m.file.clone())
        .or_else(|| changed.map(|c| c.to_file.clone()))
        .filter(|f| !f.is_empty());
    let which = match &file {
        Some(file) => format!("{name} ({file})"),
        None => name.clone(),
    };
    let mut detail = format!(
        "{which} was built for Java {needed}, but this instance runs Java {have}. Update the game's Java if it is set by hand, or use a version of {name} made for Java {have}."
    );
    if let Some(c) = changed {
        detail.push_str(&format!(
            " Arctic changed this mod from {} ({}) to {} ({}). To go back, install {} {} again from the Mods page.",
            c.from_version, c.from_file, c.to_version, c.to_file, name, c.from_version
        ));
    }
    let mut mods_named = diagnosis.mods.clone();
    if !mods_named.contains(&name) {
        mods_named.push(name.clone());
    }
    Diagnosis {
        title: format!("{name} needs Java {needed}"),
        detail,
        mods: mods_named,
        ..diagnosis
    }
}

/// The update history next to the game folder: the instance folder is the game folder or its
/// parent (a game folder picked elsewhere has none, and then nothing is said about updates).
pub(crate) fn history_near(mods_dir: &Path) -> Vec<Change> {
    mods_dir
        .parent()
        .into_iter()
        .flat_map(|game| [Some(game), game.parent()])
        .flatten()
        .find(|dir| crate::mods::history::history_path(dir).is_file())
        .map(crate::mods::history::recent)
        .unwrap_or_default()
}

#[cfg(test)]
mod tests {
    use super::*;

    const LOG: &str = "java.lang.UnsupportedClassVersionError: de/example/veinminer/Veinminer has been compiled by a more recent version of the Java Runtime (class file version 65.0), this version of the Java Runtime only recognizes class file versions up to 61.0";

    fn base() -> Diagnosis {
        crate::crash::diagnose(LOG).unwrap()
    }

    fn installed(id: &str, name: &str, file: &str) -> InstalledMod {
        InstalledMod {
            file: file.into(),
            id: id.into(),
            name: name.into(),
            version: "2.0.7".into(),
            mixins: Vec::new(),
            breaks: Vec::new(),
            depends: Vec::new(),
        }
    }

    fn change() -> Change {
        Change {
            at: 1,
            title: "VeinMiner".into(),
            from_version: "1.1.0+mod".into(),
            from_file: "veinminer-1.1.0.jar".into(),
            to_version: "2.0.7+1.20.1".into(),
            to_file: "Veinminer-2.0.7.jar".into(),
        }
    }

    #[test]
    fn names_the_mod_and_the_rollback() {
        let mods = [
            installed("sodium", "Sodium", "sodium-0.5.jar"),
            installed("veinminer", "VeinMiner", "Veinminer-2.0.7.jar"),
        ];
        let d = annotate(base(), LOG, &mods, &[change()]);
        assert_eq!(d.title, "VeinMiner needs Java 21");
        assert_eq!(d.mods, ["VeinMiner"]);
        assert!(d.detail.contains("Veinminer-2.0.7.jar"));
        assert!(d.detail.contains("Java 17"));
        assert!(
            d.detail
                .contains("1.1.0+mod (veinminer-1.1.0.jar) to 2.0.7+1.20.1")
        );
        assert!(d.detail.contains("install VeinMiner 1.1.0+mod again"));
        assert!(!d.detail.contains('\u{2014}'));
    }

    #[test]
    fn without_history_no_rollback_is_invented() {
        let mods = [installed("veinminer", "VeinMiner", "Veinminer-2.0.7.jar")];
        let d = annotate(base(), LOG, &mods, &[]);
        assert_eq!(d.title, "VeinMiner needs Java 21");
        assert!(!d.detail.contains("Arctic changed"));
    }

    #[test]
    fn unknown_mod_keeps_the_generic_diagnosis() {
        let mods = [installed("sodium", "Sodium", "sodium-0.5.jar")];
        assert_eq!(annotate(base(), LOG, &mods, &[]), base());
        // A different crash is never touched.
        let other = Diagnosis::new("Something else", "x", Vec::new());
        assert_eq!(annotate(other.clone(), LOG, &mods, &[change()]), other);
    }

    #[test]
    fn history_alone_can_name_the_mod() {
        let d = annotate(base(), LOG, &[], &[change()]);
        assert_eq!(d.title, "VeinMiner needs Java 21");
        assert!(d.detail.contains("To go back"));
    }

    #[test]
    fn history_is_found_next_to_the_game_folder() {
        let dir = tempfile::tempdir().unwrap();
        let mods = dir.path().join("game").join("mods");
        std::fs::create_dir_all(&mods).unwrap();
        assert!(history_near(&mods).is_empty());
        crate::storage::save_json(
            &crate::mods::history::history_path(dir.path()),
            &serde_json::json!({"changes": [change_json()]}),
        )
        .unwrap();
        assert!(history_near(&mods).len() == 1);
    }

    fn change_json() -> serde_json::Value {
        let now = std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .unwrap()
            .as_secs();
        serde_json::to_value(Change {
            at: now,
            ..change()
        })
        .unwrap()
    }
}
