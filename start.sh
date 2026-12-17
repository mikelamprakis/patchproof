#!/usr/bin/env bash
# Starts PatchProof from source on your real GitHub repositories: database, backend (:8085) and dashboard (:5173).
# Ctrl-C stops the backend and the dashboard.
#
# Settings come from backend/config/application-live.yml (git-ignored; see README.md). Without that file PatchProof
# starts unconnected: open /setup and enter the setup code printed here to connect GitHub in one click.
#
# Needs Docker, JDK 21, Maven and Node 22. To run it without those, use Docker Compose: docs/self-hosting.md.
set -euo pipefail

cd "$(dirname "$0")"
ROOT="$PWD"
LOGS="$ROOT/.work"
mkdir -p "$LOGS"

for port in 8085 5173; do
  if lsof -tiTCP:"$port" -sTCP:LISTEN > /dev/null 2>&1; then
    echo "Port $port is already in use. Is PatchProof running in another terminal?"
    exit 1
  fi
done

echo "Starting the database and the local mailbox"
docker compose up -d --wait db > /dev/null
docker compose up -d mailpit > /dev/null

if [[ ! -f backend/config/application-live.yml ]]; then
  export SPRING_MAIL_HOST="${SPRING_MAIL_HOST:-localhost}" SPRING_MAIL_PORT="${SPRING_MAIL_PORT:-1025}"
fi
[[ -d frontend/node_modules ]] || (cd frontend && npm install)

# Stops a process and everything it started (Maven runs the app in its own JVM).
stop_tree() {
  local child
  for child in $(pgrep -P "$1" 2>/dev/null || true); do stop_tree "$child"; done
  kill "$1" 2>/dev/null || true
}
BACKEND="" DASHBOARD=""
cleanup() {
  trap - EXIT INT TERM
  echo; echo "Stopping PatchProof"
  [[ -n "$DASHBOARD" ]] && stop_tree "$DASHBOARD"
  [[ -n "$BACKEND" ]] && stop_tree "$BACKEND"
  wait 2>/dev/null || true
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM

echo "Building and starting the backend (log: .work/backend.log)"
(cd backend && exec mvn -q -B spring-boot:run) > "$LOGS/backend.log" 2>&1 &
BACKEND=$!
(cd frontend && exec npm run dev -- --strictPort) > "$LOGS/dashboard.log" 2>&1 &
DASHBOARD=$!

until curl -fs http://localhost:8085/actuator/health > /dev/null 2>&1; do
  if ! kill -0 "$BACKEND" 2>/dev/null; then
    echo "The backend did not start. Last lines of .work/backend.log:"
    tail -20 "$LOGS/backend.log"
    exit 1
  fi
  sleep 1
done

echo
echo "PatchProof is running:  http://localhost:5173"
echo "Emails it sends go to the local mailbox at http://localhost:8025, unless you configured a mail server."
grep -i -A1 "setup code" "$LOGS/backend.log" || true
echo "Press Ctrl-C to stop."
wait "$BACKEND"
