//! The host with real processes: a shell script stands in for Java.

use super::config::tests::new_server;
use super::*;

/// A host in a temporary folder that never downloads.
pub fn test_host() -> (tempfile::TempDir, Host) {
    let dir = tempfile::tempdir().unwrap();
    let host = Host::build(
        DataDirs::new(dir.path()),
        Arc::new(tunnel::LocalOnly),
        false,
    );
    (dir, host)
}

#[test]
fn servers_come_back_after_a_restart_and_deleted_ones_do_not() {
    let (dir, host) = test_host();
    let a = host.create(&new_server("Alpha")).unwrap();
    let b = host.create(&new_server("Beta")).unwrap();
    let folder = host.folder(&a.config.id).unwrap();
    assert_eq!(
        std::fs::read_to_string(folder.join("eula.txt"))
            .unwrap()
            .lines()
            .last(),
        Some("eula=true")
    );
    let properties = std::fs::read_to_string(folder.join("server.properties")).unwrap();
    assert!(properties.contains("server-port=25565\n"), "{properties}");
    host.delete(&b.config.id).unwrap();
    assert!(host.view(&b.config.id).is_err());
    let again = Host::build(
        DataDirs::new(dir.path()),
        Arc::new(tunnel::LocalOnly),
        false,
    );
    let names: Vec<String> = again.list().into_iter().map(|s| s.config.name).collect();
    assert_eq!(names, ["Alpha"]);
}

#[test]
fn nothing_is_made_without_the_eula() {
    let (_dir, host) = test_host();
    let refused = NewServer {
        eula_accepted: false,
        ..new_server("x")
    };
    assert!(host.create(&refused).is_err());
    assert!(!host.0.root.exists());
}

#[test]
fn a_port_is_kept_apart_from_the_other_servers() {
    let (_dir, host) = test_host();
    let a = host.create(&new_server("A")).unwrap().config;
    let b = host.create(&new_server("B")).unwrap().config;
    let taken = Fields {
        server_port: a.port,
        ..host.fields(&b.id).unwrap()
    };
    assert!(host.set_fields(&b.id, &taken).is_err());
    assert!(
        host.set_raw_properties(&b.id, &format!("server-port={}", a.port))
            .is_err()
    );
    assert_eq!(host.view(&b.id).unwrap().config.port, b.port);
    host.set_raw_properties(&b.id, "server-port=25700").unwrap();
    assert_eq!(host.view(&b.id).unwrap().config.port, 25700);
}

#[cfg(unix)]
mod processes {
    use super::*;
    use std::os::unix::fs::PermissionsExt;

    /// Answers like a server. `trap` keeps SIGTERM from ending it.
    const SERVER: &str = r#"#!/bin/sh
echo "[12:00:00 INFO]: Starting minecraft server"
mkdir -p world; echo data > world/level.dat
echo '[12:00:00 INFO]: Done (0.1s)! For help, type "help"'
while read -r line; do
  case "$line" in
    stop) echo "Stopping the server"; exit 0;;
    "save-all flush") echo "[12:00:00 INFO]: Saved the game";;
    crash) exit 3;;
    join) echo "[12:00:00 INFO]: Steve[/127.0.0.1:5000] logged in with entity id 1 at (0, 0, 0)"
      echo "[12:00:00 INFO]: Steve joined the game";;
    leave) echo "[12:00:00 INFO]: Steve left the game";;
    "op Steve") echo '[{"uuid":"u","name":"Steve","level":4}]' > ops.json;;
    "deop Steve") echo '[]' > ops.json;;
    *) echo "got: $line";;
  esac
done
"#;

    /// A server whose files are all there, with `script` as its Java.
    fn ready(host: &Host, dir: &Path, script: &str) -> String {
        let config = host.create(&new_server("Test")).unwrap().config;
        let port = std::net::TcpListener::bind("127.0.0.1:0")
            .unwrap()
            .local_addr()
            .unwrap()
            .port();
        host.set_raw_properties(&config.id, &format!("server-port={port}"))
            .unwrap();
        let server = host.server(&config.id).unwrap();
        std::fs::write(server.dir.join("server.jar"), b"jar").unwrap();
        lock(&server.config).build = Some("1".into());
        // Installed metadata and a runtime with its marker: nothing is looked up online.
        let dirs = DataDirs::new(dir);
        let version = dirs.version_dir("1.21.8");
        std::fs::create_dir_all(&version).unwrap();
        std::fs::write(
            version.join("1.21.8.json"),
            br#"{"id":"1.21.8","type":"release","releaseTime":"2025-07-17","mainClass":"Main",
                "javaVersion":{"component":"test-java","majorVersion":21}}"#,
        )
        .unwrap();
        crate::versions::mark_installed(&dirs, "1.21.8").unwrap();
        let runtime = dirs.runtimes().join("test-java");
        let java = crate::java::java_executable(&runtime);
        std::fs::create_dir_all(java.parent().unwrap()).unwrap();
        std::fs::write(&java, script).unwrap();
        std::fs::set_permissions(&java, std::fs::Permissions::from_mode(0o755)).unwrap();
        std::fs::write(runtime.join(".arctic-runtime"), "a".repeat(40)).unwrap();
        config.id
    }

    fn wait(host: &Host, id: &str, what: &str, done: impl Fn(&ServerView) -> bool) {
        for _ in 0..400 {
            if done(&host.view(id).unwrap()) {
                return;
            }
            std::thread::sleep(Duration::from_millis(25));
        }
        let lines: Vec<_> = host.console(id, 0).unwrap();
        panic!("never {what}: {:?} {lines:?}", host.view(id).unwrap());
    }

    fn wait_for(host: &Host, id: &str, state: State) {
        wait(host, id, &format!("{state:?}"), |v| v.stats.state == state);
    }

    fn printed(host: &Host, id: &str, text: &str) -> bool {
        host.console(id, 0)
            .unwrap()
            .iter()
            .any(|l| l.text.contains(text))
    }

    fn offline_host() -> (tempfile::TempDir, Host) {
        test_host()
    }

    #[test]
    fn a_server_starts_answers_restarts_and_stops() {
        let (dir, host) = offline_host();
        let id = ready(&host, dir.path(), SERVER);
        host.start(&id).unwrap();
        assert!(host.start(&id).is_err(), "twice");
        assert!(host.delete(&id).is_err(), "while it runs");
        wait_for(&host, &id, State::Running);
        assert!(host.any_active() && any_active());
        host.command(&id, "/say hi").unwrap();
        assert!(host.command(&id, "a\nstop").is_err());
        wait(&host, &id, "answered", |_| {
            printed(&host, &id, "got: say hi")
        });
        wait(&host, &id, "measured", |v| v.stats.ram_mb > 0);

        // The running server is asked to write its world out, and to go on afterwards.
        let backup = host.backup(&id).unwrap();
        wait(&host, &id, "resumed", |_| {
            printed(&host, &id, "got: save-on")
        });
        assert!(printed(&host, &id, "got: save-off"));
        assert!(host.restore_backup(&id, &backup.name).is_err(), "running");

        host.restart(&id).unwrap();
        wait(&host, &id, "restarted", |v| {
            v.stats.state == State::Running
                && host
                    .console(&id, 0)
                    .unwrap()
                    .iter()
                    .filter(|l| l.text.contains("Done ("))
                    .count()
                    == 2
        });
        host.stop(&id).unwrap();
        wait_for(&host, &id, State::Offline);
        assert_eq!(host.view(&id).unwrap().error, None);
        host.restore_backup(&id, &backup.name).unwrap();
        host.delete(&id).unwrap();
        assert!(host.start(&id).is_err());
    }

    #[test]
    fn players_usage_and_lists_follow_the_running_server() {
        let (dir, host) = offline_host();
        let id = ready(&host, dir.path(), SERVER);
        host.start(&id).unwrap();
        wait_for(&host, &id, State::Running);
        let names =
            |v: &ServerView| -> Vec<String> { v.players.iter().map(|p| p.name.clone()).collect() };
        host.command(&id, "join").unwrap();
        wait(&host, &id, "joined", |v| names(v) == ["Steve"]);
        host.command(&id, "leave").unwrap();
        wait(&host, &id, "left", |v| v.players.is_empty());
        wait(&host, &id, "sampled", |_| {
            host.history(&id).unwrap().iter().any(|s| s.ram_mb > 0)
        });

        // The server changes its own list; the file is not written behind its back.
        let ops = access::List::Ops;
        host.change_list(&id, ops, "Steve", "", true).unwrap();
        assert!(printed(&host, &id, "> op Steve"));
        assert_eq!(host.listed(&id, ops).unwrap()[0].name, "Steve");
        host.change_list(&id, ops, "Steve", "", false).unwrap();
        assert!(host.listed(&id, ops).unwrap().is_empty());

        // A new port counts from the next start; until then the old one is right.
        let old = host.view(&id).unwrap().active_port;
        let settings = Settings {
            port: Some(26123),
            ..Settings::default()
        };
        host.update(&id, &settings).unwrap();
        let view = host.view(&id).unwrap();
        assert_eq!((view.active_port, view.config.port), (old, 26123));
        assert_eq!(view.join_address, format!("localhost:{old}"));

        host.command(&id, "join").unwrap();
        wait(&host, &id, "joined again", |v| names(v) == ["Steve"]);
        host.kill(&id).unwrap();
        wait_for(&host, &id, State::Offline);
        let view = host.view(&id).unwrap();
        assert!(view.players.is_empty() && host.history(&id).unwrap().is_empty());
        assert_eq!(view.active_port, 26123);
    }

    #[test]
    fn a_crash_is_reported_and_a_kill_is_not() {
        let (dir, host) = offline_host();
        let id = ready(&host, dir.path(), SERVER);
        host.start(&id).unwrap();
        wait_for(&host, &id, State::Running);
        host.command(&id, "crash").unwrap();
        wait_for(&host, &id, State::Offline);
        let error = host.view(&id).unwrap().error.unwrap();
        assert!(error.contains("(3)"), "{error}");

        host.start(&id).unwrap();
        wait_for(&host, &id, State::Running);
        host.kill(&id).unwrap();
        wait_for(&host, &id, State::Offline);
        assert_eq!(host.view(&id).unwrap().error, None);
    }

    #[test]
    fn shutdown_waits_for_the_server_to_save() {
        let (dir, host) = offline_host();
        let slow = SERVER.replace(
            "echo \"Stopping the server\"",
            "sleep 1; echo saved > saved.txt",
        );
        let id = ready(&host, dir.path(), &slow);
        host.start(&id).unwrap();
        wait_for(&host, &id, State::Running);
        host.shutdown();
        assert!(host.folder(&id).unwrap().join("saved.txt").is_file());
        wait_for(&host, &id, State::Offline);
    }

    #[test]
    fn a_taken_port_is_explained() {
        let (dir, host) = offline_host();
        let id = ready(&host, dir.path(), SERVER);
        let blocker = std::net::TcpListener::bind("0.0.0.0:0").unwrap();
        let port = blocker.local_addr().unwrap().port();
        host.set_raw_properties(&id, &format!("server-port={port}"))
            .unwrap();
        host.start(&id).unwrap();
        wait_for(&host, &id, State::Offline);
        let error = host.view(&id).unwrap().error.unwrap();
        assert!(error.contains(&port.to_string()), "{error}");
    }
}
