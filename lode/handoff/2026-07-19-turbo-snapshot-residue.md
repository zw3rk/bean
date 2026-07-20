---
type: Report
title: "Handoff — TURBO catch-up over the settled snapshot residue"
date: 2026-07-19
---

# Handoff — TURBO snapshot-residue catch-up

Closes the gap the [mainnet cutover handoff](2026-07-19-zw3rk-mainnet-bean-cutover.md) exposed:
after a Mithril-snapshot boot the ~stale settled residue was validated by the **serial** live
follower (one core, ~8–33 slots/s, ~2 h), forfeiting leadership blocks. This wires the existing
from-genesis TURBO pipeline over the **settled span `[S, T−k]`**.

## Landing state

- Branch `turbo-snapshot-residue` (worktree `../bean-turbo-residue`), off `mainnet-anchor`.
  **Not merged to master, not pushed.** 12 commits (see `git log --oneline mainnet-anchor..HEAD`).
- All new/changed code is in **`node-app`**. Full `nix develop -c gradle :node-app:check` — green.
- Read-first: the design + the closed multi-peer checkpoint contract are
  [../plan/turbo-snapshot-residue.md](../plan/turbo-snapshot-residue.md) (linked from
  [../plan/turbo-p2p-sync.md](../plan/turbo-p2p-sync.md)).

## Update 2026-07-20 (later) — live-shadow hardening (#200), two defects fixed

A LIVE shadow on the ZW3RK mainnet node (flag on, follower authoritative) exposed two defects the
synthetic soak missed; both fixed TDD on branch `turbo-residue-harden`. See the plan doc §"Live-shadow
hardening (2026-07-20, #200)" for the full record.

- **Defect 1 (correctness).** `ResidueLedgerStore` folded a chain-link **gap** into the live Praos η
  (it counted the break but did not halt) — a wrong handoff η = an orphaned epoch. Now a chain-link
  break is a **hard halt** before folding, symmetric with the witness halt; `lastHash` seeded from the
  ChainDb tip on resume. The fetch guard (`fetchedAllBlocks`) already retries short/empty ranges — an
  end-to-end mock-peer regression confirms the residue reaches `T−k` with `chainLinkViol=0`.
- **Defect 2 (coverage).** The re-extend loop stopped at a stale early `T−k` (only re-extended on a
  `≥unit` advance), handing off ~44k slots short. `shouldReExtend` now re-extends on **any** forward
  advance, so the handoff tracks the **current** `T−k` (within k of the live tip).

Regression: `Regression_200_turbo_residue_short_fetch_gap` (store halt + end-to-end fetch retry) +
`TurboResidueCatchUpTest` / `SettledResidueSpanTest` re-extend updates. `nix develop -c gradle
:node-app:check` — green; `TurboResidueHandoffParitySoakTest` still 2/2. Still default-OFF + owner-gated
on the live re-run.

## Update 2026-07-20 — multi-peer nonce handoff (risk 2) CLOSED

The gap keeping turbo off the live multi-peer (`--peers`) mainnet producer is closed:

- **`TurboResidueNonceCheckpoint.writeAtHandoff`** (new, `com.zw3rk.bean.node`) folds the
  settled residue `S→T−k` through the same `PeerHeaderValidator.fastForwardThrough` engine the
  follow validators use and writes the **#78 `PraosNonceCheckpoint`** at the handoff tip — the exact
  `<dbDir>/praos-nonce` sidecar `followMultiPeer` reads on boot. So a `--peers` boot after a turbo
  catch-up seeds every validator + `LiveEpochNonce` at the T−k η, byte-identical to a serial follow.
  Atomic (temp + `ATOMIC_MOVE`), durability self-verified, refuse-on-gap, forward-only (no #198
  reorg-corruption vector). Contract: plan doc §"multi-peer nonce-checkpoint contract".
- **`TurboResidueBoot.maybeRunMultiPeer`** runs the bulk catch-up on the `--peers` path then writes
  that checkpoint; `FullNodeMain` calls it before `followMultiPeer` (and `maybeRunSinglePeer` before
  the single-peer `NodeFollower`). Still opt-in `BEAN_TURBO_RESIDUE=1`, default-OFF.
- **Prerequisite bug fixed:** `ResidueLedgerStore` stored the *bare* `eraBlock[0]` header (which
  `BlockHeader.decode` throws on); now stores the ns8 `[telescopeIndex, #6.24(header)]` form the
  follower stores (arm→telescope via `Era.forBlockArm`). Regression
  `Regression_turbo_residue_stored_header_ns8_decodable`.
- **Acceptance soak:** `TurboResidueHandoffParitySoakTest` — full turbo path vs serial, byte-equal
  ChainDb tip / LSM point / η, incl. a mid-span crash + restart. Plus `TurboResidueNonceCheckpointTest`
  (6 cases: serial-fold parity, round-trip, seed-gap / unreachable-tip / empty-store refuse, torn
  checkpoint → absent).
- **Still owed before a producer sets the flag:** the *live* run over a real stale mainnet snapshot
  (the non-synthesizable network residue) + owner sign-off. The default (flag unset) path is
  unchanged and safe.

## Accepted state (artifact-backed)

- **Span computation** `SettledResidueSpan` + tests — block-exact conservative (min-across-peers)
  boundary, monotone non-regression, skip-below-a-unit, re-extend. Pure, unit-tested.
- **`SyncStore`** seam extracted from `FromGenesisSync` (non-breaking; `ChainStore` implements it).
- **`TurboResidueCatchUp`** orchestrator + iterate/re-extend loop (scripted-seam unit tests):
  tip probe, snapshot-height discovery, few-peer degradation (reuses the 2-conns/peer cap), and a
  short-pass / peer-death hand-off.
- **`ResidueLedgerStore`** — advances the live ChainDb + LSM UTxO + Praos nonce over the residue,
  dalek-batch-verifying witnesses and **halting before touching live state** on a bad batch.
  Tested against the real Preview Alonzo settled fixture + the halt path.
- **`TurboResidueBoot`** — opt-in (`BEAN_TURBO_RESIDUE=1`), default-OFF boot glue; one guarded call
  in `FullNodeMain` (flag-off ⇒ boot byte-for-byte unchanged).
- Gates: license-headers, commit-trailers, native-access, dep-direction, nul-bytes — **green**.

## Blockers / do-not-claim

1. **Default-OFF and NOT live-verified.** The `FullNodeMain` wiring is compile- + unit-verified
   only; it has **never run against a live peer**. Do **not** set `BEAN_TURBO_RESIDUE=1` on a
   producer without the soak below. The default (flag unset) path is unchanged and safe.
2. **Multi-peer nonce handoff — DONE (2026-07-20, see update above).** Both follow paths now hand
   off the nonce at T−k: single-peer folds `HeaderMonitor`; multi-peer writes the `PraosNonceCheckpoint`
   the per-peer validators seed from. What remains before a producer enables the flag is the **live**
   run (below), not code.
3. **Handoff-parity soak owed.** Before enabling on any producer: synthesize the acceptance
   predicate offline (CLAUDE.md §Synthesize soaks) — replay a settled span through
   `ResidueLedgerStore` and assert the post-TURBO ChainDb tip / LSM `query utxo` / nonce are
   **byte-equal** to a conventional serial catch-up to the same T−k, then confirm the follower
   resumes at T−k without re-verifying the settled prefix.
4. **Conservation deferred.** `ResidueLedgerStore` checks witnesses (the CPU-dominant check) +
   chain-linking, not value conservation (left to the follower's monitor posture).

## Verification already run

- `gradle :node-app:test --tests "com.zw3rk.bean.node.sync.*"` — 22 green.
- `make native-access-check`, `make dep-direction-check`, `make nul-bytes-check`,
  `scripts/check-license-headers.sh`, `scripts/check-commit-trailers.sh` — green.
- `make verify-rules` trips at **`tech-debt-check`** (759 commits since last sweep — a repo-wide
  ritual state, unrelated to this change) and **`docs-check`** (2 broken link/frontmatter issues in
  files this branch did **not** touch — pre-existing on `mainnet-anchor`). This branch's own doc +
  index entries are docs-clean.

## Next safe move

Code-complete for both follow paths; the offline handoff-parity soak is green. The only remaining
step is the **live** validation on a producer: build a bundle, on a *non-production* preprod/mainnet
box set `BEAN_TURBO_RESIDUE=1` over a genuinely stale Mithril snapshot, and confirm (a) the catch-up
completes in minutes, (b) the printed `[turbo-residue] wrote the multi-peer nonce checkpoint …`
slot == the network T−k, and (c) `followMultiPeer` prints `↻ #78 resume: seeding … from the nonce
checkpoint …` and forges adopted blocks in the resumed epoch. Only after that + owner sign-off should
the flag be set on the live ZW3RK mainnet producer. Do **not** ssh to node-1.
