# Architecture notes

## Modules (backend `dev.patchproof`)

| Package | Responsibility |
|---|---|
| `repository` | Registered repos, per-repo CI ingest token (SHA-256 hashed, constant-time compare) |
| `inventory` | Parse `dependency:tree -DoutputType=json`, store immutable snapshots per exact commit |
| `advisory` | OSV client (querybatch + pagination + retries, vulns/{id}), advisory store, Maven range evaluation |
| `scan` | Scan runs (one model for manual/scheduled/continuous), pipeline job, finding reconciler |
| `jobs` | Durable PostgreSQL job queue with leases (`FOR UPDATE SKIP LOCKED`), retries, backoff |
| `web` | Read models and operator endpoints for the dashboard |
| `demo` | Mock OSV server replaying recorded fixtures; scenario/outage switches (demo profile only) |

## Data model

- `dependency_snapshot` is pinned to `(repository, commit_sha)` plus a content hash; re-uploads are idempotent.
  `repository.current_snapshot_id` points at the latest default-branch snapshot.
- `snapshot_package` keeps one row per occurrence (module + path), with scope, type, classifier, optional,
  direct/transitive and depth. Modules of the same reactor build stay in paths but are not packages.
- `advisory` stores the full OSV record; `advisory_alias` holds CVE/GHSA aliases; `canonical_id` groups records
  that alias each other. `advisory_affected` keeps ranges and versions per package.
- `osv_lookup` caches OSV's answer per exact package version, shared across repositories.
- `finding` is unique on `(repository, canonical advisory, ecosystem, package, version)`, keeps `first_seen_*`,
  `last_seen_*`, the fixes that apply to this version's release line, and `origin`.
  `finding_occurrence` holds dependency paths per snapshot; `finding_event` is the timeline.

## Scan pipeline (job `SCAN_RUN`)

1. **LOOKUP**: distinct `(ecosystem, name, version)` across all repos in the run, queried in batches of 1000;
   queries with `next_page_token` are re-sent until exhausted. A failing batch marks only its packages failed.
2. **ADVISORIES**: fetch full records only for ids that are new or whose `modified` timestamp is newer.
3. **RECONCILE**: per repo, each in its own transaction under a per-repo advisory lock, so one repo failing
   leaves the others complete.

Re-running a crashed job is safe: it skips terminal runs and repos already reconciled.

### Classification

| Origin | Rule |
|---|---|
| `ONBOARDING` | The repository has no previous completed scan |
| `NEW_ADVISORY` | The package version was in the last scanned snapshot, so the advisory is what changed |
| `INTRODUCED_BY_CHANGE` | The package version arrived with a dependency change |

Events: `OPENED`, `FIX_ANNOUNCED` (the advisory now lists a fix where it had none), `ADVISORY_UPDATED`,
`RESOLVED`, `REOPENED`. Withdrawn advisories never match.

### Incomplete scans

A finding is resolved only if its package was actually checked: the version left the tree, or OSV answered and
no longer lists the advisory. Packages whose lookup or advisory fetch failed keep their findings, and the repo
and run are marked `INCOMPLETE` with a note.

## Security notes

- Ingest tokens are random 256-bit values; only hashes are stored. The ingest path has its own auth and no CSRF.
- Operator API: session + SPA CSRF. Demo endpoints exist only when `patchproof.demo.mock-osv.enabled=true`.
- OSV content is stored and displayed as data; the dashboard renders it as text, never HTML.
