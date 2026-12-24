//! Crashes caused by mods that cannot be installed together: a mod and its fork, two jars of one
//! mod, or mods that declare each other incompatible. Builds on `crash` (the log rules) by also
//! looking at the instance's mods, and names the mod whose mixin failed.

use std::cmp::Ordering;
use std::path::Path;
use std::sync::OnceLock;

use regex::Regex;

use crate::crash::{Diagnosis, Fix, warning_log_line};

/// Mods that are forks of one another and break when both are installed: (original, fork).
///
/// Mods say what they cannot run with in `breaks`/`conflicts` (read below), which is preferred;
/// this list is only for pairs that declare nothing. Keep it small and give the source.
/// - noisium / noisiumed: Noisiumed's Modrinth page says it is "a maintained fork of Noisium";
///   neither jar declares the other in `breaks` (checked with Noisium 2.3.0 and Noisiumed 3.0.6),
///   and with both installed Noisiumed's Lithium compat mixin fails (crash report #267).
const KNOWN_FORKS: &[(&str, &str)] = &[("noisium", "noisiumed")];

/// A mod found in the instance's mods folder (or in a crash report's mod list).
#[derive(Debug, Clone, PartialEq, Eq, Default)]
pub struct InstalledMod {
    /// The jar's file name, if available.
    pub file: String,
    pub id: String,
    pub name: String,
    pub version: String,
    /// Mixin config files (`*.mixins.json`) the mod brings.
    pub mixins: Vec<String>,
    /// Mods (id, accepted version ranges) this one says it cannot run with.
    pub breaks: Vec<(String, Vec<String>)>,
    /// Mods (id, accepted version ranges) this one needs: the hard `depends` of a
    /// `fabric.mod.json` (not `recommends`/`suggests`).
    pub depends: Vec<(String, Vec<String>)>,
}

/// Why two installed mods clash.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum Why {
    /// `b` is a fork of `a`.
    Fork,
    /// The same mod id twice.
    SameId,
    /// `a` declares that it breaks/conflicts with `b`.
    Declared,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Conflict {
    pub a: usize,
    pub b: usize,
    pub why: Why,
}

/// The enabled mods in `mods_dir`. The launcher's own files are left out (never offered to switch off).
pub fn scan(mods_dir: &Path) -> Vec<InstalledMod> {
    let Ok(entries) = std::fs::read_dir(mods_dir) else {
        return Vec::new();
    };
    let mut out: Vec<InstalledMod> = entries
        .flatten()
        .filter_map(|e| {
            let file = e.file_name().to_string_lossy().into_owned();
            let skip = !file.to_lowercase().ends_with(".jar")
                || file == crate::arctic_mod::FILE_NAME
                || file == crate::mods::polarium::FILE_NAME;
            if skip { None } else { read_jar(&e.path()) }
        })
        .collect();
    out.sort_by(|x, y| x.file.cmp(&y.file));
    out
}

/// A jar's mod from its `fabric.mod.json` or (Forge/NeoForge) `mods.toml`.
pub fn read_jar(jar: &Path) -> Option<InstalledMod> {
    let file = jar.file_name()?.to_string_lossy().into_owned();
    let mut zip = zip::ZipArchive::new(std::fs::File::open(jar).ok()?).ok()?;
    let mut read = |name: &str| {
        let mut text = String::new();
        std::io::Read::read_to_string(&mut zip.by_name(name).ok()?, &mut text).ok()?;
        Some(text)
    };
    if let Some(text) = read("fabric.mod.json") {
        return from_fabric_json(&file, &text);
    }
    let toml = read("META-INF/neoforge.mods.toml").or_else(|| read("META-INF/mods.toml"))?;
    from_mods_toml(&file, &toml)
}

pub(crate) fn from_fabric_json(file: &str, text: &str) -> Option<InstalledMod> {
    // Some mods put raw newlines inside strings; lenient enough for what is read here.
    let json: serde_json::Value =
        serde_json::from_str(&text.replace(['\n', '\r', '\t'], " ")).ok()?;
    let id = json.get("id")?.as_str()?.to_owned();
    let text_of = |key: &str| json.get(key).and_then(|v| v.as_str()).map(str::to_owned);
    let mut mixins = Vec::new();
    for m in json
        .get("mixins")
        .and_then(|m| m.as_array())
        .into_iter()
        .flatten()
    {
        // Either "x.mixins.json" or {"config": "x.mixins.json", "environment": ...}.
        if let Some(s) = m
            .as_str()
            .or_else(|| m.get("config").and_then(|c| c.as_str()))
        {
            mixins.push(s.to_owned());
        }
    }
    let ranges_of = |keys: &[&str]| {
        let mut out = Vec::new();
        for key in keys {
            let Some(map) = json.get(*key).and_then(|b| b.as_object()) else {
                continue;
            };
            for (other, ranges) in map {
                let ranges = match ranges {
                    serde_json::Value::String(s) => vec![s.clone()],
                    serde_json::Value::Array(a) => a
                        .iter()
                        .filter_map(|s| s.as_str().map(str::to_owned))
                        .collect(),
                    _ => continue,
                };
                out.push((other.to_lowercase(), ranges));
            }
        }
        out
    };
    let breaks = ranges_of(&["breaks", "conflicts"]);
    let depends = ranges_of(&["depends"]);
    Some(InstalledMod {
        file: file.to_owned(),
        name: text_of("name").unwrap_or_else(|| id.clone()),
        version: text_of("version").unwrap_or_default(),
        id,
        mixins,
        breaks,
        depends,
    })
}

pub(crate) fn from_mods_toml(file: &str, text: &str) -> Option<InstalledMod> {
    let value = |key: &str| {
        Regex::new(&format!(r#"(?m)^\s*{key}\s*=\s*"([^"]*)""#))
            .ok()?
            .captures(text)
            .map(|c| c[1].to_owned())
    };
    let id = value("modId")?;
    let mixins = Regex::new(r#"(?m)^\s*config\s*=\s*"([^"]+\.mixins\.json)""#)
        .ok()?
        .captures_iter(text)
        .map(|c| c[1].to_owned())
        .collect();
    Some(InstalledMod {
        file: file.to_owned(),
        name: value("displayName").unwrap_or_else(|| id.clone()),
        version: value("version").unwrap_or_default(),
        id,
        mixins,
        breaks: Vec::new(),
        depends: Vec::new(),
    })
}

/// Read Fabric's mod list and Forge's pipe-delimited `Mod List` table from a crash report.
pub fn from_crash_report(text: &str) -> Vec<InstalledMod> {
    let Ok(re) = Regex::new(r"(?m)^\t+([a-z][a-z0-9_\-]*): (.+) (\S+)\r?$") else {
        return Vec::new();
    };
    let mut out: Vec<InstalledMod> = Vec::new();
    for c in re.captures_iter(text) {
        if !out.iter().any(|m| m.id == c[1]) {
            out.push(InstalledMod {
                id: c[1].to_owned(),
                name: c[2].to_owned(),
                version: c[3].to_owned(),
                ..InstalledMod::default()
            });
        }
    }
    static FORGE: OnceLock<Regex> = OnceLock::new();
    let forge = FORGE.get_or_init(|| {
        Regex::new(
            r"(?m)^[\t ]+([^|\r\n]+\.jar) *\|([^|\r\n]+)\| *([a-z][a-z0-9_-]*) *\|([^|\r\n]+)\|",
        )
        .unwrap()
    });
    for c in forge.captures_iter(text) {
        if !out.iter().any(|m| m.id == c[3]) {
            out.push(InstalledMod {
                file: c[1].trim().to_owned(),
                name: c[2].trim().to_owned(),
                id: c[3].to_owned(),
                version: c[4].trim().to_owned(),
                ..InstalledMod::default()
            });
        }
    }
    out
}

/// Version as numbers plus whether it has a pre-release tag ("1.2.3-beta+build" → [1,2,3], true).
fn parse_version(v: &str) -> Option<(Vec<u64>, bool)> {
    let v = v.trim().trim_start_matches('v');
    let core = v.split('+').next()?;
    let (nums, pre) = match core.split_once('-') {
        Some((n, _)) => (n, true),
        None => (core, false),
    };
    let nums: Option<Vec<u64>> = nums.split('.').map(|p| p.parse().ok()).collect();
    nums.map(|n| (n, pre))
}

pub(crate) fn compare(a: &str, b: &str) -> Option<Ordering> {
    let ((mut x, px), (mut y, py)) = (parse_version(a)?, parse_version(b)?);
    let n = x.len().max(y.len());
    x.resize(n, 0);
    y.resize(n, 0);
    Some(x.cmp(&y).then(py.cmp(&px)))
}

/// Does `version` fall in Fabric-style `range` ("*", ">=1.2 <2", "1.x", "^1.2", "<1 || >=3")?
/// A range or version that can't be read matches nothing, so nothing is switched off on a guess.
fn in_range(range: &str, version: &str) -> bool {
    range.split("||").any(|alt| {
        let alt = alt.trim();
        alt == "*"
            || (!alt.is_empty() && alt.split_whitespace().all(|pred| predicate(pred, version)))
    })
}

fn predicate(pred: &str, version: &str) -> bool {
    if pred == "*" {
        return true;
    }
    let (op, rest) = ["<=", ">=", "<", ">", "=", "^", "~"]
        .iter()
        .find_map(|op| pred.strip_prefix(op).map(|r| (*op, r)))
        .unwrap_or(("=", pred));
    // "1.x" / "1.2.*": only the numbers before the wildcard count.
    let fixed = rest
        .split('.')
        .take_while(|p| !matches!(*p, "x" | "X" | "*"))
        .collect::<Vec<_>>()
        .join(".");
    let wildcard = fixed.len() != rest.len();
    let (Some((want, _)), Some((have, _))) = (parse_version(&fixed), parse_version(version)) else {
        return false;
    };
    let head = |n: usize| have.iter().take(n).eq(want.iter().take(n));
    match (op, compare(version, &fixed)) {
        (_, None) => false,
        ("=", Some(o)) => {
            if wildcard {
                head(want.len())
            } else {
                o == Ordering::Equal
            }
        }
        (">=", Some(o)) => o != Ordering::Less,
        (">", Some(o)) => o == Ordering::Greater,
        ("<=", Some(o)) => o != Ordering::Greater,
        ("<", Some(o)) => o == Ordering::Less,
        ("^", Some(o)) => o != Ordering::Less && head(1),
        ("~", Some(o)) => o != Ordering::Less && head(2),
        _ => false,
    }
}

/// The pairs of installed mods that cannot be used together.
pub fn find_conflicts(mods: &[InstalledMod]) -> Vec<Conflict> {
    let mut out = Vec::new();
    for a in 0..mods.len() {
        for b in a + 1..mods.len() {
            let (x, y) = (&mods[a], &mods[b]);
            let (xi, yi) = (x.id.to_lowercase(), y.id.to_lowercase());
            let declares = |m: &InstalledMod, other: &InstalledMod| {
                m.breaks.iter().any(|(id, ranges)| {
                    *id == other.id.to_lowercase()
                        && ranges.iter().any(|r| in_range(r, &other.version))
                })
            };
            let fork =
                |orig: &str, fork: &str| KNOWN_FORKS.iter().any(|(o, f)| *o == orig && *f == fork);
            let found = if xi == yi {
                Some((a, b, Why::SameId))
            } else if fork(&xi, &yi) {
                Some((a, b, Why::Fork))
            } else if fork(&yi, &xi) {
                Some((b, a, Why::Fork))
            } else if declares(x, y) {
                Some((a, b, Why::Declared))
            } else if declares(y, x) {
                Some((b, a, Why::Declared))
            } else {
                None
            };
            if let Some((a, b, why)) = found {
                out.push(Conflict { a, b, why });
            }
        }
    }
    out
}

struct MixinFailure<'a> {
    config: Option<&'a str>,
    owner: Option<String>,
    line: &'a str,
}

pub(crate) const MIXIN_CONFIG_PATTERN: &str = r"[\w.-]+\.mixins\.json|mixins\.[\w.-]+\.json";
pub(crate) const EXPLICIT_MIXIN_FAILURE_PATTERN: &str =
    r"(?:InjectionError|InvalidInjectionException):[^\r\n]*\bfrom mod [\w-]+";
/// Mixin's fatal injection check on one of Arctic's own mixins:
/// "InjectionError: Critical injection failure: Argument modifier method arctic$place(...) in
/// arctic-legacy.mixins.json:OldItemPositionMixin failed injection check, (0/1) succeeded." Legacy
/// Forge prints it like that; Fabric adds the owner ("...:OldItemPositionMixin from mod arctic failed
/// injection check").
///
/// Arctic's configs are arctic.mixins.json and arctic-<part>.mixins.json (also with "." or "_"):
/// "arcticfox.mixins.json" is someone else's. An owner, when the line gives one, must be "arctic".
pub(crate) const ARCTIC_INJECTION_FAILURE: &str = r"InjectionError: Critical injection failure:[^\r\n]*\bin (arctic(?:[-._][\w.-]+)?\.mixins\.json):([\w$.]+)(?: from mod arctic)? failed injection check";

/// A line of the game's log starts with its bracketed stamp ("[12:00:00] [main/WARN]: ...",
/// "[main/ERROR] (FabricLoader/Mixin) ..."); the lines of an exception printed under it don't.
fn log_entry_start(line: &str) -> bool {
    line.starts_with('[')
}

/// The log's lines that are not part of a warning: a WARN entry's own line, and the exception
/// lines printed under it, say what was skipped, not what stopped the game. A blank line or a
/// report header ends the entry.
fn failure_lines(text: &str) -> Vec<&str> {
    let mut warned = false;
    let mut out = Vec::new();
    for line in text.lines() {
        if log_entry_start(line) {
            warned = mixin_warning(line);
        } else if line.trim().is_empty() || line.starts_with("----") {
            warned = false;
        } else if mixin_warning(line) {
            // An unstamped warning line of its own.
            continue;
        }
        if !warned {
            out.push(line);
        }
    }
    out
}

/// Whether this line is a mixin failure of any kind that belongs to a mod other than Arctic: it
/// names another owner ("from mod x", "Mixin apply for mod x") or a mixin config that is not one
/// of Arctic's (whatever the file is called: "title-screen-hooks.json:TitleMixin").
fn other_mods_mixin_failure(line: &str) -> bool {
    static FAILURE: OnceLock<Regex> = OnceLock::new();
    static OWNER: OnceLock<Regex> = OnceLock::new();
    static CONFIG: OnceLock<Regex> = OnceLock::new();
    static ARCTIC_CONFIG: OnceLock<Regex> = OnceLock::new();
    let failure = FAILURE.get_or_init(|| {
        Regex::new(r"InjectionError|InvalidInjectionException|InvalidMixinException|MixinApplyError|MixinTransformerError|MixinPreProcessorException|MixinTargetAlreadyLoadedException|Critical injection failure|Mixin apply (?:for mod [\w-]+ )?failed|Mixin \[[^\]\r\n]+\][^\r\n]*\b(?:failed|FAILED)\b|Mixin transformation of ").unwrap()
    });
    if !failure.is_match(line) {
        return false;
    }
    let owner =
        OWNER.get_or_init(|| Regex::new(r"\b(?:from mod|Mixin apply for mod) ([\w-]+)").unwrap());
    if owner
        .captures_iter(line)
        .any(|c| !c[1].eq_ignore_ascii_case("arctic"))
    {
        return true;
    }
    // "config.json:SomeMixin", or a config named on its own ("in config [x.mixins.json]").
    let config = CONFIG.get_or_init(|| {
        Regex::new(r"([\w.-]+\.json):[\w$.]+|([\w.-]+\.mixins\.json|mixins\.[\w.-]+\.json)")
            .unwrap()
    });
    let arctic = ARCTIC_CONFIG
        .get_or_init(|| Regex::new(r"^arctic(?:[-._][\w.-]+)?\.mixins\.json$").unwrap());
    config.captures_iter(line).any(|c| {
        let name = c.get(1).or_else(|| c.get(2)).map_or("", |m| m.as_str());
        !arctic.is_match(name) && !name.ends_with("refmap.json")
    })
}

/// The Arctic mixin (config, class) whose required injection is what stopped the game, and the
/// log line that says so, if that is what this log shows:
/// - the line is the error itself, not part of a WARN about a mixin that was skipped;
/// - no mixin failure of any kind after it belongs to another mod: that one is that mod's;
/// - the crash, if a report names one, is what such a failure leaves behind: the class the mixin
///   changes can't be loaded (NoClassDefFoundError, ClassNotFoundException), or Mixin's own error.
///   Any other exception has its own cause.
fn arctic_injection_failure(text: &str) -> Option<(&str, &str, &str)> {
    static FAILURE: OnceLock<Regex> = OnceLock::new();
    let failure = FAILURE.get_or_init(|| Regex::new(ARCTIC_INJECTION_FAILURE).unwrap());
    let lines = failure_lines(text);
    let (at, found) = lines
        .iter()
        .enumerate()
        .rev()
        .find_map(|(i, line)| failure.captures(line).map(|c| (i, c)))?;
    if lines[at + 1..]
        .iter()
        .any(|line| other_mods_mixin_failure(line))
    {
        return None;
    }
    if let Some(stack) = crate::crash::crash_exception(text) {
        let follows = stack.lines().any(|line| {
            let line = line.trim_start();
            !line.starts_with("at ")
                && (line.contains("NoClassDefFoundError")
                    || line.contains("ClassNotFoundException")
                    || line.contains("InjectionError")
                    || line.contains("org.spongepowered.asm.mixin."))
        });
        if !follows {
            return None;
        }
    }
    Some((found.get(1)?.as_str(), found.get(2)?.as_str(), lines[at]))
}

/// Arctic as the general mixin diagnosis names it: its mod id, or (when the log gives no owner) the
/// stem of one of its configs ("arctic-legacy" for arctic-legacy.mixins.json).
fn arctic_id(id: &str) -> bool {
    static ID: OnceLock<Regex> = OnceLock::new();
    ID.get_or_init(|| Regex::new(r"(?i)^arctic(?:[-._][\w.-]+)?$").unwrap())
        .is_match(id)
}

/// The log line `diagnose_arctic_injection` goes by.
pub(crate) fn arctic_injection_line(text: &str) -> Option<&str> {
    arctic_injection_failure(text).map(|(_, _, line)| line)
}

/// Names the Arctic mixin whose required injection found no place. The class the mixin changes
/// then fails to load, so the crash itself reads as a missing class (NoClassDefFoundError), which
/// on its own looks like a mod made for another version. No answer (the later rules decide) unless
/// the log shows that this is what stopped the game: see `arctic_injection_failure`.
pub(crate) fn diagnose_arctic_injection(text: &str) -> Option<Diagnosis> {
    let (config, mixin, _) = arctic_injection_failure(text)?;
    if let Some(d) = diagnose_mixin(text, &[]) {
        // The general mixin diagnosis names another mod (alone, or in a clash with Arctic): that
        // stands. So does Arctic's own more specific answer (the proxy hook).
        if d.mods.iter().any(|m| !arctic_id(m)) || d.title.starts_with("Arctic's ") {
            return Some(d);
        }
    }
    Some(Diagnosis::new(
        format!("Arctic mixin {mixin} failed to apply"),
        format!(
            "Arctic's own change to the game, {mixin} ({config}), could not be applied: the game code it changes isn't what Arctic expects. Another mod that replaces the same part of the game (OptiFine, for example) is the usual reason. This is a bug in Arctic, not a mod made for another version. Update Arctic, or report this crash."
        ),
        vec!["arctic".to_owned()],
    ))
}

pub(crate) const FABRIC_MIXIN_APPLY_FAILURE: &str = r"Mixin apply for mod ([\w-]+) failed\b";
pub(crate) const MIXIN_APPLY_FAILURE: &str = r"Mixin \[[^\]\r\n]+\] from mod ([\w-]+) failed\b";

pub(crate) fn mixin_warning(line: &str) -> bool {
    if line.contains("/WARN]") || line.contains("[WARN]") || warning_log_line(line) {
        return true;
    }
    // A bare target probe can have logger prefixes, while a real failure can quote the probe
    // after an exception type. Only inspect the start of the message.
    let mut message = line.trim_start().trim_start_matches("matched: ");
    while let Some((_, rest)) = message
        .strip_prefix('[')
        .and_then(|prefix| prefix.split_once(']'))
    {
        message = rest.trim_start_matches(':').trim_start();
    }
    message.starts_with("@Mixin target ")
}

/// Prefer the explicit owner in the deepest injection error over outer transformation failures.
fn mixin_failure(text: &str) -> Option<MixinFailure<'_>> {
    let gate = Regex::new(&format!(
        "MixinPreProcessorStandard|MixinApplicatorStandard|Critical injection failure|InvalidInjectionException|InvalidMixinException|MixinApplyError|MixinTransformerError|InjectionError|{FABRIC_MIXIN_APPLY_FAILURE}|{MIXIN_APPLY_FAILURE}"
    ))
    .ok()?;
    let text = if let Some(stack) =
        crate::crash::crash_exception(text).filter(|s| !crate::crash::secondary_stack(s))
    {
        // A handled startup mixin failure cannot explain an unrelated fatal exception.
        // Forge's {re:mixin, pl:mixin:APP:...} metadata merely lists applied mixins.
        let mixin_crash = stack.lines().any(|line| {
            let line = line.trim_start();
            if line.starts_with("at ") {
                let frame = line.split('(').next().unwrap_or(line);
                frame.contains("org.spongepowered.asm.mixin.")
                    || frame.contains("getPostMixinClassByteArray")
            } else {
                !mixin_warning(line)
                    && (gate.is_match(line) || line.contains("Mixin transformation of "))
            }
        });
        if !mixin_crash {
            return None;
        }
        stack
    } else {
        text
    };
    let config = Regex::new(MIXIN_CONFIG_PATTERN).ok()?;
    let from_mod = Regex::new(r"\bfrom mod ([\w-]+)").ok()?;
    let apply_for = Regex::new(r"Mixin apply for mod ([\w-]+)").ok()?;
    let injection = Regex::new(EXPLICIT_MIXIN_FAILURE_PATTERN).ok()?;
    text.lines()
        .rev()
        .filter(|l| injection.is_match(l))
        .chain(text.lines().filter(|l| gate.is_match(l)))
        .filter(|line| !mixin_warning(line))
        .find_map(|line| {
            let owner = from_mod
                .captures(line)
                .or_else(|| apply_for.captures(line))
                .map(|o| o[1].to_lowercase());
            let config = config.find(line).map(|c| c.as_str());
            (owner.is_some() || config.is_some()).then_some(MixinFailure {
                config,
                owner,
                line,
            })
        })
}

/// Evidence must come from the failure, not an earlier inventory or unreadable refmap warning.
pub(crate) fn mixin_failure_line(text: &str) -> Option<&str> {
    mixin_failure(text).map(|f| f.line)
}

fn mixin_config_stem(config: &str) -> &str {
    config
        .strip_suffix(".mixins.json")
        .or_else(|| config.strip_prefix("mixins.")?.strip_suffix(".json"))
        .unwrap_or(config)
}

/// Words that name a part of a mod or a loader rather than a mod: never enough to attribute a
/// mixin config through one segment of its stem.
const GENERIC_SEGMENTS: &[&str] = &[
    "api", "core", "mod", "mods", "lib", "libs", "render", "client", "server", "common", "main",
    "fabric", "forge", "neoforge", "quilt", "mixin", "mixins", "compat", "base", "util", "utils",
    "game", "data", "gui", "config", "test", "debug", "impl", "internal", "platform", "loader",
    "plugin", "addon", "extra", "extras", "world", "entity", "item", "block", "network", "video",
    "audio", "sound", "input", "event", "events", "hooks", "patch", "patches", "fixes", "fix",
];

/// Which installed mod owns mixin config `config`: the log's own answer, else the jar that lists
/// the config, else the mod whose id starts the config's stem ("noisiumed-common"), else (a mod
/// that registers configs at runtime, "render.replaymod") the mod whose id is a whole segment of
/// the stem.
fn owner_of<'a>(
    config: Option<&str>,
    said: Option<&str>,
    mods: &'a [InstalledMod],
) -> Option<&'a InstalledMod> {
    let by_id = |id: &str| mods.iter().find(|m| m.id.eq_ignore_ascii_case(id));
    if let Some(id) = said {
        return by_id(id);
    }
    let config = config?;
    mods.iter()
        .find(|m| m.mixins.iter().any(|c| c == config))
        .or_else(|| {
            let stem = mixin_config_stem(config).to_lowercase();
            mods.iter()
                .filter(|m| {
                    let id = m.id.to_lowercase();
                    stem.strip_prefix(&id)
                        .is_some_and(|r| r.is_empty() || r.starts_with(['-', '.', '_']))
                })
                .max_by_key(|m| m.id.len())
        })
        .or_else(|| {
            let stem = mixin_config_stem(config).to_lowercase();
            let segments: Vec<&str> = stem.split(['.', '-', '_']).collect();
            mods.iter()
                .filter(|m| {
                    let id = m.id.to_lowercase();
                    id.len() >= 4
                        && !GENERIC_SEGMENTS.contains(&id.as_str())
                        && segments.contains(&id.as_str())
                })
                .max_by_key(|m| m.id.len())
        })
}

/// The Minecraft version a mod version names: an explicit `mc` marker ("1.8.3+mc1.21.4",
/// "_MC1.20.1") or a Minecraft version leading the string ("26.2-2.6.27", "1.21.4-fabric-1.0").
/// Plain semver ("2.6.27") is not one.
fn minecraft_version_of(version: &str) -> Option<String> {
    static MARKED: OnceLock<Regex> = OnceLock::new();
    static LEADING: OnceLock<Regex> = OnceLock::new();
    let marked = MARKED.get_or_init(|| {
        Regex::new(r"(?i)(?:^|[^a-z0-9])mc[-_]?((?:1\.(?:[7-9]|1\d|2[01])|2\d\.\d+)(?:\.\d+)?)(?:[^0-9.]|\.?$)").unwrap()
    });
    let leading = LEADING.get_or_init(|| {
        Regex::new(r"^v?((?:1\.(?:[7-9]|1\d|2[01])|2\d\.\d+)(?:\.\d+)?)(?:[-+_]|$)").unwrap()
    });
    marked
        .captures(version)
        .or_else(|| leading.captures(version))
        .map(|c| c[1].to_owned())
}

/// The Minecraft version of the launch the log ends with.
fn running_minecraft_version(text: &str) -> Option<String> {
    static GAME: OnceLock<Regex> = OnceLock::new();
    let game = GAME.get_or_init(|| {
        Regex::new(
            r"(?:Loading Minecraft |minecraft: Minecraft |Minecraft Version: |Launching \S+ (?:\S+ )?\()((?:1|2\d)\.\d+(?:\.\d+)?)\b",
        )
        .unwrap()
    });
    game.captures_iter(current_launch(text))
        .last()
        .map(|c| c[1].to_owned())
}

/// Two Minecraft versions that clearly differ: 1.21 and 1.21.1 share their mods, 1.21.4 does not.
fn minecraft_versions_differ(a: &str, b: &str) -> bool {
    let parts = |v: &str| -> Vec<u32> { v.split('.').filter_map(|p| p.parse().ok()).collect() };
    let (a, b) = (parts(a), parts(b));
    let at = |p: &[u32], i: usize| p.get(i).copied().unwrap_or(0);
    at(&a, 0) != at(&b, 0) || at(&a, 1) != at(&b, 1) || at(&a, 2).abs_diff(at(&b, 2)) > 1
}

/// Which side of a conflict to switch off: the mod whose mixin failed, else the fork, the older of
/// two copies, or the mod that declares the clash. Returns (switch off, keep).
fn choose(c: &Conflict, mods: &[InstalledMod], failed: Option<&InstalledMod>) -> (usize, usize) {
    if let Some(f) = failed {
        // Compare by position within the pair: two copies of one id share their id.
        if mods[c.a].id == f.id && mods[c.b].id != f.id {
            return (c.a, c.b);
        }
        if mods[c.b].id == f.id && mods[c.a].id != f.id {
            return (c.b, c.a);
        }
    }
    match c.why {
        Why::SameId => match compare(&mods[c.a].version, &mods[c.b].version) {
            Some(Ordering::Greater) => (c.b, c.a),
            _ => (c.a, c.b),
        },
        Why::Fork => (c.b, c.a),
        Why::Declared => (c.a, c.b),
    }
}

fn explain(
    c: &Conflict,
    mods: &[InstalledMod],
    failed: Option<&InstalledMod>,
    blamed: bool,
) -> Diagnosis {
    let (off, keep) = choose(c, mods, failed);
    let (a, b) = (&mods[c.a], &mods[c.b]);
    let (title, why) = match c.why {
        Why::Fork => (
            format!("{} and {} are both installed", a.name, b.name),
            format!(
                "{} and {} are both installed. {} is a fork of {}, so they clash. Keep one of them.",
                a.name, b.name, b.name, a.name
            ),
        ),
        Why::SameId => (
            format!("{} is installed twice", a.name),
            format!(
                "{} is in the mods folder twice ({} and {}). Two copies of one mod clash. Keep one of them.",
                a.name,
                or_file(a),
                or_file(b)
            ),
        ),
        Why::Declared => (
            format!("{} and {} can't be used together", a.name, b.name),
            format!(
                "{} says it doesn't work with {}, and both are installed. Keep one of them.",
                a.name, b.name
            ),
        ),
    };
    let cause = match (blamed, failed) {
        (true, Some(f)) => format!(
            " {}'s changes to the game failed to apply, which is what crashed it.",
            f.name
        ),
        _ => String::new(),
    };
    let off_mod = &mods[off];
    // Two copies of one id are told apart by file; anything else by id.
    let target = if c.why == Why::SameId && !off_mod.file.is_empty() {
        off_mod.file.clone()
    } else {
        off_mod.id.clone()
    };
    Diagnosis {
        fix: Some(Fix::DisableMods(vec![target])),
        ..Diagnosis::new(
            title,
            format!(
                "{why}{cause} \"Fix it\" switches off {} and keeps {}; you can switch it back on in the instance's Mods page.",
                off_mod.name, mods[keep].name
            ),
            vec![mods[off].id.clone(), mods[keep].id.clone()],
        )
    }
}

fn or_file(m: &InstalledMod) -> String {
    if m.file.is_empty() {
        format!("{} {}", m.name, m.version)
    } else {
        m.file.clone()
    }
}

/// Whether the run implicates this pair, rather than merely listing an installed mod.
/// An incomplete log is not proof of an early failure: require a mod-loading message before
/// using that fallback, and stop using it once the game reaches its entrypoints or renderer.
fn clash_mattered(text: &str, c: &Conflict, mods: &[InstalledMod]) -> bool {
    let named = [&mods[c.a], &mods[c.b]].map(|m| {
        let names = [&m.id, &m.name, &m.file]
            .into_iter()
            .filter(|s| !s.is_empty())
            .map(|s| regex::escape(s))
            .collect::<Vec<_>>()
            .join("|");
        Regex::new(&format!(r"(?i)(?:^|[^\w-])(?:{names})(?:$|[^\w-])"))
            .expect("escaped mod names are valid")
    });
    let duplicate = Regex::new(
        r"(?i)duplicate mods?|duplicatemodsfoundexception|duplicate versions for mod id|found a duplicate mod",
    )
    .expect("duplicate mod pattern is valid");
    let rejection = Regex::new(
        r"(?i)duplicate mods?|duplicatemodsfoundexception|duplicate versions for mod id|found a duplicate mod|incompatible mods? (?:found|set)|mod resolution encountered an incompatible mod set|mod '.+' .+ is incompatible with|NEG_HARD_DEP .+\{breaks ",
    )
    .expect("loader rejection pattern is valid");
    let progressed = Regex::new(
        r"(?i)Reloading ResourceManager|Initializing mods \(entrypoint|entrypoints? (?:ran|running)|Backend library:|LWJGL (?:Version|version):|OpenGL (?:Vendor|Renderer|Version):|OpenAL initialized|Setting user:|Created: .*texture|Sound engine started|Starting integrated minecraft server|Connecting to ",
    )
    .expect("game progress pattern is valid");
    let lines: Vec<_> = text.lines().collect();
    for (i, line) in lines.iter().enumerate() {
        // Fabric/Quilt and Forge/NeoForge can put the ids/files on subsequent lines.
        // Don't borrow a name from a later successful mod inventory or game log record.
        if rejection.is_match(line)
            && (duplicate.is_match(line) == (c.why == Why::SameId))
            && !lines[i + 1..].iter().any(|l| progressed.is_match(l))
        {
            let context = std::iter::once(*line)
                .chain(lines[i + 1..].iter().take(12).copied().take_while(|l| {
                    !l.trim().is_empty() && !l.contains("/INFO]") && !l.starts_with("----")
                }))
                .collect::<Vec<_>>()
                .join("\n");
            // For incompatible pairs, both sides must be named. A rejection involving one
            // of them and some third mod does not establish that this pair caused the exit.
            if named.iter().all(|n| n.is_match(&context)) {
                return true;
            }
        }
        let line = line.trim_start();
        if (line.starts_with("at ")
            || line.starts_with("Caused by:")
            || line.starts_with("Suspected Mod")
            || line.starts_with("-- MOD ")
            || line.starts_with("Failure message:")
            || line.starts_with("Mod File:"))
            && named.iter().any(|n| n.is_match(line))
        {
            return true;
        }
    }
    let loading =
        Regex::new(r"(?i)Loading \d+ mods|Loading mods|Discovering mods|Scanning mod files")
            .expect("mod loading pattern is valid");
    !rejection.is_match(text) && loading.is_match(text) && !progressed.is_match(text)
}

/// `base` (what the log rules found) improved with what the installed mods say. A failed mixin
/// owned by a clashing mod gets the clash explanation; other clashes require evidence from the
/// run before they can explain an otherwise unknown crash.
pub fn refine(base: Option<Diagnosis>, text: &str, mods: &[InstalledMod]) -> Option<Diagnosis> {
    // The exit diagnosis already ran the rules on the captured throwable.
    if base.as_ref().is_some_and(|d| {
        d.title == crate::crash::SAVE_FAILED_TITLE
            || d.title == crate::crash_suspect::UNASSIGNED_ENTITY_TITLE
            || d.title == crate::crash_suspect::THREADING_TITLE
            || d.title.ends_with(CONFIG_CORRUPT)
    }) {
        return base;
    }
    if let Some((fatal, _)) = crate::crash::java_fatal_diagnosis(text) {
        return Some(fatal);
    }
    if let Some((runtime, _)) = crate::crash::runtime_diagnosis(text) {
        return Some(runtime);
    }
    if let Some((dependency, _)) = crate::crash::forge_dependency_diagnosis(text) {
        return Some(dependency);
    }
    if let Some((registry, _)) = crate::crash::registry_sync_diagnosis(text) {
        return Some(registry);
    }
    let from_log;
    let mods = if mods.is_empty() {
        from_log = from_crash_report(text);
        &from_log[..]
    } else {
        mods
    };
    let conflicts = find_conflicts(mods);
    let failure = mixin_failure(text);
    let failed = failure
        .as_ref()
        .and_then(|f| owner_of(f.config, f.owner.as_deref(), mods));
    if let Some(f) = failed {
        let involved = conflicts.iter().find(|c| {
            mods[c.a].id.eq_ignore_ascii_case(&f.id) || mods[c.b].id.eq_ignore_ascii_case(&f.id)
        });
        if let Some(c) = involved {
            let clash = failure
                .as_ref()
                .and_then(|failure| redirect_clash(text, failure, mods));
            return Some(clash.unwrap_or_else(|| explain(c, mods, Some(f), true)));
        }
    }
    if base.is_some() {
        // Refine only our config-based rule; preserve higher-priority and Fabric diagnoses.
        return if base == diagnose_mixin(text, &[]) {
            diagnose_mixin(text, mods).or(base)
        } else {
            base
        };
    }
    if failed.is_none()
        && failure.as_ref().is_none_or(|f| f.owner.is_none())
        && let Some(c) = conflicts.iter().find(|c| clash_mattered(text, c, mods))
    {
        return Some(explain(c, mods, None, false));
    }
    diagnose_mixin(text, mods)
}

/// Legacy Mixin can fail while resolving an invocation owner before injection begins.
pub(crate) fn preprocessing_class_failure(text: &str) -> bool {
    let text = crate::crash::crash_exception(text).unwrap_or(text);
    text.lines()
        .any(|line| line.contains("ClassNotFoundException") && !mixin_warning(line))
        && text.lines().any(|line| {
            [
                "MixinTransformerError",
                "MixinPreProcessorStandard",
                "MixinApplicatorStandard",
            ]
            .iter()
            .any(|marker| line.contains(marker))
                && !mixin_warning(line)
        })
}

/// Another mod targeting the same failed class can explain a missing injection target. Match
/// the failing mixin itself within one complete agent block; inventories and other failures
/// must not contribute a second mod.
fn mixin_competitor(
    text: &str,
    failure: &MixinFailure<'_>,
    id: &str,
    mods: &[InstalledMod],
) -> Option<String> {
    let config = failure.config?;
    let missing = Regex::new(r"Scanned 0 target\(s\)|(?i:target[^\r\n]*?(?:not found|was not found)|could not find any targets)").ok()?;
    if !missing.is_match(failure.line) {
        return None;
    }
    let entry = Regex::new(r"^([\w\-.]+\.mixins\.json):([\w.$]+)$").ok()?;
    let failed_entry = Regex::new(r"([\w\-.]+\.mixins\.json):([\w.$]+)").ok()?;
    let failed_mixin = failed_entry.captures(failure.line)?.get(2)?.as_str();
    let target = Regex::new(r"Mixin transformation of ([\w.$]+) failed").ok()?;
    let before = &text[..text.rfind(failure.line)?];
    let target = target.captures_iter(before).last().map(|c| c[1].to_owned());
    let conflict = Regex::new(
        r"@(?:ModifyConstant|Redirect) conflict\. Skipping ([\w\-.]+\.mixins\.json):([\w.$]+) from mod ([\w-]+)->@\w+::([^ ]+) with priority \d+, already redirected by ([\w\-.]+\.mixins\.json):([\w.$]+) from mod ([\w-]+)->",
    ).ok()?;
    for block in text.split("failure begin").skip(1) {
        let Some((block, _)) = block.split_once("failure end") else {
            continue;
        };
        let lines: Vec<_> = block
            .lines()
            .map(|l| l.trim().strip_prefix("[Arctic mixin] ").unwrap_or(l.trim()))
            .collect();
        let Some(class) = lines.iter().find_map(|l| l.strip_prefix("class=")) else {
            continue;
        };
        let class = class.split(';').next().unwrap_or(class);
        if target.as_ref().is_some_and(|t| t != class) {
            continue;
        }
        let Some(start) = lines
            .iter()
            .position(|l| l.starts_with("targeting mixins ("))
        else {
            continue;
        };
        let entries: Vec<_> = lines[start + 1..]
            .iter()
            .filter_map(|l| entry.captures(l))
            .collect();
        if !entries.iter().any(|c| {
            &c[1] == config
                && (&c[2] == failed_mixin
                    || c[2]
                        .strip_suffix(failed_mixin)
                        .is_some_and(|p| p.ends_with('.')))
        }) {
            continue;
        }
        // An explicit injector conflict identifies the competing mixin even when
        // several unrelated mods also target this class. Tie both sides to this
        // block and the failed injector instead of trusting an inventory name.
        for c in conflict.captures_iter(before) {
            let matches_entry = |config: &str, mixin: &str| {
                entries.iter().any(|e| {
                    &e[1] == config
                        && (&e[2] == mixin
                            || e[2].strip_suffix(mixin).is_some_and(|p| p.ends_with('.')))
                })
            };
            if &c[1] == config
                && &c[2] == failed_mixin
                && c[3].eq_ignore_ascii_case(id)
                && failure.line.contains(&c[4])
                && !c[7].eq_ignore_ascii_case(id)
                && matches_entry(&c[1], &c[2])
                && matches_entry(&c[5], &c[6])
            {
                return Some(c[7].to_lowercase());
            }
        }
        let mut others = Vec::new();
        for c in entries {
            // The failed config's explicit owner also applies to its context entry.
            if &c[1] == config {
                continue;
            }
            let other = owner_of(Some(&c[1]), None, mods).map_or_else(
                || c[1].trim_end_matches(".mixins.json").to_owned(),
                |m| m.id.clone(),
            );
            if !other.eq_ignore_ascii_case(id) && !others.contains(&other) {
                others.push(other);
            }
        }
        // With several other owners, the context cannot identify a particular pair.
        if others.len() == 1 {
            return others.pop();
        }
    }
    None
}

/// A skipped required redirect is direct evidence of a clash. Require the same config, mixin,
/// handler signature and explicit owner, before the failure; other warnings are incidental.
fn redirect_clash(
    text: &str,
    failure: &MixinFailure<'_>,
    mods: &[InstalledMod],
) -> Option<Diagnosis> {
    let config = failure.config?;
    let failed = Regex::new(
        r"(?:InjectionError|InvalidInjectionException):[^\r\n]*?Redirector (\S+) in ([\w\-.]+\.mixins\.json):([\w.$]+)",
    )
    .ok()?
    .captures(failure.line)?;
    let conflict = Regex::new(
        r"@Redirect conflict\. Skipping ([\w\-.]+\.mixins\.json):([\w.$]+) from mod ([\w\-]+)->@Redirect::(\S+) with priority -?\d+, already redirected by ([\w\-.]+\.mixins\.json):([\w.$]+) from mod ([\w\-]+)->@Redirect::(\S+)",
    )
    .ok()?;
    let before = &text[..text.rfind(failure.line)?];
    let c = before.lines().rev().find_map(|line| {
        let c = conflict.captures(line)?;
        (&c[1] == config
            && c[1] == failed[2]
            && c[2] == failed[3]
            && c[4] == failed[1]
            && failure.owner.as_ref().is_none_or(|o| o == &c[3])
            && !c[3].eq_ignore_ascii_case(&c[7]))
        .then_some(c)
    })?;
    let id = c[3].to_lowercase();
    let other = c[7].to_lowercase();
    let display = |id: &str| {
        if id.eq_ignore_ascii_case("arctic") {
            "Arctic Client".to_owned()
        } else {
            mods.iter()
                .find(|m| m.id.eq_ignore_ascii_case(id))
                .map_or_else(|| id.to_owned(), |m| m.name.clone())
        }
    };
    let (name, other_name) = (display(&id), display(&other));
    let title = if other == "arctic" {
        format!("Arctic Client conflict with {name}")
    } else if id == "arctic" {
        format!("Arctic Client conflict with {other_name}")
    } else {
        format!("{name} clashes with {other_name}")
    };
    Some(Diagnosis::new(
        title,
        format!(
            "{name}'s required redirect {} in {}:{} was skipped because {other_name}'s redirect {} in {}:{} already took the same call. This conflict crashed the game. Update {name} and {other_name}, or report this compatibility issue to their authors.",
            &c[4], &c[1], &c[2], &c[8], &c[5], &c[6]
        ),
        vec![id.to_owned(), other],
    ))
}

/// The top-level mod to update or remove for a bundled entry in Fabric's resolved mod tree.
fn fabric_bundler<'a>(text: &'a str, id: &str) -> Option<&'a str> {
    let header = Regex::new(r"\bLoading \d+ mods?:\s*$").ok()?;
    let entry = Regex::new(r"^[ \t]*(-|[| ]*[|\\]--) ([a-z][a-z0-9_-]*) \S").ok()?;
    let mut in_tree = false;
    let mut root = None;
    for line in text.lines() {
        if header.is_match(line) {
            in_tree = true;
            root = None;
        } else if in_tree && !line.trim().is_empty() {
            let Some(c) = entry.captures(line) else {
                in_tree = false;
                continue;
            };
            let entry_id = c.get(2)?.as_str();
            if &c[1] == "-" {
                root = Some(entry_id);
            } else if entry_id == id && root.is_some_and(|root| root != id) {
                return root;
            }
        }
    }
    None
}

/// Attribute failures to their explicit owner, then installed metadata, then the config stem.
pub(crate) fn diagnose_mixin(text: &str, mods: &[InstalledMod]) -> Option<Diagnosis> {
    let failure = mixin_failure(text)?;
    let owner = owner_of(failure.config, failure.owner.as_deref(), mods);
    let id = failure
        .owner
        .as_deref()
        .or_else(|| owner.map(|m| m.id.as_str()))
        .or_else(|| failure.config.map(mixin_config_stem))?;
    let name = owner.map_or(if id == "modmenu" { "Mod Menu" } else { id }, |m| &m.name);
    if id == "arctic" && failure.line.contains("ConnectionProxyMixin") {
        // Arctic's own proxy hook missed its target (Connection.connectToServer on 1.20,
        // connect/method_52271 from 1.20.1). Not a mod conflict, and not the networking API that also
        // changes the connection class.
        return Some(Diagnosis::new(
            "Arctic's proxy hook failed to change the game",
            "Arctic's own server-proxy hook doesn't fit this Minecraft version. This is a launcher bug, not a mod conflict. Update Arctic, or report this crash.",
            vec![id.to_owned()],
        ));
    }
    if let Some(clash) = redirect_clash(text, &failure, mods) {
        return Some(clash);
    }
    if let Some(other) = mixin_competitor(text, &failure, id, mods) {
        let display = |id: &str| {
            mods.iter()
                .find(|m| m.id.eq_ignore_ascii_case(id))
                .map_or_else(
                    || match id {
                        "particle_core" => "Particle Core".to_owned(),
                        "sodium" => "Sodium".to_owned(),
                        "carpet" => "Carpet".to_owned(),
                        "cursed_craft" => "Cursed Craft".to_owned(),
                        _ => id.to_owned(),
                    },
                    |m| m.name.clone(),
                )
        };
        let (name, other_name) = (display(id), display(&other));
        let reason = if id == "particle_core" && other == "sodium" {
            " Sodium replaces the particle rendering code that Particle Core tries to change."
        } else {
            ""
        };
        return Some(Diagnosis::new(
            format!("{name} clashes with {other_name}"),
            format!(
                "{name}'s mixin could not find its injection target. {name} and {other_name} both change the same game class, indicating a compatibility clash.{reason} Update or remove {name}, or check its compatibility with {other_name}."
            ),
            vec![id.to_owned(), other],
        ));
    }
    if let Some(bundler) = fabric_bundler(text, id) {
        return Some(Diagnosis::new(
            format!("{name} (bundled in {bundler}) failed to change the game"),
            format!(
                "{name}'s mixin doesn't fit this version of Minecraft or a mod it changes. Update or remove {bundler}, or install a newer {name} build for this Minecraft version to override the bundled copy."
            ),
            vec![id.to_owned(), bundler.to_owned()],
        ));
    }
    if let Some(m) = owner
        && failure.line.contains("@Mixin target")
        && failure.line.contains("was not found")
        && let Some(built_for) = minecraft_version_of(&m.version)
        && let Some(game) = running_minecraft_version(text)
        && minecraft_versions_differ(&built_for, &game)
    {
        return Some(Diagnosis::new(
            format!("{name} is built for Minecraft {built_for}, not {game}"),
            format!(
                "{name} {} is made for Minecraft {built_for}, but this game is {game}, so the game code it changes isn't there. Install the {game} build of {name} (the instance's Mods page, Look for updates), or remove {name}.",
                m.version
            ),
            vec![id.to_owned()],
        ));
    }
    Some(Diagnosis::new(
        format!("{name} failed to change the game"),
        if preprocessing_class_failure(text) {
            format!(
                "{name}'s mixin failed to apply while resolving a class. Update {name}, or report this crash to its author."
            )
        } else {
            format!(
                "{name}'s mixin doesn't fit this version of Minecraft or a mod it changes. Update {name} (or the mod it's an addon for), or remove {name}."
            )
        },
        vec![id.to_owned()],
    ))
}

/// The part of `text` that belongs to the launch that ended the log: from the last launch marker
/// before the final crash report (or the end of the log). A log kept across launches holds the
/// earlier launches' errors too, and those never explain this one.
fn current_launch(text: &str) -> &str {
    let limit = text
        .rfind("---- Minecraft Crash Report ----")
        .unwrap_or(text.len());
    let mut start = 0;
    let mut offset = 0;
    for line in text.split_inclusive('\n') {
        if offset >= limit {
            break;
        }
        let marker = line.starts_with("[Arctic diagnostics] exit trace installed")
            || line.starts_with("[Arctic diagnostics] launch id=")
            // The launcher's own lines come after the game's: only a "launching:" line that the
            // game's log follows starts a launch.
            || (line.trim_start().starts_with("launching:")
                && text[offset + line.len()..].lines().any(log_entry_start));
        if marker {
            start = offset;
        }
        offset += line.len();
    }
    &text[start..]
}

/// Whether the crash that ended the launch is only a result of a failed world/level load. With a
/// crash report: a null pointer on the client's level, player or connection, thrown in vanilla
/// code (a stack with a mod's frames on top, or another kind of error, is not). Without one
/// (exit -1, a killed process): only a positive signal counts, a level-null NPE line that the log
/// printed after the mixin failure (`after`). A log that merely ends after the failure (out of
/// memory, a driver crash, the user closing the game) is not blamed on it.
fn follow_on_crash(session: &str, after: &[&str]) -> bool {
    static LEVEL_NULL: OnceLock<Regex> = OnceLock::new();
    let level_null = LEVEL_NULL.get_or_init(|| {
        Regex::new(
            r#"NullPointerException: Cannot (?:invoke|read|assign|load|store)[^\r\n]*because (?:the return value of )?"?(?:\w+\.)*(?:level|player|connection|world|gameMode|multiPlayerGameMode)(?:\(\))?"? is null"#,
        )
        .unwrap()
    });
    let Some(stack) = crate::crash::crash_exception(session) else {
        return after
            .iter()
            .rfind(|l| l.contains("NullPointerException: "))
            .is_some_and(|l| level_null.is_match(l));
    };
    let first = stack.lines().next().unwrap_or_default();
    level_null.is_match(first)
        && stack
            .lines()
            .filter(|l| l.trim_start().starts_with("at "))
            .take(1)
            .all(|l| {
                let l = l.trim_start().trim_start_matches("at ");
                let l = l.strip_prefix("knot//").unwrap_or(l);
                l.starts_with("net.minecraft.") || l.starts_with("com.mojang.")
            })
}

/// Said in the detail of every earlier-mixin-failure diagnosis; the report builder recognises the
/// diagnosis by it rather than by its title.
pub(crate) const EARLIER_MIXIN_MARKER: &str =
    "the \"level is null\" error is only a result of that";

/// Words that are mod ids but also ordinary package names: never taken as the patched mod.
const COMMON_ID_WORDS: &[&str] = &[
    "minecraft",
    "java",
    "fabricloader",
    "client",
    "server",
    "render",
    "renderer",
    "chunk",
    "core",
    "api",
    "common",
    "compat",
    "mixin",
    "mixins",
    "lib",
    "libs",
    "library",
    "util",
    "utils",
    "base",
    "main",
    "data",
    "gui",
    "config",
    "fabric",
    "forge",
    "neoforge",
    "world",
    "mod",
    "mods",
    "game",
    "engine",
    "impl",
    "internal",
    "platform",
    "loader",
];

fn normalized_id(id: &str) -> String {
    id.chars()
        .filter(|c| c.is_ascii_alphanumeric())
        .collect::<String>()
        .to_lowercase()
}

/// An earlier, logged mixin injection failure that left the game without a world: the level
/// never loaded, so the crash that ended the launch (a null level in vanilla's renderer, say) is
/// only the result. Names the mod whose mixin failed and the mod it was patching (crash #1097: Iris
/// 1.12.3 into Sodium 0.9.3-beta.4, #533 the same shape). No answer unless the failure is in the
/// launch's own log and the final crash is such a follow-on (see `follow_on_crash`).
///
/// The failure line is the Fabric form ("Critical injection failure: ... from mod <id>"): this
/// rule covers Fabric logs only. Forge/NeoForge failure lines don't name the owning mod that way
/// and are not matched.
pub(crate) fn diagnose_earlier_mixin_failure(
    text: &str,
    installed: &[InstalledMod],
) -> Option<(Diagnosis, String)> {
    static TRANSFORM: OnceLock<Regex> = OnceLock::new();
    static CRITICAL: OnceLock<Regex> = OnceLock::new();
    let transform =
        TRANSFORM.get_or_init(|| Regex::new(r"Mixin transformation of ([\w.$]+) failed").unwrap());
    let critical = CRITICAL.get_or_init(|| {
        Regex::new(&format!(
            r"Critical injection failure:[^\r\n]*?\bin ({MIXIN_CONFIG_PATTERN}):[\w$.]+[^\r\n]*?\bfrom mod ([\w-]+)"
        ))
        .unwrap()
    });
    let session = current_launch(text);
    // The failure is logged before the crash report, never inside it.
    let log = session
        .split_once("---- Minecraft Crash Report ----")
        .map_or(session, |(log, _)| log);
    let lines = failure_lines(log);
    let (at, caps) = lines
        .iter()
        .enumerate()
        .find_map(|(i, l)| critical.captures(l).map(|c| (i, c)))?;
    if !follow_on_crash(session, &lines[at + 1..]) {
        return None;
    }
    let (cfg, patcher) = (caps[1].to_owned(), caps[2].to_lowercase());
    let class = lines[at.saturating_sub(12)..(at + 3).min(lines.len())]
        .iter()
        .find_map(|l| transform.captures(l))
        .map(|c| c[1].to_owned());
    let evidence = lines[at.saturating_sub(12)..=at]
        .iter()
        .rev()
        .find(|l| l.contains("Mixin transformation of ") || l.contains("Failed to handle packet"))
        .map_or_else(
            || lines[at].to_owned(),
            |first| format!("{first}\n{}", lines[at]),
        );

    // Names and versions: the folder's mods, the crash report's Fabric list, the loader's list.
    let mut known = installed.to_vec();
    for m in crate::crash_conflicts::from_crash_report(text) {
        if !known.iter().any(|k| k.id.eq_ignore_ascii_case(&m.id)) {
            known.push(m);
        }
    }
    for line in crate::crash::compact_mod_inventory(session, text).lines() {
        if let Some((id, version)) = line.split_once(' ')
            && !known.iter().any(|k| k.id.eq_ignore_ascii_case(id))
        {
            known.push(InstalledMod {
                id: id.to_owned(),
                name: id.to_owned(),
                version: version.to_owned(),
                ..InstalledMod::default()
            });
        }
    }
    let find = |id: &str| known.iter().find(|m| m.id.eq_ignore_ascii_case(id));
    let label = |id: &str| {
        let Some(m) = find(id) else {
            return id.to_owned();
        };
        let name = if m.name.is_empty() { &m.id } else { &m.name };
        let version = m.version.split('+').next().unwrap_or_default().trim();
        if version.is_empty() || name.contains(version) {
            name.clone()
        } else {
            format!("{name} {version}")
        }
    };
    let name_of = |id: &str| find(id).map_or_else(|| id.to_owned(), |m| m.name.clone());

    // The mod being patched: a mod id in the target class's package (the root, right after
    // `mods`/`mod`, or the first name after a domain and author), else, only when the class is
    // unknown, a word of the patcher's config name. A vanilla class has no mod behind it.
    let candidates = || {
        known.iter().filter(|m| {
            let id = normalized_id(&m.id);
            id.len() >= 3
                && !m.id.eq_ignore_ascii_case(&patcher)
                && !COMMON_ID_WORDS.contains(&id.as_str())
        })
    };
    let target = match class.as_deref() {
        Some(c) if c.starts_with("net.minecraft.") || c.starts_with("com.mojang.") => None,
        Some(c) => {
            let mut segments: Vec<String> = c.split('.').map(normalized_id).collect();
            segments.pop(); // the class itself

            let mut slots = vec![0];
            if matches!(
                segments.first().map(String::as_str),
                Some("com" | "net" | "org" | "me" | "dev" | "io" | "de" | "fr" | "xyz")
            ) {
                slots.push(2);
            }
            slots.extend(
                segments
                    .iter()
                    .enumerate()
                    .filter(|(_, s)| matches!(s.as_str(), "mods" | "mod"))
                    .map(|(i, _)| i + 1),
            );
            candidates()
                .filter(|m| {
                    let id = normalized_id(&m.id);
                    slots.iter().any(|&i| segments.get(i) == Some(&id))
                })
                .max_by_key(|m| m.id.len())
        }
        None => {
            let words = cfg
                .split(|c: char| !c.is_ascii_alphanumeric())
                .map(str::to_lowercase)
                .filter(|w| !w.is_empty())
                .collect::<Vec<_>>();
            candidates()
                .filter(|m| words.contains(&normalized_id(&m.id)))
                .max_by_key(|m| m.id.len())
        }
    };
    let simple = class
        .as_deref()
        .map(|c| c.rsplit(['.', '$']).next().unwrap_or(c).to_owned());
    let patcher_name = name_of(&patcher);
    let (title, detail, mods) = if let Some(t) = target {
        let (a, b) = (label(&patcher), label(&t.id));
        let (an, bn) = (name_of(&patcher), name_of(&t.id));
        (
            format!("{an} failed to patch {bn}: mismatched mod versions"),
            format!(
                "{a} tried to change {b}'s code, but that code is not what {an} expects, so the world could not load and the game crashed afterwards ({EARLIER_MIXIN_MARKER}). This usually means {an} and {bn} are versions that were not made for each other. Update {an} and {bn} to versions that support each other, or remove {an}."
            ),
            vec![patcher.clone(), t.id.clone()],
        )
    } else {
        let what = simple.unwrap_or_else(|| "the game".to_owned());
        (
            format!("{patcher_name} failed to patch {what}"),
            format!(
                "{} tried to change {what}, but that code is not what {patcher_name} expects, so the world could not load and the game crashed afterwards ({EARLIER_MIXIN_MARKER}). The mod or game version it patches does not match. Update {patcher_name} and the mod it patches to versions that support each other, or remove {patcher_name}.",
                label(&patcher)
            ),
            vec![patcher.clone()],
        )
    };
    Some((Diagnosis::new(title, detail, mods), evidence))
}

pub(crate) const CONFIG_CORRUPT: &str = "config file is corrupt or empty";

/// Use a config parser's cause stack. A fatal report limits the search to that exception,
/// unless its exception explicitly points to an earlier mod-loading failure.
pub(crate) fn diagnose_config<'a>(
    text: &'a str,
    mods: &[InstalledMod],
) -> Option<(Diagnosis, &'a str)> {
    use crate::crash_suspect::frame;

    static PARSE: OnceLock<Regex> = OnceLock::new();
    static FORGE: OnceLock<Regex> = OnceLock::new();
    static CONFIG_PATH: OnceLock<Regex> = OnceLock::new();
    let parse = PARSE.get_or_init(|| {
        Regex::new(r"\b(?:com\.electronwill\.nightconfig\.core\.io\.ParsingException|JsonSyntaxException|MalformedJsonException|JsonParseException|TomlParseException|TomlParseError):").unwrap()
    });
    let forge = FORGE.get_or_init(|| {
        Regex::new(r"Failed loading config file ([\w.-]+\.(?:toml|json5?)) of type (?:CLIENT|COMMON|STARTUP) for modid ([\w-]+)").unwrap()
    });
    let path = CONFIG_PATH.get_or_init(|| {
        Regex::new(r#"(?i)(?:^|[/\\\s\x22'`=:(\[])(config[/\\](?:[\w-][\w.-]*[/\\])*[\w.-]+\.(?:toml|json5?))(?:$|[\s\x22'`,;:)\]])"#).unwrap()
    });
    let stack = crate::crash::crash_exception(text);
    let primary = stack.filter(|s| !crate::crash::secondary_stack(s));
    let mut lines = primary.unwrap_or(text).lines();
    let mut header = "";
    let mut warning = false;
    while let Some(line) = lines.next() {
        let line = line.trim();
        if line.starts_with('[') || line.is_empty() {
            warning = mixin_warning(line);
        }
        if !line.starts_with("at ") && !line.starts_with("Caused by:") && !line.starts_with("... ")
        {
            header = line;
        }
        if !parse.is_match(line) || warning || line.starts_with("at ") {
            continue;
        }
        let explicit = forge.captures(header).or_else(|| forge.captures(line));
        let file = explicit.as_ref().and_then(|c| c.get(1)).map(|m| m.as_str());
        let mod_id = explicit.as_ref().and_then(|c| c.get(2)).map(|m| m.as_str());
        let relative_path = [line, header]
            .into_iter()
            .find_map(|l| path.captures(l)?.get(1))
            .map(|m| m.as_str());
        let mut frames = lines.clone().map_while(frame);
        let mut file_load = false;
        let caller = frames.find(|f| {
            file_load |= f
                .class
                .starts_with("com.electronwill.nightconfig.core.file.")
                && f.method == "load";
            !f.is_platform()
                && !f.class.starts_with("com.fasterxml.jackson.")
                && !f.class.starts_with("org.tomlj.")
        });
        let config_caller = caller.as_ref().is_some_and(|f| {
            f.class.to_ascii_lowercase().contains("config")
                || f.method.to_ascii_lowercase().contains("config")
        });
        if !(file_load || config_caller || mod_id.is_some() || relative_path.is_some()) {
            continue;
        }

        let reported = from_crash_report(text);
        let owner_in = |inventory| {
            if let Some(id) = mod_id {
                owner_of(None, Some(id), inventory)
            } else {
                caller.as_ref()?.config_owner(inventory)
            }
        };
        let owner = owner_in(mods).or_else(|| owner_in(&reported));
        // Early Forge failures can truncate the inventory. A class named for its own package
        // (e.g. com.performant.coremod.Performant is listed in the invoking stack) identifies it.
        let inferred = caller
            .as_ref()
            .filter(|_| owner.is_none() && mod_id.is_none())
            .and_then(|caller| {
                let (namespace, _) = caller.class.rsplit_once('.')?;
                let infer = |f: &crate::crash_suspect::Frame| {
                    let (package, name) = f.class.rsplit_once('.')?;
                    (package
                        .split('.')
                        .any(|component| component.eq_ignore_ascii_case(name))
                        && namespace
                            .strip_prefix(package)
                            .is_some_and(|tail| tail.is_empty() || tail.starts_with('.')))
                    .then(|| name.to_owned())
                };
                infer(caller).or_else(|| frames.find_map(|f| infer(&f)))
            });
        let name = owner
            .map(|m| m.name.as_str())
            .or(mod_id)
            .or(inferred.as_deref());
        let title = name.map_or_else(
            || format!("A mod's {CONFIG_CORRUPT}"),
            |name| format!("{name}'s {CONFIG_CORRUPT}"),
        );
        let folder = if relative_path.is_some() {
            "the instance folder"
        } else {
            "the instance's `config` folder"
        };
        let target = if let Some(file) = relative_path.or(file) {
            format!("`{file}`")
        } else if let Some(name) = name {
            format!("{name}'s config file")
        } else {
            "the affected mod's config file".to_owned()
        };
        let ids = owner
            .map(|m| m.id.clone())
            .or_else(|| mod_id.or(inferred.as_deref()).map(str::to_ascii_lowercase));
        return Some((
            Diagnosis::new(
                title,
                format!(
                    "Delete {target} from {folder}, then launch the game again so the mod can regenerate it."
                ),
                ids.into_iter().collect(),
            ),
            line,
        ));
    }
    None
}

/// `crash::diagnose` plus the clash check against the mods in `mods_dir`.
pub fn diagnose_in(text: &str, mods_dir: &Path) -> Option<Diagnosis> {
    if let Some((disk_full, _)) = crate::crash::disk_full_diagnosis(text) {
        return Some(disk_full);
    }
    if crate::crash::logged_vanilla_crash_save_failure(text).is_some() {
        return diagnose_exit_in(text, -2, mods_dir);
    }
    if let Some((native, _)) = crate::crash::native_diagnosis(text) {
        return Some(native);
    }
    diagnose_with_mods(text, mods_dir, &scan(mods_dir), None).or_else(|| suspect_in(text, mods_dir))
}

/// The mod the fatal stack trace (or the game's "Suspected Mods" line) points at.
fn suspect_in(text: &str, mods_dir: &Path) -> Option<Diagnosis> {
    crate::crash_suspect::diagnosis(text, &crate::crash_suspect::scan(mods_dir))
}

fn diagnose_with_mods(
    text: &str,
    mods_dir: &Path,
    mods: &[InstalledMod],
    java: Option<&str>,
) -> Option<Diagnosis> {
    let base = crate::crash::diagnose_with_java(text, java, mods_dir, mods);
    if base.as_ref().is_some_and(|d| {
        d.title.starts_with("A mod needs ") || d.title == "A mod dependency is missing"
    }) && let Some(game_dir) = mods_dir.parent()
    {
        let files = crate::mods::performance::installed_files(game_dir);
        for (by, needs) in crate::crash::fabric_missing_dependencies(text) {
            if let Some(m) = mods.iter().find(|m| m.id == by && files.contains(&m.file)) {
                return Some(Diagnosis::new(
                    format!("Arctic performance mod {} needs {needs}", m.name),
                    format!(
                        "Arctic installed {}. On the next launch Arctic will check for {needs} and skip {} if the dependency is still missing.",
                        m.name, m.name
                    ),
                    vec![m.id.clone(), needs.to_owned()],
                ));
            }
        }
    }
    let base = base.map(|d| {
        crate::crash_class_version::annotate(
            d,
            text,
            mods,
            &crate::crash_class_version::history_near(mods_dir),
        )
    });
    refine(base, text, mods)
}

/// The exit diagnosis, with incidental folder clashes kept as advice in the details. The UI has
/// one fix action, so don't replace the actual cause's action with an unrelated DisableMods fix.
pub fn diagnose_exit_in(text: &str, code: i32, mods_dir: &Path) -> Option<Diagnosis> {
    diagnose_exit_in_with_java(text, code, mods_dir, None)
}

/// Use the launch's Java summary for heap advice while diagnosing the game's own output.
pub fn diagnose_exit_in_with_java(
    text: &str,
    code: i32,
    mods_dir: &Path,
    java: Option<&str>,
) -> Option<Diagnosis> {
    if let Some((disk_full, _)) = crate::crash::disk_full_diagnosis(text) {
        return Some(disk_full);
    }
    // A JVM fatal error outranks every mod heuristic, so read its report if the log only points at it.
    let hs_err = mods_dir
        .parent()
        .and_then(|game_dir| crate::crash::referenced_hs_err(text, game_dir));
    let text = &match hs_err {
        Some(report) => format!("{text}\n{report}"),
        None => text.to_owned(),
    };
    // The hook never ran: the JVM did not exit through Java, so a logged mod error is not the cause.
    // Without the tracer that proves nothing, so a real diagnosis outranks "unclear" then.
    let unclear = crate::crash::unexplained_exit(text, code);
    if unclear.is_some()
        && crate::crash::ShutdownHook::from_log(text) == crate::crash::ShutdownHook::DidNotRun
    {
        return unclear;
    }
    let mods = scan(mods_dir);
    let diagnosis = if crate::crash::vanilla_crash_save_failed(text, code).is_some() {
        let cause = crate::crash::captured_vanilla_crash(text)
            .and_then(|trace| diagnose_with_mods(&trace, mods_dir, &mods, java));
        Some(crate::crash::vanilla_crash_diagnosis(text, cause))
    } else {
        let with_exit = format!(
            "{text}\n(exit code {})",
            crate::crash::exit_description(code)
        );
        diagnose_with_mods(&with_exit, mods_dir, &mods, java)
            .or_else(|| unclear.clone())
            .or_else(|| crate::crash::silent_exit(text, code))
    };
    let diagnosis = match diagnosis {
        Some(d) if !crate::crash_suspect::is_generic(&d) => Some(d),
        other => suspect_in(text, mods_dir).or(other),
    };
    let conflicts = find_conflicts(&mods);
    let Some(c) = conflicts.first() else {
        return diagnosis;
    };
    let clash = explain(c, &mods, None, false);
    let mut diagnosis = diagnosis.unwrap_or_else(|| {
        Diagnosis::new(
            format!("Game exited with code {code} (0x{:08X})", code as u32),
            format!(
                "The game stopped with exit {}. The logs do not identify the cause.",
                crate::crash::exit_description(code)
            ),
            Vec::new(),
        )
    });
    if diagnosis.title != clash.title {
        diagnosis.detail.push_str(&format!(
            "\n\nAlso found a possible mods-folder clash: {}. This alone does not establish why the game stopped. Review {} and {} in the instance's Mods page.",
            clash.title, or_file(&mods[c.a]), or_file(&mods[c.b])
        ));
    }
    Some(diagnosis)
}

/// Percent-decodes a path piece (`%20` and friends); malformed escapes stay as written.
fn percent_decode(s: &str) -> String {
    let b = s.as_bytes();
    let mut out = Vec::with_capacity(b.len());
    let mut i = 0;
    while i < b.len() {
        if b[i] == b'%'
            && i + 2 < b.len()
            && let Some(v) = std::str::from_utf8(&b[i + 1..i + 3])
                .ok()
                .and_then(|h| u8::from_str_radix(h, 16).ok())
        {
            out.push(v);
            i += 3;
        } else {
            out.push(b[i]);
            i += 1;
        }
    }
    String::from_utf8_lossy(&out).into_owned()
}

/// The jar file name inside a `Source=` value (`file:/C:/x/y.jar`, `jar:file:/x/y.jar!/z`).
fn mixin_source_jar(source: &str) -> Option<String> {
    let source = source.trim();
    let source = source.strip_prefix("jar:").unwrap_or(source);
    let source = source.split("!/").next().unwrap_or(source);
    let decoded = percent_decode(source);
    let name = decoded.rsplit(['/', '\\']).next()?.trim();
    (name.len() > ".jar".len() && name.to_ascii_lowercase().ends_with(".jar"))
        .then(|| name.to_owned())
}

/// A friendly name for jars known to bundle an old Mixin; otherwise the file name.
fn mixin_jar_display(jar: &str) -> String {
    if jar.to_ascii_lowercase().starts_with("malisiscore") {
        "MalisisCore".to_owned()
    } else {
        jar.to_owned()
    }
}

/// A class that belongs to Mixin, the loader or the JDK rather than to a mod.
fn is_infrastructure_class(class: &str) -> bool {
    [
        "org.spongepowered.",
        "net.minecraft.",
        "net.minecraftforge.",
        "cpw.mods.",
        "java.",
        "javax.",
        "sun.",
        "jdk.",
        "org.objectweb.asm.",
        "com.google.",
        "org.apache.",
    ]
    .iter()
    .any(|p| class.starts_with(p))
}

/// A mod needs a newer Mixin than the one another mod loaded first, and the launch stopped on it.
/// A warning alone (the game survived) is not diagnosed.
pub(crate) fn diagnose_mixin_subsystem_version(
    text: &str,
    mods: &[InstalledMod],
) -> Option<(Diagnosis, String)> {
    static FATAL: OnceLock<Regex> = OnceLock::new();
    static WARN: OnceLock<Regex> = OnceLock::new();
    static SOURCE: OnceLock<Regex> = OnceLock::new();
    static TWEAKER: OnceLock<Regex> = OnceLock::new();
    static COREMOD: OnceLock<Regex> = OnceLock::new();
    static FRAME: OnceLock<Regex> = OnceLock::new();
    let fatal = FATAL.get_or_init(|| {
        Regex::new(r"MixinInitialisationError: Required mixin config (\S+) requires mixin subsystem version ([0-9][\w.\-]*)").unwrap()
    });
    let warn = WARN.get_or_init(|| {
        Regex::new(r"Mixin config (\S+) requires mixin subsystem version ([0-9][\w.\-]*) but ([0-9][\w.\-]*) was found").unwrap()
    });
    let source = SOURCE.get_or_init(|| {
        Regex::new(
            r"SpongePowered MIXIN Subsystem Version=([0-9][\w.\-]*) Source=(.+?)(?: Service=|\s*$)",
        )
        .unwrap()
    });
    let tweaker = TWEAKER.get_or_init(|| {
        Regex::new(r"Loading tweaker org\.spongepowered\.asm\.launch\.MixinTweaker from (\S[^\r\n]*?\.jar)\s*$").unwrap()
    });
    let coremod = COREMOD
        .get_or_init(|| Regex::new(r"The coremod (.+?) \(([\w.$]+)\) is not signed").unwrap());
    let frame = FRAME.get_or_init(|| Regex::new(r"\bat ([\w.$]+)\.[\w$<>]+\(").unwrap());

    let c = fatal.captures(text)?;
    let config = c.get(1)?.as_str().trim_end_matches('.');
    let need = c.get(2)?.as_str().trim_end_matches('.');
    let error_at = c.get(0)?.start();
    let error_line_end = text[error_at..]
        .find('\n')
        .map_or(text.len(), |n| error_at + n);
    let evidence = {
        let start = text[..error_at].rfind('\n').map_or(0, |n| n + 1);
        text[start..error_line_end].trim_end().to_owned()
    };

    // The version of the Mixin that was actually loaded.
    let have = warn
        .captures_iter(text)
        .find(|w| &w[1] == config)
        .map(|w| w[3].to_owned())
        .or_else(|| source.captures(text).map(|s| s[1].to_owned()));
    let have_ref = have.as_deref();

    // The jar that supplied the older Mixin.
    let jar = source
        .captures_iter(text)
        .filter(|s| have_ref.is_none_or(|h| &s[1] == h))
        .find_map(|s| mixin_source_jar(&s[2]))
        .or_else(|| {
            text.lines()
                .find_map(|l| tweaker.captures(l))
                .and_then(|t| mixin_source_jar(&t[1]))
        })
        .map(|j| mixin_jar_display(&j));

    // The mod that owns the config: its stack frames, named by the log's coremod lines.
    let coremods: Vec<(String, String)> = coremod
        .captures_iter(text)
        .map(|m| (m[1].to_owned(), m[2].to_owned()))
        .collect();
    let owner_frame = text[error_line_end..]
        .lines()
        .take(60)
        .filter_map(|l| frame.captures(l).map(|f| f[1].to_owned()))
        .find(|class| !is_infrastructure_class(class));
    let shared_segments = |a: &str, b: &str| {
        a.split('.')
            .zip(b.split('.'))
            .take_while(|(x, y)| x == y)
            .count()
    };
    let from_frames = owner_frame.as_deref().and_then(|class| {
        coremods
            .iter()
            .filter(|(_, plugin)| {
                let package = plugin.rsplit_once('.').map_or(plugin.as_str(), |p| p.0);
                package.split('.').count() >= 3 && shared_segments(package, class) >= 3
            })
            .max_by_key(|(_, plugin)| shared_segments(plugin, class))
            .map(|(name, _)| name.clone())
    });
    let owner = from_frames
        .or_else(|| owner_of(Some(config), None, mods).map(|m| m.name.clone()))
        .unwrap_or_else(|| {
            let stem = mixin_config_stem(config);
            if stem.is_empty() { config } else { stem }.to_owned()
        });

    let title = match (&jar, have_ref) {
        (Some(jar), Some(have)) => {
            format!("{owner} needs Mixin {need}, but {jar} loaded older Mixin {have} first")
        }
        (Some(jar), None) => {
            format!("{owner} needs Mixin {need}, but {jar} loaded an older Mixin first")
        }
        (None, Some(have)) => {
            format!("{owner} needs Mixin {need}, but an older Mixin {have} was loaded first")
        }
        (None, None) => format!("{owner} needs Mixin {need}, but an older Mixin was loaded first"),
    };
    let older = match (&jar, have_ref) {
        (Some(jar), Some(have)) => format!("{jar} brought Mixin {have}"),
        (Some(jar), None) => format!("{jar} brought an older Mixin"),
        (None, Some(have)) => format!("An older Mixin {have} was loaded"),
        (None, None) => "An older Mixin was loaded".to_owned(),
    };
    let bundler = jar
        .clone()
        .unwrap_or_else(|| "the mod that bundles the older Mixin".to_owned());
    let legacy = (text.contains("Service=LaunchWrapper")
        || text.contains("net.minecraft.launchwrapper.Launch"))
        && !text.contains("for Minecraft 1.7.");
    let advice = if legacy {
        format!(
            "Install MixinBooter, which gives every mod a newer Mixin. If that does not help, update or remove {bundler}, or update {owner}."
        )
    } else {
        format!(
            "Update {bundler}, or update {owner} to a version that works with the Mixin already in the game. Removing one of them also fixes it."
        )
    };
    let detail = format!(
        "{owner} needs Mixin version {need} or newer, but only one Mixin can run in the game and another mod loaded its own first. {older}, so the mixin config {config} from {owner} was refused and the game stopped at startup. {advice}"
    );
    let mut involved = vec![owner];
    if let Some(jar) = jar
        && !involved.contains(&jar)
    {
        involved.push(jar);
    }
    Some((Diagnosis::new(title, detail, involved), evidence))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn crash_1198_java_requirement_survives_refine_without_update_advice() {
        let log = "Loading Minecraft 1.16.5 with Fabric Loader 0.16.9
Reason: [HARD_DEP better_fight 1.1.6 {depends java @ [>=16]}]
Fix: add [], remove [], replace [[java 8] -> add:java 16 ([[16,\u{221e})])]
 - Mod 'Better Fight' (better_fight) 1.1.6 requires version 16 or later of 'Java' (java), but only the wrong version is present: 8!";
        let d = refine(crate::crash::diagnose(log), log, &[]).unwrap();
        assert_eq!(d.title, "Better Fight needs Java 16");
        assert!(d.detail.contains("runs Java 8"), "{}", d.detail);
        assert!(!d.detail.contains("Also update") && !d.title.contains("updating together"));
    }
    use std::io::Write;

    const REPORT_443: &str = include_str!("../tests/fixtures/crash-443-config.log");

    #[test]
    fn report_1097_exit_diagnosis_blames_the_earlier_mixin_failure() {
        let text = include_str!("../tests/fixtures/crash-1097-iris-sodium-injection.log");
        let dir = tempfile::tempdir().unwrap();
        let d = diagnose_exit_in(text, -1, dir.path()).unwrap();
        assert_eq!(
            d.title,
            "Iris failed to patch Sodium: mismatched mod versions"
        );
        assert_eq!(d.mods, ["iris", "sodium"]);
    }

    #[test]
    fn report_451_attributes_the_unassigned_entity_to_the_cutscene() {
        let text = include_str!("../tests/fixtures/crash-451-unassigned-entity.log");
        let dir = tempfile::tempdir().unwrap();
        let d = diagnose_exit_in(text, -805306369, dir.path()).unwrap();
        assert_eq!(
            d.title,
            "A mod created an entity without an ID (26.2+ change)"
        );
        assert_eq!(d.mods, ["Random Cutscene"]);
        assert!(
            d.detail
                .contains("Update it for this Minecraft version or remove it")
        );
        assert_eq!(diagnose_in(text, dir.path()), Some(d.clone()));
        assert_eq!(crate::crash::diagnose(text), Some(d.clone()));

        let (log, report) = text.split_once("---- crash report ----\n").unwrap();
        let lines: Vec<_> = log.lines().collect();
        let uploaded = crate::crash::Report::build(
            "26.3",
            "Fabric",
            "Iris crashed the game",
            &lines,
            &[],
            Some(report),
            None,
        );
        assert_eq!(uploaded.title, d.title);
        assert!(uploaded.log.starts_with("\n---- first error ----\njava.lang.IllegalStateException: Tried to access entity ID before ID assignment\n"));
        assert!(
            uploaded
                .log
                .contains("Random Cutscene appears to have created the entity")
        );
        assert!(!uploaded.log.contains("---- first exceptions ----"));
    }

    #[test]
    fn report_443_identifies_performants_config_through_the_kubejs_consequence() {
        let dir = tempfile::tempdir().unwrap();
        let d = diagnose_exit_in(REPORT_443, -1, &dir.path().join("mods")).unwrap();
        assert_eq!(d.title, "Performant's config file is corrupt or empty");
        assert_eq!(d.mods, ["performant"]);
        assert_eq!(
            d.detail,
            "Delete Performant's config file from the instance's `config` folder, then launch the game again so the mod can regenerate it."
        );
        assert!(d.fix.is_none());
        assert_eq!(crate::crash::diagnose(REPORT_443), Some(d));

        let (log, report) = REPORT_443.split_once("---- crash report ----\n").unwrap();
        let lines: Vec<_> = log.lines().collect();
        let uploaded = crate::crash::Report::build(
            "1.16.5",
            "forge",
            "KubeJS crashed the game",
            &lines,
            &[],
            Some(report),
            None,
        );
        assert_eq!(
            uploaded.title,
            "Performant's config file is corrupt or empty"
        );
        assert!(uploaded.log.starts_with("\n---- first error ----\nCaused by: com.electronwill.nightconfig.core.io.ParsingException: Not enough data available\n"));
    }

    #[test]
    fn json_config_uses_its_callers_mod_list_entry_and_logged_path() {
        let log = "---- Minecraft Crash Report ----\n\n\
            com.google.gson.JsonSyntaxException: Unexpected EOF in config/example/settings.json\n\
            \tat com.google.gson.Gson.fromJson(Gson.java:10)\n\
            \tat com.example.settingsbridge.config.Store.load(Store.java:20)\n\
            \tat com.example.launchhelper.Start.run(Start.java:30)\n\n\
            \tMod List:\n\
            \t\tlaunchhelper.jar | Launch Helper | launchhelper | 1.0 | DONE\n\
            \t\tbridge.jar | Settings Bridge | settings_bridge | 2.0 | DONE";
        let d = crate::crash::diagnose(log).unwrap();
        assert_eq!(d.title, "Settings Bridge's config file is corrupt or empty");
        assert_eq!(d.mods, ["settings_bridge"]);
        assert!(d.detail.contains("`config/example/settings.json`"));
    }

    #[test]
    fn unrelated_or_non_config_parse_errors_are_ignored() {
        let asset_error = "com.google.gson.JsonSyntaxException: Unexpected EOF\n\
            \tat com.google.gson.Gson.fromJson(Gson.java:10)\n\
            \tat com.example.assets.ModelReader.read(ModelReader.java:20)";
        assert!(diagnose_config(asset_error, &[]).is_none());

        let handled = asset_error.replace("assets.ModelReader.read", "config.Store.load");
        assert!(
            diagnose_config(
                &format!("[main/WARN] Reverting to defaults\n    {handled}"),
                &[]
            )
            .is_none()
        );
        let log = format!(
            "{handled}\n\n---- Minecraft Crash Report ----\n\njava.lang.IllegalStateException: Rendering failed\n\tat com.example.renderer.Renderer.draw(Renderer.java:30)"
        );
        assert!(diagnose_config(&log, &[]).is_none());
    }

    #[test]
    fn forge_can_name_the_file_and_mod_without_a_mod_frame() {
        let log = "net.minecraftforge.fml.config.ConfigFileTypeHandler$ConfigLoadingException: Failed loading config file sample-common.toml of type COMMON for modid sample\n\
            \tat net.minecraftforge.fml.config.ConfigFileTypeHandler.reader(ConfigFileTypeHandler.java:46)\n\
            Caused by: com.electronwill.nightconfig.core.io.ParsingException: Not enough data available\n\
            \tat com.electronwill.nightconfig.core.file.WriteSyncFileConfig.load(WriteSyncFileConfig.java:73)\n\n\
            \tMod List:\n\t\tsample.jar | Sample Mod | sample | 1.0 | DONE";
        let d = crate::crash::diagnose(log).unwrap();
        assert_eq!(d.title, "Sample Mod's config file is corrupt or empty");
        assert!(
            d.detail
                .contains("`sample-common.toml` from the instance's `config` folder")
        );
    }

    fn jar(dir: &Path, file: &str, manifest: &str) {
        let mut zip = zip::ZipWriter::new(std::fs::File::create(dir.join(file)).unwrap());
        zip.start_file("fabric.mod.json", zip::write::SimpleFileOptions::default())
            .unwrap();
        zip.write_all(manifest.as_bytes()).unwrap();
        zip.finish().unwrap();
    }

    #[test]
    fn missing_fabric_dependency_advice_uses_performance_file_ownership() {
        let game = tempfile::tempdir().unwrap();
        let mods = game.path().join("mods");
        std::fs::create_dir(&mods).unwrap();
        jar(
            &mods,
            "culling.jar",
            r#"{"id":"entityculling","version":"1.5.2","name":"EntityCulling-Fabric"}"#,
        );
        let log = "Incompatible mods found!\n - Mod 'EntityCulling-Fabric' (entityculling) 1.5.2-mc1.19 requires any version of fabric, which is missing!";
        assert!(
            diagnose_exit_in(log, 1, &mods)
                .unwrap()
                .detail
                .contains("Add it from Modrinth")
        );

        crate::storage::save_json(
            &game.path().join("arctic-performance.json"),
            &serde_json::json!({"mods": [{
                "project_id": "NNAgCjsB", "version_id": "R0KPBo5r", "title": "EntityCulling",
                "version_number": "1.5.2-fabric-1.19", "file_name": "culling.jar"
            }]}),
        )
        .unwrap();
        let resolver =
            "Reason: [HARD_DEP_NO_CANDIDATE entityculling 1.5.2-mc1.19 {depends fabric @ [*]}]";
        for log in [log, resolver] {
            let d = diagnose_exit_in(log, 1, &mods).unwrap();
            assert_eq!(
                d.title,
                "Arctic performance mod EntityCulling-Fabric needs fabric"
            );
            assert!(d.detail.contains("On the next launch"));
            assert!(d.fix.is_none());
        }
    }

    /// Do the diagnosis' fix and list the folder afterwards.
    fn apply_off(dir: &Path, d: &Diagnosis) -> Vec<String> {
        let Some(Fix::DisableMods(names)) = &d.fix else {
            panic!("no disable fix");
        };
        crate::crash_fix::disable_named(dir, names).unwrap();
        let mut files: Vec<String> = std::fs::read_dir(dir)
            .unwrap()
            .map(|e| e.unwrap().file_name().to_string_lossy().into_owned())
            .collect();
        files.sort();
        files
    }

    fn tmp(name: &str) -> std::path::PathBuf {
        let d =
            std::env::temp_dir().join(format!("arctic-conflicts-{name}-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&d);
        std::fs::create_dir_all(&d).unwrap();
        d
    }

    /// Crash report #267 (Minecraft 1.21.1): Noisium and its fork Noisiumed both installed; the
    /// fork's Lithium compat mixin could not find its target. Trimmed, with the personal parts out.
    const REPORT_267: &str = include_str!("../tests/fixtures/crash-267-noisiumed.log");

    #[test]
    fn registry_crash_314_outranks_handled_mixins_and_installed_clashes() {
        let report = include_str!("../tests/fixtures/crash-314-registry-sync.log");
        // The full latest.log is unavailable. Simulate the suspected handled startup line;
        // the uploaded report itself contains only the minVersion warning and applied mixins.
        let text = format!(
            "InvalidMixinException: @Mixin target optional.Class was not found alltheleaks.mixins.json:OptionalMixin\n{report}"
        );
        let mods = vec![
            InstalledMod {
                id: "alltheleaks".into(),
                name: "All The Leaks".into(),
                mixins: vec!["alltheleaks.mixins.json".into()],
                ..InstalledMod::default()
            },
            InstalledMod {
                id: "alltheleaks".into(),
                name: "All The Leaks".into(),
                ..InstalledMod::default()
            },
        ];
        assert!(mixin_failure(&text).is_none());
        assert!(diagnose_mixin(&text, &mods).is_none());
        for base in [None, crate::crash::diagnose(&text)] {
            let d = refine(base, &text, &mods).unwrap();
            assert_eq!(d.title, "Forge registry IDs did not sync");
            assert!(d.mods.is_empty());
            assert!(d.fix.is_none());
        }
    }

    #[test]
    fn config_only_mixin_errors_cannot_explain_an_unrelated_crash_report() {
        let text = "InvalidMixinException: @Mixin target optional.Class was not found alltheleaks.mixins.json:OptionalMixin\n\
            MixinTransformerError\nClassNotFoundException: optional.Class\n\
            ---- Minecraft Crash Report ----\nDescription: Initializing game\n\n\
            java.lang.IllegalStateException: An unrelated fatal error\n\
            \tat net.minecraft.client.Minecraft.start(Minecraft.java:459) {re:mixin,pl:mixin:APP:modernfix.mixins.json:StartupMixin}\n\n\
            -- System Details --\n";
        assert!(mixin_failure(text).is_none());
        assert!(crate::crash::diagnose(text).is_none());
        assert!(refine(None, text, &[]).is_none());
    }

    fn duplicate_mods() -> Vec<InstalledMod> {
        ["1.0.0", "1.2.0"]
            .into_iter()
            .map(|version| InstalledMod {
                id: "foo".into(),
                name: "Foo".into(),
                file: format!("foo-{version}.jar"),
                version: version.into(),
                ..InstalledMod::default()
            })
            .collect()
    }

    #[test]
    fn loader_rejection_implicates_the_named_clash() {
        let mods = duplicate_mods();
        let c = &find_conflicts(&mods)[0];
        for text in [
            "net.fabricmc.loader.impl.discovery.ModResolutionException: Duplicate versions for mod ID 'foo': [1.0.0, 1.2.0]",
            "org.quiltmc.loader.api.ModResolutionException: Incompatible mod set!\n - Duplicate mod foo",
            "net.minecraftforge.fml.common.DuplicateModsFoundException\nMod ID: 'foo' from mod files: foo-1.0.0.jar, foo-1.2.0.jar",
            "[main/ERROR] [net.neoforged.fml.loading.UniqueModListBuilder/LOADING]: Found duplicate mods:\n\tMod ID: 'foo' from mod files: foo-1.0.0.jar, foo-1.2.0.jar",
        ] {
            assert!(clash_mattered(text, c, &mods), "{text}");
            assert_eq!(
                refine(None, text, &mods).unwrap().title,
                "Foo is installed twice"
            );
        }
        assert!(!clash_mattered(
            "Loading 10 mods\nDuplicate versions for mod ID 'other': [1, 2]",
            c,
            &mods
        ));
        assert!(!clash_mattered(
            "Incompatible mods found!\n - Mod 'Foo' (foo) 1.0.0 is incompatible with any version of mod 'Bar' (bar), but a matching version is present!",
            c,
            &mods,
        ));
    }

    #[test]
    fn crash_blame_implicates_the_clash_but_an_inventory_does_not() {
        let mods = duplicate_mods();
        let c = &find_conflicts(&mods)[0];
        for text in [
            "---- Minecraft Crash Report ----\nSuspected Mods: Foo (foo)",
            "java.lang.RuntimeException: boom\n\tat knot//example.foo.Client.init(Client.java:42)",
            "---- Minecraft Crash Report ----\nMod File: foo-1.0.0.jar\nFailure message: Failed to initialize",
        ] {
            assert!(clash_mattered(text, c, &mods), "{text}");
        }
        for text in [
            "java.lang.RuntimeException: boom",
            "---- Minecraft Crash Report ----\n\tFabric Mods:\n\t\tfoo: Foo 1.2.0",
            "Reloading ResourceManager: vanilla, foo\n\tat example.foobar.Client.init(Client.java:42)",
            "Duplicate versions for mod ID 'other': [1, 2]\n[main/INFO] Loading 10 mods:\n - foo 1.2.0\nReloading ResourceManager: foo",
            "Duplicate versions for mod ID 'foo': [1, 2]\nReloading ResourceManager: foo",
        ] {
            assert!(!clash_mattered(text, c, &mods), "{text}");
            assert!(refine(None, text, &mods).is_none(), "{text}");
        }
    }

    #[test]
    fn early_loading_requires_positive_evidence_and_no_later_progress() {
        let mods = duplicate_mods();
        let c = &find_conflicts(&mods)[0];
        let loading = "[main/INFO] Loading 10 mods:\n - foo 1.2.0";
        assert!(clash_mattered(loading, c, &mods));
        for progress in [
            "Initializing mods (entrypoint yumi:init)...",
            "Backend library: LWJGL version 3.3.3",
            "OpenGL Renderer: Intel(R) HD Graphics 4000",
            "Reloading ResourceManager: vanilla, foo",
        ] {
            let text = format!("{loading}\n{progress}");
            assert!(!clash_mattered(&text, c, &mods), "{text}");
            assert!(refine(None, &text, &mods).is_none());
        }
        assert!(!clash_mattered("", c, &mods));
    }

    #[test]
    fn an_unrelated_failed_mixin_does_not_blame_a_folder_clash() {
        let mut mods = duplicate_mods();
        mods.push(InstalledMod {
            id: "bar".into(),
            name: "Bar".into(),
            ..InstalledMod::default()
        });
        let text = "Loading 10 mods\nInvalidInjectionException: Critical injection failure in bar.mixins.json:XMixin from mod bar failed";
        let d = refine(None, text, &mods).unwrap();
        assert_eq!(d.title, "Bar failed to change the game");
        assert!(d.fix.is_none());
    }

    #[test]
    fn fork_pairs_and_declared_breaks_also_need_evidence() {
        for (a, b, breaks) in [
            ("noisium", "noisiumed", Vec::new()),
            ("alpha", "beta", vec![("beta".into(), vec!["*".into()])]),
        ] {
            let mods = vec![
                InstalledMod {
                    id: a.into(),
                    name: a.into(),
                    version: "1.0.0".into(),
                    breaks,
                    ..InstalledMod::default()
                },
                InstalledMod {
                    id: b.into(),
                    name: b.into(),
                    version: "1.0.0".into(),
                    ..InstalledMod::default()
                },
            ];
            assert_eq!(find_conflicts(&mods).len(), 1);
            let conflicts = find_conflicts(&mods);
            let c = &conflicts[0];
            assert!(clash_mattered(
                &format!("Incompatible mods found!\n - {a} conflicts with {b}"),
                c,
                &mods,
            ));
            assert!(!clash_mattered(
                &format!("Incompatible mods found!\n - {a} conflicts with other"),
                c,
                &mods,
            ));
            assert!(!clash_mattered(
                &format!("Duplicate versions for mod ID '{a}': [1, 2]"),
                c,
                &mods,
            ));
            let text = format!(
                "Loading 142 mods:\n - {a}\n - {b}\nReloading ResourceManager: vanilla, {a}, {b}"
            );
            assert!(refine(None, &text, &mods).is_none());
        }
    }

    #[test]
    fn report_301_keeps_the_exit_diagnosis_despite_two_kotlin_jars() {
        let dir = tempfile::tempdir().unwrap();
        for version in ["1.13.9+kotlin.2.3.10", "1.14.2+kotlin.2.4.21"] {
            jar(
                dir.path(),
                &format!("fabric-language-kotlin-{version}.jar"),
                &format!(
                    r#"{{"id":"fabric-language-kotlin","name":"Fabric Language Kotlin","version":"{version}"}}"#
                ),
            );
        }
        let text = include_str!("../tests/fixtures/crash-301-kotlin-hang.log");
        assert_eq!(find_conflicts(&scan(dir.path())).len(), 1);
        assert!(diagnose_in(text, dir.path()).is_none());
        let d = diagnose_exit_in(text, -805306369, dir.path()).unwrap();
        assert_eq!(d.title, "Game exited with code -805306369 (0xCFFFFFFF)");
        assert_ne!(d.title, "Fabric Language Kotlin is installed twice");
        assert!(!d.title.contains("resource-pack"));
        assert!(d.detail.contains("hang termination or native failure"));
        assert!(
            d.detail
                .contains("Also found a possible mods-folder clash:")
        );
        assert!(
            d.detail
                .contains("fabric-language-kotlin-1.13.9+kotlin.2.3.10.jar")
        );
        assert!(
            d.detail
                .contains("fabric-language-kotlin-1.14.2+kotlin.2.4.21.jar")
        );
        assert!(d.fix.is_none());

        // A fresh freeze snapshot establishes a hang; the incidental duplicate still stays advice.
        let frozen = format!("{text}\nHang at exit: client hung for 12s; no recovery recorded");
        let d = diagnose_exit_in(&frozen, -805306369, dir.path()).unwrap();
        assert_eq!(d.title, "The game froze and was closed");
        assert!(
            d.detail
                .contains("Also found a possible mods-folder clash:")
        );
        assert!(d.fix.is_none());

        // A silent start and a known native exit also retain their normal explanations.
        // After #65, NTSTATUS exits are diagnosed as a native crash, not a hex-code title.
        let d = diagnose_exit_in("", 1, dir.path()).unwrap();
        assert!(
            d.title
                .starts_with("The game stopped before it wrote anything")
        );
        let d = diagnose_exit_in(text, 0xC0000005_u32 as i32, dir.path()).unwrap();
        assert_eq!(d.title, "Minecraft crashed in native code");
        assert!(d.detail.contains("possible mods-folder clash"));
        assert!(!d.title.contains("installed twice"));

        let d = diagnose_exit_in(
            "Mod 'ModernFix' (modernfix) 5.2 requires version 0.16.10 or later of mod 'Fabric Loader' (fabricloader), but only the wrong version is present: 0.15.11!",
            1,
            dir.path(),
        ).unwrap();
        assert_eq!(d.title, "Fabric Loader is too old for these mods");
        assert_eq!(d.fix, Some(Fix::UpdateLoader));
        assert!(d.detail.contains("possible mods-folder clash"));
    }

    #[test]
    fn report_267_names_the_fork_clash_from_the_log_alone() {
        let text = REPORT_267;
        // The config-only rule identifies the failed mod; refinement still explains its clash.
        let base = crate::crash::diagnose(text).unwrap();
        assert_eq!(base.mods, ["noisiumed"]);
        let d = refine(Some(base), text, &[]).unwrap();
        assert_eq!(d.title, "Noisium and Noisiumed are both installed");
        assert!(d.detail.starts_with(
            "Noisium and Noisiumed are both installed. Noisiumed is a fork of Noisium, so they clash. Keep one of them."
        ));
        assert!(
            d.detail
                .contains("Noisiumed's changes to the game failed to apply")
        );
        assert_eq!(d.fix, Some(Fix::DisableMods(vec!["noisiumed".into()])));
    }

    #[test]
    fn report_267_with_real_jars_switches_off_the_failed_fork_only() {
        let dir = tmp("267");
        jar(
            &dir,
            "noisium.jar",
            r#"{"id":"noisium","name":"Noisium","version":"2.7.0+mc1.21-1.21.1","mixins":["noisium-common.mixins.json"]}"#,
        );
        jar(
            &dir,
            "noisiumed.jar",
            r#"{"id":"noisiumed","name":"Noisiumed","version":"3.0.6-fabric-1.21.1","mixins":["noisiumed-common.mixins.json"]}"#,
        );
        let d = diagnose_in(REPORT_267, &dir).unwrap();
        assert_eq!(d.fix, Some(Fix::DisableMods(vec!["noisiumed".into()])));
        assert_eq!(
            apply_off(&dir, &d),
            vec!["noisium.jar", "noisiumed.jar.disabled"]
        );
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn mixin_failure_is_attributed_by_config_name_when_the_log_has_no_owner() {
        let text = "org.spongepowered.asm.mixin.transformer.throwables.InvalidMixinException: @Mixin target net.minecraft.Foo was not found fancy-core.mixins.json:FooMixin";
        let mods = vec![InstalledMod {
            id: "fancy".into(),
            name: "Fancy".into(),
            ..InstalledMod::default()
        }];
        // `fancy-core.mixins.json` starts with the id `fancy`.
        let d = refine(None, text, &mods).unwrap();
        assert_eq!(d.title, "Fancy failed to change the game");
        assert_eq!(d.mods, vec!["fancy"]);
        assert_eq!(d.fix, None);
    }

    #[test]
    fn forge_config_owner_metadata_refines_the_base_diagnosis() {
        let text = "InjectionError: Critical injection failure in superbaddon.mixins.json:CustomExplosionMixin\nSuspected Mods: LesRaisins Tactical Equipments (lrtactical), Version: 0.4.4";
        let mods = vec![InstalledMod {
            id: "actual_addon_id".into(),
            name: "Superb Addon".into(),
            mixins: vec!["superbaddon.mixins.json".into()],
            ..InstalledMod::default()
        }];
        let d = refine(crate::crash::diagnose(text), text, &mods).unwrap();
        assert_eq!(d.mods, ["actual_addon_id"]);
        assert_eq!(d.title, "Superb Addon failed to change the game");
        assert!(d.detail.contains("Update Superb Addon"));
        let d = refine(crate::crash::diagnose(text), text, &[]).unwrap();
        assert_eq!(d.mods, ["superbaddon"]);
    }

    #[test]
    fn fabric_explicit_owner_cannot_be_overridden_by_config_metadata() {
        let text = include_str!("../tests/fixtures/crash-310-particle-core.log");
        let mut mods = vec![InstalledMod {
            id: "necronomicon".into(),
            name: "Necronomicon".into(),
            mixins: vec!["particle_core.mixins.json".into()],
            ..InstalledMod::default()
        }];
        // The explicit particle_core owner remains authoritative even if it is missing
        // from the scanned inventory and another mod claims its config.
        let d = refine(crate::crash::diagnose(text), text, &mods).unwrap();
        assert_eq!(d.mods, ["particle_core", "sodium"]);
        assert_eq!(d.title, "Particle Core clashes with Sodium");

        mods.extend([
            InstalledMod {
                id: "particle_core".into(),
                name: "Particle Core".into(),
                mixins: vec!["particle_core.mixins.json".into()],
                ..InstalledMod::default()
            },
            InstalledMod {
                id: "sodium".into(),
                name: "Sodium".into(),
                mixins: vec!["sodium.mixins.json".into()],
                ..InstalledMod::default()
            },
        ]);
        let d = refine(crate::crash::diagnose(text), text, &mods).unwrap();
        assert_eq!(d.title, "Particle Core clashes with Sodium");
        assert_eq!(d.mods, ["particle_core", "sodium"]);
        assert!(d.fix.is_none());
    }

    #[test]
    fn report_315_keeps_carpet_owner_with_appleskin_first_in_the_inventory() {
        let text = include_str!("../tests/fixtures/crash-315-carpet.log");
        let mods: Vec<_> = [
            ("appleskin", "AppleSkin"),
            ("carpet", "Carpet"),
            ("cursed_craft", "Cursed Craft"),
            ("lithium", "Lithium"),
        ]
        .into_iter()
        .map(|(id, name)| InstalledMod {
            id: id.into(),
            name: name.into(),
            mixins: vec![format!("{id}.mixins.json")],
            ..InstalledMod::default()
        })
        .collect();
        let d = refine(crate::crash::diagnose(text), text, &mods).unwrap();
        assert_eq!(d.title, "Carpet clashes with Cursed Craft");
        assert_eq!(d.mods, ["carpet", "cursed_craft"]);
        assert!(d.detail.contains("Update or remove Carpet"));
        assert!(d.fix.is_none());

        let dir = tempfile::tempdir().unwrap();
        for m in &mods {
            jar(
                dir.path(),
                &format!("{}.jar", m.id),
                &serde_json::json!({
                    "id": m.id,
                    "name": m.name,
                    "version": "1.0.0",
                    "mixins": m.mixins,
                })
                .to_string(),
            );
        }
        assert_eq!(diagnose_in(text, dir.path()).unwrap(), d);
        assert_eq!(diagnose_exit_in(text, -1, dir.path()).unwrap(), d);
    }

    #[test]
    fn report_310_exit_diagnosis_keeps_the_particle_core_sodium_clash() {
        let dir = tempfile::tempdir().unwrap();
        let text = include_str!("../tests/fixtures/crash-310-particle-core.log");
        let d = diagnose_exit_in(text, -1, dir.path()).unwrap();
        assert_eq!(d.title, "Particle Core clashes with Sodium");
        assert_eq!(d.mods, ["particle_core", "sodium"]);
        assert!(d.detail.contains("Update or remove Particle Core"));
    }

    const REPORT_395: &str = include_str!("../tests/fixtures/crash-395-modmenu.log");

    #[test]
    fn report_395_names_bundled_modmenu_with_appleskin_first() {
        let dir = tempfile::tempdir().unwrap();
        jar(
            dir.path(),
            "appleskin.jar",
            r#"{"id":"appleskin","name":"AppleSkin","version":"3.0.8+mc1.21.11"}"#,
        );
        jar(
            dir.path(),
            "chestesp.jar",
            r#"{"id":"chestesp","version":"1.4.1-MC1.21.10-Fabric","jars":[{"file":"META-INF/jars/modmenu.jar"}]}"#,
        );

        let d = diagnose_exit_in(REPORT_395, 1, dir.path()).unwrap();
        assert_eq!(
            d.title,
            "Mod Menu (bundled in chestesp) failed to change the game"
        );
        assert_eq!(d.mods, ["modmenu", "chestesp"]);
        assert!(d.detail.contains("Update or remove chestesp"));
        assert!(
            d.detail
                .contains("newer Mod Menu build for this Minecraft version")
        );
        assert!(d.fix.is_none());
        assert_eq!(crate::crash::diagnose(REPORT_395), Some(d.clone()));

        let lines: Vec<_> = REPORT_395.lines().collect();
        let report =
            crate::crash::Report::build("1.21.11", "fabric", &d.title, &lines, &[], None, None);
        let failure = mixin_failure_line(REPORT_395).unwrap();
        assert!(
            report
                .log
                .contains(&format!("{}\nmatched: {failure}", d.title))
        );
    }

    #[test]
    fn report_395_explicit_owner_wins_over_an_unrelated_mixin_and_jar_metadata() {
        let text = format!(
            "InvalidMixinException: invalid appleskin.mixins.json:UnrelatedMixin\n{REPORT_395}"
        )
        .replace("mixins.modmenu.json", "title-screen-hooks.json")
        .replace("\t   \\-- modmenu 16.0.0-rc.1", "\t- modmenu 17.0.0");
        let mods = [
            InstalledMod {
                id: "appleskin".into(),
                name: "AppleSkin".into(),
                version: "3.0.8".into(),
                mixins: vec!["title-screen-hooks.json".into()],
                ..InstalledMod::default()
            },
            InstalledMod {
                id: "appleskin".into(),
                version: "3.0.7".into(),
                ..InstalledMod::default()
            },
        ];
        let d = refine(crate::crash::diagnose(&text), &text, &mods).unwrap();
        assert_eq!(d.title, "Mod Menu failed to change the game");
        assert_eq!(d.mods, ["modmenu"]);
        assert_eq!(refine(None, &text, &mods), Some(d));
        assert!(
            mixin_failure_line(&text)
                .unwrap()
                .contains("from mod modmenu")
        );
    }

    #[test]
    fn report_323_clash_uses_explicit_owners_and_installed_display_names() {
        let text = include_str!("../tests/fixtures/crash-323-title-redirect.log");
        let mods = vec![
            InstalledMod {
                id: "mod_id".into(),
                name: "Space Background".into(),
                // Even a declared conflict must not displace the actual redirect clash.
                breaks: vec![("porting_lib_base".into(), vec!["*".into()])],
                ..InstalledMod::default()
            },
            InstalledMod {
                id: "porting_lib_base".into(),
                mixins: vec!["swgc.mixins.json".into()],
                ..InstalledMod::default()
            },
        ];
        let d = refine(crate::crash::diagnose(text), text, &mods).unwrap();
        assert_eq!(d.title, "Arctic Client conflict with Space Background");
        assert_eq!(d.mods, ["mod_id", "arctic"]);
        assert!(d.fix.is_none());
        let dir = tempfile::tempdir().unwrap();
        let d = diagnose_exit_in(text, -1, dir.path()).unwrap();
        assert_eq!(d.title, "Arctic Client conflict with mod_id");
        assert_eq!(d.mods, ["mod_id", "arctic"]);
    }

    #[test]
    fn the_same_mod_twice_switches_off_the_older_copy_by_file() {
        let dir = tmp("dupe");
        jar(
            &dir,
            "foo-1.0.jar",
            r#"{"id":"foo","name":"Foo","version":"1.0.0"}"#,
        );
        jar(
            &dir,
            "foo-1.2.jar",
            r#"{"id":"foo","name":"Foo","version":"1.2.0"}"#,
        );
        jar(
            &dir,
            "bar.jar",
            r#"{"id":"bar","name":"Bar","version":"1.0.0"}"#,
        );
        let d = diagnose_in("net.fabricmc.loader.impl.discovery.ModResolutionException: Duplicate versions for mod ID 'foo': [1.0.0, 1.2.0]", &dir).unwrap();
        assert_eq!(d.title, "Foo is installed twice");
        assert_eq!(d.fix, Some(Fix::DisableMods(vec!["foo-1.0.jar".into()])));
        assert_eq!(
            apply_off(&dir, &d),
            vec!["bar.jar", "foo-1.0.jar.disabled", "foo-1.2.jar"]
        );
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn declared_breaks_and_conflicts_count_only_for_matching_versions() {
        let dir = tmp("breaks");
        jar(
            &dir,
            "a.jar",
            r#"{"id":"alpha","name":"Alpha","version":"1.0.0","breaks":{"beta":"<2.0.0"},"conflicts":{"gamma":["1.x","3.1.0"]}}"#,
        );
        jar(
            &dir,
            "b.jar",
            r#"{"id":"beta","name":"Beta","version":"1.5.0"}"#,
        );
        let rejected = "[main/ERROR]: Incompatible mods found!\n - alpha conflicts with beta";
        let d = diagnose_in(rejected, &dir).unwrap();
        assert_eq!(d.title, "Alpha and Beta can't be used together");
        assert_eq!(d.fix, Some(Fix::DisableMods(vec!["alpha".into()])));
        // A newer Beta is fine, and Gamma 2.0 is outside "1.x".
        jar(
            &dir,
            "b.jar",
            r#"{"id":"beta","name":"Beta","version":"2.0.0"}"#,
        );
        jar(
            &dir,
            "c.jar",
            r#"{"id":"gamma","name":"Gamma","version":"2.0.0"}"#,
        );
        assert!(diagnose_in("java.lang.RuntimeException: boom", &dir).is_none());
        jar(
            &dir,
            "c.jar",
            r#"{"id":"gamma","name":"Gamma","version":"1.4.2"}"#,
        );
        let d = diagnose_in(
            "[main/ERROR]: Incompatible mods found!\n - alpha conflicts with gamma",
            &dir,
        )
        .unwrap();
        assert_eq!(d.title, "Alpha and Gamma can't be used together");
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn a_failed_mixin_picks_which_side_to_switch_off() {
        let dir = tmp("pick");
        jar(
            &dir,
            "a.jar",
            r#"{"id":"alpha","name":"Alpha","version":"1.0.0","breaks":{"beta":"*"}}"#,
        );
        jar(
            &dir,
            "b.jar",
            r#"{"id":"beta","name":"Beta","version":"1.0.0","mixins":[{"config":"beta.mixins.json"}]}"#,
        );
        let text = "InvalidInjectionException: Critical injection failure: @Inject in beta.mixins.json:XMixin from mod beta failed";
        let d = diagnose_in(text, &dir).unwrap();
        assert_eq!(d.fix, Some(Fix::DisableMods(vec!["beta".into()])));
        assert!(
            d.detail
                .contains("Beta's changes to the game failed to apply")
        );
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn other_explanations_and_clean_instances_are_left_alone() {
        let dir = tmp("clean");
        jar(
            &dir,
            "a.jar",
            r#"{"id":"alpha","name":"Alpha","version":"1.0.0"}"#,
        );
        assert!(diagnose_in("java.lang.RuntimeException: boom", &dir).is_none());
        // A real cause in the log wins over a latent clash with no mixin failure.
        jar(
            &dir,
            "n1.jar",
            r#"{"id":"noisium","name":"Noisium","version":"2.3.0"}"#,
        );
        jar(
            &dir,
            "n2.jar",
            r#"{"id":"noisiumed","name":"Noisiumed","version":"3.0.6"}"#,
        );
        let d = diagnose_in("java.lang.OutOfMemoryError: Java heap space", &dir).unwrap();
        assert_eq!(d.title, "Minecraft ran out of memory");
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn version_ranges() {
        assert!(in_range("*", "1.0"));
        assert!(in_range(">=1.2 <2", "1.9.9+build"));
        assert!(!in_range(">=1.2 <2", "2.0.0"));
        assert!(in_range("1.x", "1.4.2"));
        assert!(!in_range("1.x", "2.0"));
        assert!(in_range("<1 || >=3", "3.1"));
        assert!(in_range("^1.2", "1.9") && !in_range("^1.2", "2.0"));
        assert!(in_range("~1.2", "1.2.7") && !in_range("~1.2", "1.3"));
        assert!(in_range("=1.0", "1.0.0"));
        // Unreadable: matches nothing.
        assert!(!in_range("<banana", "1.0"));
    }

    fn replay_mod(version: &str) -> InstalledMod {
        InstalledMod {
            id: "replaymod".into(),
            name: "Replay Mod".into(),
            version: version.into(),
            mixins: vec!["mixins.jgui.json".into()],
            ..InstalledMod::default()
        }
    }

    fn crash_1166(game: &str) -> String {
        format!(
            "[12:00:00] [main/INFO] (FabricLoader) Loading Minecraft {game} with Fabric Loader 0.18.4\n\
             InvalidMixinException: @Mixin target com.mojang.blaze3d.opengl.GlCommandEncoder was not found mixins.render.replaymod.json:Mixin_FixCopyTextureToBuffer_DepthTexture from mod (unknown)\n"
        )
    }

    #[test]
    fn crash_1166_names_replay_mod_and_its_minecraft_version() {
        let text = crash_1166("26.3");
        let mods = [replay_mod("26.2-2.6.27")];
        let d = refine(crate::crash::diagnose(&text), &text, &mods).unwrap();
        assert_eq!(d.title, "Replay Mod is built for Minecraft 26.2, not 26.3");
        assert!(d.detail.contains("26.3 build") && d.detail.contains("remove"));
        assert_eq!(d.mods, ["replaymod"]);
    }

    #[test]
    fn matching_minecraft_version_is_not_a_mismatch() {
        let text = crash_1166("26.2");
        let mods = [replay_mod("26.2-2.6.27")];
        let d = refine(crate::crash::diagnose(&text), &text, &mods).unwrap();
        assert_eq!(d.title, "Replay Mod failed to change the game");
        let text = crash_1166("1.21.1");
        let d = diagnose_mixin(&text, &[replay_mod("1.21-2.6.27")]).unwrap();
        assert_eq!(d.title, "Replay Mod failed to change the game");
    }

    #[test]
    fn plain_semver_is_not_a_minecraft_version() {
        for v in ["2.6.27", "0.6.0", "3.0.6", "5.1-beta", "1.0.0-alpha"] {
            assert_eq!(minecraft_version_of(v), None, "{v}");
        }
        assert_eq!(
            minecraft_version_of("1.8.3+mc1.21.4").as_deref(),
            Some("1.21.4")
        );
        assert_eq!(
            minecraft_version_of("2.0_MC1.20.1").as_deref(),
            Some("1.20.1")
        );
        assert_eq!(minecraft_version_of("1.0-mc26.2").as_deref(), Some("26.2"));
        assert_eq!(
            minecraft_version_of("1.21.4-fabric-1.0").as_deref(),
            Some("1.21.4")
        );
        assert_eq!(minecraft_version_of("beta-26.2-1"), None);
        let text = crash_1166("26.3");
        let d = diagnose_mixin(&text, &[replay_mod("2.6.27")]).unwrap();
        assert_eq!(d.title, "Replay Mod failed to change the game");
    }

    #[test]
    fn stem_segment_owner_prefers_the_longest_id_and_skips_generic_ids() {
        let m = |id: &str| InstalledMod {
            id: id.into(),
            name: id.into(),
            ..InstalledMod::default()
        };
        let mods = [m("replay"), m("replaymod"), m("core")];
        let owner = owner_of(Some("mixins.render.replaymod.json"), None, &mods).unwrap();
        assert_eq!(owner.id, "replaymod");
        let mods = [m("render"), m("core"), m("abc")];
        assert!(owner_of(Some("mixins.foo.render.core.abc.json"), None, &mods).is_none());
        // The prefix rule still goes first.
        let mods = [m("replaymod"), m("render")];
        assert_eq!(
            owner_of(Some("render-replaymod.mixins.json"), None, &mods)
                .unwrap()
                .id,
            "render"
        );
    }

    const MIXIN_VERSION_FIXTURE: &str =
        include_str!("../tests/fixtures/crash-arc-r4dnct-mixin-subsystem-version.log");

    fn version_log(source: &str, frame: &str, coremod: &str) -> String {
        format!(
            "[07:03:01] [main/WARN]: {coremod}\n[07:03:01] [main/INFO]: Loading tweaker org.spongepowered.asm.launch.MixinTweaker from oldmixin-1.0.jar\n{source}\n[07:03:04] [main/WARN]: Mixin config mixins.foo.json requires mixin subsystem version 0.8.5 but 0.7.11 was found. The mixin config will not be applied.\n[07:03:04] [main/INFO]: org.spongepowered.asm.launch.MixinInitialisationError: Required mixin config mixins.foo.json requires mixin subsystem version 0.8.5\n\tat org.spongepowered.asm.mixin.transformer.MixinConfig.checkVersion(MixinConfig.java:417)\n\tat {frame}\n\tat net.minecraft.launchwrapper.Launch.launch(Launch.java:115)\n"
        )
    }

    #[test]
    fn mixin_subsystem_version_fixture_is_diagnosed() {
        let d = crate::crash::diagnose(MIXIN_VERSION_FIXTURE).unwrap();
        assert_eq!(
            d.title,
            "Dynamic Surroundings needs Mixin 0.8, but MalisisCore loaded older Mixin 0.7.11 first"
        );
        assert!(d.detail.contains("MixinBooter"), "{}", d.detail);
        assert!(!d.detail.contains(['\u{2014}', '\u{2013}']));
        assert!(!d.title.contains(['\u{2014}', '\u{2013}']));
        assert_eq!(d.mods, ["Dynamic Surroundings", "MalisisCore"]);
    }

    #[test]
    fn mixin_subsystem_version_unix_source_and_other_mod() {
        let text = version_log(
            "[main/INFO]: SpongePowered MIXIN Subsystem Version=0.7.11 Source=file:/home/u/My%20Games/mods/oldmixin-1.0.jar Service=LaunchWrapper Env=CLIENT",
            "com.example.cool.launch.Setup.add(Setup.java:1)",
            "The coremod Cool Mod (com.example.cool.launch.CoolPlugin) is not signed!",
        );
        let (d, _) = diagnose_mixin_subsystem_version(&text, &[]).unwrap();
        assert_eq!(
            d.title,
            "Cool Mod needs Mixin 0.8.5, but oldmixin-1.0.jar loaded older Mixin 0.7.11 first"
        );
        assert!(d.detail.contains("MixinBooter"));
    }

    #[test]
    fn mixin_subsystem_version_nested_jar_source() {
        let text = version_log(
            "[main/INFO]: SpongePowered MIXIN Subsystem Version=0.7.11 Source=jar:file:/C:/a%20b/mods/outer-2.jar!/META-INF/jars/inner.jar Service=LaunchWrapper",
            "com.example.cool.launch.Setup.add(Setup.java:1)",
            "x",
        );
        let (d, _) = diagnose_mixin_subsystem_version(&text, &[]).unwrap();
        assert!(
            d.title.contains("outer-2.jar loaded older Mixin 0.7.11"),
            "{}",
            d.title
        );
    }

    #[test]
    fn mixin_subsystem_version_falls_back_without_source_line() {
        let text = version_log(
            "",
            "com.example.cool.launch.Setup.add(Setup.java:1)",
            "The coremod Cool Mod (com.example.cool.launch.CoolPlugin) is not signed!",
        );
        let (d, _) = diagnose_mixin_subsystem_version(&text, &[]).unwrap();
        assert_eq!(
            d.title,
            "Cool Mod needs Mixin 0.8.5, but oldmixin-1.0.jar loaded older Mixin 0.7.11 first"
        );
    }

    #[test]
    fn mixin_subsystem_version_names_nothing_it_cannot_identify() {
        let text = "[main/INFO]: org.spongepowered.asm.launch.MixinInitialisationError: Required mixin config mixins.foo.json requires mixin subsystem version 0.8\n\tat org.spongepowered.asm.mixin.transformer.MixinConfig.checkVersion(MixinConfig.java:417)\n\tat net.minecraft.launchwrapper.Launch.launch(Launch.java:115)\n";
        let (d, _) = diagnose_mixin_subsystem_version(text, &[]).unwrap();
        assert_eq!(
            d.title,
            "foo needs Mixin 0.8, but an older Mixin was loaded first"
        );
        assert_eq!(d.mods, ["foo"]);
        let warned = "[main/INFO]: SpongePowered MIXIN Subsystem Version=0.7.11 Source=file:/x/y.dat Service=LaunchWrapper\n".to_owned() + text;
        let (d, _) = diagnose_mixin_subsystem_version(&warned, &[]).unwrap();
        assert_eq!(
            d.title,
            "foo needs Mixin 0.8, but an older Mixin 0.7.11 was loaded first"
        );
    }

    #[test]
    fn mixin_subsystem_version_unknown_coremod_uses_config_name() {
        let text = version_log(
            "[main/INFO]: SpongePowered MIXIN Subsystem Version=0.7.11 Source=file:/m/oldmixin-1.0.jar Service=LaunchWrapper",
            "com.example.cool.launch.Setup.add(Setup.java:1)",
            "The coremod Other (org.other.thing.launch.OtherPlugin) is not signed!",
        );
        let (d, _) = diagnose_mixin_subsystem_version(&text, &[]).unwrap();
        assert!(d.title.starts_with("foo needs Mixin 0.8.5"), "{}", d.title);
    }

    #[test]
    fn mixin_subsystem_version_warning_alone_is_not_diagnosed() {
        let text = MIXIN_VERSION_FIXTURE
            .lines()
            .filter(|l| !l.contains("MixinInitialisationError") && !l.contains("uncaughtException"))
            .collect::<Vec<_>>()
            .join("\n");
        assert!(text.contains("requires mixin subsystem version 0.8 but"));
        assert!(diagnose_mixin_subsystem_version(&text, &[]).is_none());
    }

    #[test]
    fn mixin_subsystem_version_leaves_other_mixin_crashes_alone() {
        let text = "[main/ERROR]: Mixin apply failed foo.mixins.json:BarMixin -> net.minecraft.client.Minecraft: InvalidInjectionException\n";
        assert!(diagnose_mixin_subsystem_version(text, &[]).is_none());
    }
}
