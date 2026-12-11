# Freelook / Left Alt on Minecraft 26.2

Branch: `fix/freelook-alt-262`; base and current HEAD: `41bcf31d`.

## Finding

The reported failure has **not been reproduced**, and its root cause is still unknown. No functional fix is justified by the evidence so far. There is no evidence that 26.2 interprets the configured Left Alt name incorrectly or loses modifiers in Arctic's polling path.

- The actual 26.2 `InputConstants.Type` bytecode maps `key.keyboard.left.alt` to GLFW key **342** (Left Alt).
- `InputConstants.isKeyDown(Window, int)` has identical polling bytecode in 26.1.2 and 26.2: it calls `GLFW.glfwGetKey(window.handle(), key) == GLFW_PRESS`. Both versions ship LWJGL 3.4.1.
- 26.3's no-window overload uses `SDL_GetKeyboardState`; this is an SDL backend change, not evidence of a modifier fix that can be backported to 26.2.
- A successful isolated Linux/Xvfb diagnostic injected an Alt_L press/release through XTest into a real GLFW window. The actual 26.2 Minecraft input API and packaged `Compat.keyDown` reported the press/release, and the branch's `Features.tick(false)` started Freelook on the first tick, accepted turn input, and stopped on release. Minecraft/Window instances were allocated for the probe and supplied the native window handle; no complete Minecraft lifecycle/world was launched. This proves that polling chain under this Linux setup, **not** Burak's Windows runtime.
- A **complete 26.2 client/world lifecycle** was then tested under Xvfb, using an isolated diagnostic copy of the adapter and its existing WorldTest world-creation harness. With fresh settings, it logged `enabled=true key=key.keyboard.left.alt`; XTest Alt_L held for four seconds produced `down=true look=true camera=1 screen=none position=true`. Release produced `down=false look=false camera=0`, and the game reported `FLTAB GAME RESULT PASS` and exited 0. This independently exercises the real tick/screen/player/camera activation path without `Features.simulate`. It remains a Linux result, not a Windows reproduction.
- Relevant classes were extracted read-only from the checked-in pack for inspection. Its 26.2 adapter uses the same key polling path and returns `freelookWorks() == true`. The pack itself was neither rebuilt nor modified.
- Slot lock and shulker peek only read the key state in inventory paths; they do not consume GLFW state. Sharing the default Alt bind does not explain failure while playing without a screen.
- `Compat.screen()` on 26.2 reads `mc.gui.screen()`, which returns the actual screen field. `MinecraftTickMixin` passes its null/non-null state to `ArcticClient.tick`; this does not show a 26.2-specific screen detection defect.
- `Features.tick` deliberately blocks Freelook with a screen open, `freelookEnabled == false`, unavailable player position, unsupported platform, or a banned server. `ServerRules` explicitly bans Freelook on hypixel.net/hypixel.io and their subdomains. Burak's server, actual saved setting/bind, and whether third person activated are still unknown; no server-rule bypass was made.
- The GLFW Win32 source handles WM_SYSKEYDOWN/WM_SYSKEYUP in the regular key-state path and suppresses the Alt system menu by default. This gives no basis for inventing a Windows Alt workaround. Source: https://github.com/glfw/glfw/blob/3.4/src/win32_window.c (WM_SYSKEYDOWN and SC_KEYMENU cases).
- Legacy parity: `LegacyKeys` already maps `left.alt` to LWJGL2 `LMENU`; that path was not changed.

## Files changed

- `mod/core/src/test/java/com/arcticlauncher/client/feature/FreelookKeyTest.java` (untracked/uncommitted): seven regression tests for first-tick Alt activation, release and camera restoration, screen gating, rebinding with simultaneous zoom, server rules, disabled-setting gating, Freelook priority over a shared Snaplook bind, and independent Snaplook behavior. Tests use `Platform.isKeyDown` rather than `Features.simulate`.
- This status report is intentionally not committed; a copy lives at `/home/claude/logs/freelook-alt-status.md`.
- No tracked runtime code, defaults, Rust, production services, other worktrees, main/release branches, or release pack was changed. The ignored, temporary lifecycle diagnostic copy only adds a timed trace/exit in WorldTest; it was removed with the build output. Its patch and launch scripts are preserved under `/home/claude/logs/freelook-alt-262-lifecycle/`.

## Validation

All heavy commands used `taskset -c 12-15,28-31`, JDK 25, `GRADLE_USER_HOME=/home/claude/.gradle`, and `--max-workers=2` for Gradle.

- `mod/gradlew -p mod/core test --offline --max-workers=2 --no-daemon`: **exit 0** after correcting the new test's Zoom animation timing assumption. 246 tests, zero failures/errors, two skips; all seven new tests passed. Final log: `/home/claude/logs/freelook-alt-262-core-final.log`.
- `python3 mod/check.py 26.2 26.3 --offline`: **exit 0**, both compiled and passed mixin-hook checks. Log: `/home/claude/logs/fltab-modern.log`.
- Xvfb/XTest input-chain probe: **exit 0**. Log: `/home/claude/logs/freelook-alt-262-physical-probe.log`; diagnostic source and classpath arguments: `/home/claude/logs/freelook-alt-262-probe/`. Early probe attempts failed from a missing LWJGL unsafe classifier and the headless-only AWT installation; the final probe uses the correct dependency and JNA/XTest.
- Isolated diagnostic adapter `jar -Pminecraft_version=26.2 --offline --max-workers=2 --no-daemon`: **exit 0**. Log: `/home/claude/logs/freelook-alt-262-lifecycle-build.log`.
- Complete diagnostic 26.2 game launch: **exit 0**, `FLTAB GAME RESULT PASS`. Logs: `/home/claude/logs/freelook-alt-262-game-driver.log` and `/home/claude/logs/freelook-alt-262-game.log`. Dummy offline credentials were used; expected offline authentication and unavailable audio-device warnings do not affect the input result.
- `python3 mod/check.py --offline`: **exit 0**, completed the entire 32-target sweep (31 targets from targets.json plus Forge 1.8.9), with `all targets OK`. Log: `/home/claude/logs/freelook-alt-262-all-targets.log`.
- Rust untouched: Cargo skipped.
- Build-output cleanup: complete. Removed `mod/build` (including the diagnostic source/build/game and Forge downloads), core/adapter `build` directories, the project `.gradle` directories created by these checks, and the generated `mod/dist/arctic-forge-1.8.9.jar`. Preserved test evidence under `/home/claude/logs`; the shared Gradle cache was used in place, never copied to /tmp during this continuation. Restored the wrapper executable bit to its original state. The release pack and all tracked files other than the new test remain unchanged.

## Commit / outstanding work

Commit SHA: **none**. Per the continuation instruction, tests alone are not being committed. No push or PR.

A functional fix still requires reproduction evidence from the affected Windows runtime: server address, saved Freelook enabled/bind state, whether any screen was open, whether Alt switched views, and preferably an input/state trace or a short controlled singleplayer comparison. It would be misleading to claim that changing the currently working polling implementation fixes this report.

FLTAB RESULT: partial All checks and the 26.2 input and game-lifecycle probes passed, but the reported Windows failure remains unreproduced and no functional fix was committed. none
