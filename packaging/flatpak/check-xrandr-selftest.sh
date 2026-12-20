#!/usr/bin/env bash
# Exercise check-xrandr.sh's decisions with simulated runners (no Flatpak needed).
set -uo pipefail
here=$(cd -- "$(dirname -- "$0")" && pwd)
tmp=$(mktemp -d); trap 'rm -rf -- "$tmp"' EXIT
# Fake runner. MODE: ok | ok-noldd | missing-lib | glibc | noversion | loader-run
cat > "$tmp/runner" <<'R'
#!/usr/bin/env bash
case "$1" in
  sh) [[ $MODE == ok-noldd ]] && exit 1 || exit 0 ;;
  ldd)
    case $MODE in
      missing-lib) echo '	libXrandr.so.2 => not found'; exit 0 ;;
      glibc) echo "xrandr: /lib/libc.so.6: version \`GLIBC_2.99' not found"; exit 0 ;;
      *) echo '	libX11.so.6 => /usr/lib/libX11.so.6'; exit 0 ;;
    esac ;;
  env) echo '	libX11.so.6 => /usr/lib/libX11.so.6'; exit 0 ;;
  *)
    case $MODE in
      noversion) echo "Can't open display"; exit 1 ;;
      loader-run) echo 'xrandr: error while loading shared libraries: libXrandr.so.2'; exit 127 ;;
      *) echo 'xrandr program version       1.5.2'; echo "Can't open display"; exit 1 ;;
    esac ;;
esac
R
chmod +x "$tmp/runner"
fail=0
expect() { # want-exit mode
  MODE=$2 bash "$here/check-xrandr.sh" /app/bin/xrandr "$tmp/runner" >/dev/null 2>&1; got=$?
  [[ $got == "$1" ]] || { echo "check-xrandr-selftest: mode $2 exited $got, wanted $1" >&2; fail=1; }
}
expect 0 ok
expect 0 ok-noldd
expect 1 missing-lib
expect 1 glibc
expect 1 noversion
expect 1 loader-run
exit $fail
