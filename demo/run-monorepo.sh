#!/usr/bin/env bash
# Several projects in one repository, fully local: a Java backend, an npm frontend and a Python mailer, one pull request.
#
#   backend/         Maven; commons-text upgrade passes
#   frontend/        npm; lodash and minimist upgrades pass
#   mailer/          Python; Jinja2 3.1 removed Markup, so its tests fail → the pull request stays a draft
#   examples/rates/  Python; found, but off by default because it looks like a sample
#
# In the dashboard, open "3 of 4 projects" on demo/storefront and switch mailer/ off (or AI repair on), then run again:
# the same pull request becomes ready for review.
#
# Prerequisites and environment variables: as for demo/run-milestone5.sh.
# Usage: demo/run-monorepo.sh [--reset]   (--reset recreates the bare repository)
set -euo pipefail

BASE="${PATCHPROOF_URL:-http://localhost:8085}"
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
GIT_ROOT="${PATCHPROOF_GIT_ROOT:-$ROOT/demo/.local-git}"
FULL="demo/storefront"
BARE="$GIT_ROOT/$FULL.git"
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

curl -fsS "$BASE/mock-github" > /dev/null || { echo "Start the backend with the demo profile at $BASE"; exit 1; }
[[ "${1:-}" == "--reset" ]] && rm -rf "$BARE"

step "Creating a local repository with four projects"
if [[ -d "$BARE" ]]; then echo "$FULL: exists"; else
  tmp="$(mktemp -d)"
  mkdir -p "$tmp/examples"
  sample() { rsync -a --exclude target --exclude node_modules --exclude .venv "$ROOT/demo/sample-repos/$1/" "$tmp/$2/"; }
  sample billing-service backend; sample web-catalog frontend; sample invoice-mailer mailer; sample rates-api examples/rates
  git -C "$tmp" init -q -b main
  git -C "$tmp" add -A
  git -C "$tmp" -c user.name="Demo Dev" -c user.email=dev@example.invalid commit -q -m "Initial import of storefront"
  git init -q --bare -b main "$BARE"
  git -C "$tmp" push -q "$BARE" main
  rm -rf "$tmp"
fi

refresh_csrf
curl -fsS -b "$JAR" -c "$JAR" -X POST "$BASE/api/auth/login" -H "X-XSRF-TOKEN: $(xsrf)" \
  --data-urlencode username=operator --data-urlencode password=patchproof > /dev/null
api POST /api/demo/osv/scenario '{"scenario":"day2"}' > /dev/null

step "Registering $FULL and taking its inventory"
id="$(api GET /api/repositories | json "next((r['id'] for r in d if r['fullName']=='$FULL'), '')")"
[[ -n "$id" ]] || id="$(api POST /api/repositories "{\"fullName\":\"$FULL\",\"defaultBranch\":\"main\",\"cloneUrl\":\"file://$BARE\"}" | json 'd["repository"]["id"]')"
api POST "/api/repositories/$id/inventory" > /dev/null
for _ in $(seq 1 300); do
  state="$(api GET "/api/repositories/$id" | json 'd["inventoryStatus"]')"
  [[ "$state" == QUEUED || "$state" == RESOLVING ]] || break
  sleep 2
done
api GET "/api/repositories/$id" | python3 -c 'import json, sys
for p in json.load(sys.stdin)["projects"] or []:
    print("- %-16s %-6s %s" % ((p["dir"] or ".") + "/", p["ecosystem"], "%s packages" % p["packages"] if p["enabled"] else "off"))'

step "Run now: one pull request for all of them"
run="$(api POST /api/scans "{\"repositoryIds\":[$id],\"remediate\":true}" | json 'd["id"]')"
for _ in $(seq 1 600); do
  state="$(api GET "/api/scans/$run" | json 'd["status"]')"
  [[ "$state" == QUEUED || "$state" == RUNNING ]] || break
  sleep 2
done
api GET "/api/scans/$run/attempts" | python3 -c 'import json, sys
for a in json.load(sys.stdin):
    print("%s: %s" % (a["repository"], a["outcome"]))
    for c in (a.get("plan") or {}).get("changes", []):
        print("  %s %s -> %s in %s" % (c["packageName"], c["fromVersion"], c["toVersion"], c["file"]))
    for p in (a.get("build") or {}).get("projects") or []:
        b = p["build"]
        print("  build of %s/: %s%s" % (p["dir"], b["status"], " at " + b["failedStage"] if b["failedStage"] else ""))
    if a.get("prUrl"): print("  PR: %s%s" % (a["prUrl"], " (draft)" if a["prDraft"] else ""))
    if a.get("error"): print("  error: %s" % a["error"])'
echo
echo "Dashboard run:  http://localhost:5173/scans/$run   (operator / patchproof)"
