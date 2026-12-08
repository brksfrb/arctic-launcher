#!/usr/bin/env bash
# Proposal: the operator's personal Windows test build, faster.
#   scripts/pbuild-fast.sh BRANCH NAME        -> /home/claude/out/NAME-personal.exe
# Differences from the old script:
#  - the mod pack builds only $PACK_VERSIONS (default "1.8.9 26.2"); every other version is copied
#    from origin/main's pack, so the exe still runs them all (PACK_VERSIONS="1.8.9 1.21.11 26.2")
#  - ONE persistent cargo target dir, so Rust builds are incremental. It is reused by every branch, and
#    --locked keeps Cargo.lock honest. Builds queue on flock so two never write it at once.
set -euo pipefail
B=$1; N=$2
REPO=${REPO:-/home/claude/repos/arctic-launcher}
WORK=/home/claude/work-tmp
W=$(mktemp -d -p "$WORK" "pbuild-$N-XXXX")
export CARGO_TARGET_DIR=$WORK/pbuild-target
export GRADLE_USER_HOME=${GRADLE_USER_HOME:-$WORK/pbuild-gradle}
cleanup() {
  (cd "$W/mod" 2>/dev/null && ./gradlew --stop >/dev/null 2>&1) || true
  git -C "$REPO" worktree remove --force "$W" 2>/dev/null || rm -rf "$W"
}
trap cleanup EXIT

git -C "$REPO" fetch -q origin "$B" main
git -C "$REPO" worktree add -q --detach "$W" "origin/$B"
cd "$W"
sed -i 's/const PERSONAL_BUILD: bool = false/const PERSONAL_BUILD: bool = true/' crates/arctic-core/src/update/mod.rs
grep -q "const PERSONAL_BUILD: bool = true" crates/arctic-core/src/update/mod.rs   # fail if the sed missed
python3 mod/build.py --offline --jobs 2 --versions "${PACK_VERSIONS:-1.8.9 26.2}" --base-pack <(git show origin/main:mod/dist/arctic-client.pack)

mkdir -p "$CARGO_TARGET_DIR" /home/claude/out
flock "$WORK/pbuild-target.lock" \
  cargo xwin build --release --locked --target x86_64-pc-windows-msvc -p arctic-app
cp "$CARGO_TARGET_DIR/x86_64-pc-windows-msvc/release/arctic-launcher.exe" "/home/claude/out/$N-personal.exe"
echo "built /home/claude/out/$N-personal.exe"
