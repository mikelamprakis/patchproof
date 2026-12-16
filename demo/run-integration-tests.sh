#!/usr/bin/env bash
# Milestone 4 demo, part 2: cross-service integration tests, fully local.
#
#   demo/shop-orders    takes orders and asks shop-pricing for prices
#   demo/shop-pricing   knows the prices
#
# Both use commons-text 1.9 (CVE-2022-42889). Upgrading it passes the unit tests of both. Run together, the
# upgraded shop-pricing still works: ready PR. The upgraded shop-orders can no longer read prices: draft PR, a
# failed commit status, and an entry in the failure report and the email.
#
# Prerequisites (see README.md):
#   docker compose up -d db mailpit
#   (cd backend && mvn spring-boot:run -Dspring-boot.run.profiles=demo)
#
# With --ci, the same test runs as a workflow instead of in containers: the script creates demo/shop-e2e from the
# starter workflow in frontend/public/ci, and the mock GitHub executes it on this machine (needs java, mvn, python3).
#
# Usage: demo/run-integration-tests.sh [--ci] [--reset]   (--reset recreates this demo's bare repositories)
set -euo pipefail

BASE="${PATCHPROOF_URL:-http://localhost:8085}"
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
GIT_ROOT="${PATCHPROOF_GIT_ROOT:-$ROOT/demo/.local-git}"
WORK="$ROOT/.work/demo-ci"
SERVICES=(shop-orders shop-pricing)
CI=0
[[ " $* " == *" --ci "* ]] && CI=1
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

if [[ " $* " == *" --reset "* ]]; then
  step "Resetting the sample repositories"
  for name in "${SERVICES[@]}" shop-e2e; do rm -rf "$GIT_ROOT/demo/$name.git" "$WORK/$name"; done
fi

step "Checking PatchProof at $BASE"
curl -fsS "$BASE/actuator/health" > /dev/null || { echo "PatchProof is not running at $BASE"; exit 1; }
curl -fsS "$BASE/mock-github" > /dev/null || { echo "Start the backend with the demo profile"; exit 1; }
refresh_csrf
curl -fsS -b "$JAR" -c "$JAR" -X POST "$BASE/api/auth/login" -H "X-XSRF-TOKEN: $(xsrf)" \
  --data-urlencode username=operator --data-urlencode password=patchproof > /dev/null
api GET /api/integration/status | json '"containers: available" if d["available"] else "containers: " + d["reason"]'
[[ $CI == 1 || "$(api GET /api/integration/status | json 'd["available"]')" == "True" ]] || exit 1
api POST /api/demo/osv/scenario '{"scenario":"day1"}' > /dev/null
api POST /api/demo/osv/outage '{"enabled":false}' > /dev/null

IDS=()
for name in "${SERVICES[@]}"; do
  full="demo/$name"
  bare="$GIT_ROOT/demo/$name.git"
  step "$full: local repository, registration, CI upload of its resolved tree"
  if [[ ! -d "$bare" ]]; then
    tmp="$(mktemp -d)"
    rsync -a --exclude target "$ROOT/demo/sample-repos/$name/" "$tmp/"
    git -C "$tmp" init -q -b main
    git -C "$tmp" add -A
    GIT_AUTHOR_NAME="Demo Dev" GIT_AUTHOR_EMAIL="dev@example.invalid" GIT_COMMITTER_NAME="Demo Dev" \
      GIT_COMMITTER_EMAIL="dev@example.invalid" GIT_AUTHOR_DATE="2026-12-01T09:00:00Z" \
      GIT_COMMITTER_DATE="2026-12-01T09:00:00Z" git -C "$tmp" commit -q -m "Initial import of $name"
    mkdir -p "$(dirname "$bare")"
    git init -q --bare -b main "$bare"
    git -C "$tmp" push -q "$bare" main
    rm -rf "$tmp"
  fi
  id="$(api GET /api/repositories | json "next((r['id'] for r in d if r['fullName']=='$full'), '')")"
  if [[ -z "$id" ]]; then
    resp="$(api POST /api/repositories "{\"fullName\":\"$full\",\"defaultBranch\":\"main\",\"cloneUrl\":\"file://$bare\"}")"
    id="$(echo "$resp" | json 'd["repository"]["id"]')"
    token="$(echo "$resp" | json 'd["ingestToken"]')"
  else
    api PUT "/api/repositories/$id/settings" "{\"cloneUrl\":\"file://$bare\"}" > /dev/null
    token="$(api POST "/api/repositories/$id/ingest-token" | json 'd["ingestToken"]')"
  fi
  IDS+=("$id")
  rm -rf "$WORK/$name"
  git clone -q "$bare" "$WORK/$name"
  PATCHPROOF_URL="$BASE" PATCHPROOF_TOKEN="$token" PATCHPROOF_REPO="$full" "$ROOT/demo/ci/upload-maven-tree.sh" "$WORK/$name"
done

PLACE=""
if [[ $CI == 1 ]]; then
  step "demo/shop-e2e: the starter workflow, unchanged"
  bare="$GIT_ROOT/demo/shop-e2e.git"
  if [[ ! -d "$bare" ]]; then
    tmp="$(mktemp -d)"
    mkdir -p "$tmp/.github/workflows"
    cp "$ROOT/frontend/public/ci/patchproof-integration.yml" "$tmp/.github/workflows/"
    cp "$ROOT/frontend/public/ci/patchproof.py" "$tmp/.github/"
    git -C "$tmp" init -q -b main
    git -C "$tmp" add -A
    git -C "$tmp" -c user.name="Demo Dev" -c user.email=dev@example.invalid commit -q -m "PatchProof integration test"
    git init -q --bare -b main "$bare"
    git -C "$tmp" push -q "$bare" main
    rm -rf "$tmp"
  fi
  E2E="$(api GET /api/repositories | json "next((r['id'] for r in d if r['fullName']=='demo/shop-e2e'), '')")"
  if [[ -z "$E2E" ]]; then
    E2E="$(api POST /api/repositories "{\"fullName\":\"demo/shop-e2e\",\"defaultBranch\":\"main\",\"cloneUrl\":\"file://$bare\"}" | json 'd["repository"]["id"]')"
  fi
  PLACE="\"ci\":{\"repositoryId\":$E2E,\"workflow\":\"patchproof-integration.yml\"},"
fi

step "Test setup \"Shop checkout\": both services, and one handshake through orders to pricing"
SETUP="$(api GET /api/integration/setups | json "next((s['id'] for s in d if s['name']=='Shop checkout'), '')")"
CONFIG="$(cat <<JSON
{"name":"Shop checkout","required":true,"config":{$PLACE
  "services":[
    {"name":"orders","repositoryId":${IDS[0]},"port":8080,"healthPath":"/health","env":{"PRICING_URL":"http://pricing:8080"}},
    {"name":"pricing","repositoryId":${IDS[1]},"port":8080,"healthPath":"/health"}],
  "handshakes":[
    {"name":"Order gets a price","service":"orders","method":"POST","path":"/orders",
     "body":"{\"sku\": \"A1\", \"quantity\": 2}","expectedStatus":201,
     "expectations":[{"path":"total","op":"EQUALS","value":"19.98"}]}]}}
JSON
)"
if [[ -z "$SETUP" ]]; then
  SETUP="$(api POST /api/integration/setups "$CONFIG" | json 'd["id"]')"
else
  api PUT "/api/integration/setups/$SETUP" "$CONFIG" > /dev/null
fi
echo "setup #$SETUP"

step "Test now: the current versions, without any upgrade (builds both services the first time)"
api POST "/api/integration/setups/$SETUP/run" > /dev/null
for _ in $(seq 1 600); do
  state="$(api GET "/api/integration/setups/$SETUP/runs" | json 'd[0]["status"]')"
  [[ "$state" == QUEUED || "$state" == RUNNING ]] || break
  sleep 2
done
api GET "/api/integration/setups/$SETUP/runs" | json '"%s %s" % (d[0]["status"], (d[0]["result"] or {}).get("note") or "")'

step "Run now: upgrade both services and test each upgrade with the other service"
RUN="$(api POST /api/scans "{\"repositoryIds\":[${IDS[0]},${IDS[1]}],\"remediate\":true}" | json 'd["id"]')"
echo "run #$RUN"
last=""
for _ in $(seq 1 900); do
  line="$(api GET "/api/scans/$RUN/attempts" | json '", ".join("%s %s" % (a["repository"].split("/")[1], a["status"]) for a in d) or "detecting"')"
  [[ "$line" != "$last" ]] && { echo "  $line"; last="$line"; }
  [[ "$(api GET "/api/scans/$RUN" | json 'd["status"]')" =~ ^(QUEUED|RUNNING)$ ]] || break
  sleep 2
done

step "Outcome"
api GET "/api/scans/$RUN/attempts" | python3 -c "$(cat <<'PY'
import json, sys
for a in json.load(sys.stdin):
    print("%s: %s%s" % (a["repository"], a["outcome"], "" if not a.get("prUrl") else " -> " + a["prUrl"] + (" (draft)" if a["prDraft"] else "")))
    print("  build and unit tests: %s" % (a.get("build") or {}).get("status"))
    for t in a.get("integration") or []:
        print("  integration test %s: %s%s" % (t["setupName"], t["status"], ". " + t["note"] if t.get("note") else ""))
        for c in t["checks"]:
            print("    %s: %s %s" % (c["name"], c["status"], "; ".join(c["failures"])))
        for s in t["services"]:
            print("    %-8s %-9s sha256 %s" % (s["name"], s["role"].lower(), s["sha256"]))
PY
)"

step "Done"
echo "Integration tests:  http://localhost:5173/integration   (operator / patchproof)"
echo "Dashboard run:      http://localhost:5173/scans/$RUN"
echo "Mock GitHub:        $BASE/mock-github"
echo "Email:              http://localhost:8025"
