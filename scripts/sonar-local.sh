#!/usr/bin/env bash
# A local SonarQube Community that mirrors the SonarCloud setup, so Sonar failures show up before a push.
#   scripts/sonar-local.sh start    start the server (first run also imports the profiles and the gate)
#   scripts/sonar-local.sh scan     analyse this checkout, then print the issues on lines this branch changed
#                                   (since the merge base with origin/main) and the SonarCloud "Sonar way" gate
#   scripts/sonar-local.sh stop     stop the server (data stays)
#   scripts/sonar-local.sh gaps     SonarCloud rules that the Community build does not have
#   scripts/sonar-local.sh status
# Linux only. Needs docker, curl, jq, python3 and vm.max_map_count >= 262144 (see docs/CONTRIBUTING.md).
# Data lives in $PRESONAR_SONAR_DIR (default ~/.local/share/presonar-sonarqube); credentials in ~/.config/presonar
# (token, mode 600). Nothing here is ever printed from those files.
set -euo pipefail

SONAR_IMAGE="sonarqube@sha256:58b068af30bdfdccf91222de36e310529033e853dfae221b429cba80d10d5751" # Community Build 26.9.0
SCANNER_IMAGE="sonarsource/sonar-scanner-cli@sha256:23ca0f137965d9dff2198074043fd48d386280bc5d0ccac8c8349cea4cf096a9" # 12.1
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
SELF="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT="$(git rev-parse --show-toplevel)"
BASE="${BASE:-origin/main}"
PROJECT_KEY="presonar-$(basename "$ROOT")"
BASE_KEY="$PROJECT_KEY-base"

admin() { curl -fsS -u "admin:$(cat "$ADMIN_FILE")" "$@"; }
up() { curl -fsS "$URL/api/system/status" 2>/dev/null | grep -q '"status":"UP"'; }

start() {
  local map; map="$(cat /proc/sys/vm/max_map_count)"
  if [ "$map" -lt 262144 ]; then
    echo "sonar-local: vm.max_map_count is $map, SonarQube needs 262144 (resets on reboot):" >&2
    echo "  sudo sysctl -w vm.max_map_count=262144    # persistent: /etc/sysctl.d/99-sonarqube.conf" >&2
    exit 2
  fi
  mkdir -p "$DIR"/{data,extensions,logs} "$CONF"; chmod 777 "$DIR"/{data,extensions,logs}; chmod 700 "$CONF"
  if ! docker inspect "$NAME" >/dev/null 2>&1; then
    docker create --name "$NAME" -p "127.0.0.1:$PORT:9000" -m 6g \
      -v "$DIR/data:/opt/sonarqube/data" -v "$DIR/extensions:/opt/sonarqube/extensions" -v "$DIR/logs:/opt/sonarqube/logs" \
      "$SONAR_IMAGE" >/dev/null
  fi
  docker start "$NAME" >/dev/null
  echo "sonar-local: waiting for $URL (first start takes a few minutes)"
  until up; do sleep 5; done
  [ -f "$DIR/.configured-1" ] || { first_time_setup; touch "$DIR/.configured-1"; }
  echo "sonar-local: up at $URL"
}

first_time_setup() {
  if [ ! -f "$ADMIN_FILE" ]; then
    (umask 077; echo "Pq$(openssl rand -hex 14)A9!" > "$ADMIN_FILE")
    curl -fsS -u admin:admin -X POST "$URL/api/users/change_password" -d login=admin -d previousPassword=admin \
      --data-urlencode "password=$(cat "$ADMIN_FILE")" >/dev/null
  fi
  if [ ! -f "$TOKEN_FILE" ]; then
    (umask 077; admin -X POST "$URL/api/user_tokens/generate" -d name="presonar-$(date +%s)" -d type=USER_TOKEN | jq -r .token > "$TOKEN_FILE")
    chmod 600 "$TOKEN_FILE"
  fi
  import_profiles
  create_gate
}

import_profiles() {
  local lang tmp; tmp="$(mktemp)"
  for lang in $LANGS; do
    curl -fsS -o "$tmp" "$CLOUD/qualityprofiles/backup?language=$lang&qualityProfile=Sonar%20way%20comprehensive&organization=$ORG" || continue
    admin -X POST "$URL/api/qualityprofiles/restore" -F "backup=@$tmp" >/dev/null || { echo "sonar-local: cannot restore $lang" >&2; continue; }
    admin -X POST "$URL/api/qualityprofiles/set_default" -d language="$lang" --data-urlencode "qualityProfile=$PROFILE" >/dev/null || true
  done
  rm -f "$tmp"
}

create_gate() {
  admin "$URL/api/qualitygates/show?name=$(printf %s "$GATE" | jq -sRr @uri)" >/dev/null 2>&1 && return 0
  admin -X POST "$URL/api/qualitygates/create" --data-urlencode "name=$GATE" >/dev/null
  local id; id="$(admin "$URL/api/qualitygates/show" --get --data-urlencode "name=$GATE" | jq -r '.conditions[]|select(.metric=="new_violations")|.id')"
  [ -z "$id" ] || admin -X POST "$URL/api/qualitygates/delete_condition" -d id="$id" >/dev/null
  local cond metric op error
  for cond in "new_security_rating GT 1" "new_reliability_rating GT 1" "new_maintainability_rating GT 1" \
              "new_coverage LT 80" "new_duplicated_lines_density GT 3" "new_security_hotspots_reviewed LT 100"; do
    read -r metric op error <<<"$cond"
    admin -X POST "$URL/api/qualitygates/create_condition" --data-urlencode "gateName=$GATE" -d metric="$metric" -d op="$op" -d error="$error" >/dev/null 2>&1 || true
  done
  admin -X POST "$URL/api/qualitygates/set_as_default" --data-urlencode "name=$GATE" >/dev/null
}

gaps() {
  local lang cloud local_ key lk
  for lang in $LANGS shell plsql githubactions; do
    key="$(curl -fsS "$CLOUD/qualityprofiles/search?organization=$ORG&language=$lang" | jq -r --arg n "$PROFILE" '.profiles[]|select(.name==$n)|.key')"
    cloud="$(for p in 1 2; do curl -fsS "$CLOUD/rules/search?organization=$ORG&qprofile=$key&activation=true&ps=500&p=$p" | jq -r '.rules[].key'; done | sort -u)"
    lk="$(admin "$URL/api/qualityprofiles/search?language=$lang" | jq -r --arg n "$PROFILE" '.profiles[]?|select(.name==$n)|.key')"
    local_="$([ -z "$lk" ] || for p in 1 2; do admin "$URL/api/rules/search?qprofile=$lk&activation=true&ps=500&p=$p" | jq -r '.rules[].key'; done | sort -u)"
    echo "== $lang: SonarCloud $(wc -l <<<"$cloud") rules, local $(grep -c . <<<"$local_" || true); missing locally:"
    comm -23 <(echo "$cloud") <(echo "$local_") | tr '\n' ' '; echo
  done
}

require_up() { up || { echo "sonar-local: server is not running; run scripts/sonar-local.sh start" >&2; exit 2; }; }

wait_for_analysis() {
  local key="$1" i status
  for i in $(seq 1 120); do
    status="$(admin "$URL/api/ce/component?component=$key" | jq -r '(.queue|length|tostring) + " " + (.current.status // "none")')"
    case "$status" in "0 SUCCESS") return 0 ;; "0 FAILED"|"0 CANCELED") echo "sonar-local: analysis task failed on the server" >&2; exit 2 ;; esac
    sleep 3
  done
  echo "sonar-local: timed out waiting for the analysis" >&2; exit 2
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

# Community has no branch or PR analysis: the merge base is analysed once (cached by commit) and the branch is
# compared with it the way SonarCloud compares a PR with its target.
scan() {
  local merge_base worktree
  merge_base="$(git merge-base "$BASE" HEAD)"
  if [ "$({ admin "$URL/api/project_analyses/search" --get -d project="$BASE_KEY" -d ps=1 2>/dev/null || true; } | jq -r '.analyses[0].projectVersion // ""')" != "$merge_base" ]; then
    echo "sonar-local: analysing the merge base ${merge_base:0:8} (cached until main moves)"
    worktree="$(mktemp -d)"
    git worktree add -q --detach "$worktree" "$merge_base"
    trap 'git worktree remove --force "$worktree" >/dev/null 2>&1 || true' EXIT
    analyse "$BASE_KEY" "$worktree" "$merge_base"
    wait_for_analysis "$BASE_KEY"
  fi
  echo "sonar-local: analysing this checkout"
  analyse "$PROJECT_KEY" "$ROOT" "$(git rev-parse HEAD)-$(date +%s)"
  report
}

case "${1:-scan}" in
  start) start ;;
  stop) docker stop "$NAME" >/dev/null && echo "sonar-local: stopped" ;;
  status) if up; then echo "up at $URL"; else echo "down"; fi ;;
  gaps) require_up; gaps ;;
  scan) require_up; cd "$ROOT"; scan ;;
  *) echo "usage: $0 start|scan|stop|gaps|status" >&2; exit 2 ;;
esac
