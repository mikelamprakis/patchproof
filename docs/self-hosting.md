# Self-hosting PatchProof

PatchProof runs on one machine: the app (one container with the dashboard bundled in) and PostgreSQL. You need
Docker Engine 26 or newer with Compose v2. No Java, Maven or Node.

## Start it

```bash
git clone https://github.com/mikelamprakis/patchproof && cd patchproof
cp deploy/.env.example deploy/.env
# edit deploy/.env: set POSTGRES_PASSWORD (e.g. `openssl rand -hex 24`) and PATCHPROOF_PUBLIC_URL
docker compose -f deploy/compose.yaml up -d --build
```

The first build takes a few minutes. When `docker compose -f deploy/compose.yaml ps` shows `healthy`, get the
setup code:

```bash
docker compose -f deploy/compose.yaml logs patchproof | grep -A1 "setup code"
```

Open `PATCHPROOF_PUBLIC_URL/setup` and:

1. Enter the code and create the app. GitHub creates a private GitHub App for you, and its keys come straight back
   to PatchProof. If GitHub asks to confirm access, enter your GitHub two-factor code.
2. Sign in with GitHub. The app's owner, and the first person to sign in after the setup, become operators.
3. Install the app on the repositories PatchProof should watch.

The setup code changes on every restart and only works while no app is connected.

## Where data lives

| Volume | Holds | Back it up? |
|---|---|---|
| `patchproof-server_patchproof-db` | the database: repositories, findings, runs, reports, outbox | yes |
| `patchproof-server_patchproof-data` | the GitHub App's private key, client secret and webhook secret (owner-only files) | yes, and keep it secret |
| `patchproof-work` | working copies and build logs | no, it is rebuilt as needed |
| `patchproof-maven-cache`, `patchproof-npm-cache`, `patchproof-python-cache` | downloads shared by builds | no |

To start over with a new GitHub App, stop PatchProof, remove the `patchproof-server_patchproof-data` volume,
start it again, and delete the old app on GitHub (Settings → Developer settings → GitHub Apps).

## How builds run, and the Docker socket

Repository code is untrusted. PatchProof never runs it in its own container: every dependency resolution and
build runs in a throwaway sibling container (`maven:3.9-eclipse-temurin-21`) with CPU, memory and process
limits, no credentials and no environment. The sibling container sees only the working copy of that one
repository: its folder of the `patchproof-work` volume, mounted with `volume-subpath`.

To start those containers PatchProof mounts `/var/run/docker.sock`. Whoever controls the PatchProof container
therefore controls the host's Docker. Run it on a machine or VM dedicated to it, and do not expose port 8080
beyond the operators who need it.

## Reach it from GitHub and the web

Locally, `http://localhost:8080` is enough: GitHub accepts localhost for the app's redirect and sign-in URLs, and
PatchProof checks GitHub every 15 minutes instead of receiving webhooks.

On a server, put a reverse proxy with TLS in front (Caddy, nginx, Traefik, a Cloudflare Tunnel) and set
`PATCHPROOF_PUBLIC_URL` to its https address before running the setup: the GitHub App is created with that
address. PatchProof trusts the proxy's `X-Forwarded-*` headers. With a public address, tick
**Instant updates through webhooks** in the setup, so pushes reach PatchProof right away.

Caddy, for example:

```
patchproof.example.com {
    reverse_proxy localhost:8080
}
```

## Email

Set `PATCHPROOF_NOTIFY` (the recipients) and the `SPRING_MAIL_*` settings in `deploy/.env`, then
`docker compose -f deploy/compose.yaml up -d`. Without a mail host, PatchProof still writes every email to its
outbox, and the dashboard shows each email and its delivery status.

## AI repair (optional)

To let a model repair builds that an upgrade breaks, set a provider in `.env` and restart. For Claude:

```
PATCHPROOF_REPAIR_PROVIDER=anthropic
ANTHROPIC_API_KEY=...
```

For OpenAI, or any OpenAI-compatible server (OpenRouter, Gemini, a local Ollama…):

```
PATCHPROOF_REPAIR_PROVIDER=openai
PATCHPROOF_REPAIR_MODEL=...                        # required
PATCHPROOF_REPAIR_API_KEY=...                      # not needed for a local server
#PATCHPROOF_REPAIR_BASE_URL=http://host.docker.internal:11434/v1   # unset means OpenAI
```

Then turn on **AI repair** for each repository that should use it, on the Repositories page. The model only
proposes edits to source files; PatchProof applies them within fixed limits and reruns the build in the sandbox.
See "AI repair" in the README for the guardrails.

## Integration tests (optional)

Nothing to configure: create a test setup on the **Integration tests** page. The services run as sibling containers,
like the builds, each limited to 1 CPU and 512 MB by default. A setup with several services and a database needs that
much free memory. See "Integration tests" in the README.

## Update

```bash
git pull
docker compose -f deploy/compose.yaml up -d --build
```

Database migrations run on start. The GitHub App and its keys stay in the data volume.
