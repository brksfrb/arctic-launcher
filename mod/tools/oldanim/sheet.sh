#!/bin/bash
# sheet.sh <out.png> <crop WxH+X+Y> <name1,name2,...> <dirA> <dirB> ...  : rows = dirs, columns = shots
out=$1; crop=$2; IFS=, read -ra names <<< "$3"; shift 3
args=()
for d in "$@"; do for n in "${names[@]}"; do args+=("$d/$n.png"); done; done
montage "${args[@]}" -crop $crop +repage -tile ${#names[@]}x -geometry 420x+2+2 $out
