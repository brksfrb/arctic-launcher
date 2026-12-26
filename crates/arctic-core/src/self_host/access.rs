//! Who may join and who is an operator: `ops.json`, `whitelist.json` and `banned-players.json`.
//!
//! A running server owns these files, so it is asked with its own commands; the files are only
//! written while it is off.

use std::path::Path;

use md5::{Digest, Md5};
use serde::Serialize;
use serde_json::{Value, json};

use super::properties::{self, Properties};
use crate::loaders::util::compare_versions;
use crate::{Error, Result, skins};

const MAX_REASON_CHARS: usize = 200;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum List {
    Ops,
    Whitelist,
    Banned,
}

/// Someone on a list, as the panel shows them.
#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
pub struct Listed {
    pub name: String,
    pub uuid: String,
    /// An operator's permission level.
    pub level: Option<u64>,
    /// Why they are banned.
    pub reason: Option<String>,
}

impl List {
    pub fn from_id(id: &str) -> Option<Self> {
        match id {
            "ops" => Some(Self::Ops),
            "whitelist" => Some(Self::Whitelist),
            "banned" => Some(Self::Banned),
            _ => None,
        }
    }

    fn file(self) -> &'static str {
        match self {
            Self::Ops => "ops.json",
            Self::Whitelist => "whitelist.json",
            Self::Banned => "banned-players.json",
        }
    }

    pub(super) fn add_command(self, name: &str, reason: &str) -> String {
        match self {
            Self::Ops => format!("op {name}"),
            Self::Whitelist => format!("whitelist add {name}"),
            Self::Banned => format!("ban {name} {reason}").trim_end().to_owned(),
        }
    }

    pub(super) fn remove_command(self, name: &str) -> String {
        match self {
            Self::Ops => format!("deop {name}"),
            Self::Whitelist => format!("whitelist remove {name}"),
            Self::Banned => format!("pardon {name}"),
        }
    }
}

/// Versions before 1.7.6 keep text files instead.
pub(super) fn check_version(version: &str) -> Result<()> {
    if compare_versions(version, "1.7.6").is_lt() {
        return Err(Error::Other(
            "This Minecraft version keeps its player lists in text files. Edit them under Files."
                .into(),
        ));
    }
    Ok(())
}

/// One line that can follow a name in a command.
pub(super) fn check_reason(reason: &str) -> Result<String> {
    let reason = reason.trim();
    if reason.chars().any(char::is_control) || reason.chars().count() > MAX_REASON_CHARS {
        return Err(Error::Other("That reason can't be used.".into()));
    }
    Ok(reason.to_owned())
}

/// The entries as they are in the file; unknown fields stay when it is written back.
fn load(dir: &Path, list: List) -> Result<Vec<Value>> {
    let path = dir.join(list.file());
    let bytes = match std::fs::read(&path) {
        Ok(bytes) => bytes,
        Err(e) if e.kind() == std::io::ErrorKind::NotFound => return Ok(Vec::new()),
        Err(e) => return Err(Error::io(&path, e)),
    };
    if bytes.trim_ascii().is_empty() {
        return Ok(Vec::new());
    }
    serde_json::from_slice(&bytes)
        .map_err(|e| Error::Other(format!("{} is damaged: {e}", list.file())))
}

fn save(dir: &Path, list: List, entries: &[Value]) -> Result<()> {
    let path = dir.join(list.file());
    crate::storage::write_atomic(&path, &serde_json::to_vec_pretty(entries)?)
}

fn text(entry: &Value, key: &str) -> Option<String> {
    entry[key].as_str().map(str::to_owned)
}

fn is(entry: &Value, name: &str) -> bool {
    entry["name"]
        .as_str()
        .is_some_and(|n| n.eq_ignore_ascii_case(name))
}

pub(super) fn read(dir: &Path, list: List) -> Result<Vec<Listed>> {
    Ok(load(dir, list)?
        .iter()
        .filter_map(|entry| {
            Some(Listed {
                name: text(entry, "name")?,
                uuid: text(entry, "uuid").unwrap_or_default(),
                level: entry["level"].as_u64(),
                reason: text(entry, "reason"),
            })
        })
        .collect())
}

pub(super) fn has(dir: &Path, list: List, name: &str) -> Result<bool> {
    Ok(load(dir, list)?.iter().any(|e| is(e, name)))
}

/// The UUID a server without account checks gives a name (Java's `nameUUIDFromBytes`).
fn offline_uuid(name: &str) -> uuid::Uuid {
    let digest = Md5::digest(format!("OfflinePlayer:{name}").as_bytes());
    let mut bytes = [0u8; 16];
    bytes.copy_from_slice(&digest);
    uuid::Builder::from_md5_bytes(bytes).into_uuid()
}

/// A player's name and UUID as this server will see them: from who has been on it, else from Mojang.
pub(super) fn identify(
    dir: &Path,
    name: &str,
    ask_mojang: impl FnOnce(&str) -> Result<skins::api::Player>,
) -> Result<(String, uuid::Uuid)> {
    let online = Properties::load(&dir.join(properties::FILE))?
        .get("online-mode")
        .is_none_or(|v| v.trim() != "false");
    let seen: Vec<Value> = std::fs::read(dir.join("usercache.json"))
        .ok()
        .and_then(|bytes| serde_json::from_slice(&bytes).ok())
        .unwrap_or_default();
    let known = seen.iter().filter(|e| is(e, name)).find_map(|e| {
        let uuid: uuid::Uuid = e["uuid"].as_str()?.parse().ok()?;
        // Someone from before the account check was turned on is another player now.
        (!online || uuid.get_version_num() == 4).then(|| Some((text(e, "name")?, uuid)))?
    });
    if let Some(known) = known {
        return Ok(known);
    }
    if !online {
        return Ok((name.to_owned(), offline_uuid(name)));
    }
    let player = ask_mojang(name)?;
    let uuid = player
        .id
        .parse()
        .map_err(|_| Error::Other("Mojang's answer was not understood.".into()))?;
    Ok((player.name, uuid))
}

/// Add someone while the server is off. Being on the list already is fine.
pub(super) fn add(
    dir: &Path,
    list: List,
    name: &str,
    uuid: uuid::Uuid,
    reason: &str,
) -> Result<()> {
    let mut entries = load(dir, list)?;
    let id = uuid.to_string();
    if entries.iter().any(|e| {
        e["uuid"]
            .as_str()
            .is_some_and(|u| u.eq_ignore_ascii_case(&id))
    }) {
        return Ok(());
    }
    entries.push(match list {
        List::Whitelist => json!({ "uuid": id, "name": name }),
        List::Ops => {
            let level = Properties::load(&dir.join(properties::FILE))?
                .get("op-permission-level")
                .and_then(|l| l.trim().parse::<u8>().ok())
                .filter(|l| (1..=4).contains(l))
                .unwrap_or(4);
            json!({ "uuid": id, "name": name, "level": level, "bypassesPlayerLimit": false })
        }
        List::Banned => json!({
            "uuid": id,
            "name": name,
            "created": chrono::Local::now().format("%Y-%m-%d %H:%M:%S %z").to_string(),
            "source": "Server",
            "expires": "forever",
            "reason": if reason.is_empty() { "Banned by an operator." } else { reason },
        }),
    });
    save(dir, list, &entries)
}

/// Take someone off while the server is off. Not being on the list is fine.
pub(super) fn remove(dir: &Path, list: List, name: &str) -> Result<()> {
    let mut entries = load(dir, list)?;
    let before = entries.len();
    entries.retain(|e| !is(e, name));
    if entries.len() == before {
        return Ok(());
    }
    save(dir, list, &entries)
}

#[cfg(test)]
mod tests {
    use super::*;

    const NOTCH: &str = "069a79f4-44e9-4726-a5be-fca90e38aaf5";

    fn nobody(_: &str) -> Result<skins::api::Player> {
        panic!("Mojang was asked")
    }

    #[test]
    fn lists_are_changed_and_keep_what_they_do_not_know() {
        let tmp = tempfile::tempdir().unwrap();
        let dir = tmp.path();
        assert_eq!(read(dir, List::Ops).unwrap(), []);
        std::fs::write(
            dir.join("ops.json"),
            r#"[{"uuid":"x","name":"Alex","level":2,"custom":true}]"#,
        )
        .unwrap();
        let uuid = NOTCH.parse().unwrap();
        for _ in 0..2 {
            add(dir, List::Ops, "Notch", uuid, "").unwrap();
        }
        let ops = read(dir, List::Ops).unwrap();
        assert_eq!(ops.len(), 2);
        assert_eq!((ops[0].level, ops[1].level), (Some(2), Some(4)));
        assert_eq!(ops[1].uuid, NOTCH);
        assert!(has(dir, List::Ops, "notch").unwrap());
        remove(dir, List::Ops, "NOTCH").unwrap();
        let raw = std::fs::read_to_string(dir.join("ops.json")).unwrap();
        assert!(raw.contains("custom") && !raw.contains("Notch"), "{raw}");

        add(dir, List::Banned, "Notch", uuid, "griefing").unwrap();
        let banned = read(dir, List::Banned).unwrap();
        assert_eq!(banned[0].reason.as_deref(), Some("griefing"));
    }

    #[test]
    fn a_damaged_list_is_not_overwritten() {
        let tmp = tempfile::tempdir().unwrap();
        let file = tmp.path().join("whitelist.json");
        std::fs::write(&file, "[{").unwrap();
        let uuid = NOTCH.parse().unwrap();
        assert!(add(tmp.path(), List::Whitelist, "Notch", uuid, "").is_err());
        assert!(remove(tmp.path(), List::Whitelist, "Notch").is_err());
        assert_eq!(std::fs::read_to_string(&file).unwrap(), "[{");
        std::fs::write(&file, "\n").unwrap();
        assert!(add(tmp.path(), List::Whitelist, "Notch", uuid, "").is_ok());
    }

    #[test]
    fn a_player_is_identified_the_way_the_server_does_it() {
        let tmp = tempfile::tempdir().unwrap();
        let dir = tmp.path();
        let mojang = |_: &str| {
            Ok(skins::api::Player {
                id: NOTCH.replace('-', ""),
                name: "Notch".into(),
            })
        };
        let notch: uuid::Uuid = NOTCH.parse().unwrap();
        assert_eq!(
            identify(dir, "notch", mojang).unwrap(),
            ("Notch".into(), notch)
        );
        // Without account checks the UUID comes from the name.
        std::fs::write(dir.join("server.properties"), "online-mode=false\n").unwrap();
        let (name, offline) = identify(dir, "Notch", nobody).unwrap();
        assert_eq!(name, "Notch");
        assert_eq!(offline.to_string(), "b50ad385-829d-3141-a216-7e7d7539ba7f");
        // Someone who was on the server is known, unless the account check changed.
        let cache = |uuid: &str| {
            let text = json!([{ "name": "Notch", "uuid": uuid, "expiresOn": "x" }]);
            std::fs::write(dir.join("usercache.json"), text.to_string()).unwrap();
        };
        cache(&offline.to_string());
        std::fs::write(dir.join("server.properties"), "online-mode=true\n").unwrap();
        assert_eq!(identify(dir, "notch", mojang).unwrap().1, notch);
        cache(NOTCH);
        assert_eq!(
            identify(dir, "notch", nobody).unwrap(),
            ("Notch".into(), notch)
        );
    }

    #[test]
    fn reasons_stay_on_one_line_and_old_versions_are_explained() {
        assert!(check_reason("a\nstop").is_err());
        assert_eq!(check_reason(" too loud ").unwrap(), "too loud");
        assert_eq!(List::Banned.add_command("Alex", ""), "ban Alex");
        assert!(check_version("1.7.2").is_err());
        assert!(check_version("1.8.8").is_ok() && check_version("26.4.1").is_ok());
    }
}
