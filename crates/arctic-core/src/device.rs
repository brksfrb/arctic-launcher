//! A hint of which PC this is, so an offline name whose key was lost (Windows reinstalled) can be given back to
//! the PC it was used on.
//!
//! Only a hash of the PC's hardware identity ever leaves it: the firmware's system UUID and the board and
//! processor serials on Windows, the platform UUID on a Mac, the firmware UUID or OS machine id on Linux. The server stores a
//! hash of that hash and only compares it. It says "this is one of the PCs this name was used on", never what
//! the PC is. A PC with new hardware gives a different hint.

use std::sync::OnceLock;

use sha2::{Digest, Sha256};

static HINT: OnceLock<Option<String>> = OnceLock::new();

/// Work the hint out in the background now (asking Windows takes a moment), so sign-in doesn't wait for it.
pub fn warm() {
    let _ = std::thread::Builder::new()
        .name("device-hint".into())
        .spawn(|| {
            let _ = hint();
        });
}

/// The hint (64 hex characters), or None when this PC tells nothing usable.
pub fn hint() -> Option<String> {
    HINT.get_or_init(|| raw().map(|id| digest(&id))).clone()
}

fn digest(raw: &str) -> String {
    hex::encode(Sha256::digest(format!("arctic-device-v1|{raw}").as_bytes()))
}

/// Values firmware makers leave in when they filled nothing in.
fn placeholder(value: &str) -> bool {
    let v = value.trim().to_ascii_lowercase();
    v.is_empty()
        || v.len() < 4
        || v.contains("to be filled")
        || v.contains("default string")
        || v.contains("not specified")
        || v.contains("not applicable")
        || v == "none"
        || v == "unknown"
        || v.chars().all(|c| c == '0' || c == 'f' || c == '-')
        || v == "03000200-0400-0500-0006-000700080009"
}

/// The usable parts, joined; None when there are none.
fn join(parts: &[String]) -> Option<String> {
    let good: Vec<&str> = parts
        .iter()
        .map(String::as_str)
        .filter(|p| !placeholder(p))
        .collect();
    (!good.is_empty()).then(|| good.join("|"))
}

#[cfg(windows)]
fn raw() -> Option<String> {
    use std::os::windows::process::CommandExt;
    const CREATE_NO_WINDOW: u32 = 0x0800_0000;
    let script = "(Get-CimInstance Win32_ComputerSystemProduct).UUID; \
                  (Get-CimInstance Win32_BaseBoard).SerialNumber; \
                  (Get-CimInstance Win32_Processor | Select-Object -First 1).ProcessorId";
    let out = std::process::Command::new("powershell")
        .args(["-NoProfile", "-NonInteractive", "-Command", script])
        .creation_flags(CREATE_NO_WINDOW)
        .output()
        .ok()?;
    let text = String::from_utf8_lossy(&out.stdout).into_owned();
    let parts: Vec<String> = text.lines().map(|l| l.trim().to_owned()).collect();
    join(&parts)
}

#[cfg(target_os = "macos")]
fn raw() -> Option<String> {
    let out = std::process::Command::new("ioreg")
        .args(["-rd1", "-c", "IOPlatformExpertDevice"])
        .output()
        .ok()?;
    let text = String::from_utf8_lossy(&out.stdout).into_owned();
    let line = text.lines().find(|l| l.contains("IOPlatformUUID"))?;
    let value = line.split('"').nth(3)?.to_owned();
    join(&[value])
}

#[cfg(all(unix, not(target_os = "macos")))]
fn raw() -> Option<String> {
    linux_raw(|path| std::fs::read_to_string(path).ok())
}

#[cfg(all(unix, not(target_os = "macos")))]
fn linux_raw(mut read: impl FnMut(&str) -> Option<String>) -> Option<String> {
    for path in ["/sys/class/dmi/id/product_uuid", "/etc/machine-id"] {
        if let Some(value) = read(path)
            && let Some(id) = join(&[value.trim().to_owned()])
        {
            return Some(id);
        }
    }
    None
}

/// Attach the hint only to requests carrying an offline account's key.
pub(crate) fn offline_request(
    request: ureq::RequestBuilder<ureq::typestate::WithBody>,
) -> ureq::RequestBuilder<ureq::typestate::WithBody> {
    with_hint(request, hint().as_deref())
}

fn with_hint(
    request: ureq::RequestBuilder<ureq::typestate::WithBody>,
    hint: Option<&str>,
) -> ureq::RequestBuilder<ureq::typestate::WithBody> {
    match hint {
        Some(hint) => request.header("X-Arctic-Device", hint),
        None => request,
    }
}

#[cfg(not(any(windows, unix)))]
fn raw() -> Option<String> {
    None
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn offline_header_is_sent_only_when_available() {
        for hint in [Some("ab".repeat(32)), None] {
            let request = with_hint(
                crate::net::agent().post("https://arctic.invalid/v1/auth/offline"),
                hint.as_deref(),
            );
            let header = request.headers_ref().unwrap().get("X-Arctic-Device");
            assert_eq!(header.map(|h| h.to_str().unwrap()), hint.as_deref());
        }
        let request =
            offline_request(crate::net::agent().post("https://arctic.invalid/v1/auth/offline"));
        assert_eq!(
            request
                .headers_ref()
                .unwrap()
                .get("X-Arctic-Device")
                .map(|h| h.to_str().unwrap().to_owned()),
            hint()
        );
        let microsoft = crate::net::agent().post("https://arctic.invalid/v1/auth/verify");
        assert!(
            !microsoft
                .headers_ref()
                .unwrap()
                .contains_key("X-Arctic-Device")
        );
    }

    #[cfg(all(unix, not(target_os = "macos")))]
    #[test]
    fn linux_sources_are_tried_in_order() {
        let mut paths = Vec::new();
        assert_eq!(
            linux_raw(|p| {
                paths.push(p.to_owned());
                Some(" uuid-1234 ".into())
            }),
            Some("uuid-1234".into())
        );
        assert_eq!(paths, ["/sys/class/dmi/id/product_uuid"]);
        for firmware in [None, Some("unknown".to_owned())] {
            let mut paths = Vec::new();
            assert_eq!(
                linux_raw(|p| {
                    paths.push(p.to_owned());
                    if paths.len() == 1 {
                        firmware.clone()
                    } else {
                        Some("machine-1234".into())
                    }
                }),
                Some("machine-1234".into())
            );
            assert_eq!(paths, ["/sys/class/dmi/id/product_uuid", "/etc/machine-id"]);
        }
        assert_eq!(linux_raw(|_| None), None);
    }

    #[test]
    fn empty_and_placeholder_ids_tell_nothing() {
        assert_eq!(
            join(&[String::new(), "To be filled by O.E.M.".into()]),
            None
        );
        assert_eq!(join(&["FFFFFFFF-FFFF-FFFF-FFFF-FFFFFFFFFFFF".into()]), None);
        assert_eq!(join(&["03000200-0400-0500-0006-000700080009".into()]), None);
    }

    #[test]
    fn real_ids_join_and_hash_the_same_each_time() {
        let id = join(&[
            "AB12CD34-1111-2222-3333-444455556666".into(),
            "None".into(),
            "SN123456".into(),
        ])
        .unwrap();
        assert_eq!(id, "AB12CD34-1111-2222-3333-444455556666|SN123456");
        assert_eq!(
            digest(&id),
            "5749738bcd2831e91d41f76b4073f4fc8088b853c8655f1a76bcce46e191af7b"
        );
        assert_eq!(digest(&id).len(), 64);
        assert_ne!(digest(&id), digest("other"));
    }
}
