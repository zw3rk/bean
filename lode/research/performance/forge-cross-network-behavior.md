---
type: Research
title: "Cross-network forge behavior — why preview/preprod land and leios orphans (it's tip currency, not stake)"
date: 2026-07-05
---

# Cross-network forge behavior — the win-rate gap is tip currency, not stake

**Date:** 2026-07-05 · **Networks:** Preview (:3001), Preprod (:3002), Leios/Musashi
(:3003) · **Producer:** `darwin-2` (one 16 GB / 8-core box, all three producer JVMs) ·
**Data:** `forge-diffusion-<net>.csv`, `forge-adoption-decided-<net>.csv`,
`led-slot-outcomes-leios.csv`, `forge-schedule-build-<net>.csv`.

Companion to [forge-latency-levers.md](forge-latency-levers.md) (where forge *time* goes
and how to cut it). This doc answers the *adoption* question: **why do preview/preprod
forged blocks land while nearly every leios block orphans?** The forge latency doc shows
the two are almost independent axes — a fast forge that lands on a stale parent still
orphans; that is this doc.

---

## Hard constraint — all three producers share ONE box

> All three producers (preview, preprod, leios) run on the **single `darwin-2` box**
> (16 GB, 8 cores), by owner directive — this is **not** changing. It matters here
> because the leios ms-tail (§2) is *host contention* from that co-tenancy, and every
> remedy stays **in-box** (see [forge-latency-levers.md](forge-latency-levers.md) §L3 and
> the darwin-2 topology in [`CLAUDE.md`](../../../CLAUDE.md)).

---

## 0. The one fundamental cause

**The preview/preprod-vs-leios win-rate gap is driven by TIP CURRENCY — the parent height
bean forges on — NOT by stake share and NOT by the era codec.** A minority Praos forger
that stays on the network's *current* tip and diffuses is adopted regardless of how small
its stake is. Leios orphans because it forges on a **stale parent** and then reorgs onto
the network's heavier chain, orphaning its own block. Everything below ranks the
contributing factors under this one cause.

### Premise correction — bean is a stake MINORITY on ALL three nets

The instinct "leios orphans because bean has less stake there" is **wrong** — bean is a
1–4 % minority *everywhere*:

- **Preview** — 20 pools, σ ≈ 0.0006 each, **45 leader slots** in the sampled epoch
  (`forge-schedule-build-preview.csv`: epoch 1349, 20 nonzero-σ pools, 45 leader slots
  found from 1,728,000 VRF proves).
- **Leios** — only **2 of 20 pools carry any stake** (`forge-schedule-build-leios.csv`:
  epoch 37, `nonzero_sigma_pool_count = 2`, 157 leader slots).

So preview is *not* a dominance story that leios merely fails to replicate. Both are
minorities. A minority forger's blocks are adopted **iff** they extend the current tip
and propagate — which is exactly the variable that differs across the three nets.

---

## 1. Win-rate causes, ranked

### (1) Forge-on-stale-tip — DOMINANT and fixable

The leios producer forges on a parent that trails the network. Across **194 forges the
tip gap has median 52 slots, p90 593, max 2552**; only **3/194** forged on a current tip
(gap ≤ 2), **174/194** on a tip > 10 slots stale (evidence in
[lode/plan/leios-relay-wiring-and-orphan-rca.md](../../plan/leios-relay-wiring-and-orphan-rca.md)
§1). The block is born on a losing fork and immediately reorged away.

Live adoption verdicts confirm it: `forge-adoption-decided-leios.csv` — **3 ADOPTED /
219 ORPHANED (98.6 %)**.

**Proven NOT a diffusion problem.** bean's forged RBs *do* reach the network and *are*
pulled: `forge-diffusion-leios.csv` shows a mean 20.3 pulls/block and **up to 1301 pulls**
on a single block — yet those heavily-pulled blocks still orphan. Propagation is not the
bottleneck; the parent height is. (This *corrects* the earlier "no leios relay ⇒ 0
propagation ⇒ orphan" hypothesis.)

The fix is **follow-side tip currency**: multi-peer follow of the real Musashi SPOs
(#110), the single-peer stall watchdog (#124), and catch-up throughput — so bean forges
on the network's current tip. The preview analog is
[lode/plan/adoption-latency.md](../../plan/adoption-latency.md) (pipelined ChainSync +
tip-delivery-ranked peer selection).

### (2) From-genesis η/σ instability — feeds (1); the structural fork

**This is the deep reason leios's tip is stale:** preview/preprod bootstrap from a
**Mithril snapshot** (immediately-current η, σ, and UTxO), while **leios is snapshot-LESS
— it syncs from genesis** and is fragile until fully caught up. The leadership machinery
is not yet stable:

- `led-slot-outcomes-leios.csv` (2.52 M rows): **no_eta 75.9 %** + **chain_veto 23.9 %** —
  i.e. three-quarters of led-slot evaluations abort because the epoch nonce η is not yet
  settled, and another quarter are vetoed by the chain state. Only 46 rows reach `forged`.
- σ-watch: **18 of 20 pools show liveStake = 0** — the from-genesis fold has credited
  stake to only **2** pools, so 18 pools can never win a slot and the 2 that can are
  computing σ off an incompletely-folded ledger.

Snapshot bootstrap (preview/preprod) hands the producer a correct η/σ/UTxO on the first
tick; from-genesis (leios) must fold the whole chain before η/σ are trustworthy. **That is
THE structural fork between the nets** — not the Dijkstra era codec (bean decodes Dijkstra
with 0 `CborException` and forges era-correct pv-12 RBs). Tracked under the #137 family
(no_eta + the 18/20 stake under-credit).

### (3) Relay egress stability — secondary

A producer-dial-in leios relay adds PeerSharing tip-currency + faster fan-out. Real
benefits, but **below the binding constraint**: it does not close the tip-currency gap
that causes the orphans (that is follow-side, cause 1). An enhancement, not the fix
([leios-relay-wiring-and-orphan-rca.md](../../plan/leios-relay-wiring-and-orphan-rca.md)
§3).

### (4) Inherent same-slot VRF-tiebreak luck — the only true ceiling

Within the Δ=5 `RestrictedVRFTiebreaker` window, a same-slot loss is VRF-decided luck,
inherent to Praos. On preview this is **~2 %** of forges (`adoption-latency.md`: 3/159
slot_battle, 2 %). Small, and not fixable — it is the ceiling, not the problem.

---

## 2. The leios ms-tail is host contention — and negligible for adoption

The leios per-stage timing tail (kes_sign ~8× preview, body_hash_or_cert ~14–25×;
[forge-latency-levers.md](forge-latency-levers.md) §A) is **host contention on the shared
box**, not an algorithmic cost: the pure-native VRF prove is *unaffected* (leios vrf mean
0.528 ms is actually the *fastest* of the three nets), so a uniform stretch across
unrelated stages is whole-JVM stall, not a hot algorithm. Remedy is **in-box** (§L3).

Crucially, this tail is **negligible for adoption**: a 32 ms p90 forge is nothing against
a **52-slot (≈ 52,000 ms) median tip gap**. Fixing the ms-tail buys tidy latency and a bit
of orphan margin; it does **not** move the win rate. The win rate is cause (1)/(2), three
orders of magnitude larger.

---

## 3. Honest measurement caveat — don't trust the "90 %+" number

Preview/preprod are *believed* to land ~90 % of forges, but **that is a target, not a
proven figure**, because `ForgeAdoptionTracker` **under-counts adoption via follow-back**:

- It resolves ADOPTED only when the producer **follows its own block back** from upstream
  (`ForgeAdoptionTracker.java:27-61`). On a single-peer / self-tunnel follow the block may
  never be re-delivered even though the network took it — so it is logged ORPHANED as an
  **artifact**. On preview this mis-logged **62/62 as ORPHANED** in one window while the
  blocks were in fact on-chain (`forge-adoption-decided-preview.csv` is empty at capture —
  the CSV verdicts are unreliable on the snapshot nets).

**Use the robust cross-net signals instead:** the **diffusion-pull %** (fraction of forges
peers actually BlockFetch) and the **tip gap**:

| signal | preview | preprod | leios |
|---|---:|---:|---:|
| diffusion-pull % (`n_pulls > 0`) | **68 %** (214/314) | ~85 % (prior capture) | **9 %** (19/217) |
| tip-gap median | small (on-tip) | small | **52 slots** |
| adoption-decided verdict | (unreliable, follow-back artifact) | — | 3 ADOPTED / 219 ORPHANED |

Pull-% and tip-gap tell a consistent story: preview/preprod forge current-and-diffuse;
leios forges stale (9 % pull-through and a 52-slot gap are the same fact seen two ways).

---

## 4. Inherent vs fixable

- **INHERENT (small).** Same-slot VRF-tiebreak luck within Δ=5 — ~2 % on preview. The
  Praos ceiling; not fixable.
- **FIXABLE (dominant).**
  1. **Tip currency** — multi-peer follow (#110), single-peer stall watchdog (#124),
     catch-up throughput. The single biggest lever for leios.
  2. **From-genesis η/σ correctness** (#137) — the `no_eta` 75.9 % storm + the 18/20 stake
     under-credit; makes leios's tip trustworthy so cause (1) has a current parent to
     forge on.
  3. **Relay egress stability** — PeerSharing + fan-out (secondary).
  4. **In-box ms-tail** (#134) — tidy, not win-rate-moving
     ([forge-latency-levers.md](forge-latency-levers.md) §L3).

Ordering: fix tip currency + from-genesis η/σ first (three orders of magnitude), relay
egress next, the ms-tail last.

---

## Verification (2026-07-05, live)

Re-measured from the darwin-2 CSVs:

- `forge-schedule-build-preview.csv`: epoch 1349, 20 pools / 20 nonzero-σ, 1.728 M VRF
  proves, **45 leader slots**, build 432 s (~7.2 min single-threaded — see §L5 of the
  latency doc). `forge-schedule-build-leios.csv`: epoch 37, **2 nonzero-σ pools**, 157
  leader slots.
- `led-slot-outcomes-leios.csv` (2,524,743 rows): **no_eta 1,916,840 (75.9 %)**,
  **chain_veto 602,960 (23.9 %)**, no_sigma 4,896 (0.2 %), forged 46.
- `forge-diffusion-*.csv` n_pulls>0: preview **214/314 (68 %)**, leios **19/217 (9 %)**,
  leios mean 20.3 / **max 1301** pulls. preprod file empty at capture (low cadence).
- `forge-adoption-decided-leios.csv`: **ADOPTED 3 (1.4 %) / ORPHANED 219 (98.6 %)**.

Every headline number reproduces: minority stake on all nets, no_eta ≈ 76 % + chain_veto
≈ 24 %, pull-% 68/─/9, leios ~99 % orphaned, and high-pull blocks (up to 1301) still
orphaning — i.e. **not** a diffusion gap.

## References

- Companion: [forge-latency-levers.md](forge-latency-levers.md) (forge-time stage split +
  the ranked latency levers, incl. the in-box leios ms-tail fix L3).
- Plans: [lode/plan/leios-relay-wiring-and-orphan-rca.md](../../plan/leios-relay-wiring-and-orphan-rca.md)
  (the 100 %-orphan RCA, tip-gap evidence, relay-is-enhancement verdict);
  [lode/plan/adoption-latency.md](../../plan/adoption-latency.md) (the preview
  tip-lag analog: pipelined ChainSync + tip-delivery-ranked peer selection).
- Code: `ForgeAdoptionTracker`
  (`node-app/src/main/java/com/zw3rk/bean/node/ForgeAdoptionTracker.java:27-61`) —
  follow-back verdict + its under-count on single-peer follow.
- Data: `forge-diffusion-<net>.csv`, `forge-adoption-decided-<net>.csv`,
  `led-slot-outcomes-leios.csv`, `forge-schedule-build-<net>.csv` (darwin-2, 2026-07-05).
