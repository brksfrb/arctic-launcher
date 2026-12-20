//! Fabric (meta.fabricmc.net v2, and Legacy Fabric's meta.legacyfabric.net
//! v2 for Minecraft older than 1.14) and Quilt (meta.quiltmc.org v3).
//!
//! Both publish ready-made launcher profiles, so installing is just
//! fetching (and caching) one JSON document; its Maven libraries are
//! downloaded later by `launch::install`.

use std::time::Instant;

use serde::Deserialize;
use serde_json::Value;

use super::util::{
    compare_versions, encode_segment, is_safe_id, load_saved_profile, parse_profile, save_profile,
};
use super::{LoaderKind, LoaderVersion};
use crate::net::{get_json, get_json_before};
use crate::storage::DataDirs;
use crate::versions::{VersionJson, merge};
use crate::{Error, Result};

const FABRIC_META: &str = "https://meta.fabricmc.net/v2";
const QUILT_META: &str = "https://meta.quiltmc.org/v3";
/// Fabric Loader on Minecraft 1.13.2 and older (same API as Fabric's).
const LEGACY_FABRIC_META: &str = "https://meta.legacyfabric.net/v2";

#[derive(Debug, Deserialize)]
struct GameEntry {
    version: String,
}

#[derive(Debug, Deserialize)]
struct LoaderEntry {
    loader: LoaderInfo,
}

#[derive(Debug, Deserialize)]
struct LoaderInfo {
    version: String,
    /// Fabric only; Quilt marks pre-releases in the version string.
    stable: Option<bool>,
}

/// Minecraft older than 1.14: Fabric comes from Legacy Fabric there.
pub fn is_legacy_fabric(game: &str) -> bool {
    game.starts_with("1.") && compare_versions(game, "1.14").is_lt()
}

/// (meta base URL, profile id prefix) for a loader on a Minecraft version.
fn meta(kind: LoaderKind, game: &str) -> (&'static str, &'static str) {
    match kind {
        LoaderKind::Quilt => (QUILT_META, "quilt-loader"),
        _ if is_legacy_fabric(game) => (LEGACY_FABRIC_META, "fabric-loader"),
        _ => (FABRIC_META, "fabric-loader"),
    }
}

pub fn game_versions(kind: LoaderKind) -> Result<Vec<String>> {
    let (base, _) = meta(kind, "");
    let entries: Vec<GameEntry> =
        get_json(&format!("{base}/versions/game")).map_err(|e| unreachable_meta(kind, &e))?;
    let mut versions: Vec<String> = entries.into_iter().map(|e| e.version).collect();
    if kind == LoaderKind::Fabric {
        // Plus the old releases Legacy Fabric covers (best effort).
        let legacy: Vec<GameEntry> =
            get_json(&format!("{LEGACY_FABRIC_META}/versions/game")).unwrap_or_default();
        for e in legacy {
            if is_legacy_fabric(&e.version) && !versions.contains(&e.version) {
                versions.push(e.version);
            }
        }
    }
    Ok(versions)
}

pub fn loader_versions(kind: LoaderKind, game_version: &str) -> Result<Vec<LoaderVersion>> {
    get_loader_versions(kind, game_version, get_json)
}

pub(crate) fn latest_fabric_before(game: &str, deadline: Instant) -> Result<Option<String>> {
    let versions = get_loader_versions(LoaderKind::Fabric, game, |url| {
        get_json_before(url, deadline)
    })?;
    Ok(versions
        .iter()
        .find(|v| v.stable)
        .or(versions.first())
        .map(|v| v.id.clone()))
}

fn get_loader_versions(
    kind: LoaderKind,
    game: &str,
    get: impl FnOnce(&str) -> Result<Vec<LoaderEntry>>,
) -> Result<Vec<LoaderVersion>> {
    let (base, _) = meta(kind, game);
    let url = format!("{base}/versions/loader/{}", encode_segment(game));
    Ok(to_loader_versions(
        get(&url).map_err(|e| unreachable_meta(kind, &e))?,
    ))
}

fn to_loader_versions(entries: Vec<LoaderEntry>) -> Vec<LoaderVersion> {
    let mut out: Vec<LoaderVersion> = entries
        .into_iter()
        .map(|e| LoaderVersion {
            stable: e
                .loader
                .stable
                .unwrap_or_else(|| !e.loader.version.contains('-')),
            id: e.loader.version,
        })
        .collect();
    // Quilt's per-game list is unordered; Fabric's is already newest first.
    out.sort_by(|a, b| compare_versions(&b.id, &a.id));
    out.dedup_by(|a, b| a.id == b.id);
    out
}

/// Fetch (or reuse) the profile and merge it onto `vanilla`.
pub fn install(
    dirs: &DataDirs,
    kind: LoaderKind,
    loader_version: &str,
    vanilla: &VersionJson,
) -> Result<VersionJson> {
    let (profile, raw) = profile(dirs, kind, loader_version, &vanilla.id, get_json)?;
    if let Some(raw) = raw {
        let id = save_profile(dirs, &raw)?;
        if id != profile_id_for(kind, loader_version, &vanilla.id) {
            log::debug!("{} profile id {id} differs from expected id", kind.label());
        }
    }
    Ok(merge(vanilla.clone(), profile))
}

/// Resolve the profile without Mojang metadata. The caller decides when to publish
/// newly fetched JSON so a background update can stage the libraries first.
pub(crate) fn profile(
    dirs: &DataDirs,
    kind: LoaderKind,
    loader_version: &str,
    game: &str,
    get: impl FnOnce(&str) -> Result<Value>,
) -> Result<(VersionJson, Option<Value>)> {
    let (base, _) = meta(kind, game);
    let expected_id = profile_id_for(kind, loader_version, game);
    if !is_safe_id(&expected_id) {
        return Err(Error::Other("invalid loader profile id".into()));
    }
    if let Some(profile) = load_saved_profile(dirs, &expected_id) {
        return Ok((profile, None));
    }
    let url = format!(
        "{base}/versions/loader/{}/{}/profile/json",
        encode_segment(game),
        encode_segment(loader_version)
    );
    let raw = get(&url).map_err(|e| {
        Error::Other(format!(
            "{} {loader_version} could not be installed for Minecraft {game} \
             (is this combination available?): {e}",
            kind.label()
        ))
    })?;
    Ok((parse_profile(&raw)?, Some(raw)))
}

pub(crate) fn profile_id_for(kind: LoaderKind, version: &str, game: &str) -> String {
    let (_, prefix) = meta(kind, game);
    format!("{prefix}-{version}-{game}")
}

fn unreachable_meta(kind: LoaderKind, e: &Error) -> Error {
    let text = e.to_string();
    // Windows 11001 / "no such host": this PC's DNS cannot find the site (often a provider block).
    let dns_hint = if text.contains("11001") || text.to_lowercase().contains("no such host") {
        " Your DNS cannot find the site, and the launcher's own lookups over HTTPS (Cloudflare, Google, Quad9) were blocked or did not answer: try the DNS servers 1.1.1.1 / 8.8.8.8 (Windows network settings), a VPN, or check that a firewall or security suite lets Arctic Launcher reach the internet."
    } else {
        ""
    };
    Error::Other(format!(
        "could not load the {} version list: {e}.{dns_hint}",
        kind.label()
    ))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn fabric_loader_list_keeps_stability_flag() {
        let json = r#"[
            {"loader":{"separator":".","build":5,"maven":"net.fabricmc:fabric-loader:0.19.5","version":"0.19.5","stable":true},
             "intermediary":{"maven":"net.fabricmc:intermediary:1.21.4","version":"1.21.4","stable":true}},
            {"loader":{"separator":".","build":4,"maven":"net.fabricmc:fabric-loader:0.19.4-beta.1","version":"0.19.4-beta.1","stable":false}},
            {"loader":{"version":"0.16.10","stable":false}}
        ]"#;
        let list = to_loader_versions(serde_json::from_str(json).unwrap());
        let ids: Vec<(&str, bool)> = list.iter().map(|v| (v.id.as_str(), v.stable)).collect();
        assert_eq!(
            ids,
            [
                ("0.19.5", true),
                ("0.19.4-beta.1", false),
                ("0.16.10", false)
            ]
        );
    }

    #[test]
    fn quilt_loader_list_is_sorted_and_prereleases_unstable() {
        let json = r#"[
            {"loader":{"maven":"org.quiltmc:quilt-loader:0.20.0-beta.9","version":"0.20.0-beta.9","build":9}},
            {"loader":{"version":"0.24.0"}},
            {"loader":{"version":"0.29.2"}},
            {"loader":{"version":"0.20.0-beta.10"}}
        ]"#;
        let list = to_loader_versions(serde_json::from_str(json).unwrap());
        let ids: Vec<(&str, bool)> = list.iter().map(|v| (v.id.as_str(), v.stable)).collect();
        assert_eq!(
            ids,
            [
                ("0.29.2", true),
                ("0.24.0", true),
                ("0.20.0-beta.10", false),
                ("0.20.0-beta.9", false)
            ]
        );
    }

    #[test]
    fn parses_game_list() {
        let list: Vec<GameEntry> = serde_json::from_str(
            r#"[{"version":"26.4-snapshot-1","stable":false},{"version":"26.3","stable":true}]"#,
        )
        .unwrap();
        assert_eq!(list[1].version, "26.3");
    }

    #[test]
    fn reuses_saved_profile_without_network() {
        let dir = tempfile::tempdir().unwrap();
        let dirs = DataDirs::new(dir.path());
        let raw = serde_json::json!({
            "id": "fabric-loader-0.16.10-1.21.4", "inheritsFrom": "1.21.4",
            "mainClass": "net.fabricmc.loader.impl.launch.knot.KnotClient",
            "libraries": [{"name": "net.fabricmc:fabric-loader:0.16.10", "url": "https://maven.fabricmc.net/"}]
        });
        save_profile(&dirs, &raw).unwrap();
        let vanilla: VersionJson = serde_json::from_str(
            r#"{"id":"1.21.4","type":"release","mainClass":"net.minecraft.client.main.Main"}"#,
        )
        .unwrap();
        let merged = install(&dirs, LoaderKind::Fabric, "0.16.10", &vanilla).unwrap();
        assert_eq!(merged.id, "fabric-loader-0.16.10-1.21.4");
        assert!(merged.main_class.ends_with("KnotClient"));
        assert_eq!(merged.kind, "release");
    }

    #[test]
    fn old_minecraft_uses_legacy_fabric() {
        assert!(is_legacy_fabric("1.7.10"));
        assert!(is_legacy_fabric("1.8.9"));
        assert!(is_legacy_fabric("1.12.2"));
        assert!(is_legacy_fabric("1.13.2"));
        assert!(!is_legacy_fabric("1.14"));
        assert!(!is_legacy_fabric("1.20.1"));
        assert!(!is_legacy_fabric("26.3"));
        assert_eq!(meta(LoaderKind::Fabric, "1.7.10").0, LEGACY_FABRIC_META);
        assert_eq!(meta(LoaderKind::Fabric, "1.8.9").0, LEGACY_FABRIC_META);
        assert_eq!(meta(LoaderKind::Fabric, "1.21.4").0, FABRIC_META);
    }

    #[test]
    fn cached_legacy_profiles_keep_each_games_assets_and_intermediary() {
        let dir = tempfile::tempdir().unwrap();
        let dirs = DataDirs::new(dir.path());
        for game in ["1.7.3", "1.5.2", "1.4.7", "1.6.4"] {
            save_profile(
                &dirs,
                &serde_json::json!({
                    "id": format!("fabric-loader-0.20.1-{game}"),
                    "inheritsFrom": game,
                    "mainClass": "net.fabricmc.loader.impl.launch.knot.KnotClient",
                    "libraries": [{"name": format!("net.legacyfabric:intermediary:{game}")}]
                }),
            )
            .unwrap();
        }
        for (game, assets) in [
            ("1.7.3", "1.7.3"),
            ("1.5.2", "pre-1.6"),
            ("1.4.7", "pre-1.6"),
            ("1.6.4", "legacy"),
        ] {
            let vanilla: VersionJson = serde_json::from_value(serde_json::json!({
                "id": game, "mainClass": "net.minecraft.client.Minecraft",
                "assets": assets,
                "assetIndex": {"id": assets, "url": "https://example.invalid/index.json", "sha1": "hash", "size": 1}
            }))
            .unwrap();
            let merged = install(&dirs, LoaderKind::Fabric, "0.20.1", &vanilla).unwrap();
            assert_eq!(merged.id, format!("fabric-loader-0.20.1-{game}"));
            assert_eq!(merged.assets.as_deref(), Some(assets));
            assert_eq!(merged.asset_index.unwrap().id, assets);
            assert_eq!(
                merged.libraries[0].name,
                format!("net.legacyfabric:intermediary:{game}")
            );
        }
    }
}
