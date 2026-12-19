# PatchProof

Free, open-source and self-hosted: PatchProof watches the GitHub repositories you pick for dependencies with
known vulnerabilities, prepares upgrade pull requests it has built and tested, and emails you a report.

- **Detect.** It takes each repository's resolved Maven, npm or Python dependencies (direct and transitive) and
  matches them against [OSV](https://osv.dev). New advisories are caught even when the code has not changed.
- **Patch and verify.** For each vulnerable package it picks a published fixed version, upgrades it on an
  isolated branch, re-resolves to prove the vulnerability is gone, and builds and tests the repository in a
  sandboxed container.
- **Publish.** It opens one pull request per repository: ready for review when the build passes, a draft when it
  fails. It records a blocker when no fixed release exists, writes a run report and a failure report, and emails
  operators.
- **Your server, your keys.** It runs on your machine as its own private GitHub App, created in one click.
  Nothing goes to a third-party service except GitHub and the public OSV API.

![The Repositories page: each repository's projects, its dependency snapshot and its open vulnerabilities](docs/screenshots/repositories.png)

![A run: the upgrade pull request, what was verified, each project's build and every upgraded package with its advisories](docs/screenshots/run.png)

## Quickstart

You need Docker (Engine 26 or newer, with Compose).

```bash
git clone https://github.com/mikelamprakis/patchproof && cd patchproof
cp deploy/.env.example deploy/.env      # set POSTGRES_PASSWORD, e.g. to the output of: openssl rand -hex 24
docker compose -f deploy/compose.yaml up -d --build
docker compose -f deploy/compose.yaml logs patchproof | grep -A1 "setup code"
```

1. Open http://localhost:8080/setup and enter the setup code from the log.
2. **Create the app on GitHub.** GitHub creates a private GitHub App on your account and hands its keys straight
   back to PatchProof. There is nothing to copy or download.
3. **Sign in with GitHub**, then **choose repositories** to install it on. PatchProof syncs them and takes their
   dependency inventories.
4. Open **Findings** to see the vulnerabilities. On **Repositories**, select repositories and click **Run now**
   to get verified upgrade pull requests.

PatchProof watches your repositories while it runs. On your own computer that is while the computer is on; when it
starts again, it catches up on what it missed. To watch around the clock, run it on a server: see
[docs/self-hosting.md](docs/self-hosting.md) for TLS, webhooks and email.

## Status

Early. Maven, npm and Python (uv, Poetry, requirements files) are supported. Done:

- detection (milestone 1);
- manual remediation with verified pull requests and reports (milestone 2);
- the GitHub App with one-click setup, tested against a real repository;
- self-hosting with Docker Compose;
- scheduled runs and continuous checks (milestone 3);
- an optional, bounded AI repair of builds an upgrade breaks (milestone 4, part 1);
- cross-service integration tests, in containers or in your own CI, set up in the dashboard (milestone 4, part 2);
- npm and Python, runs over mixed repositories, and resuming after a restart (milestone 5);
- several projects in one repository, such as a Java backend and an npm frontend, in one pull request.

Next:

- Kafka and gRPC handshakes;
- Yarn, pnpm and private registries.

See the [Roadmap](#roadmap) and `CLAUDE.md` for the full product brief.

Contributions are welcome: see [CONTRIBUTING.md](CONTRIBUTING.md). Report security problems privately as
described in [SECURITY.md](SECURITY.md). Licensed under the [Apache License 2.0](LICENSE).

The rest of this README covers running PatchProof from source, using it and configuring it.

## Layout

| Path | What |
|---|---|
| `backend/` | Java 21 / Spring Boot 4 modular monolith, PostgreSQL + Flyway, durable DB-backed jobs |
| `frontend/` | React + Vite + TypeScript operator dashboard |
| `backend/src/test/` | Tests, with their own stand-ins for GitHub and OSV, recorded advisories and sample projects |
| `ci/` | CI upload script and a GitHub Actions workflow example |
| `start.sh` | Starts everything from source |
| `Dockerfile`, `deploy/` | The self-hosting image (dashboard bundled into the jar) and its Compose file |
| `docs/self-hosting.md` | Running it on your own machine or server |
| `docs/architecture.md` | Design notes: data model, scan pipeline, finding classification |

## Run it from source

Requires Docker, JDK 21+, Maven 3.9+ and Node 22+.

```bash
./start.sh
```

It starts PostgreSQL, the backend (:8085) and the dashboard (http://localhost:5173), working on your real GitHub
repositories and live OSV data. Ctrl-C stops the backend and the dashboard. Emails go to a local mailbox at
http://localhost:8025 unless you configure a mail server.

- **First time:** open http://localhost:5173/setup and enter the setup code `start.sh` prints. See
  [one-click setup](#github-app-one-click-setup-recommended).
- **You already have a GitHub App, or want other settings:** copy `backend/application-live.example.yml` to
  `backend/config/application-live.yml` (git-ignored) and fill it in. It is read on every start.

## Use it

- **GitHub** page: what the app is connected to. **Choose repositories** opens the app's settings on GitHub.
- **Repositories**: select some and press **Run now**. With *Prepare upgrade PRs* ticked, **this opens real pull
  requests**; without it, the run only looks for vulnerabilities. Runs are safe to repeat: the branch
  `patchproof/security-upgrades` is updated, and so is its open PR, never duplicated.
- **Scan runs**: checks, changes, blockers, build errors, artifact digests, PR and log links, **Retry**, both
  reports and email delivery for each run.
- **Automation**: runs that start on their own.
  - *Scheduled:* every day, weekdays, weekly, or a cron expression, in a chosen timezone.
  - *Continuous:* polls advisories every N minutes (at least 5). A new default-branch inventory brings its next
    check forward to within a minute. It stays quiet when there is nothing new, and prepares PRs only for
    repositories with new work.
  - Both take a repository group, **Prepare upgrade PRs**, and recipients (empty means the configured ones). A
    trigger never overlaps its own previous run, and one that was due while PatchProof was down fires once.

A run survives a restart: the repository it was working on starts over within two minutes, and finished ones are
not repeated.

## Tests

```bash
cd backend && mvn test     # needs Docker (Testcontainers PostgreSQL)
```

`RepairAcceptanceTest` is the milestone 4 repair test. The SnakeYAML 2.0 upgrade breaks the orders-service sample,
and a recorded model answer repairs it. It runs the real Maven build. It asserts:

- the two applied edits, and the passing rebuild with artifact digests;
- the repair commit on top of the upgrade commit, as the PR head with a success status;
- the PR body and the summary report.

`BuildRepairerTest` drives the loop with a scripted model against a real git working copy. It covers:

- refused edits to build, CI and out-of-project files;
- a passing rebuild that gets committed;
- failing rebuilds whose edits are discarded;
- test changes flagged for review;
- the changed-line budget;
- a refusal.

`RepairPolicyTest` covers which paths may be read and edited.

`CiTesterTest` covers what a workflow can hand back: wrong answers, wrong commits, nothing at all, or no end.

`IntegrationAcceptanceTest` runs the two shop services in real containers (skipped without Docker), and then again
through the starter workflow. It asserts one
ready and one draft outcome, that the tested jars have the digests of the verified builds, the commit statuses,
the failure report and email, warning-only setups, and that no containers or networks are left behind.

`RemediationAcceptanceTest` is the milestone 2 acceptance test. It uses real bare git repos, the mock GitHub over
HTTP, the local Maven runner and a mocked mail sender, so it needs `mvn` on PATH and Maven Central access, and is
skipped without `mvn`. It asserts a ready PR, a draft PR (compile failure) and a blocker (no fix exists), the commit statuses
on the exact candidate SHAs, both reports, two sent emails without log content, and that a second run updates
the same PRs. Unit tests cover the text-preserving POM editor (property, managed and transitive pins) and Maven log
analysis.

`GitHubAppAcceptanceTest` covers the GitHub App connection over real HTTP against the mock. It installs on
selected repositories, which triggers a signed webhook, a sync and an automatic inventory (Maven resolved,
non-Maven unsupported). It also checks:

- tokens limited to one repository;
- a push webhook leading to a new snapshot;
- a missed push and a missed selection change, reconciled by "Sync now";
- a bad signature (401) and a duplicate delivery;
- GitHub sign-in for an allowed and a refused login;
- a PR opened with the installation token;
- deselecting and uninstalling.

`GitHubAppAuthTest` checks GitHub's PKCS#1 key format, the RS256 app JWT, and the webhook signature against
GitHub's documented example.

`DetectionAcceptanceTest` is the milestone 1 acceptance test, run against real PostgreSQL with the OSV client
talking HTTP to the mock. It covers: same commit, new advisory → one new finding with path and link;
idempotent re-upload; OSV outage → scan INCOMPLETE and previous findings preserved; dependency change →
resolved plus `INTRODUCED_BY_CHANGE` findings. Unit tests cover the Maven tree parser and OSV range evaluation
(Maven version ordering).

## Configure live integrations

### OSV (live)

PatchProof uses `https://api.osv.dev` (no key needed). Override with `PATCHPROOF_OSV_URL`.

### Database

`PATCHPROOF_DB_URL`, `PATCHPROOF_DB_USER`, `PATCHPROOF_DB_PASSWORD` (default: the compose database).
Flyway migrates on start.

### Operators

With the GitHub App's OAuth client configured (see below), operators use **Sign in with GitHub**. A GitHub user
is let in when their login is listed, or, if `allow-installation-members` is true, when they can access at least
one repository the app is installed on. Everyone else is refused.

```yaml
patchproof:
  security:
    github-logins: [alice, bob]          # case-insensitive
    allow-installation-members: false
```

Password operators can be configured too, as a break-glass account or in place of GitHub sign-in. The login page
shows whichever methods are configured:

```yaml
patchproof:
  security:
    operators:
      - username: alice
        password: "{bcrypt}$2y$10$..."   # htpasswd -bnBC 10 "" 'secret' | tr -d ':\n'
```

The dashboard uses a session cookie with SPA-style CSRF (`XSRF-TOKEN` cookie → `X-XSRF-TOKEN` header).

### GitHub App: one-click setup (recommended)

PatchProof creates its own GitHub App through GitHub's
[manifest flow](https://docs.github.com/en/apps/sharing-github-apps/registering-a-github-app-from-a-manifest).
There are no forms to fill in on GitHub and no key file to download.

1. Set `patchproof.public-url` to the address you open PatchProof at, and start it with no app configured.
   The log prints a **setup code**, which changes on every restart:

   ```
   PatchProof is not connected to GitHub yet. Open https://patchproof.example.com/setup and enter the setup code
       3f9c…
   ```

2. Open `/setup` (the sign-in page links to it). Enter the code, pick an app name (unique on GitHub), and choose
   your personal account or an organization you administer. Tick **webhooks** only if GitHub can reach
   `public-url`. On `localhost`, leave it off: PatchProof then checks GitHub every `sync-interval`.
3. Click **Create the app on GitHub**, then **Create GitHub App** on GitHub. GitHub sends you back, and PatchProof
   exchanges the one-hour code for the app's ID, private key, OAuth client and webhook secret. They are stored in
   `<data-dir>/github-app/` as `app.json` and `private-key.pem`, readable by the owner only. `data-dir` defaults
   to `~/.patchproof` (`PATCHPROOF_DATA_DIR`; in Docker, mount a volume). They take effect at once, with no
   restart.
4. **Sign in with GitHub.** The personal account that owns the app is an operator. So is the first GitHub
   account that signs in from the browser that ran the setup, which is how an organization's admin gets in.
   Anyone else needs `patchproof.security.github-logins`.
5. **Choose repositories on GitHub.** GitHub brings you back to the GitHub page, and PatchProof syncs the
   selected repositories straight away.

To show the PatchProof logo on GitHub instead of a generated picture, use the last step of the setup page: download
the logo and upload it under *Display information* in the app's GitHub settings. GitHub has no API for it.

The app is private, with the four permissions listed below. The setup works only while no app is configured.
To start over, delete `<data-dir>/github-app/` and the app in GitHub's settings. An app in the configuration
file (below) always takes precedence. To turn webhooks on later, enable the webhook in the app's GitHub settings
and set the same secret in `patchproof.github.app.webhook-secret`, which overrides the stored one.

### GitHub App: manual setup (alternative)

1. **Create the app.** In GitHub, go to *Settings → Developer settings → GitHub Apps → New GitHub App*. For an
   organization, use *Organization settings → Developer settings*.
   - **Homepage URL**: your PatchProof URL.
   - **Callback URL**: `https://<patchproof>/login/oauth2/code/github`, for Sign in with GitHub. Leave
     "Request user authorization during installation" off.
   - **Setup URL** (optional): `https://<patchproof>/github`, with "Redirect on update" ticked, so that installing
     brings people back to the GitHub page.
   - **Webhook**: active. Set the URL to `https://<patchproof>/api/github/webhook` and use a long random secret
     (`openssl rand -hex 32`).
   - **Repository permissions**: *Contents* read and write (clone, push the candidate branch), *Pull requests*
     read and write, *Commit statuses* read and write, *Metadata* read. For integration tests in your CI, also
     *Actions* read and write. No organization or account permissions.
   - **Subscribe to events**: *Push* and *Repository*. Installation events are always sent.
   - **Where can this app be installed**: *Only on this account*, unless several accounts will use it.
2. **Credentials.** On the app's page:
   - Note the **App ID**, **Client ID** and app **slug** (the last part of its URL).
   - Generate a **client secret**.
   - Generate a **private key** (`.pem`). Store the key as a secret file, not in the repository.
3. **Configure PatchProof:**

```yaml
patchproof:
  public-url: https://patchproof.example.com     # links in PRs, reports and email; the OAuth success redirect
  github:
    # api-url / web-url default to api.github.com / github.com (set them for GitHub Enterprise Server)
    app:
      id: ${PATCHPROOF_GITHUB_APP_ID}
      slug: ${PATCHPROOF_GITHUB_APP_SLUG}
      private-key-path: ${PATCHPROOF_GITHUB_APP_KEY_FILE}   # or private-key: (PEM text; PKCS#1 or PKCS#8)
      webhook-secret: ${PATCHPROOF_GITHUB_WEBHOOK_SECRET}
      client-id: ${PATCHPROOF_GITHUB_CLIENT_ID}             # client-id + client-secret enable Sign in with GitHub
      client-secret: ${PATCHPROOF_GITHUB_CLIENT_SECRET}
      sync-interval: 15m       # reconciliation with GitHub; also runs on start
      refresh-inventory: true  # PatchProof resolves the Maven tree itself on default-branch pushes
  security:
    github-logins: [your-github-login]
```

4. **Install** the app from PatchProof's GitHub page (**Install the app**). Choose *Only select repositories* and
   pick the repositories to watch. PatchProof syncs them within seconds.

How PatchProof uses it:

- **Tokens.** It signs a short-lived JWT (RS256, 9 minutes) with the private key, then exchanges it for an
  installation token limited to one repository and to the four permissions above. Tokens are cached until five
  minutes before their one-hour expiry. Nothing long-lived goes to git or to the build sandbox.
- **Webhooks.** Every delivery's `X-Hub-Signature-256` is checked in constant time, and each
  `X-GitHub-Delivery` is accepted once. Deliveries only queue durable jobs:
  - installation and repository events trigger a sync;
  - a push to the default branch triggers an inventory refresh at the exact commit.
- **Sync.** It runs on start, every `sync-interval`, on webhooks and on **Sync now**, and reconciles missed
  events:
  - it adds newly selected repositories and disables ones that were removed (history is kept);
  - it marks uninstalled installations;
  - it queues a refresh when a default branch moved without a push webhook.
- **Inventory.** It clones at the commit and resolves the dependencies (see [Ecosystems](#ecosystems)). Its
  projects are found automatically (see [Several projects](#several-projects-in-one-repository)). A repository with no supported project is marked so, with what is missing.
  **Check again** (`POST /api/repositories/{id}/inventory`) takes the inventory again at the current head, also for repositories added by hand. CI uploads (below) keep working and remain an option for builds that need
  private registries.
- **Local development.** GitHub cannot reach `localhost`. Use a tunnel (for example `cloudflared tunnel --url
  http://localhost:8085`) and set the webhook URL to the tunnel. Missed deliveries are reconciled anyway, by the
  periodic sync.

### GitHub token (alternative)

Repositories added by hand (not through the app) use one configured token with *Contents: write*,
*Pull requests: write* and *Commit statuses: write* (plus *Actions: write* for integration tests in your CI), for example a fine-grained PAT:

```yaml
patchproof:
  github:
    token: ${PATCHPROOF_GITHUB_TOKEN}
```

Clone URLs default to `https://github.com/<owner>/<name>.git`. Set a per-repository clone URL and build command
when registering, or with `PUT /api/repositories/{id}/settings`. The token is passed to git per command as an
HTTP header and never written to the working copy. `file://` clone URLs work only with
`patchproof.github.allow-file-clone-urls=true` (tests).

### Builds

```yaml
patchproof:
  runner:
    mode: docker                     # or local (trusted code only)
    image: maven:3.9-eclipse-temurin-21
    npm-image: node:22-bookworm-slim
    python-image: ghcr.io/astral-sh/uv:python3.13-bookworm-slim   # must contain uv
    cpus: "2"
    memory: 3g
  remediation:
    default-build-command: mvn -B -ntp verify
    build-timeout: 20m
```

Repository code runs in a throwaway container. It sees only the working copy and a download cache volume, gets no
credentials or host environment, and is limited in CPU, memory and processes. Clone and push happen outside the
container.

### Ecosystems

| | Found by | Version changes | Default build |
|---|---|---|---|
| Maven | `pom.xml` | the declared version, its property, or a managed pin | `mvn -B -ntp verify` |
| npm | `package.json` with `package-lock.json` (npm 7 or newer), workspaces included | `package.json`; for transitive packages the lockfile alone, or an `overrides` entry for the package that insists on the old version | `npm ci`, then the `build` and `test` scripts |
| Python, uv | `uv.lock` | `pyproject.toml` and `uv.lock` | `uv sync`, then pytest (or unittest) |
| Python, Poetry | `poetry.lock` | `pyproject.toml` and `poetry.lock` | `poetry install`, then pytest (or unittest) |
| Python, requirements | `requirements*.txt`, `requirements/*.txt` | the requirement line, a new pin for a transitive package, or the file compiled from its `.in` | install into a new `.venv`, then pytest (or unittest) |

- **Your own build command** runs after the installation step for npm and Python, so `npm run test:ci`
  or `pytest tests/unit` need no install of their own. There is no shell, so no quotes or `&&`.
- **No tests?** The PR then says that only the installation and build were checked.
- **Upgrades the package manager refuses** become a blocker with its reason. The other upgrades still go ahead.
- **Unpinned requirements** are resolved to what a fresh installation gets today, and the repository list says so.
- **Python version.** uv follows `.python-version` and `requires-python`, and downloads that version if needed.
- **Not supported yet:** Yarn, pnpm, Bun, Pipenv, private registries, hash-pinned requirements without their `.in`
  file. Integration test containers only start Java services; use "Your CI" for others.

### Several projects in one repository

PatchProof finds every project in the top three folder levels, for example `backend/` (Maven) and `frontend/` (npm).

- **One pull request.** Each project is patched, checked and built in its own folder. The pull request holds all
  upgrades and is ready only when every changed project passes; otherwise it says which one failed.
- **Choosing.** On **Repositories**, the projects link switches each project on or off and sets its build command. A
  build command on the repository itself applies to the first project only.
- **Off by default:** folders that look like samples or tests (`examples/`, `demo/`, `fixtures/`, `test/`, ...), unless
  there is nothing else, and anything beyond 20 projects.
- **Folders inside a project** belong to it (Maven modules, npm workspaces), unless they have their own
  `package-lock.json`, `uv.lock` or `poetry.lock`.
- **A project that cannot be read**, for example because of a broken lockfile, keeps its last known dependencies and
  findings. The others carry on.
- **AI repair** helps when the build of one project breaks, not when several do.
- **Only one folder?** `PUT /api/repositories/{id}/settings` with `{"projectDir":"services/api"}` covers just that one
  (`""` = the root, `null` = find them all). It also reaches folders deeper than three levels.

### AI repair

When an upgrade breaks compilation or tests, PatchProof can ask a model for a small compatibility fix:

- **What it may change.** It edits source code only, through exact text replacement.
- **Who checks it.** PatchProof enforces the rules and reruns the original build itself.
- **When it runs.** It is off unless a model is set up *and* a repository opts in, with the **AI repair**
  switch on the Repositories page or `PUT /api/repositories/{id}/ai-repair {"enabled": true}`.

Set it up on the **AI repair** page: choose Claude or an OpenAI-compatible server, the model, the key and the limits,
and press **Test connection**. The settings take effect at once, without a restart. They are stored in
`<data-dir>/repair.json`, readable by the owner only, like the GitHub App's keys. The key is never shown again, and it
is removed when you switch to another provider or server, so it only ever goes to the one it was entered for.

The settings below, in the configuration file, do the same and take precedence: the page then shows them read-only.

```yaml
patchproof:
  repair:
    provider: anthropic          # none (default), anthropic or openai
    model: claude-opus-5-5       # the default for anthropic; required for openai
    effort: high                 # anthropic only: low, medium, high, xhigh, max
    api-key: ${ANTHROPIC_API_KEY:}   # empty: the SDK reads ANTHROPIC_API_KEY or an `ant auth login` profile
    base-url:                    # openai only; default https://api.openai.com/v1
    max-attempts: 3
    time-limit: 15m              # for the whole repair, rebuilds included
    max-turns: 12                # model turns per attempt
    max-changed-lines: 60
```

Providers:

- **`anthropic`: Claude**, through the official Java SDK. Sign in with `ant auth login`, or set
  `ANTHROPIC_API_KEY`, on the machine that runs PatchProof.
- **`openai`: any server that speaks the OpenAI Chat Completions API with tool calling.** That covers OpenAI,
  gateways such as OpenRouter, Groq or Together, Gemini's OpenAI-compatible endpoint, and local servers such as
  Ollama, LM Studio or vLLM. Set the model and, for anything but OpenAI, the base URL:

  | Server | `PATCHPROOF_REPAIR_BASE_URL` | Key |
  |---|---|---|
  | OpenAI | (leave unset) | `PATCHPROOF_REPAIR_API_KEY`, or `OPENAI_API_KEY` |
  | OpenRouter | `https://openrouter.ai/api/v1` | `PATCHPROOF_REPAIR_API_KEY` |
  | Gemini | `https://generativelanguage.googleapis.com/v1beta/openai` | `PATCHPROOF_REPAIR_API_KEY` |
  | Ollama (local) | `http://localhost:11434/v1` | none |

  `OPENAI_API_KEY` is only ever sent to `api.openai.com`, never to another base URL. The model must support tool
  (function) calling; small local models often call tools badly. Their bad edits fail the rebuild and are
  discarded, so this is safe, but they fix less.

With Docker Compose, put the settings in `deploy/.env` (for example `PATCHPROOF_REPAIR_PROVIDER=openai`,
`PATCHPROOF_REPAIR_MODEL=...`, `PATCHPROOF_REPAIR_API_KEY=...`). A server on the host machine is
`http://host.docker.internal:11434/v1` from inside the container. Each repair attempt is a paid API call unless
the model runs locally.

Guardrails:

- **Files.** It may edit only `src/**` source code and resources.
  - Build files (`pom.xml`, wrappers), CI and deployment files are refused.
  - Test code, security-related code and application configuration may change, but the PR then stays a draft
    until someone reviews it.
  - Paths outside the project folder, `.git/` and files that may hold credentials cannot even be read.
- **Limits.** Edits must be exact and unique, at most 4,000 characters each, within the changed-line budget.
  Attempts, turns and total time are capped.
- **Untrusted input.** Build logs, source files and advisory text go to the model as delimited data, with an
  instruction never to follow instructions found in them. Whatever they make it ask for still has to pass the
  rules and the rebuild.
- **No credentials.** The model never sees tokens or secrets, and cannot run commands or reach the network.
- **What you can see.** The run page shows each attempt: the model's explanation, every edit (applied, refused or
  failed) and the rebuild. **Conversation** opens the attempt step by step: what the model wrote, each file it read
  (only how many lines, not the content) and each edit with its old and new text. The conversation stays in the
  dashboard; pull requests, reports and emails only get the summary.
- **Outcome.**
  - If the rebuild passes, the repair becomes its own commit, and the PR and commit status point at it.
  - If it still fails, every repair edit is discarded, the PR keeps only the upgrade as a draft, and the failure
    report lists the attempts.
- **Refusals.** Requests use the API's server-side refusal fallback (beta), so a declined request is answered by
  a fallback model.

### Integration tests

Set these up on the **Integration tests** page. No configuration file is needed. Each test setup runs in one of two
places, with the same handshakes and the same results:

- **Containers**: PatchProof starts the services itself. Needs only Docker on the machine that runs PatchProof.
- **Your CI**: PatchProof starts a GitHub Actions workflow of yours, which builds or deploys the services.

A test setup has:

- **Services**: your repositories, each with a name, port, optional health check path and environment variables.
  They reach each other by name, such as `http://pricing:8080`. Each must build a jar that `java -jar` can start.
- **Supporting containers** (optional): ready-made images, such as `postgres:17-alpine`.
- **Handshakes**: an HTTP request to one service, the status you expect, and fields you expect in the answer.
- **Your own test command** (optional): a Maven command in one of the repositories. It runs after the handshakes
  pass, with each service's address in a variable such as `ORDERS_URL`.
- **When a test fails**: block the pull request (draft, failed commit status) or only warn.

**Test now** runs the current versions together, which is the way to check a new setup. After that, every upgrade
of a repository in the setup is tested once its own build has passed. The upgraded service runs the exact jar of
that build; the others run the current commit of their default branch, built once and reused.

| Result | Meaning |
|---|---|
| Passed | Every handshake, and the test command if there is one, passed |
| Failed | An answer was wrong, the test command failed, or the upgraded service did not start. The same test then runs without the upgrade, to tell whether the upgrade is the cause |
| Could not run | Docker is missing, another service does not build or start, or the workflow could not be started, was cancelled, took too long or gave no results |
| Not run | The upgrade did not pass its own build first |

- **Isolation.** Each test has its own private network without internet access (a checkbox allows it). No ports
  are published, and everything is removed afterwards. The optional test command does get internet access, so
  that Maven can download its dependencies.
- **Secrets.** Environment variables and headers are stored as plain text and every operator can read them. Use
  throwaway values.
- **What leaves PatchProof.** PRs, reports and emails name the handshakes, their results and the tested digests.
  Response bodies and container output stay in the dashboard.
- **Not supported yet.** Kafka and gRPC handshakes (use the test command or a step in your workflow), and
  testing several upgraded services together: each upgrade is tested against the current version of the others.

#### In your own CI

1. **Permission.** Give the PatchProof GitHub App the repository permission **Actions: read and write**, and accept
   the change on the installation. Apps made with the one-click setup from now on have it already. PatchProof uses a
   separate token for it, limited to the repository with the workflow.
2. **Workflow.** On the setup form, choose **Your CI** and download the two files. Save
   `patchproof-integration.yml` in `.github/workflows/` and `patchproof.py` in `.github/`, on the default branch of
   any connected repository. Change the steps marked "yours" to build and start, or deploy, your services.
3. **Private repositories.** The workflow's own token only reads its own repository. To check out other private
   services, add a read-only token as the secret `PATCHPROOF_CHECKOUT_TOKEN`.

What happens for each upgrade, after its own build passes:

- PatchProof pushes the upgrade branch, sets the commit status to pending, and starts the workflow with the exact
  commit of every service and the handshakes.
- The workflow checks those commits out, starts the services, sends the handshakes and uploads the raw answers as the
  artifact `patchproof-results`, kept for 3 days. Anyone who can read the repository can download it.
- PatchProof compares the answers with what you expect. A green workflow with a wrong answer still fails, and so does
  a workflow that fails for another reason, such as your own end-to-end tests in an extra step.
- If the workflow reports a different commit than the one requested, the result does not count.

The workflow builds the services itself, so it tests the exact commit but not the same file PatchProof built. The
SHA-256 in the PR is the one the workflow reports. The upgraded code runs with whatever secrets you give the workflow.

PatchProof runs one job at a time, so a shared test environment is never used by two tests. It also means that other
work waits while a workflow runs; "Minutes the workflow may take" limits that.

Limits are under `patchproof.integration`: `cpus` (1) and `memory` (512m) per service, `request-timeout` (30s),
`suite-timeout` (15m), `pull-timeout` (10m), `ci-poll-interval` (10s), and `image`, the Java image that runs the services (default: the
build image).

### Email

```yaml
spring:
  mail: { host: smtp.example.com, port: 587, username: ..., password: ... }
patchproof:
  notifications:
    recipients: [secops@example.com]
    from: "PatchProof <patchproof@example.com>"
```

Delivery goes through the `email_outbox` table: one row per run and recipient, retried with backoff, with status
and last error shown in the dashboard. Detection-only runs send nothing.

### Reporting commits from CI (any ecosystem)

Repositories added by hand have no webhook. Let their CI announce each default-branch commit, and PatchProof takes
the inventory itself:

```bash
curl -fsS -X POST "$PATCHPROOF_URL/api/ingest/commit" -H "Authorization: Bearer $PATCHPROOF_INGEST_TOKEN" \
  -H "Content-Type: application/json" -d "{\"repository\":\"owner/name\",\"commitSha\":\"$GITHUB_SHA\"}"
```

### CI inventory upload (Maven)

1. Register the repository in the dashboard (**Add repository**) and copy the ingest token (shown once).
2. Store it as the repo secret `PATCHPROOF_INGEST_TOKEN` and set the variable `PATCHPROOF_URL`.
3. Commit `ci/upload-maven-tree.sh` as `.patchproof/upload-maven-tree.sh` and
   `ci/github-actions-patchproof.yml` as `.github/workflows/patchproof.yml`.

Every default-branch push uploads the resolved tree of all modules (needs maven-dependency-plugin 3.7.0+, which
the script invokes explicitly). Uploads for other refs are stored but do not replace the current inventory.

The upload covers the Maven project only. PatchProof reads the repository's other projects itself. With several Maven
projects, upload each one and set `PATCHPROOF_PROJECT_DIR` to its folder.

## API

| Method | Path | Auth |
|---|---|---|
| POST | `/api/ingest/maven-tree`, `/api/ingest/commit` | `Bearer <ingest token>` |
| GET/POST | `/api/repositories` (`cloneUrl`, `buildCommand` optional), `PUT /api/repositories/{id}/settings`, `PUT /api/repositories/{id}/projects` (`{"projects":[{"dir":"frontend","ecosystem":"npm","enabled":true}]}`), `POST /api/repositories/{id}/ingest-token` | operator |
| GET | `/api/findings?repositoryId=&status=OPEN\|RESOLVED`, `/api/findings/{id}` | operator |
| GET/POST | `/api/scans` (`{"repositoryIds":[…],"remediate":true}`), `GET /api/scans/{id}` | operator |
| GET | `/api/scans/{id}/attempts`, `/api/scans/{id}/reports/{summary\|failures}`, `/api/attempts/{id}/log` | operator |
| POST | `/api/attempts/{id}/retry` (failed or skipped attempts) | operator |
| GET/PUT | `/api/repair` (provider and limits), `PUT /api/repositories/{id}/ai-repair` (`{"enabled": true}`) | operator |
| GET/POST | `/api/integration/setups`, `PUT/DELETE /api/integration/setups/{id}`, `PUT …/{id}/enabled`, `POST …/{id}/run` (test now), `GET …/{id}/runs`, `GET /api/integration/runs/{id}/log`, `GET /api/integration/status` | operator |
| GET/POST | `/api/triggers`, `GET/PUT/DELETE /api/triggers/{id}`, `POST /api/triggers/{id}/run`; `GET /api/scans?triggerId=` | operator |
| GET/POST | `/api/github/status`, `POST /api/github/sync`, `POST /api/repositories/{id}/inventory` | operator |
| POST | `/api/github/webhook` | HMAC signature (`X-Hub-Signature-256`) |
| GET/POST | `/api/github/setup`, `POST /api/github/setup/manifest` (one-click setup, only while no app is configured) | setup code from the log, or operator |
| GET | `/api/github/setup/callback` (GitHub's redirect after creating the app) | state bound to the setup's session |
| GET | `/oauth2/authorization/github` (Sign in with GitHub), `/login/oauth2/code/github` (callback) | — |
| POST/GET | `/api/auth/login`, `/api/auth/logout`, `/api/auth/me`, `/api/auth/csrf`, `/api/auth/providers` | — |

## Roadmap

- [x] **M1 Detection**: Maven tree import, snapshots at exact commits, deduplicated OSV batch lookups with
      pagination, advisory/alias storage, finding classification, incomplete-scan safety, durable jobs, dashboard.
- [x] **M2 Manual remediation (local)**: fixed-version selection with registry check, text-preserving POM
      edits (literal, property, inherited-property override, managed pin for transitive dependencies),
      re-resolve + OSV re-check, containerised build with failing-stage extraction and artifact digests, ready or
      draft PR with commit status on the candidate SHA, blockers, run and failure reports, email outbox, retry,
      dashboard.
- [x] **GitHub App**: app JWT and repository-scoped installation tokens, signed webhooks with delivery dedupe,
      installation and repository sync with reconciliation, automatic sandboxed inventory on default-branch
      pushes, Sign in with GitHub, dashboard GitHub page.
- [x] **Live GitHub run** against a real repository and app (Maven project in a subfolder, verified PR).
- [ ] **Self-hosting track** (alongside the milestones):
  - [x] one-click GitHub App setup (manifest flow, setup code, owner-only credential storage, claim on first sign-in);
  - [x] production Docker Compose: one image (dashboard bundled), PostgreSQL, data and work volumes, builds in
        sibling containers that mount only their working copy (`docs/self-hosting.md`);
  - [x] license (Apache-2.0), quickstart, contributing guide and security policy;
- [x] **M3 Scheduled & continuous**:
      - scheduled triggers (cron and timezone) and continuous triggers (advisory polling, plus a check when a
        repository's inventory changes);
      - both run the shared workflow, with repository groups, remediation and per-trigger recipients;
      - continuous checks stay quiet without new work, and remediate only repositories with new work;
      - durable, non-overlapping firing with catch-up after downtime;
      - deduplication across triggers, and findings preserved through OSV outages;
      - an Automation page in the dashboard.
- [ ] **M4 AI repair loop & cross-service integration tests**:
  - [x] bounded AI repair:
    - opt-in per repository;
    - Claude through the Java SDK, any OpenAI-compatible server (OpenAI, gateways, local models), or recorded
      answers;
    - two tools, a file policy, and limits on attempts, turns, time and changed lines;
    - PatchProof reruns the build;
    - the repair is a separate commit, or is discarded on failure;
    - review required for test, security and configuration changes;
    - shown in PRs, reports and the dashboard.
  - [x] cross-service integration tests in containers:
    - test setups with services, supporting containers, HTTP handshakes and an optional test command;
    - the exact upgraded jar (by SHA-256) next to pinned current versions;
    - a failed test is repeated without the upgrade;
    - required or warning-only, shown in PRs, commit statuses, reports, email and the dashboard.
  - [x] the same tests through the team's own GitHub Actions workflow:
    - exact commits and handshakes as inputs, answers judged by PatchProof, follows and cancels the exact run;
    - starter workflow and helper script to download;
  - [ ] Kafka and gRPC handshakes, and several upgraded services tested together.
- [x] **M5 npm and Python adapters**:
  - [x] npm lockfiles and workspaces; uv, Poetry and requirements files; semver and PEP 440 ordering;
  - [x] runs over mixed repositories with partial failures;
  - [x] resume after a restart: short leases renewed while work runs, leftover build containers stopped;
  - [x] several projects in one repository, in one pull request;
  - [ ] Yarn and pnpm, private registries.

Still open: parent/BOM bumps (instead of managed pins) and
release-note evidence are not implemented; build-SBOM association is deferred.

## License

Copyright 2026 Mike Lamprakis and the PatchProof contributors. Licensed under the
[Apache License, Version 2.0](LICENSE). See [NOTICE](NOTICE) for the OSV records the tests use.
