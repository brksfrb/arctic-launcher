//! Custom polished top bar (Windows) with native drag, double-click maximize,
//! border resize handles, subtle Discord pill, and Windows 11 rounded corners.

use eframe::egui::{
    self, Color32, CornerRadius, CursorIcon, FontId, Pos2, Rect, ResizeDirection, Sense, Stroke,
    ViewportCommand, pos2, vec2,
};
use raw_window_handle::HasWindowHandle;

use crate::art::icons::{self, Icon};
use crate::art::lerp_color;
use crate::t;
use crate::theme::Palette;
use crate::ui::about::DISCORD;

pub const HEIGHT: f32 = 36.0;
const CONTROL_W: f32 = 42.0;
const RESIZE_MARGIN: f32 = 5.0;

#[cfg(windows)]
fn hwnd_of(window: &impl HasWindowHandle) -> Option<windows_sys::Win32::Foundation::HWND> {
    use raw_window_handle::RawWindowHandle;
    let Ok(handle) = window.window_handle() else {
        return None;
    };
    let RawWindowHandle::Win32(win32) = handle.as_raw() else {
        return None;
    };
    Some(win32.hwnd.get() as windows_sys::Win32::Foundation::HWND)
}

/// Make the Windows window truly captionless. Call once, right after the window exists.
///
/// With `with_decorations(false)` winit still creates the window with `WS_CAPTION`
/// (winit `window_state.rs` `to_window_styles`) and only hides the caption by answering
/// `WM_NCCALCSIZE(TRUE)` with "client = whole window". The style still says "this window
/// has a ~31 px caption", and `WM_NCCALCSIZE(FALSE)` queries are passed to DefWindowProc,
/// which answers with the caption inset. Some WGL drivers (seen on Intel iGPUs) place the
/// OpenGL image by that caption: the frame lands one caption height too low (black strip
/// on top, bottom cut off) while mouse input stays relative to the real client area,
/// so every click hits one caption height above what is drawn.
///
/// The subclass keeps `WS_CAPTION` out of the style for good (winit rewrites the style
/// on every maximize/minimize/visibility change), answers `WM_NCCALCSIZE(FALSE)` the same
/// way winit answers `TRUE`, and limits maximize to the monitor work area (Windows
/// maximizes captionless windows over the taskbar). `WS_THICKFRAME` and the min/max boxes
/// stay, so resizing, Snap, the DWM shadow and Windows 11 rounded corners keep working.
#[cfg(windows)]
static FRAMELESS_GUARD: std::sync::OnceLock<std::path::PathBuf> = std::sync::OnceLock::new();
#[cfg(windows)]
static FRAMELESS_FRAMES: std::sync::atomic::AtomicU32 = std::sync::atomic::AtomicU32::new(0);

#[cfg(windows)]
fn should_install_frameless(cc: &eframe::CreationContext<'_>) -> bool {
    if std::env::var_os("ARCTIC_NATIVE_FRAME").is_some() {
        log::info!("frameless subclass disabled by ARCTIC_NATIVE_FRAME");
        return false;
    }
    if std::env::var_os("ARCTIC_FORCE_FRAMELESS").is_some() {
        return true;
    }
    let Some(gl) = cc.gl.as_ref() else {
        return false;
    };
    use eframe::glow::HasContext;
    // SAFETY: plain GL string queries on the live context eframe created.
    let (vendor, renderer) = unsafe {
        (
            gl.get_parameter_string(eframe::glow::VENDOR).to_ascii_lowercase(),
            gl.get_parameter_string(eframe::glow::RENDERER).to_ascii_lowercase(),
        )
    };
    // Only native Intel WGL drivers exhibit the caption/border offset bug; skip NVIDIA, AMD,
    // and Mesa/GLOn12 (D3D12) translation layers where stripping WS_CAPTION can crash swapchain init.
    let is_intel = vendor.contains("intel") || renderer.contains("intel");
    let is_compat_layer = renderer.contains("d3d12")
        || renderer.contains("llvmpipe")
        || renderer.contains("mesa")
        || vendor.contains("microsoft");
    is_intel && !is_compat_layer
}

#[cfg(windows)]
pub fn install_frameless(cc: &eframe::CreationContext<'_>, data_root: &std::path::Path) {
    use windows_sys::Win32::UI::Shell::SetWindowSubclass;
    use windows_sys::Win32::UI::WindowsAndMessaging::{
        GWL_STYLE, GetWindowLongPtrW, SWP_FRAMECHANGED, SWP_NOACTIVATE, SWP_NOMOVE,
        SWP_NOOWNERZORDER, SWP_NOSIZE, SWP_NOZORDER, SetWindowLongPtrW, SetWindowPos, WS_BORDER,
        WS_CAPTION, WS_THICKFRAME,
    };

    if !should_install_frameless(cc) {
        return;
    }
    let guard = data_root.join(".frameless-guard");
    if guard.exists() {
        log::warn!(
            "previous startup crashed while frameless subclass was active; skipping frameless"
        );
        return;
    }
    let Some(hwnd) = hwnd_of(cc) else {
        return;
    };
    let _ = std::fs::write(&guard, b"1");
    let _ = FRAMELESS_GUARD.set(guard);
    // SAFETY: `hwnd` is the live top-level window owned by eframe, and this runs on the
    // thread that created it (eframe's app creator), as SetWindowSubclass requires.
    unsafe {
        if SetWindowSubclass(hwnd, Some(frameless_proc), FRAMELESS_SUBCLASS_ID, 0) == 0 {
            log::warn!("SetWindowSubclass failed; native caption may show on some GPUs"); // i18n-ignore: log
            return;
        }
        let frame_bits = (WS_CAPTION | WS_THICKFRAME | WS_BORDER) as isize;
        let style = GetWindowLongPtrW(hwnd, GWL_STYLE);
        if style & frame_bits != 0 {
            // From here on WM_STYLECHANGING keeps all non-client frame bits out of every
            // winit style update so WGL drivers compute a 0px frame inset on all edges.
            SetWindowLongPtrW(hwnd, GWL_STYLE, style & !frame_bits);
        }
        // Recompute the frame (WM_NCCALCSIZE) with the new style.
        SetWindowPos(
            hwnd,
            core::ptr::null_mut(),
            0,
            0,
            0,
            0,
            SWP_NOMOVE
                | SWP_NOSIZE
                | SWP_NOZORDER
                | SWP_NOOWNERZORDER
                | SWP_NOACTIVATE
                | SWP_FRAMECHANGED,
        );
    }
}

#[cfg(not(windows))]
pub fn install_frameless(_cc: &eframe::CreationContext<'_>, _data_root: &std::path::Path) {}

/// Clear the startup crash-guard marker once 60 frames have rendered cleanly.
#[cfg(windows)]
pub fn tick_frameless_guard() {
    use std::sync::atomic::Ordering;
    let Some(guard) = FRAMELESS_GUARD.get() else {
        return;
    };
    let n = FRAMELESS_FRAMES.fetch_add(1, Ordering::Relaxed);
    if n == 60 {
        let _ = std::fs::remove_file(guard);
    }
}

#[cfg(not(windows))]
pub fn tick_frameless_guard() {}

#[cfg(windows)]
const FRAMELESS_SUBCLASS_ID: usize = 0x4152_4354; // "ARCT"

#[cfg(windows)]
unsafe extern "system" fn frameless_proc(
    hwnd: windows_sys::Win32::Foundation::HWND,
    msg: u32,
    wparam: windows_sys::Win32::Foundation::WPARAM,
    lparam: windows_sys::Win32::Foundation::LPARAM,
    _id: usize,
    _data: usize,
) -> windows_sys::Win32::Foundation::LRESULT {
    use windows_sys::Win32::Graphics::Gdi::{
        GetMonitorInfoW, MONITOR_DEFAULTTONEAREST, MONITORINFO, MonitorFromWindow,
    };
    use windows_sys::Win32::UI::Shell::{DefSubclassProc, RemoveWindowSubclass};
    use windows_sys::Win32::UI::WindowsAndMessaging::{
        GWL_STYLE, MINMAXINFO, STYLESTRUCT, WM_GETMINMAXINFO, WM_NCCALCSIZE, WM_NCDESTROY,
        WM_STYLECHANGING, WS_BORDER, WS_CAPTION, WS_THICKFRAME,
    };

    // SAFETY (whole body): Windows passes valid pointers for these messages' lparam.
    match msg {
        WM_STYLECHANGING if wparam as i32 == GWL_STYLE => {
            let style = unsafe { &mut *(lparam as *mut STYLESTRUCT) };
            style.styleNew &= !(WS_CAPTION | WS_THICKFRAME | WS_BORDER);
        }
        // winit answers the TRUE form itself; make the FALSE form agree ("client = window")
        // instead of letting DefWindowProc subtract a frame.
        WM_NCCALCSIZE if wparam == 0 => return 0,
        WM_GETMINMAXINFO => {
            // Let winit fill the min/max track sizes first.
            let result = unsafe { DefSubclassProc(hwnd, msg, wparam, lparam) };
            let info = unsafe { &mut *(lparam as *mut MINMAXINFO) };
            let monitor = unsafe { MonitorFromWindow(hwnd, MONITOR_DEFAULTTONEAREST) };
            let mut mi = MONITORINFO {
                cbSize: size_of::<MONITORINFO>() as u32,
                ..unsafe { core::mem::zeroed() }
            };
            if unsafe { GetMonitorInfoW(monitor, &mut mi) } != 0 {
                let (work, mon) = (mi.rcWork, mi.rcMonitor);
                info.ptMaxPosition.x = work.left - mon.left;
                info.ptMaxPosition.y = work.top - mon.top;
                info.ptMaxSize.x = work.right - work.left;
                info.ptMaxSize.y = work.bottom - work.top;
            }
            return result;
        }
        WM_NCDESTROY => unsafe {
            RemoveWindowSubclass(hwnd, Some(frameless_proc), FRAMELESS_SUBCLASS_ID);
        },
        _ => {}
    }
    unsafe { DefSubclassProc(hwnd, msg, wparam, lparam) }
}

#[cfg(windows)]
pub fn apply(window: &impl HasWindowHandle, p: &Palette) {
    use windows_sys::Win32::Graphics::Dwm::{
        DWMWA_BORDER_COLOR, DWMWA_USE_IMMERSIVE_DARK_MODE, DWMWA_WINDOW_CORNER_PREFERENCE,
        DWMWCP_DONOTROUND, DWMWCP_ROUND, DwmSetWindowAttribute,
    };
    use windows_sys::Win32::UI::WindowsAndMessaging::IsZoomed;

    let Some(hwnd) = hwnd_of(window) else {
        return;
    };
    let colorref = |c: Color32| u32::from(c.r()) | u32::from(c.g()) << 8 | u32::from(c.b()) << 16;
    let dark = i32::from(p.dark);
    // SAFETY: `hwnd` is the live top-level window owned by eframe.
    let zoomed = unsafe { IsZoomed(hwnd) } != 0;
    let corner = if zoomed {
        DWMWCP_DONOTROUND as i32
    } else {
        DWMWCP_ROUND as i32
    };
    let set = |attribute: i32, value: *const core::ffi::c_void, size: usize| {
        // SAFETY: `hwnd` is the live top-level window owned by eframe, and
        // `value` points at a correctly sized, initialized attribute value.
        let hr = unsafe { DwmSetWindowAttribute(hwnd, attribute as u32, value, size as u32) };
        if hr != 0 {
            log::debug!("DwmSetWindowAttribute({attribute}) failed: {hr:#x}");
        }
    };
    // No DWMWA_CAPTION_COLOR / DWMWA_TEXT_COLOR: the window has no native caption
    // (see `install_frameless`), so there is nothing for them to color.
    set(
        DWMWA_USE_IMMERSIVE_DARK_MODE,
        (&dark as *const i32).cast(),
        size_of::<i32>(),
    );
    set(
        DWMWA_WINDOW_CORNER_PREFERENCE,
        (&corner as *const i32).cast(),
        size_of::<i32>(),
    );
    let border = colorref(p.card_stroke);
    set(
        DWMWA_BORDER_COLOR,
        (&border as *const u32).cast(),
        size_of::<u32>(),
    );
}

#[cfg(not(windows))]
pub fn apply(_window: &impl HasWindowHandle, _p: &Palette) {}

/// Keep Windows 11 corner rounding in sync whenever the window transitions
/// between maximized and restored.
#[cfg(windows)]
pub fn sync_maximized(window: &impl HasWindowHandle, maximized: bool) {
    use std::sync::atomic::{AtomicI8, Ordering};
    use windows_sys::Win32::Graphics::Dwm::{
        DWMWA_WINDOW_CORNER_PREFERENCE, DWMWCP_DONOTROUND, DWMWCP_ROUND, DwmSetWindowAttribute,
    };

    static LAST: AtomicI8 = AtomicI8::new(-1);
    let next = i8::from(maximized);
    if LAST.swap(next, Ordering::Relaxed) == next {
        return;
    }
    let Some(hwnd) = hwnd_of(window) else {
        return;
    };
    let corner = if maximized {
        DWMWCP_DONOTROUND as i32
    } else {
        DWMWCP_ROUND as i32
    };
    unsafe {
        DwmSetWindowAttribute(
            hwnd,
            DWMWA_WINDOW_CORNER_PREFERENCE as u32,
            (&corner as *const i32).cast(),
            size_of::<i32>() as u32,
        );
    }
}

#[cfg(not(windows))]
pub fn sync_maximized(_window: &impl HasWindowHandle, _maximized: bool) {}

/// Render the custom top titlebar on Windows (and a slim bar with the Discord pill elsewhere).
pub fn show(ui: &mut egui::Ui, p: &Palette) {
    let ctx = ui.ctx().clone();
    let custom_chrome = cfg!(windows);
    let maximized = ctx.input(|i| i.viewport().maximized.unwrap_or(false));

    let frame = egui::Frame::new()
        .fill(p.nav_fill)
        .inner_margin(egui::Margin::ZERO);

    egui::Panel::top("arctic_titlebar")
        .exact_size(HEIGHT)
        .show_separator_line(false)
        .frame(frame)
        .show(ui, |ui| {
            let rect = ui.max_rect();
            let painter = ui.painter();

            // Subtle bottom hairline.
            painter.hline(
                rect.x_range(),
                rect.bottom() - 0.5,
                Stroke::new(1.0, p.card_stroke),
            );

            // Reserve interactive right-side controls first so drag never steals clicks.
            let controls_w = if custom_chrome { CONTROL_W * 3.0 } else { 0.0 };
            let discord_w = 88.0;
            let discord_right = if custom_chrome {
                rect.right() - controls_w - 10.0
            } else {
                rect.right() - 12.0
            };
            let discord_rect = Rect::from_center_size(
                pos2(discord_right - discord_w * 0.5, rect.center().y),
                vec2(discord_w, 24.0),
            );

            // Drag & double-click maximize area (Windows custom chrome only).
            if custom_chrome {
                let drag_rect = Rect::from_min_max(
                    rect.min,
                    pos2((discord_rect.left() - 8.0).max(rect.left()), rect.bottom()),
                );
                let drag = ui.interact(
                    drag_rect,
                    egui::Id::new("titlebar_drag"),
                    Sense::click_and_drag(),
                );
                if drag.double_clicked() {
                    ctx.send_viewport_cmd(ViewportCommand::Maximized(!maximized));
                } else if drag.drag_started_by(egui::PointerButton::Primary) {
                    ctx.send_viewport_cmd(ViewportCommand::StartDrag);
                }
            }

            // Left: real Arctic Launcher app icon (same raster as the .exe) + app name + version badge.
            let icon_tex = titlebar_icon(&ctx);
            let logo_rect =
                Rect::from_center_size(pos2(rect.left() + 19.0, rect.center().y), vec2(18.0, 18.0));
            painter.image(
                icon_tex.id(),
                logo_rect,
                Rect::from_min_max(pos2(0.0, 0.0), pos2(1.0, 1.0)),
                Color32::WHITE,
            );
            let title_galley = painter.layout_no_wrap(
                arctic_core::APP_NAME.to_owned(),
                FontId::proportional(12.5),
                p.text.gamma_multiply(0.88),
            );
            let title_pos = pos2(
                rect.left() + 34.0,
                rect.center().y - title_galley.size().y * 0.5,
            );
            let title_end = title_pos.x + title_galley.size().x;
            painter.galley(title_pos, title_galley, p.text);

            let ver_text = format!("v{}", arctic_core::APP_VERSION);
            let ver_galley = painter.layout_no_wrap(
                ver_text,
                FontId::proportional(10.5),
                p.muted.gamma_multiply(0.85),
            );
            painter.galley(
                pos2(
                    title_end + 7.0,
                    rect.center().y - ver_galley.size().y * 0.5 + 0.5,
                ),
                ver_galley,
                p.muted,
            );

            // Right: subtle Discord pill button.
            let d_resp = ui
                .interact(
                    discord_rect,
                    egui::Id::new("titlebar_discord"),
                    Sense::click(),
                )
                .on_hover_cursor(CursorIcon::PointingHand)
                .on_hover_text(t!("nav.join_the_discord"));
            let d_hover = ctx.animate_bool(d_resp.id.with("h"), d_resp.hovered());
            let blurple = Color32::from_rgb(0x58, 0x65, 0xF2);
            let pill_fill = lerp_color(
                p.surface.gamma_multiply(0.55),
                blurple.gamma_multiply(0.24),
                d_hover,
            );
            let pill_stroke = lerp_color(
                p.card_stroke.gamma_multiply(0.8),
                blurple.gamma_multiply(0.7),
                d_hover,
            );
            let icon_col = lerp_color(p.muted, blurple, d_hover);
            let text_col = lerp_color(p.muted, p.text, d_hover);
            painter.rect(
                discord_rect,
                CornerRadius::same(12),
                pill_fill,
                Stroke::new(1.0, pill_stroke),
                egui::StrokeKind::Inside,
            );
            let label_galley =
                painter.layout_no_wrap("Discord".to_owned(), FontId::proportional(11.5), text_col);
            let icon_size = 14.0;
            let gap = 5.0;
            let content_w = icon_size + gap + label_galley.size().x;
            let start_x = discord_rect.center().x - content_w * 0.5;
            let icon_rect = Rect::from_center_size(
                pos2(start_x + icon_size * 0.5, discord_rect.center().y),
                vec2(icon_size, icon_size),
            );
            icons::draw(painter, Icon::Discord, icon_rect, icon_col);
            painter.galley(
                pos2(
                    start_x + icon_size + gap,
                    discord_rect.center().y - label_galley.size().y * 0.5,
                ),
                label_galley,
                text_col,
            );
            if d_resp.clicked() {
                ctx.open_url(egui::OpenUrl::new_tab(DISCORD));
            }

            // Windows native-feel window controls: Minimize, Maximize/Restore, Close.
            if custom_chrome {
                let sep_x = rect.right() - controls_w - 2.0;
                painter.vline(
                    sep_x,
                    (rect.top() + 9.0)..=(rect.bottom() - 9.0),
                    Stroke::new(1.0, p.card_stroke),
                );

                let min_rect = Rect::from_min_size(
                    pos2(rect.right() - CONTROL_W * 3.0, rect.top()),
                    vec2(CONTROL_W, HEIGHT),
                );
                let max_rect = Rect::from_min_size(
                    pos2(rect.right() - CONTROL_W * 2.0, rect.top()),
                    vec2(CONTROL_W, HEIGHT),
                );
                let close_rect = Rect::from_min_size(
                    pos2(rect.right() - CONTROL_W, rect.top()),
                    vec2(CONTROL_W, HEIGHT),
                );

                if window_button(ui, min_rect, "tb_min", p, false, |painter, c, col| {
                    painter.line_segment(
                        [c + vec2(-5.0, 0.5), c + vec2(5.0, 0.5)],
                        Stroke::new(1.2, col),
                    );
                }) {
                    ctx.send_viewport_cmd(ViewportCommand::Minimized(true));
                }

                if window_button(ui, max_rect, "tb_max", p, false, |painter, c, col| {
                    if maximized {
                        let back = Rect::from_center_size(c + vec2(1.5, -1.5), vec2(8.0, 8.0));
                        let front = Rect::from_center_size(c + vec2(-1.5, 1.5), vec2(8.0, 8.0));
                        painter.rect_stroke(
                            back,
                            CornerRadius::same(1),
                            Stroke::new(1.1, col),
                            egui::StrokeKind::Inside,
                        );
                        painter.rect_filled(front, CornerRadius::same(1), p.nav_fill);
                        painter.rect_stroke(
                            front,
                            CornerRadius::same(1),
                            Stroke::new(1.1, col),
                            egui::StrokeKind::Inside,
                        );
                    } else {
                        painter.rect_stroke(
                            Rect::from_center_size(c, vec2(9.0, 9.0)),
                            CornerRadius::same(1),
                            Stroke::new(1.1, col),
                            egui::StrokeKind::Inside,
                        );
                    }
                }) {
                    ctx.send_viewport_cmd(ViewportCommand::Maximized(!maximized));
                }

                if window_button(ui, close_rect, "tb_close", p, true, |painter, c, col| {
                    let s = Stroke::new(1.3, col);
                    painter.line_segment([c + vec2(-4.5, -4.5), c + vec2(4.5, 4.5)], s);
                    painter.line_segment([c + vec2(4.5, -4.5), c + vec2(-4.5, 4.5)], s);
                }) {
                    ctx.send_viewport_cmd(ViewportCommand::Close);
                }
            }
        });

    if custom_chrome && !maximized {
        // Keep the top-right titlebar buttons (Discord, Minimize, Maximize, Close)
        // completely free of the top border resize hit-box so clicks near y = 0
        // are never stolen by BeginResize.
        let controls_left = ctx.content_rect().right() - (CONTROL_W * 3.0 + 10.0 + 88.0 + 4.0);
        handle_border_resize(&ctx, controls_left);
    }
}

fn window_button(
    ui: &mut egui::Ui,
    rect: Rect,
    id: &str,
    p: &Palette,
    danger: bool,
    draw_glyph: impl FnOnce(&egui::Painter, Pos2, Color32),
) -> bool {
    let resp = ui.interact(rect, egui::Id::new(id), Sense::click());
    let hover = ui.ctx().animate_bool(resp.id.with("h"), resp.hovered());
    if hover > 0.01 {
        let fill = if danger {
            Color32::from_rgb(0xE8, 0x11, 0x23).gamma_multiply(hover)
        } else {
            p.surface_hover.gamma_multiply(0.85 * hover)
        };
        ui.painter().rect_filled(rect, CornerRadius::ZERO, fill);
    }
    let col = if danger && hover > 0.3 {
        Color32::WHITE
    } else {
        lerp_color(p.muted, p.text, hover)
    };
    draw_glyph(ui.painter(), rect.center(), col);
    resp.clicked()
}

fn titlebar_icon(ctx: &egui::Context) -> egui::TextureHandle {
    let id = egui::Id::new("titlebar_app_icon_tex");
    if let Some(tex) = ctx.data(|d| d.get_temp::<egui::TextureHandle>(id)) {
        return tex;
    }
    const SIZE: u32 = 48;
    let rgba = crate::icon_raster::app_icon_rgba(SIZE);
    let img = egui::ColorImage::from_rgba_unmultiplied([SIZE as usize, SIZE as usize], &rgba);
    let tex = ctx.load_texture("titlebar_app_icon", img, egui::TextureOptions::LINEAR);
    ctx.data_mut(|d| d.insert_temp(id, tex.clone()));
    tex
}

/// Native borderless resize handles along the outer rim on Windows.
fn handle_border_resize(ctx: &egui::Context, controls_left: f32) {
    if ctx.egui_is_using_pointer() {
        return;
    }
    let screen = ctx.content_rect();
    let Some(pos) = ctx.input(|i| i.pointer.hover_pos()) else {
        return;
    };
    let over_titlebar_controls = pos.y - screen.top() <= HEIGHT && pos.x >= controls_left;
    let left = pos.x - screen.left() <= RESIZE_MARGIN;
    let right = !over_titlebar_controls && screen.right() - pos.x <= RESIZE_MARGIN;
    let top = !over_titlebar_controls && pos.y - screen.top() <= RESIZE_MARGIN;
    let bottom = screen.bottom() - pos.y <= RESIZE_MARGIN;

    let dir = match (left, right, top, bottom) {
        (true, _, true, _) => Some((ResizeDirection::NorthWest, CursorIcon::ResizeNwSe)),
        (_, true, true, _) => Some((ResizeDirection::NorthEast, CursorIcon::ResizeNeSw)),
        (true, _, _, true) => Some((ResizeDirection::SouthWest, CursorIcon::ResizeNeSw)),
        (_, true, _, true) => Some((ResizeDirection::SouthEast, CursorIcon::ResizeNwSe)),
        (true, _, _, _) => Some((ResizeDirection::West, CursorIcon::ResizeHorizontal)),
        (_, true, _, _) => Some((ResizeDirection::East, CursorIcon::ResizeHorizontal)),
        (_, _, true, _) => Some((ResizeDirection::North, CursorIcon::ResizeVertical)),
        (_, _, _, true) => Some((ResizeDirection::South, CursorIcon::ResizeVertical)),
        _ => None,
    };

    if let Some((resize_dir, cursor)) = dir {
        ctx.set_cursor_icon(cursor);
        if ctx.input(|i| i.pointer.primary_pressed()) {
            ctx.send_viewport_cmd(ViewportCommand::BeginResize(resize_dir));
        }
    }
}
