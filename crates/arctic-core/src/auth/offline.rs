//! Offline accounts: no network, deterministic UUID like vanilla servers use.

use md5::{Digest, Md5};

use super::{Account, AccountKind, new_local_id};
use crate::{Error, Result};

const MAX_NAME_LEN: usize = 16;

/// Validate a Minecraft username: 1–16 chars of `[A-Za-z0-9_]`.
pub fn validate_username(name: &str) -> Result<()> {
    let valid_len = (1..=MAX_NAME_LEN).contains(&name.len());
    let valid_chars = name.chars().all(|c| c.is_ascii_alphanumeric() || c == '_');
    if valid_len && valid_chars {
        Ok(())
    } else {
        Err(Error::Other(
            "username must be 1-16 characters: letters, digits or _".into(),
        ))
    }
}

/// Same algorithm as Java's `UUID.nameUUIDFromBytes("OfflinePlayer:" + name)`,
/// so offline players keep their data on vanilla offline-mode servers.
pub fn offline_uuid(name: &str) -> String {
    let digest = Md5::digest(format!("OfflinePlayer:{name}").as_bytes());
    let mut bytes = [0u8; 16];
    bytes.copy_from_slice(&digest);
    uuid::Builder::from_md5_bytes(bytes)
        .into_uuid()
        .simple()
        .to_string()
}

pub fn create(name: &str) -> Result<Account> {
    let name = name.trim();
    validate_username(name)?;
    Ok(Account {
        id: new_local_id(),
        username: name.to_owned(),
        uuid: offline_uuid(name),
        kind: AccountKind::Offline,
        arctic: None,
        guest: false,
        created_by_arctic: false,
    })
}

/// A guest name: plays offline like any other, with no cosmetics or friends.
pub fn guest(name: &str) -> Result<Account> {
    let mut account = create(name)?;
    account.guest = true;
    Ok(account)
}

/// A name inside the player's Arctic account (`id`: the name's id on the Arctic server).
pub fn in_account(id: &str, name: &str) -> Result<Account> {
    validate_username(name)?;
    let mut account = create(name)?;
    account.arctic = Some(id.to_owned());
    account.created_by_arctic = true;
    Ok(account)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn matches_java_name_uuid() {
        // UUID.nameUUIDFromBytes("OfflinePlayer:Notch".getBytes(UTF_8))
        assert_eq!(offline_uuid("Notch"), "b50ad385829d3141a2167e7d7539ba7f");
    }

    #[test]
    fn validates_names() {
        assert!(validate_username("Steve_123").is_ok());
        assert!(validate_username("").is_err());
        assert!(validate_username("has space").is_err());
        assert!(validate_username("abcdefghijklmnopq").is_err());
    }

    #[test]
    fn guests_and_account_names_play_as_the_same_offline_player() {
        let plain = create("Alex").unwrap();
        let guest = guest("Alex").unwrap();
        let named = in_account("0123456789ab8def0123456789abcdef", "Alex").unwrap();
        assert_eq!(guest.uuid, plain.uuid);
        assert_eq!(named.uuid, plain.uuid);
        assert!(guest.guest && !guest.on_arctic());
        assert!(named.on_arctic() && named.arctic.is_some());
        // An account saved before these existed reads as an ordinary offline account.
        let old: Account = serde_json::from_str(
            r#"{"id":"x","username":"Alex","uuid":"u","kind":{"type":"offline"}}"#,
        )
        .unwrap();
        assert!(!old.guest && old.arctic.is_none());
        assert!(!serde_json::to_string(&plain).unwrap().contains("guest"));
    }

    #[test]
    fn linked_guest_returns_to_guest_when_released() {
        let mut store = super::super::AccountStore::default();
        let mut linked = guest("Pilot_01").unwrap();
        linked.arctic = Some("identity".into());
        assert!(linked.on_arctic());
        store.upsert(linked);

        let mut loaded: super::super::AccountStore =
            serde_json::from_str(&serde_json::to_string(&store).unwrap()).unwrap();
        assert!(loaded.release_arctic(|_| false));
        let released = &loaded.accounts[0];
        assert!(released.guest);
        assert!(!released.on_arctic());
        assert!(released.arctic.is_none());
    }

    #[test]
    fn an_old_guest_link_is_repaired_when_the_arctic_account_is_unavailable() {
        let mut store = super::super::AccountStore::default();
        let mut linked = create("Pilot_02").unwrap();
        linked.arctic = Some("0123456789ab8def0123456789abcdef".into());
        store.upsert(linked);

        assert!(store.release_arctic(|_| false));
        assert!(store.accounts[0].guest);
        assert!(!store.accounts[0].on_arctic());
    }

    #[test]
    fn create_trims() {
        let a = create("  Alex ").unwrap();
        assert_eq!(a.username, "Alex");
        assert_eq!(a.kind, AccountKind::Offline);
    }
}
