---
type: Research
title: "Phase-2 live differential — first measurement (2026-06-14)"
---

# Phase-2 live differential — first measurement (2026-06-14)

The M5.5 cross-check, run for real: deploy bean (M5 stage-A byte-exact ScriptContext encoder +
the monitor-only `BlockValidator.phase2Divergences`) on **darwin-1**, follow **Preview**, and log
every block whose phase-2 verdict (bean's `evaluateScripts`) disagrees with the chain's `is_valid`.
This is the data-driven gate that drives the remaining phase-2 work; enforcement stays off until it
is zero.

## Run

- Host `aarch64-darwin-1.lan`, repo at my HEAD (`caaa53a`), `make node NETWORK=preview` following
  from the off-heap snapshot, resuming the overlay from slot 114559151.
- **libsodium boots ✓** — `Ed25519 verification: libsodium (matches cardano-node accept set)`
  (CRY-1 satisfied) — but only with `gradle --no-daemon` (see Operational below).

## Findings (the differential earned its keep — it surfaced what offline tests cannot)

bean processed ~30 blocks before crashing (below), measuring **one** Plutus tx
(`e74f4607…` at slot 114559239). Even that one tx exposed the real top-priority gaps:

1. **Reference scripts are the dominant gap** — `no Plutus script found for redeemer 0` (×10).
   `Phase2Validator.findScript` only searches the **witness-set** scripts; a Conway tx that supplies
   its validator via a **reference input's output** (`reference_script`, extremely common on Conway)
   has no witness script, so bean can't find it. Fix needs **B2** (the resolved output must carry its
   reference script) + `findScript` to resolve a spend/mint script from the reference inputs' outputs.
   This jumps **ahead of the B-stage TxInfo field-shape work** — a blind B1→B5 build would still have
   failed here. (Exactly why we measured first.)

2. **Double-CBOR-wrapped scripts** — `expected LPAREN but found NAME 'Y'` (×1). The witness decoder
   peels one bytestring layer (`readByteString`), but the value still starts with `0x59` (a CBOR
   bytestring header) — the script is **double-wrapped** (matches `onchain-differential.md`: "single-
   and double-wrapped both occur"). `Phase2Validator`'s flat-vs-textual heuristic then mis-routes it
   to the textual parser. Fix: peel remaining CBOR-bytestring wrapper(s) before `UplcFlatDecoder`.
   **The script hash must stay computed over the witness bytes** (what the ledger hashes) — only the
   flat *decode* peels further.

3. **`is_valid=true` but bean INVALID** in every case so far — i.e. bean currently **rejects** real
   valid Plutus txs (because of 1 + 2), never the reverse. Safe (monitor-only), and the failure
   direction confirms enforcement must stay off until these are fixed.

## Blocker for a sustained soak (separate from phase-2)

bean **crashes** the follow on the block at slot 114559769:
`CborException: indefinite-length strings are not supported` (`BlockView.decode` →
`NodeFollower.validateFetchedBlock`). On-chain large byte/text strings are legally chunked
(indefinite-length); bean's CBOR reader rejects them and the exception propagates to `main`. Every
restart re-follows from the overlay point and re-hits this block, so **no sustained soak is possible
until the CBOR reader accepts indefinite-length strings** (decode leniency, cf.
[[conway-decode-leniency]]). This is a `cbor`/`storage`-path robustness fix, not phase-2.

(Also seen, not mine: `[hdrmon] could not decode header for monitoring: expected major type 4 but
found major type 0` — the CONS-1 worktree's `HeaderMonitor`; monitor-only, does not stop the follow.)

## Operational — `make node` libsodium load

The libsodium absolute-path `-D` is dropped by a **reused Gradle daemon**: the `fullNode` task reads
`System.getProperty("cardano.bean.libsodium.path")` against the *daemon's* startup properties, not
the per-invocation `-D`. Fix: `run-node.sh` now runs `gradle --no-daemon` (a node is one long-lived
process; the daemon buys nothing). Verified live on darwin-1.

## Update 2026-06-14 — after M1 + M3 (huge): only reference scripts remain

Redeployed with M1 (indefinite strings) + M3 (peel wrapped scripts). bean now follows **past slot
114559769** (M1 confirmed) and the divergence picture collapsed:

- **~137 → 6 divergences**, and the dominant `expected LPAREN` (script-decode) class is **gone**.
- **The remaining 6 are ALL `no Plutus script found`** = reference scripts (M2). Nothing else.
- **Still 0 in the dangerous direction** (bean VALID but is_valid=false) across all measured txs.

The decisive finding: for every tx whose script now **decodes** (M3), bean's phase-2 verdict
**matches the chain's `is_valid`** — so the **stage-A ScriptContext encoder is validated on real
on-chain validators** (real scripts evaluating against bean's reconstructed context agree with the
node), not just the decode-back unit tests. The path to zero divergence is now a **single** gap:
resolve the validator from a reference input's output (M2 / B2). Once that lands, enforcement is
unblocked pending a clean soak.

## Update 2026-06-14 (b) — after M2 (reference scripts): the final frontier is ScriptContext byte-exactness

M2 resolves reference scripts (witness-set OR the reference scripts on the resolved inputs/reference
inputs). The error mode **shifted**, confirming M2 works: the V3 reference-script dApps now resolve,
decode, build a context, and **evaluate** — exposing the last layer. Live breakdown of the
"INVALID but is_valid=true" cases (bean rejecting a valid tx — **never** the reverse; 0 dangerous):

- **`Encountered error term` / `unListData: expected array, got 6`** — the script inspects a
  `ScriptContext` field bean does not yet build byte-exact → it `error`s or mis-destructures. This is
  the **B-stage** (the resolved-input `TxOut`'s datum + staking credential (B2), the tx outputs'
  datums (B1), withdrawals (B3), certs (B4), V3 votes/proposals (B5)). The bulk of the remainder.
- **`flat: unknown term tag 11`** — a flat-decode edge on some script (a UPLC 1.1.0 feature or a
  peel edge); investigate the specific script.
- **memory budget exceeded by ~0.1%** (`spent mem 32232 > limit 32194`, CPU under) — a cost-model
  `ExMemory` precision gap on some builtin/term; conformance-adjacent.
- **multi-redeemer `no Plutus script found for redeemer N`** — M2 resolves the common case; some
  multi-input/multi-purpose txs still miss (redeemer→input index mapping / a script on a regular
  input's own reference output). A follow-up to M2.
- **NPE `[B.clone() because cbor is null`** — FIXED (a null redeemer/datum Data → Plutus unit).

**Bottom line:** the decode + find layers (M1/M3/M2) are done and live-validated; bean's evaluator +
the witness-script ScriptContext are validated on real scripts. The remaining gap to zero divergence
is **ScriptContext byte-exactness for context-inspecting V3 scripts** (the B-stage) + the cost-model
memory precision + the flat edge. **0 dangerous divergences throughout** — enforcement, when the
B-stage closes the gap to zero over a soak, will be sound.

## Update 2026-06-14 (c) — after B1 (datums): scripts run; the gap is now cost + the rest of the context

B1 models output datums + resolves the spending datum (inline, or by hash vs the witness set). With
datums correct, more validators **run to completion** — the error mode shifted again (live, ~75 txs):

- **`execution budget exhausted` (93)** — now dominant. bean's `ExBudget` for a real script slightly
  exceeds the declared limit. Two causes to separate: (a) a genuine cost-model `ExMemory`/CPU
  precision gap (#25), and (b) bean's context is still **shape-incomplete** (empty withdrawals/certs/
  votes — B3/B4/B5), so a script traversing it does different work → different budget. Completing the
  context fields should remove (b); (a) needs per-builtin reconciliation.
- **`Encountered error term` (30)** — a context field still wrong for some scripts (B3/B4/B5).
- **multi-redeemer `no Plutus script found` (86)** — M2 follow-up (redeemer→input mapping / a script
  on a non-reference input's own reference output).
- **`unknown term tag 11` (16)** — flat-decode edge (#24).
- **0 dangerous** (`VALID but is_valid=false`) — unchanged; bean still only ever wrongly rejects.

Progress so far (each layer fixed + re-measured live): crash → **M1** → ~137 → **M3** (decode) →
6 → **M2** (find reference scripts) → **B1** (datums) → scripts run. Remaining to zero: cost-model
precision (#25), the rest of the context (B3 wdrl / B4 certs / B5 gov), multi-redeemer resolution,
and the flat edge (#24) — then a soak to confirm zero before the enforce-flip (#14).

## Update 2026-06-14 (d) — after sorted-inputs + B2 (staking): plateau → forensics next

Two more fixes landed: findScript now indexes the **sorted** inputs (the ledger's redeemer-pointer
order — was raw wire order), and the resolved input's **staking credential** is emitted (B2; the
resolved `TxOut` is now byte-exact bar pointer-staking). 0 dangerous throughout.

The error-mode distribution has **plateaued** on two categories (counts vary with sample length, but
the shape is stable across re-measurements): **`no Plutus script found`** and **`execution budget
exhausted`**, with a tail of **`error term`** + **`unknown term tag`**. The last two fixes did not
dent the two dominant categories — the signal that the remaining gaps need **per-tx forensic
root-causing**, not more blind model work:

- **`no Plutus script found`** — most likely CERT/REWARD-purpose resolution (B4: bean doesn't model
  the cert/reward credential, so findScript returns null) and/or reference inputs missing from the
  live view. Need the failing redeemers' **tags** to confirm.
- **`execution budget exhausted`** — bean spends MORE than the node under the same (conformance-exact)
  cost model ⇒ either the context still differs (more work) or a cost-model precision gap. Need a
  **per-step budget diff** on a captured script.

**Next (non-speculative):** a capture-and-replay forensic harness (task #26) — dump
`(tx, witnesses, resolved inputs, declared budget, reason)` from `BlockValidator.phase2Divergences`,
pull the dumps, replay `evaluateScripts` locally, and diff bean's `ScriptContext` / per-step budget
against the chain. That evidence drives B3/B4/B5 + the cost-model reconciliation to zero, the gate
for the enforce-flip.

## Update 2026-06-14 (e) — budget-exhausted is a CONTEXT diff, not a cost-model bug

Forensic on the live `budget exhausted` lines (spent-vs-limit):
- **Pattern A:** CPU *under* the declared limit, memory over by **exactly 99** every time
  (323678−323579, 336920−336821, … all = 99).
- **Pattern B:** CPU ~2.5× over, memory under (the script takes a wildly different path).

Every CEK machine step costs **mem=100** (`cekMachineCostsE.json`), and the on-chain differential
already proves bean's evaluation is **budget-exact** vs canonical `uplc` on fully-applied real
scripts. Therefore the 99 is **not** a cost-model bug — it is a **constant structural difference in
the ScriptContext bean builds**: the script does 99 mem more work traversing bean's context than the
node's (pattern A = small constant diff; pattern B = large diff → different execution path). So
**both budget categories collapse into ScriptContext byte-exactness** (the B-stage), alongside
`Encountered error term`. There is no separate cost-model precision bug (#25 reclassified).

**Hard implication for the gate:** pinning *which* field is off needs the **node's** ScriptContext to
diff against — which bean cannot derive (it needs Haskell `plutus-ledger-api` tooling to dump the
node's context for a given tx). Without that oracle, closing the last divergences is a field-by-field
B-stage grind (B3 wdrl / B4 certs / B5 gov / validity-interval slot→POSIX / V3-mint-ada) re-measured
against the verdict differential — many iterations — or build the node-side context-dump oracle. The
enforce-flip remains soak-gated on top of that. (Known definite field bug to fix regardless: the
validity interval emits raw slots where the node emits POSIX times — see ScriptContextBuilder.)

## Update 2026-06-14 (f) — the OFFLINE oracle for byte-exactness (removes the Haskell blocker)

The remaining gap (ScriptContext byte-exactness) was blocked on "need the node's context to diff
against." That oracle exists offline: **`cardano-ledger` `eras/{alonzo,babbage,conway}/impl/golden/
translations.cbor`** — 100 `TranslationInstance` records per era, each a 6-field array:
`[ [protMajor,protMinor], language(0/1/2=V1/V2/V3), resolvedUTxO(TxIn→TxOut map), tx(Tx, ledger CBOR),
scriptPurpose(as-index), resultTxInfo ]`. The tx + UTxO + purpose are machine-readable (bean's own
`ConwayTx.decodeTransaction` + UTxO decoders read them); `resultTxInfo` is the **node-produced
TxInfo**.

Caveat: `resultTxInfo` is a **cborg-Generic structural** encoding of the Haskell `TxInfo` value
(`[ctorIdx, fields…]`), NOT the `toBuiltinData`/`Data` byte form bean emits. So compare at the
**value level**: decode `resultTxInfo` into a logical tree and bean's `ScriptContext` `Data` into the
same logical tree, then diff field-by-field. (bean's `Data` byte-encoding is already conformance-exact,
so value-equality ⇒ byte-equality.)

**This is the methodology unblock:** an offline, deterministic, 100-tx-per-era regression that pins
EVERY context field at once (certs, withdrawals, votes, proposals, mint, ref inputs, validity,
collateral, datums) — no live soak in the loop, no per-validator reverse-engineering, no speculation.
Build it as `TranslationGoldenTest` (task #27): vendor the goldens (or fetch-pin), decode each
instance, build bean's context, diff vs `resultTxInfo`. Each mismatch is a precise field bug → fix →
re-run; drive to zero, THEN the live soak confirms + the enforce-flip (#14). The risky part is the
cborg-Generic structural decoder + the Data↔structural value mapping — build it carefully with fresh
context (a buggy comparison = a false oracle).

## Update 2026-06-14 (g) — the offline oracle is BUILT + GREEN (first cut)

`TranslationGoldenTest` (committed, `ledger-conway`) is live: it vendors cardano-ledger's Conway
translation golden (100 real Conway-complete `(tx, UTxO, purpose → node TxInfo)` records) and asserts,
GREEN on all 100:
- bean's `ConwayTx.decodeTransaction` decodes **every** golden tx (V1+V2+V3, with
  certs/withdrawals/votes/proposals/mint/ref-inputs/collateral), and
- bean's derived **TxId == the node's `TxInfo.txInfoId`** byte-for-byte (100/100).

So the pipeline + the decoder are validated against the node on 100 real txs, offline & deterministic.
**Expansion (the bug-finder):** add a value-level diff of each remaining `TxInfo` field — navigate
both bean's `Data` and the golden's structural form to the leaf and compare. Each mismatch is a
precise B-stage bug (wdrl/certs/gov/validity slot→POSIX/value-ordering/datum) → fix → re-run → zero,
all offline. Then the live soak confirms zero on diffuse traffic and the enforce-flip (#14) follows.
Note: the direct-from-tx fields (id/fee/counts) validate the *decoder*; the *encoder* (ScriptContext
builder) bugs need the build-context-and-diff expansion (the intricate Data↔structural per-type
navigation — build carefully, a wrong mapping = a false oracle).

## Update 2026-06-14 (h) — the SAFE value-diff method (leaf-flatten) for the oracle

The oracle's value diff (the bug-finder) does NOT need a full per-type Data↔structural mapping (the
"second encoder" / false-oracle risk). Use **leaf-flatten**: flatten both bean's `Data` TxInfo and
the golden's structural TxInfo to a sequence of `(I:int | B:bytes)` leaves, compare the sequences.

Flatten rules (the insight that drops the tag-mapping):
- **Structural (cborg-Generic):** definite array = a constructor → **skip element 0** (the ctorIdx),
  flatten the rest; indefinite array = a Haskell list → flatten all; map → flatten k,v pairs;
  int/bytes → leaf.
- **bean Data:** a Constr is a CBOR *tag* (121+) wrapping a definite array → flatten the fields (the
  tag is not a leaf); list = indefinite array → flatten all; map → pairs; int/bytes → leaf.

Then records/newtypes/sum-payloads produce **identical** leaf sequences iff the *value* is equal
(TxId: structural `[0,bytes]`→`bytes`, Data bare `bytes`→`bytes`; Maybe Nothing→empty both sides;
etc.). This **catches the B-stage bugs**: empty wdrl/certs/votes → leaf-**count** mismatch; validity
slot-vs-POSIX → **int** mismatch; value/policy mis-ordering → leaf-**order** mismatch. It MISSES only
a pure constructor-tag bug with an identical payload (e.g. PubKey- vs Script-Credential of the same
hash) — a small, separately-checkable residue.

Safety: it is **self-diagnosing** — a broad (≈all-instances) mismatch means a flatten edge-case bug
(empty-list def-vs-indef, Bool/float encoding) to fix in the flatten, not a false encoder verdict; a
localized mismatch (same leaf index across instances) pinpoints the offending TxInfo field. The
framework is already proven: txid bytes match 100/100. Build it as the `TranslationGoldenTest`
expansion, iterate the flatten until the known-correct fields (inputs' TxOutRefs = the tx's inputs)
match, THEN each residual mismatch is a real B-stage field bug → fix (B3/B4/B5/slot→POSIX/ordering) →
re-run → zero. Edge cases to handle in the flatten: cborg empty-list (`80` vs `9f ff`), `Bool`
(cborg may emit major-7 true/false vs Data `Constr 0/1 []`), and `Rational` (`[num,den]`).

## Update 2026-06-14 (i) — leaf-flatten works on the bean side + found a real bug; tuple-vs-ctor limit

Iterated the leaf-flatten probe (committed, `@Disabled` until clean):
- **Fixed a flatten bug** (a Constr field array is DEFINITE for bean's own ScriptContext nodes but
  INDEFINITE for an embedded Plutus Data datum) → `flattenData` (bean side) now flattens all 100
  contexts cleanly.
- **Confirmed bean's first byte-exactness bug**: V1 contexts diverge at leaf 3 — bean emits
  `StakingHash` where the node has a **`StakingPtr`** (pointer staking address);
  `Addresses.stakeCredentialOf` mis-parses a pointer address as a base address. Fix needs the staking
  model to carry `StakingPtr (slot, txIx, certIx)`. (Pointer addresses are deprecated/rare on real
  chains — synthetic-golden priority; the live differential never hit it.)
- **Found the limit of the clean leaf-flatten**: the golden's structural side desyncs because cborg
  encodes a **tuple `(a,b)` as a definite array `82 a b`** — shape-identical to a constructor
  `[ctorIdx, field]`. The "definite array = constructor, skip element 0" rule therefore wrongly skips
  a tuple's first element (tuples appear in `txInfoData` assoc-lists, withdrawals) → desync. So the
  value diff **cannot** be a pure type-agnostic flatten; distinguishing ctor-vs-tuple needs a
  **per-type structural model** of `TxInfo` (a constructor/field schema that knows which definite
  arrays are tuples vs records). That's the "second encoder" cost — real, but bounded by the spec in
  scriptcontext-encoding.md.

**Net:** the oracle works (decoder + structure green; value-diff already caught a real bug); the
remaining is to give the structural decoder a per-type schema (so it stops mis-skipping tuples),
then each residual leaf divergence is a real B-stage field bug → fix → zero → soak → flip.

## Re-prioritized next steps (supersedes the blind B-order)

1. **CBOR indefinite-length strings** in the reader — unblock a sustained soak (gating).
2. **Reference-script resolution** — B2 (resolved output incl. reference script) + `findScript`
   over reference inputs. The #1 phase-2 correctness gap.
3. **Peel double-wrapped scripts** before flat decode (hash stays over the witness bytes).
4. Then the remaining B-stage field shapes (B1 output datum, B3 wdrl, B4 certs, B5 gov), each
   re-measured against the differential until it reports zero.

## B3 — withdrawals (done, commit 7a6ecbc8)

`txInfoWdrl` is now built for V1/V2/V3 (was an empty placeholder for every version, so any tx
claiming staking rewards produced a wrong context). The decoder carries the per-account coin
(`Transaction.Withdrawal`); the encoder emits:

- **V1** `[(StakingCredential, Integer)]` — assoc list of `Constr 0 [StakingHash cred, I coin]`.
- **V2** `Map StakingCredential Integer` — key `StakingHash cred`.
- **V3** `Map Credential Lovelace` — key **bare** `Credential`.

**Ordering (consensus-critical, verified vs upstream — not guessed):** the list/map order is the
ledger's `Ord RewardAccount`, which `transTxBodyWithdrawals` iterates via `Map.toList` with no
re-sort in the encoder. Upstream `Credential = ScriptHashObj | KeyHashObj` has a *derived* `Ord`, so
**script-hash credentials sort before key-hash credentials** — the opposite of the raw 29-byte
reward-account order (key header `0xe_` < script `0xf_`). Ties break on the 28-byte hash ascending.
Confirmed by fetching `cardano-ledger` `Credential.hs` + `eras/conway/impl/.../TxInfo.hs`.

Decode-back tests (`ScriptContextBuilderTest`) supply two withdrawals in wire order [key, script] and
assert they re-sort to script-first with the right per-version key shape and coins — which is what
catches the naive account-byte sort. Byte-exactness vs the real chain still rides on the live
differential / golden oracle (as for all B-stage fields).

## B4 — V3 TxCert certificate list (done, commit 9ba8f655)

`txInfoTxCerts` (V3) and the V3 `Certifying` ScriptInfo were placeholders (empty list / empty cert),
so any tx with certificates ran against a wrong context. Now the decoder captures the ordered cert
list (new `Cert` sealed model; `Certificates.certs`) and the encoder emits the V3 `TxCert` list in
transaction (= ledger `Map.toList`) order, with the Certifying ScriptInfo injecting the cert at the
redeemer's index.

**Verified vs upstream** (`plutus` `V3/Contexts.hs` + `cardano-ledger` Conway `TxInfo.hs`
`transTxCert`): TxCert constructor indices 0..10 from `makeIsDataSchemaIndexed ''TxCert`; Delegatee
0/1/2; DRep 0/1/2; the `(Un)RegStaking` deposit is `Maybe Lovelace` — `Just` for the deposit-carrying
on-chain tags 7/8 (post-bootstrap), `Nothing` for the bare Shelley tags 0/1; pool VRF is a bare
32-byte `PubKeyHash`; anchors are dropped. The phase-1 deposit summary + H-2 key-witness collection
are preserved exactly (no witness-behaviour change).

**V1/V2 DCert is deferred**: the ledger's V1/V2 translation errors on Conway-only certs (only the
shared reg/unreg/deleg/pool subset maps), so `txInfoDCert` stays empty for V1/V2 until that subset
path lands. Byte-exactness vs the real chain still rides on the live differential / golden oracle
(B4 stays monitor-only until the zero-divergence soak).

## B6 — redeemers map (done, commit 040e7667)

`txInfoRedeemers` (V2/V3 field 9) was an empty map but is non-empty for *every* script tx (it holds
the tx's redeemers), so it was likely the single highest-impact remaining divergence. Now each
redeemer is emitted as `(ScriptPurpose, redeemer Data)` — V1/V2 purpose key via `purposeV1V2`, V3 via
a new `scriptPurposeV3`.

**Ordering verified vs upstream** (`ConwayPlutusPurpose`, Scripts.hs): the map iterates in `RdmrPtr`
order, ascending by `(tag, index)`. The tag order is the PlutusPurpose constructor order
(Spending,Minting,Certifying,Rewarding,Voting,Proposing) with a derived `Ord` — exactly bean's
`Redeemer.Tag` ordinal order, and the on-chain tags are 0..5.

B3+B4 unlock the previously-placeholder purposes: REWARD now uses the real withdrawn reward-account
credential (B3 sorted order) and CERT the real `TxCert` at the redeemer index (B4) — which also fixes
the standalone V1/V2 `ScriptPurpose` and the V3 `ScriptInfo` REWARD case.

**Deferred:** VOTE/PROPOSE redeemer entries (need B5 governance + a `Redeemer.Tag` extension); the
V1/V2 CERT key keeps a placeholder DCert (V1/V2 DCert deferred). Monitor-only until the soak.

### B-stage status after this session

Built + decode-back-tested + upstream-verified: B1 (output datum/refscript), B2 (resolved TxOut),
B3 (withdrawals), B4 (V3 TxCert list), B6 (redeemers map for SPEND/MINT/CERT/REWARD). Remaining:
B5 (V3 votes/proposals) and the VOTE/PROPOSE redeemer entries it unblocks; the V1/V2 DCert subset;
pointer-staking. Then drive the live differential / golden oracle to zero → soak → enforce-flip
(soak-gated, multi-session).

## B5a — V3 votes map (done, commit 5d1a2e20)

`txInfoVotes` (V3 field 12) was an empty map; now built. A rich `Governance` model already existed
(increment-6 governance work: `Voter`/`Vote`/`GovActionId`/`decodeVotingProcedures`), so this was
wiring: the decoded votes are threaded onto `Transaction` (a new `governance` field via a back-compat
16-arg constructor; `ConwayTx` keys 19/20 decode into it instead of `skipValue`) and the encoder
emits the nested `Map Voter (Map GovActionId Vote)`.

**Verified vs upstream** (plutus `V3/Contexts.hs` + ledger `Procedures.hs`): Voter `Committee`=0 /
`DRep`=1 / `StakePool`=2 (committee/DRep credentials are bare); `Vote` No=0 / Yes=1 / Abstain=2;
`GovActionId` = `Constr 0 [TxId, idx]`. Outer map ascending by `Ord Voter` (Committee < DRep <
StakePool; within Committee/DRep the credential `Ord` puts script-hash before key-hash, then hash),
inner ascending by `GovActionId`. The voting-procedure anchor is dropped.

**B5b proposal procedures** remain a placeholder: byte-exact encoding needs the full
`GovernanceAction` model (the existing `Governance.GovAction` richly decodes only ParameterChange /
HardForkInitiation; the others are recognised but don't carry full payloads).

### B-stage status after this session

Built + decode-back-tested + upstream-verified: B1, B2, B3 (withdrawals), B4 (V3 TxCert list),
B5a (votes map), B6 (redeemers map). Remaining: B5b (proposal procedures, needs the full
GovernanceAction model), the V1/V2 DCert subset, and the VOTE/PROPOSE redeemer-map entries (need a
Redeemer.Tag extension). Next concrete step toward zero is to re-measure the live differential with
B1–B6 in (a deploy/soak activity) → close residuals → soak → enforce-flip (soak-gated).

## Offline golden oracle (#27) — per-field results, 24/35 byte-exact

`GoldenTxInfoOracle` + `TranslationGoldenTest.valueLevelDiffPerField` diff bean's ScriptContext
TxInfo against the cardano-ledger translation golden, field by field, across 100 real Conway txs.

**Byte-exact (24/35):** V1 fully (inputs, outputs, fee, mint, wdrl, data, signatories, id); V2/V3
fee, mint, redeemers, data, signatories, id; V2 wdrl; V3 votes, currentTreasury, donation. So B5a
(votes) and B6 (redeemers) are byte-exact-confirmed on real data, and **B3 wdrl was fixed** (it was
ordered script-before-key; the golden orders key-first for V1/V2 — `sortedWithdrawals(keyFirst)`).

**Remaining divergences the oracle pins (precise):**
- **inputs / outputs / refInputs (V2/V3)** — the resolved-`TxOut` `refScript` field: bean emits
  `Nothing` where the golden has `Just <scriptHash>`. bean's `decodeReferenceScript` returns null for
  a **native** (type-0) reference script, so the `Maybe ScriptHash` field drops it — but the field is
  the hash of *any* reference script (native or Plutus). Fix: capture the ref-script hash for all
  types (`Blake2b-224(typeByte ‖ scriptBytes)`).
- **validRange (all)** — bean emits the raw **slot** (`Finite 4`); the golden has **POSIX**
  (`Finite 1684445839004000`). Needs the slot→POSIX conversion (era slot-length + system-start).
- **txCerts (V3)** — a `RegStaking` deposit is `Just <deposit>` in bean but `Nothing` in the golden:
  the **PV9 bootstrap** phase omitted the deposit; bean emits it (correct for PV10+ mainnet). A
  protocol-version artifact of the (older) golden, not a bean bug. **[SUPERSEDED — now PV-conditional;
  see "V3 txCerts deposit — PV9 bootstrap drop" at the end of this doc.]**
- **V3 wdrl multi-withdrawal** — for txs with many withdrawals the golden's `Map Credential` ordering
  is neither pure key-first, script-first, nor hash-order; an unresolved ledger ordering subtlety
  (single-withdrawal V3 + all V1/V2 are byte-exact).

### Update — 30/35 byte-exact; B2 native ref-script bug fixed; residuals classified

The diff-window pinpointed the inputs/outputs gap as the resolved-`TxOut` `refScript` field
(`Nothing` vs `Just hash`). Root cause (grounded, not guessed): `script_ref = #6.24(bytes .cbor
[type, X])` where for a **native** script (type 0) `X` is the native_script **array**, not a
bytestring — bean's decoder unconditionally read a bytestring, threw, and dropped the ref script
entirely. Fixed `ConwayTx.decodeReferenceScript` to branch on type (raw native-script bytes for 0,
bytestring for 1-3) and compute the hash `Blake2b-224(byte(type) ‖ scriptBytes)` for any type; the
hash is now carried on `Transaction.Output.referenceScriptHash` / `UtxoEntry.referenceScriptHash`
so the `Maybe ScriptHash` field surfaces native reference scripts too. This is a **real B2 bug**
(bean previously never surfaced native reference scripts on resolved inputs/outputs). Result:
**V2/V3 inputs, refInputs, outputs all → byte-exact** (24→30/35).

**The 5 residuals are now classified — only one is a real (deferred) bean item:**
- `*.validRange` (3) — bean emits raw **slot**, golden has **POSIX**. Needs the era SlotConfig
  (slot-length + system-start) threaded into the builder; documented TODO
  (`ScriptDataBuilder#validityInterval`). The one genuine deferred correctness item.
- `V3.txCerts` — a tag-7 `reg_cert` deposit: bean `Just deposit` (current ledger master / PV10+),
  golden `Nothing` (Conway-bootstrap translation). bean's cert decode is tag-based and correct
  (tag-0→`Nothing`, tag-7→`Just`). **Not a bean bug** — a golden-generation artifact. **[SUPERSEDED —
  the deposit `Maybe` is now PV-conditional (`Nothing` at protocolMajor==9); see the "V3 txCerts
  deposit — PV9 bootstrap drop" section at the end of this doc. The golden is PV9 and this comparison
  builds at the default post-bootstrap PV, so the residual persists for the golden test only.]**
- `V3.wdrl` (multi-entry order) — the golden's order is **interleaved** script/key runs, impossible
  for a `Data.Map RewardAccount` (which always iterates fully ordered). bean follows current ledger
  master (`unsafeFromList . map . Map.toList` → ledger `Credential` Ord = script-first, hash-asc
  within a group; confirmed vs cardano-ledger master `transTxBodyWithdrawals`/`transMap`). Single-
  entry V3 wdrl are byte-exact. **Not a bean bug** — a golden-generation artifact. (V1/V2 wdrl
  re-sort to the *Plutus* StakingCredential Ord = key-first, and are byte-exact.)

`TranslationGoldenTest.valueLevelDiffPerField` is now a **regression gate**: every TxInfo field must
be byte-exact against the golden except those 5 documented residuals. So B1, B2, B4 (cert structure),
B5a (votes), B6 (redeemers), and V1 in full are locked byte-exact on 100 real Conway txs offline.

### Update — B5b proposals byte-exact (31/36); all 7 governance-action arms

`txInfoProposalProcedures` (V3 field 13) is now built and byte-exact on all **26** real Conway txs in
the golden that carry proposals (every arm exercised: ParameterChange, HardForkInitiation,
TreasuryWithdrawals, NoConfidence, UpdateCommittee, NewConstitution, InfoAction). The `Governance`
model gained the full payloads (per-account treasury withdrawals, committee removed/added/quorum,
constitution guardrail hash; the quorum/withdrawal coins use `BigInteger` — a `unit_interval`
denominator is a full `positive_int` up to `max_word64`). The encoder (`ScriptContextBuilder
.governanceAction` + `ScriptDataBuilder.changedParameters`) is grounded in plutus `V3/Contexts.hs`
(Constr indices, ProposalProcedure/Constitution/Rational shapes) and cardano-ledger
`Conway/TxInfo.hs` + `ToPlutusData`/`PParams.hs` (the per-tag `ChangedParameters` Data mapping:
scalars→`I`, unit/nonneg intervals→ledger ratio `List[I,I]`, cost_models→`Map[(I lang, List[I…])]`,
ex_unit_prices→`List[ratio,ratio]`, ex_units→`List[I,I]`, pool/drep thresholds→`List[ratio…]`).
Oracle-schema notes: the golden double-newtype-wraps `ChangedParameters` (ChangedParameters →
BuiltinData → bare Plutus-Data map); committee creds are `ColdCommitteeCredential` (newtype over
Credential); the committee quorum is a Plutus tuple `Rational` (`Constr 0 [I,I]`) whereas ratios
*inside* ChangedParameters are the ledger `List [I,I]` form. A golden-independent decode-back test
(`v3ProposalProceduresCoverGovernanceActionArms`) locks the structure. Remaining residuals unchanged
(validRange ×3, txCerts deposit, V3 wdrl order).

### ROOT CAUSE — residual live V3-MINT "unBData got Constr" divergences (FIXED)

The live-Preprod soak's residual phase-2 divergences (reported variously as "Encountered error
term" / "unBData got Constr" on V3 mints) were **never a ScriptContext or CEK bug**. Settled
offline with a purpose-built haskell cardano-ledger tool (`~/Projects/iohk/ctxdump`, input-output-hk
devx `ghc96-iog`; uses `toPlutusTxInfo`/`toPlutusArgs` + the canonical `plutus-ledger-api`
evaluator) on a captured failing tx (Preprod `52ac3990…703d`, block 4821848, **isValid=True**,
2 spend + 2 mint redeemers, mint policies `650dfc0e…`(B) and `d981d0a1…`(A)):

1. bean's 16-field V3 `TxInfo` == the node's `toPlutusTxInfo` **byte-for-byte** (only `validRange`
   differed — see below).
2. The captured `scriptFlat` hashes to **`650dfc0e`** (policy B) but bean ran it under policy A's
   `scriptInfo` (`MintingScript d981d0a1`) and redeemer (`Constr0[Constr0[B txid,I 0]]`).
3. The **real `d981d0a1` script × bean's `d981d0a1` ScriptContext → SUCCESS** (CPU 74.2M, mem 198K).
   The `650dfc0e` script × that same context → the exact `unBData (Constr 0 [B txid, I 0])` error.

**Root cause:** `Phase2Validator.findScript` MINT branch ignored `redeemer.index()` — it looped the
mint's policy ids and returned the first whose script resolved, so every mint redeemer in a
multi-policy tx ran the same script. **Fix:** resolve by the policy id at the redeemer's index,
reusing `ScriptContextBuilder.mintPolicy` (the sorted Mint `RdmrPtr` order the scriptInfo is built
from). Regression: `Regression_phase2_multi_mint_script_pairing`.

**Tool caveat — NOT a bean bug:** the diff's only differing TxInfo field, `validRange`, differs
solely because ctxdump used `fixedEpochInfo (mkSlotLength 1)` (1 s slots throughout), which ignores
Preprod's 86,400-slot **Byron prefix at 20 s/slot** (→ Shelley ~2022-06-21). bean's `SlotTime`
models that prefix correctly: bean's validRange `[1781440083, 1781440443]` s **brackets the real
block wall-clock** (Koios `tx_timestamp=1781440173`); the tool's `[1779798483, 1779798843]` (19 days
early = 86400 × (20000−1000) ms) does not. So validRange is excluded from the diff as a known tool
simplification — **bean's validRange is correct.** (An earlier note here wrongly called this a bean
bug; the "node value" was the tool's own 1 s-throughout output, a circular cross-check.)

### Live validation — preprod re-soak with the fix (2026-06-15)

Redeployed the fix onto the darwin-1 preprod monitor (cherry-picked onto the exact baseline build
`a97041bc0`), wiped its ChainDb, and re-synced from the keep snapshot. Comparing the SAME slot range
`125755776..125830476` before (`preprod8.log`, no fix) and after (`preprod9.log`, fix):

| metric | baseline | fixed |
|---|---|---|
| phase-2 divergence blocks | 33 | **12** (−64%) |
| "Encountered error term" | 22 | **4** (−82%) |
| `unBData`-on-MINT | 2 | **0** |
| `HEAD_LIST`-on-MINT | 2 | **0** |
| `unConstrData` (incl. the V3-MINT one on `8d13b4`) | 7 | 6 |

Bellwether tx `52ac3990…703d`: baseline `redeemer 1 (V3 SPEND): error term; redeemer 3 (V3 MINT):
UN_B_DATA got 6` → fixed `redeemer 1 (V3 SPEND): error term` only — the MINT mispairing is gone, the
unrelated SPEND subclass remains.

**Remaining (distinct, NOT the multi-mint bug) subclasses surfaced by the re-soak — next frontier:**
- **V3/V2 SPEND** `Encountered error term` / `unConstrData` (e.g. `8d13b4`, `1365918c`, and five V2-SPEND
  `unConstrData`: `839c6c`, `996c10`, `b4fa18`, `d36930`, `56ed26`) — a spending-script subclass.
- **TRACE budget exhausted** by ~30 *memory* units (`28561e`, `8cb41820`: spent mem 2567902 vs limit
  2567872; CPU is under) — a cost-model memory-costing precision gap, not a logic error.
- Two non-multi-policy MINT cases (`b6d7da` V3-MINT error-term, `f6f7ff` V1-MINT `unConstrData`).

### V3 SPEND inline-datum: a WRONG fix, then the correct one (2026-06-16)

Second residual subclass: V3-SPEND `Encountered error term`. The V3 `SpendingScript`'s `Maybe Datum`
(scriptInfo field 2) diverged from the node.

**The 2026-06-15 fix was WRONG — reverted.** It made `scriptInfoV3` hash-only (`spendingScriptDatumV3`),
citing `getAlonzoSpendingDatum` (`Just` only for a datum HASH, `Nothing` for inline). But **Conway does
not use `getAlonzoSpendingDatum`** — its `EraUTxO` instance sets `getSpendingDatum = getBabbageSpendingDatum`
(`Cardano.Ledger.Conway.UTxO`), and `getBabbageSpendingDatum` (`Cardano.Ledger.Babbage.UTxO`) is:

```haskell
strictMaybeToMaybe (txOut ^. dataTxOutL)   -- the INLINE datum  → Just
  <|> (dataHash <- dataHashTxOutL; lookup dataHash witnessDatums)  -- else the HASH-resolved datum → Just
  -- else Nothing  (only when the output carries no datum at all)
```

So the V3 SpendingScript datum is `Just` for **inline** *and* **hash** datums, `Nothing` only for a
no-datum output. The hash-only fix returned `Nothing` for inline-datum spends → a context-inspecting
validator read `Nothing` where the node had `Just(datum)`, took the wrong branch, and `error`ed — the
self-inflicted `b760df3f…` / `f6e749e7…` divergences.

**Ground truth (the decisive evidence):** extended `ctxdump` with a `nodeargs` mode that runs the real
cardano-ledger `toPlutusArgs SPlutusV3` (conway-1.18.1.0) for each spend purpose and prints child1
(redeemer) + child2 (scriptInfo). For `b760df3f`'s inline-datum input `5875b4c4…#0` the node's child2 is
`SpendingScript[<TxOutRef>, Just(<inline datum>)]`. bean produced `Nothing`. All 16 TxInfo fields and
the TxOutRef matched — the datum was the only divergence.

**Correct fix (this commit):** `scriptInfoV3` reuses `resolveSpendingDatum` (`inline <|> witnessByHash`)
— the same value V1/V2 already feeds as the spend argument; deleted the hash-only helper. Also removed
`resolveSpendingDatum`'s non-node-faithful **single-witness-datum fallback** (it emitted `Just` where
`getBabbageSpendingDatum` emits `Nothing` for a no-datum output; for a valid spend the inline/hash branch
always resolves, so the fallback only ever fired on cases the node treats as `Nothing`). Regression
`Regression_phase2_v3_spending_inline_datum` flipped to assert **inline → Just** (hash → Just unchanged);
full `:ledger-conway:test` green.

**Soak caveat (unchanged, still applies to aggregates):** re-syncing from the *deep* `keep` snapshot
(~700k slots before the measured range) floods the range with false-positive divergences (~450) present
**with or without** any phase-2 fix, vs **33** when preprod8 started from a *fresh* snapshot AT the range.
The deep-catch-up aggregate cannot validate a phase-2 fix; validation rests on the upstream-source
confirmation + the `toPlutusArgs` ground truth + unit tests. A trustworthy aggregate needs a fresh
snapshot near the range. See lode/runbooks/phase2-divergence-forensics.md (step 6 trap).

### serialiseData canonical CBOR — a CEK eval divergence (2026-06-16)

The Preprod MINT capture `26fe5318…` first read as a budget over-count (bean "budget exhausted: mem
255632 > 255571"). It was actually a **`serialiseData` eval divergence** — a distinct class from the
two context bugs above: the canonical evaluator (variant E) SUCCEEDED on bean's captured context, but
bean's own CEK **errored** on the same script+context. So it was a CEK/builtin bug, not a context bug.

Root cause: `serialiseData` returned the Data value's STORED CBOR. bean stores Constr field arrays
DEFINITE (`0x82…`) and empty Lists as `0x9f 0xff`; Plutus `serialiseData` (`PlutusCore.Data.encodeData`)
re-encodes CANONICALLY — a NON-EMPTY Constr/List array is INDEFINITE (`0x9f…0xff`), an EMPTY one `0x80`,
integers minimal/tag-2|3 bignum, byte strings >64B as 64-byte indefinite chunks. So
`blake2b256(serialiseData d)` diverged from the node for any Data with a non-empty Constr/List, and the
hash-checking mint validator hit `error` where the chain accepted the tx. (In restricting mode bean's
over-count tripped the budget *before* reaching the error term — hence the misleading "budget exhausted".)

Fix (master `d6085df2`): `Builtins.canonicalizeData` re-encodes the Data per `encodeData` before
`serialiseData` returns it (idempotent on canonical input). Regression `Regression_serialiseData_canonical_cbor`
(definite→indefinite Constr, empty/non-empty List, nested, >64B chunking, bignum, map); builtin/semantics
conformance stays 999/999.

How it was localised: gated CEK diagnostics (master `37bbad3f`) — a per-category cost tally
(`-Dcardano.bean.cek.tally=true`) and a builtin-application trace (`-Dcardano.bean.cek.trace=true`). The
trace tail showed `SERIALISE_DATA(d)=d87982…` → `BLAKE2B_256` → `EQUALS_BYTESTRING(b32cf24…, 01914af8…)=
false`, pinpointing serialiseData. **General rule:** when the canonical evaluator succeeds on bean's
context but bean's CEK errors, it is a CEK/builtin bug — trace the builtins; ctxdump `diff`/`nodeargs`
only validate the *context*.

Latent (separate, not fixed): bean hardcodes the variant-E (PV11) cost model and `SnapshotLoader` skips
the deployed `cost_models`, so live budgets ignore the live protocol version's model — a cross-PV drift
to plumb away when M6 hardens (the vendored cost-model JSON is byte-identical to upstream@252301c).

### V1/V2 TxOutRef/TxId wrapping — the dominant live-PV11 class (2026-06-16)

A clean PV11 Preprod soak (fresh Mithril snapshot @ slot 125820076, `bench`/monitor, no deep-catch-up
confound) surfaced the dominant residual: V1/V2 SPEND **and** MINT scripts failing `unConstrData:
expected tagged CBOR, got major type 2`. Root cause: bean encoded the `TxId` as a **bare** `B hash`
in ALL Plutus versions, but only **V3** is bare — V1/V2 wrap it as **`Constr 0 [B hash]`**:

- V1/V2: `PlutusLedgerApi.V1/V2.Tx` uses `makeIsDataSchemaIndexed ''TxId [('TxId,0)]` → `Constr 0 [B]`.
- V3: the `TxId` newtype `deriving newtype ToData` → bare `B` (the V3 ScriptContext redesign that
  accompanied **CIP-0069** Script Signature Unification; recorded in the plutus-ledger-api CHANGELOG).

So every V1/V2 own-input / purpose / redeemers-key TxOutRef (and the `txInfoId`) had a bare TxId; a
script that `unConstrData`s it saw a bytestring (major 2) where the node had a Constr → bean's phase-2
falsely failed (a self-inflicted divergence; the "collateral input not found" errors were a cascade of
these false phase-2 failures). The shared TxId is why a tx's spend + mint scripts both failed.

**Confirmed objectively two ways** before fixing: (1) cardano-ledger's `toPlutusTxInfo SPlutusV1` (ctxdump
`v1info`) prints `inputs[0].TxOutRef.txId = Constr 0 [B …]` and `txInfoId = Constr 0 [B …]`; (2) the
`TranslationGoldenTest` oracle (cardano-ledger's own translation of 100 real Conway txs) is now byte-exact
on V1.inputs/id + V2.inputs/refInputs/redeemers/id.

Fix: `ScriptDataBuilder.txOutRef(input, wrapTxId)` wraps the TxId for V1/V2 (bare for V3); the V1/V2
`txInfoId` is wrapped too. The `TranslationGoldenTest` `TXID` schema was version-aware-corrected: it had
modelled the TxId as `newtype(B)` (bean-side bare) for all versions — correct for V3 but it **conflated
the structural golden with the plutus-Data** and never tested the V1/V2 wrapping, so bean's bug had
silently matched. V1/V2 now use `record(B)` (bean `Constr 0 [B]` / golden cborg `[0,B]`). Regression
`Regression_phase2_v1v2_txid_wrapping`. Still-open separate live-PV11 classes (NOT this fix): V2/V3
`Encountered error term` and phase-1 `ExtraneousScriptWitnessesUTXOW`.

## V3 txCerts deposit — PV9 bootstrap drop (FIXED, PV-conditional)

The earlier "V3.txCerts deposit `Just` vs golden `Nothing` — golden-generation artifact, not a bean
bug" classification (above, §residuals) was **wrong, and is now superseded**: it is a real,
**protocol-version-conditional** translation. cardano-ledger Conway `transTxCert`
(`IntersectMBO/cardano-ledger@master` `Conway/TxInfo.hs`, fetched 2026-06-26) emits the deposit/refund
`Maybe Lovelace` of a **deposit-carrying** stake registration (`RegDepositTxCert`, on-chain tag 7) and
deregistration (`UnRegDepositTxCert`, tag 8) as **`Nothing` during the Conway bootstrap phase**
(`hardforkConwayBootstrapPhase pv = pvMajor pv == 9`, a deliberately-preserved PV9 bug — cardano-ledger
issue #4863, "can never be removed for Conway"), and `Just deposit` only at PV10+:

```haskell
RegDepositTxCert _ deposit -> ... | hardforkConwayBootstrapPhase pv = Nothing | otherwise = Just deposit
UnRegDepositTxCert _ refund -> ... | hardforkConwayBootstrapPhase pv = Nothing | otherwise = Just refund
```

The bare Shelley `RegTxCert`/`UnRegTxCert` (tags 0/1) are `Nothing` at every version; `RegDepositDelegTxCert`
(tags 11/12/13) carries an **unconditional bare `Lovelace`** (not a `Maybe`) — neither is touched.

bean emitted `Just deposit` at all PVs (`ScriptContextBuilder.txCertV3` via `maybeLovelace`). At PV9 a V3
CERT validator that inspects the cert's deposit `Maybe` saw `Just` where the node saw `Nothing` — a
different `TxInfo` cert — and `error`ed ("Encountered error term"), false-rejecting a `is_valid=true` tx.

**Fix.** Thread the per-block protocol major down `apply`/`buildContext` → `txInfoV3`/`scriptInfoV3`/
`scriptPurposeV3` → `certsV3`/`certAt` → `txCertV3`, and emit the deposit `Maybe` via `maybeDeposit(coin,
bootstrap)` = `Just` only when present **and** `protocolMajor != 9`. `Phase2Validator.evaluateScripts`
already carries `protocolMajor`; it now flows into `apply`. Non-deposit cert translations are unchanged.
Regression `Regression_v3_pv9_deposit_cert` (RED on always-`Just`, GREEN with the bootstrap branch).

**Proven on the real tx** `d4fb0cf2600c2beb8569d5d127beef02f315dcf14d9f32a9343e9f9a8b8dd2b4` (preprod,
ImmutableDB chunk 3291; the darwin-1 soak's `SAFE-DIRECTION … redeemer 0 (V3 CERT): Encountered error
term`). Its single cert is a deposit-carrying `RegStaking` (deposit 2_000_000). Via the `v2CtxRca`
harness (which now reads the block PV from the header + a `-PpvOverride` diagnostic pin):
- PV10 ctx (deposit `Just 2000000`, CBOR `…d879811a001e8480…`) → `evalV3` **ERROR — Encountered error term**.
- PV9 ctx (deposit `Nothing`, CBOR `…d87a80…`) → `evalV3` **SUCCESS, budget cpu=10428716 mem=35268** —
  byte-exact with the redeemer's declared `exUnits=(mem=35268,steps=10428716)`.

**Enacted-vs-advertised PV caveat (separate soak-harness gap, NOT a ScriptContextBuilder bug).** This
block's *header* advertises `protocol_version major = 10`, but the node accepted it, so the **enacted**
ledger pv `transTxCert` used was still **9** (preprod's Conway bootstrap window — producers advertise the
version they've upgraded to before it is consensus-enacted). `Phase2GenesisSoak` currently sources the PV
from the **block header** (it has no HardForkCombinator enactment; correct for the cost-model *variant*
B/D selection, whose boundary coincides). For the bootstrap-only deposit drop the relevant pv is the
**enacted** one — so to clear *this* block in the from-genesis soak, the soak must feed the enacted pv (9)
during the bootstrap window rather than the header's advertised 10. That is a soak-PV-source change
(enacted-pv tracking), tracked separately; the `ScriptContextBuilder` translation itself is now correct
and byte-exact for whatever pv it is given.

## Pre-Conway `validRange` upper bound is INCLUSIVE (`transVITime` PV gate)

The all-era from-genesis soak's **last** remaining safe-direction divergence —
`SAFE-DIRECTION 97c841af…d6cc02: bean INVALID but is_valid=true — redeemer 0 (V2 SPEND): Encountered
error term` (a single Babbage tx out of 3.6M script txs; **not** the bignum CHOOSE_DATA bug, **not**
consByteString) — is a `ScriptContext` field bug in the `txInfoValidRange` **upper-bound closure**.

cardano-ledger's `transVITime` (`Cardano.Ledger.Alonzo.TxInfo`, reused verbatim by Conway's
`TxInfo.hs`) builds the POSIXTimeRange by interval shape, and the **upper-bound-only** case is
protocol-version-gated on `HardForks.translateUpperBoundForPlutusScripts pv` (= `pvMajor pv > 8`):

```haskell
transVITime _ _ _ (ValidityInterval SNothing SNothing) = pure PV1.always           -- (-inf,incl)..(+inf,incl)
transVITime _ ei s (ValidityInterval (SJust i) SNothing) = PV1.from <$> slotToPOSIXTime …  -- (Finite,incl)..(+inf,incl)
transVITime pp ei s (ValidityInterval SNothing (SJust i)) = do
  t <- slotToPOSIXTime ei s i
  pure $ if HardForks.translateUpperBoundForPlutusScripts (pp ^. ppProtocolVersionL)
           then PV1.Interval (PV1.LowerBound PV1.NegInf True) (PV1.strictUpperBound t)  -- EXCLUSIVE (PV>=9)
           else PV1.to t                                                               -- INCLUSIVE (PV<=8)
transVITime _ ei s (ValidityInterval (SJust i) (SJust j)) =                            -- BOTH bounds:
  PV1.Interval <$> (PV1.lowerBound <$> …) <*> (PV1.strictUpperBound <$> …)              -- always EXCLUSIVE, every era
```

So for an `invalidHereafter`-only interval, an **Alonzo/Babbage (PV≤8)** script sees a **closed**
upper bound and a **Conway (PV≥9)** script an **open** one. The both-bounds path is unconditionally
`strictUpperBound` in every era — the ledger's intentionally-preserved legacy quirk, pinned by its own
`transVITimeUpperBoundIsClosed`/`transVITimeUpperBoundIsOpen` tests
(`eras/alonzo/test-suite/.../TxInfo.hs`).

bean emitted the exclusive (Conway) form **unconditionally** (`ScriptDataBuilder.validityInterval`
hard-coded `bool(false)` for the upper bound). The straggler's V2 SPEND validator computes
`to deadline` from a redeemer-carried deadline and compares it for **equality** (`Eq Interval`,
`fEqInterval0_c`) against `txInfoValidRange`; `to t` has an **inclusive** upper bound, so the equality
only holds when `validRange`'s upper bound is inclusive too. The tx is Babbage (PV8) with an
upper-only validity interval (`invalidHereafter` slot 28191799 ⇒ POSIX `1683874999000`, exactly the
redeemer deadline) — the node emitted inclusive, the equality held, `is_valid=true`. bean emitted
exclusive, the equality failed, and the validator's wrapper `check` fell through to
`traceError "PT5"` ⇒ "Encountered error term".

**Fix.** Thread the per-block `protocolMajor` into `validityInterval` (`txInfoV1`/`txInfoV2` gained the
param; `txInfoV3` already had it) and make the upper-bound closure `inclusive` for the upper-only case
when `protocolMajor <= 8`; the both-bounds path stays exclusive in every era. The default (non-phase-2)
`validityInterval`/`buildContext` overloads keep `DEFAULT_PROTOCOL_MAJOR` (11 ⇒ exclusive), so the
`TranslationGolden` (Conway-generated goldens) and `ScriptContextBuilderTest` behaviour is unchanged.
Regression `Regression_phase2_validrange_upperbound_preconway_inclusive` (RED on the PV8 upper-only
case, GREEN after; also pins PV9/11 exclusive + the always-exclusive both-bounds path).

**Proven on the real tx** `97c841af58e7d00afbbb88f3604eed776dc639b1fd12fdb687f07d3524d6cc02` (preprod,
ImmutableDB chunk 1305, PV8). A controlled A/B over bean's `evalV2spend` against the **SlotTime-wired
POSIX** ctx the production builder emits (datum `Constr 0 [1]`, the captured redeemer, the `ace7b196…`
reference-script spend validator):
- upper bound **inclusive** (closure `Constr 1`, the fix / node PV8 form) → **EVAL SUCCESS, budget
  cpu=823736344 mem=3483348**.
- same POSIX ctx, upper bound **exclusive** (closure `Constr 0`, bean's pre-fix form) → **EVAL ERROR —
  Encountered error term**.

The only differing bit is the upper-bound closure — isolating the closure (not the SlotTime POSIX
conversion, which is byte-exact: `posixMillis(28191799) = 1683874999000`) as the sole cause. (Harness
note: `v2CtxRca`'s `PRODUCTION EVAL` line calls `evalRedeemerProduction` with `slotTime=null`, so it
emits raw slots and is not a faithful repro of the soak's SlotTime-wired eval — drive `evalV2spend`
against the printed POSIX `scriptContext=` instead, as above.)
