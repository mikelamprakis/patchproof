#!/usr/bin/env bash
# Milestone 1 demo: import one Maven tree, baseline it, then simulate a new OSV advisory against the same
# commit. The second scan produces exactly one new finding with a dependency path and an advisory link.
#
# Prerequisites (see README.md):
#   docker compose up -d db
#   (cd backend && mvn spring-boot:run -Dspring-boot.run.profiles=demo)
set -euo pipefail

BASE="${PATCHPROOF_URL:-http://localhost:8085}"
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
SAMPLE="$ROOT/demo/sample-repos/orders-service"
REPO="demo/orders-service"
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

step "Checking PatchProof at $BASE"
curl -fsS "$BASE/actuator/health" > /dev/null || { echo "PatchProof is not running at $BASE"; exit 1; }

step "Signing in as the demo operator"
refresh_csrf
curl -fsS -b "$JAR" -c "$JAR" -X POST "$BASE/api/auth/login" -H "X-XSRF-TOKEN: $(xsrf)" \
  --data-urlencode username=operator --data-urlencode password=patchproof > /dev/null
api GET /api/auth/me | json 'd["username"]'

step "Day 1: recorded OSV fixtures contain Text4Shell (commons-text) and one SnakeYAML advisory"
api POST /api/demo/osv/scenario '{"scenario":"day1"}' | json 'd["scenario"]'

step "Registering $REPO (or rotating its ingest token if it already exists)"
REPO_ID="$(api GET /api/repositories | json "next((r['id'] for r in d if r['fullName']=='$REPO'), '')")"
if [[ -z "$REPO_ID" ]]; then
  RESPONSE="$(api POST /api/repositories "{\"fullName\":\"$REPO\",\"defaultBranch\":\"main\"}")"
  REPO_ID="$(echo "$RESPONSE" | json 'd["repository"]["id"]')"
  TOKEN="$(echo "$RESPONSE" | json 'd["ingestToken"]')"
else
  TOKEN="$(api POST "/api/repositories/$REPO_ID/ingest-token" | json 'd["ingestToken"]')"
fi
echo "repository id $REPO_ID"

# The sample lives inside this repo rather than its own git repository, so its "commit" is a content hash
# of its poms: unchanged sources give the same commit id.
COMMIT_SHA="$(cat "$SAMPLE"/pom.xml "$SAMPLE"/*/pom.xml | shasum -a 1 | cut -d' ' -f1)"

step "CI uploads the resolved multi-module tree for commit ${COMMIT_SHA:0:12}"
PATCHPROOF_URL="$BASE" PATCHPROOF_TOKEN="$TOKEN" PATCHPROOF_REPO="$REPO" COMMIT_SHA="$COMMIT_SHA" \
  REF=refs/heads/main "$ROOT/demo/ci/upload-maven-tree.sh" "$SAMPLE"
rm -rf "$SAMPLE"/target "$SAMPLE"/*/target

scan() {
  local id status
  id="$(api POST /api/scans "{\"repositoryIds\":[$REPO_ID]}" | json 'd["id"]')"
  for _ in $(seq 1 60); do
    status="$(api GET "/api/scans/$id" | json 'd["status"]')"
    [[ "$status" != QUEUED && "$status" != RUNNING ]] && break
    sleep 1
  done
  api GET "/api/scans/$id" | json '"scan #%s %s: %s new, %s open, %s resolved" % (d["id"], d["status"], d["repositories"][0]["findingsNew"], d["repositories"][0]["findingsOpen"], d["repositories"][0]["findingsResolved"])'
  SCAN_ID="$id"
}

show_findings() { # show_findings [scan-id to filter on]
  api GET "/api/findings?repositoryId=$REPO_ID&status=OPEN" | python3 -c "$(cat <<'PY'
import json, sys
only = sys.argv[1] if len(sys.argv) > 1 else ""
for f in json.load(sys.stdin):
    if only and str(f["firstSeenScanId"]) != only:
        continue
    print("- %s (%s) %s" % (f["advisoryId"], ", ".join(f["aliases"] or []), f["severity"] or ""))
    print("  %s:%s  origin=%s  fixed in=%s" % (f["packageName"], f["version"], f["origin"], f["fixedVersions"]))
    for p in f["paths"] or []:
        print("  path: %s  [%s]" % (" -> ".join(p["path"]), p["scope"]))
    print("  " + f["advisoryUrl"])
PY
)" "${1:-}"
}

step "Scan 1 (baseline)"
scan
show_findings

step "Day 2: a new advisory (CVE-2022-1471, SnakeYAML) appears; the commit is unchanged"
api POST /api/demo/osv/scenario '{"scenario":"day2"}' | json 'd["scenario"]'

step "Scan 2"
scan
echo "New findings from scan #$SCAN_ID:"
show_findings "$SCAN_ID"

step "Done. Open the dashboard at http://localhost:5173 (operator / patchproof)"
