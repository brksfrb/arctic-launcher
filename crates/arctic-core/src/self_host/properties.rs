//! `server.properties`: read and written without losing comments, order or unknown keys.

use std::path::Path;

use serde::{Deserialize, Serialize};

use crate::error::IoContext;
use crate::loaders::util::compare_versions;
use crate::{Error, Result};

pub(super) const FILE: &str = "server.properties";
/// Far more than any real file: the panel's raw editor can't be used to fill the disk.
pub(super) const MAX_BYTES: usize = 256 * 1024;

const GAMEMODES: [&str; 4] = ["survival", "creative", "adventure", "spectator"];
const DIFFICULTIES: [&str; 4] = ["peaceful", "easy", "normal", "hard"];

#[derive(Debug, Clone, PartialEq, Eq)]
enum Line {
    /// A comment or an empty line.
    Other(String),
    /// `raw` is written back as it was until the value changes.
    Entry {
        raw: String,
        key: String,
        value: String,
    },
}

#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct Properties {
    lines: Vec<Line>,
}

impl Properties {
    pub fn parse(text: &str) -> Self {
        let mut lines = Vec::new();
        let mut rest = text.lines();
        while let Some(line) = rest.next() {
            let start = line.trim_start();
            if start.is_empty() || start.starts_with(['#', '!']) {
                lines.push(Line::Other(line.to_owned()));
                continue;
            }
            // Java's format continues a line that ends in an odd number of backslashes.
            let mut raw = line.to_owned();
            let mut logical = start.to_owned();
            while logical.bytes().rev().take_while(|b| *b == b'\\').count() % 2 == 1 {
                logical.pop();
                let Some(next) = rest.next() else { break };
                raw.push('\n');
                raw.push_str(next);
                logical.push_str(next.trim_start());
            }
            let (key, value) = split(&logical);
            lines.push(Line::Entry { raw, key, value });
        }
        Self { lines }
    }

    /// Missing: empty. Files from before Minecraft 1.20 may be Latin-1.
    pub fn load(path: &Path) -> Result<Self> {
        match std::fs::read(path) {
            Ok(bytes) => Ok(Self::parse(&match String::from_utf8(bytes) {
                Ok(text) => text,
                Err(e) => e.as_bytes().iter().map(|b| char::from(*b)).collect(),
            })),
            Err(e) if e.kind() == std::io::ErrorKind::NotFound => Ok(Self::default()),
            Err(e) => Err(Error::io(path, e)),
        }
    }

    pub fn save(&self, path: &Path) -> Result<()> {
        crate::storage::write_atomic(path, self.text().as_bytes())
    }

    /// The last entry wins, as in Java.
    pub fn get(&self, wanted: &str) -> Option<&str> {
        self.lines.iter().rev().find_map(|line| match line {
            Line::Entry { key, value, .. } if key == wanted => Some(value.as_str()),
            _ => None,
        })
    }

    pub fn set(&mut self, wanted: &str, new: &str) {
        if self.get(wanted) == Some(new) {
            return;
        }
        let entry = || Line::Entry {
            raw: format!("{}={}", escape(wanted, true), escape(new, false)),
            key: wanted.to_owned(),
            value: new.to_owned(),
        };
        let is_it = |line: &Line| matches!(line, Line::Entry { key, .. } if key == wanted);
        match self.lines.iter().position(is_it) {
            Some(first) => {
                self.lines[first] = entry();
                let mut index = 0;
                self.lines.retain(|line| {
                    index += 1;
                    index - 1 <= first || !is_it(line)
                });
            }
            None => self.lines.push(entry()),
        }
    }

    /// The file's text. Entries are ASCII (`\uXXXX`), which every server version reads the same.
    pub fn text(&self) -> String {
        let mut out = String::new();
        for line in &self.lines {
            match line {
                Line::Other(text) => out.push_str(text),
                Line::Entry { raw, .. } => {
                    for c in raw.chars() {
                        push_ascii(&mut out, c);
                    }
                }
            }
            out.push('\n');
        }
        out
    }
}

/// Key and value of a logical line: the key ends at the first unescaped `=`, `:` or blank.
fn split(line: &str) -> (String, String) {
    let mut escaped = false;
    let end = line
        .char_indices()
        .find(|(_, c)| {
            let stop = !escaped && (matches!(c, '=' | ':') || c.is_whitespace());
            escaped = !escaped && *c == '\\';
            stop
        })
        .map_or(line.len(), |(i, _)| i);
    let value = line[end..].trim_start();
    let value = value.strip_prefix(['=', ':']).unwrap_or(value);
    (unescape(&line[..end]), unescape(value.trim_start()))
}

fn unescape(text: &str) -> String {
    let mut units: Vec<u16> = Vec::with_capacity(text.len());
    let mut chars = text.chars();
    let mut buffer = [0u16; 2];
    while let Some(c) = chars.next() {
        let c = match c {
            '\\' => match chars.next() {
                Some('t') => '\t',
                Some('n') => '\n',
                Some('r') => '\r',
                Some('f') => '\u{c}',
                Some('u') => {
                    let hex: String = chars.clone().take(4).collect();
                    match u16::from_str_radix(&hex, 16) {
                        Ok(unit) if hex.len() == 4 => {
                            // A unit, not a character: emoji are two of them.
                            units.push(unit);
                            chars.nth(3);
                            continue;
                        }
                        _ => 'u',
                    }
                }
                Some(other) => other,
                None => continue,
            },
            c => c,
        };
        units.extend_from_slice(c.encode_utf16(&mut buffer));
    }
    String::from_utf16_lossy(&units)
}

fn escape(text: &str, key: bool) -> String {
    let mut out = String::with_capacity(text.len());
    for (i, c) in text.chars().enumerate() {
        match c {
            '\\' => out.push_str("\\\\"),
            '\n' => out.push_str("\\n"),
            '\r' => out.push_str("\\r"),
            '\t' => out.push_str("\\t"),
            '=' | ':' | '#' | '!' => {
                out.push('\\');
                out.push(c);
            }
            ' ' if key || i == 0 => out.push_str("\\ "),
            c => push_ascii(&mut out, c),
        }
    }
    out
}

fn push_ascii(out: &mut String, c: char) {
    if c.is_ascii() {
        out.push(c);
    } else {
        for unit in c.encode_utf16(&mut [0; 2]) {
            out.push_str(&format!("\\u{unit:04X}"));
        }
    }
}

/// The settings the editors show as fields; everything else is in the raw view.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "kebab-case")]
pub struct Fields {
    pub motd: String,
    pub max_players: u32,
    pub gamemode: String,
    pub difficulty: String,
    pub online_mode: bool,
    pub pvp: bool,
    pub white_list: bool,
    pub view_distance: u32,
    pub simulation_distance: u32,
    pub level_seed: String,
    pub server_port: u16,
}

impl Fields {
    /// `port`: the manifest's, for a file without one.
    pub fn read(p: &Properties, port: u16) -> Self {
        let flag = |key, default| p.get(key).map_or(default, |v| v.trim() == "true");
        let number = |key, default| {
            p.get(key)
                .and_then(|v| v.trim().parse().ok())
                .unwrap_or(default)
        };
        Self {
            motd: p.get("motd").unwrap_or("A Minecraft Server").to_owned(),
            max_players: number("max-players", 20),
            gamemode: name_of(&GAMEMODES, p.get("gamemode"), "survival"),
            difficulty: name_of(&DIFFICULTIES, p.get("difficulty"), "easy"),
            online_mode: flag("online-mode", true),
            pvp: flag("pvp", true),
            white_list: flag("white-list", false),
            view_distance: number("view-distance", 10),
            simulation_distance: number("simulation-distance", 10),
            level_seed: p.get("level-seed").unwrap_or_default().to_owned(),
            server_port: p
                .get("server-port")
                .and_then(|v| v.trim().parse().ok())
                .unwrap_or(port),
        }
    }

    pub fn check(&self) -> Result<()> {
        let problem = if !GAMEMODES.contains(&self.gamemode.as_str()) {
            "Unknown game mode."
        } else if !DIFFICULTIES.contains(&self.difficulty.as_str()) {
            "Unknown difficulty."
        } else if !(2..=32).contains(&self.view_distance)
            || !(2..=32).contains(&self.simulation_distance)
        {
            "The view and simulation distance go from 2 to 32."
        } else if !(1..=10_000).contains(&self.max_players) {
            "The player limit goes from 1 to 10000."
        } else {
            return Ok(());
        };
        Err(Error::Other(problem.into()))
    }

    pub fn write(&self, p: &mut Properties, mc_version: &str) {
        // Before 1.14 these two are numbers; a name there means "use the default".
        let numbers = mc_version.starts_with("1.") && compare_versions(mc_version, "1.14").is_lt();
        let choice = |names: &[&str], value: &str| match names.iter().position(|n| *n == value) {
            Some(i) if numbers => i.to_string(),
            _ => value.to_owned(),
        };
        p.set("motd", &self.motd);
        p.set("max-players", &self.max_players.to_string());
        p.set("gamemode", &choice(&GAMEMODES, &self.gamemode));
        p.set("difficulty", &choice(&DIFFICULTIES, &self.difficulty));
        p.set("online-mode", &self.online_mode.to_string());
        p.set("pvp", &self.pvp.to_string());
        p.set("white-list", &self.white_list.to_string());
        p.set("view-distance", &self.view_distance.to_string());
        if !mc_version.starts_with("1.") || compare_versions(mc_version, "1.18").is_ge() {
            p.set("simulation-distance", &self.simulation_distance.to_string());
        }
        p.set("level-seed", &self.level_seed);
        p.set("server-port", &self.server_port.to_string());
    }
}

/// A choice by its name, whether the file has the name or its number.
fn name_of(names: &[&str], value: Option<&str>, default: &str) -> String {
    let value = value.unwrap_or_default().trim().to_lowercase();
    value
        .parse::<usize>()
        .ok()
        .and_then(|i| names.get(i))
        .or_else(|| names.iter().find(|n| **n == value))
        .copied()
        .unwrap_or(default)
        .to_owned()
}

/// A new server's file: friendly to a PC that also runs the game.
pub(super) fn write_defaults(path: &Path, name: &str, port: u16, version: &str) -> Result<()> {
    let mut p = Properties::parse("#Minecraft server properties");
    let fields = Fields {
        motd: name.to_owned(),
        view_distance: 10,
        simulation_distance: 8,
        ..Fields::read(&p, port)
    };
    fields.write(&mut p, version);
    p.save(path)
}

/// The world folder's name. Only a plain name counts: it is joined onto the server's folder.
pub(super) fn level_name(dir: &Path) -> String {
    Properties::load(&dir.join(FILE))
        .ok()
        .and_then(|p| p.get("level-name").map(str::to_owned))
        .filter(|n| super::addons::plain_name(n).is_ok())
        .unwrap_or_else(|| "world".to_owned())
}

/// The raw view's text, checked for size.
pub(super) fn save_raw(path: &Path, text: &str) -> Result<()> {
    if text.len() > MAX_BYTES {
        return Err(Error::Other("server.properties is too large.".into()));
    }
    let dir = path.parent().unwrap_or(path);
    std::fs::create_dir_all(dir).at(dir)?;
    Properties::parse(text).save(path)
}

#[cfg(test)]
mod tests {
    use super::*;

    const SAMPLE: &str = "#Minecraft server properties\n#Sat Dec 26 10:00:00 2026\n\nmotd=A \\u00A7bCool\\u00A7r Server\\: yes\nserver-port=25565\ngamemode = creative\nlevel-seed=\ncustom.key: kept  \n! old comment\nresource-pack=https\\://example.com/a.zip?x\\=1\n";

    #[test]
    fn an_untouched_file_comes_back_as_it_was() {
        assert_eq!(Properties::parse(SAMPLE).text(), SAMPLE);
    }

    #[test]
    fn values_are_unescaped() {
        let p = Properties::parse(SAMPLE);
        assert_eq!(p.get("motd"), Some("A §bCool§r Server: yes"));
        assert_eq!(p.get("gamemode"), Some("creative"));
        assert_eq!(p.get("level-seed"), Some(""));
        assert_eq!(p.get("custom.key"), Some("kept  "));
        assert_eq!(
            p.get("resource-pack"),
            Some("https://example.com/a.zip?x=1")
        );
        assert_eq!(p.get("nope"), None);
    }

    #[test]
    fn a_change_touches_only_its_own_line() {
        let mut p = Properties::parse(SAMPLE);
        p.set("server-port", "25570");
        p.set("new-key", "x");
        assert_eq!(
            p.text(),
            SAMPLE.replace("server-port=25565", "server-port=25570") + "new-key=x\n"
        );
    }

    #[test]
    fn awkward_values_survive_a_round_trip() {
        for value in [
            "  two spaces first",
            "a=b:c#d!e",
            "back\\slash\\",
            "line\nbreak\ttab",
            "Buz ❄ şehri 🐺",
            "\\u0041",
            "",
        ] {
            let mut p = Properties::default();
            p.set("motd", value);
            let text = p.text();
            assert!(text.is_ascii() && text.lines().count() == 1, "{text}");
            assert_eq!(Properties::parse(&text).get("motd"), Some(value), "{text}");
        }
    }

    #[test]
    fn continued_lines_and_repeated_keys_follow_java() {
        let mut p = Properties::parse("motd=one \\\n   two\nb=1\nb=2\n");
        assert_eq!(p.get("motd"), Some("one two"));
        assert_eq!(p.get("b"), Some("2"));
        p.set("b", "3");
        assert_eq!(p.text(), "motd=one \\\n   two\nb=3\n");
        // Bad escapes don't panic.
        Properties::parse("a=\\u12\nb=\\uZZZZ\\\nc\\");
    }

    #[test]
    fn latin1_files_are_read() {
        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join(FILE);
        std::fs::write(&path, b"motd=\xa7bHi\n").unwrap();
        assert_eq!(Properties::load(&path).unwrap().get("motd"), Some("§bHi"));
    }

    #[test]
    fn fields_use_numbers_for_old_versions() {
        let mut p = Properties::default();
        let mut f = Fields::read(&p, 25570);
        assert_eq!(
            (f.server_port, f.online_mode, f.gamemode.as_str()),
            (25570, true, "survival")
        );
        f.gamemode = "creative".into();
        f.difficulty = "hard".into();
        f.write(&mut p, "1.8.8");
        assert_eq!(
            (p.get("gamemode"), p.get("difficulty")),
            (Some("1"), Some("3"))
        );
        assert_eq!(p.get("simulation-distance"), None);
        assert_eq!(Fields::read(&p, 1).difficulty, "hard");
        f.write(&mut p, "26.4.1");
        assert_eq!(p.get("gamemode"), Some("creative"));
        assert_eq!(p.get("simulation-distance"), Some("10"));
        assert_eq!(Fields::read(&p, 1), f);
    }

    #[test]
    fn nonsense_fields_are_refused() {
        let good = Fields::read(&Properties::default(), 25565);
        assert!(good.check().is_ok());
        for bad in [
            Fields {
                gamemode: "x\nop=true".into(),
                ..good.clone()
            },
            Fields {
                view_distance: 0,
                ..good.clone()
            },
            Fields {
                max_players: 0,
                ..good.clone()
            },
        ] {
            assert!(bad.check().is_err());
        }
    }

    #[test]
    fn a_level_name_that_leaves_the_folder_is_ignored() {
        let dir = tempfile::tempdir().unwrap();
        for (text, want) in [
            ("level-name=../../secrets", "world"),
            ("level-name=/etc", "world"),
            ("level-name=islands", "islands"),
            ("", "world"),
        ] {
            std::fs::write(dir.path().join(FILE), text).unwrap();
            assert_eq!(level_name(dir.path()), want);
        }
    }
}
