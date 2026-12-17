#!/usr/bin/env bash
set -euo pipefail

# Checks that check-no-avx.sh flags AVX code, passes baseline code, and ignores "ymm" in data/symbol names (the test source contains both).
here=$(cd -- "$(dirname -- "$0")" && pwd)
tmp=$(mktemp -d -p "${TMPDIR:-$HOME/work-tmp}")
trap 'rm -rf -- "$tmp"' EXIT
mkdir -p "$tmp/avx" "$tmp/base"
cat > "$tmp/t.c" <<'C'
const char *note = "ymm0 zmm1 vmovdqa vzeroupper";
int ymm0_symbol(const float *a, const float *b, float *o, int n) {
  for (int i = 0; i < n; i++) o[i] = a[i] * b[i] + o[i];
  return n;
}
C
gcc -O3 -shared -fPIC -march=x86-64 -mtune=generic -mno-avx -mno-avx2 -o "$tmp/base/libbase.so" "$tmp/t.c"
gcc -O3 -shared -fPIC -march=haswell -o "$tmp/avx/libavx.so" "$tmp/t.c"

bash "$here/check-no-avx.sh" "$tmp/base" >/dev/null || { echo "FAIL: baseline library flagged" >&2; exit 1; }
if bash "$here/check-no-avx.sh" "$tmp/avx" >/dev/null 2>&1; then
  echo "FAIL: AVX library not flagged" >&2; exit 1
fi
echo "check-no-avx self-test passed"
