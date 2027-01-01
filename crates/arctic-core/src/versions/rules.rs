//! Mojang's rule system used by libraries and arguments.
//!
//! Semantics: with no rules, allowed. Otherwise start at "disallow" and every
//! rule that matches the environment overwrites the result with its action.

use std::collections::{HashMap, HashSet};

use serde::Deserialize;

#[derive(Debug, Clone, Copy, PartialEq, Eq, Deserialize)]
#[serde(rename_all = "lowercase")]
pub enum RuleAction {
    Allow,
    Disallow,
}

#[derive(Debug, Clone, Deserialize)]
pub struct Rule {
    pub action: RuleAction,
    pub os: Option<OsRule>,
    pub features: Option<HashMap<String, bool>>,
}

#[derive(Debug, Clone, Deserialize)]
pub struct OsRule {
    pub name: Option<String>,
    pub arch: Option<String>,
    /// Regex on the OS version. Not evaluated yet (TODO); treated as matching,
    /// which is correct for the only current use (Windows 10+ flags).
    pub version: Option<String>,
}

/// Environment the rules are evaluated against.
#[derive(Debug, Clone)]
pub struct RuleEnv {
    /// Mojang OS name: `windows`, `osx`, `linux`.
    pub os: &'static str,
    /// Mojang arch name: `x86` (32-bit), `x86_64`, `arm64`.
    pub arch: &'static str,
    pub features: HashSet<&'static str>,
}

impl RuleEnv {
    /// The host platform with no optional features enabled.
    pub fn current() -> Self {
        Self {
            os: current_os(),
            arch: current_arch(),
            features: HashSet::new(),
        }
    }

    /// The platform `version` runs as: Apple Silicon Macs run versions
    /// without arm64 graphics libraries as Intel (through Rosetta).
    pub fn for_version(version: &crate::versions::VersionJson) -> Self {
        let mut env = Self::current();
        if needs_rosetta(version) {
            env.arch = "x86_64";
        }
        env
    }

    pub fn with_feature(mut self, feature: &'static str) -> Self {
        self.features.insert(feature);
        self
    }
}

pub fn current_os() -> &'static str {
    if cfg!(windows) {
        "windows"
    } else if cfg!(target_os = "macos") {
        "osx"
    } else {
        "linux"
    }
}

/// ARM64 hosts (Apple Silicon & Windows ARM64): `version`'s graphics libraries (LWJGL)
/// have no native arm64 build for this OS, so it runs as an x86_64 game through Rosetta
/// (macOS) or Windows x64 emulation: x64 Java and x64 natives.
pub fn needs_rosetta(version: &crate::versions::VersionJson) -> bool {
    needs_x64_for(current_os(), current_arch(), version)
}

fn needs_x64_for(os: &str, arch: &str, version: &crate::versions::VersionJson) -> bool {
    if arch != "arm64" {
        return false;
    }
    match os {
        "osx" => !has_arm64_mac_natives(version),
        "windows" => !has_arm64_windows_natives(version),
        _ => false,
    }
}

/// Windows ARM64 native LWJGL libraries (shipped by Mojang starting with MC 1.20.5 / LWJGL 3.3.3).
fn has_arm64_windows_natives(version: &crate::versions::VersionJson) -> bool {
    version
        .libraries
        .iter()
        .any(|lib| lib.name.contains("natives-windows-arm64"))
}

/// LWJGL 3.3+ (or an explicit `natives-macos-arm64` library) runs natively
/// on Apple Silicon.
fn has_arm64_mac_natives(version: &crate::versions::VersionJson) -> bool {
    version.libraries.iter().any(|lib| {
        lib.name.contains("natives-macos-arm64")
            || lib
                .name
                .strip_prefix("org.lwjgl:lwjgl:")
                .and_then(|v| {
                    let mut parts = v.split(['.', ':', '-']).map(|p| p.parse::<u32>().ok());
                    Some((parts.next()??, parts.next()??))
                })
                .is_some_and(|(major, minor)| (major, minor) >= (3, 3))
    })
}

pub fn current_arch() -> &'static str {
    #[cfg(windows)]
    {
        static DETECTED: std::sync::OnceLock<&'static str> = std::sync::OnceLock::new();
        return DETECTED.get_or_init(|| {
            if windows_native_is_arm64() {
                "arm64"
            } else if cfg!(target_arch = "x86") {
                "x86"
            } else if cfg!(target_arch = "aarch64") {
                "arm64"
            } else {
                "x86_64"
            }
        });
    }
    #[cfg(not(windows))]
    {
        if cfg!(target_arch = "x86") {
            "x86"
        } else if cfg!(target_arch = "aarch64") {
            "arm64"
        } else {
            "x86_64"
        }
    }
}

/// True when running on Windows ARM64 (including when this launcher binary itself is x86_64
/// running under Windows x64 emulation).
#[cfg(windows)]
fn windows_native_is_arm64() -> bool {
    use windows_sys::Win32::Foundation::HANDLE;
    use windows_sys::Win32::System::LibraryLoader::{GetModuleHandleA, GetProcAddress};
    use windows_sys::Win32::System::SystemInformation::IMAGE_FILE_MACHINE_ARM64;
    use windows_sys::Win32::System::Threading::GetCurrentProcess;
    use windows_sys::core::BOOL;

    // SAFETY: kernel32 is loaded and both names are NUL-terminated.
    let query = unsafe {
        GetProcAddress(
            GetModuleHandleA(c"kernel32.dll".as_ptr().cast()),
            c"IsWow64Process2".as_ptr().cast(),
        )
    };
    let Some(query) = query else {
        return false;
    };
    let mut process: u16 = 0;
    let mut native: u16 = 0;
    // SAFETY: Matches kernel32!IsWow64Process2 signature with valid out-pointers.
    let ok = unsafe {
        let query = std::mem::transmute::<
            unsafe extern "system" fn() -> isize,
            unsafe extern "system" fn(HANDLE, *mut u16, *mut u16) -> BOOL,
        >(query);
        query(GetCurrentProcess(), &mut process, &mut native)
    };
    ok != 0 && native == IMAGE_FILE_MACHINE_ARM64
}

impl Rule {
    fn matches(&self, env: &RuleEnv) -> bool {
        let os_ok = self.os.as_ref().is_none_or(|os| {
            os.name.as_deref().is_none_or(|n| n == env.os)
                && os.arch.as_deref().is_none_or(|a| a == env.arch)
        });
        let features_ok = self.features.as_ref().is_none_or(|f| {
            f.iter()
                .all(|(name, want)| env.features.contains(name.as_str()) == *want)
        });
        os_ok && features_ok
    }
}

pub fn rules_allow(rules: Option<&[Rule]>, env: &RuleEnv) -> bool {
    let Some(rules) = rules.filter(|r| !r.is_empty()) else {
        return true;
    };
    rules
        .iter()
        .filter(|r| r.matches(env))
        .fold(RuleAction::Disallow, |_, r| r.action)
        == RuleAction::Allow
}

#[cfg(test)]
mod tests {
    use super::*;

    fn env(os: &'static str) -> RuleEnv {
        RuleEnv {
            os,
            arch: "x86_64",
            features: HashSet::new(),
        }
    }

    fn parse(json: &str) -> Vec<Rule> {
        serde_json::from_str(json).unwrap()
    }

    #[test]
    fn no_rules_allows() {
        assert!(rules_allow(None, &env("windows")));
        assert!(rules_allow(Some(&[]), &env("windows")));
    }

    #[test]
    fn allow_all_except_osx() {
        let rules = parse(r#"[{"action":"allow"},{"action":"disallow","os":{"name":"osx"}}]"#);
        assert!(rules_allow(Some(&rules), &env("windows")));
        assert!(!rules_allow(Some(&rules), &env("osx")));
    }

    #[test]
    fn only_on_windows() {
        let rules = parse(r#"[{"action":"allow","os":{"name":"windows"}}]"#);
        assert!(rules_allow(Some(&rules), &env("windows")));
        assert!(!rules_allow(Some(&rules), &env("linux")));
    }

    #[test]
    fn arch_x86_is_32_bit_only() {
        let rules = parse(r#"[{"action":"allow","os":{"arch":"x86"}}]"#);
        assert!(!rules_allow(Some(&rules), &env("windows")));
    }

    #[test]
    fn features_must_match() {
        let rules = parse(r#"[{"action":"allow","features":{"has_custom_resolution":true}}]"#);
        assert!(!rules_allow(Some(&rules), &env("windows")));
        let with = env("windows").with_feature("has_custom_resolution");
        assert!(rules_allow(Some(&rules), &with));
    }

    #[test]
    fn lwjgl_3_3_and_newer_have_apple_silicon_natives() {
        let version = |libs: &str| -> crate::versions::VersionJson {
            serde_json::from_str(&format!(
                r#"{{"id":"x","mainClass":"M","libraries":[{libs}]}}"#
            ))
            .unwrap()
        };
        assert!(has_arm64_mac_natives(&version(
            r#"{"name":"org.lwjgl:lwjgl:3.3.1"}"#
        )));
        assert!(has_arm64_mac_natives(&version(
            r#"{"name":"org.lwjgl:lwjgl:3.10.0"}"#
        )));
        assert!(!has_arm64_mac_natives(&version(
            r#"{"name":"org.lwjgl:lwjgl:3.2.2"}"#
        )));
        assert!(!has_arm64_mac_natives(&version(
            r#"{"name":"org.lwjgl.lwjgl:lwjgl:2.9.4-nightly-20150209"}"#
        )));
        assert!(has_arm64_mac_natives(&version(
            r#"{"name":"org.lwjgl:lwjgl-glfw:3.3.1:natives-macos-arm64"}"#
        )));
    }

    #[test]
    fn windows_arm64_uses_native_when_natives_present_and_x64_otherwise() {
        let modern: crate::versions::VersionJson = serde_json::from_value(serde_json::json!({
            "id": "1.21.11",
            "mainClass": "net.minecraft.client.main.Main",
            "libraries": [
                {"name": "org.lwjgl:lwjgl:3.3.3:natives-windows-arm64"}
            ]
        }))
        .unwrap();
        let legacy: crate::versions::VersionJson = serde_json::from_value(serde_json::json!({
            "id": "1.16.5",
            "mainClass": "net.minecraft.client.main.Main",
            "libraries": [
                {"name": "org.lwjgl:lwjgl:3.2.2:natives-windows"}
            ]
        }))
        .unwrap();
        assert!(!needs_x64_for("windows", "arm64", &modern));
        assert!(needs_x64_for("windows", "arm64", &legacy));
        assert!(!needs_x64_for("windows", "x86_64", &legacy));
    }
}
