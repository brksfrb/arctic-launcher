//! Self-update from GitHub Releases.
//!
//! * **Channels**: `Stable` only considers full releases; `Beta` also
//!   considers pre-releases.
//! * **Optional vs required**: a release is *required* when its notes contain
//!   `<!-- arctic:required -->`, or when the running version is older than a
//!   `<!-- arctic:min-supported=X.Y.Z -->` marker. Required updates block
//!   launching until installed; optional ones show a dismissible banner.
//! * **Integrity**: the Windows asset must carry a GitHub `sha256:` digest,
//!   which is verified before the running executable is replaced.
//!
//! The whole launcher is one small executable, so an update is a single
//! download + in-place swap + restart.

use std::fs;
use std::io::{Read, Write};
use std::path::{Path, PathBuf};
use std::process::Command;

use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};

use crate::error::IoContext;
use crate::net::{agent, body_timeout, get_json};
use crate::storage::DataDirs;
use crate::{APP_VERSION, Error, Progress, ProgressInfo, Result};

pub mod notes;

pub use notes::ReleaseNotes;

pub const GITHUB_REPO: &str = "brksfrb/arctic-launcher";
/// Personal test builds flip this to true: such an exe carries an unreleased Arctic Client pack,
/// so it never offers or installs a public release over itself. Must stay false on release branches.
/// Every update path (start-up check, background auto-install, manual check) goes through [`check`].
const PERSONAL_BUILD: bool = false;

/// Whether this build uses a public release version for the unsigned-build notice.
pub fn is_release_build() -> bool {
    !cfg!(debug_assertions) && is_release_version(APP_VERSION, PERSONAL_BUILD)
}

fn is_release_version(version: &str, personal: bool) -> bool {
    !personal
        && semver::Version::parse(version).is_ok_and(|version| {
            let prerelease = version.pre.as_str().split('.').next().unwrap_or_default();
            version.build.is_empty() && matches!(prerelease, "" | "alpha" | "beta" | "rc")
        })
}

/// Flatpak owns the installed executable and updates it through its signed repository.
pub fn managed_by_flatpak() -> bool {
    cfg!(target_os = "linux") && std::path::Path::new("/.flatpak-info").is_file()
}
/// Release asset of the launcher for this platform.
#[cfg(windows)]
pub const PLATFORM_ASSET: &str = "arctic-launcher-windows-x64.exe";
/// macOS: the launcher program inside `Arctic Launcher.app` (Apple Silicon
/// and Intel in one), which an update replaces.
#[cfg(target_os = "macos")]
pub const PLATFORM_ASSET: &str = "arctic-launcher-macos";
#[cfg(not(any(windows, target_os = "macos")))]
pub const PLATFORM_ASSET: &str = "arctic-launcher-linux-x64.AppImage";
const REQUIRED_MARKER: &str = "<!-- arctic:required -->";
const MIN_SUPPORTED_PREFIX: &str = "<!-- arctic:min-supported=";
const RELEASES_PER_PAGE: u32 = 20;
const CHUNK: usize = 64 * 1024;

#[derive(Debug, Clone, Copy, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "lowercase")]
pub enum UpdateChannel {
    #[default]
    Stable,
    Beta,
}

#[derive(Debug, Clone, PartialEq)]
pub struct UpdateInfo {
    pub version: semver::Version,
    pub required: bool,
    pub notes: String,
    pub page_url: String,
    pub asset_url: String,
    pub asset_size: u64,
    /// Lowercase hex SHA-256 of the asset.
    pub sha256: String,
}

#[derive(Debug, Deserialize)]
struct Release {
    tag_name: String,
    #[serde(default)]
    body: Option<String>,
    prerelease: bool,
    draft: bool,
    html_url: String,
    assets: Vec<Asset>,
}

#[derive(Debug, Deserialize)]
struct Asset {
    name: String,
    browser_download_url: String,
    size: u64,
    digest: Option<String>,
}

/// Ask GitHub for the newest applicable release. `Ok(None)` = up to date.
pub fn check(channel: UpdateChannel) -> Result<Option<UpdateInfo>> {
    if managed_by_flatpak() || PERSONAL_BUILD {
        return Ok(None);
    }
    let url =
        format!("https://api.github.com/repos/{GITHUB_REPO}/releases?per_page={RELEASES_PER_PAGE}");
    let releases: Vec<Release> = get_json(&url)?;
    let current = semver::Version::parse(APP_VERSION).map_err(|e| Error::Other(e.to_string()))?;
    Ok(pick_update(&releases, channel, &current))
}

/// What changed since `since` (the version that ran before an update), up to this version:
/// every release in between, newest first. Pre-releases count only on the beta channel.
pub fn notes_since(channel: UpdateChannel, since: &str) -> Result<ReleaseNotes> {
    let url =
        format!("https://api.github.com/repos/{GITHUB_REPO}/releases?per_page={RELEASES_PER_PAGE}");
    let releases: Vec<Release> = get_json(&url)?;
    let current = semver::Version::parse(APP_VERSION).map_err(|e| Error::Other(e.to_string()))?;
    let since = parse_tag(since);
    Ok(collect_notes(&releases, channel, since.as_ref(), &current))
}

fn collect_notes(
    releases: &[Release],
    channel: UpdateChannel,
    since: Option<&semver::Version>,
    current: &semver::Version,
) -> ReleaseNotes {
    let mut in_range: Vec<(semver::Version, &Release)> = releases
        .iter()
        .filter(|r| !r.draft && (channel == UpdateChannel::Beta || !r.prerelease))
        .filter_map(|r| parse_tag(&r.tag_name).map(|v| (v, r)))
        .filter(|(v, _)| v <= current && since.is_none_or(|s| v > s))
        .collect();
    in_range.sort_by(|a, b| b.0.cmp(&a.0));
    // Without a known previous version, only this one's notes.
    if since.is_none() {
        in_range.truncate(1);
    }
    let mut notes = ReleaseNotes::default();
    for (_, release) in in_range {
        notes.append(notes::parse(release.body.as_deref().unwrap_or_default()));
    }
    notes
}

fn pick_update(
    releases: &[Release],
    channel: UpdateChannel,
    current: &semver::Version,
) -> Option<UpdateInfo> {
    let eligible = releases
        .iter()
        .filter(|r| !r.draft && (channel == UpdateChannel::Beta || !r.prerelease))
        .filter_map(|r| parse_tag(&r.tag_name).map(|v| (v, r)))
        .filter(|(v, _)| v > current);
    let (version, release) = eligible.max_by(|a, b| a.0.cmp(&b.0))?;
    let asset = release.assets.iter().find(|a| a.name == PLATFORM_ASSET)?;
    let sha256 = asset
        .digest
        .as_deref()?
        .strip_prefix("sha256:")?
        .to_lowercase();
    let notes = release.body.clone().unwrap_or_default();
    Some(UpdateInfo {
        required: is_required(&notes, current),
        version,
        notes,
        page_url: release.html_url.clone(),
        asset_url: asset.browser_download_url.clone(),
        asset_size: asset.size,
        sha256,
    })
}

fn parse_tag(tag: &str) -> Option<semver::Version> {
    semver::Version::parse(tag.trim_start_matches('v')).ok()
}

fn is_required(notes: &str, current: &semver::Version) -> bool {
    let min_supported = notes
        .split(MIN_SUPPORTED_PREFIX)
        .nth(1)
        .and_then(|rest| rest.split("-->").next())
        .and_then(|v| parse_tag(v.trim()));
    notes.contains(REQUIRED_MARKER) || min_supported.is_some_and(|min| current < &min)
}

/// Download, verify and swap in the new executable. Call `restart` afterwards.
pub fn download_and_apply(dirs: &DataDirs, info: &UpdateInfo, progress: Progress) -> Result<()> {
    if managed_by_flatpak() {
        return Err(Error::Other(
            "Update Arctic Launcher through your Linux software manager.".into(),
        ));
    }
    let dir = dirs.cache().join("updates");
    fs::create_dir_all(&dir).at(&dir)?;
    let path = dir.join(format!("arctic-launcher-{}.exe", info.version));

    let mut resp = agent()
        .get(&info.asset_url)
        .config()
        .timeout_recv_body(Some(body_timeout(Some(info.asset_size))))
        .build()
        .call()?;
    let mut reader = resp.body_mut().as_reader();
    let mut file = fs::File::create(&path).at(&path)?;
    let mut hasher = Sha256::new();
    let mut buf = vec![0u8; CHUNK];
    let mut done = 0u64;
    loop {
        let n = reader.read(&mut buf).at(&path)?;
        if n == 0 {
            break;
        }
        hasher.update(&buf[..n]);
        file.write_all(&buf[..n]).at(&path)?;
        done += n as u64;
        progress(ProgressInfo {
            stage: "Downloading update",
            done: 0,
            total: 1,
            bytes_done: done,
            bytes_total: info.asset_size,
        });
    }
    drop(file);

    if hex::encode(hasher.finalize()) != info.sha256 {
        let _ = fs::remove_file(&path);
        return Err(Error::Checksum(PLATFORM_ASSET.into()));
    }
    replace_running_launcher(&path)?;
    let _ = fs::remove_file(&path);
    Ok(())
}

fn replace_running_launcher(downloaded: &Path) -> Result<()> {
    if let Some(target) = crate::storage::running_appimage_path() {
        return replace_appimage(downloaded, &target);
    }
    self_replace::self_replace(downloaded)
        .map_err(|e| Error::Other(format!("could not install update: {e}")))
}

#[cfg(unix)]
fn replace_appimage(downloaded: &Path, target: &Path) -> Result<()> {
    use std::os::unix::fs::PermissionsExt;

    let mode = fs::metadata(target)
        .map(|m| m.permissions().mode() | 0o100)
        .unwrap_or(0o755);
    let parent = target
        .parent()
        .filter(|p| !p.as_os_str().is_empty())
        .ok_or_else(|| Error::Other(format!("invalid AppImage path: {}", target.display())))?;
    let mut staged = tempfile::NamedTempFile::new_in(parent).at(target)?;
    let mut src = fs::File::open(downloaded).at(downloaded)?;
    std::io::copy(&mut src, staged.as_file_mut()).at(target)?;
    staged.as_file().sync_all().at(target)?;
    fs::set_permissions(staged.path(), fs::Permissions::from_mode(mode)).at(target)?;
    staged.persist(target).map_err(|e| {
        Error::Other(format!(
            "could not install update at {}: {}",
            target.display(),
            e.error
        ))
    })?;
    Ok(())
}

#[cfg(not(unix))]
fn replace_appimage(_downloaded: &Path, _target: &Path) -> Result<()> {
    unreachable!("AppImage updates only run on Linux")
}

/// The hidden copies of the launcher that a cut-short update leaves beside the executable
/// (`.<name>.<random>.exe`, made by the self-replace step), removed. How many went.
pub fn remove_update_leftovers() -> usize {
    crate::storage::current_launcher_exe().map_or(0, |exe| remove_leftovers_beside(&exe))
}

fn remove_leftovers_beside(exe: &Path) -> usize {
    let (Some(dir), Some(stem)) = (exe.parent(), exe.file_stem().and_then(|s| s.to_str())) else {
        return 0;
    };
    let prefix = format!(".{stem}.");
    let Ok(entries) = fs::read_dir(dir) else {
        return 0;
    };
    entries
        .flatten()
        .filter(|entry| {
            entry.path() != exe
                && entry
                    .file_name()
                    .to_str()
                    .is_some_and(|name| name.starts_with(&prefix))
                && entry.file_type().is_ok_and(|kind| kind.is_file())
        })
        // One still running (the helper of an update in progress) can't be deleted: it stays.
        .filter(|entry| fs::remove_file(entry.path()).is_ok())
        .count()
}

/// Start the (new) executable and let the caller exit. `--replace` tells it
/// to take over instead of handing off to this still-running process.
pub fn restart() -> Result<()> {
    restart_with(&[])
}

/// [`restart`], passing the new executable these arguments too.
pub fn restart_with(args: &[&str]) -> Result<()> {
    let appimage = crate::storage::running_appimage_path();
    let exe: PathBuf = match &appimage {
        Some(path) => path.clone(),
        None => std::env::current_exe().map_err(|e| Error::Other(e.to_string()))?,
    };
    let mut cmd = Command::new(&exe);
    if appimage.is_some() {
        // Clear the old mount variables so the replacement AppImage runtime mounts fresh.
        cmd.env_remove("APPDIR").env_remove("APPIMAGE");
    }
    cmd.arg("--replace").args(args).spawn().at(&exe)?;
    Ok(())
}

#[cfg(test)]
mod tests {
    #[test]
    fn leftovers_of_a_cut_short_update_are_removed() {
        let dir = tempfile::tempdir().unwrap();
        let exe = dir.path().join("arctic-launcher-windows-x64.exe");
        std::fs::write(&exe, b"launcher").unwrap();
        std::fs::write(
            dir.path()
                .join(".arctic-launcher-windows-x64.arxohzxbnayhtyyv.exe"),
            b"old",
        )
        .unwrap();
        std::fs::write(
            dir.path()
                .join(".arctic-launcher-windows-x64.jhbacjhgszkeqflbk.exe"),
            b"old",
        )
        .unwrap();
        std::fs::write(dir.path().join(".other-program.abc.exe"), b"theirs").unwrap();
        std::fs::write(dir.path().join("notes.txt"), b"mine").unwrap();
        assert_eq!(super::remove_leftovers_beside(&exe), 2);
        assert!(exe.exists());
        assert!(dir.path().join(".other-program.abc.exe").exists());
        assert!(dir.path().join("notes.txt").exists());
        assert_eq!(super::remove_leftovers_beside(&exe), 0);
    }

    #[cfg(unix)]
    #[test]
    fn replace_appimage_atomically_overwrites_and_keeps_executable_bit() {
        use std::os::unix::fs::PermissionsExt;

        let dir = tempfile::tempdir().unwrap();
        let target = dir.path().join("arctic-launcher-linux-x64.AppImage");
        let downloaded = dir.path().join("update.tmp");
        std::fs::write(&target, b"old-appimage").unwrap();
        std::fs::set_permissions(&target, std::fs::Permissions::from_mode(0o750)).unwrap();
        std::fs::write(&downloaded, b"new-appimage").unwrap();

        super::replace_appimage(&downloaded, &target).unwrap();

        assert_eq!(std::fs::read(&target).unwrap(), b"new-appimage");
        let mode = std::fs::metadata(&target).unwrap().permissions().mode() & 0o777;
        assert_eq!(mode, 0o750);
    }

    use super::*;

    fn release(tag: &str, prerelease: bool, body: &str, digest: Option<&str>) -> Release {
        Release {
            tag_name: tag.into(),
            body: Some(body.into()),
            prerelease,
            draft: false,
            html_url: format!("https://example/{tag}"),
            assets: vec![Asset {
                name: PLATFORM_ASSET.into(),
                browser_download_url: "u".into(),
                size: 10,
                digest: digest.map(str::to_owned),
            }],
        }
    }

    fn v(s: &str) -> semver::Version {
        semver::Version::parse(s).unwrap()
    }

    #[test]
    fn stable_skips_prereleases() {
        let rs = [
            release("v0.3.0-beta.1", true, "", Some("sha256:AB")),
            release("v0.2.0", false, "", Some("sha256:AB")),
        ];
        let stable = pick_update(&rs, UpdateChannel::Stable, &v("0.1.0")).unwrap();
        assert_eq!(stable.version, v("0.2.0"));
        assert_eq!(stable.sha256, "ab");
        let beta = pick_update(&rs, UpdateChannel::Beta, &v("0.1.0")).unwrap();
        assert_eq!(beta.version, v("0.3.0-beta.1"));
    }

    #[test]
    fn up_to_date_or_missing_digest_yields_none() {
        let rs = [release("v0.1.0", false, "", Some("sha256:ab"))];
        assert!(pick_update(&rs, UpdateChannel::Stable, &v("0.1.0")).is_none());
        let rs = [release("v0.2.0", false, "", None)];
        assert!(pick_update(&rs, UpdateChannel::Stable, &v("0.1.0")).is_none());
    }

    #[test]
    fn notes_cover_versions_after_the_previous_one() {
        let rs = [
            release(
                "v0.4.0",
                false,
                "### Fixed
- future",
                Some("sha256:ab"),
            ),
            release(
                "v0.3.4",
                false,
                "### Fixed
- four",
                Some("sha256:ab"),
            ),
            release(
                "v0.3.4-beta.1",
                true,
                "### Fixed
- beta",
                Some("sha256:ab"),
            ),
            release(
                "v0.3.3",
                false,
                "### Emotes
- three",
                Some("sha256:ab"),
            ),
            release(
                "v0.3.2",
                false,
                "### Fixed
- two",
                Some("sha256:ab"),
            ),
        ];
        let notes = collect_notes(&rs, UpdateChannel::Stable, Some(&v("0.3.2")), &v("0.3.4"));
        assert_eq!(notes.fixed, vec![notes::NoteLine::Bullet("four".into())]);
        assert_eq!(notes.new.len(), 1);
        let only_current = collect_notes(&rs, UpdateChannel::Stable, None, &v("0.3.4"));
        assert!(only_current.new.is_empty());
        assert_eq!(only_current.fixed.len(), 1);
    }

    #[test]
    fn required_markers() {
        assert!(is_required("fix <!-- arctic:required -->", &v("0.1.0")));
        assert!(is_required(
            "<!-- arctic:min-supported=0.2.0 -->",
            &v("0.1.5")
        ));
        assert!(!is_required(
            "<!-- arctic:min-supported=0.2.0 -->",
            &v("0.2.0")
        ));
        assert!(!is_required("just notes", &v("0.1.0")));
    }
}

#[cfg(test)]
mod release_build_tests {
    use super::is_release_version;

    #[test]
    fn release_versions_exclude_personal_and_local_versions() {
        for version in ["0.6.6", "0.6.0-beta.2", "0.6.0-rc.1"] {
            assert!(is_release_version(version, false));
            assert!(!is_release_version(version, true));
        }
        for version in [
            "dev",
            "0.6.6-dev",
            "0.6.6-test.1",
            "0.6.6-personal",
            "0.6.6+local",
        ] {
            assert!(!is_release_version(version, false));
        }
    }
}
