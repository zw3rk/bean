---
type: Report
title: CUT-05B Complete Owner Root Overlays
date: 2026-07-27
---

# CUT-05B complete owner root overlays

## Landing state

- Integration parent: `02e6c91d7a2a9365c0c9b6bddf257fdd0fae0d69`.
- Branch: `split/cut05b-owner-roots-cbc1b6fcd`.
- The reviewed package was backed up, rebased onto the integration parent, and reconciled with
  CUT-05A and PKG-06B. Merge, materialization, publication, remote creation, and deployment were
  not performed.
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
readiness marker plus `READY_OWNER_SPECIFIC_NOTICE_ASSEMBLY`; a regression to the former
`BLOCKED_OWNER_SPECIFIC_NOTICE_ASSEMBLY` marker, or another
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
  Owner-specific NOTICE assembly is now `READY_OWNER_SPECIFIC_NOTICE_ASSEMBLY`: the owner
  granted the wording on 2026-07-27 and each root template carries its own `NOTICE`. The
  zw3rk overlay NOTICE is byte-identical to the repository-root `NOTICE`; the Bitgongjakso and
  Kalxas overlays reproduce the upstream zw3rk pte. ltd. attribution in full, as
  Apache-2.0 section 4(d) requires of a derivative distribution.

No project build file was changed. Cross-owner `project(...)` relationships have not been converted
to immutable coordinates, and no coordinate, artifact URI, publication repository, release SHA, or
cut SHA was invented. The compatibility aggregate targets named by the older Bitgong root contract
remain present only as a single fail-closed block; the new checker rejects any actionable
publish/deploy/live target or command.

## Placement reconciliation

The rebase onto the landed CUT-05A and PKG-06B work extends placement as follows:

- every one of the 14 `config/architecture/zw3rk-root-template/**` paths becomes an zw3rk
  `owner-root-template` placement at its relative root destination;
- every one of the 14 `config/architecture/kalxas-root-template/**` paths becomes a Kalxas
  `owner-root-template` placement at its relative root destination;
- `scripts/check-owner-root-templates.sh`,
  `scripts/test/owner-root-templates-test.sh`, and this report remain split-coordinator-only;
- the existing 14 Bitgongjakso template rows remain owner-root-template placements;
- shared legal-file and module-layer placements retain their existing semantics; the NOTICE row
  is `owner-specific-notice-granted`/`READY` and must stay owner-generated — it may not be
  demoted to a byte-exact shared copy.

The reconciled ledger is exact:

- base shared set: 164 paths,
  SHA-256 `620bfa395db7d367efabe3309007244257d639ed95cb1027c78929691e476f39`;
- expanded shared set: 167 paths,
  SHA-256 `b22c9018d8cbce55130a79e207fe5398a2d647bf72ab91f73a9ab1ce2ec35ef7`;
- placement catalog: 167 rows,
  SHA-256 `b4fb0ce0125e6ab7beb1ce2956541167cc32bc75aad6b96ae69110febdf91fa6`.

The earlier durable coordinator archive placement was removed on 2026-07-30. Local materialization
uses absent outputs and deletion plus exact rerun, so CUT-05 no longer waits on an external archive
authority. Coordinate/source closure remains a normal pre-cut gate.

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

Negative fixtures include a downstream NOTICE that drops the upstream zw3rk pte. ltd.
attribution, a downstream NOTICE missing its owner attribution, an absent overlay NOTICE, an zw3rk
overlay NOTICE that diverges from the repository root, a bare upstream copy used as a downstream
NOTICE, a legal-marker regression to the blocked form, readiness promotion in policy prose,
alternate legal-authorization
language, wrong owner and legal markers, `pull_request_target`, `actions: write`, an unpinned
action, an extra command, plain-scalar continuation, quoted `run` and permission keys, a flow-map
step, a fully quoted attacker reusable workflow with `secrets: inherit`, and direct secret
interpolation.

## Next safe move

Independently review the rebased reconciliation, then fast-forward it into `master`. Only a later
package with accepted immutable coordinates may change downstream readiness.
