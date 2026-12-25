//! "Discover servers": the public server list in a new random order each
//! time (nothing paid or pinned), filtered by premium / cracked, with a
//! "Surprise me" pick; plus the form owners use to list their own server.

use std::collections::{HashMap, HashSet};

use arctic_core::servers::public::{self, Access, PublicServer, Submitted};
use eframe::egui::{self, Id, Modal, RichText, Stroke, vec2};

use crate::app::ArcticApp;
use crate::art::icons::Icon;
use crate::server_tasks::SubmitForm;
use crate::tasks::Outcome;
use crate::toasts::Kind;
use crate::ui::arctic_access::{Access as AccountAccess, PlayerSession, Request};
use crate::widgets;
use crate::{t, tf};

use super::servers::{server_icon, set_server_icon};
const WIDTH: f32 = 640.0;
const LIST_HEIGHT: f32 = 380.0;
const MAX_TAGS: usize = 5;
const ABUSE: &str = "instances.see_a_misleading_listing_or_own_this_server_and_";

#[derive(Default)]
pub struct DiscoverUi {
    pub(crate) open: bool,
    list: Option<Outcome<Vec<PublicServer>>>,
    access: Access,
    icons: HashMap<String, String>,
    /// Includes pending pings and servers that returned no favicon.
    icon_requests: HashSet<String>,
    search: String,
    sort: Sort,
    /// "Surprise me" result, shown first.
    picked: Option<String>,
    form: Option<ListForm>,
}

/// How the list is ordered. Random (the server's own new order every time) is the point of the
/// list and the default; the others are there for a look at the biggest, the smallest or a name.
#[derive(Clone, Copy, Default, PartialEq, Eq)]
enum Sort {
    #[default]
    Random,
    MostPlayers,
    FewestPlayers,
    Name,
}

impl Sort {
    const ALL: [(Sort, &'static str); 4] = [
        (Sort::Random, "instances.sort.random"),
        (Sort::MostPlayers, "instances.sort.most_players"),
        (Sort::FewestPlayers, "instances.sort.fewest_players"),
        (Sort::Name, "instances.sort.name"),
    ];

    fn label(self) -> &'static str {
        Self::ALL
            .iter()
            .find(|(s, _)| *s == self)
            .map_or(t!("instances.sort.random"), |(_, l)| t!(*l))
    }

    /// Ordered in place; servers that don't answer go last when sorting by players.
    fn apply(self, list: &mut [&PublicServer]) {
        match self {
            Sort::Random => {}
            Sort::MostPlayers => {
                list.sort_by_key(|s| (!s.online, std::cmp::Reverse(s.players)));
            }
            Sort::FewestPlayers => list.sort_by_key(|s| (!s.online, s.players)),
            Sort::Name => list.sort_by_cached_key(|s| s.name.to_lowercase()),
        }
    }
}

#[derive(Default)]
struct ListForm {
    fields: SubmitForm,
    tags: String,
    pending: Option<(PlayerSession, Request)>,
    /// What the last step said (error or state).
    message: Option<(bool, String)>,
}

impl ArcticApp {
    pub(crate) fn open_discover(&mut self) {
        self.discover.open = true;
        self.discover.picked = None;
        self.discover.list = None;
        self.tasks.public_servers();
    }

    pub(crate) fn discover_dialog(&mut self, ctx: &egui::Context) {
        if !self.discover.open {
            return;
        }
        let p = self.palette();
        let mut close = false;
        let modal = Modal::new(Id::new("discover_servers"))
            .frame(super::instances::dialog_frame(p))
            .show(ctx, |ui| {
                ui.set_width(WIDTH);
                if self.discover.form.is_some() {
                    self.list_form(ui);
                } else {
                    self.discover_list(ui);
                }
                ui.add_space(10.0);
                crate::widgets::row(ui, |ui| {
                    if self.discover.form.is_some()
                        && widgets::button(
                            ui,
                            p,
                            Some(Icon::ChevronLeft),
                            t!("instances.back"),
                            false,
                        )
                        .clicked()
                    {
                        self.discover.form = None;
                    }
                    ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
                        close |=
                            widgets::button(ui, p, None, t!("instances.close"), false).clicked();
                    });
                });
            });
        if close || modal.should_close() {
            self.discover.open = false;
            self.discover.form = None;
        }
    }

    fn discover_list(&mut self, ui: &mut egui::Ui) {
        let p = self.palette();
        crate::widgets::row(ui, |ui| {
            ui.vertical(|ui| {
                ui.label(
                    RichText::new(t!("instances.discover_servers"))
                        .size(22.0)
                        .strong()
                        .color(p.text),
                );
                ui.label(
                    RichText::new(t!("instances.a_new_random_order_every_time_nobody_pays"))
                        .color(p.muted),
                );
                ui.add_space(4.0);
                ui.label(RichText::new(t!(ABUSE)).small().color(p.muted));
            });
            ui.with_layout(egui::Layout::right_to_left(egui::Align::Min), |ui| {
                if widgets::button(
                    ui,
                    p,
                    Some(Icon::Plus),
                    t!("instances.list_your_server"),
                    false,
                )
                .clicked()
                {
                    self.discover.form = Some(ListForm::default());
                }
            });
        });
        ui.add_space(10.0);
        crate::widgets::row(ui, |ui| {
            for (access, label) in [
                (Access::Any, t!("instances.all")),
                (Access::Cracked, t!("instances.cracked")),
                (Access::Partners, t!("instances.partners")),
            ] {
                let tip = match access {
                    Access::Any => t!("instances.every_server"),
                    Access::Premium => t!("instances.need_a_microsoft_account"),
                    Access::Cracked => t!("instances.let_any_name_in"),
                    Access::Partners => t!("instances.servers_hosted_with_flash_hosting_and_ours"),
                };
                if ui
                    .selectable_label(self.discover.access == access, label)
                    .on_hover_text(tip)
                    .clicked()
                {
                    self.discover.access = access;
                    self.discover.picked = None;
                }
            }
            ui.add_space(8.0);
            ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
                ui.add(
                    widgets::text_field(&mut self.discover.search)
                        .hint_text(t!("instances.search_names_and_tags"))
                        .desired_width(ui.available_width().clamp(140.0, 240.0)),
                );
            });
        });
        // Their own row: next to the filters and search there wasn't room, and the button hid them.
        crate::widgets::row(ui, |ui| {
            widgets::modal_combo("discover-sort")
                .selected_text(tf!("instances.sort", label = self.discover.sort.label()))
                .show_ui(ui, |ui| {
                    for (sort, label) in Sort::ALL {
                        ui.selectable_value(&mut self.discover.sort, sort, t!(label));
                    }
                });
            ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
                if widgets::button(ui, p, None, t!("instances.surprise_me"), true).clicked() {
                    self.surprise();
                }
            });
        });
        ui.add_space(8.0);
        let list = match &self.discover.list {
            None => {
                ui.horizontal(|ui| {
                    ui.spinner();
                    ui.label(RichText::new(t!("instances.getting_the_list")).color(p.muted));
                });
                return;
            }
            Some(Err(e)) => {
                ui.label(
                    RichText::new(tf!("instances.the_list_couldnt_be_loaded", e = e))
                        .color(p.error),
                );
                return;
            }
            Some(Ok(list)) => list.clone(),
        };
        let search = self.discover.search.trim().to_lowercase();
        let mut shown: Vec<&PublicServer> = list
            .iter()
            .filter(|s| self.discover.access.allows(s))
            .filter(|s| {
                search.is_empty()
                    || s.name.to_lowercase().contains(&search)
                    || s.tags.iter().any(|t| t.contains(&search))
            })
            .collect();
        if let Some(picked) = &self.discover.picked
            && let Some(i) = shown.iter().position(|s| &s.id == picked)
        {
            let s = shown.remove(i);
            shown.insert(0, s);
        }
        if shown.is_empty() {
            // The same room as a full list, so the window doesn't jump.
            ui.allocate_ui(vec2(ui.available_width(), LIST_HEIGHT), |ui| {
                ui.label(RichText::new(t!("instances.no_servers_match")).color(p.muted));
            });
            return;
        }
        egui::ScrollArea::vertical()
            .min_scrolled_height(LIST_HEIGHT)
            .max_height(LIST_HEIGHT)
            .auto_shrink([false, false])
            .show(ui, |ui| {
                // No server is pinned to the top of the lists (nobody pays for a spot): the Partners tab
                // alone holds the servers hosted with Flash Hosting, and ours.
                let partners_tab = self.discover.access == Access::Partners;
                let (partners, others): (Vec<&PublicServer>, Vec<&PublicServer>) =
                    shown.into_iter().partition(|_| partners_tab);
                let (mut partners, mut others) = (partners, others);
                self.discover.sort.apply(&mut partners);
                self.discover.sort.apply(&mut others);
                // "Surprise me" keeps its pick on top.
                if let Some(picked) = &self.discover.picked
                    && let Some(i) = others.iter().position(|s| &s.id == picked)
                {
                    let s = others.remove(i);
                    others.insert(0, s);
                }
                for (title, group) in [
                    (t!("instances.partners"), partners),
                    (t!("instances.all_servers"), others),
                ] {
                    if group.is_empty() {
                        continue;
                    }
                    ui.label(RichText::new(title).small().strong().color(p.muted));
                    ui.add_space(4.0);
                    for s in group {
                        let picked = self.discover.picked.as_ref() == Some(&s.id);
                        self.public_row(ui, s, picked);
                        ui.add_space(6.0);
                    }
                }
            });
    }

    fn surprise(&mut self) {
        let Some(Ok(list)) = &self.discover.list else {
            return;
        };
        let seed = std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .map_or(0, |d| d.subsec_nanos().into());
        self.discover.picked = public::pick(list, self.discover.access, seed).map(|s| s.id.clone());
        if self.discover.picked.is_none() {
            self.toasts
                .push(Kind::Info, t!("instances.no_servers_to_pick_from"), "");
        }
    }

    fn public_row(&mut self, ui: &mut egui::Ui, s: &PublicServer, picked: bool) {
        let p = self.palette();
        let stroke = if picked {
            Stroke::new(2.0, p.accent)
        } else {
            Stroke::new(1.0, p.card_stroke)
        };
        let (mut join, mut add) = (false, false);
        let uri = self
            .discover
            .icons
            .get(&s.address)
            .or_else(|| self.servers.icons.get(&s.address));
        egui::Frame::new()
            .fill(p.card_fill)
            .stroke(stroke)
            .corner_radius(10)
            .inner_margin(10.0)
            .show(ui, |ui| {
                ui.set_width(ui.available_width());
                let card = card_contents(ui, p, s, uri);
                (join, add) = (card.join, card.add);
            });
        if add {
            let instance = self.selected_instance().clone();
            match arctic_core::servers::add(&instance.game_dir(&self.dirs), &s.name, &s.address) {
                Ok(true) => {
                    self.toasts.push(
                        Kind::Success,
                        tf!("instances.added", name = s.name),
                        tf!("instances.its_in_s_server_list", name = instance.name),
                    );
                    self.servers_changed();
                }
                Ok(false) => self.toasts.push(
                    Kind::Info,
                    tf!("instances.is_already_on_your_list", name = s.name),
                    "",
                ),
                Err(e) => {
                    self.toasts
                        .push(Kind::Error, t!("instances.couldnt_add_it"), e.to_string())
                }
            }
        }
        if join && self.join_server(&s.address) {
            self.discover.open = false;
        }
    }

    fn list_form(&mut self, ui: &mut egui::Ui) {
        let p = self.palette();
        ui.label(
            RichText::new(t!("instances.list_your_server"))
                .size(22.0)
                .strong()
                .color(p.text),
        );
        ui.label(
            RichText::new(t!("instances.submit_it_for_a_short_review_once_its")).color(p.muted),
        );
        ui.add_space(6.0);
        ui.add(
            egui::Label::new(
                RichText::new(t!("instances.servers_are_reviewed_before_theyre_listed"))
                    .color(p.muted),
            )
            .wrap(),
        );
        ui.add_space(4.0);
        ui.add(
            egui::Label::new(RichText::new(t!("instances.discover_247_note")).color(p.muted))
                .wrap(),
        );
        ui.add_space(4.0);
        ui.label(RichText::new(t!(ABUSE)).small().color(p.muted));
        ui.add_space(10.0);
        let Some(key) = self.active_player_session() else {
            self.arctic_access_notice(
                ui,
                AccountAccess::Guest,
                t!("instances.sign_in_to_list_your_server"),
            );
            if !matches!(self.add_account, crate::app::AddAccount::Closed)
                || self.tab == crate::app::Tab::Accounts
            {
                self.discover.open = false;
            }
            return;
        };
        let Some(form) = self.discover.form.as_mut() else {
            return;
        };
        if let Some((owner, request)) = &form.pending {
            if owner != &key {
                form.pending = None;
            } else if request.expired() {
                form.pending = None;
                form.message = Some((true, t!("accounts.request_timed_out").into()));
            } else {
                ui.ctx().request_repaint_after(
                    request
                        .deadline()
                        .saturating_duration_since(std::time::Instant::now()),
                );
            }
        }
        egui::Grid::new("list_form")
            .num_columns(2)
            .spacing(vec2(12.0, 8.0))
            .show(ui, |ui| {
                ui.label(RichText::new(t!("instances.address")).color(p.muted));
                ui.add(
                    widgets::text_field(&mut form.fields.address)
                        .hint_text("play.example.net")
                        .desired_width(360.0),
                );
                ui.end_row();
                ui.label(RichText::new(t!("instances.name")).color(p.muted));
                ui.add(
                    widgets::text_field(&mut form.fields.name)
                        .char_limit(40)
                        .desired_width(360.0),
                );
                ui.end_row();
                ui.label(RichText::new(t!("instances.about_it")).color(p.muted));
                ui.add(
                    widgets::text_field(&mut form.fields.description)
                        .hint_text(t!("instances.optional_one_line"))
                        .char_limit(200)
                        .desired_width(360.0),
                );
                ui.end_row();
                ui.label(RichText::new(t!("instances.tags")).color(p.muted));
                ui.add(
                    widgets::text_field(&mut form.tags)
                        .hint_text(t!("instances.smp_pvp_minigames_up_to_5"))
                        .desired_width(360.0),
                );
                ui.end_row();
            });
        ui.add_space(8.0);
        let sleep_host = is_sleep_host(&form.fields.address);
        if sleep_host {
            ui.add(
                egui::Label::new(
                    RichText::new(t!("instances.discover_sleep_host_blocked")).color(p.error),
                )
                .wrap(),
            );
            ui.add_space(4.0);
        }
        let ready = form.pending.is_none()
            && !sleep_host
            && !form.fields.address.trim().is_empty()
            && !form.fields.name.trim().is_empty();
        let failed = form.message.as_ref().is_some_and(|(error, _)| *error);
        let label = if failed {
            t!("common.retry")
        } else {
            t!("instances.submit_for_review")
        };
        let submit = crate::widgets::row(ui, |ui| {
            let clicked = ui
                .add_enabled_ui(ready, |ui| widgets::button(ui, p, None, label, true))
                .inner
                .clicked();
            if form.pending.is_some() {
                ui.spinner();
            }
            clicked
        })
        .inner;
        if submit && let Some(account) = self.accounts.active().cloned() {
            form.fields.tags = form
                .tags
                .split(',')
                .map(|t| t.trim().to_owned())
                .filter(|t| !t.is_empty())
                .take(MAX_TAGS)
                .collect();
            let request = Request::start();
            form.pending = Some((key, request));
            form.message = None;
            self.tasks
                .public_submit(account, request, form.fields.clone());
        }
        if let Some((is_error, text)) = &form.message {
            ui.add_space(6.0);
            ui.label(RichText::new(text).color(if *is_error { p.error } else { p.accent }));
        }
    }

    pub(crate) fn on_public_servers(&mut self, list: Outcome<Vec<PublicServer>>) {
        if let Ok(list) = &list {
            let addresses: Vec<_> = list
                .iter()
                .map(|server| &server.address)
                .filter(|address| self.discover.icon_requests.insert((*address).clone()))
                .cloned()
                .collect();
            if !addresses.is_empty() {
                self.tasks.public_server_icons(addresses);
            }
        }
        self.discover.list = Some(list);
    }

    pub(crate) fn on_public_server_icon(
        &mut self,
        ctx: &egui::Context,
        address: String,
        png: Vec<u8>,
    ) {
        set_server_icon(ctx, &mut self.discover.icons, "discover", &address, png);
    }

    pub(crate) fn on_server_submitted(
        &mut self,
        owner: PlayerSession,
        request: Request,
        result: Outcome<Submitted>,
    ) {
        if request.expired() || self.active_player_session().as_ref() != Some(&owner) {
            return;
        }
        let Some(form) = self.discover.form.as_mut() else {
            return;
        };
        if form.pending.as_ref() != Some(&(owner, request)) {
            return;
        }
        form.pending = None;
        form.message = Some(match result {
            Ok(_) => (
                false,
                t!("instances.submitted_it_waits_for_a_quick_review_before").into(),
            ),
            Err(e) => (true, e),
        });
    }
}

/// What `card_contents` reports: the clicks and where the three vertically-centred parts ended up.
struct Card {
    join: bool,
    add: bool,
    icon: egui::Rect,
    text: egui::Rect,
    buttons: egui::Rect,
    count: egui::Rect,
}

impl Default for Card {
    fn default() -> Self {
        Self {
            join: false,
            add: false,
            icon: egui::Rect::NOTHING,
            text: egui::Rect::NOTHING,
            buttons: egui::Rect::NOTHING,
            count: egui::Rect::NOTHING,
        }
    }
}

/// The inside of a card: icon + text column on the left; Join, add and the player count on the
/// right.
fn card_contents(
    ui: &mut egui::Ui,
    p: &crate::theme::Palette,
    s: &PublicServer,
    uri: Option<&String>,
) -> Card {
    let mut card = Card::default();
    let layout = egui::Layout::right_to_left(egui::Align::Center);
    // `pad`: how far to push the text column down to centre it (a `vertical` child is anchored
    // at the top of the row, unlike the icon and buttons, which are placed by the layout).
    let mut add_all = |ui: &mut egui::Ui, pad: f32| -> f32 {
        let join = widgets::button(ui, p, Some(Icon::Play), t!("instances.join"), true);
        let add = widgets::icon_button(ui, p, Icon::Plus, t!("instances.add_to_your_server_list"));
        card.join = join.clicked();
        card.add = add.clicked();
        card.buttons = join.rect | add.rect;
        ui.add_space(6.0);
        card.count = player_count_column(ui, p, s);
        ui.with_layout(egui::Layout::left_to_right(egui::Align::Center), |ui| {
            card.icon = server_icon(ui, p, uri);
            let mut rect = ui.available_rect_before_wrap();
            rect.min.y += pad;
            card.text = ui
                .scope_builder(
                    egui::UiBuilder::new()
                        .max_rect(rect)
                        .layout(egui::Layout::top_down(egui::Align::Min)),
                    |ui| text_column(ui, p, s),
                )
                .response
                .rect;
        });
        card.text.height()
    };
    // Natural height first: top-aligned in a zero-height rect the row is as tall as its tallest part.
    let mut rect = ui.available_rect_before_wrap();
    rect.max.y = rect.min.y;
    let mut probe = ui.new_child(
        egui::UiBuilder::new()
            .id_salt("probe")
            .max_rect(rect)
            .layout(layout)
            .invisible(),
    );
    let text_height = add_all(&mut probe, 0.0);
    let height = probe.min_rect().height();
    rect.max.y = rect.min.y + height;
    let pad = ((height - text_height) / 2.0).max(0.0);
    ui.scope_builder(egui::UiBuilder::new().max_rect(rect).layout(layout), |ui| {
        add_all(ui, pad)
    });
    card
}

/// Name, address and the optional partner / tags / version / description lines.
fn text_column(ui: &mut egui::Ui, p: &crate::theme::Palette, s: &PublicServer) {
    ui.set_max_width(ui.available_width());
    ui.add(egui::Label::new(RichText::new(&s.name).strong().color(p.text)).truncate());
    ui.add(egui::Label::new(RichText::new(&s.address).small().color(p.muted)).truncate());
    if !s.partner.is_empty() {
        ui.add(egui::Label::new(RichText::new(&s.partner).small().color(p.accent)).truncate())
            .on_hover_text(t!("instances.a_partner_of_arctic_launcher"));
    }
    let mut detail = Vec::new();
    if !s.tags.is_empty() {
        detail.push(s.tags.join(" · "));
    }
    if !s.version.is_empty() {
        detail.push(s.version.clone());
    }
    if !detail.is_empty() {
        ui.add(
            egui::Label::new(RichText::new(detail.join("  |  ")).small().color(p.muted)).truncate(),
        );
    }
    if !s.description.is_empty() {
        ui.add(egui::Label::new(RichText::new(&s.description).color(p.muted)).truncate());
    }
}

/// The right-aligned "players / max" column (plus the "cracked" tag).
fn player_count_column(
    ui: &mut egui::Ui,
    p: &crate::theme::Palette,
    s: &PublicServer,
) -> egui::Rect {
    // One right-aligned label: a layout child (`with_layout` / `vertical`) in this right-to-left
    // row would take the row's whole height (or width) instead of its own size.
    let mut job = egui::text::LayoutJob {
        halign: egui::Align::Max,
        ..Default::default()
    };
    let body = egui::TextStyle::Body.resolve(ui.style());
    job.append(
        &format!("{} / {}", s.players, s.max_players),
        0.0,
        egui::TextFormat::simple(body, p.text),
    );
    // Only the exception is tagged: a Microsoft account is the normal case.
    let cracked = s.cracked == Some(true);
    if cracked {
        let small = egui::TextStyle::Small.resolve(ui.style());
        job.append("\ncracked", 0.0, egui::TextFormat::simple(small, p.muted));
    }
    let label = ui.label(job);
    if cracked {
        label.on_hover_text(t!("instances.lets_any_name_in_works_with_offline_accounts"))
    } else {
        label
    }
    .rect
}

const SLEEP_HOST_DOMAINS: &[&str] = &[
    "aternos.me",
    "minehut.gg",
    "minehut.com",
    "falixsrv.me",
    "falix.gg",
    "ploudos.me",
    "minekeep.gg",
    "freemcserver.net",
];

/// Rejects free sleep-host domains that shut down when empty.
fn is_sleep_host(address: &str) -> bool {
    let host = address
        .trim()
        .split(':')
        .next()
        .unwrap_or("")
        .trim_end_matches('.')
        .to_ascii_lowercase();
    SLEEP_HOST_DOMAINS
        .iter()
        .any(|d| host == *d || host.ends_with(&format!(".{d}")))
}

#[cfg(test)]
mod tests {
    use super::*;

    fn server(name: &str, players: u32, online: bool) -> PublicServer {
        serde_json::from_value(serde_json::json!({
            "id": name, "address": name, "name": name, "players": players, "online": online
        }))
        .unwrap()
    }

    #[test]
    fn sorting_keeps_random_and_puts_silent_servers_last() {
        let all = [
            server("b", 10, true),
            server("a", 500, true),
            server("c", 900, false),
            server("D", 40, true),
        ];
        let names = |sort: Sort| {
            let mut list: Vec<&PublicServer> = all.iter().collect();
            sort.apply(&mut list);
            list.iter()
                .map(|s| s.name.clone())
                .collect::<Vec<_>>()
                .join(",")
        };
        assert_eq!(names(Sort::Random), "b,a,c,D");
        assert_eq!(names(Sort::MostPlayers), "a,D,b,c");
        assert_eq!(names(Sort::FewestPlayers), "b,D,a,c");
        assert_eq!(names(Sort::Name), "a,b,c,D");
    }

    /// Where the parts of each card in a 380px scroll area ended up, laid out like `public_row`.
    fn cards(servers: &[PublicServer], font_scale: f32) -> Vec<(egui::Rect, Card)> {
        let p = crate::theme::palette(arctic_core::settings::ThemeMode::Dark);
        let ctx = egui::Context::default();
        crate::fonts::install_ui(&ctx);
        let input = egui::RawInput {
            screen_rect: Some(egui::Rect::from_min_size(
                egui::Pos2::ZERO,
                vec2(800.0, 800.0),
            )),
            ..Default::default()
        };
        let mut out = Vec::new();
        // Two passes so any layout settling is included.
        for _ in 0..3 {
            out.clear();
            let mut full = ctx.run_ui(input.clone(), |ui| {
                crate::theme::apply(ui.ctx(), p);
                for font in ui.style_mut().text_styles.values_mut() {
                    font.size *= font_scale;
                }
                egui::ScrollArea::vertical()
                    .max_height(LIST_HEIGHT)
                    .auto_shrink([false, false])
                    .show(ui, |ui| {
                        for s in servers {
                            let mut card = Card::default();
                            let r = egui::Frame::new().inner_margin(10.0).show(ui, |ui| {
                                ui.set_width(ui.available_width());
                                card = card_contents(ui, p, s, None);
                            });
                            out.push((r.response.rect, std::mem::take(&mut card)));
                        }
                    });
            });
            full.textures_delta.clear();
        }
        out
    }

    fn rich(name: &str) -> PublicServer {
        let mut s = server(name, 10, true);
        s.cracked = Some(true);
        s.partner = "Partner".into();
        s.tags = vec!["pvp".into(), "survival".into()];
        s.version = "1.8.9".into();
        s.description = "A long description line".into();
        s
    }

    /// The row is as tall as its tallest part plus the 10px margins, the same for every row, and
    /// the vertical centres of the row, icon, text column, buttons and player count coincide.
    fn assert_rows(servers: &[PublicServer], font_scale: f32) -> Vec<(egui::Rect, Card)> {
        let rows = cards(servers, font_scale);
        assert_eq!(rows.len(), servers.len());
        let first = rows[0].0.height();
        for (rect, c) in &rows {
            let h = rect.height();
            assert!(h < LIST_HEIGHT - 20.0, "row stretched: {h}");
            assert!((h - first).abs() < 0.5, "rows differ: {h} vs {first}");
            let content = c.icon.height().max(c.text.height());
            assert!(
                (h - (content + 20.0)).abs() < 1.0,
                "row {h}, content {content}"
            );
            assert!(
                rect.min.x >= -0.5 && rect.max.x <= 800.5,
                "row overflows: {rect:?}"
            );
            let mid = rect.center().y;
            for (what, r) in [
                ("icon", c.icon),
                ("text", c.text),
                ("buttons", c.buttons),
                ("count", c.count),
            ] {
                assert!(
                    (r.center().y - mid).abs() <= 1.0,
                    "{what} centre {} vs row centre {mid}",
                    r.center().y
                );
            }
        }
        rows
    }

    #[test]
    fn plain_rows_are_icon_high_and_centred() {
        let servers: Vec<_> = (0..4).map(|i| server(&format!("s{i}"), 10, true)).collect();
        assert_rows(&servers, 1.0);
    }

    /// Smaller fonts (as on other platforms) leave the text column shorter than the icon.
    #[test]
    fn short_text_is_centred_against_the_icon() {
        let servers: Vec<_> = (0..3).map(|i| server(&format!("s{i}"), 10, true)).collect();
        let rows = assert_rows(&servers, 0.8);
        assert!(rows.iter().all(|(_, c)| c.text.height() < c.icon.height()));
    }

    #[test]
    fn detailed_rows_are_content_high_and_centred() {
        let servers: Vec<_> = (0..4).map(|i| rich(&format!("s{i}"))).collect();
        // Five text lines are taller than the 40px icon on any font: the text sets the height.
        let rows = assert_rows(&servers, 1.0);
        assert!(rows.iter().all(|(_, c)| c.text.height() > c.icon.height()));
    }

    #[test]
    fn sleep_host_domain_check_matches_free_hosts_with_optional_port() {
        assert!(is_sleep_host("myserver.aternos.me"));
        assert!(is_sleep_host("MyServer.ATERNOS.ME:25565"));
        assert!(is_sleep_host("cool.minehut.gg."));
        assert!(is_sleep_host("play.falixsrv.me:19132"));
        assert!(!is_sleep_host("play.hypixel.net"));
        assert!(!is_sleep_host("notaternos.me"));
    }
}
