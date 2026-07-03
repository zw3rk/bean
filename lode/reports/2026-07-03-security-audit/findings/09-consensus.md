---
type: Report
title: "CONS findings"
---

# CONS findings

Scope: deep audit of the consensus module `consensus/src/main/**`. Files actually read in full:
`HeaderValidator`, `LeaderElection`, `NonIntegral`, `FixedPoint`, `BlockForge`, `ForgeLoop`,
`SlotClock`, `ChainOrder`, `SelectView`, `VrfTiebreakerFlavor`, `CandidateFragment`,
`MultiPeerSelection`, `GenesisVrfReplay`, `EpochBoundaries`, `TPraosVrf`, `TPraosHeader`,
`TPraosHeaderVerify`, `PraosHeader`, `SegwitBlock`, `ConsensusProtocol`, and the Leios sub-package
(`LeiosSortition`, `LeiosCommittee`, `FaCommittee`, `EbCertVerifier`, `LeiosEbApplicator`,
`MergedBlockView`, `LeiosParams`, `DijkstraBlock`). For context / wiring I also read
`ledger-conway/PraosNonces`, `ledger-conway/Nonce`, `crypto/OperationalCert`, `cbor/CborReader`,
and the node-app callers `HeaderMonitor` and `FromGenesisEpochNonce` (out of strict scope but they
are the fold-path consumers of the consensus code). The nonce-evolution math, the leader-election
fixed-point substrate, the fork-choice comparator, and the header trust-chain all looked carefully
reasoned and matched against the cited upstream. Findings below are mostly hardening / robustness
and two genuine defects.

---

### [MEDIUM] `HeaderValidator.verify` performs no future-slot (clock) check
- **ID:** CONS-1
- **Location:** consensus/src/main/java/com/zw3rk/bean/consensus/HeaderValidator.java:105-195, :221-265 (decodeHeader); SlotClock.java (no consumer)
- **Category:** consensus-correctness
- **Confidence:** medium
- **Description:** `HeaderValidator.verify` checks ocert → KES-window → KES-sig → VRF → leadership,
  but never bounds the header's `slot` against the current wall clock. `decodeHeader` only rejects
  `slot < 0` (i.e. a uint64 with the high bit set, decoded to a negative long). `SlotClock`'s own
  Javadoc says "a header validator can use it to reject blocks dated implausibly far in the future,"
  yet no code path uses `SlotClock` for that — `SlotClock` has no such method and `HeaderValidator`
  doesn't take a clock. cardano-node/ouroboros-consensus enforces a "slot is not too far in the
  future" check (the `checkInFuture` / `ClockSkew` rule) as part of header validation before a
  header can be adopted: a peer sending a header with a wildly future slot must be rejected, not
  followed. VRF/KES verification does not catch this — a leader who genuinely holds the keys can
  sign a header for an arbitrarily large future slot, and the leader threshold math (σ, f) is
  slot-independent, so it will pass leadership too.
- **Impact:** A malicious or buggy peer can offer a validly-signed header for a far-future slot.
  Nothing in the header trust-chain rejects it. Downstream this can poison the maintained epoch
  nonce (a future slot forces `tickEpoch` across many boundaries in HeaderMonitor/FromGenesisEpochNonce,
  and once `lastFoldedSlot` jumps to that future slot, all subsequent *legitimate* lower-slot blocks
  are silently skipped by the `slot <= lastFoldedSlot` idempotency guard — see CONS-2), it can drive
  chain-selection to prefer a bogus tip on blockNo, and it wedges the follower. This is the
  classic "no clock-skew bound on the accept path" gap.
- **Recommendation:** Add a future-slot bound to the header accept path (either in `HeaderValidator`
  taking a `SlotClock`+clock, or in the node-app monitor/peer-validator before folding): reject a
  header whose `slot` exceeds `currentSlot + permissiblePraosClockSkew` (cardano defaults ~ a few
  seconds of slots). Crucially, apply it *before* the nonce fold and before `lastFoldedSlot` is
  advanced.

### [MEDIUM] Nonce fold idempotency guard is monotonic-only — a genuine post-rollback block at/below `lastFoldedSlot` is silently dropped
- **ID:** CONS-2
- **Location:** node-app HeaderMonitor.java:290 (`if (slot <= lastFoldedSlot) return true;`) and FromGenesisEpochNonce.java:108, :147-151 (rollbackTo is a no-op); enabled by GenesisVrfReplay's documented "idempotency / re-delivery is the caller's concern" (GenesisVrfReplay.java:183)
- **Category:** consensus-correctness
- **Confidence:** medium
- **Description:** The fix for the known double-fold bug is a `lastFoldedSlot` high-water mark: any
  header at `slot <= lastFoldedSlot` is skipped so a re-delivered block is not double-counted into
  the evolving/candidate nonce. But the mark is never lowered on rollback — `rollbackTo` in
  FromGenesisEpochNonce is an explicit no-op, and HeaderMonitor has no un-fold. This is defended as
  safe on the grounds that η used for forging is frozen far deeper than any reorg (< k). That is a
  reasonable assumption for the *forging* value, but the invariant is fragile: (a) it depends on
  every reorg being shallower than the randomness-stabilisation gap, and (b) combined with CONS-1
  (no future-slot bound), a single future-slotted header can jam `lastFoldedSlot` far ahead, after
  which *all* real blocks with lower slots are dropped from the fold and the evolving nonce silently
  stops tracking the chain — no double-fold, but an under-fold, which is equally a wrong-η class of
  bug. Neither path re-derives or cross-checks the fold against the real chain after a rollback.
- **Impact:** Under a deep-enough reorg (or a poisoned high-water mark via CONS-1) the maintained
  epoch nonce diverges from the network's, reproducing the exact failure class the guard was added
  to prevent (wrong η past a boundary → 100% header divergences / 0 forges), just from the opposite
  direction. Self-heals only on a full re-derive from the durable store.
- **Recommendation:** On `rollbackTo(point)`, either rewind `lastFoldedSlot` to the rollback point
  and re-fold forward from the durable store, or explicitly assert (fail-loud) that the rollback
  depth is within the frozen-candidate window and refuse deeper ones. At minimum, close CONS-1 so a
  future slot cannot poison the mark. (The guard lives in node-app, but the enabling contract is in
  the consensus module's `GenesisVrfReplay`, which offers no guarded fold API.)

### [LOW] `LeiosSortition` sortition denominator relies on Java `2 ^ 127` evaluating to 125 (operator-precedence footgun replicating an upstream typo)
- **ID:** CONS-3
- **Location:** consensus/src/main/java/com/zw3rk/bean/consensus/leios/LeiosSortition.java:54 (`BigInteger.valueOf(2 ^ 127)`)
- **Category:** logic-bug
- **Confidence:** high
- **Description:** `SIG_RATIONAL_DENOM = BigInteger.valueOf(2 ^ 127)`. In Java `^` is bitwise XOR,
  so `2 ^ 127 == 125` — the code deliberately mirrors the upstream Rust `2u128 ^ 127u128` (also XOR
  → 125), documented in the class Javadoc as a suspected upstream typo they pin byte-for-byte. So
  the *value* is intentionally 125 and matches the reference prototype. The problem is the
  expression form: it reads as "2 to the 127th power" to a maintainer, and a well-meaning cleanup to
  `BigInteger.TWO.pow(127)` (the "obvious fix") would silently change bean's sortition eligibility
  decisions and diverge from every other node on the network. The intent is only protected by a
  comment, not by the code.
- **Impact:** No current bug (matches upstream). But it is a latent consensus-divergence landmine:
  any refactor that "corrects" the exponent, or a future upstream fix that bean must track in
  lockstep, flips committee eligibility and thus certificate validity. A sortition denominator of
  125 also gives only 125 discrete probability buckets, so bean's non-persistent voter selection is
  as coarse as the prototype's — fine for matching, but worth flagging as the value is not the
  intended `2^127`.
- **Recommendation:** Replace the cute `2 ^ 127` with an explicit literal that states the intent
  and pins the upstream behaviour unambiguously, e.g. `BigInteger.valueOf(125) // upstream
  `2u128 ^ 127u128` is XOR, not pow — pinned to match the prototype (see class doc)`, and add a unit
  test asserting the constant equals 125 so a "fix" to `pow(127)` fails CI. Re-pin to `2^127` only
  when upstream fixes it, in lockstep.

### [LOW] `SlotClock` slot↔time conversion truncates toward zero (not floor) and can overflow
- **ID:** CONS-4
- **Location:** consensus/src/main/java/com/zw3rk/bean/consensus/SlotClock.java:36-43
- **Category:** logic-bug
- **Confidence:** low
- **Description:** `slotAt` uses `Duration.between(systemStart, time).dividedBy(slotLength)`, which
  truncates toward zero. The Javadoc says "floored" and "Assumes time ≥ systemStart"; for `time ≥
  systemStart` truncation and floor coincide, so it is correct under the documented precondition,
  but for a `time < systemStart` (pre-genesis) it returns `0` or a truncated-up negative, not the
  floored slot — a silent wrong answer rather than a rejection. `startOf(slot)` does
  `slotLength.multipliedBy(slot)`; for a large `slot` (slots are uint64 on the wire) this
  `Duration` multiply can throw `ArithmeticException` on overflow. Neither is validated.
- **Impact:** Low in practice — the forge driver only ever asks for the current slot (time ≥
  systemStart) and real slots are far from overflow. But if `SlotClock` were wired into a
  future-slot check (CONS-1) fed attacker-controlled uint64 slots, `startOf` could throw on a
  crafted slot and the negative-time branch would mis-map. A defensive floor + range check would
  make it robust as a validation primitive.
- **Recommendation:** Guard `slotAt` against `time < systemStart` (return a sentinel / throw), and
  bound `startOf`'s multiplication (or document that callers must pre-bound the slot). Use an
  explicit floor if pre-genesis inputs are ever possible.

### [INFO] `ForgeLoop` KES key is mutable `volatile` state driven only under `synchronized` — fine, but the two volatiles are not a unit
- **ID:** CONS-5
- **Location:** consensus/src/main/java/com/zw3rk/bean/consensus/ForgeLoop.java:102-103 (`volatile Sum6Kes.SignKey kesKey; volatile int kesKeyPeriod;`), :542-547 (evolveTo), :566-575 (warmKesKey)
- **Category:** concurrency
- **Confidence:** medium
- **Description:** `kesKey` and `kesKeyPeriod` are two independent `volatile` fields mutated together
  in `evolveTo`, which runs only inside `synchronized` methods (`forgeSlot`, `warmKesKey`). All
  *writers* are synchronized, so writers never tear. But the fields are `volatile` (implying an
  intent to read them lock-free) while being a two-field invariant (the key and its period must
  agree). There is no non-synchronized reader today, so this is currently safe; the `volatile`
  markers are misleading and invite a future lock-free reader that would observe `kesKey` at one
  period and `kesKeyPeriod` at another (a torn view → signing at the wrong period).
- **Impact:** No current bug (no lock-free reader). Latent: a future reader added without the
  monitor could read an inconsistent (key, period) pair.
- **Recommendation:** Drop `volatile` (all access is under the monitor) or wrap the pair in a single
  immutable record reference published atomically, so the key and its period can never be observed
  out of step. Document that reads require the monitor.

### [INFO] Header decoders materialise attacker-declared array lengths into `ArrayList`/`byte[]` — bounded by input, but worth an explicit cap
- **ID:** CONS-6
- **Location:** consensus/src/main/java/com/zw3rk/bean/consensus/SegwitBlock.java:96-104 (loop over `elements` calling readRawItem), leios/DijkstraBlock.java:133-141 & SegwitBlock.java:73-81 (`new byte[segments.size()*32]`)
- **Category:** wire-parsing/DoS
- **Confidence:** high
- **Description:** `SegwitBlock.decode` reads a CBOR array header `elements` (attacker-controlled)
  and loops `readRawItem()` that many times. `CborReader.readContainerHeader` rejects a count with
  the high bit set (≥ 2^63) and every `readRawItem`/`readByteString` throws `CborUnderflowException`
  before allocating past the buffer, so a bogus huge length simply iterates until underflow (O(n)
  work bounded by the actual byte length, no unbounded allocation). `DijkstraBlock.bodyHash` /
  `computedBodyHash` allocate `segments.size()*32`, but `segments.size()` is bounded by the parsed
  input. So there is no unbounded-allocation DoS here — the CBOR layer's underflow checks are the
  real bound. Noting it because the safety depends entirely on that CBOR invariant, and the loop
  itself has no independent segment-count sanity cap (a Conway/Dijkstra block has a fixed 4/6
  segments; anything else is malformed).
- **Impact:** None beyond bounded parse work on malformed input; a peer can make bean attempt to
  parse a garbage "block" but it fails fast on underflow.
- **Recommendation:** Optional hardening: assert `elements` is within the expected small
  segment-count range for the resolved era before the loop, and reject early — clearer failure and
  defence-in-depth if the CBOR underflow guarantee ever regresses.

### [INFO] Leios `verifyFa` non-persistent quorum uses a documented stake-based proxy, not the frozen seat-weight rule
- **ID:** CONS-7
- **Location:** consensus/src/main/java/com/zw3rk/bean/consensus/leios/EbCertVerifier.java:150-235
- **Category:** consensus-correctness
- **Confidence:** low
- **Description:** `verifyFa` gates each non-persistent signer on sortition eligibility (good) and
  the BLS aggregate (good), but computes quorum as a *stake* ratio (`signedStake / totalStake ≥ τ`)
  rather than the CIP-0164 seat-weight rule (persistent weight + per-signer `voter_check` seats).
  This is explicitly flagged in the Javadoc as an interim proxy "until that seat-weight rule is
  frozen." It is not a live-network defect today (Leios/Dijkstra codecs and rules are freeze-gated),
  but it means a certificate that meets the seat-weight quorum but not the stake-ratio proxy (or
  vice-versa) would be accepted/rejected differently from the eventual reference — a divergence risk
  the moment the real rule lands.
- **Impact:** None on mainnet/preview/preprod (Leios not enacted). On magic-164 it is a known
  approximation; must be replaced before Leios certification is consensus-load-bearing.
- **Recommendation:** Track the seat-weight quorum freeze and replace the stake proxy; keep the
  explicit `tauDen<=0` / bounds guards. Already well-documented — flagged so the merge treats it as
  a pre-Leios-enforcement blocker, not a silent gap.

---

## Notes / things that looked OK

- **Leader-election ordering (the historical σ≤0 vs f≥1 trap): correct.** `LeaderElection.isLeader`
  checks `sigma ≤ 0 → false` *before* `f ≥ 1 → true` (LeaderElection.java:74-79), exactly as the
  spec requires; a zero-stake pool never leads even at f=1.
- **Leader threshold math.** `leaderValue = bytesToNatural(Blake2b256("L"‖vrfOutput))` over 2^256,
  compared via `taylorExpCmp(3, certNatMax/(certNatMax−leaderValue), −σ·ln(1−f))` in the exact
  Digits34 `FixedPoint` substrate with floor-division throughout (matching Haskell `Data.Fixed`
  `div`). `NonIntegral.ln`/`exp`/`taylorExpCmp`/`lncf` are faithful bounded-loop renderings of
  cardano-ledger `NonIntegral` with the ε=10^-24 convergence and the `TAYLOR_BOUND=3` error term.
  BigInteger arithmetic; no overflow, no sign errors spotted.
- **VRF input / nonce contribution byte formats.** `vrfInput = Blake2b256(word64BE(slot)‖epochNonce)`,
  leader value hashes the *output* not the proof, Praos nonce contribution is the double hash
  `Blake2b256(Blake2b256("N"‖output))` (Nonce.fromVrfOutput), TPraos nonce is the single hash
  (Nonce.fromTPraosNonceVrf) — all match the CLAUDE.md verified facts. `Nonce.combine` has NEUTRAL
  as a two-sided identity; `tickEpoch`/`applyContribution` match ouroboros-consensus
  tick/reupdateChainDepState, incl. the lab = prev-hash (not own-hash) subtlety that was a prior bug.
- **Idempotency guard exists in both live fold paths** (HeaderMonitor.java:290,
  FromGenesisEpochNonce.java:108) — the known double-fold regression is guarded. CONS-2 is about the
  *rollback* direction of that same guard, not a missing guard.
- **Header trust-chain completeness.** `HeaderValidator.verify` runs ocert (cold-key auth) →
  KES-window (with the genesis maxKESEvolutions=62 bound, `withinWindow` overflow-safe) → KES-sig →
  VRF verify (output must equal the carried output) → leadership. `keyPeriod` cannot go negative
  (withinWindow rejects `blockKesPeriod < ocertKesPeriod` first). It IS wired into the live path via
  PeerHeaderValidator.forSnapshot and HeaderMonitor — not a dead validator.
- **Fork choice.** `ChainOrder.preferCandidate` is strict-longest-first, then opcert-issueNo only
  when slot+issuer match, then the restricted (≤5 slot) VRF tiebreak preferring the numerically
  *smaller* raw VRF output (`Arrays.compareUnsigned(ours, cand) > 0 ⇒ switch`), non-reflexive
  first-seen-wins on ties — matches upstream `ChainOrder`/`PraosTiebreakerView`. `MultiPeerSelection`
  folds in sorted order for a deterministic winner under the non-transitive restricted window. The
  k-bound (reorg depth) is correctly noted as out-of-scope for the pairwise comparator and enforced
  structurally in CandidateFragment's bounded window + ChainDb.switchToFork.
- **CandidateFragment** publishes its tip lock-free via a `volatile SelectView` while `extend` holds
  the monitor across verification — the documented #124 fix; SelectView defensively clones its
  byte[]s.
- **CBOR bounds.** `readContainerHeader` rejects ≥2^63 counts, `readArgument` rejects reserved
  additional-info, `readRawByte`/`readBytesBigEndian` underflow-check before reading. Slot
  `readUInt` returning a negative long (uint64 ≥ 2^63) is caught by HeaderValidator's `slot < 0`.
- **FaCommittee / LeiosCommittee / LeiosSortition** math is exact-BigInteger with overflow-safe
  `Math.addExact`, duplicate-pool rejection, deterministic (stake, poolId) ordering, and
  `atLeastRatio` cross-multiplied (no float). EbCertVerifier fails loud on every mismatch
  (election_id, eb_hash, non-member signer, sub-quorum, bad aggregate) — fail-closed, good.
