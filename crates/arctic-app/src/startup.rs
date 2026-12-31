//! Command-line flags of the GUI, for shortcuts and `arctic open`:
//!
//! ```text
//! arctic-launcher.exe [--instance|--launch-instance <id> | --launch <version|latest>] [--account <name|uuid>]
//!                     [--tab <play|accounts|instances|skins|together|logs|settings|about>] [--no-intro]
//!                     [--profile <name|id>]
//! ```
//! Unknown flags are ignored so old shortcuts never stop the app starting.

use crate::app::Tab;

pub enum LaunchRequest {
    Instance(String),
    Version(String),
}

#[derive(Debug, Default, Clone, PartialEq, Eq)]
pub struct StartupOptions {
    /// Launch this instance by its stable id.
    pub instance: Option<String>,
    /// Launch this version as soon as the version list is loaded.
    pub launch: Option<String>,
    /// Account to make active first (username, UUID or id).
    pub account: Option<String>,
    pub tab: Option<Tab>,
    pub no_intro: bool,
    /// Profile to open (name or id).
    pub profile: Option<String>,
    /// Start hidden in the tray (the updater restarting a launcher that was hidden).
    pub hidden: bool,
    /// Open straight to the uninstall confirmation dialog (Windows Apps & Features).
    pub uninstall: bool,
}

impl StartupOptions {
    pub fn parse(args: impl IntoIterator<Item = String>) -> Self {
        let mut opts = Self::default();
        let mut args = args.into_iter();
        while let Some(arg) = args.next() {
            match arg.as_str() {
                "--instance" | "--launch-instance" => opts.instance = args.next(),
                "--launch" => opts.launch = args.next(),
                "--account" => opts.account = args.next(),
                "--tab" => opts.tab = args.next().as_deref().and_then(parse_tab),
                "--no-intro" => opts.no_intro = true,
                "--profile" => opts.profile = args.next(),
                "--hidden" => opts.hidden = true,
                "--uninstall" => opts.uninstall = true,
                // Read by single_instance (taking over from the updated launcher).
                crate::single_instance::REPLACE_FLAG => {}
                // Read by main (the tray-only process).
                crate::tray_host::FLAG => {}
                other => log::warn!("ignoring unknown argument {other}"),
            }
        }
        opts
    }

    pub fn launch_request(&self) -> Option<LaunchRequest> {
        if let Some(id) = &self.instance {
            Some(LaunchRequest::Instance(id.clone()))
        } else {
            self.launch.clone().map(LaunchRequest::Version)
        }
    }
}

fn parse_tab(name: &str) -> Option<Tab> {
    match name.to_ascii_lowercase().as_str() {
        "play" => Some(Tab::Play),
        "accounts" => Some(Tab::Accounts),
        "instances" => Some(Tab::Instances),
        "servers" => Some(Tab::Servers),
        "discover" => Some(Tab::Discover),
        "bedrock" => Some(Tab::Bedrock),
        "skins" => Some(Tab::Skins),
        "together" => Some(Tab::Together),
        "chat" => Some(Tab::Chat),
        "logs" => Some(Tab::Logs),
        "screenshots" => Some(Tab::Screenshots),
        "stats" => Some(Tab::Stats),
        "settings" => Some(Tab::Settings),
        "about" => Some(Tab::About),
        _ => None,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn parse(args: &[&str]) -> StartupOptions {
        StartupOptions::parse(args.iter().map(|s| s.to_string()))
    }

    #[test]
    fn parses_all_flags() {
        let o = parse(&[
            "--launch",
            "1.21",
            "--account",
            "Steve",
            "--tab",
            "Logs",
            "--no-intro",
        ]);
        assert_eq!(o.launch.as_deref(), Some("1.21"));
        assert_eq!(o.account.as_deref(), Some("Steve"));
        assert_eq!(o.tab, Some(Tab::Logs));
        assert!(o.no_intro);
    }

    #[test]
    fn launch_instance_is_an_alias_of_instance() {
        let o = parse(&["--launch-instance", "my-pack", "--no-intro"]);
        assert_eq!(o.instance.as_deref(), Some("my-pack"));
        assert!(matches!(o.launch_request(), Some(LaunchRequest::Instance(id)) if id == "my-pack"));
        assert_eq!(parse(&["--instance", "a"]).instance.as_deref(), Some("a"));
    }

    #[test]
    fn tolerates_junk() {
        let o = parse(&["--bogus", "--tab", "nope", "--launch"]);
        assert_eq!(o, StartupOptions::default());
    }

    #[test]
    fn instance_takes_precedence_over_version() {
        let o = parse(&["--junk", "--instance", "my-instance", "--launch", "latest"]);
        assert_eq!(o.instance.as_deref(), Some("my-instance"));
        assert!(
            matches!(o.launch_request(), Some(LaunchRequest::Instance(id)) if id == "my-instance")
        );
    }
}
