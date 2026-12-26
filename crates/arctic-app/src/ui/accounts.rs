//! Accounts tab: a grid of account cards plus an "Add account" card.

use eframe::egui::{self, Align2, CornerRadius, FontId, Sense, Shape, Stroke, vec2};

use crate::app::{AddAccount, ArcticApp};
use crate::art::avatar::paint_face;
use crate::art::icons::{self, Icon};
use crate::toasts::Kind;
use crate::widgets;
use crate::{t, tf};
const CARD: [f32; 2] = [258.0, 96.0];

impl ArcticApp {
    pub(crate) fn accounts_tab(&mut self, ui: &mut egui::Ui) {
        let p = self.palette();
        widgets::page_header(
            ui,
            p,
            t!("accounts.accounts"),
            t!("accounts.click_an_account_to_play_as_it_sign_ins_stay"),
        );
        self.arctic_card(ui);
        ui.add_space(10.0);
        self.profile_links_card(ui);
        ui.add_space(14.0);
        ui.horizontal_wrapped(|ui| {
            ui.spacing_mut().item_spacing = vec2(14.0, 14.0);
            let ids: Vec<String> = self
                .accounts
                .accounts
                .iter()
                .map(|a| a.id.clone())
                .collect();
            for id in ids {
                self.account_card(ui, &id);
            }
            self.add_card(ui);
        });
    }

    fn account_card(&mut self, ui: &mut egui::Ui, id: &str) {
        let p = self.palette();
        let Some(account) = self.accounts.accounts.iter().find(|a| a.id == id).cloned() else {
            return;
        };
        let active = self.accounts.active.as_deref() == Some(id);
        let note = self.arctic.claim_note(id);
        let (rect, response, hover) = widgets::hover_card(ui, p, CARD.into(), active);
        let painter = ui.painter();
        let face = egui::Rect::from_min_size(rect.left_top() + vec2(18.0, 20.0), vec2(56.0, 56.0));
        let frame = if active { p.accent } else { p.card_stroke };
        paint_face(painter, face, &self.face(&account), frame);
        // A long name stops before the card's edge (and the active check mark), with an ellipsis.
        let font = FontId::proportional(17.0);
        let max_width = rect.width() - 126.0;
        let width = |s: &str| {
            painter
                .layout_no_wrap(s.to_owned(), font.clone(), p.text)
                .size()
                .x
        };
        let mut name = account.username.clone();
        if width(&name) > max_width {
            while name.pop().is_some() && width(&format!("{name}…")) > max_width {}
            name.push('…');
        }
        painter.text(
            rect.left_top() + vec2(90.0, 30.0),
            Align2::LEFT_CENTER,
            &name,
            font.clone(),
            p.text,
        );
        let (badge, color) = if account.is_microsoft() {
            ("Microsoft", p.accent)
        } else if account.arctic.is_some() {
            ("Arctic", p.accent)
        } else if account.guest {
            (t!("accounts.guest"), p.muted)
        } else {
            (t!("accounts.offline"), p.muted)
        };
        let type_w = if account.is_microsoft() { 70.0 } else { 54.0 };
        let badge_rect =
            egui::Rect::from_min_size(rect.left_top() + vec2(90.0, 48.0), vec2(type_w, 20.0));
        painter.rect_filled(
            badge_rect,
            CornerRadius::same(255),
            color.gamma_multiply(0.16),
        );
        painter.text(
            badge_rect.center(),
            Align2::CENTER_CENTER,
            badge,
            FontId::proportional(11.5),
            color,
        );
        // Second pill: makes Arctic feature access crystal clear at a glance.
        let full_access = account.is_microsoft() || account.arctic.is_some();
        let (access_label, access_col, access_tip) = if full_access {
            (
                t!("accounts.status_full_access"),
                p.accent,
                t!("accounts.status_full_access_tip"),
            )
        } else {
            (
                t!("accounts.status_local_only"),
                p.muted,
                t!("accounts.status_local_only_tip"),
            )
        };
        let access_font = FontId::proportional(11.0);
        let access_tw = painter
            .layout_no_wrap(access_label.to_owned(), access_font.clone(), access_col)
            .size()
            .x;
        let access_rect = egui::Rect::from_min_size(
            rect.left_top() + vec2(90.0 + type_w + 6.0, 48.0),
            vec2(
                (access_tw + 14.0).min(rect.right() - (rect.left() + 90.0 + type_w + 12.0)),
                20.0,
            ),
        );
        if access_rect.width() >= 36.0 {
            painter.rect_filled(
                access_rect,
                CornerRadius::same(255),
                access_col.gamma_multiply(0.15),
            );
            painter.text(
                access_rect.center(),
                Align2::CENTER_CENTER,
                access_label,
                access_font,
                access_col,
            );
            ui.interact(access_rect, response.id.with("access_pill"), Sense::hover())
                .on_hover_text(access_tip);
        }
        let warning_clicked = note.is_some_and(|note| {
            let center = rect.left_top() + vec2(178.0, 58.0);
            let warning = egui::Rect::from_center_size(center, vec2(20.0, 20.0));
            let stroke = Stroke::new(1.3, p.warn);
            painter.circle_stroke(center, 7.0, stroke);
            painter.line_segment([center - vec2(0.0, 3.5), center + vec2(0.0, 0.5)], stroke);
            painter.circle_filled(center + vec2(0.0, 3.0), 0.9, p.warn);
            ui.interact(warning, response.id.with("claim_note"), Sense::click())
                .on_hover_cursor(egui::CursorIcon::Help)
                .on_hover_text(note)
                .clicked()
        });
        if active {
            let check = egui::Rect::from_center_size(
                rect.right_top() + vec2(-20.0, 20.0),
                vec2(20.0, 20.0),
            );
            painter.circle_filled(check.center(), 11.0, p.accent);
            icons::draw(painter, Icon::Check, check.shrink(5.0), p.on_accent);
        }

        // Remove button fades in on hover (bottom-right).
        let remove = if self.arctic_can_remove(&account) {
            let trash = egui::Rect::from_center_size(
                rect.right_bottom() + vec2(-22.0, -22.0),
                vec2(28.0, 28.0),
            );
            let trash_response = ui.interact(trash, response.id.with("remove"), Sense::click());
            if hover > 0.01 {
                let color = if trash_response.hovered() {
                    p.error
                } else {
                    p.muted
                };
                let painter = ui.painter();
                painter.rect_filled(
                    trash,
                    CornerRadius::same(8),
                    p.surface_hover.gamma_multiply(hover),
                );
                icons::draw(
                    painter,
                    Icon::Trash,
                    trash.shrink(7.0),
                    color.gamma_multiply(hover),
                );
            }
            trash_response
                .on_hover_text(t!("accounts.remove_account"))
                .clicked()
        } else {
            false
        };
        if remove {
            self.remove_confirm = Some(account.id.clone());
        } else if response.clicked() && !active && !warning_clicked {
            self.accounts.set_active(&account.id);
            self.save_accounts();
            self.toasts.push(
                Kind::Info,
                tf!("accounts.playing_as", username = account.username),
                "",
            );
        }
    }

    fn add_card(&mut self, ui: &mut egui::Ui) {
        let p = self.palette();
        let (rect, response) = ui.allocate_exact_size(CARD.into(), Sense::click());
        let hover = ui
            .ctx()
            .animate_bool(response.id.with("h"), response.hovered());
        let color = crate::art::lerp_color(p.muted, p.accent, hover);
        let outline = rect.shrink(1.0);
        let corners = [
            outline.left_top(),
            outline.right_top(),
            outline.right_bottom(),
            outline.left_bottom(),
            outline.left_top(),
        ];
        ui.painter().rect_filled(
            rect,
            CornerRadius::same(14),
            p.card_fill.gamma_multiply(0.4 + 0.4 * hover),
        );
        ui.painter().extend(Shape::dashed_line(
            &corners,
            Stroke::new(1.2, color),
            6.0,
            5.0,
        ));
        let plus = egui::Rect::from_center_size(rect.center() - vec2(0.0, 12.0), vec2(22.0, 22.0));
        icons::draw(ui.painter(), Icon::Plus, plus, color);
        ui.painter().text(
            rect.center() + vec2(0.0, 18.0),
            Align2::CENTER_CENTER,
            t!("accounts.add_account"),
            FontId::proportional(14.5),
            color,
        );
        if response
            .on_hover_cursor(egui::CursorIcon::PointingHand)
            .clicked()
        {
            self.add_account = AddAccount::Choose;
        }
    }
}
