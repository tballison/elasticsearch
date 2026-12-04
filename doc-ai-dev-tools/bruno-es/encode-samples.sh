#!/bin/sh
# Regenerates samples/b64/<file>.js (base64 of each sample) for Bruno's default "safe" script mode.
set -e
cd "$(dirname "$0")/samples"
mkdir -p b64
rm -f b64/*.js
for f in *; do
  [ -f "$f" ] || continue
  printf 'module.exports = "%s";\n' "$(base64 < "$f" | tr -d '\n')" > "b64/$f.js"
done
ls -l b64
