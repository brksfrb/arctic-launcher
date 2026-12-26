//! A server's manifest (`server.json`): what runs it and how much of the PC it may use.

use std::path::{Path, PathBuf};

use serde::{Deserialize, Serialize};

use super::{jvm, subdomain};
use crate::storage::{DataDirs, load_json, save_json};
use crate::{Error, Result};

pub const DEFAULT_PORT: u16 = 25565;
pub const DEFAULT_RAM_MB: u32 = 2048;
pub const MIN_RAM_MB: u32 = 512;
pub const DEFAULT_CPU_PERCENT: u8 = 80;
pub const MIN_CPU_PERCENT: u8 = 10;
pub const MAX_EXTRA_PORTS: usize = 2;
const MAX_NAME_CHARS: usize = 48;
const MANIFEST: &str = "server.json";

/// What the server runs.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, Serialize, Deserialize)]
#[serde(rename_all = "lowercase")]
pub enum Software {
    Paper,
    Purpur,
    Fabric,
    Vanilla,
}

impl Software {
    pub const ALL: [Self; 4] = [Self::Paper, Self::Purpur, Self::Fabric, Self::Vanilla];

    pub fn label(self) -> &'static str {
        match self {
            Self::Paper => "Paper",
            Self::Purpur => "Purpur",
            Self::Fabric => "Fabric",
            Self::Vanilla => "Vanilla",
        }
    }

    pub fn id(self) -> &'static str {
        match self {
            Self::Paper => "paper",
            Self::Purpur => "purpur",
            Self::Fabric => "fabric",
            Self::Vanilla => "vanilla",
        }
    }

    pub fn from_id(id: &str) -> Option<Self> {
        Self::ALL.into_iter().find(|s| s.id() == id)
    }

    /// The folder its add-ons go in; vanilla has none.
    pub fn addons_dir(self) -> Option<&'static str> {
        match self {
            Self::Paper | Self::Purpur => Some("plugins"),
            Self::Fabric => Some("mods"),
            Self::Vanilla => None,
        }
    }
}

/// How the server competes with other programs for the CPU.
#[derive(Debug, Clone, Copy, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum CpuPriority {
    Low,
    /// Behind the game and everything else that is open.
    #[default]
    BelowNormal,
    Normal,
}

impl CpuPriority {
    pub const ALL: [Self; 3] = [Self::Low, Self::BelowNormal, Self::Normal];
}

/// Which garbage collector flags Java gets.
#[derive(Debug, Clone, Copy, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum JvmPreset {
    /// Aikar's G1 flags.
    #[default]
    Aikar,
    /// Generational ZGC (Java 21 and newer; older Java gets Aikar's flags).
    Zgc,
    /// Only the memory limits.
    Basic,
}

impl JvmPreset {
    pub const ALL: [Self; 3] = [Self::Aikar, Self::Zgc, Self::Basic];
}


/// An extra UDP port allocation forwarded through the Arctic relay (e.g. Simple Voice Chat, GeyserMC).
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct ExtraPort {
    pub id: String,
    pub local_port: u16,
    #[serde(default)]
    pub note: String,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct ServerConfig {
    pub id: String,
    pub name: String,
    pub software: Software,
    pub mc_version: String,
    pub port: u16,
    pub ram_mb: u32,
    /// Share of the whole CPU, 10 to 100.
    pub cpu_percent_cap: u8,
    #[serde(default)]
    pub cpu_priority: CpuPriority,
    #[serde(default)]
    pub eula_accepted: bool,
    /// Unix seconds.
    pub created_at: u64,
    /// The whole join name, e.g. `frost-wolf-42.arcticlauncher.com`.
    pub subdomain: String,
    /// Back the world up before every start.
    #[serde(default)]
    pub auto_backup: bool,
    #[serde(default)]
    pub jvm_preset: JvmPreset,
    /// Java arguments of the player's own, after the preset's.
    #[serde(default)]
    pub jvm_args: String,
    /// The downloaded server build; `None` until the first download is done.
    #[serde(default)]
    pub build: Option<String>,
    /// Extra UDP port allocations forwarded through the relay.
    #[serde(default)]
    pub extra_ports: Vec<ExtraPort>,
}

/// What the "Create server" form asks for.
#[derive(Debug, Clone, Deserialize)]
pub struct NewServer {
    pub name: String,
    pub software: Software,
    pub mc_version: String,
    #[serde(default = "default_ram")]
    pub ram_mb: u32,
    #[serde(default = "default_cpu")]
    pub cpu_percent_cap: u8,
    /// The player ticked the Minecraft EULA box.
    #[serde(default)]
    pub eula_accepted: bool,
    /// `None`: the first free one from 25565 up.
    #[serde(default)]
    pub port: Option<u16>,
}

fn default_ram() -> u32 {
    DEFAULT_RAM_MB
}

fn default_cpu() -> u8 {
    DEFAULT_CPU_PERCENT
}

/// The settings that can change after a server was made; they apply at its next start.
#[derive(Debug, Clone, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(default)]
pub struct Settings {
    pub name: Option<String>,
    pub ram_mb: Option<u32>,
    pub cpu_percent_cap: Option<u8>,
    pub cpu_priority: Option<CpuPriority>,
    pub jvm_preset: Option<JvmPreset>,
    pub jvm_args: Option<String>,
    /// Applied by [`Host::update`](super::Host::update): no other server may have it.
    pub port: Option<u16>,
    pub auto_backup: Option<bool>,
}

impl ServerConfig {
    /// A checked manifest for `new`. `others`: the servers there are, for a free port and name.
    pub(super) fn create(
        new: &NewServer,
        others: &[ServerConfig],
        total_ram_mb: Option<u64>,
    ) -> Result<Self> {
        if !new.eula_accepted {
            return Err(Error::Other(
                "Accept the Minecraft EULA to create a server.".into(),
            ));
        }
        let name = check_name(&new.name)?;
        if !valid_version(&new.mc_version) {
            return Err(Error::Other("Pick a Minecraft version.".into()));
        }
        check_ram(new.ram_mb, total_ram_mb)?;
        check_cpu(new.cpu_percent_cap)?;
        let port = match new.port {
            Some(port) => check_port(port, None, others).map(|()| port)?,
            None => free_port(others)?,
        };
        let taken: Vec<&str> = others.iter().map(|s| s.subdomain.as_str()).collect();
        Ok(Self {
            id: new_id(&name),
            name,
            software: new.software,
            mc_version: new.mc_version.clone(),
            port,
            ram_mb: new.ram_mb,
            cpu_percent_cap: new.cpu_percent_cap,
            cpu_priority: CpuPriority::default(),
            eula_accepted: true,
            created_at: crate::auth::now_secs(),
            subdomain: subdomain::generate(&taken),
            auto_backup: false,
            jvm_preset: JvmPreset::default(),
            jvm_args: String::new(),
            build: None,
            extra_ports: Vec::new(),
        })
    }

    /// `settings` applied, or the first problem with them.
    pub(super) fn with(&self, settings: &Settings, total_ram_mb: Option<u64>) -> Result<Self> {
        let mut out = self.clone();
        if let Some(name) = &settings.name {
            out.name = check_name(name)?;
        }
        if let Some(ram) = settings.ram_mb {
            check_ram(ram, total_ram_mb)?;
            out.ram_mb = ram;
        }
        if let Some(cpu) = settings.cpu_percent_cap {
            check_cpu(cpu)?;
            out.cpu_percent_cap = cpu;
        }
        out.cpu_priority = settings.cpu_priority.unwrap_or(out.cpu_priority);
        out.jvm_preset = settings.jvm_preset.unwrap_or(out.jvm_preset);
        if let Some(args) = &settings.jvm_args {
            out.jvm_args = jvm::check_args(args)?;
        }
        out.auto_backup = settings.auto_backup.unwrap_or(out.auto_backup);
        Ok(out)
    }

    pub(super) fn save(&self, dir: &Path) -> Result<()> {
        save_json(&dir.join(MANIFEST), self)
    }
}

/// `<data>/local-servers`.
pub fn servers_root(dirs: &DataDirs) -> PathBuf {
    dirs.root().join("local-servers")
}

/// Every readable manifest under `root`. The folder's name is the id, whatever the file says.
pub(super) fn load_all(root: &Path) -> Vec<ServerConfig> {
    let Ok(entries) = std::fs::read_dir(root) else {
        return Vec::new();
    };
    let mut out: Vec<ServerConfig> = entries
        .flatten()
        .filter_map(|entry| {
            let id = entry.file_name().into_string().ok()?;
            // A deleted server on its way out.
            if id.starts_with('.') {
                return None;
            }
            match load_json::<ServerConfig>(&entry.path().join(MANIFEST)) {
                Ok(config) => config.map(|c| ServerConfig { id, ..c }),
                Err(e) => {
                    log::warn!("local server {id}: unreadable manifest: {e}");
                    None
                }
            }
        })
        .collect();
    out.sort_by(|a, b| (a.created_at, &a.id).cmp(&(b.created_at, &b.id)));
    out
}

/// A folder name from the server's name, with a random end so names may repeat.
fn new_id(name: &str) -> String {
    let mut slug = String::new();
    for c in name.chars() {
        if c.is_ascii_alphanumeric() {
            slug.push(c.to_ascii_lowercase());
        } else if !slug.is_empty() && !slug.ends_with('-') {
            slug.push('-');
        }
        if slug.len() >= 24 {
            break;
        }
    }
    let slug = slug.trim_end_matches('-');
    let slug = if slug.is_empty() { "server" } else { slug };
    let random = uuid::Uuid::new_v4().simple().to_string();
    format!("{slug}-{}", &random[..6])
}

fn check_name(name: &str) -> Result<String> {
    let name = name.trim();
    if name.is_empty() || name.chars().any(char::is_control) {
        return Err(Error::Other("Give the server a name.".into()));
    }
    if name.chars().count() > MAX_NAME_CHARS {
        return Err(Error::Other(format!(
            "The server's name can have at most {MAX_NAME_CHARS} characters."
        )));
    }
    Ok(name.to_owned())
}

/// Version ids end up in URLs: only what Mojang uses in them.
pub(super) fn valid_version(version: &str) -> bool {
    !version.is_empty()
        && version.len() <= 40
        && !version.contains("..")
        && version
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || matches!(b, b'.' | b'-' | b'_'))
}

fn check_ram(ram_mb: u32, total_mb: Option<u64>) -> Result<()> {
    if ram_mb < MIN_RAM_MB {
        return Err(Error::Other(format!(
            "A server needs at least {MIN_RAM_MB} MB of memory."
        )));
    }
    if total_mb.is_some_and(|total| u64::from(ram_mb) > total) {
        return Err(Error::Other(
            "That is more memory than this computer has.".into(),
        ));
    }
    Ok(())
}

/// Worth a warning: the server would get over half of this computer's memory.
pub fn ram_is_risky(ram_mb: u32, total_mb: Option<u64>) -> bool {
    total_mb.is_some_and(|total| u64::from(ram_mb) > total / 2)
}


pub(super) fn sanitize_port_note(raw: &str) -> String {
    raw.trim().chars().take(48).collect()
}

pub(super) fn validate_extra_port(local_port: u16, existing: &[ExtraPort]) -> Result<()> {
    if local_port < 1024 {
        return Err(Error::Other("Use a port from 1024 to 65535.".into()));
    }
    if existing.len() >= MAX_EXTRA_PORTS {
        return Err(Error::Other(format!(
            "Up to {MAX_EXTRA_PORTS} extra UDP ports are supported per server."
        )));
    }
    if existing.iter().any(|p| p.local_port == local_port) {
        return Err(Error::Other(format!(
            "UDP port {local_port} is already allocated for this server."
        )));
    }
    Ok(())
}

fn check_cpu(percent: u8) -> Result<()> {
    if !(MIN_CPU_PERCENT..=100).contains(&percent) {
        return Err(Error::Other(format!(
            "The CPU limit goes from {MIN_CPU_PERCENT}% to 100%."
        )));
    }
    Ok(())
}

/// `port` can be used by the server `own` (`None`: a new one).
pub(super) fn check_port(port: u16, own: Option<&str>, all: &[ServerConfig]) -> Result<()> {
    if port < 1024 {
        return Err(Error::Other("Use a port from 1024 to 65535.".into()));
    }
    match all
        .iter()
        .find(|s| s.port == port && own != Some(s.id.as_str()))
    {
        Some(other) => Err(Error::Other(format!(
            "Port {port} is already used by your server \"{}\".",
            other.name
        ))),
        None => Ok(()),
    }
}

/// The first port from 25565 up that no other local server has.
fn free_port(others: &[ServerConfig]) -> Result<u16> {
    (DEFAULT_PORT..=u16::MAX)
        .find(|port| others.iter().all(|s| s.port != *port))
        .ok_or_else(|| Error::Other("No free port is left.".into()))
}

#[cfg(test)]
pub(super) mod tests {
    use super::*;

    pub fn new_server(name: &str) -> NewServer {
        NewServer {
            name: name.into(),
            software: Software::Paper,
            mc_version: "1.21.8".into(),
            ram_mb: DEFAULT_RAM_MB,
            cpu_percent_cap: DEFAULT_CPU_PERCENT,
            eula_accepted: true,
            port: None,
        }
    }

    #[test]
    fn a_server_needs_the_eula_a_name_and_sane_limits() {
        let ok = new_server("Survival");
        assert!(ServerConfig::create(&ok, &[], Some(16_000)).is_ok());
        for bad in [
            NewServer {
                eula_accepted: false,
                ..ok.clone()
            },
            NewServer {
                name: "  ".into(),
                ..ok.clone()
            },
            NewServer {
                ram_mb: 100,
                ..ok.clone()
            },
            NewServer {
                ram_mb: 32_000,
                ..ok.clone()
            },
            NewServer {
                cpu_percent_cap: 5,
                ..ok.clone()
            },
            NewServer {
                cpu_percent_cap: 101,
                ..ok.clone()
            },
            NewServer {
                mc_version: "../../etc".into(),
                ..ok.clone()
            },
            NewServer {
                port: Some(80),
                ..ok.clone()
            },
        ] {
            assert!(
                ServerConfig::create(&bad, &[], Some(16_000)).is_err(),
                "{bad:?}"
            );
        }
    }

    #[test]
    fn ports_do_not_collide() {
        let a = ServerConfig::create(&new_server("A"), &[], None).unwrap();
        let b = ServerConfig::create(&new_server("B"), std::slice::from_ref(&a), None).unwrap();
        assert_eq!((a.port, b.port), (25565, 25566));
        let all = [a.clone(), b];
        assert!(check_port(25566, Some(&a.id), &all).is_err());
        assert!(check_port(25565, Some(&a.id), &all).is_ok());
    }

    #[test]
    fn ids_are_safe_folder_names() {
        for name in ["../../x", "CON", "Ünïcode ❄", "a/b\\c:d", "...", "日本"] {
            let id = new_id(name);
            assert!(
                id.bytes().all(|b| b.is_ascii_alphanumeric() || b == b'-') && !id.starts_with('-'),
                "{id}"
            );
        }
    }

    #[test]
    fn the_manifest_survives_a_round_trip_and_a_broken_one_is_skipped() {
        let dir = tempfile::tempdir().unwrap();
        let config = ServerConfig::create(&new_server("A"), &[], None).unwrap();
        let home = dir.path().join(&config.id);
        config.save(&home).unwrap();
        std::fs::create_dir_all(dir.path().join("broken")).unwrap();
        std::fs::write(dir.path().join("broken").join(MANIFEST), b"{").unwrap();
        assert_eq!(load_all(dir.path()), vec![config]);
    }

    #[test]
    fn over_half_the_memory_is_a_warning() {
        assert!(!ram_is_risky(4096, Some(8192)));
        assert!(ram_is_risky(4608, Some(8192)));
        assert!(!ram_is_risky(4608, None));
    }
}
