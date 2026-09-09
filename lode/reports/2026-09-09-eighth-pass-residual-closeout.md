# Eighth-pass residual closeout — snapshot codecs, LedgerState, storage UTxO layer

**Date:** 2026-09-09 · **Branch:** `work/adversarial-review-2026-09-08` · **HEAD:** `87b85c098`
**Companion to:** `2026-09-01-full-codebase-ultra-deep-adversarial-review-eighth-pass.md` (committed `c8daed8`)
**Cross-reference:** `2026-09-08-full-codebase-adversarial-review.md` (a parallel review cycle whose fixes landed between the two reports)

This pass closes the three residual areas the eighth-pass report disclosed (§4.1 coverage note,
§7 coverage note, §10 "Residual areas"): `LedgerState.java` (epoch/rewards), the snapshot/
checkpoint decode codecs, and the storage UTxO layer. Three specialist subagents read each scope
in full; every finding below was re-verified by the lead at file:line against the CURRENT HEAD
(8 days after the specialists ran — all cited line numbers re-pinned; none of the intervening fix
commits touch the cited files). A fourth specialist (ScriptContextBuilder / phase-2 context
byte-exactness) is running; its results append to this report when they land.

**New open findings: 3 HIGH · 5 MEDIUM · 5 LOW · 3 INFO**, plus 2 items recognized as duplicates
of already-tracked findings and 2 eighth-pass status updates (M-1(a) and MED-07 are FIXED).

---

## 1. Eighth-pass status updates at this HEAD

- **M-1(a) — FIXED.** Commit `7d5e94268` ("judge leadership on distribution availability, not
  issuer membership", the 2026-09-08 review's finding A2) changes the gate to
  `leadershipApplicable = distributionInForce && currentEpoch <= settledFrontier`
  (`PeerHeaderValidator.java:444` — re-read at HEAD): an issuer known-ABSENT from an in-force,
  settled distribution is now judged with σ=0 and can never pass leadership. The #149 posture
  (skip when the distribution is unavailable/unsettled) is preserved.
- **M-1(b)/(c) — OPEN.** `selection.bestPeer(ourTip, tips)` remains a single global winner per
  200 ms tick (`MultiPeerFollower.java:4449`), and repeated `CANNOT_FETCH` still costs nothing
  (diagnostics only — `logFetchFailure`/`logStuckAdopt`; no ban, backoff, or next-candidate
  fall-through). With (a) fixed, the stakeless-issuer variant now requires the leadership check
  to be OFF or MONITOR — which is exactly the posture live mainnet/preprod run (legacy
  `-Dcardano.bean.peer.leadership.off=true`), and a malicious REGISTERED pool passes ENFORCE.
  **M-1 is re-graded CRITICAL → HIGH** on that basis; the freeze mechanics are unchanged. The
  2026-09-08 A1 fix (`87b85c098`, gating branch adoption on ledger validation) closes the
  adopt-invalid half of the branch path but not the unfetchable-winner retry loop.
- **MED-07 — FIXED.** Commit `a27d0d015` ("verify the EB sidecar CRC and key on every fresh
  read", the 2026-09-08 review's finding A6).
- **MED-04 / X-2 — still open**, independently re-found this pass (see §4).
- **LedgerState F-1 checkpoint trigger — duplicate of the 2026-09-08 review's E1** (checkpoint
  omits `rewardFeeSnapshot` + `pendingTreasuryDonation`). This report keeps only the NEW angle:
  the accounting-provider ROLLBACK path (L-1 below).

---

## 2. Snapshot / checkpoint decode paths (new findings S-1..S-8)

Threat model: snapshot/checkpoint bytes from (a) Mithril-verified downloads (authenticated —
lower risk; STRICT posture for public producers per the eighth pass §8), (b) corrupt/hostile
LOCAL files (the checkpoint file's only integrity is a plain SHA-256 trailer stored in the same
file — trivially recomputed by a local writer), (c) the from-genesis bootstrap. The API facade
(`LedgerSnapshotCodec`/`LedgerSnapshotReader`) is comprehensively hardened — verified this pass —
but the BOOTSTRAP path (`SnapshotLoader` + the MemPack value decoders) bypasses every one of its
checks. That asymmetry is the through-line of S-1..S-3.

**S-1 — MemPack TxIn keys accepted unvalidated on the bootstrap path.** Severity: **HIGH.**
`SnapshotLoader.txIn` (`:1402-1409` — re-read at HEAD): `Arrays.copyOf(key, 32)` ZERO-PADS short
keys; the big-endian index accumulate has no overflow check for >8 index bytes; no canonicality
check; `Transaction.Input` validates nothing. Production twin: `SnapshotUtxoLsm.inputOf`/`ixOf`
(`:1479-1495`) feeding `scanTable` (`:1347`). A 1-byte key `h'00'` decodes as the all-zero tx id
index 0 — a fabricated UTxO entry silently enters the seeded set; `txid‖00‖01` vs `txid‖01`
collide (silent overwrite); a 41+-byte key truncates the index (points at a different real
output). Contrast: the hardened facade `LedgerSnapshotCodec.TableCursor.next` (`:304-330`)
rejects all three (33..40-byte keys, leading-zero index, overflow-checked accumulate). Fix:
share one validating TxIn decoder.

**S-2 — MemPack value decode: unguarded varint coin → negative coins; truncated asset count → silent asset loss; unvalidated rep offsets.** Severity: **HIGH.**
`MaryCompactValue.decodeValue` (`:64-79` — re-read at HEAD): `long coin = varLen(seg, pos)`
(`:66`) where `varLen` (`:135-142`) wraps after ~10 continuation bytes — a hostile varint lands
on any 64-bit value INCLUDING negative; `Transaction.Value` validates nothing, and the
re-encode/decode round-trip PRESERVES the corruption (`CborWriter.writeUInt(negative)` emits a
huge major-0 uint; `readUInt()` returns the same negative long) — a negative coin reaches
`UtxoEntry` with no validation anywhere on the chain. `int n = (int) varLen(...)` (`:73`):
declared asset count 2^31 → `Integer.MIN_VALUE` → both `decodeRep` loops skip → the output
silently decodes ada-only (native assets VANISH); counts ≥ 2^32 truncate mod 2^32. `decodeRep`
(`:84-107`) reads region-B/C u16 offsets with no validation against `repLen` — fabricated
policy ids / asset names from adjacent data (or raw IOOBE past the segment); `pos[0] += repLen`
(`:77`) unchecked. `MemPackTxOut.toConwayTxOut` (`:93-145`) same class. Contrast: the facade
`PackReader` (`:888-905`) bounds every varint; `decodeAssets` validates offsets/regions,
rejects zero quantities and duplicate asset ids, enforces full consumption. Fix: port the
PackReader discipline into the bootstrap decoder.

**S-3 — `readUInt()` values ≥ 2^63 silently become negative throughout SnapshotLoader's state seeding.** Severity: **HIGH.**
`CborReader.readUInt` documents the hazard (`:120-123`); `SnapshotLoader` propagates it into
ledger state at every site with no `nonNegative` guard — re-verified at HEAD: pots `treasury`/
`reserves` (`:359-360`), `ssFee` (`:366`), account rewards (`:748`), account deposits,
incremental stake (`:838`), ALL pparams coins (`decodePParamsArray` `:232-323`), the reward-map
running total `total += r.readUInt()` (`:654` — two 2^62 entries sum NEGATIVE), opcert counters
(`:470-480` — a negative `m` makes the `m ≤ n ≤ m+1` rule false-reject that issuer's headers),
bootstrap epoch (`:175`) and follow-from slot (`:547`). A hostile/corrupt local `state` file
encoding `ssFee` ≥ 2^63 as well-formed CBOR silently seeds negative fees into reward state.
Contrast: the facade guards exactly this (`LedgerSnapshotCodec.frontier` `:181,188`
`nonNegative(...)`). Fix: one `requireNonNegative(r.readUInt(), what)` helper at every site.

**S-4 — HashMap pre-allocation from file-declared counts: truncating `(int)(n*2)`, multi-GiB allocation from a few-byte hostile checkpoint, OOME escaping the RuntimeException heal paths.** Severity: **MEDIUM.**
`LedgerStateCheckpointCodec.java:423,500,521,531,550,560` (6 sites re-verified at HEAD; the 7th
agent-cited site is in the same family) and `GovStateCheckpointCodec.java:436-490` (6 sites),
plus `SnapshotLoader.loadUtxo` capacity (`:1369-1372`). `new HashMap<>(Math.max(16, (int)(n*2)))`
truncates a long count; windows of `n` (e.g. 2^29) yield initial capacities in the hundreds of
millions → `Node[2^30]` ≈ 4 GiB on first put. The declared count is never cross-checked against
remaining bytes, so a few-byte blob declaring a huge count + one entry forces the allocation
before the EOF underflow. `OutOfMemoryError` is an `Error`: the heal paths
(`SnapshotLedgerStateFactory.build:130-152`, `FullNodeMain:1254-1258`,
`LedgerCheckpointStore.load:212-222`) catch only `RuntimeException` → uncaught into boot →
crash-loop until the file is removed. Checkpoint resume is opt-in
(`-Dcardano.bean.ledger.checkpoint=true`), but the allocation defect is unconditional in the
codec. Fix: cap pre-sizing against remaining input (or stop pre-sizing from untrusted counts);
widen the boot heal catches.

**S-5 — Positional decoders don't check minimum array arity: under-length arrays mis-parse sibling state instead of failing.** Severity: **MEDIUM.**
`SnapshotLoader.decodePParamsArray` (`:232` — reads indices 0-14 with no `fieldCount >= 15`
check), `readPoolParams` (`:1268`), `readSnapshotPoolVrfs` (`:907` — a misalignment landing on
byte strings can SUCCEED with wrong VRF key hashes, σ-filtering adjacent), the
`stakePoolState*` decoders (`:1016,1064,1114,1245`), `enterAndSkipTo` (`:1337`), and the
telescope walks (`:78,425,464` — `arms == 0` silently mis-reads the next item). A corrupt
`state` with a 2-field PoolParams group followed by byte-string-shaped data keeps "succeeding"
with shifted entries → silently wrong frozen pool parameters (reward-relevant). Fix: explicit
`if (len < MIN) throw` at each positional decoder (the facade's `requireArrayAtLeast` idiom).

**S-6 — `Nonce.decode` and `loadChainTip` structural leniency.** Severity: **MEDIUM.**
`Nonce.java:102-113` — `[1]` (arity 1, tag 1) falls through to `readByteString()` and consumes
the NEXT SIBLING item; `[0, x]` returns NEUTRAL leaving `x` unconsumed (desyncs `loadNonces`);
the byte string is never length-checked, so `[1, h'']` yields an empty nonce that `isNeutral()`
treats as NEUTRAL — a value-carrying epoch/evolving nonce silently collapses to the identity
(Praos validation state). `SnapshotLoader.loadChainTip` (`:527-551`) — `withOrigin <= 0` returns
null, so an INDEFINITE array (`-1`) is silently treated as Origin (a corrupt frontier makes the
node believe it has a genesis snapshot); tip hash length unvalidated (`:548`); slot not checked
non-negative (`:547`, see S-3). Contrast: `LedgerSnapshotCodec.frontier` (`:168-190`) rejects
all of it. Fix: enforce the arity/tag pairing, require 32-byte nonce values, reject
`withOrigin ∉ {0,1}`, validate the tip hash length.

**S-7 — Truncating `(int) readUInt()` casts on discriminants; empty-array relay consumes siblings.** Severity: **LOW.**
`SnapshotLoader.java:720` (DRep tag 2^32 truncates to 0 → wrong governance vote delegation);
`LedgerStateCheckpointCodec.java:460-464` (relay tag truncation + an empty relay array reads its
tag from the NEXT SIBLING, drain loop never runs — stream desync);
`GovStateCheckpointCodec.java:587-588,639-640` (gov-action/DRep discriminant truncation). All
require a tampered local file, but the decode then silently picks the wrong variant. Fix:
compare the long tag against the allowed set before switching; require `len >= 1` for relays.

**S-8 — Semantic trust of decoded content (accepted-but-invalid values propagate).** Severity: **LOW.**
Checkpoint coin fields wrap negative ≥ 2^63 exactly as S-3 (reward balances
`LedgerStateCheckpointCodec.java:521-526`, proposal deposits `GovStateCheckpointCodec.java:675-676`,
per-account withdrawal coins `:562`); `Governance.UnitInterval` is a bare record (zero
denominator defers failure to later arithmetic); duplicate map keys last-write-wins;
`SnapshotLoader.readRational` (`:341-347`) accepts ANY tag and any numerator/denominator (a pool
margin of 5/2 or a negative ratio flows into reward calculation); `loadCommitteeMinSize`/
`loadGovActionLifetime` default short arrays silently (`:185-214`). Fix: range-check coin
fields, validate UnitInterval bounds, pin `readRational` to tag 30 with `0 ≤ n ≤ d`.

### Verified sound (specialist + lead spot-checks)

`LedgerSnapshotCodec` (API facade): strict metadata JSON parser (depth cap, duplicate-key
rejection), state CRC-32, full-consumption checks, frontier validation (era index, 32-byte hash,
non-negative slot/blockNo), `maxTableBytes` before mapping, bounded TxIn keys, per-output size
caps, bounded varints, offset-validated asset regions, `canonicalItem` depth-capped with
duplicate-key and empty-bignum rejection. `LedgerSnapshotReader`: bounded reads with TOCTOU
growth probe, NOFOLLOW symlink rejection, validated `Limits`, single-active-cursor discipline,
cursor force-close on decode failure, defensive record invariants. Checkpoint codec STRUCTURAL
layer: magic/version checks, indefinite-container rejection, fixed-arity `requireArray`,
`Math.toIntExact` on ports/indices, tag-2-only bignums, trailing-data rejection. Consumers'
failure modes: `LedgerCheckpointStore.load` never throws (sha256 + broad catch);
`LedgerCheckpointResume.validate` fail-closed; restore paths fall back to fresh fold — with the
S-4 `Error` caveat. API seams: `LedgerIndexingProjection` `toIntExact` + fail-soft nulls;
`LedgerDryRun` strict reader with envelope checks.

---

## 3. LedgerState epoch/rewards (new findings L-1..L-4)

**L-1 — Accounting-provider rollback resets the frozen fee snapshot via `seedPots`, reintroducing the sigma-7b "fees one epoch early" divergence on every mid-epoch reorg.** Severity: **MEDIUM.**
`LedgerState.java:1311-1318` (re-read at HEAD) — `seedPots` rewrites `rewardFeeSnapshot =
seed.fees()` as a side effect, documented valid only as a FIRST-SEED approximation;
`:1877-1878` — `tickEpoch` maintains it correctly and journals the undo. But
`LedgerAccountingProvider.restoreLocal` (`:1206` — re-read at HEAD) restores pots through
`undo.pots().ifPresent(ledger::seedPots)` with a `LocalUndo` that does NOT capture
`rewardFeeSnapshot`. Mid-epoch, the correct value is the frozen previous-epoch `ssFee`, while
`pots.fees()` includes fees accrued THIS epoch — so every mid-epoch provider rollback overstates
the frozen snapshot by the accrued fees `f`; the next boundary over-pays rewards by `f` (drawn
from the fee pot one epoch early), self-correcting at the following boundary: a one-epoch
fee-timing shift PER mid-epoch rollback. `ledger.rollbackTo` (the tracker path) journals the
snapshot correctly; the provider path is the defect. Not remotely triggerable on demand, but
reorgs are routine and the provider is the reward-exactness component — bit-exact reward
reporting vs a stock node breaks persistently on a reorg-heavy follow. (The 2026-09-08 review's
E1 covers the same field's CHECKPOINT-omission trigger; this is the rollback trigger and is
complementary — one fix closes both: capture `rewardFeeSnapshot` in `LocalUndo` and the
checkpoint `Snapshot`, restore it directly, and make `seedPots` seed-only.)

**L-2 — `accrueFees` accumulates with plain `+`, unlike its siblings.** Severity: **LOW.**
`LedgerState.java:1525` (re-read at HEAD) — `new Pots(pots.treasury(), pots.reserves(),
pots.fees() + fees)` while `accrueTreasuryDonation` (`:853`) and
`transferPendingTreasuryDonation` (`:871`) use `Math.addExact`. Not realistically exploitable
(per-tx fees are rejected ≥ 2^63 at decode — the HIGH-02 gate; epoch totals bounded by supply),
but it is the one pot-accumulation path missing the guard its siblings have. Fix: `addExact`.

**L-3 — `applyMir` performs pot arithmetic with no under/overflow guards.** Severity: **LOW (inert on live Conway).**
`LedgerState.java:376-412` — `pots.treasury() + amt` / `pots.reserves() - amt` and a plain-long
`net` accumulation. MIR (tag 6) is always empty on the live Conway fold, so currently dead;
flagged so a future pre-Conway MIR wiring does not inherit unguarded pot subtraction.

**L-4 — `certStateAt` serves stake/pool deposits as `0L` membership markers.** Severity: **INFO.**
`LedgerState.java:~1790-1810` — point-in-time deposits are not reconstructed; any consumer
treating the marker as an amount gets 0. Documented at the `poolDeposit` field
(BEAN-AR-20260818-25); recorded for completeness.

### Verified sound (specialist)

Reward arithmetic keeps every intermediate in exact `BigInteger`/`Ratio` with floor-only
rounding and throwing narrowing; the conservation identity
(`deltaReserves + fees == deltaTreasury + Σrewards`) holds algebraically with the remainder back
to reserves; owner credentials decode key-only (the script-owner guard is benign); fee/donation/
collateral decode bounds reject ≥ 2^63 (HIGH-02 gates); epoch/block rotation, pool reaping,
deposit refunds, and the fee-snapshot update are all journaled and reorg-reversible
(`refundExpiredProposalDeposits(currentEpoch-1)` matches upstream timing, regression-pinned);
`advanceEpochTo` runaway backstop; per-point idempotency + exact-redelivery checks; fail-closed
lookups route unregistered credits to the treasury (pot conservation intact); all state maps are
bounded by on-chain-deposit-gated registrations — no attacker-unbounded collection found.

---

## 4. Storage UTxO layer (new findings X-1, X-3..X-5; X-2 is a duplicate)

Wiring fact that grades everything below: in production the shared `MultiForkUtxo` holds exactly
ONE fork ("main"), driven only by `MultiForkUtxoSink`; the eager all-candidate seam was removed
(FOLLOW-10) and `LeiosDualLedgerState`/`MultiForkCandidateLedger` — the only `fork`/`adopt`/
`prune` callers — are test-only. Attacker-driven fork churn does not multiply forks in a live
node today; X-1 is a LATENT hazard that goes live if those seams are re-wired.

**X-1 — `persistUpTo` folds via raw `MultiForkUtxo.foldThrough`: unclamped, folds the SELECTED fork, violates the documented precondition when any divergent fork exists.** Severity: **MEDIUM (latent).**
`MultiForkUtxoSink.java:342-356` (call site `:351` — re-read at HEAD:
`forks.foldThrough(target.slot())`) vs `MultiForkUtxo.java:127-156` whose javadoc requires
`settledSlot <= minCommonSettledSlot()` and tells callers taking a slot from outside the class
to use the clamped `settleTo` (D4). `target` derives solely from the sink's own main-fork
volatile points; nothing verifies it lies in every live fork's shared suffix, nor that
`selectedId == mainId`. If the D2/D3 seam is ever re-wired: a streamed-EB fork whose divergence
point ages past the durable tip gets (a) the selected fork's diffs folded at slots it diverged
at and (b) its divergent layers ≤ target dropped — its reads silently fall through to a settled
state that never contained its txs (phantom unspent inputs / missing outputs on that candidate).
Fix: `forks.settleTo(target.slot())` + assert selection is main (or fold `handle(mainId)`
explicitly).

**X-2 — `MultiForkUtxoSink.applyForwardDiff` silently drops a different block at the current slot (missing DEF-3 fail-loud).** Severity: **LOW — DUPLICATE of eighth-pass MED-04, still open.**
`MultiForkUtxoSink.java:190` (re-read at HEAD) — the slot-only idempotency guard
`if (at != null && point.slot() <= at.slot()) return;` lacks the DEF-3 half its
`SnapshotUtxoLsm.java:548-566` counterpart has ("a DIFFERENT block at the CURRENT slot with no
intervening rollbackTo … fail loud"). Independently re-found this pass; remediation R-MED04 in
the eighth-pass report stands.

**X-3 — Bloom filters are built, fsynced, mmap'd, and never consulted.** Severity: **LOW/INFO (deliberate, documented).**
`UtxoRun.java:702-721` — `get` never calls `mightContain` (BEAN-AR-20260818-21: consulting the
Bloom before cross-file integrity metadata exists could let bit-rotted bits produce false
NEGATIVES — silently hidden UTxO). Consequence verified: false positives can never produce a
wrong answer (every answer confirms against the authoritative sorted index); a
`GetUTxOByTxIn` query with N absent inputs pays N × runs × O(log n) probes with no filter skip,
and every run permanently maps a dead-weight `.bloom` file. Local N2C read-CPU amplification
bounded by run count × log n. Track as the designed UTxO-HD read-path item; wire `mightContain`
only after the three files carry cross-bound integrity metadata.

**X-4 — `UtxoRun.buildSorted(Path)` and `fsync` omit `NOFOLLOW_LINKS`.** Severity: **INFO (hardening inconsistency).**
`UtxoRun.java:371,376,423` (CREATE_NEW streams) and `:571-573` (fsync) vs `build(Path)`
(`:186,216,235`) and `RawUtxoStore.fsync` (`:170-173`) which do pass NOFOLLOW. POSIX `O_EXCL`
still fails closed and fsync writes no data — no exploit found; production sorted-bootstrap uses
the `SecureDirectory` variant (NOFOLLOW throughout) and `bootstrapSorted(Path)` has no
production caller. Fix for symmetry.

**X-5 — Bootstrap spool reader allocates the on-disk 31-bit record length unchecked.** Severity: **LOW (defense-in-depth).**
`RollbackUtxoStoreSupport.java:1707-1722` — `readNBytes(valueLength)` after a sign-only check; a
spool record claiming ~2 GiB drives a ~2 GiB allocation (bootstrap OOM) even though the spool is
write-time bounded by `maximumTemporaryBytes`. Inside the class's own acknowledged threat model
(same-UID content mutation, plain bit-rot). Fix: cap `valueLength` at remaining file bytes /
`limits.maximumTemporaryBytes()`.

### Verified sound (specialist)

`MultiForkUtxo.forks` O(1) in production (seams verified absent from `src/main`); `MemTable`
bounded to the volatile window (fold cadence at the durable tip); run accumulation bounded
(flush at fold cadence, tiered fanout 4, no churn-triggerable compaction storm); Bloom sizing
overflow fails closed; `OverlayLayer.diffs` is a protocol-bounded `Map.copyOf`.
Integer/offset arithmetic: `Math.addExact`/`multiplyExact` on every size computation;
`valueAt`/`get`/`forEach` bounds-check before allocating; `BloomFilter.open` domain checks;
`Manifest.decode` entry count bounded against file size with run-name validation; bootstrap
`addExact` accounting throughout with per-output/per-chunk/total bounds, CRC32C verification,
duplicate-ref rejection, and `CorruptStoreException` wrapping. Reorg correctness:
publish-then-drop flush ordering with the mirror-image `scanLive` capture (mutually closed gap
windows); `removeSettled` per-entry slot re-check; fold concurrency safe via pre-fold handle
shadowing + sink monitor; rollback = layer truncation below the durable tip only (never below
the folded frontier — the RCA class closed by construction); tombstone lifecycle traced through
create→spend, rollback→reapply, rollback→never-reapply with `baseFloor` wired in BOTH
overlay-over-base compositions (no resurrection); `minCommonSettledSlot` intersection walk
correct for shared-suffix topology; `inspectRecovery`/`recoverTransition` resolves every
metadata×transition×temp×manifest combination to promotion/discard/fail-closed; legacy
below-frontier restore is stage-then-commit with the DEF-2 marker heal. Resource exhaustion:
bounded retry/spin counts, shared-arena lifecycle closed on every path, `DirLock` fencing,
private staging root with file-key-validated moves, zero-write livelock guard.

---

## 5. ScriptContextBuilder / phase-2 context (IN PROGRESS)

The specialist covering `ScriptContextBuilder`, `ScriptDataBuilder(+Bridge)`, and the
`Phase2Validator` consumer contract is running; findings will append here as §6 with the same
corroboration standard.

---

## 6. Remediation checklist (new items, ordered)

### P0 — snapshot bootstrap decode (silent state corruption)

- [ ] **R-S1** Share one validating MemPack TxIn decoder between `SnapshotLoader.txIn` and
      `SnapshotUtxoLsm.inputOf` (33..40-byte keys, leading-zero rejection, overflow-checked
      index) — port `LedgerSnapshotCodec.TableCursor`'s checks (S-1).
- [ ] **R-S2** Port the `PackReader` varint discipline into `MaryCompactValue`/`MemPackTxOut`:
      bounded varints (≤10 bytes, overflow-rejecting), reject `coin < 0`, checked-int + capped
      asset count, rep-offset validation against `repLen`, full-consumption check (S-2).
- [ ] **R-S3** One `requireNonNegative(readUInt(), what)` helper at EVERY coin/slot/epoch/
      counter read in `SnapshotLoader` (mirror the facade's `nonNegative`); BigInteger or
      `addExact` for the reward-map running total (S-3, and the checkpoint-codec coin fields of
      S-8).

### P1 — checkpoint/epoch state

- [ ] **R-L1** Capture `rewardFeeSnapshot` in `LocalUndo` AND the checkpoint `Snapshot`
      (restoring directly instead of via `seedPots`); make `seedPots` seed-only. Closes this
      report's L-1 (rollback trigger) and the 2026-09-08 review's E1 (checkpoint trigger) with
      one change.
- [ ] **R-S4** Cap HashMap pre-sizing against remaining input in both checkpoint codecs and
      `SnapshotLoader.loadUtxo`; widen the boot heal catches to include `Error` for this known
      allocation failure mode (S-4).
- [ ] **R-S5/S6** Minimum-arity checks in every positional decoder (`requireArrayAtLeast`
      idiom); strict `Nonce.decode` (arity/tag pairing, 32-byte values) and `loadChainTip`
      (`withOrigin ∈ {0,1}`, 32-byte hash, non-negative slot) (S-5, S-6).

### P2 — storage layer

- [ ] **R-X1** `persistUpTo`: use the clamped `settleTo` and pin the fold to the main fork
      before any D2/D3 seam re-enablement (X-1).
- [ ] **R-L2** `Math.addExact` in `accrueFees` (L-2); pot guards in `applyMir` before any
      pre-Conway MIR wiring (L-3).
- [ ] **R-X5** Cap the bootstrap spool `valueLength` at remaining file bytes (X-5); NOFOLLOW
      symmetry in `UtxoRun.buildSorted`/`fsync` (X-4).
- [ ] **R-S7/S8** Long-domain discriminant checks before switch; relay `len >= 1`; UnitInterval
      bounds; `readRational` pinned to tag 30 with `0 ≤ n ≤ d` (S-7, S-8).

### Carry-over (still open from the eighth pass)

- R-M1b/R-M1c (single-winner fall-through + CANNOT_FETCH pricing) — re-graded HIGH, see §1.
- R-MED04 ≡ X-2, R-MED03, R-MED01, R-NEW01, R-09..R-11 (governance), and the Conway/UPLC/CBOR
  P0 items (R-W1..R-W7, R-CB1, R-U1..R-U4) — unchanged; check each against the 2026-09-08
  review's register (L6 overlaps R-CB1's flat-constant class; L4 overlaps R-W8; L7 overlaps
  R-MED03; L8 overlaps R-W3) before scheduling, to avoid double-work.

---

*Method note: three specialist subagents read their full scopes (`LedgerState.java` + reward/pot
support classes + both production callers; the snapshot/checkpoint codecs + facade + consumers;
the eleven storage UTxO files + dependencies + wiring traces) and reported only file:line-
demonstrated defects. The lead re-pinned every cited line at HEAD `87b85c098` (8 days after the
specialists ran; no intervening commit touches the cited files) and cross-checked each finding
against the 2026-09-08 review to mark duplicates. The ScriptContextBuilder specialist re-launched
after a quota interruption; its results append as §5.*
