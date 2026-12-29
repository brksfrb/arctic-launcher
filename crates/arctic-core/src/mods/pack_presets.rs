//! Named Resource Pack Presets: save an ordered stack of enabled resource packs
//! (e.g. "PvP", "SMP", "Vanilla+") and apply it in one click. Kept in the game
//! folder (`config/arctic-pack-presets.json`).

use std::path::{Path, PathBuf};

use serde::{Deserialize, Serialize};

use crate::Result;
use crate::storage::{load_json, save_json};

const FILE: &str = "config/arctic-pack-presets.json";
pub const MAX_NAME: usize = 32;

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct PackPreset {
    pub name: String,
    /// Ordered resource pack file names (bottom-to-top priority, matching `options.txt`).
    pub packs: Vec<String>,
}

#[derive(Debug, Clone, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(default)]
pub struct PackPresets {
    pub presets: Vec<PackPreset>,
}

fn path(game_dir: &Path) -> PathBuf {
    game_dir.join(FILE)
}

fn clean(name: &str) -> String {
    name.split_whitespace()
        .collect::<Vec<_>>()
        .join(" ")
        .chars()
        .take(MAX_NAME)
        .collect()
}

impl PackPresets {
    pub fn load(game_dir: &Path) -> Self {
        load_json::<Self>(&path(game_dir))
            .ok()
            .flatten()
            .unwrap_or_default()
    }

    pub fn save(&self, game_dir: &Path) -> Result<()> {
        save_json(&path(game_dir), self)
    }

    /// Save or update a preset by name (case-insensitive match updates in place).
    /// Returns the normalized preset name, or `None` if the name is empty.
    pub fn upsert(&mut self, name: &str, packs: Vec<String>) -> Option<String> {
        let name = clean(name);
        if name.is_empty() {
            return None;
        }
        if let Some(existing) = self
            .presets
            .iter_mut()
            .find(|p| p.name.eq_ignore_ascii_case(&name))
        {
            existing.name = name.clone();
            existing.packs = packs;
        } else {
            self.presets.push(PackPreset {
                name: name.clone(),
                packs,
            });
            self.presets
                .sort_by(|a, b| a.name.to_lowercase().cmp(&b.name.to_lowercase()));
        }
        Some(name)
    }

    pub fn remove(&mut self, name: &str) -> bool {
        let before = self.presets.len();
        self.presets.retain(|p| !p.name.eq_ignore_ascii_case(name));
        self.presets.len() != before
    }

    /// Name of the preset whose ordered pack list matches `active`, if any.
    pub fn active_match(&self, active: &[String]) -> Option<&str> {
        self.presets
            .iter()
            .find(|p| p.packs == active)
            .map(|p| p.name.as_str())
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn upsert_match_and_remove_presets() {
        let dir = tempfile::tempdir().unwrap();
        let mut presets = PackPresets::default();
        assert_eq!(presets.upsert("   ", vec!["a.zip".into()]), None);

        assert_eq!(
            presets.upsert("  PvP   Pack  ", vec!["lowfire.zip".into(), "sky.zip".into()]),
            Some("PvP Pack".into())
        );
        presets.save(dir.path()).unwrap();

        let loaded = PackPresets::load(dir.path());
        assert_eq!(
            loaded.active_match(&["lowfire.zip".into(), "sky.zip".into()]),
            Some("PvP Pack")
        );
        assert_eq!(
            loaded.active_match(&["sky.zip".into(), "lowfire.zip".into()]),
            None
        );

        let mut loaded = loaded;
        assert!(loaded.remove("pvp pack"));
        assert!(loaded.presets.is_empty());
    }
}
