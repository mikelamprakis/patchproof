#!/usr/bin/env bash
# Milestone 4 demo, part 1: a small compatibility repair, fully local.
#
#   demo/orders-repair   the orders-service sample. Its SnakeYAML 2.0 upgrade breaks compilation
#                        (Constructor(Class) was removed). With AI repair on for the repository, the model proposes
#                        a two-line edit, PatchProof reruns the original build, commits the repair on top of the
#                        upgrade and opens a ready-for-review PR that shows the diff and every attempt.
#
# The demo replays recorded model answers (demo/repair-fixtures/recorded.json), so it needs no API key. To use
# a real model instead, start the backend with PATCHPROOF_REPAIR_PROVIDER=anthropic and ANTHROPIC_API_KEY set,
# or PATCHPROOF_REPAIR_PROVIDER=openai with PATCHPROOF_REPAIR_MODEL (and _BASE_URL, _API_KEY) for an
# OpenAI-compatible server such as OpenAI or a local Ollama.
#
# Prerequisites (see README.md):
#   docker compose up -d db mailpit
#   (cd backend && mvn spring-boot:run -Dspring-boot.run.profiles=demo)
#
# Usage: demo/run-milestone4.sh [--reset]   (--reset recreates this demo's bare repository)
set -euo pipefail

BASE="${PATCHPROOF_URL:-http://localhost:8085}"
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
GIT_ROOT="${PATCHPROOF_GIT_ROOT:-$ROOT/demo/.local-git}"
WORK="$ROOT/.work/demo-ci"
NAME=orders-repair
SAMPLE=orders-service
FULL="demo/$NAME"
BARE="$GIT_ROOT/demo/$NAME.git"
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

if [[ "${1:-}" == "--reset" ]]; then
  step "Resetting $FULL"
  rm -rf "$BARE" "$WORK/$NAME"
fi

step "Checking PatchProof at $BASE"
curl -fsS "$BASE/actuator/health" > /dev/null || { echo "PatchProof is not running at $BASE"; exit 1; }
curl -fsS "$BASE/mock-github" > /dev/null || { echo "Start the backend with the demo profile"; exit 1; }
refresh_csrf
curl -fsS -b "$JAR" -c "$JAR" -X POST "$BASE/api/auth/login" -H "X-XSRF-TOKEN: $(xsrf)" \
  --data-urlencode username=operator --data-urlencode password=patchproof > /dev/null
api GET /api/repair | json '"AI repair: %s (at most %d attempts, %d min, %d changed lines)" % (d["provider"] or "not configured", d["maxAttempts"], d["timeLimitMinutes"], d["maxChangedLines"])'
[[ "$(api GET /api/repair | json 'd["available"]')" == "True" ]] || { echo "Set patchproof.repair.provider (the demo profile uses 'recorded')"; exit 1; }

step "Creating $FULL: one commit of the $SAMPLE sample in a local bare repository"
if [[ -d "$BARE" ]]; then
  echo "exists: $(git --git-dir "$BARE" rev-parse main)"
else
  tmp="$(mktemp -d)"
  rsync -a --exclude target "$ROOT/demo/sample-repos/$SAMPLE/" "$tmp/"
  git -C "$tmp" init -q -b main
  git -C "$tmp" add -A
  GIT_AUTHOR_NAME="Demo Dev" GIT_AUTHOR_EMAIL="dev@example.invalid" GIT_COMMITTER_NAME="Demo Dev" \
    GIT_COMMITTER_EMAIL="dev@example.invalid" GIT_AUTHOR_DATE="2026-12-01T09:00:00Z" \
    GIT_COMMITTER_DATE="2026-12-01T09:00:00Z" git -C "$tmp" commit -q -m "Initial import of $NAME"
  mkdir -p "$(dirname "$BARE")"
  git init -q --bare -b main "$BARE"
  git -C "$tmp" push -q "$BARE" main
  rm -rf "$tmp"
  echo "created: $(git --git-dir "$BARE" rev-parse main)"
fi

step "Day 2 advisories (CVE-2022-1471 and another SnakeYAML advisory)"
api POST /api/demo/osv/scenario '{"scenario":"day2"}' > /dev/null
api POST /api/demo/osv/outage '{"enabled":false}' > /dev/null

step "Registering $FULL with AI repair on, then CI uploads its resolved tree"
CLONE="file://$BARE"
ID="$(api GET /api/repositories | json "next((r['id'] for r in d if r['fullName']=='$FULL'), '')")"
if [[ -z "$ID" ]]; then
  RESP="$(api POST /api/repositories "{\"fullName\":\"$FULL\",\"defaultBranch\":\"main\",\"cloneUrl\":\"$CLONE\"}")"
  ID="$(echo "$RESP" | json 'd["repository"]["id"]')"
  TOKEN="$(echo "$RESP" | json 'd["ingestToken"]')"
else
  api PUT "/api/repositories/$ID/settings" "{\"cloneUrl\":\"$CLONE\"}" > /dev/null
  TOKEN="$(api POST "/api/repositories/$ID/ingest-token" | json 'd["ingestToken"]')"
fi
api PUT "/api/repositories/$ID/ai-repair" '{"enabled":true}' | json '"AI repair for %s: %s" % (d["fullName"], "on" if d["aiRepair"] else "off")'
rm -rf "$WORK/$NAME"
git clone -q "$BARE" "$WORK/$NAME"
PATCHPROOF_URL="$BASE" PATCHPROOF_TOKEN="$TOKEN" PATCHPROOF_REPO="$FULL" "$ROOT/demo/ci/upload-maven-tree.sh" "$WORK/$NAME"

step "Run now: detect, upgrade, build, repair, open the PR"
RUN="$(api POST /api/scans "{\"repositoryIds\":[$ID],\"remediate\":true}" | json 'd["id"]')"
echo "run #$RUN started; the build runs twice (before and after the repair)"
last=""
for _ in $(seq 1 900); do
  line="$(api GET "/api/scans/$RUN/attempts" | json '(d[0]["status"] if d else "QUEUED")')"
  [[ "$line" != "$last" ]] && { echo "  $line"; last="$line"; }
  [[ "$line" == DONE ]] && break
  sleep 2
done

step "Outcome"
api GET "/api/scans/$RUN/attempts" | python3 -c "$(cat <<'PY'
import json, sys
a = json.load(sys.stdin)[0]
print("%s: %s%s" % (a["repository"], a["outcome"], "" if not a.get("prUrl") else " -> " + a["prUrl"] + (" (draft)" if a["prDraft"] else "")))
r = a.get("repair")
if r:
    print("repair: %s by %s" % (r["status"], r["provider"]))
    print("  the upgrade first broke the build at %s:" % r.get("originalStage"))
    for line in (r.get("originalErrors") or [])[:2]:
        print("    " + line[:150])
    for t in r["attempts"]:
        print("  attempt %d: %s; rebuild %s" % (t["number"], t["summary"], (t["buildStatus"] or "not run").lower()))
        for e in t["edits"]:
            print("    %s %s%s" % (e["status"].lower(), e["file"], " (" + e["reason"] + ")" if e.get("reason") else ""))
    if r.get("diff"):
        print("  diff:")
        for line in r["diff"].splitlines():
            if line.startswith(("+", "-")) and not line.startswith(("+++", "---")):
                print("    " + line)
b = a.get("build") or {}
print("build: %s; artifacts: %s" % (b.get("status"), ", ".join("%s sha256 %s…" % (x["path"], x["sha256"][:12]) for x in b.get("artifacts", [])) or "none"))
print("candidate commit: %s" % a.get("patchCommit"))
PY
)"

step "Done"
echo "Dashboard run:  http://localhost:5173/scans/$RUN   (operator / patchproof)"
echo "Mock GitHub:    $BASE/mock-github"
