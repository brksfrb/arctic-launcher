//! The internal test channel: builds the Arctic server hands only to accounts with the
//! Internal Tester role (`GET /v1/internal/update`, with the launcher's Arctic session).
//!
//! An internal build carries a version like `0.7.2-int.15` (the next public version, prerelease
//! `int` and a counter), so it is newer than `0.7.1` and than `0.7.2-int.14`, and older than the
//! public `0.7.2`: a tester moves on to the public release once it ships. The internal channel
//! therefore always looks at the stable releases too, and anything that goes wrong with the
//! internal server (no role, no session, offline) quietly leaves just the stable check.

use std::fs;

use serde::{Deserialize, Serialize};

use super::{UpdateInfo, parse_tag};
use crate::net::agent;
use crate::storage::{DataDirs, load_json, save_json};
use crate::{Error, Result};

const NOTES_FILE: &str = "internal-notes.json";
const MAX_REPLY_BYTES: u64 = 256 * 1024;

/// What the server says about this platform's newest internal build.
#[derive(Debug, Clone, PartialEq, Deserialize)]
pub struct InternalBuild {
    pub version: String,
    pub sha256: String,
    pub size: u64,
    #[serde(default)]
    pub notes: String,
    #[serde(default)]
    pub required: bool,
    /// Signed download link (valid a few minutes); may be a path on the server.
    pub url: String,
}

#[derive(Debug, Clone, PartialEq)]
pub enum InternalReply {
    /// 200: the newest published build.
    Build(InternalBuild),
    /// 204: already on it, or nothing published.
    Current,
    /// 403: this account doesn't have the Internal Tester role.
    NotAllowed,
}

impl InternalReply {
    /// The account may use the internal channel.
    pub fn allowed(&self) -> bool {
        !matches!(self, Self::NotAllowed)
    }
}

/// The `os` the server files builds under.
pub const fn os_name() -> &'static str {
    if cfg!(windows) {
        "windows"
    } else if cfg!(target_os = "macos") {
        "macos"
    } else {
        "linux"
    }
}

/// Ask the server at `base` for the newest internal build. A refused session (401) is an
/// [`Error::Auth`], so `cosmetics::with_session` signs in again once.
pub fn query(base: &str, token: &str, current: &str) -> Result<InternalReply> {
    let url = format!(
        "{base}/v1/internal/update?os={}&current={}",
        os_name(),
        current.replace('+', "%2B")
    );
    let mut resp = agent()
        .get(&url)
        .header("Authorization", &format!("Bearer {token}"))
        .config()
        .http_status_as_error(false)
        .build()
        .call()?;
    match resp.status().as_u16() {
        200 => Ok(InternalReply::Build(
            resp.body_mut()
                .with_config()
                .limit(MAX_REPLY_BYTES)
                .read_json()?,
        )),
        204 => Ok(InternalReply::Current),
        403 => Ok(InternalReply::NotAllowed),
        401 => Err(Error::Auth("internal updates: no session".into())),
        status => Err(Error::Other(format!(
            "internal update server answered {status}"
        ))),
    }
}

/// The update to offer for `build`, if it is newer than `current` and well-formed.
pub(super) fn to_update_info(
    build: &InternalBuild,
    base: &str,
    current: &semver::Version,
) -> Option<UpdateInfo> {
    let version = parse_tag(&build.version)?;
    if &version <= current {
        return None;
    }
    let sha256 = build.sha256.trim().to_lowercase();
    if sha256.len() != 64 || !sha256.bytes().all(|b| b.is_ascii_hexdigit()) {
        log::warn!("internal build {version} has no valid sha256; ignored");
        return None;
    }
    let asset_url = if build.url.starts_with("https://") || build.url.starts_with("http://") {
        build.url.clone()
    } else {
        format!(
            "{}/{}",
            base.trim_end_matches('/'),
            build.url.trim_start_matches('/')
        )
    };
    Some(UpdateInfo {
        version,
        required: build.required,
        notes: build.notes.clone(),
        page_url: String::new(),
        asset_url,
        asset_size: build.size,
        sha256,
        patch_url: None,
        patch_size: 0,
        internal: true,
    })
}

/// The internal channel's answer: the internal build when it is newer than the stable one (or
/// the stable check failed), else the stable result. Internal failures only get logged.
pub(super) fn choose(
    internal: Result<(String, InternalReply)>,
    stable: Result<Option<UpdateInfo>>,
    current: &semver::Version,
) -> Result<Option<UpdateInfo>> {
    let internal = match internal {
        Ok((base, InternalReply::Build(build))) => to_update_info(&build, &base, current),
        Ok((_, InternalReply::Current)) => None,
        Ok((_, InternalReply::NotAllowed)) => {
            log::info!("internal updates aren't available to this account; checking stable");
            None
        }
        Err(e) => {
            log::info!("internal update check failed ({e}); checking stable");
            None
        }
    };
    match (internal, stable) {
        (Some(internal), Ok(Some(stable))) => Ok(Some(if stable.version > internal.version {
            stable
        } else {
            internal
        })),
        (Some(internal), Ok(None)) => Ok(Some(internal)),
        (Some(internal), Err(e)) => {
            log::info!("stable update check failed ({e}); offering the internal build");
            Ok(Some(internal))
        }
        (None, stable) => stable,
    }
}

#[derive(Debug, Serialize, Deserialize)]
struct SavedNotes {
    version: String,
    notes: String,
}

/// Keep an installed internal build's notes for the "what's new" popup after the restart (the
/// server answers 204 once the build runs).
pub(super) fn save_notes(dirs: &DataDirs, info: &UpdateInfo) {
    let path = dirs.cache().join("updates").join(NOTES_FILE);
    let saved = SavedNotes {
        version: info.version.to_string(),
        notes: info.notes.clone(),
    };
    if let Err(e) = save_json(&path, &saved) {
        log::warn!("couldn't keep the internal build's notes: {e}");
    }
}

/// The saved notes of internal build `version`, if any.
pub(super) fn saved_notes(dirs: &DataDirs, version: &str) -> Option<String> {
    let path = dirs.cache().join("updates").join(NOTES_FILE);
    let saved: SavedNotes = load_json(&path).ok().flatten()?;
    if saved.version != version {
        let _ = fs::remove_file(&path);
        return None;
    }
    Some(saved.notes)
}

#[cfg(test)]
mod tests {
    use super::*;

    const SHA: &str = "ABCDEF0123456789abcdef0123456789abcdef0123456789abcdef0123456789";

    fn v(s: &str) -> semver::Version {
        semver::Version::parse(s).unwrap()
    }

    fn build(version: &str) -> InternalBuild {
        InternalBuild {
            version: version.into(),
            sha256: SHA.into(),
            size: 42,
            notes: "### Fixed\n- a thing".into(),
            required: false,
            url: "/v1/internal/download/abc?sig=x".into(),
        }
    }

    fn stable(version: &str) -> UpdateInfo {
        UpdateInfo {
            version: v(version),
            required: false,
            notes: String::new(),
            page_url: "https://example/release".into(),
            asset_url: "https://example/asset".into(),
            asset_size: 1,
            sha256: SHA.to_lowercase(),
            patch_url: None,
            patch_size: 0,
            internal: false,
        }
    }

    #[test]
    fn int_versions_order_between_releases() {
        assert!(v("0.7.2-int.15") > v("0.7.1"));
        assert!(v("0.7.2-int.15") > v("0.7.2-int.14"));
        assert!(v("0.7.2-int.15") > v("0.7.2-int.9"));
        assert!(v("0.7.2-int.15") < v("0.7.2"));
        assert!(v("0.7.2-int.1") > v("0.7.2-beta.3"));
    }

    #[test]
    fn newer_build_becomes_an_update_with_server_notes_and_joined_url() {
        let info = to_update_info(
            &build("0.7.2-int.15"),
            "https://srv.example/",
            &v("0.7.2-int.14"),
        )
        .unwrap();
        assert_eq!(info.version, v("0.7.2-int.15"));
        assert_eq!(info.sha256, SHA.to_lowercase());
        assert_eq!(
            info.asset_url,
            "https://srv.example/v1/internal/download/abc?sig=x"
        );
        assert_eq!(info.notes, "### Fixed\n- a thing");
        assert!(info.internal);
        let mut absolute = build("0.7.2-int.15");
        absolute.url = "https://cdn.example/f?sig=1".into();
        let info = to_update_info(&absolute, "https://srv.example", &v("0.7.1")).unwrap();
        assert_eq!(info.asset_url, "https://cdn.example/f?sig=1");
    }

    #[test]
    fn same_or_older_build_or_bad_sha_is_no_update() {
        let base = "https://srv.example";
        assert!(to_update_info(&build("0.7.2-int.15"), base, &v("0.7.2-int.15")).is_none());
        assert!(to_update_info(&build("0.7.2-int.15"), base, &v("0.7.2")).is_none());
        let mut bad = build("0.7.2-int.16");
        bad.sha256 = "abc".into();
        assert!(to_update_info(&bad, base, &v("0.7.2-int.15")).is_none());
        bad.sha256 = "z".repeat(64);
        assert!(to_update_info(&bad, base, &v("0.7.2-int.15")).is_none());
    }

    #[test]
    fn not_allowed_or_failing_internal_check_falls_back_to_stable() {
        let current = v("0.7.1");
        for internal in [
            Ok(("b".to_owned(), InternalReply::NotAllowed)),
            Ok(("b".to_owned(), InternalReply::Current)),
            Err(Error::Auth("no session".into())),
            Err(Error::Other("connection refused".into())),
        ] {
            let chosen = choose(internal, Ok(Some(stable("0.7.2"))), &current).unwrap();
            assert_eq!(chosen.unwrap().version, v("0.7.2"));
        }
        let none = choose(
            Ok(("b".into(), InternalReply::NotAllowed)),
            Ok(None),
            &current,
        );
        assert!(none.unwrap().is_none());
        let failed = choose(
            Err(Error::Other("offline".into())),
            Err(Error::Other("offline too".into())),
            &current,
        );
        assert!(failed.is_err());
    }

    #[test]
    fn internal_build_wins_until_the_public_release_ships() {
        let current = v("0.7.1");
        let internal = || {
            Ok((
                "https://srv".to_owned(),
                InternalReply::Build(build("0.7.2-int.3")),
            ))
        };
        let chosen = choose(internal(), Ok(None), &current).unwrap().unwrap();
        assert_eq!(chosen.version, v("0.7.2-int.3"));
        let chosen = choose(internal(), Ok(Some(stable("0.7.1"))), &current);
        assert!(chosen.unwrap().unwrap().internal);
        let chosen = choose(
            internal(),
            Err(Error::Other("github down".into())),
            &current,
        );
        assert!(chosen.unwrap().unwrap().internal);
        let chosen = choose(internal(), Ok(Some(stable("0.7.2"))), &current)
            .unwrap()
            .unwrap();
        assert_eq!(chosen.version, v("0.7.2"));
        assert!(!chosen.internal);
    }

    #[test]
    fn reply_parses_the_documented_body() {
        let body = r#"{"version":"0.7.2-int.15","os":"windows","sha256":"ab","size":5,
            "notes":"n","required":true,"published":"2026-12-01T10:00:00Z",
            "url":"/dl?sig=1","url_expires":"2026-12-01T10:15:00Z"}"#;
        let b: InternalBuild = serde_json::from_str(body).unwrap();
        assert_eq!(b.version, "0.7.2-int.15");
        assert!(b.required);
        assert_eq!(b.url, "/dl?sig=1");
    }

    #[test]
    fn saved_notes_are_for_one_version() {
        let dir = tempfile::tempdir().unwrap();
        let dirs = DataDirs::new(dir.path());
        let info = to_update_info(&build("0.7.2-int.15"), "https://s", &v("0.7.1")).unwrap();
        save_notes(&dirs, &info);
        assert_eq!(
            saved_notes(&dirs, "0.7.2-int.15").as_deref(),
            Some("### Fixed\n- a thing")
        );
        assert!(saved_notes(&dirs, "0.7.2-int.16").is_none());
        assert!(saved_notes(&dirs, "0.7.2-int.15").is_none());
    }
}
