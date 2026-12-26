//! Who is on a server, read from what it prints.

use serde::Serialize;

#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
pub struct Player {
    pub name: String,
    /// Unix seconds.
    pub since: u64,
}

#[derive(Debug, PartialEq, Eq)]
pub(super) enum Event<'a> {
    Joined(&'a str),
    Left(&'a str),
}

/// A name that can be put into a console command: account names, and the prefixes that bridges for
/// Bedrock players add.
pub(super) fn valid_name(name: &str) -> bool {
    (1..=32).contains(&name.len())
        && !name.starts_with('-')
        && name
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || matches!(b, b'_' | b'.' | b'*' | b'-' | b'+'))
}

/// Without ANSI color sequences.
fn plain(line: &str) -> String {
    let mut out = String::with_capacity(line.len());
    let mut rest = line;
    while let Some(start) = rest.find("\u{1b}[") {
        out.push_str(&rest[..start]);
        let after = &rest[start + 2..];
        let Some(end) = after.find(|c: char| ('@'..='~').contains(&c)) else {
            return out;
        };
        rest = &after[end + 1..];
    }
    out.push_str(rest);
    out
}

/// What a line says about a player coming or going. Each is announced twice (the connection, then
/// the message in the chat): plugins may change or hide either one.
///
/// Players choose what they write in the chat, so the text after the log's own prefix has to be the
/// whole message: `<Steve> Alex left the game` says nothing about Alex.
pub(super) fn event<R>(line: &str, seen: impl FnOnce(Event<'_>) -> R) -> Option<R> {
    if ![
        "joined the game",
        "left the game",
        "logged in with entity id",
        "lost connection: ",
    ]
    .iter()
    .any(|part| line.contains(part))
    {
        return None;
    }
    let line = plain(line);
    // "[12:00:00 INFO]: ", "[12:00:00] [Server thread/INFO]: ", "2015-12-09 12:00:00 [INFO] ".
    let (_, message) = line.split_once("INFO]")?;
    let message = message.strip_prefix(':').unwrap_or(message).trim();
    let message = message.strip_prefix("(Minecraft) ").unwrap_or(message);
    let event = if let Some(who) = message.strip_suffix(" joined the game") {
        // "Steve (formerly known as Alex) joined the game"
        let name = match who.split_once(" (formerly known as ") {
            Some((name, old)) if old.ends_with(')') => name,
            _ => who,
        };
        Event::Joined(name)
    } else if let Some(name) = message.strip_suffix(" left the game") {
        Event::Left(name)
    } else if let Some((name, rest)) = message.split_once('[')
        && rest.contains("] logged in with entity id ")
    {
        Event::Joined(name)
    } else if let Some((name, _)) = message.split_once(" lost connection: ") {
        Event::Left(name)
    } else {
        return None;
    };
    let (Event::Joined(name) | Event::Left(name)) = event;
    valid_name(name).then(|| seen(event))
}

/// Apply an event to the list of players that are on.
pub(super) fn follow(online: &mut Vec<Player>, event: &Event<'_>, now: u64) {
    match event {
        Event::Joined(name) => {
            if !online.iter().any(|p| p.name == *name) {
                online.push(Player {
                    name: (*name).to_owned(),
                    since: now,
                });
            }
        }
        Event::Left(name) => online.retain(|p| p.name != *name),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn read(line: &str) -> Option<(bool, String)> {
        event(line, |e| match e {
            Event::Joined(name) => (true, name.to_owned()),
            Event::Left(name) => (false, name.to_owned()),
        })
    }

    #[test]
    fn joins_and_leaves_are_read_in_every_style() {
        let joined = |name: &str| Some((true, name.to_owned()));
        let left = |name: &str| Some((false, name.to_owned()));
        for (line, want) in [
            ("[12:00:00 INFO]: Steve joined the game", joined("Steve")),
            (
                "[12:00:00] [Server thread/INFO]: Alex_99 left the game",
                left("Alex_99"),
            ),
            (
                "2015-12-09 12:00:00 [INFO] Steve joined the game",
                joined("Steve"),
            ),
            (
                "\u{1b}[m[12:00:00 INFO]: \u{1b}[33mSteve joined the game\u{1b}[m",
                joined("Steve"),
            ),
            (
                "[12:00:00 INFO]: Steve (formerly known as Alex) joined the game",
                joined("Steve"),
            ),
            (
                "[12:00:00] [Server thread/INFO]: Steve[/127.0.0.1:50123] logged in with entity id 7 at ([world]1.5, 64.0, 2.5)",
                joined("Steve"),
            ),
            (
                "[12:00:00 INFO]: Steve[/[0:0:0:0:0:0:0:1]:50123] logged in with entity id 7 at (1, 2, 3)",
                joined("Steve"),
            ),
            (
                "[12:00:00 INFO]: Steve lost connection: Disconnected",
                left("Steve"),
            ),
            (
                "[12:00:00 INFO]: .Bedrock_1 joined the game",
                joined(".Bedrock_1"),
            ),
        ] {
            assert_eq!(read(line), want, "{line}");
        }
    }

    #[test]
    fn nobody_can_fake_it_in_the_chat() {
        for line in [
            "[12:00:00 INFO]: <Steve> Alex left the game",
            "[12:00:00 INFO]: [Not Secure] <Steve> Alex joined the game",
            "[12:00:00 INFO]: * Steve Alex left the game",
            "[12:00:00 INFO]: [Steve] Alex joined the game",
            "[12:00:00 INFO]: <Steve> [12:00:00 INFO]: Alex left the game",
            "[12:00:00 INFO]: <Steve> Alex[/1.1.1.1:1] logged in with entity id 5 at (0, 0, 0)",
            "[12:00:00 INFO]: Steve issued server command: /say Alex lost connection: x",
            "[12:00:00 WARN]: Steve joined the game",
            "[12:00:00 INFO]: -x joined the game",
            "[12:00:00 INFO]:  joined the game",
            "Steve joined the game",
            "",
        ] {
            assert_eq!(read(line), None, "{line}");
        }
    }

    #[test]
    fn both_announcements_count_once() {
        let mut online = Vec::new();
        for (line, now) in [
            (
                "[1 INFO]: Steve[/1.1.1.1:1] logged in with entity id 1 at (0)",
                10,
            ),
            ("[1 INFO]: Steve joined the game", 11),
            ("[1 INFO]: Alex joined the game", 12),
            ("[1 INFO]: Alex lost connection: Timed out", 13),
            ("[1 INFO]: Alex left the game", 13),
        ] {
            event(line, |e| follow(&mut online, &e, now)).unwrap();
        }
        assert_eq!(
            online,
            [Player {
                name: "Steve".into(),
                since: 10
            }]
        );
    }
}
