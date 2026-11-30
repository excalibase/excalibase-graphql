#!/usr/bin/env bash
# Runs presonar.sh end to end in a throwaway repo: a real violation on the branch fails it, a violation that only
# main has (the branch is behind main) does not. Needs PMD (presonar.sh --selftest provides it).
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
SCRIPT="$HERE/../presonar.sh"
tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT
export GIT_AUTHOR_NAME=t GIT_AUTHOR_EMAIL=t@t GIT_COMMITTER_NAME=t GIT_COMMITTER_EMAIL=t@t
cd "$tmp"
git init -q -b main
mkdir src
cp "$HERE/fixtures/Clean.java" src/Clean.java
cp "$HERE/fixtures/Trips.java" src/Old.java
git add -A && git commit -q -m base
git checkout -q -b feature
cp "$HERE/fixtures/Trips.java" src/Trips.java
git add -A && git commit -q -m "branch adds a violation"
git checkout -q main
cp "$HERE/fixtures/Clean.java" src/Old.java
git add -A && git commit -q -m "main rewrites Old.java"
git checkout -q feature

if out="$(BASE=main "$SCRIPT" 2>&1)"; then echo "FAIL: a real violation on the branch passed"; echo "$out"; exit 1; fi
grep -q "src/Trips.java" <<<"$out" || { echo "FAIL: branch violation not reported"; echo "$out"; exit 1; }
grep -q "CognitiveComplexity" <<<"$out" || { echo "FAIL: PMD finding missing"; exit 1; }
if grep -q "src/Old.java" <<<"$out"; then echo "FAIL: main's file was charged to the branch"; exit 1; fi

git reset -q --hard HEAD~1
BASE=main "$SCRIPT" >/dev/null 2>&1 || { echo "FAIL: a branch behind main with no changes of its own failed"; exit 1; }
echo ok
