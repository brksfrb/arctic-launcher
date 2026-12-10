//! The launcher's own log on Android: arctic-core's `log` messages (downloads, sign-in,
//! launch preparation) go to `logs/launcher.log`, where the Logs tab reads them. The desktop
//! app has its own (arctic-app's logbook, tied to its UI).

use std::fs::File;
use std::io::Write;
use std::path::PathBuf;
use std::sync::Mutex;

use arctic_core::storage::DataDirs;

/// A log from earlier runs is kept up to this size, then started over.
const MAX_KEPT_BYTES: u64 = 512 * 1024;

struct FileLogger {
    file: Mutex<Option<File>>,
}

static LOGGER: FileLogger = FileLogger {
    file: Mutex::new(None),
};

pub fn path(dirs: &DataDirs) -> PathBuf {
    dirs.launcher_logs().join("launcher.log")
}

/// Starts logging to the launcher log. Safe to call again (a second `Core.init`).
pub fn init(dirs: &DataDirs) -> Result<(), String> {
    let path = path(dirs);
    if let Some(dir) = path.parent() {
        std::fs::create_dir_all(dir).map_err(|e| format!("{}: {e}", dir.display()))?;
    }
    let keep = std::fs::metadata(&path).is_ok_and(|m| m.len() < MAX_KEPT_BYTES);
    let file = std::fs::OpenOptions::new()
        .create(true)
        .append(keep)
        .write(true)
        .truncate(!keep)
        .open(&path)
        .map_err(|e| format!("{}: {e}", path.display()))?;
    *LOGGER.file.lock().unwrap() = Some(file);
    // Already set on a second call: the logger is the same static.
    let _ = log::set_logger(&LOGGER);
    log::set_max_level(log::LevelFilter::Info);
    log::info!("Arctic Launcher {} (Android)", env!("CARGO_PKG_VERSION"));
    Ok(())
}

/// `HH:MM:SS` in UTC: the log is for bug reports, and the device's zone isn't known here.
fn clock() -> String {
    let secs = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map_or(0, |d| d.as_secs());
    format!(
        "{:02}:{:02}:{:02}",
        secs / 3600 % 24,
        secs / 60 % 60,
        secs % 60
    )
}

impl log::Log for FileLogger {
    fn enabled(&self, metadata: &log::Metadata) -> bool {
        metadata.level() <= log::Level::Info
    }

    fn log(&self, record: &log::Record) {
        if !self.enabled(record.metadata()) {
            return;
        }
        if let Some(file) = self.file.lock().unwrap().as_mut() {
            let _ = writeln!(
                file,
                "[{}] [{}/{}]: {}",
                clock(),
                record.target(),
                record.level(),
                record.args()
            );
        }
    }

    fn flush(&self) {
        if let Some(file) = self.file.lock().unwrap().as_mut() {
            let _ = file.flush();
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn messages_reach_the_launcher_log_and_an_oversized_log_starts_over() {
        let tmp = tempfile::tempdir().unwrap();
        let dirs = DataDirs::new(tmp.path());
        init(&dirs).unwrap();
        log::warn!("could not reach Mojang");
        log::debug!("not kept");
        let text = std::fs::read_to_string(path(&dirs)).unwrap();
        assert!(text.contains("(Android)"));
        assert!(text.contains("/WARN]: could not reach Mojang"));
        assert!(!text.contains("not kept"));

        std::fs::write(path(&dirs), vec![b'x'; MAX_KEPT_BYTES as usize + 1]).unwrap();
        init(&dirs).unwrap();
        let text = std::fs::read_to_string(path(&dirs)).unwrap();
        assert!(text.len() < 1000, "the old log was dropped");
    }
}
