# Architecture notes

## Modules (backend `dev.patchproof`)

| Package | Responsibility |
|---|---|
| `repository` | Registered repos, per-repo CI ingest token (SHA-256 hashed, constant-time compare) |
| `inventory` | Parse `dependency:tree -DoutputType=json`, store immutable snapshots per exact commit; `INVENTORY_REFRESH` job finds the project and resolves it in the sandbox |
| `ecosystem` | One `EcosystemAdapter` each for Maven, npm and Python: inventory, registry, applying upgrades, build steps, sandbox image, log excerpts |
| `advisory` | OSV client (querybatch + pagination + retries, vulns/{id}), advisory store, range evaluation with each ecosystem's version order (`VersionScheme`) |
| `scan` | Scan runs (one model for manual/scheduled/continuous), pipeline job, finding reconciler |
| `trigger` | Scheduled and continuous triggers (`run_trigger`): settings and validation, `TriggerScheduler` (fires due triggers), repository-change signal |
| `repair` | Bounded AI repair of a broken build: `BuildRepairer` (the loop), `RepairPolicy` (readable and editable paths), `RepairModel` with Claude (`AnthropicRepairModel`, Java SDK), any OpenAI-compatible server (`OpenAiCompatibleRepairModel`) and recorded answers (`RecordedRepairModel`) |
| `integration` | Cross-service tests: setups and runs (`IntegrationService`), one test (`IntegrationTester`), its containers (`ContainerEnvironment`) or workflow run (`CiTester`), builds of current versions (`CurrentVersions`), answer checks (`Expectations`), `INTEGRATION_TEST` job for "Test now" |
| `jobs` | Durable PostgreSQL job queue with leases (`FOR UPDATE SKIP LOCKED`), retries, backoff |
| `remediation` | Planner (fixed-version choice, registry check, blockers), POM editor, candidate verifier, Maven log analysis, `REMEDIATE` job, PR rendering |
| `github` | GitHub App: JWT and installation tokens (`GitHubAppAuth`), app REST calls, `GITHUB_SYNC` job (installation and repository reconciliation), webhook endpoint with HMAC verification and delivery dedupe, Sign in with GitHub policy, status API, one-click app setup (`GitHubAppSetup`, manifest flow) and the effective app credentials (`GitHubAppCredentials`: configuration or stored by the setup) |
| `scm` | Git working copies (CLI, per-command auth header), GitHub REST/GraphQL client, GitHub Actions client (`GitHubActions`) |
| `exec` | Command runner (clean env, timeouts, logs) and build runner (Docker sandbox or local) |
| `report` | Run and failure reports (Markdown → sanitised HTML), `RUN_REPORT` job, email outbox and `EMAIL_DELIVERY` job |
| `web` | Read models and operator endpoints for the dashboard |
| `demo` | Mock OSV and mock GitHub (REST, GraphQL draft toggles, statuses, HTML PR pages over bare repos), demo profile only |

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
| `ONBOARDING` | The repository has no previous completed scan, or the project was not covered before |
| `NEW_ADVISORY` | The package version was in the last scanned snapshot, so the advisory is what changed |
| `INTRODUCED_BY_CHANGE` | The package version arrived with a dependency change |

Events: `OPENED`, `FIX_ANNOUNCED` (the advisory now lists a fix where it had none), `ADVISORY_UPDATED`,
`RESOLVED`, `REOPENED`. Withdrawn advisories never match.

### Incomplete scans

A finding is resolved only if its package was actually checked: the version left the tree, or OSV answered and
no longer lists the advisory. Packages whose lookup or advisory fetch failed keep their findings, and the repo
and run are marked `INCOMPLETE` with a note.

## Ecosystem adapters (milestone 5)

Everything outside `ecosystem` works on (ecosystem, package, version) and never asks which one it is.

- **Inventory.** npm, uv and Poetry lockfiles are only read; no repository code runs. Requirements files are
  resolved with `uv pip compile` in the sandbox.
- **Batches.** `UpgradeBatch` applies all upgrades together. If the package manager refuses, it restores the files
  and tries them one by one, so one impossible upgrade becomes a blocker and the rest go ahead.
- **npm.** The chosen version is locked exactly first and the range written back afterwards, because npm would take
  the newest release in the range and the PR must name what was tested. A transitive upgrade is first forced with an
  override; the override is dropped again if npm keeps the new version without it. Overrides are nested under the
  requiring package: with `name@version` keys, npm 10 writes a lockfile that its own `npm ci` rejects.
- **Untrusted files.** `ProjectFiles` reads and writes project files without following symbolic links.

`AdapterToolsTest` runs the real tools. Add `-DargLine=-Dpatchproof.test.runner=docker` to run it in the sandbox
images, whose tool versions can behave differently from yours.

**Several projects.** `repository_project` lists a repository's projects (folder and ecosystem) and the operator's choice.

- A snapshot still describes one commit of the whole repository; its modules carry the project they belong to. A
  project that cannot be read at that commit is copied from the previous snapshot, with `resolved_commit` naming where
  it comes from. Without that copy its findings would look resolved.
- A CI upload covers one Maven project. The others are copied the same way, then read by an `INVENTORY_REFRESH` job.
- A finding stays one per repository, advisory, package and version. `finding_occurrence` says in which projects.
- An attempt plans, patches, verifies and builds each project with findings and makes one upgrade commit. `ProjectResults`
  combines the results; `build.projects` keeps each one. Projects copied from an earlier commit become blockers.
- Unchanged Maven projects are built too when an integration test needs their jars.

**Restarts.** Job leases are two minutes and renewed in the background while a job runs, so a stopped server's work
is claimed again soon after. An attempt starts over from a fresh clone, after stopping build containers that still
work in its folder. The pull request is found by its branch, so it is updated rather than duplicated.

## Remediation pipeline (milestone 2)

One workflow for every trigger: `SCAN_RUN` → (if `scan_run.remediate`) one `REMEDIATE` job per repository →
`RUN_REPORT` → one `EMAIL_DELIVERY` job per recipient. `RunCoordinator` moves the run between stages
(`REMEDIATE`, `REPORT`, `DONE`) and sets the final status.

- **One active attempt per repository** across runs and triggers: partial unique index
  `remediation_attempt_one_active (repository_id) WHERE status <> 'DONE'`. A run that finds another attempt
  active records `SKIPPED` instead of competing for the branch.
- **Plan**: open findings are grouped per package version. The target is the lowest published, non-prerelease
  version that is at least every advisory's minimal fix (checked against `maven-metadata.xml`). Advisories
  without a fix become blockers; they never block the fixable ones.
- **Patch**: clone, then check out the pinned base commit (the snapshot's commit, not the branch tip) as
  `patchproof/security-upgrades`. The POM editor keeps formatting and comments. In order of preference it edits
  the declared literal version, the property behind it, an override of a property inherited from an external
  parent, and otherwise adds a managed pin in the pom the affected modules inherit from (transitive
  dependencies, with a comment naming the direct dependency that brings them in).
- **Verify**: re-resolve `dependency:tree` in the sandbox, re-query OSV for every resolved package, and require
  that the targeted versions are gone, the targeted advisories no longer match, and no advisory the repo did
  not already have appears. An incomplete OSV answer also blocks "ready".
- **Build**: repository build command (default `mvn -B -ntp verify`) in the sandbox. Failing stage and module
  come from Maven's `Failed to execute goal` line, with a short `[ERROR]` excerpt. SHA-256 digests of the
  built jars are recorded.
- **Publish**: force-push the branch, then reconcile before writing: find an open PR by head and update it,
  otherwise create one. Ready when verification and build pass, draft otherwise (GraphQL toggles draft state
  on an existing PR). A `patchproof/verify` commit status goes on the exact candidate SHA, so a later push of a
  different candidate is never covered by an old result.
- Every stage is persisted on `remediation_attempt` (`plan`, `verification`, `build` JSON, `log_path`). A retry
  starts from a fresh working copy. Permanent failures end as `FAILED`, and other repositories carry on.

Reports and email: `run_report` keeps one `SUMMARY` and, when anything failed, one `FAILURES` Markdown per run,
rewritten if the run is re-reported after a retry. `email_outbox` is unique on `(run, recipient, kind)`, so a
`SENT` row is never sent again. Emails contain links and outcome names only, never logs or error output.

## GitHub App connection

```
GitHub ──webhook (HMAC)──▶ /api/github/webhook ──▶ github_webhook_delivery (dedupe on delivery id)
                                   │
           installation / repository events          push to default branch
                                   ▼                                  ▼
                         GITHUB_SYNC job ──────────────────▶ INVENTORY_REFRESH job (repo, exact sha)
   (also on start, every sync-interval,       head moved?      clone with repo-scoped token → sandboxed
    and "Sync now": reconciles missed events)                  dependency:tree → snapshot (source PATCHPROOF)
```

- The payload of a webhook is only a hint. The sync asks GitHub, using the app JWT and an installation token,
  for the installation and its repositories, and makes the database match: it upserts repositories by GitHub
  repository id (renames follow), sets `removed_at` and disables repositories that are no longer selected, and
  marks deleted installations. A repository whose default-branch head is neither its snapshot commit nor its
  queued inventory commit gets a refresh. That catches pushes whose webhook was lost.
- Inventory status lives on the repository (`QUEUED`, `RESOLVING`, `OK`, `FAILED`, `UNSUPPORTED`). Resolution
  failures are recorded for that commit and not retried: the next push tries again. A refresh for an older
  commit is skipped when a newer one is queued.
- `GitHubTokenProvider` gives app repositories an installation token narrowed to that one repository. Manual
  repositories use the static token.

### One-click setup (manifest flow)

```
/setup (setup code from the log, or a signed-in operator)
   │  POST /api/github/setup/manifest ── name, permissions, URLs; state kept in the session
   ▼
browser form POST ──▶ github.com/settings/apps/new?state=… ── person clicks "Create GitHub App"
   │
   ▼  redirect: /api/github/setup/callback?code=…&state=…   (state checked against the session, used once)
POST /app-manifests/{code}/conversions ──▶ id, slug, pem, client id/secret, webhook secret, owner
   │
   ▼
GitHubAppCredentials.save ──▶ <data-dir>/github-app/{app.json, private-key.pem} (0600, dir 0700)
   └─ switches the effective app at once; GitHubAppAuth reloads the key and drops cached tokens
```

- Every consumer (`GitHubAppAuth`, webhooks, sign-in, status, the OAuth client lookup) asks
  `GitHubAppCredentials.app()` per call, so no restart is needed. An app in the configuration always wins, and
  the setup refuses to run while any app is configured.
- The OAuth client registration is looked up per request and is absent until an app exists. Spring Security's
  `oauth2Login` is therefore always wired.
- Operators after setup: the owning personal account, plus the first GitHub user to sign in from the browser
  session that completed the setup (one-time claim, stored in `app.json`). That user's sign-in returns to
  `/setup` for the install step.

## Scheduled and continuous triggers (milestone 3)

A trigger is a stored setting, and every firing creates an ordinary `scan_run`. Its `trigger` field is
`SCHEDULED` or `CONTINUOUS`, and `trigger_id` and `recipients` are copied from the trigger. Firing goes through
the same pipeline as **Run now**, so there is one workflow for all three modes.

```
TriggerScheduler (every 30s) ─▶ TriggerService.fireDue()
   SELECT … WHERE enabled AND next_run_at <= now() FOR UPDATE SKIP LOCKED LIMIT 1
   ├─ previous run still QUEUED/RUNNING? ─▶ skip (last_note), schedule the next slot
   ├─ no enabled repository in the group? ─▶ skip (last_note)
   └─ ScanService.request(mode, triggerId, group, remediate, recipients)
   next_run_at = cron.next(now, timezone) | now + poll_minutes
```

- **Durable firing.** All state is in `run_trigger`. Claiming with `SKIP LOCKED` means several instances never
  fire the same trigger twice.
- **Catch-up.** The next slot is computed from *now*, so a trigger that was due during downtime fires once.
- **Repository changes.** When `SnapshotService` moves `repository.current_snapshot_id` to a different snapshot,
  continuous triggers covering that repository get
  `next_run_at = least(next_run_at, now + change-delay)` (30s by default). The snapshot can come from a push
  webhook, the periodic GitHub sync that reconciles missed pushes, or a CI upload.

What happens after detection (`RunCoordinator.detectionFinished`):

| Trigger | Remediation | Report and email |
|---|---|---|
| MANUAL | every repository, when asked | when it remediated |
| SCHEDULED | every repository, when configured | always: the recurring report |
| CONTINUOUS | only repositories with new work, when configured | only when there is new work; otherwise the run finishes with a `notice` and no report or email |

**New work** means `finding_event` rows of this run of type `OPENED`, `REOPENED` or `FIX_ANNOUNCED` on findings
that are still open. Reports and emails add a "New since the last check" section.

**Deduplication across triggers** comes from the same mechanisms as before:

- findings are unique per repository, canonical advisory, package and version, and reconciliation is
  serialised per repository;
- at most one patch attempt per repository is active (`remediation_attempt_one_active`);
- the email outbox is unique per run and recipient.

An OSV outage leaves a run INCOMPLETE with findings kept, as in milestone 1. A quiet continuous check says so in
its notice.

## Build repair (milestone 4)

When the candidate build fails at `compile`, `test-compile` or `test`, and the repository has `ai_repair` on, the
`REMEDIATE` job enters `REPAIRING` before it publishes.

```
for attempt in 1..max-attempts (within time-limit):
    prompt = upgrade summary + <build_errors> + <upgrade_diff> + <upstream_notes> + failing <file>s
    loop up to max-turns:  model turn → tool calls → RepairPolicy + limits → apply → tool results
    no edit applied → stop (NO_EDITS)
    rerun the original build (same sandbox, same command)
    passed → commit "Adapt code to the upgraded dependencies" → candidate = that commit (REPAIRED)
    failed at another stage → stop
failed → git checkout -- . (edits discarded) → FAILED, the PR holds the upgrade only
```

- **The model proposes, PatchProof decides.** The only tools are `read_file` and `replace_in_file`. The loop
  validates every argument: the path must stay inside the project folder, the file must not be a credentials
  file, and the old text must be exact and unique. It also enforces the edit size and the changed-line budget.
  Refused and failed calls go back to the model as tool errors, and are recorded.
- **Review.** Edits to test code, security-related code or application configuration are applied but listed in
  `needsReview`. The PR then stays a draft, and the commit status explains why.
- **Data.** The full record is stored in `remediation_attempt.repair` (JSONB):
  - the original stage and errors;
  - each attempt's explanation, edits and rebuild result;
  - the diff, the commit and the changed files.
  The PR body, both reports and the run page render it. The reported `build` is the passing rebuild when
  repaired, otherwise the original failure.
- **Claude.** `AnthropicRepairModel` is a manual tool-use loop on the official Java SDK. Assistant messages are
  appended exactly as returned (thinking blocks included), and tool results go back in one user message. The
  model is `claude-opus-5-5` at the configured effort, and the server-side refusal fallback is enabled.
- **OpenAI-compatible.** `OpenAiCompatibleRepairModel` posts to `{base-url}/chat/completions` with the JDK HTTP
  client, so it needs no vendor SDK. The tools go out as functions; tool calls come back with their arguments as a
  JSON string (or an object, from some local servers). Results go back as `tool` messages. Only the standard
  message fields are sent back. A `refusal` or `content_filter` maps to a refusal. Errors are reported without
  the provider's text for 401/403, and with key-like strings redacted otherwise. `OPENAI_API_KEY` is used only
  when the base URL is `api.openai.com`.
- **Recorded.** `RecordedRepairModel` replays `demo/repair-fixtures/recorded.json` for the demo and tests.

## Integration tests (milestone 4)

`REMEDIATE` enters `TESTING` before it publishes when an enabled `integration_setup` includes the repository. Each
setup gives one `integration_run`, whose `result` (JSONB) feeds the PR, commit status, reports, email and dashboard.

```
jars:     candidate = the jar of the verified build; others = current snapshot commit, built with -DskipTests, cached
start:    private network → supporting containers → services → wait for each health check
check:    each handshake (curl in a probe container) → test command, if all passed
finish:   container logs to the run log → remove containers and network
FAILED →  the same test without the upgrade → "the upgrade causes this" or "not new"
```

- **Exact artifacts.** Every jar is copied, hashed and compared with the digest its build recorded before it runs.
- **Statuses.** `FAILED` is about the upgrade or the conversation; `BLOCKED` means the test could not be carried
  out. Both keep a required setup's PR in draft. An error in the tester never fails the remediation.
- **Network.** `docker network create --internal` unless internet is allowed, and no published ports, so it works
  the same when PatchProof runs in a container itself. Handshake values reach curl as quoted config on stdin, never
  through a shell. The test command's container also joins the default network for Maven downloads.
- **CI.** With `config.ci`, `CiTester` replaces the container steps. The candidate branch is pushed first, with a
  pending commit status. `workflow_dispatch` (API version 2026-03-10) returns the run id, which is stored in
  `integration_run` at once; PatchProof polls that run and cancels it on a timeout or when a restart left it behind.
  A run is never started twice after an unclear answer: the test is `BLOCKED` instead. Expectations are not sent to
  the workflow. It returns status and body per handshake in the artifact `patchproof-results`, and `judge` applies
  the same rules as for containers. The artifact download's redirect is followed without the GitHub token.
- **Actions permission.** Workflow calls use their own installation token (`actions: write` on one repository), so
  apps without that permission keep working for everything else.
- **Clean-up.** Containers and networks carry a label derived from the work directory. Leftovers of a crash are
  removed at the next start, without touching another instance's.

## Security notes

- GitHub App: the private key is read from a file or a secret and used only to sign 9-minute JWTs. Installation
  tokens are narrowed to one repository and four permissions, cached in memory only, and never written to the
  working copy. Webhooks must carry a valid HMAC-SHA256 signature (constant-time compare). The endpoint does
  nothing without a configured secret, and each delivery id is processed once.
- One-click setup: only while no app is configured. Getting a manifest needs the random 96-bit setup code printed
  in the log at start-up (constant-time compare), or an operator session. The callback is accepted only with the
  state stored in the same browser session, once. The conversion code is single-use and expires in an hour. The
  stored key and secrets are owner-only files outside the repository and are never returned by any API.
- Sign in with GitHub proves identity only. An allow-list (or membership of an installation) decides who is an
  operator, and anyone else is refused before a session is created. The OAuth flow uses state and PKCE (Spring
  Security).
- Ingest tokens are random 256-bit values; only hashes are stored. The ingest path has its own auth and no CSRF.
- Operator API: session + SPA CSRF. Demo endpoints exist only when `patchproof.demo.mock-osv.enabled=true`.
- OSV content is stored and displayed as data; the dashboard renders it as text, never HTML. Reports are
  rendered with CommonMark with raw HTML escaped and unsafe URL schemes removed. PR bodies escape advisory text.
- Repository code (resolution, builds, tests) runs in a throwaway container: no credentials, no host env,
  CPU, memory and process limits, `no-new-privileges`. Git runs on the host with hooks disabled
  (`core.hooksPath=/dev/null`), no credential helper, and the token passed per command as a header.
- Build commands are split on whitespace and run without a shell. Clone URLs must be https (no credentials) or,
  in the demo only, `file:///`. The log endpoint only serves files inside the work directory.
- Build logs are untrusted input: they are stored and displayed as text, and only a filtered excerpt reaches
  PRs and reports. None of it goes into email.
