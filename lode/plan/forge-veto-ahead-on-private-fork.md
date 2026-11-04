---
type: Plan
title: "Forge-veto when AHEAD on a private fork (leios-512 fix #1)"
---

# Forge-veto when AHEAD on a private fork

**Fixes:** the ranked-#1 fix from
[../research/consensus/2026-07-21-leios-512-block-fork-rca.md](../research/consensus/2026-07-21-leios-512-block-fork-rca.md).
Every existing forge/fork-choice gate **fails open when bean is AHEAD**, so once bean pulls ahead on a
private fork it forges deeper without limit (→ the ~512-block leios fork → genesis resync). This adds
the missing floor: **stop forging when bean is ahead AND a sustained delivery-drought proves the
network is producing a competing chain bean can't adopt.**

> **E53 amendment (2026-11-04).** The time-only predicate below fired on natural ≥160 s gaps (7 vetoes
> in 4.5 days on magic-164, 0 real forks) and on a mid-adoption race (the tip read before the delivery
> stamp, so the network's block counted as a self-forge). `selfForged` is now `ChainDb.appendCount()`
> since the stamp, and `ForgeSyncGate.classifyDrought` sets the bar: a competing peer chain that
> advanced ≥2 blocks in the drought, or no peer tip above the stamp height (frozen follow — the
> leios-512 trigger), keeps 7 expected blocks; peers holding our own blocks with no competing chain
> (the natural gap) need the blind tail of 12. The PARTITION reconnect and the partition-veto
> anchor use the same bars; the anchor holds strong evidence until the next delivery.
> Tests: `Regression_E53_ahead_fork_veto_needs_fork_evidence`.

## Design

### The predicate (reuses existing, proven state — no new math)

The drought detector already exists in `MultiPeerFollower` and already **excludes self-forges** (the
whole point of the #28 fix):

- `NetworkDeliveryStamp(long atMillis, long tipBlockNo)` (`MultiPeerFollower.java:986`) — stamped ONLY
  on a genuine peer-fetched adoption (`:3690`), never by a self-forged append (`:978-984`). Read via
  package-visible `lastNetworkDeliveryStamp()` (`:997`).
- `networkPartitionSuspected(droughtMillis, selfForgedInDrought, activeSlotsPerSecond)`
  (`:2842`, pure, package-visible) — fires when the expected-but-unseen network blocks cross
  `QUIET_IMPLAUSIBLE_EXPECTED_BLOCKS = 7.0` (`:2807`) — a zero-delivery window at that size is ~e⁻⁷.
- `activeSlotsPerSecond` = 0.05 on all live nets (`FullNodeMain.java:3326-3328`).

New pure predicate in `ForgeSyncGate`:

```java
static boolean aheadOnPrivateFork(
    long ourBlockNo, long bestCandidateBlockNo,
    MultiPeerFollower.NetworkDeliveryStamp delivered, long nowMillis, double activeSlotsPerSecond) {
  if (delivered == null) return false;                 // no baseline yet ⇒ fail open
  if (ourBlockNo < bestCandidateBlockNo) return false; // not ahead ⇒ existing BEHIND/WORSE gates cover it
  long droughtMillis = nowMillis - delivered.atMillis();
  long selfForgedInDrought = ourBlockNo - delivered.tipBlockNo();
  return MultiPeerFollower.networkPartitionSuspected(droughtMillis, selfForgedInDrought, activeSlotsPerSecond);
}
```

### Why it is safe (false-positive separation, proven live)

`lastNetworkDelivery` restamps on **any** peer-delivered adoption — including the next honestly-forged
network block landing on bean's tip. So in the legitimate "forged a block the network will adopt" case
the drought clock restarts ~every block interval and can never accumulate the ≥7-block deficit. Only a
genuine partition (0 peer deliveries across many block intervals while bean's own forges advance the
tip) crosses the bar. Observed live twice on leios/Musashi (`MultiPeerFollower.java:1750-1751`).

### Why *stopping* forging is the whole fix (no new chain-selection)

The veto only makes bean **stop advancing** its private tip. bean's tip then freezes, the network
out-grows it, and the **existing** longest-chain `onBestValidatedChain` reorgs bean back once canonical
is longer. No new selection logic; minimal blast radius.

### Known limitation (documented; latch is a follow-up)

The drought watchdog itself resets `lastNetworkDelivery` on its reconnect (`MultiPeerFollower.java:1783`),
so a veto reading the same stamp is a **recurring ~150–200 s brake, not a hard latch**. It still *bounds*
the fork to ~7 blocks/cycle — far inside k=2160, so the reorg always recovers **without a genesis
resync**. That is sufficient to prevent the catastrophic 512-block fork. A hard latch (veto-owned
"rejoined-canonical" state) is a deliberate follow-up, calibrated from MONITOR telemetry first.

### Rollout — own flag, default OFF, MONITOR→ENFORCE

A **new, independent** rollout mode (do NOT fold into the existing `--forge-veto`, whose legacy skips
are active in OFF — that would ship this ON). Reuse the `NodeConfig.ForgeVetoMode` enum type:

- `--forge-veto-ahead-fork off|monitor|enforce`, env `BEAN_FORGE_VETO_AHEAD_FORK`, **default OFF**.
- **OFF**: predicate not evaluated — zero behaviour change.
- **MONITOR**: evaluate + log `⚒️ [ahead-fork-veto MONITOR] would skip slot N: ahead on private fork
  (drought Ns, self-forged M)` and **still forge** — pure calibration telemetry.
- **ENFORCE**: log `⚒️ not leading slot N: ahead on a private fork …` and **skip** (return false).

## Exact changes

1. `NodeConfig.java` — add `ForgeVetoMode aheadForkVetoMode` (default `parse(getenv("BEAN_FORGE_VETO_AHEAD_FORK"))`,
   `:370` neighbourhood) + CLI `--forge-veto-ahead-fork` (`:507` neighbourhood). Reuse `ForgeVetoMode` (`:158-175`).
2. `ForgeSyncGate.java` — add the pure `aheadOnPrivateFork(...)` predicate (near `behindNetworkByHeight`
   `:339`) + a `LegacySkip.AHEAD_ON_PRIVATE_FORK` constant (`:374-396`) OR a dedicated boolean return
   (predicate stays independent of `legacyForgeSkip` so its callers/tests are untouched).
3. `MultiPeerFollower.java` — no change (`lastNetworkDeliveryStamp()` + `networkPartitionSuspected` are
   already package-visible). Expose `activeSlotsPerSecond` if not already reachable (it's threaded from
   `FullNodeMain`).
4. `FullNodeMain.java:2524-2536` — add a supplier `() -> follower.lastNetworkDeliveryStamp()` (mirror
   the `bestCandidateBlockNo`/`bestCandidateView` suppliers) + thread the `activeSlotsPerSecond` double
   (`:3326-3328`) into `ProducerWiring.startBlockProducer`.
5. `ProducerWiring.java` `mayForge` (`:717-831`) — after the legacy-skip block, gated on
   `aheadForkVetoMode != OFF`: compute `aheadOnPrivateFork(...)`; ENFORCE → log + `return false`;
   MONITOR → log-would-skip + continue. Throttle the log via the existing `dueForSyncWarn`/
   `lastSyncWarnSlot` pattern (`:783-831`).

## Test matrix (TDD — red first)

Unit (`ForgeSyncGateTest` / new `ForgeVetoAheadTest`), pure — mirror `Regression_143`'s `view()`/`cand()`
builders and a fixed `now`:

- **Positive (veto):** ahead (`ourBlockNo > bestCandidateBlockNo`) + a stamp old enough that
  `networkPartitionSuspected` is true (drought ≫ 7/activeSlots) → `aheadOnPrivateFork == true`.
- **Negative (no veto), legitimately ahead:** ahead but a **fresh** stamp (drought < 1 block) →
  `false`. And ahead with `selfForgedInDrought < 1` → `false`.
- **Negative, behind:** `ourBlockNo < bestCandidateBlockNo` → `false` (existing gates own that case).
- **Negative, no baseline:** `delivered == null` → `false` (fail-open).
- **Density scaling:** at `activeSlotsPerSecond = 0.05`, assert the fire point ≈ `(7 + selfForged)/0.05`
  seconds (reuses the live constant).

Regression (`Regression_leios512_forge_veto_ahead_on_private_fork.java`, rule 9) — reproduce the incident
signature with concrete numbers from `node.log`: bean ahead by ~7+ blocks, 0 network deliveries for
~200 s at f=0.05 → predicate true; assert MONITOR logs / ENFORCE skips, and OFF is inert.

Mode contract (mirror `Regression_142`): OFF inert, MONITOR non-blocking-log, ENFORCE skips.

## Verification

`nix develop -c gradle :node-app:test --tests "*ForgeSyncGate*" --tests "*ForgeVetoAhead*" --tests "*Regression_leios512*"`
green; full `:node-app:test` green; `make verify-rules`. Then ship **MONITOR** to the leios producer,
watch `[ahead-fork-veto MONITOR] would skip` vs real forge outcomes for a flood window, then flip ENFORCE.
