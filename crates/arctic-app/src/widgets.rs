//! Reusable, animated widgets built on the theme palette.

use eframe::egui::{
    self, Align2, Color32, CornerRadius, CursorIcon, FontId, Rect, Response, Sense, Shadow, Stroke,
    StrokeKind, Ui, Vec2, pos2, vec2,
};

use crate::art::icons::{self, Icon};
use arctic_core::instances::InstanceIcon;

use crate::art::flakes;
use crate::art::{hash01, lerp_color, snowflake};
use crate::t;
use crate::theme::Palette;
const RUNNING_FRAME: std::time::Duration = std::time::Duration::from_millis(50);

/// What the big Play button shows.
pub enum PlayState<'a> {
    Ready,
    Blocked,
    /// Launch in progress; `fraction = None` shows an indeterminate shimmer.
    Progress {
        fraction: Option<f32>,
        label: &'a str,
    },
    Running,
}

/// Big glowing ice button that turns into a progress bar while launching.
pub fn play_button(ui: &mut Ui, p: &Palette, state: PlayState, size: Vec2) -> Response {
    let enabled = matches!(state, PlayState::Ready);
    let sense = if enabled {
        Sense::click()
    } else {
        Sense::hover()
    };
    let (rect, response) = ui.allocate_exact_size(size, sense);
    let ctx = ui.ctx().clone();
    let hover = ctx.animate_bool(response.id.with("hover"), enabled && response.hovered());
    let press = ctx.animate_bool_with_time(
        response.id.with("press"),
        response.is_pointer_button_down_on(),
        0.08,
    );
    let rect = rect.shrink(press * 2.0);
    let radius = CornerRadius::same(14);
    let painter = ui.painter();
    let t = ui.input(|i| i.time) as f32;

    let glow_strength = match state {
        PlayState::Ready => 0.4 + 0.35 * hover,
        PlayState::Running => 0.3 + 0.15 * (t * 2.2).sin().abs(),
        PlayState::Progress { .. } => 0.3,
        PlayState::Blocked => 0.0,
    };
    if glow_strength > 0.0 {
        painter.add(
            Shadow {
                offset: [0, 5],
                blur: (20.0 + 18.0 * hover) as u8,
                spread: (1.0 + 3.0 * hover) as u8,
                color: p.accent_deep.gamma_multiply(glow_strength),
            }
            .as_shape(rect, radius),
        );
    }

    let base = match state {
        PlayState::Blocked => p.surface,
        PlayState::Progress { .. } => p.surface_hover,
        _ => lerp_color(p.accent_deep, p.accent, 0.55 + 0.45 * hover),
    };
    painter.rect_filled(rect, radius, base);

    let (text_color, label) = match &state {
        PlayState::Ready => (p.on_accent, t!("nav.play_2")),
        PlayState::Blocked => (p.muted, t!("nav.play_2")),
        PlayState::Running => (p.on_accent, t!("nav.playing")),
        PlayState::Progress { label, .. } => (p.text, *label),
    };
    if let PlayState::Progress { fraction, .. } = state {
        paint_progress_fill(painter, rect, radius, p, fraction, t);
        ctx.request_repaint();
    } else if !matches!(state, PlayState::Blocked) {
        let sheen = Rect::from_min_max(rect.min, pos2(rect.max.x, rect.center().y));
        let top_only = CornerRadius {
            sw: 0,
            se: 0,
            ..radius
        };
        painter.rect_filled(sheen, top_only, Color32::from_white_alpha(26));
        painter.rect_stroke(
            rect,
            radius,
            Stroke::new(1.0, Color32::from_white_alpha(90)),
            StrokeKind::Inside,
        );
    }
    // Gentle spin while playing, but only when the launcher is focused so
    // the game keeps the CPU/GPU to itself.
    if matches!(state, PlayState::Running) && ui.input(|i| i.focused) {
        ctx.request_repaint_after(RUNNING_FRAME);
    }

    let icon_center = rect.left_center() + vec2(rect.height() * 0.6, 0.0);
    snowflake(
        painter,
        icon_center,
        11.0,
        if matches!(state, PlayState::Running) {
            t * 0.8
        } else {
            0.0
        },
        text_color,
    );
    let font = if label.len() > 10 { 16.0 } else { 22.0 };
    painter.text(
        rect.center() + vec2(12.0, 0.0),
        Align2::CENTER_CENTER,
        label,
        crate::fonts::heading(font),
        text_color,
    );

    if enabled {
        response.on_hover_cursor(CursorIcon::PointingHand)
    } else {
        response
    }
}

fn paint_progress_fill(
    painter: &egui::Painter,
    rect: Rect,
    radius: CornerRadius,
    p: &Palette,
    fraction: Option<f32>,
    t: f32,
) {
    match fraction {
        Some(f) => {
            let fill = Rect::from_min_max(
                rect.min,
                pos2(rect.left() + rect.width() * f.clamp(0.0, 1.0), rect.max.y),
            );
            let clipped = painter.with_clip_rect(fill);
            clipped.rect_filled(rect, radius, p.accent_deep.gamma_multiply(0.85));
            // Moving highlight band over the filled part.
            let x = fill.left() + (t * 180.0) % (fill.width() + 120.0) - 60.0;
            let band = Rect::from_min_max(pos2(x, rect.top()), pos2(x + 60.0, rect.bottom()));
            clipped.rect_filled(band.intersect(fill), 0.0, Color32::from_white_alpha(22));
        }
        None => {
            let w = rect.width() * 0.3;
            let x = rect.left() - w + ((t * 0.9) % 1.0) * (rect.width() + w);
            let band = Rect::from_min_max(pos2(x, rect.top()), pos2(x + w, rect.bottom()));
            painter.with_clip_rect(rect).rect_filled(
                band,
                radius,
                p.accent_deep.gamma_multiply(0.55),
            );
        }
    }
}

pub(crate) const ICON_BUTTON_SIZE: f32 = 28.0;

/// Borderless icon button with a soft hover background.
pub fn icon_button(ui: &mut Ui, p: &Palette, icon: Icon, tooltip: &str) -> Response {
    let (rect, response) = ui.allocate_exact_size(Vec2::splat(ICON_BUTTON_SIZE), Sense::click());
    let hover = ui
        .ctx()
        .animate_bool(response.id.with("h"), response.hovered());
    ui.painter().rect_filled(
        rect,
        CornerRadius::same(8),
        p.surface_hover.gamma_multiply(hover),
    );
    let color = lerp_color(p.muted, p.text, hover);
    icons::draw(ui.painter(), icon, rect.shrink(7.0), color);
    focus_ring(ui, &response);
    response.widget_info(|| {
        egui::WidgetInfo::labeled(egui::WidgetType::Button, ui.is_enabled(), tooltip)
    });
    response
        .on_hover_text(tooltip)
        .on_hover_cursor(CursorIcon::PointingHand)
}

/// Size of [`switch`]: a pill with a knob that slides across.
const SWITCH_SIZE: egui::Vec2 = vec2(46.0, 26.0);

/// On/off switch (a sliding knob, not a check mark). Returns a response
/// that is `changed()` when clicked.
pub fn switch(ui: &mut Ui, p: &Palette, on: &mut bool) -> Response {
    let (rect, mut response) = ui.allocate_exact_size(SWITCH_SIZE, Sense::click());
    if response.clicked() {
        *on = !*on;
        response.mark_changed();
    }
    let t = ui.ctx().animate_bool_responsive(response.id, *on);
    let hover = ui
        .ctx()
        .animate_bool(response.id.with("h"), response.hovered());
    let radius = rect.height() / 2.0;
    let off_fill = lerp_color(p.surface, p.surface_hover, hover);
    ui.painter()
        .rect_filled(rect, radius, lerp_color(off_fill, p.accent, t));
    ui.painter().rect_stroke(
        rect,
        radius,
        egui::Stroke::new(1.0, lerp_color(p.card_stroke, p.accent, t)),
        egui::StrokeKind::Inside,
    );
    let knob_radius = radius - 4.0;
    let x = egui::lerp((rect.left() + radius)..=(rect.right() - radius), t);
    ui.painter().circle_filled(
        pos2(x, rect.center().y),
        knob_radius,
        lerp_color(p.muted, p.on_accent, t),
    );
    response.on_hover_cursor(CursorIcon::PointingHand)
}

/// Square icon button with a visible tile, sized to sit next to a big
/// button (e.g. the Play button's quick actions).
pub fn tile_button(ui: &mut Ui, p: &Palette, icon: Icon, tooltip: &str, size: f32) -> Response {
    let (rect, response) = ui.allocate_exact_size(vec2(size, size), Sense::click());
    let hover = ui
        .ctx()
        .animate_bool(response.id.with("h"), response.hovered());
    let radius = CornerRadius::same(12);
    ui.painter()
        .rect_filled(rect, radius, lerp_color(p.surface, p.surface_hover, hover));
    ui.painter().rect_stroke(
        rect,
        radius,
        egui::Stroke::new(1.0, lerp_color(p.card_stroke, p.accent, hover * 0.6)),
        egui::StrokeKind::Inside,
    );
    let icon_rect = egui::Rect::from_center_size(rect.center(), vec2(size * 0.36, size * 0.36));
    icons::draw(
        ui.painter(),
        icon,
        icon_rect,
        lerp_color(p.muted, p.text, hover),
    );
    response
        .on_hover_text(tooltip)
        .on_hover_cursor(CursorIcon::PointingHand)
}

/// Text button with a leading icon; `primary` uses the accent color.
/// Height of every button.
pub const BUTTON_HEIGHT: f32 = 34.0;

/// A row of controls with buttons in it. Like `ui.horizontal`, but everything is centered on
/// the buttons' height: egui centers a row on its default control height (18), so text beside
/// a button sat near its top.
pub fn row<R>(ui: &mut Ui, add: impl FnOnce(&mut Ui) -> R) -> egui::InnerResponse<R> {
    let normal = ui.spacing().interact_size.y;
    ui.spacing_mut().interact_size.y = BUTTON_HEIGHT;
    let response = ui.horizontal(|ui| {
        ui.spacing_mut().interact_size.y = normal;
        add(ui)
    });
    ui.spacing_mut().interact_size.y = normal;
    response
}

pub fn button(
    ui: &mut Ui,
    p: &Palette,
    icon: Option<Icon>,
    label: &str,
    primary: bool,
) -> Response {
    button_with_height(ui, p, icon, label, primary, BUTTON_HEIGHT)
}

pub(crate) fn focus_ring(ui: &Ui, response: &Response) {
    if response.has_focus() {
        ui.painter().rect_stroke(
            response.rect.shrink(1.0),
            CornerRadius::same(5),
            Stroke::new(2.0, ui.visuals().selection.stroke.color),
            StrokeKind::Inside,
        );
    }
}

fn button_size(text_width: f32, icon: bool, height: f32) -> Vec2 {
    vec2(text_width + if icon { 22.0 } else { 0.0 } + 28.0, height)
}

pub(crate) fn button_width(ui: &Ui, icon: bool, label: &str) -> f32 {
    let text =
        ui.painter()
            .layout_no_wrap(label.to_owned(), FontId::proportional(14.0), Color32::WHITE);
    button_size(text.size().x, icon, BUTTON_HEIGHT).x
}

fn button_with_height(
    ui: &mut Ui,
    p: &Palette,
    icon: Option<Icon>,
    label: &str,
    primary: bool,
    height: f32,
) -> Response {
    let fg = if primary { p.on_accent } else { p.text };
    let galley = ui
        .painter()
        .layout_no_wrap(label.to_owned(), FontId::proportional(14.0), fg);
    let icon_w = if icon.is_some() { 22.0 } else { 0.0 };
    let size = button_size(galley.size().x, icon.is_some(), height);
    let (rect, response) = ui.allocate_exact_size(size, Sense::click());
    let hover = ui
        .ctx()
        .animate_bool(response.id.with("h"), response.hovered());
    let fill = if primary {
        lerp_color(p.accent_deep, p.accent, 0.6 + 0.4 * hover)
    } else {
        lerp_color(p.surface, p.surface_hover, hover)
    };
    ui.painter().rect_filled(rect, CornerRadius::same(9), fill);
    let mut x = rect.left() + 14.0;
    if let Some(icon) = icon {
        icons::draw(
            ui.painter(),
            icon,
            Rect::from_center_size(pos2(x + 8.0, rect.center().y), vec2(16.0, 16.0)),
            fg,
        );
        x += icon_w;
    }
    ui.painter()
        .galley(pos2(x, rect.center().y - galley.size().y / 2.0), galley, fg);
    focus_ring(ui, &response);
    response.widget_info(|| {
        egui::WidgetInfo::labeled(egui::WidgetType::Button, ui.is_enabled(), label)
    });
    response.on_hover_cursor(CursorIcon::PointingHand)
}

/// A clickable card surface that lifts and glows on hover. Returns the
/// content rect, the response, and the hover amount for extra effects.
pub fn hover_card(ui: &mut Ui, p: &Palette, size: Vec2, selected: bool) -> (Rect, Response, f32) {
    let (rect, response) = ui.allocate_exact_size(size, Sense::click());
    // Pointer-in-rect rather than `hovered()`, so child buttons (like a
    // trash icon) don't make the card think the pointer left.
    let inside = ui.rect_contains_pointer(rect);
    let hover = ui.ctx().animate_bool(response.id.with("h"), inside);
    let sel = ui.ctx().animate_bool(response.id.with("s"), selected);
    let lifted = rect.translate(vec2(0.0, -2.0 * hover));
    let radius = CornerRadius::same(14);
    let painter = ui.painter();
    painter.add(
        Shadow {
            offset: [0, (4.0 + 4.0 * hover) as i8],
            blur: (14.0 + 10.0 * hover) as u8,
            spread: 0,
            color: lerp_color(Color32::BLACK, p.accent_deep, sel)
                .gamma_multiply(0.25 + 0.2 * hover + 0.2 * sel),
        }
        .as_shape(lifted, radius),
    );
    painter.rect_filled(lifted, radius, p.card_fill);
    let stroke_color = lerp_color(p.card_stroke, p.accent, (0.35 * hover).max(sel));
    painter.rect_stroke(
        lifted,
        radius,
        Stroke::new(1.0 + sel, stroke_color),
        StrokeKind::Inside,
    );
    (
        lifted,
        response.on_hover_cursor(CursorIcon::PointingHand),
        hover,
    )
}

/// Heading + optional subtitle used at the top of every tab.
pub fn page_header(ui: &mut Ui, p: &Palette, title: &str, subtitle: &str) {
    page_title(ui, p, title);
    page_subtitle(ui, p, subtitle);
}

pub fn page_header_with_action(
    ui: &mut Ui,
    p: &Palette,
    title: &str,
    subtitle: &str,
    action: impl FnOnce(&mut Ui),
) {
    ui.horizontal(|ui| {
        page_title(ui, p, title);
        action(ui);
    });
    page_subtitle(ui, p, subtitle);
}

fn page_title(ui: &mut Ui, p: &Palette, title: &str) {
    ui.label(
        egui::RichText::new(title)
            .font(crate::fonts::heading(30.0))
            .color(p.text),
    );
}

fn page_subtitle(ui: &mut Ui, p: &Palette, subtitle: &str) {
    if !subtitle.is_empty() {
        ui.label(egui::RichText::new(subtitle).color(p.muted));
    }
    ui.add_space(14.0);
}

/// Faint pulsing placeholder bar while something loads.
pub fn skeleton(ui: &mut Ui, p: &Palette, size: Vec2, seed: u32) {
    let (rect, _) = ui.allocate_exact_size(size, Sense::hover());
    let t = ui.input(|i| i.time) as f32;
    let pulse = 0.5 + 0.5 * (t * 3.0 + hash01(seed, 1) * 6.0).sin();
    ui.painter().rect_filled(
        rect,
        CornerRadius::same(6),
        lerp_color(p.surface, p.surface_hover, pulse),
    );
    ui.ctx().request_repaint();
}

/// Seconds the Play burst lasts.
pub const BURST_TIME: f32 = 0.8;

/// Little snowflakes flying out of the Play button when it's pressed.
pub fn burst(painter: &egui::Painter, center: egui::Pos2, age: f32, color: Color32) {
    const COUNT: u32 = 18;
    let t = (age / BURST_TIME).clamp(0.0, 1.0);
    let ease = 1.0 - (1.0 - t).powi(3);
    for i in 0..COUNT {
        let angle = i as f32 / COUNT as f32 * std::f32::consts::TAU + hash01(i, 50) * 0.4;
        let distance = (60.0 + 90.0 * hash01(i, 51)) * ease;
        let pos = center
            + Vec2::angled(angle) * distance * egui::vec2(1.6, 1.0)
            + egui::vec2(0.0, 30.0 * t * t);
        let size = 2.5 + 2.5 * hash01(i, 52);
        snowflake(
            painter,
            pos,
            size,
            angle + t * 3.0,
            color.gamma_multiply(1.0 - t),
        );
    }
}

/// Rounded tile with the instance's snowflake. Clickable (opens the icon
/// picker); glows a little brighter on hover.
pub fn instance_emblem(ui: &mut Ui, p: &Palette, icon: &InstanceIcon, size: f32) -> Response {
    let (rect, response) = ui.allocate_exact_size(vec2(size, size), Sense::click());
    let hover = ui
        .ctx()
        .animate_bool(response.id.with("h"), response.hovered());
    let t = ui.input(|i| i.time) as f32;
    paint_emblem_with_hover(ui.painter(), p, icon, rect, t, hover);
    response
        .on_hover_text(t!("nav.change_icon"))
        .on_hover_cursor(CursorIcon::PointingHand)
}

/// Clickable emblem at a fixed `rect` (for emblems painted inside cards).
pub fn emblem_at(
    ui: &mut Ui,
    p: &Palette,
    icon: &InstanceIcon,
    rect: Rect,
    id: egui::Id,
) -> Response {
    let response = ui.interact(rect, id, Sense::click());
    let hover = ui.ctx().animate_bool(id.with("h"), response.hovered());
    let t = ui.input(|i| i.time) as f32;
    paint_emblem_with_hover(ui.painter(), p, icon, rect, t, hover);
    response
        .on_hover_text(t!("nav.change_icon"))
        .on_hover_cursor(CursorIcon::PointingHand)
}

/// One line of text, left-center aligned at `pos`, cut with "…" past `max_width`.
pub fn text_elided(
    painter: &egui::Painter,
    pos: egui::Pos2,
    text: &str,
    font: egui::FontId,
    color: egui::Color32,
    max_width: f32,
) {
    let mut job = egui::text::LayoutJob::simple_singleline(text.to_owned(), font, color);
    job.wrap = egui::text::TextWrapping::truncate_at_width(max_width.max(0.0));
    let galley = painter.layout_job(job);
    let top_left = egui::pos2(pos.x, pos.y - galley.size().y / 2.0);
    painter.galley(top_left, galley, color);
}

/// Paint an instance emblem into `rect` (non-interactive).
pub fn paint_emblem(painter: &egui::Painter, p: &Palette, icon: &InstanceIcon, rect: Rect, t: f32) {
    paint_emblem_with_hover(painter, p, icon, rect, t, 0.0);
}

fn paint_emblem_with_hover(
    painter: &egui::Painter,
    p: &Palette,
    icon: &InstanceIcon,
    rect: Rect,
    t: f32,
    hover: f32,
) {
    let size = rect.width();
    let color = flakes::icon_color(icon, p.accent);
    let radius = CornerRadius::same((size * 0.25) as u8);
    painter.rect_filled(rect, radius, color.gamma_multiply(0.14 + 0.08 * hover));
    painter.rect_stroke(
        rect,
        radius,
        Stroke::new(1.0, color.gamma_multiply(0.4 + 0.3 * hover)),
        StrokeKind::Inside,
    );
    crate::art::glow(
        painter,
        rect.center(),
        size * 0.55,
        color,
        0.5 + 0.3 * hover,
    );
    flakes::draw(
        painter,
        icon.style,
        rect.center(),
        size * 0.32,
        t * 0.1,
        color,
    );
}

/// Height of text fields, and of controls placed next to them.
pub const FIELD_HEIGHT: f32 = 36.0;

/// Text button as tall as a text field.
pub fn field_button(ui: &mut Ui, p: &Palette, label: &str, primary: bool) -> Response {
    button_with_height(ui, p, None, label, primary, FIELD_HEIGHT)
}

/// Single-line dropdown as tall as a text field.
pub fn field_combo(ui: &mut Ui, combo: egui::ComboBox, items: impl FnOnce(&mut Ui)) -> Response {
    ui.scope(|ui| {
        ui.spacing_mut().interact_size.y = FIELD_HEIGHT;
        ui.spacing_mut().button_padding.y = 9.0;
        let response = combo.truncate().show_ui(ui, items).response;
        focus_ring(ui, &response);
        response
    })
    .inner
}

/// Dropdown that lines up with the buttons and chips in its row. egui's `ComboBox` lays itself out
/// in a `ui.horizontal` that is only `interact_size.y` (18) tall, so beside a button-height
/// control it hung a few px low (and a pixel short). The row is made as tall as a button
/// (text + vertical padding) first.
pub fn combo(ui: &mut Ui, combo: egui::ComboBox, items: impl FnOnce(&mut Ui)) -> Response {
    ui.scope(|ui| {
        let button =
            ui.text_style_height(&egui::TextStyle::Button) + 2.0 * ui.spacing().button_padding.y;
        let spacing = ui.spacing_mut();
        spacing.interact_size.y = spacing.interact_size.y.max(button);
        combo.show_ui(ui, items).response
    })
    .inner
}

/// Text as tall as a text field, vertically centered in that height (so it shares a center line
/// with the field, dropdown or button next to it, whatever its font size).
pub fn field_label(ui: &mut Ui, text: &str, font: FontId, color: Color32) -> Response {
    let galley = ui.painter().layout_no_wrap(text.to_owned(), font, color);
    let (rect, response) =
        ui.allocate_exact_size(vec2(galley.size().x, FIELD_HEIGHT), Sense::hover());
    let pos = egui::pos2(rect.left(), rect.center().y - galley.size().y / 2.0);
    ui.painter().galley(pos, galley, color);
    response
}

/// A list row of three parts that share one vertical center: `left` (a fixed-width icon), a
/// `middle` text block of any height, and `right` controls. Call `middle` first (its height sets
/// the row's), then `left` and `right`, then `end`.
pub struct ListRow {
    rect: Rect,
    left_w: f32,
    right_w: f32,
    height: f32,
}

impl ListRow {
    const PAD: f32 = 4.0;
    const MIN_HEIGHT: f32 = 44.0;

    pub fn begin(ui: &Ui, left_w: f32, right_w: f32) -> Self {
        let rect = Rect::from_min_size(ui.cursor().min, vec2(ui.available_width(), 0.0));
        Self {
            rect,
            left_w,
            right_w,
            height: Self::MIN_HEIGHT,
        }
    }

    fn child(&self, ui: &mut Ui, x: f32, w: f32, layout: egui::Layout) -> Ui {
        let rect = Rect::from_min_size(
            egui::pos2(x, self.rect.top()),
            vec2(w.max(0.0), self.height),
        );
        ui.new_child(egui::UiBuilder::new().max_rect(rect).layout(layout))
    }

    pub fn middle(&mut self, ui: &mut Ui, add: impl FnOnce(&mut Ui)) {
        let gap = ui.spacing().item_spacing.x;
        let x = self.rect.left() + self.left_w + gap;
        let w = self.rect.width() - self.left_w - self.right_w - 2.0 * gap;
        let rect = Rect::from_min_size(
            egui::pos2(x, self.rect.top() + Self::PAD),
            vec2(w.max(0.0), 0.0),
        );
        let mut child = ui.new_child(
            egui::UiBuilder::new()
                .max_rect(rect)
                .layout(egui::Layout::top_down(egui::Align::Min)),
        );
        add(&mut child);
        self.height = self.height.max(child.min_rect().height() + 2.0 * Self::PAD);
    }

    pub fn left(&self, ui: &mut Ui, add: impl FnOnce(&mut Ui)) {
        let mut child = self.child(
            ui,
            self.rect.left(),
            self.left_w,
            egui::Layout::left_to_right(egui::Align::Center),
        );
        add(&mut child);
    }

    pub fn right(&self, ui: &mut Ui, add: impl FnOnce(&mut Ui)) {
        let mut child = self.child(
            ui,
            self.rect.right() - self.right_w,
            self.right_w,
            egui::Layout::right_to_left(egui::Align::Center),
        );
        add(&mut child);
    }

    pub fn end(self, ui: &mut Ui) {
        ui.allocate_rect(
            Rect::from_min_size(self.rect.min, vec2(self.rect.width(), self.height)),
            Sense::hover(),
        );
    }
}

/// A selectable choice button whose size is the same idle, hovered and selected. egui's frame adds
/// its stroke width to the button's size, so the hover/selected outline would grow it (and an idle
/// outline, as in `lift_controls`, shrinks the idle padding); the button reserves the widest
/// outline's room in both width and height instead.
pub fn choice_button(ui: &mut Ui, selected: bool, text: &str) -> Response {
    let style = ui.style();
    let font = egui::TextStyle::Button.resolve(style);
    let stroke = style
        .visuals
        .widgets
        .hovered
        .bg_stroke
        .width
        .max(style.visuals.widgets.active.bg_stroke.width)
        .max(style.visuals.selection.stroke.width);
    let pad = style.spacing.button_padding;
    let text_size = ui
        .painter()
        .layout_no_wrap(text.to_owned(), font, Color32::PLACEHOLDER)
        .size();
    // Whole points, so the text's own sub-point rounding can't make the outlined states wider.
    let min = (text_size + 2.0 * (pad + vec2(stroke, stroke))).ceil();
    ui.add(egui::Button::selectable(selected, text).min_size(min))
}

/// A row as tall as a text field, with its contents vertically centered
/// (so a label lines up with the field next to it).
pub fn field_row<R>(ui: &mut Ui, add: impl FnOnce(&mut Ui) -> R) -> egui::InnerResponse<R> {
    ui.allocate_ui_with_layout(
        vec2(ui.available_width(), FIELD_HEIGHT),
        egui::Layout::left_to_right(egui::Align::Center),
        add,
    )
}

/// Like [`field_row`], but wraps onto further lines when the controls don't fit. Every control
/// sits on its line's vertical center, and each line is at least as tall as a text field.
pub fn field_row_wrapped<R>(ui: &mut Ui, add: impl FnOnce(&mut Ui) -> R) -> egui::InnerResponse<R> {
    let normal = ui.spacing().interact_size.y;
    ui.spacing_mut().interact_size.y = FIELD_HEIGHT;
    let response = ui.horizontal_wrapped(|ui| {
        ui.spacing_mut().interact_size.y = FIELD_HEIGHT;
        add(ui)
    });
    ui.spacing_mut().interact_size.y = normal;
    response
}

/// Roomy single-line text field used everywhere (taller than egui's
/// default, with comfortable padding and a slightly larger font).
pub fn text_field(text: &mut dyn egui::TextBuffer) -> egui::TextEdit<'_> {
    egui::TextEdit::singleline(text)
        .margin(egui::Margin::symmetric(10, 8))
        .font(FontId::proportional(15.0))
        .min_size(vec2(0.0, FIELD_HEIGHT))
}

/// Dialogs are the color of an empty checkbox or slider track; lift those
/// so unchecked boxes show.
pub fn lift_controls(ui: &mut Ui, p: &Palette) {
    let widgets = &mut ui.visuals_mut().widgets;
    widgets.inactive.bg_fill = p.surface_hover;
    widgets.inactive.bg_stroke = egui::Stroke::new(1.0, p.card_stroke);
}

/// Drop-down for use inside an [`egui::Modal`].
///
/// A [`egui::ComboBox`] menu is an [`egui::Order::Foreground`] area, the same
/// order as the modal. Opening it raises the dialog, so the menu is painted
/// and hit-tested behind the backdrop and cannot be clicked. This menu is an
/// [`egui::Order::Tooltip`] area: above the modal, and still clickable.
#[must_use = "Call .show_ui()"]
pub struct ModalCombo {
    id_salt: egui::IdSalt,
    selected_text: egui::WidgetText,
    width: Option<f32>,
    height: Option<f32>,
}

/// `id_salt` is hashed immediately, same as [`egui::ComboBox::from_id_salt`].
pub fn modal_combo(id_salt: impl egui::AsIdSalt) -> ModalCombo {
    ModalCombo::new(id_salt)
}

impl ModalCombo {
    pub fn new(id_salt: impl egui::AsIdSalt) -> Self {
        Self {
            id_salt: egui::IdSalt::new(id_salt),
            selected_text: egui::WidgetText::default(),
            width: None,
            height: None,
        }
    }

    /// Text shown on the closed control.
    pub fn selected_text(mut self, selected_text: impl Into<egui::WidgetText>) -> Self {
        self.selected_text = selected_text.into();
        self
    }

    /// Outer width of the button and the menu. Default is egui's combo width.
    pub fn width(mut self, width: f32) -> Self {
        self.width = Some(width);
        self
    }

    /// Maximum height of the open menu. Default is egui's combo height.
    pub fn height(mut self, height: f32) -> Self {
        self.height = Some(height);
        self
    }

    pub fn show_ui<R>(
        self,
        ui: &mut Ui,
        menu_contents: impl FnOnce(&mut Ui) -> R,
    ) -> egui::InnerResponse<Option<R>> {
        let Self {
            id_salt,
            selected_text,
            width,
            height,
        } = self;

        let button_id = ui.make_persistent_id(id_salt);
        let popup_id = button_id.with("popup");
        let open = egui::Popup::is_id_open(ui.ctx(), popup_id);
        let current_text = selected_text.text().to_owned();

        let margin = ui.spacing().button_padding;
        let icon_spacing = ui.spacing().icon_spacing;
        let icon_size = egui::Vec2::splat(ui.spacing().icon_width);
        let min_outer = width.unwrap_or_else(|| ui.spacing().combo_width);
        let min_content = (min_outer - 2.0 * margin.x).max(0.0);
        let wrap_width = (ui.available_width() - icon_spacing - icon_size.x).max(0.0);
        let galley = selected_text.into_galley(
            ui,
            Some(ui.wrap_mode()),
            wrap_width,
            egui::TextStyle::Button,
        );
        let content = vec2(
            (galley.size().x + icon_spacing + icon_size.x).max(min_content),
            galley.size().y.max(icon_size.y),
        );
        let outer = vec2(
            content.x + 2.0 * margin.x,
            (content.y + 2.0 * margin.y).max(ui.spacing().interact_size.y),
        );
        // Placed by the layout, not at `cursor().min`: in a right-to-left row that is x = -infinity,
        // and the control (and any dialog around it) would stretch off the window.
        let (_, rect) = ui.allocate_space(outer);
        let response = ui.interact(rect, button_id, Sense::click());
        response.widget_info(|| {
            let mut info = egui::WidgetInfo::new(egui::WidgetType::ComboBox);
            info.enabled = ui.is_enabled();
            info.current_text_value = Some(current_text.clone());
            info
        });

        if ui.is_rect_visible(rect) {
            let visuals = if open {
                ui.visuals().widgets.open
            } else {
                *ui.style().interact(&response)
            };
            ui.painter().rect(
                rect.expand(visuals.expansion),
                visuals.corner_radius,
                visuals.weak_bg_fill,
                visuals.bg_stroke,
                StrokeKind::Inside,
            );
            let inner = rect.shrink2(margin);
            let icon_rect = Align2::RIGHT_CENTER.align_size_within_rect(icon_size, inner);
            paint_combo_icon(
                ui.painter(),
                icon_rect.expand(visuals.expansion),
                visuals.fg_stroke.color,
            );
            let text_rect = Align2::LEFT_CENTER.align_size_within_rect(galley.size(), inner);
            ui.painter()
                .galley(text_rect.min, galley, visuals.text_color());
        }

        let max_height = height.unwrap_or_else(|| ui.spacing().combo_height);
        // `Popup::menu` is Foreground, like the modal. Tooltip is the next order
        // up, so the list stays above the dialog even when the dialog is raised.
        // Default style (not the compact menu style) matches `ComboBox`.
        let inner = egui::Popup::menu(&response)
            .id(popup_id)
            .width(response.rect.width())
            .kind(egui::PopupKind::Tooltip)
            .style(egui::style::StyleModifier::default())
            .show(|ui| {
                ui.ctx().move_to_top(ui.layer_id());
                ui.set_min_width(ui.available_width());
                egui::ScrollArea::vertical()
                    .max_height(max_height)
                    .show(ui, |ui| {
                        ui.style_mut().wrap_mode = Some(egui::TextWrapMode::Extend);
                        menu_contents(ui)
                    })
                    .inner
            })
            .map(|r| r.inner);

        egui::InnerResponse::new(inner, response)
    }
}

fn paint_combo_icon(painter: &egui::Painter, rect: Rect, color: Color32) {
    let rect = Rect::from_center_size(
        rect.center(),
        vec2(rect.width() * 0.7, rect.height() * 0.45),
    );
    painter.add(egui::Shape::convex_polygon(
        vec![rect.left_top(), rect.right_top(), rect.center_bottom()],
        color,
        Stroke::NONE,
    ));
}

/// Minecraft's 16 text colors, for `§0`..`§f`.
const MC_COLORS: [u32; 16] = [
    0x000000, 0x0000aa, 0x00aa00, 0x00aaaa, 0xaa0000, 0xaa00aa, 0xffaa00, 0xaaaaaa, 0x555555,
    0x5555ff, 0x55ff55, 0x55ffff, 0xff5555, 0xff55ff, 0xffff55, 0xffffff,
];

/// Text with Minecraft `§` color codes (and `§#rrggbb`), colored like the
/// game draws it; text before any code (or after `§r`) uses `plain`.
pub fn mc_text(text: &str, plain: Color32, font: FontId) -> egui::text::LayoutJob {
    let mut job = egui::text::LayoutJob::default();
    let mut color = plain;
    let mut run = String::new();
    let mut chars = text.chars().peekable();
    let flush = |job: &mut egui::text::LayoutJob, run: &mut String, color: Color32| {
        if !run.is_empty() {
            job.append(run, 0.0, egui::TextFormat::simple(font.clone(), color));
            run.clear();
        }
    };
    while let Some(c) = chars.next() {
        if c != '§' {
            run.push(c);
            continue;
        }
        let Some(code) = chars.next() else {
            break;
        };
        if code == '#' {
            let hex: String = chars.by_ref().take(6).collect();
            if let Ok(v) = u32::from_str_radix(&hex, 16) {
                flush(&mut job, &mut run, color);
                color = Color32::from_rgb((v >> 16) as u8, (v >> 8) as u8, v as u8);
            }
            continue;
        }
        if let Some(i) = code.to_digit(16) {
            flush(&mut job, &mut run, color);
            let v = MC_COLORS[i as usize];
            color = Color32::from_rgb((v >> 16) as u8, (v >> 8) as u8, v as u8);
        } else if code == 'r' {
            flush(&mut job, &mut run, color);
            color = plain;
        }
        // Bold, italic and the rest are left out.
    }
    flush(&mut job, &mut run, color);
    job
}

/// A `file://` URI egui's loader reads back as `path`. On Windows it needs
/// `file:///C:/…`: with two slashes, `C:` is taken for a network host.
pub fn file_uri(path: &std::path::Path) -> String {
    let path = path.to_string_lossy();
    if cfg!(windows) {
        format!("file:///{}", path.replace('\\', "/"))
    } else {
        format!("file://{path}")
    }
}

#[cfg(test)]
mod file_uri_tests {
    #[cfg(windows)]
    #[test]
    fn windows_paths_get_three_slashes() {
        let uri = super::file_uri(std::path::Path::new(r"C:\Users\a b\shot.png"));
        assert_eq!(uri, "file:///C:/Users/a b/shot.png");
    }
}

#[cfg(test)]
mod modal_combo_tests {
    use eframe::egui::{self, Event, Id, Modifiers, PointerButton, Pos2, Rect, vec2};

    use super::modal_combo;

    fn input() -> egui::RawInput {
        egui::RawInput {
            screen_rect: Some(Rect::from_min_size(Pos2::ZERO, vec2(900.0, 700.0))),
            ..Default::default()
        }
    }

    fn click_at(pos: Pos2) -> egui::RawInput {
        let mut raw = input();
        raw.events = vec![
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
        raw
    }

    /// Lay out the new-instance dialog and its version menu. Returns the closed
    /// control's rect, and the "1.8.9" row when the menu is open.
    fn show(ctx: &egui::Context, selected: &mut String) -> (Rect, Option<Rect>) {
        let mut button = Rect::ZERO;
        let mut row = None;
        egui::Modal::new(Id::new("create_instance")).show(ctx, |ui| {
            ui.set_width(460.0);
            let shown = modal_combo("create_game")
                .width(260.0)
                .height(320.0)
                .selected_text(selected.clone())
                .show_ui(ui, |ui| {
                    let layer = ui.layer_id();
                    assert_eq!(
                        layer.order,
                        egui::Order::Tooltip,
                        "version menu must paint above the modal"
                    );
                    assert!(
                        ui.ctx().memory(|mem| mem.allows_interaction(layer)),
                        "version menu must take clicks while the modal is open"
                    );
                    for version in ["1.21.1", "1.8.9", "1.7.10"] {
                        let response = ui.selectable_value(selected, version.to_owned(), version);
                        if version == "1.8.9" && response.rect.is_positive() {
                            row = Some(response.rect);
                        }
                    }
                });
            button = shown.response.rect;
        });
        (button, row)
    }

    fn run_frame(ctx: &egui::Context, raw: egui::RawInput, mut f: impl FnMut(&egui::Context)) {
        let mut output = ctx.run_ui(raw, |ui| f(ui.ctx()));
        // Nothing paints the font atlas in this test.
        output.textures_delta.clear();
    }

    #[test]
    fn version_row_is_clickable_inside_the_new_instance_modal() {
        let ctx = egui::Context::default();
        let mut selected = "1.21.1".to_owned();
        let plain = input();

        let mut button = Rect::ZERO;
        for _ in 0..2 {
            run_frame(&ctx, plain.clone(), |ctx| {
                button = show(ctx, &mut selected).0;
            });
        }
        assert!(button.is_positive(), "version control was not laid out");

        run_frame(&ctx, click_at(button.center()), |ctx| {
            show(ctx, &mut selected);
        });

        let mut row = None;
        for _ in 0..3 {
            run_frame(&ctx, plain.clone(), |ctx| {
                row = show(ctx, &mut selected).1;
            });
        }
        let Some(row) = row else {
            panic!("version menu did not open above the modal");
        };

        run_frame(&ctx, click_at(row.center()), |ctx| {
            show(ctx, &mut selected);
        });
        assert_eq!(selected, "1.8.9");
    }
    /// The screenshot preview puts "Send to…" in a right-to-left row of buttons. There the layout's
    /// cursor starts at x = -infinity, so a control placed at the cursor stretched the dialog off
    /// both sides of the window and pushed everything in it out of sight.
    #[test]
    fn a_menu_in_a_right_to_left_row_keeps_the_dialog_on_screen() {
        let ctx = egui::Context::default();
        let mut dialog = Rect::ZERO;
        let mut button = Rect::ZERO;
        for _ in 0..3 {
            run_frame(&ctx, input(), |ctx| {
                let modal = egui::Modal::new(Id::new("shot_preview")).show(ctx, |ui| {
                    ui.allocate_exact_size(vec2(400.0, 200.0), egui::Sense::hover());
                    ui.set_max_width(400.0);
                    ui.horizontal(|ui| {
                        ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
                            let _ = ui.button("Close");
                            button = modal_combo("send_shot")
                                .selected_text("Send to…")
                                .show_ui(ui, |ui| ui.label("A friend"))
                                .response
                                .rect;
                        });
                    });
                });
                dialog = modal.response.rect;
            });
        }
        let screen = Rect::from_min_size(Pos2::ZERO, vec2(900.0, 700.0));
        assert!(
            button.is_finite() && button.is_positive() && screen.contains_rect(button),
            "menu control is off the dialog: {button:?}"
        );
        assert!(
            dialog.is_finite() && screen.contains_rect(dialog),
            "dialog is bigger than the window: {dialog:?}"
        );
    }
}

#[cfg(test)]
mod choice_button_tests {
    use eframe::egui::{self, Event, Pos2, Rect, vec2};

    use super::{choice_button, lift_controls};
    use crate::theme;

    /// Sizes of an unselected and a selected choice button, with the pointer at `pointer`.
    fn sizes(ctx: &egui::Context, lifted: bool, pointer: Option<Pos2>) -> [Rect; 2] {
        let mut rects = [Rect::ZERO; 2];
        for _ in 0..3 {
            let mut raw = egui::RawInput {
                screen_rect: Some(Rect::from_min_size(Pos2::ZERO, vec2(600.0, 400.0))),
                ..Default::default()
            };
            if let Some(pos) = pointer {
                raw.events = vec![Event::PointerMoved(pos)];
            }
            let mut output = ctx.run_ui(raw, |ui| {
                let p = theme::palette(arctic_core::settings::ThemeMode::Default);
                theme::apply(ui.ctx(), p);
                if lifted {
                    lift_controls(ui, p);
                }
                ui.horizontal(|ui| {
                    rects[0] = choice_button(ui, false, "YouTube").rect;
                    rects[1] = choice_button(ui, true, "YouTube").rect;
                });
            });
            output.textures_delta.clear();
        }
        rects
    }

    /// Hovering or picking a choice must not resize it (or move its neighbours), with the
    /// onboarding's outlined idle controls and with the plain Settings style.
    #[test]
    fn choice_button_keeps_its_size_idle_hovered_and_selected() {
        for lifted in [true, false] {
            let ctx = egui::Context::default();
            crate::fonts::install_ui(&ctx);
            let [idle, selected] = sizes(&ctx, lifted, None);
            assert_eq!(
                idle.size(),
                selected.size(),
                "selected resized (lifted {lifted})"
            );
            let [hovered, selected_after] = sizes(&ctx, lifted, Some(idle.center()));
            assert_eq!(idle, hovered, "hover resized or moved it (lifted {lifted})");
            assert_eq!(
                selected, selected_after,
                "neighbour moved (lifted {lifted})"
            );
            let [_, hovered_selected] = sizes(&ctx, lifted, Some(selected.center()));
            assert_eq!(
                selected, hovered_selected,
                "hovering the selected one (lifted {lifted})"
            );
        }
    }
}

/// The Discover page's rows, laid out with the shared helpers: each row's controls must share
/// one vertical center, and the controls in the search and filter rows one height.
#[cfg(test)]
mod discover_alignment_tests {
    use eframe::egui::{self, Pos2, Rect, vec2};

    use super::{
        FIELD_HEIGHT, ListRow, choice_button, field_button, field_combo, field_label, field_row,
        field_row_wrapped, text_field,
    };
    use crate::theme;

    fn combo(ui: &mut egui::Ui, id: &str, text: &str) -> Rect {
        let c = egui::ComboBox::from_id_salt(id)
            .width(132.0)
            .selected_text(text);
        field_combo(ui, c, |_| {}).rect
    }

    /// Every row's widget rects, by row name, for a window `width` points wide.
    fn page(width: f32) -> Vec<(&'static str, Vec<Rect>)> {
        let ctx = egui::Context::default();
        crate::fonts::install_ui(&ctx);
        let mut rows = Vec::new();
        for _ in 0..3 {
            rows.clear();
            let raw = egui::RawInput {
                screen_rect: Some(Rect::from_min_size(Pos2::ZERO, vec2(width, 800.0))),
                ..Default::default()
            };
            let rows = &mut rows;
            let mut output = ctx.run_ui(raw, |ui| {
                let p = theme::palette(arctic_core::settings::ThemeMode::Default);
                theme::apply(ui.ctx(), p);
                let body = egui::TextStyle::Body.resolve(ui.style());
                let small = egui::TextStyle::Small.resolve(ui.style());
                let mut tabs = Vec::new();
                field_row_wrapped(ui, |ui| {
                    for (i, name) in [
                        "Mods",
                        "Resource packs",
                        "Shaders",
                        "Modpacks",
                        "Data packs",
                    ]
                    .into_iter()
                    .enumerate()
                    {
                        tabs.push(choice_button(ui, i == 0, name).rect);
                    }
                });
                rows.push(("tabs", tabs));
                let mut target = Vec::new();
                field_row(ui, |ui| {
                    target.push(field_label(ui, "Install into", body, p.muted).rect);
                    target.push(combo(ui, "t", "Arctic"));
                    target.push(field_label(ui, "Plays any release", small, p.muted).rect);
                });
                rows.push(("target", target));
                let mut search = Vec::new();
                field_row(ui, |ui| {
                    let mut text = String::new();
                    search.push(
                        ui.add(
                            text_field(&mut text)
                                .hint_text("Search mods")
                                .desired_width(360.0),
                        )
                        .rect,
                    );
                    search.push(combo(ui, "s", "Most downloads"));
                    search.push(field_button(ui, p, "Search", true).rect);
                });
                rows.push(("search", search));
                let mut filters = Vec::new();
                field_row_wrapped(ui, |ui| {
                    for (i, text) in ["1.8.9", "Any loader", "Any environment", "Any category"]
                        .into_iter()
                        .enumerate()
                    {
                        filters.push(combo(ui, &format!("f{i}"), text));
                    }
                    filters.push(field_button(ui, p, "Clear filters", false).rect);
                });
                rows.push(("filters", filters));
                let mut result = Vec::new();
                let mut row = ListRow::begin(ui, 36.0, 160.0);
                row.middle(ui, |ui| {
                    let title = ui.label("Entity Culling by tr7zw").rect;
                    let desc = ui.label("Using async path-tracing").rect;
                    let stats = ui.label("196.7M downloads").rect;
                    result.push(title.union(desc).union(stats));
                });
                row.left(ui, |ui| {
                    result.push(
                        ui.allocate_exact_size(vec2(36.0, 36.0), egui::Sense::hover())
                            .0,
                    );
                });
                row.right(ui, |ui| {
                    result.push(ui.checkbox(&mut false, "").rect);
                    result.push(super::button(ui, p, None, "Install", true).rect);
                });
                row.end(ui);
                rows.push(("result", result));
            });
            output.textures_delta.clear();
        }
        rows
    }

    fn center_y(r: &Rect) -> f32 {
        r.center().y
    }

    #[test]
    fn discover_rows_share_centers_and_heights() {
        for width in [1024.0, 1600.0] {
            let rows = page(width);
            assert_eq!(rows.len(), 5, "width {width}");
            for (name, rects) in &rows {
                let first = center_y(&rects[0]);
                for r in rects {
                    assert!(
                        (center_y(r) - first).abs() <= 1.0,
                        "{name} at {width}: centers differ: {rects:?}"
                    );
                }
                if matches!(*name, "search" | "filters" | "tabs") {
                    let (top, bottom) = (rects[0].min.y, rects[0].max.y);
                    for r in rects.iter().filter(|r| r.height() >= FIELD_HEIGHT - 1.0) {
                        assert!(
                            (r.min.y - top).abs() <= 1.0 && (r.max.y - bottom).abs() <= 1.0,
                            "{name} at {width}: edges differ: {rects:?}"
                        );
                    }
                }
                if matches!(*name, "search" | "filters") {
                    assert!(
                        rects
                            .iter()
                            .all(|r| (r.height() - FIELD_HEIGHT).abs() <= 1.0),
                        "{name} at {width}: not field height: {rects:?}"
                    );
                }
            }
            // One left margin for the tabs, the rows and the list.
            let x = rows[0].1[0].min.x;
            for (name, rects) in &rows {
                // A result row starts with its icon (the second rect), after the text block.
                let left = if *name == "result" {
                    &rects[1]
                } else {
                    &rects[0]
                };
                assert!(
                    (left.min.x - x).abs() <= 1.0,
                    "{name} at {width} left edge: {left:?} vs {x}"
                );
            }
        }
    }
}

#[cfg(test)]
mod combo_align_tests {
    use eframe::egui::{self, Pos2, Rect, vec2};

    use super::{Icon, Ui};

    /// Run two frames of `add` and return the rects it reported on the second.
    fn rects(add: impl Fn(&mut Ui, &mut Vec<Rect>)) -> Vec<Rect> {
        let ctx = egui::Context::default();
        crate::fonts::install_ui(&ctx);
        let mut out = vec![];
        for _ in 0..2 {
            out.clear();
            let raw = egui::RawInput {
                screen_rect: Some(Rect::from_min_size(Pos2::ZERO, vec2(1000.0, 600.0))),
                ..Default::default()
            };
            let mut output = ctx.run_ui(raw, |ui| {
                let p = crate::theme::palette(arctic_core::settings::ThemeMode::Default);
                crate::theme::apply(ui.ctx(), p);
                egui::CentralPanel::default().show(ui, |ui| add(ui, &mut out));
            });
            output.textures_delta.clear();
        }
        out
    }

    fn combo(ui: &mut Ui) -> Rect {
        super::combo(
            ui,
            egui::ComboBox::from_id_salt("x").selected_text("Current run"),
            |_| {},
        )
        .rect
    }

    fn assert_centered(rects: &[Rect], what: &str) {
        let mid = rects[0].center().y;
        for r in rects {
            assert!(
                (r.center().y - mid).abs() < 0.75,
                "{what}: centers differ: {rects:?}"
            );
        }
    }

    /// The Logs toolbar: chips, the run dropdown, then icon buttons, in a wrapped row.
    #[test]
    fn combo_centers_in_wrapped_row() {
        let r = rects(|ui, out| {
            let p = crate::theme::palette(arctic_core::settings::ThemeMode::Default);
            ui.horizontal_wrapped(|ui| {
                let mut v = 1;
                out.push(ui.selectable_value(&mut v, 1, "Launcher").rect);
                out.push(combo(ui));
                out.push(ui.selectable_value(&mut v, 2, "All").rect);
                out.push(super::icon_button(ui, p, Icon::Copy, "x").rect);
            });
        });
        assert_centered(&r, "wrapped row");
    }

    /// Beside a button in `widgets::row` (game defaults, pack search).
    #[test]
    fn combo_centers_in_button_row() {
        let r = rects(|ui, out| {
            let p = crate::theme::palette(arctic_core::settings::ThemeMode::Default);
            super::row(ui, |ui| {
                out.push(super::button(ui, p, None, "Open", false).rect);
                out.push(combo(ui));
            });
        });
        assert_centered(&r, "button row");
    }

    /// In a text-field-height row (resolution presets).
    #[test]
    fn combo_centers_in_field_row() {
        let r = rects(|ui, out| {
            super::field_row(ui, |ui| {
                out.push(ui.label("Resolution").rect);
                out.push(combo(ui));
            });
        });
        assert_centered(&r, "field row");
    }
}
