---
type: Research
title: "LocalTxSubmission: reject-reason encoding + a UTxO-view mismatch (#42)"
---

# LocalTxSubmission: reject-reason encoding + a UTxO-view mismatch (#42)

> Found 2026-06-18/19 trying to submit a pool re-registration through bean's N2C socket (the
> "bean to submit" path). M4.2 proved *simple* txs submit; a **cert-carrying** tx surfaced two
> distinct bugs. Two parts: **(B)** the reject-reason wire encoding, **(A)** why bean rejects.

## Symptom

```
$ cardano-cli conway transaction submit --tx-file rereg.signed --socket-path <bean>
Error: … LocalTxSubmission … ServerHasAgency (SingBusy) (DeserialiseFailure 2 "expected list len")
```

cardano-cli dies decoding bean's **reply**, at byte 2 (the reject reason). With the new diagnostic
(`6d6d4a54`, `NodeToClientServer.admit`) bean now logs its verdict:

```
📥 [n2c-submit] REJECTED: input not found in UTxO: 1a809ff9…#0
```

## (B) Reject-reason encoding — confirmed bug

`LocalTxSubmission` (mini-protocol 6): `msgRejectTx = [2, rejectReason]`, where `rejectReason` is the
era's `ApplyTxErr`. bean encodes it as a **CBOR text string** (`NodeToClientServer.admit`:
`new CborWriter().writeText(reason)`, a documented shortcut). But cardano-cli decodes the reason as a
**`HardForkApplyTxErr`**, which the consensus reference encodes via `encodeNS` (an N-ary sum) as a
**list** `[eraIndex, eraApplyTxErr]` (`ouroboros-consensus/.../HardFork/Combinator/Serialisation/`,
`HardForkApplyTxErrFromEra`/`WrongEra`). A text string where a list is expected ⇒ `expected list len`
at byte 2. So **every rejection breaks the client** (the accept path `[1]` is fine — M4.2).

**Fix — exact wire shape (from `ouroboros-consensus` HardFork/Combinator/Serialisation):**
`encodeNodeToClient (HardForkApplyTxErr) = dispatchEncoderErr = encodeEitherMismatch version ·
encodeNS`. For a normal single-era error (`HardForkApplyTxErrFromEra`, the common case):
- `encodeNS` (`Common.hs`) = `encodeListLen 2 ‖ encodeWord8 eraIndex ‖ <eraApplyTxErr>` — a 2-element
  array `[eraIndex, eraApplyTxErr]`. Conway's `eraIndex` = 6 (Byron 0 … Conway 6, Dijkstra 7).
- `encodeEitherMismatch` wraps that (the `Right`/era-error branch vs the `Left`/`MismatchEraInfo`
  wrong-era branch); confirm its exact framing against `encodeEitherMismatch` before implementing.
- the inner `<eraApplyTxErr>` = Conway `ApplyTxError (NonEmpty ConwayLedgerPredFailure)` — the deep
  ledger-error sum. cardano-cli decodes it fully, so it must be structurally valid.

**Two-part implementation (non-trivial):** (1) bean's `Mempool`/`LedgerValidator` must emit
*structured* failures (it currently returns reason **strings** — `Mempool.Rejected(String)`), at
least for the errors it actually produces (e.g. `BadInputsUTxO`, fee/value, witness); (2) encode them
in the shape above. Until then, the **accept path is unaffected** and is the only path the on-chain
tooling exercises (proven: 10 BEAN margin re-regs + JAVA0–9 registrations all accepted + landed via
bean).

## Complete wire spec — derived end-to-end from source (2026-06-19)

Traced the full nesting for the **primary** reject bean produces (`input not found in UTxO` =
`BadInputsUTxO`), reading the actual encoders (not inferred). Every level uses the ledger `Sum n !> To`
coder = `encodeListLen (1+args) ‖ encodeWord tag ‖ args`, i.e. a `[tag, …]` array.

| Level | Type . constructor | Source | Wire |
|---|---|---|---|
| outer | `encodeEitherMismatch` `Right` (enabled) | `Common.hs:556` | `encodeListLen 1 ‖ enc` → `[ … ]` |
| NS | `encodeNS` | `Common.hs:409` | `encodeListLen 2 ‖ word8 idx ‖ inner` → `[idx, inner]`; **Conway idx = 6** |
| ApplyTxError | `ApplyTxError [pf]` (enc ver ≥9) | `Shelley/API/Mempool.hs:245` | `encCBOR failures` = **def-len list** `[pf, …]` |
| LEDGER | `ConwayLedgerPredFailure.ConwayUtxowFailure x` | `Conway/Rules/Ledger.hs:161` | `Sum 1` → `[1, x]` |
| UTXOW | `BabbageUtxowPredFailure.UtxoFailure x` | `Babbage/Rules/Utxow.hs:156` | `Sum 2` → `[2, x]` |
| UTXO | `BabbageUtxoPredFailure.AlonzoInBabbageUtxoPredFailure x` | `Babbage/Rules/Utxo.hs:451` | `Sum 1` → `[1, x]` |
| UTXO (Alonzo) | `AlonzoUtxoPredFailure.BadInputsUTxO ins` | `Alonzo/Rules/Utxo.hs:609` | `Sum 0` → `[0, ins]` |
| Set | `EncCBOR (Set a)` = `encodeSet` | `Encoder.hs:476`, `EncCBOR.hs:785` | enc ver **≥2 ⇒ plain array, NO 258 tag** (exact-len ≤23 elems, indef >23) |
| TxIn | `TxIn txId ix` | `core/TxIn.hs:108` | `encodeListLen 2 ‖ encCBOR txId ‖ encCBOR ix` → `[bstr32, uint]` |

So a single-input `BadInputsUTxO` rejection encodes to:

```
81                      # [1]  encodeEitherMismatch Right
  82                    #   [2]  encodeNS
    06                  #     6   Conway era index
    81                  #     [1]  ApplyTxError — 1 failure (def-len)
      82                #       [2]  ConwayUtxowFailure
        01            #         1
        82            #         [2]  UtxoFailure
          02          #           2
          82          #           [2]  AlonzoInBabbageUtxoPredFailure
            01        #             1
            82        #             [2]  BadInputsUTxO
              00      #               0
              81      #               [1]  Set TxIn (1 elem, no 258 tag)
                82    #                 [2]  TxIn
                  58 20 <32-byte txid>  #   bstr32 TxId
                  <uint ix>             #   output index
```

`Set`-tag caveat resolved: the ledger `encodeSet` only prefixes tag 258 for encoding version **< 2**;
Conway (≥9) emits a **plain array**. (Tx-*body* sets in Conway do carry 258 via a different era codec —
not this predicate-failure path.)

**Still recommend** validating the assembled bytes against a **real cardano-node reject** (oracle:
submit a known-bad-input tx to the stock node, capture the `MsgRejectTx` mux bytes) before flipping the
default — cheap insurance on the deep nesting. The structure + tags above are read directly from the
pinned source, so the encoder can be built + unit-tested against this spec now; the oracle check is the
final gate.

## (a) Live oracle check vs cardano-cli 10.15.1 (2026-06-19) — envelope ✓, inner needs the DEPLOYED Conway types

Submitted a bad-input tx through the deployed bean (9fd3df77) via an ssh Unix-socket forward
(`ssh -L /tmp/bean-d2.sock:~/bean/db/preview/node.socket darwin-2`) + local `cardano-cli 10.15.1
transaction submit`. Result moved from the old failure **`DeserialiseFailure 2 "expected list len"`**
(byte 2 — the text-string bug) to **`HardForkApplyTxErr … DeserialiseFailure 11 "expected bytes"`** —
i.e. cardano-cli now **recognises the reply as a `HardForkApplyTxErr`** and decodes the whole outer
envelope (era index 6, the NS, the ApplyTxError list, the first pred-failure tags) before failing
**deep** at byte 11. So the **outer envelope + era-NS framing are correct** (the main #42(B) fix).

The byte-11 divergence is a **ledger-version mismatch in the inner failure**: my encoding follows my
**local** cardano-ledger checkout (`a2d242d3b`), where `EraRule "UTXO" Conway = BabbageUTXO` ⇒ the path
`ConwayUtxowFailure(1) → BabbageUtxow.UtxoFailure(2) → BabbageUtxo.AlonzoInBabbage(1) →
AlonzoUtxo.BadInputsUTxO(0) → Set`. But the **deployed** Conway (cardano-cli 10.15.1) uses
**Conway-native** failures — confirmed in `cardano-node` tracing (`Tracing/Era/Shelley.hs`):
`ConwayUtxowPredFailure` (line 1424) and **`ConwayUtxoPredFailure.BadInputsUTxO badInputs` directly**
(line 1313) — i.e. **no `AlonzoInBabbage` wrapper**, and different `Sum` tags. My encoding has an extra
nesting level + stale tags ⇒ misaligns at the `BadInputsUTxO` tag (byte 11), where cardano-cli's
Conway-native decoder is already expecting the `Set`'s `TxIn` bytes.

### #45 — inner encoding FIXED to the deployed Conway-native types (2026-06-19)

Re-derived the inner failure from the **current** cardano-ledger source (master ≈ node 10.6 /
cardano-cli 10.15) and rewrote `HardForkApplyTxErrCodec`:

| level | source | Sum tag | was (Babbage path) |
|---|---|---|---|
| `ConwayLedgerPredFailure.ConwayUtxowFailure` | `Conway/Rules/Ledger.hs` | **1** | 1 (same) |
| `ConwayUtxowPredFailure.UtxoFailure` | `Conway/Rules/Utxow.hs` | **0** | Babbage 2 |
| `ConwayUtxoPredFailure.BadInputsUTxO` | `Conway/Rules/Utxo.hs` | **1** | Alonzo 0 (+ extra `AlonzoInBabbage` level) |
| `ConwayUtxoPredFailure.FeeTooSmallUTxO` | `Conway/Rules/Utxo.hs` | **5** (`Mismatch`, ToGroup) | Alonzo 4 |
| `NonEmptySet TxIn` | `Encoder.hs` `encodeSet` | **tag 258** + array | (wrongly untagged) |

The **set-258** was the subtle one: the current `encodeSet` is a *three*-way split —
`ifEncodingVersionAtLeast 2 (ifEncodingVersionAtLeast 9 (encodeTag 258 <> varLen) varLen) (tag<>exact)`
— so **enc ver ≥ 9 (Conway) re-adds tag 258**; my stale checkout (`a2d242d3b`) only had the ≤2-way
split (untagged), which is why the earlier encoding mismatched. So:

```
BadInputsUTxO = [ [6, [ [1,[0,[1, 258([ [txid,ix], … ]) ]]] ]] ]
```

Implemented + golden/structural tests updated (`HardForkApplyTxErrCodecTest`, 7/7 green;
`Regression_42` green). The `FeeTooSmall` Mismatch field order is source-derived (swapped → expected,
supplied) but flagged in-code as not-yet-oracle-confirmed.

**Live oracle re-verify — PASSED ✅ (2026-06-19).** Ran a **throwaway second bean** (`667b0e9e`, the
#45 build) on darwin-2 in its own dir (`~/bean2`, separate db/socket, no `--listen`/`--producer`, so
the forging producer was untouched), forwarded its N2C socket, and submitted the bad-input tx with
`cardano-cli 10.15.1`. It now decodes the reject **completely**:

```
ShelleyTxValidationError ShelleyBasedEraConway (ConwayApplyTxError (ConwayUtxowFailure
  (UtxoFailure (BadInputsUTxO (NonEmptySet (fromList [TxIn (TxId "000…000") (TxIx 0)])))) :| []))
```

No more `DeserialiseFailure` — the structured `BadInputsUTxO` (and the offending input) print in
human-readable form. So the Conway-native nesting (UtxoFailure 0, BadInputsUTxO 1) **and the set-258
tag** are confirmed correct end-to-end.

**`FeeTooSmall` also oracle-confirmed (same session).** Submitting a `fee=1` tx (which trips
`requireMinFee` *before* the input check) decoded as `FeeTooSmallUTxO Mismatch (RelGTEQ) {supplied:
Coin 1, expected: Coin 163829}` — i.e. our `[5, minFee, theFee]` (= `[5, expected, supplied]`,
swapped) is exactly right (submitted fee 1, computed min 163829). **So both structured errors bean
emits — `BadInputsUTxO` and `FeeTooSmallUTxO` — are now fully oracle-verified; #42(B) has no
un-confirmed structured path left.**

**Implementation plan (TDD, smallest-useful-first):**
1. `ConwayApplyTxErr` sealed type in `ledger-conway` (start: `BadInputsUtxo(List<TxIn>)`), + a
   `HardForkApplyTxErrCodec` producing the bytes above. Unit test = the structural golden above.
2. Refactor `Mempool.Rejected(String)` → carry the structured error for the cases bean produces
   (BadInputsUTxO first; keep a string fallback for the long tail).
3. Wire `NodeToClientServer.admit` to emit the HardFork wrapper instead of `writeText(reason)`.
4. Live verify: `cardano-cli` submit a bad-input tx through bean → it prints the decoded
   `BadInputsUTxO` instead of dying with `expected list len`.

## #102 — full enumeration of the rejections bean's *validator* actually produces (2026-06-29)

#42(B) wired only the two rejections the cli submit path first surfaced (`BadInputsUtxo`,
`FeeTooSmall`); the other **29** `LedgerValidator` rejection sites still fell back to the legacy text
string (which breaks the client). #102 closes that **producing-side** gap: every phase-1 rejection
`LedgerValidator` can raise now carries the matching structured `ConwayApplyTxErr` (the
`HardForkApplyTxErrCodec` already modelled them all — the gap was the validator → structured mapping,
not the codec). Enumerated + wired, with the cardano-ledger Conway citation per cause:

| Validator rejection | `ConwayApplyTxErr` | cardano-ledger Conway failure (Sum tag) |
|---|---|---|
| empty input set | `InputSetEmpty` | `ConwayUtxoPredFailure.InputSetEmptyUTxO` (UTXO 4) |
| spend / collateral input absent | `BadInputsUtxo` | `ConwayUtxoPredFailure.BadInputsUTxO` (UTXO 1) |
| fee < minFee | `FeeTooSmall` | `ConwayUtxoPredFailure.FeeTooSmallUTxO` (UTXO 5) |
| tx size > maxTxSize | `MaxTxSize` | `ConwayUtxoPredFailure.MaxTxSizeUTxO` (UTXO 3) |
| slot outside validity interval | `OutsideValidityInterval` | `ConwayUtxoPredFailure.OutsideValidityIntervalUTxO` (UTXO 2) |
| value not conserved (coin) | `ValueNotConserved` | `ConwayUtxoPredFailure.ValueNotConservedUTxO` (UTXO 6) |
| output < min-UTxO | `BabbageOutputTooSmall` | `BabbageOutputTooSmallUTxO` (UTXO 21) |
| output value > maxValueSize | `OutputTooBig` | `OutputTooBigUTxO` (UTXO 11) |
| too many collateral inputs | `TooManyCollateralInputs` | `TooManyCollateralInputs` (UTXO 18) |
| exec units > maxTxExUnits | `ExecutionUnitsTooLarge` | `ExUnitsTooBigUTxO` (UTXO 14) |
| collateral balance not ada-only | `NonAdaCollateral` | `CollateralContainsNonADA` (UTXO 15) |
| collateral not balanced | `IncorrectTotalCollateral` | `IncorrectTotalCollateralField` (UTXO 20) |
| insufficient collateral | `InsufficientCollateral` | `InsufficientCollateral` (UTXO 12) |
| phase-2-failed tx, no collateral | `NoCollateralInputs` | `NoCollateralInputs` (UTXO 19) |
| output on wrong network | `WrongNetwork` | `ConwayUtxoPredFailure.WrongNetwork` (UTXO 7) |
| invalid vkey witness | `InvalidWitnesses` | `InvalidWitnessesUTXOW` (UTXOW 1) |
| missing required vkey witness | `MissingSignatories` | `MissingVKeyWitnessesUTXOW` (UTXOW 2) |
| missing script witness | `MissingScripts` | `MissingScriptWitnessesUTXOW` (UTXOW 3) |
| extraneous script witness | `ExtraneousScripts` | `ExtraneousScriptWitnessesUTXOW` (UTXOW 9) |
| native script not satisfied | `FailingNativeScripts` | `ScriptWitnessNotValidatingUTXOW` (UTXOW 4) |
| proposal deposit incorrect | `GovernanceProposalDepositMismatch` | `ConwayGovPredFailure.ProposalDepositIncorrect` (GOV 4) |
| proposal return acct wrong net | `ProposalNetworkMismatch` | `ProposalProcedureNetworkIdMismatch` (GOV 2) |
| zero treasury withdrawal | `ZeroTreasuryWithdrawals` | `ZeroTreasuryWithdrawals` (GOV 15) |
| treasury wdrl acct wrong net | `TreasuryWithdrawalNetworkMismatch` | `TreasuryWithdrawalsNetworkIdMismatch` (GOV 3) |
| disallowed voter | `DisallowedVoters` | `ConwayGovPredFailure.DisallowedVoters` (GOV 5) |

**Closed by NDC-5 (g)** (were text-fallback; each now carries the structured failure, text unchanged):
- **multi-asset not conserved** (`assetMismatch` in `requireValueConservation` and the priced
  chain-invalid variant) — `ValueNotConserved` now carries both whole MaryValues (consumed = inputs
  plus the positive mint, produced = outputs plus the burn; Mary `UTxO.hs`) with the coin sides when
  those are known. Still text-only: the pool-registration carve-out (no cert state, coin sides
  unknown) and a coin sum of 2^64 or more. A coin-only imbalance of a transaction that moves tokens
  still carries empty bundles (unchanged).
- **tx-body `network_id` mismatch** (`requireBodyNetworkId`) — `WrongNetworkInTxBody` (Conway UTXO 16
  `[16, expected, supplied]`; Dijkstra 15 `[15, [supplied, expected]]`).
- **withdrawal reward-account wrong network** (`requireNetwork`) — `WrongNetworkWithdrawal` (UTXO 8,
  every offending account as a set), attached below the Dijkstra major only: the Dijkstra UTXO sum has
  no such constructor, so a Dijkstra-major rejection stays text.
- **proposal return account not registered** (`requireGovernanceProposals`) —
  `ProposalReturnAccountDoesNotExist` (GOV 16, both trees).
- **bootstrap witnesses**: a bad Byron witness signature is `InvalidWitnesses [bwKey]`, a Byron input
  without its bootstrap witness is `MissingSignatories [address root]`. Shape, redeem-address and
  network refusals stay text (upstream refuses those in the decoder).
- **negative collateral balance** — `InsufficientCollateral` carries the signed balance (was a text
  guard).

What remains text is flagged in-code; the long tail of complex-argument failures the codec models on the
**decode** side (for the Ogmios reject classifier) but which bean's own validator does not yet
*produce* are unaffected.

**Tests:** `LedgerValidatorStructuredRejectTest` (one vector per enumerated cause; asserts the
structured subtype + fields, that it encodes to a HardFork CBOR **array**, and that it round-trips
back through `decodeFirst`); the byte-level goldens + exact Sum tags stay in
`HardForkApplyTxErrCodecTest`; `Regression_42` strengthened (the empty-input set now positively
surfaces `InputSetEmpty`, still never `BadInputsUtxo`).

## (A) Why bean rejected — `input not found in UTxO`

bean rejected because the tx input `1a809ff9…#0` was "not found in UTxO" — yet that is the exact
input bean's **own** `query utxo` served when the tx was built. Caveat: the capture above was while
the node was **mid-catch-up / wedged** (see [[restart-stuck-on-fork]]), so its UTxO view was behind
the tip and legitimately lacked the recent wallet change output. **The at-tip reason is not yet
confirmed** — the producer is currently stuck on a fork and cannot reach the tip for a clean re-test.

Two hypotheses to disambiguate once the node is at the tip:
1. **Benign:** at the tip bean *does* have the input → it accepts (the original failure was the
   transient catch-up state). Then (A) is "don't submit against a not-caught-up node".
2. **Real bug:** at the tip bean still says "input not found" → the **mempool's validation UTxO ≠ the
   `query utxo` view** (`Mempool` full-validation `tipUtxo` vs the `SnapshotUtxo` that LocalStateQuery
   serves). A client that builds against `query utxo` then can never submit. Then fix = keep the two
   UTxO views consistent (the mempool must validate against the same live UTxO the query reports).

## Build/submit path that works (bean-only)

`transaction build` and `query stake-pools` against bean **hang** (bean doesn't serve the
deposit-sizing query, tag 10). The working bean-only flow: **`build-raw`** + bean's `query utxo` +
`query protocol-parameters` (both served) → sign → **`transaction submit` via bean**. The build
succeeds; the *submit* is what hits (A)/(B) above.

## Test plan (+/- + regression)

- **(B) encoding** — *positive:* a rejection encodes to a CBOR list that re-decodes as a
  `HardForkApplyTxErr` (era index + an ApplyTxErr); assert structure/round-trip. *negative:* a null /
  empty reason still produces a well-formed reject. *regression:* the "text string" reply must never
  recur (assert the reason's CBOR major type is array, not text).
- **(A) UTxO view** — *positive:* a valid tx whose input is in the live UTxO is **accepted**.
  *negative:* a tx spending a genuinely-absent input is rejected `input not found`. *regression:* a
  tx whose input is present in `query utxo` is **not** rejected `input not found` by the mempool
  (pins the two-views-consistent invariant) — only meaningful once confirmed against an at-tip node.

Diagnostic groundwork landed: `6d6d4a54` (log the verdict). The encoding + at-tip diagnosis remain.
