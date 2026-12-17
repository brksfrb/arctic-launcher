#!/usr/bin/env bash
set -euo pipefail

# Fail if any ELF file under the given paths contains AVX/AVX2/AVX-512/FMA instructions.
# Bundled libraries must run on baseline x86-64 (Celeron/Pentium Silver have no AVX); a single
# VEX/EVEX instruction raises SIGILL there. Only disassembled code is inspected (objdump -d), and
# only the mnemonic and operand fields, so symbol names or data containing "ymm" never match.
(($# > 0)) || { echo "usage: $0 <file-or-dir>..." >&2; exit 2; }
command -v objdump >/dev/null || { echo "objdump not found" >&2; exit 2; }

# VEX/EVEX mnemonics all start with "v". These "v" mnemonics are not AVX (VMX and verr/verw).
non_avx='^(verr|verw|vmcall|vmclear|vmfunc|vmlaunch|vmmcall|vmptrld|vmptrst|vmread|vmresume|vmrun|vmsave|vmload|vmwrite|vmxoff|vmxon)$'

scan() {
  objdump -d --no-show-raw-insn -w "$1" 2>/dev/null | awk -v non_avx="$non_avx" '
    /^[[:space:]]*[0-9a-f]+:\t/ {
      line = $0
      sub(/^[[:space:]]*[0-9a-f]+:\t/, "", line)
      sub(/[[:space:]]*(#|<).*$/, "", line)          # drop comments and <symbol> annotations
      n = split(line, f, /[[:space:]]+/)
      op = f[1]
      if (op ~ /^(rep|repz|repnz|lock|bnd|notrack|data16)$/ && n > 1) op = f[2]
      bad = (op ~ /^v/ && op !~ non_avx) || line ~ /%[yz]mm[0-9]+/
      if (bad) { print "  " $0; if (++hits >= 5) exit }
    }
    END { exit hits > 0 ? 1 : 0 }'
}

status=0
checked=0
while IFS= read -r -d '' file; do
  [[ -f $file && ! -L $file ]] || continue
  [[ $(head -c4 -- "$file" | od -An -c | tr -d ' ') == '177ELF' ]] || continue
  checked=$((checked + 1))
  if ! hits=$(scan "$file"); then
    echo "AVX instructions in $file:" >&2
    printf '%s\n' "$hits" >&2
    status=1
  fi
done < <(find "$@" \( -type f -o -type l \) -print0)
((checked > 0)) || { echo "no ELF files found under: $*" >&2; exit 2; }
((status == 0)) && echo "No AVX instructions in $checked ELF file(s)."
exit "$status"
