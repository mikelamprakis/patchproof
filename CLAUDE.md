# Dependency vulnerability remediation app

Build a GitHub-integrated application for selected repositories. Detect known dependency vulnerabilities, prepare upgrade PRs, verify their builds and optional cross-service tests, and send operators a report by email.

## Architecture

Use Java 21, Spring Boot, PostgreSQL with Flyway, and a React dashboard. Start with a modular monolith and durable database-backed jobs. Follow existing project conventions if the repo already has a stack. Deliver a Maven-first MVP, then add npm and Python through ecosystem-specific adapters. Provide a local demo with recorded advisory fixtures, sample repositories, and local email capture.

## Workflow

1. **Connect and inventory.** Use a GitHub App scoped to selected repos. Authenticate operators, verify webhooks, and use short-lived installation credentials. Snapshot the default branch at an exact commit. Import Maven's resolved multi-module dependency tree from CI, retaining direct and transitive dependencies, package coordinates, versions, scopes, and paths. Refresh on default-branch pushes and reconcile missed events. Later support JS lockfiles and Python resolved environment or lockfile data. Optionally associate a build SBOM with its artifact digest.
2. **Detect.** Query OSV's batch API by ecosystem, package and exact version. Deduplicate lookups across repos and map results back to each snapshot. Handle pagination and fetch full advisories for new or changed records. Preserve advisory IDs, CVE/GHSA aliases, affected ranges, fixed versions, publication dates, and source links. Distinguish onboarding findings, new advisory matches against unchanged snapshots, findings introduced by dependency changes, and advisory updates that announce a fix. Persist first-seen dates and keep previous findings on incomplete scans.
3. **Patch and verify.** Pin the base commit. Pick a published fixed version for the applicable package and release branch. Check the registry. For a transitive dependency, identify the right direct dependency, starter, parent, or BOM to change. Apply the candidate patch on an isolated branch. Resolve again and verify that the targeted match is gone. Check for newly introduced findings. Record a blocker when no usable release exists. Use maintainer advisories and release notes when structured data is incomplete. Cite the upstream evidence in the report.
4. **Build and repair.** Run the normal repository build and required tests. Capture the patch SHA, artifact digest, failing stage, and logs. Optionally allow a bounded AI repair loop for small compatibility edits, such as changed imports or methods. Give it the relevant build errors, diff, and release notes. Restrict time, attempts, writable files, and credentials. Require review for changes to tests, security controls, CI, or deployment config. Treat logs and external content as untrusted input. Rerun the original checks after edits and report unresolved errors.
5. **Optionally deploy and test.** Let the operator select a configured test environment and supply an integration suite or workflow reference. Deploy exact candidate artifacts alongside pinned baseline builds. Test coordinated candidates together when several services need to change. Run smoke, standalone functionality, contract, and end-to-end checks as configured, including cross-service REST, gRPC, or Kafka interactions. Existing CI/CD owns test-environment credentials. Isolate environments or serialize shared deployments, wait for readiness, and clean up or restore the baseline. Record tested digests, suite version, failures, and log links. Show passed, failed, blocked, or not run.
6. **Publish PRs.** Open one PR per repo with a candidate patch. Use ready-for-review when configured checks pass, or draft when unresolved failures remain. Report blockers without a PR when no candidate exists. Include CVEs and advisory scope, dependency paths, before and after versions, code changes, repair attempts, and validation evidence. Link coordinated PRs. Associate check results with the exact candidate SHA and revalidate when the tested candidate changes. Leave merge to repository review and merge policies.

## Reports and operator email

- Create one consolidated report per run with each repo, detected CVEs and other advisory IDs, affected versions and scope, remediation status, repo-specific notes, and all PR links.
- Produce a separate failure report with repository, build or regression test failure, failed stage or test, attempted repairs, and logs. Include PR publication failures or blockers in the run summary.
- Send the configured operators one summary email after reports and PR outcomes are available. Include links to both reports when applicable, ready and draft PRs, and blockers. Send the summary when failures prevent every PR. Routine continuous checks without new actionable work stay quiet.
- Keep a durable outbox and delivery status. Deduplicate by run and recipient and record retries. Keep secrets and private log contents out of email. Distinguish verified candidate remediation from a production deployment.

## Dashboard and triggers

| Mode | Trigger | Operator settings |
|---|---|---|
| Manual | Run now | Select repositories and enable optional integration validation |
| Scheduled | Recurring full run | Repository group, schedule, timezone, test options, recipients |
| Continuous | Advisory polling and inventory refresh on repository changes | Repository group, polling interval, test settings, recipients |

Use one workflow for all three modes. The dashboard needs run history, progress per repo, repository and finding views, PR and report links, and settings for triggers, environments, tests, and email. Show started and completed times, cause of each failure, exact tested builds, and email delivery status. Allow retry of failed work.

## Persistence and recovery

Persist installations, repos, dependency snapshots and paths, advisories and aliases, findings, per-repo remediation attempts, runs, artifact and check results, PR references, reports, and email outbox entries. Deduplicate findings by repository, canonical advisory, package, and version. Coordinate active patch attempts so overlapping modes avoid duplicate branches and PRs. Use durable stage transitions, job leases, bounded retries, and reconciliation before retrying ambiguous GitHub writes. A partial failure in one repo should allow independent repo work to complete.

## Milestones and acceptance criteria

1. **Detection.** Import one Maven tree and baseline it. Simulate a new OSV match against the same commit. Two scans produce one new finding with a dependency path and advisory link.
2. **Manual remediation.** Select a repo in the dashboard. Verify an upgrade, build it, open a PR, write the reports, and capture the email. Demonstrate a missing fix and a build failure.
3. **Scheduled and continuous runs.** Show detection on unchanged repos, deduplication across triggers, and preserved findings through an advisory API failure.
4. **AI repair and integration.** Use two sample Spring Boot services. Demonstrate a small compatibility repair, then a separate case where local CI passes but a cross-service test fails. The failure should leave a draft PR, block the required check when integration is required, and appear in the failure report and email. Verify the passing case against exact artifact digests.
5. **Additional ecosystems.** Add npm and Python adapters and run a mixed-repository workflow with partial failures and resume after restart.

Start by inspecting the repository and implementing milestone 1 end to end. Document how to run the demo and configure each live integration as it lands.

## References

- [OSV API](https://google.github.io/osv.dev/api/)
- [OSV batch query](https://google.github.io/osv.dev/post-v1-querybatch/)
- [GitHub dependency graph](https://docs.github.com/en/code-security/concepts/supply-chain-security/dependency-graph-data)
