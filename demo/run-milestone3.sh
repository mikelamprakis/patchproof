#!/usr/bin/env bash
# Milestone 3 demo: scheduled and continuous triggers on an unchanged repository.
#
#   1. A continuous check of an unchanged commit stays quiet.
#   2. A new advisory is published: the next continuous check finds it and emails its recipient.
#   3. A scheduled run of the same repository finds nothing new: one finding per advisory across triggers.
#   4. OSV goes down: both triggers' runs are INCOMPLETE and every finding is kept; the scheduled run's email
#      links a failure report, the continuous check stays quiet.
#
# Triggers are started with their "Run now", which fires them exactly as the scheduler does when they are due.
#
# Prerequisites (see README.md):
#   docker compose up -d db mailpit
#   (cd backend && mvn spring-boot:run -Dspring-boot.run.profiles=demo)
set -euo pipefail

BASE="${PATCHPROOF_URL:-http://localhost:8085}"
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
SAMPLE="$ROOT/demo/sample-repos/orders-service"
REPO="demo/orders-m3"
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
refresh_csrf
curl -fsS -b "$JAR" -c "$JAR" -X POST "$BASE/api/auth/login" -H "X-XSRF-TOKEN: $(xsrf)" \
  --data-urlencode username=operator --data-urlencode password=patchproof > /dev/null
api POST /api/demo/osv/outage '{"enabled":false}' > /dev/null
api POST /api/demo/osv/scenario '{"scenario":"day1"}' > /dev/null
echo "signed in; OSV fixtures: day1"

step "Registering $REPO and uploading its dependency tree from CI"
REPO_ID="$(api GET /api/repositories | json "next((r['id'] for r in d if r['fullName']=='$REPO'), '')")"
if [[ -z "$REPO_ID" ]]; then
  RESPONSE="$(api POST /api/repositories "{\"fullName\":\"$REPO\",\"defaultBranch\":\"main\"}")"
  REPO_ID="$(echo "$RESPONSE" | json 'd["repository"]["id"]')"
  TOKEN="$(echo "$RESPONSE" | json 'd["ingestToken"]')"
else
  TOKEN="$(api POST "/api/repositories/$REPO_ID/ingest-token" | json 'd["ingestToken"]')"
fi
COMMIT_SHA="$(cat "$SAMPLE"/pom.xml "$SAMPLE"/*/pom.xml | shasum -a 1 | cut -d' ' -f1)"
PATCHPROOF_URL="$BASE" PATCHPROOF_TOKEN="$TOKEN" PATCHPROOF_REPO="$REPO" COMMIT_SHA="$COMMIT_SHA" \
  REF=refs/heads/main "$ROOT/demo/ci/upload-maven-tree.sh" "$SAMPLE"
rm -rf "$SAMPLE"/target "$SAMPLE"/*/target

step "Creating two triggers for $REPO (detection only, so no pull requests)"
for id in $(api GET /api/triggers | json "' '.join(str(t['id']) for t in d if t['name'].startswith('M3 demo'))"); do
  api DELETE "/api/triggers/$id" > /dev/null
done
CONTINUOUS="$(api POST /api/triggers "{\"name\":\"M3 demo: continuous\",\"mode\":\"CONTINUOUS\",\"pollMinutes\":15,
  \"repositoryIds\":[$REPO_ID],\"remediate\":false,\"recipients\":[\"oncall@patchproof.local\"]}" | json 'd["id"]')"
SCHEDULED="$(api POST /api/triggers "{\"name\":\"M3 demo: nightly\",\"mode\":\"SCHEDULED\",\"cron\":\"0 0 6 * * *\",
  \"timezone\":\"Europe/London\",\"repositoryIds\":[$REPO_ID],\"remediate\":false}" | json 'd["id"]')"
api GET "/api/triggers/$SCHEDULED" | json '"nightly: next run %s (every day 06:00 Europe/London)" % d["nextRunAt"]'
api GET "/api/triggers/$CONTINUOUS" | json '"continuous: next poll %s (every 15 minutes)" % d["nextRunAt"]'

fire() { # fire TRIGGER-ID LABEL: runs it now and waits for its run to finish
  local run status
  run="$(api POST "/api/triggers/$1/run" | json 'd["runId"]')"
  for _ in $(seq 1 90); do
    status="$(api GET "/api/scans/$run" | json 'd["status"]')"
    [[ "$status" != QUEUED && "$status" != RUNNING ]] && break
    sleep 1
  done
  sleep 2   # let the email job deliver
  api GET "/api/scans/$run" | python3 -c "$(cat <<'PY'
import json, sys
d = json.load(sys.stdin)
r = (d["repositories"] or [{}])[0]
mails = ", ".join("%s (%s)" % (e["recipient"], e["status"].lower()) for e in (d["emails"] or [])) or "none"
print("%s: run #%s %s · %s new, %s open, %s resolved" % (sys.argv[1], d["id"], d["status"], r.get("findingsNew"),
      r.get("findingsOpen"), r.get("findingsResolved")))
print("  reports: %s · email: %s" % (", ".join(k.lower() for k in (d["reports"] or [])) or "none", mails))
if d.get("notice"): print("  " + d["notice"])
PY
)" "$2"
}

step "1. Continuous checks of the unchanged commit"
fire "$CONTINUOUS" "check"
echo "(a repository's first check reports everything it finds; re-running this demo, it may say 'vulnerable again')"
fire "$CONTINUOUS" "check again"

step "2. Day 2: a new advisory (CVE-2022-1471, SnakeYAML) is published; the commit is unchanged"
api POST /api/demo/osv/scenario '{"scenario":"day2"}' > /dev/null
fire "$CONTINUOUS" "continuous check"

step "3. The scheduled run finds the same vulnerabilities: nothing new, one finding per advisory"
fire "$SCHEDULED" "nightly run"
api GET "/api/findings?repositoryId=$REPO_ID&status=OPEN" | json '"open findings: %d (%s)" % (len(d), ", ".join(sorted(f["advisoryId"] for f in d)))'

step "4. OSV is down"
api POST /api/demo/osv/outage '{"enabled":true}' > /dev/null
fire "$CONTINUOUS" "continuous check"
fire "$SCHEDULED" "nightly run"
api GET "/api/findings?repositoryId=$REPO_ID&status=OPEN" | json '"open findings: %d, all kept" % len(d)'
api POST /api/demo/osv/outage '{"enabled":false}' > /dev/null
echo "OSV is back"

step "Done"
echo "Automation:  http://localhost:5173/automation  (operator / patchproof)"
echo "Emails:      http://localhost:8025 (Mailpit)"
