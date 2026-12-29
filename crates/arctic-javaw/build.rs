//! Embeds the Arctic snowflake icon, Task Manager metadata ("Arctic Client"),
//! PerMonitorV2 DPI manifest, and NVIDIA/AMD dedicated GPU preference exports.

use std::path::PathBuf;

include!("../arctic-app/src/icon_raster.rs");

const ICO_SIZES: [u32; 5] = [16, 24, 32, 48, 64];

const MANIFEST: &str = r#"<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<assembly xmlns="urn:schemas-microsoft-com:asm.v1" manifestVersion="1.0"
          xmlns:asmv3="urn:schemas-microsoft-com:asm.v3">
  <asmv3:application>
    <asmv3:windowsSettings>
      <dpiAware xmlns="http://schemas.microsoft.com/SMI/2005/WindowsSettings">true/pm</dpiAware>
      <dpiAwareness xmlns="http://schemas.microsoft.com/SMI/2016/WindowsSettings">PerMonitorV2, PerMonitor</dpiAwareness>
      <longPathAware xmlns="http://schemas.microsoft.com/SMI/2016/WindowsSettings">true</longPathAware>
    </asmv3:windowsSettings>
  </asmv3:application>
</assembly>
"#;

fn main() {
    println!("cargo:rerun-if-changed=../arctic-app/src/icon_raster.rs");
    println!("cargo:rerun-if-changed=build.rs");
    if std::env::var("CARGO_CFG_TARGET_OS").as_deref() != Ok("windows") {
        return;
    }

    let msvc = std::env::var("CARGO_CFG_TARGET_ENV").as_deref() == Ok("msvc");
    for sym in [
        "NvOptimusEnablement",
        "AmdPowerXpressRequestHighPerformance",
    ] {
        if msvc {
            println!("cargo:rustc-link-arg-bins=/EXPORT:{sym},DATA");
        } else {
            println!("cargo:rustc-link-arg-bins=-Wl,--export={sym}");
        }
    }

    let out_dir = PathBuf::from(std::env::var("OUT_DIR").expect("OUT_DIR is set by cargo"));
    let ico = out_dir.join("arctic.ico");
    if let Err(e) = std::fs::write(&ico, ico_bytes(&ICO_SIZES, icon_frame)) {
        println!("cargo:warning=could not write icon: {e}");
        return;
    }

    let mut res = winresource::WindowsResource::new();
    res.set_icon(&ico.to_string_lossy());
    res.set_manifest(MANIFEST);
    res.set("ProductName", "Arctic Client");
    res.set("FileDescription", "Arctic Client");
    res.set("OriginalFilename", "javaw.exe");
    res.set("InternalName", "javaw");
    res.set("LegalCopyright", "GPL-3.0-or-later");

    println!("cargo:rerun-if-env-changed=ARCTIC_ALLOW_NO_ICON");
    if let Err(e) = res.compile() {
        if std::env::var("ARCTIC_ALLOW_NO_ICON").as_deref() == Ok("1") {
            println!("cargo:warning=could not embed exe icon: {e}");
        } else {
            panic!("could not embed arctic-javaw resources: {e}");
        }
    }
}

fn icon_frame(size: u32) -> Vec<u8> {
    bmp_entry(size)
}
