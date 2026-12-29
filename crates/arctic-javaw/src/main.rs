//! Minimal Windows `javaw.exe` launcher for Arctic Client.
//!
//! Loads `jli.dll` from the same `bin\` directory (or `..\jre\bin\jli.dll` on
//! Java 8 JDK layouts) and calls `JLI_Launch`, identical to OpenJDK's own
//! `javaw.exe`. Because the executable filename is `javaw.exe` while its PE
//! `FileDescription` is `"Arctic Client"` (with the Arctic snowflake icon),
//! Windows Task Manager displays "Arctic Client" in Processes while Discord
//! still recognizes `javaw.exe` running `net.minecraft.client.main.Main` as
//! Minecraft for game detection and playtime tracking.

#![cfg_attr(windows, windows_subsystem = "windows")]

#[cfg(windows)]
#[unsafe(no_mangle)]
pub static NvOptimusEnablement: u32 = 1;

#[cfg(windows)]
#[unsafe(no_mangle)]
pub static AmdPowerXpressRequestHighPerformance: i32 = 1;

#[cfg(not(windows))]
fn main() {
    eprintln!("arctic-javaw is only used on Windows");
    std::process::exit(1);
}

#[cfg(windows)]
fn main() {
    std::process::exit(win::run());
}

#[cfg(windows)]
mod win {
    use std::ffi::{CString, OsStr, c_char, c_int, c_void};
    use std::os::windows::ffi::OsStrExt;
    use std::path::{Path, PathBuf};
    use std::ptr;

    type HModule = *mut c_void;
    type FarProc = *const c_void;

    const CP_ACP: u32 = 0;

    type JliLaunchFn = unsafe extern "C" fn(
        argc: c_int,
        argv: *mut *mut c_char,
        jargc: c_int,
        jargv: *const *const c_char,
        appclassc: c_int,
        appclassv: *const *const c_char,
        fullversion: *const c_char,
        dotversion: *const c_char,
        pname: *const c_char,
        lname: *const c_char,
        javaargs: u8,
        cpwildcard: u8,
        javaw: u8,
        ergo: c_int,
    ) -> c_int;

    #[link(name = "kernel32")]
    unsafe extern "system" {
        fn SetDllDirectoryW(lp_path_name: *const u16) -> c_int;
        fn LoadLibraryW(lp_lib_file_name: *const u16) -> HModule;
        fn GetProcAddress(h_module: HModule, lp_proc_name: *const c_char) -> FarProc;
        fn GetCommandLineW() -> *const u16;
        fn WideCharToMultiByte(
            code_page: u32,
            dw_flags: u32,
            lp_wide_char_str: *const u16,
            cch_wide_char: c_int,
            lp_multi_byte_str: *mut c_char,
            cb_multi_byte: c_int,
            lp_default_char: *const c_char,
            lp_used_default_char: *mut c_int,
        ) -> c_int;
        fn LocalFree(h_mem: *mut c_void) -> *mut c_void;
    }

    #[link(name = "shell32")]
    unsafe extern "system" {
        fn CommandLineToArgvW(lp_cmd_line: *const u16, p_num_args: *mut c_int) -> *mut *mut u16;
    }

    fn to_wide_null(s: &OsStr) -> Vec<u16> {
        s.encode_wide().chain(std::iter::once(0)).collect()
    }

    unsafe fn wide_ptr_to_ansi(w: *const u16) -> CString {
        if w.is_null() {
            return CString::default();
        }
        let needed = unsafe {
            WideCharToMultiByte(CP_ACP, 0, w, -1, ptr::null_mut(), 0, ptr::null(), ptr::null_mut())
        };
        if needed <= 1 {
            return CString::default();
        }
        let mut buf = vec![0u8; needed as usize];
        let written = unsafe {
            WideCharToMultiByte(
                CP_ACP,
                0,
                w,
                -1,
                buf.as_mut_ptr().cast::<c_char>(),
                needed,
                ptr::null(),
                ptr::null_mut(),
            )
        };
        if written <= 1 {
            return CString::default();
        }
        // Strip trailing NUL (and any embedded NULs, though ANSI from Win32 won't have them).
        if let Some(pos) = buf.iter().position(|&b| b == 0) {
            buf.truncate(pos);
        }
        CString::new(buf).unwrap_or_default()
    }

    fn find_jli(exe_dir: &Path) -> Option<(PathBuf, PathBuf)> {
        let direct = exe_dir.join("jli.dll");
        if direct.is_file() {
            return Some((exe_dir.to_path_buf(), direct));
        }
        if let Some(parent) = exe_dir.parent() {
            let jre_bin = parent.join("jre").join("bin");
            let jre_jli = jre_bin.join("jli.dll");
            if jre_jli.is_file() {
                return Some((jre_bin, jre_jli));
            }
        }
        None
    }

    pub fn run() -> i32 {
        let Ok(exe) = std::env::current_exe() else {
            return 1;
        };
        let Some(exe_dir) = exe.parent() else {
            return 1;
        };
        let Some((jli_dir, jli_path)) = find_jli(exe_dir) else {
            return 2;
        };

        let jli_dir_w = to_wide_null(jli_dir.as_os_str());
        let jli_path_w = to_wide_null(jli_path.as_os_str());

        unsafe {
            // If Software OpenGL (Mesa3D) is enabled for this instance, preload Mesa's
            // libgallium_wgl.dll and opengl32.dll BEFORE JLI_Launch so GLFW's later
            // LoadLibraryA("opengl32.dll") reuses Mesa instead of System32's opengl32.dll.
            if let Some(mesa_dir) = std::env::var_os("ARCTIC_MESA_DIR") {
                let mesa = PathBuf::from(&mesa_dir);
                let mesa_dir_w = to_wide_null(mesa.as_os_str());
                SetDllDirectoryW(mesa_dir_w.as_ptr());
                for dll in ["libgallium_wgl.dll", "opengl32.dll"] {
                    let dll_path = mesa.join(dll);
                    if dll_path.is_file() {
                        let dll_w = to_wide_null(dll_path.as_os_str());
                        let _ = LoadLibraryW(dll_w.as_ptr());
                    }
                }
            }
            SetDllDirectoryW(jli_dir_w.as_ptr());
            let module = LoadLibraryW(jli_path_w.as_ptr());
            if module.is_null() {
                return 3;
            }
            let sym = CString::new("JLI_Launch").unwrap();
            let proc = GetProcAddress(module, sym.as_ptr());
            if proc.is_null() {
                return 4;
            }
            let jli_launch: JliLaunchFn = std::mem::transmute(proc);

            let cmdline = GetCommandLineW();
            let mut argc: c_int = 0;
            let argv_w = CommandLineToArgvW(cmdline, &mut argc);
            if argv_w.is_null() || argc <= 0 {
                return 5;
            }

            let mut owned_args: Vec<CString> = Vec::with_capacity(argc as usize);
            for i in 0..(argc as usize) {
                let arg_ptr = *argv_w.add(i);
                owned_args.push(wide_ptr_to_ansi(arg_ptr));
            }
            LocalFree(argv_w.cast::<c_void>());

            let mut argv_ptrs: Vec<*mut c_char> = owned_args
                .iter()
                .map(|s| s.as_ptr().cast_mut())
                .collect();
            argv_ptrs.push(ptr::null_mut());

            let fullversion = CString::new("0.0.0").unwrap();
            let dotversion = CString::new("0.0").unwrap();
            let pname = CString::new("javaw").unwrap();
            let lname = CString::new("openjdk").unwrap();

            jli_launch(
                argc,
                argv_ptrs.as_mut_ptr(),
                0,
                ptr::null(),
                0,
                ptr::null(),
                fullversion.as_ptr(),
                dotversion.as_ptr(),
                pname.as_ptr(),
                lname.as_ptr(),
                0, // javaargs = JNI_FALSE
                1, // cpwildcard = JNI_TRUE
                1, // javaw = JNI_TRUE
                0, // ergo = 0
            )
        }
    }
}
