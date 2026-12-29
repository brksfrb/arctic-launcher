//! Dedicated Chat tab with a minimalistic split layout (friends list on the
//! left, full-height conversation on the right) and live unread badges.

use std::collections::{HashMap, HashSet};

use arctic_core::friends::{Friend, Message};
use eframe::egui::{
    self, Align, Align2, Color32, CornerRadius, CursorIcon, FontId, Layout, RichText, Sense, vec2,
};

use crate::app::{ArcticApp, Tab};
use crate::art::icons::{self, Icon};
use crate::art::lerp_color;
use crate::tasks::Outcome;
use crate::theme;
use crate::toasts::{Kind, ToastAction};
use crate::ui::arctic_access::{Access, PlayerSession, Request};
use crate::widgets;
use crate::{t, tf};

/// Seconds between checks for new messages: on the Chat tab, and elsewhere.
const POLL_OPEN: f64 = 4.0;
const POLL_AWAY: f64 = 20.0;
const LIST_MIN_W: f32 = 220.0;
const LIST_MAX_W: f32 = 270.0;
const ROW_H: f32 = 54.0;
const DOT: f32 = 4.5;
const IMAGE_W: f32 = 260.0;
const IMAGE_H: f32 = 146.0;
const PICKER_COUNT: usize = 12;
const PICKER_W: f32 = 128.0;
const PICKER_H: f32 = 72.0;

/// A screenshot of a chat, decoded here into a texture of its own (so it has a size from the start and
/// does not wait on the generic image loaders).
#[derive(Clone)]
enum Picture {
    Loading,
    Ready(egui::TextureHandle, egui::Vec2),
    Failed,
}

/// A screenshot in a chat bubble (click it to see it large).
fn picture(
    ui: &mut egui::Ui,
    p: &crate::theme::Palette,
    state: Option<&Picture>,
    id: &str,
    view: &mut Option<String>,
) {
    match state {
        Some(Picture::Ready(texture, size)) => {
            let fit = (IMAGE_W / size.x).min(IMAGE_H / size.y);
            let r = ui.add(
                egui::Image::new(egui::load::SizedTexture::new(texture.id(), *size * fit))
                    .corner_radius(6)
                    .sense(egui::Sense::click()),
            );
            if r.on_hover_cursor(CursorIcon::PointingHand).clicked() {
                *view = Some(id.to_owned());
            }
        }
        Some(Picture::Failed) => {
            ui.label(
                RichText::new(t!("social.screenshot_unavailable"))
                    .small()
                    .color(p.muted),
            );
        }
        _ => {
            ui.add_sized(vec2(IMAGE_W, IMAGE_H), egui::Spinner::new());
        }
    }
}

/// A friend's screenshot, decoded with limits: nothing wider or taller than a screenshot can be, and a
/// small memory budget, so a crafted picture cannot make the launcher allocate without end.
fn decode_limited(bytes: &[u8]) -> Option<image::DynamicImage> {
    const MAX_SIDE: u32 = 4096;
    const MAX_ALLOC: u64 = 96 * 1024 * 1024;
    let mut reader = image::ImageReader::new(std::io::Cursor::new(bytes))
        .with_guessed_format()
        .ok()?;
    let mut limits = image::Limits::default();
    limits.max_image_width = Some(MAX_SIDE);
    limits.max_image_height = Some(MAX_SIDE);
    limits.max_alloc = Some(MAX_ALLOC);
    reader.limits(limits);
    reader.decode().ok()
}

fn friend_dot_color(p: &theme::Palette, f: &Friend) -> Color32 {
    if f.in_game {
        Color32::from_rgb(0x86, 0xEF, 0xAC)
    } else if f.online {
        p.accent
    } else {
        p.muted.gamma_multiply(0.45)
    }
}

fn message_local_time(sent: u64) -> Option<chrono::DateTime<chrono::Local>> {
    use chrono::{Local, TimeZone};
    if sent == 0 {
        return None;
    }
    if sent >= 1_000_000_000_000 {
        Local.timestamp_millis_opt(sent as i64).single()
    } else {
        Local.timestamp_opt(sent as i64, 0).single()
    }
}

fn format_date_divider(date: chrono::NaiveDate, today: chrono::NaiveDate) -> String {
    if date == today {
        t!("social.today").to_owned()
    } else if today.pred_opt() == Some(date) {
        t!("social.yesterday").to_owned()
    } else {
        date.format("%b %-d, %Y").to_string()
    }
}

/// If the system clipboard currently holds an image (e.g. Win+Shift+S or Copy Image),
/// write it as a PNG to a temporary file and return its path.
fn save_clipboard_image() -> Option<std::path::PathBuf> {
    let mut cb = arboard::Clipboard::new().ok()?;
    let img = cb.get_image().ok()?;
    let rgba = image::RgbaImage::from_raw(
        img.width as u32,
        img.height as u32,
        img.bytes.into_owned(),
    )?;
    let nanos = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map_or(0, |d| d.as_nanos());
    let path = std::env::temp_dir().join(format!("arctic-chat-paste-{nanos}.png"));
    rgba.save_with_format(&path, image::ImageFormat::Png).ok()?;
    Some(path)
}

fn friend_status_text(f: &Friend) -> String {
    match (&f.server, f.in_game, f.online) {
        (Some(s), _, _) => tf!("social.playing_on", s = s),
        (None, true, _) => t!("social.in_game").to_owned(),
        (None, false, true) => "online".to_owned(),
        _ => "offline".to_owned(),
    }
}

fn truncate_text(ui: &egui::Ui, text: &str, font: &FontId, max_w: f32) -> String {
    if max_w <= 12.0 {
        return String::new();
    }
    let width = |s: &str| {
        ui.painter()
            .layout_no_wrap(s.to_owned(), font.clone(), Color32::WHITE)
            .size()
            .x
    };
    if width(text) <= max_w {
        return text.to_owned();
    }
    let mut out = text.to_owned();
    while out.chars().count() > 1 {
        out.pop();
        let trimmed = out.trim_end();
        let candidate = format!("{trimmed}…");
        if width(&candidate) <= max_w {
            return candidate;
        }
    }
    "…".to_owned()
}

#[derive(Default)]
pub struct ChatUi {
    /// (friend profile id, name) of the open conversation.
    open: Option<(String, String)>,
    messages: Vec<Message>,
    loading: Option<Request>,
    load_error: Option<String>,
    draft: String,
    search: String,
    sending: HashMap<String, Request>,
    /// Newest message id seen; `None` until the first poll (which only
    /// sets it, so old messages don't pop up as new).
    last_id: Option<i64>,
    polling: bool,
    polled_at: Option<f64>,
    /// Account the chat state is for.
    account: Option<PlayerSession>,
    /// Screenshots in the conversation, by attachment id.
    pictures: HashMap<String, Picture>,
    /// When a conversation last drew its screenshots (they go from the GPU a while after).
    pictures_seen: Option<std::time::Instant>,
    /// The screenshot picker is open.
    picking: bool,
    /// A screenshot shown large (image URI).
    viewing: Option<String>,
    /// Live unread increments received via chat polling before the next friends overview sync.
    unread_bump: HashMap<String, u32>,
    /// Friends whose conversation was opened locally since the last friends overview sync.
    read_locally: HashSet<String>,
}

impl ChatUi {
    fn set_owner(&mut self, owner: PlayerSession) {
        if self.account.as_ref() != Some(&owner) {
            *self = Self {
                account: Some(owner),
                ..Self::default()
            };
        }
    }

    fn effective_unread(&self, friend_id: &str, server_unread: u32) -> u32 {
        let base = if self.read_locally.contains(friend_id) {
            0
        } else {
            server_unread
        };
        base.saturating_add(self.unread_bump.get(friend_id).copied().unwrap_or(0))
    }

    fn mark_read(&mut self, friend_id: &str) {
        self.unread_bump.remove(friend_id);
        self.read_locally.insert(friend_id.to_owned());
    }

    fn note_incoming_unread(&mut self, friend_id: &str) {
        *self.unread_bump.entry(friend_id.to_owned()).or_insert(0) += 1;
    }

    /// Let go of the screenshots' textures once the conversation hasn't drawn them for `limit`.
    pub fn release_pictures(&mut self, now: std::time::Instant, limit: std::time::Duration) {
        if self.viewing.is_none() && crate::trim::is_idle(self.pictures_seen, now, limit) {
            self.release_pictures_now();
        }
    }

    /// Let go of every screenshot's texture (they are fetched again when drawn).
    pub fn release_pictures_now(&mut self) {
        self.pictures
            .retain(|_, p| !matches!(p, Picture::Ready(..)));
        self.viewing = None;
    }
}

impl ArcticApp {
    /// Unread messages for a single friend (server count + live poll increments).
    pub(crate) fn unread_for_friend(&self, friend: &Friend) -> u32 {
        self.chat.effective_unread(&friend.id, friend.unread)
    }

    /// Total unread messages across all friends, shown on the sidebar Chat badge.
    pub(crate) fn unread_chat_count(&self) -> u32 {
        let mut seen = HashSet::new();
        let mut total: u32 = 0;
        if let Some(overview) = self.friends_overview() {
            for f in &overview.friends {
                seen.insert(f.id.as_str());
                total = total.saturating_add(self.chat.effective_unread(&f.id, f.unread));
            }
        }
        for (id, bump) in &self.chat.unread_bump {
            if !seen.contains(id.as_str()) {
                total = total.saturating_add(*bump);
            }
        }
        total
    }

    /// Called after a fresh friends overview arrives from the server so local deltas reset cleanly.
    pub(crate) fn on_friends_synced_chat(&mut self) {
        self.chat.unread_bump.clear();
        self.chat.read_locally.clear();
        if self.tab == Tab::Chat
            && let Some((id, _)) = self.chat.open.clone()
        {
            self.chat.mark_read(&id);
            self.clear_friend_unread(&id);
        }
    }

    /// Keep polling for messages while the launcher runs.
    pub(crate) fn chat_tick(&mut self, now: f64, page_open: bool) {
        let Some(account) = self.accounts.active().filter(|a| a.on_arctic()).cloned() else {
            if self.chat.account.is_some() {
                self.chat = ChatUi::default();
            }
            return;
        };
        let c = &mut self.chat;
        c.set_owner(self.tasks.player_session(&account));
        if c.loading.is_some_and(Request::expired) {
            c.loading = None;
            c.load_error = Some(t!("accounts.request_timed_out").to_owned());
        }
        if page_open
            && let Some((id, _)) = c.open.clone()
            && (c.unread_bump.contains_key(&id) || !c.read_locally.contains(&id))
        {
            c.mark_read(&id);
            self.clear_friend_unread(&id);
        }
        let c = &mut self.chat;
        let every = if page_open { POLL_OPEN } else { POLL_AWAY };
        if c.polling || c.polled_at.is_some_and(|at| now - at < every) {
            return;
        }
        c.polling = true;
        c.polled_at = Some(now);
        let after = c.last_id.unwrap_or(-1);
        let reading = c
            .open
            .as_ref()
            .map(|(id, _)| id.clone())
            .filter(|_| page_open);
        self.tasks.chat_poll(account, after, reading);
    }

    /// Open a conversation and switch directly to the Chat tab.
    pub(crate) fn open_chat_tab(&mut self, friend: String, name: String, now: f64) {
        self.open_chat(friend, name);
        self.set_tab(Tab::Chat, now);
    }

    pub(crate) fn open_chat(&mut self, friend: String, name: String) {
        let Some(account) = self.accounts.active().filter(|a| a.on_arctic()).cloned() else {
            return;
        };
        self.chat.set_owner(self.tasks.player_session(&account));
        self.chat.mark_read(&friend);
        self.clear_friend_unread(&friend);
        self.chat.open = Some((friend.clone(), name));
        self.chat.messages.clear();
        self.chat.load_error = None;
        self.chat.picking = false;
        let request = Request::start();
        self.chat.loading = Some(request);
        self.tasks.chat_open(account, friend, request);
    }

    /// Full-height split Chat page: friends list on the left, active conversation on the right.
    pub(crate) fn chat_tab(&mut self, ui: &mut egui::Ui) {
        let p = self.palette();
        widgets::page_header(ui, p, t!("nav.chat"), "");

        let Some(account) = self.accounts.active().filter(|a| a.on_arctic()).cloned() else {
            theme::card(p).show(ui, |ui| {
                ui.set_width(ui.available_width());
                ui.label(
                    RichText::new(t!("social.sign_in_with_arctic_to_chat"))
                        .size(15.0)
                        .color(p.muted),
                );
                ui.add_space(10.0);
                if widgets::button(ui, p, Some(Icon::Friends), t!("social.open_friends"), true)
                    .clicked()
                {
                    let now = ui.input(|i| i.time);
                    self.set_tab(Tab::Together, now);
                }
            });
            return;
        };
        self.chat.set_owner(self.tasks.player_session(&account));

        let Some(overview) = self.friends_overview().cloned() else {
            theme::card(p).show(ui, |ui| {
                ui.set_width(ui.available_width());
                self.arctic_access_notice(ui, Access::Loading, t!("social.loading_friends"));
            });
            return;
        };

        let mut friends = overview.friends;
        friends.sort_by(|a, b| {
            let ua = self.chat.effective_unread(&a.id, a.unread);
            let ub = self.chat.effective_unread(&b.id, b.unread);
            ub.cmp(&ua)
                .then_with(|| b.in_game.cmp(&a.in_game))
                .then_with(|| b.online.cmp(&a.online))
                .then_with(|| a.name.to_lowercase().cmp(&b.name.to_lowercase()))
        });

        // Keep the open conversation's display name fresh if the friend renamed themselves.
        if let Some((open_id, open_name)) = &mut self.chat.open
            && let Some(f) = friends.iter().find(|f| f.id == *open_id)
            && *open_name != f.name
        {
            *open_name = f.name.clone();
        }

        let avail = ui.available_size();
        let total_w = avail.x.max(480.0);
        let total_h = avail.y.max(320.0);
        let list_w = (total_w * 0.30).clamp(LIST_MIN_W, LIST_MAX_W);

        egui::Frame::new()
            .fill(p.card_fill)
            .stroke(egui::Stroke::new(1.0, p.card_stroke))
            .corner_radius(14)
            .inner_margin(0)
            .show(ui, |ui| {
                ui.set_min_size(vec2(total_w, total_h));
                ui.set_max_size(vec2(total_w, total_h));
                let card_rect = ui.max_rect();

                let left_rect = egui::Rect::from_min_size(card_rect.min, vec2(list_w, total_h));
                let divider_x = left_rect.right();
                let right_rect = egui::Rect::from_min_size(
                    egui::pos2(divider_x + 1.0, card_rect.top()),
                    vec2((total_w - list_w - 1.0).max(200.0), total_h),
                );

                // Subtle vertical divider between friend list and chat box.
                ui.painter().vline(
                    divider_x,
                    card_rect.y_range(),
                    egui::Stroke::new(1.0, p.card_stroke),
                );

                // Left pane: search + friends list.
                let mut left_ui = ui.new_child(
                    egui::UiBuilder::new()
                        .max_rect(left_rect)
                        .layout(Layout::top_down(Align::Min)),
                );
                self.chat_friends_pane(&mut left_ui, &friends);

                // Right pane: active conversation or clean empty state.
                let mut right_ui = ui.new_child(
                    egui::UiBuilder::new()
                        .max_rect(right_rect)
                        .layout(Layout::top_down(Align::Min)),
                );
                self.chat_conversation_pane(&mut right_ui, &friends);
            });
    }

    fn chat_friends_pane(&mut self, ui: &mut egui::Ui, friends: &[Friend]) {
        let p = self.palette();
        let pane_w = ui.available_width();

        // Top search bar.
        egui::Frame::new()
            .inner_margin(egui::Margin::symmetric(12, 12))
            .show(ui, |ui| {
                ui.add(
                    widgets::text_field(&mut self.chat.search)
                        .hint_text(t!("social.search_friends"))
                        .desired_width(ui.available_width()),
                );
            });

        let div_y = ui.cursor().top();
        ui.painter().hline(
            ui.max_rect().x_range(),
            div_y,
            egui::Stroke::new(1.0, p.card_stroke),
        );
        ui.add_space(1.0);

        let query = self.chat.search.trim().to_lowercase();
        let mut select: Option<(String, String)> = None;
        let open_id = self.chat.open.as_ref().map(|(id, _)| id.clone());

        egui::ScrollArea::vertical()
            .id_salt("chat_friends_scroll")
            .auto_shrink([false, false])
            .show(ui, |ui| {
                egui::Frame::new()
                    .inner_margin(egui::Margin::symmetric(8, 8))
                    .show(ui, |ui| {
                        let filtered: Vec<&Friend> = friends
                            .iter()
                            .filter(|f| {
                                query.is_empty() || f.name.to_lowercase().contains(&query)
                            })
                            .collect();

                        if filtered.is_empty() {
                            ui.add_space(16.0);
                            ui.vertical_centered(|ui| {
                                ui.label(
                                    RichText::new(if friends.is_empty() {
                                        t!("social.no_friends_yet")
                                    } else {
                                        t!("social.no_matching_friends")
                                    })
                                    .small()
                                    .color(p.muted),
                                );
                            });
                            return;
                        }

                        for f in filtered {
                            let selected = open_id.as_deref() == Some(f.id.as_str());
                            let unread = self.chat.effective_unread(&f.id, f.unread);
                            let row_w = (pane_w - 16.0).max(120.0);
                            let (rect, resp) =
                                ui.allocate_exact_size(vec2(row_w, ROW_H), Sense::click());
                            let hover = ui
                                .ctx()
                                .animate_bool(resp.id.with("h"), resp.hovered());

                            if selected {
                                ui.painter().rect_filled(
                                    rect,
                                    CornerRadius::same(10),
                                    p.accent_deep.gamma_multiply(0.28),
                                );
                                let bar = egui::Rect::from_min_size(
                                    rect.left_top() + vec2(0.0, 11.0),
                                    vec2(3.0, ROW_H - 22.0),
                                );
                                ui.painter()
                                    .rect_filled(bar, CornerRadius::same(2), p.accent);
                            } else if hover > 0.01 {
                                ui.painter().rect_filled(
                                    rect,
                                    CornerRadius::same(10),
                                    p.surface_hover.gamma_multiply(0.55 * hover),
                                );
                            }

                            // Presence dot.
                            let dot_center = rect.left_center() + vec2(18.0, 0.0);
                            ui.painter()
                                .circle_filled(dot_center, DOT, friend_dot_color(p, f));

                            // Reserve right side for unread badge if present.
                            let mut right_reserve = 12.0;
                            if unread > 0 {
                                let badge = if unread > 99 {
                                    "99+".to_owned()
                                } else {
                                    unread.to_string()
                                };
                                let font = FontId::proportional(11.0);
                                let galley =
                                    ui.painter().layout_no_wrap(badge, font, p.on_accent);
                                let bw = (galley.size().x + 12.0).max(20.0);
                                let bh = 18.0;
                                let pill_rect = egui::Rect::from_center_size(
                                    rect.right_center() - vec2(10.0 + bw * 0.5, 0.0),
                                    vec2(bw, bh),
                                );
                                ui.painter().rect_filled(
                                    pill_rect,
                                    CornerRadius::same(9),
                                    p.accent,
                                );
                                ui.painter().galley(
                                    pill_rect.center() - galley.size() * 0.5,
                                    galley,
                                    p.on_accent,
                                );
                                right_reserve = bw + 20.0;
                            }

                            let text_left = rect.left() + 34.0;
                            let text_max_w = (rect.right() - right_reserve - text_left).max(40.0);
                            let name_font = FontId::proportional(14.5);
                            let name_color = if selected {
                                p.accent
                            } else {
                                lerp_color(p.text, p.accent, 0.0)
                            };
                            let display_name = truncate_text(ui, &f.name, &name_font, text_max_w);
                            ui.painter().text(
                                egui::pos2(text_left, rect.center().y - 9.0),
                                Align2::LEFT_CENTER,
                                display_name,
                                name_font,
                                name_color,
                            );

                            let sub_font = FontId::proportional(11.5);
                            let status = friend_status_text(f);
                            let display_status = truncate_text(ui, &status, &sub_font, text_max_w);
                            ui.painter().text(
                                egui::pos2(text_left, rect.center().y + 10.0),
                                Align2::LEFT_CENTER,
                                display_status,
                                sub_font,
                                p.muted,
                            );

                            if resp.on_hover_cursor(CursorIcon::PointingHand).clicked()
                                && !selected
                            {
                                select = Some((f.id.clone(), f.name.clone()));
                            }
                            ui.add_space(2.0);
                        }
                    });
            });

        if let Some((id, name)) = select {
            self.open_chat(id, name);
        }
    }

    fn chat_conversation_pane(&mut self, ui: &mut egui::Ui, friends: &[Friend]) {
        let p = self.palette();
        let Some((friend, name)) = self.chat.open.clone() else {
            ui.centered_and_justified(|ui| {
                ui.vertical_centered(|ui| {
                    let (icon_rect, _) = ui.allocate_exact_size(vec2(34.0, 34.0), Sense::hover());
                    icons::draw(
                        ui.painter(),
                        Icon::Chat,
                        icon_rect,
                        p.muted.gamma_multiply(0.7),
                    );
                    ui.add_space(10.0);
                    if friends.is_empty() {
                        ui.label(
                            RichText::new(t!("social.no_friends_yet_add_someone_by_their_friend"))
                                .color(p.muted),
                        );
                        ui.add_space(10.0);
                        if widgets::button(
                            ui,
                            p,
                            Some(Icon::Friends),
                            t!("social.open_friends"),
                            true,
                        )
                        .clicked()
                        {
                            let now = ui.input(|i| i.time);
                            self.set_tab(Tab::Together, now);
                        }
                    } else {
                        ui.label(
                            RichText::new(t!("social.select_a_friend_to_chat"))
                                .size(15.0)
                                .color(p.muted),
                        );
                    }
                });
            });
            return;
        };

        let active_friend = friends.iter().find(|f| f.id == friend);
        let pane_rect = ui.max_rect();

        // Top conversation header.
        egui::Frame::new()
            .inner_margin(egui::Margin::symmetric(16, 12))
            .show(ui, |ui| {
                ui.set_width(ui.available_width());
                ui.horizontal(|ui| {
                    if let Some(f) = active_friend {
                        let (rect, _) =
                            ui.allocate_exact_size(vec2(DOT * 2.0, DOT * 2.0), Sense::hover());
                        ui.painter()
                            .circle_filled(rect.center(), DOT, friend_dot_color(p, f));
                    }
                    ui.label(RichText::new(&name).size(16.0).strong().color(p.text));
                    if active_friend.is_some_and(|f| f.verified) {
                        let (rect, resp) =
                            ui.allocate_exact_size(vec2(13.0, 13.0), Sense::hover());
                        icons::draw(ui.painter(), Icon::Check, rect, p.accent);
                        resp.on_hover_text(t!("social.has_a_microsoft_account"));
                    }
                    if let Some(f) = active_friend {
                        ui.add_space(4.0);
                        ui.label(RichText::new(friend_status_text(f)).small().color(p.muted));
                    }
                });
            });

        let header_div_y = ui.cursor().top();
        ui.painter().hline(
            pane_rect.x_range(),
            header_div_y,
            egui::Stroke::new(1.0, p.card_stroke),
        );
        ui.add_space(1.0);

        // Reserve space at the bottom for the composer (plus screenshot picker if open).
        let picker_extra = if self.chat.picking { PICKER_H + 54.0 } else { 0.0 };
        let composer_h = 62.0 + picker_extra;
        let messages_h = (ui.available_height() - composer_h).max(100.0);
        let bubble_max = (ui.available_width() * 0.68).clamp(220.0, 560.0);

        let mut want: Vec<String> = Vec::new();
        let mut view: Option<String> = None;

        egui::ScrollArea::vertical()
            .max_height(messages_h)
            .min_scrolled_height(messages_h)
            .stick_to_bottom(true)
            .auto_shrink([false, false])
            .id_salt(("chat_scroll", &friend))
            .show(ui, |ui| {
                egui::Frame::new()
                    .inner_margin(egui::Margin::symmetric(16, 12))
                    .show(ui, |ui| {
                        ui.set_width(ui.available_width());
                        if self.chat.loading.is_some() {
                            self.arctic_access_notice(ui, Access::Loading, t!("common.loading"));
                        } else if let Some(error) = self.chat.load_error.clone() {
                            if self.arctic_access_notice(ui, Access::Failed, &error) {
                                self.open_chat(friend.clone(), name.clone());
                            }
                        } else if self.chat.messages.is_empty() {
                            ui.add_space(24.0);
                            ui.vertical_centered(|ui| {
                                ui.label(
                                    RichText::new(t!("social.no_messages_yet_say_hi"))
                                        .color(p.muted),
                                );
                            });
                        }
                        let today = chrono::Local::now().date_naive();
                        let mut last_day: Option<chrono::NaiveDate> = None;
                        for m in &self.chat.messages {
                            let dt = message_local_time(m.sent);
                            if let Some(dt) = dt {
                                let day = dt.date_naive();
                                if last_day != Some(day) {
                                    last_day = Some(day);
                                    ui.add_space(6.0);
                                    let label = format_date_divider(day, today);
                                    let (div_rect, _) = ui.allocate_exact_size(
                                        vec2(ui.available_width(), 20.0),
                                        Sense::hover(),
                                    );
                                    let font = FontId::proportional(11.0);
                                    let galley = ui.painter().layout_no_wrap(
                                        label,
                                        font,
                                        p.muted.gamma_multiply(0.85),
                                    );
                                    let text_w = galley.size().x;
                                    let cy = div_rect.center().y;
                                    let cx = div_rect.center().x;
                                    let pad = 10.0;
                                    let line_stroke =
                                        egui::Stroke::new(1.0, p.card_stroke.gamma_multiply(0.7));
                                    if cx - text_w * 0.5 - pad > div_rect.left() {
                                        ui.painter().hline(
                                            div_rect.left()..=(cx - text_w * 0.5 - pad),
                                            cy,
                                            line_stroke,
                                        );
                                    }
                                    if cx + text_w * 0.5 + pad < div_rect.right() {
                                        ui.painter().hline(
                                            (cx + text_w * 0.5 + pad)..=div_rect.right(),
                                            cy,
                                            line_stroke,
                                        );
                                    }
                                    ui.painter().galley(
                                        egui::pos2(
                                            cx - text_w * 0.5,
                                            cy - galley.size().y * 0.5,
                                        ),
                                        galley,
                                        p.muted,
                                    );
                                    ui.add_space(6.0);
                                }
                            }
                            let mine = m.from != friend;
                            let layout = if mine {
                                Layout::right_to_left(Align::Min)
                            } else {
                                Layout::left_to_right(Align::Min)
                            };
                            ui.with_layout(layout, |ui| {
                                let fill = if mine {
                                    p.accent.gamma_multiply(0.24)
                                } else {
                                    p.surface_hover
                                };
                                egui::Frame::new()
                                    .fill(fill)
                                    .corner_radius(12)
                                    .inner_margin(vec2(12.0, 8.0))
                                    .show(ui, |ui| {
                                        ui.set_max_width(bubble_max);
                                        if let Some(image) = &m.image {
                                            want.push(image.clone());
                                            picture(
                                                ui,
                                                p,
                                                self.chat.pictures.get(image),
                                                image,
                                                &mut view,
                                            );
                                        }
                                        if !m.text.is_empty() {
                                            ui.add(
                                                egui::Label::new(
                                                    RichText::new(&m.text).color(p.text),
                                                )
                                                .wrap(),
                                            );
                                        }
                                        if let Some(dt) = dt {
                                            let ts = dt.format("%H:%M").to_string();
                                            ui.label(
                                                RichText::new(ts)
                                                    .size(10.0)
                                                    .color(p.muted.gamma_multiply(0.8)),
                                            );
                                        }
                                    });
                            });
                            ui.add_space(5.0);
                        }
                    });
            });

        if !want.is_empty() {
            self.chat.pictures_seen = Some(std::time::Instant::now());
        }
        self.load_pictures(want);
        if view.is_some() {
            self.chat.viewing = view;
        }

        // Bottom composer pinned to the bottom of the right pane.
        let comp_div_y = ui.cursor().top();
        ui.painter().hline(
            pane_rect.x_range(),
            comp_div_y,
            egui::Stroke::new(1.0, p.card_stroke),
        );
        egui::Frame::new()
            .inner_margin(egui::Margin::symmetric(14, 10))
            .show(ui, |ui| {
                if self.chat.picking {
                    self.screenshot_picker(ui, &friend);
                }
                crate::widgets::row(ui, |ui| {
                    if widgets::icon_button(ui, p, Icon::Image, t!("social.send_a_screenshot"))
                        .clicked()
                    {
                        self.chat.picking = !self.chat.picking;
                    }
                    let field = ui.add(
                        widgets::text_field(&mut self.chat.draft)
                            .hint_text(tf!("social.message", name = name))
                            .char_limit(500)
                            .desired_width((ui.available_width() - 92.0).max(120.0)),
                    );
                    let paste_combo = ui.input(|i| i.modifiers.command && i.key_pressed(egui::Key::V));
                    if paste_combo
                        && !self.chat.sending.contains_key(&friend)
                        && let Some(path) = save_clipboard_image()
                    {
                        self.chat_send_screenshot(friend.clone(), path);
                    }
                    let enter = field.lost_focus() && ui.input(|i| i.key_pressed(egui::Key::Enter));
                    let ready = !self.chat.draft.trim().is_empty()
                        && !self.chat.sending.contains_key(&friend);
                    let send = ui
                        .add_enabled_ui(ready, |ui| {
                            widgets::button(ui, p, None, t!("social.send"), true)
                        })
                        .inner
                        .clicked();
                    if (send || enter) && ready {
                        if let Some(account) = self.accounts.active().cloned() {
                            let text = std::mem::take(&mut self.chat.draft).trim().to_owned();
                            let request = Request::start();
                            self.chat.sending.insert(friend.clone(), request);
                            self.tasks.chat_send(account, friend.clone(), request, text);
                        }
                        field.request_focus();
                    }
                });
            });
    }

    /// Fetch screenshots shown in the chat that aren't loaded yet.
    fn load_pictures(&mut self, ids: Vec<String>) {
        let Some(account) = self.accounts.active().cloned() else {
            return;
        };
        for id in ids {
            if !self.chat.pictures.contains_key(&id) {
                self.chat.pictures.insert(id.clone(), Picture::Loading);
                self.tasks.chat_image(account.clone(), id);
            }
        }
    }

    /// Pick a recent screenshot or any image file from disk to send (Ctrl+V also pastes images).
    fn screenshot_picker(&mut self, ui: &mut egui::Ui, friend: &str) {
        let p = self.palette();
        let mut chosen: Option<std::path::PathBuf> = None;
        ui.horizontal(|ui| {
            if widgets::button(ui, p, Some(Icon::Folder), t!("social.choose_image"), false)
                .clicked()
            {
                chosen = rfd::FileDialog::new()
                    .add_filter("Images", &["png", "jpg", "jpeg", "webp"])
                    .pick_file();
            }
            ui.label(
                RichText::new(t!("social.paste_image_hint"))
                    .small()
                    .color(p.muted),
            );
        });
        ui.add_space(4.0);
        if let Some(shots) = self.recent_shots(PICKER_COUNT) {
            if !shots.is_empty() {
                egui::ScrollArea::horizontal()
                    .id_salt("chat_picker")
                    .show(ui, |ui| {
                        ui.horizontal(|ui| {
                            for shot in &shots {
                                let r = self.shot_thumb(ui, shot, vec2(PICKER_W, PICKER_H));
                                if r.on_hover_text(t!("social.send_this")).clicked() {
                                    chosen = Some(shot.path.clone());
                                }
                            }
                        });
                    });
                ui.add_space(4.0);
            }
        }
        if let Some(path) = chosen
            && self.chat_send_screenshot(friend.to_owned(), path)
        {
            self.chat.picking = false;
        }
    }

    pub(super) fn chat_send_screenshot(
        &mut self,
        friend: String,
        path: std::path::PathBuf,
    ) -> bool {
        let Some(account) = self.accounts.active().filter(|a| a.on_arctic()).cloned() else {
            return false;
        };
        self.chat.set_owner(self.tasks.player_session(&account));
        if self.chat.sending.contains_key(&friend) {
            return false;
        }
        let request = Request::start();
        self.chat.sending.insert(friend.clone(), request);
        self.tasks.chat_send_image(account, friend, request, path);
        true
    }

    /// A chat screenshot shown large.
    pub(crate) fn chat_viewer(&mut self, ctx: &egui::Context) {
        let Some(id) = self.chat.viewing.clone() else {
            return;
        };
        let Some(Picture::Ready(texture, size)) = self.chat.pictures.get(&id).cloned() else {
            self.chat.viewing = None;
            return;
        };
        let p = self.palette();
        let modal = egui::Modal::new(egui::Id::new("chat_viewer"))
            .frame(super::instances::dialog_frame(p))
            .show(ctx, |ui| {
                let max = ctx.content_rect().size() * 0.8;
                let fit = (max.x / size.x).min(max.y / size.y).min(1.0);
                ui.add(
                    egui::Image::new(egui::load::SizedTexture::new(texture.id(), size * fit))
                        .corner_radius(8),
                );
            });
        if modal.should_close() {
            self.chat.viewing = None;
        }
    }

    pub(crate) fn on_chat_image(
        &mut self,
        ctx: &egui::Context,
        id: String,
        result: Outcome<Vec<u8>>,
    ) {
        let picture = match result.ok().and_then(|png| decode_limited(&png)) {
            Some(decoded) => {
                let rgba = decoded.to_rgba8();
                let size = [rgba.width() as usize, rgba.height() as usize];
                let color = egui::ColorImage::from_rgba_unmultiplied(size, rgba.as_raw());
                let texture =
                    ctx.load_texture(format!("chat/{id}"), color, egui::TextureOptions::LINEAR);
                Picture::Ready(texture, vec2(size[0] as f32, size[1] as f32))
            }
            None => Picture::Failed,
        };
        self.chat.pictures.insert(id, picture);
    }

    pub(crate) fn on_chat_history(
        &mut self,
        friend: String,
        request: Request,
        result: Outcome<Vec<Message>>,
    ) {
        if self.chat.account != self.active_player_session()
            || self.chat.loading != Some(request)
            || self.chat.open.as_ref().map(|(id, _)| id) != Some(&friend)
        {
            return;
        }
        self.chat.loading = None;
        match result {
            Ok(list) => {
                if let Some(last) = list.last() {
                    self.chat.last_id = Some(self.chat.last_id.map_or(last.id, |l| l.max(last.id)));
                }
                self.chat.messages = list;
            }
            Err(_) => self.chat.load_error = Some(t!("social.couldnt_load_the_chat").to_owned()),
        }
    }

    pub(crate) fn on_chat_sent(
        &mut self,
        owner: PlayerSession,
        friend: String,
        request: Request,
        result: Outcome<Message>,
    ) {
        if self.chat.account.as_ref() != Some(&owner)
            || self.active_player_session().as_ref() != Some(&owner)
            || self.chat.sending.get(&friend) != Some(&request)
        {
            return;
        }
        self.chat.sending.remove(&friend);
        match result {
            Ok(m) => {
                if self.chat.open.as_ref().is_some_and(|(id, _)| *id == friend)
                    && m.to == friend
                    && !self.chat.messages.iter().any(|message| message.id == m.id)
                {
                    self.chat.messages.push(m);
                }
            }
            Err(e) => self
                .toasts
                .push(Kind::Error, t!("social.message_not_sent"), e),
        }
    }

    pub(crate) fn on_chat_new(
        &mut self,
        owner: PlayerSession,
        after: i64,
        result: Outcome<Vec<Message>>,
    ) {
        if self.chat.account.as_ref() != Some(&owner)
            || self.active_player_session().as_ref() != Some(&owner)
        {
            return;
        }
        self.chat.polling = false;
        let Ok(list) = result else {
            return;
        };
        // The first poll only learns where "new" starts.
        if after < 0 {
            let newest = list.iter().map(|m| m.id).max().unwrap_or(0);
            self.chat.last_id = Some(self.chat.last_id.unwrap_or(0).max(newest));
            return;
        }
        for m in list {
            self.chat.last_id = Some(self.chat.last_id.map_or(m.id, |l| l.max(m.id)));
            let open_here = self.chat.open.as_ref().is_some_and(|(id, _)| *id == m.from);
            let viewing_now = self.tab == Tab::Chat && open_here;
            if open_here && !self.chat.messages.iter().any(|x| x.id == m.id) {
                self.chat.messages.push(m.clone());
            }
            if !viewing_now {
                self.chat.note_incoming_unread(&m.from);
                let name = self
                    .friend_name(&m.from)
                    .unwrap_or_else(|| t!("social.a_friend").into());
                self.toasts.push_with_action(
                    Kind::Info,
                    name.clone(),
                    m.text.clone(),
                    Some(ToastAction::OpenChat {
                        friend: m.from,
                        name,
                    }),
                );
            }
        }
    }

    fn friend_name(&self, profile: &str) -> Option<String> {
        self.friends_overview().and_then(|o| {
            o.friends
                .iter()
                .find(|f| f.id == profile)
                .map(|f| f.name.clone())
        })
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn unread_tracking_bumps_and_clears_cleanly() {
        let mut chat = ChatUi::default();
        assert_eq!(chat.effective_unread("alice", 2), 2);

        chat.note_incoming_unread("alice");
        assert_eq!(chat.effective_unread("alice", 2), 3);

        chat.mark_read("alice");
        assert_eq!(chat.effective_unread("alice", 2), 0);

        chat.note_incoming_unread("alice");
        assert_eq!(chat.effective_unread("alice", 2), 1);
    }
}
