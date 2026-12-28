//! Plain-language explanations for common Minecraft crashes, read from the
//! game log and crash report: missing or wrong-version mods, broken mixins,
//! the wrong Java, running out of memory, graphics drivers.

use std::{
    borrow::Cow,
    path::{Path, PathBuf},
    sync::OnceLock,
    time::SystemTime,
};

use regex::Regex;
use sha2::{Digest, Sha256};

use crate::launch::args::{CUSTOM_MAX_HEAP_SOURCE, heap_size_mb};
use crate::launch::exit_diagnostics::ExitDiagnostics;
use crate::loaders::util::compare_versions;

/// A fix the launcher can do for the player in one click (see `crash_fix`).
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum Fix {
    /// Switch these mods off (names as the log gives them; the files are renamed to
    /// `.jar.disabled`, so the Mods page can switch them back on).
    DisableMods(Vec<String>),
    /// Move the instance's Fabric Loader to the newest stable build.
    UpdateLoader,
}

/// What went wrong, for people rather than stack traces.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Diagnosis {
    pub title: String,
    pub detail: String,
    /// Mods involved (names or ids), if the logs say.
    pub mods: Vec<String>,
    /// A game or loader library could not load: check its files on the next start.
    pub repair: bool,
    /// What the launcher can do about it, if anything.
    pub fix: Option<Fix>,
}

/// Whether this diagnosis is the "earlier mixin injection failure" one, recognised by its marker
/// sentence rather than its title.
fn is_earlier_mixin(d: &Diagnosis) -> bool {
    d.detail
        .contains(crate::crash_conflicts::EARLIER_MIXIN_MARKER)
}

pub const IRIS_SHADER_LOADING_TITLE: &str =
    "The game was closed while Iris was loading a shader pack";
pub const IRIS_SHADER_LOADING_DETAIL: &str = "Shader packs can take a while to load, especially on slower graphics cards. Give Iris time to finish or try a lighter shader pack.";

impl Diagnosis {
    /// "This rule matched but has nothing to say": keep looking.
    fn none() -> Self {
        Self::new("", "", Vec::new())
    }

    pub(crate) fn new(
        title: impl Into<String>,
        detail: impl Into<String>,
        mods: Vec<String>,
    ) -> Self {
        Self {
            title: title.into(),
            detail: detail.into(),
            mods,
            repair: false,
            fix: None,
        }
    }
}

/// A pack this big (mods in its folder)…
const BIG_PACK_MODS: usize = 80;
/// …with less memory than this hardly gets through the loader reading its mods.
const BIG_PACK_LEAST_MB: u32 = 3 * 1024;
const CUSTOM_JAVA_FIX: &str =
    "If you set custom Java, turn it off for this instance or in Settings to use Arctic's runtime.";
const JAVA_8_MISMATCH_TITLE: &str = "This version needs Java 8, but is running on Java";

/// The last `-Xmx` in how Java was started, in MiB.
pub fn max_memory_mb(java: &str) -> Option<u32> {
    let flags = java.lines().rev().find_map(java_summary_parts);
    let flag = flags
        .map_or(java, |(_, flags)| flags)
        .split_whitespace()
        .rev()
        .find_map(|w| w.strip_prefix("-Xmx"))?;
    heap_size_mb(flag)
}

fn java_summary_parts(line: &str) -> Option<(&str, &str)> {
    let (java, flags) = line.strip_prefix("Java ")?.split_once(", flags: ")?;
    let flags = flags.split_once(" | classpath:").map_or(flags, |(f, _)| f);
    Some((java, flags))
}

fn custom_max_memory_mb(text: &str) -> Option<u32> {
    let (java, flags) = text.lines().rev().find_map(java_summary_parts)?;
    let mut sizes = flags
        .split_whitespace()
        .rev()
        .filter_map(|w| w.strip_prefix("-Xmx"));
    let effective = sizes.next()?;
    // Older Arctic summaries start with the launcher's heap flag and append the custom one.
    if java.ends_with(CUSTOM_MAX_HEAP_SOURCE) || sizes.next().is_some() {
        return heap_size_mb(effective);
    }
    None
}

/// A big pack that got too little memory (the computer has little to give): what to tell the
/// player before it starts, or `None` when the memory is enough.
pub fn memory_warning(given_mb: u32, mods: usize, total_mb: Option<u64>) -> Option<String> {
    if mods < BIG_PACK_MODS || given_mb >= BIG_PACK_LEAST_MB {
        return None;
    }
    let gb = |mb: u64| format!("{:.1} GB", mb as f64 / 1024.0);
    let computer = total_mb.map_or_else(String::new, |t| format!(" (this computer has {})", gb(t)));
    Some(format!(
        "Minecraft is starting with {}{computer} for {mods} mod files. A large modpack may need more memory. If it runs out, try fewer mods or close other programs.",
        gb(u64::from(given_mb))
    ))
}

const WINE_TITLE: &str = "Running under Wine/Winlator isn't supported";

/// The log shows the game running through Wine, Winlator or Box64 (Windows emulation, usually on
/// Android) rather than on Windows itself. A GPU name (Turnip, Adreno) alone is not a signal:
/// Arctic runs natively on Android and on Snapdragon Windows laptops.
fn under_wine(text: &str) -> bool {
    static WINE: OnceLock<Regex> = OnceLock::new();
    WINE.get_or_init(|| {
        Regex::new(
            r"(?i)winlator|\bwineprefix\b|\bwine[a-z_]*=|\bwine(?:64)?-\d|wine-(?:staging|proton|ge)|\bbox64\b|ntdll\.so",
        )
        .expect("wine pattern")
    })
    .is_match(text)
}

/// The launcher's own last library check found nothing to fetch again: every file passed its hash.
fn files_verified(text: &str) -> bool {
    // Only the current launch counts: a log can hold earlier launches, each with its own check.
    let text = text.rfind("──── Launching ").map_or(text, |i| &text[i..]);
    static CHECK: OnceLock<Regex> = OnceLock::new();
    CHECK
        .get_or_init(|| {
            Regex::new(r"library check: [1-9]\d* checksummed[^\n]*?, 0 fetched again")
                .expect("library check pattern")
        })
        .is_match(text)
}

/// Most crashes print one of these; each is a regex and what it means.
struct Rule {
    pattern: &'static str,
    explain: fn(&regex::Captures, &str) -> Diagnosis,
}

pub const COOKIE_REQUEST_TITLE: &str = "The server runs a different Minecraft version";
pub const COOKIE_REQUEST_DETAIL: &str = "The server sent a packet this Minecraft version can't read (cookie_request), which usually means it runs a different version. Pick the server's Minecraft version in the launcher and join again.";

const OUT_OF_MEMORY: &str = r"java\.lang\.OutOfMemoryError";
const LINKAGE_ERROR: &str = r"java\.lang\.(NoSuchMethodError|NoSuchFieldError|NoClassDefFoundError|ClassNotFoundException|AbstractMethodError)";

/// Checked in order: the most specific causes first. `collect` and `fabric_missing_dependencies` rely on
/// the missing-dependency rule being the first.
const RULES: &[Rule] = &[
    Rule {
        // Fabric: "- Mod 'Sodium Extra' (sodium-extra) 0.5 requires any version of fabric-api, which is missing!"
        pattern: r"Mod '([^']+)' \(([^)]+)\) \S+ requires (?:any version|version [^,]+?) of ([\w\-.]+), which is missing",
        explain: |c, text| {
            if let Some(found) = left_out_or_old_loader(text) {
                return found;
            }
            let missing = collect(text, 3);
            let needs = missing.join(", ");
            Diagnosis::new(
                format!("A mod needs {needs}"),
                format!(
                    "{} needs {needs}, which isn't installed. Add it from Modrinth in the instance's Mods page.",
                    &c[1]
                ),
                missing,
            )
        },
    },
    Rule {
        // A 1.20.5+ client reads a server login packet it has no decoder for: the server runs another version.
        // "io.netty.handler.codec.DecoderException: Failed to decode packet 'clientbound/minecraft:cookie_request'"
        pattern: r"Failed to decode packet 'clientbound/minecraft:cookie_request'",
        explain: |_, _| Diagnosis::new(COOKIE_REQUEST_TITLE, COOKIE_REQUEST_DETAIL, Vec::new()),
    },
    Rule {
        // JVM entry points: this fails before the loader can report an uncaught exception.
        pattern: r"(?:Could not find or load main class|ClassNotFoundException:) (net\.fabricmc\.loader\.(?:impl\.)?launch\.knot\.KnotClient|org\.quiltmc\.loader\.impl\.launch\.knot\.KnotClient|cpw\.mods\.bootstraplauncher\.BootstrapLauncher|cpw\.mods\.modlauncher\.Launcher|net\.minecraft\.launchwrapper\.Launch)(?:\s|$)",
        explain: |c, text| {
            let loader = if c[1].starts_with("net.fabricmc.") {
                "Fabric"
            } else if c[1].starts_with("org.quiltmc.") {
                "Quilt"
            } else if c[1].starts_with("net.minecraft.launchwrapper.") {
                "Forge"
            } else {
                "Forge/NeoForge"
            };
            if under_wine(text) {
                return Diagnosis::new(
                    WINE_TITLE,
                    format!(
                        "Java couldn't load the {loader} loader's main class ({}) while the game runs under Wine/Winlator (Windows emulation, for example on Android). That setup isn't supported: the launcher can't start the game there. Use Arctic on Windows, macOS or Linux directly.",
                        &c[1]
                    ),
                    Vec::new(),
                );
            }
            if files_verified(text) {
                // Every file passed its checksum at the last check: repairing again changes nothing.
                return Diagnosis::new(
                    format!("The {loader} loader couldn't start"),
                    format!(
                        "Java couldn't load the {loader} loader's main class ({}), but the game's files were checked and none is damaged. Please send the report.",
                        &c[1]
                    ),
                    Vec::new(),
                );
            }
            Diagnosis {
                repair: true,
                ..Diagnosis::new(
                    format!("A game file was damaged (the {loader} loader)"),
                    format!(
                        "Java couldn't load the {loader} loader's main class ({}). Arctic will repair it on the next Play.",
                        &c[1]
                    ),
                    Vec::new(),
                )
            }
        },
    },
    Rule {
        pattern: r"(?is)SDL3\.dll.{0,1500}(?:error code\s*=\s*1114|DLL init.*failed)",
        explain: |_, _| {
            Diagnosis::new(
                "SDL could not initialize the graphics driver",
                "Windows returned ERROR_DLL_INIT_FAILED (1114) while loading SDL3.dll. Try turning off Settings → High-performance GPU, then restart the game. An old graphics driver can also cause this; update it from the graphics vendor.",
                Vec::new(),
            )
        },
    },
    Rule {
        // Forge 1.20.x early loading window (fmlearlydisplay): glGetString finds no GL context.
        // Any vendor can hit this; only an old driver in the diagnostics line is blamed.
        pattern: r"(?is)No context is current.{0,3000}(?:fmlearlydisplay|DisplayWindow\.initRender)|(?:fmlearlydisplay|DisplayWindow\.initRender).{0,3000}No context is current",
        explain: |_, text| forge_early_window_diagnosis(text),
    },
    Rule {
        pattern: r"OpenGL is not supported: Could not retrieve OpenGL functions",
        explain: |_, _| {
            Diagnosis::new(
                "OpenGL functions are unavailable",
                "The graphics backend could not load OpenGL functions. On Linux/XWayland, check that the GPU's OpenGL driver and XWayland GL support are installed and working; try another desktop session or update the graphics driver.",
                Vec::new(),
            )
        },
    },
    Rule {
        // Fatal Java module conflicts take precedence over Connector's earlier resolver hints.
        pattern: r"java\.lang\.module\.ResolutionException: Modules (\S+) and (\S+) export package (\S+) to module \S+",
        explain: |c, _| split_package(&c[1], &c[2], &c[3]),
    },
    Rule {
        pattern: r"java\.lang\.module\.ResolutionException: Module \S+ reads package (\S+) from both (\S+) and (\S+)",
        explain: |c, _| split_package(&c[2], &c[3], &c[1]),
    },
    Rule {
        // Fabric: "- Mod 'ModernFix' (modernfix) 5.2 requires version 0.16.10 or later of mod 'Fabric Loader' (fabricloader), but only the wrong version is present: 0.15.11!"
        pattern: r"Mod '([^']+)' \([^)]+\) \S+ requires (?:any version|version) (.+?) of (?:mod )?'[^']+' \(fabricloader\), but only the wrong version is present: ([^!\s]+)",
        explain: |c, text| {
            static LOADER: OnceLock<Regex> = OnceLock::new();
            let re = LOADER.get_or_init(|| Regex::new(
                r"Mod '([^']+)' \([^)]+\) \S+ requires [^\r\n]*? \(fabricloader\), but only the wrong version is present"
            ).unwrap());
            let mut names = Vec::new();
            for m in re.captures_iter(text) {
                if !names.iter().any(|name| name == &m[1]) {
                    names.push(m[1].to_owned());
                }
            }
            let also = also_update(text, &resolver_updates(text), Some("fabricloader"));
            Diagnosis {
                fix: Some(Fix::UpdateLoader),
                ..Diagnosis::new(
                    "Fabric Loader is too old for these mods",
                    format!(
                        "{} need {} of Fabric Loader, but this instance has {}. Update Fabric Loader in the instance's settings (Loader), or remove those mods.{also}",
                        names.join(", "),
                        &c[2],
                        &c[3]
                    ),
                    names,
                )
            }
        },
    },
    Rule {
        // Resolver conflicts must win over dependency and replacement hints, even in translated logs.
        pattern: r"NEG_HARD_DEP \S+ \S+ \{breaks \S+ @",
        explain: |_, text| {
            let re = Regex::new(r"NEG_HARD_DEP (\S+) \S+ \{breaks (\S+) @")
                .expect("resolver conflict pattern is valid");
            let names = Regex::new(r"(?:Mod|mod) '([^']+)' \(([^)]+)\)")
                .expect("mod display name pattern is valid");
            let name = |id: &str| {
                names
                    .captures_iter(text)
                    .find(|c| &c[2] == id)
                    .map_or_else(|| id.to_owned(), |c| c[1].to_owned())
            };
            resolver_causes(text)
                .find_map(|line| {
                    re.captures(line).map(|c| {
                        let first = name(&c[1]);
                        let second = name(&c[2]);
                        if let Some(d) = managed_version_mismatch(&first, &second) {
                            return d;
                        }
                        Diagnosis::new(
                            format!("{first} and {second} don't work together"),
                            format!("{first} doesn't work alongside {second}. Remove one of them."),
                            vec![first, second],
                        )
                    })
                })
                .unwrap_or_else(Diagnosis::none)
        },
    },
    Rule {
        // Fabric: "- Mod 'X' (x) 1.0 is incompatible with any version of mod 'Y' (y), but a matching version is present"
        pattern: r"Mod '([^']+)' \(([^)]+)\) \S+ is incompatible with [^']*'([^']+)'",
        explain: |c, text| {
            // Often the clash is only an old version of one of them, and the loader says which to update.
            let hint = update_hint(text).map_or_else(String::new, |h| {
                format!(" Fabric Loader suggests: {h}. Otherwise remove one of them.")
            });
            if let Some(d) = managed_version_mismatch(&c[1], &c[3]) {
                return d;
            }
            Diagnosis::new(
                format!("{} and {} don't work together", &c[1], &c[3]),
                if hint.is_empty() {
                    format!(
                        "{} doesn't work alongside {}. Remove one of them.",
                        &c[1], &c[3]
                    )
                } else {
                    format!(
                        "{} doesn't work alongside this version of {}.{hint}",
                        &c[1], &c[3]
                    )
                },
                vec![c[1].to_owned(), c[3].to_owned()],
            )
        },
    },
    Rule {
        // A mod built for a newer Java than the game runs (crash #1198, better_fight on 1.16.5):
        //  "HARD_DEP better_fight 1.1.6 {depends java @ [>=16]}"
        //  "Mod 'Better Fight' (better_fight) 1.1.6 requires version 16 or later of 'Java' (java), but only the wrong version is present: 8!"
        pattern: r"\{depends java @|requires [^\r\n]*? of (?:(?:mod )?'[^'\r\n]*' \(java\)|java), but only the wrong version is present",
        explain: |_, text| java_mismatch(text),
    },
    Rule {
        // Fabric's resolver also logs this in English whatever language the game runs in (the quoted
        // "Mod 'X' ... requires" lines above are translated, and then match nothing):
        //  "Reason: [HARD_DEP nuit_interop 1.0.0-beta.5 {depends nuit @ [1.0.0-beta.5]}, HARD_DEP macos_fix 1.16+1.21.11 {depends minecraft @ [<26.1]}]"
        //  "Fix: add [], remove [], replace [[nuit 1.0.0-beta.4] -> add:nuit 1.0.0-beta.5 ([[1.0.0-beta.5,1.0.0-beta.5]])]"
        pattern: r"HARD_DEP(?:_NO_CANDIDATE)? \S+ \S+ \{depends \S+ @",
        explain: |_, text| resolution_log(text),
    },
    Rule {
        // Fabric: "... requires version 1.21.4 of minecraft, but only the wrong version is present: 1.21.6!"
        pattern: r"Mod '([^']+)' \(([^)]+)\) \S+ requires (?:version )?([^,]+?) of (minecraft|java|fabricloader), but only the wrong version is present: ([^!\s]+)",
        explain: |c, _| {
            let what = match &c[4] {
                "minecraft" => "Minecraft",
                "java" => "Java",
                _ => "Fabric Loader",
            };
            Diagnosis::new(
                format!("{} is for a different {what} version", &c[1]),
                format!(
                    "{} needs {what} {}, but this instance has {}. Update the mod or remove it.",
                    &c[1], &c[3], &c[5]
                ),
                vec![c[1].to_owned()],
            )
        },
    },
    Rule {
        // Fabric: "- Mod 'Better Block Entities' (betterblockentities) 1.2 requires version 0.8.12 or later of mod 'Sodium' (sodium), but only the wrong version is present: 0.6.13+mc1.21.1!"
        // (the Minecraft and Fabric Loader versions are handled above): the other mod is simply too old.
        pattern: r"Mod '([^']+)' \(([^)]+)\) \S+ requires (?:any version|version) (.+?) of (?:mod )?'([^']+)' \(([^)]+)\), but only the wrong version is present: ([^!\s]+)",
        explain: |c, text| {
            let hint = update_hint(text)
                .map_or_else(String::new, |h| format!(" Fabric Loader suggests: {h}."));
            Diagnosis::new(
                format!("{} is too old for {}", &c[4], &c[1]),
                format!(
                    "{} needs {} of {}, but this instance has {}. Update {} (from the instance's Mods page), or remove {}.{hint}",
                    &c[1], &c[3], &c[4], &c[6], &c[4], &c[1]
                ),
                vec![c[1].to_owned(), c[4].to_owned()],
            )
        },
    },
    Rule {
        pattern: r"(?i)found (?:\d+ )?duplicate(?:d)? mods?|Duplicate mods? found|is provided by (?:both|multiple)",
        explain: |_, _| {
            Diagnosis::new(
                "The same mod is installed twice",
                "Two files provide the same mod (often an old and a new version). Keep only the newest one.",
                Vec::new(),
            )
        },
    },
    Rule {
        // One of Arctic's own mixins missed a required injection: name it, ahead of the missing
        // class that follows from it ("A mod is for a different version").
        pattern: crate::crash_conflicts::ARCTIC_INJECTION_FAILURE,
        explain: |_, text| {
            crate::crash_conflicts::diagnose_arctic_injection(text).unwrap_or_else(Diagnosis::none)
        },
    },
    Rule {
        // Fabric's root injection failure owns the blame, ahead of outer Mixin errors.
        pattern: crate::crash_conflicts::EXPLICIT_MIXIN_FAILURE_PATTERN,
        explain: |_, text| {
            crate::crash_conflicts::diagnose_mixin(text, &[]).unwrap_or_else(Diagnosis::none)
        },
    },
    Rule {
        // Fabric: "Mixin apply for mod sodium failed sodium.mixins.json:..."
        pattern: crate::crash_conflicts::FABRIC_MIXIN_APPLY_FAILURE,
        explain: broken_mod,
    },
    Rule {
        pattern: crate::crash_conflicts::MIXIN_APPLY_FAILURE,
        explain: broken_mod,
    },
    Rule {
        // Forge/NeoForge and generic Mixin failures often name only the config.
        pattern: crate::crash_conflicts::MIXIN_CONFIG_PATTERN,
        explain: |_, text| {
            crate::crash_conflicts::diagnose_mixin(text, &[]).unwrap_or_else(Diagnosis::none)
        },
    },
    Rule {
        pattern: r"MixinTransformerError|MixinPreProcessorStandard|MixinApplicatorStandard",
        explain: |_, text| {
            if crate::crash_conflicts::preprocessing_class_failure(text) {
                crate::crash_conflicts::diagnose_mixin(text, &[]).unwrap_or_else(|| {
                    Diagnosis::new(
                        "A mod's mixin failed to apply",
                        "A mod's mixin failed while resolving a class. Update your mods, or report this crash to the mod author.",
                        Vec::new(),
                    )
                })
            } else {
                Diagnosis::none()
            }
        },
    },
    Rule {
        pattern: r"class file version (\d+)\.\d+\).*?class file versions up to (\d+)\.\d+",
        explain: |c, _| {
            let java = |v: &str| v.parse::<u32>().map_or(0, |v| v.saturating_sub(44));
            Diagnosis::new(
                format!("This needs Java {}", java(&c[1])),
                format!(
                    "Something here was built for Java {}, but the game runs on Java {}. Clear the instance's custom Java so Arctic picks the right one.",
                    java(&c[1]),
                    java(&c[2])
                ),
                Vec::new(),
            )
        },
    },
    Rule {
        // A runtime too old for a flag it was given (Java 9+ modules, 16+ native access): a custom
        // Java too old for this version (crash #860: Java 8 set for 26.3). Only when the diagnosed
        // major is known and really below the flag's minimum, so a fine Java never gets blamed.
        pattern: r"Unrecognized option: --(enable-native-access|add-opens|add-exports|add-modules)\b",
        explain: |c, text| {
            let minimum = if &c[1] == "enable-native-access" {
                16
            } else {
                9
            };
            match launch_java_major(text) {
                Some(major) if major < minimum => Diagnosis::new(
                    format!("This version needs a newer Java than Java {major}"),
                    CUSTOM_JAVA_FIX,
                    Vec::new(),
                ),
                _ => Diagnosis::none(),
            }
        },
    },
    Rule {
        // Not the heap: a thread ran out of its own stack (endless recursion in a mod, or a driver).
        pattern: r"OutOfMemoryError: Out of stack space|java\.lang\.StackOverflowError",
        explain: |_, text| {
            let vulkan = text.contains("net.vulkanmod") || text.contains("vulkanmod");
            Diagnosis::new(
                "The game ran out of stack space",
                if vulkan {
                    "A part of the game went in circles until its thread's stack was full. That isn't RAM: more memory won't help. VulkanMod is in this game; update it and the graphics driver, or play without it."
                } else {
                    "A part of the game went in circles until its thread's stack was full. That isn't RAM: more memory won't help. A mod is usually behind it; try updating your mods."
                },
                Vec::new(),
            )
        },
    },
    Rule {
        // The system couldn't give Java the memory it was told to take (Windows: the paging file is
        // too small for it; "errno=1455").
        pattern: JVM_MEMORY_FAILURE,
        explain: |_, text| {
            let mut detail = "Minecraft was told to take more memory than this computer could give it. Lower the Maximum in Settings → Memory (or the instance's own setting), or close other programs.".to_owned();
            if paging_file_full(text) {
                detail.push_str(
                    " Windows' paging file is full: close other programs, let Windows manage the page file size, or restart the PC.",
                );
            }
            Diagnosis::new(MEMORY_SETTING_TITLE, detail, Vec::new())
        },
    },
    Rule {
        // VulkanMod (or the Vulkan driver under it) failed: a lost device, no swap chain, its own bugs.
        pattern: r"VK_ERROR_[A-Z_]+|at net\.vulkanmod\.|No GLCapabilities instance set for the current thread",
        explain: |c, text| {
            if !(c[0].starts_with("VK_ERROR") || text.contains("vulkanmod")) {
                return Diagnosis::none();
            }
            // 26.x renders through Vulkan itself: a Vulkan error without VulkanMod (its mod id and
            // package are "vulkanmod") is the driver under the game's own renderer (crash #1034:
            // VK_ERROR_DEVICE_LOST, no VulkanMod installed).
            if !text.contains("vulkanmod") {
                return Diagnosis::new(
                    "The graphics driver failed",
                    format!(
                        "The graphics driver stopped working under the game's Vulkan renderer ({}). Update your graphics driver; if it keeps happening, close other programs using the graphics card and lower the video settings.",
                        &c[0]
                    ),
                    Vec::new(),
                );
            }
            // A window it can't draw to: usually the wrong one of two graphics cards.
            let card = Regex::new(r"Backend API: Vulkan [\d.]+, (\w+)")
                .ok()
                .and_then(|re| re.captures(text).map(|v| v[1].to_owned()));
            let hint = match card {
                Some(card) if text.contains("Failed to create swap chain") => format!(
                    " VulkanMod used the {card} graphics card, which can't show this window: on a computer with two cards, pick the other one in VulkanMod's video settings (Device)."
                ),
                _ => String::new(),
            };
            let code = if c[0].starts_with("VK_ERROR") {
                format!(" ({})", &c[0])
            } else {
                String::new()
            };
            Diagnosis::new(
                "VulkanMod crashed",
                format!(
                    "VulkanMod or the graphics driver under it failed{code}.{hint} Update your graphics driver and VulkanMod, or remove VulkanMod to play with the game's own renderer."
                ),
                vec!["vulkanmod".into()],
            )
        },
    },
    Rule {
        pattern: OUT_OF_MEMORY,
        explain: |_, text| {
            let detail = match custom_max_memory_mb(text) {
                Some(mb) => format!(
                    "Custom JVM arguments limit Minecraft's heap to {mb} MB. Remove the custom -Xmx flags to use the launcher's memory setting, or raise the last one if your computer has enough memory."
                ),
                None => "Give it more memory in Settings → Memory (or the instance's own setting), or use fewer or lighter mods and resource packs.".into(),
            };
            Diagnosis::new("Minecraft ran out of memory", detail, Vec::new())
        },
    },
    Rule {
        pattern: r"Could not reserve enough space for|Invalid maximum heap size",
        explain: |_, _| {
            Diagnosis::new(
                "Too much memory for this PC",
                "Java couldn't set aside the memory Minecraft asked for. Lower it in Settings → Memory.",
                Vec::new(),
            )
        },
    },
    Rule {
        // The crashing frame of a native crash ("# C  [nvoglv64.dll+0x1234]"), not
        // any mention: Sodium logs the driver's file at every start.
        pattern: r"(?im)^#\s*C\s+\[(atio6axx|atioglxx|atig6pxx|amdxc64|nvoglv64|nvoglv32|ig\w*icd(?:32|64))\.dll",
        explain: |c, _| {
            let vendor = match c[1].to_ascii_lowercase().as_str() {
                d if d.starts_with("nv") => "NVIDIA",
                d if d.starts_with("ig") => "Intel",
                _ => "AMD",
            };
            Diagnosis::new(
                "The graphics driver crashed",
                format!(
                    "The crash happened inside the {vendor} graphics driver. Update it from {vendor}'s website; shader packs or overlays can also trigger this."
                ),
                Vec::new(),
            )
        },
    },
    Rule {
        pattern: r"(?i)Pixel format not accelerated|driver does not appear to support OpenGL|GLFW error 6554[23]|Failed to create (?:the )?window",
        explain: |_, _| {
            Diagnosis::new(
                "OpenGL isn't available",
                "Minecraft couldn't start its graphics. Install your graphics card's driver (Windows' basic display driver doesn't support OpenGL).",
                Vec::new(),
            )
        },
    },
    Rule {
        // Fabric/Forge crash reports name suspects.
        pattern: r"Suspected Mods?:([^\r\n]*)",
        explain: |c, text| {
            let mut mods = Vec::new();
            let first = c.get(1).expect("suspected mods capture");
            for (index, line) in std::iter::once(first.as_str())
                .chain(
                    text[c.get(0).expect("suspected mods match").end()..]
                        .lines()
                        .skip(1),
                )
                .enumerate()
            {
                let entry = line.trim();
                // The header may be empty; subsequent blank lines end the list.
                if (index != 0 && (entry.is_empty() || !line.starts_with(char::is_whitespace)))
                    || entry.starts_with("Stacktrace:")
                {
                    break;
                }
                if entry.starts_with("at ") {
                    continue;
                }
                // Forge entries include ", Version: ..."; that comma isn't a separator.
                let entries: Vec<&str> = if entry.contains(", Version:") {
                    vec![entry]
                } else {
                    entry.split(',').collect()
                };
                for name in entries {
                    let name = name.trim();
                    if !name.is_empty()
                        && !name.eq_ignore_ascii_case("none")
                        && !name.contains("Unknown")
                        && !crate::crash_suspect::is_base_entry(name)
                        && !mods.iter().any(|m| m == name)
                    {
                        mods.push(name.to_owned());
                    }
                }
            }
            if mods.is_empty() {
                return Diagnosis::none();
            }
            Diagnosis::new(
                format!("Probably caused by {}", mods.join(", ")),
                "The crash report points at these mods. Try updating them, or remove them to check.",
                mods,
            )
        },
    },
    Rule {
        // A mod's entrypoint touched rendering before the GPU device exists (crash #1206). The
        // failed class initializer then surfaces as a NoClassDefFoundError that would otherwise
        // read as "A mod is for a different version".
        pattern: EARLY_GET_DEVICE,
        explain: |_, text| early_render_diagnosis(text),
    },
    Rule {
        // A class of the game's or loader's own libraries can't be found. Damaged or unreadable
        // files are possible, but the exception alone does not prove corruption or low memory.
        // "NoClassDefFoundError: org/spongepowered/asm/mixin/throwables/MixinError" from Fabric's
        // Mixin bootstrap, before any mod runs.
        pattern: r"(?:NoClassDefFoundError|ClassNotFoundException):? ((?:org[./]spongepowered[./]asm|org[./]objectweb[./]asm|net[./]fabricmc[./]loader|org[./]quiltmc[./]loader|cpw[./]mods|net[./]minecraftforge[./]fml|net[./]neoforged[./]fml|org[./]lwjgl|com[./]mojang[./](?:blaze3d|authlib|brigadier|datafixers|logging|serialization))[\w./$]*)",
        explain: |c, _| Diagnosis {
            repair: true,
            ..Diagnosis::new(
                "A game library couldn't be loaded",
                format!(
                    "Part of Minecraft or its mod loader couldn't be read ({}). The next time you press Play, Arctic checks the game's files (fetching fresh copies of damaged ones) and starts this instance without its start-up speed-ups. If it happens again, please send the report.",
                    c[1].replace('/', ".")
                ),
                Vec::new(),
            )
        },
    },
    Rule {
        pattern: r"(?:NoClassDefFoundError|ClassNotFoundException):[ \t]+(net[./]fabricmc[./]fabric[./]api[./][\w./$]+)",
        explain: missing_fabric_api_class,
    },
    Rule {
        pattern: r"java\.lang\.(?:NoClassDefFoundError|ClassNotFoundException):[ \t]+([\w$]+(?:[./][\w$]+)+)",
        explain: missing_recommended_dependency,
    },
    Rule {
        pattern: LINKAGE_ERROR,
        explain: |_, _| {
            Diagnosis::new(
                "A mod is for a different version",
                "A mod is calling code that isn't there: it's probably made for another Minecraft version or needs a different version of another mod. Update your mods.",
                Vec::new(),
            )
        },
    },
    Rule {
        pattern: r"EXCEPTION_ACCESS_VIOLATION",
        explain: |_, _| {
            Diagnosis::new(
                "Minecraft crashed in native code",
                "Usually a graphics driver, an overlay (recording or FPS tools) or antivirus. Update your graphics driver and try without overlays.",
                Vec::new(),
            )
        },
    },
];

const EARLY_GET_DEVICE: &str = r"getDevice\(\) before it was initialized";

/// The entrypoint class (and whether the frames look injected) when a `getDevice()` failure
/// trace goes through a mod's `onInitialize*` via `invokeEntrypoints`.
fn early_render_diagnosis(text: &str) -> Diagnosis {
    static FRAME: OnceLock<Regex> = OnceLock::new();
    let frame =
        FRAME.get_or_init(|| Regex::new(r"\bat (?:[\w.$-]+//)?([\w$.]+)\.([\w$<>]+)\(").unwrap());
    let mut found = None;
    let mut start = 0;
    while let Some(at) = text[start..].find("before it was initialized") {
        let from = start + at;
        start = from + 1;
        let window: Vec<&str> = text[from..].lines().skip(1).take(120).collect();
        let Some(end) = window.iter().position(|l| l.contains("invokeEntrypoints")) else {
            continue;
        };
        let trace = &window[..end];
        // Only the frames of this one trace: stop at the next report section.
        if trace.iter().any(|l| l.contains("---- ")) {
            continue;
        }
        let entry = trace
            .iter()
            .rev()
            .find_map(|l| frame.captures(l))
            .filter(|c| c[2].starts_with("onInitialize"))
            .map(|c| c[1].to_owned());
        let strange = trace.iter().any(|l| {
            l.contains("Native Method")
                || l.chars().any(|c| c.is_control() && c != '\t' && c != '\r')
        });
        match entry {
            Some(entry) => {
                let short = entry.split('.').any(|s| s.len() == 1);
                found = Some((entry, strange || short));
            }
            None if strange => found = Some((String::new(), true)),
            None => continue,
        }
        break;
    }
    let Some((entry, injected)) = found else {
        return Diagnosis::none();
    };
    let who = if entry.is_empty() {
        "A mod".to_owned()
    } else {
        format!("A mod (entrypoint {entry})")
    };
    let note = if injected {
        " It looks like an injected or cheat client."
    } else {
        ""
    };
    Diagnosis::new(
        "A mod touches rendering too early during startup",
        format!(
            "{who} used the graphics system before the game had set it up, so the game could not start.{note} Remove the mod or update it to a version made for this Minecraft version."
        ),
        Vec::new(),
    )
}

fn missing_fabric_api_class(c: &regex::Captures, text: &str) -> Diagnosis {
    let class = c[1].replace('/', ".");
    let package = class.trim_start_matches("net.fabricmc.fabric.api.");
    if package.starts_with("loot.v3.") {
        // fabric-loot-api-v2 uses v3 without declaring it; older slimmed folders lack v3.
        return Diagnosis::new(
            "A Fabric API module was missing",
            format!(
                "{class} belongs to a Fabric API module that was left out when Arctic slimmed Fabric API. Fabric API is installed. Arctic restores the needed modules the next time you press Play."
            ),
            Vec::new(),
        );
    }
    let module = match package {
        p if p.starts_with("client.event.lifecycle.v1.")
            || p.starts_with("event.lifecycle.v1.") =>
        {
            Some(("lifecycle events", "fabric-lifecycle-events-v1"))
        }
        p if p.starts_with("client.keybinding.v1.") => {
            Some(("key binding API", "fabric-key-binding-api-v1"))
        }
        p if p.starts_with("client.networking.v1.") || p.starts_with("networking.v1.") => {
            Some(("networking API", "fabric-networking-api-v1"))
        }
        "event.Event" | "event.EventFactory" => Some(("base API", "fabric-api-base")),
        _ => None,
    };
    // The current exception's entrypoint names the provider. The mod inventory may contain many
    // unrelated mods, so use it only to look up the name of that provider.
    static ENTRYPOINT: OnceLock<Regex> = OnceLock::new();
    let entrypoint = ENTRYPOINT.get_or_init(|| {
        Regex::new(r"Could not execute entrypoint stage '[^']+'[^\r\n]*?provided by '([\w-]+)'")
            .unwrap()
    });
    let before = &text[..c.get(0).unwrap().start()];
    let context = before
        .rsplit("\n[")
        .next()
        .unwrap_or(before)
        .rsplit("\n\n")
        .next()
        .unwrap_or(before)
        .rsplit("\r\n\r\n")
        .next()
        .unwrap_or(before);
    let id = entrypoint
        .captures_iter(context)
        .last()
        .and_then(|m| m.get(1))
        .map(|m| m.as_str())
        .or_else(|| entrypoint_owning_class(entrypoint, text, &class));
    let mods = FabricModList::scan(text);
    let id = id.or_else(|| mods.owner_of_frame_after(text, c.get(0).unwrap().end()));
    if mods.fabric_api_present() {
        let module_absent =
            module.is_some_and(|(_, module_id)| mods.lacks_fabric_module(module_id));
        if !module_absent {
            return outdated_fabric_api_user(id, &mods);
        }
    }
    let performance_name = id.and_then(crate::mods::performance::performance_mod_name);
    let name = performance_name.map(str::to_owned).or_else(|| {
        let id = id?;
        Some(
            mods.names
                .iter()
                .find(|(i, _)| i == id)
                .map_or_else(|| id.to_owned(), |(_, n)| n.clone()),
        )
    });
    let name = name.as_deref().unwrap_or("A mod");
    let title = module.map_or_else(
        || format!("{name} needs Fabric API"),
        |(name_of_module, _)| format!("{name} needs Fabric API's {name_of_module}"),
    );
    let mut detail = module.map_or_else(
        || format!("{name} needs {class}. Fabric API is missing or too old to provide it."),
        |(name_of_module, id)| {
            format!(
                "{name} needs Fabric API's {name_of_module} module ({id}), which is missing or too old."
            )
        },
    );
    let vanilla = text.lines().any(|line| {
        line.starts_with("──── Launching Vanilla (")
            || (line.contains("--gameDir")
                && line
                    .replace('\\', "/")
                    .contains("/instances/vanilla/minecraft"))
    });
    if performance_name.is_some() && vanilla {
        detail.push_str(&format!(
            " Arctic installed {name} through Performance for this Vanilla instance."
        ));
    }
    Diagnosis::new(title, detail, id.into_iter().map(str::to_owned).collect())
}

/// The entrypoint provider whose own trace names `class`, for reports where the first match of
/// the class sits in a summary line ("first error") away from the entrypoint line.
fn entrypoint_owning_class<'a>(entrypoint: &Regex, text: &'a str, class: &str) -> Option<&'a str> {
    let slashed = class.replace('.', "/");
    entrypoint.captures_iter(text).find_map(|m| {
        let end = m.get(0)?.end();
        let mut stop = (end + 3000).min(text.len());
        while !text.is_char_boundary(stop) {
            stop -= 1;
        }
        let window = &text[end..stop];
        (window.contains(class) || window.contains(&slashed)).then(|| m.get(1).unwrap().as_str())
    })
}

/// The mods a crash report lists, read from every list format Arctic saves: the launcher's
/// "full mod list", the loader's mod tree, "id: Name version" lines and instance jar names.
struct FabricModList {
    /// (id, version) in order of appearance.
    ids: Vec<(String, String)>,
    names: Vec<(String, String)>,
    jar_fabric_api: bool,
}

impl FabricModList {
    fn scan(text: &str) -> Self {
        static TREE: OnceLock<Regex> = OnceLock::new();
        static NAMED: OnceLock<Regex> = OnceLock::new();
        static JAR: OnceLock<Regex> = OnceLock::new();
        let tree = TREE.get_or_init(|| {
            Regex::new(r"(?m)^[ \t|\\\-]*([a-z][a-z0-9_\-]*) (\d\S*)[ \t]*\r?$").unwrap()
        });
        let named = NAMED.get_or_init(|| {
            Regex::new(r"(?m)^(?:\[stdout\] ?)?[\t ]+([a-z][a-z0-9_\-]*): (.+) (\S+)\r?$").unwrap()
        });
        let jar = JAR
            .get_or_init(|| Regex::new(r"(?mi)^[ \t]*(?:quilted-)?fabric-api-\S*\.jar\b").unwrap());
        let mut ids: Vec<(String, String)> = Vec::new();
        let mut names: Vec<(String, String)> = Vec::new();
        for m in tree.captures_iter(text) {
            if !ids.iter().any(|(id, _)| id == &m[1]) {
                ids.push((m[1].to_owned(), m[2].to_owned()));
            }
        }
        for m in named.captures_iter(text) {
            if !names.iter().any(|(id, _)| id == &m[1]) {
                names.push((m[1].to_owned(), m[2].to_owned()));
            }
            if !ids.iter().any(|(id, _)| id == &m[1]) {
                ids.push((m[1].to_owned(), m[3].to_owned()));
            }
        }
        for m in crate::crash_conflicts::from_crash_report(text) {
            if !names.iter().any(|(id, _)| id == &m.id) {
                names.push((m.id.clone(), m.name.clone()));
            }
            if !ids.iter().any(|(id, _)| id == &m.id) {
                ids.push((m.id, m.version));
            }
        }
        Self {
            ids,
            names,
            jar_fabric_api: jar.is_match(text),
        }
    }

    fn has(&self, id: &str) -> bool {
        self.ids.iter().any(|(i, _)| i == id)
    }

    /// Fabric API (or Quilted Fabric API) itself is installed, not just some of its modules.
    fn fabric_api_present(&self) -> bool {
        self.jar_fabric_api
            || ["fabric-api", "fabric", "quilted_fabric_api"]
                .iter()
                .any(|id| self.has(id))
    }

    /// The report lists Fabric API modules, and this one is not among them: a slimmed or partial
    /// Fabric API. Without module ids in the list, the absence proves nothing.
    fn lacks_fabric_module(&self, module_id: &str) -> bool {
        !self.has(module_id)
            && self
                .ids
                .iter()
                .any(|(id, _)| id.starts_with("fabric-") && id != "fabric-api" && id.contains("-v"))
    }

    /// The mod whose id appears as a package segment of the first stack frame after `at`.
    fn owner_of_frame_after(&self, text: &str, at: usize) -> Option<&str> {
        let rest = &text[at..];
        let frame = rest.lines().find_map(|l| l.trim().strip_prefix("at "))?;
        let package = frame.split('(').next()?;
        let mut segments = package.split('.');
        segments.by_ref().find_map(|seg| {
            self.ids
                .iter()
                .map(|(id, _)| id.as_str())
                .find(|id| id.len() > 2 && id.replace(['-', '_'], "") == seg.to_lowercase())
        })
    }

    fn display(&self, id: &str) -> String {
        let name = self.names.iter().find(|(i, _)| i == id).map_or_else(
            || {
                let spaced = id.replace(['-', '_'], " ");
                let mut chars = spaced.chars();
                chars
                    .next()
                    .map(|f| f.to_uppercase().chain(chars).collect())
                    .unwrap_or_default()
            },
            |(_, n)| n.clone(),
        );
        match self.ids.iter().find(|(i, _)| i == id) {
            Some((_, version)) if !name.ends_with(version.as_str()) => format!("{name} {version}"),
            _ => name,
        }
    }
}

/// Fabric API is installed and complete, yet a mod asks for a class it no longer has: the mod
/// was built for an older Minecraft version, where that class lived elsewhere.
fn outdated_fabric_api_user(id: Option<&str>, mods: &FabricModList) -> Diagnosis {
    let name = id.map_or_else(|| "A mod".to_owned(), |id| mods.display(id));
    let (title, detail) = if id.is_some() {
        (
            format!("{name} is for an older Minecraft version"),
            format!(
                "{name} was made for an older Minecraft version and uses a Fabric API part that no longer exists. Update or remove it."
            ),
        )
    } else {
        (
            "A mod is for an older Minecraft version".to_owned(),
            "A mod was made for an older Minecraft version and uses a Fabric API part that no longer exists. Update or remove it.".to_owned(),
        )
    };
    Diagnosis::new(title, detail, id.into_iter().map(str::to_owned).collect())
}

fn related_packages(a: &str, b: &str, shared_depth: usize) -> bool {
    let mut a = a.split('.');
    let mut b = b.split('.');
    for depth in 0..shared_depth {
        match (a.next(), b.next()) {
            (Some(a), Some(b)) if a == b => {}
            (None, _) | (_, None) => return depth > 0,
            _ => return false,
        }
    }
    true
}

fn missing_entrypoint_library(text: &str, at: usize, mods_dir: Option<&Path>) -> Option<Diagnosis> {
    static CLASS: OnceLock<Regex> = OnceLock::new();
    let class = CLASS
        .get_or_init(|| {
            Regex::new(r"^java\.lang\.(?:NoClassDefFoundError|ClassNotFoundException):[ \t]+([\w$]+(?:[./][\w$]+)+)(?:\s|$)").unwrap()
        })
        .captures(&text[at..])?[1]
        .replace('/', ".");
    let (package, _) = class.rsplit_once('.')?;
    if package != "com.death.core" && !package.starts_with("com.death.core.") {
        return None;
    }

    // Walk back within the same throwable. A separate log record, blank line or suppressed
    // exception must not lend its entrypoint to an unrelated missing class.
    static ENTRYPOINT: OnceLock<Regex> = OnceLock::new();
    let entrypoint = ENTRYPOINT.get_or_init(|| {
        Regex::new(r"Could not execute entrypoint stage '[^']+'[^\r\n]*?provided by '([\w.-]+)' at '([\w$]+(?:\.[\w$]+)+)(?:::[\w$]+)?'").unwrap()
    });
    fn trace_line(line: &str) -> &str {
        line.strip_prefix(VANILLA_CRASH_TRACE)
            .unwrap_or(line)
            .trim()
    }
    let mut before = text[..at].rsplit('\n');
    if trace_line(before.next()?) != "Caused by:" {
        return None;
    }
    let header = before.map(trace_line).find(|line| {
        line.contains("Could not execute entrypoint stage ")
            || !["at ", "Caused by:", "... "]
                .iter()
                .any(|prefix| line.starts_with(prefix))
    })?;
    let owner = entrypoint.captures(header)?;
    let id = &owner[1];
    let (owner_package, _) = owner[2].rsplit_once('.')?;
    // A shared top-level domain such as "com" is too broad to identify a mod.
    if related_packages(package, owner_package, 2) {
        return None;
    }

    let known = mods_dir.map_or_else(Vec::new, crate::crash_suspect::scan);
    if known
        .iter()
        .flat_map(|m| &m.packages)
        .any(|p| related_packages(package, p, 3))
    {
        return None;
    }

    // Reports can identify a plausible provider by mod ID even when its jar is unavailable.
    let reported = crate::crash_conflicts::from_crash_report(text);
    let startup = compact_mod_inventory(text, text);
    let uploaded = text
        .split_once("---- full mod list (id version) ----\n")
        .map_or("", |(_, tail)| {
            tail.split("\n---- ").next().unwrap_or_default()
        });
    // The trace identifies who needed the class. An inventory is needed to infer absence.
    if reported.is_empty()
        && startup.is_empty()
        && uploaded.trim().is_empty()
        && !mods_dir.is_some_and(Path::is_dir)
    {
        return None;
    }
    if reported
        .iter()
        .map(|m| m.id.as_str())
        .chain(known.iter().map(|m| m.id.as_str()))
        .chain(
            startup
                .lines()
                .chain(uploaded.lines())
                .filter_map(|line| line.split_once(' ').map(|(id, _)| id)),
        )
        .any(|mod_id| {
            mod_id
                .replace(['-', '_', '.'], "")
                .eq_ignore_ascii_case("deathcore")
        })
    {
        return None;
    }
    let name = known
        .iter()
        .find(|m| m.id == id)
        .map(|m| m.name.as_str())
        .filter(|name| *name != id)
        .or_else(|| {
            reported
                .iter()
                .find(|m| m.id == id)
                .map(|m| m.name.as_str())
        })
        .unwrap_or(id);
    Some(Diagnosis::new(
        format!("{name} needs DeathCore"),
        format!(
            "{name} couldn't load {class}. Install a compatible version of DeathCore, or remove {name}."
        ),
        vec![id.to_owned()],
    ))
}

fn missing_recommended_dependency(class: &regex::Captures, text: &str) -> Diagnosis {
    static WARNING: OnceLock<Regex> = OnceLock::new();
    static ENTRYPOINT: OnceLock<Regex> = OnceLock::new();
    let warning = WARNING.get_or_init(|| {
        Regex::new(r"Mod '([^\r\n]+?)' \(([\w.-]+)\) [^\r\n]*?\b(?:recommends|suggests) (?:[^\r\n]*?\bof )?(?:(?:mod )?'([^\r\n]+?)' \()?([\w.-]+)\)?, which is missing!").unwrap()
    });
    let entrypoint = ENTRYPOINT.get_or_init(|| {
        Regex::new(r"Could not execute entrypoint stage [^\r\n]*?provided by '([\w.-]+)'").unwrap()
    });
    let before = &text[..class.get(0).unwrap().start()];
    let owner = entrypoint
        .captures_iter(before)
        .last()
        .and_then(|c| c.get(1))
        .map(|id| id.as_str());
    let (package, _) = class[1].rsplit_once(['/', '.']).unwrap();
    let Some(missing) = warning
        .captures_iter(text)
        .filter(|c| {
            let segment = match &c[4] {
                "fabric-language-kotlin" => "kotlin".to_owned(),
                id => id.replace(['-', '_'], ""),
            };
            package
                .split(['/', '.'])
                .any(|part| part.replace('_', "").eq_ignore_ascii_case(&segment))
        })
        .min_by_key(|c| owner != Some(&c[2]))
    else {
        return Diagnosis::none();
    };
    let name = &missing[1];
    let dependency = missing.get(3).map_or_else(
        || match &missing[4] {
            "modernui" => "Modern UI",
            "fabric-language-kotlin" => "Fabric Language Kotlin",
            "cloth-config" => "Cloth Config",
            id => id,
        },
        |display| display.as_str(),
    );
    Diagnosis::new(
        format!("{name} needs {dependency}"),
        format!("Install {dependency} or remove {name}."),
        vec![name.to_owned(), dependency.to_owned()],
    )
}

fn split_package(a: &str, b: &str, package: &str) -> Diagnosis {
    Diagnosis::new(
        "Two mods contain the same code",
        format!(
            "{a} and {b} both contain package {package} and can't be loaded together. Remove or update one of them. Usually one is a duplicate or bundles another mod."
        ),
        vec![a.to_owned(), b.to_owned()],
    )
}

/// The mod list of a Fabric crash report names each mod with its version, and a build for another
/// Minecraft version says so ("1.8.3+mc1.21.4"): (the mod's version, the Minecraft version it is
/// built for, the game's) when that is more than a patch release away from the game.
fn built_for_another_game(id: &str, text: &str) -> Option<(String, String, String)> {
    let game = running_game(text)?;
    let version = Regex::new(&format!(r"(?m)^\s+{}: .*? (\S+)\s*$", regex::escape(id)))
        .ok()?
        .captures(text)
        .or_else(|| {
            Regex::new(&format!(
                r"(?mi)^[ \t|\\]*- {} (\S+)[ \t]*$",
                regex::escape(id)
            ))
            .ok()?
            .captures(text)
        })?[1]
        .to_owned();
    let built_for = other_game_version(&version, &game)?;
    Some((version, built_for, game))
}

/// The running Minecraft version: the report's mod list ("minecraft: Minecraft 26.1.2"), else the
/// loader's log ("Loading Minecraft 26.1.2 with Fabric Loader", "- minecraft 26.1.2"): a failure at
/// startup can end the game before any report with a mod list is written (crash #1221).
fn running_game(text: &str) -> Option<String> {
    Some(
        Regex::new(r"(?m)^\s+minecraft: Minecraft (\S+)")
            .ok()?
            .captures(text)
            .or_else(|| {
                Regex::new(r"(?m)Loading Minecraft (\S+) with ")
                    .ok()?
                    .captures(text)
            })
            .or_else(|| {
                Regex::new(r"(?m)^[ \t|\\]*- minecraft (\S+)[ \t]*$")
                    .ok()?
                    .captures(text)
            })?[1]
            .to_owned(),
    )
}

/// The Minecraft version a mod version ("1.8.3+mc1.21.4") is built for, when that is more than a
/// patch release away from `game`.
fn other_game_version(version: &str, game: &str) -> Option<String> {
    let built_for = crate::crash_conflicts::minecraft_version_of(version)?;
    let parts = |v: &str| -> Vec<u32> { v.split('.').filter_map(|p| p.parse().ok()).collect() };
    let (have, want) = (parts(game), parts(&built_for));
    let at = |p: &[u32], i: usize| p.get(i).copied().unwrap_or(0);
    // 1.21 and 1.21.1 share their mods; 1.21.4 does not.
    let other = at(&have, 0) != at(&want, 0)
        || at(&have, 1) != at(&want, 1)
        || at(&have, 2).abs_diff(at(&want, 2)) > 1;
    other.then_some(built_for)
}

/// Like [`other_game_version`], but only from the build suffix ("+mc1.21.11", "+26.1"): a mod's own
/// number ("1.10.7") can look like a Minecraft version.
fn other_game_version_in_suffix(version: &str, game: &str) -> Option<String> {
    let (_, suffix) = version.split_once('+')?;
    other_game_version(suffix, game)
}

/// Crash #1243: Fabric Loader refuses a class tweaker / access widener written for another
/// namespace ("Namespace (intermediary) does not match current runtime namespace (official)"):
/// a mod built for the obfuscated Minecraft 1.21.x on the unobfuscated 26.1+ (or the reverse).
/// Fabric's dependency check misses it when the mod's `minecraft` range allows the game. The mod
/// named is often a jar-in-jar module, so it is mapped to its top-level mod in the "Loading N mods:"
/// tree, and every other top-level mod built for another Minecraft version is named with it.
fn class_tweaker_namespace(text: &str) -> Option<(Diagnosis, String)> {
    static NAMESPACE: OnceLock<Regex> = OnceLock::new();
    static FROM_MOD: OnceLock<Regex> = OnceLock::new();
    static TOP: OnceLock<Regex> = OnceLock::new();
    static NESTED: OnceLock<Regex> = OnceLock::new();
    let namespace = NAMESPACE.get_or_init(|| {
        Regex::new(r"Namespace \((\w+)\) does not match current runtime namespace \((\w+)\)")
            .unwrap()
    });
    let from_mod = FROM_MOD.get_or_init(|| {
        Regex::new(r"(?i)Failed to read (?:classTweaker|class tweaker|accessWidener|access widener) file from mod (\S+)")
            .unwrap()
    });
    let evidence = namespace.find(text)?;
    let mut named: Vec<String> = Vec::new();
    for c in from_mod.captures_iter(text) {
        let id = c[1].trim_end_matches(['.', ',', ':']).to_owned();
        if !named.contains(&id) {
            named.push(id);
        }
    }
    // The loader's tree: top-level "\t- id version", nested "\t   \\-- id version" / "|-- " / "+-- ".
    let top = TOP.get_or_init(|| Regex::new(r"^\s*- (\S+) (\S+)\s*$").unwrap());
    let nested =
        NESTED.get_or_init(|| Regex::new(r"^[\s|]*[|\\+]-- (\S+)(?: (\S+))?\s*$").unwrap());
    struct Entry {
        id: String,
        version: String,
        children: Vec<String>,
    }
    let mut tree: Vec<Entry> = Vec::new();
    let mut in_list = false;
    for line in text.lines() {
        if in_list {
            if let Some(c) = top.captures(line) {
                tree.push(Entry {
                    id: c[1].to_owned(),
                    version: c[2].to_owned(),
                    children: Vec::new(),
                });
                continue;
            }
            if let Some(c) = nested.captures(line)
                && let Some(parent) = tree.last_mut()
            {
                parent.children.push(c[1].to_owned());
                continue;
            }
            in_list = false;
        }
        if is_mod_list_title(line.trim()) {
            in_list = true;
            tree.clear();
        }
    }
    let game = running_game(text);
    // A top-level mod maps to itself; a nested module to the top-level mod whose subtree holds it.
    // Under several parents, prefer one built for another Minecraft version, else the first.
    let parent_of = |id: &str| -> Option<usize> {
        if let Some(i) = tree.iter().position(|e| e.id == id) {
            return Some(i);
        }
        let parents: Vec<usize> = (0..tree.len())
            .filter(|&i| tree[i].children.iter().any(|n| n == id))
            .collect();
        parents
            .iter()
            .copied()
            .find(|&i| {
                game.as_deref()
                    .is_some_and(|g| other_game_version_in_suffix(&tree[i].version, g).is_some())
            })
            .or_else(|| parents.first().copied())
    };
    let mut offenders: Vec<(String, String)> = Vec::new();
    for id in &named {
        let (top_id, version) = parent_of(id).map_or_else(
            || (id.clone(), String::new()),
            |i| (tree[i].id.clone(), tree[i].version.clone()),
        );
        if !offenders.iter().any(|(t, _)| *t == top_id) {
            offenders.push((top_id, version));
        }
    }
    if offenders.is_empty() {
        return None;
    }
    let shown = |id: &str, version: &str| {
        let name = mod_display_name(text, id);
        let version = version.split('+').next().unwrap_or("");
        if version.is_empty() {
            name
        } else {
            format!("{name} {version}")
        }
    };
    let mut mismatched: Vec<(String, String)> = Vec::new(); // (shown, built for)
    let mut unknown: Vec<String> = Vec::new();
    let mut ids: Vec<String> = Vec::new();
    for (id, version) in &offenders {
        ids.push(id.clone());
        match game
            .as_deref()
            .and_then(|g| other_game_version_in_suffix(version, g))
        {
            Some(built_for) => mismatched.push((shown(id, version), built_for)),
            None => unknown.push(shown(id, version)),
        }
    }
    // Other top-level mods built for another Minecraft version fail the same way next.
    if let Some(game) = game.as_deref() {
        for e in &tree {
            if offenders.iter().any(|(id, _)| *id == e.id)
                || matches!(e.id.as_str(), "minecraft" | "fabricloader" | "java")
                || !e.version.contains('+')
            {
                continue;
            }
            if let Some(built_for) = other_game_version_in_suffix(&e.version, game) {
                ids.push(e.id.clone());
                mismatched.push((shown(&e.id, &e.version), built_for));
            }
        }
    }
    let join = |names: &[String]| match names {
        [] => String::new(),
        [one] => one.clone(),
        [a, b] => format!("{a} and {b}"),
        [init @ .., last] => format!("{}, and {last}", init.join(", ")),
    };
    let game_text = game.clone().unwrap_or_else(|| "this game".to_owned());
    let title = if mismatched.is_empty() {
        format!(
            "{} ships code for another Minecraft version",
            join(&unknown)
        )
    } else {
        let mut built: Vec<&str> = Vec::new();
        for (_, v) in &mismatched {
            if !built.contains(&v.as_str()) {
                built.push(v.as_str());
            }
        }
        let names: Vec<String> = mismatched.iter().map(|(n, _)| n.clone()).collect();
        let verb = if names.len() == 1 { "is" } else { "are" };
        if built.len() == 1 {
            format!(
                "{} {verb} built for {}, not {game_text}",
                join(&names),
                built[0]
            )
        } else {
            let each: Vec<String> = mismatched
                .iter()
                .map(|(n, v)| format!("{n} (for {v})"))
                .collect();
            format!(
                "{} {verb} built for another Minecraft version than {game_text}",
                join(&each)
            )
        }
    };
    let plural = ids.len() > 1;
    let detail = if mismatched.is_empty() {
        let what = if unknown.len() == 1 { "It" } else { "They" };
        format!(
            "{} contains code for another Minecraft version's mappings (its class tweaker or access widener file is for the {} namespace, but the game uses {}), and the game can't load it. {what} must be updated to a {game_text} version, or removed. Use the instance's Mods page, Look for updates.",
            join(&unknown),
            &namespace.captures(text)?[1],
            &namespace.captures(text)?[2]
        )
    } else {
        let mut detail = format!(
            "{title}. Get the {game_text} version{} (the instance's Mods page, Look for updates), or remove {}.",
            if plural { "s" } else { "" },
            if plural { "them" } else { "it" }
        );
        if !unknown.is_empty() {
            detail.push_str(&format!(
                " {} also ships code for another Minecraft version's mappings.",
                join(&unknown)
            ));
        }
        detail
    };
    let mut names = ids;
    names.dedup();
    Some((
        Diagnosis::new(title, detail, names),
        head_of(evidence.as_str(), 2048).to_owned(),
    ))
}

fn broken_mod(c: &regex::Captures, text: &str) -> Diagnosis {
    let before = &text[..c.get(0).expect("mixin failure match").start()];
    let prefix = before.rsplit('\n').next().unwrap_or(before);
    if warning_log_line(prefix) {
        return Diagnosis::none();
    }
    let id = &c[1];
    if let Some((version, built_for, game)) = built_for_another_game(id, text) {
        return Diagnosis::new(
            format!("{id} is for another Minecraft version"),
            format!(
                "{id} {version} is built for Minecraft {built_for}, but this game is {game}. Get its {game} version (the instance's Mods page, Look for updates), or remove it."
            ),
            vec![id.to_owned()],
        );
    }
    Diagnosis::new(
        format!("{id} failed to load"),
        format!(
            "{id} couldn't hook into the game: it's likely made for another Minecraft version or clashes with another mod. Update or remove it."
        ),
        vec![id.to_owned()],
    )
}

pub(crate) fn warning_log_line(line: &str) -> bool {
    static WARNING: OnceLock<Regex> = OnceLock::new();
    WARNING
        .get_or_init(|| {
            Regex::new(r"^(?:\[[^\]\r\n]*\][ \t]*)*\[(?:[^\]\r\n]*/)?WARN(?:ING)?\]").unwrap()
        })
        .is_match(line.trim_start())
}

/// Every match of capture group `group` of the first rule (deduplicated).
fn collect(text: &str, group: usize) -> Vec<String> {
    let mut out: Vec<String> = Vec::new();
    for c in compiled()[0].captures_iter(text) {
        let name = c[group].to_owned();
        if !out.contains(&name) {
            out.push(name);
        }
    }
    out
}

/// Display name of mod `id`: the name Fabric printed for it, else a readable form of the id.
fn mod_display_name(text: &str, id: &str) -> String {
    let named = Regex::new(&format!(r"Mod '([^'\r\n]+)' \({}\)", regex::escape(id)))
        .ok()
        .and_then(|re| re.captures(text).map(|c| c[1].to_owned()));
    named.unwrap_or_else(|| match id.to_ascii_lowercase().as_str() {
        "vulkanmod" => "VulkanMod".to_owned(),
        other => {
            let mut chars = other.chars();
            chars
                .next()
                .map(|first| first.to_uppercase().chain(chars).collect())
                .unwrap_or_default()
        }
    })
}

/// Crash #1239: the dependency Fabric reports as missing is a mod Arctic left out on purpose
/// (it can't run with another mod: "vulkanmod was left out: it can't run with sodium ..."), so
/// "add it from Modrinth" would be wrong advice. Also names a mod that needs a newer Fabric Loader
/// than the instance has, which the same resolution error reports. `None` when neither is the case
/// (a genuinely missing dependency keeps its usual advice).
fn left_out_or_old_loader(text: &str) -> Option<Diagnosis> {
    static LEFT_OUT: OnceLock<Regex> = OnceLock::new();
    static LOADER: OnceLock<Regex> = OnceLock::new();
    let left_out = LEFT_OUT.get_or_init(|| {
        Regex::new(r"(?m)(\S+) was left out: it can't run with (.+?) on Minecraft ").unwrap()
    });
    let loader = LOADER.get_or_init(|| {
        Regex::new(
            r"Mod '([^'\r\n]+)' \([^)\r\n]+\) (\S+) requires version (\S+) or later of mod 'Fabric Loader' \(fabricloader\), but only the wrong version is present: ([^!\s]+)",
        )
        .unwrap()
    });
    let left: Vec<(String, String)> = left_out
        .captures_iter(text)
        .map(|c| (c[1].to_ascii_lowercase(), c[2].trim().to_owned()))
        .collect();
    // (requiring mod, the id it needs that Arctic left out, what that conflicts with)
    let mut blocked: Vec<(String, String, String)> = Vec::new();
    for c in compiled()[0].captures_iter(text) {
        let id = c[3].to_ascii_lowercase();
        if let Some((_, by)) = left.iter().find(|(gone, _)| *gone == id)
            && !blocked
                .iter()
                .any(|(who, need, _)| *who == c[1] && *need == id)
        {
            blocked.push((c[1].to_owned(), id, by.clone()));
        }
    }
    let old: Option<(String, String, String, String)> = loader
        .captures_iter(text)
        .max_by(|a, b| compare_versions(&a[3], &b[3]))
        .map(|c| {
            (
                c[1].to_owned(),
                c[2].to_owned(),
                c[3].to_owned(),
                c[4].to_owned(),
            )
        });
    if blocked.is_empty() && old.is_none() {
        return None;
    }
    let mut sentences: Vec<String> = Vec::new();
    let mut involved: Vec<String> = Vec::new();
    let mut title = Vec::new();
    for (who, id, by) in &blocked {
        let needed = mod_display_name(text, id);
        let by_name = if by.contains(' ') {
            by.clone()
        } else {
            mod_display_name(text, &by.to_ascii_lowercase())
        };
        sentences.push(if by.contains(' ') {
            format!(
                "{who} needs {needed}, which can't run alongside {by_name}. Disable {who} or remove that mod."
            )
        } else {
            format!(
                "{who} needs {needed}, which can't run alongside {by_name}. Disable {who} or remove {by_name}."
            )
        });
        title.push(format!(
            "{who} needs {needed}, which can't run with {by_name}"
        ));
        for name in [who.clone(), by_name] {
            if !involved.contains(&name) {
                involved.push(name);
            }
        }
    }
    let mut fix = None;
    if let Some((name, version, required, installed)) = &old {
        sentences.push(format!(
            "{name} {version} needs Fabric Loader {required} or newer, but this instance has {installed}. Update Fabric Loader in the instance's settings (Loader)."
        ));
        title.push(format!("{name} needs Fabric Loader {required} or newer"));
        if !involved.contains(name) {
            involved.push(name.clone());
        }
        fix = Some(Fix::UpdateLoader);
    }
    Some(Diagnosis {
        fix,
        ..Diagnosis::new(title.join("; "), sentences.join(" "), involved)
    })
}

/// Fabric's missing-dependency reports give the id of the requiring mod.
pub(crate) fn fabric_missing_dependencies(text: &str) -> impl Iterator<Item = (&str, &str)> {
    static NO_CANDIDATE: OnceLock<Regex> = OnceLock::new();
    let no_candidate = NO_CANDIDATE
        .get_or_init(|| Regex::new(r"HARD_DEP_NO_CANDIDATE (\S+) \S+ \{depends (\S+) @").unwrap());
    compiled()[0]
        .captures_iter(text)
        .filter_map(|c| Some((c.get(2)?.as_str(), c.get(3)?.as_str())))
        .chain(
            resolver_causes(text)
                .flat_map(|line| no_candidate.captures_iter(line))
                .filter_map(|c| Some((c.get(1)?.as_str(), c.get(2)?.as_str()))),
        )
}

fn compiled() -> &'static [Regex] {
    static COMPILED: OnceLock<Vec<Regex>> = OnceLock::new();
    COMPILED.get_or_init(|| {
        RULES
            .iter()
            .map(|r| Regex::new(r.pattern).expect("crash patterns are valid"))
            .collect()
    })
}

/// The largest amount of text looked at (the end of it, where crashes are).
const MAX_TEXT: usize = 2 * 1024 * 1024;

/// Real replacement versions from Fabric's resolver, excluding bare-number placeholders.
fn resolver_updates(text: &str) -> Vec<(String, String)> {
    let re = Regex::new(r"\[([^\s\[\]]+) [^\s\]]+\] -> add:(\S+) (\S+) (\S+)")
        .expect("resolver update pattern is valid");
    let mut updates: Vec<(String, String)> = Vec::new();
    for m in re.captures_iter(text) {
        let version = &m[3];
        let lower = m[4]
            .trim_start_matches(['(', '['])
            .split(',')
            .next()
            .unwrap_or_default();
        // Fabric can suggest a bare number (e.g. "1") instead of a concrete version.
        // Keep actual single-component versions, whose lower bound agrees with the hint.
        if version.chars().all(|c| c.is_ascii_digit())
            && lower != version
            && lower.chars().any(|c| !c.is_ascii_digit())
        {
            continue;
        }
        let id = &m[1];
        // Java is not a mod: the runtime is chosen by the game version, never "updated" here.
        if id == "java" {
            continue;
        }
        if let Some((_, required)) = updates.iter_mut().find(|(updated, _)| updated == id) {
            // Build metadata doesn't affect version precedence.
            let candidate = version.split_once('+').map_or(version, |(base, _)| base);
            let current = required
                .split_once('+')
                .map_or(required.as_str(), |(base, _)| base);
            if compare_versions(candidate, current).is_gt() {
                *required = version.to_owned();
            }
        } else {
            updates.push((id.to_owned(), version.to_owned()));
        }
    }
    updates
}

fn resolver_update_name<'a>(text: &'a str, id: &'a str) -> &'a str {
    static NAMES: OnceLock<Regex> = OnceLock::new();
    if id == "fabricloader" {
        return "Fabric Loader";
    }
    NAMES
        .get_or_init(|| Regex::new(r"(?:Mod|mod) '([^\r\n]+?)' \(([^)\s]+)\)").unwrap())
        .captures_iter(text)
        .find(|c| &c[2] == id)
        .and_then(|c| c.get(1))
        .map_or(id, |name| name.as_str())
}

/// True when the resolver's target for `id` is not newer than every installed version it replaces
/// (a downgrade or the same version), so it is no use as "update" advice. Build metadata is ignored.
fn is_not_an_upgrade(text: &str, id: &str, target: &str) -> bool {
    static PAIR: OnceLock<Regex> = OnceLock::new();
    let re = PAIR.get_or_init(|| {
        Regex::new(r"\[([^\s\[\]]+) ([^\s\]]+)\] -> add:\S+ \S+ \S+")
            .expect("resolver pair pattern is valid")
    });
    let base = |v: &str| {
        v.split_once('+')
            .map_or(v.to_owned(), |(b, _)| b.to_owned())
    };
    let target = base(target);
    let mut installed = re
        .captures_iter(text)
        .filter(|m| &m[1] == id)
        .map(|m| base(&m[2]))
        .peekable();
    // Without an installed version to compare against, keep the advice.
    installed.peek().is_some() && installed.all(|cur| !compare_versions(&target, &cur).is_gt())
}

fn also_update(text: &str, updates: &[(String, String)], skip: Option<&str>) -> String {
    let entries: Vec<String> = updates
        .iter()
        .filter(|(id, _)| Some(id.as_str()) != skip)
        .filter(|(id, version)| !is_not_an_upgrade(text, id, version))
        .map(|(id, version)| format!("{} to {version}", resolver_update_name(text, id)))
        .collect();
    if entries.is_empty() {
        String::new()
    } else {
        format!(" Also update {}.", entries.join(", "))
    }
}

/// The loader's own suggestion from its English "Fix:" line: "update sodium to 0.8.12".
fn update_hint(text: &str) -> Option<String> {
    let updates: Vec<String> = resolver_updates(text)
        .into_iter()
        .filter(|(id, version)| !is_not_an_upgrade(text, id, version))
        .map(|(id, version)| format!("update {id} to {version}"))
        .collect();
    (!updates.is_empty()).then(|| updates.join(", "))
}

/// A game that stopped without writing a single line (only the launcher's banner is there): what it
/// usually means. `None` when the game did write something (then its log has the answer).
pub fn silent_exit(text: &str, code: i32) -> Option<Diagnosis> {
    let wrote_something = text
        .lines()
        .map(str::trim)
        .any(|l| !l.is_empty() && !l.starts_with("────") && !l.starts_with("[Arctic diagnostics]"));
    if wrote_something {
        return None;
    }
    if let Some(diagnosis) = non_ansi_launch_diagnosis(text, code) {
        return Some(diagnosis);
    }
    Some(Diagnosis::new(
        format!(
            "The game stopped before it wrote anything (exit {})",
            exit_description(code)
        ),
        format!(
            "Java ended right after it started (exit code {code}) without a message. Usually antivirus or a security tool blocked Java or a game file, the Java runtime is damaged, or the memory setting is more than the computer can give. Try: add the Arctic folder to your antivirus' exceptions, lower Maximum memory in Settings, and use Repair on the instance."
        ),
        Vec::new(),
    ))
}

/// A game that stopped within seconds without a word, on a PC where launch paths hold characters the
/// ANSI code page lacks: Java reads its command line in that code page, so its paths may have been garbled.
/// Needs the launcher's own line about it ([`crate::launch::ansi_paths::LOG_PREFIX`]) and the exit line that
/// says the game ended within [`NON_ANSI_EARLY_EXIT_MS`]; the first line has counts and the code page, no
/// path, so it survives redaction. It is a likely cause, not a proven one: antivirus or a bad Java option
/// look the same from outside, so the text says so.
fn non_ansi_launch_diagnosis(text: &str, code: i32) -> Option<Diagnosis> {
    let line = text
        .lines()
        .find(|l| l.starts_with(crate::launch::ansi_paths::LOG_PREFIX))?;
    // "process ended after 2431 ms": without it, or for a game that ran longer, this is not the evidence.
    let ran_ms = text.lines().find_map(|l| {
        l.split_once("process ended after ")?
            .1
            .split(" ms")
            .next()?
            .parse::<u64>()
            .ok()
    })?;
    if ran_ms > NON_ANSI_EARLY_EXIT_MS {
        return None;
    }
    let cause = non_ansi_cause(Some(line));
    Some(Diagnosis::new(
        "Java may not be able to read the Windows user folder name".to_owned(),
        format!(
            "Java ended within seconds of starting (exit code {code}) without a message, and {cause}. Arctic already gave Java plain paths to its files where it could, so this may not be the cause: antivirus or a security tool blocking Java, a damaged Java runtime or too high a memory setting end the same way. Try: move the data folder to a plain path like C:\\ArcticData (Settings > Storage), and add the Arctic folder to your antivirus' exceptions."
        ),
        Vec::new(),
    ))
}

/// Java started but could not read its own files because of a non-ANSI folder: the module image failed to load
/// (`SystemModuleFinders$SystemImage`), the same-runtime `java -version` exited with code 2, the class path
/// could not be opened (`Error decoding percent encoded characters` out of `URLClassPath` / `FileURLMapper` /
/// `ParseUtil`), or the loader's main class was "not found" within seconds. The game's own follow-up errors
/// are a result of it, so this goes before them and never asks for a repair: reinstalling files changes nothing.
/// What the same-runtime probe said does not matter (exit 2, timed out, passed, missing): `-version` loads
/// neither the class path nor Java's own libraries.
///
/// That the PC has such a folder is known from the launcher's non-ANSI line, or, in a log of a launcher that
/// wrote none (it took the paths for readable, as on a UTF-8 code page: ARC-QC9ZED), from the raw paths in its
/// start-up line ([`raw_path_evidence`]). A redacted log holds neither then, and keeps the old diagnoses,
/// except for the class-path decode failure, which names itself by its stack.
///
/// Why the decode error needs the stack or that evidence (plus an early exit): the message alone also
/// comes from any code that decodes a URL, a mod's included. `URLClassPath$JarLoader` / `FileURLMapper` /
/// `ParseUtil.decode` is the JDK opening a class path file by a path it could not turn into a URL, and Java
/// builds that URL from the canonical path, which turns an 8.3 name back into the real one. A supplementary
/// character (an emoji) in it is encoded per UTF-16 unit and can't be decoded again. That happens in any
/// code page, so the UTF-8 setting is not offered as a fix.
fn non_ansi_runtime_diagnosis(text: &str) -> Option<(Diagnosis, String)> {
    let line = text
        .lines()
        .find(|l| l.starts_with(crate::launch::ansi_paths::LOG_PREFIX));
    let known = line.is_some() || raw_path_evidence(text);
    let early = early_exit(text);
    let decode_error = text.contains("Error decoding percent encoded characters");
    let class_path_stack = [
        "URLClassPath$JarLoader",
        "FileURLMapper",
        "ParseUtil.decode",
    ]
    .iter()
    .any(|frame| text.contains(frame));
    let evidence = if decode_error && (class_path_stack || (known && early)) {
        "Error decoding percent encoded characters"
    } else if known && text.contains("SystemModuleFinders$SystemImage") {
        "SystemModuleFinders$SystemImage"
    } else if known
        && text.lines().any(|l| {
            l.starts_with("[Arctic diagnostics] same-runtime java -version: ")
                && l.contains("status=exit code: 2")
        })
    {
        "same-runtime java -version: status=exit code: 2"
    } else if known && early && text.contains("Could not find or load main class") {
        "Could not find or load main class"
    } else {
        return None;
    };
    let cause = non_ansi_cause(line);
    Some((
        Diagnosis::new(
            "Java can't read its files because of the Windows folder name".to_owned(),
            format!(
                "Java started but could not read its own files: {cause}. The game files are not damaged and Arctic will not repair anything. Fix: move the data folder to a plain path like C:\\ArcticData (Settings > Storage)."
            ),
            Vec::new(),
        ),
        evidence.to_owned(),
    ))
}

/// Why Java can't use the folder, from the launcher's non-ANSI line (its code page), if there is one.
fn non_ansi_cause(line: Option<&str>) -> String {
    let page = line
        .and_then(|l| l.split_once("ANSI code page "))
        .and_then(|(_, rest)| rest.split(';').next())
        .filter(|page| *page != "65001");
    match page {
        Some(page) => format!(
            "a folder name on this PC (often an emoji or another special character in the Windows user folder name) can't be written in Windows' ANSI code page {page}, which Java reads its file paths in"
        ),
        None => "a folder name on this PC (often an emoji in the Windows user folder name) is one Java can't turn into a file address".to_owned(),
    }
}

/// Whether the launcher's start-up line shows that Java got its files by a path it can't use: a drive path
/// with a character outside the Basic Multilingual Plane (an emoji), or with one already lost to a replacement
/// (`?` is not allowed in a Windows file name). Looked for in the Java executable and in the part of the game
/// folder above `profiles` or `instances`, which is the data folder that holds the libraries too; a game folder
/// or instance with such a name of its own says nothing about them.
fn raw_path_evidence(text: &str) -> bool {
    let lost = |path: &str| {
        let bytes = path.as_bytes();
        bytes.len() > 2
            && bytes[0].is_ascii_alphabetic()
            && bytes[1] == b':'
            && path
                .chars()
                .any(|c| u32::from(c) > 0xFFFF || matches!(c, '?' | '\u{FFFD}'))
    };
    text.lines()
        .filter_map(|l| l.strip_prefix("[Arctic diagnostics] cwd="))
        .any(|line| {
            let data_folder = line.split("; ").next().and_then(|cwd| {
                let at = ["\\profiles\\", "\\instances\\"]
                    .iter()
                    .filter_map(|dir| cwd.find(dir))
                    .min()?;
                Some(&cwd[..at])
            });
            let java = line
                .split_once("; Java executable=")
                .and_then(|(_, rest)| rest.split("; ").next());
            data_folder.is_some_and(lost) || java.is_some_and(lost)
        })
}

/// Whether the launcher's exit line says the game ended within [`NON_ANSI_EARLY_EXIT_MS`].
fn early_exit(text: &str) -> bool {
    ran_ms(text).is_some_and(|ms| ms <= NON_ANSI_EARLY_EXIT_MS)
}

/// "process ended after 2431 ms" from the launcher's exit line.
fn ran_ms(text: &str) -> Option<u64> {
    text.lines().find_map(|l| {
        l.split_once("process ended after ")?
            .1
            .split(" ms")
            .next()?
            .parse::<u64>()
            .ok()
    })
}

/// How soon after its start a silent exit still counts toward the non-ANSI-path diagnosis.
const NON_ANSI_EARLY_EXIT_MS: u64 = 10_000;

const TRACE_INSTALLED: &str = "[Arctic diagnostics] exit trace installed";
const HOOK_RAN: &str = "[Arctic diagnostics] shutdown hook ran";
const LAUNCH_LINE: &str = "[Arctic diagnostics] launch id=";

/// Whether the game's own shutdown hook (armed by Arctic's exit tracer) printed its line.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum ShutdownHook {
    Ran,
    /// Armed, but the JVM ended without running shutdown hooks.
    DidNotRun,
    /// The tracer never started (Arctic's mod or agent was not loaded before the exit).
    NotInstalled,
}

impl ShutdownHook {
    pub fn from_log(text: &str) -> Self {
        let has = |marker: &str| text.lines().any(|l| l.starts_with(marker));
        // The launcher's exit line is written from the full log, so it survives a trimmed tail.
        let ended = |verdict: &str| {
            text.lines().any(|l| {
                l.starts_with("[Arctic diagnostics] process ended")
                    && l.contains(&format!("; shutdown hook: {verdict}"))
            })
        };
        if has(HOOK_RAN) || ended("ran;") {
            Self::Ran
        } else if has(TRACE_INSTALLED) || ended("did not run") {
            Self::DidNotRun
        } else {
            Self::NotInstalled
        }
    }

    pub fn describe(self) -> &'static str {
        match self {
            Self::Ran => "ran",
            Self::DidNotRun => {
                "did not run (the process did not go through a normal Java shutdown: native exit or an external kill)"
            }
            Self::NotInstalled => "exit tracer was not running, so this is unknown",
        }
    }
}

/// The exit code the launcher reported ("exit code 77 (0x..)" or "status: 77").
fn reported_exit_code(text: &str) -> Option<i32> {
    static CODE: OnceLock<Regex> = OnceLock::new();
    CODE.get_or_init(|| Regex::new(r"(?:exit code |status: )(-?\d+)").unwrap())
        .captures_iter(text)
        .last()
        .and_then(|c| c[1].parse().ok())
}

fn has_exit_caller(text: &str) -> bool {
    exit_caller(text).is_some()
}

/// The first non-JDK frame that called `System.exit`/`Runtime.halt`, as the agent recorded it.
fn exit_caller(text: &str) -> Option<&str> {
    text.lines()
        .rev()
        .find_map(|l| l.strip_prefix("[Arctic diagnostics] exit caller "))
        .map(str::trim)
        .filter(|frame| !frame.is_empty())
}

/// "pid N (launch ID)" of a game still running on the same folder when this one started.
fn other_instance(text: &str) -> Option<&str> {
    let line = text.lines().rev().find(|l| l.starts_with(LAUNCH_LINE))?;
    let who = line
        .split_once("other game instance on this directory: ")?
        .1;
    (who.starts_with("pid ")).then_some(who.trim())
}

fn field<'a>(text: &'a str, line_start: &str, key: &str) -> Option<&'a str> {
    let line = text.lines().rev().find(|l| l.starts_with(line_start))?;
    let rest = line.split_once(key)?.1;
    rest.split([';', ' ']).next().filter(|v| !v.is_empty())
}

/// The ids and launch-time signals, as one block for the top of a crash report.
pub fn exit_signals_summary(text: &str) -> Option<String> {
    let launch_line = text.lines().rev().find(|l| l.starts_with(LAUNCH_LINE));
    let hook = ShutdownHook::from_log(text);
    if launch_line.is_none() && hook == ShutdownHook::NotInstalled {
        return None;
    }
    let mut out = String::from("Exit signals:\n");
    if let Some(line) = launch_line {
        out.push_str(&format!(
            "  {}\n",
            line.trim_start_matches("[Arctic diagnostics] ")
        ));
    }
    if let Some(pid) = field(text, "[Arctic diagnostics] process ended", "pid=") {
        let launch = field(text, "[Arctic diagnostics] process ended", "launch=").unwrap_or("?");
        out.push_str(&format!("  game pid {pid}, launch id {launch}\n"));
    }
    out.push_str(&format!("  shutdown hook: {}\n", hook.describe()));
    match exit_caller(text) {
        Some(frame) => out.push_str(&format!(
            "  exit trace (System.exit/Runtime.halt caller): {frame}\n"
        )),
        None => out.push_str("  exit trace (System.exit/Runtime.halt caller): none recorded\n"),
    }
    if let Some(other) = other_instance(text) {
        out.push_str(&format!(
            "  another game was running on this game folder at launch: {other}\n"
        ));
    }
    Some(out)
}

const LOW_HEAP_MB: u32 = 512;
const LOW_HEAP_MODS: u32 = 50;

/// "module (bundled mod X)" from a found `native fault: module=...` line; a "no matching" line is not one.
fn native_fault_summary(text: &str) -> Option<String> {
    let rest = text
        .lines()
        .rev()
        .find_map(|l| l.strip_prefix("[Arctic diagnostics] native fault: module="))?;
    let mut parts = rest.split(';').map(str::trim);
    let module = parts.next().filter(|m| !m.is_empty())?;
    let owner = parts.find_map(|p| p.strip_prefix("bundled mod="));
    Some(match owner {
        Some(owner) => format!("{module} (bundled with the mod {owner})"),
        None => module.to_owned(),
    })
}

/// The last game log line that says what the game was doing, without the time and thread prefix.
fn last_game_phase(text: &str) -> Option<String> {
    text.lines().rev().find_map(|raw| {
        let line = raw.trim();
        let lower = line.to_ascii_lowercase();
        if line.is_empty()
            || raw.starts_with([' ', '\t'])
            || line.starts_with("[Arctic diagnostics]")
            || line.starts_with("at ")
            || line.starts_with("Caused by")
            || line.starts_with("...")
            || lower.contains("/warn]")
            || lower.contains("/error]")
            || lower.contains("/debug]")
            || lower.contains("/trace]")
            || lower.contains("exit code")
            || line.contains(":\\")
            || line.contains("/home/")
            || line.contains("/Users/")
        {
            return None;
        }
        // "[12:00:01] [main/INFO]: msg" or "[main/INFO] (Sodium) msg".
        let message = line
            .split_once("/INFO]")
            .map(|(_, m)| m.trim_start_matches(':').trim())?;
        if message.is_empty() {
            return None;
        }
        Some(message.chars().take(120).collect())
    })
}

/// The heap the game was given in MiB: the `-Xmx` flag, else the tracer's "max heap=512 MB",
/// else the launch line's "heap=512_MB".
fn configured_heap_mb(text: &str) -> Option<u32> {
    if let Some(mb) = text
        .lines()
        .rev()
        .find_map(java_summary_parts)
        .and_then(|(_, flags)| {
            flags
                .split_whitespace()
                .rev()
                .find_map(|w| w.strip_prefix("-Xmx"))
        })
        .and_then(heap_size_mb)
    {
        return Some(mb);
    }
    let tracer = text
        .lines()
        .rev()
        .find(|l| l.starts_with("[Arctic diagnostics] exit trace installed"))
        .and_then(|l| l.split_once("max heap=").map(|(_, r)| r))
        .and_then(|r| {
            let (n, rest) = r.split_once(' ')?;
            let unit = rest.split([';', ' ']).next()?;
            heap_size_mb(&format!("{n}{}", unit.chars().next()?))
        });
    tracer.or_else(|| {
        field(text, LAUNCH_LINE, "heap=").and_then(|h| heap_size_mb(&h.replace('_', "")))
    })
}

/// The mod count from "Loading N mods:" (Fabric/Quilt) or "Loaded N mods" (Forge).
fn loaded_mod_count(text: &str) -> Option<u32> {
    static COUNT: OnceLock<Regex> = OnceLock::new();
    COUNT
        .get_or_init(|| Regex::new(r"\b(?:Loading|Loaded) (\d{1,9}) mods?\b").unwrap())
        .captures_iter(text)
        .last()
        .and_then(|c| c[1].parse().ok())
}

/// Exit code 77 with no recorded exit caller and no shutdown hook: the JVM did not exit through
/// `System.exit`, so no mod, mixin warning or Arctic code can be named from this log.
pub fn unexplained_exit(text: &str, code: i32) -> Option<Diagnosis> {
    if code != 77
        || has_exit_caller(text)
        || ShutdownHook::from_log(text) == ShutdownHook::Ran
        || text.contains("[Arctic diagnostics] vanilla crash")
    {
        return None;
    }
    let hook = ShutdownHook::from_log(text);
    let mut detail = String::from(
        "The game ended with exit code 77, but the cause is unclear. No System.exit or Runtime.halt caller was recorded",
    );
    detail.push_str(match hook {
        ShutdownHook::DidNotRun => " and Arctic's shutdown hook did not run, so the Java process did not shut down normally. This points to a native crash or an outside kill (antivirus, a task killer, the system running out of memory, or a driver fault), not to a particular mod.",
        _ => " and Arctic's exit tracer was not running, so it is unknown how the process ended. A native crash or an outside kill is likely.",
    });
    if text.contains("[Arctic diagnostics] process ended after")
        && text.contains("window not opened")
    {
        detail.push_str(" It ended before the game window opened.");
    }
    if let Some(who) = other_instance(text) {
        detail.push_str(&format!(
            " Another game was still running on the same game folder when this one started ({who}); closing one launch can end the other's files or session, so check that only one copy was open."
        ));
    }
    if let Some(heap) = field(text, LAUNCH_LINE, "heap=") {
        detail.push_str(&format!(" Heap size: {heap}."));
    }
    if let Some(fault) = native_fault_summary(text) {
        detail.push_str(&format!(" Windows reported a fault in {fault}."));
    }
    if let Some(phase) = last_game_phase(text) {
        detail.push_str(&format!(
            " The last game log line before it ended was \"{phase}\"."
        ));
    }
    if let (Some(mb), Some(mods)) = (configured_heap_mb(text), loaded_mod_count(text))
        && mb <= LOW_HEAP_MB
        && mods >= LOW_HEAP_MODS
    {
        detail.push_str(&format!(
            " The game has only {mb} MB of memory for {mods} mods, which is very little. Raise the memory in the instance settings."
        ));
    }
    detail.push_str(" Share this crash report with Arctic support; it has the launch id and process id to match against.");
    Some(Diagnosis::new(
        "The game exited with code 77 and the cause is unclear (likely native or external)",
        detail,
        Vec::new(),
    ))
}

/// Sodium and Iris are both installed by Arctic (Performance, shaders) and only clash by version
/// (Sodium declares `breaks iris <=X`); Arctic picks a matching pair itself on the next launch.
fn managed_version_mismatch(a: &str, b: &str) -> Option<Diagnosis> {
    let (a, b) = (a.to_lowercase(), b.to_lowercase());
    let iris = |n: &str| n == "iris" || n.starts_with("iris ");
    ((a == "sodium" && iris(&b)) || (b == "sodium" && iris(&a))).then(|| {
        Diagnosis::new(
            "Sodium and Iris versions don't match",
            "This Sodium build doesn't work with this Iris build. It's a version mismatch in the mods Arctic manages, not a problem with your setup. Arctic will pick a compatible Sodium and Iris automatically the next time you launch, so there's nothing to remove.",
            vec!["Sodium".to_owned(), "Iris".to_owned()],
        )
    })
}

/// The final Reason lists failed constraints; Immediate reason can also include satisfied ones.
/// Keep standalone constraints usable when the final Reason wasn't captured in the log.
fn resolver_causes(text: &str) -> impl Iterator<Item = &str> {
    let has_reason = text.lines().any(|line| line.contains("Reason: ["));
    text.lines()
        .filter(move |line| !has_reason || !line.contains("Immediate reason: ["))
}

/// The first whole number in a Java requirement ("[>=16]", "16 or later", "[1.8,)" gives 1.8 -> 8).
fn java_major(version: &str) -> Option<u32> {
    static NUMBER: OnceLock<Regex> = OnceLock::new();
    let first = NUMBER
        .get_or_init(|| Regex::new(r"\d+(?:\.\d+)?").unwrap())
        .find(version)?
        .as_str();
    let (major, minor) = first.split_once('.').unwrap_or((first, ""));
    let major: u32 = major.parse().ok()?;
    // Java 8 and older call themselves "1.8".
    if major == 1 && !minor.is_empty() {
        minor.parse().ok()
    } else {
        Some(major)
    }
}

/// `(mod name or id, Java it needs, Java the game has)` for every mod whose Java requirement is not met.
fn java_requirements(text: &str) -> Vec<(String, u32, Option<u32>)> {
    static HARD: OnceLock<Regex> = OnceLock::new();
    static LINE: OnceLock<Regex> = OnceLock::new();
    let hard = HARD.get_or_init(|| {
        Regex::new(r"HARD_DEP(?:_NO_CANDIDATE)? (\S+) \S+ \{depends java @ ([^}\r\n]+)\}").unwrap()
    });
    let line = LINE.get_or_init(|| {
        Regex::new(r"Mod '([^'\r\n]+)' \([^)\r\n]+\) \S+ requires (?:any version|version)? ?([^\r\n]*?) of (?:(?:mod )?'[^'\r\n]*' \(java\)|java), but only the wrong version is present: ([^!\s]+)").unwrap()
    });
    let mut out: Vec<(String, u32, Option<u32>)> = Vec::new();
    let mut add = |name: String, needed: Option<u32>, have: Option<u32>| {
        let Some(needed) = needed else { return };
        match out.iter_mut().find(|(n, ..)| *n == name) {
            Some(entry) => entry.2 = entry.2.or(have),
            None => out.push((name, needed, have)),
        }
    };
    for m in resolver_causes(text).flat_map(|l| hard.captures_iter(l)) {
        add(
            resolver_update_name(text, &m[1]).to_owned(),
            java_major(&m[2]),
            None,
        );
    }
    for m in line.captures_iter(text) {
        add(m[1].to_owned(), java_major(&m[2]), java_major(&m[3]));
    }
    // The HARD_DEP lines carry no installed version; the mod lines (if any) do.
    let known = out.iter().find_map(|(.., have)| *have);
    for entry in &mut out {
        entry.2 = entry.2.or(known);
    }
    out
}

/// Whether Fabric reports a problem with something other than Java (a loader, Minecraft or mod).
fn non_java_mod_line(text: &str) -> bool {
    static LINE: OnceLock<Regex> = OnceLock::new();
    LINE.get_or_init(|| {
        Regex::new(r"Mod '[^'\r\n]+' \([^)\r\n]+\) \S+ (?:requires|is incompatible with) [^\r\n]*?(?:\(([^)\r\n]+)\)|of (minecraft|java)), (?:but only|yet a conflicting)").unwrap()
    })
    .captures_iter(text)
    .any(|c| {
        let id = c.get(1).or_else(|| c.get(2)).map_or("", |m| m.as_str());
        id != "java"
    })
}

fn java_mismatch(text: &str) -> Diagnosis {
    let wanted = java_requirements(text);
    if wanted.is_empty() {
        return Diagnosis::none();
    }
    // Other mods' version problems keep their own diagnosis (the rules below report them).
    if non_java_mod_line(text) {
        return Diagnosis::none();
    }
    // Real missing or mismatched dependencies are reported as such; the Java mismatch follows.
    let other = Some(resolution_log(text)).filter(|d| !d.title.is_empty());
    let game = Regex::new(r"Loading Minecraft (\S+) with")
        .ok()
        .and_then(|re| re.captures(text).map(|c| c[1].to_owned()));
    let build = match &game {
        Some(game) => format!("a build made for {game}"),
        None => "a build made for this Minecraft version".to_owned(),
    };
    let sentences: Vec<String> = wanted
        .iter()
        .map(|(name, needed, have)| match have {
            Some(have) => {
                format!("{name} needs Java {needed}, but this Minecraft version runs Java {have}.")
            }
            None => format!(
                "{name} needs Java {needed}, but this Minecraft version runs an older Java."
            ),
        })
        .collect();
    let names: Vec<String> = wanted.iter().map(|(name, ..)| name.clone()).collect();
    let advice = format!("Remove it or install {build}.");
    let advice_many = format!("Remove them or install {build} of each.");
    let java_detail = format!(
        "{} {}",
        sentences.join(" "),
        if names.len() == 1 {
            advice
        } else {
            advice_many
        }
    );
    if let Some(mut other) = other {
        other.detail = format!("{} {java_detail}", other.detail);
        for name in names {
            if !other.mods.contains(&name) {
                other.mods.push(name);
            }
        }
        return other;
    }
    let title = match wanted.as_slice() {
        [(name, needed, _)] => format!("{name} needs Java {needed}"),
        _ => format!("{} mods need a newer Java", wanted.len()),
    };
    Diagnosis::new(title, java_detail, names)
}

/// What Fabric's English resolver lines say is wrong with the mods (see the rule that calls this).
fn resolution_log(text: &str) -> Diagnosis {
    let updates = resolver_updates(text);
    let mut for_other_minecraft: Vec<String> = Vec::new();
    let mut needs_newer_loader = false;
    let mut missing: Vec<String> = Vec::new();
    let mut involved: Vec<String> = Vec::new();
    if let Ok(re) =
        Regex::new(r"HARD_DEP(?:_NO_CANDIDATE)? (\S+) \S+ \{depends (\S+) @ ([^}\r\n]+)\}")
    {
        for m in resolver_causes(text).flat_map(|line| re.captures_iter(line)) {
            match &m[2] {
                "minecraft" if !for_other_minecraft.contains(&m[1].to_owned()) => {
                    for_other_minecraft.push(m[1].to_owned());
                }
                "minecraft" => {}
                "fabricloader" => needs_newer_loader = true,
                "java" => {}
                // A concrete replacement identifies an installed dependency with the wrong version.
                id if updates.iter().any(|(updated, _)| updated == id) => {}
                _ => {
                    let detail = format!(
                        "{} needs {} (version {}), which isn't installed.",
                        &m[1],
                        &m[2],
                        m[3].trim()
                    );
                    if !missing.contains(&detail) {
                        missing.push(detail);
                    }
                    for id in [&m[1], &m[2]] {
                        if !involved.iter().any(|name| name == id) {
                            involved.push(id.to_owned());
                        }
                    }
                }
            }
        }
    }
    let have = Regex::new(r"Loading Minecraft (\S+) with")
        .ok()
        .and_then(|re| re.captures(text).map(|c| c[1].to_owned()))
        .unwrap_or_else(|| "this one".to_owned());
    if !for_other_minecraft.is_empty() {
        let also = also_update(text, &updates, None);
        return Diagnosis {
            fix: Some(Fix::DisableMods(for_other_minecraft.clone())),
            ..Diagnosis::new(
                format!(
                    "{} mod(s) are for another Minecraft version",
                    for_other_minecraft.len()
                ),
                format!(
                    "These mods are made for another Minecraft version than {have}: {}. They are probably left over from another version (an instance copied or switched to a newer game). Switch them off, or update them from the instance's Mods page.{also}",
                    for_other_minecraft.join(", ")
                ),
                for_other_minecraft,
            )
        };
    }
    if needs_newer_loader {
        let also = also_update(text, &updates, Some("fabricloader"));
        return Diagnosis {
            fix: Some(Fix::UpdateLoader),
            ..Diagnosis::new(
                "Fabric Loader is too old for these mods",
                format!(
                    "Some mods need a newer Fabric Loader. Update it in the instance's settings (Loader), or remove those mods.{also}"
                ),
                Vec::new(),
            )
        };
    }
    if !missing.is_empty() {
        return Diagnosis::new("A mod dependency is missing", missing.join(" "), involved);
    }
    if !updates.is_empty() {
        let also = also_update(text, &updates, None);
        return Diagnosis::new(
            "Some mods need updating together",
            format!("Mods in this instance don't match each other's versions:{also}"),
            Vec::new(),
        );
    }
    Diagnosis::new("", "", Vec::new())
}

/// Explain a crash from the game log and/or crash report text.
pub fn diagnose(text: &str) -> Option<Diagnosis> {
    diagnose_match(text, None).map(|(diagnosis, _)| diagnosis)
}

pub(crate) fn diagnose_with_java(
    text: &str,
    java: Option<&str>,
    mods_dir: &Path,
    mods: &[crate::crash_conflicts::InstalledMod],
) -> Option<Diagnosis> {
    diagnose_rules(text, java, Some(mods_dir), mods)
        .or_else(|| hang_diagnosis(text, Some(mods_dir)))
        .map(|(diagnosis, _)| diagnosis)
}

const VANILLA_CRASH: &str = "[Arctic diagnostics] vanilla crash";
const VANILLA_CRASH_TRACE: &str = "[Arctic diagnostics] vanilla crash trace ";
const DISK_FULL_TITLE: &str = "Your disk is full";
const DH_VULKAN_TITLE: &str = "Distant Horizons doesn't support the Vulkan renderer: switch Minecraft's graphics API to OpenGL or remove Distant Horizons";

/// Distant Horizons' fatal line when Minecraft renders with Vulkan but Distant Horizons is set to OpenGL.
fn distant_horizons_vulkan_conflict(text: &str) -> bool {
    text.lines().any(|line| {
        line.contains("The rendering definition [OpenGL]-[OPEN_GL] cannot be used")
            && line.contains("API doesn't match what Minecraft is currently set to use: [VULKAN]")
    })
}
pub(crate) const SAVE_FAILED_TITLE: &str =
    "Minecraft crashed while starting and couldn't save its crash report";

pub(crate) fn disk_full_diagnosis(text: &str) -> Option<(Diagnosis, String)> {
    static DISK_FULL: OnceLock<Regex> = OnceLock::new();
    static WINDOWS_DRIVE: OnceLock<Regex> = OnceLock::new();
    let disk_full = DISK_FULL.get_or_init(|| {
        Regex::new(
            r"(?i)there is not enough space on the disk|no space left on device|\bos error (?:112|28)\b|\bIOException:[ \t]*disk full\b",
        )
        .unwrap()
    });
    let drive_in = |line| {
        let drives = WINDOWS_DRIVE.get_or_init(|| Regex::new(r"\b[A-Za-z]:[/\\]").unwrap());
        drives
            .find(line)
            .map(|drive| drive.as_str()[..2].to_ascii_uppercase())
    };

    let mut previous = "";
    let mut evidence = None;
    let mut drive = None;
    for line in text.lines() {
        if disk_full.is_match(line) {
            evidence.get_or_insert(line);
            // Java can log the failed write's path on the line above the exception.
            drive = drive_in(line).or_else(|| {
                (previous.contains("Could not save crash report to ")
                    || previous.starts_with("[Arctic diagnostics] vanilla crash save failed: "))
                .then(|| drive_in(previous))
                .flatten()
            });
            if drive.is_some() {
                evidence = Some(line);
                break;
            }
        }
        previous = line;
    }
    let evidence = head_of(evidence?.trim(), 2048);
    let drive = drive.map_or_else(
        || "the drive".to_owned(),
        |drive| format!("the {drive} drive"),
    );
    Some((
        Diagnosis::new(
            DISK_FULL_TITLE,
            format!(
                "Minecraft couldn't write files because {drive} is out of space. Free up some space and try again."
            ),
            Vec::new(),
        ),
        evidence.to_owned(),
    ))
}

pub(crate) fn vanilla_crash_save_failed(text: &str, code: i32) -> Option<&str> {
    // POSIX process exit statuses carry only the low byte of Java's -2.
    if !matches!(code, -2 | 254) {
        return None;
    }
    text.lines().find(|line| {
        line.strip_prefix("[Arctic diagnostics] exit caller vanilla ")
            .and_then(|frame| frame.split('(').next())
            .is_some_and(|method| {
                matches!(
                    method.rsplit('/').next(),
                    Some(
                        "net.minecraft.client.Minecraft.crash"
                            | "net.minecraft.class_310.method_1565"
                    )
                )
            })
    })
}

pub(crate) fn logged_vanilla_crash_save_failure(text: &str) -> Option<&str> {
    let code = text.lines().rev().find_map(|line| {
        line.strip_prefix('(')
            .unwrap_or(line)
            .strip_prefix("exit code ")
            .or_else(|| {
                line.strip_prefix("[Arctic diagnostics] process ended after ")?
                    .split_once("; exit code ")
                    .map(|(_, code)| code)
            })
            .or_else(|| {
                line.strip_prefix("[Arctic diagnostics] exit Runtime.exit() called with status: ")
            })?
            .split_whitespace()
            .next()?
            .parse()
            .ok()
    })?;
    vanilla_crash_save_failed(text, code)
}

fn vanilla_crash_trace(text: &str) -> impl Iterator<Item = &str> {
    text.lines()
        .filter_map(|line| line.strip_prefix(VANILLA_CRASH_TRACE))
}

pub(crate) fn captured_vanilla_crash(text: &str) -> Option<String> {
    let mut lines = vanilla_crash_trace(text).peekable();
    lines.peek()?;
    // The captured exception has the same provenance as a written report's exception.
    let mut report = String::from("---- Minecraft Crash Report ----\n\n");
    for line in lines {
        report.push_str(line);
        report.push('\n');
    }
    if let Some((startup, _)) = fabric_loader_startup(text) {
        report.push_str(startup);
        report.push('\n');
    }
    Some(report)
}

pub(crate) fn vanilla_crash_diagnosis(text: &str, cause: Option<Diagnosis>) -> Diagnosis {
    if let Some(mut cause) = cause {
        cause.detail = format!("{}\n\n{}", cause.title, cause.detail);
        cause.title = SAVE_FAILED_TITLE.into();
        return cause;
    }
    let detail = vanilla_crash_trace(text).next().map_or_else(
        || "Minecraft exited from its crash handler before it could save a report.".into(),
        |error| scrub(head_of(error, 2048), &Own::this_pc()),
    );
    Diagnosis::new(SAVE_FAILED_TITLE, detail, Vec::new())
}

fn quilt_load_errors() -> &'static Regex {
    static ERRORS: OnceLock<Regex> = OnceLock::new();
    ERRORS.get_or_init(|| Regex::new(
        r"(?:Duplicate mandatory mod ids \[(?P<ids>[^\]\r\n]+)\]|[0-9]+ mods? requires version (?P<range>\[[^\r\n]+?\)) of fabricloader, which is missing!)(?P<files>(?:[ \t\r\n]+-[ \t]+[^\r\n]+)+)"
    ).unwrap())
}

/// Quilt reports resolver failures without throwing an exception, then calls System.exit(1).
/// Match both error kinds together so the first actual error in the report wins.
fn quilt_load_error(text: &str) -> Option<(Diagnosis, String)> {
    let c = quilt_load_errors().captures(text)?;
    let files: Vec<String> = c["files"]
        .lines()
        .flat_map(|line| line.trim().trim_start_matches("- ").split(" - "))
        .filter_map(|path| {
            let file = path.trim().rsplit(['/', '\\']).next()?;
            (!file.is_empty()).then(|| file.to_owned())
        })
        .collect();
    let diagnosis = if let Some(ids) = c.name("ids") {
        let ids: Vec<String> = ids
            .as_str()
            .split(',')
            .map(|id| id.trim().to_owned())
            .collect();
        let name = &ids[0];
        Diagnosis::new(
            format!("Duplicate mod: {name} installed twice"),
            format!(
                "{name} is installed twice ({}). Remove one of these jars from the instance's Mods folder.",
                files.join(", ")
            ),
            ids,
        )
    } else {
        Diagnosis::new(
            "Fabric Loader is too old for these mods",
            format!(
                "{} need Fabric Loader {}. Quilt's Fabric compatibility version does not meet this requirement. Update Quilt Loader to a version that provides the required Fabric Loader version, or use compatible versions of these mods.",
                files.join(", "),
                &c["range"]
            ),
            files,
        )
    };
    Some((diagnosis, head_of(c.get(0)?.as_str(), 2048).to_owned()))
}

/// The report's primary exception and cause chain, before the detailed walkthrough/inventory.
pub(crate) fn crash_exception(text: &str) -> Option<&str> {
    let start = text.rfind("---- Minecraft Crash Report ----")?;
    let report = &text[start..];
    static EXCEPTION: OnceLock<Regex> = OnceLock::new();
    let exception =
        EXCEPTION.get_or_init(|| Regex::new(r"(?m)^[\w.$]+(?:Exception|Error)(?::|\r?$)").unwrap());
    let start = exception.find(report)?.start();
    let stack = &report[start..];
    let end = stack
        .find("\n\n")
        .into_iter()
        .chain(stack.find("\r\n\r\n"))
        .min()
        .unwrap_or(stack.len());
    Some(&stack[..end])
}

/// Some mods explicitly report that their failure followed a failed mod load.
pub(crate) fn secondary_mod_failure(line: &str) -> bool {
    static SECONDARY: OnceLock<Regex> = OnceLock::new();
    SECONDARY
        .get_or_init(|| {
            Regex::new(r"(?i)\b(?:another|other) mod (?:has )?failed (?:to (?:load|initialize)\b|first\b)|\bdue to (?:a )?previous mod loading (?:error|failure)\b").unwrap()
        })
        .is_match(line)
}

pub(crate) fn secondary_stack(stack: &str) -> bool {
    stack.lines().enumerate().any(|(i, line)| {
        (i == 0 || line.trim_start().starts_with("Caused by:")) && secondary_mod_failure(line)
    })
}

fn forge_launch_context(text: &str) -> (Option<&'static str>, Option<&str>) {
    static LOADER: OnceLock<Regex> = OnceLock::new();
    static GAME: OnceLock<Regex> = OnceLock::new();
    let loader = LOADER.get_or_init(|| {
        Regex::new(r"(?im)--fml\.(neoforge|forge)Version\b|^[ \t]*Launched Version:[ \t]*(neoforge|forge)-|^[ \t]*(neoforge|forge):[ \t]*net\.|^[ \t]*Is Modded:[^\r\n]*Client brand changed to '(neoforge|forge)'").unwrap()
    });
    let game = GAME.get_or_init(|| {
        Regex::new(r"(?m)(?:--fml\.mcVersion(?:,[ \t]*|[ \t]+)|^[ \t]*Minecraft Version:[ \t]*)([0-9][\w.+-]*)").unwrap()
    });
    let loader = loader.captures(text).and_then(|c| {
        c.iter().skip(1).flatten().next().map(|name| {
            if name.as_str().eq_ignore_ascii_case("neoforge") {
                "NeoForge"
            } else {
                "Forge"
            }
        })
    });
    let game = game
        .captures(text)
        .and_then(|c| c.get(1))
        .map(|m| m.as_str());
    (loader, game)
}

fn forge_language_provider_diagnosis(text: &str) -> Option<(Diagnosis, String)> {
    if !text.contains(" needs language provider ") && !text.contains("Missing language ") {
        return None;
    }
    static PROVIDER: OnceLock<Regex> = OnceLock::new();
    static MISSING_LANGUAGE: OnceLock<Regex> = OnceLock::new();
    let provider = PROVIDER.get_or_init(|| {
        Regex::new(
            r"\bMod File (.+?) needs language provider ([\w.-]+)(?::(\S+) or above)? to load\b",
        )
        .unwrap()
    });
    let missing_language = MISSING_LANGUAGE.get_or_init(|| {
        Regex::new(
            r"\bMissing language ([\w.-]+) version \[([^,\]\s]+),\) wanted by (.+?)(?:, found .+|[ \t]*$)",
        )
        .unwrap()
    });

    struct Requirement<'a> {
        file: &'a str,
        id: &'a str,
        minimum: Option<&'a str>,
    }

    let mut requirements: Vec<Requirement<'_>> = Vec::new();
    let mut matched = None;
    for line in text.lines().map(str::trim_start) {
        let (file, id, minimum) = if line.contains(" needs language provider ")
            && let Some(c) = provider.captures(line)
        {
            (c.get(1).unwrap(), c.get(2).unwrap(), c.get(3))
        } else if line.contains("Missing language ")
            && let Some(c) = missing_language.captures(line)
        {
            (c.get(3).unwrap(), c.get(1).unwrap(), c.get(2))
        } else {
            continue;
        };
        if warning_log_line(line.trim_start_matches("matched: ")) {
            continue;
        }
        let file = file.as_str().trim().rsplit(['/', '\\']).next().unwrap();
        let id = id.as_str();
        let minimum = minimum.map(|m| m.as_str());
        matched.get_or_insert(line);
        // FML often repeats a requirement in the startup log and the crash report.
        if let Some(existing) = requirements
            .iter_mut()
            .find(|r| r.file == file && r.id == id)
        {
            existing.minimum = existing.minimum.or(minimum);
        } else {
            requirements.push(Requirement { file, id, minimum });
        }
    }

    let matched = matched?;
    let (loader, game) = forge_launch_context(text);
    let target = match (loader, game) {
        (Some(loader), Some(game)) => format!(" for {loader} {game}"),
        (Some(loader), None) => format!(" for {loader}"),
        (None, Some(game)) => format!(" for Minecraft {game}"),
        (None, None) => String::new(),
    };
    let multiple = requirements.len() > 1;
    let mut title = "Mods need language providers".to_owned();
    let mut details = Vec::new();
    let mut involved = Vec::new();
    for Requirement { file, id, minimum } in requirements {
        let (name, bundled) = match id {
            "kotlinforforge" => ("Kotlin for Forge", false),
            "klf" => ("KotlinLangForge", false),
            "scorge" => ("Scorge", false),
            "javafml" => ("JavaFML", true),
            "lowcodefml" | "minecraft" => (id, true),
            _ => (id, false),
        };
        let required = minimum.map_or_else(|| name.to_owned(), |v| format!("{name} {v} or newer"));
        let mod_context = if multiple {
            format!(" to load {file}")
        } else {
            title = format!("{file} needs {required}");
            String::new()
        };
        let advice = if bundled {
            let loader = loader.unwrap_or("Forge or NeoForge");
            let game = game.map_or_else(String::new, |v| format!(" for Minecraft {v}"));
            format!(
                "Use a version of {loader}{game} that includes {required}{mod_context}, or a compatible version of the mod."
            )
        } else if target.is_empty() {
            format!("Install or update {required} in this instance{mod_context}.")
        } else {
            format!("Add {required}{target}{mod_context}.")
        };
        details.push(advice);
        for item in [file, id] {
            let item = item.to_owned();
            if !involved.contains(&item) {
                involved.push(item);
            }
        }
    }
    Some((
        Diagnosis::new(title, details.join(" "), involved),
        head_of(matched, 2048).to_owned(),
    ))
}

pub(crate) const IRIS_NEEDS_SODIUM_TITLE: &str = "Iris needs Sodium, which is missing";

/// Iris is loaded but Sodium is not (crash #1241): a class of `net.caffeinemc.mods.sodium` can't
/// be found, either in a `NoClassDefFoundError`/`ClassNotFoundException` stack or in Iris's own
/// "mixin target ... was not found ... from mod iris" lines. Warning lines about other mods
/// don't count.
pub(crate) fn iris_without_sodium_diagnosis(text: &str) -> Option<(Diagnosis, String)> {
    let text = tail_of(text, MAX_TEXT);
    let missing_class = |line: &str| {
        (line.contains("NoClassDefFoundError") || line.contains("ClassNotFoundException"))
            && (line.contains("net/caffeinemc/mods/sodium/")
                || line.contains("net.caffeinemc.mods.sodium."))
    };
    // The error line itself, not the "Error loading class" warnings (those name any mod's target).
    let evidence = text
        .lines()
        .map(str::trim)
        .find(|line| !warning_log_line(line) && missing_class(line))?;
    let iris_loaded = text.lines().any(|line| {
        line.contains("from mod iris")
            || line.contains("net.irisshaders.iris.")
            || line.contains("$iris$")
            || line.trim_start().starts_with("iris-")
    });
    if !iris_loaded {
        return None;
    }
    Some((
        Diagnosis::new(
            IRIS_NEEDS_SODIUM_TITLE,
            "Iris can't run without Sodium, and Sodium isn't in this instance (or is switched off). Add Sodium for your loader and Minecraft version, or remove Iris.",
            vec!["iris".to_owned(), "sodium".to_owned()],
        ),
        head_of(evidence, 2048).to_owned(),
    ))
}

/// Forge can already have rejected the mod list before the client throws its fatal exception.
pub(crate) fn forge_dependency_diagnosis(text: &str) -> Option<(Diagnosis, String)> {
    const MANDATORY: &str = "Missing or unsupported mandatory dependencies";
    let text = tail_of(text, MAX_TEXT);
    if let Some(provider) = forge_language_provider_diagnosis(text) {
        return Some(provider);
    }
    static DEPENDENCY: OnceLock<Regex> = OnceLock::new();
    let dependency_pattern = DEPENDENCY.get_or_init(|| {
        Regex::new(r"Mod ID: '([^']+)', Requested by: '([^']+)', Expected range: '([^']*)', Actual version: '([^']*)'").unwrap()
    });
    let mut summary = None;
    let mut dependency = None;
    for line in text.lines().map(str::trim_start) {
        if dependency.is_none()
            && line.contains("Mod ID: ")
            && !warning_log_line(line.trim_start_matches("matched: "))
        {
            dependency = dependency_pattern.captures(line).map(|c| (c, line));
        }
        if line.trim_end().trim_end_matches(':').ends_with(MANDATORY)
            && !warning_log_line(line.trim_start_matches("matched: "))
        {
            summary.get_or_insert(line);
        }
    }
    let (diagnosis, line) = if let Some((c, line)) = dependency {
        let (id, requested_by, expected, actual) = (&c[1], &c[2], &c[3], &c[4]);
        let (title, detail) = if actual == "[MISSING]" {
            (
                format!("A mod needs {id}"),
                format!("{requested_by} needs {id}, which isn't installed."),
            )
        } else {
            (
                format!("{id} is the wrong version"),
                format!("{requested_by} needs {id} {expected}, but {actual} is installed."),
            )
        };
        (
            Diagnosis::new(title, detail, vec![id.to_owned(), requested_by.to_owned()]),
            line,
        )
    } else {
        (
            Diagnosis::new(
                "A required mod dependency is missing or incompatible",
                "Check the instance log for the required mods and versions, then install or update them.",
                Vec::new(),
            ),
            summary?,
        )
    };
    Some((diagnosis, head_of(line, 2048).to_owned()))
}

fn class_loading_warning(line: &str) -> bool {
    line.contains("Error loading class:")
        && warning_log_line(line.trim_start().trim_start_matches("matched: "))
}

/// Forge reports the failed entries separately from the exception. Only those explicit
/// registry records can identify affected namespaces; applied mixins do not identify a culprit.
pub(crate) fn registry_sync_diagnosis(text: &str) -> Option<(Diagnosis, String)> {
    let stack = crash_exception(text).unwrap_or(text);
    if !stack.lines().any(|line| {
        line.trim_start()
            .starts_with("at net.minecraftforge.registries.ForgeRegistry.sync(")
    }) {
        return None;
    }
    static FAILURE: OnceLock<Regex> = OnceLock::new();
    let failure = FAILURE.get_or_init(|| {
        Regex::new(r"(?i)(?:did not copy to (?:the )?(?:correct|expected) id|\bids?\b.*(?:mismatch|do not match|did not match|out of sync)|mismatch.*registry.*\bids?\b|registry.*sync.*fail)").unwrap()
    });
    let matched = stack.lines().find(|line| {
        (line.contains("Exception:") || line.contains("Error:")) && failure.is_match(line)
    })?;
    static ENTRY: OnceLock<Regex> = OnceLock::new();
    let entry = ENTRY.get_or_init(|| Regex::new(r"\bName: ([a-z0-9_.-]+):[a-z0-9_./-]+").unwrap());
    let evidence = registry_failure_evidence(text);
    let mut mods = Vec::new();
    for line in evidence.lines().filter(|line| registry_id_error(line)) {
        if let Some(c) = entry.captures(line) {
            let id = c[1].to_owned();
            if id != "minecraft" && id != "forge" && !mods.contains(&id) {
                mods.push(id);
            }
        }
    }
    let affected = if mods.is_empty() {
        "The available log does not identify the affected mod entries.".to_owned()
    } else {
        format!(
            "Forge names entries in these mod namespaces: {}. Another mod may have replaced those entries.",
            mods.join(", ")
        )
    };
    Some((
        Diagnosis::new(
            "Forge registry IDs did not sync",
            format!(
                "A mod's registry entries did not get the expected IDs while Forge synchronized registries. This indicates a mod conflict in the pack. {affected} Update the pack, or send this report to the pack author."
            ),
            mods,
        ),
        head_of(matched.trim_end(), 2048).to_owned(),
    ))
}

/// Linkage errors in ordinary log records are often optional integrations failing safely.
/// Restrict them to a crash document or an uncaught/fatal exception block with no later progress.
fn fatal_linkage(text: &str, at: usize) -> bool {
    let before = &text[..at];
    let line_prefix = before.rsplit('\n').next().unwrap_or(before);
    // A Mixin class probe stays a warning even when logs are copied after a crash report.
    if class_loading_warning(line_prefix) {
        return false;
    }
    if line_prefix.starts_with(VANILLA_CRASH_TRACE) {
        return true;
    }
    if before.contains("---- Minecraft Crash Report ----")
        || before.contains("---- crash report ----\n")
        || before.contains("A fatal error has been detected by the Java Runtime Environment")
    {
        return true;
    }
    let start = before.rfind("\n[").map_or(0, |n| n + 1);
    let context = before[start..].to_lowercase();
    let explicit = context.contains("exception in thread")
        || context.contains("uncaught exception")
        || context.contains("/fatal]")
        || context.contains("minecraft has crashed!")
        || context.contains("encountered an unexpected exception")
        || context.contains("reported exception thrown");
    let later_progress = text[at..]
        .lines()
        .skip(1)
        .any(|line| line.contains("/INFO]") || line.contains("/WARN]") || line.contains("/ERROR]"));
    (explicit && !later_progress)
        || (text.trim_start().starts_with("java.lang.")
            && !text.contains("/INFO]")
            && !text.contains("/WARN]")
            && !text.contains("/ERROR]")
            && text.lines().skip(1).all(|line| {
                let line = line.trim();
                line.is_empty()
                    || line.starts_with("at ")
                    || line.starts_with("Caused by:")
                    || line.starts_with("Suppressed:")
                    || line.starts_with("... ")
            })
            && !freeze_evidence(text))
}

const JAVA_FATAL_HEADER: &str =
    "# A fatal error has been detected by the Java Runtime Environment:";

fn java_fatal_error(text: &str) -> Option<(&str, &str)> {
    java_fatal_error_at(text).map(|(_, report, fatal)| (report, fatal))
}

/// Like [`java_fatal_error`], with the byte offset in `text` where the fatal report starts.
fn java_fatal_error_at(text: &str) -> Option<(usize, &str, &str)> {
    // HotSpot can print the header to stderr as well as writing the fuller hs_err file.
    // The file is appended after the process output.
    let (start, _) = text
        .rmatch_indices(JAVA_FATAL_HEADER)
        .find(|&(start, _)| start == 0 || text.as_bytes()[start - 1] == b'\n')?;
    let report = &text[start..];
    let report = report.split("\n---- ").next()?;
    let fatal = report
        .lines()
        .skip(1)
        .map(str::trim)
        .find(|line| !line.is_empty() && *line != "#")?;
    fatal.starts_with("# ").then_some((start, report, fatal))
}

fn native_library_owner<'a>(
    text: &str,
    report: &str,
    frame_path: &str,
    library: &str,
    inventory: &'a str,
) -> Option<&'a str> {
    let mods = || inventory.lines().filter_map(|line| line.split_once(' '));
    let paths = text.replace('\\', "/");
    // Match the full library name. Sibling libraries can differ only by a suffix.
    let path = Regex::new(&format!(
        r"(?:^|[\s/])(?:config|mods)/([^/\r\n]+)/(?:[^\r\n]*/)?{}(?:$|[\s+!\]])",
        regex::escape(library)
    ))
    .ok()?;
    let owner_for_dir = |directory: &str| {
        mods().find_map(|(id, version)| {
            let stem = directory
                .strip_suffix(".jar!")
                .or_else(|| directory.strip_suffix(".jar"));
            (directory == id
                || stem.is_some_and(|stem| stem == id || stem == format!("{id}-{version}")))
            .then_some(id)
        })
    };
    for source in [frame_path, &paths] {
        let mut owners = path
            .captures_iter(source)
            .filter_map(|c| owner_for_dir(c.get(1)?.as_str()));
        if let Some(owner) = owners.next() {
            return owners.all(|other| other == owner).then_some(owner);
        }
    }

    java_frame_owner(report, inventory)
}

/// The mod whose package holds the first Java frame of an hs_err report.
fn java_frame_owner<'a>(report: &str, inventory: &'a str) -> Option<&'a str> {
    let mods = || inventory.lines().filter_map(|line| line.split_once(' '));
    // The first Java frame is the Java side of the native call. Later frames can
    // belong to callers in other mods.
    let frame = report
        .lines()
        .skip_while(|line| !line.starts_with("Java frames:"))
        .nth(1)?;
    let mut words = frame.split_whitespace();
    let method = match words.next()? {
        "j" => words.next()?,
        "J" => words.nth(2)?,
        _ => return None,
    };
    let (method, _) = method.split_once('(')?;
    let (package, _) = method.rsplit_once('.')?;
    let (package, _) = package.rsplit_once('.')?;
    let mut owners = mods().filter_map(|(id, _)| {
        let normalized = id.bytes().filter(u8::is_ascii_alphanumeric);
        package
            .split(['.', '/'])
            .any(|part| {
                part.bytes()
                    .filter(u8::is_ascii_alphanumeric)
                    .map(|b| b.to_ascii_lowercase())
                    .eq(normalized.clone())
            })
            .then_some(id)
    });
    let owner = owners.next()?;
    owners.next().is_none().then_some(owner)
}

fn native_library_diagnosis(text: &str, report: &str, fatal: &str) -> Option<Diagnosis> {
    let signal = fatal.strip_prefix("# ")?.split_whitespace().next()?;
    if !matches!(
        signal,
        "SIGILL" | "SIGSEGV" | "SIGBUS" | "SIGFPE" | "SIGABRT" | "SIGTRAP"
    ) && !signal.starts_with("EXCEPTION_")
    {
        return None;
    }
    let frame = crate::stability::problematic_frame(report)?;
    let frame = frame.strip_prefix("C ")?.trim_start().strip_prefix('[')?;
    let (frame_path, _) = frame.split_once(']')?;
    let (frame_path, _) = frame_path.rsplit_once("+0x")?;
    let frame_path = frame_path.replace('\\', "/");
    let library = frame_path.rsplit('/').next()?;
    if matches!(
        library.to_ascii_lowercase().as_str(),
        "libjvm.so" | "libjvm.dylib" | "libjvm.a" | "jvm.dll"
    ) {
        return None;
    }

    let inventory = compact_mod_inventory(text, text);
    let uploaded_inventory = text
        .split_once("---- full mod list (id version) ----\n")
        .map_or("", |(_, tail)| {
            tail.split("\n---- ").next().unwrap_or_default().trim()
        });
    let inventory = if inventory.is_empty() {
        uploaded_inventory
    } else {
        &inventory
    };
    let owner = native_library_owner(text, report, &frame_path, library, inventory);
    let title = match owner {
        Some(mod_id) => format!("{mod_id} crashed in native library {library}"),
        None => format!("Minecraft crashed in native library {library}"),
    };
    let detail = if matches!(signal, "SIGILL" | "EXCEPTION_ILLEGAL_INSTRUCTION") {
        let cpu = report
            .lines()
            .find_map(|line| line.strip_prefix("Host: "))
            .and_then(|host| host.split(',').next())
            .filter(|cpu| !cpu.is_empty());
        let cpu = cpu.map_or_else(|| "this CPU".to_owned(), |cpu| format!("this CPU ({cpu})"));
        match owner {
            Some(mod_id) => format!(
                "{mod_id}'s native code uses instructions that {cpu} doesn't support. Remove {mod_id} or replace it with a version that supports your CPU."
            ),
            None => format!(
                "{library} uses instructions that {cpu} doesn't support. If it came with a mod, remove that mod or replace it with a version that supports your CPU."
            ),
        }
    } else if let Some(mod_id) = owner {
        format!(
            "The game stopped with {signal} in {mod_id}'s native library. Update {mod_id} or try launching without it."
        )
    } else if let Some((driver, _)) = diagnose_log_rules(report, None, None)
        .filter(|(diagnosis, _)| diagnosis.title == "The graphics driver crashed")
    {
        return Some(Diagnosis::new(
            format!("{} ({library})", driver.title),
            driver.detail,
            Vec::new(),
        ));
    } else {
        format!("The game stopped with {signal} in {library}.")
    };
    Some(Diagnosis::new(
        title,
        detail,
        owner.into_iter().map(str::to_owned).collect(),
    ))
}

/// The crash is inside the Java runtime itself (`jvm.dll`, `libjvm.so`). The Java frames name only
/// what was running at the time, so a mod found there is mentioned but never blamed.
/// The diagnosis and the name of the JVM library (jvm.dll, libjvm.so...) the fatal error was in.
fn jvm_frame_diagnosis(text: &str, report: &str, fatal: &str) -> Option<(Diagnosis, String)> {
    let signal = fatal.strip_prefix("# ")?.split_whitespace().next()?;
    if !signal.starts_with("SIG") && !signal.starts_with("EXCEPTION_") {
        return None;
    }
    let frame = crate::stability::problematic_frame(report)?;
    let (_, rest) = frame.split_once('[')?;
    let (frame_path, _) = rest.split_once(']')?;
    let frame_path = frame_path.rsplit_once("+0x").map_or(frame_path, |(p, _)| p);
    let library = frame_path.replace('\\', "/").rsplit('/').next()?.to_owned();
    if !matches!(
        library.to_ascii_lowercase().as_str(),
        "libjvm.so" | "libjvm.dylib" | "libjvm.a" | "jvm.dll"
    ) {
        return None;
    }
    let inventory = compact_mod_inventory(text, text);
    let running = java_frame_owner(report, &inventory).map_or_else(String::new, |id| {
        format!(" It was running {id}'s code at the time, which does not make {id} the cause.")
    });
    let diagnosis = Diagnosis::new(
        format!("The Java runtime crashed ({library})"),
        format!(
            "The game stopped with {signal} inside {library}, the Java runtime itself.{running} Try the Java runtime Arctic recommends for this Minecraft version, update your graphics driver, and turn off overlays. If it keeps happening, test your RAM."
        ),
        Vec::new(),
    );
    Some((diagnosis, library))
}

/// The Java exception that took the game down just before a JVM fatal error (crash #1085). Vanilla
/// logs "Unreported exception thrown!" (or "Reported exception thrown!") and then builds its crash
/// report, which gathers slow system info on the render thread. A native crash during that hides the
/// exception behind the JVM's own error, but the exception is what the player can act on.
fn exception_before_fatal(text: &str, fatal_start: usize) -> Option<&str> {
    const MARKERS: [&str; 2] = ["Unreported exception thrown", "Reported exception thrown"];
    const MAX_LINES: usize = 400;
    const MAX_BYTES: usize = 128 * 1024;
    let before = &text[..fatal_start];
    // Byte-accurate offsets: split_inclusive keeps the "\r\n" or "\n" that lines() would drop.
    let mut offset = 0;
    let lines: Vec<(usize, &str)> = before
        .split_inclusive('\n')
        .map(|raw| {
            let start = offset;
            offset += raw.len();
            (start, raw.trim_end())
        })
        .collect();
    let at = lines.iter().rposition(|&(_, line)| {
        line.starts_with('[')
            && (line.contains("/ERROR]") || line.contains("/FATAL]"))
            && MARKERS.iter().any(|marker| line.contains(marker))
    })?;
    if lines.len() - at > MAX_LINES {
        return None;
    }
    let start = lines[at].0;
    let block = &before[start..];
    if block.len() > MAX_BYTES {
        return None;
    }
    // The record is the marker line and what follows until the next log entry or section.
    let mut end = block.find('\n').map_or(block.len(), |n| n + 1);
    for line in block[end..].split_inclusive('\n') {
        if exception_record_boundary(line) {
            break;
        }
        end += line.len();
    }
    let block = &block[..end];
    block
        .lines()
        .skip(1)
        .any(|line| line.trim_start().starts_with("at "))
        .then_some(block)
}

/// Names the exception in `block` and notes the JVM crash that followed as a side effect.
fn exception_before_fatal_diagnosis(
    block: &str,
    fatal: &str,
    library: &str,
) -> (Diagnosis, String) {
    let signal = fatal
        .strip_prefix("# ")
        .and_then(|f| f.split_whitespace().next())
        .unwrap_or("a fatal error");
    let lines: Vec<&str> = block.lines().skip(1).map(str::trim).collect();
    let top_line = lines
        .iter()
        .copied()
        .find(|line| !line.is_empty() && !line.starts_with("at "))
        .unwrap_or_default();
    // The last "Caused by:" is the root cause of the chain; name that rather than a wrapper.
    let root = lines
        .iter()
        .rposition(|line| line.starts_with("Caused by: "));
    let exception_line = root
        .and_then(|n| lines[n].strip_prefix("Caused by: "))
        .map_or(top_line, str::trim);
    let name = exception_line
        .split(|c: char| c == ':' || c.is_whitespace())
        .next()
        .unwrap_or_default();
    let frame = lines[root.unwrap_or(0)..]
        .iter()
        .find(|line| line.starts_with("at "))
        .map(|line| line.replace("knot//", ""));
    let note = format!(
        "The Java runtime then crashed ({signal} in {library}) while the game was building its crash report. That crash is a side effect, not the cause."
    );
    if let Some((diagnosis, _)) = diagnose_log_rules(block, None, None) {
        let detail = format!("{} {note}", diagnosis.detail);
        return (
            Diagnosis {
                detail,
                ..diagnosis
            },
            head_of(exception_line, 2048).to_owned(),
        );
    }
    let at = frame.map_or_else(String::new, |f| format!(" It was thrown at {f}."));
    let message = head_of(exception_line, 400);
    (
        Diagnosis::new(
            format!("Minecraft crashed with {name}"),
            format!("The game threw an unhandled exception: {message}.{at} {note}"),
            Vec::new(),
        ),
        head_of(exception_line, 2048).to_owned(),
    )
}

pub(crate) fn java_fatal_diagnosis(text: &str) -> Option<(Diagnosis, String)> {
    let (fatal_start, report, fatal) = java_fatal_error_at(text)?;
    let compiler_thread = report.lines().any(|line| {
        line.trim_start().starts_with("Current thread ")
            && (line.contains("\"C2 CompilerThread") || line.contains("\"C1 CompilerThread"))
    });
    let mut lines = report.lines();
    let compile_task = lines
        .find_map(|line| line.trim_start().strip_prefix("Current CompileTask:"))
        .map(|task| {
            if task.trim().is_empty() {
                lines.next().unwrap_or_default()
            } else {
                task
            }
        });
    let diagnosis = if compiler_thread || compile_task.is_some() {
        let method =
            compile_task.and_then(|task| task.split_whitespace().find(|word| word.contains("::")));
        let task = method.map_or_else(String::new, |method| {
            format!(" Java was compiling {method} when it crashed.")
        });
        Diagnosis::new(
            "Java's JIT compiler crashed",
            format!(
                "A Java runtime bug or unstable hardware can cause this.{task} Clear the instance's custom Java setting to use the Java runtime Arctic recommends for this Minecraft version. If it happens again, test your RAM and turn off any CPU or RAM overclock."
            ),
            Vec::new(),
        )
    } else if let Some(native) = native_library_diagnosis(text, report, fatal) {
        native
    } else if let Some((jvm, library)) = jvm_frame_diagnosis(text, report, fatal) {
        // A Java exception logged just before the JVM crash is the real cause.
        if let Some(block) = exception_before_fatal(text, fatal_start) {
            return Some(exception_before_fatal_diagnosis(block, fatal, &library));
        }
        jvm
    } else {
        diagnose_log_rules(report, None, None).map_or_else(
            || {
                Diagnosis::new(
                    "The Java runtime crashed",
                    "Java reported a fatal error. Try the Java runtime Arctic recommends for this Minecraft version.",
                    Vec::new(),
                )
            },
            |(diagnosis, _)| diagnosis,
        )
    };
    Some((diagnosis, head_of(fatal, 2048).to_owned()))
}

/// The JVM could not get memory from the system (Windows: the paging file is too small, errno 1455).
const JVM_MEMORY_FAILURE: &str = r"There is insufficient memory for the Java Runtime Environment|Native memory allocation \(mmap\) failed|errno=1455";

const MEMORY_SETTING_TITLE: &str = "Not enough memory for the memory setting";

fn jvm_memory_failure_re() -> &'static Regex {
    static RE: OnceLock<Regex> = OnceLock::new();
    RE.get_or_init(|| Regex::new(JVM_MEMORY_FAILURE).unwrap())
}

fn paging_file_full(text: &str) -> bool {
    text.contains("errno=1455")
        || text
            .to_ascii_lowercase()
            .contains("paging file is too small")
}

fn has_jvm_memory_failure(text: &str) -> bool {
    jvm_memory_failure_re().is_match(text) || paging_file_full(text)
}

/// The line that names a fatal JVM memory failure, for the report's first error. Keeps the `# `
/// prefix of the hs_err line, which the server recognizes.
fn jvm_memory_failure_line(text: &str) -> Option<&str> {
    let hs_err = |needle: &str| {
        text.lines()
            .find(|l| l.contains(needle))
            .and_then(|l| l.find("# ").map(|i| &l[i..]))
    };
    hs_err("# Native memory allocation (mmap) failed")
        .or_else(|| hs_err("# There is insufficient memory for the Java Runtime Environment"))
        .or_else(|| {
            text.lines()
                .find(|l| l.contains("os::commit_memory") && l.contains("failed"))
        })
        .or_else(|| text.lines().find(|l| jvm_memory_failure_re().is_match(l)))
}

pub(crate) fn native_diagnosis(text: &str) -> Option<(Diagnosis, String)> {
    // A JVM that could not get memory exits with a native code, but memory is the cause.
    if has_jvm_memory_failure(text) {
        return None;
    }
    if text.contains("---- Minecraft Crash Report ----")
        || text.contains("---- crash report ----\n")
        || text.contains("A fatal error has been detected by the Java Runtime Environment")
    {
        return None;
    }
    static EXIT: OnceLock<Regex> = OnceLock::new();
    let re = EXIT.get_or_init(|| Regex::new(r"(?i)exit code -?\d+ \(0x([0-9a-f]{8})").unwrap());
    let fault = text
        .lines()
        .find_map(|line| line.strip_prefix("[Arctic diagnostics] native fault: module="));
    // Exit -1 and other failure statuses are native-looking only when Windows named the
    // faulting module; a "no matching Application Error" line never changes a diagnosis.
    let matched = re.captures_iter(text).find(|c| {
        u32::from_str_radix(&c[1], 16).is_ok_and(|n| {
            crate::native_crash::is_native(n as i32) || (fault.is_some() && n >= 0x8000_0000)
        })
    })?;
    let module = fault.map(|s| s.split(';').next().unwrap_or(s));
    // Windows found the process heap damaged. The module it stopped in only noticed the damage.
    let heap = matched[1].eq_ignore_ascii_case("C0000374");
    let mut title = match (heap, module) {
        (false, None) => "Minecraft crashed in native code".to_owned(),
        (false, Some(m)) => format!("Minecraft crashed in native code ({m})"),
        (true, None) => "Minecraft crashed in native code (Windows heap corruption)".to_owned(),
        (true, Some(m)) => {
            format!("Minecraft crashed in native code (Windows heap corruption, {m})")
        }
    };
    let owner = fault.and_then(|f| f.split("; bundled mod=").nth(1));
    if let Some(owner) = owner {
        title.push_str(&format!(" — {owner}"));
    }
    let advice = match module.map(str::to_ascii_lowercase) {
        Some(m) if gpu_driver_module(&m) => {
            "The faulting module is a graphics driver. Update your graphics driver and try without shaders."
        }
        Some(m) if m == "jvm.dll" => {
            "The faulting module is the Java runtime. Try repairing or updating Java."
        }
        Some(_) => {
            "Windows identified the faulting native library. If it is bundled with a mod, update that mod or try without it. The faulting module alone does not prove the root cause."
        }
        None => {
            "The cause is unknown. The native exit code and game logs were captured, but no matching Windows faulting module was available. A driver, overlay, mod native library, or Java runtime may be involved."
        }
    };
    let owner_advice = owner
        .map(|o| format!("The DLL is bundled with {o}; update that mod or try without it. "))
        .unwrap_or_default();
    let driver_hint = old_only_adapter_hint(text)
        .map(|h| format!(" {h}"))
        .unwrap_or_default();
    let heap_advice = if heap {
        "Windows stopped the game because native code damaged its memory (heap corruption, 0xC0000374). The library Windows stopped in is often not the one that did the damage. "
    } else {
        ""
    };
    Some((
        Diagnosis::new(
            title,
            format!(
                "{heap_advice}{owner_advice}{advice}{driver_hint} No Java fatal-error log or Minecraft crash report was found; fail-fast exits can prevent Java from writing one."
            ),
            Vec::new(),
        ),
        fault.map_or_else(
            || matched[0].to_owned(),
            |f| format!("[Arctic diagnostics] native fault: module={f}"),
        ),
    ))
}

/// A hint when the only real graphics adapter has a driver older than five years. Generic and
/// virtual adapters are ignored; an adapter with no known driver date never triggers it.
fn old_only_adapter_hint(text: &str) -> Option<String> {
    let cutoff = chrono::Utc::now()
        .date_naive()
        .checked_sub_months(chrono::Months::new(OLD_ADAPTER_DRIVER_MONTHS));
    let adapters = display_adapters(text);
    let real: Vec<_> = adapters
        .iter()
        .filter(|a| !is_generic_adapter(&a.name))
        .collect();
    let only = real.first()?;
    // The same device can be listed twice with different driver entries; every one must be old.
    if real
        .iter()
        .any(|a| a.name != only.name || !is_old_driver(a, cutoff))
    {
        return None;
    }
    Some(format!(
        "The graphics driver for {} is very old (from {}). Update it from the GPU or PC maker, because an outdated driver can crash Minecraft in native code.",
        only.name, only.date?
    ))
}

/// A graphics driver DLL (lowercase file name): AMD, NVIDIA and Intel user-mode drivers.
fn gpu_driver_module(module: &str) -> bool {
    [
        "nvoglv", "nvwgf2", "nvd3dum", "nvldumd", "atio6axx", "atig6pxx", "atioglxx",
    ]
    .iter()
    .any(|p| module.starts_with(p))
        || [
            "amdvlk", "amdxc", "amdxx", "atidxx", "aticfx", "amdocl", "igvk", "igdrcl",
        ]
        .iter()
        .any(|p| module.starts_with(p))
        || (module.starts_with("ig") && (module.contains("icd") || module.contains("umd")))
}

/// A Minecraft mismatch is the cause even when the same report also lists
/// missing libraries for the incompatible mods.
fn fabric_wrong_game(text: &str) -> Option<(Diagnosis, String)> {
    static WRONG_GAME: OnceLock<Regex> = OnceLock::new();
    let re = WRONG_GAME.get_or_init(|| Regex::new(
        r"Mod '([^\r\n]+?)' \(([\w.-]+)\) \S+ requires [^\r\n]+? of (?:mod )?'Minecraft' \(minecraft\), but only the wrong version is present: ([^!\s]+)"
    ).unwrap());
    let mut matches = re.captures_iter(text).peekable();
    let first = matches.peek()?;
    let have = first.get(3)?.as_str();
    let matched = first.get(0)?.as_str();
    // An old loader is what Fabric's own fix line says to change, and nested modules then
    // report the same loader requirement plus a Minecraft range they can't satisfy.
    if let Some(old_loader) = fabric_loader_too_old(text, have) {
        return Some((old_loader, head_of(matched, 2048).to_owned()));
    }
    let vanilla = text.contains("Launching Vanilla (") || text.contains("-Darctic.brand=vanilla");
    let mut seen = std::collections::HashSet::new();
    let mut names = Vec::new();
    let mut targets = Vec::new();
    let mut performance = Vec::new();
    for m in matches {
        let (name, id) = (m.get(1)?.as_str(), m.get(2)?.as_str());
        if seen.insert(id) {
            let (shown, target) = top_level_mod(text, id).map_or_else(
                || (name.to_owned(), name.to_owned()),
                |(shown, jar)| {
                    let target = jar.unwrap_or_else(|| shown.clone());
                    (shown, target)
                },
            );
            if !names.contains(&shown) {
                names.push(shown);
                targets.push(target);
            }
            if vanilla && crate::mods::performance::is_performance_mod(id) {
                performance.push(name);
            }
        }
    }
    let summary = if names.len() == 1 {
        "1 mod is for a different Minecraft version".to_owned()
    } else {
        format!("{} mods are for a different Minecraft version", names.len())
    };
    let mut detail = format!(
        "Minecraft {have} cannot load these mods: {}.",
        names.join(", ")
    );
    if performance.is_empty() {
        detail.push_str(" Switch them off, or update them from the instance's Mods page.");
    } else {
        detail.push_str(&format!(
            " Arctic's Performance mods from another Minecraft version are still in this Vanilla instance: {}.",
            performance.join(", ")
        ));
    }
    Some((
        Diagnosis {
            fix: Some(Fix::DisableMods(targets)),
            ..Diagnosis::new(format!("{summary}: {}", names.join(", ")), detail, names)
        },
        head_of(matched, 2048).to_owned(),
    ))
}

/// File names from the report's "instance mods" section.
fn instance_jars(text: &str) -> Vec<&str> {
    let Some((_, rest)) =
        text.split_once("---- instance mods (file name | mod version, when known) ----")
    else {
        return Vec::new();
    };
    rest.lines()
        .skip(1)
        .take_while(|line| !line.trim().is_empty() && !line.starts_with("----"))
        .filter_map(|line| line.split(" | ").next())
        .map(str::trim)
        .filter(|file| file.to_ascii_lowercase().ends_with(".jar"))
        .collect()
}

fn file_starts_with_id(file: &str, id: &str) -> bool {
    let (file, id) = (file.to_ascii_lowercase(), id.to_ascii_lowercase());
    file.strip_prefix(&id)
        .is_some_and(|rest| rest.chars().next().is_none_or(|c| !c.is_ascii_alphabetic()))
}

fn alnum_lower(s: &str) -> String {
    s.chars()
        .filter(char::is_ascii_alphanumeric)
        .map(|c| c.to_ascii_lowercase())
        .collect()
}

/// The top-level mod a player can switch off for a nested Jar-in-Jar module id such as
/// `optifabric-mixin`: its display name and, when known, its jar. `None` for a top-level mod.
///
/// Siblings such as `sodium` and `sodium-extra` share a prefix, so an id is only remapped when
/// the instance's mod list is known and no installed jar carries the id itself (ignoring case
/// and separators: `SodiumExtra-1.0.jar` is `sodium-extra`). Without that list nothing proves
/// the module is nested, so it stays as reported.
fn top_level_mod(text: &str, id: &str) -> Option<(String, Option<String>)> {
    static LISTED: OnceLock<Regex> = OnceLock::new();
    let jars = instance_jars(text);
    if jars.is_empty() {
        return None;
    }
    let id_flat = alnum_lower(id);
    if jars
        .iter()
        .any(|jar| file_starts_with_id(jar, id) || alnum_lower(jar).starts_with(&id_flat))
    {
        return None;
    }
    let jar_for = |parent: &str| {
        let mut found = jars.iter().filter(|jar| file_starts_with_id(jar, parent));
        match (found.next(), found.next()) {
            (Some(jar), None) => Some((*jar).to_owned()),
            _ => None,
        }
    };
    // The parent is listed too: its id is the nested id minus a module suffix.
    let listed =
        LISTED.get_or_init(|| Regex::new(r"(?:Mod|mod) '([^'\r\n]+)' \(([^)\s]+)\)").unwrap());
    let id_lower = id.to_ascii_lowercase();
    let parent = listed
        .captures_iter(text)
        .filter(|c| {
            let parent = c[2].to_ascii_lowercase();
            id_lower.len() > parent.len()
                && id_lower.starts_with(&parent)
                && id_lower[parent.len()..].starts_with(['-', '_', '.'])
        })
        .max_by_key(|c| c[2].len());
    if let Some(c) = parent {
        return Some((c[1].to_owned(), jar_for(&c[2])));
    }
    // No parent listed: the one installed jar that starts with the nested id's first word.
    let stem = id.split(['-', '_']).next().filter(|s| s.len() >= 3)?;
    if stem.len() == id.len() {
        return None;
    }
    let jar = jar_for(stem)?;
    Some((jar.clone(), Some(jar)))
}

/// Fabric's "requires version X or later of mod 'Fabric Loader'" failure, with the installed
/// and required loader versions, ahead of any wrong-Minecraft-version noise from nested modules.
fn fabric_loader_too_old(text: &str, minecraft: &str) -> Option<Diagnosis> {
    static NEEDS: OnceLock<Regex> = OnceLock::new();
    static REPLACE: OnceLock<Regex> = OnceLock::new();
    let needs = NEEDS.get_or_init(|| Regex::new(
        r"Mod '([^\r\n]+?)' \(([\w.-]+)\) \S+ requires version (\S+) or later of mod 'Fabric Loader' \(fabricloader\), but only the wrong version is present: ([^!\s]+)"
    ).unwrap());
    let replace = REPLACE.get_or_init(|| {
        Regex::new(
            r"Replace mod 'Fabric Loader' \(fabricloader\) (\S+) with version (\S+) or later",
        )
        .unwrap()
    });
    let mut required: Option<String> = None;
    let mut installed: Option<String> = None;
    let mut owners: Vec<String> = Vec::new();
    for c in needs.captures_iter(text) {
        if required
            .as_deref()
            .is_none_or(|r| compare_versions(&c[3], r).is_gt())
        {
            required = Some(c[3].to_owned());
        }
        installed.get_or_insert_with(|| c[4].to_owned());
        let owner = top_level_mod(text, &c[2]).map_or_else(|| c[1].to_owned(), |(n, _)| n);
        if !owners.contains(&owner) {
            owners.push(owner);
        }
    }
    if let Some(c) = replace.captures(text) {
        installed = Some(c[1].to_owned());
        if required
            .as_deref()
            .is_none_or(|r| compare_versions(&c[2], r).is_gt())
        {
            required = Some(c[2].to_owned());
        }
    }
    let required = required?;
    let installed = installed
        .or_else(|| fabric_loader_startup(text).map(|(_, v)| v.to_owned()))
        .unwrap_or_else(|| "an older version".to_owned());
    let who = if owners.is_empty() {
        "Some mods".to_owned()
    } else {
        owners.join(", ")
    };
    let also = also_update(text, &resolver_updates(text), Some("fabricloader"));
    Some(Diagnosis {
        fix: Some(Fix::UpdateLoader),
        ..Diagnosis::new(
            format!("Fabric Loader too old ({installed}; needs {required} or later)"),
            format!(
                "{who} need Fabric Loader {required} or later, but this instance has {installed} (Minecraft {minecraft}). Update Fabric Loader in the instance's settings (Loader). The Minecraft-version complaints in the same log come from modules bundled inside those mods and are not the cause to fix first.{also}"
            ),
            owners,
        )
    })
}

fn fabric_loader_startup(text: &str) -> Option<(&str, &str)> {
    text.lines().rev().find_map(|line| {
        let (_, loading) = line.split_once("Loading Minecraft ")?;
        let (_, loader) = loading.split_once(" with Fabric Loader ")?;
        Some((line, loader.split_whitespace().next()?))
    })
}

fn fabric_mixinextras_cast(text: &str) -> Option<(Diagnosis, String)> {
    let (_, version) = fabric_loader_startup(text)?;
    // MixinExtras read a redirect's list of targets as a single annotation.
    // https://github.com/LlamaLad7/MixinExtras/commit/78b31b1f
    static CAST: OnceLock<Regex> = OnceLock::new();
    let cast = CAST.get_or_init(|| {
        Regex::new(r"java\.lang\.ClassCastException: (?:class )?java\.util\.ArrayList cannot be cast to (?:class )?org\.objectweb\.asm\.tree\.AnnotationNode(?:[\s(]|$)").unwrap()
    });
    let tail = tail_of(text, MAX_TEXT);
    let exception = cast.find_iter(tail).find_map(|matched| {
        let mut lines = tail[matched.start()..].lines();
        let exception = lines.next()?;
        lines
            .map(|line| {
                line.strip_prefix(VANILLA_CRASH_TRACE)
                    .unwrap_or(line)
                    .trim_start()
            })
            .map_while(|line| line.strip_prefix("at "))
            .filter_map(|frame| frame.split_once('('))
            .any(|(method, _)| {
                let method = method.rsplit_once('/').map_or(method, |(_, name)| name);
                method.starts_with("com.llamalad7.mixinextras.")
            })
            .then_some(exception)
    })?;
    Some((
        Diagnosis {
            fix: Some(Fix::UpdateLoader),
            ..Diagnosis::new(
                "MixinExtras crashed on Fabric",
                format!(
                    "Try updating Fabric Loader {version}. If the crash continues, check for mod updates too."
                ),
                Vec::new(),
            )
        },
        head_of(exception, 2048).to_owned(),
    ))
}

fn diagnose_match(text: &str, java: Option<&str>) -> Option<(Diagnosis, String)> {
    diagnose_crash_match(text, java).or_else(|| hang_diagnosis(text, None))
}

fn diagnose_crash_match(text: &str, java: Option<&str>) -> Option<(Diagnosis, String)> {
    if let Some(disk_full) = disk_full_diagnosis(text) {
        return Some(disk_full);
    }
    if let Some(caller) = logged_vanilla_crash_save_failure(text) {
        let captured = captured_vanilla_crash(text);
        let (cause, matched) = captured
            .as_deref()
            .and_then(|trace| diagnose_rules(trace, java, None, &[]))
            .map_or_else(
                || {
                    (
                        None,
                        head_of(vanilla_crash_trace(text).next().unwrap_or(caller), 2048)
                            .to_owned(),
                    )
                },
                |(cause, matched)| (Some(cause), matched),
            );
        return Some((vanilla_crash_diagnosis(text, cause), matched));
    }
    diagnose_rules(text, java, None, &[])
}

fn launchwrapper_java_mismatch(text: &str) -> Option<(Diagnosis, String)> {
    const EXCEPTION: &str = "java.lang.ClassCastException: ";
    const CAST: &str = "jdk.internal.loader.ClassLoaders$AppClassLoader cannot be cast to ";
    const TARGET: &str = "java.net.URLClassLoader";
    let mut lines = text.lines().peekable();
    let error = loop {
        let line = lines.next()?;
        if let Some((prefix, message)) = line.split_once(EXCEPTION)
            && let Some(target) = message
                .trim_start_matches("class ")
                .trim_start_matches("java.base/")
                .strip_prefix(CAST)
            && target
                .trim_start_matches("class ")
                .trim_start_matches("java.base/")
                .split_whitespace()
                .next()
                == Some(TARGET)
            && lines.peek().is_some_and(|frame| {
                frame
                    .trim_start()
                    .starts_with("at net.minecraft.launchwrapper.Launch.")
            })
        {
            break &line[prefix.len()..];
        }
    };
    let major = text
        .lines()
        .rev()
        .find_map(crate::launch::process::diagnosed_runtime_major)
        .filter(|&major| major >= 9);
    let version = major.map_or_else(|| "9 or newer".to_owned(), |major| major.to_string());
    Some((
        Diagnosis::new(
            format!("{JAVA_8_MISMATCH_TITLE} {version}"),
            CUSTOM_JAVA_FIX,
            Vec::new(),
        ),
        head_of(error, 2048).to_owned(),
    ))
}

/// The launched Java's major version: Arctic's own diagnostics line (`Java major=N`, anchored so
/// unrelated log text can't match), else the same-runtime probe. `None` when unknown.
fn launch_java_major(text: &str) -> Option<u32> {
    static LINE: OnceLock<Regex> = OnceLock::new();
    let re = LINE.get_or_init(|| {
        Regex::new(r"(?m)^\[Arctic diagnostics\] cwd=[^\n]*; Java major=(\d+)\s*$").unwrap()
    });
    re.captures_iter(text)
        .last()
        .and_then(|c| c[1].parse().ok())
        .or_else(|| {
            text.lines()
                .rev()
                .find_map(crate::launch::process::diagnosed_runtime_major)
        })
}

fn damaged_jar_diagnosis(text: &str, mods_dir: Option<&Path>) -> Option<(Diagnosis, String)> {
    static READING_JAR: OnceLock<Regex> = OnceLock::new();
    static BROKEN_ZIP: OnceLock<Regex> = OnceLock::new();
    let reading_jar = READING_JAR.get_or_init(|| {
        Regex::new(r#"(?i)\berror reading[ \t]+["']?(.+?\.jar)(?:["']?[ \t]*$|["']?[:!)])"#)
            .unwrap()
    });
    let broken_zip = BROKEN_ZIP.get_or_init(|| {
        Regex::new(
            r"(?i)\bZipException:[ \t]+(?:zip END header not found|invalid LOC header|zip file is empty)\b",
        )
        .unwrap()
    });
    let mut suspect = None;
    for line in text.lines().map(str::trim_start) {
        let broken = broken_zip.is_match(line);
        if let Some(reading) = reading_jar.captures(line) {
            suspect = reading.get(1).map(|path| path.as_str());
        } else if !broken
            && !["at ", "... ", "Caused by: "]
                .iter()
                .any(|prefix| line.starts_with(prefix))
        {
            suspect = None;
        }
        if broken
            && let Some(path) = suspect
            && let Some((file, repair)) = damaged_jar_location(path, mods_dir)
        {
            let action = if repair {
                "Arctic will re-download it on the next launch."
            } else {
                "Re-download this mod and replace the damaged file."
            };
            return Some((
                Diagnosis {
                    repair,
                    ..Diagnosis::new(
                        "A game file was damaged",
                        format!("Minecraft couldn't read {file}. {action}"),
                        Vec::new(),
                    )
                },
                head_of(line, 2048).to_owned(),
            ));
        }
    }
    None
}

/// A line that continues the error above it: an indented or `at` stack frame, `... N more`,
/// a `Caused by:` / `Suppressed:` line, or an XML-style tag line.
fn is_continuation(line: &str) -> bool {
    let t = line.trim_start();
    line.starts_with([' ', '\t'])
        || t.starts_with("at ")
        || t.starts_with("... ")
        || t.starts_with("Caused by:")
        || t.starts_with("Suppressed:")
        || t.starts_with('<')
}

/// Fabric's or Quilt's own remap/processed-mods cache holds a truncated jar. Arctic deletes it before the
/// next launch (`launch::fabric_cache`), so this needs no library repair.
fn fabric_cache_diagnosis(text: &str) -> Option<(Diagnosis, String)> {
    static OPENING: OnceLock<Regex> = OnceLock::new();
    static BROKEN_ZIP: OnceLock<Regex> = OnceLock::new();
    let opening = OPENING.get_or_init(|| {
        Regex::new(
            r"(?i)\berror (?:opening|reading)[ \t]+[^\r\n]*?[/\\](\.fabric|\.cache[/\\]quilt_loader|\.quilt_loader)[/\\](?:remappedJars|processedMods)[/\\][^\r\n]*?\.jar",
        )
        .unwrap()
    });
    let broken_zip = BROKEN_ZIP.get_or_init(|| {
        Regex::new(
            r"(?i)\bZipException\b|\bzip END header not found|\binvalid (?:LOC|CEN) header|\bzip file is empty",
        )
        .unwrap()
    });
    let lines: Vec<&str> = text.lines().collect();
    for (i, line) in lines.iter().enumerate() {
        let Some(caps) = opening.captures(line) else {
            continue;
        };
        let m = caps.get(0).unwrap();
        let fabric = caps.get(1).is_some_and(|c| c.as_str() == ".fabric");
        // The zip error is on the same line (`error opening X.jar: java.util.zip.ZipException: ...`)
        // or in the `Caused by:` lines right after it.
        let same = broken_zip.is_match(&line[m.end()..]);
        // Look a few lines further, but only across the stack trace / `Caused by` / XML-ish
        // continuation lines, so an unrelated later error is not matched.
        let next = lines
            .iter()
            .skip(i + 1)
            .take(8)
            .take_while(|l| is_continuation(l))
            .any(|l| broken_zip.is_match(l));
        if same || next {
            let (title, detail) = if fabric {
                (
                    "Fabric's remapped game cache is damaged",
                    "Fabric's cached remapped jar (in the instance's .fabric folder) is damaged, most likely because an earlier launch was stopped while writing it. Arctic clears it automatically on the next launch: press Play again.",
                )
            } else {
                (
                    "The loader's remapped game cache is damaged",
                    "The loader's cached remapped jar (in the instance's .cache/quilt_loader folder) is damaged, most likely because an earlier launch was stopped while writing it. Arctic clears it automatically on the next launch: press Play again.",
                )
            };
            return Some((
                Diagnosis::new(title, detail, Vec::new()),
                head_of(line, 2048).to_owned(),
            ));
        }
    }
    None
}

/// A damaged game jar that the log doesn't name with an "error reading" line: the loader's
/// remapping of the client jar, or a library class that can't be read from its (broken) jar.
fn damaged_game_jar_diagnosis(text: &str) -> Option<(Diagnosis, String)> {
    static REMAPPING: OnceLock<Regex> = OnceLock::new();
    static LIBRARY_CLASS: OnceLock<Regex> = OnceLock::new();
    static BROKEN_ZIP: OnceLock<Regex> = OnceLock::new();
    let remapping = REMAPPING.get_or_init(|| {
        Regex::new(r"(?i)error remapping game jars \[[^\]\r\n]*[/\\]versions[/\\][^\]\r\n]*\]")
            .unwrap()
    });
    let library_class = LIBRARY_CLASS.get_or_init(|| {
        Regex::new(
            r"Failed to load class file for '((?:io\.netty|com\.mojang|net\.minecraft|org\.lwjgl|org\.apache|org\.slf4j|org\.joml|com\.google|it\.unimi|org\.objectweb|org\.spongepowered|net\.fabricmc\.(?:loader|tinyremapper))\.[\w.$]*)'",
        )
        .unwrap()
    });
    let broken_zip = BROKEN_ZIP.get_or_init(|| {
        Regex::new(
            r"(?i)\bZipException:[ \t]+(?:ZipFile[ \t]+)?(?:zip END header not found|invalid LOC header|invalid CEN header|zip file is empty)",
        )
        .unwrap()
    });
    let line_of = |at: usize| {
        let start = text[..at].rfind('\n').map_or(0, |i| i + 1);
        head_of(text[start..].lines().next().unwrap_or(""), 2048).to_owned()
    };
    let (what, evidence) = if let Some(m) = remapping.find(text) {
        // Fabric's remapper reads the client jar first; a bad manifest or zip means a bad download.
        let reason = text.contains("invalid manifest format")
            || text.contains("Incomplete remapped file")
            || broken_zip.is_match(text)
            || text.contains("ZipException");
        if !reason {
            return None;
        }
        ("Minecraft's own game file".to_owned(), line_of(m.start()))
    } else if let Some(zip) = broken_zip.find(text)
        && let Some(class) = library_class.captures(text)
    {
        (
            format!("the game library holding {}", class[1].replace('/', ".")),
            line_of(zip.start()),
        )
    } else {
        return None;
    };
    Some((
        Diagnosis {
            repair: true,
            ..Diagnosis::new(
                "A game file was damaged",
                format!(
                    "Minecraft couldn't read {what}: a downloaded file is damaged. This is not a mod problem. Arctic will check the game's files and re-download the damaged one the next time you press Play."
                ),
                Vec::new(),
            )
        },
        evidence,
    ))
}

fn damaged_jar_location(path: &str, mods_dir: Option<&Path>) -> Option<(String, bool)> {
    // Logs can come from a different OS and can have their home directory redacted.
    let normalized = path.replace('\\', "/");
    let (parent, file) = normalized.rsplit_once('/')?;
    let folders: Vec<_> = parent.split('/').collect();
    if folders.contains(&"..") {
        return None;
    }
    let repair = folders.windows(2).any(|pair| {
        pair[0].eq_ignore_ascii_case("shared")
            && (pair[1].eq_ignore_ascii_case("libraries")
                || pair[1].eq_ignore_ascii_case("versions"))
    });
    let player_mod = folders.windows(4).any(|part| {
        part[0].eq_ignore_ascii_case("instances")
            && part[2].eq_ignore_ascii_case("minecraft")
            && part[3].eq_ignore_ascii_case("mods")
    }) || mods_dir.is_some_and(|dir| {
        let dir = dir.to_string_lossy().replace('\\', "/");
        normalized
            .to_ascii_lowercase()
            .strip_prefix(&dir.to_ascii_lowercase())
            .is_some_and(|suffix| suffix.starts_with('/'))
    });
    (repair || player_mod).then(|| (file.to_owned(), repair))
}

fn diagnose_rules(
    text: &str,
    java: Option<&str>,
    mods_dir: Option<&Path>,
    mods: &[crate::crash_conflicts::InstalledMod],
) -> Option<(Diagnosis, String)> {
    if let Some(unreadable) = non_ansi_runtime_diagnosis(text) {
        return Some(unreadable);
    }
    if let Some(fatal) = java_fatal_diagnosis(text) {
        return Some(fatal);
    }
    if let Some(runtime) = runtime_diagnosis(text) {
        return Some(runtime);
    }
    if let Some(modes) = lwjgl_no_display_modes_diagnosis(text) {
        return Some(modes);
    }
    if let Some(native) = native_diagnosis(text) {
        return Some(native);
    }
    if let Some(driver) = graphics_driver_crash_diagnosis(text) {
        return Some(driver);
    }
    if let Some(dependency) = forge_dependency_diagnosis(text) {
        return Some(dependency);
    }
    if let Some(missing) = iris_without_sodium_diagnosis(text) {
        return Some(missing);
    }
    if let Some(damaged) = fabric_cache_diagnosis(tail_of(text, MAX_TEXT)) {
        return Some(damaged);
    }
    if let Some(damaged) = damaged_jar_diagnosis(tail_of(text, MAX_TEXT), mods_dir) {
        return Some(damaged);
    }
    if let Some(damaged) = damaged_game_jar_diagnosis(tail_of(text, MAX_TEXT)) {
        return Some(damaged);
    }
    if let Some(mismatch) = launchwrapper_java_mismatch(tail_of(text, MAX_TEXT)) {
        return Some(mismatch);
    }
    if let Some((diagnosis, error)) = crate::crash_suspect::diagnose_foreign_render_pass(text, mods)
    {
        return Some((diagnosis, head_of(error, 2048).to_owned()));
    }
    if let Some((diagnosis, error)) = crate::crash_suspect::diagnose_iris_pipeline_clash(text, mods)
    {
        return Some((diagnosis, head_of(error, 2048).to_owned()));
    }
    if let Some((diagnosis, error)) = crate::crash_suspect::diagnose_threading(text, mods_dir, mods)
    {
        return Some((diagnosis, head_of(error, 2048).to_owned()));
    }
    if let Some((diagnosis, error)) =
        crate::crash_suspect::diagnose_unassigned_entity(text, mods_dir, mods)
    {
        return Some((diagnosis, error.to_owned()));
    }
    if let Some(driver) = sodium_driver_diagnosis(text) {
        return Some(driver);
    }
    if let Some(corrupt) = sodium_options_diagnosis(text) {
        return Some(corrupt);
    }
    if let Some(mixinextras) = fabric_mixinextras_cast(text) {
        return Some(mixinextras);
    }
    let full_text = text;
    let text = tail_of(text, MAX_TEXT);

    if let Some(quilt) = quilt_load_error(text) {
        return Some(quilt);
    }

    if let Some(registry) = registry_sync_diagnosis(text) {
        return Some(registry);
    }

    static ONECONFIG_FAILURE: OnceLock<Regex> = OnceLock::new();
    let oneconfig_failure = ONECONFIG_FAILURE.get_or_init(|| Regex::new(r"(?im)^.*(?:OneConfig[^\r\n]*failed to download|(?:failed to download)[^\r\n]*(?:OneConfig|polyfrost)).*$").unwrap());
    if let Some(matched) = oneconfig_failure.find(text) {
        return Some((
            Diagnosis::new(
                "A Polyfrost mod couldn't download OneConfig (network)",
                "Patcher and other Polyfrost mods download OneConfig from Polyfrost's servers at startup, and the game stops when that fails. Arctic no longer installs Patcher or OneConfig, and removes the copies it installed earlier when the game starts. If you added Patcher or another OneConfig mod yourself, check your connection or take it out of the instance's mods folder.",
                vec!["Patcher".into(), "OneConfig".into()],
            ),
            head_of(matched.as_str(), 2048).to_owned(),
        ));
    }

    if let Some(namespace) = class_tweaker_namespace(text) {
        return Some(namespace);
    }

    if let Some(wrong_game) = fabric_wrong_game(text) {
        return Some(wrong_game);
    }

    if let Some((config, evidence)) = crate::crash_conflicts::diagnose_config(text, mods) {
        return Some((config, head_of(evidence, 2048).to_owned()));
    }

    // The fatal stack outranks anything logged before it: Arctic code on top of it is the cause,
    // not an unrelated mod's earlier error.
    if let Some((diagnosis, error)) = crate::crash_suspect::diagnose_arctic_on_top(text) {
        return Some((diagnosis, head_of(error, 2048).to_owned()));
    }

    // Last: an earlier mixin injection failure behind a follow-on null-level crash. Every more
    // specific rule above (and the log rules) answers first.
    // With no crash report (exit -1) the generic log rule would blame the failing mixin's mod
    // alone, so a level-null NPE logged after the failure (a positive signal) is checked first.
    let earlier = || crate::crash_conflicts::diagnose_earlier_mixin_failure(text, mods);
    if crash_exception(text).is_none()
        && let Some(found) = earlier()
    {
        return Some(found);
    }
    // The fallback reads the untrimmed log: the window line and the "shutdown hook" verdict sit
    // far from the end of a long log, and the rule's own line budget bounds what follows them.
    diagnose_log_rules(text, java, mods_dir)
        .or_else(earlier)
        .or_else(|| startup_native_exit_diagnosis(full_text))
}

const STARTUP_NATIVE_TITLE: &str =
    "The game closed right after its window opened (likely a graphics driver failure)";
const WINDOW_CREATED: &str = "Created window using SDL video driver";
const UNEXPECTED_SHUTDOWN: &str = "Detected unexpected shutdown during last game startup";

/// Last resort: the process died natively right after the window was created, with no Java or
/// Minecraft crash report, no hs_err, and no shutdown hook. Mostly a graphics driver failing in
/// context creation or its first frames.
///
/// Windows only: the #1105 evidence (SDL window, then the process vanishing with -1/NTSTATUS and
/// no shutdown hook) is a Windows signature. Elsewhere an abrupt exit is far more often an
/// OOM-killer SIGKILL or `kill -9`, which this rule would misname. Tests count as Windows.
fn startup_native_exit_diagnosis(text: &str) -> Option<(Diagnosis, String)> {
    startup_native_exit_diagnosis_on(text, cfg!(any(windows, test)))
}

fn startup_native_exit_diagnosis_on(text: &str, windows: bool) -> Option<(Diagnosis, String)> {
    const GAMEPLAY: [&str; 9] = [
        " joined the game",
        "Loading world",
        "Preparing spawn",
        "Starting integrated minecraft server",
        "Saving worlds",
        "Stopping!",
        "Connecting to ",
        "! For help, type",
        "Reloading ResourceManager",
    ];
    // Server-load lines such as "Loaded 1234 recipes"; a bare "Loaded " also starts mod-loader
    // lines during ordinary startup.
    let loaded_world_data = |line: &str| {
        line.starts_with("Loaded ") && (line.contains(" recipes") || line.contains(" advancements"))
            || line.contains("]: Loaded ")
                && (line.contains(" recipes") || line.contains(" advancements"))
    };
    if !windows
        || text.contains("---- Minecraft Crash Report ----")
        || text.contains("---- crash report ----\n")
        || text.contains("A fatal error has been detected by the Java Runtime Environment")
        || text.contains(VANILLA_CRASH)
        || ShutdownHook::from_log(text) != ShutdownHook::DidNotRun
        || has_exit_caller(text)
        // Only exit -1 or an NTSTATUS failure (0x80000000+) means a native death. Exit 1, 137
        // (SIGKILL) and the like are ordinary exits or external kills.
        || reported_exit_code(text).is_none_or(|code| code != -1 && (code as u32) < 0x8000_0000)
    {
        return None;
    }
    let after = &text[text.rfind(WINDOW_CREATED)?..];
    let window = after.lines().next()?;
    let previous_death = text.contains(UNEXPECTED_SHUTDOWN);
    let mut rest = 0;
    for line in after.lines().skip(1) {
        let line = line.trim();
        if line.is_empty()
            || line.starts_with("[Arctic diagnostics]")
            || line.starts_with("────")
            || line.contains(UNEXPECTED_SHUTDOWN)
        {
            continue;
        }
        if GAMEPLAY.iter().any(|m| line.contains(m)) || loaded_world_data(line) {
            return None;
        }
        rest += 1;
    }
    // Without a previous failed startup, only a log that ends almost at window creation counts.
    if rest > if previous_death { 60 } else { 12 } {
        return None;
    }
    let (names, old) = adapter_names(text);
    let mut detail = String::from(
        "Minecraft's process ended abruptly about a second after its window opened. There is no Java error, Minecraft crash report or JVM fatal-error log, and Java's shutdown hook did not run, so the game was stopped from native code. At this point it starts using the graphics driver, which makes a failing driver the most likely cause.",
    );
    if previous_death {
        detail.push_str(" The previous start ended the same way.");
    }
    if !names.is_empty() {
        detail.push_str(&format!(" The launcher detected {}.", names.join(", ")));
    }
    detail.push_str(" Update your graphics driver from your GPU maker's website (not only through Windows Update), then try again.");
    if old {
        detail.push_str(" The driver is old; a newer Minecraft version may not run on this hardware, so you could also try an older Minecraft version or turn off shaders.");
    }
    detail.push_str(
        " If it still fails, Arctic's game logs from this launch are the next thing to look at.",
    );
    Some((
        Diagnosis::new(STARTUP_NATIVE_TITLE, detail, Vec::new()),
        head_of(window, 2048).to_owned(),
    ))
}

fn diagnose_log_rules(
    text: &str,
    java: Option<&str>,
    mods_dir: Option<&Path>,
) -> Option<(Diagnosis, String)> {
    let secondary_report = crash_exception(text).is_some_and(secondary_stack);
    for (rule, re) in RULES.iter().zip(compiled()) {
        for c in re.captures_iter(text) {
            let matched = c.get(0)?;
            let start = text[..matched.start()].rfind('\n').map_or(0, |n| n + 1);
            let end = text[matched.start()..]
                .find('\n')
                .map_or(text.len(), |n| matched.start() + n);
            let line = &text[start..end];
            if class_loading_warning(line)
                || secondary_mod_failure(line)
                || (secondary_report && line.trim_start().starts_with("Suspected Mod"))
            {
                continue;
            }
            // Crash #1219: a Vulkan backend that failed to start and then fell back to OpenGL
            // explains nothing about a later failure.
            if rule.pattern.starts_with("VK_ERROR_[A-Z_]+")
                && recovered_backend_failure(text, matched.start())
            {
                continue;
            }
            // A WARN line, or a mixin target probe, never proves a mod failed.
            if (matches!(
                rule.pattern,
                crate::crash_conflicts::ARCTIC_INJECTION_FAILURE
                    | crate::crash_conflicts::FABRIC_MIXIN_APPLY_FAILURE
                    | crate::crash_conflicts::MIXIN_APPLY_FAILURE
                    | crate::crash_conflicts::MIXIN_CONFIG_PATTERN
                    | crate::crash_conflicts::EXPLICIT_MIXIN_FAILURE_PATTERN
            ) || rule.pattern.starts_with("MixinTransformerError"))
                && crate::crash_conflicts::mixin_warning(line)
            {
                continue;
            }
            if (rule.pattern.contains("NoSuchMethodError")
                || rule.pattern.contains("ClassNotFoundException"))
                // The JVM's missing entry point is fatal without an exception block.
                && !rule.pattern.contains("Could not find or load main class")
                && !fatal_linkage(text, matched.start())
            {
                continue;
            }
            let context = if rule.pattern == OUT_OF_MEMORY {
                java.unwrap_or(text)
            } else {
                text
            };
            let diagnosis = if rule.pattern == LINKAGE_ERROR
                && let Some(diagnosis) = missing_entrypoint_library(text, matched.start(), mods_dir)
            {
                diagnosis
            } else {
                (rule.explain)(&c, context)
            };
            if !diagnosis.title.is_empty() {
                // Arctic's rule goes by the last failure in the log, not by its first match.
                if rule.pattern == crate::crash_conflicts::ARCTIC_INJECTION_FAILURE {
                    let used = if diagnosis.title.starts_with("Arctic mixin ") {
                        crate::crash_conflicts::arctic_injection_line(text)
                    } else {
                        crate::crash_conflicts::mixin_failure_line(text)
                    };
                    return Some((diagnosis, head_of(used.unwrap_or(line), 2048).to_owned()));
                }
                // The mixin rules select the actual failure, which can differ from their first match.
                if matches!(
                    rule.pattern,
                    crate::crash_conflicts::MIXIN_CONFIG_PATTERN
                        | crate::crash_conflicts::EXPLICIT_MIXIN_FAILURE_PATTERN
                ) {
                    let line = crate::crash_conflicts::mixin_failure_line(text)?;
                    return Some((diagnosis, head_of(line, 2048).to_owned()));
                }
                return Some((diagnosis, head_of(line, 2048).to_owned()));
            }
        }
    }
    None
}

/// The exception must name a native library in a managed JDK layout. Other
/// UnsatisfiedLinkErrors are commonly caused by mods, LWJGL or system libraries.
pub(crate) fn runtime_native_error(line: &str) -> Option<regex::Match<'_>> {
    if !(line.contains("UnsatisfiedLinkError")
        || line.contains("The specified procedure could not be found")
        || line.contains("Can't find dependent libraries"))
    {
        return None;
    }
    const COMPONENT: &str = r"(?:java-runtime-[\w.-]+|jre-legacy(?:-x64)?)";
    static LIBRARY: OnceLock<Regex> = OnceLock::new();
    let library = LIBRARY.get_or_init(|| {
        Regex::new(&format!(
            r"(?i)(?P<runtime>[/\\]runtimes[/\\](?:{COMPONENT}|\.named[/\\]{COMPONENT}[/\\]Arctic Client))[/\\]{}",
            r#"(?:jre\.bundle[/\\]Contents[/\\]Home[/\\])?(?:jre[/\\])?(?:bin|lib)[/\\](?:[\w-]+[/\\])*[\w.-]+\.(?:dll|dylib|so(?:\.\d+)*)(?:$|[:\s)'"])"#,
        )).unwrap()
    });
    library.captures(line)?.name("runtime")
}

/// The launch's own lines about the Java it ran: the executable (the named copy or the
/// runtime's own) and its build identity. Nothing else of the command line (it has the token).
fn java_runtime_lines(log: &str) -> String {
    log.lines()
        .filter(|line| {
            line.contains("[Arctic diagnostics] runtime release:")
                || (line.contains("[Arctic diagnostics] cwd=") && line.contains("Java executable="))
        })
        .take(4)
        .map(|line| head_of(line.trim(), 2048))
        .collect::<Vec<_>>()
        .join("\n")
}

/// Title of the diagnosis for a runtime whose files are of two Java builds.
pub const RUNTIME_MIXED_TITLE: &str =
    "Java runtime is damaged (mixed versions), Arctic will reinstall it";

/// A JDK's own native method that could not be linked, or the JIT saying a core method has no
/// intrinsic: both mean the JVM library and the class library are of different Java builds.
/// Native methods of mods, LWJGL, shaderc and so on are other classes, and errors about a library
/// file (see [`runtime_native_error`]) are handled apart.
pub(crate) fn runtime_mixed_error(line: &str) -> bool {
    if line.contains("is annotated with @IntrinsicCandidate, but no compiler intrinsic is defined")
    {
        return true;
    }
    if !line.contains("UnsatisfiedLinkError") {
        return false;
    }
    static METHOD: OnceLock<Regex> = OnceLock::new();
    METHOD
        .get_or_init(|| {
            // UnsatisfiedLinkError: 'java.lang.Object java.lang.ref.Reference.get0()'
            Regex::new(
                r"UnsatisfiedLinkError:\s*'[\w.$\[\]]+\s+(?:java|javax|jdk|sun)\.[\w.$]+\.[\w$<>]+\([^)']*\)'",
            )
            .unwrap()
        })
        .is_match(line)
}

/// Arctic's launch line says whether the runtime was one it manages ("managed=true"; otherwise
/// the player's own Java, which Arctic can't reinstall). A log without the line (an older one)
/// or with "managed=false" is not taken as managed.
fn runtime_managed(text: &str) -> bool {
    text.lines()
        .filter(|line| line.contains("[Arctic diagnostics] runtime release:"))
        .any(|line| line.contains("managed=true"))
}

pub(crate) fn runtime_diagnosis(text: &str) -> Option<(Diagnosis, String)> {
    if let Some(line) = text.lines().find(|line| {
        [
            "platform encoding not initialized",
            "null property: user.dir",
            "Could not determine current working directory",
        ]
        .into_iter()
        .any(|message| {
            line.trim()
                .strip_suffix(message)
                .is_some_and(|prefix| prefix.is_empty() || prefix.ends_with(": "))
        })
    }) {
        return Some((
            Diagnosis::new(
                "Java couldn't open the game folder",
                "If your Arctic data folder is under /run/user/<uid>/doc/, it uses a temporary document portal. Move it to a regular folder in Settings → Storage.",
                Vec::new(),
            ),
            head_of(line.trim(), 2048).to_owned(),
        ));
    }
    if runtime_managed(text)
        && let Some(line) = text.lines().find(|line| runtime_mixed_error(line))
    {
        return Some((
            Diagnosis::new(
                RUNTIME_MIXED_TITLE,
                "Java's own files are of two different builds. Arctic reinstalls the runtime and rebuilds its copy the next time you play: press Play again.",
                Vec::new(),
            ),
            head_of(line.trim(), 2048).to_owned(),
        ));
    }
    let line = text
        .lines()
        .find(|line| runtime_native_error(line).is_some())?;
    Some((
        Diagnosis::new(
            "The Java runtime is broken",
            "Java could not load one of its own libraries. Arctic will verify and repair the runtime on the next launch.",
            Vec::new(),
        ),
        head_of(line.trim(), 2048).to_owned(),
    ))
}

const SODIUM_OPTIONS_TITLE: &str = "Sodium's settings file is corrupted";

/// Crash #1095: Sodium couldn't parse `sodium-options.json`, kept it read-only, then crashed on save.
fn sodium_options_diagnosis(text: &str) -> Option<(Diagnosis, String)> {
    if !text.contains("Config file is read-only") {
        return None;
    }
    let parse_error = text.lines().find(|line| {
        line.contains("SodiumOptions.loadFromDisk")
            || (line.contains("JsonSyntaxException") && line.contains("sodium"))
    })?;
    // The JSON error must be followed by a SodiumOptions.loadFromDisk frame, not be any JSON error.
    let lines: Vec<&str> = text.lines().collect();
    let has_parse_failure = lines.iter().enumerate().any(|(i, line)| {
        (line.contains("JsonSyntaxException") || line.contains("MalformedJsonException"))
            && lines[i..lines.len().min(i + 8)]
                .iter()
                .any(|l| l.contains("SodiumOptions.loadFromDisk"))
    });
    if !has_parse_failure {
        return None;
    }
    Some((
        Diagnosis::new(
            SODIUM_OPTIONS_TITLE,
            "Sodium couldn't read its settings file, config/sodium-options.json, and then crashed when it tried to save it. Delete config/sodium-options.json in the instance's game folder; Sodium recreates it with default settings on the next launch.",
            vec!["Sodium".to_owned()],
        ),
        parse_error.trim().to_owned(),
    ))
}

const SODIUM_DRIVER_TITLE: &str = "Sodium refused to start on this graphics driver";

/// LWJGL 2 (Minecraft 1.12.2 and older) on Linux builds its display mode list from xrandr; with none
/// it throws "No modes available" from `LinuxDisplay.init` and the game exits with code 255.
fn lwjgl_no_display_modes_diagnosis(text: &str) -> Option<(Diagnosis, String)> {
    let matched = text.lines().find(|l| {
        l.contains("org.lwjgl.LWJGLException: No modes available")
            || (l.contains("LWJGLException") && l.contains("No modes available"))
    })?;
    let mut detail = String::from(
        "Minecraft could not get any display modes from the display server (xrandr), so it could not open its window. ",
    );
    let probe = text
        .lines()
        .rev()
        .find_map(|l| l.split_once(crate::launch::display_probe::LOG_PREFIX))
        .map(|(_, rest)| rest.trim());
    if let Some(probe) = probe {
        detail.push_str(&format!(
            "Arctic's check before the game started found: {probe}. "
        ));
    }
    detail.push_str("This usually means xrandr does not work in this setup, which is most common with the Flatpak version or on Wayland (XWayland). Check that `xrandr -q` lists your screen (in Flatpak: `flatpak run --command=xrandr com.arcticlauncher.ArcticLauncher -q`), try an X11 session instead of Wayland, and make sure the Flatpak keeps its X11 permission (`--socket=x11`, not `--nosocket=x11`). Versions 1.13 and newer don't use xrandr.");
    Some((
        Diagnosis::new(
            "Minecraft could not get display modes from the display server",
            detail,
            Vec::new(),
        ),
        head_of(matched.trim(), 2048).to_owned(),
    ))
}

fn sodium_driver_diagnosis(text: &str) -> Option<(Diagnosis, String)> {
    fn sodium_call(frame: &str) -> Option<&str> {
        let call = if frame.contains('(') {
            freeze_frame(frame)?
        } else {
            frame.rsplit('/').next()?
        };
        call.strip_prefix("net.caffeinemc.mods.sodium.client.")
            .or_else(|| call.strip_prefix("me.jellysquid.mods.sodium.client."))
    }
    let is_driver_check = |frame: &&str| {
        sodium_call(frame)
            .is_some_and(|call| call.starts_with("compatibility.checks.GraphicsDriverChecks."))
    };
    let exit_frame = text
        .lines()
        .filter_map(|line| {
            let entry = line.strip_prefix("[Arctic diagnostics] ")?;
            entry
                .strip_prefix("exit caller other ")
                .or_else(|| entry.trim_start().strip_prefix("at "))
        })
        .find(is_driver_check);
    let frame = exit_frame.or_else(|| {
        if !freeze_evidence(text) {
            return None;
        }
        let hang_frame = text
            .rsplit_once("[Arctic diagnostics] hang begin")
            .filter(|(_, dump)| !dump.contains("[Arctic diagnostics] hang recovered"))
            .and_then(|(_, dump)| {
                dump.lines()
                    .skip_while(|line| !line.starts_with("[Arctic diagnostics] thread \""))
                    .skip(1)
                    .map_while(|line| line.trim_start().strip_prefix("at "))
                    .find(is_driver_check)
            });
        hang_frame.or_else(|| {
            if !text.contains("---- logs/arctic-freezes/") {
                return None;
            }
            let snapshot = latest_freeze_snapshot(text);
            if !snapshot.contains("(still frozen when written)") {
                return None;
            }
            freeze_hot_frames(snapshot)
                .map(|(_, frame, _)| frame)
                .chain(
                    snapshot
                        .lines()
                        .filter_map(|line| line.trim_start().strip_prefix("at ")),
                )
                .find(is_driver_check)
        })
    })?;
    let mut detail = "The GPU or its driver is unsupported or too old for Sodium.".to_owned();
    if let Some(inventory) = text.lines().rev().find_map(|line| {
        let (_, adapters) = line
            .strip_prefix("[Arctic diagnostics] runtime:")?
            .split_once("display adapters=")?;
        let (_, entries) = adapters.split_once(" [")?;
        let (inventory, _) = entries.rsplit_once(']')?;
        (!inventory.is_empty()).then_some(inventory)
    }) {
        let mut adapters = Vec::new();
        // The date may contain a comma. The adapter entries end with a closing parenthesis.
        for entry in inventory.split_inclusive("), ") {
            let entry = entry.trim_end_matches(", ");
            if !adapters.contains(&entry) {
                adapters.push(entry);
            }
        }
        detail.push_str(&format!(
            " Available display adapters include {}.",
            adapters.join(", ")
        ));
    }
    detail.push_str(
        " Update your graphics driver. If your computer has a dedicated GPU, make sure Minecraft uses it.",
    );
    Some((
        Diagnosis::new(SODIUM_DRIVER_TITLE, detail, vec!["sodium".into()]),
        head_of(frame, 2048).to_owned(),
    ))
}

const FREEZE_SECTION: &str = "---- logs/arctic-freezes/";

fn freeze_snapshots(text: &str) -> (Option<&str>, Option<&str>) {
    let mut render = None;
    let mut server = None;
    let mut remaining = text;
    while let Some((before, section)) = remaining.rsplit_once(FREEZE_SECTION) {
        remaining = before;
        let snapshot = section.split("\n---- ").next().unwrap_or(section);
        if snapshot
            .lines()
            .next()
            .is_some_and(|header| header.ends_with("-server.txt ----"))
            || snapshot
                .lines()
                .any(|line| line.starts_with("server evidence: "))
        {
            server.get_or_insert(snapshot);
        } else {
            render.get_or_insert(snapshot);
        }
        if render.is_some() && server.is_some() {
            break;
        }
    }
    (render, server)
}

pub(crate) fn latest_freeze_snapshot(text: &str) -> &str {
    let (render, server) = freeze_snapshots(text);
    if render.is_none() && server.is_some() && render_freeze_evidence(text, None) {
        return text
            .split_once(FREEZE_SECTION)
            .map_or(text, |(before, _)| before);
    }
    render.or(server).unwrap_or(text)
}

pub(crate) fn freeze_hot_frames(snapshot: &str) -> impl Iterator<Item = (u8, &str, &str)> {
    const HEADING: &str = "== Where the time went (frames present in the most samples) ==";
    snapshot
        .rsplit_once(HEADING)
        .into_iter()
        .flat_map(|(_, rows)| {
            rows.lines()
                .skip(1)
                .take_while(|line| !line.trim().is_empty() && !line.starts_with("== "))
        })
        .filter_map(|line| {
            let (percent, frame) = line.trim().split_once('%')?;
            Some((percent.parse().ok()?, frame.trim(), line.trim()))
        })
}

fn freeze_frame(entry: &str) -> Option<&str> {
    let (call, location) = entry.split_once('(')?;
    location.split_once(')')?;
    // Hidden lambda classes can carry a process-specific address after a slash.
    if call.contains("$$Lambda") || call.contains("/0x") {
        return None;
    }
    let call = call.rsplit('/').next()?;
    let (class, _) = call.rsplit_once('.')?;
    if ["java.", "javax.", "jdk.", "sun.", "com.sun."]
        .iter()
        .any(|prefix| class.starts_with(prefix))
        || matches!(
            class,
            "net.minecraft.class_1255"
                | "net.minecraft.util.thread.ThreadExecutor"
                | "net.minecraft.util.thread.BlockableEventLoop"
        )
        || !call
            .chars()
            .all(|c| c.is_alphanumeric() || "._$<>".contains(c))
    {
        return None;
    }
    Some(call)
}

fn freeze_group_frame<'a>(text: &'a str, snapshot: &'a str) -> Option<&'a str> {
    let top = snapshot.lines().find_map(|line| {
        line.strip_prefix("Arctic: game froze for ")?
            .split_once(", mostly in ")
            .map(|(_, frame)| frame)
    });
    if let Some((_, stacks)) = snapshot.split_once("== Server and client threads ==\n") {
        return stacks
            .lines()
            .skip(1)
            .map_while(|line| line.trim_start().strip_prefix("at "))
            .find_map(freeze_frame);
    }
    let hot = freeze_hot_frames(snapshot).map(|(_, frame, _)| frame);
    let stack = snapshot
        .split_once("== Distinct client-thread stacks")
        .into_iter()
        .flat_map(|(_, stacks)| {
            stacks
                .lines()
                .skip_while(|line| !line.starts_with('[') && !line.starts_with("== "))
                .skip(1)
                .map_while(|line| line.trim_start().strip_prefix("at "))
        });
    // The long-hang dump writes the client thread first, followed by the other threads.
    let dump = text
        .rsplit_once("[Arctic diagnostics] hang begin")
        .into_iter()
        .flat_map(|(_, dump)| {
            dump.lines()
                .skip_while(|line| !line.starts_with("[Arctic diagnostics] thread \""))
                .skip(1)
                .map_while(|line| line.trim_start().strip_prefix("at "))
        });
    top.into_iter()
        .chain(hot)
        .chain(stack)
        .chain(dump)
        .find_map(freeze_frame)
}

fn iris_shader_loading_frame(snapshot: &str) -> Option<&str> {
    let hot = freeze_hot_frames(snapshot).map(|(_, frame, _)| frame);
    let stacks = snapshot
        .split_once("== Distinct client-thread stacks")
        .into_iter()
        .flat_map(|(_, stacks)| {
            stacks
                .lines()
                .skip(1)
                .take_while(|line| !line.starts_with("== "))
                .filter_map(|line| line.trim_start().strip_prefix("at "))
        });
    hot.chain(stacks).find(|frame| {
        freeze_frame(frame)
            .and_then(|call| {
                call.strip_prefix("net.irisshaders.iris.")
                    .or_else(|| call.strip_prefix("net.coderbot.iris."))
            })
            .is_some_and(|call| {
                matches!(
                    call,
                    "Iris.reload"
                        | "Iris.loadShaderpack"
                        | "Iris.loadExternalShaderpack"
                        | "shaderpack.ShaderPack.<init>"
                )
            })
    })
}

pub(crate) const POLARIUM_EXTRACT_HANG_TITLE: &str =
    "Polarium's parallel entity rendering stopped the game (Arctic bug)";
const POLARIUM_EXTRACT_HANG_DETAIL: &str = "Polarium, Arctic's entity rendering mod, makes entity render states on helper threads and waits for them every frame. One helper never finished, most likely stuck in another mod's code that only works on the render thread, so the game waited forever. This is an Arctic bug, not a memory or world problem. An Arctic update makes Polarium stop waiting after a few seconds and keep such entities on the render thread. Until then, adding -Dpolarium.parallelExtract=false to this instance's Java arguments avoids it.";

/// The render thread parked in Polarium's `Workers.join` from `ParallelExtract`: it is waiting for
/// a helper thread that never finishes (crash 1061). The client thread's stack is Polarium's
/// wait, so a logged resource error in the same run is not the cause. A JVM-wide stall is only
/// set aside when a busy helper shows what the render thread waits for; memory pressure always
/// wins, since helpers allocating render states stall in GC too.
fn polarium_extract_hang(snapshot: &str, text: &str, summary: &str) -> Option<(Diagnosis, String)> {
    // An earlier, recovered freeze says nothing about the hang that ended the run.
    if !unfinished_freeze(snapshot) {
        return None;
    }
    let dump = text
        .rsplit_once("[Arctic diagnostics] hang begin")
        .map(|(_, dump)| dump);
    if let Some(dump) = dump {
        if dump.contains("[Arctic diagnostics] hang recovered") {
            return None;
        }
        // The long-hang dump lists the client thread first; when it has a stack, it must be the same wait.
        let mut lines = dump
            .lines()
            .skip_while(|line| !line.starts_with("[Arctic diagnostics] thread \""));
        if let Some(thread) = lines.next()
            && (thread.contains("\"Render thread\"") || thread.contains("\"Client thread\""))
        {
            let frames: Vec<&str> = lines
                .map_while(|line| line.trim_start().strip_prefix("at "))
                .collect();
            if !frames.is_empty()
                && !frames
                    .iter()
                    .any(|frame| frame.contains("com.arcticlauncher.polarium.Workers.join("))
            {
                return None;
            }
        }
    }
    let join = polarium_join_wait(snapshot)?;
    // The render thread runs batches itself inside join; time spent there is not a wait.
    if freeze_hot_frames(snapshot).any(|(percent, frame, _)| {
        percent >= 50 && frame.contains("com.arcticlauncher.polarium.Workers$Batch.drain(")
    }) {
        return None;
    }
    let stuck = stuck_polarium_worker(snapshot).or_else(|| dump.and_then(stuck_polarium_worker));
    if memory_pressure(text).is_some()
        || (stuck.is_none() && crate::jvm_stall::classify(snapshot, text).is_some())
    {
        return None;
    }
    let mut matched = format!("{summary}\n{join}");
    let mut mods = vec!["polarium".to_owned()];
    if let Some(stuck) = stuck {
        matched.push_str(&format!("\nPolarium Worker stuck in {stuck}"));
        // A mixin handler names its mod: handler$abc000$modid$method.
        let handler = Regex::new(r"\$[a-z]{3}\d{3}\$([a-z0-9_\-]+)\$").unwrap();
        if let Some(id) = handler.captures(stuck).map(|c| c[1].to_owned())
            && id != "polarium"
        {
            mods.push(id);
        }
    }
    Some((
        Diagnosis::new(
            POLARIUM_EXTRACT_HANG_TITLE,
            POLARIUM_EXTRACT_HANG_DETAIL,
            mods,
        ),
        matched,
    ))
}

/// The `Workers.join` frame of a distinct client-thread stack, in at least half the samples, that
/// is parked directly in `Workers.join` called from `ParallelExtract`.
fn polarium_join_wait(snapshot: &str) -> Option<&str> {
    let (_, stacks) = snapshot.split_once("== Distinct client-thread stacks")?;
    let stacks = stacks
        .lines()
        .skip(1)
        .take_while(|line| !line.starts_with("== "))
        .collect::<Vec<_>>();
    let mut parsed = Vec::new();
    let mut index = 0;
    while index < stacks.len() {
        let line = stacks[index].trim();
        index += 1;
        let Some(count) = line
            .strip_prefix('[')
            .and_then(|rest| rest.split_once("x]"))
            .and_then(|(count, _)| count.parse::<u32>().ok())
        else {
            continue;
        };
        let frames: Vec<&str> = stacks[index..]
            .iter()
            .map_while(|line| line.trim_start().strip_prefix("at "))
            .collect();
        index += frames.len();
        parsed.push((count, frames));
    }
    let samples = snapshot
        .lines()
        .find_map(|line| {
            line.strip_prefix("samples: ")?
                .split_once(' ')?
                .0
                .parse::<u32>()
                .ok()
        })
        .unwrap_or_else(|| parsed.iter().map(|(count, _)| count).sum());
    parsed.into_iter().find_map(|(count, frames)| {
        if samples == 0 || count * 2 < samples {
            return None;
        }
        let park = |frame: &&&str| {
            frame.contains("jdk.internal.misc.Unsafe.park(")
                || frame.contains("java.util.concurrent.locks.LockSupport.park")
        };
        let parked = frames.iter().take_while(park).count();
        let join = frames.get(parked)?;
        (parked > 0
            && join.contains("com.arcticlauncher.polarium.Workers.join(")
            && frames[parked + 1..]
                .iter()
                .any(|frame| frame.contains("com.arcticlauncher.polarium.ParallelExtract.")))
        .then_some(*join)
    })
}

/// The first frame outside Java and Polarium of a busy `Polarium Worker` thread (one inside a
/// batch, `Workers$Batch.drain`), from the freeze snapshot's thread list or a hang dump.
fn stuck_polarium_worker(text: &str) -> Option<&str> {
    text.match_indices("thread \"Polarium Worker\"")
        .find_map(|(start, _)| {
            let frames: Vec<&str> = text[start..]
                .lines()
                .skip(1)
                .map_while(|line| line.trim_start().strip_prefix("at "))
                .collect();
            if !frames
                .iter()
                .any(|f| f.contains("polarium.Workers$Batch.drain("))
            {
                return None;
            }
            frames.into_iter().find(|frame| {
                freeze_frame(frame)
                    .is_some_and(|call| !call.starts_with("com.arcticlauncher.polarium."))
            })
        })
}

const JEI_RECIPE_LOADING_TITLE: &str = "JEI was still loading recipes";

fn jei_recipe_loading_frame<'a>(text: &'a str, snapshot: &'a str) -> Option<&'a str> {
    fn loading(frame: &str) -> bool {
        let Some((class, method)) = freeze_frame(frame)
            .and_then(|call| call.strip_prefix("mezz.jei."))
            .and_then(|call| call.rsplit_once('.'))
        else {
            return false;
        };
        let class = class.rsplit('.').next().unwrap_or(class);
        class.ends_with("RecipeMaker")
            || matches!(
                (class, method),
                ("JeiStarter", "start")
                    | ("PluginLoader", "createRecipeManager")
                    | ("ClientLifecycleHandler", "startJei")
            )
    }

    if let Some((_, dump)) = text.rsplit_once("[Arctic diagnostics] hang begin") {
        // The watchdog puts the client thread first in the dump.
        let mut lines = dump.lines().skip(1);
        let thread = lines.next()?.strip_prefix("[Arctic diagnostics] thread ")?;
        if !matches!(
            thread,
            "\"Render thread\" RUNNABLE" | "\"Client thread\" RUNNABLE"
        ) || dump.contains("[Arctic diagnostics] hang recovered")
        {
            return None;
        }
        return lines
            .map_while(|line| line.trim_start().strip_prefix("at "))
            .find(|frame| loading(frame));
    }
    if !snapshot.contains("(still frozen when written)") {
        return None;
    }
    freeze_hot_frames(snapshot)
        .find(|(percent, frame, _)| (51..=100).contains(percent) && loading(frame))
        .map(|(_, frame, _)| frame)
}

const GRAPHICS_DRIVER_HANG_TITLE: &str = "The graphics driver stopped responding";

fn graphics_driver_crash_diagnosis(text: &str) -> Option<(Diagnosis, String)> {
    const EXCEPTION: &str = "java.lang.IllegalStateException: ";
    const FRAME_WAIT: &str = "Failed to wait for frame completion";
    if !text.contains(EXCEPTION) || !text.contains("com.mojang.blaze3d.opengl.") {
        return None;
    }
    let captured = if crash_exception(text).is_none() {
        captured_vanilla_crash(text)
    } else {
        None
    };
    let chain = crate::crash_suspect::fatal_chain(captured.as_deref().unwrap_or(text))?;
    let mut lines = chain.first()?.iter().map(|line| line.trim());
    let error = lines.next()?;
    let (prefix, message) = error.split_once(EXCEPTION)?;
    if !(prefix.is_empty()
        || prefix == "Caused by: "
        || (prefix.starts_with("Exception in thread \"") && prefix.ends_with("\" ")))
    {
        return None;
    }
    let frame = lines.find(|line| !line.is_empty())?.strip_prefix("at ")?;
    let call = freeze_frame(frame)?;
    let wait_frame = call == "com.mojang.blaze3d.opengl.GlCommandEncoder.submit"
        || (call.starts_with("com.mojang.blaze3d.opengl.") && graphics_wait(frame));
    let wait_error = matches!(
        message,
        FRAME_WAIT | "Failed to wait for fence" | "Failed to wait for sync"
    ) || message.contains("GL_WAIT_FAILED");
    (wait_frame && wait_error).then(|| {
        (
            Diagnosis::new(
                GRAPHICS_DRIVER_HANG_TITLE,
                graphics_driver_hang_detail(text),
                Vec::new(),
            ),
            head_of(error, 2048).to_owned(),
        )
    })
}

fn graphics_wait(frame: &str) -> bool {
    let Some((class, method)) = freeze_frame(frame).and_then(|call| call.rsplit_once('.')) else {
        return false;
    };
    if matches!(
        (class, method),
        ("com.mojang.blaze3d.opengl.GlFence", "awaitCompletion")
            | (
                "com.mojang.blaze3d.opengl.GlStateManager",
                "_glClientWaitSync"
            )
    ) {
        return true;
    }
    let method = method.strip_prefix('n').unwrap_or(method);
    frame.ends_with("(Native Method)")
        && ((class.starts_with("org.lwjgl.opengl.")
            && matches!(
                method,
                "glClientWaitSync"
                    | "glWaitSync"
                    | "glFinish"
                    | "glClientWaitSyncAPPLE"
                    | "glWaitSyncAPPLE"
                    | "wglSwapBuffers"
                    | "glXSwapBuffers"
                    | "SwapBuffers"
            ))
            || (class == "org.lwjgl.glfw.GLFW" && method == "glfwSwapBuffers")
            || (class == "org.lwjgl.egl.EGL10" && method == "eglSwapBuffers"))
}

fn graphics_driver_hang_frame<'a>(snapshot: &'a str, summary: &'a str) -> Option<&'a str> {
    if let Some(frame) = summary
        .strip_prefix("Hang at exit: client hung for at least ")
        .and_then(|line| line.split_once(" in "))
        .and_then(|(_, frame)| frame.split_once(';'))
        .map(|(frame, _)| frame)
        && summary.contains("no recovery recorded")
        && graphics_wait(frame)
    {
        return Some(frame);
    }
    // A completed snapshot can predate a later Windows hang termination.
    if snapshot.lines().any(|line| {
        line.starts_with("duration: ") && !line.ends_with(" (still frozen when written)")
    }) {
        return None;
    }
    freeze_hot_frames(snapshot)
        .find(|(percent, frame, _)| (51..=100).contains(percent) && graphics_wait(frame))
        .map(|(_, _, line)| line)
}

const EXIT_SAVE_TITLE: &str = "The game was still saving your world when it closed";
const EXIT_SAVE_DETAIL: &str = "You quit a singleplayer world, and Minecraft was still writing it to disk when the operating system ended the unresponsive window. This usually means a slow disk. Next time, wait for the saving screen to finish. If it takes this long every time, move the instance to an SSD or a faster drive. This is not a graphics driver problem.";
/// Longest gap between "Stopping!" and a world-save line that still counts as the exit save.
const EXIT_SAVE_WINDOW_SECS: u32 = 300;
const SECONDS_PER_DAY: u32 = 86_400;

fn log_seconds(line: &str) -> Option<u32> {
    let time = log_timestamp(line).0?;
    let mut parts = time.split(':').map(|p| p.parse::<u32>().ok());
    let (h, m, s) = (parts.next()??, parts.next()??, parts.next()??);
    Some(h * 3600 + m * 60 + s)
}

/// The integrated server's world-save line written while the game was exiting: a save line after the
/// last "Stopping!" and within a few minutes of it, so an earlier autosave never counts.
fn exit_world_save(text: &str) -> Option<&str> {
    let lines: Vec<&str> = text.lines().collect();
    let stop = lines.iter().rposition(|l| l.contains("Stopping!"))?;
    let stop_time = log_seconds(lines[stop]);
    lines[stop + 1..]
        .iter()
        .find(|line| {
            [
                "Saving worlds",
                "Saving chunks",
                "All chunks are saved",
                "All dimensions are saved",
            ]
            .iter()
            .any(|m| line.contains(m))
                // Without both timestamps the line cannot be tied to this exit. Modular, for midnight.
                && stop_time.zip(log_seconds(line)).is_some_and(|(a, b)| {
                    (b + SECONDS_PER_DAY - a) % SECONDS_PER_DAY <= EXIT_SAVE_WINDOW_SECS
                })
        })
        .copied()
}

/// One entry of the launcher's "display adapters=" diagnostics line.
struct DisplayAdapter {
    name: String,
    version: Option<String>,
    date: Option<chrono::NaiveDate>,
    raw_date: Option<String>,
}

/// Drivers older than this many months count as old.
const OLD_DRIVER_MONTHS: u32 = 18;
/// A display adapter whose driver is older than this many months is treated as old when naming drivers.
const OLD_ADAPTER_DRIVER_MONTHS: u32 = 60;

fn display_adapters(text: &str) -> Vec<DisplayAdapter> {
    static ADAPTER: OnceLock<Regex> = OnceLock::new();
    let Some(list) = text.lines().rev().find_map(|line| {
        let (_, adapters) = line
            .split_once("[Arctic diagnostics] runtime:")?
            .1
            .split_once("display adapters=")?;
        let (_, entries) = adapters.split_once(" [")?;
        entries.rsplit_once(']').map(|(list, _)| list)
    }) else {
        return Vec::new();
    };
    let adapter = ADAPTER.get_or_init(|| {
        Regex::new(r"([^,]+?)(?: \(driver ([^,)]*)(?:, ([^)]*))?\))?(?:, |$)").unwrap()
    });
    let mut out: Vec<DisplayAdapter> = Vec::new();
    for entry in adapter.captures_iter(list) {
        let name = entry[1].trim().to_owned();
        let version = entry
            .get(2)
            .map(|v| v.as_str().trim().to_owned())
            .filter(|v| !v.is_empty() && v != "unknown");
        let raw_date = entry.get(3).map(|d| d.as_str().trim().to_owned());
        // The registry gives m-d-Y; accept ISO dates too.
        let date = raw_date.as_deref().and_then(|d| {
            ["%m-%d-%Y", "%m/%d/%Y", "%Y-%m-%d"]
                .iter()
                .find_map(|f| chrono::NaiveDate::parse_from_str(d, f).ok())
        });
        if !name.is_empty()
            && !out
                .iter()
                .any(|a| a.name == name && a.version == version && a.raw_date == raw_date)
        {
            out.push(DisplayAdapter {
                name,
                version,
                date,
                raw_date,
            });
        }
    }
    out
}

fn gpu_vendor(name: &str) -> &'static str {
    let lower = name.to_ascii_lowercase();
    if lower.contains("nvidia") || lower.contains("geforce") || lower.contains("quadro") {
        "NVIDIA"
    } else if lower.contains("amd") || lower.contains("radeon") || lower.contains("ati ") {
        "AMD"
    } else if lower.contains("intel") {
        "Intel"
    } else {
        "graphics"
    }
}

fn is_old_driver(adapter: &DisplayAdapter, cutoff: Option<chrono::NaiveDate>) -> bool {
    adapter
        .date
        .zip(cutoff)
        .is_some_and(|(date, cutoff)| date < cutoff)
}

fn is_generic_adapter(name: &str) -> bool {
    let lower = name.to_ascii_lowercase();
    [
        "basic display",
        "basic render",
        "remote",
        "virtual",
        "vmware",
        "virtualbox",
        "hyper-v",
        "parsec",
        "indirect display",
        "mirror driver",
    ]
    .iter()
    .any(|g| lower.contains(g))
}

fn forge_early_window_diagnosis(text: &str) -> Diagnosis {
    use chrono::{Months, Utc};

    let adapters = display_adapters(text);
    let cutoff = Utc::now()
        .date_naive()
        .checked_sub_months(Months::new(OLD_DRIVER_MONTHS));
    let describe = |a: &DisplayAdapter| match (&a.version, &a.raw_date) {
        (Some(v), Some(d)) => format!("{} (driver {v}, {d})", a.name),
        (Some(v), None) => format!("{} (driver {v})", a.name),
        (None, Some(d)) => format!("{} (driver dated {d})", a.name),
        (None, None) => a.name.clone(),
    };
    // Windows doesn't say which adapter the game uses, so blame the driver only when every real
    // adapter is old. Generic and virtual adapters carry meaningless old dates; ignore them.
    let real: Vec<&DisplayAdapter> = adapters
        .iter()
        .filter(|a| !is_generic_adapter(&a.name))
        .collect();
    let old: Vec<&DisplayAdapter> =
        if !real.is_empty() && real.iter().all(|a| is_old_driver(a, cutoff)) {
            real
        } else {
            Vec::new()
        };
    let fix = match text
        .lines()
        .find_map(|l| l.split_once("--gameDir ").map(|(_, rest)| rest.trim_start()))
        .map(|rest| match rest.strip_prefix('"') {
            Some(quoted) => quoted.split('"').next().unwrap_or(""),
            None => rest.split_whitespace().next().unwrap_or(""),
        })
        .filter(|dir| !dir.is_empty())
    {
        Some(dir) => {
            let sep = if dir.contains('\\') { '\\' } else { '/' };
            format!("Set earlyWindowControl=false in {dir}{sep}config{sep}fml.toml")
        }
        None => "Set earlyWindowControl=false in the instance's config/fml.toml (instance folder → config → fml.toml)"
            .to_owned(),
    };
    let detected = if adapters.is_empty() {
        String::new()
    } else {
        format!(
            " The launcher detected {}.",
            adapters.iter().map(describe).collect::<Vec<_>>().join(", ")
        )
    };
    if old.is_empty() {
        Diagnosis::new(
            "Forge's loading window could not start",
            format!(
                "Forge's early loading window (fmlearlydisplay) could not get an OpenGL context, so the game closed.{detected} This is not necessarily an old driver. {fix} (add the line or change it, save, then play again); the game then loads without the early window."
            ),
            Vec::new(),
        )
    } else {
        let mut vendors: Vec<&str> = old.iter().map(|a| gpu_vendor(&a.name)).collect();
        vendors.dedup();
        let vendor = match vendors[..] {
            [v] if v != "graphics" => format!("the {v}"),
            _ => "the".to_owned(),
        };
        Diagnosis::new(
            "The graphics driver is too old for Forge's loading window",
            format!(
                "Forge's early loading window could not start because the graphics driver reported no OpenGL context.{detected} The driver is more than {OLD_DRIVER_MONTHS} months old: update {vendor} graphics driver. Or {}.",
                fix.replacen("Set", "set", 1)
            ),
            Vec::new(),
        )
    }
}

/// The detected GPUs with their driver dates, and whether every one has an old driver.
fn adapter_names(text: &str) -> (Vec<String>, bool) {
    use chrono::{Months, Utc};

    let adapters = display_adapters(text);
    let cutoff = Utc::now()
        .date_naive()
        .checked_sub_months(Months::new(OLD_ADAPTER_DRIVER_MONTHS));
    // Windows reports display devices without identifying the adapter used by the game.
    let old_drivers = !adapters.is_empty() && adapters.iter().all(|a| is_old_driver(a, cutoff));
    let mut names: Vec<String> = Vec::new();
    for a in &adapters {
        let name = match (a.date, &a.raw_date) {
            (Some(date), _) => format!("{} (driver from {date})", a.name),
            (None, Some(date)) => format!("{} (driver date {date})", a.name),
            (None, None) => a.name.clone(),
        };
        if !names.contains(&name) {
            names.push(name);
        }
    }
    (names, old_drivers)
}

fn graphics_driver_hang_detail(text: &str) -> String {
    let mut detail = "The graphics driver hung while Minecraft was drawing.".to_owned();
    let (names, old_drivers) = adapter_names(text);
    if !names.is_empty() {
        detail.push_str(&format!(" The launcher detected {}.", names.join(", ")));
    }
    let adapters = display_adapters(text);
    let cutoff = chrono::Utc::now()
        .date_naive()
        .checked_sub_months(chrono::Months::new(OLD_DRIVER_MONTHS));
    // Only real adapters count; a driver with no known date might be old, so advise the update.
    let real: Vec<&DisplayAdapter> = adapters
        .iter()
        .filter(|a| !is_generic_adapter(&a.name))
        .collect();
    let recent_driver = !real.is_empty()
        && real
            .iter()
            .all(|a| a.date.is_some() && !is_old_driver(a, cutoff));
    if recent_driver {
        detail.push_str(" The driver is recent, so updating it is unlikely to help. Close overlays and capture tools (Discord, Steam, GeForce Experience, MSI Afterburner, OBS), turn off shaders, or use fewer graphics-heavy mods.");
    } else {
        detail.push_str(" Update your graphics driver.");
    }
    if old_drivers {
        detail.push_str(" Newer Minecraft versions may run poorly on this hardware. Try an older Minecraft version, use fewer graphics-heavy mods, turn off shaders, or close other GPU-heavy apps before playing.");
    }
    detail
}

const SERVER_STALL_TITLE: &str = "Minecraft's integrated server stalled";

fn jvm_stall_diagnosis(snapshot: &str, text: &str, summary: &str) -> Option<(Diagnosis, String)> {
    crate::jvm_stall::classify(snapshot, text).map(|evidence| {
        (
            Diagnosis::new(
                crate::jvm_stall::TITLE,
                crate::jvm_stall::DETAIL,
                Vec::new(),
            ),
            format!("{summary}\n{evidence}"),
        )
    })
}

pub(crate) const STARTUP_HANG_TITLE: &str =
    "The game stopped responding while starting and Windows closed it";

/// `<total> MB total, <free> MB free` from the launch's memory line, last one wins.
fn memory_line_mb(text: &str) -> Option<(u64, u64)> {
    static MEMORY: OnceLock<Regex> = OnceLock::new();
    let memory = MEMORY.get_or_init(|| Regex::new(r"(\d+) MB total, (\d+) MB free").unwrap());
    let c = memory.captures_iter(text).last()?;
    Some((c[1].parse().ok()?, c[2].parse().ok()?))
}

/// The watchdog's `hang begin` plus Windows' 0xCFFFFFFF exit, with no native fault and no world
/// joined yet: Windows ended a game that was still starting (crash #1219). When the stuck frame is
/// a file or class read and the PC is short on memory, say what to do about that.
fn startup_hang_closed_diagnosis(text: &str, summary: &str) -> Option<(Diagnosis, String)> {
    let (_, dump) = text.rsplit_once("[Arctic diagnostics] hang begin")?;
    if !text.contains("0xCFFFFFFF")
        || text.contains("hs_err_pid")
        || text.lines().any(|line| {
            line.contains("[Arctic diagnostics] native fault: ") && !line.contains("no matching")
        })
        || [
            "Joining world",
            "Starting integrated minecraft server",
            "Preparing spawn area",
            "logged in with entity id",
        ]
        .iter()
        .any(|joined| text.contains(joined))
    {
        return None;
    }
    let dump = dump.split("\n---- ").next().unwrap_or(dump);
    let io_frame = dump.lines().find(|line| {
        [
            "RandomAccessFile.read",
            "KnotClassDelegate.getRawClassByteArray",
            "JarFile.",
            "ZipFile.",
            "ZipFile$",
            "FileInputStream.read",
        ]
        .iter()
        .any(|needle| line.contains(needle))
    });
    let mut detail =
        "Windows closed the game because it stopped responding while it was still loading. "
            .to_owned();
    if let Some(frame) = io_frame {
        let low_memory =
            memory_line_mb(text).is_some_and(|(total, free)| free < 500 || total <= 4096);
        detail.push_str("It was reading a file from disk when it got stuck. ");
        if low_memory {
            detail.push_str("This computer is short on memory, so the disk is slow or Windows is swapping. Close other apps, use fewer mods or a lighter pack, then try again.");
        } else {
            detail.push_str("The disk may be slow. Close other apps and try again.");
        }
        return Some((
            Diagnosis::new(STARTUP_HANG_TITLE, detail, Vec::new()),
            format!("{summary}\n{}", frame.trim()),
        ));
    }
    detail.push_str(
        "Close other apps and try again; if it keeps happening, remove recently added mods.",
    );
    Some((
        Diagnosis::new(STARTUP_HANG_TITLE, detail, Vec::new()),
        summary.to_owned(),
    ))
}

pub(crate) const LOADING_HANG_TITLE: &str =
    "The game stopped responding while loading mods and Windows closed it";

/// The game's own output as plain messages, newest last. Reads the child-output section of a
/// report (log4j XML events or plain lines) or, without one, the whole text. XML events become
/// `[logger] message`; the XML scaffolding and the "lines omitted" cut marker are dropped.
fn game_output_lines(text: &str) -> Vec<String> {
    let section = text
        .split_once("---- child stdout/stderr ----")
        .map_or(text, |(_, rest)| {
            rest.split("\n---- ").next().unwrap_or(rest)
        });
    let mut lines = Vec::new();
    let mut logger = String::new();
    let mut open: Option<String> = None;
    for raw in section.lines() {
        let line = raw
            .strip_prefix("[stdout] ")
            .or_else(|| raw.strip_prefix("[stderr] "))
            .unwrap_or(raw)
            .trim();
        if let Some(message) = open.as_mut() {
            if let Some((end, _)) = line.split_once("]]>") {
                message.push(' ');
                message.push_str(end);
                lines.push(open.take().unwrap_or_default());
            } else {
                message.push(' ');
                message.push_str(line);
            }
            continue;
        }
        if let Some((_, rest)) = line.split_once("<log4j:Event ") {
            logger = rest
                .split_once("logger=\"")
                .and_then(|(_, r)| r.split_once('"'))
                .map_or_else(String::new, |(name, _)| name.to_owned());
            continue;
        }
        if let Some((_, rest)) = line.split_once("<![CDATA[") {
            if let Some((message, _)) = rest.split_once("]]>") {
                lines.push(format!("[{logger}] {message}"));
            } else {
                open = Some(format!("[{logger}] {rest}"));
            }
            continue;
        }
        if line.is_empty() || line.starts_with("<log4j:") || line.starts_with("</log4j:") {
            continue;
        }
        if line.ends_with("lines omitted]") && line.starts_with('[') {
            continue;
        }
        lines.push(line.to_owned());
    }
    lines
}

/// The mod behind the last class named in the lines near a blocking network timeout: a jar from
/// the report's mod list when one of the class's package names matches it, else the class itself.
fn timeout_mod(window: &[String], text: &str) -> Option<String> {
    static CLASS: OnceLock<Regex> = OnceLock::new();
    let class = CLASS
        .get_or_init(|| Regex::new(r"\b((?:[a-z][a-z0-9_]*\.){2,}[A-Z][A-Za-z0-9_$]*)").unwrap());
    let ignored = [
        "java.",
        "javax.",
        "sun.",
        "jdk.",
        "com.sun.",
        "net.minecraft.",
        "net.minecraftforge.",
        "net.neoforged.",
        "net.fabricmc.",
        "cpw.",
        "org.apache.",
        "org.lwjgl.",
        "org.spongepowered.",
        "io.netty.",
        "com.google.",
        "com.mojang.",
        "org.objectweb.",
        "org.slf4j.",
        "com.sk89q.",
        "scala.",
        "kotlin.",
    ];
    let owner = window.iter().rev().find_map(|line| {
        class
            .captures_iter(line)
            .map(|c| c[1].to_owned())
            .filter(|name| !ignored.iter().any(|prefix| name.starts_with(prefix)))
            .last()
    })?;
    let squash = |s: &str| {
        s.chars()
            .filter(char::is_ascii_alphanumeric)
            .collect::<String>()
            .to_ascii_lowercase()
    };
    let generic = [
        "core",
        "common",
        "client",
        "server",
        "util",
        "utils",
        "api",
        "mod",
        "mods",
        "main",
        "network",
        "net",
        "connection",
        "proxy",
        "handler",
        "online",
        "http",
    ];
    // Vendor first, then the mod's own package: the first one a jar name contains wins.
    let packages: Vec<String> = owner
        .split('.')
        .rev()
        .skip(1)
        .collect::<Vec<_>>()
        .into_iter()
        .rev()
        .map(squash)
        .filter(|p| p.len() >= 4 && !generic.contains(&p.as_str()))
        .collect();
    let jars = instance_jars(text);
    let jar = packages.iter().find_map(|package| {
        jars.iter()
            .find(|jar| squash(jar).contains(package.as_str()))
    });
    Some(match jar.copied() {
        Some(jar) => {
            let stem = jar.rsplit_once('.').map_or(jar, |(stem, _)| stem);
            let end = Regex::new(r"[-_+ ]+(?:v|mc)?\d")
                .unwrap()
                .find(stem)
                .map_or(stem.len(), |m| m.start());
            stem[..end].to_owned()
        }
        None => owner,
    })
}

/// Windows' 0xCFFFFFFF exit while a mod loader was still loading mods and no world was joined, for
/// launches that have no watchdog (legacy LaunchWrapper runs without the agent, so there is no
/// freeze dump). Judged from the last lines of the game's own output.
fn loading_hang_closed_diagnosis(text: &str) -> Option<(Diagnosis, String)> {
    if !text.contains("0xCFFFFFFF")
        || text.contains("---- Minecraft Crash Report ----")
        || text.contains("hs_err_pid")
        || text.contains("A fatal error has been detected by the Java Runtime Environment")
        || text.lines().any(|line| {
            line.contains("[Arctic diagnostics] native fault: ") && !line.contains("no matching")
        })
        || [
            "Joining world",
            "Starting integrated minecraft server",
            "Preparing spawn area",
            "logged in with entity id",
            "Stopping!",
            "Saving worlds",
        ]
        .iter()
        .any(|joined| text.contains(joined))
    {
        return None;
    }
    let output = game_output_lines(text);
    let window = &output[output.len().saturating_sub(40)..];
    const LOADING: [&str; 13] = [
        "net.minecraftforge.fml.",
        "cpw.mods.fml.",
        "net.neoforged.fml.",
        "net.fabricmc.loader.",
        "LoadController",
        "[FML]",
        "[FML/",
        "(FabricLoader)",
        "Loading mods",
        "Loading tweaker",
        "Forge Mod Loader",
        "preinitializeMods",
        "Constructing mods",
    ];
    // The last records must be loader work.
    let loading = window
        .iter()
        .rev()
        .take(25)
        .any(|line| LOADING.iter().any(|needle| line.contains(needle)));
    if !loading {
        return None;
    }
    let timeout_at = window.iter().rposition(|line| {
        [
            "Connection timed out",
            "Connect timed out",
            "SocketTimeoutException",
            "UnknownHostException",
            "ConnectException",
        ]
        .iter()
        .any(|needle| line.contains(needle))
    });
    let mut detail = String::from(
        "Windows closed the game because it stopped responding while it was loading mods. ",
    );
    let mut matched = text
        .lines()
        .rev()
        .find(|line| line.contains("0xCFFFFFFF"))
        .unwrap_or("0xCFFFFFFF")
        .to_owned();
    if let Some(at) = timeout_at {
        let who = timeout_mod(&window[at.saturating_sub(30)..=at], text)
            .or_else(|| timeout_mod(window, text));
        match who {
            Some(name) => detail.push_str(&format!(
                "The last thing it did was a network connection from {name} that timed out, which is the likely stall. Remove or update {name}, or turn off its online features, if it keeps happening. "
            )),
            None => detail.push_str(
                "The last thing it did was a network connection that timed out, which is the likely stall. ",
            ),
        }
        matched.push('\n');
        matched.push_str(window[at].trim());
    }
    detail.push_str("Wait instead of closing the game while Windows says Not Responding, because large modpacks can take a long time to load. If it keeps happening, try fewer or lighter mods.");
    Some((
        Diagnosis::new(LOADING_HANG_TITLE, detail, Vec::new()),
        matched,
    ))
}

/// A heap at 90% or more of its maximum, or a freeze with heavy GC: the matched line.
fn memory_pressure(text: &str) -> Option<&str> {
    let heap =
        Regex::new(r"heap: (\d+) MB used of (\d+) MB max(?: at start, (\d+) MB at end)?").unwrap();
    let gc = Regex::new(r"gc during freeze: (\d+) collections, (\d+) ms").unwrap();
    heap.captures_iter(text)
        .find(|c| {
            let used = c[1]
                .parse::<u64>()
                .unwrap_or(0)
                .max(c.get(3).and_then(|m| m.as_str().parse().ok()).unwrap_or(0));
            let max = c[2].parse::<u64>().unwrap_or(0);
            max > 0 && used * 100 >= max * 90
        })
        .or_else(|| {
            gc.captures_iter(text).find(|c| {
                c[1].parse::<u64>().unwrap_or(0) >= 10 && c[2].parse::<u64>().unwrap_or(0) >= 1000
            })
        })
        .map(|c| c.get(0).unwrap().as_str())
}

fn hang_diagnosis(full_text: &str, mods_dir: Option<&Path>) -> Option<(Diagnosis, String)> {
    let text = tail_of(full_text, MAX_TEXT);
    if !freeze_evidence(text) {
        // No watchdog ran (legacy launches have no agent): judge from the game's last output.
        return loading_hang_closed_diagnosis(text);
    }
    if text.contains("---- Minecraft Crash Report ----")
        || text.contains("---- crash report ----\n")
        || text.contains("A fatal error has been detected by the Java Runtime Environment")
    {
        return None;
    }
    // A fatal exception takes precedence even if none of the specific rules knows its cause.
    let exceptions = Regex::new(r"(?:[\w]+\.)+[\w$]+(?:Exception|Error)").unwrap();
    if exceptions
        .find_iter(text)
        .any(|m| fatal_linkage(text, m.start()))
    {
        return None;
    }
    let summary = text
        .lines()
        .rev()
        .find(|l| l.contains("Hang at exit:"))
        .or_else(|| {
            text.lines().rev().find(|l| {
                l.contains("(still frozen when written)")
                    || l.contains("[Arctic diagnostics] hang begin")
                    || l.contains("0xCFFFFFFF")
            })
        })
        .unwrap_or("The run contains an unrecovered watchdog freeze.");
    let (render, server) = freeze_snapshots(text);
    if !render_freeze_evidence(text, render)
        && let Some(evidence) = server_stall_evidence(text, server)
    {
        let jvm_stall = match server {
            Some(snapshot) if unfinished_freeze(snapshot) => {
                jvm_stall_diagnosis(snapshot, text, summary)
            }
            None => jvm_stall_diagnosis(text, text, summary),
            _ => None,
        };
        return jvm_stall.or_else(|| {
            Some((
                Diagnosis::new(
                    SERVER_STALL_TITLE,
                    "The run recorded a long server tick or a server watchdog warning before the game stopped.",
                    Vec::new(),
                ),
                head_of(evidence, 1024).to_owned(),
            ))
        });
    }
    let snapshot = latest_freeze_snapshot(text);
    // Before the JVM-stall check: a busy helper shows what the parked render thread waits for.
    if let Some(diagnosis) = polarium_extract_hang(snapshot, text, summary) {
        return Some(diagnosis);
    }
    if let Some(frame) = jei_recipe_loading_frame(text, snapshot) {
        return Some((
            Diagnosis::new(
                JEI_RECIPE_LOADING_TITLE,
                "JEI builds its recipe list when you join a world. This can take several minutes in large modpacks. Give it more time to finish, or remove or replace mods that add very large recipe sets.",
                vec!["jei".into()],
            ),
            format!("{summary}\n{frame}"),
        ));
    }
    if !snapshot
        .lines()
        .any(|line| line.starts_with("duration: ") && !line.contains("(still frozen when written)"))
        && let Some(frame) = iris_shader_loading_frame(snapshot)
    {
        return Some((
            Diagnosis::new(
                IRIS_SHADER_LOADING_TITLE,
                IRIS_SHADER_LOADING_DETAIL,
                Vec::new(),
            ),
            format!("{summary}\n{frame}"),
        ));
    }
    // Independent of the GPU-wait check: the summary frame may be exitWorldAndClose or any other frame.
    if (summary.contains("Hang at exit:") || text.contains("0xCFFFFFFF"))
        && let Some(save) = exit_world_save(text)
    {
        return Some((
            Diagnosis::new(EXIT_SAVE_TITLE, EXIT_SAVE_DETAIL, Vec::new()),
            format!("{summary}\n{save}"),
        ));
    }
    if let Some(frame) = graphics_driver_hang_frame(snapshot, summary) {
        let matched = if summary.contains(frame) {
            summary.to_owned()
        } else {
            format!("{summary}\n{frame}")
        };
        return Some((
            Diagnosis::new(
                GRAPHICS_DRIVER_HANG_TITLE,
                graphics_driver_hang_detail(full_text),
                Vec::new(),
            ),
            matched,
        ));
    }
    // Every thread was stopped together: the client thread's stack says nothing about the cause.
    if let Some(diagnosis) = jvm_stall_diagnosis(snapshot, text, summary) {
        return Some(diagnosis);
    }
    let short_menu_freeze = snapshot.contains("not in a world (menu/loading)")
        || snapshot.contains("no world (menu/loading screen)");
    // A first snapshot at about three seconds gives little evidence about who caused a menu stall.
    let short_menu_freeze = short_menu_freeze
        && snapshot.lines().any(|line| {
            line.strip_prefix("duration: ")
                .and_then(|duration| duration.split_once('s'))
                .is_some_and(|(seconds, _)| seconds.parse::<f32>().is_ok_and(|s| s <= 4.0))
        });
    if !short_menu_freeze && let Some(culprit) = crate::crash_suspect::hang_culprit(text, mods_dir)
    {
        let owner = if culprit.mod_info.ours {
            "This is an Arctic bug."
        } else {
            "The samples point to third-party code."
        };
        let method = format!("{}.{}", culprit.class, culprit.method);
        return Some((
            Diagnosis::new(
                format!("{} froze the game", culprit.mod_info.name),
                format!(
                    "{summary}\nThe watchdog found {method} in {}% of client-thread samples. {owner}",
                    culprit.percent
                ),
                vec![culprit.mod_info.id],
            ),
            format!("{summary}\n{}", culprit.sample),
        ));
    }
    let memory = memory_pressure(text);
    if let Some(memory) = memory {
        let cap = if text.contains("is more than this computer can spare: using") {
            " Arctic capped the memory because this computer could not spare the requested amount."
        } else {
            ""
        };
        Some((
            Diagnosis::new(
                "Minecraft ran out of memory and froze",
                format!(
                    "The game froze with memory pressure. Give it more memory if the PC has enough available; otherwise use fewer or lighter mods.{cap}"
                ),
                Vec::new(),
            ),
            format!("{summary}\nmatched: {memory}"),
        ))
    } else {
        let create_world = short_menu_freeze
            && snapshot.contains("(still frozen when written)")
            && freeze_hot_frames(snapshot).any(|(percent, frame, _)| {
                percent >= 60
                    && freeze_frame(frame).is_some_and(|call| {
                        call.starts_with("net.minecraft.class_525.")
                            || call.contains(".CreateWorldScreen.")
                    })
            });
        if !create_world && let Some(diagnosis) = startup_hang_closed_diagnosis(text, summary) {
            return Some(diagnosis);
        }
        let title = if create_world {
            "The game was closed while the Create World screen was loading"
        } else {
            "The game froze and was closed"
        };
        Some((
            Diagnosis::new(title, summary, Vec::new()),
            summary.to_owned(),
        ))
    }
}

/// A crash as it's sent: the log's end and the crash report, with anything
/// personal taken out.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Report {
    pub launcher: String,
    pub game: String,
    pub loader: String,
    pub os: String,
    pub title: String,
    pub log: String,
    /// Installed and currently free physical memory in MiB, if they could be read.
    pub ram_total_mb: Option<u64>,
    pub ram_free_mb: Option<u64>,
    /// How the player can be reached (their own words, optional); filled in by the app when it sends.
    pub contact: String,
}

/// Information from the process watcher and the launch plan.
#[derive(Default)]
pub struct ReportRun<'a> {
    pub java: Option<&'a str>,
    pub diagnostics: Option<&'a ExitDiagnostics>,
    /// The instance's enabled mod files, one per line (see `instance_mod_files`).
    pub mods: Option<&'a str>,
    /// Recent mod file changes, one per line (see `mods::history::report_lines`).
    pub mod_updates: Option<&'a str>,
    /// The freeze snapshot or hang dump written in the last seconds before a hang kill (exit code
    /// 0xCFFFFFFF, or the shutdown hook did not run). Kept out of the log tail so it is never trimmed.
    pub final_snapshot: Option<&'a str>,
}

/// Room for the final freeze/hang evidence, next to the 8 KB log tail.
pub const FINAL_SNAPSHOT_BYTES: usize = 12 * 1024;
const FINAL_SNAPSHOT_HEADER: &str = "---- final freeze or hang before exit ----";

/// Lines of the game log's end that are sent.
const REPORT_LOG_LINES: usize = 150;
const FIRST_ERROR_HEADER: &str = "---- first error ----";
const DIAGNOSIS_HEADER: &str = "---- diagnosis ----";
const PREVIOUS_SUMMARY_HEADER: &str = "---- previous report summary ----";

fn is_report_summary(line: &str) -> bool {
    matches!(
        line.trim_end(),
        FIRST_ERROR_HEADER | PREVIOUS_SUMMARY_HEADER | DIAGNOSIS_HEADER
    )
}
/// Leave room under the server's 48 KB cap.
const REPORT_BYTES: usize = 47 * 1024;
const REPORT_LOG_BYTES: usize = 8 * 1024;
/// Size of an ordinary freeze snapshot attached to a report (the launcher trims to this).
pub const FREEZE_SNAPSHOT_BYTES: usize = 3 * 1024;
/// Size of the still-frozen hang-at-exit snapshot, the last evidence of a hang the player gave up on.
pub const FREEZE_STILL_FROZEN_BYTES: usize = 10 * 1024;
/// The freeze snapshots at the end of the log: a hang-at-exit snapshot plus an ordinary one,
/// with a little room for their `----` section headings.
const REPORT_FREEZE_BYTES: usize = FREEZE_STILL_FROZEN_BYTES + FREEZE_SNAPSHOT_BYTES + 1024;
/// Usual size of the crash attachment. Its stacks may borrow from the rest of the upload.
const REPORT_CRASH_BYTES: usize = 16 * 1024;
/// Maximum crash excerpt, leaving at least 19 KiB for priority evidence and logs.
const REPORT_CRASH_CORE_BYTES: usize = 28 * 1024;
/// Latest registry warnings/errors, reserved ahead of verbose log tails and crash inventories.
const REPORT_REGISTRY_BYTES: usize = 6 * 1024;
/// How Java was started: its flags and the classpath's file names.
const REPORT_JAVA_BYTES: usize = 5 * 1024;
/// The launcher's own log (sign-in failures, downloads, launch steps): its last lines.
const REPORT_LAUNCHER_LINES: usize = 80;
const REPORT_LAUNCHER_BYTES: usize = 6 * 1024;

fn native_first_error(text: &str) -> Option<Cow<'_, str>> {
    let (report, fatal) = if let Some(fatal) = java_fatal_error(text) {
        (fatal.0, Some(fatal.1))
    } else {
        let fatal = text.lines().find(|line| {
            line.trim_start_matches(['#', ' '])
                .starts_with("EXCEPTION_ACCESS_VIOLATION")
        });
        (text, fatal)
    };
    let frame = crate::stability::problematic_frame(report);
    let error = match fatal {
        // The code is stable across runs. Fault addresses and process/thread IDs vary.
        Some(fatal) => fatal.split_once(" at pc=").map_or(fatal, |(kind, _)| kind),
        None => {
            frame?;
            "Error: Native crash"
        }
    };
    let library = frame
        .and_then(|frame| frame.strip_prefix("C "))
        .and_then(|frame| frame.trim_start().strip_prefix('['))
        .and_then(|frame| frame.split_once(']'))
        .map(|(library, _)| library.split_once("+0x").map_or(library, |(name, _)| name))
        .and_then(|library| library.rsplit(['/', '\\']).next());

    // HotSpot lists Java methods in the mixed native stack and sometimes in a separate stack.
    static JAVA_FRAME: OnceLock<Regex> = OnceLock::new();
    let java_frame =
        JAVA_FRAME.get_or_init(|| Regex::new(r"^(?:j\s+|J\s+\d+\s+\S+\s+)([\w.$/]+)\(").unwrap());
    let caller = ["Native frames:", "Java frames:"]
        .into_iter()
        .flat_map(|header| {
            report
                .lines()
                .skip_while(move |line| !line.starts_with(header))
                .skip(1)
                .take_while(|line| !line.trim().is_empty() && !exception_record_boundary(line))
        })
        .filter_map(|line| java_frame.captures(line))
        .map(|captures| captures.get(1).unwrap().as_str())
        .find(|method| {
            ![
                "java",
                "javax",
                "jdk",
                "sun",
                "org.lwjgl",
                "org/lwjgl",
                "net.minecraft",
                "net/minecraft",
                "com.mojang",
                "com/mojang",
            ]
            .iter()
            .any(|prefix| {
                method
                    .strip_prefix(prefix)
                    .is_some_and(|rest| rest.starts_with(['.', '/']))
            })
        });

    if library.is_none() && caller.is_none() {
        return Some(error.into());
    }
    let mut summary = error.to_owned();
    if let Some(library) = library {
        summary.push_str(" in ");
        summary.push_str(library);
    }
    if let Some(caller) = caller {
        summary.push_str("\nJava frame: ");
        summary.push_str(caller);
    }
    Some(summary.into())
}

/// Whether a `<log4j:Event ... level="...">` open tag is INFO/DEBUG/TRACE; `None` for other lines.
fn log4j_event_quiet(line: &str) -> Option<bool> {
    let (_, tag) = line.split_once("<log4j:Event ")?;
    let level = tag.split_once("level=\"")?.1.split('"').next()?;
    Some(matches!(
        level.to_ascii_uppercase().as_str(),
        "INFO" | "DEBUG" | "TRACE"
    ))
}

/// A Vulkan backend creation failure at `at` that the game recovered from: the failure is a
/// `BackendCreationException` / "Failed to create backend" record and `Using graphics backend
/// OpenGL` is logged after it (crash #1219). A failure with no OpenGL fallback is not recovered.
fn recovered_backend_failure(text: &str, at: usize) -> bool {
    const FALLBACK: &str = "Using graphics backend OpenGL";
    let Some(fallback) = text.rfind(FALLBACK) else {
        return false;
    };
    if fallback <= at {
        return false;
    }
    let before = &text[..at];
    let start = before.rfind("\n[").map_or(0, |n| n + 1);
    let record_end = text[at..]
        .find("\n[")
        .map_or(text.len(), |n| at + n)
        .min(fallback);
    let record = &text[start..record_end];
    record.contains("BackendCreationException") || record.contains("Failed to create backend")
}

/// Offset of `line` (a slice of `text`) in `text`.
fn offset_in(text: &str, line: &str) -> usize {
    (line.as_ptr() as usize).saturating_sub(text.as_ptr() as usize)
}

/// BadOptimizations ships a ModMenu entry that cannot load on some versions; Mod Menu logs it
/// and carries on, so it never explains a crash (crash #1219).
fn harmless_modmenu_noise(line: &str) -> bool {
    line.contains("provides a broken implementation of ModMenuApi")
}

/// Arctic's friends poll logs its failed connections; they never explain a crash.
fn harmless_network_noise(line: &str) -> bool {
    line.contains("Arctic friends: ")
        && (line.contains("timed out") || line.contains("SocketTimeoutException"))
}

/// Prefer the captured exception or a crash document. In ordinary logs, require an exception
/// followed by a Java stack frame in the same log record.
fn first_java_error<'a>(log: &'a str, crash_report: Option<&'a str>) -> Option<&'a str> {
    if let Some(stack) = crash_report
        .and_then(crash_exception)
        .or_else(|| crash_exception(log))
    {
        // Java indents causes belonging to suppressed failures. The main chain's causes are bare.
        return stack
            .lines()
            .rev()
            .find(|line| line.starts_with("Caused by: "))
            .or_else(|| stack.lines().next());
    }
    if let Some(error) = vanilla_crash_trace(log).next() {
        return Some(error);
    }
    if let Some(error) = crash_report
        .and_then(|report| quilt_load_errors().find(report))
        .or_else(|| quilt_load_errors().find(log))
    {
        return Some(error.as_str());
    }
    static EXCEPTION: OnceLock<Regex> = OnceLock::new();
    let exception = EXCEPTION
        .get_or_init(|| Regex::new(r"(?:[\w$]+\.)*[\w$]*(?:Exception|Error)(?::|\s*$)").unwrap());
    let select = |text: &'a str, report: bool| {
        let mut warning = false;
        let mut at_tail_start = true;
        let mut quiet_event = false;
        let mut lines = text.lines();
        while let Some(line) = lines.next() {
            if let Some(quiet) = log4j_event_quiet(line) {
                quiet_event = quiet;
            } else if line.starts_with('[')
                && !line.starts_with("[stdout]")
                && !line.starts_with("[stderr]")
            {
                quiet_event = false;
            }
            if !report && (quiet_event || harmless_network_noise(line)) {
                continue;
            }
            if !report
                && !line.starts_with('\t')
                && line.contains("BackendCreationException")
                && recovered_backend_failure(text, offset_in(text, line))
            {
                continue;
            }
            if !report && exception_record_boundary(line) {
                at_tail_start = line.starts_with("---- logs/") && line.ends_with(" ----");
                warning = line.contains("/WARN]")
                    || line.contains("/INFO]")
                    || handled_log_record(
                        line,
                        lines.clone().take_while(|l| !exception_record_boundary(l)),
                    );
            }
            // A log tail may start inside the background request's stack trace.
            if !report
                && at_tail_start
                && !warning
                && authlib_401_exception(line)
                && lines
                    .clone()
                    .take_while(|line| !exception_record_boundary(line))
                    .any(|line| {
                        player_attributes_401(line)
                            || (line.trim_start().starts_with("at ")
                                && line.contains(".YggdrasilUserApiService.fetchProperties("))
                    })
            {
                warning = true;
            }
            if !report
                && !warning
                && line
                    .trim_start()
                    .starts_with("com.mojang.realmsclient.exception.RealmsServiceException: ")
                && line.contains("Could not connect to Realms")
                && lines
                    .clone()
                    .take_while(|line| !exception_record_boundary(line))
                    .any(|line| {
                        line.trim_start().starts_with("at ")
                            && line.contains(".RealmsClient.fetchFeatureFlags(")
                    })
            {
                warning = true;
            }
            if !report && (services_key_failure(line) || harmless_modmenu_noise(line)) {
                warning = true;
            }
            // A log tail may also start inside a recipe reload error.
            if !report
                && at_tail_start
                && unknown_recipe_item(line)
                && lines
                    .clone()
                    .take_while(|l| !exception_record_boundary(l))
                    .any(|l| {
                        l.trim_start().starts_with("at ")
                            && (l.contains(".RecipeManager.")
                                || l.contains(".RecipeManager(")
                                || l.contains("net.minecraft.class_1863."))
                    })
            {
                warning = true;
            }
            if warning || line.contains("pack.mcmeta") || line.contains("pack metadata") {
                continue;
            }
            let Some(found) = exception.find(line) else {
                continue;
            };
            // A report's first bare exception is its main exception, before its cause chain.
            if report && found.start() == 0 {
                return Some(line.trim());
            }
            if !report
                && lines
                    .clone()
                    .take_while(|l| !exception_record_boundary(l))
                    .any(|l| l.trim_start().starts_with("at "))
            {
                return Some(line[found.start()..].trim());
            }
        }
        None
    };
    crash_report
        .filter(|report| !report.contains("---- Minecraft Crash Report ----"))
        .and_then(|report| select(report, true))
        .or_else(|| select(log, false))
}

impl Report {
    /// `lines` is the game's log, `launcher_lines` the launcher's own log, `crash_report` the file
    /// Minecraft wrote (if it did), `java` how Java was started (see `LaunchPlan::java_summary`).
    /// `title` is what Arctic made of it, or empty.
    pub fn build(
        game: &str,
        loader: &str,
        title: &str,
        lines: &[&str],
        launcher_lines: &[&str],
        crash_report: Option<&str>,
        java: Option<&str>,
    ) -> Self {
        Self::build_with_run(
            game,
            loader,
            title,
            lines,
            launcher_lines,
            crash_report,
            ReportRun {
                java,
                ..Default::default()
            },
        )
    }

    pub fn build_with_run(
        game: &str,
        loader: &str,
        title: &str,
        lines: &[&str],
        launcher_lines: &[&str],
        crash_report: Option<&str>,
        run: ReportRun<'_>,
    ) -> Self {
        Self::build_for(
            game,
            loader,
            title,
            lines,
            launcher_lines,
            crash_report,
            run,
            Own::this_pc(),
        )
    }

    #[allow(clippy::too_many_arguments)]
    fn build_for(
        game: &str,
        loader: &str,
        title: &str,
        lines: &[&str],
        launcher_lines: &[&str],
        crash_report: Option<&str>,
        run: ReportRun<'_>,
        own: Own,
    ) -> Self {
        let java = run.java;
        let raw_log = lines.join("\n");
        // Imported reports carry earlier summaries alongside the original evidence.
        let all = if raw_log.lines().any(is_report_summary) {
            let mut in_summary = false;
            Cow::Owned(
                raw_log
                    .split_inclusive('\n')
                    .filter(|line| {
                        if line.starts_with("---- ") {
                            in_summary = is_report_summary(line);
                        }
                        !in_summary
                    })
                    .collect::<String>(),
            )
        } else {
            Cow::Borrowed(raw_log.as_str())
        };
        // Reserve the resolved mod inventory and agent failure context before trimming verbose
        // logs/reports. Fabric's mod list often starts beyond the old 16 KB report prefix.
        let mods = compact_mod_inventory(&all, crash_report.unwrap_or(""));
        let mixin = mixin_failure_evidence(&all);
        let mut priority = String::new();
        let diagnosis_text = format!(
            "{all}\n{}\n{}\n{}",
            crash_report
                .map(|r| format!("---- crash report ----\n{r}"))
                .unwrap_or_default(),
            launcher_lines.join("\n"),
            java.unwrap_or("")
        );
        if let Some(summary) = exit_signals_summary(&diagnosis_text) {
            priority.push_str(&summary);
            priority.push('\n');
        }
        let unclear_exit = reported_exit_code(&diagnosis_text)
            .and_then(|code| unexplained_exit(&diagnosis_text, code));
        let tracer_saw_no_shutdown =
            ShutdownHook::from_log(&diagnosis_text) == ShutdownHook::DidNotRun;
        // Keep the exact triggering line even when it falls outside the uploaded log tail.
        let crash = diagnose_crash_match(&diagnosis_text, java);
        let diagnosis_tail = tail_of(&diagnosis_text, MAX_TEXT);
        let watchdog = if crash.is_none() {
            hang_diagnosis(&diagnosis_text, None)
        } else {
            None
        };
        let freeze_frame = if watchdog.is_some() && title != SAVE_FAILED_TITLE {
            freeze_group_frame(diagnosis_tail, latest_freeze_snapshot(diagnosis_tail))
        } else {
            None
        };
        let is_watchdog = watchdog.is_some();
        let diagnosis = crash.or(watchdog);
        let failed_save = title == SAVE_FAILED_TITLE
            || diagnosis
                .as_ref()
                .is_some_and(|(d, _)| d.title == SAVE_FAILED_TITLE);
        if let Some(frame) = freeze_frame {
            // The server groups by the first Error: line or exception and strips digits before
            // hashing. Encode the frame with letters so intermediary class/method numbers survive.
            let signature: String = Sha256::digest(frame.as_bytes())[..8]
                .iter()
                .flat_map(|byte| {
                    [
                        char::from(b'a' + (byte >> 4)),
                        char::from(b'a' + (byte & 15)),
                    ]
                })
                .collect();
            priority.push_str(&format!("\nError: Watchdog freeze at exit [{signature}]\n"));
        }
        // A consequence message is kept in the original stack, while the summary uses the cause.
        let java_error = first_java_error(&all, crash_report);
        let earlier_mixin =
            crate::crash_conflicts::diagnose_earlier_mixin_failure(&diagnosis_text, &[]);
        let sodium_driver = diagnosis
            .as_ref()
            .filter(|(d, _)| d.title == SODIUM_DRIVER_TITLE);
        let sodium_error =
            sodium_driver.map(|(_, frame)| format!("Error: {SODIUM_DRIVER_TITLE}\n{frame}"));
        let wrong_java = diagnosis
            .as_ref()
            .filter(|(d, _)| d.title.starts_with(JAVA_8_MISMATCH_TITLE));
        let native_error = crash_report
            .and_then(native_first_error)
            .or_else(|| native_first_error(&all));
        let memory_error = diagnosis
            .as_ref()
            .filter(|(d, _)| d.title == MEMORY_SETTING_TITLE)
            .and_then(|_| jvm_memory_failure_line(&diagnosis_text));
        let error = if let Some(error) = memory_error {
            Some(error)
        } else if let Some(error) = native_error.as_deref().or(sodium_error.as_deref()) {
            Some(error)
        } else if let Some((_, matched)) = wrong_java {
            Some(matched.as_str())
        } else if let Some((_, matched)) = earlier_mixin
            .as_ref()
            .filter(|_| diagnosis.as_ref().is_some_and(|(d, _)| is_earlier_mixin(d)))
        {
            // The crash that ended the launch is a follow-on of this earlier failure.
            Some(matched.as_str())
        } else if is_watchdog {
            diagnosis
                .as_ref()
                .filter(|(d, _)| {
                    d.title == SERVER_STALL_TITLE || d.title == POLARIUM_EXTRACT_HANG_TITLE
                })
                .map(|(_, matched)| matched.as_str())
                .or(java_error)
        } else if java_error.is_some_and(secondary_mod_failure)
            || crash_exception(&diagnosis_text).is_some_and(secondary_stack)
        {
            diagnosis.as_ref().map(|(_, matched)| matched.as_str())
        } else {
            java_error
        };
        // Without a real error, name the exit instead of leaving harmless network noise (the
        // friends poll's timeouts) as the only exception-looking line for the report to pick up.
        let noise_only = error.is_none()
            && title.starts_with("Game exited with code")
            && all.lines().any(harmless_network_noise);
        let error = error.or(noise_only.then_some(title));
        if let Some(error) = error {
            priority.push_str(&format!(
                "\n{FIRST_ERROR_HEADER}\n{}\n",
                scrub(head_of(error, 2048), &own)
            ));
        }
        if let Some((diagnosis, matched)) = &diagnosis {
            priority.push_str(&format!(
                "\n{DIAGNOSIS_HEADER}\n{}\nmatched: {}\n",
                diagnosis.title,
                scrub(matched, &own)
            ));
            if (diagnosis.title == SAVE_FAILED_TITLE && vanilla_crash_trace(&all).next().is_some())
                || diagnosis.title == crate::crash_suspect::UNASSIGNED_ENTITY_TITLE
                || diagnosis.title == SODIUM_DRIVER_TITLE
                || diagnosis.title == GRAPHICS_DRIVER_HANG_TITLE
            {
                priority.push_str(&scrub(head_of(&diagnosis.detail, 2048), &own));
                priority.push('\n');
            }
        }
        if let Some(snapshot) = run.final_snapshot.filter(|s| !s.trim().is_empty()) {
            priority.push_str(&format!("\n{FINAL_SNAPSHOT_HEADER}\n"));
            priority.push_str(&scrub(head_of_lines(snapshot, FINAL_SNAPSHOT_BYTES), &own));
            priority.push('\n');
        }
        let runtime_lines = java_runtime_lines(&all);
        if !runtime_lines.is_empty() {
            priority.push_str("\n---- Java runtime ----\n");
            priority.push_str(&scrub(&runtime_lines, &own));
            priority.push('\n');
        }
        #[cfg(windows)]
        {
            priority.push_str("\n---- Windows ----\n");
            priority.push_str(&scrub(&crate::system::windows::description(), &own));
            priority.push('\n');
        }
        if let Some(diagnostics) = run.diagnostics {
            if let Some(dll_report) = diagnostics.dll_report() {
                priority.push_str("\n---- missing DLL checks ----\n");
                priority.push_str(&scrub(dll_report, &own));
            }
            if diagnostics.output.count() != 0 {
                priority.push_str("\n---- child stdout/stderr ----\n");
                priority.push_str(&scrub(&diagnostics.output.report(), &own));
            }
        }
        let vanilla_evidence = all
            .lines()
            .filter(|line| line.starts_with(VANILLA_CRASH))
            .collect::<Vec<_>>()
            .join("\n");
        if !vanilla_evidence.is_empty() {
            priority.push_str("\n---- vanilla crash ----\n");
            priority.push_str(&scrub(head_of(&vanilla_evidence, 18 * 1024), &own));
            priority.push('\n');
        }
        let registry = registry_failure_evidence(&all);
        if !registry.is_empty() {
            priority.push_str("\n---- registry failure context ----\n");
            priority.push_str(&scrub(&registry, &own));
        }
        if !mods.is_empty() {
            priority.push_str(&mod_inventory_section(&mods));
        }
        // The loader's own list exists only for Fabric, and only once it got that far.
        if let Some(files) = run.mods.filter(|files| !files.is_empty()) {
            priority.push_str(&inventory_section(
                "instance mods",
                "file name | mod version, when known",
                files,
                INSTANCE_MODS_BYTES,
            ));
        }
        if let Some(updates) = run.mod_updates.filter(|u| !u.is_empty()) {
            priority.push_str(&inventory_section(
                "recent mod updates",
                "unix time | mod | old version (file) -> new version (file)",
                updates,
                INSTANCE_MODS_BYTES,
            ));
        }
        if !mixin.is_empty() {
            priority.push_str("\n---- mixin failure context ----\n");
            priority.push_str(&scrub(&mixin, &own));
        }
        let early = first_exceptions(&all);
        if !early.is_empty() {
            priority.push_str("\n---- first exceptions ----\n");
            priority.push_str(&scrub(&early, &own));
        }
        let ram_total_mb = crate::system::total_memory_mb();
        let ram_free_mb = crate::system::free_memory_mb();
        priority.push_str(&memory_section(ram_total_mb, ram_free_mb));

        let skip = lines.len().saturating_sub(REPORT_LOG_LINES);
        let tail = lines[skip..].join("\n");
        // The launcher attaches up to two bounded snapshots before the hang summary.
        let mut freeze_headers = tail.rmatch_indices(FREEZE_SECTION);
        let freeze_bytes = freeze_headers.next().map_or(0, |(last, _)| {
            let start = freeze_headers.next().map_or(last, |(start, _)| start);
            (tail.len() - start).min(REPORT_FREEZE_BYTES)
        });

        // Reserve the completed priority sections first, and leave room for logs when stacks
        // are large and priority evidence is small.
        let crash_budget = REPORT_BYTES
            .saturating_sub(priority.len() + freeze_bytes + usize::from(freeze_bytes != 0))
            .min(REPORT_CRASH_CORE_BYTES);
        let (crash_core, crash_details) = crash_report.map_or_else(
            || (String::new(), String::new()),
            |report| crash_report_excerpt(report, crash_budget, &own),
        );
        let priority_budget = REPORT_BYTES - crash_core.len();
        let remaining = priority_budget.saturating_sub(priority.len());
        let tail_bytes = REPORT_LOG_BYTES
            .saturating_sub(early.len())
            .max(REPORT_LOG_BYTES / 4)
            .max(freeze_bytes);
        let mut text = format!("\n{}", tail_of_lines(&tail, tail_bytes));
        text.push_str("\n\n---- initial output ----\n");
        text.push_str(head_of_lines(&raw_log, 2 * 1024));
        let launcher_compact = launcher_lines
            .iter()
            .rev()
            .take(REPORT_LAUNCHER_LINES)
            .rev()
            .map(|line| compact_launch(line))
            .collect::<Vec<_>>()
            .join("\n");
        let reserved = launcher_compact.len().min(REPORT_LAUNCHER_BYTES)
            + java.map_or(0, |s| s.len().min(REPORT_JAVA_BYTES));
        let evidence_budget = remaining.saturating_sub(text.len() + reserved + 512);
        let evidence = diagnostic_evidence(&all, evidence_budget);
        if !evidence.is_empty() {
            text.push_str("\n\n---- diagnostics ----\n");
            text.push_str(head_of_lines(&evidence, evidence_budget));
        }
        if !launcher_lines.is_empty() {
            text.push_str("\n\n---- launcher log ----\n");
            // Redacted before the cut: a tail starting mid-line has lost the `C:\Users\` in front of a name.
            text.push_str(tail_of_lines(
                &scrub(&launcher_compact, &own),
                REPORT_LAUNCHER_BYTES,
            ));
        }
        if let Some(java) = java {
            text.push_str("\n\n---- java ----\n");
            text.push_str(head_of_lines(java, REPORT_JAVA_BYTES));
        }
        // Imported bundles can contain an older first-error summary inside the log excerpts.
        // Preserve its text under a separate header so it cannot be read as this report's summary.
        let text = scrub(&text, &own).replace(
            &format!("\n{FIRST_ERROR_HEADER}\n"),
            &format!("\n{PREVIOUS_SUMMARY_HEADER}\n"),
        );
        let text = head_of(&text, remaining);
        let crash_details = head_of(
            &crash_details,
            (remaining - text.len()).min(REPORT_CRASH_BYTES.saturating_sub(crash_core.len())),
        );
        let title = exit_title(title, &all, java.unwrap_or(""));
        let title =
            if title.is_empty() || title == "unknown" || title.starts_with("Game exited with code")
            {
                if let Some((d, _)) = wrong_java {
                    d.title.clone()
                } else {
                    quilt_load_error(&diagnosis_text).map_or(title, |(d, _)| d.title)
                }
            } else {
                title
            };
        // Crash #1243: a startup failure with no crash report ends as only an exit code.
        let title =
            if title.is_empty() || title == "unknown" || title.starts_with("Game exited with code")
            {
                class_tweaker_namespace(&diagnosis_text).map_or(title, |(d, _)| d.title)
            } else {
                title
            };
        let title = if title.is_empty()
            || title == "unknown"
            || title.starts_with("Game exited with code")
            || title.starts_with("A mod needs ")
        {
            fabric_wrong_game(&diagnosis_text).map_or(title, |(d, _)| d.title)
        } else {
            title
        };
        let title = diagnosis
            .as_ref()
            .filter(|(d, _)| {
                d.title == crate::crash_suspect::UNASSIGNED_ENTITY_TITLE
                    || d.title == crate::crash_suspect::THREADING_TITLE
                    || d.title == IRIS_NEEDS_SODIUM_TITLE
                    || (d.title.ends_with(crate::crash_conflicts::CONFIG_CORRUPT)
                        && !title.ends_with(crate::crash_conflicts::CONFIG_CORRUPT))
            })
            .map_or(title, |(d, _)| d.title.clone());
        // A JVM that could not get memory ends with a native exit code: memory is the cause.
        let title = diagnosis
            .as_ref()
            .filter(|(d, _)| {
                d.title == MEMORY_SETTING_TITLE
                    && (title.is_empty()
                        || title == "unknown"
                        || title.starts_with("Game exited with code")
                        || title.starts_with("Minecraft crashed in native code"))
            })
            .map_or(title, |(d, _)| d.title.clone());
        let title = match &earlier_mixin {
            Some(_)
                if (title.is_empty()
                    || title == "unknown"
                    || title.starts_with("Game exited with code"))
                    && diagnosis.as_ref().is_some_and(|(f, _)| is_earlier_mixin(f)) =>
            {
                diagnosis.as_ref().map_or(title, |(f, _)| f.title.clone())
            }
            _ => title,
        };
        let title = if title == crate::crash_suspect::THREADING_TITLE {
            title
        } else {
            forge_dependency_diagnosis(&diagnosis_text)
                .or_else(|| registry_sync_diagnosis(&diagnosis_text))
                .map_or(title, |(d, _)| d.title)
        };
        let title = java_fatal_diagnosis(&diagnosis_text)
            .or_else(|| runtime_diagnosis(&diagnosis_text))
            .or_else(|| native_diagnosis(&diagnosis_text))
            .map_or(title, |(d, _)| d.title);
        let title =
            if title.is_empty() || title == "unknown" || title.starts_with("Game exited with code")
            {
                startup_native_exit_diagnosis(&diagnosis_text).map_or(title, |(d, _)| d.title)
            } else {
                title
            };
        let title = if crash_report.is_none()
            && (title.is_empty()
                || title == "unknown"
                || title.starts_with("Game exited with code")
                || title == "The game froze and was closed")
        {
            hang_diagnosis(&diagnosis_text, None).map_or(title, |(d, _)| d.title)
        } else {
            title
        };
        // Only a generic headline gives way: a specific diagnosis or crash report keeps its own.
        let dh_vulkan = distant_horizons_vulkan_conflict(&diagnosis_text)
            && (title.is_empty()
                || title == "unknown"
                || title.starts_with("Game exited with code")
                || title == "The game froze and was closed");
        Self {
            launcher: crate::APP_VERSION.to_owned(),
            game: game.to_owned(),
            loader: loader.to_owned(),
            os: std::env::consts::OS.to_owned(),
            title: scrub(
                if diagnosis
                    .as_ref()
                    .is_some_and(|(d, _)| d.title == DISK_FULL_TITLE)
                {
                    DISK_FULL_TITLE
                } else if dh_vulkan {
                    DH_VULKAN_TITLE
                } else if let Some(unclear) = unclear_exit.as_ref().filter(|_| {
                    crash_report.is_none()
                        && !failed_save
                        && sodium_driver.is_none()
                        && (tracer_saw_no_shutdown || diagnosis.is_none())
                }) {
                    &unclear.title
                } else if failed_save {
                    SAVE_FAILED_TITLE
                } else if sodium_driver.is_some() {
                    SODIUM_DRIVER_TITLE
                } else if orderly_shutdown(&all)
                    && crash_report.is_none()
                    && diagnose(&all).is_none()
                {
                    "Non-crash: Minecraft stopped normally"
                } else {
                    &title
                },
                &own,
            ),
            // Mod ids/versions are public loader metadata. Keep version strings verbatim;
            // the generic scrubber would mistake four-part versions for IP addresses.
            log: format!(
                "{}{text}{crash_core}{crash_details}",
                head_of(&priority, priority_budget)
            ),
            ram_total_mb,
            ram_free_mb,
            contact: String::new(),
        }
    }
}

pub(crate) fn minecraft_report_section(line: &str) -> Option<&str> {
    line.trim().strip_prefix("-- ")?.strip_suffix(" --")
}

/// Budget the exception and diagnostic sections before spending space on supplemental logs.
fn crash_report_excerpt(report: &str, budget: usize, own: &Own) -> (String, String) {
    const HEADER: &str = "\n\n---- crash report ----\n";
    let Some(mut budget) = budget.checked_sub(HEADER.len()) else {
        return (String::new(), String::new());
    };
    let mut excerpt = HEADER.to_owned();
    if !report.contains("---- Minecraft Crash Report ----") {
        excerpt.push_str(head_of(&scrub(report, own), budget.min(REPORT_CRASH_BYTES)));
        return (excerpt, String::new());
    }

    // The preamble holds the complete exception chain. Mods can put their diagnostic fields
    // inside otherwise optional sections, with the value on more deeply indented lines.
    let mut required = vec![String::new()];
    let mut details = String::new();
    let mut required_section = true;
    let mut section = "";
    let mut field_indent = None;
    for line in report.split_inclusive('\n') {
        let trimmed = line.trim();
        if let Some(name) = minecraft_report_section(line) {
            section = name;
            required_section = matches!(name, "Head" | "Thread dumps")
                || name.starts_with("Mixins in Stack")
                || matches!(name, "Suspected Mod" | "Suspected Mods");
            field_indent = None;
            if required_section {
                required.push(String::new());
            }
        } else if required_section {
            // Keep the start of each cause/thread if the stacks themselves need trimming.
            if trimmed.starts_with("Caused by: ")
                || (section == "Thread dumps" && trimmed.ends_with(':') && trimmed != "Details:")
            {
                required.push(String::new());
            }
        } else {
            let indent = line.len() - line.trim_start().len();
            if trimmed.split_once(':').is_some_and(|(name, _)| {
                name.starts_with("Mixins in Stack")
                    || matches!(name, "Suspected Mod" | "Suspected Mods")
            }) {
                field_indent = Some(indent);
                required.push(String::new());
            } else if !trimmed.is_empty() && field_indent.is_some_and(|field| indent <= field) {
                field_indent = None;
            }
        }
        if required_section || field_indent.is_some() {
            required.last_mut().unwrap().push_str(line);
        } else {
            details.push_str(line);
        }
    }

    let mut blocks: Vec<_> = required.iter().map(|part| scrub(part, own)).collect();
    // If the diagnostic sections exceed their budget, preserve the short sections in full
    // and split the remaining space between the oversized stacks.
    let mut by_size: Vec<_> = (0..blocks.len()).collect();
    by_size.sort_unstable_by_key(|&i| blocks[i].len());
    let count = by_size.len();
    for (rank, i) in by_size.into_iter().enumerate() {
        let part = &mut blocks[i];
        let allowance = budget / (count - rank);
        if part.len() > allowance {
            const CUT: &str = "\n[crash report section truncated]\n";
            if allowance > CUT.len() {
                let prefix = head_of(part, allowance - CUT.len());
                let end = prefix.rfind('\n').unwrap_or(prefix.len());
                part.truncate(end);
                part.push_str(CUT);
            } else {
                part.clear();
            }
        }
        budget -= part.len();
    }
    for part in blocks {
        excerpt.push_str(&part);
    }
    if !details.is_empty() {
        details.insert(0, '\n');
    }
    (excerpt, scrub(&details, own))
}

/// "---- memory ----\n16384 MB total, 4096 MB free\n", with "unknown" for what couldn't be read.
fn memory_section(total_mb: Option<u64>, free_mb: Option<u64>) -> String {
    let mb = |v: Option<u64>| v.map_or_else(|| "unknown".to_owned(), |v| format!("{v} MB"));
    format!(
        "\n---- memory ----\n{} total, {} free\n",
        mb(total_mb),
        mb(free_mb)
    )
}

/// Resolve inventory from the untrimmed Fabric report, or its startup list when Minecraft
/// died too early to write one. The agent sidecar also covers failures swallowed by preloading.
pub(crate) fn compact_mod_inventory(output: &str, report: &str) -> String {
    let mut mods = std::collections::BTreeMap::new();
    static STARTUP_MOD: OnceLock<Regex> = OnceLock::new();
    let startup = STARTUP_MOD
        .get_or_init(|| Regex::new(r"^\s*(?:- |[| \\+]*-- )([a-z][a-z0-9_-]*) (.+)$").unwrap());
    let mut in_startup = false;
    for line in output.lines() {
        if line.contains("Loading ") && line.ends_with(" mods:") {
            in_startup = true;
            continue;
        }
        if in_startup {
            if let Some(c) = startup.captures(line) {
                mods.insert(c[1].to_owned(), c[2].to_owned());
            } else if !line.trim().is_empty() {
                in_startup = false;
            }
        }
    }
    let mut in_report = false;
    for line in report.lines() {
        if line.trim() == "Fabric Mods:" {
            in_report = true;
            continue;
        }
        if !in_report || line.trim().is_empty() {
            continue;
        }
        let Some((id, detail)) = line.trim().split_once(':') else {
            break;
        };
        if id.is_empty()
            || !id
                .bytes()
                .all(|c| c.is_ascii_lowercase() || c.is_ascii_digit() || c == b'_' || c == b'-')
        {
            break;
        }
        if let Some(version) = detail.split_whitespace().last() {
            mods.insert(id.to_owned(), version.to_owned());
        }
    }
    // Prefer Fabric's live resolved metadata if the failure sidecar supplies it.
    for line in output.lines() {
        if let Some(entry) = line
            .split_once("[Arctic mixin mod] ")
            .map(|(_, entry)| entry)
            && let Some((id, version)) = entry.split_once(' ')
        {
            mods.insert(id.to_owned(), version.to_owned());
        }
    }
    let mut out = String::new();
    for (id, version) in mods {
        out.push_str(&format!("{id} {version}\n"));
    }
    out
}

/// Keep very large inventories complete within the existing 48 KB upload limit. Typical
/// packs stay readable; exceptionally large packs carry a lossless gzip+base64 section.
fn mod_inventory_section(mods: &str) -> String {
    inventory_section("full mod list", "id version", mods, 24 * 1024)
}

/// Readable size of the instance's mod file list; longer lists are sent compressed.
const INSTANCE_MODS_BYTES: usize = 6 * 1024;

/// The enabled mod jars in the instance's mods folder, one per line: the file name, then
/// ` | ` and the mod version when the jar's metadata or the launcher's mod index (`index`)
/// has one. Every loader and game version has this folder, also when the game died before its
/// loader listed any mod.
pub fn instance_mod_files(mods_dir: &Path, index: &Path) -> String {
    let versions = crate::mods::jar_versions(mods_dir, index);
    let mut files: Vec<String> = std::fs::read_dir(mods_dir)
        .into_iter()
        .flatten()
        .flatten()
        .filter(|e| e.file_type().is_ok_and(|t| !t.is_dir()))
        .map(|e| e.file_name().to_string_lossy().into_owned())
        .filter(|name| name.to_ascii_lowercase().ends_with(".jar"))
        .collect();
    files.sort();
    files
        .into_iter()
        .map(|name| match versions.get(&name) {
            Some(version) => format!("{name} | {}\n", version.replace(['\n', '\r'], " ")),
            None => name + "\n",
        })
        .collect()
}

fn inventory_section(name: &str, what: &str, mods: &str, readable: usize) -> String {
    if mods.len() > readable {
        use base64::Engine as _;
        use std::io::Write as _;
        let mut gzip = flate2::write::GzEncoder::new(Vec::new(), flate2::Compression::default());
        if gzip.write_all(mods.as_bytes()).is_ok()
            && let Ok(bytes) = gzip.finish()
        {
            return format!(
                "---- {name} (gzip+base64; decoded lines are {what}) ----\n{}\n",
                base64::engine::general_purpose::STANDARD.encode(bytes)
            );
        }
    }
    format!("---- {name} ({what}) ----\n{mods}")
}

/// The agent's preloader asking Mixin for one of its own mixin classes is refused by design.
fn is_expected_preloader_skip(block: &str) -> bool {
    block.contains("role=preloader")
        && block
            .lines()
            .any(|l| l.starts_with("error=") && l.contains("IllegalClassLoadError"))
}

/// Deduplicate stderr/log/sidecar copies, preserving input method signatures and all target mixins.
fn mixin_failure_evidence(output: &str) -> String {
    let mut blocks = Vec::new();
    let mut current = String::new();
    for line in output.lines() {
        let Some((_, context)) = line.split_once("[Arctic mixin] ") else {
            continue;
        };
        if context == "failure begin" && !current.is_empty() {
            blocks.push(std::mem::take(&mut current));
        }
        if context == "failure begin" || !current.is_empty() {
            current.push_str(context);
            current.push('\n');
            if context == "failure end" {
                blocks.push(std::mem::take(&mut current));
            }
        } else {
            blocks.push(format!("{context}\n"));
        }
    }
    if !current.is_empty() {
        blocks.push(current);
    }
    let mut seen = std::collections::HashSet::new();
    blocks
        .into_iter()
        .filter(|block| !is_expected_preloader_skip(block))
        .filter(|block| seen.insert(block.clone()))
        .collect()
}

fn registry_id_error(line: &str) -> bool {
    static MISMATCH: OnceLock<Regex> = OnceLock::new();
    MISMATCH
        .get_or_init(|| {
            Regex::new(r"(?i)did not get ID it asked for|override did not have an associated owner|\bids?\b.*(?:mismatch|do not match|did not match|out of sync)|mismatch.*\bids?\b|expected.*(?:got|actual)").unwrap()
        })
        .is_match(line)
}

/// Select recent registry records from the full latest.log before its ordinary tail is taken.
/// Deduplicated lines stay within a fixed byte budget; unusually long records are clipped.
pub fn registry_failure_evidence(output: &str) -> String {
    let mut selected = Vec::new();
    let mut seen = std::collections::HashSet::new();
    let mut bytes = 0;
    for line in output.lines().rev() {
        let warning = line.contains("/WARN]") || line.contains("/ERROR]");
        if !warning
            || !(line.contains("net.minecraftforge.registries")
                || (line.contains("Registry") && registry_id_error(line)))
            || !seen.insert(line)
        {
            continue;
        }
        let line = head_of(line, 2048);
        if bytes + line.len() + 1 > REPORT_REGISTRY_BYTES {
            break;
        }
        bytes += line.len() + 1;
        selected.push(line);
    }
    selected.reverse();
    let mut out = selected.join("\n");
    if !out.is_empty() {
        out.push('\n');
    }
    out
}

/// Compact only launch lines, before taking the byte tail. Java's separate summary stays intact.
fn compact_launch(line: &str) -> String {
    if !line.contains("launching") {
        return line.to_owned();
    }
    static CP: OnceLock<Regex> = OnceLock::new();
    CP.get_or_init(|| {
        Regex::new(r#"((?:-cp|-classpath|--class-path)\s+)(?:"[^"\n]*"|'[^'\n]*'|\S+)"#).unwrap()
    })
    .replace_all(line, "${1}<classpath>")
    .into_owned()
}

fn server_watchdog_warning(text: &str) -> Option<&str> {
    text.lines().rev().map(str::trim).find(|line| {
        let message = line
            .rsplit_once(']')
            .map_or(*line, |(_, message)| message.trim_start_matches([' ', ':']));
        (message.starts_with("A single server tick took ")
            || message.starts_with("A single server tick has taken "))
            && (line.contains("/WARN]")
                || line.contains("/ERROR]")
                || line.contains("/FATAL]")
                || line.starts_with(message))
    })
}

fn unfinished_freeze(snapshot: &str) -> bool {
    snapshot
        .lines()
        .any(|line| line.starts_with("duration: ") && line.ends_with("(still frozen when written)"))
}

fn server_stall_evidence<'a>(text: &'a str, server: Option<&'a str>) -> Option<&'a str> {
    if let Some(snapshot) = server.filter(|snapshot| unfinished_freeze(snapshot)) {
        return snapshot
            .lines()
            .find(|line| line.starts_with("server evidence: "));
    }
    if text.contains("0xCFFFFFFF") {
        return server_watchdog_warning(text);
    }
    None
}

fn render_freeze_evidence(text: &str, render: Option<&str>) -> bool {
    if render.is_some_and(unfinished_freeze)
        || (text.contains("Hang at exit:") && text.contains("no recovery recorded"))
    {
        return true;
    }
    text.rfind("[Arctic diagnostics] hang begin")
        .is_some_and(|hang| {
            text.rfind("[Arctic diagnostics] hang recovered")
                .is_none_or(|recovered| recovered < hang)
        })
}

/// An unrecovered watchdog stall, or Windows hang termination with corroborating evidence.
pub fn freeze_evidence(text: &str) -> bool {
    let (render, server) = freeze_snapshots(text);
    render_freeze_evidence(text, render)
        || (render.is_some() && text.contains("0xCFFFFFFF"))
        || server.is_some_and(unfinished_freeze)
        || (render.is_none() && server.is_none() && unfinished_freeze(text))
        || (text.contains("0xCFFFFFFF") && server_watchdog_warning(text).is_some())
}

/// Require explicit shutdown evidence; a Stopping! line alone does not explain exit(1).
pub fn orderly_shutdown(text: &str) -> bool {
    text.contains("Stopping!")
        && (text.contains("All dimensions are saved")
            || text.contains("All chunks are saved")
            || text.contains("Saved the game"))
        && text.contains("[Arctic diagnostics] minecraft stop complete")
        && text.contains("[Arctic diagnostics] exit caller vanilla")
        && !text.contains("[Arctic diagnostics] exit caller other")
        && !freeze_evidence(text)
}

/// Most of the first-exceptions section (bytes), and how many distinct entries it keeps.
const FIRST_EXCEPTIONS_BYTES: usize = 8 * 1024;
const FIRST_EXCEPTIONS: usize = 3;
/// Stack frames kept per exception in a cause chain, and chain links kept per entry.
const FIRST_EXCEPTION_FRAMES: usize = 25;
const FIRST_EXCEPTION_CAUSES: usize = 6;

fn exception_record_boundary(line: &str) -> bool {
    line.starts_with('[') || line.starts_with("Exception in thread \"") || line.starts_with("---- ")
}

fn services_key_failure(line: &str) -> bool {
    line.contains("https://api.minecraftservices.com/publickeys")
        && (line.contains("com.mojang.authlib.exceptions.") || line.contains("Failed to request"))
}

fn status_401(line: &str) -> bool {
    let line = line.to_ascii_lowercase();
    line.contains("status=401") || line.contains("status: 401") || line.contains("status 401")
}

fn player_attributes_401(line: &str) -> bool {
    line.contains("/player/attributes") && status_401(line)
}

/// The first line of authlib's 401 on the user-properties request (offline and guest sessions
/// have no valid token), in any of its `Status: 401` / `[status=401, ...]` renderings.
fn authlib_401_exception(line: &str) -> bool {
    let line = line.trim_start();
    let line = line.strip_prefix("Caused by: ").unwrap_or(line);
    (line.starts_with("com.mojang.authlib.exceptions.InvalidCredentialsException")
        || line.starts_with("com.mojang.authlib.exceptions.MinecraftClientHttpException"))
        && status_401(line)
}

/// `(Minecraft) ` / `[logger/]: ` prefixes that Fabric and Forge put before the message.
fn strip_logger_prefix(message: &str) -> &str {
    let message = message.trim_start_matches([' ', ':', '\t']);
    let rest = if let Some(rest) = message.strip_prefix('(') {
        rest.split_once(')').map(|(_, r)| r)
    } else if let Some(rest) = message.strip_prefix('[') {
        rest.split_once(']').map(|(_, r)| r)
    } else {
        None
    };
    rest.map_or(message, |r| r.trim_start_matches([' ', ':', '\t']))
}

fn recipe_parse_header(line: &str) -> bool {
    log_thread_message(line).is_some_and(|(thread, message)| {
        thread.ends_with("/ERROR") && message.starts_with("Parsing error loading recipe ")
    })
}

fn unknown_recipe_item(line: &str) -> bool {
    line.trim_start()
        .starts_with("com.google.gson.JsonSyntaxException: Unknown item ")
}

fn log_thread_message(header: &str) -> Option<(&str, &str)> {
    let (mut thread, mut message) = header.strip_prefix('[')?.split_once(']')?;
    if let Some(next) = message.trim_start().strip_prefix('[') {
        (thread, message) = next.split_once(']')?;
    }
    Some((thread, strip_logger_prefix(message)))
}

fn offline_auth_header(header: &str) -> bool {
    matches!(
        log_thread_message(header),
        Some((
            "Render thread/ERROR" | "main/ERROR",
            "Failed to verify authentication"
        ))
    )
}

fn handled_log_record<'a>(header: &'a str, body: impl Iterator<Item = &'a str> + Clone) -> bool {
    if recipe_parse_header(header)
        && body
            .clone()
            .find(|line| !line.trim().is_empty())
            .is_some_and(unknown_recipe_item)
        && !body.clone().any(|line| {
            let line = line.trim_start();
            line.starts_with("Caused by: ") || line.starts_with("Suppressed: ")
        })
    {
        return true;
    }
    if (offline_auth_header(header)
        && body.clone().any(|line| {
            line.trim_start().starts_with("Caused by: ") && player_attributes_401(line)
        }))
        || services_key_failure(header)
        || log_thread_message(header).is_some_and(|(thread, message)| match message.trim_end() {
            "Failed to fetch user properties" | "Failed to fetch Realms feature flags" => true,
            "Failed to fetch player attributes" => {
                (thread.ends_with("/ERROR") || thread.ends_with("/WARN"))
                    && body.clone().any(|l| {
                        player_attributes_401(l)
                            || (authlib_401_exception(l)
                                && body.clone().any(|f| {
                                    f.contains(".YggdrasilUserApiService.fetchProperties(")
                                }))
                    })
            }
            _ => false,
        })
    {
        return true;
    }
    if std::iter::once(header)
        .chain(body.clone())
        .any(player_attributes_401)
    {
        return false;
    }
    static THREAD: OnceLock<Regex> = OnceLock::new();
    static AUTH: OnceLock<Regex> = OnceLock::new();
    let thread = THREAD.get_or_init(|| {
        Regex::new(r#"(?i)^(?:(?:\[[^\]]*\]\s*)?\[(?:Download|Realms)[^\]]*/(?:ERROR|FATAL)\]|Exception in thread "(?:Download|Realms)[^"]*")"#).unwrap()
    });
    if !thread.is_match(header) {
        return body.into_iter().any(services_key_failure);
    }
    let auth = AUTH.get_or_init(|| Regex::new(r"(?i)\b(?:401|authlib|InvalidCredentialsException|RealmsServiceException|Failed to fetch Realms feature flags|Couldn't connect to realms)\b").unwrap());
    std::iter::once(header)
        .chain(body)
        .any(|line| !line.trim_start().starts_with("at ") && auth.is_match(line))
}

/// The first distinct ERROR/FATAL log entries that carry a stack trace, from the whole log, so a
/// root cause that scrolled out of the tail (e.g. a join-time NPE that later leaves `player`
/// null) is still reported. Repeats of the same trace are kept once.
fn first_exceptions(text: &str) -> String {
    let mut seen: Vec<String> = Vec::new();
    let mut out = String::new();
    let mut lines = text.lines().peekable();
    while let Some(line) = lines.next() {
        if !(line.starts_with('[') && (line.contains("/ERROR]") || line.contains("/FATAL]"))) {
            continue;
        }
        let mut body = Vec::new();
        while let Some(next) = lines.next_if(|l| !exception_record_boundary(l)) {
            body.push(next);
        }
        if handled_log_record(line, body.iter().copied())
            || harmless_modmenu_noise(line)
            || recovered_backend_failure(text, offset_in(text, line) + 1)
            || !body.iter().any(|l| l.trim_start().starts_with("at "))
        {
            continue;
        }
        let message = line.split_once("]: ").map_or(line, |(_, m)| m);
        let frames: Vec<&str> = body
            .iter()
            .copied()
            .filter(|l| l.trim_start().starts_with("at "))
            .take(4)
            .collect();
        let key = format!(
            "{message}\n{}\n{}",
            body.first().copied().unwrap_or(""),
            frames.join("\n")
        );
        if seen.contains(&key) {
            continue;
        }
        seen.push(key);
        let mut entry = String::from(line);
        entry.push('\n');
        let (mut frames, mut causes) = (0, 0);
        for l in body {
            let t = l.trim_start();
            if t.starts_with("at ") {
                frames += 1;
                if frames > FIRST_EXCEPTION_FRAMES || causes > FIRST_EXCEPTION_CAUSES {
                    continue;
                }
            } else if t.starts_with("Caused by:") {
                frames = 0;
                causes += 1;
                if causes > FIRST_EXCEPTION_CAUSES {
                    continue;
                }
            } else if t.starts_with("...") || causes > FIRST_EXCEPTION_CAUSES {
                continue;
            }
            entry.push_str(head_of(l, 512));
            entry.push('\n');
        }
        if out.len() + entry.len() > FIRST_EXCEPTIONS_BYTES {
            // A single oversized first entry is cut rather than dropped.
            if out.is_empty() {
                out.push_str(head_of(&entry, FIRST_EXCEPTIONS_BYTES));
            }
            break;
        }
        out.push_str(&entry);
        if seen.len() >= FIRST_EXCEPTIONS {
            break;
        }
    }
    out
}

/// Preserve the latest dump and exit trace even when they are outside the log tail.
fn diagnostic_evidence(text: &str, budget: usize) -> String {
    let mut out = String::new();
    if let Some(start) = text.rfind("[Arctic diagnostics] hang begin") {
        let dump = &text[start..];
        let end = dump
            .find("[Arctic diagnostics] hang end")
            .map_or(dump.len(), |n| n + "[Arctic diagnostics] hang end".len());
        let limit = budget.saturating_sub(4 * 1024);
        out.push_str(head_of(&dump[..end], limit));
        if end > limit {
            out.push_str(
                "\n[dump truncated to fit 48 KB; full dump saved locally as arctic-hang.txt]\n",
            );
        }
        out.push('\n');
        if let Some(recovered) = dump
            .lines()
            .find(|line| line.contains("[Arctic diagnostics] hang recovered"))
        {
            out.push_str(recovered);
            out.push('\n');
        }
    }
    for line in text.lines().filter(|l| {
        l.contains("[Arctic diagnostics]")
            && !l.starts_with(VANILLA_CRASH)
            && !l.contains("hang ")
            && !l.contains("thread ")
    }) {
        if out.len() < budget.saturating_sub(1024) {
            out.push_str(line);
            out.push('\n');
        }
    }
    // Keep an example of each handled error even if it has scrolled out of the log tail.
    type LineMatcher = fn(&str) -> bool;
    let handled_errors: [(LineMatcher, LineMatcher); 2] = [
        (offline_auth_header, |line| {
            line.contains("InvalidCredentialsException: Status: 401")
        }),
        (recipe_parse_header, unknown_recipe_item),
    ];
    for (header_matches, exception_matches) in handled_errors {
        let mut lines = text.lines();
        while let Some(header) = lines.next() {
            if !header_matches(header) {
                continue;
            }
            let body = lines
                .clone()
                .take_while(|line| !exception_record_boundary(line));
            if let Some(error) = body.clone().find(|line| exception_matches(line))
                && handled_log_record(header, body)
            {
                if out.len() + header.len() + error.len() + 2 <= budget {
                    out.push_str(header);
                    out.push('\n');
                    out.push_str(error);
                    out.push('\n');
                }
                break;
            }
        }
    }
    let packs: Vec<_> = text
        .lines()
        .filter(|l| {
            l.contains("Couldn't load") && l.contains("pack metadata")
                || l.contains("Missing metadata in pack")
                || l.contains("MalformedJsonException") && l.contains("$.pack")
        })
        .collect();
    if !packs.is_empty() {
        out.push_str("Broken resource-pack metadata: ");
        out.push_str(&packs.join(" | "));
    }
    out
}

fn exit_title(original: &str, text: &str, java: &str) -> String {
    if !original.is_empty()
        && original != "unknown"
        && !original.starts_with("The game stopped before")
    {
        return original.to_owned();
    }
    let caller = text.lines().find_map(|line| {
        line.split_once("[Arctic diagnostics] exit caller other ")
            .map(|(_, frame)| frame.split('<').next().unwrap_or(frame).trim())
    });
    static CODE: OnceLock<Regex> = OnceLock::new();
    let combined = format!("{java}\n{text}");
    let code = CODE
        .get_or_init(|| Regex::new(r"(?:exit code |status: )(-?\d+)").unwrap())
        .captures(&combined)
        .and_then(|c| c[1].parse::<i32>().ok());
    match (code, caller) {
        (Some(code), Some(frame)) => {
            format!("Game exited with code {code}: {}", head_of(frame, 180))
        }
        (Some(code), None) => format!("Game exited with code {code} (0x{:08X})", code as u32),
        _ => original.to_owned(),
    }
}

/// Codes are unsigned on Windows; 0xCFFFFFFF is not a documented NTSTATUS.
pub fn exit_description(code: i32) -> String {
    let name = match code as u32 {
        0xC0000005 => "STATUS_ACCESS_VIOLATION",
        0xC0000142 => "STATUS_DLL_INIT_FAILED",
        0xC0000135 => "STATUS_DLL_NOT_FOUND",
        0xC0000409 => "STATUS_STACK_BUFFER_OVERRUN / fail-fast",
        0xC0000374 => "STATUS_HEAP_CORRUPTION / Windows heap corruption",
        0xCFFFFFFF => {
            "undocumented Windows exit code; hang termination or native failure, not enough evidence to distinguish"
        }
        _ => "no known NTSTATUS name",
    };
    format!("{code} (0x{:08X}; {name})", code as u32)
}

fn head_of(text: &str, max: usize) -> &str {
    let mut end = max.min(text.len());
    while !text.is_char_boundary(end) {
        end -= 1;
    }
    &text[..end]
}

fn tail_of(text: &str, max: usize) -> &str {
    let mut start = text.len().saturating_sub(max);
    while !text.is_char_boundary(start) {
        start += 1;
    }
    &text[start..]
}

/// [`tail_of`] that starts on a line start when the text has one to start on: a cut that begins mid-line
/// would show only the end of a path, and the redaction could not tell whose home it was.
fn tail_of_lines(text: &str, max: usize) -> &str {
    let tail = tail_of(text, max);
    let start = text.len() - tail.len();
    if start > 0
        && text.as_bytes()[start - 1] != b'\n'
        && let Some((_, rest)) = tail.split_once('\n')
        && !rest.is_empty()
    {
        return rest;
    }
    tail
}

/// [`head_of`] that ends on a line end when the text has one to end on.
fn head_of_lines(text: &str, max: usize) -> &str {
    let head = head_of(text, max);
    if head.len() < text.len()
        && text.as_bytes()[head.len()] != b'\n'
        && let Some(end) = head.rfind('\n')
    {
        return &head[..=end];
    }
    head
}

/// The end of `text` (at most `max` bytes), with names and tokens taken out. Only a window of whole lines
/// at the end is scrubbed (the full child output can be large), cut at a line start so a home path is not
/// sliced; then the result is trimmed to size.
pub fn scrubbed_tail(text: &str, max: usize) -> String {
    let window = tail_of_lines(text, max.saturating_mul(2).saturating_add(4096));
    tail_of(&scrub(window, &Own::this_pc()), max).to_owned()
}

/// How much of the start of a log goes along with it (the version, loader and mod list).
pub const LOG_HEADER_MAX: usize = 4 * 1024;
/// Lines kept as the header when the log has no mod list near its start.
const LOG_HEADER_PLAIN_LINES: usize = 20;
/// How far into the log a mod list is looked for.
const LOG_HEADER_SEARCH_LINES: usize = 80;

/// The start of a game log: everything up to and including Fabric's/Quilt's "Loading N mods:" list
/// (so Minecraft version, loader and mods), or the first lines when there is no such list.
/// Never more than [`LOG_HEADER_MAX`] bytes, and only whole lines unless the first line alone is longer.
pub fn log_header(text: &str) -> &str {
    let mut end = 0;
    let mut in_list = false;
    let mut found = None;
    for (n, line) in text.split_inclusive('\n').enumerate() {
        if n >= LOG_HEADER_SEARCH_LINES && !in_list {
            break;
        }
        let trimmed = line.trim();
        if in_list {
            if trimmed.starts_with("- ") {
                end += line.len();
                continue;
            }
            found = Some(end);
            break;
        }
        end += line.len();
        if is_mod_list_title(trimmed) {
            in_list = true;
        }
    }
    if in_list && found.is_none() {
        found = Some(end);
    }
    let end = found.unwrap_or_else(|| {
        text.split_inclusive('\n')
            .take(LOG_HEADER_PLAIN_LINES)
            .map(str::len)
            .sum()
    });
    let capped = head_of(&text[..end], LOG_HEADER_MAX);
    if capped.len() == end {
        return capped;
    }
    // Over the cap: keep whole lines (or, for one huge line, a cut).
    match capped.rfind('\n') {
        Some(i) => &capped[..=i],
        None => capped,
    }
}

/// "[main/INFO] (FabricLoader/GameProvider) Loading 52 mods:" (also "Loading 1 mod:").
fn is_mod_list_title(line: &str) -> bool {
    let Some(i) = line.rfind("Loading ") else {
        return false;
    };
    let rest = &line[i + "Loading ".len()..];
    let digits = rest.chars().take_while(char::is_ascii_digit).count();
    digits > 0 && matches!(&rest[digits..], " mods:" | " mod:")
}

/// A log for staff or a suggestion: names and tokens taken out of the WHOLE text first, then, when it is
/// longer than `max`, the header ([`log_header`]) + a "cut from the middle" line + the end. A log within `max`
/// stays as it is.
pub fn scrubbed_log_head_tail(text: &str, max: usize) -> String {
    head_tail(&scrub(text, &Own::this_pc()), max)
}

fn head_tail(clean: &str, max: usize) -> String {
    if clean.len() <= max {
        return clean.to_owned();
    }
    let cut_marker =
        |bytes: usize| format!("--- {} KB cut from the middle ---\n", bytes.div_ceil(1024));
    let marker_budget = cut_marker(clean.len()).len();
    let head = log_header(clean);
    let head = if head.len() + marker_budget >= max {
        ""
    } else {
        head
    };
    let mut tail = tail_of(clean, max.saturating_sub(head.len() + marker_budget));
    let tail_start = clean.len() - tail.len();
    if tail_start > 0
        && clean.as_bytes()[tail_start - 1] != b'\n'
        && let Some((_, rest)) = tail.split_once('\n')
        && !rest.is_empty()
    {
        tail = rest;
    }
    if head.is_empty() {
        return tail.to_owned();
    }
    let marker = cut_marker(clean.len() - head.len() - tail.len());
    format!("{head}{marker}{tail}")
}

/// A run's in-memory log keeps only its last lines, so a long session loses the start of the game's output.
/// When `text` lacks the header of the instance's `latest.log` (this run's, read from `game_dir`), that header
/// is put in front of it with a line saying so. Without a fresh `latest.log` the text stays as it is.
pub fn with_latest_log_header(text: &str, game_dir: &Path, started: SystemTime) -> String {
    let path = game_dir.join("logs").join("latest.log");
    let fresh = std::fs::metadata(&path)
        .and_then(|m| m.modified())
        .is_ok_and(|modified| modified >= started);
    if !fresh {
        return text.to_owned();
    }
    // Only the start of the file is needed: a log can be many MB.
    let mut buf = Vec::new();
    let read = std::fs::File::open(&path)
        .and_then(|f| std::io::Read::read_to_end(&mut std::io::Read::take(f, 64 * 1024), &mut buf));
    if read.is_err() {
        return text.to_owned();
    }
    let latest = String::from_utf8_lossy(&buf);
    let header = log_header(&latest);
    let Some(first) = header.lines().map(str::trim).find(|l| !l.is_empty()) else {
        return text.to_owned();
    };
    if text.contains(first) {
        return text.to_owned();
    }
    format!(
        "{}\n--- Arctic: the start of this log was no longer in memory, the first lines of the instance's latest.log are above ---\n{text}",
        header.trim_end()
    )
}

/// How many lines of `latest.log` go along with a log that only has the launch line.
pub const LATEST_LOG_TAIL_LINES: usize = 400;

/// A log that is only the launch line (or nearly empty) shows the staff nothing: the end of the
/// instance's `latest.log` (read from `game_dir`) is added to it, and the text says so. The result
/// still has to go through [`scrubbed_shared_log`], which takes tokens and session IDs out.
///
/// Only a `latest.log` modified at or after `started` (the run's start) is used: an older one
/// belongs to a previous run and would mislead.
pub fn with_latest_log_tail(text: &str, game_dir: &Path, started: SystemTime) -> String {
    let lines = text.lines().filter(|l| !l.trim().is_empty()).count();
    if lines > 2 || text.len() > 400 {
        return text.to_owned();
    }
    let path = game_dir.join("logs").join("latest.log");
    let fresh = std::fs::metadata(&path)
        .and_then(|m| m.modified())
        .is_ok_and(|modified| modified >= started);
    if !fresh {
        return text.to_owned();
    }
    let Ok(bytes) = std::fs::read(&path) else {
        return text.to_owned();
    };
    let latest = String::from_utf8_lossy(&bytes);
    let all: Vec<&str> = latest.lines().collect();
    let tail = &all[all.len().saturating_sub(LATEST_LOG_TAIL_LINES)..];
    if tail.iter().all(|l| l.trim().is_empty()) {
        return text.to_owned();
    }
    format!(
        "{}\n--- Arctic: the log above was only the launch line, so the last {} lines of the instance's latest.log follow ---\n{}",
        text.trim_end(),
        tail.len(),
        tail.join("\n")
    )
}

/// The log has something besides the launcher's own "──── Launching ... ────" header lines.
/// Without it the game never produced output: it never started.
pub fn has_game_output(text: &str) -> bool {
    text.lines()
        .map(str::trim)
        .any(|l| !l.is_empty() && !l.starts_with("──── Launching "))
}

/// What "Send log" sends for a game run.
#[derive(Debug, PartialEq, Eq)]
pub enum LogToSend {
    /// The game's own log.
    Game(String),
    /// The game never started: the launcher's log of that launch attempt, with a note on top.
    NeverStarted(String),
    /// Nothing worth sending.
    Nothing,
}

/// A game log with only the launch header (or nothing) shows the staff nothing about the game:
/// the launcher's own lines from that launch attempt go instead, and the text says why.
pub fn log_to_send(game_log: &str, launcher_lines: &[&str]) -> LogToSend {
    if has_game_output(game_log) {
        return LogToSend::Game(game_log.to_owned());
    }
    if launcher_lines.iter().all(|l| l.trim().is_empty()) {
        return LogToSend::Nothing;
    }
    LogToSend::NeverStarted(format!(
        "--- Arctic: the game never started (the log had only the launch header); this is the launcher log of that launch attempt ---\n{}",
        launcher_lines.join("\n")
    ))
}

/// A scrubbed log for staff, with repeated messages collapsed and both ends kept.
pub fn scrubbed_shared_log(text: &str, max: usize) -> String {
    shared_log(text, max, &Own::this_pc())
}

fn shared_log(text: &str, max: usize, own: &Own) -> String {
    // Redact before adding markers or cutting, while multiline secrets are still intact.
    let clean = scrub(text, own);
    let text = collapse_log_repeats(text, clean);
    if text.len() <= max {
        return text;
    }

    let cut_marker =
        |bytes: usize| format!("--- {} KB cut from the middle ---\n", bytes.div_ceil(1024));
    let marker_budget = cut_marker(text.len()).len();
    if max < marker_budget {
        return tail_of(&text, max).to_owned();
    }

    let head_limit = (60 * 1024).min(max / 5).min(max - marker_budget);
    let head_end = head_of(&text, head_limit).rfind('\n').map_or(0, |i| i + 1);
    let mut tail = tail_of(&text, max - marker_budget - head_end);
    let tail_start = text.len() - tail.len();
    // Keep complete tail lines when they fit, or the end of an oversized last line.
    if text.as_bytes()[tail_start - 1] != b'\n'
        && let Some((_, rest)) = tail.split_once('\n')
        && !rest.is_empty()
    {
        tail = rest;
    }
    let marker = cut_marker(text.len() - head_end - tail.len());
    format!("{}{marker}{tail}", &text[..head_end])
}

fn collapse_log_repeats(text: &str, clean: String) -> String {
    let lines: Vec<_> = clean.split_inclusive('\n').collect();
    // Different messages can become identical after redaction.
    let keys: Vec<_> = text
        .lines()
        .map(|line| {
            let (time, message) = log_timestamp(line);
            (time.is_some(), message)
        })
        .collect();
    if lines.len() != keys.len() {
        return clean;
    }
    let mut out = String::new();
    let mut start = 0;
    while start < lines.len() {
        // Try the shortest period first. A repeat must match the whole block.
        let width = (1..=4)
            .find(|&width| {
                start + 2 * width <= keys.len()
                    && keys[start..start + width] == keys[start + width..start + 2 * width]
            })
            .unwrap_or(1);
        let first_end = start + width;
        for line in &lines[start..first_end] {
            out.push_str(line);
        }
        let mut end = first_end;
        while end + width <= keys.len() && keys[start..first_end] == keys[end..end + width] {
            end += width;
        }
        if end > first_end {
            let last = lines[end - 1];
            let count = (end - first_end) / width;
            let (time, _) = log_timestamp(last);
            let ending = if last.ends_with("\r\n") {
                "\r\n"
            } else if last.ends_with('\n') {
                "\n"
            } else {
                ""
            };
            if width == 1 {
                out.push_str(&format!("... repeated {count} more times"));
            } else {
                out.push_str(&format!(
                    "... preceding {width} lines repeated {count} more times"
                ));
            }
            if let Some(time) = time {
                out.push_str(&format!(" (until {time})"));
            }
            out.push_str(ending);
        }
        start = end;
    }
    out
}

fn log_timestamp(line: &str) -> (Option<&str>, &str) {
    if let [b'[', h1, h2, b':', m1, m2, b':', s1, s2, b']', ..] = line.as_bytes()
        && [h1, h2, m1, m2, s1, s2].into_iter().all(u8::is_ascii_digit)
    {
        (Some(&line[1..9]), &line[10..])
    } else {
        (None, line)
    }
}

/// The `hs_err_pid*.log` file a log points at ("An error report file ... is saved as"), trimmed like
/// the attached copy. None if the log already holds the report's frames or the file is missing.
pub(crate) fn referenced_hs_err(text: &str, game_dir: &Path) -> Option<String> {
    if text.contains("Native frames:") || text.contains("Java frames:") {
        return None;
    }
    static NAME: OnceLock<Regex> = OnceLock::new();
    let re = NAME.get_or_init(|| {
        Regex::new(r"(?m)^#?\s*([^\r\n]*hs_err_pid\d+\.log)\s*$").expect("valid pattern")
    });
    let path = re
        .captures_iter(text)
        .last()?
        .get(1)?
        .as_str()
        .trim()
        .to_owned();
    let name = path.rsplit(['/', '\\']).next()?;
    let candidates = [PathBuf::from(&path), game_dir.join(name)];
    let file = candidates
        .iter()
        .find(|c| c.is_file() && std::fs::metadata(c).is_ok_and(|m| m.len() <= 4 * 1024 * 1024))?;
    let report = trim_hs_err(&std::fs::read_to_string(file).ok()?);
    report.contains(JAVA_FATAL_HEADER).then_some(report)
}

/// The part of Java's `hs_err_pid` file worth sending: the header, the summary (without the command line,
/// which holds the game's arguments) and the thread that died. The process section onward (VM arguments,
/// environment variables, loaded libraries, system details) is left out: it describes the PC, not the crash.
pub fn trim_hs_err(text: &str) -> String {
    let mut out = Vec::new();
    for line in text.lines() {
        if line.trim_start().starts_with("--------------- ") && line.contains("P R O C E S S") {
            break;
        }
        let lower = line.trim_start().to_ascii_lowercase();
        if lower.starts_with("command line:")
            || lower.starts_with("java_command:")
            || lower.starts_with("jvm_args:")
        {
            continue;
        }
        out.push(line);
    }
    out.join(
        "
",
    )
}

/// What identifies this PC's owner in paths and logs.
pub struct Own {
    pub home: Option<String>,
    pub user: Option<String>,
}

impl Own {
    fn this_pc() -> Self {
        Self {
            home: std::env::var("USERPROFILE")
                .or_else(|_| std::env::var("HOME"))
                .ok(),
            user: std::env::var("USERNAME")
                .or_else(|_| std::env::var("USER"))
                .ok(),
        }
    }
}

/// The shortest piece of a cut home path worth redacting: fewer characters would hit ordinary words.
const MIN_CUT_HOME_CHARS: usize = 4;

/// A home folder that a cut sliced through: the text (or a line) starting with the END of the path
/// (`rs🌹\AppData\...`, `C:\Users\TestUse` cut off at the front) or ending with its START
/// (`...C:\Users\TestUs`, cut off at the back). The tail piece needs a path separator after it, the head piece
/// must reach the end of its line, and both need [`MIN_CUT_HOME_CHARS`] characters, so ordinary words that
/// merely end like the user name stay.
fn scrub_cut_home(text: &str, home: &str) -> String {
    let starts: Vec<usize> = home.char_indices().map(|(i, _)| i).collect();
    let mut out = text.to_owned();
    // Longest first: the alternation takes the first branch that fits.
    let tails: Vec<String> = starts
        .iter()
        .skip(1)
        .map(|&i| &home[i..])
        .filter(|piece| piece.chars().count() >= MIN_CUT_HOME_CHARS)
        .map(regex::escape)
        .collect();
    if !tails.is_empty()
        && let Ok(re) = Regex::new(&format!(r"(?im)^(?:{})([\\/])", tails.join("|")))
    {
        out = re.replace_all(&out, "<home>${1}").into_owned();
    }
    // A piece of the folder in front of the user's own (`C:\Users\`) says nothing about whose it is.
    let own_part = home.rfind(['\\', '/']).map_or(0, |i| i + 1);
    let heads: Vec<String> = starts
        .iter()
        .skip(MIN_CUT_HOME_CHARS)
        .filter(|&&i| i > own_part)
        .rev()
        .map(|&i| &home[..i])
        .map(regex::escape)
        .collect();
    if !heads.is_empty()
        && let Ok(re) = Regex::new(&format!(r"(?im)(?:{})(\r?)$", heads.join("|")))
    {
        out = re.replace_all(&out, "<home>${1}").into_owned();
    }
    out
}

/// Take out what a stranger shouldn't read: the home folder and user name,
/// sign-in tokens, e-mail addresses and IP addresses.
pub fn scrub(text: &str, own: &Own) -> String {
    static PATTERNS: OnceLock<Vec<(Regex, &'static str)>> = OnceLock::new();
    let patterns = PATTERNS.get_or_init(|| {
        [
            // The game's own start-up line (1.8.9 writes it to latest.log): the token and the player's id.
            (r"\(Session ID is [^)\r\n]*\)?", "(Session ID is <hidden>)"),
            (
                r"(?i)(--(?:accessToken|uuid|username|xuid|clientId|session)\s+)\S+",
                "${1}<hidden>",
            ),
            (
                r"(?i)((?:access_?token|session_?id|bearer|token)[\x22'\s:=]+)[A-Za-z0-9._\-]{20,}",
                "${1}<hidden>",
            ),
            (
                r"eyJ[A-Za-z0-9_\-]{10,}\.[A-Za-z0-9_\-]{10,}\.[A-Za-z0-9_\-]{10,}",
                "<hidden>",
            ),
            (r"Setting user: \S+", "Setting user: <player>"),
            (
                r"[A-Za-z0-9._%+\-]+@[A-Za-z0-9.\-]+\.[A-Za-z]{2,}",
                "<email>",
            ),
            (r"\b(?:\d{1,3}\.){3}\d{1,3}\b", "<ip>"),
        ]
        .into_iter()
        .filter_map(|(p, r)| Regex::new(p).ok().map(|re| (re, r)))
        .collect()
    });
    let mut out = text.to_owned();
    if let Some(home) = own.home.as_deref().filter(|h| h.len() > 3) {
        for variant in [home.to_owned(), home.replace('\\', "/")] {
            if let Ok(re) = Regex::new(&format!("(?i){}", regex::escape(&variant))) {
                out = re.replace_all(&out, "<home>").into_owned();
            }
            out = scrub_cut_home(&out, &variant);
        }
    }
    if let Some(user) = own.user.as_deref().filter(|u| u.len() >= 3) {
        // `\b` only where the name's edge is a word character (a name ending in an emoji has no boundary).
        let word = |c: Option<char>| c.is_some_and(|c| c.is_alphanumeric() || c == '_');
        let edge = |on: bool| if on { r"\b" } else { "" };
        let pattern = format!(
            "(?i){}{}{}",
            edge(word(user.chars().next())),
            regex::escape(user),
            edge(word(user.chars().next_back()))
        );
        if let Ok(re) = Regex::new(&pattern) {
            out = re.replace_all(&out, "<user>").into_owned();
        }
    }
    for (re, replacement) in patterns {
        out = re.replace_all(&out, *replacement).into_owned();
    }
    out
}

#[cfg(test)]
mod tests {
    const VANILLA_EXIT_398: &str = include_str!("../tests/fixtures/crash-398-vanilla-exit.log");
    const HANG_436: &str = include_str!("../tests/fixtures/crash-436-customrecipe-hang.log");
    const HANG_487: &str = include_str!("../tests/fixtures/crash-487-iris-shader-hang.log");
    const HANG_489: &str = include_str!("../tests/fixtures/crash-489-gl-fence-hang.log");
    const HANG_516: &str = include_str!("../tests/fixtures/crash-516-jei-hang.log");
    /// Crash 1061 (also 952, 1046): the render thread parked in Polarium's Workers.join for good,
    /// trimmed; the busy helper's stack is the one crash 952's hang dump kept.
    const HANG_1061: &str = include_str!("../tests/fixtures/crash-1061-polarium-extract-hang.log");
    const FREEZE_440: &str = include_str!("../tests/fixtures/crash-440-create-world-freeze.log");
    const SODIUM_490: &str = include_str!("../tests/fixtures/crash-490-sodium-driver.log");

    #[test]
    fn sodium_driver_block_490_outranks_freeze_and_auth_noise() {
        let (noise, hang_and_exit) = SODIUM_490
            .split_once("[Arctic diagnostics] hang begin")
            .unwrap();
        let (hang, exit) = hang_and_exit
            .split_once("[Arctic diagnostics] exit Runtime.exit()")
            .unwrap();
        let driver_frame = "net.caffeinemc.mods.sodium.client.compatibility.checks.GraphicsDriverChecks.postContextInit";
        let hang_only = format!("{noise}[Arctic diagnostics] hang begin{hang}");
        assert!(first_java_error(SODIUM_490, None).is_none());
        let dir = tempfile::tempdir().unwrap();
        for log in [
            SODIUM_490.to_owned(),
            hang_only.clone(),
            format!("{noise}{exit}"),
        ] {
            let diagnosis = crate::crash_conflicts::diagnose_exit_in(&log, 1, dir.path()).unwrap();
            assert_eq!(diagnosis.title, SODIUM_DRIVER_TITLE);
            assert_eq!(
                diagnosis
                    .detail
                    .matches("Intel(R) HD Graphics 4000")
                    .count(),
                1
            );
            assert!(diagnosis.detail.contains("driver 10.18.10.4358"));
            assert!(diagnosis.detail.contains("Update your graphics driver"));
            assert!(diagnosis.detail.contains("dedicated GPU"));
            let report = Report::build(
                "1.21.11",
                "Fabric",
                "The game froze and was closed",
                &[&log],
                &[],
                None,
                None,
            );
            assert_eq!(report.title, SODIUM_DRIVER_TITLE);
            assert!(report.log.starts_with(&format!(
                "\n---- first error ----\nError: {SODIUM_DRIVER_TITLE}\nknot//{driver_frame}("
            )));
            assert!(report.log.contains(&format!(
                "---- diagnosis ----\n{SODIUM_DRIVER_TITLE}\nmatched: knot//{driver_frame}("
            )));
            assert!(report.log.contains(
                "Available display adapters include Intel(R) HD Graphics 4000 (driver 10.18.10.4358"
            ));
        }
        let recovered =
            format!("{hang_only}[Arctic diagnostics] hang recovered; render progress resumed");
        assert!(sodium_driver_diagnosis(&recovered).is_none());
        assert!(
            sodium_driver_diagnosis(&format!(
                "    at knot//{driver_frame}(GraphicsDriverChecks.java:25)"
            ))
            .is_none()
        );
    }

    #[test]
    fn sodium_driver_block_requires_a_graphics_driver_check() {
        let unrelated_dialog = SODIUM_490.replace(
            "compatibility.checks.GraphicsDriverChecks.postContextInit",
            "compatibility.checks.WindowsModuleChecks.checkModules",
        );
        assert!(sodium_driver_diagnosis(&unrelated_dialog).is_none());
    }

    #[test]
    fn sodium_driver_block_accepts_startup_checks_without_adapter_inventory() {
        let exit = "[Arctic diagnostics] exit caller other knot//net.caffeinemc.mods.sodium.client.compatibility.checks.GraphicsDriverChecks.preContextInit";
        let snapshot = "---- logs/arctic-freezes/freeze-now.txt ----\n\
                        duration: 3.00s (still frozen when written)\n\
                        == Where the time went (frames present in the most samples) ==\n\
                        100% net.caffeinemc.mods.sodium.client.compatibility.checks.GraphicsDriverChecks.postContextInit(GraphicsDriverChecks.java:25)\n";
        for log in [exit, snapshot] {
            let diagnosis = diagnose(log).unwrap();
            assert_eq!(diagnosis.title, SODIUM_DRIVER_TITLE);
            assert!(!diagnosis.detail.contains("Available display adapters"));
        }
    }

    #[test]
    fn create_world_freeze_groups_by_the_client_call_site() {
        let upload = |snapshot: &str| {
            Report::build(
                "1.21.11",
                "Fabric",
                "",
                &[
                    "[15:57:49] [Download-2/ERROR] Failed to fetch user properties",
                    "    com.mojang.authlib.exceptions.InvalidCredentialsException: Status: 401",
                    "    java.io.IOException: unrelated background error",
                    "---- logs/arctic-freezes/freeze-test.txt ----",
                    snapshot,
                ],
                &[],
                None,
                Some("exit code -805306369 (0xCFFFFFFF)"),
            )
        };
        fn fingerprint_input(report: &Report) -> &str {
            // The server reads Error: lines before falling back to the title.
            let line = report.log.lines().find(|line| !line.is_empty()).unwrap();
            assert!(line.starts_with("Error: Watchdog freeze at exit ["));
            assert!(!line.contains(|c: char| c.is_ascii_digit()));
            line
        }
        let report = upload(FREEZE_440);
        assert_eq!(
            report.title,
            "The game was closed while the Create World screen was loading"
        );
        assert_eq!(
            freeze_group_frame(FREEZE_440, FREEZE_440),
            Some("net.minecraft.class_525.method_64244")
        );
        let repeat = FREEZE_440
            .replace("3c4e4871", "abcdef12")
            .replace("class_525.java:374", "class_525.java:375")
            .replace("    at knot//", "    at app//")
            .replace(
                "100%  knot//net.minecraft.class_525",
                "100%  app//net.minecraft.class_525",
            );
        assert_eq!(
            fingerprint_input(&report),
            fingerprint_input(&upload(&repeat))
        );

        let other_call = FREEZE_440.replace("method_64244", "method_64245");
        let driver_hang = "Arctic: game froze for 3.0s, mostly in org.lwjgl.opengl.GL20C.nglGetProgramiv(Native Method)\nduration: 3.00s (still frozen when written)\n";
        for different in [other_call.as_str(), driver_hang] {
            assert_ne!(
                fingerprint_input(&report),
                fingerprint_input(&upload(different))
            );
        }
    }

    #[test]
    fn brief_menu_wait_does_not_attribute_the_freeze_to_arctic() {
        let snapshot = FREEZE_440.replace(
            "knot//net.minecraft.class_437.method_25423(class_437.java:326)",
            "knot//com.arcticlauncher.client.Example.open(Example.java:12)",
        );
        let diagnosis = diagnose(&snapshot).unwrap();
        assert!(diagnosis.title.contains("Create World"));
        assert!(diagnosis.mods.is_empty());
        assert!(!diagnosis.detail.contains("Arctic bug"));

        let fatal = "Exception in thread \"Render thread\" java.lang.IllegalStateException: crashed\n    at example.Game.stop(Game.java:42)";
        let report = Report::build(
            "1.21.11",
            "Fabric",
            "Crash",
            &[FREEZE_440, fatal],
            &[],
            None,
            None,
        );
        assert_eq!(report.title, "Crash");
        assert!(
            report
                .log
                .starts_with("\n---- first error ----\njava.lang.IllegalStateException: crashed")
        );
    }

    #[test]
    fn report_436_names_the_frozen_mod_over_the_optional_mixin_warning() {
        let (diagnosis, matched) = diagnose_match(HANG_436, None).unwrap();
        assert_eq!(diagnosis.title, "customrecipe froze the game");
        assert_eq!(diagnosis.mods, ["customrecipe"]);
        assert!(diagnosis.detail.contains("third-party code"));
        assert!(
            diagnosis
                .detail
                .contains("VanillaRecipesScreen.findLocalRecipes")
        );
        assert!(matched.contains("94%"));

        // The uploaded report can omit the snapshot header while retaining the samples.
        let start = HANG_436.find("---- logs/arctic-freezes/").unwrap();
        let end = HANG_436.find("samples: 97").unwrap();
        let trimmed = [&HANG_436[..start], &HANG_436[end..]].concat();
        let report = Report::build("26.3", "Fabric", "", &[&trimmed], &[], None, None);
        assert_eq!(report.title, diagnosis.title);
        assert!(
            report
                .log
                .contains("---- diagnosis ----\ncustomrecipe froze the game\n")
        );
        assert!(!report.title.contains("c2me"));

        let without_exit_summary = trimmed
            .lines()
            .filter(|l| !l.starts_with("Hang at exit:"))
            .collect::<Vec<_>>()
            .join("\n");
        assert_eq!(
            diagnose(&without_exit_summary).unwrap().title,
            diagnosis.title
        );
    }

    #[test]
    fn report_487_explains_the_iris_freeze_and_skips_the_player_attributes_401() {
        let (log, launcher) = HANG_487.split_once("---- launcher log ----\n").unwrap();
        let (launcher, exit) = launcher.split_once("(exit code ").unwrap();
        let (diagnosis, matched) = diagnose_match(HANG_487, None).unwrap();
        assert_eq!(diagnosis.title, IRIS_SHADER_LOADING_TITLE);
        assert!(diagnosis.detail.contains("slower graphics cards"));
        assert!(matched.contains("iris.shaderpack.ShaderPack.<init>"));

        let (_, without_auth_header) = log.split_once('\n').unwrap();
        let console_trace = without_auth_header
            .lines()
            .map(|line| {
                if line.contains("path=/player/attributes,") {
                    "Caused by: com.mojang.authlib.exceptions.MinecraftClientHttpException: Status: 401"
                } else {
                    line
                }
            })
            .collect::<Vec<_>>()
            .join("\n");
        for log in [log, without_auth_header, &console_trace] {
            assert_eq!(first_java_error(log, None), None);
            let report = Report::build(
                "1.21.11",
                "Fabric",
                "The game froze and was closed",
                &log.lines().collect::<Vec<_>>(),
                &launcher.lines().collect::<Vec<_>>(),
                None,
                Some(&format!("(exit code {exit}")),
            );
            assert_eq!(report.title, IRIS_SHADER_LOADING_TITLE);
            assert!(report.log.contains("Error: Watchdog freeze at exit"));
            assert!(!report.log.contains("---- first error ----"));
            assert!(!report.log.contains("---- first exceptions ----"));
        }
    }

    #[test]
    fn report_516_explains_the_jei_recipe_loading_freeze() {
        let (diagnosis, matched) = diagnose_match(HANG_516, None).unwrap();
        assert_eq!(diagnosis.title, JEI_RECIPE_LOADING_TITLE);
        assert!(diagnosis.detail.contains("when you join a world"));
        assert!(diagnosis.detail.contains("several minutes"));
        assert_eq!(diagnosis.mods, ["jei"]);
        assert!(diagnosis.fix.is_none());
        assert!(matched.contains("AnvilRecipeMaker.getAnvilOutput"));

        let mods = tempfile::tempdir().unwrap();
        assert_eq!(
            crate::crash_conflicts::diagnose_exit_in(HANG_516, -805306369, mods.path()),
            Some(diagnosis)
        );
        let lines: Vec<_> = HANG_516.lines().collect();
        let report = Report::build(
            "1.20.1",
            "Fabric",
            "The game froze and was closed",
            &lines,
            &[],
            None,
            None,
        );
        assert_eq!(report.title, JEI_RECIPE_LOADING_TITLE);
        assert!(report.log.contains("Error: Watchdog freeze at exit"));
        assert!(report.log.contains(&format!(
            "---- diagnosis ----\n{JEI_RECIPE_LOADING_TITLE}\nmatched:"
        )));
        assert!(!report.log.contains("porting_lib_base failed"));
        assert!(!report.log.contains("failed to change the game"));
    }

    #[test]
    fn report_1061_is_a_polarium_extract_hang_not_a_jvm_stall_or_json_error() {
        let (diagnosis, matched) = diagnose_match(HANG_1061, None).unwrap();
        assert_eq!(diagnosis.title, POLARIUM_EXTRACT_HANG_TITLE);
        assert!(diagnosis.detail.contains("This is an Arctic bug"));
        assert!(
            diagnosis
                .detail
                .contains("-Dpolarium.parallelExtract=false")
        );
        assert_eq!(diagnosis.mods, ["polarium", "healthindicators"]);
        assert!(matched.contains("com.arcticlauncher.polarium.Workers.join(Workers.java:263)"));
        assert!(matched.contains(
            "Polarium Worker stuck in knot//net.minecraft.client.renderer.entity.LivingEntityRenderer.handler$bpd000$healthindicators$onExtractRenderState("
        ));

        let lines: Vec<_> = HANG_1061.lines().collect();
        let report = Report::build(
            "26.3",
            "Fabric",
            "The game froze and was closed",
            &lines,
            &[],
            None,
            None,
        );
        assert_eq!(report.title, POLARIUM_EXTRACT_HANG_TITLE);
        assert!(report.log.contains("Error: Watchdog freeze at exit"));
        let first = report
            .log
            .split_once("---- first error ----\n")
            .unwrap()
            .1
            .split("\n---- ")
            .next()
            .unwrap();
        assert!(first.contains("Workers.join"), "{first}");
        assert!(!first.contains("MalformedJsonException"), "{first}");
        assert!(report.log.contains(&format!(
            "---- diagnosis ----\n{POLARIUM_EXTRACT_HANG_TITLE}\nmatched:"
        )));
        assert!(!report.log.contains(crate::jvm_stall::TITLE));
    }

    /// HANG_1061 without the "All other threads" list, so no busy Polarium Worker is known.
    fn hang_1061_without_workers() -> String {
        let (without_workers, _) = HANG_1061.split_once("== All other threads").unwrap();
        let rest = HANG_1061.split_once("\nHang at exit:").unwrap().1;
        format!("{without_workers}\nHang at exit:{rest}")
    }

    const HANG_1061_JVM_STALL: &str =
        "jvm stall: 12.2s of 21.6s lost to JVM-wide pauses (whole game paused)\n";

    #[test]
    fn polarium_extract_hang_needs_polarium_waiting_in_the_samples() {
        // Without the busy helper's stack and without a JVM stall: still Polarium's hang, with no
        // other mod named.
        let text = hang_1061_without_workers().replace(HANG_1061_JVM_STALL, "");
        let (diagnosis, matched) = diagnose_match(&text, None).unwrap();
        assert_eq!(diagnosis.title, POLARIUM_EXTRACT_HANG_TITLE);
        assert_eq!(diagnosis.mods, ["polarium"]);
        assert!(!matched.contains("stuck in"));

        // Another wait in the same stall is not Polarium's: the JVM-wide stall rule still applies.
        let other = HANG_1061
            .replace(
                "com.arcticlauncher.polarium.Workers.join",
                "example.Pool.join",
            )
            .replace(
                "com.arcticlauncher.polarium.ParallelExtract",
                "example.Extract",
            );
        let diagnosis = diagnose(&other).unwrap();
        assert_eq!(diagnosis.title, crate::jvm_stall::TITLE);

        // An idle Polarium helper is not the stuck one.
        assert_eq!(
            stuck_polarium_worker(
                "thread \"Polarium Worker\" WAITING\n    at java.base/jdk.internal.misc.Unsafe.park(Native Method)\n    at knot//com.arcticlauncher.polarium.Workers$Helper.run(Workers.java:144)\n"
            ),
            None
        );
    }

    #[test]
    fn polarium_extract_hang_needs_the_render_thread_parked_in_join() {
        // The render thread runs a batch itself inside join and is stuck in mod code there: no
        // helper is involved, so the mod in the samples is the culprit.
        let park = "java.base/jdk.internal.misc.Unsafe.park(Native Method)";
        let lock = "java.base/java.util.concurrent.locks.LockSupport.park(LockSupport.java:223)";
        let working = [
            "knot//net.minecraft.client.renderer.entity.LivingEntityRenderer.handler$bpd000$healthindicators$onExtractRenderState(LivingEntityRenderer.java:3557)",
            "knot//com.arcticlauncher.polarium.ParallelExtract.made(ParallelExtract.java:239)",
            "knot//com.arcticlauncher.polarium.Workers$Batch.drain(Workers.java:106)",
        ];
        let text = HANG_1061
            .replace(
                &format!("  100%  {park}\n  100%  {lock}\n"),
                &working.map(|f| format!("  100%  {f}\n")).concat(),
            )
            .replace(
                &format!("[6x] stack 1\n    at {park}\n    at {lock}\n"),
                &format!(
                    "[6x] stack 1\n{}",
                    working.map(|f| format!("    at {f}\n")).concat()
                ),
            )
            .replace(HANG_1061_JVM_STALL, "");
        assert!(polarium_join_wait(latest_freeze_snapshot(&text)).is_none());
        let diagnosis = diagnose(&text).unwrap();
        assert_ne!(diagnosis.title, POLARIUM_EXTRACT_HANG_TITLE);

        // Park and join hot in different stacks is not one parked wait either.
        let split = HANG_1061.replace(
            &format!("[6x] stack 1\n    at {park}\n    at {lock}\n"),
            &format!(
                "[3x] stack 1\n    at {park}\n    at knot//example.Other.wait(Other.java:1)\n\n[3x] stack 2\n    at knot//example.Spin.run(Spin.java:1)\n"
            ),
        );
        assert!(polarium_join_wait(latest_freeze_snapshot(&split)).is_none());
        assert_ne!(diagnose(&split).unwrap().title, POLARIUM_EXTRACT_HANG_TITLE);
    }

    #[test]
    fn polarium_extract_hang_gives_way_to_memory_and_jvm_stalls() {
        // No busy helper: a JVM-wide stall is the better explanation.
        let diagnosis = diagnose(&hang_1061_without_workers()).unwrap();
        assert_eq!(diagnosis.title, crate::jvm_stall::TITLE);

        // A full heap wins even with a busy helper, which may just be stalled in GC.
        let full = "heap: 10900 MB used of 11320 MB max at start";
        let text = HANG_1061
            .replace("heap: 8448 MB used of 11320 MB max at start", full)
            .replace(HANG_1061_JVM_STALL, "");
        assert!(polarium_extract_hang(latest_freeze_snapshot(&text), &text, "").is_none());
        assert_ne!(diagnose(&text).unwrap().title, POLARIUM_EXTRACT_HANG_TITLE);

        let gc = HANG_1061.replace(
            HANG_1061_JVM_STALL,
            "gc during freeze: 40 collections, 15000 ms\n",
        );
        assert_ne!(diagnose(&gc).unwrap().title, POLARIUM_EXTRACT_HANG_TITLE);
    }

    #[test]
    fn polarium_extract_hang_needs_the_snapshot_still_frozen() {
        // An earlier freeze in Workers.join recovered; the run then hung somewhere else.
        let (before, _) = HANG_1061.split_once("\nHang at exit:").unwrap();
        let recovered = format!(
            "{}\n\n---- diagnostics ----\n[Arctic diagnostics] hang begin; no render progress for 30012 ms\n[Arctic diagnostics] thread \"Render thread\" RUNNABLE\n    at knot//example.Spin.run(Spin.java:12)\n    at knot//net.minecraft.client.Minecraft.runTick(Minecraft.java:1274)\n",
            before.replace(" (still frozen when written)", "")
        );
        let diagnosis = diagnose(&recovered).unwrap();
        assert_ne!(diagnosis.title, POLARIUM_EXTRACT_HANG_TITLE);

        // The final hang dump shows the render thread elsewhere: the snapshot is not this hang.
        let elsewhere = format!(
            "{before}\n\n---- diagnostics ----\n[Arctic diagnostics] hang begin; no render progress for 30012 ms\n[Arctic diagnostics] thread \"Render thread\" RUNNABLE\n    at knot//example.Spin.run(Spin.java:12)\n"
        );
        assert_ne!(
            diagnose(&elsewhere).unwrap().title,
            POLARIUM_EXTRACT_HANG_TITLE
        );

        // A hang that recovered later is not a hang that ended the run.
        let later = HANG_1061.replace(
            "[Arctic diagnostics] hang begin; no render progress for 30012 ms",
            "[Arctic diagnostics] hang begin; no render progress for 30012 ms\n[Arctic diagnostics] hang recovered after 31000 ms",
        );
        assert!(polarium_extract_hang(latest_freeze_snapshot(&later), &later, "").is_none());
    }

    #[test]
    fn stuck_polarium_worker_stays_within_this_freeze() {
        // An older dump in the log names another mod's busy helper; this freeze has none.
        let old = "[Arctic diagnostics] old dump\nthread \"Polarium Worker\" RUNNABLE\n    at knot//example.Other.handler$abc000$othermod$extract(Other.java:1)\n    at knot//com.arcticlauncher.polarium.Workers$Batch.drain(Workers.java:106)\n";
        let text = hang_1061_without_workers()
            .replace(HANG_1061_JVM_STALL, "")
            .replace(
                "---- game log ----\n",
                &format!("---- game log ----\n{old}"),
            );
        let (diagnosis, matched) = diagnose_match(&text, None).unwrap();
        assert_eq!(diagnosis.title, POLARIUM_EXTRACT_HANG_TITLE);
        assert_eq!(diagnosis.mods, ["polarium"]);
        assert!(!matched.contains("othermod"));
    }

    #[test]
    fn jei_recipe_loading_needs_an_active_client_stall() {
        let (log, dump) = HANG_516.split_once("---- diagnostics ----").unwrap();
        assert!(diagnose(log).is_none());
        assert!(diagnose(&format!("{dump}\n[Arctic diagnostics] hang recovered")).is_none());

        let worker_stack = dump.replace("\"Render thread\"", "\"Worker-Main-1\"");
        let client_stack = dump.replace("\"Render thread\"", "\"Client thread\"");
        let unrelated_frame = dump.replace("mezz.jei.", "example.not_jei.");
        for text in [worker_stack, unrelated_frame] {
            assert_eq!(
                diagnose(&text).unwrap().title,
                "The game froze and was closed"
            );
        }
        assert_eq!(
            diagnose(&client_stack).unwrap().title,
            JEI_RECIPE_LOADING_TITLE
        );

        let sample = "---- logs/arctic-freezes/freeze.txt ----\n\
            duration: 16.0s (still frozen when written)\n\
            == Where the time went (frames present in the most samples) ==\n\
            95%  mezz.jei.startup.JeiStarter.start(JeiStarter.java:42)";
        assert_eq!(diagnose(sample).unwrap().title, JEI_RECIPE_LOADING_TITLE);
        assert!(diagnose(&sample.replace(" (still frozen when written)", "")).is_none());
    }

    #[test]
    fn report_s978w2_explains_the_gl_frame_wait_crash() {
        let log = include_str!("../tests/fixtures/crash-S978W2-gl-frame-wait.log");
        let (console, report_body) = log.split_once("---- Minecraft Crash Report ----").unwrap();
        let report = format!("{log}\nSuspected Mods: Polarium (polarium)\n");
        let captured: String = report_body
            .lines()
            .skip_while(|line| !line.starts_with("java.lang.IllegalStateException:"))
            .take_while(|line| !line.starts_with("A detailed walkthrough"))
            .map(|line| format!("{VANILLA_CRASH_TRACE}{line}\n"))
            .collect();
        let captured = format!("{}\n{captured}", log.lines().next().unwrap());
        let mods = tempfile::tempdir().unwrap();
        for text in [&report, console, &captured] {
            let diagnosis =
                crate::crash_conflicts::diagnose_exit_in(text, -1, mods.path()).unwrap();
            assert_eq!(diagnosis.title, GRAPHICS_DRIVER_HANG_TITLE);
            assert!(diagnosis.mods.is_empty());
            assert!(!diagnosis.detail.contains("Polarium"));
            assert!(
                diagnosis
                    .detail
                    .contains("AMD Radeon HD 5450 (driver from 2015-11-04)")
            );
            assert_eq!(diagnosis.detail.matches("AMD Radeon HD 5450").count(), 1);
            for advice in [
                "Update your graphics driver",
                "older Minecraft version",
                "fewer graphics-heavy mods",
                "turn off shaders",
            ] {
                assert!(diagnosis.detail.contains(advice));
            }
        }
        let fence = log
            .replace("Failed to wait for frame completion", "GL_WAIT_FAILED")
            .replace(
                "GlCommandEncoder.submit(GlCommandEncoder.java:94)",
                "GlFence.awaitCompletion(GlFence.java:27)",
            );
        assert_eq!(diagnose(&fence).unwrap().title, GRAPHICS_DRIVER_HANG_TITLE);
        let mod_throw = log.replace(
            "\tat knot//com.mojang.blaze3d.opengl.GlCommandEncoder.submit",
            "\tat knot//example.mod.OpenGlHook.submit(OpenGlHook.java:1)\n\tat knot//com.mojang.blaze3d.opengl.GlCommandEncoder.submit",
        );
        let unrelated = log.replace(
            "Failed to wait for frame completion",
            "Encoder already closed",
        );
        let warning = "[Render thread/WARN] Caught and recovered\njava.lang.IllegalStateException: Failed to wait for frame completion\n\tat knot//com.mojang.blaze3d.opengl.GlCommandEncoder.submit(GlCommandEncoder.java:94)";
        for text in [&mod_throw, &unrelated, warning] {
            assert!(
                diagnose(text)
                    .is_none_or(|diagnosis| diagnosis.title != GRAPHICS_DRIVER_HANG_TITLE)
            );
        }
    }

    #[test]
    fn recovered_gl_frame_wait_after_reported_exception_does_not_show_driver_banner() {
        let log = concat!(
            "[Render thread/ERROR] Reported exception thrown!\n",
            "    java.lang.NullPointerException: Rendering screen\n",
            "    \tat net.minecraft.client.Minecraft.runTick(Minecraft.java:1274)\n",
            "[Render thread/WARN] Caught and recovered\n",
            "java.lang.IllegalStateException: Failed to wait for frame completion\n",
            "\tat knot//com.mojang.blaze3d.opengl.GlCommandEncoder.submit(GlCommandEncoder.java:94)",
        );
        assert!(
            diagnose(log).is_none_or(|diagnosis| diagnosis.title != GRAPHICS_DRIVER_HANG_TITLE)
        );
    }

    /// Crash 1117 shape: quit a singleplayer world, the save outlasted the "not responding" window.
    fn exit_hang_log(saving: &str, adapter: &str) -> String {
        format!(
            "[23:20:07] [Render thread/INFO]: Stopping!\n{saving}\
             [23:20:25] [Render thread/INFO]: Stopping worker threads\n\
             ---- logs/arctic-freezes/freeze-exit.txt ----\n\
             duration: 20.00s (still frozen when written)\n\
             == Where the time went (frames present in the most samples) ==\n\
             100%  knot//org.lwjgl.opengl.GL32C.nglClientWaitSync(Native Method)\n\
             Hang at exit: client hung for at least 20.00s in knot//org.lwjgl.opengl.GL32C.nglClientWaitSync(Native Method); still frozen at the last watchdog snapshot, no recovery recorded.\n\
             [Arctic diagnostics] runtime: agent=true; display adapters=1 [{adapter}]\n\
             (exit code -805306369 (0xCFFFFFFF; undocumented Windows exit code))"
        )
    }

    const EXIT_SAVES: &str = "[23:20:08] [Server thread/INFO]: Saving worlds\n[23:20:23] [Server thread/INFO]: All chunks are saved\n";
    const OLD_ADAPTER: &str = "Intel(R) HD Graphics 620 (driver 31.0.101.2130, 08-13-2019)";

    #[test]
    fn exit_hang_during_world_save_is_a_slow_disk_not_a_driver_fault() {
        let log = exit_hang_log(EXIT_SAVES, OLD_ADAPTER);
        let diagnosis = diagnose(&log).unwrap();
        assert_eq!(diagnosis.title, EXIT_SAVE_TITLE);
        assert!(diagnosis.detail.contains("SSD"));
        assert!(!diagnosis.detail.contains("Update your graphics driver"));
        // An autosave long before "Stopping!", or no save at all, is not the exit save.
        let earlier = format!("{EXIT_SAVES}{}", exit_hang_log("", OLD_ADAPTER));
        for text in [
            exit_hang_log(
                "[22:01:08] [Server thread/INFO]: Saving worlds\n",
                OLD_ADAPTER,
            ),
            exit_hang_log("", OLD_ADAPTER),
            earlier,
        ] {
            assert_eq!(diagnose(&text).unwrap().title, GRAPHICS_DRIVER_HANG_TITLE);
        }
    }

    #[test]
    fn exit_save_is_found_when_the_summary_frame_is_not_a_gpu_wait() {
        let log = exit_hang_log(EXIT_SAVES, OLD_ADAPTER).replace(
            "knot//org.lwjgl.opengl.GL32C.nglClientWaitSync(Native Method)",
            "net.minecraft.client.Minecraft.exitWorldAndClose(Minecraft.java:1172)",
        );
        assert_eq!(diagnose(&log).unwrap().title, EXIT_SAVE_TITLE);
        // Not an exit hang: the same save lines must not change an in-game freeze.
        let in_game = log.replace("Hang at exit:", "Hang:").replace(
            "(exit code -805306369 (0xCFFFFFFF; undocumented Windows exit code))",
            "",
        );
        assert!(diagnose(&in_game).is_none_or(|d| d.title != EXIT_SAVE_TITLE));
    }

    #[test]
    fn exit_save_window_handles_midnight_and_missing_timestamps() {
        let log = exit_hang_log(
            "[23:20:08] [Server thread/INFO]: Saving worlds\n",
            OLD_ADAPTER,
        )
        .replace("[23:20:07]", "[23:59:50]")
        .replace("[23:20:08]", "[00:00:05]");
        assert_eq!(diagnose(&log).unwrap().title, EXIT_SAVE_TITLE);
        let untimed = exit_hang_log(EXIT_SAVES, OLD_ADAPTER).replace("[23:20:07] ", "");
        assert_eq!(
            diagnose(&untimed).unwrap().title,
            GRAPHICS_DRIVER_HANG_TITLE
        );
    }

    #[test]
    fn in_game_gpu_hang_with_world_saves_is_still_a_driver_hang() {
        let (sampled, _) = HANG_489.split_once("\nHang at exit:").unwrap();
        let text = format!("{EXIT_SAVES}{sampled}");
        assert_eq!(diagnose(&text).unwrap().title, GRAPHICS_DRIVER_HANG_TITLE);
    }

    #[test]
    fn driver_update_advice_depends_on_driver_age() {
        let recent = chrono::Utc::now().format("%m-%d-%Y").to_string();
        let advice = "Update your graphics driver";
        let detail = |adapter: &str| diagnose(&exit_hang_log("", adapter)).unwrap().detail;
        assert!(detail(OLD_ADAPTER).contains(advice));
        assert!(detail("Intel(R) HD Graphics 620 (driver 31.0.101.2130)").contains(advice));
        assert!(detail("Intel(R) HD Graphics 620").contains(advice));
        let current = detail(&format!("Intel(R) UHD Graphics (driver 32.0.1, {recent})"));
        assert!(!current.contains(advice));
        assert!(current.contains("recent"));
        assert!(current.contains("overlays"));
        // A generic adapter's date says nothing about the real GPU.
        let mixed = detail(&format!(
            "Microsoft Basic Display Adapter (driver 10.0, {recent}), {OLD_ADAPTER}"
        ));
        assert!(mixed.contains(advice));
    }

    #[test]
    fn report_489_explains_the_gl_fence_hang_and_skips_background_requests() {
        let (log, exit) = HANG_489.rsplit_once("\n(exit code ").unwrap();
        let exit = format!("(exit code {exit}");
        let (diagnosis, matched) = diagnose_match(HANG_489, None).unwrap();
        assert_eq!(diagnosis.title, GRAPHICS_DRIVER_HANG_TITLE);
        assert!(
            diagnosis
                .detail
                .contains("hung while Minecraft was drawing")
        );
        assert!(diagnosis.detail.contains("Update your graphics driver"));
        assert!(
            diagnosis
                .detail
                .contains("Intel(R) HD Graphics 4000 (driver from 2015-12-21)")
        );
        assert_eq!(
            diagnosis
                .detail
                .matches("Intel(R) HD Graphics 4000")
                .count(),
            1
        );
        assert!(diagnosis.detail.contains("older Minecraft version"));
        assert!(diagnosis.detail.contains("close other GPU-heavy apps"));
        assert!(matched.contains("nglClientWaitSync(Native Method)"));
        let mods_dir = tempfile::tempdir().unwrap();
        let at_exit = crate::crash_conflicts::diagnose_exit_in(log, -805306369, mods_dir.path());
        assert_eq!(at_exit.unwrap(), diagnosis);

        let report = Report::build(
            "26.1",
            "Vanilla",
            "The game froze and was closed",
            &log.lines().collect::<Vec<_>>(),
            &[],
            None,
            Some(&exit),
        );
        assert_eq!(report.title, GRAPHICS_DRIVER_HANG_TITLE);
        assert!(report.log.contains(&diagnosis.detail));
        assert!(!report.log.contains("---- first error ----"));
        assert!(!report.log.contains("---- first exceptions ----"));

        let (_, clipped_realms) = log
            .split_once("Failed to fetch Realms feature flags\n")
            .unwrap();
        assert_eq!(first_java_error(clipped_realms, None), None);

        let (sampled, at_exit) = HANG_489.split_once("\nHang at exit:").unwrap();
        let (diagnosis, matched) = diagnose_match(sampled, None).unwrap();
        assert_eq!(diagnosis.title, GRAPHICS_DRIVER_HANG_TITLE);
        assert!(matched.contains("100%  knot//org.lwjgl.opengl.GL32C.nglClientWaitSync"));
        assert!(!diagnosis.detail.contains("older Minecraft version"));
        let minority = sampled.replace("100%", "50%");
        assert_eq!(
            diagnose(&minority).unwrap().title,
            "The game froze and was closed"
        );
        let recovered = sampled.replace(" (still frozen when written)", "");
        let recovered = format!("{recovered}\n{exit}");
        assert_eq!(
            diagnose(&recovered).unwrap().title,
            "The game froze and was closed"
        );

        let at_exit = format!("Hang at exit:{at_exit}").replace(
            "knot//org.lwjgl.opengl.GL32C.nglClientWaitSync(Native Method)",
            "org.lwjgl.glfw.GLFW.nglfwSwapBuffers(Native Method)",
        );
        assert_eq!(
            diagnose(&at_exit).unwrap().title,
            GRAPHICS_DRIVER_HANG_TITLE
        );
        let new_driver = at_exit.replace(
            "12-21-2015",
            &chrono::Utc::now().format("%m-%d-%Y").to_string(),
        );
        let diagnosis = diagnose(&new_driver).unwrap();
        assert!(diagnosis.detail.contains("driver from"));
        assert!(!diagnosis.detail.contains("older Minecraft version"));
    }

    #[test]
    fn iris_shader_loading_requires_current_client_frames() {
        let start = HANG_487.find("== Where the time went").unwrap();
        let stacks = HANG_487.find("== Distinct client-thread stacks").unwrap();
        let old_iris = [&HANG_487[..start], &HANG_487[stacks..]]
            .concat()
            .replace("net.irisshaders.iris.", "net.coderbot.iris.");
        assert_eq!(
            diagnose(&old_iris).unwrap().title,
            IRIS_SHADER_LOADING_TITLE
        );

        let recovered = HANG_487.replace(" (still frozen when written)", "");
        assert_ne!(
            diagnose(&recovered).unwrap().title,
            IRIS_SHADER_LOADING_TITLE
        );
        let later = format!(
            "{HANG_487}\n---- logs/arctic-freezes/freeze-later.txt ----\n\
             duration: 7.0s (still frozen when written)\n\
             == Likely awaited threads (from the first sample) ==\n\
             at knot//net.irisshaders.iris.Iris.reload(Iris.java:576)"
        );
        assert_eq!(
            diagnose(&later).unwrap().title,
            "The game froze and was closed"
        );
    }

    #[test]
    fn hang_attribution_requires_current_samples_and_one_dominant_owner() {
        let generic = "The game froze and was closed";
        assert_eq!(
            diagnose(&HANG_436.replace("94%", "59%")).unwrap().title,
            generic
        );
        let competing = HANG_436.replace(
            "   94%  knot//net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents",
            "   94%  knot//example.other.ClientTickEvents",
        );
        assert_eq!(diagnose(&competing).unwrap().title, generic);

        let start = HANG_436.find("Hang at exit:").unwrap();
        let recovered = HANG_436[..start].replace(" (still frozen when written)", "");
        assert!(diagnose(&recovered).is_none());
        let windows_exit = format!("{recovered}\n(exit code -805306369 (0xCFFFFFFF))");
        assert_eq!(diagnose(&windows_exit).unwrap().title, generic);
    }

    #[test]
    fn direct_arctic_and_polarium_hang_frames_are_our_bug() {
        for (package, name) in [
            ("com.arcticlauncher.client", "Arctic Client"),
            ("com.arcticlauncher.polarium", "Polarium"),
            ("example.unknown.client", "example.unknown.client"),
        ] {
            let text = HANG_436.replace("fr.zazac1.customrecipe.client", package);
            let diagnosis = diagnose(&text).unwrap();
            assert_eq!(diagnosis.title, format!("{name} froze the game"));
            assert_eq!(
                diagnosis.detail.contains("This is an Arctic bug."),
                name != package
            );
        }
    }

    #[test]
    fn real_crashes_keep_precedence_over_sampled_hangs() {
        for (failure, expected) in [
            (
                "(exit code -1073741819 (0xC0000005))",
                "Minecraft crashed in native code",
            ),
            (
                "java.lang.OutOfMemoryError: Java heap space",
                "Minecraft ran out of memory",
            ),
            (
                "InvalidMixinException: @Mixin target missing.Class was not found broken.mixins.json:BrokenMixin",
                "broken failed to change the game",
            ),
        ] {
            assert_eq!(
                diagnose(&format!("{HANG_436}\n{failure}")).unwrap().title,
                expected
            );
        }
    }

    #[test]
    fn crash_398_requires_vanilla_crash_and_failed_save_exit_code() {
        let mods = tempfile::tempdir().unwrap();
        let d =
            crate::crash_conflicts::diagnose_exit_in(VANILLA_EXIT_398, -2, mods.path()).unwrap();
        assert_eq!(d.title, SAVE_FAILED_TITLE);
        assert!(d.mods.is_empty());
        assert!(first_java_error(VANILLA_EXIT_398, None).is_none());
        assert_eq!(diagnose(VANILLA_EXIT_398).unwrap().title, SAVE_FAILED_TITLE);
        assert_eq!(
            crate::crash_conflicts::diagnose_in(VANILLA_EXIT_398, mods.path())
                .unwrap()
                .title,
            SAVE_FAILED_TITLE
        );
        let unix = VANILLA_EXIT_398.replace(
            "(exit code -2 (0xFFFFFFFE; no known NTSTATUS name))",
            "[Arctic diagnostics] process ended after 11000 ms; exit code 254 (0x000000FE)",
        );
        assert_eq!(diagnose(&unix).unwrap().title, SAVE_FAILED_TITLE);
        assert!(vanilla_crash_save_failed(&unix, 254).is_some());
        assert!(vanilla_crash_save_failed(VANILLA_EXIT_398, -1).is_none());
        assert!(
            vanilla_crash_save_failed(&VANILLA_EXIT_398.replace(".crash(", ".destroy("), -2)
                .is_none()
        );
        assert!(
            vanilla_crash_save_failed(
                &VANILLA_EXIT_398.replace("client.Minecraft.crash(", "class_310.method_1565("),
                -2,
            )
            .is_some()
        );
    }

    #[test]
    fn crash_398_prioritizes_captured_exception_and_keeps_save_evidence() {
        // The original upload had no Throwable. Supplement it with a simulated startup failure.
        let error = "java.lang.RuntimeException: Could not execute entrypoint stage 'client' due to errors, provided by 'example' at 'example.Client'!";
        let log = format!(
            "{VANILLA_EXIT_398}\n[Arctic diagnostics] vanilla crash: Initializing game\n\
             {VANILLA_CRASH_TRACE}{error}\n\
             {VANILLA_CRASH_TRACE}\tat knot//net.fabricmc.loader.impl.FabricLoaderImpl.invokeEntrypoints(FabricLoaderImpl.java:1)\n\
             {VANILLA_CRASH_TRACE}Caused by: java.lang.ClassNotFoundException: org.lwjgl.Optional\n\
             {VANILLA_CRASH_TRACE}\tat knot//example.Client.onInitializeClient(Client.java:10)\n\
             [Arctic diagnostics] vanilla crash save failed: <home>/game/crash-reports/crash.txt\n\
             [Arctic diagnostics] vanilla crash save trace java.nio.file.AccessDeniedException: <home>/game/crash-reports/crash.txt\n{}",
            "[main/INFO]: shutdown output\n".repeat(200)
        );
        let mods = tempfile::tempdir().unwrap();
        let d = crate::crash_conflicts::diagnose_exit_in(&log, -2, mods.path()).unwrap();
        assert_eq!(d.title, SAVE_FAILED_TITLE);
        assert!(d.detail.contains("A game library couldn't be loaded"));
        assert!(d.repair);
        let mixin = log.replace(
            "java.lang.ClassNotFoundException: org.lwjgl.Optional",
            "org.spongepowered.asm.mixin.injection.throwables.InjectionError: example.mixins.json from mod example",
        );
        let d = crate::crash_conflicts::diagnose_exit_in(&mixin, -2, mods.path()).unwrap();
        assert_eq!(d.title, SAVE_FAILED_TITLE);
        assert_eq!(d.mods, ["example"]);
        assert!(d.detail.contains("example failed to change the game"));
        let report = Report::build("26.1.2", "fabric", "unknown", &[&log], &[], None, None);
        assert_eq!(report.title, SAVE_FAILED_TITLE);
        assert!(report.log.contains("A game library couldn't be loaded"));
        assert!(
            report
                .log
                .starts_with(&format!("\n---- first error ----\n{error}\n"))
        );
        assert!(
            report.log.contains(
                "matched: Caused by: java.lang.ClassNotFoundException: org.lwjgl.Optional"
            )
        );
        assert!(report.log.contains("vanilla crash: Initializing game"));
        assert!(
            report
                .log
                .contains("vanilla crash trace \tat knot//example")
        );
        assert!(
            report
                .log
                .contains("save trace java.nio.file.AccessDeniedException: <home>")
        );
        assert!(report.log.len() < 48 * 1024);
    }

    const SHADERC_MISSING_515: &str = "\
java.lang.UnsatisfiedLinkError: Failed to locate library: shaderc.dll\n\
    \tat org.lwjgl.util.shaderc.Shaderc.<clinit>(Shaderc.java:22)\n\
    \tat com.mojang.blaze3d.platform.NativeLibrariesBootstrap.loadShaderc(NativeLibrariesBootstrap.java:325)";

    #[test]
    fn crash_515_disk_full_outranks_missing_shaderc_and_failed_save() {
        // The uploaded log redacts the home directory. Use a sample drive for the local log.
        let log = format!(
            "{SHADERC_MISSING_515}\n{}",
            r"[07:03:12] [main/ERROR] Could not save crash report to D:\Game\crash-reports\crash-2026-11-24_07.03.12-client.txt
    java.io.IOException: There is not enough space on the disk
[Arctic diagnostics] exit caller vanilla knot//net.minecraft.client.Minecraft.crash(Minecraft.java:1051)
[Arctic diagnostics] process ended after 8658 ms; exit code -2 (0xFFFFFFFE; no known NTSTATUS name)"
        );
        let mods = tempfile::tempdir().unwrap();
        let diagnosis = diagnose(&log).unwrap();
        assert_eq!(diagnosis.title, DISK_FULL_TITLE);
        assert!(diagnosis.detail.contains("the D: drive"));
        assert!(
            diagnosis
                .detail
                .contains("Free up some space and try again.")
        );
        assert_eq!(diagnosis.fix, None);
        assert!(!diagnosis.repair);
        assert_eq!(
            crate::crash_conflicts::diagnose_exit_in(&log, -2, mods.path()),
            Some(diagnosis.clone())
        );
        assert_eq!(
            crate::crash_conflicts::diagnose_in(&log, mods.path()),
            Some(diagnosis)
        );
        let report = Report::build(
            "26.2",
            "vanilla",
            SAVE_FAILED_TITLE,
            &[&log],
            &[],
            None,
            None,
        );
        assert_eq!(report.title, DISK_FULL_TITLE);
        assert!(
            report
                .log
                .contains("matched: java.io.IOException: There is not enough space on the disk")
        );
    }

    #[test]
    fn disk_full_matches_unix_and_java_errors_over_version_errors() {
        let version_error = "---- Minecraft Crash Report ----\n\njava.lang.NoSuchMethodError: 'void example.Mod.start()'";
        assert_eq!(
            diagnose(version_error).unwrap().title,
            "A mod is for a different version"
        );
        for error in [
            // OpenJDK on Linux writing to /dev/full.
            "Exception in thread \"main\" java.io.IOException: No space left on device\n\tat java.base/java.io.FileOutputStream.write(Native Method)",
            "[WARN] arctic session file: I/O error at /home/player/game/config/arctic-session.json.tmp: write failed (os error 28)",
            "java.io.IOException: disk full",
        ] {
            let log = format!("{version_error}\n{error}");
            let diagnosis = diagnose(&log).unwrap();
            assert_eq!(diagnosis.title, DISK_FULL_TITLE);
            assert!(diagnosis.detail.contains("the drive is out of space"));
        }
    }

    #[test]
    fn disk_full_matches_windows_os_error_and_its_drive() {
        let launcher_line = r"[WARN] arctic session file: I/O error at e:\Game\config\arctic-session.json.tmp: write failed (os error 112)";
        let report = Report::build(
            "1.8.9",
            "vanilla",
            "unknown",
            &[SHADERC_MISSING_515],
            &[launcher_line],
            None,
            None,
        );
        assert_eq!(report.title, DISK_FULL_TITLE);
        assert!(
            diagnose(launcher_line)
                .unwrap()
                .detail
                .contains("the E: drive")
        );
    }

    #[test]
    fn missing_shaderc_without_disk_full_keeps_its_diagnosis() {
        assert!(diagnose(SHADERC_MISSING_515).is_none());
        for other_error in ["os error 1120", "os error 280"] {
            assert!(diagnose(&format!("{SHADERC_MISSING_515}\n{other_error}")).is_none());
        }
    }

    #[test]
    fn crash_510_recommends_updating_fabric_loader_before_the_linkage_diagnosis() {
        let log = format!(
            "[18:14:53] [main/INFO] Loading Minecraft 1.21 with Fabric Loader 0.18.4\n{MIXINEXTRAS_CRASH_510}"
        );
        let mods = tempfile::tempdir().unwrap();
        let diagnosis = crate::crash_conflicts::diagnose_exit_in(&log, -1, mods.path()).unwrap();
        assert_eq!(diagnosis.title, "MixinExtras crashed on Fabric");
        assert!(diagnosis.detail.contains("Fabric Loader 0.18.4"));
        assert!(diagnosis.detail.contains("Try updating Fabric Loader"));
        assert_eq!(diagnosis.fix, Some(Fix::UpdateLoader));
        let (_, matched) = diagnose_match(&log, None).unwrap();
        assert!(matched.starts_with("java.lang.ClassCastException: class java.util.ArrayList"));

        let failed_save = format!(
            "{log}\n[Arctic diagnostics] exit caller vanilla net.minecraft.client.Minecraft.crash(Minecraft.java:1)\n(exit code -2)"
        );
        let diagnosis =
            crate::crash_conflicts::diagnose_exit_in(&failed_save, -2, mods.path()).unwrap();
        assert_eq!(diagnosis.title, SAVE_FAILED_TITLE);
        assert!(diagnosis.detail.contains("Fabric Loader 0.18.4"));
        assert_eq!(diagnosis.fix, Some(Fix::UpdateLoader));
        assert_eq!(diagnose_match(&failed_save, None).unwrap().1, matched);
    }

    // Trimmed from the captured startup trace. No local paths are included.
    const MIXINEXTRAS_CRASH_510: &str = "[Arctic diagnostics] vanilla crash: Initializing game
[Arctic diagnostics] vanilla crash trace \tSuppressed: java.lang.NoClassDefFoundError: Could not initialize class net.fabricmc.fabric.api.networking.v1.ServerConfigurationConnectionEvents
[Arctic diagnostics] vanilla crash trace \tCaused by: java.lang.RuntimeException: Mixin transformation of net.minecraft.server.MinecraftServer failed
[Arctic diagnostics] vanilla crash trace \t\tat net.fabricmc.loader.impl.launch.knot.KnotClassDelegate.getPostMixinClassByteArray$arctic(KnotClassDelegate.java:440)
[Arctic diagnostics] vanilla crash trace \tCaused by: java.lang.ClassCastException: class java.util.ArrayList cannot be cast to class org.objectweb.asm.tree.AnnotationNode (java.util.ArrayList is in module java.base of loader 'bootstrap'; org.objectweb.asm.tree.AnnotationNode is in unnamed module of loader 'app')
[Arctic diagnostics] vanilla crash trace \t\tat knot//com.llamalad7.mixinextras.wrapper.factory.FactoryRedirectWrapperMixinTransformer.transform(FactoryRedirectWrapperMixinTransformer.java:18)
[Arctic diagnostics] vanilla crash trace \t\tat knot//com.llamalad7.mixinextras.transformer.MixinTransformerExtension.preApply(MixinTransformerExtension.java:40)";

    #[test]
    fn mixinextras_cast_accepts_a_plain_fabric_stack_on_another_game_version() {
        let trace = MIXINEXTRAS_CRASH_510
            .replace(
                "net.minecraft.server.MinecraftServer",
                "net.minecraft.client.gui.MapRenderer",
            )
            .lines()
            .filter_map(|line| line.strip_prefix(VANILLA_CRASH_TRACE))
            .filter(|line| !line.contains("FactoryRedirectWrapperMixinTransformer"))
            .collect::<Vec<_>>()
            .join("\n");
        let log = format!("[main/INFO]: Loading Minecraft 26.2 with Fabric Loader 0.19.4\n{trace}");
        let diagnosis = diagnose(&log).unwrap();
        assert!(diagnosis.detail.contains("Fabric Loader 0.19.4"));
        assert_eq!(diagnosis.fix, Some(Fix::UpdateLoader));
    }

    #[test]
    fn mixinextras_cast_requires_fabric_startup_evidence() {
        for startup in [
            "",
            "Loading Minecraft 1.21 with Quilt Loader 0.28.1",
            "ModLauncher running",
        ] {
            let log = format!("{startup}\n{MIXINEXTRAS_CRASH_510}");
            assert_ne!(diagnose(&log).unwrap().fix, Some(Fix::UpdateLoader));
        }
    }

    #[test]
    fn mixinextras_cast_requires_the_cast_and_a_frame_in_the_same_stack() {
        let wrong_cast =
            MIXINEXTRAS_CRASH_510.replace("asm.tree.AnnotationNode", "asm.tree.ClassNode");
        let unrelated_frames =
            MIXINEXTRAS_CRASH_510.replace("com.llamalad7.mixinextras", "example.mod");
        let split_stack = MIXINEXTRAS_CRASH_510.replace(
            "[Arctic diagnostics] vanilla crash trace \t\tat knot//com.llamalad7.mixinextras.wrapper",
            "[Arctic diagnostics] vanilla crash trace \tCaused by: java.lang.IllegalStateException\n[Arctic diagnostics] vanilla crash trace \t\tat knot//com.llamalad7.mixinextras.wrapper",
        );
        for trace in [wrong_cast, unrelated_frames, split_stack] {
            let log = format!("Loading Minecraft 1.21 with Fabric Loader 0.18.4\n{trace}");
            let diagnosis = diagnose(&log).unwrap();
            assert_eq!(diagnosis.title, "A mod is for a different version");
            assert_eq!(diagnosis.fix, None);
        }
    }

    #[test]
    fn crash_380_prefers_the_runtime_dll_over_the_debug_screen_error() {
        let text = include_str!("../tests/fixtures/crash-380-runtime-dll.log");
        let (diagnosis, matched) = diagnose_match(text, None).unwrap();
        assert_eq!(diagnosis.title, "The Java runtime is broken");
        assert!(matched.contains("management.dll: The specified procedure could not be found"));
        assert!(diagnosis.mods.is_empty());
        assert!(!diagnosis.repair);
        let diagnosis = crate::crash_conflicts::refine(None, text, &[]).unwrap();
        assert_eq!(diagnosis.title, "The Java runtime is broken");
        let report = Report::build(
            "26.2",
            "Fabric",
            "A mod is for a different version",
            &[],
            &[],
            Some(text),
            None,
        );
        assert_eq!(report.title, "The Java runtime is broken");
    }

    #[test]
    fn crash_404_diagnoses_java_startup_working_directory_failures() {
        let text = include_str!("../tests/fixtures/crash-404-jvm-workdir.log");
        let mods = tempfile::tempdir().unwrap();
        let title = "Java couldn't open the game folder";
        for error in [
            "java.lang.InternalError: platform encoding not initialized",
            "java.lang.InternalError: null property: user.dir",
            "Error: Properties init: Could not determine current working directory",
        ] {
            let text = text.replace(
                "java.lang.InternalError: platform encoding not initialized",
                error,
            );
            let d = crate::crash_conflicts::diagnose_exit_in(&text, 1, mods.path()).unwrap();
            assert_eq!(d.title, title);
            assert!(d.detail.contains("/run/user/<uid>/doc/"));
            assert!(d.detail.contains("Settings → Storage"));
            assert!(d.mods.is_empty());
            assert!(!d.repair);
            let report = Report::build("1.21.1", "NeoForge", "", &[&text], &[], None, None);
            assert_eq!(report.title, title);
            assert!(report.log.contains(&format!("matched: {error}")));
        }
        assert!(
            diagnose("[Arctic diagnostics] cwd=/tmp/platform encoding not initialized").is_none()
        );
    }

    #[test]
    fn mixed_java_builds_are_a_damaged_runtime_that_arctic_reinstalls() {
        let log = include_str!("../tests/fixtures/crash-919-mixed-runtime.log");
        let (d, matched) = runtime_diagnosis(log).expect("diagnosis");
        assert_eq!(d.title, RUNTIME_MIXED_TITLE);
        assert!(
            matched.contains("is annotated with @IntrinsicCandidate"),
            "{matched}"
        );
        for line in [
            "Exception in thread \"main\" java.lang.UnsatisfiedLinkError: 'java.lang.Object java.lang.ref.Reference.get0()'",
            "java.lang.UnsatisfiedLinkError: 'void jdk.internal.misc.Unsafe.registerNatives()'",
            "OpenJDK 64-Bit Server VM warning: Intrinsic method java.lang.Object.hashCode is annotated with @IntrinsicCandidate, but no compiler intrinsic is defined for the method",
        ] {
            assert!(runtime_mixed_error(line), "{line}");
            // Only a runtime known to be Arctic's own is one it could reinstall.
            assert!(runtime_diagnosis(line).is_none(), "{line}");
            let managed = format!("[Arctic diagnostics] runtime release: managed=true; x\n{line}");
            assert_eq!(
                runtime_diagnosis(&managed).unwrap().0.title,
                RUNTIME_MIXED_TITLE
            );
            assert_eq!(diagnose(&managed).unwrap().title, RUNTIME_MIXED_TITLE);
        }
        // Not a managed runtime: nothing Arctic could reinstall.
        let own = log.replace("managed=true", "managed=false");
        assert!(runtime_diagnosis(&own).is_none());
    }

    #[test]
    fn unrelated_unsatisfied_link_errors_are_not_a_damaged_runtime() {
        for line in [
            "java.lang.UnsatisfiedLinkError: 'long org.lwjgl.system.JNI.callPPP(long, long)'",
            "java.lang.UnsatisfiedLinkError: Failed to locate library: lwjgl_shaderc.dll",
            "java.lang.UnsatisfiedLinkError: 'void com.example.mod.Native.init()'",
            "java.lang.UnsatisfiedLinkError: no sodium in java.library.path",
            "WARN: some method is annotated with @Intrinsic",
        ] {
            assert!(!runtime_mixed_error(line), "{line}");
            assert!(runtime_diagnosis(line).is_none(), "{line}");
        }
    }

    #[test]
    fn reports_name_the_java_executable_and_build_but_not_the_token() {
        let log = include_str!("../tests/fixtures/crash-919-mixed-runtime.log");
        let secret = "--accessToken eyJhbGciOiJIUzI1NiJ9.secret";
        let lines: Vec<&str> = log.lines().chain([secret]).collect();
        let report = Report::build("26.4", "fabric", "", &lines, &[], None, None);
        assert!(report.log.contains("---- Java runtime ----"));
        assert!(
            report
                .log
                .contains("source JAVA_RUNTIME_VERSION=25.0.2+10-LTS")
        );
        assert!(report.log.contains("Arctic Client.exe"));
        let section = report.log.split("---- Java runtime ----").nth(1).unwrap();
        assert!(!section.lines().take(3).any(|l| l.contains("secret")));
    }

    #[test]
    fn runtime_native_errors_require_a_managed_library_path() {
        for line in [
            r"C:\Arctic Data\runtimes\java-runtime-epsilon\bin\server\jvm.dll: Can't find dependent libraries",
            r"C:\Arctic Data\runtimes\java-runtime-epsilon\bin\management.dll: The specified procedure could not be found",
            "java.lang.UnsatisfiedLinkError: /home/user/Arctic Data/runtimes/java-runtime-epsilon/lib/libmanagement.so: undefined symbol",
        ] {
            assert!(runtime_native_error(line).is_some(), "{line}");
        }
        for line in [
            r"java.lang.UnsatisfiedLinkError: C:\Windows\System32\ucrtbase.dll: The specified procedure could not be found",
            "java.lang.UnsatisfiedLinkError: /usr/lib/jvm/java-25/lib/libmanagement.so: undefined symbol",
            "java.lang.UnsatisfiedLinkError: /home/user/runtimes/java-runtime-epsilon/lib/library.jar",
        ] {
            assert!(runtime_native_error(line).is_none(), "{line}");
        }
    }

    #[test]
    fn first_error_prefers_crash_report_over_pack_metadata_warnings() {
        let log = include_str!("../tests/fixtures/crash-325-pack-warning.log");
        let report = include_str!("../tests/fixtures/crash-330-main-exception.log");
        let expected = "Caused by: java.lang.RuntimeException: underlying failure";
        assert_eq!(first_java_error(log, Some(report)), Some(expected));
        let uploaded = Report::build("1.21", "fabric", "unknown", &[log], &[], Some(report), None);
        assert!(
            uploaded
                .log
                .starts_with(&format!("\n---- first error ----\n{expected}\n"))
        );
        assert!(uploaded.log.contains("pack.mcmeta"));
        assert_eq!(
            first_java_error(
                &format!(
                    "{log}\n[Render thread/ERROR] Uncaught exception\njava.lang.IllegalStateException: Failed to initialize renderer\n\tat example.Game.render(Game.java:42)"
                ),
                None
            ),
            Some("java.lang.IllegalStateException: Failed to initialize renderer")
        );
        let earlier = format!(
            "[main/ERROR] java.lang.RuntimeException: handled\n\tat example.Optional.load(Optional.java:1)\n{log}"
        );
        assert_eq!(first_java_error(&earlier, Some(report)), Some(expected));
        assert_eq!(
            first_java_error("java.lang.Exception: no stack", None),
            None
        );
        assert_eq!(
            first_java_error(
                "java.lang.Error: fatal\n\tat example.Game.run(Game.java:1)",
                None
            ),
            Some("java.lang.Error: fatal")
        );
        assert_eq!(first_java_error(log, None), None);
        assert_eq!(
            first_java_error(
                log,
                Some("---- Minecraft Crash Report ----\nDescription: Unknown")
            ),
            None
        );
    }

    #[test]
    fn first_error_prefers_intel_vulkan_crash_over_public_keys_noise() {
        let log = "[19:10:32] [Render thread/ERROR]: Failed to request https://api.minecraftservices.com/publickeys
com.mojang.authlib.exceptions.MinecraftClientException: Failed to read from https://api.minecraftservices.com/publickeys due to Read timed out
    at knot//com.mojang.authlib.yggdrasil.YggdrasilServicesKeyInfo.fetch(YggdrasilServicesKeyInfo.java:114)
Caused by: java.net.SocketTimeoutException: Read timed out
    at java.base/sun.nio.ch.NioSocketImpl.timedRead(NioSocketImpl.java:278)";
        assert!(first_java_error(log, None).is_none());
        let (_, clipped) = log.split_once('\n').unwrap();
        assert!(first_java_error(clipped, None).is_none());
        assert!(first_exceptions(log).is_empty());

        let hs_err = "# A fatal error has been detected by the Java Runtime Environment:
#
#  EXCEPTION_ACCESS_VIOLATION (0xc0000005) at pc=0x00007ffb86ea5e87, pid=13344, tid=17184
#
# Problematic frame:
# C  [igvk64.dll+0x2a5e87]
#
Native frames: (J=compiled Java code, j=interpreted, Vv=VM code, C=native code)
C  [igvk64.dll+0x2a5e87]
j  org.lwjgl.vulkan.VK10.nvkCmdDrawIndexed(JIIIII)V+0
J  7821 c2 net.vulkanmod.vulkan.Renderer.drawIndexed(I)V (74 bytes) @ 0x000001f9367b28c0
";
        let fatal = hs_err.lines().nth(2).unwrap();
        let earlier_error = "[Render thread/ERROR]: An optional renderer failed\njava.lang.IllegalStateException: renderer failed\n    at example.Renderer.init(Renderer.java:42)";
        for (lines, attachment) in [
            ([log, earlier_error, fatal], Some(hs_err)),
            ([log, earlier_error, hs_err], None),
        ] {
            let report = Report::build(
                "1.21.11",
                "fabric",
                "unknown",
                &lines,
                &[],
                attachment,
                None,
            );
            assert!(report.log.starts_with(
                "\n---- first error ----\n#  EXCEPTION_ACCESS_VIOLATION (0xc0000005) in igvk64.dll\nJava frame: net.vulkanmod.vulkan.Renderer.drawIndexed\n"
            ));
        }
        assert_eq!(
            native_first_error("# Problematic frame:\n# C  [igvk64.dll+0x2a5e87]").as_deref(),
            Some("Error: Native crash in igvk64.dll")
        );
        assert_eq!(
            native_first_error(fatal).as_deref(),
            Some("#  EXCEPTION_ACCESS_VIOLATION (0xc0000005)")
        );
    }

    #[test]
    fn server_watchdog_outranks_recipe_and_offline_account_noise() {
        let recipe = "[Server thread/ERROR]: Parsing error loading recipe example:broken\n\
            com.google.gson.JsonSyntaxException: Unknown item 'example:removed'\n\
            \tat net.minecraft.world.item.crafting.RecipeManager.apply(RecipeManager.java:50)";
        let auth = "[Worker-Main-3/ERROR]: Failed to fetch player attributes\n\
            com.mojang.authlib.exceptions.MinecraftClientHttpException: Status: 401\n\
            \tat com.mojang.authlib.minecraft.UserApiService.fetchProperties(UserApiService.java:42)\n\
            response: status=401, path=/player/attributes, error=Unauthorized";
        let watchdog = "[Server Watchdog/ERROR]: A single server tick has taken 44448, more than 40000 milliseconds";
        let exit = "(exit code -805306369 (0xCFFFFFFF))";
        let log = format!("{recipe}\n{auth}\n{watchdog}");
        assert_eq!(first_java_error(&log, None), None);
        assert!(first_exceptions(&log).is_empty());
        assert!(diagnose(&log).is_none());
        let report = Report::build(
            "1.20.1",
            "Fabric",
            "unknown",
            &[&log, exit],
            &[],
            None,
            None,
        );
        assert_eq!(report.title, "Minecraft's integrated server stalled");
        assert!(
            report
                .log
                .contains(&format!("---- first error ----\n{watchdog}"))
        );
        assert!(report.log.contains("Unknown item 'example:removed'"));
        assert!(report.log.contains("/player/attributes"));
        let other_error = "[Server thread/ERROR]: Failed to save world\n\
            java.lang.IllegalStateException: unrelated failure\n\
            \tat example.Game.save(Game.java:12)";
        assert_eq!(
            first_java_error(&format!("{recipe}\n{auth}\n{other_error}"), None),
            Some("java.lang.IllegalStateException: unrelated failure")
        );
    }

    #[test]
    fn fatal_and_nested_recipe_exceptions_are_reported() {
        let parse_error = "com.google.gson.JsonSyntaxException: Unknown item 'example:removed'";
        let reload_error = "java.lang.IllegalStateException: reload failed";
        let stack = "    at example.Game.reload(Game.java:12)";
        for (header, error, expected) in [
            (
                "[Server thread/FATAL]: Parsing error loading recipe example:broken",
                format!("{parse_error}\n{stack}"),
                parse_error,
            ),
            (
                "[Server thread/ERROR]: Parsing error loading recipe example:broken",
                format!("{reload_error}\n{stack}\nCaused by: {parse_error}\n{stack}"),
                reload_error,
            ),
            (
                "[Server thread/ERROR]: Reload failed: Parsing error loading recipe example:broken",
                format!("{reload_error}\n{stack}\nCaused by: {parse_error}\n{stack}"),
                reload_error,
            ),
        ] {
            let log = format!("{header}\n{error}");
            assert_eq!(first_java_error(&log, None), Some(expected));
            assert!(first_exceptions(&log).contains(expected));
        }
    }

    #[test]
    fn report_925_prefers_the_server_watchdog_over_handled_errors() {
        let bundle = include_str!("../tests/fixtures/crash-925-server-stall.log");
        let (records, _) = bundle
            .split_once("---- first exceptions ----\n")
            .unwrap()
            .1
            .split_once("[08:48:09]")
            .unwrap();
        assert_eq!(first_java_error(records, None), None);
        assert!(first_exceptions(records).is_empty());

        let report = Report::build(
            "1.20.1",
            "Fabric",
            "Game exited with code -805306369 (0xCFFFFFFF)",
            &bundle.lines().collect::<Vec<_>>(),
            &[],
            None,
            None,
        );
        assert_eq!(report.title, SERVER_STALL_TITLE);
        let first = report.log.split_once(FIRST_ERROR_HEADER).unwrap().1;
        assert_eq!(
            first.trim_start().lines().next(),
            Some(
                "[08:50:30] [ModernFix integrated server watchdog/ERROR]: A single server tick has taken 44448, more than 40000 milliseconds"
            )
        );
        assert!(!first.contains(FIRST_ERROR_HEADER));
        let body = first.split("\n---- ").next().unwrap();
        assert!(!body.contains("Status: 401"));
        assert!(!body.contains("Unknown item"));
        assert!(report.log.contains("Status: 401"));
        assert!(report.log.contains("Unknown item"));
    }

    #[test]
    fn server_snapshot_overrides_generic_hang_without_a_render_freeze() {
        let text = "---- logs/arctic-freezes/freeze-now-server.txt ----\n\
            Arctic: server tick stall for 11.0s\n\
            duration: 11.00s (still frozen when written)\n\
            server evidence: server tick exceeded 10 seconds";
        assert_eq!(
            diagnose(text).unwrap().title,
            "Minecraft's integrated server stalled"
        );
        let recovered = text.replace(" (still frozen when written)", "");
        assert!(diagnose(&recovered).is_none());
        let exit = "(exit code -805306369 (0xCFFFFFFF))";
        assert!(!freeze_evidence(&format!("{recovered}\n{exit}")));
        let render = "---- logs/arctic-freezes/freeze-render.txt ----\n\
            duration: 13.00s (still frozen when written)";
        for server in [text, &recovered] {
            let mixed = format!("{render}\n{server}\n{exit}");
            assert!(latest_freeze_snapshot(&mixed).starts_with("freeze-render.txt"));
            assert_ne!(diagnose(&mixed).unwrap().title, SERVER_STALL_TITLE);
        }
    }

    #[test]
    fn report_recovers_server_watchdog_evidence_after_a_completed_capture() {
        let watchdog = "[Server Watchdog/ERROR]: A single server tick took 60.00 seconds";
        let server = "---- logs/arctic-freezes/freeze-old-server.txt ----\n\
            duration: 0.00s\nserver evidence: server fell behind\njvm stall: earlier pause";
        let exit = "(exit code -805306369 (0xCFFFFFFF))";
        let title = |lines: &[&str]| Report::build("1.20.1", "Fabric", "", lines, &[], None, None);
        let report = title(&[watchdog, server, exit]);
        assert_eq!(report.title, SERVER_STALL_TITLE);
        assert!(
            report
                .log
                .contains(&format!("{FIRST_ERROR_HEADER}\n{watchdog}"))
        );

        let render = "---- logs/arctic-freezes/freeze-render.txt ----\n\
            duration: 13.00s (still frozen when written)";
        assert_ne!(
            title(&[watchdog, server, render, exit]).title,
            SERVER_STALL_TITLE
        );
    }

    #[test]
    fn render_watchdog_report_keeps_both_snapshots_and_the_current_java_error() {
        let old_summary = "---- first error ----\njava.lang.IllegalStateException: previous failure\n\
            \tat example.Game.old(Game.java:1)\n---- game log ----";
        let error = "java.lang.IllegalStateException: current failure";
        let details = "Additional exception details\n".repeat(300);
        let record = format!(
            "[Server thread/ERROR]: Exception while ticking\n{error}\n\
            \tat example.Game.run(Game.java:2)\n{details}"
        );
        let stacks = "    at example.Game.waitForTick(Game.java:3)\n".repeat(60);
        let server = format!(
            "---- logs/arctic-freezes/freeze-old-server.txt ----\nduration: 0.00s\n\
            server evidence: server fell behind\n{stacks}server stack end"
        );
        let render = format!(
            "---- logs/arctic-freezes/freeze-render.txt ----\n\
            duration: 13.00s (still frozen when written)\n{stacks}render stack end"
        );
        assert_eq!(first_exceptions(&record).len(), FIRST_EXCEPTIONS_BYTES);
        let report = Report::build(
            "1.20.1",
            "Fabric",
            "",
            &[old_summary, &record, &server, &render],
            &[],
            None,
            None,
        );
        assert!(
            report
                .log
                .contains(&format!("{FIRST_ERROR_HEADER}\n{error}"))
        );
        assert!(report.log.contains("---- previous report summary ----"));
        for evidence in [
            "---- logs/arctic-freezes/freeze-old-server.txt ----",
            "server stack end",
            "---- logs/arctic-freezes/freeze-render.txt ----",
            "render stack end",
        ] {
            assert!(report.log.contains(evidence), "missing {evidence}");
        }
        assert!(report.log.len() <= REPORT_BYTES);
    }

    #[test]
    fn importing_a_report_twice_ignores_its_preserved_summary() {
        let stale = "java.io.IOException: No space left on device";
        let original = format!(
            "{FIRST_ERROR_HEADER}\n{stale}\n    at example.Game.old(Game.java:1)\n\n{DIAGNOSIS_HEADER}\n{DISK_FULL_TITLE}\nmatched: {stale}\n\n---- memory ----\n8192 MB total, 4096 MB free\n\nGame stopped"
        );
        let mut bundle = original;
        for _ in 0..2 {
            let report = Report::build("1.20.1", "Fabric", "", &[&bundle], &[], None, None);
            assert!(!report.log.contains(FIRST_ERROR_HEADER));
            assert_ne!(report.title, DISK_FULL_TITLE);
            assert!(
                report
                    .log
                    .contains(&format!("{PREVIOUS_SUMMARY_HEADER}\n{stale}"))
            );
            bundle = report.log;
        }
    }

    #[test]
    fn latest_log_header_keeps_clipped_stack_filtering() {
        let auth = "com.mojang.authlib.exceptions.InvalidCredentialsException: Status: 401\n    at com.mojang.authlib.yggdrasil.YggdrasilUserApiService.fetchProperties(Service.java:1)";
        let recipe = "com.google.gson.JsonSyntaxException: Unknown item 'example:missing'\n    at net.minecraft.world.item.crafting.RecipeManager.apply(RecipeManager.java:1)";
        let fatal = "java.lang.IllegalStateException: mod initialization failed";
        for clipped in [auth, recipe] {
            let tail = format!("[main/INFO] Starting\n---- logs/latest.log ----\n{clipped}");
            assert_eq!(first_java_error(&tail, None), None);
            let log = format!(
                "{tail}\n[main/FATAL] Game crashed\n{fatal}\n    at example.Game.run(Game.java:1)"
            );
            assert_eq!(first_java_error(&log, None), Some(fatal));
        }
        let wrapped = format!(
            "---- logs/latest.log ----\n[main/FATAL] Game crashed\n{fatal}\n    at example.Game.run(Game.java:1)\nCaused by: {auth}"
        );
        assert_eq!(first_java_error(&wrapped, None), Some(fatal));
    }

    const REPORT_1105: &str = include_str!("../tests/fixtures/crash-1105-sdl-native-exit.log");
    const FAULT_1105: &str = "[Arctic diagnostics] native fault: module=atio6axx.dll; version=31.0.12031.1004; exception=0xc0000005; offset=0x00000000009f1e2a";

    const FRIENDS_1205: &str = "[stdout]   <log4j:Event logger=\"Arctic\" timestamp=\"1798130766095\" level=\"INFO\" thread=\"arctic-social\">\n[stdout]     <log4j:Message><![CDATA[Arctic friends: java.net.SocketTimeoutException: Connect timed out]]></log4j:Message>\n[stdout]   </log4j:Event>";

    #[test]
    fn friends_timeout_is_not_the_first_error_1205() {
        let log = format!("{FRIENDS_1205}\n{FRIENDS_1205}");
        assert_eq!(first_java_error(&log, None), None);
        let lines: Vec<&str> = [
            "──── Launching test-instance (26.4) as brksfrb ────",
            "[22:08:44] [main/INFO] Loading Minecraft 26.4 with Fabric Loader 0.20.1",
        ]
        .into_iter()
        .chain(FRIENDS_1205.lines())
        .chain(FRIENDS_1205.lines())
        .collect();
        let report = Report::build(
            "26.4",
            "Fabric",
            "Game exited with code 1 (0x00000001)",
            &lines,
            &[],
            None,
            None,
        );
        let first = report.log.split_once(FIRST_ERROR_HEADER).unwrap().1;
        let first = first.trim_start().lines().next().unwrap();
        assert_eq!(first, "Game exited with code 1 (0x00000001)");
        assert!(!first.contains("Arctic friends"));
    }

    #[test]
    fn info_events_are_skipped_but_warn_and_error_events_stay_eligible() {
        let body = "    <log4j:Message><![CDATA[boom]]></log4j:Message>\n    java.lang.IllegalStateException: boom\n\tat example.Game.run(Game.java:1)\n";
        let event = |level: &str| {
            format!(
                "  <log4j:Event logger=\"x\" timestamp=\"1\" level=\"{level}\" thread=\"main\">\n{body}  </log4j:Event>\n"
            )
        };
        for quiet in ["INFO", "DEBUG"] {
            assert_eq!(first_java_error(&event(quiet), None), None, "{quiet}");
        }
        for loud in ["WARN", "ERROR", "FATAL"] {
            let text = event(loud);
            assert!(first_java_error(&text, None).is_some(), "{loud}");
        }
    }

    #[test]
    fn authlib_401_variants_are_never_the_first_error() {
        let frames = "\tat com.mojang.authlib.yggdrasil.YggdrasilUserApiService.fetchProperties(YggdrasilUserApiService.java:62)";
        let attributes = "Caused by: com.mojang.authlib.exceptions.MinecraftClientHttpException[status=401, path=/player/attributes]";
        let mut bad = Vec::new();
        for header in [
            "[12:00:01] [Worker-Main-1/ERROR] (Minecraft) Failed to fetch user properties",
            "[12:00:01] [Worker-Main-1/ERROR]: Failed to fetch user properties",
            "[12:00:01] [Worker-Main-1/ERROR] [net.minecraft.client.Minecraft/]: Failed to fetch user properties",
            "[12:00:01] [Render thread/ERROR] (Minecraft) Failed to verify authentication",
            "[12:00:01] [Render thread/ERROR]: Failed to verify authentication",
            "[12:00:01] [Netty Client IO #0/ERROR] (Minecraft) Failed to fetch user properties",
            "[12:00:01] [Thread-7/ERROR] (Minecraft) Failed to fetch user properties",
            "[12:00:01] [pool-4-thread-1/ERROR] (Minecraft) Failed to fetch player attributes",
            "[12:00:01] [Worker-Main-1/WARN] (Minecraft) Failed to fetch user properties",
        ] {
            for first in [
                "com.mojang.authlib.exceptions.InvalidCredentialsException: Status: 401",
                "com.mojang.authlib.exceptions.MinecraftClientHttpException: Status: 401",
                "com.mojang.authlib.exceptions.MinecraftClientHttpException[status=401, path=/player/attributes]",
            ] {
                for cause in [
                    attributes,
                    "Caused by: com.mojang.authlib.exceptions.MinecraftClientHttpException: Status: 401 (https://api.minecraftservices.com/player/attributes)",
                ] {
                    let log = format!(
                        "[12:00:00] [main/INFO]: Created window using SDL video driver\n{header}\n{first}\n{frames}\n{cause}\n\tat com.mojang.authlib.minecraft.client.MinecraftClient.readInputStream(MinecraftClient.java:1)\n[12:00:02] [main/INFO]: next"
                    );
                    if first_java_error(&log, None).is_some() || !first_exceptions(&log).is_empty()
                    {
                        bad.push(format!("{header} | {first} | {cause}"));
                    }
                }
            }
        }
        assert!(bad.is_empty(), "{}", bad.join("\n"));
    }

    #[test]
    fn genuine_auth_failures_are_still_reported() {
        let real = "[12:00:01] [Render thread/FATAL] (Minecraft) Failed to verify authentication\n\
            com.mojang.authlib.exceptions.AuthenticationUnavailableException: Cannot contact authentication server\n\
            \tat net.minecraft.client.Minecraft.<init>(Minecraft.java:1)";
        assert_eq!(
            first_java_error(real, None),
            Some(
                "com.mojang.authlib.exceptions.AuthenticationUnavailableException: Cannot contact authentication server"
            )
        );
        // A 401 from a different endpoint on the main thread stops the launch.
        let session = "[12:00:01] [main/ERROR] (Minecraft) Failed to refresh session\n\
            com.mojang.authlib.exceptions.InvalidCredentialsException: Status: 401\n\
            \tat com.mojang.authlib.yggdrasil.YggdrasilAuthenticationService.refresh(Service.java:1)\n\
            Caused by: java.io.IOException: Status: 401 (https://sessionserver.mojang.com/session/minecraft/join)";
        assert_eq!(
            first_java_error(session, None),
            Some("com.mojang.authlib.exceptions.InvalidCredentialsException: Status: 401")
        );
        assert!(first_exceptions(session).contains("sessionserver.mojang.com"));
        // A fatal-level record is kept even with the attributes URL in its cause chain.
        let fatal = "[12:00:01] [Render thread/FATAL] (Minecraft) Game crashed\n\
            java.lang.IllegalStateException: boom\n\tat example.Game.run(Game.java:1)\n\
            Caused by: com.mojang.authlib.exceptions.MinecraftClientHttpException: Status: 401 (/player/attributes)";
        assert_eq!(
            first_java_error(fatal, None),
            Some("java.lang.IllegalStateException: boom")
        );
    }

    #[test]
    fn report_1105_skips_authlib_and_diagnoses_a_startup_driver_failure() {
        assert!(first_java_error(REPORT_1105, None).is_none());
        assert!(first_exceptions(REPORT_1105).is_empty());
        let d = diagnose(REPORT_1105).unwrap();
        assert_eq!(d.title, STARTUP_NATIVE_TITLE);
        assert!(d.detail.contains("Vega 8"));
        assert!(d.detail.contains("3-14-2023") || d.detail.contains("2023"));
        assert!(d.detail.contains("Update your graphics driver"));
        assert!(d.detail.contains("previous start ended the same way"));
        let report = Report::build("26.3", "Fabric", "unknown", &[REPORT_1105], &[], None, None);
        assert_eq!(report.title, STARTUP_NATIVE_TITLE);
        assert!(
            !report
                .log
                .contains("---- first error ----\ncom.mojang.authlib")
        );
        assert!(
            !report
                .log
                .contains("---- first error ----\nCaused by: com.mojang.authlib")
        );
    }

    #[test]
    fn a_faulting_module_after_exit_minus_one_is_a_driver_diagnosis_and_wins() {
        let text = format!("{REPORT_1105}\n{FAULT_1105}");
        let d = diagnose(&text).unwrap();
        assert_eq!(d.title, "Minecraft crashed in native code (atio6axx.dll)");
        assert!(d.detail.contains("graphics driver"));
        let report = Report::build("26.3", "Fabric", "unknown", &[&text], &[], None, None);
        assert!(report.title.contains("atio6axx.dll"));
        for module in [
            "atig6pxx.dll",
            "amdvlk64.dll",
            "amdxc64.dll",
            "nvoglv64.dll",
            "ig9icd64.dll",
        ] {
            let text = text.replace("atio6axx.dll", module);
            assert!(
                diagnose(&text).unwrap().detail.contains("graphics driver"),
                "{module}"
            );
        }
        // No evidence line, or one that found nothing, never produces a native-module diagnosis.
        let none = format!(
            "{REPORT_1105}\n[Arctic diagnostics] native fault: no matching Application Error 1000 or WER report captured; cause unknown"
        );
        assert_eq!(diagnose(&none).unwrap().title, STARTUP_NATIVE_TITLE);
        // Without the faulting module, exit -1 is not a native-code diagnosis by itself.
        assert!(native_diagnosis(REPORT_1105).is_none());
        assert!(native_diagnosis("exit code 1 (0x00000001)\n[Arctic diagnostics] native fault: module=a.dll; version=1; exception=1; offset=1").is_none());
    }

    #[test]
    fn old_only_adapter_gets_a_driver_hint() {
        let log = |adapters: &str| {
            format!(
                "exit code -1073740791 (0xC0000409)\n[Arctic diagnostics] runtime: java=21; display adapters=2 [{adapters}]"
            )
        };
        let detail = |adapters: &str| native_diagnosis(&log(adapters)).unwrap().0.detail;
        let old = "Intel(R) HD Graphics 620 (driver 20.19.15.4835, 08-04-2017)";
        assert!(detail(old).contains("is very old (from 2017-08-04)"));
        assert!(
            detail(&format!(
                "Microsoft Basic Display Adapter (driver 10.0, 06-21-2006), {old}"
            ))
            .contains("very old")
        );
        // A recent driver, a second real adapter, or a missing date: no hint.
        let recent = chrono::Utc::now().format("%m-%d-%Y");
        assert!(
            !detail(&format!(
                "NVIDIA GeForce RTX 3060 (driver 31.0.15.5222, {recent})"
            ))
            .contains("very old")
        );
        assert!(
            !detail(&format!(
                "{old}, NVIDIA GeForce RTX 3060 (driver 31.0.15.5222, {recent})"
            ))
            .contains("very old")
        );
        assert!(!detail("Intel(R) HD Graphics 620 (driver 20.19.15.4835)").contains("very old"));
        assert!(
            !detail("Microsoft Basic Display Adapter (driver 10.0, 06-21-2006)")
                .contains("very old")
        );
        assert!(
            !native_diagnosis("exit code -1073740791 (0xC0000409)")
                .unwrap()
                .0
                .detail
                .contains("very old")
        );
        assert!(!detail(old).contains('\u{2014}'));
    }

    #[test]
    fn startup_native_rule_needs_all_of_its_evidence() {
        assert!(startup_native_exit_diagnosis(REPORT_1105).is_some());
        // Normal exits and the shutdown hook having run.
        let ok = REPORT_1105.replace(
            "exit code -1 (0xFFFFFFFF; no known NTSTATUS name)",
            "exit code 0 (0x00000000)",
        );
        assert!(startup_native_exit_diagnosis(&ok).is_none());
        let hooked = REPORT_1105.replace("shutdown hook: did not run", "shutdown hook: ran;");
        assert!(startup_native_exit_diagnosis(&hooked).is_none());
        // Crash reports, hs_err and Minecraft's own crash capture.
        for marker in [
            "---- Minecraft Crash Report ----",
            "---- crash report ----\n",
            "A fatal error has been detected by the Java Runtime Environment",
            "[Arctic diagnostics] vanilla crash",
        ] {
            assert!(startup_native_exit_diagnosis(&format!("{REPORT_1105}\n{marker}")).is_none());
        }
        // Exit codes that are not a native death, an exit caller, and non-Windows.
        for code in ["137", "1", "255"] {
            let other = REPORT_1105.replace(
                "exit code -1 (0xFFFFFFFF; no known NTSTATUS name)",
                &format!("exit code {code} (0x{code})"),
            );
            assert!(startup_native_exit_diagnosis(&other).is_none(), "{code}");
        }
        let nt = REPORT_1105.replace(
            "exit code -1 (0xFFFFFFFF; no known NTSTATUS name)",
            "exit code -1073741819 (0xC0000005)",
        );
        assert!(startup_native_exit_diagnosis(&nt).is_some());
        let caller = format!(
            "{REPORT_1105}\n[Arctic diagnostics] exit caller com.example.Mod.quit(Mod.java:9)"
        );
        assert!(startup_native_exit_diagnosis(&caller).is_none());
        assert!(startup_native_exit_diagnosis_on(REPORT_1105, false).is_none());
        assert!(startup_native_exit_diagnosis_on(REPORT_1105, true).is_some());
        // Generic "Loaded "/"Done (" lines do not suppress a startup death; world-load lines do.
        for generic in [
            "[11:02:44] [main/INFO]: Loaded 12 mods",
            "[11:02:44] [main/INFO]: Done (3 files)",
        ] {
            let t = REPORT_1105.replace(
                "[Arctic diagnostics] process ended",
                &format!("{generic}\n[Arctic diagnostics] process ended"),
            );
            assert!(startup_native_exit_diagnosis(&t).is_some(), "{generic}");
        }
        for world in [
            "[11:02:44] [Server thread/INFO]: Loaded 1200 recipes",
            "[11:02:44] [Server thread/INFO]: Done (4.1s)! For help, type \"help\"",
        ] {
            let t = REPORT_1105.replace(
                "[Arctic diagnostics] process ended",
                &format!("{world}\n[Arctic diagnostics] process ended"),
            );
            assert!(startup_native_exit_diagnosis(&t).is_none(), "{world}");
        }
        // A window line must exist.
        let no_window = REPORT_1105.replace("Created window using SDL video driver", "Created");
        assert!(startup_native_exit_diagnosis(&no_window).is_none());
        // Later gameplay means this is not a startup death, even after a previous failed start.
        let later = REPORT_1105.replace(
            "[Arctic diagnostics] process ended",
            "[11:03:10] [Server thread/INFO]: Player123 joined the game\n[Arctic diagnostics] process ended",
        );
        assert!(startup_native_exit_diagnosis(&later).is_none());
        // A log that keeps going without a previous failure is not "right after window creation".
        let mut long = REPORT_1105.replace(
            "[11:02:43] [main/INFO]: Detected unexpected shutdown during last game startup\n",
            "",
        );
        long = long.replace(
            "[Arctic diagnostics] process ended",
            &format!(
                "{}[Arctic diagnostics] process ended",
                "[11:03:00] [Render thread/INFO]: Reloading\n".repeat(30)
            ),
        );
        assert!(startup_native_exit_diagnosis(&long).is_none());
        // A more specific rule's diagnosis wins.
        let oom = REPORT_1105.replace("[Arctic diagnostics] process ended", "[11:02:46] [main/ERROR]: java.lang.OutOfMemoryError: Java heap space\n[Arctic diagnostics] process ended");
        if let Some(d) = diagnose(&oom) {
            assert_ne!(d.title, STARTUP_NATIVE_TITLE);
        }
    }

    #[test]
    fn player_attributes_401_is_kept_in_fatal_records() {
        let error = "java.lang.IllegalStateException: mod initialization failed";
        let cause = "Caused by: com.mojang.authlib.exceptions.MinecraftClientHttpException: Status: 401 (/player/attributes)";
        let stack = format!(
            "{error}\n    at example.Mod.init(Mod.java:1)\n{cause}\n    at example.Mod.fetch(Mod.java:2)"
        );
        for header in [
            "[main/ERROR]",
            "[Download-3/FATAL]",
            "[08:44:51] [Render thread/ERROR]",
        ] {
            let log = format!("{header} Mod initialization failed\n{stack}");
            assert_eq!(first_java_error(&log, None), Some(error));
            assert!(first_exceptions(&log).contains(cause));
        }
        for (header, cause) in [
            ("[Render thread/FATAL]", cause),
            ("[Server thread/ERROR]", cause),
            (
                "[main/ERROR]",
                "Caused by: java.io.IOException: Status: 401",
            ),
        ] {
            let log = format!(
                "{header} Failed to verify authentication\n{error}\n    at example.Mod.init(Mod.java:1)\n{cause}"
            );
            assert_eq!(first_java_error(&log, None), Some(error));
            assert!(first_exceptions(&log).contains(cause));
        }
        let report =
            format!("---- Minecraft Crash Report ----\nDescription: Initializing game\n\n{stack}");
        assert_eq!(first_java_error("", Some(&report)), Some(cause));
        let unmarked_report = cause.trim_start_matches("Caused by: ");
        assert_eq!(
            first_java_error("", Some(unmarked_report)),
            Some(unmarked_report)
        );
    }

    #[test]
    fn first_error_skips_background_auth_and_uses_the_deepest_report_cause() {
        let fixture = include_str!("../tests/fixtures/crash-451-unassigned-entity.log");
        let (startup, _) = fixture.split_once("---- logs/arctic-freezes/").unwrap();
        let startup = format!(
            "{startup}[Realms Availability/ERROR] Request failed\n\
            java.io.IOException: HTTP status 401\n\tat example.Realms.request(Realms.java:1)"
        );
        assert_eq!(first_java_error(&startup, None), None);
        assert!(first_exceptions(&startup).is_empty());
        let uncaught = "Exception in thread \"Download-3\" java.io.IOException: HTTP 401\n\tat example.Auth.fetch(Auth.java:1)";
        assert_eq!(first_java_error(uncaught, None), None);

        let fatal = "java.lang.IllegalStateException: renderer failed";
        let log = format!(
            "{startup}\nException in thread \"Render thread\" {fatal}\n\tat example.Game.render(Game.java:1)"
        );
        assert_eq!(first_java_error(&log, None), Some(fatal));

        let cause = "Caused by: java.lang.IllegalArgumentException: invalid renderer state";
        let report = format!(
            "---- Minecraft Crash Report ----\nDescription: Rendering entity in world\n\n\
            {fatal}\n\tat example.Game.render(Game.java:1)\n\
            Caused by: java.lang.RuntimeException: setup failed\n\tat example.Game.setup(Game.java:2)\n\
            {cause}\n\tat example.Game.init(Game.java:3)\n\
            \tSuppressed: java.lang.RuntimeException: cleanup failed\n\tCaused by: java.lang.IllegalStateException: cleanup\n"
        );
        assert_eq!(first_java_error(&log, Some(&report)), Some(cause));
        assert_eq!(
            first_java_error(&format!("{log}\n{report}"), None),
            Some(cause)
        );

        let download = "java.io.IOException: disk full";
        let log = format!(
            "{startup}\n[Download-2/ERROR] Failed to save assets\n{download}\n\tat example.Assets.write(Assets.java:1)"
        );
        assert_eq!(first_java_error(&log, None), Some(download));
    }

    use super::*;

    const REPORT_314: &str = include_str!("../tests/fixtures/crash-314-registry-sync.log");

    const QUILT_DUPLICATE_355: &str = "Duplicate mandatory mod ids [fabric-api, fabric] - <mods>/fabric-api-0.141.3+1.21.11.jar - <mods>/fabric-api-0.141.6+1.21.11.jar";
    const OPTIFABRIC_OLD_LOADER_1153: &str =
        include_str!("../tests/fixtures/crash-1153-optifabric-old-loader.log");

    #[test]
    fn report_1153_blames_the_old_loader_not_nested_optifabric_mixin() {
        let d = diagnose(OPTIFABRIC_OLD_LOADER_1153).unwrap();
        assert!(d.title.starts_with("Fabric Loader too old"), "{}", d.title);
        assert!(d.title.contains("0.14.9") && d.title.contains("0.15.4"));
        assert_eq!(d.fix, Some(Fix::UpdateLoader));
        assert!(d.detail.contains("instance's settings"));
        assert_eq!(d.mods, ["OptiFabric"]);
        assert!(!d.detail.contains("OptiFabric Mixin") && !d.title.contains("OptiFabric Mixin"));
    }

    #[test]
    fn nested_modules_map_to_their_parent_jar() {
        let text = OPTIFABRIC_OLD_LOADER_1153;
        let (name, jar) = top_level_mod(text, "optifabric-mixin").unwrap();
        assert_eq!(name, "OptiFabric");
        assert_eq!(jar.as_deref(), Some("optifabric-2.3.6+1.3.1-1.13.2.jar"));
        assert!(top_level_mod(text, "optifabric").is_none());
        // Without the mod list or the parent in the listing there is nothing to map to.
        assert!(top_level_mod("Mod 'X' (x-core) 1", "x-core").is_none());
    }

    fn sibling_log(jars: Option<&str>) -> String {
        let mut log = String::from(
            "- Mod 'Sodium' (sodium) 0.5 requires any version between 1.21 (inclusive) and 1.21.1 (inclusive) of 'Minecraft' (minecraft), but only the wrong version is present: 1.20.1!\n- Mod 'Sodium Extra' (sodium-extra) 0.5 requires any version between 1.21 (inclusive) and 1.21.1 (inclusive) of 'Minecraft' (minecraft), but only the wrong version is present: 1.20.1!\n",
        );
        if let Some(jars) = jars {
            log.push_str("---- instance mods (file name | mod version, when known) ----\n");
            log.push_str(jars);
        }
        log
    }

    #[test]
    fn sibling_mods_sharing_a_prefix_are_both_reported_and_disabled() {
        for jars in [
            Some("sodium-fabric-0.5.jar | 0.5\nsodium-extra-0.5.jar | 0.5\n"),
            Some("sodium-fabric-0.5.jar | 0.5\nSodiumExtra-0.5.jar | 0.5\n"),
            Some("sodium-fabric-0.5.jar | 0.5\nsodium_extra-0.5.jar | 0.5\n"),
            None,
        ] {
            let log = sibling_log(jars);
            assert!(top_level_mod(&log, "sodium-extra").is_none(), "{jars:?}");
            let d = diagnose(&log).unwrap();
            assert_eq!(d.mods, ["Sodium", "Sodium Extra"], "{jars:?}");
            let Some(Fix::DisableMods(targets)) = d.fix else {
                panic!("no disable fix for {jars:?}");
            };
            assert_eq!(targets.len(), 2, "{jars:?}");
            assert!(
                targets.iter().any(|t| t
                    .to_ascii_lowercase()
                    .replace(['-', '_'], "")
                    .contains("sodiumextra")
                    || t == "Sodium Extra"),
                "{targets:?}"
            );
        }
    }

    #[test]
    fn nested_wrong_minecraft_without_loader_lines_names_the_parent() {
        let log = "- Mod 'OptiFabric' (optifabric) 2.3 requires version 1 or later of mod 'Foo' (foo), but only the wrong version is present: 0!\n- Mod 'OptiFabric Mixin' (optifabric-mixin) 2.3 requires any version between 1.6 (inclusive) and 1.7.10 (inclusive) of 'Minecraft' (minecraft), but only the wrong version is present: 1.5.2!\n---- instance mods (file name | mod version, when known) ----\noptifabric-2.3.jar | 2.3\n";
        let d = diagnose(log).unwrap();
        assert_eq!(
            d.title,
            "1 mod is for a different Minecraft version: OptiFabric"
        );
        assert_eq!(
            d.fix,
            Some(Fix::DisableMods(vec!["optifabric-2.3.jar".into()]))
        );
    }

    const QUILT_LOADER_355: &str = "2 mods requires version [0.19.5, ∞) of fabricloader, which is missing! - <mods>/arctic-mod.jar - <mods>/fabric-language-kotlin-1.14.2+kotlin.2.4.21.jar";

    #[test]
    fn quilt_355_names_duplicate_jars_without_an_installed_mod_inventory() {
        let d = diagnose(QUILT_DUPLICATE_355).unwrap();
        assert_eq!(d.title, "Duplicate mod: fabric-api installed twice");
        assert_eq!(d.mods, ["fabric-api", "fabric"]);
        for file in [
            "fabric-api-0.141.3+1.21.11.jar",
            "fabric-api-0.141.6+1.21.11.jar",
        ] {
            assert!(d.detail.contains(file));
        }
        assert!(d.detail.contains("Remove one"));
    }

    #[test]
    fn quilt_355_names_mods_requiring_a_newer_fabric_compatibility_version() {
        let d = diagnose(QUILT_LOADER_355).unwrap();
        assert_eq!(d.title, "Fabric Loader is too old for these mods");
        assert_eq!(
            d.mods,
            [
                "arctic-mod.jar",
                "fabric-language-kotlin-1.14.2+kotlin.2.4.21.jar"
            ]
        );
        assert!(d.detail.contains("[0.19.5, ∞)"));
        assert!(d.detail.contains("Update Quilt Loader"));
        // The existing one-click loader update only supports Fabric instances.
        assert!(d.fix.is_none());
    }

    #[test]
    fn quilt_355_first_error_outranks_system_exit_in_logs_and_crash_reports() {
        for (first, second) in [
            (QUILT_DUPLICATE_355, QUILT_LOADER_355),
            (QUILT_LOADER_355, QUILT_DUPLICATE_355),
        ] {
            let expected = diagnose(first).unwrap().title;
            let text = format!(
                "---- Quilt Loader: Failed to load ----\n-- Error 1 --\n{first}\n-- Error 2 --\n{second}\n[Arctic diagnostics] exit caller other org.quiltmc.loader.impl.QuiltLoaderImpl.runPlugins\nexit code 1 (0x00000001)"
            );
            for text in [
                text.clone(),
                text.replace(" - ", "\n\n- "),
                text.replace(" - ", "\r\n\r\n- "),
            ] {
                assert_eq!(diagnose(&text).unwrap().title, expected);
                assert_eq!(diagnose(&text).unwrap().mods, diagnose(first).unwrap().mods);
                for crash_report in [None, Some(text.as_str())] {
                    let report = Report::build(
                        "1.21.11",
                        "Quilt 0.30.0-beta.3",
                        "Game exited with code 1 (0x00000001)",
                        &[&text],
                        &[],
                        crash_report,
                        None,
                    );
                    assert_eq!(report.title, expected);
                    assert!(report.log.contains("---- first error ----"));
                    assert!(
                        report
                            .log
                            .contains(&format!("---- diagnosis ----\n{expected}"))
                    );
                }
            }
        }
    }

    #[test]
    fn report_314_diagnoses_registry_sync_without_guessing_a_mod() {
        for report in [REPORT_314.to_owned(), REPORT_314.replace('\n', "\r\n")] {
            let (d, matched) = diagnose_match(&report, None).unwrap();
            assert_eq!(d.title, "Forge registry IDs did not sync");
            assert!(d.detail.contains("expected IDs"));
            assert!(d.detail.contains("mod conflict in the pack"));
            assert!(d.detail.contains("pack author"));
            assert!(d.mods.is_empty());
            assert!(!d.repair);
            assert!(d.fix.is_none());
            assert!(matched.starts_with("java.lang.RuntimeException:"));
            assert!(matched.contains("did not copy to the correct id"));
            assert!(!matched.contains("minVersion"));
        }
        for message in [
            "One or more entry values did not copy to the correct ID. Check log for details!",
            "Registry ID mismatch while syncing",
            "Mismatched registry IDs",
            "Registry synchronization failed",
            "Registry IDs do not match",
        ] {
            let changed = REPORT_314.replace(
                "One of more entry values did not copy to the correct id. Check log for details!",
                message,
            );
            assert_eq!(
                diagnose(&changed).unwrap().title,
                "Forge registry IDs did not sync"
            );
        }
        let other = REPORT_314.replace("ForgeRegistry.sync(", "AnotherClass.sync(");
        assert!(registry_sync_diagnosis(&other).is_none());
    }

    #[test]
    fn registry_diagnosis_names_only_entries_from_explicit_registry_errors() {
        let errors = "[Render thread/WARN] [net.minecraftforge.registries.ForgeRegistry/REGISTRIES]: Registry minecraft:item: Object did not get ID it asked for. Name: example:widget Expected: 24 Got: 25\n\
            [Render thread/ERROR] [net.minecraftforge.registries.ForgeRegistry/REGISTRIES]: Registry minecraft:block: Override did not have an associated owner object. Name: another:stone Value: example.Object\n\
            [Render thread/WARN] [net.minecraftforge.registries.ForgeRegistry/REGISTRIES]: Registry custom:registry: Object did not get ID it asked for. Name: minecraft:stone Expected: 1 Got: 2\n\
            [main/INFO] Registry minecraft:item: Object did not get ID it asked for. Name: ignored:entry Expected: 1 Got: 2\n\
            [main/ERROR] An unrelated mod error. Name: unrelated:entry\n";
        let d = diagnose(&format!("{errors}{errors}\n{REPORT_314}")).unwrap();
        assert_eq!(d.mods, ["example", "another"]);
        assert!(d.detail.contains("Another mod may have replaced"));
        assert!(d.fix.is_none());
        assert!(!d.detail.contains("modernfix"));
        assert!(!d.detail.contains("alltheleaks"));
    }

    #[test]
    fn registry_evidence_survives_noise_and_upload_limits_and_is_scrubbed() {
        let error = "[Render thread/WARN] [net.minecraftforge.registries.ForgeRegistry/REGISTRIES]: Registry minecraft:item: Object did not get ID it asked for. Name: example:widget Expected: 24 Got: 25 contact user@example.com";
        let noise = "noise\n".repeat(4000);
        let verbose = "verbose".repeat(4000);
        let report = Report::build(
            "1.20.1",
            "Forge",
            "alltheleaks failed to change the game",
            &[&noise, error, error, &noise],
            &[&verbose],
            Some(REPORT_314),
            Some(&verbose),
        );
        assert_eq!(report.title, "Forge registry IDs did not sync");
        assert!(report.log.contains("---- registry failure context ----"));
        assert_eq!(report.log.matches("Name: example:widget").count(), 1);
        assert!(report.log.contains("Expected: 24 Got: 25"));
        assert!(!report.log.contains("user@example.com"));
        assert!(report.log.contains("matched: java.lang.RuntimeException:"));
        assert!(report.log.len() < 48 * 1024);

        let many = (0..200).map(|id| format!(
            "[Render thread/ERROR] Registry minecraft:item ID mismatch Name: example:item_{id} Expected: 1 Got: 2 {}\n", "é".repeat(40)
        )).collect::<String>();
        let evidence = registry_failure_evidence(&many);
        assert!(evidence.len() <= REPORT_REGISTRY_BYTES);
        assert!(evidence.contains("example:item_199"));
        assert!(!evidence.contains("example:item_0 "));
        assert!(evidence.ends_with('\n'));
        let long = format!("{error}{}", "é".repeat(10_000));
        assert!(registry_failure_evidence(&long).len() <= REPORT_REGISTRY_BYTES);
        assert!(
            registry_failure_evidence("[main/INFO] Registry IDs remapped successfully").is_empty()
        );
    }

    #[test]
    fn mixin_matched_line_is_the_failure_not_a_config_warning() {
        let warning = REPORT_314.lines().next().unwrap();
        let failure =
            "InjectionError: Critical injection failure in realaddon.mixins.json:AddonMixin";
        let (_, matched) = diagnose_match(&format!("{warning}\n{failure}"), None).unwrap();
        assert_eq!(matched, failure);
    }

    const FORGE_EARLY_STACK: &str = "[main/INFO] [fml.loading.ImmediateWindowHandler/]: Loading ImmediateWindowProvider fmlearlydisplay\n\
java.lang.IllegalStateException: No context is current\n\
\tat org.lwjgl.opengl.GL.getCapabilities(GL.java:1)\n\
\tat org.lwjgl.opengl.GL11C.glGetString(GL11C.java:1)\n\
\tat net.minecraftforge.fml.earlydisplay.DisplayWindow.initRender(DisplayWindow.java:1)\n\
exit code 1 (0x00000001)";

    fn forge_early_log(adapters: &str, game_dir: bool) -> String {
        let dir = if game_dir {
            "launching Minecraft --gameDir \"C:\\Arctic\\instances\\forge\\minecraft\" --version 1.20.1\n"
        } else {
            ""
        };
        format!(
            "{dir}[Arctic diagnostics] runtime: agent=true; display adapters=1 [{adapters}] (display devices, not a physical GPU inventory)\n{FORGE_EARLY_STACK}"
        )
    }

    /// A date this many months before today, in the given chrono format.
    fn months_ago(months: u32, format: &str) -> String {
        chrono::Utc::now()
            .date_naive()
            .checked_sub_months(chrono::Months::new(months))
            .unwrap()
            .format(format)
            .to_string()
    }

    fn forge_early_title(adapters: &str, game_dir: bool) -> String {
        diagnose(&forge_early_log(adapters, game_dir))
            .unwrap()
            .title
    }

    const OLD_TITLE: &str = "The graphics driver is too old for Forge's loading window";
    const NEUTRAL_TITLE: &str = "Forge's loading window could not start";

    #[test]
    fn forge_early_window_mixed_old_and_new_adapters_is_neutral() {
        let adapters = format!(
            "Intel(R) UHD Graphics (driver 10.18.10.4358, 5-30-2016), NVIDIA GeForce RTX 3060 (driver 32.0.15.6094, {})",
            months_ago(1, "%m-%d-%Y")
        );
        assert_eq!(forge_early_title(&adapters, true), NEUTRAL_TITLE);
    }

    #[test]
    fn forge_early_window_all_adapters_old_blames_driver() {
        let adapters = "Intel(R) HD Graphics 4000 (driver 10.18.10.4358, 5-30-2016), NVIDIA GeForce GT 610 (driver 9.18.13.4195, 1-2-2017)";
        let d = diagnose(&forge_early_log(adapters, true)).unwrap();
        assert_eq!(d.title, OLD_TITLE);
        assert!(d.detail.contains("update the graphics driver"));
    }

    #[test]
    fn forge_early_window_generic_adapters_are_ignored() {
        let new = months_ago(1, "%m-%d-%Y");
        let old_intel = "Intel(R) HD Graphics 4000 (driver 10.18.10.4358, 5-30-2016)";
        let basic = "Microsoft Basic Display Adapter (driver 10.0.19041.1, 6-21-2006)";
        // Basic adapter next to a new GPU: new GPU decides.
        assert_eq!(
            forge_early_title(
                &format!("{basic}, NVIDIA GeForce RTX 3060 (driver 1.2, {new})"),
                true
            ),
            NEUTRAL_TITLE
        );
        // Basic adapter next to an old Intel: still old.
        assert_eq!(
            forge_early_title(&format!("{basic}, {old_intel}"), true),
            OLD_TITLE
        );
        // Only generic adapters: nothing to blame.
        assert_eq!(forge_early_title(basic, true), NEUTRAL_TITLE);
    }

    #[test]
    fn forge_early_window_missing_or_unparseable_date_is_neutral() {
        assert_eq!(
            forge_early_title("Intel(R) HD Graphics 4000 (driver 1.2)", true),
            NEUTRAL_TITLE
        );
        assert_eq!(
            forge_early_title("Intel(R) HD Graphics 4000 (driver unknown)", true),
            NEUTRAL_TITLE
        );
        let d = diagnose(&forge_early_log(
            "Intel(R) HD Graphics 4000 (driver 1.2, sometime)",
            true,
        ))
        .unwrap();
        assert_eq!(d.title, NEUTRAL_TITLE);
        assert!(d.detail.contains("driver 1.2, sometime"));
    }

    #[test]
    fn forge_early_window_accepts_slash_and_iso_dates() {
        assert_eq!(
            forge_early_title("Intel(R) HD Graphics 4000 (driver 1.2, 05/30/2016)", true),
            OLD_TITLE
        );
        assert_eq!(
            forge_early_title("Intel(R) HD Graphics 4000 (driver 1.2, 2016-05-30)", true),
            OLD_TITLE
        );
    }

    #[test]
    fn forge_early_window_eighteen_month_boundary() {
        let intel = |date: String| format!("Intel(R) HD Graphics 4000 (driver 1.2, {date})");
        // Exactly 18 months ago is not older than the cutoff.
        assert_eq!(
            forge_early_title(&intel(months_ago(18, "%Y-%m-%d")), true),
            NEUTRAL_TITLE
        );
        assert_eq!(
            forge_early_title(&intel(months_ago(19, "%Y-%m-%d")), true),
            OLD_TITLE
        );
    }

    #[test]
    fn forge_early_window_without_game_dir_uses_generic_path() {
        let d = diagnose(&forge_early_log(
            "Intel(R) HD Graphics 4000 (driver 1.2, 5-30-2016)",
            false,
        ))
        .unwrap();
        assert!(d.detail.contains("instance's config/fml.toml"));
    }

    #[test]
    fn forge_early_window_897_new_nvidia_driver_is_not_blamed() {
        let log = forge_early_log(
            &format!(
                "NVIDIA GeForce GTX 1660 SUPER (driver 32.0.15.6094, {})",
                months_ago(1, "%m-%d-%Y")
            ),
            true,
        );
        let d = diagnose(&log).unwrap();
        assert_eq!(d.title, "Forge's loading window could not start");
        assert!(d.detail.contains("NVIDIA GeForce GTX 1660 SUPER"));
        assert!(d.detail.contains("32.0.15.6094"));
        assert!(d.detail.contains("not necessarily an old driver"));
        assert!(!d.detail.contains("too old"));
        assert!(!d.detail.contains("Intel"));
        assert!(!d.detail.contains("update the"));
        assert!(d.detail.contains(
            r"earlyWindowControl=false in C:\Arctic\instances\forge\minecraft\config\fml.toml"
        ));
    }

    #[test]
    fn forge_early_window_707_old_intel_driver_keeps_update_advice() {
        let log = forge_early_log(
            "Intel(R) HD Graphics 4000 (driver 10.18.10.4358, 5-30-2016)",
            true,
        );
        let d = diagnose(&log).unwrap();
        assert_eq!(
            d.title,
            "The graphics driver is too old for Forge's loading window"
        );
        assert!(d.detail.contains("Intel(R) HD Graphics 4000"));
        assert!(d.detail.contains("update the Intel graphics driver"));
        assert!(d.detail.contains("earlyWindowControl=false"));
        assert!(d.detail.contains("config\\fml.toml"));
    }

    #[test]
    fn forge_early_window_without_diagnostics_line_is_neutral() {
        let d = diagnose(FORGE_EARLY_STACK).unwrap();
        assert_eq!(d.title, "Forge's loading window could not start");
        assert!(!d.detail.contains("too old"));
        assert!(!d.detail.contains("Intel"));
        assert!(!d.detail.contains("detected"));
        assert!(d.detail.contains("earlyWindowControl=false"));
        assert!(d.detail.contains("config/fml.toml"));
        assert!(diagnose("No context is current\nexit code 1").is_none());
    }

    #[test]
    fn forge_early_window_rule_needs_early_display_marker() {
        let text = "java.lang.IllegalStateException: No context is current\n\
\tat org.lwjgl.opengl.GL11C.glGetString(GL11C.java:1)\n\
exit code 1 (0x00000001)";
        let d = diagnose(text);
        assert!(d.is_none_or(|d| !d.detail.contains("earlyWindowControl")));
    }

    #[test]
    fn oneconfig_download_failure_317() {
        let text = include_str!("../tests/fixtures/crash-317-oneconfig.log");
        let (d, matched) = diagnose_match(text, None).unwrap();
        assert_eq!(
            d.title,
            "A Polyfrost mod couldn't download OneConfig (network)"
        );
        assert!(d.detail.contains("no longer installs Patcher"));
        assert!(!d.detail.contains("instance settings"));
        assert!(!d.detail.contains("next launch"));
        assert_eq!(d.mods, vec!["Patcher".to_owned(), "OneConfig".to_owned()]);
        assert!(matched.contains("failed to download"));
        assert!(diagnose("OneConfig loaded successfully\nexit code 1").is_none());
        assert!(diagnose("Unrelated mod failed to download texture").is_none());
    }

    #[test]
    fn built_report_carries_installed_and_free_memory() {
        let noise = "noise\n".repeat(4000);
        let report = Report::build("1.21.1", "Fabric", "unknown", &[&noise], &[], None, None);
        assert!(report.log.contains("---- memory ----\n"));
        if let (Some(total), Some(free)) = (report.ram_total_mb, report.ram_free_mb) {
            assert!(
                report
                    .log
                    .contains(&format!("{total} MB total, {free} MB free\n"))
            );
            assert!(free <= total);
        }
        assert!(report.log.len() <= 48 * 1024);
    }

    #[test]
    fn memory_section_marks_unreadable_values() {
        assert_eq!(
            memory_section(Some(16384), Some(4096)),
            "\n---- memory ----\n16384 MB total, 4096 MB free\n"
        );
        assert_eq!(
            memory_section(None, None),
            "\n---- memory ----\nunknown total, unknown free\n"
        );
    }

    #[test]
    fn logged_linkage_error_does_not_mask_memory_hang() {
        let text = "[main/WARN] Optional integration failed\njava.lang.NoSuchMethodError: example.optional()\n[Render thread/INFO] Starting JEI took 21.01 seconds\n---- logs/arctic-freezes/freeze-now.txt ----\nduration: 20.34s (still frozen when written)\nheap: 3868 MB used of 4100 MB max at start\nHang at exit: client hung; no recovery recorded.\nmemory setting 5120 MB is more than this computer can spare: using 4100 MB";
        let d = diagnose(text).unwrap();
        assert_eq!(d.title, "Minecraft ran out of memory and froze");
        assert!(d.detail.contains("capped"));
        assert!(d.detail.contains("fewer or lighter mods"));
        let report = Report::build("1.21.1", "Fabric", &d.title, &[text], &[], None, None);
        assert!(report.log.contains("matched: heap: 3868 MB"));
    }

    #[test]
    fn hang_signals_require_current_evidence_and_detect_gc_pressure() {
        let gc = "---- logs/arctic-freezes/freeze-now.txt ----\nduration: 9.97s\ngc during freeze: 16 collections, 1562 ms\n(exit code -805306369 (0xCFFFFFFF))";
        assert_eq!(
            diagnose(gc).unwrap().title,
            "Minecraft ran out of memory and froze"
        );
        assert!(diagnose("exit code -805306369 (0xCFFFFFFF)").is_none());
        assert!(diagnose("---- logs/arctic-freezes/freeze-old.txt ----\nduration: 3.0s\nheap: 4000 MB used of 4100 MB max at start").is_none());
        let recovered = "---- logs/arctic-freezes/freeze-old.txt ----\nduration: 3.0s (still frozen when written)\n---- logs/arctic-freezes/freeze-new.txt ----\nduration: 4.0s";
        assert!(diagnose(recovered).is_none());
        let fatal = "[Render thread/ERROR] Uncaught exception in thread main\njava.lang.IllegalStateException: broken\n---- logs/arctic-freezes/freeze-now.txt ----\nduration: 20.34s (still frozen when written)";
        assert!(diagnose(fatal).is_none());
    }

    #[test]
    fn missing_recommended_dependency_crash_387() {
        let log = include_str!("../tests/fixtures/crash-387-music-hud.log");
        let (d, matched) = diagnose_match(log, None).unwrap();
        assert_eq!(d.title, "Music HUD needs Modern UI");
        assert_eq!(d.detail, "Install Modern UI or remove Music HUD.");
        assert_eq!(d.mods, ["Music HUD", "Modern UI"]);
        assert!(matched.contains("NoClassDefFoundError: icyllis/modernui/"));
    }

    #[test]
    fn unrelated_recommendations_keep_the_version_diagnosis() {
        let log = include_str!("../tests/fixtures/crash-387-music-hud.log");
        let (warnings, crash) = log.split_once("---- Minecraft Crash Report ----").unwrap();
        assert!(diagnose(warnings).is_none());
        let text = format!(
            "{}\n---- Minecraft Crash Report ----{crash}",
            warnings
                .lines()
                .filter(|line| !line.contains("modernui"))
                .collect::<Vec<_>>()
                .join("\n")
        );
        assert_eq!(
            diagnose(&text).unwrap().title,
            "A mod is for a different version"
        );
    }

    #[test]
    fn suggested_dependency_can_use_a_package_alias() {
        for (warning, class, name) in [
            (
                "any version of fabric-language-kotlin",
                "kotlin.jvm.internal.Intrinsics",
                "Fabric Language Kotlin",
            ),
            (
                "'Cloth Config' (cloth-config)",
                "me.shedaniel.clothconfig.api.ConfigBuilder",
                "Cloth Config",
            ),
        ] {
            let log = format!(
                "- Mod 'Other Mod' (other_mod) 1.0 suggests {warning}, which is missing!\n\
                 - Mod 'Example' (example) 1.0 suggests {warning}, which is missing!\n\
                 ---- Minecraft Crash Report ----\n\
                 java.lang.RuntimeException: Could not execute entrypoint stage 'client' due to errors, provided by 'example' at 'example.Client'!\n\
                 Caused by: java.lang.ClassNotFoundException: {class}"
            );
            assert_eq!(
                diagnose(&log).unwrap().title,
                format!("Example needs {name}")
            );
        }
    }

    #[test]
    fn fatal_linkage_errors_keep_version_diagnosis_and_trigger() {
        for text in [
            "[main/INFO] Starting\nException in thread \"main\" java.lang.NoSuchMethodError: example.missing()",
            "[main/ERROR] Uncaught exception in thread \"main\"\njava.lang.NoSuchMethodError: example.missing()",
            "---- Minecraft Crash Report ----\njava.lang.NoSuchMethodError: example.missing()",
            "[Render thread/FATAL] Encountered an unexpected exception\njava.lang.NoSuchMethodError: example.missing()",
        ] {
            let d = diagnose(text).unwrap();
            assert_eq!(d.title, "A mod is for a different version");
            let noise = "\tat example.LongStack.frame(LongStack.java:1)\n".repeat(300);
            let report = Report::build("1.21.1", "", &d.title, &[text, &noise], &[], None, None);
            assert!(report.log.contains("matched: "));
            assert!(
                report
                    .log
                    .contains("java.lang.NoSuchMethodError: example.missing()")
            );
        }
        assert!(
            diagnose(
                "[main/ERROR] Caught java.lang.NoSuchMethodError: optional\n[main/INFO] Loaded"
            )
            .is_none()
        );
        assert!(
            diagnose("[main/WARN] java.lang.NoClassDefFoundError: org/lwjgl/Optional").is_none()
        );
    }

    const CLASS_PROBE_522: &str = "[16:29:43] [main/WARN]: Error loading class: com/firemerald/additionalplacements/common/ConfigCommon (java.lang.ClassNotFoundException: com.firemerald.additionalplacements.common.ConfigCommon)";
    const PROVIDER_ERROR_522: &str = "net.minecraftforge.fml.ModLoadingException: Mod File Resourcify (1.20.1-forge)-1.8.7.jar needs language provider kotlinforforge:4.11 or above to load";
    const FOLLOW_ON_522: &str = r#"---- Minecraft Crash Report ----
Description: Initializing game

java.lang.ExceptionInInitializerError: null
    at net.minecraft.client.gui.Gui.<clinit>(Gui.java:81)
Caused by: java.lang.NullPointerException: Cannot invoke "net.minecraftforge.fml.javafmlmod.FMLJavaModLoadingContext.getModEventBus()" because the return value of "net.minecraftforge.fml.javafmlmod.FMLJavaModLoadingContext.get()" is null
    at com.tterrag.registrate.AbstractRegistrate.getModEventBus(AbstractRegistrate.java:222)
    at com.petrolpark.destroy.Destroy.<clinit>(Destroy.java:97)"#;

    #[test]
    fn crash_522_prefers_the_language_provider_error() {
        let log = format!(
            "{CLASS_PROBE_522}\n\
             [16:29:50] [Render thread/ERROR] Error during pre-loading phase\n    \
             {PROVIDER_ERROR_522}\n    §7We have found 4.10.0\n\
             [16:29:50] [Render thread/ERROR]: Cowardly refusing to send event net.minecraftforge.client.event.sound.SoundEngineLoadEvent to a broken mod state"
        );
        let text = format!("{log}\n{FOLLOW_ON_522}");
        let title = "Resourcify (1.20.1-forge)-1.8.7.jar needs Kotlin for Forge 4.11 or newer";
        let (diagnosis, matched) = diagnose_match(&text, None).unwrap();
        assert_eq!(diagnosis.title, title);
        assert!(
            diagnosis
                .detail
                .contains("Install or update Kotlin for Forge")
        );
        assert!(!diagnosis.repair);
        assert!(diagnosis.fix.is_none());
        assert_eq!(matched.trim(), PROVIDER_ERROR_522);
        let dir = tempfile::tempdir().unwrap();
        assert_eq!(
            crate::crash_conflicts::diagnose_exit_in(&text, -1, dir.path()),
            Some(diagnosis)
        );
        let report = Report::build(
            "1.20.1",
            "Forge",
            "A mod is for a different version",
            &log.lines().collect::<Vec<_>>(),
            &[],
            Some(FOLLOW_ON_522),
            None,
        );
        assert_eq!(report.title, title);
        assert!(
            report
                .log
                .contains(&format!("{title}\nmatched: {PROVIDER_ERROR_522}"))
        );
    }

    #[test]
    fn crash_522_class_probe_does_not_supply_a_diagnosis() {
        for warning in [
            CLASS_PROBE_522.to_owned(),
            CLASS_PROBE_522.replace("[main/WARN]", "[WARNING]"),
            CLASS_PROBE_522.replace(
                "com.firemerald.additionalplacements.common.ConfigCommon",
                "cpw.mods.bootstraplauncher.BootstrapLauncher",
            ),
        ] {
            assert!(diagnose(&warning).is_none(), "{warning}");
            let text = format!("{FOLLOW_ON_522}\n\n{warning}");
            assert!(diagnose_match(&text, None).is_none(), "{warning}");
        }
    }

    const ARC_4M6E7E: &str =
        include_str!("../tests/fixtures/crash-arc-4m6e7e-language-provider.log");
    const ARC_APQQUU: &str =
        include_str!("../tests/fixtures/crash-arc-apqquu-language-provider.log");
    const VEINMINER: &str = "veinminer-neoforge-2.14.0+1.21.1.jar";
    const VEINMINER_TITLE: &str =
        "veinminer-neoforge-2.14.0+1.21.1.jar needs KotlinLangForge 1 or newer";

    #[test]
    fn forge_language_provider_errors_explain_both_player_crashes() {
        let dir = tempfile::tempdir().unwrap();
        for (log, title, detail, mods) in [
            (
                ARC_4M6E7E,
                "Mods need language providers",
                "Add Kotlin for Forge 5.10 or newer for NeoForge 1.21.1 to load the-broken-script-plus-1.1.0.jar. Add KotlinLangForge 1 or newer for NeoForge 1.21.1 to load veinminer-neoforge-2.14.0+1.21.1.jar.",
                vec![
                    "the-broken-script-plus-1.1.0.jar",
                    "kotlinforforge",
                    VEINMINER,
                    "klf",
                ],
            ),
            (
                ARC_APQQUU,
                VEINMINER_TITLE,
                "Add KotlinLangForge 1 or newer for NeoForge 1.21.1.",
                vec![VEINMINER, "klf"],
            ),
        ] {
            let diagnosis = diagnose(log).unwrap();
            assert_eq!(diagnosis.title, title);
            assert_eq!(diagnosis.detail, detail);
            assert_eq!(diagnosis.mods, mods);
            assert_eq!(
                crate::crash_conflicts::diagnose_exit_in(log, -1, dir.path()),
                Some(diagnosis)
            );

            let (output, report) = log.split_once("---- Minecraft Crash Report ----").unwrap();
            let report = format!("---- Minecraft Crash Report ----{report}");
            let report = Report::build(
                "1.21.1",
                "NeoForge",
                "A mod is for a different version",
                &output.lines().collect::<Vec<_>>(),
                &[],
                Some(&report),
                None,
            );
            assert_eq!(report.title, title);
        }
    }

    #[test]
    fn either_forge_language_provider_error_is_enough() {
        for message in ["Missing language klf", "needs language provider klf:"] {
            let line = ARC_APQQUU
                .lines()
                .find(|line| line.contains(message))
                .unwrap();
            let diagnosis = diagnose(line).unwrap();
            assert_eq!(diagnosis.title, VEINMINER_TITLE);
            assert_eq!(
                diagnosis.detail,
                "Install or update KotlinLangForge 1 or newer in this instance."
            );

            let crash = format!(
                "{line}\n---- Minecraft Crash Report ----\njava.lang.NoSuchMethodError: example.missing()"
            );
            let (diagnosis, matched) = diagnose_match(&crash, None).unwrap();
            assert_eq!(diagnosis.title, VEINMINER_TITLE);
            assert_eq!(matched, line);
        }
    }

    #[test]
    fn forge_language_provider_names_and_report_context() {
        let context = "Minecraft Version: 1.19.2\nLaunched Version: forge-43.4.0";
        let diagnosis = diagnose(&format!(
            "{context}\n[main/ERROR] Missing language scorge version [4,) wanted by Scala Mod.jar, found 3"
        ))
        .unwrap();
        assert_eq!(diagnosis.title, "Scala Mod.jar needs Scorge 4 or newer");
        assert_eq!(diagnosis.detail, "Add Scorge 4 or newer for Forge 1.19.2.");

        for (id, name) in [
            ("javafml", "JavaFML"),
            ("lowcodefml", "lowcodefml"),
            ("minecraft", "minecraft"),
        ] {
            let diagnosis = diagnose(&format!(
                "Minecraft Version: 1.21.1\nIs Modded: Definitely; Client brand changed to 'neoforge'\nFailure message: Mod File example.jar needs language provider {id}:5 or above to load"
            ))
            .unwrap();
            assert_eq!(
                diagnosis.title,
                format!("example.jar needs {name} 5 or newer")
            );
            assert_eq!(
                diagnosis.detail,
                format!(
                    "Use a version of NeoForge for Minecraft 1.21.1 that includes {name} 5 or newer, or a compatible version of the mod."
                )
            );
        }
    }

    #[test]
    fn early_forge_dependency_errors_outrank_follow_on_linkage_errors() {
        let linkage =
            "---- Minecraft Crash Report ----\njava.lang.NoSuchMethodError: example.missing()";
        assert_eq!(
            diagnose(linkage).unwrap().title,
            "A mod is for a different version"
        );
        let mandatory = "Missing or unsupported mandatory dependencies";
        let row = "Mod ID: 'jei', Requested by: 'example', Expected range: '[15,)', Actual version: '[MISSING]'";
        for (error, title, matched) in [
            (
                r"net.neoforged.fml.ModLoadingException: Loading errors encountered:
    - Mod File mods\Example Mod.jar needs language provider example_fml:2.3-beta or above to load",
                "Example Mod.jar needs example_fml 2.3-beta or newer",
                "Mod File",
            ),
            (
                "Failure message: Mod File mods/example.jar needs language provider example_fml to load",
                "example.jar needs example_fml",
                "Mod File",
            ),
            (
                "    net.minecraftforge.fml.ModLoadingException: Missing or unsupported mandatory dependencies",
                "A required mod dependency is missing or incompatible",
                mandatory,
            ),
            (
                &format!(
                    "[main/ERROR] [net.minecraftforge.fml.loading.ModSorter/LOADING]: {mandatory}:\n    {row}"
                ),
                "A mod needs jei",
                row,
            ),
        ] {
            let text = format!("{error}\n{linkage}");
            let (d, evidence) = diagnose_match(&text, None).unwrap();
            assert_eq!(d.title, title);
            assert!(evidence.contains(matched), "{evidence}");
        }
    }

    #[test]
    #[ignore = "requires offline client logs from the diagnostics proof runs"]
    fn real_client_diagnostic_reports() {
        let dir = std::path::PathBuf::from(std::env::var_os("CRASHDIAG_PROOF_DIR").unwrap());
        for (version, mode) in [
            ("1.8.9", "exit77"),
            ("1.20.1", "exit77"),
            ("26.3", "exit77"),
            ("26.3", "sleep40"),
        ] {
            let log = std::fs::read_to_string(dir.join(format!("{version}-{mode}.log"))).unwrap();
            let mut parser = crate::launch::logparse::LogParser::default();
            let plain = log
                .lines()
                .flat_map(|line| parser.feed(line))
                .map(|l| l.text)
                .collect::<Vec<_>>();
            let lines = plain.iter().map(String::as_str).collect::<Vec<_>>();
            let report = Report::build(
                version,
                "fabric",
                "",
                &lines,
                &[],
                None,
                Some("exit code 77 (0x0000004D)"),
            );
            if mode == "sleep40" {
                assert_eq!(report.title, "The game froze and was closed");
                assert!(
                    report.log.contains("java.lang.Thread.sleep")
                        || report
                            .log
                            .contains("java.base@25.0.1/java.lang.Thread.sleep")
                );
            } else {
                assert!(
                    report.title.contains("diagnosticsExit77"),
                    "{}",
                    report.title
                );
                assert!(report.log.contains("exit caller other"));
            }
            assert!(report.log.len() < 48 * 1024);
            std::fs::write(
                dir.join(format!("{version}-{mode}-report.txt")),
                format!("{}\n{}", report.title, report.log),
            )
            .unwrap();
        }
    }

    #[test]
    fn freeze_classification_needs_evidence_and_silent_titles_split_by_caller() {
        let hang = "[Arctic diagnostics] hang begin\n[Arctic diagnostics] hang end";
        let recovered = format!(
            "{hang}\n[Arctic diagnostics] hang recovered; render progress resumed\nexit code 77"
        );
        assert!(freeze_evidence(hang));
        assert!(!freeze_evidence(&recovered));
        let report = Report::build(
            "1.20.1",
            "",
            "",
            &[&recovered],
            &[],
            None,
            Some("exit code 77"),
        );
        assert_ne!(report.title, "The game froze and was closed");
        assert!(report.log.contains("hang recovered"));
        assert!(freeze_evidence(&format!("{recovered}\n{hang}")));
        assert!(!freeze_evidence("exit code -805306369 (0xCFFFFFFF)"));
        assert!(!freeze_evidence("Can't keep up! 160523ms behind"));
        assert!(!freeze_evidence(
            "Can't keep up! 160523ms behind\nexit code 1 (0x00000001)"
        ));
        for prefix in ["Can't keep up! 60000ms behind", hang, &recovered] {
            let text = format!(
                "{prefix}\njava.lang.OutOfMemoryError: Java heap space\nexit code 1 (0x00000001)"
            );
            let diagnosis = diagnose(&text).expect("specific memory diagnosis");
            let report = Report::build("1.20.1", "", &diagnosis.title, &[&text], &[], None, None);
            assert_eq!(report.title, diagnosis.title);
        }
        let report = Report::build(
            "1.20.1",
            "",
            "",
            &["[Arctic diagnostics] exit caller other mod.Example.quit(Example.java:12)"],
            &[],
            None,
            Some("exit code 77"),
        );
        assert_eq!(
            report.title,
            "Game exited with code 77: mod.Example.quit(Example.java:12)"
        );
    }

    const NATIVE_77: &str = "[Arctic diagnostics] launch id=18f-1a-0 pid=4242 heap=512_MB; other game instance on this directory: pid 4100 (launch 18e-1a-0)
[Arctic diagnostics] exit trace installed; pid=4242 launch=18f-1a-0; max heap=512 MB
[main/WARN] [mixin/]: @Inject(@At(\"HEAD\")) Method foo in randommod.mixins.json from mod randommod was not found
[Arctic diagnostics] process ended after 8100 ms; exit code 77 (0x0000004D; no known NTSTATUS name); pid=4242 launch=18f-1a-0; shutdown hook: did not run; window not opened";

    #[test]
    fn exit_signals_name_the_exit_caller_hook_and_other_instance() {
        let summary = exit_signals_summary(NATIVE_77).unwrap();
        assert!(
            summary.contains("game pid 4242, launch id 18f-1a-0"),
            "{summary}"
        );
        assert!(summary.contains("shutdown hook: did not run"), "{summary}");
        assert!(summary.contains("none recorded"), "{summary}");
        assert!(summary.contains("pid 4100 (launch 18e-1a-0)"), "{summary}");
        let with_caller = format!(
            "{NATIVE_77}\n[Arctic diagnostics] exit caller other mod.Example.quit(Example.java:12)"
        );
        let summary = exit_signals_summary(&with_caller).unwrap();
        assert!(
            summary.contains("caller): other mod.Example.quit(Example.java:12)"),
            "{summary}"
        );
        let alone = NATIVE_77.replace("pid 4100 (launch 18e-1a-0)", "none");
        assert!(
            !exit_signals_summary(&alone)
                .unwrap()
                .contains("another game")
        );
    }

    #[test]
    fn exit_signals_reach_the_report_even_when_the_log_tail_is_trimmed() {
        let noise = "later noise";
        let mut lines = vec![
            "[Arctic diagnostics] launch id=a-1 pid=7 heap=512_MB; other game instance on this directory: pid 9 (launch z-0)",
            "[Arctic diagnostics] exit caller other mod.Example.quit(Example.java:12)",
        ];
        lines.extend(std::iter::repeat_n(noise, 3000));
        let report = Report::build(
            "1.8.9",
            "forge",
            "",
            &lines,
            &[],
            None,
            Some("exit code 77"),
        );
        assert!(report.log.contains("Exit signals:"), "{}", report.log);
        assert!(report.log.contains("mod.Example.quit(Example.java:12)"));
        assert!(report.log.contains("pid 9 (launch z-0)"));
    }

    #[test]
    fn exit_77_without_hook_or_caller_is_unclear_not_a_mod() {
        let d = unexplained_exit(NATIVE_77, 77).unwrap();
        assert!(d.title.contains("cause is unclear"), "{}", d.title);
        assert!(d.detail.contains("did not run"), "{}", d.detail);
        assert!(d.detail.contains("before the game window opened"));
        assert!(d.detail.contains("pid 4100"), "{}", d.detail);
        assert!(d.detail.contains("512_MB"));
        assert!(d.mods.is_empty());
        assert!(!d.detail.contains("randommod"));
        let dir = tempfile::tempdir().unwrap();
        let routed = crate::crash_conflicts::diagnose_exit_in(NATIVE_77, 77, dir.path()).unwrap();
        assert_eq!(routed.title, d.title);
        let report = Report::build(
            "26.2",
            "fabric",
            "",
            &NATIVE_77.lines().collect::<Vec<_>>(),
            &[],
            None,
            Some("exit code 77 (0x0000004D)"),
        );
        assert_eq!(report.title, d.title);
        assert!(report.log.contains("Exit signals:"), "{}", report.log);
        assert!(report.log.contains("pid 4242, launch id 18f-1a-0"));
        assert!(report.log.contains("shutdown hook: did not run"));
        assert!(report.log.contains("none recorded"));
    }

    #[test]
    fn unclear_77_without_the_tracer_yields_to_a_real_diagnosis_and_trimmed_logs_keep_the_verdict()
    {
        let dir = tempfile::tempdir().unwrap();
        let oom = "java.lang.OutOfMemoryError: Java heap space\nexit code 77";
        let d = crate::crash_conflicts::diagnose_exit_in(oom, 77, dir.path()).unwrap();
        assert!(!d.title.contains("unclear"), "{}", d.title);
        let tail = "[Arctic diagnostics] process ended after 8100 ms; exit code 77 (0x0000004D); pid=1 launch=a; shutdown hook: did not run (x); window not opened";
        assert_eq!(ShutdownHook::from_log(tail), ShutdownHook::DidNotRun);
        assert!(unexplained_exit(tail, 77).is_some());
    }

    const SODIUM_77: &str = "[12:00:01] [main/INFO]: (FabricLoader/GameProvider) Loading 80 mods: sodium@0.6.0, fabric-api@0.100.0
[Arctic diagnostics] launch id=1a-0 pid=4242 heap=512_MB; other game instance on this directory: none
[Arctic diagnostics] exit trace installed; pid=4242 launch=1a-0; max heap=512 MB
[12:00:05] [Render thread/INFO]: [MixinExtras|Service] Initializing MixinExtras via com.llamalad7.mixinextras.service.MixinExtrasServiceImpl(version=0.4.1).
[12:00:05] [Render thread/INFO]: [Sodium-GraphicsAdapterProbe] Searching for graphics cards...
[12:00:05] [Render thread/WARN]: [mixin/]: noisy warning
\tat some.Class.method(Class.java:1)
[Arctic diagnostics] native fault: module=igd10iumd64.dll; version=31.0.101; exception=0xc0000005; offset=0x1234; source=WER; bundled mod=sodium
[Arctic diagnostics] process ended after 5800 ms; exit code 77 (0x0000004D); pid=4242 launch=1a-0; shutdown hook: did not run; window not opened
";

    #[test]
    fn unclear_77_names_fault_module_last_phase_and_low_heap() {
        let d = unexplained_exit(SODIUM_77, 77).unwrap();
        assert!(d.detail.contains("igd10iumd64.dll"), "{}", d.detail);
        assert!(
            d.detail.contains("bundled with the mod sodium"),
            "{}",
            d.detail
        );
        assert!(
            d.detail.contains("Searching for graphics cards"),
            "{}",
            d.detail
        );
        assert!(!d.detail.contains("noisy warning"), "{}", d.detail);
        assert!(
            d.detail.contains("only 512 MB of memory for 80 mods"),
            "{}",
            d.detail
        );
        assert!(!d.detail.contains('\u{2014}'));
    }

    #[test]
    fn low_heap_note_needs_small_heap_and_many_mods() {
        let big = SODIUM_77
            .replace("max heap=512 MB", "max heap=4096 MB")
            .replace("heap=512_MB", "heap=4096_MB");
        assert!(
            !unexplained_exit(&big, 77)
                .unwrap()
                .detail
                .contains("very little")
        );
        let few = SODIUM_77.replace("Loading 80 mods", "Loading 49 mods");
        assert!(
            !unexplained_exit(&few, 77)
                .unwrap()
                .detail
                .contains("very little")
        );
        let gig = SODIUM_77
            .replace("max heap=512 MB", "max heap=1 GB")
            .replace("heap=512_MB", "heap=1024_MB");
        assert!(
            !unexplained_exit(&gig, 77)
                .unwrap()
                .detail
                .contains("very little")
        );
        let forge = SODIUM_77.replace("Loading 80 mods", "Loaded 80 mods");
        assert!(
            unexplained_exit(&forge, 77)
                .unwrap()
                .detail
                .contains("very little")
        );
        let huge = SODIUM_77.replace("Loading 80 mods", "Loading 99999999999999999999 mods");
        assert!(
            !unexplained_exit(&huge, 77)
                .unwrap()
                .detail
                .contains("very little")
        );
    }

    #[test]
    fn missing_fault_line_adds_no_module() {
        let none = SODIUM_77.replace(
            "native fault: module=igd10iumd64.dll; version=31.0.101; exception=0xc0000005; offset=0x1234; source=WER; bundled mod=sodium",
            "native fault: no matching Application Error 1000; cause unknown",
        );
        let d = unexplained_exit(&none, 77).unwrap();
        assert!(
            !d.detail.contains("Windows reported a fault"),
            "{}",
            d.detail
        );
    }

    #[test]
    fn exit_77_needs_the_missing_hook_and_caller_to_be_unclear() {
        let ran = NATIVE_77.replace(
            "[main/WARN]",
            "[Arctic diagnostics] shutdown hook ran; pid=4242 launch=18f-1a-0\n[main/WARN]",
        );
        assert_eq!(ShutdownHook::from_log(&ran), ShutdownHook::Ran);
        assert!(unexplained_exit(&ran, 77).is_none());
        let caller = format!(
            "{NATIVE_77}\n[Arctic diagnostics] exit caller other mod.Example.quit(Example.java:12)"
        );
        assert!(unexplained_exit(&caller, 77).is_none());
        assert!(unexplained_exit(NATIVE_77, 1).is_none());
        let bare = "exit code 77";
        assert_eq!(ShutdownHook::from_log(bare), ShutdownHook::NotInstalled);
        let d = unexplained_exit(bare, 77).unwrap();
        assert!(d.detail.contains("tracer was not running"), "{}", d.detail);
        assert!(!d.detail.contains("shutdown hook did not run"));
    }

    #[test]
    fn diagnostics_survive_tail_and_keep_report_under_limit() {
        let mut lines = vec![
            "[Arctic diagnostics] hang begin",
            "Render thread sleeping",
            "[Arctic diagnostics] hang end",
            "Missing metadata in pack broken.zip",
        ];
        lines.extend(std::iter::repeat_n("later noise", 400));
        let command = format!("launching: java -cp \"{}\" Main", "huge.jar:".repeat(3000));
        let launcher = ["important launcher evidence", command.as_str()];
        let report = Report::build(
            "26.3",
            "fabric",
            "unknown",
            &lines,
            &launcher,
            None,
            Some("java summary"),
        );
        assert_eq!(report.title, "The game froze and was closed");
        assert!(report.log.contains("Render thread sleeping"));
        assert!(report.log.contains("Broken resource-pack metadata:"));
        assert!(report.log.contains("important launcher evidence"));
        assert!(report.log.contains("<classpath>"));
        assert!(report.log.len() < 48 * 1024);
    }

    #[test]
    fn diagnostic_sections_stay_scrubbed_and_bounded() {
        let own = Own::this_pc();
        let home = own.home.as_deref().unwrap_or("/home/example");
        let diagnostic = format!(
            "[Arctic diagnostics] exit caller other example.Exit.quit(Exit.java:1) {home} --accessToken secret-token --username SecretName"
        );
        let noise = "noise ".repeat(10_000);
        let dump =
            format!("[Arctic diagnostics] hang begin\n{noise}\n[Arctic diagnostics] hang end");
        let report = Report::build(
            "26.3",
            "",
            "",
            &[&diagnostic, &dump],
            &[&noise],
            Some(&noise),
            Some(&noise),
        );
        assert!(report.log.len() < 48 * 1024);
        assert!(!report.log.contains("secret-token"));
        assert!(!report.log.contains("SecretName"));
        if own.home.is_some() {
            assert!(!report.log.contains(home));
        }
        assert!(!report.title.contains(home));
    }

    #[test]
    fn shutdown_requires_caller_and_completed_stop() {
        let text = "Stopping!\nAll dimensions are saved\n[Arctic diagnostics] minecraft stop complete\n[Arctic diagnostics] exit caller vanilla net.minecraft.client.Minecraft.destroy";
        assert!(orderly_shutdown(text));
        assert!(!orderly_shutdown("Stopping!\nSaved all chunks"));
        assert!(!orderly_shutdown(&format!(
            "{text}\n[Arctic diagnostics] exit caller other mod.Exit.quit"
        )));
        assert!(exit_description(-805306369).contains("0xCFFFFFFF"));
        let report = Report::build("1.20.1", "", "unknown", &[text], &[], None, None);
        assert!(report.title.starts_with("Non-crash:"));
    }

    #[test]
    fn normal_shutdown_preserves_specific_crash_diagnosis() {
        let text = "java.lang.OutOfMemoryError: Java heap space\nStopping!\nAll dimensions are saved\n[Arctic diagnostics] minecraft stop complete\n[Arctic diagnostics] exit caller vanilla net.minecraft.client.Minecraft.destroy\nexit code 1 (0x00000001)";
        assert!(orderly_shutdown(text));
        let diagnosis = diagnose(text).expect("specific memory diagnosis");
        let report = Report::build("1.20.1", "", &diagnosis.title, &[text], &[], None, None);
        assert_eq!(report.title, "Minecraft ran out of memory");
    }

    #[test]
    fn driver_diagnostics_match_the_closed_groups() {
        assert!(
            diagnose("SDL3.dll failed: error code = 1114")
                .unwrap()
                .detail
                .contains("High-performance GPU")
        );
        assert!(diagnose("BackendCreationException: OpenGL is not supported: Could not retrieve OpenGL functions").unwrap().detail.contains("XWayland"));
    }

    #[test]
    fn java_crash_files_are_cut_before_the_process_section() {
        let file = "# A fatal error
#  EXCEPTION_ACCESS_VIOLATION

---------------  S U M M A R Y ------------

Command Line: -Xmx2G --accessToken abc net.minecraft.client.main.Main

Host: AMD Ryzen

---------------  T H R E A D  ---------------

Stack: [0x1,0x2]
j  some.Frame()

---------------  P R O C E S S  ---------------

VM Arguments:
jvm_args: -Xmx2G

Environment Variables:
USERNAME=someone
";
        let cut = trim_hs_err(file);
        assert!(cut.contains("EXCEPTION_ACCESS_VIOLATION"));
        assert!(cut.contains("Host: AMD Ryzen"));
        assert!(cut.contains("j  some.Frame()"));
        assert!(!cut.contains("accessToken"));
        assert!(!cut.contains("Command Line"));
        assert!(!cut.contains("Environment"));
        assert!(!cut.contains("USERNAME"));
    }

    #[test]
    fn the_last_maximum_heap_flag_wins_in_a_java_summary() {
        let java = "Java javaw.exe, flags: -Xms512M -Xmx6144M -Xmx3584M -XX:+UseG1GC | classpath: client.jar";
        assert_eq!(max_memory_mb(java), Some(3584));
        assert_eq!(max_memory_mb("-Xmx6144M -Xmx4g"), Some(4096));
        assert_eq!(max_memory_mb("-Xmx6144M -Xmxbad"), None);
    }

    #[test]
    fn heap_exhaustion_explains_custom_flags_in_old_and_new_java_summaries() {
        let error = "java.lang.OutOfMemoryError: Java heap space";
        let summaries = [
            "Java javaw.exe, flags: -Xms512M -Xmx6144M -Xmx3584M -XX:+UseG1GC".to_owned(),
            format!("Java javaw.exe{CUSTOM_MAX_HEAP_SOURCE}, flags: -Xms512M -Xmx3584M"),
        ];
        for summary in summaries {
            let diagnosis = diagnose(&format!("{error}\n{summary}")).unwrap();
            assert_eq!(diagnosis.title, "Minecraft ran out of memory");
            assert!(diagnosis.detail.contains("heap to 3584 MB"));
            assert!(diagnosis.detail.contains("Remove the custom -Xmx"));
        }
        let default = diagnose(&format!("{error}\nJava javaw.exe, flags: -Xmx3584M")).unwrap();
        assert!(default.detail.contains("Settings → Memory"));
    }

    #[test]
    fn a_big_pack_with_little_memory_gets_a_warning_not_a_diagnosis() {
        assert_eq!(
            max_memory_mb("Java x, flags: -Xms512M -Xmx1918M -XX:+UseG1GC"),
            Some(1918)
        );
        assert_eq!(max_memory_mb("flags: -Xmx4G"), Some(4096));
        assert_eq!(max_memory_mb("flags: -Xms512M"), None);
        let warning = memory_warning(1918, 213, Some(3966)).unwrap();
        assert!(
            warning.contains("1.9 GB")
                && warning.contains("3.9 GB")
                && warning.contains("213 mod files")
        );
        // Enough memory, or a small pack: nothing to say.
        assert!(memory_warning(6144, 213, Some(16384)).is_none());
        assert!(memory_warning(1918, 20, Some(3966)).is_none());
    }

    fn title(text: &str) -> String {
        diagnose(text).map(|d| d.title).unwrap_or_default()
    }

    const PAGING_FILE_LOG: &str = "[21:20:08] [Render thread/ERROR] Couldn't load mru pack metadata: com.google.gson.stream.MalformedJsonException: Use JsonReader.setStrictness(Strictness.LENIENT) to accept malformed JSON at line 4 column 24 path $.pack.pack_format
    net.minecraft.class_4355: Realms authentication error with message 'java.lang.RuntimeException: Failed to parse into SignedJWT: 0'
[stderr] OpenJDK 64-Bit Server VM warning: INFO: os::commit_memory(0x00000000cc000000, 33554432, 0) failed; error='The paging file is too small for this operation to complete' (DOS error/errno=1455)
[stdout] # There is insufficient memory for the Java Runtime Environment to continue.
[stdout] # Native memory allocation (mmap) failed to map 33554432 bytes. Error detail: G1 virtual space
[Arctic diagnostics] process ended after 322085 ms; exit code -1073740791 (0xC0000409; STATUS_STACK_BUFFER_OVERRUN / fail-fast); pid=16648 launch=test-instance; shutdown hook: did not run (the process did not go through a normal Java shutdown: native exit or an external kill); window opened";
    const MEMORY_TITLE: &str = "Not enough memory for the memory setting";

    #[test]
    fn paging_file_failure_beats_the_native_exit_code() {
        assert!(native_diagnosis(PAGING_FILE_LOG).is_none());
        let diagnosis = diagnose(PAGING_FILE_LOG).unwrap();
        assert_eq!(diagnosis.title, MEMORY_TITLE);
        assert!(diagnosis.detail.ends_with(
            " Windows' paging file is full: close other programs, let Windows manage the page file size, or restart the PC."
        ));
        // Without the Windows markers the detail is unchanged.
        let plain = diagnose(
            "# There is insufficient memory for the Java Runtime Environment to continue.\n# Native memory allocation (mmap) failed to map 1 bytes.",
        )
        .unwrap();
        assert!(!plain.detail.contains("paging file"));

        let report = Report::build(
            "1.21.11",
            "Fabric",
            "Minecraft crashed in native code",
            &[PAGING_FILE_LOG],
            &[],
            None,
            None,
        );
        assert_eq!(report.title, MEMORY_TITLE);
        let first = report
            .log
            .split_once("---- first error ----\n")
            .unwrap()
            .1
            .lines()
            .next()
            .unwrap();
        assert!(
            first.starts_with("# Native memory allocation (mmap) failed"),
            "{first}"
        );
        assert!(!first.contains("SignedJWT") && !first.contains("pack metadata"));

        // A native exit without memory lines is still a native crash.
        let native = "[Arctic diagnostics] process ended after 5 ms; exit code -1073740791 (0xC0000409; STATUS_STACK_BUFFER_OVERRUN / fail-fast); pid=1";
        assert_eq!(
            native_diagnosis(native).unwrap().0.title,
            "Minecraft crashed in native code"
        );
        assert_eq!(title(native), "Minecraft crashed in native code");
    }

    #[test]
    fn the_crash_reports_get_the_right_explanation() {
        // #01: Java couldn't get the 32 GB it was told to take.
        assert_eq!(
            title("OpenJDK 64-Bit Server VM warning: INFO: os::commit_memory(0x0, 34359738368, 0) failed; error='...' (DOS error/errno=1455)
# There is insufficient memory for the Java Runtime Environment to continue.
# Native memory allocation (mmap) failed to map 34359738368 bytes. Error detail: G1 virtual space"),
            "Not enough memory for the memory setting"
        );
        // #17-21: a thread's stack, not the heap.
        assert_eq!(
            title("java.lang.OutOfMemoryError: Out of stack space."),
            "The game ran out of stack space"
        );
        // #03, #09-16, #04: VulkanMod and its driver.
        assert_eq!(
            title(
                "java.lang.RuntimeException: Failed to create swap chain: VK_ERROR_INITIALIZATION_FAILED\n\tat net.vulkanmod.vulkan.Vulkan.init(Vulkan.java:1)"
            ),
            "VulkanMod crashed"
        );
        // #1034: the game's own Vulkan renderer (26.x) without VulkanMod is the driver, not VulkanMod.
        let own = "Caused by: com.mojang.renderpearl.api.device.GpuDeviceLossException: VK_ERROR_DEVICE_LOST: Failed to wait for semaphore\n\tat knot//com.mojang.renderpearl.backend.vulkan.VulkanUtils.crashIfFailure(VulkanUtils.java:37)";
        let d = diagnose(own).unwrap();
        assert_eq!(d.title, "The graphics driver failed");
        assert!(
            d.detail.contains("VK_ERROR_DEVICE_LOST") && d.mods.is_empty(),
            "{d:?}"
        );
        let d = diagnose("java.lang.RuntimeException: Failed to create swap chain: VK_ERROR_INITIALIZATION_FAILED\n\tBackend API: Vulkan 1.4.354, AMD\n\tat net.vulkanmod.vulkan.Vulkan.init(Vulkan.java:1)").unwrap();
        assert!(
            d.detail.contains("used the AMD graphics card"),
            "{}",
            d.detail
        );
        assert_eq!(
            title(
                "java.lang.NullPointerException: Cannot invoke \"x\"
	at net.vulkanmod.render.chunk.WorldRenderer.allChanged(WorldRenderer.java:1)"
            ),
            "VulkanMod crashed"
        );
        // The heap really full is still about memory.
        assert_eq!(
            title("java.lang.OutOfMemoryError: Java heap space"),
            "Minecraft ran out of memory"
        );
    }

    #[test]
    fn crash_517_names_the_damaged_library_and_requests_repair() {
        let log = include_str!("../tests/fixtures/crash-517-corrupt-library.log");
        let diagnosis =
            crate::crash_conflicts::diagnose_exit_in(log, 1, Path::new("mods")).unwrap();
        assert_eq!(diagnose(log), Some(diagnosis.clone()));
        assert_eq!(diagnosis.title, "A game file was damaged");
        assert_eq!(
            diagnosis.detail,
            "Minecraft couldn't read log4j-core-2.22.1.jar. Arctic will re-download it on the next launch."
        );
        assert!(diagnosis.repair);
    }

    #[test]
    fn damaged_jar_advice_depends_on_where_the_jar_is_installed() {
        let trace = |path, cause| {
            format!(
                "java.io.IOException: error reading {path}\n\tat loader.read(Loader.java:1)\nCaused by: java.util.zip.ZipException: {cause}"
            )
        };
        let version = trace(
            "/portable data/shared/versions/1.8.9/1.8.9.jar",
            "invalid LOC header (bad signature)",
        );
        let diagnosis = diagnose(&version).unwrap();
        assert!(diagnosis.detail.contains("1.8.9.jar"));
        assert!(diagnosis.repair);

        for path in [
            r"C:\game\profiles\p\instances\i\minecraft\mods\Example Mod.jar",
            "/custom game/mods/Example Mod.jar",
        ] {
            let report = trace(path, "zip file is empty");
            let diagnosis = crate::crash_conflicts::diagnose_exit_in(
                &report,
                1,
                Path::new("/custom game/mods"),
            )
            .unwrap();
            assert_eq!(diagnosis.title, "A game file was damaged");
            assert!(diagnosis.detail.contains("Example Mod.jar"));
            assert!(diagnosis.detail.contains("Re-download this mod"));
            assert!(!diagnosis.repair);
        }

        for report in [
            trace("/unrelated/libraries/example.jar", "zip END header not found"),
            trace("/data/shared/libraries/example.jar", "unrelated ZIP error"),
            "java.io.IOException: error reading /data/shared/libraries/example.jar\nOther failure\nCaused by: java.util.zip.ZipException: zip file is empty".into(),
        ] {
            assert!(damaged_jar_diagnosis(&report, None).is_none());
        }
    }

    #[test]
    fn fabric_remap_cache_zip_error_is_diagnosed() {
        const LOG: &str = include_str!("../tests/fixtures/crash-1155-fabric-remap-cache.log");
        let diagnosis = diagnose(LOG).unwrap();
        assert_eq!(diagnosis.title, "Fabric's remapped game cache is damaged");
        assert!(diagnosis.detail.contains("press Play again"));
        assert!(!diagnosis.repair);
        for dir in ["remappedJars", "processedMods"] {
            for (sep, reason) in [
                ("/", "java.util.zip.ZipException: zip END header not found"),
                (
                    "\\",
                    "java.util.zip.ZipException: invalid LOC header (bad signature)",
                ),
                ("/", "java.util.zip.ZipException: zip file is empty"),
            ] {
                let path = format!("/home/u/instances/x/minecraft/.fabric/{dir}/a/b.jar")
                    .replace('/', sep);
                let one = format!("java.io.IOException: error opening {path}: {reason}\n");
                assert_eq!(
                    diagnose(&one).unwrap().title,
                    "Fabric's remapped game cache is damaged"
                );
                let two = format!(
                    "java.io.IOException: error reading {path}\nCaused by: {reason}\n\tat java.base/java.util.zip.ZipFile.<init>(ZipFile.java:1)\n"
                );
                assert_eq!(
                    diagnose(&two).unwrap().title,
                    "Fabric's remapped game cache is damaged"
                );
            }
        }
        // Quilt's caches (current and older layout), Windows and Unix separators.
        for base in ["/g/.cache/quilt_loader", "/g/.quilt_loader"] {
            for dir in ["remappedJars", "processedMods"] {
                for sep in ["/", "\\"] {
                    let path = format!("{base}/{dir}/v/a.jar").replace('/', sep);
                    let log = format!(
                        "java.io.IOException: error reading {path}\nCaused by: java.util.zip.ZipException: zip END header not found\n"
                    );
                    let d = diagnose(&log).unwrap();
                    assert_eq!(d.title, "The loader's remapped game cache is damaged");
                    assert!(d.detail.contains("press Play again") && !d.repair);
                }
            }
        }
        assert!(fabric_cache_diagnosis("error opening /g/.cache/other/remappedJars/v/a.jar: java.util.zip.ZipException: zip END header not found").is_none());
        // The zip error may sit up to 8 stack-trace lines below the "error reading" line...
        let frames = "\tat a.b.C.d(C.java:1)\n".repeat(6);
        let deep = format!(
            "java.io.IOException: error reading /g/.fabric/remappedJars/v/a.jar\n{frames}Caused by: java.util.zip.ZipException: zip END header not found\n"
        );
        assert!(fabric_cache_diagnosis(&deep).is_some());
        // ...but not past an unrelated, non-continuation line.
        let unrelated = "java.io.IOException: error reading /g/.fabric/remappedJars/v/a.jar\nSomething else failed\nCaused by: java.util.zip.ZipException: zip END header not found\n";
        assert!(fabric_cache_diagnosis(unrelated).is_none());
        // Unrelated paths and non-zip failures stay unclaimed by this rule.
        assert!(
            fabric_cache_diagnosis(
                "error opening /x/mods/a.jar: java.util.zip.ZipException: zip END header not found"
            )
            .is_none()
        );
        assert!(fabric_cache_diagnosis("error opening /x/.fabric/remappedJars/v/a.jar: java.io.IOException: Access is denied").is_none());
        // Existing damaged-file diagnoses still win for their own cases.
        let shared = "java.io.IOException: error reading /data/shared/libraries/example.jar: java.util.zip.ZipException: zip END header not found\n";
        assert_eq!(diagnose(shared).unwrap().title, "A game file was damaged");
        assert!(diagnose(shared).unwrap().repair);
    }

    #[test]
    fn damaged_vanilla_jar_remap_failure_requests_repair() {
        let log = "java.lang.RuntimeException: error remapping game jars [C:\\Users\\p\\AppData\\Local\\ArcticLauncher\\shared\\versions\\1.21.11\\1.21.11.jar]\nCaused by: java.io.IOException: invalid manifest format (line 35012)\n\tat java.base/java.util.jar.Manifest.read(Manifest.java:1)\n\tat net.fabricmc.loader.impl.lib.tinyremapper.MetaInfFixer.transform(MetaInfFixer.java:1)\nIncomplete remapped file found!\nFabric is preparing JARs on first launch\n";
        let diagnosis = diagnose(log).unwrap();
        assert_eq!(diagnosis.title, "A game file was damaged");
        assert!(diagnosis.repair);
        assert!(diagnosis.detail.contains("next time you press Play"));
        // Other remap failures stay unclaimed.
        assert!(
            damaged_game_jar_diagnosis(
                "error remapping game jars [/x/versions/1/1.jar]\nOutOfMemory"
            )
            .is_none()
        );
    }

    #[test]
    fn damaged_library_jar_without_a_path_requests_repair() {
        let log = "[main/ERROR]: Could not execute entrypoint stage 'main' due to errors, provided by 'fabric-recipe-api-v1'!\njava.lang.RuntimeException: Failed to load class file for 'io.netty.util.internal.shaded.org.jctools.queues.QueueProgressIndicators'\n\tat net.fabricmc.loader.impl.launch.knot.KnotClassDelegate.getRawClassByteArray(KnotClassDelegate.java:1)\nCaused by: java.util.zip.ZipException: ZipFile invalid LOC header (bad signature)\n\tat java.base/java.util.zip.ZipFile$ZipFileInputStream.initDataOffset(ZipFile.java:1)\njava.lang.ExceptionInInitializerError\nCaused by: java.lang.NoClassDefFoundError: Could not initialize class io.netty.buffer.ByteBufUtil\n";
        let diagnosis = diagnose(log).unwrap();
        assert_eq!(diagnosis.title, "A game file was damaged");
        assert!(diagnosis.repair);
        assert!(!diagnosis.title.contains("different version"));
        assert!(!diagnosis.detail.contains("different version"));
    }

    #[test]
    fn slimmed_out_loot_v3_is_not_blamed_on_a_missing_fabric_api() {
        let log = "[main/ERROR]: Minecraft has crashed!\nnet.fabricmc.loader.impl.FormattedException: java.lang.RuntimeException: Could not execute entrypoint stage 'main' due to errors, provided by 'example' at 'example.Main'!\nCaused by: java.lang.NoClassDefFoundError: net/fabricmc/fabric/api/loot/v3/LootTableEvents\n    at example.Main.onInitialize(Main.java:1)\nCaused by: java.lang.ClassNotFoundException: net.fabricmc.fabric.api.loot.v3.LootTableEvents";
        let diagnosis = diagnose(log).unwrap();
        assert!(!diagnosis.detail.contains("missing or too old"));
        assert!(!diagnosis.title.contains("needs Fabric API"));
        assert!(diagnosis.detail.contains("Arctic restores"));
    }

    #[test]
    fn missing_loader_entrypoints_request_repair_before_the_loader_starts() {
        for (class, loader) in [
            ("net.fabricmc.loader.launch.knot.KnotClient", "Fabric"),
            ("org.quiltmc.loader.impl.launch.knot.KnotClient", "Quilt"),
            (
                "cpw.mods.bootstraplauncher.BootstrapLauncher",
                "Forge/NeoForge",
            ),
            ("cpw.mods.modlauncher.Launcher", "Forge/NeoForge"),
            ("net.minecraft.launchwrapper.Launch", "Forge"),
        ] {
            for prefix in [
                "Error: Could not find or load main class",
                "java.lang.ClassNotFoundException:",
            ] {
                let diagnosis = diagnose(&format!("{prefix} {class}\n(exit code 1)")).unwrap();
                assert_eq!(
                    diagnosis.title,
                    format!("A game file was damaged (the {loader} loader)")
                );
                assert!(diagnosis.repair);
            }
        }
        // A malformed Java argument or a mod's missing class is not evidence of a damaged loader.
        assert!(diagnose("Error: Could not find or load main class Forge").is_none());
        assert!(diagnose("Error: Could not find or load main class com.example.Mod").is_none());
    }

    #[test]
    fn loader_class_missing_under_winlator_is_not_blamed_on_a_damaged_file() {
        // Crash #893 (1.11.2): Windows build run through Winlator on Android, Turnip Adreno driver.
        let log = "[Arctic] Launching Fabric 1.11.2 as Player\nGPU: Turnip Adreno (TM) 740\nWINEPREFIX=/data/data/com.winlator/files/rootfs/home/xuser/.wine\nlibrary check: 42 checksummed (0 unchanged since an earlier check), 0 fetched again\nError: Could not find or load main class net.fabricmc.loader.launch.knot.KnotClient\n(exit code 1)";
        let d = diagnose(log).unwrap();
        assert_eq!(d.title, "Running under Wine/Winlator isn't supported");
        assert!(!d.repair);
        assert!(!d.detail.contains("damaged"), "{}", d.detail);
        assert!(d.detail.contains("KnotClient"));
    }

    #[test]
    fn a_native_android_adreno_log_is_not_wine() {
        let log = "GPU: Turnip Adreno (TM) 740\nlibrary check: 42 checksummed (0 unchanged since an earlier check), 1 fetched again\nError: Could not find or load main class net.fabricmc.loader.launch.knot.KnotClient";
        assert!(!under_wine(log));
        assert_ne!(diagnose(log).unwrap().title, WINE_TITLE);
        assert!(under_wine("com.winlator launching"));
    }

    #[test]
    fn only_the_current_launchs_library_check_counts() {
        let old = "──── Launching Fabric 1.21 (1.21) as A ────\nlibrary check: 42 checksummed (0 unchanged since an earlier check), 0 fetched again\n";
        let new = "──── Launching Fabric 1.21 (1.21) as A ────\nlibrary check: 42 checksummed (0 unchanged since an earlier check), 3 fetched again\n";
        assert!(!files_verified(&format!("{old}{new}")));
        assert!(files_verified(&format!("{new}{old}")));
    }

    #[test]
    fn verified_files_are_never_called_damaged() {
        let log = "library check: 42 checksummed (0 unchanged since an earlier check), 0 fetched again\nError: Could not find or load main class net.fabricmc.loader.launch.knot.KnotClient";
        let d = diagnose(log).unwrap();
        assert!(!d.repair);
        assert!(!d.title.contains("damaged"), "{}", d.title);
        assert!(!d.detail.contains("Arctic will repair"));
        // A check that did fetch something again still points at a damaged file.
        let log = "library check: 42 checksummed (0 unchanged since an earlier check), 1 fetched again\nError: Could not find or load main class net.fabricmc.loader.launch.knot.KnotClient";
        assert!(diagnose(log).unwrap().repair);
    }

    fn fabric_log(mods: usize, body_lines: usize) -> String {
        let mut log = String::from(
            "[12:00:00] [main/INFO]: Loading Minecraft 1.21.11 with Fabric Loader 0.18.1\n",
        );
        log.push_str(&format!("[12:00:01] [main/INFO]: Loading {mods} mods:\n"));
        for i in 0..mods {
            log.push_str(&format!("\t- mod{i} 1.0.{i}\n"));
        }
        log.push_str("[12:00:02] [main/INFO]: Setting user: Player\n");
        for i in 0..body_lines {
            log.push_str(&format!("[12:01:00] [Render thread/INFO]: body line {i}\n"));
        }
        log
    }

    #[test]
    fn a_small_log_is_sent_unchanged() {
        let log = fabric_log(3, 5);
        assert_eq!(head_tail(&log, 16 * 1024), log);
        assert!(!scrubbed_log_head_tail(&log, 16 * 1024).contains("cut from the middle"));
    }

    #[test]
    fn a_big_log_keeps_the_header_a_marker_and_the_end() {
        let log = fabric_log(5, 3000);
        let sent = head_tail(&log, 16 * 1024);
        assert!(sent.len() <= 16 * 1024, "{}", sent.len());
        assert!(sent.starts_with("[12:00:00] [main/INFO]: Loading Minecraft 1.21.11 with Fabric"));
        assert!(sent.contains("Loading 5 mods:\n\t- mod0 1.0.0\n"));
        assert!(sent.contains("\t- mod4 1.0.4\n--- "));
        assert!(sent.contains("KB cut from the middle ---\n"));
        assert!(sent.ends_with("body line 2999\n"));
        // The cut is on line boundaries and the early body is gone.
        assert!(!sent.contains("body line 0\n"));
        assert!(
            sent.lines()
                .all(|l| l.starts_with("[12:") || l.starts_with('\t') || l.starts_with("---"))
        );
    }

    #[test]
    fn the_header_ends_after_the_mod_list() {
        let log = fabric_log(4, 10);
        let header = log_header(&log);
        assert!(header.ends_with("\t- mod3 1.0.3\n"), "{header}");
        assert!(!header.contains("Setting user"));
        // A Quilt-style list with nested entries and one mod.
        let quilt = "a\n[main/INFO]: Loading 1 mod:\n - x 1\n   - y 2\nnext\n";
        assert_eq!(
            log_header(quilt),
            "a\n[main/INFO]: Loading 1 mod:\n - x 1\n   - y 2\n"
        );
        // No mod list: the first lines only.
        let plain: String = (0..100).map(|i| format!("line {i}\n")).collect();
        assert_eq!(log_header(&plain).lines().count(), LOG_HEADER_PLAIN_LINES);
        // A line that merely mentions loading mods is not a list.
        assert_eq!(
            log_header("Loading mods: none\nx\n"),
            "Loading mods: none\nx\n"
        );
    }

    #[test]
    fn the_header_is_capped() {
        let log = fabric_log(1000, 10);
        let header = log_header(&log);
        assert!(header.len() <= LOG_HEADER_MAX);
        assert!(header.ends_with('\n') && header.contains("Loading 1000 mods:"));
        assert!(!header.contains("mod999"));
        let sent = head_tail(&fabric_log(1000, 3000), 16 * 1024);
        assert!(sent.len() <= 16 * 1024);
        assert!(sent.contains("Loading 1000 mods:") && sent.ends_with("body line 2999\n"));
        // One enormous first line is cut rather than sent whole.
        assert!(log_header(&"x".repeat(50_000)).len() <= LOG_HEADER_MAX);
    }

    #[test]
    fn a_token_in_the_header_is_hidden() {
        let mut log = fabric_log(2, 3000);
        log = log.replacen(
            "[12:00:02] [main/INFO]: Setting user: Player\n",
            "[12:00:02] [main/INFO]: Setting user: Player\n[12:00:02] [main/INFO]: (Session ID is token:abc123def456ghi789jkl012mno345pqr678stu901vwx234,uuid)\nLaunch --accessToken abc123secretvalue999 --uuid 11111111-2222-3333-4444-555555555555 mail me@example.com from 203.0.113.7\n",
            1,
        );
        let sent = head_tail(
            &scrub(
                &log,
                &Own {
                    home: None,
                    user: None,
                },
            ),
            16 * 1024,
        );
        assert!(sent.contains("Loading 2 mods:"));
        for secret in [
            "abc123def456",
            "abc123secretvalue999",
            "11111111-2222",
            "me@example.com",
            "203.0.113.7",
        ] {
            assert!(!sent.contains(secret), "{secret} leaked: {sent}");
        }
    }

    #[test]
    fn the_start_of_latest_log_is_added_when_the_run_log_lost_it() {
        let dir = std::env::temp_dir().join(format!("arctic-loghdr-{}", std::process::id()));
        std::fs::create_dir_all(dir.join("logs")).unwrap();
        let start = SystemTime::now() - std::time::Duration::from_secs(60);
        std::fs::write(dir.join("logs").join("latest.log"), fabric_log(3, 50)).unwrap();
        let tail = "[12:01:00] [Render thread/INFO]: body line 40\n";
        let sent = with_latest_log_header(tail, &dir, start);
        assert!(sent.starts_with("[12:00:00] [main/INFO]: Loading Minecraft 1.21.11"));
        assert!(sent.contains("\t- mod2 1.0.2") && sent.ends_with(tail));
        // Already there: unchanged.
        let full = fabric_log(3, 5);
        assert_eq!(with_latest_log_header(&full, &dir, start), full);
        // A latest.log from a previous run is not used.
        let later = SystemTime::now() + std::time::Duration::from_secs(3600);
        assert_eq!(with_latest_log_header(tail, &dir, later), tail);
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn a_cookie_request_decode_error_says_the_server_version_differs() {
        let log = "[12:00:05] [Netty Client IO #0/ERROR]: Failed to decode packet 'clientbound/minecraft:cookie_request'\nio.netty.handler.codec.DecoderException: Failed to decode packet 'clientbound/minecraft:cookie_request'\n\tat net.minecraft.network.PacketDecoder.decode(PacketDecoder.java:41)\n";
        let d = diagnose(log).unwrap();
        assert_eq!(d.title, COOKIE_REQUEST_TITLE);
        assert_eq!(d.detail, COOKIE_REQUEST_DETAIL);
        // Other decoder errors, and other packets, are not this.
        for other in [
            "io.netty.handler.codec.DecoderException: Failed to decode packet 'clientbound/minecraft:level_chunk_with_light'",
            "io.netty.handler.codec.DecoderException: java.io.IOException: Packet 0/9 was larger than I expected",
            "Received cookie_request from the server",
        ] {
            assert!(
                diagnose(other).is_none_or(|d| d.title != COOKIE_REQUEST_TITLE),
                "{other}"
            );
        }
    }

    #[test]
    fn a_launch_line_only_log_gets_the_latest_log_tail_without_secrets() {
        let dir = std::env::temp_dir().join(format!("arctic-sendlog-{}", std::process::id()));
        std::fs::create_dir_all(dir.join("logs")).unwrap();
        let start = SystemTime::now() - std::time::Duration::from_secs(60);
        let mut latest = String::from("[main/INFO]: Setting user: Player\n");
        latest.push_str("[Render thread/INFO]: Session ID is token:abc123def456ghi789jkl012mno345pqr678stu901vwx234,uuid\n");
        for i in 0..500 {
            latest.push_str(&format!("[main/INFO]: line {i}\n"));
        }
        std::fs::write(dir.join("logs").join("latest.log"), &latest).unwrap();
        let sent = with_latest_log_tail("Launching Fabric 1.21.11 as NAME", &dir, start);
        assert!(sent.starts_with("Launching Fabric 1.21.11 as NAME"));
        assert!(sent.contains("only the launch line"));
        assert!(sent.contains("last 400 lines"));
        assert!(sent.contains("line 499") && sent.contains("line 100"));
        assert!(!sent.contains("line 99\n"));
        // A real log is left alone.
        let real = "a\nb\nc\nd";
        assert_eq!(with_latest_log_tail(real, &dir, start), real);
        // Tokens in the added part are taken out like in any other shared log.
        std::fs::write(
            dir.join("logs").join("latest.log"),
            "[main/INFO]: Session ID is token:abc123def456ghi789jkl012mno345pqr678stu901vwx234,uuid\nnext\n",
        )
        .unwrap();
        let scrubbed = scrubbed_shared_log(
            &with_latest_log_tail("Launching Fabric 1.21.11 as NAME", &dir, start),
            100_000,
        );
        assert!(scrubbed.contains("next"));
        assert!(!scrubbed.contains("abc123def456"), "{scrubbed}");
        // A latest.log from before this run started is not attached.
        let later = SystemTime::now() + std::time::Duration::from_secs(3600);
        assert_eq!(
            with_latest_log_tail("Launching Fabric 1.21.11 as NAME", &dir, later),
            "Launching Fabric 1.21.11 as NAME"
        );
        // No latest.log: the text stays as it is.
        let _ = std::fs::remove_dir_all(&dir);
        assert_eq!(with_latest_log_tail("Launching", &dir, start), "Launching");
    }

    #[test]
    fn a_missing_loader_class_requests_a_library_check() {
        // Crash report #22: Fabric's Mixin bootstrap, before any mod ran.
        let log = "[main/ERROR] Uncaught exception in thread \"main\"
    java.lang.NoClassDefFoundError: org/spongepowered/asm/mixin/throwables/MixinError
    	at net.fabricmc.loader.impl.launch.FabricMixinBootstrap.init(FabricMixinBootstrap.java:59)
    Caused by: java.lang.ClassNotFoundException: org.spongepowered.asm.mixin.throwables.MixinError";
        let d = diagnose(log).unwrap();
        assert_eq!(d.title, "A game library couldn't be loaded");
        assert!(d.repair);
        assert!(
            d.detail
                .contains("org.spongepowered.asm.mixin.throwables.MixinError"),
            "{}",
            d.detail
        );
        // A mod's own class missing is still about the mod.
        let d = diagnose("java.lang.NoClassDefFoundError: com/example/coolmod/Thing").unwrap();
        assert_eq!(d.title, "A mod is for a different version");
        assert!(!d.repair);
    }

    #[test]
    fn crash_378_names_entityculling_and_the_missing_fabric_api_module() {
        let exception = r"[main/ERROR]: Minecraft has crashed!
net.fabricmc.loader.impl.FormattedException: java.lang.RuntimeException: Could not execute entrypoint stage 'client' due to errors, provided by 'entityculling' at 'dev.tr7zw.entityculling.EntityCullingMod'!
Caused by: java.lang.NoClassDefFoundError: net/fabricmc/fabric/api/client/event/lifecycle/v1/ClientTickEvents
    at dev.tr7zw.entityculling.EntityCullingMod.initModloader(EntityCullingMod.java:23)
Caused by: java.lang.ClassNotFoundException: net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents";
        let log = format!(
            r#"launching Minecraft --gameDir "C:\Arctic Launcher\profiles\default\instances\vanilla\minecraft"
[main/INFO]: Loading Minecraft 1.16 with Fabric Loader 0.20.1
[main/INFO]: Loading 8 mods:
    - entityculling 1.5.2
    - fabric 0.13.1+build.370-1.16
       |-- fabric-api-base 0.1.3+12a8474c7c
       \-- fabric-key-binding-api-v1 1.0.0+e16a97747c
    - fabricloader 0.20.1
       \-- mixinextras 0.5.5
    - java 8
    - minecraft 1.16
{exception}"#
        );
        let (d, matched) = diagnose_match(&log, None).unwrap();
        assert_eq!(d.title, "EntityCulling needs Fabric API's lifecycle events");
        assert_eq!(d.mods, ["entityculling"]);
        assert!(d.detail.contains("fabric-lifecycle-events-v1"));
        assert!(d.detail.contains("missing or too old"));
        assert!(d.detail.contains("Arctic installed EntityCulling"));
        assert!(matched.contains("NoClassDefFoundError"));

        let other_instance = exception.replace(
            "java.lang.NoClassDefFoundError: net/fabricmc/fabric/api/client/event/lifecycle/v1/ClientTickEvents",
            "java.lang.ClassNotFoundException: net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents",
        );
        let d = diagnose(&other_instance).unwrap();
        assert_eq!(d.title, "EntityCulling needs Fabric API's lifecycle events");
        assert!(!d.detail.contains("Arctic installed"));
        assert!(
            diagnose("[main/WARN]: java.lang.ClassNotFoundException: net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents")
                .is_none()
        );
    }

    const CRASH_1183: &str = include_str!("../tests/fixtures/crash-1183-uranium-fabric-api.log");

    fn without_fabric_api(log: &str) -> String {
        log.lines()
            .filter(|l| !l.contains("fabric-api") && !l.contains("fabric_api"))
            .collect::<Vec<_>>()
            .join("\n")
    }

    #[test]
    fn crash_1183_blames_the_outdated_mod_not_a_missing_fabric_api() {
        let d = diagnose(CRASH_1183).unwrap();
        assert_eq!(d.title, "Uranium 1.0.0 is for an older Minecraft version");
        assert_eq!(
            d.detail,
            "Uranium 1.0.0 was made for an older Minecraft version and uses a Fabric API part that no longer exists. Update or remove it."
        );
        assert_eq!(d.mods, ["uranium"]);
        for text in [&d.title, &d.detail] {
            assert!(!text.contains("needs Fabric API"));
            assert!(!text.contains("missing or too old"));
            assert!(!text.contains('\u{2014}') && !text.contains('\u{2013}'));
        }
    }

    #[test]
    fn crash_1183_without_fabric_api_still_needs_fabric_api() {
        let d = diagnose(&without_fabric_api(CRASH_1183)).unwrap();
        assert!(d.title.contains("needs Fabric API"), "{}", d.title);
        assert!(d.title.starts_with("Uranium"), "{}", d.title);
        assert!(d.detail.contains("missing or too old"));
        assert_eq!(d.mods, ["uranium"]);
    }

    #[test]
    fn outdated_fabric_api_user_without_a_known_mod_falls_back() {
        let log = "---- full mod list (id version) ----\nfabric-api 0.141.7+1.21.11\nfabric-api-base 1.0.5\n\n---- crash report ----\nCaused by: java.lang.NoClassDefFoundError: net/fabricmc/fabric/api/client/rendering/v1/WorldRenderEvents\n";
        let d = diagnose(log).unwrap();
        assert_eq!(d.title, "A mod is for an older Minecraft version");
        assert_eq!(
            d.detail,
            "A mod was made for an older Minecraft version and uses a Fabric API part that no longer exists. Update or remove it."
        );
        assert!(d.mods.is_empty());
    }

    #[test]
    fn quilted_fabric_api_counts_as_fabric_api_present() {
        let log = CRASH_1183.replace("fabric-api 0.141.7+1.21.11", "quilted_fabric_api 11.0.0");
        let log = log
            .lines()
            .filter(|l| !l.contains("fabric-api-0.141"))
            .collect::<Vec<_>>()
            .join("\n");
        let d = diagnose(&log).unwrap();
        assert_eq!(d.title, "Uranium 1.0.0 is for an older Minecraft version");
    }

    #[test]
    fn partial_fabric_api_missing_a_module_keeps_the_module_diagnosis() {
        let log = CRASH_1183
            .replace(
                "net/fabricmc/fabric/api/client/rendering/v1/WorldRenderEvents",
                "net/fabricmc/fabric/api/client/event/lifecycle/v1/ClientTickEvents",
            )
            .replace(
                "net.fabricmc.fabric.api.client.rendering.v1.WorldRenderEvents",
                "net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents",
            )
            .lines()
            .filter(|l| !l.contains("fabric-lifecycle-events-v1"))
            .collect::<Vec<_>>()
            .join("\n");
        let d = diagnose(&log).unwrap();
        assert!(
            d.title.contains("needs Fabric API's lifecycle events"),
            "{}",
            d.title
        );
    }

    #[test]
    fn crash_488_points_quickthrow_at_its_missing_library() {
        let report = "---- Minecraft Crash Report ----\n\n\
            Description: Initializing game\n\n\
            java.lang.RuntimeException: Could not execute entrypoint stage 'client' due to errors, provided by 'quickthrow' at 'com.iamdeath.quickthrow.QuickThrowClient'!\n\
            \tat net.fabricmc.loader.impl.FabricLoaderImpl.invokeEntrypoints(FabricLoaderImpl.java:416)\n\
            Caused by: java.lang.NoClassDefFoundError: com/death/core/DeathCoreApi\n\
            \tat knot//com.iamdeath.quickthrow.QuickThrowClient.onInitializeClient(QuickThrowClient.java:42)\n\
            \t... 6 more\n\
            Caused by: java.lang.ClassNotFoundException: com.death.core.DeathCoreApi\n\
            \tat net.fabricmc.loader.impl.launch.knot.KnotClassLoader.loadClass(KnotClassLoader.java:119)\n\n\
            -- System Details --\n\
            \tFabric Mods:\n\
            \t\tfabric-api: Fabric API 0.161.0+26.2\n\
            \t\tquickthrow: QuickThrow 1.0.0\n";
        let (d, matched) = diagnose_match(report, None).unwrap();
        assert_eq!(d.title, "QuickThrow needs DeathCore");
        assert_eq!(d.mods, ["quickthrow"]);
        assert!(d.detail.contains("com.death.core.DeathCoreApi"));
        assert!(
            d.detail
                .contains("Install a compatible version of DeathCore")
        );
        assert!(d.detail.contains("remove QuickThrow"));
        assert!(!d.repair);
        assert!(matched.ends_with("NoClassDefFoundError: com/death/core/DeathCoreApi"));

        let dotted_only = report.replace(
            "Caused by: java.lang.NoClassDefFoundError: com/death/core/DeathCoreApi\n",
            "",
        );
        assert_eq!(diagnose(&dotted_only).unwrap(), d);
        for report in [
            report
                .replace("com/death/core/", "com/iamdeath/quickthrow/api/")
                .replace("com.death.core.", "com.iamdeath.quickthrow.api."),
            format!(
                "{}\t\tcloth-config: Cloth Config 1.0.0\n",
                report
                    .replace("com/death/core/DeathCoreApi", "me/shedaniel/clothconfig2/MissingClass")
                    .replace("com.death.core.DeathCoreApi", "me.shedaniel.clothconfig2.MissingClass"),
            ),
            format!("{report}\t\tdeath_core: DeathCore 1.0.0\n"),
            report.replace(
                "Caused by: java.lang.NoClassDefFoundError",
                "\njava.lang.RuntimeException: An unrelated failure\nCaused by: java.lang.NoClassDefFoundError",
            ),
        ] {
            assert_eq!(diagnose(&report).unwrap().title, "A mod is for a different version");
        }

        // A provider's jar can own the package even when its mod ID gives no clue.
        let mods = tempfile::tempdir().unwrap();
        let file = std::fs::File::create(mods.path().join("library.jar")).unwrap();
        let mut jar = zip::ZipWriter::new(file);
        let options = zip::write::SimpleFileOptions::default();
        jar.start_file("fabric.mod.json", options).unwrap();
        std::io::Write::write_all(
            &mut jar,
            br#"{"id":"library","name":"Library","version":"1.0.0"}"#,
        )
        .unwrap();
        jar.start_file("com/death/core/OtherClass.class", options)
            .unwrap();
        jar.finish().unwrap();
        assert_eq!(
            diagnose_with_java(report, None, mods.path(), &[])
                .unwrap()
                .title,
            "A mod is for a different version"
        );
    }

    #[test]
    fn missing_fabric_dependencies_are_named() {
        let log = "Incompatible mods found!\n\
            - Mod 'Sodium Extra' (sodium-extra) 0.5.4 requires any version of fabric-api, which is missing!\n\
            - Mod 'Mod Menu' (modmenu) 9.0 requires version 0.90.0 or later of fabric-api, which is missing!\n\
            - Mod 'Other' (other) 1.0 requires any version of cloth-config, which is missing!";
        let d = diagnose(log).unwrap();
        assert_eq!(d.mods, ["fabric-api", "cloth-config"]);
        assert!(d.detail.contains("Sodium Extra"));
    }

    const CONNECTOR_RESOLUTION: &str = "[FabricLoader/Resolution]: Immediate reason: [HARD_DEP_NO_CANDIDATE betterend 4.0.11 {depends bclib @ [3.0.x]}, ROOT_FORCELOAD_SINGLE betterend 4.0.11]
[FabricLoader/Resolution]: Reason: [HARD_DEP betterend 4.0.11 {depends bclib @ [3.0.x]}]
[FabricLoader/Resolution]: Fix: add [], remove [], replace [[betterend 4.0.11] -> add:betterend 1 ([(-∞,∞)])]";

    // Report #279: Sodium breaks every VulkanMod version; Not Enough Vulkan's dependency is met.
    const VULKAN_SODIUM_CONFLICT: &str = "[main/INFO] Immediate reason: [HARD_DEP not-enough-vulkan 1.6.2+mc1.21.11 {depends vulkanmod @ [>=0.6.3]}, NEG_HARD_DEP sodium 0.8.14+mc1.21.11 {breaks vulkanmod @ [*]}, ROOT_FORCELOAD_SINGLE not-enough-vulkan 1.6.2+mc1.21.11, ROOT_FORCELOAD_SINGLE sodium 0.8.14+mc1.21.11]
[main/INFO] Reason: [NEG_HARD_DEP sodium 0.8.14+mc1.21.11 {breaks vulkanmod @ [*]}]
[main/INFO] Fix: add [], remove [], replace [[sodium 0.8.14+mc1.21.11] -> add:sodium 1 ([[0.8.7-,∞)])]
[main/ERROR] Incompatible mods found!
    net.fabricmc.loader.impl.FormattedException: Some of your mods are incompatible with the game or each other!
    A potential solution has been determined, this may resolve your problem:
    \t - Replace mod 'Sodium' (sodium) 0.8.14+mc1.21.11 with version 0.8.7- or later that is compatible with:
    \t\t - vulkanmod 0.6.8+1.21.11
    More details:
    \t - Mod 'Sodium' (sodium) 0.8.14+mc1.21.11 is incompatible with any version of mod 'VulkanMod' (vulkanmod), yet a conflicting version is present: 0.6.8+1.21.11!";

    // Crash #1239 (scrubbed): Arctic left VulkanMod out because of Sodium, Beryl needs it, and
    // Fabric Language Kotlin needs a newer Fabric Loader than the instance has.
    const LEFT_OUT_VULKAN: &str = "[   10.00s] [INFO] Launching test-instance (26.1.2) as brksfrb
[  476.08s] [WARN] YL57xq9U: no version fits with it; leaving it out
[  476.52s] [WARN] vulkanmod was left out: it can't run with sodium on Minecraft 26.1.2. These mods need vulkanmod and may not start: beryl.
Loading Minecraft 26.1.2 with Fabric Loader 0.19.2
Mod resolution failed
Immediate reason: [HARD_DEP_NO_CANDIDATE beryl 0.2.1-alpha {depends vulkanmod @ [>=0.6.7]}, ROOT_FORCELOAD_SINGLE beryl 0.2.1-alpha]
Reason: [HARD_DEP beryl 0.2.1-alpha {depends vulkanmod @ [>=0.6.7]}, HARD_DEP fabric-language-kotlin 1.14.4+kotlin.2.5.0 {depends fabricloader @ [>=0.19.5]}]
Incompatible mods found!
\t - Mod 'Beryl' (beryl) 0.2.1-alpha requires version 0.6.7 or later of vulkanmod, which is missing!
\t - Mod 'Fabric Language Kotlin' (fabric-language-kotlin) 1.14.4+kotlin.2.5.0 requires version 0.19.5 or later of mod 'Fabric Loader' (fabricloader), but only the wrong version is present: 0.19.2!";

    #[test]
    fn crash_1239_left_out_vulkanmod_is_not_advice_to_add_it_from_modrinth() {
        let d = diagnose(LEFT_OUT_VULKAN).unwrap();
        assert!(d.detail.contains(
            "Beryl needs VulkanMod, which can't run alongside Sodium. Disable Beryl or remove Sodium."
        ), "{}", d.detail);
        assert!(!d.detail.contains("Modrinth"), "{}", d.detail);
        assert!(!d.detail.contains('\u{2014}'));
    }

    #[test]
    fn crash_1239_names_the_fabric_loader_that_is_too_old() {
        let d = diagnose(LEFT_OUT_VULKAN).unwrap();
        assert!(d.detail.contains(
            "Fabric Language Kotlin 1.14.4+kotlin.2.5.0 needs Fabric Loader 0.19.5 or newer, but this instance has 0.19.2."
        ), "{}", d.detail);
        assert_eq!(d.fix, Some(Fix::UpdateLoader));
    }

    #[test]
    fn a_missing_dependency_arctic_did_not_leave_out_keeps_the_modrinth_advice() {
        let log = "Incompatible mods found!\n\t - Mod 'Beryl' (beryl) 0.2.1-alpha requires version 0.6.7 or later of vulkanmod, which is missing!\n[WARN] iris was left out: it can't run with sodium on Minecraft 26.1.2.";
        let d = diagnose(log).unwrap();
        assert_eq!(
            d.detail,
            "Beryl needs vulkanmod, which isn't installed. Add it from Modrinth in the instance's Mods page."
        );
        assert_eq!(d.fix, None);
    }

    #[test]
    fn sodium_and_vulkanmod_are_a_conflict_not_an_update() {
        let english = VULKAN_SODIUM_CONFLICT.split_once("[main/ERROR]").unwrap().1;
        let concrete_hint = VULKAN_SODIUM_CONFLICT.replace(
            "add:sodium 1 ([[0.8.7-,∞)])",
            "add:sodium 0.8.12 ([[0.8.12,∞)])",
        );
        for log in [VULKAN_SODIUM_CONFLICT, english, &concrete_hint] {
            let d = diagnose(log).unwrap();
            assert_eq!(d.title, "Sodium and VulkanMod don't work together");
            assert_eq!(
                d.detail,
                "Sodium doesn't work alongside VulkanMod. Remove one of them."
            );
            assert_eq!(d.mods, ["Sodium", "VulkanMod"]);
            assert!(!d.repair);
            assert_eq!(d.fix, None);
        }
    }

    #[test]
    fn sodium_iris_mismatch_says_arctic_will_fix_it_but_vulkanmod_stays_a_removal() {
        let iris = "[main/INFO] Reason: [NEG_HARD_DEP sodium 0.9.3+mc26.3 {breaks iris @ [<=1.12.0]}]\n\tMod 'Sodium' (sodium) 0.9.3+mc26.3 is incompatible with ...";
        let fabric = "\t - Mod 'Sodium' (sodium) 0.9.3+mc26.3 is incompatible with version 1.12.0 or earlier of mod 'Iris' (iris), yet a conflicting version is present: 1.11.7+mc26.3!";
        for log in [iris, fabric] {
            let d = diagnose(log).unwrap();
            assert_eq!(d.title, "Sodium and Iris versions don't match");
            assert!(
                d.detail.contains("Arctic will pick a compatible"),
                "{}",
                d.detail
            );
            assert!(!d.detail.contains("Remove one"), "{}", d.detail);
        }
        let d = diagnose(VULKAN_SODIUM_CONFLICT).unwrap();
        assert!(d.detail.ends_with("Remove one of them."));
    }

    #[test]
    fn resolver_breaks_override_dependency_and_replacement_hints_without_english() {
        let resolver = VULKAN_SODIUM_CONFLICT.split_once("[main/ERROR]").unwrap().0;
        let reason = resolver.lines().nth(1).unwrap();
        for log in [
            resolver.to_owned(),
            reason.to_owned(),
            format!(
                "{reason}\nFix: add [], remove [], replace [[sodium 0.8.14+mc1.21.11] -> add:sodium 0.8.12 ([[0.8.12,∞)])]"
            ),
        ] {
            let d = diagnose(&log).unwrap();
            assert_eq!(d.title, "sodium and vulkanmod don't work together");
            assert_eq!(
                d.detail,
                "sodium doesn't work alongside vulkanmod. Remove one of them."
            );
            assert_eq!(d.mods, ["sodium", "vulkanmod"]);
        }
    }

    #[test]
    fn a_satisfied_dependency_in_the_immediate_reason_is_not_missing() {
        let d = resolution_log(VULKAN_SODIUM_CONFLICT);
        assert!(d.title.is_empty());
        assert!(d.detail.is_empty());
        assert!(d.mods.is_empty());

        // Other failed constraints still matter; the satisfied dependency does not.
        let log = VULKAN_SODIUM_CONFLICT
            .split_once("[main/ERROR]")
            .unwrap()
            .0
            .replace(
                "Reason: [NEG_HARD_DEP sodium 0.8.14+mc1.21.11 {breaks vulkanmod @ [*]}]",
                "Reason: [HARD_DEP example 1.0 {depends fabric-api @ [*]}]",
            );
        let d = diagnose(&log).unwrap();
        assert_eq!(d.title, "A mod dependency is missing");
        assert_eq!(d.mods, ["example", "fabric-api"]);
        assert_eq!(
            d.detail,
            "example needs fabric-api (version [*]), which isn't installed."
        );
    }

    #[test]
    fn resolver_hints_ignore_single_numbers_with_a_different_specific_lower_bound() {
        assert_eq!(update_hint(VULKAN_SODIUM_CONFLICT), None);
        assert!(resolver_updates(VULKAN_SODIUM_CONFLICT).is_empty());
        for range in [
            "[[0.8.7-,∞)]",
            "[[0.8.7-,0.8.14]]",
            "[(-∞,0.8.14]]",
            "[[1.0,∞)]",
            "[[1-beta,∞)]",
        ] {
            let hint = format!("[[sodium 0.8.14] -> add:sodium 1 ({range})]");
            assert_eq!(update_hint(&hint), None, "{hint}");
        }
        // Filtering a placeholder must leave concrete updates in the same Fix line intact.
        let log = format!("{VULKAN_SODIUM_CONFLICT}\n[[other 0] -> add:other 1 ([[1,1]])]");
        assert_eq!(update_hint(&log).as_deref(), Some("update other to 1"));
    }

    #[test]
    fn split_packages_override_connector_resolver_hints() {
        // Report #272: Fabric mods running on Forge through Sinytra Connector.
        for fatal in [
            "Exception in thread \"main\" java.lang.module.ResolutionException: Modules luna_minecraft and e4all export package link.e4mc to module fabric_renderer_api_v1",
            "java.lang.module.ResolutionException: Module fabric_renderer_api_v1 reads package link.e4mc from both luna_minecraft and e4all",
        ] {
            for log in [fatal.to_owned(), format!("{CONNECTOR_RESOLUTION}\n{fatal}")] {
                let d = diagnose(&log).unwrap();
                assert_eq!(d.title, "Two mods contain the same code");
                assert_eq!(d.mods, ["luna_minecraft", "e4all"]);
                assert!(d.detail.contains("luna_minecraft and e4all"));
                assert!(d.detail.contains("package link.e4mc"));
                assert!(d.detail.contains("can't be loaded together"));
                assert!(d.detail.contains("Remove or update one"));
                assert!(!d.detail.contains("betterend"));
                assert!(!d.repair);
                assert_eq!(d.fix, None);
            }
        }
    }

    #[test]
    fn resolver_missing_dependencies_name_the_mod_and_version_range() {
        // Either reason line alone must work, as well as the complete resolver block.
        for log in [
            CONNECTOR_RESOLUTION,
            "[HARD_DEP_NO_CANDIDATE betterend 4.0.11 {depends bclib @ [3.0.x]}]",
            "[HARD_DEP betterend 4.0.11 {depends bclib @ [3.0.x]}]",
        ] {
            let d = diagnose(log).unwrap();
            assert_eq!(d.title, "A mod dependency is missing");
            assert_eq!(d.mods, ["betterend", "bclib"]);
            assert_eq!(
                d.detail,
                "betterend needs bclib (version [3.0.x]), which isn't installed."
            );
        }
    }

    #[test]
    fn update_hint_skips_downgrades_but_keeps_upgrades() {
        let fix = "  Fix: add [], remove [], replace [[fabric-language-kotlin 1.14.4+kotlin.2.5.0] -> add:fabric-language-kotlin 1.13.2+kotlin.2.1.20 ([[1.13.2+kotlin.2.1.20,inf)])]";
        let too_old = format!(
            "  - Mod 'Example' (example) 1.0 requires version 0.8.12 or later of mod 'Sodium' (sodium), but only the wrong version is present: 0.6.13!\n{fix}"
        );
        let together = format!(
            "  - Mod 'Example' (example) 1.0 is incompatible with any version of mod 'Sodium' (sodium), but a matching version is present\n{fix}"
        );
        assert_eq!(update_hint(&too_old), None);
        let d = diagnose(&too_old).unwrap();
        assert_eq!(d.title, "Sodium is too old for Example");
        assert!(!d.detail.contains("1.13.2"), "{}", d.detail);
        assert!(!d.detail.contains("Fabric Loader suggests"), "{}", d.detail);
        let d = diagnose(&together).unwrap();
        assert_eq!(d.title, "Example and Sodium don't work together");
        assert!(!d.detail.contains("1.13.2"), "{}", d.detail);
        assert!(!d.detail.contains("Fabric Loader suggests"), "{}", d.detail);
        // A genuine upgrade next to the downgrade is still shown, alone.
        let upgrade = "[[sodium 0.6.13+mc1.21.1] -> add:sodium 0.8.12 ([[0.8.12,inf)])]";
        let both = format!("{too_old}\n{upgrade}");
        assert_eq!(
            update_hint(&both).as_deref(),
            Some("update sodium to 0.8.12")
        );
        let d = diagnose(&both).unwrap();
        assert!(
            d.detail
                .contains("Fabric Loader suggests: update sodium to 0.8.12.")
        );
        assert!(!d.detail.contains("1.13.2"), "{}", d.detail);
        let d = diagnose(&format!("{together}\n{upgrade}")).unwrap();
        assert!(
            d.detail
                .contains("Fabric Loader suggests: update sodium to 0.8.12.")
        );
    }

    #[test]
    fn resolver_hints_ignore_unbounded_placeholder_versions() {
        assert_eq!(update_hint(CONNECTOR_RESOLUTION), None);
        assert!(resolver_updates(CONNECTOR_RESOLUTION).is_empty());
        let sodium = "Fix: add [], remove [], replace [[sodium 0.6.13+mc1.21.1] -> add:sodium 0.8.12 ([[0.8.12,∞)])]";
        assert_eq!(
            update_hint(sodium).as_deref(),
            Some("update sodium to 0.8.12")
        );
        assert_eq!(
            resolver_updates(sodium),
            [("sodium".into(), "0.8.12".into())]
        );
        assert_eq!(
            update_hint(&format!("{CONNECTOR_RESOLUTION}\n{sodium}")).as_deref(),
            Some("update sodium to 0.8.12")
        );
        // A real single-component version with a bounded range is still usable.
        assert_eq!(
            update_hint("[[example 0] -> add:example 1 ([[1,1]])]").as_deref(),
            Some("update example to 1")
        );
        let placeholder = CONNECTOR_RESOLUTION.lines().last().unwrap();
        let d = diagnose(&format!(
            "{placeholder}\nMod 'More Culling' (moreculling) 1.0.10 is incompatible with any version of mod 'Sodium' (sodium)"
        ))
        .unwrap();
        assert_eq!(d.title, "More Culling and Sodium don't work together");
        assert!(!d.detail.contains("update betterend to 1"));
        for (dependency, expected_title) in [
            ("minecraft", "1 mod(s) are for another Minecraft version"),
            ("fabricloader", "Fabric Loader is too old for these mods"),
        ] {
            let d = diagnose(&format!(
                "{CONNECTOR_RESOLUTION}\nHARD_DEP_NO_CANDIDATE example 1.0 {{depends {dependency} @ [>=1.0]}}"
            ))
            .unwrap();
            assert_eq!(d.title, expected_title);
            assert!(!d.detail.contains("update betterend to 1"));
        }
    }

    #[test]
    fn crash_525_does_not_repeat_the_loader_update() {
        assert_eq!(
            resolver_updates(CRASH_525),
            [("fabricloader".into(), "0.20.1".into())]
        );
        let d = diagnose(CRASH_525).unwrap();
        assert_eq!(d.title, "Fabric Loader is too old for these mods");
        assert_eq!(d.fix, Some(Fix::UpdateLoader));
        assert_eq!(
            d.detail,
            "Some mods need a newer Fabric Loader. Update it in the instance's settings (Loader), or remove those mods."
        );
    }

    // Trimmed from the report's latest.log and initial output sections.
    const CRASH_525: &str = "[17:06:59] [main/INFO]: Loading Minecraft 26.3 with Fabric Loader 0.19.5
[17:07:00] [main/INFO]: Reason: [HARD_DEP rights_flying_discs 1.2 {depends fabricloader @ [>=0.20.1]}]
[17:07:00] [main/INFO]: Fix: add [], remove [], replace [[fabricloader 0.19.5] -> add:fabricloader 0.20.1 ([[0.20.1,∞)])]
[17:07:00] [main/ERROR]: Incompatible mods found!
 - Replace mod 'Fabric Loader' (fabricloader) 0.19.5 with version 0.20.1 or later.
 - Mod 'Right's Throwing Discs' (rights_flying_discs) 1.2 requires version 0.20.1 or later of mod 'Fabric Loader' (fabricloader), but only the wrong version is present: 0.19.5!
[17:07:00] [main/INFO] Fix: add [], remove [], replace [[fabricloader 0.19.5] -> add:fabricloader 0.20.1 ([[0.20.1,∞)])]
[17:07:00] [main/ERROR] Incompatible mods found!
 - Replace mod 'Fabric Loader' (fabricloader) 0.19.5 with version 0.20.1 or later.";

    #[test]
    fn crash_525_keeps_the_highest_other_mod_update_once() {
        let log = format!(
            "{CRASH_525}
Fix: add [], remove [], replace [[example 0.8.0] -> add:example 0.9.0 ([[0.9.0,∞)])]
Fix: add [], remove [], replace [[example 0.8.0] -> add:example 0.10.0 ([[0.10.0,∞)])]
Fix: add [], remove [], replace [[example 0.8.0] -> add:example 0.10.0 ([[0.10.0,∞)])]
Fix: add [], remove [], replace [[example 0.8.0] -> add:example 0.9.0 ([[0.9.0,∞)])]
 - Replace mod 'Example Lib' (example) 0.8.0 with version 0.10.0 or later."
        );
        // Both the resolver fallback and the explicit loader rule preserve other updates.
        for log in [log.clone(), log.replace("Right's", "Rights")] {
            let d = diagnose(&log).unwrap();
            assert_eq!(d.title, "Fabric Loader is too old for these mods");
            let (_, suffix) = d.detail.split_once(" Also update ").unwrap();
            assert_eq!(suffix, "Example Lib to 0.10.0.");
        }
    }

    #[test]
    fn crash_1242_never_advises_a_downgrade() {
        let log = "Loading Minecraft 1.21.10 with Fabric Loader 0.18.1
 - Mod 'Fabric Language Kotlin' (fabric-language-kotlin) 1.14.4+kotlin.2.5.0 requires version 0.19.5 or later of mod 'Fabric Loader' (fabricloader), but only the wrong version is present: 0.18.1!
 - Mod 'Particle Core' (particle-core) 0.3.2 requires version 0.18.4 or later of mod 'Fabric Loader' (fabricloader), but only the wrong version is present: 0.18.1!
Fix: add [], remove [], replace [[fabric-language-kotlin 1.14.4+kotlin.2.5.0] -> add:fabric-language-kotlin 1.13.2+kotlin.2.1.20 ([[1.13.2+kotlin.2.1.20,∞)])]";
        let d = diagnose(log).unwrap();
        assert_eq!(d.title, "Fabric Loader is too old for these mods");
        assert!(!d.detail.contains("Also update"), "{}", d.detail);
        assert!(!d.detail.contains("1.13.2"), "{}", d.detail);
    }

    #[test]
    fn also_update_skips_downgrades_and_equal_versions_but_keeps_upgrades() {
        let log = "Fix: add [], remove [], replace [[kotlin-lib 1.14.4+a] -> add:kotlin-lib 1.13.2 ([[1.13.2,∞)])]
Fix: add [], remove [], replace [[same-lib 2.0.0+x] -> add:same-lib 2.0.0+y ([[2.0.0,∞)])]
Fix: add [], remove [], replace [[new-lib 1.0.0] -> add:new-lib 1.2.0 ([[1.2.0,∞)])]";
        let updates = resolver_updates(log);
        assert_eq!(updates.len(), 3);
        assert_eq!(
            also_update(log, &updates, None),
            " Also update new-lib to 1.2.0."
        );
    }

    #[test]
    fn a_real_resolver_update_for_an_installed_dependency_is_preserved() {
        let log = "Reason: [HARD_DEP betterblockentities 1.2.1 {depends sodium @ [>=0.8.12]}]
Fix: add [], remove [], replace [[sodium 0.6.13+mc1.21.1] -> add:sodium 0.8.12 ([[0.8.12,∞)])]";
        let d = diagnose(log).unwrap();
        assert_eq!(d.title, "Some mods need updating together");
        assert!(d.detail.contains("update sodium to 0.8.12"));
        assert!(!d.detail.contains("isn't installed"));
    }

    const CRASH_1198: &str = "[10:00:00] [main/INFO]: Loading Minecraft 1.16.5 with Fabric Loader 0.16.9
[10:00:01] [main/INFO]: Reason: [HARD_DEP better_fight 1.1.6 {depends java @ [>=16]}]
[10:00:01] [main/INFO]: Fix: add [], remove [], replace [[java 8] -> add:java 16 ([[16,\u{221e})])]
[10:00:01] [main/ERROR]: Incompatible mods found!
 - Mod 'Better Fight' (better_fight) 1.1.6 requires version 16 or later of 'Java' (java), but only the wrong version is present: 8!";

    #[test]
    fn crash_1198_names_the_java_mismatch_not_a_mod_update() {
        let d = diagnose(CRASH_1198).unwrap();
        assert_eq!(d.title, "Better Fight needs Java 16");
        assert_eq!(
            d.detail,
            "Better Fight needs Java 16, but this Minecraft version runs Java 8. Remove it or install a build made for 1.16.5."
        );
        assert!(!d.detail.contains("Also update") && !d.title.contains("updating together"));
        assert_eq!(d.mods, vec!["Better Fight".to_owned()]);
    }

    #[test]
    fn a_hard_dep_java_line_alone_does_not_say_also_update_java() {
        let log = "Reason: [HARD_DEP better_fight 1.1.6 {depends java @ [>=16]}]
Fix: add [], remove [], replace [[java 8] -> add:java 16 ([[16,\u{221e})])]";
        let d = diagnose(log).unwrap();
        assert_eq!(d.title, "better_fight needs Java 16");
        assert!(d.detail.contains("runs an older Java"), "{}", d.detail);
        assert!(d.detail.contains("this Minecraft version."), "{}", d.detail);
        assert!(!d.detail.contains("Also update") && !d.detail.contains("  "));
        assert!(!d.detail.contains('\u{2014}'));
    }

    #[test]
    fn java_next_to_a_missing_dependency_keeps_them_apart() {
        let log = "Loading Minecraft 1.16.5 with Fabric Loader 0.16.9
Reason: [HARD_DEP better_fight 1.1.6 {depends java @ [>=16]}, HARD_DEP_NO_CANDIDATE other 1.0 {depends lib @ [>=2]}]
Fix: add [], remove [], replace [[java 8] -> add:java 16 ([[16,\u{221e})])]";
        let d = diagnose(log).unwrap();
        assert_eq!(d.title, "A mod dependency is missing");
        assert!(d.detail.contains("other needs lib"), "{}", d.detail);
        assert!(
            d.detail.contains("better_fight needs Java 16"),
            "{}",
            d.detail
        );
        assert!(!d.detail.contains("Also update"), "{}", d.detail);
    }

    #[test]
    fn a_real_update_next_to_java_is_not_mixed_with_java() {
        let log = "Reason: [HARD_DEP better_fight 1.1.6 {depends java @ [>=16]}, HARD_DEP betterblockentities 1.2.1 {depends sodium @ [>=0.8.12]}]
Fix: add [], remove [], replace [[java 8] -> add:java 16 ([[16,\u{221e})])], replace [[sodium 0.6.13+mc1.21.1] -> add:sodium 0.8.12 ([[0.8.12,\u{221e})])]";
        let d = diagnose(log).unwrap();
        assert!(
            d.detail.contains("Also update sodium to 0.8.12"),
            "{}",
            d.detail
        );
        assert!(!d.detail.contains("update java") && !d.detail.contains("Also update java"));
        assert!(
            d.detail.contains("better_fight needs Java 16"),
            "{}",
            d.detail
        );
    }

    #[test]
    fn wrong_minecraft_version() {
        let log = "- Mod 'Old Mod' (old) 1.0 requires version 1.20.1 of minecraft, but only the wrong version is present: 1.21.6!";
        let d = diagnose(log).unwrap();
        assert_eq!(d.title, "Old Mod is for a different Minecraft version");
        assert!(d.detail.contains("1.20.1") && d.detail.contains("1.21.6"));
    }

    #[test]
    fn a_mod_that_needs_a_newer_other_mod_says_to_update_that_mod() {
        let log = "[18:37:08] [main/INFO] Fix: add [], remove [], replace [[sodium 0.6.13+mc1.21.1] -> add:sodium 0.8.12 ([[0.8.12,\u{221e})])]
    \t - Mod 'Better Block Entities' (betterblockentities) 1.2.1 requires version 0.8.12 or later of mod 'Sodium' (sodium), but only the wrong version is present: 0.6.13+mc1.21.1!";
        let d = diagnose(log).unwrap();
        assert_eq!(d.title, "Sodium is too old for Better Block Entities");
        assert!(d.detail.contains("update sodium to 0.8.12"), "{}", d.detail);
        assert!(d.detail.contains("0.6.13"), "{}", d.detail);
    }

    #[test]
    fn a_clash_that_an_update_fixes_says_which_update() {
        let log = "[18:37:08] [main/INFO] Fix: add [], remove [], replace [[sodium 0.6.13+mc1.21.1] -> add:sodium 0.8.12 ([[0.8.12,\u{221e})])]
    \t - Mod 'More Culling' (moreculling) 1.0.10 is incompatible with version 0.6.13 or earlier of mod 'Sodium' (sodium), yet a conflicting version is present: 0.6.13+mc1.21.1!";
        let d = diagnose(log).unwrap();
        assert!(d.detail.contains("update sodium to 0.8.12"), "{}", d.detail);
    }

    #[test]
    fn a_game_that_wrote_nothing_is_called_out() {
        let banner = "──── Launching Fabric 1.21 (1.21) as Steve ────\n";
        assert!(
            silent_exit(banner, 1)
                .unwrap()
                .detail
                .contains("exit code 1")
        );
        assert!(silent_exit("[12:00:00] [main/INFO] Loading Minecraft", 1).is_none());
    }

    #[test]
    fn a_translated_fabric_message_is_read_from_the_english_resolver_lines() {
        let log = "[15:09:04] [main/INFO] Loading Minecraft 26.2 with Fabric Loader 0.19.5
[15:09:05] [main/INFO] Immediate reason: [HARD_DEP_NO_CANDIDATE nuit_interop 1.0.0-beta.5+mc26.2 {depends nuit @ [1.0.0-beta.5+mc26.2]}]
[15:09:05] [main/INFO] Reason: [HARD_DEP nuit_interop 1.0.0-beta.5+mc26.2 {depends nuit @ [1.0.0-beta.5+mc26.2]}, HARD_DEP macos_input_fixes 1.16+1.21.11 {depends minecraft @ [<26.1]}]
[15:09:05] [main/INFO] Fix: add [], remove [], replace [[nuit 1.0.0-beta.4+mc26.2] -> add:nuit 1.0.0-beta.5+mc26.2 ([[1.0.0-beta.5+mc26.2,1.0.0-beta.5+mc26.2]])]
[15:09:05] [main/ERROR] Incompatible mods found!";
        let d = diagnose(log).unwrap();
        assert_eq!(d.title, "1 mod(s) are for another Minecraft version");
        assert_eq!(d.mods, ["macos_input_fixes"]);
        assert!(d.detail.contains("26.2"));
        assert!(d.detail.contains("update nuit to 1.0.0-beta.5+mc26.2"));
        assert_eq!(
            d.fix,
            Some(Fix::DisableMods(vec!["macos_input_fixes".into()]))
        );
    }

    #[test]
    fn leftover_mods_for_another_minecraft_version_are_named() {
        let log = "Incompatible mods found!
            	 - Replace mod 'LambDynamicLights (Runtime)' (lambdynlights_runtime) 4.9.1+1.21.11 with version 4.9.1+1.21.11 or later that is compatible with:
            	 - Mod 'SpruceUI' (spruceui) 9.1.0+1.21.11 requires any version between 1.21.11- (inclusive) and 1.22- (exclusive) of 'Minecraft' (minecraft), but only the wrong version is present: 26.3!
            	 - Mod 'Pride Lib' (pride) 1.5.1+1.21.11 requires any version between 1.21.11- (inclusive) and 1.22- (exclusive) of 'Minecraft' (minecraft), but only the wrong version is present: 26.3!";
        let d = diagnose(log).unwrap();
        assert_eq!(
            d.title,
            "2 mods are for a different Minecraft version: SpruceUI, Pride Lib"
        );
        assert_eq!(d.mods, ["SpruceUI", "Pride Lib"]);
        assert!(d.detail.contains("26.3") && d.detail.contains("Switch them off"));
        assert_eq!(
            d.fix,
            Some(Fix::DisableMods(vec![
                "SpruceUI".into(),
                "Pride Lib".into()
            ]))
        );
    }

    #[test]
    fn report_377_names_stale_vanilla_performance_mods_before_missing_libraries() {
        let log = "──── Launching Vanilla (1.8.9) as Player ────
[main/INFO] Loading Minecraft 1.8.9 with Fabric Loader 0.20.1
[main/ERROR] Incompatible mods found!
 - Mod 'EntityCulling' (entityculling) 1.8.2 requires any version of fabric-api, which is missing!
 - Mod 'Fzzy Config' (fzzy_config) 0.7.7+1.21 requires any version of fabric-language-kotlin, which is missing!
 - Mod 'Particle Core' (particle_core) 0.3.3+1.21 requires version 1.21 or later of 'Minecraft' (minecraft), but only the wrong version is present: 1.8.9!
 - Mod 'TRender' (trender) 1.0.5 requires any 1.21.x version of 'Minecraft' (minecraft), but only the wrong version is present: 1.8.9!
 - Mod 'Sodium' (sodium) 0.6.13+mc1.21.1 requires version 1.21.1 of 'Minecraft' (minecraft), but only the wrong version is present: 1.8.9!";
        let (d, matched) = diagnose_match(&format!("{log}\n{log}"), None).unwrap();
        assert_eq!(
            d.title,
            "3 mods are for a different Minecraft version: Particle Core, TRender, Sodium"
        );
        assert_eq!(d.mods, ["Particle Core", "TRender", "Sodium"]);
        assert!(d.detail.contains("Arctic's Performance mods"));
        assert!(d.detail.contains("Vanilla instance"));
        assert!(matched.contains("(minecraft)"));
        assert!(!d.detail.contains("fabric-api"));
        let report = Report::build(
            "1.8.9",
            "",
            "A mod needs fabric-api",
            &[log],
            &[],
            None,
            None,
        );
        assert_eq!(report.title, d.title);
    }

    #[test]
    fn an_old_fabric_loader_is_named() {
        let log = "	 - Mod 'Fabric API' (fabric-api) 0.92.12+1.20.1 requires version 0.16.10 or later of mod 'Fabric Loader' (fabricloader), but only the wrong version is present: 0.15.11!
            	 - Mod 'ModernFix' (modernfix) 5.25.2+mc1.20.1 requires version 0.16.10 or later of mod 'Fabric Loader' (fabricloader), but only the wrong version is present: 0.15.11!";
        let d = diagnose(log).unwrap();
        assert_eq!(d.title, "Fabric Loader is too old for these mods");
        assert_eq!(d.mods, ["Fabric API", "ModernFix"]);
        assert!(d.detail.contains("0.16.10") && d.detail.contains("0.15.11"));
        assert_eq!(d.fix, Some(Fix::UpdateLoader));
    }

    #[test]
    fn java_version() {
        let log = "java.lang.UnsupportedClassVersionError: x has been compiled by a more recent version of the Java Runtime (class file version 65.0), this version of the Java Runtime only recognizes class file versions up to 61.0";
        assert_eq!(title(log), "This needs Java 21");
    }

    #[test]
    fn crash_1115_explains_lwjgl2_no_display_modes() {
        let trace = "[stderr] Exception in thread \"main\" java.lang.ExceptionInInitializerError\n[stderr] Caused by: org.lwjgl.LWJGLException: No modes available\n[stderr] \tat org.lwjgl.opengl.LinuxDisplay.init(LinuxDisplay.java:740)\n[stderr] \tat org.lwjgl.opengl.Display.<clinit>(Display.java:138)";
        let d = diagnose(trace).unwrap();
        assert_eq!(
            d.title,
            "Minecraft could not get display modes from the display server"
        );
        assert!(d.detail.contains("xrandr") && d.detail.contains("Flatpak"));
        assert!(!d.detail.contains("found:"));

        let probe = "[Arctic] Linux display probe: session=wayland; DISPLAY=:0; WAYLAND_DISPLAY=wayland-0; xrandr -q: exit 1, output: Can't open display";
        let with_probe = format!("{probe}\n{trace}");
        let d = diagnose(&with_probe).unwrap();
        assert!(d.detail.contains(
            "found: session=wayland; DISPLAY=:0; WAYLAND_DISPLAY=wayland-0; xrandr -q: exit 1, output: Can't open display."
        ));

        // The exit-code path (code 255) must not fall back to the generic message.
        let mods = tempfile::tempdir().unwrap();
        let log = format!("{with_probe}\nGame exited with code 255");
        let d = crate::crash_conflicts::diagnose_exit_in(&log, 255, mods.path()).unwrap();
        assert!(d.title.contains("display modes"), "{}", d.title);
    }

    #[test]
    fn crash_860_explains_a_custom_java_too_old_for_the_version() {
        let log = "[Arctic diagnostics] cwd=C:\\g; canonical cwd=C:\\g; Java executable=C:\\jdk8\\bin\\javaw.exe; Java major=8\n[stderr] Unrecognized option: --enable-native-access=ALL-UNNAMED\n[stderr] Error: Could not create the Java Virtual Machine.";
        let d = diagnose(log).unwrap();
        assert_eq!(d.title, "This version needs a newer Java than Java 8");
        assert_eq!(d.detail, CUSTOM_JAVA_FIX);
        // Same report through the exit path an earlier rule must not pre-empt.
        let mods = tempfile::tempdir().unwrap();
        let d = crate::crash_conflicts::diagnose_exit_in(log, 1, mods.path()).unwrap();
        assert_eq!(d.title, "This version needs a newer Java than Java 8");
        for (flag, major, expect) in [
            ("--add-modules=jdk.x", "8", true),
            ("--add-exports=a/b=ALL-UNNAMED", "8", true),
            ("--enable-native-access=ALL-UNNAMED", "11", true),
            ("--add-opens=a/b=ALL-UNNAMED", "17", false),
            ("--enable-native-access=ALL-UNNAMED", "21", false),
            ("--add-opens=a/b=ALL-UNNAMED", "unknown", false),
        ] {
            let log = format!(
                "[Arctic diagnostics] cwd=C:\\g; canonical cwd=C:\\g; Java executable=j; Java major={major}\nUnrecognized option: {flag}"
            );
            assert_eq!(
                diagnose(&log)
                    .is_some_and(|d| d.title.starts_with("This version needs a newer Java")),
                expect,
                "{flag} on {major}"
            );
        }
        // Unknown Java, or a "Java major=" in unrelated text: no claim.
        let unknown = "Unrecognized option: --add-opens=java.base/java.lang=ALL-UNNAMED";
        assert!(diagnose(unknown).is_none());
        let stray = "chat: Java major=8\nUnrecognized option: --add-opens=x";
        assert!(diagnose(stray).is_none());
        assert!(diagnose("Unrecognized option: --foo").is_none());
    }

    #[test]
    fn crash_505_explains_the_custom_java_mismatch() {
        let log = include_str!("../tests/fixtures/crash-505-launchwrapper-java.log");
        let generic = "Game exited with code 1 (0x00000001)";
        let expected = "This version needs Java 8, but is running on Java 9 or newer";
        let mods = tempfile::tempdir().unwrap();
        let diagnosis = crate::crash_conflicts::diagnose_exit_in(log, 1, mods.path()).unwrap();
        assert_eq!(diagnosis.title, expected);
        assert_eq!(diagnosis.detail, CUSTOM_JAVA_FIX);
        assert!(!diagnosis.repair);

        let lines = log.lines().collect::<Vec<_>>();
        let report = Report::build("1.8.9", "Forge", generic, &lines, &[], None, None);
        assert_eq!(report.title, expected);
        assert!(report.log.starts_with(
            "\n---- first error ----\njava.lang.ClassCastException: class jdk.internal.loader.ClassLoaders$AppClassLoader cannot be cast to class java.net.URLClassLoader"
        ));
        assert!(
            report
                .log
                .contains("matched: java.lang.ClassCastException:")
        );

        let known = log.replace("status=exit code: 0", "Java 25; status=exit code: 0");
        assert_eq!(
            title(&known),
            "This version needs Java 8, but is running on Java 25"
        );
        let early_java = log
            .replace("Exception: class ", "Exception: ")
            .replace("cast to class ", "cast to ");
        assert_eq!(title(&early_java), expected);
        let module_qualified = early_java
            .replace("Exception: jdk.", "Exception: java.base/jdk.")
            .replace("cast to java.net.", "cast to java.base/java.net.");
        assert_eq!(title(&module_qualified), expected);
        let unrelated = log.replace("java.net.URLClassLoader", "java.lang.String");
        assert!(diagnose(&unrelated).is_none());
        let unrelated = log.replace("net.minecraft.launchwrapper.Launch", "com.example.Main");
        assert!(diagnose(&unrelated).is_none());
    }

    #[test]
    fn other_causes() {
        assert_eq!(
            title("java.lang.OutOfMemoryError: Java heap space"),
            "Minecraft ran out of memory"
        );
        assert_eq!(
            title("# Problematic frame:\n# C  [atio6axx.dll+0x1234]"),
            "The graphics driver crashed"
        );
        assert_eq!(
            title("Mixin apply for mod sodium failed sodium.mixins.json:X"),
            "sodium failed to load"
        );
        assert_eq!(
            title("Suspected Mods: Iris (iris), Sodium (sodium)"),
            "Probably caused by Iris (iris), Sodium (sodium)"
        );
        assert!(diagnose("Suspected Mods: None\nnothing else").is_none());
        assert!(diagnose("[Render thread/INFO] Stopping!").is_none());
        // Sodium names the driver's file at every start; that alone isn't a crash.
        assert!(
            diagnose(r"[main/INFO]: Found graphics adapter: AdapterInfo{vendor=NVIDIA, openglIcdFilePath='C:\Windows\System32\nvoglv64.dll'}")
                .is_none()
        );
    }

    const FORGE_SUSPECTS_295: &str = "Suspected Mods:
    LesRaisins Tactical Equipments (lrtactical), Version: 0.4.4
        at TRANSFORMER/lrtactical@0.4.4/example.Grenade.explode(Grenade.java:42)
    Superb Warfare (superbwarfare), Version: 0.8.8
        at TRANSFORMER/superbwarfare@0.8.8/example.LivingEventHandler.onExplosionDetonate(LivingEventHandler.java:42)
Stacktrace:
    at example.Other.frame(Other.java:1)";

    /// Real Fabric 1.20.1 crash #310, trimmed without changing the failure lines. At b7fe0d52
    /// the config rule already names particle_core (the #64 fix), but misses the Sodium clash.
    const REPORT_310: &str = include_str!("../tests/fixtures/crash-310-particle-core.log");

    /// Fabric crash #315 identifies the constant injector displaced by Cursed Craft,
    /// while Lithium also targets the class and AppleSkin appears in the inventory.
    const REPORT_315: &str = include_str!("../tests/fixtures/crash-315-carpet.log");

    #[test]
    fn report_315_names_carpet_without_blaming_appleskin_or_lithium() {
        for text in [REPORT_315.to_owned(), REPORT_315.replace('\n', "\r\n")] {
            let d = diagnose(&text).unwrap();
            assert_eq!(d.title, "Carpet clashes with Cursed Craft");
            assert_eq!(d.mods, ["carpet", "cursed_craft"]);
            assert!(d.detail.contains("Update or remove Carpet"));
            assert!(!d.detail.to_lowercase().contains("appleskin"));
            assert!(!d.detail.to_lowercase().contains("lithium"));
            assert!(!d.repair);
            assert!(d.fix.is_none());
        }
    }

    #[test]
    fn constant_clash_requires_the_failed_injector_and_both_context_entries() {
        for text in [
            REPORT_315.replace("@ModifyConstant conflict.", "Unrelated warning."),
            REPORT_315.replace("::pushLimit(I)I with priority", "::other(I)I with priority"),
            REPORT_315.replace(
                "already redirected by cursed_craft.mixins.json:InfPiston",
                "already redirected by lithium.mixins.json:OtherMixin",
            ),
            REPORT_315.replace(
                "ca.maximilian.cursed_craft.mixin.InfPiston",
                "ca.maximilian.cursed_craft.mixin.OtherMixin",
            ),
            REPORT_315.replace("failure end", ""),
        ] {
            let d = diagnose(&text).unwrap();
            assert_eq!(d.mods, ["carpet"]);
            assert_eq!(d.title, "carpet failed to change the game");
        }
    }

    #[test]
    fn fabric_injection_owner_is_independent_of_injector_wording() {
        for injector in [
            "Constant modifier method",
            "Redirector",
            "Callback method",
            "Variable modifier method",
            "Argument modifier method",
            "Multi-argument modifier method",
            "@ModifyVariable",
            "@ModifyArg",
            "Unknown injector",
        ] {
            for exception in ["InjectionError:", "InvalidInjectionException:"] {
                let text = REPORT_315
                    .replace("Constant modifier method", injector)
                    .replace("InjectionError:", exception);
                let d = diagnose(&text).unwrap();
                assert_eq!(d.mods, ["carpet", "cursed_craft"], "{exception} {injector}");
                assert_eq!(d.title, "Carpet clashes with Cursed Craft");
            }
        }
    }

    /// Crash #1097: Iris's mixin into Sodium failed while handling the login packet, so the level
    /// never loaded; the report only has the later "this.level is null" NPE, exit -1.
    const REPORT_1097: &str =
        include_str!("../tests/fixtures/crash-1097-iris-sodium-injection.log");
    const TITLE_1097: &str = "Iris failed to patch Sodium: mismatched mod versions";

    /// The fixture without its logged mixin failure (the texture ERROR above it stays).
    fn without_mixin_failure_1097() -> String {
        let start = REPORT_1097.find("[21:03:33]").unwrap();
        let end = REPORT_1097.find("[21:03:35]").unwrap();
        format!("{}{}", &REPORT_1097[..start], &REPORT_1097[end..])
    }

    #[test]
    fn report_1097_blames_the_earlier_mixin_failure_not_the_level_npe() {
        for text in [REPORT_1097.to_owned(), REPORT_1097.replace('\n', "\r\n")] {
            let d = diagnose(&text).unwrap();
            assert_eq!(d.title, TITLE_1097);
            assert_eq!(d.mods, ["iris", "sodium"]);
            assert!(d.detail.contains("Iris 1.12.3"), "{}", d.detail);
            assert!(d.detail.contains("Sodium 0.9.3-beta.4"), "{}", d.detail);
            assert!(d.detail.contains("Update Iris and Sodium"), "{}", d.detail);
            assert!(!d.repair);
        }
        let (log, report) = REPORT_1097.split_once("---- crash report ----\n").unwrap();
        let lines: Vec<&str> = log.lines().collect();
        let upload = Report::build(
            "26.3",
            "Fabric",
            "Game exited with code -1 (0xFFFFFFFF)",
            &lines,
            &[],
            Some(report),
            None,
        );
        assert_eq!(upload.title, TITLE_1097);
        let (_, after) = upload.log.split_once("---- first error ----\n").unwrap();
        let first = after.split("\n\n").next().unwrap();
        assert!(
            first.contains("Mixin transformation of net.caffeinemc"),
            "{first}"
        );
        assert!(first.contains("iris$traverseFix"), "{first}");
        assert!(!first.contains("this.level"), "{first}");
        assert!(upload.log.contains("matched: "));
    }

    #[test]
    fn earlier_mixin_failure_names_the_class_when_the_target_mod_is_unknown() {
        let text = REPORT_1097
            .replace(
                "net.caffeinemc.mods.sodium.client.render.chunk",
                "com.example.hidden",
            )
            .replace("mixins.iris.compat.sodium.json", "mixins.iris.compat.json")
            .replace("sodium 0.9.3-beta.4+mc26.3", "other 1.0.0")
            .replace("sodium: Sodium 0.9.3-beta.4+mc26.3", "other: Other 1.0.0")
            .replace("\t- sodium ", "\t- other ");
        let d = diagnose(&text).unwrap();
        assert_eq!(d.title, "Iris failed to patch RenderSectionManager");
        assert_eq!(d.mods, ["iris"]);
    }

    #[test]
    fn a_level_npe_without_an_earlier_mixin_failure_is_unchanged() {
        let text = without_mixin_failure_1097();
        assert!(text.contains("this.level"));
        // Only a texture ERROR above the crash: not promoted, and the level NPE keeps its old answer.
        assert!(text.contains("Failed to load texture"));
        assert_eq!(diagnose(&text), None);
    }

    /// The fixture as a log with no crash report: only the launcher's exit line after the game's.
    fn no_report_1097(npe: bool) -> String {
        let (log, _) = REPORT_1097.split_once("---- crash report ----\n").unwrap();
        let start = log.find("[21:03:52]").unwrap();
        let end = log.find("#@!@# Game crashed").unwrap();
        let tail = if npe {
            "[21:03:52] [Render thread/ERROR]: Unable to render\njava.lang.NullPointerException: Cannot invoke \"net.minecraft.client.multiplayer.ClientLevel.tickRateManager()\" because \"this.level\" is null\n\tat knot//net.minecraft.client.Camera.getCameraEntityPartialTicks(Camera.java:312)\n"
        } else {
            ""
        };
        format!("{}{tail}{}", &log[..start], &log[end..])
    }

    #[test]
    fn exit_without_a_report_needs_a_later_level_npe_to_blame_the_mixin_failure() {
        let dir = tempfile::tempdir().unwrap();
        // A later level-null NPE: diagnosed, by the exit path and the upload alike.
        let with = no_report_1097(true);
        let d = crate::crash_conflicts::diagnose_exit_in(&with, -1, dir.path()).unwrap();
        // No mod list from a report: the names are the loader's ids.
        assert_eq!(
            d.title,
            "iris failed to patch sodium: mismatched mod versions"
        );
        assert_eq!(d.mods, ["iris", "sodium"]);
        let lines: Vec<&str> = with.lines().collect();
        let upload = Report::build(
            "26.3",
            "Fabric",
            "Game exited with code -1 (0xFFFFFFFF)",
            &lines,
            &[],
            None,
            None,
        );
        // No mod list from a report: the names are the loader's ids.
        assert_eq!(
            upload.title,
            "iris failed to patch sodium: mismatched mod versions"
        );
        let (_, after) = upload.log.split_once("---- first error ----\n").unwrap();
        assert!(
            after
                .split("\n\n")
                .next()
                .unwrap()
                .contains("Mixin transformation of net.caffeinemc"),
            "{after}"
        );
        // The log just ends after the failure (killed, driver crash, closed): not blamed on it.
        let without = no_report_1097(false);
        assert!(without.contains("Critical injection failure"));
        let d = crate::crash_conflicts::diagnose_exit_in(&without, -1, dir.path());
        assert!(
            d.is_none_or(|d| !d.title.contains("failed to patch")),
            "blamed without a follow-on signal"
        );
        let lines: Vec<&str> = without.lines().collect();
        let upload = Report::build(
            "26.3",
            "Fabric",
            "Game exited with code -1 (0xFFFFFFFF)",
            &lines,
            &[],
            None,
            None,
        );
        assert_eq!(upload.title, "Game exited with code -1 (0xFFFFFFFF)");
        // An unrelated NPE after the failure is no follow-on signal either.
        let other = with.replace(
            "because \"this.level\" is null",
            "because \"stack\" is null",
        );
        assert_eq!(
            crate::crash_conflicts::diagnose_earlier_mixin_failure(&other, &[]),
            None
        );
    }

    #[test]
    fn a_vanilla_target_class_does_not_borrow_the_patchers_config_words() {
        let text = REPORT_1097.replace(
            "net.caffeinemc.mods.sodium.client.render.chunk.RenderSectionManager",
            "net.minecraft.client.renderer.LevelRenderer",
        );
        let d = diagnose(&text).unwrap();
        assert_eq!(d.title, "Iris failed to patch LevelRenderer");
        assert_eq!(d.mods, ["iris"]);
    }

    #[test]
    fn a_common_word_mod_id_is_not_taken_as_the_target() {
        // "client" is a middle segment and a common word.
        let text = REPORT_1097
            .replace(
                "net.caffeinemc.mods.sodium.client.render.chunk.RenderSectionManager",
                "com.example.other.client.Thing",
            )
            .replace("mixins.iris.compat.sodium.json", "mixins.iris.compat.json")
            .replace("\t- lithium ", "\t- client ");
        let d = diagnose(&text).unwrap();
        assert_eq!(d.title, "Iris failed to patch Thing");
        assert_eq!(d.mods, ["iris"]);
        // An id with an underscore matches its package segment after a domain and author.
        let text = REPORT_1097
            .replace(
                "net.caffeinemc.mods.sodium.client.render.chunk.RenderSectionManager",
                "com.example.particlecore.Thing",
            )
            .replace("mixins.iris.compat.sodium.json", "mixins.iris.compat.json")
            .replace("\t- lithium ", "\t- particle_core ");
        let d = diagnose(&text).unwrap();
        assert!(d.title.starts_with("Iris failed to patch"), "{}", d.title);
        assert_eq!(d.mods, ["iris", "particle_core"]);
    }

    #[test]
    fn an_earlier_launchs_mixin_failure_is_not_used() {
        let failure_start = REPORT_1097.find("[21:03:33]").unwrap();
        let failure_end = REPORT_1097.find("[21:03:35]").unwrap();
        let failure = &REPORT_1097[failure_start..failure_end];
        let previous = format!(
            "[Arctic diagnostics] exit trace installed; pid=100 launch=old-1; max heap=6144 MB\n{failure}[Arctic diagnostics] exit Runtime.exit() called with status: 1\n"
        );
        let both = format!("{previous}{}", without_mixin_failure_1097());
        assert_eq!(diagnose(&both), None);
        // The same failure inside the launch itself still counts.
        let same = format!("{previous}{REPORT_1097}");
        assert_eq!(diagnose(&same).unwrap().title, TITLE_1097);
    }

    #[test]
    fn a_crash_with_its_own_cause_is_not_replaced_by_the_earlier_mixin_failure() {
        let mod_stack = REPORT_1097.replace(
            "java.lang.NullPointerException: Cannot invoke \"net.minecraft.client.multiplayer.ClientLevel.tickRateManager()\" because \"this.level\" is null\n\tat knot//net.minecraft.client.Camera.getCameraEntityPartialTicks(Camera.java:312)",
            "java.lang.IllegalStateException: Bad state\n\tat knot//com.example.other.Thing.run(Thing.java:12)",
        );
        assert_ne!(mod_stack, REPORT_1097);
        assert_eq!(diagnose(&mod_stack), None);
        let oom = REPORT_1097.replace(
            "java.lang.NullPointerException: Cannot invoke \"net.minecraft.client.multiplayer.ClientLevel.tickRateManager()\" because \"this.level\" is null",
            "java.lang.OutOfMemoryError: Java heap space",
        );
        let d = diagnose(&oom).unwrap();
        assert!(!d.title.contains("failed to patch"), "{}", d.title);
        // A Fabric loader resolution error keeps its own answer.
        let resolution = format!("{REPORT_1097}\n{VULKAN_SODIUM_CONFLICT}");
        assert_eq!(
            diagnose(&resolution).unwrap().title,
            "Sodium and VulkanMod don't work together"
        );
    }

    #[test]
    fn report_310_names_particle_core_and_sodium_without_blaming_necronomicon() {
        for text in [REPORT_310.to_owned(), REPORT_310.replace('\n', "\r\n")] {
            let d = diagnose(&text).unwrap();
            assert_eq!(d.title, "Particle Core clashes with Sodium");
            assert_eq!(d.mods, ["particle_core", "sodium"]);
            assert!(d.detail.contains("Update or remove Particle Core"));
            assert!(d.detail.contains("compatibility with Sodium"));
            assert!(!d.detail.to_lowercase().contains("necronomicon"));
            assert!(!d.repair);
            assert!(d.fix.is_none());
        }
    }

    /// A real run: Forge 1.8.9 (11.15.1.2318) with OptiFine HD U M5 and the Arctic Client, whose
    /// 1.7 item position mixin hooked a Forge call that OptiFine's RenderItem doesn't make.
    const FORGE_ARCTIC_MIXIN: &str =
        include_str!("../tests/fixtures/crash-forge189-optifine-arctic-mixin.log");

    #[test]
    fn forge_injection_error_from_an_arctic_mixin_names_the_mixin() {
        for text in [
            FORGE_ARCTIC_MIXIN.to_owned(),
            FORGE_ARCTIC_MIXIN.replace('\n', "\r\n"),
            // The lines of the report alone.
            "Critical injection failure: Argument modifier method arctic$place(Lnet/minecraft/client/renderer/block/model/ItemCameraTransforms$TransformType;)Lnet/minecraft/client/renderer/block/model/ItemCameraTransforms$TransformType; in arctic-legacy.mixins.json:OldItemPositionMixin failed injection check, (0/1) succeeded. Scanned 0 target(s). No refMap loaded.\nCaused by: org.spongepowered.asm.mixin.injection.throwables.InjectionError: Critical injection failure: Argument modifier method arctic$place(Lnet/minecraft/client/renderer/block/model/ItemCameraTransforms$TransformType;)Lnet/minecraft/client/renderer/block/model/ItemCameraTransforms$TransformType; in arctic-legacy.mixins.json:OldItemPositionMixin failed injection check, (0/1) succeeded. Scanned 0 target(s). No refMap loaded.\njava.lang.NoClassDefFoundError: net/minecraft/client/renderer/entity/RenderItem\n\tat net.minecraft.client.Minecraft.func_71384_a(Minecraft.java:480)\n".to_owned(),
        ] {
            let (d, matched) = diagnose_match(&text, None).unwrap();
            assert_eq!(d.title, "Arctic mixin OldItemPositionMixin failed to apply", "{text}");
            assert!(d.detail.contains("arctic-legacy.mixins.json"));
            assert!(d.detail.contains("bug in Arctic"));
            assert_eq!(d.mods, ["arctic"]);
            assert!(matched.contains("InjectionError"));
            assert_ne!(d.title, "A mod is for a different version");
            assert!(!d.repair);
            assert!(d.fix.is_none());
        }
        // Fabric's line names the owner between the mixin and "failed injection check".
        let fabric = "[main/ERROR] (FabricLoader/Mixin) Mixin apply for mod arctic failed arctic-legacy.mixins.json:OldItemPositionMixin from mod arctic -> net.minecraft.class_918: org.spongepowered.asm.mixin.injection.throwables.InjectionError Critical injection failure: Callback method arctic$place(Lnet/minecraft/class_1799;Lnet/minecraft/class_1087;Lnet/minecraft/class_809$class_811;Lorg/spongepowered/asm/mixin/injection/callback/CallbackInfo;)V in arctic-legacy.mixins.json:OldItemPositionMixin from mod arctic failed injection check, (0/1) succeeded. Scanned 1 target(s). Using refmap arctic-legacy-refmap.json\norg.spongepowered.asm.mixin.injection.throwables.InjectionError: Critical injection failure: Callback method arctic$place(Lnet/minecraft/class_1799;Lnet/minecraft/class_1087;Lnet/minecraft/class_809$class_811;Lorg/spongepowered/asm/mixin/injection/callback/CallbackInfo;)V in arctic-legacy.mixins.json:OldItemPositionMixin from mod arctic failed injection check, (0/1) succeeded. Scanned 1 target(s). Using refmap arctic-legacy-refmap.json\n\tat org.spongepowered.asm.mixin.injection.struct.InjectionInfo.postInject(InjectionInfo.java:531)\n\tat org.spongepowered.asm.mixin.transformer.MixinTargetContext.applyInjections(MixinTargetContext.java:1490)\n";
        for text in [fabric.to_owned(), fabric.replace('\n', "\r\n")] {
            let (d, matched) = diagnose_match(&text, None).unwrap();
            assert_eq!(
                d.title, "Arctic mixin OldItemPositionMixin failed to apply",
                "{text}"
            );
            assert_eq!(d.mods, ["arctic"]);
            assert!(matched.contains("InjectionError: Critical injection failure"));
        }
        // Another mod's mixin is still that mod's, and a plain missing class is still generic.
        let other = "Caused by: org.spongepowered.asm.mixin.injection.throwables.InjectionError: Critical injection failure: Redirector method foo$bar(F)F in othermod.mixins.json:FooMixin failed injection check, (0/1) succeeded. Scanned 1 target(s). No refMap loaded.\njava.lang.NoClassDefFoundError: net/minecraft/client/renderer/entity/RenderItem\n";
        assert!(!diagnose(other).unwrap().title.starts_with("Arctic mixin"));
        let plain = "java.lang.NoClassDefFoundError: net/minecraft/client/renderer/entity/RenderItem\n\tat net.minecraft.client.Minecraft.func_71384_a(Minecraft.java:480)\n";
        assert_eq!(
            diagnose(plain).unwrap().title,
            "A mod is for a different version"
        );
    }

    /// An Arctic mixin line in the log is not enough: it has to be what stopped the game.
    #[test]
    fn arctic_injection_line_is_blamed_only_when_it_is_the_failure() {
        const ARCTIC: &str = "org.spongepowered.asm.mixin.injection.throwables.InjectionError: Critical injection failure: Argument modifier method arctic$place(F)F in arctic-legacy.mixins.json:OldItemPositionMixin failed injection check, (0/1) succeeded. Scanned 0 target(s). No refMap loaded.";
        const OTHER: &str = "org.spongepowered.asm.mixin.injection.throwables.InjectionError: Critical injection failure: Redirector method foo$bar(F)F in othermod.mixins.json:FooMixin from mod othermod failed injection check, (0/1) succeeded. Scanned 1 target(s). Using refmap othermod-refmap.json";
        const MISSING: &str = "java.lang.NoClassDefFoundError: net/minecraft/client/renderer/entity/RenderItem\n\tat net.minecraft.client.Minecraft.func_71384_a(Minecraft.java:480)";
        let arctic_title = "Arctic mixin OldItemPositionMixin failed to apply";

        // On its own it is the failure.
        let alone = format!("{ARCTIC}\n{MISSING}\n");
        assert_eq!(diagnose(&alone).unwrap().title, arctic_title);

        // Arctic's mixin was skipped with a warning; another mod's mixin then really failed.
        for warned in [
            format!(
                "[12:00:00] [main/WARN]: Mixin apply failed arctic-legacy.mixins.json:OldItemPositionMixin -> net.minecraft.client.renderer.entity.RenderItem: {ARCTIC}"
            ),
            format!("[12:00:00] [Client thread/WARN] [mixin]: {ARCTIC}"),
        ] {
            let text = format!("{warned}\n{OTHER}\n{MISSING}\n");
            let (d, matched) = diagnose_match(&text, None).unwrap();
            assert!(!d.title.starts_with("Arctic mixin"), "{}", d.title);
            assert_eq!(d.mods, ["othermod"], "{}", d.title);
            assert!(matched.contains("othermod.mixins.json"), "{matched}");
            assert!(!d.mods.iter().any(|m| m == "arctic"));
        }

        // Only warned about (the mixin was skipped and the game went on): nothing to blame it for.
        let warned_only = format!("[12:00:00] [Client thread/WARN] [mixin]: {ARCTIC}\n{MISSING}\n");
        assert!(diagnose(&warned_only).is_none_or(|d| !d.mods.iter().any(|m| m == "arctic")));

        // Both are real errors: the later one is what the game died of.
        let both = format!("{ARCTIC}\n{OTHER}\n{MISSING}\n");
        let d = diagnose(&both).unwrap();
        assert!(!d.title.starts_with("Arctic mixin"), "{}", d.title);
        assert_eq!(d.mods, ["othermod"]);
        // Another mod's failure first, Arctic's after it: the general mixin diagnosis already names
        // the other mod (its line says whose it is), and that is never replaced.
        let reversed = format!("{OTHER}\n{ARCTIC}\n{MISSING}\n");
        assert_eq!(diagnose(&reversed).unwrap().mods, ["othermod"]);

        // A crash report about something else has its own cause.
        let unrelated = format!(
            "{ARCTIC}\n---- Minecraft Crash Report ----\n// Oops.\n\nTime: 12/15/26 11:27 AM\nDescription: Ticking entity\n\njava.lang.NullPointerException: Ticking entity\n\tat net.minecraft.entity.Entity.func_70071_h_(Entity.java:1)\n\nA detailed walkthrough of the error, its code path and all known details is as follows:\n"
        );
        assert!(
            diagnose(&unrelated).is_none_or(|d| !d.title.starts_with("Arctic mixin")),
            "an unrelated crash is not the mixin's"
        );
    }

    const ARCTIC_INJECTION: &str = "org.spongepowered.asm.mixin.injection.throwables.InjectionError: Critical injection failure: Argument modifier method arctic$place(F)F in arctic-legacy.mixins.json:OldItemPositionMixin failed injection check, (0/1) succeeded. Scanned 0 target(s). No refMap loaded.";
    const MISSING_RENDER_ITEM: &str = "java.lang.NoClassDefFoundError: net/minecraft/client/renderer/entity/RenderItem\n\tat net.minecraft.client.Minecraft.func_71384_a(Minecraft.java:480)";

    /// A later mixin failure of any kind that belongs to another mod is that mod's crash.
    #[test]
    fn a_later_mixin_failure_of_another_mod_is_not_arctics() {
        for later in [
            // Another exception type, a config that isn't called *.mixins.json, an explicit owner.
            "org.spongepowered.asm.mixin.injection.throwables.InvalidInjectionException: @Inject annotation on other$title could not find any targets matching 'init' in net.minecraft.class_442. Using refmap othermod-refmap.json [PREINJECT Applicator Phase -> title-screen-hooks.json:TitleMixin from mod othermod -> Prepare Injections -> handler$zzz000$othermod$other$title]",
            // No owner named, only the other mod's config.
            "org.spongepowered.asm.mixin.throwables.MixinApplyError: Mixin [othermod.mixins.json:FooMixin] from phase [DEFAULT] in config [othermod.mixins.json] FAILED during APPLY",
            "org.spongepowered.asm.mixin.transformer.throwables.InvalidMixinException: @Shadow field foo was not located in the target class. title-screen-hooks.json:TitleMixin",
            "[main/ERROR] (FabricLoader/Mixin) Mixin apply for mod othermod failed othermod.mixins.json:FooMixin from mod othermod -> net.minecraft.class_442: org.spongepowered.asm.mixin.transformer.throwables.InvalidMixinException boom",
        ] {
            let text = format!("{ARCTIC_INJECTION}\n{later}\n{MISSING_RENDER_ITEM}\n");
            let d = diagnose(&text);
            assert!(
                d.as_ref()
                    .is_none_or(|d| !d.title.starts_with("Arctic mixin")
                        && !d.mods.iter().any(|m| m == "arctic")),
                "{later}\n-> {:?}",
                d.map(|d| d.title)
            );
        }
        // With an owner the general diagnosis names that mod, and it is not replaced.
        let owned = format!(
            "{ARCTIC_INJECTION}\norg.spongepowered.asm.mixin.injection.throwables.InvalidInjectionException: @Inject annotation on other$title could not find any targets matching 'init' in net.minecraft.class_442. Using refmap othermod-refmap.json [PREINJECT Applicator Phase -> title-screen-hooks.json:TitleMixin from mod othermod -> Prepare Injections -> handler$zzz000$othermod$other$title]\n{MISSING_RENDER_ITEM}\n"
        );
        let (d, matched) = diagnose_match(&owned, None).unwrap();
        assert_eq!(d.mods, ["othermod"], "{}", d.title);
        assert!(matched.contains("title-screen-hooks.json"), "{matched}");

        // Arctic's own outer errors after its injection failure are the same failure.
        let chain = format!(
            "{ARCTIC_INJECTION}\norg.spongepowered.asm.mixin.transformer.throwables.MixinTransformerError: An unexpected critical error was encountered\n{MISSING_RENDER_ITEM}\n"
        );
        assert_eq!(
            diagnose(&chain).unwrap().title,
            "Arctic mixin OldItemPositionMixin failed to apply"
        );
    }

    /// A WARN entry's exception lines carry no stamp of their own; they are still the warning.
    #[test]
    fn exception_lines_under_a_warning_are_not_arctics_failure() {
        let text = format!(
            "[12:00:00] [main/WARN]: Mixin apply failed arctic-legacy.mixins.json:OldItemPositionMixin -> net.minecraft.client.renderer.entity.RenderItem, the mixin was skipped\n{ARCTIC_INJECTION}\n\tat org.spongepowered.asm.mixin.injection.struct.InjectionInfo.postInject(InjectionInfo.java:468)\nCaused by: {ARCTIC_INJECTION}\n[12:00:01] [main/INFO]: Starting up\n{MISSING_RENDER_ITEM}\n"
        );
        let d = diagnose(&text);
        assert!(
            d.as_ref()
                .is_none_or(|d| !d.mods.iter().any(|m| m == "arctic")),
            "{:?}",
            d.map(|d| d.title)
        );
        // The same lines under an ERROR entry are the failure.
        let fatal = text.replace("main/WARN", "main/ERROR");
        assert_eq!(
            diagnose(&fatal).unwrap().title,
            "Arctic mixin OldItemPositionMixin failed to apply"
        );
    }

    /// Only Arctic's own configs and owner: a mod whose name merely starts with "arctic" is not Arctic.
    #[test]
    fn arctic_named_alike_is_not_arctic() {
        for line in [
            "org.spongepowered.asm.mixin.injection.throwables.InjectionError: Critical injection failure: Callback method fox$hook(F)V in arcticfox.mixins.json:FooMixin from mod arcticfox failed injection check, (0/1) succeeded. Scanned 1 target(s). Using refmap arcticfox-refmap.json",
            "org.spongepowered.asm.mixin.injection.throwables.InjectionError: Critical injection failure: Callback method fox$hook(F)V in arcticfox.mixins.json:FooMixin failed injection check, (0/1) succeeded. Scanned 1 target(s). No refMap loaded.",
            "org.spongepowered.asm.mixin.injection.throwables.InjectionError: Critical injection failure: Callback method fox$hook(F)V in arctic-legacy.mixins.json:FooMixin from mod arcticfox failed injection check, (0/1) succeeded. Scanned 1 target(s).",
        ] {
            let text = format!("{line}\n{MISSING_RENDER_ITEM}\n");
            let d = diagnose(&text);
            assert!(
                d.as_ref()
                    .is_none_or(|d| !d.title.starts_with("Arctic mixin")
                        && !d.mods.iter().any(|m| m == "arctic")),
                "{line}\n-> {:?}",
                d.map(|d| d.title)
            );
        }
        for config in [
            "arctic.mixins.json",
            "arctic-legacy.mixins.json",
            "arctic_forge.mixins.json",
            "arctic.fabric13.mixins.json",
        ] {
            for owner in ["", " from mod arctic"] {
                let text = format!(
                    "org.spongepowered.asm.mixin.injection.throwables.InjectionError: Critical injection failure: Callback method arctic$hook(F)V in {config}:FooMixin{owner} failed injection check, (0/1) succeeded. Scanned 1 target(s).\n{MISSING_RENDER_ITEM}\n"
                );
                assert_eq!(
                    diagnose(&text).unwrap().title,
                    "Arctic mixin FooMixin failed to apply",
                    "{config}{owner}"
                );
            }
        }
    }

    /// The evidence shown is the line of the failure the diagnosis names, not the first match.
    #[test]
    fn arctic_injection_evidence_is_the_failure_used() {
        let first = ARCTIC_INJECTION.replace("OldItemPositionMixin", "EarlierMixin");
        let text = format!("{first}\n{ARCTIC_INJECTION}\n{MISSING_RENDER_ITEM}\n");
        let (d, matched) = diagnose_match(&text, None).unwrap();
        assert_eq!(d.title, "Arctic mixin OldItemPositionMixin failed to apply");
        assert!(matched.contains("OldItemPositionMixin"), "{matched}");
        assert!(!matched.contains("EarlierMixin"), "{matched}");
    }

    const REPORT_323: &str = include_str!("../tests/fixtures/crash-323-title-redirect.log");

    #[test]
    fn report_323_names_the_arctic_redirect_clash() {
        for text in [REPORT_323.to_owned(), REPORT_323.replace('\n', "\r\n")] {
            let (d, matched) = diagnose_match(&text, None).unwrap();
            assert_eq!(d.title, "Arctic Client conflict with mod_id");
            assert_eq!(d.mods, ["mod_id", "arctic"]);
            assert!(d.detail.contains("renderSpace"));
            assert!(d.detail.contains("arctic$backdrop"));
            assert!(!matched.contains("could not be read"));
            assert!(matched.contains("InjectionError"));
            assert!(d.fix.is_none());
            assert!(!d.repair);
        }
    }

    #[test]
    fn redirect_clash_requires_the_same_failing_redirect_and_an_earlier_warning() {
        let (before, failure) = REPORT_323
            .split_once("Caused by: org.spongepowered")
            .unwrap();
        for before in [
            before.replace("swgc.mixins.json", "other.mixins.json"),
            before.replace("MixinTitleScreen", "OtherMixin"),
            before.replace("from mod mod_id", "from mod other"),
            before.replace("renderSpace", "otherHandler"),
            before.replace("class_766;FF", "class_766;F"),
            before.replace("@Redirect conflict", "@ModifyConstant conflict"),
            before.replace("from mod arctic", "from mod mod_id"),
            String::new(),
        ] {
            let text = format!("{before}Caused by: org.spongepowered{failure}");
            let d = diagnose(&text).unwrap();
            assert_eq!(d.title, "mod_id failed to change the game");
            assert_eq!(d.mods, ["mod_id"]);
        }
        let late = format!("Caused by: org.spongepowered{failure}\n{before}");
        assert_eq!(title(&late), "mod_id failed to change the game");
        assert!(diagnose(before).is_none());
    }

    #[test]
    fn redirect_clashes_name_both_mods_when_neither_is_arctic() {
        let d = diagnose(&REPORT_323.replace("arctic", "scenery")).unwrap();
        assert_eq!(d.title, "mod_id clashes with scenery");
        assert_eq!(d.mods, ["mod_id", "scenery"]);
    }

    #[test]
    fn unreadable_refmap_is_never_the_matched_mixin_evidence() {
        // Without an explicit failure owner, the generic config rule matches first.
        let text = REPORT_323.replace(" from mod mod_id failed", " failed");
        let (d, matched) = diagnose_match(&text, None).unwrap();
        assert_eq!(d.title, "Arctic Client conflict with mod_id");
        assert!(matched.contains("InjectionError"));
        assert!(!matched.contains("could not be read"));
        let warning = REPORT_323.lines().next().unwrap();
        assert!(diagnose(warning).is_none());
        let text =
            format!("{warning}\nInvalidMixinException: invalid broken.mixins.json:BrokenMixin");
        let (d, matched) = diagnose_match(&text, None).unwrap();
        assert_eq!(d.mods, ["broken"]);
        assert!(matched.starts_with("InvalidMixinException:"));
    }

    #[test]
    fn fabric_root_injection_owner_wins_over_outer_mixin_blame() {
        for outer in [
            "Mixin apply for mod necronomicon failed necronomicon.mixins.json:OuterMixin",
            "Mixin [necronomicon.mixins.json:OuterMixin] from mod necronomicon failed",
            "Caused by: InvalidInjectionException: invalid necronomicon.mixins.json:OuterMixin from mod necronomicon",
        ] {
            for exception in ["InjectionError:", "InvalidInjectionException:"] {
                let text = format!("{outer}\n{REPORT_310}").replace("InjectionError:", exception);
                let d = diagnose(&text).unwrap();
                assert_eq!(d.mods, ["particle_core", "sodium"], "{outer}");
                assert_eq!(d.title, "Particle Core clashes with Sodium");
            }
        }
    }

    #[test]
    fn fabric_mixin_clash_requires_missing_targets_and_matching_context() {
        for text in [
            REPORT_310.replace("Scanned 0 target(s)", "Scanned 1 target(s)"),
            REPORT_310.replace("class=net.minecraft.class_3940;", "class=net.minecraft.Other;"),
            REPORT_310.replace("me.fzzyhmstrs.particle_core.mixins.BillboardParticleVertexMixin", "me.fzzyhmstrs.particle_core.mixins.OtherMixin"),
            REPORT_310.replace("sodium.mixins.json:me.jellysquid.mods.sodium.mixin.features.render.particle.BillboardParticleMixin", "particle_core.mixins.json:OtherMixin"),
            REPORT_310.replace("failure end", ""),
            REPORT_310.replace("selected target mixin count=2", "selected target mixin count=3\nthird.mixins.json:ThirdMixin"),
            REPORT_310.split_once("---- crash report ----").unwrap().1.to_owned(),
        ] {
            let d = diagnose(&text).unwrap();
            assert_eq!(d.mods, ["particle_core"]);
            assert_eq!(d.title, "particle_core failed to change the game");
        }
        let missing = REPORT_310.replace(
            "Scanned 0 target(s)",
            "could not find any targets matching 'method_3074'",
        );
        assert_eq!(
            diagnose(&missing).unwrap().mods,
            ["particle_core", "sodium"]
        );
    }

    #[test]
    fn fabric_mixin_context_is_scoped_to_one_failure_in_both_log_formats() {
        let (before, context) = REPORT_310.split_once("failure begin").unwrap();
        let (context, after) = context.split_once("failure end").unwrap();
        let prefixed = context
            .lines()
            .map(|l| format!("[Arctic mixin] {l}\n"))
            .collect::<String>();
        let text = format!(
            "{before}[Arctic mixin] failure begin\n{prefixed}[Arctic mixin] failure end{after}"
        );
        assert_eq!(diagnose(&text).unwrap().mods, ["particle_core", "sodium"]);

        // Do not borrow Sodium from a separate failure on the same class.
        let split = context.replace("sodium.mixins.json:", "failure end\nfailure begin\nclass=net.minecraft.class_3940; thread=Render thread\ntargeting mixins (config:class; includes failing mixin):\nsodium.mixins.json:");
        let text = format!("{before}failure begin\n{split}failure end{after}");
        assert_eq!(diagnose(&text).unwrap().mods, ["particle_core"]);

        let text = format!("failure begin\nincomplete context\nfailure end\n{REPORT_310}");
        assert_eq!(diagnose(&text).unwrap().mods, ["particle_core", "sodium"]);
    }

    const CRASH_1109: &str =
        include_str!("../tests/fixtures/crash-1109-replay-bundle-delimiter.log");

    #[test]
    fn crash_1109_arctic_replay_frames_beat_an_unrelated_earlier_mixin_error() {
        let d = diagnose(CRASH_1109).unwrap();
        assert_eq!(d.title, "Arctic Client crashed the game", "{d:?}");
        assert_eq!(d.mods, ["Arctic Client"], "{d:?}");
        assert!(d.detail.contains("part of Arctic"), "{d:?}");
        // Without the stack, the earlier mixin error is all there is to go on.
        let log_only = CRASH_1109.split_once("---- crash report ----").unwrap().0;
        assert_eq!(
            diagnose(log_only).unwrap().title,
            "flashbackextras failed to load"
        );
    }

    #[test]
    fn arctic_as_a_passive_caller_does_not_take_the_blame() {
        // Another mod's frame above Arctic's: that mod threw, Arctic only called it.
        let passive = CRASH_1109.replace(
            "\tat knot//net.minecraft.network.protocol.BundleDelimiterPacket.handle(BundleDelimiterPacket.java:11)\n\tat knot//com.arcticlauncher.mod.replay.ReplayPlayback.apply(ReplayPlayback.java:208)\n\tat knot//com.arcticlauncher.client.replay.ReplayViewer.skipBootstrap",
            "\tat knot//me.example.othermod.Hook.onPacket(Hook.java:40)\n\tat knot//com.arcticlauncher.mod.replay.ReplayPlayback.apply(ReplayPlayback.java:208)\n\tat knot//com.arcticlauncher.client.replay.ReplayViewer.skipBootstrap",
        );
        assert_ne!(passive, CRASH_1109);
        let d = diagnose(&passive).unwrap();
        assert!(!d.title.starts_with("Arctic"), "{d:?}");
        // A mixin handler of another mod above Arctic's frame is that mod's too.
        let callback = passive.replace(
            "me.example.othermod.Hook.onPacket",
            "net.minecraft.client.Minecraft.handler$zzz000$othermod$onTick",
        );
        let d = diagnose(&callback).unwrap();
        assert!(!d.title.starts_with("Arctic"), "{d:?}");
    }

    #[test]
    fn arctic_frames_do_not_hide_memory_or_linkage_failures() {
        let oom = CRASH_1109.replace(
            "java.lang.AssertionError: This packet should be handled by pipeline",
            "java.lang.OutOfMemoryError: Java heap space",
        );
        assert_ne!(
            diagnose(&oom).unwrap().title,
            "Arctic Client crashed the game"
        );
        // With nothing else logged, it is the memory diagnosis.
        let only_oom = "java.lang.OutOfMemoryError: Java heap space\n\tat com.arcticlauncher.mod.NameTagDecor.render(NameTagDecor.java:40)\n";
        assert_eq!(
            diagnose(only_oom).unwrap().title,
            "Minecraft ran out of memory"
        );
        let linkage = CRASH_1109.replace(
            "java.lang.AssertionError: This packet should be handled by pipeline",
            "java.lang.NoSuchMethodError: 'void net.minecraft.class_1.foo()'",
        );
        let d = diagnose(&linkage).unwrap();
        assert_ne!(d.title, "Arctic Client crashed the game", "{d:?}");
    }

    #[test]
    fn forge_304_array_owner_is_a_mixin_failure() {
        let text = "java.lang.NoClassDefFoundError: net/minecraft/client/renderer/texture/TextureAtlasSprite
    at TextureMap.<init>(TextureMap.java:64)
Caused by: org.spongepowered.asm.mixin.transformer.throwables.MixinTransformerError: An unexpected critical error was encountered
Caused by: java.lang.RuntimeException: java.lang.ClassNotFoundException: [Ljava.awt.image.BufferedImage;
    at org.spongepowered.asm.mixin.transformer.MixinPreProcessorStandard.transformMethod(MixinPreProcessorStandard.java:682)
    at org.spongepowered.asm.mixin.transformer.MixinPreProcessorStandard.transform(MixinPreProcessorStandard.java:670)
    at org.spongepowered.asm.mixin.transformer.MixinPreProcessorStandard.attach(MixinPreProcessorStandard.java:267)
    at org.spongepowered.asm.mixin.transformer.MixinPreProcessorStandard.createContextFor(MixinPreProcessorStandard.java:241)
    at org.spongepowered.asm.mixin.transformer.MixinInfo.createContextFor(MixinInfo.java:1144)
    at org.spongepowered.asm.mixin.transformer.MixinApplicatorStandard.apply(MixinApplicatorStandard.java:267)";
        let diagnosis = diagnose(text).unwrap();
        assert_eq!(diagnosis.title, "A mod's mixin failed to apply");
        assert!(diagnosis.mods.is_empty());
        let named = format!(
            "{text}\nMixinTransformerError: arctic-legacy.mixins.json:GlassLegacyImageMixin from mod arctic"
        );
        let diagnosis = diagnose(&named).unwrap();
        assert!(diagnosis.title.contains("arctic"));
        assert!(diagnosis.detail.contains("mixin failed to apply"));
    }

    #[test]
    fn arctic_proxy_hook_target_missing_on_fabric_1_20_is_not_blamed_on_networking_api() {
        // Crashes 806/857: Connection.connect (method_52271) does not exist on 1.20 (1.20.1 and later have it).
        let text = "[main/INFO] (FabricLoader) Loading Minecraft 1.20 with Fabric Loader 0.16.10
[main/INFO] (FabricLoader) Loading 40 mods: arctic@0.6.15, fabric-networking-api-v1@4.0.9+1.20
[main/ERROR] (FabricLoader/Mixin) Mixin apply for mod arctic failed arctic.mixins.json:ConnectionProxyMixin from mod arctic -> net.minecraft.class_2535: org.spongepowered.asm.mixin.injection.throwables.InvalidInjectionException @WrapOperation annotation on arctic$proxyHandshake could not find any targets matching 'method_52271' in net.minecraft.class_2535. Using refmap arctic.refmap.json
org.spongepowered.asm.mixin.injection.throwables.InvalidInjectionException: @WrapOperation annotation on arctic$proxyHandshake could not find any targets matching 'method_52271' in net.minecraft.class_2535 [PREINJECT Applicator Phase -> arctic.mixins.json:ConnectionProxyMixin from mod arctic -> Prepare Injections -> handler$zzz000$arctic$proxyHandshake]
    at org.spongepowered.asm.mixin.transformer.MixinApplicatorStandard.apply(MixinApplicatorStandard.java:300)
    at net.fabricmc.fabric.mixin.networking.client.ClientConnectionMixin (fabric-networking-api-v1.mixins.json)";
        let d = diagnose(text).unwrap();
        assert_eq!(d.mods, ["arctic"], "{d:?}");
        assert!(!d.title.contains("networking"), "{d:?}");
        assert!(d.title.contains("proxy hook"), "{d:?}");
        assert!(d.detail.contains("launcher bug"), "{d:?}");
    }

    #[test]
    fn forge_295_mixin_owner_wins_over_triggering_mods() {
        let failure = "org.spongepowered.asm.mixin.transformer.throwables.MixinTransformerError
Caused by: org.spongepowered.asm.mixin.injection.throwables.InjectionError: Critical injection failure: Redirector superbaddon$modifyExplosionKnockbackForce(Lnet/minecraft/world/entity/LivingEntity;D)D in superbaddon.mixins.json:CustomExplosionMixin failed injection check, (0/1) succeeded. Scanned 1 target(s). Using refmap superbaddon.refmap.json";
        let d = diagnose(&format!("{FORGE_SUSPECTS_295}\n{failure}")).unwrap();
        assert_eq!(d.mods, ["superbaddon"]);
        assert_eq!(d.title, "superbaddon failed to change the game");
        assert!(d.detail.contains("mixin doesn't fit"));
        assert!(
            d.detail.contains(
                "Update superbaddon (or the mod it's an addon for), or remove superbaddon"
            )
        );
    }

    #[test]
    fn generic_mixin_exception_shapes_identify_the_config_owner() {
        for failure in [
            "InvalidInjectionException: target not found superbaddon.mixins.json:CustomExplosionMixin",
            "InvalidMixinException: invalid superbaddon.mixins.json:CustomExplosionMixin",
        ] {
            assert_eq!(diagnose(failure).unwrap().mods, ["superbaddon"]);
        }
        assert!(diagnose("Loaded superbaddon.mixins.json successfully").is_none());
        assert!(
            diagnose("Mixin [ordinary log message\ncontinued] from mod necronomicon").is_none()
        );
    }

    #[test]
    fn mixin_warnings_need_evidence_of_a_failure() {
        for message in [
            "@Mixin target net.minecraft.Foo was not found optional.mixins.json:FooMixin",
            "Mixin apply for mod optional failed optional.mixins.json:FooMixin",
            "Mixin [optional.mixins.json:FooMixin] from mod optional",
            "MixinTransformerError: optional.mixins.json:FooMixin caused by ClassNotFoundException",
            "InjectionError: Critical injection failure in optional.mixins.json:FooMixin from mod optional",
        ] {
            for prefix in ["[16:53:41] [main/WARN]:", "[main/WARN]", "[WARN]"] {
                let log = format!("{prefix} {message}");
                assert!(diagnose(&log).is_none(), "{log}");
                assert!(crate::crash_conflicts::mixin_failure_line(&log).is_none());
            }
        }
        let log = "[main/WARN] @Mixin target net.minecraft.Foo was not found optional.mixins.json:FooMixin\n\
                   Caused by: org.spongepowered.asm.mixin.transformer.throwables.InvalidMixinException: @Mixin target net.minecraft.Foo was not found required.mixins.json:FooMixin";
        assert_eq!(diagnose(log).unwrap().mods, ["required"]);
    }

    #[test]
    fn optional_mixin_warnings_never_supply_mixin_failure_evidence() {
        for warning in [
            HANG_516
                .lines()
                .find(|line| line.contains("@Mixin target "))
                .unwrap(),
            "@Mixin target net.minecraft.Foo was not found optional.mixins.json:FooMixin",
            "@Mixin target example.InvalidMixinException was not found optional.mixins.json:FooMixin",
            "[mixin] @Mixin target example.InvalidMixinException was not found optional.mixins.json:FooMixin from mod optional",
            "[main/WARNING] InvalidMixinException: target not found optional.mixins.json:FooMixin",
            "[main/WARN] InvalidMixinException: target not found optional.mixins.json:FooMixin",
            "[main/WARN] Mixin [optional.mixins.json:FooMixin] from mod optional failed",
            "[main/WARN] Mixin apply for mod optional failed optional.mixins.json:FooMixin",
            "[main/WARN] Mixin [optional.mixins.json:FooMixin] from mod optional skipped",
        ] {
            assert!(diagnose(warning).is_none(), "{warning}");
            let mods = tempfile::tempdir().unwrap();
            assert!(
                crate::crash_conflicts::diagnose_exit_in(warning, 1, mods.path()).is_none(),
                "{warning}"
            );
            let failure = "InvalidMixinException: target not found broken.mixins.json:BrokenMixin";
            let (_, matched) = diagnose_match(&format!("{warning}\n{failure}"), None).unwrap();
            assert_eq!(matched, failure);
        }
    }

    #[test]
    fn forge_295_suspected_mods_include_every_entry_and_keep_versions() {
        for report in [
            FORGE_SUSPECTS_295.to_owned(),
            FORGE_SUSPECTS_295.replace('\n', "\r\n"),
        ] {
            let d = diagnose(&report).unwrap();
            assert_eq!(
                d.mods,
                [
                    "LesRaisins Tactical Equipments (lrtactical), Version: 0.4.4",
                    "Superb Warfare (superbwarfare), Version: 0.8.8",
                ]
            );
        }
        let d =
            diagnose("Suspected Mod: First (first)\n    Second (second)\n\n    Unrelated (other)")
                .unwrap();
        assert_eq!(d.mods, ["First (first)", "Second (second)"]);
        assert!(diagnose("Suspected Mods: None\n\n    Unrelated (other)").is_none());
    }

    #[test]
    fn a_mod_built_for_another_minecraft_version_says_so() {
        let log =
            "Mixin apply for mod reeses-sodium-options failed reeses-sodium-options.mixins.json
            	minecraft: Minecraft 1.21
            	reeses-sodium-options: Reese's Sodium Options 1.8.3+mc1.21.4
            	sodium: Sodium 0.8.13+mc1.21.1
";
        let d = diagnose(log).unwrap();
        assert_eq!(
            d.title,
            "reeses-sodium-options is for another Minecraft version"
        );
        assert!(
            d.detail.contains("built for Minecraft 1.21.4"),
            "{}",
            d.detail
        );
        assert!(d.detail.contains("this game is 1.21"), "{}", d.detail);
        // 1.21.1 builds run on 1.21: not a mismatch.
        let near = "Mixin apply for mod sodium failed sodium.mixins.json
            	minecraft: Minecraft 1.21
            	sodium: Sodium 0.8.13+mc1.21.1
";
        assert_eq!(diagnose(near).unwrap().title, "sodium failed to load");
    }

    /// Crash #1221: only the loader's log lists the mods ("- iris 1.12.3+mc26.3"), and the mixin
    /// failure is an `@Shadow` that is "not located", not an injection error.
    #[test]
    fn a_shadow_miss_in_a_mod_built_for_another_minecraft_version_says_so() {
        let log = "[10:00:00] [main/INFO] (FabricLoader) Loading Minecraft 26.1.2 with Fabric Loader 0.18.1
[10:00:00] [main/INFO] (FabricLoader) Loading 3 mods:
\t- fabric-api 0.150.0+26.1
\t- iris 1.12.3+mc26.3
\t- sodium 0.8.9+mc26.1.2
[10:00:05] [main/ERROR] (mixin) Mixin apply for mod iris failed iris.mixins.json:MixinSystemReport -> net.minecraft.SystemReport: org.spongepowered.asm.mixin.transformer.throwables.InvalidMixinException @Shadow method setDetail in iris.mixins.json:MixinSystemReport from mod iris was not located in the target class net.minecraft.SystemReport. No refMap loaded.
";
        let d = diagnose(log).unwrap();
        assert_eq!(d.title, "iris is for another Minecraft version");
        assert!(
            d.detail
                .contains("iris 1.12.3+mc26.3 is built for Minecraft 26.3"),
            "{}",
            d.detail
        );
        assert!(d.detail.contains("this game is 26.1.2"), "{}", d.detail);
        assert!(!d.title.contains('\u{2014}') && !d.detail.contains('\u{2014}'));
        // The same crash with the version written "+26.3" (Modrinth's own number).
        let plain = log.replace("1.12.3+mc26.3", "1.12.3+26.3");
        assert_eq!(
            diagnose(&plain).unwrap().title,
            "iris is for another Minecraft version"
        );
        // A build for this very game is not blamed on its version.
        let same = log.replace("1.12.3+mc26.3", "1.11.4+mc26.1.2");
        assert_eq!(diagnose(&same).unwrap().title, "iris failed to load");
    }

    const CLASS_TWEAKER_LOG: &str = "[10:00:00] [main/INFO] (FabricLoader) Loading Minecraft 26.1 with Fabric Loader 0.18.1
[10:00:00] [main/INFO] (FabricLoader) Loading 6 mods:
\t- arctic 0.7.11
\t- fabric-api 0.145.0+26.1
\t- iris 1.10.7+mc1.21.11
\t- minecraft 26.1
\t- sodium 0.8.6+mc1.21.11
\t   |-- fabric-lifecycle-events-v1 2.6.15
\t   |    \\-- fabric-api-base 0.4.64
\t   \\-- fabric-rendering-fluids-v1 3.1.0
\t- zzz-lib 1.0.0
[10:00:02] [main/ERROR] (FabricLoader) Uncaught exception in thread \"main\"
java.lang.RuntimeException: Failed to read classTweaker file from mod fabric-lifecycle-events-v1
\tat net.fabricmc.loader.impl.FabricLoaderImpl.setup(FabricLoaderImpl.java:200)
Caused by: net.fabricmc.loader.impl.lib.classtweaker.api.ClassTweakerFormatException: line 1: Namespace (intermediary) does not match current runtime namespace (official)
";

    /// Crash #1243: Sodium and Iris for 1.21.11 in a 26.1 instance; the class tweaker belongs to a
    /// module nested in Sodium.
    #[test]
    fn a_class_tweaker_namespace_mismatch_names_the_top_level_mods() {
        let d = diagnose(CLASS_TWEAKER_LOG).unwrap();
        assert_eq!(
            d.title,
            "Sodium 0.8.6 and Iris 1.10.7 are built for 1.21.11, not 26.1"
        );
        assert!(d.detail.contains("Get the 26.1 versions"), "{}", d.detail);
        assert_eq!(d.mods, vec!["sodium".to_owned(), "iris".to_owned()]);
        assert!(!d.title.contains('\u{2014}') && !d.detail.contains('\u{2014}'));
        // The failure was the only output of the run: the report title is not an exit code.
        let log = format!("{CLASS_TWEAKER_LOG}Game exited with code 1");
        let report = Report::build("26.1", "fabric", "unknown", &[&log], &[], None, None);
        assert!(
            report.title.contains("built for 1.21.11, not 26.1"),
            "{}",
            report.title
        );
        // A mod that is its own top-level entry maps to itself.
        let top =
            CLASS_TWEAKER_LOG.replace("from mod fabric-lifecycle-events-v1", "from mod sodium");
        assert!(
            diagnose(&top)
                .unwrap()
                .title
                .starts_with("Sodium 0.8.6 and Iris")
        );
        // A module printed with "|--" or nested deeper still maps to sodium.
        for id in ["fabric-rendering-fluids-v1", "fabric-api-base"] {
            let nested = CLASS_TWEAKER_LOG.replace(
                "from mod fabric-lifecycle-events-v1",
                &format!("from mod {id}"),
            );
            assert_eq!(
                diagnose(&nested).unwrap().mods,
                vec!["sodium".to_owned(), "iris".to_owned()]
            );
        }
        // The same module under two parents maps to the one built for another version.
        let shared = CLASS_TWEAKER_LOG.replace(
            "\t- zzz-lib 1.0.0\n",
            "\t- zzz-lib 1.0.0\n\t   |-- fabric-lifecycle-events-v1 2.6.15\n",
        );
        assert_eq!(
            diagnose(&shared).unwrap().title,
            "Sodium 0.8.6 and Iris 1.10.7 are built for 1.21.11, not 26.1"
        );
        // The reverse direction reads the same.
        let reverse = CLASS_TWEAKER_LOG.replace(
            "Namespace (intermediary) does not match current runtime namespace (official)",
            "Namespace (official) does not match current runtime namespace (intermediary)",
        );
        assert!(
            diagnose(&reverse)
                .unwrap()
                .title
                .contains("built for 1.21.11")
        );
    }

    #[test]
    fn a_class_tweaker_namespace_mismatch_without_a_minecraft_suffix_names_the_mod() {
        let log = CLASS_TWEAKER_LOG
            .replace("sodium 0.8.6+mc1.21.11", "sodium 0.8.6")
            .replace("iris 1.10.7+mc1.21.11", "iris 1.10.7+build.4");
        let d = diagnose(&log).unwrap();
        assert_eq!(
            d.title,
            "Sodium 0.8.6 ships code for another Minecraft version"
        );
        assert!(
            d.detail.contains("update") || d.detail.contains("updated"),
            "{}",
            d.detail
        );
        assert!(!d.detail.contains("Iris"), "{}", d.detail);
        assert!(!d.title.contains('\u{2014}') && !d.detail.contains('\u{2014}'));
    }

    #[test]
    fn huge_logs_are_cut_on_a_character_boundary() {
        let mut log = "é".repeat(MAX_TEXT);
        log.push_str("java.lang.OutOfMemoryError");
        assert_eq!(title(&log), "Minecraft ran out of memory");
    }

    const SHARED_LOG_LIMIT: usize = 300 * 1024;
    const ANONYMOUS_PC: Own = Own {
        home: None,
        user: None,
    };

    #[test]
    fn shared_log_collapses_tick_spam_before_applying_the_cap() {
        let mods: String = (0..187)
            .map(|i| format!("  mod_{i}: A long mod display name with its version and entrypoint information\n"))
            .collect();
        let startup = format!("[16:35:00] Java 21, GL renderer loaded, 187 mods\n{mods}");
        let error = "[16:35:01] [Render thread/ERROR]: Shader failed\n";
        let message = " [Server thread/INFO] [STDOUT/]: [net.thebrokenscript.plus.procedures.BrokenSunEventProcedure:tryAdvanceDay:33]: [TBS PLUS] Initialized day tracker: 0\n";
        let log = format!(
            "{startup}{error}[16:35:02]{message}{}",
            format!("[16:37:25]{message}").repeat(1907)
        );
        assert!(log.len() > SHARED_LOG_LIMIT);
        assert_eq!(
            shared_log(&log, SHARED_LOG_LIMIT, &ANONYMOUS_PC),
            format!(
                "{startup}{error}[16:35:02]{message}... repeated 1907 more times (until 16:37:25)\n"
            )
        );
    }

    #[test]
    fn shared_log_collapses_short_blocks_and_preserves_a_partial_repeat() {
        for width in 2..=4 {
            let block: String = (0..width).map(|i| format!("message {i}\r\n")).collect();
            let first = block.replace("message", "[16:35:02] message");
            let later = block.replace("message", "[16:35:03] message");
            let partial = "[16:35:04] message 0";
            let log = format!("{first}{later}{later}{partial}");
            assert_eq!(
                shared_log(&log, SHARED_LOG_LIMIT, &ANONYMOUS_PC),
                format!(
                    "{first}... preceding {width} lines repeated 2 more times (until 16:35:03)\r\n{partial}"
                )
            );
        }
        assert_eq!(
            shared_log("same\nsame", SHARED_LOG_LIMIT, &ANONYMOUS_PC),
            "same\n... repeated 1 more times"
        );
    }

    #[test]
    fn shared_log_keeps_complete_head_and_tail_lines_within_the_cap() {
        let log: String = (0..8_000)
            .map(|i| format!("{i:04} {}\n", "line content ".repeat(5)))
            .collect();
        let sent = shared_log(&log, SHARED_LOG_LIMIT, &ANONYMOUS_PC);
        let (head, rest) = sent.split_once("--- ").unwrap();
        let (size, tail) = rest.split_once(" KB cut from the middle ---\n").unwrap();
        assert!(sent.len() <= SHARED_LOG_LIMIT);
        assert!((59 * 1024..=60 * 1024).contains(&head.len()));
        assert!(head.ends_with('\n') && log.starts_with(head));
        assert!(log.ends_with(tail));
        assert_eq!(log.as_bytes()[log.len() - tail.len() - 1], b'\n');
        assert_eq!(
            size.parse::<usize>().unwrap(),
            (log.len() - head.len() - tail.len()).div_ceil(1024)
        );
    }

    #[test]
    fn shared_log_preserves_small_logs_without_repeats() {
        let log = "[16:35:00] Java 21\r\n[16:35:01] GL renderer loaded\r\n[bad time] An error";
        assert_eq!(shared_log(log, log.len(), &ANONYMOUS_PC), log);
        assert_eq!(scrubbed_shared_log("", SHARED_LOG_LIMIT), "");
    }

    fn test_own() -> Own {
        Own {
            home: Some("C:\\Users\\TestUser\u{1F339}".into()),
            user: Some("TestUser\u{1F339}".into()),
        }
    }

    #[test]
    fn a_username_ending_in_an_emoji_is_still_redacted() {
        let own = Own {
            home: None,
            ..test_own()
        };
        let clean = scrub("hello TestUser\u{1F339}, welcome", &own);
        assert_eq!(clean, "hello <user>, welcome");
    }

    #[test]
    fn a_home_cut_at_the_front_of_the_text_or_a_line_is_redacted() {
        let own = test_own();
        for text in [
            "tUser\u{1F339}\\AppData\\Roaming\\x.jar",
            "Users\\TestUser\u{1F339}\\AppData\\x",
            "ser\u{1F339}/AppData/x",
            "first line\nser\u{1F339}\\AppData\\x\nlast",
        ] {
            let clean = scrub(text, &own);
            assert!(clean.contains("<home>"), "{text:?} -> {clean:?}");
            assert!(!clean.contains("ser\u{1F339}"), "{text:?} -> {clean:?}");
        }
        assert_eq!(
            scrub("tUser\u{1F339}\\AppData\\x", &own),
            "<home>\\AppData\\x"
        );
    }

    #[test]
    fn a_home_cut_at_the_back_of_a_line_is_redacted() {
        let own = test_own();
        let clean = scrub(
            "opened C:\\Users\\TestUs\r\nnext\nC:\\Users\\TestUser",
            &own,
        );
        assert_eq!(clean, "opened <home>\r\nnext\n<home>");
        assert_eq!(scrub("see C:/Users/TestU", &own), "see <home>");
    }

    #[test]
    fn a_cut_home_does_not_hit_ordinary_words() {
        let own = test_own();
        for text in [
            "Users of the game\nuser/",
            "ser is a word\n",
            "a cat\\b\nTest\\x",
            "Please sign in on C:\\Users",
            "the file is\\here",
            "ser\\x",
        ] {
            assert_eq!(scrub(text, &own), text, "{text}");
        }
    }

    #[test]
    fn the_launcher_log_cut_mid_line_does_not_leak_the_user_name() {
        let own = test_own();
        let home_line =
            "[Arctic] cwd=C:\\Users\\TestUser\u{1F339}\\AppData\\Roaming\\Arctic\\instances\\one";
        let launcher: Vec<String> = (0..60).map(|_| home_line.to_owned()).collect();
        let launcher_refs: Vec<&str> = launcher.iter().map(String::as_str).collect();
        let report = Report::build_for(
            "1.21.11",
            "Fabric",
            "",
            &["[12:00:00] [main/INFO] Loading Minecraft"],
            &launcher_refs,
            None,
            ReportRun::default(),
            test_own(),
        );
        assert!(report.log.contains("---- launcher log ----"));
        assert!(!report.log.contains("TestUser"), "{}", report.log);
        assert!(!report.log.contains("User\u{1F339}"), "{}", report.log);
        // Every cut size, not just this one: the tail text itself is never cut inside a home path.
        let compact = launcher.join("\n");
        for max in 1..home_line.len() * 2 {
            let sliced = scrub(tail_of(&compact, max), &own);
            assert!(!sliced.contains("User\u{1F339}"), "{max}: {sliced}");
            let lined = scrub(tail_of_lines(&compact, max), &own);
            assert!(!lined.contains("User\u{1F339}"), "{max}: {lined}");
        }
    }

    #[test]
    fn scrubbed_tail_redacts_before_it_cuts() {
        // `scrubbed_tail` reads this PC's own names; cut a line that holds them at every size.
        let own = Own::this_pc();
        let Some(home) = own.home.clone().filter(|h| h.len() > 8) else {
            return;
        };
        let text = format!("start\n{home}\\AppData\\x\n");
        for max in 1..text.len() {
            let sliced = scrubbed_tail(&text, max);
            assert!(!sliced.contains(&home), "{max}: {sliced}");
        }
    }

    #[test]
    fn tail_and_head_of_lines_move_to_line_edges() {
        let text = "abc\ndefg\nhij";
        assert_eq!(tail_of_lines(text, 7), "hij");
        assert_eq!(tail_of_lines(text, 9), "defg\nhij");
        assert_eq!(tail_of_lines("one long line", 4), "line");
        assert_eq!(head_of_lines(text, 6), "abc\n");
        assert_eq!(head_of_lines(text, 8), "abc\ndefg");
        assert_eq!(head_of_lines("one long line", 5), "one l");
    }

    const NON_ANSI_LINE: &str = "[Arctic diagnostics] non-ANSI launch paths: ANSI code page 1252; 94 path(s) rewritten (94 to 8.3 short names, 0 relative to the game folder)\n";
    const SYSTEM_IMAGE_LINE: &str = "Runtime.exit(1) logging failed: Could not initialize class jdk.internal.module.SystemModuleFinders$SystemImage\n";
    const PROBE_LINE: &str = "[Arctic diagnostics] same-runtime java -version: status=exit code: 2; Error: Could not create the Java Virtual Machine.\n";
    const KNOT_LINE: &str = "Error: Could not find or load main class net.fabricmc.loader.impl.launch.knot.KnotClient\n(exit code 1)\n";

    #[test]
    fn the_hard_link_log_line_and_a_healthy_probe_still_name_the_folder_problem() {
        // The shape of log ARC-ZQHUA8 (names scrubbed): junctions and hard links, the probe passes, the
        // loader's main class is "not found" 3 s in, and Runtime.exit logging fails.
        let line = "[Arctic diagnostics] non-ANSI launch paths: ANSI code page 1252; 95 path(s) rewritten (2 through a directory junction, 0 to 8.3 short names, 0 relative to the game folder, 93 hard-linked or copied into an ANSI-safe folder); exe rewritten=junction; cwd rewritten=junction\n";
        let probe = "[Arctic diagnostics] same-runtime java -version: Java 25; status=exit code: 0; openjdk version\n";
        let end = "[Arctic diagnostics] process ended after 3012 ms; exit code 1; pid=1 launch=x; shutdown hook: none; window not opened\n";
        let log = format!("{line}{probe}{KNOT_LINE}{SYSTEM_IMAGE_LINE}{end}");
        let d = diagnose(&log).unwrap();
        assert_eq!(
            d.title,
            "Java can't read its files because of the Windows folder name"
        );
        assert!(
            !d.repair && d.detail.contains("code page 1252"),
            "{}",
            d.detail
        );
    }

    #[test]
    fn an_unreadable_java_runtime_on_a_non_ansi_pc_beats_the_damaged_loader_diagnosis() {
        // The pattern of log ARC-6UPQ4R (names scrubbed).
        let log = format!(
            "──── Launching test-instance (26.4.1) as brksfrb ────\n{NON_ANSI_LINE}[Arctic diagnostics] cwd=C:\\g; canonical cwd=C:\\g; Java executable=C:\\r\\bin\\Arctic Client.exe; Java major=25\n{SYSTEM_IMAGE_LINE}{KNOT_LINE}{PROBE_LINE}"
        );
        let d = diagnose(&log).unwrap();
        assert_eq!(
            d.title,
            "Java can't read its files because of the Windows folder name"
        );
        assert!(!d.repair);
        assert!(d.detail.contains("C:\\ArcticData"), "{}", d.detail);
        assert!(d.detail.contains("Settings > Storage"), "{}", d.detail);
        // The UTF-8 code page does not help an emoji folder (ARC-QC9ZED), so it is not advised.
        assert!(!d.detail.contains("UTF-8"), "{}", d.detail);
        assert!(d.detail.contains("code page 1252"), "{}", d.detail);
        assert!(!d.detail.contains("repair it"), "{}", d.detail);
        assert!(!d.title.contains('\u{2014}') && !d.detail.contains('\u{2014}'));
        // Either sign alone, with the launcher's line, is enough.
        for sign in [SYSTEM_IMAGE_LINE, PROBE_LINE] {
            let d = diagnose(&format!("{NON_ANSI_LINE}{sign}{KNOT_LINE}")).unwrap();
            assert!(d.title.starts_with("Java can't read its files"));
            assert!(!d.repair);
        }
        // Survives the report's redaction: the evidence lines hold no path.
        let kept = scrub(&log, &test_own());
        assert!(
            diagnose(&kept)
                .unwrap()
                .title
                .starts_with("Java can't read")
        );
    }

    #[test]
    fn the_unreadable_runtime_diagnosis_needs_the_non_ansi_evidence() {
        // SystemImage or a probe failure alone is not this.
        for log in [
            format!("{SYSTEM_IMAGE_LINE}{KNOT_LINE}"),
            format!("{PROBE_LINE}{KNOT_LINE}"),
            SYSTEM_IMAGE_LINE.to_string(),
        ] {
            assert!(non_ansi_runtime_diagnosis(&log).is_none(), "{log}");
            if let Some(d) = diagnose(&log) {
                assert!(!d.title.starts_with("Java can't read its files"));
            }
        }
        // A damaged loader with no sign of an unreadable runtime keeps its repair.
        let d = diagnose(KNOT_LINE).unwrap();
        assert_eq!(d.title, "A game file was damaged (the Fabric loader)");
        assert!(d.repair);
        // The non-ANSI line plus a loader failure but no Java failure (or a probe that worked) keeps it too.
        let d = diagnose(&format!(
            "{NON_ANSI_LINE}[Arctic diagnostics] same-runtime java -version: Java 25; status=exit code: 0; openjdk\n{KNOT_LINE}"
        ))
        .unwrap();
        assert!(d.repair);
        let d = diagnose(&format!("{NON_ANSI_LINE}{KNOT_LINE}")).unwrap();
        assert_eq!(d.title, "A game file was damaged (the Fabric loader)");
    }

    const ENDED_LINE: &str = "[Arctic diagnostics] process ended after 2036 ms; exit code 1 (0x00000001; no known NTSTATUS name); pid=1 launch=x; shutdown hook: not installed; window not opened\n";
    const DECODE_LOG: &str = "Exception in thread \"main\" java.lang.IllegalArgumentException: Error decoding percent encoded characters\n\tat java.base/sun.net.www.ParseUtil.decode(ParseUtil.java:218)\n\tat java.base/jdk.internal.loader.FileURLMapper.getPath(FileURLMapper.java:66)\n\tat java.base/jdk.internal.loader.URLClassPath$JarLoader.getJarFile(URLClassPath.java:823)\n";

    fn assert_non_ansi_runtime(log: &str) {
        let d = diagnose(log).unwrap();
        assert!(
            d.title.starts_with("Java can't read its files"),
            "{}",
            d.title
        );
        assert!(!d.repair, "{log}");
        assert!(d.detail.contains("C:\\ArcticData"), "{}", d.detail);
        assert!(!d.title.contains('\u{2014}') && !d.detail.contains('\u{2014}'));
    }

    #[test]
    fn a_class_path_decode_failure_is_the_non_ansi_folder_problem() {
        // The pattern of log ARC-CAQG6P (Java 17, 8.3 names that Java expanded again).
        let log = format!(
            "──── Launching test-instance (1.20.1) as brksfrb ────\n{DECODE_LOG}{ENDED_LINE}{NON_ANSI_LINE}"
        );
        assert_non_ansi_runtime(&log);
        let d = diagnose(&log).unwrap();
        assert!(d.detail.contains("code page 1252"));
        // The stack alone (an older launcher wrote no line on a UTF-8 code page) names it too.
        let d = diagnose(DECODE_LOG).unwrap();
        assert!(!d.repair && !d.detail.contains("code page"), "{}", d.detail);
        assert!(d.detail.contains("C:\\ArcticData"));
        // The launcher line plus an early exit is enough when the stack was cut off.
        let cut = "java.lang.IllegalArgumentException: Error decoding percent encoded characters\n";
        assert_non_ansi_runtime(&format!("{cut}{ENDED_LINE}{NON_ANSI_LINE}"));
        // Survives redaction.
        assert!(diagnose(&scrub(&log, &test_own())).is_some_and(|d| !d.repair));
    }

    #[test]
    fn an_unrelated_percent_decoding_error_is_not_misdiagnosed() {
        let cut = "java.lang.IllegalArgumentException: Error decoding percent encoded characters\n\tat some.mod.Url.read(Url.java:5)\n";
        for log in [
            cut.to_owned(),
            // The launcher line but a long run: not an early exit.
            format!(
                "{cut}{NON_ANSI_LINE}{}",
                ENDED_LINE.replace("2036", "90000")
            ),
            // An early exit but no launcher line.
            format!("{cut}{ENDED_LINE}"),
        ] {
            assert!(non_ansi_runtime_diagnosis(&log).is_none(), "{log}");
        }
    }

    #[test]
    fn a_probe_timeout_or_any_probe_result_does_not_hide_the_non_ansi_cause() {
        // The pattern of crash #1167: SystemImage, loader main class, probe "timed out", line after the exit.
        let tail = format!("{SYSTEM_IMAGE_LINE}{KNOT_LINE}{ENDED_LINE}{NON_ANSI_LINE}");
        for probe in [
            "[Arctic diagnostics] same-runtime java -version: timed out after 3 s\n",
            "[Arctic diagnostics] same-runtime java -version: failed to start: x\n",
            "[Arctic diagnostics] same-runtime java -version: Java 25; status=exit code: 0; openjdk\n",
            PROBE_LINE,
            "",
        ] {
            assert_non_ansi_runtime(&format!("{probe}{tail}"));
        }
        // Without the SystemImage line, the loader's main class within seconds on a non-ANSI PC is the same.
        for probe in [
            "[Arctic diagnostics] same-runtime java -version: timed out after 3 s\n",
            "",
        ] {
            assert_non_ansi_runtime(&format!("{probe}{KNOT_LINE}{ENDED_LINE}{NON_ANSI_LINE}"));
        }
        // No launcher line, a long run or no exit line: the usual diagnosis (and repair) stays.
        let d = diagnose(&format!("{KNOT_LINE}{ENDED_LINE}")).unwrap();
        assert!(d.repair && d.title.contains("Fabric loader"));
        let late = ENDED_LINE.replace("2036", "90000");
        let d = diagnose(&format!("{KNOT_LINE}{late}{NON_ANSI_LINE}")).unwrap();
        assert!(d.repair);
        let d = diagnose(&format!("{NON_ANSI_LINE}{KNOT_LINE}")).unwrap();
        assert!(d.repair);
        // The line in its new shape (junction counts) is still the evidence.
        let junction = NON_ANSI_LINE.replace(
            "94 path(s) rewritten (94 to 8.3 short names, 0 relative to the game folder)",
            "94 path(s) rewritten (93 through a directory junction, 1 to 8.3 short names, 0 relative to the game folder)",
        );
        assert_non_ansi_runtime(&format!(
            "{SYSTEM_IMAGE_LINE}{KNOT_LINE}{ENDED_LINE}{junction}"
        ));
    }

    /// The start-up line of a launcher that took the paths for readable, with these two folders.
    fn startup_line(cwd: &str, java: &str) -> String {
        format!(
            "[Arctic diagnostics] cwd={cwd}; canonical cwd=\\\\?\\{cwd}; Java executable={java}; Java major=25\n"
        )
    }

    #[test]
    fn a_lost_main_class_on_an_emoji_path_without_the_launcher_line_is_the_folder_problem() {
        // The shape of log ARC-QC9ZED: UTF-8 code page, nothing rewritten, a probe that passed.
        let probe = "[Arctic diagnostics] same-runtime java -version: Java 25; status=exit code: 0; openjdk version\n";
        let end = "[Arctic diagnostics] process ended after 1794 ms; exit code 1; pid=1 launch=x; shutdown hook: none; window not opened\n";
        let game = "\\AppData\\Local\\ArcticLauncher\\profiles\\default\\instances\\test-instance\\minecraft";
        let java = "\\AppData\\Local\\ArcticLauncher\\runtimes\\x\\bin\\Arctic Client.exe";
        for home in [
            "C:\\Users\\brksfrb\u{1F339}",
            "C:\\Users\\brksfrb\u{FFFD}",
            "C:\\Users\\brksfrb??",
        ] {
            let line = startup_line(&format!("{home}{game}"), &format!("{home}{java}"));
            let log = format!("{line}{KNOT_LINE}{end}{probe}");
            assert_non_ansi_runtime(&log);
            assert!(!diagnose(&log).unwrap().detail.contains("code page"));
            // Another loader's main class too, and a Java of its own on a plain path.
            let line = startup_line(&format!("{home}{game}"), "C:\\jre\\bin\\javaw.exe");
            assert_non_ansi_runtime(&format!(
                "{line}Error: Could not find or load main class cpw.mods.bootstraplauncher.BootstrapLauncher\n{end}"
            ));
            // A long run is something else.
            let late = end.replace("1794", "90000");
            assert!(
                diagnose(&format!("{line}{KNOT_LINE}{late}"))
                    .unwrap()
                    .repair
            );
        }
        // The new launcher's line on a UTF-8 code page names no code page as the cause.
        let line = NON_ANSI_LINE.replace("1252", "65001");
        let log = format!("{line}{KNOT_LINE}{end}");
        assert_non_ansi_runtime(&log);
        assert!(!diagnose(&log).unwrap().detail.contains("65001"));
    }

    #[test]
    fn a_damaged_loader_on_a_path_java_can_read_is_still_repaired() {
        let end = "[Arctic diagnostics] process ended after 1794 ms; exit code 1; pid=1 launch=x; shutdown hook: none; window not opened\n";
        let root = "\\ArcticLauncher\\profiles\\default\\instances\\test-instance\\minecraft";
        let java = "\\ArcticLauncher\\runtimes\\x\\bin\\Arctic Client.exe";
        let readable = "[Arctic diagnostics] launch paths: ANSI code page 1252; not all ASCII, but Java can read them: unchanged\n";
        for (cwd, exe) in [
            (
                format!("C:\\Users\\brksfrb{root}"),
                format!("C:\\Users\\brksfrb{java}"),
            ),
            // Accents and other letters of the code page, and a redacted home.
            (
                format!("C:\\Users\\José{root}"),
                format!("C:\\Users\\José{java}"),
            ),
            (format!("<home>{root}"), format!("<home>{java}")),
            // Only the game folder or the instance has the emoji: the libraries are elsewhere.
            ("D:\\Games\u{1F339}\\pack".to_owned(), format!("C:{java}")),
            (
                format!("C:{}", root.replace("test-instance", "test\u{1F339}")),
                format!("C:{java}"),
            ),
            (
                "/home/brksfrb\u{1F339}/instances/x".to_owned(),
                "/usr/bin/java".to_owned(),
            ),
        ] {
            let line = startup_line(&cwd, &exe);
            let d = diagnose(&format!("{line}{readable}{KNOT_LINE}{end}")).unwrap();
            assert!(d.repair, "{line}");
            assert_eq!(d.title, "A game file was damaged (the Fabric loader)");
        }
    }

    #[test]
    fn a_silent_exit_with_non_ansi_launch_paths_names_the_user_folder_as_a_likely_cause() {
        let log = "──── Launching Fabric 26.3 (26.3) as Steve ────\n\
                   [Arctic diagnostics] non-ANSI launch paths: ANSI code page 1252; 6 path(s) rewritten (6 to 8.3 short names, 0 relative to the game folder)\n\
                   [Arctic diagnostics] process ended after 2519 ms; exit code 2 (0x00000002; no known NTSTATUS name); pid=1 launch=x; shutdown hook: not installed; window not opened\n";
        let d = silent_exit(log, 2).unwrap();
        assert_eq!(
            d.title,
            "Java may not be able to read the Windows user folder name"
        );
        assert!(d.detail.contains("exit code 2"), "{}", d.detail);
        assert!(d.detail.contains("code page 1252"), "{}", d.detail);
        assert!(d.detail.contains("C:\\ArcticData"), "{}", d.detail);
        assert!(d.detail.contains("may not be the cause"), "{}", d.detail);
        assert!(d.detail.contains("antivirus"), "{}", d.detail);
        // The evidence line has no name in it, so it is still there after redaction.
        let kept = scrub(log, &test_own());
        assert!(kept.contains("non-ANSI launch paths: ANSI code page 1252"));
        // A run that lasted is not this, and a plain silent exit keeps the generic text.
        let long = log.replace("2519 ms", "90000 ms");
        assert!(!silent_exit(&long, 2).unwrap().title.contains("user folder"));
        // No "process ended after N ms" line: nothing says the game stopped early.
        let unknown: String = log
            .lines()
            .filter(|l| !l.contains("process ended after"))
            .map(|l| format!("{l}\n"))
            .collect();
        assert!(
            !silent_exit(&unknown, 2)
                .unwrap()
                .title
                .contains("user folder")
        );
        let plain = "──── Launching Fabric 26.3 (26.3) as Steve ────\n";
        assert!(
            silent_exit(plain, 2)
                .unwrap()
                .title
                .contains("stopped before")
        );
    }

    #[test]
    fn shared_log_scrubs_both_ends_before_cutting_and_keeps_distinct_lines() {
        let own = Own {
            home: Some(r"C:\Users\PlayerName".into()),
            user: Some("PlayerName".into()),
        };
        let startup = "Started at C:\\Users\\PlayerName\\games\n";
        let middle: String = (0..100).map(|i| format!("Loading mod {i}\n")).collect();
        let tail = "--accessToken\nfirst_private_access_token\n--accessToken\nsecond_private_access_token\nPlayerName left";
        let sent = shared_log(&format!("{startup}{middle}{tail}"), 240, &own);
        assert!(sent.starts_with("Started at <home>\\games\n"));
        assert!(sent.contains("cut from the middle"));
        assert!(sent.ends_with("--accessToken\n<hidden>\n--accessToken\n<hidden>\n<user> left"));
    }

    #[test]
    fn shared_log_is_utf8_safe_even_for_tiny_caps_and_long_lines() {
        let log = format!("起動\n{}\nエラー", "界".repeat(100));
        for max in 0..=log.len() {
            let sent = shared_log(&log, max, &ANONYMOUS_PC);
            assert!(sent.len() <= max);
            assert!(!sent.contains('\u{fffd}'));
        }
        let sent = shared_log(&log, 60, &ANONYMOUS_PC);
        assert!(sent.starts_with("起動\n"));
        assert!(sent.ends_with("エラー"));
        let single_line = "界".repeat(100);
        let sent = shared_log(&single_line, 42, &ANONYMOUS_PC);
        assert!(sent.ends_with('界'));
        assert!(sent.len() <= 42);
    }

    #[test]
    fn reports_lose_what_is_personal() {
        let own = Own {
            home: Some(r"C:\Users\brksfrb".into()),
            user: Some("brksfrb".into()),
        };
        let text = "Setting user: Steve\nat C:\\Users\\brksfrb\\AppData\\x.jar\n\
                    --accessToken eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiJ4In0.abcdefghijk1 --uuid 1234\n\
                    mail me at a.b@example.com from 192.168.1.20, brksfrb";
        let clean = scrub(text, &own);
        for secret in [
            "Steve",
            "brksfrb",
            "eyJhbG",
            "a.b@example.com",
            "192.168",
            "1234",
        ] {
            assert!(!clean.contains(secret), "{secret} left in: {clean}");
        }
        assert!(clean.contains("<home>") && clean.contains("<hidden>") && clean.contains("<ip>"));
    }

    #[test]
    fn large_pack_inventory_survives_report_and_transport_limits() {
        let mut written = format!("{}\n\tFabric Mods:\n", "stack frame\n".repeat(3000));
        for i in 0..500 {
            written.push_str(&format!(
                "\t\tmod_{i}: A long display name for mod {i} 1.2.3.4+build-{i}\n"
            ));
        }
        written.push_str("\tLaunched Version: 26.3\n");
        let noise = "noise".repeat(4000);
        let context = "[Arctic mixin] class=net.minecraft.world.entity.item.ItemEntity; role=preloader\n\
            [Arctic mixin] cache lookup=miss\n[Arctic mixin] tick()V\n\
            [Arctic mixin] architectury.mixins.json:MixinItemEntity\n\
            [Arctic mixin] other.json:OtherItemMixin";
        let report = Report::build(
            "26.3",
            "fabric",
            "Crash",
            &[context, &noise],
            &[&noise],
            Some(&written),
            Some(&noise),
        );
        for i in 0..500 {
            assert!(
                report.log.contains(&format!("mod_{i} 1.2.3.4+build-{i}\n")),
                "missing mod {i}"
            );
        }
        assert!(report.log.contains("tick()V"));
        assert!(report.log.contains("other.json:OtherItemMixin"));
        assert!(report.log.len() < 48 * 1024);
        assert!(!report.log.contains("Launched Version 26.3"));
    }

    #[test]
    fn reports_list_the_instance_mod_files_for_any_loader() {
        let dir = tempfile::tempdir().unwrap();
        for name in ["b-mod-1.2.3.4.jar", "A-forge-1.8.9.JAR", "off.jar.disabled"] {
            std::fs::write(dir.path().join(name), []).unwrap();
        }
        std::fs::create_dir(dir.path().join("folder.jar")).unwrap();
        let index = dir.path().join("none.json");
        let files = instance_mod_files(dir.path(), &index);
        assert_eq!(files, "A-forge-1.8.9.JAR\nb-mod-1.2.3.4.jar\n");
        assert_eq!(instance_mod_files(&dir.path().join("missing"), &index), "");

        // A Forge 1.8.9 game that died without printing anything still names its mods.
        let build = |mods| {
            Report::build_with_run(
                "1.8.9",
                "Forge",
                "unknown",
                &[],
                &[],
                None,
                ReportRun {
                    mods,
                    ..Default::default()
                },
            )
        };
        let log = build(Some(files.as_str())).log;
        assert!(log.contains(&format!(
            "---- instance mods (file name | mod version, when known) ----\n{files}"
        )));
        assert!(!build(Some("")).log.contains("instance mods"));
        assert!(!build(None).log.contains("instance mods"));

        let many: String = (0..400).map(|i| format!("mod-{i}-1.0.0.jar\n")).collect();
        let log = build(Some(many.as_str())).log;
        assert!(
            log.contains("---- instance mods (gzip+base64; decoded lines are file name | mod version, when known) ----")
        );
        assert!(log.len() < 48 * 1024);
    }

    #[test]
    fn mod_files_carry_versions_from_jar_metadata_or_the_index() {
        use std::io::Write as _;
        let dir = tempfile::tempdir().unwrap();
        let jar = |name: &str, entry: &str, body: &str| {
            let mut zip =
                zip::ZipWriter::new(std::fs::File::create(dir.path().join(name)).unwrap());
            zip.start_file(entry, zip::write::SimpleFileOptions::default())
                .unwrap();
            zip.write_all(body.as_bytes()).unwrap();
            zip.finish().unwrap();
        };
        jar(
            "fab.jar",
            "fabric.mod.json",
            r#"{"id":"fab","version":"2.5.1"}"#,
        );
        jar(
            "old.jar",
            "mcmod.info",
            r#"[{"modid":"old","version":"0.9"}]"#,
        );
        jar(
            "forge.jar",
            "META-INF/mods.toml",
            "[[mods]]\nmodId=\"forge\"\nversion=\"3.0\"\n",
        );
        std::fs::write(dir.path().join("broken.jar"), b"not a zip").unwrap();
        std::fs::write(dir.path().join("plain.jar"), b"not a zip").unwrap();
        let index = dir.path().join("mods.json");
        std::fs::write(
            &index,
            r#"{"mods":[{"project_id":"p","version_id":"v","title":"T","version_number":"7.7","file_name":"broken.jar","icon_url":null}]}"#,
        )
        .unwrap();
        assert_eq!(
            instance_mod_files(dir.path(), &index),
            "broken.jar | 7.7\nfab.jar | 2.5.1\nforge.jar | 3.0\nold.jar | 0.9\nplain.jar\n"
        );
    }

    #[test]
    fn reports_include_recent_mod_updates() {
        let log = |updates| {
            Report::build_with_run(
                "1.8.9",
                "Forge",
                "unknown",
                &[],
                &[],
                None,
                ReportRun {
                    mod_updates: updates,
                    ..Default::default()
                },
            )
            .log
        };
        let line = "1700000000 | Sodium | 1.0 (a.jar) -> 1.1 (b.jar)\n";
        assert!(log(Some(line)).contains(&format!(
            "---- recent mod updates (unix time | mod | old version (file) -> new version (file)) ----\n{line}"
        )));
        assert!(!log(Some("")).contains("recent mod updates"));
        assert!(!log(None).contains("recent mod updates"));
    }

    #[test]
    fn exceptionally_large_inventory_is_lossless_instead_of_cut_off() {
        use base64::Engine as _;
        use std::io::Read as _;
        let mods: String = (0..3000)
            .map(|i| format!("mod_{i} 1.2.3.4+build-{i}\n"))
            .collect();
        let section = mod_inventory_section(&mods);
        assert!(section.contains("gzip+base64"));
        let encoded = section.lines().nth(1).unwrap();
        let bytes = base64::engine::general_purpose::STANDARD
            .decode(encoded)
            .unwrap();
        let mut decoded = String::new();
        flate2::read::GzDecoder::new(bytes.as_slice())
            .read_to_string(&mut decoded)
            .unwrap();
        assert_eq!(mods, decoded);
        assert!(section.len() < 24 * 1024);
    }

    #[test]
    fn startup_and_agent_inventory_cover_early_crashes_and_nested_mods() {
        let output = "[main/INFO] Loading 4 mods:\n\t- arctic 1.0.0\n\
            \t- architectury 22.0.5\n\t   |-- nested 2.0.0\n\t   \\-- last 3.0.0\n\
            [main/INFO] other message\n- unrelated line\n\
            [Arctic mixin mod] architectury 22.0.5+resolved\n\
            [Arctic mixin mod] polarium 0.31.3";
        let mods = compact_mod_inventory(output, "");
        assert!(mods.contains("arctic 1.0.0\n"));
        assert!(mods.contains("architectury 22.0.5+resolved\n"));
        assert!(mods.contains("nested 2.0.0\n"));
        assert!(mods.contains("last 3.0.0\n"));
        assert!(mods.contains("polarium 0.31.3\n"));
        assert!(!mods.contains("unrelated"));
    }

    #[test]
    fn agent_evidence_is_deduplicated_and_still_scrubbed() {
        let context = "[Arctic mixin] class=example.Item; role=main\n\
            [Arctic mixin] tick()V\n[Arctic mixin] error=message to user@example.com";
        let noise = "unrelated\n".repeat(4000);
        let report = Report::build(
            "26.3",
            "fabric",
            "Crash",
            &[context, context, &noise],
            &[],
            None,
            None,
        );
        assert_eq!(
            mixin_failure_evidence(&format!("{context}\n{context}"))
                .matches("tick()V")
                .count(),
            1
        );
        assert!(report.log.contains("class=example.Item; role=main"));
        assert!(report.log.contains("tick()V"));
        assert!(!report.log.contains("user@example.com"));
    }

    fn illegal_preloader_block(class: &str) -> String {
        format!(
            "[Arctic mixin] failure begin\n[Arctic mixin] class={class}; thread=arctic-preload-1; role=preloader\n\
             [Arctic mixin] error=org.spongepowered.asm.mixin.transformer.throwables.IllegalClassLoadError: Illegal classload request for {class}. Mixin is defined in mixins.iris.json and cannot be referenced directly\n\
             [Arctic mixin] failure end"
        )
    }

    #[test]
    fn preloader_illegal_class_load_is_not_mixin_failure_evidence() {
        let skip = illegal_preloader_block("net.irisshaders.iris.mixin.DimensionTypeAccessor");
        let real = "[Arctic mixin] failure begin\n[Arctic mixin] class=example.Item; thread=arctic-preload-0; role=preloader\n\
             [Arctic mixin] error=java.lang.Error: Critical injection failure\n[Arctic mixin] failure end";
        let main_illegal =
            illegal_preloader_block("example.Other").replace("role=preloader", "role=main");
        let evidence = mixin_failure_evidence(&format!("{skip}\n{real}\n{main_illegal}"));
        assert!(!evidence.contains("DimensionTypeAccessor"));
        assert!(evidence.contains("Critical injection failure"));
        // Only the preloader's expected refusal is dropped; the same error on the main thread stays.
        assert!(evidence.contains("class=example.Other; thread=arctic-preload-1; role=main"));
    }

    const DH_VULKAN_LINE: &str = "[16:57:25] [DH-PostClientInit Thread/FATAL]: The rendering definition [OpenGL]-[OPEN_GL] cannot be used since it's API doesn't match what Minecraft is currently set to use: [VULKAN]. Please either change Minecraft's rendering API or Distant Horizons'.";

    #[test]
    fn distant_horizons_on_vulkan_gets_its_own_headline() {
        let lines = [
            "[16:57:25] [Render thread/INFO]: Running Delayed setup...",
            "[16:57:25] [DH-PostClientInit Thread/INFO]: Setting DH Rendering Engine to: [OPEN_GL]...",
            DH_VULKAN_LINE,
        ];
        let expected = "Distant Horizons doesn't support the Vulkan renderer: switch Minecraft's graphics API to OpenGL or remove Distant Horizons";
        let report = Report::build(
            "26.2",
            "fabric",
            "unknown",
            &lines,
            &[],
            None,
            Some("exit code -805306369 (0xCFFFFFFF)"),
        );
        assert_eq!(report.title, expected);
        assert!(!report.title.contains('\u{2014}'));
        // Not overridden by the generic freeze headline.
        let frozen = [
            "[Arctic diagnostics] hang begin",
            "Render thread sleeping",
            "[Arctic diagnostics] hang end",
            DH_VULKAN_LINE,
        ];
        let report = Report::build(
            "26.2",
            "fabric",
            "unknown",
            &frozen,
            &[],
            None,
            Some("java summary"),
        );
        assert_eq!(report.title, expected);
    }

    #[test]
    fn distant_horizons_headline_needs_the_vulkan_line() {
        let opengl = DH_VULKAN_LINE.replace("[VULKAN]", "[OPEN_GL]");
        let frozen = [
            "[Arctic diagnostics] hang begin",
            "Render thread sleeping",
            "[Arctic diagnostics] hang end",
            opengl.as_str(),
        ];
        let report = Report::build(
            "26.2",
            "fabric",
            "unknown",
            &frozen,
            &[],
            None,
            Some("java summary"),
        );
        assert_eq!(report.title, "The game froze and was closed");
        assert!(!distant_horizons_vulkan_conflict(
            "Using Vulkan with Sodium"
        ));
    }

    #[test]
    fn each_failed_class_keeps_its_own_complete_method_list() {
        let a = "[Arctic mixin] failure begin\n[Arctic mixin] class=A\n[Arctic mixin] tick()V\n[Arctic mixin] failure end";
        let b = a.replace("class=A", "class=B");
        let evidence = mixin_failure_evidence(&format!("{a}\n{b}\n{a}\n{b}"));
        assert_eq!(evidence.matches("tick()V").count(), 2);
        assert_eq!(evidence.matches("failure begin").count(), 2);
        assert_eq!(evidence.matches("failure end").count(), 2);
    }

    #[test]
    fn the_games_session_line_never_leaves_with_its_token() {
        let own = Own {
            home: None,
            user: None,
        };
        // 1.8.9's latest.log: a Microsoft token (a JWT), an old Mojang one, and an offline player.
        let jwt = "eyJraWQiOiJhYzg0YSJ9.eyJ4dWlkIjoiMjUzNTQyIn0.c2lnbmF0dXJlLXBhcnQ";
        let id = "593fd4c3951f39ada7bd19ddba5fcb41";
        for token in [jwt, "0123456789abcdef0123456789abcdef", "0"] {
            let text = format!(
                "[00:16:35] [Client thread/INFO]: Setting user: Steve\n\
                 [00:16:35] [Client thread/INFO]: (Session ID is token:{token}:{id})\n\
                 [00:16:36] [Client thread/INFO]: LWJGL Version: 2.9.4"
            );
            let clean = scrub(&text, &own);
            assert!(
                clean.contains("(Session ID is <hidden>)\n"),
                "not masked: {clean}"
            );
            assert!(!clean.contains(id), "player id left in: {clean}");
            if token.len() > 1 {
                assert!(!clean.contains(token), "token left in: {clean}");
            }
            assert!(clean.contains("LWJGL Version: 2.9.4"));
        }
        // Cut off mid-line (the report keeps a bounded tail): still nothing of the token.
        let cut = scrub(&format!("(Session ID is token:{jwt}"), &own);
        assert_eq!(cut, "(Session ID is <hidden>)");
    }

    #[test]
    fn early_join_exception_survives_the_tail_once_and_report_fits() {
        let npe = "java.lang.NullPointerException: Cannot invoke \"Object.x()\"\n\tat net.minecraft.class_634.method_11109(class_634.java:1)\n\tat net.minecraft.class_634.method_11154(class_634.java:2)";
        let mut log = vec![
            "[12:00:01] [main/INFO]: Starting".to_owned(),
            "[12:00:02] [Render thread/ERROR]: Error on GameJoin".to_owned(),
            "java.lang.NullPointerException: join".to_owned(),
            "\tat com.example.mixin.JoinMixin.onJoin(JoinMixin.java:42)".to_owned(),
            "\tat net.minecraft.class_634.method_11120(class_634.java:9)".to_owned(),
            "Caused by: java.lang.IllegalStateException: boom".to_owned(),
            "\tat com.example.Deep.run(Deep.java:3)".to_owned(),
        ];
        for i in 0..400 {
            log.push(format!(
                "[12:01:{:02}] [Render thread/INFO]: <Bob> {}",
                i % 60,
                "spam ".repeat(40)
            ));
            log.push("[12:01:00] [Render thread/ERROR]: Error executing task on Client".to_owned());
            log.extend(npe.lines().map(str::to_owned));
        }
        let lines: Vec<&str> = log.iter().map(String::as_str).collect();
        let all = lines.join("\n");
        assert!(all.len() > REPORT_LOG_BYTES * 4);
        let report = Report::build("1.16.5", "fabric", "", &lines, &[], None, None);
        let section = first_exceptions(&all);
        assert!(report.log.contains(&section));
        assert!(section.contains("JoinMixin.onJoin(JoinMixin.java:42)"));
        assert!(section.contains("Caused by: java.lang.IllegalStateException"));
        assert_eq!(section.matches("Error executing task on Client").count(), 1);
        assert!(report.log.len() <= 48 * 1024);
        assert_eq!(
            first_exceptions(&all).matches("Error on GameJoin").count(),
            1
        );
    }

    #[test]
    fn oversized_crash_stacks_keep_later_causes_and_worker_frames() {
        let long_stack =
            "\tat knot//net.minecraft.class_638.method_2941(class_638.java:364)\n".repeat(1200);
        let written = include_str!("../tests/fixtures/threading-detector-with-worker.log")
            .replace("Caused by:", &format!("{long_stack}Caused by:"))
            .replace(
                "Particle worker #1:",
                &format!("{long_stack}Particle worker #1:"),
            );
        let report = Report::build("1.20.1", "fabric", "", &[], &[], Some(&written), None);
        assert!(report.log.len() <= REPORT_BYTES);
        assert!(report.log.contains("[crash report section truncated]"));
        assert!(report.log.contains("Example inner cause"));
        assert!(report.log.contains("-- Head --\nThread: Render thread"));
        assert!(report.log.contains("-- Thread dumps --"));
        assert!(report.log.contains("Particle worker #1:"));
        assert!(
            report
                .log
                .contains("BlockSampler.sample(BlockSampler.java:17)")
        );
        assert!(report.log.contains("Mixins in Stacktrace:"));
        assert!(report.log.contains("Suspected Mods:"));
    }

    #[test]
    fn oversized_thread_dump_keeps_inventory_and_first_error_in_the_upload() {
        let stack =
            "\tat knot//net.minecraft.class_638.method_2941(class_638.java:364)\n".repeat(45);
        let threads: String = (0..20).map(|i| format!("Worker #{i}:\n{stack}")).collect();
        let written = include_str!("../tests/fixtures/threading-detector-with-worker.log").replace(
            "Particle worker #1:",
            &format!("{threads}Particle worker #1:"),
        );
        let registry = "[Render thread/WARN] Registry minecraft:item ID mismatch";
        let log = [
            registry,
            "[Arctic mixin] example.mixins.json:ExampleMixin",
            "[Render thread/INFO]: Latest game output",
        ];
        let report = Report::build("1.20.1", "fabric", "", &log, &[], Some(&written), None);

        assert!(report.log.len() <= REPORT_BYTES);
        assert!(report.log.contains(
            "---- first error ----\nCaused by: java.lang.IllegalStateException: Example inner cause"
        ));
        assert!(report.log.contains(
            "---- full mod list (id version) ----\nrender_hooks 1.0.0\nscheduler 3.0.0\nspark_particles 2.0.0\n"
        ));
        assert!(
            report
                .log
                .contains(&format!("---- registry failure context ----\n{registry}"))
        );
        assert!(
            report
                .log
                .contains("---- mixin failure context ----\nexample.mixins.json:ExampleMixin")
        );
        assert!(
            report
                .log
                .contains("[Render thread/INFO]: Latest game output")
        );
        assert!(report.log.contains("-- Thread dumps --"));
        assert!(report.log.contains("[crash report section truncated]"));
        assert_eq!(diagnose(&report.log).unwrap().mods, ["spark_particles"]);
    }

    #[test]
    fn a_report_fits_what_the_server_keeps() {
        let line = "x".repeat(400);
        let lines: Vec<&str> = (0..500).map(|_| line.as_str()).collect();
        let report = Report::build(
            "1.21.4",
            "fabric",
            "Crash",
            &lines,
            &lines,
            Some(&"y".repeat(200_000)),
            Some(&"z".repeat(50_000)),
        );
        assert!(report.log.len() < 48 * 1024);
        assert!(report.log.contains("---- launcher log ----"));
        assert!(report.log.contains("---- crash report ----"));
        assert!(report.log.contains("---- java ----"));
    }
}

#[cfg(test)]
mod native_tests {
    use super::*;

    #[test]
    fn native_library_ownership_uses_the_path_or_the_first_java_frame() {
        let fixture = include_str!("../tests/fixtures/crash-441-native-mod.log");
        let no_package_match = fixture.replace("io.homo.superresolution.", "example.other.");
        let no_path = fixture.replace("config/super_resolution/", "native/");
        let jar_path = no_package_match.replace(
            "config/super_resolution/",
            r"mods\super_resolution-0.9.2-alpha.2+opengl.jar!\",
        );
        for text in [&no_package_match, &no_path, &jar_path] {
            assert_eq!(diagnose(text).unwrap().mods, ["super_resolution"]);
        }

        let windows = no_path
            .replace("SIGILL (0x4)", "EXCEPTION_ILLEGAL_INSTRUCTION (0xc000001d)")
            .replace(
                "libSuperResolution+linux64+release.so",
                "superresolution.dll",
            );
        let diagnosis = diagnose(&windows).unwrap();
        assert!(diagnosis.title.contains("superresolution.dll"));
        assert!(diagnosis.detail.contains("doesn't support"));

        let segfault = windows.replace(
            "EXCEPTION_ILLEGAL_INSTRUCTION",
            "EXCEPTION_ACCESS_VIOLATION",
        );
        assert!(
            diagnose(&segfault)
                .unwrap()
                .detail
                .contains("EXCEPTION_ACCESS_VIOLATION")
        );

        let jvm = fixture.replace("libSuperResolution+linux64+release.so", "libjvm.so");
        let jvm = diagnose(&jvm).unwrap();
        assert_eq!(jvm.title, "The Java runtime crashed (libjvm.so)");
        assert!(jvm.mods.is_empty());
    }

    #[test]
    fn fatal_java_error_uses_the_crashing_thread_or_compile_task() {
        let fatal = format!("{JAVA_FATAL_HEADER}\n#\n#  EXCEPTION_ACCESS_VIOLATION (0xc0000005)");
        for clue in [
            "Current thread (0x1): JavaThread \"C1 CompilerThread0\"",
            "Current thread (0x1): JavaThread \"C2 CompilerThread5\"",
            "Current CompileTask:\nC2: 123 4 example.Class::method (10 bytes)",
        ] {
            let text = format!("{fatal}\n\n{clue}");
            let diagnosis = diagnose(&text).unwrap();
            assert_eq!(diagnosis.title, "Java's JIT compiler crashed");
            assert!(diagnosis.detail.contains("runtime Arctic recommends"));
            assert!(diagnosis.detail.contains("test your RAM"));
            if clue.starts_with("Current CompileTask:") {
                assert!(diagnosis.detail.contains("example.Class::method"));
            }
        }
        let text = format!(
            "[main/WARN]: Mixin apply for mod optional failed optional.mixins.json:FooMixin\n{fatal}\nCurrent thread (0x1): JavaThread \"Render thread\""
        );
        assert_eq!(
            diagnose(&text).unwrap().title,
            "Minecraft crashed in native code"
        );
    }

    #[test]
    fn report_300_native_exit_outranks_resource_pack_and_logged_linkage() {
        let text = include_str!("../tests/fixtures/crash-300-failfast.log");
        assert!(!text.contains("NoSuchMethodError"));
        // Independently verify the stacked linkage fix, without native-exit precedence.
        let without_exit = text
            .lines()
            .filter(|l| !l.contains("exit code"))
            .collect::<Vec<_>>()
            .join("\n");
        assert!(
            diagnose(&without_exit).is_none_or(|d| d.title != "A mod is for a different version")
        );
        let d = diagnose(text).unwrap();
        assert_eq!(d.title, "Minecraft crashed in native code");
        assert!(d.detail.contains("unknown"));
        let noisy =
            format!("[main/ERROR] java.lang.NoSuchMethodError: optional.Integration\n{text}");
        assert_eq!(diagnose(&noisy).unwrap().title, d.title);
        let report = Report::build(
            "1.21.11",
            "Fabric",
            "A mod is for a different version",
            &[text],
            &[],
            None,
            None,
        );
        assert_eq!(report.title, d.title);
        assert!(report.log.contains("matched:"));
    }
    #[test]
    fn native_modules_and_existing_crash_documents() {
        for code in [0xC0000005u32, 0xC0000409, 0xC0000374, 0xC000001D] {
            let text = format!("exit code {} (0x{code:08X})", code as i32);
            let d = diagnose(&text).unwrap();
            assert!(d.title.contains("native code"));
            let heap = code == 0xC0000374;
            assert_eq!(d.title.contains("Windows heap corruption"), heap);
            assert_eq!(d.detail.contains("heap corruption, 0xC0000374"), heap);
            assert_eq!(
                exit_description(code as i32).contains("STATUS_HEAP_CORRUPTION"),
                heap
            );
            for (module, advice) in [
                ("nvoglv64.dll", "graphics driver"),
                ("atio6axx.dll", "graphics driver"),
                ("ig9icd64.dll", "graphics driver"),
                ("jvm.dll", "Java runtime"),
                ("mod-native.dll", "mod"),
            ] {
                let text = format!(
                    "{text}\n[Arctic diagnostics] native fault: module={module}; version=1; exception=0xc0000409; offset=0x123"
                );
                let d = diagnose(&text).unwrap();
                assert!(d.title.contains(module));
                assert!(d.detail.contains(advice));
                let r = Report::build("1", "Fabric", "unknown", &[&text], &[], None, None);
                assert!(r.log.contains("---- diagnostics ----"));
                assert!(r.log.contains("offset=0x123"));
                assert!(
                    native_diagnosis(&format!(
                        "{text}\nA fatal error has been detected by the Java Runtime Environment"
                    ))
                    .is_none()
                );
                assert!(
                    native_diagnosis(&format!("{text}\n---- Minecraft Crash Report ----"))
                        .is_none()
                );
            }
        }
        let owned = "exit code -1073740791 (0xC0000409)\n[Arctic diagnostics] native fault: module=mod-native.dll; version=1; exception=0xc0000409; offset=0x123; bundled mod=voicechat";
        let d = diagnose(owned).unwrap();
        assert!(d.title.contains("voicechat"));
        assert!(d.detail.contains("bundled with voicechat"));
        assert!(native_diagnosis("exit code 1 (0x00000001)").is_none());
    }

    #[test]
    fn a_log_with_only_the_launch_header_is_not_game_output() {
        let header = "──── Launching Fabric 1.21 (1.21) as Steve ────";
        assert!(!has_game_output(header));
        assert!(!has_game_output(&format!("{header}\n\n  \n{header}\n")));
        assert!(!has_game_output(""));
        assert!(has_game_output(&format!(
            "{header}\n[main/INFO]: Setting user"
        )));
    }

    #[test]
    fn a_header_only_log_sends_the_launcher_log_instead() {
        let header = "──── Launching Fabric 1.21 (1.21) as Steve ────";
        let launcher = [
            "[1.00s] [INFO] checking files",
            "[2.00s] [ERROR] java not found",
        ];
        match log_to_send(header, &launcher) {
            LogToSend::NeverStarted(text) => {
                assert!(text.contains("the game never started"));
                assert!(text.ends_with("[2.00s] [ERROR] java not found"));
                assert!(!text.contains("Launching"));
            }
            other => panic!("{other:?}"),
        }
    }

    #[test]
    fn an_empty_log_sends_the_launcher_log_or_nothing() {
        assert!(matches!(
            log_to_send("", &["[1.00s] [INFO] x"]),
            LogToSend::NeverStarted(_)
        ));
        assert_eq!(log_to_send("", &[]), LogToSend::Nothing);
        assert_eq!(log_to_send("  \n", &["", " "]), LogToSend::Nothing);
    }

    #[test]
    fn a_normal_log_is_sent_as_it_is() {
        let log = "──── Launching Fabric 1.21 (1.21) as Steve ────\n[main/INFO]: Loading";
        assert_eq!(
            log_to_send(log, &["[1.00s] [INFO] x"]),
            LogToSend::Game(log.to_owned())
        );
    }
}

#[cfg(test)]
mod jvm_fatal_tests {
    use super::*;

    const LOG: &str = "[22:41:05] [main/INFO]: Loading Minecraft 1.20.1 with Fabric Loader 0.16.9\n[22:41:09] [Render thread/INFO]: Created: 1024x512x4 minecraft:textures/atlas/blocks.png-atlas\n";
    const WARN: &str = "[22:41:07] [main/WARN]: Mixin apply for mod performant failed performant.mixins.json:LevelRendererMixin\n[22:41:07] [main/WARN]: InvalidInjectionException: @Inject target missing performant.mixins.json:LevelRendererMixin from mod performant\n";

    fn hs_err(signal: &str, frame: &str, java: &str) -> String {
        format!(
            "#\n# A fatal error has been detected by the Java Runtime Environment:\n#\n#  {signal} at pc=0x00007ffb86ea5e87, pid=13344, tid=17184\n#\n# Problematic frame:\n# {frame}\n#\n# An error report file with more information is saved as:\n# C:\\Arctic\\hs_err_pid13344.log\n\nJava frames: (J=compiled Java code, j=interpreted, Vv=VM code)\n{java}\n"
        )
    }

    const ACCESS: &str = "EXCEPTION_ACCESS_VIOLATION (0xc0000005)";

    #[test]
    fn warn_mixin_lines_never_hide_a_jvm_access_violation() {
        let text = format!("{LOG}{WARN}{}", hs_err(ACCESS, "V  [jvm.dll+0x2a5e87]", ""));
        let d = diagnose(&text).unwrap();
        assert_eq!(d.title, "The Java runtime crashed (jvm.dll)");
        assert!(d.mods.is_empty());
        assert!(!d.title.contains("failed to change"));
        let (d, _) = java_fatal_diagnosis(&text).unwrap();
        assert!(
            d.detail
                .contains("EXCEPTION_ACCESS_VIOLATION inside jvm.dll")
        );
    }

    #[test]
    fn warn_mixin_lines_alone_blame_nobody() {
        let text = format!(
            "{LOG}{WARN}[22:41:10] [main/WARN]: Mixin transformation of net.minecraft.A failed performant.mixins.json\n"
        );
        assert!(diagnose(&text).is_none());
        let dir = tempfile::tempdir().unwrap();
        let d = crate::crash_conflicts::diagnose_exit_in(&text, 1, &dir.path().join("mods"));
        assert!(d.is_none_or(|d| !d.title.contains("failed to change") && d.mods.is_empty()));
    }

    #[test]
    fn real_mixin_errors_still_blame_the_mod() {
        let text = format!(
            "{LOG}[22:41:10] [main/ERROR]: Mixin apply for mod performant failed performant.mixins.json:LevelRendererMixin\n"
        );
        assert!(diagnose(&text).unwrap().title.contains("erformant"));
    }

    #[test]
    fn hs_err_frame_variants_name_the_library() {
        for (frame, title, detail) in [
            (
                "C  [nvoglv64.dll+0x7a5e87]",
                "The graphics driver crashed (nvoglv64.dll)",
                None,
            ),
            ("C  [atio6axx.dll+0x1b2c3]", "(atio6axx.dll)", None),
            ("C  [igvk64.dll+0x2a5e87]", "(igvk64.dll)", None),
            (
                "C  [lwjgl_opengl.dll+0x1234]",
                "Minecraft crashed in native library lwjgl_opengl.dll",
                None,
            ),
            (
                "V  [libjvm.so+0x9a1b2c]  Symbol::equals+0x1",
                "The Java runtime crashed (libjvm.so)",
                Some("libjvm.so"),
            ),
        ] {
            let signal = if frame.contains(".so") {
                "SIGSEGV (0xb)"
            } else {
                ACCESS
            };
            let text = format!("{LOG}{WARN}{}", hs_err(signal, frame, ""));
            let (d, _) = java_fatal_diagnosis(&text).unwrap();
            assert!(
                d.title.contains(title)
                    || d.title.contains(frame.split(['[', '+']).nth(1).unwrap()),
                "{frame}: {}",
                d.title
            );
            assert!(d.mods.is_empty(), "{frame}");
            if let Some(lib) = detail {
                assert!(d.detail.contains(lib));
            }
            assert!(!d.title.contains("Performant") && !d.title.contains("performant"));
        }
    }

    #[test]
    fn java_frames_are_mentioned_but_not_blamed_for_a_jvm_crash() {
        let mut text = format!(
            "{LOG}[Arctic mixin mod] performant 1.0.0\n{}",
            hs_err(
                ACCESS,
                "V  [jvm.dll+0x2a5e87]",
                "J 1234 c2 com.performant.render.Culler.run()V (10 bytes) @ 0x0000"
            )
        );
        text.push_str("\n---- full mod list (id version) ----\nperformant 1.0.0\n");
        let (d, _) = java_fatal_diagnosis(&text).unwrap();
        assert!(d.title.contains("jvm.dll"));
        assert!(d.mods.is_empty());
    }

    #[test]
    fn referenced_hs_err_file_is_read_before_mod_heuristics() {
        let dir = tempfile::tempdir().unwrap();
        let mods = dir.path().join("mods");
        std::fs::create_dir_all(&mods).unwrap();
        std::fs::write(
            dir.path().join("hs_err_pid13344.log"),
            hs_err(ACCESS, "V  [jvm.dll+0x2a5e87]", ""),
        )
        .unwrap();
        let log = format!(
            "{LOG}{WARN}[22:41:10] [main/ERROR]: Mixin apply for mod performant failed performant.mixins.json\n# An error report file with more information is saved as:\n# C:\\elsewhere\\hs_err_pid13344.log\n"
        );
        let d = crate::crash_conflicts::diagnose_exit_in(&log, 1, &mods).unwrap();
        assert_eq!(d.title, "The Java runtime crashed (jvm.dll)");
        assert!(referenced_hs_err("no report here", dir.path()).is_none());
    }

    const REAL_EXCEPTION: &str = "[20:09:37] [Render thread/INFO]: [System] [CHAT] hello\n[20:09:40] [Render thread/ERROR]: Unreported exception thrown!\njava.lang.ClassCastException: class net.minecraft.class_2680 cannot be cast to class java.lang.Byte (net.minecraft.class_2680 is in unnamed module of loader 'knot' @243c4f91; java.lang.Byte is in module java.base of loader 'bootstrap')\n\tat knot//net.minecraft.class_1297.method_5795(class_1297.java:3016)\n\tat knot//net.caffeinemc.mods.sodium.client.render.SodiumWorldRenderer.isEntityVisible(SodiumWorldRenderer.java:437)\n\tat knot//net.minecraft.class_310.method_1514(class_310.java:966)\n[20:09:40] [Render thread/WARN]: Failed retrieving info for group graphics\n";

    #[test]
    fn java_exception_before_a_jvm_crash_is_the_primary_cause() {
        let text = format!(
            "{LOG}{REAL_EXCEPTION}{}",
            hs_err(ACCESS, "V  [jvm.dll+0x2a5e87]", "")
        );
        let (d, evidence) = java_fatal_diagnosis(&text).unwrap();
        assert_eq!(
            d.title,
            "Minecraft crashed with java.lang.ClassCastException"
        );
        assert!(d.detail.contains("cannot be cast to class java.lang.Byte"));
        assert!(d.detail.contains("SodiumWorldRenderer") || d.detail.contains("class_1297"));
        assert!(d.detail.contains(
            "EXCEPTION_ACCESS_VIOLATION in jvm.dll) while the game was building its crash report"
        ));
        assert!(d.detail.contains("side effect, not the cause"));
        assert!(evidence.starts_with("java.lang.ClassCastException"));
        let d = diagnose(&text).unwrap();
        assert_eq!(
            d.title,
            "Minecraft crashed with java.lang.ClassCastException"
        );
    }

    #[test]
    fn a_jvm_crash_without_a_nearby_java_exception_stays_generic() {
        // Not a crash-causing record: an ordinary logged error is not blamed for the JVM crash.
        let ordinary = "[20:09:40] [Render thread/ERROR]: Failed to load thing\njava.io.IOException: nope\n\tat example.Foo.bar(Foo.java:1)\n";
        let text = format!(
            "{LOG}{ordinary}{}",
            hs_err(ACCESS, "V  [jvm.dll+0x2a5e87]", "")
        );
        let (d, _) = java_fatal_diagnosis(&text).unwrap();
        assert_eq!(d.title, "The Java runtime crashed (jvm.dll)");
        // The exception record is far from the fatal error.
        let filler = "[20:10:00] [Render thread/INFO]: chat line\n".repeat(500);
        let far = format!(
            "{LOG}{REAL_EXCEPTION}{filler}{}",
            hs_err(ACCESS, "V  [jvm.dll+0x2a5e87]", "")
        );
        let (d, _) = java_fatal_diagnosis(&far).unwrap();
        assert_eq!(d.title, "The Java runtime crashed (jvm.dll)");
    }

    #[test]
    fn a_matching_rule_names_the_exception_and_notes_the_jvm_crash() {
        let exception = "[20:09:40] [Render thread/ERROR]: Unreported exception thrown!\njava.lang.OutOfMemoryError: Java heap space\n\tat example.Foo.bar(Foo.java:1)\n";
        let text = format!(
            "{LOG}{exception}{}",
            hs_err(ACCESS, "V  [jvm.dll+0x2a5e87]", "")
        );
        let (d, _) = java_fatal_diagnosis(&text).unwrap();
        assert!(
            !d.title.starts_with("The Java runtime crashed"),
            "{}",
            d.title
        );
        assert!(
            d.detail.contains("side effect, not the cause"),
            "{}",
            d.detail
        );
    }

    #[test]
    fn a_crlf_log_with_non_ascii_text_before_the_exception_is_diagnosed() {
        let exception = "[20:09:40] [Render thread/ERROR]: Unreported exception thrown!\r\njava.lang.OutOfMemoryError: Java heap space\r\n\tat example.Foo.bar(Foo.java:1)\r\n";
        let prefix = "[20:09:37] [Render thread/INFO]: \u{a7}6Gr\u{fc}\u{df}e \u{4f60}\u{597d}\r\n[20:09:38] [Render thread/INFO]: \u{a7}a\u{e9}\r\n";
        let text = format!(
            "{prefix}{exception}{}",
            hs_err(ACCESS, "V  [jvm.dll+0x2a5e87]", "").replace('\n', "\r\n")
        );
        let (d, _) = java_fatal_diagnosis(&text).unwrap();
        assert!(
            d.detail.contains("side effect, not the cause"),
            "{}",
            d.detail
        );
        let at = text.find("[20:09:40]").unwrap();
        let block =
            exception_before_fatal(&text, text.find("# A fatal error").unwrap_or(text.len()))
                .unwrap();
        assert!(block.starts_with("[20:09:40]"), "{block:?}");
        assert_eq!(&text[at..at + 10], "[20:09:40]");
    }

    #[test]
    fn the_root_cause_of_a_caused_by_chain_is_named() {
        let exception = "[20:09:40] [Render thread/ERROR]: Unreported exception thrown!\njava.lang.RuntimeException: Rendering entity\n\tat example.Wrapper.render(Wrapper.java:9)\nCaused by: java.lang.NullPointerException: Cannot invoke \"Object.hashCode()\"\n\tat example.Root.cause(Root.java:42)\n\t... 3 more\n";
        let text = format!(
            "{LOG}{exception}{}",
            hs_err(ACCESS, "V  [jvm.dll+0x2a5e87]", "")
        );
        let (d, evidence) = java_fatal_diagnosis(&text).unwrap();
        assert_eq!(
            d.title,
            "Minecraft crashed with java.lang.NullPointerException"
        );
        assert!(d.detail.contains("example.Root.cause"), "{}", d.detail);
        assert!(evidence.starts_with("java.lang.NullPointerException"));
    }

    #[test]
    fn the_fatal_error_offset_is_found_without_pointer_arithmetic() {
        let text = format!("{LOG}{}", hs_err(ACCESS, "V  [jvm.dll+0x2a5e87]", ""));
        let (start, report, _) = java_fatal_error_at(&text).unwrap();
        assert_eq!(&text[start..start + report.len()], report);
        assert!(text[start..].starts_with(JAVA_FATAL_HEADER));
    }

    const EARLY_TAIL: &str = "Caused by: java.lang.ExceptionInInitializerError: Exception java.lang.IllegalStateException: Can't getDevice() before it was initialized [in thread \"Render thread\"]\n\tat knot//com.mojang.blaze3d.systems.RenderSystem.getDevice(RenderSystem.java:299)\n\tat knot//net.minecraft.class_11228.<clinit>(class_11228.java:87)\n";

    fn early_trace(frames: &str) -> String {
        format!(
            "[Arctic diagnostics] vanilla crash: Initializing game\n\
             java.lang.NoClassDefFoundError: Could not initialize class net.minecraft.class_11228\n\
             \tat knot//net.minecraft.class_757.<init>(class_757.java:176)\n\
             {EARLY_TAIL}{frames}\
             \tat net.fabricmc.loader.impl.FabricLoaderImpl.invokeEntrypoints(FabricLoaderImpl.java:414)\n\
             \tat net.fabricmc.loader.impl.game.minecraft.Hooks.startClient(Hooks.java:52)\n"
        )
    }

    #[test]
    fn early_get_device_from_injected_client_is_named_and_flagged() {
        // Shape of crash #1206: obfuscated frames with control characters and native methods.
        let text = early_trace(
            "\tat u\u{12}\u{1c}\u{6}.\n4\u{18}r\u{1d}c2.\u{10}c(Native Method)\n\
             \tat knot//net.java.l.n(Native Method)\n\
             \tat knot//net.java.l.a(Unknown Source)\n\
             \tat knot//net.java.h.onInitialize(Unknown Source)\n",
        );
        let d = diagnose(&text).unwrap();
        assert_eq!(d.title, "A mod touches rendering too early during startup");
        assert!(d.detail.contains("net.java.h"), "{}", d.detail);
        assert!(d.detail.contains("injected or cheat client"));
        assert!(!d.detail.contains('\u{2013}') && !d.detail.contains('\u{2014}'));
    }

    #[test]
    fn early_get_device_from_normal_mod_is_named_without_cheat_note() {
        let text = early_trace(
            "\tat knot//com.example.nicemod.NiceModClient.onInitializeClient(NiceModClient.java:21)\n",
        );
        let d = diagnose(&text).unwrap();
        assert_eq!(d.title, "A mod touches rendering too early during startup");
        assert!(d.detail.contains("com.example.nicemod.NiceModClient"));
        assert!(!d.detail.contains("cheat"));
    }

    #[test]
    fn early_get_device_without_entrypoint_is_not_claimed() {
        let text =
            format!("{EARLY_TAIL}\tat knot//net.minecraft.class_310.<init>(class_310.java:475)\n");
        assert_ne!(
            diagnose(&text).map(|d| d.title),
            Some("A mod touches rendering too early during startup".to_owned())
        );
    }

    #[test]
    fn missing_class_without_getdevice_is_still_a_version_mismatch() {
        let d = diagnose(
            "java.lang.NoClassDefFoundError: Could not initialize class net.minecraft.class_11228\n\
             \tat knot//net.minecraft.class_757.<init>(class_757.java:176)\n",
        )
        .unwrap();
        assert_eq!(d.title, "A mod is for a different version");
    }

    #[test]
    fn crash_1206_real_trace_names_the_injected_entrypoint() {
        let text = "---- vanilla crash ----\n\
    [Arctic diagnostics] vanilla crash: Initializing game\n\
    [Arctic diagnostics] vanilla crash trace java.lang.NoClassDefFoundError: Could not initialize class net.minecraft.class_11228\n\
    [Arctic diagnostics] vanilla crash trace \tat knot//net.minecraft.class_757.<init>(class_757.java:176)\n\
    [Arctic diagnostics] vanilla crash trace \tat knot//net.minecraft.class_310.<init>(Unknown Source)\n\
    [Arctic diagnostics] vanilla crash trace \tat knot//net.minecraft.client.main.Main.main(Main.java:234)\n\
    [Arctic diagnostics] vanilla crash trace \tat net.fabricmc.loader.impl.game.minecraft.MinecraftGameProvider.launch(MinecraftGameProvider.java:517)\n\
    [Arctic diagnostics] vanilla crash trace \tat net.fabricmc.loader.impl.launch.knot.Knot.launch(Knot.java:72)\n\
    [Arctic diagnostics] vanilla crash trace \tat net.fabricmc.loader.impl.launch.knot.KnotClient.main(KnotClient.java:23)\n\
    [Arctic diagnostics] vanilla crash trace Caused by: java.lang.ExceptionInInitializerError: Exception java.lang.IllegalStateException: Can't getDevice() before it was initialized [in thread \"Render thread\"]\n\
    [Arctic diagnostics] vanilla crash trace \tat knot//com.mojang.blaze3d.systems.RenderSystem.getDevice(RenderSystem.java:299)\n\
    [Arctic diagnostics] vanilla crash trace \tat knot//net.minecraft.class_11228.<clinit>(class_11228.java:87)\n\
    [Arctic diagnostics] vanilla crash trace \tat u\u{12}\u{1c}\u{6}.\n\
    [Arctic diagnostics] vanilla crash trace 4\u{18}r\u{1d}\u{1a}c2\u{f}\u{19}b\u{1d}\u{6}\u{16}\u{6}3\u{19}.\u{10}c\u{c}51\u{19}pkwztsze\u{1}d(Native Method)\n\
    [Arctic diagnostics] vanilla crash trace \tat u\u{12}\u{1c}\u{6}.\n\
    [Arctic diagnostics] vanilla crash trace 4\u{18}r\u{1d}\u{1a}c2\u{f}\u{19}b\u{1d}\u{6}\u{16}\u{6}3\u{19}.\u{b}\u{1f}g\u{13}\u{2}c\u{1d}\u{16}(Unknown Source)\n\
    [Arctic diagnostics] vanilla crash trace \tat u\u{12}\u{1c}\u{6}.zhi\u{6}a\u{15}qp\u{14}\u{7f}\u{16}f\u{17}\u{1e}se\u{1d}\u{1a}jtc\u{14}\u{f}\u{19}b\u{1d}\u{6}\u{16}\u{6}\u{16}\u{19}.\u{b}\u{1f}g\u{13}\u{3}c\u{1d}\u{16}(Unknown Source)\n\
    [Arctic diagnostics] vanilla crash trace \tat u\u{12}\u{1c}\u{6}.zhi\u{6}a\u{15}qp\u{14}\u{7f}\u{16}f\u{17}\u{1e}se\u{1d}\u{1a}jtc\u{14}\u{f}\u{19}b\u{1d}\u{6}\u{16}\u{6}\u{16}\u{19}.\u{b}\u{1f}g\u{13}\u{2}c\u{1d}\u{16}(Unknown Source)\n\
    [Arctic diagnostics] vanilla crash trace \tat u\u{12}\u{1c}\u{6}.4\u{1}2gx\u{1e}seb\u{6}\u{17}k\u{c}\u{19}0\u{4}\u{2}cj\u{f}\u{12}b\u{1d}\u{6}\u{16}\u{6}\u{13}c.\u{b}\u{1f}g\u{13}\u{2}c\u{1d}\u{16}(Unknown Source)\n\
    [Arctic diagnostics] vanilla crash trace \tat u\u{12}\u{1c}\u{6}.um\u{4}n\u{4}y\u{f}l\u{f}cq\u{f}\u{12}b\u{1d}\u{6}\u{16}\u{6}rc.\u{b}\u{1f}g\u{13}\u{2}c\u{1d}\u{16}(Unknown Source)\n\
    [Arctic diagnostics] vanilla crash trace \tat u\u{12}\u{1c}\u{6}.cu\u{5}cw\u{f}\u{13}b\u{1d}\u{6}\u{16}\u{6}f\u{8}.\u{b}\u{1f}g\u{13}\u{2}c\u{1d}\u{16}(Unknown Source)\n\
    [Arctic diagnostics] vanilla crash trace \tat u\u{12}\u{1c}\u{6}.ijn\u{1c}wu\u{5}\u{8}g\u{7f}\u{16}f\u{18}\u{2}3\u{11}s\u{f}h\u{14}\u{b}\u{7}c2\u{15}n\tvocn\u{f}ab\u{1d}\u{6}\u{16}\u{6}dn.\u{b}\u{1f}g\u{13}\u{2}c\u{1d}\u{16}(Unknown Source)\n\
    [Arctic diagnostics] vanilla crash trace \tat u\u{12}\u{1c}\u{6}.ijn\u{1c}wu\u{5}\u{8}g\u{7f}\u{16}f\u{18}\u{2}3\u{11}s\u{f}h\u{14}\u{b}\u{7}c2\u{15}n\tvocn\u{f}ab\u{1d}\u{6}\u{16}\u{6}dn.\u{b}\u{1f}g\u{13}\u{2}c\u{1d}\u{16}(Unknown Source)\n\
    [Arctic diagnostics] vanilla crash trace \tat u\u{12}\u{1c}\u{6}.\n\
    [Arctic diagnostics] vanilla crash trace 4\u{18}r\u{1d}\u{1a}c2\u{f}\u{19}b\u{1d}\u{6}\u{16}\u{6}3\u{19}.\u{b}\u{1f}g\u{13}\u{16}c\u{1d}\u{16}(Unknown Source)\n\
    [Arctic diagnostics] vanilla crash trace \tat u\u{12}\u{1c}\u{6}.\n\
    [Arctic diagnostics] vanilla crash trace 4\u{18}r\u{1d}\u{1a}c2\u{f}\u{19}b\u{1d}\u{6}\u{16}\u{6}3\u{19}.<init>(Unknown Source)\n\
    [Arctic diagnostics] vanilla crash trace \tat knot//net.java.l.n(Native Method)\n\
    [Arctic diagnostics] vanilla crash trace \tat knot//net.java.l.a(Unknown Source)\n\
    [Arctic diagnostics] vanilla crash trace \tat knot//net.java.h.onInitialize(Unknown Source)\n\
    [Arctic diagnostics] vanilla crash trace \tat net.fabricmc.loader.impl.FabricLoaderImpl.invokeEntrypoints(FabricLoaderImpl.java:414)\n\
    [Arctic diagnostics] vanilla crash trace \tat net.fabricmc.loader.impl.game.minecraft.Hooks.startClient(Hooks.java:52)\n\
    [Arctic diagnostics] vanilla crash trace \tat knot//net.minecraft.class_310.<init>(class_310.java:475)\n\
    [Arctic diagnostics] vanilla crash trace \t... 4 more\n\
    ";
        let d = diagnose(text).unwrap();
        assert_eq!(d.title, "A mod touches rendering too early during startup");
        assert!(d.detail.contains("net.java.h"), "{}", d.detail);
        assert!(d.detail.contains("injected or cheat client"));
    }

    const VULKAN_FALLBACK_1219: &str =
        include_str!("../tests/fixtures/crash-1219-vulkan-fallback-startup-hang.log");

    #[test]
    fn recovered_vulkan_failure_with_startup_hang_is_not_a_driver_failure_1219() {
        let (d, matched) = diagnose_match(VULKAN_FALLBACK_1219, None).unwrap();
        assert_eq!(d.title, STARTUP_HANG_TITLE);
        assert_eq!(
            d.title,
            "The game stopped responding while starting and Windows closed it"
        );
        assert!(d.detail.contains("Close other apps"), "{}", d.detail);
        assert!(d.detail.contains("lighter pack"), "{}", d.detail);
        assert!(d.detail.contains("swapping"), "{}", d.detail);
        assert!(!d.title.contains("graphics driver"));
        assert!(!d.detail.contains('\u{2014}'));
        assert!(matched.contains("RandomAccessFile.readBytes0"), "{matched}");
        assert_eq!(first_java_error(VULKAN_FALLBACK_1219, None), None);

        // The same failure logged as an ERROR record is still a recovered one.
        let loud = VULKAN_FALLBACK_1219.replace("Render thread/WARN", "Render thread/ERROR");
        assert_eq!(first_java_error(&loud, None), None);
        assert_eq!(diagnose(&loud).unwrap().title, STARTUP_HANG_TITLE);

        let vulkan_error = "[20:41:19] [Render thread/ERROR] (Minecraft) Failed to create backend Vulkan\ncom.mojang.blaze3d.systems.BackendCreationException: VK_ERROR_INCOMPATIBLE_DRIVER\n\tat knot//com.mojang.blaze3d.vulkan.VulkanBackend.createDevice(VulkanBackend.java:118)\n";
        let loud_log = format!("{vulkan_error}{VULKAN_FALLBACK_1219}");
        for log in [VULKAN_FALLBACK_1219, loud_log.as_str(), loud.as_str()] {
            let lines: Vec<&str> = log.lines().collect();
            let report = Report::build(
                "26.2",
                "Fabric",
                "Game exited with code -805306369 (0xCFFFFFFF)",
                &lines,
                &[],
                None,
                None,
            );
            assert_eq!(report.title, STARTUP_HANG_TITLE);
            for header in [FIRST_ERROR_HEADER, "---- first exceptions ----"] {
                if let Some((_, rest)) = report.log.split_once(header) {
                    let section = rest.split("\n---- ").next().unwrap_or(rest);
                    assert!(
                        !section.contains("class_437") && !section.contains("VK_ERROR"),
                        "{header}: {}",
                        report.log
                    );
                }
            }
        }
    }

    #[test]
    fn unrecovered_vulkan_failure_stays_in_first_exceptions_1219() {
        let log = "[20:41:19] [Render thread/ERROR] (Minecraft) Failed to create backend Vulkan\ncom.mojang.blaze3d.systems.BackendCreationException: VK_ERROR_INCOMPATIBLE_DRIVER\n\tat knot//com.mojang.blaze3d.vulkan.VulkanBackend.createDevice(VulkanBackend.java:118)\n";
        assert!(first_exceptions(log).contains("VK_ERROR_INCOMPATIBLE_DRIVER"));
    }

    const LEGACY_FORGE_HANG_1245: &str =
        include_str!("../tests/fixtures/crash-1245-legacy-forge-hang.log");

    #[test]
    fn legacy_forge_loading_hang_names_the_network_timeout_1245() {
        let (d, matched) = diagnose_match(LEGACY_FORGE_HANG_1245, None).unwrap();
        assert_eq!(d.title, LOADING_HANG_TITLE);
        assert_eq!(
            d.title,
            "The game stopped responding while loading mods and Windows closed it"
        );
        assert!(d.detail.contains("Wait instead of closing"), "{}", d.detail);
        assert!(d.detail.contains("Not Responding"), "{}", d.detail);
        assert!(d.detail.contains("fewer or lighter mods"), "{}", d.detail);
        assert!(d.detail.contains("MoBends"), "{}", d.detail);
        assert!(d.detail.contains("network connection"), "{}", d.detail);
        assert!(d.detail.contains("timed out"), "{}", d.detail);
        assert!(!d.detail.contains('\u{2014}'));
        assert!(matched.contains("Connection timed out"), "{matched}");
        let lines: Vec<&str> = LEGACY_FORGE_HANG_1245.lines().collect();
        let report = Report::build(
            "1.12.2",
            "Forge",
            "Game exited with code -805306369 (0xCFFFFFFF)",
            &lines,
            &[],
            None,
            None,
        );
        assert_eq!(report.title, LOADING_HANG_TITLE);
    }

    #[test]
    fn plain_latest_log_loading_hang_is_detected_1245() {
        let log = "[14:43:00] [main/INFO] [FML]: Forge Mod Loader version 14.23.5.2859 for Minecraft 1.12.2 loading\n\
[14:43:20] [Client thread/INFO] [FML]: Loading mods\n\
[14:43:46] [Client thread/INFO] [STDERR]: [com.example.netmod.Updater:check:56]: java.net.SocketTimeoutException: connect timed out\n\
(exit code -805306369 (0xCFFFFFFF))\n";
        let d = diagnose(log).unwrap();
        assert_eq!(d.title, LOADING_HANG_TITLE);
        assert!(
            d.detail.contains("com.example.netmod.Updater"),
            "{}",
            d.detail
        );
        // Without a timeout the headline and wait advice stay, with no network claim.
        let quiet = log.replace("SocketTimeoutException: connect timed out", "done");
        let d = diagnose(&quiet).unwrap();
        assert_eq!(d.title, LOADING_HANG_TITLE);
        assert!(!d.detail.contains("network"), "{}", d.detail);
        assert!(d.detail.contains("Wait instead"), "{}", d.detail);
    }

    #[test]
    fn loading_hang_needs_loading_lines_and_no_world_1245() {
        let in_world = LEGACY_FORGE_HANG_1245.replace(
            "SEVERE: Connection timed out: connect",
            "SEVERE: Connection timed out: connect\n[stdout] Joining world",
        );
        assert_ne!(
            diagnose(&in_world).map(|d| d.title),
            Some(LOADING_HANG_TITLE.to_owned())
        );
        let menu = "[14:43:00] [Render thread/INFO] (Minecraft) Setting user: brksfrb\n[14:50:00] [Render thread/INFO] (Minecraft) Reloading ResourceManager\n(exit code -805306369 (0xCFFFFFFF))\n";
        assert_eq!(diagnose(menu).map(|d| d.title), None);
        let no_exit = LEGACY_FORGE_HANG_1245.replace("0xCFFFFFFF", "0x00000001");
        assert_ne!(
            diagnose(&no_exit).map(|d| d.title),
            Some(LOADING_HANG_TITLE.to_owned())
        );
    }

    #[test]
    fn startup_hang_without_low_memory_or_file_frame_keeps_a_plain_hint_1219() {
        let roomy = VULKAN_FALLBACK_1219
            .replace("3985 MB total, 253 MB free", "16384 MB total, 8000 MB free");
        let d = diagnose(&roomy).unwrap();
        assert_eq!(d.title, STARTUP_HANG_TITLE);
        assert!(!d.detail.contains("swapping"), "{}", d.detail);
    }

    #[test]
    fn vulkan_failure_without_opengl_fallback_keeps_the_driver_diagnosis_1219() {
        let log = "[20:41:19] [Render thread/ERROR] (Minecraft) Failed to create backend Vulkan\ncom.mojang.blaze3d.systems.BackendCreationException: VK_ERROR_INCOMPATIBLE_DRIVER\n\tat knot//com.mojang.blaze3d.vulkan.VulkanBackend.createDevice(VulkanBackend.java:118)\n";
        let d = diagnose(log).unwrap();
        assert_eq!(d.title, "The graphics driver failed");
        assert!(d.detail.contains("VK_ERROR_INCOMPATIBLE_DRIVER"));
        assert!(
            first_java_error(log, None).is_some_and(|e| e.contains("BackendCreationException"))
        );
        // A fallback logged BEFORE the failure does not recover it.
        let before = format!(
            "[20:41:00] [Render thread/INFO] (Minecraft) Using graphics backend OpenGL\n{log}"
        );
        assert_eq!(
            diagnose(&before).unwrap().title,
            "The graphics driver failed"
        );
    }

    #[test]
    fn modmenu_badoptimizations_error_is_never_the_first_error_1219() {
        let log = "[20:42:40] [Render thread/ERROR] (FabricLoader/ModMenu) badoptimizations provides a broken implementation of ModMenuApi\njava.lang.NoClassDefFoundError: net/minecraft/class_437\n\tat knot//example.Foo.bar(Foo.java:1)\n";
        assert_eq!(first_java_error(log, None), None);
    }

    const REPORT_1241: &str = include_str!("../tests/fixtures/crash-1241-iris-without-sodium.log");

    #[test]
    fn report_1241_says_iris_needs_sodium() {
        for text in [REPORT_1241.to_owned(), REPORT_1241.replace('\n', "\r\n")] {
            let d = diagnose(&text).unwrap();
            assert_eq!(d.title, IRIS_NEEDS_SODIUM_TITLE);
            assert_eq!(d.mods, ["iris", "sodium"]);
            assert!(d.detail.contains("Add Sodium"), "{}", d.detail);
            assert!(d.detail.contains("remove Iris"), "{}", d.detail);
            assert!(!d.title.contains('\u{2014}') && !d.detail.contains('\u{2014}'));
        }
        let lines: Vec<&str> = REPORT_1241.lines().collect();
        let upload = Report::build(
            "1.21.1",
            "NeoForge",
            "Iris crashed the game",
            &lines,
            &[],
            None,
            None,
        );
        assert_eq!(upload.title, IRIS_NEEDS_SODIUM_TITLE);
    }

    #[test]
    fn iris_needs_sodium_needs_both_a_missing_sodium_class_and_iris() {
        let error = "Caused by: java.lang.NoClassDefFoundError: net/caffeinemc/mods/sodium/api/vertex/serializer/VertexSerializer\n";
        // Sodium's class missing, but Iris isn't there: some other mod's problem.
        assert_eq!(iris_without_sodium_diagnosis(error), None);
        // Only the warnings of Iris's own mixins: the game may well have started.
        let warnings = "[18:49:07] [main/WARN]: Error loading class: net/caffeinemc/mods/sodium/client/render/SodiumWorldRenderer (java.lang.ClassNotFoundException: net.caffeinemc.mods.sodium.client.render.SodiumWorldRenderer)\n[18:49:07] [main/WARN]: @Mixin target net.caffeinemc.mods.sodium.client.render.SodiumWorldRenderer was not found mixins.iris.compat.sodium.json:MixinSodiumWorldRenderer from mod iris\n";
        assert_eq!(iris_without_sodium_diagnosis(warnings), None);
        let both = format!("{warnings}{error}");
        assert_eq!(
            iris_without_sodium_diagnosis(&both).unwrap().0.title,
            IRIS_NEEDS_SODIUM_TITLE
        );
    }
}
