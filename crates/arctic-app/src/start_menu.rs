//! Windows: an "Arctic Launcher" shortcut in the Start menu, so Windows search finds the launcher
//! (it's a single exe with no installer). Made on start, and again whenever the exe has moved.

use std::path::{Path, PathBuf};

use crate::t;
use windows::Win32::System::Com::{
    CLSCTX_INPROC_SERVER, COINIT_APARTMENTTHREADED, CoCreateInstance, CoInitializeEx,
    CoUninitialize, IPersistFile, STGM_READ,
};
use windows::Win32::UI::Shell::{IShellLinkW, ShellLink};
use windows::core::{HSTRING, Interface};
const NAME: &str = "Arctic Launcher";
const INSTANCE_DESCRIPTION_PREFIX: &str = "Arctic Launcher — "; // i18n-ignore
/// Which exe the shortcut was last made for (in the launcher's data folder).
const MARKER: &str = "start-menu-shortcut.txt";

/// Make or update the shortcut, on its own thread (COM and a file write; nothing waits on it).
pub fn ensure(data_root: &Path) {
    let data_root = data_root.to_path_buf();
    let spawned = std::thread::Builder::new()
        .name("start-menu".into())
        .spawn(move || {
            if let Err(e) = make(&data_root) {
                log::warn!("start menu shortcut: {e}");
            }
            refresh_desktop_and_strip_motw();
            crate::uninstall::register_windows_entry();
        });
    if let Err(e) = spawned {
        log::warn!("start menu shortcut: {e}");
    }
}

fn shortcut_path() -> Option<PathBuf> {
    let appdata = std::env::var_os("APPDATA")?; // i18n-ignore
    Some(
        PathBuf::from(appdata)
            .join(r"Microsoft\Windows\Start Menu\Programs")
            .join(format!("{NAME}.lnk")),
    )
}

fn make(data_root: &Path) -> Result<(), String> {
    let exe = std::env::current_exe().map_err(|e| e.to_string())?;
    let lnk = shortcut_path().ok_or(t!("nav.no_appdata_folder"))?;
    let marker = data_root.join(MARKER);
    let exe_text = exe.to_string_lossy().into_owned();
    // A build run straight from the source tree (tests, screenshots) isn't the installed launcher.
    if exe.components().any(|c| c.as_os_str() == "target") {
        return Ok(());
    }
    if lnk.is_file() && std::fs::read_to_string(&marker).is_ok_and(|m| m == exe_text) {
        return Ok(());
    }
    write_link(&exe, &lnk).map_err(|e| e.to_string())?;
    std::fs::write(&marker, exe_text).map_err(|e| e.to_string())?;
    log::info!("start menu shortcut made for {}", exe.display());
    Ok(())
}

/// On start: point an existing desktop shortcut at the running exe (never creating one), and drop
/// the Mark of the Web from the launcher's shortcuts and exe so Smart App Control lets them run.
fn refresh_desktop_and_strip_motw() {
    let Ok(exe) = std::env::current_exe() else {
        return;
    };
    let desktop = crate::desktop_shortcut::launcher_shortcut_path();
    // A build run straight from the source tree isn't the installed launcher.
    if !exe.components().any(|c| c.as_os_str() == "target")
        && let Some(lnk) = &desktop
        && lnk.is_file()
    {
        let target = link_target(lnk);
        if desktop_needs_rewrite(true, target.as_deref(), &exe) {
            match write_link(&exe, lnk) {
                Ok(()) => log::info!("desktop shortcut now points at {}", exe.display()),
                Err(e) => log::warn!("desktop shortcut: {e}"),
            }
        }
    }
    strip_mark_of_the_web(&exe);
    if let Some(lnk) = shortcut_path() {
        strip_mark_of_the_web(&lnk);
    }
    if let Some(lnk) = desktop {
        strip_mark_of_the_web(&lnk);
    }
}

/// Whether an existing desktop shortcut must be rewritten: never when it's missing; otherwise when
/// its target is unreadable or isn't the running exe.
fn desktop_needs_rewrite(exists: bool, target: Option<&Path>, exe: &Path) -> bool {
    exists && !target.is_some_and(|t| same_path(t, exe))
}

fn same_path(a: &Path, b: &Path) -> bool {
    if let (Ok(a), Ok(b)) = (a.canonicalize(), b.canonicalize()) {
        return a == b;
    }
    a.to_string_lossy()
        .to_lowercase()
        .eq(&b.to_string_lossy().to_lowercase())
}

/// The path a .lnk points at, without resolving (no search, no UI).
fn link_target(lnk: &Path) -> Option<PathBuf> {
    use std::os::windows::ffi::OsStringExt;
    use windows::Win32::Storage::FileSystem::WIN32_FIND_DATAW;
    use windows::Win32::UI::Shell::SLGP_RAWPATH;
    with_shell_link(|link| unsafe {
        let file: IPersistFile = link.cast()?;
        file.Load(&HSTRING::from(lnk.as_os_str()), STGM_READ)?;
        let mut buf = [0u16; 32768];
        let mut data = WIN32_FIND_DATAW::default();
        link.GetPath(&mut buf, &mut data, SLGP_RAWPATH.0 as u32)?;
        let len = buf.iter().position(|&c| c == 0).unwrap_or(buf.len());
        Ok(PathBuf::from(std::ffi::OsString::from_wide(&buf[..len])))
    })
    .ok()
    .filter(|p| !p.as_os_str().is_empty())
}

/// Delete the "Zone.Identifier" stream (the Mark of the Web). Errors (no stream, no access) don't matter.
pub(crate) fn strip_mark_of_the_web(path: &Path) {
    let mut stream = path.as_os_str().to_owned();
    stream.push(":Zone.Identifier");
    let _ = std::fs::remove_file(stream);
}

/// A launcher shortcut (Start menu or desktop). Instance shortcuts use `write_instance_link`.
pub(crate) fn write_link(exe: &Path, lnk: &Path) -> windows::core::Result<()> {
    write_link_with_args(exe, lnk, "", NAME)?;
    strip_mark_of_the_web(lnk);
    Ok(())
}

pub(crate) fn write_instance_link(
    exe: &Path,
    lnk: &Path,
    args: &str,
    title: &str,
) -> windows::core::Result<()> {
    write_link_with_args(
        exe,
        lnk,
        args,
        &format!("{INSTANCE_DESCRIPTION_PREFIX}{title}"),
    )
}

fn write_link_with_args(
    exe: &Path,
    lnk: &Path,
    args: &str,
    description: &str,
) -> windows::core::Result<()> {
    with_shell_link(|link| unsafe {
        let exe_h = HSTRING::from(exe.as_os_str());
        link.SetPath(&exe_h)?;
        if let Some(dir) = exe.parent() {
            link.SetWorkingDirectory(&HSTRING::from(dir.as_os_str()))?;
        }
        if !args.is_empty() {
            link.SetArguments(&HSTRING::from(args))?;
        }
        link.SetDescription(&HSTRING::from(description))?;
        link.SetIconLocation(&exe_h, 0)?;
        let file: IPersistFile = link.cast()?;
        file.Save(&HSTRING::from(lnk.as_os_str()), true)
    })
}

pub(crate) fn is_instance_link(lnk: &Path, args: &str) -> bool {
    with_shell_link(|link| unsafe {
        let file: IPersistFile = link.cast()?;
        file.Load(&HSTRING::from(lnk.as_os_str()), STGM_READ)?;
        let mut description = [0; 260];
        let mut arguments = [0; 1024];
        link.GetDescription(&mut description)?;
        link.GetArguments(&mut arguments)?;
        let read = |value: &[u16]| {
            String::from_utf16_lossy(value.split(|&c| c == 0).next().unwrap_or_default())
        };
        Ok(read(&description).starts_with(INSTANCE_DESCRIPTION_PREFIX) && read(&arguments) == args)
    })
    .unwrap_or(false)
}

fn with_shell_link<T>(
    use_link: impl FnOnce(IShellLinkW) -> windows::core::Result<T>,
) -> windows::core::Result<T> {
    // SAFETY: COM is set up for this thread only and torn down below; the shell link object
    // and its IPersistFile view are used on this thread and dropped before CoUninitialize.
    unsafe {
        let init = CoInitializeEx(None, COINIT_APARTMENTTHREADED);
        let result = (|| {
            let link: IShellLinkW = CoCreateInstance(&ShellLink, None, CLSCTX_INPROC_SERVER)?;
            use_link(link)
        })();
        if init.is_ok() {
            CoUninitialize();
        }
        result
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn desktop_rewrite_decision() {
        let exe = Path::new(r"C:\Apps\Arctic.exe");
        assert!(!desktop_needs_rewrite(false, None, exe));
        assert!(!desktop_needs_rewrite(false, Some(Path::new("x.exe")), exe));
        assert!(!desktop_needs_rewrite(true, Some(exe), exe));
        assert!(!desktop_needs_rewrite(
            true,
            Some(Path::new(r"c:\apps\ARCTIC.EXE")),
            exe
        ));
        assert!(desktop_needs_rewrite(
            true,
            Some(Path::new(r"C:\Old\Arctic.exe")),
            exe
        ));
        assert!(desktop_needs_rewrite(true, None, exe));
    }

    #[test]
    fn strips_the_mark_of_the_web() {
        let dir = tempfile::tempdir().unwrap();
        let file = dir.path().join("a.lnk");
        std::fs::write(&file, "x").unwrap();
        let stream = format!("{}:Zone.Identifier", file.display());
        std::fs::write(&stream, "[ZoneTransfer]\r\nZoneId=3\r\n").unwrap();
        assert!(std::fs::read(&stream).is_ok());
        strip_mark_of_the_web(&file);
        assert!(std::fs::read(&stream).is_err());
        assert!(file.is_file());
        strip_mark_of_the_web(&file); // no stream: no error
    }

    #[test]
    fn writes_a_shortcut_to_the_exe() {
        let dir = tempfile::tempdir().unwrap();
        let lnk = dir.path().join("Arctic Launcher.lnk");
        let exe = std::env::current_exe().unwrap();
        write_link(&exe, &lnk).unwrap();
        let bytes = std::fs::read(&lnk).unwrap();
        // A shell link starts with its header size (0x4C) and holds the target's path.
        assert_eq!(bytes[0], 0x4C);
        let name = exe.file_name().unwrap().to_string_lossy().into_owned();
        let wide: Vec<u8> = name.encode_utf16().flat_map(u16::to_le_bytes).collect();
        let found = bytes.windows(name.len()).any(|w| w == name.as_bytes())
            || bytes.windows(wide.len()).any(|w| w == wide.as_slice());
        assert!(found, "the shortcut doesn't name {name}");
    }

    #[test]
    fn instance_link_round_trips_arguments() {
        let dir = tempfile::tempdir().unwrap();
        let lnk = dir.path().join("My instance.lnk");
        let exe = std::env::current_exe().unwrap();
        let args = r#"--instance "my-instance" --no-intro"#;
        write_instance_link(&exe, &lnk, args, "My instance").unwrap();
        assert!(is_instance_link(&lnk, args));
        assert!(!is_instance_link(&lnk, "--instance other"));
    }
}
