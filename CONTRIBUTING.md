# Contributing to PatchProof

Thanks for helping. Bug reports, fixes, docs and new ecosystem adapters are all welcome.

## Before you start

- **Bugs:** open an issue with what you did, what you expected and what happened. Include the PatchProof version
  (commit) and the relevant log lines, but remove tokens, keys and private repository content first.
- **Security problems:** do not open a public issue. Follow [SECURITY.md](SECURITY.md).
- **Larger changes** (a new ecosystem, a new integration, schema changes): open an issue first, so we can agree on
  the approach before you spend time on it. `CLAUDE.md` is the product brief and `docs/architecture.md` explains
  the design.

## Set up

You need Java 21, Maven, Node 22 and Docker.

```bash
docker compose up -d db mailpit                  # PostgreSQL on 5434, Mailpit on 8025
cd backend && mvn spring-boot:run -Dspring-boot.run.profiles=demo
cd frontend && npm install && npm run dev        # http://localhost:5173
```

The demo profile replays recorded OSV data and runs a mock GitHub, so nothing leaves your machine. The README
describes each demo; `demo/run-setup.sh` tries the one-click GitHub App setup on a second instance.

## Make the change

- Follow the existing style: plain Spring (records for settings, `JdbcClient` for SQL, Flyway migrations in
  `backend/src/main/resources/db/migration`), and the dashboard's existing components and CSS tokens.
- Database changes go in a **new** migration. Never edit one that has been released.
- Repository code is untrusted. Anything that resolves or builds a repository goes through `BuildRunner`, which
  runs it in a throwaway container. Never pass credentials or the environment into it.
- Treat logs, advisories and other external content as data, never as commands. Keep secrets and private log
  content out of emails, reports and pull request text.
- Add or update tests. Acceptance tests in `backend/src/test/java/dev/patchproof/` show the style: real
  PostgreSQL through Testcontainers, the mock GitHub and OSV over HTTP.

## Check it

```bash
cd backend && mvn test          # needs Docker (Testcontainers)
cd frontend && npm run build    # type-checks the dashboard
```

If the change touches the Docker image, also build it: `docker build -t patchproof:local .`

## Open the pull request

Describe what changed and why, and how you tested it. Keep one topic per pull request. By submitting a
contribution you agree that it is licensed under the Apache License 2.0, like the rest of the project
(see [LICENSE](LICENSE)).
