# Architecture

## Principles

- **Core vs UI.** `arctic-core` holds all logic and is UI-agnostic. `arctic-app` only renders
  state and starts background jobs. A future CLI or another frontend can reuse the core.
- **Never block the UI thread.** Network and disk work runs on `std::thread`s (see
  `arctic-app/src/tasks.rs`), which report back through an `mpsc` channel of `Event`s and call
  `request_repaint()`.
- **Small and fast.** The app uses blocking `ureq`, eframe's `glow` backend instead of
  `wgpu`, and one static executable. The only async runtime is inside `arctic-share`, and it
  starts the first time you use Play together. Launch checks use file sizes rather
  than re-hashing thousands of assets, and downloads are SHA-1 verified as they stream.
- **No secrets in git.** Tokens live only in `accounts.json` in the local data dir. The Azure
  client ID comes from env or local config.

## Launch pipeline (`arctic-core::launch`)

1. `versions::load_version` downloads `<id>.json` and verifies it against the manifest's SHA-1.
2. `java::ensure_runtime` picks `javaVersion.component` (or `jre-legacy` for old versions),
   installs it from Mojang's runtime index into `runtimes/<component>/`, and records the
   manifest SHA-1 in a marker file so later launches do nothing.
3. `launch::files` resolves libraries by evaluating the rules (`versions::rules`), plus the
   client jar, the log4j config, legacy natives (extracted with zip-slip protection) and assets.
   Pre-1.7 `virtual` and pre-1.6 `map_to_resources` asset layouts are handled too.
4. `launch::args` builds the command line. It supports the modern `arguments` object with
   rules/features and the legacy `minecraftArguments` string, substituting `${placeholders}`.
5. `launch::spawn` starts `javaw.exe` with the instance's game dir as the working directory.
   Output goes to `logs/game-<instance>.log`, and the access token is redacted from logs.

### Downloader (`net::download_all`)

- All missing files of a launch (Java runtime, libraries, client jar, assets, log config) go
  into **one queue**, deduplicated by destination.
- **64 keep-alive connections.** ureq's default pool keeps only 3 idle connections per host,
  which forced a TLS handshake on most requests, so the pool is sized to the worker count.
- **Two-ended queue:** 8 workers take the largest files and the rest take the smallest, so
  bandwidth-bound and latency-bound work overlap. Total time is roughly
  max(bytes / bandwidth, files / request rate).
- Java runtime files use Mojang's **LZMA** streams, decompressed while downloading. Both the
  compressed and the final SHA-1 are verified.
- Timeouts are per phase (connect, response, then a body limit scaled to file size), so large
  files on slow connections are not cut off. Each file is **retried 3×** before the launch
  fails.
- Progress (files and bytes) is reported at most every 50 ms. The UI turns it into speed and
  ETA.

Measured on a ~50 MB/s line for a fresh 26.3 install (663 MB, 5.6k files): 39 s → 18 s.
Relaunching an installed version prepares in about 0.2 s.

### Game process (`launch::process`)

The game's stdout/stderr are piped through two threads that write the log file and watch for
the "window is up" line (`Backend library:` / `LWJGL Version:`). A third thread waits for the
exit and handles Force close. The UI only receives `GameEvent`s and never blocks on the
process. After a successful prepare, `versions/<id>/.installed` marks the version as
installed for the version picker.

### Logs

`launch::logparse` turns game output into `LogLine`s. Modern versions print log4j XML
events because of the official logging config; these are collapsed into
`[thread/LEVEL] message` lines, with stack traces kept. Parsing runs on the tee threads,
which stream `GameEvent::Output` to the UI (capped at 20k lines). The launcher's own
`log` output goes to stderr, `logs/launcher.log` and an in-memory ring buffer
(`arctic-app/src/logbook.rs`). Previous launcher runs are archived as
`logs/launcher-YYYYMMDD-HHMMSS.log` using UTC, with a suffix for timestamps that
collide. Archives expire after 14 days and the oldest are removed first to keep
launcher logs within 50 MB. The current run is always kept. The Logs tab shows
live game and launcher output and lets users open retained launcher runs.

## UI notes

- **Title bar:** on Windows 11 the native caption, border and text colors are set via DWM
  (`titlebar.rs`) to match the theme. The native bar keeps snapping, resizing and shadows.
- **Icons:** `icon_raster.rs` is a dependency-free rasterizer shared by the app (window
  icon) and `build.rs`, which generates the multi-size `.ico` and embeds it with
  `winresource`. No binary assets are checked in.
- **Instance icons:** `InstanceIcon { style: FlakeStyle, color }` is stored per instance.
  Loaders get a default style (`Loader::default_icon`), and users can override both.

## Accounts (`arctic-core::auth`)

`AccountStore` holds `Vec<Account>` plus the active id. Each `Account` holds a
`MicrosoftSession`: MSA refresh token, Minecraft access token, expiry, xuid.

The Microsoft chain is MSA OAuth → Xbox Live → XSTS → `login_with_xbox` → profile, and it
has two entry points:

- **Browser**: authorization code + PKCE, using a loopback redirect on an ephemeral port
  (`http://localhost:<port>`, listening on both 127.0.0.1 and ::1).
- **Device code**: shows a code, polls the token endpoint and honours `slow_down`.

Tokens are refreshed before launch when they are within 5 minutes of expiry.
TODO: encrypt `accounts.json` at rest with Windows DPAPI.

## Crates

| Crate | What it is |
|---|---|
| `arctic-core` | Everything that isn't UI: versions, Java, launching, loaders, mods, skins, accounts |
| `arctic-app` | The egui launcher |
| `arctic-cli` | The `arctic` command |
| `arctic-share` | Play together: peer-to-peer LAN tunnels (iroh) |
| `mod/` | The Arctic Client (Java, Gradle): a shared core plus per-version adapters, bundled into the launcher as jars |

## Instances and mod loaders (`instances`, `loaders`)

`instances/<id>/instance.json` + `instances/<id>/minecraft/` (game dir). Libraries, assets,
versions and runtimes live in `shared/` and `runtimes/`, so instances stay small.

For a loader instance, `launch::prepare` installs vanilla first, then asks
`loaders::install_profile` for the loader's version JSON and merges it onto vanilla
(`versions::merge`: the loader's libraries win over vanilla ones with the same
`group:artifact`, arguments are appended).

- **Fabric / Quilt:** one request to their meta servers for the profile.
- **NeoForge / Forge (1.13+):** the official installer jar is downloaded (and cached), the
  libraries bundled in it are extracted, and its client processors run with the instance's
  Java. A marker in `meta/loaders/` records the result, so later launches need no network.
- **Forge 1.7.10–1.12.2:** the legacy installer format; the universal jar is extracted and
  referenced directly.

## Mods (`mods`)

Modrinth search and install. Installing resolves the whole dependency tree before
downloading anything, so a missing dependency changes nothing on disk. Installed mods are
tracked in `instances/<id>/mods.json` (project, version, title, icon); jars added by hand are
listed too. Disabling a mod renames it to `*.jar.disabled`.

## Play together (`arctic-share`)

The host's invite code is its iroh endpoint id. The host listens for Minecraft's "Open to
LAN" multicast announcements (224.0.2.60:4445) to find the local world's port. A guest
connects over QUIC (hole punching, relay fallback), opens a local TCP port, and announces it
to games on the same PC with multicast TTL 0, so the world appears in the Multiplayer LAN
list. Each Minecraft connection is one bidirectional QUIC stream. Only connections from the
guest's own machine are accepted.

## Local servers (`self_host`)

`Host` runs Minecraft servers on this PC; the Servers page and the web panel both drive it. Each
server lives in `local-servers/<id>/` with a `server.json` manifest. Jars come from PaperMC,
Purpur, Fabric or Mojang, and Java from the launcher's own runtimes.

- **Process:** one thread starts a server and stays until it has ended. It carries out orders and
  samples CPU and memory. A stop sends `stop`, waits 15 s, then ends the process (SIGTERM first on
  Linux and macOS). Quitting the launcher stops every server and waits for it to save.
- **Limits (`guard`):** Windows uses a priority class and a job object (CPU rate cap, ends with the
  launcher). Linux uses nice, a share of the CPU cores, a process group and a parent-death signal.
  macOS uses nice, a process group and `ActiveProcessorCount`, so there the CPU limit is a hint.
- **Web panel (`panel`):** a small HTTP server on 127.0.0.1 with a random port and token, serving
  one embedded page, a JSON API and the console as server-sent events. It starts on first use.
- **Join names (`tunnel`):** every server gets a `<word>-<word>-<nn>.arcticlauncher.com` name. The
  relay does not exist yet, so `LocalOnly` stands in for it. A relay implements `TunnelClient`. The
  name is made up on this PC and is not reserved anywhere until there is a relay to ask.

`cargo run -p arctic-core --example self_host -- <folder>` runs a real server and prints the panel's
address.

## Skins (`skins`)

A per-profile library in `profiles/<id>/skins/` (`library.json` + PNGs). Skin changes use
the Minecraft services API with the account's access token. Legacy 64×32 skins are expanded
and cleaned the same way the game does. The 3D preview (`arctic-app/src/ui/skins/model.rs`)
builds a textured mesh per body part, back-face culls and depth-sorts the faces.

## Arctic looks and the mod

A **look** is a skin (plus arm model) and a cape that the player picks locally. The launcher
publishes it to the looks server, which stores textures by SHA-1 and
relays each player's look to every Arctic client. Nothing is owned or unlocked: presets are
just textures everyone may use, and custom images are allowed (size-checked: 64×64 skins,
2:1 capes up to 512×256).

The server only checks **who** publishes, so nobody can change someone else's look:

The client asks for a challenge, calls Mojang's `session/minecraft/join` with it, and the
server confirms with `hasJoined`, like a Minecraft server does. No password or token reaches
Arctic. That gives an HMAC-signed token that expires after a week. Before launching with the
client, the launcher writes `config/arctic-session.json` (server, token, and the menu style
picked in the launcher) so cape changes made in game publish as that player.

The client sends its Arctic bearer token on player lookups. For offline UUIDs,
the server shows another account's look and badge only when both live check-ins
list each other's in-world UUID. An older wearer with no list stays hidden.
Address hashes remain for older viewers and the existing non-offline lookup.

Every 10 seconds the check-in worker checks the latest listed profiles. It sends
`POST /v1/online` once a minute or when the reported set changes. The `tab` field
contains self first, then up to 255 other distinct UUIDs in Java UUID order.
Each contributes the first eight bytes of SHA-256 over ASCII `arctic-tab|` plus
its lowercase undashed UUID. One padded Base64 string carries the bytes (at
most 2,732 characters). No names are sent in the list. Hashes obscure UUIDs
but offline names can be guessed.

The legacy adapter reads the network player list. Fabric, including the shared
1.13 source, uses the listed subset where available. Hidden entries, fake slots
and truncation can hide badges. A fabricated pair of UUIDs can mimic mutual
visibility. The client never infers co-presence from display names.

## The Arctic Client (`mod/`)

The built-in Arctic instance (`instances::builtin`; every profile has one, and older
profiles' "Vanilla" default is moved over to it once) runs the Arctic Client on supported
versions: Fabric plus the Arctic mod, installed quietly (`launch::effective_loader`). Fabric
and Quilt instances get the mod too when their switch is on; plain Vanilla instances never do.
The launcher embeds `mod/dist/arctic-client.pack`: every target's jar, with each file
stored once and LZMA-compressed together (about 1 MB for all versions, against about 24 MB
of jars; most files are the same in every version). Before launch it rebuilds the jar the
game needs from it and copies it in (`arctic_mod::sync`).

The client is split so it can cover many Minecraft versions:

- `mod/core` holds everything that doesn't touch Minecraft, compiled for Java 8 so the same
  code runs down to 1.7.10: a small UI toolkit drawn from rectangles and text (`ui`, `gfx`),
  the menu styles and the widget skins (`style`), the animated Arctic backdrop, the title
  menu, the Arctic menu (Right Shift) and the HUD editor (`menu`), the HUD widgets (`hud`:
  unmoved widgets stack in a column, moved ones pin to the nearest screen edge), Zoom,
  Freelook and Fullbright (`feature`, with keys stored by Minecraft key name),
  looks lookups and cape changes over plain HTTP (`looks`), and `config/arctic.json`.
- `mod/versions/fabric` is a thin adapter, one source tree built for each target in
  `mod/targets.json` (version differences are `//#if MC …` blocks, mostly in `Compat`): a `Platform` (game state, screens, textures,
  sign-in), a `Gfx` over that version's GUI renderer, a screen that hosts core pages, and
  mixins that replace the title screen, draw the HUD, count clicks, open the menu, restyle
  vanilla buttons, sliders, fields and checkboxes, and apply Arctic skins and capes.

The Performance switch (`mods::performance`) adds well-known optimization mods to Vanilla
instances from Modrinth, tracked in `arctic-performance.json` beside the game folder so they
never mix with user mods. It rechecks for new builds weekly, keeps what's installed when
offline, and runs Fabric even on versions the client doesn't support yet.

Vanilla screens keep their own logic; only their widgets and backdrop are restyled, so
adapters stay small. The Vanilla style turns restyling off and keeps the HUD.

## Platforms

Windows and Linux (x86-64) are supported from the same code. The differences are small:
- `javaw.exe` vs `bin/java` in managed runtimes;
- runtime symlinks, which exist only on Linux;
- the classpath separator;
- the updater's per-platform release asset;
- the Windows-only title bar tint and exe icon.

Rule evaluation maps the host to Mojang's `windows`/`linux`/`osx` names.

## Bedrock Edition (`arctic-core::bedrock`)

Windows only. Since 1.21.120 the game is a GDK package (`Microsoft.MinecraftUWP` for the
release, `Microsoft.MinecraftWindowsBeta` for Preview) installed in `C:\XboxGames`; its data
is in `%APPDATA%\Minecraft Bedrock\Users\`: `Shared\games\com.mojang` for packs and one
folder per Xbox account for worlds, settings and the server list. An old UWP install's
`LocalState\games\com.mojang` is read too.

- **Finding and starting it** goes through Windows' `PackageManager` (WinRT): the package's
  version and folder, and its app list entry to launch (the `minecraft:` link is the
  fallback). "Running" is a `Minecraft.Windows.exe` from the package's folder.
- **Versions** come from community archives of Microsoft's package links
  (LiteLDev's `minecraft-windows-gdk-version-db`, then MinecraftBedrockArchiver's
  `GdkLinks`), kept in `cache/bedrock-versions.json` for offline use; only `*.xboxlive.com`
  / `.cn` `.msixvc` links are accepted. Installing hands the link to
  `PackageManager.AddPackageByUriAsync` with `ForceUpdateFromAnyVersion`: Windows downloads
  the encrypted package and unlocks it with the Store license, so nothing from the archives
  but a link to Microsoft is trusted. Package version `1.26.5203.0` is game version 1.26.52.3.
  Builds before 1.21.120 are UWP `.appx` packages known only by a Windows Update id (the
  raythnetwork list, merged into the same catalog; Beta is skipped, it needs an account).
  `bedrock::fe3` asks Microsoft's update service for the link, the package is downloaded
  into `cache/bedrock-packages` (the newest three are kept) and installed from the file; switching between the two kinds removes
  the installed package first with its data kept. A GDK install is told apart by its
  `MicrosoftGame.Config`.
- **Worlds** (`minecraftWorlds\<id>`, name in `levelname.txt`) import from and export to
  `.mcworld` (the folder's contents zipped). **Packs** are read from their `manifest.json`
  (comments allowed, names looked up in `texts/en_US.lang`); `.mcpack` / `.mcaddon` files
  are sorted into resource, behavior or skin packs by their modules, replacing a pack with the
  same UUID. Removed worlds and packs move to `com.mojang\arctic-trash`.
- **Servers** are `minecraftpe\external_servers.txt` (`id:name:host:port:time` lines) and
  are pinged with RakNet's unconnected ping over UDP (`arctic_ping::ping_bedrock`).

- **Clients** (`bedrock::client`): Bedrock has no mod loader, so a client (Latite or Flarial, chosen in
  the Bedrock tab or `settings.json`'s `bedrock_client`) is a DLL loaded into the running game, as other
  launchers do it. The DLL comes from the client's own GitHub releases (SHA-256 checked against the digest
  GitHub lists, kept in `cache/bedrock-clients`), and after Play the launcher waits for
  `Minecraft.Windows.exe`, a few seconds for its graphics, then runs `LoadLibraryW` on a thread inside it.
  GDK games only (1.21.120+). A client that can't be fetched or loaded never stops the game from starting.
  Arctic doesn't write or ship these clients; the tab warns that servers may ban modified clients.

## Profiles (`arctic-core::profiles`)

`profiles.json` lists profiles and the active one. `DataDirs::with_profile(id)` scopes the
per-profile paths (settings, accounts, instances, game logs) to `profiles/<id>/`. Shared
downloads (`shared/`, `runtimes/`, `meta/`, `cache/`) stay launcher-wide. On first start,
data from the pre-profiles layout is moved into `profiles/default/`. Removing a profile
moves its folder to `profiles/.trash/`. The app switches profiles by reloading all
profile-scoped state (`session.rs`), and the CLI takes `--profile`.

## Updates (`arctic-core::update`)

See [releasing.md](releasing.md). Briefly: GitHub Releases API → pick the newest release
for the channel → verify the asset's GitHub `sha256:` digest → `self_replace` → restart.
