//! Runs a real local server and its web panel in a scratch folder, for checking by hand:
//!
//! `cargo run -p arctic-core --example self_host -- <folder> [software] [version]`
//!
//! Creates the server when the folder has none, starts it, tries a command, a backup and a restart,
//! prints the panel's address and serves until Enter is pressed (`--check`: until the checks are
//! done). Accepts the Minecraft EULA for that folder.

use std::time::{Duration, Instant};

use arctic_core::self_host::panel::Panel;
use arctic_core::self_host::{Host, NewServer, Software, State};
use arctic_core::storage::DataDirs;

fn main() {
    env_logger::init();
    let (flags, args): (Vec<String>, Vec<String>) = std::env::args()
        .skip(1)
        .partition(|arg| arg.starts_with("--"));
    let folder = args.first().expect("a scratch folder");
    let software = args
        .get(1)
        .map_or(Software::Paper, |s| Software::from_id(s).expect("software"));
    let host = Host::new(DataDirs::new(folder));
    let id = match host.list().first() {
        Some(server) => server.config.id.clone(),
        None => {
            let versions = host.versions(software).expect("versions");
            println!("{} versions, newest {:?}", versions.len(), versions.first());
            let new = NewServer {
                name: "Check".into(),
                software,
                mc_version: args.get(2).unwrap_or(&versions[0]).clone(),
                ram_mb: 1536,
                cpu_percent_cap: 25,
                eula_accepted: true,
                port: None,
            };
            host.create(&new).expect("created").config.id
        }
    };
    let panel = Panel::start(host.clone(), Box::new(strings)).expect("panel");
    println!("panel: {}", panel.url(Some(&id)));
    host.start(&id).expect("start");
    wait(&host, &id, State::Running);
    host.command(&id, "list").expect("command");
    std::thread::sleep(Duration::from_secs(3));
    println!("{:?}", host.view(&id).expect("view").stats);
    println!("backup: {:?}", host.backup(&id).expect("backup"));
    if flags.iter().any(|f| f == "--check") {
        host.restart(&id).expect("restart");
        std::thread::sleep(Duration::from_millis(500));
        wait(&host, &id, State::Running);
    } else {
        let _ = std::io::stdin().read_line(&mut String::new());
    }
    let stopping = Instant::now();
    host.shutdown();
    println!("stopped in {:.1?}", stopping.elapsed());
    for line in host.console(&id, 0).expect("console") {
        println!("  {}", line.text);
    }
}

/// The launcher's English texts.
fn strings() -> serde_json::Value {
    let mut all = serde_json::Map::new();
    for area in [
        include_str!("../../arctic-app/locales/en/hosting.json"),
        include_str!("../../arctic-app/locales/en/common.json"),
        include_str!("../../arctic-app/locales/en/core.json"),
        include_str!("../../arctic-app/locales/en/nav.json"),
    ] {
        let area: serde_json::Map<_, _> = serde_json::from_str(area).expect("a flat object");
        all.extend(area);
    }
    all.into()
}

fn wait(host: &Host, id: &str, state: State) {
    let started = Instant::now();
    loop {
        let view = host.view(id).expect("view");
        if view.stats.state == state {
            println!("{state:?} after {:.1?}", started.elapsed());
            return;
        }
        if let Some(error) = view.error {
            for line in host.console(id, 0).expect("console") {
                eprintln!("  {}", line.text);
            }
            panic!("{error}");
        }
        std::thread::sleep(Duration::from_millis(100));
    }
}
