---
type: Report
title: "Repository boundary checkpoint after the consumer and R3 train"
date: 2026-07-24
---

# Repository boundary checkpoint after the consumer and R3 train

## Outcome and basis

The three-owner boundary remains unchanged:

- zw3rk retains the Bean node and its protocol, crypto, ledger, consensus, storage,
  block-production, and correctness surfaces;
- Bitgongjakso receives wallet, relay/swarm, control plane, integration, setup/manage/monitoring,
  forge/fork operational analysis, and node-operations infrastructure; and
- Kalxas receives Bean Index, the sentry family, coordinator, ClickHouse, public data/analytics, and
  Kalxas operations infrastructure.

This checkpoint measures the clean implementation base
`a03b60dc1bc6d4b2cb95437fe7dd6d8dd5b558c2`. It supersedes current-state numbers and next-action
advice in the 2026-07-23 reports, but not the accepted ownership decision or the package cards in the
[execution plan](../plan/2026-07-18-repository-boundaries-and-lean-execution.md). The
[coordination ledger](../handoff/2026-07-23-repository-boundary-coordination.md) remains the sole
package/lease authority.

This report authorizes no D-01B extraction tuple, D-02B API acceptance, artifact publication,
repository creation, source cut, deployment, credential access, or live-system change.

## Reproduced current state

| Measure | At implementation base |
|---|---:|
| Gradle projects classified | 29 / 29 |
| Direct main / declared test or integration edges / live exceptions | 82 / 9 / 7 |
| Main Java files / lines | 1,238 / 272,189 |
| `src/test` Java files / lines | 1,477 / 293,326 |
| `node-app` production Java / mains | 354 files / 89,240 lines / 38 |
| `bean-index` production Java / mains | 305 files / 63,049 lines / 16 |
| `bean-wallet` production Java / mains | 69 files / 14,745 lines / 4 |
| `node-app` + `bean-index` production lines | 152,289 / 55.9% |
| Production Java files at least 1,000 lines | 25 |
| Makefile | 722 lines / 140 targets |
| Tracked shell scripts under `scripts/` | 150 files / 37,775 lines |
| Tracked `lode` Markdown at the measured base | 642 files / 127,117 lines / 8,119,142 bytes |

The dependency checker now derives and classifies all 29 projects. The historical 19-project/ten-
omission defect is closed. PKG-09 removed `benchmark -> bean-index`, and PKG-07C removed the
accidental retained `testkit` edges. The seven explicit remaining exceptions are:

- `sentry-ingest -> bean-index`;
- `from-genesis-indexer -> bean-index` and `node-app`;
- `sentry-validator -> sentry-enricher` and `sentry-forktracker`;
- `ledger-conway -> network-protocols`; and
- `node-app -> bean-commons`.

`from-genesis-indexer -> storage` is also part of the unresolved composition closure, but it is a
permitted downward edge rather than one of the seven checker exceptions.

No durable aligned zw3rk artifact family or accepted D-02B surface exists yet.

## Completed preparation and boundary repair

The accepted preparation line now includes PKG-01, PKG-02, PKG-03/03B, PKG-04, PKG-06/06C,
PKG-07/07C, PKG-09, PKG-13A, PKG-13B, PKG-13C, and every mandatory R1/R2/R3 supported-API census,
fan-out, and manifest-closure refresh.

`NodeToClientSession` is the shared zw3rk N2C lifecycle facade. Wallet and Bean Index delegate raw
socket, mux, handshake, query, submission, monitor, and chain-sync lifecycle to it while retaining
their product-domain mapping and D-03 behavior. That closed B01's 43 and K01's 15 remediation rows
without broadening the facade or accepting D-02B.

The provisional extraction manifests remain fail-closed and complete for the current tree. They
still contain unresolved conditional paths and emit `NOT_D01B_NOT_CUT_AUTHORITY`; they are planning
and rehearsal inputs, not cut manifests.

## Exact R3 supported-API frontier

The [R3 census](2026-07-23-pkg-07r3-supported-zw3rk-api-census-c3a432a6d.md) contains 1,706 data
rows, including 1,602 production type rows and 517 `PROPOSED` rows. Its table SHA-256 is
`771a9db80f1b3ca7f88d07853c6bc4f395b6b4ef3152f3c213e2640d8755505f`.

Production type rows divide into:

| Consumer owner | Type rows | Distinct provider symbols |
|---|---:|---:|
| Bitgongjakso | 495 | 203 |
| Kalxas | 1,107 | 343 |

The type classifications are 492 `proposed-supported`, 976 `adapter-needed`, and 134 `prohibited`.
Across every row, 1,189 remain non-`PROPOSED`: 1,096 `REMEDIATION-REQUIRED`, 63
`OVERAPPROXIMATION`, 19 `BLOCKED-D04B`, and 11 `BLOCKED-D06`. Their sorted-ID SHA-256 is
`2b51c2c162791a7c66f44d9b4ec9fbb20e605a39c805535c28c3f181855357cd`.

The [R3 fan-out](2026-07-23-pkg-07b-api-remediation-fanout-b3acb8fae.md) assigns those 1,189 rows
exactly once across 84 bounded cards: 17 Bitgongjakso, 52 Kalxas, and 15 closure/build/runtime
evidence cards. The exact `(child_id,row_id)` map SHA-256 is
`59f76de2d52121c622bbf1ff01ad7c3b0a33cf9e91b020ab47319799e9c132fd`; the complete Appendix B
hash-block SHA-256 is
`653eeed34ff0bf95b5e31fdd28e7c7aaeb5a1f99e6bad2b500e755d761a072f1`.

## Next safe execution sequence

1. Implement PKG-01B so the project/module/application inventory is generated from the same
   authoritative graph as the dependency checker and stale hand-written inventory fails.
2. Lease B02-FUZZER-N2C's exact ten rows and literal paths. It requires the B and F lanes; discovery
   must confirm whether the existing facade is sufficient before any provider expansion.
3. After B02, perform the mandatory supported-API census, fan-out, and exact-manifest refresh before
   another API-sensitive package.
4. Run PKG-11 separately from B02 because both require the F lane. Refresh the census again if PKG-11
   changes census-relevant production paths.
5. Keep B03-WALLET-LEDGER blocked on LP-DEC even though it is now a DAG root.
6. Do not issue PKG-10B, durable publication, or either source-cut train until D-04B, D-06, D-01B,
   and D-02B are accepted with their required evidence.

Named-owner decisions are still required for LP-DEC, D-04B, D-06, D-12, and the PKG-08/PKG-15
contract owners. Kalxas repository/remote duty under D-07 also remains a real-cut gate.

## Verification and clean-slate state

The implementation train passed its focused wallet, network, index-consumer, supported-API,
dependency, extraction-manifest, documentation, diff, and full governance gates. The broad
`bean-index` check retained the pre-existing timing-sensitive `ConcurrentReadBenchmark` failure; an
unrelated HTTP test once selected a port occupied by SSH and then passed two isolated forced reruns.
Neither failure touches the consumer migration.

The documentation gate is fully green. Its earlier missing-document and frontmatter failures are
fixed, and `scripts/lode-frontmatter.sh` now handles valid frontmatter-only documents without aborting
when no H1 is present.

Before this documentation refresh, every absorbed implementation worktree, branch, patch-equivalent
backup, and disposable audit worktree was removed after ancestry or `git cherry` proof. The only
remaining worktree was clean `master`; this report is being integrated from a new isolated docs-only
worktree.
