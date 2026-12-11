# feat/neoforge — Arctic Client on NeoForge (unofficial)

HEAD: 7bcabec323bc1ce3343253a9a3bf347c7d9afa02 (pushed to origin/feat/neoforge)

## Summary

The Arctic Client now ships a NeoForge jar for 15 of the 17 Fabric targets from 1.20.1 up, built from the
same sources and mixins as the Fabric jar. The launcher installs it into NeoForge instances and marks it
"Unofficial, Fabric is recommended". 1.20.2 and 1.20.4 are not covered (reason below).

## Fabric API / Fabric Loader inventory (what the port had to replace)

The Fabric client uses **no Fabric API**, only Fabric Loader, and nearly everything is done with mixins on
Mojang classes. That is why one source tree can serve both loaders.

| Fabric use | Where | NeoForge |
|---|---|---|
| `ClientModInitializer` entrypoint (`ArcticMod`) | fabric.mod.json `client` | `@Mod("arctic")` class + `NeoForgeStartMixin`, which starts the client at the same point Fabric does (right after `Minecraft.gameDirectory` is set) |
| `preLaunch` entrypoint (`startup.EarlyStart`) | startup timeline, class preloader | left out (Knot-only, see gaps) |
| `FabricLoader.isModLoaded/getModContainer/getConfigDir/findPath/getAllMods` | 10 classes | all routed through a new `Mods` class; NeoForge has its own `Mods` (LoadingModList, FMLPaths, the mod jar opened as a zip FS) |
| Fabric API networking events, by reflection (`Greeter.listenToFabricApi`) | server hellos | not loaded on NeoForge; `NeoForgeRegisterMixin` hooks NeoForge's own `minecraft:register` handling instead |
| `polarium:light_state`, `polarium:posing` entrypoints, `arctic:greets` custom value | Polarium integration | no NeoForge equivalent needed: Polarium has no NeoForge build (see gaps) |
| Java agent `Premain-Class` (`ArcticAgent`, MixinCache, Preloader) | startup speed | not in the NeoForge jar; launcher never passes `-javaagent` for NeoForge |
| Mixin config via fabric.mod.json | | `[[mixins]]` in neoforge.mods.toml (1.20.2+), `MixinConfigs` manifest + refmap on 1.20.1 |
| MixinExtras (Fabric Loader ships it) | ~20 mixins | NeoForge 20.2+ ships it; the 1.20.1 jar bundles mixinextras-forge 0.4.1 (jar-in-jar) |
| Keybindings, HUD, ticks, screens, commands, resource packs, payloads | all mixins on Mojang classes | same mixins, unchanged |

## What changed (files)

- `mod/versions/neoforge/` (new): ModDevGradle project (`net.neoforged.moddev`, and the legacy plugin for 1.20.1's Forge fork). It preprocesses `versions/fabric/src/main/java` with `-Pplatform=neoforge` and overlays its own `ArcticMod`, `Mods`, `NeoForgeStartMixin`, `NeoForgeRegisterMixin`; `neoforge.mods.toml` / `mods.toml` + `pack.mcmeta` (1.20.1).
- `mod/versions/fabric/shared.gradle` (new): the preprocessor, renames and mixin switches moved out of `common.gradle`; adds the `NEOFORGE` condition (works inside `&&`).
- Fabric tree: `Mods.java` (new) replaces direct `FabricLoader` calls; a handful of `//#if NEOFORGE` branches: `ScreenshotMixin`, `ScoreboardMixin`, `TitleScreenMixin` (NeoForge's lambda names / branding lines), `BlockOutlineMixin` (1.20.1 Forge can't load `@ModifyArgs`), `DebugScaleMixin` (NeoForge 1.20.6 adds a parameter), `CustomPayloadHandlerMixin` + `SvcPayload` (NeoForge owns `minecraft:register` and only lets a client send on channels the server listed).
- `mod/core/.../Looks.java`: the sign-off runnable is created up front (NeoForge closes the mod jar before shutdown hooks run). Same behaviour on Fabric.
- `mod/build.py`, `mod/check.py`, `mod/versions/fabric/mixcheck.py`: `neoforge-<build>` targets; mixcheck checks against NeoForge's patched game jar and now also catches `@Inject` handlers whose argument count doesn't match the hooked method.
- `mod/targets.json`: `"neoforge": "<build>"` on each covered target. `mod/dist/arctic-client.pack`: + 15 `neoforge-<build>` jars (Fabric and Forge jars byte-identical to the committed pack; 3.6 → 4.1 MB).
- `.github/workflows/ci.yml`: the per-version `mod` matrix also gets `neoforge-<build>` entries (same job, `check.py`).
- Launcher: `arctic_mod.rs` (`supports_neoforge`, `min_neoforge`, `neoforge_fits`, `sync_neoforge`), `build.rs` (`NEOFORGE_COVERS`, NeoForge minimum read from the packed mods.toml), `launch/mod.rs` (sync + session for NeoForge, no Fabric preload agent), `loaders/forge_meta.rs` (NeoForge 1.20.1 = `net.neoforged:forge` fork listed/installed), UI (`create.rs`, `loader_switch.rs`, `detail.rs`, `runs.rs`), 14 locales.

## Coverage

NeoForge build = the version the jar is compiled and mixin-checked against, and the minimum it declares
(`versionRange = "[<build>,)"`); the launcher only installs the jar when the instance's NeoForge is at least that.

| Target | NeoForge jar | NeoForge build | compile + mixcheck | real launch (world selftest) |
|---|---|---|---|---|
| 26.3 | yes | 26.3.0.110 | OK | OK |
| 26.2 | yes | 26.2.0.95 | OK | OK |
| 26.1.2 (26.1–26.1.2) | yes | 26.1.2.127 | OK | OK |
| 1.21.11 | yes | 21.11.48 | OK | OK |
| 1.21.10 | yes | 21.10.64 | OK | OK |
| 1.21.9 | yes | 21.9.16-beta (no stable) | OK | OK |
| 1.21.8 | yes | 21.8.57 | OK | OK |
| 1.21.7 | yes | 21.7.25-beta (no stable) | OK | OK |
| 1.21.6 | yes | 21.6.20-beta (no stable) | OK | OK |
| 1.21.5 | yes | 21.5.101 | OK | OK |
| 1.21.4 | yes | 21.4.161 | OK | OK |
| 1.21.3 (1.21.2–1.21.3) | yes | 21.3.100 | OK | OK |
| 1.21.1 (1.21–1.21.1) | yes | 21.1.267 | OK | OK (menus tour + world) |
| 1.20.6 (1.20.5–1.20.6) | yes | 20.6.144 | OK | OK |
| 1.20.4 | **no** | — | — | — |
| 1.20.2 | **no** | — | — | — |
| 1.20.1 (1.20–1.20.1) | yes | 1.20.1-47.1.106 (Forge fork) | OK | OK |

"World selftest" = the dev build's `-Darctic.selftest=world` scene, run through the launcher's own prepare
(NeoForge install, `sync_neoforge`) under Xvfb with an offline account: creates a world and goes through HUD,
zoom, freelook, fullbright, weather, HUD editor, 3D cosmetics front/back, emote + emote wheel, tab badge,
streamer mode, crosshair, hit colour, friends/messages menus, waypoints, mentions, outline menu, pack browser
(installs a pack), pause-quit confirm; 34 screenshots, `worldtest: done`, no mixin errors.

### Not covered: 1.20.2 and 1.20.4

NeoForge exists for both (20.2.93, 20.4.253), but on those versions NeoForge runs the game with SRG names, so
the jar must be reobfuscated and carry a refmap. ModDevGradle (NeoForge's official toolchain) only does that
for 1.20.1's Forge fork (legacy plugin); its main plugin supports NeoForge 20.4+ only without reobfuscation,
and the legacy plugin can't be pointed at `net.neoforged:neoforge` 20.x (tried: NFRT only looks up
`net.neoforged:forge`). Covering them needs a hand-made remap pipeline (named→SRG tsrg, ART, Mixin AP) or
NeoGradle 7 as a third toolchain. Not shipped rather than shipped untested; the launcher shows "Not available
for this Minecraft version yet." there and the game starts without the client.

## Features not at parity (with reasons)

- **Startup acceleration** (Java agent class preloader, `MixinCache`, `EarlyStart` preLaunch timeline mark,
  parallel block-state caches on 26.1+): built on Fabric's Knot class loader and a `-javaagent`; NeoForge's
  module class loading is different. Left off on NeoForge (the launcher never adds the agent flags there,
  `StateCaches` keeps the game's order). Startup timing log still works.
- **Polarium integration** (`polarium:light_state`, `polarium:posing` entrypoints, Polarium hello on its behalf):
  Polarium has no NeoForge build (the launcher bundles only Fabric Polarium jars), so there's nothing to talk
  to. The code is in the jar and would work with a NeoForge Polarium of mod id `polarium` for the hello.
- **Fabric-only mod compatibility switches** (Continuity CTM, VulkanMod, Fabric API hidden packs): those mods
  don't exist on NeoForge; the client's own glass CTM is always on there.
- **Sodium/Embeddium/Iris on NeoForge**: the client's Sodium CTM-glass hooks and shader-pack browser were not
  tested with NeoForge builds of those mods (the launcher's performance-mod set is Fabric-only, as before).
- **Server hellos / Simple Voice Chat secret**: implemented through NeoForge's own channel handling
  (`NeoForgeRegisterMixin`, NeoForge's `MinecraftRegisterPayload`); compiled and hook-checked on every version
  but **not tested against a live server** (needs a Paper/SVC server).
- **1.20.2 / 1.20.4**: no jar (above).

Bugs found by the real launches and fixed here: NeoForge 1.20.6 passes the F3 columns an extra argument
(`DebugScaleMixin` crashed the game); 1.20.1's Mixin forbids `@Inject` inside constructors and can't load
`@ModifyArgs`' generated class; NeoForge closes the mod jar before shutdown hooks run (sign-off).

Found but **not fixed** (pre-existing, Fabric, out of scope): the new mixcheck rule flags Fabric 1.15.2's
`HeldItemMixin` (`renderArmWithItem` takes 10 arguments, handlers 7) and `NoHurtCamMixin` (`bobHurt` takes 2,
handler 1). Mixin rejects that at apply time, so Fabric 1.15.2 likely crashes when those classes load. The
rule is limited to NeoForge checks so CI stays green; worth a follow-up.

Everything else (menus/styles, HUD + editor, cosmetics + emotes, replay recording/viewing hooks, Play
Together / Social / friends / messages, account switch + launcher bridge, zoom, freelook, waypoints, packs,
chat features, F3 tweaks, screenshots, proxy) uses the same mixins as Fabric and passed mixcheck on every
shipped version; the world selftest exercised them on every shipped version.

## Launcher

- `arctic_mod::sync_neoforge(mods, game, loader_version, enabled)`: same `.arctic-mod.stamp` + `.part` →
  rename as Fabric; removes the jar when the switch is off, the version has no jar, or the instance's NeoForge
  is older than the jar's minimum. Verified for real: a launcher-prepared NeoForge 1.21.1 instance got
  `arctic-mod.jar` with stamp `… neoforge-1.21.1 …` and no `-javaagent`.
- Arctic session (`share_session`) is shared with NeoForge instances that get the jar, so looks/social work.
- No Fabric class-preload agent for NeoForge/Forge instances (`launch::preloads`); previously a NeoForge
  instance with a stray `arctic-mod.jar` could have been given the agent flag.
- NeoForge for 1.20.1 is now listed and installed (`net.neoforged:forge`, builds after Forge's own 47.1 line
  so profile ids never clash with Forge 1.20.1). Verified: launcher installed 1.20.1-47.1.106 and started it.
- Notices: create dialog ("Unofficial on NeoForge. Fabric is recommended." under the Arctic switch when
  NeoForge is picked), loader switch (when NeoForge is picked and the client is on), instance page (Arctic
  card: "The Arctic Client on NeoForge is unofficial. Fabric is the supported way to play with it.", plus
  "Needs NeoForge {version} or newer…" when the build is too old). The "runs on Vanilla, Fabric…" line
  shown for Forge versions without a build now mentions NeoForge. All in 14 locales.
- Proxy warning knows the NeoForge client routes server connections too.
- Discover / modpack import untouched (NeoForge filtering unchanged).

## Tests / checks

- `cargo fmt --all`: clean. `cargo clippy --all-targets -- -D warnings`: clean.
- `cargo test --workspace`: all pass (new: `neoforge_jar_is_installed_and_taken_out`,
  `neoforge_builds_cover_their_versions_and_loader_floor`, `neoforge_for_1_20_1_is_the_forge_fork`,
  `only_fabric_like_instances_preload_with_the_client`; `rebuilt_jars_hold_what_the_built_ones_do` now covers
  NeoForge jars).
- `gradlew -p mod/core test`: pass (`PeekHookCoverageTest` now reads shared.gradle).
- `python3 -m unittest discover -s mod/tools -p 'test_mixin*.py'`: OK.
- `tools/i18n_check.py`: OK.
- `mod/check.py` (compile + mixcheck): all 15 `neoforge-*` OK; Fabric 26.3, 1.21.11, 1.21.1, 1.20.1, 1.16.5,
  fabric13 1.13.2, legacy 1.8.9, forge-1.8.9 OK.
- Fabric 1.21.11 jar rebuilt and diffed against a pre-change build: only the classes touched by the `Mods`
  refactor (and line numbers) differ; `fabric.mod.json`, `arctic.mixins.json` and the refmap are byte-identical.

## Test plan for Burak

1. Create a NeoForge 1.21.1 instance (or 1.21.x): the create dialog shows "Unofficial on NeoForge. Fabric is
   recommended." under "Play with the Arctic Client".
2. Instance → Settings: the Arctic card shows the unofficial notice; the switch is on.
3. Play: Arctic title screen (bottom-left says "Arctic Client" above "NeoForge …"), Arctic menu, HUD widgets,
   HUD editor; join a world; check cosmetics on yourself (F5), an emote, the friends list / Play Together.
4. A Fabric instance of the same version: unchanged (no notice, same jar as before).
5. A NeoForge 1.20.4 instance with the client on: "Not available for this Minecraft version yet." and the game
   starts without it (no `arctic-mod.jar` in mods).
6. Optional: a NeoForge instance on an older build than the jar's minimum (e.g. 21.1.200 on 1.21.1) shows
   "Needs NeoForge 21.1.267 or newer…" and starts without the client.
7. Optional: join a server with Simple Voice Chat / an Arctic server to check the hello and voice secret.

## Notes

- The committed pack's Fabric jars were left byte-identical (extracted and re-packed), so the Fabric side of
  this branch ships exactly what main ships; #97's mod change is still only in the source, as on main.
- Gradle cache grew ~5 GB (NeoForge artifacts for 17 versions, shared `~/.gradle`).
