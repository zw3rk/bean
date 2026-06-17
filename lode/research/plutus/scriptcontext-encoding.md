---
type: Research
title: "ScriptContext encoding — byte-exact reference (V1 / V2 / V3)"
---

# ScriptContext encoding — byte-exact reference (V1 / V2 / V3)

> **Why this doc.** bean's CEK machine, builtins, and cost model are proven (UPLC
> conformance 999/999; `OnChainScriptDifferentialTest` evaluates *real* on-chain scripts
> whose `ScriptContext` is **baked into the fully-applied term**). What is **not** proven
> — and was a stub (`ScriptDataBuilder`) — is bean **constructing** the `ScriptContext`
> from a transaction + resolved UTxO. That construction must be **byte-identical** to the
> Haskell ledger, because the script sees the context as `Data`; any field-order / Constr-tag
> / map-ordering difference changes the `Data` the script inspects and therefore its verdict
> (and its ex-units). This is the M5 phase-2 keystone.
>
> Sources: `IntersectMBO/plutus@master` (`plutus-ledger-api/src/PlutusLedgerApi/{V1,V2,V3}/`)
> and `IntersectMBO/cardano-ledger@master` (`{alonzo,babbage,conway}/.../TxInfo.hs`,
> `core/.../Plutus/TxInfo.hs`), fetched raw 2026-06-14. Cite paths in code that implements this.

## 0. Encoding primitives (apply everywhere)

`makeIsDataSchemaIndexed` ⇒ `ToData` emits `Constr <tag> [field0, field1, …]` in declared
field order. `deriving newtype ToData` ⇒ emits the **inner** value, **no Constr wrapper**.

- **Bool**: `False`=Constr 0 [], `True`=Constr 1 [].
- **Maybe**: `Just x`=**Constr 0 [x]**, `Nothing`=**Constr 1 []**. (Just=0, Nothing=1.)
- **(a,b) tuple**: Constr 0 [a, b].
- **`[a]`** → `Data` **List** node. **`Map k v`** (AssocMap) → `Data` **Map** node.
  **CRITICAL: the Plutus encoder does NOT sort or dedup maps — entries appear in stored
  order. ALL map/list ordering is dictated by the ledger-side construction (§5).**
- **Integer** → `I`. **ByteString** → `B`.
- **Bare bytestring** (no Constr): `TxId`, `CurrencySymbol`, `TokenName`, `PubKeyHash`,
  `ScriptHash`, `DatumHash`. **Bare inner Data**: `Datum`, `Redeemer`, `ChangedParameters`.
  **Bare Integer**: `POSIXTime`, `Lovelace`. **Bare Map**: `Value`, `MintValue`.
  (So `TxId` is `B <32 bytes>`, **not** `Constr 0 [B …]` — a stub bug to avoid.)

## 1. ScriptContext

- **V1/V2** (`{V1,V2}/Contexts.hs`): `Constr 0 [txInfo (TxInfo), purpose (ScriptPurpose)]`.
- **V3** (`V3/Contexts.hs`): `Constr 0 [txInfo (TxInfo), redeemer (Redeemer), scriptInfo (ScriptInfo)]`
  — **3 fields**, middle is the redeemer Data, third is `ScriptInfo` (not `ScriptPurpose`).

## 2. TxInfo — exact Constr-0 field order

**V1** (10): `[inputs:[TxInInfo], outputs:[TxOut], fee:Value, mint:Value, dcert:[DCert],
wdrl:[(StakingCredential,Integer)] (assoc LIST), validRange:POSIXTimeRange,
signatories:[PubKeyHash], data:[(DatumHash,Datum)] (assoc LIST), id:TxId]`.

**V2** (12): `[inputs, referenceInputs:[TxInInfo], outputs, fee:Value, mint:Value, dcert,
wdrl:Map StakingCredential Integer, validRange, signatories,
redeemers:Map ScriptPurpose Redeemer, data:Map DatumHash Datum, id]`.

**V3** (16): `[inputs, referenceInputs, outputs, fee:Lovelace(Integer!), mint:MintValue,
txCerts:[TxCert], wdrl:Map Credential Lovelace, validRange, signatories,
redeemers:Map ScriptPurpose Redeemer, data:Map DatumHash Datum, id,
votes:Map Voter (Map GovActionId Vote), proposalProcedures:[ProposalProcedure],
currentTreasuryAmount:Maybe Lovelace, treasuryDonation:Maybe Lovelace]`.

## 3. ScriptPurpose / ScriptInfo

**V1/V2 ScriptPurpose**: Minting=0[CurrencySymbol], Spending=1[TxOutRef],
Rewarding=2[StakingCredential], Certifying=3[DCert].

**V3 ScriptPurpose**: Minting=0[CS], Spending=1[TxOutRef], Rewarding=2[**Credential**],
Certifying=3[**Integer idx**, TxCert], Voting=4[Voter], Proposing=5[**Integer idx**, ProposalProcedure].

**V3 ScriptInfo** (3rd ScriptContext field): MintingScript=0[CS],
SpendingScript=1[TxOutRef, **Maybe Datum**], RewardingScript=2[Credential],
CertifyingScript=3[Integer, TxCert], VotingScript=4[Voter], ProposingScript=5[Integer, ProposalProcedure].
Ledger maps ScriptPurpose→ScriptInfo 1:1 by tag, injecting the resolved spending datum only for SpendingScript.

## 4. Constituent types (tag · fields)

- **TxOutRef** (all): `Constr 0 [txId:TxId(bare B), idx:Integer]`. (V3 idx is still `Integer` on-Data.)
- **TxInInfo** (all): `Constr 0 [outRef:TxOutRef, resolved:TxOut]`. V1 uses **V1 TxOut**; **V2 and V3 use V2 TxOut**.
- **TxOut V1**: `Constr 0 [addr:Address, value:Value, datumHash:Maybe DatumHash]`.
- **TxOut V2/V3**: `Constr 0 [addr:Address, value:Value, datum:OutputDatum, refScript:Maybe ScriptHash]`.
- **OutputDatum**: NoOutputDatum=0[], OutputDatumHash=1[DatumHash], OutputDatum=2[Datum].
- **Address**: `Constr 0 [credential:Credential, stakingCredential:Maybe StakingCredential]`.
- **Credential**: PubKeyCredential=0[PubKeyHash], ScriptCredential=1[ScriptHash].
- **StakingCredential**: StakingHash=0[Credential], StakingPtr=1[slot:I, txIx:I, certIx:I].
- **Value**: nested `Map CS (Map TokenName Integer)`. ada = empty CS (`""`) + empty token (`""`).
- **DCert** (V1/V2): RegKey=0, DeRegKey=1, Delegate=2, PoolRegister=3, PoolRetire=4, Genesis=5, Mir=6.
- **TxCert** (V3, bare Credential, anchors dropped): RegStaking=0[Cred,Maybe Lovelace],
  UnRegStaking=1[Cred,Maybe Lovelace], DelegStaking=2[Cred,Delegatee], RegDeleg=3[Cred,Delegatee,Lovelace],
  RegDRep=4[DRepCred,Lovelace], UpdateDRep=5[DRepCred], UnRegDRep=6[DRepCred,Lovelace],
  PoolRegister=7[poolId,poolVRF], PoolRetire=8[PubKeyHash,Integer],
  AuthHotCommittee=9[ColdCred,HotCred], ResignColdCommittee=10[ColdCred].
  - **Delegatee**: DelegStake=0[PubKeyHash], DelegVote=1[DRep], DelegStakeVote=2[PubKeyHash,DRep].
  - **DRep**: DRep=0[DRepCred], AlwaysAbstain=1, AlwaysNoConfidence=2.
- **Interval**: `Constr 0 [LowerBound, UpperBound]`; each bound `Constr 0 [Extended, Closure:Bool]`;
  Extended: NegInf=0, Finite=1[a], PosInf=2.
  - Ledger validity: empty ⇒ `(NegInf,True)…(PosInf,True)`; lower t ⇒ `(Finite t,True)`;
    Conway upper t ⇒ `(Finite t,**False** strict)`. Lower inclusive, **upper exclusive**.
- **V3 governance**: Voter: Committee=0[HotCred], DRep=1[DRepCred], StakePool=2[PubKeyHash].
  Vote: No=0, Yes=1, Abstain=2. GovActionId: `Constr 0 [TxId, Integer]`.
  ProposalProcedure: `Constr 0 [deposit:Lovelace, returnAddr:Credential, govAction:GovernanceAction]`.
  GovernanceAction: ParameterChange=0, HardForkInitiation=1, TreasuryWithdrawals=2,
  NoConfidence=3, UpdateCommittee=4, NewConstitution=5, InfoAction=6.

## 5. Ledger-side ORDERING (consensus-critical — the encoder does NOT sort)

- **inputs / referenceInputs**: ascending by `TxIn` = (TxId bytes, then TxIx). Resolved via `Map.lookup` in the UTxO. (V1 Alonzo drops Byron-address inputs.)
- **outputs**: transaction body order (index 0,1,2…).
- **data** (`txInfoData`): ascending by `DatumHash` (strict `Data.Map`).
- **Value / mint**: ada entry (`"" → {"" → coin}`) is **FIRST**, then policies **ascending by policyId bytes**, asset names **ascending by name bytes**.
  - **V1/V2 mint** always carries a leading `"" → {"" → 0}` zero-ada entry (even if no ada).
  - **V3 mint** has **NO ada entry** (MintValue invariant).
- **withdrawals**: ascending by key (V1/V2 key=`StakingHash Credential`; V3=bare `Credential`).
- **redeemers** (V2/V3): ascending by redeemer pointer `RdmrPtr`=(tag, index), then resolved to its `ScriptPurpose` key. NOT ascending by ScriptPurpose.
- **certs**: tx certificate order (insertion), indexed 0,1,2… (index used for V3 Certifying).
- **votes (V3)**: outer ascending by Voter, inner ascending by GovActionId.
- **proposals (V3)**: OSet (insertion) order, indexed for Proposing.
- **signatories**: ascending by key hash.

## 6. Calling convention (UPLC application order)

- **V1/V2 spending**: 3 args — `(datum, redeemer, scriptContext)`.
- **V1/V2 minting/cert/reward**: 2 args — `(redeemer, scriptContext)`. (datum present ⇒ 3, else 2.)
- **V3 (all purposes)**: **1 arg** — the whole `ScriptContext` (redeemer is its field 2; spending datum lives in `ScriptInfo.SpendingScript`).
  Each arg is a `Data`; applied left-to-right.

## 7. bean model gaps blocking byte-exactness (audit 2026-06-14)

The construction above needs ledger data bean does **not yet model** — these are the M5 prerequisites:

| Need | bean today | Gap |
|---|---|---|
| Resolved-input `TxOut` (addr+staking, value+assets, **datum**, **refScript**) | `UtxoEntry{coin, paymentCredential, assets}` | no staking cred, no datum, no refScript, no raw bytes |
| Tx **own outputs** datum + refScript | `Output{address, value, size}` | "Datums not yet modelled" |
| Withdrawals **map** (cred→amount) | `Transaction.withdrawals : long` (total only) | no per-credential map |
| Full **cert list** (V3 TxCert details + order) | `Certificates` = deposit summary (counts/totals) | no ordered cert list |
| Witness **datum** set hash→datum, ascending | `WitnessSet.plutusDatums : List<byte[]>` | present; need Blake2b-256 hashing + sort |
| Redeemer **VOTE/PROPOSE** tags; drop synthetic `datum`; resolve spending datum from output datum hash | `Redeemer.Tag {SPEND,MINT,CERT,REWARD}` + synthetic `datum` | no VOTE/PROPOSE; datum not resolved from witness set |
| V3 **votes / proposals** | not modelled | needed for txInfoVotes/Proposals |
| Cost-model **language views** | vendored variant-E | needed for `script_data_hash` (§ #13) |

**Verification:** byte-exactness can only be confirmed by the **live differential**
(`BlockValidator.phase2Divergences`: bean's verdict vs the chain's `is_valid` on real
followed blocks). It is **monitor-only** and must stay so until a soak shows **zero**
divergence; only then may enforcement flip on (the M3.5/M4.5/soak gate discipline). An
unverified *enforced* encoder would halt the node on a valid block — the one mistake to avoid.
