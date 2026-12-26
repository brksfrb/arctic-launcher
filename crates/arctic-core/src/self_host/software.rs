//! Where server jars come from: PaperMC, Purpur, Fabric and Mojang.

use std::collections::{BTreeMap, HashSet};
use std::path::{Path, PathBuf};
use std::sync::{Arc, Mutex};

use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};

use super::config::{ServerConfig, Software, valid_version};
use super::jvm;
use super::server::lock;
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
/// How long a kept jar is used without asking for a newer build.
const RECHECK_SECS: u64 = 24 * 60 * 60;
const DOWNLOADING: &str = "Downloading server jar";
pub(super) const PREPARING: &str = "Preparing files";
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

/// What the host says a download's size is, to show how far it is. Purpur's API doesn't tell.
fn size_of(url: &str) -> Option<u64> {
    let answer = crate::net::agent()
        .head(url)
        .header("Accept-Encoding", "identity")
        .call()
        .ok()?;
    let size = answer.headers().get("content-length")?;
    size.to_str().ok()?.parse().ok().filter(|n| *n > 0)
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
            let url = format!("{PURPUR}/{version}/{}/download", latest.build);
            Ok(Source {
                size: size_of(&url),
                url,
                build: latest.build,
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

/// The kept jar of one software and version: `<data>/cache/server-jars/paper-1.21.8.jar`, and next
/// to it what is known about it.
struct JarCache {
    jar: PathBuf,
    note: PathBuf,
}

#[derive(Clone, Serialize, Deserialize)]
struct Kept {
    build: String,
    sha256: String,
    /// Unix seconds of the last look for a newer build.
    checked_at: u64,
}

impl JarCache {
    fn new(dirs: &DataDirs, software: Software, version: &str) -> Result<Self> {
        if !valid_version(version) {
            return Err(Error::Other("Pick a Minecraft version.".into()));
        }
        let folder = dirs.cache().join("server-jars");
        std::fs::create_dir_all(&folder).at(&folder)?;
        let name = format!("{}-{version}", software.id());
        Ok(Self {
            jar: folder.join(format!("{name}.jar")),
            note: folder.join(format!("{name}.json")),
        })
    }

    fn kept(&self) -> Option<Kept> {
        let note = std::fs::read(&self.note).ok()?;
        let kept = serde_json::from_slice(&note).ok()?;
        self.jar.is_file().then_some(kept)
    }

    fn write_note(&self, kept: &Kept) -> Result<()> {
        crate::storage::write_atomic(&self.note, &serde_json::to_vec(kept)?)
    }

    /// Put the kept jar into `dir`, checked on the way.
    fn copy_to(&self, kept: &Kept, dir: &Path) -> Result<()> {
        let part = dir.join("server.jar.download");
        let copied = copy_hashed(&self.jar, &part).and_then(|sha256| {
            if sha256 != kept.sha256 {
                return Err(Error::Checksum(JAR.into()));
            }
            let jar = dir.join(JAR);
            std::fs::rename(&part, &jar).at(&jar)
        });
        if copied.is_err() {
            let _ = std::fs::remove_file(&part);
        }
        copied
    }

    fn forget(&self) {
        let _ = std::fs::remove_file(&self.note);
        let _ = std::fs::remove_file(&self.jar);
    }
}

/// One job at a time for each kept jar: a second server made meanwhile waits and then copies.
fn lock_for(jar: &Path) -> Arc<Mutex<()>> {
    static LOCKS: Mutex<BTreeMap<PathBuf, Arc<Mutex<()>>>> = Mutex::new(BTreeMap::new());
    Arc::clone(lock(&LOCKS).entry(jar.to_owned()).or_default())
}

/// Put the server jar into `dir`, from the kept ones when possible. Returns the build that is now
/// there.
pub(super) fn install(
    dirs: &DataDirs,
    config: &ServerConfig,
    dir: &Path,
    progress: Progress,
) -> Result<String> {
    let cache = JarCache::new(dirs, config.software, &config.mc_version)?;
    install_from(
        &cache,
        dir,
        progress,
        crate::auth::now_secs(),
        &|| find(dirs, config.software, &config.mc_version),
        &|source, to| download(source, to, progress),
    )
}

fn install_from(
    cache: &JarCache,
    dir: &Path,
    progress: Progress,
    now: u64,
    find: &dyn Fn() -> Result<Source>,
    download: &dyn Fn(&Source, &Path) -> Result<()>,
) -> Result<String> {
    std::fs::create_dir_all(dir).at(dir)?;
    let one = lock_for(&cache.jar);
    let _one = lock(&one);
    let kept = cache.kept();
    if let Some(kept) = &kept
        && now.saturating_sub(kept.checked_at) < RECHECK_SECS
    {
        progress(ProgressInfo::stage(PREPARING));
        match cache.copy_to(kept, dir) {
            Ok(()) => return Ok(kept.build.clone()),
            Err(e) => {
                log::warn!("kept server jar {}: {e}", cache.jar.display());
                cache.forget();
            }
        }
    }
    let newest = || -> Result<Kept> {
        progress(ProgressInfo::stage("Looking up the server version"));
        let source = find()?;
        // Looked at again: the jar may just have been found damaged.
        let kept = match cache.kept().filter(|k| k.build == source.build) {
            Some(kept) => Kept {
                checked_at: now,
                ..kept
            },
            None => {
                let part = cache.jar.with_extension("jar.download");
                let _ = std::fs::remove_file(&part);
                let done = download(&source, &part).and_then(|()| {
                    let sha256 = sha256_file(&part)?;
                    // Without its note a jar counts as not there: never a new jar with an old note.
                    let _ = std::fs::remove_file(&cache.note);
                    std::fs::rename(&part, &cache.jar).at(&cache.jar)?;
                    Ok(sha256)
                });
                if done.is_err() {
                    let _ = std::fs::remove_file(&part);
                }
                Kept {
                    build: source.build,
                    sha256: done?,
                    checked_at: now,
                }
            }
        };
        cache.write_note(&kept)?;
        Ok(kept)
    };
    let kept = newest().or_else(|e| match cache.kept() {
        // Not the newest build, but one that works.
        Some(kept) => {
            log::warn!("server jar: using the kept build {}: {e}", kept.build);
            Ok(kept)
        }
        None => Err(e),
    })?;
    progress(ProgressInfo::stage(PREPARING));
    cache.copy_to(&kept, dir).inspect_err(|_| cache.forget())?;
    Ok(kept.build)
}

fn download(source: &Source, to: &Path, progress: Progress) -> Result<()> {
    let (sha1, md5) = match &source.check {
        Check::Sha1(sha1) => (Some(sha1.clone()), None),
        Check::Md5(md5) => (None, Some(md5.clone())),
        Check::Sha256(_) | Check::Jar => (None, None),
    };
    let job = DownloadJob {
        url: source.url.clone(),
        dest: to.to_owned(),
        sha1,
        md5,
        size: source.size,
        lzma: None,
    };
    download_all(DOWNLOADING, vec![job], progress)?;
    verify(to, &source.check)
}

/// Read `from` to its end, handing every piece to `each`. Returns its SHA-256.
fn hash_through(from: &Path, mut each: impl FnMut(&[u8]) -> Result<()>) -> Result<String> {
    let mut hash = Sha256::new();
    let mut file = std::fs::File::open(from).at(from)?;
    let mut buffer = vec![0; 256 * 1024];
    loop {
        let n = std::io::Read::read(&mut file, &mut buffer).at(from)?;
        if n == 0 {
            return Ok(hex::encode(hash.finalize()));
        }
        hash.update(&buffer[..n]);
        each(&buffer[..n])?;
    }
}

fn sha256_file(file: &Path) -> Result<String> {
    hash_through(file, |_| Ok(()))
}

fn copy_hashed(from: &Path, to: &Path) -> Result<String> {
    use std::io::Write as _;
    let mut out = std::fs::File::create(to).at(to)?;
    let hash = hash_through(from, |bytes| out.write_all(bytes).at(to))?;
    out.sync_all().at(to)?;
    Ok(hash)
}

fn verify(file: &Path, check: &Check) -> Result<()> {
    match check {
        Check::Sha1(_) | Check::Md5(_) => Ok(()),
        Check::Sha256(want) => {
            if sha256_file(file)?.eq_ignore_ascii_case(want) {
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
    progress(ProgressInfo::stage("Checking Java runtime"));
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
        download_all(DOWNLOADING, vec![job], &|_| {})?;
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

    /// A place that has `build` and counts what is asked of it.
    struct Shop {
        build: std::cell::Cell<&'static str>,
        up: std::cell::Cell<bool>,
        asked: std::cell::Cell<u32>,
        downloads: std::cell::Cell<u32>,
    }

    impl Shop {
        fn new() -> Self {
            Self {
                build: std::cell::Cell::new("1"),
                up: std::cell::Cell::new(true),
                asked: Default::default(),
                downloads: Default::default(),
            }
        }

        fn install(&self, cache: &JarCache, dir: &Path, now: u64) -> Result<String> {
            let find = || {
                self.asked.set(self.asked.get() + 1);
                if !self.up.get() {
                    return Err(Error::Other("offline".into()));
                }
                Ok(Source {
                    build: self.build.get().into(),
                    url: String::new(),
                    size: None,
                    check: Check::Jar,
                })
            };
            let download = |source: &Source, to: &Path| {
                self.downloads.set(self.downloads.get() + 1);
                std::fs::write(to, format!("jar {}", source.build)).at(to)
            };
            install_from(cache, dir, &|_| {}, now, &find, &download)
        }

        fn counts(&self) -> (u32, u32) {
            (self.asked.get(), self.downloads.get())
        }
    }

    #[test]
    fn a_second_server_of_the_same_version_downloads_nothing() {
        let tmp = tempfile::tempdir().unwrap();
        let dirs = DataDirs::new(tmp.path());
        let shop = Shop::new();
        let cache = JarCache::new(&dirs, Software::Paper, "1.21.8").unwrap();
        assert_eq!(
            cache.jar,
            tmp.path().join("cache/server-jars/paper-1.21.8.jar")
        );
        let jar = |dir: &str| std::fs::read_to_string(tmp.path().join(dir).join(JAR)).unwrap();
        let day = RECHECK_SECS;
        for dir in ["a", "b"] {
            shop.install(&cache, &tmp.path().join(dir), day).unwrap();
            assert_eq!(jar(dir), "jar 1");
        }
        assert_eq!(shop.counts(), (1, 1));
        // Later the newest build is asked for, and only downloaded when it is another one.
        shop.install(&cache, &tmp.path().join("c"), 2 * day)
            .unwrap();
        assert_eq!(shop.counts(), (2, 1));
        shop.build.set("2");
        let built = shop.install(&cache, &tmp.path().join("d"), 3 * day);
        assert_eq!((built.unwrap().as_str(), jar("d").as_str()), ("2", "jar 2"));
        assert_eq!((shop.counts(), jar("a").as_str()), ((3, 2), "jar 1"));
        // Another software or version has a jar of its own.
        let other = JarCache::new(&dirs, Software::Purpur, "1.21.8").unwrap();
        shop.install(&other, &tmp.path().join("e"), 3 * day)
            .unwrap();
        assert_eq!(shop.counts(), (4, 3));
        assert!(JarCache::new(&dirs, Software::Paper, "../../x").is_err());
    }

    #[test]
    fn a_damaged_kept_jar_is_replaced_and_an_old_one_helps_offline() {
        let tmp = tempfile::tempdir().unwrap();
        let shop = Shop::new();
        let cache = JarCache::new(&DataDirs::new(tmp.path()), Software::Fabric, "1.21.8").unwrap();
        let dir = tmp.path().join("a");
        shop.install(&cache, &dir, 1).unwrap();
        std::fs::write(&cache.jar, "damaged").unwrap();
        shop.install(&cache, &dir, 1).unwrap();
        assert_eq!(shop.counts(), (2, 2));
        assert_eq!(std::fs::read_to_string(dir.join(JAR)).unwrap(), "jar 1");
        shop.up.set(false);
        let late = 5 * RECHECK_SECS;
        assert_eq!(shop.install(&cache, &dir, late).unwrap(), "1");
        cache.forget();
        assert!(shop.install(&cache, &dir, late).is_err());
        // Nothing half-done stays.
        assert_eq!(std::fs::read_dir(&dir).unwrap().count(), 1);
    }
}
