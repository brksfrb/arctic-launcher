//! The community skin gallery inside the Cosmetics tab: browse, wear with a
//! click (it's added to your library too), add or report from the
//! right-click menu; and share your own skins.

use std::collections::HashMap;

use arctic_core::cosmetics::{GalleryItem, GallerySort};
use eframe::egui::{self, RichText, vec2};

use crate::app::ArcticApp;
use crate::gallery_tasks::{GalleryResult, ShareFail};
use crate::tasks::Event;
use crate::toasts::Kind;
use crate::widgets;
use crate::{t, tf, tn};

use super::cards::card_menu;
use super::review::{Phase, ReviewWatch};
const SEARCH_DELAY: f64 = 0.35;
const COLLECTIONS: [(&str, &str); 9] = [
    ("", "skins.collection.all"),
    ("adventure", "skins.collection.adventure"),
    ("fantasy", "skins.collection.fantasy"),
    ("gamer", "skins.collection.gamer"),
    ("animals", "skins.collection.animals"),
    ("pvp", "skins.collection.pvp"),
    ("casual", "skins.collection.casual"),
    ("minecraft", "skins.collection.minecraft"),
    ("community", "skins.collection.community"),
];

#[derive(Default)]
pub struct GalleryUi {
    pub query: String,
    pub sort: GallerySort,
    pub category: &'static str,
    request: u64,
    pub loading: bool,
    pub page: Option<Result<Vec<GalleryItem>, String>>,
    /// How many skins match in all (more pages in as you scroll).
    pub total: i64,
    /// Texture hash → PNG for the listed skins.
    pub pngs: HashMap<String, Vec<u8>>,
    typed_at: Option<f64>,
    pub busy: bool,
    wear_request: Option<(uuid::Uuid, String)>,
    /// A library skin about to be shared, and the name typed for it (asked first: no random file names).
    naming: Option<(arctic_core::skins::SkinEntry, String)>,
    /// The share is on its way to the server (the dialog stays open for its answer).
    sharing: bool,
    /// The server's answer to the typed name, shown under the field until it is edited.
    name_error: Option<String>,
    /// The skin just shared and where its review stands.
    pub(super) review: Option<ReviewWatch>,
    /// The frame's time in seconds (events have no `Context`).
    now: f64,
}

/// The message under the name field for a 400 from the server: the two name codes get our own
/// (translated) text, matched on `code` first and then on the server's English text; any other
/// format error is shown as the server worded it.
pub(super) fn name_refusal_text(code: &str, message: &str) -> String {
    let message_key = message.trim().to_ascii_lowercase();
    let by_text = |text: &str| code.is_empty() && message_key == text;
    if code == "name_not_allowed" || by_text("name not allowed") {
        t!("skins.that_name_is_not_allowed_pick_another").into()
    } else if code == "name_already_used" || by_text("name already used") {
        t!("skins.that_name_is_already_used_pick_another").into()
    } else if !message.trim().is_empty() {
        message.trim().to_owned()
    } else {
        code.to_owned()
    }
}

impl GalleryUi {
    /// Open "Name your skin" for a library skin. The field always starts empty: the name is the
    /// player's own, never the library name or the file's.
    pub(super) fn begin_naming(&mut self, entry: &arctic_core::skins::SkinEntry) {
        self.naming = Some((entry.clone(), String::new()));
        self.sharing = false;
        self.name_error = None;
    }

    /// The typed name so far, when the dialog is open.
    #[cfg(test)]
    pub(super) fn naming_text(&self) -> Option<&str> {
        self.naming.as_ref().map(|(_, text)| text.as_str())
    }

    /// Whether Share can be pressed with this name.
    pub(super) fn can_share(&self, text: &str) -> bool {
        !self.sharing && arctic_core::skins::name_problem(text).is_none()
    }

    /// The server answered the share. Returns true when the dialog closed.
    pub(super) fn shared(&mut self, result: Result<(String, String), ShareFail>) -> Option<String> {
        self.busy = false;
        self.sharing = false;
        match result {
            Ok((id, name)) => {
                self.naming = None;
                self.name_error = None;
                self.review = Some(ReviewWatch::new(id, name, self.now));
                None
            }
            Err(ShareFail::Refused { code, message }) if self.naming.is_some() => {
                self.name_error = Some(name_refusal_text(&code, &message));
                None
            }
            Err(ShareFail::Refused { code, message }) => Some(name_refusal_text(&code, &message)),
            Err(ShareFail::Other(e)) => {
                self.naming = None;
                Some(e)
            }
        }
    }

    pub(super) fn wear_pending(&self) -> bool {
        self.wear_request.is_some()
    }

    pub(super) fn cancel_wear(&mut self) {
        if self.wear_request.take().is_some() {
            self.busy = false;
        }
    }

    /// Let go of the downloaded skins: the next visit lists them again.
    pub fn release(&mut self) {
        self.pngs = HashMap::new();
        self.page = None;
        self.total = 0;
        self.loading = false;
        // An answer still on its way is for the old request.
        self.request += 1;
    }
}

impl ArcticApp {
    /// The search box and sort, which stay put while the skins scroll.
    pub(super) fn gallery_header(&mut self, ui: &mut egui::Ui) {
        if self.skins.gallery.page.is_none() && !self.skins.gallery.loading {
            self.run_gallery_search();
        }
        let mut search = false;
        ui.horizontal(|ui| {
            let field = ui.add(
                widgets::text_field(&mut self.skins.gallery.query)
                    .hint_text(t!("skins.search_skins_or_creators"))
                    .desired_width(240.0),
            );
            let now = ui.input(|i| i.time);
            if field.changed() {
                self.skins.gallery.typed_at = Some(now);
            }
            if let Some(at) = self.skins.gallery.typed_at {
                if now - at >= SEARCH_DELAY {
                    search = true;
                } else {
                    ui.ctx()
                        .request_repaint_after(std::time::Duration::from_secs_f64(
                            SEARCH_DELAY - (now - at),
                        ));
                }
            }
            let before = self.skins.gallery.sort;
            ui.selectable_value(
                &mut self.skins.gallery.sort,
                GallerySort::Popular,
                t!("skins.popular"),
            );
            ui.selectable_value(
                &mut self.skins.gallery.sort,
                GallerySort::New,
                t!("skins.new"),
            );
            search |= self.skins.gallery.sort != before;
            if self.skins.gallery.loading {
                ui.spinner();
            }
        });
        ui.horizontal_wrapped(|ui| {
            ui.spacing_mut().item_spacing.x = 6.0;
            for (key, label) in COLLECTIONS {
                if ui
                    .selectable_label(self.skins.gallery.category == key, t!(label))
                    .clicked()
                    && self.skins.gallery.category != key
                {
                    self.skins.gallery.category = key;
                    search = true;
                }
            }
        });
        if search {
            self.skins.gallery.typed_at = None;
            self.run_gallery_search();
        }
        ui.add_space(8.0);
    }

    /// The skins themselves (the part that scrolls).
    pub(super) fn gallery_body(&mut self, ui: &mut egui::Ui) {
        let p = self.palette();
        let items = match &self.skins.gallery.page {
            None => return,
            Some(Err(e)) => {
                ui.label(RichText::new(e).color(p.muted));
                return;
            }
            Some(Ok(items)) if items.is_empty() => {
                ui.label(
                    RichText::new(t!("skins.no_skins_match_this_collection_and_search"))
                        .color(p.muted),
                );
                return;
            }
            Some(Ok(items)) => items.clone(),
        };
        let can_wear = self.arctic_state().is_some()
            && (!self.skins.gallery.busy || self.skins.gallery.wear_pending());
        let trying = match &self.skins.trying.skin {
            Some(Some((key, _))) => Some(key.clone()),
            _ => None,
        };
        let mut wear: Option<GalleryItem> = None;
        let mut blocked = false;
        ui.horizontal_wrapped(|ui| {
            ui.spacing_mut().item_spacing = vec2(10.0, 10.0);
            for item in &items {
                let key = format!("gal:{}", item.texture);
                let worn = trying.as_deref() == Some(key.as_str());
                let tile = self
                    .skin_tile(ui, &key, &item.name, Some(item.variant()), worn)
                    .on_hover_text(tn!(
                        "skins.by_author_used",
                        item.downloads,
                        author = item.author
                    ));
                if tile.clicked() && !worn {
                    if can_wear {
                        wear = Some(item.clone());
                    } else if !self.skins.gallery.busy {
                        blocked = true;
                    }
                }
                card_menu(ui, p, &tile, |ui| self.gallery_menu(ui, item, &key));
            }
        });
        // More skins come in as the end scrolls into view.
        if (items.len() as i64) < self.skins.gallery.total {
            let (end, _) =
                ui.allocate_exact_size(vec2(ui.available_width(), 34.0), egui::Sense::hover());
            if ui.is_rect_visible(end) {
                ui.put(end, egui::Spinner::new());
                self.load_more_gallery();
            }
        }
        ui.add_space(6.0);
        ui.label(
            RichText::new(tf!(
                "skins.skins_click_one_to_wear_it_its_saved_to_your",
                value = self.skins.gallery.total.max(items.len() as i64)
            ))
            .small()
            .color(p.muted),
        );
        if let Some(item) = wear
            && let Some(account) = self.accounts.active()
        {
            // Shown at once; worn for real once it's in the library.
            let key = format!("gal:{}", item.texture);
            self.skins.trying.skin = Some(Some((key, item.variant())));
            self.skins.gallery.busy = true;
            let request = uuid::Uuid::new_v4();
            self.skins.gallery.wear_request = Some((request, account.id.clone()));
            self.tasks.gallery_take(item, Some(request));
        }
        if blocked {
            self.explain_wear_blocked();
        }
    }

    fn run_gallery_search(&mut self) {
        let g = &mut self.skins.gallery;
        g.request += 1;
        g.loading = true;
        g.page = None;
        g.total = 0;
        self.tasks.gallery_search(
            g.request,
            g.sort,
            g.query.trim().to_owned(),
            g.category.to_owned(),
            0,
        );
    }

    /// The next page of the same search.
    fn load_more_gallery(&mut self) {
        let g = &mut self.skins.gallery;
        let Some(Ok(items)) = &g.page else {
            return;
        };
        if g.loading {
            return;
        }
        let offset = items.len();
        g.request += 1;
        g.loading = true;
        self.tasks.gallery_search(
            g.request,
            g.sort,
            g.query.trim().to_owned(),
            g.category.to_owned(),
            offset,
        );
    }

    /// A gallery skin's right-click menu.
    fn gallery_menu(&mut self, ui: &mut egui::Ui, item: &GalleryItem, key: &str) {
        let busy = self.skins.gallery.busy;
        if ui
            .add_enabled(!busy, egui::Button::new(t!("skins.add_to_library")))
            .clicked()
        {
            self.skins.gallery.busy = true;
            self.tasks.gallery_take(item.clone(), None);
            ui.close();
        }
        self.skin_download_item(ui, key, &item.name);
        if let Some(account) = self.accounts.active().cloned()
            && ui.button(t!("skins.report_this_skin")).clicked()
        {
            self.tasks.gallery_report(account, item.id.clone());
            ui.close();
        }
    }

    /// "Share to gallery" for a library skin; true when clicked.
    pub(super) fn share_button(
        &mut self,
        ui: &mut egui::Ui,
        entry: &arctic_core::skins::SkinEntry,
    ) -> bool {
        if self.accounts.active().is_none() {
            return false;
        }
        let checking = self
            .skins
            .gallery
            .review
            .as_ref()
            .is_some_and(|r| r.phase == Phase::Checking);
        let enabled = self.arctic_state().is_some() && !self.skins.gallery.busy && !checking;
        let share = ui
            .add_enabled(enabled, egui::Button::new(t!("skins.share_to_gallery")))
            .on_hover_text(t!("skins.everyone_can_find_and_use_it_in_the_arctic"));
        if share.clicked() {
            // The name is asked for first, and always typed by the player.
            self.skins.gallery.begin_naming(entry);
            return true;
        }
        false
    }

    /// "Name your skin": the gallery shows what you type here, so it has to be a real name.
    pub(crate) fn gallery_name_dialog(&mut self, ctx: &egui::Context) {
        self.skins.gallery.now = ctx.input(|i| i.time);
        self.review_tick(ctx);
        let Some((entry, mut text)) = self.skins.gallery.naming.clone() else {
            return;
        };
        let Some(account) = self.accounts.active().cloned() else {
            self.skins.gallery.naming = None;
            return;
        };
        let p = self.palette();
        let problem = arctic_core::skins::name_problem(&text);
        let sharing = self.skins.gallery.sharing;
        let name_error = self.skins.gallery.name_error.clone();
        let mut share = false;
        let mut cancel = false;
        let mut edited = false;
        let modal = egui::Modal::new(egui::Id::new("gallery_name"))
            .frame(crate::ui::dialogs::dialog_frame(p))
            .show(ctx, |ui| {
                ui.set_width(380.0);
                ui.label(
                    RichText::new(t!("skins.name_your_skin"))
                        .size(20.0)
                        .strong(),
                );
                ui.label(
                    RichText::new(t!("skins.everyone_sees_this_name_in_the_gallery_pick"))
                        .color(p.muted),
                );
                ui.add_space(10.0);
                let field = ui.add_enabled(
                    !sharing,
                    widgets::text_field(&mut text)
                        .hint_text(t!("skins.skin_name"))
                        .char_limit(32)
                        .desired_width(f32::INFINITY),
                );
                if !sharing {
                    field.request_focus();
                }
                edited = field.changed();
                if let Some(why) = &name_error
                    && !edited
                {
                    ui.add_space(4.0);
                    ui.label(RichText::new(why).small().color(p.warn));
                } else if !text.trim().is_empty()
                    && let Some(why) = problem
                {
                    ui.add_space(4.0);
                    ui.label(RichText::new(why).small().color(p.warn));
                }
                ui.add_space(12.0);
                widgets::row(ui, |ui| {
                    if widgets::button(ui, p, None, t!("skins.cancel"), false).clicked() {
                        cancel = true;
                    }
                    let ok = problem.is_none() && !sharing;
                    let go = ui
                        .add_enabled_ui(ok, |ui| {
                            widgets::button(ui, p, None, t!("skins.share"), true)
                        })
                        .inner;
                    if go.clicked()
                        || (ok
                            && field.lost_focus()
                            && ui.input(|i| i.key_pressed(egui::Key::Enter)))
                    {
                        share = true;
                    }
                });
            });
        if (cancel || modal.should_close()) && !sharing {
            self.skins.gallery.naming = None;
            return;
        }
        if share && self.skins.gallery.can_share(&text) {
            match arctic_core::skins::Library::read_png(&self.skins_dir(), &entry.id) {
                Ok(png) => {
                    let g = &mut self.skins.gallery;
                    g.sharing = true;
                    g.busy = true;
                    g.name_error = None;
                    if let Some(open) = &mut g.naming {
                        open.1 = text.clone();
                    }
                    self.tasks
                        .gallery_share(account, png, entry.variant, text.trim().to_owned());
                }
                Err(e) => {
                    self.skins.gallery.naming = None;
                    self.toasts
                        .push(Kind::Error, t!("skins.gallery"), e.to_string());
                }
            }
            return;
        }
        if edited {
            self.skins.gallery.name_error = None;
        }
        if let Some(open) = &mut self.skins.gallery.naming {
            open.1 = text;
        }
    }

    /// Ask for the review state when it is time (whatever tab is open), and keep repainting for it.
    fn review_tick(&mut self, ctx: &egui::Context) {
        let now = self.skins.gallery.now;
        let account = self.accounts.active().cloned();
        let Some(watch) = &mut self.skins.gallery.review else {
            return;
        };
        if watch.phase == Phase::Checking {
            let Some(account) = account else {
                self.skins.gallery.review = None;
                return;
            };
            if watch.due(now) {
                let id = watch.id.clone();
                self.tasks.gallery_review(account, id);
            }
            let wake = self
                .skins
                .gallery
                .review
                .as_ref()
                .map_or(2.5, |w| w.wake_in(now));
            ctx.request_repaint_after(std::time::Duration::from_secs_f64(wake));
        }
    }

    /// The compact status card above the skins: checking, approved, rejected, or still in review.
    pub(super) fn review_banner(&mut self, ui: &mut egui::Ui) {
        let p = self.palette();
        let Some(watch) = self.skins.gallery.review.clone() else {
            return;
        };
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
                        Phase::Checking => (
                            t!("skins.checking_your_skin").to_owned(),
                            Some(t!("skins.this_usually_takes_about_a_minute")),
                            p.text,
                        ),
                        Phase::Approved => (
                            tf!(
                                "skins.name_was_approved_its_in_the_gallery_now",
                                name = watch.name
                            ),
                            None,
                            p.accent,
                        ),
                        Phase::Rejected => (
                            tf!(
                                "skins.name_was_not_approved_so_it_wont_show",
                                name = watch.name
                            ),
                            None,
                            p.error,
                        ),
                        Phase::StillInReview | Phase::Failed => (
                            t!("skins.still_in_review_it_will_show_in_the_gallery").to_owned(),
                            None,
                            p.text,
                        ),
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
        if dismiss {
            self.skins.gallery.review = None;
        }
    }

    pub(super) fn on_gallery_event(&mut self, event: Event) {
        let g = &mut self.skins.gallery;
        match event {
            Event::Gallery(request, result) if request == g.request => {
                g.loading = false;
                match result {
                    Ok(GalleryResult {
                        offset,
                        page,
                        textures,
                    }) => {
                        g.pngs.extend(textures);
                        g.total = page.total;
                        match &mut g.page {
                            // The next page of what is shown: it goes on the end.
                            Some(Ok(items)) if offset > 0 && offset == items.len() => {
                                items.extend(page.items);
                            }
                            _ => g.page = Some(Ok(page.items)),
                        }
                    }
                    Err(e) => g.page = Some(Err(e)),
                }
            }
            Event::GalleryTaken(request, result) => {
                let wear = if let Some(request) = request {
                    if !g
                        .wear_request
                        .as_ref()
                        .is_some_and(|(id, _)| *id == request)
                    {
                        return;
                    }
                    let current = g.wear_request.take();
                    self.skins.trying.skin = None;
                    self.accounts
                        .active()
                        .is_some_and(|account| current.is_some_and(|(_, id)| id == account.id))
                } else {
                    false
                };
                g.busy = false;
                match result {
                    Ok((name, png, variant)) => {
                        let entry = self.add_skin(&name, &png, Some(variant));
                        if wear && let Some(entry) = entry {
                            self.wear_skin_png(format!("lib:{}", entry.id), png, variant);
                        }
                    }
                    Err(e) => {
                        self.toasts
                            .push(Kind::Error, t!("skins.could_not_get_skin"), e);
                    }
                }
            }
            Event::GalleryShared(result) => {
                if let Some(e) = g.shared(result) {
                    self.toasts.push(Kind::Error, t!("skins.gallery"), e);
                }
            }
            Event::GalleryReview(id, result) => {
                let now = g.now;
                let Some(watch) = g.review.as_mut().filter(|w| w.id == id) else {
                    return;
                };
                let before = watch.phase;
                let failed = watch.answer(now, result);
                let phase = watch.phase;
                let name = watch.name.clone();
                if let Some(e) = failed {
                    g.review = None;
                    self.toasts.push(Kind::Error, t!("skins.gallery"), e);
                } else if before == Phase::Checking && phase == Phase::Approved {
                    // It is listed now.
                    g.page = None;
                }
                if before == Phase::Checking && self.tab != crate::app::Tab::Skins {
                    match phase {
                        Phase::Approved => self.toasts.push(
                            Kind::Success,
                            tf!(
                                "skins.name_was_approved_its_in_the_gallery_now",
                                name = name
                            ),
                            "",
                        ),
                        Phase::Rejected => self.toasts.push(
                            Kind::Error,
                            tf!("skins.name_was_not_approved_so_it_wont_show", name = name),
                            "",
                        ),
                        _ => {}
                    }
                }
            }
            Event::GalleryDone(result) => {
                g.busy = false;
                match result {
                    Ok(message) => {
                        self.toasts.push(Kind::Success, message, "");
                        g.page = None;
                    }
                    Err(e) => self.toasts.push(Kind::Error, t!("skins.gallery"), e),
                }
            }
            _ => {}
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::ui::skins::review::Phase;
    use arctic_core::cosmetics::ReviewState;
    use arctic_core::skins::{SkinEntry, Variant};

    fn entry(name: &str) -> SkinEntry {
        SkinEntry {
            id: "abc".into(),
            name: name.into(),
            variant: Variant::Classic,
            added: 0,
        }
    }

    #[test]
    fn the_name_field_starts_empty_even_for_a_real_looking_library_name() {
        let mut g = GalleryUi::default();
        for library_name in ["Ice Knight", "Steve", "3f9a8c1be7d2", ""] {
            g.begin_naming(&entry(library_name));
            assert_eq!(g.naming_text(), Some(""), "library name {library_name:?}");
            assert!(!g.can_share(g.naming_text().unwrap()));
        }
    }

    #[test]
    fn share_needs_a_valid_typed_name_and_no_share_in_flight() {
        let mut g = GalleryUi::default();
        assert!(!g.can_share(""));
        assert!(!g.can_share("  ab  "));
        assert!(!g.can_share("1234"));
        assert!(!g.can_share("3f9a8c1be7d2"));
        assert!(g.can_share("Ice Knight"));
        assert!(g.can_share("  Ice Knight  "));
        g.sharing = true;
        assert!(!g.can_share("Ice Knight"));
    }

    #[test]
    fn name_codes_map_to_their_own_messages() {
        let not_allowed = t!("skins.that_name_is_not_allowed_pick_another");
        let used = t!("skins.that_name_is_already_used_pick_another");
        assert_ne!(not_allowed, used);
        assert_eq!(
            name_refusal_text("name_not_allowed", "name not allowed"),
            not_allowed
        );
        assert_eq!(
            name_refusal_text("name_already_used", "name already used"),
            used
        );
        // The code wins over the text.
        assert_eq!(name_refusal_text("name_already_used", "whatever"), used);
        // No code: fall back to the server's text.
        assert_eq!(name_refusal_text("", "name not allowed"), not_allowed);
        assert_eq!(name_refusal_text("", "Name Already Used"), used);
        // Other format errors show as the server worded them.
        assert_eq!(
            name_refusal_text("", "name is too short"),
            "name is too short"
        );
        assert_eq!(name_refusal_text("odd_code", "odd text"), "odd text");
        assert_eq!(name_refusal_text("odd_code", ""), "odd_code");
    }

    fn open_dialog(g: &mut GalleryUi) {
        g.begin_naming(&entry("x"));
        g.naming.as_mut().unwrap().1 = "Ice Knight".into();
        g.sharing = true;
        g.busy = true;
    }

    #[test]
    fn a_name_refusal_keeps_the_dialog_open_with_the_message() {
        let mut g = GalleryUi::default();
        open_dialog(&mut g);
        let toast = g.shared(Err(ShareFail::Refused {
            code: "name_already_used".into(),
            message: "name already used".into(),
        }));
        assert_eq!(toast, None);
        assert!(g.naming.is_some(), "dialog stays open");
        assert!(!g.sharing && !g.busy, "can edit and retry");
        assert_eq!(
            g.name_error.as_deref(),
            Some(t!("skins.that_name_is_already_used_pick_another"))
        );
        assert!(g.review.is_none());

        g.sharing = true;
        g.shared(Err(ShareFail::Refused {
            code: "name_not_allowed".into(),
            message: "name not allowed".into(),
        }));
        assert_eq!(
            g.name_error.as_deref(),
            Some(t!("skins.that_name_is_not_allowed_pick_another"))
        );
    }

    #[test]
    fn other_errors_close_the_dialog_for_a_toast() {
        let mut g = GalleryUi::default();
        open_dialog(&mut g);
        let toast = g.shared(Err(ShareFail::Other("Arctic: too big".into())));
        assert_eq!(toast.as_deref(), Some("Arctic: too big"));
        assert!(g.naming.is_none());
        assert!(g.review.is_none());
    }

    #[test]
    fn a_shared_skin_starts_checking_then_follows_the_review() {
        let mut g = GalleryUi {
            now: 10.0,
            ..Default::default()
        };
        open_dialog(&mut g);
        assert_eq!(g.shared(Ok(("id1".into(), "Ice Knight".into()))), None);
        assert!(g.naming.is_none());
        let w = g.review.as_mut().expect("watching");
        assert_eq!((w.id.as_str(), w.phase), ("id1", Phase::Checking));
        assert!(w.due(13.0));
        w.answer(13.0, Ok(ReviewState::Approved));
        assert_eq!(w.phase, Phase::Approved);

        let mut g = GalleryUi::default();
        open_dialog(&mut g);
        g.shared(Ok(("id2".into(), "Ice Knight".into())));
        let w = g.review.as_mut().unwrap();
        assert!(w.due(3.0));
        w.answer(3.0, Ok(ReviewState::Rejected));
        assert_eq!(w.phase, Phase::Rejected);
    }

    #[test]
    fn the_review_texts_exist_in_english() {
        for key in [
            "skins.checking_your_skin",
            "skins.this_usually_takes_about_a_minute",
            "skins.still_in_review_it_will_show_in_the_gallery",
        ] {
            assert_ne!(t!(key), key, "{key}");
        }
        assert!(
            tf!(
                "skins.name_was_approved_its_in_the_gallery_now",
                name = "Ice"
            )
            .contains("Ice")
        );
        assert!(tf!("skins.name_was_not_approved_so_it_wont_show", name = "Ice").contains("Ice"));
    }
}
