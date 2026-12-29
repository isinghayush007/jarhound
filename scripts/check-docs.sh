#!/bin/sh
set -eu
fail=0
for file in README.md docs/*.md; do
  for link in $(grep -oE '\]\([^)#]+' "$file" | sed 's/^](//' | grep -vE '^(https?:|mailto:)'); do
    dir=$(dirname "$file")
    [ -e "$dir/$link" ] || { echo "$file: missing link target $link" >&2; fail=1; }
  done
done
for cls in $(grep -ohE '\b[A-Z][A-Za-z0-9]+\.java\b' README.md docs/*.md | sort -u); do
  find . -path ./.git -prune -o -name "$cls" -print -quit | grep -q . || { echo "missing class $cls" >&2; fail=1; }
done
exit "$fail"
