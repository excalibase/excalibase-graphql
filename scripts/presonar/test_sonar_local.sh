#!/usr/bin/env bash
# Checks for scripts/sonar-local.sh with shimmed curl/docker: no server needed.
# shellcheck disable=SC2329,SC2317,SC2015,SC1091 # the t_ functions run through the loop at the bottom; the sourced script is checked on its own
set -uo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
SCRIPT="$HERE/../sonar-local.sh"
FAILED=0
TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT
export GIT_AUTHOR_NAME=t GIT_AUTHOR_EMAIL=t@t GIT_COMMITTER_NAME=t GIT_COMMITTER_EMAIL=t@t

new_repo() {
  local repo; repo="$(mktemp -d -p "$TMP")"
  git -C "$repo" init -q -b main
  echo a > "$repo/a"; git -C "$repo" add -A; git -C "$repo" commit -q -m base
  git -C "$repo" checkout -q -b feature
  echo b > "$repo/b"; git -C "$repo" add -A; git -C "$repo" commit -q -m change
  echo "$repo"
}

# Run a command with a deadline so that a hang becomes a failure (143), not a stuck test run.
bounded() {
  local secs=$1 pid watchdog rc; shift
  "$@" & pid=$!
  ( sleep "$secs"; kill "$pid" 2>/dev/null ) & watchdog=$!
  wait "$pid"; rc=$?
  kill "$watchdog" 2>/dev/null; wait "$watchdog" 2>/dev/null
  return "$rc"
}

# Source the script inside a throwaway repo, with credentials in a private directory and shims first on PATH.
load() {
  REPO="$(new_repo)"; cd "$REPO" || return 1
  export PRESONAR_CONF="$REPO/.conf" BASE=main SHIM_LOG="$REPO/shim.log" SHIM_STDIN="$REPO/shim.stdin"
  export SHIM_ROUTES="$REPO/routes" PRESONAR_SONAR_DIR="$REPO/sonar-data"
  echo 262144 > "$REPO/map-count"; export PRESONAR_MAP_COUNT_FILE="$REPO/map-count"
  mkdir -p "$PRESONAR_CONF" "$REPO/bin" "$SHIM_ROUTES"
  cat > "$REPO/bin/curl" <<'SHIM'
#!/usr/bin/env bash
printf '%s\n' "$*" >> "$SHIM_LOG"
case " $* " in *" -K - "*) cat >> "$SHIM_STDIN" ;; esac
# Canned answers per endpoint: $SHIM_ROUTES/<endpoint>.<n> for the n-th call, else $SHIM_ROUTES/<endpoint>.
endpoint="$(grep -oE '/api/[a-z_/]+' <<<"$*" | head -1 | sed 's|^/api/||; s|/|_|g')"
if [ -n "$endpoint" ] && [ -n "${SHIM_ROUTES:-}" ]; then
  n=$(( $(cat "$SHIM_ROUTES/$endpoint.count" 2>/dev/null || echo 0) + 1 )); echo "$n" > "$SHIM_ROUTES/$endpoint.count"
  for f in "$SHIM_ROUTES/$endpoint.$n" "$SHIM_ROUTES/$endpoint"; do [ -f "$f" ] && { cat "$f"; break; }; done
  for f in "$SHIM_ROUTES/$endpoint.$n.exit" "$SHIM_ROUTES/$endpoint.exit"; do [ -f "$f" ] && exit "$(cat "$f")"; done
fi
[ -z "${SHIM_CURL_OUT:-}" ] || printf '%s' "$SHIM_CURL_OUT"
exit "${SHIM_CURL_EXIT:-0}"
SHIM
  cat > "$REPO/bin/docker" <<'SHIM'
#!/usr/bin/env bash
printf 'docker %s\n' "$*" >> "$SHIM_LOG"
if [ "${1:-}" = inspect ] && [ -n "${SHIM_DOCKER_INSPECT_EXIT:-}" ] && [ "${2:-}" != "-f" ]; then exit "$SHIM_DOCKER_INSPECT_EXIT"; fi
[ -z "${SHIM_DOCKER_OUT:-}" ] || printf '%s\n' "$SHIM_DOCKER_OUT"
exit "${SHIM_DOCKER_EXIT:-0}"
SHIM
  chmod +x "$REPO/bin/curl" "$REPO/bin/docker"
  PATH="$REPO/bin:$PATH"
  # shellcheck source=../sonar-local.sh
  source "$SCRIPT"
  set +e
}

t_cleanup_trap_removes_the_merge_base_worktree() {
  load
  admin() { echo '{}'; }; analyse() { :; }; wait_for_analysis() { :; }; report() { :; }; up() { return 0; }
  ( main scan ) >/dev/null 2>"$REPO/err" || { cat "$REPO/err"; return 1; }
  [ "$(git worktree list | wc -l)" = 1 ] || { echo "temp worktree left behind"; return 1; }
}

t_admin_password_stays_out_of_the_command_line() {
  load
  echo "S3cretPw" > "$ADMIN_FILE"
  admin "$URL/api/x" >/dev/null
  if grep -q S3cretPw "$SHIM_LOG"; then echo "password on the command line"; return 1; fi
  grep -q 'user = "admin:S3cretPw"' "$SHIM_STDIN" || { echo "password not passed on stdin"; return 1; }
}

t_failed_password_change_leaves_no_files() {
  load
  export SHIM_CURL_EXIT=22
  ( set_admin_password ) >/dev/null 2>&1 && { echo "should have failed"; return 1; }
  [ ! -e "$ADMIN_FILE" ] && [ ! -e "$ADMIN_FILE.new" ] || { echo "credential file left behind"; return 1; }
}

t_failed_token_request_leaves_no_file() {
  load
  echo "S3cretPw" > "$ADMIN_FILE"
  export SHIM_CURL_OUT='{}'
  ( create_token ) >/dev/null 2>&1 && { echo "an empty token was accepted"; return 1; }
  [ ! -e "$TOKEN_FILE" ] || { echo "token file written"; return 1; }
  export SHIM_CURL_OUT='{"token":"abc123"}'
  create_token >/dev/null 2>&1 || return 1
  [ "$(cat "$TOKEN_FILE")" = abc123 ] && [ "$(stat -c %a "$TOKEN_FILE")" = 600 ] || { echo "token not stored mode 600"; return 1; }
}

t_empty_credential_files_count_as_missing() {
  load
  : > "$ADMIN_FILE"; : > "$TOKEN_FILE"
  set_admin_password() { echo p > "$ADMIN_FILE"; touch "$REPO/did-password"; }
  create_token() { echo t > "$TOKEN_FILE"; touch "$REPO/did-token"; }
  import_profiles() { :; }; create_gate() { :; }
  first_time_setup
  [ -e "$REPO/did-password" ] && [ -e "$REPO/did-token" ] || { echo "empty files were trusted"; return 1; }
}

t_server_wait_times_out_with_a_clear_message() {
  load
  up() { return 1; }
  PRESONAR_START_TIMEOUT=1 PRESONAR_POLL=1 bounded 15 wait_up 2>"$REPO/err"
  [ $? = 1 ] || { echo "wait_up did not give up in time"; return 1; }
  grep -q "did not come up" "$REPO/err" || { echo "unclear message"; return 1; }
}

t_start_fails_with_the_logs_hint_when_the_server_never_comes_up() {
  load
  up() { return 1; }
  export SHIM_DOCKER_INSPECT_EXIT=1 PRESONAR_START_TIMEOUT=1 PRESONAR_POLL=1
  ( bounded 20 start ) >/dev/null 2>"$REPO/err"
  [ $? = 2 ] || { echo "start did not exit 2 on a timeout"; return 1; }
  grep -q "docker logs" "$REPO/err" || { echo "no docker logs hint"; return 1; }
  if grep -q "change_password" "$SHIM_LOG" || [ -e "$PRESONAR_SONAR_DIR/.configured-1" ]; then echo "start carried on into setup after the timeout"; return 1; fi
}

t_start_stops_with_the_sysctl_hint_when_max_map_count_is_too_low() {
  load
  echo 65530 > "$PRESONAR_MAP_COUNT_FILE"
  ( bounded 20 start ) >/dev/null 2>"$REPO/err"
  [ $? = 2 ] || { echo "start did not exit 2"; return 1; }
  grep -q "sysctl -w vm.max_map_count=262144" "$REPO/err" || { echo "no sysctl hint"; return 1; }
  if grep -q "^docker" "$SHIM_LOG" 2>/dev/null; then echo "docker ran despite the low setting"; return 1; fi
}

t_start_refuses_an_existing_container_from_another_image() {
  load
  up() { return 0; }
  export SHIM_DOCKER_OUT="sonarqube:latest"
  ( bounded 20 start ) >/dev/null 2>"$REPO/err"
  [ $? = 2 ] || { echo "start accepted the wrong image"; return 1; }
  grep -q "pinned" "$REPO/err" || { echo "unclear message"; return 1; }
  if grep -q "^docker start" "$SHIM_LOG"; then echo "started the wrong container"; return 1; fi
}

t_existing_container_must_be_the_pinned_image() {
  load
  export SHIM_DOCKER_OUT="sonarqube:latest"
  check_container_image 2>"$REPO/err" && { echo "accepted an unpinned container"; return 1; }
  grep -q "pinned" "$REPO/err" || { echo "unclear message"; return 1; }
  export SHIM_DOCKER_OUT="$SONAR_IMAGE"
  check_container_image || { echo "refused the pinned image"; return 1; }
}

t_gate_must_have_exactly_the_sonarcloud_conditions() {
  load
  local good bad_extra bad_threshold
  good='{"conditions":[{"metric":"new_security_rating","op":"GT","error":"1"},{"metric":"new_reliability_rating","op":"GT","error":"1"},{"metric":"new_maintainability_rating","op":"GT","error":"1"},{"metric":"new_coverage","op":"LT","error":"80"},{"metric":"new_duplicated_lines_density","op":"GT","error":"3"},{"metric":"new_security_hotspots_reviewed","op":"LT","error":"100"}]}'
  bad_extra="${good%]\}},{\"metric\":\"new_violations\",\"op\":\"GT\",\"error\":\"0\"}]}"
  bad_threshold="${good/\"80\"/\"70\"}"
  gate_matches <<<"$good" || { echo "rejected the right gate"; return 1; }
  gate_matches <<<"$bad_extra" && { echo "accepted an extra condition"; return 1; }
  gate_matches <<<"$bad_threshold" && { echo "accepted a wrong threshold"; return 1; }
  return 0
}

good_gate_json() {
  echo '{"conditions":[{"id":"1","metric":"new_security_rating","op":"GT","error":"1"},{"id":"2","metric":"new_reliability_rating","op":"GT","error":"1"},{"id":"3","metric":"new_maintainability_rating","op":"GT","error":"1"},{"id":"4","metric":"new_coverage","op":"LT","error":"80"},{"id":"5","metric":"new_duplicated_lines_density","op":"GT","error":"3"},{"id":"6","metric":"new_security_hotspots_reviewed","op":"LT","error":"100"}]}'
}

# create_gate asks for the gate three times: does it exist, what does it hold now, does it hold the right thing.
t_gate_drops_default_conditions_and_updates_existing_ones_in_place() {
  load
  echo '{}' > "$SHIM_ROUTES/qualitygates_show.1"
  echo '{"conditions":[{"id":"11","metric":"new_violations","op":"GT","error":"0"},{"id":"12","metric":"new_coverage","op":"LT","error":"80"},{"id":"13","metric":"new_duplicated_lines_density","op":"GT","error":"5"}]}' > "$SHIM_ROUTES/qualitygates_show.2"
  good_gate_json > "$SHIM_ROUTES/qualitygates_show.3"
  create_gate >/dev/null 2>"$REPO/err" || { cat "$REPO/err"; echo "create_gate failed"; return 1; }
  grep -E "qualitygates/delete_condition.* id=11( |$)" "$SHIM_LOG" >/dev/null || { echo "extra default condition kept"; return 1; }
  grep -E "qualitygates/update_condition.* id=13 .*metric=new_duplicated_lines_density .*error=3( |$)" "$SHIM_LOG" >/dev/null || { echo "wrong threshold not updated"; return 1; }
  grep -E "qualitygates/update_condition.* id=12 " "$SHIM_LOG" >/dev/null || { echo "existing condition not updated"; return 1; }
  if grep -E "create_condition.*metric=new_(coverage|duplicated_lines_density)( |$)" "$SHIM_LOG" >/dev/null; then echo "existing condition created again"; return 1; fi
  grep -E "create_condition.*metric=new_security_rating( |$)" "$SHIM_LOG" >/dev/null || { echo "missing condition not created"; return 1; }
  if grep -E "qualitygates/create( |$)" "$SHIM_LOG" >/dev/null; then echo "gate created although it exists"; return 1; fi
}

t_gate_is_created_when_it_does_not_exist() {
  load
  echo 22 > "$SHIM_ROUTES/qualitygates_show.1.exit"
  echo '{}' > "$SHIM_ROUTES/qualitygates_show.2"
  good_gate_json > "$SHIM_ROUTES/qualitygates_show.3"
  create_gate >/dev/null 2>&1 || { echo "create_gate failed"; return 1; }
  grep -E "qualitygates/create( |$)" "$SHIM_LOG" >/dev/null || { echo "missing gate not created"; return 1; }
}

t_gate_with_wrong_conditions_fails_loudly_and_is_not_made_default() {
  load
  echo '{}' > "$SHIM_ROUTES/qualitygates_show.1"
  echo '{"conditions":[]}' > "$SHIM_ROUTES/qualitygates_show.2"
  echo '{"conditions":[{"id":"11","metric":"new_violations","op":"GT","error":"0"}]}' > "$SHIM_ROUTES/qualitygates_show.3"
  ( create_gate ) >/dev/null 2>"$REPO/err"
  [ $? = 2 ] || { echo "a wrong gate was accepted"; return 1; }
  grep -q "expected conditions" "$REPO/err" || { echo "unclear message"; return 1; }
  if grep -q "set_as_default" "$SHIM_LOG"; then echo "wrong gate made default"; return 1; fi
}

for t in $(declare -F | awk '{print $3}' | grep '^t_'); do
  if ( "$t" ); then echo "ok   $t"; else echo "FAIL $t"; FAILED=1; fi
done
exit "$FAILED"
