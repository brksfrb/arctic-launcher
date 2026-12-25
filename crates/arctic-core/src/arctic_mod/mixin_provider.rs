//! Legacy Forge mods that provide Mixin to other mods and start it themselves from their coremod
//! (MixinBooter, UniMixins and the like).
//!
//! Only one Mixin can run in a LaunchWrapper game, and these mods call into their own copy as soon
//! as Forge loads them: with the Arctic Client's bundled Mixin first on the class path, MixinBooter
//! 12.8 stops Forge 1.8.9 with `NoSuchMethodError: IMixinTransformer.couldTransformClass`
//! (Crash #1209). When one is in the instance, the Arctic Client goes in without its own Mixin
//! ([`super::ForgeStrip`]) and its mixin config runs on the provider's.
//!
//! Other mods that merely bundle a Mixin keep today's behaviour: the Arctic Client's newer Mixin
//! loads first, which is what keeps their older copies from breaking it.

use std::fs;
use std::io::{Cursor, Read, Seek};
use std::path::{Path, PathBuf};

/// A mod in `mods/` that provides Mixin.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct MixinProvider {
    /// Its file, as Forge finds it (`!mixinbooter-12.8.jar`, `1.8.9/unimixins.jar`).
    pub file: String,
    /// The mod's name (`MixinBooter`).
    pub name: &'static str,
    /// It ships MixinExtras too, so the Arctic Client leaves its own copy out.
    pub mixin_extras: bool,
}

/// Packages only these mods have, and their names. They provide Mixin to every other mod and
/// start it in their own coremod, so theirs has to be the one that runs.
const PROVIDERS: &[(&str, &str)] = &[
    ("zone/rong/mixinbooter/", "MixinBooter"),
    ("io/github/legacymoddingmc/unimixins/", "UniMixins"),
    ("ru/timeconqueror/spongemixins/", "SpongeMixins"),
    ("io/github/tox1cozz/mixinbooterlegacy/", "MixinBooterLegacy"),
    ("fermiumbooter/", "FermiumBooter"),
];

/// Mixin 0.8 or newer (0.7 has no such interface).
const TRANSFORMER: &str = "org/spongepowered/asm/mixin/transformer/IMixinTransformer.class";
/// What the Arctic Client's manifest names as its tweaker: without it in the provider, Forge could
/// not load the jar's `TweakClass`.
const TWEAKER: &str = "org/spongepowered/asm/launch/MixinTweaker.class";
const EXTRAS: &str = "com/llamalad7/mixinextras/MixinExtrasBootstrap.class";

/// The provider a class belongs to (`zone.rong.mixinbooter.MixinBooterPlugin`: MixinBooter).
pub(crate) fn provider_of_class(class: &str) -> Option<&'static str> {
    let path = class.replace('.', "/");
    PROVIDERS
        .iter()
        .find(|(package, _)| path.starts_with(package))
        .map(|(_, name)| *name)
}

/// Nested jars are read into memory: a bound on how much.
const MAX_NESTED_SIZE: u64 = 64 * 1024 * 1024;
const MAX_NESTED_JARS: usize = 32;

/// The provider Forge loads first, if any: the jars in `mods/` and `mods/<game version>/` (what
/// Forge's `CoreModManager` reads: names ending in `.jar`, so `.jar.disabled` is off), in Forge's
/// order (file name, ignoring case). `arctic-mod.jar` never counts.
pub fn find(mods_dir: &Path, game_version: &str) -> Option<MixinProvider> {
    let mut jars: Vec<(String, PathBuf)> = Vec::new();
    for (dir, prefix) in [
        (mods_dir.to_path_buf(), String::new()),
        (mods_dir.join(game_version), format!("{game_version}/")),
    ] {
        let Ok(entries) = fs::read_dir(&dir) else {
            continue;
        };
        for entry in entries.flatten() {
            let name = entry.file_name().to_string_lossy().into_owned();
            if !name.ends_with(".jar") || name == super::FILE_NAME {
                continue;
            }
            if entry
                .file_type()
                .is_ok_and(|t| t.is_file() || t.is_symlink())
            {
                jars.push((format!("{prefix}{name}"), entry.path()));
            }
        }
    }
    jars.sort_by_cached_key(|(name, _)| name.rsplit('/').next().unwrap_or(name).to_lowercase());
    jars.into_iter().find_map(|(file, path)| {
        let found = fs::File::open(&path)
            .ok()
            .and_then(|f| zip::ZipArchive::new(f).ok())
            .and_then(|mut zip| inspect(&mut zip, 0));
        found.map(|(name, mixin_extras)| MixinProvider {
            file,
            name,
            mixin_extras,
        })
    })
}

/// What a jar provides: the provider's name and whether it ships MixinExtras. `depth`: how far
/// inside other jars this one is.
fn inspect<R: Read + Seek>(
    zip: &mut zip::ZipArchive<R>,
    depth: u8,
) -> Option<(&'static str, bool)> {
    let names: Vec<String> = zip.file_names().map(str::to_owned).collect();
    let has = |entry: &str| names.iter().any(|n| n == entry);
    if let Some(&(_, name)) = PROVIDERS
        .iter()
        .find(|(package, _)| names.iter().any(|n| n.starts_with(package)))
    {
        if has(TRANSFORMER) && has(TWEAKER) {
            return Some((name, has(EXTRAS)));
        }
        // Its Mixin may sit in a jar inside it (FermiumBooter's META-INF/fermiumbooter/mixin.jar).
        if depth == 0 {
            let nested = names.iter().filter(|n| n.ends_with(".jar"));
            for entry in nested.take(MAX_NESTED_JARS) {
                if let Some(inner) = nested_jar(zip, entry) {
                    let inner_names: Vec<&str> = inner.file_names().collect();
                    if inner_names.contains(&TRANSFORMER) && inner_names.contains(&TWEAKER) {
                        return Some((name, has(EXTRAS) || inner_names.contains(&EXTRAS)));
                    }
                }
            }
        }
        return None;
    }
    // Forge extracts the jars a manifest lists in `ContainedDeps` into mods/<game version>/ and
    // loads them as mods of their own, on the same start: a provider can arrive that way.
    if depth == 0 {
        for entry in contained_deps(zip).into_iter().take(MAX_NESTED_JARS) {
            if let Some(mut inner) = nested_jar(zip, &entry)
                && let Some(found) = inspect(&mut inner, depth + 1)
            {
                return Some(found);
            }
        }
    }
    None
}

/// The jar stored at `entry`, if it is not too big to read.
fn nested_jar<R: Read + Seek>(
    zip: &mut zip::ZipArchive<R>,
    entry: &str,
) -> Option<zip::ZipArchive<Cursor<Vec<u8>>>> {
    let file = zip.by_name(entry).ok()?;
    if file.size() > MAX_NESTED_SIZE {
        return None;
    }
    let mut bytes = Vec::new();
    file.take(MAX_NESTED_SIZE).read_to_end(&mut bytes).ok()?;
    zip::ZipArchive::new(Cursor::new(bytes)).ok()
}

/// The entries the manifest's `ContainedDeps` names (space separated, as Forge splits them).
fn contained_deps<R: Read + Seek>(zip: &mut zip::ZipArchive<R>) -> Vec<String> {
    let mut text = String::new();
    let Ok(mut manifest) = zip.by_name("META-INF/MANIFEST.MF") else {
        return Vec::new();
    };
    if manifest
        .by_ref()
        .take(1024 * 1024)
        .read_to_string(&mut text)
        .is_err()
    {
        return Vec::new();
    }
    manifest_value(&text, "ContainedDeps")
        .map(|deps| {
            deps.split(' ')
                .filter(|d| !d.is_empty())
                .map(str::to_owned)
                .collect()
        })
        .unwrap_or_default()
}

/// A main-section manifest attribute, continuation lines (starting with a space) joined.
fn manifest_value(text: &str, key: &str) -> Option<String> {
    let mut value: Option<String> = None;
    for line in text.lines() {
        let line = line.strip_suffix('\r').unwrap_or(line);
        if line.is_empty() {
            break;
        }
        if let Some(rest) = line.strip_prefix(' ') {
            if let Some(value) = value.as_mut() {
                value.push_str(rest);
            }
            continue;
        }
        if value.is_some() {
            break;
        }
        if let Some((name, rest)) = line.split_once(':')
            && name.eq_ignore_ascii_case(key)
        {
            value = Some(rest.trim_start().to_owned());
        }
    }
    value.map(|v| v.trim_end().to_owned())
}

#[cfg(test)]
pub(crate) mod tests {
    use std::io::Write;

    use super::*;

    /// A jar with these entries (each holding its own name) and, if given, this manifest.
    pub(crate) fn jar(entries: &[&str], manifest: Option<&str>) -> Vec<u8> {
        let mut zip = zip::ZipWriter::new(Cursor::new(Vec::new()));
        let options = zip::write::SimpleFileOptions::default();
        if let Some(manifest) = manifest {
            zip.start_file("META-INF/MANIFEST.MF", options).unwrap();
            zip.write_all(manifest.as_bytes()).unwrap();
        }
        for name in entries {
            zip.start_file(*name, options).unwrap();
            zip.write_all(name.as_bytes()).unwrap();
        }
        zip.finish().unwrap().into_inner()
    }

    /// A jar with these entries and these jars inside it.
    fn jar_with(entries: &[&str], manifest: Option<&str>, nested: &[(&str, Vec<u8>)]) -> Vec<u8> {
        let outer = jar(entries, manifest);
        let mut zip = zip::ZipWriter::new_append(Cursor::new(outer)).unwrap();
        for (name, bytes) in nested {
            zip.start_file(*name, zip::write::SimpleFileOptions::default())
                .unwrap();
            zip.write_all(bytes).unwrap();
        }
        zip.finish().unwrap().into_inner()
    }

    /// MixinBooter 12.8's layout (`!mixinbooter-12.8.jar`): its own Mixin fork and MixinExtras.
    pub(crate) fn mixinbooter() -> Vec<u8> {
        jar(
            &[
                "zone/rong/mixinbooter/MixinBooterPlugin.class",
                TRANSFORMER,
                TWEAKER,
                "org/spongepowered/asm/launch/MixinBootstrap.class",
                EXTRAS,
            ],
            Some(
                "Manifest-Version: 1.0\r\nFMLCorePlugin: zone.rong.mixinbooter.MixinBooterPlugin\r\nMixinConfigs: mixin.mixinbooter.init.json\r\n\r\n",
            ),
        )
    }

    /// A 1.8.9 mod that bundles Mixin and starts it with the MixinTweaker: not a provider.
    fn mod_with_mixin() -> Vec<u8> {
        jar(
            &["com/example/Mod.class", TRANSFORMER, TWEAKER],
            Some(
                "Manifest-Version: 1.0\r\nTweakClass: org.spongepowered.asm.launch.MixinTweaker\r\nMixinConfigs: mixins.example.json\r\n\r\n",
            ),
        )
    }

    fn found(mods: &Path) -> Option<(String, &'static str, bool)> {
        find(mods, "1.8.9").map(|p| (p.file, p.name, p.mixin_extras))
    }

    #[test]
    fn mixinbooter_is_found_and_others_are_not() {
        let dir = tempfile::tempdir().unwrap();
        let mods = dir.path();
        assert_eq!(found(mods), None);
        fs::write(mods.join("examplemod-1.0.jar"), mod_with_mixin()).unwrap();
        fs::write(mods.join("plain-1.0.jar"), jar(&["a/B.class"], None)).unwrap();
        fs::write(mods.join("notes.txt"), b"not a jar").unwrap();
        fs::write(mods.join("broken.jar"), b"not a zip").unwrap();
        // OptiFine on Forge 1.8.9: a tweaker jar without Mixin.
        fs::write(
            mods.join("OptiFine_1.8.9_HD_U_M5.jar"),
            jar(
                &[
                    "optifine/OptiFineForgeTweaker.class",
                    "net/minecraft/src/Config.class",
                ],
                Some("Manifest-Version: 1.0\r\nTweakClass: optifine.OptiFineForgeTweaker\r\n\r\n"),
            ),
        )
        .unwrap();
        assert_eq!(found(mods), None);
        fs::write(mods.join("!mixinbooter-12.8.jar"), mixinbooter()).unwrap();
        assert_eq!(
            found(mods),
            Some(("!mixinbooter-12.8.jar".into(), "MixinBooter", true))
        );
    }

    #[test]
    fn disabled_and_arctic_jars_never_count() {
        let dir = tempfile::tempdir().unwrap();
        let mods = dir.path();
        fs::write(mods.join("!mixinbooter-12.8.jar.disabled"), mixinbooter()).unwrap();
        fs::write(mods.join("mixinbooter.JAR.bak"), mixinbooter()).unwrap();
        // Even a jar of this name that looked like one is the launcher's own.
        fs::write(mods.join(super::super::FILE_NAME), mixinbooter()).unwrap();
        // A folder named like a jar.
        fs::create_dir(mods.join("folder.jar")).unwrap();
        assert_eq!(found(mods), None);
    }

    #[test]
    fn the_versioned_folder_counts_and_other_versions_do_not() {
        let dir = tempfile::tempdir().unwrap();
        let mods = dir.path();
        fs::create_dir_all(mods.join("1.12.2")).unwrap();
        fs::write(mods.join("1.12.2/mixinbooter.jar"), mixinbooter()).unwrap();
        assert_eq!(found(mods), None);
        fs::create_dir_all(mods.join("1.8.9")).unwrap();
        fs::write(mods.join("1.8.9/mixinbooter.jar"), mixinbooter()).unwrap();
        assert_eq!(
            found(mods),
            Some(("1.8.9/mixinbooter.jar".into(), "MixinBooter", true))
        );
    }

    #[test]
    fn the_first_provider_in_forges_order_is_named() {
        let dir = tempfile::tempdir().unwrap();
        let mods = dir.path();
        let unimixins = jar(
            &[
                "io/github/legacymoddingmc/unimixins/all/AllCore.class",
                TRANSFORMER,
                TWEAKER,
            ],
            None,
        );
        fs::write(mods.join("Zz-mixinbooter.jar"), mixinbooter()).unwrap();
        fs::create_dir_all(mods.join("1.8.9")).unwrap();
        fs::write(mods.join("1.8.9/b-unimixins.jar"), &unimixins).unwrap();
        // Forge sorts the names of both folders together, ignoring case.
        assert_eq!(
            found(mods),
            Some(("1.8.9/b-unimixins.jar".into(), "UniMixins", false))
        );
        fs::write(mods.join("A-mixinbooter.jar"), mixinbooter()).unwrap();
        assert_eq!(found(mods).unwrap().0, "A-mixinbooter.jar");
    }

    #[test]
    fn a_provider_without_a_usable_mixin_is_not_one() {
        let dir = tempfile::tempdir().unwrap();
        let mods = dir.path();
        // Mixin 0.7 (no IMixinTransformer), or no MixinTweaker for the client's manifest to name.
        let old = jar(
            &["zone/rong/mixinbooter/MixinBooterPlugin.class", TWEAKER],
            None,
        );
        let no_tweaker = jar(
            &["zone/rong/mixinbooter/MixinBooterPlugin.class", TRANSFORMER],
            None,
        );
        fs::write(mods.join("a.jar"), old).unwrap();
        fs::write(mods.join("b.jar"), no_tweaker).unwrap();
        assert_eq!(found(mods), None);
    }

    #[test]
    fn a_nested_mixin_and_contained_deps_are_read() {
        let dir = tempfile::tempdir().unwrap();
        let mods = dir.path();
        let fermium = jar_with(
            &["fermiumbooter/FermiumLoadingPlugin.class"],
            Some(
                "Manifest-Version: 1.0\r\nFMLCorePlugin: fermiumbooter.FermiumLoadingPlugin\r\n\r\n",
            ),
            &[(
                "META-INF/fermiumbooter/mixin.jar",
                jar(&[TRANSFORMER, TWEAKER, EXTRAS], None),
            )],
        );
        fs::write(mods.join("!FermiumBooter-1.7.2.jar"), fermium).unwrap();
        assert_eq!(
            found(mods),
            Some(("!FermiumBooter-1.7.2.jar".into(), "FermiumBooter", true))
        );
        fs::remove_file(mods.join("!FermiumBooter-1.7.2.jar")).unwrap();
        // A mod that carries MixinBooter for Forge to extract (manifest lines wrap at 72 bytes).
        let carrier = jar_with(
            &["com/example/Mod.class"],
            Some(
                "Manifest-Version: 1.0\r\nContainedDeps: other.jar META-INF/libs/mixinbo\r\n oter-12.8.jar\r\n\r\n",
            ),
            &[
                ("other.jar", jar(&["x/Y.class"], None)),
                ("META-INF/libs/mixinbooter-12.8.jar", mixinbooter()),
            ],
        );
        fs::write(mods.join("carrier.jar"), &carrier).unwrap();
        assert_eq!(
            found(mods),
            Some(("carrier.jar".into(), "MixinBooter", true))
        );
        // The same nested jar without the manifest line is not loaded by Forge.
        let unlisted = jar_with(
            &["com/example/Mod.class"],
            None,
            &[("META-INF/libs/mixinbooter-12.8.jar", mixinbooter())],
        );
        fs::write(mods.join("carrier.jar"), unlisted).unwrap();
        assert_eq!(found(mods), None);
    }

    #[test]
    fn manifest_values_join_continuation_lines() {
        let text = "Manifest-Version: 1.0\r\nContainedDeps: a.jar b\r\n .jar\r\nOther: x\r\n\r\nName: c\r\nContainedDeps: z.jar\r\n";
        assert_eq!(
            manifest_value(text, "ContainedDeps").as_deref(),
            Some("a.jar b.jar")
        );
        assert_eq!(manifest_value(text, "other").as_deref(), Some("x"));
        assert_eq!(manifest_value(text, "Missing"), None);
        assert_eq!(
            manifest_value("ContainedDeps: q.jar", "ContainedDeps").as_deref(),
            Some("q.jar")
        );
    }
}
