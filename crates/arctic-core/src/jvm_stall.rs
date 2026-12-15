//! Tells a freeze caused by one mod apart from the whole JVM being stopped (a long
//! safepoint or GC pause), where every thread, including the watchdog, stands still.

use regex::Regex;

/// Title used when the whole game was paused.
pub const TITLE: &str = "The whole game paused (JVM-wide stall)";

pub const DETAIL: &str = "The Java process itself was stopped (a long garbage-collection or safepoint pause, or the OS paused it), so every thread stood still. The mod on the client thread's stack was only waiting with everything else. Give the game more memory, close other heavy programs, or try a different garbage collector setting.";

struct Pause {
    /// End of the pause, seconds since JVM start.
    end: f64,
    seconds: f64,
}

/// The pauses in a `jvm-gc.log` tail: Java 9+ unified logging and the Java 8 flags we pass.
fn pauses(log: &str) -> Vec<Pause> {
    let uptime = Regex::new(r"\[(\d+\.\d+)s\]").unwrap();
    let total_ns = Regex::new(r"Total: (\d+) ns").unwrap();
    let gc_ms = Regex::new(r"Pause .* (\d+(?:\.\d+)?)ms\s*$").unwrap();
    let java8 = Regex::new(
        r"^\S+: (\d+\.\d+): Total time for which application threads were stopped: (\d+\.\d+) seconds",
    )
    .unwrap();
    let mut out = Vec::new();
    for line in log.lines() {
        let pause = if let Some(c) = java8.captures(line) {
            c[1].parse().ok().zip(c[2].parse().ok())
        } else if let Some(end) = uptime.captures(line).and_then(|c| c[1].parse().ok()) {
            let seconds = if line.contains("[safepoint") {
                total_ns
                    .captures(line)
                    .and_then(|c| c[1].parse::<f64>().ok())
                    .map(|ns| ns / 1e9)
            } else if line.contains("[gc") {
                gc_ms
                    .captures(line)
                    .and_then(|c| c[1].parse::<f64>().ok())
                    .map(|ms| ms / 1e3)
            } else {
                None
            };
            seconds.map(|s| (end, s))
        } else {
            None
        };
        if let Some((end, seconds)) = pause {
            out.push(Pause { end, seconds });
        }
    }
    out
}

/// Seconds of `[start, end]` covered by the pauses (overlapping ones counted once).
fn covered(pauses: &[Pause], start: f64, end: f64) -> f64 {
    let mut spans: Vec<(f64, f64)> = pauses
        .iter()
        .map(|p| ((p.end - p.seconds).max(start), p.end.min(end)))
        .filter(|(a, b)| b > a)
        .collect();
    spans.sort_by(|a, b| a.0.total_cmp(&b.0));
    let (mut total, mut reach) = (0.0, start);
    for (a, b) in spans {
        let a = a.max(reach);
        if b > a {
            total += b - a;
            reach = b;
        }
    }
    total
}

fn number_after(snapshot: &str, prefix: &str) -> Option<f64> {
    snapshot.lines().find_map(|line| {
        let rest = line.strip_prefix(prefix)?;
        rest.split(|c: char| !(c.is_ascii_digit() || c == '.'))
            .next()?
            .parse()
            .ok()
    })
}

/// Evidence line if the freeze in `snapshot` was a JVM-wide stall: the watchdog measured it
/// itself (its samples were delayed), or the GC log (`text`'s `jvm-gc.log` section) shows
/// pauses covering at least half of it.
pub fn classify(snapshot: &str, text: &str) -> Option<String> {
    if let Some(line) = snapshot.lines().find(|l| l.starts_with("jvm stall: ")) {
        return Some(line.to_owned());
    }
    let start = number_after(snapshot, "jvm uptime at start: ")?;
    let duration = number_after(snapshot, "duration: ").filter(|d| *d > 0.0)?;
    let log = text.rsplit_once("---- logs/jvm-gc.log")?.1;
    let log = log.split("\n---- ").next().unwrap_or(log);
    let lost = covered(&pauses(log), start, start + duration);
    (lost * 2.0 >= duration).then(|| {
        format!(
            "jvm-gc.log: {lost:.1}s of {duration:.1}s were safepoint/GC pauses (whole game paused)"
        )
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    const JAVA17: &str = "---- logs/jvm-gc.log (tail) ----\n\
[2026-12-10T10:00:01.000+0000][1.000s][info][gc] GC(1) Pause Young (Normal) (G1 Evacuation Pause) 100M->50M(512M) 12.000ms\n\
[2026-12-10T10:00:09.500+0000][9.500s][info][gc] GC(2) Pause Full (System.gc()) 400M->200M(512M) 6500.000ms\n\
[2026-12-10T10:00:09.500+0000][9.500s][info][safepoint] Safepoint \"G1CollectFull\", Time since last: 10000 ns, Reaching safepoint: 5000 ns, At safepoint: 6500000000 ns, Total: 6500005000 ns\n";

    fn freeze(start: f64, duration: f64) -> String {
        format!(
            "Arctic: game froze for {duration}s, mostly in com.example.Mod.tick\nduration: {duration:.2}s\njvm uptime at start: {start:.3}s\n"
        )
    }

    #[test]
    fn parses_java_9_and_java_8_pauses() {
        let p = pauses(JAVA17);
        assert_eq!(p.len(), 3);
        assert!((p[0].seconds - 0.012).abs() < 1e-9 && p[0].end == 1.0);
        assert!((p[2].seconds - 6.500005).abs() < 1e-9);
        let j8 = "2026-12-10T10:00:09.500+0000: 9.500: Total time for which application threads were stopped: 6.5000000 seconds, Stopping threads took: 0.0000100 seconds\n\
2026-12-10T10:00:10.000+0000: 10.000: [GC pause (G1 Evacuation Pause) (young), 0.01 secs]\n";
        let p = pauses(j8);
        assert_eq!(p.len(), 1);
        assert!(p[0].end == 9.5 && p[0].seconds == 6.5);
    }

    #[test]
    fn long_pause_covering_the_freeze_is_a_stall_and_counted_once() {
        // GC pause and its safepoint describe the same 6.5 s; the freeze is 8 s from 2.5 s.
        let snapshot = freeze(2.5, 8.0);
        let text = format!("{snapshot}\n{JAVA17}");
        let evidence = classify(&snapshot, &text).unwrap();
        assert!(
            evidence.starts_with("jvm-gc.log: 6.5s of 8.0s"),
            "{evidence}"
        );
    }

    #[test]
    fn short_or_missing_pauses_do_not_make_a_stall() {
        // Only the 12 ms young collection lies in this freeze.
        let snapshot = freeze(0.5, 2.0);
        assert!(classify(&snapshot, &format!("{snapshot}\n{JAVA17}")).is_none());
        // A pause that ended before the freeze started does not count.
        let snapshot = freeze(20.0, 5.0);
        assert!(classify(&snapshot, &format!("{snapshot}\n{JAVA17}")).is_none());
        // No GC log section, no stall line.
        assert!(classify(&snapshot, &snapshot).is_none());
        // A freeze file from before this feature has no uptime line.
        assert!(classify("duration: 8.00s\n", JAVA17).is_none());
    }

    #[test]
    fn the_watchdogs_own_measurement_is_enough() {
        let snapshot = "Arctic: game froze\nduration: 8.00s\njvm stall: 6.5s of 8.0s lost to JVM-wide pauses (whole game paused)\n";
        assert_eq!(
            classify(snapshot, snapshot).unwrap(),
            "jvm stall: 6.5s of 8.0s lost to JVM-wide pauses (whole game paused)"
        );
    }

    #[test]
    fn overlapping_pauses_are_merged() {
        let p = vec![
            Pause {
                end: 5.0,
                seconds: 3.0,
            },
            Pause {
                end: 6.0,
                seconds: 3.0,
            },
        ];
        assert!((covered(&p, 0.0, 10.0) - 4.0).abs() < 1e-9);
        assert!((covered(&p, 4.0, 5.5) - 1.5).abs() < 1e-9);
    }

    #[test]
    fn diagnosis_blames_the_jvm_not_the_mod_on_the_client_stack() {
        let freeze = "---- logs/arctic-freezes/freeze-now.txt ----\n\
Arctic: game froze for 8.0s, mostly in com.example.Mod.tick\n\
duration: 8.00s (still frozen when written)\n\
jvm uptime at start: 2.500s\n\
context: window focused, in a world, screen: unknown\n\
== Where the time went (frames present in the most samples) ==\n\
  100%  com.example.Mod.tick(Mod.java:7)\n";
        let with_log = format!("{JAVA17}\n{freeze}");
        assert_eq!(crate::crash::diagnose(&with_log).unwrap().title, TITLE);
        // Without GC pauses in the log the usual diagnosis stays.
        let calm = format!("---- logs/jvm-gc.log (tail) ----\n\n{freeze}");
        assert_ne!(
            crate::crash::diagnose(&calm).map(|d| d.title),
            Some(TITLE.to_owned())
        );
        // The watchdog's own measurement works without a GC log (custom JVM arguments).
        let measured = freeze.replace(
            "jvm uptime",
            "jvm stall: 6.5s of 8.0s lost to JVM-wide pauses (whole game paused)\njvm uptime",
        );
        assert_eq!(crate::crash::diagnose(&measured).unwrap().title, TITLE);
    }
}
