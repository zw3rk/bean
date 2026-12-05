---
type: Design
title: "Event-driven forge: wall-clock veto + bounded late-spin"
---

# Event-driven forge — wall-clock veto + bounded late-spin

**Status:** implemented in stages; source-grounded addendum 2026-07-05. Root motivation:
[forge-fragility-rca.md](forge-fragility-rca.md) — bean forges its leader-slot block on a **stale
tip** during a bean-side follow freeze → 0-pull → reorg → orphan; every existing forge gate is
*peer-derived* and so they fail together when the follow freezes. The missing primitive is a
**wall-clock anchor** — the one signal every equal node already trusts.

**2026-07-05 addendum:** the original design text below remains useful context, but current
`master` has moved past "approved to build." Source/test-backed landings include `#141`
announce-first/lazy body/async telemetry (`Regression_141_announce_first`,
`Regression_141_forge_service_defers_body`), `#142` monitor mode preserving the legacy forge-on-fork
guard (`Regression_142_forge_veto_monitor_keeps_guard`), `#143` VRF-aware equal-height forge gate
(`Regression_143_vrf_aware_forge_gate`), `#144` slow reference churn
(`Regression_144_follow_stability_slow_churn`), and `#148` sub-ms `forge-metrics` total/wake
precision (`Regression_148_forge_metrics_subms_total_wake`). Monitor mode is **not** a blanket
"forge anyway" path anymore: it remains observe-only for the bounded late-spin decision, but it keeps
the legacy stale/fork guards live.

## Goal

A producer must **never knowingly forge on a stale tip**, but must also not throw away a slot it
could still win if its follow catches up a beat later. Two coupled mechanisms:

1. **Wall-clock veto** — at leader slot `S`, if bean's adopted tip is more than `K` slots behind
   wall-clock, the tip is provably not the real chain tip (on an active network) → don't forge a
   guaranteed orphan.
2. **Bounded late-spin** — instead of hard-skipping, wait up to a short window `W` for the follow to
   deliver a *fresh* tip; if it arrives in time, forge on it (block still stamped `S`, slightly late
   but competitive); else skip. Recovers exactly the *stall-then-recover-fast* forges that currently
   orphan.

Both `K` and `W` are **configurable** (`--forge-max-slots-behind`, `--forge-late-spin-ms`); sensible
defaults `K≈45` slots, `W≈2000` ms (see *Tuning*). **2026-11-28 redesign:** the fixed `K` is
superseded — the lag threshold is now *derived* from the chain's active-slot coefficient `f`
(genesis) and `--forge-veto-stale-p-bound` (default `1e-4`; `f=0.05 ⇒ L=180`), and an explicitly
set `--forge-max-slots-behind` (CLI or env) wins verbatim as the operator override. `W` is
unchanged. (See *Flags*.)

## Why event-driven

Today the forge path **polls**: `mayForge` reads atomics (`networkTipSlot`, `bestCandidateBlockNo`)
at the slot boundary. The late-spin needs to *wait for a fresh tip* — polling that is a busy-loop and
adds latency (every ms late is propagation handicap). Invert it: the follow **publishes** a tip event
on each adoption; the forge **reacts**, woken the instant a fresh tip lands.

```
follow adopts a better chain ─▶ TipEvents.publish(TipEvent) ─▶ signalAll()
                                                                  │
forge @ slot S, tip stale ─▶ awaitNext(deadline) ────────────────┘   (woken on the next adoption)
        └─ re-evaluate forgeAction(tip, S, wallclock) → FORGE | WAIT | SKIP
```

This is also a clean seam other reactors can later hang off (faster forge→diffuse push, metrics)
without re-polling.

## Components (all in `node-app`; `consensus` stays clean)

- **`TipEvent`** — immutable `record (long slot, long blockNo, byte[] hash, long adoptedAtMillis)`;
  defensive `hash.clone()` in the compact constructor.
- **`TipEvents`** — the bus. `ReentrantLock` + `Condition` (never pins a virtual thread, vs
  `synchronized`/`Object.wait`), a **monotonic `generation`** counter, `volatile TipEvent latest`.
  - `void publish(TipEvent e)` — `lock; latest=e; generation++; cond.signalAll(); unlock`.
  - `TipEvent latest()` / `long generation()`.
  - `TipEvent awaitNext(long afterGeneration, long timeoutMillis)` — block until `generation >
    afterGeneration` or the deadline; returns `latest` either way.
  - **Generation, not slot, is the "newer" marker** — a reorg can adopt an equal-/lower-slot but
    higher-block tip, and it must still wake waiters.
  - Topology: publishers are the follow's **virtual threads** (never block in the lock — just
    `signalAll`); the single waiter is the forge **platform thread** (#65). No pinning either way.
- **`ForgeSyncGate.tipTooStaleToForge(beanTipSlot, wallClockSlot, maxBehind, following)`** — pure:
  `following && wallClockSlot − beanTipSlot > maxBehind`. **Fail-open when `!following`** (no real
  network ⇒ sole producer / devnet ⇒ never veto; protects M3.5 liveness).
- **`forgeAction(...) → {FORGE, WAIT, SKIP}`** — the pure state decision (below).
- **`LateForgeSpinner`** — the event-driven loop wrapping `forgeAction`, with an **injected**
  wall-clock-slot supplier + `Clock` + `TipEvents` + `bestCand` supplier ⇒ fully deterministic tests.

## The decision (`forgeAction`)

Leadership for `S` is already established by the caller (VRF); this decides *whether the current tip
is a good parent to forge `S` on, right now*:

- **FORGE** — iff the tip is a **valid, fresh, best** parent:
  `tip.slot < S` ∧ `¬tipTooStaleToForge(tip.slot, wallClock, K, following)` ∧
  `onBestValidatedChain(tip.blockNo, bestCand)`.
- **SKIP** — iff the window is gone or the slot is gone:
  `now ≥ S+W` ∨ `tip.slot ≥ S` (can't build a valid parent at/after our own slot).
- **WAIT** — otherwise (stale-but-within-window) ⇒ `awaitNext`, then re-evaluate.

### Correctness conditions (each has a test)
1. **Parent precedes the block** (`tip.slot < S`) — never forge an invalid parent; if the chain has
   reached our slot, the slot is gone ⇒ SKIP.
2. **Fail-open for sole producer** — veto disabled without a real network.
3. **No lost wakeup** — capture `generation` *before* the staleness check; a publish racing the await
   then makes `awaitNext` return immediately.
4. **At most one forge per `S`** — the loop forges once and returns.
5. **Late forge is still stamped `S`** — VRF proof is for `S`; the KES period (`floor(slot/129600)`,
   ~1.5 days) is unchanged within `W`; valid, only a propagation handicap (accepted over a guaranteed
   skip). The forge-latency metric (`actual_forge_wallclock − S`) measures the handicap empirically.

## Tuning (`K`, `W`)

Preview/mainnet: `f=0.05`, 1 s slots ⇒ inter-block gap ~`Exp(mean 20 s)`; VRF-tiebreak window
`Δ=5` slots (`RestrictedVRFTiebreaker 5`); empirical core propagation ~1–2 s.

- **`K` (max slots behind):** live data separates cleanly — orphans forged at true lag **62–87 s**,
  landings at **3–17 s** ⇒ `K≈45` catches every observed orphan, spares every landing. Cost: skips a
  *legitimate* gap-ending forge when the network is genuinely quiet for `>K` — `P(gap>K)=e^(−0.05K)`
  ≈ **10 %** at `K=45`. A skip loses nothing on-chain; an orphan wastes the slot + litters forks. For
  a producer that's the right trade.
  **K is coupled to follow reliability:** with today's flaky follow, `lag>K` usually means a stall ⇒
  keep `K` tight; once the follow is reliable (#135 peer curation / keep-tip-fresh), `lag>K` reliably
  means a *real* gap ⇒ `K` can loosen (~80–90) and bean can trust itself to forge gap-enders.
  **2026-11-28: this fixed-`K` tuning is superseded.** The `K≈45` that separated the observed
  orphans (62–87) from landings (3–17 s) sat *inside* normal Poisson spacing on the low-density
  Leios net (a block every ~22 s at `f=0.05`), so it vetoed 76 adopted blocks in 40 h on darwin-2
  (vetocompare 2026-11-28). The threshold is now `L = ceil(ln P / ln(1−f))` from the chain's own
  `f` (genesis, never a bean constant) with `P = 1e-4` by default (`f=0.05 ⇒ L=180`); the numbers
  above survive only as the history of why 45 was chosen, and as the explicit-override value live
  producers still pin (see *Flags*).
- **`W` (late-spin window):** sweet spot ~1–2 slots (small handicap); hard cap `< Δ=5 s`. Default
  `2000 ms`. The spin only ever forges on a *fresh* parent — a partial recovery (still `>K` behind)
  keeps WAITing, never forges a half-stale block.

### The residual limit (honest)
The spin recovers stall-then-recover. It does **not** resolve the *real-gap vs dead-follow* ambiguity
("silence for `W`" could be a genuine network gap where we *should* forge, or a dead follow where we
*must* skip — both look identical from bean's peers). Only a **reliable follow** (#2 / #135) makes the
silence interpretable. So this change is a **safety/hygiene gate** (stop forging orphans, recover the
fast-recovery wins); the landing-rate ceiling is raised by the follow work.

## Rollout: monitor → enforce

The #136 wedge taught us to de-risk forge-path changes. Ship the spinner in **monitor/log-only mode**
first: it computes FORGE/WAIT/SKIP + the tip-lag but does **not** change forging. Collect, per live
forge over ≥1 epoch, "what the veto *would* decide" vs the on-chain outcome; require
`{would-SKIP} ⊇ {orphans}` ∧ `{would-SKIP} ∩ {landings} ≈ ∅` before flipping to enforce, and use it
to tune `K`/`W`.

## Edge cases
- **Reorg during the spin** — a tip event from a reorg re-evaluates `forgeAction`; if fresh+valid ⇒
  FORGE on it.
- **Consecutive leader slots (`S`, `S+1`)** — `W=2 s ≪ 20 s` mean gap, rare; if a spin for `S` is
  still running when `S+1`'s boundary arrives, abort `S`'s spin (SKIP) and handle `S+1`.
- **Total follow blackout in `W`** — `awaitNext` times out ⇒ SKIP. Correct.
- **Spin-to-boundary (#71)** — extends the existing boundary spin: spin *to* `S`, then up to `S+W`
  *only if* stale.

## Test plan (gates)
- **Pure** (`tipTooStaleToForge`, `forgeAction`): +/− + boundaries (`lag==K`, `now==S+W`,
  `tip.slot==S`, `tip.slot>S`, sole-producer, no-tip).
- **Bus** (`TipEvents`): unit (publish/await/timeout/broadcast/gen-monotonic incl. reorg) +
  concurrency (woken within ε, no lost wakeup, no deadlock) + **jqwik property** (never past timeout,
  never miss a post-capture publish, generation strictly increases).
- **Spinner** (deterministic, injected clock+bus): fresh→FORGE-now; stale→fresh@S+1→FORGE-on-fresh;
  nothing-in-W→SKIP; sole-producer→FORGE; tip≥S→SKIP; reorg-to-fresh→FORGE.
- **Regression**: `…_stale_tip_forge_vetoed` (62–87 behind→SKIP), `…_late_forge_on_recovered_tip`,
  `…_sole_producer_forges_when_behind` (devnet liveness).
- **Gate**: full node-app + consensus + propertyTest; `make verify-rules`; `make format`.

## As-built (#142 / #144 — landed on master, default OFF)

The mechanism is wired and integrated; the live monitor→enforce rollout is the remaining (operational)
step. What shipped:

- **Seam** — `consensus`'s `ForgeLoop` carries a set-once `LongPredicate forgeableAtSlot` (default
  always-true), consulted inside `forgeSlot` *after* the VRF leadership + KES checks and *before* the
  tip is read to build. So the gate runs **only on slots bean actually leads** (the one place that
  knows), and `consensus` takes **no** upward dependency on the node-app spinner (a JDK
  `LongPredicate`) — `dep-direction-check` stays green.
- **Gate** — `ProducerWiring` builds the predicate and installs it via
  `ProducerService.start → loop.setForgeableGate`. The legacy `caughtUp`/`onBestValidatedChain`
  stale-tip vetoes stay in `mayForge` **only when veto = OFF**; when MONITOR/ENFORCE they move into
  the leader-only gate so `forgeSlot` is *reached* on a stale tip and can forge-late. `mayForge`
  keeps the always-on guards (hard-fork refuse, header divergence).
- **Bus** — one `TipEvents` is created in `FullNodeMain`, threaded to `ProducerWiring` and to
  `followMultiPeer` (`follower.setTipEvents`); the multi-peer follow publishes a `TipEvent` on every
  adoption, waking the spin. The spinner reads the **authoritative** tip from the `ChainDb`
  suppliers; the bus is only the wake signal (capture-generation-before-check closes the
  publish⇄await race).

### Flags (configurable; sensible defaults)

| Flag | Env | Default | Meaning |
|---|---|---|---|
| `--forge-veto off\|monitor\|enforce` | `BEAN_FORGE_VETO` | `off` | rollout mode (OFF = legacy gate, no behaviour change) |
| `--forge-max-slots-behind <K>` | `BEAN_FORGE_MAX_SLOTS_BEHIND` | unset (override) | explicit stale-tip lag threshold: a tip more than K slots behind wall-clock is veto-eligible. Only takes effect when explicitly set (CLI or env — a set value, however arrived, wins verbatim over the derived rule); the pre-redesign value `45` survives only as the `NodeConfig` parse default. **Every live producer that still passes this flag pins the OLD threshold by design** |
| `--forge-veto-stale-p-bound <P>` | `BEAN_FORGE_VETO_STALE_P_BOUND` | `1e-4` | veto-eligibility probability bound: a tip L slots behind wall-clock is veto-eligible only when P(no block in L slots) = (1−f)^L falls below P, with f the chain's active-slot coefficient from genesis (`f=0.05 ⇒ L=180`). Must lie strictly inside (0,1); degenerate inputs fail the lag axis open |
| `--forge-late-spin-ms <W>` | `BEAN_FORGE_LATE_SPIN_MS` | `2000` | wait up to W past the leader slot for a fresh tip (woken by `TipEvents`) before skipping |

`MONITOR` computes + **logs** the bounded late-spin FORGE/SKIP decision
(`⚒️ [forge-veto monitor] leader slot … would …`) and does **not** block for the spin. After #142 it is
no longer weaker than `OFF`: legacy stale-tip / forge-on-fork guards remain live, so monitor can still
skip a slot the old guard would have skipped. `ENFORCE` runs the bounded spin
(`LateForgeSpinner.awaitForgeableTip`, ≤ W) and obeys its verdict (`forged late after …ms` /
`skipped after …ms`).

### Rollout commands

```
# T7 monitor (de-risk, ≥1 epoch): forge unchanged, log the would-decide; compare vs on-chain outcome
--producer … --forge-veto monitor
# T11 enforce (owner-gated): the veto decides — forge late on recovery, else skip the born-orphan
--producer … --forge-veto enforce            # L derived (f=0.05 ⇒ 180), W default 2000; explicit K wins verbatim, tune P via --forge-veto-stale-p-bound
```

### Regression
`Regression_137_forge_on_fork_stale_tip` pins the exact incident (block 4410509 on an 87-behind
frozen tip): wall-clock alone SKIPs it **with every peer signal failed-open**, WAITs (never FORGE)
with a window open, lands the fresh crest (~10 behind), the K=45 boundary (passed explicitly, so
it now pins the explicit-override path), and sole-producer
fail-open.

## Cross-refs
- [forge-fragility-rca.md](forge-fragility-rca.md) (the root), [chainsync-stall-rca.md](chainsync-stall-rca.md)
  (#136 the stall this exploits). `ForgeSyncGate`, `ProducerWiring.mayForge`, `MultiPeerFollower`.
