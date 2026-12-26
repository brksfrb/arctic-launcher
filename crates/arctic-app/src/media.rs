//! Reads the active OS media session (Windows SMTC, Linux playerctl/MPRIS) for the in-game Now Playing HUD.

use serde_json::{Value, json};
use std::sync::{Mutex, OnceLock};

#[derive(Clone, Default)]
struct ArtCache {
    #[allow(dead_code)]
    hash: String,
    png_b64: String,
}

static ART_CACHE: OnceLock<Mutex<ArtCache>> = OnceLock::new();

fn art_cache() -> &'static Mutex<ArtCache> {
    ART_CACHE.get_or_init(|| Mutex::new(ArtCache::default()))
}

pub fn art_base64() -> Option<String> {
    let g = art_cache().lock().ok()?;
    if g.png_b64.is_empty() {
        None
    } else {
        Some(g.png_b64.clone())
    }
}

pub fn query(spotify_only: bool) -> Value {
    #[cfg(windows)]
    {
        query_windows(spotify_only)
    }
    #[cfg(target_os = "linux")]
    {
        query_linux(spotify_only)
    }
    #[cfg(not(any(windows, target_os = "linux")))]
    {
        let _ = spotify_only;
        json!({ "active": false })
    }
}

pub fn control(action: &str, spotify_only: bool) -> bool {
    #[cfg(windows)]
    {
        control_windows(action, spotify_only)
    }
    #[cfg(target_os = "linux")]
    {
        control_linux(action, spotify_only)
    }
    #[cfg(not(any(windows, target_os = "linux")))]
    {
        let _ = (action, spotify_only);
        false
    }
}

#[cfg(windows)]
fn query_windows(spotify_only: bool) -> Value {
    use sha2::{Digest, Sha256};
    use windows::Media::Control::{
        GlobalSystemMediaTransportControlsSession,
        GlobalSystemMediaTransportControlsSessionManager,
        GlobalSystemMediaTransportControlsSessionPlaybackStatus,
    };
    use windows::Storage::Streams::DataReader;
    use windows::Win32::System::Com::{COINIT_MULTITHREADED, CoInitializeEx};

    // WinRT SMTC calls on HTTP bridge worker threads require COM initialization.
    let _ = unsafe { CoInitializeEx(None, COINIT_MULTITHREADED) };

    let manager = match GlobalSystemMediaTransportControlsSessionManager::RequestAsync()
        .and_then(|op| op.join())
    {
        Ok(m) => m,
        Err(_) => return json!({ "active": false }),
    };

    let pick_session = || -> Option<GlobalSystemMediaTransportControlsSession> {
        let mut fallback: Option<GlobalSystemMediaTransportControlsSession> = None;
        if let Ok(sessions) = manager.GetSessions() {
            let count = sessions.Size().unwrap_or(0);
            for i in 0..count {
                let Ok(s) = sessions.GetAt(i) else { continue };
                let app_id = s
                    .SourceAppUserModelId()
                    .map(|h| h.to_string().to_lowercase())
                    .unwrap_or_default();
                let is_spotify = app_id.contains("spotify");
                if spotify_only && !is_spotify {
                    continue;
                }
                let playing = s
                    .GetPlaybackInfo()
                    .and_then(|p| p.PlaybackStatus())
                    .map(|st| {
                        st == GlobalSystemMediaTransportControlsSessionPlaybackStatus::Playing
                    })
                    .unwrap_or(false);
                if playing && is_spotify {
                    return Some(s);
                }
                if playing && fallback.is_none() {
                    fallback = Some(s);
                } else if fallback.is_none() && spotify_only {
                    fallback = Some(s);
                }
            }
        }
        if fallback.is_some() {
            return fallback;
        }
        if spotify_only {
            return None;
        }
        manager.GetCurrentSession().ok()
    };

    let Some(session) = pick_session() else {
        return json!({ "active": false });
    };

    let props = match session
        .TryGetMediaPropertiesAsync()
        .and_then(|op| op.join())
    {
        Ok(p) => p,
        Err(_) => return json!({ "active": false }),
    };

    let title = props.Title().map(|h| h.to_string()).unwrap_or_default();
    let artist = props.Artist().map(|h| h.to_string()).unwrap_or_default();
    if title.trim().is_empty() {
        return json!({ "active": false });
    }

    let app = session
        .SourceAppUserModelId()
        .map(|h| h.to_string())
        .unwrap_or_default();

    let playing = session
        .GetPlaybackInfo()
        .and_then(|p| p.PlaybackStatus())
        .map(|st| st == GlobalSystemMediaTransportControlsSessionPlaybackStatus::Playing)
        .unwrap_or(false);

    let now_ft_100ns = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| {
            ((d.as_secs() as i64) + 11_644_473_600) * 10_000_000 + (d.subsec_nanos() as i64) / 100
        })
        .unwrap_or(0);

    let (position_ms, duration_ms) = session
        .GetTimelineProperties()
        .map(|tl| {
            let pos = tl
                .Position()
                .map(|d| (d.Duration / 10_000).max(0))
                .unwrap_or(0);
            let end = tl
                .EndTime()
                .map(|d| (d.Duration / 10_000).max(0))
                .unwrap_or(0);
            let start = tl
                .StartTime()
                .map(|d| (d.Duration / 10_000).max(0))
                .unwrap_or(0);
            let dur = (end - start).max(0);
            // SMTC Position() is a checkpoint recorded at LastUpdatedTime(); extrapolate while playing.
            let extra_ms = if playing {
                tl.LastUpdatedTime()
                    .ok()
                    .map(|dt| dt.UniversalTime)
                    .filter(|&u| u > 0 && now_ft_100ns > u)
                    .map(|u| ((now_ft_100ns - u) / 10_000).min(24 * 60 * 60 * 1000))
                    .unwrap_or(0)
            } else {
                0
            };
            let raw_cur = (pos - start).max(0) + extra_ms;
            let cur = if dur > 0 {
                raw_cur.clamp(0, dur)
            } else {
                raw_cur
            };
            (cur, dur)
        })
        .unwrap_or((0, 0));

    // Track key to avoid re-reading & re-encoding the same album art every poll
    let track_key = format!("{}|{}", title, artist);
    let mut art_hash = String::new();
    let already_cached = art_cache()
        .lock()
        .ok()
        .map(|g| g.hash == track_key && !g.png_b64.is_empty())
        .unwrap_or(false);

    if already_cached {
        let mut h = Sha256::new();
        h.update(track_key.as_bytes());
        art_hash = hex8(&h.finalize());
    } else if let Ok(thumb_ref) = props.Thumbnail() {
        if let Ok(stream) = thumb_ref.OpenReadAsync().and_then(|op| op.join()) {
            let size = stream.Size().unwrap_or(0);
            if size > 0 && size <= 8 * 1024 * 1024 {
                if let Ok(reader) = DataReader::CreateDataReader(&stream) {
                    if let Ok(loaded) = reader.LoadAsync(size as u32).and_then(|op| op.join()) {
                        let mut raw = vec![0u8; loaded as usize];
                        if reader.ReadBytes(&mut raw).is_ok() {
                            if let Ok(img) = image::load_from_memory(&raw) {
                                let resized = img.resize_to_fill(
                                    64,
                                    64,
                                    image::imageops::FilterType::Triangle,
                                );
                                let mut png_out = std::io::Cursor::new(Vec::new());
                                if resized
                                    .write_to(&mut png_out, image::ImageFormat::Png)
                                    .is_ok()
                                {
                                    let b64 = b64_encode(&png_out.into_inner());
                                    if let Ok(mut g) = art_cache().lock() {
                                        g.hash = track_key.clone();
                                        g.png_b64 = b64;
                                    }
                                    let mut h = Sha256::new();
                                    h.update(track_key.as_bytes());
                                    art_hash = hex8(&h.finalize());
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    json!({
        "active": true,
        "playing": playing,
        "title": title,
        "artist": artist,
        "app": app,
        "position_ms": position_ms,
        "duration_ms": duration_ms,
        "art_hash": art_hash,
    })
}

#[cfg(target_os = "linux")]
fn query_linux(spotify_only: bool) -> Value {
    use std::process::Command;
    let mut cmd = Command::new("playerctl");
    if spotify_only {
        cmd.arg("--player=spotify");
    }
    cmd.args([
        "metadata",
        "--format",
        "{{status}}\t{{title}}\t{{artist}}\t{{position}}\t{{mpris:length}}",
    ]);
    let Ok(out) = cmd.output() else {
        return json!({ "active": false });
    };
    if !out.status.success() {
        return json!({ "active": false });
    }
    let text = String::from_utf8_lossy(&out.stdout);
    let parts: Vec<&str> = text.trim().split('\t').collect();
    if parts.len() < 3 || parts[1].trim().is_empty() {
        return json!({ "active": false });
    }
    let playing = parts[0].eq_ignore_ascii_case("Playing");
    let pos_ms = parts
        .get(3)
        .and_then(|s| s.parse::<i64>().ok())
        .unwrap_or(0)
        / 1000;
    let dur_ms = parts
        .get(4)
        .and_then(|s| s.parse::<i64>().ok())
        .unwrap_or(0)
        / 1000;
    json!({
        "active": true,
        "playing": playing,
        "title": parts[1],
        "artist": parts[2],
        "app": if spotify_only { "spotify" } else { "mpris" },
        "position_ms": pos_ms.max(0),
        "duration_ms": dur_ms.max(0),
        "art_hash": "",
    })
}

#[cfg(windows)]
fn hex8(digest: &[u8]) -> String {
    let mut out = String::with_capacity(16);
    for &b in digest.iter().take(8) {
        use std::fmt::Write as _;
        let _ = write!(&mut out, "{:02x}", b);
    }
    out
}

#[cfg(windows)]
fn b64_encode(input: &[u8]) -> String {
    const TABLE: &[u8; 64] = b"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
    let mut out = String::with_capacity(input.len().div_ceil(3) * 4);
    for chunk in input.chunks(3) {
        let b0 = chunk[0] as u32;
        let b1 = if chunk.len() > 1 { chunk[1] as u32 } else { 0 };
        let b2 = if chunk.len() > 2 { chunk[2] as u32 } else { 0 };
        let n = (b0 << 16) | (b1 << 8) | b2;
        out.push(TABLE[((n >> 18) & 63) as usize] as char);
        out.push(TABLE[((n >> 12) & 63) as usize] as char);
        out.push(if chunk.len() > 1 {
            TABLE[((n >> 6) & 63) as usize] as char
        } else {
            '='
        });
        out.push(if chunk.len() > 2 {
            TABLE[(n & 63) as usize] as char
        } else {
            '='
        });
    }
    out
}

#[cfg(windows)]
fn control_windows(action: &str, spotify_only: bool) -> bool {
    use windows::Media::Control::{
        GlobalSystemMediaTransportControlsSession,
        GlobalSystemMediaTransportControlsSessionManager,
        GlobalSystemMediaTransportControlsSessionPlaybackStatus,
    };
    use windows::Win32::System::Com::{COINIT_MULTITHREADED, CoInitializeEx};

    let _ = unsafe { CoInitializeEx(None, COINIT_MULTITHREADED) };

    let Ok(manager) =
        GlobalSystemMediaTransportControlsSessionManager::RequestAsync().and_then(|op| op.join())
    else {
        return false;
    };

    let pick_session = || -> Option<GlobalSystemMediaTransportControlsSession> {
        let mut fallback: Option<GlobalSystemMediaTransportControlsSession> = None;
        if let Ok(sessions) = manager.GetSessions() {
            let count = sessions.Size().unwrap_or(0);
            for i in 0..count {
                let Ok(s) = sessions.GetAt(i) else { continue };
                let app_id = s
                    .SourceAppUserModelId()
                    .map(|h| h.to_string().to_lowercase())
                    .unwrap_or_default();
                let is_spotify = app_id.contains("spotify");
                if spotify_only && !is_spotify {
                    continue;
                }
                let playing = s
                    .GetPlaybackInfo()
                    .and_then(|p| p.PlaybackStatus())
                    .map(|st| {
                        st == GlobalSystemMediaTransportControlsSessionPlaybackStatus::Playing
                    })
                    .unwrap_or(false);
                if playing && is_spotify {
                    return Some(s);
                }
                if playing && fallback.is_none() {
                    fallback = Some(s);
                } else if fallback.is_none() && spotify_only {
                    fallback = Some(s);
                }
            }
        }
        if fallback.is_some() {
            return fallback;
        }
        if spotify_only {
            return None;
        }
        manager.GetCurrentSession().ok()
    };

    let Some(session) = pick_session() else {
        return false;
    };

    match action {
        "play_pause" => session
            .TryTogglePlayPauseAsync()
            .and_then(|op| op.join())
            .unwrap_or(false),
        "next" => session
            .TrySkipNextAsync()
            .and_then(|op| op.join())
            .unwrap_or(false),
        "prev" => session
            .TrySkipPreviousAsync()
            .and_then(|op| op.join())
            .unwrap_or(false),
        _ => false,
    }
}

#[cfg(target_os = "linux")]
fn control_linux(action: &str, spotify_only: bool) -> bool {
    use std::process::Command;
    let arg = match action {
        "play_pause" => "play-pause",
        "next" => "next",
        "prev" => "previous",
        _ => return false,
    };
    let mut cmd = Command::new("playerctl");
    if spotify_only {
        cmd.arg("--player=spotify");
    }
    cmd.arg(arg);
    cmd.status().map(|s| s.success()).unwrap_or(false)
}
