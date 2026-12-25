//! Two jars of one mod in `mods/` make Fabric refuse to start ("duplicate
//! mod id"). After an install the leftovers of the installed mods are taken
//! out; before a launch any remaining duplicate is settled or reported.
//!
//! Nothing is deleted: a removed jar is moved to
//! `<instance folder>/arctic-removed-mods/<timestamp>/` (the last few batches
//! are kept), outside `mods/` so no loader can scan it, and `.jar.disabled`
//! files are never touched.

use std::collections::{BTreeMap, HashSet};
use std::fs;
use std::path::{Path, PathBuf};

use serde_json::Value;
use sha1::{Digest, Sha1};

use super::index::ModIndex;
use super::performance::settled;
use super::{InstalledMod, files, identify};
use crate::error::IoContext;
use crate::loaders::LoaderKind;
use crate::{Error, Result};

/// Folder (inside the instance folder, not `mods/`) that holds jars Arctic took out.
const BACKUP_DIR: &str = "arctic-removed-mods";
/// How many removal batches stay in [`BACKUP_DIR`].
const KEEP_BATCHES: usize = 5;

const FABRIC: u8 = 1;
const QUILT: u8 = 2;
const FORGE: u8 = 4;
const NEOFORGE: u8 = 8;

/// Where an instance's removed jars go.
pub fn backup_root(instance_dir: &Path) -> PathBuf {
    instance_dir.join(BACKUP_DIR)
}

/// The descriptors a loader reads (Legacy Fabric is `Fabric` and reads the same).
fn loader_mask(kind: LoaderKind) -> u8 {
    match kind {
        LoaderKind::Fabric => FABRIC,
        LoaderKind::Quilt => QUILT | FABRIC,
        LoaderKind::Forge => FORGE,
        LoaderKind::NeoForge => NEOFORGE | FORGE,
    }
}

/// What a jar says about itself.
#[derive(Debug, Clone, PartialEq, Eq)]
struct Meta {
    /// Every mod id it declares, sorted.
    ids: Vec<String>,
    /// Version of the first mod; empty when unreadable (`${file.jarVersion}`).
    version: String,
    /// Which loaders' descriptors it carries (`FABRIC | ...`).
    loaders: u8,
    /// Declared Minecraft range, when there is one.
    mc: Option<String>,
}

/// One enabled `*.jar` of the mods folder with a readable description.
struct Jar {
    name: String,
    meta: Meta,
}

fn scan(mods_dir: &Path) -> Vec<Jar> {
    let Ok(entries) = fs::read_dir(mods_dir) else {
        return Vec::new();
    };
    let mut jars: Vec<Jar> = entries
        .flatten()
        .filter_map(|entry| {
            let name = entry.file_name().into_string().ok()?;
            // `.jar.disabled` fails `check_file_name`: switched-off jars are left alone.
            if files::check_file_name(&name).is_err() || !entry.metadata().ok()?.is_file() {
                return None;
            }
            let meta = read_meta(&entry.path())?;
            Some(Jar { name, meta })
        })
        .collect();
    jars.sort_by(|a, b| a.name.cmp(&b.name));
    jars
}

/// The version a jar declares for its first mod, if it declares one.
pub(super) fn jar_version(path: &Path) -> Option<String> {
    read_meta(path)
        .map(|m| m.version)
        .filter(|v| !v.is_empty() && !v.contains("${"))
}

fn read_meta(path: &Path) -> Option<Meta> {
    let mut zip = zip::ZipArchive::new(fs::File::open(path).ok()?).ok()?;
    let mut read = |name: &str| {
        let mut s = String::new();
        std::io::Read::read_to_string(&mut zip.by_name(name).ok()?, &mut s).ok()?;
        Some(s.trim_start_matches('\u{feff}').to_owned())
    };
    let json = |text: &str| -> Option<Value> {
        // Some mods put raw newlines inside strings.
        serde_json::from_str(&text.replace(['\n', '\r', '\t'], " ")).ok()
    };
    let mut meta = Meta {
        ids: Vec::new(),
        version: String::new(),
        loaders: 0,
        mc: None,
    };
    let mut first = true;
    let mut add = |meta: &mut Meta, loader: u8, ids: Vec<String>, version: String, mc| {
        if ids.is_empty() {
            return;
        }
        meta.loaders |= loader;
        meta.ids.extend(ids);
        if first {
            meta.version = version;
            meta.mc = mc;
            first = false;
        }
    };
    if let Some(v) = read("fabric.mod.json").and_then(|t| json(&t)) {
        let id = v.get("id").and_then(Value::as_str);
        let version = v.get("version").and_then(Value::as_str).unwrap_or("");
        let mc = v
            .get("depends")
            .and_then(|d| d.get("minecraft"))
            .map(range_text);
        add(
            &mut meta,
            FABRIC,
            id.map(str::to_owned).into_iter().collect(),
            version.to_owned(),
            mc,
        );
    }
    if let Some(v) = read("quilt.mod.json").and_then(|t| json(&t)) {
        let q = v.get("quilt_loader");
        let id = q.and_then(|q| q.get("id")).and_then(Value::as_str);
        let version = q
            .and_then(|q| q.get("version"))
            .and_then(Value::as_str)
            .unwrap_or("");
        let mc = q
            .and_then(|q| q.get("depends"))
            .and_then(Value::as_array)
            .and_then(|deps| {
                deps.iter()
                    .find(|d| d.get("id").and_then(Value::as_str) == Some("minecraft"))
            })
            .and_then(|d| d.get("versions"))
            .map(range_text);
        add(
            &mut meta,
            QUILT,
            id.map(str::to_owned).into_iter().collect(),
            version.to_owned(),
            mc,
        );
    }
    for (file, loader) in [
        ("META-INF/neoforge.mods.toml", NEOFORGE),
        ("META-INF/mods.toml", FORGE),
    ] {
        if let Some(text) = read(file) {
            let t = parse_mods_toml(&text);
            add(&mut meta, loader, t.ids, t.version, t.mc);
        }
    }
    if let Some(v) = read("mcmod.info").and_then(|t| json(&t)) {
        // Either `[ {...} ]` or `{"modList": [ {...} ]}`.
        let list = v
            .get("modList")
            .unwrap_or(&v)
            .as_array()
            .cloned()
            .unwrap_or_default();
        let ids: Vec<String> = list
            .iter()
            .filter_map(|m| m.get("modid")?.as_str().map(str::to_owned))
            .collect();
        let first_mod = list.first();
        let text = |key: &str| {
            first_mod
                .and_then(|m| m.get(key))
                .and_then(Value::as_str)
                .map(str::to_owned)
        };
        let mc = text("mcversion").filter(|s| !s.is_empty());
        add(
            &mut meta,
            FORGE,
            ids,
            text("version").unwrap_or_default(),
            mc,
        );
    }
    meta.ids.sort();
    meta.ids.dedup();
    (!meta.ids.is_empty()).then_some(meta)
}

/// A version requirement as one comparable string (a string, or a list of them).
fn range_text(v: &Value) -> String {
    match v {
        Value::String(s) => s.trim().to_owned(),
        Value::Array(a) => {
            let mut parts: Vec<String> = a.iter().map(range_text).collect();
            parts.sort();
            parts.join("|")
        }
        _ => String::new(),
    }
}

struct TomlMods {
    ids: Vec<String>,
    version: String,
    mc: Option<String>,
}

/// Every `modId` of every `[[mods]]` table, the first one's version, and the
/// Minecraft range from the `[[dependencies.*]]` table naming `minecraft`.
fn parse_mods_toml(text: &str) -> TomlMods {
    #[derive(PartialEq)]
    enum In {
        Mods,
        Dep,
        Other,
    }
    let mut out = TomlMods {
        ids: Vec::new(),
        version: String::new(),
        mc: None,
    };
    let (mut section, mut mods_seen) = (In::Other, 0);
    let (mut dep_id, mut dep_range) = (String::new(), String::new());
    let finish_dep = |id: &mut String, range: &mut String, out: &mut TomlMods| {
        if id == "minecraft" && !range.is_empty() && out.mc.is_none() {
            out.mc = Some(std::mem::take(range));
        }
        id.clear();
        range.clear();
    };
    for line in text.lines() {
        let line = line.trim();
        if line.starts_with('[') {
            finish_dep(&mut dep_id, &mut dep_range, &mut out);
            section = if line.starts_with("[[mods]]") {
                mods_seen += 1;
                In::Mods
            } else if line.starts_with("[[dependencies") {
                In::Dep
            } else {
                In::Other
            };
            continue;
        }
        let Some((key, value)) = line.split_once('=') else {
            continue;
        };
        let value = value.split('#').next().unwrap_or("").trim();
        let value = value.trim_matches(|c| c == '"' || c == '\'').to_owned();
        match (&section, key.trim()) {
            (In::Mods, "modId") => out.ids.push(value),
            (In::Mods, "version") if mods_seen == 1 && !value.contains("${") => {
                out.version = value;
            }
            (In::Dep, "modId") => dep_id = value,
            (In::Dep, "versionRange") => dep_range = value,
            _ => {}
        }
    }
    finish_dep(&mut dep_id, &mut dep_range, &mut out);
    out
}

/// A Minecraft version written into a mod version (`1.20.2-1.0`,
/// `0.6.0+mc1.21`, `2.0+1.20.1`), when there is one.
fn mc_tag(version: &str) -> Option<String> {
    let bytes = version.as_bytes();
    let mut i = 0;
    while i + 3 < bytes.len() {
        let before_ok = i == 0 || matches!(bytes[i - 1], b'+' | b'-' | b'_' | b'c' | b'C');
        if before_ok && version[i..].starts_with("1.") {
            let rest = &version[i + 2..];
            let digits = rest.bytes().take_while(u8::is_ascii_digit).count();
            let minor: u32 = rest[..digits].parse().unwrap_or(0);
            if (1..=2).contains(&digits) && (7..=30).contains(&minor) {
                // Optional `.patch`
                let mut end = i + 2 + digits;
                if bytes.get(end) == Some(&b'.') {
                    let p = version[end + 1..]
                        .bytes()
                        .take_while(u8::is_ascii_digit)
                        .count();
                    if (1..=2).contains(&p) {
                        end += 1 + p;
                    }
                }
                let after = bytes.get(end).copied();
                if i == 0 && matches!(after, Some(b'-' | b'+' | b'_')) {
                    return Some(version[i..end].to_owned());
                }
                if i > 0 && after.is_none_or(|c| !c.is_ascii_digit() && c != b'.') {
                    return Some(version[i..end].to_owned());
                }
            }
        }
        i += 1;
    }
    None
}

/// The version without its Minecraft tag, so `1.20.1-9.0` and `1.20.1-8.0` compare as 9.0 / 8.0.
fn without_tag(version: &str) -> String {
    let Some(tag) = mc_tag(version) else {
        return version.to_owned();
    };
    let Some(at) = version.find(&tag) else {
        return version.to_owned();
    };
    if at == 0 {
        version[tag.len()..]
            .trim_start_matches(['-', '+', '_'])
            .to_owned()
    } else {
        version[..at]
            .trim_end_matches("mc")
            .trim_end_matches(['-', '+', '_'])
            .to_owned()
    }
}

/// Provably one mod for one loader: the same ids, the same loaders and, when
/// either says which Minecraft it is for, the same Minecraft.
fn same_mod_for_launch(a: &Meta, b: &Meta) -> bool {
    a.ids == b.ids
        && a.loaders == b.loaders
        && a.mc == b.mc
        && mc_tag(&a.version) == mc_tag(&b.version)
}

/// The jars removed by one clean-up and where they went.
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct Removed {
    /// File names that were in `mods/`.
    pub files: Vec<String>,
    /// Folder they were moved to.
    pub backup: PathBuf,
}

impl Removed {
    pub fn is_empty(&self) -> bool {
        self.files.is_empty()
    }

    /// One line for the player.
    pub fn notice(&self) -> String {
        format!(
            "Moved {} to {}: another copy of the same mod is in use.",
            self.files.join(", "),
            self.backup.display()
        )
    }

    fn log(&self, why: &str) {
        if !self.is_empty() {
            log::warn!("duplicate mods ({why}): {}", self.notice());
        }
    }

    /// Drop the removed files from the mod index, except those the
    /// `primary_mods` folder (the one the index describes) still has: a
    /// shared game copy may have lost a jar its primary keeps.
    pub fn forget_in(&self, index: &Path, primary_mods: &Path) -> Result<()> {
        let gone: Vec<&String> = self
            .files
            .iter()
            .filter(|n| !primary_mods.join(n).exists())
            .collect();
        if gone.is_empty() {
            return Ok(());
        }
        let mut current = ModIndex::load(index)?;
        for name in gone {
            current = current.without_file(name);
        }
        current.save(index)
    }
}

/// Move `names` (plain jar names in `mods_dir`) into a fresh backup batch.
/// All or nothing: when one move fails the earlier ones are put back.
fn move_to_backup(mods_dir: &Path, root: &Path, names: &[String]) -> Result<Removed> {
    if names.is_empty() {
        return Ok(Removed::default());
    }
    let stamp = chrono::Local::now().format("%Y%m%d-%H%M%S").to_string();
    let mut batch = root.join(&stamp);
    for n in 1.. {
        if !batch.exists() {
            break;
        }
        batch = root.join(format!("{stamp}-{n}"));
    }
    move_into(mods_dir, &batch, names)
}

fn move_into(mods_dir: &Path, batch: &Path, names: &[String]) -> Result<Removed> {
    fs::create_dir_all(batch).at(batch)?;
    let root = batch.parent().unwrap_or(batch);
    let mut moved: Vec<&String> = Vec::new();
    for name in names {
        let (from, to) = (mods_dir.join(name), batch.join(name));
        if let Err(e) = fs::rename(&from, &to) {
            for done in moved.into_iter().rev() {
                if let Err(undo) = fs::rename(batch.join(done), mods_dir.join(done)) {
                    log::warn!(
                        "could not put {done} back from {}: {undo}; it stays in the backup folder",
                        batch.display()
                    );
                }
            }
            let _ = fs::remove_dir(batch);
            return Err(Error::io(from, e));
        }
        moved.push(name);
    }
    prune_batches(root);
    Ok(Removed {
        files: names.to_vec(),
        backup: batch.to_path_buf(),
    })
}

/// Move `names` (jars of `mods_dir`) to the backup folder; best effort.
pub(super) fn remove_named(mods_dir: &Path, backup_root: &Path, names: &[String]) -> Removed {
    move_to_backup(mods_dir, backup_root, names).unwrap_or_else(|e| {
        log::warn!("could not move incompatible mod jars out of the way: {e}");
        Removed::default()
    })
}

fn prune_batches(root: &Path) {
    let Ok(entries) = fs::read_dir(root) else {
        return;
    };
    let mut batches: Vec<String> = entries
        .flatten()
        .filter_map(|e| e.file_name().into_string().ok())
        .filter(|n| n.starts_with(|c: char| c.is_ascii_digit()) && n.contains('-'))
        .collect();
    batches.sort();
    let extra = batches.len().saturating_sub(KEEP_BATCHES);
    for old in &batches[..extra] {
        if let Err(e) = fs::remove_dir_all(root.join(old)) {
            log::warn!("could not prune old removed-mods folder {old}: {e}");
        }
    }
}

/// After `installed` was put in `mods_dir`: take every other enabled jar of
/// the same mods (same ids, same loader) out of the folder. Jars without a
/// readable description, `.disabled` files and everything else stay.
pub(super) fn remove_leftovers(
    mods_dir: &Path,
    backup_root: &Path,
    installed: &[InstalledMod],
) -> Removed {
    let jars = scan(mods_dir);
    let keep: HashSet<&str> = installed.iter().map(|m| m.file_name.as_str()).collect();
    let kept: Vec<&Meta> = jars
        .iter()
        .filter(|j| keep.contains(j.name.as_str()))
        .map(|j| &j.meta)
        .collect();
    let doomed: Vec<String> = jars
        .iter()
        .filter(|j| !keep.contains(j.name.as_str()))
        .filter(|j| {
            kept.iter()
                .any(|k| k.ids == j.meta.ids && k.loaders == j.meta.loaders)
        })
        .map(|j| j.name.clone())
        .collect();
    match move_to_backup(mods_dir, backup_root, &doomed) {
        Ok(removed) => {
            removed.log("after an install");
            removed
        }
        Err(e) => {
            log::warn!("could not move duplicate mod jars out of the way: {e}");
            Removed::default()
        }
    }
}

/// Before a launch: look for enabled jars of one mod (same id, same loader),
/// among the jars `loader` reads; other loaders' jars are ignored.
/// Of two or more that are clearly different versions of the same Minecraft
/// the newest stays and the others are moved to the backup folder; identical
/// copies keep one. Anything else is an error that names the files, since
/// which one to keep is the player's call. Plan first, then apply: nothing
/// moves when any group is unclear, and a failed move is undone.
pub fn resolve_before_launch(
    mods_dir: &Path,
    backup_root: &Path,
    loader: LoaderKind,
) -> Result<Removed> {
    let mask = loader_mask(loader);
    let jars: Vec<Jar> = scan(mods_dir)
        .into_iter()
        .filter(|j| j.meta.loaders & mask != 0)
        .collect();
    let mut by_id: BTreeMap<(&str, u8), Vec<&Jar>> = BTreeMap::new();
    for jar in &jars {
        for id in &jar.meta.ids {
            by_id.entry((id, jar.meta.loaders)).or_default().push(jar);
        }
    }
    let mut blocked: Vec<(&str, Vec<&str>)> = Vec::new();
    let mut losers: Vec<&str> = Vec::new();
    for ((id, _), copies) in by_id.into_iter().filter(|(_, c)| c.len() > 1) {
        match settle(mods_dir, &copies) {
            Some(out) => losers.extend(out.into_iter().map(|j| j.name.as_str())),
            None => blocked.push((id, copies.iter().map(|j| j.name.as_str()).collect())),
        }
    }
    // Copies of a group share all their ids, so a jar never loses in one group and wins in another.
    let losers: HashSet<&str> = losers.into_iter().collect();
    for (id, group) in &blocked {
        log::warn!("duplicate mod {id}: {} - launch blocked", group.join(", "));
    }
    if blocked.is_empty() {
        let mut names: Vec<String> = losers.iter().map(|n| (*n).to_owned()).collect();
        names.sort();
        return match move_to_backup(mods_dir, backup_root, &names) {
            Ok(removed) => {
                removed.log("before launch, kept the newer copy");
                Ok(removed)
            }
            Err(e) => {
                log::warn!("duplicate mods: could not move {}: {e}", names.join(", "));
                Err(Error::Other(format!(
                    "The game would not start: the mods folder has more than one copy of the same mod, and Arctic could not move the old one away ({e}). Close any other running game that uses this folder and try again, or delete one of: {}.",
                    names.join(", ")
                )))
            }
        };
    }
    let lines: Vec<String> = blocked
        .iter()
        .map(|(id, names)| format!("{} (mod id \"{id}\")", names.join(" and ")))
        .collect();
    Err(Error::Other(format!(
        "The game would not start: the mods folder has more than one copy of the same mod, and Arctic can't tell which to keep. Delete or disable all but one of: {}.",
        lines.join("; ")
    )))
}

/// [`resolve_before_launch`] for the game folder `game_dir`, skipped when it found nothing to do
/// there before and `mods/` holds exactly the same files since (by name, size and time): telling
/// takes no more than listing the folder, where the check itself opens every jar.
pub fn resolve_before_launch_in(
    game_dir: &Path,
    backup_root: &Path,
    loader: LoaderKind,
) -> Result<Removed> {
    let mods_dir = game_dir.join("mods");
    let clean = game_dir.join(".arctic").join("duplicates-clean");
    let folder = || {
        let mut text = format!("1\n{loader:?}\n{}\n", settled::launcher()?);
        settled::listing(&mods_dir, &mut text)?;
        Some(hex::encode(Sha1::digest(text.as_bytes())))
    };
    let before = folder();
    if before.is_some() && fs::read_to_string(&clean).ok() == before {
        return Ok(Removed::default());
    }
    let removed = resolve_before_launch(&mods_dir, backup_root, loader)?;
    // Best effort: a record that can't be written means the jars are opened again next time.
    let _ = match before.filter(|before| removed.is_empty() && folder().as_ref() == Some(before)) {
        Some(digest) => crate::storage::write_atomic(&clean, digest.as_bytes()),
        None => fs::remove_file(&clean).at(&clean),
    };
    Ok(removed)
}

/// The copies to move away, or `None` when it isn't clear which one to keep.
fn settle<'a>(mods_dir: &Path, copies: &[&'a Jar]) -> Option<Vec<&'a Jar>> {
    use std::cmp::Ordering;
    let compare = crate::crash_conflicts::compare;
    // Every copy must be provably the same mod for the same loader and Minecraft.
    if !copies
        .windows(2)
        .all(|w| same_mod_for_launch(&w[0].meta, &w[1].meta))
    {
        return None;
    }
    let mut best = 0;
    for i in 1..copies.len() {
        match compare(
            &without_tag(&copies[i].meta.version),
            &without_tag(&copies[best].meta.version),
        )? {
            Ordering::Greater => best = i,
            Ordering::Less => {}
            Ordering::Equal => {
                // Same version: only byte-identical files are interchangeable.
                if !same_bytes(mods_dir, copies[i], copies[best]) {
                    return None;
                }
            }
        }
    }
    // The winner must be strictly newer than any copy that isn't identical.
    for (i, jar) in copies.iter().enumerate() {
        if i != best
            && compare(
                &without_tag(&jar.meta.version),
                &without_tag(&copies[best].meta.version),
            )? == Ordering::Equal
            && !same_bytes(mods_dir, jar, copies[best])
        {
            return None;
        }
    }
    Some(
        copies
            .iter()
            .enumerate()
            .filter(|(i, _)| *i != best)
            .map(|(_, jar)| *jar)
            .collect(),
    )
}

fn same_bytes(mods_dir: &Path, a: &Jar, b: &Jar) -> bool {
    match (
        identify::sha1_of(&mods_dir.join(&a.name)),
        identify::sha1_of(&mods_dir.join(&b.name)),
    ) {
        (Ok(x), Ok(y)) => x == y,
        _ => false,
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::io::Write;

    fn zip_with(dir: &Path, file: &str, entries: &[(&str, &str)]) {
        let mut zip = zip::ZipWriter::new(fs::File::create(dir.join(file)).unwrap());
        for (name, body) in entries {
            zip.start_file(*name, zip::write::SimpleFileOptions::default())
                .unwrap();
            zip.write_all(body.as_bytes()).unwrap();
        }
        zip.finish().unwrap();
    }

    fn jar(dir: &Path, file: &str, id: &str, version: &str) {
        let json = format!(r#"{{"schemaVersion":1,"id":"{id}","version":"{version}"}}"#);
        zip_with(dir, file, &[("fabric.mod.json", &json)]);
    }

    fn jar_mc(dir: &Path, file: &str, id: &str, version: &str, mc: &str) {
        let json = format!(
            r#"{{"schemaVersion":1,"id":"{id}","version":"{version}","depends":{{"minecraft":"{mc}"}}}}"#
        );
        zip_with(dir, file, &[("fabric.mod.json", &json)]);
    }

    fn forge_jar(dir: &Path, file: &str, id: &str, version: &str) {
        let toml = format!("[[mods]]\nmodId=\"{id}\"\nversion=\"{version}\"\n");
        zip_with(dir, file, &[("META-INF/mods.toml", &toml)]);
    }

    fn installed(project: &str, file: &str) -> InstalledMod {
        InstalledMod {
            project_id: project.into(),
            version_id: format!("{project}-v"),
            title: project.into(),
            version_number: "1".into(),
            file_name: file.into(),
            icon_url: None,
            dependency: false,
        }
    }

    fn names(dir: &Path) -> Vec<String> {
        let mut v: Vec<String> = fs::read_dir(dir)
            .unwrap()
            .map(|e| e.unwrap().file_name().into_string().unwrap())
            .collect();
        v.sort();
        v
    }

    fn backed_up(root: &Path) -> Vec<String> {
        let mut v = Vec::new();
        for batch in fs::read_dir(root).into_iter().flatten().flatten() {
            for f in fs::read_dir(batch.path()).unwrap().flatten() {
                v.push(f.file_name().into_string().unwrap());
            }
        }
        v.sort();
        v
    }

    #[test]
    fn install_moves_old_and_hand_added_jars_to_backup_but_not_disabled_ones() {
        let dir = tempfile::tempdir().unwrap();
        let d = &dir.path().join("mods");
        fs::create_dir(d).unwrap();
        let bk = dir.path().join(BACKUP_DIR);
        jar(d, "sodium-1.jar", "sodium", "1.0.0");
        jar(d, "sodium (1).jar", "sodium", "0.9.0");
        jar(d, "sodium-old.jar.disabled", "sodium", "0.5.0");
        jar(d, "sodium-2.jar", "sodium", "2.0.0");
        jar(d, "lithium-1.jar", "lithium", "1.0.0");
        let removed = remove_leftovers(d, &bk, &[installed("p-sodium", "sodium-2.jar")]);
        assert_eq!(removed.files, ["sodium (1).jar", "sodium-1.jar"]);
        assert_eq!(
            names(d),
            ["lithium-1.jar", "sodium-2.jar", "sodium-old.jar.disabled"]
        );
        assert_eq!(backed_up(&bk), ["sodium (1).jar", "sodium-1.jar"]);
        assert!(removed.backup.starts_with(bk));
        assert!(removed.notice().contains("sodium-1.jar"));
    }

    #[test]
    fn install_leaves_other_mods_unreadable_jars_and_other_loaders_alone() {
        let dir = tempfile::tempdir().unwrap();
        let d = &dir.path().join("mods");
        fs::create_dir(d).unwrap();
        let bk = dir.path().join(BACKUP_DIR);
        jar(d, "a-2.jar", "a", "2");
        jar(d, "b-2.jar", "b", "2");
        jar(d, "c.jar", "c", "1");
        forge_jar(d, "a-forge.jar", "a", "1"); // same id, other loader
        fs::write(d.join("mystery.jar"), b"not a zip").unwrap();
        let batch = [installed("pa", "a-2.jar"), installed("pb", "b-2.jar")];
        assert!(remove_leftovers(d, &bk, &batch).is_empty());
        assert_eq!(
            names(d),
            ["a-2.jar", "a-forge.jar", "b-2.jar", "c.jar", "mystery.jar"]
        );
        assert!(!bk.exists());
    }

    #[test]
    fn finish_install_prunes_the_index_and_keeps_other_entries() {
        let dir = tempfile::tempdir().unwrap();
        let d = &dir.path().join("mods");
        fs::create_dir(d).unwrap();
        let bk = dir.path().join(BACKUP_DIR);
        let index = dir.path().join("mods.json");
        jar(d, "old.jar", "m", "1");
        jar(d, "new.jar", "m", "2");
        jar(d, "other.jar", "o", "1");
        // The old jar is tracked under a different project than the installed one.
        let current = ModIndex::default()
            .with(installed("other-project", "old.jar"))
            .with(installed("o", "other.jar"));
        current.save(&index).unwrap();
        let seen = std::sync::Mutex::new(Vec::<String>::new());
        let progress = |p: crate::ProgressInfo| seen.lock().unwrap().push(p.stage.to_owned());
        super::super::finish_install(
            &current,
            &[installed("pm", "new.jar")],
            d,
            &index,
            &progress,
        )
        .unwrap();
        let saved = ModIndex::load(&index).unwrap();
        assert!(saved.by_file("old.jar").is_none(), "ghost entry");
        assert!(saved.by_file("new.jar").is_some());
        assert!(saved.by_file("other.jar").is_some());
        assert_eq!(names(d), ["new.jar", "other.jar"]);
        assert_eq!(backed_up(&bk), ["old.jar"], "backup sits next to the index");
        assert!(seen.lock().unwrap().iter().any(|s| s.contains("old.jar")));
    }

    #[test]
    fn launch_keeps_the_clearly_newer_copy_and_backs_up_the_rest() {
        let dir = tempfile::tempdir().unwrap();
        let d = &dir.path().join("mods");
        fs::create_dir(d).unwrap();
        let bk = dir.path().join(BACKUP_DIR);
        jar(d, "fabric-api-0.100.jar", "fabric-api", "0.100.0+1.21");
        jar(d, "fabric-api-0.141.jar", "fabric-api", "0.141.3+1.21");
        jar(d, "fabric-api-0.50.jar", "fabric-api", "0.50.0+1.21");
        jar(d, "other.jar", "other", "0.1");
        let removed = resolve_before_launch(d, &bk, LoaderKind::Fabric).unwrap();
        assert_eq!(removed.files.len(), 2);
        assert_eq!(names(d), ["fabric-api-0.141.jar", "other.jar"]);
        assert_eq!(
            backed_up(&bk),
            ["fabric-api-0.100.jar", "fabric-api-0.50.jar"]
        );
    }

    #[test]
    fn a_clean_folder_is_not_gone_through_again_until_it_changes() {
        let game = tempfile::tempdir().unwrap();
        let mods = game.path().join("mods");
        fs::create_dir(&mods).unwrap();
        let root = game.path().join("backup");
        let resolve = |loader| resolve_before_launch_in(game.path(), &root, loader);
        jar(&mods, "a-1.jar", "a", "1.0.0");
        let record = game.path().join(".arctic/duplicates-clean");
        assert!(resolve(LoaderKind::Fabric).unwrap().is_empty());
        let clean = fs::read_to_string(&record).unwrap();
        assert!(resolve(LoaderKind::Fabric).unwrap().is_empty());
        // Another loader reads other descriptors: checked for itself.
        assert!(resolve(LoaderKind::Forge).unwrap().is_empty());
        assert_ne!(fs::read_to_string(&record).unwrap(), clean);
        assert!(resolve(LoaderKind::Fabric).unwrap().is_empty());
        // A second copy added since is found, and that start isn't remembered as clean.
        jar(&mods, "a-2.jar", "a", "2.0.0");
        assert!(!resolve(LoaderKind::Fabric).unwrap().is_empty());
        assert_eq!(names(&mods), ["a-2.jar"]);
        assert!(!record.exists());
        // Copies that need the player are reported at every start.
        jar(&mods, "a-3.jar", "a", "2.0.0");
        fs::write(mods.join("a-3.jar"), {
            let mut bytes = fs::read(mods.join("a-3.jar")).unwrap();
            bytes[10] ^= 1;
            bytes
        })
        .unwrap();
        assert!(resolve(LoaderKind::Fabric).is_err());
        assert!(resolve(LoaderKind::Fabric).is_err());
    }

    #[test]
    fn launch_ignores_disabled_copies_and_different_mods() {
        let dir = tempfile::tempdir().unwrap();
        let d = &dir.path().join("mods");
        fs::create_dir(d).unwrap();
        let bk = dir.path().join(BACKUP_DIR);
        jar(d, "a.jar", "a", "1");
        jar(d, "a-old.jar.disabled", "a", "0.5");
        jar(d, "b.jar", "b", "1");
        assert!(
            resolve_before_launch(d, &bk, LoaderKind::Fabric)
                .unwrap()
                .is_empty()
        );
        assert_eq!(names(d), ["a-old.jar.disabled", "a.jar", "b.jar"]);
    }

    #[test]
    fn launch_blocks_on_same_version_or_unreadable_versions_and_names_the_files() {
        let dir = tempfile::tempdir().unwrap();
        let d = &dir.path().join("mods");
        fs::create_dir(d).unwrap();
        let bk = dir.path().join(BACKUP_DIR);
        jar(d, "x.jar", "x", "1.0.0");
        jar(d, "x (1).jar", "x", "1.0.0+other-build"); // equal, different bytes
        jar(d, "y-a.jar", "y", "nightly");
        jar(d, "y-b.jar", "y", "1.0");
        jar(d, "z.jar", "z", "1");
        let err = resolve_before_launch(d, &bk, LoaderKind::Fabric)
            .unwrap_err()
            .to_string();
        for file in ["x.jar", "x (1).jar", "y-a.jar", "y-b.jar"] {
            assert!(err.contains(file), "{err}");
        }
        assert!(!err.contains("z.jar"), "{err}");
        assert_eq!(names(d).len(), 5, "nothing moved when unclear");
    }

    #[test]
    fn launch_collapses_byte_identical_copies() {
        let dir = tempfile::tempdir().unwrap();
        let d = &dir.path().join("mods");
        fs::create_dir(d).unwrap();
        let bk = dir.path().join(BACKUP_DIR);
        jar(d, "m.jar", "m", "1.0.0");
        fs::copy(d.join("m.jar"), d.join("m (1).jar")).unwrap();
        resolve_before_launch(d, &bk, LoaderKind::Fabric).unwrap();
        assert_eq!(names(d).len(), 1);
    }

    #[test]
    fn launch_blocks_minecraft_prefixed_versions_for_different_minecraft() {
        for (a, b) in [
            ("1.20.2-1.0", "1.20.1-9.0"),
            ("0.6.0+mc1.21", "0.5.8+mc1.20.1"),
            ("2.0.0+1.21.1", "1.0.0+1.20.4"),
        ] {
            let dir = tempfile::tempdir().unwrap();
            let d = &dir.path().join("mods");
            fs::create_dir(d).unwrap();
            let bk = dir.path().join(BACKUP_DIR);
            jar(d, "new.jar", "m", a);
            jar(d, "old.jar", "m", b);
            let err = resolve_before_launch(d, &bk, LoaderKind::Fabric)
                .unwrap_err()
                .to_string();
            assert!(err.contains("new.jar") && err.contains("old.jar"), "{err}");
            assert_eq!(names(d), ["new.jar", "old.jar"], "{a} vs {b}");
        }
        // Same tag on both sides is fine: the newer one wins.
        let dir = tempfile::tempdir().unwrap();
        let d = &dir.path().join("mods");
        fs::create_dir(d).unwrap();
        let bk = dir.path().join(BACKUP_DIR);
        jar(d, "new.jar", "m", "1.20.1-9.0");
        jar(d, "old.jar", "m", "1.20.1-8.0");
        resolve_before_launch(d, &bk, LoaderKind::Fabric).unwrap();
        assert_eq!(names(d), ["new.jar"]);
    }

    #[test]
    fn launch_blocks_when_the_declared_minecraft_differs_or_is_known_on_one_side() {
        let dir = tempfile::tempdir().unwrap();
        let d = &dir.path().join("mods");
        fs::create_dir(d).unwrap();
        let bk = dir.path().join(BACKUP_DIR);
        jar_mc(d, "a2.jar", "a", "2.0", ">=1.20.4");
        jar_mc(d, "a1.jar", "a", "1.0", "1.20.1");
        jar(d, "b2.jar", "b", "2.0");
        jar_mc(d, "b1.jar", "b", "1.0", "1.20.1");
        let err = resolve_before_launch(d, &bk, LoaderKind::Fabric)
            .unwrap_err()
            .to_string();
        for f in ["a2.jar", "a1.jar", "b2.jar", "b1.jar"] {
            assert!(err.contains(f), "{err}");
        }
        assert_eq!(names(d).len(), 4);
    }

    #[test]
    fn launch_only_looks_at_jars_of_the_instances_loader() {
        let dir = tempfile::tempdir().unwrap();
        let d = &dir.path().join("mods");
        fs::create_dir(d).unwrap();
        let bk = dir.path().join(BACKUP_DIR);
        forge_jar(d, "f-1.jar", "f", "1.0");
        forge_jar(d, "f-1b.jar", "f", "1.0");
        jar(d, "a-1.jar", "a", "1.0");
        jar(d, "a-2.jar", "a", "2.0");
        // Fabric (and Legacy Fabric) ignore the Forge pair; Forge does not.
        let removed = resolve_before_launch(d, &bk, LoaderKind::Fabric).unwrap();
        assert_eq!(removed.files, ["a-1.jar"]);
        assert!(removed.backup.starts_with(&bk));
        let forge = resolve_before_launch(d, &bk, LoaderKind::Forge).unwrap();
        assert_eq!(
            forge.files.len(),
            1,
            "the identical Forge copy is collapsed: {forge:?}"
        );
    }

    #[test]
    fn nothing_is_backed_up_inside_the_mods_folder() {
        let dir = tempfile::tempdir().unwrap();
        let d = &dir.path().join("mods");
        fs::create_dir(d).unwrap();
        let bk = dir.path().join(BACKUP_DIR);
        jar(d, "a-1.jar", "a", "1.0");
        jar(d, "a-2.jar", "a", "2.0");
        resolve_before_launch(d, &bk, LoaderKind::Quilt).unwrap();
        assert_eq!(names(d), ["a-2.jar"]);
        assert_eq!(backed_up(&bk), ["a-1.jar"]);
    }

    #[test]
    fn a_game_copy_keeps_index_entries_the_primary_folder_still_has() {
        let dir = tempfile::tempdir().unwrap();
        let (primary, copy) = (dir.path().join("primary"), dir.path().join("copy"));
        fs::create_dir_all(&primary).unwrap();
        fs::create_dir_all(&copy).unwrap();
        let index = dir.path().join("mods.json");
        ModIndex::default()
            .with(installed("a", "a-1.jar"))
            .with(installed("b", "b-1.jar"))
            .save(&index)
            .unwrap();
        jar(&primary, "a-1.jar", "a", "1.0"); // the primary still has it
        let removed = Removed {
            files: vec!["a-1.jar".into(), "b-1.jar".into()],
            backup: dir.path().join(BACKUP_DIR),
        };
        removed.forget_in(&index, &primary).unwrap();
        let saved = ModIndex::load(&index).unwrap();
        assert!(saved.by_file("a-1.jar").is_some());
        assert!(saved.by_file("b-1.jar").is_none());
    }

    #[test]
    fn launch_never_pairs_a_forge_jar_with_a_fabric_jar_of_one_id() {
        let dir = tempfile::tempdir().unwrap();
        let d = &dir.path().join("mods");
        fs::create_dir(d).unwrap();
        let bk = dir.path().join(BACKUP_DIR);
        jar(d, "m-fabric.jar", "m", "1.0");
        forge_jar(d, "m-forge.jar", "m", "2.0");
        assert!(
            resolve_before_launch(d, &bk, LoaderKind::Fabric)
                .unwrap()
                .is_empty()
        );
        assert_eq!(names(d), ["m-fabric.jar", "m-forge.jar"]);
    }

    #[test]
    fn a_failed_move_undoes_the_earlier_ones() {
        let dir = tempfile::tempdir().unwrap();
        let d = &dir.path().join("mods");
        fs::create_dir(d).unwrap();
        let bk = dir.path().join(BACKUP_DIR);
        jar(d, "a-1.jar", "a", "1.0");
        jar(d, "b-1.jar", "b", "1.0");
        // The second target name is taken by a folder: that move fails.
        let batch = bk.join("20200101-000000");
        fs::create_dir_all(batch.join("b-1.jar")).unwrap();
        fs::write(batch.join("b-1.jar").join("x"), b"x").unwrap();
        let names_in = vec!["a-1.jar".to_owned(), "b-1.jar".to_owned()];
        assert!(move_into(d, &batch, &names_in).is_err());
        assert!(d.join("a-1.jar").is_file() && d.join("b-1.jar").is_file());
        assert!(!batch.join("a-1.jar").exists(), "first move was undone");
    }

    #[test]
    fn launch_failed_move_says_so_instead_of_cant_tell_which_to_keep() {
        let dir = tempfile::tempdir().unwrap();
        let d = &dir.path().join("mods");
        fs::create_dir(d).unwrap();
        let bk = dir.path().join(BACKUP_DIR);
        jar(d, "a-1.jar", "a", "1.0");
        jar(d, "a-2.jar", "a", "2.0");
        jar(d, "b-1.jar", "b", "1.0");
        jar(d, "b-2.jar", "b", "2.0");
        // A file where the backup folder should be: nothing can be moved.
        fs::write(&bk, b"in the way").unwrap();
        let text = resolve_before_launch(d, &bk, LoaderKind::Fabric)
            .unwrap_err()
            .to_string();
        assert!(!text.contains("can't tell which to keep"), "{text}");
        assert!(text.contains("could not move"), "{text}");
        assert!(
            text.contains("a-1.jar") && text.contains("b-1.jar"),
            "{text}"
        );
        let mut left = names(d);
        left.retain(|n| n.ends_with(".jar"));
        assert_eq!(left, ["a-1.jar", "a-2.jar", "b-1.jar", "b-2.jar"]);
    }

    #[test]
    fn mcmod_info_gives_1_8_9_forge_jars_an_identity() {
        let dir = tempfile::tempdir().unwrap();
        let d = &dir.path().join("mods");
        fs::create_dir(d).unwrap();
        let bk = dir.path().join(BACKUP_DIR);
        let info = |version: &str| {
            format!(
                "\u{feff}[{{\"modid\":\"oldmod\",\"name\":\"Old\",\"version\":\"{version}\",\"mcversion\":\"1.8.9\"}}]"
            )
        };
        zip_with(d, "oldmod-1.jar", &[("mcmod.info", &info("1.0"))]);
        zip_with(d, "oldmod-2.jar", &[("mcmod.info", &info("2.0"))]);
        let meta = read_meta(&d.join("oldmod-1.jar")).unwrap();
        assert_eq!(meta.ids, ["oldmod"]);
        assert_eq!(meta.loaders, FORGE);
        assert_eq!(meta.mc.as_deref(), Some("1.8.9"));
        let removed = resolve_before_launch(d, &bk, LoaderKind::Forge).unwrap();
        assert_eq!(removed.files, ["oldmod-1.jar"]);
        // The `modList` form works too.
        zip_with(
            d,
            "list.jar",
            &[(
                "mcmod.info",
                r#"{"modList":[{"modid":"listed","version":"1"}]}"#,
            )],
        );
        assert_eq!(read_meta(&d.join("list.jar")).unwrap().ids, ["listed"]);
    }

    #[test]
    fn mods_toml_reads_every_mod_id_and_the_minecraft_range() {
        let dir = tempfile::tempdir().unwrap();
        let d = &dir.path().join("mods");
        fs::create_dir(d).unwrap();
        let bk = dir.path().join(BACKUP_DIR);
        let toml = r#"
modLoader="javafml"
[[mods]]
modId="first"
version="1.2.3"
[[mods]]
modId = "second" # another
version="9"
[[dependencies.first]]
modId="forge"
versionRange="[47,)"
[[dependencies.first]]
modId="minecraft"
versionRange="[1.20.1,1.21)"
"#;
        zip_with(d, "multi.jar", &[("META-INF/mods.toml", toml)]);
        let meta = read_meta(&d.join("multi.jar")).unwrap();
        assert_eq!(meta.ids, ["first", "second"]);
        assert_eq!(meta.version, "1.2.3");
        assert_eq!(meta.mc.as_deref(), Some("[1.20.1,1.21)"));
        // A jar that shares only one of the ids is not interchangeable: it blocks.
        forge_jar(d, "first-only.jar", "second", "10");
        let err = resolve_before_launch(d, &bk, LoaderKind::Forge)
            .unwrap_err()
            .to_string();
        assert!(
            err.contains("multi.jar") && err.contains("first-only.jar"),
            "{err}"
        );
    }

    #[test]
    fn old_backups_are_pruned_to_the_last_few_batches() {
        let dir = tempfile::tempdir().unwrap();
        let d = &dir.path().join("mods");
        fs::create_dir(d).unwrap();
        let bk = dir.path().join(BACKUP_DIR);
        for n in 1..=7 {
            fs::create_dir_all(bk.join(format!("20200101-00000{n}"))).unwrap();
        }
        jar(d, "a-1.jar", "a", "1");
        jar(d, "a-2.jar", "a", "2");
        resolve_before_launch(d, &bk, LoaderKind::Fabric).unwrap();
        let batches = fs::read_dir(&bk).unwrap().count();
        assert_eq!(batches, KEEP_BATCHES);
        assert!(!bk.join("20200101-000001").exists());
        assert_eq!(backed_up(&bk), ["a-1.jar"]);
    }

    #[test]
    fn minecraft_tags_in_versions() {
        assert_eq!(mc_tag("1.20.2-1.0").as_deref(), Some("1.20.2"));
        assert_eq!(mc_tag("0.6.0+mc1.21").as_deref(), Some("1.21"));
        assert_eq!(mc_tag("2.0.0+1.20.1").as_deref(), Some("1.20.1"));
        assert_eq!(mc_tag("0.141.3+1.21").as_deref(), Some("1.21"));
        assert_eq!(mc_tag("1.0.0"), None);
        assert_eq!(mc_tag("1.2.3"), None);
        assert_eq!(mc_tag("12.1.5"), None);
    }
}
