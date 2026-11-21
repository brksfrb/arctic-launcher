//! "Quick tip" in the sidebar: one of Arctic's features at a time, a new one every few minutes,
//! opening where it lives when clicked. Settings → "Show quick tips" hides it.

use std::time::{Duration, Instant};

use eframe::egui::{self, Align2, CursorIcon, FontId, Sense, vec2};

use crate::app::{ArcticApp, Tab};
use crate::art::icons::{self, Icon};
use crate::theme::Palette;

/// How long one tip stays.
const TIP_EVERY: Duration = Duration::from_secs(5 * 60);
const PAD: f32 = 8.0;
const LABEL_HEIGHT: f32 = 12.0;
const TEXT_SIZE: f32 = 11.5;
/// The short card (no heading, two lines at most) when the window is too short for the whole one.
const SHORT_ROWS: usize = 2;
const SHORT_PAD: f32 = 7.0;
/// Room the sidebar's menu keeps above the card; without it the card isn't shown.
const MENU_ROOM: f32 = 4.0;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(super) enum Target {
    Tab(Tab),
    Settings(&'static str),
    Migrate,
    Share,
    Discover,
    PlayTogether,
    Gallery,
    Cosmetic(&'static str),
    Modpacks,
    Instances,
    Shaders,
    Instance(crate::ui::InstancePage),
    InstanceSetting(&'static str),
}

/// A tip and where clicking it goes (`None`: it's in game, nothing to open).
const TIPS: &[(&str, Option<Target>)] = &[
    (
        "Drag servers to put your favorites first.",
        Some(Target::Tab(Tab::Play)),
    ),
    (
        "Discover servers finds new places to play.",
        Some(Target::Discover),
    ),
    ("Right Shift in game moves or hides any HUD widget.", None),
    ("Controllers work in game on every version.", None),
    (
        "Tier Tags show PvP tiers by names (Right Shift in game).",
        None,
    ),
    (
        "Capes, wings, pets and emotes are free.",
        Some(Target::Tab(Tab::Skins)),
    ),
    (
        "Cosmetics → Skin gallery: free skins to try on.",
        Some(Target::Gallery),
    ),
    (
        "Glasses off your eyes? Nudge face items in Cosmetics.",
        Some(Target::Cosmetic("face")),
    ),
    (
        "Shoulder pets can sit on either shoulder.",
        Some(Target::Cosmetic("shoulders")),
    ),
    (
        "Play together without a server: share an invite code.",
        Some(Target::PlayTogether),
    ),
    (
        "Friends see where you play and join in one click.",
        Some(Target::Tab(Tab::Together)),
    ),
    (
        "F9 saves the last 30 seconds; F10 starts or stops a recording.",
        Some(Target::Instance(crate::ui::InstancePage::Replays)),
    ),
    (
        "All your screenshots, every instance, one place.",
        Some(Target::Tab(Tab::Screenshots)),
    ),
    (
        "Modrinth modpacks install as their own instance.",
        Some(Target::Modpacks),
    ),
    (
        "Mods that would stop the game get fixed before it starts.",
        Some(Target::Instances),
    ),
    (
        "An instance can keep its worlds on any drive.",
        Some(Target::InstanceSetting("Game folder")),
    ),
    (
        "Shaders: find and enable them in Packs & shaders.",
        Some(Target::Shaders),
    ),
    (
        "Short on space? Move Arctic in Settings → Storage.",
        Some(Target::Settings("Storage")),
    ),
    (
        "Bring instances and HUDs from other launchers.",
        Some(Target::Migrate),
    ),
    ("Share your setup or a HUD as a code.", Some(Target::Share)),
    (
        "Try the Glass theme in Settings → Appearance.",
        Some(Target::Settings("Appearance")),
    ),
    (
        "One switch adds Sodium and friends for more FPS.",
        Some(Target::Settings("Boost FPS with performance mods")),
    ),
    (
        "Voice chat works in shared worlds and SVC servers.",
        Some(Target::Settings("Voice chat")),
    ),
    (
        "Animated capes too busy? Freeze them in Settings.",
        Some(Target::Settings("Freeze animated capes and cosmetics")),
    ),
    (
        "Crashes are explained, and fixed where Arctic can.",
        Some(Target::Tab(Tab::Logs)),
    ),
    (
        "Every game's log is kept in Logs.",
        Some(Target::Tab(Tab::Logs)),
    ),
    (
        "Profiles keep accounts and instances apart (top left).",
        None,
    ),
    (
        "Auto Reconnect brings you back when a server drops you.",
        None,
    ),
    ("Waypoints and a minimap come with the Arctic Client.", None),
    ("The arctic command does it all too: arctic --help.", None),
];

#[derive(Default)]
pub struct QuickTips {
    /// Index into `TIPS` and when it was picked.
    current: Option<(usize, Instant)>,
    pending_target: Option<Target>,
}

impl QuickTips {
    /// Reveal the destination only when that actual widget has been laid out.
    /// A page's old scroll offset must not hide the requested controls.
    pub(super) fn reveal_target(&mut self, target: Target, response: &egui::Response) {
        if self.pending_target == Some(target) && response.rect.is_positive() {
            response.scroll_to_me(Some(egui::Align::Min));
            self.pending_target = None;
        }
    }

    fn index(&mut self) -> usize {
        let pinned = crate::devshot::enabled()
            .then(|| std::env::var("ARCTIC_DEVSHOT_TIP").ok())
            .flatten()
            .and_then(|v| v.parse::<usize>().ok())
            .filter(|i| *i < TIPS.len());
        pinned.unwrap_or_else(|| self.tip(Instant::now()))
    }

    /// The tip to show now: a different random one every `TIP_EVERY`.
    fn tip(&mut self, now: Instant) -> usize {
        match self.current {
            Some((i, since)) if now.duration_since(since) < TIP_EVERY => i,
            last => {
                let next = pick(last.map(|(i, _)| i));
                self.current = Some((next, now));
                next
            }
        }
    }

    fn skip(&mut self) {
        let next = pick(self.current.map(|(i, _)| i));
        self.current = Some((next, Instant::now()));
    }
}

/// A random tip other than `last`.
fn pick(last: Option<usize>) -> usize {
    let seed = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map_or(0, |d| d.subsec_nanos() as usize ^ d.as_secs() as usize);
    let n = TIPS.len();
    match last {
        Some(last) if n > 1 => (last + 1 + seed % (n - 1)) % n,
        _ => seed % n,
    }
}

impl ArcticApp {
    fn open_quick_tip(&mut self, target: Target, now: f64) {
        self.quick_tips.pending_target = None;
        super::settings::clear_tip_target();
        match target {
            Target::Tab(tab) => self.set_tab(tab, now),
            Target::Settings(section) => {
                self.set_tab(Tab::Settings, now);
                super::settings::open_section(section);
            }
            Target::PlayTogether => self.set_tab(Tab::Together, now),
            Target::Migrate => self.open_migrate(),
            Target::Share => self.open_share(None),
            Target::Discover => {
                self.set_tab(Tab::Play, now);
                self.open_discover();
            }
            Target::Gallery => {
                self.ensure_skin_library();
                self.set_tab(Tab::Skins, now);
                self.skins.section = super::skins::Section::Skins;
                self.skins.view = super::skins::SkinsView::Gallery;
            }
            Target::Cosmetic(slot) => {
                self.ensure_skin_library();
                self.set_tab(Tab::Skins, now);
                self.skins.section = super::skins::Section::Slot(slot);
            }
            Target::Instances => {
                self.set_tab(Tab::Instances, now);
                self.inst.modpacks_open = false;
                self.inst.open = None;
            }
            Target::Modpacks => {
                self.set_tab(Tab::Instances, now);
                self.inst.modpacks_open = true;
            }
            Target::Shaders => {
                self.open_quick_tip(Target::Instance(crate::ui::InstancePage::Packs), now);
                self.inst.packs.show_shaders();
            }
            Target::InstanceSetting(_) => {
                self.open_quick_tip(Target::Instance(crate::ui::InstancePage::Settings), now);
            }
            Target::Instance(page) => {
                self.set_tab(Tab::Instances, now);
                self.inst.modpacks_open = false;
                let id = self.selected_instance().id.clone();
                self.open_instance(&id);
                self.inst.page = page;
            }
        }
        self.quick_tips.pending_target = match target {
            Target::Tab(Tab::Play | Tab::Together)
            | Target::PlayTogether
            | Target::Instances
            | Target::Modpacks
            | Target::Instance(_)
            | Target::InstanceSetting(_) => Some(target),
            Target::Shaders => Some(Target::Instance(crate::ui::InstancePage::Packs)),
            _ => None,
        };
    }

    /// Sidebar, above the supporter row: a feature worth knowing.
    pub(crate) fn quick_tip(&mut self, ui: &mut egui::Ui) {
        if !self.settings.quick_tips {
            return;
        }
        let p = self.palette();
        let index = self.quick_tips.index();
        let (text, target) = TIPS[index];
        match tip_card(ui, p, text, target) {
            Some(TipAction::Next) => self.quick_tips.skip(),
            Some(TipAction::Open(target)) => self.open_quick_tip(target, ui.input(|i| i.time)),
            None => {}
        }
    }

    /// Space for the full card, including the room it keeps above itself.
    pub(crate) fn quick_tip_height(&mut self, ui: &egui::Ui) -> f32 {
        if !self.settings.quick_tips {
            return 0.0;
        }
        let index = self.quick_tips.index();
        tip_card_height(ui, self.palette(), TIPS[index].0)
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(super) enum TipAction {
    Next,
    Open(Target),
}

fn tip_galley(ui: &egui::Ui, p: &Palette, text: &str) -> std::sync::Arc<egui::Galley> {
    ui.painter().layout(
        text.to_owned(),
        FontId::proportional(TEXT_SIZE),
        p.text,
        ui.available_width() - 2.0 * PAD,
    )
}

pub(super) fn tip_card_height(ui: &egui::Ui, p: &Palette, text: &str) -> f32 {
    PAD + LABEL_HEIGHT + 2.0 + tip_galley(ui, p, text).size().y + PAD + MENU_ROOM
}

/// Paint and hit-test against this frame's layout, in egui points (including display scaling).
pub(super) fn tip_card(
    ui: &mut egui::Ui,
    p: &Palette,
    text: &str,
    target: Option<Target>,
) -> Option<TipAction> {
    let width = ui.available_width();
    let galley = tip_galley(ui, p, text);
    let height = PAD + LABEL_HEIGHT + 2.0 + galley.size().y + PAD;
    let room = ui.available_height() - MENU_ROOM;
    // A short window: the short card (the whole tip on hover), or nothing; the menu comes first.
    if room < height {
        return tip_card_short(ui, p, room, text, target);
    }
    let (rect, response) = ui.allocate_exact_size(vec2(width, height), Sense::click());
    let hovered = response.hovered();
    let fill = p.text.gamma_multiply(if hovered { 0.08 } else { 0.04 });
    ui.painter().rect_filled(rect, 10.0, fill);
    let label_y = rect.top() + PAD + LABEL_HEIGHT / 2.0;
    icons::draw(
        ui.painter(),
        Icon::StarFilled,
        egui::Rect::from_center_size(
            egui::pos2(rect.left() + PAD + 6.0, label_y),
            vec2(12.0, 12.0),
        ),
        p.accent,
    );
    ui.painter().text(
        egui::pos2(rect.left() + PAD + 17.0, label_y),
        Align2::LEFT_CENTER,
        "Quick tip",
        FontId::proportional(10.5),
        p.accent,
    );
    // Another tip, right away.
    let next = egui::Rect::from_center_size(
        egui::pos2(rect.right() - PAD - 4.0, label_y),
        vec2(18.0, 18.0),
    );
    let next_response = ui
        .interact(next, ui.id().with("quick_tip_next"), Sense::click())
        .on_hover_cursor(CursorIcon::PointingHand)
        .on_hover_text("Another tip");
    icons::draw(
        ui.painter(),
        Icon::ChevronDown,
        next.shrink(3.0),
        if next_response.hovered() {
            p.text
        } else {
            p.muted
        },
    );
    let text_color = if hovered { p.text } else { p.muted };
    ui.painter().galley(
        egui::pos2(rect.left() + PAD, rect.top() + PAD + LABEL_HEIGHT + 2.0),
        galley,
        text_color,
    );
    if next_response.clicked() {
        return Some(TipAction::Next);
    }
    let response = match target {
        Some(_) => response.on_hover_cursor(CursorIcon::PointingHand),
        None => response,
    };
    response
        .clicked()
        .then_some(target)
        .flatten()
        .map(TipAction::Open)
}

/// The tip without its heading, on two lines at most (cut short; all of it on hover), if
/// that fits in `room`.
fn tip_card_short(
    ui: &mut egui::Ui,
    p: &Palette,
    room: f32,
    text: &str,
    target: Option<Target>,
) -> Option<TipAction> {
    let width = ui.available_width();
    let text_left = SHORT_PAD + 17.0;
    let mut job = egui::text::LayoutJob::single_section(
        text.to_owned(),
        egui::TextFormat::simple(FontId::proportional(TEXT_SIZE), p.muted),
    );
    job.wrap = egui::text::TextWrapping {
        max_width: width - text_left - SHORT_PAD,
        max_rows: SHORT_ROWS,
        break_anywhere: false,
        overflow_character: Some('…'),
    };
    let galley = ui.painter().layout_job(job);
    let height = galley.size().y + 2.0 * SHORT_PAD;
    if room < height {
        return None;
    }
    let (rect, response) = ui.allocate_exact_size(vec2(width, height), Sense::click());
    let hovered = response.hovered();
    ui.painter().rect_filled(
        rect,
        8.0,
        p.text.gamma_multiply(if hovered { 0.08 } else { 0.04 }),
    );
    let first_row = rect.top() + SHORT_PAD + TEXT_SIZE * 0.65;
    icons::draw(
        ui.painter(),
        Icon::StarFilled,
        egui::Rect::from_center_size(
            egui::pos2(rect.left() + SHORT_PAD + 6.0, first_row),
            vec2(12.0, 12.0),
        ),
        p.accent,
    );
    let color = if hovered { p.text } else { p.muted };
    ui.painter().galley(
        egui::pos2(rect.left() + text_left, rect.top() + SHORT_PAD),
        galley,
        color,
    );
    let response = response.on_hover_text(format!("Quick tip: {text}"));
    let response = match target {
        Some(_) => response.on_hover_cursor(CursorIcon::PointingHand),
        None => response,
    };
    response
        .clicked()
        .then_some(target)
        .flatten()
        .map(TipAction::Open)
}

#[cfg(test)]
mod tests {
    use super::*;
    use egui::{Event, Modifiers, PointerButton, Pos2, Rect, Vec2};

    #[derive(Clone, Copy)]
    struct Layout {
        pixels: Vec2,
        native_scale: f32,
        zoom: f32,
        room: f32,
    }

    const NORMAL: Layout = Layout {
        pixels: vec2(960.0, 720.0),
        native_scale: 1.0,
        zoom: 1.0,
        room: 200.0,
    };

    fn frame(
        ctx: &egui::Context,
        layout: Layout,
        tip: (&str, Option<Target>),
        click: Option<Pos2>,
    ) -> (Rect, Option<TipAction>) {
        ctx.set_zoom_factor(layout.zoom);
        let mut input = egui::RawInput {
            screen_rect: Some(Rect::from_min_size(
                Pos2::ZERO,
                layout.pixels / (layout.native_scale * ctx.zoom_factor()),
            )),
            ..Default::default()
        };
        input
            .viewports
            .get_mut(&egui::ViewportId::ROOT)
            .unwrap()
            .native_pixels_per_point = Some(layout.native_scale);
        if let Some(pos) = click {
            input.events = vec![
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
            ];
        }
        let mut result = (Rect::NOTHING, None);
        ctx.run_ui(input, |ui| {
            let bottom = ui.ctx().content_rect().bottom() - 70.0;
            let mut footer = ui.new_child(
                egui::UiBuilder::new()
                    .id_salt("tip_test_footer")
                    .max_rect(Rect::from_min_size(
                        egui::pos2(12.0, bottom - layout.room),
                        vec2(180.0, layout.room),
                    ))
                    .layout(egui::Layout::bottom_up(egui::Align::Min)),
            );
            let action = tip_card(
                &mut footer,
                crate::theme::palette(arctic_core::settings::ThemeMode::Default),
                tip.0,
                tip.1,
            );
            result = (footer.min_rect(), action);
        })
        .drop_without_applying_deltas();
        assert!((ctx.pixels_per_point() - layout.native_scale * layout.zoom).abs() < 1e-5);
        result
    }

    fn settle(ctx: &egui::Context, layout: Layout, tip: (&str, Option<Target>)) -> Rect {
        let mut rect = Rect::NOTHING;
        for _ in 0..3 {
            (rect, _) = frame(ctx, layout, tip, None);
        }
        rect
    }

    fn tip_containing(text: &str) -> (&'static str, Option<Target>) {
        TIPS.iter()
            .copied()
            .find(|(t, _)| t.contains(text))
            .unwrap()
    }

    #[test]
    fn tip_clicks_keep_the_specific_destination_after_resize_and_scale() {
        // These used to open only a top-level tab, leaving the described control hidden.
        for (text, expected) in [
            ("Drag servers", Target::Tab(Tab::Play)),
            ("Play together without", Target::PlayTogether),
            ("Discover servers", Target::Discover),
            ("Skin gallery", Target::Gallery),
            (
                "F9 saves",
                Target::Instance(crate::ui::InstancePage::Replays),
            ),
            ("any drive", Target::InstanceSetting("Game folder")),
            ("Short on space", Target::Settings("Storage")),
            (
                "more FPS",
                Target::Settings("Boost FPS with performance mods"),
            ),
            ("Voice chat", Target::Settings("Voice chat")),
            ("Share your setup", Target::Share),
        ] {
            let ctx = egui::Context::default();
            let tip = tip_containing(text);
            for layout in [
                NORMAL,
                Layout {
                    pixels: vec2(800.0, 600.0),
                    room: 50.0,
                    ..NORMAL
                },
                Layout {
                    pixels: vec2(1200.0, 900.0),
                    native_scale: 2.0,
                    zoom: 1.5,
                    ..NORMAL
                },
                Layout {
                    pixels: vec2(1000.0, 750.0),
                    native_scale: 1.25,
                    zoom: 0.8,
                    room: 50.0,
                },
            ] {
                let rect = settle(&ctx, layout, tip);
                assert!(rect.is_positive(), "tip is hidden: {text}");
                // The body remains clickable in both the full and two-line cards.
                let pos = rect.center_bottom() - vec2(0.0, 8.0);
                assert_eq!(
                    frame(&ctx, layout, tip, Some(pos)).1,
                    Some(TipAction::Open(expected)),
                    "{text}"
                );
            }
        }
    }

    #[test]
    fn another_tip_arrow_tracks_the_card_and_does_not_open_the_destination() {
        let ctx = egui::Context::default();
        let tip = tip_containing("Short on space");
        let old_rect = settle(&ctx, NORMAL, tip);
        let arrow = |rect: Rect| {
            egui::pos2(
                rect.right() - PAD - 4.0,
                rect.top() + PAD + LABEL_HEIGHT / 2.0,
            )
        };
        assert_eq!(
            frame(&ctx, NORMAL, tip, Some(arrow(old_rect))).1,
            Some(TipAction::Next)
        );

        let resized = Layout {
            pixels: vec2(1400.0, 1000.0),
            native_scale: 2.0,
            zoom: 1.25,
            ..NORMAL
        };
        let rect = settle(&ctx, resized, tip);
        assert!(!rect.contains(arrow(old_rect)));
        assert_eq!(frame(&ctx, resized, tip, Some(arrow(old_rect))).1, None);
        assert_eq!(
            frame(&ctx, resized, tip, Some(arrow(rect))).1,
            Some(TipAction::Next)
        );

        // The compact card has no arrow: its whole painted area opens the feature.
        let compact = Layout {
            room: 50.0,
            ..resized
        };
        let rect = settle(&ctx, compact, tip);
        assert_eq!(
            frame(&ctx, compact, tip, Some(arrow(rect))).1,
            Some(TipAction::Open(Target::Settings("Storage")))
        );
    }

    #[test]
    fn hidden_and_in_game_tips_have_no_navigation_target() {
        let ctx = egui::Context::default();
        let tip = tip_containing("Short on space");
        let rect = settle(&ctx, NORMAL, tip);
        let hidden = Layout {
            room: 10.0,
            ..NORMAL
        };
        settle(&ctx, hidden, tip);
        assert_eq!(frame(&ctx, hidden, tip, Some(rect.center())).1, None);

        let tip = tip_containing("Right Shift in game moves");
        for room in [200.0, 50.0] {
            let layout = Layout { room, ..NORMAL };
            let rect = settle(&ctx, layout, tip);
            assert_eq!(
                frame(
                    &ctx,
                    layout,
                    tip,
                    Some(rect.center_bottom() - vec2(0.0, 8.0))
                )
                .1,
                None
            );
        }
    }

    fn instance_frame(
        ctx: &egui::Context,
        tips: &mut QuickTips,
        layout: Layout,
        rendered: Target,
        preceding: f32,
        saved_offset: Option<f32>,
    ) -> (Rect, Rect, f32) {
        ctx.set_zoom_factor(layout.zoom);
        let mut input = egui::RawInput {
            screen_rect: Some(Rect::from_min_size(
                Pos2::ZERO,
                layout.pixels / (layout.native_scale * ctx.zoom_factor()),
            )),
            ..Default::default()
        };
        input
            .viewports
            .get_mut(&egui::ViewportId::ROOT)
            .unwrap()
            .native_pixels_per_point = Some(layout.native_scale);
        let mut result = (Rect::NOTHING, Rect::NOTHING, 0.0);
        ctx.run_ui(input, |ui| {
            let mut scroll = egui::ScrollArea::vertical()
                .id_salt("instance_tip_target_test")
                .auto_shrink(false)
                .animated(false);
            if let Some(offset) = saved_offset {
                scroll = scroll.vertical_scroll_offset(offset);
            }
            let shown = scroll.show(ui, |ui| {
                // Both the text reflow and the preceding cards can change before
                // the target is rendered. No earlier screen coordinates are used.
                ui.label(
                    "Instance settings and details that can wrap on a narrow window. ".repeat(12),
                );
                ui.add_space(preceding);
                let response = ui.allocate_response(vec2(200.0, 40.0), Sense::click());
                tips.reveal_target(rendered, &response);
                ui.add_space(2500.0);
                response.rect
            });
            result = (shown.inner, shown.inner_rect, shown.state.offset.y);
        })
        .drop_without_applying_deltas();
        assert!((ctx.pixels_per_point() - layout.native_scale * layout.zoom).abs() < 1e-5);
        result
    }

    #[test]
    fn instance_tip_reveals_only_its_current_response_after_reflow_and_saved_scroll() {
        for target in [
            Target::InstanceSetting("Game folder"),
            Target::Instance(crate::ui::InstancePage::Packs),
            Target::Instance(crate::ui::InstancePage::Replays),
            Target::Modpacks,
            Target::Instances,
            Target::Tab(Tab::Play),
            Target::PlayTogether,
        ] {
            let ctx = egui::Context::default();
            let mut tips = QuickTips::default();
            for layout in [
                NORMAL,
                Layout {
                    pixels: vec2(1200.0, 900.0),
                    native_scale: 2.0,
                    zoom: 1.5,
                    ..NORMAL
                },
                Layout {
                    pixels: vec2(800.0, 600.0),
                    native_scale: 1.25,
                    zoom: 0.8,
                    ..NORMAL
                },
            ] {
                // Seed the persisted per-page scroll as though a previous
                // Instances subpage had been scrolled far down.
                instance_frame(&ctx, &mut tips, NORMAL, target, 100.0, Some(1500.0));
                let (rect, viewport, offset) =
                    instance_frame(&ctx, &mut tips, NORMAL, target, 100.0, None);
                assert!(!viewport.intersects(rect), "target should start offscreen");
                assert!((offset - 1500.0).abs() < 1.0);

                tips.pending_target = Some(target);
                // Resize and change display/interface scaling while the
                // requested control is absent. A different control must
                // neither consume nor redirect the request.
                let (_, _, offset) = instance_frame(
                    &ctx,
                    &mut tips,
                    layout,
                    Target::Tab(Tab::Accounts),
                    520.0,
                    None,
                );
                assert_eq!(tips.pending_target, Some(target));
                assert!((offset - 1500.0).abs() < 1.0);

                instance_frame(&ctx, &mut tips, layout, target, 520.0, None);
                assert_eq!(tips.pending_target, None);
                let (rect, viewport, _) =
                    instance_frame(&ctx, &mut tips, layout, target, 520.0, None);
                assert!(
                    viewport.expand(1.0).contains_rect(rect),
                    "{target:?} was not revealed at its current layout: {rect:?} vs {viewport:?}"
                );

                // Once revealed, ordinary user scrolling must stay where the
                // user leaves it; rendering the same target must not snap back.
                instance_frame(&ctx, &mut tips, layout, target, 520.0, Some(1500.0));
                let (rect, viewport, offset) =
                    instance_frame(&ctx, &mut tips, layout, target, 520.0, None);
                assert!((offset - 1500.0).abs() < 1.0);
                assert!(!viewport.intersects(rect));
            }
        }
    }

    #[test]
    fn a_loading_target_keeps_its_request_until_the_control_exists() {
        let ctx = egui::Context::default();
        let target = Target::Tab(Tab::Play);
        let mut tips = QuickTips {
            pending_target: Some(target),
            ..Default::default()
        };
        ctx.run_ui(Default::default(), |ui| {
            // The server section returns before painting while its list loads.
            let loading = ui.scope(|_| {});
            tips.reveal_target(target, &loading.response);
            assert_eq!(tips.pending_target, Some(target));
            let ready = ui.button("Servers");
            tips.reveal_target(target, &ready);
            assert_eq!(tips.pending_target, None);
        })
        .drop_without_applying_deltas();
    }

    #[test]
    fn a_new_tip_is_never_the_same_as_the_last() {
        for last in 0..TIPS.len() {
            for _ in 0..20 {
                assert_ne!(pick(Some(last)), last);
            }
        }
    }

    #[test]
    fn a_tip_stays_for_five_minutes() {
        let mut tips = QuickTips::default();
        let start = Instant::now();
        let first = tips.tip(start);
        assert_eq!(tips.tip(start + Duration::from_secs(60)), first);
        assert_ne!(tips.tip(start + TIP_EVERY + Duration::from_secs(1)), first);
    }
}
