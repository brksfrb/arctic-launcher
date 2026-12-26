//! A server's `plugins/` or `mods/` folder.

use std::path::{Path, PathBuf};

use serde::Serialize;

use super::config::{ServerConfig, Software};
use crate::error::IoContext;
use crate::loaders::LoaderKind;
use crate::mods::{self, Environment, ProjectType, SearchPage, SearchQuery};
use crate::{Error, Progress, Result};

pub const MAX_UPLOAD_BYTES: u64 = 512 * 1024 * 1024;
/// What Paper and Purpur run, as Modrinth names it.
const PLUGIN_LOADERS: &[&str] = &["paper", "purpur", "spigot", "bukkit"];

/// Search results at a time.
const PAGE: usize = 20;

#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
pub struct Addon {
    /// Without `.disabled`.
    pub file_name: String,
    pub title: String,
    pub version: Option<String>,
    pub enabled: bool,
    pub size: u64,
    /// The Modrinth project it was installed from.
    pub project_id: Option<String>,
}

/// A file name that stays inside the folder it is joined onto, on every system.
pub(super) fn plain_name(name: &str) -> Result<()> {
    let bad = name.is_empty()
        || name.len() > 200
        || name.starts_with('.')
        || name.ends_with(['.', ' '])
        || name.contains("..")
        || name
            .chars()
            .any(|c| c.is_control() || r#"/\:*?"<>|"#.contains(c));
    if bad {
        Err(Error::Other("That file name can't be used.".into()))
    } else {
        Ok(())
    }
}

/// A `.jar` name, without `.disabled`.
fn jar_name(name: &str) -> Result<&str> {
    let base = name.strip_suffix(".disabled").unwrap_or(name);
    plain_name(base)?;
    if base.len() > 4 && base.to_ascii_lowercase().ends_with(".jar") {
        Ok(base)
    } else {
        Err(Error::Other("Only .jar files can be added.".into()))
    }
}

/// `file` can be opened as a jar and has something in it.
pub(super) fn check_jar(file: &Path) -> Result<()> {
    let open = std::fs::File::open(file).at(file)?;
    match zip::ZipArchive::new(std::io::BufReader::new(open)) {
        Ok(zip) if !zip.is_empty() => Ok(()),
        _ => Err(Error::Other("That file is not a readable .jar.".into())),
    }
}

fn folder(config: &ServerConfig, dir: &Path) -> Result<PathBuf> {
    config
        .software
        .addons_dir()
        .map(|name| dir.join(name))
        .ok_or_else(|| Error::Other("Vanilla servers can't load plugins or mods.".into()))
}

pub(super) fn list(config: &ServerConfig, dir: &Path) -> Result<Vec<Addon>> {
    let Ok(folder) = folder(config, dir) else {
        return Ok(Vec::new());
    };
    Ok(mods::list(&folder, &mods::index_path(dir))?
        .into_iter()
        .map(|file| {
            let tracked = file.tracked;
            Addon {
                title: tracked
                    .as_ref()
                    .map_or_else(|| file.file_name.clone(), |t| t.title.clone()),
                version: tracked.as_ref().map(|t| t.version_number.clone()),
                project_id: tracked.map(|t| t.project_id),
                file_name: file.file_name,
                enabled: file.enabled,
                size: file.size,
            }
        })
        .collect())
}

/// Turn an add-on on or off. Returns whether it is on now.
pub(super) fn toggle(config: &ServerConfig, dir: &Path, name: &str) -> Result<bool> {
    let folder = folder(config, dir)?;
    let name = jar_name(name)?;
    let on = !folder.join(name).is_file();
    mods::set_enabled(&folder, name, on)?;
    Ok(on)
}

pub(super) fn delete(config: &ServerConfig, dir: &Path, name: &str) -> Result<()> {
    mods::remove(
        &folder(config, dir)?,
        &mods::index_path(dir),
        jar_name(name)?,
    )
}

/// Add a jar read from `from`, replacing one of the same name. It only appears in the folder once
/// it is whole and readable.
pub(super) fn add(
    config: &ServerConfig,
    dir: &Path,
    name: &str,
    from: &mut dyn std::io::Read,
) -> Result<()> {
    use std::io::Read as _;
    let folder = folder(config, dir)?;
    let name = jar_name(name)?;
    std::fs::create_dir_all(&folder).at(&folder)?;
    // Next to the folder, not in it: a starting server must not see a half-written jar.
    let mut part = tempfile::NamedTempFile::new_in(dir).at(dir)?;
    let size = std::io::copy(&mut from.take(MAX_UPLOAD_BYTES + 1), &mut part).at(part.path())?;
    if size > MAX_UPLOAD_BYTES {
        return Err(Error::Other("That file is too large.".into()));
    }
    check_jar(part.path())?;
    let index = mods::index_path(dir);
    // The old copy goes with its Modrinth record: this may be another version.
    mods::remove(&folder, &index, name)?;
    let dest = folder.join(name);
    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt;
        let readable = std::fs::Permissions::from_mode(0o644);
        part.as_file().set_permissions(readable).at(&dest)?;
    }
    part.persist(&dest).map_err(|e| Error::io(&dest, e.error))?;
    Ok(())
}

/// Search Modrinth for what this server can run.
pub(super) fn search(config: &ServerConfig, text: &str, offset: usize) -> Result<SearchPage> {
    let (loader, loaders) = match config.software {
        Software::Vanilla => return Ok(SearchPage::default()),
        Software::Fabric => (Some(LoaderKind::Fabric), Vec::new()),
        Software::Paper | Software::Purpur => (
            None,
            PLUGIN_LOADERS.iter().map(|l| (*l).to_owned()).collect(),
        ),
    };
    mods::search(&SearchQuery {
        text: text.to_owned(),
        game_version: config.mc_version.clone(),
        environment: loader.map(|_| Environment::Server),
        loader,
        loaders,
        offset,
        limit: PAGE,
        project_type: if config.software == Software::Fabric {
            ProjectType::Mod
        } else {
            ProjectType::Plugin
        },
        ..SearchQuery::default()
    })
}

/// Install a Modrinth project with what it depends on. Returns the titles.
pub(super) fn install(
    config: &ServerConfig,
    dir: &Path,
    project: &str,
    progress: Progress,
) -> Result<Vec<String>> {
    let folder = folder(config, dir)?;
    std::fs::create_dir_all(&folder).at(&folder)?;
    let index = mods::index_path(dir);
    let version = &config.mc_version;
    let installed = if config.software == Software::Fabric {
        mods::install(
            project,
            version,
            LoaderKind::Fabric,
            &folder,
            &index,
            progress,
        )?
    } else {
        mods::install_plugin(
            project,
            version,
            PLUGIN_LOADERS,
            config.software.label(),
            &folder,
            &index,
            progress,
        )?
    };
    Ok(installed.into_iter().map(|m| m.title).collect())
}

#[cfg(test)]
pub(super) mod tests {
    use super::super::config::tests::new_server;
    use super::*;
    use std::io::Write as _;

    pub fn jar_bytes() -> Vec<u8> {
        let mut zip = zip::ZipWriter::new(std::io::Cursor::new(Vec::new()));
        zip.start_file("plugin.yml", zip::write::SimpleFileOptions::default())
            .unwrap();
        zip.write_all(b"name: Test").unwrap();
        zip.finish().unwrap().into_inner()
    }

    fn config(software: Software) -> ServerConfig {
        ServerConfig {
            software,
            ..ServerConfig::create(&new_server("x"), &[], None).unwrap()
        }
    }

    #[test]
    fn a_jar_can_be_added_switched_off_and_deleted() {
        let dir = tempfile::tempdir().unwrap();
        let c = config(Software::Paper);
        add(&c, dir.path(), "Test-1.0.jar", &mut &jar_bytes()[..]).unwrap();
        assert!(dir.path().join("plugins/Test-1.0.jar").is_file());
        assert!(!toggle(&c, dir.path(), "Test-1.0.jar").unwrap());
        assert!(dir.path().join("plugins/Test-1.0.jar.disabled").is_file());
        let listed = list(&c, dir.path()).unwrap();
        assert_eq!(listed.len(), 1);
        assert_eq!(
            (listed[0].file_name.as_str(), listed[0].enabled),
            ("Test-1.0.jar", false)
        );
        // Adding it again replaces the disabled copy.
        add(&c, dir.path(), "Test-1.0.jar", &mut &jar_bytes()[..]).unwrap();
        assert_eq!(list(&c, dir.path()).unwrap().len(), 1);
        assert!(!toggle(&c, dir.path(), "Test-1.0.jar").unwrap());
        assert!(toggle(&c, dir.path(), "Test-1.0.jar.disabled").unwrap());
        delete(&c, dir.path(), "Test-1.0.jar").unwrap();
        assert!(list(&c, dir.path()).unwrap().is_empty());
    }

    #[test]
    fn fabric_uses_mods_and_vanilla_has_none() {
        let dir = tempfile::tempdir().unwrap();
        add(
            &config(Software::Fabric),
            dir.path(),
            "a.jar",
            &mut &jar_bytes()[..],
        )
        .unwrap();
        assert!(dir.path().join("mods/a.jar").is_file());
        let vanilla = config(Software::Vanilla);
        assert!(add(&vanilla, dir.path(), "a.jar", &mut &jar_bytes()[..]).is_err());
        assert!(list(&vanilla, dir.path()).unwrap().is_empty());
    }

    #[test]
    fn bad_names_and_files_leave_nothing_behind() {
        let dir = tempfile::tempdir().unwrap();
        let c = config(Software::Paper);
        for name in [
            "../evil.jar",
            "a/b.jar",
            "a\\b.jar",
            "C:evil.jar",
            ".jar",
            "x.exe",
            "",
            "a.jar\n",
            "x.jar:stream",
        ] {
            assert!(
                add(&c, dir.path(), name, &mut &jar_bytes()[..]).is_err(),
                "{name}"
            );
            assert!(toggle(&c, dir.path(), name).is_err(), "{name}");
            assert!(delete(&c, dir.path(), name).is_err(), "{name}");
        }
        assert!(add(&c, dir.path(), "a.jar", &mut &b"not a zip"[..]).is_err());
        assert!(list(&c, dir.path()).unwrap().is_empty());
        let left: Vec<_> = std::fs::read_dir(dir.path())
            .unwrap()
            .flatten()
            .map(|e| e.file_name())
            .collect();
        assert_eq!(left, ["plugins"]);
    }
}
