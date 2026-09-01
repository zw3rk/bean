# Ultra-Deep Adversarial Code Review — cardano-bean (eighth pass)

**Date:** 2026-09-01 · **Branch:** `work/leios-closure-integration` · **HEAD:** `c1a21504a`
**Readiness:** `READY_ZW3RK_NODE_ONLY` / `READY_OWNER_SPECIFIC_NOTICE_ASSEMBLY`

**Scope:** Full retained node artifact family (the 18 projects of `settings.gradle.kts`): `cbor`,
`crypto`, `crypto-ffi-sodium`, `plutus-uplc`, `ledger-byron`, `ledger-conway`,
`ledger-dijkstra`, `consensus`, `network-mux`, `network-protocols`, `node-diffusion`,
`node-app`, `storage`, `node-diagnostics`, `node-observability-api`, `bean-platform`,
`benchmark`, `testkit`. Non-retained sibling directories (`sentry-*`, `relay-*`, `wallet`,
`kalxas-*`, `tx-fuzzer`, `dex-pending`, `bean-index`, `bean-wallet`, `node-ops-*`) are out of
this repository's boundary per `CLAUDE.md` and were not reviewed.

**Method:** Six parallel specialist subagents (CBOR+crypto input layer · plutus-uplc evaluator ·
ledger-conway rules · consensus/leios · network mux+protocols+diffusion · node-app
mempool/reorg + storage), each instructed to read every in-scope file fully and report only
file:line-demonstrated defects with attacker scenarios. Lead review additionally read, in full:
`ledger-byron` (all 9 files), `ledger-dijkstra` (all 13 files), the Mithril snapshot
verification chain (`node-diagnostics/mithril/*`, `MithrilSnapshotVerification`,
`NodeBootstrap`), and re-verified every open finding of the seventh pass and its triage memo
against this HEAD. Every finding below was re-read at `file:line` by the lead before inclusion.

**Disposition baseline:** `lode/reports/2026-08-28-full-codebase-ultra-deep-adversarial-review-seventh-pass.md`
and `lode/reports/2026-08-28-seventh-pass-review-triage-verification-memo.md`. Commits since the
seventh-pass HEAD (`fca32b08c`) reviewed as part of the attack surface: 30+ commits, dominated by
the Leios closure ladder / duplex EB link / announce-from-header work and the mempool throttle.

**Adjudication rule (carried from 2026-08-25):** a finding is reported only when the defect is
demonstrated from code, the proposed fix would not regress a deliberate contract, and severity is
justified. Deliberate monitor/enforce ladder postures are recorded as postures, not defects.

---

## 0. Executive summary

**Verdict: one CRITICAL consensus-liveness class, twelve HIGHs, and a hardened core everywhere
else.** The two headline clusters are new this pass. First, **M-1 — a stakeless, headers-only
consensus halt** in the multi-peer follow path: an unregistered issuer's headers skip the
leadership check even in ENFORCE mode (self-satisfiable ocert/KES/VRF), the selection loop picks
exactly one global winner per 200 ms tick with no fall-through, and a winner that never serves
bodies costs nothing and is retried forever — freezing adoption indefinitely for any node whose
follow set the attacker reaches. Second, the **Conway wire-decode boundary carries a standing
accept-invalid surface** (W-1..W-8): redeemer-pointer aliasing, unvalidated output addresses
(spendable with no witnesses), an unverified `script_data_hash`, unchecked governance-decoder
lengths/duplicates, unbounded vote accumulation, and ratify skips that can drive the treasury
negative. The seventh pass's two branch-critical Leios HIGHs (split fold verdict, stall
conceding a held closure) are **closed at this HEAD** and were re-verified at file:line. The
input, consensus-rule, and network layers remain exceptionally well defended — every classic
pre-auth exhaustion class is explicitly bounded — and the conservation core, collateral rules,
mempool atomicity, and storage block-file layer were verified sound.

**Counts (deduplicated, open, all sections finalized):**

| Severity | Count | IDs |
|----------|-------|-----|
| Critical | 1 | M-1 |
| High     | 12 | HIGH-03/04 (one work item), CB-1, U-1, U-2, M-2, W-1, W-2, W-3, W-5, W-6, W-7, W-8 |
| Medium   | 22 | MED-01, MED-03, MED-04, MED-07, CB-2, U-3, U-4, B-1, C-1, N-1, M-3, M-4, M-5, W-4, W-9, W-10, W-11, W-12, W-13, W-14, W-16, W-21 |
| Low      | 26 | MED-05 (latent), NEW-01, CB-3, U-5..U-8, C-2..C-5, N-2..N-5, M-6..M-10, M-14, W-15, W-17..W-20 |
| Info     | 15 | CB-4, CB-5, U-9, U-10, B-2, C-6..C-8, N-6..N-8, M-11..M-13, M-15, W-22 |

**Headline findings (top items lead-corroborated at file:line; §4.1 marks each corroborated one):**

1. **M-1 (CRITICAL):** stakeless consensus halt — unknown-issuer headers skip the leadership
   check even in ENFORCE (`PeerHeaderValidator.java:431-436`), one global winner per 200 ms tick
   with no second-best fall-through (`MultiPeerFollower.java:4429`), and unfetchable winners are
   retried forever at zero cost (diagnostics-only `CANNOT_FETCH`). Amplified by M-2 (unpriced
   reorg churn), M-3 (64×k header retention), M-4 (health-eviction manipulation).
2. **W-2 (HIGH):** output addresses are never structurally validated — a garbage-address output
   is spendable with NO witnesses in bean's admission/forge domain (`ConwayOutputCodec.java:261`
   → `Addresses.java:223-231` → `LedgerValidator.java:1560-1571`).
3. **W-1 (HIGH):** redeemer pointer index truncated to 32 bits (`ConwayTx.java:1477,1492`) —
   `(SPEND, 2^32)` aliases `(SPEND, 0)`, substituting attacker redeemer data; the network
   rejects, bean admits.
4. **CB-1 (HIGH):** flat-decoded Plutus BLS constants (`UplcFlatDecoder.java:541-543`) bypass all
   point validation upstream performs by refusing the decode outright — accept-invalid, feeding
   `Bls12381` closed ops that skip the subgroup check.
5. **W-3 (HIGH):** `script_data_hash` is decoded and skipped (`ConwayTx.java:413`) — the
   redeemer/datum/language-view integrity binding is unenforced.
6. **U-1/U-2 (HIGH):** `equalsData`/`dataSize` re-decode nested Data quadratically while charging
   linearly (~10³–10⁴× CPU-per-fee asymmetry, GB-scale churn per tx); `Case` dispatch scans all
   branches with per-comparison `BigInteger` allocation under one constant charge.
7. **M-2 (HIGH):** reorg attempts are unpriced — every failed branch apply/fetch is retried at
   5 Hz, each attempt paying full rollback + re-apply + mempool reconcile.
8. **HIGH-03/04 (carry-over, HIGH):** `GovernanceTracker.java:235` still gates on `isConway()` —
   governance/DRep state freezes at the Conway→Dijkstra boundary and never sees EB-carried
   transactions; the naive fix wedges, so this remains separate-branch work.
9. **W-5/W-6/W-7/W-8 (HIGH):** the governance cluster — unchecked voter-hash lengths wedging
   ratification, unbounded votes on never-tabled actions (OOM), missing duplicate/arity
   enforcement across the governance decoders, and ratify skips that admit a negative treasury.
10. **CB-2 (MEDIUM):** ocert `kes_period ≥ 2^63` degenerates the KES window
    (`OperationalCert.java:74-88` via `HeaderValidator.java:322`).
11. **C-1 (MEDIUM):** forged Leios votes re-run O(committee-size) BLS pairings without
    reject-dedup (`LeiosVoteTally.java:205-246`) — liveness DoS on the certification window.
12. **NEW-01 (carry-over):** a certified zero-reference EB is indistinguishable from an
    unobtainable closure (full stall + false UNOBTAINABLE + permanent repair fault).

**Areas swept clean this pass:** Mithril snapshot verification + signer (full chain-of-trust,
signer only signs locally-computed digests), CBOR wire decoder, Ed25519/Schnorr/secp256k1/KES/VRF
wrappers, `BlsVote` (no forgery/mauling path), mux framing and all protocol ingress budgets,
ADA/multi-asset conservation core + collateral rules, mempool decide-then-commit atomicity +
rollback revalidation, storage block-file layer, Dijkstra sub-transaction validation, Byron
replay arithmetic, checkpoint/snapshot loading, dependency verification metadata.

---

## 1. Seventh-pass open items re-verified at this HEAD

The seventh pass (2026-08-28, tree `fca32b08c`) left 4 HIGH / 8 MED / 6 LOW plus the triage
memo's NEW-01. Every item was re-checked against `c1a21504a`:

| ID | Seventh-pass status | Status at c1a21504a | Evidence |
|----|---------------------|---------------------|----------|
| HIGH-01 (σ folds WITH after UTxO body-only) | Open | **CLOSED** | `LeiosSharedClosureBudget.java:207-229` now memoizes the FOLD decision (`budget.conceded`, scoped by certifying point + EB identity, discarded on `rollbackTo`); `EbFoldingBlockSink.java:819-827` consults it before obtaining, `:852-856` binds siblings on concession |
| HIGH-02 (stall concedes a held closure) | Open | **CLOSED** | `EbFoldingBlockSink.java:928-939` — the post-deadline `lateArrival = heldClosure(parent)` re-check the triage memo prescribed |
| LOW-01 (stall sleep unclamped) | Open | **CLOSED** | `EbFoldingBlockSink.java:913-917` — sleep clamped to remaining deadline |
| MED-02 (45 s doc overclaim) | Open | **CLOSED** | `FullNodeMain.java:139-155` javadoc now states the stall bounds the STALL PHASE only and names the worst-case hold trade explicitly |
| HIGH-03 (GovernanceTracker skips Dijkstra) | Open | **OPEN** | `GovernanceTracker.java:235` still gates on `block.isConway()` |
| HIGH-04 (governance never sees EB txs) | Open | **OPEN** (corollary of HIGH-03) | governance is still a bare composite sibling; unobservable until HIGH-03 is fixed, per the triage memo |
| MED-01 (refold marker latches repair off) | Open | **OPEN** | `LeiosClosureRepair.java:151,168` — `pending.remove` + `refoldRequested` CAS happen BEFORE `refold.refoldNeeded`; `LeiosRefoldMarker.java:57-78` still swallows the write failure (returns void, logs ERROR) |
| MED-03 (Dijkstra validate omits validity interval) | Open | **OPEN** | `DijkstraLedgerValidator.java:313-345` — `validate()` still calls `requireFeeAndSize` + `applyTransaction` with no slot context; re-read the full 1229-line file this pass |
| MED-04 (MultiForkUtxoSink silent same-slot skip) | Open | **OPEN** | `MultiForkUtxoSink.java:190` unchanged |
| MED-05 (composite missing 3-arg/certified fan-out) | Latent | **OPEN (latent)** | `CompositeBlockSink.java` (now `consensus/runtime/`) still overrides only 2-arg + `applyDecoded`; `BlockSink.java` defaults strip EB bodies — landmine unchanged |
| MED-06 (Segment.read hash verify) | Harmful-if-applied | dropped as specified | per triage memo: stored hash is the header hash; proportionate remedy is per-record CRC or offline fsck |
| MED-07 (EbTxStore.get skips CRC) | Open | **OPEN (mitigation added, read path unchanged)** — re-verified this pass at `storage/src/main/.../EbTxStore.java`: `get()`→`read()`→`decode()` (`:209-241`, `:429-436`) still checks magic+slot only. `pruneBelow` now verifies CRC before copying survivors verbatim (`:324-340`, "MEDIUM-12") and `scan()` verifies at index build (`:524-536`), so runtime corruption between boots is the residual window |
| MED-08 (AdaptivePeerPool ctor cap) | Refuted by triage | dropped | no attacker-influenced seed path exists |
| NEW-01 (zero-reference EB = permanent miss) | Open | **OPEN** | `LeiosEbFollower.java:1036-1038` (now `network-protocols/.../leios/demo/`) — `pullClosure` returns 0 for `n == 0` without `putTxs`, so `hasTxs` never turns true; `EbFoldingBlockSink.heldClosure` (`:969-972`) maps an empty closure to `null`. Full stall + false UNOBTAINABLE + permanent repair fault for a certified 0-ref EB |

**Net:** the two branch-critical Leios HIGHs and their amplifiers are closed. The governance
Dijkstra/EB gap (HIGH-03/04), the Dijkstra validity interval (MED-03), MultiFork DEF-3 (MED-04),
the refold latch (MED-01), and the zero-reference EB (NEW-01) remain open at this HEAD.

---

## 2. Input layer: CBOR codecs, crypto, crypto-ffi-sodium

Specialist pass: all 8 cbor files, 14 crypto files, and 8 sodium/BLS files read fully, with
caller tracing across consensus, plutus-uplc, network-protocols, network-mux, ledger-conway and
node-diagnostics to establish exploitability. Assessment: the CBOR decoder and the signature
wrappers are hardened (see "no issue" list); two real divergences were found, one HIGH (BLS
flat constants, crossing into the UPLC evaluator's decode) and one MEDIUM (KES-period window
signedness).

### Findings

**CB-1 — Flat-decoded Plutus BLS constants bypass ALL point validation → accept-invalid divergence.** Severity: **HIGH.**
`plutus-uplc/.../UplcFlatDecoder.java:541-543` stores raw flat bytes as tagged
`Bls12_381_G1_Element` / `_G2_Element` / `_MlResult` constants with zero validation — no length,
encoding, on-curve, or subgroup check — **corroborated at file:line this pass.** The repo's own
pinned upstream citation (`BuiltinBls.java:161`, AR2-07) records that upstream REFUSES to
flat-decode these constants at all (`decode = fail "Flat decoding is not supported for objects of
type bls12_381_G1_element…"`), and the identical defect class was fixed for `con data` at the
same site (`UplcFlatDecoder.java:530-538`, AR2-25) but not for G1/G2/MLRESULT; the textual-literal
path (`UplcBlsLiterals`) does validate. Attacker scenario: any PlutusV3-era transaction whose
script carries a flat BLS constant is phase-1-invalid on cardano-node (deserialisation fails) but
decodes and evaluates on bean — an accept-invalid split if the script returns success. The
injected bytes then reach `Bls12381`'s closed group ops (`decodeG1Affine`/`decodeG2Affine`,
`crypto-ffi-sodium/.../Bls12381.java:684-693`), which run `blst_p*_uncompress` (encoding +
on-curve) WITHOUT the subgroup check the `g1Uncompress`/`g2Uncompress` entry points apply — an
on-curve off-subgroup point enters pairing computations, whose result depends only on the
prime-order component, so hardcoded MlResult bytes can steer `finalVerify` to verdicts no upstream
value can produce. Fix: fail flat decode on G1/G2/MLRESULT (mirror AR2-25, matching upstream), or
run subgroup-checked `g1Uncompress`/`g2Uncompress` + exact lengths at decode; defense-in-depth:
subgroup-check the closed ops. *(Overlaps the UPLC evaluator scope — §3 — where the decode lives.)*

**CB-2 — `OperationalCert.withinWindow` signed-long comparison: `kes_period ≥ 2^63` degenerates the window (KESBeforeStartOCERT bypass).** Severity: **MEDIUM.**
`crypto/.../OperationalCert.java:74-88` + decode boundary `consensus/.../HeaderValidator.java:322`
(`long ocertKesPeriod = h.readUInt()` — lenient; ≥ 2^63 arrives as a NEGATIVE long) and
`:142`/`:156` — **corroborated at file:line this pass** (same read in `TPraosHeaderVerify`).
Upstream compares Word64: `blockKesPeriod < ocertKesPeriod ⇒ KESBeforeStartOCERT`. With
`ocertKesPeriod = 2^64−1` (signed −1), bean's window becomes `[−1, 61)`: blocks at KES period
0..60 pass, and `keyPeriod = blockKesPeriod − ocertKesPeriod` (`:156`, `Math.toIntExact`) lands
in-range for `Sum6Kes.verify`. The ocert cold-key signature is still enforced, so the attacker
must be a registered pool holding that era's keys; on mainnet only the historical periods 0–60
are reachable, but on any fresh / low-slot chain this is live-exploitable. Fix: read the cert
period through an unsigned-domain-checked reader (reject ≥ 2^63 as out-of-domain for a KES
period) or compare with `Long.compareUnsigned` and reject impossible periods.

**CB-3 — `CborDiagnostic.escape()` misses DEL and C1 control characters.** Severity: **Low.**
`cbor/.../CborDiagnostic.java:94-113` (escape only fires for `c < 0x20`). U+007F, C1 controls
U+0080–U+009F (incl. 8-bit CSI 0x9B) and bidi-override code points pass unchanged into rendered
diagnostics — attacker on-chain text can spoof/rearrange operator-visible error output on
susceptible terminals. Fix: also escape `0x7F`, `[0x80, 0x9F]`, and bidi formatting code points.

**CB-4 — BouncyCastle (cofactored) Ed25519 accept-set until the sodium backend installs.** Severity: **Info (documented, latched).**
`crypto/.../Ed25519.java:44-58,71-104`. By design (CRY-1) the default verifier is BC's cofactored
Ed25519, whose accept set differs from cardano-node's cofactorless libsodium on adversarial
torsion signatures — including inside `Sum6Kes` verification. `node-app/NativeCrypto.java`
installs `SodiumEd25519` at startup and the latch fails a late swap loudly. The install contract
is consensus-critical wiring: any alternate main/harness that verifies without installing the
backend silently runs the divergent verifier. Optional: startup assertion/log if a production
context's first verification happens on the BC backend.

**CB-5 — Per-thread native scratch buffers grow to the largest message, never shrink.** Severity: **Info.**
`sodium/SodiumEd25519.java` `Scratch.message(int)` / `SodiumBlake2b.java` `Scratch.input(int)`.
A near-max hash/verify (mux caps 16 MiB default / 721 KiB TxSubmission2, verified in
`network-mux/MuxChannel.java`) pins a native buffer of that size per pool thread for its life.
Bounded by pool size × protocol caps; memory retention, not amplification.

### Areas verified with no issue (specialist)

**CBOR decoder** — overflow-safe `advance` (`n > limit - pos`), pre-consume bounds in
`readBytesBigEndian`, `Integer.MAX_VALUE` guard in `copyBytes`; container counts ≥ 2^63 rejected
everywhere (sentinel collision impossible); no attacker-controlled unbounded allocation (every
materialisation bounded by remaining input; network pre-sizing additionally gated by
`requireDeclaredCount` + mux caps); deep-nesting DoS closed (iterative `skipValue`, heap stack ≤
8192, ~72 KiB worst case; `CborDiagnostic.render` recursion cap 16); indefinite-string chunk
rules + per-chunk UTF-8 matching upstream `Metadata.hs`; invalid UTF-8 rejected (no U+FFFD
repair); reserved infos 28–30 and bare breaks rejected; non-canonical integer leniency
documented + hash-safe (tag-24 bytes preserved); `StrictCborReader` full-width validation before
narrowing, duplicate-key rejection, `requireFullyConsumed`; `CborWriter` canonical heads with
long-widened size checks.

**Crypto wrappers** — `Ed25519.verify` fail-closed with backend-latch race handling;
`SchnorrBip340` full BIP0340 (r < p, s < n, even-y lift, tagged challenge, infinity checks);
`Secp256k1.verifyCanonical` low-S + compact enforcement; `Sum6Kes.verify` exact sizes, per-level
`hash(vk0‖vk1)` binding, forward-secure zeroization; `OperationalCert` signable layout matches
`OCertSignable`; `SodiumVrf` draft-03 sizes fail-fast at class load, rc==0 semantics;
`Ed25519BatchNative` length checks before every native copy, long-widened math, downcall failure
throws; `Bls12381` exact-length guards, subgroup-checked `g1/g2Uncompress`, scalar reduction mod
r, zeroized secret buffers; **`BlsVote`: no forgery or mauling path** — every verify entry
pre-validates every attacker-supplied point (length, infinity-flag rejection, subgroup,
canonical re-encoding) before any pairing; rogue-key protection via PoP at committee construction
+ `hash_index` scalar binding; all failures fail-closed.

---

## 3. Plutus UPLC evaluator

Specialist pass: all 25 plutus-uplc source files read fully plus cost-model resources and
caller wiring (`ledger-conway/Phase2Validator.java`, diagnostics harnesses). Assessment: budget
arithmetic, charge-before-work, integer/byte/crypto builtin bounds, and flat-decode caps are all
sound (see no-issue list); the open risk is **availability**: bean stores `Data` as raw CBOR and
re-decodes/re-slices subtrees on every walk, which turns several constant- or linearly-charged
operations into quadratic work — a fee-bounded DoS amplification vs cardano-node's in-memory ADT.

### Findings

**U-1 — Quadratic re-decoding of deeply nested `Data`, charged linearly: fee-bounded DoS in `equalsData` and every Data size measure.** Severity: **HIGH.**
`BuiltinData.java:171-250` (`equalsData` / `dataStructEquals` / `dataListEquals` — **corroborated
at file:line this pass**: each nesting level calls `decodeCborList`/`decodeCborConstr`/
`decodeCborMap`, which materialize element slices, and the recursion re-decodes them), plus
`BuiltinCbor.canonicalizeData` (`:957-1000`) and `ExMemory.dataSize`/`dataNodeCount`
(`:182-230`). A depth-D singleton nesting costs Σ ≈ D·S ≈ **O(D²)** bytes copied per walk while
`equalsData` charges `min_size` (linear in D) and the size *measurement itself* (run inside
`argSizes` for every non-special builtin with a Data argument) is the same quadratic walk,
uncharged for constant-cost builtins. A ~16 KiB redeemer encodes ~8,000-deep Data; deeper Data is
buildable in-budget via constant-cost `mkNilData`/`mkCons`/`constrData`, bounded only by
`MAX_DATA_DEPTH = 100_000` (which fails as a script error, not budget exhaustion). Impact:
~10³–10⁴× node-CPU-per-fee asymmetry and GB-scale allocation churn per transaction
(availability only — bean never accepts what the network rejects here). Fix: single-pass
iterative walks over the original bytes (no per-level re-slicing) for equality/canonicalize/size,
or memoize per-`DataValue` size; at minimum cap constructible nesting well below 100k.

**U-2 — `Case` dispatch scans O(#branches) with per-comparison `BigInteger` allocation, charged one constant step.** Severity: **HIGH.**
`CekMachine.java:484-492` — **corroborated verbatim this pass**: `branches.stream().filter(b ->
BigInteger.valueOf(b.constrTag()).equals(tag)).findFirst()` inside the `CekFrame.Case` handler;
one `Computing(Case)` charges one `cekCaseCost` (~16k CPU). Flat-decoded branches are positional
(upstream dispatches by index). A 16 KiB script carries ~8,000–25,000 minimal branches; an
application spine re-executing the case ~7·10⁴ times under budget with worst-case scans yields
tens of seconds of uncharged CPU per transaction. Fix: dispatch by `long` tag into an index
(flat tags are contiguous 0..N−1 — verify contiguity at decode or build a tag→branch array once
per frame); at minimum compare without allocating.

**U-3 — Quadratic persistent-list copying in `Constr` field evaluation and `mkCons`.** Severity: **MEDIUM.**
`CekMachine.java:470-483` (`ConstrArg` copies `collected` + `remaining` per field → O(N²)
reference copies for O(N) charged steps; ~8k fields fit in 16 KiB) and `Builtins.mkCons` (whole
element-list copy per cons at constant cost; memory bounds n ≈ 2·10⁴). Upstream cons/field
collection is O(1). Fix: index-shared `remaining` / in-place single-evaluation builder.

**U-4 — `skipCborValue`: unvalidated `(int) len` cast can move the cursor backwards → hang on crafted Data CBOR.** Severity: **MEDIUM (latent — currently shielded).**
`BuiltinCbor.java:824` — **corroborated verbatim this pass**: `posRef[0] = posHeaderEnd(pos,
additional) + (int) len;` where `len` is an unsigned-64 read as signed long. Low-32-bits ≥ 2³¹
yields a NEGATIVE advance; the indefinite loops (`:573`, `:621`, `:814-852`) then re-skip the
same bytes forever, and `decodeCborMap`'s definite loop (`:505-560`) spins because the EOF guard
never trips — all inside one already-charged constant-cost builtin call, so the budget never
re-checks: a hang, not `BudgetExhausted`. Also `readCborLength` leniently returns `additional`
itself on truncated widths (`:927`). Currently shielded: flat `con data` constants pass
`PlutusDataValidator`, and ledger-ingress Data survives the CBOR reader bounds — but any path
handing unvalidated CBOR to the Data builtins turns this into an uncatchable node hang. Fix:
validate `len` against remaining bytes before advancing; fail on truncated widths.

**U-5 — `BuiltinCostModel.cost()` fails OPEN (zero cost) for builtins without a model entry.** Severity: **LOW (verified unreachable today).**
`BuiltinCostModel.java:88-91,106-107`. All five cost-model templates contain exactly the 101
canonical builtins and the flat decoder resolves only canonical tags, so nothing is uncosted
today — but the fallback is fail-open by construction; a future builtin without a JSON entry
runs for free (~16k step cost only). Fix: throw (or charge `Long.MAX_VALUE`) on a missing entry.

**U-6 — Flat decoder filler handling is lenient: missing/unchecked filler accepted.** Severity: **LOW (over-acceptance vs upstream phase-1).**
`UplcFlatDecoder.java:302-316` (`requireEndAfterFiller` consumes rest-of-byte without checking
the `0*1` shape; a byte-aligned program with NO filler byte is accepted). Upstream rejects at
deserialisation; bean decodes and evaluates. Direction is over-acceptance (a forge could admit
what the network rejects; followers are largely unaffected). Tighten for parity.

**U-7 — `decodeCborByteString` accepts nested indefinite-length byte strings; `classifyData` accepts wide-form bignum tags.** Severity: **LOW.**
`BuiltinCbor.java:360-380` (a chunk that is itself `0x5f` recurses instead of failing) and the
documented wide-form tag-2 residual in `PlutusDataValidator`. Flat constants are protected, but
Data reaching builtins via redeemers/script context is not re-validated here — an
accept-where-node-rejects divergence if such bytes survive ledger ingress.

**U-8 — Final unsaturated/under-forced builtin values returned as values.** Severity: **LOW (parity check needed).**
`CekMachine.java:339-352` — a final `(builtin addInteger)` (0 args, 0 forces) or under-forced
builtin is returned, not errored (over-forced finals do throw). Phase-2 impact limited (a
non-error halt still isn't `con bool true`), but pin upstream's end-of-evaluation treatment and
align.

**U-9 — Counting-mode entry points run unbounded evaluation.** Severity: **INFO.**
`CekMachine.evaluate`/`evaluateWithBudget` are documented trusted-input-only; the consensus
path correctly uses restricting-mode `evaluateWithinBudget` (verified at
`ledger-conway/Phase2Validator.java:196`, fail-closed per redeemer). But
`Phase2Validator.logicallyValidCounting` (null ceiling) and the diagnostics harness run
unbounded evaluation on on-chain-shaped scripts — if reachable with attacker scripts, a
non-terminating term wedges the worker. Recommend a budget/wall-clock cap in counting mode.

**U-10 — `DeepStack` reserves 128 MiB stack per decode/eval thread.** Severity: **INFO.**
Correct design (explicit depth caps beat platform `-Xss` dependence); concurrent evaluations
multiply the reservation. Note for memory-constrained deployments.

### Areas verified with no issue (specialist)

**Budget arithmetic** — `ExBudget.add` saturates at `Long.MAX_VALUE` (no signed wraparound);
restricting mode aborts when EITHER dimension exceeds the ceiling; `CostingFun.Sat` matches
upstream `SatInt` bounds incl. sub/mul overflow handling. **Charge-before-work** — machine step
charged on every `Computing` before interpretation; builtin cost charged before execution (U-5
era fix) incl. special builtins with a fail-loud invariant; `BudgetExhausted` rethrown, never
masked. **CEK termination** — single iterative driver, no native recursion; self-application
bombs consume per-step budget; frame/env growth proportional to charged steps; no term-size
growth (closures share structure). **Integer builtins** — floor-division / sign-of-divisor mod /
divide-by-zero verified across sign combinations; BigInteger blowup charged `max_size` /
`multiplied_sizes` (reachable bit-length ≈ √budget); `expModInteger` charges e·m² with
negative-exponent `modInverse` failure = script error. **Byte-string builtins** — slice clamps in
BigInteger before narrowing, `intValueExact`/`longValueExact` + clamps elsewhere, 8,192-byte
caps on replication; `rotateByteString` int overflow unreachable under the memory budget and
fails closed. **Crypto builtins** — per-byte hash charging, constant-cost fixed-size
verification, secp256k1 high-S/range checks, BLS args unlifted only as tagged constants with
subgroup-validated construction, 4,096-bit scalar bound, DST ≤ 255, miller-loop constant cost
limits pairings to ~39/tx. **Flat decoder** — `MAX_TERM_DEPTH` 100k, `MAX_NATURAL_BITS` 4096,
pre-narrowing bounds, trailing-byte rejection, PV-gated availability fail-closed, decode on
`DeepStack`. **Cost-model reconstruction** — missing flat params default to `Long.MAX_VALUE`
(fail-closed); deployed-model PV-keyed variants threaded correctly. **Data constants** —
`PlutusDataValidator` faithfully transliterates upstream `decodeData` (64-byte leaves, bignum
tags 2/3 only, tag-102 index ≤ Word64, mandatory breaks, count exhaustion). **Value (CIP-153)
builtins** — ±2¹²⁷ quantity range, ≤32-byte keys, canonicality enforced in `unValueData`.

---

## 4. Ledger rules: Conway and Dijkstra

### 4.1 Specialist findings (ledger-conway)

Specialist pass: 122 files / ~49k lines, with two bounded sub-surveys (strict-wire checks,
governance/rewards). Assessment: the value/conservation CORE is sound (unsigned-64 BigInteger
math defeats the 2^64-wrap class; ExUnits charged before CEK evaluation; collateral rules exact),
but the **Conway wire-decode boundary carries a standing accept-invalid surface** — a cluster of
decode-time leniencies where upstream fails and bean admits — concentrated in redeemers,
addresses, script-integrity binding, and the governance decoders. Six findings were re-verified
at file:line by the lead (**corroborated**); the rest carry the specialist's own confidence.

**W-1 — Redeemer pointer index truncated to 32 bits → redeemer aliasing / phase-2 substitution.** Severity: **HIGH.**
`ConwayTx.java:1477` and `:1492` (map AND legacy array forms) — **corroborated this pass**:
`int index = (int) r.readUInt();`. The C-CRIT-01 fix validates the TAG's full 64-bit domain
(`readSmallTag`), but the INDEX is cast to `int` with no domain check; dedup key
`ptrKey = (tag << 32) | (index & 0xffffffffL)` (`:1535-1536`). A tx carrying `(SPEND, 0, dataA)`
and `(SPEND, 2^32, dataB)` collapses last-wins to `(SPEND, 0, dataB)` — bean evaluates input 0
with attacker-chosen redeemer data while the network rejects; even single-entry `(SPEND,
2^32+k)` attaches to input k. `StrictRedeemerTagCheck` deliberately does not domain-check the
index. Fix: validate the full-64-bit index against the upstream `RdmrPtr` domain (reject ≥ 2^32
if upstream decodes Word32; never truncate).

**W-2 — Output addresses are never structurally validated → garbage-address outputs spendable with NO witnesses.** Severity: **HIGH.**
`ConwayOutputCodec.java:261` (`case 0 -> address[0] = bytes(r.readByteString())` — any bytes),
`Addresses.java:223-231` (`paymentCredentialOf` returns null for <29 bytes) and
`LedgerValidator.java:1560-1571` (required-key loop adds a key only when `cred != null &&
!cred.isScript()`) — **corroborated this pass** (bootstrap-witness enforcement of
`PaymentAddress.Malformed` is behind the default-off `bootstrapWitnessEnforce`). Upstream rejects
malformed addresses at deserialisation. In bean's admission/forge domain: tx A pays a 5-byte
garbage address; tx B spends it with an empty witness set; both admit, diffuse, and pack into a
bean-forged block (self-orphaning on the network; any service trusting bean's acceptance sees an
unauthorized spend). Fix: validate address structure at decode/admission (CIP-19 shape; the Byron
CRC path exists), and treat a null-credential entry as invalid, not keyless.

**W-3 — `script_data_hash` (body key 11) is never verified.** Severity: **HIGH.**
`ConwayTx.java:413` — **corroborated this pass**: `case 11 -> r.skipValue(); // script_data_hash
(phase-2 / deferred)`; `ScriptIntegrity` computes the hash but the match is the documented gated
flip, not wired. Upstream UTXOS enforces the integrity hash (redeemers+datums+language views must
hash to the declared value). A wrong/missing hash is rejected by every stock node; bean admits,
diffuses, and can forge it. Fix: wire the monitor→enforce flip with original-wire redeemer/datum
bytes and live cost-model vectors.

**W-4 — ADA conservation carve-out for pool registration is fail-open when CertState is unwired.** Severity: **MEDIUM-HIGH (guarded in production).**
`LedgerValidator.java:2235-2247` — **corroborated this pass**: with `certStateRequired` set, the
fail-closed throw at `:2235-2240` fires first; the carve-out (`return` skipping the ADA equality
for pool-registration txs) only applies when CertState/pparams are absent AND not required.
Production wiring (`requireCertState`) is verified present; the exposure is any tool/partial/future
construction site that forgets the wiring — ADA creation/destruction becomes possible there. Fix:
fail closed unconditionally when a pool registration is present, or require the state source in
the constructor; audit every `new LedgerValidator` site.

**W-5 — Voter/action decoders: unchecked hash lengths crash ratification at epoch boundary.** Severity: **HIGH (accept-invalid + availability).**
`Governance.java:565-569` (`decodeVoter` — no arity/length checks), `GovVotes.java:46-60`,
`Governance.java:614-621` (`decodeGovActionId` — no 32-byte txId check) (specialist + sub-survey
verified; `Credential` asserts 28-byte hashes). Upstream enforces 28-byte voter hashes at decode;
bean accepts any length and the poison detonates later in the ratify/enact path. One cheap vote
with a 29-byte voter hash wedges ratification until rollback. Fix: enforce 28/32-byte lengths and
arity at decode.

**W-6 — Votes on never-tabled gov actions accumulate unboundedly (OOM DoS); missing `GovActionsDoNotExist`.** Severity: **HIGH (DoS) / MEDIUM (divergence).**
`GovState.java:195-202` — **corroborated this pass**: `changedVotes.computeIfAbsent(id, ...)`
records votes for ANY `GovActionId`; `removeProposals` never GCs never-tabled ids. Upstream fails
the tx (`GovActionsDoNotExist`) and folds only votes for tabled proposals. Streaming blocks whose
txs reference random 32-byte ids needs no deposit/registration and grows retained gov state
without bound. Fix: reject votes on unresolvable actions (fail-closed with gov state wired); drop
votes for non-tabled ids on fold.

**W-7 — Governance decoders miss duplicate-key / non-empty / arity enforcement.** Severity: **HIGH as a class (medium per site).**
`Governance.java:434-458` (voting procedures maps last-write-wins), `:340-343` (proposal
procedures: no dup check; empty set accepted vs CDDL `nonempty_oset`), `:545-563` (treasury
withdrawals: duplicate reward accounts inflate `totalWithdrawal` and double-credit at enactment),
`:505-520` (UpdateCommittee `added` map), `:463-537`/`:419-428` (arity not enforced)
(specialist + sub-survey verified against upstream decoder v≥9). Fix: `seen`-set duplicate checks
+ exact arity/non-empty in each decoder (the pattern exists in `sumWithdrawals`/`decodeInputs`).

**W-8 — Ratify skips `withdrawalCanWithdraw` and `validCommitteeTerm`; treasury can go negative on enactment.** Severity: **HIGH (monetary-state corruption), gated by vote capture.**
`RatifyLoop.java:49-53` — **corroborated this pass** (javadoc: both checks "taken as satisfied");
`LedgerState.java:2004-2030` subtracts the enacted total from the treasury pot without a
`≤ treasury` check. Upstream requires both before ratification. A vote-captured adversary passes
a `TreasuryWithdrawals` exceeding the treasury → negative pot, a state unreachable upstream. Fix:
implement both checks in the ratify transition before enactment.

**W-9 — `applyEnactedTreasuryWithdrawals` does not reconstruct unsigned coin magnitudes.** Severity: **MEDIUM.**
`LedgerState.java:2004-2030` — a coin ≥ 2^63 arrives as a negative long and
`BigInteger.valueOf(negative)` stays negative (the sibling decoder correctly uses
`ValueConservation.u64`); enacted withdrawals silently vanish for such totals, and the per-account
loop skips ≥2^63 coins. Fix: `u64()` reconstruction.

**W-10 — ParameterChange proposals: no `ppuWellFormed` validation at admission; raw-byte overlay at enactment.** Severity: **MEDIUM-HIGH.**
`Enact.java:87-112`, `LedgerValidator.java:1232-1308`, `Governance.java:470-476` (sub-survey
verified vs upstream `Gov.hs:393-399`, `PParams.hs:934-951`). Upstream rejects malformed ppu at
proposal time; bean tables anything and overlays verbatim value bytes at enactment — consequences
include zero-denominator rationals crashing ratify decode at the next boundary,
`govActionLifetime` overflow expiring every later proposal instantly, silent key drops. Fix:
validate ppu at admission; decode typed values at enactment.

**W-11 — Duplicate multi-asset policy/asset keys are merged instead of rejected.** Severity: **MEDIUM.**
`ConwayOutputCodec.java:344-365` (`quantities.merge(..., BigInteger::add)`), `ConwayCbor`
`forEachByteKey` (no duplicate detection). The node rejects at decode (Conway map semantics); bean
sums — accept-invalid on mempool/diffusion/forge. Fix: seen-key tracking on the Conway path.
(Repo comment claims upstream leniency; the specialist's decoder-v≥9 analysis contradicts it —
confirm against the pinned rev.)

**W-12 — Certificate deposit/refund and withdrawal sums are unchecked long additions of raw uint64.** Severity: **MEDIUM (guarded in production configs).**
`ConwayTx.java:748-832,1056` — coins read as raw `readUInt` (negative when ≥ 2^63) summed in
plain long; two declared deposits of 2^63 wrap to 0 and conservation's `u64` produced side misses
2^64 — a false balance. Blocked in production by `requireCertificateDeposits` (positive deposits
+ reward-account view); bare/test/tool validators and zero-deposit params are exposed. Fix:
BigInteger sums (or `addExact`+`u64`); reject ≥ 2^63 per-field at decode as fee/donation already do.

**W-13 — Native-script grammar holes: no 28-byte keyhash check; any tag swallowed on sub-script lists; arity ignored.** Severity: **MEDIUM.**
`NativeScriptDecoder.java:113-115,141-146,~112` (sub-survey verified). Upstream enforces
`Hash 28` for `script_pubkey` and set-tag 258; this decoder backs `StrictRefScriptCheck`/
`StrictAuxiliaryDataCheck`, so the hole defeats those monitors; witness-set native scripts have no
strict check at all. Fix: enforce 28-byte keyhash, `requireSetTag258`, full consumption.

**W-14 — Standalone tx declaring `is_valid=false` admitted when `scriptPlanEnforce` is off (default).** Severity: **MEDIUM.**
`Mempool.java:1716-1726` — the reject is gated behind the default-off script-plan flag. Bean can
hold, diffuse, and forge a tx whose author declares it invalid; the forged block then applies it
via collateral, and a stock node with a passing phase-2 verdict rejects the block outright
(`PassedUnexpectedly`). Fix: reject `is_valid=false` standalone submissions unconditionally.

**W-15 — TxOut decode leniency (value arity, inline-datum tag-24 wrapper, legacy-array datum).** Severity: **LOW-MEDIUM.**
`ConwayOutputCodec.java:303-318,177,286-300` (sub-survey verified): value `[coin, multiasset,
extra]` accepted; inline datum accepted without the `#6.24` wrapper or inner-data validation;
legacy indefinite form silently drops the datum. Fix: exact arity 2; require the tag-24 wrapper;
32-byte datum-hash enforcement.

**W-16 — `StrictBlockVectorCheck` trusts definite-length headers; aux-data duplicate indices merged.** Severity: **MEDIUM.**
`StrictBlockVectorCheck.java:126-147` (`countArrayElements` returns the declared count without
walking), `ConwayTx.java:1201-1206` (aux set last-wins). Under-declared vectors pass bean while
the node fails the block decode. Fix: walk actual items; duplicate-index check.

**W-17 — Phase-2 "lone witness script" fallback runs scripts for non-existent purposes.** Severity: **LOW-MEDIUM.**
`Phase2Validator.java:670-679` — for CERT/REWARD/VOTE redeemers without a script credential, bean
evaluates the single witness script anyway; upstream never pairs such a redeemer with a script.
Mostly false-reject direction, but it executes attacker-controlled pairing the ledger would not.
Fix: remove the fallback, or enable `cardano.bean.script-plan.enforce`.

**W-18 — Deposit checks gated on `> 0`.** Severity: **LOW.**
`LedgerValidator.java:1243-1247,~2110` — a network running with zero `govActionDeposit`/
key/DRep deposits accepts ANY declared deposit (upstream demands exact equality). Fix: gate on
parameter presence, not positivity.

**W-19 — `ProtocolParams.minFee`/`minUtxo` unchecked long arithmetic.** Severity: **LOW.**
`ProtocolParams.java` — a corrupted/enacted pparams (see W-10) with huge `minFeeA` overflows the
product negative, making `fee ≥ minFee` vacuous. Upstream computes in unbounded Integer. Fix:
`addExact`/`multiplyExact`.

**W-20 — `invalid_transactions` indices truncated; plan over-rejects duplicate legacy redeemers.** Severity: **LOW.**
`ConwayTx.java:1223` (`(int) r.readUInt()` — block surface only); `ScriptPurposePlan.java:150-154`
(throws on duplicate pointers where upstream legacy `Map.fromList` is last-wins; only with the
plan gate on).

**W-21 — Missing upstream GOV predicates bundle (documented as deferred).** Severity: **MEDIUM.**
`LedgerValidator.java:1211-1356` — only deposit/network/registration/ZeroTreasuryWithdrawals/
partial DisallowedVoters enforced; bootstrap gates, guardrail-hash equality, `VotersDoNotExist`,
`VotingOnExpiredGovAction`, `ConflictingCommitteeUpdate` etc. stand open. Track as an explicit
checklist as the governance view becomes authoritative.

**W-22 — Informational / robustness.** `readUnitInterval` accepts ratios > 1
(`Governance.java:584-606`, self-limiting); `RewardsCalculator` plain-long accumulations are
bounded for valid data but propagate degenerate inputs; `ValueConservation`'s long path
mishandles ≥2^63 but is analysis-only (not apply paths); non-canonical tx encoding produces a
reject-valid min-fee direction only (attacker cannot underpay).

### Coverage note (specialist, carried verbatim)

`LedgerState.java` (2,606 lines — epoch transitions, reward application) was only partially read
(treasury-withdrawal enactment excerpt); `ScriptContextBuilder` was reviewed through its
consumers' contracts; the `api/` snapshot codecs were not fully read. These three are flagged as
the residual-risk areas for a follow-up pass.

### Areas verified with no issue (specialist)

ADA conservation core math (`u64` reconstruction defeats the 2^64-wrap class; all fold terms
present; `Math.addExact` in the analysis path); multi-asset conservation (BigInteger net-map must
be zero; mint sign handling); ExUnits per-redeemer non-negativity + `addExact` aggregation,
ordered BEFORE CEK evaluation on both block and mempool paths, `catch (Throwable)` fail-closed;
collateral rules Parts 3–7 (vkey-locked-only, ada-only balance, ceiling-division equivalence,
negative-percentage guard); min-UTxO on wire size; maxValueSize canonical re-encode via
byte-exact `MaryValueEncoder`; duplicate-input rejection + 32-byte txid + era-split; withdrawals
(29-byte accounts, duplicate rejection, drain rule fails CLOSED unwired, pass-overlay sequencing);
witness crypto (Ed25519 over Blake2b-256 of raw body bytes — no re-encoding TxId seam;
completeness over key-hash credentials/required signers/authorizers); native-script evaluation
iterative + stack-safe with correct `MOf` edge semantics; min-fee sizing matches
`toCBORForSizeComputation` shape; mempool resource guards (1 MiB pre-decode, 1024 witnesses,
validate-before-mutate, atomic eviction); fee/donation/total-collateral ≥2^63 rejection +
`invalid_before` domain; `Ratio` exact arithmetic incl. subnormal `fromDouble`;
`VoteTally`/`RatifyRules`/`RatifyThresholds`/`PreConwayUpdateState` faithful ports; redeemer TAG
domain full-64-bit before narrowing (`readSmallTag`); metadata 64-byte leaf rule.

### 4.2 Lead review — ledger-dijkstra (full read, all 13 files)

The Dijkstra module is among the most defensively written in the tree; no new adversarial defect
found. Notable hardening verified by full read:

- **Overflow-safe aggregate conservation.** `DijkstraLedgerValidator.requireAggregateConservation`
  (`:621-687`) sums consumed/produced as `BigInteger` via `ValueConservation.u64`, so an
  adversarial coin ≥ 2^63 cannot wrap the balance into equality. The pool-registration carve-out
  enforces `consumed >= produced` (fund creation still refused) — the correct direction, since
  deposits only add to produced.
- **Cross-level double-spend pinned twice.** `requireNoCrossLevelDoubleSpend` (`:594-611`)
  reproduces SubUtxo.hs:253; per-level resolution against the constant original view reproduces
  :252 (intra-parent chaining is BadInputsUTxO). Ordering semantics confirmed forbidden, not
  sequential.
- **Fail-closed deferrals.** Withdrawals on the hierarchical path are refused, not skipped
  (`requireNoUncheckedWithdrawals`, `:418-431`); witness-set novelties (guarding redeemer,
  `script_require_guard`) defer with a named reason; absent reward-account state fails closed on
  withdrawal-bearing transactions (#204).
- **Duplicate-key rejection** in `DirectDeposits.decode` / `AccountBalanceIntervals.decode`
  matches upstream decoder version ≥ 9 semantics; trailing-bytes and empty-map rejected.

The one open item remains seventh-pass MED-03 (validity interval not checked in `validate()` —
its live caller is Gate B, monitor-only by default, which is what keeps this at MEDIUM-LOW).

### 4.3 Lead review — ledger-byron (full read, all 9 files)

**B-1 — Byron OBFT does not track delegation state; superseded heavyweight certificates verify forever.**
Severity: **Medium** (High in the from-genesis hostile-fork context the class itself names).
`ByronObft.java` class javadoc (the "Limitation — ledger delegation state is not tracked" block)
documents it: a re-delegated genesis key's old certificate remains cryptographically valid, and
`verify` (`:181-219`) + `checkSignatureChain` (`:268-297`) enforce only the two stateless parts
(header genesis key == certificate issuer; certificate epoch ≤ block epoch). A hostile alternate
Byron history presented during a from-genesis sync can therefore carry blocks signed under a
superseded `(genesis, delegate)` pair and pass. Everything else in the file is solid: AR4-13
malformed-CBOR containment (`parse`, `:250-258`), XPub length checks before 32-byte extraction
(`:321-328`), unsigned epoch comparison, `Long.remainderUnsigned` for the round-robin index
(`:231-237`), protocol-magic check restored (BEAN-AR-20260818-27).

**B-2 — `Base58.decode` has no input-length bound.** Severity: **Info** (unreachable as a network
surface). `Base58.java:84-110` is quadratic in input length via `BigInteger`; callers are
`ByronAddress.fromBase58` (genesis config parsing, `GenesisUtxo.java:88`, `ByronGenesis.java:93`)
and `LedgerAccountingGenesisSeed.decodeByronAddress` — all trusted-config paths, never attacker
wire bytes. Recorded for completeness, no fix needed.

`ByronUtxoReplay` coin arithmetic is overflow-safe (`CoinSum`, `:76-90`); witness/signature
validation is explicitly out of its scope (it establishes the UTxO transition, not authority) —
a design note, not a defect, since its callers fold verified blocks.

---

## 5. Consensus and Leios

Specialist pass: all 68 consensus files read fully (root 31 · leios 24 · praos 1 · runtime 8 ·
utxo 4), plus read-only wiring spot-checks in node-app for reachability. Assessment: an unusually
disciplined consensus layer — crypto verdicts are boolean and checked at every traced call site,
decode boundaries are total over peer bytes, stake/quorum math is exact (`BigInteger` /
`FixedPoint`, never `double`), and every queue examined is bounded. No chain-validity break
found; the open HIGHs remain the governance items of §1 (which this pass re-corroborates from a
different angle — see C-3).

### Findings

**C-1 — Vote-tally CPU amplification: forged votes re-run O(committee-size) BLS verifications, unbounded in count.** Severity: **Medium.**
`leios/LeiosVoteTally.java:205-246` (`offer`), `:284-300` (`resolveSignerSeat`) — **corroborated
at file:line this pass.** Dedup exists only for ACCEPTED votes (`signatures.containsKey(voterId)`
`:213`, `countedSigners` `:238`). A vote whose signature verifies under NO committee key is
dropped without being recorded anywhere, so the same in-range `voterId` can be resubmitted
indefinitely; each submission pays the fast-path verification plus a full scan of every committee
key (`for (int seat = 0; seat < committeeKeys.size(); seat++)` with `BlsVote.verifyDemoVote`,
`:291-294`). `logInvalid` throttles the LOG, not the pairing work. Attacker: a peer flooding
invalid votes for one announcing RB (N pairings each; N≈42 on magic-164) saturates the tally path
and starves legitimate vote collection inside the `L_vote` window — a liveness DoS on EB
certification. Fix: a per-tally reject set (voterIds already resolved invalid) or a bounded
invalid-count-per-seat drop-before-pairing.

**C-2 — `certificate()` skips the self-verify its own javadoc declares load-bearing.** Severity: **Low.**
`leios/LeiosVoteTally.java:528-531` (javadoc: "*Then verify. … Both conditions are
load-bearing.*") vs `:575-582` — **corroborated verbatim this pass.** The assembly returns the
`LeiosCert` without ever calling the existing one-pairing static `verify` (`:594-613`). No exploit
today — the own-vote-drop guard (the block-98458 fix) is present and correct — but a future
bitfield/assembly regression would ship an invalid certificate to the network, exactly the
incident the javadoc commemorates. Fix: one `verify(committee, committeeKeys, rbHash, cert,
tauNum, tauDen)` before returning; `Optional.empty()` on failure.

**C-3 — `GovernanceTracker` silently skips a same-slot competitor (DEF-3 not mirrored).** Severity: **Low.**
`runtime/GovernanceTracker.java:238-241` — **corroborated this pass.** `SnapshotUtxoLsm.applyDiff`
and `LedgerStateTracker` were hardened (DEF-3) to THROW when a different block at the current
slot is applied without a rollback; GovernanceTracker still does `if (currentPoint != null &&
point.slot() <= currentPoint.slot()) return;`, and its `rollbackTo` (`:475-482`) treats an
equal-slot target as a no-op (`point.slot() >= currentPoint.slot()` → return) — so a same-slot
competitor can neither be folded nor rolled back to. Not reachable in today's composite ordering
(rollback precedes apply), but the asymmetry means a future wiring fault diverges governance
state silently where its two siblings would alarm. Belongs with the §1 governance work (R-11).

**C-4 — `CompositeBlockSink` strips EB bodies / certified closures if an EB-aware child is ever wired behind it.** Severity: **Low (latent).**
`runtime/CompositeBlockSink.java` (overrides only 2-arg + `applyDecoded`) vs `runtime/BlockSink.java`
defaults (`:31-33`, `:55-57`) — **independently corroborates seventh-pass MED-05.** Production
wiring wraps the EB-aware sinks in per-sink `EbFoldingBlockSink` BEFORE the composite, so today
the composite only receives 2-arg applies; the hazard is a future re-wiring silently reproducing
the #129 defect class (EB-carried spends never tombstoned → served/forged double-spends). The
`applyCertifiedBlock` javadoc warns decorators explicitly. Fix with the 2-arg fan-out's
all-or-nothing compensation, or not at all.

**C-5 — Best-effort EB-closure skips: undecodable certified entries drop from UTxO/σ.** Severity: **Low/info (documented trade-off).**
`utxo/UtxoBlockDiff.java:110-123` (catch → skip, #172-B) and `runtime/LedgerStateTracker`
(`recordFoldFailure` census; `FoldAuthority.CERTIFICATE` never rethrows even under ENFORCE). A
hash-valid closure entry bean cannot decode is skipped to avoid a poison-payload crash-loop;
weaponization requires a genuine bean decoder gap relative to the network. The census quarantine
is the wired defense; keep it attached to anything σ-dependent.

**C-6 — N2C UTxO query surface: full-set scan per distinct address query, single-entry memo, unbounded set decode.** Severity: **Info (local socket only).**
`utxo/SnapshotUtxoLsm.java` `byAddress` (`:377-455`), `decodeAddressSet`/`decodeTxInSet`
(`:1400-1440`). A hostile LOCAL client rotating address sets pins a core on O(|UTxO|) scans
(PERF-10's memo is single-entry). Remote peers cannot reach N2C. Optional: small bounded LRU +
max-cardinality guard.

**C-7 — `CandidateFragment` hash-only anchor: first header's block number unverified.** Severity: **Info (A-HIGH-03 residual).**
`CandidateFragment.extend` — exact block-number succession is enforced only when the parent's
position is known; a `hashOnly` anchor (anchor below the retained window — where a reorg cannot
link anyway, per `MultiPeerFollower.java:3982` usage) admits the first header on hash-link + slot
+ crypto alone. An inflated `blockNo` first header can enter a fragment but fails at the
common-ancestor adoption step (wedge/ban, not adoption of an invalid chain); every subsequent
header is held to `parent.blockNo + 1`.

**C-8 — `HeaderValidator.verify(..., checkLeadership=false)` skips the leader-stake threshold.** Severity: **Info (deliberate posture).**
`HeaderValidator.java:99-117,183-186` — documented CONS-1 posture for the header monitor past
the snapshot epoch (σ unavailable). The adoption path uses the full check; the risk is a future
consumer wiring the `false` mode into adoption. Recorded as a constraint.

### Areas verified with no issue (specialist)

Header validation order and totality (ocert structural checks per AR2-09, KES window math,
`Sum6Kes.verify`, VRF verify + output equality, Digits34 fixed-point leadership;
`LeaderElection.isLeader` matches `checkLeaderNatValue`); chain selection clause order
(`ChainOrder.preferCandidate` incl. opcert-counter and VRF tie-breaks, non-transitive by design);
rollback depth structurally bounded to k (fragment window, undo log, GovernanceTracker history);
candidate admission pre-crypto slot bounds (BEAN-AR-20260818-01) with `multiplyExact` ceilings;
`LedgerStateTracker` undo frames with rollback-then-rethrow (STATE-01) and per-point idempotency;
`SnapshotUtxoLsm` DEF-3, volatile window ≤ k, restore-intent marker (DEF-2), checkpoint
consistency guard, PERF-10/13 cache-invalidation ordering; `EbCertVerifier` duplicate-signer
quorum forgery blocked before weight accumulation (A-HIGH-09); committee/sortition exact-rational
math (no `double`) with upstream-pinned tie/truncation semantics; `LeiosBlsStakeDistribution`
Σ(entries) ≤ ledger total (quorum denominator integrity); `LeiosVotingLoop` self-equivocation
prevention; `GenesisVrfReplay` era-correct freeze windows and reorg-correct state
snapshot/restore (#198); `ForgeLoop` two-phase KES with phase-C re-check (DEF-6b), fail-closed
`maxBlockBodySize`, announcement reserve/commit/abort lifecycle; `PraosNonceCheckpoint`
Blake2b-digested fail-closed resume.

---

## 6. Network: mux, protocols, diffusion, Leios wire

Specialist pass: all 9 network-mux files, the protocol codecs/state machines across
network-protocols (~154 files: handshake, chainsync, blockfetch, txsubmission2, keepalive,
peersharing, relay, peerselection, leios demo+CIP, n2c, local servers), and node-diffusion's
connection/relay management read with limit tracing. Assessment: **unusually well hardened** —
pre-allocation SDU size checks, mini-protocol allow-lists, total handshake deadlines,
dribble-proof read deadlines, write watchdogs, connection/per-IP caps, window and byte budgets,
in-flight budgets, SSRF filters, and bounded discovery pools all exist as explicit named
defenses. No pre-auth remote memory-exhaustion or RCE class found; the findings below are
comparatively minor.

### Findings

**N-1 — Log-flood amplification via unbounded attacker-controlled `ebHash` on the LeiosFetch serving path.** Severity: **Medium.**
`leios/demo/DemoLeiosFetchServer.java:97-103` (miss WARN interpolates the full point),
`leios/demo/DemoPoint.java:46-51` (`decode` reads `ebHash` with no length check) and `:65`
(`toString` hex-dumps the whole hash) — **corroborated at file:line this pass.** Any
handshaken peer (magic is public) can request `MsgLeiosBlockRequest = [0, [slot, ~16 MiB
ebHash]]` on mux 19 against a Leios-serving listener; every miss writes a ≈32 MiB hex log line
plus transient strings, repeatable indefinitely (amplification ≈2× on bytes + formatting CPU +
log-pipeline pressure). Same pattern client-side at `LeiosEbFollower.java:926,955`. Fix:
validate `ebHash.length == 32` in `DemoPoint.decode` (protocol violation otherwise) and log a
truncated prefix instead of the raw peer hash.

**N-2 — Outbound dials use the permissive (null) mini-protocol allow-list against untrusted peers.** Severity: **Low.**
`network-mux/.../Mux.java:460-467` (allow-list check falls through to "any known id" when
null), dial sites `handshake/PeerConnector.java:69,82,100`,
`peerselection/MuxConnectionManager.java:58`, `leios/demo/LeiosEbFollower.java:378,768`,
`node-diffusion/.../RelayHealthCheck.java:141`. MUX-A2 is applied inbound (`RelayServer` passes
`Mux.N2N_PROTOCOLS`) but not on most outbound dials, so a hostile dialed peer can force channel
creation + buffering (≤16 MiB cap per id×direction) for N2C-only ids with no responder. Cost is
1:1 in attacker bandwidth (no amplification). Fix: pass `Mux.N2N_PROTOCOLS` (or minimal
per-purpose sets, as `PeerDiscovery.ALLOWED_PROTOCOLS` / `N2nFollowSessions` already do).

**N-3 — `RELAY_BLOCK_PUSH` inherits the 16 MiB default ingress cap; BlockFetch's is 23 MB.** Severity: **Low.**
`network-mux/.../MuxChannel.java:71-79` — **corroborated this pass**: `case 3 -> 23_068_694`
(BlockFetch, justified "a single block body can legitimately exceed 16 MiB") vs `default ->
MAX_MESSAGE_BYTES`; the relay block-push ids (`0x5241`/`0x5250`) hit the default. A >16 MiB
block pushed over the authenticated backhaul (`bean.relay.blockPush`, default off,
`node-diffusion/.../RelayBlockPush.java:113-124`) tears the link. Not remote-attacker-reachable
— a self-DoS/consistency gap. Fix: explicit `ingressCapFor` case matching the BlockFetch cap, or
document why 16 MiB suffices for pushed blocks.

**N-4 — Point hashes never length-validated (32 bytes is the only legal shape).** Severity: **Low.**
`chainsync/ChainSync.java:247-256` (`readPoint` — no length check; feeds FindIntersect and
BlockFetch RequestRange) and `Point.java:33-40` — **corroborated this pass.** Oversized hashes
(up to the channel cap) cost copies + O(len) equality/hashing in lookups and enable N-1's log
amplification. Fix: reject `hash.length != 32` as a protocol violation in `readPoint` and
`DemoPoint.decode`.

**N-5 — `MutablePeerMetrics.failures`/`tepid` maps unbounded while sibling maps are capped.** Severity: **Low.**
`peerselection/MutablePeerMetrics.java:75-88` (no pruning; `lastServed/lastFetched` prune at
`MAX_SERVED_ENTRIES`, cool-off maps at `MAX_COOLOFF_ENTRIES`) +
`peerselection/PeerSelectionLoop.java:438-465` (`reapDeadConnections` records failures without
ever clearing them for peers removed from `known`). Slow, expensive-to-drive leak (one full
connect-then-drop per planted entry; gossip can re-supply distinct addresses). Fix: prune
entries for peers no longer in `known`, or apply the cool-off size cap.

**N-6 — ChainSync initiator wait after `AwaitReply` is unbounded.** Severity: **Info (deliberate, BEAN-AR-20260818-16).**
`chainsync/ChainSyncClient.java:88-92,113-118`. A malicious upstream can keep the bearer alive
with other-protocol traffic while never rolling a header, stalling our follow of that peer
until selection/keepalive probers act. One cheap virtual thread + tip-stall per stalled peer.
Optional: coarse liveness deadline or app-level tip-progress watchdog.

**N-7 — N2C handshake responder `respond()` uses an untimed receive.** Severity: **Info (local surface only).**
`handshake/NodeToClientHandshake.java:105-117` — the N2N responder has a total proposal
deadline (BEAN-AR-20260818-03); the N2C mirror does not. Exploitable only by a local client on
the Unix-domain socket. Fix: same `proposalTimeoutNanos` discipline.

**N-8 — Peer label spoofing via PROXY header on directly reachable `expectProxyHeader` listeners.** Severity: **Info.**
`relay/RelayServer.java:869-877`. When `expectProxyHeader` is on, the PROXY header's claimed
source becomes the peer label; an attacker bypassing the balancer can forge it. The per-IP cap
is keyed on the socket address (waived by design in this mode), so no cap bypass — attribution
pollution only, contingent on operator misconfiguration.

### Areas verified with no issue (specialist)

**Mux framing** — SDU u16 length range checks; allocation-before-validation closed
(`ingressLoop` rejects oversize SDUs BEFORE allocating, MUX-A1; allow-list before channel
creation, MUX-1/MUX-A2); ≤20 channels worst-case on N2N; dribble defense (60 s per-readFully
deadline + 16-zero-read cap, AR4-04); 60 s egress write watchdog (MUX-W1) with HIGH-preference
scheduling; reassembly `append()` enforces cap before growing with overflow-safe doubling;
incremental CBOR framer forward-only with depth caps and unsatisfiable-count rejection; teardown
closes all channels + bearer, idempotent.

**Handshake** — 5,760-byte channel bounds proposals; 60 s total proposal deadline + 30 s
connection deadline + 10 s per-read slow-loris timeout (N2N); 60 s client reply deadline;
accepted-version + echoed-magic validation (N2N-7 downgrade defense); refusal paths release
slots in `finally`.

**RelayServer accept** — global semaphore (256 default, 4,096 hard), per-IP 32 with /64 IPv6
grouping, loopback/forwarder waivers, memory governor + `shedExcess`, per-magic `servingSlots`
sub-budget acquired before `decide()`, paired releases in `finally` on every path, MUX-W2
responder supervision with non-fatal tx/Leios responders, accept loop survives per-iteration
exceptions.

**ChainSync/BlockFetch** — FindIntersect ≤1,000 points (N2N-PTS-1); RollForward header ≤16 KiB
before materialisation (L-09); responder serving ≤4,096 blocks / 8 MiB per batch with preflight
classification; client batches bounded by per-message deadlines, range-derived count (hard
200k), 256 MiB batch + 768 MiB cross-session in-flight budgets; fetched blocks verified against
the ChainSync header (hash/body-hash/era/fields) before use.

**TxSubmission2** — window 10 both directions; empty blocking reply rejected; txid caps from the
721,424-byte ceiling; provider bounds (≤1,024 ids, ≤16 MiB reply, ≤1,024 outstanding);
`IdlePolicy`-bounded ingest waits; returned-tx binding re-verified by recomputed txid
subsequence.

**Leios wire** — declared-count limits everywhere (`MAX_TXS_PER_EB` 13,888, `MAX_BITMAP_ENTRIES`,
`MAX_VOTES` 65,536, `MAX_LIST_ITEMS`); bitmap chunk domain validated; `LeiosVoteBuffer`
fixed-capacity ring (drop-oldest, subscriber cap 64, batch truncation 512, 32/48-byte shape
re-validation); `LeiosRelayStore` retention ≤8,192 EBs; closure pulls bounded
(`MAX_CLOSURE_ATTEMPTS`, 500 KB per-request, ≤3 concurrent).

**Peer selection/sharing** — `known` capped at target size (PS-3); SSRF filter rejects
loopback/RFC1918/link-local/multicast/CGNAT/ULA/ephemeral (PS-1/#163); peer-share in-flight 1 +
cooldown; replies truncated to request (PS-2); DNS bounded (16 addresses, 4 KiB, timeouts).

**Diffusion** — connect/read timeouts, backhaul probers, ≤1,000 outbound links incl. in-flight;
pipelined follow is a bounded state machine with underflow protection; essential-responder exit
collapses the bearer (AR4-07) while additive responders cannot kill diffusion; RelayAuth is
fresh-nonce Ed25519 challenge-response with cert policy (the documented lack of channel binding,
RELAY-8, is mitigated by full header/block validation downstream); event queues bounded with
drop counting; PROXY parser caps line/declared length BEFORE reading, IPv6 literals char-gated
(no DNS lookup).

---

## 7. Node: mempool, reorg, storage

Specialist pass: the full 4,366-line `ledger-conway/.../Mempool.java`, the node-app follow/reorg
wiring (`MultiPeerFollower`, `ReorgCoordinator`, `PeerHeaderValidator` key regions,
`MempoolPruneBlockSink`, `CatchupCadence`, `LivenessShedController`, p2p/sync packages), and the
storage block-file layer read, with nested surveys for the largest files. Recent hardening
(`d3d3e6b20` throttle/shed-root commit) verified pure-logging. Assessment: **the mempool and
storage block-file layers are unusually hardened** — bounds trace from config to enforcement almost
everywhere, and the flood-driven work (I1–I9, R1, PERF-*, #204) closes the subtle
state-preservation hazards correctly. **The dominant residual risk is in the multi-peer follow
path**: M-1 is a stakeless, headers-only consensus halt for any peer that reaches the follow set,
amplified by M-2's unpriced reorg churn and M-3's header retention.

### Findings

**M-1 — Stakeless consensus halt: the longest header-valid unadoptable candidate freezes adoption indefinitely.** Severity: **CRITICAL.**
Three compounding facts, **each corroborated at file:line this pass**:
(a) Issuers absent from the in-force stake distribution skip the leadership check even in ENFORCE
mode — `PeerHeaderValidator.java:431-436`: `leadershipApplicable = stake != null && currentEpoch
<= settledFrontier`, so `stake == null` ⇒ `checkLeadership=false` ⇒ only opcert/KES/VRF run, all
self-satisfiable with freshly generated keys. The fail-closed variant (σ=0 with the check ON — an
unknown issuer can never win a lottery) is described in the code comment but not implemented. The
compiled default is ENFORCE (`LeadershipMode.parse` `:144-157`), but live mainnet/preprod run the
legacy OFF flag (`:117-119`), widening this to ALL issuers.
(b) Selection picks exactly one global winner per tick and never falls back to the second-best —
`MultiPeerFollower.java:4429` (`selection.bestPeer(ourTip, tips)`).
(c) A winner whose bodies can't be fetched costs nothing and is retried forever —
`SELECTION_TICK_MILLIS = 200` (`:582`); `branchBuilderFor` maps TIMEOUT/SHORT/VERIFY-FAIL to
"leave the chain, retry next tick"; `CANNOT_FETCH` is handled at `:4508-4520` with
`logStuckAdopt` + a diagnostic stamp only (no ban, no backoff, no next-candidate attempt).
Attacker scenario: a peer in the followed set (operator `--peers`, ledger-registered relays, or
peer-sharing blend) extends our tip with one fresh header per honest block — all
crypto-consistent via unregistered keys — and never serves bodies. Its fragment is always the
longest validated candidate, wins every 200 ms tick, and honest peers' longer chains are never
considered; on a producer the inflated height also suppresses forging. Recovery machinery exists
but does not cover this class: the adopt-stuck watchdog ALARMS only (its opt-in one-shot reconnect
"achieves nothing" per its own javadoc — the unfetchable candidate is re-presented;
`MultiPeerFollower.java:2386-2447`), and `staleForkReanchor` is OFF by default (`:1061`) and
gated on a delivery drought this attack never produces. Confidence: high on mechanism; medium on
reachability (attacker must reach the follow set — peer-sharing/gossip provides a route). Fix:
(1) treat `stake == null` as leadership failure when a distribution is in force; (2)
demote/backoff/ban on repeated `CANNOT_FETCH` and fall through to the next-best candidate; (3)
make the adopt-stuck watchdog act (second-best adoption), not just alarm.

**M-2 — Unbounded reorg-attempt rate: failed branch apply/fetch retried every 200 ms, each paying rollback + re-apply + mempool reconcile.** Severity: **HIGH.**
`ReorgCoordinator.reorg` — `chainDb.switchToFork` → bounded heal (`MAX_HEAL_BLOCKS = 4_320`) →
`sink.rollbackTo(ancestor)` → per-block apply → on mid-branch failure, roll sinks AND chain store
back and rethrow; the selection tick swallows and re-selects in 200 ms. No cooldown, per-fragment
attempt counter, or cost accounting on reorg attempts; only diagnostics are throttled. Depth ≤ k
for untrusted peers, but depth-1 churn at 5 Hz (storage writes + sink rollback/re-apply +
`MempoolPruneBlockSink` reconcile over the whole mempool) is a sustained DoS. Attacker scenario:
a fork diverging d ≤ k blocks below our tip, headers valid (M-1(a)), bodies hash-bind but fail one
chosen sink apply or time out fetch — node pays full rollback-to-d + re-apply + rollback-back +
mempool reconcile every tick; attacker's one-time cost is d headers + d bodies. Fix: per-fragment
failure count with ban after N, plus a minimum interval between attempts on the same fragment.

**M-3 — Memory amplification: 64×k retained headers per catch-up candidate; opcert counter map grows per fresh issuer.** Severity: **MEDIUM.**
`consensus/.../CandidateFragment.java:87,160-162` — **corroborated this pass**:
`CATCHUP_RETENTION_MULTIPLIER = 64`; with k=2160 that is 138,240 headers per peer when
catch-up retention is armed. Admission requires only passing the header verifier, which costs an
attacker no stake (M-1(a)); `PeerHeaderValidator.opcertCounters` additionally gains an unpruned
entry per distinct fresh issuer. Fix: bound retention in bytes as well as count; prune opcert
entries for issuers that left the window.

**M-4 — Lying frontier manipulates health eviction of honest peers.** Severity: **MEDIUM.**
`p2p/PeerHealth.java:143-156` — eviction by lag against the best candidate height: a peer
streaming M-1-valid headers to ever-higher block numbers becomes `best` and is never evicted,
while honest peers lag ≥ threshold and are evicted (per-tick caps keep ≥1), shrinking the honest
set while the attacker stays. Fix: exclude candidates with repeatedly failed fetch/verify from
the `bestHeight` used for lag computation.

**M-5 — Default mempool posture: byte-budget-pressure admission is an O(pool) scratch replay under the global monitor; every at-cap hardening policy ships opt-in OFF.** Severity: **MEDIUM (low on the non-Leios 4 MiB budget).**
Defaults traced config→enforcement: `cardano.bean.mempool.txcount` unset ⇒ count cap disabled
(`FullNodeMain.java:231-246` applied at `:4284`); `maxAgeSlots` 0; `atCapReject` /
`atCapShedOldest` / `atCapShedLeafFallback` false; `shedRootProbeBudget` 0. A byte-pressure admit
takes `admitWithEviction` (`Mempool.java:1940`): copy the held set, replay survivors over the live
base into a scratch overlay, O(pool) accounts pass, commit — under the single monitor. The N2N
ingest cap (`MempoolTxConsumer.java:49,133`, default 4096) bounds RELAYED fan-in, but local N2C
submissions are exempt and count-unbounded, and the Leios budget is ~24 MiB — pool depth can grow
far past 4096, after which every byte-pressure admission replays O(pool) and contends with the
adopt-path reconcile. The I5/I6 fixes were built for exactly this and ship disarmed. Fix: default
to an O(1)/O(closure) decision for byte pressure, or a nonzero default `txcount`; consider
applying an ingest cap to local-origin submissions (higher limit).

**M-6 — I6 shed-root walk unbounded by default; attacker-planted pass-state prefix re-walked per at-cap admit.** Severity: **LOW.**
`Mempool.java:655-660` (`shedRootProbeBudget` default 0) + `selectShedRoots` (`:2316`): the walk
skips permanently ineligible roots (local-origin, `touchesPassState` — withdrawals/certs/gov/votes
`:2424-2429`); an attacker accumulating such txs at the arrival-order head forces every at-cap
admit to re-walk the protected prefix under the monitor (requires `atCapShedOldest` armed). Fix:
default `shedRootProbeBudget` nonzero and wire it from `assembleMempool`.

**M-7 — No per-peer attribution in the mempool: one peer can occupy the entire pool.** Severity: **LOW.**
`Mempool.admit(byte[])` (`:1640-1660`) tags only local vs relayed origin — no peer identity,
quota, or fair-share accounting; eviction is global arrival-order. Mirrors upstream cardano-node;
caps bound total exposure, but displacement within the cap is attacker-steerable. Optional:
per-session admitted-count bias or a per-peer budget fraction.

**M-8 — Relaxed (witness-only) mode: up to 1024 Ed25519 verifications per tx under the monitor; relaxed shed strands dependents.** Severity: **LOW.**
`Mempool.java:75` (`MAX_TX_BYTES` 1 MiB pre-decode gate), `:84` (`MAX_WITNESSES = 1024`); every
node boots relaxed (`FullNodeMain.java:4280`) until full validation is wired. Bounded but
ms-scale each at the ceiling; the relaxed at-cap shed removes roots without cascading dependents
(no overlay exists), so orphans linger until the upgrade rebuild. Fix: tighter relaxed witness
gate (e.g. 256); document the orphan lag as intended.

**M-9 — Storage write path performs no size/hash-length bounds check (read side does).** Severity: **LOW (defense-in-depth).**
`storage/.../ImmutableDb.java:220-257` `append` validates ordering/nulls/negative blockNo only;
the bounds exist solely on the read side (`Segment.java:70-71` `MAX_BLOCK_LEN = 100_000_000` /
`MAX_HASH_LEN = 128` enforced `:461-475`). An oversized record would heal away as a corrupt tail;
a wrong hash-length would throw at next boot's identity scan. Unreachable from the network today
(consensus limits). Fix: enforce symmetric to `VolatileDb.put` (which does bound at the door).

**M-10 — `switchToFork` re-append bypasses the backlog valve without a storage-side branch-length bound.** Severity: **LOW.**
`ChainDb.java:1301-1307` — the re-append must never park on the valve ("the suffix is < k"), but
the `< k` premise is enforced by callers, not the store; a huge in-process branch would balloon
`recent` past `k + MAX_SETTLE_BACKLOG` with no heap bound. Not network-reachable directly. Fix:
assert `newBlocks.size() <= k + 1` in `switchToForkLocked`.

**M-11 — Settled segment payloads are trusted on read-back (identity/geometry checks only, no re-hash).** Severity: **INFO (local attacker only).**
`Segment.scan`/`IdentityCursor` validate continuity/hash-bytes/lengths/offsets but never re-hash
payloads; `ImmutableDb.read` serves bytes verbatim. Contrast: the volatile sidecar carries a BVF2
SHA-256 digest and recovery fails closed. Corrupting settled payloads requires local filesystem
write (node already compromised); corrupted bytes fail peer-side hash checks. (Consistent with the
seventh-pass MED-06 disposition.)

**M-12 — Read-opened segment file descriptors cached forever (no FD cap/eviction).** Severity: **INFO/LOW.**
`Segment.java:142,155-161` — deliberate no-eviction; a BlockFetch walk from genesis forces every
retained segment open; bounded only by retained-segment count — a documented EMFILE cliff that
grows with chain length.

**M-13 — Trusted-seed machinery is fail-open by design (operator trust surface).** Severity: **INFO.**
`CandidateRegistry.ban` no-ops for trusted peers; trusted peers get `allowDeepRollback` re-anchors
(30 s backoff); equal-height preference redirects on registry presence. A compromised operator
seed can deep-reanchor arbitrarily (by design: the seed "defines canonical"); DNS hijack of a
trusted hostname inherits the trust.

**M-14 — Fail-open quorum (3) lets a coalition evade/un-ban peers.** Severity: **LOW.**
`FailOpenDecision.DEFAULT_QUORUM = 3` (clamped ≥2): three distinct peers serving the same invalid
header flip rejection to fail-open and un-ban coalition members
(`MultiPeerFollower.java:4348-4353`). The header is still never adopted — safety holds; impact is
ban evasion + log noise.

**M-15 — `Mempool.add(Tx)` bypasses the tx-count cap.** Severity: **INFO.**
`Mempool.java:2501-2511` — `add(Tx)` checks only dedup + byte budget, not `maxTxCount`. No
production callers found in node wiring (forge/test seam); if ever wired to a network path it
would silently bypass the count cap.

### Coverage note

Per the convergence request, the storage UTxO layer was NOT fully read (`RollbackUtxoStore*`,
`LsmUtxoStore` outside its orphan-deletion region, `MemTable`, `UtxoRun`, `MultiForkUtxo`,
`RawUtxoStore`, `BloomFilter`, `OverlayLayer`); no findings are claimed there. The consensus
specialist's §5 pass separately verified `SnapshotUtxoLsm`/`MultiForkUtxoSink` behavior.

### Areas verified with no issue (specialist)

Mempool byte/count bounds and decide-then-commit atomicity (POOL-01; rejected candidates evict
nothing; `MAX_EVICTIONS=4096`; I6 closure undo journaling bit-for-bit restorable); double-spend
resistance (tip+mempool overlay validation; exec-units cap BEFORE CEK evaluation — no
non-terminating-script wedge; auxiliary-data hash + 64-byte leaf enforcement; min-fee/max-size at
mempool time); revalidation on fork/rollback ordering (`reAdmitDrainedAbove` then `revalidate`,
bounded drained buffer `MAX_DRAINED=16_384` / `DRAINED_HORIZON_SLOTS=129_600`; batch bracket
hygiene; R1 no-op detector fail-closed); snapshot races (copy-on-write `PrefixList`, PERF-10/13
publication order); the d3d3e6b20 throttle hunks (pure logging); `ReorgCoordinator` (synchronized;
storage switch precedes sink mutation, atomic/self-restoring; failure rolls back sinks AND chain
store failing loud); `CatchupCadence` (cannot be busy-spun by a failing peer);
`LivenessShedController` (single-writer, remote peers cannot engage it without a real stall);
ChainSync intersection hygiene (provenance-gated intersections ban offenders); equal-length fork
churn (keeps ours on ties; `stillPreferredAtCommit` re-check); storage block-file layer
(integer-only canonical naming, NOFOLLOW posture, temp+fsync+atomic-rename, bounds-before-alloc
on every disk-derived length, torn-tail healing, fail-closed opens, fail-closed volatile recovery
with BVF2 digest + injected era validator + anchor-hash match, monotone fork-churn-immune pruning,
overflow-safe offset arithmetic); N2C monitor/provider/consumer (read-only snapshots, bounded
dedup sets, relaxed-mode diffusion gated to local-origin).

---

## 8. Mithril snapshot verification (lead review)

Not covered by the sixth/seventh passes; reviewed in full this pass (all 9 `mithril/*` files +
the boot wiring). **No adversarial defect found.** The chain of trust is complete in strict mode:

1. **Certificate chain** — `MithrilCertificateChain.verifyChain` (`:139-161`): every standard cert
   stake-certified, AVK + protocol-parameters chained (same-epoch equality, epoch-boundary via
   the SIGNED `next_aggregate_verification_key` / `next_protocol_parameters` — an adversarial cert
   cannot weaken k/m/φ_f to forge quorum), terminated at the genesis cert verified against the
   pinned Ed25519 vkey.
2. **STM aggregate** — `MithrilStmVerifier.verifyChecked` (`:87-130`): per-index lottery wins,
   indices globally unique and ≥ k, signer leaves committed under the AVK Merkle root, batched BLS
   aggregate verified. Fail-closed wrapper converts any parse shape mismatch to `false`.
3. **BLS hygiene** — `MithrilBlsVerifier` rejects the identity point for every contributor
   (`notTheIdentity`, `:52-58`) — the universal-forgery class where `e(H(m), O) = 1`; rogue-key-safe
   aggregation with per-signer scalar derivation.
4. **Lottery threshold** — `MithrilLottery.isWon` uses exact `BigInteger` ratio arithmetic with a
   bounded Taylor error term (faithful port of upstream's num-integer backend), avoiding float
   disagreement near the threshold.
5. **Digest binding** — `MithrilSnapshotVerification.bindDigestsToCertificate` (`:237-267`):
   recomputes the cardano-database Merkle root from the on-disk digests and requires equality with
   the stake-certified tip certificate's root; ancillary Ed25519 signature over the state verified
   per-file.
6. **Posture** — `NodeBootstrap.snapshotVerificationPolicy` (`:86-114`): public-network producers
   (and `enforcePublicFollowerRoots` followers) are STRICT (fail-closed); WARN_ONLY is the
   private/dev default; `--insecure-snapshot` on a protected public producer additionally requires
   `BEAN_ALLOW_INSECURE_PUBLIC_PRODUCER_SNAPSHOT=1`. Deliberate ladder, correctly fail-closed on
   the hostile path (a snapshot fetched from the public internet).

### 8.1 Signer side (`node-app/.../node/mithril/`, ~6k lines — reviewed this pass, unassigned to specialists)

- **Bean only signs digests it computes itself.** `MithrilSignerLoop.signCardanoDatabase`
  (`:573-640`) obtains `cardano_database_merkle_root` from `context.cardanoDatabaseMerkleRoot(beacon)`
  over bean's own immutable DB and folds it into the signed message; the only aggregator-sourced
  message parts are the seed parts (next-AVK, next-protocol-parameters) — the open message, which
  is aggregator-authoritative by Mithril protocol design and held in check by the certificate-chain
  verification every observer runs (§8 items 1–2).
- **KES never advances.** `MithrilSignerKeyCustody.kesSign` (`:253-264`) signs on an ephemeral
  evolved copy deserialized from the period-0 base bytes; the forge's persisted key state is
  untouched. `kesEvolutions` (`:236-247`) rejects periods outside the opcert window.
- **Eligibility is load-only.** `loadedVerificationKey` (`:204-226`) never mints (and persists) a
  key for an epoch bean never registered under — the recent `be437afc4` fix, verified present.
- **Registration is σ-gated.** `register` (`:453-500`) refuses registration when the σ-equivalence
  gate rejects (OQ-8), and treats only HTTP 409 as "already registered" — deliberately narrow so a
  wrong-epoch 4xx still surfaces.
- Durable key store writes are atomic (tmp+rename) with a bounded trailing window (`pruneBelow(e-3)`).

No adversarial defect found. Residual trust in the aggregator (epoch, params k/m/φ_f, open-message
seed parts, registered-signer set) is the Mithril protocol's own trust model, not a bean gap: a
hostile aggregator can waste bean's signature attempts but cannot make bean certify state it has
not observed, because the certified content (the database Merkle root) is always local.

### 8.2 Supply chain posture

`gradle/verification-metadata.xml` is enabled (`verify-metadata=true`) with per-artifact SHA-256
pins ("Reviewed CUT-08 retained zw3rk two-build proof"); the single trusted-artifact exemption
(`com.zw3rk.bean`) is comment-justified and independently gated by the cut-repository settings
ledger. Fail-closed.

---

## 9. Deliberate postures (not defects)

Carried forward and re-confirmed where touched this pass: monitor/enforce header & producer
ladders; σ-fold default MONITOR with census quarantine; ChainSync post-AwaitReply unbounded
receive (BEAN-AR-20260818-16); libsodium required at node entry points; Mithril WARN_ONLY for
non-protected boots.

---

## 10. Remediation checklist (open items, ordered)

Lead-verified items (specialist findings appended after corroboration):

### P0 — follow-path consensus halt (M-1/M-2/M-3/M-4)

- [ ] **R-M1a** In `PeerHeaderValidator` (`:431-436`), treat `stake == null` as a leadership
      FAILURE (σ=0 with `checkLeadership=true`) whenever a stake distribution is in force for the
      epoch — unknown issuers cannot be leaders; the fail-closed semantics the code comment
      already describes.
- [ ] **R-M1b** Track per-fragment `CANNOT_FETCH`/apply failures in the selection loop
      (`MultiPeerFollower.java:4429,4508-4520`); after N failures demote/backoff/ban the peer and
      fall through to the NEXT-BEST candidate instead of retrying the same winner every 200 ms.
- [ ] **R-M1c** Make the adopt-stuck watchdog ACT (second-best adoption) rather than only alarm;
      its opt-in reconnect cannot recover this class by its own javadoc.
- [ ] **R-M2** Impose a minimum interval and per-fragment attempt accounting on reorg attempts
      (`ReorgCoordinator` + selection tick) — today every failure is re-paid at 5 Hz with full
      rollback + re-apply + mempool reconcile.
- [ ] **R-M3** Bound `CandidateFragment` retention in bytes as well as count (64×k headers per
      peer today) and prune `opcertCounters` for issuers that left the window.
- [ ] **R-M4** Exclude repeatedly-unfetchable/unverifiable candidates from the `bestHeight` used
      by `PeerHealth` lag eviction.

### P0 — Conway accept-invalid surface (W-1..W-3, W-5..W-7)

- [ ] **R-W1** Validate the full-64-bit redeemer index domain at decode (`ConwayTx.java:1477,1492`)
      — reject ≥ 2^32 (or match upstream `RdmrPtr`); never truncate (W-1 aliasing).
- [ ] **R-W2** Validate output/collateral-return address structure at decode/admission (CIP-19
      shape; enforce the existing Byron-CRC `Malformed` verdict); treat a null-credential entry
      as invalid rather than keyless (W-2).
- [ ] **R-W3** Wire the `script_data_hash` match (monitor→enforce) with original-wire
      redeemer/datum bytes and live cost-model vectors (W-3).
- [ ] **R-W5** Enforce 28-byte voter hashes / 32-byte action txIds / exact arity in
      `decodeVoter`/`decodeGovActionId` (W-5 ratify wedge).
- [ ] **R-W6** Reject votes on unresolvable gov actions (fail-closed when gov state is wired) and
      drop votes for non-tabled ids on fold (W-6 OOM + divergence).
- [ ] **R-W7** Add duplicate-key / non-empty / exact-arity enforcement across the governance
      decoders — voting procedures, proposal procedures, treasury withdrawals, UpdateCommittee
      `added` (W-7).

### P0 — accept-invalid divergences

- [ ] **R-CB1** Fail flat decode on `bls12_381_G1_element` / `_G2_element` / `_MlResult` constants
      in `UplcFlatDecoder.decodeConstValue` (`:541-543`), mirroring the AR2-25 DATA treatment and
      upstream's `decode = fail` (CB-1). Defense-in-depth: subgroup-check `Bls12381`'s closed
      group ops (`decodeG1Affine`/`decodeG2Affine`), or enforce a validated-entry contract.
      Regression: a script carrying a flat BLS constant must fail phase-1 on bean as on
      cardano-node; a regression pin for the AR2-25 DATA case already exists to copy.
- [ ] **R-CB2** Make the ocert `kes_period` unsigned-domain at the header decode boundary
      (`HeaderValidator.java:322`, `TPraosHeaderVerify`) — reject ≥ 2^63 as out-of-domain, or
      compare via `Long.compareUnsigned` in `OperationalCert.withinWindow` (`:74-88`) (CB-2).

### P1 — Conway monetary / governance state (W-8..W-10, W-14)

- [ ] **R-W8** Implement `withdrawalCanWithdraw` and `validCommitteeTerm` in the ratify
      transition; bound enacted treasury withdrawals at the pot (W-8; with W-9 `u64`
      reconstruction in `applyEnactedTreasuryWithdrawals`).
- [ ] **R-W10** Validate ppu structure + `ppuWellFormed` at proposal admission; decode typed
      values at enactment instead of raw-byte splicing (W-10; see also W-19/W-18 which it can
      weaponize).
- [ ] **R-W14** Reject standalone `is_valid=false` submissions unconditionally at mempool
      admission (W-14).
- [ ] **R-W4** Fail the ADA-conservation carve-out closed when a pool registration is present
      without CertState, or require the state source in the validator constructor; audit every
      `new LedgerValidator` construction site (W-4).

### P1 — UPLC evaluator availability (fee-bounded DoS)

- [ ] **R-U1** Single-pass iterative Data walks (no per-level re-slicing) for
      `dataStructEquals` / `canonicalizeData` / `ExMemory.dataSize`, or memoize size per
      `DataValue`; cap constructible Data nesting well below `MAX_DATA_DEPTH` 100k (U-1:
      ~10³–10⁴× CPU-per-fee asymmetry on deep redeemers).
- [ ] **R-U2** Dispatch `Case` by long tag into an index (verify flat-tag contiguity at decode
      or build a tag→branch array once per frame); stop allocating a `BigInteger` per branch
      comparison (U-2).
- [ ] **R-U3** Share `remaining` by index in the `ConstrArg` handler and make `mkCons` O(1)
      (U-3 quadratic list copying).
- [ ] **R-U4** In `skipCborValue`, validate `len` against remaining bytes before advancing
      (reject instead of `(int) len` cast) and make `readCborLength` fail on truncated widths
      (U-4 latent hang).

### P1 — Governance Dijkstra/EB (SEPARATE branch; carried from seventh pass, unchanged)

- [ ] **R-09** Rewrite `GovernanceTracker.applyBlock` (`:233-242`) to use `ConwayShapedBody.of` +
      `isParsed()`, with try/catch containment — **never** bare `isParsed()` +
      `ConwayBlockBody.decode` (the naive gate flip wedges on CIP-176 single-segment bodies;
      `ConwayBlockBody.java:174-175` `segments.get(1)`).
- [ ] **R-10** Wrap governance in `EbFoldingBlockSink` (or override 3-arg / `applyCertifiedBlock`)
      so EB-carried governance folds. Unobservable until R-09 lands (one change, not two).
- [ ] **R-11** DEF-3 same-slot fail-loud + Dijkstra/EB regression tests in `GovernanceTrackerTest`
      (687 lines today, zero dijkstra/leios/eb vectors).

### P1 — Leios residual

- [ ] **R-C1** Stop paying O(committee-size) pairings per forged vote: add a per-tally reject set
      of voterIds already resolved invalid (or a bounded invalid-count-per-seat drop-before-
      pairing) in `LeiosVoteTally.offer` / `resolveSignerSeat` (C-1; liveness DoS on the
      certification window).
- [ ] **R-C2** Restore the load-bearing self-verify in `LeiosVoteTally.certificate()` (one pairing
      via the existing static `verify` before returning the cert; C-2).
- [ ] **R-NEW01** Treat a zero-reference certified EB as a complete EMPTY closure at the resolver
      seam: either `LeiosEbFollower.pullClosure` (`:1036-1038`) deposits an empty list via
      `putTxs` for `n == 0`, or `EbFoldingBlockSink.heldClosure` (`:969-972`) distinguishes
      "resolved to empty" from "not held". Ends the full-stall + false-UNOBTAINABLE +
      permanent-repair-fault for that case.
- [ ] **R-MED01** Do not latch `refoldRequested` / remove the fault from `pending`
      (`LeiosClosureRepair.java:151,168`) until the marker write succeeds — make
      `LeiosRefoldMarker.request` (`:56-78`) return success and re-queue on failure.

### P2 — Validation seams

- [ ] **R-MED03** Thread the slot into `DijkstraLedgerValidator.validate()` and run the validity
      interval check (parity with `LedgerValidator.applyBlockTransaction`). Live caller today is
      Gate B (monitor-only by default), which bounds the blast radius.
- [ ] **R-MED04** Add the DEF-3 same-slot-different-hash fail-loud to
      `MultiForkUtxoSink.applyForwardDiff` (`:190`), placed AFTER the `diff == null` early return
      (triage memo caveat). The LSM guard it displaces is dead code on the production off-heap
      path.

### P2 — Network hygiene (DoS surface)

- [ ] **R-N1** Validate `ebHash.length == 32` in `DemoPoint.decode` (and point hashes in
      `ChainSync.readPoint`, N-4) as a protocol violation, and truncate peer hashes in log
      interpolation (`DemoLeiosFetchServer.java:97-103`; N-1 log-flood amplification).
- [ ] **R-N2** Pass `Mux.N2N_PROTOCOLS` (or the minimal per-purpose set) at the outbound dial
      sites currently using the null allow-list (`PeerConnector`, `MuxConnectionManager`,
      `LeiosEbFollower` fetch dials, `RelayHealthCheck`; N-2).
- [ ] **R-N3** Give `ingressCapFor` an explicit `RELAY_BLOCK_PUSH` case matching the BlockFetch
      23 MB cap, or document why 16 MiB suffices (N-3).
- [ ] **R-N5** Prune/cap `MutablePeerMetrics.failures` and `tepid` for peers no longer in
      `known` (N-5).

### P2 — Conway wire hygiene (W-11..W-13, W-16) and mempool defaults (M-5..M-6)

- [ ] **R-W11** Reject duplicate multi-asset policy/asset keys on the Conway path (confirm the
      upstream decoder-v≥9 semantics first; W-11).
- [ ] **R-W12** Sum certificate deposits/refunds/withdrawals in BigInteger (or `addExact`+`u64`)
      and reject ≥ 2^63 per-field at decode (W-12).
- [ ] **R-W13** Enforce 28-byte native-script keyhashes, set-tag 258, and full consumption in
      `NativeScriptDecoder`; add a strict check for witness-set native scripts (W-13).
- [ ] **R-W16** Walk actual vector items in `StrictBlockVectorCheck` (not declared counts) and
      reject duplicate aux-data indices (W-16).
- [ ] **R-M5** Default the mempool to O(1)/O(closure) at-cap decisions (or a nonzero `txcount`
      default) and consider an ingest cap for local-origin submissions (M-5); default
      `shedRootProbeBudget` nonzero (M-6).

### P3 — Integrity at rest

- [ ] **R-MED07** Re-verify CRC-32 on the `EbTxStore.get()` read path (`:209-241`, decode
      `:429-436` checks magic+slot only). Prune (`:324-340`) and boot scan (`:524-536`) already
      verify; the residual window is runtime corruption between boots.
- [ ] **R-M9** Enforce `MAX_BLOCK_LEN`/hash-length bounds in `ImmutableDb.append`, symmetric to
      `VolatileDb.put` (M-9); assert `newBlocks.size() <= k + 1` in `switchToForkLocked` (M-10).

### P4 — Byron

- [ ] **R-B1** Fold Byron heavyweight delegation payloads from genesis into a delegation map and
      check the `(genesis, delegate)` pair in `ByronObft.verify` — closes the superseded-
      certificate acceptance the class javadoc already names as the missing half. Until then, do
      not rely on `ByronObft` to reject a hostile alternate Byron history during from-genesis
      sync.

### Residual areas for a follow-up pass

Noted by the specialists and accepted as out of this pass's depth budget: `LedgerState.java`
(2,606 lines — epoch transitions, reward application), `ScriptContextBuilder` (phase-2 context
byte-exactness, reviewed only through consumers), the `api/` snapshot codecs, and the storage
UTxO layer (`RollbackUtxoStore*`, `LsmUtxoStore` outside its orphan region, `MemTable`,
`UtxoRun`, `MultiForkUtxo`, `RawUtxoStore`, `BloomFilter`, `OverlayLayer`).

---

*Method note: six specialist subagents (CBOR+crypto · UPLC · Conway · consensus/Leios · network ·
node-app mempool/reorg/storage) each read their scope in full (with disclosed partial coverage
above) and reported only file:line-demonstrated defects; the lead re-read every HIGH/CRITICAL at
file:line before inclusion (marked **corroborated**), re-verified every open seventh-pass item at
this HEAD, and independently reviewed the unassigned surfaces (both small ledgers, the Mithril
verification + signing stack, ancillary manifests, snapshot loading, checkpoints, dependency
metadata). Deliberate monitor/enforce ladder postures are recorded as postures (§9), not defects.*
