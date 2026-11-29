# Arctic Launcher for Android: plan

Status: work in progress on `feat/android`. The current state is in "v0 status" at the end.

## Ground rules (from Burak)

- The Android support is first-party: our own code, built from upstream sources.
- We do not reuse anything from other Android launchers: no code, no assets, no forks, and
  no build scripts or patch sets from PojavLauncher, Zalith, Amethyst, QuestCraft and the
  like. We read only upstream projects' own docs.
- Libraries and frameworks are fine if they are popular, trusted and come from their
  official source (Google SDK/NDK, OpenJDK, Adoptium, LWJGL, Mesa, Kotlin, crates.io,
  Maven Central). We pin every version, verify its checksum or signature, and list it
  below. We don't use random GitHub binaries or blobs of unknown origin.
- We prefer permissive licenses (MIT, BSD, Apache-2.0, zlib). Any piece that can't be
  permissive is listed in [Non-permissive pieces](#non-permissive-pieces-burak-decides)
  with the options, so Burak can decide.
- We never bundle Mojang files. The app downloads the game from Mojang at runtime, like the
  desktop launcher does.

## How Java Minecraft can run on Android

A Java edition client needs five things that Android doesn't have.

| Need | Desktop | Android, our approach |
|---|---|---|
| A JVM | Mojang's runtime (glibc) | **OpenJDK built by us for bionic** (`aarch64-linux-android`), from the official [openjdk/mobile](https://github.com/openjdk/mobile) project. Since JDK-8370659 (Jan 2026) it compiles HotSpot (server VM, C1+C2) and the class libraries for Android with NDK r29. |
| LWJGL natives (`liblwjgl*.so`) | from Mojang's natives jars (glibc, x86_64 only on Linux) | **Built by us from LWJGL's official source** (tag 3.3.3, the version 1.21.x uses). The repo has its generated C code checked in, so the NDK compiles it directly. Only the native `.so` files are ours. The Java jars still come from Mojang at runtime. |
| A window and input (GLFW) | GLFW | **Our own `libglfw.so`**: the GLFW 3.3 C API that LWJGL calls, written from scratch on top of `ANativeWindow`, EGL and our touch/keyboard events. There is no upstream Android GLFW backend. |
| Desktop OpenGL (3.2+ core for 1.17+, legacy GL for 1.8.9) | the GPU driver | **Mesa's Zink** (OpenGL 4.x on Vulkan, MIT) built by us from mesa3d.org for Android with Mesa's own Android/NDK build path (`-Dplatforms=android -Dandroid-stub=true`). It runs on the phone's own Vulkan driver. ANGLE (BSD) only provides GLES, not desktop GL, so it doesn't fit. gl4es (MIT) stops at GL 2.1, so it can't run 1.17+. |
| Audio (OpenAL) | OpenAL Soft (LGPL) in Mojang's natives | v0: **none**. Minecraft logs "Error starting SoundSystem" and plays on muted. Later: our own small OpenAL 1.1 subset on AAudio, or OpenAL Soft under the LGPL (see below). |

How the game process runs:

1. The launcher activity (Kotlin) prepares a launch with **arctic-core** (Rust, through JNI):
   the account, Mojang's version manifest, libraries, assets, the Fabric loader, the Arctic
   Client and performance mods. This is the same code the desktop uses (`launch::prepare`).
2. It starts `GameActivity` in a separate `:game` process, so a game crash can't take the
   launcher down. That process loads our runtime with `dlopen(libjvm.so)` and calls
   `JNI_CreateJavaVM` with the JVM options from the `LaunchPlan`. Then it calls the main
   class with the game arguments.
3. LWJGL gets pointed at our natives through `-Dorg.lwjgl.librarypath`,
   `-Dorg.lwjgl.glfw.libname` and `-Dorg.lwjgl.opengl.libname`, and it uses the
   `system` allocator in place of jemalloc. GLFW's window is the activity's `SurfaceView`.
   GL comes from Mesa through EGL.
4. The runtime (JDK image, our natives and Mesa) ships inside the APK. On first start it is
   unpacked into the app's private files directory. Game files are downloaded into app
   storage.

Android forbids `execve` on app data files (since targetSdk 29), so the JVM runs
**in-process** through JNI rather than as a `java` child process. Loading `.so` files from
the app's own files directory is allowed.

## Minecraft versions

| Versions | Java | GL | Status / what's needed |
|---|---|---|---|
| 1.17 to 1.21.11 | 21 | 3.2 core | First target (v0: 1.21.x Fabric). Runs on our JDK. LWJGL 3.3.x natives built by us. |
| 26.1+ | 25 | 3.3+ core | Same path. Needs Java 25+, which our JDK (mobile `master`, feature 28-ea) meets. |
| 1.13 to 1.16.5 | 8 (runs on 17+) | 2.1+ / 3.2 | Vanilla and Fabric run on new Java. LWJGL 3.2.x natives (a second build at that tag). |
| 1.8.9 to 1.12.2 | 8 | legacy GL 1.x-2.1 | LWJGL **2**: no Android natives exist. We'd need our own LWJGL-2 API jar (Display/Keyboard/Mouse over our GLFW + LWJGL 3 GL bindings). Legacy Fabric (Polarium 1.8.9) runs on Java 17+. **Forge 1.8.9 (LaunchWrapper) needs Java 8**, which has no Android port. Arctic Client 1.8.9 on Forge would need either a Java 8 bionic port (jdk8u, a large patch set) or Arctic Client on Legacy Fabric. Burak decides. |

### Arctic and Polarium features

Parity rule: Arctic features behave the same on every platform unless there is a concrete
platform reason. The known platform reasons on Android:

- **Sodium / Iris / Polarium chunk renderers**: all use desktop GL 3.3-4.5 features. They
  run on Zink when the phone's Vulkan driver exposes what Zink needs (GL 4.x on recent
  Adreno, Mali and Xclipse drivers). Iris shaders are the heaviest and may be too slow or
  unsupported on older GPUs. Same mods and config. On devices where Zink reports less than
  GL 3.3, the launcher tells the user rather than silently changing mods.
- **Polarium GPU paths** (chest instancing and similar) depend on GL extensions. They
  already check capabilities at runtime, so they fall back the same way they do on weak
  desktop GPUs. No Android-specific code.
- **Window features** (maximize, high-performance GPU hint, `game_window.rs` X11 code,
  the watchdog's native stacks): desktop-only, not applicable. Android is always
  full-screen.
- **Voice chat** (`arctic-voice`, ALSA on Linux): needs an Android audio backend (AAudio,
  a part of the NDK) and the `RECORD_AUDIO` permission. That's later work. Until then, voice
  is shown as unavailable on Android.
- **Touch controls**: new, our own. It's an overlay in `GameActivity` that maps to GLFW
  key, mouse and scroll events (joystick, jump, sneak, attack/use, inventory, chat). A
  hardware keyboard and mouse pass straight through.
- **Mod jars that ship desktop natives** (e.g. a mod bundling an x86 `.so`) won't work.
  That's not new: the same is true on Apple Silicon or Linux ARM.

## App architecture

```
android/                      Gradle project (Kotlin, Android Gradle Plugin)
  app/                        the APK: launcher UI, GameActivity, touch overlay
  native/glfw/                our GLFW 3.3 API on ANativeWindow + EGL (C)
  native/runtime/             JNI glue that starts the JVM in the :game process (C)
  scripts/                    pinned, checksum-verified builds of the JDK, LWJGL and Mesa
crates/arctic-android/        Rust cdylib (JNI) over arctic-core: accounts, instances,
                              downloads, LaunchPlan, the same code as the desktop
```

- **Kotlin app shell vs Rust UI**: the UI is native Android (Kotlin, plain Android views,
  no Compose for now to keep the dependency list short). The desktop egui app isn't
  reused. Phones need touch-first layouts, the system back button and the soft keyboard.
- **arctic-core via JNI**: arctic-core already compiles for `aarch64-linux-android`
  unchanged (verified). `crates/arctic-android` is a thin JNI layer (the `jni` crate,
  MIT/Apache) that exposes JSON-in/JSON-out calls (`versions()`, `install(..)`,
  `prepare(..)`, `startMicrosoftLogin()`, ...). Everything else (version rules, library
  and asset downloads with SHA-1 checks, Fabric, the Arctic Client pack, performance mods,
  crash diagnostics) is the desktop code. uniffi would also work, but it adds a code
  generator and runtime for a dozen calls, so plain `jni` is simpler.
- **Microsoft sign-in**: arctic-core's existing **device-code flow**
  (`auth::microsoft::start_device_code`) works on Android as-is. It needs no redirect
  URI and no Azure change. The app shows the code and opens `microsoft.com/link` in the
  browser. Later we can add a one-tap flow: browser plus an app-link redirect
  (`msauth://com.arcticlauncher.android/<sig-hash>`), which needs Burak to add the
  Android platform to the Azure app registration. Tokens are stored by arctic-core in the
  app's private storage. Wrapping its key with the Android Keystore is a follow-up.
- **Offline accounts**: same rule as desktop (the `offline-accounts` feature). The debug
  APK enables it for testing.
- **Storage**: `DataDirs` points at `Context.getFilesDir()/arctic` (private, no storage
  permission). Sharing worlds, screenshots and mods with the user goes through the Storage
  Access Framework (later).
- **Minimum Android version**: API 32 (Android 12L), because openjdk/mobile targets that
  bionic (it uses `thr_current`). Going lower (API 26-31) needs more bionic patches in the
  JDK. That's possible later.
- **ABI**: `arm64-v8a` only. Every phone that can run this has a 64-bit ARM CPU.

## Non-permissive pieces (Burak decides)

| Piece | License | Why there is no permissive option | Options |
|---|---|---|---|
| OpenJDK (HotSpot + class library) | GPL-2.0 with Classpath Exception | Minecraft needs a full Java SE runtime. Every one (HotSpot, OpenJ9's class library, GraalVM CE) ships OpenJDK's class library under GPLv2+CE. | Ship it. The Classpath Exception means it doesn't affect our code. We must provide its source: the pinned openjdk/mobile commit plus our patches in `android/jdk/patches/`. Keep `legal/` notices in the APK. (The launcher itself is already GPL-3.0-or-later.) |
| Libraries inside the JDK (libpng, giflib, lcms2, harfbuzz, FreeType, zlib) | permissive (zlib, MIT, FTL) | n/a | Notices ship in the JDK's `legal/` directory, kept as-is. |
| OpenAL Soft (if we use it) | LGPL-2.1 | No permissive, maintained OpenAL implementation exists. | (a) No sound (v0). (b) Our own OpenAL 1.1 subset on AAudio, roughly 1-2k lines (what Minecraft uses: sources, buffers, listener, distance model). (c) OpenAL Soft as a separate `.so`: LGPL allows that, with notices, source offer and a replaceable library. **Recommendation: (b).** |
| Java 8 for Forge 1.8.9 (if wanted) | GPL-2.0 + CE | Same as OpenJDK above. | See the versions table. |

Every renderer piece is permissive: Mesa (MIT; Zink, the GLSL compiler, the EGL/GL frontends),
LWJGL (BSD-3), libffi (MIT), FreeType (FTL), our GLFW (ours).

## Dependencies (pinned, verified)

Build machine tools are needed only to build. Everything else ships in the APK.

| Dependency | Version | Ships | Source | Verification |
|---|---|---|---|---|
| Android NDK | r29 (29.0.14206865) | libc++_shared.so | https://dl.google.com/android/repository/android-ndk-r29-linux.zip | SHA-1 `87e2bb7e9be5d6a1c6cdf5ec40dd4e0c6d07c30b` (Google repository2-3.xml), SHA-256 `4abbbcdc842f3d4879206e9695d52709603e52dd68d3c1fff04b3b5e7a308ecf` |
| Android SDK build-tools | 36.0.0 | no | https://dl.google.com/android/repository/build-tools_r36_linux.zip | SHA-1 `b0b6376977657e8ad9b969bacf4093601da2c6fb`, SHA-256 `5d9ac77fb6ff43d9da518a337b4fcf8f9097113df531d99ccefe80ef7ce8250b` |
| Android platform | android-36 r02 | no (compile SDK) | https://dl.google.com/android/repository/platform-36_r02.zip | SHA-1 `2c1a80dd4d9f7d0e6dd336ec603d9b5c55a6f576`, SHA-256 `37607369a28c5b640b3a7998868d45898ebcb777565a0e85f9acf36f29631d2e` |
| Android platform-tools | 37.0.3 | no | https://dl.google.com/android/repository/platform-tools_r37.0.3-linux.zip | SHA-1 `e1579b288a7ae4e9bc28dedec6a154d78b3c04ed`, SHA-256 `214548146cadb2ca3508143d8a1d4be4c59de5bb837253e3ede89ed74cf450d1` |
| Android cmdline-tools | 16111833 | no | https://dl.google.com/android/repository/commandlinetools-linux-16111833_latest.zip | SHA-1 `e025545c62a8e64c7559119566a569fb1dec5f60`, SHA-256 `0877a1d048fe4a24efe2eff536ca4223f7adeb58648bb81909d33c446918cfa8` |
| OpenJDK (openjdk/mobile) | commit `c13417aa36f8f44755d0984b58aa735d0b41f233` (2026-11-04, feature 28-ea) | yes (JDK runtime) | https://github.com/openjdk/mobile | git commit hash. Our patches are in `android/jdk/patches/`. |
| Temurin JDK (boot JDK, x64) | 26.0.2.1+1 | no | https://github.com/adoptium/temurin26-binaries/releases/tag/jdk-26.0.2.1%2B1 | SHA-256 `451c12e68747bcfa2fb5a2c16b00483fedb9fa6d77bc962d30957f76ac17044d` (Adoptium API) + GPG signature by Adoptium key `3B04D753C9050D9A5D343F39843C48A565F8F04B` |
| GNU m4 | 1.4.19 | no | https://ftp.gnu.org/gnu/m4/m4-1.4.19.tar.xz | GPG signature (Eric Blake, GNU keyring), SHA-256 `63aede5c6d33b6d9b13511cd0be2cac046f2e70fd0a07aa9573a04a82783af96` |
| GNU autoconf | 2.72 | no | https://ftp.gnu.org/gnu/autoconf/autoconf-2.72.tar.gz | GPG signature (Zack Weinberg, GNU keyring), SHA-256 `afb181a76e1ee72832f6581c0eddf8df032b83e2e0239ef79ebedc4467d92d6e` |
| CUPS headers (JDK build needs `cups/*.h` only) | 2.4.14 | no (headers) | https://github.com/OpenPrinting/cups/releases/tag/v2.4.14 | SHA-256 `660288020dd6f79caf799811c4c1a3207a48689899ac2093959d70a3bdcb7699` (matches the GitHub release asset digest) |
| fontconfig headers (JDK build needs `fontconfig/*.h` only) | 2.15.0 | no (headers) | https://www.freedesktop.org/software/fontconfig/release/fontconfig-2.15.0.tar.xz | SHA-256 `63a0658d0e06e0fa886106452b58ef04f21f58202ea02a94c39de0d3335d7c0e` (matches Debian's `fontconfig_2.15.0-2.3.dsc`) |
| Rust target `aarch64-linux-android` | rustc 1.99.1 | yes (arctic-android .so) | rustup (static.rust-lang.org) | rustup's signed manifests |
| `jni` crate | see Cargo.lock | yes | crates.io | Cargo.lock checksum |

More rows (LWJGL, libffi, Mesa, Gradle, AGP, Kotlin) get added as each one comes in.
They are pinned the same way.

## v0 status

_Filled in at the end of the first session._
