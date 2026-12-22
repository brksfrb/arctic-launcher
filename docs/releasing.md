# Releasing and auto-update

The launcher updates itself from GitHub Releases of `brksfrb/arctic-launcher`.

Flatpak installations update through the Linux software manager. Stable release
publication also triggers the [Flatpak workflow](../packaging/flatpak/README.md),
which builds on the Ryzen runner, tests the signed package and publishes the update
feed using this repository's GitHub Pages site.

## Cutting a release

1. Bump `version` in the root `Cargo.toml` (`[workspace.package]`) and commit.
2. Tag and push: `git tag v0.2.0 && git push origin v0.2.0`.
3. `.github/workflows/release.yml` builds on Windows, Linux and macOS. Windows and Linux are
   published as soon as they are built (`publish` does not wait for macOS), with
   `arctic-launcher-windows-x64.exe`, `arctic-launcher-linux-x64`, the command line tools
   `arctic-windows-x64.exe` and `arctic-linux-x64`, and `SHA256SUMS.txt`. The Mac app
   (`arctic-launcher-macos.zip` and `arctic-launcher-macos`, the program an update replaces,
   plus `arctic-macos`) is added by the `mac-assets` job when macOS finishes, and its checksums
   join `SHA256SUMS.txt` and the notes. Until then Mac launchers see no update. You don't need
   to wait for the macOS job, for stable tags either: run `sign-release.ps1` once `publish` is
   done. GitHub stores a `sha256:` digest for every asset, and the updater refuses assets
   without one.

   `mac-assets` and `sign-release.ps1` both rewrite `SHA256SUMS.txt`. Each keeps the other's
   entries, and `mac-assets` re-reads the file right before writing and merges again if it
   changed. The only remaining race is a signing upload landing in the few seconds between that
   last read and the upload: the Windows hashes would be unsigned ones, and the job's `verify
   --with-macos` step fails loudly. If that happens, run `powershell -File packaging\windows\sign-release.ps1 vX.Y.Z -RepairChecksums`: it needs no SimplySign, checks that the Windows files carry the Certum signature and every other file matches `SHA256SUMS-unsigned.txt`, then rewrites only `SHA256SUMS.txt` and the notes table.

Running the workflow by hand (Actions → Release → Run workflow) builds everything without
publishing; the downloads are attached to the run (test builds, like a Mac app for a tester).

Tags containing a `-` (e.g. `v0.3.0-beta.1`) are published as **pre-releases**, which only the
**Beta** update channel sees.

## Windows signing

- **Stable tags** (no `-`): the release is a **draft** with unsigned Windows files. Sign and
  publish it from the maintainer's PC with `packaging/windows/sign-release.ps1` (Certum).
- **Pre-release tags** (a `-`): the `sign-windows` job signs both Windows `.exe` files with
  Azure Artifact Signing (publisher Flash Hosting LLC, OIDC through the `release` environment,
  no stored secret) and checks them with `signtool verify /pa /tw`. `publish` then makes a
  **published** pre-release whose `SHA256SUMS.txt` lists the signed files
  (`SHA256SUMS-unsigned.txt` keeps the CI build's hashes). If signing fails, nothing is published.

## Optional vs required updates

Updates are **optional** by default: users see a dismissible banner (or, with automatic
installs on, they download by themselves). A **required** update covers the window with an
"Update required" overlay: it downloads right away and restarts into the new version after a
short countdown, with **Update & Restart** and **Exit** buttons. It waits for a running game to
close before restarting. Put one of these HTML
comments in the release notes to change that. They stay invisible on GitHub.

| Marker | Effect |
|---|---|
| `<!-- arctic:required -->` | Everyone below this version must update before playing |
| `<!-- arctic:min-supported=0.2.0 -->` | Required only for users older than `0.2.0`; optional for everyone else |

Use required updates for things like broken auth or security fixes.

## Update flow in the app

1. A few seconds after start (if enabled, so opening isn't slowed down) and from
   *About → Check for updates*, the app calls
   `GET /repos/brksfrb/arctic-launcher/releases`.
2. It picks the newest non-draft release above the running version that matches the channel.
3. On **Update**, it streams the exe to `cache/updates/` and verifies SHA-256. It then
   swaps the running executable using `self_replace`, which works on Windows while the
   exe is running.
4. **Restart now** relaunches the new version.

The whole app is one small executable, so an update is a single download plus a swap.

## "What's new" after an update

The first start of a new version shows a popup built from the release notes of every
release since the version that ran before (Settings → Updates → "Show what's new after
updating" turns it off; the popup has "Don't show this again"). Write the notes for it:

- Sections titled `Fixed` (a `### Fixed` heading or a line that is only `**Fixed**`) are listed
  under **What's fixed**; every other section under **What's new**, with its title.
- `### Download`, `### SHA-256`, HTML comments and the "Full Changelog" line are left out.
- Inline `**bold**`, `` `code` `` and `[links](…)` (shown as text) are understood.

## Secrets used by CI

| Secret | Purpose |
|---|---|
| `ARCTIC_MSA_CLIENT_ID` | Arctic's own Azure client ID, baked into release builds (sign-in works once Mojang approves it) |
| `FLATPAK_GPG_PRIVATE_KEY` | Signs Flatpak app commits and the update repository; the public key is committed under `packaging/flatpak` |

Pre-release Windows signing uses no secret: Azure login is OIDC (client, tenant and subscription IDs are
configuration in `release.yml`). Never commit `.pfx` files.
