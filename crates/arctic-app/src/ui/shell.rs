//! Window layout: backdrop, sidebar, update banner, animated tab content,
//! dialogs and toasts.

use eframe::egui::{self, RichText};

use crate::app::{ArcticApp, Tab, UpdateState};
use crate::art::scenery;
use crate::motion::{TAB_TRANSITION, eased, format_bytes};
use crate::theme;
use crate::toasts::ToastAction;
use crate::widgets;
use crate::{t, tf};
const NAV_WIDTH: f32 = 200.0;
/// How far (px) a tab slides while fading in.
const TAB_SLIDE: f32 = 14.0;
/// Space between a page and the right edge of the window (the scroll bar sits on the edge itself).
const PAGE_SIDE: i8 = 28;
/// A spinning panorama backdrop is redrawn about 30 times a second (vanilla turns 2° a second).
const PANORAMA_FRAME: std::time::Duration = std::time::Duration::from_millis(33);

impl ArcticApp {
    pub(crate) fn shell(&mut self, ui: &mut egui::Ui) {
        let p = self.palette();
        let ctx = ui.ctx().clone();
        let now = ctx.input(|i| i.time);
        let backdrop = ctx.layer_painter(egui::LayerId::background());
        let mut painted = false;
        use arctic_core::settings::Backdrop;
        // A captured panorama, spinning like the game's title screen (still when animations are off).
        if let Some(dir) = self.settings.panorama_background().map(|d| d.to_path_buf()) {
            let rect = ctx.content_rect();
            let moving = self.animated() && !self.software_gl;
            let spin = if moving {
                crate::panorama_gl::spin_at(now, arctic_panorama::VANILLA_DPS)
            } else {
                0.0
            };
            if crate::panorama_gl::paint(&ctx, &backdrop, rect, &dir, spin) {
                crate::art::world::dim(&backdrop, rect, p.bg);
                painted = true;
                if moving {
                    ctx.request_repaint_after(PANORAMA_FRAME);
                }
            }
        }
        let custom = (self.settings.backdrop == Backdrop::Custom && !painted)
            .then(|| self.settings.custom_backdrop.clone())
            .flatten();
        if self.settings.backdrop == Backdrop::Picture || custom.is_some() {
            let instance = self.selected_instance();
            let game_dir = instance.game_dir(&self.dirs);
            let version = instance
                .version
                .clone()
                .or_else(|| self.settings.last_version.clone());
            self.world_backdrop
                .want(&ctx, &self.dirs, game_dir, version, custom);
            if !self.world_backdrop.missing() {
                self.world_backdrop
                    .paint(&backdrop, ctx.content_rect(), p.bg);
                painted = true;
            }
        }
        // No picture yet (a new player): the painted arctic night.
        if !painted {
            scenery::paint(
                &backdrop,
                ctx.content_rect(),
                &p.scene,
                now as f32,
                self.animated(),
            );
        }

        // Glass: the backdrop, blurred, behind every card and the sidebar (found once laid out).
        if p.glass && !self.software_gl {
            backdrop.add(crate::glass::backdrop_callback(ctx.content_rect()));
        }

        let nav = egui::Panel::left("nav")
            .resizable(false)
            .show_separator_line(false)
            .exact_size(NAV_WIDTH)
            .frame(theme::nav_frame(p))
            .show(ui, |ui| self.nav(ui));
        // Only the right edge gets a border.
        let edge = nav.response.rect.right() - 0.5;
        ui.painter().vline(
            edge,
            nav.response.rect.y_range(),
            egui::Stroke::new(1.0, p.card_stroke),
        );

        #[cfg(windows)]
        if let Some(banner) = self.build_signature.banner() {
            egui::Panel::top("build_signature_banner")
                .frame(theme::strip(p))
                .show(ui, |ui| self.build_signature_banner(ui, banner));
        }

        if self.banner_visible() {
            egui::Panel::top("update_banner")
                .frame(theme::strip(p))
                .show(ui, |ui| self.update_banner(ui));
        }

        egui::CentralPanel::default()
            // No margin on the right: the scroll bar sits on the window's edge, and the page keeps its own
            // space from it (PAGE_SIDE) inside the scroll area.
            .frame(egui::Frame::new().inner_margin(egui::Margin {
                left: PAGE_SIDE,
                right: 0,
                top: 24,
                bottom: 24,
            }))
            .show(ui, |ui| {
                let t = eased(now, self.tab_changed_at, TAB_TRANSITION);
                if t < 1.0 {
                    ctx.request_repaint();
                }
                ui.multiply_opacity(t);
                ui.add_space((1.0 - t) * TAB_SLIDE);
                let discover_content = self.tab == Tab::Discover;
                if self.tab == Tab::Skins || discover_content {
                    // The catalog scrolls inside these pages while their controls stay visible.
                    egui::Frame::new()
                        .inner_margin(egui::Margin {
                            right: PAGE_SIDE,
                            ..egui::Margin::ZERO
                        })
                        .show(ui, |ui| {
                            if discover_content {
                                self.discover_tab(ui);
                            } else {
                                self.skins_tab(ui);
                            }
                        });
                    return;
                }
                // A scroll position of its own for each page (one shared by all would carry the
                // Settings page's scroll over to Play).
                egui::ScrollArea::vertical()
                    .id_salt(("page_scroll", self.tab as usize))
                    .auto_shrink(false)
                    .show(ui, |ui| {
                        egui::Frame::new()
                            .inner_margin(egui::Margin {
                                right: PAGE_SIDE,
                                ..egui::Margin::ZERO
                            })
                            .show(ui, |ui| match self.tab {
                                Tab::Play => self.play_tab(ui),
                                Tab::Accounts => self.accounts_tab(ui),
                                Tab::Instances => self.instances_tab(ui),
                                Tab::Discover | Tab::Skins => {}
                                Tab::Bedrock => self.bedrock_tab(ui),
                                Tab::Together => self.together_tab(ui),
                                Tab::Screenshots => self.screenshots_tab(ui),
                                Tab::Stats => self.stats_tab(ui),
                                Tab::Logs => self.logs_tab(ui),
                                Tab::Settings => self.settings_tab(ui),
                                Tab::About => self.about_tab(ui),
                            });
                    });
            });

        self.onboarding_dialog(&ctx);
        self.add_account_dialog(&ctx);
        self.arctic_manage_dialog(&ctx);
        self.remove_account_dialog(&ctx);
        self.performance_off_dialog(&ctx);
        self.gallery_name_dialog(&ctx);
        self.cape_gallery_dialogs(&ctx);
        self.cape_maker_dialog(&ctx);
        self.send_logs_dialog(&ctx);
        self.client_off_dialog(&ctx);
        self.game_switch_dialog(&ctx);
        self.profile_dialogs(&ctx);
        self.create_instance_dialog(&ctx);
        self.suggest_dialog(&ctx);
        self.import_worlds_dialog(&ctx);
        self.share_dialogs(&ctx);
        self.migrate_dialog(&ctx);
        self.storage_dialog(&ctx);
        self.whats_new_dialog(&ctx);
        self.close_prompt_dialog(&ctx);
        self.join_confirm_dialog(&ctx);
        self.mod_malware_dialog(&ctx);
        self.world_confirm_dialog(&ctx);
        self.mod_clash_dialog(&ctx);
        self.required_update_overlay(&ctx);
        if p.glass && !self.software_gl {
            crate::glass::note_panes(&ctx, &[p.card_fill, p.nav_fill]);
        }
        self.friends_tick(now, self.tab == Tab::Together);
        self.arctic_tick(now);
        self.chat_tick(now, self.tab == Tab::Together);
        if let Some(action) = self.toasts.show(&ctx, p) {
            match action {
                ToastAction::ShowLogs(id) => self.show_run_log(id, now),
                ToastAction::OpenFriends => self.set_tab(Tab::Together, now),
                ToastAction::LinkAccount { into, other } => self.link_accounts(&into, &other),
                ToastAction::SendCrash(id) => self.send_crash_report(id),
                ToastAction::WhatsNew(url) => ctx.open_url(egui::OpenUrl::new_tab(url)),
                ToastAction::Fix { run, fix } => self.apply_crash_fix(run, &fix),
            }
        }
    }

    #[cfg(windows)]
    fn build_signature_banner(
        &mut self,
        ui: &mut egui::Ui,
        banner: crate::build_signature::Banner,
    ) {
        use crate::build_signature::Banner;
        let p = self.palette();
        let (message, color) = match banner {
            Banner::Unsigned => (t!("nav.unsigned_build_warning"), p.warn),
            Banner::Untrusted => (t!("nav.untrusted_build_warning"), p.error),
        };
        ui.add(egui::Label::new(RichText::new(message).strong().color(color)).wrap());
        widgets::row(ui, |ui| {
            ui.hyperlink_to(t!("nav.download_official_build"), super::about::WEBSITE);
            if banner == Banner::Unsigned
                && widgets::button(ui, p, None, t!("nav.dismiss"), false).clicked()
            {
                self.build_signature.dismiss_unsigned();
            }
        });
    }

    fn banner_visible(&self) -> bool {
        update_banner_visible(&self.update, self.settings.auto_install_updates)
    }

    fn update_banner(&mut self, ui: &mut egui::Ui) {
        let p = self.palette();
        crate::widgets::row(ui, |ui| match &self.update {
            UpdateState::Available { info, .. } => {
                let info = info.clone();
                let text = if info.required {
                    RichText::new(tf!(
                        "nav.required_update_install_to_keep_playing",
                        version = info.version
                    ))
                    .color(p.warn)
                } else {
                    RichText::new(tf!(
                        "nav.arctic_launcher_is_available",
                        version = info.version
                    ))
                    .color(p.accent)
                };
                ui.label(text);
                if widgets::button(ui, p, None, t!("nav.update"), true).clicked() {
                    self.start_update(info.clone());
                }
                if info.internal {
                    // Internal builds have no release page: the server's notes on hover.
                    ui.label(RichText::new(t!("nav.release_notes")).color(p.muted))
                        .on_hover_text(&info.notes);
                } else {
                    ui.hyperlink_to(t!("nav.release_notes"), &info.page_url);
                }
                if !info.required
                    && crate::widgets::button(ui, p, None, t!("nav.later"), false).clicked()
                {
                    self.update = UpdateState::Available {
                        info,
                        dismissed: true,
                    };
                }
            }
            UpdateState::Installing { done, total, .. } => {
                let fraction = if *total > 0 {
                    *done as f32 / *total as f32
                } else {
                    0.0
                };
                ui.label(tf!(
                    "nav.downloading_update",
                    format_bytes = format_bytes(*done),
                    format_bytes2 = format_bytes(*total)
                ));
                ui.add(egui::ProgressBar::new(fraction).desired_width(220.0));
            }
            UpdateState::Installed { .. } => {
                ui.label(
                    RichText::new(t!("nav.update_installed_its_used_next_time_you_open"))
                        .color(p.accent),
                );
                if widgets::button(ui, p, None, t!("nav.restart_now"), true).clicked() {
                    self.restart_after_update(ui.ctx());
                }
            }
            UpdateState::Failed {
                error,
                retry: Some(info),
            } => {
                let info = info.clone();
                ui.label(RichText::new(tf!("nav.update_failed_2", error = error)).color(p.error));
                if crate::widgets::button(ui, p, None, t!("nav.retry"), false).clicked() {
                    self.start_update(info);
                }
            }
            _ => {}
        });
    }

    pub(crate) fn restart_after_update(&mut self, ctx: &egui::Context) {
        if let Err(e) = arctic_core::update::restart() {
            // Keep the required flag so Play stays blocked on the old binary.
            self.toasts.push(
                crate::toasts::Kind::Error,
                t!("nav.could_not_restart"),
                tf!("nav.please_reopen_the_launcher", e = e),
            );
            return;
        }
        crate::tray::set_quitting();
        ctx.send_viewport_cmd(egui::ViewportCommand::Close);
    }
}

// Required updates retain their dedicated overlay. Downloading stays quiet with auto-install,
// but an installed update or a retryable failure is always surfaced.
fn update_banner_visible(state: &UpdateState, auto_install: bool) -> bool {
    match state {
        UpdateState::Available { info, dismissed } => !info.required && !dismissed,
        UpdateState::Installing { info, .. } => !info.required && !auto_install,
        UpdateState::Installed { required } => !required,
        UpdateState::Failed {
            retry: Some(info), ..
        } => !info.required,
        _ => false,
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use arctic_core::update::UpdateInfo;

    fn info(required: bool) -> UpdateInfo {
        UpdateInfo {
            version: "1.2.3".parse().unwrap(),
            required,
            notes: String::new(),
            page_url: String::new(),
            asset_url: String::new(),
            asset_size: 0,
            sha256: String::new(),
            internal: false,
        }
    }

    #[test]
    fn normal_install_banners_follow_auto_install_setting() {
        let state = UpdateState::Installing {
            info: info(false),
            done: 0,
            total: 1,
        };
        assert!(!update_banner_visible(&state, true));
        assert!(update_banner_visible(&state, false));
    }

    #[test]
    fn installed_and_retryable_failed_banners_show_regardless_of_auto_install() {
        for auto in [false, true] {
            assert!(update_banner_visible(
                &UpdateState::Installed { required: false },
                auto
            ));
            assert!(update_banner_visible(
                &UpdateState::Failed {
                    error: "failed".into(),
                    retry: Some(info(false)),
                },
                auto
            ));
        }
    }

    #[test]
    fn required_updates_use_overlay_and_available_updates_can_be_dismissed() {
        for auto in [false, true] {
            for state in [
                UpdateState::Available {
                    info: info(true),
                    dismissed: false,
                },
                UpdateState::Installing {
                    info: info(true),
                    done: 0,
                    total: 1,
                },
                UpdateState::Installed { required: true },
                UpdateState::Failed {
                    error: "failed".into(),
                    retry: Some(info(true)),
                },
                UpdateState::Failed {
                    error: "check failed".into(),
                    retry: None,
                },
                UpdateState::Idle,
                UpdateState::Checking,
                UpdateState::UpToDate,
            ] {
                assert!(!update_banner_visible(&state, auto));
            }
            for dismissed in [false, true] {
                assert_eq!(
                    update_banner_visible(
                        &UpdateState::Available {
                            info: info(false),
                            dismissed
                        },
                        auto
                    ),
                    !dismissed
                );
            }
        }
    }
}
