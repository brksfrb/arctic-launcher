//! Resolving and downloading everything a version needs: client jar,
//! libraries, natives, assets and the logging config.

use std::collections::{HashMap, HashSet};
use std::fs;
use std::path::{Path, PathBuf};

use crate::error::IoContext;
use crate::net::{DownloadJob, download_all};
use crate::storage::{DataDirs, load_json};
use crate::versions::model::{Artifact, AssetIndex};
use crate::versions::{Library, RuleEnv, VersionJson, maven_path, rules_allow};
use crate::{Error, Result};

const RESOURCES_URL: &str = "https://resources.download.minecraft.net";

/// A legacy natives jar to unpack into the natives directory.
#[derive(Debug, Clone)]
pub struct NativeJar {
    pub path: PathBuf,
    pub exclude: Vec<String>,
}

#[derive(Debug, Default)]
pub struct Libraries {
    pub classpath: Vec<PathBuf>,
    pub natives: Vec<NativeJar>,
    pub jobs: Vec<DownloadJob>,
    /// Small loader dependencies checked even without a previous crash report.
    pub bootstrap: Vec<DownloadJob>,
    /// Downloadable library that supplies the profile's Java entry point, and its class entry.
    pub main_class: Option<(PathBuf, String)>,
}

/// Work out which library files apply on this platform.
pub fn resolve_libraries(dirs: &DataDirs, version: &VersionJson, env: &RuleEnv) -> Libraries {
    let mut out = Libraries::default();
    let mut seen = HashSet::new();
    // Legacy Minecraft versions (e.g. 1.5.2) include shaded `org.ow2.asm:asm-all:4.1`, while
    // Fabric Loader supplies modular `org.ow2.asm:asm:9.x`. Putting both on the classpath makes
    // Fabric refuse to start with "duplicate ASM classes found on classpath" (crash #1344).
    let has_modular_asm = version
        .libraries
        .iter()
        .filter(|l| rules_allow(l.rules.as_deref(), env))
        .any(|l| l.name.starts_with("org.ow2.asm:asm:"));
    for lib in version
        .libraries
        .iter()
        .filter(|l| rules_allow(l.rules.as_deref(), env))
        .filter(|l| !(has_modular_asm && l.name.starts_with("org.ow2.asm:asm-all:")))
    {
        if let Some(artifact) = main_artifact(lib)
            && let Some(job) = library_job(dirs, lib, &artifact, None)
            && seen.insert(job.dest.clone())
        {
            out.classpath.push(job.dest.clone());
            // Locally generated files (no URL) are on the classpath only.
            if !job.url.is_empty() {
                let entrypoint = supplies_main_class(&lib.name, &version.main_class);
                if entrypoint {
                    out.main_class = Some((
                        job.dest.clone(),
                        format!("{}.class", version.main_class.replace('.', "/")),
                    ));
                }
                if entrypoint
                    || (job.sha1.is_some()
                        && [
                            "net.fabricmc:",
                            "net.legacyfabric:",
                            "org.quiltmc:",
                            "org.ow2.asm:",
                            "org.spongepowered:",
                        ]
                        .iter()
                        .any(|prefix| lib.name.starts_with(prefix)))
                {
                    out.bootstrap.push(job.clone());
                }
                out.jobs.push(job);
            }
        }
        if let Some(classifier) = native_classifier(lib, env)
            && let Some(artifact) = native_artifact(lib, &classifier)
            && let Some(job) = library_job(dirs, lib, &artifact, Some(&classifier))
            && seen.insert(job.dest.clone())
        {
            out.natives.push(NativeJar {
                path: job.dest.clone(),
                exclude: lib.extract.clone().unwrap_or_default().exclude,
            });
            out.jobs.push(job);
        }
    }
    out
}

/// Identify the entry-point artifact without opening every jar on the classpath.
fn supplies_main_class(library: &str, main_class: &str) -> bool {
    [
        ("net.fabricmc:fabric-loader:", "net.fabricmc.loader."),
        ("net.legacyfabric:fabric-loader:", "net.fabricmc.loader."),
        ("org.quiltmc:quilt-loader:", "org.quiltmc.loader."),
        ("cpw.mods:bootstraplauncher:", "cpw.mods.bootstraplauncher."),
        ("cpw.mods:modlauncher:", "cpw.mods.modlauncher."),
        ("net.neoforged:modlauncher:", "cpw.mods.modlauncher."),
        (
            "net.minecraft:launchwrapper:",
            "net.minecraft.launchwrapper.",
        ),
    ]
    .iter()
    .any(|(artifact, package)| library.starts_with(artifact) && main_class.starts_with(package))
}

/// Read only the ZIP directory and the main class, including its CRC, not the entire loader.
pub(super) fn jar_has_main_class(path: &Path, entry: &str) -> bool {
    let Ok(file) = fs::File::open(path) else {
        return false;
    };
    let Ok(mut jar) = zip::ZipArchive::new(file) else {
        return false;
    };
    let Ok(mut class) = jar.by_name(entry) else {
        return false;
    };
    class.is_file() && class.size() > 0 && std::io::copy(&mut class, &mut std::io::sink()).is_ok()
}

/// Also reject an invalid replacement from a Maven server that supplies no checksum.
pub(super) fn verify_main_class(main_class: Option<&(PathBuf, String)>) -> Result<()> {
    if let Some((path, entry)) = main_class
        && !jar_has_main_class(path, entry)
    {
        fs::remove_file(path).at(path)?;
        return Err(Error::Other(format!(
            "The loader jar {} does not contain a readable {entry}. Arctic will download it again on the next Play.",
            path.display()
        )));
    }
    Ok(())
}

/// Asked for after a crash that points at a damaged game file (see `crash::Diagnosis::repair`).
const REPAIR_MARK: &str = "repair-libraries";

/// Check every library by its checksum on the next start (not just its size).
pub fn request_repair(dirs: &DataDirs) {
    let mark = dirs.cache().join(REPAIR_MARK);
    if let Some(parent) = mark.parent() {
        let _ = std::fs::create_dir_all(parent);
    }
    if let Err(e) = std::fs::write(&mark, uuid::Uuid::new_v4().to_string()) {
        log::warn!("couldn't ask for a library check: {e}");
    }
}

/// One preparation's repair request, shared by the vanilla and loader installation passes.
/// It is acknowledged only after both passes finish successfully. Dropping it on an error
/// leaves the request on disk for the next attempt.
pub(super) struct LibraryRepair {
    mark: PathBuf,
    request: Option<Vec<u8>>,
    /// Where the checksums taken at earlier starts are kept ([`Checked`]).
    checked: PathBuf,
}

/// Checksums of the loader's small libraries as they were found at an earlier start, by path:
/// a file with the same size and modification time is not read and hashed again at every
/// start. A repair asked for after a crash reads everything, and starts this record afresh.
#[derive(Default, serde::Serialize, serde::Deserialize)]
struct Checked {
    files: std::collections::BTreeMap<String, CheckedFile>,
}

#[derive(PartialEq, Eq, serde::Serialize, serde::Deserialize)]
struct CheckedFile {
    size: u64,
    /// Modification time, nanoseconds since 1970.
    modified: String,
    sha1: String,
}

impl CheckedFile {
    fn of(meta: &fs::Metadata, sha1: &str) -> Option<Self> {
        let modified = meta
            .modified()
            .ok()?
            .duration_since(std::time::UNIX_EPOCH)
            .ok()?;
        Some(Self {
            size: meta.len(),
            modified: modified.as_nanos().to_string(),
            sha1: sha1.to_ascii_lowercase(),
        })
    }
}

impl LibraryRepair {
    pub(super) fn new(dirs: &DataDirs) -> Result<Self> {
        let mark = dirs.cache().join(REPAIR_MARK);
        let request = match fs::read(&mark) {
            Ok(bytes) => Some(bytes),
            Err(e) if e.kind() == std::io::ErrorKind::NotFound => None,
            Err(e) => return Err(Error::io(&mark, e)),
        };
        let checked = dirs.cache().join("library-checksums.json");
        Ok(Self {
            mark,
            request,
            checked,
        })
    }

    pub(super) fn check(
        &self,
        jobs: &[DownloadJob],
        bootstrap: &[DownloadJob],
        main_class: Option<&(PathBuf, String)>,
    ) -> Result<()> {
        // Older launchers sometimes failed to request repair. Always check the small loader
        // dependencies, especially Mixin, so the next Play can recover without another crash.
        let selected = if self.request.is_some() {
            jobs
        } else {
            bootstrap
        };
        let (mut checked, mut replaced, mut unchanged) = (0, 0, 0);
        let mut known = if self.request.is_some() {
            // After a crash nothing is taken on trust.
            crate::net::jar_checks::forget();
            let _ = fs::remove_file(&self.checked);
            None
        } else {
            Some(
                load_json::<Checked>(&self.checked)
                    .ok()
                    .flatten()
                    .unwrap_or_default(),
            )
        };
        let mut learned = false;
        for job in selected {
            if job.url.is_empty() {
                continue; // Locally generated Forge files cannot be downloaded again here.
            }
            let meta = match fs::metadata(&job.dest) {
                Ok(meta) if meta.is_file() => meta,
                Ok(_) => {
                    return Err(Error::Other(format!(
                        "A game file is blocked by a folder: {}",
                        job.dest.display()
                    )));
                }
                Err(e) if e.kind() == std::io::ErrorKind::NotFound => continue,
                Err(e) => return Err(Error::io(&job.dest, e)),
            };
            if let Some(want) = &job.sha1 {
                checked += 1;
                let path = job.dest.to_string_lossy().into_owned();
                let now = CheckedFile::of(&meta, want);
                if let (Some(known), Some(now)) = (&known, &now)
                    && known.files.get(&path) == Some(now)
                {
                    unchanged += 1;
                    continue;
                }
                let have = crate::net::sha1_file(&job.dest)?;
                if have.eq_ignore_ascii_case(want) {
                    if let (Some(known), Some(now)) = (&mut known, now) {
                        known.files.insert(path, now);
                        learned = true;
                    }
                    continue;
                }
            } else if self.request.is_none()
                && let Some((path, entry)) = main_class
                && job.dest == *path
                && jar_has_main_class(path, entry)
            {
                continue;
            }
            // A repair also refreshes downloadable libraries whose metadata has no checksum.
            // A failed removal must stop preparation instead of reusing the broken file.
            log::warn!("library fetched again: {}", job.dest.display());
            fs::remove_file(&job.dest).at(&job.dest)?;
            replaced += 1;
        }
        if learned
            && let Some(known) = &known
            && let Err(e) = crate::storage::save_json(&self.checked, known)
        {
            log::debug!("library check: couldn't keep the checksums: {e}");
        }
        if !selected.is_empty() {
            log::info!(
                "library check: {checked} checksummed ({unchanged} unchanged since an earlier check), {replaced} fetched again"
            );
        }
        Ok(())
    }

    pub(super) fn finish(self) {
        if let Some(request) = self.request
            && fs::read(&self.mark).is_ok_and(|current| current == request)
        {
            // Don't clear a different crash's request received during this preparation.
            if let Err(e) = fs::remove_file(&self.mark)
                && e.kind() != std::io::ErrorKind::NotFound
            {
                log::warn!("couldn't finish the library check: {e}");
            }
        }
    }
}

/// Mojang's library repository, the default for libraries without a URL.
const MOJANG_LIBRARIES: &str = "https://libraries.minecraft.net/";

/// The jar to put on the classpath: the explicit `downloads.artifact`, or
/// one derived from a Maven `url` + `name` (Fabric/Quilt/legacy Forge).
fn main_artifact(lib: &Library) -> Option<Artifact> {
    if let Some(downloads) = &lib.downloads {
        return downloads.artifact.clone();
    }
    if lib.natives.is_some() {
        return None;
    }
    let base = lib.url.as_deref().unwrap_or(MOJANG_LIBRARIES);
    let path = maven_path(&lib.name)?;
    Some(Artifact {
        url: format!("{}/{path}", base.trim_end_matches('/')),
        path: Some(path),
        sha1: lib.sha1.clone(),
        size: lib.size,
    })
}

/// The natives jar: the explicit `downloads.classifiers` entry, or one
/// derived from a Maven `url` + `name` + classifier (Legacy Fabric's LWJGL 2).
fn native_artifact(lib: &Library, classifier: &str) -> Option<Artifact> {
    if let Some(downloads) = &lib.downloads {
        return downloads.classifiers.as_ref()?.get(classifier).cloned();
    }
    let base = lib.url.as_deref().unwrap_or(MOJANG_LIBRARIES);
    let path = maven_path(&format!("{}:{classifier}", lib.name))?;
    Some(Artifact {
        url: format!("{}/{path}", base.trim_end_matches('/')),
        path: Some(path),
        sha1: None,
        size: None,
    })
}

/// Legacy natives classifier for this OS, e.g. `natives-windows-64`.
fn native_classifier(lib: &Library, env: &RuleEnv) -> Option<String> {
    let bits = if env.arch == "x86" { "32" } else { "64" };
    lib.natives
        .as_ref()?
        .get(env.os)
        .map(|c| c.replace("${arch}", bits))
}

fn library_job(
    dirs: &DataDirs,
    lib: &Library,
    artifact: &Artifact,
    classifier: Option<&str>,
) -> Option<DownloadJob> {
    let rel = artifact.path.clone().or_else(|| {
        let name = match classifier {
            Some(c) => format!("{}:{c}", lib.name),
            None => lib.name.clone(),
        };
        maven_path(&name)
    })?;
    Some(DownloadJob {
        url: artifact.url.clone(),
        dest: dirs.libraries().join(rel),
        sha1: artifact.sha1.clone(),
        size: artifact.size,
        lzma: None,
        md5: None,
    })
}

/// Client jar path + download job.
pub fn client_job(dirs: &DataDirs, version: &VersionJson) -> Result<DownloadJob> {
    let client = version
        .downloads
        .as_ref()
        .map(|d| &d.client)
        .ok_or_else(|| Error::Other(format!("version {} has no client download", version.id)))?;
    Ok(DownloadJob {
        url: client.url.clone(),
        dest: dirs
            .version_dir(&version.id)
            .join(format!("{}.jar", version.id)),
        sha1: Some(client.sha1.clone()),
        size: Some(client.size),
        lzma: None,
        md5: None,
    })
}

/// Logging config job and the JVM argument template that points at it.
pub fn logging_job(dirs: &DataDirs, version: &VersionJson) -> Option<(DownloadJob, String)> {
    let client = version.logging.as_ref()?.client.as_ref()?;
    let job = DownloadJob {
        url: client.file.url.clone(),
        dest: dirs.assets().join("log_configs").join(&client.file.id),
        sha1: Some(client.file.sha1.clone()),
        size: Some(client.file.size),
        lzma: None,
        md5: None,
    };
    Some((job, client.argument.clone()))
}

/// Assets still to fetch plus how the game should find them.
pub struct AssetPlan {
    /// Needed before the game starts.
    pub jobs: Vec<DownloadJob>,
    /// Fetched while the game runs: music, music discs and other languages' translations (over
    /// half of a version's download). The game plays without them; a missing track is skipped.
    pub later: Vec<DownloadJob>,
    pub index_name: String,
    /// Value for `${game_assets}` (legacy versions read loose files from here).
    pub game_assets: PathBuf,
    index: AssetIndex,
    objects: PathBuf,
}

impl AssetPlan {
    /// After `jobs` are downloaded: lay out the loose copies legacy
    /// (pre-1.7) versions expect.
    pub fn finish(&self) -> Result<()> {
        if self.index.map_to_resources || self.index.is_virtual {
            copy_legacy_assets(&self.index, &self.objects, &self.game_assets)?;
        }
        Ok(())
    }
}

/// How long a check of all asset files stays good: the game's thousands of sound and
/// texture files are not looked at again on every start within this time.
const ASSETS_VERIFIED_FOR: std::time::Duration = std::time::Duration::from_secs(12 * 60 * 60);

fn assets_stamp(dirs: &DataDirs, index_name: &str) -> PathBuf {
    dirs.assets().join(format!(".verified-{index_name}"))
}

/// Whether every asset file of this index was found in place recently.
pub fn assets_verified_recently(dirs: &DataDirs, index_name: &str) -> bool {
    fs::metadata(assets_stamp(dirs, index_name))
        .and_then(|m| m.modified())
        .ok()
        .and_then(|t| t.elapsed().ok())
        .is_some_and(|age| age < ASSETS_VERIFIED_FOR)
}

/// Note that every asset file of this index was just found in place.
pub fn mark_assets_verified(dirs: &DataDirs, index_name: &str) {
    let _ = fs::write(assets_stamp(dirs, index_name), b"ok");
}

impl AssetPlan {
    /// The needed assets that are not known to be in place.
    ///
    /// Their folders' listings tell the sizes of a few hundred files at a time, where asking for
    /// each of the thousands of files took up to ten seconds from a cold hard disk. What the
    /// listings don't show as it should be is left for the usual check.
    pub fn jobs_to_check(&self) -> Vec<DownloadJob> {
        let mut folders: Vec<&Path> = self.jobs.iter().filter_map(|j| j.dest.parent()).collect();
        folders.sort_unstable();
        folders.dedup();
        let chunk = folders.len().div_ceil(MAX_LISTERS).max(1);
        let listed: HashMap<PathBuf, u64> = std::thread::scope(|scope| {
            let listers: Vec<_> = folders
                .chunks(chunk)
                .map(|folders| {
                    scope.spawn(|| {
                        folders
                            .iter()
                            .flat_map(|f| file_sizes(f))
                            .collect::<Vec<_>>()
                    })
                })
                .collect();
            listers
                .into_iter()
                .flat_map(|lister| lister.join().unwrap_or_default())
                .collect()
        });
        self.jobs
            .iter()
            .filter(|job| job.size.is_none() || listed.get(&job.dest) != job.size.as_ref())
            .cloned()
            .collect()
    }
}

/// Asset folders listed at the same time.
const MAX_LISTERS: usize = 4;

/// The regular files of `dir` with their sizes. On Windows this comes with the listing itself.
fn file_sizes(dir: &Path) -> Vec<(PathBuf, u64)> {
    let Ok(entries) = fs::read_dir(dir) else {
        return Vec::new();
    };
    entries
        .flatten()
        .filter_map(|entry| {
            // Not through links: those are left for the usual check.
            let meta = entry.metadata().ok().filter(fs::Metadata::is_file)?;
            Some((entry.path(), meta.len()))
        })
        .collect()
}

/// Fetch the asset index (small, verified) and list every object.
pub fn plan_assets(dirs: &DataDirs, version: &VersionJson, game_dir: &Path) -> Result<AssetPlan> {
    let index_ref = version
        .asset_index
        .as_ref()
        .ok_or_else(|| Error::Other(format!("version {} has no asset index", version.id)))?;
    let index_path = dirs
        .assets()
        .join("indexes")
        .join(format!("{}.json", index_ref.id));
    let index_job = DownloadJob {
        url: index_ref.url.clone(),
        dest: index_path.clone(),
        sha1: Some(index_ref.sha1.clone()),
        size: Some(index_ref.size),
        lzma: None,
        md5: None,
    };
    download_all("Asset index", vec![index_job], &|_| {})?;
    let index: AssetIndex = load_json(&index_path)?
        .ok_or_else(|| Error::Other("asset index missing after download".into()))?;

    let objects = dirs.assets().join("objects");
    // Old versions read copies laid out once everything is here: all of it first.
    let legacy = index.map_to_resources || index.is_virtual;
    let language = game_language(game_dir);
    let (mut jobs, mut later) = (Vec::new(), Vec::new());
    for (name, o) in &index.objects {
        let prefix = &o.hash[..2.min(o.hash.len())];
        let job = DownloadJob {
            url: format!("{RESOURCES_URL}/{prefix}/{}", o.hash),
            dest: objects.join(prefix).join(&o.hash),
            sha1: Some(o.hash.clone()),
            size: Some(o.size),
            lzma: None,
            md5: None,
        };
        if !legacy && can_wait(name, &language) {
            later.push(job);
        } else {
            jobs.push(job);
        }
    }
    let game_assets = if index.map_to_resources {
        game_dir.join("resources")
    } else if index.is_virtual {
        dirs.assets().join("virtual").join(&index_ref.id)
    } else {
        dirs.assets()
    };
    Ok(AssetPlan {
        jobs,
        later,
        index_name: index_ref.id.clone(),
        game_assets,
        index,
        objects,
    })
}

/// Whether the game can start without asset `name`: music other than the title screen's, music
/// discs, and translations into languages other than `language` (the game's own setting).
pub(crate) fn can_wait(name: &str, language: &str) -> bool {
    if let Some(track) = name.strip_prefix("minecraft/sounds/music/") {
        return !track.starts_with("menu/");
    }
    if name.starts_with("minecraft/sounds/records/") {
        return true;
    }
    let translation = name
        .strip_prefix("minecraft/lang/")
        .or_else(|| name.strip_prefix("realms/lang/"));
    translation.is_some_and(|file| {
        file.strip_suffix(".json")
            .or_else(|| file.strip_suffix(".lang"))
            .is_some_and(|code| !code.eq_ignore_ascii_case(language))
    })
}

/// The language the game is set to (its `options.txt`), English before the first start.
fn game_language(game_dir: &Path) -> String {
    fs::read_to_string(game_dir.join("options.txt"))
        .ok()
        .and_then(|text| {
            text.lines()
                .find_map(|l| l.strip_prefix("lang:").map(|v| v.trim().to_owned()))
        })
        .filter(|l| !l.is_empty())
        .unwrap_or_else(|| "en_us".to_owned())
}

fn copy_legacy_assets(index: &AssetIndex, objects: &Path, target: &Path) -> Result<()> {
    for (name, obj) in &index.objects {
        let dest = target.join(name);
        if fs::metadata(&dest).is_ok_and(|m| m.len() == obj.size) {
            continue;
        }
        if let Some(parent) = dest.parent() {
            fs::create_dir_all(parent).at(parent)?;
        }
        let src = objects.join(&obj.hash[..2]).join(&obj.hash);
        fs::copy(&src, &dest).at(&dest)?;
    }
    Ok(())
}

/// Unpack legacy natives jars (LWJGL 2 era) into `natives_dir`.
/// Modern LWJGL 3 extracts its own natives at runtime.
pub fn extract_natives(natives: &[NativeJar], natives_dir: &Path) -> Result<()> {
    fs::create_dir_all(natives_dir).at(natives_dir)?;
    for jar in natives {
        let file = fs::File::open(&jar.path).at(&jar.path)?;
        let mut archive = zip::ZipArchive::new(file)
            .map_err(|e| Error::Other(format!("{}: {e}", jar.path.display())))?;
        for i in 0..archive.len() {
            let mut entry = archive
                .by_index(i)
                .map_err(|e| Error::Other(format!("{}: {e}", jar.path.display())))?;
            let excluded = jar
                .exclude
                .iter()
                .any(|ex| entry.name().starts_with(ex.as_str()));
            // `enclosed_name` rejects absolute paths and `..` (zip-slip).
            let Some(rel) = entry.enclosed_name() else {
                continue;
            };
            if excluded || entry.is_dir() {
                continue;
            }
            let dest = natives_dir.join(rel);
            if fs::metadata(&dest).is_ok_and(|m| m.len() == entry.size()) {
                continue;
            }
            if let Some(parent) = dest.parent() {
                fs::create_dir_all(parent).at(parent)?;
            }
            let mut out = fs::File::create(&dest).at(&dest)?;
            std::io::copy(&mut entry, &mut out).at(&dest)?;
        }
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    #[test]
    fn music_discs_and_other_languages_can_wait() {
        use super::can_wait;
        assert!(can_wait("minecraft/sounds/music/game/calm1.ogg", "en_us"));
        assert!(can_wait("minecraft/sounds/records/cat.ogg", "en_us"));
        assert!(can_wait("minecraft/lang/tr_tr.json", "en_us"));
        assert!(!can_wait("minecraft/lang/tr_tr.json", "tr_tr"));
        assert!(!can_wait("minecraft/sounds/music/menu/menu1.ogg", "en_us"));
        assert!(!can_wait("minecraft/sounds/mob/zombie/say1.ogg", "en_us"));
        assert!(!can_wait(
            "minecraft/textures/gui/title/background/panorama_0.png",
            "en_us"
        ));
    }

    use super::*;
    use std::collections::HashSet as Set;
    use std::io::Write;

    fn env() -> RuleEnv {
        RuleEnv {
            os: "windows",
            arch: "x86_64",
            features: Set::new(),
        }
    }

    #[test]
    fn assets_in_place_are_told_from_missing_and_damaged_ones() {
        let dir = tempfile::tempdir().unwrap();
        let job = |name: &str, size: u64| DownloadJob {
            url: "u".into(),
            dest: dir.path().join(&name[..2]).join(name),
            sha1: Some(name.into()),
            size: Some(size),
            lzma: None,
            md5: None,
        };
        let jobs = vec![
            job("aa-whole", 3),
            job("aa-short", 3),
            job("bb-missing", 3),
            job("cc-folder", 3),
            job("dd-whole", 5),
        ];
        for (name, bytes) in [
            ("aa-whole", "abc"),
            ("aa-short", "ab"),
            ("dd-whole", "hello"),
        ] {
            fs::create_dir_all(dir.path().join(&name[..2])).unwrap();
            fs::write(dir.path().join(&name[..2]).join(name), bytes).unwrap();
        }
        fs::create_dir_all(dir.path().join("cc/cc-folder")).unwrap();
        let plan = AssetPlan {
            jobs,
            later: Vec::new(),
            index_name: "1".into(),
            game_assets: PathBuf::new(),
            index: serde_json::from_str(r#"{"objects":{}}"#).unwrap(),
            objects: PathBuf::new(),
        };
        let left: Vec<_> = plan
            .jobs_to_check()
            .into_iter()
            .filter_map(|j| j.sha1)
            .collect();
        assert_eq!(left, ["aa-short", "bb-missing", "cc-folder"]);
    }

    #[test]
    fn resolves_classpath_natives_and_rules() {
        let version: VersionJson = serde_json::from_str(
            r#"{"id":"1.8.9","mainClass":"M","libraries":[
                {"name":"a:lib:1","downloads":{"artifact":{"path":"a/lib/1/lib-1.jar","sha1":"x","size":1,"url":"u"}}},
                {"name":"a:lib:1","downloads":{"artifact":{"path":"a/lib/1/lib-1.jar","sha1":"x","size":1,"url":"u"}}},
                {"name":"b:mac:1","rules":[{"action":"allow","os":{"name":"osx"}}],
                 "downloads":{"artifact":{"path":"b/mac.jar","url":"u"}}},
                {"name":"c:plat:2","natives":{"windows":"natives-windows-${arch}"},"extract":{"exclude":["META-INF/"]},
                 "downloads":{"classifiers":{"natives-windows-64":{"path":"c/plat-64.jar","url":"u"}}}}
            ]}"#,
        )
        .unwrap();
        let dirs = DataDirs::new("root");
        let libs = resolve_libraries(&dirs, &version, &env());
        assert_eq!(libs.classpath, [dirs.libraries().join("a/lib/1/lib-1.jar")]);
        assert_eq!(libs.natives.len(), 1);
        assert_eq!(libs.natives[0].exclude, ["META-INF/"]);
        assert_eq!(libs.jobs.len(), 2);
    }

    #[test]
    fn maven_style_and_local_libraries() {
        let version: VersionJson = serde_json::from_str(
            r#"{"id":"fabric","mainClass":"M","libraries":[
                {"name":"net.fabricmc:fabric-loader:0.16.9","url":"https://maven.fabricmc.net/"},
                {"name":"org.ow2.asm:asm:9.7"},
                {"name":"net.minecraftforge:forge:1.20.1-47.3.0:client",
                 "downloads":{"artifact":{"path":"net/minecraftforge/forge/1.20.1-47.3.0/forge-1.20.1-47.3.0-client.jar","url":""}}}
            ]}"#,
        )
        .unwrap();
        let dirs = DataDirs::new("root");
        let libs = resolve_libraries(&dirs, &version, &env());
        assert_eq!(libs.classpath.len(), 3);
        assert_eq!(libs.jobs.len(), 2, "local forge jar has no download");
        assert_eq!(
            libs.jobs[0].url,
            "https://maven.fabricmc.net/net/fabricmc/fabric-loader/0.16.9/fabric-loader-0.16.9.jar"
        );
        assert!(
            libs.jobs[1]
                .url
                .starts_with("https://libraries.minecraft.net/org/ow2/asm/asm/9.7/")
        );
    }

    #[test]
    fn entrypoint_libraries_are_checked_even_without_checksums() {
        let dirs = DataDirs::new("root");
        for (library, main_class) in [
            (
                "net.fabricmc:fabric-loader:0.20.1",
                "net.fabricmc.loader.impl.launch.knot.KnotClient",
            ),
            (
                "net.legacyfabric:fabric-loader:0.18.0",
                "net.fabricmc.loader.launch.knot.KnotClient",
            ),
            (
                "org.quiltmc:quilt-loader:0.29.1",
                "org.quiltmc.loader.impl.launch.knot.KnotClient",
            ),
            (
                "cpw.mods:bootstraplauncher:2.0.2",
                "cpw.mods.bootstraplauncher.BootstrapLauncher",
            ),
            (
                "cpw.mods:modlauncher:10.0.9",
                "cpw.mods.modlauncher.Launcher",
            ),
            (
                "net.neoforged:modlauncher:11.0.5",
                "cpw.mods.modlauncher.Launcher",
            ),
            (
                "net.minecraft:launchwrapper:1.12",
                "net.minecraft.launchwrapper.Launch",
            ),
        ] {
            let version: VersionJson = serde_json::from_value(serde_json::json!({
                "id": "loader", "mainClass": main_class,
                "libraries": [
                    {"name": library, "url": "https://example.invalid/"},
                    {"name": "example:unrelated:1", "url": "https://example.invalid/"}
                ]
            }))
            .unwrap();
            let libs = resolve_libraries(&dirs, &version, &env());
            assert_eq!(libs.bootstrap.len(), 1, "{library}");
            assert!(libs.bootstrap[0].sha1.is_none());
            assert_eq!(
                libs.main_class,
                Some((
                    dirs.libraries().join(maven_path(library).unwrap()),
                    format!("{}.class", main_class.replace('.', "/")),
                ))
            );
        }
    }

    #[test]
    fn maven_style_natives_resolve() {
        let dirs = DataDirs::new("root");
        let v: VersionJson = serde_json::from_str(
            r#"{"id":"x","mainClass":"M","libraries":[
                {"name":"org.lwjgl.lwjgl:lwjgl-platform:2.9.4+legacyfabric.17","url":"https://maven.legacyfabric.net/",
                 "extract":{"exclude":["META-INF/"]},"natives":{"windows":"natives-windows"}}]}"#,
        )
        .unwrap();
        let env = RuleEnv {
            os: "windows",
            arch: "x86_64",
            ..RuleEnv::current()
        };
        let libs = resolve_libraries(&dirs, &v, &env);
        assert_eq!(libs.natives.len(), 1);
        assert!(libs.classpath.is_empty());
        let job = libs
            .jobs
            .iter()
            .find(|j| j.dest == libs.natives[0].path)
            .unwrap();
        assert_eq!(
            job.url,
            "https://maven.legacyfabric.net/org/lwjgl/lwjgl/lwjgl-platform/2.9.4+legacyfabric.17/lwjgl-platform-2.9.4+legacyfabric.17-natives-windows.jar"
        );
    }

    #[test]
    fn extracts_natives_with_excludes() {
        let dir = tempfile::tempdir().unwrap();
        let jar = dir.path().join("n.jar");
        {
            let mut zip = zip::ZipWriter::new(fs::File::create(&jar).unwrap());
            let opts = zip::write::SimpleFileOptions::default();
            zip.start_file("lwjgl64.dll", opts).unwrap();
            zip.write_all(b"dll").unwrap();
            zip.start_file("META-INF/MANIFEST.MF", opts).unwrap();
            zip.write_all(b"m").unwrap();
            zip.finish().unwrap();
        }
        let out = dir.path().join("natives");
        let natives = [NativeJar {
            path: jar,
            exclude: vec!["META-INF/".into()],
        }];
        extract_natives(&natives, &out).unwrap();
        assert_eq!(fs::read(out.join("lwjgl64.dll")).unwrap(), b"dll");
        assert!(!out.join("META-INF").exists());
    }

    #[test]
    fn a_repair_covers_vanilla_and_loader_before_it_is_finished() {
        let dir = tempfile::tempdir().unwrap();
        let dirs = DataDirs::new(dir.path());
        let good = dir.path().join("good.jar");
        let bad = dir.path().join("bad.jar");
        std::fs::write(&good, b"right").unwrap();
        std::fs::write(&bad, b"wrong").unwrap();
        let job = |dest: &std::path::Path, content: &[u8]| crate::net::DownloadJob {
            url: "u".into(),
            dest: dest.to_path_buf(),
            sha1: Some({
                use sha1::Digest;
                hex::encode(sha1::Sha1::digest(content))
            }),
            size: Some(5),
            lzma: None,
            md5: None,
        };
        let jobs = [job(&good, b"right"), job(&bad, b"right")];
        // Not asked: nothing is hashed or removed.
        LibraryRepair::new(&dirs)
            .unwrap()
            .check(&jobs, &[], None)
            .unwrap();
        assert!(bad.is_file());
        request_repair(&dirs);
        // Versions before request IDs used an empty marker.
        fs::write(dirs.cache().join(REPAIR_MARK), b"").unwrap();
        let repair = LibraryRepair::new(&dirs).unwrap();
        repair.check(&jobs[..1], &[], None).unwrap();
        assert!(dirs.cache().join(REPAIR_MARK).is_file());
        repair.check(&jobs, &[], None).unwrap();
        assert!(good.is_file());
        assert!(!bad.is_file(), "same size, wrong contents: fetched again");
        repair.finish();
        // Done once: the next start is back to the quick check.
        std::fs::write(&bad, b"wrong").unwrap();
        LibraryRepair::new(&dirs)
            .unwrap()
            .check(&jobs, &[], None)
            .unwrap();
        assert!(bad.is_file());
    }

    #[test]
    fn a_loader_library_is_hashed_again_only_when_the_file_changed() {
        let dir = tempfile::tempdir().unwrap();
        let dirs = DataDirs::new(dir.path());
        let mixin = dir.path().join("sponge-mixin.jar");
        std::fs::write(&mixin, b"right").unwrap();
        let job = crate::net::DownloadJob {
            url: "u".into(),
            dest: mixin.clone(),
            sha1: Some({
                use sha1::Digest;
                hex::encode(sha1::Sha1::digest(b"right"))
            }),
            size: Some(5),
            lzma: None,
            md5: None,
        };
        let check = || {
            let repair = LibraryRepair::new(&dirs).unwrap();
            repair.check(&[], std::slice::from_ref(&job), None).unwrap();
            repair.finish();
        };
        let known = || {
            load_json::<Checked>(&dirs.cache().join("library-checksums.json"))
                .unwrap()
                .unwrap_or_default()
                .files
                .len()
        };
        check();
        assert_eq!(known(), 1);

        // Written again (another time), with other contents of the same size: read and replaced.
        std::fs::write(&mixin, b"wrong").unwrap();
        let file = fs::File::options().write(true).open(&mixin).unwrap();
        file.set_modified(std::time::SystemTime::now() + std::time::Duration::from_secs(5))
            .unwrap();
        drop(file);
        check();
        assert!(!mixin.exists(), "fetched again");

        // The limit of going by size and time: a change that keeps both is only found by the
        // full check a crash asks for, which trusts nothing noted before.
        std::fs::write(&mixin, b"right").unwrap();
        check();
        let time = fs::metadata(&mixin).unwrap().modified().unwrap();
        std::fs::write(&mixin, b"wrong").unwrap();
        let file = fs::File::options().write(true).open(&mixin).unwrap();
        file.set_modified(time).unwrap();
        drop(file);
        check();
        assert!(mixin.exists());
        request_repair(&dirs);
        let repair = LibraryRepair::new(&dirs).unwrap();
        repair
            .check(std::slice::from_ref(&job), std::slice::from_ref(&job), None)
            .unwrap();
        assert!(!mixin.exists(), "fetched again");
        assert_eq!(known(), 0);
    }

    #[test]
    fn an_unfinished_repair_and_a_newer_crash_are_not_forgotten() {
        let dir = tempfile::tempdir().unwrap();
        let dirs = DataDirs::new(dir.path());
        request_repair(&dirs);
        drop(LibraryRepair::new(&dirs).unwrap());
        assert!(dirs.cache().join(REPAIR_MARK).is_file());
        let repair = LibraryRepair::new(&dirs).unwrap();
        request_repair(&dirs);
        repair.finish();
        assert!(dirs.cache().join(REPAIR_MARK).is_file());
        LibraryRepair::new(&dirs).unwrap().finish();
        assert!(!dirs.cache().join(REPAIR_MARK).exists());
    }

    #[test]
    fn a_repair_refreshes_unhashed_downloads_but_preserves_generated_files() {
        let dir = tempfile::tempdir().unwrap();
        let dirs = DataDirs::new(dir.path());
        let mut jobs = Vec::new();
        for (name, url) in [
            ("loader.jar", "https://example.invalid/loader.jar"),
            ("generated.jar", ""),
        ] {
            let dest = dir.path().join(name);
            fs::write(&dest, b"broken").unwrap();
            jobs.push(DownloadJob {
                url: url.into(),
                dest,
                sha1: None,
                size: None,
                lzma: None,
                md5: None,
            });
        }
        request_repair(&dirs);
        LibraryRepair::new(&dirs)
            .unwrap()
            .check(&jobs, &[], None)
            .unwrap();
        assert!(!jobs[0].dest.exists());
        assert_eq!(fs::read(&jobs[1].dest).unwrap(), b"broken");
    }

    #[test]
    fn a_blocked_library_stops_repair_and_keeps_the_request() {
        let dir = tempfile::tempdir().unwrap();
        let dirs = DataDirs::new(dir.path());
        let blocked = dir.path().join("blocked.jar");
        fs::create_dir(&blocked).unwrap();
        let job = DownloadJob {
            url: "https://example.invalid/a.jar".into(),
            dest: blocked,
            sha1: None,
            size: None,
            lzma: None,
            md5: None,
        };
        request_repair(&dirs);
        let repair = LibraryRepair::new(&dirs).unwrap();
        assert!(repair.check(&[job], &[], None).is_err());
        drop(repair);
        assert!(dirs.cache().join(REPAIR_MARK).is_file());
    }

    #[test]
    fn modular_asm_drops_legacy_asm_all_from_classpath() {
        let dir = tempfile::tempdir().unwrap();
        let dirs = DataDirs::new(dir.path().to_path_buf());
        let env = RuleEnv::current();
        let with_fabric: VersionJson = serde_json::from_value(serde_json::json!({
            "id": "1.5.2-fabric",
            "mainClass": "net.fabricmc.loader.impl.launch.knot.KnotClient",
            "libraries": [
                {"name": "org.ow2.asm:asm:9.6", "url": "https://maven.fabricmc.net/"},
                {"name": "org.ow2.asm:asm-all:4.1", "url": "https://libraries.minecraft.net/"}
            ]
        }))
        .unwrap();
        let libs = resolve_libraries(&dirs, &with_fabric, &env);
        assert!(libs.classpath.iter().any(|p| p.to_string_lossy().contains("asm-9.6.jar")));
        assert!(!libs.classpath.iter().any(|p| p.to_string_lossy().contains("asm-all-4.1.jar")));

        // Vanilla 1.5.2 (no modular asm) keeps asm-all.
        let vanilla: VersionJson = serde_json::from_value(serde_json::json!({
            "id": "1.5.2",
            "mainClass": "net.minecraft.launchwrapper.Launch",
            "libraries": [
                {"name": "org.ow2.asm:asm-all:4.1", "url": "https://libraries.minecraft.net/"}
            ]
        }))
        .unwrap();
        let libs_vanilla = resolve_libraries(&dirs, &vanilla, &env);
        assert!(libs_vanilla.classpath.iter().any(|p| p.to_string_lossy().contains("asm-all-4.1.jar")));
    }
}
