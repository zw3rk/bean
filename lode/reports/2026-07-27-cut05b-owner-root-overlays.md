---
type: Report
title: CUT-05B Complete Owner Root Overlays
date: 2026-07-27
---

# CUT-05B complete owner root overlays

## Landing state

- Base: `cbc1b6fcd57af9c509ad4123747c5f3b0435a781`.
- Branch: `split/cut05b-owner-roots-cbc1b6fcd`.
- Merge, rebase of `master`, materialization, publication, remote creation, and deployment: not
  performed.
- Checker: `scripts/check-owner-root-templates.sh`.
- Fixture suite: `scripts/test/owner-root-templates-test.sh`.

## Exact project roots

The checker derives each owner set from `config/architecture/module-layers.tsv` and also pins the
closed CUT-05B inventory. Each settings overlay must include its complete set exactly once and
unconditionally:

- zw3rk (18): `bean-platform`, `benchmark`, `cbor`, `consensus`, `crypto`,
  `crypto-ffi-sodium`, `ledger-byron`, `ledger-conway`, `ledger-dijkstra`, `network-mux`,
  `network-protocols`, `node-app`, `node-diagnostics`, `node-diffusion`,
  `node-observability-api`, `plutus-uplc`, `storage`, and `testkit`.
- Bitgongjakso (8): `bean-commons`, `bean-wallet`, `node-ops-forge`, `node-ops-perf`,
  `node-ops-tools`, `relay-app`, `relay-runtime`, and `tx-fuzzer`.
- Kalxas (12): `bean-index`, `dex-pending`, `sentry-agent`, `sentry-coordinator`,
  `sentry-domain`, `sentry-enricher`, `sentry-event`, `sentry-forktracker`, `sentry-ingest`,
  `sentry-protocol`, `sentry-spool`, and `sentry-validator`.

Each owner overlay has the same exact 14-path policy/build/Nix/CI shape: read-first `AGENTS.md` and
`CLAUDE.md`, README, root settings and build policy, convention `buildSrc`, pinned Nix development
shell, manual read-only CI policy, fail-closed Make targets, and repository-local ignore policy.
The checker rejects missing or extra root paths, wrong or foreign projects, conditional inclusion,
stale two-project claims, local/composite/sibling/file dependency fallbacks, snapshots or dynamic
versions, actionable publish/deploy/live targets, and absent shared legal inputs. Every owner
README, `AGENTS.md`, `CLAUDE.md`, Makefile, and CI policy must contain exactly that owner's
readiness marker plus `BLOCKED_OWNER_SPECIFIC_NOTICE_ASSEMBLY`; explicit READY prose or another
owner's marker is rejected. The four prose/Make policy roots are also pinned to their approved
byte-content SHA-256 identities, so an unrecognized continuation, rewording, or appended authority
claim fails even when it evades semantic phrase matching.

Workflow acceptance is byte equality, not YAML-shaped regex inference. The checker embeds one
canonical workflow literal and substitutes only the exact owner readiness marker. Consequently its
only trigger is `workflow_dispatch`, permissions are exactly `contents: read`, its only job is
`policy`, its sole action is the allowlisted checkout action at the pinned 40-hex identity,
credentials are discarded, and its commands are exactly `make policy-check` plus the
authority-sentinel comparison. Any other byte sequence fails, including reusable workflow jobs,
inherited or direct secrets, scalar continuations, quoted keys, flow maps, extra commands, actions,
jobs, triggers, or write permissions.

## Honest readiness

The overlays are structural contracts, not destination repositories.

- zw3rk is `STRUCTURAL_ROOT_ONLY_NOT_MATERIALIZED`.
- Bitgongjakso and Kalxas are
  `BLOCKED_COORDINATE_CONVERSION_AND_ARTIFACT_LOCK`.
- Shared `LICENSE`, source `NOTICE`, and `config/license-header.txt` are required inputs.
  Owner-specific NOTICE assembly remains `BLOCKED_OWNER_SPECIFIC_NOTICE_ASSEMBLY`.

No project build file was changed. Cross-owner `project(...)` relationships have not been converted
to immutable coordinates, and no coordinate, artifact URI, publication repository, release SHA, or
cut SHA was invented. The compatibility aggregate targets named by the older Bitgong root contract
remain present only as a single fail-closed block; the new checker rejects any actionable
publish/deploy/live target or command.

## Placement reconciliation after rebase

This package deliberately does not edit the already-landed CUT-05A placement branch from its older
base. After rebasing onto that work, placement must be extended as follows before integration:

- every one of the 14 `config/architecture/zw3rk-root-template/**` paths becomes an zw3rk
  `owner-root-template` placement at its relative root destination;
- every one of the 14 `config/architecture/kalxas-root-template/**` paths becomes a Kalxas
  `owner-root-template` placement at its relative root destination;
- `scripts/check-owner-root-templates.sh`,
  `scripts/test/owner-root-templates-test.sh`, and this report remain split-coordinator-only;
- the existing 14 Bitgongjakso template rows remain owner-root-template placements;
- shared legal-file and module-layer placements retain their existing semantics; NOTICE must not
  be promoted while its wording authority is unresolved.

Regenerated lode indexes and every newly classified shared path must pass the placement checker
after the rebase. Exact expanded counts and hashes must be taken from that rebased tree, not guessed
here.

## Verification

- `bash scripts/check-owner-root-templates.sh`
- `bash scripts/test/owner-root-templates-test.sh`
- `bash scripts/check-three-owner-extraction-manifests.sh --require-final`
- `bash -n scripts/check-owner-root-templates.sh scripts/test/owner-root-templates-test.sh`
- `nix develop -c shellcheck scripts/check-owner-root-templates.sh
  scripts/test/owner-root-templates-test.sh`
- `make docs-check`
- `git diff --check`

No Gradle execution is appropriate: downstream builds are intentionally blocked pending exact
coordinate conversion and artifact lock.

Negative fixtures include NOTICE/readiness promotion in policy prose, alternate legal-authorization
language, wrong owner and legal markers, `pull_request_target`, `actions: write`, an unpinned
action, an extra command, plain-scalar continuation, quoted `run` and permission keys, a flow-map
step, a fully quoted attacker reusable workflow with `secrets: inherit`, and direct secret
interpolation.

## Next safe move

Rebase this package onto the integrated placement/catalog packages, add the exact placement rows
identified above, and re-run both owner-root and shared-placement fixture suites. Only a later
package with accepted immutable coordinates may change downstream readiness.
