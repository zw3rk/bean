# Restart "stuck on a fork": re-folding a snapshot past the candidate-freeze point (#37)

> Incident report, 2026-06-19. A cold restart of the live Preview producer wedged it on a minority
> fork. Root cause is the known **nonce-resumption** issue ([roadmap.md](../../roadmap.md) §9.1, issue
> #37). This documents the exact symptom, the diagnosis, and the test/fix plan, so we catch it in CI
> rather than in production.

## Symptom

After restarting the darwin-2 producer (to deploy an unrelated diagnostic, build `2538c65f`), the
node folds from its snapshot, reaches a slot, then **bans every peer** that offers the next canonical
block and the tip **freezes**:

```
[multipeer] peer <p> connected; following from Point(slot=115135364, hash=f8c4c011…)
[multipeer] peer <p> BANNED — invalid/non-linking header at slot 115135542
… (repeats for every peer; `behind` grows without bound)
```

Reproduced from two different snapshots, wedging at **different** slots:

| Snapshot base | epoch | wedges at slot |
|---|---|---|
| `snapshot-1329` | 1329 | **115135364** (bans at 115135542) |
| `dl1332/ledger/115073967` | **1331** (mislabeled) | **115084529** |

The data-dependent wedge slot rules out a simple off-by-one; it tracks the **η** the re-fold computes.

## Diagnosis — it is η (nonce) resumption, not headers/links per se

"non-linking" is the *consequence*, not the cause. Praos chain selection is η-dependent: with the
wrong epoch η, bean's VRF/header validation accepts a *different* block at a contested slot, so it
adopts a **minority fork**; thereafter the canonical chain's headers genuinely do not link to bean's
(forked) tip, so it bans the honest peers offering them.

Past an epoch's **candidate-freeze point** (~mid-epoch), the *next* epoch's η is the frozen
**candidate** nonce — accumulated from the blocks seen up to the freeze. bean's **live incremental
fold** accumulates this correctly and continuously (which is why `720cafa8` ran healthy for 9 h). A
**cold re-fold from a snapshot** recomputes η and diverges once it crosses the freeze point — so the
restart, not the code, exposes it. See [crypto/praos-nonce.md](../crypto/praos-nonce.md) and
[[nonce-resumption-bug]].

## Why no available snapshot recovers it

`snapshot-1329` and `dl1332` are both **before** the current epoch-1332 freeze point (~115128000), and
Mithril only publishes **epoch-boundary** snapshots. Any re-fold to the current tip (~115162xxx, past
the freeze) therefore crosses the divergence. **The producer cannot reach the tip until epoch 1333
starts** (a 1333-boundary snapshot + a tip briefly before 1333's own freeze) **or #37 is fixed.**

## Recovery recipe (verified 2026-06-19)

If the producer is already wedged, recover with a snapshot taken **past the wedge point**:

1. Download a fresh Mithril snapshot in-node: `BEAN_MAIN=com.zw3rk.bean.node.SnapshotMain
   <bundle>/bin/cardano-bean --network preview --db ~/bean/dl<N>`. Check its ledger slot
   (`ls ~/bean/dl<N>/ledger`) is **greater than the wedge slot** (Mithril lags the tip by only
   ~10k slots, so a fresh snapshot is often already past it — no need to wait for the next epoch).
2. **Clear the stale ChainDb**: `mv ~/bean/db/preview aside`. This is essential — the stale db's
   resume checkpoint points at an old slot (ledger ahead of chain → the same `non-linking` bans).
3. Restart with `--snapshot ~/bean/dl<N>/ledger/<slot>`. The node rebuilds a fresh ChainDb and
   follows from the snapshot point to the tip with **0 bans**.

(In this incident: `dl1333/ledger/115149360` > wedge 115135364; clean db/preview → recovered to tip.)

## Operational rule (until #37 is fixed)

**Do NOT cold-restart the producer mid-epoch past the candidate-freeze point.** It stays healthy on
the live fold indefinitely; a restart for *any* reason (deploy, crash) risks this wedge. Deploy
producer changes near an epoch boundary, or land #37 first.

## Root-cause hypothesis (#37 investigation, 2026-06-19)

The snapshot's nonces — including the frozen `candidate` — **are** loaded (`SnapshotLoader.loadNonces`
reads `evolving`/`candidate` from the headerState `PraosState`) and **are** seeded into each
`PeerHeaderValidator` (multi-peer path) / `HeaderMonitor` (single-peer). So it is *not* a missing
candidate. The decisive evidence is the recovery: a snapshot taken **past** the freeze point (candidate
already frozen in its `PraosState`) re-folds cleanly to the tip; snapshots **before** the freeze
(snapshot-1329, dl1332) diverge. That isolates the bug to the **candidate-freeze recomputation during
re-fold** — `PraosNonces.applyContribution`: `beforeFreeze = slot + stabilityWindow < firstSlotNextEpoch`
(`candidate' = evolved` before freeze, else keep). If `stabilityWindow` (Praos
`RandomnessStabilisationWindow`, ~`4k/f`) or the freeze condition is even slightly off, re-folding a
*before-freeze* snapshot freezes the candidate at the wrong slot → wrong next-epoch η → bean's VRF/header
check rejects the canonical chain → minority fork. A snapshot whose candidate is *already* frozen
side-steps the recomputation, which is exactly why the past-freeze recovery worked.

**Refined (numbers):** `stabilityWindow = 80k = 34560` slots (Preview k=432; both `HeaderMonitor` and
the multi-peer `PeerHeaderValidator` use this — verified equal). The 1333-candidate freeze =
`firstSlot1333 − 34560 = 115171200 − 34560 = 115136640`. The wedge (115135364) is just **before** it;
the recovery snapshot dl1333 (115149360) is **past** it **and in the tip's own epoch (1332)**. So the
true discriminator is **crossing an epoch boundary on re-fold**: a snapshot from a *prior* epoch
(snapshot-1329 = epoch 1329, 3 boundaries back; dl1332 = epoch 1331, 1 boundary back) must
re-accumulate `evolving`, freeze the candidate, and compute each crossed epoch's η = `candidate ⭒
lastEpochBlock` — and that **diverges from the live continuous accumulation**, so by the tip's epoch
bean's η is wrong and it rejects the canonical chain. A snapshot in the **tip's own epoch** crosses no
boundary, loads the correct η directly, and folds cleanly (this is precisely why dl1333 recovered).

**Next (fix):** reproduce the cross-boundary divergence in a replay test (fold a prior-epoch snapshot
across ≥1 boundary, compare the re-folded η at each boundary to the live/oracle η), then pin which of
`{evolving accumulation, candidate freeze at `firstSlot − 34560`, `tickEpoch` combine `candidate ⭒
lastEpochBlock`, `loadNonces` field mapping of epoch/lab/lastEpochBlock}` is off. The recovery
work-around (snapshot in the tip's epoch + clear `db/preview`) is the interim mitigation.

## Test + fix plan (user-requested +/- + regression)

- **Regression (the real prize):** extend `node-app/src/integrationTest/.../BeanSigmaDriftReplayIT`
  (it already seeds a snapshot + replays real on-chain blocks) to **fold across the candidate-freeze
  point** and assert (a) the re-folded η equals the live-accumulated η at the same slot, and (b) the
  fold **links and adopts** the real canonical chain (no `non-linking` ban). This is a CI gate that
  would have caught "stuck on a fork".
- **Positive:** a snapshot taken *after* the freeze re-folds to the tip cleanly (links the canonical
  chain).
- **Negative:** a snapshot taken *before* the freeze, folded past it, currently diverges — assert the
  *fixed* behaviour (matches live η) once #37 lands; until then this test pins the bug.
- **Fix = #37:** correct η resumption from a mid-epoch snapshot — reconstruct the candidate nonce
  state (not just the boundary η) from the snapshot's `PraosState`/headerState so the re-fold matches
  the continuous accumulation. See [[nonce-resumption-bug]].

Recorded in memory: [[restart-stuck-on-fork]].
