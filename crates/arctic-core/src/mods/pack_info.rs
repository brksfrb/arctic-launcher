//! What the installed packs are, for the preview cards of an instance's pack list: the Modrinth
//! project of each zipped pack (from the install index, else by SHA-1), with its name, summary
//! and icon, and a resource pack's own `pack.png` for those Modrinth doesn't know.

use std::collections::HashMap;
use std::io::Read;
use std::path::Path;

use super::packs::PackKind;
use super::{identify, modrinth, pack_index};
use crate::Result;
use crate::net::sha1_file;

/// Ids per `projects` request / hashes per `version_files` request.
const BATCH: usize = 50;
/// The largest `pack.png` read (they are 128 px: tens of KB).
const MAX_ICON: u64 = 2 * 1024 * 1024;

/// A pack file Modrinth knows.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct PackInfo {
    pub file_name: String,
    pub project_id: String,
    pub title: String,
    pub description: String,
    pub icon_url: Option<String>,
}

/// The Modrinth projects of the given zipped packs (`file_names`). Packs it doesn't know are
/// left out. Blocking: run it on a worker.
pub fn identify(kind: PackKind, game_dir: &Path, file_names: &[String]) -> Result<Vec<PackInfo>> {
    let dir = game_dir.join(kind.folder());
    let tracked: HashMap<String, String> = pack_index::tracked(&dir)
        .into_iter()
        .map(|entry| (entry.file_name, entry.project_id))
        .collect();
    let mut project_of: HashMap<&str, String> = HashMap::new();
    let mut by_hash: HashMap<String, &str> = HashMap::new();
    for name in file_names {
        if let Some(project) = tracked.get(name) {
            project_of.insert(name, project.clone());
        } else if let Ok(sha1) = sha1_file(&dir.join(name)) {
            by_hash.insert(sha1, name);
        }
    }
    let hashes: Vec<String> = by_hash.keys().cloned().collect();
    for chunk in hashes.chunks(BATCH) {
        for (hash, version) in identify::lookup_retrying(chunk)? {
            if let Some(name) = by_hash.get(&hash) {
                project_of.insert(name, version.project_id);
            }
        }
    }
    let mut ids: Vec<&str> = project_of.values().map(String::as_str).collect();
    ids.sort_unstable();
    ids.dedup();
    let mut projects = HashMap::new();
    for chunk in ids.chunks(BATCH) {
        projects.extend(
            modrinth::projects(chunk)?
                .into_iter()
                .map(|p| (p.id.clone(), p)),
        );
    }
    Ok(file_names
        .iter()
        .filter_map(|name| {
            let project = projects.get(project_of.get(name.as_str())?)?;
            Some(PackInfo {
                file_name: name.clone(),
                project_id: project.id.clone(),
                title: project.title.clone(),
                description: project.description.clone(),
                icon_url: modrinth::non_empty(project.icon_url.clone()),
            })
        })
        .collect())
}

/// A zipped pack's own `pack.png`, when it has a small one.
pub fn local_icon(game_dir: &Path, kind: PackKind, file_name: &str) -> Option<Vec<u8>> {
    let file = std::fs::File::open(game_dir.join(kind.folder()).join(file_name)).ok()?;
    let mut zip = zip::ZipArchive::new(file).ok()?;
    let entry = zip.by_name("pack.png").ok()?;
    if entry.size() > MAX_ICON {
        return None;
    }
    let mut bytes = Vec::new();
    entry.take(MAX_ICON).read_to_end(&mut bytes).ok()?;
    Some(bytes)
}

#[cfg(test)]
mod tests {
    use std::io::Write;

    use super::*;

    fn zip_with(path: &Path, entries: &[(&str, &[u8])]) {
        let mut zip = zip::ZipWriter::new(std::fs::File::create(path).unwrap());
        for (name, data) in entries {
            zip.start_file(*name, zip::write::SimpleFileOptions::default())
                .unwrap();
            zip.write_all(data).unwrap();
        }
        zip.finish().unwrap();
    }

    #[test]
    fn reads_the_packs_own_icon_or_nothing() {
        let game = tempfile::tempdir().unwrap();
        let dir = game.path().join("resourcepacks");
        std::fs::create_dir(&dir).unwrap();
        zip_with(&dir.join("with.zip"), &[("pack.png", b"png-bytes")]);
        zip_with(&dir.join("without.zip"), &[("pack.mcmeta", b"{}")]);
        std::fs::write(dir.join("broken.zip"), b"not a zip").unwrap();
        let icon = |n: &str| local_icon(game.path(), PackKind::Resource, n);
        assert_eq!(icon("with.zip").as_deref(), Some(&b"png-bytes"[..]));
        assert_eq!(icon("without.zip"), None);
        assert_eq!(icon("broken.zip"), None);
        assert_eq!(icon("missing.zip"), None);
    }
}
