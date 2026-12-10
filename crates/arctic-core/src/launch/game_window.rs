//! "Start the game maximized": Minecraft has no option for it. The Arctic Client maximizes its
//! own window (every system, see its WindowMaximizeMixin); the launcher also asks the system to
//! maximize the game's window, which covers games without the Arctic Client and LWJGL 2
//! (1.8.9-1.12.2), which can't do it itself: on Windows directly, on Linux through the X11
//! window manager (Xorg, and XWayland under Wayland). On macOS the client does it alone.
//! On Windows the same watcher also brings the game forward, whether maximized or not.
//! On Windows the Arctic Client opens LWJGL 2 games borderless over the whole screen instead
//! (LegacyBorderless): a window without a title bar is left as it is, since maximizing it would
//! shrink it to the work area and bring back the slow composed (GDI) presentation.

use std::time::Duration;

/// How long after the start the game's window is looked for (a first start after an update is slow).
#[cfg_attr(not(any(windows, target_os = "linux")), allow(dead_code))]
const WATCH_FOR: Duration = Duration::from_secs(180);
#[cfg_attr(not(any(windows, target_os = "linux")), allow(dead_code))]
const POLL: Duration = Duration::from_millis(150);

/// The JVM flag that tells the Arctic Client to maximize its window.
pub const CLIENT_FLAG: &str = "-Darctic.maximized=true";

/// Hand the foreground to the game at spawn, then focus/maximize its window once it opens.
pub fn on_spawn(pid: u32, maximize: bool) {
    #[cfg(windows)]
    {
        // Do this immediately, while the launcher still owns the foreground. Best effort (a
        // detached CLI might not own it). KeepOpen still leaves the launcher running behind it.
        // SAFETY: grants permission to a process id just returned by a successful spawn.
        unsafe {
            windows_sys::Win32::UI::WindowsAndMessaging::AllowSetForegroundWindow(pid);
        }
        std::thread::spawn(move || imp::watch(pid, maximize));
    }
    #[cfg(target_os = "linux")]
    if maximize {
        std::thread::spawn(move || imp::watch(pid));
    }
    #[cfg(not(any(windows, target_os = "linux")))]
    let _ = (pid, maximize);
}

/// `WS_CAPTION`: the title bar (`WS_BORDER | WS_DLGFRAME`).
#[cfg(any(windows, test))]
const WS_CAPTION: u32 = 0x00C0_0000;

/// Maximize only a window with a title bar: one without is borderless over the screen already
/// (the Arctic Client's LWJGL 2 window, or a game in fullscreen).
#[cfg(any(windows, test))]
fn should_maximize(maximize: bool, style: u32) -> bool {
    maximize && style & WS_CAPTION == WS_CAPTION
}

/// Both actions use the same window discovery, including when maximizing is disabled.
#[cfg(any(windows, test))]
fn apply_windows_actions(maximize: bool, maximize_window: impl FnOnce(), focus: impl FnOnce()) {
    if maximize {
        maximize_window();
    }
    focus();
}

#[cfg(windows)]
mod imp {
    use std::time::Instant;

    use windows_sys::Win32::Foundation::{HWND, LPARAM};
    use windows_sys::Win32::UI::WindowsAndMessaging::{
        EnumWindows, GWL_STYLE, GetClassNameW, GetWindowLongW, GetWindowThreadProcessId,
        IsWindowVisible, SW_MAXIMIZE, SetForegroundWindow, ShowWindow,
    };

    use super::{POLL, WATCH_FOR};

    /// Window classes of LWJGL 3's GLFW (1.13 to 26.2), its SDL (26.3 on) and LWJGL 2.
    const GAME_CLASSES: [&str; 3] = ["GLFW30", "SDL_app", "LWJGL"];

    struct Search {
        pid: u32,
        found: Option<HWND>,
    }

    pub fn watch(pid: u32, maximize: bool) {
        let start = Instant::now();
        while start.elapsed() < WATCH_FOR {
            if let Some(hwnd) = find(pid) {
                // SAFETY: a live top-level window of the game, found just now.
                unsafe {
                    let style = GetWindowLongW(hwnd, GWL_STYLE) as u32;
                    let maximize_it = super::should_maximize(maximize, style);
                    if maximize && !maximize_it {
                        log::info!("the game window is borderless; not maximizing it");
                    }
                    super::apply_windows_actions(
                        maximize_it,
                        || {
                            ShowWindow(hwnd, SW_MAXIMIZE);
                            log::info!("maximized the game window");
                        },
                        || {
                            if SetForegroundWindow(hwnd) != 0 {
                                log::info!("focused the game window");
                            }
                        },
                    );
                }
                return;
            }
            std::thread::sleep(POLL);
        }
    }

    fn find(pid: u32) -> Option<HWND> {
        let mut search = Search { pid, found: None };
        // SAFETY: the callback only runs during this call, while `search` is alive.
        unsafe {
            EnumWindows(Some(visit), &mut search as *mut Search as LPARAM);
        }
        search.found
    }

    unsafe extern "system" fn visit(hwnd: HWND, lparam: LPARAM) -> i32 {
        // SAFETY: `lparam` is the `Search` that `find` passed in.
        let search = unsafe { &mut *(lparam as *mut Search) };
        let mut owner = 0u32;
        // SAFETY: `hwnd` comes from EnumWindows; the out pointers are valid locals.
        unsafe {
            GetWindowThreadProcessId(hwnd, &mut owner);
            if owner != search.pid || IsWindowVisible(hwnd) == 0 {
                return 1;
            }
            let mut class = [0u16; 32];
            let len = GetClassNameW(hwnd, class.as_mut_ptr(), class.len() as i32);
            let class = String::from_utf16_lossy(&class[..len.max(0) as usize]);
            if GAME_CLASSES.contains(&class.as_str()) {
                search.found = Some(hwnd);
                return 0;
            }
        }
        1
    }
}

#[cfg(target_os = "linux")]
mod imp {
    use std::time::Instant;

    use x11rb::connection::Connection;
    use x11rb::protocol::res::{ClientIdMask, ClientIdSpec, ConnectionExt as _};
    use x11rb::protocol::xproto::{
        Atom, ClientMessageEvent, ConnectionExt as _, EventMask, MapState, Window,
    };

    use super::{POLL, WATCH_FOR};

    /// `_NET_WM_STATE_ADD` in a `_NET_WM_STATE` request.
    const STATE_ADD: u32 = 1;
    /// The game's window sits at most this deep under the root (inside the window manager's frame).
    const MAX_DEPTH: u8 = 3;

    pub fn watch(pid: u32) {
        // Without an X server (a Wayland-only session) only the Arctic Client can do it.
        if std::env::var_os("DISPLAY").is_none() {
            return;
        }
        let Ok((conn, screen)) = x11rb::connect(None) else {
            return;
        };
        let root = conn.setup().roots[screen].root;
        let atom = |name: &str| -> Option<Atom> {
            Some(
                conn.intern_atom(false, name.as_bytes())
                    .ok()?
                    .reply()
                    .ok()?
                    .atom,
            )
        };
        let (Some(state), Some(vert), Some(horz)) = (
            atom("_NET_WM_STATE"),
            atom("_NET_WM_STATE_MAXIMIZED_VERT"),
            atom("_NET_WM_STATE_MAXIMIZED_HORZ"),
        ) else {
            return;
        };
        let start = Instant::now();
        while start.elapsed() < WATCH_FOR {
            if let Some(window) = find(&conn, root, pid) {
                let event =
                    ClientMessageEvent::new(32, window, state, [STATE_ADD, vert, horz, 1, 0]);
                let mask = EventMask::SUBSTRUCTURE_REDIRECT | EventMask::SUBSTRUCTURE_NOTIFY;
                if conn.send_event(false, root, mask, event).is_ok() && conn.flush().is_ok() {
                    log::info!("maximized the game window");
                }
                return;
            }
            std::thread::sleep(POLL);
        }
    }

    /// The game's visible window: one made by the X client that is process `pid`.
    fn find(conn: &impl Connection, root: Window, pid: u32) -> Option<Window> {
        let base = client_base(conn, pid)?;
        let mask = conn.setup().resource_id_mask;
        search(conn, root, MAX_DEPTH, &|w| w & !mask == base)
    }

    /// The id range X gave process `pid`'s connection (what its windows' ids start with).
    fn client_base(conn: &impl Connection, pid: u32) -> Option<u32> {
        let all = ClientIdSpec {
            client: 0,
            mask: ClientIdMask::LOCAL_CLIENT_PID,
        };
        let reply = conn.res_query_client_ids(&[all]).ok()?.reply().ok()?;
        reply
            .ids
            .iter()
            .find(|id| id.value.first() == Some(&pid))
            .map(|id| id.spec.client)
    }

    fn search(
        conn: &impl Connection,
        window: Window,
        depth: u8,
        is_game: &dyn Fn(Window) -> bool,
    ) -> Option<Window> {
        let children = conn.query_tree(window).ok()?.reply().ok()?.children;
        for child in children {
            if is_game(child) && viewable(conn, child) {
                return Some(child);
            }
            if depth > 1
                && let Some(found) = search(conn, child, depth - 1, is_game)
            {
                return Some(found);
            }
        }
        None
    }

    fn viewable(conn: &impl Connection, window: Window) -> bool {
        conn.get_window_attributes(window)
            .ok()
            .and_then(|c| c.reply().ok())
            .is_some_and(|a| a.map_state == MapState::VIEWABLE)
    }
}

#[cfg(test)]
mod tests {
    use super::{WS_CAPTION, apply_windows_actions, should_maximize};
    use std::cell::RefCell;

    /// LWJGL 2's styles: a decorated resizable window (title bar, system menu, sizing frame,
    /// minimize box), and its undecorated one (popup, visible, clip children and siblings).
    const LWJGL_DECORATED: u32 = WS_CAPTION | 0x0008_0000 | 0x0004_0000 | 0x0002_0000;
    const LWJGL_BORDERLESS: u32 = 0x8000_0000 | 0x1000_0000 | 0x0600_0000;

    #[test]
    fn windows_maximizes_a_titled_window() {
        assert!(should_maximize(true, LWJGL_DECORATED));
        assert!(!should_maximize(false, LWJGL_DECORATED));
    }

    #[test]
    fn windows_leaves_a_borderless_window_at_full_screen() {
        assert!(!should_maximize(true, LWJGL_BORDERLESS));
        // A sizing frame alone (no title bar) is not a titled window either.
        assert!(!should_maximize(true, LWJGL_BORDERLESS | 0x0004_0000));
    }

    #[test]
    fn windows_focuses_without_maximize() {
        let actions = RefCell::new(Vec::new());
        apply_windows_actions(
            false,
            || actions.borrow_mut().push("maximize"),
            || actions.borrow_mut().push("focus"),
        );
        assert_eq!(actions.into_inner(), ["focus"]);
    }

    #[test]
    fn windows_maximizes_then_focuses_the_same_window() {
        let actions = RefCell::new(Vec::new());
        apply_windows_actions(
            true,
            || actions.borrow_mut().push("maximize"),
            || actions.borrow_mut().push("focus"),
        );
        assert_eq!(actions.into_inner(), ["maximize", "focus"]);
    }
}
