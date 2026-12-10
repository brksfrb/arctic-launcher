//! ArcticAgent for games without the Arctic Client (Vanilla, Fabric, Forge, NeoForge, Quilt):
//! Arctic players' skins, plain capes and the Arctic icon next to their names.
//!
//! The agent (`mod/agent`, built into `mod/dist/agent/arctic-agent.jar`) only changes how skin
//! and cape textures are looked up and how names are drawn; login, joining servers, chat signing
//! and profile keys stay as they are. Games with the Arctic Client or Polarium don't get it (the
//! client does all of this itself), nor "Pure vanilla" instances.

use std::fs;
use std::io::Write;
use std::path::{Path, PathBuf};

use sha1::{Digest, Sha1};

/// The agent jar, built by `mod/gradlew -p mod/agent dist`.
const JAR: &[u8] = include_bytes!("../../../mod/dist/agent/arctic-agent.jar");
/// Folder in the launcher's cache that holds it.
const DIR: &str = "agent";

/// The account a game is started with, as the agent is told about it.
#[derive(Debug, Clone, Copy)]
pub struct Account<'a> {
    pub uuid: &'a str,
    pub name: &'a str,
}

/// JVM flags for a game in `game_dir` that gets ArcticAgent: `-javaagent:…`, with `looks=off`
/// when the setting "Arctic skins, capes and icon on other instances" is off (the agent then only
/// says so in the log), and the account's UUID and name: offline-mode servers give the account
/// another UUID, and the agent still asks Arctic for its look by the real one. Nothing when the
/// Arctic Client or Polarium is in its mods folder, or the jar can't be written.
pub fn flags(
    cache: &Path,
    game_dir: &Path,
    looks: bool,
    account: Option<Account<'_>>,
) -> Vec<String> {
    if client_installed(game_dir) {
        return Vec::new();
    }
    let path = match ensure(cache) {
        Ok(path) => path,
        Err(e) => {
            log::warn!("ArcticAgent not attached: {e}");
            return Vec::new();
        }
    };
    let path = path.to_string_lossy().replace('\\', "/");
    // The JVM reads everything after the first '=' as the agent's options.
    if path.contains('=') {
        log::warn!("ArcticAgent not attached: its path has a '=' in it ({path})");
        return Vec::new();
    }
    let mut options = Vec::new();
    if !looks {
        options.push("looks=off".to_owned());
    }
    let server = crate::cosmetics::base_url();
    if server != crate::cosmetics::DEFAULT_URL && !server.contains(',') {
        options.push(format!("server={server}"));
    }
    if let Some((uuid, name)) = account.filter(|_| looks).and_then(account_options) {
        options.push(format!("self={uuid}"));
        options.push(format!("name={name}"));
    }
    if options.is_empty() {
        vec![format!("-javaagent:{path}")]
    } else {
        vec![format!("-javaagent:{path}={}", options.join(","))]
    }
}

/// Whether the Arctic Client or Polarium is in the game's mods folder (the agent stays out then).
pub fn client_installed(game_dir: &Path) -> bool {
    let mods = game_dir.join("mods");
    mods.join(crate::arctic_mod::FILE_NAME).is_file() || crate::mods::polarium::installed(&mods)
}

/// The account's UUID (32 lowercase hex digits) and name, when both are what Minecraft allows (they
/// go into a comma-separated option list).
fn account_options(account: Account<'_>) -> Option<(String, &str)> {
    let uuid = account.uuid.replace('-', "").to_ascii_lowercase();
    let name_ok = (1..=16).contains(&account.name.len())
        && account
            .name
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || b == b'_');
    (uuid.len() == 32 && uuid.bytes().all(|b| b.is_ascii_hexdigit()) && name_ok)
        .then_some((uuid, account.name))
}

/// The jar in the cache, written if missing. Its name carries a hash of its contents, so a newer
/// launcher never writes over the one a running game has open (Windows locks it).
fn ensure(cache: &Path) -> std::io::Result<PathBuf> {
    let hash = hex::encode(Sha1::digest(JAR));
    let dir = cache.join(DIR);
    let path = dir.join(format!("arctic-agent-{}.jar", &hash[..12]));
    if fs::metadata(&path).is_ok_and(|m| m.len() == JAR.len() as u64) {
        return Ok(path);
    }
    fs::create_dir_all(&dir)?;
    // Written next to it and moved into place: two games starting at once never see half a jar.
    let part = dir.join(format!(
        "arctic-agent-{}.{}.part",
        &hash[..12],
        std::process::id()
    ));
    let written = fs::File::create(&part).and_then(|mut f| {
        f.write_all(JAR)?;
        f.sync_all()
    });
    if let Err(e) = written.and_then(|()| fs::rename(&part, &path)) {
        let _ = fs::remove_file(&part);
        // Another launcher may have put it there meanwhile.
        if fs::metadata(&path).is_ok_and(|m| m.len() == JAR.len() as u64) {
            return Ok(path);
        }
        return Err(e);
    }
    // Older agents are left for games that may still run them; they are a few hundred KB.
    Ok(path)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn agent_path(flag: &str) -> PathBuf {
        let rest = flag.strip_prefix("-javaagent:").expect("an agent flag");
        PathBuf::from(rest.split('=').next().unwrap())
    }

    #[test]
    fn a_game_without_the_client_gets_the_agent() {
        let cache = tempfile::tempdir().unwrap();
        let game = tempfile::tempdir().unwrap();
        let first = flags(cache.path(), game.path(), true, None);
        assert_eq!(first.len(), 1, "{first:?}");
        assert!(!first[0].contains('='), "no options by default: {first:?}");
        let jar = agent_path(&first[0]);
        assert_eq!(fs::read(&jar).unwrap(), JAR);
        assert!(
            crate::arctic_mod::jar_usable(&jar),
            "the JVM needs Premain-Class"
        );
        // Written once.
        assert_eq!(flags(cache.path(), game.path(), true, None), first);
    }

    #[test]
    fn the_setting_off_tells_the_agent() {
        let cache = tempfile::tempdir().unwrap();
        let game = tempfile::tempdir().unwrap();
        let off = flags(cache.path(), game.path(), false, None);
        assert_eq!(off.len(), 1);
        assert!(off[0].ends_with("=looks=off"), "{off:?}");
    }

    #[test]
    fn the_agent_is_told_the_account() {
        let cache = tempfile::tempdir().unwrap();
        let game = tempfile::tempdir().unwrap();
        let account = Account {
            uuid: "15CA04C0-1037-40f1-bb70-0438e7761362",
            name: "brksfrb2",
        };
        let with = flags(cache.path(), game.path(), true, Some(account));
        assert!(
            with[0].ends_with("=self=15ca04c0103740f1bb700438e7761362,name=brksfrb2"),
            "{with:?}"
        );
        // Not when looks are off, nor with anything that could break the option list.
        let off = flags(cache.path(), game.path(), false, Some(account));
        assert!(off[0].ends_with("=looks=off"), "{off:?}");
        for (uuid, name) in [
            ("15ca04c0103740f1bb700438e7761362", "a,looks=off"),
            ("15ca04c0103740f1bb700438e7761362", ""),
            ("15ca04c0103740f1bb700438e7761362", "seventeen_chars_x"),
            ("not-a-uuid", "brksfrb2"),
        ] {
            let flag = flags(
                cache.path(),
                game.path(),
                true,
                Some(Account { uuid, name }),
            );
            assert!(!flag[0].contains('='), "{uuid} {name}: {flag:?}");
        }
    }

    #[test]
    fn games_with_the_arctic_client_or_polarium_get_none() {
        let cache = tempfile::tempdir().unwrap();
        for file in [
            crate::arctic_mod::FILE_NAME,
            crate::mods::polarium::FILE_NAME,
        ] {
            let game = tempfile::tempdir().unwrap();
            fs::create_dir_all(game.path().join("mods")).unwrap();
            fs::write(game.path().join("mods").join(file), b"jar").unwrap();
            assert!(
                flags(cache.path(), game.path(), true, None).is_empty(),
                "{file}"
            );
        }
    }

    #[test]
    fn a_damaged_cached_jar_is_written_again() {
        let cache = tempfile::tempdir().unwrap();
        let game = tempfile::tempdir().unwrap();
        let jar = agent_path(&flags(cache.path(), game.path(), true, None)[0]);
        fs::write(&jar, b"cut off").unwrap();
        flags(cache.path(), game.path(), true, None);
        assert_eq!(fs::read(&jar).unwrap(), JAR);
    }

    #[test]
    fn the_embedded_jar_is_a_java_agent_for_java_8() {
        let mut zip = zip::ZipArchive::new(std::io::Cursor::new(JAR)).unwrap();
        let mut manifest = String::new();
        std::io::Read::read_to_string(
            &mut zip.by_name("META-INF/MANIFEST.MF").unwrap(),
            &mut manifest,
        )
        .unwrap();
        assert!(manifest.contains("Premain-Class: com.arcticlauncher.agent.Agent"));
        let mut class = Vec::new();
        std::io::Read::read_to_end(
            &mut zip.by_name("com/arcticlauncher/agent/Agent.class").unwrap(),
            &mut class,
        )
        .unwrap();
        // Class file major version 52: runs on 1.8.9's Java 8.
        assert_eq!(&class[..4], &[0xca, 0xfe, 0xba, 0xbe]);
        assert_eq!(u16::from_be_bytes([class[6], class[7]]), 52);
        // ASM is moved into the agent's package: loaders ship their own.
        assert!(zip.file_names().all(|n| !n.starts_with("org/objectweb/")));
    }
}
