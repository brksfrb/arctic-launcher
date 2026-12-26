//! Local servers: Minecraft servers that run on this PC, started and looked after by the launcher.
//!
//! [`Host`] is the one entry point; the launcher's Servers page and the web panel ([`panel`]) both
//! drive it. Each server lives in `<data>/local-servers/<id>/` with its manifest `server.json`
//! ([`config`]). Nothing here blocks for long except what says so: starting and downloading run on
//! threads of their own and show up in [`ServerView`].

mod addons;
mod backups;
pub mod config;
pub mod console;
mod guard;
mod jvm;
pub mod panel;
pub mod properties;
mod server;
mod software;
pub mod subdomain;
pub mod tunnel;

use std::path::{Path, PathBuf};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

use serde::Serialize;

pub use addons::{Addon, MAX_UPLOAD_BYTES};
pub use backups::Backup;
pub use config::{CpuPriority, JvmPreset, NewServer, ServerConfig, Settings, Software};
pub use console::Line;
pub use properties::Fields;
pub use server::{Activity, STOP_WAIT, State, Stats, any_active};
pub use software::versions;

use crate::error::IoContext;
use crate::mods::SearchPage;
use crate::storage::DataDirs;
use crate::{Error, ProgressInfo, Result, system};
use console::Console;
use properties::Properties;
use server::{Server, lock};
use tunnel::{TunnelClient, TunnelState};

/// A deleted server's folder until it is gone.
const TRASH: &str = ".deleted-";

/// Everything a page needs to show a server.
#[derive(Debug, Clone, Serialize)]
pub struct ServerView {
    #[serde(flatten)]
    pub config: ServerConfig,
    pub stats: Stats,
    pub activity: Option<Activity>,
    /// Why it stopped or couldn't start.
    pub error: Option<String>,
    pub local_address: String,
    /// What works right now: the public name once its tunnel is up, `localhost` until then.
    pub join_address: String,
    pub tunnel: TunnelState,
    /// "plugins", "mods" or nothing.
    pub addons_dir: Option<&'static str>,
}

pub(crate) struct Inner {
    dirs: DataDirs,
    root: PathBuf,
    servers: Mutex<Vec<Arc<Server>>>,
    tunnel: Arc<dyn TunnelClient>,
    /// Download a new server's files right away. Tests don't.
    prefetch: bool,
}

/// All local servers of this launcher. Cheap to clone.
#[derive(Clone)]
pub struct Host(Arc<Inner>);

impl Host {
    pub fn new(dirs: DataDirs) -> Self {
        Self::with_tunnel(dirs, Arc::new(tunnel::RelayClient::default()))
    }

    pub fn with_tunnel(dirs: DataDirs, tunnel: Arc<dyn TunnelClient>) -> Self {
        Self::build(dirs, tunnel, true)
    }

    fn build(dirs: DataDirs, tunnel: Arc<dyn TunnelClient>, prefetch: bool) -> Self {
        let root = config::servers_root(&dirs);
        sweep_trash(&root);
        let servers = config::load_all(&root)
            .into_iter()
            .map(|c| Arc::new(Server::new(root.join(&c.id), c)))
            .collect();
        Self(Arc::new(Inner {
            dirs,
            root,
            servers: Mutex::new(servers),
            tunnel,
            prefetch,
        }))
    }

    fn server(&self, id: &str) -> Result<Arc<Server>> {
        lock(&self.0.servers)
            .iter()
            .find(|s| s.id == id)
            .cloned()
            .ok_or_else(no_server)
    }

    // ------------------------------------------------------------ the list

    pub fn list(&self) -> Vec<ServerView> {
        let servers = lock(&self.0.servers).clone();
        servers.iter().map(|s| self.0.view(s)).collect()
    }

    pub fn view(&self, id: &str) -> Result<ServerView> {
        Ok(self.0.view(&*self.server(id)?))
    }

    /// Minecraft versions `software` can be made for, newest first. Asks the network.
    pub fn versions(&self, software: Software) -> Result<Vec<String>> {
        software::versions(&self.0.dirs, software)
    }

    /// Make a server. Its files download in the background; starting it waits for them.
    pub fn create(&self, new: &NewServer) -> Result<ServerView> {
        let server = {
            // Held throughout, so two servers made at once get different ports.
            let mut servers = lock(&self.0.servers);
            let others: Vec<ServerConfig> = servers.iter().map(|s| s.config()).collect();
            let config = ServerConfig::create(new, &others, system::total_memory_mb())?;
            let dir = self.0.root.join(&config.id);
            std::fs::create_dir_all(&dir).at(&dir)?;
            let written = properties::write_defaults(
                &dir.join(properties::FILE),
                &config.name,
                config.port,
                &config.mc_version,
            )
            .and_then(|()| server::write_eula(&dir))
            .and_then(|()| config.save(&dir));
            if let Err(e) = written {
                let _ = std::fs::remove_dir_all(&dir);
                return Err(e);
            }
            let server = Arc::new(Server::new(dir, config));
            servers.push(Arc::clone(&server));
            server
        };
        if self.0.prefetch {
            let (inner, server) = (Arc::clone(&self.0), Arc::clone(&server));
            std::thread::spawn(move || {
                let _files = lock(&server.files);
                if let Err(e) = server.prepare(&inner) {
                    log::warn!("local server {}: not downloaded yet: {e}", server.id);
                    lock(&server.live).error = Some(e.to_string());
                }
            });
        }
        Ok(self.0.view(&server))
    }

    /// Change settings; they apply the next time the server starts.
    pub fn update(&self, id: &str, settings: &Settings) -> Result<ServerView> {
        let server = self.server(id)?;
        {
            let mut config = lock(&server.config);
            let changed = config.with(settings, system::total_memory_mb())?;
            changed.save(&server.dir)?;
            *config = changed;
        }
        Ok(self.0.view(&server))
    }

    /// Delete a stopped server with its worlds and backups.
    pub fn delete(&self, id: &str) -> Result<()> {
        let server = self.server(id)?;
        let _files = server.files.try_lock().map_err(|_| server::in_use())?;
        let mut servers = lock(&self.0.servers);
        server.retire()?;
        // Renamed first: that works for the whole folder or not at all.
        let trash = self.0.root.join(format!("{TRASH}{id}"));
        if let Err(e) = std::fs::rename(&server.dir, &trash) {
            server.unretire();
            return Err(Error::io(&server.dir, e));
        }
        servers.retain(|s| s.id != id);
        drop(servers);
        std::thread::spawn(move || {
            if let Err(e) = std::fs::remove_dir_all(&trash) {
                log::warn!("{} is left over: {e}", trash.display());
            }
        });
        Ok(())
    }

    /// The server's folder.
    pub fn folder(&self, id: &str) -> Result<PathBuf> {
        Ok(self.server(id)?.dir.clone())
    }

    // --------------------------------------------------------- the process

    /// Start in the background; [`ServerView`] shows how it goes.
    pub fn start(&self, id: &str) -> Result<()> {
        self.server(id)?.start(&self.0)
    }

    /// Ask the server to save and stop; it is ended after [`STOP_WAIT`].
    pub fn stop(&self, id: &str) -> Result<()> {
        self.server(id)?.stop(false);
        Ok(())
    }

    pub fn restart(&self, id: &str) -> Result<()> {
        let server = self.server(id)?;
        if server.state() == State::Offline {
            return server.start(&self.0);
        }
        server.stop(true);
        Ok(())
    }

    /// End the server at once; what it had not saved is lost.
    pub fn kill(&self, id: &str) -> Result<()> {
        self.server(id)?.kill();
        Ok(())
    }

    pub fn command(&self, id: &str, text: &str) -> Result<()> {
        self.server(id)?.command(text)
    }

    /// The kept console lines after `seq` (0: all of them).
    pub fn console(&self, id: &str, seq: u64) -> Result<Vec<Line>> {
        Ok(self.server(id)?.console.since(seq))
    }

    pub(crate) fn with_console<R>(&self, id: &str, look: impl FnOnce(&Console) -> R) -> Result<R> {
        Ok(look(&self.server(id)?.console))
    }

    pub fn any_active(&self) -> bool {
        lock(&self.0.servers)
            .iter()
            .any(|s| s.state() != State::Offline)
    }

    /// Stop every server and wait until they have saved. For the launcher's end: it blocks for up
    /// to [`STOP_WAIT`] and a little more.
    pub fn shutdown(&self) {
        let servers = lock(&self.0.servers).clone();
        for server in &servers {
            server.stop(false);
        }
        // A start that is still downloading has no process and nothing to save.
        let wait = |most: Duration| {
            let until = Instant::now() + most;
            while servers.iter().any(|s| s.has_process()) {
                if Instant::now() >= until {
                    return false;
                }
                std::thread::sleep(Duration::from_millis(50));
            }
            true
        };
        if !wait(STOP_WAIT + Duration::from_secs(8)) {
            for server in &servers {
                server.kill();
            }
            wait(Duration::from_secs(3));
        }
    }

    // -------------------------------------------------- server.properties

    pub fn fields(&self, id: &str) -> Result<Fields> {
        let server = self.server(id)?;
        let file = Properties::load(&server.dir.join(properties::FILE))?;
        Ok(Fields::read(&file, server.config().port))
    }

    pub fn raw_properties(&self, id: &str) -> Result<String> {
        Ok(Properties::load(&self.server(id)?.dir.join(properties::FILE))?.text())
    }

    /// Change the known settings and leave the rest of the file alone. The server reads the file
    /// when it starts.
    pub fn set_fields(&self, id: &str, fields: &Fields) -> Result<()> {
        fields.check()?;
        let server = self.server(id)?;
        let path = server.dir.join(properties::FILE);
        let mut file = Properties::load(&path)?;
        self.0.set_port(&server, fields.server_port)?;
        fields.write(&mut file, &server.config().mc_version);
        file.save(&path)
    }

    pub fn set_raw_properties(&self, id: &str, text: &str) -> Result<()> {
        let server = self.server(id)?;
        if let Some(port) = Properties::parse(text).get("server-port") {
            let port = port
                .trim()
                .parse()
                .map_err(|_| Error::Other("server-port is not a port.".into()))?;
            self.0.set_port(&server, port)?;
        }
        properties::save_raw(&server.dir.join(properties::FILE), text)
    }

    // ------------------------------------------------------ plugins, mods

    pub fn addons(&self, id: &str) -> Result<Vec<Addon>> {
        let server = self.server(id)?;
        addons::list(&server.config(), &server.dir)
    }

    pub fn add_addon(&self, id: &str, name: &str, from: &mut dyn std::io::Read) -> Result<()> {
        let server = self.server(id)?;
        addons::add(&server.config(), &server.dir, name, from)
    }

    /// Copy a jar from this PC into the server.
    pub fn add_addon_file(&self, id: &str, file: &Path) -> Result<()> {
        let name = file
            .file_name()
            .and_then(|n| n.to_str())
            .ok_or_else(|| Error::Other("That file name can't be used.".into()))?;
        self.add_addon(id, name, &mut std::fs::File::open(file).at(file)?)
    }

    pub fn toggle_addon(&self, id: &str, name: &str) -> Result<bool> {
        let server = self.server(id)?;
        addons::toggle(&server.config(), &server.dir, name)
    }

    pub fn delete_addon(&self, id: &str, name: &str) -> Result<()> {
        let server = self.server(id)?;
        addons::delete(&server.config(), &server.dir, name)
    }

    /// Search Modrinth for what the server can run. Asks the network.
    pub fn search_addons(&self, id: &str, text: &str) -> Result<SearchPage> {
        addons::search(&self.server(id)?.config(), text)
    }

    /// Install from Modrinth with dependencies; blocks until done. Returns the titles.
    pub fn install_addon(&self, id: &str, project: &str) -> Result<Vec<String>> {
        let server = self.server(id)?;
        let _files = server.files.try_lock().map_err(|_| server::in_use())?;
        let _busy = server.busy("Installing from Modrinth");
        let show = |p: ProgressInfo<'_>| server.show(&p);
        addons::install(&server.config(), &server.dir, project, &show)
    }

    // ------------------------------------------------------------ backups

    pub fn backups(&self, id: &str) -> Result<Vec<Backup>> {
        Ok(backups::list(&self.server(id)?.dir))
    }

    /// Pack the worlds; blocks until done.
    pub fn backup(&self, id: &str) -> Result<Backup> {
        self.server(id)?.backup()
    }

    pub fn restore_backup(&self, id: &str, name: &str) -> Result<()> {
        self.server(id)?.restore(name)
    }

    pub fn delete_backup(&self, id: &str, name: &str) -> Result<()> {
        backups::delete(&self.server(id)?.dir, name)
    }
}

impl Inner {
    fn view(&self, server: &Server) -> ServerView {
        let config = server.config();
        let tunnel = self.tunnel.state(&server.id);
        let live = lock(&server.live);
        ServerView {
            stats: live.stats,
            activity: live.activity.clone(),
            error: live.error.clone(),
            local_address: format!("localhost:{}", config.port),
            join_address: tunnel::join_address(&tunnel, &config.subdomain, config.port),
            tunnel,
            addons_dir: config.software.addons_dir(),
            config,
        }
    }

    /// Move a server to `port` in its manifest, unless another local server has it.
    fn set_port(&self, server: &Server, port: u16) -> Result<()> {
        // The list stays locked: two servers can't take the same port at once.
        let servers = lock(&self.servers);
        let all: Vec<ServerConfig> = servers.iter().map(|s| s.config()).collect();
        config::check_port(port, Some(&server.id), &all)?;
        let mut config = lock(&server.config);
        if config.port != port {
            let changed = ServerConfig {
                port,
                ..config.clone()
            };
            changed.save(&server.dir)?;
            *config = changed;
        }
        Ok(())
    }
}

fn no_server() -> Error {
    Error::Other("That server no longer exists.".into())
}

/// Folders of deleted servers that could not be removed at the time.
fn sweep_trash(root: &Path) {
    let Ok(entries) = std::fs::read_dir(root) else {
        return;
    };
    let left: Vec<PathBuf> = entries
        .flatten()
        .filter(|e| e.file_name().to_string_lossy().starts_with(TRASH))
        .map(|e| e.path())
        .collect();
    if !left.is_empty() {
        std::thread::spawn(move || {
            for dir in left {
                let _ = std::fs::remove_dir_all(dir);
            }
        });
    }
}

#[cfg(test)]
mod tests;
