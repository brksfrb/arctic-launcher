//! Logs tab: live game output and the launcher's own log, with level
//! filters, search, copy and auto-scroll.
//!
//! The filtered view is cached as line indices and only rebuilt when new
//! lines arrive or the filter changes; rendering reads just the visible rows.

use std::path::PathBuf;

use arctic_core::launch::logparse::{Level, LogLine};
use eframe::egui::{self, CornerRadius, RichText, Stroke, TextStyle};

use crate::app::{ArcticApp, LogSend, LogSource};
use crate::art::icons::Icon;
use crate::logbook;
use crate::theme::Palette;
use crate::toasts::Kind;
use crate::widgets;
use crate::{t, tf};
const LEVELS: [(Level, &str); 3] = [
    (Level::Debug, "play.logs.level_all"),
    (Level::Warn, "play.logs.level_warnings"),
    (Level::Error, "play.logs.level_errors"),
];

/// What a cached filtered view was computed for.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct LogViewKey {
    source: LogSource,
    min_level: Level,
    query: String,
    revision: u64,
}

impl ArcticApp {
    pub(crate) fn logs_tab(&mut self, ui: &mut egui::Ui) {
        let p = self.palette();
        widgets::page_header(
            ui,
            p,
            t!("play.logs"),
            t!("play.live_output_from_minecraft_and_the_launcher"),
        );
        // A game log that's gone (profile switch) falls back to the newest.
        if let LogSource::Game(id) = self.log_source
            && self.runs.get(id).is_none()
        {
            self.log_source = self
                .runs
                .latest()
                .map_or(LogSource::Launcher, |r| LogSource::Game(r.id));
        }
        if let Some((total, lines)) = logbook::snapshot_if_changed(self.launcher_log_seen) {
            self.launcher_log = lines;
            self.launcher_log_seen = total;
        }
        // The toolbar can change the source, filter or clear the log before building the view.
        let copy_requested = self.logs_toolbar(ui);
        ui.add_space(8.0);
        let source = self.log_source;
        let key = LogViewKey {
            source,
            min_level: self.log_min_level,
            query: self.log_search.trim().to_lowercase(),
            revision: match source {
                LogSource::Game(id) => self.runs.get(id).map_or(0, |r| r.log_rev),
                LogSource::Launcher if self.launcher_archive.is_some() => 0,
                LogSource::Launcher => self.launcher_log_seen,
            },
        };
        if self.log_cache.as_ref().map(|(k, _)| k) != Some(&key) {
            let indices = self.filter_log(&key);
            self.log_cache = Some((key, indices));
        }
        let indices = self
            .log_cache
            .as_ref()
            .map_or(&[][..], |(_, i)| i.as_slice());
        let line = |i: usize| self.log_line(source, i);
        let copied = copy_requested.then(|| {
            let text: Vec<&str> = indices
                .iter()
                .filter_map(|&i| line(i))
                .map(|l| l.text.as_str())
                .collect();
            ui.ctx().copy_text(text.join(
                "
",
            ));
            text.len()
        });
        console(ui, p, indices, &line, self.log_follow, source);
        if let Some(count) = copied {
            self.toasts
                .push(Kind::Info, tf!("play.copied_lines", count = count), "");
        }
    }

    /// The unfiltered game log or current launcher run, with its name and Minecraft version.
    /// The flag is true when the game never started and the launcher log goes instead.
    fn log_to_send(&self) -> (String, String, String, bool) {
        match self.log_source {
            LogSource::Game(id) => match self.runs.get(id) {
                Some(run) => {
                    let game_log = arctic_core::crash::with_latest_log_tail(
                        &run.log
                            .iter()
                            .map(|l| l.text.as_str())
                            .collect::<Vec<_>>()
                            .join("\n"),
                        &run.game_dir,
                        run.started,
                    );
                    let launcher = logbook::lines_since(run.launcher_mark);
                    let launcher: Vec<&str> = launcher.iter().map(String::as_str).collect();
                    match arctic_core::crash::log_to_send(&game_log, &launcher) {
                        arctic_core::crash::LogToSend::Game(text) => (
                            tf!("play.minecraft", version = run.version),
                            run.version.clone(),
                            arctic_core::crash::with_latest_log_header(
                                &text,
                                &run.game_dir,
                                run.started,
                            ),
                            false,
                        ),
                        arctic_core::crash::LogToSend::NeverStarted(text) => (
                            t!("play.launcher").to_owned(),
                            run.version.clone(),
                            text,
                            true,
                        ),
                        arctic_core::crash::LogToSend::Nothing => Default::default(),
                    }
                }
                None => Default::default(),
            },
            LogSource::Launcher => (
                t!("play.launcher").to_owned(),
                String::new(),
                self.launcher_log
                    .iter()
                    .map(|l| l.text.as_str())
                    .collect::<Vec<_>>()
                    .join("\n"),
                false,
            ),
        }
    }

    /// "Send this log to the staff?": says what goes, then sends it.
    pub(crate) fn send_logs_dialog(&mut self, ctx: &egui::Context) {
        if self.log_send == LogSend::Idle {
            return;
        }
        let p = self.palette();
        let sending = self.log_send == LogSend::Sending;
        let modal = egui::Modal::new(egui::Id::new("send_logs"))
            .frame(super::dialogs::dialog_frame(p))
            .show(ctx, |ui| {
                ui.set_width(400.0);
                ui.label(
                    RichText::new(t!("play.send_this_log_to_the_staff"))
                        .size(20.0)
                        .strong(),
                );
                ui.label(
                    RichText::new(t!("play.the_log_you_are_looking_at_goes_to_the")).color(p.muted),
                );
                ui.add_space(12.0);
                if sending {
                    ui.horizontal(|ui| {
                        ui.spinner();
                        ui.label(RichText::new(t!("play.sending")).color(p.muted));
                    });
                    return;
                }
                widgets::row(ui, |ui| {
                    if widgets::button(ui, p, None, t!("play.cancel"), false).clicked() {
                        self.log_send = LogSend::Idle;
                    }
                    if widgets::button(ui, p, Some(Icon::Discord), t!("nav.join_the_discord"), false)
                        .clicked()
                    {
                        ui.ctx().open_url(egui::OpenUrl::new_tab(crate::ui::about::DISCORD));
                    }
                    if widgets::button(ui, p, Some(Icon::Share), t!("play.send"), true).clicked() {
                        let (source, game, text, never_started) = self.log_to_send();
                        if text.trim().is_empty() {
                            self.log_send = LogSend::Idle;
                            self.toasts
                                .push(Kind::Info, t!("play.nothing_to_send_yet"), "");
                        } else {
                            if never_started {
                                self.toasts.push(
                                    Kind::Info,
                                    t!("play.the_game_never_started"),
                                    t!("play.the_launcher_log_is_sent_instead"),
                                );
                            }
                            self.log_send = LogSend::Sending;
                            self.tasks.send_log(source, game, text);
                        }
                    }
                });
            });
        if modal.should_close() && !sending {
            self.log_send = LogSend::Idle;
        }
    }

    /// The staff have the log: the code is on the clipboard.
    pub(crate) fn on_log_sent(&mut self, result: Result<String, String>, ctx: &egui::Context) {
        self.log_send = LogSend::Idle;
        match result {
            Ok(code) => {
                ctx.copy_text(code.clone());
                self.toasts.push(
                    Kind::Success,
                    tf!("play.sent", code = code),
                    t!("play.the_code_is_copied_paste_it_in_your_ticket"),
                );
            }
            Err(e) => self
                .toasts
                .push(Kind::Error, t!("play.couldnt_send_the_log"), e),
        }
    }

    fn launcher_lines(&self) -> &[LogLine] {
        self.launcher_archive
            .as_ref()
            .map_or(self.launcher_log.as_slice(), |(_, lines)| lines.as_slice())
    }

    fn log_line(&self, source: LogSource, i: usize) -> Option<&LogLine> {
        match source {
            LogSource::Game(id) => self.runs.get(id).and_then(|r| r.log.get(i)),
            LogSource::Launcher => self.launcher_lines().get(i),
        }
    }

    fn filter_log(&self, key: &LogViewKey) -> Vec<usize> {
        let matching_index = |(i, l): (usize, &LogLine)| {
            (l.level >= key.min_level
                && (key.query.is_empty() || l.text.to_lowercase().contains(&key.query)))
            .then_some(i)
        };
        match key.source {
            LogSource::Game(id) => self.runs.get(id).map_or_else(Vec::new, |r| {
                r.log
                    .iter()
                    .enumerate()
                    .filter_map(matching_index)
                    .collect()
            }),
            LogSource::Launcher => self
                .launcher_lines()
                .iter()
                .enumerate()
                .filter_map(matching_index)
                .collect(),
        }
    }

    fn launcher_run_picker(&mut self, ui: &mut egui::Ui) {
        if self
            .launcher_archive
            .as_ref()
            .is_some_and(|(path, _)| !path.is_file())
        {
            self.launcher_archive = None;
            self.log_cache = None;
        }
        let archive = self.launcher_archive.as_ref().map(|(path, _)| path);
        let current_label = t!("play.current_launcher_run");
        let selected = archive
            .and_then(|path| logbook::archive_label(path))
            .unwrap_or_else(|| current_label.to_owned());
        let mut selection = None;
        egui::ComboBox::from_id_salt("launcher_run")
            .selected_text(selected)
            .show_ui(ui, |ui| {
                if ui
                    .selectable_label(archive.is_none(), current_label)
                    .clicked()
                {
                    selection = Some(None);
                }
                for path in logbook::retained_log_paths(&self.dirs.launcher_logs()) {
                    let Some(label) = logbook::archive_label(&path) else {
                        continue;
                    };
                    if ui.selectable_label(archive == Some(&path), label).clicked() {
                        selection = Some(Some(path));
                    }
                }
            });
        match selection {
            Some(Some(path)) => self.view_launcher_archive(path),
            Some(None) => {
                self.launcher_archive = None;
                self.log_cache = None;
            }
            None => {}
        }
    }

    fn view_launcher_archive(&mut self, path: PathBuf) {
        match std::fs::read(&path) {
            Ok(bytes) => {
                let lines = String::from_utf8_lossy(&bytes)
                    .lines()
                    .map(|text| {
                        let level = match text
                            .strip_prefix('[')
                            .and_then(|text| text.split_once("] ["))
                            .and_then(|(_, text)| text.split_once(']'))
                        {
                            Some((/* i18n-ignore */ "ERROR", _)) => Level::Error,
                            Some((/* i18n-ignore */ "WARN", _)) => Level::Warn,
                            Some((/* i18n-ignore */ "INFO", _)) => Level::Info,
                            _ => Level::Debug,
                        };
                        LogLine {
                            level,
                            text: text.to_owned(),
                        }
                    })
                    .collect();
                self.launcher_archive = Some((path, lines));
                self.log_cache = None;
            }
            Err(e) => self.toasts.push(
                Kind::Error,
                t!("play.couldnt_read_launcher_log"),
                e.to_string(),
            ),
        }
    }

    /// Returns true when "Copy" was clicked.
    fn logs_toolbar(&mut self, ui: &mut egui::Ui) -> bool {
        let p = self.palette();
        let mut copy = false;
        // Wraps onto a second line instead of running into the buttons at the end.
        ui.horizontal_wrapped(|ui| {
            // One entry per game run (newest last), then the launcher.
            for run in &self.runs.list {
                // A bullet the launcher's font has (● isn't in it).
                let marker = if run.is_active() { "• " } else { "" };
                ui.push_id(run.id, |ui| {
                    ui.selectable_value(
                        &mut self.log_source,
                        LogSource::Game(run.id),
                        format!("{marker}{}", run.title),
                    );
                });
            }
            ui.selectable_value(
                &mut self.log_source,
                LogSource::Launcher,
                t!("play.launcher"),
            );
            if self.log_source == LogSource::Launcher {
                self.launcher_run_picker(ui);
            }
            ui.separator();
            for (level, name) in LEVELS {
                ui.selectable_value(&mut self.log_min_level, level, t!(name));
            }
            ui.separator();
            ui.add(
                widgets::text_field(&mut self.log_search)
                    .hint_text(t!("play.filter"))
                    .desired_width(180.0),
            );
            ui.checkbox(&mut self.log_follow, t!("play.auto_scroll"));
            ui.add_space(8.0);
            if let LogSource::Game(id) = self.log_source
                && widgets::icon_button(ui, p, Icon::Trash, t!("play.clear")).clicked()
                && let Some(run) = self.runs.get_mut(id)
            {
                run.clear_log();
            }
            let file = match self.log_source {
                LogSource::Game(id) => self.runs.get(id).and_then(|r| r.log_file.clone()),
                LogSource::Launcher => Some(self.launcher_archive.as_ref().map_or_else(
                    || self.dirs.launcher_logs().join("launcher.log"),
                    |(path, _)| path.clone(),
                )),
            };
            if let Some(file) = file.filter(|file| file.is_file())
                && widgets::icon_button(ui, p, Icon::Document, t!("play.open_log_file")).clicked()
            {
                let _ = open::that_detached(&file);
            }
            if widgets::icon_button(ui, p, Icon::Copy, t!("play.copy_shown_lines")).clicked() {
                copy = true;
            }
            if (self.log_source != LogSource::Launcher || self.launcher_archive.is_none())
                && widgets::icon_button(
                    ui,
                    p,
                    Icon::Share,
                    t!("play.send_this_log_to_the_arctic_staff"),
                )
                .clicked()
                && self.log_send == LogSend::Idle
            {
                self.log_send = LogSend::Asking;
            }
            if widgets::icon_button(
                ui,
                p,
                Icon::Discord,
                t!("nav.need_help_or_want_to_hear_about_updates"),
            )
            .clicked()
            {
                ui.ctx().open_url(egui::OpenUrl::new_tab(crate::ui::about::DISCORD));
            }
        });
        copy
    }
}

fn console<'a>(
    ui: &mut egui::Ui,
    p: &Palette,
    indices: &[usize],
    line: &dyn Fn(usize) -> Option<&'a LogLine>,
    follow: bool,
    source: LogSource,
) {
    let fill = if p.dark {
        p.bg.gamma_multiply(0.85)
    } else {
        egui::Color32::from_white_alpha(230)
    };
    egui::Frame::new()
        .fill(fill)
        .stroke(Stroke::new(1.0, p.card_stroke))
        .corner_radius(CornerRadius::same(12))
        .inner_margin(10.0)
        .show(ui, |ui| {
            ui.set_width(ui.available_width());
            let height = ui.available_height().max(240.0);
            if indices.is_empty() {
                ui.set_min_height(height);
                ui.centered_and_justified(|ui| {
                    let msg = match source {
                        LogSource::Game(_) => t!("play.no_output_yet"),
                        LogSource::Launcher => t!("play.nothing_logged_yet"),
                    };
                    ui.label(RichText::new(msg).color(p.muted));
                });
                return;
            }
            let row_height = ui.text_style_height(&TextStyle::Monospace);
            // Holding the mouse down (selecting) stops the view snapping back to new lines.
            let selecting = ui.input(|i| i.pointer.primary_down());
            // Dragging a selection past the top or bottom edge scrolls on, faster the further out. The
            // previous frame's view tells where the edges and the offset are.
            let memory_id = ui.id().with(("log_drag_scroll", format!("{source:?}")));
            let last: Option<(f32, f32, f32)> = ui.data(|d| d.get_temp(memory_id));
            let mut scroll_to = None;
            if selecting
                && let Some((top, bottom, offset)) = last
                && let Some(pointer) = ui.input(|i| i.pointer.latest_pos())
            {
                let above = (top - pointer.y).clamp(0.0, 80.0);
                let below = (pointer.y - bottom).clamp(0.0, 80.0);
                if above > 0.0 || below > 0.0 {
                    scroll_to = Some((offset + (below - above) * 0.5).max(0.0));
                    ui.ctx().request_repaint();
                }
            }
            // The scroll area ignores the wheel while a selection is being dragged; do it here.
            if selecting && let Some((_, _, offset)) = last {
                let wheel = ui.input(|i| i.smooth_scroll_delta().y);
                if wheel != 0.0 {
                    scroll_to = Some((scroll_to.unwrap_or(offset) - wheel).max(0.0));
                    ui.ctx().request_repaint();
                }
            }
            // Stick-to-bottom is our own state, driven by where the user leaves the view, never by our
            // own jumps (egui's built-in stick fought the wheel every frame). Keyed per log source.
            let source_key = format!("{source:?}");
            let stick_id = ui.id().with(("log_stick", &source_key));
            let mut stick: Stick = ui.data(|d| d.get_temp(stick_id)).unwrap_or_default();
            // Shift+wheel scrolls sideways, which must not unstick.
            let wheel_y = ui.input(|i| {
                if i.modifiers.shift {
                    0.0
                } else {
                    i.smooth_scroll_delta().y
                }
            });
            let over = ui.rect_contains_pointer(ui.max_rect());
            let spacing = ui.spacing().item_spacing.y;
            let predicted_max = stick
                .inner_height
                .map(|h| (indices.len() as f32 * (row_height + spacing) - spacing - h).max(0.0));
            let pin = stick.before_frame(follow, over && wheel_y > 0.0)
                && !selecting
                && scroll_to.is_none();
            let mut scroll = egui::ScrollArea::both()
                .auto_shrink(false)
                .max_height(height);
            let mut set = None;
            if let Some(offset) = scroll_to {
                scroll = scroll.vertical_scroll_offset(offset);
            } else if pin && let Some(max) = predicted_max {
                // Instant jump to the bottom as of this frame's line count; never an unclamped value.
                scroll = scroll.vertical_scroll_offset(max);
                set = Some(max);
            }
            let area = scroll.show_rows(ui, row_height, indices.len(), |ui, range| {
                for l in indices[range].iter().filter_map(|&i| line(i)) {
                    let color = match l.level {
                        Level::Error => p.error,
                        Level::Warn => p.warn,
                        Level::Debug => p.muted,
                        Level::Info => p.text,
                    };
                    ui.add(
                        egui::Label::new(RichText::new(&l.text).monospace().color(color)).extend(),
                    );
                }
            });
            let max_offset = (area.content_size.y - area.inner_rect.height()).max(0.0);
            stick.inner_height = Some(area.inner_rect.height());
            // Pinning without a prediction yet (first frame): nothing to compare against.
            let set = if pin && set.is_none() && scroll_to.is_none() {
                Some(area.state.offset.y)
            } else {
                set
            };
            stick.after_frame(follow, area.state.offset.y, max_offset, set);
            ui.data_mut(|d| {
                d.insert_temp(stick_id, stick);
                d.insert_temp(
                    memory_id,
                    (
                        area.inner_rect.top(),
                        area.inner_rect.bottom(),
                        area.state.offset.y,
                    ),
                )
            });
        });
}

/// Whether the log view is glued to the newest line.
#[derive(Clone, Copy, Default, Debug, PartialEq)]
struct Stick {
    stuck: bool,
    was_following: bool,
    /// Viewport height of the previous frame, to predict the bottom offset.
    inner_height: Option<f32>,
}

/// Distance from the bottom, in points, at which the view pauses; resuming needs to be closer.
const STICK_EPSILON: f32 = 4.0;

impl Stick {
    /// Before drawing: turning Auto-scroll on sticks once, turning it off unsticks. Returns whether
    /// to pin the view to the bottom this frame; an upward wheel frame is left alone so slow
    /// scrolls accumulate instead of being undone every frame.
    fn before_frame(&mut self, follow: bool, wheel_up: bool) -> bool {
        if follow && !self.was_following {
            self.stuck = true;
        }
        if !follow {
            self.stuck = false;
        }
        self.was_following = follow;
        self.stuck && !wheel_up
    }

    /// After drawing, with the offset we pinned to (if any): pause when the user moved the view up by
    /// at least the threshold (wheel, scrollbar, content or selection drag), resume once back within it.
    fn after_frame(&mut self, follow: bool, offset: f32, max_offset: f32, set: Option<f32>) {
        if !follow {
            self.stuck = false;
        } else if self.stuck {
            let expected = set.map_or(max_offset, |s| s.min(max_offset));
            if offset < expected - STICK_EPSILON {
                self.stuck = false;
            }
        } else if offset > max_offset - STICK_EPSILON {
            self.stuck = true;
        }
    }
}

#[cfg(test)]
mod stick_tests {
    use super::Stick;
    use eframe::egui;

    fn on() -> Stick {
        let mut s = Stick::default();
        assert!(s.before_frame(true, false));
        s
    }

    #[test]
    fn wheel_up_big_step_pauses_and_is_not_pinned() {
        let mut s = on();
        assert!(!s.before_frame(true, true));
        s.after_frame(true, 100.0, 120.0, None);
        assert!(!s.stuck);
        // Content grew while paused: stays paused.
        s.before_frame(true, false);
        s.after_frame(true, 100.0, 150.0, None);
        assert!(!s.stuck);
    }

    #[test]
    fn slow_wheel_accumulates_before_pausing() {
        let mut s = on();
        for (i, off) in [119.0, 118.0, 117.0].into_iter().enumerate() {
            assert!(!s.before_frame(true, true), "frame {i}");
            s.after_frame(true, off, 120.0, None);
            assert!(s.stuck, "frame {i}");
        }
        s.before_frame(true, true);
        s.after_frame(true, 115.0, 120.0, None);
        assert!(!s.stuck);
    }

    #[test]
    fn small_wiggle_then_stop_stays_stuck() {
        let mut s = on();
        s.before_frame(true, true);
        s.after_frame(true, 118.0, 120.0, None);
        assert!(s.before_frame(true, false));
        s.after_frame(true, 120.0, 120.0, Some(120.0));
        assert!(s.stuck);
    }

    #[test]
    fn scrollbar_or_content_drag_pauses() {
        let mut s = on();
        assert!(s.before_frame(true, false));
        // We pinned to 120, but the drag left the view at 60.
        s.after_frame(true, 60.0, 120.0, Some(120.0));
        assert!(!s.stuck);
        assert!(!s.before_frame(true, false));
    }

    #[test]
    fn pinned_value_beyond_real_max_does_not_pause() {
        let mut s = on();
        s.after_frame(true, 118.0, 118.0, Some(125.0));
        assert!(s.stuck);
        // Underestimated pin: offset equals what we set.
        s.after_frame(true, 110.0, 120.0, Some(110.0));
        assert!(s.stuck);
    }

    #[test]
    fn scrolling_back_to_bottom_resumes() {
        let mut s = on();
        s.before_frame(true, true);
        s.after_frame(true, 60.0, 120.0, None);
        assert!(!s.stuck);
        s.before_frame(true, false);
        s.after_frame(true, 110.0, 120.0, None);
        assert!(!s.stuck);
        s.before_frame(true, false);
        s.after_frame(true, 118.0, 120.0, None);
        assert!(s.stuck);
    }

    #[test]
    fn disabled_never_sticks() {
        let mut s = Stick::default();
        assert!(!s.before_frame(false, false));
        s.after_frame(false, 120.0, 120.0, None);
        assert!(!s.stuck);
    }

    /// Drives the same ScrollArea + Stick glue through a headless egui context.
    #[test]
    fn headless_scroll_area_follows_appends_and_pauses_on_wheel() {
        let ctx = egui::Context::default();
        ctx.set_fonts(egui::FontDefinitions::default());
        let mut stick = Stick::default();
        let mut rows = 100usize;
        let frame = |wheel: f32, rows: usize, stick: &mut Stick| -> (f32, f32) {
            let mut input = egui::RawInput {
                screen_rect: Some(egui::Rect::from_min_size(
                    egui::Pos2::ZERO,
                    egui::vec2(400.0, 300.0),
                )),
                ..Default::default()
            };
            input
                .events
                .push(egui::Event::PointerMoved(egui::pos2(100.0, 100.0)));
            if wheel != 0.0 {
                input.events.push(egui::Event::MouseWheel {
                    unit: egui::MouseWheelUnit::Point,
                    delta: egui::vec2(0.0, wheel),
                    phase: egui::TouchPhase::Move,
                    modifiers: egui::Modifiers::NONE,
                });
            }
            let mut out = (0.0, 0.0);
            let mut full = ctx.run_ui(input, |ui| {
                let rh = ui.text_style_height(&egui::TextStyle::Monospace);
                let sp = ui.spacing().item_spacing.y;
                let wheel_up = ui.input(|i| i.smooth_scroll_delta().y) > 0.0;
                let pin = stick.before_frame(true, wheel_up);
                let mut sa = egui::ScrollArea::both()
                    .auto_shrink(false)
                    .max_height(200.0);
                let predicted = stick
                    .inner_height
                    .map(|h| (rows as f32 * (rh + sp) - sp - h).max(0.0));
                let mut set = None;
                if pin && let Some(m) = predicted {
                    sa = sa.vertical_scroll_offset(m);
                    set = Some(m);
                }
                let area = sa.show_rows(ui, rh, rows, |ui, r| {
                    for i in r {
                        ui.label(format!("{i}"));
                    }
                });
                let max = (area.content_size.y - area.inner_rect.height()).max(0.0);
                stick.inner_height = Some(area.inner_rect.height());
                let set = if pin && set.is_none() {
                    Some(area.state.offset.y)
                } else {
                    set
                };
                stick.after_frame(true, area.state.offset.y, max, set);
                out = (area.state.offset.y, max);
            });
            full.textures_delta.clear();
            out
        };
        for _ in 0..3 {
            frame(0.0, rows, &mut stick);
        }
        for _ in 0..10 {
            rows += 5;
            let (off, max) = frame(0.0, rows, &mut stick);
            assert!((off - max).abs() < 1.0, "off {off} max {max}");
        }
        let (off0, max) = frame(40.0, rows, &mut stick);
        assert!(off0 < max - 4.0 && !stick.stuck, "off {off0} max {max}");
        // egui smooths the wheel over a few frames; let it settle, then appends must not move the view.
        let mut off = off0;
        for _ in 0..30 {
            off = frame(0.0, rows, &mut stick).0;
        }
        rows += 5;
        let (off2, _) = frame(0.0, rows, &mut stick);
        assert!(
            (off2 - off).abs() < 1.0,
            "view moved while paused: {off} -> {off2}"
        );
    }
}
