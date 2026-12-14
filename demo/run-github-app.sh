#!/usr/bin/env bash
# GitHub App demo, fully local: install the app on selected repositories, let PatchProof sync them and take
# their dependency inventories itself (no CI upload), then push a commit and watch the push webhook refresh it.
#
# The mock GitHub inside the app plays github.com: it verifies the app's JWT, issues repository-scoped
# installation tokens, sends HMAC-signed webhooks and serves the OAuth pages behind "Sign in with GitHub".
# Repositories live under the "acme" account in demo/.local-git:
#
#   acme/billing-service   Maven → inventoried
#   acme/orders-service    Maven → inventoried
#   acme/web-frontend      npm   → selected, marked "not a Maven build"
#   acme/legacy-service    Maven → NOT selected at install; add it later from the GitHub page ("Choose repositories")
#
# Prerequisites (see README.md):
#   docker compose up -d db mailpit
#   (cd backend && mvn spring-boot:run -Dspring-boot.run.profiles=demo)
#
# Usage: demo/run-github-app.sh [--reset]   (--reset recreates the acme repositories and the mock GitHub state)
set -euo pipefail

BASE="${PATCHPROOF_URL:-http://localhost:8085}"
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
GIT_ROOT="$ROOT/demo/.local-git"
WORK="$ROOT/.work/demo-dev"
JAR="$(mktemp)"
trap 'rm -f "$JAR"' EXIT

json() { python3 -c "import json,sys; d=json.load(sys.stdin); print($1)"; }
xsrf() { awk '$6 == "XSRF-TOKEN" { print $7 }' "$JAR" | tail -1; }
refresh_csrf() { curl -fsS -b "$JAR" -c "$JAR" "$BASE/api/auth/csrf" > /dev/null; }
api() { # api METHOD PATH [JSON]
  refresh_csrf
  curl -sS -b "$JAR" -c "$JAR" -X "$1" "$BASE$2" -H "X-XSRF-TOKEN: $(xsrf)" \
    -H "Content-Type: application/json" ${3:+--data "$3"}
}
step() { printf '\n\033[1m== %s\033[0m\n' "$*"; }
git_as_dev() {
  GIT_AUTHOR_NAME="Demo Dev" GIT_AUTHOR_EMAIL="dev@example.invalid" GIT_COMMITTER_NAME="Demo Dev" \
    GIT_COMMITTER_EMAIL="dev@example.invalid" git "$@"
}
inventory() { # prints "status snapshot-sha" per acme repository
  api GET /api/repositories | python3 -c "$(cat <<'PY'
import json, sys
for r in json.load(sys.stdin):
    if r["fullName"].startswith("acme/"):
        state = "removed" if r["removedAt"] else (r["inventoryStatus"] or "-")
        print("  %-22s %-12s %s %s" % (r["fullName"], state, (r["commitSha"] or "")[:12], r["inventoryNote"] or ""))
PY
)"
}
wait_settled() { # until no acme repository is QUEUED or RESOLVING
  for _ in $(seq 1 300); do
    if ! api GET /api/repositories | python3 -c "import json,sys; sys.exit(0 if any(r['fullName'].startswith('acme/') and r['inventoryStatus'] in ('QUEUED','RESOLVING') for r in json.load(sys.stdin)) else 1)"; then
      return 0
    fi
    sleep 2
  done
}

if [[ "${1:-}" == "--reset" ]]; then
  step "Resetting the acme repositories and the mock GitHub state"
  rm -rf "$GIT_ROOT/acme" "$GIT_ROOT/mock-github.json" "$WORK"
fi

step "Checking PatchProof at $BASE"
curl -fsS "$BASE/actuator/health" > /dev/null || { echo "PatchProof is not running at $BASE"; exit 1; }
curl -fsS "$BASE/mock-github" > /dev/null || { echo "Start the backend with the demo profile"; exit 1; }

step "Creating the acme account's repositories (local bare git repositories)"
mkdir -p "$WORK"
make_repo() { # make_repo NAME SOURCE_DIR
  local bare="$GIT_ROOT/acme/$1.git"
  if [[ -d "$bare" ]]; then echo "acme/$1: exists"; return; fi
  rm -rf "$WORK/$1"
  rsync -a --exclude target "$2/" "$WORK/$1/"
  git -C "$WORK/$1" init -q -b main
  git -C "$WORK/$1" add -A
  git_as_dev -C "$WORK/$1" commit -q -m "Initial import of $1"
  git init -q --bare -b main "$bare"
  git -C "$WORK/$1" push -q "$bare" main
  echo "acme/$1: $(git --git-dir "$bare" rev-parse main)"
}
for name in billing-service orders-service legacy-service; do make_repo "$name" "$ROOT/demo/sample-repos/$name"; done
web="$(mktemp -d)"
cat > "$web/package.json" <<'JSON'
{ "name": "web-frontend", "private": true, "dependencies": { "lodash": "4.17.20" } }
JSON
make_repo web-frontend "$web"
rm -rf "$web"

step "Signing in as the demo operator (password sign-in; the dashboard also offers Sign in with GitHub)"
refresh_csrf
curl -fsS -b "$JAR" -c "$JAR" -X POST "$BASE/api/auth/login" -H "X-XSRF-TOKEN: $(xsrf)" \
  --data-urlencode username=operator --data-urlencode password=patchproof > /dev/null
api GET /api/auth/me | json 'd["username"]'

step "Installing the GitHub App on acme, selected repositories only (what the install page's form submits)"
curl -sS -o /dev/null -w "  install page answered %{http_code} → %{redirect_url}\n" -X POST \
  "$BASE/mock-github/apps/patchproof-demo/installations/new" \
  --data account=acme --data selection=selected \
  --data repo=acme/billing-service --data repo=acme/orders-service --data repo=acme/web-frontend
echo "  GitHub sent a signed installation webhook; PatchProof syncs and inventories in the background"
sleep 2
wait_settled
inventory

step "A developer pushes to billing-service's default branch"
billing="$WORK/billing-service"
[[ -d "$billing/.git" ]] || git clone -q "$GIT_ROOT/acme/billing-service.git" "$billing"
git -C "$billing" pull -q "$GIT_ROOT/acme/billing-service.git" main
echo "- $(date -u +%FT%TZ) release prepared" >> "$billing/CHANGELOG.md"
git -C "$billing" add -A
git_as_dev -C "$billing" commit -q -m "Prepare release"
git -C "$billing" push -q "$GIT_ROOT/acme/billing-service.git" main
echo "  pushed $(git -C "$billing" rev-parse HEAD)"
curl -fsS -X POST "$BASE/mock-github/demo/push" -H "Content-Type: application/json" \
  --data '{"repository":"acme/billing-service"}' | json '"  push webhook answered %s" % d["delivered"]'
sleep 2
wait_settled
inventory

step "Webhook deliveries PatchProof received"
api GET /api/github/status | python3 -c "$(cat <<'PY'
import json, sys
d = json.load(sys.stdin)
for i in d["installations"]:
    print("  installation %s on %s: %s repositories" % (i["id"], i["accountLogin"], i["repositoryCount"]))
for w in reversed(d["deliveries"][:6]):
    print("  %-34s %-8s %s" % (w["event"] + ("." + w["action"] if w["action"] else ""), w["status"], w["note"] or ""))
PY
)"

step "Done"
echo "Dashboard:        http://localhost:5173/github   (Sign in with GitHub → user demo-operator, or operator / patchproof)"
echo "Try next:         'Choose repositories' on the GitHub page → tick acme/legacy-service → Save"
echo "Then scan:        Repositories → Run now; the PR is opened with a repository-scoped installation token"
echo "Mock GitHub:      $BASE/mock-github"
