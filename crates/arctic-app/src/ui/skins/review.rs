//! The live "Checking your skin…" status after a skin is shared to the gallery.
//!
//! Measured from the moderation log (2026-11-30, 13 approvals): median 44 s, max 94 s from upload to
//! approval. So the status polls every couple of seconds for three minutes (well past that), then
//! stops and says it is still in review.

use arctic_core::cosmetics::ReviewState;
use eframe::egui::{self, RichText};

use crate::t;
use crate::theme::Palette;

/// Seconds between status requests.
pub const POLL_EVERY: f64 = 2.5;
/// How long to keep polling before settling on "still in review".
pub const POLL_FOR: f64 = 180.0;
/// Failed requests in a row before giving up with an error.
pub const MAX_FAILURES: u32 = 3;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Phase {
    Checking,
    Approved,
    Rejected,
    /// Still pending after [`POLL_FOR`]: polling stopped.
    StillInReview,
    /// The status could not be read; the error was shown once.
    Failed,
}

#[derive(Debug, Clone)]
pub struct ReviewWatch {
    pub id: String,
    pub name: String,
    pub phase: Phase,
    started: f64,
    next_poll: f64,
    in_flight: bool,
    failures: u32,
}

impl ReviewWatch {
    pub fn new(id: String, name: String, now: f64) -> Self {
        Self {
            id,
            name,
            phase: Phase::Checking,
            started: now,
            next_poll: now + POLL_EVERY,
            in_flight: false,
            failures: 0,
        }
    }

    /// True when a status request should go out now (and marks it as sent).
    pub fn due(&mut self, now: f64) -> bool {
        if self.phase != Phase::Checking {
            return false;
        }
        if now - self.started >= POLL_FOR {
            self.phase = Phase::StillInReview;
            return false;
        }
        if self.in_flight || now < self.next_poll {
            return false;
        }
        self.in_flight = true;
        true
    }

    /// Take the answer of a status request. Returns an error to show when the watch gives up.
    pub fn answer(&mut self, now: f64, result: Result<ReviewState, String>) -> Option<String> {
        self.in_flight = false;
        if self.phase != Phase::Checking {
            return None;
        }
        match result {
            Ok(ReviewState::Approved) => self.phase = Phase::Approved,
            Ok(ReviewState::Rejected) => self.phase = Phase::Rejected,
            Ok(ReviewState::Pending | ReviewState::Unknown) => {
                self.failures = 0;
                self.next_poll = now + POLL_EVERY;
                if now - self.started >= POLL_FOR {
                    self.phase = Phase::StillInReview;
                }
            }
            Err(e) => {
                self.failures += 1;
                self.next_poll = now + POLL_EVERY;
                if self.failures >= MAX_FAILURES {
                    self.phase = Phase::Failed;
                    return Some(e);
                }
            }
        }
        None
    }

    /// Seconds until the next poll is worth looking at (for scheduling a repaint).
    pub fn wake_in(&self, now: f64) -> f64 {
        (self.next_poll - now).clamp(0.25, POLL_EVERY)
    }
}

/// The poll shared by both galleries: the id to ask the server about when it is time (whatever
/// tab is open), and a repaint scheduled for the next one. Signing out drops the watch.
pub(super) fn poll(
    review: &mut Option<ReviewWatch>,
    signed_in: bool,
    now: f64,
    ctx: &egui::Context,
) -> Option<String> {
    let watch = review.as_mut()?;
    if watch.phase != Phase::Checking {
        return None;
    }
    if !signed_in {
        *review = None;
        return None;
    }
    let ask = watch.due(now).then(|| watch.id.clone());
    let wake = review.as_ref().map_or(POLL_EVERY, |w| w.wake_in(now));
    ctx.request_repaint_after(std::time::Duration::from_secs_f64(wake));
    ask
}

/// Labels shown inside a gallery review status banner.
pub(super) struct ReviewBannerText<'a> {
    pub checking: &'a str,
    pub note: &'a str,
    pub approved: String,
    pub rejected: String,
    pub still_in_review: &'a str,
}

/// Draw the compact moderation status banner for a newly shared skin or cape.
/// Returns `true` when the user dismissed the finished banner.
pub(super) fn draw_review_banner(
    ui: &mut egui::Ui,
    p: &Palette,
    watch: &ReviewWatch,
    text: ReviewBannerText<'_>,
) -> bool {
    let mut dismiss = false;
    egui::Frame::new()
        .fill(p.card_fill)
        .stroke(egui::Stroke::new(1.0, p.card_stroke))
        .corner_radius(8)
        .inner_margin(10)
        .show(ui, |ui| {
            ui.set_width(ui.available_width());
            ui.horizontal(|ui| {
                let (title, note, color) = match watch.phase {
                    Phase::Checking => (text.checking.to_owned(), Some(text.note), p.text),
                    Phase::Approved => (text.approved, None, p.accent),
                    Phase::Rejected => (text.rejected, None, p.error),
                    Phase::StillInReview | Phase::Failed => {
                        (text.still_in_review.to_owned(), None, p.text)
                    }
                };
                if watch.phase == Phase::Checking {
                    ui.spinner();
                }
                ui.vertical(|ui| {
                    ui.label(RichText::new(title).color(color));
                    if let Some(note) = note {
                        ui.label(RichText::new(note).small().color(p.muted));
                    }
                });
                if watch.phase != Phase::Checking {
                    ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
                        if ui.button(t!("common.close")).clicked() {
                            dismiss = true;
                        }
                    });
                }
            });
        });
    ui.add_space(10.0);
    dismiss
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn checks_then_reports_approval() {
        let mut w = ReviewWatch::new("a".into(), "Ice Knight".into(), 100.0);
        assert_eq!(w.phase, Phase::Checking);
        assert!(!w.due(101.0), "first poll waits a moment");
        assert!(w.due(102.6));
        assert!(!w.due(103.0), "one request at a time");
        assert_eq!(w.answer(103.0, Ok(ReviewState::Pending)), None);
        assert_eq!(w.phase, Phase::Checking);
        assert!(!w.due(104.0));
        assert!(w.due(105.6));
        w.answer(106.0, Ok(ReviewState::Approved));
        assert_eq!(w.phase, Phase::Approved);
        assert!(!w.due(200.0), "no polling after the answer");
    }

    #[test]
    fn rejection_is_final() {
        let mut w = ReviewWatch::new("a".into(), "x".into(), 0.0);
        assert!(w.due(3.0));
        w.answer(3.0, Ok(ReviewState::Rejected));
        assert_eq!(w.phase, Phase::Rejected);
        assert!(!w.due(10.0));
    }

    #[test]
    fn still_pending_after_three_minutes_stops_polling() {
        let mut w = ReviewWatch::new("a".into(), "x".into(), 0.0);
        let mut now = 0.0;
        let mut polls = 0;
        while now < POLL_FOR + 5.0 {
            now += 0.5;
            if w.due(now) {
                polls += 1;
                w.answer(now, Ok(ReviewState::Pending));
            }
        }
        assert_eq!(w.phase, Phase::StillInReview);
        // About one request per 2.5 s for 3 minutes, not a tight loop and not forever.
        assert!((60..=75).contains(&polls), "{polls} polls");
        assert!(!w.due(now + 100.0));
    }

    #[test]
    fn a_slow_last_answer_still_settles() {
        let mut w = ReviewWatch::new("a".into(), "x".into(), 0.0);
        assert!(w.due(179.0));
        w.answer(181.0, Ok(ReviewState::Pending));
        assert_eq!(w.phase, Phase::StillInReview);
    }

    #[test]
    fn errors_are_tolerated_a_couple_of_times_then_reported() {
        let mut w = ReviewWatch::new("a".into(), "x".into(), 0.0);
        assert!(w.due(3.0));
        assert_eq!(w.answer(3.0, Err("net".into())), None);
        assert!(w.due(6.0));
        assert_eq!(w.answer(6.0, Err("net".into())), None);
        assert!(w.due(9.0));
        assert_eq!(w.answer(9.0, Err("net".into())), Some("net".into()));
        assert_eq!(w.phase, Phase::Failed);
        assert!(!w.due(20.0));
    }

    #[test]
    fn a_good_answer_resets_the_error_count() {
        let mut w = ReviewWatch::new("a".into(), "x".into(), 0.0);
        for (i, ok) in [false, false, true, false, false].into_iter().enumerate() {
            let now = 3.0 * (i as f64 + 1.0);
            assert!(w.due(now));
            let r = if ok {
                Ok(ReviewState::Pending)
            } else {
                Err("net".into())
            };
            assert_eq!(w.answer(now, r), None);
        }
        assert_eq!(w.phase, Phase::Checking);
    }
}
