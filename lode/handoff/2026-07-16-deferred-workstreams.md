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

**Remaining (owner-gated deploy; not locally testable — no CF/R2/ClickHouse):**
- **Coordinator (`cloud/coordinator-cf/src/worker.ts`).** The CF worker cannot compute Blake2b
  (`crypto.subtle` has no Blake2b), so it must stay capture-all — but two changes need design +
  deploy: (a) a mis-hashing PUT must not let **first-writer-wins** `claim`-SKIP shadow a later
  verified body under the same id (today `claim` returns SKIP once R2 `.head(key)` exists, so a
  poisoned first-writer permanently blocks the honest body); (b) optionally land captured-unverified
  PUTs under a `quarantine/<net>/<kind>/<idhex>` namespace so the canonical `raw/…` key is only ever
  written by the verified path. The verification itself stays enricher-side (Java, has Blake2b).
- **ClickHouse + serving.** Add a `verified` bit to the body/mempool rows; gate `getBody`,
  `/v1/mempool`, `/v1/block-contents`, `/v1/tx-detail`, and the `populateScriptRegistry` cron on
  `verified = true`. The enricher already emits verified-only rows to the trusted output + a separate
  quarantine stream; the serving side needs to consume that split.
- Anchors: `worker.ts` (`putBody`/`claim`), `CoordinatorEnricher` (landed), `cloud/sentry-api-cf/src/panels.ts`.

## 2. Enforce-flip soak (B1–B6) — BLOCKED on a full-history ImmutableDb

The 7 source-verified strict decode checks are integrated **monitor-mode** and green over the
vendored CI corpus. The enforce flip needs a zero-false-reject soak over a **real, full-history**
settled ImmutableDb (`-Dcardano.bean.strictdiff.immutable=<dir>`, per enforcement-flips.md).

- A preview Mithril snapshot was downloaded this session (`db/preview`, epoch 1360) but it is the
  **ledger-state ancillary + tip chunk only** (one 7.7 KB `27201.chunk`) — the strict-check ITs run
  green over it but it is **not** a multi-epoch corpus.
- To run the real soak: obtain a full-history immutable dir — either the darwin-2 preprod DB
  (`/Users/angerman/db/preprod` on the box), or a full `make node` sync, or a full (non-ancillary)
  Mithril cardano-database. Then:
  `nix develop -c gradle :ledger-conway:integrationTest --tests '*Strict*IT' -Dcardano.bean.strictdiff.immutable=<dir-with-.chunk-files>`.
  The harness reads cardano-node `.chunk` files directly.
- The flip itself stays owner-gated regardless.

## 3. B7 snapshot cross-check — BLOCKED locally (no cardano-node oracle)

B7's unregistered-reward/deposit → treasury routing is source-verified against cardano-ledger
(`applyRUpd` / `returnProposalDepositsUMap` / `PoolReap.hs`) and covered by synthetic regression
tests (`Regression_led6_unregistered_reward_to_treasury`, `LedgerStateTest`, the node-app + bean-index
reward tests). The requested cross-check against a **stock cardano-node oracle** can't run here — no
`cardano-node` binary locally. To run: on a box with a stock node on the same Mithril db, cross an
epoch boundary that returns a deposit/reward to an unregistered account and compare bean's treasury
delta to the node's (`query ledger-state` / db-sync). Per the repo's synthetic-ground-truth
philosophy this is confirmation on real data, not the primary gate.

## Next safe moves

- Push `master` to `origin` (owner deferred; 182 commits ahead).
- D-cloud: implement the worker no-skip-shadow + `verified` serving gates behind a flag, then an
  owner-gated deploy + smoke (tag `deploy/coordinator-cf/<UTC>`).
- Run the enforce-flip soak on darwin-2's full-history DB; on zero false-rejects, owner-flip.
