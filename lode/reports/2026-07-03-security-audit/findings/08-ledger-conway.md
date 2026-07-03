---
type: Report
title: "LEDGER findings"
---

# LEDGER findings

Scope: the Conway-era ledger — transaction/block CBOR decoders, phase-1 (UTXO/UTXOW)
validation, value/asset conservation, and the wiring of those into the accept path. Files
actually read in full or in the relevant parts: `ConwayTx.java`, `ConwayOutputCodec.java`,
`ConwayBlockBody.java`, `ConwayCbor.java`, `LedgerValidator.java`, `Witnessing.java`,
`NativeScript.java`, `NativeScriptDecoder.java`, `MultiAsset.java`, `Addresses.java`,
`ValueConservation.java`, `Transaction.java`, `ProtocolParams.java`, `Mempool.java` (admission
path), `Phase2Validator.java` (wiring), and the `cbor` module's `CborReader.readUInt` /
`readBigInteger` (dependency, out of assigned scope but load-bearing for the findings below).
Cross-checked byte formats/decode rules against the local cardano-ledger Haskell
(`eras/conway/.../TxBody.hs`, `eras/mary/.../Value.hs`, `eras/alonzo/.../TxSeq.hs`,
`.../Scripts.hs`, `libs/cardano-ledger-binary/.../Decoder.hs`, `libs/.../Coin.hs`).

The reward/epoch-boundary/σ/governance-ratification math (LedgerState epoch logic,
RewardsCalculator, GovState/Ratify/Enact, stake-distribution pipeline) was audited by a parallel
pass; its findings (IDs LEDGER-50+) are appended in the "Reward / epoch / governance" section
at the end.

---

### [HIGH] Block decoder does not enforce bodies==witnesses count, or aux/invalid index range
- **ID:** LEDGER-1
- **Location:** ConwayBlockBody.java:91-109 (esp. 100-106); cf. cardano-ledger `eras/alonzo/impl/src/Cardano/Ledger/Alonzo/TxSeq.hs:198-235`
- **Category:** consensus-correctness
- **Confidence:** high
- **Description:** cardano-node's `TxSeq` decoder is strict about the four parallel body segments:
  it `fail`s the deserialization when the number of transaction bodies `b` does not equal the
  number of witness sets `w` (`unless (b == w) (fail "different number of transaction bodies …")`),
  and it `fail`s when any `auxiliary_data` map key or any `is_valid`/invalid-transaction index is
  outside `0 .. b-1`. bean's `ConwayBlockBody.decode` pairs by index and enforces none of this:
  a body with no matching witness set silently gets `EMPTY_WITNESS_SET_BYTES` (line 102), extra
  witness sets are silently dropped, an out-of-range aux index just yields `null`
  (`auxByIndex.get(i)`), and an out-of-range invalid index is simply never matched by
  `invalid.contains(i)`.
- **Impact:** A block that cardano-node rejects at deserialization (mismatched body/witness counts,
  or out-of-range aux/invalid indices) can be decoded — and for a body that legitimately needs no
  witnesses, potentially validated and accepted — by bean. That is an accept-what-the-network-drops
  divergence: a chain split, or (if bean forges from such a mis-decoded state) a fork only bean
  follows. The substitute-empty-witness behavior can also mis-attribute witnesses if the segments
  are shifted.
- **Recommendation:** Before pairing, require `witnessBytes.size() == bodies.size()` and throw
  otherwise; validate every key of `auxByIndex` and every element of `invalid` is in
  `[0, bodies.size())` and throw on any out-of-range index — mirroring `TxSeq.hs`.

### [HIGH] Redeemer ex_units not bounded to Int64 at decode — accepts blocks node rejects & yields a negative budget
- **ID:** LEDGER-2
- **Location:** ConwayTx.java:1299-1300 and 1313-1314 (`long mem = r.readUInt(); long steps = r.readUInt();`); LedgerValidator.java:551-556 (`mem += rd.exUnitsMem()`); cf. cardano-ledger `eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Scripts.hs:697-712`
- **Category:** consensus-correctness
- **Confidence:** high
- **Description:** cardano-node's `DecCBOR ExUnits` rejects at decode any `mem` or `steps` value
  `> maxBound :: Int64` (2^63-1): `when (x > fromIntegral (maxBound :: Int64)) (cborError …)`.
  bean reads each with `readUInt()`, which returns a plain signed `long` and silently produces a
  negative value for anything in `(2^63-1, 2^64-1]` (see `CborReader.readUInt` doc). No bound
  check is applied. Two consequences: (a) a tx/block whose declared ex_units exceed Int64 is
  rejected by the node but accepted (decoded) by bean; (b) the resulting negative value bypasses
  bean's own `requireExUnits` (a negative sum is `< maxTxExUnits`, so `ExUnitsTooBigUTxO` never
  fires) and is then handed to the CEK machine as the declared budget ceiling
  (`new ExBudget(redeemer.exUnitsSteps(), redeemer.exUnitsMem())`, Phase2Validator.java:165).
- **Impact:** Accept-what-the-node-rejects (chain split) on a crafted redeemer; and a
  negative/garbage phase-2 budget that changes evaluation outcome vs the node (the tx that should
  be `ExUnitsTooBigUTxO`/invalid may instead be treated as valid or fail differently).
- **Recommendation:** In `decodeRedeemers`, reject `mem`/`steps` outside `[0, 2^63-1]` at decode
  (read via `readBigInteger` and range-check, or add a bounded `readUInt63`), matching `decNat`.

### [HIGH] Mint amount not bounded to signed Int64 — accepts a mint quantity node rejects
- **ID:** LEDGER-3
- **Location:** ConwayOutputCodec.java:322,344-348 (`decodeMultiAsset` mint domain, only checks `signum()==0`); cf. cardano-ledger `eras/mary/impl/src/Cardano/Ledger/Mary/Value.hs:366-393` (`decodeIntegerBounded64`)
- **Category:** consensus-correctness
- **Confidence:** high
- **Description:** The Conway CDDL mint amount is `nonZeroInt64`; cardano-node's
  `decodeIntegerBounded64` enforces `minBound::Int64 <= x <= maxBound::Int64` and `x /= 0`, failing
  with "overflow when decoding mint field" otherwise. bean's `decodeMultiAsset(mint=true)` reads
  `r.readBigInteger()` — which yields the full `[-2^64, 2^64-1]` range — and only rejects `0`
  (`requireAmountDomain`). The int64 bound is never enforced (the code comment even says
  "nonZeroInt64 (signed, non-zero)" but the check is missing).
- **Impact:** A block/tx carrying a mint amount in `(2^63-1, 2^64-1]` or `[-2^64, -2^63)` is
  rejected at decode by cardano-node but accepted by bean — accept-what-the-node-rejects → chain
  split. (Output-asset `positive_coin` amounts are, by contrast, correctly bounded: `readBigInteger`
  caps major-0 at 2^64-1 and `requireAmountDomain` rejects `<= 0`, matching `decodePositiveCoin`'s
  `decodeWord64`.)
- **Recommendation:** In `requireAmountDomain(mint=true)` reject any `amount` outside
  `[Long.MIN_VALUE, Long.MAX_VALUE]` (`amount.bitLength() > 63` with sign handling), throwing.

### [HIGH] Value-map decoders silently merge/accept duplicate keys that Conway rejects (multiasset, withdrawals)
- **ID:** LEDGER-4
- **Location:** ConwayOutputCodec.java:299-341 (`decodeMultiAsset` uses `quantities.merge(…, BigInteger::add)`); ConwayTx.java:910-932 (`sumWithdrawals` just sums); CostModels.java:85,89 (`m.put((int) readUInt(), …)`); Governance.java:411-431 + 296/346/470/507 (`put` on votes/anchors/etc.); ConwayCbor.java:89-108,126-137 (the `forEachByteKey` / `forEachMapEntry` combinators and the misleading comment on `forEachMapEntryNoDuplicateKeys`); cf. cardano-ledger `libs/cardano-ledger-binary/.../Decoder.hs:738-747` (`decodeMap` → `decodeMapEnforceNoDuplicates` at version ≥9) and `eras/mary/.../Value.hs:337-346`, `libs/cardano-ledger-core/.../Address.hs:945-947` (Withdrawals derives DecCBOR from `Map`)
- **Category:** consensus-correctness
- **Confidence:** high
- **Description:** At Conway (decoder version ≥9) every ledger `Map` — the multiasset policy map,
  its inner asset map, and the withdrawals map — is decoded with `decodeMapEnforceNoDuplicates`,
  which **fails** on any repeated key. bean's `decodeMultiAsset` folds duplicate `(policyId,
  assetName)` entries with `quantities.merge(…, BigInteger::add)` (silently summing), and
  `sumWithdrawals` sums duplicate reward accounts without detecting the repeat. The
  `ConwayCbor.forEachMapEntryNoDuplicateKeys` doc explicitly says NOT to use dup-rejection for
  "withdrawals, multiasset, cost-models, governance/committee maps … where the node's decoder is
  not SparseKeyed" — but that premise is wrong for Conway v9+: those maps DO enforce no-duplicates.
- **Impact:** A block/tx with a duplicate policy id, duplicate asset name, or duplicate withdrawal
  reward account is rejected at decode by cardano-node but accepted by bean (and its quantities
  silently merged) → accept-what-the-node-rejects → chain split. **Confirmed systemic:** the same
  silent-overwrite/merge pattern is present in `CostModels.decode` (CostModels.java:85,89 —
  `m.put((int) r.readUInt(), …)` overwrites a duplicate Plutus-language id) and in the governance
  decoders (`Governance.java:411-431` votes/anchors, and the other `forEachMapEntry` uses at 296/346/470/507
  → `put`), both of which decode network-sourced gov data (cost-model update actions, votes,
  proposals) that cardano-node decodes with `decodeMapEnforceNoDuplicates`.
- **Recommendation:** Enforce no-duplicate-keys for ALL Conway value maps: add dup detection to
  `forEachByteKey`, `forEachMapEntry` (Governance's local copy at Governance.java:615), the
  cost-models map, and `sumWithdrawals`, so a repeated key throws, matching
  `decodeMapEnforceNoDuplicates`. Correct the `ConwayCbor.forEachMapEntryNoDuplicateKeys` doc
  comment (its premise that these value maps are not no-dup-enforcing is wrong for Conway v9+).

### [HIGH] No `isMultiAssetSmallEnough` bound — accepts a value the node rejects and allows unbounded allocation
- **ID:** LEDGER-5
- **Location:** ConwayOutputCodec.java:299-341 (`decodeMultiAsset` — no size bound); cf. cardano-ledger `eras/mary/.../Value.hs:340,695-697` (`isMultiAssetSmallEnough`: `44*Σlen + 28*#policies <= 65535`, else `fail "MultiAsset too big to compact"`)
- **Category:** consensus-correctness, wire-parsing/DoS
- **Confidence:** high
- **Description:** cardano-node rejects any MultiAsset whose compact representation would exceed
  65535 bytes (`isMultiAssetSmallEnough`). bean's `decodeMultiAsset` applies no such bound: it will
  decode arbitrarily many `(policyId, assetName, quantity)` entries into a `HashMap` limited only by
  the input segment size.
- **Impact:** (1) Consensus: a value with a too-large multiasset is accepted by bean but rejected
  by the node → chain split. (2) DoS: on the block-fetch path (segments up to the mux's 16 MiB) an
  attacker can force decode of a very large multiasset map with no ledger-level cap, spending
  CPU/heap the node would reject early.
- **Recommendation:** After decoding a multiasset, compute `44*Σ(assetCount per policy) +
  28*#policies` and throw when it exceeds 65535, matching `isMultiAssetSmallEnough`.

### [MEDIUM] Empty-when-supplied collections not rejected (certs/withdrawals/mint/collateral/signers/refInputs/voting/proposals)
- **ID:** LEDGER-6
- **Location:** ConwayTx.java:351-395 (decodeBody keys 4,5,9,13,14,18,19,20 — none reject an empty collection); cf. cardano-ledger `eras/conway/impl/src/Cardano/Ledger/Conway/TxBody.hs:189-244` (`fieldGuarded (emptyFailure … "non-empty") null …`)
- **Category:** consensus-correctness
- **Confidence:** high
- **Description:** The Conway tx_body decoder rejects a **present-but-empty** value for keys 4
  (certificates), 5 (withdrawals), 9 (mint), 13 (collateral inputs), 14 (required signer hashes),
  18 (reference inputs), 19 (voting procedures), and 20 (proposal procedures) — each is a
  `fieldGuarded … null` that `fail`s the decode. bean decodes each of these to an empty
  list/EMPTY/0 without throwing (e.g. key 9 → `MultiAsset.EMPTY`, key 5 → total 0, key 14 → empty
  list, key 18 → empty list).
- **Impact:** A tx that includes any of these keys with an empty collection is rejected at decode by
  cardano-node but accepted by bean — accept-what-the-node-rejects. Reachable both on the follow
  path (a crafted block tx) and on the mempool/diffusion path.
- **Recommendation:** After decoding each of those keys, throw when the resulting collection is
  empty (mint == EMPTY, withdrawals map size 0, etc.), mirroring the `emptyFailure` guards.

### [MEDIUM] Treasury donation (key 22) accepts zero; node requires non-zero
- **ID:** LEDGER-7
- **Location:** ConwayTx.java:395 (`case 22 -> donation[0] = r.readUInt();`); cf. cardano-ledger `eras/conway/impl/src/Cardano/Ledger/Conway/TxBody.hs:247-250` (`decodePositiveCoin … "Treasury Donation" "non-zero"`)
- **Category:** consensus-correctness
- **Confidence:** high
- **Description:** cardano-node decodes tx_body key 22 (treasury donation) with `decodePositiveCoin`,
  which rejects `0` ("Treasury Donation must be non-zero when supplied"). bean reads it with a bare
  `readUInt()` and accepts a zero donation.
- **Impact:** A tx carrying `22: 0` is rejected at decode by the node but accepted by bean →
  accept-what-the-node-rejects.
- **Recommendation:** Reject a zero (and any ≥2^63, per the coin note) donation at decode.

### [MEDIUM] Collateral min-fee arithmetic can overflow `long` (multiplication before compare)
- **ID:** LEDGER-8
- **Location:** LedgerValidator.java:346-353 (`collected * 100 < minFee * pparams.collateralPercentage()` and `required = (minFee * pct + 99) / 100`)
- **Category:** logic-bug, consensus-correctness
- **Confidence:** medium
- **Description:** The insufficient-collateral check multiplies `long`s without overflow protection.
  `minFee` grows with `refScriptsSize` (a block-path, resolved-input–derived quantity) and
  `collected` is `collateralIn - returned` (attacker-influenceable via collateral UTxO). A product
  ≥2^63 wraps negative, which can flip `collected*100 < minFee*pct` the wrong way (either
  false-accepting insufficient collateral or false-rejecting sufficient collateral), and
  `required`'s computation can wrap too. cardano-node computes these over unbounded Integer.
- **Impact:** On adversarial (but in-range) collateral/fee magnitudes, bean's collateral-sufficiency
  verdict on a phase-2-failed tx can diverge from the node → wrong accept/reject of an invalid tx's
  collateral, a potential split. Lower likelihood because honest fees/collateral are far below 2^63.
- **Recommendation:** Use `Math.multiplyExact` / `BigInteger` (as `requireValueConservation`
  already does for coins) and treat overflow as the fail-closed side the node would take.

### [MEDIUM] Map/threshold keys read as truncating `(int) readUInt()` — off-grammar key can collide with a valid one
- **ID:** LEDGER-9
- **Location:** ConwayCbor.java:81-86 (`entry.read((int) r.readUInt())`); ConwayTx.java:377 (`networkId[0] = (int) r.readUInt()`), 515 (gov_action type), 547 (cert tag), 754/777 (credential/drep type), 1294-1295/1309-1310 (redeemer tag/index); NativeScriptDecoder.java:95,103 (native_script tag, n_of_k threshold)
- **Category:** wire-parsing/DoS, consensus-correctness
- **Confidence:** medium
- **Description:** Numerous decoders narrow a CBOR uint to `int` with `(int) r.readUInt()`. A uint
  ≥2^32 whose low 32 bits land on a valid discriminant is silently truncated to that valid value.
  E.g. a tx_body map key `0x100000002` truncates to `2` (fee); a cert tag `0x100000000` truncates
  to `0` (bare stake_registration). Because the surrounding decoders are otherwise "strict"
  (unknown key/tag → throw), a truncation that maps an off-grammar key onto a valid one converts a
  node-reject into a bean-accept. `forEachMapEntryNoDuplicateKeys` also uses `Integer` keys, so a
  truncation can collide with a real key and either mask a duplicate or trip the dup check
  incorrectly.
- **Impact:** Accept-what-the-node-rejects on crafted (large-tagged) wire values; the exact
  exploitability depends on whether the node's tag/key decoders reject ≥ their small ranges before
  truncation (they generally do), so this is a defense-in-depth correctness gap rather than a
  proven live split. `networkId` truncation in particular can turn a huge declared network id into
  0/1.
- **Recommendation:** Read discriminants/keys with a checked narrowing (reject any value ≥ the
  valid domain, or ≥ Integer range) before switching on them.

### [LOW] `listHeader` for native-script sub-lists tolerates any tag, not only 258
- **ID:** LEDGER-10
- **Location:** NativeScriptDecoder.java:116-121 (`if (peekMajorType()==6) r.readTag();` — swallows any tag); contrast ConwayCbor.requireSetTag258 used everywhere else
- **Category:** consensus-correctness
- **Confidence:** low
- **Description:** Every other set decode in the ledger calls `requireSetTag258` (rejects a non-258
  tag, matching cardano-ledger `decodeSetTag`). The native-script sub-script list decoder instead
  swallows *any* major-type-6 tag. Whether the node ever tags a native-script sub-list is unclear,
  but if it does, a wrong tag that the node rejects would be accepted here.
- **Impact:** Possible minor accept-what-the-node-rejects on a mis-tagged native-script list.
  Low confidence — needs confirmation of whether native_script lists are set-encoded upstream.
- **Recommendation:** Use `requireSetTag258` (or drop the tag tolerance entirely if native-script
  lists are never set-tagged) for consistency with the rest of the decoders.

### [LOW] Reference-script min-fee tier loop can build a large exponential `Ratio` on a big refScriptsSize
- **ID:** LEDGER-11
- **Location:** ProtocolParams.java:282-292 (`tierRefScriptFee` — `curTierPrice = curTierPrice.multiply(1.2)` per 25600-byte stride)
- **Category:** resource-exhaustion
- **Confidence:** low
- **Description:** `tierRefScriptFee` multiplies the tier price by 1.2 (an exact `Ratio`) once per
  25600-byte stride. `refScriptsSize` is the summed originalBytes of resolved reference scripts;
  for a very large aggregate the loop runs many iterations and `curTierPrice`'s BigInteger
  numerator/denominator grow exponentially, spending CPU/memory. It is ultimately bounded by prior
  block/UTxO sizes, so this is not clearly unbounded, but the growth is exponential in tier count.
- **Impact:** Potential CPU/heap spike when validating a tx that resolves a very large total
  reference-script size; matches the node's algorithm so not a divergence, only a cost concern.
- **Recommendation:** Cap the tier iterations or short-circuit once the accumulated fee exceeds the
  fee ceiling the tx can pay; confirm the node bounds the total ref-scripts size (it caps at
  ~200 KiB) and mirror that bound.

### [INFO] Malformed/Byron output addresses skip the network-id check
- **ID:** LEDGER-12
- **Location:** LedgerValidator.java:596-609 (`requireNetwork`) via Addresses.networkId (returns -1 for Byron/short addresses)
- **Category:** consensus-correctness
- **Confidence:** low
- **Description:** `Addresses.networkId` returns -1 (skip) for a Byron/bootstrap or too-short
  address, so `requireNetwork` does not network-check such outputs. cardano-node's
  `WrongNetworkUTxO` applies to Shelley addresses; a genuinely malformed address would instead have
  been rejected earlier at address decode by the node. bean holds the address as raw bytes and does
  not otherwise validate its structure here.
- **Impact:** Marginal leniency; unlikely to cause a split because a malformed address generally
  fails elsewhere. Flagged for completeness.
- **Recommendation:** Confirm bean rejects structurally-invalid output addresses somewhere on the
  accept path (address length/header validation) so this skip is only ever exercised on genuine
  Byron addresses.

### [MEDIUM] Byron/bootstrap witnesses are decoded and discarded — never verified, Byron-input spends unauthenticated
- **ID:** LEDGER-14
- **Location:** ConwayTx.java:1213-1217 (witness_set key 2 `bootstrap_witness` → `forEachItem(r, () -> r.readRawItem())`, dropped); LedgerValidator.java:924-927 (`requireWitnesses`: `cred == null → continue` skips Byron inputs); no verifier anywhere in ledger-conway/consensus; cf. cardano-ledger `libs/cardano-ledger-core/src/Cardano/Ledger/Keys/Bootstrap.hs:202-210` (`verifyBootstrapWit`)
- **Category:** consensus-correctness, crypto
- **Confidence:** high
- **Description:** bean decodes the `bootstrap_witness` set (Byron-address witnesses) but throws the
  bytes away, and `requireWitnesses` treats any input whose resolved payment credential is `null`
  (a Byron/bootstrap address — `Addresses.paymentCredentialOf` returns null for header bit 7) as
  needing no witness (`continue`). cardano-node verifies each bootstrap witness (`verifyBootstrapWit`:
  Ed25519 over the tx-body hash, plus reconstructing the Byron address from vkey+chaincode+attributes
  and matching it) and requires it for a Byron-address input. There is no bootstrap-witness
  verification anywhere in bean's ledger/consensus code.
- **Impact:** A transaction spending a Byron-era UTxO with a **missing or invalid** bootstrap
  witness is rejected by cardano-node but accepted by bean — accept-what-the-node-rejects (chain
  split), and an authorization bypass (it authenticates spending someone else's Byron funds): if
  bean ever forged from such a state it would include an unauthorized Byron spend. Exposure scales
  with the live Byron-UTxO surface (small on Preview/Preprod, real on mainnet — bean's from-genesis
  M8 goal explicitly targets mainnet).
- **Recommendation:** Decode bootstrap witnesses into `(vkey, signature, chainCode, attributes)`,
  verify each per `verifyBootstrapWit` (Ed25519 over the tx-body hash + Byron-address
  reconstruction), and require a valid bootstrap witness for every Byron-address input on the accept
  path; fail-closed when a Byron input lacks a matching valid bootstrap witness.

### [INFO] `WitnessSet` Javadoc lists wrong Conway witness-set keys
- **ID:** LEDGER-13
- **Location:** WitnessSet.java:24-34 (Javadoc); actual decoder ConwayTx.java:1190-1253 is correct
- **Category:** other
- **Confidence:** high
- **Description:** The `WitnessSet` class Javadoc documents keys as `2: plutus_v1_script,
  3: plutus_data, 4: redeemer, 5: plutus_v2, 6: plutus_v3`. The real Conway CDDL (and bean's actual
  decoder) is `2: bootstrap_witness, 3: plutus_v1, 4: plutus_data, 5: redeemer, 6: plutus_v2,
  7: plutus_v3`. Code is correct; only the doc is stale.
- **Impact:** None at runtime; a maintenance hazard that could mislead a future change.
- **Recommendation:** Fix the Javadoc to the Conway keys.

---

## Reward / epoch / governance findings (parallel pass, IDs LEDGER-50+)

_Produced by an independent deep read of RewardsCalculator/Rewards/RewardUpdate/Pots,
LedgerState (epoch boundary + σ pipeline + rollback), IncrementalStake, the stake-snapshot/
delegation/pool-distribution files, and the full governance set (Governance/GovState/Ratify*/
Enact/VoteTally/…), cross-checked against cardano-ledger `Rewards.hs` and the Conway RATIFY/ENACT
rules. Three INFO entries are deliberate negatives recording that the pure reward/σ arithmetic,
the vote-tally/threshold/pparam-group logic, and the rollback undo journaling were genuinely
audited and found sound — the substantive gaps are in the governance-enactment WIRING._

### [MEDIUM] Enacted TreasuryWithdrawals never debit the treasury pot
- **ID:** LEDGER-50
- **Location:** RatifyLoop.java:164-172 (enactInto), Enact.java (no treasury handling), LedgerState.java:158/1044 (pots)
- **Category:** consensus-correctness
- **Confidence:** high
- **Description:** `RatifyLoop.enactInto` maps `TreasuryWithdrawals` to the `default -> pparams` arm, i.e. it is treated as inert. Nowhere in the enactment path is the treasury pot decremented for an enacted treasury withdrawal, nor is the withdrawn coin credited to the target reward accounts. `RatifyLoop`'s own class doc admits `withdrawalCanWithdraw` is "taken as satisfied" and that bean "does not decode withdrawal amounts" for enactment — but the amounts ARE decoded (`Governance.decodeTreasuryWithdrawals` keeps `coins`/`totalWithdrawal`), they are simply never applied. cardano-ledger's ENACT for a treasury withdrawal moves `totalWithdrawal` out of the treasury into the named reward accounts.
- **Impact:** After any enacted TreasuryWithdrawals, bean's tracked treasury pot over-counts by the withdrawn total and the target reward accounts are under-credited. The reward-account under-credit is a σ *reward-half* error (the exact class as #158), so it can shift a marginal pool's σ and, in enforce mode, false-reject an otherwise-canonical block; the treasury drift also corrupts any served treasury value and pot-conservation checks. On Preview/Preprod where treasury withdrawals do occur this is a live divergence. (Partly mitigated today because recurring enactment is one-shot/gated — see LEDGER-51 — so few withdrawals are enacted by bean, but the primitive is wrong.)
- **Recommendation:** In the enactment path, on an enacted `TreasuryWithdrawals`, debit `pots.treasury()` by `totalWithdrawal` and credit each `(rewardAccount, coin)` to the corresponding reward balance via `mergeReward` (after SNAP, like the deposit returns), and gate enactment on the treasury being able to cover it (`withdrawalCanWithdraw`). Thread the treasury/reward mutation out of `RatifyLoop.Outcome` so `tickEpoch` can apply it reversibly.

### [MEDIUM] Live governance enactment is one-shot, not per-epoch
- **ID:** LEDGER-51
- **Location:** GovernanceEnactor.java:115-133 (applyBlock: `enacted = true` fires once), RatifyMonitor.java, LedgerState.java:1386-1416 (returnEnactedProposalDeposits "Currently unwired")
- **Category:** consensus-correctness
- **Confidence:** high
- **Description:** On the live follow path `GovernanceEnactor` enacts at exactly one boundary (`if (enacted) return;` then `enacted = true`), with an explicit class note that "later boundaries' distributions are stale". Consequently `returnEnactedProposalDeposits` is effectively unwired in shipped monitor mode (`enactedIdsForEpoch` returns empty — LedgerStateTracker.java:284), and an enacted action's deposit is returned late, at its *expiry* epoch, via `refundExpiredProposalDeposits`. Any second/third governance enactment (a later ParameterChange or HardForkInitiation) is not applied to the served pparams live.
- **Impact:** After the first enacted action, bean serves stale protocol parameters across subsequent governance changes, and enacted-action deposit returns are timed several epochs late (a transient σ reward-half under-count between enactment and expiry). This is a documented limitation (MEMORY notes "GovernanceEnactor is ONE-SHOT"), and the recurring path exists in the from-genesis replay (`GenesisStakingReplay`/`LedgerAccountingProjection`) but is gated off (`-Dcardano.bean.ratify.enact`) for the live node. It bounds correctness of the live pparams + deposit-return timing, not leader σ directly.
- **Recommendation:** Wire the recurring RATIFY/ENACT into the live boundary tick so enactment runs every epoch (feeding the enacted `GovActionId`s to `returnEnactedProposalDeposits` in lock-step with `tickEpoch`'s expiry pass), replacing the one-shot `GovernanceEnactor`. Until then, keep the limitation explicit in operator docs.

### [LOW] refundExpiredProposalDeposits ignores enactment when enact is unwired — deposits returned even for chain-enacted actions
- **ID:** LEDGER-52
- **Location:** LedgerState.java:1367-1383 (refundExpiredProposalDeposits), 1405-1416 (returnEnactedProposalDeposits)
- **Category:** logic-bug
- **Confidence:** medium
- **Description:** The two return paths are made mutually exclusive only by `returnEnactedProposalDeposits` removing the id from `proposalDeposits` before the expiry pass sees it. With the recurring enact gated off (LEDGER-51), `returnEnactedProposalDeposits` is never called with real ids, so *every* tracked proposal — including one the chain actually enacted (and whose deposit the chain already returned at enactment) — is instead returned by bean at its `expiresAfter` epoch. Correct amount, wrong (late) epoch, correct account. This is the #31 timing residual; note bean keeps returning a deposit for an action the chain removed by enactment, relying on the expiry epoch still being reached in bean's own tracking.
- **Impact:** Deposit-return σ reward-half timing is off by up to `govActionLifetime` epochs for any enacted (not expired) action; over a boundary where the chain returned at enactment and bean returns at expiry, bean's reward balances transiently diverge from the chain. Bounded and self-correcting at expiry; not a fork risk while phase-1 σ-reward checks stay monitor-only.
- **Recommendation:** Wire LEDGER-51; once enactment is per-epoch, `returnEnactedProposalDeposits` removes enacted ids so the expiry pass no longer double-schedules them. Add a regression asserting an enacted action's deposit returns at the enactment boundary, not expiry.

### [LOW] Committee/withdrawal RATIFY guards assumed satisfied — validCommitteeTerm and withdrawalCanWithdraw hard-coded true
- **ID:** LEDGER-53
- **Location:** RatifyLoop.java:49-53 (scope note), RatifyLoop.java:129-157 (no committee-term / treasury-coverage gate)
- **Category:** consensus-correctness
- **Confidence:** medium
- **Description:** `RatifyLoop.ratify` implements `prevActionAsExpected`, the delaying-action gate, and `acceptedByEveryone`, but omits two of `ratifyTransition`'s conjuncts: `validCommitteeTerm` (an `UpdateCommittee` whose members' terms exceed the max term is not enacted) and `withdrawalCanWithdraw` (a `TreasuryWithdrawals` exceeding the treasury is not enacted). Both are treated as always-true. An `UpdateCommittee` with an over-long term, or a withdrawal exceeding the treasury, would be enacted by bean where the chain rejects it.
- **Impact:** bean can ratify a governance action the chain does not, advancing its enacted-action chain / pparams incorrectly. Only reachable once recurring enactment is wired (LEDGER-51); today the live path enacts at most one boundary so exposure is minimal, but the engine used by the from-genesis replay (`enactForEpoch`) has the same gap.
- **Recommendation:** Add the `validCommitteeTerm` check (needs the committee max-term-length pparam + the action's added members' term epochs, both already decoded in `Governance.UpdateCommittee`) and a `withdrawalCanWithdraw` treasury-coverage check (treasury pot + `totalWithdrawal`) to the `accept` conjunction in `RatifyLoop.ratify`.

### [LOW] Live-tabled gov-action deposit tracking silently dropped when govActionLifetime is unseeded
- **ID:** LEDGER-54
- **Location:** LedgerState.java:644-657 (applyTransaction gov-proposal branch), 1146-1148 (seedGovActionLifetime), 212 (`govActionLifetime = -1`)
- **Category:** logic-bug
- **Confidence:** medium
- **Description:** In `applyTransaction`, a gov action tabled by a followed block is only tracked for a deposit return when `govActionLifetime >= 0 && currentEpoch() >= 0`. If the bootstrap seed did not call `seedGovActionLifetime` (or the snapshot lacked idx 26), `govActionLifetime` stays `-1` and every live-tabled proposal's deposit is never tracked — so its later return to the reward account (σ reward half) is silently missed. The seeded bootstrap proposals still return (they carry their own `expiresAfter`), so the gap is invisible in a snapshot-only test.
- **Impact:** On a follow where the lifetime pparam was not seeded, any post-snapshot proposal deposit is never returned to its reward account → a persistent σ reward-half under-count for that credential (the #158 class, but for live-tabled rather than seeded proposals). Depends on the seeding path always wiring `seedGovActionLifetime`; if it does, no impact.
- **Recommendation:** Verify the bootstrap seed always sets `govActionLifetime` (assert it is ≥ 0 after seeding, or derive it from the served pparams idx 26 at fold time). Log loudly if a proposal is tabled while the lifetime is unseeded rather than silently skipping.

### [INFO] No divide-by-zero / overflow issues in the reward math; degenerate denominators guarded
- **ID:** LEDGER-55
- **Location:** Rewards.java:59-265, RewardsCalculator.java:82-200, Ratio.java:32-45/130-143
- **Category:** arithmetic
- **Confidence:** high
- **Description:** The reward/σ arithmetic was audited for overflow and division-by-zero. Ada sums (`activeStake`, `poolStake`, `totalStake = maxSupply − reserves`, reward pots) stay well under `Long.MAX_VALUE` (max supply 45e15 < 9.2e18) and the wide intermediates (`optimalRewardExact`/`poolPotExact` → `BigInteger`, task #54) prevent the one place a product could exceed a `long`. Every rational denominator that could be zero is guarded (`efficiency` guards `slotCoeffInverse<=0`/`expectedBlocks==0`; `optimalRewardExact` guards `totalStake<=0`/`nOpt<=0`; `apparentPerformance`/`leaderRewardExact`/`memberRewardExact` guard `poolStake==0`/`totalStake<=0`; `Ratio` throws on a zero denominator, normalizes a negative one). `Ratio.floor`/`floorToLong` truncate-toward-zero == floor only for non-negatives, but every call site operates on a proven-non-negative term. Formulas (`maxPool`, leader/member split, ΔR1/ΔT1, deltaReserves) and ordering (SNAP→POOLREAP→deposit returns; reward-update before the mark freeze) match cardano-ledger `Rewards.hs` term-for-term.
- **Impact:** None — negative finding recording that the arithmetic sub-area is sound.
- **Recommendation:** None.

### [INFO] Vote tally, threshold selection, and enacted-pparam group indexing match upstream
- **ID:** LEDGER-56
- **Location:** VoteTally.java:65-235, RatifyThresholds.java:102-266, Enact.java:74-98/126-138
- **Category:** consensus-correctness
- **Confidence:** medium
- **Description:** Threshold comparison is `acceptedRatio >= threshold` (`>=`, not `>`) matching `dRepAccepted`/`spoAccepted`/`committeeAccepted`; abstain/no-confidence handling matches upstream (DRep: Yes→num+total, No/no-vote→total, Abstain→neither, always-abstain excluded, always-no-confidence in total and in num only for NoConfidence; SPO: abstain removed from denominator, HFI non-voter counts as No, bootstrap non-voter abstains, else defaultVote; committee by head count). Safe division returns `Ratio.ZERO` on a zero/negative total. `Enact.arrayIndexForUpdateKey` (`key<=11→key`, `16..33→key−3`, `12..15→−1`) correctly skips the non-updatable protocolVersion at idx 12 and matches the ConwayPParams record order; the DRep-group max-threshold for a ParameterChange folds an empty group to zero (auto-accept), matching upstream `foldMap max mempty`.
- **Impact:** None — negative finding for the ratification/enactment arithmetic (modulo the wiring/scope gaps in LEDGER-50/51/53).
- **Recommendation:** None; residual risk is *whether* the correct inputs are fed live (LEDGER-51), not in the pure functions.

### [INFO] Rollback/undo for reward, deposit, and snapshot state is precise and journaled
- **ID:** LEDGER-57
- **Location:** LedgerState.java:340-605 (recordUndo mutators), 616-658 (applyTransaction), 1418-1441 (rotateBlocks/recordedRotate), 1881-1895 (rollbackTo/undo)
- **Category:** consensus-correctness
- **Confidence:** medium
- **Description:** Every state-mutating helper records an inverse closure (`putDelegation`, `mergeReward`, `setPots`, `recordedProduce`/`recordedConsume`, `registerProposalDeposit`, `refundExpiredProposalDeposits`, `returnEnactedProposalDeposits`, `rotateBlocks`, `recordedRotate`, `reapRetiredPools`, `setDecentralisation`), applied LIFO per block; the withdrawal empty (#160) and MIR credits go through `mergeReward`, so they are reversible. Snapshot rotation restores the full mark/set/go triple + epoch. Two deliberate documented non-reversals: `poolRelays` (best-effort, never consensus) and the live `GovernanceEnactor`'s already-enacted pparams blob (re-armed only — reinforcing LEDGER-51 that the one-shot enactment is not rollback-exact).
- **Impact:** None for cert/stake/reward/pots state (precise undo). The gov-enactment pparam blob is the one non-precise reversal, captured under LEDGER-51.
- **Recommendation:** None beyond LEDGER-51.

---

## Notes / things that looked OK

- **ADA value conservation** (`LedgerValidator.requireValueConservation`, `ValueConservation`) is
  done over unsigned-64 `BigInteger` (`u64`) on the accept path, so a coin sum ≥2^63 cannot wrap a
  `long` to fabricate a false balance; the `long`-path helpers use `Math.addExact`/`multiplyExact`.
  Native-asset conservation uses `BigInteger` throughout. This is solid.
- **Output `positive_coin`** amounts are correctly bounded (readBigInteger caps at 2^64-1, `<=0`
  rejected) — matches `decodePositiveCoin`. Contrast the mint gap (LEDGER-3).
- **Hash-length strictness** (32-byte txid, 28-byte policy/pool/key hashes, 32-byte datum hash,
  29-byte reward account, ≤32-byte asset name) is enforced at decode — matches the node's non-
  truncating `Hash` decoder (the Poison-Piggy class). Good.
- **Duplicate set inputs** (TX-14) and the **optional 258 set tag** (F5) are handled correctly for
  the set-typed fields (inputs/collateral/reference inputs, signers, pool owners).
- **Duplicate keyed-map keys** for the *SparseKeyed* maps (transaction_body, witness_set) are
  rejected via `forEachMapEntryNoDuplicateKeys` (F3/F4) — matches the node's SparseKeyed decoder.
  (The value-map gap is LEDGER-4.)
- **Native-script decode + evaluation** are iterative (depth-safe, no StackOverflow), and the
  n_of_k threshold is range-checked in `build`. Timelock bounds require the interval bound to be
  present (an absent bound cannot satisfy) — matches `evalTimelock`.
- **Trailing-bytes rejection** on the standalone tx path (F2) matches `decodeFull`.
- **Mempool admission** is bounded (1 MiB per-tx cap, 1024-witness cap, byte-budget + eviction,
  all under a `synchronized` monitor) — no obvious unbounded-allocation or race on the admission
  path.
- **Witness verification** (`Witnessing`) verifies every present vkey witness (fail-closed) and the
  batch pre-verify only ever *skips* the redundant serial check when the batch already confirmed all
  valid, so it never weakens acceptance.
- **byte[] defensive copies** are present on `Transaction`/`Output`/`OutputDatum`/`Withdrawal`
  records.
