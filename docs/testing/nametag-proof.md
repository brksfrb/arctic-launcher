# Two-player nametag proof

Build release jars with `python3 mod/build.py` (`JAVA_HOME` must be JDK 25), then run
`python3 mod/tools/check_badge_assets.py` to check both the legacy pictures
and modern bitmap-font resources in every built jar. On 1.16 and newer,
these fonts must also be in the required `resourcepacks/client` pack:
Fabric Loader alone does not publish mod assets to Minecraft, and Arctic
must show its badge even without Fabric Resource Loader / performance mods.
The checker also verifies pack registration, version-specific metadata and that
1.16–1.21.5 do not receive newer motion-blur resources. Builds for 1.16–1.19.2
run `clientPackCheck` to exercise discovery, reads and lifecycle against both
directory and jar filesystems, without starting Minecraft.

For the runtime check, start an offline server bound to loopback and two
Arctic clients named `ArcticDev` and `ArcticDev2`, in separate game folders.
Build separate development jars for this proof with
`-Pdevelopment_scenes=true` (for example, `mod/gradlew -p mod/versions/legacy build
-Pminecraft_version=1.8.9 -Pdevelopment_scenes=true` from the repository root;
use `mod/versions/fabric` for modern versions). `-PchatcopyDev=true` also enables
the development harnesses for compatibility with existing proof commands.
Use those development jars only in the isolated test folders; `mod/build.py`
forces both flags off and rejects proof classes in release jars.

The test deliberately works with Arctic alone (without
Fabric API), covering the standalone resource-loading path too.

Give each client these JVM properties, with its own absolute command path:

```
-Darctic.selftest=nametagproof
-Darctic.proof.commands=/absolute/game-folder/command.txt
```

The opt-in test seeds only those two offline UUIDs into the normal Arctic
membership cache, because offline accounts cannot authenticate to the
production membership service. It does not replace badge drawing or the
camera transforms. It closes menus and prevents pausing on focus loss.

Put the players in creative mode on a loaded platform. Teleport the observer
to `0 100 0 0 0`, the second player to `0 100 4 180 0`. Write `normal` to the
observer's command file, wait a few seconds, then write `shot`. The command
file is consumed once per second; wait for each command's log before sending
the next. Screenshots go to the normal game screenshots directory.

Write `freelook`, wait, then `rotate`, wait. This holds the same simulated
Freelook key state as the existing world self-test and supplies 600 units of
mouse movement (90 degrees). Move the second player into the new camera
view, e.g. `tp ArcticDev2 -2 100 2 90 0`, then send `shot` again. The log must
say `freelook=true cameraYaw=90.0 body=0.0`; the second player's nametag must
remain readable and show main's existing badge artwork (this port does not change the badge style). Inspect both PNGs, rather
than accepting only the camera-angle log. Repeat on 1.8.9, 1.16.5, 1.19.2,
1.19.3, 1.20.4, 1.20.6, 1.21.11 and 26.3 to cover each resource-pack API.
The existing 1.13.2 adapter disables Freelook; this port does not enable it.

The server can move the second player to put its name in each view, but must
not rotate the observer's body after the normal screenshot. This tests
another real network player's name, rather than an own-name or named-mob
substitute. Stop both clients and the server after capturing the evidence.
