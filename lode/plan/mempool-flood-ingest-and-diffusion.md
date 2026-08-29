# Mempool under flood: ingest wedge, diffusion trickle, and the O(mempool) reconciliation wall

Status: DESIGN (2026-08-29). Evidence from the live magic-164 producer (darwin-2,
bundle `cardano-bean-1388bd8a0`, flags read from the running process) plus code on
`work/leios-mempool-cpu`. Everything in §1–§3 is proven from code and bounded log
reads; §6 lists what is not determined. Line numbers reference the tree at
`b8e369dcd`.

Related: `lode/plan/leios-adopt-throughput-under-load.md` (Fix A/B/C, T22, PERF-8..15),
RCA `lode/research/consensus/2026-07-22-leios-sustained-load-tip-wedge.md` (#23/Fix 2).

---

## 0. The measured problem (given, not re-derived)

- Mempool wedged at the 10,000 tx-count cap, every held tx `origin=local`;
  ~420/s sustained `[n2c-submit] REJECTED: mempool tx-count budget exceeded (10000);
  no non-local transaction available to shed`; 181,330 rejects / 0 accepts in a
  30 MB log window; `INSERT-relayed 0`.
- Outbound diffusion ~1.76 txs per `RequestTxs`; 20,235 txs served over 11,494
  requests; network drain ~5.5 tx/s.
- Per adopted block `revalidateIncremental()` re-scans the whole pool:
  377,908 txs re-validated across 40 passes → 30 drops (0.01% useful);
  p50 3.4 s / p90 4.4 s / max 7.5 s per pass at 10 k depth; forge readiness (#204)
  withdrawn ~17% of wall-clock.
- Ingest peaked at 294.7 tx/s while the pool had room — raw ingest is not the
  ceiling. Target: sustained 250+ tx/s with all duties intact on a 1 s-slot net.

Live flags (read from the running process, 2026-08-29):
`-Dcardano.bean.mempool.txcount=10000 -Dcardano.bean.mempool.bytes=134217728`,
no `-Dcardano.bean.mempool.ingest.cap` (so the 4,096 default), no TTL property
(and `Mempool.setMaxAgeSlots` has no production caller), full validation armed
via the from-genesis Leios path (`FullNodeMain.armFromGenesisMempool`).

---

## 1. Part A root cause — why diffusion trickles, and why a peer "stopped"

### 1.1 The per-peer serve rate is peer-driven; bean's outbound path has no windowing bug

TxSubmission2 is strictly **pull**: the provider (bean's `TxSubmission2Client`)
may announce at most the `reqNo` the consumer names in `MsgRequestTxIds`, and may
serve only what the consumer names in `MsgRequestTxs`. Observed on the live wire
(last 400 MB of `node.log`), the peers' request windows are:

```
134338  RequestTxIds(ack=3 req=3      ← dominant: the peer's decision loop
 30155  RequestTxIds(ack=0 req=3
 26457  RequestTxIds(ack=0 req=1
 24080  RequestTxIds(ack=4 req=3
 22539  RequestTxIds(ack=6 req=3
```

`req=3` is the stock upstream inbound default (`TxDecisionPolicy.maxNumTxIdsToRequest
= 3`, `maxUnacknowledgedTxIds = 10`); the leios node wires `txDecisionPolicy
miniProtocolParameters` straight into `txSubmissionInboundV2`
(`ouroboros-consensus-leios .../Network/NodeToNode.hs:427-440`). So each peer pulls
at most 3 txids per round, each round costing one RTT plus the peer's own decision
cadence and mempool admission (which is itself saturated during a network-wide
flood). The ~1.76 txs per `RequestTxs` is the 3-window minus bodies the peer
already obtained elsewhere (`txInflightMultiplicity` dedup — every other node
announces the same flood txs).

Bean's outbound loop (`MempoolTxProvider.entriesFrom` + `TxSubmission2Client.announce`)
is correct against this: txid-dedup per peer, cursor resume (PERF-12), lock-free
served view (PERF-13), holds a blocking reply open until a tx arrives. There is
no bean-side ack/inflight bug to fix outbound. The aggregate outward ceiling is

```
drain ≤ (3 txids/round) × (rounds/s per peer) × (peers actually pulling)
```

which at observed cadence is single-digit tx/s — two orders of magnitude below the
294 tx/s inflow. **No tuning of bean's announce path can change this**; the
consumer names the window. The levers that exist are: more pulling peers, faster
rounds (their side), Leios EBs (bean's own EB overflow share is the designed bulk
exit), and — decisively — admission control so the pool never holds 30+ minutes of
un-drainable backlog (§3).

### 1.2 The "pulled 532 then stopped" stopper — bean tears down ingest on a spec-legal partial reply (proven)

`TxSubmission2Server.pull` (network-protocols, :532) enforces:

```java
if (txs.txs().size() != toRequest.size()) {
  throw new ProtocolException("provider returned N txs for M requested");
}
```

The network spec explicitly allows exactly this (network-spec §tx-submission2,
MsgReplyTxs — extracted verbatim from the published PDF):

> "The client replies with a list of transactions. **It may implicitly discard
> transaction-ids which were requested.** Transactions can become invalid between
> the time the transaction identifier was sent and the transaction being
> requested. Invalid (including committed) transactions do not need to be sent.
> Any transaction identifiers requested but not provided in this reply should be
> considered as if this peer had never announced them."

Bean's **own provider side does the same legal omission** — `TxSubmission2Client.serve`:
"a tx we no longer hold is simply omitted (allowed)". So bean's consumer convicts
the exact behaviour bean's provider exhibits; two beans flooding each other
mutually kill tx ingest.

Under a flood this is not a corner case: between a peer's `ReplyTxIds` and bean's
`RequestTxs`, the announced txs commit into blocks/EBs or are evicted from the
peer's churning mempool, so the peer legally returns fewer (often 0 of 10).
The `ProtocolException` ends the responder — **permanently for that connection**:
`N2nResponders` deliberately never restarts it ("the peer owns re-establishing its
provider role", BEAN-AR-20260818-17), the bearer survives (block diffusion
unaffected), and a stock peer never re-initiates its provider mid-connection.
Ingest from that peer is dead until the peer reconnects.

Live counts, flood window (last 400 MB, from 2026-08-28T17:42Z):

```
46 × "provider returned N txs for M requested" teardowns
   37 × 0/10, plus 8/10, 5/10, 4/10, 2/5, 1/5, 0/5, 0/4, 0/2   ← partials, not spoofs
   43 on inbound:/10.2.0.1 (the WG/forwarder ingress, many ephemeral ports = redial loop)
    3 on outbound dials (incl. the --target leios-node)
```

That redial loop is the flooder's observation: bean pulls (~hundreds of txs, e.g.
532), a partial `ReplyTxs` lands, bean convicts + stops requesting, the flooder
reconnects, repeat. Secondary stopper, observed once in the window: the
`IngestWedged` peer-relative conviction (600 s silence) on the relay link.

Additional silent inbound loss: `MempoolTxConsumer.receive` drops every relayed
body once `mempool.size() >= 4096` (the un-overridden `ingest.cap` default) with
**no log line** — bean keeps requesting bodies it then discards (bandwidth waste,
`INSERT-relayed 0`).

### 1.3 Structural note on `verifyReturnedTx`

The anti-spoof binding pairs `toRequest.get(i)` with `txs.get(i)` positionally
(:546-556). Once partial replies are accepted (D1 below), matching must be by
computed txid (`txIdOf(tx)` already exists), not by position.

---

## 2. Part B root cause — the wedge, confirmed with one correction

### 2.1 Mechanism (confirmed from code)

1. The flood enters over **N2C** (`[n2c-submit]`), so every admitted tx is
   `origin=local` (`localOriginIds`).
2. Above pool depth 4,096 the relayed path is already dead (§1.2's ingest cap
   fires **before** `admit`), so **every tx admitted past 4,096 is guaranteed
   local** — the two caps conspire to construct the all-local pool.
3. At `accepted.size() >= maxTxCount` (10,000), admission requires a count-shed.
   Both branches (`admitWithEviction` step 1b, and the relaxed branch's Fix-2
   shed) select victims via `selectNonLocalVictims`, which **never returns a
   local-origin tx**. All-local pool ⇒ no victim ⇒ `Rejected(...no non-local
   transaction available to shed)`. This rejects local *and* (would-be) relayed
   candidates alike; combined with (2) the node accepts nothing at all.
4. No TTL: `maxAgeSlots` defaults 0 and has no production caller. No age escape.
5. Exit routes audited — a held local tx leaves only via:
   - `pruneConfirmed` (the tx lands on-chain: bean's own RB/certified EB, or a
     peer that received it through the §1.1 trickle includes it),
   - `revalidateIncremental` drop (a **competing** on-chain spend of its input,
     or validity-interval expiry if the tx carries one),
   - byte-budget eviction (`admitWithEviction` step 1 is origin-blind but never
     fires here: 10 k small txs ≪ 128 MiB),
   - rollback re-admit (adds, never removes).
   No runtime path can change `maxTxCount`/`maxAgeSlots` on a live node (setters
   exist, nothing calls them). **There is no in-process, bounded-time recovery**;
   the drain depends entirely on events bean cannot force, and under a
   network-wide flood those events trickle (§1.1). Restart clears the pool
   (memory-only) — the only operator escape today.

One correction to the evidence's reasoning: "the flood txs were never diffused
outward, so no peer will ever include them" is too strong — 20,235 serves did
happen, and the pool does drain at whatever trickle §1.1 allows. The honest
statement: the pool's exit rate (own-forge + trickle-diffusion inclusion) is
orders of magnitude below the refill pressure, so the pool re-pins at the cap
within seconds of any drain and the wedge is **effectively permanent, not
literally permanent**.

### 2.2 The reject is NOT the cheap fast path in full-validation mode

PERF-15's O(1) `hasSheddableNonLocal()` early-exit exists **only in the relaxed
branch** (`admitInternal` :1528-1541). The live producer is full-validation, so
each of the ~420/s rejects runs (all under the global mempool monitor):

- full CBOR decode + strict-wire check + txid hash (`Tx.decode` inside
  `synchronized admitInternal`, :1419-1431),
- `new ArrayList<>(accepted.values())` — a 10,000-element copy (:1613),
- `selectNonLocalVictims` hex-formatting **every** txid in the pool until it
  finds a victim it can never find (:2995-3010) — ~4.2 M hex-formats+set-probes/s.

Meanwhile the same monitor is held 3.4–7.5 s per adopted block by
`revalidateIncremental`, and is what `hasTx`, `size()` (the ingest-cap check!),
`setCurrentSlot` and every N2C submit queue behind. This is the CPU picture
(6–7 cores, monitor convoy), and it is why "backpressure" today costs more than
acceptance.

---

## 3. Part C — design

Ranked. Each item states independence, risk, and gating. Per repo rule, anything
that changes admission or forge semantics ships opt-in behind a `-D` (like
`cardano.bean.forge.poisonBench`); pure spec-compliance and observability fixes
ship on.

### D1 — accept spec-legal partial `MsgReplyTxs` (CRITICAL, tiny, independent)

`TxSubmission2Server.pull`: a reply naming **fewer** txs than requested is legal;
ids not returned are treated as "never announced" (drop them from the round —
they are already implicitly acked next round under process-then-acknowledge; do
not re-request). Match returned bodies to requested ids **by txid** (reuse
`txIdOf`), preserving the anti-spoof binding per body: any returned tx whose id
was *not* requested this round stays a `ProtocolException`, as does `> requested`.
An **empty** reply to `RequestTxs` is legal and must not end the responder.

- Fixes the §1.2 ingest death loop outright (all 46 observed teardowns are this
  check).
- Risk: LOW. Strictly widens accepted inputs to what the spec mandates; the
  binding that matters (returned body hashes to a requested id, size matches)
  is kept per body.
- TDD: failing case = partial reply (8/10 and 0/10) currently ends the responder;
  correct case = round continues, missing ids forgotten, next round proceeds;
  spoof case unchanged (wrong-id body still convicts). Never touch the existing
  over-window/empty-blocking tests.

### D2 — make relayed-ingest overload visible and coherent (small, independent)

`MempoolTxConsumer`:
- Log (rate-limited, once per state transition) when the cap starts/stops
  dropping, with a dropped-count — today's silence is how `INSERT-relayed 0`
  went unnoticed.
- Read the depth via `sizeLockFree()`, not `size()` — the drop path must not
  queue on the monitor it exists to protect.
- Default the cap to `min(DEFAULT_INGEST_CAP, maxTxCount)` **only when txcount is
  unset**; when `-Dcardano.bean.mempool.txcount` is set, default the ingest cap
  to the same value so the two knobs cannot silently construct the all-local
  pool (§2.1.2). Operators can still set both explicitly.
- Risk: LOW. Behaviour change is the default cap when txcount is explicitly set;
  call it out in the flag docs.

### I1 — a total shed order: the all-local pool must have a victim (the real wedge fix; `-D` gated)

The "never shed local" rule is right as a **preference** and wrong as an
**absolute**. Replace the binary rule with a strict priority order over victims
(oldest-first within each tier):

1. non-local (relayed) txs — unchanged today;
2. local txs **already diffused** (served at least once to ≥1 peer — see the
   diffusion ledger below) and older than a grace age;
3. local txs beyond a **bounded local reserve** `L` (default e.g.
   `max(256, 10% of maxTxCount)`), oldest first;
4. only within the reserve is a local tx truly unsheddable — and then the
   candidate is rejected exactly as today.

Rationale: tier 2 sheds only what the network can re-request from a peer that
already holds it; tier 3 makes an N2C flood evict **its own oldest** instead of
wedging admission for the whole node, while the reserve keeps the operator's few
genuinely important local txs (pool regs, votes-adjacent) safe — those are
submitted in ones, not thousands. The wedge becomes impossible by construction:
above the reserve there is always a victim.

The diffusion ledger: `Mempool` records per held tx a small `servedToPeers`
counter (bumped by the provider on first serve per peer — one `Set<TxKey>`
membership the provider already computes). This also gives the D4 announce
priority its signal and finally makes "un-diffused local" measurable.

- Gate: `-Dcardano.bean.mempool.localShed=reserve:<n>` (absent = today's
  behaviour, byte-identical). Flip the default only after a soak.
- Risk: MEDIUM. Changes admission semantics; a shed local tx that was *about* to
  be pulled loses its slot (mitigated by tier 2 ordering + reserve). POOL-01
  decide-then-commit shape must be preserved (feasibility computed before any
  removal). The eviction still goes through the scratch-overlay replay, so
  correctness of the overlay is inherited from `admitWithEviction`.
- TDD: failing case = all-local pool at cap rejects (today's
  `Regression_closure_stall...` style pins stay untouched — add NEW tests);
  correct cases = tier order respected, reserve never breached, POOL-01
  invariants (`working == replay(held)`) hold after a local shed.

### I2 — honest backpressure on N2C submit (`-D` gated, pairs with I1 but independent)

Stock cardano-node **blocks** a `SubmitTx` until the mempool has room; bean
rejects instantly, which under a mechanical submitter becomes the 420/s hot
reject loop. Add a bounded hold: when admission fails for capacity (RESOURCE),
the N2C handler waits on `awaitChange` up to
`-Dcardano.bean.n2c.submit.holdMillis` (default 0 = today's instant reject) and
retries once room appears. The submitter sees latency, not a lie — and the
node stops burning cores on futile rejects.

- Risk: LOW-MEDIUM. Holds one virtual thread per pending submission; bound the
  concurrent held submissions (reject beyond, as today) so a hostile client
  cannot park unbounded threads.

### I3 — the count-cap reject must cost O(1) (independent, no semantics change)

Two hoists, both byte-identical in outcome:

- In `admitInternal`, before dispatching to `admitWithEviction`:
  `if (overCountCap && bytes + tx.size() <= maxBytes && !hasSheddableNonLocal())
  reject` — the full-mode twin of the relaxed branch's PERF-15 exit. Kills the
  10 k copy + 10 k hex per reject (§2.2).
- Pre-monitor gate in the N2C handler: consult a lock-free
  `rejectedForCountCapLockFree()` (published `cachedSnapshot.size()` +
  `cachedLocalOriginIds.size()`) **before** decoding and before taking the
  monitor. At worst one committed mutation stale — for a full-pool check that
  staleness is harmless (a race admits/rejects one tx that the next call
  settles).
- Risk: LOW. With I1 on, this path triggers only inside the reserve.

### I4 — TTL default (backstop; the coordinator's lane — recommendation)

A TTL is the **right backstop and the wrong primary fix**: with only a TTL the
node still wedges for the full TTL window, rejecting everything. Land it, but as
the safety net under I1/I2. Recommended default: **expressed in seconds and
converted via the loaded genesis slot length** (a fixed slot count means 2 h on
mainnet and 20 min on magic-164). Suggested value: 3600 s (1 h) — an unconfirmed
tx older than an hour is dead weight on any Cardano network (stock nodes hold far
less), and one hour bounds the worst-case wedge until I1 lands. Keep
`0 = disabled` for nets where the operator wants archival behaviour. If only a
slot count is wired for now, 3600 slots on magic-164 (1 s slots) is the same
statement.

### D3 — reconciliation: input-index fast path first, dependency graph second

The measured 0.01% useful work means the win is not a faster scan — it is **not
scanning**. Two stages, separable, each equivalence-gated.

**Stage R1 — the no-op detector (small, low risk, most of the win).**
Maintain under the monitor, updated on store/remove (O(#inputs) per mutation):

- `spentIndex: Map<Transaction.Input, String txIdHex>` — every input spent by a
  held tx (sound as a unique map: progressive-overlay admission already rejects
  a second spender of the same input);
- `expiryQueue`: min-heap of `(validity-interval upper bound, txIdHex)` for held
  txs with a finite upper bound (admission already proved the lower bound; only
  the upper bound can newly fail as the slot advances);
- `accountRelevant`: the held txs with withdrawals, and those
  `requireParentStateRules` cares about (pool regs, proposals, votes) — two small
  sets maintained on store/remove.

Per adopted block/chunk, `pruneConfirmed` computes:

```
affected = (confirmed ids ∩ accepted)                     ← already computed
         ∪ { spentIndex[i] : i ∈ block's spent inputs }   ← O(block spends)
         ∪ expired(expiryQueue, newSlot)                  ← O(expired · log n)
```

If `affected` is empty **and** `accountRelevant` is empty: advance the slot,
publish readiness, done — **no overlay rebuild, no scan**. This is sound because
`working`'s base (`validationBase`) is the *live* view — the block's spends and
produces are already visible through it, and if the block spent nothing any held
tx spends and confirmed nothing held, then `working == replay(held over base')`
still holds verbatim (the overlay layers only tombstones and outputs of held txs,
all untouched). Under the flood (plain payment txs, no withdrawals), ~all of the
377,908 re-validations and both O(mempool) overlay rebuilds per block vanish.

When `accountRelevant` is non-empty, the account half of the pass runs — but only
over `accountRelevant ∪ affected` in arrival order (the pass overlay carrying the
surviving account-relevant txs' effects, exactly `beginAccountsPass` shape), not
over the whole pool. When `affected` is non-empty, proceed to R2 (or, until R2
lands, fall back to today's full `revalidateIncremental` — correct and already
the status quo).

- Risk: MEDIUM-LOW, contained: the only new claim is "empty affected set +
  no account-relevant txs ⇒ the pass is a no-op", which is provable and cheap to
  shadow-verify: `-Dcardano.bean.mempool.reval.shadow=N` runs the full pass every
  Nth block and asserts the identical held set (log + counter on divergence,
  never a crash). Ship with shadow ON at a low N for a soak.
- TDD: equivalence property test — randomized held sets (chains of dependent txs,
  expiring intervals, withdrawal txs) × random blocks; assert `fastPath(held,
  block) == fullPass(held, block)` for the held set AND `working` contents. Plus
  a regression pinning the measured shape: 10 k unrelated txs + a foreign block ⇒
  0 re-validations, readiness republished within the same call.

**Stage R2 — targeted drop + incremental overlay maintenance (the full C6 graph).**
For a non-empty `affected` set, avoid the O(pool) rebuild too:

- Cascade: dropping tx D invalidates exactly the held txs spending D's outputs —
  `spentIndex[(D, ix)]` for each output index — recursively. A tx **confirmed**
  by the block does *not* invalidate its held children: its outputs move from the
  overlay into the base with identical entries (`entryOf` is deterministic), so
  children still resolve. Withdrawal/parent-state re-checks for the pass run over
  `accountRelevant` as in R1 — a dropped registrant/drainer is precisely a member
  of `accountRelevant`, so the cascade the progressive semantics require is
  covered without scanning payment txs.
- Overlay maintenance without rebuild, given `OverlayUtxoMap` over the live base:
  - confirmed tx T: delete T's produced outputs from the overlay layer (now in
    base) and T's tombstones (base no longer has those entries — verify
    tombstone-over-missing-base-entry is a no-op in `OverlayUtxoMap` before
    relying on it);
  - dropped tx D: delete D's produced outputs (they never existed) and D's
    tombstones (its inputs are live again — no other held tx can hold a
    competing tombstone, per the unique-spender invariant), then cascade.
  The invariant to prove: after maintenance, `working` is element-equal to a
  fresh `replay(survivors over base')`.
- Risk: HIGH — this is exactly where a wrong optimisation silently admits a
  double-spend. Gates: (a) lands only after R1 has soaked; (b) the same
  randomized equivalence property extended to compare full overlay contents;
  (c) the R1 shadow-verify covers it in production; (d) `-D`-selectable fallback
  to the full pass (`-Dcardano.bean.mempool.reval=full|indexed`).

R1 alone removes the measured CPU wall and the 17% forge-blind time (the pass
that holds readiness withdrawn becomes O(1) when nothing held is touched); R2 is
the depth-proof follow-up that keeps the worst case (a block that *does* touch
the pool) proportional to what it touched.

### D4 — outbound priority: announce un-diffused local txs first (small, `-D` gated)

`MempoolTxProvider.entriesFrom` serves strictly in arrival order. Under backlog,
give priority to local-origin txs with `servedToPeers == 0` (the I1 ledger):
serve those first (still dedup-guarded), then the arrival-order remainder. This
does not raise the §1.1 ceiling — nothing bean-side can — but it spends the
scarce 3-txid windows on the txs only bean holds, instead of on backlog every
other node is also announcing. Risk: LOW (ordering within a set the peer pulls
anyway; the cursor/dedup correctness contract is untouched — the `announced` set
remains the truth).

### D5 — don't leave a live bearer ingest-dead (small, follows D1)

With D1, teardowns become rare and genuinely peer-faulty. Remaining policy gap:
a dead tx responder on a healthy bearer is invisible to peer health. Cheap,
non-invasive step: count it (`recordConviction` already exists) and surface a
per-peer `ingest=dead` flag in the existing `[tx-ingest]` 60 s summary so the
operator sees which of "33 of 37 quiet" are dead vs merely quiet. Reconnecting
the bearer for outbound dials on ingest-death is deliberately NOT proposed —
the bearer carries our block egress (BEAN-ADR-20260817-01) and D1 removes the
observed cause.

---

## 4. What lands together, what is independent

| Change | Depends on | Risk | Default |
|---|---|---|---|
| D1 partial ReplyTxs | — | LOW | on (spec compliance) |
| D2 ingest-cap visibility/coherence | — | LOW | on (logging), cap-default change documented |
| I3 O(1) cap reject | — | LOW | on (no semantic change) |
| I4 TTL backstop | — (coordinator) | LOW | on at 3600 s equivalent, `0` opt-out honoured |
| I1 total shed order + diffusion ledger | ledger shared with D4 | MEDIUM | `-D` off |
| I2 N2C bounded hold | better with I1 | LOW-MED | `-D` 0 (off) |
| R1 no-op detector + shadow verify | — | MED-LOW | on, shadow at low N |
| D4 announce priority | I1's ledger | LOW | `-D` off |
| R2 dependency-graph maintenance | R1 soaked | HIGH | `-D` `indexed` opt-in |
| D5 ingest-dead visibility | D1 | LOW | on |

Suggested order: **D1 → I3+D2 → R1 → I1(+ledger) → I2 → D4 → D5 → R2**, with I4
in the coordinator's parallel lane.

## 5. Why this reaches the target

At 250 tx/s inflow on a 1 s-slot net: admission cost becomes O(1)-amortised
(I3, monitor no longer convoyed by rejects), reconciliation becomes O(touched)
per block instead of O(10 k) (R1/R2 — the 6–7 core burn and the 3.4–7.5 s
readiness blackouts go away), ingest from peers survives churn (D1), and the
pool depth self-regulates to what the network can actually drain (I1 sheds
diffused/excess-local oldest-first; I2 turns the excess into submitter latency
instead of node CPU). Outward diffusion stays protocol-bounded per peer —
"as fast as necessary" is met by not accumulating what cannot drain, and by the
Leios EB overflow path carrying bulk when bean is elected.

## 6. Not determined (stated plainly)

- The musashi peers' exact `TxDecisionPolicy` values were not read from their
  build's source; `req=3`/`ack≤10` is proven from the live wire and matches the
  upstream default, but a testnet-side override to a different-but-equal value is
  not excluded.
- Whether the flooder's "532 then stopped" was one specific partial-ReplyTxs
  teardown was not tied to a single log line (the flooder's own peer identity is
  NAT-folded into `10.2.0.1`); the mechanism and its 43 occurrences on that
  ingress in the flood window are proven.
- The per-item cost split *inside* a 3.4–7.5 s revalidate pass (LSM base probes
  vs `applyDelta` churn vs alloc/GC) was not profiled; R1 removes the pass rather
  than tuning it, so the split is moot for this design.
- Whether the peers' pull cadence collapsed because their own mempools were full
  (their state is unobservable from bean's logs); the aggregate ~5.5 tx/s network
  drain is consistent with network-wide saturation.
- `OverlayUtxoMap`'s tombstone-over-missing-base-entry behaviour (needed by R2's
  incremental maintenance) — flagged in §3/R2 as a precondition to verify, not
  assumed.

## 7. 2026-08-29 live RCA addendum — the at-cap admission convoy (I5)

With `-Dcardano.bean.mempool.txcount=10000` armed and the pool pinned at the cap,
the `[forge-readiness]` unreconciled windows grew from ~2.2 s (the documented
baseline at the same ~10 k depth, below the cap) to 25–60 s (observed 51041 /
54718 / 51290 / 60593 ms). They fell back to 2–4 s the moment the depth dropped
below the cap (TTL age-outs from ~12:08Z) — same build, same flags.

**Root cause (proven from the live log + offline measurement).** At the count
cap every *accepted* admission takes `admitWithEviction`: an O(pool) scratch
replay (each held input re-resolved through the live off-heap base), an O(pool)
accounts-pass scan, and an O(pool) commit rebuild. Measured at 10 k depth on an
idle dev box: **60 ms per at-cap admission vs 0.15 ms below the cap (410×), 89 MB
allocated per admission — the same cost as the whole reconciliation pass**
(`:benchmark:mempoolScalabilityProfile`, `admit-at-cap` vs `admit-fits` vs
`revalidate-incremental`). On the loaded producer, where the solo pass is
2.2–7.5 s, each such admission holds the monitor for seconds. The monitor is an
unfair `synchronized`, so these admissions *barge* ahead of the adopt-path
`pruneConfirmed`; the readiness window becomes `k × admission + pass` instead of
`pass`. The live log shows the barging directly: inside a 53.5 s window
(12:07:06→12:07:59Z) three eviction-admissions completed at 12:07:29, 12:07:40
and 12:07:59 — 11–19 s apart — while the reconcile only got the monitor last.
On the chained stress pool a single such admission also cascade-evicted **1,993
held txs in one commit** (`INSERT(evict) kept=8007`), emitting one WARNING line
per victim under the lock (61,861 EVICT lines in the log tail).

Ruled out: `localShedReserve` (windows persist with it disarmed — relayed
victims keep the shed path live), `reval.shadow` (fires only on no-op verdicts;
none at this depth), and R1's index maintenance (A/B bench of `b7d632a84` vs its
parent: within run-to-run noise, ≤ ~25 % on ops that were already O(pool)).

**Repro:** `nix develop -c gradle :benchmark:mempoolAtCapConvoy` — three phases
over one fixture. At 10 k on an idle box: below-cap reconcile p50 18 ms (≈ the
22 ms solo pass); at-cap-shed reconcile p50 456 ms / max 1.52 s (28–90× the
pass, purely queueing — and ingest throughput collapses 2583→608 admits, exactly
the live "ingest freezes during windows"); at-cap-reject p50 32 ms.

### I5 — at-cap reject policy (`-D` gated; landed with this addendum)

`-Dcardano.bean.mempool.atCapReject` / `Mempool.setAtCapReject`: at the tx-count
cap (byte budget fitting) reject the new transaction in O(candidate) — stock
cardano-node semantics (a full mempool hard-rejects) — instead of paying O(pool)
to shed the oldest for it. Scope mirrors the I3 exit: byte-budget pressure still
takes the eviction path (the #135 anti-wedge), duplicates stay idempotent, below
the cap nothing changes. Default OFF — today's shed-oldest behaviour
byte-for-byte. Regression: `Regression_at_cap_reject_policy_bounds_admission_cost`.

Residual after arming I5: the reconcile pass itself (~2–4 s live at 10 k) still
withdraws readiness once per adopted chunk — that is the pre-existing baseline,
and R1 (when its no-op verdict applies) / R2 (§3 D3) remain the levers for it.

## 8. 2026-08-30 addendum — I6, the at-cap incremental shed (O(closure) eviction)

I5 fixed the convoy but froze the pool: with `atCapReject` armed the ONLY drain
on magic-164 (~5 confirmations/s) is the TTL, and the TTL expires whole arrival
cohorts at once at ANY value (measured live at `maxAgeSlots=30`, ~337 tx/s
offered: `kept=2465` → `kept=0 dropped=2498` 62 ms later; 11,677 age-outs in the
window, at-cap rejects 0 — the pool never even reached the cap). Diffusion is
then bursty by construction: thousands of fresh txids, then none. What outbound
diffusion needs is continuous churn — at the cap, admit the new tx and evict the
oldest, in bounded time.

### I6 — at-cap shed-oldest (`-D` gated, default OFF)

`-Dcardano.bean.mempool.atCapShedOldest` / `Mempool.setAtCapShedOldest`: at the
pure tx-count cap (byte budget fitting) admit the candidate by evicting the
oldest shed-eligible transaction plus its dependent closure, in O(closure) —
never the legacy O(pool) scratch replay + commit rebuild.

**Mechanism.** Removing a held tx can only invalidate its *dependents* — the
held txs that transitively read its outputs — because the working overlay
layers exactly the held set's tombstones and outputs, and pass-replayed
account/cert/gov state is untouched by a tx that carries none of it. So the
shed (1) picks the oldest root the policy permits (non-local always; local only
within the I1 reserve headroom; never one that touches pass state), (2) sweeps
its dependent closure through the R1 watched-input index — upgraded from
refcounts to reader-id sets (`containsKey` semantics unchanged; set size = the
old refcount), so no parallel index exists — and (3) undoes exactly the
closure's overlay contributions in place via a new `OverlayUtxoMap.erase`
(revert a key to base visibility), journaling each touched key's prior visible
value so a rejected candidate restores the overlay bit-for-bit (POOL-01).
Commit goes through the store funnels. Each journal key is touched exactly
once (an intra-closure spend is its producer's erased output; no two held txs
spend one key), so the restore is order-independent.

**Bounds and degradation.** Wherever the shed cannot stay within its bounds —
no policy-eligible root, a closure member touching pass state, a closure past
MAX_EVICTIONS — it degrades to exactly the I5-style O(1) reject, NEVER to the
O(pool) legacy shed. **When both I6 and I5 are armed, I6 wins** (explicit in
`admitInternal`; the reject reason names `atCapShedOldest`). Byte-budget
pressure still takes the legacy eviction path (#135); duplicates stay
idempotent; below the cap nothing changes; default OFF is byte-for-byte
today's behaviour. Policy narrowing vs the legacy shed, deliberate: victims
are strictly oldest-first among shed-eligible (no diffused-local tiering), and
a pass-state-coupled closure rejects where legacy would shed — rare by
construction (flood traffic is plain payments), and the TTL remains the
backstop for a pass-state-coupled head.

**Measured (idle dev box, 10 k depth, off-heap LSM base).**
`:benchmark:mempoolScalabilityProfile`: `admit-at-cap` (legacy shed) 18.09 ms /
91.8 MB per admission → `admit-at-cap-shed-oldest` **0.161 ms / 94 KB** —
112× faster, ~980× less allocation, within 2.9× of `admit-fits` (0.056 ms).
`:benchmark:mempoolAtCapConvoy` (4 admit threads, reconcile each second, one
fixture): unthrottled, accepted admissions per 15 s phase 584 (`at-cap-shed`,
admit p50 27.5 ms, reconcile p50 362 ms / max 1.83 s) → **75,791**
(`at-cap-shed-oldest`, admit p50 0.2 ms, reconcile p50 387 ms — graceful
queueing under a ~5,000-accepts/s hammer, no longer per-op cost) with the pool
pinned at 10 k and churning; the deployment-shaped `at-cap-shed-oldest-live`
phase (200 tx/s, the live ingest ceiling) accepts every offered tx (2348/2348)
with the reconcile window at **p50 23.8 ms / max 42.8 ms ≈ the below-cap
baseline** (p50 38.7 / max 43.1) — versus the legacy at-cap p50 362 ms/max
1.83 s. Regressions: `Regression_at_cap_shed_oldest_is_bounded_and_incremental`
(six discriminators proven red against the legacy path) and the
`MempoolAtCapShedOldestModelTest` reference-model equivalence (random chained
admit/remove/revalidate sequences; held order + `working == replay(held)`
asserted after every step).

**Expected live effect.** At ~250–340 tx/s offered with `txcount=10000`, the
pool holds at 10,000 and churns at the inflow rate: every accepted admission
frees exactly as many slots as its closure and announces one fresh txid, so
outbound announcement is continuous instead of TTL-sawtoothed, and admission
never holds the monitor for more than O(closure). Arm it INSTEAD of (or on top
of — I6 wins) `atCapReject`; `maxAgeSlots` can then be relaxed back to a pure
backstop (e.g. 3600) since the shed, not the TTL, is what makes room.

## §9 — Live finding: consumer pipelining REGRESSES ingest under many sessions (2026-08-29)

`-Dcardano.bean.txsub2.ingest.pipeline` (commit `90eec9933`) benchmarked as a ~2x per-session win
— one round-trip per 10-txid window instead of two — and was armed live at 11:48Z.

Under real load against 24 concurrent provider sessions it does the opposite. Single-variable test
on the live producer, same generator, same offered rate (~330 tx/s), comparable log windows:

| pipelining | `[mempool] INSERT` in window | peak distinct ingest |
|---|---|---|
| on  |  4,137 |  ~81 tx/s |
| off | 16,415 | ~94.7 tx/s |

~4x more transactions ingested with the flag OFF. `REJECTED` was 0 in the pipelined window, so bean
was not refusing anything — it was not pulling. Disarmed live at 17:15Z.

Not yet root-caused. The isolated benchmark exercised one session; the regression appears only with
many concurrent sessions, which points at contention or at the in-flight window accounting rather
than at the round-trip saving itself. The flag stays default-off in code, so nothing ships broken.

Open question for whoever picks this up: whether the pipelined path serialises somewhere shared
across sessions, or whether issuing the ack-request early makes providers withhold the next batch.

RESOLVED — see §10. The regression was a measurement confound, not a pipelining defect: the ON
and OFF windows sat in different pool-headroom regimes. Within the pipelined window itself,
30-minute INSERT-relayed counts ranged from 199 to 219,640 (a 1,000× spread under one unchanged
config) — the count tracks the pool sawtooth (drain bursts opening headroom), not consumer
efficiency. The OFF comparison window (17:14–17:22Z) was the freshly restarted node re-ingesting
into an EMPTY pool (9,924 INSERTs in minute 17:14 alone). And the pipelined loop demonstrably
pulls >120 tx/s sustained against this very generator (13:00–13:30Z: 219,640 INSERTs). Pipelining
is safe to re-arm; on the loopback flood it is ~neutral (RTT≈0), its designed win is real-RTT
peers.

---

## §10 — 2026-08-29 RCA: ingest was never serialised; the at-cap gate starves the armed I6 shed (I7)

Evidence: bounded reads of the live darwin-2 node log (bundle `fb8187d24`, restarted 17:13Z,
flags: `txcount=10000`, `ingest.cap=10000`, `atCapShedOldest`, `maxAgeSlots=3600`) and the flood
generator's own log (`/tmp/leios-diffuse/master.log`; bean-wallet `flood`, 24 N2N sessions to
127.0.0.1:3003, `--rate 400 --independent`, i.e. loopback — the ~50 ms-RTT model never applied).

**Part A answer: nothing serialises the sessions.** The Loom thread dump (all 49 tx-ingest
sessions parked in `awaitPeer`, zero BLOCKED, zero in `Mempool.admit`) plus the generator's
15 s samples (`accepted-distinct` ≈ `offered-distinct` ≈ 300–310 tx/s sustained, `idle-sessions`
8–23 of 24, `queued-min=0`) show bean draining every session's queue and waiting on the
generator's own pacer. Single minutes reach 9,924 INSERT-relayed (~165/s) when the pool has
headroom — far above one session's ~93/s. The "one session's worth" aggregate was never a
parallelism ceiling.

**Where the offered ~300/s actually went.** The pool is a 10,000-deep bucket that drains at the
chain's real mined rate (`DROP-ON-REVALIDATE reason=input spent on-chain` — with input-deduped
generator txs that means THE TX ITSELF landed on-chain: ~19–30/s in the measured window, bursts
to ~70/s) plus evictions. Ingest fills it in ~30 s, then:

- `MempoolTxConsumer.receive` binned every further relayed tx **before decode** once
  `sizeLockFree() >= ingest.cap` — 65,536+ cumulative pre-decode drops on one counter by 17:28Z
  (power-of-two logging hid the volume; counters are per-consumer-instance, so the global figure
  is higher). NOT a REJECT line — hence "REJECTED=0" while hundreds/s were discarded.
- The few that slipped the (one-mutation-stale) gate reached `admit`, where the armed I6 shed
  worked exactly as designed (4,665 EVICT(at-cap-oldest) txs in 13 min).
- STRICT admission logs nothing on a reject and the consumer discarded the admit result, so
  at-cap count-rejects were equally invisible.

So the armed `atCapShedOldest` — built precisely so a full pool keeps churning — was starved by
the gate in front of it whenever `ingest.cap <= txcount`. Sustained INSERT-relayed collapses to
the pool's drain rate; every INSERT burst in the log is a drain burst (reval drop storm, setTip
clear, restart) being refilled at full pull speed.

**Fix (I7), flag-gated, default off:**

- `-Dcardano.bean.mempool.ingest.shedThrough` (`MempoolTxConsumer`): at the cap, when the
  mempool's I6 shed is armed (`Mempool.atCapShedOldestArmed()`, new lock-free read), the gate
  stands down and `admit` governs — the O(closure) shed displaces the oldest, so at-cap ingest
  tracks the pull rate (~300/s) instead of the drain rate (~30/s). Both flags required
  (fail-safe: without I6, an at-cap admit is a guaranteed reject that still costs
  decode+validation). Off = today's behaviour byte for byte.
- Visibility: the consumer now counts and (power-of-two) logs mempool refusals of relayed txs
  (`🛑 [tx-ingest] mempool refused N relayed tx(s); latest: <reason>`), and the 🚱 gate line names
  the shedThrough remedy. `FullNodeMain` warns at startup when the I6 shed is armed but the gate
  would starve it.
- Interim, no-rebuild alternative already available: `-Dcardano.bean.mempool.ingest.cap=0`
  disables the gate outright (admit-side I3/I5/I6 exits keep at-cap work bounded), at the cost of
  the gate's protection if the shed is ever disarmed.

**What to expect on deploy** (`-Dcardano.bean.mempool.ingest.shedThrough` next restart):
INSERT-relayed sustained at ≈ the offered rate (~300/s), pool pinned at 10,000 with
`EVICT(at-cap-oldest)` at ≈ the same rate, and the 🚱 counter flat. The 250+ tx/s *ingest* target
is then met; note the network's *mined* throughput (~20–70/s here) is a separate ceiling that no
consumer-side change moves — a tx now spends ≈ txcount/offered-rate ≈ 33 s in the pool before
eviction, so raise `txcount` if pool residency must cover slower mining.
