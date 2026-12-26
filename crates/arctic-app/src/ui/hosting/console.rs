//! The opened server's console: its lines with their colors, and a line to type commands in.

use std::sync::Arc;

use eframe::egui::text::{LayoutJob, TextFormat};
use eframe::egui::{self, Color32, FontId, Galley, Key, RichText, Stroke};

use arctic_core::self_host::ServerView;

use crate::app::ArcticApp;
use crate::t;
use crate::widgets;

const HEIGHT: f32 = 300.0;
const FONT: f32 = 12.5;
/// Dark in every theme: servers pick their colors for a dark console.
const BACK: Color32 = Color32::from_rgb(0x08, 0x0e, 0x18);
const TEXT: Color32 = Color32::from_rgb(0xdb, 0xe6, 0xf3);
const KEPT_COMMANDS: usize = 100;

/// The sixteen basic colors, bright ones last.
const PALETTE: [u32; 16] = [
    0x5b6b84, 0xf87171, 0x4ade80, 0xfbbf24, 0x60a5fa, 0xe879f9, 0x22d3ee, 0xd5e0ee, 0x7d8fa9,
    0xfca5a5, 0x86efac, 0xfde047, 0x93c5fd, 0xf0abfc, 0x67e8f9, 0xffffff,
];

#[derive(Default)]
pub struct ConsoleView {
    /// The newest line in `lines`.
    seq: u64,
    lines: Vec<Arc<Galley>>,
    pixels_per_point: f32,
    command: String,
    past: Vec<String>,
    /// Which past command is shown (`None`: the one being typed).
    at: Option<usize>,
}

impl ConsoleView {
    /// Up or down through the past commands.
    fn recall(&mut self, up: bool) {
        let at = match (self.at, up) {
            (None, true) => self.past.len().checked_sub(1),
            (None, false) => return,
            (Some(at), true) => Some(at.saturating_sub(1)),
            (Some(at), false) => Some(at + 1).filter(|at| *at < self.past.len()),
        };
        self.at = at;
        self.command = at.map(|at| self.past[at].clone()).unwrap_or_default();
    }

    fn sent(&mut self) {
        let command = std::mem::take(&mut self.command);
        self.at = None;
        if self.past.last() != Some(&command) {
            self.past.push(command);
        }
        if self.past.len() > KEPT_COMMANDS {
            self.past.remove(0);
        }
    }
}

impl ArcticApp {
    pub(super) fn console_page(&mut self, ui: &mut egui::Ui, server: &ServerView) {
        let p = self.palette();
        let id = server.config.id.as_str();
        let host = self.host();
        let Some(open) = &mut self.hosting.open else {
            return;
        };
        let view = &mut open.console;
        // Laid-out text belongs to one scale of the interface.
        if view.pixels_per_point != ui.ctx().pixels_per_point() {
            view.pixels_per_point = ui.ctx().pixels_per_point();
            view.lines.clear();
            view.seq = 0;
        }
        for line in host.console(id, view.seq).unwrap_or_default() {
            view.seq = line.seq;
            let job = colored(&line.text);
            view.lines.push(ui.fonts_mut(|f| f.layout_job(job)));
        }
        let extra = view
            .lines
            .len()
            .saturating_sub(arctic_core::self_host::console::MAX_LINES);
        view.lines.drain(..extra);

        egui::Frame::new()
            .fill(BACK)
            .stroke(Stroke::new(1.0, p.card_stroke))
            .corner_radius(9.0)
            .inner_margin(10.0)
            .show(ui, |ui| {
                ui.set_width(ui.available_width());
                ui.set_height(HEIGHT);
                if view.lines.is_empty() {
                    ui.label(RichText::new(t!("hosting.console_empty")).color(
                        // The theme's own muted color may be made for light pages.
                        Color32::from_rgb(0x93, 0xa8, 0xc4),
                    ));
                    return;
                }
                ui.spacing_mut().item_spacing.y = 2.0;
                let row = view.lines[0].size().y.max(FONT + 2.0);
                egui::ScrollArea::both()
                    .id_salt(("server_console", id))
                    .auto_shrink(false)
                    .stick_to_bottom(true)
                    .show_rows(ui, row, view.lines.len(), |ui, range| {
                        for line in &view.lines[range] {
                            ui.add(egui::Label::new(Arc::clone(line)).extend());
                        }
                    });
            });
        ui.add_space(6.0);
        let alive = server.stats.state != arctic_core::self_host::State::Offline;
        let input = ui.add_enabled(
            alive,
            widgets::text_field(&mut view.command)
                .hint_text(t!("hosting.command_hint"))
                .font(egui::TextStyle::Monospace)
                .desired_width(f32::INFINITY),
        );
        if input.has_focus() {
            let (up, down) =
                ui.input(|i| (i.key_pressed(Key::ArrowUp), i.key_pressed(Key::ArrowDown)));
            if up || down {
                view.recall(up);
            }
        }
        let enter = input.lost_focus() && ui.input(|i| i.key_pressed(Key::Enter));
        if enter && !view.command.trim().is_empty() {
            let result = host.command(id, &view.command);
            if result.is_ok() {
                view.sent();
            }
            self.host_do(result);
            input.request_focus();
        }
    }
}

const fn rgb(hex: u32) -> Color32 {
    Color32::from_rgb((hex >> 16) as u8, (hex >> 8) as u8, hex as u8)
}

/// One of the 256 terminal colors.
fn indexed(n: u8) -> Color32 {
    let part = |i: u8| if i == 0 { 0 } else { 55 + i * 40 };
    match n {
        0..=15 => rgb(PALETTE[usize::from(n)]),
        16..=231 => {
            let n = n - 16;
            Color32::from_rgb(part(n / 36), part(n / 6 % 6), part(n % 6))
        }
        232..=255 => Color32::from_gray(8 + (n - 232) * 10),
    }
}

/// One console line, on one row, with its ANSI colors. Other escape sequences are dropped.
fn colored(line: &str) -> LayoutJob {
    let mut job = LayoutJob::default();
    job.wrap.max_width = f32::INFINITY;
    let plain = TextFormat::simple(FontId::monospace(FONT), TEXT);
    let mut format = plain.clone();
    let mut put = |text: &str, format: &TextFormat| {
        let text: String = text
            .chars()
            .map(|c| if c == '\t' { ' ' } else { c })
            .filter(|c| !c.is_control())
            .collect();
        if !text.is_empty() {
            job.append(&text, 0.0, format.clone());
        }
    };
    let mut rest = line;
    while let Some(start) = rest.find("\u{1b}[") {
        put(&rest[..start], &format);
        let after = &rest[start + 2..];
        let Some(end) = after.find(|c: char| ('@'..='~').contains(&c)) else {
            rest = "";
            break;
        };
        if after[end..].starts_with('m') {
            apply(&after[..end], &mut format, &plain);
        }
        rest = &after[end + 1..];
    }
    put(rest, &format);
    if job.text.is_empty() {
        // An empty line still takes its row.
        job.append(" ", 0.0, plain);
    }
    job
}

/// The color part of a "select graphic rendition" sequence.
fn apply(codes: &str, format: &mut TextFormat, plain: &TextFormat) {
    let mut codes = codes
        .split([';', ':'])
        .map(|c| c.parse::<u16>().unwrap_or(0));
    while let Some(code) = codes.next() {
        match code {
            0 => *format = plain.clone(),
            3 => format.italics = true,
            4 => format.underline = Stroke::new(1.0, format.color),
            23 => format.italics = false,
            24 => format.underline = Stroke::NONE,
            30..=37 => format.color = rgb(PALETTE[usize::from(code - 30)]),
            90..=97 => format.color = rgb(PALETTE[usize::from(code - 82)]),
            39 => format.color = plain.color,
            38 | 48 => {
                let mut byte = || codes.next().map_or(0, |n| n.min(255) as u8);
                let color = match byte() {
                    2 => {
                        let (r, g, b) = (byte(), byte(), byte());
                        Color32::from_rgb(r, g, b)
                    }
                    _ => indexed(byte()),
                };
                if code == 38 {
                    format.color = color;
                }
            }
            _ => {}
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn parts(line: &str) -> Vec<(String, Color32)> {
        let job = colored(line);
        job.sections
            .iter()
            .map(|s| {
                (
                    job.text[s.byte_range.start.0..s.byte_range.end.0].to_owned(),
                    s.format.color,
                )
            })
            .collect()
    }

    #[test]
    fn colors_are_read_and_the_codes_go() {
        assert_eq!(
            parts("a\u{1b}[31mb\u{1b}[0mc\u{1b}[38;2;1;2;3md\u{1b}[38;5;196me\u{1b}[Kf"),
            [
                ("a".to_owned(), TEXT),
                ("b".to_owned(), rgb(PALETTE[1])),
                ("c".to_owned(), TEXT),
                ("d".to_owned(), Color32::from_rgb(1, 2, 3)),
                ("ef".to_owned(), Color32::from_rgb(255, 0, 0)),
            ]
        );
    }

    #[test]
    fn broken_sequences_and_empty_lines_are_fine() {
        for line in [
            "",
            "\u{1b}[",
            "\u{1b}[31",
            "\u{1b}[38;2m",
            "\u{1b}[999;5m",
            "\u{7}",
        ] {
            assert!(!colored(line).text.contains('\u{1b}'));
            assert!(!colored(line).text.is_empty());
        }
        for n in 0..=u8::MAX {
            indexed(n);
        }
    }

    #[test]
    fn past_commands_come_back_with_the_arrows() {
        let mut view = ConsoleView::default();
        view.recall(true);
        assert_eq!(view.command, "");
        for command in ["list", "say hi", "say hi"] {
            view.command = command.into();
            view.sent();
        }
        let mut seen = Vec::new();
        for up in [true, true, true, false, false] {
            view.recall(up);
            seen.push(view.command.clone());
        }
        assert_eq!(seen, ["say hi", "list", "list", "say hi", ""]);
    }
}
