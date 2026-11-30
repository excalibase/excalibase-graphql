#!/usr/bin/env bash
# Pre-push check for the SonarCloud rules that fail our PRs (see docs/CONTRIBUTING.md, section Sonar pre-check).
#   scripts/presonar.sh                       PMD + rule checks on the lines this branch changed
#   scripts/presonar.sh --selftest            check the PMD rule set against its fixtures
#   scripts/presonar.sh --coverage REPORT...  also gate new-code coverage at 80% from JaCoCo XML reports
# BASE=origin/main overrides the comparison point. Linux only: needs GNU grep and coreutils (sha256sum), and the
# pinned PMD zip needs Java.
set -euo pipefail

BASE="${BASE:-origin/main}"
SELF="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT="$(git rev-parse --show-toplevel)"
CACHE="${PRESONAR_CACHE:-$HOME/.cache/presonar}"
PMD_VERSION=7.30.0
PMD_SHA256=14fbf34dbcb51e895e27c33898cd6d7e9d028b1cc22ae23a5e8b100f7538446e

install_pmd() {
  local dir="$CACHE/pmd-bin-$PMD_VERSION"
  if [ ! -x "$dir/bin/pmd" ]; then
    mkdir -p "$CACHE"
    local zip="$CACHE/pmd-$PMD_VERSION.zip"
    curl -fsSL -o "$zip" "https://github.com/pmd/pmd/releases/download/pmd_releases%2F$PMD_VERSION/pmd-dist-$PMD_VERSION-bin.zip"
    echo "$PMD_SHA256  $zip" | sha256sum -c - >&2
    unzip -q -o "$zip" -d "$CACHE"
  fi
  echo "$dir/bin/pmd"
}

cd "$ROOT"
if [ "${1:-}" = "--selftest" ]; then
  PMD="$(install_pmd)" "$SELF/presonar/test_pmd_ruleset.sh"
  PMD="$(install_pmd)" "$SELF/presonar/test_e2e.sh"
  exit
fi
git rev-parse --verify -q "$BASE" >/dev/null || { echo "presonar: $BASE not found; run git fetch origin main" >&2; exit 2; }
MERGE_BASE="$(git merge-base "$BASE" HEAD)"
mapfile -t files < <(git diff --name-only --diff-filter=d "$MERGE_BASE" -- '*.java' ':!scripts/presonar/fixtures')
if [ "${#files[@]}" -eq 0 ]; then
  echo "presonar: no Java changes against $BASE"
  exit 0
fi

status=0
echo "presonar: PMD on ${#files[@]} changed files, lines changed against $BASE"
report="$(mktemp)"
trap 'rm -f "$report" "$report.err"' EXIT
"$(install_pmd)" check --no-cache --no-progress --no-fail-on-violation -f csv \
  -R "$SELF/presonar/pmd-ruleset.xml" -d "$(IFS=,; echo "${files[*]}")" > "$report" 2> "$report.err" \
  || { cat "$report.err" >&2; exit 2; }
python3 "$SELF/presonar/pmd_filter.py" --base "$BASE" --report "$report" || status=1

echo "presonar: rule checks"
python3 "$SELF/presonar/java_rules.py" --base "$BASE" || status=1

if [ "${1:-}" = "--coverage" ]; then
  shift
  [ "$#" -gt 0 ] || { echo "presonar: --coverage needs JaCoCo XML report paths" >&2; exit 2; }
  python3 "$SELF/presonar/newcov.py" --format jacoco --profile "$@" --base "$BASE" || status=1
fi
exit $status
