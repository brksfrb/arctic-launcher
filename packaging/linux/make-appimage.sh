#!/usr/bin/env bash
# Package the Linux launcher binary and its PNG icon into an x86_64 AppImage.
#
# Usage: packaging/linux/make-appimage.sh <arctic-launcher-bin> <icon.png> [output.AppImage]
set -euo pipefail

BIN="${1:?path to arctic-launcher binary}"
ICON="${2:?path to 256x256 icon.png}"
HERE="$(cd "$(dirname "$0")" && pwd)"
ROOT="$(cd "$HERE/../.." && pwd)"
OUT="${3:-$ROOT/dist/arctic-launcher-linux-x64.AppImage}"

APP_ID="com.arcticlauncher.ArcticLauncher"
DESKTOP_SRC="$ROOT/packaging/flatpak/$APP_ID.desktop"

APPIMAGETOOL_URL="https://github.com/AppImage/appimagetool/releases/download/1.9.1/appimagetool-x86_64.AppImage"
APPIMAGETOOL_SHA256="e8c1169c4af66c3184d7ee110713d4be04befe671fa358e2c1591ee840553b03"

[ -f "$BIN" ] || { echo "Missing launcher binary: $BIN" >&2; exit 1; }
[ -f "$ICON" ] || { echo "Missing launcher icon: $ICON" >&2; exit 1; }
[ -f "$DESKTOP_SRC" ] || { echo "Missing desktop entry: $DESKTOP_SRC" >&2; exit 1; }

WORK="$(mktemp -d)"
trap 'rm -rf -- "$WORK"' EXIT

APPDIR="$WORK/ArcticLauncher.AppDir"
mkdir -p \
  "$APPDIR/usr/bin" \
  "$APPDIR/usr/share/applications" \
  "$APPDIR/usr/share/icons/hicolor/256x256/apps"

install -Dm755 "$BIN" "$APPDIR/usr/bin/arctic-launcher"
install -Dm644 "$ICON" "$APPDIR/$APP_ID.png"
install -Dm644 "$ICON" "$APPDIR/.DirIcon"
install -Dm644 "$ICON" "$APPDIR/usr/share/icons/hicolor/256x256/apps/$APP_ID.png"
install -Dm644 "$DESKTOP_SRC" "$APPDIR/$APP_ID.desktop"
install -Dm644 "$DESKTOP_SRC" "$APPDIR/usr/share/applications/$APP_ID.desktop"

cat > "$APPDIR/AppRun" <<'EOF'
#!/bin/sh
set -eu
HERE=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
export PATH="$HERE/usr/bin${PATH:+:$PATH}"
exec "$HERE/usr/bin/arctic-launcher" "$@"
EOF
chmod 755 "$APPDIR/AppRun"

if command -v desktop-file-validate >/dev/null 2>&1; then
  desktop-file-validate "$APPDIR/$APP_ID.desktop"
fi

TOOL="${APPIMAGETOOL:-}"
if [ -z "$TOOL" ] && command -v appimagetool >/dev/null 2>&1; then
  TOOL="$(command -v appimagetool)"
fi
if [ -z "$TOOL" ]; then
  TOOL="$WORK/appimagetool-x86_64.AppImage"
  curl --fail --location --retry 3 --output "$TOOL" "$APPIMAGETOOL_URL"
  printf '%s  %s\n' "$APPIMAGETOOL_SHA256" "$TOOL" | sha256sum -c -
  chmod 755 "$TOOL"
fi

mkdir -p "$(dirname "$OUT")"
rm -f "$OUT"
ARCH=x86_64 APPIMAGE_EXTRACT_AND_RUN=1 "$TOOL" --no-appstream "$APPDIR" "$OUT"
chmod 755 "$OUT"
echo "Built $OUT"
