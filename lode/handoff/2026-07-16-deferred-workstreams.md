---
type: Report
title: "Deferred remediation workstreams — B7 cross-check, enforce-flip soak, D-cloud verify-and-flag"
date: 2026-07-16
---

# Deferred remediation workstreams (post-landing)

Pickup note for the three owner-selected follow-ons after the 2026-07-15 deep
code+security review landed on `master`. The review + its 88-commit remediation
are fully integrated (`master` @ `71e017571`, clean fast-forward; not pushed —
`origin/master` is 182 commits behind by owner choice). Read-first:
[2026-07-16-remediation-landing.md](2026-07-16-remediation-landing.md),
[../reports/2026-07-15-deep-code-security-review.md](../reports/2026-07-15-deep-code-security-review.md),
[../runbooks/sentry-mempool-feed.md](../runbooks/sentry-mempool-feed.md) (the verify-and-flag directive),
[../runbooks/enforcement-flips.md](../runbooks/enforcement-flips.md).

## Landing state

- Branch `remediation/priority-2` == `master` == `71e017571` (worktree `bean-remediation-integrate` kept).
- Post-review follow-ups landed this session on top of the review branch:
  - `a572e0feb`/`e39e9a67b` — **E5 fix**: a trusted deep re-anchor now *pauses* the settler
    (`deepReanchorPauses`) for the whole re-anchor, not just awaits quiescence — the earlier fix
    let the settler drain past the re-anchor target and return `false` (`Regression_183`).
  - `1479dc30d` + `0995ea202` — **B7 test fixes**: register the gov-deposit return account /
    reward recipients in the node-app + bean-index reward tests (B7 routes unregistered → treasury;
    the ledger-conway tests were already fixed, these siblings were missed).
  - `c94311922` — the review report + the verify-and-flag runbook principle.
  - `71e017571` — **D-cloud core** (below).
- Full re-verify green across 15 modules (`:cbor :crypto :crypto-ffi-sodium :storage :ledger-conway
  :node-app :bean-wallet :bean-index :plutus-uplc :bean-commons :consensus :network-protocols
  :network-mux :testkit :ledger-dijkstra`), google-java-format clean, `native-access-check` +
  `dep-direction-check` + `license-check` + `commit-trailers` green. (`tech-debt-check` reports the
  rule-7 sweep DUE — 652 commits — a separate ritual, not a merge blocker.)

## 1. D-cloud verify-and-flag — CORE LANDED, deploy wiring owner-gated

**Directive** (owner, [../runbooks/sentry-mempool-feed.md](../runbooks/sentry-mempool-feed.md)): capture
ALL traffic incl. invalid/malicious bodies for forensics; integrity is verify-and-FLAG, never a
silent drop; only trusted-serving paths consume verified.

**Landed (`71e017571`).** `CoordinatorEnricher`'s content-address gate already kept a mis-hashing
body out of the trusted output (`block_contents`/`tx_identity` → `have_body` → serving) but only
counted+logged it — discarding the sample. It now also **records** each flagged body to a new
`quarantine.jsonl` (`key`, `kind`, `claimed_id`, `computed_id`, `content_sha`, `reason`) with a
`quarantineCount()`; raw bytes already remain in R2. Trust stays fail-closed; capture is now
complete. Test: `quarantinesTamperedBodyForForensicsInsteadOfDroppingIt`. Additive — existing reject
tests unchanged.

**Coordinator TX verify-at-ingest — LANDED + DEPLOYED** (`e00923019`; `deploy/coordinator-cf/20260716T105654Z`,
CF version `a2838f8b`, coordinator.kalxas.com). Pre-prod, so the clean design was taken: the worker
recomputes a captured tx's txid at PUT time (`verify.ts` `txIdOf` = Blake2b-256 of the verbatim
`transaction_body`, via a portable `blake2b.ts` + a complete `CborReader.skipValue`) and routes —
MATCH → canonical `raw/<net>/tx/<id>` (served + bloomed), MISMATCH/undecodable → `quarantine/<net>/tx/<id>/<sha256>`
(retained, NOT canonical, NOT bloomed, `x-body-quarantined`). This closes **capture-all + the getBody
serving gate + no-skip-shadow** at once for tx: a poisoned body never takes the canonical key or the
bloom, so a re-claim still UPLOADs and getBody only ever serves the verified body. 27/27 coordinator
tests green; health/getBody/auth smoke green.

**Coordinator BLOCK verify-at-ingest — LANDED + DEPLOYED** (`e05a59c0d`; `deploy/coordinator-cf/20260716T111241Z`,
CF version `899e01ac`). Same routing for blocks: `verify.ts` `blockIdOf` = Blake2b-256 of the header
CBOR (strip the optional `#6.24` wrapper, read the `[eraIdx, [header, …]]` era arm, hash element 0
verbatim) — **byte-exact with bean's `BlockView.headerHash()`, golden-pinned** against the real
Preview Conway block fixture (`8956fc8f…60e20f1f`, produced by the Java `BlockView.decode`). So both
kinds now verify at ingest; getBody serves only verified canonical bodies and no-shadow holds for
blocks too. 30/30 coordinator tests green; health smoke green. (Added `CborReader.peekMajor` +
`readCborInCbor` for the tag-24 unwrap.)

**`/v1/mempool` `have_verified_body` — IMPLEMENTED + TESTED, deploy GATED** (`637477cbc`). `panels.ts`
`mempoolObservedSql` now exposes an additive `have_verified_body` gated on `tx_id IN (SELECT tx_id
FROM sentry.tx_identity)` — the enricher's VERIFIED tx set (mismatches quarantined, never written) —
leaving `have_body` byte-identical so the CNT/DEX gate + `public-mempool-recheck` are unaffected.
65/65 panels tests green. **DEPLOYED + LIVE** (`deploy/sentry-api-cf/20260717T054919Z`, CF version
`239a4a6a`, sentry.kalxas.com). The gate turned out to be a non-issue: `sentry.tx_identity` **already
exists** on the ingest box (`ingest.kalxas.com`), fed by the running `sentry-enricher.service` + loaded
by `sentry-ch-load.service` — 20,610 rows, all `decoded=true`, i.e. **already verified-only** (the
enricher only ever enriched content-address MATCHES; mismatches were never written, and undecodable
rows carry an empty `tx_id` that can't false-match a real mempool txid). Validated against the live
ClickHouse: recent preprod/preview mempool txs return `have_body=1, have_verified_body=1`.
`scripts/sentry-deploy-verified-body.sh` remains for a from-scratch box (schema apply + bootstrap +
gated deploy) but was not needed here — the table was already present.

**Enricher core redeploy — now OPTIONAL / low-value.** The landed `CoordinatorEnricher` quarantine
record is superseded by the deployed **coordinator verify-at-ingest**: raw/ R2 keys now only ever hold
verified bodies, so the enricher (which fetches raw/) never hits its own Mismatch path going forward.
The redeploy would only add a downstream forensics log for bodies that bypass the coordinator (or
pre-deploy historical raw/ objects) — defense-in-depth, activatable later via colmena; not required for
`have_verified_body` (correct off the already-verified `tx_identity`) nor for the ingest gate (the
coordinator catches mismatches upstream).

## 2. Enforce-flip soak (B1–B6) — DONE (evidence produced); the FLIP stays owner-gated

The 7 source-verified strict decode checks are integrated **monitor-mode**. The zero-false-reject
soak was **run** on `aarch64-darwin-1.lan` (the soak box — a real from-genesis preprod ImmutableDb at
`/Users/angerman/bean-soak-data/preprod/immutable`, 5854 chunks / 16 G). Six 400-chunk windows across
the full Conway range (chunks `03454`–`05861`; a single big pass OOMs — the harness accumulates all
blocks in memory):

  **2,013,638 Conway blocks · 3,024,108 tx bodies · 0 divergences**, all 7 checks, negatives still fire.

Evidence + repro: [../reports/2026-07-16-b1b6-strict-decode-preprod-soak.md](../reports/2026-07-16-b1b6-strict-decode-preprod-soak.md).
This clears the enforcement-flips.md "zero false-rejects over settled history" predicate. **The flip
itself (monitor → reject) stays owner-gated and is never done autonomously** — the review + this soak
are the evidence, not the authorization. (B2 validity-slot / ExUnits numerics + input/redeemer index
stay correctly un-narrowed — Word64 — so they are not in the flip set.)

## 3. B7 snapshot cross-check — BLOCKED locally (no cardano-node oracle)

B7's unregistered-reward/deposit → treasury routing is source-verified against cardano-ledger
(`applyRUpd` / `returnProposalDepositsUMap` / `PoolReap.hs`) and covered by synthetic regression
tests (`Regression_led6_unregistered_reward_to_treasury`, `LedgerStateTest`, the node-app + bean-index
reward tests). The requested cross-check against a **stock cardano-node oracle** can't run on the soak
box — no runnable stock node there. **Getting the oracle binary is now documented**:
[../runbooks/cardano-node-oracle-prebuilds.md](../runbooks/cardano-node-oracle-prebuilds.md) — fetch a
prebuilt native `cardano-node`+`cardano-cli` from **zw3rk Hydra** (the `input-output-hk/haskell-nix-example`
`#cardano-tools` flake, or a `ci.zw3rk.com/build/<id>/download/1/<platform>-…zip` direct download), the
same artifact `scripts/oracle.sh` uses. To run B7: put that oracle on the same preprod chain, cross an
epoch boundary that returns a deposit/reward to an unregistered account, and compare its `query
ledger-state` treasury delta to bean's. Per the repo's synthetic-ground-truth philosophy this is
confirmation on real data, not the primary gate.

## Next safe moves

- Push `master` to `origin` (owner deferred; 182 commits ahead).
- D-cloud: implement the worker no-skip-shadow + `verified` serving gates behind a flag, then an
  owner-gated deploy + smoke (tag `deploy/coordinator-cf/<UTC>`).
- Run the enforce-flip soak on darwin-2's full-history DB; on zero false-rejects, owner-flip.
