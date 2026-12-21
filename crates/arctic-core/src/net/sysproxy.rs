//! The proxy the operating system is set to use (what a browser follows), and which proxy wins.
//!
//! Precedence: the launcher's own proxy setting, then the environment (`ALL_PROXY`, `HTTPS_PROXY`,
//! ...), then the OS setting, then a direct connection. On Windows the OS setting is the WinINET
//! one under `HKCU\Software\Microsoft\Windows\CurrentVersion\Internet Settings`. A PAC script or
//! auto-detection (WPAD) is only reported in the log, never run. Elsewhere the environment is the
//! system setting, and `ureq` already reads it.

/// Where the proxy in use came from. Shown in logs, never with credentials.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(crate) enum ProxySource {
    Arctic,
    Env,
    System,
}

impl ProxySource {
    pub(crate) fn label(self) -> &'static str {
        match self {
            Self::Arctic => "arctic",
            Self::Env => "env",
            Self::System => "system",
        }
    }
}

/// arctic > env > system > direct (`None`).
pub(crate) fn choose<T>(
    arctic: Option<T>,
    env: Option<T>,
    system: impl FnOnce() -> Option<T>,
) -> Option<(ProxySource, T)> {
    if let Some(p) = arctic {
        return Some((ProxySource::Arctic, p));
    }
    if let Some(p) = env {
        return Some((ProxySource::Env, p));
    }
    system().map(|p| (ProxySource::System, p))
}

/// What the OS is configured with, as read from the registry (or built in tests).
#[derive(Debug, Default, Clone, PartialEq, Eq)]
pub(crate) struct SystemSettings {
    pub enabled: bool,
    pub server: String,
    pub overrides: String,
    pub pac_url: Option<String>,
    pub auto_detect: bool,
}

/// A usable system proxy: the URL for `ureq` and the hosts that skip it.
#[derive(Debug, Clone, PartialEq, Eq)]
pub(crate) struct SystemProxy {
    pub url: String,
    pub overrides: String,
}

impl SystemProxy {
    /// Whether `host` is on the "do not use a proxy for" list.
    pub(crate) fn bypasses(&self, host: &str) -> bool {
        bypass_matches(host, &self.overrides)
    }
}

/// The system proxy, if one is set and enabled. Logs what it finds (without credentials).
pub(crate) fn detect() -> Option<SystemProxy> {
    let settings = read_settings()?;
    note_auto_config(&settings);
    interpret(&settings)
}

/// `host:port` of the system proxy (for the offline check), if there is one.
pub(crate) fn host_port() -> Option<String> {
    let proxy = interpret(&read_settings()?)?;
    let shown = redact_proxy(&proxy.url);
    Some(
        shown
            .split_once("://")
            .map_or(shown.as_str(), |(_, r)| r)
            .to_owned(),
    )
}

/// Say once that a PAC script or auto-detect is set; the launcher does not run those.
fn note_auto_config(s: &SystemSettings) {
    use std::sync::atomic::{AtomicBool, Ordering};
    static SAID: AtomicBool = AtomicBool::new(false);
    if (s.pac_url.is_some() || s.auto_detect) && !SAID.swap(true, Ordering::Relaxed) {
        log::info!(
            "the system has a proxy auto-configuration ({}); the launcher does not run those scripts",
            if s.pac_url.is_some() {
                "script URL"
            } else {
                "auto-detect"
            }
        );
    }
}

pub(crate) fn interpret(s: &SystemSettings) -> Option<SystemProxy> {
    if !s.enabled {
        return None;
    }
    let url = parse_proxy_server(&s.server)?;
    Some(SystemProxy {
        url,
        overrides: s.overrides.clone(),
    })
}

/// A WinINET `ProxyServer` value as a proxy URL. Either `host:port` (every protocol) or
/// `http=h:p;https=h:p;socks=h:p`; the https entry is preferred, then http, then socks.
pub(crate) fn parse_proxy_server(value: &str) -> Option<String> {
    let value = value.trim();
    if value.is_empty() {
        return None;
    }
    // Entries are split on `;` or whitespace; one with a protocol name before its first `=` is
    // per-protocol, anything else (a bare `host:port`, possibly with `=` in credentials) is for
    // every protocol. A bare entry is the fallback after the named ones.
    let parts: Vec<&str> = value
        .split([';', ' '])
        .map(str::trim)
        .filter(|p| !p.is_empty())
        .collect();
    let named = |part: &str| -> Option<(String, String)> {
        let (k, v) = part.split_once('=')?;
        let k = k.trim();
        let is_name = !k.is_empty() && k.chars().all(|c| c.is_ascii_alphanumeric());
        // `user=x@host:80` has `@`/`:` handling below; a protocol name never contains them.
        is_name.then(|| (k.to_ascii_lowercase(), v.trim().to_owned()))
    };
    let find = |key: &str| {
        parts
            .iter()
            .find_map(|p| named(p).filter(|(k, _)| k == key).map(|(_, v)| v))
    };
    let bare = || {
        parts
            .iter()
            .find(|p| {
                named(p)
                    .is_none_or(|(k, _)| !matches!(k.as_str(), "http" | "https" | "ftp" | "socks"))
            })
            .and_then(|p| entry_url(p, "http"))
    };
    find("https")
        .and_then(|v| entry_url(&v, "http"))
        .or_else(|| find("http").and_then(|v| entry_url(&v, "http")))
        .or_else(|| find("socks").and_then(|v| entry_url(&v, "socks5")))
        .or_else(bare)
}

fn entry_url(entry: &str, default_scheme: &str) -> Option<String> {
    if entry.is_empty() {
        return None;
    }
    if entry.contains("://") {
        return Some(entry.to_owned());
    }
    Some(format!("{default_scheme}://{entry}"))
}

/// The proxy URL without any `user:pass@`, safe to log.
pub(crate) fn redact_proxy(url: &str) -> String {
    let (scheme, rest) = match url.split_once("://") {
        Some((s, r)) => (Some(s), r),
        None => (None, url),
    };
    let end = rest.find(['/', '?', '#']).unwrap_or(rest.len());
    let (authority, tail) = rest.split_at(end);
    let host = authority.rsplit_once('@').map_or(authority, |(_, h)| h);
    // A path or query on a proxy URL is not needed to know where it points.
    let _ = tail;
    match scheme {
        Some(s) => format!("{s}://{host}"),
        None => host.to_owned(),
    }
}

/// `ProxyOverride` matching: entries split on `;` (or whitespace), `<local>` for names without a
/// dot, `*` wildcards anywhere, an optional `scheme://` and `:port` on an entry ignored.
pub(crate) fn bypass_matches(host: &str, overrides: &str) -> bool {
    let host = host
        .trim_start_matches('[')
        .trim_end_matches(']')
        .to_ascii_lowercase();
    overrides
        .split([';', ',', ' '])
        .map(str::trim)
        .filter(|e| !e.is_empty())
        .any(|entry| {
            let entry = entry.to_ascii_lowercase();
            if entry == "<local>" {
                return !host.contains('.') && !host.contains(':');
            }
            let entry = entry.split_once("://").map_or(entry.as_str(), |(_, r)| r);
            // A port on the entry is dropped (hosts here are always on 443/80).
            let pattern = match entry.rsplit_once(':') {
                Some((h, p)) if p.chars().all(|c| c.is_ascii_digit()) && !h.contains(':') => h,
                _ => entry,
            };
            glob(pattern, &host)
        })
}

fn glob(pattern: &str, text: &str) -> bool {
    let (p, t): (Vec<char>, Vec<char>) = (pattern.chars().collect(), text.chars().collect());
    let (mut pi, mut ti, mut star, mut mark) = (0, 0, None, 0);
    while ti < t.len() {
        if pi < p.len() && p[pi] == '*' {
            star = Some(pi);
            mark = ti;
            pi += 1;
        } else if pi < p.len() && p[pi] == t[ti] {
            pi += 1;
            ti += 1;
        } else if let Some(s) = star {
            pi = s + 1;
            mark += 1;
            ti = mark;
        } else {
            return false;
        }
    }
    p[pi..].iter().all(|&c| c == '*')
}

#[cfg(windows)]
fn read_settings() -> Option<SystemSettings> {
    use windows_sys::Win32::System::Registry::{
        HKEY_CURRENT_USER, RRF_RT_REG_DWORD, RRF_RT_REG_SZ, RegGetValueW,
    };
    const KEY: &str = "Software\\Microsoft\\Windows\\CurrentVersion\\Internet Settings";
    let wide = |s: &str| s.encode_utf16().chain(Some(0)).collect::<Vec<u16>>();
    let key = wide(KEY);
    let string = |name: &str| -> Option<String> {
        let name = wide(name);
        let mut buf = vec![0u16; 4096];
        let mut len = (buf.len() * 2) as u32;
        // SAFETY: the strings are NUL-terminated and `buf` holds `len` bytes.
        let status = unsafe {
            RegGetValueW(
                HKEY_CURRENT_USER,
                key.as_ptr(),
                name.as_ptr(),
                RRF_RT_REG_SZ,
                std::ptr::null_mut(),
                buf.as_mut_ptr().cast(),
                &mut len,
            )
        };
        if status != 0 {
            return None;
        }
        let chars = (len as usize / 2).saturating_sub(1).min(buf.len());
        Some(String::from_utf16_lossy(&buf[..chars])).filter(|s| !s.trim().is_empty())
    };
    let dword = |name: &str| -> Option<u32> {
        let name = wide(name);
        let mut value = 0u32;
        let mut len = 4u32;
        // SAFETY: `value` is the 4 bytes `len` says.
        let status = unsafe {
            RegGetValueW(
                HKEY_CURRENT_USER,
                key.as_ptr(),
                name.as_ptr(),
                RRF_RT_REG_DWORD,
                std::ptr::null_mut(),
                (&mut value as *mut u32).cast(),
                &mut len,
            )
        };
        (status == 0).then_some(value)
    };
    Some(SystemSettings {
        enabled: dword("ProxyEnable").is_some_and(|v| v != 0),
        server: string("ProxyServer").unwrap_or_default(),
        overrides: string("ProxyOverride").unwrap_or_default(),
        pac_url: string("AutoConfigURL"),
        auto_detect: dword("AutoDetect").is_some_and(|v| v != 0),
    })
}

#[cfg(not(windows))]
fn read_settings() -> Option<SystemSettings> {
    None
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn plain_host_port_is_an_http_proxy() {
        assert_eq!(
            parse_proxy_server("proxy.corp:8080").as_deref(),
            Some("http://proxy.corp:8080")
        );
        assert_eq!(parse_proxy_server("  "), None);
    }

    #[test]
    fn per_protocol_prefers_https_then_http_then_socks() {
        let all = "http=h1:80;https=h2:443;socks=h3:1080";
        assert_eq!(parse_proxy_server(all).as_deref(), Some("http://h2:443"));
        assert_eq!(
            parse_proxy_server("http=h1:80;socks=h3:1080").as_deref(),
            Some("http://h1:80")
        );
        assert_eq!(
            parse_proxy_server("socks=h3:1080").as_deref(),
            Some("socks5://h3:1080")
        );
        assert_eq!(parse_proxy_server("ftp=h4:21"), None);
        assert_eq!(
            parse_proxy_server("HTTPS=h2:443").as_deref(),
            Some("http://h2:443")
        );
    }

    #[test]
    fn credentials_with_equals_and_mixed_lists() {
        assert_eq!(
            parse_proxy_server("user:pa=ss@proxy.corp:8080").as_deref(),
            Some("http://user:pa=ss@proxy.corp:8080")
        );
        assert_eq!(
            parse_proxy_server("http=h1:80;https=u:p=q@h2:443").as_deref(),
            Some("http://u:p=q@h2:443")
        );
        // A bare entry next to named ones is the fallback.
        assert_eq!(
            parse_proxy_server("ftp=h4:21;proxy.corp:8080").as_deref(),
            Some("http://proxy.corp:8080")
        );
        assert_eq!(
            parse_proxy_server("proxy.corp:8080;socks=h3:1080").as_deref(),
            Some("socks5://h3:1080")
        );
    }

    #[test]
    fn an_entry_with_a_scheme_is_kept() {
        assert_eq!(
            parse_proxy_server("https=https://secure.corp:3129").as_deref(),
            Some("https://secure.corp:3129")
        );
    }

    #[test]
    fn credentials_are_stripped_for_logs() {
        assert_eq!(
            redact_proxy("http://alice:hunter2@proxy.corp:8080"),
            "http://proxy.corp:8080"
        );
        assert_eq!(redact_proxy("user:pw@proxy:3128"), "proxy:3128");
        assert_eq!(
            redact_proxy("socks5://p:1080/x?token=abc"),
            "socks5://p:1080"
        );
        assert!(!redact_proxy("http://a:b@c@proxy:1").contains('b'));
    }

    #[test]
    fn override_wildcards_and_local() {
        let o = "localhost;*.example.com;10.*;<local>";
        assert!(bypass_matches("login.example.com", o));
        assert!(!bypass_matches("example.org", o));
        assert!(bypass_matches("10.1.2.3", o));
        assert!(bypass_matches("intranet", "<local>"));
        assert!(!bypass_matches("api.minecraftservices.com", "<local>"));
        assert!(bypass_matches("API.Example.COM", "*.example.com"));
        assert!(bypass_matches("host.corp", "https://host.corp:8443"));
        assert!(!bypass_matches("anything", ""));
        assert!(bypass_matches("anything", "*"));
    }

    #[test]
    fn precedence_is_arctic_env_system_direct() {
        let sys = || Some("sys");
        assert_eq!(
            choose(Some("a"), Some("e"), sys),
            Some((ProxySource::Arctic, "a"))
        );
        assert_eq!(choose(None, Some("e"), sys), Some((ProxySource::Env, "e")));
        assert_eq!(choose(None, None, sys), Some((ProxySource::System, "sys")));
        assert_eq!(choose::<&str>(None, None, || None), None);
        // The system setting is not even read when something higher wins.
        assert_eq!(
            choose(Some("a"), None, || panic!("read")),
            Some((ProxySource::Arctic, "a"))
        );
    }

    #[test]
    fn disabled_or_empty_system_settings_give_no_proxy() {
        let mut s = SystemSettings {
            enabled: false,
            server: "p:1".into(),
            ..Default::default()
        };
        assert_eq!(interpret(&s), None);
        s.enabled = true;
        let p = interpret(&s).unwrap();
        assert_eq!(p.url, "http://p:1");
        s.server.clear();
        assert_eq!(interpret(&s), None);
    }

    #[test]
    fn pac_only_settings_use_no_proxy() {
        let s = SystemSettings {
            enabled: false,
            pac_url: Some("http://wpad/proxy.pac".into()),
            auto_detect: true,
            ..Default::default()
        };
        assert_eq!(interpret(&s), None);
    }
}
