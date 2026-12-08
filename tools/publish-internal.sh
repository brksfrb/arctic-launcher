#!/usr/bin/env bash
# Build an internal test build of the launcher (Windows x64 + Linux x64) and publish it to the
# Arctic server's internal channel, which only accounts with the Internal Tester role can see.
#
#   tools/publish-internal.sh VERSION [NOTES]
#
# VERSION is the next public version plus `-int.N`, for example 0.7.2-int.15 while 0.7.1 is out:
# testers get it over 0.7.1 and 0.7.2-int.14, and move on to the public 0.7.2 when it ships.
# NOTES (markdown, optional) are shown in the update prompt and the "what's new" popup.
#
# Environment:
#   INTERNAL_ADMIN_KEY_FILE  (required) file holding the server's admin key; never printed.
#   INTERNAL_SERVER          server base URL (default: https://cosmetics.arcticlauncher.com).
#   INTERNAL_BY              who published it (default: git user.name).
#   INTERNAL_OS              platforms to build and upload (default: "windows linux").
#   INTERNAL_REBUILD_PACK=1  rebuild the Arctic Client pack (python3 mod/build.py) first; else the
#                            exe bundles the mod/dist/arctic-client.pack in this checkout.
#   ARCTIC_MSA_CLIENT_ID or ARCTIC_MSA_CLIENT_ID_FILE
#                            the public Azure client ID baked in for Microsoft sign-in.
#   CARGO_TARGET_DIR         build folder (default: target/ in the repository).
#
# The version goes in through ARCTIC_INTERNAL_VERSION at build time (see APP_VERSION in
# crates/arctic-core/src/lib.rs); Cargo.toml, Cargo.lock and the public release flow are untouched.
set -euo pipefail

die() {
    echo "publish-internal: $*" >&2
    exit 1
}

[ $# -ge 1 ] && [ $# -le 2 ] || die "usage: $0 VERSION [NOTES]"
VERSION=$1
NOTES=${2:-}
[[ $VERSION =~ ^([0-9]+)\.([0-9]+)\.([0-9]+)-int\.([0-9]+)$ ]] ||
    die "VERSION must look like 0.7.2-int.15 (next public version, -int.N)"
BASE="${BASH_REMATCH[1]}.${BASH_REMATCH[2]}.${BASH_REMATCH[3]}"

ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)
cd "$ROOT"

# The internal build must sort after the version in Cargo.toml, or testers would never get it.
CARGO_VERSION=$(grep -m1 '^version = ' Cargo.toml | cut -d '"' -f2)
CARGO_BASE=${CARGO_VERSION%%-*}
CARGO_BASE=${CARGO_BASE%%+*}
newest=$(printf '%s\n%s\n' "$CARGO_BASE" "$BASE" | sort -V | tail -n1)
if [ "$BASE" = "$CARGO_BASE" ]; then
    [ "$CARGO_VERSION" != "$CARGO_BASE" ] ||
        die "$VERSION is older than $CARGO_VERSION (Cargo.toml): use the next version, e.g. ${BASH_REMATCH[1]}.${BASH_REMATCH[2]}.$((BASH_REMATCH[3] + 1))-int.1"
    echo "publish-internal: warning: Cargo.toml is $CARGO_VERSION; $VERSION must sort after it" >&2
elif [ "$newest" != "$BASE" ]; then
    die "$VERSION is older than $CARGO_VERSION (Cargo.toml)"
fi

KEY_FILE=${INTERNAL_ADMIN_KEY_FILE:-}
[ -n "$KEY_FILE" ] || die "set INTERNAL_ADMIN_KEY_FILE to the file holding the admin key"
[ -r "$KEY_FILE" ] && [ -s "$KEY_FILE" ] || die "INTERNAL_ADMIN_KEY_FILE is not a readable, non-empty file"
SERVER=${INTERNAL_SERVER:-https://cosmetics.arcticlauncher.com}
SERVER=${SERVER%/}
BY=${INTERNAL_BY:-$(git config user.name || echo "${USER:-unknown}")}
PLATFORMS=${INTERNAL_OS:-windows linux}

if [ -z "${ARCTIC_MSA_CLIENT_ID:-}" ] && [ -n "${ARCTIC_MSA_CLIENT_ID_FILE:-}" ]; then
    ARCTIC_MSA_CLIENT_ID=$(tr -d '\r\n' <"$ARCTIC_MSA_CLIENT_ID_FILE")
fi
if [ -n "${ARCTIC_MSA_CLIENT_ID:-}" ]; then
    export ARCTIC_MSA_CLIENT_ID
else
    echo "publish-internal: warning: no ARCTIC_MSA_CLIENT_ID; Microsoft sign-in won't work in this build" >&2
fi

if [ -n "$(git status --porcelain --untracked-files=no)" ]; then
    echo "publish-internal: warning: the checkout has uncommitted changes; they go into the build" >&2
fi

TARGET=${CARGO_TARGET_DIR:-$ROOT/target}
export CARGO_TARGET_DIR=$TARGET
export ARCTIC_INTERNAL_VERSION=$VERSION

if [ "${INTERNAL_REBUILD_PACK:-}" = 1 ]; then
    echo "== Arctic Client pack"
    python3 mod/build.py
fi

urlencode() {
    python3 -c 'import sys, urllib.parse; print(urllib.parse.quote(sys.stdin.read(), safe=""))'
}
Q_VERSION=$(printf '%s' "$VERSION" | urlencode)
Q_NOTES=$(printf '%s' "$NOTES" | urlencode)
Q_BY=$(printf '%s' "$BY" | urlencode)

build() {
    case $1 in
    windows)
        echo "== Windows x64 ($VERSION)"
        (
            # Use the target rustflags in .cargo/config.toml, as release.yml does.
            unset RUSTFLAGS CARGO_ENCODED_RUSTFLAGS
            cargo xwin build --release --locked --target x86_64-pc-windows-msvc -p arctic-app 2>&1 |
                tee "$TARGET/internal-xwin.log"
        )
        if grep -q "could not embed exe icon" "$TARGET/internal-xwin.log"; then
            die "the Windows exe has no icon"
        fi
        ARTIFACT="$TARGET/x86_64-pc-windows-msvc/release/arctic-launcher.exe"
        ;;
    linux)
        echo "== Linux x64 ($VERSION)"
        cargo build --release --locked -p arctic-app
        ARTIFACT="$TARGET/release/arctic-launcher"
        ;;
    *) die "unknown platform '$1' in INTERNAL_OS (windows, linux)" ;;
    esac
    [ -s "$ARTIFACT" ] || die "build output $ARTIFACT is missing"
}

upload() {
    local os=$1 file=$2
    echo "== Upload $os: $(basename "$file") $(stat -c %s "$file") bytes, sha256 $(sha256sum "$file" | cut -d ' ' -f1)"
    # The key goes to curl through a pipe (printf is a shell builtin): never in argv, a file or the log.
    curl --fail-with-body --silent --show-error \
        -H @<(printf 'X-Admin-Key: %s\n' "$(tr -d '\r\n' <"$KEY_FILE")") \
        -T "$file" \
        "$SERVER/v1/internal/builds/$os?version=$Q_VERSION&notes=$Q_NOTES&by=$Q_BY"
    echo
}

declare -A BUILT=()
for os in $PLATFORMS; do
    build "$os"
    # Keep a copy: the next platform's build doesn't touch it, but a later run would.
    out="$TARGET/internal/$VERSION"
    mkdir -p "$out"
    cp "$ARTIFACT" "$out/"
    BUILT[$os]="$out/$(basename "$ARTIFACT")"
done
for os in $PLATFORMS; do
    upload "$os" "${BUILT[$os]}"
done
echo "published $VERSION to $SERVER for: $PLATFORMS"
