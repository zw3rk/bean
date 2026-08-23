# Full-codebase adversarial review — third pass — 2026-08-19, tree `4847b3415`

Tree reviewed: `master` at `4847b3415` (clean working tree). Read-only throughout: no source, build, or
deployment state was modified; no builds or tests were run. This is the third independent full pass,
following `2026-08-18-full-codebase-adversarial-review.md` (tree `10d5dc3e2`) and
`2026-08-18-adversarial-review-second-pass-43fa6139d.md` (tree `43fa6139d`). Fourteen remediation
commits (~11.8k insertions) landed between the second pass and this tree; re-verifying them
adversarially was a first-class objective.

## Executive result

Thirteen concurrent adversarial subagent reviews covered every tracked artifact family — crypto,
CBOR/CDDL, Conway validation, Conway governance/replay, Byron/Dijkstra, consensus+mux,
network-protocols (handshake/relay/auth/proxy), txsubmission2/ingest, storage, node-app core,
forge/mempool/leios/mithril/diagnostics, plutus-uplc, and tests/build/CI/hygiene. Upstream ground
truth: `../cardano-ledger` working tree a2d242d3b cross-checked against the repo-pinned 9edd1c66 via
`git show`; `../plutus` pinned 252301cbb7 via `git show`. The lead re-verified in source every High
finding and the contested adjudications before accepting them.

**Eight High findings survived lead verification** (one is the merger of two independent discoveries;
several are commit-acknowledged residuals of AR2 remediations):

1. **AR3-01** — the Mithril STM lottery index bound is one-sided (`index > m`): negative indices
   pass, inflating the lottery domain to ~2^64 extra trials; reachable from STRICT bootstrap
   snapshot verification where the certificate chain is untrusted input.
2. **AR3-02** — a CBOR framer fault is misclassified by `awaitPeer` as a poll-slice expiry:
   deterministic hot spin per crafted txsub2 connection; never-fed sessions have no exit at all;
   multiplies ×32/IP into carrier-thread starvation.
3. **AR3-03** — collateral inputs escape admission-side BadInputsUTxO (null-redeemer case) and
   vkey-witness completeness (all cases); upstream covers both via `allInputs`/`spendableInputs`.
4. **AR3-04** — the `current_treasury_value` (body key 21) equality rule is entirely absent
   (accept-invalid, disclosed as unfixed by the AR2-02 commit message itself).
5. **AR3-05** — AR2-06's `forceToConst` half is still open: delayed values remain acceptable as
   strict builtin arguments and chooser scrutineers (commit-acknowledged deferral).
6. **AR3-06** — flat-decoded `bls12_381_G1/G2_element`/`MlResult` constants are still accepted
   (upstream `Flat Element.decode = fail`); live at PV9+ V3 (commit-acknowledged).
7. **AR3-07** — `multiScalarMul` enforces the 512-byte scalar bound only over `min(scalars, points)`;
   upstream checks the whole scalar list unconditionally (commit-acknowledged).
8. **AR3-08** — the EB applier's UTxO diff covers only the PARENT's inputs/outputs: sub-transaction
   spends are never tombstoned and sub outputs never created — a sub input can be re-spent by a later
   closure tx (the UTxO sibling of AR2-19).

Eleven Medium findings and ~25 Lows. The Mediums include three **half-delivered or unwired AR2
remediations** (AR2-25's validator exists with 15 tests but its enforcement call is a comment;
AR2-12's conviction metric is still absent from `/metrics` and its javadoc falsely claims otherwise;
AR2-08's fd fix closed the open paths but read-path accrual re-creates the cliff at runtime).

**The second pass's AR2-03 (min-UTxO wire-vs-canonical) is REFUTED as a finding**: upstream
`Sized.hs` charges the *transmitted* span (`end − start`), exactly what bean charges — the proposed
"fix" would have created the reject-valid window it claimed to close. AR2-21 is likewise
verdict-equivalent (upstream's `ValidationTagMismatch` rejects null-redeemer `is_valid=false` txs
anyway). The remediation landscape at HEAD: of AR2-01..30, **21 hold, 4 are partial/half-delivered
(→ AR3-09/-14/-15/-16 and the AR2-23 duplicate half → AR3-10), 2 were false findings (AR2-03, -21),
1 is deliberately parked as an owner decision (AR2-10 — still open in code, sigma-affecting), 1
remains owner-gated (AR2-29 — remediated to the local maximum, key still unrotated and recoverable
from 8 commits)**.

The third-pass pattern confirms the second's: **five of the eight Highs (AR3-05, -06, -07, plus the
AR2-02/AR2-19 residues AR3-03/-04/-08) live in or directly around remediation commits** — mostly as
author-acknowledged "noted and not changed" residuals rather than covert defects. The genuinely new
discoveries this pass are AR3-01 (Mithril), AR3-02 (txsub2 spin), and AR3-08 (sub-UTxO), all missed
by both prior passes.

## Findings summary

| ID | Severity | Area | One-line |
|----|----------|------|----------|
| AR3-01 | High | mithril/crypto | One-sided lottery index bound (`index > m`): negative indices pass → offline index-grinding forges a k-quorum snapshot certificate the STRICT bootstrap gate accepts (merged CRY-1/FRG-1, two independent discoveries) |
| AR3-02 | High | txsub2 | Framer `MuxException` conflated with poll-slice expiry in `awaitPeer` → deterministic hot spin per crafted connection; never-fed sessions have no exit; ×32/IP → carrier starvation, node-wide liveness kill |
| AR3-03 | High | Conway admission | Collateral inputs outside BadInputsUTxO (null-redeemer) and outside witness completeness (all cases) — upstream `allInputs`/`spendableInputs`; residue of AR2-02 (author-documented) |
| AR3-04 | High | Conway admission | `current_treasury_value` (key 21) equality rule (`ConwayTreasuryValueMismatch`) absent — commit-acknowledged unfixed; trivially crafted accept-invalid |
| AR3-05 | High | Plutus CEK | `forceToConst` still unwraps `Delayed(Constant)` and force-evaluates arbitrary delayed thunks as strict args/scrutineers — the deferred half of AR2-06 |
| AR3-06 | High | Plutus decode | Flat-decoded BLS G1/G2/MlResult constants accepted (upstream fails at decode); PV9+ V3 reachable — noted and not changed by 1b9b9c6ff |
| AR3-07 | High | Plutus BLS | `multiScalarMul` scalar 512-byte bound checked only over `min(scalars, points)`; upstream over all scalars unconditionally |
| AR3-08 | High | Dijkstra/EB | EB applier UTxO diff is parent-only: sub inputs never tombstoned, sub outputs never created → sub-input double-spend across closure txs folds under ENFORCE |
| AR3-09 | Medium | mempool wiring | Mempool `protocolMajor` never seeded at startup; sole writer is the default-OFF ratify-enact sink — AR2-26's mempool half unwired on every default path (merged PLU-5/NAC-1, two independent discoveries) |
| AR3-10 | Medium | governance codec | Duplicate `proposal_procedures` elements accepted (upstream `decodeOSet` rejects at decode) — duplicate TreasuryWithdrawals can be enacted twice; the un-delivered duplicate half of AR2-23 |
| AR3-11 | Medium | Conway admission | Collateral return output escapes min-UTxO, maxValueSize, and WrongNetwork — upstream runs all three over `allSizedOutputs` |
| AR3-12 | Medium | Conway admission | Explicit `total_collateral = 0` bypasses the Part-6 declared-total check (bean conflates absent and explicit 0); the remediation's "unreachable residue" argument is inverted |
| AR3-13 | Medium | consensus ingress | AR2-09 class survives one field over: `ocertCounters` mutated before the crypto verdict and not restored by the eta-restore — one crafted header permanently poisons an issuer's baseline (default-enforce single-peer wedge, restart-only recovery) |
| AR3-14 | Medium | Plutus decode | AR2-25 implemented but not enforced: `PlutusDataValidator` has zero production callers; the enforcement site in `UplcFlatDecoder` is a literal comment |
| AR3-15 | Medium | txsub2 | AR2-12 half-closed again: `/metrics` still renders no `sessions_convicted_total`, `Totals` omits it, and the new javadoc falsely claims the exposition publishes it |
| AR3-16 | Medium | storage | AR2-08 half-delivered at runtime: open paths fixed and well-tested, but every post-open `Segment.read()` pins its channel forever — archival from-genesis serving re-creates the EMFILE wedge (~256 fds at ~128 GiB served) |
| AR3-17 | Medium | Dijkstra rules | `validateWithdrawalsDelegated` and (the Dijkstra-path half of) `validateTreasuryValue` unwired — bean has the error codecs but no enforcement site |
| AR3-18 | Medium | CI | The newly-armed integration job is red-by-content in both states (reachable testnet → Musashi desync; unreachable → undeclared `Assumptions.abort` skip) — the AR2-30 gate currently gates nothing |
| AR3-19 | Medium | relay auth | The 4847b3415 expiry warning fires only at boot — a cert lapsing mid-run gets no expiry-attributed message (enforcement itself is sound and per-verification fresh) |
| AR3-20… | Low | all | ~25 Low findings, compacted below |

## High findings

### AR3-01 — Mithril STM lottery index bound is one-sided (merged CRY-1/FRG-1; found independently by two reviewers; lead-verified)

- `MithrilStmVerifier.java:95-98` (node-diagnostics): `for (long index : s.indexes()) { if (index >
  params.m()) return false; … }` — negatives and `m` itself pass. Indices are attacker-controlled
  `long`s from the certificate JSON (`longsOf` → `Number.longValue()`, :178-183). Each index feeds
  `evaluateDenseMapping` — a plain Blake2b-512 over `"map"‖msg‖le64(index)‖sig` with no structural
  constraint — and counts toward the k-quorum (:111-115) subject only to global uniqueness.
- Reachability (lead-verified): `MithrilSnapshotVerification.verifyCertificateChain`
  (node-app :188-192) → `MithrilCertificateChain.verifyStandard:86` → `MithrilStmVerifier.verify`,
  in STRICT mode (public-network producer bootstrap) where the certificate chain file is untrusted
  input. The trust anchor (pinned genesis key, AVK/k/m/phi_f chaining, Merkle membership) is sound —
  but a registered signer's genuine single signature over the attacker's message (broadcast
  individually in Mithril networks; a failed-round signature suffices) plus offline grinding of the
  negative index space forges a k-quorum certificate binding any snapshot digest. One-sided
  verifiability: the quorum is the only gate left.
- Upstream caveat (both reviewers flag it): no mithril-stm checkout exists locally; the `< m` bound
  rests on the repo's own pinned note `lode/research/mithril/stm-verification.md:86-87` ("each
  single sig's winning indices are eligible and `< m`") plus the unsigned-serialisation argument
  (mithril-stm deserialises indices as unsigned; a negative is unrepresentable upstream).
- Fix shape: `if (index < 0 || index >= params.m()) return false;` plus a regression (negative
  index and `index == m` refused; honest cert still verifies). Grading dispute (High vs Medium
  between the two discoverers) adjudicated High: the component's entire job is deciding whether an
  untrusted certificate is genuine, and STRICT bootstrap consumes it.

### AR3-02 — txsub2 `awaitPeer` spins forever on a framer fault (lead-verified)

- `TxSubmission2Server.java:356-375`: `channel.receive(TxSubmission2::decode, policy.pollNanos())`
  inside `while(true)`; `catch (MuxException nothingYet)` re-loops unless `!channel.isOpen()`. The
  method's own javadoc states the assumption — "a timed-out receive consumes nothing, so the
  partially buffered message survives" — but a **framer** MuxException also consumes nothing and
  throws again deterministically on the same bytes.
- `MuxChannel.java:586-697` (`advanceFrame`) throws on reserved additional-info 28/29/30 (a single
  byte `0x1C` suffices), definite length/count ≥ 2^63, depth > 65536, misplaced breaks — and
  `framePos`/`readPos` are persisted only at the `return` points, so every retry re-scans the same
  bytes and rethrows: a hot loop that never reaches `awaitNanos`. The timed receive
  (:352-398) guards only `InterruptedException`.
- No exit for the never-fed case: `deadIngest` returns `false` unconditionally while
  `!session.everFed()` (:382-392) — the crafted *first* provider message spins `awaitPeer(session,
  "MsgInit")` forever. Fed sessions exit only at the conviction rate (now correctly rate-limited by
  the AR2-13 fix — which therefore rate-limits the only exit from the spin).
- Multiplication: `MAX_CONNECTIONS_PER_IP = 32`, global 256 (RelayServer.java:79/:88); the responder
  runs on a virtual thread that never blocks in this loop → each spinner pins a ForkJoinPool
  carrier; ≥#cores spinners starve every other virtual thread (all mux ingress, follow, forge).
- Cross-agent check: the network reviewer swept all ~25 `catch (MuxException)` sites; the only
  poll-loop retries are this method and the `noBodies` receive (:506-519, → Low AR3-20 TXS-3);
  consensus/mux has zero such sites. The contrast case proves the fix shape:
  `TxSubmission2Client.run` (:152-183) treats a framer fault as "peer link gone" and exits cleanly.
- Fix shape: distinguish slice expiry from framer fault (dedicated exception type or a `timedOut`
  flag on the timed receive) and route framer faults to the existing `endOnViolation`
  peer-attribution path.

### AR3-03 — collateral inputs invisible to BadInputsUTxO and witness completeness at admission (lead-verified)

- `applyTransaction` runs `requireInputs` over `tx.readInputs()` (inputs ∪ reference inputs,
  LedgerValidator.java:1488-1508) and `requireWitnesses(..., tx.inputs())` (:1414). The only site
  resolving collateral inputs is `requireCollateralRules` (:696-772), gated on `!redeemers.isEmpty()`
  (:517, :1437). The fix's own javadoc (:668-669) documents the "missing collateral inputs" residue.
- Upstream: `validateBadInputsUTxO utxo allInputs` with `allInputs = spend ∪ collateral ∪ ref` runs
  unconditionally (Babbage/Rules/Utxo.hs:372-375 at a2d242d3b); UTXOW's `witsVKeyNeeded` covers
  `spendableInputs = inputs ∪ collateral` (Shelley/Rules/Utxow.hs:494-507; wired at
  Conway/Rules/Utxow.hs:134-136). bean's own `applyInvalid` requires collateral witnesses (:865) —
  it just never checks them at admission.
- Impact: (a) null-redeemer tx with a UTxO-absent collateral input; (b) any redeemers-bearing tx
  whose collateral input payment key did not sign — stock mempools reject both; bean admits,
  diffuses, and packs them (AR2-02's impact shape).
- Fix: fold collateral inputs into the missing-input scan and the required-witness set
  (spendableInputs), independent of the redeemers gate.

### AR3-04 — `current_treasury_value` match rule absent (lead-verified)

- ConwayTx.java:446-456 decodes key 21 (and correctly rejects ≥2^63), but no path compares it to
  the live treasury; repo-wide grep finds only the ScriptContext passthrough and the N2C *error
  decoder* for the failure bean never produces. Upstream Conway/Rules/Ledger.hs:255-262:
  `SJust submitted -> submitted == actual ?! ConwayTreasuryValueMismatch`.
- 0e2c75f17's commit message states it plainly ("bean has no validateTreasuryValue equivalent at
  all — the key-21 match rule is simply missing") and ships no fix. The Dijkstra reviewer confirms
  the same rule is unwired on the Dijkstra path (with `validateWithdrawalsDelegated` beside it →
  AR3-17). Any tx declaring a wrong key-21 value is node-rejected and bean-admitted/diffused/packed.
- Fix: compare against the live treasury pot at admission and on the block path (the structured
  error `ConwayApplyTxErr.TreasuryValueMismatch` already exists).

### AR3-05 — delayed values still accepted as strict builtin arguments (lead-verified)

- `CekMachine.java:919-920` still carries `case CekValue.Delayed(UplcAst.Term.Constant(var c), var
  _, boolean _) -> c;` plus arbitrary-thunk force-evaluation — feeding every strict builtin argument
  (:810) and the chooser scrutinees (:756/:769/:779). Upstream `asConstant` (Internal.hs:711-713 at
  the pinned 252301cbb7) errors on VDelay. 1b9b9c6ff fixed only `applyFunToArg` (verified holds:
  :582-615 errors on `fromDelay` Delayed and the default arm is fail-closed) and its message states
  the forceToConst half is deferred "blocked on an existing test" (the U-6 reentry arm).
- `[(builtin addInteger) (delay (con integer 5)) (con integer 6)]` still evaluates in bean and fails
  upstream — accept-invalid at every PV. Fix: yield only for `Con`; throw on both Delayed shapes;
  re-point the U-6 lenient arm (the fail-closed arm and `MAX_FORCE_REENTRY_DEPTH` survive — verified
  untouched by the commit).

### AR3-06 — flat-decoded BLS group-element constants accepted (verified)

- `UplcFlatDecoder.java:502-504` decodes `G1/G2/MLRESULT` constants from flat bytes with no
  rejection; upstream `G1.hs:74-84` (pinned): `Flat Element where decode = fail`. Live for V3 from
  PV9 per bean's own availability table (rows 54-66). 1b9b9c6ff removed the bytestring fallbacks on
  the eval paths (verified holds) and the parser motive is fixed — so making the flat-decode cases
  throw no longer breaks the corpus. Commit-acknowledged ("noted and not changed").

### AR3-07 — msm scalar bound over the truncated zip only (verified)

- `BuiltinBls.java:255-263/:270-278` bound-checks `s[i]` only for `i < min(scalars.size(),
  points.size())`. Upstream `G1.hs:198-201` runs `any msmScalarOutOfBounds ss` over the **whole**
  scalar list, unconditionally. `msm [1, 2^(2^12)] [p]` fails upstream, succeeds in bean. Commit-
  acknowledged. Fix: hoist the loop over all of `scalars`.

### AR3-08 — sub-transaction UTxO effects dropped from the folded handle (lead-verified)

- `LedgerHandleTxApplier.java:222-224` builds the diff from `decoded.body().inputs()` and
  `ConwayTx.rawOutputs(decoded.rawBody())` — the parent body's key 0/1 only. Sub inputs/outputs live
  in key 23 and reach nowhere. The adjacent comment ("a standalone Dijkstra tx is always phase-1
  valid, so it spends its inputs and creates all its outputs") is false for hierarchies — the
  aggregate-conservation code itself iterates `allLevels(parent, subs)` for exactly that reason.
- Attack re-derived against HEAD by the reviewer: EB closure [hierarchy tx1 whose sub spends input
  I, tx2 spending I] — tx1 folds without tombstoning I; tx2 resolves I live, per-level UTXO passes,
  both fold. Upstream's SUBLEDGERS fold removes I (Dijkstra Rules/Ledger.hs:374-387 at 9edd1c66;
  SubUtxo.hs:253), making the EB chain-invalid; bean's ENFORCE gate folds it. Mirror direction: a
  later tx spending a sub output resolves absent → false BadInputs → chain-valid EB parked
  (liveness). d02fffdda closed the accounts-pass half of AR2-19 correctly (verified holds,
  parent-only fold is faithful to the pinned reference); the UTxO half was neither claimed nor
  delivered.
- Fix: when `subTransactionsDecoded()` is present, build the diff from the union of parent+sub
  spend inputs and add sub outputs (keying convention pinned against upstream `SubLedger.hs` — sub
  outputs land under the sub tx's own id).

## Medium findings

**AR3-09 (merged PLU-5/NAC-1) — mempool `protocolMajor` unseeded.** `Mempool.java:2700` initializes
to the PV11 constant; the sole production writer is `FullNodeMain.java:2188` inside the
`-Dcardano.bean.ratify.enact` sink (default OFF); the default `GovernanceEnactor` sink (:1296-1305)
calls `setProtocolParams` but never `setProtocolMajor`, and nothing seeds it at startup. On a
pre-PV11 network the mempool's version gate (AR2-05), builtin availability, and costing variant all
run at PV11 — over-accepting at admission/forge while the block path (live supplier, correctly
wired) diverges beneath it. Restart doesn't heal (field resets to 11 until the next enactment).
Fix: seed beside the startup pparams and add the call to the default sink.

**AR3-10 — duplicate `proposal_procedures` accepted.** `Governance.decodeProposalProcedures`
(:339-343, :381-396) has no seen-set; upstream `decodeOSet` (Data/OSet/Strict.hs:107-110 at 9edd1c66)
rejects duplicates at decode. Identical procedures get distinct GovActionIds (minted per index,
GovState.java:179-181), so both table, both charge deposits, both ratify — and a duplicate
TreasuryWithdrawals is **enacted twice** (applyEnactedTreasuryWithdrawals pays per enacted id). The
AR2-23 fix delivered the tag half and the `UpdateCommittee.removed` duplicate half only; its own
comment cites the OSet rule for key 20. Fix: seen-set in both decoder copies; regression extension.

**AR3-11 — collateral return output escapes output rules.** `requireMinUtxo`/`requireValueSize`/
`requireNetwork` iterate `tx.outputs()` only; the collateral return (body key 16) is never
size/network/min-coin checked on any path. Upstream runs all three over `allSizedOutputs` incl.
`sizedCollateralReturnTxBodyL` (Babbage/Rules/Utxo.hs:360-377; Conway/TxBody.hs:503-508). Fix:
append the return output to the three loops.

**AR3-12 — explicit `total_collateral = 0` bypasses Part 6.** LedgerValidator.java:764-777 skips the
declared-total check whenever `collateral.total() == 0`, and ConwayTx.java:426 maps both absent and
explicit 0 to 0 (no presence flag). Upstream (Babbage Utxo.hs:281-286) rejects explicit 0 with
non-zero balance via `IncorrectTotalCollateralField`. The remediation's javadoc argument ("an
explicit 0 needs balance=0, which Part 5 already refuses") is inverted — the attack is balance ≠ 0
*with* declared 0, which Part 5 happily passes. Fix: presence flag captured at decode (raw body is
retained) or key-17 re-scan.

**AR3-13 — `ocertCounters` poisoned pre-crypto.** HeaderMonitor.java:488-497 seeds an unknown
issuer's baseline from the wire counter **before** crypto, and :527-529 advances a known issuer's to
`n` before crypto; the eta-restore added by 265832bf0 (:510-513, :590-596) restores only
`nonces`/`currentEpoch`. One crypto-failing crafted header with a forged counter permanently poisons
that issuer's baseline — the next legitimate header throws on the default-enforce single-peer path
(restart-only recovery) and is permanently false-refused in monitor mode. 265832bf0's message lists
this under "observed, not changed" with the claim "not monotone-corrupting" — wrong in effect: the
baseline advances past the legit value and is never repaired. `PeerHeaderValidator` shows the
correct shape (post-crypto write, :498). Fix: write the baseline only after the verdict, or
snapshot-and-restore alongside the existing undo.

**AR3-14 — `PlutusDataValidator` unwired (AR2-25 open in production).** 349 lines, 15 pinning
tests, zero production callers; `UplcFlatDecoder.java:494-499` carries `// PlutusDataValidator.
validate(d); // <- the missing call`. `con data` constants with >64-byte limbs / tag-102 beyond
Word64 / trailing bytes still decode and evaluate. Fix: add the call; re-point the C1 message
assertion.

**AR3-15 — AR2-12's metric surface still absent + false javadoc.** MetricsServer.txIngest
(:191-243) renders seven families, no `sessions_convicted_total`; `Totals` (:289) omits it; the only
rendering is `describe()`'s `convicted=N`, printed solely inside the 120 s stall warning
(MultiPeerFollower.java:602-611). `TxIngestActivity.java:99-106` javadoc asserts the Prometheus
exposition publishes the metric — it does not exist. Fix: one line in `txIngest` (the accessor is
public); delete or correct the javadoc.

**AR3-16 — read-path descriptor accrual re-creates the AR2-08 cliff.** Open paths are genuinely
fixed (identity walk releases; recovery scan releases; error path `clearPartialOpen`; tests pin held
counts at store level — verified). But `Segment.channel()` (:142-163) opens and caches forever, and
the only release sites are constructor-only — every post-open `read()` pins the channel. An
archival relay serving a from-genesis peer materialises every retained segment: at 512 MiB segments
the macOS soft limit 256 is crossed at ~128 GiB served; EMFILE wedges the historical-read path
until restart. The commit declares this "not done, deliberately" (blocked on `dirty` non-volatility
vs a reader-thread evictor) — sound constraint analysis, untracked residual. Fix: inflight-guarded
release on the read path or an LRU under a configurable fd budget.

**AR3-17 — `validateWithdrawalsDelegated` unwired (Dijkstra path).** Upstream runs it beside the
withdrawal-drain rule (Dijkstra/Rules/Ledger.hs at 9edd1c66; Conway Rules/Ledger.hs:473-485); bean
implements the third member of the triple but has the other two only as error codecs
(HardenedApplyTxErrCodec.java:228/:260). Undocumented deferral — unlike its wired sibling. Fix:
wire (needs `dRepDelegation` in RewardAccountView) or promote to a documented deferral.

**AR3-18 — integration CI red in both states.** `LeiosFollowTestnetIT.java:65` aborts on an
unreachable relay; the suite is not in `junit-permitted-skips.txt`, so unreachable → undeclared-skip
→ `make integration-check` exits 1; reachable → the known Musashi w32 desync failure (recorded
unfixed in d5f1480a5's message; no later commit touches the file). The AR2-30 gate is wired
correctly (two-directional checks, tripwires — verified) but currently certifies nothing, and the
repo's own doctrine ("a gate that always fires gets switched off") predicts the outcome. Fix: fix
the desync or gate the suite on its live-net dependency per the manifest discipline.

**AR3-19 — relay cert-expiry warning is boot-only.** The 4847b3415 check lives solely in
`RelayEgressAuth.load()` (called once at wiring); a cert lapsing mid-run surfaces only as the
generic egress DOWN ALARM — the exact un-attributed shape the commit exists to fix (its own
incident ran 16 days silent). Enforcement itself is sound: `Policy.accepts` checks expiry against a
fresh clock per verification, sessions are per-dial, no stale-auth acceptance (verified). Fix:
re-check in the heartbeat/`markDown` path, once per lapse.

## Low findings (compact)

**crypto**: `SodiumBlake2b.hash` doesn't validate `outLen ∈ [16,64]` before the downcall (native
OOB write for a future caller; unreachable today); `index == m` folded into AR3-01.

**cbor/conway-codec**: `totalCollateral` (key 17) is the only sentinel-adjacent coin field with no
≥2^63 range check — negative reaches `Collateral.total()` off the redeemers-gated path (latent);
key 3 (ttl) ≥2^63 maps to unconstrained in the phase-2 script context where upstream hands the
script `Just 2^64-1` (the key-21 rationale applies symmetrically); `forEachItem` tolerates optional
tag-258 on plain-array fields (keys 4/20) where upstream's plain seq decode rejects any tag;
`voting_procedures` map decodes keep last-wins on duplicate keys (upstream v9 rejects); stale
upstream citation for the indefinite-text fix (lives in Shelley/TxAuxData.hs, not Metadata.hs —
semantics verified correct); `CborDiagnostic` prints ≥2^63 uints as negative (cosmetic).

**network**: `RelayAuth.challengeAndVerify` untimed pre-auth receive (shipped public API, no
production caller); `KeepAlive.decodeResponse` still ignores response arity (request side fixed);
BlockFetch preflight disk-read amplifier reconfirmed bounded; handshake-timeout exceptions still
tallied `OVERSIZED_FRAME` (owner-gated enum contract).

**txsub2**: framing-faulted `ReplyTxs` misrecorded as a 60 s-stall conviction instead of a protocol
violation (no violation-log entry for a misbehaving peer); never-fed sessions still saturate the
idle-alert surfaces (alert fatigue); capture-registry sharing stands (owner-declined trade).

**storage**: `EbTxStore.put` doesn't validate count/length against its own scan bounds — an
out-of-bound record is silently truncated away at next open (the VolatileDb door-check class,
skipped here); `ImmutableDb.close()` leaks all segment channels if `sync()`/`writeIndex()` throws
(no finally — the NOFOLLOW hardening test provokes exactly this path).

**node-app/forge/diagnostics**: demo-wire `LeiosRelayStore` retains every EB closure forever
(deep-cloned, unbounded count and bytes — the AR2-17 class on the demo path); EB transactions
interval-checked at announce, not certify (Gate B validates at announceSlot; bean-internal
semantics, author-recorded); expired txs linger between adoptions (capacity + LocalTxMonitor
`HasTx=true`; verdict half closed by the forge filter); shutdown hook still doesn't join the daemon
producer; `readMetaMap` still a HashMap (GetProposals served order hash-scrambled after checkpoint
restart — the tabled-map fix missed the meta map); old pre-AR2-01 checkpoints restore the
delegated-only `registeredStake` verbatim (delete-stale-checkpoints ops note needed).

**tests/build/CI**: `check-ci-runner-contract.sh` awk matchers read commented-out lines (drift
check can rot by comment); stale-XML prune still suppresses its own runtime failures
(`2>/dev/null || true`); gitleaks UUID rule still misses bare `token:`/`bearer` (no live hit);
owner infrastructure in tracked `lode/` unchanged (pending publication scrub); bootstrap-address
attrs ≤64 rule (`OutputBootAddrAttrsTooBig`) has no bean equivalent (legacy, rare).

## Remediation re-verification — AR2-01..30 at HEAD `4847b3415`

| Prior ID | Verdict | Evidence / residual |
|---|---|---|
| -01 registeredStake seed | **Holds** | Both seed sites from full accounts keySet (SnapshotLedgerStateFactory.java:215-232; LedgerAccountingSnapshotSeed.java:80-94); no delegated-only seed survives; checkpoint codec round-trips; over-accept refuted (upstream's DState keySet *is* the registered set). Residual: old checkpoints carry the hole (Low) |
| -02 collateral at admission | **Holds, with residues** | Family complete and redeemers-gated at admission (:696-772); ratio now against the declared fee (verified vs Alonzo Utxo.hs:327-333). Residues → AR3-03 (BadInputs/witnesses), AR3-11 (return output), AR3-12 (zero-skip) |
| -03 min-UTxO wire sizing | **FALSE FINDING (refuted)** | Upstream `Sized.hs:58-62` charges the transmitted span; `babbageMinUTxOValue` charges `sizedSize`; `Sized.hs:47-50` disclaims re-serialization agreement. bean's wire-length charge matches. The proposed canonical re-encode would have *created* a reject-valid window |
| -04 forge interval re-check | **Holds** | `retainValidAtForgeSlot` at the exact forging slot, both edges, upstream's `[start,end)` predicate, single supplier consumer, TIP_MOVED abandons rather than re-packs; `slot == invalid_hereafter` red-pinned |
| -05 PLC version gate | **Holds** | Table exact vs pinned Versions.hs; components range-checked; block path correct. Mempool PV sourcing → AR3-09 |
| -06 delayed values | **Half-delivered** | `applyFunToArg` holds; `forceToConst` deferred → AR3-05 |
| -07 tagged BLS constants | **Partial** | Eval paths tagged-only (verified); scalarMul bound correctly variant-gated (the commit's correction vs upstream's `ensurable` is right). Residuals → AR3-06 (flat decode), AR3-07 (msm tail) |
| -08 segment descriptors | **Half-delivered** | Open paths fixed and store-level-tested (held==0 / ≤1 asserted); read-path accrual deferred untracked → AR3-16 |
| -09 header-field verdict | **Holds; sibling** | decodeHeader total under CborException; all crypto inputs length-guarded; η restored on both throw paths. `ocertCounters` pre-crypto mutation survives → AR3-13 |
| -10 expiry epoch convention | **Still open (deliberate)** | Confirmed in HEAD; owner decision recorded with two tests asserting bean's reading; sigma-affecting |
| -11 HF PPU drop | **Holds** | `>` at GenesisStakingReplay.java:541; boundary re-derived independently against pinned 9edd1c66 by two reviewers (Ppup/Newpp/Tick/Translation/Epoch); amed09 re-fixtured pinning both sides correctly |
| -12 conviction attribution | **Half-delivered** | `describe()` + rate-limit invariant pinned; `/metrics` metric absent; false javadoc → AR3-15 |
| -13 conviction rate limit | **Holds** | Process-wide CAS claim slots, invoked last, separate slots per arm, pinned by test; re-derived attack capped at 1/10min + 1/2h process-wide; permanence per-session retained (adjudicated acceptable) |
| -14 OwnerCallbackFailure log | **Holds** | One non-peer-attributed stderr line per session; pinned |
| -15 client handshake deadline | **Holds** | All negotiate overloads funnel to the 60s-budget form; full-reply coverage; every dial path bounded; FromGenesisSync stages individually bounded |
| -16 PROXY header | **Holds** | len judged ≤1024 before allocation; total deadline re-checked per read; single 30s connect budget with fail-fast remainder; `expectProxyHeader` still unenabled in production |
| -17 EB byte budget | **Holds** | 128 MiB `BoundedEbMap` over actual retained bytes; sole put path; exact re-put accounting. Demo relay store → Low |
| -18 Gate B memo certify-slot | **Holds** | 4-arg validate memoises at max(announce,certify); production caller passes the CertRB slot; rollback invalidation conservative-correct |
| -19 hierarchy drain sequencing | **Holds (accounts)** | Parent-only fold faithful to the pinned reference; double-drain re-derived and blocked; over-strictness refuted. UTxO half never claimed → AR3-08 |
| -20 POOLREAP refunds | **Holds** | Membership on the corrected population; contradictory-outcome regression pins the destination |
| -21 collateral gating in applyInvalid | **FALSE FINDING (verdict-equivalent)** | Upstream `babbageEvalScriptsTxInvalid` rejects null-redeemer `is_valid=false` via `ValidationTagMismatch` regardless — bean's unconditional enforcement is verdict-equivalent |
| -22 reorderActions | **Holds** | Stable TimSort on the exact upstream priority table (verified at both revs); single choke point covers all four entrypoints |
| -23 set-tag-258 | **Partial** | Tag half holds at both copies (no over-rejection, pinned); duplicate half delivered for `UpdateCommittee.removed` only → AR3-10 |
| -24 Data truncation guards | **Holds** | All four shapes fail; depth-capped; upstream parity verified |
| -25 con data validation | **Not enforced** | Implemented + tested, zero callers, enforcement site is a comment → AR3-14 |
| -26 enacted PV threading | **Partial** | Block path live-supplied; dry-run request-derived; mempool field threaded but never seeded on default paths → AR3-09 |
| -27 push trigger | **Holds** | push+master pinned by boundary-check; cancel-in-progress PR-only subtlety done right |
| -28 runner declaration | **Holds, honestly** | Fail-closed preflight both directions; structurally-red-on-hosted now a named failure. Comment-blind matcher → Low |
| -29 push gate / PoolTool key | **Local maximum; owner-gated** | Both live defects fixed (affirmative-only env; scoped exclusion; effective hooks-dir resolution); key still unrotated (WON'T ROTATE recorded) and recoverable from 8 commits |
| -30 integrationTest wiring | **Wired; red-by-content** | Two-directional wiring checks + tripwires verified; job red in both states → AR3-18 |

## Adjudicated during cross-validation

- **AR3-01 = CRY-1/FRG-1 merged, graded High.** The crypto reviewer's offline-grinding analysis
  (unbounded index space, `k/p` expected hashes) defeats the forge reviewer's "needs genuine stake
  wins" mitigation — each fresh index is an independent hash trial regardless of stake weight.
  STRICT bootstrap reachability (untrusted cert chain) tips it above Medium despite the missing
  local mithril-stm tree (both discoverers flag the grounding caveat; the repo's own pinned research
  note carries the `< m` bound).
- **AR3-09 = PLU-5/NAC-1 merged.** Two reviewers reached the mempool `protocolMajor` gap
  independently (plumbing sweep vs startup-ordering sweep); both found the same sole writer and the
  same default-OFF gate.
- **AR2-03 and AR2-21 struck as false findings.** The Conway reviewer re-derived both against
  upstream source (Sized.hs transmitted-span semantics; Utxos.hs ValidationTagMismatch) — the second
  pass's premises were wrong, and both "unfixed" statuses are actually correct behavior. This is the
  first pass to refute a prior-pass High's premise rather than its remediation.
- **TXS-1 vs the network reviewer's spin-sweep.** The network reviewer's "~25 catch sites, no
  infinite spin" conclusion was checked against the txsub2 reviewer's framePos-persistence analysis:
  the network sweep's rethrow-on-closed only covers the closed-channel case; the open-channel
  deterministic-rethrow case stands, and the network reviewer's own list confirms the two txsub2
  sites are the only poll-loop retries in the tree. High stands.
- **4847b3415 (relay-auth expiry, new since AR2) — sound as far as it goes.** Enforcement is real
  (per-verification fresh clock, per-dial sessions); three red-green tests with real cold-signed
  certs. One gap → AR3-19.
- **Not re-raised:** the amed09 regression now pins both sides correctly; the POOLREAP pin is a
  genuine contradictory-outcome oracle; the two storage fd tests assert on the right observable
  (held descriptors at store level); the -33 DST pin is now externally-computed golden vectors.

## Cleared (per-subsystem highlights)

- **crypto**: 036fc795d's identity rejection is complete across every pairing-feeding path
  (votes, aggregates, every contributor, Leios fold inputs) and cannot over- or under-reject; the
  blstKeygen/SodiumBip32 wipe restructures are behaviour-identical with golden pins; Schnorr/Ed25519/
  KES/VRF semantics re-spot-checked against the cleared record.
- **cbor**: reader state machine (break handling, ≥2^63 container counts, reserved ai, depth,
  advance overflow), canonical writer (shortest heads, bignum split), per-chunk indefinite-text
  validation verified against cborg 0.2.10.0 and cardano-ledger a2d242d3b; mux slice aliasing still
  clean; withdrawal-coin wrap refuted (exact-drain forces real balances).
- **conway**: feesOK structure, conservation (overflow-hardened u64), min-fee size reconstruction
  (is_valid byte correctly excluded, upstream-verified byte-for-byte), datum/metadata/network rules,
  double-charging refuted for the new collateral code.
- **governance**: ratification fold semantics (delaying actions, thresholds, vote tallies line-for-
  line vs upstream), enacted-withdrawal net semantics, proposal admission rules, POOLREAP lifecycle,
  replay determinism (no hash-order value reaches an enacted set); AR2-01 over-correction refuted.
- **plutus**: version table exact vs pinned Versions.hs; `applyFunToArg` fail-closed; integer
  division family incl. negatives; bytestring bounds; budget saturation; serialiseData; constrData
  variant gating; cost-variant selection (scalarMul ensurable-gating correctly mirrors upstream).
- **consensus/mux**: comparePraos tiebreaks verbatim; leader-threshold algebra exact; mux framing,
  teardown, watchdog, allowlist; zero MuxException-retry loops in scope; CandidateFragment
  atomicity; ocert window arithmetic incl. the overflow branch.
- **network**: handshake codec bounds and reflection guards; PeerSharing word8 bounds; relay
  challenge-response (fresh nonces, domain separation, replay/reflection refuted) with the new
  expiry code in mind; per-IP accounting under PROXY relabeling; diffusion selection has no
  peer-supplied-score vector; all `new byte[wireLen]` sites enumerated — three remain, all bounded
  or non-production.
- **txsub2**: unbounded post-conviction buffering refuted (channel cap + MUX-5 teardown);
  deliver/receive deadlock refuted; claim-slot sabotage refuted (monotonic CAS); label cardinality
  bounded; cooldown starvation bounded at ~2h by the backstop.
- **storage**: LSM flush/compact/truncate publication ordering crash-windows re-verified; path
  traversal refuted (canonical segment names, `run-`-prefixed deletes); release-under-read races
  refuted (constructor-only sites); VolatileDb/EbTxStore NOFOLLOW + door checks hold.
- **node-app**: mempool serve/forge snapshot races (immutable published snapshots) refuted; ForgeLoop
  slot arithmetic incl. first-tick and floorDiv; keystore tmp now CREATE_NEW+0600 (no umask window);
  snapshot downloader Merkle recheck; NodeConfig fail-closed; AR2-11 over-correction refuted in both
  directions.
- **byron/dijkstra**: accounts-overlay double-drain all shapes refuted; sub-cert discard faithful;
  duplicate-key parity restored incl. the STRef shape latch; ByronObft unsigned-reduction fix sound;
  -29 conservation siblings hunted and refuted.
- **build/CI**: no `pull_request_target`/secrets/injection surfaces; checkout SHA-pinned,
  credentials not persisted; gradle strict verification (161 digests, zero TRUST); flake inputs
  pinned; scripts' `set -euo pipefail` discipline confirmed (initial flags were false positives);
  boundary re-verified — sentry-*/relay-*/wallet/devnet/kalxas-*/tx-fuzzer/dist/snapshots all
  untracked; buildSrc clean (the earlier 88-file count was transient worktree residue); no secrets
  in the tracked tree.

## Test integrity (delta)

The remediation corpus is honest: amed09 re-fixtured to pin upstream on both sides; POOLREAP pins
contradictory outcomes across seed states; the fd tests assert the store-level observable whose
absence convicted the -20 pin; the -33 pin now uses external C-oracle vectors. Three residuals:
AR3-14's validator has tests but no production enforcement (tests pass while the finding stays
live); the U-6 reentry arm still pins AR3-05's leniency; and `LeiosFollowTestnetIT`'s undeclared
abort makes the new integration gate structurally unable to go green (AR3-18).

## Suggested remediation order

1. **AR3-01** — one-line bound fix + regression; the STRICT bootstrap gate consumes this untrusted.
2. **AR3-02** — framer-fault discrimination in the timed receive (fixes TXS-3's attribution too).
3. **AR3-08** — sub-transaction UTxO union in the EB applier diff.
4. **Admission batch**: AR3-03, AR3-04 (+AR3-17), AR3-11, AR3-12, AR3-10 — all one-site fixes in
   the already-open collateral/treasury/OSet neighborhoods.
5. **Plutus batch**: AR3-05 (forceToConst), AR3-06 (flat BLS), AR3-07 (msm loop), AR3-14 (wire the
   validator — the code exists).
6. **Wiring batch**: AR3-09 (mempool PV seed — one call + sink), AR3-13 (post-crypto ocert
   baseline), AR3-15 (one metrics line + javadoc), AR3-19 (heartbeat re-check).
7. **AR3-16** — read-path channel release (the deferred AR2-08 half, now tracked).
8. **AR3-18** — make the integration gate green-able; AR2-10 and AR2-29 remain owner decisions.

## Coverage

Thirteen subsystem reviews; main-source coverage near-100% for crypto, crypto-ffi-sodium, cbor,
storage, network-mux, txsubmission2, ledger-byron, ledger-dijkstra, node-diagnostics,
node-diffusion, node-observability-api; deep-prioritized for ledger-conway (validation rules in
full; governance rules in full; codecs targeted), consensus (all selection/validation classes plus
the header-path totality sweep), network-protocols (all wire-facing request paths, all timed-receive
and `new byte[]` sites), node-app (follow/replay/bootstrap/config + forge/mempool/leios/mithril
split across two reviewers), plutus-uplc (decoder/evaluator/builtins/costing in full), and
tests/build/CI/hygiene (all 14 remediation commit diffs, gate scripts, boundary and secret scans).
Every High, every remediation refutation, and both prior-pass finding reversals (AR2-03/-21) were
re-verified in source by the lead. Review target static at `4847b3415` throughout.
