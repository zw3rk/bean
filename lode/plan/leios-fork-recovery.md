---
type: Plan
title: "Leios fork recovery — plan of attack (rev 2, post-review)"
date: 2026-08-01
---

# Leios fork recovery — plan of attack

Evidence: [lode/research/leios/eb-park-cascade.md](../research/leios/eb-park-cascade.md)
(three independent RCA passes, rule 11).

**Rev 2.** Rev 1 was reviewed by `gpt-5.6-sol` via the codex CLI and came back
**NOT READY** with 8 blocking changes. The review was largely right: it caught a
factual error in the RCA, an eta-corrupting bug in the proposed fix, a Sybil-unsafe
quorum, an internal phase contradiction, and argued a stronger ordering. Rev 2
adopts the reordering and the blocking changes. What the review got wrong, and why,
is recorded at the end.

## Framing

Two defects compose into a ratchet:

- **F (fork factory)** — Gate B ENFORCE parks a CertRB; the throw rolls chain+sinks
  back while the forge keeps appending. Chain = network prefix + own blocks.
- **T (fork trap)** — on the next boot, `fallbackStart` is the volatile tip, so any
  peer whose common ancestor is below it is refused for the process lifetime, and
  every recovery gate degenerates because `candidateTips` goes empty.

Rev 1 sequenced T first, arguing it is what makes forks terminal. **That was wrong
on priority.** P0 already removed F's trigger, so nothing is currently on fire; and
T's fix touches consensus recovery and opens an eclipse/DoS surface, whereas the
deterministic-state work does not. Do the deterministic work first, then redesign T
carefully.

**P0 (DONE, 2026-08-01)** — Gate B → MONITOR on darwin-2
(`darwin2-ops-20260801T052459Z`) + resync from genesis. Node at the network tip,
adopting from multiple peers, 0 parks / 0 divergence / 0 bans, voting and
certifying. **Mitigation, not a fix.**

## Ordering

```
P1  closure identity — (slot, EB hash) end-to-end
P2  reuse semantics + decode contract
P3  reorg atomicity made observable
P4  fork recovery, redesigned around a state-consistent settled checkpoint
P5  an explicit enforce policy, then re-enable
```

**Do not re-enable `-Dcardano.bean.leios.eb.enforce=true` before P5.** As of
2026-08-01 P1–P4a are implemented on branch `fix/leios-p1-p5` and the flag is
**untouched**; the live darwin-2 leios producer stays on MONITOR.

---

## P1 — closure identity

A validated closure must be the one the CertRB actually certified. Today it is
resolved by **slot alone**, so validation and the fold can both operate on the
wrong EB's transactions.

- `EbFoldingBlockSink.obtainClosure:441-445` → `LeiosRelayStore.txsForSlot:167-177`
  return the first entry at that slot; `parent.ebHash()` only parameterises the
  targeted fetch. `LeiosEbFollower.fetchClosure:225` *does* hash-verify, so the two
  ingress paths disagree.
- The durable `EbTxStore.java:31` is **also** slot-keyed, so "prefer the hash-keyed
  producer lookup" is not sufficient — the fix must go end-to-end.

**Change.** Key live lookup and durable storage by `(announceSlot, ebHash)`, and
verify the closure's ordered references against the EB before validating or
folding. A slot-only fallback, if retained at all, must log loudly.

**Tests.** `Regression_gateb_closure_hash_binding` — two EBs announced at the same
slot, certify the second, assert the certified one is what gets validated and
folded. Fails today.

---

## P2 — reuse semantics and the decode contract

**Change 2a — reuse-aware application, with a real state lifecycle.**
`LeiosEbValidatingGate.computeVerdict:169` applies every closure entry; the
protocol model (`LeiosEbApplicator.java:86`, `LeiosSeenTxSet.java:23`, CIP-0164)
skips references already applied by an earlier certified EB. The live fold
(`UtxoBlockDiff.applyEndorserTx:148`) lacks it too — so both diverge from the model.

The seen-reference state is **not** a global mutable set. It must be:
fork-local; rolled back with its fork; reconstructible on restart; marked only
*after* the state fold commits; and correct for duplicate references within one
closure. A global set poisons the winning fork after a rollback.

##### The lifecycle, specified (2026-08-01)

The set lives in `EbFoldingBlockSink` — the single place a certified EB's closure
enters the derived state — as `LeiosEbReuseSet`, a slot-bucketed map
`certRbSlot → {txHash}`:

| property | how it is obtained |
|---|---|
| **fork-local** | the sink only ever tracks the *applied* chain. `ReorgCoordinator` rolls the sink back to the common ancestor and re-applies the new branch, so the set always describes the currently-applied chain. No per-fork map is needed, and none is kept — a per-fork map would need its own lifecycle and would be the thing that goes stale. |
| **rolled back with its fork** | `EbFoldingBlockSink.rollbackTo(point)` drops every bucket with `certRbSlot > point.slot()` before delegating. The re-apply then re-marks exactly what the new branch folds. |
| **marked only after the fold commits** | `markFolded` runs *after* `delegate.applyBlock(point, raw, closure)` returns. A `BODY_ONLY` (monitor divergence), a WP9 missing-closure fallback, a park→monitor degrade and a thrown apply all leave the set untouched — their transactions were **not** applied, so they must stay unseen. |
| **reconstructible on restart** | the boot re-folds (`FromGenesisCertStateReplay`, the settled replay) drive the *same* `EbFoldingBlockSink`, so replaying the retained window rebuilds the set. Nothing is persisted. |
| **duplicates within one closure** | filtering is one pass over the closure with a local seen-set seeded from the persistent one, so a reference repeated inside a single EB is applied once. |
| **bounded** | buckets older than `REUSE_RETENTION_SLOTS = 4320` (the announcer/memo window) are pruned. Leios's announce→certify gap is ~30 slots, which is what re-reference comes from; 4320 is ~2 orders of magnitude of margin. Past the window a re-reference is simply applied again — i.e. today's behaviour, never a skip based on stale state. |
| **per sink** | the UTxO and σ `EbFoldingBlockSink`s each own an instance. They see the same blocks and evolve identically; sharing one would let the UTxO sink's marks starve the σ fold of the same block's transactions. |

The **filtered** closure — not the raw one — is what Gate B validates *and* what
the delegate folds. So `LeiosEbValidatingGate` and `UtxoBlockDiff.applyEndorserTx`
both get reuse semantics from one place, with no second source of truth to drift.

Known residue, deliberately not closed here: the 3-arg pass-through
(`EbFoldingBlockSink.applyBlock(point, raw, closure)`, used by the boot
`ParallelSettledReplay` — RCA finding 4) carries no announcement identity, so it
neither filters nor marks. It is the same ungated path the RCA already records.

**Change 2b — the Dijkstra decode contract, settled (2026-08-01).**
The gate decoded with `DijkstraTx` (which rejects `is_valid=false` in the
4-element form, `DijkstraTx.java:145-157`); the fold decoded with `ConwayTx`,
which honours it and applies the collateral path. **`DijkstraTx` is right.**

Authority — the CDDL vendored from cardano-ledger at the commit Musashi deploys
(`ledger-dijkstra/src/test/resources/golden/dijkstra.cddl`, provenance pinned in
`PinnedCddl.java`: commit `9edd1c664054803348e5f9edfa13529e4e844284`, CDDL sha256
`0b74bfff…`, drift-gated by `PinnedCddlDriftTest`):

```cddl
transaction = [transaction_body, transaction_witness_set, auxiliary_data/ nil]

; In Dijkstra we're deprecating the `is_valid` flag, but for backwards
; compatibility we still allow this flag to be present in incoming
; transactions. Once the transaction is added to a block, the flag will
; be stripped …
transaction_mempool =
  transaction
  / [transaction_body, transaction_witness_set, true, auxiliary_data/ nil]

block_body = [ invalid_transactions : invalid_transactions/ nil, … ]
invalid_transactions = nonempty_set<transaction_index>
```

So in Dijkstra the per-transaction `is_valid` boolean is **`true` or absent** —
`false` is in no rule — and phase-2 invalidity moved to a block-level
`invalid_transactions` index set. Corroborated by two independent goldens: the
upstream `dijkstra-tx.cbor` starts `83` (array(3)), and ouroboros-consensus'
`GenTx_Dijkstra` N2N golden wraps an array(3) where `GenTx_Conway` wraps an
array(4). Musashi's own `cardano-cli 11.0.0.0` emits arity 3
(`Regression_120_dijkstra_tx_native_shape_on_admission`), and a 4-element body
bean re-emitted was rejected at forge time by real producers
(`Regression_dijkstra_tx_diffusion_reencode_arity`).

**Therefore:** an EB closure entry with `is_valid=false` is **not an admissible
Dijkstra transaction**. The fold must skip it (counted + logged), exactly as it
skips any other payload that is not a standalone Dijkstra transaction — not apply
the Conway collateral-spend path. Rev 1's collateral-return test encoded Conway
semantics into Dijkstra and stays withdrawn; its replacement is a negative test
asserting the fold refuses the `false` form.

**Change 2c — narrow the catch.** `LeiosEbValidatingGate.java:185-191` catches
*every* `RuntimeException` as "undecodable", which silently swallows programming
and storage faults. Catch the defined decode exceptions only, and count + log skips.

**Change 2d — base-aware memo.** The verdict memo is keyed on EB hash alone
(`:115`, `validate:139-143`). A `PARK` computed against one base is served for up
to 4,320 slots including across a reorg onto a fork where the EB would validate.
Key on `(ebHash, base identity)`, or do not memoize non-`FOLD` verdicts.

*Resolution:* **do not memoize non-`FOLD` verdicts.** The memo exists for exactly
one reason — the σ sink consults the gate *after* the UTxO fold has already spent
the EB's inputs, so re-validating a `FOLD` would false-reject. That reason does
not apply to `BODY_ONLY`/`PARK`: on those the closure was never folded, and a
CertRB's own body is empty, so the base the σ sink sees is the base the UTxO sink
saw and a recomputation returns the same verdict. Inventing a base identity buys
nothing here and adds a new thing that can be wrong.

**Tests (synthetic ground truth, no oracle — CLAUDE.md).**
`Regression_gateb_reref_across_ebs`: settled `G#0`; `T1: G#0→T1#0`, `T2: T1#0→T2#0`,
`T3: T2#0→T3#0`; EB k references `[T1,T2]`, EB k+1 references `[T2,T3]`. Assert both
fold and the final handle has `T3#0` present, `G#0/T1#0/T2#0` absent. Plus a
rollback variant asserting the seen-state unwinds with its fork.

---

## P3 — reorg atomicity, made observable

Moved ahead of recovery work: automatic recovery on top of a silently-inconsistent
reorg is worse than no automatic recovery.

- `ReorgCoordinator.java:159` ignores the return of `chainDb.rollbackTo`, which is
  `false` when the target is outside the volatile fragment or exceeds k
  (`ChainDb.java:774-811`) — the log then reports a rollback that did not happen.
  Fail loud.
- `healUnappliedLocalBlocks` (`:119`) and `sink.rollbackTo` (`:121`) sit outside the
  try at `:131`; a throw there leaves the store advanced with neither rollback.
- Log the `durableSettledFrontier` value — it was needed during this RCA and
  unavailable.

---

## P4 — fork recovery (redesigned)

**Change 4a — a settled *checkpoint*, not a settled point.**
Rev 1 said "seed from `chainDb.settledTip()` instead of `chainDb.tip()` — one line".
**That is wrong and would corrupt eta.** The nonce state, epoch and opcert counters
are reconstructed at the volatile tip (`FullNodeMain.java:3307`), and
`PeerHeaderValidator.java:226` assumes its state corresponds *exactly* to its seed
point; pairing tip-state with an older point replays already-accounted headers,
especially across an epoch boundary.

The required object is a **checkpoint = point + Praos nonce state + epoch + opcert
state at that exact point**. Offer that point explicitly among the intersection
points. With it, ordinary ≤ k forks stop producing a below-seed anchor at all.
Test eta/opcert equivalence across an epoch boundary.

##### 4a shipped broken once (2026-08-01) — the era gate in the checkpoint writer

The first 4a build (`a1df15c5a`, deployed to darwin-2 as
`cardano-bean-a1df15c5a`) **froze the leios tip at slot 2717336 for 12 minutes
with zero adoption** and rejected every header the network served:

```
[violation] issuer:e96bc034… type=HEADER_CRYPTO
    detail=header slot 2717381 failed KES/VRF/op-cert crypto chain
```

It was rolled back to `efdb9be7b` (ops commit `5832a88c8`); adoption resumed at
once and `HEADER_CRYPTO` went to 0.

The boot line names the cause — `node.log:1496612`:

```
🌐 from-genesis multi-peer: seeding per-peer Praos validators from the SETTLED
   checkpoint at slot 2666222 (epoch 3, 4 op-cert counters)
```

magic-164 epochs are **86 400 slots** (`EpochSchedule.forNetwork("leios")`), so
slot 2 666 222 is in **epoch 30**. The checkpoint's *state* was 27 epochs behind
the *point* it named — the exact pairing invariant 4a exists to establish.

**Root cause.** `SettledNonceCheckpointer.advance` advances its cursor
(hash/slot/blockNo) over every settled block but folded one into the Praos state
only under `BlockHeader.isConway()` — a gate written for #78's Conway-only
snapshot path (`23f5d5f8e`, 2026-07-01) and never widened when
`PeerHeaderValidator` moved to `isParsed()` for Dijkstra (#110). Musashi is a
Dijkstra/pv-12 chain with a short Conway prefix, so the fold stopped at the hard
fork while the cursor ran on to the settled tip. 4a is the first thing to put
that writer on the from-genesis (Dijkstra) path, which is why #78 never saw it.

`Regression_from_genesis_seed_settled_checkpoint` stayed green throughout: its
fixture chain is **Conway-only**, so it never exercises the era the production
node runs. A green suite and a dead node.

**Fix** (`Regression_seed_checkpoint_state_matches_its_point`, red→green):

1. `advance` folds through `fastForwardThrough` unconditionally — that method
   already skips only an un-parsed (pre-Conway) era, so the checkpoint is again
   byte-identical to what the follow validators compute, as the class javadoc
   has always claimed.
2. **Fail closed on skew:** if a parsed settled block did not become the fold's
   cursor, write *no* checkpoint. A missing checkpoint costs only the
   fast-resume; a skewed one wedges the follow.
3. `FullNodeMain.checkpointStateMatchesPoint` refuses, at the read side, a
   checkpoint whose recorded epoch is not its slot's epoch — so a poisoned file
   already on disk cannot re-wedge a fixed node.

**Standing lesson.** A fixture chain must carry the era the target net runs.
Every new fold/replay fixture on a Leios path gets a Conway→Dijkstra hard fork
in it, or it is not evidence.

**Change 4b — bound any fold, or drop it.** Rev 1's "re-derive by folding from the
chain start" is attacker-triggerable: an untrusted peer can repeatedly pick an
ancient offered checkpoint and force O(history) disk reads per reconnect per peer,
and no general chain-start validator exists (`MultiPeerFollower.java:3525` is the
snapshot-only branch). If retained, it needs a maximum fold distance, rate limiting,
and cached immutable validator checkpoints. Once 4a lands, it is likely unnecessary
for the ≤ k case — prefer omitting it.

**Change 4c — no quorum override.** Rev 1's "≥N distinct peers ⇒ unban and
re-anchor" is **withdrawn**. Distinct peers are not independent under Sybil or
eclipse, several configured peers may be one operator, and agreement on an
*intersection* is not agreement on a *suffix*. A peer count must never authorize a
deep rollback or bypass Praos validation, chain selection or the k-bound. At most,
evidence (adoption drought + wall-clock staleness + operator trust) may trigger
*re-evaluation* using fully validated suffixes.

**Change 4d — the stranded-producer case is separate.** A correctly paired settled
checkpoint fixes the ≤ k fork. It does **not** rescue a producer sitting on a
*higher* private chain — ordinary chain selection still rejects a shorter honest
candidate. That needs its own narrowly-gated stale-own-fork policy, specified
separately, and is the case bean actually hit.

##### 4d specified (2026-08-01) — NOT built

Scope: bean's own tip is **strictly higher** than every candidate, and the excess
height is bean's **own forged blocks** appended by `ForgeLoop` with no sink
(`ReorgCoordinator:107-113`, WP11). Chain selection is behaving correctly; the
premise is wrong. The policy must therefore be about *evidence that our own excess
is not on the network*, never about peer counts (that is 4c, withdrawn).

Trigger — all of, continuously, for a bounded observation window:

1. `ourTip.blockNo() > best(candidateTips).blockNo()`, and the excess is entirely
   blocks **we forged** (issuer = one of our pools) — a walk of the volatile
   fragment, no new state;
2. **≥ 1** fully-validated candidate fragment exists whose anchor is on our chain
   (so this is a fork, not an eclipse — with zero candidates the node is blind and
   must do nothing);
3. none of our excess blocks has been observed on any peer's chain — the
   `N2NAdoptionOracle` membership check already in master
   (`n2n-wire-adoption-oracle`), asked over the *candidate* peers, not a fixed one;
4. wall-clock staleness: our tip's slot is more than `3k/f` behind the network's
   advertised tip.

Action — the *minimum* that unwinds the premise, never a bypass:

- **stop forging** (a forge veto, not a rollback) while the trigger holds. This
  alone breaks the ratchet: the private fork stops growing, so an honest candidate
  overtakes it by ordinary chain selection and the existing reorg path does the
  rest, with full Praos/KES/VRF validation and the k-bound intact.
- only if the trigger still holds after the veto window, and only for excess that
  is entirely self-forged and within k, re-anchor to the best fully-validated
  candidate through `ReorgCoordinator.reorg` with `allowDeepRollback=false`.

Must not: authorize a `>k` rollback, bypass `CandidateFragment.extend`, or treat
peer agreement as evidence. Rollout: a counter-only monitor mode first, then
enforce, owner-gated — the same staging as every other enforce flip.

Prior art in-repo to reuse, not reinvent: `ForgeSyncGate` (the veto seam),
`MultiPeerSelection.abandonEqualHeightFork` (#171, the equal-height twin),
`N2NAdoptionOracle` (the membership evidence), and the `leios-512` RCA
(`leios-512-block-fork-rca-framing-ruled-out`) which named forge-on-private-fork
lock-in as the root cause and left the fix unshipped.

**Change 4e — no blanket ban TTL.** Rev 1 proposed one; a periodic re-enable of
genuinely invalid peers lets them re-trigger expensive work. Use reason-specific
backoff and evidence-based rehabilitation instead.

**Must not break (#52).** The offered-points gate (`:3431-3439`) stays untouched.
Re-seeding must fold real stored headers and keep `foldReachedAnchor`'s gapless
assertion — never seed a validator at a point it did not fold to (that reopens #78).
Registration must never imply adoption: suffixes still go through
`CandidateFragment.extend` (full Praos/KES/VRF) and the k-bound.

---

## P5 — pick a policy, then re-enable

> **NOT ENACTED.** This is an owner policy decision, not an engineering one, and
> nothing in this workstream flips it. `-Dcardano.bean.leios.eb.enforce` is
> **unchanged** and the live darwin-2 leios producer stays on MONITOR
> (`darwin2-ops-20260801T052459Z`), healthy at the network tip. What follows is the
> option set and the evidence each one needs.

Rev 1's "short-circuit the deterministic park" was **policy camouflage**: folding
body-only immediately is not enforcement, it is monitor mode with extra steps.

### The two options

**A — fail-closed.** A certified EB whose closure fails phase-1 halts the fold:
bean refuses to build divergent state and, deliberately and visibly, sacrifices
liveness on that branch.

- *What it buys:* bean never serves or forges on a UTxO/σ state that disagrees
  with the certified EB it applied. On a net where certification is real
  (a verifying cert), that is the correct posture.
- *What it costs:* on Musashi, certification proves **availability, not validity**
  — the net uses a `trustNoVerify` cert and bean's own vote path performs no
  phase-1 validation (it voted for `f0b58d99e91d` at slot 2642935 and refused it at
  2642962). So a genuinely-invalid certified EB is possible, and fail-closed then
  stops the node until an operator intervenes. The existing park→MONITOR
  auto-fallback (`LeiosParkFallbackTracker`) is what makes this survivable, and it
  is precisely what turns "fail-closed" back into "delayed liveness-first".
- *Evidence required before flipping:* (1) the synthetic enforce soak below, 0
  false-rejects; (2) a measured upper bound on how long a *legitimate* CertRB can
  sit parked, from the same soak — because that is the liveness bill; (3) a
  decision on what happens after the auto-fallback fires (today: fold body-only and
  continue, which is option B for that block).

**B — liveness-first.** Keep MONITOR: fold body-only on a divergent certified EB,
and treat the divergence as a **loud, counted signal** rather than a halt. Enforce
is simply not used on this net while the cert is `trustNoVerify`.

- *What it buys:* the node always converges with the network; divergence becomes an
  observable rate, not an outage.
- *What it costs:* bean's UTxO/σ can be knowingly wrong for exactly the divergent
  EB's transactions until a refold. That taint must be **measurable**, not implied.
- *Evidence required:* a divergence counter per cause, exported the way the sentry
  surfaces already export theirs, plus a documented refold procedure. P2c's skip
  counter and P3's frontier logging are the first two of those signals; a
  `bodyOnly` counter per CertRB is the missing one.

### Recommendation to the owner (not a decision)

On Musashi as it stands today, **B** is the honest posture and **A** is not
purchasable: enforcement against a `trustNoVerify` certificate cannot distinguish
"the network certified something invalid" from "bean is wrong", and the
auto-fallback already degrades A into B after a window. **A becomes purchasable the
moment the net's certificate is verifying**, or the moment bean's own vote path
performs phase-1 validation before voting — at which point bean would never have
voted for an EB it later refuses, and a park is unambiguous evidence of a real
divergence.

### The gate, either way

Re-enable only after P1/P2 are green **and** a synthetic enforce soak over settled
history with injected duplicate / out-of-order re-delivery shows 0 false-rejects
(CLAUDE.md §"Synthesize soaks").

**Both halves are now green.** P1/P2 are green as of this branch, and the soak
**already existed** — `SyntheticLeiosEbEnforceSoakIT` drives the exact production
`EbFoldingBlockSink` + `LeiosEbValidatingGate` ENFORCE composition over 512
synthetic certified-EB boundaries (accept side, 0 false-parks), the adversarial
park classes (reject side), and the #131 realign frontier. This branch adds the
rev-2 adversarial injection it was missing —
`reReferencedAndReDeliveredCertifiedEbsNeverFalseParkInEnforce`: the P2a
re-reference pattern, **duplicate** CertRB re-delivery, **out-of-order** CertRB
re-delivery, and a **rollback across a certified EB** followed by its re-apply,
all asserting 0 parks over a hand-computable `S → T1 → T2 → T3` fixture.

Result: `:node-app:integrationTest --tests SyntheticLeiosEbEnforceSoakIT` →
**10 tests, 0 failures, 1 skipped** (the skipped one needs a captured real
magic-164 segment via `-Dcardano.bean.leios.settledSegment`). The new case is
**red against pre-P2a code and green after** — i.e. the work-reuse fix is
precisely what removes the enforce false-park class the RCA measured 402/402
times.

Remaining before a flip is therefore **not** engineering evidence but (i) the
policy choice above, (ii) the captured-segment variant of the accept-side soak
over real magic-164 bytes, and (iii) a 24 h live watch — the residue, not the
gate.

## Verification gates

| phase | gate | status (branch `fix/leios-p1-p5`) |
|---|---|---|
| P1 | hash-binding regression green; `:node-app:test` green | **DONE** — `Regression_gateb_closure_hash_binding` (4 cases, red→green); `:node-app:test` + `:storage:test` + `:network-protocols:test` green |
| P2 | reuse + rollback regressions green; `:node-app:test` + `:consensus:test` green | **DONE** — `Regression_gateb_reref_across_ebs` (3 cases incl. the rollback variant) + `Regression_dijkstra_eb_tx_is_valid_false_not_applied`, both red→green |
| P3 | a failed `rollbackTo` is loud and testable; heal-path throw leaves a consistent store | **DONE** — `Regression_reorg_rollback_failure_is_silent` (2 cases, red→green); `ChainRollbackRefusedException` |
| P4 | eta/opcert equivalence across an epoch boundary; a from-genesis run survives an induced ≤k fork with no operator wipe | **4a DONE offline, after one bad deploy** — `Regression_from_genesis_seed_settled_checkpoint` (2 cases, two epoch boundaries) + `MultiPeerFollowerTest.theSeedCheckpointPointIsAlsoOfferedAsALastResortIntersection` + `Regression_seed_checkpoint_state_matches_its_point` (3 cases across a Conway→Dijkstra fork — the §"4a shipped broken once" fix), all red→green. The *live* "survives an induced ≤k fork with no operator wipe" half is **not** run — it needs a node |
| P5 | synthetic enforce soak, 0 false-rejects; then flip on darwin-2 and watch 24 h | **NOT RUN, NOT ENACTED** — owner policy decision; see §P5 |

## Where the review was wrong

- It asserted the RCA "conflicts with current code" because a CertRB cannot stay
  parked 3.5 h against a 120 s fallback. **The challenge was correct and the RCA
  was wrong**, but the resolution supports the cascade: measurement shows **403
  distinct cert-block hashes parked, 401 fallbacks**, and **12 distinct cert blocks
  with 12 fallbacks in the final hour**. The fallback works as designed; the tip
  advanced ~1 CertRB per 120 s window. The "pinned for 3.5 h" framing is corrected
  in the RCA; the ~13.4 h aggregate cost stands and is now better evidenced.
- Everything else in the review is adopted.

## Still open

- Which of "no reuse handling" vs "closure resolved by slot only" actually seeded
  the incident. Both produce exactly one missing `#0` per EB; the closure bytes are
  gone. P1 and P2 close both without needing the answer.
- Why the seed fired at that CertRB and not during the ~2,000 certified EBs accepted
  earlier in the same run, nor in the preceding 52 h run at the live tip with the
  same flag.
- **The 3-arg pass-through is still ungated** (RCA finding 4). {@code
  `EbFoldingBlockSink.applyBlock(point, raw, closure)`} carries no announcement
  identity, so the boot `ParallelSettledReplay` neither filters through the reuse
  set nor marks it, and Gate B never sees those certified EBs. Unchanged by P1–P4;
  it is a separate seam, and closing it means giving that path an identity.
- **The captured-segment accept-side soak has never been run.**
  `SyntheticLeiosEbEnforceSoakIT.capturedSettledSegmentReplayNeverFalseParksInEnforce`
  is gated on `-Dcardano.bean.leios.settledSegment` and skips in CI; the synthetic
  accept side is green, but no real magic-164 certified-EB bytes have gone through
  the enforce seam.
