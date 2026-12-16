#!/usr/bin/env bash
# Milestone 5 demo, fully local: one run over Java, npm and Python repositories, with one failure.
#
#   billing-service  Maven; commons-text property bump → ready-for-review PR
#   web-catalog      npm; lodash edited in package.json, minimist (via mkdirp) through an override → ready PR
#   rates-api        Python with uv; jinja2 edited in pyproject.toml, idna in uv.lock → ready PR
#   invoice-mailer   Python with requirements.txt; Jinja2 3.1 removed Markup, so its tests fail → draft PR
#
# To see a run survive a restart, stop the backend while it runs (kill -9 is fine) and start it again: this script
# keeps waiting, and the interrupted repository continues within two minutes (patchproof.jobs.lease).
#
# Each sample becomes a real commit in a local bare git repository (demo/.local-git); a mock GitHub inside the
# app serves PRs and commit statuses; Mailpit captures the operator email.
#
# Prerequisites (see README.md):
#   docker compose up -d db mailpit
#   (cd backend && mvn spring-boot:run -Dspring-boot.run.profiles=demo)
#
# Usage: demo/run-milestone5.sh [--reset]   (--reset recreates the bare repositories of this demo)
set -euo pipefail

BASE="${PATCHPROOF_URL:-http://localhost:8085}"
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
GIT_ROOT="${PATCHPROOF_GIT_ROOT:-$ROOT/demo/.local-git}"
WORK="$ROOT/.work/demo-ci"
REPOS=(billing-service web-catalog rates-api invoice-mailer)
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
login() {
  refresh_csrf && curl -fsS -b "$JAR" -c "$JAR" -X POST "$BASE/api/auth/login" -H "X-XSRF-TOKEN: $(xsrf)" \
    --data-urlencode username=operator --data-urlencode password=patchproof > /dev/null
}
step() { printf '\n\033[1m== %s\033[0m\n' "$*"; }

if [[ "${1:-}" == "--reset" ]]; then
  step "Recreating the local git repositories of this demo"
  rm -rf "$WORK"
  for name in "${REPOS[@]}"; do rm -rf "$GIT_ROOT/demo/$name.git"; done
fi

step "Checking PatchProof at $BASE and Mailpit"
curl -fsS "$BASE/actuator/health" > /dev/null || { echo "PatchProof is not running at $BASE"; exit 1; }
curl -fsS "$BASE/mock-github" > /dev/null || { echo "Start the backend with the demo profile"; exit 1; }
curl -fsS http://localhost:8025/api/v1/info > /dev/null || echo "warning: Mailpit is not running (docker compose up -d mailpit); email will retry"

step "Creating local bare repositories (one commit each, from demo/sample-repos)"
for name in "${REPOS[@]}"; do
  bare="$GIT_ROOT/demo/$name.git"
  if [[ -d "$bare" ]]; then echo "$name: exists"; continue; fi
  tmp="$(mktemp -d)"
  rsync -a --exclude target --exclude node_modules --exclude .venv "$ROOT/demo/sample-repos/$name/" "$tmp/"
  git -C "$tmp" init -q -b main
  git -C "$tmp" add -A
  GIT_AUTHOR_NAME="Demo Dev" GIT_AUTHOR_EMAIL="dev@example.invalid" GIT_COMMITTER_NAME="Demo Dev" \
    GIT_COMMITTER_EMAIL="dev@example.invalid" GIT_AUTHOR_DATE="2026-12-01T09:00:00Z" \
    GIT_COMMITTER_DATE="2026-12-01T09:00:00Z" git -C "$tmp" commit -q -m "Initial import of $name"
  git init -q --bare -b main "$bare"
  git -C "$tmp" push -q "$bare" main
  rm -rf "$tmp"
  echo "$name: $(git --git-dir "$bare" rev-parse main)"
done

step "Signing in as the demo operator"
login
api GET /api/auth/me | json 'd["username"]'

step "Day 2 advisories: recorded Maven, npm and PyPI records"
api POST /api/demo/osv/scenario '{"scenario":"day2"}' | json 'd["scenario"]'

IDS=()
for name in "${REPOS[@]}"; do
  full="demo/$name"
  clone="file://$GIT_ROOT/demo/$name.git"
  step "$full: register, then CI reports the default-branch commit"
  id="$(api GET /api/repositories | json "next((r['id'] for r in d if r['fullName']=='$full'), '')")"
  if [[ -z "$id" ]]; then
    resp="$(api POST /api/repositories "{\"fullName\":\"$full\",\"defaultBranch\":\"main\",\"cloneUrl\":\"$clone\"}")"
    id="$(echo "$resp" | json 'd["repository"]["id"]')"
    token="$(echo "$resp" | json 'd["ingestToken"]')"
  else
    api PUT "/api/repositories/$id/settings" "{\"cloneUrl\":\"$clone\"}" > /dev/null
    token="$(api POST "/api/repositories/$id/ingest-token" | json 'd["ingestToken"]')"
  fi
  IDS+=("$id")
  curl -fsS -X POST "$BASE/api/ingest/commit" -H "Authorization: Bearer $token" -H "Content-Type: application/json" \
    --data "{\"repository\":\"$full\",\"commitSha\":\"$(git --git-dir "$GIT_ROOT/demo/$name.git" rev-parse main)\"}" > /dev/null
done

step "PatchProof takes the inventories (the first time, Docker downloads the images)"
for _ in $(seq 1 300); do
  states="$(api GET /api/repositories | json "' '.join(str(r['inventoryStatus']) for r in d if r['id'] in [$(IFS=,; echo "${IDS[*]}")])")"
  [[ "$states" == *QUEUED* || "$states" == *RESOLVING* ]] || break
  sleep 2
done
api GET /api/repositories | python3 -c 'import json, sys
for r in json.load(sys.stdin):
    if r["id"] in map(int, sys.argv[1:]): print("- %s: %s %s" % (r["fullName"], r["inventoryStatus"], r["inventoryNote"] or ""))' "${IDS[@]}"

step "Run now: scan + prepare upgrade PRs for ${#IDS[@]} repositories"
ids_json="$(IFS=,; echo "${IDS[*]}")"
RUN="$(api POST /api/scans "{\"repositoryIds\":[$ids_json],\"remediate\":true}" | json 'd["id"]')"
echo "run #$RUN started; builds run in Docker and can take a few minutes the first time"
last=""
for _ in $(seq 1 900); do
  line="$(api GET "/api/scans/$RUN" 2>/dev/null | json '"%s/%s" % (d["status"], d["stage"])' 2>/dev/null)" || { line="waiting for the server"; login 2>/dev/null || true; }
  [[ "$line" != "$last" ]] && { echo "  $line"; last="$line"; }
  [[ "$line" == COMPLETED/* || "$line" == INCOMPLETE/* || "$line" == FAILED/* ]] && break
  sleep 2
done

step "Outcome per repository"
api GET "/api/scans/$RUN/attempts" | python3 -c "$(cat <<'PY'
import json, sys
for a in json.load(sys.stdin):
    print("- %s: %s" % (a["repository"], a["outcome"]))
    plan = a.get("plan") or {}
    for c in plan.get("changes", []):
        print("    %s %s -> %s (%s in %s)" % (c["packageName"], c["fromVersion"], c["toVersion"], c["strategy"], c["file"]))
    for b in plan.get("blockers", []):
        print("    blocked: %s:%s %s" % (b["packageName"], b["version"], ", ".join(b["advisories"])))
    if a.get("build"):
        b = a["build"]
        print("    build: %s%s" % (b["status"], " at " + b["failedStage"] if b.get("failedStage") else ""))
    if a.get("prUrl"):
        print("    PR: %s%s" % (a["prUrl"], " (draft)" if a["prDraft"] else ""))
    if a.get("error"):
        print("    error: %s" % a["error"])
PY
)"

sleep 3
step "Reports and email"
api GET "/api/scans/$RUN" | json '"reports: %s\nemails: %s" % (d["reports"], [(e["recipient"], e["status"]) for e in (d["emails"] or [])])'

step "Done"
echo "Dashboard run:  http://localhost:5173/scans/$RUN   (operator / patchproof)"
echo "Mock GitHub:    $BASE/mock-github"
echo "Mailpit:        http://localhost:8025"
