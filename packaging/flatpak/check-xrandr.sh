#!/usr/bin/env bash
# Check that an xrandr binary can load and start in a runtime. Usage: check-xrandr.sh <binary> <runner...>
# where <runner...> runs a command in that runtime (the build uses `flatpak build <dir>`).
# Primary check: every shared library resolves and every glibc symbol version exists (ldd, or the
# loader's own trace when the runtime has no ldd). Secondary: `--version` prints its version line.
# That command opens no display when run without one, so it exits 1 afterwards; the exit code is
# ignored and only loader/linker errors or a missing version line fail the check.
set -uo pipefail
bin=${1:?xrandr binary path inside the runtime}
shift
(($#)) || { echo "check-xrandr: runner command required" >&2; exit 2; }

bad='not found|error while loading shared libraries|version `GLIBC|cannot open shared object|symbol lookup error|No such file'

if "$@" sh -c 'command -v ldd >/dev/null 2>&1'; then
  linkage=$("$@" ldd "$bin" 2>&1) || { echo "ldd failed on $bin:" >&2; echo "$linkage" >&2; exit 1; }
else
  linkage=$("$@" env LD_TRACE_LOADED_OBJECTS=1 "$bin" 2>&1) || { echo "loader trace failed on $bin:" >&2; echo "$linkage" >&2; exit 1; }
fi
if grep -Eq "$bad" <<<"$linkage"; then
  echo "$bin has unresolved libraries or symbol versions in this runtime:" >&2
  echo "$linkage" >&2
  exit 1
fi

run=$("$@" "$bin" --version 2>&1) || true
if grep -Eq "$bad" <<<"$run" || ! grep -q 'xrandr program version' <<<"$run"; then
  echo "$bin does not start in this runtime:" >&2
  echo "$run" >&2
  exit 1
fi
