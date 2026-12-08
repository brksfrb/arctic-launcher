//! Pieces shared by the Discover and Instances pages: install bar, sort picker, number format.

use arctic_core::mods::SortBy;
use eframe::egui;

use crate::app::ArcticApp;
use crate::t;
use crate::widgets;
pub(super) const SORTS: [(SortBy, &str); 5] = [
    (SortBy::Relevance, "instances.sort_by.relevance"),
    (SortBy::Downloads, "instances.sort_by.most_downloads"),
    (SortBy::Follows, "instances.sort_by.most_follows"),
    (SortBy::Updated, "instances.sort_by.recently_updated"),
    (SortBy::Newest, "instances.sort_by.newest"),
];

impl ArcticApp {
    /// What is being downloaded, as a bar over the whole width, right above the search field: the stage at
    /// the left, the share done at the right. Shown whatever the results below are (or aren't).
    pub(super) fn install_bar(&mut self, ui: &mut egui::Ui) {
        let p = self.palette();
        if self.inst.installing.is_empty() && self.inst.install_progress.is_none() {
            return;
        }
        let (stage, share) = match &self.inst.install_progress {
            Some(progress) if progress.bytes_total > 0 => (
                progress.stage.clone(),
                Some((progress.bytes_done as f32 / progress.bytes_total as f32).clamp(0.0, 1.0)),
            ),
            Some(progress) => (progress.stage.clone(), None),
            None => (t!("instances.starting_the_download").to_owned(), None),
        };
        let (rect, _) =
            ui.allocate_exact_size(egui::vec2(ui.available_width(), 20.0), egui::Sense::hover());
        let painter = ui.painter();
        painter.rect_filled(rect, 6.0, p.surface_hover);
        if let Some(share) = share {
            let filled = egui::Rect::from_min_size(
                rect.min,
                egui::vec2(rect.width() * share, rect.height()),
            );
            painter.rect_filled(filled, 6.0, p.accent.gamma_multiply(0.55));
        }
        let font = egui::FontId::proportional(13.0);
        painter.text(
            rect.left_center() + egui::vec2(8.0, 0.0),
            egui::Align2::LEFT_CENTER,
            stage,
            font.clone(),
            p.text,
        );
        if let Some(share) = share {
            painter.text(
                rect.right_center() - egui::vec2(8.0, 0.0),
                egui::Align2::RIGHT_CENTER,
                format!("{}%", (share * 100.0).round() as u32),
                font,
                p.text,
            );
        }
        ui.ctx()
            .request_repaint_after(std::time::Duration::from_millis(200));
        ui.add_space(6.0);
    }
}

/// Sort dropdown, as tall as the search field next to it.
pub(super) fn sort_combo(ui: &mut egui::Ui, id: &str, sort: &mut SortBy) {
    let combo = egui::ComboBox::from_id_salt(id)
        .width(170.0)
        .selected_text(sort_label(*sort));
    widgets::field_combo(ui, combo, |ui| {
        for (value, name) in SORTS {
            ui.selectable_value(sort, value, t!(name));
        }
    });
}

/// Label for a sort order.
pub(super) fn sort_label(sort: SortBy) -> &'static str {
    SORTS.iter().find(|s| s.0 == sort).map_or("", |s| t!(s.1))
}

/// 1234567 → "1.2M".
pub(super) fn compact(n: u64) -> String {
    match n {
        0..1_000 => n.to_string(),
        1_000..1_000_000 => format!("{:.1}K", n as f64 / 1e3),
        _ => format!("{:.1}M", n as f64 / 1e6),
    }
}

#[cfg(test)]
mod tests {
    use super::compact;

    #[test]
    fn compact_numbers() {
        assert_eq!(compact(999), "999");
        assert_eq!(compact(12_300), "12.3K");
        assert_eq!(compact(4_500_000), "4.5M");
    }
}
