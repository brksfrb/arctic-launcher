//! Discover content from Modrinth, with per-section filters and paginated results.

use std::collections::{BTreeSet, HashSet};
use std::sync::Arc;

use arctic_core::instances::Instance;
use arctic_core::loaders::LoaderKind;
use arctic_core::mods::discovery::{self, ShaderLoader, Tags};
use arctic_core::mods::iris_auto;
use arctic_core::mods::packs::PackKind;
use arctic_core::mods::{Environment, ProjectHit, ProjectType, SearchQuery, SortBy};
use eframe::egui::{self, RichText};

use super::Load;
use super::common::compact;
use super::hub_cards::HubBanners;
use super::hub_installed::HubInstalled;
use super::mods_page::paint_mod_icon;
use crate::app::ArcticApp;
use crate::art::icons::Icon;
use crate::theme;
use crate::widgets;
use crate::{t, tf};

const PAGE_SIZE: usize = 20;
const FILTER_COMBO_WIDTH: f32 = 132.0;
/// Width kept free at the right of a result row for its install button and select box.
const RESULT_RESERVE: f32 = 190.0;
/// Seconds after the last keystroke before searching.
const SEARCH_DELAY: f64 = 0.35;
/// Marks the shared search state as belonging to this page.
pub(super) const SEARCH_OWNER: &str = "\0hub";

#[derive(Debug, Clone, Copy, PartialEq, Eq, Default)]
pub enum Section {
    #[default]
    Mods,
    ResourcePacks,
    Shaders,
    Modpacks,
    DataPacks,
}

impl Section {
    pub const ALL: [Section; 5] = [
        Section::Mods,
        Section::ResourcePacks,
        Section::Shaders,
        Section::Modpacks,
        Section::DataPacks,
    ];

    pub fn project_type(self) -> ProjectType {
        match self {
            Section::Mods => ProjectType::Mod,
            Section::ResourcePacks => ProjectType::ResourcePack,
            Section::Shaders => ProjectType::Shader,
            Section::Modpacks => ProjectType::Modpack,
            Section::DataPacks => ProjectType::DataPack,
        }
    }

    fn label(self) -> &'static str {
        match self {
            Section::Mods => t!("instances.hub.mods"),
            Section::ResourcePacks => t!("instances.hub.resource_packs"),
            Section::Shaders => t!("instances.hub.shaders"),
            Section::Modpacks => t!("instances.modpacks"),
            Section::DataPacks => t!("instances.hub.data_packs"),
        }
    }

    fn hint(self) -> &'static str {
        match self {
            Section::Mods => t!("instances.search_mods_on_modrinth"),
            Section::ResourcePacks => t!("instances.search_resource_packs_on_modrinth"),
            Section::Shaders => t!("instances.search_shaders_on_modrinth"),
            Section::Modpacks => t!("instances.search_modpacks_on_modrinth"),
            Section::DataPacks => t!("instances.hub.search_data_packs"),
        }
    }

    /// Does an instance have to be picked (modpacks make their own)?
    fn needs_instance(self) -> bool {
        self != Section::Modpacks
    }

    /// Mods and modpacks care about the loader; shaders have their own (Iris...) and resource
    /// packs none.
    fn has_loader_filter(self) -> bool {
        matches!(self, Section::Mods | Section::Modpacks | Section::Shaders)
    }

    fn has_environment_filter(self) -> bool {
        matches!(self, Section::Mods | Section::Modpacks)
    }

    fn index(self) -> usize {
        Section::ALL.iter().position(|s| *s == self).unwrap_or(0)
    }

    fn pack_kind(self) -> Option<PackKind> {
        match self {
            Section::ResourcePacks => Some(PackKind::Resource),
            Section::Shaders => Some(PackKind::Shader),
            _ => None,
        }
    }
}

/// What a section's search is filtered and sorted by.
#[derive(Debug, Clone, PartialEq)]
pub struct Filters {
    pub text: String,
    pub sort: SortBy,
    /// "" = any.
    pub game_version: String,
    /// A Modrinth loader id; "" = any.
    pub loader: String,
    pub categories: BTreeSet<String>,
    pub environment: Option<Environment>,
    /// When the text last changed (the search runs shortly after typing stops).
    pub typed_at: Option<f64>,
}

impl Default for Filters {
    fn default() -> Self {
        Self {
            text: String::new(),
            sort: SortBy::Downloads,
            game_version: String::new(),
            loader: String::new(),
            categories: BTreeSet::new(),
            environment: None,
            typed_at: None,
        }
    }
}

impl Filters {
    /// Set the version and loader from the instance used as the browsing context.
    fn follow_instance(&mut self, section: Section, game: &str, loader: Option<LoaderKind>) {
        self.game_version = game.to_owned();
        self.loader = match (section, loader) {
            (Section::Mods | Section::Modpacks, Some(loader)) => loader.modrinth_id(),
            (Section::Shaders, Some(LoaderKind::Forge)) => "optifine",
            (Section::Shaders, _) => "iris",
            _ => "",
        }
        .to_owned();
    }

    /// The Modrinth query for one page of `section`.
    pub fn query(&self, section: Section, offset: usize) -> SearchQuery {
        let kind = loader_kind(&self.loader).filter(|_| {
            // Their own facet (Quilt also takes Fabric mods, legacy Fabric...).
            matches!(section, Section::Mods | Section::Modpacks)
        });
        SearchQuery {
            text: self.text.trim().to_owned(),
            game_version: self.game_version.trim().to_owned(),
            loader: kind,
            loaders: match kind {
                Some(_) => Vec::new(),
                None if section.has_loader_filter() && !self.loader.is_empty() => {
                    vec![self.loader.clone()]
                }
                None => Vec::new(),
            },
            sort: self.sort,
            offset,
            limit: PAGE_SIZE,
            project_type: section.project_type(),
            categories: self.categories.iter().cloned().collect(),
            environment: self
                .environment
                .filter(|_| section.has_environment_filter()),
            // A version picked on purpose also narrows packs and shaders.
            strict_version: true,
        }
    }
}

/// The mod loader a Modrinth loader id names.
fn loader_kind(id: &str) -> Option<LoaderKind> {
    LoaderKind::ALL.into_iter().find(|l| l.modrinth_id() == id)
}

#[derive(Default)]
pub struct HubUi {
    pub section: Section,
    /// The instance supplying search defaults and the default install target.
    pub target: Option<String>,
    pub(super) banners: HubBanners,
    pub(super) installed: HubInstalled,
    tags: Option<Load<Arc<Tags>>>,
    filters: [Filters; Section::ALL.len()],
    showing: Option<Section>,
    defaults_from: Option<(String, String, Option<LoaderKind>)>,
}

impl ArcticApp {
    /// Open the Discover tab on `section`, keeping its search and install target.
    pub(crate) fn open_hub(&mut self, section: Section, now: f64) {
        self.inst.hub.section = section;
        self.set_tab(crate::app::Tab::Discover, now);
    }

    /// Open the Discover tab on `section` with `instance` as the install target.
    pub(crate) fn open_hub_for(&mut self, instance: &str, section: Section, now: f64) {
        self.inst.hub.target = Some(instance.to_owned());
        self.open_hub(section, now);
    }

    pub(crate) fn on_hub_tags(&mut self, result: Result<Tags, String>) {
        self.inst.hub.tags = Some(match result {
            Ok(tags) => Load::Ready(Arc::new(tags)),
            Err(e) => Load::Failed(e),
        });
    }

    /// Every instance an install can go into, Arctic first.
    fn hub_instances(&self) -> Vec<Instance> {
        std::iter::once(self.instance.clone())
            .chain(self.custom_instances.iter().cloned())
            .collect()
    }

    /// The project page over the discovery page. Its owner is the instance it installs into
    /// (modpacks install nowhere, so the Arctic instance stands in).
    pub(super) fn project_preview_in_hub(&mut self, ctx: &egui::Context) {
        let owner = match self.inst.hub.section {
            Section::Modpacks => None,
            _ => self.hub_target(),
        }
        .unwrap_or_else(|| self.instance.clone());
        self.project_preview(ctx, &owner);
    }

    fn hub_target(&self) -> Option<Instance> {
        let id = self.inst.hub.target.as_deref()?;
        self.instance_by_id(id).cloned()
    }

    /// Search again with the current filters (`offset` 0 replaces the results, more adds a page).
    pub(super) fn run_hub_search(&mut self, offset: usize) {
        let section = self.inst.hub.section;
        let query = self.inst.hub.filters[section.index()].query(section, offset);
        let search = &mut self.inst.search;
        search.request += 1;
        search.loading = true;
        search.more_from = offset;
        search.more_failed = None;
        if offset == 0 {
            search.results = None;
        }
        self.tasks.mod_search(search.request, query);
    }

    /// The page's body below the title: sections, target, filters and results.
    pub(super) fn hub_body(&mut self, ui: &mut egui::Ui) {
        let section = self.inst.hub.section;
        if self.inst.hub.tags.is_none() {
            self.inst.hub.tags = Some(Load::Loading);
            self.tasks.hub_tags();
        }
        if self
            .inst
            .hub
            .target
            .as_deref()
            .and_then(|id| self.instance_by_id(id))
            .is_none()
        {
            self.inst.hub.target = Some(self.selected_instance().id.clone());
            self.inst.hub.showing = None;
        }
        let target = self
            .hub_target()
            .unwrap_or_else(|| self.selected_instance().clone());
        let game = self.pack_game(&target);
        let loader = target.loader.kind();
        let defaults_from = (target.id.clone(), game.clone(), loader);
        let defaults_changed = self.inst.hub.defaults_from.as_ref() != Some(&defaults_from);
        let section_changed = self.inst.hub.showing != Some(section);
        let browser_changed = self.inst.search.instance.as_deref() != Some(SEARCH_OWNER);
        if defaults_changed {
            for s in Section::ALL {
                self.inst.hub.filters[s.index()].follow_instance(s, &game, loader);
            }
            self.inst.hub.defaults_from = Some(defaults_from);
        }
        let shows_mod_projects = matches!(section, Section::Mods | Section::Shaders);
        if shows_mod_projects {
            ui.ctx()
                .request_repaint_after(crate::mod_tasks::POLL_INTERVAL);
        }
        if defaults_changed || shows_mod_projects {
            self.check_mods(&target.id, false);
        }
        if defaults_changed || section_changed || browser_changed {
            if section_changed || browser_changed {
                self.inst.search.selected.clear();
            }
            self.inst.hub.showing = Some(section);
            self.inst.search.instance = Some(SEARCH_OWNER.to_owned());
            self.run_hub_search(0);
        }

        // Sections.
        widgets::field_row_wrapped(ui, |ui| {
            for s in Section::ALL {
                if widgets::choice_button(ui, section == s, s.label()).clicked() {
                    self.inst.hub.section = s;
                }
            }
        });
        if self.inst.hub.section != section {
            return;
        }
        ui.add_space(6.0);
        if section.needs_instance() {
            self.hub_target_picker(ui);
            if self.inst.hub.target.as_deref() != Some(target.id.as_str()) {
                return;
            }
            ui.add_space(6.0);
        }
        self.hub_filter_bar(ui);
        ui.add_space(8.0);
        if section == Section::Modpacks {
            self.pack_install_progress(ui);
        } else {
            self.install_bar(ui);
        }
        self.content_selection_bar(ui, section.project_type(), &target);
        self.hub_results(ui);
    }

    fn hub_target_picker(&mut self, ui: &mut egui::Ui) {
        let p = self.palette();
        let instances = self.hub_instances();
        let current = self.hub_target();
        let mut chosen = None;
        widgets::field_row(ui, |ui| {
            widgets::field_label(
                ui,
                t!("instances.hub.install_into"),
                egui::TextStyle::Body.resolve(ui.style()),
                p.muted,
            );
            let combo = egui::ComboBox::from_id_salt("hub_target")
                .width(240.0)
                .selected_text(current.as_ref().map_or("", |i| i.name.as_str()));
            widgets::field_combo(ui, combo, |ui| {
                for i in &instances {
                    let selected = current.as_ref().is_some_and(|c| c.id == i.id);
                    if ui.selectable_label(selected, &i.name).clicked() {
                        chosen = Some(i.id.clone());
                    }
                }
            });
            if let Some(i) = &current {
                widgets::field_label(
                    ui,
                    &Self::instance_subtitle(i),
                    egui::TextStyle::Small.resolve(ui.style()),
                    p.muted,
                );
            }
        });
        if let Some(id) = chosen {
            self.inst.hub.target = Some(id);
        }
    }

    fn hub_filter_bar(&mut self, ui: &mut egui::Ui) {
        let p = self.palette();
        let section = self.inst.hub.section;
        let idx = section.index();
        let target = self.hub_target();
        let tags = match &self.inst.hub.tags {
            Some(Load::Ready(tags)) => Some(Arc::clone(tags)),
            _ => None,
        };
        let mut search = false;
        let mut filters = self.inst.hub.filters[idx].clone();
        widgets::field_row(ui, |ui| {
            let field = ui.add(
                widgets::text_field(&mut filters.text)
                    .hint_text(section.hint())
                    .desired_width(360.0),
            );
            let now = ui.input(|i| i.time);
            if field.changed() {
                filters.typed_at = Some(now);
            }
            search |= field.lost_focus() && ui.input(|i| i.key_pressed(egui::Key::Enter));
            // Search shortly after typing stops, not on every key.
            if let Some(at) = filters.typed_at {
                if now - at >= SEARCH_DELAY {
                    search = true;
                } else {
                    ui.ctx()
                        .request_repaint_after(std::time::Duration::from_secs_f64(
                            SEARCH_DELAY - (now - at),
                        ));
                }
            }
            let before = filters.sort;
            hub_sort_combo(ui, &mut filters.sort);
            search |= filters.sort != before;
            search |= widgets::field_button(ui, p, t!("instances.search"), true).clicked();
        });
        ui.add_space(4.0);
        let before = filters.clone();
        widgets::field_row_wrapped(ui, |ui| {
            let kind = section.project_type();
            // Game version: the browsing instance first, then all Modrinth versions.
            let mut versions: Vec<String> = Vec::new();
            if let Some(target) = &target {
                let game = self.pack_game(target);
                if !game.is_empty() {
                    versions.push(game);
                }
            }
            if let Some(tags) = &tags {
                let current = versions.first().cloned();
                versions.extend(
                    tags.game_versions
                        .iter()
                        .filter(|tag| Some(&tag.version) != current.as_ref())
                        .map(|tag| tag.version.clone()),
                );
            }
            option_combo(
                ui,
                "hub_game",
                &mut filters.game_version,
                t!("instances.hub.any_version"),
                versions.iter().map(|v| (v.clone(), v.clone())),
            );
            if section.has_loader_filter() {
                let mut ids: BTreeSet<&str> = tags
                    .as_ref()
                    .map(|t| t.loaders_for(kind))
                    .unwrap_or_default()
                    .into_iter()
                    .collect();
                if matches!(section, Section::Mods | Section::Modpacks) {
                    ids.extend(LoaderKind::ALL.map(LoaderKind::modrinth_id));
                } else {
                    ids.extend(["iris", "optifine", "vanilla"]);
                }
                option_combo(
                    ui,
                    "hub_loader",
                    &mut filters.loader,
                    t!("instances.hub.any_loader"),
                    ids.into_iter().map(|id| (id.to_owned(), loader_label(id))),
                );
            }
            if section.has_environment_filter() {
                let mut env = match filters.environment {
                    None => String::new(),
                    Some(Environment::Client) => "client".to_owned(),
                    Some(Environment::Server) => "server".to_owned(),
                };
                option_combo(
                    ui,
                    "hub_env",
                    &mut env,
                    t!("instances.hub.any_environment"),
                    [
                        ("client".to_owned(), t!("instances.hub.client").to_owned()),
                        ("server".to_owned(), t!("instances.hub.server").to_owned()),
                    ]
                    .into_iter(),
                );
                filters.environment = match env.as_str() {
                    "client" => Some(Environment::Client),
                    "server" => Some(Environment::Server),
                    _ => None,
                };
            }
            let any_category = t!("instances.hub.any_category");
            let selected_category = filters
                .categories
                .first()
                .map_or_else(|| any_category.to_owned(), |id| discovery::pretty_name(id));
            let categories = tags
                .as_ref()
                .map_or_else(Vec::new, |tags| tags.categories_for(kind));
            let combo = egui::ComboBox::from_id_salt("hub_category")
                .width(FILTER_COMBO_WIDTH)
                .selected_text(selected_category);
            widgets::field_combo(ui, combo, |ui| {
                if ui
                    .selectable_label(filters.categories.is_empty(), any_category)
                    .clicked()
                {
                    filters.categories.clear();
                }
                for category in categories {
                    if ui
                        .selectable_label(
                            filters.categories.contains(category),
                            discovery::pretty_name(category),
                        )
                        .clicked()
                    {
                        filters.categories.clear();
                        filters.categories.insert(category.to_owned());
                    }
                }
            })
            .on_hover_text(t!("instances.hub.category"));
            let unfiltered = Filters {
                text: filters.text.clone(),
                sort: filters.sort,
                ..Filters::default()
            };
            if filters != unfiltered
                && widgets::field_button(ui, p, t!("instances.hub.clear_filters"), false).clicked()
            {
                filters = unfiltered;
            }
        });
        if let Some(Load::Failed(e)) = &self.inst.hub.tags {
            ui.label(
                RichText::new(tf!("instances.hub.filters_failed", e = e))
                    .small()
                    .color(p.error),
            );
        }
        search |= filters.game_version != before.game_version
            || filters.loader != before.loader
            || filters.categories != before.categories
            || filters.environment != before.environment;
        if search {
            filters.typed_at = None;
        }
        self.inst.hub.filters[idx] = filters;
        if search {
            self.run_hub_search(0);
        }
    }

    fn hub_results(&mut self, ui: &mut egui::Ui) {
        let p = self.palette();
        let section = self.inst.hub.section;
        let hits: Vec<ProjectHit> = match &self.inst.search.results {
            None => {
                ui.horizontal(|ui| {
                    ui.spinner();
                    ui.label(RichText::new(t!("instances.searching_modrinth")).color(p.muted));
                });
                return;
            }
            Some(Err(e)) => {
                ui.label(RichText::new(tf!("instances.search_failed", e = e)).color(p.error));
                if ui.button(t!("instances.retry")).clicked() {
                    self.run_hub_search(0);
                }
                return;
            }
            Some(Ok(page)) if page.hits.is_empty() => {
                ui.label(RichText::new(t!("instances.hub.nothing_matches")).color(p.muted));
                return;
            }
            Some(Ok(page)) => page.hits.clone(),
        };
        let target = self.hub_target();
        let installed = self.hub_installed(ui.ctx(), section, target.as_ref());
        if let Some(kind) = section.pack_kind() {
            if let Some(target) = &target {
                self.hub_card_grid(
                    ui,
                    kind,
                    target,
                    &hits,
                    &installed,
                    super::hub_cards::GridMode::Discover,
                );
            }
        } else {
            theme::card(p).show(ui, |ui| {
                ui.set_width(ui.available_width());
                for hit in &hits {
                    if section == Section::Modpacks {
                        self.pack_row(ui, hit);
                    } else if let Some(target) = &target {
                        self.hub_row(ui, section, target, hit, &installed);
                    }
                    ui.separator();
                }
            });
        }
        if let Some(from) = super::more_on_scroll(ui, p, &self.inst.search) {
            self.run_hub_search(from);
        }
    }

    fn hub_installed(
        &mut self,
        ctx: &egui::Context,
        section: Section,
        target: Option<&Instance>,
    ) -> Arc<HashSet<String>> {
        let Some(target) = target else {
            return Arc::default();
        };
        match section {
            Section::Mods => Arc::new(self.hub_mod_projects(target)),
            Section::ResourcePacks | Section::Shaders | Section::DataPacks => self
                .inst
                .hub
                .installed
                .packs(ctx, section.project_type(), target.game_dir(&self.dirs)),
            Section::Modpacks => Arc::default(),
        }
    }

    fn hub_mod_projects(&self, target: &Instance) -> HashSet<String> {
        self.inst
            .mod_scans
            .get(&target.id)
            .map(crate::mod_tasks::ModScan::tracked_projects)
            .unwrap_or_default()
    }

    /// What installing a shader pack into `target` needs, as a note under the row.
    pub(super) fn shader_note(&self, target: &Instance) -> Option<String> {
        let game = self.pack_game(target);
        if !game.is_empty() && !iris_auto::iris_available(&game) {
            return Some(tf!(
                "instances.shaders_arent_available_on_this_version_iris_has",
                version = game
            ));
        }
        let installed = self.hub_mod_projects(target);
        match discovery::shader_loader(target.loader.kind(), &installed) {
            ShaderLoader::Present => None,
            ShaderLoader::Switch => Some(t!("instances.hub.shaders_switched_on").to_owned()),
            ShaderLoader::Missing { name, .. } => {
                Some(tf!("instances.hub.shader_loader_missing", name = name))
            }
        }
    }

    fn hub_row(
        &mut self,
        ui: &mut egui::Ui,
        section: Section,
        target: &Instance,
        hit: &ProjectHit,
        installed: &HashSet<String>,
    ) {
        let p = self.palette();
        let game = self.pack_game(target);
        let mut open = false;
        let icon = hit.icon_url.as_deref().and_then(|u| self.icon_uri(u));
        let mut row = widgets::ListRow::begin(ui, super::mods_page::ICON, RESULT_RESERVE);
        row.middle(ui, |ui| {
            ui.horizontal(|ui| {
                open |= ui
                    .add(
                        egui::Label::new(RichText::new(&hit.title).strong().color(p.text))
                            .sense(egui::Sense::click()),
                    )
                    .on_hover_text(t!("instances.preview_project"))
                    .clicked();
                ui.label(
                    RichText::new(tf!("common.by_author", author = hit.author))
                        .small()
                        .color(p.muted),
                );
            });
            open |= ui
                .add(
                    egui::Label::new(RichText::new(&hit.description).color(p.muted))
                        .sense(egui::Sense::click()),
                )
                .clicked();
            if hit.is_incompatible(&game) {
                let reason = if hit.game_versions.is_empty() {
                    tf!(
                        "instances.no_file_is_tagged_for_minecraft_you_can",
                        game = game
                    )
                } else {
                    let supported = super::preview::short_game_list(&hit.game_versions);
                    format!(
                        "{}\n({})",
                        tf!(
                            "instances.no_file_is_tagged_for_minecraft_you_can",
                            game = game
                        ),
                        supported
                    )
                };
                ui.label(
                    RichText::new(t!("instances.incompatible"))
                        .small()
                        .color(p.error),
                )
                .on_hover_text(reason);
            }
            ui.label(RichText::new(stats_line(hit)).small().color(p.muted));
        });
        row.left(ui, |ui| {
            open |= ui
                .scope(|ui| paint_mod_icon(ui, p, icon))
                .response
                .interact(egui::Sense::click())
                .on_hover_text(t!("instances.preview_project"))
                .clicked();
        });
        row.right(ui, |ui| {
            super::content_install::select_content(ui, &mut self.inst.search.selected, hit);
            self.hub_install_button(
                ui,
                section.project_type(),
                target,
                hit,
                installed.contains(&hit.project_id),
            );
        });
        row.end(ui);
        if open {
            self.open_discover_project(ui.ctx(), target, hit, section.project_type(), None);
        }
    }

    pub(super) fn hub_install_button(
        &mut self,
        ui: &mut egui::Ui,
        project_type: ProjectType,
        target: &Instance,
        hit: &ProjectHit,
        installed: bool,
    ) {
        let p = self.palette();
        let installing = match project_type {
            ProjectType::ResourcePack | ProjectType::Shader => &self.inst.packs.installing,
            _ => &self.inst.installing,
        };
        if installing.contains(&hit.project_id) {
            ui.spinner();
        } else if ui
            .add_enabled_ui(self.inst.content.progress.is_none(), |ui| {
                widgets::button(ui, p, Some(Icon::Plus), t!("instances.install"), true)
            })
            .inner
            .clicked()
        {
            self.pick_single_content(ui.ctx(), project_type, hit, None, target);
        }
        if installed {
            ui.label(RichText::new(t!("instances.installed")).color(p.accent));
        }
    }
}

/// "1.2M downloads · 3.4K follows · Optimization, Utility".
pub(super) fn stats_line(hit: &ProjectHit) -> String {
    let counts = stats_counts(hit);
    let tags = project_tags(hit);
    if tags.is_empty() {
        counts
    } else {
        format!("{counts} · {tags}")
    }
}

pub(super) fn stats_counts(hit: &ProjectHit) -> String {
    format!(
        "{} · {}",
        tf!("instances.downloads", compact = compact(hit.downloads)),
        tf!("instances.hub.follows", compact = compact(hit.follows)),
    )
}

pub(super) fn project_tags(hit: &ProjectHit) -> String {
    hit.categories
        .iter()
        .filter(|c| loader_kind(c).is_none())
        .take(3)
        .map(|c| discovery::pretty_name(c))
        .collect::<Vec<_>>()
        .join(", ")
}

fn loader_label(id: &str) -> String {
    match id {
        "iris" => "Iris".into(),
        "optifine" => "OptiFine".into(),
        "vanilla" => t!("instances.vanilla").into(),
        _ => loader_kind(id).map_or_else(
            || discovery::pretty_name(id),
            |loader| loader.label().to_owned(),
        ),
    }
}

/// Sort dropdown, as tall as the search field next to it.
fn hub_sort_combo(ui: &mut egui::Ui, sort: &mut SortBy) {
    super::common::sort_combo(ui, "hub_sort", sort);
}

/// A drop-down of `options` (value, label) with an "any" entry that sets the value to "".
fn option_combo(
    ui: &mut egui::Ui,
    id: &str,
    value: &mut String,
    any: &str,
    options: impl Iterator<Item = (String, String)>,
) {
    let options: Vec<(String, String)> = options.collect();
    let shown = options.iter().find(|(v, _)| v == value).map_or_else(
        || {
            if value.is_empty() {
                any.to_owned()
            } else {
                value.clone()
            }
        },
        |(_, l)| l.clone(),
    );
    let combo = egui::ComboBox::from_id_salt(id)
        .width(FILTER_COMBO_WIDTH)
        .selected_text(shown);
    widgets::field_combo(ui, combo, |ui| {
        ui.selectable_value(value, String::new(), any);
        for (v, label) in options {
            ui.selectable_value(value, v, label);
        }
    });
}

#[cfg(test)]
mod tests {
    use super::*;

    fn filters() -> Filters {
        Filters {
            game_version: "1.21.1".into(),
            loader: "fabric".into(),
            categories: ["optimization".into(), "utility".into()].into(),
            environment: Some(Environment::Client),
            sort: SortBy::Follows,
            text: "  sodium ".into(),
            ..Filters::default()
        }
    }

    #[test]
    fn mod_query_uses_the_loader_facet_with_its_compat_set() {
        let q = filters().query(Section::Mods, 40);
        assert_eq!(q.project_type, ProjectType::Mod);
        assert_eq!(q.loader, Some(LoaderKind::Fabric));
        assert!(q.loaders.is_empty());
        assert_eq!(q.text, "sodium");
        assert_eq!(q.game_version, "1.21.1");
        assert_eq!(q.categories, ["optimization", "utility"]);
        assert_eq!(q.environment, Some(Environment::Client));
        assert_eq!(
            (q.offset, q.limit, q.sort),
            (40, PAGE_SIZE, SortBy::Follows)
        );
    }

    #[test]
    fn shader_query_names_its_loader_and_ignores_environment() {
        let mut f = filters();
        f.loader = "iris".into();
        let q = f.query(Section::Shaders, 0);
        assert_eq!(q.project_type, ProjectType::Shader);
        assert_eq!(q.loader, None);
        assert_eq!(q.loaders, ["iris"]);
        assert_eq!(q.environment, None);
        assert!(q.strict_version);
    }

    #[test]
    fn resource_packs_have_no_loader_filter() {
        let q = filters().query(Section::ResourcePacks, 0);
        assert_eq!(q.loader, None);
        assert!(q.loaders.is_empty());
        assert_eq!(q.project_type, ProjectType::ResourcePack);
    }

    #[test]
    fn empty_filters_search_everything() {
        let q = Filters::default().query(Section::Modpacks, 0);
        assert!(q.game_version.is_empty() && q.categories.is_empty());
        assert_eq!((q.loader, q.environment), (None, None));
    }

    #[test]
    fn browsing_context_supplies_defaults_and_data_pack_query_uses_its_own_type() {
        let mut f = Filters::default();
        f.follow_instance(Section::Mods, "1.21.4", Some(LoaderKind::NeoForge));
        assert_eq!(f.query(Section::Mods, 0).loader, Some(LoaderKind::NeoForge));
        f.follow_instance(Section::Shaders, "1.21.4", None);
        assert_eq!(f.query(Section::Shaders, 0).loaders, ["iris"]);
        f.follow_instance(Section::DataPacks, "1.21.4", Some(LoaderKind::Fabric));
        let q = f.query(Section::DataPacks, 0);
        assert_eq!(q.project_type, ProjectType::DataPack);
        assert_eq!(q.game_version, "1.21.4");
        assert!(q.loader.is_none() && q.loaders.is_empty());
    }
}
