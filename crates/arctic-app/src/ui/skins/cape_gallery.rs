//! The community cape gallery inside the Cosmetics tab: browse, preview
//! (including animated frame strips), wear with a click, download PNG or
//! report from the right-click menu, and share your own custom capes.

use std::collections::{HashMap, HashSet};

use arctic_core::cosmetics::{self, CapeChoice, CapeGalleryItem, GallerySort, Texture};
use eframe::egui::{self, RichText, vec2};

use crate::app::ArcticApp;
use crate::art::icons::Icon;
use crate::gallery_tasks::{CapeGalleryResult, CapeShareInput, ShareFail};
use crate::tasks::Event;
use crate::toasts::Kind;
use crate::widgets;
use crate::{t, tf, tn};

use super::cards::{GAP, animation_badge, cape_card, card_menu};
use super::gallery::{SEARCH_DELAY, name_refusal_text};
use super::review::{Phase, ReviewBannerText, ReviewWatch, draw_review_banner};

#[derive(Debug, Clone)]
struct ShareDialog {
    source: CapeShareInput,
    name: String,
    own_work: bool,
    sharing: bool,
    name_error: Option<String>,
}

#[derive(Default)]
pub struct CapeGalleryUi {
    pub query: String,
    pub sort: GallerySort,
    request: u64,
    pub loading: bool,
    /// `None` until the server answers our first query; `Some(false)` when 404 hides the gallery.
    pub supported: Option<bool>,
    pub page: Option<Result<Vec<CapeGalleryItem>, String>>,
    pub total: i64,
    /// Texture hash → PNG strip bytes for downloaded capes.
    pub pngs: HashMap<String, Vec<u8>>,
    /// Texture hash → whether the downloaded strip has more than one animation frame.
    animated: HashMap<String, bool>,
    /// Texture hashes already queued/attempted this session so missing ones aren't re-spammed.
    fetching: HashSet<String>,
    typed_at: Option<f64>,
    pub busy: bool,
    wear_request: Option<(uuid::Uuid, String)>,
    share: Option<ShareDialog>,
    report_confirm: Option<(String, String)>,
    pub(super) review: Option<ReviewWatch>,
    now: f64,
}

impl CapeGalleryUi {
    pub(super) fn begin_share(&mut self, source: CapeShareInput) {
        self.share = Some(ShareDialog {
            source,
            name: String::new(),
            own_work: false,
            sharing: false,
            name_error: None,
        });
    }

    pub(super) fn can_share(&self, text: &str, own_work: bool) -> bool {
        own_work && !self.sharing_busy() && arctic_core::skins::cape_name_problem(text).is_none()
    }

    pub(super) fn sharing_busy(&self) -> bool {
        self.share.as_ref().is_some_and(|s| s.sharing)
    }

    pub(super) fn review_checking(&self) -> bool {
        self.review
            .as_ref()
            .is_some_and(|r| r.phase == Phase::Checking)
    }

    pub(super) fn wear_pending(&self) -> bool {
        self.wear_request.is_some()
    }

    pub(super) fn now_or_zero(&self) -> f64 {
        self.now
    }

    pub(super) fn cancel_wear(&mut self) {
        if self.wear_request.take().is_some() {
            self.busy = false;
        }
    }

    pub(super) fn shared(&mut self, result: Result<(String, String), ShareFail>) -> Option<String> {
        self.busy = false;
        match result {
            Ok((id, name)) => {
                self.share = None;
                self.review = Some(ReviewWatch::new(id, name, self.now));
                None
            }
            Err(ShareFail::Refused { code, message }) => {
                if let Some(dialog) = &mut self.share {
                    dialog.sharing = false;
                    dialog.name_error = Some(name_refusal_text(&code, &message));
                    None
                } else {
                    Some(name_refusal_text(&code, &message))
                }
            }
            Err(ShareFail::Other(e)) => {
                self.share = None;
                Some(e)
            }
        }
    }

    fn insert_textures(&mut self, textures: Vec<(String, Vec<u8>)>) {
        for (hash, png) in textures {
            let anim = is_animated_png(&png);
            self.animated.insert(hash.clone(), anim);
            self.pngs.insert(hash, png);
        }
    }

    pub fn release(&mut self) {
        self.pngs = HashMap::new();
        self.animated = HashMap::new();
        self.fetching.clear();
        self.page = None;
        self.total = 0;
        self.loading = false;
        self.request += 1;
    }
}

fn is_animated_png(png: &[u8]) -> bool {
    let Ok(reader) = image::ImageReader::new(std::io::Cursor::new(png)).with_guessed_format()
    else {
        return false;
    };
    let Ok((w, h)) = reader.into_dimensions() else {
        return false;
    };
    cosmetics::cape_frames(w, h).is_some_and(|n| n > 1)
}

impl ArcticApp {
    /// Start an initial cape gallery lookup once so older servers returning 404 hide the entry.
    pub(super) fn probe_cape_gallery(&mut self) {
        let cg = &self.skins.cape_gallery;
        if cg.supported.is_none() && !cg.loading && cg.page.is_none() {
            self.run_cape_gallery_search();
        }
    }

    pub(super) fn cape_review_banner(&mut self, ui: &mut egui::Ui) {
        let p = self.palette();
        let Some(watch) = self.skins.cape_gallery.review.clone() else {
            return;
        };
        let dismiss = draw_review_banner(
            ui,
            p,
            &watch,
            ReviewBannerText {
                checking: t!("skins.checking_your_cape"),
                note: t!("skins.this_usually_takes_about_a_minute"),
                approved: tf!(
                    "skins.name_was_approved_its_in_the_cape_gallery_now",
                    name = watch.name
                ),
                rejected: tf!(
                    "skins.name_was_not_approved_so_it_wont_show_cape",
                    name = watch.name
                ),
                still_in_review: t!("skins.still_in_review_it_will_show_in_the_cape_gallery"),
            },
        );
        if dismiss {
            self.skins.cape_gallery.review = None;
        }
    }

    pub(super) fn cape_gallery_header(&mut self, ui: &mut egui::Ui) {
        if self.skins.cape_gallery.page.is_none()
            && !self.skins.cape_gallery.loading
            && self.skins.cape_gallery.supported != Some(false)
        {
            self.run_cape_gallery_search();
        }
        let p = self.palette();
        let mut search = false;
        let can_share_from_file = self.accounts.active().is_some()
            && self.arctic_state().is_some()
            && self.skins.cape_gallery.supported != Some(false);
        let share_enabled = can_share_from_file
            && !self.skins.cape_gallery.busy
            && !self.skins.cape_gallery.review_checking();
        ui.horizontal_wrapped(|ui| {
            let field = ui.add(
                widgets::text_field(&mut self.skins.cape_gallery.query)
                    .hint_text(t!("skins.search_capes_or_creators"))
                    .desired_width(240.0),
            );
            let now = ui.input(|i| i.time);
            if field.changed() {
                self.skins.cape_gallery.typed_at = Some(now);
            }
            if let Some(at) = self.skins.cape_gallery.typed_at {
                if now - at >= SEARCH_DELAY {
                    search = true;
                } else {
                    ui.ctx()
                        .request_repaint_after(std::time::Duration::from_secs_f64(
                            SEARCH_DELAY - (now - at),
                        ));
                }
            }
            let before = self.skins.cape_gallery.sort;
            ui.selectable_value(
                &mut self.skins.cape_gallery.sort,
                GallerySort::Popular,
                t!("skins.popular"),
            );
            ui.selectable_value(
                &mut self.skins.cape_gallery.sort,
                GallerySort::New,
                t!("skins.new"),
            );
            search |= self.skins.cape_gallery.sort != before;
            if self.skins.cape_gallery.loading {
                ui.spinner();
            }
        });
        ui.add_space(6.0);
        ui.horizontal_wrapped(|ui| {
            if widgets::button(
                ui,
                p,
                Some(Icon::Image),
                t!("skins.make_cape_from_image"),
                true,
            )
            .on_hover_text(t!("skins.crop_any_image_or_gif_into_a_cape"))
            .clicked()
            {
                self.tasks.pick_cape_maker_file();
            }
            if can_share_from_file {
                let btn = ui
                    .add_enabled_ui(share_enabled, |ui| {
                        widgets::button(ui, p, Some(Icon::Share), t!("skins.share_cape"), false)
                    })
                    .inner
                    .on_hover_text(t!("skins.share_your_own_cape_to_the_gallery"));
                if btn.clicked() {
                    self.tasks.pick_cape_gallery_file();
                }
            }
        });
        if search {
            self.skins.cape_gallery.typed_at = None;
            self.run_cape_gallery_search();
        }
        ui.add_space(8.0);
    }

    pub(super) fn cape_gallery_body(&mut self, ui: &mut egui::Ui) {
        let p = self.palette();
        let items = match &self.skins.cape_gallery.page {
            None => return,
            Some(Err(e)) => {
                ui.label(RichText::new(e).color(p.muted));
                return;
            }
            Some(Ok(items)) if items.is_empty() => {
                ui.label(RichText::new(t!("skins.no_capes_match_this_search")).color(p.muted));
                return;
            }
            Some(Ok(items)) => items.clone(),
        };
        let can_wear = self.arctic_state().is_some()
            && (!self.skins.cape_gallery.busy || self.skins.cape_gallery.wear_pending());
        let worn_cape = self.catalog_state().and_then(|s| s.look.cape.clone());
        let worn_hash = match &self.skins.trying.cape {
            Some(Some(key)) => super::cape_hash(key).map(str::to_owned),
            Some(None) => None,
            None => worn_cape,
        };
        let ctx = ui.ctx().clone();
        let now = ui.input(|i| i.time);
        let reduce_motion = cosmetics::reduce_cape_motion();
        let mut wear: Option<CapeGalleryItem> = None;
        let mut blocked = false;
        let mut needed: Vec<String> = Vec::new();
        let mut hovered_card = None;
        ui.horizontal_wrapped(|ui| {
            ui.spacing_mut().item_spacing = vec2(GAP, GAP);
            for item in &items {
                let key = format!("galcape:{}", item.texture);
                let has_png = self.skins.cape_gallery.pngs.contains_key(&item.texture);
                let tex = if has_png {
                    self.cape_card_texture(&ctx, &key, None, now)
                } else {
                    None
                };
                let worn = worn_hash.as_deref() == Some(item.texture.as_str());
                let r = cape_card(ui, p, tex, Icon::Image, &item.name, None, worn).on_hover_text(
                    tn!("skins.by_author_used", item.downloads, author = item.author),
                );
                if self
                    .skins
                    .cape_gallery
                    .animated
                    .get(&item.texture)
                    .copied()
                    .unwrap_or(false)
                {
                    animation_badge(ui, p, r.rect, !reduce_motion);
                }
                if !has_png
                    && ui.is_rect_visible(r.rect)
                    && self
                        .skins
                        .cape_gallery
                        .fetching
                        .insert(item.texture.clone())
                {
                    needed.push(item.texture.clone());
                }
                if r.hovered() {
                    if has_png {
                        self.skins.hover = Some(super::Hover::Cape(Some(key.clone())));
                    }
                    hovered_card = Some(key.clone());
                }
                if r.clicked() && !worn {
                    if can_wear {
                        wear = Some(item.clone());
                    } else if !self.skins.cape_gallery.busy {
                        blocked = true;
                    }
                }
                card_menu(ui, p, &r, |ui| self.cape_gallery_menu(ui, item, &key));
            }
            self.skins.animating = hovered_card;
        });
        if !needed.is_empty() {
            self.tasks.cape_gallery_textures(needed);
        }
        if (items.len() as i64) < self.skins.cape_gallery.total {
            let (end, _) =
                ui.allocate_exact_size(vec2(ui.available_width(), 34.0), egui::Sense::hover());
            if ui.is_rect_visible(end) {
                ui.put(end, egui::Spinner::new());
                self.load_more_cape_gallery();
            }
        }
        ui.add_space(6.0);
        ui.label(
            RichText::new(tf!(
                "skins.capes_click_one_to_wear_it",
                value = self.skins.cape_gallery.total.max(items.len() as i64)
            ))
            .small()
            .color(p.muted),
        );
        if let Some(item) = wear
            && let Some(account) = self.accounts.active()
        {
            let key = format!("galcape:{}", item.texture);
            self.skins.trying.cape = Some(Some(key));
            self.skins.cape_gallery.busy = true;
            let request = uuid::Uuid::new_v4();
            self.skins.cape_gallery.wear_request = Some((request, account.id.clone()));
            self.tasks.cape_gallery_take(item, Some(request));
        }
        if blocked {
            self.explain_wear_blocked();
        }
    }

    fn run_cape_gallery_search(&mut self) {
        let cg = &mut self.skins.cape_gallery;
        cg.request += 1;
        cg.loading = true;
        cg.page = None;
        cg.total = 0;
        cg.fetching.clear();
        self.tasks
            .cape_gallery_search(cg.request, cg.sort, cg.query.trim().to_owned(), 0);
    }

    fn load_more_cape_gallery(&mut self) {
        let cg = &mut self.skins.cape_gallery;
        let Some(Ok(items)) = &cg.page else {
            return;
        };
        if cg.loading {
            return;
        }
        let offset = items.len();
        cg.request += 1;
        cg.loading = true;
        self.tasks
            .cape_gallery_search(cg.request, cg.sort, cg.query.trim().to_owned(), offset);
    }

    fn cape_gallery_menu(&mut self, ui: &mut egui::Ui, item: &CapeGalleryItem, key: &str) {
        if ui.button(t!("skins.download_as_png")).clicked() {
            self.tasks.save_cape_png(
                item.name.clone(),
                self.skin_png(key),
                Some(item.texture.clone()),
            );
            ui.close();
        }
        if self.accounts.active().is_some() && ui.button(t!("skins.report_this_cape")).clicked() {
            self.skins.cape_gallery.report_confirm = Some((item.id.clone(), item.name.clone()));
            ui.close();
        }
    }

    /// "Share to cape gallery" on one of the user's own uploaded custom capes; true when clicked.
    pub(super) fn cape_gallery_share_button(&mut self, ui: &mut egui::Ui, hash: &str) -> bool {
        if self.accounts.active().is_none() || self.skins.cape_gallery.supported == Some(false) {
            return false;
        }
        let enabled = self.arctic_state().is_some()
            && !self.skins.cape_gallery.busy
            && !self.skins.cape_gallery.review_checking();
        let share = ui
            .add_enabled(
                enabled,
                egui::Button::new(t!("skins.share_to_cape_gallery")),
            )
            .on_hover_text(t!("skins.everyone_can_find_and_use_your_cape"));
        if share.clicked() {
            self.skins
                .cape_gallery
                .begin_share(CapeShareInput::Hash(hash.to_owned()));
            return true;
        }
        false
    }

    /// Modal dialogs and review polling for the cape gallery.
    pub(crate) fn cape_gallery_dialogs(&mut self, ctx: &egui::Context) {
        self.skins.cape_gallery.now = ctx.input(|i| i.time);
        self.cape_review_tick(ctx);
        self.cape_share_dialog(ctx);
        self.cape_report_dialog(ctx);
    }

    fn cape_share_dialog(&mut self, ctx: &egui::Context) {
        let Some(mut dialog) = self.skins.cape_gallery.share.clone() else {
            return;
        };
        let Some(account) = self.accounts.active().cloned() else {
            self.skins.cape_gallery.share = None;
            return;
        };
        let p = self.palette();
        let problem = arctic_core::skins::cape_name_problem(&dialog.name);
        let mut share = false;
        let mut cancel = false;
        let mut edited = false;
        let modal = egui::Modal::new(egui::Id::new("cape_gallery_share"))
            .frame(crate::ui::dialogs::dialog_frame(p))
            .show(ctx, |ui| {
                ui.set_width(390.0);
                ui.label(
                    RichText::new(t!("skins.name_your_cape"))
                        .size(20.0)
                        .strong(),
                );
                ui.label(
                    RichText::new(t!("skins.everyone_sees_this_name_in_the_cape_gallery_pick"))
                        .color(p.muted),
                );
                ui.add_space(10.0);
                let field = ui.add_enabled(
                    !dialog.sharing,
                    widgets::text_field(&mut dialog.name)
                        .hint_text(t!("skins.cape_name"))
                        .char_limit(32)
                        .desired_width(f32::INFINITY),
                );
                if !dialog.sharing {
                    field.request_focus();
                }
                edited = field.changed();
                if let Some(why) = &dialog.name_error
                    && !edited
                {
                    ui.add_space(4.0);
                    ui.label(RichText::new(why).small().color(p.warn));
                } else if !dialog.name.trim().is_empty()
                    && let Some(why) = problem
                {
                    ui.add_space(4.0);
                    ui.label(RichText::new(why).small().color(p.warn));
                }
                ui.add_space(8.0);
                ui.add_enabled(
                    !dialog.sharing,
                    egui::Checkbox::new(&mut dialog.own_work, t!("skins.i_made_this_cape_myself")),
                );
                ui.add_space(12.0);
                widgets::row(ui, |ui| {
                    if widgets::button(ui, p, None, t!("skins.cancel"), false).clicked() {
                        cancel = true;
                    }
                    let ok = dialog.own_work && problem.is_none() && !dialog.sharing;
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
        if (cancel || modal.should_close()) && !dialog.sharing {
            self.skins.cape_gallery.share = None;
            return;
        }
        if edited {
            dialog.name_error = None;
        }
        if share
            && self
                .skins
                .cape_gallery
                .can_share(&dialog.name, dialog.own_work)
        {
            dialog.sharing = true;
            dialog.name_error = None;
            let source = dialog.source.clone();
            let name = dialog.name.trim().to_owned();
            self.skins.cape_gallery.share = Some(dialog);
            self.skins.cape_gallery.busy = true;
            self.tasks.cape_gallery_share(account, source, name);
            return;
        }
        self.skins.cape_gallery.share = Some(dialog);
    }

    fn cape_report_dialog(&mut self, ctx: &egui::Context) {
        let Some((id, name)) = self.skins.cape_gallery.report_confirm.clone() else {
            return;
        };
        let Some(account) = self.accounts.active().cloned() else {
            self.skins.cape_gallery.report_confirm = None;
            return;
        };
        let p = self.palette();
        let mut send = false;
        let mut cancel = false;
        let modal = egui::Modal::new(egui::Id::new("cape_gallery_report"))
            .frame(crate::ui::dialogs::dialog_frame(p))
            .show(ctx, |ui| {
                ui.set_width(360.0);
                ui.label(
                    RichText::new(t!("skins.report_this_cape"))
                        .size(18.0)
                        .strong(),
                );
                ui.add_space(6.0);
                ui.label(
                    RichText::new(tf!("skins.report_cape_confirm_body", name = name))
                        .color(p.muted),
                );
                ui.add_space(12.0);
                widgets::row(ui, |ui| {
                    if widgets::button(ui, p, None, t!("skins.cancel"), false).clicked() {
                        cancel = true;
                    }
                    if widgets::button(ui, p, None, t!("skins.report"), true).clicked() {
                        send = true;
                    }
                });
            });
        if cancel || modal.should_close() {
            self.skins.cape_gallery.report_confirm = None;
        } else if send {
            self.skins.cape_gallery.report_confirm = None;
            self.tasks.cape_gallery_report(account, id);
        }
    }

    fn cape_review_tick(&mut self, ctx: &egui::Context) {
        let now = self.skins.cape_gallery.now;
        let account = self.accounts.active().cloned();
        let Some(watch) = &mut self.skins.cape_gallery.review else {
            return;
        };
        if watch.phase == Phase::Checking {
            let Some(account) = account else {
                self.skins.cape_gallery.review = None;
                return;
            };
            if watch.due(now) {
                let id = watch.id.clone();
                self.tasks.cape_gallery_review(account, id);
            }
            let wake = self
                .skins
                .cape_gallery
                .review
                .as_ref()
                .map_or(2.5, |w| w.wake_in(now));
            ctx.request_repaint_after(std::time::Duration::from_secs_f64(wake));
        }
    }

    pub(super) fn on_cape_gallery_event(&mut self, event: Event) {
        let cg = &mut self.skins.cape_gallery;
        match event {
            Event::CapeGallery(request, result) if request == cg.request => {
                cg.loading = false;
                match result {
                    Ok(None) => {
                        cg.supported = Some(false);
                        cg.page = Some(Ok(Vec::new()));
                        cg.total = 0;
                        // Fall back to regular Capes collection if this server has no cape gallery.
                        self.skins.capes_view = super::CapesView::Collection;
                    }
                    Ok(Some(CapeGalleryResult {
                        offset,
                        page,
                        cached_textures,
                    })) => {
                        cg.supported = Some(true);
                        cg.insert_textures(cached_textures);
                        cg.total = page.total;
                        match &mut cg.page {
                            Some(Ok(items)) if offset > 0 && offset == items.len() => {
                                items.extend(page.items);
                            }
                            _ => cg.page = Some(Ok(page.items)),
                        }
                    }
                    Err(e) => cg.page = Some(Err(e)),
                }
            }
            Event::CapeGalleryTextures(textures) => {
                cg.insert_textures(textures);
            }
            Event::CapeGalleryTaken(request, result) => {
                let wear = if let Some(request) = request {
                    if !cg
                        .wear_request
                        .as_ref()
                        .is_some_and(|(id, _)| *id == request)
                    {
                        return;
                    }
                    let current = cg.wear_request.take();
                    self.skins.trying.cape = None;
                    self.accounts
                        .active()
                        .is_some_and(|account| current.is_some_and(|(_, id)| id == account.id))
                } else {
                    false
                };
                cg.busy = false;
                match result {
                    Ok((hash, png)) => {
                        cg.insert_textures(vec![(hash.clone(), png)]);
                        if wear {
                            self.set_arctic_cape(
                                Some(CapeChoice::Custom(Texture::Hash(hash.clone()))),
                                Some(format!("galcape:{hash}")),
                            );
                        }
                    }
                    Err(e) => {
                        self.toasts
                            .push(Kind::Error, t!("skins.could_not_get_cape"), e);
                    }
                }
            }
            Event::CapeGalleryShareFile(result) => match result {
                Ok(Some((_name, bytes))) => {
                    cg.begin_share(CapeShareInput::Bytes(bytes));
                }
                Ok(None) => {}
                Err(e) => self
                    .toasts
                    .push(Kind::Error, t!("skins.could_not_read_file"), e),
            },
            Event::CapeGalleryShared(result) => {
                if let Some(e) = cg.shared(result) {
                    self.toasts.push(Kind::Error, t!("skins.cape_gallery"), e);
                }
            }
            Event::CapeGalleryReview(id, result) => {
                let now = cg.now;
                let Some(watch) = cg.review.as_mut().filter(|w| w.id == id) else {
                    return;
                };
                let before = watch.phase;
                let failed = watch.answer(now, result);
                let phase = watch.phase;
                let name = watch.name.clone();
                if let Some(e) = failed {
                    cg.review = None;
                    self.toasts.push(Kind::Error, t!("skins.cape_gallery"), e);
                } else if before == Phase::Checking && phase == Phase::Approved {
                    cg.page = None;
                }
                if before == Phase::Checking && self.tab != crate::app::Tab::Skins {
                    match phase {
                        Phase::Approved => self.toasts.push(
                            Kind::Success,
                            tf!(
                                "skins.name_was_approved_its_in_the_cape_gallery_now",
                                name = name
                            ),
                            "",
                        ),
                        Phase::Rejected => self.toasts.push(
                            Kind::Error,
                            tf!(
                                "skins.name_was_not_approved_so_it_wont_show_cape",
                                name = name
                            ),
                            "",
                        ),
                        _ => {}
                    }
                }
            }
            Event::CapeGalleryDone(result) => {
                cg.busy = false;
                match result {
                    Ok(message) => {
                        self.toasts.push(Kind::Success, message, "");
                        cg.page = None;
                    }
                    Err(e) => self.toasts.push(Kind::Error, t!("skins.cape_gallery"), e),
                }
            }
            _ => {}
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn can_share_requires_valid_name_and_own_work_confirmation() {
        let mut ui = CapeGalleryUi::default();
        ui.begin_share(CapeShareInput::Hash("a".repeat(40)));
        assert!(!ui.can_share("Ice Wing", false));
        assert!(!ui.can_share("ab", true));
        assert!(ui.can_share("Ice Wing", true));
    }

    #[test]
    fn shared_error_for_bad_name_stays_on_dialog() {
        let mut ui = CapeGalleryUi::default();
        ui.begin_share(CapeShareInput::Hash("a".repeat(40)));
        let toast = ui.shared(Err(ShareFail::Refused {
            code: "name_not_allowed".into(),
            message: "name not allowed".into(),
        }));
        assert!(toast.is_none());
        assert!(ui.share.is_some());
        assert!(ui.share.as_ref().unwrap().name_error.is_some());
    }

    #[test]
    fn shared_ok_closes_dialog_and_starts_review_watch() {
        let mut ui = CapeGalleryUi {
            now: 10.0,
            ..Default::default()
        };
        ui.begin_share(CapeShareInput::Hash("b".repeat(40)));
        let toast = ui.shared(Ok(("cape-id".into(), "Frost Wing".into())));
        assert!(toast.is_none());
        assert!(ui.share.is_none());
        let review = ui.review.as_ref().unwrap();
        assert_eq!(review.id, "cape-id");
        assert_eq!(review.name, "Frost Wing");
        assert_eq!(review.phase, Phase::Checking);
    }

    #[test]
    fn insert_textures_records_static_and_animated_strips() {
        use image::ImageEncoder;

        let make_png = |h: u32| -> Vec<u8> {
            let mut out = Vec::new();
            let rgba = vec![0u8; (64 * h * 4) as usize];
            image::codecs::png::PngEncoder::new(&mut out)
                .write_image(&rgba, 64, h, image::ExtendedColorType::Rgba8)
                .unwrap();
            out
        };

        let mut ui = CapeGalleryUi::default();
        ui.insert_textures(vec![
            ("static_hash".into(), make_png(32)),
            ("anim_hash".into(), make_png(96)),
        ]);
        assert_eq!(ui.animated.get("static_hash"), Some(&false));
        assert_eq!(ui.animated.get("anim_hash"), Some(&true));
    }

    #[test]
    fn review_banner_renders_all_phases_across_palettes() {
        let ctx = egui::Context::default();
        for palette in [
            &crate::theme::LIGHT,
            &crate::theme::DARK,
            &crate::theme::DEFAULT,
        ] {
            crate::theme::apply(&ctx, palette);
            for state in [
                None,
                Some(Ok(cosmetics::ReviewState::Approved)),
                Some(Ok(cosmetics::ReviewState::Rejected)),
            ] {
                let mut watch = ReviewWatch::new("c1".into(), "Ice Wing".into(), 0.0);
                if let Some(res) = state {
                    watch.answer(3.0, res);
                }
                let raw = egui::RawInput {
                    screen_rect: Some(egui::Rect::from_min_size(
                        egui::pos2(0.0, 0.0),
                        vec2(640.0, 240.0),
                    )),
                    ..Default::default()
                };
                let mut dismissed = false;
                let mut out = ctx.run_ui(raw, |ui| {
                    dismissed = draw_review_banner(
                        ui,
                        palette,
                        &watch,
                        ReviewBannerText {
                            checking: t!("skins.checking_your_cape"),
                            note: t!("skins.this_usually_takes_about_a_minute"),
                            approved: tf!(
                                "skins.name_was_approved_its_in_the_cape_gallery_now",
                                name = watch.name
                            ),
                            rejected: tf!(
                                "skins.name_was_not_approved_so_it_wont_show_cape",
                                name = watch.name
                            ),
                            still_in_review: t!(
                                "skins.still_in_review_it_will_show_in_the_cape_gallery"
                            ),
                        },
                    );
                });
                out.textures_delta.clear();
                assert!(!dismissed);
            }
        }
    }

    #[test]
    fn cape_gallery_texts_exist_in_english() {
        for key in [
            "skins.cape_gallery",
            "skins.share_cape",
            "skins.share_to_cape_gallery",
            "skins.name_your_cape",
            "skins.i_made_this_cape_myself",
            "skins.checking_your_cape",
            "skins.report_this_cape",
        ] {
            assert_ne!(t!(key), key, "{key}");
        }
    }
}
