//! Shared Modrinth preview. A modal leaves the browser and its scroll state mounted.
use std::{
    collections::HashMap,
    sync::{
        Arc,
        mpsc::{self, Receiver},
    },
};

use arctic_core::instances::Instance;
use arctic_core::loaders::LoaderKind;
use arctic_core::mods::discovery::{ShaderRequirement, VersionInfo};
use arctic_core::mods::{self, ProjectDetail, ProjectHit, ProjectType, packs::PackKind};
use eframe::egui::{self, RichText};
use egui_commonmark::{CommonMarkCache, CommonMarkViewer};
use egui_commonmark_backend::pulldown::parser_options;
use pulldown_cmark::{Event, Parser, Tag};

use super::{IconState, common::compact, mods_page::mod_icon};
use crate::{app::ArcticApp, art::icons::Icon, widgets};
use crate::{t, tf};
type DetailResult = Result<ProjectDetail, String>;
type VersionsResult = Result<Vec<VersionInfo>, String>;
/// Number of versions revealed at a time.
const VERSIONS_SHOWN: usize = 30;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum PreviewTab {
    Overview,
    Versions,
    Gallery,
}

pub struct Preview {
    instance_id: String,
    hit: ProjectHit,
    kind: Option<PackKind>,
    /// A modpack: installs as an instance of its own.
    modpack: bool,
    discover_kind: Option<ProjectType>,
    receiver: Receiver<DetailResult>,
    detail: Option<DetailResult>,
    versions_rx: Receiver<VersionsResult>,
    versions: Option<VersionsResult>,
    versions_shown: usize,
    /// A version tagged for another Minecraft version, waiting for "Install anyway".
    confirm_version: Option<String>,
    markdown: CommonMarkCache,
    enlarged: Option<String>,
    context: egui::Context,
    gallery: HashMap<String, IconState>,
    body: String,
    html: Arc<HashMap<String, String>>,
    tab: PreviewTab,
}

impl Drop for Preview {
    fn drop(&mut self) {
        for state in self.gallery.values() {
            if let IconState::Ready(uri) = state {
                self.context.forget_image(uri);
            }
        }
    }
}

impl Preview {
    /// Whether `url` is one of this project's gallery images. The enlarged viewer only opens
    /// for these, so an unknown or stale URL can never leave a blank full-screen overlay.
    fn has_gallery_url(&self, url: &str) -> bool {
        matches!(&self.detail, Some(Ok(d))
            if d.gallery.iter().any(|g| g.raw_url.as_deref().unwrap_or(&g.url) == url))
    }

    /// Drop the enlarged image viewer (the project page stays).
    pub(super) fn close_transient(&mut self) {
        self.enlarged = None;
    }

    pub(super) fn gallery_result(&mut self, url: String, result: Result<Arc<[u8]>, String>) {
        if !matches!(self.gallery.get(&url), Some(IconState::Loading)) {
            return;
        }
        let state = match result {
            Ok(bytes) => {
                let uri = super::icon_texture_uri(&url).replacen("modicon/", "gallery/", 1);
                self.context.include_bytes(uri.clone(), bytes);
                IconState::Ready(uri)
            }
            Err(_) => IconState::Failed,
        };
        self.gallery.insert(url, state);
    }

    fn for_instance(self, instance_id: &str) -> Option<Self> {
        (self.instance_id == instance_id).then_some(self)
    }
}

fn fetch_versions(id: String, ctx: egui::Context) -> Receiver<VersionsResult> {
    let (send, receive) = mpsc::channel();
    std::thread::spawn(move || {
        let result = mods::discovery::project_version_list(&id).map_err(|e| e.to_string());
        let _ = send.send(result);
        ctx.request_repaint();
    });
    receive
}

fn fetch(id: String, ctx: egui::Context) -> Receiver<DetailResult> {
    let (send, receive) = mpsc::channel();
    std::thread::spawn(move || {
        let result = mods::project_detail(&id).map_err(|e| e.to_string());
        let _ = send.send(result);
        ctx.request_repaint();
    });
    receive
}

/// No web view is used. HTML is converted to inert text; markdown links only
/// open HTTP(S). Inline images are represented by placeholders: gallery
/// images use our bounded, lazy, cached loader instead of arbitrary file URIs.
fn strip_inline_html(input: &str) -> String {
    // Strip HTML comments first.
    let mut no_comments = String::with_capacity(input.len());
    let mut rest = input;
    while let Some(start) = rest.find("<!--") {
        no_comments.push_str(&rest[..start]);
        if let Some(end) = rest[start + 4..].find("-->") {
            rest = &rest[start + 4 + end + 3..];
        } else {
            rest = "";
            break;
        }
    }
    no_comments.push_str(rest);

    // Walk outside fenced code blocks and sanitize inline/block HTML tags that
    // CommonMarkViewer otherwise prints verbatim (<br>, <img .../>, <center>, <details>, etc.).
    let mut out = String::with_capacity(no_comments.len());
    let mut in_fence = false;
    for raw_line in no_comments.split('\n') {
        let trimmed = raw_line.trim_start();
        if trimmed.starts_with("```") || trimmed.starts_with("~~~") {
            in_fence = !in_fence;
            out.push_str(raw_line);
            out.push('\n');
            continue;
        }
        if in_fence {
            out.push_str(raw_line);
            out.push('\n');
            continue;
        }
        // Avoid 4-space indented HTML lines turning into unintentional code blocks.
        let line = if raw_line.starts_with("    ") || raw_line.starts_with('\t') {
            let t = raw_line.trim_start();
            if t.starts_with('<') { t } else { raw_line }
        } else {
            raw_line
        };
        let mut s = line;
        while let Some(lt) = s.find('<') {
            out.push_str(&s[..lt]);
            let after = &s[lt + 1..];
            let Some(gt) = after.find('>') else {
                out.push('<');
                s = after;
                continue;
            };
            let tag_body = after[..gt].trim();
            // Only treat as HTML tag if it starts with ASCII letter or '/' (keep `<3`, `<=`, etc.).
            let is_tag = tag_body
                .as_bytes()
                .first()
                .is_some_and(|b| b.is_ascii_alphabetic() || *b == b'/');
            if !is_tag {
                out.push('<');
                s = after;
                continue;
            }
            let lower = tag_body.to_ascii_lowercase();
            let name = lower
                .trim_start_matches('/')
                .split(|c: char| c.is_ascii_whitespace() || c == '/')
                .next()
                .unwrap_or("");
            match name {
                "br" => out.push_str("  \n"),
                "hr" => out.push_str("\n---\n"),
                "p" | "div" | "center" | "details" | "summary" | "tr" | "li" | "h1" | "h2"
                | "h3" | "h4" | "h5" | "h6" => {
                    if !out.ends_with('\n') {
                        out.push('\n');
                    }
                }
                "b" | "strong" => out.push_str("**"),
                "i" | "em" => out.push('*'),
                // Strip <img>, <a>, <span>, <font>, <u>, <sub>, <sup>, etc. cleanly.
                _ => {}
            }
            s = &after[gt + 1..];
        }
        out.push_str(s);
        out.push('\n');
    }

    // Collapse runs of 3+ blank lines left behind by stripped banner/image blocks.
    let mut compact = String::with_capacity(out.len());
    let mut blanks = 0usize;
    for line in out.lines() {
        if line.trim().is_empty() {
            blanks += 1;
            if blanks <= 2 {
                compact.push('\n');
            }
        } else {
            blanks = 0;
            compact.push_str(line);
            compact.push('\n');
        }
    }
    compact
}

fn prepare_description(body: &str, cache: &mut CommonMarkCache) -> String {
    let cleaned = strip_inline_html(body);
    let mut images: Vec<std::ops::Range<usize>> = Vec::new();
    // Share the viewer's extension options so footnotes and definition lists
    // cannot hide active images or links from sanitization. The viewer below
    // leaves its optional math and heading-attribute parsing disabled.
    for (event, range) in Parser::new_ext(&cleaned, parser_options()).into_offset_iter() {
        match event {
            Event::Start(Tag::Link { dest_url, .. }) if !safe_url(&dest_url) => {
                cache.add_link_hook(dest_url.to_string());
            }
            // Start events visit outer images first. Keep only disjoint ranges
            // so replacing a nested image cannot invalidate its parent's range.
            Event::Start(Tag::Image { .. })
                if images.last().is_none_or(|outer| range.start >= outer.end) =>
            {
                images.push(range);
            }
            _ => {}
        }
    }
    let mut body = cleaned;
    for range in images.into_iter().rev() {
        body.replace_range(range, "");
    }
    body
}

/// What Esc does: `(close the project page, close only the enlarged image)`. The image
/// viewer is always dismissed first, the page only when no viewer is open.
fn escape_action(escape: bool, enlarged_open: bool) -> (bool, bool) {
    (escape && !enlarged_open, escape && enlarged_open)
}

fn safe_url(url: &str) -> bool {
    url.starts_with("https://") || url.starts_with("http://")
}

fn html_text(html: &str) -> String {
    html2text::config::plain_no_decorate()
        .string_from_read(html.as_bytes(), 100)
        .unwrap_or_default()
}

// Match the viewer's HTML-block aggregation, including blocks split into
// multiple parser events. Inline HTML is rendered as text by the viewer.
fn prepare_html(body: &str) -> HashMap<String, String> {
    let mut prepared = HashMap::new();
    let mut block = String::new();
    for event in Parser::new_ext(body, parser_options()) {
        match event {
            Event::Html(html) => block.push_str(&html),
            Event::End(pulldown_cmark::TagEnd::HtmlBlock) => {
                prepared.insert(block.clone(), html_text(&block));
                block.clear();
            }
            _ => {}
        }
    }
    prepared
}

/// What the version list hands back to the page.
struct VersionListState {
    shown: usize,
    confirm: Option<String>,
    retry: bool,
}

/// How one version relates to the instance it would go into.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum VersionFit {
    Fits,
    /// The right pack type, tagged for another Minecraft version: installs after a confirm.
    OtherGame,
    /// The wrong loader or pack type: never installed into this instance.
    Incompatible,
    /// A modpack version; it makes an instance of its own.
    NewInstance,
}

impl VersionFit {
    fn of(v: &VersionInfo, kind: ProjectType, loader: Option<LoaderKind>, game: &str) -> Self {
        let pack = matches!(
            kind,
            ProjectType::ResourcePack | ProjectType::Shader | ProjectType::DataPack
        );
        if kind == ProjectType::Modpack {
            Self::NewInstance
        } else if v.fits(kind, loader, game) {
            Self::Fits
        } else if pack && v.fits(kind, loader, "") {
            Self::OtherGame
        } else {
            Self::Incompatible
        }
    }

    fn installable(self) -> bool {
        self != Self::Incompatible
    }
}

fn preview_project_type(modpack: bool, kind: Option<PackKind>) -> ProjectType {
    match (modpack, kind) {
        (true, _) => ProjectType::Modpack,
        (_, Some(PackKind::Resource)) => ProjectType::ResourcePack,
        (_, Some(PackKind::Shader)) => ProjectType::Shader,
        _ => ProjectType::Mod,
    }
}

/// Fitting versions first, then those tagged for another game version, then the rest;
/// the API's newest-first order is kept within each group.
fn ordered_versions<'a>(
    versions: &'a [VersionInfo],
    kind: ProjectType,
    loader: Option<LoaderKind>,
    game: &str,
) -> Vec<(&'a VersionInfo, VersionFit)> {
    let mut ordered: Vec<_> = versions
        .iter()
        .map(|v| (v, VersionFit::of(v, kind, loader, game)))
        .collect();
    ordered.sort_by_key(|(_, fit)| match fit {
        VersionFit::Fits | VersionFit::NewInstance => 0,
        VersionFit::OtherGame => 1,
        VersionFit::Incompatible => 2,
    });
    ordered
}

/// "1.20.1, 1.20.2" or, for long lists, the first and last ("1.16 – 1.21.4").
pub(super) fn short_game_list(games: &[String]) -> String {
    match games {
        [first, .., last] if games.len() > 3 => format!("{first} – {last}"),
        _ => games.join(", "),
    }
}

/// The small line under a version: channel, game versions, loaders, date, shader needs.
fn version_details(v: &VersionInfo, kind: ProjectType) -> String {
    let mut parts = vec![
        v.version_type.clone(),
        short_game_list(&v.game_versions),
        v.loaders.join(", "),
        v.date.chars().take(10).collect(),
    ];
    if kind == ProjectType::Shader {
        match v.shader_requirement() {
            Some(ShaderRequirement::Iris) => parts.push("Iris".into()),
            Some(ShaderRequirement::OptiFineFormat) => parts.push("OptiFine".into()),
            None => {}
        }
    }
    parts.retain(|p| !p.is_empty());
    parts.join(" · ")
}

impl ArcticApp {
    pub(super) fn open_project_preview(
        &mut self,
        ctx: &egui::Context,
        hit: ProjectHit,
        kind: Option<PackKind>,
    ) {
        let Some(instance_id) = self.inst.open.clone() else {
            return;
        };
        self.open_project_preview_in(ctx, instance_id, hit, kind, false);
    }

    /// The project page, installing into `instance_id` (`modpack`: as a new instance instead).
    pub(super) fn open_project_preview_in(
        &mut self,
        ctx: &egui::Context,
        instance_id: String,
        hit: ProjectHit,
        kind: Option<PackKind>,
        modpack: bool,
    ) {
        self.inst.preview = Some(Preview {
            instance_id,
            receiver: fetch(hit.project_id.clone(), ctx.clone()),
            versions_rx: fetch_versions(hit.project_id.clone(), ctx.clone()),
            versions: None,
            versions_shown: VERSIONS_SHOWN,
            confirm_version: None,
            modpack,
            discover_kind: None,
            hit,
            kind,
            detail: None,
            markdown: CommonMarkCache::default(),
            enlarged: None,
            context: ctx.clone(),
            gallery: HashMap::new(),
            body: String::new(),
            html: Arc::default(),
            tab: PreviewTab::Overview,
        });
    }

    pub(super) fn open_discover_project(
        &mut self,
        ctx: &egui::Context,
        target: &Instance,
        hit: &ProjectHit,
        project_type: ProjectType,
        pack: Option<PackKind>,
    ) {
        self.open_project_preview_in(ctx, target.id.clone(), hit.clone(), pack, false);
        if let Some(preview) = &mut self.inst.preview {
            preview.discover_kind = Some(project_type);
        }
    }

    pub(super) fn project_preview(&mut self, ctx: &egui::Context, instance: &Instance) {
        // Also makes real API previews reproducible with the existing devshot tool.
        if crate::devshot::enabled()
            && self.inst.preview.is_none()
            && let Ok(id) = std::env::var("ARCTIC_DEVSHOT_PROJECT")
        {
            // Consume once, without changing the process environment.
            let key = egui::Id::new("devshot_project_opened");
            if !ctx.data(|d| d.get_temp::<bool>(key).unwrap_or(false)) {
                ctx.data_mut(|d| d.insert_temp(key, true));
                self.open_project_preview(
                    ctx,
                    ProjectHit {
                        project_id: id.clone(),
                        slug: id.clone(),
                        title: id,
                        description: String::new(),
                        author: std::env::var("ARCTIC_DEVSHOT_AUTHOR").unwrap_or_default(),
                        downloads: 0,
                        follows: 0,
                        icon_url: None,
                        featured_gallery: None,
                        categories: vec![],
                        game_versions: vec![],
                    },
                    std::env::var("ARCTIC_DEVSHOT_KIND")
                        .ok()
                        .map(|_| PackKind::Shader),
                );
            }
        }
        // A preview belongs to the instance that opened it, even when navigation
        // leaves it in global UI state. Discard it before rendering install actions.
        let Some(mut preview) = self
            .inst
            .preview
            .take()
            .and_then(|preview| preview.for_instance(&instance.id))
        else {
            return;
        };
        if preview.detail.is_none() {
            match preview.receiver.try_recv() {
                Ok(result) => {
                    if let Ok(detail) = &result {
                        preview.body = prepare_description(&detail.body, &mut preview.markdown);
                        preview.html = Arc::new(prepare_html(&preview.body));
                    }
                    preview.detail = Some(result);
                }
                Err(mpsc::TryRecvError::Disconnected) => {
                    preview.detail = Some(Err(
                        t!("instances.project_request_stopped_please_retry").into()
                    ))
                }
                Err(mpsc::TryRecvError::Empty) => {}
            }
        }
        if preview.versions.is_none() {
            match preview.versions_rx.try_recv() {
                Ok(result) => {
                    if let (Some(kind), Ok(versions)) = (preview.discover_kind, &result) {
                        self.inst.hub.installed.remember_versions(
                            kind,
                            &preview.hit.project_id,
                            versions,
                        );
                        ctx.request_repaint();
                    }
                    preview.versions = Some(result);
                }
                Err(mpsc::TryRecvError::Disconnected) => {
                    preview.versions = Some(Err(t!(
                        "instances.project_request_stopped_please_retry"
                    )
                    .into()))
                }
                Err(mpsc::TryRecvError::Empty) => {}
            }
        }
        let p = self.palette();
        let escape = ctx.input_mut(|i| i.consume_key(egui::Modifiers::NONE, egui::Key::Escape));
        if preview
            .enlarged
            .as_deref()
            .is_some_and(|url| !preview.has_gallery_url(url))
        {
            preview.enlarged = None;
        }
        let (mut close, close_enlarged) = escape_action(escape, preview.enlarged.is_some());
        if close_enlarged {
            preview.enlarged = None;
        }
        let modal = egui::Modal::new(egui::Id::new(("project_preview", &preview.hit.project_id)))
            .frame(super::dialog_frame(p))
            .show(ctx, |ui| {
                let modal_w = (ctx.content_rect().width() - 120.0).clamp(320.0, 1080.0);
                ui.set_min_width(modal_w);
                ui.set_max_width(modal_w);
                ui.horizontal(|ui| {
                    close |= widgets::button(
                        ui,
                        p,
                        Some(Icon::ChevronLeft),
                        t!("instances.back_to_results"),
                        false,
                    )
                    .clicked();
                    ui.label(
                        RichText::new(t!("instances.project_preview_esc_to_close"))
                            .small()
                            .color(p.muted),
                    );
                });
                let detail = preview.detail.as_ref().and_then(|r| r.as_ref().ok());
                let title = detail.map_or(preview.hit.title.as_str(), |d| d.title.as_str());
                ui.horizontal(|ui| {
                    mod_icon(
                        ui,
                        self,
                        detail
                            .and_then(|d| d.icon_url.as_deref())
                            .or(preview.hit.icon_url.as_deref()),
                    );
                    ui.vertical(|ui| {
                        ui.set_max_width((ui.available_width() - 120.0).max(100.0));
                        ui.heading(title);
                        // Packs opened from the installed list have no author to show.
                        if !preview.hit.author.trim().is_empty() {
                            ui.label(
                                RichText::new(tf!("common.by_author", author = preview.hit.author))
                                    .color(p.muted),
                            );
                        }
                        ui.label(tf!(
                            "instances.downloads_2",
                            value = compact(detail.map_or(preview.hit.downloads, |d| d.downloads))
                        ));
                        ui.label(
                            RichText::new(tf!(
                                "instances.hub.follows",
                                compact =
                                    compact(detail.map_or(preview.hit.follows, |d| d.followers))
                            ))
                            .color(p.muted),
                        );
                        if preview.kind == Some(PackKind::Shader)
                            && let Some(note) = self.shader_note(instance)
                        {
                            ui.label(RichText::new(note).small().color(p.accent));
                        }
                        if preview.kind.is_some()
                            && preview.hit.is_incompatible(&self.pack_game(instance))
                        {
                            ui.label(RichText::new(t!("instances.incompatible")).color(p.error))
                                .on_hover_text(tf!(
                                    "instances.no_file_is_tagged_for_minecraft_you_can_2",
                                    pack_game = self.pack_game(instance)
                                ));
                        }
                    });
                    let busy = if preview.modpack {
                        self.inst.pack_installing.is_some()
                    } else {
                        match preview.kind {
                            Some(_) => self.inst.packs.installing.contains(&preview.hit.project_id),
                            None => self.inst.installing.contains(&preview.hit.project_id),
                        }
                    };
                    let vanilla_mods = preview.discover_kind.is_none()
                        && !preview.modpack
                        && preview.kind.is_none()
                        && instance.loader.kind().is_none();
                    let installed = preview.discover_kind.is_none()
                        && preview.kind.is_none()
                        && !preview.modpack
                        && self
                            .inst
                            .mod_scans
                            .get(&instance.id)
                            .and_then(|s| s.data.as_ref())
                            .is_some_and(|data| {
                                data.files.iter().any(|f| {
                                    f.tracked
                                        .as_ref()
                                        .is_some_and(|m| m.project_id == preview.hit.project_id)
                                })
                            });
                    if installed {
                        ui.label(RichText::new(t!("instances.installed")).color(p.accent));
                    } else if busy {
                        ui.spinner();
                        ui.label(t!("instances.installing"));
                    } else {
                        let button = ui
                            .add_enabled_ui(
                                !vanilla_mods
                                    && (preview.discover_kind.is_none()
                                        || self.inst.content.progress.is_none()),
                                |ui| {
                                    widgets::button(
                                        ui,
                                        p,
                                        Some(Icon::Plus),
                                        t!("instances.install"),
                                        true,
                                    )
                                },
                            )
                            .inner;
                        let clicked = if vanilla_mods {
                            button.on_disabled_hover_text(t!("instances.hub.vanilla_has_no_mods"));
                            false
                        } else {
                            button.clicked()
                        };
                        if clicked {
                            if let Some(kind) = preview.discover_kind {
                                self.pick_single_content(ctx, kind, &preview.hit, None, instance);
                            } else if preview.modpack {
                                self.inst.pack_installing = Some(preview.hit.project_id.clone());
                                self.inst.install_progress = None;
                                self.tasks
                                    .install_modpack(preview.hit.project_id.clone(), None);
                            } else if let Some(kind) = preview.kind {
                                self.inst
                                    .packs
                                    .installing
                                    .insert(preview.hit.project_id.clone());
                                self.tasks.pack_install(
                                    instance.clone(),
                                    kind,
                                    preview.hit.project_id.clone(),
                                    self.pack_game(instance),
                                );
                            } else {
                                self.inst.installing.insert(preview.hit.project_id.clone());
                                self.tasks.mod_install(
                                    instance.clone(),
                                    preview.hit.project_id.clone(),
                                    None,
                                );
                            }
                        }
                    }
                    if preview.modpack
                        && widgets::button(ui, p, None, t!("instances.view_mods"), false).clicked()
                    {
                        self.open_pack_preview(&preview.hit.project_id, &preview.hit.title, None);
                    }
                });
                ui.add_space(6.0);
                ui.horizontal(|ui| {
                    for (tab, label) in [
                        (PreviewTab::Overview, t!("instances.preview.overview")),
                        (PreviewTab::Versions, t!("instances.versions")),
                        (PreviewTab::Gallery, t!("instances.gallery")),
                    ] {
                        if ui.selectable_label(preview.tab == tab, label).clicked() {
                            preview.tab = tab;
                        }
                    }
                });
                ui.separator();
                let scroll_h = (ctx.content_rect().height() - 360.0).clamp(240.0, 620.0);
                egui::ScrollArea::vertical()
                    .id_salt((
                        "project_content",
                        &preview.hit.project_id,
                        preview.tab as u8,
                    ))
                    .auto_shrink([false, false])
                    .max_height(scroll_h)
                    .min_scrolled_height(scroll_h)
                    .show(ui, |ui| {
                        ui.set_min_width(ui.available_width());
                        ui.set_min_height(scroll_h);
                        match preview.tab {
                            PreviewTab::Versions => {
                                let list = self.project_version_list(ui, &preview, instance);
                                preview.versions_shown = list.shown;
                                preview.confirm_version = list.confirm;
                                if list.retry {
                                    preview.versions_rx =
                                        fetch_versions(preview.hit.project_id.clone(), ctx.clone());
                                    preview.versions = None;
                                }
                            }
                            PreviewTab::Overview => match &preview.detail {
                                None => {
                                    ui.spinner();
                                    ui.label(t!("instances.loading_project_from_modrinth"));
                                }
                                Some(Err(error)) => {
                                    ui.colored_label(p.error, error);
                                    if ui.button(t!("instances.retry")).clicked() {
                                        preview.receiver =
                                            fetch(preview.hit.project_id.clone(), ctx.clone());
                                        preview.detail = None;
                                    }
                                }
                                Some(Ok(detail)) => {
                                    if !detail.gallery.is_empty() {
                                        let count = detail.gallery.len().min(2);
                                        let cols = count.max(1);
                                        let avail = ui.available_width();
                                        let thumb_w = ((avail - 12.0 * (cols as f32 - 1.0))
                                            / cols as f32)
                                            .max(160.0);
                                        ui.horizontal_top(|ui| {
                                            for image in detail.gallery.iter().take(2) {
                                                let url =
                                                    image.raw_url.as_deref().unwrap_or(&image.url);
                                                ui.allocate_ui_with_layout(
                                                    egui::vec2(thumb_w, 210.0),
                                                    egui::Layout::top_down(egui::Align::Center),
                                                    |ui| {
                                                        if self
                                                            .preview_image(
                                                                ui,
                                                                &mut preview.gallery,
                                                                url,
                                                                200.0,
                                                            )
                                                            .clicked()
                                                        {
                                                            preview.enlarged = Some(url.to_owned());
                                                        }
                                                    },
                                                );
                                            }
                                        });
                                        if detail.gallery.len() > 2 {
                                            ui.add_space(4.0);
                                            if widgets::button(
                                                ui,
                                                p,
                                                None,
                                                &tf!(
                                                    "instances.preview.view_all_gallery",
                                                    count = detail.gallery.len()
                                                ),
                                                false,
                                            )
                                            .clicked()
                                            {
                                                preview.tab = PreviewTab::Gallery;
                                            }
                                        }
                                        ui.add_space(6.0);
                                        ui.separator();
                                    }
                                    ui.heading(t!("instances.about_this_project"));
                                    let prepared_html = Arc::clone(&preview.html);
                                    let render_html = move |ui: &mut egui::Ui, html: &str| {
                                        ui.label(
                                            prepared_html
                                                .get(html)
                                                .map(String::as_str)
                                                .unwrap_or_default(),
                                        );
                                    };
                                    CommonMarkViewer::new()
                                        .render_html_fn(Some(&render_html))
                                        .show(ui, &mut preview.markdown, &preview.body);
                                    ui.add_space(8.0);
                                    ui.separator();
                                    ui.label(
                                        RichText::new(t!("instances.supported_minecraft_versions"))
                                            .strong(),
                                    );
                                    ui.label(detail.game_versions.join(", "));
                                    ui.label(
                                        RichText::new(t!("instances.loaders_platforms")).strong(),
                                    );
                                    ui.label(detail.loaders.join(", "));
                                    if !detail.categories.is_empty() {
                                        ui.label(
                                            RichText::new(t!("instances.hub.categories")).strong(),
                                        );
                                        ui.label(
                                            detail
                                                .categories
                                                .iter()
                                                .map(|c| mods::discovery::pretty_name(c))
                                                .collect::<Vec<_>>()
                                                .join(", "),
                                        );
                                    }
                                }
                            },
                            PreviewTab::Gallery => match &preview.detail {
                                None => {
                                    ui.spinner();
                                    ui.label(t!("instances.loading_project_from_modrinth"));
                                }
                                Some(Err(error)) => {
                                    ui.colored_label(p.error, error);
                                    if ui.button(t!("instances.retry")).clicked() {
                                        preview.receiver =
                                            fetch(preview.hit.project_id.clone(), ctx.clone());
                                        preview.detail = None;
                                    }
                                }
                                Some(Ok(detail)) => {
                                    if detail.gallery.is_empty() {
                                        ui.label(
                                        RichText::new(t!(
                                            "instances.this_project_has_no_gallery_screenshots_yet"
                                        ))
                                        .color(p.muted),
                                    );
                                    }
                                    for image in &detail.gallery {
                                        let url = image.raw_url.as_deref().unwrap_or(&image.url);
                                        if self
                                            .preview_image(ui, &mut preview.gallery, url, 360.0)
                                            .clicked()
                                        {
                                            preview.enlarged = Some(url.to_owned());
                                        }
                                        if let Some(title) = &image.title {
                                            ui.label(RichText::new(title).strong());
                                        }
                                        if let Some(description) = &image.description {
                                            ui.label(description);
                                        }
                                        ui.add_space(8.0);
                                    }
                                }
                            },
                        }
                    });
            });
        if preview.enlarged.is_none() && modal.should_close() {
            close = true;
        }
        if let Some(url) = preview.enlarged.clone() {
            let enlarged_modal = egui::Modal::new(egui::Id::new("gallery_enlarged"))
                .frame(super::dialog_frame(p))
                .show(ctx, |ui| {
                    let screen = ctx.content_rect();
                    ui.set_width((screen.width() - 90.0).max(280.0));
                    // The way out comes first, outside the image, so it is always on screen.
                    if ui.button(t!("instances.back_to_preview_esc")).clicked() {
                        preview.enlarged = None;
                    }
                    let height = (screen.height() - 150.0).max(200.0);
                    let image = egui::ScrollArea::vertical()
                        .max_height(height)
                        .auto_shrink([false, true])
                        .show(ui, |ui| {
                            self.preview_image(ui, &mut preview.gallery, &url, height)
                        })
                        .inner;
                    // A click on the picture itself also closes the viewer.
                    if image.clicked() {
                        preview.enlarged = None;
                    }
                });
            // This modal is the newest, so it must be the top one, whatever the frame order.
            ctx.move_to_top(enlarged_modal.response.layer_id);
            if enlarged_modal.should_close() {
                preview.enlarged = None;
            }
        }
        if !close {
            self.inst.preview = Some(preview);
        }
    }

    /// The project's versions, those that fit the target instance first and marked. Any of
    /// them can be installed: a mod only when it fits, a pack tagged for another Minecraft
    /// version after the player confirms it, a modpack always (it makes its own instance).
    fn project_version_list(
        &mut self,
        ui: &mut egui::Ui,
        preview: &Preview,
        instance: &Instance,
    ) -> VersionListState {
        let p = self.palette();
        let mut state = VersionListState {
            shown: preview.versions_shown,
            confirm: preview.confirm_version.clone(),
            retry: false,
        };
        ui.label(RichText::new(t!("instances.hub.versions")).strong());
        let versions = match &preview.versions {
            None => {
                ui.spinner();
                return state;
            }
            Some(Err(e)) => {
                ui.colored_label(p.error, e);
                state.retry = ui.button(t!("instances.retry")).clicked();
                return state;
            }
            Some(Ok(v)) if v.is_empty() => {
                ui.label(RichText::new(t!("instances.hub.no_versions")).color(p.muted));
                return state;
            }
            Some(Ok(v)) => v,
        };
        let kind = preview
            .discover_kind
            .unwrap_or_else(|| preview_project_type(preview.modpack, preview.kind));
        let (loader, game) = if preview.modpack {
            (None, String::new())
        } else {
            (instance.loader.kind(), self.pack_game(instance))
        };
        if !preview.modpack {
            ui.label(tf!(
                "instances.hub.version_target",
                name = instance.name,
                game = game
            ));
            let hint = if preview.discover_kind.is_some() {
                t!("instances.hub.choose_instance")
            } else if preview.kind.is_some() {
                t!("instances.hub.other_game_needs_confirm")
            } else {
                t!("instances.hub.incompatible_blocked")
            };
            ui.label(RichText::new(hint).small().color(p.muted));
        }
        let busy = if preview.discover_kind.is_some() && self.inst.content.progress.is_some() {
            true
        } else if preview.modpack {
            self.inst.pack_installing.is_some()
        } else if preview.kind.is_some() {
            self.inst.packs.installing.contains(&preview.hit.project_id)
        } else {
            self.inst.installing.contains(&preview.hit.project_id)
        };
        let mut chosen: Option<(String, VersionFit)> = None;
        for (v, fit) in ordered_versions(versions, kind, loader, &game)
            .into_iter()
            .take(preview.versions_shown)
        {
            let confirming = state.confirm.as_deref() == Some(v.id.as_str());
            ui.horizontal(|ui| {
                match fit {
                    VersionFit::Fits => {
                        ui.label(RichText::new("✔").color(p.accent))
                            .on_hover_text(tf!("instances.hub.fits", name = instance.name));
                    }
                    VersionFit::OtherGame => {
                        ui.label(
                            RichText::new(t!("instances.hub.other_game"))
                                .small()
                                .color(p.warn),
                        );
                    }
                    VersionFit::Incompatible => {
                        ui.label(
                            RichText::new(t!("instances.incompatible"))
                                .small()
                                .color(p.error),
                        );
                    }
                    VersionFit::NewInstance => {}
                }
                ui.label(RichText::new(&v.number).strong().color(p.text));
                ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
                    let install = ui
                        .add_enabled_ui(
                            !busy
                                && (fit.installable() || preview.discover_kind.is_some())
                                && !confirming,
                            |ui| {
                                widgets::button(
                                    ui,
                                    p,
                                    Some(Icon::Plus),
                                    t!("instances.install"),
                                    false,
                                )
                            },
                        )
                        .inner;
                    let install =
                        if fit == VersionFit::Incompatible && preview.discover_kind.is_none() {
                            install.on_disabled_hover_text(t!("instances.hub.incompatible_blocked"))
                        } else {
                            install
                        };
                    if install.clicked() {
                        if fit == VersionFit::OtherGame && preview.discover_kind.is_none() {
                            state.confirm = Some(v.id.clone());
                        } else {
                            chosen = Some((v.id.clone(), fit));
                        }
                    }
                });
            });
            ui.label(
                RichText::new(version_details(v, kind))
                    .small()
                    .color(p.muted),
            );
            if confirming {
                ui.horizontal_wrapped(|ui| {
                    ui.label(
                        RichText::new(tf!(
                            "instances.hub.other_game_warning",
                            versions = short_game_list(&v.game_versions),
                            game = game
                        ))
                        .color(p.warn),
                    );
                    if ui
                        .add_enabled(!busy, egui::Button::new(t!("instances.hub.install_anyway")))
                        .clicked()
                    {
                        chosen = Some((v.id.clone(), VersionFit::OtherGame));
                    }
                    if ui.button(t!("instances.cancel")).clicked() {
                        state.confirm = None;
                    }
                });
            }
        }
        if versions.len() > preview.versions_shown
            && ui.button(t!("instances.hub.show_more_versions")).clicked()
        {
            state.shown += VERSIONS_SHOWN;
        }
        if let Some((version_id, fit)) = chosen {
            state.confirm = None;
            self.inst.install_progress = None;
            if let Some(kind) = preview.discover_kind {
                self.pick_single_content(ui.ctx(), kind, &preview.hit, Some(version_id), instance);
            } else if preview.modpack {
                self.inst.pack_installing = Some(preview.hit.project_id.clone());
                self.tasks
                    .install_modpack(preview.hit.project_id.clone(), Some(version_id));
            } else if let Some(pack) = preview.kind {
                self.inst
                    .packs
                    .installing
                    .insert(preview.hit.project_id.clone());
                self.tasks.pack_install_version(
                    instance.clone(),
                    pack,
                    preview.hit.project_id.clone(),
                    game,
                    version_id,
                    fit == VersionFit::OtherGame,
                );
            } else {
                self.inst.installing.insert(preview.hit.project_id.clone());
                self.tasks.mod_install_version(
                    instance.clone(),
                    preview.hit.project_id.clone(),
                    version_id,
                );
            }
        }
        state
    }

    fn preview_image(
        &mut self,
        ui: &mut egui::Ui,
        gallery: &mut HashMap<String, IconState>,
        url: &str,
        height: f32,
    ) -> egui::Response {
        let size = egui::vec2(ui.available_width(), height);
        let (rect, response) = ui.allocate_exact_size(size, egui::Sense::click());
        if !ui.is_rect_visible(rect) {
            return response;
        }
        if !safe_url(url) {
            ui.put(rect, egui::Label::new("Image URL unavailable"));
            return response;
        }
        match gallery.get(url).cloned() {
            Some(IconState::Ready(uri)) => ui
                .put(
                    rect,
                    egui::Image::new(uri)
                        .max_size(size)
                        .corner_radius(8)
                        .sense(egui::Sense::click()),
                )
                .on_hover_text(t!("instances.click_to_enlarge")),
            Some(IconState::Failed) => {
                ui.put(rect, egui::Label::new("Screenshot unavailable"));
                response
            }
            state => {
                if state.is_none() {
                    gallery.insert(url.to_owned(), IconState::Loading);
                    self.tasks.mod_gallery_image(url.to_owned());
                }
                ui.put(rect, egui::Spinner::new());
                response
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn info(id: &str, games: &[&str], loaders: &[&str]) -> VersionInfo {
        VersionInfo {
            id: id.into(),
            number: id.into(),
            name: id.into(),
            version_type: "release".into(),
            date: "2025-03-04T10:00:00Z".into(),
            downloads: 0,
            game_versions: games.iter().map(|g| g.to_string()).collect(),
            loaders: loaders.iter().map(|l| l.to_string()).collect(),
            file_name: Some("content.zip".into()),
            file_sha1: None,
        }
    }

    #[test]
    fn mod_versions_fit_only_on_the_instance_loader_and_game() {
        let fabric = Some(LoaderKind::Fabric);
        let fit = |v: &VersionInfo, loader| VersionFit::of(v, ProjectType::Mod, loader, "1.21.4");
        assert_eq!(
            fit(&info("a", &["1.21.4"], &["fabric"]), fabric),
            VersionFit::Fits
        );
        // Mods never go in on the wrong game version or loader, nor into Vanilla.
        let old = info("b", &["1.20.1"], &["fabric"]);
        assert_eq!(fit(&old, fabric), VersionFit::Incompatible);
        let forge = info("c", &["1.21.4"], &["forge"]);
        assert_eq!(fit(&forge, fabric), VersionFit::Incompatible);
        let any = info("d", &["1.21.4"], &["fabric"]);
        assert_eq!(fit(&any, None), VersionFit::Incompatible);
        assert!(!VersionFit::Incompatible.installable());
    }

    #[test]
    fn pack_versions_for_another_game_need_a_confirm_and_wrong_types_are_blocked() {
        let shader = |v: &VersionInfo| VersionFit::of(v, ProjectType::Shader, None, "1.21.4");
        assert_eq!(shader(&info("a", &["1.21.4"], &["iris"])), VersionFit::Fits);
        let old = info("b", &["1.20.1"], &["optifine"]);
        assert_eq!(shader(&old), VersionFit::OtherGame);
        assert!(VersionFit::OtherGame.installable());
        let canvas = info("c", &["1.21.4"], &["canvas"]);
        assert_eq!(shader(&canvas), VersionFit::Incompatible);
        let pack = |v: &VersionInfo| VersionFit::of(v, ProjectType::ResourcePack, None, "1.21.4");
        assert_eq!(
            pack(&info("d", &["1.8.9"], &["minecraft"])),
            VersionFit::OtherGame
        );
        assert_eq!(
            pack(&info("e", &["1.21.4"], &["iris"])),
            VersionFit::Incompatible
        );
    }

    #[test]
    fn modpack_versions_always_install_as_a_new_instance() {
        let v = info("a", &["1.12.2"], &["forge"]);
        let fit = VersionFit::of(&v, ProjectType::Modpack, None, "");
        assert_eq!(fit, VersionFit::NewInstance);
        assert!(fit.installable());
        assert_eq!(preview_project_type(true, None), ProjectType::Modpack);
        assert_eq!(
            preview_project_type(false, Some(PackKind::Shader)),
            ProjectType::Shader
        );
        assert_eq!(
            preview_project_type(false, Some(PackKind::Resource)),
            ProjectType::ResourcePack
        );
        assert_eq!(preview_project_type(false, None), ProjectType::Mod);
    }

    #[test]
    fn versions_order_fitting_first_and_keep_newest_first_within_groups() {
        let versions = [
            info("new-old-game", &["1.20.1"], &["minecraft"]),
            info("wrong-type", &["1.21.4"], &["iris"]),
            info("new-fit", &["1.21.4"], &["minecraft"]),
            info("old-fit", &["1.21.4"], &["minecraft"]),
            info("old-old-game", &["1.19"], &["minecraft"]),
        ];
        let ids: Vec<_> = ordered_versions(&versions, ProjectType::ResourcePack, None, "1.21.4")
            .into_iter()
            .map(|(v, _)| v.id.as_str())
            .collect();
        assert_eq!(
            ids,
            [
                "new-fit",
                "old-fit",
                "new-old-game",
                "old-old-game",
                "wrong-type"
            ]
        );
    }

    #[test]
    fn version_details_shorten_long_game_lists_and_name_the_shader_loader() {
        let games = ["1.20", "1.20.1", "1.21", "1.21.4"];
        let v = info("a", &games, &["optifine"]);
        assert_eq!(
            version_details(&v, ProjectType::Shader),
            "release · 1.20 – 1.21.4 · optifine · 2025-03-04 · OptiFine"
        );
        let short = info("b", &["1.21.4"], &[]);
        assert_eq!(
            version_details(&short, ProjectType::Mod),
            "release · 1.21.4 · 2025-03-04"
        );
        assert_eq!(
            short_game_list(&["1.8.9".into(), "1.9".into()]),
            "1.8.9, 1.9"
        );
    }

    fn preview_fixture() -> Preview {
        let (_, receiver) = mpsc::channel();
        Preview {
            instance_id: "instance-a".into(),
            hit: ProjectHit {
                project_id: "project".into(),
                slug: "project".into(),
                title: "Project".into(),
                description: String::new(),
                author: String::new(),
                downloads: 0,
                follows: 0,
                icon_url: None,
                featured_gallery: None,
                categories: vec![],
                game_versions: vec![],
            },
            kind: None,
            modpack: false,
            versions_rx: mpsc::channel().1,
            versions: None,
            versions_shown: VERSIONS_SHOWN,
            confirm_version: None,
            receiver,
            detail: None,
            markdown: CommonMarkCache::default(),
            enlarged: None,
            context: egui::Context::default(),
            gallery: HashMap::new(),
            body: String::new(),
            html: Arc::default(),
            tab: PreviewTab::Overview,
            discover_kind: None,
        }
    }

    #[test]
    fn escape_closes_the_viewer_before_the_page() {
        assert_eq!(escape_action(true, true), (false, true));
        assert_eq!(escape_action(true, false), (true, false));
        assert_eq!(escape_action(false, true), (false, false));
        assert_eq!(escape_action(false, false), (false, false));
    }

    #[test]
    fn enlarged_viewer_only_opens_for_known_gallery_urls() {
        let mut preview = preview_fixture();
        assert!(!preview.has_gallery_url("https://example.com/a.png"));
        preview.detail = Some(Err("offline".into()));
        assert!(!preview.has_gallery_url("https://example.com/a.png"));
    }

    #[test]
    fn closing_transient_overlays_drops_the_viewer_only() {
        let mut preview = preview_fixture();
        preview.enlarged = Some("https://example.com/a.png".into());
        preview.close_transient();
        assert!(preview.enlarged.is_none());
    }

    #[test]
    fn gallery_cache_is_released_on_drop_and_reopening_can_reload() {
        let mut preview = preview_fixture();
        let ctx = preview.context.clone();
        let url = "https://example.com/screenshot.png".to_owned();
        preview.gallery.insert(url.clone(), IconState::Loading);
        preview.gallery_result(url.clone(), Ok([1, 2, 3].into()));
        let IconState::Ready(uri) = preview.gallery.get(&url).unwrap() else {
            panic!("image not ready")
        };
        let uri = uri.clone();
        assert!(ctx.try_load_bytes(&uri).is_ok());
        drop(preview);
        assert!(ctx.try_load_bytes(&uri).is_err());
        let mut reopened = preview_fixture();
        reopened.gallery_result(url.clone(), Ok([4, 5, 6].into()));
        assert!(!reopened.gallery.contains_key(&url));
        assert!(ctx.try_load_bytes(&uri).is_err());
        reopened.gallery.insert(url.clone(), IconState::Loading);
        reopened.gallery_result(url, Ok([4, 5, 6].into()));
        assert!(reopened.context.try_load_bytes(&uri).is_ok());
    }

    #[test]
    fn back_drops_preview_and_gallery_before_leaving_instance() {
        let mut preview = preview_fixture();
        let ctx = preview.context.clone();
        let url = "https://example.com/screenshot.png".to_owned();
        preview.gallery.insert(url.clone(), IconState::Loading);
        preview.gallery_result(url.clone(), Ok([1, 2, 3].into()));
        let IconState::Ready(uri) = preview.gallery.get(&url).unwrap() else {
            panic!("image not ready")
        };
        let uri = uri.clone();
        let mut inst = super::super::InstancesUi {
            open: Some("instance-a".into()),
            preview: Some(preview),
            ..Default::default()
        };

        assert!(ctx.try_load_bytes(&uri).is_ok());
        assert!(inst.go_back(false));
        assert!(inst.preview.is_none());
        assert!(ctx.try_load_bytes(&uri).is_err());
        assert_eq!(inst.open.as_deref(), Some("instance-a"));
        assert!(inst.go_back(false));
        assert!(inst.open.is_none());
        inst.open = Some("instance-a".into());
        assert!(inst.preview.is_none());
    }

    #[test]
    fn discover_back_keeps_open_instance() {
        let mut inst = super::super::InstancesUi {
            open: Some("instance-a".into()),
            preview: Some(preview_fixture()),
            ..Default::default()
        };
        assert!(inst.go_back(true));
        assert!(inst.preview.is_none());
        assert!(!inst.go_back(true));
        assert_eq!(inst.open.as_deref(), Some("instance-a"));
    }

    #[test]
    fn preview_cannot_move_to_another_instance_after_navigation() {
        let preview = preview_fixture().for_instance("instance-a").unwrap();
        assert!(preview.for_instance("instance-b").is_none());
    }

    #[test]
    fn html_blocks_are_prepared_as_the_viewer_aggregates_them() {
        let html = "<div>\n<p>Hello</p>\n<p>World</p>\n</div>\n";
        let prepared = prepare_html(html);
        let text = prepared.get(html).unwrap();
        assert!(text.contains("Hello"));
        assert!(text.contains("World"));
    }

    #[test]
    fn nested_images_replace_only_disjoint_outermost_ranges() {
        let mut cache = CommonMarkCache::default();
        for image in [
            "![![x](https://example.com/verylongimagepath)](b)",
            "![![![x](https://example.com/verylongimagepath)](b)](c)",
            "![before ![x](https://example.com/verylongimagepath) after](b)",
        ] {
            let body = format!("é {image}![next](https://example.com/next) end");
            assert_eq!(prepare_description(&body, &mut cache).trim(), "é  end");
        }
    }

    #[test]
    fn extension_content_cannot_bypass_image_and_link_restrictions() {
        for body in [
            "Reference[^note]\n\n[^note]: footnote\n\n    ![secret](file:///secret) [open](customprotocol:payload)",
            "Term\n: ![secret](file:///secret) [open](customprotocol:payload)",
            "| Content |\n| --- |\n| ![secret](file:///secret) [open](customprotocol:payload) |",
            "- [ ] ~~![secret](file:///secret) [open](customprotocol:payload)~~",
        ] {
            let mut cache = CommonMarkCache::default();
            let prepared = prepare_description(body, &mut cache);
            assert!(!prepared.contains("![secret]"));
            assert!(!prepared.contains("file:///secret"));
            assert!(cache.get_link_hook("customprotocol:payload").is_some());
            for event in Parser::new_ext(&prepared, parser_options()) {
                match event {
                    Event::Start(Tag::Image { .. }) => panic!("image survived: {prepared}"),
                    Event::Start(Tag::Link { dest_url, .. }) if !safe_url(&dest_url) => {
                        assert!(cache.get_link_hook(&dest_url).is_some());
                    }
                    _ => {}
                }
            }
        }
    }

    #[test]
    fn untrusted_descriptions_cannot_open_files_or_run_scripts() {
        let mut cache = CommonMarkCache::default();
        let body = prepare_description(
            "# Hello\n[bad](javascript:alert) [local](file:///etc/passwd) ![secret](file:///secret)\n**bold**",
            &mut cache,
        );
        assert!(!body.contains("file:///secret"));
        assert!(body.contains("**bold**"));
        assert!(cache.get_link_hook("javascript:alert").is_some());
        assert!(cache.get_link_hook("file:///etc/passwd").is_some());
        let html = html_text("<h1>Hello</h1><script>alert('secret')</script><p>World</p>");
        assert!(html.contains("Hello"));
        assert!(html.contains("World"));
        assert!(!html.contains("secret"));
    }
}
