---
type: Plan
title: "σ-7 residual drift + LEIOS tx-throughput — remediation checklist"
---

<!--
Copyright 2026 zw3rk pte. ltd.
Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
SPDX-License-Identifier: Apache-2.0
-->

# σ-7 residual drift + LEIOS throughput — remediation checklist

Two investigations, 2026-08-28. Sources:
`scratchpad/sigma7-residual-drift-analysis.md`, `scratchpad/leios-throughput-bottleneck.md`.

**Status legend:** `[ ]` open · `[~]` in progress · `[x]` done · `[>]` not ours / owner-gated ·
`[?]` needs a measurement before it can be scoped.

---

## Track A — σ-7 / issue #156. Blocks the `peer.leadership` enforcement flip.

Measured: bean's self-frozen marks σ(650/651/652) differ from the Mithril-certified per-pool
distribution by Δtotal +4.97e11 / +4.20e11 / +3.70e11 on a ~2.14e16 total (+2.3e-5 → +1.7e-5).
Expected false-rejects ≈ **0.7–0.8 per epoch**; Gate 2 (zero over ≥3 boundaries) has ~10 % pass
probability. Passing at 95 % needs σ-weighted error ≤ ~8e-7, **~45× below today**.
The seed is exact (0 divergences over 11 097 755 outputs) and a one-boundary fold is exact
(Δ=+0, 0 of 2845 pools differ) — so the drift is neither seeding arithmetic nor fold arithmetic.

- [ ] **A1 — Seed `psRetiring` from the Mithril bootstrap (Defect A). DOMINANT TERM, MASTER GAP.**
      `SnapshotLedgerStateFactory.build` seeds pool params/deposits/rewards/delegations/proposals
      but there is no `seedRetirements` anywhere — not in the running build, **not on master**.
      POOLREAP only reaps retirements the fold itself scheduled, so pools whose retirement cert
      predates the boot slot are kept forever: bean carries the pool and its delegators in every
      later mark, never clears the orphaned delegations, never refunds the 500-ada deposit.
      Three such pools today (`12b719fb…` +1.59e11, `9b922e2f…` +5.35e11, `811a60b2…` +1.04e9)
      = +6.91e11, i.e. 139–188 % of Δtotal — the inflated *denominator* is why 2677 of 2680 pools
      read below certified σ while the net total reads high.
      The checkpoint codec DOES serialize `pendingRetirements`, so resume is safe; only the
      bootstrap loses the backlog. A fresh re-bootstrap resets today's three and re-arms the defect.
      TDD: (−) bootstrap from a snapshot carrying a pending retirement drops it; (+) it survives
      and POOLREAP reaps it at the effect epoch.

- [ ] **A2 — Extend the fold-replay gate to every boundary the evidence spans.**
      `Regression_156_sigma7_fold_replay_to_first_mark` folds 93 blocks to ONE boundary. The
      evidence holds 82 834 blocks and 4 boundaries (into 644–647). Assert per-pool Σ|Δ|=0 against
      CSD(643..646) at each. **This one change would have reproduced Defect A offline** — mark 645
      keeps `12b719fb…` while CSD(644) has dropped it.

- [ ] **A3 — Per-epoch CSD-vs-mark gate (cadence, not resolution, was the gap).**
      When Mithril seals CSD(E), diff it per-pool against the producer's own frozen mark and alert
      on any nonzero Δ. The comparator already exists in the regression; the checkpoint is already
      written on node-1. Cron + feed, no new math.

- [ ] **A4 — Attribute Defect B (recurring reward-side under-credit, ~−2.7e11 concentrated + dust).**
      REAL, one-signed, slowly growing, **not yet attributed** among: AR2-01 registration-seed
      forfeits (`229dda539`), σ-7b fee-pot skew + σ-7e σA denominator (`b4cf1058a`),
      treasury-withdrawal credits (`71f4a40e9`). All fixed on master, none in the running build.
      Decisive measurement: per-credential diff of the checkpoint's reward balances for the 10
      negative pools against a current mainnet mark (or `cardano-cli query stake-snapshot`).

- [x] **A5 — Defect C (gov deposit-return timing, σ-8/AR2-10) is already fixed on master.**
      Running build refunds expired deposits against the CURRENT epoch and has
      `returnEnactedProposalDeposits` "Currently unwired". Fixed by `f91699df0` + `e5b119feb`.
      Confirmed on-chain for the σ(650) instance: the +1e11 phantom reward on credential
      `9f88bddf…` is the return address of `gov_action19apfhh…` (deposit 1e11, expired 648,
      dropped 649). No code work — carried by the master deploy (A6).

- [>] **A6 — Deploy master to node-1 WITH a fresh Mithril re-bootstrap.** Owner-gated live change.
      Every measured Δ is accumulated state, so a redeploy without re-bootstrapping carries it
      forward. Must land A1 first or the re-bootstrap re-arms the retirement gap.

- [ ] **A7 — `lode/plan/leadership-enforcement-flip.md` is stale** (2026-08-04; still says the
      cause "is not yet identified"). Correct it to point at this analysis.

- [ ] **A8 — Record that preprod's #156 reject is UNEXPLAINED and must not be coupled to mainnet.**
      Its mark erred −0.142 %, the *admit* direction, so a shared-denominator error cannot explain
      a reject. Different build, different cause.

---

## Track B — LEIOS producer CPU / tx throughput.

Measured on PID 70145 (build `a5675ae6f`), 18 jstack dumps + per-thread deltas + jstat:
319 % of an **8-core** box (4P+4E). bean is **backlog-bound**, not CPU-bound and not
protocol-bound. Chain drains ~5.5 tx/s (one ~328-tx certified EB per adopted RB, ~3/min) while
the flood offers more, so the pool sits at ~45k and every O(n) path melts: **~145 ms CPU per new
tx**. With a drained pool the same code costs ~6–7 ms/tx ⇒ **~900 tx/s capable**.
`req=3` is the PEER's window (bean's consumer uses 10) — ~75 tx/s per link, so ≥4 pullers clear
240/s. Not the binder. Ed25519/phase-2: **zero samples**.

- [x] **B1 — DONE (`3b474cd5b`) — `MempoolTxProvider.entriesFrom`: make it incremental. ~29 % of app CPU.**
      Every announce round hex-formats all ~45k txids into fresh Strings, builds a 45k
      `LinkedHashSet` and runs an O(n) `retainAll` — to return at most 3 txs. Every INSERT
      `signalAll()`s ~26 peer loops, each re-running the whole scan. Measured 4.42 ms and 5.6 MB
      garbage per pass. Fix: share one immutable `live` set per mempool `contentVersion` across
      peers, key `announced` by a byte-array wrapper (no hex Strings), skip `retainAll` when the
      version is unchanged. 26×O(n) per insert → 1×O(n) per mutation. Risk: low; per-peer dedup
      semantics must be preserved (DIFF-7 leak-guard test exists).

- [x] **B2 — DONE (`1d28555e5`) — `Mempool.refreshForgeSnapshot`: stop copying the world. ~12 % of app CPU.**
      Full `List.copyOf` + `Set.copyOf` of the 45k pool on EVERY insert, under the monitor,
      measured 2.91 ms each — O(n²) over a flood. Fix: incremental copy-on-write publish, or
      rate-limit republish (≥10 ms). Risk: low-medium — the T22 lock-free publish contract must
      stay "at most one mutation behind".

- [x] **B3 — DONE (`2f0f81601`, memo not index) — `SnapshotUtxoLsm.byAddress`: address→outputs index. ~31 % of app CPU, the single
      largest consumer.** Full UTxO-store scan per N2C `LocalStateQuery`, with a per-entry LSM
      tombstone lookup — this is the flood client's own query traffic. Fix: in-memory index for
      the volatile window + lazily built per LSM run, or a cached scan per (addressSet, store
      generation). Risk: medium — index invalidation across folds and reorgs.

- [>] **B4 — Dup-check before full decode: NOT DONE, deliberately.**
      ~69 of 91 submits/s are the flooder re-submitting txs bean already holds, each paying a full
      CBOR `Tx.decode` before `admitInternal`'s `accepted.containsKey`. But the submit path does
      NOT appear in the profile's top consumers, so the win is unmeasured — and hashing the body
      slice to dup-check before decoding would let a MALFORMED envelope whose body collides with a
      held txid be answered ACCEPTED instead of MALFORMED. No stored state changes, but it is a
      real weakening of an adversarial path for an unmeasured gain. The duplicate submission is
      the flooder's own bug (B7). Revisit only if a profile ever indicts `Tx.decode`.

- [ ] **B5 — Rate-limit/sample per-tx traces, and de-risk `StdioTimestamps` before it ships.**
      325 lines/s ≈ 58 KB/s today — minor now, but at 240 tx/s the ACCEPTED + INSERT + announce
      lines become ~2–3k lines/s and ~35 MB/min. **`StdioTimestamps` (`fca32b08c`, master, NOT in
      the deployed build) wraps stdout in a second synchronized per-byte newline-scanning stream**
      — a global lock on every write across all vthreads. Pair it with buffering/async draining,
      or gate it, before any 240 tx/s attempt.

- [?] **B6 — Chase the standing certified-EB phase-1 DISAGREEMENT (slot 1798479).**
      Surfaced incidentally; unrelated to throughput. Scope it before deciding.

- [>] **B7 — Flooder-side (ops, zero bean risk):** stop re-submitting held txs, use >1
      `--submit-connections` (1 today, `--rate 12`), query UTxO by address less often.
      ~75 % of accept load is duplicate work.

- [>] **B8 — magic-164 certified-EB capacity must exceed 240 tx/s.** Upstream/network, not bean.
      Without it nothing else reaches 240 tx/s; with it, most of bean's CPU pathology disappears
      because the backlog never forms.

- [>] **B9 — `-Dcardano.bean.mempool.txcount=<N>`** exists in the deployed build
      (`FullNodeMain.java:198`) but is unset. Restart-only, no rebuild. Caveat: the shed policy
      evicts only NON-local txs, so under an all-local flood the cap *rejects* new submissions
      instead. Owner call.

---

## Open measurements (from both reports)

- [ ] LSQ query rate + per-query latency — needs a JFR runtime attach (owner sign-off) or a trace.
- [ ] leios UTxO store entry count.
- [ ] Distinct active txsub pullers — `[txsub]` traces are not peer-tagged.
- [ ] magic-164's actual EB tx/byte budget — read the leios testnet config, or decode a certified EB.
- [ ] Whether upstream's `req=3` is a fixed prototype constant or live backpressure.
