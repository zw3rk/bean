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

**Do not re-enable `-Dcardano.bean.leios.eb.enforce=true` before P5.**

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
closure. A global set poisons the winning fork after a rollback. Specify this
before implementing it.

**Change 2b — settle the Dijkstra decode contract, do not pick a decoder.**
The gate decodes with `DijkstraTx` (which rejects `is_valid=false` in the
backward-compatible 4-element form, `DijkstraTx.java:105`); the fold decodes with
`ConwayTx`, which honours it. Resolve which is correct **from the Dijkstra
transaction contract** (cardano-ledger CDDL + the Musashi wire), then make both
paths obey it. Rev 1's proposed collateral-return test encoded Conway semantics
into Dijkstra and is withdrawn pending that answer.

**Change 2c — narrow the catch.** `LeiosEbValidatingGate.java:185-191` catches
*every* `RuntimeException` as "undecodable", which silently swallows programming
and storage faults. Catch the defined decode exceptions only, and count + log skips.

**Change 2d — base-aware memo.** The verdict memo is keyed on EB hash alone
(`:115`, `validate:139-143`). A `PARK` computed against one base is served for up
to 4,320 slots including across a reorg onto a fork where the EB would validate.
Key on `(ebHash, base identity)`, or do not memoize non-`FOLD` verdicts.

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

Rev 1's "short-circuit the deterministic park" was **policy camouflage**: folding
body-only immediately is not enforcement, it is monitor mode with extra steps.
Decide explicitly:

- **fail-closed** — a divergent certified EB halts forging / quarantines the branch;
  liveness is sacrificed deliberately and visibly; or
- **liveness-first** — body-only + a loud, counted divergence signal, and enforce is
  simply not used on this net.

Then re-enable only after P1/P2 are green **and** a synthetic enforce soak over
settled history with injected duplicate / out-of-order re-delivery shows 0
false-rejects (CLAUDE.md §"Synthesize soaks").

## Verification gates

| phase | gate |
|---|---|
| P1 | hash-binding regression green; `:node-app:test` green |
| P2 | reuse + rollback regressions green; `:node-app:test` + `:consensus:test` green |
| P3 | a failed `rollbackTo` is loud and testable; heal-path throw leaves a consistent store |
| P4 | eta/opcert equivalence across an epoch boundary; a from-genesis run survives an induced ≤k fork with no operator wipe |
| P5 | synthetic enforce soak, 0 false-rejects; then flip on darwin-2 and watch 24 h |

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
