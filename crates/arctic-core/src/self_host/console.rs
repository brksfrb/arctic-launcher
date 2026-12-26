//! A server's console: the last lines it printed, and whoever is watching.

use std::collections::VecDeque;
use std::io::BufRead;
use std::sync::mpsc::{Receiver, SyncSender, sync_channel};
use std::sync::{Arc, Mutex, MutexGuard, PoisonError};

pub const MAX_LINES: usize = 2000;
/// Longer lines are cut: one runaway line must not fill the memory.
const MAX_LINE_BYTES: usize = 8 * 1024;
/// A watcher this far behind is dropped; it can come back and ask for what it missed.
const WATCHER_BACKLOG: usize = 4096;

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Line {
    /// Counts up from 1 for as long as the launcher runs.
    pub seq: u64,
    pub text: Arc<str>,
}

#[derive(Default)]
struct Inner {
    lines: VecDeque<Line>,
    last: u64,
    watchers: Vec<SyncSender<Line>>,
}

#[derive(Default)]
pub struct Console(Mutex<Inner>);

impl Console {
    fn lock(&self) -> MutexGuard<'_, Inner> {
        self.0.lock().unwrap_or_else(PoisonError::into_inner)
    }

    pub fn push(&self, text: &str) {
        let mut inner = self.lock();
        inner.last += 1;
        let line = Line {
            seq: inner.last,
            text: text.into(),
        };
        if inner.lines.len() == MAX_LINES {
            inner.lines.pop_front();
        }
        inner.lines.push_back(line.clone());
        inner.watchers.retain(|w| w.try_send(line.clone()).is_ok());
    }

    /// The number of the newest line (0: none yet), to see cheaply whether there is news.
    pub fn last_seq(&self) -> u64 {
        self.lock().last
    }

    /// The kept lines after `seq`.
    pub fn since(&self, seq: u64) -> Vec<Line> {
        Self::after(&self.lock(), seq)
    }

    fn after(inner: &Inner, seq: u64) -> Vec<Line> {
        inner
            .lines
            .iter()
            .filter(|l| l.seq > seq)
            .cloned()
            .collect()
    }

    /// The kept lines after `seq`, and every line from there on.
    pub fn watch(&self, seq: u64) -> (Vec<Line>, Receiver<Line>) {
        let (tx, rx) = sync_channel(WATCHER_BACKLOG);
        let mut inner = self.lock();
        inner.watchers.push(tx);
        (Self::after(&inner, seq), rx)
    }

    /// Push every line of `from` until it ends, calling `seen` with each.
    pub(super) fn pump(&self, mut from: impl BufRead, seen: impl Fn(&str)) {
        let mut line = Vec::new();
        loop {
            line.clear();
            match read_line(&mut from, &mut line) {
                Ok(true) => {
                    let text = String::from_utf8_lossy(&line);
                    let text = text.trim_end();
                    seen(text);
                    self.push(text);
                }
                Ok(false) | Err(_) => return,
            }
        }
    }
}

/// One line without its end, at most [`MAX_LINE_BYTES`] of it. False at the end of the stream.
fn read_line(from: &mut impl BufRead, line: &mut Vec<u8>) -> std::io::Result<bool> {
    let mut any = false;
    loop {
        let chunk = match from.fill_buf() {
            Ok(chunk) => chunk,
            Err(e) if e.kind() == std::io::ErrorKind::Interrupted => continue,
            Err(e) => return Err(e),
        };
        if chunk.is_empty() {
            return Ok(any);
        }
        any = true;
        let end = chunk.iter().position(|b| *b == b'\n');
        let part = &chunk[..end.unwrap_or(chunk.len())];
        let room = MAX_LINE_BYTES.saturating_sub(line.len());
        line.extend_from_slice(&part[..part.len().min(room)]);
        let used = end.map_or(chunk.len(), |i| i + 1);
        from.consume(used);
        if end.is_some() {
            return Ok(true);
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn only_the_last_lines_are_kept() {
        let console = Console::default();
        for i in 1..=MAX_LINES + 5 {
            console.push(&format!("line {i}"));
        }
        let all = console.since(0);
        assert_eq!(all.len(), MAX_LINES);
        assert_eq!(&*all[0].text, "line 6");
        assert_eq!(console.last_seq(), MAX_LINES as u64 + 5);
        assert_eq!(console.since(console.last_seq() - 2).len(), 2);
    }

    #[test]
    fn watchers_get_the_past_and_the_future_without_gaps() {
        let console = Console::default();
        console.push("a");
        console.push("b");
        let (past, live) = console.watch(1);
        console.push("c");
        assert_eq!(past.len(), 1);
        assert_eq!((past[0].seq, live.recv().unwrap().seq), (2, 3));
    }

    #[test]
    fn a_stuck_watcher_is_dropped_and_never_blocks() {
        let console = Console::default();
        let (_, live) = console.watch(0);
        for _ in 0..WATCHER_BACKLOG + 10 {
            console.push("x");
        }
        assert!(console.lock().watchers.is_empty());
        assert_eq!(live.iter().count(), WATCHER_BACKLOG);
    }

    #[test]
    fn long_and_broken_lines_are_handled() {
        let console = Console::default();
        let mut input = vec![b'x'; MAX_LINE_BYTES * 3];
        input.extend_from_slice(b"\r\nok\xff\r\n\nend");
        console.pump(std::io::BufReader::new(&input[..]), |_| {});
        let lines = console.since(0);
        assert_eq!(lines.len(), 4);
        assert_eq!(lines[0].text.len(), MAX_LINE_BYTES);
        assert_eq!(&*lines[1].text, "ok\u{fffd}");
        assert_eq!(&*lines[3].text, "end");
    }
}
