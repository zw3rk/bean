# Eighth-pass residual closeout — snapshot codecs, LedgerState, storage UTxO layer

**Date:** 2026-09-09 · **Branch:** `work/adversarial-review-2026-09-08` · **HEAD:** `87b85c098`
**Companion to:** `2026-09-01-full-codebase-ultra-deep-adversarial-review-eighth-pass.md` (committed `c8daed8`)
**Cross-reference:** `2026-09-08-full-codebase-adversarial-review.md` (a parallel review cycle whose fixes landed between the two reports)

This pass closes the residual areas the eighth-pass report disclosed (§4.1 coverage note,
§7 coverage note, §10 "Residual areas"): `LedgerState.java` (epoch/rewards), the snapshot/
checkpoint decode codecs, the storage UTxO layer, and `ScriptContextBuilder` (phase-2 context
byte-exactness). Four specialist subagents read each scope in full; every finding below was
re-verified by the lead at file:line against the CURRENT HEAD (the first three specialists ran
8 days earlier — all cited line numbers re-pinned; none of the intervening fix commits touch the
cited files).

**New open findings: 4 HIGH · 10 MEDIUM · 7 LOW · 4 INFO**, plus 2 items recognized as duplicates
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

## 5. ScriptContextBuilder / phase-2 context (new findings P-1..P-9)

Specialist pass: `ScriptContextBuilder.java` (all 1,283 lines), `ScriptDataBuilder.java`,
`ScriptDataBuilderBridge.java`, `Phase2Validator.java` (all 767 lines) read fully, plus the
consumer types, the pinned encoding spec (`lode/research/plutus/scriptcontext-encoding.md`), the
translation golden and its disabled gates. Assessment: the TxInfo SHAPE (field counts/order,
constr indices, calling conventions, validity-interval shapes, CBOR primitives, datum dedup,
cert arms) is faithful and determinism holds (no HashMap iteration leaks into output bytes); the
open divergences concentrate in ORDERING PREMISES the golden gate does not cover and in
fail-OPEN placeholder handling. Four findings were re-verified at file:line by the lead
(**corroborated**); the rest carry the specialist's confidence.

**P-1 — V3 `txInfoWdrl` order and REWARD redeemer-pointer resolution are script-first, contradicting the ledger's `Map RewardAccount` byte order (key-first).** Severity: **HIGH.**
`ScriptContextBuilder.java:872-928` (`sortedWithdrawals(tx, keyFirst)`, V3 uses
`keyFirst=false`), `sortedWithdrawalCredentials` (`:893-895`) — which drives the V1/V2 REWARD
purpose, the V3 ScriptInfo, AND `Phase2Validator.findScript`'s REWARD resolution — **corroborated
this pass**, including the decisive evidence: `TranslationGoldenTest.java:498-502` DISABLES the
gate for exactly this field (`knownResiduals = Set.of("V3.txCerts", "V3.wdrl")`) and its own
comment concedes "Single-entry V3 wdrl are byte-exact" — multi-entry order was never
oracle-verified. The in-code premise ("ledger `Credential` Ord = ScriptHashObj < KeyHashObj") is
doubly wrong: the V3 map is keyed by `RewardAccount` BYTES (header 0xE key < 0xF script ⇒
key-first), and cardano-ledger declares `Credential = KeyHashObj … | ScriptHashObj …`
(KeyHashObj first). Scenario: a valid V3 tx withdrawing from `{keyA(0xE0…), scriptB(0xF0…)}` —
the node's REWARD `RdmrPtr` index for scriptB is 1 (key-first position); bean's
`rewardCred(index=1)` returns keyA: wrong credential in the purpose/ScriptInfo, `findScript`
gets a key credential → lone-witness fallback or null → the correct validator never runs;
enforcement on ⇒ reject-valid, and a forge mis-orders `txInfoWdrl` bytes. Bean's own V1/V2 wdrl
encoding (key-first) and its REWARD pointer resolution (script-first) index the SAME ledger map
with opposite orders. Fix: sort V3 wdrl and the REWARD pointer list by raw 29-byte
reward-account bytes; pin against the live node (`ctxdump`) with a mixed key+script withdrawal
fixture; re-enable the `V3.wdrl` golden gate.

**P-2 — V3 `treasuryDonation`: explicit zero collapses to `Nothing` where the node emits `Just 0`.** Severity: **MEDIUM.**
`ScriptContextBuilder.java:843-844` — **corroborated verbatim this pass**:
`tx.currentTreasuryValue() < 0 ? nothing() : just(...)` (sentinel presence, correct) beside
`tx.donation() == 0 ? nothing() : just(...)` (no presence flag, wrong). Wire `22: 0` (legal
CDDL `? 22: coin`) translates to `Just (Lovelace 0)` at the node, `Nothing` in bean — same class
as the already-fixed L2 total-collateral bug (`f090e8cbc`). Rare trigger; golden-blind. Fix:
`donationPresent` flag or `-1` sentinel like the treasury field.

**P-3 — V3 `txInfoVotes`/VOTE pointer: script-voters sorted before key-voters within a rank — same inverted-Ord premise as P-1.** Severity: **MEDIUM.**
`ScriptContextBuilder.java:522-545` (`VOTER_ORDER`: `int s = Integer.compare(voterIsScript(a) ?
0 : 1, voterIsScript(b) ? 0 : 1)` within Committee/DRep ranks), `:437-445` (`voteCred`),
`:627-634` (`voterAt`). Upstream `Voter` derives its Ord with ledger `Credential` = KeyHashObj
first ⇒ key-first within a rank. A tx voting as both a DRep-key and DRep-script voter diverges
in `txInfoVotes` byte order AND mis-resolves the VOTE `RdmrPtr` index → wrong/no validator.
Golden coverage of mixed same-rank voters is effectively nil. Fix: flip the within-rank
comparator to key-first; pin with a synthetic two-voter fixture against `ctxdump v3info`.

**P-4 — Byron addresses: V1 `txInfoInputs` doesn't drop Byron inputs (contradicts the repo's own pin); every Byron/unknown address is silently replaced by a fabricated all-zero `PubKeyCredential`.** Severity: **MEDIUM.**
`ScriptContextBuilder.java:1049-1056` (no V1 filter), `:1071-1101` (zero-cred substitution),
`:1160-1166` (`outputAddress`); the pin `lode/research/plutus/scriptcontext-encoding.md` §5 says
"V1 Alonzo drops Byron-address inputs". `UtxoEntry.paymentAddress`'s discriminated `Bootstrap`
marker is never consulted. (a) V1: a script on a tx that also spends a Byron UTxO (legal on
mainnet) sees an extra input entry the node's context lacks; (b) V2/V3: Byron TxOuts get
`Address (PubKeyCredential 0×28) Nothing` — never oracle-verified (golden set is
Conway-complete). Fix: implement the V1 drop; resolve upstream's actual bootstrap translation
(or fail closed) and pin with a Byron-bearing golden.

**P-5 — Fail-open placeholders and index clamping for out-of-range redeemer targets; V3 CERT silently substitutes an empty cert where V1/V2 throws.** Severity: **MEDIUM (low while enforcement off; rises at enforce-flip).**
`ScriptContextBuilder.java:1008-1013` — **corroborated this pass**: `certAt` returns
`constr(0, List.of())` for an out-of-range index while V1/V2 `certAtForCert` (`:245-253`)
THROWS on the same condition; same fail-open family at `spentInput` (`:388-393`), `mintPolicy`
(`:400-406`), `rewardCred` (`:424-430`), `voteCred` (`:437-445`), `voterAt` (`:627-634`),
`proposalAt` (`:639-646`), and the silent `continue` on non-29-byte reward accounts (`:876-878`).
Out-of-range pointers are phase-1-rejected by the node, so in monitor mode this poisons the live
differential with fabricated contexts; if enforcement flips with imperfect phase-1 pointer
coverage, an out-of-range redeemer evaluates against the LAST input/policy (clamped) or an empty
cert — accept-invalid potential. Fix: make all resolvers throw (the existing
`Phase2Validator` `catch (Throwable)` converts that to a failed redeemer).

**P-6 — Quadratic, ExUnits-free context construction: the whole TxInfo — including re-hashing every witness datum — is rebuilt per redeemer.** Severity: **MEDIUM.**
`Phase2Validator.java:141-181` — **corroborated this pass**: the per-redeemer loop calls
`ScriptContextBuilder.apply(...)` fresh each iteration; each call re-runs `buildContext` →
`datumMap`/`datumAssocList` → `sortedDatums` (`:1193-1201`: Blake2b-256 over EVERY witness datum
+ hex-format allocations + re-sort), plus `resolveSpendingDatum` (`:1243-1265`) re-hashing the
datum set again per SPEND redeemer, plus full TxInfo re-encoding. For R redeemers and D datums:
≈ R×(2D Blake2b-256 + D log D + whole-TxInfo CBOR) — entirely outside declared ExUnits (context
building is plain Java before CEK). An adversarial tx packing hundreds of small redeemers +
hundreds of witness datums (within tx-size limits) forces megabytes of redundant hashing per tx;
the node builds TxInfo once per tx. Bounded but a cheap CPU force-multiplier, and pure waste for
honest multi-redeemer txs. Fix: compute `sortedDatums` (ideally the whole per-language TxInfo)
once per `(tx, ws, lang)`; memoize the datum-hash map.

**P-7 — Bridge "faithful production repro" feeds different bytes than the block path: hardcoded `null` SlotTime emits raw slots where production emits POSIX time.** Severity: **LOW (diagnostic-only).**
`ScriptDataBuilderBridge.java:71-92` (`evalRedeemerProduction` passes `null` for `slotTime`) vs
the block path threading the real `SlotTime` (`LedgerValidator.evaluatePhase2`). Any RCA on a tx
with a validity interval evaluates a different ScriptContext than production — masking real
divergences or fabricating phantoms. No production caller (node-diagnostics + tests only). Fix:
thread a `SlotTime` parameter.

**P-8 — Governance sub-action maps/lists preserve wire order instead of the ledger's `Data.Map`/`Set` key order.** Severity: **LOW.**
`ScriptContextBuilder.java:728-756` (treasury withdrawals "in wire order", committee
added/removed), `ScriptDataBuilder.java:370-385` (`changedParameters` in wire tag order).
Upstream decodes into sorted maps/sets; a legal tx with non-canonically-ordered multi-entry maps
yields different PROPOSE-context bytes. Inconsistent with bean's own deliberate re-sorting of
`votesV3`. Low probability (builders emit sorted keys) but attacker-constructible; golden
coverage nil. Fix: re-sort to the upstream `Data.Map` invariants.

**P-9 — Signed-long coin encoding for fee/ada entries.** Severity: **INFO.**
`ScriptContextBuilder.java:826` (`i(tx.fee())`) and `ScriptDataBuilder` ada entries vs the
correct `iBig(ValueConservation.u64(...))` in `treasuryWithdrawalsMap`. Unreachable (supply
bounds + decode-side ≥2^63 rejection); consistency note only.

### Verified sound (specialist)

TxInfo field counts/order for V1(10)/V2(12)/V3(16) exactly per the pinned spec; ScriptContext
shells and 3/2/1-arg calling conventions; TxId/TxOutRef version split (`Constr 0 [B]` vs bare
`B`); purpose/ScriptInfo constructor indices incl. the `getBabbageSpendingDatum`-resolved
`Maybe Datum` with NO single-witness fallback (the documented self-inflicted-divergence fix is
in place); redeemers-map RdmrPtr ordering defensible under upstream's positional
`unsafeFromList` (kept on the enforce-flip watchlist — the one ordering where bean's map is not
ascending by its own Constr tags; duplicate-pointer dedup last-wins matches `Map.fromList`,
regression-pinned); determinism (every `Map.copyOf` consumer neutralizes iteration order via
TreeMap/explicit sorts with total comparators); validity-interval shapes incl. the
`strictUpperBound` quirk and `pvMajor > 8` gate; exact two-segment Byron/Shelley SlotTime
conversion; canonical PlutusCore.Data CBOR primitives (Constr 121/1280/102, indefinite lists,
definite maps, minimal-width headers); Value/mint encoding (ada-first, unsigned-ascending
policies, V3 zero-ada omission, `iBig` burn-safe quantities); datum dedup by Blake2b-256 +
ascending sort; V3 TxCert arms 0-10 with the PV9 deposit rule; V1/V2 `CertificateNotSupported`
throws incl. the whole-context governance-cert throw; missing-data handling for non-Byron
(unit-datum V1/V2 convention, `Nothing` ScriptInfo/reference-script); opaque datum/redeemer
bytes (no recursion exposure); bridge isolation from block validation.

### P-series remediation (ordered)

- [ ] **R-P1** Key-first ordering for V3 `txInfoWdrl` + the REWARD pointer list (raw 29-byte
      reward-account sort); live-oracle pin with a mixed key+script fixture; re-enable the
      `V3.wdrl` golden gate (P-1).
- [ ] **R-P3** Key-first within-rank voter ordering for `txInfoVotes` + the VOTE pointer plan;
      two-voter oracle fixture (P-3).
- [ ] **R-P2** `donation` presence flag / `-1` sentinel so an explicit `22: 0` emits `Just 0`
      (P-2 — mirror the L2 collateral fix `f090e8cbc`).
- [ ] **R-P5** All purpose-target resolvers throw on out-of-range indices (fail the redeemer),
      removing clamps and placeholders; stop silently dropping malformed reward accounts (P-5).
- [ ] **R-P4** Implement the V1 Byron-input drop per the repo's own pin; resolve the V2/V3
      bootstrap-address translation against upstream (or fail closed); Byron-bearing golden (P-4).
- [ ] **R-P6** Build `sortedDatums`/TxInfo once per `(tx, ws, lang)`; memoize the datum-hash map
      (P-6).
- [ ] **R-P7/P8** Thread `SlotTime` into `evalRedeemerProduction` (P-7); re-sort governance
      sub-action maps to `Data.Map` key order (P-8).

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

*Method note: four specialist subagents read their full scopes (`LedgerState.java` + reward/pot
support classes + both production callers; the snapshot/checkpoint codecs + facade + consumers;
the eleven storage UTxO files + dependencies + wiring traces; `ScriptContextBuilder` +
`ScriptDataBuilder(+Bridge)` + `Phase2Validator` + the pinned encoding spec and golden gates)
and reported only file:line-demonstrated defects. The lead re-pinned every cited line at HEAD
`87b85c098` and cross-checked each finding against the 2026-09-08 review to mark duplicates. The
ScriptContextBuilder specialist re-launched after a quota interruption; its results are folded as
§5 with the same corroboration standard (P-1, P-2, P-5, P-6 lead-verified).*
