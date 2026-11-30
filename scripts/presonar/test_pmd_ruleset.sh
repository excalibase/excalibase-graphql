#!/usr/bin/env bash
# Every PMD rule in pmd-ruleset.xml flags its fixture; the clean fixture stays quiet. Needs PMD (presonar.sh installs it).
set -euo pipefail
cd "$(dirname "$0")"
PMD="${PMD:-$HOME/.cache/presonar/pmd-bin-7.30.0/bin/pmd}"
out="$("$PMD" check --no-cache --no-progress --no-fail-on-violation -f csv -R pmd-ruleset.xml -d fixtures/Trips.java)"
for rule in CognitiveComplexity ExcessiveParameterList AvoidDuplicateLiterals UnnecessaryImport \
            UnusedLocalVariable LambdaCanBeMethodReference UnnecessaryLocalBeforeReturn UncommentedEmptyMethodBody; do
  grep -q "\"$rule\"" <<<"$out" || { echo "FAIL: $rule did not fire on Trips.java"; exit 1; }
done
grep -q 'Trips.java","3","10"' <<<"$out" || { echo "FAIL: 8 parameters not flagged"; exit 1; }
[ "$(grep -c '"ExcessiveParameterList"' <<<"$out")" = 1 ] || { echo "FAIL: 7 parameters flagged"; exit 1; }
clean="$("$PMD" check --no-cache --no-progress --no-fail-on-violation -f csv -R pmd-ruleset.xml -d fixtures/Clean.java | tail -n +2)"
[ -z "$clean" ] || { echo "FAIL: Clean.java flagged:"; echo "$clean"; exit 1; }
echo "ok"
