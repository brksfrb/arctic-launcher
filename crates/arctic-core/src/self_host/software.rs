//! Where server jars come from: PaperMC, Purpur, Fabric and Mojang.

use std::collections::{BTreeMap, HashSet};
use std::path::{Path, PathBuf};

use serde::Deserialize;
use sha2::{Digest, Sha256};

use super::config::{ServerConfig, Software, valid_version};
use super::jvm;
use crate::error::IoContext;
use crate::loaders::{self, LoaderKind};
use crate::net::{DownloadJob, download_all, get_json};
use crate::storage::DataDirs;
use crate::versions::{VersionManifest, load_version};
use crate::{Error, Progress, ProgressInfo, Result, java};

const PAPER: &str = "https://fill.papermc.io/v3/projects/paper";
const PURPUR: &str = "https://api.purpurmc.org/v2/purpur";
const FABRIC: &str = "https://meta.fabricmc.net/v2/versions";
const MOJANG_OBJECTS: &str = "https://launcher.mojang.com/v1/objects";
/// The day of 1.2.5, the first version whose server Mojang still offers.
const FIRST_SERVER: &str = "2012-03-29";
pub(super) const JAR: &str = "server.jar";
/// Java for versions that don't say which they need.
const OLD_JAVA: u32 = 8;

#[derive(Deserialize)]
struct PaperProject {
    versions: BTreeMap<String, Vec<String>>,
}

#[derive(Deserialize)]
struct PaperBuild {
    id: u64,
    #[serde(default)]
    channel: String,
    downloads: BTreeMap<String, PaperDownload>,
}

#[derive(Deserialize)]
struct PaperDownload {
    url: String,
    size: u64,
    checksums: PaperChecksums,
}

#[derive(Deserialize)]
struct PaperChecksums {
    sha256: String,
}

#[derive(Deserialize)]
struct PurpurProject {
    versions: Vec<String>,
}

#[derive(Deserialize)]
struct PurpurBuild {
    build: String,
    md5: String,
}

#[derive(Deserialize)]
struct FabricInstaller {
    version: String,
    #[serde(default)]
    stable: bool,
}

/// Minecraft releases `software` has a server for, newest first.
pub fn versions(dirs: &DataDirs, software: Software) -> Result<Vec<String>> {
    let manifest = VersionManifest::fetch(dirs)?;
    let supported: Option<HashSet<String>> = match software {
        Software::Vanilla => None,
        Software::Paper => Some(
            get_json::<PaperProject>(PAPER)?
                .versions
                .into_values()
                .flatten()
                .collect(),
        ),
        Software::Purpur => Some(
            get_json::<PurpurProject>(PURPUR)?
                .versions
                .into_iter()
                .collect(),
        ),
        Software::Fabric => Some(
            loaders::game_versions(LoaderKind::Fabric)?
                .into_iter()
                // The server launcher is Fabric's own; Legacy Fabric has none.
                .filter(|v| !loaders::is_legacy_fabric(v))
                .collect(),
        ),
    };
    Ok(offered(&manifest, supported.as_ref()))
}

fn offered(manifest: &VersionManifest, supported: Option<&HashSet<String>>) -> Vec<String> {
    manifest
        .releases()
        .filter(|v| match supported {
            Some(set) => set.contains(&v.id),
            None => v.release_time.as_str() >= FIRST_SERVER,
        })
        .map(|v| v.id.clone())
        .collect()
}

/// A jar to download and how to know it arrived whole.
struct Source {
    build: String,
    url: String,
    size: Option<u64>,
    check: Check,
}

enum Check {
    Sha1(String),
    Md5(String),
    Sha256(String),
    /// Fabric publishes no hash for the jar it puts together: it has to be a readable jar.
    Jar,
}

/// The newest stable build, or the newest one when a version has none yet.
fn pick_paper(builds: Vec<PaperBuild>) -> Option<Source> {
    let stable = builds
        .iter()
        .position(|b| b.channel.eq_ignore_ascii_case("stable") || b.channel == "RECOMMENDED");
    let mut build = builds.into_iter().nth(stable.unwrap_or(0))?;
    let download = build.downloads.remove("server:default")?;
    Some(Source {
        build: build.id.to_string(),
        url: download.url,
        size: Some(download.size),
        check: Check::Sha256(download.checksums.sha256),
    })
}

fn find(dirs: &DataDirs, software: Software, version: &str) -> Result<Source> {
    let missing = || {
        Error::Other(format!(
            "{} has no server for Minecraft {version}.",
            software.label()
        ))
    };
    if !valid_version(version) {
        return Err(missing());
    }
    match software {
        Software::Paper => {
            let builds: Vec<PaperBuild> = get_json(&format!("{PAPER}/versions/{version}/builds"))?;
            pick_paper(builds).ok_or_else(missing)
        }
        Software::Purpur => {
            let latest: PurpurBuild = get_json(&format!("{PURPUR}/{version}/latest"))?;
            Ok(Source {
                url: format!("{PURPUR}/{version}/{}/download", latest.build),
                build: latest.build,
                size: None,
                check: Check::Md5(latest.md5),
            })
        }
        Software::Fabric => {
            let loader = loaders::default_loader_version(LoaderKind::Fabric, version)?;
            let installers: Vec<FabricInstaller> = get_json(&format!("{FABRIC}/installer"))?;
            let installer = installers
                .iter()
                .find(|i| i.stable)
                .or(installers.first())
                .ok_or_else(missing)?;
            Ok(Source {
                url: format!(
                    "{FABRIC}/loader/{version}/{loader}/{}/server/jar",
                    installer.version
                ),
                build: loader,
                size: None,
                check: Check::Jar,
            })
        }
        Software::Vanilla => {
            let manifest = VersionManifest::fetch(dirs)?;
            let entry = manifest.find(version).ok_or_else(missing)?;
            let json = load_version(dirs, entry, &|_| {})?;
            let server = json.downloads.and_then(|d| d.server).ok_or_else(missing)?;
            Ok(Source {
                build: version.to_owned(),
                url: server.url,
                size: Some(server.size),
                check: Check::Sha1(server.sha1),
            })
        }
    }
}

/// Download the server jar into `dir`. Returns the build that is now there.
pub(super) fn install(
    dirs: &DataDirs,
    config: &ServerConfig,
    dir: &Path,
    progress: Progress,
) -> Result<String> {
    progress(ProgressInfo::stage("Looking up the server version"));
    let source = find(dirs, config.software, &config.mc_version)?;
    std::fs::create_dir_all(dir).at(dir)?;
    let part = dir.join("server.jar.download");
    let _ = std::fs::remove_file(&part);
    let (sha1, md5) = match &source.check {
        Check::Sha1(sha1) => (Some(sha1.clone()), None),
        Check::Md5(md5) => (None, Some(md5.clone())),
        Check::Sha256(_) | Check::Jar => (None, None),
    };
    let job = DownloadJob {
        url: source.url,
        dest: part.clone(),
        sha1,
        md5,
        size: source.size,
        lzma: None,
    };
    let result = download_all("Downloading the server", vec![job], progress)
        .and_then(|()| verify(&part, &source.check))
        .and_then(|()| {
            let jar = dir.join(JAR);
            std::fs::rename(&part, &jar).at(&jar)
        });
    if result.is_err() {
        let _ = std::fs::remove_file(&part);
    }
    result.map(|()| source.build)
}

fn verify(file: &Path, check: &Check) -> Result<()> {
    match check {
        Check::Sha1(_) | Check::Md5(_) => Ok(()),
        Check::Sha256(want) => {
            let mut hash = Sha256::new();
            let mut from = std::fs::File::open(file).at(file)?;
            let mut buffer = vec![0; 128 * 1024];
            loop {
                let n = std::io::Read::read(&mut from, &mut buffer).at(file)?;
                if n == 0 {
                    break;
                }
                hash.update(&buffer[..n]);
            }
            if hex::encode(hash.finalize()).eq_ignore_ascii_case(want) {
                Ok(())
            } else {
                Err(Error::Checksum(JAR.into()))
            }
        }
        Check::Jar => super::addons::check_jar(file),
    }
}

/// The Java the Minecraft version asks for, installed when it isn't: its `java` and major version.
pub(super) fn ensure_java(
    dirs: &DataDirs,
    version: &str,
    progress: Progress,
) -> Result<(PathBuf, u32)> {
    let manifest = VersionManifest::fetch_for_launch(dirs)?;
    let entry = manifest
        .find(version)
        .ok_or_else(|| Error::Other(format!("Minecraft {version} is unknown to Mojang.")))?;
    let json = load_version(dirs, entry, progress)?;
    let major = json
        .java_version
        .as_ref()
        .map_or(OLD_JAVA, |j| j.major_version);
    let java = java::ensure_runtime(dirs, java::component_for(&json), progress)?;
    // `javaw` has no console; a server is driven through its console.
    let console = java.with_file_name("java.exe");
    Ok((
        if cfg!(windows) && console.is_file() {
            console
        } else {
            java
        },
        major,
    ))
}

/// Mojang's logging configuration in `dir`, for the old server jars that need it.
pub(super) fn ensure_log4j(config: &ServerConfig, dir: &Path) -> Result<Option<&'static str>> {
    let Some((name, sha1)) = jvm::log4j_config(config.software, &config.mc_version) else {
        return Ok(None);
    };
    let dest = dir.join(name);
    if !crate::net::sha1_file(&dest).is_ok_and(|have| have == sha1) {
        let _ = std::fs::remove_file(&dest);
        let job = DownloadJob {
            url: format!("{MOJANG_OBJECTS}/{sha1}/{name}"),
            dest,
            sha1: Some(sha1.to_owned()),
            md5: None,
            size: None,
            lzma: None,
        };
        download_all("Downloading the server", vec![job], &|_| {})?;
    }
    Ok(Some(name))
}

#[cfg(test)]
mod tests {
    use super::*;

    fn build(id: u64, channel: &str) -> PaperBuild {
        serde_json::from_value(serde_json::json!({
            "id": id, "time": "t", "channel": channel, "commits": [],
            "downloads": { "server:default": {
                "name": "paper.jar", "size": 3, "url": format!("https://x/{id}"),
                "checksums": { "sha256": "ab" }
            }}
        }))
        .unwrap()
    }

    #[test]
    fn paper_prefers_the_newest_stable_build() {
        let pick = |b| pick_paper(b).unwrap().build;
        assert_eq!(
            pick(vec![
                build(3, "ALPHA"),
                build(2, "STABLE"),
                build(1, "STABLE")
            ]),
            "2"
        );
        assert_eq!(pick(vec![build(9, "BETA"), build(8, "ALPHA")]), "9");
        assert!(pick_paper(Vec::new()).is_none());
    }

    #[test]
    fn versions_keep_mojangs_order_and_drop_prereleases() {
        let manifest: VersionManifest = serde_json::from_value(serde_json::json!({
            "latest": {"release": "1.21.10", "snapshot": "x"},
            "versions": [
                {"id": "25w01a", "type": "snapshot", "url": "", "releaseTime": "2025-01-01", "sha1": ""},
                {"id": "1.21.10", "type": "release", "url": "", "releaseTime": "2024-01-02", "sha1": ""},
                {"id": "1.21.9", "type": "release", "url": "", "releaseTime": "2024-01-01", "sha1": ""},
                {"id": "1.0", "type": "release", "url": "", "releaseTime": "2011-11-17T22:00:00+00:00", "sha1": ""}
            ]
        }))
        .unwrap();
        let some: HashSet<String> = ["1.21.9", "1.21.10", "25w01a", "1.21.10-rc1"]
            .map(String::from)
            .into();
        assert_eq!(offered(&manifest, Some(&some)), ["1.21.10", "1.21.9"]);
        assert_eq!(offered(&manifest, None), ["1.21.10", "1.21.9"]);
    }

    #[test]
    fn a_damaged_download_is_refused() {
        let dir = tempfile::tempdir().unwrap();
        let file = dir.path().join("a");
        std::fs::write(&file, b"abc").unwrap();
        let sha = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad";
        assert!(verify(&file, &Check::Sha256(sha.to_uppercase())).is_ok());
        assert!(verify(&file, &Check::Sha256("00".into())).is_err());
        assert!(verify(&file, &Check::Jar).is_err());
    }
}
