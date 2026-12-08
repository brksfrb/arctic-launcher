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
| LWJGL natives (`liblwjgl*.so`) | from Mojang's natives jars (glibc, x86_64 only on Linux) | **Built by us from LWJGL's official source** (tag 3.4.1, the version Minecraft 26.x uses; a `liblwjgl.so` must match the Java jars' LWJGL version, since 3.4 added JNI functions such as `LibFFI.ffi_get_closure_size`. 1.21.x's 3.3.3 needs a second build at that tag). The repo has its generated C code checked in, so the NDK compiles it directly. Only the native `.so` files are ours. The Java jars still come from Mojang at runtime. |
| A window and input (GLFW) | GLFW | **Our own `libglfw.so`**: the GLFW 3.3 C API that LWJGL calls, written from scratch on top of `ANativeWindow`, EGL and our touch/keyboard events. There is no upstream Android GLFW backend. |
| Desktop OpenGL (3.2+ core for 1.17+, legacy GL for 1.8.9) | the GPU driver | **Mesa's Zink** (OpenGL 4.x on Vulkan, MIT), built by us from the signed mesa3d.org release with the NDK. It runs on the phone's own Vulkan driver, and softpipe is the CPU fallback used in tests. Mesa is built as "Linux on bionic" with EGL's surfaceless platform: Mesa's Android platform needs gralloc/`libhardware`, which apps can't load. One small patch lets Mesa's EGL hand out desktop GL on Android. ANGLE (BSD) only provides GLES, not desktop GL, so it doesn't fit. gl4es (MIT) stops at GL 2.1, so it can't run 1.17+. |
| Audio (OpenAL) | OpenAL Soft (LGPL) in Mojang's natives | **Our own OpenAL 1.1** (`android/native/openal`), written from the OpenAL 1.1 spec on AAudio. It has sources, buffers, queues, pitch, looping, distance attenuation and stereo panning. Minecraft won't start without OpenAL (it was the first crash), so "no sound" isn't an option. |

How the game process runs:

1. The launcher activity (Kotlin) prepares a launch with **arctic-core** (Rust, through JNI):
   the account, Mojang's version manifest, libraries, assets, the Fabric loader, the Arctic
   Client and performance mods. This is the same code the desktop uses (`launch::prepare`).
2. It starts `GameActivity` in a separate `:game` process, so a game crash can't take the
   launcher down. That process loads our runtime with `dlopen(libjvm.so)` and calls
   `JNI_CreateJavaVM` with the JVM options from the `LaunchPlan`. Then it calls the main
   class with the game arguments.
3. LWJGL gets pointed at our natives through `-Dorg.lwjgl.librarypath`,
   `-Dorg.lwjgl.glfw.libname`, `-Dorg.lwjgl.opengl.libname` and
   `-Dorg.lwjgl.openal.libname`, and it uses the `system` allocator in place of jemalloc.
   GL comes from Mesa through EGL: our GLFW makes a pbuffer the default framebuffer.
   `glfwSwapBuffers` reads each frame straight into the `SurfaceView`'s buffer, and the
   compositor flips and scales it, which allows a render scale below native resolution.
   A zero-copy path (Zink rendering into `AHardwareBuffer`s) is the main performance
   follow-up.
4. The runtime (JDK image, our natives and Mesa) ships inside the APK. On first start it is
   unpacked into the app's private files directory. Game files are downloaded into app
   storage.

Android forbids `execve` on app data files (since targetSdk 29), so the JVM runs
**in-process** through JNI rather than as a `java` child process. Loading `.so` files from
the app's own files directory is allowed.

## Minecraft versions

| Versions | Java | GL | Status |
|---|---|---|---|
| 26.3 | 25 | 3.3 core | Starts (2026-12-08, on the tablet). Window and input through **SDL3** (upstream SDL 3.4.14 with our video driver, `android/sdl`), LWJGL 3.4.3, and the shader libraries its renderer needs even on OpenGL: shaderc and SPIRV-Cross. Newer versions: as soon as they use a LWJGL we have natives of. |
| 26.1 to 26.2 | 25 | 3.3 core | Starts. LWJGL 3.4.1 natives built by us. |
| 1.19 to 1.21.11 | 17/21 | 3.2 core | Starts. LWJGL 3.3.1 (1.19-1.20.1), 3.3.2 (1.20.2-1.20.4) and 3.3.3 (1.20.5-1.21.x) natives built by us. |
| 1.14 to 1.18.2 | 8/16/17 | 2.1+ / 3.2 core | Starts (1.16.5 tested). LWJGL 3.2.2 natives built by us (with dyncall 1.0). |
| 1.13 | 8 | 2.1+ | **Not offered**: LWJGL 3.1.6/3.2.1, a set we don't build. |
| 1.8 to 1.12.2 | 8 | legacy GL 1.x-2.1 | Starts (1.8.9 tested) through **our LWJGL 2 layer** (`android/lwjgl2`, below), on Legacy Fabric with the Arctic Client and Polarium. **Forge 1.8.9 (LaunchWrapper) needs Java 8**, which has no Android port: Forge instances aren't offered. |

Every version runs on our one JDK, openjdk/mobile `master` (an **early-access JDK 28**, because
that is where the Android port lives): Minecraft 1.8.9, 1.21.11 and 26.2 with Fabric and the
Arctic Client reached their title screens on it in the test harness. For releases, the plan is
to port our patches plus the mobile project's Android build changes to **jdk25u** (the current
LTS, which 26.x requires anyway).

### LWJGL 2 (Minecraft 1.12.2 and older)

LWJGL 2 has no Android port, and its window code is X11. LWJGL 2 picks its backend by
`os.name`, which is `Linux` on our JDK, so we keep LWJGL 2's own jar (from Mojang or Legacy
Fabric at runtime, as on desktop) and put a small jar of ours ahead of it on the classpath
with the three Linux backend classes replaced:

- `org.lwjgl.opengl.LinuxDisplay`: the window, keyboard and mouse, over our GLFW (the same
  surface, touch controls and input path as the newer versions). `Display`, `Keyboard` and
  `Mouse` stay LWJGL's own code.
- `org.lwjgl.opengl.LinuxContextImplementation`: the OpenGL context our GLFW made. No version
  is asked for, so Mesa gives its compatibility profile (fixed-function GL for 1.8.9).
- `org.lwjgl.LinuxSysImplementation`: time and "no clipboard", without AWT.

The natives (`natives/lwjgl-2/liblwjgl.so`) are ours as well. LWJGL 2's OpenGL classes look
every function up by name and pass its address to a native that only makes the call, so those
2,200 natives are generated from the methods LWJGL's jar declares (`gen/GenStubs.java`); the
two dozen that don't pass their arguments straight on (shader sources, string lists, OpenAL
names by value) are written by hand from LWJGL 2's templates. OpenAL calls go to our OpenAL,
which LWJGL 2's own `AL.create` finds next to the library.

These versions also load every texture through `BufferedImage` and `ImageIO`, and the Android
port of OpenJDK leaves AWT out entirely. Patch 0007 builds java.desktop's headless AWT and
Java 2D (classes and native libraries) for Android the way a Linux headless-only JDK has
them; patch 0008 gives AWT's logical fonts the files in `/system/fonts`, since Android has no
fontconfig (the Arctic Client's smooth font on 1.8.9 uses `java.awt.Font`).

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
- **Minimum Android version**: API 29 (Android 10). Every native lib is built against the NDK
  API 29 stubs, and none has an undefined symbol above API 29 (checked with `llvm-nm -D`
  against the NDK's API 29 `libc.so` etc.). The JDK's `Thread::_thr_current` is HotSpot's own
  TLS, not a bionic symbol, so it doesn't limit the API level. Weak optional symbols
  (`copy_file_range`, `collector_func_load`) are null on older Android and unused. libffi in
  `liblwjgl.so` falls back to its non-memfd closure path, since `memfd_create` is API 30.
  Not run on API 29-31 yet: only the symbol check was done; the qemu harness uses Android 15.
- **ABI**: `arm64-v8a` only. Every phone that can run this has a 64-bit ARM CPU.

## Non-permissive pieces (Burak decides)

| Piece | License | Why there is no permissive option | Options |
|---|---|---|---|
| OpenJDK (HotSpot + class library) | GPL-2.0 with Classpath Exception | Minecraft needs a full Java SE runtime. Every one (HotSpot, OpenJ9's class library, GraalVM CE) ships OpenJDK's class library under GPLv2+CE. | Ship it. The Classpath Exception means it doesn't affect our code. We must provide its source: the pinned openjdk/mobile commit plus our patches in `android/jdk/patches/`. Keep `legal/` notices in the APK. (The launcher itself is already GPL-3.0-or-later.) |
| Libraries inside the JDK (libpng, giflib, lcms2, harfbuzz, FreeType, zlib) | permissive (zlib, MIT, FTL) | n/a | Notices ship in the JDK's `legal/` directory, kept as-is. |
| OpenAL | ours (no LGPL code) | n/a: we wrote our own (see above) | If a feature needs OpenAL Soft (HRTF, EFX reverb), it could ship as a separate LGPL `.so` with notices and a source offer. That isn't needed today. |
| Mesa | MIT (a few files under other permissive licenses, listed in `docs/license.rst`) | n/a, permissive | The license file ships in the runtime's `legal/`. |
| GNU m4, autoconf, bison, flex, qemu | GPL | Build/test tools only. They never ship. | n/a |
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

| LWJGL (sources for our natives) | tag 3.4.1, commit `b800ccffab14396fc529ddb6c931b7c5c5226763` | yes (`liblwjgl*.so`) | https://github.com/LWJGL/lwjgl3 | git commit hash (checked by `build-lwjgl-natives.sh`) |
| libffi (linked into `liblwjgl.so`) | 3.5.2 (the version LWJGL 3.4.0+ links; 3.5 added `ffi_get_closure_size`) | yes | https://github.com/libffi/libffi/releases/tag/v3.5.2 | SHA-256 `f3a3082a23b37c293a4fcd1053147b371f2ff91fa7ea1b2a52e335676bac82dc` (equal to the digest GitHub shows for the release asset) |
| FreeType | 2.13.2 | yes (`libfreetype.so`, FTL license) | https://download.savannah.gnu.org/releases/freetype/freetype-2.13.2.tar.xz | GPG signature (Werner Lemberg, `E30674707856409FF1948010BE6C3AAC63AD8E3F`), SHA-256 `12991c4e55c506dd7f9b765933e62fd2be2e06d421505d7950a132e4f1bb484d` |
| LWJGL 3.3.1, 3.3.2, 3.3.3 (sources for our natives, Minecraft 1.19-1.21.x) | tags 3.3.1 `ad602750ad87939276d1889b28a757061e90715b`, 3.3.2 `4f9767cd5eb87c0e682ec5107b3601bc409d93a9`, 3.3.3 `f0ec1437a6149dae00eaa27c47268e5e4efb129f` | yes (`natives/lwjgl-3.3.x/`) | https://github.com/LWJGL/lwjgl3 | git commit hashes (checked by `build-lwjgl-natives.sh`) |
| libffi for the 3.3.x sets | 3.4.8 | yes | https://github.com/libffi/libffi/releases/tag/v3.4.8 | SHA-256 `bc9842a18898bfacb0ed1252c4febcc7e78fa139fd27fdc7a3e30d9d9356119b` |
| LWJGL 3.2.2 (sources for our natives, Minecraft 1.14-1.18.2) | tag 3.2.2, commit `330c01908605ac1b87194b36c2902d605a45e182` | yes (`natives/lwjgl-3.2.2/`) | https://github.com/LWJGL/lwjgl3 | git commit hash |
| dyncall (linked into the 3.2.2 `liblwjgl.so`; ISC license) | 1.0 | yes | https://www.dyncall.org/r1.0/dyncall-1.0.tar.gz | SHA-256 `d1b6d9753d67dcd4d9ea0708ed4a3018fb5bfc1eca5f37537fba2bc4f90748f2` (equal to dyncall.org's `r1.0/SHA256` file) |
| LWJGL 2.9.4 jar (build time only: our LWJGL 2 classes compile against it and the native stubs are generated from its method declarations) | 2.9.4-nightly-20150209 | no | https://libraries.minecraft.net (Mojang's library server) | SHA-256 `833e721817f70d1445eec13d8ce5a86e12af70efac5014356302e2bbc68b3fe2`; SHA-1 `697517568c68e78ae0b4544145af031c81082dfe` as in Mojang's 1.8.9 version file |
| LWJGL 3.4.3 set (Minecraft 26.3's LWJGL) | tag 3.4.3, commit `30fac9b95f99cda97312232be25ba55297bf9951` | yes (`natives/lwjgl-3.4.3/`) | https://github.com/LWJGL/lwjgl3 | git commit hash |
| libffi for the 3.4.3 set | 3.8.0 (LWJGL 3.4.3's) | yes | https://github.com/libffi/libffi/releases/tag/v3.8.0 | SHA-256 `7da3e2d9a171eb0a038f592ecad3ff2bb2550f3496d87b3b29ad0cf4430c0db4` (equal to GitHub's digest for the asset) |
| FreeType for the 3.4.3 set | 2.15.0 (Minecraft 26.3's lwjgl-freetype is Mojang's `3.4.3-mojang-2.15.0`) | yes | https://download.savannah.gnu.org/releases/freetype/freetype-2.15.0.tar.xz | GPG signature (Werner Lemberg, `E30674707856409FF1948010BE6C3AAC63AD8E3F`), SHA-256 `93cd47eb719c325107f2d3cf087d06299e944c3b48a40b55537302304dea1dd5` |
| SDL3 (Minecraft 26.3+: window, input, clipboard) | 3.4.14 (LWJGL 3.4.3's: its `libSDL3.so.git` names this release's commit `147a8ee3`) | yes (`natives/lwjgl-3.4.3/libSDL3.so`, zlib license), with our video driver `android/sdl/SDL_arcticvideo.c` and one patch | https://www.libsdl.org/release/SDL3-3.4.14.tar.gz | GPG signature (Sam Lantinga, key `30A59377A7763BE6`), SHA-256 `30d4aa2b3037718142b32dffd4e72f917ebb6cc5227150e7bb9c45efb2153aeb` |
| shaderc (Minecraft 26.3+ compiles its shaders to SPIR-V) | v2026.3, commit `2c8cae778eec0283b44acbe7ed1a386865d78799` (LWJGL 3.4.3's `libshaderc.so.git`) | yes (`libshaderc.so`, Apache-2.0) | https://github.com/google/shaderc | SHA-256 of the commit's tarball `e6d6492a363cdef271e466f67cae3ad0d48f7e748491b8e2fe51424c08e391ad` |
| glslang, SPIRV-Tools, SPIRV-Headers (inside `libshaderc.so`) | commits `168d452a…`, `b707790a…`, `29981f65…`: the ones that shaderc release pins in its `DEPS` | yes (BSD-3/MIT/Apache-2.0 files in glslang, Apache-2.0, MIT) | https://github.com/KhronosGroup | SHA-256 `c167b2474af06cbab93abae8249efaf88fb79a09f30488e2a24d399e4258ce7a`, `05d8af89737bde57571c48dbd36714c9f520a69623e14de72c3be6b600e277d6`, `232899f1ad4104fb5bc377b94596c7621575eee62ad9a9e8f929b63a7dd8a7ad` |
| SPIRV-Cross (Minecraft 26.3+ on OpenGL: SPIR-V back to GLSL) | commit `6c09849fe88c48eaed08413aa022aaa136a3a057` (LWJGL 3.4.3's `libspirv-cross.so.git`) | yes (`libspirv-cross.so`, Apache-2.0 or MIT) | https://github.com/KhronosGroup/SPIRV-Cross | SHA-256 `b81b9956289950570953738e666a031ca32ff64e4fc925eba89f227c42109518` |
| Mesa | 26.3.1 | yes (`libEGL_mesa.so`, `libgallium-26.3.1.so`) | https://archive.mesa3d.org/mesa-26.3.1.tar.xz | GPG signature (Dylan Baker, `71C4B75620BC75708B4BDB254C95FAAB3EB073EC`), SHA-256 `4e4e438eac7b840a9383988cbb7c08dad8041da544b9319fc26d319fa7348961` (matches docs.mesa3d.org release notes) |
| libdrm (static, inside Mesa) | 2.4.133 | yes | https://dri.freedesktop.org/libdrm/libdrm-2.4.133.tar.xz (Mesa's meson wrap) | SHA-256 `fc68f9d0ba2ea63c9432a299e14fea09fad7a8a66e8039fcd7802ca59f77b4f5` (checked by meson) |
| meson, mako, markupsafe, packaging, pyyaml | 1.9.1, 1.3.10, 3.0.3, 25.0, 6.0.3 | no (Mesa build) | PyPI wheels | `pip --require-hashes`: `f824ab77…`, `baef24a5…`, `ccfcd093…`, `29572ef2…`, `0f29edc4…` |
| GNU bison | 3.8.2 | no | https://ftp.gnu.org/gnu/bison/bison-3.8.2.tar.xz | GPG signature (Akim Demaille), SHA-256 `9bba0214ccf7f1079c5d59210045227bcf619519840ebfa80cd3849cff5a5bf2` |
| flex | 2.6.4 | no | https://github.com/westes/flex/releases/tag/v2.6.4 | GPG signature (Will Estes, `56C67868E93390AA1039AD1CE4B29C8D64885307`), SHA-256 `e87aae032bf07c26f85ac0ed3250998c37621d95f8bd748b31f15b33c45ee995` |
| Gradle | 9.9.3 | no | https://services.gradle.org/distributions/gradle-9.9.3-bin.zip | SHA-256 `4f2135b741f272acc88c168a52202a0a63fceee0cd61ee753da79694cd2b1e4b` (pinned in `gradle-wrapper.properties`). The wrapper jar is `621008af…`, matching Gradle's published checksum. |
| Android Gradle Plugin (built-in Kotlin, KGP 2.2.10) | 9.5.3 | no | Google Maven | `android/gradle/verification-metadata.xml` pins SHA-256 of every Gradle artifact (Gradle dependency verification) |
| Kotlin stdlib | 2.4.21 / 2.2.10 | yes (in classes.dex) | Maven Central | verification-metadata.xml |
| rustls-platform-verifier (JVM part) | org.rustls:rustls-platform-verifier 0.2.0 | yes | the rustls project's Maven folder: https://github.com/rustls/rustls-platform-verifier/tree/maven-archive (Gradle repo restricted to group `org.rustls`) | SHA-256 `aa021794230fbc2f0be355999e2cf67398dd563de066a2e17001ffbd0b69101b` (verification-metadata). SHA-1 matches the project's published `.aar.sha1` (`28b6b316…`). |
| qemu (test harness only) | 11.1.3 | no | https://download.qemu.org/qemu-11.1.3.tar.xz | GPG signature (Michael Roth, `CEACC9E15534EBABB82D3FA03353C9CEF108B584`), SHA-256 `5a8289c7940dc77d3873c81a6c29ba3afe1446fc9d36e77fa1658cdbecb84b22` |
| AOSP system image (test harness only: bionic libc/linker to run arm64 code under qemu) | android-35 default arm64-v8a r02 | no | https://dl.google.com/android/repository/sys-img/android/arm64-v8a-35_r02.zip | SHA-1 `2026a06409db630b56711afdbffb457c1dbaed49` (Google sys-img2-3.xml), SHA-256 `1e6ae4fca6449c07278a333311f0ef29c5101d1e3e18ba48fbe9bd2dc5006926` |

Everything a game needs from Mojang (client jar, libraries including LWJGL's Java jars,
assets) and the loaders and mods (Fabric, Modrinth) is downloaded at runtime by arctic-core,
exactly as on desktop. None of it is in the APK.

## Building

```
export ANDROID_HOME=~/android-sdk                       # SDK + NDK r29 (table above)
android/scripts/build-jdk.sh      <work>/jdk            # ~25 min on 16 cores
android/scripts/build-lwjgl-natives.sh <work>/lwjgl-3.4.1 <out>/lwjgl/3.4.1 3.4.1
PATH=<meson/mako/bison/flex>:$PATH android/scripts/build-mesa.sh <work>/mesa <out>/mesa
android/scripts/build-lwjgl-natives.sh <work>/lwjgl-3.3.3 <out>/lwjgl/3.3.3 3.3.3   # one per version
android/scripts/build-arctic-natives.sh <out>/arctic    # our GLFW, OpenAL, runtime glue
android/scripts/build-lwjgl2.sh <work>/lwjgl2 <out>/arctic <out>/lwjgl2   # our LWJGL 2 layer
ARCTIC_MSA_CLIENT_ID=... android/scripts/build-core.sh [--offline-accounts]
android/scripts/package-runtime.sh <jdk-image> <out>/lwjgl <out>/mesa <out>/arctic <libarctic_android.so> <out>/lwjgl2
cd android && ./gradlew assembleDebug
```

The scripts ran as committed (`build-jdk.sh` end to end in the third session, before patches
0007 and 0008 and `--enable-headless-only` were added to it; those were applied to that tree
and built with `make ENABLE_HEADLESS_ONLY=true images`).
`android/scripts/qemu-run.sh` starts a prepared game in the test harness.

## v0 status (first session, 2026-11-29)

Built on ovh1: `/home/claude/android-out/arctic-debug.apk` (debug-signed, arm64-v8a,
minSdk 29, 55 MB: the runtime zip is 42 MB, JDK 114 MB unpacked).

**There is no arm64 phone or KVM on ovh1, so nothing here has run on a real device.** We
verified it with a harness instead: `qemu-aarch64` user mode runs our arm64 binaries against
the bionic libc/linker and system libraries from Google's own Android 15 arm64 system image.

| What | How it was checked | Result |
|---|---|---|
| OpenJDK 28-ea for Android (HotSpot server, C1/C2) | `arctic_run_test` (our JNI launcher) under qemu, on the trimmed runtime that ships | Java runs, JIT active, TLS classes load |
| Mesa EGL + our GLFW | GL test under qemu (softpipe) | GL 3.3 core context and the expected pixel color |
| **Minecraft 1.21.11 + Fabric 0.20.1 + Arctic Client + Sodium/Lithium/etc.** | launch file from arctic-core's real `launch::prepare`, run under qemu with softpipe | Fabric, mixins and the Arctic agent load; the window and GL come up ("OpenGL Renderer: softpipe, 3.3 Core, Mesa 26.3.1"); our OpenAL starts; resources load and the **Arctic Client title screen renders** (frame 20 dumped, about 10 minutes after start under emulation). A world was not entered: softpipe under qemu takes seconds per frame. |
| `libarctic_android.so` (arm64) through JNI | Java harness under qemu with our JVM | `init`, `account`, `addOffline` and `versions` (from cache) work. `prepare` writes the same launch plan as the desktop code. Network can't be tested under qemu (no Android DNS daemon, no ART for the certificate verifier). |
| APK | `apksigner verify`, `zipalign -c -P 16`, `aapt2 dump badging`, dexdump | Valid. All `.so` files use 16 KB pages (Android 15+). |
| Our OpenAL | C test under qemu | Context opens in 4 ms even though AAudio never answers there; a 0.5 s buffer stops at 0.52 s; a 3-buffer stream is processed and unqueued correctly |
| Desktop checks (Linux) | `cargo fmt --all --check`, `cargo clippy --workspace --all-targets --locked -- -D warnings`, `cargo test --workspace --no-fail-fast --locked` | all pass (1069 tests); Windows/macOS run in the PR's CI |

## Second session (2026-12-01)

- **Launcher UI**: the desktop's sidebar and pages in the same look (colors, cards, snowflake,
  DejaVu fonts and texts from `crates/arctic-app/locales`, in the device's language): Play,
  Instances (create Vanilla/Fabric, delete), Accounts (Microsoft device code with copy/open
  browser, offline in test builds, switch, remove), Logs (launcher log, each game's output,
  latest.log, crash reports, Android's log of a crashed game; level filter, search, copy, save
  through the system's file picker), Settings (renderer, render scale, OpenGL override,
  memory, device). Touch sizes: 48 dp and up. A sidebar from 600 dp wide, a bottom bar below.
  The desktop UI is egui, not a webview, so it can't be reused as-is: the Android screens are
  Kotlin views over `crates/arctic-android/src/api.rs`, which calls the same arctic-core code
  (accounts, instances, versions, launch preparation, the desktop's log parser).
- **Game logs**: the game's stdout/stderr (and Mesa's messages) go to `logs/game-<instance>.log`
  as on desktop, with `<log>.exit` holding the exit code. A game whose process vanished
  without one gets Android's log saved next to it.
- **Zink**: before a Zink start the runtime logs the Vulkan GPU, driver, features and the
  extensions Zink uses. When the driver offers a lower OpenGL than the game asks for (common
  on Mali, which has no geometry shaders), our GLFW logs what it offers and the launcher
  starts the game once more with `MESA_GL_VERSION_OVERRIDE=3.3`, and keeps that on for the
  device (Settings can turn it off).
- **Versions**: natives are now per LWJGL version (`natives/lwjgl-<version>/`), picked from
  the game's classpath. **Minecraft 26.3 replaced GLFW with SDL3** (`lwjgl-sdl`, no
  `lwjgl-glfw` in its libraries) and needs LWJGL 3.4.3. Until we have an SDL3 for our
  runtime, this build starts 26.1 to 26.2; "latest" means the newest of those, and a 26.3
  instance is refused with that reason instead of crashing. SDL3 (zlib license, libsdl.org)
  options for Burak: build upstream SDL3 with its offscreen/EGL video driver and feed it our
  surface and input (most faithful, big), or write a small SDL3 subset the way we wrote our
  GLFW (LWJGL binds about a thousand SDL functions; most would be stubs).
- Verified: under qemu (softpipe), Minecraft 26.2 + Fabric + Arctic Client reaches the Arctic
  title screen with the new natives layout and launch file. The UI ran in an x86_64 Android 12
  emulator (software rendering, no KVM) with an x86_64 build of `libarctic_android.so`:
  every page, offline account, Microsoft device code (Microsoft's servers reached through
  Android's certificate verifier), Fabric instance creation, Logs, runtime unpacking and the
  start of downloads. Not run on an arm64 device.

## Third session (2026-12-08)

- **Versions**: natives for LWJGL 3.2.2, 3.3.1, 3.3.2 and 3.3.3 next to 3.4.1, and our LWJGL 2
  layer with headless AWT in the JDK (above). The launcher now offers 1.8 to 1.12.2, 1.14 to
  1.21.x and 26.1 to 26.2.
- **Launcher UI**: a Discover page (the Arctic server's public server list: search, premium /
  cracked / partners, sort, "Surprise me"; join a server with the selected instance, or put
  it on that instance's server list), and instances can be edited (name, memory, the Arctic
  Client and performance mods switches).
- **Input**: a connected mouse is the game's mouse (buttons, wheel; captured while in a world),
  next to the touch controls and hardware keyboard.
- Verified in the harness (qemu, softpipe): the Arctic title screen of **1.8.9** (Legacy Fabric,
  Arctic Client, Polarium; OpenAL through LWJGL 2 started), **1.21.11** (LWJGL 3.3.3 natives)
  and **26.2**; 1.16.5 for the dyncall-based 3.2.2 natives. Headless AWT (PNG read and write,
  `Graphics.drawImage`, a logical font from `/system/fonts`) in a test of its own. The launcher
  UI with the new pages ran in the x86_64 Android 12 emulator (screenshots in
  `~/android-shots`), with the public server list fetched live.
- Not verified anywhere: everything that needs a real GPU, touch screen or sound device (Zink on
  the phone's Vulkan driver, in-world play, the touch controls and mouse capture, AAudio), and
  the game's exit path on a device.

**What's left**, roughly in order:

1. **Run on a real phone** (Android 10+, Vulkan 1.1+). That's the first real test of Zink on a
   real Vulkan driver, AAudio sound, touch controls, and 1.8.9's fixed-function OpenGL on Zink
   (Mali drivers without geometry shaders get a lower OpenGL version from Zink; 1.8.9 needs
   only 2.1). Expect fixes.
2. **Minecraft 26.3+**: SDL3 (zlib license, libsdl.org). Options for Burak: build upstream SDL3
   with its offscreen/EGL video driver and feed it our surface and input (most faithful, big),
   or write a small SDL3 subset the way we wrote our GLFW (LWJGL binds about a thousand SDL
   functions; most would be stubs).
3. Performance: zero-copy presentation (Zink → `AHardwareBuffer` → SurfaceControl) in place
   of the `glReadPixels` copy. Then tune the render scale and Sodium settings for phones.
4. JDK: port to jdk25u for releases (above). Test on an Android 10/11 phone (minSdk is 29).
5. 1.8.9 to 1.12.2: copy and paste (the clipboard is "headless" for AWT; a bridge to Android's
   clipboard is needed), Forge instances (Java 8, Burak decides), and 1.13 (LWJGL 3.2.1 set).
6. Narrator/JNA: Minecraft's narrator fails to load on Android (desktop JNA natives). That's
   harmless, but an Android `libjnidispatch` (JNA is Apache-2.0) would let mods that use
   JNA work.
7. Voice chat on AAudio, microphone capture in our OpenAL, gamepad support in GLFW, and Storage
   Access Framework export of screenshots and worlds.
8. A release signing key and Play/website distribution (Burak's call). Keystore-wrapped
   token storage.
9. CI: the Android workflow builds the Rust core, our natives, the LWJGL 2 layer and the Kotlin
   app. Building the full runtime (JDK, Mesa) in CI needs a cache or a self-hosted runner.

## Fourth session (2026-12-08): the first runs on a real device

Huawei MatePad TXZ-W09, Android 12, **Maleoon 920C** GPU (Huawei's own Vulkan 1.3 driver,
vendor 0x19e5; it reports itself as `ARM_PROPRIETARY`). Everything before this had only run
under qemu with softpipe. What the tablet found, in the order it stopped the game:

- **Mesa's EGL wasn't found.** Our GLFW opened it by file name, and the preloaded library's
  soname is `libEGL_mesa.so.1`. The runtime now hands over the path (`ARCTIC_MESA_EGL`).
- **Geometry shaders don't work on Maleoon** although it announces them: pipelines fail to
  build, the driver crashes on the next render pass, and `GL_QUADS` (all of 1.8.9's menus and
  its final blit) draws nothing. `mesa/patches/0002`: no geometry shaders for vendor 0x19e5;
  quads become indexed triangles. Flat-shaded values then come from the first vertex (the
  1.8.9 title screen's sky is a little greyer than it should be).
- **Zink declared `UniformBufferArrayDynamicIndexing`** for any uniform array read at a
  computed index; Maleoon lacks the feature and refused the shader (Sodium's terrain in
  1.21.11: no world drawn). `mesa/patches/0003`: only for arrays of blocks, where it applies.
- **Taps landed in the wrong place**: the game kept the window size it asked for (854x480).
  Our GLFW and our SDL driver now announce the real size once.
- **No sound on 1.14 and newer**: Minecraft requires `AL_EXT_source_distance_model` (now in our
  OpenAL) and asks for the HRTF count without checking for that extension.
- **1.8.9 crashed in the sound thread**: LWJGL 2's `alGetSourcei` and its kin return the value
  OpenAL hands back through a pointer; the generated stubs didn't.
- **The driver prints a line per draw to stdout** (150 MB of game log in four minutes). The
  runtime filters the game's output: the first 200 driver lines are kept, the rest counted.
- **26.3**: SDL3 worked as built; the game then needed shaderc and SPIRV-Cross (above).

Seen on the tablet after the fixes: the launcher, the Microsoft sign-in code dialog, and
title screen, new singleplayer world, move stick and look drag in 1.8.9, 1.16.5, 1.21.11, 26.2
and 26.3 (Fabric + Arctic Client, offline account). Frame rates are low (6 to 22 FPS on the HUD at 75%
render scale); the frame copy to the screen (`glReadPixels`) is the first suspect. Asset
downloads, which stalled in the emulator, ran at tens of MB/s on the tablet.

`android-env.txt` next to the launch file (`files/arctic/logs/`) adds environment variables
for one device without a new build (`ZINK_DEBUG`, `MESA_DEBUG`, `ARCTIC_GLFW_TRACE=1`).
