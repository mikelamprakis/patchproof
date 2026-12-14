#!/usr/bin/env bash
# One-click GitHub App setup, tried out: starts a second, throwaway PatchProof that is NOT connected to GitHub,
# next to your normal one, on its own ports (backend 8086, dashboard 5174). Your own PatchProof, its database and
# ~/.patchproof are not touched.
#
#   mock mode (default)  GitHub is the mock inside PatchProof. Nothing reaches github.com; the only repository is
#                        the fake acme/billing-service. Database patchproof_setup, credentials in .work/setup-demo.
#   --real               GitHub is github.com. The setup creates a REAL, private GitHub App on your account (or an
#                        organization), and the install page lists your real repositories. Delete the app on
#                        GitHub when you are done (the script prints where). Database patchproof_setup_real,
#                        credentials in .work/setup-real. Browsing and syncing change nothing on GitHub; "Run now"
#                        with remediation can open real pull requests.
#
# Prerequisites: docker compose up -d db mailpit; Java 21 + Maven; frontend dependencies installed (npm install).
#
# Usage: demo/run-setup.sh [--real]            start (keeps the app created last time, if any)
#        demo/run-setup.sh [--real] --reset    forget the created app and its data first (new app, new setup code)
#        demo/run-setup.sh --stop              stop servers left running on the simulation's ports
#        demo/run-setup.sh [--real] --clean    stop them and remove everything this script created for that mode
#
# Open the dashboard in a private/incognito window: both PatchProofs run on localhost and would otherwise share
# (and overwrite) the sign-in cookie. Ctrl-C stops both servers.
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
BACKEND_PORT="${BACKEND_PORT:-8086}"
UI_PORT="${UI_PORT:-5174}"

REAL=false
ACTION=start
for arg in "$@"; do
  case "$arg" in
    --real) REAL=true ;;
    --reset) ACTION=reset ;;
    --stop) ACTION=stop ;;
    --clean) ACTION=clean ;;
    *) echo "Usage: $0 [--real] [--reset|--stop|--clean]"; exit 2 ;;
  esac
done

MODE_FLAG=""
$REAL && MODE_FLAG=" --real"
if $REAL; then
  NAME=setup-real
  DB=patchproof_setup_real
else
  NAME=setup-demo
  DB=patchproof_setup
fi
DATA="$ROOT/.work/$NAME"
GIT_ROOT="$ROOT/.work/setup-demo-git"     # mock mode only
LOG="$ROOT/.work/$NAME.log"
UI_LOG="$ROOT/.work/$NAME-ui.log"

RUNNING="$ROOT/.work/setup-running"     # which mode (setup-demo / setup-real) currently holds the ports

step() { printf '\n\033[1m== %s\033[0m\n' "$*"; }
psql_db() { docker compose -f "$ROOT/docker-compose.yml" exec -T db psql -U patchproof -d patchproof -qtAc "$1"; }
listening() { lsof -tiTCP:"$1" -sTCP:LISTEN 2>/dev/null || true; }

stop_servers() {
  for port in "$BACKEND_PORT" "$UI_PORT"; do
    pids="$(listening "$port")"
    if [[ -n "$pids" ]]; then kill $pids 2>/dev/null || true; fi
  done
  for _ in $(seq 1 20); do
    [[ -z "$(listening "$BACKEND_PORT")$(listening "$UI_PORT")" ]] && return 0
    sleep 0.5
  done
  for port in "$BACKEND_PORT" "$UI_PORT"; do
    pids="$(listening "$port")"
    if [[ -n "$pids" ]]; then kill -9 $pids 2>/dev/null || true; fi
  done
}

running_mode() { cat "$RUNNING" 2>/dev/null || true; }

# --clean and --reset only stop servers this mode started; a run of the other mode is left alone.
stop_own_servers() {
  local current; current="$(running_mode)"
  if [[ "$current" == "$NAME" ]]; then
    stop_servers
    rm -f "$RUNNING"
  elif [[ -n "$(listening "$BACKEND_PORT")$(listening "$UI_PORT")" ]]; then
    echo "Leaving the servers on :$BACKEND_PORT/:$UI_PORT running: they belong to ${current:-another program}."
    echo "Stop that run first (Ctrl-C in its terminal, or '$0 --stop')."
    return 1
  fi
}

# In --real mode, forgetting the app here does not delete it on GitHub: say where to do that.
remind_real_app() {
  $REAL || return 0
  [[ -f "$DATA/github-app/app.json" ]] || return 0
  python3 - "$DATA/github-app/app.json" <<'PY'
import json, sys
a = json.load(open(sys.argv[1]))
slug, owner, kind = a.get("slug"), a.get("ownerLogin"), a.get("ownerType")
url = (f"https://github.com/organizations/{owner}/settings/apps/{slug}" if kind == "Organization"
       else f"https://github.com/settings/apps/{slug}")
print(f"The GitHub App '{a.get('name') or slug}' still exists on GitHub. Delete it at:\n  {url}\n"
      "  (Advanced → Delete GitHub App). That also removes it from every repository it was installed on.")
PY
}

forget() {
  remind_real_app
  rm -rf "$DATA"
  $REAL || rm -f "$GIT_ROOT/mock-github.json"
  psql_db "DROP DATABASE IF EXISTS $DB WITH (FORCE)" > /dev/null 2>&1
}

if ! psql_db "SELECT 1" > /dev/null 2>&1; then
  echo "The database is not running. Start it with: docker compose up -d db mailpit"
  exit 1
fi

case "$ACTION" in
  stop)
    step "Stopping the servers on :$BACKEND_PORT and :$UI_PORT"
    stop_servers
    rm -f "$RUNNING"
    echo "Done."
    exit 0 ;;
  clean)
    step "Stopping and removing this mode's database and stored credentials"
    stop_own_servers || exit 1
    forget
    rm -f "$LOG" "$UI_LOG"
    $REAL || rm -rf "$GIT_ROOT"
    echo "Done."
    exit 0 ;;
  reset)
    step "Forgetting the previously created app"
    stop_own_servers || exit 1
    forget ;;
esac

for port in "$BACKEND_PORT" "$UI_PORT"; do
  if [[ -n "$(listening "$port")" ]]; then
    other="$(running_mode)"
    echo "Port $port is in use${other:+ by the $other run}. Stop it first (Ctrl-C in its terminal, or '$0 --stop'),"
    echo "or use other ports: BACKEND_PORT=8087 UI_PORT=5175 $0$MODE_FLAG"
    exit 1
  fi
done

step "Preparing the database $DB"
if [[ "$(psql_db "SELECT 1 FROM pg_database WHERE datname = '$DB'")" != "1" ]]; then
  psql_db "CREATE DATABASE $DB" > /dev/null
fi
if ! $REAL && [[ ! -d "$GIT_ROOT/acme/billing-service.git" ]]; then
  echo "Creating the mock repository acme/billing-service"
  src="$(mktemp -d)"
  mkdir -p "$GIT_ROOT/acme"
  rsync -a --exclude target "$ROOT/demo/sample-repos/billing-service/" "$src/"
  git -C "$src" init -q -b main
  git -C "$src" add -A
  git -C "$src" -c user.name="Demo Dev" -c user.email=dev@example.invalid commit -q -m "Initial import"
  git init -q --bare -b main "$GIT_ROOT/acme/billing-service.git"
  git -C "$src" push -q "$GIT_ROOT/acme/billing-service.git" main
  rm -rf "$src"
fi
echo "ok"

cleanup() {
  echo
  step "Stopping"
  [[ -n "${UI_PID:-}" ]] && kill "$UI_PID" 2>/dev/null || true
  [[ -n "${BACKEND_PID:-}" ]] && kill "$BACKEND_PID" 2>/dev/null || true
  stop_servers   # Maven forks the app into its own JVM: stop whatever still holds the ports
  rm -f "$RUNNING"
  echo "Stopped. Run '$0$MODE_FLAG --reset' to start over, or '$0$MODE_FLAG --clean' to remove everything."
  remind_real_app
}
mkdir -p "$ROOT/.work"; echo "$NAME" > "$RUNNING"
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM

mkdir -p "$ROOT/.work"
if $REAL; then
  # No demo profile: real api.github.com / github.com and api.osv.dev; builds run in Docker; email to Mailpit.
  PROFILES=setup
  ARGS="--patchproof.public-url=http://localhost:$UI_PORT --patchproof.security.github-logins=nobody --spring.mail.host=localhost --spring.mail.port=1025 --patchproof.notifications.recipients=you@patchproof.local"
  RUNNER="${PATCHPROOF_RUNNER:-docker}"
  step "Starting an unconnected PatchProof on :$BACKEND_PORT against REAL GitHub (log: .work/$NAME.log)"
else
  PROFILES=demo,setup
  ARGS="--patchproof.public-url=http://localhost:$UI_PORT --patchproof.demo.mock-github.git-root=$GIT_ROOT --patchproof.security.github-logins=nobody"
  RUNNER="${PATCHPROOF_RUNNER:-local}"
  step "Starting an unconnected PatchProof on :$BACKEND_PORT with the mock GitHub (log: .work/$NAME.log)"
fi
(
  cd "$ROOT/backend"
  # The runner goes in as a setting: a PATCHPROOF_RUNNER variable would bind to the whole patchproof.runner group.
  exec env -u PATCHPROOF_RUNNER PORT="$BACKEND_PORT" PATCHPROOF_DB_URL="jdbc:postgresql://localhost:5434/$DB" \
  PATCHPROOF_DATA_DIR="$DATA" \
    mvn -q -B spring-boot:run -Dspring-boot.run.profiles="$PROFILES" \
      -Dspring-boot.run.arguments="$ARGS --patchproof.runner.mode=$RUNNER"
) > "$LOG" 2>&1 &
BACKEND_PID=$!

for _ in $(seq 1 90); do
  curl -fsS "http://localhost:$BACKEND_PORT/actuator/health" > /dev/null 2>&1 && break
  if ! kill -0 "$BACKEND_PID" 2>/dev/null; then echo "The backend stopped; see .work/$NAME.log"; tail -20 "$LOG"; exit 1; fi
  sleep 2
done
curl -fsS "http://localhost:$BACKEND_PORT/actuator/health" > /dev/null || { echo "The backend did not start; see .work/$NAME.log"; exit 1; }

step "Starting its dashboard on :$UI_PORT"
(
  cd "$ROOT/frontend"
  PATCHPROOF_API="http://localhost:$BACKEND_PORT" exec npx vite --port "$UI_PORT" --strictPort --bypass-lock
) > "$UI_LOG" 2>&1 &
UI_PID=$!
for _ in $(seq 1 30); do
  curl -fsS "http://localhost:$UI_PORT/" > /dev/null 2>&1 && break
  sleep 1
done

CODE="$(grep -A1 "enter the setup code" "$LOG" | tail -1 | tr -d ' ' || true)"
step "Ready"
if [[ -z "$CODE" ]]; then
  cat <<EOF
This PatchProof already has the app created in an earlier run (no setup code printed).
Open http://localhost:$UI_PORT in a private window and sign in with GitHub, or run '$0$MODE_FLAG --reset' to start again.
EOF
elif $REAL; then
  cat <<EOF
Open in a private/incognito window:   http://localhost:$UI_PORT/setup
Setup code:                           $CODE

This is REAL GitHub. In the private window you will be asked to sign in to github.com.
1. Paste the code. Pick an app name that is unique on GitHub (e.g. "PatchProof Test <your-login>").
   Leave webhooks off: GitHub cannot reach localhost.
2. On github.com: check the details and click "Create GitHub App for <you>".
3. Back in PatchProof: "Sign in with GitHub" and authorize the new app. You become its operator.
4. "Choose repositories on GitHub": pick one or two of your repositories, click "Install".
   PatchProof syncs them and takes their dependency inventories (Maven builds run in Docker).

Avoid "Run now" with remediation unless you want real pull requests.
When done: Ctrl-C, then '$0 --real --clean', and delete the app on GitHub (the script prints where).
EOF
else
  cat <<EOF
Open in a private/incognito window:   http://localhost:$UI_PORT/setup
Setup code:                           $CODE

This is the MOCK GitHub: only the fake acme/billing-service exists. Use --real to see your own repositories.
1. Paste the code, keep or change the app name, click "Create the app on GitHub".
2. Mock GitHub: type any username as the owner, click "Create GitHub App".
3. Back in PatchProof: "Sign in with GitHub", type any username (the first one becomes the operator).
4. "Choose repositories on GitHub": tick acme/billing-service, click "Install".

Try a stranger: in a second private window, sign in with another username. It is refused.
EOF
fi
echo
echo "Ctrl-C stops both servers."
wait "$BACKEND_PID"
