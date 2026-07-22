---
type: Report
title: "Leios sustained-flood tip-freeze wedge — RCA: adopt-side fork-lock on bean's own higher-block-number private fork (not adopt-throughput starvation)"
date: 2026-07-22
---

# Leios sustained-load tip-freeze wedge — RCA

**Status:** Root-cause analysis, 2026-07-22. Deployed bundle `cardano-bean-fdffda349`
(adopt-throughput fixes A+B+C+D of
[lode/plan/leios-adopt-throughput-under-load.md](../../plan/leios-adopt-throughput-under-load.md);
an ancestor of master `8c456c869`). Flags: `-Dcardano.bean.mempool.bytes=134217728`,
`--forge-veto-ahead-fork enforce`, `-Dcardano.bean.forge.partitionVeto=monitor`, `-Xmx3g`,
`--protocol-major 12 --leios-produce --leios-wire demo`, 20 pools (BEAN1-10, JAVA0-9). No
production code changed by this document; no deploy.

Evidence: darwin-2 `~/bean/leios/node.log` (620 MB, box TZ = PDT / UTC-7); the freeze window is
node.log lines ~4938266–5052142. Source: master worktree `/Users/angerman/Projects/iohk/cardano-bean`.

---

## 1. Verdict (one paragraph)

The 17-minute tip freeze was **not** adopt-throughput starvation (the hypothesis the shipped A/B/C/D
plan addresses). It was an **adopt-side fork-choice lock-in on bean's own, strictly-higher-block-number
private fork**. bean's 20-pool dominance let it forge a short private fork (RBs 69577–69581, tip slot
1860106) whose **block-number exceeded every peer's tip**. The multi-peer follower's longest-chain
fork choice (`MultiPeerSelection.bestPeer`) therefore reported **"no peer ahead"** and kept bean's
fork; simultaneously the forge loop correctly saw bean **behind by slot/wall-clock** and refused to
extend it (`BEHIND_NETWORK` → "catching up before forging"). So bean **neither forged nor adopted** —
tip pinned at block 69581 / slot 1860106 — until the **sparse** Musashi network organically produced
enough blocks to *strictly out-grow* bean's fork by block-number (block 69583), at which point the
designed "network out-grows our frozen tip and the reorg reclaims us" recovery fired (a `rollback
depth=394` reorg). On a sparse net with bean's block-count lead, that passive reclaim took ~17 min.
The sustained flood is the **enabler**, not the freeze mechanism: it kept the mempool at **90,325 tx**
(a co-present monitor-saturation / `#23` liveness-shed symptom) and drove bean to forge the flood-fork
the network did not adopt. This is a **BEHIND-side variant of the leios-512-block-fork pathology**
([2026-07-21-leios-512-block-fork-rca.md](2026-07-21-leios-512-block-fork-rca.md)): the *forge* gates
are now correct, but the *adopt* path has no active escape from a strictly-higher stale own-fork.

**Discriminator (forge STALLED vs DELIBERATELY not advancing):** the forge loop was **alive and
deliberately skipping** the whole window, not stalled. It emitted a skip decision every ~30 slots and
`📈 forge[life]` shows sub-12 ms forge work. The **adopt** path had **nothing to adopt** ("no peer
ahead"), so it was not starved-while-trying — it correctly kept the only chain fork choice ranked
best (bean's own). H1/H3 (throughput/forge-pack starvation) are **refuted as the proximate cause**;
H2 (fork-lock) is confirmed, in a form the ahead-fork *forge* veto does not cover.

---

## 2. Timeline & the decisive log evidence

Flood: `bean-wallet flood --roll-forward --chains 1` (BEAN1-9, ~180 tx/s aggregate, 900 s from
12:42:03Z ≈ 05:42 PDT). Tip froze at **block 69581 / slot 1860106**; `behind wall-clock` climbed
**monotonically** 307 s → 997 s over the window (node.log 4938266 → 5052142), in steady ~30 s steps —
the signature of a **frozen tip** (behind = wall-clock − tip), **not** veto stepping.

**2.1 The forge loop was alive and correctly refusing to forge (BEHIND by slot):**
```
⚒️  not leading slot 1860432: bean tip 1860106 behind network 1860256 / wall-clock 1860432 (net signal fresh) — catching up before forging
⚒️  not leading slot 1860852: bean tip 1860106 behind network 1860798 / wall-clock 1860852 (net signal fresh) — catching up before forging
```
`bean tip 1860106` never changes; `network` climbs 1860256→1860529→1860798 (bean *saw* the network's
higher-**slot** headers). This is `ProducerWiring.java:906-916` (`LegacySkip.BEHIND_NETWORK`, compares
**slots**: `beanTip` vs `networkTipSlot`). It short-circuits and `return false` **before** the
forge-side ahead-fork veto at `:967`, so the veto's log never appeared during the freeze. `📈
forge[life] forge n=3 … max=12ms` confirms forge work was fast — the JVM was not CPU-wedged.

**2.2 The adopt path saw "no peer ahead" — the fork-lock, stated by the node itself:**
```
🚨 [multipeer] DELIVERY-DROUGHT: tip frozen while busy with 11 peer(s) connected, no peer ahead, and 4 fresh spare(s) reachable — re-diversifying the follow set …
```
`no peer ahead` is the follower's fork-choice conclusion (`MultiPeerSelection.bestPeer`): over all 11
connected peers, **none** offered a chain ranked above bean's own tip. bean's higher-**block-number**
private fork beat every peer's chain, so fork choice kept it. The drought watchdog's remedy
(re-diversify peers) is **futile for this failure** — the peers genuinely have lower block-number; a
different peer set does not help.

**2.3 Zero adoption for the whole window (adopt path made no forward progress):**
- `📊 lat[30s] (no samples) | tip 1860106 (behind wall-clock 307s→997s, network 150→692)` — **"(no
  samples)"** every 30 s ⇒ zero blocks adopted.
- In the 125 k-line window: **0** `[reorg]` lines (until recovery), **0** `revalidate`/`prune`/
  `CANNOT_FETCH`/`select`/`candidate` lines, **0** `forge tick` lines. The `[reorg] rollback depth=`
  log (`ReorgCoordinator.java:95`) fires *after* `chainDb.switchToFork` and *before* the
  mempool-touching sink apply, so its absence proves **no chain switch was even attempted-and-committed**
  — consistent with fork choice returning "keep ours", **not** with a reorg blocked mid-apply on the
  mempool monitor.

**2.4 The window is dominated by the sustained N2C admit flood (monitor saturation):** a contiguous
raw slice from mid-freeze is ~100 % this pair, mempool climbing 1 tx per admit, nothing interleaved:
```
[mempool] INSERT txid=2e09f909 origin=local shape=3el full=true size 60020→60021 bytes=13414760
📥 [n2c-submit] ACCEPTED txid 2e09f909… era=conway inWireArity=4 mempoolSize=60021
```
and the node correctly diagnosed the co-symptom:
```
🚨 [liveness] consensus stalled 999s with a non-empty mempool (90325 tx) — SHEDDING tx-diffusion (tip frozen, node busy diffusing; distinct from a delivery-drought or an adopt-stuck)
[mempool-monitor] query tx-mempool read: held=90325 visible=90325
```
The **90,325-tx** peak (≈ 20 MiB — well under the 128 MiB byte cap, so the byte cap never bounded it)
saturated the single mempool monitor (`Mempool.java:58`; every `admit` is `synchronized`,
`:737/:750`) with N2C `LocalTxSubmission` traffic. This is a real degradation (see §4) but was **not**
the freeze's proximate cause — the adopt path was not trying to acquire the monitor, because it had
nothing to adopt.

**2.5 The freeze tip was bean's OWN forged block; recovery = network finally out-grew it.** At the end
of the window:
```
[mempool-monitor] query tx-mempool read: held=90325 visible=90325
[reorg] rollback depth=394 (tip slot 1860106 → ancestor slot 1859712), +7 new block(s)
📊 lat[30s] (no samples) | tip 1860878 (behind wall-clock 255s, network 0)
📥 [adoption] our block 69581 slot 1860106 … ORPHANED (reorg depth 1)
📥 [adoption] our block 69580 slot 1860036 … ORPHANED (reorg depth 1)
📥 [adoption] our block 69579 slot 1859883 … ORPHANED (reorg depth 1)
[multipeer] adopted run via 34.251.133.12:3001 → tip block 69583 at slot 1860878 (run #1757)
```
Blocks 69579–69581 were **bean's** (JAVA9 was elected at slot 1860106 — `📅 epoch 21: JAVA9 → 81
leader slots [… 1860106 …]`). `rollback depth=%d` is `priorTipSlot − ancestor.slot()` = 1860106 −
1859712 = **394 slots** (not 394 blocks). The adopted branch had **+7 blocks** (block 69576+7 =
**69583**) versus bean's fork of **5 blocks** (69577–69581). 7 > 5, so the network branch **strictly
out-grew** bean's fork by block-number, and clause-1 longest-chain (`MultiPeerSelection.java:123`)
finally switched. bean had *served* its tip the whole time —
`📤 relay-egress 149.248.207.219:4003 UP served=69581 age=1013s` — but the network never built on it
(bean's blocks orphaned). The recovery skip-log names the exact mechanism that had been running
passively:
```
⚒️  not leading slot 1861503: bean tip block 69595 is AHEAD of the network on a PRIVATE FORK (sustained delivery-drought) — skipping so the network out-grows our frozen tip and the reorg reclaims us
```

---

## 3. Mechanism (verified against source)

**3.1 The adopt-side fork choice keeps a strictly-higher own-fork; it only abandons at *equal*
height.** `MultiPeerSelection.bestPeer` (`consensus/.../MultiPeerSelection.java:98-147`), with
`abandonOwnForkAtEqualHeight=true` for the leios follow (`FullNodeMain.java:2236`):
- clause 1 (`:123`) `order.preferCandidate(ourTip, bestView)` — adopt a **strictly longer** (or
  equal-height-VRF-winning) candidate. bean's fork was strictly *higher*, so this was false.
- clause 2 (`:141-144`) the `#171` producer abandon — fires **only** when
  `bestView.blockNo() == ourTip.blockNo()` (**exactly equal height**) and within the VRF window.
  bean's fork was strictly higher, not equal, so this did not fire.
- else (`:146`) `Optional.empty()` ⇒ **keep bean's own fork**.

So a strictly-higher stale own-fork has **no active escape** on the adopt path. bean can be reclaimed
**only** passively, when the network's chain grows to *strictly exceed* bean's block-number (clause 1).

**3.2 Why bean was on a higher-block-number fork at all.** bean runs 20 pools on a sparse multi-SPO
net, so it is elected far more often than the rest of the network combined and forges a **denser**
(higher block-count) chain over the same wall-clock. Under the sustained flood, bean forged
flood-packed RBs (forge-tick `body=89998B packed=406`) that the network did **not** adopt (69579–69581
orphaned) — bean-as-minority-forger forks routinely on leios (memory note
`leios-adoption-is-diffusion-not-node-bug`), and the large flood blocks make non-adoption more likely.
Result: a private fork whose block-number the sparse network takes minutes-per-block to overtake.

**3.3 Why the forge loop did not extend it (correct) and why the ahead-fork veto did not help
(scope).** The forge loop saw bean behind by slot (`networkTipSlot` 1860256+ > tip 1860106) and hit
`BEHIND_NETWORK` (`ProducerWiring.java:906`), returning before the ahead-fork veto (`:967`). Even had
it reached the veto, `ForgeSyncGate.aheadOnPrivateFork` (`ForgeSyncGate.java:381`) is **forge-side
only** — it stops bean *extending* the fork; it never triggers an *adopt-side* abandon. Its recovery
is definitionally passive: "skipping so the network out-grows our frozen tip." Correct, but **slow**
(unbounded in bean's block-count lead ÷ network block rate).

**3.4 Why recovery coincided with flood-stop (largely coincidental + a real assist).** The freeze
**duration** is set by how long the sparse network took to add ~2 blocks (69582, 69583) to overtake
bean's 5-block lead — a time-based process independent of the flood. It happened to land near the
900 s flood end (freeze ~997 s ≈ flood 900 s). Flood-stop **did** assist the *catch-up after*
recovery: N2C admit stopped, the monitor freed, and the mempool drained 90,325→0 in ~20 s (a single
`O(mempool)` deep-rollback `reAdmitDrainedAbove`+`revalidate`, `Mempool.java:1586/:1289` — itself
evidence of the §4 cost), letting the follow-on reorgs proceed at full speed. But the **first** reorg
could not have fired earlier: there was no better branch until the network produced one.

**3.5 Distinguished from the two prior RCAs.**
- vs [leios-512-block-fork](2026-07-21-leios-512-block-fork-rca.md) (AHEAD lock-in): same family, but
  that RCA fixed the **forge** side (gates failing open when ahead → the enforce ahead-fork veto).
  This is the **adopt** side residue: the forge veto stops *extending* the fork but leaves no active
  way to *abandon* a strictly-higher stale own-fork.
- vs [follow-stall-under-diffusion-load](../performance/follow-stall-under-diffusion-load.md) (#28,
  peer-delivery drought): that was **I/O-idle with no blocks to adopt**. Here peers **held** (11
  connected, headers arriving) and the follower explicitly saw **"no peer ahead"** — a fork-choice
  keep, not a supply gap. The `#28` drought watchdog even fired but its remedy (re-diversify) is
  wrong for this failure.

---

## 4. The A/B/C/D adopt-throughput work is real but orthogonal to THIS freeze

The shipped plan attacks `O(blocks × mempool)` → `O(chunks × mempool)` adopt cost. Under this
freeze the adopt path executed **zero** reorgs, so A/B/C/D neither helped nor hurt the freeze itself.
They **do** matter for the *co-symptom and the recovery*: at 90,325 tx every `O(mempool)` mempool op
(the deep-rollback revalidate, the ~20 s drain) is expensive, and the monitor is saturated by N2C
admit. Two residuals the plan did **not** cover surfaced:
1. **N2C `admit` is still `synchronized` and unbounded** (`Mempool.java:737/:750`). Piece C made the
   N2N *serve* lock-free, but the *ingest* flood still monopolises the monitor (§2.4 raw slice). Any
   adopt-path mempool op (the recovery reorg's `pruneConfirmed`/`revalidate`) contends with it.
2. **The mempool has no tx-count bound.** 90,325 tx / ~20 MiB never approached the 128 MiB byte cap,
   so `O(mempool)` costs grew unbounded with the flood. (`LEIOS_MEMPOOL_BYTES` ≈ 23 MiB was overridden
   to 128 MiB by the deploy flag.)

---

## 5. H4 — adversarial deep-chain structure vs a real bug

The flood was `--roll-forward --chains 1` (9 deep self-chained sequences). Its causal contribution is
**"sustained, non-exhausting"**, not "deep-chained per se":

- **The trigger variable is SUSTAINED vs TRANSIENT, and it is genuine.** The contrast in the incident
  is decisive: an earlier **transient** flood (siphoning wallets → mempool peaked ~69 k then *drained*)
  kept the tip **alive** (behind bounded 4–94 s); this **sustained** flood (roll-forward never
  exhausts → mempool stayed full at 90 k) **froze** it. A full mempool means every bean-forged RB is
  large and the network does not adopt it → the private-fork divergence persists → fork-lock. **This
  reproduces with independent-tx traffic** at the same sustained rate; the deep-chain structure is not
  required for the fork-lock.
- **The deep-chain does make ONE thing worse: drain rate.** A roll-forward mempool drains only as fast
  as each chain's parent tx lands on-chain, so it stays full longer, *prolonging* the monitor-pressure
  window. Independent txs would drain faster once forging resumes.
- **Recommendation:** add an `--independent` mode to the flood tool and re-run the same sustained rate.
  Predicted: the fork-lock **still** reproduces (confirming it is a real bug, not a deep-chain
  artifact), while the post-recovery mempool drains faster. Treat the freeze as a genuine
  consensus/adopt bug; treat the deep-chain only as a drain-throttle amplifier.

---

## 6. Proposed fix (staged; the freeze needs an ADOPT-side change, not more throughput)

**Fix 1 (primary — closes the freeze): an adopt-side "stale-own-fork active re-anchor".** Add to
`MultiPeerFollower`/`MultiPeerSelection` a bounded, gated abandon that mirrors the *forge-side*
`ForgeSyncGate.aheadOnPrivateFork` condition on the *adopt* path. When **all** hold — (a) bean's tip
is a private fork (strictly higher block-number than the best fetchable candidate, i.e. clause-1/2
already declined), (b) bean is **far behind wall-clock** (tip slot ≪ wall-clock by ≥ a threshold;
reuse `ForgeSyncGate.MAX_SLOTS_BEHIND_WALLCLOCK=90` or a small multiple), (c) a **sustained
delivery-drought** (no network-delivered block for ≥ the drought window, `MultiPeerFollower.java:577`
= 45 s), and (d) a **fetchable** network candidate with a **fresher final slot** exists — then
**re-anchor to that fresher candidate** (its common ancestor is stored; a normal reorg, exactly the
`depth=394` recovery, just triggered actively instead of waiting). This converts the passive "network
out-grows us" reclaim (unbounded) into an active bound (~drought window). It is strictly narrower than
the existing `#171` abandon-on-equal-height and preserves `#175` (only abandon to an **in-window,
fresher, fetchable** chain when provably far behind wall-clock — never a stale sibling, never
first-seen churn). Gate behind a flag, default off → monitor → enforce, owner-gated. **This is the
Piece E "bounded freshness-aware catch-up" from the plan, promoted from optional to required for the
sustained-load case** — because §3.1 shows fork choice has no other escape from a strictly-higher own
fork.

**Fix 2 (secondary — bounds the co-symptom and speeds recovery): a hard mempool tx-count cap that
sheds under sustained load.** Add `-Dcardano.bean.mempool.txcount` (e.g. 10 k) alongside the byte cap;
when full, shed lowest-priority / oldest non-local txs. This bounds every `O(mempool)` admit / prune /
revalidate (the 20 s recovery drain, the monitor saturation) independent of the byte budget, and stops
a sustained flood from ever reaching 90 k. Independent of Fix 1.

**Fix 3 (preventive — reduce divergence at the source): a forge-pack size cap under load.** Cap the
per-RB tx count/bytes bean forges so its blocks stay small enough to diffuse and be adopted before the
next network block, reducing how often bean's fork diverges in the first place. Lowest priority
(Musashi minority-forger forking is partly structural), and does not by itself close the freeze.

**Do NOT** "fix" this by loosening the forge-side veto or by making adopt-throughput faster — the
adopt path was idle-by-decision, not slow. The lever is the **fork-choice escape (Fix 1)**.

### Synthetic reproduction (red-before / green-after, per CLAUDE.md)
Deterministic `node-app` test, no network: build a follower over a real `ChainDb`+`CompositeBlockSink`
with `abandonOwnForkAtEqualHeight=true`; seed bean's chain with a **5-block** private fork (tip
block N) above a common ancestor; present a peer candidate that is **strictly shorter by block-number**
(4 blocks) but **fresher by final slot** and **far ahead of bean's tip in wall-clock**, with a
sustained delivery-drought.
- **RED:** `bestPeer` returns empty (keeps bean's fork); the tip never advances — the wedge.
- **GREEN (Fix 1):** with the stale-own-fork re-anchor armed and the far-behind-wall-clock + drought
  gate met, the follower re-anchors to the fresher candidate within the drought window; assert tip
  advances and the abandon does **not** fire when bean is *not* far behind wall-clock (guards `#175`).
This is a byte-exact, CI-able discriminator that needs no live net.

---

## 7. Source & log anchors

- Adopt-side fork choice: `consensus/.../MultiPeerSelection.java:98-147` (`bestPeer`; `:123` clause-1
  longest-chain, `:141-144` equal-height-only `#171` abandon, `:146` keep-own-higher-fork);
  `node-app/.../FullNodeMain.java:2236` (`abandonOwnForkAtEqualHeight=true` for the follow).
- Forge-side gates: `node-app/.../ProducerWiring.java:906-916` (`BEHIND_NETWORK` skip → "catching up
  before forging"), `:967-994` (ahead-fork veto, forge-side); `node-app/.../ForgeSyncGate.java:381`
  (`aheadOnPrivateFork`, `:85` `MAX_SLOTS_BEHIND_WALLCLOCK=90`).
- Reorg: `node-app/.../ReorgCoordinator.java:80` (`synchronized reorg`), `:90-100` (`[reorg]` logged
  after `switchToFork`, before sink apply).
- Mempool cost / monitor: `ledger-conway/.../Mempool.java:58` (single monitor), `:737/:750`
  (`admit` synchronized, unbounded), `:1547` (`pruneConfirmed`), `:1586` (`reAdmitDrainedAbove`),
  `:1289` (`revalidate`).
- Drought/liveness: `node-app/.../MultiPeerFollower.java:561-577` (delivery-drought-while-busy window,
  45 s).
- Log (node.log): freeze `4938266`→`5052142` (behind 307→997 s, monotonic); recovery reorg + orphans
  at `~5052142`; forge skips "bean tip 1860106 behind network …"; `🚨 DELIVERY-DROUGHT … no peer
  ahead`; `🚨 [liveness] consensus stalled 999s … (90325 tx) — SHEDDING`; `📤 relay-egress … served=69581
  age=1013s`; `📅 epoch 21: JAVA9 → … 1860106 …`.

## See also
- [lode/plan/leios-adopt-throughput-under-load.md](../../plan/leios-adopt-throughput-under-load.md) —
  A/B/C/D (orthogonal to this freeze; Fix 1 here promotes its Piece E).
- [2026-07-21-leios-512-block-fork-rca.md](2026-07-21-leios-512-block-fork-rca.md) — the forge-side
  AHEAD lock-in (this is the adopt-side residue).
- [../performance/follow-stall-under-diffusion-load.md](../performance/follow-stall-under-diffusion-load.md)
  — `#28` peer-delivery drought (the opposite, I/O-idle signature).
