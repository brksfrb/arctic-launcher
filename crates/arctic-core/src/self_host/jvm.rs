//! The Java command line of a server.

use super::config::{JvmPreset, ServerConfig, Software};
use crate::loaders::util::compare_versions;
use crate::{Error, Result};

/// Above this much memory Aikar's guide uses larger G1 regions.
const LARGE_HEAP_MB: u32 = 12 * 1024;

/// Everything between `java` and the server's own arguments, `-jar` left out.
pub fn flags(config: &ServerConfig, java_major: u32) -> Vec<String> {
    let mut out = vec![
        format!("-Xms{}M", config.ram_mb),
        format!("-Xmx{}M", config.ram_mb),
    ];
    let mut add = |flags: &[&str]| out.extend(flags.iter().map(|f| (*f).to_owned()));
    match config.jvm_preset {
        JvmPreset::Basic => {}
        JvmPreset::Zgc if java_major >= 21 => {
            add(&["-XX:+UseZGC"]);
            // On by default from 23, gone as a switch after that.
            if java_major < 23 {
                add(&["-XX:+ZGenerational"]);
            }
            add(&["-XX:+DisableExplicitGC", "-XX:+PerfDisableSharedMem"]);
        }
        JvmPreset::Zgc | JvmPreset::Aikar => {
            add(aikar_common());
            add(if config.ram_mb > LARGE_HEAP_MB {
                &[
                    "-XX:G1NewSizePercent=40",
                    "-XX:G1MaxNewSizePercent=50",
                    "-XX:G1HeapRegionSize=16M",
                    "-XX:G1ReservePercent=15",
                    "-XX:InitiatingHeapOccupancyPercent=20",
                ]
            } else {
                &[
                    "-XX:G1NewSizePercent=30",
                    "-XX:G1MaxNewSizePercent=40",
                    "-XX:G1HeapRegionSize=8M",
                    "-XX:G1ReservePercent=20",
                    "-XX:InitiatingHeapOccupancyPercent=15",
                ]
            });
        }
    }
    out.extend(split_args(&config.jvm_args).unwrap_or_default());
    let mut add = |flags: &[&str]| out.extend(flags.iter().map(|f| (*f).to_owned()));
    add(&[
        "-Dfile.encoding=UTF-8",
        "-Dstdout.encoding=UTF-8",
        "-Dstderr.encoding=UTF-8",
        // Paper's console: plain line input from us, colors kept for the console view.
        "-Dterminal.jline=false",
        "-Dterminal.ansi=true",
        // Log4Shell on Log4j 2.10 to 2.14 (Minecraft 1.17 to 1.18); older ones: `log4j_config`.
        "-Dlog4j2.formatMsgNoLookups=true",
    ]);
    out
}

const MAX_ARGS_CHARS: usize = 4000;

/// Arguments as typed, split at blanks outside of double quotes. `None`: a quote is left open.
fn split_args(text: &str) -> Option<Vec<String>> {
    let mut out: Vec<String> = Vec::new();
    let (mut quoted, mut inside) = (false, false);
    for c in text.chars() {
        if c == '"' {
            quoted = !quoted;
        } else if c.is_whitespace() && !quoted {
            inside = false;
            continue;
        }
        if !inside {
            out.push(String::new());
            inside = true;
        }
        if c != '"'
            && let Some(arg) = out.last_mut()
        {
            arg.push(c);
        }
    }
    (!quoted).then_some(out)
}

/// The player's own arguments, when Java would take them as options. What is not an option would be
/// taken for the program to run, and memory has a setting of its own.
pub(super) fn check_args(text: &str) -> Result<String> {
    // Pasted flags often come on several lines.
    let text = text.split_whitespace().collect::<Vec<_>>().join(" ");
    let bad = |arg: &str| {
        Err(Error::Other(format!(
            "\"{arg}\" can't be used as a Java argument."
        )))
    };
    if text.chars().count() > MAX_ARGS_CHARS || text.chars().any(char::is_control) {
        return Err(Error::Other("Those Java arguments are too long.".into()));
    }
    let Some(args) = split_args(&text) else {
        return Err(Error::Other(
            "A quotation mark is missing in the Java arguments.".into(),
        ));
    };
    let mut takes_value = false;
    for arg in &args {
        if std::mem::take(&mut takes_value) {
            continue;
        }
        let lower = arg.to_ascii_lowercase();
        if ["-xmx", "-xms"].iter().any(|own| lower.starts_with(own)) {
            return Err(Error::Other(
                "Set the memory with its slider, not in the Java arguments.".into(),
            ));
        }
        if !arg.starts_with('-')
            || arg.len() < 2
            || matches!(lower.as_str(), "-jar" | "-cp" | "-classpath" | "--")
        {
            return bad(arg);
        }
        // `--add-opens java.base/java.lang=ALL-UNNAMED`
        takes_value = lower.starts_with("--add-") && !lower.contains('=');
    }
    match args.last() {
        Some(last) if takes_value => bad(last),
        _ => Ok(text),
    }
}

/// Aikar's flags without `AlwaysPreTouch`: that one takes all of the server's memory from the PC
/// at once, which is right for a dedicated machine and wrong for one that also runs the game.
fn aikar_common() -> &'static [&'static str] {
    &[
        "-XX:+UseG1GC",
        "-XX:+ParallelRefProcEnabled",
        "-XX:MaxGCPauseMillis=200",
        "-XX:+UnlockExperimentalVMOptions",
        "-XX:+DisableExplicitGC",
        "-XX:G1HeapWastePercent=5",
        "-XX:G1MixedGCCountTarget=4",
        "-XX:G1MixedGCLiveThresholdPercent=90",
        "-XX:G1RSetUpdatingPauseTimePercent=5",
        "-XX:SurvivorRatio=32",
        "-XX:+PerfDisableSharedMem",
        "-XX:MaxTenuringThreshold=1",
    ]
}

/// Mojang's logging configuration against Log4Shell for old Mojang server jars (their Log4j ignores
/// `formatMsgNoLookups`): its file name and SHA-1. Paper and Purpur fixed their own builds.
pub(super) fn log4j_config(
    software: Software,
    version: &str,
) -> Option<(&'static str, &'static str)> {
    if !matches!(software, Software::Vanilla | Software::Fabric)
        || !version.starts_with("1.")
        || compare_versions(version, "1.7").is_lt()
        || compare_versions(version, "1.17").is_ge()
    {
        return None;
    }
    Some(if compare_versions(version, "1.12").is_lt() {
        (
            "log4j2_17-111.xml",
            "dd2b723346a8dcd48e7f4d245f6bf09e98db9696",
        )
    } else {
        (
            "log4j2_112-116.xml",
            "02937d122c86ce73319ef9975b58896fc1b491d1",
        )
    })
}

#[cfg(test)]
mod tests {
    use super::super::config::tests::new_server;
    use super::*;

    fn config(preset: JvmPreset, ram_mb: u32) -> ServerConfig {
        ServerConfig {
            jvm_preset: preset,
            ram_mb,
            ..ServerConfig::create(&new_server("x"), &[], None).unwrap()
        }
    }

    fn has(flags: &[String], flag: &str) -> bool {
        flags.iter().any(|f| f == flag)
    }

    #[test]
    fn memory_limits_match_the_setting_in_every_preset() {
        for preset in JvmPreset::ALL {
            let flags = flags(&config(preset, 3072), 21);
            assert!(has(&flags, "-Xms3072M") && has(&flags, "-Xmx3072M"));
        }
    }

    #[test]
    fn own_arguments_come_after_the_preset_and_cannot_replace_the_server() {
        let c = ServerConfig {
            jvm_args: check_args("-Da=1\n  \"-Db=two words\" --add-opens a/b=ALL-UNNAMED").unwrap(),
            ..config(JvmPreset::Basic, 1024)
        };
        let flags = flags(&c, 21);
        assert_eq!(
            flags[2..6],
            ["-Da=1", "-Db=two words", "--add-opens", "a/b=ALL-UNNAMED"]
        );
        assert_eq!(check_args("  ").unwrap(), "");
        for bad in [
            "evil.jar",
            "-Da=1 Main",
            "-jar",
            "-cp x",
            "-Xmx9G",
            "-xms1G",
            "@file",
            "-",
            "\"-Da",
            "--add-opens",
        ] {
            assert!(check_args(bad).is_err(), "{bad}");
        }
    }

    #[test]
    fn zgc_needs_java_21_and_drops_the_old_switch_later() {
        let c = config(JvmPreset::Zgc, 4096);
        let on = |java| flags(&c, java);
        assert!(has(&on(17), "-XX:+UseG1GC") && !has(&on(17), "-XX:+UseZGC"));
        assert!(has(&on(21), "-XX:+UseZGC") && has(&on(21), "-XX:+ZGenerational"));
        assert!(has(&on(25), "-XX:+UseZGC") && !has(&on(25), "-XX:+ZGenerational"));
        assert!(!has(&on(25), "-XX:+UseG1GC"));
    }

    #[test]
    fn aikar_uses_larger_regions_for_large_heaps_and_never_pretouches() {
        let small = flags(&config(JvmPreset::Aikar, 2048), 8);
        let large = flags(&config(JvmPreset::Aikar, 16 * 1024), 21);
        assert!(has(&small, "-XX:G1HeapRegionSize=8M"));
        assert!(has(&large, "-XX:G1HeapRegionSize=16M"));
        assert!(!has(&small, "-XX:+AlwaysPreTouch"));
        // Experimental flags come after their unlock.
        let at = |f: &str| small.iter().position(|x| x == f).unwrap();
        assert!(at("-XX:+UnlockExperimentalVMOptions") < at("-XX:G1NewSizePercent=30"));
    }

    #[test]
    fn only_old_mojang_jars_need_the_log_configuration() {
        let file = |s, v| log4j_config(s, v).map(|c| c.0);
        assert_eq!(file(Software::Vanilla, "1.8.9"), Some("log4j2_17-111.xml"));
        assert_eq!(file(Software::Vanilla, "1.12"), Some("log4j2_112-116.xml"));
        assert_eq!(file(Software::Fabric, "1.16.5"), Some("log4j2_112-116.xml"));
        assert_eq!(file(Software::Vanilla, "1.6.4"), None);
        assert_eq!(file(Software::Vanilla, "1.17"), None);
        assert_eq!(file(Software::Vanilla, "26.1"), None);
        assert_eq!(file(Software::Paper, "1.12.2"), None);
    }
}
