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

# Source the script inside a throwaway repo, with credentials in a private directory and shims first on PATH.
load() {
  REPO="$(new_repo)"; cd "$REPO" || return 1
  export PRESONAR_CONF="$REPO/.conf" BASE=main SHIM_LOG="$REPO/shim.log" SHIM_STDIN="$REPO/shim.stdin"
  mkdir -p "$PRESONAR_CONF" "$REPO/bin"
  cat > "$REPO/bin/curl" <<'SHIM'
#!/usr/bin/env bash
printf '%s\n' "$*" >> "$SHIM_LOG"
case " $* " in *" -K - "*) cat >> "$SHIM_STDIN" ;; esac
[ -z "${SHIM_CURL_OUT:-}" ] || printf '%s' "$SHIM_CURL_OUT"
exit "${SHIM_CURL_EXIT:-0}"
SHIM
  cat > "$REPO/bin/docker" <<'SHIM'
#!/usr/bin/env bash
printf 'docker %s\n' "$*" >> "$SHIM_LOG"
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
  PRESONAR_START_TIMEOUT=1 PRESONAR_POLL=1 wait_up 2>"$REPO/err" && { echo "no timeout"; return 1; }
  grep -q "did not come up" "$REPO/err" || { echo "unclear message"; return 1; }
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

for t in $(declare -F | awk '{print $3}' | grep '^t_'); do
  if ( "$t" ); then echo "ok   $t"; else echo "FAIL $t"; FAILED=1; fi
done
exit "$FAILED"
