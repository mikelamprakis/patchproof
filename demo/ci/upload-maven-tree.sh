#!/usr/bin/env bash
# Resolves a Maven project's multi-module dependency tree and uploads it to PatchProof.
# Run from CI on the default branch (see github-actions-patchproof.yml) or locally.
#
#   PATCHPROOF_URL     e.g. https://patchproof.example.com
#   PATCHPROOF_TOKEN   the repository's ingest token (store it as a CI secret)
#   PATCHPROOF_REPO    owner/name as registered in PatchProof (default: $GITHUB_REPOSITORY)
#   PATCHPROOF_PROJECT_DIR   the project's folder in the repository, e.g. services/api. Only needed when the repository
#                      has several Maven projects
#   COMMIT_SHA, REF    default: $GITHUB_SHA / $GITHUB_REF, else read from git
#
# Usage: upload-maven-tree.sh [project-dir]
set -euo pipefail

PROJECT_DIR="${1:-.}"
: "${PATCHPROOF_URL:?set PATCHPROOF_URL}"
: "${PATCHPROOF_TOKEN:?set PATCHPROOF_TOKEN}"
REPO="${PATCHPROOF_REPO:-${GITHUB_REPOSITORY:-}}"
: "${REPO:?set PATCHPROOF_REPO (owner/name)}"
SHA="${COMMIT_SHA:-${GITHUB_SHA:-$(git -C "$PROJECT_DIR" rev-parse HEAD)}}"
REF="${REF:-${GITHUB_REF:-refs/heads/$(git -C "$PROJECT_DIR" rev-parse --abbrev-ref HEAD)}}"

cd "$PROJECT_DIR"
# maven-dependency-plugin 3.7.0+ writes one JSON tree per module.
mvn -B -q org.apache.maven.plugins:maven-dependency-plugin:3.7.0:tree \
  -DoutputType=json -DoutputFile=target/patchproof-dependency-tree.json

PAYLOAD="$(mktemp)"
trap 'rm -f "$PAYLOAD"' EXIT
python3 - "$REPO" "$SHA" "$REF" "$PAYLOAD" <<'PY'
import json, os, pathlib, sys
repo, sha, ref, out = sys.argv[1:5]
files = sorted(pathlib.Path(".").rglob("target/patchproof-dependency-tree.json"))
if not files:
    sys.exit("no dependency trees were produced")
modules = [json.loads(f.read_text()) for f in files]
json.dump({"repository": repo, "commitSha": sha, "ref": ref, "modules": modules,
           "projectDir": os.environ.get("PATCHPROOF_PROJECT_DIR") or None}, open(out, "w"))
print(f"collected {len(modules)} module tree(s) for {repo}@{sha[:12]}", file=sys.stderr)
PY

curl -fsS -X POST "$PATCHPROOF_URL/api/ingest/maven-tree" \
  -H "Authorization: Bearer $PATCHPROOF_TOKEN" -H "Content-Type: application/json" \
  --data-binary "@$PAYLOAD"
echo
