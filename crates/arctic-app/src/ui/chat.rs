//! Chat with friends in the launcher: one conversation open at a time
//! under the friend list, new messages polled every few seconds (and shown
//! as toasts when that chat isn't open).

use std::collections::HashMap;

use arctic_core::friends::Message;
use eframe::egui::{self, Align, Layout, RichText, vec2};

use crate::app::ArcticApp;
use crate::tasks::Outcome;
use crate::theme;
use crate::toasts::{Kind, ToastAction};
use crate::ui::arctic_access::{Access, PlayerSession, Request};
use crate::widgets;
use crate::{t, tf};
/// Seconds between checks for new messages: on the Friends page, and elsewhere.
const POLL_OPEN: f64 = 4.0;
const POLL_AWAY: f64 = 20.0;
const HEIGHT: f32 = 260.0;
const BUBBLE_MAX: f32 = 360.0;
const IMAGE_W: f32 = 240.0;
const IMAGE_H: f32 = 135.0;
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
            if r.on_hover_cursor(egui::CursorIcon::PointingHand).clicked() {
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

#[derive(Default)]
pub struct ChatUi {
    /// (friend profile id, name) of the open conversation.
    open: Option<(String, String)>,
    messages: Vec<Message>,
    loading: Option<Request>,
    load_error: Option<String>,
    draft: String,
    sending: HashMap<String, Request>,
    /// Newest message id seen; `None` until the first poll (which only
    /// sets it, so old messages don't pop up as new).
    last_id: Option<i64>,
    polling: bool,
    polled_at: Option<f64>,
    /// Account the chat state is for.
    account: Option<PlayerSession>,
    /// Screenshots in the conversation, by attachment id.
    pictures: std::collections::HashMap<String, Picture>,
    /// When a conversation last drew its screenshots (they go from the GPU a while after).
    pictures_seen: Option<std::time::Instant>,
    /// The screenshot picker is open.
    picking: bool,
    /// A screenshot shown large (image URI).
    viewing: Option<String>,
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

    pub(crate) fn open_chat(&mut self, friend: String, name: String) {
        let Some(account) = self.accounts.active().filter(|a| a.on_arctic()).cloned() else {
            return;
        };
        self.chat.set_owner(self.tasks.player_session(&account));
        self.chat.open = Some((friend.clone(), name));
        self.chat.messages.clear();
        self.chat.load_error = None;
        let request = Request::start();
        self.chat.loading = Some(request);
        self.tasks.chat_open(account, friend, request);
    }

    /// The open conversation, if any.
    pub(crate) fn chat_panel(&mut self, ui: &mut egui::Ui) {
        if self.chat.account.is_none() || self.chat.account != self.active_player_session() {
            return;
        }
        let Some((friend, name)) = self.chat.open.clone() else {
            return;
        };
        let p = self.palette();
        ui.add_space(12.0);
        theme::card(p).show(ui, |ui| {
            ui.set_width(ui.available_width());
            ui.horizontal(|ui| {
                ui.label(
                    RichText::new(tf!("social.chat_with", name = name))
                        .size(16.0)
                        .strong()
                        .color(p.text),
                );
                ui.with_layout(Layout::right_to_left(Align::Center), |ui| {
                    if widgets::icon_button(
                        ui,
                        p,
                        crate::art::icons::Icon::Close,
                        t!("social.close_chat"),
                    )
                    .clicked()
                    {
                        self.chat.open = None;
                    }
                });
            });
            ui.add_space(6.0);
            let mut want: Vec<String> = Vec::new();
            let mut view: Option<String> = None;
            egui::ScrollArea::vertical()
                .max_height(HEIGHT)
                .min_scrolled_height(HEIGHT)
                .stick_to_bottom(true)
                .auto_shrink([false, false])
                .id_salt("chat_scroll")
                .show(ui, |ui| {
                    if self.chat.loading.is_some() {
                        self.arctic_access_notice(ui, Access::Loading, t!("common.loading"));
                    } else if let Some(error) = self.chat.load_error.clone() {
                        if self.arctic_access_notice(ui, Access::Failed, &error) {
                            self.open_chat(friend.clone(), name.clone());
                        }
                    } else if self.chat.messages.is_empty() {
                        ui.label(RichText::new(t!("social.no_messages_yet_say_hi")).color(p.muted));
                    }
                    for m in &self.chat.messages {
                        let mine = m.from != friend;
                        let layout = if mine {
                            Layout::right_to_left(Align::Min)
                        } else {
                            Layout::left_to_right(Align::Min)
                        };
                        ui.with_layout(layout, |ui| {
                            let fill = if mine {
                                p.accent.gamma_multiply(0.25)
                            } else {
                                p.surface_hover
                            };
                            egui::Frame::new()
                                .fill(fill)
                                .corner_radius(10)
                                .inner_margin(vec2(10.0, 6.0))
                                .show(ui, |ui| {
                                    ui.set_max_width(BUBBLE_MAX);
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
                                            egui::Label::new(RichText::new(&m.text).color(p.text))
                                                .wrap(),
                                        );
                                    }
                                });
                        });
                        ui.add_space(4.0);
                    }
                });
            if !want.is_empty() {
                self.chat.pictures_seen = Some(std::time::Instant::now());
            }
            self.load_pictures(want);
            if view.is_some() {
                self.chat.viewing = view;
            }
            ui.add_space(6.0);
            if self.chat.picking {
                self.screenshot_picker(ui, &friend);
            }
            crate::widgets::row(ui, |ui| {
                if widgets::icon_button(
                    ui,
                    p,
                    crate::art::icons::Icon::Image,
                    t!("social.send_a_screenshot"),
                )
                .clicked()
                {
                    self.chat.picking = !self.chat.picking;
                }
                let field = ui.add(
                    widgets::text_field(&mut self.chat.draft)
                        .hint_text(tf!("social.message", name = name))
                        .char_limit(500)
                        .desired_width(ui.available_width() - 90.0),
                );
                let enter = field.lost_focus() && ui.input(|i| i.key_pressed(egui::Key::Enter));
                let ready =
                    !self.chat.draft.trim().is_empty() && !self.chat.sending.contains_key(&friend);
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

    /// The newest screenshots; pick one to send it.
    fn screenshot_picker(&mut self, ui: &mut egui::Ui, friend: &str) {
        let p = self.palette();
        let Some(shots) = self.recent_shots(PICKER_COUNT) else {
            ui.spinner();
            return;
        };
        if shots.is_empty() {
            ui.label(
                RichText::new(t!("social.no_screenshots_yet_f2_in_game"))
                    .small()
                    .color(p.muted),
            );
            return;
        }
        let mut chosen = None;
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
            if open_here {
                if !self.chat.messages.iter().any(|x| x.id == m.id) {
                    self.chat.messages.push(m);
                }
            } else {
                let name = self
                    .friend_name(&m.from)
                    .unwrap_or_else(|| t!("social.a_friend").into());
                self.toasts.push_with_action(
                    Kind::Info,
                    name,
                    m.text.clone(),
                    Some(ToastAction::OpenFriends),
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
