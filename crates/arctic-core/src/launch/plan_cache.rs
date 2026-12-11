//! The last verified installation of a game folder, kept so the next Play with nothing changed
//! can start Java right away instead of verifying, installing and syncing everything again.
//!
//! What is kept is the outcome of a full preparation: the Java executable, the classpath, the
//! natives folder, the merged version profile (main class and argument templates) and the mods
//! that were in the folder. It is used again only while a fingerprint of everything that
//! preparation depends on is unchanged:
//!
//! - this launcher build (its version, executable and the Arctic Client pack it carries),
//! - the game version, the instance (loader, loader version, switches, memory, JVM arguments)
//!   and every launcher setting,
//! - the account (which one, and whether it is an offline one; never its token),
//! - the mods folder (every entry with size and modification time, `.disabled` ones included),
//!   the folder the whole Fabric API waits in, the shader packs folder, and the launcher's own
//!   records about the mods,
//! - the Java runtime, every classpath file, the natives, the version folder, the asset index
//!   and the log configuration (by size and modification time),
//! - the Fabric loader the launcher would pick.
//!
//! The command line itself is never kept: [`super::plan`] builds it again from the current
//! settings and account at every start, so an access token is never written here and a changed
//! setting can never be missed.
//!
//! Anything unreadable, damaged, of another format or not matching means a full preparation, as
//! does a pending repair, a look at Modrinth or at the assets that is due, and a record older
//! than [`MAX_AGE_SECS`].
//!
//! A record is used again only after the game started from it was seen to end by itself and
//! without an error: a game that does not start, ends with an error, is force closed, or whose
//! end nobody saw (the launcher was closed first) leaves nothing behind, and the next Play
//! prepares in full. Versions with the old loose-assets layout (before 1.7.3) are never kept:
//! their assets are laid out again at every start.

use std::fs;
use std::path::{Path, PathBuf};

use serde::{Deserialize, Serialize};
use sha1::{Digest, Sha1};

use super::{Installation, LaunchRequest};
use crate::versions::VersionJson;

/// Bump when the record or what goes into the fingerprint changes: older records are not used.
const FORMAT: u32 = 1;

/// A record is trusted for this long at most; after it a start checks everything again.
const MAX_AGE_SECS: u64 = 24 * 60 * 60;

/// In the game folder's `.arctic`.
const FILE: &str = "launch-plan.json";

/// Next to it while a game started from this folder has not been seen to end.
const RUNNING: &str = "launch-plan.running";

#[derive(Serialize, Deserialize)]
struct Record {
    format: u32,
    fingerprint: String,
    /// Unix seconds of the full preparation this came from.
    verified_at: u64,
    game_dir: PathBuf,
    /// The vanilla version underneath (`version` is the loader's profile for a modded game).
    vanilla_id: String,
    /// The Arctic Client is in: the game gets the Arctic session.
    share_session: bool,
    /// The launcher's own Java runtime folder, when it is one.
    runtime: Option<PathBuf>,
    java: PathBuf,
    classpath: Vec<PathBuf>,
    client_jar: PathBuf,
    natives_dir: PathBuf,
    game_assets: PathBuf,
    asset_index: String,
    logging: Option<(PathBuf, String)>,
    /// The jars that load, as they were found (the fingerprint holds the exact listing).
    mods: Vec<String>,
    version: VersionJson,
}

/// A record whose fingerprint still holds.
pub(super) struct Cached {
    pub(super) installation: Installation,
    pub(super) vanilla_id: String,
    pub(super) share_session: bool,
    pub(super) mods: usize,
}

fn path(game_dir: &Path) -> PathBuf {
    game_dir.join(".arctic").join(FILE)
}

fn running(game_dir: &Path) -> PathBuf {
    game_dir.join(".arctic").join(RUNNING)
}

/// Forget what is kept for `game_dir`: the next start prepares everything in full.
pub(super) fn forget(game_dir: &Path) {
    let _ = fs::remove_file(running(game_dir));
    if fs::remove_file(path(game_dir)).is_ok() {
        log::info!("launch plan cache: dropped for {}", game_dir.display());
    }
}

/// A game is about to start from `game_dir`: until [`game_ended`] says it ended well, the
/// record is not trusted (see [`lookup`]). Without a record there is nothing to note.
pub(super) fn game_starting(game_dir: &Path) {
    if path(game_dir).exists()
        && let Err(e) = fs::write(running(game_dir), b"")
    {
        // It can't be marked, so it isn't kept.
        log::debug!("launch plan cache: {e}");
        forget(game_dir);
    }
}

/// The game started from `game_dir` has ended. `clean`: by itself, with exit code 0.
pub(super) fn game_ended(game_dir: &Path, clean: bool) {
    if clean {
        let _ = fs::remove_file(running(game_dir));
    } else {
        forget(game_dir);
    }
}

/// Whether this launch may use or leave a record at all: the instance's own folder only (a
/// second copy runs from a snapshot made for it).
fn eligible(req: &LaunchRequest, game_dir: &Path) -> bool {
    req.copy == 0 && req.instance.game_dir(req.dirs) == game_dir
}

/// The kept installation for this launch, if there is one and nothing it depends on changed.
/// `None` (with the reason in the log) means: prepare in full.
pub(super) fn lookup(
    req: &LaunchRequest,
    game_dir: &Path,
    repair_requested: bool,
) -> Option<Cached> {
    if !eligible(req, game_dir) {
        return None;
    }
    let path = path(game_dir);
    let bytes = match fs::read(&path) {
        Ok(bytes) => bytes,
        Err(e) if e.kind() == std::io::ErrorKind::NotFound => return None,
        Err(e) => {
            log::info!("launch plan cache: unreadable ({e}); preparing in full");
            return None;
        }
    };
    let miss = |why: &str| {
        log::info!("launch plan cache: {why}; preparing in full");
        // Never tried twice: the full preparation leaves a new record.
        let _ = fs::remove_file(&path);
        let _ = fs::remove_file(running(game_dir));
        None
    };
    if running(game_dir).exists() {
        return miss("the last game's end was not seen");
    }
    let record: Record = match serde_json::from_slice(&bytes) {
        Ok(record) => record,
        Err(e) => return miss(&format!("damaged or of another format ({e})")),
    };
    if record.format != FORMAT {
        return miss("written by another launcher version");
    }
    if record.game_dir != game_dir {
        return miss("made for another folder");
    }
    if repair_requested {
        return miss("a library repair is waiting");
    }
    let now = crate::auth::now_secs();
    if now < record.verified_at || now - record.verified_at >= MAX_AGE_SECS {
        return miss("older than a day");
    }
    // The periodic looks a full preparation starts must still get their turn.
    if !super::files::assets_verified_recently(req.dirs, &record.asset_index) {
        return miss("the assets are due for a check");
    }
    if crate::mods::performance::recheck_due(game_dir) {
        return miss("the performance mods are due for a look at Modrinth");
    }
    if let Some(runtime) = &record.runtime {
        // A detached game that failed in the runtime asks for it to be verified: first.
        super::runtime_repair::recover_detached(runtime, &super::game_log_file(req), game_dir);
        if let Err(e) = crate::java::check_runtime_ready(runtime) {
            return miss(&format!("the Java runtime needs a check ({e})"));
        }
    }
    let installation = Installation {
        version: record.version,
        java: record.java,
        game_dir: record.game_dir,
        classpath: record.classpath,
        client_jar: record.client_jar,
        natives_dir: record.natives_dir,
        game_assets: record.game_assets,
        asset_index: record.asset_index,
        logging: record.logging,
        later: None,
    };
    match fingerprint(req, &installation, record.runtime.as_deref()) {
        Some(now) if now == record.fingerprint => {}
        Some(_) => return miss("something it depends on changed"),
        None => return miss("a file it depends on is missing or can't be read"),
    }
    Some(Cached {
        installation,
        vanilla_id: record.vanilla_id,
        share_session: record.share_session,
        mods: record.mods.len(),
    })
}

/// After a full preparation that succeeded: keep its outcome for the next start. Best effort.
pub(super) fn remember(
    req: &LaunchRequest,
    installation: &Installation,
    vanilla_id: &str,
    share_session: bool,
    repair_requested: bool,
) {
    let game_dir = installation.game_dir.as_path();
    if !eligible(req, game_dir) {
        return;
    }
    let path = path(game_dir);
    // This preparation is the one that counts from here on, whatever an earlier game left.
    let _ = fs::remove_file(running(game_dir));
    // A preparation that ran after a crash, or without a connection (where checks are skipped),
    // is not the one to trust later. Nor one of a version with loose assets in the game folder
    // (before 1.7.3), which are laid out again at every start.
    if repair_requested
        || crate::net::offline::is_offline()
        || installation.game_assets != req.dirs.assets()
    {
        let _ = fs::remove_file(&path);
        return;
    }
    let runtime = crate::java::managed_runtime(req.dirs, &installation.java);
    let record = fingerprint(req, installation, runtime.as_deref()).map(|fingerprint| Record {
        format: FORMAT,
        fingerprint,
        verified_at: crate::auth::now_secs(),
        game_dir: game_dir.to_path_buf(),
        vanilla_id: vanilla_id.to_owned(),
        share_session,
        runtime,
        java: installation.java.clone(),
        classpath: installation.classpath.clone(),
        client_jar: installation.client_jar.clone(),
        natives_dir: installation.natives_dir.clone(),
        game_assets: installation.game_assets.clone(),
        asset_index: installation.asset_index.clone(),
        logging: installation.logging.clone(),
        mods: loading_mods(&game_dir.join("mods")),
        version: installation.version.clone(),
    });
    let saved = record.and_then(|record| {
        let bytes = serde_json::to_vec(&record).ok()?;
        // Only a profile that reads back exactly as it was written is kept.
        let back: Record = serde_json::from_slice(&bytes).ok()?;
        let same = serde_json::to_value(&back.version).ok()?
            == serde_json::to_value(&installation.version).ok()?;
        if !same {
            return None;
        }
        fs::create_dir_all(path.parent()?).ok()?;
        crate::storage::write_atomic(&path, &bytes).ok()
    });
    if saved.is_none() {
        log::debug!("launch plan cache: nothing kept for this start");
        let _ = fs::remove_file(&path);
    }
}

/// The jars a loader would load from `mods_dir`, sorted.
fn loading_mods(mods_dir: &Path) -> Vec<String> {
    let mut names: Vec<String> = fs::read_dir(mods_dir)
        .into_iter()
        .flatten()
        .flatten()
        .filter_map(|entry| entry.file_name().into_string().ok())
        .filter(|name| name.to_ascii_lowercase().ends_with(".jar"))
        .collect();
    names.sort_unstable();
    names
}

/// Everything a preparation's outcome depends on, as one digest; `None` when part of it can't
/// be told (a file that should be there isn't, a folder can't be listed).
fn fingerprint(
    req: &LaunchRequest,
    installation: &Installation,
    runtime: Option<&Path>,
) -> Option<String> {
    let game_dir = installation.game_dir.as_path();
    let mut text = format!("{FORMAT}\n");
    let mut line = |part: &str| {
        text.push_str(part);
        text.push('\n');
    };
    // The launcher: another build may carry another client, other mods, other rules.
    let exe = std::env::current_exe().ok()?;
    line(&format!(
        "{} {} {:016x}",
        crate::APP_VERSION,
        stat(&exe)?,
        crate::arctic_mod::pack_id()
    ));
    line(std::env::consts::OS);
    // What was asked for.
    line(&serde_json::to_string(req.version).ok()?);
    line(&serde_json::to_string(req.instance).ok()?);
    line(&serde_json::to_string(req.settings).ok()?);
    let identity = req.account.identity();
    line(&format!("{} {}", identity.uuid, identity.user_type));
    line(&game_dir.to_string_lossy());
    line(&installation.version.id);
    // The mods, and the launcher's own records about them.
    let mods_dir = game_dir.join("mods");
    line(&listing(&mods_dir)?);
    line(&listing(&crate::mods::slim_api::stash_dir(&mods_dir))?);
    // A shader pack dropped in can be a reason to add a mod (Iris).
    line(&listing(&game_dir.join("shaderpacks"))?);
    let instance_dir = req.dirs.instance_dir(&req.instance.id);
    for record in crate::mods::performance::launch_records(game_dir)
        .into_iter()
        .chain([
            crate::mods::index_path(&instance_dir),
            mods_dir.join(crate::arctic_mod::STAMP_NAME),
        ])
    {
        line(&stat_or_none(&record)?);
    }
    line(&super::fabric_refresh::choice(
        req.dirs,
        &installation.version.id,
    ));
    line(&super::fabric_refresh::choice(req.dirs, &req.version.id));
    // The game's files. Every one must be there.
    line(&stat(&installation.java)?);
    if let Some(runtime) = runtime {
        line(&runtime.to_string_lossy());
    }
    // A Java of the player's own that appears or goes away changes which Java is used.
    for own in [&req.instance.java_path, &req.settings.java_override]
        .into_iter()
        .flatten()
    {
        line(&stat_or_none(own).unwrap_or_else(|| "other".to_owned()));
    }
    for jar in &installation.classpath {
        line(&format!("{} {}", jar.to_string_lossy(), stat(jar)?));
    }
    line(&stat(&installation.client_jar)?);
    // The profiles themselves (not the folders: a marker in them is written at every start).
    for id in [&installation.version.id, &req.version.id] {
        let dir = req.dirs.version_dir(id);
        line(&stat_or_none(&dir.join(format!("{id}.json")))?);
        line(&stat_or_none(&dir.join(format!("{id}.jar")))?);
    }
    // What a Forge or NeoForge installer made and no download brings back.
    if matches!(
        req.instance.loader.kind(),
        Some(crate::loaders::LoaderKind::Forge | crate::loaders::LoaderKind::NeoForge)
    ) {
        for made in crate::loaders::installer_outputs(req.dirs, &installation.version.id)? {
            line(&format!("{} {}", made.to_string_lossy(), stat(&made)?));
        }
    }
    line(&tree(&installation.natives_dir)?);
    line(&installation.game_assets.to_string_lossy());
    line(&stat(
        &req.dirs
            .assets()
            .join("indexes")
            .join(format!("{}.json", installation.asset_index)),
    )?);
    if let Some((config, template)) = &installation.logging {
        line(&format!("{} {template}", stat(config)?));
    }
    Some(hex::encode(Sha1::digest(text.as_bytes())))
}

fn nanos(meta: &fs::Metadata) -> Option<u128> {
    let modified = meta.modified().ok()?;
    Some(
        modified
            .duration_since(std::time::UNIX_EPOCH)
            .ok()?
            .as_nanos(),
    )
}

/// Size and modification time of a file that must be there.
fn stat(file: &Path) -> Option<String> {
    let meta = fs::metadata(file).ok()?;
    if !meta.is_file() {
        return None;
    }
    Some(format!("{} {}", meta.len(), nanos(&meta)?))
}

/// [`stat`], with a missing file told apart (`None` only when it can't be told).
fn stat_or_none(file: &Path) -> Option<String> {
    match fs::metadata(file) {
        Ok(meta) if meta.is_file() => Some(format!("{} {}", meta.len(), nanos(&meta)?)),
        Ok(_) => None,
        Err(e) if e.kind() == std::io::ErrorKind::NotFound => Some("none".to_owned()),
        Err(_) => None,
    }
}

/// Every entry of a folder (a missing folder is an empty one), sorted: name, size, time; a
/// folder inside by name only.
fn listing(dir: &Path) -> Option<String> {
    let mut lines = Vec::new();
    match fs::read_dir(dir) {
        Ok(entries) => {
            for entry in entries {
                let entry = entry.ok()?;
                let meta = fs::metadata(entry.path()).ok()?;
                let name = entry.file_name();
                let name = name.to_str()?;
                lines.push(if meta.is_file() {
                    format!("{name}\0{}\0{}", meta.len(), nanos(&meta)?)
                } else if meta.is_dir() {
                    format!("{name}\0folder")
                } else {
                    return None;
                });
            }
        }
        Err(e) if e.kind() == std::io::ErrorKind::NotFound => {}
        Err(_) => return None,
    }
    lines.sort_unstable();
    Some(format!("{}\n{}", lines.len(), lines.join("\n")))
}

/// A folder that must be there, with everything under it: relative name and size (the natives,
/// which are extracted again only when a size differs).
fn tree(dir: &Path) -> Option<String> {
    fn walk(dir: &Path, under: &str, depth: u32, lines: &mut Vec<String>) -> Option<()> {
        if depth > 8 {
            return None;
        }
        for entry in fs::read_dir(dir).ok()? {
            let entry = entry.ok()?;
            let meta = fs::metadata(entry.path()).ok()?;
            let name = format!("{under}/{}", entry.file_name().to_str()?);
            if meta.is_dir() {
                walk(&entry.path(), &name, depth + 1, lines)?;
            } else {
                lines.push(format!("{name}\0{}", meta.len()));
            }
        }
        Some(())
    }
    let mut lines = Vec::new();
    walk(dir, "", 0, &mut lines)?;
    lines.sort_unstable();
    Some(format!("{}\n{}", lines.len(), lines.join("\n")))
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::auth::Account;
    use crate::instances::Instance;
    use crate::settings::Settings;
    use crate::storage::DataDirs;
    use crate::versions::{VersionEntry, VersionKind};

    const UUID: &str = "11111111222233334444555555555555";

    /// A game folder with everything a finished preparation leaves, all made up.
    struct World {
        _dir: tempfile::TempDir,
        dirs: DataDirs,
        version: VersionEntry,
        instance: Instance,
        account: Account,
        settings: Settings,
        game_dir: PathBuf,
    }

    impl World {
        fn new() -> Self {
            let dir = tempfile::tempdir().unwrap();
            let dirs = DataDirs::new(dir.path().join("data"));
            let instance = Instance::arctic_default();
            let game_dir = instance.game_dir(&dirs);
            let mods = game_dir.join("mods");
            fs::create_dir_all(&mods).unwrap();
            fs::write(mods.join("sodium.jar"), b"sodium").unwrap();
            fs::write(mods.join("arctic-mod.jar"), b"client").unwrap();
            fs::write(mods.join("old.jar.disabled"), b"off").unwrap();
            let libs = dirs.libraries();
            fs::create_dir_all(&libs).unwrap();
            fs::write(libs.join("a.jar"), b"a").unwrap();
            fs::write(libs.join("b.jar"), b"b").unwrap();
            fs::create_dir_all(dirs.version_dir("26.2").join("natives")).unwrap();
            fs::write(dirs.version_dir("26.2").join("26.2.jar"), b"game").unwrap();
            fs::write(dir.path().join("java"), b"java").unwrap();
            fs::create_dir_all(dirs.assets().join("indexes")).unwrap();
            fs::write(dirs.assets().join("indexes").join("30.json"), b"{}").unwrap();
            super::super::files::mark_assets_verified(&dirs, "30");
            // An offline account: sealing a Microsoft token goes through state shared by the
            // whole process, which other tests look at.
            let account = Account {
                id: "a".into(),
                username: "Player".into(),
                uuid: UUID.into(),
                kind: crate::auth::AccountKind::Offline,
                arctic: None,
                guest: false,
                created_by_arctic: false,
            };
            Self {
                dirs,
                version: VersionEntry {
                    id: "26.2".into(),
                    kind: VersionKind::Release,
                    url: String::new(),
                    release_time: String::new(),
                    sha1: "abc".into(),
                },
                instance,
                account,
                settings: Settings::default(),
                game_dir,
                _dir: dir,
            }
        }

        fn req(&self) -> LaunchRequest<'_> {
            LaunchRequest {
                dirs: &self.dirs,
                version: &self.version,
                instance: &self.instance,
                account: &self.account,
                settings: &self.settings,
                bridge: None,
                copy: 0,
                quick_play: None,
            }
        }

        fn installation(&self) -> Installation {
            Installation {
                version: serde_json::from_str(
                    r#"{"id":"26.2","type":"release","mainClass":"net.minecraft.client.main.Main",
                    "javaVersion":{"component":"java-runtime-epsilon","majorVersion":25},
                    "arguments":{"game":["--username","${auth_player_name}","--accessToken","${auth_access_token}",
                        {"rules":[{"action":"allow","features":{"is_demo_user":true}}],"value":"--demo"},
                        {"rules":[{"action":"allow","os":{"name":"windows"}}],"value":["--a","--b"]}],
                      "jvm":["-cp","${classpath}"]},
                    "libraries":[{"name":"a:b:1","downloads":{"artifact":{"path":"a/b/1/b-1.jar","sha1":"x","size":1,"url":"u"}},
                        "natives":{"linux":"natives-linux"},"rules":[{"action":"allow"}],"extract":{"exclude":["META-INF/"]}}],
                    "assetIndex":{"id":"30","sha1":"s","size":2,"url":"u"},"assets":"30"}"#,
                )
                .unwrap(),
                java: self.dirs.root().parent().unwrap().join("java"),
                game_dir: self.game_dir.clone(),
                classpath: vec![
                    self.dirs.libraries().join("a.jar"),
                    self.dirs.libraries().join("b.jar"),
                ],
                client_jar: self.dirs.version_dir("26.2").join("26.2.jar"),
                natives_dir: self.dirs.version_dir("26.2").join("natives"),
                game_assets: self.dirs.assets(),
                asset_index: "30".into(),
                logging: None,
                later: None,
            }
        }

        fn remember(&self) {
            remember(&self.req(), &self.installation(), "26.2", true, false);
        }

        fn hit(&self) -> bool {
            lookup(&self.req(), &self.game_dir, false).is_some()
        }

        fn record(&self) -> PathBuf {
            path(&self.game_dir)
        }
    }

    #[test]
    fn an_unchanged_folder_starts_from_what_was_verified() {
        let world = World::new();
        assert!(!world.hit(), "nothing kept yet");
        world.remember();
        let cached = lookup(&world.req(), &world.game_dir, false).expect("unchanged");
        assert_eq!(cached.vanilla_id, "26.2");
        assert!(cached.share_session);
        assert_eq!(cached.mods, 2, "the jars that load, not the disabled one");
        let fresh = world.installation();
        assert_eq!(cached.installation.java, fresh.java);
        assert_eq!(cached.installation.classpath, fresh.classpath);
        assert_eq!(cached.installation.natives_dir, fresh.natives_dir);
        assert_eq!(
            serde_json::to_value(&cached.installation.version).unwrap(),
            serde_json::to_value(&fresh.version).unwrap(),
            "the profile reads back as it was"
        );
        // And again: a record that held is kept.
        assert!(world.hit());
    }

    #[test]
    fn the_command_line_built_from_a_kept_record_is_the_same_as_a_fresh_one() {
        let world = World::new();
        world.remember();
        let cached = lookup(&world.req(), &world.game_dir, false).unwrap();
        let from_cache = super::super::plan(&world.req(), &cached.installation);
        let fresh = super::super::plan(&world.req(), &world.installation());
        assert_eq!(from_cache.java, fresh.java);
        // The class list's log is named after the moment of each start.
        let stable = |args: &[String]| -> Vec<String> {
            args.iter()
                .filter(|arg| !arg.contains("class-load-"))
                .cloned()
                .collect()
        };
        assert_eq!(stable(&from_cache.args), stable(&fresh.args));
        // The account goes in when the command line is built, not from the record.
        assert!(from_cache.args.iter().any(|arg| arg == "Player"));
    }

    #[test]
    fn the_record_never_holds_the_account_or_its_tokens() {
        let world = World::new();
        world.remember();
        let text = fs::read_to_string(world.record()).unwrap();
        assert!(!text.contains("Player"), "not the player's name");
        assert!(!text.contains(UUID), "nor which account it is");
        assert!(text.contains("${auth_access_token}"), "only the template");
        // Nothing of the account, the settings or the command line has a place in it at all.
        let json: serde_json::Value = serde_json::from_str(&text).unwrap();
        let mut fields: Vec<&str> = json
            .as_object()
            .unwrap()
            .keys()
            .map(String::as_str)
            .collect();
        fields.sort_unstable();
        assert_eq!(
            fields,
            [
                "asset_index",
                "classpath",
                "client_jar",
                "fingerprint",
                "format",
                "game_assets",
                "game_dir",
                "java",
                "logging",
                "mods",
                "natives_dir",
                "runtime",
                "share_session",
                "vanilla_id",
                "verified_at",
                "version",
            ]
        );
    }

    /// Each of these must send the next start through a full preparation.
    #[test]
    fn any_change_to_what_it_depends_on_means_a_full_preparation() {
        type Change = (&'static str, fn(&mut World));
        let changes: [Change; 20] = [
            ("a mod added", |w| {
                fs::write(w.game_dir.join("mods/new.jar"), b"new").unwrap()
            }),
            ("a shader pack added", |w| {
                fs::create_dir_all(w.game_dir.join("shaderpacks")).unwrap();
                fs::write(w.game_dir.join("shaderpacks/pack.zip"), b"pack").unwrap()
            }),
            ("a mod removed", |w| {
                fs::remove_file(w.game_dir.join("mods/sodium.jar")).unwrap()
            }),
            ("a mod disabled", |w| {
                let mods = w.game_dir.join("mods");
                fs::rename(mods.join("sodium.jar"), mods.join("sodium.jar.disabled")).unwrap()
            }),
            ("a disabled mod removed", |w| {
                fs::remove_file(w.game_dir.join("mods/old.jar.disabled")).unwrap()
            }),
            ("a mod replaced by one of another size", |w| {
                fs::write(w.game_dir.join("mods/sodium.jar"), b"sodium 2").unwrap()
            }),
            ("a mod written again with the same size", |w| {
                let jar = w.game_dir.join("mods/sodium.jar");
                let later = std::time::SystemTime::now() + std::time::Duration::from_secs(5);
                let file = fs::File::options().write(true).open(jar).unwrap();
                file.set_modified(later).unwrap();
            }),
            ("the memory setting", |w| w.settings.max_memory_mb += 512),
            ("the JVM arguments", |w| {
                w.settings.extra_jvm_args = "-Dx=1".into()
            }),
            ("the resolution", |w| w.settings.window_width += 1),
            ("the client switched off", |w| {
                w.settings.play_with_client = !w.settings.play_with_client
            }),
            ("the instance's shaders switch", |w| {
                w.instance.shaders = true
            }),
            ("the instance's own JVM arguments", |w| {
                w.instance.jvm_args = "-Xss2m".into()
            }),
            ("another game version", |w| w.version.sha1 = "def".into()),
            ("another account", |w| {
                w.account.uuid = "99999999222233334444555555555555".into()
            }),
            ("a classpath file gone", |w| {
                fs::remove_file(w.dirs.libraries().join("b.jar")).unwrap()
            }),
            ("Java gone", |w| {
                fs::remove_file(w.dirs.root().parent().unwrap().join("java")).unwrap()
            }),
            ("the game's jar written again", |w| {
                fs::write(w.dirs.version_dir("26.2").join("26.2.jar"), b"game 2").unwrap()
            }),
            ("a Java of the player's own that appeared", |w| {
                let own = w.dirs.root().join("own-java");
                w.settings.java_override = Some(own);
            }),
            ("a native library added or removed", |w| {
                fs::write(w.dirs.version_dir("26.2").join("natives/x.so"), b"x").unwrap()
            }),
        ];
        for (what, change) in changes {
            let mut world = World::new();
            world.remember();
            assert!(world.hit(), "{what}: unchanged at first");
            change(&mut world);
            assert!(!world.hit(), "{what}");
            assert!(!world.record().exists(), "{what}: the record is gone");
        }
    }

    #[test]
    fn a_damaged_old_or_foreign_record_is_never_used() {
        let rewrite = |world: &World, change: &dyn Fn(&mut serde_json::Value)| {
            let mut json: serde_json::Value =
                serde_json::from_slice(&fs::read(world.record()).unwrap()).unwrap();
            change(&mut json);
            fs::write(world.record(), serde_json::to_vec(&json).unwrap()).unwrap();
        };
        let world = World::new();
        world.remember();
        fs::write(world.record(), b"{ not json").unwrap();
        assert!(!world.hit(), "damaged");
        world.remember();
        let whole = fs::read(world.record()).unwrap();
        fs::write(world.record(), &whole[..whole.len() / 2]).unwrap();
        assert!(!world.hit(), "cut off");
        world.remember();
        rewrite(&world, &|json| json["format"] = (FORMAT + 1).into());
        assert!(!world.hit(), "another format");
        world.remember();
        rewrite(&world, &|json| {
            json.as_object_mut().unwrap().remove("classpath");
        });
        assert!(!world.hit(), "a field missing");
        world.remember();
        rewrite(&world, &|json| {
            json["verified_at"] = (crate::auth::now_secs() - MAX_AGE_SECS - 1).into()
        });
        assert!(!world.hit(), "too old");
        world.remember();
        rewrite(&world, &|json| {
            json["verified_at"] = (crate::auth::now_secs() + 3600).into()
        });
        assert!(!world.hit(), "from the future (the clock was set back)");
        world.remember();
        rewrite(&world, &|json| json["fingerprint"] = "0000".into());
        assert!(!world.hit(), "another fingerprint");
        world.remember();
        rewrite(&world, &|json| json["game_dir"] = "/elsewhere".into());
        assert!(!world.hit(), "another folder");
        world.remember();
        assert!(world.hit());
    }

    #[test]
    fn pending_repairs_and_due_checks_go_through_a_full_preparation() {
        let world = World::new();
        world.remember();
        assert!(
            lookup(&world.req(), &world.game_dir, true).is_none(),
            "a library repair is waiting"
        );
        // A preparation that ran for a repair leaves no record either.
        remember(&world.req(), &world.installation(), "26.2", true, true);
        assert!(!world.record().exists());

        world.remember();
        fs::remove_file(world.dirs.assets().join(".verified-30")).unwrap();
        assert!(!world.hit(), "the assets were not checked recently");
        super::super::files::mark_assets_verified(&world.dirs, "30");

        world.remember();
        fs::write(
            world.game_dir.join("arctic-performance-state.json"),
            format!(
                r#"{{"game_version":"26.2","checked":{},"update_waiting":true}}"#,
                crate::auth::now_secs()
            ),
        )
        .unwrap();
        // The record itself changed, and a newer build is waiting.
        assert!(!world.hit());
        world.remember();
        assert!(!world.hit(), "an update is waiting to be installed");
        fs::write(
            world.game_dir.join("arctic-performance-state.json"),
            r#"{"game_version":"26.2","checked":1}"#,
        )
        .unwrap();
        world.remember();
        assert!(!world.hit(), "the weekly look at Modrinth is due");
    }

    #[test]
    fn a_second_copy_of_an_instance_never_uses_or_leaves_a_record() {
        let world = World::new();
        world.remember();
        let copy = LaunchRequest {
            copy: 1,
            ..world.req()
        };
        assert!(lookup(&copy, &world.game_dir, false).is_none());
        assert!(world.record().exists(), "the first copy's record stays");
        fs::remove_file(world.record()).unwrap();
        remember(&copy, &world.installation(), "26.2", true, false);
        assert!(!world.record().exists());
    }

    #[test]
    fn a_failed_game_forgets_the_record() {
        let world = World::new();
        world.remember();
        forget(&world.game_dir);
        assert!(!world.hit());
        // Nothing to forget is fine.
        forget(&world.game_dir);
    }

    #[test]
    fn only_a_game_seen_to_end_well_leaves_its_record_in_use() {
        let world = World::new();
        // Started and ended by itself with exit code 0: used again.
        world.remember();
        game_starting(&world.game_dir);
        game_ended(&world.game_dir, true);
        assert!(world.hit());
        // Crashed, or force closed.
        game_starting(&world.game_dir);
        game_ended(&world.game_dir, false);
        assert!(!world.record().exists());
        assert!(!world.hit());
        // Still running, or the launcher was closed before it ended: nobody saw how it went.
        world.remember();
        game_starting(&world.game_dir);
        assert!(!world.hit());
        assert!(!world.record().exists());
        assert!(!running(&world.game_dir).exists());
        // The full preparation after that counts again, whatever was left before it.
        world.remember();
        game_starting(&world.game_dir);
        world.remember();
        assert!(world.hit());
        // No record, nothing to mark.
        forget(&world.game_dir);
        game_starting(&world.game_dir);
        assert!(!running(&world.game_dir).exists());
    }

    #[test]
    fn the_install_marker_written_at_every_start_does_not_count_as_a_change() {
        let world = World::new();
        world.remember();
        // Another instance on the same game version marks it installed again.
        fs::write(world.dirs.version_dir("26.2").join(".installed"), b"again").unwrap();
        assert!(world.hit());
    }

    #[test]
    fn versions_with_loose_assets_in_the_game_folder_are_never_kept() {
        let world = World::new();
        let mut legacy = world.installation();
        legacy.game_assets = world.game_dir.join("resources");
        remember(&world.req(), &legacy, "1.5.2", false, false);
        assert!(!world.record().exists());
    }

    #[test]
    fn a_forge_profile_is_kept_only_with_what_its_installer_made() {
        let mut world = World::new();
        world.instance.builtin = false;
        world.instance.loader = crate::instances::Loader::Forge {
            version: "47.4.28".into(),
        };
        // No record of an install: can't be told, so nothing is kept.
        world.remember();
        assert!(!world.record().exists());
        let patched = world.dirs.shared().join("libraries/patched.jar");
        fs::write(&patched, b"patched").unwrap();
        let markers = world.dirs.meta().join("loaders");
        fs::create_dir_all(&markers).unwrap();
        fs::write(
            markers.join("forge-installer.json"),
            r#"{"profile_id":"26.2","files":["libraries/patched.jar"]}"#,
        )
        .unwrap();
        world.remember();
        assert!(world.hit());
        fs::remove_file(&patched).unwrap();
        assert!(!world.hit(), "a patched jar is gone");
    }
}
