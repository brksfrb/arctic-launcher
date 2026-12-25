//! A real launch preparation without internet: a temporary data root holding everything a
//! Fabric instance needs, every URL pointing at a remote host that this offline launch refuses.
//! No Java process, user data or network (not even loopback) is used.

use super::repair_tests::jar_with_class;
use super::*;
use crate::instances::Loader;
use crate::storage::save_json;
use crate::versions::VersionKind;
use serde_json::json;
use sha1::{Digest, Sha1};

fn sha1(bytes: &[u8]) -> String {
    hex::encode(Sha1::digest(bytes))
}

/// Never reached: an offline launch refuses it before any lookup.
const REMOTE: &str = "https://offline-test.invalid/file";

struct Cached {
    _temp: tempfile::TempDir,
    dirs: DataDirs,
    entry: VersionEntry,
    instance: Instance,
    library: PathBuf,
}

/// A Fabric 1.21.4 instance whose files were all downloaded by an earlier launch.
fn cached_fabric_instance() -> Cached {
    let temp = tempfile::tempdir().unwrap();
    let dirs = DataDirs::new(temp.path());
    dirs.ensure().unwrap();
    let index = br#"{"objects":{}}"#;
    fs::create_dir_all(dirs.assets().join("indexes")).unwrap();
    fs::write(dirs.assets().join("indexes/test.json"), index).unwrap();
    let client = jar_with_class("net/minecraft/client/main/Main.class");
    let loader_jar = jar_with_class("net/fabricmc/loader/impl/launch/knot/KnotClient.class");
    let version = "1.21.4";
    let vanilla = json!({
        "id": version, "mainClass": "net.minecraft.client.main.Main",
        "arguments": {"jvm": ["-cp", "${classpath}"],
                      "game": ["--username", "${auth_player_name}"]},
        "javaVersion": {"component": "java-runtime-delta", "majorVersion": 21},
        "assetIndex": {"id": "test", "url": REMOTE, "sha1": sha1(index), "size": index.len()},
        "downloads": {"client": {"url": REMOTE, "sha1": sha1(&client), "size": client.len()}},
        "libraries": []
    });
    let library = "net.fabricmc:fabric-loader:0.19.5";
    let loader_id = "fabric-loader-0.19.5-1.21.4";
    let profile = json!({
        "id": loader_id, "inheritsFrom": version,
        "mainClass": "net.fabricmc.loader.impl.launch.knot.KnotClient",
        "libraries": [{
            "name": library, "url": "https://offline-test.invalid/maven/",
            "sha1": sha1(&loader_jar), "size": loader_jar.len(),
        }],
    });
    fs::create_dir_all(dirs.version_dir(loader_id)).unwrap();
    save_json(
        &dirs
            .version_dir(loader_id)
            .join(format!("{loader_id}.json")),
        &profile,
    )
    .unwrap();
    fs::create_dir_all(dirs.version_dir(version)).unwrap();
    let version_json = dirs.version_dir(version).join(format!("{version}.json"));
    save_json(&version_json, &vanilla).unwrap();
    fs::write(
        dirs.version_dir(version).join(format!("{version}.jar")),
        client,
    )
    .unwrap();
    let jar = dirs
        .libraries()
        .join(crate::versions::maven_path(library).unwrap());
    fs::create_dir_all(jar.parent().unwrap()).unwrap();
    fs::write(&jar, loader_jar).unwrap();
    let java = temp.path().join("java.exe");
    fs::write(&java, b"not executed").unwrap();
    let instance = Instance {
        id: "offline-test".into(),
        loader: Loader::Fabric {
            version: "0.19.5".into(),
        },
        arctic_mod: false,
        performance: false,
        own_settings: true,
        java_path: Some(java),
        builtin: false,
        ..Instance::arctic_default()
    };
    let entry = VersionEntry {
        id: version.into(),
        kind: VersionKind::Release,
        url: REMOTE.into(),
        release_time: String::new(),
        sha1: crate::net::sha1_file(&version_json).unwrap(),
    };
    Cached {
        _temp: temp,
        dirs,
        entry,
        instance,
        library: jar,
    }
}

fn prepare_offline(cached: &Cached) -> Result<LaunchPlan> {
    prepare_offline_with(cached, None)
}

fn prepare_offline_with(
    cached: &Cached,
    late_account: Option<&dyn LateAccount>,
) -> Result<LaunchPlan> {
    let account = crate::auth::offline::create("OfflineTest").unwrap();
    let settings = Settings::default();
    prepare(
        &LaunchRequest {
            dirs: &cached.dirs,
            version: &cached.entry,
            instance: &cached.instance,
            account: &account,
            late_account,
            settings: &settings,
            bridge: None,
            copy: 0,
            quick_play: None,
        },
        &|_| {},
    )
}

#[test]
fn a_cached_fabric_instance_launches_offline_from_disk() {
    let cached = cached_fabric_instance();
    let offline = crate::net::offline::assume_offline();
    let plan = prepare_offline(&cached);
    drop(offline);
    let plan = plan.unwrap();
    let library = cached.library.to_str().unwrap();
    assert!(
        plan.args.iter().any(|arg| arg.contains(library)),
        "{:?}",
        plan.args
    );
    assert!(
        plan.args
            .iter()
            .any(|arg| arg == "net.fabricmc.loader.impl.launch.knot.KnotClient"),
        "{:?}",
        plan.args
    );
    // The launch's answer ended with it: this thread is back online.
    assert!(!crate::net::offline::is_offline());
}

#[test]
fn a_file_never_downloaded_says_to_connect_once() {
    let cached = cached_fabric_instance();
    fs::remove_file(&cached.library).unwrap();
    let offline = crate::net::offline::assume_offline();
    let result = prepare_offline(&cached);
    drop(offline);
    assert!(matches!(result, Err(Error::NeedsInternet)), "{result:?}");
}

/// A login refresh that ends only once the game's files have been gone through.
struct Late<'a> {
    cached: &'a Cached,
    ok: bool,
    asked: std::sync::atomic::AtomicU32,
}

impl LateAccount for Late<'_> {
    fn wait(&self) -> Result<Account> {
        self.asked
            .fetch_add(1, std::sync::atomic::Ordering::Relaxed);
        let installed = crate::versions::installed_versions(&self.cached.dirs);
        assert!(installed.contains(&self.cached.entry.id), "asked too early");
        match self.ok {
            true => crate::auth::offline::create("Refreshed"),
            false => Err(Error::Auth("sign in again".into())),
        }
    }
}

#[test]
fn files_are_prepared_while_the_login_is_refreshed() {
    let cached = cached_fabric_instance();
    let prepare = |ok| {
        let late = Late {
            cached: &cached,
            ok,
            asked: Default::default(),
        };
        let offline = crate::net::offline::assume_offline();
        let plan = prepare_offline_with(&cached, Some(&late));
        drop(offline);
        assert_eq!(late.asked.into_inner(), 1);
        plan
    };
    // The game gets the refreshed login, never the one the launch began with.
    let args = prepare(true).unwrap().args;
    let name = args.iter().position(|arg| arg == "--username").unwrap();
    assert_eq!(args[name + 1], "Refreshed");
    // A refresh that failed ends the launch, however ready the files are.
    let failed = prepare(false);
    assert!(matches!(failed, Err(Error::Auth(_))), "{failed:?}");
}
