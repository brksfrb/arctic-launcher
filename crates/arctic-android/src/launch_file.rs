//! The launch file the Android runtime reads (android/native/runtime/arctic_runtime.c):
//! environment, JVM options, main class and game arguments, one per line.
//!
//! A desktop launch runs `java <args>`. On Android the JVM is created in-process through
//! `JNI_CreateJavaVM`, which takes VM options only, so this does what the `java` launcher
//! would: split the main class from the options and turn launcher-only forms (`-cp x`,
//! `--add-opens x`) into options the VM accepts.

use std::path::{Path, PathBuf};

/// Where the app unpacked its runtime.
#[derive(Debug, Clone)]
pub struct Runtime {
    /// The JDK (`lib/server/libjvm.so`, `lib/modules`).
    pub java_home: PathBuf,
    /// Our natives: `libglfw.so`, `libopenal.so`, and a folder of LWJGL natives per LWJGL
    /// version (`lwjgl-<version>/`: `liblwjgl*.so`, `libfreetype.so`).
    pub natives: PathBuf,
    /// The LWJGL natives this game uses ([`crate::lwjgl_natives`]); `None`: `natives` itself
    /// (an older runtime with one set, and the test harness).
    pub lwjgl: Option<PathBuf>,
    /// Our LWJGL 2 layer's folder ([`crate::LWJGL2_DIR`]) when the game uses LWJGL 2; `lwjgl`
    /// is then the same folder (LWJGL 2 loads `liblwjgl.so` and `libopenal.so` from it).
    pub lwjgl2: Option<PathBuf>,
    /// Our SDL3 build (`libSDL3.so`) when the game opens its window with SDL3 instead of GLFW
    /// (Minecraft 26.3 and newer). The runtime reads this option from the launch file too, to
    /// hand the surface and input to SDL (arctic_runtime_load_window).
    pub sdl: Option<PathBuf>,
    /// The game's temporary files.
    pub tmp_dir: PathBuf,
    /// Mesa's Gallium driver: `zink` (Vulkan, real phones) or `softpipe` (tests).
    pub gallium_driver: String,
    /// Make Mesa announce OpenGL 3.3 whatever the Vulkan driver lacks for it (a Settings
    /// switch): the game may run on a driver Zink rates lower, with glitches where a missing
    /// feature is really used.
    pub force_gl: bool,
}

/// Launcher options whose value is the next argument.
const TWO_PART: [&str; 12] = [
    "-cp",
    "-classpath",
    "--class-path",
    "-p",
    "--module-path",
    "--upgrade-module-path",
    "--add-modules",
    "--limit-modules",
    "--add-opens",
    "--add-exports",
    "--add-reads",
    "--patch-module",
];

/// Turns the desktop command line (everything after `java`) into the launch file's text.
pub fn launch_file(args: &[String], runtime: &Runtime) -> Result<String, String> {
    let mut opts: Vec<String> = Vec::new();
    let mut iter = args.iter();
    let mut main = None;
    while let Some(arg) = iter.next() {
        if let Some(&name) = TWO_PART.iter().find(|&&n| n == arg) {
            let value = iter
                .next()
                .ok_or_else(|| format!("{name} without a value"))?;
            opts.push(match name {
                // Our LWJGL 2 classes go first: they replace the Linux backend classes of the
                // same name in LWJGL's jar (android/lwjgl2).
                "-cp" | "-classpath" | "--class-path" => match &runtime.lwjgl2 {
                    Some(dir) => format!(
                        "-Djava.class.path={}/{}:{value}",
                        dir.display(),
                        crate::LWJGL2_JAR
                    ),
                    None => format!("-Djava.class.path={value}"),
                },
                "-p" | "--module-path" => format!("--module-path={value}"),
                _ => format!("{name}={value}"),
            });
        } else if arg.starts_with('-') {
            if arg.starts_with("-Djava.library.path=") {
                continue; // desktop natives; ours are set below
            }
            opts.push(arg.clone());
        } else {
            main = Some(arg.clone());
            break;
        }
    }
    let main = main.ok_or("no main class in the command line")?;
    let game: Vec<String> = iter.cloned().collect();

    let natives = &runtime.natives;
    let lwjgl = runtime.lwjgl.as_ref().unwrap_or(natives);
    // Paths inside the launch file are Android paths: always `/`, whatever the host builds it.
    let lib = |name: &str| format!("{}/{name}", natives.display());
    opts.extend([
        format!("-Djava.library.path={}", lwjgl.display()),
        format!("-Dorg.lwjgl.librarypath={}", lwjgl.display()),
        format!("-Dorg.lwjgl.glfw.libname={}", lib("libglfw.so")),
        // Our GLFW also answers LWJGL's glXGetProcAddress lookups (through Mesa's EGL).
        format!("-Dorg.lwjgl.opengl.libname={}", lib("libglfw.so")),
        // The FreeType LWJGL ships with that version: its bindings follow FreeType's API.
        format!(
            "-Dorg.lwjgl.freetype.libname={}/libfreetype.so",
            lwjgl.display()
        ),
        format!("-Dorg.lwjgl.openal.libname={}", lib("libopenal.so")),
        // No Vulkan loader for LWJGL, on purpose. Minecraft 26.x logs a warning when it can't
        // find libvulkan.so.1 and stays on OpenGL (Zink does use the phone's Vulkan driver, but
        // inside Mesa). If LWJGL could open a loader, Minecraft would also insist on the
        // shaderc, spvc and vma natives, and our GLFW has no Vulkan surface support anyway.
        // LWJGL compares its natives' SHA-1 with the one in the Mojang (x86_64) natives jar and
        // warns "Incompatible Java and native library versions"; ours are built from the same
        // sources but can never hash the same.
        "-Dorg.lwjgl.util.NoHashChecks=true".into(),
        "-Dorg.lwjgl.system.allocator=system".into(),
        // Android forbids exec'ing files from app storage, so the JDK's jspawnhelper can't
        // run; FORK execs the target program directly.
        "-Djdk.lang.Process.launchMechanism=FORK".into(),
        "--enable-native-access=ALL-UNNAMED".into(),
        format!("-Djava.io.tmpdir={}", runtime.tmp_dir.display()),
        // HotSpot's performance counters want a file in /tmp, which Android doesn't have.
        "-XX:-UsePerfData".into(),
    ]);

    if let Some(sdl) = &runtime.sdl {
        opts.push(format!("-Dorg.lwjgl.sdl.libname={}", sdl.display()));
    }

    if runtime.lwjgl2.is_some() {
        // LWJGL 2 and 1.8-era code reach for AWT (images, the clipboard); there is no display
        // for it here.
        opts.push("-Djava.awt.headless=true".into());
    }

    let mut out = String::new();
    push_line(&mut out, &runtime.java_home.display().to_string())?;
    // A desktop launch runs `java` with the game directory as its working directory. The
    // :game process starts in `/`, where mods' relative `config/` and log4j's `logs/` can't
    // be written, so the runtime changes into the game directory before it creates the VM.
    if let Some(i) = game.iter().position(|a| a == "--gameDir")
        && let Some(dir) = game.get(i + 1)
    {
        push_line(&mut out, &format!("--cwd {dir}"))?;
    }
    push_line(
        &mut out,
        &format!(
            "--env MESA_LOADER_DRIVER_OVERRIDE={}",
            runtime.gallium_driver
        ),
    )?;
    push_line(
        &mut out,
        &format!("--env GALLIUM_DRIVER={}", runtime.gallium_driver),
    )?;
    push_line(
        &mut out,
        &format!(
            "--env MESA_SHADER_CACHE_DIR={}/mesa",
            runtime.tmp_dir.display()
        ),
    )?;
    // Mesa's own messages (why Zink refused the phone's Vulkan driver, shader errors) go to
    // stderr, which is the game log. On Android they would go to logcat, where players can't
    // read them.
    push_line(&mut out, "--env MESA_LOG=file")?;
    // Not for LWJGL 2 games: "3.3" means the core profile, and they draw with fixed-function
    // OpenGL, which they get from any driver as it is (they ask for no version).
    if runtime.force_gl && runtime.lwjgl2.is_none() {
        push_line(&mut out, "--env MESA_GL_VERSION_OVERRIDE=3.3")?;
        push_line(&mut out, "--env MESA_GLSL_VERSION_OVERRIDE=330")?;
    }
    // The runtime checks the phone's Vulkan driver before a Zink start (arctic_vk_probe.c).
    push_line(
        &mut out,
        &format!("--env ARCTIC_GL_DRIVER={}", runtime.gallium_driver),
    )?;
    for o in &opts {
        push_line(&mut out, o)?;
    }
    push_line(&mut out, "--main")?;
    push_line(&mut out, &main)?;
    for a in &game {
        push_line(&mut out, a)?;
    }
    Ok(out)
}

fn push_line(out: &mut String, line: &str) -> Result<(), String> {
    if line.contains('\n') {
        return Err(format!("argument with a line break: {line:?}"));
    }
    out.push_str(line);
    out.push('\n');
    Ok(())
}

/// Writes the launch file next to the game log and returns its path.
pub fn write(args: &[String], runtime: &Runtime, dir: &Path) -> Result<PathBuf, String> {
    let text = launch_file(args, runtime)?;
    let path = dir.join("android-launch.txt");
    std::fs::write(&path, text).map_err(|e| format!("{}: {e}", path.display()))?;
    Ok(path)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn runtime() -> Runtime {
        Runtime {
            java_home: "/data/rt/jdk".into(),
            natives: "/data/rt/natives".into(),
            tmp_dir: "/data/tmp".into(),
            gallium_driver: "zink".into(),
            force_gl: false,
            lwjgl: None,
            lwjgl2: None,
            sdl: None,
        }
    }

    #[test]
    fn an_sdl_game_gets_its_sdl_library() {
        let args = strings(&["-cp", "/d/lwjgl-sdl-3.4.3.jar:/d/client.jar", "Main"]);
        assert!(
            !launch_file(&args, &runtime())
                .unwrap()
                .contains("sdl.libname")
        );
        let rt = Runtime {
            lwjgl: Some("/data/rt/natives/lwjgl-3.4.3".into()),
            sdl: Some("/data/rt/natives/lwjgl-3.4.3/libSDL3.so".into()),
            ..runtime()
        };
        let text = launch_file(&args, &rt).unwrap();
        let lines: Vec<&str> = text.lines().collect();
        assert!(lines.contains(&"-Dorg.lwjgl.sdl.libname=/data/rt/natives/lwjgl-3.4.3/libSDL3.so"));
        // OpenGL functions still come through our GLFW library's glXGetProcAddress.
        assert!(lines.contains(&"-Dorg.lwjgl.opengl.libname=/data/rt/natives/libglfw.so"));
    }

    #[test]
    fn an_lwjgl_2_game_gets_our_classes_first_and_no_forced_gl_version() {
        let args = strings(&["-cp", "/d/lwjgl-2.9.4.jar:/d/client.jar", "Main"]);
        let rt = Runtime {
            lwjgl: Some("/data/rt/natives/lwjgl-2".into()),
            lwjgl2: Some("/data/rt/natives/lwjgl-2".into()),
            force_gl: true,
            ..runtime()
        };
        let text = launch_file(&args, &rt).unwrap();
        let lines: Vec<&str> = text.lines().collect();
        assert!(lines.contains(
            &"-Djava.class.path=/data/rt/natives/lwjgl-2/arctic-lwjgl2.jar:/d/lwjgl-2.9.4.jar:/d/client.jar"
        ));
        // LWJGL 2 loads liblwjgl.so and libopenal.so from here.
        assert!(lines.contains(&"-Dorg.lwjgl.librarypath=/data/rt/natives/lwjgl-2"));
        assert!(lines.contains(&"-Djava.awt.headless=true"));
        assert!(!text.contains("MESA_GL_VERSION_OVERRIDE"));

        // The same switch does force the version for a newer game.
        let newer = Runtime {
            force_gl: true,
            ..runtime()
        };
        let text = launch_file(&args, &newer).unwrap();
        assert!(text.contains("--env MESA_GL_VERSION_OVERRIDE=3.3\n"));
        assert!(text.contains("-Djava.class.path=/d/lwjgl-2.9.4.jar:/d/client.jar\n"));
        assert!(!text.contains("java.awt.headless"));
    }

    fn strings(v: &[&str]) -> Vec<String> {
        v.iter().map(|s| s.to_string()).collect()
    }

    #[test]
    fn splits_options_main_class_and_game_arguments() {
        let args = strings(&[
            "-Xmx2G",
            "-Djava.library.path=/desktop/natives",
            "-cp",
            "/a.jar:/b.jar",
            "--add-opens",
            "java.base/java.lang=ALL-UNNAMED",
            "net.fabricmc.loader.impl.launch.knot.KnotClient",
            "--username",
            "Steve",
            "--gameDir",
            "/data/game dir",
        ]);
        let text = launch_file(&args, &runtime()).unwrap();
        let lines: Vec<&str> = text.lines().collect();
        assert_eq!(lines[0], "/data/rt/jdk");
        assert!(lines.contains(&"--env GALLIUM_DRIVER=zink"));
        assert!(lines.contains(&"--cwd /data/game dir"));
        assert!(lines.contains(&"--env MESA_LOG=file"));
        assert!(lines.contains(&"--env ARCTIC_GL_DRIVER=zink"));
        assert!(lines.contains(&"-XX:-UsePerfData"));
        assert!(!lines.iter().any(|l| l.contains("vulkan")));
        assert!(lines.contains(&"-Dorg.lwjgl.util.NoHashChecks=true"));
        assert!(lines.contains(&"-Djava.class.path=/a.jar:/b.jar"));
        assert!(lines.contains(&"--add-opens=java.base/java.lang=ALL-UNNAMED"));
        assert!(lines.contains(&"-Djava.library.path=/data/rt/natives"));
        assert!(!lines.contains(&"-Djava.library.path=/desktop/natives"));
        assert!(lines.contains(&"-Dorg.lwjgl.glfw.libname=/data/rt/natives/libglfw.so"));
        let main = lines.iter().position(|l| *l == "--main").unwrap();
        assert_eq!(
            lines[main + 1],
            "net.fabricmc.loader.impl.launch.knot.KnotClient"
        );
        assert_eq!(
            &lines[main + 2..],
            ["--username", "Steve", "--gameDir", "/data/game dir"]
        );
    }

    #[test]
    fn the_opengl_version_is_forced_only_when_asked() {
        let args = strings(&["Main"]);
        let normal = launch_file(&args, &runtime()).unwrap();
        assert!(!normal.contains("VERSION_OVERRIDE"));
        let forced = Runtime {
            force_gl: true,
            ..runtime()
        };
        let text = launch_file(&args, &forced).unwrap();
        assert!(text.contains("--env MESA_GL_VERSION_OVERRIDE=3.3\n"));
        assert!(text.contains("--env MESA_GLSL_VERSION_OVERRIDE=330\n"));
    }

    #[test]
    fn rejects_a_command_line_without_main_class() {
        assert!(launch_file(&strings(&["-Xmx1G", "-cp", "/a.jar"]), &runtime()).is_err());
        assert!(launch_file(&strings(&["-cp"]), &runtime()).is_err());
    }

    #[test]
    fn rejects_line_breaks_inside_arguments() {
        let args = strings(&["Main", "--title", "two\nlines"]);
        assert!(launch_file(&args, &runtime()).is_err());
    }
}
