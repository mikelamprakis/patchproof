# PatchProof

Detects known vulnerabilities in the dependencies of selected GitHub repositories and (in later milestones)
prepares verified upgrade PRs and emails operators a report. See `CLAUDE.md` for the full product brief.

**Status: milestone 1 (detection) is done.** Maven inventories are imported from CI, matched against OSV, and
turned into deduplicated, classified findings with dependency paths and advisory links. Patching, PRs, reports,
email, the GitHub App, and npm/Python come in later milestones (see [Roadmap](#roadmap)).

## Layout

| Path | What |
|---|---|
| `backend/` | Java 21 / Spring Boot 4 modular monolith, PostgreSQL + Flyway, durable DB-backed jobs |
| `frontend/` | React + Vite + TypeScript operator dashboard |
| `demo/sample-repos/orders-service/` | Multi-module Maven sample with deliberately old dependencies |
| `demo/osv-fixtures/{day1,day2}/` | Real OSV records, recorded from api.osv.dev, replayed by the demo |
| `demo/ci/` | CI upload script and a GitHub Actions workflow example |
| `demo/run-milestone1.sh` | Scripted milestone 1 demo |
| `docs/architecture.md` | Design notes: data model, scan pipeline, finding classification |

## Run the demo

Requires Docker, JDK 21+, Maven 3.9+, Node 20+, python3.

```bash
docker compose up -d db                                            # PostgreSQL on localhost:5434
(cd backend && mvn spring-boot:run -Dspring-boot.run.profiles=demo) # API on :8085
(cd frontend && npm install && npm run dev)                         # dashboard on :5173
./demo/run-milestone1.sh
```

The demo profile serves recorded OSV records from the app itself (`/mock-osv`, real OSV wire format, page size 1
so pagination is exercised) and creates the operator **operator / patchproof**.

What the script does:

1. Signs in, selects the **day1** advisory fixtures (Text4Shell in commons-text, CVE-2022-38752 in SnakeYAML).
2. Registers `demo/orders-service` and receives its CI ingest token.
3. Runs `demo/ci/upload-maven-tree.sh` on the sample, exactly as CI would: `mvn dependency:tree -DoutputType=json`
   per module, bundled and POSTed to `/api/ingest/maven-tree` for one commit.
4. **Scan 1** baselines the repo: 2 findings, origin `ONBOARDING`.
5. Switches to **day2**, where CVE-2022-1471 (SnakeYAML) also exists. The commit is unchanged.
6. **Scan 2** produces exactly one new finding, `GHSA-mjmj-j48q-9wg2`, origin `NEW_ADVISORY`, with the path
   `orders-api → jackson-dataformat-yaml:2.13.4 → snakeyaml:1.31`, fixed version 2.0, and its osv.dev link.

Then open http://localhost:5173. Other demo controls (operator session required):

```bash
POST /api/demo/osv/scenario {"scenario":"day1"|"day2"}   # switch recorded advisories
POST /api/demo/osv/outage   {"enabled":true}              # OSV returns 503: scans end INCOMPLETE, findings are kept
```

Reset everything with `docker compose down -v`.

## Tests

```bash
cd backend && mvn test     # needs Docker (Testcontainers PostgreSQL)
```

`DetectionAcceptanceTest` is the milestone 1 acceptance test, run against real PostgreSQL with the OSV client
talking HTTP to the mock. It covers: same commit, new advisory → one new finding with path and link;
idempotent re-upload; OSV outage → scan INCOMPLETE and previous findings preserved; dependency change →
resolved plus `INTRODUCED_BY_CHANGE` findings. Unit tests cover the Maven tree parser and OSV range evaluation
(Maven version ordering).

## Configure live integrations

### OSV (live)

The default profile uses `https://api.osv.dev` (no key needed). Override with `PATCHPROOF_OSV_URL`.
To try live data with the demo operator:

```bash
cd backend && mvn spring-boot:run -Dspring-boot.run.profiles=demo \
  -Dspring-boot.run.arguments=--patchproof.osv.base-url=https://api.osv.dev
```

Verified on 2026-12-07: the sample repo matches 20 live advisories, and a rescan creates none.

### Database

`PATCHPROOF_DB_URL`, `PATCHPROOF_DB_USER`, `PATCHPROOF_DB_PASSWORD` (default: the compose database).
Flyway migrates on start.

### Operators

Until GitHub sign-in lands, operators are configured with encoded passwords:

```yaml
patchproof:
  security:
    operators:
      - username: alice
        password: "{bcrypt}$2y$10$..."   # htpasswd -bnBC 10 "" 'secret' | tr -d ':\n'
```

The dashboard uses a session cookie with SPA-style CSRF (`XSRF-TOKEN` cookie → `X-XSRF-TOKEN` header).

### CI inventory upload (Maven)

1. Register the repository in the dashboard (**Add repository**) and copy the ingest token (shown once).
2. Store it as the repo secret `PATCHPROOF_INGEST_TOKEN` and set the variable `PATCHPROOF_URL`.
3. Commit `demo/ci/upload-maven-tree.sh` as `.patchproof/upload-maven-tree.sh` and
   `demo/ci/github-actions-patchproof.yml` as `.github/workflows/patchproof.yml`.

Every default-branch push uploads the resolved tree of all modules (needs maven-dependency-plugin 3.7.0+, which
the script invokes explicitly). Uploads for other refs are stored but do not replace the current inventory.

## API (milestone 1)

| Method | Path | Auth |
|---|---|---|
| POST | `/api/ingest/maven-tree` | `Bearer <ingest token>` |
| GET/POST | `/api/repositories`, `POST /api/repositories/{id}/ingest-token` | operator |
| GET | `/api/findings?repositoryId=&status=OPEN\|RESOLVED`, `/api/findings/{id}` | operator |
| GET/POST | `/api/scans`, `GET /api/scans/{id}` | operator |
| POST/GET | `/api/auth/login`, `/api/auth/logout`, `/api/auth/me`, `/api/auth/csrf` | — |

## Roadmap

- [x] **M1 Detection**: Maven tree import, snapshots at exact commits, deduplicated OSV batch lookups with
      pagination, advisory/alias storage, finding classification, incomplete-scan safety, durable jobs, dashboard.
- [ ] **M2 Manual remediation**: GitHub App (installation tokens, webhook verification, push-triggered refresh
      and missed-event reconciliation), upgrade selection incl. transitive/BOM, isolated branch + build, PR,
      reports, Mailpit email capture.
- [ ] **M3 Scheduled & continuous** triggers, advisory polling, cross-trigger dedup.
- [ ] **M4 AI repair loop & cross-service integration tests.**
- [ ] **M5 npm and Python adapters**, mixed-repo runs, resume after restart.

Not in M1 yet: the `github_installation` table exists but nothing fills it; build-SBOM association is deferred.
