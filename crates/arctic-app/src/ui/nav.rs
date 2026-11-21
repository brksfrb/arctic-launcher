//! Sidebar: logo, animated navigation, and the account switcher.

use eframe::egui::{
    self, Align2, CornerRadius, CursorIcon, FontId, Popup, PopupCloseBehavior, RectAlign, Sense,
    pos2, vec2,
};

use crate::app::{AddAccount, ArcticApp, Tab};
use crate::art::avatar::paint_face;
use crate::art::icons::{self, Icon};
use crate::art::{self, lerp_color};
use crate::theme::Palette;

const ACCOUNT_HEIGHT: f32 = 52.0;
const ACCOUNT_BOTTOM_GAP: f32 = 4.0;
const CARD_GAP: f32 = 6.0;
const ITEM_HEIGHT: f32 = 40.0;
const ITEM_GAP: f32 = 4.0;
/// The sidebar's rows start a new section here (an index into `Tab::ALL`), with a bigger gap before them.
const SECTION_STARTS: [usize; 3] = [3, 6, 9];
const SECTION_GAP: f32 = 12.0;
/// Highlight slide duration (cubic ease-out, so it feels snappy).
const SLIDE_TIME: f32 = 0.14;

fn tab_info(tab: Tab) -> (Icon, &'static str) {
    match tab {
        Tab::Play => (Icon::Play, "Play"),
        Tab::Accounts => (Icon::User, "Accounts"),
        Tab::Instances => (Icon::Layers, "Instances"),
        Tab::Bedrock => (Icon::Cube, "Bedrock"),
        Tab::Skins => (Icon::Shirt, "Cosmetics"),
        Tab::Together => (Icon::Friends, "Friends"),
        Tab::Screenshots => (Icon::Image, "Screenshots"),
        Tab::Stats => (Icon::Star, "Stats"),
        Tab::Logs => (Icon::Document, "Logs"),
        Tab::Settings => (Icon::Gear, "Settings"),
        Tab::About => (Icon::Info, "About"),
    }
}

impl ArcticApp {
    pub(crate) fn nav(&mut self, ui: &mut egui::Ui) {
        let p = self.palette();
        ui.add_space(4.0);
        art::logo(ui, p);
        ui.add_space(6.0);
        self.profile_chip(ui);
        ui.add_space(12.0);

        let cards_height = self.quick_tip_height(ui)
            + if self.settings.show_sponsor {
                super::sponsor::sidebar_height(ui)
            } else {
                0.0
            }
            + 2.0 * CARD_GAP;
        let selected = nav_menu(ui, p, self.tab, cards_height, |ui| {
            ui.add_space(CARD_GAP);
            self.sponsor_sidebar(ui);
            ui.add_space(CARD_GAP);
            self.quick_tip(ui);
        })
        .inner;
        if let Some(tab) = selected {
            self.set_tab(tab, ui.input(|i| i.time));
        }

        nav_footer(ui, |ui| self.account_switcher(ui));
    }

    fn account_switcher(&mut self, ui: &mut egui::Ui) {
        let p = self.palette();
        let width = ui.available_width();
        let (rect, response) = ui.allocate_exact_size(vec2(width, ACCOUNT_HEIGHT), Sense::click());
        let hover = ui
            .ctx()
            .animate_bool(response.id.with("h"), response.hovered());
        ui.painter().rect_filled(
            rect,
            CornerRadius::same(12),
            lerp_color(p.surface, p.surface_hover, hover),
        );
        let face_rect =
            egui::Rect::from_center_size(rect.left_center() + vec2(26.0, 0.0), vec2(32.0, 32.0));
        match self.accounts.active() {
            Some(account) => {
                paint_face(ui.painter(), face_rect, &self.face(account), p.card_stroke);
                let (name, font) = fit_name(ui, &account.username, 14.5, width - 52.0 - 30.0);
                ui.painter().text(
                    rect.left_center() + vec2(52.0, -8.0),
                    Align2::LEFT_CENTER,
                    name,
                    font,
                    p.text,
                );
                ui.painter().text(
                    rect.left_center() + vec2(52.0, 10.0),
                    Align2::LEFT_CENTER,
                    account.kind_label(),
                    FontId::proportional(11.5),
                    p.muted,
                );
            }
            None => {
                icons::draw(ui.painter(), Icon::User, face_rect.shrink(6.0), p.muted);
                ui.painter().text(
                    rect.left_center() + vec2(52.0, 0.0),
                    Align2::LEFT_CENTER,
                    "Add account",
                    FontId::proportional(14.5),
                    p.text,
                );
            }
        }
        let chevron =
            egui::Rect::from_center_size(rect.right_center() - vec2(18.0, 0.0), vec2(12.0, 12.0));
        icons::draw(ui.painter(), Icon::ChevronDown, chevron, p.muted);
        let response = response.on_hover_cursor(CursorIcon::PointingHand);

        if self.accounts.accounts.is_empty() {
            if response.clicked() {
                self.add_account = AddAccount::Choose;
            }
            return;
        }
        Popup::from_toggle_button_response(&response)
            .align(RectAlign::TOP_START)
            .gap(6.0)
            .width(width + 40.0)
            .close_behavior(PopupCloseBehavior::CloseOnClick)
            .show(|ui| self.switcher_menu(ui));
    }

    fn switcher_menu(&mut self, ui: &mut egui::Ui) {
        let p = self.palette();
        let mut select = None;
        for account in &self.accounts.accounts {
            let active = self.accounts.active.as_deref() == Some(account.id.as_str());
            let (rect, response) =
                ui.allocate_exact_size(vec2(ui.available_width(), 36.0), Sense::click());
            if response.hovered() {
                ui.painter()
                    .rect_filled(rect, CornerRadius::same(8), p.surface_hover);
            }
            let face_rect = egui::Rect::from_center_size(
                rect.left_center() + vec2(18.0, 0.0),
                vec2(22.0, 22.0),
            );
            paint_face(ui.painter(), face_rect, &self.face(account), p.card_stroke);
            let (name, font) = fit_name(ui, &account.username, 14.0, rect.width() - 38.0 - 34.0);
            ui.painter().text(
                rect.left_center() + vec2(38.0, 0.0),
                Align2::LEFT_CENTER,
                name,
                font,
                p.text,
            );
            if active {
                let check = egui::Rect::from_center_size(
                    rect.right_center() - vec2(16.0, 0.0),
                    vec2(14.0, 14.0),
                );
                icons::draw(ui.painter(), Icon::Check, check, p.accent);
            }
            if response.clicked() {
                select = Some(account.id.clone());
            }
        }
        ui.separator();
        if ui.button("Add account…").clicked() {
            self.add_account = AddAccount::Choose;
        }
        if ui.button("Manage accounts").clicked() {
            let now = ui.input(|i| i.time);
            self.set_tab(Tab::Accounts, now);
        }
        if let Some(id) = select {
            self.accounts.set_active(&id);
            self.save_accounts();
        }
    }
}

/// Keep the account reachable while navigation and optional cards share a scroll area.
/// The cards stay at the bottom in a tall window and follow the menu when it overflows.
fn nav_menu(
    ui: &mut egui::Ui,
    p: &Palette,
    selected: Tab,
    cards_height: f32,
    add_cards: impl FnOnce(&mut egui::Ui),
) -> egui::scroll_area::ScrollAreaOutput<Option<Tab>> {
    let menu_height =
        (ui.available_height() - ACCOUNT_HEIGHT - ACCOUNT_BOTTOM_GAP - ui.spacing().item_spacing.y)
            .max(0.0);
    egui::ScrollArea::vertical()
        .id_salt("sidebar_nav_scroll")
        .max_height(menu_height)
        .min_scrolled_height(0.0)
        .show(ui, |ui| {
            let clicked = nav_items(ui, p, selected);
            // A finite, measured minimum lets the existing bottom-up cards overflow
            // into the scrollable content instead of hiding or overlapping the menu.
            let height = ui.available_height().max(cards_height);
            ui.allocate_ui_with_layout(
                vec2(ui.available_width(), height),
                egui::Layout::bottom_up(egui::Align::Min),
                add_cards,
            );
            clicked
        })
}

fn nav_footer(ui: &mut egui::Ui, add_contents: impl FnOnce(&mut egui::Ui)) {
    ui.with_layout(egui::Layout::bottom_up(egui::Align::Min), |ui| {
        ui.add_space(ACCOUNT_BOTTOM_GAP);
        add_contents(ui);
    });
}

fn nav_items(ui: &mut egui::Ui, p: &Palette, selected: Tab) -> Option<Tab> {
    let now = ui.input(|i| i.time);
    let width = ui.available_width();
    let count = Tab::ALL.len() as f32;
    // One allocation for the whole list; rows sit at fixed offsets so
    // the sliding highlight always lines up with them.
    let (area, _) = ui.allocate_exact_size(
        vec2(
            width,
            count * ITEM_HEIGHT
                + (count - 1.0) * ITEM_GAP
                + SECTION_STARTS.len() as f32 * SECTION_GAP,
        ),
        Sense::hover(),
    );
    // The extra gap before a section opens as the highlight slides across it.
    let section_gaps = |index: f32| {
        SECTION_STARTS
            .iter()
            .map(|start| (index - (*start as f32 - 1.0)).clamp(0.0, 1.0))
            .sum::<f32>()
            * SECTION_GAP
    };
    let row_rect = |index: f32| {
        egui::Rect::from_min_size(
            pos2(
                area.left(),
                area.top() + index * (ITEM_HEIGHT + ITEM_GAP) + section_gaps(index),
            ),
            vec2(width, ITEM_HEIGHT),
        )
    };
    let selected_index = Tab::ALL.iter().position(|t| *t == selected).unwrap_or(0) as f32;
    // Follow selection and viewport changes, but let ordinary wheel scrolling stay put.
    let selection_id = ui.id().with("visible_selection");
    let selection = (selected_index as usize, ui.clip_rect().height());
    let previous = ui.data(|d| d.get_temp::<(usize, f32)>(selection_id));
    if previous != Some(selection) {
        ui.scroll_to_rect(row_rect(selected_index), None);
        ui.data_mut(|d| d.insert_temp(selection_id, selection));
    }
    let anim = eased_slide(ui.ctx(), selected_index, now);
    let pill = row_rect(anim);
    ui.painter().rect_filled(
        pill,
        CornerRadius::same(10),
        p.accent_deep.gamma_multiply(0.28),
    );
    let bar = egui::Rect::from_min_size(
        pill.left_top() + vec2(0.0, 10.0),
        vec2(3.0, ITEM_HEIGHT - 20.0),
    );
    ui.painter()
        .rect_filled(bar, CornerRadius::same(2), p.accent);

    let mut clicked = None;
    for (i, tab) in Tab::ALL.into_iter().enumerate() {
        let rect = row_rect(i as f32);
        let response = ui.interact(rect, egui::Id::new(("nav", i)), Sense::click());
        let hover = ui
            .ctx()
            .animate_bool(response.id.with("h"), response.hovered());
        let active = (1.0 - (anim - i as f32).abs()).clamp(0.0, 1.0);
        if tab != selected {
            ui.painter().rect_filled(
                rect,
                CornerRadius::same(10),
                p.surface_hover.gamma_multiply(0.5 * hover),
            );
        }
        let color = lerp_color(lerp_color(p.muted, p.text, hover), p.accent, active);
        let (icon, label) = tab_info(tab);
        let icon_rect =
            egui::Rect::from_center_size(rect.left_center() + vec2(22.0, 0.0), vec2(18.0, 18.0));
        icons::draw(ui.painter(), icon, icon_rect, color);
        ui.painter().text(
            rect.left_center() + vec2(44.0 + 2.0 * hover, 0.0),
            Align2::LEFT_CENTER,
            label,
            FontId::proportional(15.0),
            color,
        );
        if response.on_hover_cursor(CursorIcon::PointingHand).clicked() {
            clicked = Some(tab);
        }
    }
    clicked
}

/// Position of the nav highlight, eased toward `target` (row index).
/// Remembers (from, to, start) in egui memory between frames.
fn eased_slide(ctx: &egui::Context, target: f32, now: f64) -> f32 {
    let id = egui::Id::new("nav_pill_slide");
    let (from, to, start) = ctx
        .data(|d| d.get_temp::<(f32, f32, f64)>(id))
        .unwrap_or((target, target, now));
    let current = from + (to - from) * crate::motion::eased(now, start, SLIDE_TIME);
    let state = if to == target {
        (from, to, start)
    } else {
        (current, target, now)
    };
    ctx.data_mut(|d| d.insert_temp(id, state));
    let t = crate::motion::eased(now, state.2, SLIDE_TIME);
    if t < 1.0 {
        ctx.request_repaint();
    }
    state.0 + (state.1 - state.0) * t
}

/// A name that fits `max` pixels: the font shrinks a little first, then the end becomes "…".
fn fit_name(ui: &egui::Ui, text: &str, size: f32, max: f32) -> (String, FontId) {
    let width = |text: &str, size: f32| {
        ui.painter()
            .layout_no_wrap(
                text.to_owned(),
                FontId::proportional(size),
                egui::Color32::WHITE,
            )
            .size()
            .x
    };
    let mut size = size;
    while width(text, size) > max && size > 11.5 {
        size -= 0.5;
    }
    let mut name = text.to_owned();
    while width(&name, size) > max && name.chars().count() > 1 {
        name.pop();
        name = name.trim_end().to_owned();
        if width(&format!("{name}…"), size) <= max {
            name.push('…');
            break;
        }
    }
    (name, FontId::proportional(size))
}

#[cfg(test)]
mod tests {
    use super::super::quick_tips::{Target, TipAction, tip_card, tip_card_height};
    use super::*;
    use arctic_core::settings::ThemeMode;
    use eframe::egui::{Event, Modifiers, MouseWheelUnit, PointerButton, Pos2, Rect, Vec2};

    const TIP: &str = "Open Settings to change the interface size.";

    struct Sidebar {
        ctx: egui::Context,
        size: Vec2,
        scale: f32,
        time: f64,
        selected: Tab,
        viewport: Rect,
        account: Rect,
        rows: [Rect; Tab::ALL.len()],
        offset: f32,
        show_tip: bool,
        show_sponsor: bool,
        tip: Rect,
        sponsor: Rect,
        tip_action: Option<TipAction>,
    }

    impl Sidebar {
        fn new(height: f32, scale: f32) -> Self {
            let ctx = egui::Context::default();
            crate::theme::apply(&ctx, crate::theme::palette(ThemeMode::Dark));
            let mut sidebar = Self {
                ctx,
                size: vec2(960.0, height) / scale,
                scale,
                time: 0.0,
                selected: Tab::Play,
                viewport: Rect::NOTHING,
                account: Rect::NOTHING,
                rows: [Rect::NOTHING; Tab::ALL.len()],
                offset: 0.0,
                show_tip: false,
                show_sponsor: false,
                tip: Rect::NOTHING,
                sponsor: Rect::NOTHING,
                tip_action: None,
            };
            sidebar.settle();
            sidebar
        }

        fn frame(&mut self, events: Vec<Event>) {
            self.time += 0.1;
            self.tip = Rect::NOTHING;
            self.sponsor = Rect::NOTHING;
            self.tip_action = None;
            let mut input = egui::RawInput {
                screen_rect: Some(Rect::from_min_size(Pos2::ZERO, self.size)),
                time: Some(self.time),
                events,
                ..Default::default()
            };
            input
                .viewports
                .get_mut(&egui::ViewportId::ROOT)
                .unwrap()
                .native_pixels_per_point = Some(self.scale);
            let p = crate::theme::palette(ThemeMode::Dark);
            let output = self.ctx.run_ui(input, |ui| {
                egui::Panel::left("nav")
                    .resizable(false)
                    .exact_size(200.0)
                    .frame(crate::theme::nav_frame(p))
                    .show(ui, |ui| {
                        // Reserve a header before exercising the production menu and footer.
                        // No app constructor: it starts network/background tasks.
                        ui.allocate_exact_size(vec2(ui.available_width(), 140.0), Sense::hover());
                        let cards_height = if self.show_tip {
                            tip_card_height(ui, p, TIP)
                        } else {
                            0.0
                        } + if self.show_sponsor {
                            super::super::sponsor::sidebar_height(ui)
                        } else {
                            0.0
                        } + 2.0 * CARD_GAP;
                        let menu = nav_menu(ui, p, self.selected, cards_height, |ui| {
                            ui.add_space(CARD_GAP);
                            if self.show_sponsor {
                                self.sponsor = super::super::sponsor::sidebar_row(ui, p).rect;
                            }
                            ui.add_space(CARD_GAP);
                            if self.show_tip {
                                let tip = ui.scope(|ui| {
                                    tip_card(ui, p, TIP, Some(Target::Tab(Tab::Settings)))
                                });
                                self.tip = tip.response.rect;
                                self.tip_action = tip.inner;
                                // Apply the same navigation action as open_quick_tip; the menu
                                // sees the new selection on the next frame.
                                if let Some(TipAction::Open(Target::Tab(tab))) = self.tip_action {
                                    self.selected = tab;
                                }
                            }
                        });
                        self.viewport = menu.inner_rect;
                        self.offset = menu.state.offset.y;
                        if let Some(tab) = menu.inner {
                            self.selected = tab;
                        }
                        nav_footer(ui, |ui| {
                            self.account = ui
                                .allocate_exact_size(
                                    vec2(ui.available_width(), ACCOUNT_HEIGHT),
                                    Sense::click(),
                                )
                                .0;
                        });
                        for (i, row) in self.rows.iter_mut().enumerate() {
                            *row = ui
                                .ctx()
                                .read_response(egui::Id::new(("nav", i)))
                                .unwrap()
                                .rect;
                        }
                    });
            });
            output.drop_without_applying_deltas();
            let screen = Rect::from_min_size(Pos2::ZERO, self.size);
            assert!(
                screen.contains_rect(self.account),
                "account was clipped: {:?}",
                self.account
            );
            assert!(
                self.viewport.bottom() <= self.account.top(),
                "navigation overlaps the account"
            );
        }

        fn settle(&mut self) {
            for _ in 0..12 {
                self.frame(Vec::new());
            }
        }

        fn wheel(&mut self, unit: MouseWheelUnit, delta: f32, pos: Pos2) {
            self.frame(vec![
                Event::PointerMoved(pos),
                Event::MouseWheel {
                    unit,
                    delta: vec2(0.0, delta),
                    modifiers: Modifiers::NONE,
                },
            ]);
        }

        fn click(&mut self, pos: Pos2) {
            self.frame(vec![
                Event::PointerMoved(pos),
                Event::PointerButton {
                    pos,
                    button: PointerButton::Primary,
                    pressed: true,
                    modifiers: Modifiers::NONE,
                },
                Event::PointerButton {
                    pos,
                    button: PointerButton::Primary,
                    pressed: false,
                    modifiers: Modifiers::NONE,
                },
            ]);
        }

        fn row(&self, tab: Tab) -> Rect {
            self.rows[Tab::ALL.iter().position(|item| *item == tab).unwrap()]
        }
    }

    #[test]
    fn wheel_and_trackpad_reach_and_click_the_last_item_then_scroll_back() {
        for (unit, delta) in [(MouseWheelUnit::Line, 3.0), (MouseWheelUnit::Point, 31.5)] {
            for scale in [0.8, 1.0, 1.5, 2.0] {
                let mut sidebar = Sidebar::new(620.0, scale);
                let overflows = !sidebar.viewport.contains_rect(sidebar.row(Tab::About));
                for _ in 0..30 {
                    sidebar.wheel(unit, -delta, sidebar.viewport.center());
                }
                sidebar.settle();
                assert_eq!(sidebar.offset > 0.0, overflows);
                assert!(
                    sidebar.viewport.contains_rect(sidebar.row(Tab::About)),
                    "About unreachable at scale {scale}"
                );
                // The selection is still Play: idle frames must not undo a user's scroll.
                assert_eq!(sidebar.selected, Tab::Play);
                sidebar.click(sidebar.row(Tab::About).center());
                sidebar.settle();
                assert_eq!(sidebar.selected, Tab::About);
                for _ in 0..30 {
                    sidebar.wheel(unit, delta, sidebar.viewport.center());
                }
                sidebar.settle();
                assert!(sidebar.offset.abs() < 0.01);
                assert!(sidebar.viewport.contains_rect(sidebar.row(Tab::Play)));
                assert_eq!(sidebar.selected, Tab::About);
                sidebar.click(sidebar.row(Tab::Play).center());
                assert_eq!(sidebar.selected, Tab::Play);
            }
        }
    }

    #[test]
    fn account_wheel_does_not_scroll_the_menu_and_hidden_rows_do_not_take_clicks() {
        let mut sidebar = Sidebar::new(620.0, 1.0);
        let original = sidebar.offset;
        for _ in 0..5 {
            sidebar.wheel(MouseWheelUnit::Line, -3.0, sidebar.account.center());
        }
        sidebar.settle();
        assert_eq!(sidebar.offset, original);
        // The clipped menu continues behind the footer, but must not take its click.
        sidebar.click(sidebar.account.center());
        assert_eq!(sidebar.selected, Tab::Play);
    }

    #[test]
    fn selection_follows_resize_and_scale_without_changing_the_footer() {
        let mut sidebar = Sidebar::new(1000.0, 1.0);
        assert!(sidebar.viewport.contains_rect(sidebar.row(Tab::About)));
        sidebar.selected = Tab::About;
        sidebar.settle();
        for scale in [1.0, 1.25, 1.5, 2.0] {
            sidebar.size = vec2(960.0, 620.0) / scale;
            sidebar.scale = scale;
            sidebar.settle();
            assert!(
                sidebar.viewport.contains_rect(sidebar.row(Tab::About)),
                "selected row lost after resize/scale {scale}"
            );
            sidebar.selected = Tab::Play;
            sidebar.settle();
            assert!(sidebar.viewport.contains_rect(sidebar.row(Tab::Play)));
            sidebar.selected = Tab::About;
            sidebar.settle();
            assert!(sidebar.viewport.contains_rect(sidebar.row(Tab::About)));
        }
        sidebar.size = vec2(960.0, 1000.0);
        sidebar.scale = 1.0;
        sidebar.settle();
        assert!(
            sidebar.offset.abs() < 0.01,
            "old scroll offset survived growing the window"
        );
        assert!(sidebar.viewport.contains_rect(sidebar.row(Tab::Play)));
        assert!(sidebar.viewport.contains_rect(sidebar.row(Tab::About)));
    }

    #[test]
    fn quick_tip_and_supporter_remain_reachable_in_a_short_scaled_sidebar() {
        for (show_tip, show_sponsor) in [(false, false), (true, false), (false, true), (true, true)]
        {
            for scale in [1.0, 1.5, 2.0] {
                let mut sidebar = Sidebar::new(620.0, scale);
                sidebar.show_tip = show_tip;
                sidebar.show_sponsor = show_sponsor;
                sidebar.settle();
                let natural_tip_height = sidebar.tip.height();
                assert_eq!(sidebar.tip.is_positive(), show_tip);
                assert_eq!(sidebar.sponsor.is_positive(), show_sponsor);
                let mut clicked_tip = !show_tip;
                let mut returned_to_tip = !show_tip;
                let mut saw_sponsor = !show_sponsor;
                for _ in 0..100 {
                    sidebar.wheel(MouseWheelUnit::Point, -10.0, sidebar.viewport.center());
                    sidebar.settle();
                    if show_tip && sidebar.viewport.contains_rect(sidebar.tip) {
                        if clicked_tip {
                            returned_to_tip = true;
                        } else {
                            sidebar.click(sidebar.tip.center());
                            assert_eq!(
                                sidebar.tip_action,
                                Some(TipAction::Open(Target::Tab(Tab::Settings)))
                            );
                            assert_eq!(sidebar.selected, Tab::Settings);
                            sidebar.settle();
                            assert!(
                                sidebar.viewport.contains_rect(sidebar.row(Tab::Settings)),
                                "tip navigation did not reveal Settings"
                            );
                            clicked_tip = true;
                        }
                    }
                    if show_sponsor {
                        saw_sponsor |= sidebar.viewport.contains_rect(sidebar.sponsor);
                    }
                    if show_tip {
                        assert_eq!(
                            sidebar.tip.height(),
                            natural_tip_height,
                            "scrolling shortened the tip"
                        );
                    }
                    if clicked_tip && returned_to_tip && saw_sponsor {
                        break;
                    }
                }
                assert!(clicked_tip, "quick tip unreachable at scale {scale}");
                assert!(
                    returned_to_tip,
                    "selection snapped back instead of allowing scroll to tip"
                );
                assert!(saw_sponsor, "supporter row unreachable at scale {scale}");
                assert_eq!(sidebar.tip.is_positive(), show_tip);
                assert_eq!(sidebar.sponsor.is_positive(), show_sponsor);
            }
        }
    }

    #[test]
    fn cards_keep_their_bottom_position_in_a_tall_window() {
        let mut sidebar = Sidebar::new(1000.0, 1.0);
        sidebar.show_tip = true;
        sidebar.show_sponsor = true;
        sidebar.settle();
        let gap = sidebar.account.top() - sidebar.sponsor.bottom();
        assert!(sidebar.viewport.contains_rect(sidebar.tip));
        assert!(sidebar.viewport.contains_rect(sidebar.sponsor));
        assert!(sidebar.tip.top() > sidebar.row(Tab::About).bottom());
        sidebar.size.y += 180.0;
        sidebar.settle();
        assert_eq!(sidebar.account.top() - sidebar.sponsor.bottom(), gap);
        assert!(sidebar.offset.abs() < 0.01);
    }
}
