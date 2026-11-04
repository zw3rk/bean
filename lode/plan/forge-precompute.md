# Forge precompute: plan for items 1–4

Status: v2, 2026-10-28. It revises the v1 draft after a Fable review (APPROVE WITH CHANGES) and an
Astra review (REJECT). Both reviews are in `bean-agent-work/claude/forge-precompute/`.
Mode: BUILD. Each item is a runnable slice behind a default-off flag.
Base: `port/forge-latency-20261028` (`1c60d7816`), the code live on darwin-2 as `0f9274efb`.
Owner goal: forge and land ≥95% of led slots on the Leios testnet (magic 164).
All file:line references are to the base sha.

## Why

The live build already precomputes the leader schedule (VRF), the KES evolution and the RB body on
the current tip (`ForgeBodyPrebuild`, keyed by `ForgeBodyKey`). On a pre-build hit, forge work ends
12–60 ms after slot start. The network then adds an estimated ~0.75 s. That estimate came from
darwin-5, whose clock was 2.02 s behind on 10-28, so re-measure it with the offset applied.

The remaining cost sits on paths where the pre-build is missed or cannot help. These are prior
anecdotes from the 10-28 session, and Step 0 confirms them:

- **`miss(tip)`.** A block was adopted between the pre-build (S−400 ms) and S. The forge then packs
  fresh at S, which takes about 150–250 ms under the flood.
- **Pending-wait `adopted`.** The forge waited for a known block H, then packed fresh on it, with
  at least 150 ms reserved in the slot for that build (`ForgePendingWait.java:63,232`).
- **TIP_MOVED re-forge.** The pre-build entry is single-use (`ForgeBodyPrebuild.java:226`), so the
  re-forge always packs fresh.
- **Pre-build hit.** The EB is still built at slot time. `Built` caches only the overflow list
  (`ForgeBodyPrebuild.java:60-64`), and `prepareOverflow` runs inside `evolveBuildSignAppend`
  through `reserveFor` (`ForgeLoop.java:1375-1396`). It shows up in the `body_build_ms` column.

### Corrections from review

- **No `miss(cert-bytes)` live.** Production wires `leiosCertSource = null`
  (`ProducerWiring.java:3202`), so `extraBodyBytes` is constant there. A certificate RB never calls
  the body supplier at all (`ForgeLoop.java:1375-1376`). v1 item 2b, "build both certify variants",
  is therefore dropped (see item 2).
- **A subsequence check is not a validity proof.** The fresh path re-judges the packed subset with
  `Mempool.retainForgeable` (`ProducerWiring.java:647-652`). Its contract (`ForgeRetention.java:44-65`)
  shows why a subset of a valid held set can be invalid: the withdrawal-drain case and UTxO chains.
  Item 3's commit gate now reruns that same pass.
- **Speculative builds ship unsigned first.** KES signing stays at the slot, under the ForgeLoop
  monitor. `kesKey` and `kesKeyPeriod` are separate volatiles mutated under that monitor
  (`ForgeLoop.java:306-307,1795,1846`). Pre-signing is out of scope unless the existing
  `kes_sign_ms` column shows it matters.

## Safety invariants (bind every item)

- **I1 — publication ordering is unchanged.** A prepared body or EB reaches `ChainDb.addBlock`,
  `PendingHeaderBuffer`, `blockPushSink` or `LeiosRelayStore` only through the commit path, after
  the `prev == tip` append succeeds (`ForgeLoop.java:1605-1651`). An aborted attempt releases its
  reservation (`:1733`).
  - Known existing window, documented here and not widened: ChainDb wakes the ChainSync responders
    before the EB is published (`ChainDb.java:744-759`, `ForgeLoop.java:1605-1617`). Publication
    failure after append is tolerated (`LeiosProducerService.java:3372-3382`).
  - Item 2a adds a test where a peer fetches immediately and where publication fails.
- **I2 — at most one block per (pool, slot) is appended.** A latch keyed `(pool, slot)` lives in
  the ForgeLoop append path.
  - It is set immediately after a successful append, before any callback that can throw.
  - It is checked before every append attempt and survives a rollback of our own block within the
    slot. It is cleared only at slot end.
  - Today the retry loop runs only while `forged.isEmpty()` (`:1044-1050`), so this is insurance.
    It becomes required once more than one prepared candidate exists.
- **I3 — the authoritative checks are unchanged in strength.** A reused body passes the same final
  checks as a fresh one:
  - era, KES window, the `certifyFor` decision at the slot (including the opt-in decline)
  - `BLOCK_TOO_LARGE`
  - EB reservation under the notifier monitor
  - for a body prepared on another state, a `retainForgeable` pass against the actual parent
    state (item 3)
- **I4 — no off-monitor key use.** No worker thread reads `kesKey` or `kesKeyPeriod`. Signing
  stays inside `evolveBuildSignAppend`, or the new `appendPrepared` path, under the ForgeLoop
  monitor.
- **I5 — every flag defaults off** (OWNER 10-14, "count first, then flip"). Item 3 ships in shadow
  mode first.
- **I6 — memory is bounded.** At most 2 prepared candidates per pool per slot, dropped at slot end
  or on take. Per-tx records are bounded by stated numbers (item 1).
- **I7 — `certifyFor` runs only on the forge thread, once per slot.** It has thread-local veto
  state (`LeiosProducerService.java:702,3667-3672`) and a per-slot counter (`:3640-3645`). Pre-build
  code may read certify *inputs* but never calls `certifyFor`. It does not call `certificateFor`
  early either, because that can finalize and freeze a certificate (`:1525-1540,1557-1574`), which
  changes when signers and evidence are chosen.

## Step 0 — baseline (instrument first; no product change)

Use what already exists. Collect over ≥ 60 led slots on darwin-2, flood on and flood off:

1. **Pre-build counters:** `bean_forge_prebuild_{hits,misses}_total` by reason.
2. **Pending wait:** `bean_forge_pending_wait_total` by outcome, and
   `bean_forge_pending_wait_ms_total`. Take counter deltas between samples; never read a
   cumulative counter as a rate.
3. **Forge stages:** the WP3b forge CSV columns `forge_gate_ms, tip_read_ms, body_build_ms,
   body_hash_or_cert_ms, header_body_ms, kes_sign_ms` (`ProducerService.java:312-313,585-588`).
   Report these as distributions split by hit and miss. The log line's `kes=` is tSign−tVrf, which
   includes the gate wait. It is an upper bound, not a measurement.
4. **Phase timers:** switch on the default-off `forge-phases` and `forge-eb-phases`
   (`ForgePhaseTimers.java:49-101`) and the append split.

Two new instruments, small and default-off, committed before any item:

5. **Adoption-to-ready latency:** from a tip change to `Mempool.revalidatedAt()` matching it
   (`ForgePendingWait.Readiness`).
6. **Per-H timeline:** one line per pending-wait slot, with each offset measured from slot start:
   header noticed, body fetched (hash-verified, `MultiPeerFollower.java:5767-5774`), adopted,
   mempool ready, our forge done.

Then:

7. **Classify every miss since `0f9274efb`** from the adoption ledger: VRF race, pending parent,
   tip moved, or packer/size refusal. Use darwin-5 times corrected by a `sntp` offset taken the
   same day.
8. **Measure admission cost** (item 1 moves work there), plus allocation and GC.

**Exit.** A table of miss reasons and stage distributions. That table decides the order of the
items (see "Order"), and every target below is provisional until it exists.

### Step 0 first snapshot (2026-10-28, 07:24–08:38Z)

Conditions: `0f9274efb`, flood on (mempool at its 10,000 cap), `phaseTimers=true`. This is one hour
of data, too short to settle the order, but it changes the default.

| Signal | Value |
|---|---|
| Led slots through the gate | 18, all forged |
| `bean_forge_prebuild_hits_total` | 18, with 0 misses |
| `bean_forge_pending_wait_total` | `none`=18; `adopted`, `timeout`, `skipped` all 0 |
| TIP_MOVED / re-forge | 0 |
| Gate skip on a lost VRF tiebreak | 1 (slot 893048) |
| Forge done after slot start | 28–81 ms |
| `body_build_ms` (hits) | 17.6–64.2 ms |
| `forge-eb-phases total` (slot time, inside `body_build_ms`) | 22.7–49.4 ms. Largest parts: `ebRefHash` 7–14, `ebLoop` 5–15, `ebClosure` 3–6, `ebStandalone` 2–4 ms |
| `kes_sign_ms` | 0.13–0.39 ms |
| `body_hash_or_cert_ms` | 0.3–0.8 ms |
| `append_ms` | 9–21 ms. This is mostly the EB commit, which runs after the header is already out |
| Pre-build itself (`forge-phases`, before S, off the forge path) | 134–155 ms: `refScriptBudget` 89–103 (`rbLookupMs` 82–96), `reservedFilter` ~12, `retainForgeable` 10–13, `ebRefScriptCap` 12–15 ms |

What this snapshot shows, and what it doesn't:

- **This testnet's load is not representative** (OWNER 10-28). It has one topology, one minority
  forger, our own flood, and an hour that happened to be quiet. A zero count here is no reason to
  drop an item. The paths items 4a and 3/4b target occur whenever another pool's block lands close
  before our slot. They will be more frequent with more forgers, slower propagation or heavier
  blocks. So every item stays in scope. Field counts set the order, never the inclusion.
- **Item 2 has a measured payoff at slot time today.** Preparing the EB at slot time is about 40 ms
  of the ~50 ms forge on *every* forge.
- **KES pre-signing stays out**, for a reason that doesn't depend on load: signing costs
  0.1–0.4 ms, a fixed cost per signature. Pre-signing would add the I4 monitor and key-state risk
  for no gain.
- **Item 1 is off today's hit path.** It shortens the pre-build (the 82–96 ms of reference-script
  lookups) and every miss path, which is how fast 4a's re-build and 3's speculative build can be.
  Its value rises with the miss rate.
- **Items 4a and 3/4b are tested under induced conditions, not waited for** (see "Scenario
  harness"). Field counts on darwin-2 then show how often each path fires in practice.

### Scenario harness (needed for 4a and 3/4b; useful for 1 and 2)

The target paths are rare on the current testnet, so the harness creates them on purpose:

- **Local, deterministic harness** (no live system). Build it on the existing ForgeLoop/
  ProducerService test seams (`ForgePendingWaitTest`, `Regression_prebuild_forge_body`,
  `ForgeLoopTipMovedReforgeTest`). It uses a flood-shaped mempool of 10,000 txs.
- **Scenario A, `miss(tip)`:** a parent is adopted and the mempool reconciles at S−Δ, for Δ swept
  over 0–400 ms.
- **Scenario B, pending parent:** H's header arrives at S−Δh, its body Δb later, and adoption
  Δa after that. Sweep Δh, Δb and Δa, and vary H's content: plain, with conflicts, certified, cert
  or withdrawal transactions.
- **Scenario C, TIP_MOVED:** a block is adopted while our build is in flight.
- **Output** for each scenario and each flag setting: "our block ready" relative to S and to H's
  adoption, the gate outcome, and the validity of the forged block (`BlockValidator` on the parent
  state).
- This gives each item a before/after number that doesn't depend on network luck. The darwin-2
  field counts then show how often each path fires in practice.
- **Optional, later, separate approval:** a multi-producer devnet run with injected propagation
  delay, for an end-to-end race-loss rate.

## Item 4a — re-arm the pre-build when the mempool reconciles (no speculation)

**What.** Today the pre-build runs once at S−`prebuildMs`. If a block is adopted before S, the
entry misses with `tip`. Instead, re-run the pre-build each time the mempool reconciles at a new
tip inside [S−`prebuildMs`, S−margin].

- The trigger is `Mempool.revalidatedVersion()` / `awaitRevalidatedChange` (the same `Readiness`
  the gate uses, `ProducerWiring.java:416-440`).
- A raw tip change is the wrong trigger. A build started between append and reconcile is discarded
  by the post-build key check (`ForgeBodyPrebuild.java:206`).

This is today's pre-build on an adopted, reconciled tip, so no new correctness argument is needed.

**Attempt lifecycle (fixes current races).**
- **Request generation.** Every `prebuild(slot)` call gets a monotonic generation. An entry stores
  its generation, and only the latest generation for a slot may publish.
- **Tombstone.** `take(slot)` records a consumed-slot tombstone. A worker that finishes after
  `take` cannot publish for that slot (`ForgeBodyPrebuild.java:201-209,221-226`). A TIP_MOVED
  re-forge therefore still builds fresh.
- **Coalesce, don't drop.** Today a request is dropped while any build runs (`:167-169`). Instead,
  keep at most one pending follow-up request and run it after the current build. The stale build
  rejects itself at the key check.
- **Expiry and shutdown.** Entries and pending requests are dropped once their slot is past, and
  on `close()`.

**Scope.** This covers `miss(tip)` only. A block adopted during the post-S pending wait is out of
4a's reach, because the wait runs inside the gate after S (`ForgeLoop.java:1015`). The wait's
cold-build reserve stays in place.

**Tests.**
- A reconcile before S gives a hit on the new tip.
- A reconcile while a build is in flight: the follow-up runs and the stale build doesn't publish.
- A worker finishing after `take` doesn't publish (tombstone).
- A reconcile after the margin falls back to a fresh build.
- TIP_MOVED still builds fresh.
- `ProducerServicePrebuildTriggerTest` and `Regression_prebuild_forge_body` still pass.

**Flag.** `cardano.bean.forge.prebuildRearm` (default off).

**Hypothesis.** Most `miss(tip)` slots become hits. Validate against the Step 0 count.

## Item 1 — per-transaction forge facts, computed once

**What.** Cache the facts the packer and EB builder re-derive on every forge. Each fact is checked
against its own encoder:

- the tx id
- the 3-element block-transaction size (`Mempool.java:7542-7545`)
- the W42 non-segregated entry size (`BlockPacker.java:213-225`). It includes the validity flag and
  differs from the 3-element size.
- ex-units
- per-input reference-script facts (below)

**Reference-script facts.** Cache only **resolved** facts, keyed by `TxIn`:
- An input that resolved to an output carries that output's script size, possibly 0.
- An input that is unresolved now (its producer is a held tx) is recorded as unresolved, never
  as 0. It resolves later.
- The total for each transaction keeps the current rules:
  - deduplicate within a transaction's own input set
  - never deduplicate across transactions
  - resolve against earlier outputs and collateral returns only above protocol major 10
    (`LedgerValidator.java:3725-3745,3815-3825`)
  - memoize only when the parent resolves every input (`ProducerWiring.java:934-945`;
    `LedgerValidator.java:3773-3801`)

**EB closure entry.** Compute it lazily on the transaction's first EB inclusion, not at admission.
Most transactions ride the RB. Key it by wire generation.

**Where computed.**
- On every admission path, including the Dijkstra seam path that skips `validate`'s group
  (`Mempool.java:7583`).
- Across all hierarchy levels (`Mempool.java:7726-7742`).

**API.**
- An immutable record in `ledger-conway`, visible to both `consensus` (`BlockPacker`) and
  `node-app`.
- It exposes read-only views (no per-call clone of `rawBody`/`rawWitnessSet`,
  `Mempool.java:353-372`).
- It is bound to the exact transaction and envelope bytes and to the wire generation.

**Memory.** State the bound before merge. Step 0 measures the per-entry cost × the 10,000 cap.
Count the input maps, old snapshots and prepared candidates too. Producers run at `-Xmx3g`.

**Tests.**
- Each size equals its own encoder over the dataset corpus and over a flood-shaped mempool.
- The reference-script total equals `LedgerValidator.referenceScriptsSize`, including unresolved
  inputs, chained held transactions, major 10 vs 11+, and collateral returns.
- Packer differential: the same selection and the same body bytes with the cache and without.
- The existing `Regression_forge_refscript_budget`, `Regression_dijkstra_eb_refscript_budget` and
  packer-size regressions (`8966c2b15`, `9131c0b55`) still pass.

**Memory bound (as built).** The facts live in one `TxForgeFacts` per held `Mempool.Tx` and die with
it; there is no global cache.
- Every held tx: about 32 B for the fact holder plus its reference-script record.
- Only a tx an EB build has visited: a copy of its served bytes plus about 56 B for the `TxRef`.
- Upper bound: about the mempool byte cap (the served-bytes copies) plus about 1 MB per 10k txs
  (holders, records, refs).

**Status as built (`-Dcardano.bean.forge.txFacts`).**
- Done: the parent-only reference-script size, and the EB closure entry keyed by wire generation.
- **Still open in this item:** the tx id, the 3-element block-transaction size, the W42
  non-segregated entry size and ex-units are not cached. They are cheap, or were not measured.
- With the flag on, the `forge-eb-phases` `ebStandalone` mark disappears: the cost moves to
  `ebClosure` and `ebRefHash`.

**Flag.** `cardano.bean.forge.txFacts` (default on since 2026-11-04 after a 12 h live A/B on
magic-164: 171 forges, 0 lost, certifying-path forge median 305 → 199 ms, prebuild-miss
334 → 221 ms; `=false` restores the old path exactly).

**Hypothesis (provisional).** The fresh `body_build_ms` drops by the share Step 0 attributes to
size/lookup/encode work, at an admission cost that Step 0 also measures.

## Item 2 — pre-build the EB (v1's 2a; 2b dropped)

**Split `forgeUnpublished`.** Today `UnpublishedEb` means "already reserved", and
`forgeUnpublished` filters, selects within budget and reserves under one monitor
(`LeiosProducerNotifier.java:269-282,303-389,530-546`). Split it in two:

- **`PreparedEb`** (new, unreserved). It holds:
  - the exact selected tx ids and bytes, and the closure bytes and announced hash and size
  - every limit it was built under: wire generation, reference capacity, tx-byte capacity,
    execution units, expiry slot, reference-script cap (`LeiosProducerService.java:3424-3438`)
  - the `reservationViewToken` it observed (`LeiosProducerNotifier.java:504`)

  The pre-build computes it alongside the RB body, without the notifier monitor.
- **`reservePrepared(slot, PreparedEb, rbSelection)`.** It runs at slot time, under the notifier
  monitor, as one atomic check-and-reserve:
  1. `releaseExpired(slot)` and the `MAX_ACTIVE_RESERVATIONS` check run here, as today (`:303,482`).
  2. The view token is unchanged, or else every selected id is re-checked as unreserved.
  3. Every id is still in the held set at the reconciled point, and every limit is unchanged.
  4. The RB selection and the EB selection are disjoint, and the RB selection is unreserved.
  5. If all of that holds, reserve exactly that set and return today's reserved `UnpublishedEb`.

  If any check fails, fall back to today's `forgeUnpublished` on the *whole* RB/EB split.

**As built.** Checks 3 and 4 above (still held, RB/EB disjoint) are not repeated inside
`reservePrepared`. They are carried by the overflow-list identity (the prepared EB is used only for
the exact list the body hit produced) plus the body pre-build key checked at `take`. That is correct
only for that candidates list, and the wiring guarantees it by identity. `reservePrepared` itself
checks the slot, the limits and that the live reserved-id union equals the one read at prepare.

**Ordering.** The header is encoded and signed after `reservePrepared` succeeds. Publication stays
after the append (I1).

**Certify.** Unchanged. A ready certificate gives an empty-body certificate RB built at slot time:
a header encode plus a KES sign, with no body. The opt-in decline is preserved. 2b is reopened only
if Step 0 shows `miss(cert-bytes)` > 0. Then the simpler fix applies: a plain body packed under a
*larger* reserve still fits, so treat it as a hit.

**Tests.**
- The prepared EB hash and announcement are byte-equal to the slot-built ones.
- `reservePrepared` refuses on each of: a duplicate id, capacity exhausted, an expired reservation,
  a token change with a conflicting id, a tx dropped from the held set, or an RB/EB overlap.
- Abort releases exactly what was reserved, and no EB is published on abort.
- An immediate peer fetch and a publication failure behave as documented under I1.

**Flag.** `cardano.bean.forge.prebuildEb` (default off).

**Hypothesis (provisional).** On hits, `body_build_ms` drops by the `prepareOverflow` share
measured in Step 0.

## Item 3 + 4b — speculative unsigned build on the pending parent H

**Trigger. All must hold:**
- The follower's best validated candidate H is exactly tip+1, with `H.slot < S`.
- **`H.prevHash == T.hash`.** `BestCandidateTip` carries no parent hash (`ForgeSyncGate.java:132`),
  so add the fragment tip's parent hash to it.
- **H's body is fetched and hash-verified.** This needs a new seam that hands the verified-but-
  unadopted body to the pre-build thread (`MultiPeerFollower.java:5767-5774`). H is
  header-validated only. Its body has not passed the ledger yet.

**Do not speculate** (count each reason) when:
- H is `leios_certified`. Adoption applies the certified EB's closure, with ledger effects not
  visible in H's own wire transactions (`BlockValidator.java:2776-2783`).
- Any level of any transaction in H carries certificates, withdrawals, direct deposits, governance
  proposals or votes, treasury donations, or a hierarchy form we don't recognise. Walk every
  level (`Mempool.java:7726-7742`; `Mempool.java:5481-5486`; `LedgerValidator.java:8121-8127`).
- H's epoch ≠ S's epoch, or `ledgerBoundaryAhead` holds.
- `mempool.reorgInFlight()`.
- H was forged by one of our own pools. Self-adoption is immediate, so speculation buys nothing.

**Optimistic set (a starting point only; the gate decides).** Take the held set reconciled at T and
remove:
- H's transactions
- any tx whose spending, **reference** or collateral inputs intersect the inputs H actually
  consumes, across all levels and including collateral for H's phase-2-invalid txs
- descendants of the *conflict-removed* txs

Do **not** remove descendants of txs included in H: their outputs now exist on chain.

**Build.** Pack, then `retainForgeable` against the T-state and prepare the EB (`PreparedEb`),
both for `prev = H.hash`, `blockNo = H.blockNo + 1`. **No signature.** Store the result as a
candidate keyed by parent hash.

**Commit gate.** It runs at H's adoption, inside the pending wait or at S, on the forge thread,
through a new `ForgeLoop.appendPrepared` path. Use the H-candidate only if all of these hold:
1. `tip == H`, and the mempool is reconciled at H (the existing `Readiness`).
2. **`retainForgeable(held(H), candidate.rbSelection, rewardAccounts, forgeValidationState(S))`
   drops nothing.** This is the same lock-free pass the fresh path runs
   (`ProducerWiring.java:647-652`; T22), applied to a block-sized subset.
   - Entries are compared by `(txId, valid)`, because a rebuild re-adds and re-derives phase-2
     verdicts (`Mempool.java:5063-5068`).
   - The validity interval is judged at S.
   - The EB selection gets the same re-judge, after the RB selection's effects are applied
     (descendant withholding plus the EB reference-script budget). The RB and EB selections are
     disjoint.
3. **The speculative key holds.** `ForgeBodyKey` is not compared as-is: adopting H bumps both
   `publishGeneration` (`Mempool.java:6876-6882`) and `forgeSourcesGeneration`
   (`Mempool.java:1957-1960`, bumped at every re-judge). The speculative key specifies each field:
   - `tip` and `reconciled` must equal H.
   - `publishGeneration` and `sourcesGeneration` are replaced by gate 2.
   - `viewEpoch`, `ledgerEpoch`, `ratifyEntered`, `major`, `pparams`, `limits`, `extraBodyBytes`,
     `ebRefScriptCap` and `benchGeneration` must be equal.
   - `reservation` is replaced by `reservePrepared`.
4. `reservePrepared` succeeds (item 2).
5. **`appendPrepared` reruns the authoritative checks** (I3) under the ForgeLoop monitor:
   - era, KES window, and `certifyFor` at S. If the decision is EMBED or the decline, the
     candidate is discarded.
   - body hash, then header encode and KES sign
   - size check, then append with the I2 latch
   - the same `finally` release as today

   On any failure it builds fresh on H, as today.

**Shadow mode first.**
- Build the candidate and evaluate gates 1–4, but always forge the fresh body.
- Log `spec-parent: gate=pass|fail(<reason>) sameSelection=…` per eligible slot, plus a periodic
  coverage count (pass / eligible / pending-wait slots).
- Off the forge thread, validate the would-be block with `BlockValidator` against the adopted
  post-H state.
- **Flip on darwin-2 only after** zero `gate=pass ∧ invalid` cases *and* a coverage that justifies
  the code (both judged on real data). The validity argument is gate 2. The shadow run tests the
  implementation and measures coverage; it does not replace that argument.

**4b. Candidate set.**
- `ForgeBodyPrebuild` holds at most one entry per parent (T, H) per pool.
- `take` picks the entry whose parent equals the tip at take time.
- Every entry is dropped at slot end.
- Unused candidates are never logged as forged.

**Timing condition.** Item 3 pays off only if the speculative build finishes before H is adopted
*and* "adopted → mempool ready" is short. Measure both in scenario B (harness), using the timing of
the code itself rather than network luck. Confirm them in the field with instruments 5 and 6.
If reconciliation itself takes ≥ 100 ms, gate 1 dominates. In that case, the next step is making
reconciliation faster or designing a gate on H's UTxO diff. That is a separate design with a
separate review, and item 3 keeps its place in the order.

**Tests.**
- **Optimistic-set units:** spend, reference and collateral conflicts; a tx of H included; a
  descendant of a conflict-removed tx (removed); a descendant of an H-included tx (kept); and each
  no-speculate reason.
- **Gate 2 counterexamples:** the drain case (A drains in H's context, B withdraws 0) and a chain
  whose producer was dropped. The gate must refuse both.
- **Differential:** random mempools and H. When the gate passes, the block validates under
  `BlockValidator` on the post-H state. When it fails, the fresh path runs.
- **I1:** an aborted candidate never reaches a sink (spy sinks on ChainDb, the header buffer, block
  push and the relay store).
- **I2:** two candidates, the tip flips between them, exactly one append happens; and a rollback
  of our own block within the slot does not lead to a second append.
- **`appendPrepared`** refuses when `certifyFor` at S disagrees with the candidate.
- **Interplay:** `ForgeLoopTipMovedReforgeTest`, `ForgePendingWaitTest` and
  `ForgePendingWaitReadinessTest` still pass.

**Flag.** `cardano.bean.forge.speculativeParent=off|shadow|on` (default off).

**As built (shadow slice).** Shipped: the optimistic set (`OptimisticSet`), the field-by-field
speculative key (`ForgeBodyKey.speculativeFirstDifference`), the unsigned speculative build through
the production body builder (`SpeculativeShadow`, `BodyCtx.prebuildSpeculative`), the commit gate
(gates 1-3; the `retainForgeable` re-judge of gate 2 with the EB judged as the RB's continuation;
the RB and EB reference-script budgets re-run on the post-H state; the candidate's parent equals
H), the shadow comparison counters `bean_forge_speculative_total{result=...}`,
`ForgeLoop.appendPrepared`, and the I2 latch (`appendedSlot`, refusal reason `ALREADY_APPENDED`).
Not shipped: gate 4 in shadow (`reservePrepared` would reserve), the caller of `appendPrepared`
(`on` is reported as shadow), and the would-be-block validator seam in production
(`SpeculativeShadow.Validity`). `gate_pass_invalid` must stay 0; `disagree:<reason>` names every
other eligible slot.

*Execution.* Speculative builds run on the pool's own pre-build executor (one thread), queued
after the plain pre-build: the shadow is armed by `ForgeBodyPrebuild.prebuild(slot, ...)` only
after the plain request was made, so a plain build is always ahead of it, and a plain request that
arrives during a speculative build waits behind it (at most one speculative build, never dropped).
At most one speculative task is queued; it builds the latest offer, and a build checks that its
offer is still current before it starts and before it stores its candidate.

*Feed.* One process-wide `PendingParentFeed`. `NodeFollower.flushBatch` (after the fetched-body
check) and `MultiPeerFollower` (after `CheckedFetch.Verified`) offer a block whose parent is the
tip, before the ledger and `addBlock`, fire-and-forget. The transactions decode lazily on the
shadow worker. `ownPool` is the issuer hash against our cold keys; `leiosCertified` comes from the
header (unknown reads as certified); the epoch comes from the wiring's `EpochSchedule`. The
shadow compares an offer only when `h.slot() < armedSlot`, and picks up the feed's latest at arm.

*Slot end.* A TIP_MOVED re-forge keeps the record: the first attempt on T notes it, the attempt on
H is compared. A record whose slot is over is counted at the next arm or forge:
`skipped:tip-not-h` when only T attempts were seen, `skipped:stale` when the supplier never ran.

*Memory bound (I6).* Per pool: one `Seen` (the offer: H's hash, the lazy decode closure and the
`BlockView` it captures, i.e. one block's bytes, at most `maxBlockSize` ~ 90 kB), one `Candidate`
(the RB and EB selections as references into the held set, the raw RB tx bytes, one `ForgeBodyKey`,
and an unreserved prepared EB), one queued task. Both are replaced by the next offer and dropped
when taken or at the next slot. The feed holds one latest offer for the whole process. Counters
are a fixed set of names.

## Guards the items must keep (from the `test/forge-fast-path-guards` owner, 2026-10-28)

These are upper bounds and on/off contracts. Change one only deliberately, with a stated new bound.

- **`Regression_forge_work_budget`** (`b3cb57903`). It runs a 3,000-tx mempool through the
  production body builder over a counting parent UTxO, and bounds the lookups:
  - the RB walk does ≤ 1 base lookup per (tx, input or reference input)
  - the EB walk does ≤ 1 lookup per chained tx
  - the whole build does ≤ 2 × (RB bound + chained)

  Item 1 can only lower these. **Pinned:** with the pre-build on and a poison bench, the
  *slot-time* call does 0 base lookups and 0 packer invocations. So item 2's `reservePrepared`,
  and item 3's gate on the 4a/hit path, must check only generations, reservations and ids, with no
  re-resolution through the parent base. Item 3's `retainForgeable` gate runs on a *different*
  parent's candidate, so it is not the pinned hit path. State its lookup bound explicitly.
- **`Regression_chaindb_no_disk_io_on_caller_thread`.** `ForgeLoop.appendPrepared` leaves the
  settle append and the durability force to the settler thread, the same as `addBlock`.
- **`ProducerProfileContractTest` plus `producer-profiles/darwin2-leios.properties`**
  (`f29c04895`). It requires the live flags for the pre-build (400 ms, with a bench), the pending
  wait (400 ms), the phase timers and the lookup bounds.
  - New default-off flags don't break it. When an item is enabled live, add its flag to the
    profile together with an assertion.
  - Add every new fast path to the `ForgeFastPaths.line` boot line, using the wiring's own
    predicates: `prebuildEb=on|off(<reason>)`, `rearm=…`, `txFacts=…`, `speculative=off|shadow|on`.
- **`test/producer-loop-sim-clock`** (landing soon). It adds the `LoopClock` seam in
  `ProducerService.runConsolidated`/`waitForBoundary`/`prebuildNextLeaderSlot`, and a
  package-private `ForgeBodyPrebuild` constructor that takes an `Executor` (null = the WS78
  worker). Item 4a keeps both. The scenario harness should drive time through `LoopClock`.
- **`perf/forge-bench-slo`** (landing soon). It adds `ForgeBodyBench` (`make forge-bench`, a
  10,000-tx fixture):
  - Hard bounds: RB lookups ≤ 10,050 and EB lookups ≤ 1,000. It fails if either walk's counters
    are missing.
  - The hit scenario must report `prebuilt=hit`. The ms budgets are advisory.
  - `scripts/forge-slo.py` checks the live CSV.

  Item 2 must show up in the bench's hit path. 3/4b in shadow mode must not change the
  `prebuilt`/forge outcomes the SLO checker reads.

Base each item's branch on the master sha that carries these guards, once its owner reports it.

## Order, ownership, rollout

1. **Step 0:** the baseline and the two new instruments.
2. **Merge the port** onto `master`, with the full suite green on the exact sha.
3. **All four items are built.** Field counts set the order and the targets, not the inclusion
   (OWNER 10-28). Order:
   1. **Item 2.** Measured payoff: about 40 ms of every forge.
   2. **The scenario harness**, then **4a**, measured on scenario A.
   3. **Item 1**, measured as pre-build and miss-path build time on scenarios A and B.
   4. **3/4b in shadow mode**, measured on scenario B. Then 3/4b on, after the shadow
      disagreement check on real data.
4. **Per item:**
   - one worktree, a Sonnet implementer and a Fable review
   - for 3/4b and the I2 latch, also an independent Astra review
   - deploy it alone to darwin-2 (`deploy/leios/<UTC>`) and measure it against Step 0, using
     matched warm workloads and counter deltas, before starting the next item
   - read bounded log tails only (runbook)
5. **Success:** a landed rate ≥ 95% over 24 h including flood periods. Otherwise, the miss
   classification names what remains.

## Non-goals

- Leadership, tie-breaking, `certifyFor` rules, the open-EB policy, packer prefix-vs-skip
  semantics, vote timing.
- KES pre-signing (unless `kes_sign_ms` justifies a separate design under I4).
- Publishing headers before the append, or early relay push.
- The UTxO-diff commit gate (see item 3's timing condition).
