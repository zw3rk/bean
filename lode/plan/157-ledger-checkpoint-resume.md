---
type: Plan
title: "#157 — consistent ledger-state checkpoint for near-instant producer restart"
date: 2026-07-21
---

# #157 — LedgerCheckpoint: resume σ+η+gov+UTxO from a recent on-disk point

## Goal

Eliminate the residual **local** `[snapshot → tip]` re-fold on every producer boot
(the "~30s settled fold" today; it grows ~1 block/20s until a fresh Mithril snapshot
is pulled). On restart, resume the **full ledger state** from a recent, consistent,
on-disk checkpoint and fold only `[checkpoint → tip]` (near-zero) + the #20 volatile
tail. Target: producer restart ~22min → **~1–2 min → near-instant**.

Scope is the **restart** path only. It does **not** help a cold "from zero" boot
(Mithril download + snapshot-staleness catch-up) — there is no local checkpoint yet.

## Why this is mostly wiring, not invention (RCA 2026-07-21)

The premise "we must persist σ" is already solved elsewhere in the tree. Reuse:

| Component | Reuse | Status |
|---|---|---|
| σ / full stake-accounting (mark/set/go incl. frozen pool sets, delegations, rewards, pots, pool params, deposits, proposal-deposit accumulator) | **`LedgerStateCheckpointCodec`** (ledger-conway) via `LedgerState.snapshot()`/`restore()` | byte-exact, round-trip-tested; wired in bean-index `AccountingCheckpointStore` (#73/#81) |
| η / Praos nonces + opcert counters | **`PraosNonceCheckpoint`** + `SettledNonceCheckpointer` | #78, already written at settled tip + resumed on boot |
| UTxO data + resume-slot | **`SnapshotUtxoLsm`** on-disk runs + atomic point file (`highestFlushedSlot()`-guarded) | ADR-0022; already durable |
| Volatile last-k tail | **`VolatileFragmentStore`** (#20) | atomic sidecar, anchor-validated |
| Incremental UTxO stake | re-derive on boot by scanning the resumed overlay (`forEachLiveOutput → seedIncrementalStakeByCredential`, the path already at `FullNodeMain.java:3627`) | existing |

**The only genuinely-new serializer:** the node's **governance state**
(`GovernanceTracker` → `GovState` + `VoteDelegationState`) — no codec exists anywhere
(grep-confirmed). NB the "tabled gov-action deposits" are the σ-side `proposalDeposits`
and already ride the σ checkpoint — the gov codec covers tabled proposals+votes and the
staker→DRep vote-delegation only.

## The desync being fixed (#157)

`OverlayResumePolicy.decide` returns `FRESH_FOLD_FROM_SNAPSHOT` whenever the resumed
UTxO overlay is ahead of the snapshot **and** a ledger tracker is active
(`OverlayResumePolicy.java:62-75`, `FullNodeMain.java:537,558`), because σ is
**re-seeded from the snapshot every boot** (`FullNodeMain.java:3514-3630`) and never
persisted. Resuming UTxO-at-tip with σ-frozen-at-snapshot drops every cert/withdrawal
between snapshot and tip → wrong per-pool σ → wrong leader threshold → false-reject of
canonical blocks on leadership (the #149 wedge; live instance in
`Regression_157_resume_sigma_desync.java`). The fix brings σ (and η, gov, UTxO) to the
**same** resume point.

## Design — `LedgerCheckpoint`

One consistent bundle, written atomically at the **settled (ImmutableDb) tip** (never
rolled back; the point #78's η checkpoint and the Option-C UTxO checkpoint already key
to — `FullNodeMain.java:739,846`):

```
LedgerCheckpoint {
  Point       settledPoint;        // == on-disk UTxO highestFlushedSlot == η checkpoint point
  byte[]      sigma;               // LedgerStateCheckpointCodec.encode(ledgerState.snapshot())
  byte[]      nonces;              // PraosNonceCheckpoint bytes (or a reference to its sidecar)
  byte[]      governance;          // GovStateCheckpointCodec.encode(govState, voteDelegationState)  [NEW]
}
```

- **UTxO** stays in its own `SnapshotUtxoLsm` point file (unchanged); the checkpoint's
  `settledPoint` must equal the overlay `highestFlushedSlot()`.
- **Serialization:** reuse `LedgerStateCheckpointCodec` (σ) and `PraosNonceCheckpoint`
  (η) verbatim; the gov codec is the only new one, following
  `LedgerStateCheckpointCodec`'s deterministic-ordering style over the in-repo `cbor`.

### Atomicity (model on `AccountingCheckpointStore` / #78 / #20)

Write all components at the **same settled tip**, temp file + `Files.move(…, ATOMIC_MOVE)`,
with an integrity + tip manifest (sha256, à la `AccountingCheckpointStore`). Bind the
write to `chainDb.immutable().tipSlot()` exactly as the UTxO Option-C checkpoint already
does. Write on the existing 60s `overlay-checkpoint` cadence **and** on the
`node-shutdown` hook (`FullNodeMain.java:718-753,828-862`), atomically with the UTxO/η
checkpoints.

### Reload / validation — fail-safe, never a torn resume

Honour the checkpoint **only if** all hold, else **discard the whole set and fall back
to today's fresh-fold-from-snapshot**:
1. `settledPoint` == on-disk UTxO `highestFlushedSlot()`;
2. `settledPoint` is on the local chain and `≤ settledTip` (the `resumableCheckpoint`
   rule, `FullNodeMain.java:2938-2962`);
3. the η component matches the #78 checkpoint point;
4. the ImmutableDb is contiguous with `settledPoint`;
5. integrity manifest verifies; every component present.

Then fold only `[settledPoint → local tip]` via the existing `ParallelSettledReplay`
(the replay floor is raised — `SettledSinkReplay.rebuild(…, resumeFrom)` already accepts
an arbitrary floor) + the #20 volatile tail.

## Rollout — non-negotiable (CLAUDE.md enforce-flip discipline)

- **Default-OFF** behind `-Dcardano.bean.ledger.checkpoint=true` (like `phase2.enforce`).
- **verify-and-flag first live step:** when on, resume σ from the checkpoint **and** also
  fresh-fold in parallel, assert byte-exact equality, log any delta — never let a resumed
  σ reach leadership until proven.
- **Fail-closed:** any validation miss / corruption / partial set → silent fallback to
  fresh-fold. **Never forge on a resumed-but-unverified σ** (a bad resume in leadership
  is the #149 wedge on live mainnet).
- **Synthetic-soak gate before the live flip:** byte-exact σ/η/gov/UTxO parity between
  resume-from-checkpoint and fresh-fold-from-snapshot, driven through the *production*
  fold over settled history with injected epoch boundaries + a rollback (the
  `SyntheticSigmaExactnessTest` / `ParallelSettledReplayTest` pattern). Owner-gated flip.

## Work packages (dependency order; ⚠ = shared-file hazard)

`FullNodeMain.java` (3636 lines) is touched by WP-C/D/F — these are **ONE serialized
branch**, never parallel edits (format landmine + [[agent-worktree-spotless-pollution]]).

- **WP-A — Governance-state codec** *(new; no overlap; parallelizable now)*.
  `GovStateCheckpointCodec` in ledger-conway: deterministic CBOR for `GovState` +
  `VoteDelegationState`, `encode(GovState, VoteDelegationState) → byte[]` /
  `decode(byte[]) → record`, with a `decode(encode(x)) ≡ x` byte-exact round-trip test
  (positive) + truncated/corrupt/wrong-magic negative tests. **Pinned API** (so WP-B may
  compile against it): package `com.zw3rk.bean.ledger.conway.governance`, static
  `byte[] encode(GovState, VoteDelegationState)` and
  `GovStateCheckpoint decode(byte[])` where `GovStateCheckpoint(GovState gov,
  VoteDelegationState voteDelegation)`.
- **WP-B — `LedgerCheckpoint` writer/store** *(new files, node-app; after WP-A)*.
  Bundle {settledPoint, σ, η, gov} → atomic temp+`ATOMIC_MOVE` + sha256/tip manifest.
  Reader returns a validated bundle or empty — **never throws**. Tests: bundle
  round-trip, integrity-reject, tip-mismatch-reject.
- **WP-C+D+F — FullNodeMain wiring** *(ONE branch, after WP-B)*.
  C: boot resume+validate (`LedgerState.restore` + seed tracker/gov/η + re-derive
  incremental stake + raise the replay floor + skip `snapshotUtxo.reset` for producers;
  extend `OverlayResumePolicy` to permit producer resume with a validated checkpoint).
  D: periodic + shutdown checkpoint write. F: the default-OFF flag + verify-and-flag
  mode + lode/ADR update.
- **WP-E — Byte-exact parity gate** *(test-first, opus; no production-file overlap)*.
  Drive settled history through the production fold both ways (fresh-fold vs
  restore-from-checkpoint), assert byte-exact `LedgerState.snapshot()` + η + gov equality
  across ≥1 injected epoch boundary + a rollback. Templates:
  `ParallelSettledReplayTest`, `SyntheticSigmaExactnessTest`,
  `Regression_73_from_genesis_accounting_checkpoint_delta`. This is the merge gate.

Execution: **WP-A ∥ WP-E-scaffold** → **WP-B** → **WP-C+D+F (single branch)** →
**WP-E finalized as gate**. Each agent in its own worktree off master; TDD (rule 0),
format only edited files.

## Landed — WP-C/D/F implementation (2026-07-21, branch `r157-wire`)

Wired on ONE branch behind the **default-OFF** flag; default-OFF boot is byte-for-byte
unchanged (every seam is flag-gated). New files in `node-app/.../checkpoint/`:
`LedgerCheckpointResume` (boot gate), `SettledLedgerCheckpointer` (settled-frontier
writer), `CheckpointVerifyingBlockSink` (verify decorator).

**Flag (WP-F).** `-Dcardano.bean.ledger.checkpoint=true` turns the feature on in **VERIFY**
mode (the safe first step); adding `-Dcardano.bean.ledger.checkpoint.trust=true` promotes
to **TRUST**. Absent/false ⇒ **OFF** (inert). Read once via `LedgerCheckpointResume.mode()`,
mirroring `phase2.enforce`.

**Boot resume + validate (WP-C).** `LedgerCheckpointStore.load(dbDir)` → `LedgerCheckpointResume.validate`
checks ALL four predicates fail-closed (settledPoint == overlay `currentPoint`; on the settled
chain and ≤ settledTip; == the #78 `PraosNonceCheckpoint` point; ImmutableDb contiguity — a
decode-free block-number check) → `Optional<Validated>`; any miss/corruption ⇒ empty ⇒ today's
fresh-fold. In **TRUST**: keep the overlay at settledPoint (a dedicated pre-switch branch — NOT
the relay `RESUME_FROM_CHECKPOINT` path, which would `rollbackTo` the settled tip and drop the
#20 volatile window); restore σ via `LedgerState.restore` in `buildLedgerStateTracker` (7-arg
overload) + re-derive incremental stake from the resumed overlay (`forEachLiveOutput`); restore
gov into `GovernanceTracker`; η resumes via the existing #78 path (validated to key to the same
point). **Replay floor:** the kept overlay's `currentPoint()` == settledPoint, so the existing
`ParallelSettledReplay.rebuild(chainDb, sink, snapshotUtxo.currentPoint())` folds only
`(settledPoint, tip]` — no extra plumbing. `OverlayResumePolicy.decide` gained a 4th
`validatedLedgerCheckpoint` arg (3-arg delegates with `false`).

**Incremental stake: RE-DERIVED, not carried** — `LedgerStateCheckpointCodec` deliberately omits
it (`§W2b`); the restore re-runs the proven `forEachLiveOutput → seedUtxo` scan over the resumed
overlay, so it is consistent at settledPoint by construction (pinned by the parity gate across an
epoch boundary — a wrong re-derivation would drift the frozen mark).

**Periodic + shutdown write (WP-D).** `SettledLedgerCheckpointer` — an **independent settled-frontier
σ+gov fold** (mirroring #78's `SettledNonceCheckpointer` for η; the live tracker runs at the
volatile tip and its journal is destructive, so it cannot cheaply snapshot a past settled point).
It owns its OWN σ+gov trackers, folds only the settled chain, and on `advance()` writes the bundle
at the settled tip **only when** σ+gov reached it AND the #78 η checkpoint keys to the same point
(else skip — never a torn set). Driven from the 60s `overlay-checkpoint` thread (after the Option-C
UTxO persist) and the `node-shutdown` hook, via `ledgerCheckpointerRef`.

**Verify-and-flag (WP-F).** In VERIFY the leadership path stays the fresh fold; a
`CheckpointVerifyingBlockSink` wraps the fresh-fold replay sink and, when the fold crosses
settledPoint **exactly**, asserts the live σ+gov encode **byte-exact** vs the checkpoint and logs
MATCH / 🚨 DIVERGENCE. Forging never touches the resume. **Judgment call:** the plan framed verify
as "resume + fresh-fold in parallel, compare at the tip"; comparing at the *settled point* is
provably equivalent (decode∘encode round-trips + the fold is deterministic — the offline parity
gate proves both) and far cheaper/safer (no second overlay+fold at boot), so that is what shipped.

**Tests.** `LedgerCheckpointParityTest` (WP-E gate — byte-exact fresh-fold ≡ restore-then-fold
across an epoch boundary + a rollback, both replay drivers); `LedgerCheckpointResumeTest`
(fail-safe matrix + restore round-trip + the default-OFF mode gate); `SettledLedgerCheckpointerTest`
(write⇄resume round-trip + the no-aligned-η fail-safe); `CheckpointVerifyingBlockSinkTest`
(MATCH/DIVERGED + transparency); `OverlayResumePolicyTest` (the new 4-arg case).

**Before the live flip (reviewer / owner):** (1) the single-peer/leios `--target` η path folds the
`HeaderMonitor`, not a `PraosNonceCheckpoint` — TRUST resume is validated for the **multi-peer**
producer (mainnet); on single-peer, predicate 3 (`readFrom` empty) fails ⇒ fresh-fold (safe, no
speedup) — noted, not yet exercised for single-peer TRUST. (2) `SettledLedgerCheckpointer` is a
**second σ+gov fold** (≈ a second copy of the settled accounting: tens of MB preview/preprod, a few
hundred MB mainnet) — opt-in, owner-gated per network. (3) Run a VERIFY soak first and require 0
🚨 DIVERGENCE across ≥1 epoch boundary before enabling TRUST.

## Primary source anchors

`OverlayResumePolicy.java`, `FullNodeMain.java:535-566/994-995/2656-2668/2900-2982/3514-3630`,
`LedgerStateTracker.java`, `LedgerState.java:1740-1896`, `LedgerStateCheckpointCodec.java`,
`bean-index/.../backend/AccountingCheckpointStore.java`, `SnapshotUtxoLsm.java:106-107/583-851`,
`PraosNonceCheckpoint.java`, `SettledNonceCheckpointer.java`, `VolatileFragmentStore.java`,
`SettledSinkReplay.java`, `GovernanceTracker.java`, `Regression_157_resume_sigma_desync.java`,
`lode/research/consensus/fast-restart-rca.md`.
