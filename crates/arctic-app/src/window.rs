//! Show, hide and close the main window directly through the OS, which
//! keeps working while the window is hidden (egui doesn't run frames then).

use std::sync::atomic::{AtomicBool, AtomicIsize, Ordering};

use raw_window_handle::HasWindowHandle;

/// The main window's native handle (Windows `HWND`), 0 until known.
static HANDLE: AtomicIsize = AtomicIsize::new(0);

/// Remember the window handle (call once the window exists).
pub fn remember(window: &impl HasWindowHandle) {
    if let Ok(handle) = window.window_handle() {
        if let raw_window_handle::RawWindowHandle::Win32(win32) = handle.as_raw() {
            HANDLE.store(win32.hwnd.get(), Ordering::Relaxed);
        }
        #[cfg(not(windows))]
        WAYLAND.store(
            matches!(
                handle.as_raw(),
                raw_window_handle::RawWindowHandle::Wayland(_)
            ),
            Ordering::Relaxed,
        );
        imp::remembered();
    }
}

pub fn is_known() -> bool {
    HANDLE.load(Ordering::Relaxed) != 0 || imp::known()
}

/// Hidden in the tray (or started hidden), as far as this app has hidden or shown it.
static HIDDEN: AtomicBool = AtomicBool::new(false);

pub fn hidden() -> bool {
    HIDDEN.load(Ordering::Relaxed)
}

#[cfg(not(windows))]
static WAYLAND: AtomicBool = AtomicBool::new(false);
#[cfg(not(windows))]
static WAYLAND_TRAY_MINIMIZED: AtomicBool = AtomicBool::new(false);

/// A Wayland tray hide minimizes the window, so the compositor can also restore it.
pub fn restore_on_focus() {
    #[cfg(not(windows))]
    if WAYLAND_TRAY_MINIMIZED.swap(false, Ordering::Relaxed) {
        HIDDEN.store(false, Ordering::Relaxed);
    }
}

/// The window starts hidden (see `--hidden`).
pub fn started_hidden() {
    HIDDEN.store(true, Ordering::Relaxed);
}

/// Frames left in which a hidden start keeps telling eframe to stay hidden (it shows the window
/// once its first frame is drawn).
static HOLD_FRAMES: std::sync::atomic::AtomicU32 = std::sync::atomic::AtomicU32::new(30);
const HOLD_STEP: std::time::Duration = std::time::Duration::from_millis(50);

/// Every frame: a window that should be hidden stays hidden.
pub fn keep_hidden(ctx: &eframe::egui::Context) {
    if !HIDDEN.load(Ordering::Relaxed) {
        return;
    }
    #[cfg(not(windows))]
    if WAYLAND_TRAY_MINIMIZED.load(Ordering::Relaxed) {
        return;
    }
    ctx.send_viewport_cmd(eframe::egui::ViewportCommand::Visible(false));
    #[cfg(windows)]
    imp::hide_now();
    if HOLD_FRAMES.load(Ordering::Relaxed) > 0 {
        HOLD_FRAMES.fetch_sub(1, Ordering::Relaxed);
        ctx.request_repaint_after(HOLD_STEP);
    }
}

#[cfg(windows)]
mod imp {
    use windows_sys::Win32::UI::WindowsAndMessaging::{
        IsIconic, IsWindowVisible, PostMessageW, SW_HIDE, SW_RESTORE, SW_SHOW, SetForegroundWindow,
        ShowWindow, WM_CLOSE,
    };

    use super::*;

    fn hwnd() -> Option<*mut core::ffi::c_void> {
        let raw = HANDLE.load(Ordering::Relaxed);
        (raw != 0).then_some(raw as *mut core::ffi::c_void)
    }

    /// The handle is the whole answer here.
    pub fn known() -> bool {
        false
    }

    pub fn remembered() {}

    pub fn show() {
        HIDDEN.store(false, Ordering::Relaxed);
        if let Some(hwnd) = hwnd() {
            // SAFETY: `hwnd` is our own live top-level window.
            unsafe {
                ShowWindow(hwnd, SW_SHOW);
                if IsIconic(hwnd) != 0 {
                    ShowWindow(hwnd, SW_RESTORE);
                }
                SetForegroundWindow(hwnd);
            }
        }
    }

    pub fn hide() {
        HIDDEN.store(true, Ordering::Relaxed);
        if let Some(hwnd) = hwnd() {
            // SAFETY: as above.
            unsafe {
                ShowWindow(hwnd, SW_HIDE);
            }
        }
    }

    /// Hide the window if it's showing (it should be hidden).
    pub fn hide_now() {
        if let Some(hwnd) = hwnd() {
            // SAFETY: as above.
            unsafe {
                if IsWindowVisible(hwnd) != 0 {
                    ShowWindow(hwnd, SW_HIDE);
                }
            }
        }
    }

    pub fn close() {
        if let Some(hwnd) = hwnd() {
            // SAFETY: as above; posting WM_CLOSE asks the app to close normally.
            unsafe {
                PostMessageW(hwnd, WM_CLOSE, 0, 0);
            }
        }
    }
}

#[cfg(not(windows))]
mod imp {
    use std::sync::OnceLock;
    use std::sync::atomic::{AtomicBool, Ordering};

    use eframe::egui::{self, ViewportCommand};

    use super::{HIDDEN, WAYLAND, WAYLAND_TRAY_MINIMIZED};

    /// There's no native handle to keep here: the window is driven through
    /// egui (which keeps working while hidden, as the tray's events wake it).
    static KNOWN: AtomicBool = AtomicBool::new(false);
    static CTX: OnceLock<egui::Context> = OnceLock::new();

    pub fn known() -> bool {
        KNOWN.load(Ordering::Relaxed)
    }

    pub fn remembered() {
        KNOWN.store(true, Ordering::Relaxed);
    }

    /// Let show, hide and close reach the window (the tray calls this).
    #[cfg_attr(not(target_os = "linux"), allow(dead_code))]
    pub fn set_context(ctx: &egui::Context) {
        let _ = CTX.set(ctx.clone());
    }

    pub fn show() {
        WAYLAND_TRAY_MINIMIZED.store(false, Ordering::Relaxed);
        HIDDEN.store(false, Ordering::Relaxed);
        if let Some(ctx) = CTX.get() {
            ctx.send_viewport_cmd(ViewportCommand::Visible(true));
            ctx.send_viewport_cmd(ViewportCommand::Minimized(false));
            ctx.send_viewport_cmd(ViewportCommand::Focus);
            ctx.request_repaint();
        }
    }

    pub fn hide() {
        HIDDEN.store(true, Ordering::Relaxed);
        if let Some(ctx) = CTX.get() {
            // Wayland can't hide a window from its own app: minimize instead.
            let wayland = WAYLAND.load(Ordering::Relaxed);
            WAYLAND_TRAY_MINIMIZED.store(wayland, Ordering::Relaxed);
            ctx.send_viewport_cmd(if wayland {
                ViewportCommand::Minimized(true)
            } else {
                ViewportCommand::Visible(false)
            });
            ctx.request_repaint();
        }
    }

    #[cfg_attr(not(target_os = "linux"), allow(dead_code))]
    pub fn close() {
        if let Some(ctx) = CTX.get() {
            ctx.send_viewport_cmd(ViewportCommand::Close);
            ctx.request_repaint();
        }
    }
}

/// The tray closes the window from outside.
#[cfg(windows)]
pub use imp::close;
#[cfg(not(windows))]
#[cfg_attr(not(target_os = "linux"), allow(unused_imports))]
pub use imp::{close, set_context};
pub use imp::{hide, show};

/// Store the egui context so show/hide/close work without a tray too (also for a second start
/// handed over by [`crate::single_instance`]). Call it once the context exists.
#[cfg(not(target_os = "windows"))]
pub fn adopt_context(ctx: &eframe::egui::Context) {
    imp::set_context(ctx);
}
/// Windows goes through the HWND kept by [`remember`]; the context is not needed.
#[cfg(target_os = "windows")]
pub fn adopt_context(_ctx: &eframe::egui::Context) {}
/// Number of frames painted since start.
static FRAMES_DRAWN: std::sync::atomic::AtomicU32 = std::sync::atomic::AtomicU32::new(0);
/// Record one painted frame (first thing in every ui pass).
pub fn count_frame() {
    FRAMES_DRAWN.fetch_add(1, Ordering::Relaxed);
}
fn any_frame_drawn() -> bool {
    FRAMES_DRAWN.load(Ordering::Relaxed) != 0
}

mod timing {
    use std::time::Duration;
    /// Wait before the first check.
    pub const WARMUP: Duration = Duration::from_millis(600);
    /// Gap between checks.
    pub const POLL: Duration = Duration::from_millis(250);
    /// After a first frame, keep requesting frames until this much time has passed.
    pub const KEEP_FRAMES: Duration = Duration::from_secs(3);
    /// Give up (and complain) if nothing was painted by then.
    pub const GIVE_UP: Duration = Duration::from_secs(20);
}

/// What the watchdog does on one tick.
enum Step {
    Settled,
    GaveUp,
    Refresh,
    Nudge,
}

fn next_step(painted: bool, waited: std::time::Duration) -> Step {
    match (painted, waited) {
        (true, w) if w > timing::KEEP_FRAMES => Step::Settled,
        (true, _) => Step::Refresh,
        (false, w) if w > timing::GIVE_UP => Step::GaveUp,
        (false, _) => Step::Nudge,
    }
}

/// Start the watchdog thread that makes sure the window gets shown.
///
/// eframe keeps the window hidden until its first frame is painted. Under Wayland a hidden
/// surface gets no frame callbacks and egui only paints on demand, so that first frame may never
/// come; on X11 an unmapped window looks minimized/occluded to egui, with the same result. A
/// separate thread is the documented way to wake the event loop when no egui pass is running.
/// It keeps frames coming for a few seconds and, while nothing is painted, asks for the window.
/// A start hidden in the tray (`--hidden`) is left alone.
pub fn start_show_watchdog(ctx: &eframe::egui::Context) {
    use eframe::egui::ViewportCommand;
    let ctx = ctx.clone();
    std::thread::spawn(move || {
        std::thread::sleep(timing::WARMUP);
        let began = std::time::Instant::now();
        let mut nudges = 0u32;
        while !hidden() {
            let waited = began.elapsed();
            match next_step(any_frame_drawn(), waited) {
                Step::Settled => {
                    if nudges != 0 {
                        log::info!("the window came up after {nudges} nudge(s)");
                    }
                    break;
                }
                Step::GaveUp => {
                    log::error!(
                        "no frame has been painted in {waited:?}: the window may not be on screen"
                    );
                    break;
                }
                Step::Refresh => ctx.request_repaint(),
                Step::Nudge => {
                    nudges += 1;
                    if nudges == 1 {
                        log::warn!("nothing painted yet: asking for the window again");
                    }
                    for cmd in [
                        ViewportCommand::Minimized(false),
                        ViewportCommand::Visible(true),
                    ] {
                        ctx.send_viewport_cmd(cmd);
                    }
                    ctx.request_repaint();
                }
            }
            std::thread::sleep(timing::POLL);
        }
    });
}
