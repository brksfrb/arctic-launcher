//! `mod-updates.json`: a small, bounded record of recent mod file changes, for crash reports.

use std::path::{Path, PathBuf};
use std::time::{SystemTime, UNIX_EPOCH};

use serde::{Deserialize, Serialize};

use super::InstalledMod;
use crate::Result;
use crate::storage::{load_json, save_json};

/// Entries kept on disk (newest last); older ones are dropped when new ones arrive.
const KEEP_ENTRIES: usize = 200;
/// Entries older than this are dropped when the file is rewritten.
const KEEP_SECS: u64 = 90 * 24 * 3600;
/// What a crash report shows: this recent, and at most this many.
const REPORT_SECS: u64 = 14 * 24 * 3600;
const REPORT_ENTRIES: usize = 50;

/// One mod whose file changed.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct Change {
    /// Seconds since the Unix epoch.
    pub at: u64,
    pub title: String,
    pub from_version: String,
    pub from_file: String,
    pub to_version: String,
    pub to_file: String,
}

#[derive(Debug, Default, Serialize, Deserialize)]
struct History {
    #[serde(default)]
    changes: Vec<Change>,
}

/// Path of an instance's update history.
pub fn history_path(instance_dir: &Path) -> PathBuf {
    instance_dir.join("mod-updates.json")
}

fn now() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map_or(0, |d| d.as_secs())
}

/// The changes `installed` makes over `before` (same project, different version or file).
pub(super) fn changes_between(
    before: &[InstalledMod],
    installed: &[InstalledMod],
    at: u64,
) -> Vec<Change> {
    installed
        .iter()
        .filter_map(|new| {
            let old = before.iter().find(|m| m.project_id == new.project_id)?;
            (old.version_id != new.version_id || old.file_name != new.file_name).then(|| Change {
                at,
                title: new.title.clone(),
                from_version: old.version_number.clone(),
                from_file: old.file_name.clone(),
                to_version: new.version_number.clone(),
                to_file: new.file_name.clone(),
            })
        })
        .collect()
}

/// Append `changes` to the history at `path`, dropping old and surplus entries.
pub(super) fn append(path: &Path, changes: Vec<Change>, now: u64) -> Result<()> {
    if changes.is_empty() {
        return Ok(());
    }
    let mut history: History = load_json(path).ok().flatten().unwrap_or_default();
    history.changes.extend(changes);
    history
        .changes
        .retain(|c| now.saturating_sub(c.at) <= KEEP_SECS);
    let surplus = history.changes.len().saturating_sub(KEEP_ENTRIES);
    history.changes.drain(..surplus);
    save_json(path, &history)
}

/// Record what an install changed; a history that can't be written never fails the install.
pub(super) fn record(index: &Path, before: &[InstalledMod], installed: &[InstalledMod]) {
    let now = now();
    let changes = changes_between(before, installed, now);
    let Some(dir) = index.parent() else { return };
    if let Err(e) = append(&history_path(dir), changes, now) {
        log::warn!("mod update history: {e}");
    }
}

/// The changes of the last two weeks recorded in the history file in `instance_dir` (oldest first).
pub fn recent(instance_dir: &Path) -> Vec<Change> {
    let history: History = load_json(&history_path(instance_dir))
        .ok()
        .flatten()
        .unwrap_or_default();
    let now = now();
    history
        .changes
        .into_iter()
        .filter(|c| now.saturating_sub(c.at) <= REPORT_SECS)
        .collect()
}

/// The report section's lines (oldest first) from the history file in `instance_dir`.
pub fn report_lines(instance_dir: &Path) -> String {
    let history: History = load_json(&history_path(instance_dir))
        .ok()
        .flatten()
        .unwrap_or_default();
    format_lines(&history.changes, now())
}

fn format_lines(changes: &[Change], now: u64) -> String {
    let recent: Vec<&Change> = changes
        .iter()
        .filter(|c| now.saturating_sub(c.at) <= REPORT_SECS)
        .collect();
    let skip = recent.len().saturating_sub(REPORT_ENTRIES);
    recent
        .into_iter()
        .skip(skip)
        .map(|c| {
            format!(
                "{} | {} | {} ({}) -> {} ({})\n",
                c.at, c.title, c.from_version, c.from_file, c.to_version, c.to_file
            )
        })
        .collect()
}

#[cfg(test)]
mod tests {
    use super::*;

    fn installed(project: &str, version: &str, file: &str) -> InstalledMod {
        InstalledMod {
            project_id: project.into(),
            version_id: format!("v-{version}"),
            title: project.to_uppercase(),
            version_number: version.into(),
            file_name: file.into(),
            icon_url: None,
            dependency: false,
        }
    }

    fn change(at: u64, n: usize) -> Change {
        Change {
            at,
            title: format!("m{n}"),
            from_version: "1".into(),
            from_file: "a.jar".into(),
            to_version: "2".into(),
            to_file: "b.jar".into(),
        }
    }

    #[test]
    fn only_replaced_mods_are_recorded() {
        let before = [
            installed("a", "1", "a-1.jar"),
            installed("b", "1", "b-1.jar"),
        ];
        let after = [
            installed("a", "2", "a-2.jar"),
            installed("b", "1", "b-1.jar"),
            installed("new", "1", "new-1.jar"),
        ];
        let changes = changes_between(&before, &after, 100);
        assert_eq!(changes.len(), 1);
        assert_eq!(changes[0].title, "A");
        assert_eq!(
            (changes[0].from_file.as_str(), changes[0].to_file.as_str()),
            ("a-1.jar", "a-2.jar")
        );
    }

    #[test]
    fn history_is_persisted_bounded_and_rotated() {
        let dir = tempfile::tempdir().unwrap();
        let path = history_path(dir.path());
        let now = 10_000_000_000;
        append(&path, vec![change(now - KEEP_SECS - 1, 0)], now).unwrap();
        append(&path, vec![change(now - 5, 1)], now).unwrap();
        let h: History = load_json(&path).unwrap().unwrap();
        assert_eq!(h.changes.len(), 1, "entries past the retention are dropped");

        let many: Vec<Change> = (0..KEEP_ENTRIES + 30).map(|i| change(now, i)).collect();
        append(&path, many, now).unwrap();
        let h: History = load_json(&path).unwrap().unwrap();
        assert_eq!(h.changes.len(), KEEP_ENTRIES);
        assert_eq!(
            h.changes.last().unwrap().title,
            format!("m{}", KEEP_ENTRIES + 29)
        );

        // No changes writes nothing.
        let other = dir.path().join("none.json");
        append(&other, Vec::new(), now).unwrap();
        assert!(!other.exists());
    }

    #[test]
    fn report_lines_show_recent_entries_only() {
        let now = 10_000_000_000;
        let mut list = vec![change(now - REPORT_SECS - 1, 999)];
        list.extend((0..REPORT_ENTRIES + 5).map(|i| change(now - 10, i)));
        let text = format_lines(&list, now);
        assert_eq!(text.lines().count(), REPORT_ENTRIES);
        assert!(!text.contains("m999"));
        assert!(!text.contains("| m0 |"));
        assert!(text.contains("| m54 | 1 (a.jar) -> 2 (b.jar)"));
        assert_eq!(format_lines(&[], now), "");
    }
}
