#!/usr/bin/env bash
# The test shards of ci.yml: the matrix and test-shards.sh agree on the number, every class is in exactly one shard,
# no shard is empty, and the required check fails for every way a shard can end that is not success.
set -uo pipefail

root=$(cd "$(dirname "$0")/../.." && pwd)
workflow="$root/.github/workflows/ci.yml"
shards_sh="$root/scripts/ci/test-shards.sh"
failures=0
check() {
  local name=$1 expected=$2 actual=$3
  if [[ $expected == "$actual" ]]; then echo "ok   $name"; else echo "FAIL $name: expected '$expected', got '$actual'"; failures=$((failures + 1)); fi
}
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT

# job_field JOB FIELD: matrix | if | needs | continue | the run script of the step named FIELD
job_field() {
  python3 -I - "$workflow" "$1" "$2" <<'PY'
import sys, yaml
jobs = yaml.safe_load(open(sys.argv[1]))["jobs"]
job, field = jobs[sys.argv[2]], sys.argv[3]
if field == "matrix":
    print(",".join(str(v) for v in job["strategy"]["matrix"]["shard"]))
elif field == "if":
    print(job.get("if", ""))
elif field == "needs":
    n = job.get("needs", [])
    print(",".join([n] if isinstance(n, str) else n))
elif field == "continue":
    print(bool(job.get("continue-on-error")) or any(s.get("continue-on-error") for s in job["steps"]))
else:
    print(next(s["run"] for s in job["steps"] if s.get("name") == field))
PY
}

total=$(sed -n 's/^SHARDS=\${SHARDS:-\([0-9]*\)}$/\1/p' "$shards_sh")
check "test-shards.sh splits into 10 shards" 10 "$total"
check "the matrix starts every shard of test-shards.sh" "$(seq -s, 1 "$total")" "$(job_field test-shard matrix)"

: >"$tmp/selected"
empty=
for n in $(seq 1 "$total"); do
  classes=$(bash "$shards_sh" select "$n" | tr ',' '\n')
  [[ -n $classes ]] || empty+=" $n"
  printf '%s\n' "$classes" | sed '/^$/d' >>"$tmp/selected"
done
check "no shard is empty" "" "$empty"
check "every class is selected once" "$(bash "$shards_sh" all | sort -u)" "$(sort "$tmp/selected")"

# The step that stands for the required check, run as the workflow runs it.
gate=$(job_field test "Every shard has to have passed")
for result in failure cancelled skipped ""; do
  SHARDS_RESULT=$result bash -eo pipefail -c "$gate" >/dev/null 2>&1
  check "the required check is red when the shards end as '$result'" 1 "$?"
done
# A skipped job counts as passing for a required check, and a cancelled run skips everything guarded by !cancelled().
check "the required check also runs when the run is cancelled" '${{ always() }}' "$(job_field test if)"
SHARDS_RESULT=success bash -eo pipefail -c "$gate" >/dev/null 2>&1
check "the required check passes when every shard passed" 0 "$?"
check "no step of a shard or of the check ignores a failure" "False False" "$(job_field test-shard continue) $(job_field test continue)"

# A shard step: an empty class list must not reach Maven (-Dtest= with nothing would not be this shard's tests),
# and a failing Maven fails the step.
run_step=$(job_field test-shard "Run this shard's tests with coverage")
run_step=${run_step//'${{ env.MAVEN_CLI_OPTS }}'/}
mkdir -p "$tmp/scripts/ci" "$tmp/bin"
printf '#!/bin/sh\nprintf "%%s\\n" "$FAKE_CLASSES"\n' >"$tmp/scripts/ci/test-shards.sh"
printf '#!/bin/sh\necho ran >>"%s/mvn.log"\nexit "$FAKE_MVN"\n' "$tmp" >"$tmp/bin/mvn"
chmod +x "$tmp/scripts/ci/test-shards.sh" "$tmp/bin/mvn"
step() { (cd "$tmp" && PATH="$tmp/bin:$PATH" SHARD=1 FAKE_CLASSES=$1 FAKE_MVN=$2 bash -eo pipefail -c "$run_step" >/dev/null 2>&1); }
step "" 0
check "an empty shard is red" 1 "$?"
check "an empty shard does not start Maven" "" "$(cat "$tmp/mvn.log" 2>/dev/null)"
step "a.BTest" 1
check "a failing Maven fails the shard" 1 "$?"
step "a.BTest" 0
check "a passing Maven passes the shard" 0 "$?"

[[ $failures -eq 0 ]] || { echo "$failures check(s) failed"; exit 1; }
echo "all shard checks passed"
