//! The one-time, friendly notice shown when someone brings another game
//! *client* (LabyMod, Lunar, ...) into Arctic, and its optional, anonymous
//! "Why not Arctic?" answer. Other launchers (official, Prism, ...) are not
//! clients and never show it. Nothing here blocks or deletes anything.

use super::Launcher;

/// Longest "other" text kept (as in setup's "how did you hear" question).
pub const OTHER_MAX: usize = 60;

impl Launcher {
    /// A game client that competes with Arctic Client, as opposed to a launcher.
    pub fn is_client(self) -> bool {
        matches!(
            self,
            Launcher::LabyMod
                | Launcher::Lunar
                | Launcher::Feather
                | Launcher::Badlion
                | Launcher::FastClient
                | Launcher::SilentClient
        )
    }
}

/// The distinct clients among `launchers`, in first-seen order.
pub fn clients_among(launchers: impl IntoIterator<Item = Launcher>) -> Vec<Launcher> {
    let mut out: Vec<Launcher> = Vec::new();
    for l in launchers {
        if l.is_client() && !out.contains(&l) {
            out.push(l);
        }
    }
    out
}

/// Whether to show the notice: the player is bringing in a client and has
/// not seen it before.
pub fn should_show(already_seen: bool, launchers: impl IntoIterator<Item = Launcher>) -> bool {
    !already_seen && launchers.into_iter().any(Launcher::is_client)
}

/// Why someone isn't using Arctic (one pick, optional).
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum WhyNot {
    MissingFeature,
    ServerRequires,
    Performance,
    Habit,
    Other,
}

impl WhyNot {
    pub const ALL: [WhyNot; 5] = [
        WhyNot::MissingFeature,
        WhyNot::ServerRequires,
        WhyNot::Performance,
        WhyNot::Habit,
        WhyNot::Other,
    ];

    /// The id the server accepts.
    pub fn id(self) -> &'static str {
        match self {
            WhyNot::MissingFeature => "missing_feature",
            WhyNot::ServerRequires => "server_requires",
            WhyNot::Performance => "performance",
            WhyNot::Habit => "habit",
            WhyNot::Other => "other",
        }
    }
}

/// The anonymous answer: the reason, a few words for "other" and the kind
/// of client (`lunar`). No name, account, device or instance name.
pub fn payload(reason: WhyNot, other: &str, client: Launcher) -> serde_json::Value {
    let other = if reason == WhyNot::Other {
        other.trim().chars().take(OTHER_MAX).collect()
    } else {
        String::new()
    };
    serde_json::json!({ "reason": reason.id(), "other": other, "client": client.id() })
}

#[cfg(test)]
mod tests {
    use super::*;

    const LAUNCHERS: [Launcher; 11] = [
        Launcher::Official,
        Launcher::TLauncher,
        Launcher::SkLauncher,
        Launcher::Prism,
        Launcher::PolyMc,
        Launcher::MultiMc,
        Launcher::ModrinthApp,
        Launcher::AtLauncher,
        Launcher::GdLauncher,
        Launcher::GdLauncherLegacy,
        Launcher::Folder,
    ];

    #[test]
    fn only_competing_clients_count() {
        for c in [
            Launcher::LabyMod,
            Launcher::Lunar,
            Launcher::Feather,
            Launcher::Badlion,
            Launcher::FastClient,
            Launcher::SilentClient,
        ] {
            assert!(c.is_client(), "{c:?}");
        }
        for l in LAUNCHERS {
            assert!(!l.is_client(), "{l:?}");
            assert!(!should_show(false, [l]));
        }
    }

    #[test]
    fn shows_once() {
        let picked = [Launcher::Prism, Launcher::Lunar];
        assert!(should_show(false, picked));
        assert!(!should_show(true, picked));
        assert!(!should_show(false, [Launcher::Prism]));
        assert_eq!(
            clients_among([Launcher::Lunar, Launcher::Prism, Launcher::Lunar]),
            [Launcher::Lunar]
        );
    }

    #[test]
    fn answer_is_anonymous_and_capped() {
        let v = payload(
            WhyNot::Other,
            &format!("  {}  ", "x".repeat(200)),
            Launcher::Lunar,
        );
        let obj = v.as_object().unwrap();
        let mut keys: Vec<_> = obj.keys().map(String::as_str).collect();
        keys.sort_unstable();
        assert_eq!(keys, ["client", "other", "reason"]);
        assert_eq!(v["reason"], "other");
        assert_eq!(v["client"], "lunar");
        assert_eq!(v["other"].as_str().unwrap().chars().count(), OTHER_MAX);
        // Text only goes along with "other".
        let v = payload(WhyNot::Habit, "typed then switched", Launcher::LabyMod);
        assert_eq!(v["other"], "");
        assert_eq!(v["reason"], "habit");
    }
}
