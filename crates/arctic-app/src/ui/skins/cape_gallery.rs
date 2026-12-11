//! The cape gallery inside the Cosmetics tab, built like the skin gallery: a search box and
//! Popular/New, wear with a click, download or report from the right-click menu, and share your
//! own capes. One list: the capes Arctic itself offers (from the cosmetics catalog, no server
//! call of their own) come first, then the community's.

use std::collections::{HashMap, HashSet};

use arctic_core::cosmetics::{self, CapeChoice, CapeGalleryItem, GallerySort, Texture};
use eframe::egui::{self, RichText, vec2};

use crate::app::ArcticApp;
use crate::art::icons::Icon;
use crate::gallery_tasks::{CapeGalleryResult, ShareFail};
use crate::tasks::Event;
use crate::toasts::Kind;
use crate::widgets;
use crate::{t, tf, tn};

use super::cards::{GAP, animation_badge, cape_card, card_menu};
use super::gallery::{load_failed, name_refusal_text, search_row};
use super::review::{Phase, ReviewBannerText, ReviewWatch, draw_review_banner};

/// One card in the combined list.
#[derive(Debug, Clone, PartialEq)]
enum CapeEntry {
    /// An official Arctic cape (from the catalog, client-side).
    Arctic(cosmetics::Preset),
    /// A cape shared by a player (from the server's gallery).
    Community(CapeGalleryItem),
}

fn presets_matching<'a>(
    presets: &'a [cosmetics::Preset],
    query: &str,
) -> impl Iterator<Item = &'a cosmetics::Preset> {
    let query = query.trim().to_lowercase();
    presets
        .iter()
        .filter(move |c| query.is_empty() || c.name.to_lowercase().contains(&query))
}

/// The single list: Arctic capes matching the search first, then the community's results.
fn combined_capes(
    presets: &[cosmetics::Preset],
    query: &str,
    community: &[CapeGalleryItem],
) -> Vec<CapeEntry> {
    presets_matching(presets, query)
        .cloned()
        .map(CapeEntry::Arctic)
        .chain(community.iter().cloned().map(CapeEntry::Community))
        .collect()
}

#[derive(Debug)]
struct ShareDialog {
    /// Texture hash of the player's own cape being shared.
    hash: String,
    name: String,
    own_work: bool,
    sharing: bool,
    name_error: Option<String>,
    /// The name field has been focused once (so Tab can move on after that).
    focused: bool,
}

impl ShareDialog {
    /// Whether Share can be pressed.
    fn can_share(&self) -> bool {
        self.own_work
            && !self.sharing
            && arctic_core::skins::cape_name_problem(&self.name).is_none()
    }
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
    wear_request: Option<super::GalleryWear<String>>,
    share: Option<ShareDialog>,
    pub(super) review: Option<ReviewWatch>,
    now: f64,
}

impl CapeGalleryUi {
    /// Open "Name your cape" for one of the player's own capes (its texture hash).
    pub(super) fn begin_share(&mut self, hash: String) {
        self.share = Some(ShareDialog {
            hash,
            name: String::new(),
            own_work: false,
            sharing: false,
            name_error: None,
            focused: false,
        });
    }

    /// A reported cape is hidden from the list at once (which keeps its scroll place).
    fn drop_reported(&mut self, id: &str) {
        if let Some(Ok(items)) = &mut self.page {
            let before = items.len();
            items.retain(|i| i.id != id);
            self.total -= (before - items.len()) as i64;
        }
    }

    /// The gallery's name for a cape texture, when it is on the page.
    pub(super) fn name_of(&self, hash: &str) -> Option<String> {
        let Some(Ok(items)) = &self.page else {
            return None;
        };
        items
            .iter()
            .find(|i| i.texture == hash)
            .map(|i| i.name.clone())
    }

    pub(super) fn review_checking(&self) -> bool {
        self.review
            .as_ref()
            .is_some_and(|r| r.phase == Phase::Checking)
    }

    pub(super) fn now_or_zero(&self) -> f64 {
        self.now
    }

    pub(super) fn preview(&self, owner: &super::LookOwner) -> Option<&String> {
        self.wear_request
            .as_ref()
            .and_then(|wear| (&wear.owner == owner).then_some(&wear.preview))
    }

    pub(super) fn may_wear(&self, owner: &super::LookOwner) -> bool {
        !self.busy || self.preview(owner).is_some()
    }

    pub(super) fn begin_wear(&mut self, selection: super::GalleryWear<String>) {
        self.busy = true;
        self.wear_request = Some(selection);
    }

    pub(super) fn cancel_wear(&mut self, owner: &super::LookOwner) {
        if self
            .wear_request
            .as_ref()
            .is_some_and(|wear| &wear.owner == owner)
        {
            self.wear_request = None;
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
    /// Start an initial cape gallery lookup once so older servers returning 404 are noticed.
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

    /// The search box and Popular/New. One list: Arctic capes filter as you type, community
    /// capes ask the server (when it has a gallery).
    pub(super) fn cape_gallery_header(&mut self, ui: &mut egui::Ui) {
        let community_open = self.skins.cape_gallery.supported != Some(false);
        if community_open
            && self.skins.cape_gallery.page.is_none()
            && !self.skins.cape_gallery.loading
        {
            self.run_cape_gallery_search();
        }
        let cg = &mut self.skins.cape_gallery;
        let search = search_row(
            ui,
            &mut cg.query,
            &mut cg.typed_at,
            community_open.then_some(&mut cg.sort),
            cg.loading,
            t!("skins.search_capes_or_creators"),
        );
        if search {
            self.skins.cape_gallery.typed_at = None;
            if community_open {
                self.run_cape_gallery_search();
            }
        }
        ui.add_space(8.0);
    }

    /// The combined grid: Arctic capes first, then the community's.
    pub(super) fn cape_gallery_body(&mut self, ui: &mut egui::Ui) {
        let p = self.palette();
        let catalog = self
            .catalog_state()
            .map(|s| (s.presets.clone(), s.look.cape.clone()));
        let arctic_unavailable = catalog.is_none();
        let (presets, worn_cape) = catalog.unwrap_or_default();
        let query = self.skins.cape_gallery.query.trim().to_owned();
        let (community, failed) = match &self.skins.cape_gallery.page {
            Some(Ok(items)) => (items.clone(), None),
            Some(Err(e)) => (Vec::new(), Some(e.clone())),
            None => (Vec::new(), None),
        };
        let entries = combined_capes(&presets, &query, &community);
        if arctic_unavailable {
            self.cape_catalog_notice(ui);
        }
        let loading = self.skins.cape_gallery.loading || self.skins.cape_gallery.page.is_none();
        if entries.is_empty() && failed.is_none() && !arctic_unavailable && !loading {
            ui.label(RichText::new(t!("skins.no_capes_match_this_search")).color(p.muted));
            return;
        }
        let can_wear_arctic = self.arctic_state().is_some();
        let can_wear_gallery = can_wear_arctic
            && self
                .active_look_owner()
                .is_some_and(|owner| self.skins.cape_gallery.may_wear(&owner));
        let worn_hash = match self.trying_cape() {
            Some(Some(key)) => super::cape_hash(key).map(str::to_owned),
            Some(None) => None,
            None => worn_cape,
        };
        let ctx = ui.ctx().clone();
        let now = ui.input(|i| i.time);
        let reduce_motion = cosmetics::reduce_cape_motion();
        let mut pick = None;
        let mut wear: Option<CapeGalleryItem> = None;
        let mut blocked = false;
        let mut needed: Vec<String> = Vec::new();
        let mut hovered_card = None;
        ui.horizontal_wrapped(|ui| {
            ui.spacing_mut().item_spacing = vec2(GAP, GAP);
            for entry in &entries {
                match entry {
                    CapeEntry::Arctic(preset) => {
                        let click = self.preset_card(
                            ui,
                            &ctx,
                            now,
                            preset,
                            worn_hash.as_deref(),
                            can_wear_arctic,
                        );
                        hovered_card = click.hovered.or_else(|| hovered_card.take());
                        pick = click.pick.or_else(|| pick.take());
                        blocked |= click.blocked;
                        if let Some(card) = click.card {
                            // The full (animated) strip is what gets saved.
                            let key = format!("acape:{}", preset.texture);
                            card_menu(ui, p, &card, |ui| {
                                if ui.button(t!("skins.download_as_png")).clicked() {
                                    self.download_cape(&preset.name, &key, None);
                                    ui.close();
                                }
                            });
                        }
                    }
                    CapeEntry::Community(item) => {
                        let key = format!("galcape:{}", item.texture);
                        let has_png = self.skins.cape_gallery.pngs.contains_key(&item.texture);
                        let tex = if has_png {
                            self.cape_card_texture(&ctx, &key, None, now)
                        } else {
                            None
                        };
                        let worn = worn_hash.as_deref() == Some(item.texture.as_str());
                        let r = cape_card(ui, p, tex, Icon::Image, &item.name, None, worn)
                            .on_hover_text(tn!(
                                "skins.by_author_used",
                                item.downloads,
                                author = item.author
                            ));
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
                            if can_wear_gallery {
                                wear = Some(item.clone());
                            } else if !self.skins.cape_gallery.busy {
                                blocked = true;
                            }
                        }
                        card_menu(ui, p, &r, |ui| self.cape_gallery_menu(ui, item, &key));
                    }
                }
            }
            self.skins.animating = hovered_card.take();
        });
        if let Some(e) = failed
            && load_failed(ui, p, &e)
        {
            self.run_cape_gallery_search();
        }
        if !needed.is_empty() {
            self.tasks.cape_gallery_textures(needed);
        }
        // More community capes come in as the end scrolls into view.
        if (community.len() as i64) < self.skins.cape_gallery.total {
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
                value = presets_matching(&presets, &query).count()
                    + self.skins.cape_gallery.total.max(community.len() as i64) as usize
            ))
            .small()
            .color(p.muted),
        );
        if let Some((choice, key)) = pick {
            self.set_arctic_cape(choice, key);
        }
        if let Some(item) = wear
            && let Some(selection) = self.select_gallery_wear(format!("galcape:{}", item.texture))
        {
            let request = selection.id;
            self.skins.cape_gallery.begin_wear(selection);
            self.tasks.cape_gallery_take(item, Some(request));
        }
        if blocked {
            self.explain_obstacle();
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

    /// Save a cape card's PNG strip (a community cape not downloaded yet is fetched by hash).
    fn download_cape(&self, name: &str, key: &str, gallery_hash: Option<String>) {
        self.tasks
            .save_cape_png(name.to_owned(), self.skin_png(key), gallery_hash);
    }

    /// A community cape's menu: download and report. (Arctic capes only offer download.)
    fn cape_gallery_menu(&mut self, ui: &mut egui::Ui, item: &CapeGalleryItem, key: &str) {
        if ui.button(t!("skins.download_as_png")).clicked() {
            self.download_cape(&item.name, key, Some(item.texture.clone()));
            ui.close();
        }
        if let Some(account) = self.accounts.active().filter(|a| a.on_arctic()).cloned()
            && ui.button(t!("skins.report_this_cape")).clicked()
        {
            self.tasks.cape_gallery_report(account, item.id.clone());
            ui.close();
        }
    }

    /// Whether `hash` is an OptiFine cape of an account here (those are not the player's to share).
    fn is_optifine_cape(&self, hash: &str) -> bool {
        self.skins
            .optifine
            .values()
            .any(|found| matches!(found, Ok(Some(png)) if cosmetics::texture_hash(png) == hash))
    }

    /// "Share to cape gallery" on one of the user's own capes; true when clicked.
    pub(super) fn cape_gallery_share_button(&mut self, ui: &mut egui::Ui, hash: &str) -> bool {
        if self.accounts.active().is_none()
            || self.skins.cape_gallery.supported == Some(false)
            || self.is_optifine_cape(hash)
        {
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
            self.skins.cape_gallery.begin_share(hash.to_owned());
            return true;
        }
        false
    }

    /// The name dialog and review polling for the cape gallery.
    pub(crate) fn cape_gallery_dialogs(&mut self, ctx: &egui::Context) {
        self.skins.cape_gallery.now = ctx.input(|i| i.time);
        self.cape_review_tick(ctx);
        self.cape_share_dialog(ctx);
    }

    /// "Name your cape": the gallery shows what you type here, so it has to be a real name.
    fn cape_share_dialog(&mut self, ctx: &egui::Context) {
        // Taken for the frame (not cloned) and put back unless it closes.
        let Some(mut dialog) = self.skins.cape_gallery.share.take() else {
            return;
        };
        let Some(account) = self.accounts.active().filter(|a| a.on_arctic()).cloned() else {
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
                if !dialog.sharing && !dialog.focused {
                    field.request_focus();
                    dialog.focused = true;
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
            return;
        }
        if edited {
            dialog.name_error = None;
        }
        if share && dialog.can_share() {
            dialog.sharing = true;
            dialog.name_error = None;
            let hash = dialog.hash.clone();
            let name = dialog.name.trim().to_owned();
            self.skins.cape_gallery.busy = true;
            self.tasks.cape_gallery_share(account, hash, name);
        }
        self.skins.cape_gallery.share = Some(dialog);
    }

    /// Ask for the review state when it is time (whatever tab is open), and keep repainting for it.
    fn cape_review_tick(&mut self, ctx: &egui::Context) {
        let now = self.skins.cape_gallery.now;
        let account = self.accounts.active().filter(|a| a.on_arctic()).cloned();
        let signed_in = account.is_some();
        if let Some(id) =
            super::review::poll(&mut self.skins.cape_gallery.review, signed_in, now, ctx)
            && let Some(account) = account
        {
            self.tasks.cape_gallery_review(account, id);
        }
    }

    pub(super) fn on_cape_gallery_event(&mut self, event: Event) {
        let cg = &mut self.skins.cape_gallery;
        match event {
            Event::CapeGallery(request, result) if request == cg.request => {
                cg.loading = false;
                match result {
                    Ok(None) => {
                        // This server has no cape gallery: only the Arctic capes are listed.
                        cg.supported = Some(false);
                        cg.page = Some(Ok(Vec::new()));
                        cg.total = 0;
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
                let owner = if let Some(request) = request {
                    let Some(wear) = cg.wear_request.take_if(|wear| wear.id == request) else {
                        return;
                    };
                    cg.busy = false;
                    if !self.gallery_wear_is_current(&wear) {
                        return;
                    }
                    Some(wear.player)
                } else {
                    cg.busy = false;
                    None
                };
                match result {
                    Ok((hash, png)) => {
                        self.skins
                            .cape_gallery
                            .insert_textures(vec![(hash.clone(), png)]);
                        if let Some(owner) = owner {
                            self.set_account_cape(
                                &owner,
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
            // A report does not set `busy` (a share may be going on): it only drops the cape
            // from the list, which keeps its place.
            Event::CapeGalleryReported(id, result) => match result {
                Ok(message) => {
                    self.toasts.push(Kind::Success, message, "");
                    cg.drop_reported(&id);
                }
                Err(e) => self.toasts.push(Kind::Error, t!("skins.cape_gallery"), e),
            },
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
        ui.begin_share("a".repeat(40));
        let d = ui.share.as_mut().unwrap();
        d.name = "Ice Wing".into();
        assert!(!d.can_share());
        d.own_work = true;
        assert!(d.can_share());
        d.name = "ab".into();
        assert!(!d.can_share());
        d.name = "Ice Wing".into();
        d.sharing = true;
        assert!(!d.can_share());
    }

    #[test]
    fn shared_error_for_bad_name_stays_on_dialog() {
        let mut ui = CapeGalleryUi::default();
        ui.begin_share("a".repeat(40));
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
        ui.begin_share("b".repeat(40));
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

    fn item(id: &str) -> CapeGalleryItem {
        CapeGalleryItem {
            id: id.into(),
            name: id.into(),
            texture: "c".repeat(40),
            author: "a".into(),
            downloads: 0,
            created: 0,
        }
    }

    #[test]
    fn a_reported_cape_leaves_the_list_without_touching_busy() {
        let mut ui = CapeGalleryUi {
            busy: true,
            total: 2,
            page: Some(Ok(vec![item("x1"), item("x2")])),
            ..Default::default()
        };
        ui.drop_reported("x1");
        let Some(Ok(items)) = &ui.page else {
            panic!("page kept")
        };
        assert_eq!(items.len(), 1);
        assert_eq!(items[0].id, "x2");
        assert_eq!(ui.total, 1);
        assert!(ui.busy, "a share in flight stays busy");
    }

    fn preset(name: &str) -> cosmetics::Preset {
        cosmetics::Preset {
            id: name.to_lowercase(),
            name: name.into(),
            texture: "a".repeat(40),
            frames: 1,
            fps: 8,
            still: None,
        }
    }

    #[test]
    fn the_list_has_arctic_capes_first_then_community() {
        let presets = [preset("Aurora"), preset("Glacier")];
        let list = combined_capes(&presets, "", &[item("x1"), item("x2")]);
        let kinds: Vec<_> = list
            .iter()
            .map(|e| matches!(e, CapeEntry::Arctic(_)))
            .collect();
        assert_eq!(kinds, [true, true, false, false]);
    }

    #[test]
    fn search_filters_arctic_capes_by_name_and_keeps_the_server_results() {
        let presets = [preset("Aurora"), preset("Glacier")];
        let list = combined_capes(&presets, "  GLA ", &[item("x1")]);
        assert_eq!(list.len(), 2);
        assert!(matches!(&list[0], CapeEntry::Arctic(p) if p.name == "Glacier"));
        assert!(matches!(&list[1], CapeEntry::Community(i) if i.id == "x1"));
    }

    #[test]
    fn without_a_gallery_server_the_list_is_the_matching_arctic_capes() {
        let presets = [preset("Aurora"), preset("Glacier")];
        assert_eq!(combined_capes(&presets, "aur", &[]).len(), 1);
        assert!(combined_capes(&presets, "zzz", &[]).is_empty());
    }

    #[test]
    fn cape_gallery_texts_exist_in_english() {
        for key in [
            "skins.cape_gallery",
            "skins.arctic_capes_are_loading",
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
