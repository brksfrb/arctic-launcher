// Release builds are GUI-only on Windows (no console window).
#![cfg_attr(all(windows, not(debug_assertions)), windows_subsystem = "windows")]

mod app;
mod arctic_tasks;
mod art;
mod auto_update;
mod bedrock_tasks;
mod bridge_host;
#[cfg(any(windows, test))]
mod build_signature;
mod content_tasks;
mod desktop_shortcut;
mod devshot;
mod discord;
mod focus;
mod fonts;
mod friend_tasks;
mod gallery_tasks;
mod glass;
mod i18n;
mod icon_raster;
mod logbook;
mod media;
mod memstats;
mod migrate_tasks;
mod mod_tasks;
mod motion;
mod pack_tasks;
mod panorama_gl;
mod runs;
mod server_tasks;
mod session;
mod share_tasks;
mod shot_tasks;
mod single_instance;
mod skin_tasks;
#[cfg(any(all(windows, target_arch = "x86_64"), test))]
mod software_gl;
#[cfg(windows)]
mod start_menu;
mod startup;
mod storage_tasks;
mod tasks;
mod theme;
mod theme_fade;
mod titlebar;
mod toasts;
mod tray;
mod tray_host;
mod trim;
mod ui;
mod uninstall;
mod video_encoder;
mod voice;
mod voice_svc;
mod widgets;
mod window;
mod world_tasks;
mod zoom;

use std::sync::Arc;

#[cfg(debug_assertions)]
#[global_allocator]
static ALLOC: memstats::Counting = memstats::Counting;

use arctic_core::profiles::ProfileStore;
use arctic_core::storage::DataDirs;
use eframe::egui;

const MIN_WINDOW: [f32; 2] = [960.0, 620.0];
const DEFAULT_WINDOW: [f32; 2] = [1180.0, 720.0];
const ICON_SIZE: u32 = 64;

// Hybrid-graphics laptops (Optimus / PowerXpress) start the exe on the integrated GPU unless it
// exports these. build.rs adds the linker /EXPORT for them.
#[cfg(windows)]
#[used]
#[unsafe(no_mangle)]
pub static NvOptimusEnablement: u32 = 1;
#[cfg(windows)]
#[used]
#[unsafe(no_mangle)]
pub static AmdPowerXpressRequestHighPerformance: u32 = 1;

fn main() {
    let args: Vec<String> = std::env::args().skip(1).collect();
    if args.first().map(String::as_str) == Some("--video-tool") {
        std::process::exit(video_encoder::run_tool(&args[1..]));
    }
    let dirs = match DataDirs::resolve() {
        Ok(dirs) => dirs,
        Err(e) => {
            eprintln!("{e}");
            std::process::exit(1);
        }
    };
    // The game exporting a replay video (see video_encoder): no window.
    if args.first().map(String::as_str) == Some(video_encoder::SWITCH) {
        std::process::exit(video_encoder::run(&args[1..]));
    }
    // Packaging (the macOS app icon): `--write-icon <out.png> <size>`.
    if args.first().map(String::as_str) == Some("--write-icon") {
        std::process::exit(write_icon(&args[1..]));
    }
    // Already running (maybe hidden in the tray): hand over and exit.
    let forwarded = match single_instance::claim(dirs.root(), &args) {
        single_instance::Claim::Forwarded => return,
        single_instance::Claim::Primary(rx) => rx,
    };
    arctic_core::settings::Settings::migrate_profiles(&dirs);
    // Hidden in the tray (a hidden start, or the launcher handing the tray over): keep only the
    // icon, not a whole window's memory. Another start or the menu brings the launcher back.
    let early_settings = arctic_core::settings::Settings::load(&dirs).ok();
    let tray_setting = early_settings.as_ref().is_none_or(|s| s.tray);
    if tray_host::wanted(&args, tray_setting) {
        i18n::set_language(
            early_settings
                .as_ref()
                .map_or(i18n::SYSTEM, |s| &s.language),
        );
        tray_host::run(&dirs, forwarded);
    }
    logbook::init(dirs.launcher_logs().join("launcher.log"));
    logbook::install_crash_handlers();
    // Ask the system which PC this is now (it takes a moment on Windows), so an Arctic sign-in doesn't wait.
    #[cfg(feature = "offline-accounts")]
    arctic_core::device::warm();
    // Hidden copies of old launchers that a cut-short update left beside this one.
    std::thread::spawn(|| {
        let removed = arctic_core::update::remove_update_leftovers();
        if removed > 0 {
            log::info!("removed {removed} leftover file(s) of an interrupted update");
        }
    });
    // After moving the data folder: the old copy goes once the new one checks out.
    storage_tasks::finish_move_in_background(dirs.root().to_path_buf());
    let startup = startup::StartupOptions::parse(args);
    if let Err(e) = dirs.ensure() {
        log::error!("could not create data folders: {e}");
    }
    // So Windows search finds the launcher (no installer puts it in the Start menu).
    #[cfg(windows)]
    start_menu::ensure(dirs.root());
    let mut profiles = match ProfileStore::load_or_init(&dirs) {
        Ok(p) => p,
        Err(e) => {
            log::error!("profiles unavailable: {e}");
            std::process::exit(1);
        }
    };
    if let Some(query) = &startup.profile {
        match profiles.find(query).map(|p| p.id.clone()) {
            Some(id) => {
                profiles.set_active(&id);
            }
            None => log::warn!("no profile named '{query}'"),
        }
    }

    log::info!(
        "{} {} started {} — data dir {} ({})",
        arctic_core::APP_NAME,
        arctic_core::APP_VERSION,
        logbook::started_at(),
        dirs.root().display(),
        arctic_core::storage::root_source().map_or("unknown", |source| source.kind())
    );

    let icon = egui::IconData {
        rgba: icon_raster::app_icon_rgba(ICON_SIZE),
        width: ICON_SIZE,
        height: ICON_SIZE,
    };
    // Restarted into an update while hidden in the tray: stay there.
    if startup.hidden {
        window::started_hidden();
    }
    let viewport = egui::ViewportBuilder::default()
        .with_visible(!startup.hidden)
        .with_decorations(!cfg!(windows))
        .with_title(arctic_core::APP_NAME)
        .with_app_id("com.arcticlauncher.ArcticLauncher")
        .with_icon(Arc::new(icon))
        .with_inner_size(DEFAULT_WINDOW)
        .with_min_inner_size(MIN_WINDOW);

    // eframe's run-and-return path reuses its thread-local winit event loop. Each
    // app creator borrows the startup state and only takes it once the window is ready.
    let mut app_input = Some((dirs, profiles, startup, forwarded));
    let mut first_error = None;
    #[cfg(all(windows, target_arch = "x86_64"))]
    let mut all_steps_failed = false;
    for step in GRAPHICS_STEPS {
        let (name, depth_buffer, vsync) = step;
        let options = eframe::NativeOptions {
            viewport: viewport.clone(),
            depth_buffer,
            multisampling: 0,
            stencil_buffer: 0,
            glow_options: eframe::egui_glow::GlowConfiguration {
                vsync,
                ..Default::default()
            },
            ..Default::default()
        };
        let result = eframe::run_native(
            arctic_core::APP_NAME,
            options,
            Box::new(|cc| {
                let (dirs, profiles, startup, forwarded) =
                    app_input.take().expect("launcher app already created");
                ui::skins::set_preview_depth(depth_buffer != 0);
                Ok(Box::new(app::ArcticApp::new(
                    cc, dirs, profiles, startup, forwarded,
                )))
            }),
        );
        let Err(error) = result else { return };
        log::warn!("graphics startup ({name}): {error}");
        if app_input.is_none() {
            report_startup_failure(&error.to_string());
            std::process::exit(1);
        }
        let desktop_error = logbook::take_desktop_gl_error();
        first_error.get_or_insert_with(|| {
            startup_error(desktop_error.as_deref(), &error.to_string()).to_owned()
        });
        #[cfg(all(windows, target_arch = "x86_64"))]
        {
            all_steps_failed = Some(&step) == GRAPHICS_STEPS.last();
        }
        if matches!(error, eframe::Error::WinitEventLoop(_)) {
            break;
        }
    }
    if let Some(error) = first_error {
        #[cfg(all(windows, target_arch = "x86_64"))]
        let error = match software_gl::install_and_relaunch(all_steps_failed) {
            Ok(()) => {
                log::logger().flush();
                std::process::exit(0);
            }
            Err(reason) => format!("{error}\nSoftware renderer could not be installed: {reason}"), // i18n-ignore
        };
        report_startup_failure(&error);
        std::process::exit(1);
    }
}

// On Linux (Wayland/NVIDIA especially), compositor presentation already prevents tearing while
// blocking EGL vsync swaps can stall winit ping responses ("is not responding").
#[cfg(target_os = "linux")]
const GRAPHICS_STEPS: [(&str, u8, bool); 2] =
    [("default", 24, false), ("reduced framebuffer", 0, false)]; // i18n-ignore: log label
#[cfg(not(target_os = "linux"))]
const GRAPHICS_STEPS: [(&str, u8, bool); 2] =
    [("default", 24, true), ("reduced framebuffer", 0, false)]; // i18n-ignore: log label

fn startup_error<'a>(desktop_gl: Option<&'a str>, returned: &'a str) -> &'a str {
    desktop_gl.unwrap_or(returned)
}

/// The window or GL context could not be created (typically an old or basic graphics driver).
/// Release builds have no console, so without this the launcher would exit without a trace.
fn report_startup_failure(error: &str) {
    log::error!("could not open the launcher window: {error}");
    log::logger().flush();
    // Runs before the UI (and its translations) exist.
    eprintln!("could not open the launcher window: {error}"); // i18n-ignore
    #[cfg(windows)]
    {
        use windows_sys::Win32::UI::WindowsAndMessaging::{MB_ICONERROR, MB_OK, MessageBoxW};
        let text = format!(
            "The graphics driver could not open the launcher window.\n\n{error}\n\n\
             On laptops with two graphics chips, right-click the exe and choose \
             \"Run with graphics processor\" > NVIDIA (or set it in the NVIDIA Control Panel). \
             Also update the graphics driver."
        );
        let wide = |s: &str| s.encode_utf16().chain(Some(0)).collect::<Vec<u16>>();
        // SAFETY: both buffers are NUL-terminated and outlive the call.
        unsafe {
            MessageBoxW(
                std::ptr::null_mut(),
                wide(&text).as_ptr(),
                wide("Arctic Launcher").as_ptr(),
                MB_OK | MB_ICONERROR,
            );
        }
    }
}

/// Save the app icon as a PNG of `size`×`size` pixels (for packaging).
fn write_icon(args: &[String]) -> i32 {
    let (Some(out), Some(size)) = (
        args.first(),
        args.get(1).and_then(|s| s.parse::<u32>().ok()),
    ) else {
        eprintln!("usage: --write-icon <out.png> <size>");
        return 2;
    };
    let size = size.clamp(16, 2048);
    let Some(image) = image::RgbaImage::from_raw(size, size, icon_raster::app_icon_rgba(size))
    else {
        return 1;
    };
    match image.save(out) {
        Ok(()) => 0,
        Err(e) => {
            eprintln!("{out}: {e}");
            1
        }
    }
}

#[cfg(test)]
mod graphics_tests {
    use super::*;

    #[test]
    fn graphics_steps_relax_framebuffer_requirements() {
        assert_eq!(GRAPHICS_STEPS[0], ("default", 24, true));
        assert_eq!(GRAPHICS_STEPS[1], ("reduced framebuffer", 0, false)); // i18n-ignore: log label
    }

    #[test]
    fn startup_error_prefers_desktop_gl_over_gles() {
        assert_eq!(startup_error(Some("desktop GL"), "GLES"), "desktop GL");
        assert_eq!(startup_error(None, "window creation"), "window creation");
    }
}
