//! System tray (Windows and Linux): closing the window hides it, the tray
//! icon brings it back (Open / Play) or quits. Elsewhere closing quits.

use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::mpsc::{self, Receiver, Sender};

#[cfg(any(windows, target_os = "linux"))]
use crate::t;
use eframe::egui;
/// What the tray asked the app to do.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
#[cfg_attr(not(any(windows, target_os = "linux")), allow(dead_code))] // no tray on macOS yet
pub enum Action {
    Play,
}

static QUITTING: AtomicBool = AtomicBool::new(false);

/// Quit was chosen (tray or restart): let the window really close.
pub fn quitting() -> bool {
    QUITTING.load(Ordering::Relaxed)
}

/// If the window doesn't close on its own after quitting (hidden and not processing frames, or
/// stuck shutting something down), exit anyway after this long.
const QUIT_GRACE: std::time::Duration = std::time::Duration::from_secs(3);

/// Longer than `Host::shutdown` ever takes.
const SERVER_GRACE: std::time::Duration = std::time::Duration::from_secs(30);

/// Let the next close request really quit instead of hiding, and make sure the process ends
/// even if closing hangs (a restart into an update must not leave a frozen old window behind).
pub fn set_quitting() {
    if !QUITTING.swap(true, Ordering::Relaxed) {
        std::thread::spawn(|| {
            std::thread::sleep(QUIT_GRACE);
            // Local servers are saving their worlds (`Host::shutdown` limits how long that takes).
            let started = std::time::Instant::now();
            while arctic_core::self_host::any_active() && started.elapsed() < SERVER_GRACE {
                std::thread::sleep(std::time::Duration::from_millis(100));
            }
            std::process::exit(0);
        });
    }
}

pub struct Tray {
    /// Keeps the icon alive (it goes when this is dropped).
    _icon: imp::Handle,
    pub actions: Receiver<Action>,
}

/// Linux: tried once. With no tray host running (GNOME without its
/// extension, say) trying every frame would only waste time; the window
/// then just closes as it always did.
#[cfg(not(windows))]
static TRIED: AtomicBool = AtomicBool::new(false);

#[cfg(windows)]
mod imp {
    use super::*;
    use crate::window;
    use tray_icon::menu::{Menu, MenuEvent, MenuItem, PredefinedMenuItem};
    use tray_icon::{Icon, MouseButton, TrayIconBuilder, TrayIconEvent};

    pub type Handle = tray_icon::TrayIcon;

    const ICON_SIZE: u32 = 32;

    pub fn create(ctx: &egui::Context, tx: Sender<Action>) -> Option<Handle> {
        let open = MenuItem::new(t!("nav.open_arctic_launcher"), true, None);
        let play = MenuItem::new(t!("nav.play"), true, None);
        let quit = MenuItem::new(t!("nav.quit"), true, None);
        let menu = Menu::new();
        menu.append_items(&[&open, &play, &PredefinedMenuItem::separator(), &quit])
            .ok()?;
        let rgba = crate::icon_raster::app_icon_rgba(ICON_SIZE);
        let icon = Icon::from_rgba(rgba, ICON_SIZE, ICON_SIZE).ok()?;
        let tray = TrayIconBuilder::new()
            .with_tooltip(arctic_core::APP_NAME)
            .with_icon(icon)
            .with_menu(Box::new(menu))
            .with_menu_on_left_click(false)
            .build()
            .map_err(|e| log::warn!("tray icon: {e}"))
            .ok()?;

        let (open_id, play_id, quit_id) = (open.id().clone(), play.id().clone(), quit.id().clone());
        let menu_ctx = ctx.clone();
        MenuEvent::set_event_handler(Some(move |event: MenuEvent| {
            if event.id == open_id {
                window::show();
            } else if event.id == play_id {
                window::show();
                let _ = tx.send(Action::Play);
            } else if event.id == quit_id {
                set_quitting();
                window::close();
            }
            menu_ctx.request_repaint();
        }));
        let click_ctx = ctx.clone();
        TrayIconEvent::set_event_handler(Some(move |event: TrayIconEvent| {
            let open = matches!(
                event,
                TrayIconEvent::DoubleClick { .. }
                    | TrayIconEvent::Click {
                        button: MouseButton::Left,
                        button_state: tray_icon::MouseButtonState::Up,
                        ..
                    }
            );
            if open {
                window::show();
                click_ctx.request_repaint();
            }
        }));
        Some(tray)
    }
}

#[cfg(target_os = "linux")]
mod imp {
    use super::*;
    use crate::window;
    use ksni::blocking::TrayMethods;

    pub type Handle = ksni::blocking::Handle<ArcticTray>;

    const ICON_SIZE: u32 = 32;

    pub struct ArcticTray {
        tx: Sender<Action>,
        ctx: egui::Context,
        icon: ksni::Icon,
    }

    impl ArcticTray {
        fn open(&self) {
            window::show();
            self.ctx.request_repaint();
        }
    }

    impl ksni::Tray for ArcticTray {
        fn id(&self) -> String {
            "arctic-launcher".into()
        }

        fn title(&self) -> String {
            arctic_core::APP_NAME.into()
        }

        fn icon_pixmap(&self) -> Vec<ksni::Icon> {
            vec![self.icon.clone()]
        }

        /// A click on the icon.
        fn activate(&mut self, _x: i32, _y: i32) {
            self.open();
        }

        fn menu(&self) -> Vec<ksni::MenuItem<Self>> {
            use ksni::menu::StandardItem;
            vec![
                StandardItem {
                    label: t!("nav.open_arctic_launcher").into(),
                    activate: Box::new(|tray: &mut Self| tray.open()),
                    ..Default::default()
                }
                .into(),
                StandardItem {
                    label: t!("nav.play").into(),
                    activate: Box::new(|tray: &mut Self| {
                        tray.open();
                        let _ = tray.tx.send(Action::Play);
                    }),
                    ..Default::default()
                }
                .into(),
                ksni::MenuItem::Separator,
                StandardItem {
                    label: t!("nav.quit").into(),
                    activate: Box::new(|tray: &mut Self| {
                        set_quitting();
                        window::close();
                        tray.ctx.request_repaint();
                    }),
                    ..Default::default()
                }
                .into(),
            ]
        }
    }

    /// The icon as the tray protocol wants it: ARGB, bytes in that order.
    fn argb(rgba: &[u8]) -> Vec<u8> {
        rgba.as_chunks::<4>()
            .0
            .iter()
            .flat_map(|p| [p[3], p[0], p[1], p[2]])
            .collect()
    }

    pub fn create(ctx: &egui::Context, tx: Sender<Action>) -> Option<Handle> {
        window::set_context(ctx);
        let icon = ksni::Icon {
            width: ICON_SIZE as i32,
            height: ICON_SIZE as i32,
            data: argb(&crate::icon_raster::app_icon_rgba(ICON_SIZE)),
        };
        ArcticTray {
            tx,
            ctx: ctx.clone(),
            icon,
        }
        .disable_dbus_name(arctic_core::update::managed_by_flatpak())
        .spawn()
        .map_err(|e| log::info!("no system tray here: {e}"))
        .ok()
    }

    #[cfg(test)]
    mod tests {
        #[test]
        fn argb_puts_alpha_first() {
            assert_eq!(
                super::argb(&[1, 2, 3, 4, 5, 6, 7, 8]),
                [4, 1, 2, 3, 8, 5, 6, 7]
            );
        }
    }
}

#[cfg(not(any(windows, target_os = "linux")))]
mod imp {
    use super::*;

    pub type Handle = ();

    pub fn create(_ctx: &egui::Context, _tx: Sender<Action>) -> Option<Handle> {
        None
    }
}

/// Linux: the tray is built by a helper thread and picked up by polling. Starting the D-Bus
/// icon (ksni) can block for good when no StatusNotifier host answers; done on the UI thread
/// that left the window hidden forever, since eframe shows it only after the first frame.
#[cfg(not(target_os = "windows"))]
mod pending {
    use super::*;
    use std::sync::Mutex;
    use std::sync::mpsc::TryRecvError;
    use std::time::{Duration, Instant};

    /// Log a notice once the icon has taken this long.
    const NOTICE_AFTER: Duration = Duration::from_secs(5);
    /// Stop waiting after this long (the stuck thread stays parked) so nothing keeps polling.
    const ABANDON_AFTER: Duration = Duration::from_secs(30);
    /// Gap between two looks at the helper thread.
    const RECHECK: Duration = Duration::from_millis(250);

    /// One attempt in flight.
    struct Attempt {
        icon_rx: Receiver<Option<imp::Handle>>,
        actions_rx: Receiver<Action>,
        began: Instant,
        noticed: bool,
    }

    enum Progress {
        Waiting,
        NoTray,
        Ready(imp::Handle),
    }

    static CURRENT: Mutex<Option<Attempt>> = Mutex::new(None);

    impl Attempt {
        /// Spawn the helper thread; the action channel exists before the icon does.
        fn launch(ctx: &egui::Context) -> Option<Attempt> {
            let (actions_tx, actions_rx) = mpsc::channel();
            let (icon_tx, icon_rx) = mpsc::channel();
            let worker_ctx = ctx.clone();
            let spawned = std::thread::Builder::new()
                .name(String::from("tray"))
                .spawn(move || {
                    // May answer, fail or never return; the UI thread does not wait for it.
                    let _ = icon_tx.send(imp::create(&worker_ctx, actions_tx));
                });
            if let Err(err) = spawned {
                log::warn!("no thread for the tray icon: {err}");
                return None;
            }
            Some(Attempt {
                icon_rx,
                actions_rx,
                began: Instant::now(),
                noticed: false,
            })
        }

        /// Look at the helper without blocking.
        fn check(&mut self) -> Progress {
            match self.icon_rx.try_recv() {
                Ok(Some(handle)) => Progress::Ready(handle),
                Ok(None) | Err(TryRecvError::Disconnected) => Progress::NoTray,
                Err(TryRecvError::Empty) => {
                    let waited = self.began.elapsed();
                    if waited > ABANDON_AFTER {
                        log::warn!(
                            "the system tray never answered in {waited:?}: carrying on without it"
                        );
                        return Progress::NoTray;
                    }
                    if waited > NOTICE_AFTER && !std::mem::replace(&mut self.noticed, true) {
                        log::warn!(
                            "the system tray is taking its time ({waited:?} so far); the launcher carries on without it"
                        );
                    }
                    Progress::Waiting
                }
            }
        }
    }

    /// Called again on later passes until it yields a tray or settles on having none.
    pub fn poll(ctx: &egui::Context) -> Option<Tray> {
        let mut guard = CURRENT.lock().ok()?;
        let progress = match guard.as_mut() {
            Some(attempt) => attempt.check(),
            None => {
                // Only ever one attempt per run, so a failure is final.
                if TRIED.swap(true, Ordering::Relaxed) {
                    return None;
                }
                *guard = Some(Attempt::launch(ctx)?);
                ctx.request_repaint_after(RECHECK);
                return None;
            }
        };
        match progress {
            Progress::Waiting => {
                ctx.request_repaint_after(RECHECK);
                None
            }
            Progress::NoTray => guard.take().and(None),
            Progress::Ready(handle) => guard.take().map(|done| Tray {
                _icon: handle,
                actions: done.actions_rx,
            }),
        }
    }
}

impl Tray {
    /// Windows creates the icon on the spot; elsewhere see [`pending`]: the first call only
    /// starts the work and later calls return the tray once it exists.
    #[cfg(target_os = "windows")]
    pub fn new(ctx: &egui::Context) -> Option<Self> {
        let (tx, rx) = mpsc::channel();
        imp::create(ctx, tx).map(|_icon| Tray { _icon, actions: rx })
    }

    #[cfg(not(target_os = "windows"))]
    pub fn new(ctx: &egui::Context) -> Option<Self> {
        pending::poll(ctx)
    }
}
