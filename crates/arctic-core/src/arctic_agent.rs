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

/// JVM flags for a game in `game_dir` that gets ArcticAgent: `-javaagent:…`, with `looks=off`
/// when the setting "Arctic skins, capes and icon on other instances" is off (the agent then only
/// says so in the log). Nothing when the Arctic Client or Polarium is in its mods folder, or the
/// jar can't be written.
pub fn flags(cache: &Path, game_dir: &Path, looks: bool) -> Vec<String> {
    let mods = game_dir.join("mods");
    if mods.join(crate::arctic_mod::FILE_NAME).is_file() || crate::mods::polarium::installed(&mods)
    {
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
    if options.is_empty() {
        vec![format!("-javaagent:{path}")]
    } else {
        vec![format!("-javaagent:{path}={}", options.join(","))]
    }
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
        let first = flags(cache.path(), game.path(), true);
        assert_eq!(first.len(), 1, "{first:?}");
        assert!(!first[0].contains('='), "no options by default: {first:?}");
        let jar = agent_path(&first[0]);
        assert_eq!(fs::read(&jar).unwrap(), JAR);
        assert!(
            crate::arctic_mod::jar_usable(&jar),
            "the JVM needs Premain-Class"
        );
        // Written once.
        assert_eq!(flags(cache.path(), game.path(), true), first);
    }

    #[test]
    fn the_setting_off_tells_the_agent() {
        let cache = tempfile::tempdir().unwrap();
        let game = tempfile::tempdir().unwrap();
        let off = flags(cache.path(), game.path(), false);
        assert_eq!(off.len(), 1);
        assert!(off[0].ends_with("=looks=off"), "{off:?}");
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
            assert!(flags(cache.path(), game.path(), true).is_empty(), "{file}");
        }
    }

    #[test]
    fn a_damaged_cached_jar_is_written_again() {
        let cache = tempfile::tempdir().unwrap();
        let game = tempfile::tempdir().unwrap();
        let jar = agent_path(&flags(cache.path(), game.path(), true)[0]);
        fs::write(&jar, b"cut off").unwrap();
        flags(cache.path(), game.path(), true);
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
