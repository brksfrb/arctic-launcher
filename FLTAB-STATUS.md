# Arctic tab icon and own cosmetics status

Worktree: /home/claude/repos/arctic-launcher-tabicon-instant
Branch: fix/tab-icon-instant; base HEAD remains 41bcf31d.

Implementation and all validation are complete. Committing remains blocked by read-only Git metadata, despite the expanded writable roots. All requested source changes and regression tests remain in this worktree. This status file is intentionally untracked.

## Root cause

Joins had no immediate presence or own-look request. Looks.start scheduled the first check-in after 10 seconds, then polled every 10 seconds. A join therefore waited 0–10 seconds depending on the poll phase (about 5 seconds on average). After a successful first check-in, the local cached look was deleted and another lookup was queued. Until that reply arrived, both the local badge and lookFor() could have no data. There was also no startup prefetch for the own look.

The 5-second SESSION_REREAD_MS is a separate gate for a missing launcher token, not a delay for an already signed-in player. A recent unsuccessful session-file read could defer a token that became available just before joining. Previously that read was only reached through the 10-second presence poll.

Other players' cache entries were not cleared on join. Positive cached Arctic presence already displayed immediately; unknown tab entries depended on rendering or cosmetics code to queue lookups. This is shared core behavior on 26.2 and other Minecraft versions, not a Polarium issue. No game launch was performed to measure Burak's exact wall-clock timing.

## Changes

- ArcticClient.java calls Looks.tick on every client tick, including menus, to detect joining and leaving promptly.
- Platform.java adds a game-thread tab-player UUID snapshot; FabricPlatform.java and LegacyPlatform.java implement it.
- Looks.java detects world/UUID transitions independently of successful check-ins; immediately queues join work; preserves cached looks; and uses signed-in local session or positive cached presence for the shared tab/name-tag badge source.
- The own account look is prefetched immediately at signed-in client startup and fetched immediately on join when missing/stale, before waiting for a check-in response. Fresh cached skin, cape and worn cosmetics remain available through lookFor() without HTTP completion. Offline-server UUIDs can reuse the newest account look; a newer empty world look still correctly removes cosmetics.
- Join explicitly rereads an available launcher session without waiting for SESSION_REREAD_MS. Background rereads remain throttled, through the existing one-second lookup task.
- All tab-list entries are queued proactively using existing TTLs, including entries arriving after the first join tick.
- The ordinary 10-second presence poll, 1-minute heartbeat, lookup TTLs, retries and batch size remain unchanged. Network I/O remains off the game/render thread.
- LooksJoinTest.java adds eight fake-platform/transport tests: join requests own data before check-in; cached own skin/cape/worn cosmetics are available on the first tick without HTTP; offline-UUID cached reuse; startup prefetch; a slow check-in does not delay own-look availability; a recent session read does not delay joining; unsigned strangers/local players need positive evidence; and a newer empty look does not resurrect removed cosmetics. Reconnects, direct server switches and cached other Arctic users are covered too.

Changed files (six source/test files):
- mod/core/src/main/java/com/arcticlauncher/client/ArcticClient.java
- mod/core/src/main/java/com/arcticlauncher/client/Platform.java
- mod/core/src/main/java/com/arcticlauncher/client/looks/Looks.java
- mod/versions/fabric/src/main/java/com/arcticlauncher/mod/FabricPlatform.java
- mod/versions/legacy/src/main/java/com/arcticlauncher/legacy/LegacyPlatform.java
- mod/core/src/test/java/com/arcticlauncher/client/looks/LooksJoinTest.java

## Validation and exit codes

Environment: JAVA_HOME=/usr/lib/jvm/java-25-openjdk-amd64, PATH includes its bin directory, GRADLE_USER_HOME=/home/claude/.gradle. Every heavy command used taskset -c 12-15,28-31. Gradle used --max-workers=2 --no-daemon. No Gradle cache copies were made during this continuation.

- mod/gradlew -p mod/core test --offline --no-daemon --max-workers=2: exit 0. 247 tests total: 245 passed, 2 existing skips, 0 failures/errors. All 8 join regression tests passed. The skips were ReplayStorageBenchmarkTest.twoHoursWith32MovingEntities and CatalogEmotesTest.everyCatalogEmoteParses. Log: /home/claude/logs/fltab-core.log.
- python3 mod/check.py --offline with ARCTIC_GRADLE_FLAGS="--no-daemon --max-workers=2": exit 0. Ran the full sweep to completion: all 32 targets passed compilation and hook checks, including 26.2, 26.3 and Forge 1.8.9. Log: /home/claude/logs/fltab-check.log.
- mod/gradlew -p mod/versions/fabric jar --offline --no-daemon --max-workers=2 -Pminecraft_version=26.2 -Pcovers=26.2: exit 0, from the finished source after the cached-look fallback refinement. Log: /home/claude/logs/fltab-26.2-build.log.
- Same jar build with minecraft_version/covers=26.3: exit 0. Log: /home/claude/logs/fltab-26.3-build.log.
- git diff --check: exit 0.
- Rust untouched; cargo skipped. No real in-game launch or Windows exe.

The previous sandbox's Gradle initialization failures and /tmp exhaustion are superseded by these successful checks. This continuation used the real Gradle cache in place.

## Commit and cleanup

Commit SHA: none. Both git add and git commit exited 128. Exact error:

fatal: Unable to create '/home/claude/repos/arctic-launcher/.git/worktrees/arctic-launcher-tabicon-instant/index.lock': Read-only file system

The broad /home/claude/repos writable root did not make this Git metadata path writable. A commit cannot be created in the current sandbox. Intended commit message: "Load own cosmetics and Arctic badges immediately on join". The coordinator must make the shared Git metadata writable or stage and commit the six source/test files externally. Do not include FLTAB-STATUS.md in that commit.

Removed all generated mod/**/build directories, project-local .gradle directories and the generated Forge jar. Restored the wrapper's original non-executable permission. Existing shared Gradle dependencies were left in place. The client pack was neither rebuilt nor modified. No push, PR, merge, tag, production/container operation, other-worktree edit, or write to /home/claude/rc-target-win occurred.

This report is also copied to /home/claude/logs/tabicon-instant-status.md.

FLTAB RESULT: partial Immediate own cosmetics and badges are implemented and all tests and 32 targets pass, but read-only Git metadata prevents the commit. none
