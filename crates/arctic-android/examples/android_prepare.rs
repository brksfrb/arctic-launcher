//! Prepares a launch with an offline account and writes the Android launch file, for the qemu
//! harness (android/scripts/qemu-run.sh):
//! `cargo run -p arctic-android --features offline-accounts --example android_prepare --
//!  <data-dir> <version|latest> <java-home> <natives-dir> [softpipe|zink]`
//! `ARCTIC_PREPARE_INSTANCE=<id or name>` prepares that instance instead of the Arctic one.
use arctic_android::{PrepareOptions, Runtime, prepare};
use arctic_core::auth::offline;
use arctic_core::storage::DataDirs;

fn main() -> Result<(), String> {
    let a: Vec<String> = std::env::args().skip(1).collect();
    let [data, version, java_home, natives, ..] = a.as_slice() else {
        return Err(
            "usage: android_prepare <data-dir> <version> <java-home> <natives> [driver]".into(),
        );
    };
    let dirs = DataDirs::new(data);
    let runtime = Runtime {
        java_home: java_home.into(),
        natives: natives.into(),
        tmp_dir: dirs.root().join("tmp"),
        gallium_driver: a.get(4).cloned().unwrap_or_else(|| "zink".into()),
        force_gl: false,
        lwjgl: None,
        lwjgl2: None,
        sdl: None,
    };
    let account = offline::create("ArcticTester").map_err(|e| e.to_string())?;
    let options = PrepareOptions {
        version: Some(version.clone()),
        instance: std::env::var("ARCTIC_PREPARE_INSTANCE").ok(),
        ..PrepareOptions::default()
    };
    let p = prepare(&dirs, &options, &account, &runtime, &|_| {})?;
    println!("launch file: {}", p.launch_file.display());
    println!("log: {}", p.log_file.display());
    println!("game dir: {}", p.game_dir.display());
    Ok(())
}
