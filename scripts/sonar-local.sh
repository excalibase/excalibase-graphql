#!/usr/bin/env bash
# A local SonarQube Community that mirrors the SonarCloud setup, so Sonar failures show up before a push.
#   scripts/sonar-local.sh start    start the server (first run also imports the profiles and the gate)
#   scripts/sonar-local.sh scan     analyse this checkout, then print the issues on lines this branch changed
#                                   (since the merge base with origin/main) and the SonarCloud "Sonar way" gate
#   scripts/sonar-local.sh stop     stop the server (data stays)
#   scripts/sonar-local.sh gaps     SonarCloud rules that the Community build does not have
#   scripts/sonar-local.sh status
# Linux only. Needs docker, curl, jq, python3 and vm.max_map_count >= 262144 (see docs/CONTRIBUTING.md).
# Data lives in $PRESONAR_SONAR_DIR (default ~/.local/share/presonar-sonarqube; set it to a bigger disk if the home disk
# is small); credentials in ~/.config/presonar (token and admin password, mode 600). They are never printed and never
# appear on a command line.
set -euo pipefail

SONAR_IMAGE="sonarqube@sha256:58b068af30bdfdccf91222de36e310529033e853dfae221b429cba80d10d5751" # Community Build 26.9.0
NAME="${PRESONAR_SONAR_NAME:-presonar-sonarqube}"
PORT="${PRESONAR_SONAR_PORT:-19000}"
URL="http://127.0.0.1:$PORT"
DIR="${PRESONAR_SONAR_DIR:-$HOME/.local/share/presonar-sonarqube}"
CONF="${PRESONAR_CONF:-$HOME/.config/presonar}"
TOKEN_FILE="$CONF/token"
ADMIN_FILE="$CONF/admin-password"
PROFILE="Sonar way comprehensive"
GATE="Sonar way (SonarCloud)"
CLOUD="https://sonarcloud.io/api"
ORG=excalibase
LANGS="go java js ts docker yaml json kubernetes xml web css text secrets py terraform cloudformation ipynb"
GATE_CONDITIONS=("new_security_rating GT 1" "new_reliability_rating GT 1" "new_maintainability_rating GT 1"
                 "new_coverage LT 80" "new_duplicated_lines_density GT 3" "new_security_hotspots_reviewed LT 100")
SELF="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT="$(git rev-parse --show-toplevel)"
BASE="${BASE:-origin/main}"
PROJECT_KEY="presonar-$(basename "$ROOT")"
BASE_KEY="$PROJECT_KEY-base"
SCAN_WORKTREE=""

die() { echo "sonar-local: $*" >&2; exit 2; }

# The admin password goes to curl as a config on stdin, never as an argument (arguments show up in ps).
admin() { printf 'user = "admin:%s"\n' "$(cat "$ADMIN_FILE")" | curl -fsS -K - "$@"; }
up() { curl -fsS "$URL/api/system/status" 2>/dev/null | grep -q '"status":"UP"'; }

wait_up() {
  local deadline=$((SECONDS + ${PRESONAR_START_TIMEOUT:-900}))
  until up; do
    if [ "$SECONDS" -ge "$deadline" ]; then
      echo "sonar-local: $URL did not come up in ${PRESONAR_START_TIMEOUT:-900}s; see: docker logs $NAME" >&2
      return 1
    fi
    sleep "${PRESONAR_POLL:-5}"
  done
}

check_container_image() {
  local have
  have="$(docker inspect -f '{{.Config.Image}}' "$NAME")"
  if [ "$have" != "$SONAR_IMAGE" ]; then
    echo "sonar-local: container $NAME was created from $have, not the pinned $SONAR_IMAGE." >&2
    echo "  Remove it (docker rm -f $NAME; your data under $DIR stays) or pick another name with PRESONAR_SONAR_NAME." >&2
    return 1
  fi
}

start() {
  local map; map="$(cat "${PRESONAR_MAP_COUNT_FILE:-/proc/sys/vm/max_map_count}")"
  if [ "$map" -lt 262144 ]; then
    echo "sonar-local: vm.max_map_count is $map, SonarQube needs 262144 (resets on reboot):" >&2
    echo "  sudo sysctl -w vm.max_map_count=262144    # persistent: /etc/sysctl.d/99-sonarqube.conf" >&2
    exit 2
  fi
  mkdir -p "$DIR"/{data,extensions,logs} "$CONF"; chmod 700 "$DIR" "$DIR"/{data,extensions,logs} "$CONF"
  if docker inspect "$NAME" >/dev/null 2>&1; then
    check_container_image || exit 2
  else
    docker create --name "$NAME" --user "$(id -u):0" -p "127.0.0.1:$PORT:9000" -m 6g \
      -v "$DIR/data:/opt/sonarqube/data" -v "$DIR/extensions:/opt/sonarqube/extensions" -v "$DIR/logs:/opt/sonarqube/logs" \
      "$SONAR_IMAGE" >/dev/null
  fi
  docker start "$NAME" >/dev/null
  echo "sonar-local: waiting for $URL (first start takes a few minutes)"
  wait_up || exit 2
  if [ ! -f "$DIR/.configured-1" ]; then first_time_setup; touch "$DIR/.configured-1"; fi
  echo "sonar-local: up at $URL"
}

# Each credential file is written only after the server accepted it, and an empty file counts as missing.
set_admin_password() {
  local fresh="$ADMIN_FILE.new"
  (umask 077; echo "Pq$(openssl rand -hex 14)A9!" > "$fresh")
  printf 'user = "admin:admin"\ndata-urlencode = "password=%s"\n' "$(cat "$fresh")" |
    curl -fsS -K - -X POST "$URL/api/users/change_password" -d login=admin -d previousPassword=admin >/dev/null ||
    { rm -f "$fresh"; die "could not change the default admin password"; }
  mv "$fresh" "$ADMIN_FILE"
}

create_token() {
  local fresh="$TOKEN_FILE.new" token
  token="$(admin -X POST "$URL/api/user_tokens/generate" -d name="presonar-$(date +%s)" -d type=USER_TOKEN | jq -r '.token // empty')" ||
    die "could not create an analysis token"
  [ -n "$token" ] || die "the server returned no token"
  (umask 077; printf '%s\n' "$token" > "$fresh")
  mv "$fresh" "$TOKEN_FILE"
}

first_time_setup() {
  [ -s "$ADMIN_FILE" ] || set_admin_password
  [ -s "$TOKEN_FILE" ] || create_token
  chmod 600 "$ADMIN_FILE" "$TOKEN_FILE"
  import_profiles
  create_gate
}

import_profiles() {
  local lang tmp; tmp="$(mktemp)"
  for lang in $LANGS; do
    curl -fsS -o "$tmp" "$CLOUD/qualityprofiles/backup?language=$lang&qualityProfile=Sonar%20way%20comprehensive&organization=$ORG" ||
      { echo "sonar-local: cannot download the $lang profile" >&2; continue; }
    admin -X POST "$URL/api/qualityprofiles/restore" -F "backup=@$tmp" >/dev/null || { echo "sonar-local: cannot restore $lang" >&2; continue; }
    admin -X POST "$URL/api/qualityprofiles/set_default" -d language="$lang" --data-urlencode "qualityProfile=$PROFILE" >/dev/null ||
      echo "sonar-local: cannot make the $lang profile the default" >&2
  done
  rm -f "$tmp"
}

# stdin: the gate as JSON. Succeeds when its conditions are exactly GATE_CONDITIONS.
gate_matches() {
  local want have
  want="$(printf '%s\n' "${GATE_CONDITIONS[@]}" | sort)"
  have="$(jq -r '.conditions[] | "\(.metric) \(.op) \(.error)"' | sort)"
  [ "$want" = "$have" ]
}

show_gate() { admin "$URL/api/qualitygates/show" --get --data-urlencode "name=$GATE"; }

create_gate() {
  show_gate >/dev/null 2>&1 || admin -X POST "$URL/api/qualitygates/create" --data-urlencode "name=$GATE" >/dev/null
  local current cond metric op error id
  current="$(show_gate)"
  # A new gate starts with SonarQube's own conditions: drop the ones SonarCloud's gate does not have, fix the others.
  while read -r id metric; do
    printf '%s\n' "${GATE_CONDITIONS[@]}" | grep -q "^$metric " ||
      admin -X POST "$URL/api/qualitygates/delete_condition" -d id="$id" >/dev/null
  done < <(jq -r '.conditions[] | "\(.id) \(.metric)"' <<<"$current")
  for cond in "${GATE_CONDITIONS[@]}"; do
    read -r metric op error <<<"$cond"
    id="$(jq -r --arg m "$metric" '.conditions[] | select(.metric==$m) | .id' <<<"$current")"
    if [ -n "$id" ]; then
      admin -X POST "$URL/api/qualitygates/update_condition" -d id="$id" -d metric="$metric" -d op="$op" -d error="$error" >/dev/null
    else
      admin -X POST "$URL/api/qualitygates/create_condition" --data-urlencode "gateName=$GATE" -d metric="$metric" -d op="$op" -d error="$error" >/dev/null
    fi
  done
  show_gate | gate_matches || die "the gate \"$GATE\" does not have the expected conditions"
  admin -X POST "$URL/api/qualitygates/set_as_default" --data-urlencode "name=$GATE" >/dev/null
}

gaps() {
  local lang cloud local_ key lk p
  for lang in $LANGS shell plsql githubactions; do
    key="$(curl -fsS "$CLOUD/qualityprofiles/search?organization=$ORG&language=$lang" | jq -r --arg n "$PROFILE" '.profiles[]|select(.name==$n)|.key')"
    cloud="$(for p in 1 2; do curl -fsS "$CLOUD/rules/search?organization=$ORG&qprofile=$key&activation=true&ps=500&p=$p" | jq -r '.rules[].key'; done | sort -u)"
    lk="$(admin "$URL/api/qualityprofiles/search?language=$lang" | jq -r --arg n "$PROFILE" '.profiles[]?|select(.name==$n)|.key')"
    local_="$([ -z "$lk" ] || for p in 1 2; do admin "$URL/api/rules/search?qprofile=$lk&activation=true&ps=500&p=$p" | jq -r '.rules[].key'; done | sort -u)"
    echo "== $lang: SonarCloud $(wc -l <<<"$cloud") rules, local $(grep -c . <<<"$local_" || true); missing locally:"
    comm -23 <(echo "$cloud") <(echo "$local_") | tr '\n' ' '; echo
  done
}

require_up() { up || die "server is not running; run scripts/sonar-local.sh start"; }

wait_for_analysis() {
  local key="$1" status
  for _ in $(seq 1 120); do
    status="$(admin "$URL/api/ce/component?component=$key" | jq -r '(.queue|length|tostring) + " " + (.current.status // "none")')"
    case "$status" in "0 SUCCESS") return 0 ;; "0 FAILED"|"0 CANCELED") die "analysis task failed on the server" ;; esac
    sleep 3
  done
  die "timed out waiting for the analysis"
}

report() {
  wait_for_analysis "$PROJECT_KEY"
  python3 "$SELF/presonar/sonar_report.py" --server "$URL" --project "$PROJECT_KEY" --base-project "$BASE_KEY" --base "$BASE" --token-file "$TOKEN_FILE"
}

# --- repo specific: analyse a checkout ($2) into a project ($1) of the local server ---
analyse() {
  (cd "$2" && SONAR_TOKEN="$(cat "$TOKEN_FILE")" mvn -q -B -DskipTests test-compile \
    org.sonarsource.scanner.maven:sonar-maven-plugin:5.8.0.7211:sonar \
    -Dsonar.host.url="$URL" -Dsonar.organization= -Dsonar.projectKey="$1" -Dsonar.projectName="$1" \
    -Dsonar.projectVersion="$3")
}

cleanup_scan() {
  if [ -n "$SCAN_WORKTREE" ]; then
    git -C "$ROOT" worktree remove --force "$SCAN_WORKTREE" >/dev/null 2>&1 || rm -rf "$SCAN_WORKTREE"
    SCAN_WORKTREE=""
  fi
}

# Community has no branch or PR analysis: the merge base is analysed once (cached by commit) and the branch is
# compared with it the way SonarCloud compares a PR with its target.
scan() {
  local merge_base cached
  merge_base="$(git merge-base "$BASE" HEAD)"
  cached="$({ admin "$URL/api/project_analyses/search" --get -d project="$BASE_KEY" -d ps=1 2>/dev/null || true; } | jq -r '.analyses[0].projectVersion // ""')"
  if [ "$cached" != "$merge_base" ]; then
    echo "sonar-local: analysing the merge base ${merge_base:0:8} (cached until main moves)"
    SCAN_WORKTREE="$(mktemp -d)"
    git worktree add -q --detach "$SCAN_WORKTREE" "$merge_base"
    analyse "$BASE_KEY" "$SCAN_WORKTREE" "$merge_base"
    wait_for_analysis "$BASE_KEY"
    cleanup_scan
  fi
  echo "sonar-local: analysing this checkout"
  analyse "$PROJECT_KEY" "$ROOT" "$(git rev-parse HEAD)-$(date +%s)"
  report
}

main() {
  trap cleanup_scan EXIT
  case "${1:-scan}" in
    start) start ;;
    stop) docker stop "$NAME" >/dev/null && echo "sonar-local: stopped" ;;
    status) if up; then echo "up at $URL"; else echo "down"; fi ;;
    gaps) require_up; gaps ;;
    scan) require_up; cd "$ROOT"; scan ;;
    *) echo "usage: $0 start|scan|stop|gaps|status" >&2; exit 2 ;;
  esac
}

if [ "${BASH_SOURCE[0]}" = "$0" ]; then main "$@"; fi
