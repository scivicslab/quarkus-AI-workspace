#!/bin/bash
# Copies one run from its PVC (/src, read-only) to the shared storage (/results) and compares every file by sha256.
# Environment: DEST (path below /results). Prints "COPIED <n>" only when all files are the same.
set -euo pipefail
D="/results/$DEST"
[ -s /src/run/run.json ] || { echo "NO run.json in the PVC"; exit 4; }
sums() { (cd "$1" && find . -type f -print0 | LC_ALL=C sort -z | xargs -0 sha256sum); }
sums /src/run > /tmp/src.sums
# A second collect after a failed scoring finds the copy in place; it only has to be the same.
if [ -e "$D/files" ]; then
  sums "$D/files" > /tmp/dst.sums
  cmp /tmp/src.sums /tmp/dst.sums || { echo "ANOTHER RUN IS IN $DEST/files"; exit 3; }
  echo "COPIED $(wc -l < /tmp/src.sums)"; exit 0
fi
mkdir -p "$D"; rm -rf "$D/files.partial"
cp -rP --preserve=timestamps,mode /src/run "$D/files.partial"
sums "$D/files.partial" > /tmp/dst.sums
cmp /tmp/src.sums /tmp/dst.sums
# A symbolic link would point out of the copy, so its target is written down and the link is removed.
(cd "$D/files.partial" && find . -type l -printf '%P -> %l\n') > /tmp/links
[ ! -s /tmp/links ] || { cp /tmp/links "$D/symlinks.txt"; find "$D/files.partial" -type l -delete; }
mv "$D/files.partial" "$D/files"
echo "COPIED $(wc -l < /tmp/src.sums)"
