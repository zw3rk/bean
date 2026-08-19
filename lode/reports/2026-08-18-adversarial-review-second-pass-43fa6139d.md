# Full-codebase adversarial review — second pass — 2026-08-18, tree `43fa6139d`

Tree reviewed: `fix/pooltool-test-api-key` at `43fa6139d` (clean working tree). Read-only throughout:
no source, build, or deployment state was modified; no builds or tests were run. This is a second,
independent full pass over the same repository covered by
`2026-08-18-full-codebase-adversarial-review.md` (tree `10d5dc3e2`); ~50 remediation commits landed
between the two trees, and re-verifying those remediations adversarially was a first-class objective,
not a courtesy.

## Executive result

Thirteen concurrent adversarial subagent reviews covered every tracked artifact family — crypto,
CBOR/CDDL, Conway validation, Conway governance/replay, Byron/Dijkstra, consensus+mux,
network-protocols (miniprotocols/handshake/relay), txsubmission2/ingest, storage, node-app core,
forge/mempool/diffusion/leios/mithril/diagnostics, plutus-uplc, and tests/build/CI/hygiene. Upstream
ground truth: `../cardano-ledger` (a2d242d3b, cross-checked against the repo-pinned 9edd1c66 via
`git show`) and `../plutus` (pinned 252301cbb7 via `git show`). The lead reviewer then re-verified in
source every High finding, the remediation refutations, and the contested gradings before accepting
them.

**Seven High findings survived lead verification** (one is the merger of two independent subagent
discoveries; one is the merger of a Low and a High that disagreed only on reachability):

1. **AR2-01** — `registeredStake` is seeded only from *delegated* accounts, while the #204-era rules
   now *enforce* registration membership against it: chain-valid withdrawals and governance proposals
   from registered-but-undelegated credentials are false-rejected — a permanent follow wedge on the
   default-enforce single-peer path and admission/query divergence everywhere.
2. **AR2-04** — the forge path never re-checks a transaction's validity interval at the forging slot:
   a short-TTL transaction held across a quiet window becomes an invalid forged block that every
   stock node rejects (and bean itself folds byte-exact).
3. **AR2-02** — the collateral rule family (non-empty, vkey-only, ada-only, ratio, declared-total)
   is enforced only in `applyInvalid`; the admission path has a count cap. A crafted
   redeemers-bearing `is_valid=true` tx the node's mempool rejects is admitted, diffused, and packed.
4. **AR2-03** — `requireMinUtxo` sizes the *wire* form; the node sizes the *canonical* re-serialization
   (the mirror-image of the `requireValueSize` fix that exists one function away): a false-reject
   window on non-canonically-encoded outputs, reject-valid → chain-split class.
5. **AR2-05** — there is no PLC-version availability gate: a script declaring `2.0.0` or `999.0.0`
   decodes and evaluates in bean; upstream rejects at deserialisation per (language, PV) table.
6. **AR2-06** — the CEK accepts delayed values as strict builtin arguments and as functions
   (`forceToConst`/`applyFunToArg` leniency), reopening the just-fixed -06 divergence by wrapping the
   scrutinee in `delay`.
7. **AR2-07** — the BLS builtins accept raw bytestring constants where upstream requires tagged
   G1/G2/MlResult constants (and `scalarMul` lacks the 512-byte scalar bound) — reachable by any
   crafted PlutusV3 script at PV9+, per bean's own availability table.

Twenty-two Medium findings and ~30 Lows. The Mediums include one **refutation of a claimed
remediation** (the -20 fd fix is defeated by the sidecar identity walk that opens and caches a
FileChannel per retained segment on every store open) and one **half-delivered remediation** (the -17
conviction counter is written by both production sites and read by nothing — no metric, no log
rendering).

**Remediation re-verification of the 2026-08-18 report:** of its 42 numbered findings' claimed
closures at HEAD, 31 hold, 3 are partial with named residuals, 1 is refuted (-20), 1 is half-delivered
(-17), and the owner-gated items (-09) remain owner-gated with a client-side-only last line of
defense. One closed High (-04) has been *reopened by later work in spirit*: the #204 membership rules
enforce against exactly the population the -04 remediation documented as unusable — that is AR2-01.

The most consequential pattern this pass: **remediation commits are where the new risk lives.** Three
of the seven Highs (AR2-01 via the #204 withdrawal work, AR2-04 via the forge rework, AR2-06 as the
known-but-deferred half of -06) and five of the Mediums (BYD-1, NDK-3, STO-1, TXS-1/2, GOV-2) are in
or directly around code written to close prior findings.

## Findings summary

| ID | Severity | Area | One-line |
|----|----------|------|----------|
| AR2-01 | High | ledger state/bootstrap | Delegation-only `registeredStake` seed vs enforced membership rules → false-reject chain-valid withdrawals/proposals; follow wedge + admission divergence |
| AR2-02 | High | Conway admission | Collateral rule family absent at admission (`requireCollateralInputs` = count cap only) → accept-invalid, diffused, forgeable |
| AR2-03 | High | Conway admission | min-UTxO sized from wire bytes, node sizes canonical → reject-valid window (chain-split class, narrow) |
| AR2-04 | High | forge | No validity-interval re-check at the forging slot → invalid forged block after a quiet TTL window |
| AR2-05 | High | Plutus decode | No PLC-version availability gate (+ `(int)` version-component wrap) → node-rejected scripts evaluate |
| AR2-06 | High | Plutus CEK | Delayed values accepted as strict args and as functions → -06 reopened via `(delay …)` wrapping |
| AR2-07 | High | Plutus BLS | Bytestrings accepted for G1/G2/MlResult; `scalarMul` missing 512-byte bound; live at PV9+ V3 |
| AR2-08 | Medium | storage | -20 refuted: sidecar identity walk opens+caches one FileChannel per retained segment per store open (EMFILE crash-loop) |
| AR2-09 | Medium | consensus ingress | Malformed ocert `hotKesVKey` length throws from header crypto: ban-bypass reconnect churn (multi-peer), persistent η-poisoning (single-peer) |
| AR2-10 | Medium | governance | Expiry/term comparisons use the entering epoch where upstream uses the completed epoch — proposals/DReps/committee expire one boundary early |
| AR2-11 | Medium | replay seam | HF PPU drop is one bucket too aggressive (drops effective-at-C, which upstream adopts); the amed09 regression pins the wrong side |
| AR2-12 | Medium | txsub2 | -17 half-delivered: conviction counter is write-only (no metric, no rendering); conviction indistinguishable from churn |
| AR2-13 | Medium | txsub2 | Peer-relative conviction arm has no process-wide rate limit and is unrecoverable on inbound links; one malicious feeder can strip N quiet peers |
| AR2-14 | Medium | txsub2 | `OwnerCallbackFailure` swallowed with no log at all — a persistent owner-side fault kills ingest on every peer, silently |
| AR2-15 | Medium | network | Outbound N2N handshake has no total deadline (client-side mirror of -03); from-genesis first `openHeader` unwrapped → one bad candidate stalls sync startup |
| AR2-16 | Medium | relay (latent) | PROXY v2 header parsed before the handshake deadline with an uncapped u16 length — pre-auth slot hold ≈ 7.5 days/connection once `expectProxyHeader` is ever enabled |
| AR2-17 | Medium | leios | EB retention is count-bounded, not byte-bounded: ~1024 × 16 MiB closures vs `-Xmx3g` on the CIP-wire follow path |
| AR2-18 | Medium | leios | -32 residual: Gate B memo invalidated by *announce* slot but verdicts computed at *certify* slot — stale-memo park-bypass for reorgs inside the window |
| AR2-19 | Medium | Dijkstra | -28 residual: parent withdrawal validated but never sequenced into the accounts-pass overlay → two closure txs can double-drain one account (ENFORCE folds an invalid EB) |
| AR2-20 | Medium | ledger state | POOLREAP refunds misroute to the treasury for registered-but-undelegated reward credentials (same seed as AR2-01) |
| AR2-21 | Medium | Conway follow | `applyInvalid` enforces the collateral rules unconditionally; upstream gates on non-empty redeemers → false reject of ledger-valid `is_valid=false` blocks |
| AR2-22 | Medium | governance | No `reorderActions` priority sort — with ≥2 concurrently ratifiable actions bean can enact a different set than the network |
| AR2-23 | Medium | CBOR decode | Set-tag-258 rule enforced in `ConwayTx` but not in the `Governance`/`DelegationCerts` copies → governance admission path accepts tags the node rejects |
| AR2-24 | Medium | Plutus Data | -42 guards cover only arrays: definite maps and indefinite lists silently truncate; `0x5b FFFF…FFFF` decodes as an empty map |
| AR2-25 | Medium | Plutus Data | `con data` constants never validated: >64-byte bytestring/integer limbs, tag-102 beyond Word64, trailing bytes — all accepted at eval |
| AR2-26 | Medium | Plutus wiring | Mempool/dry-run phase-2 paths still keyed to the PV11 constant (incomplete -41 threading): gate no-op + wrong cost variant on pre-PV11 nets |
| AR2-27 | Medium | CI | No `push` trigger: post-merge and direct-to-master pushes execute zero tests |
| AR2-28 | Medium | CI | Workflow is structurally red on GitHub-hosted runners (no nix/gitleaks); the gate's existence hinges on an unrecorded self-hosted runner |
| AR2-29 | Medium | hygiene | The unrotated PoolTool key's push gate is client-side only (`--no-verify`, absent hooks, `BEAN_ALLOW_SECRET_PUSH`, `--not --remotes` edge) |
| AR2-30 | Medium | CI | `integrationTest` (68 files incl. devnet e2e) is attached to no target — the -10 closure covers unit+property only |
| AR2-31… | Low | all | ~30 Low findings, compacted below |

## High findings

### AR2-01 — the registration-membership rules are enforced against a bootstrap-incomplete population (merged CONWAY-1/NAC-1; found independently by two reviewers; lead-verified end-to-end)

- Seed side (lead-verified): `SnapshotLedgerStateFactory.java:217-226` decodes the **full** DState
  accounts map but keeps only delegated credentials — `if (account.poolDelegation() != null)
  delegations.put(...)` — then `LedgerState.seedDelegations` (LedgerState.java:1445-1447) does
  `registeredStake.addAll(delegationsByCredential.keySet())`, and this is the **only** bootstrap
  writer of `registeredStake` (writer sweep: cert folding :442, checkpoint restore :2308-2309). The
  accounting seed (`LedgerAccountingSnapshotSeed.java:82-91`) has the identical filter.
- Enforcement side (lead-verified): `requireWithdrawalsDrainAccounts`
  (LedgerValidator.java:1821-1877) throws `WithdrawalsMissingAccounts` when
  `!accounts.isRegistered(credential)`; `Accounts.isRegistered` is `registeredBalances.containsKey`
  (RewardAccountView.java:124-126), and `LedgerState.lookup` (LedgerState.java:1604-1617) resolves a
  credential into that map **only if `registeredStake.contains(c)`** (:1612) while adding it to
  `queried` unconditionally (:1611) — so the `covers` guard passes and the membership verdict fires.
  The second enforced arm is `ProposalReturnAccountDoesNotExist` (LedgerValidator.java:1093-1099).
  Both run on the block path (:559, :564 — before `spendAndProduce`) and the mempool admission path
  (:1257); `enforceValidation` defaults **true** (NodeConfig.java:292).
- The population is real: `readAccounts` explicitly handles `pool = null` because snapshots carry it;
  bean's own #156 (`clearDelegationsTo`, citing upstream POOLREAP) *manufactures*
  registered-undelegated credentials at every pool retirement, and they persist in every later
  snapshot. A credential registered before the snapshot point but never delegated can never re-enter
  the set (re-registering a registered credential is itself invalid).
- Impact: (a) default-enforce `--target` follow wedges permanently on a chain-valid block (throw →
  reconnect → re-fetch same block → throw); (b) reorg branches containing such txs are refused
  (`Prepared.invalid()`); (c) mempool and N2C local submit reject chain-valid txs (no diffusion, no
  forge); (d) N2C `GetFilteredDelegationsAndRewards`/`GetStakeDelegDeposits` replies drop the accounts;
  (e) the checkpoint codec serialises `registeredStake` verbatim, so restarts carry the hole.
  Multi-peer body validation doesn't invoke `BlockValidator` — which is why the 2026-08-12 mainnet
  deploy didn't wedge — but the `--target`, reorg, mempool, and N2C surfaces are all exposed.
- This is precisely the population the **-04 remediation documented as unusable for membership**
  ("enforcing them on that state would reject chain-valid transactions… a chain split",
  LedgerValidator.java:1922-1931) — the #204 withdrawal-drain work later enforced against it without
  revisiting that decision. The pool side of the same seed got the exact fix (`seedPoolVrfKeys` loads
  the full map, "a pool registered with zero stake… is absent from nesPd", LedgerState.java:1200-1212);
  the credential side did not.
- Fix shape: seed registration membership from the full accounts map keySet (the data is already
  decoded), in both `SnapshotLedgerStateFactory.build` and `LedgerAccountingSnapshotSeed.fromSnapshot`;
  regression with a registered-but-undelegated fixture account and a valid withdrawal. This also
  closes AR2-20.

### AR2-02 — the collateral rule family is missing on the admission path (lead-verified)

- `applyTransaction` (mempool admission, LedgerValidator.java:1249-1283) runs
  `requireCollateralInputs` — which is a **count cap only** (LedgerValidator.java:904-918,
  `TooManyCollateralInputs`). The full family — non-empty collateral, vkey-only collateral inputs,
  ada-only net balance, `balance×100 ≥ collateralPercentage×fee`, declared-total match, collateral
  inputs in the BadInputs set — lives exclusively in `applyInvalid` (LedgerValidator.java:633-756),
  reachable only for chain-invalid txs inside followed blocks. Upstream `feesOK` Part 2
  (Babbage/Rules/Utxo.hs:195-206 at a2d242d3b) runs `validateTotalCollateral` for **every tx with
  non-null redeemers regardless of `is_valid`**. `Transaction.readInputs()` excludes collateral
  inputs, so their existence is unchecked at admission too. The mempool's `is_valid=false` refusal is
  itself `scriptPlanEnforce`-gated (Mempool.java:1306-1311), and nothing covers `is_valid=true`.
- Impact: trivially crafted peer tx (plutus redeemer + no/script-locked/short collateral, or a bogus
  total-collateral field) → node mempool rejects, bean admits and diffuses; `retainForgeable` packs
  it, so bean's own forged block is network-invalid. Same impact shape as the prior -04 (accept-
  invalid at mempool/forge).
- Fix shape: run the `applyInvalid` collateral checks (minus its unconditional `NoCollateralInputs`
  throw — see AR2-21) for every redeemers-bearing candidate at admission; add collateral inputs to
  the BadInputsUTxO set.

### AR2-03 — `requireMinUtxo` charges the wire form; the node charges canonical re-serialization (lead-verified)

- `requireMinUtxo` (LedgerValidator.java:835-857) computes `pparams.minUtxo(output.serializedSize())`
  where `serializedSize` is the **transmitted byte length**. Upstream sizes outputs via
  `mkSized = BSL.length (serialize …)` — the canonical form (Conway/TxBody.hs; cardano-ledger-binary
  Sized.hs). The adjacent `requireValueSize` (:859-897) fixed the identical wire-vs-canonical issue
  for `maxValueSize` in the *safe* direction (wire ≥ canonical, so re-encode only when the wire form
  is over) — its own javadoc states the asymmetry — but min-UTxO, where the inequality runs the
  **unsafe** way (bean's minimum becomes strictly larger), got no such treatment.
- Non-canonical encodings the node accepts are documented in-repo (`[coin,{}]` value form noted in
  `decodeValue`, ConwayOutputCodec.java:310-316; also non-minimal integer heads, indefinite
  containers). An output whose coin lands in `[nodeMin, beanMin)` — ~3 × coinsPerUtxoByte for the
  value-form inflation, unbounded padding for deliberate encodings — false-rejects: mempool refuses a
  tx the node admits; a followed block containing it throws under default enforce → chain split.
- Fix shape: mirror `requireValueSize` — when `coin < minUtxo(wireSize)`, re-encode canonically
  (MaryValueEncoder + address/datum/script_ref re-encode) and compare against the canonical size
  before rejecting.

### AR2-04 — the forge path packs transactions without re-checking the validity interval at the forging slot (lead-verified)

- `requireValidityInterval` runs at admission against `effectiveSlot()` (Mempool.java:2812) and at
  `revalidate` (:2085). `revalidate`'s only production callers are adoption events
  (NodeFollower.java:1155,1342; MempoolPruneBlockSink.java:396); `setCurrentSlot` (:1723-1724)
  advances the clock and prunes nothing; there is no timer sweep. The forge path —
  `productionForgeBodySupplier` → `packForForgeRechecked` → `retainForgeable` (checks withdrawals,
  mempool-producer inputs, parent state — no interval) → `BlockPacker` → `ForgeLoop.forgeSlot` —
  never consults the interval (grep for `requireValidityInterval|invalid_hereafter|ValidityInterval`
  across `consensus/ForgeLoop.java` and `node-app/forge/`: zero hits). The block-side rule
  (LedgerValidator.java:1218-1245) makes a block whose slot ≥ `invalid_hereafter` invalid.
- Trigger: a tx admitted with short remaining TTL, no block adopted between admission and expiry
  (revalidate never runs), and bean leading a slot after expiry — an adversary can time short-TTL
  submissions against bean's public leadership schedule and retry. Every stock node rejects the
  block; bean folds its own block byte-exact (no self phase-1 validation), so on a bean-followed net
  the divergence lands silently.
- Fix shape: one pass in `productionForgeBodySupplier`/`retainForgeable` taking the forge slot and
  dropping packed txs whose interval doesn't contain it (and/or a wall-clock expiry sweep before
  packing).

### AR2-05 — no PLC-version availability gate (lead-verified)

- `decodeProgram` (UplcFlatDecoder.java:102-114) decodes the version triple and uses it **only** for
  the Constr/Case sums-of-products gate (`supportsSumsOfProducts`, :152-162 — itself a hard-won fix
  whose comment states "cardano-node rejects it at script deserialization"). Nothing checks the
  triple against upstream's per-(language, PV) `plcVersionsAvailableIn` membership
  (plutus `Eval.hs:118-121` at the pinned 252301cbb7; table `plcVersionsIntroducedIn`:
  V1={1.0.0@5, 1.1.0@11}, V2={1.0.0@7, 1.1.0@11}, V3={1.0.0, 1.1.0@9}). A script declaring
  `2.0.0`, `0.0.0`, or `999.0.0` — rejected upstream at every PV — decodes and evaluates in bean;
  a V1/V2 `1.1.0` script on a pre-PV11 chain is additionally granted Constr/Case. Bonus:
  `decodeVersion` narrows each component with `(int)`, so `4294967297.1.0` wraps to major 1 and
  flips the Constr/Case gate.
- Impact: verdict divergence on mempool admission/forging for crafted scripts — the same class and
  attacker control as the just-fixed -05 gate. Fix shape: decode-time membership check against a
  vendored `plcVersionsAvailableIn` table (the provenance discipline `BuiltinAvailability` already
  uses), plus a range check before the int cast.

### AR2-06 — delayed values are accepted as strict builtin arguments and as functions (lead-verified)

- `forceToConst` (CekMachine.java:897-913): `CekValue.Delayed(UplcAst.Term.Constant(var c), …)` →
  returns the constant silently, and an **arbitrary** delayed thunk is force-evaluated by re-entering
  `run` (:901-910). This feeds every strict builtin argument (:789-797) and the choice-builtin
  scrutineers (:737,750,760). `applyFunToArg` (:582-600): applying a `Delayed` whose body is a lambda
  beta-reduces; otherwise evaluates then applies.
- Upstream at the pinned rev: `asConstant (VCon val) = pure val; asConstant _ = throwError …`
  (Cek/Internal.hs:711-713) — a VDelay strict argument fails unlifting; `applyEvaluate` on VDelay is
  `NonFunctionalApplicationMachineError` (:986-998). So `[(force chooseUnit) (delay (con unit ())) …]`,
  `[(builtin addInteger) (delay (con integer 5)) (con integer 6)]`, and `[(delay (lam x x)) (con
  integer 1)]` all error upstream and succeed in bean — invalid-script-accepted at every protocol
  version.
- This is the deferred half of -06: the prior review noted the `Delayed(Constant)` unwrap as
  "enshrined by an in-tree regression, so verify against the node before changing that one" (the U-6
  stack-safety test `chooseUnitReentryChain` asserts the lenient shape). The second pass extends it
  (arbitrary thunk forcing; function application) and grades it High on the upstream citations.
  Fix shape: `forceToConst` yields only for `Con`; throw on `Delayed` like the sibling choice
  builtins; `applyFunToArg` errors on `Delayed` non-lambda *and* lambda (upstream rejects both);
  update the U-6 regression (only its "5000-deep evaluates" arm depends on the leniency — the
  fail-closed arm survives).

### AR2-07 — BLS builtins accept bytestrings where upstream requires tagged constants (merged CRYPTO-3/PLU-3; lead-verified)

- `g1Elem`/`g2Elem`/`getBlsG1Element` (BuiltinBls.java:127-152), `constG1`/`constG2` (:260-272) and
  `mlResultBytes` (:274-280) all accept a `ByteStringValue` in place of the tagged
  `Bls12_381_G1/G2_Element`/`MlResult` constants. Upstream unlifts through the tagged uni types — a
  bytestring is a `geq` mismatch → evaluation failure. Additionally `blsG1/G2ScalarMul` (:52-56,
  :96-100) lack the 512-byte scalar bound (upstream `msmScalarOutOfBounds`,
  Crypto/BLS12_381/G1.hs:111-114) — bean's `scalarLE` reduces mod r, so out-of-bound scalars succeed.
- Adjudication: the crypto reviewer graded this Low on a "BLS not live yet" premise; the repo's own
  `builtins-introduced-in.txt` (rows 54-66) shows the BLS family available to **PlutusV3 from PV9**
  (columns 11/11/9), so any crafted V3 script reaches it on a PV9+ network today. Merged and graded
  High with the -05/-06 class. The leniency's stated motive is bean's own literal parsing
  (Builtins.java:497-505) — a bean-internal workaround leaking into verdict semantics.
- Fix shape: accept only the tagged constants on the eval path (fix the list-of-G2 literal decoding
  in the parser instead); add the scalarMul bound.

## Medium findings (verified detail; lead spot-verified where noted)

**AR2-08 (STO-1, lead-verified) — the -20 fd remediation is refuted at the store level.**
`loadIndex` (ImmutableDb.java:882-895) constructs a `Segment` per sidecar entry and calls
`seg.openIdentityCursor()`, whose first act is `channel().size()` (Segment.java:238-247) — and
`channel()` opens **and caches** the FileChannel (Segment.java:140-161). `IdentityCursor.close()`
releases only the mmap arena (:323-326). The scan path is identical (`openAndScanSegments` →
`channel().size()`). So every successful store open holds one descriptor per retained segment for
the store's lifetime — the exact EMFILE crash-loop -20 claimed to close (archival
`RetentionPolicy.none()`, macOS soft limit 256 ≈ 128 GiB). The pinning test only asserted laziness of
a bare `Segment` construction, never a store open with a sidecar. Fix: release channels of
non-active segments after verification (a `releaseChannel()` under the existing `channel()`
discipline, gated on `inflight == 0`); add a store-level fd test.

**AR2-09 (CMX-1, lead-verified) — a malformed ocert field length raises out of the header crypto.**
`OperationalCert`'s compact constructor throws `IllegalArgumentException` when
`hotKesVKey.length != 32` (OperationalCert.java:40-45); `HeaderValidator.verify` constructs it from
unvalidated wire bytes (HeaderValidator.java:123-124) — `decodeHeader` does no length checks and the
network decode (`BlockHeader.java:291`) skips the ocert. Every other crypto input is length-guarded
to a `false` verdict. Multi-peer: the exception bypasses `failOpenOrBan` (no ban entry) and unwinds
to the reconnect catch — a malicious registered peer loops forever at backoff rate. Single-peer
(`--target`): `HeaderMonitor.check` ticks the epoch nonce **before** crypto (:422-426 vs :551) with
no undo on the exception path, and the monitor survives reconnects — one malformed header leaves η
permanently skewed (forging halts via the null `forEpoch` view; fail-closed, until restart). Fix:
length-check in `decodeHeader` returning empty and/or catch→false around the crypto chain; restore
pre-tick state on throw.

**AR2-10 (GOV-1) — expiry/term comparisons use the entering epoch where upstream uses the completed
epoch.** `LedgerAccountingGovernanceState` passes `completedEpoch + 1` (the entering epoch) into
`enact`/`inputs` (:382, :575), consumed by `drepExpired` (`epoch > expiry`, :642-645), committee
terms (`epoch <= termEpoch`, :603-607), `RatifyRules.isExpired` (`<`, fed from RatifyLoop.java:160),
and `refundExpiredProposalDeposits` (LedgerState.java:1789/1802) — while upstream's RATIFY env is
`reCurrentEpoch = E − 1` (Epoch.hs; identical in both trees read). Writers use upstream's convention
(`tabledExpiry = currentEpoch + lifetime`), so there is no compensating shift: an action reaching
quorum by end of epoch E−1 with `expiresAfter == E−1` is **ratified by upstream and dropped as
expired by bean** at the same boundary; DRep stake and committee votes expire one boundary early
likewise. Accounting/replay seam unconditional; live mode HE-B1-gated. Fix: pass the completed epoch
at the three comparison sites.

**AR2-11 (GOV-2, code side lead-verified) — the HF PPU drop discards the update effective *at* the
fork, which upstream adopts.** `GenesisStakingReplay.java:521-522` drops `adopted.getKey() >=
conwayFirstEpoch` where the key is the **effective** epoch (`te + 1`). Upstream drops only what is
still pending at translation; a quorum PPU with `te = C−1` is materialised as `futurePParams`
(Ppup.hs:190-194, Newpp.hs:103), solidified at the slot of no return (Tick.hs:155), **carried** by
Translation (:169,173 — the very citation the fix's comment quotes), and adopted by Conway's first
boundary. Bean's `>=` drops effective ≥ C, i.e. `te ≥ C−1` — one bucket too many. The bootstrap-
parameter delivery mechanism is exactly this shape. The amed09 regression
(Regression_amed09_preconway_ppu_adoption_boundary.java:207-230) asserts a te=1/effective=2 update is
dropped at conwayFirstEpoch=2 — pinning the wrong behaviour. Fix: `> conwayFirstEpoch`, flip the
test's expectation (or move the fixture's fork to epoch 3 and keep an adopt case at effective == C).

**AR2-12 (TXS-1) — the -17 conviction counter is write-only.** Both production sites construct the
5-arg responder with `TxIngestActivity.shared()::recordConviction` (RelayServer.java:811-823,
N2nResponders.java:162-172), and `run()` invokes `onDead` only on the `IngestWedged` catch — but
`convictedSessions()` has zero callers, `Totals` omits it (TxIngestActivity.java:262-267), and
`MetricsServer.txIngest` renders live/closed/offers/txids only. An operator scraping `/metrics`
cannot distinguish a conviction from an ordinary hangup — the exact capability the remediation
claims. Fix: add `convicted` to `Totals`, render `…sessions_convicted_total`, assert `convicted ≤
closed`.

**AR2-13 (TXS-2) — the peer-relative conviction arm has no rate limit and is unrecoverable on
inbound links.** The staggering -03 added exists only on the hardIdle branch
(TxSubmission2Server.java:379-381); the peer-relative branch (:370-374) fires on `idle ≥
peerRelativeIdleNanos && anotherSessionFedWithin(...)` with no claim/cooldown. One malicious peer
trickling valid txs keeps `anotherSessionFedWithin` permanently true; all N ever-fed quiet sessions
are convicted within one poll slice — permanently (the responder ends, the provider holds agency
parked on our last blocking request, `startNonFatalResponder` keeps the bearer alive, and a stock
peer that dialed us never re-initiates its provider role). Do **not** auto-restart: a fresh responder
misreads the stale buffered `ReplyTxIds` as a missing `MsgInit` and slanders the peer (:425-429).
Fix: route the peer-relative arm through a process-wide cooldown; role-aware `onDead`.

**AR2-14 (TXS-3) — `OwnerCallbackFailure` is swallowed with no log.** TxSubmission2Server.java
:315-316 catches it with a comment only. A persistent owner-side fault (mempool bug class) ends
ingest on every peer sequentially with zero attribution — the "nothing on the node said so" shape of
the 50.5 h incident. Fix: one stderr line, explicitly not peer-attributed.

**AR2-15 (NWP-1) — outbound N2N handshake has no total deadline.** `HandshakeClient.negotiate`
(HandshakeClient.java:89) receives untimed; the dial set is remote-influenceable (bootstraps,
on-chain relays, PeerSharing gossip). The from-genesis header stream is single-threaded and its
first `openHeader` (FromGenesisSync.java:272) is outside `withDeadline` — one bad first candidate
stalls sync startup. The N2C client already shows the fix (`negotiateInterruptibly`,
NodeToClientSession.java:207-254). Port it.

**AR2-16 (NWP-2, latent) — PROXY v2 header parsing precedes and defeats the handshake deadline.**
`ProxyProtocolHeader` v2 reads an uncapped u16 `len` (`new byte[len]`) with no total deadline, before
the 30 s deadline is armed (RelayServer.java:700-719 vs :744), under a 10 s per-read timeout:
`len=65535` dribbled at 1 byte/9.9 s holds a pre-auth slot ~7.5 days; the per-IP cap is waived on
`expectProxyHeader` listeners. No production caller enables it today (verified) — shipped public API
built for #96. Fix: validate `len` ≤ family max (≤36) before reading; wrap the parse in the deadline.

**AR2-17 (NDK-2) — EB retention is count-bounded, not byte-bounded.** `ebTxsByHash`
(`BoundedEbMap<List<byte[]>>`, LeiosProducerService.java:263) retains up to 1024 closures with a
16 MiB per-message mux ceiling and 65 536-item lists — ~16 GiB worst case vs `-Xmx3g`; `ebFetched`
also `List.copyOf`s each closure (:999). The -08 fix closed the honest leak and hash-minting; the
per-entry amplifier survives on the CIP-wire path. Fix: total-retained-bytes budget in `BoundedEbMap`.

**AR2-18 (NDK-3) — Gate B memo invalidation compares against the announce slot, verdicts compute at
the certify slot.** `LeiosEbValidatingGate.rollbackTo` (:432-434) drops entries with `announceSlot >=
slot`; the verdict is computed at the CertRB apply slot (≥ announce + 10). A rollback into the
announce→certify window unwinds the fold and reuse marks but keeps the memo; fork B's certifying
CertRB hits it and folds without re-validation — the -32 park-bypass, narrowed to in-window reorgs.
The pinning test's own invariant ("a verdict below the rollback point still holds") is the gap.
Fix: store the certify slot in the memo value (as `LeiosEbReuseSet` keys marks by `certRbSlot`).

**AR2-19 (BYD-1) — the -28 parent-drain validation never sequences into the accounts-pass overlay.**
`validateWithSubTransactions` checks the parent drain against the pass-entry snapshot but never
records it (`applyValidated` is invoked only from the two `applyTransaction` methods,
LedgerValidator.java:433-437/:569/:1281; `LedgerHandleTxApplier.apply` (:184-226) likewise). EB
closure tx1 (hierarchy) drains account X to 0 and passes; tx2 drains X again and also passes —
upstream's sequential fold makes the whole EB invalid. Attacker = EB content (the Leios producer the
gate exists to police); ENFORCE folds a chain-invalid EB; MONITOR diverges telemetry. Exactly the
hole `beginAccountsPass`'s overlay exists to prevent, reopened for hierarchy-shaped first drains by
the -28 commit. Fix: fold `applyValidated(parentConwayProjection)` into the pinned overlay at
`LedgerHandleTxApplier.apply` (parent-only — upstream discards sub cert effects).

**AR2-20 (NAC-2, mechanism lead-verified) — POOLREAP refunds misroute to the treasury for
undelegated-but-registered reward credentials.** `reapRetiredPools` (LedgerState.java:587-598):
`if (registeredStake.contains(rewardCred)) mergeReward(...) else treasury += poolDeposit` —
"unclaimed" decided by the same delegated-only membership. A retiring pool whose operator reward
account lost its delegation gets its 500 ADA paid to the treasury: monotone reward/treasury
divergence on the fold/replay path. Fixed for free by AR2-01's seed fix.

**AR2-21 (CONWAY-4) — `applyInvalid` enforces the collateral rules unconditionally; upstream gates on
non-empty redeemers.** bean throws `NoCollateralInputs` for empty collateral on any `is_valid=false`
tx (LedgerValidator.java:636-641) and runs the ratio/ada-only/total checks unconditionally
(:678-747); upstream runs all of it only `unless (nullRedeemers …)` (Babbage Utxo.hs:203-205). A
null-redeemer `is_valid=false` tx with no/short collateral is ledger-valid and node-admissible; bean
rejects the followed block containing it. Two adjacent safe-direction deviations noted: ratio
compared against `minFee` rather than the declared fee; declared-total equality skipped for
`total==0`. Fix: gate the block on `redeemers.isEmpty()`.

**AR2-22 (GOV-3) — no `reorderActions`: bean ratifies in tabling order; upstream stable-sorts by
action priority first.** GovernanceEnactment.java:94-124 builds the list in `tabledProposals()`
order; upstream applies `sortOn actionPriority` in both trees read (Ratify.hs:312; DRepPulser.hs:374
at the pinned rev). With ≥2 concurrently ratifiable actions tabled out of priority order, upstream
enacts the delaying higher-priority action first and defers the rest; bean can enact both — a
different enacted set and served pparams from the same chain. Prior reviews recorded this as a
"documented approximation"; it alters outcomes, not just order. Fix: one stable sort before
`RatifyLoop.ratify`.

**AR2-23 (CBOR-1) — the set-tag-258 rule is enforced in `ConwayTx` but not in the `Governance`/
`DelegationCerts` copies.** `Governance.forEachItem` (Governance.java:656-667) skips a tag of **any**
value where upstream's `decodeSetTag`/`allowTag setTag` require exactly 258 (and v9 rejects
duplicates in set-typed fields — bean's plain `removed.add(...)` does not). Reachable on the
admission path via tx body key 20 (`proposal_procedures`) and `UpdateCommittee.removed`. The F5 fix
(`requireSetTag258`, ConwayCbor.java:134-139) exists and is applied at 15+ sites — but not to these
private copies. Same class/severity as the prior -11/-12. Fix: route both copies through
`requireSetTag258`; add a seen-set on set-typed fields.

**AR2-24 (PLU-4) — the -42 truncation/wrap guards cover only the array path.** `BuiltinCbor`:
definite-map loop `i < numPairs && pos < cbor.length` exits silently on exhaustion (:594);
`numPairs` has no `< 0` guard — `0x5b FFFFFFFFFFFFFFFF` decodes as an empty map (:585-590);
a truncated indefinite list returns the prefix (:640-653); a Constr with EOF after the tag decodes
as 0 fields (:664-666). Upstream fails all four (`decodeSequenceLenN`, break required). Fix: mirror
the array-path guards.

**AR2-25 (PLU-5) — `con data` constants are never validated (the over-accept half of -42).**
Eval-time decoders accept what upstream's `decodeData` rejects at flat-decode: definite bytestrings
and bignum limbs > 64 bytes, tag-102 indices beyond Word64, trailing bytes after a scalar. Fix: the
decode-time Data validation -42 already scoped; at minimum the 64-byte caps and Word64 tag bound.

**AR2-26 (PLU-6/GOV-6) — the mempool/dry-run phase-2 paths still key to the PV11 constant.**
`Mempool.java:2703,2711`, `LedgerDryRun.java:394`, monitor-only `BlockValidator.java:415` pass
`DEFAULT_PROTOCOL_MAJOR`; only `BlockValidator` got `setEnactedProtocolMajor` (-41). On a pre-PV11
network the A-MED-26 gate is a no-op at the mempool and V1/V2 scripts are costed under variant D
instead of B (budget-marginal false-rejects). Fix: thread the enacted major into `Mempool` exactly as
the block path does.

**AR2-27..30 (TBH-1..4) — the CI closure's edges.** No `push` trigger (`.github/workflows/ci.yml:3-5`
— post-merge/direct pushes run nothing); the workflow is structurally red on hosted runners (the
`tests` job fails preflight without nix; the `policy` job has no preflight and dies on gitleaks) — a
gate one toleration away from decoration; the unrotated key's push gate is a manually-installed local
hook (`scripts/hooks/pre-push`) bypassable by `--no-verify`, absent hooks, `BEAN_ALLOW_SECRET_PUSH`,
and a `--not --remotes` range edge that excludes commits reachable from any other remote; and
`integrationTest` (68 files, devnet e2e) is attached to no target — `check` depends on
`test`+`propertyTest` only. Fixes: add `push: [master]`; preflight the policy job and record the
runner expectation; a server-side control or rotation for the key; a CI job (or `check` dependsOn)
for `integrationTest`.

## Low findings (compact)

**crypto**: the -33 refutation's regression is vacuous (both assertions pass under the original
finding's scenario; the refutation rests — correctly — on the C source alone) and the 2026-08-18
report contradicts itself about -33 (detail section live, tables REFUTED); `MithrilBlsVerifier`
lacks the identity rejection `BlsVote` applies (degenerate-pairing outcome undetermined statically);
`verifyLeiosPop` NPE-on-null latent; unwiped native secret buffers in `blstKeygen`/`SodiumBip32`
where `SodiumVrf` wipes.

**cbor**: indefinite-length text validates UTF-8 on the concatenation, so chunks split mid-character
are accepted (cborg validates per chunk); uint64-max declared body fields alias the `-1` "absent"
sentinel for keys 3/8/21 (thin — semantics identical or node-rejected anyway).

**consensus/mux**: the underflow safety net re-enters the decoder once per extra top-level item
(bounded, unreachable for all live single-item codecs); no aggregate ingress accounting across a
bearer's channels (~91 MB/connection, 1:1 with wire bytes); `readUInt` ≥2^63 wrap and live-σ
hex-encode remain as previously recorded.

**network**: steady-state 300 s per-read slot parking (documented residual); BlockFetch responder
preflight is a repeatable disk-read amplifier (bounded per request); the raw N2C `negotiate`
primitive still validates nothing (production caller validates — footgun only); KeepAlive arity
ignoring; BlockFetch per-fetch caps multiply (no aggregate); handshake-timeout exceptions tallied as
`OVERSIZED_FRAME` in the violation log.

**storage**: `EbTxStore.close()` unsynchronized vs `put`/`pruneBelow`; `VolatileDb` negative block
numbers, no integrity, no on-disk torn-tail truncate (demo-path only); NOFOLLOW inconsistent on
`ImmutableDb.writeIndex`/`EbTxStore`/`VolatileDb` temp files.

**txsub2**: never-fed sessions permanently saturate the idle-alert surfaces (`max idle_seconds`,
120 s stall warning) — alert fatigue masking real wedges; capture-registry sharing latent with
permanently-enlarged blast radius (one-line fix: private `TxIngestActivity` at the capture call
site); a false comment claims MUX-W2 closes the mux on responder exit (both production sites are
mux-preserving by design).

**node-app/forge**: the shutdown hook closes stores without joining the daemon producer
(pre-existing; torn tails now heal via -07); mithril keystore tmp briefly world-readable with a
predictable name; the two-volatile forge-gate skew (self-correcting, prior Low).

**governance/replay**: checkpoint restore scrambles the served GetProposals order for
post-snapshot proposals (the -24 fix covered the tabled map only — `readMetaMap` builds a HashMap,
`postSnapshotProposalIds` serves hash order); DRep expiry ignores dormant epochs; enacted-withdrawal
`withdrawalCanWithdraw` guard absent (needs an already-diverged treasury to matter); `classifyData`
rejects 4/8-byte tag encodings upstream accepts (false-reject mirror of the ai=27 fix); `constrData`
rejects negative tags under non-ensurable V1/V2 variants; force-after-args for trailing-type-arg
builtins rejected (hand-crafted-only); CONWAY-5 conservation NPE on unresolvable forge-path inputs
(should be `ValidationException`); CONWAY-6 min-fee omits the `is_valid` byte (44-ada under-charge
window).

**byron/dijkstra**: duplicate-key strictness still inconsistent (guards set, nested maps 24/26);
ByronObft tautology/overflow and genesis-UTxO hardcoding latent as previously recorded.

**tests/hygiene**: the UUID-credential rule's keyword list misses `token:`/`bearer` contexts; owner
infrastructure (relay IPs, WireGuard topology, 67 `zw3rk` references) remains in tracked `lode/`
pending the planned publication scrub; the evidence gate can't see vacuous passes (count-based by
design — optional per-suite baseline manifest).

## Remediation re-verification — 2026-08-18 report's claims at HEAD

| Prior ID | Verdict | Evidence / residual |
|---|---|---|
| -01 slot bound | **Holds** | All three paths bound **before** `tickTo`; reference-relative advance bound makes clock skew irrelevant (`HeaderSlotBound.java:68-113`); violation → ban/fail-open, never a wedge |
| -02 mux re-decode | **Holds** | Incremental framing verified on header-split, indefinite, garbage-boundary cases; grammar parity diffed against the pre-fix scanner; depth gate equalised to `CborReader`'s |
| -03 handshake deadline | **Holds (server leg)** | Absolute monotonic deadline re-armed across partials; writes covered by the mux write watchdog (two mechanisms, both bounded). Client leg missing → **AR2-15** |
| -04 declared deposits | **Holds**; reopened in spirit | Tx-provable subset correct and wired on both paths. But #204 membership rules now enforce against the population -04 documented as unusable → **AR2-01** |
| -05 builtin gate | **Holds** | Both `Phase2Validator` sites gated with the real language; PV provenance gap on mempool → **AR2-26** |
| -06 chooseData | **Holds; reopened** | Direct non-Data scrutinee throws. Delay-wrapping path survives → **AR2-06** |
| -07 torn-tail truncate | **Holds** | Truncate+force on every byte-dropping path; test exercises seal-after-recovery through the strict reopen |
| -08 EB retention | **Holds (count)** | `BoundedEbMap` by construction on every put; far-future-slot pinned. Byte amplifier survives → **AR2-17** |
| -09 PoolTool key | Owner-gated | Push gate is client-side only → **AR2-29**; key still recoverable from ≥6 commits |
| -10 CI runs tests | **Partial** | PR window only, unit+property only, runner-dependent → **AR2-27/28/30** |
| -11 datum_option | **Holds** | Closed union + arity + hash length |
| -12 ref-script fee | **Holds** | Charges actual wire payload; not gameable by node-acceptable txs (trailing-payload forms are node-rejected at decode) |
| -13 corrections | **Verified** | Strict readers have production callers; posture printed at boot; default remains the owner's differential-clearance decision |
| -14 cost-model alloc | **Holds** | Grow-to-fit-data; stale reachability comment (now network-reachable via PPU bytes too — the fix holds there as well) |
| -15 undo-journal failure | **Holds** | Sole production caller re-intersects; over-report edge conservative |
| -16 reply bounds | **Holds (sync API)** | Pipelined surface (`sendRequestNext`/`receiveNext`) untimed by design; node-app watchdogs cover all production callers |
| -17 conviction attribution | **Half-delivered** | Wired, but the counter is write-only → **AR2-12**; no rate limit on the peer-relative arm → **AR2-13**; no-auto-restart decision itself sound (restart would slander the peer) |
| -18 capture registry | **Latent, reconfirmed** | No new capture caller; blast radius grew (convictions now permanent) |
| -19 label javadoc | **Holds** | Javadoc matches code; aggregation pinned |
| -20 lazy descriptors | **REFUTED at store level** | The sidecar identity walk opens+caches a channel per retained segment per open → **AR2-08** |
| -21 bloom | **Holds** | Documented; no new `mightContain` caller |
| -22 daemon producer | **Holds** | `.daemon()`; residual: hook doesn't join the producer |
| -23 frozen pparams | **Holds** | Stated loudly; Byron-prefix refusal intact |
| -24 ratification order | **Holds (tabled map)** | Order genuinely pinned by the regression. Meta map still scrambles served order (Low) |
| -25 poolDeposit markers | **Holds** | Documented at both sites; nothing reads the markers. Membership sibling → **AR2-20** |
| -26 treasury withdrawals | **Holds (accounting seam)** | Matches Enact.hs net semantics incl. unclaimed routing. Live follow seam still doesn't apply them (Low) |
| -27 protocol magic | **Holds** | Right field/path; distinct verdict; test caveat: still varies the expected magic, not the header |
| -28 parent withdrawal | **Holds (validator)** | Sequencing matches the pinned reference exactly. Pass-overlay gap → **AR2-19** |
| -29 conservation carve-out | **Holds** | Inequality sound at the pinned reference; enforcement on every level |
| -30 HF PPU drop | **Off by one** | Window arithmetic right; the drop itself drops one bucket too many → **AR2-11** |
| -31 signer client | **Holds** | Streaming cap (works for chunked too) + `Redirect.NEVER`; sibling aggregator stricter still |
| -32 Gate B memo | **Partial** | Hook fires on every rollback path; announce-vs-certify mismatch survives → **AR2-18** |
| -33 DST refutation | **Holds (substance)** | Independently re-verified against blst's `hash_to_field.c` and plutus `G1.hs`. Pin test vacuous; report self-contradiction (Lows) |
| -38/-40 declared skips | **Hold** | XML-based, fail-closed, selftested. Vacuous-pass blind spot (Low) |
| -39 ArchUnit rewrite | **Holds** | Source scans, non-empty asserted, two-directional manifests |
| -41 enacted PV | **Holds (block path)** | Index-12 skip-based read; restart-on-PV10 refuted. Mempool/dry-run unwired → **AR2-26** |
| -42 Data codec | **Holds (array path)** | Both halves verified incl. the 2^63 guard. Map/List paths open → **AR2-24/25** |

## Adjudicated during cross-validation

- **AR2-01 = CONWAY-1/NAC-1 merged.** Two reviewers reached it independently through different entry
  points (certificate preconditions vs snapshot bootstrap). The lead verified the full chain,
  including the decisive detail that `covers` and `isRegistered` consult different sets — the `queried`
  guard passes while the membership verdict fires.
- **AR2-07 = CRYPTO-3/PLU-3 merged, graded High.** The crypto reviewer's Low rested on "BLS builtins
  not live yet"; the repo's own `builtins-introduced-in.txt` shows V3 availability from PV9. The Low
  premise is defeated by bean's own gate table.
- **GOV-3 graded Medium, not Low/Medium.** Prior passes filed "ratification order is a documented
  approximation"; the delaying-action mechanism means the *enacted set* differs from the network's,
  which is outcome divergence, not presentation.
- **AR2-04 severity note.** The exposure window is one TTL interval with zero adoptions — narrow on
  dense mainnet, routine on testnets and during the exact gaps when a low-stakes pool leads. The
  block-level consequence (invalid block, stock rejection, byte-exact self-fold) justifies High.
- **Not re-raised:** the txid-over-raw-bytes question rejected by the 2026-08-18 adjudication — no
  new evidence emerged; the cbor reviewer re-swept the hashing directions and found them consistent.

## Cleared (per-subsystem highlights of what was hunted and refuted)

- **crypto**: Schnorr accept-set (incl. the x≥p mod-p edge — needs ~2^224 key-grinding plus a
  signature under the reduced point); Secp256k1/Ed25519 fail-closed; KES layout/period/update chain;
  VRF ABI; blst/libsodium fail-loud binding; no secret bytes in logs; no timing compares on secrets.
- **cbor**: mux reassembly slice aliasing (all wire decoders copy immediately); negative-fee wrap;
  body/witness key aliasing; skip desync/depth; duplicate-key policies per era.
- **consensus/mux**: chain-order tiebreaks match `comparePraos` verbatim; blockNo/VRF-tiebreak
  tricks; SDU length vs allocation; protocol allowlist incl. Leios gaps; egress deadlock post-teardown;
  ocert window arithmetic; leader-threshold algebra; fragment monitor deadlock.
- **network**: relay challenge-response replay/reflection (fresh nonces, domain separation, no
  relay-signed reflection); N2N↔N2C confusion; handshake decode bombs; unbounded queues; slot/per-IP
  accounting leaks; ChainSync responder wedge shapes; PeerSharing word bounds.
- **txsub2**: TxIds/body buffering bounds; mux-thread blocking; deadlock; policy-knob degeneracy;
  label cardinality; all four 2026-08-17 fixes re-pinned.
- **storage**: LSM compaction/flush crash windows and recovery state machine; prune vs reader
  retirement; path traversal; index-vs-file cross-check; integer narrowing; publication atomicity.
- **node-app**: config fail-closed; single/multi-peer stall machinery; boot ordering; N2C hardening;
  metrics cardinality; shutdown isolation; snapshot downloader Merkle recheck.
- **forge/leios/mithril**: VRF/leadership/header-hash shapes; mempool serve/forge snapshot races;
  relay push-feed cloning; mithril signer lifecycle and STM verifier fail-closed paths.
- **plutus**: cost-model coverage (101/101, zero-cost fallback dead); MSM semantics and ±2^4095
  bounds exact; budget saturation and charge-then-execute; escape-encoded tags; integer division
  family; serialiseData parity.
- **concurrency-sensitive paths** audited within each scope; no new High/Medium hazards beyond those
  listed (mempool serve/forge races and forge-gate skew specifically re-pinned).
- **hygiene**: `keys/`, `dist/`, `bean-index/`, `bean-wallet/`, `wallet/`, `devnet/`, `sentry-*`,
  `relay-*` and 20+ other untracked working directories verified **not tracked** (git ls-files = 0);
  no private keys or assigned API keys in the tracked tree; gitleaks config digest-pinned both ways.

## Test integrity (delta)

The suite's honest-oracle character stands. The delta this pass: three regressions pin behaviour
this review convicts (amed09 pins AR2-11's wrong side; the U-6 reentry test pins AR2-06's leniency;
the -20 laziness test misses the store-level fd hold), and the -33 pin is vacuous. Each is an
instructive instance of a test pinning *what the code does* rather than *what the network does* —
the repo's own standard.

## Suggested remediation order

1. **AR2-01 + AR2-20** (one seed fix, both close): seed registration from the full accounts map;
   regression with a registered-but-undelegated fixture.
2. **AR2-04**: interval re-check at pack time (cheap, high value).
3. **AR2-02 + AR2-21**: move the collateral family to admission, gated on redeemers.
4. **AR2-03**: canonical sizing for min-UTxO (mirror `requireValueSize`).
5. **Plutus gates**: AR2-05 version table, AR2-06 strict `forceToConst`/`applyFunToArg`, AR2-07
   tagged-constants-only + scalarMul bound, AR2-24/25 the map/list halves.
6. **DoS/liveness batch**: AR2-08 (release channels post-verification), AR2-13/14 (conviction
   cooldown + the one stderr line), AR2-15 (client handshake deadline), AR2-09 (ocert length gate).
7. **Governance off-by-ones**: AR2-10, AR2-11 (+ fix the regression), AR2-22, and the meta-map Low.
8. **CI edges**: AR2-27/28/30 (push trigger, runner preflight, integrationTest job); AR2-29 stays
   owner-gated (rotation is the authoritative fix).

## Coverage

Thirteen subsystem reviews; main-source coverage near-100% for crypto, crypto-ffi-sodium, cbor,
storage, network-mux, txsubmission2, ledger-byron, ledger-dijkstra, node-diagnostics,
node-diffusion, node-observability-api; deep-prioritized for ledger-conway (validation rules in
full via two reviewers; codecs targeted), consensus (all selection/validation classes), network-
protocols (all wire-facing request paths), node-app (726 files split across two reviewers:
follow/sync/bootstrap/config/replay and forge/mempool/leios/mithril/diffusion), plutus-uplc
(decoder/evaluator/costing/builtins in full), tests/build/CI/hygiene (workflows, Makefile, gradle,
nix, scripts, manifests, tracked-content greps). Every High and every remediation refutation was
re-verified in source by the lead; remaining findings carry subagent file:line grounding plus their
stated refutation attempts. Review target was static at `43fa6139d` throughout.
