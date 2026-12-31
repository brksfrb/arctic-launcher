//! Clean self-uninstall for Arctic Launcher (in-app Settings button + Windows Apps & Features).

use std::path::{Path, PathBuf};

#[cfg(windows)]
const UNINSTALL_REG_KEY: &str = r"HKCU\Software\Microsoft\Windows\CurrentVersion\Uninstall\ArcticLauncher";
#[cfg(windows)]
const CREATE_NO_WINDOW: u32 = 0x0800_0000;

/// True when running straight out of a Cargo `target/` directory (dev/test builds).
fn is_dev_build(exe: &Path) -> bool {
    exe.components().any(|c| c.as_os_str() == "target")
}

/// Windows: register Arctic Launcher under per-user Apps & Features (`HKCU\...\Uninstall`)
/// so users can also uninstall from Windows Settings → Apps without admin privileges.
#[cfg(windows)]
pub fn register_windows_entry() {
    let Ok(exe) = std::env::current_exe() else {
        return;
    };
    if is_dev_build(&exe) {
        return;
    }
    let exe_str = exe.to_string_lossy().into_owned();
    let icon = format!("{exe_str},0");
    let uninstall_cmd = format!("\"{exe_str}\" --uninstall");
    let entries: &[(&str, &str, &str)] = &[
        ("DisplayName", "REG_SZ", arctic_core::APP_NAME),
        ("Publisher", "REG_SZ", arctic_core::APP_NAME),
        ("DisplayVersion", "REG_SZ", arctic_core::APP_VERSION),
        ("DisplayIcon", "REG_SZ", &icon),
        ("UninstallString", "REG_SZ", &uninstall_cmd),
        ("NoModify", "REG_DWORD", "1"),
        ("NoRepair", "REG_DWORD", "1"),
    ];
    for &(name, kind, value) in entries {
        let _ = run_reg(&["add", UNINSTALL_REG_KEY, "/v", name, "/t", kind, "/d", value, "/f"]);
    }
}

#[cfg(windows)]
fn run_reg(args: &[&str]) -> std::io::Result<std::process::ExitStatus> {
    use std::os::windows::process::CommandExt;
    std::process::Command::new("reg.exe")
        .args(args)
        .creation_flags(CREATE_NO_WINDOW)
        .status()
}

#[cfg(windows)]
fn start_menu_shortcut() -> Option<PathBuf> {
    let appdata = std::env::var_os("APPDATA")?; // i18n-ignore
    Some(
        PathBuf::from(appdata)
            .join(r"Microsoft\Windows\Start Menu\Programs")
            .join("Arctic Launcher.lnk"),
    )
}

#[cfg(windows)]
fn build_windows_cleanup_script(exe: &Path, data_root: Option<&Path>) -> String {
    let exe_s = exe.to_string_lossy().replace('"', "");
    let mut script = String::from("@echo off\r\nchcp 65001 >nul 2>&1\r\n");
    script.push_str("for /L %%i in (1,1,10) do (\r\n");
    script.push_str("  ping 127.0.0.1 -n 2 >nul\r\n");
    script.push_str(&format!("  del /f /q \"{exe_s}\" >nul 2>&1\r\n"));
    script.push_str(&format!("  if not exist \"{exe_s}\" goto :deleted_exe\r\n"));
    script.push_str(")\r\n:deleted_exe\r\n");
    if let Some(root) = data_root {
        let root_s = root.to_string_lossy().replace('"', "");
        script.push_str(&format!("rmdir /s /q \"{root_s}\" >nul 2>&1\r\n"));
    }
    script.push_str("(goto) 2>nul & del \"%~f0\"\r\n");
    script
}

/// Remove shortcuts, registration, launcher binary, and optionally all launcher data.
/// On success the caller should immediately exit so the detached cleanup script can delete the exe.
pub fn execute(data_root: &Path, delete_data: bool) -> Result<(), String> {
    let exe = std::env::current_exe().map_err(|e| e.to_string())?;
    if is_dev_build(&exe) {
        return Err("Refusing to uninstall a development build from target/.".to_owned());
    }

    #[cfg(windows)]
    {
        if let Some(lnk) = crate::desktop_shortcut::launcher_shortcut_path() {
            let _ = std::fs::remove_file(lnk);
        }
        if let Some(lnk) = start_menu_shortcut() {
            let _ = std::fs::remove_file(lnk);
        }
        let _ = run_reg(&["delete", UNINSTALL_REG_KEY, "/f"]);

        let script = build_windows_cleanup_script(&exe, delete_data.then_some(data_root));
        let script_path = std::env::temp_dir()
            .join(format!("arctic-uninstall-{}.cmd", std::process::id()));
        std::fs::write(&script_path, script).map_err(|e| e.to_string())?;

        use std::os::windows::process::CommandExt;
        std::process::Command::new("cmd.exe")
            .args(["/C", &script_path.to_string_lossy()])
            .creation_flags(CREATE_NO_WINDOW)
            .spawn()
            .map_err(|e| e.to_string())?;
        Ok(())
    }

    #[cfg(not(windows))]
    {
        // Remove Linux/macOS desktop shortcut and menu entry if present.
        if let Some(home) = std::env::var_os("HOME").map(PathBuf::from) {
            let _ = std::fs::remove_file(home.join("Desktop/Arctic Launcher.desktop"));
            let _ = std::fs::remove_file(home.join(".local/share/applications/arctic-launcher.desktop"));
        }
        if delete_data {
            let _ = std::fs::remove_dir_all(data_root);
        }
        #[cfg(target_os = "macos")]
        {
            // If running inside an .app bundle, remove the bundle; otherwise remove the binary.
            let target = exe
                .ancestors()
                .find(|p| p.extension().is_some_and(|e| e == "app"))
                .unwrap_or(&exe);
            if target.is_dir() {
                std::fs::remove_dir_all(target).map_err(|e| e.to_string())?;
            } else {
                std::fs::remove_file(target).map_err(|e| e.to_string())?;
            }
        }
        #[cfg(not(target_os = "macos"))]
        {
            let _ = std::fs::remove_file(&exe);
        }
        Ok(())
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn detects_dev_builds_in_target_dir() {
        assert!(is_dev_build(Path::new("/repo/target/debug/arctic-app")));
        #[cfg(windows)]
        assert!(is_dev_build(Path::new(r"C:\repo\target\release\arctic-app.exe")));
        assert!(!is_dev_build(Path::new(r"C:\Users\me\Desktop\arctic-launcher.exe")));
    }
}
