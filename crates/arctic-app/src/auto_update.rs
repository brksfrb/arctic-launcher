//! Updates that install themselves (Settings → "Install updates automatically", on by default).
//!
//! At start the app's own check finds an update and installs it right away (see
//! `ArcticApp::on_update_checked`). A launcher left open is checked again every few hours by a
//! thread of its own: the window may be hidden in the tray, where the app runs no frames, so this
//! thread downloads and swaps in the new version itself. Once installed, a launcher waiting hidden
//! with no game running restarts into it (staying hidden); otherwise it switches over the next
//! time it's opened, or with the banner's "Restart now".

use std::sync::atomic::{AtomicBool, AtomicU8, Ordering};
use std::time::Duration;

use arctic_core::auth::AccountStore;
use arctic_core::storage::DataDirs;
use arctic_core::update::{self, UpdateChannel};

use crate::tasks::{Event, Tasks};

/// How often a launcher left open looks for a new version.
const RECHECK: Duration = Duration::from_secs(6 * 60 * 60);

/// Mirrors of the app's state for the update thread (the app refreshes them every frame).
static AUTO_INSTALL: AtomicBool = AtomicBool::new(true);
/// The update channel (0 stable, 1 beta, 2 internal).
static CHANNEL: AtomicU8 = AtomicU8::new(0);
/// A game (or a launch getting ready) is running: no restarting under it.
static BUSY: AtomicBool = AtomicBool::new(false);
/// A newer version is already swapped in; only a restart is left.
static INSTALLED: AtomicBool = AtomicBool::new(false);
/// The player lets a launcher in the tray restart itself into an installed update.
static RESTART_HIDDEN: AtomicBool = AtomicBool::new(false);

/// Every frame: what the update thread needs to know.
pub fn sync(auto_install: bool, restart_hidden: bool, channel: UpdateChannel, busy: bool) {
    AUTO_INSTALL.store(auto_install, Ordering::Relaxed);
    RESTART_HIDDEN.store(restart_hidden, Ordering::Relaxed);
    let channel = match channel {
        UpdateChannel::Stable => 0,
        UpdateChannel::Beta => 1,
        UpdateChannel::Internal => 2,
    };
    CHANNEL.store(channel, Ordering::Relaxed);
    BUSY.store(busy, Ordering::Relaxed);
}

/// The new version is in place (by the app or the thread).
pub fn mark_installed() {
    INSTALLED.store(true, Ordering::Relaxed);
}

/// Restart into the new version now, if nobody would notice: hidden in the tray, nothing running,
/// and the player allows it (or the update is required, `force`). Otherwise the new version is
/// used the next time the launcher is opened, or from the banner's "Restart now".
/// Returns whether the restart was started (the old launcher then closes).
pub fn restart_if_unnoticed(force: bool) -> bool {
    if !crate::window::hidden()
        || BUSY.load(Ordering::Relaxed)
        || !(force || RESTART_HIDDEN.load(Ordering::Relaxed))
    {
        return false;
    }
    match update::restart_with(&["--hidden"]) {
        Ok(()) => {
            log::info!("restarting into the installed update (hidden)");
            crate::tray::set_quitting();
            crate::window::close();
            true
        }
        Err(e) => {
            log::warn!("couldn't restart into the update: {e}");
            false
        }
    }
}

/// Start the periodic check.
pub fn spawn(dirs: DataDirs, tasks: Tasks) {
    if update::managed_by_flatpak() {
        return;
    }
    let spawned = std::thread::Builder::new()
        .name("auto-update".into())
        .spawn(move || {
            loop {
                std::thread::sleep(RECHECK);
                if AUTO_INSTALL.load(Ordering::Relaxed) && !INSTALLED.load(Ordering::Relaxed) {
                    check_and_install(&dirs, &tasks);
                }
                if INSTALLED.load(Ordering::Relaxed) && restart_if_unnoticed(false) {
                    return;
                }
            }
        });
    if let Err(e) = spawned {
        log::warn!("auto-update thread: {e}");
    }
}

fn check_and_install(dirs: &DataDirs, tasks: &Tasks) {
    let channel = match CHANNEL.load(Ordering::Relaxed) {
        1 => UpdateChannel::Beta,
        2 => UpdateChannel::Internal,
        _ => UpdateChannel::Stable,
    };
    // The internal channel asks as the active account (as saved; the app keeps it current).
    let account = (channel == UpdateChannel::Internal)
        .then(|| AccountStore::load(dirs).ok()?.active().cloned())
        .flatten();
    let info = match tasks.update_check(channel, account) {
        Ok(Some(info)) => info,
        Ok(None) => return,
        Err(e) => {
            log::warn!("update check failed: {e}");
            return;
        }
    };
    log::info!("installing update {} in the background", info.version);
    match update::download_and_apply(dirs, &info, &|_| {}) {
        Ok(()) => {
            mark_installed();
            tasks.send(Event::UpdateApplied(info.required));
        }
        Err(e) => log::warn!("background update to {} failed: {e}", info.version),
    }
}
