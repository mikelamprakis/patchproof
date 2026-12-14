# Security policy

PatchProof holds a GitHub App's private key, runs untrusted repository code and opens pull requests, so security
reports matter a lot to us.

## Report a vulnerability

Please **do not open a public issue**. Report it privately through GitHub:
**Security → Report a vulnerability** on this repository
(https://github.com/mikelamprakis/patchproof/security/advisories/new).

Include what an attacker can do, the steps or a proof of concept, and the affected commit or version. We aim to
acknowledge a report within 7 days and will keep you informed while we fix it. We credit reporters in the
advisory unless you prefer otherwise.

## Supported versions

PatchProof has no releases yet. Fixes go to the `main` branch; update by pulling it and rebuilding
(`docker compose -f deploy/compose.yaml up -d --build`).

## In scope

- Escaping the build sandbox: repository code reaching PatchProof's credentials, database, other working copies
  or the host.
- Leaking secrets (the GitHub App key, client and webhook secrets, installation tokens, database or mail
  passwords) into logs, emails, reports, pull requests or the dashboard.
- Bypassing operator sign-in, the setup code, the one-time operator claim, CSRF protection or webhook signature
  checks.
- Using a GitHub installation token beyond the repository it was issued for.
- Content from advisories, logs or repositories that makes PatchProof take actions it should not.

## How you should run it

These are documented trade-offs, not vulnerabilities, but please follow them:

- PatchProof mounts the Docker socket to start build containers, so it controls the host's Docker. Run it on a
  machine or VM dedicated to it.
- Keep the dashboard reachable only by operators: bind it to localhost or put it behind a TLS reverse proxy.
- Keep `deploy/.env` and the `patchproof-data` volume private, and back them up.

See [docs/self-hosting.md](docs/self-hosting.md).
