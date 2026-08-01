---
type: Research
title: "Leios: the Gate B park cascade and the private-fork ban wedge"
date: 2026-08-01
---

# Leios — why the Musashi producer keeps ending up on a private fork

Consolidated from three independent RCA passes (rule 11) over
`darwin-2:~/bean/leios/node.log` (1.38 M lines, 2026-07-28 → 08-01) and the source
at `f4e4288b1`. Bundle `cardano-bean-efdb9be7b`; working tree is byte-identical to
what ran for every file named below.

**There are two separate defects, and conflating them is what made this recur.**
A *fork factory* (Gate B enforce park pins the tip while the forge keeps
appending) and a *fork trap* (on the next boot, every peer offering a common
ancestor below bean's own tip is permanently banned). Neither one alone strands
the node; together they are a ratchet.

## Boot map

| boot | start | chain store at open | parks | `sink apply FAILED` | intersect bans |
|---|---|---|---|---|---|
| A | 07-28 22:32 | empty (genesis) | 0 | 0 | 0 |
| B | 07-31 02:58 | blk →90677, slot 2627899 | 0 | 0 | 0 |
| C | 07-31 02:59 | blk →90678, slot 2627964 | 0 | 0 | **31** |
| D | 07-31 03:20 | empty (operator wipe) | **22,209** | **8,341** | 20 |
| E | 07-31 22:25 | blk →93088, slot 2685226 | 0 | 0 | **14** |
| F | 08-01 05:35 | empty (operator wipe) | 0 | 0 | 0 |

Boots C and E are the terminal wedges. Both resume onto a non-empty store, ban
every peer within seconds, and never recover without an operator db wipe.

## Defect 1 — the fork trap (why it cannot self-heal)

On the snapshot-less from-genesis path the per-peer validator seed is bean's
**volatile, rollback-able, possibly self-forged** chain tip at boot:

```
FullNodeMain.java:3322-3324   seedPoint = chainDb.tip()…      ← volatile tip
FullNodeMain.java:3547        … seedPoint  → MultiPeerFollower.fallbackStart (fixed for the process)
```

Then, per peer:

```
MultiPeerFollower.java:3511-3521   if (anchor.blockNo() < seedBlock.blockNo()) return false;
MultiPeerFollower.java:3447-3453   on false → registry.ban(peer) + "is not on our chain"
```

So the effective rule is **intersection strictly below the boot tip ⇒ fragment
refused + peer banned for the process lifetime** (the ban set is in-memory with no
TTL, `CandidateRegistry.java:103-107`; it does not survive a restart, and the sole
`unban` call site is the #77 header fail-open at `MultiPeerFollower.java:3800`,
which this path never reaches). `ban()` **exempts trusted peers** — the trust
anchor is never added to the banned set — but its fragment is still refused at
`:3452`, so the exemption buys nothing here.

**This does not mean a below-seed anchor proves bean is wrong.** It proves only
that the peer selected an older point that bean itself offered; a stale, divergent
or malicious peer can do the same, and `recentCheckpoints` uses exponentially
increasing offsets (`ChainDb.java:1103`), so honest-but-lagging peers land there
routinely. The defect is the *response* (permanent refusal with no path back), not
the observation.

Confirmed by arithmetic on two independent boots:

- **C**: reloaded block 90678; all 31 bans quote `Point(slot=2627899, hash=f47976df…)`
  = block **90677**, its parent. 90677 < 90678 ⇒ `:3519`.
- **E**: reloaded block 93088 @ 2685226, forged 93089/93090 on a 3.6 h-stale parent
  *before the follower was constructed*, then banned 11 distinct peers on the
  identical `Point(slot=2685226, hash=d53a4335…)` = its own tip−2. Fork depth at
  ban time: **2 blocks**. `churn: +0 -7 → following 0 peer(s)`.

`fast-restart-rca.md:260-274` states the invariant this violates: on the snapshot
path the seed is the #78 nonce checkpoint at the **settled** tip, "a durable,
never-rolled-back point", so any legitimate (< k) reorg is above it and
fast-forwardable. The from-genesis path uses the volatile tip, so the documented
precondition simply does not hold.

**Every recovery gate degenerates once the bans land**, because they all read
`registry.candidateTips()`, which is then empty:

| gate | why it did not fire |
|---|---|
| `--forge-veto-ahead-fork enforce` | `ForgeSyncGate.java:381-397` — `if (delivered == null) return false`, fail-open. `lastNetworkDelivery` is null for the whole boot window and is nulled by every `forceReconnectAll` (`MultiPeerFollower.java:1949,1983`). Shipped and inert. |
| `--abandon-equal-height-fork` (#171) | `MultiPeerSelection.java:109-160` needs non-empty `candidateTips` **and** `bestView.blockNo() == ourTip.blockNo()`. A node ahead or with no candidates is never rescued. |
| legacy `TIP_TOO_STALE` / `ON_WORSE_FORK` | `ForgeSyncGate.java:707-745`, `:340-349`, `:186-189` — all fail open on `best == null`. This is why 93089 was forged on a 12,862-slot-stale parent. |
| Fix 1 `staleForkReanchor` | flag not set on the live cmdline; and `MultiPeerFollower.java:4052-4055` requires `lastNetworkDelivery != null`. |
| `failOpenOrBan` quorum | header-extend path only (`:3781-3823`); neither the intersect ban nor the Gate B park reaches it. |

No relay feedback loop: `RelayUpstreamClient` is serve/push only, and the live log
shows `by-path in=18 out=0`. The relay's role was the opposite — it *published*
the fork, which is why peers return bean's own block as the intersection.

## Defect 2 — the fork factory (Gate B enforce park)

`EbFoldingBlockSink.parkOrFallback:518-536` throws `LeiosCertRbParkedException`,
which lands inside the guarded apply loop (`ReorgCoordinator.java:135-174`) and
rolls chain+sinks back — 8,341 rollbacks. Meanwhile the forge appends straight to
`ChainDb` with no sink (`ReorgCoordinator.java:107-113`, WP11). Chain =
network prefix + bean's own blocks. That is the private fork.

**The park→MONITOR fallback works as designed — the defect is aggregate cost, not
a single stuck block.** Measured over boot D: **403 distinct cert-block hashes**
parked and **401 fallbacks** fired, i.e. roughly one fallback per CertRB, and the
tracker correctly survives reconnects (top hashes park 176 / 130 / 124 times
before their window expires). In the final 60 minutes the node processed **12
distinct cert blocks with 12 fallbacks**. So the tip advanced at ~1 CertRB per
120 s window while the network ran orders of magnitude faster — 403 × ~120 s ≈
**13.4 h of an 18.7 h run**. The node can never converge, but it is not frozen on
one block.

*(An earlier revision of this document claimed the tip was "pinned at 2685226 for
3.5 h". That is wrong and was corrected by the measurement above; the same slots
recurring in the log — 2682205, 2682262, 2682278, 2682295 alongside 2685004-2685251
— are the rollback re-presenting older CertRBs, i.e. oscillation, not a freeze.)*

Chain *selection* worked throughout (64-block runs were selected); the **apply**
was vetoed. The peer is not banned for this — `adoption error (reconnecting)` —
so it loops forever.

### Why Gate B rejected: a confirmed code divergence

`LeiosEbValidatingGate.computeVerdict` (`:169`) is a bare loop over the closure.
Its Javadoc (`:45-47`) claims it mirrors `LeiosEbApplicator#applyEb`. **It does
not** — the production applicator carries a work-reuse set and skips
already-validated transactions:

```
consensus/.../leios/LeiosEbApplicator.java:86
    if (reuse.seen(ref.txHash())) continue;  // already validated in an earlier EB
network-protocols/.../leios/LeiosSeenTxSet.java:25-28
    "…skip re-validating them when the same transactions reappear in a later certified EB"
```

Linear Leios has a ~30-slot announce→certify gap, so consecutive EBs are built
from overlapping mempools and re-reference is the **expected** case — that is why
`LeiosSeenTxSet` exists. When EB k+1 re-references a tx `T` that EB k already
folded, `T`'s input is a `Tombstone`; `LedgerHandleTxApplier.viewOf:127-129` maps
a tombstone to `Optional.empty()`; `LedgerValidator.java:939` raises exactly
`input not found in UTxO: <predecessor>#0` — the observed string, index `#0`,
402/402 times.

The twin defect on the fold side: `UtxoBlockDiff.applyEndorserTx:148` has no
seen-set either, so re-applying `T` writes `Present` for its outputs into a newer
layer, **shadowing an older Tombstone and resurrecting an already-spent output**.

**Framing correction.** `LeiosEbApplicator` is *not* the live production apply
path — the live fold goes through `UtxoBlockDiff`, which also lacks reuse
handling. So this is **not** two production paths disagreeing with each other; it
is both of them diverging from the CIP-0164 reuse model that `LeiosEbApplicator`
implements and `LeiosSeenTxSet.java:23` documents. That makes it a production
*integration* gap against the protocol model.

Ranked **PLAUSIBLE, not demonstrated** as the seed: the closure bytes for EB
`f0b58d99e91d` are gone (the db was wiped twice), so nothing shows the missing
input belonged to a re-referenced tx rather than a genuinely absent one. The code
divergence itself is confirmed; its role in *this* incident is not.

### Three further confirmed holes found on the way

1. **Gate B and the fold use different decoders.** Gate: `DijkstraTx.decodeTransaction`
   (rejects arity ∉ {3,4} and the 4-element `is_valid=false` form,
   `ledger-dijkstra/.../DijkstraTx.java:132-150`), and the throw is **silently
   swallowed** at `LeiosEbValidatingGate.java:185-191`. Fold:
   `ConwayTx.decodeTransaction`, which honours `is_valid=false` (collateral spend +
   collateral-return). So such a payload is *applied by the fold and skipped by the
   gate*. Not this seed (collateral-return is at index `|outputs|`, and all missing
   indices are `#0`), but a live false-reject source.
2. **The closure is resolved by slot only; the certified EB hash is never checked**
   at the fold point (`EbFoldingBlockSink.obtainClosure:441-445` →
   `LeiosRelayStore.txsForSlot:167-177`), while `LeiosEbFollower.fetchClosure:225`
   *does* hash-verify. A hash-keyed resolver exists and is unused
   (`LeiosProducerService.ebTxsForEbHash:598`).
3. **The verdict memo is keyed on EB hash alone** (`LeiosEbValidatingGate.java:115`,
   `validate:139-143`) with nothing about the base state. A `PARK` computed against
   a wrong base is served for up to `MEMO_RETENTION_SLOTS = 4320`, including after a
   reorg onto a fork where the EB *would* validate. This is the cascade's ratchet.
4. **Settled replay folds certified EBs entirely ungated**: `EbFoldingBlockSink`
   never overrides `applyDecoded`, so `BlockSink.java:61-63` routes the boot
   `ParallelSettledReplay` to the 3-arg pass-through at `:390-392`.

## The cascade (confirmed independently of which seed is right)

Once one certified EB folds body-only its txs never reach the UTxO, so every later
EB spending them false-rejects:

- rejected-EB announce-slot gaps: 247 → 239 → 851 → then dense (mode 11–57 slots)
- `[mempool] REVALIDATE … dropped=0` with size climbing 878 → 2261 after the seed
- `input spent on-chain` observations fall 12.7 % → 1.8 % of lines

## Refuted — do not re-raise these

- **"The catch-up→live transition seeds it."** REFUTED. The preceding 52 h run sat
  at the live tip with the same enforce flag and produced **zero** parks, and boot D
  itself sat at the tip (`behind wall-clock 3s`) for ~17 min before the first park.
- **"The `durableSettledFrontier` skip explains 0-then-98 %."** RULED OUT
  structurally: the frontier is `lsm::highestFlushedSlot`, bounded by the ChainDb
  *durable* tip (`MultiForkUtxoSink.persistUpTo:310-329`), hence always strictly
  below the applied point — `point.slot() <= frontier` is never true on a forward
  apply. Gate B ran on every CertRB in both phases.
- **"`liveBase` lags the fold or is the wrong fork under reorg."** RULED OUT. The
  eager per-candidate ledger was removed from the follow path
  (`MultiPeerFollower.java:892-897`), so `forks.selected() == forks.handle("main")`
  always, and the gate is consulted before `delegate.applyBlock` on the fork being
  extended.
- **"The network certified them at τ=3/4, so the EBs are valid."** NOT a valid
  argument on this net: Musashi uses a `trustNoVerify` cert and bean's own vote path
  (`LeiosProducerService`) performs no phase-1 validation — bean itself voted for EB
  `f0b58d99e91d` at slot 2642935 and then refused it at 2642962. Certification
  proves *availability*, not validity.

## Latent, not causal here

- `ReorgCoordinator.java:159` ignores the return of `chainDb.rollbackTo`, which
  returns false when the target is outside the volatile fragment or exceeds k
  (`ChainDb.java:774-811`) — the log then prints a rollback that did not happen.
- `healUnappliedLocalBlocks` (`:119`) and `sink.rollbackTo` (`:121`) sit **outside**
  the try at `:131`. All 8,341 stack traces top out at `:135`, none at `:220`, so
  this did not fire — but it is a real atomicity gap.
- The 18 `#78 FOLD TRUNCATED` bans are consistent with a TOCTOU against the
  rollback storm (`ChainDb.next` walks by block number, sampling
  `immutable.tipNumber()` per call) — all 18 fall inside boot D's storm window.
  Not reproduced.
- The `:3450` log message collapses four distinct `false` returns into one string
  ("not the fallback-start and absent from the chain store"), which actively
  misdirects: in boots C/E the anchor **was** on our chain.

## Open

- Which of "no seen-set" vs "closure resolved by slot only" actually fired at slot
  2642932. Both produce exactly one missing `#0` per EB. The closure bytes are gone.
- Why the seed fired at that CertRB and not during the ~2,000 certified EBs bean
  accepted earlier in the same run. No explanation; the obvious triggers were tested
  and rejected (above).

Plan of record: [lode/plan/leios-fork-recovery.md](../../plan/leios-fork-recovery.md).
