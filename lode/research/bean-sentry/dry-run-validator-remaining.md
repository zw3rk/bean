---
type: Research
title: "bean-sentry deep dry-run validator — remaining work (post-integration analysis)"
---

# Deep dry-run validator — remaining work

The `sentry-validator` module ([ADR-0025](../../decisions/0025-sentry-dry-run-validator.md);
[validity-labeling.md](validity-labeling.md)) is **library-complete, tested, and runnable**
(`LiveLedgerState`, `SnapshotUtxoScan`, `CapturedTxFeed`, `DryRunValidator` phase-1+2, `VerdictWriter`,
`OracleReplay`, `BlockEvolveFeed`, `DryRunValidatorMain`; surface = `/v1/tx-validation` + observatory
panel + Telegram reject cron). This note records what stands between that and **trustworthy live
verdicts**, in priority order, each with the concrete fix path and the evidence behind it. The two
items that gate "trust the live verdicts" are **§1 (fork-correctness)** and **§2 (run the real accept
soak)**; §3–§7 are production hardening.

## 1 — `BlockEvolveFeed`: capture-order apply + no rollback (headline correctness gap)

`BlockEvolveFeed.evolveOnce` advances the UTxO by applying `block_body_seen` bodies in **capture
order**, with an **in-memory offset**, and **no reorg handling**. Three deficiencies:

- **Not winning-chain order.** The captured stream interleaves the eventual loser and winner of a
  fork; applying a loser block spends outputs consensus later orphans, diverging the UTxO from the
  node. The winner set already exists — the forktracker's `BlockDag` / `sentry.fork_branch`
  (role=winner|loser). The feed should drive off the **winner branch in consensus order** and skip
  losers, not capture order.
- **No rollback.** When an applied block becomes a fork-loser, its effects must be undone.
  `LiveLedgerState` has no `rollbackTo`; `LsmUtxoStore` exposes only the `removeUnflushed` *primitive*
  ("the raw undo a rollback needs"), not orchestration. Today the only correction is a full
  re-bootstrap. Needs a bounded (k-deep) undo journal + `LiveLedgerState.rollbackTo(point)`, mirroring
  node-app's `SnapshotUtxo` / `ReorgCoordinator`.
- **Volatile-tip verdicts.** Applying to the latest block (not the k-settled tip) means a verdict can
  be relative to a tip that later reorgs. Defensible under "at this tip", but ideally validate against
  the settled (≥k) tip so verdicts do not flip.

The current feed is correct on a clean chain (the common case) and gated by §2's oracle, but
**fork-correctness is unimplemented**.

## 2 — The accept-side gate has not been *run* on real data

`OracleReplay` is built and CI-tests its mechanics (real accept via bootstrap txs, reject-detection,
intra-block interleaving). The actual gate — replay a **real snapshot + a real settled-block range**
and assert `rejected == 0` — needs a snapshot + ImmutableDB on a box. Until it runs, the accept side
is **unproven on real Conway txs** (real witnesses, real value/asset conservation, real scripts).
This is the synthesize-soaks deliverable.

> **Status: §2a DONE — the runnable gate is built (`OracleReplayIT`); §2b is an operator run.**
> Execute on a box with a co-located bean snapshot + a dumped settled-block range:
>
> ```
> nix develop -c gradle :sentry-validator:test \
>   --tests "com.zw3rk.bean.sentry.validator.OracleReplayIT" \
>   -Dsentry.validator.oracle.snapshot=/path/to/snapshot \
>   -Dsentry.validator.oracle.blocks=/path/to/blocks-dir \
>   -Dsentry.validator.oracle.networkId=0
> ```
>
> (blocks dir = one raw block `.cbor` per file, zero-padded names so a lexical sort is chain order.)
> It prints `validated=/rejected=` and fails with the first offenders if any settled tx rejects —
> each is a validator bug to RCA. **Record the result here when run.**

## 3 — Protocol-parameter currency (one hole; the cost-model one is not dry-run-specific)

- **Cost models — NOT a dry-run gap (investigated, §3a closed).** `CekMachine.evaluateWithinBudget`
  uses a built-in `new CostModel()` (vendored variant E), and `ProtocolParams` carries no cost-model
  field — but the **node's** `Phase2Validator` uses the exact same default. So the dry-run's phase-2
  budget accounting **matches the node by construction** (both variant E; validated by the 999/999
  UPLC conformance), which is what the #76 oracle requires. `SnapshotLoader.loadProtocolParams`
  skipping field 15 is therefore harmless here. Making phase-2 cost-model-driven *from pparams* is a
  **project-wide** change (it would alter the node's phase-2 + the conformance baseline) needed only
  when an on-chain cost-model update diverges from variant E — out of scope for the dry-run, and it
  would flow into the dry-run for free via §3b's pparams re-pin once bean parameterizes phase-2.
- **No HF / governance tracking (the real §3 hole).** Pparams are pinned at the snapshot; an enacted
  `ParameterChange` or a hard fork is not reflected → stale-param verdicts after a change. Fix: track
  enacted governance (bean-index's `LedgerProjection` already folds it) and re-pin at the boundary.
  (A future on-chain cost-model change rides this same re-pin once phase-2 is pparams-driven.)

## 4 — Phase-1 is UTXO + UTXOW + value + fee + network (no DELEG/GOV) — and must stay so for now

`DryRunValidator` sets no `CertState`, so `LedgerValidator` uses the **carve-out**: a pool-registration
tx skips the ADA value-conservation check (it cannot tell a first registration from a re-registration
without registered-pool state), and other DELEG/GOV cert checks are deferred. Verdicts are sound for
the implemented rules.

> **Investigated — NOT a dry-run gap to fix now (§4 gated on the node's HE-B2.6).** The **node itself**
> defers the snapshot `CertState` seed (`node-app/DeferredRules` HE-B2.6: "without the CertState seed the
> carve-out is the default"), so the node also runs the carve-out. The dry-run with `certState = null`
> is therefore **node-consistent** — which is exactly what the #76 accept oracle requires. Seeding a
> `CertState` in the dry-run *ahead of the node* would make it **stricter than the node** and reject
> pool-reg txs the node accepts → the oracle would false-fail. The fold itself is trivial
> (`CertState.applyCertificates` per tx, rollback-aware like the UTxO journal); the hard + risk-bearing
> part is the snapshot seed (pre-snapshot pools/stake/DReps), and an EMPTY seed is *worse* than none
> (mis-detects pre-snapshot re-registrations → false-rejects). So: **adopt a seeded `CertState` in the
> dry-run only when the node lands HE-B2.6**, reusing the same snapshot seed, so the two stay
> consistent. Until then the carve-out is the correct, node-matching behaviour.

## 5 — Deployment + durability (`DryRunValidatorMain` built, not deployed)

- No nix service / systemd unit, no per-network snapshot provisioning on the idx box, no
  `sentry-validated` dir wired into the deploy `load.sh` cadence.
- **Restart = full re-bootstrap + re-apply** (in-memory offset; `SnapshotUtxoScan` rebuilds the LSM).
  Durable resume = reopen the persisted LSM (`LsmUtxoStore.open`) + a persisted block offset.
- **Verdict load is still batch.** Events got the real-time `ClickHouseSink`; `tx_validation_result`
  / `block_validation_result` still go JSONL → `load.sh`. A direct verdict→ClickHouse sink closes the
  lag.

## 6 — Signal quality: transient vs genuine rejects

Each captured tx is validated **once** (`CapturedTxFeed` marks it processed). A reject because the
UTxO is merely *behind* the tx ("input not found" during catch-up) is indistinguishable in the row
from a genuinely-invalid tx — yet only the latter is the marquee finding. Fix: re-validate recent
rejects as the tip advances, or defer validation until the tip passes the tx's expected inclusion
slot.

## 7 — Tech-debt: snapshot bootstrap+evolve exists three ways → migrate onto master's L2 substrate

node-app (`SnapshotUtxo`/`RawUtxoBootstrap`), bean-index (`SnapshotBootstrap`), and the new
`SnapshotUtxoScan`/`LiveLedgerState` each re-implement "scan a snapshot into an off-heap store +
evolve by blocks." ADR-0025 accepted this for now (no clean lower home at the time).

> **Resolution (investigated): the substrate is master's L2 work — do NOT extract a competing module
> now.** Master is actively building exactly this: `storage.LedgerHandle` (ADR-0023) — an *immutable*
> chain of `OverlayLayer` diffs over a settled `SettledStore`/`CompositeSettled` backing, with O(1)
> fork-duplicate (retain the handle) under the byte-leaf/settled-is-stable invariants — plus
> `node-app.UtxoBlockDiff` (the pure block→diff). That is the shared snapshot+evolve+rollback
> primitive all three consumers want; a parallel extraction in this branch would collide with that
> live refactor and duplicate it. **Plan:** once L2 stabilises, migrate `LiveLedgerState` onto
> `LedgerHandle` — which also *removes* its hand-rolled k-deep `BlockDiff` journal + `rollbackTo`
> (§1a), since handle-retention gives reorg/fork undo for free, and folds `SnapshotUtxoScan` into the
> `SettledStore` bootstrap. Tracked as the migration, not a fresh module.

---

**Bottom line.** The validator is correct and gated on a clean chain. The remaining work is
fork-correctness (§1), running the real accept soak (§2), and production hardening (§3–§7); §1 and §2
are the trust-gating items.
