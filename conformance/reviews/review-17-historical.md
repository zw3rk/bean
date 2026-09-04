# Review of `catalogue/17-historical-replay.md` — adversarial pass

Reviewed at:

- `cardano-ledger` @ `a8202cd7f36e7be1029a581c21c75ed85ecabc55` (matches the file's stated basis)
- `ouroboros-consensus` @ `0ce94ef215312633d44d049ea1a7e30eb4b3deb6` (matches)
- `cardano-base` @ `5d20803c` (needed for `unsafeLinearExtendEpochInfo`; the file does not name a basis for it)
- `cardano-node` @ `a38eac60b` (see **Provenance and bounds** — this repo turned out to hold the data that settles four claims the file calls unanswerable offline)

No repository was modified. No other catalogue file was edited; disagreements with other files are reported here only.

---

## Verdict summary

| Verdict | Count | Ids |
|---|---|---|
| **Total findings** | 35 | HIS-01 … HIS-35 |
| **CONFIRMED** | 19 | HIS-01, HIS-03, HIS-04, HIS-07, HIS-08, HIS-10, HIS-11, HIS-13, HIS-14, HIS-16, HIS-17, HIS-18, HIS-19, HIS-21, HIS-27, HIS-29, HIS-31, HIS-33, HIS-35 |
| **CORRECTED** | 15 | HIS-02, HIS-05, HIS-06, HIS-09, HIS-12, HIS-15, HIS-20, HIS-22, HIS-23, HIS-24, HIS-25, HIS-26, HIS-28, HIS-30, HIS-34 |
| **REFUTED** | 0 | — |
| **UNVERIFIABLE** | 1 | HIS-32 *(the code claim is CONFIRMED; the contingency it rests on is now **settled** — see below. Listed separately because the settling evidence is a checked-in fixture, not the chain.)* |

CONFIRMED = commit, before/after and gate status all hold, and the exposure verdict stands.
CORRECTED = the finding is real but at least one load-bearing claim (gate, scope, mechanism, exposure or commit narrative) is wrong.
REFUTED = the finding is not a divergence at all. **None of the 35 is fully refuted**, but two (HIS-05, HIS-09) are refuted *as source-vs-chain divergences* — the gates they say vanished are still in the tree — and are demoted to reimplementation traps below.

**Gated after all: 2 findings** (HIS-05, HIS-09) plus **2 partial** (HIS-06's fall-through clause is era-gated; HIS-15's Conway twin is gated at PV11 while its Shelley twin is not).

**Exposure verdicts changed: 6** — HIS-02 (CONFIRMED → CONFIRMED-by-testimony), HIS-05 (residual UNKNOWN → settled NONE), HIS-09 (CONFIRMED → UNKNOWN), HIS-20 (UNKNOWN, but the *consequence* is far narrower), HIS-32 (NONE-contingent → NONE, contingency verified), HIS-01 (UNKNOWN, but its window is now pinned to epochs 290–297 exactly).

**Arithmetic error in the file's own summary.** Line 1414 reads *"By exposure: 2 confirmed (HIS-02, HIS-09), 15 unknown, 18 none."* Counting the per-finding labels gives **2 / 16 / 17**. The 16 UNKNOWNs are HIS-01, 03, 04, 05, 06, 08, 10, 16, 17, 19, 20, 21, 22, 26, 27, 28. (The severity tally on the same line — 15 / 7 / 12 / 1 — is correct.)

---

## Commit verification

Every hash in the file was checked for existence, ancestry of `HEAD`, and whether `git show` displays the claimed change. **All 49 hashes exist. All are ancestors of `HEAD` except one.**

| Id | Claimed commit(s) | Exists | Ancestor | Diff shows claimed change |
|---|---|---|---|---|
| HIS-01 | `53d2d44f76`, `7b125cebdb` | yes | yes | **yes, verbatim** — `transTime = if HardForks.translateTimeForPlutusScripts pp then truncate . (* fromInteger 1000) else resolution`; removal deletes `translateTimeForPlutusScripts pp = pvMajor … > natVersion @5` |
| HIS-02 | `04e535fa1e`, `275df11290` | yes | yes | yes; commit body quoted accurately (one clause elided — see Corrections) |
| HIS-03 | `9a4bf070db`, `0f3555bac7` | yes | yes | yes — gate added on `FromCBOR`, removed leaving `instance DecCBOR Coin` |
| HIS-04 | `613a76a2e6` | yes | yes | **yes, verbatim** including the commit body *"regardless of decoder version"* |
| HIS-05 | `c5ccd45ab1`, `a510bf1c02`, `7b968c91dd`, `0322bf5987` | yes | yes | yes |
| HIS-06 | `8c956b8c1a` (consensus), `a094d0b9a` | yes | yes | yes for the diff; **no** for the "golden data" claim (see Refutations) |
| HIS-07 | `3c602e12b4` | yes | yes | **yes, verbatim** — removed switch is exactly `mv == natVersion @5 \|\| mv == natVersion @6` |
| HIS-08 | `329677a7c9` | yes | yes | **yes, verbatim**, body included |
| HIS-09 | `5d1ed3ec00`, `31083fc5ce` | yes | yes | **yes, verbatim** — `Ord` flip plus `findMax`→`findMin` plus the `notZeroMember` filter with its "prior to protocol version 3" comment |
| HIS-10 | `1eb20eab31`, `0932fa3cc8`, `c197561382` | yes | yes | yes; **`TxCert.hs:805-817` at `1eb20eab31^` is wrong** — the hunk is at `:855-872` |
| HIS-11 | `869117ec0b`, `284e6791bd` | yes | yes | yes; two line refs wrong (below) |
| HIS-12 | `e17a17c64e` | yes | yes | yes for the removed block; **the description of what replaced it is wrong** |
| HIS-13 | `8f206fa422` | yes | yes | yes; `Deleg.hs:279-291` at `8f206fa422^` is **exact** |
| HIS-14 | `224b3c8205`, `c6942ff6be`, `ee346a6e04`, `a507f92933` | yes | yes | yes; evidence chain incomplete (below) |
| HIS-15 | `d77aaa244b`, `b39fca8334` | yes | yes | yes, and tag 16 confirmed; a second renumbering is omitted |
| HIS-16 | `59fcbea498`, `91ecd56d83`, `69dbfcdbe5` | yes | yes | yes |
| HIS-17 | `79fb48d14e`, `efaca5489d` | yes | yes | yes |
| HIS-18 | `eaae11f900`, `9f66649899`, `c2c95f79bf` | yes | yes | yes; `Gov.hs:550-551` → `:549-550` |
| HIS-19 | `e828c781af`, `f1028edfdd`, `0df66f73a8`, `d9fe0d44c0`, `146fe56d0c` | yes | yes | yes, all three sub-claims; `Gov.hs:499-509` → `:488-499` |
| HIS-20 | `b0e6fe8c96`, `bc5f8d8866`, `b121543ea2`, `7cb30c27fe`, `66b2b85165` | yes | yes | yes for the code; **the `66b2b85165` characterisation is inverted** |
| HIS-21 | `3e9e752090`, `62c6ea8cdd`, `31e7723e95` | yes | yes | yes |
| HIS-22 | `687d19c21e`, `9b0c43596d`, `5197446d07` | yes | yes | yes; **the printed dates invert the real order** (below) |
| HIS-23 | `4e43452b6e`, `925ee265b6`, `2814c7a4b7`, `e98c1c7b65`, `ddd3094fd2` | yes | yes | yes |
| HIS-24 | `6cafbe0846` (consensus) | yes | yes | **yes, verbatim**; one file omitted from the evidence list |
| HIS-25 | `6bfeaf6877`, `6ea23ff84` (consensus) | yes | yes | yes; "deleted" should be "moved" |
| HIS-26 | `bdade84949` | yes | yes | yes; `Language.hs` spans `:273-278` / `:296-302` are **exact** |
| HIS-27 | `7c59e3a230` | yes | yes | yes |
| HIS-28 | `eae67bed75`, `e9a8eab79e`, **`79c45797f4`** | yes | **`79c45797f4` is NOT an ancestor of `HEAD`** | otherwise yes |
| HIS-29 | `57ecbdf4ef` | yes | yes | yes |
| HIS-30 | `ce6ea30bd3`, `07fe80b214` | yes | yes | yes |
| HIS-31 | `731b80c0b4`, `1223871cf0` | yes | yes | yes |
| HIS-32 | `546b83dd5f` | yes | yes | yes |
| HIS-33 | `1599ee55b7` | yes | yes | yes |
| HIS-34 | `c49e43f6bd`, `c6942ff6be`, `6b0437e4b0` | yes | yes | yes |
| HIS-35 | `31e7723e95`, `62c6ea8cdd`, `2e6ca95cd2` | yes | yes | yes |

**Methodology claim falsified in one place.** Lines 20–21 assert *"Every hash below was checked with `git merge-base --is-ancestor <c> HEAD`; only commits that are ancestors of `master` are reported."* `79c45797f4` (HIS-28) fails that test: it is a pre-rebase duplicate of `e9a8eab79e` (same author, date and subject, different hash) and is not reachable from `HEAD`. Cite `e9a8eab79e` alone.

**Author dates vs commit dates.** The file prints author dates. For HIS-22 this inverts the narrative: it presents `5197446d07` (authored 2025-10-24) as the fix for `9b0c43596d` (authored 2025-10-30), which reads as the fix predating the bug. Topologically the order is correct — `git merge-base --is-ancestor 9b0c43596d 5197446d07` succeeds, and both were *committed* 2025-10-30. Say so, or print commit dates.

---

## Gate audit

This is where the file has to be judged, and it comes out well on the systematic question and badly on two individual findings.

### The systematic check: is the inventory of deleted switches complete?

**Yes — provably so, and this is the file's strongest result.** I enumerated every function that ever existed in `HardForks.hs` and `SoftForks.hs` across the whole history of both modules (including their pre-`eras/` paths).

`HardForks.hs`, 14 functions ever:

| Function | Fate | Reported as |
|---|---|---|
| `aggregatedRewards` | moved → `hardforkAllegraAggregatedRewards` | (live gate, correctly not a finding) |
| `allowMIRTransfer` | moved → `hardforkAlonzoAllowMIRTransfer` | (live) |
| `validatePoolRewardAccountNetID` | moved → `hardforkAlonzoValidatePoolAccountAddressNetID` | (live) |
| `forgoRewardPrefilter` | moved → `hardforkBabbageForgoRewardPrefilter` | (live) |
| `bootstrapPhase` | moved → `hardforkConwayBootstrapPhase` | (live) |
| `disallowUnelectedCommitteeFromVoting` | moved → `hardforkConwayDisallowUnelectedCommitteeFromVoting` | (live) |
| `translateTimeForPlutusScripts` | **deleted** | HIS-01 |
| `allowOutsideForecastTTL` | **deleted** | HIS-07 |
| `missingScriptsSymmetricDifference` | **deleted** | HIS-11 |
| `translateUpperBoundForPlutusScripts` | **deleted → era dispatch** | HIS-16 |
| `failInPresenceOfByronAddress` | **deleted → era dispatch** | HIS-17 |
| `allowScriptStakeCredsToEarnRewards` | **deleted** (`2592ec83a5`, 2022-11-21) | RWD-24, cross-referenced |
| `forgoPointerAddressResolution` | **deleted** (uses stripped by `ddd3094fd2`, decl by `91ecd56d83`) | RWD-24, cross-referenced |

`SoftForks.hs`, 2 functions ever: `validMetadata` (HIS-05) and `restrictPoolMetadataHash` (live at `SoftForks.hs:11-14`, called at `Rules/Pool.hs:245` — both refs in the file are **exact**).

Nothing is missing. The file's structural claim at lines 42–45 is correct and its coverage of it is complete.

### Individual gate findings

**HIS-05 — a gate the first pass reported as gone is still there, in a different layer.**
The file says the gate "has moved twice" and lands on `checkSizes = dv > natVersion @2`, then files the result under *Section A: divergences that stop or corrupt a from-genesis sync*, severity CONSENSUS-CRITICAL. Those are inconsistent. `libs/cardano-ledger-core/src/Cardano/Ledger/Metadata.hs:155-157`:
```haskell
decodeMetadatum = do
  dv <- getDecoderVersion
  let checkSizes = dv > natVersion @2
```
A Shelley block is decoded at `eraProtVerLow @ShelleyEra = 2`, so `checkSizes = False` — precisely reproducing `SoftForks.validMetadata (2,0) = False`. **Current source and mainnet Shelley agree.** This is the `eraProtVerLow` effect the brief warned about: an `ifDecoderVersionAtLeast`-style predicate on a decoder *is* an era gate with no explicit era predicate. HIS-05 is a CDDL-vs-code and reimplementation trap, not a source-vs-chain divergence, and belongs in `15-cddl-vs-code.md` rather than Section A.

**HIS-09 — same shape.** `filterRewards` is still gated: `eras/shelley/impl/src/Cardano/Ledger/Shelley/Rewards.hs:176-181`
```haskell
filterRewards pv rewards =
  if hardforkAllegraAggregatedRewards pv
    then (rewards, Map.empty)
    else
      let mp = Map.map Set.deleteFindMin rewards
```
with `hardforkAllegraAggregatedRewards pv = pvMajor pv > natVersion @2` (`eras/shelley/impl/src/Cardano/Ledger/Shelley/Era.hs:231-232`). The file itself says "Current source has all of this right", yet files it as CONSENSUS-CRITICAL in Section A and the closing summary (line 1432) says a from-scratch node "will produce wrong reward amounts from epoch 211 onward". That is a statement about a *reimplementer who reads the stale comment*, not about the reference. The stale comment is real and worth cataloguing; the severity and section are not.

**HIS-06 — a gate on the clause the new rule falls through to.** `issueNoArmed` is ungated, as claimed. But `vrfArmed` is era-gated: `ouroboros-consensus-cardano/src/shelley/Ouroboros/Consensus/Shelley/Ledger/Config.hs:87-93` sets `UnrestrictedVRFTiebreaker` when `isBeforeConway`, `RestrictedVRFTiebreaker 5` otherwise (`Eras.hs:153-155`: `isBeforeConway _ = L.eraProtVerLow @era < L.eraProtVerLow @L.ConwayEra`), wired at `Shelley/Ledger/Protocol.hs:43`. So from Conway two same-issuer tips more than 5 slots apart get *no* preference at all, where the file says they fall through to VRF. Pre-Conway the file's description is right.

**HIS-15 — the Conway twin of the same move is gated; the Shelley one is not.** `hardforkConwayMoveWithdrawalsAndDRepChecksToLedgerRule pv = pvMajor pv > natVersion @10` (`eras/conway/impl/src/Cardano/Ledger/Conway/Era.hs:283-284`) gates exactly this restructuring for Conway at PV11, with a doc comment naming "withdrawals draining" and `ConwayWithdrawalsMissingAccounts`/`ConwayIncompleteWithdrawals`. The pre-Conway path (`eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Ledger.hs:337-343`) has no such gate, so "Neither is gated" is right for the finding's stated scope but incomplete — say that the Conway equivalent *was* gated, because it shows the maintainers knew this shape needed one.

**No missed gate** for HIS-01, HIS-03, HIS-04, HIS-07, HIS-08, HIS-10, HIS-11, HIS-12, HIS-13, HIS-14, HIS-16 (era dispatch verified equivalent), HIS-17 (same), HIS-18, HIS-19, HIS-20, HIS-21, HIS-22, HIS-23, HIS-24, HIS-25, HIS-26, HIS-27, HIS-28, HIS-29, HIS-30, HIS-31, HIS-32, HIS-33, HIS-34, HIS-35. Specifically:

- **HIS-04.** `libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/DecCBOR.hs:236-239` is `decodeIPv4 = toIPv4w <$> binaryGetDecoder "decodeIPv4" getWord32le` — no predicate of any kind, and `allowLeftOver` no longer exists as a parameter. `instance DecCBOR IPv4` (`:255-257`) feeds `decodeNullStrictMaybe decCBOR` in `StakePoolRelay`'s decoder (`libs/cardano-ledger-core/src/Cardano/Ledger/State/StakePool.hs:436-443`), which has no fallback. A padded relay address therefore aborts the `StakePoolRelay` decode, hence the certificate, hence the transaction body, hence the block. **The consequence claim is exactly right.**
- **HIS-03.** `libs/cardano-ledger-core/src/Cardano/Ledger/Coin.hs:111-113` is `decCBOR = fromPlainDecoder fromCBOR` with `fromCBOR = Coin . toInteger <$> Plain.decodeWord64`. Ungated. Reachability confirmed: `eras/shelley/impl/src/Cardano/Ledger/Shelley/TxBody.hs:160` is `boxBody 2 = field (\x tx -> tx {stbrFee = x}) From`, i.e. the tx-body fee decodes through `decCBOR @Coin`.
- **HIS-19 sub-claim 2** deserves an explicit note: `Procedures.hs:929` *does* carry an `ifDecoderVersionAtLeast (natVersion @12)`, but **both branches call `decodeProtVer @era`** (`:940`, `:957`), so the era ceiling is not decoder-version gated. A reader grepping for a gate will find that line and mis-read it.

---

## Mainnet exposure audit

### Provenance and bounds

The file says fifteen findings "cannot be settled without either a db-sync instance or a byte-level pass over mainnet". **Four of them can be settled offline**, from a mainnet db-sync dump checked into the `cardano-node` repository:

- `/Users/angerman/Projects/iohk/cardano-node/bench/cardano-profile/data/db-sync/epoch_param.json` — 338 rows, epochs **208–545**, produced by `SELECT * FROM epoch_param ORDER BY epoch_no` against a mainnet db-sync (the generating SQL is checked in beside it at `db-sync.sql`).
- `/Users/angerman/Projects/iohk/cardano-node/bench/cardano-profile/data/db-sync/cost_model.json` — 8 rows, the full mainnet `cost_model` table.

**Bounds on everything derived from these two files, and they must travel with the conclusions:**

1. They are a **checked-in fixture, not the chain**. They are a third-party snapshot whose fidelity I cannot verify from these repositories. Treat every "settled" below as *settled to the standard of that fixture*, not as a byte-level proof.
2. They stop at **epoch 545** (~2025-03). Nothing here says anything about PV11 or about epochs after 545.
3. They contain **enacted** parameters only. They cannot settle any question about a *proposal* that was recorded on chain and never reached quorum — which is exactly what HIS-21, HIS-26 and HIS-27 turn on. Those correctly remain UNKNOWN.
4. They live in **neither** repository the file names as its basis. A search confined to `cardano-ledger` and `ouroboros-consensus` — which is what the file's method section describes — will conclude "cannot be known offline" and be wrong. This is the false-negative class the brief warned about, and it is worth adding `cardano-node/bench/cardano-profile/data/db-sync/` to the file's method note.

### Results

```
distinct (protocol_major, protocol_minor), epochs 208–545:
  PV 2.0   epochs 208..235      PV 7.0   epochs 365..393
  PV 3.0   epochs 236..250      PV 8.0   epochs 394..506
  PV 4.0   epochs 251..289      PV 9.0   epochs 507..536
  PV 5.0   epochs 290..297      PV10.0   epochs 537..545
  PV 6.0   epochs 298..364
distinct (key_deposit, pool_deposit): exactly one row — (2000000, 500000000)
distinct optimal_pool_count: [150, 500]; max_block_size: [65536, 73728, 81920, 90112];
         max_tx_size: [16384]; max_bh_size: [1100]
cost_model: languages present are PlutusV1, PlutusV2, PlutusV3 only — no key 3.
            2967 parameters scanned, min -900, max 2.0e10 — none outside Int64.
```

Consequences:

- **The era ⇄ PV map (lines 25–38) is confirmed exactly, and its one hedge can be removed.** Line 32 reads *"| 6 | Alonzo (intra-era) | ~epoch 298, 2021-10 — **exact boundary unverified offline** |"*. The boundary is **epoch 298**: PV5 runs epochs 290–297 inclusive. HIS-01's own settling query already says `BETWEEN 290 AND 297`, so the query was right and the table's hedge was unnecessary.
- **HIS-05's residual asymmetry is settled NONE.** Every one of the 338 rows has `protocol_minor = 0`. Mainnet never ran `(2, n>0)` — nor any `(m, n>0)` in epochs 208–545 — so the historical full-`ProtVer` gate and the replacement era/decoder-version gate agree on all of mainnet. The mirror-image mempool risk the file raises at lines 296–298 does not arise.
- **HIS-32's contingency is verified.** The file marks it "NONE, contingent on one fact" and gives the query `SELECT DISTINCT key_deposit, pool_deposit FROM epoch_param`. It returns exactly one row, `(2000000, 500000000)`, for all 338 epochs. Since protocol parameters change only at epoch boundaries, this is conclusive for epochs 208–545: `length deregistrations × current keyDeposit` and per-credential recorded-deposit lookup coincide numerically for all of that history. Upgrade the wording from "contingent on one fact" to "contingent on one fact, **verified** for epochs 208–545". The second half of the finding — deregistration of a never-registered credential — is not settled by this and stays open.
- **HIS-26 and HIS-27 are strengthened but not settled.** No *enacted* mainnet cost model has a key 3, and no enacted parameter is outside `Int64`. Both findings turn on a *proposed* `ParameterChange` inside a block that must still decode, which this data cannot reach. "UNKNOWN, probably NONE" remains the right verdict for both, and the reasoning should say why the enacted table is insufficient.

### Re-examination of the two CONFIRMED verdicts

**HIS-02 — CONFIRMED, but on testimony, and the label should say so.** The commit body of `04e535fa1e` is quoted accurately:

> *"Unfortunately, since some transactions with TTLs outside of the usual window have been allowed on-chain, we have to disable this check in the Alonzo era."*

That is a first-hand statement by the engineer who shipped the compensation, in the commit that shipped it — evidence, not an argument, and stronger than any other exposure claim in the file. But **no block, transaction or epoch is named**, and nothing in either repository names one. Relabel to `**CONFIRMED** by developer testimony in the body of 04e535fa1e; no specific block is identified, and which blocks cannot be known offline.` The file already gives the pinning query, which is the right instinct — keep it, and note that it is not optional.

The mechanism claim also checks out. `unsafeLinearExtendEpochInfo` (`cardano-base`, `cardano-slotting/src/Cardano/Slotting/EpochInfo/Extend.hs`) has exactly the `goTime` the file quotes, and the commit body independently confirms the cause: *"when consensus doesn't know about any future epochs, it considers its predictable interval to be unbounded."* So yes — the linear extension is what makes those transactions still validate. But see Corrections: the file's claim about *where* the extension now applies is wrong.

**HIS-09 — downgrade CONFIRMED → UNKNOWN. The exposure argument names the one case that cannot occur.** The file argues (lines 475–479) that pool operators delegating to their own pool are the normal case, so a credential holding both a leader and a member reward is common. But a pool owner receives **no member reward from their own pool**. Historically, `git show 5d1ed3ec00:shelley/chain-and-ledger/executable-spec/src/Shelley/Spec/Ledger/Rewards.hs`:
```haskell
      mRewards = Map.fromList
          [ (hk, Set.singleton $ Reward MemberReward (_poolId pool) (memberRew …))
            | (hk, Coin c) <- Map.toList stake,
              notPoolOwner hk,
              hk `Set.member` addrsRew
          ]
      notPoolOwner (KeyHashObj hk) = hk `Set.notMember` _poolOwners pool
```
and the leader reward goes to `poolRA = getRwdCred (_poolRAcnt pool)`, merged with `Map.insertWith Set.union`. The same exclusion is live today: `eras/shelley/impl/src/Cardano/Ledger/Shelley/Rewards.hs:311`, `notPoolOwner (spssSelfDelegatedOwners (poolPs rewardInfo)) hk`. So the standard single-operator setup — reward account listed as the pool's owner, delegating to that pool — yields exactly one reward and never exercises the difference.

A collision requires one of:
1. the reward-account credential of pool P also delegating to a pool Q of which it is **not** an owner (Q ≠ P, or Q = P with the credential absent from `poolOwners`);
2. one credential serving as the reward account of **two** block-producing pools — two `LeaderReward`s, resolved by `compare pool1 pool2`.

Both are plausible on mainnet; neither is "the normal case", and neither is established by anything in these repositories. **Corrected settling query** (the file's own query is fine, but its interpretation must change):
```sql
-- (1) a reward account that is also a non-owner delegator
SELECT r.addr_id, r.earned_epoch, count(*) FILTER (WHERE r.type='leader') AS ldr,
                                  count(*) FILTER (WHERE r.type='member') AS mbr
FROM reward r WHERE r.earned_epoch BETWEEN 208 AND 235
GROUP BY 1,2 HAVING count(*) > 1;
-- (2) one reward address shared by two pools
SELECT pu.reward_addr_id, count(DISTINCT pu.hash_id) FROM pool_update pu
GROUP BY 1 HAVING count(DISTINCT pu.hash_id) > 1;
```
Note also that db-sync's `reward` table records what the node *paid*, i.e. post-`filterRewards`, so query (1) may show only one row per credential; the pre-aggregation set has to be reconstructed from `PoolDistr` and the pool's `poolOwners`/`reward_addr`. That is the honest answer: **cannot be known offline**, and probably not from db-sync's `reward` table alone either.

### Re-examination of the 17 NONE verdicts

| Id | Argument | Holds? |
|---|---|---|
| HIS-07 | "a transaction the historical rule rejected cannot be in a historical block" | **Yes**, and it is airtight — the change is a pure relaxation. But see Gaps: a Babbage/Conway transaction *admitted* by this relaxation now fails in the script context. |
| HIS-11 | `sNeeded == sProvided` ⟺ `¬(⊆) ∨ ¬(⊇)` | **Yes.** Verified that Alonzo's `shelleyScriptsNeeded` projects to the same `Set ScriptHash` type as `Map.keysSet (unScriptsProvided …)`, so the "sets of different things" worry does not bite. Babbage+ never ran the one-sided form (`babbageMissingScripts`, `eras/babbage/impl/src/Cardano/Ledger/Babbage/Rules/Utxow.hs:208-223`), so the era range is right too. |
| HIS-12 | "Both forms are `Left`" | **Yes** — verified no `Left`→`Right` transition exists. But the payload description and the test vector are wrong; see Corrections. |
| HIS-13 | STS accumulates, so both failures were emitted | **Yes.** Verified in the framework: `libs/small-steps/src/Control/State/Transition/Extended.hs:703-708`, `Failure errs -> modify (…) >> pure val` — the rule continues. The file's own residual hedge (a `UMElem` with `SNothing` reward-deposit would be a *state* divergence, not a payload one) is load-bearing and could not be discharged offline. Keep the hedge. |
| HIS-14 | "neither predicate ever fired on mainnet" | **Yes, and now with a proof rather than an assertion** — see Corrections. |
| HIS-15 | ordering preserved, base case ran first | **Yes** for state and accept/reject. |
| HIS-18 | commit says preview/preprod/mainnet were replayed | **Yes, and the commit does say it** — verbatim: *"We then replayed the preview, preprod and mainnet public chains with this change which guarentees there were no empty treasury withdrawals."* This is testimony, not reproducible evidence; the file's hedge "empirically rather than by construction" is exactly the right register. |
| HIS-23 | "NONE for chain state" | **Yes** for amounts; see Corrections for one item that is not amount-preserving in the way stated. |
| HIS-24 | "NONE directly" | **Yes**, but one supporting sentence is wrong; see Corrections. |
| HIS-25 | "NONE for a non-forging node" | **Yes.** Verified from the deleted code at `6bfeaf6877^`: `issuerVKeys = shelleyBlockIssuerVKeys cfg; selfIssued = case Map.size issuerVKeys of 0 -> NotSelfIssued` — it did depend on the running node's keys and degenerates to a constant. Well hedged. |
| HIS-29 | both paths reject | **Yes.** |
| HIS-30 | masked by `validateMissingScripts` | **Contingent, and the file says so.** See Corrections for the Babbage reference-script qualification. |
| HIS-31 | both paths reject | **Yes.** |
| HIS-32 | contingent on `keyDeposit`/`poolDeposit` never changing | **Yes, and now verified** — one distinct row for epochs 208–545. |
| HIS-33 | second `DeRegKey` fails DELEG either way | **Yes.** |
| HIS-34 | every mainnet epoch has blocks in the final two stability windows | **Not established here.** This is a claim about block density that neither repository nor the `epoch_param` fixture can answer (it needs `block.slot_no`). The reasoning is sound *if* the premise holds; the premise is unverified. Downgrade the wording from **NONE** to **NONE, contingent on a premise not checked here**, and keep the settling query. |
| HIS-35 | `maxBBSize` is 90112 on mainnet | **Yes, verified** — enacted `max_block_size` never exceeded 90112 and `max_bh_size` was 1100 throughout, both far inside their new types. |

---

## Corrections

Each entry gives the claim, the truth, the evidence, and replacement text.

### C-1 · HIS-02 · the linear extension is **not** applied to the Plutus script context in Babbage or Conway

**Claim** (lines 126–127, 138–143): *"the mechanism is now unconditional and applies to every Alonzo-and-later block a replaying node processes"*, and the "second trap" of extending only one of the two paths.

**Truth.** Two paths, and they diverged on 2026-05-22.

- `validateOutsideForecast` extends unconditionally and *is* shared: `eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/Utxo.hs:395` (`let ei' = unsafeLinearExtendEpochInfo slotNo ei`), called from Alonzo `:539`, Babbage `eras/babbage/impl/src/Cardano/Ledger/Babbage/Rules/Utxo.hs:380`, Dijkstra `:380` and `SubUtxo.hs:237`. Conway reuses Babbage's UTXO rule.
- The **script context** is extended only in Alonzo. `eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/Ledgers.hs:129` passes `unsafeLinearExtendEpochInfo slot ei` into `mkStAnnTx`; `eras/babbage/impl/src/Cardano/Ledger/Babbage/Rules/Ledgers.hs:133` passes the raw `ei`:
  ```haskell
  stAnnTx = mkStAnnTx ei sysStart pp utxo stAnnTxCache tx
  ```
  and `type instance EraRule "LEDGERS" ConwayEra = Babbage.LEDGERS ConwayEra` (`eras/conway/impl/src/Cardano/Ledger/Conway/Era.hs:244`). The `EpochInfo` reaches the script context through `mkAlonzoStAnnTx`'s `ltiEpochInfo = ei` (`eras/alonzo/impl/src/Cardano/Ledger/Alonzo.hs:145`) and is consumed by Babbage/Conway UTXOS via `plutusScriptsWithContextStAnnTx stAnnTx` (`eras/babbage/impl/src/Cardano/Ledger/Babbage/Rules/Utxos.hs:142`, `:205`).
- The mempool/`ApplyTx` path splits the same way: Alonzo overrides `internalApplyTxWithValidation` with the extension (`eras/alonzo/impl/src/Cardano/Ledger/Alonzo.hs:88`), while Babbage, Conway and Dijkstra use `defaultApplyTxWithValidation`, which passes `epochInfo globals` un-extended (`eras/shelley/impl/src/Cardano/Ledger/Shelley/API/Mempool.hs:285`).

**Replacement text** for the Behaviour paragraph's scope sentence and the second trap:

> **Behaviour**: current source wraps the `EpochInfo` from `Globals` in `unsafeLinearExtendEpochInfo currentSlot` before the `OutsideForecast` check in **every** era from Alonzo on (`eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/Utxo.hs:395`, called from Alonzo, Babbage — hence Conway — and Dijkstra), but before the construction of the **Plutus script context only in Alonzo** (`eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/Ledgers.hs:129` and `eras/alonzo/impl/src/Cardano/Ledger/Alonzo.hs:88`). Babbage's `ledgersTransition`, which Conway reuses, passes the un-extended `ei` (`eras/babbage/impl/src/Cardano/Ledger/Babbage/Rules/Ledgers.hs:133`). Until 2026-05-22 the script-context extension *was* universal, inside the shared Alonzo UTXOS helper `scriptsTransition` (`eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/Utxos.hs:207` at `973493bade^`); `275df11290` and `e78cb80643` narrowed it to Alonzo. See GAP-1.

> **Naive-implementation trap** (second): the two paths no longer agree in the reference itself. Reproducing today's Haskell literally means extending the `OutsideForecast` check in all eras but the script context only in Alonzo — which is almost certainly a bug, not a rule. For replaying **Alonzo** blocks both must be extended.

### C-2 · HIS-02 · restore the elided clause of the commit body

**Claim**: the body is quoted as *"…Note that in `collectTwoPhaseScriptInputs`, we perform this extension universally."*

**Truth**: the sentence continues, and the continuation is the design rationale: *"…we perform this extension universally, since its use is guarded by the earlier check."* That is why the two paths must agree — the script-context extension is safe precisely because `validateOutsideForecast` already ran with the same extension.

### C-3 · HIS-05 · severity and section

**Claim**: CONSENSUS-CRITICAL, Section A, *"the rule-level gate is gone"*.

**Truth**: the gate moved from the rule into the decoder and is still keyed on version 2 (`Metadata.hs:157`), so current source reproduces mainnet Shelley exactly. The residual minor-version asymmetry is settled NONE (see Exposure).

**Replacement text** for the title and severity:

> ### HIS-05: Shelley-era transaction metadata has **no** 64-byte size limit — the CDDL said otherwise for six years, and the gate that enforces this moved from a rule into a decoder
> - **Severity**: REIMPLEMENTATION TRAP (not a source-vs-chain divergence — current source is correct for Shelley)

and for the Residual asymmetry bullet:

> - Residual asymmetry, **settled**: the historical gate was on the full `ProtVer` including the minor version; the replacement is on the decoder version, i.e. the era. They agree unless mainnet ran `(2, n>0)`. It did not: mainnet `epoch_param` for epochs 208–545 has `protocol_minor = 0` in every row. The sibling switch `SoftForks.restrictPoolMetadataHash pv = pv > ProtVer (natVersion @4) 0` (`SoftForks.hs:11-14`, called at `Rules/Pool.hs:245`) is still live and still minor-version-sensitive, so the dimension remains real for a reimplementer even though no mainnet value exercises it.

### C-4 · HIS-09 · severity, section and exposure

Severity and section as in C-3 (the PV2 branch is still gated at `Shelley/Rewards.hs:177`). Exposure per the audit above. Also two line references:

- *"the stale `findMax` comment at `:75-78`"* → the comment is `libs/cardano-ledger-core/src/Cardano/Ledger/Rewards.hs:76-79`.
- *"the flipped `Ord` at `:76-83`"* → `instance Ord Reward` is at `:80`, its three clauses at `:81-83`.

**Replacement text** for the Mainnet exposure bullet:

> - **Mainnet exposure**: **UNKNOWN**. The obvious case does *not* qualify: a pool owner delegating to their own pool receives no member reward from it, because member rewards are filtered by `notPoolOwner` (historically `hk \`Set.notMember\` _poolOwners pool`; today `notPoolOwner (spssSelfDelegatedOwners …)`, `eras/shelley/impl/src/Cardano/Ledger/Shelley/Rewards.hs:311`). A credential holds both a leader and a member reward only if (a) it is a pool's reward account **and** delegates to a pool of which it is not an owner, or (b) it is the reward account of two block-producing pools (two `LeaderReward`s, ordered by `compare pool1 pool2`). Both are plausible over 28 PV2 epochs; neither is established. Note also that db-sync's `reward` table stores the *post-`filterRewards`* payout, so it may not show the collision directly — the pre-aggregation set has to be reconstructed from the epoch's `PoolDistr` together with each pool's `poolOwners` and `reward_addr`.

### C-5 · HIS-06 · applicability, the fall-through gate, and the history

- *"Applies to: … Praos (PV7 onward)"* contradicts the same bullet's *"blocks validated by a node older than …0.9.0.0 (2024-05-13)"*. The Conway hard fork was 2024-09-01, after the fix shipped, so no Conway block was ever selected under the old rule. Replace with: **TPraos PV2–PV6 and Praos PV7–PV8** (Shelley through Babbage), for chain selection performed by a node predating `ouroboros-consensus-protocol-0.9.0.0` / cardano-node 8.11 (2024-05-13). The version claim is confirmed verbatim from `ouroboros-consensus-protocol/CHANGELOG.md:89-102`.
- *"unchanged from `a094d0b9a` (2020-05-18) until 2024-05-03"* over-claims. The *arming predicate* is unchanged over that span, but the clause's rank moved twice within the first six weeks: `ff9b016bc` (same day) put VRF above it; `6ea23ff84` (2020-06-30) restored issue-number-above-VRF and inserted the `csvSelfIssued` clause. Mainnet Shelley launched 2020-07-29, i.e. after `6ea23ff84`, so the mainnet-relevant statement survives — but the span should start at `6ea23ff84`, not `a094d0b9a`.
- Add the `RestrictedVRFTiebreaker 5` era gate from the Gate audit.
- Line ref: the "after" is `Praos/Common.hs:152-156`, not `:151-157`, and the quoted snippet omits the second comment line (`-- Note that this case implies the VRFs also coincide.`). Note too that the `csv*`→`ptv*` rename and the `PraosChainSelectView`→`PraosTiebreakerView` split came later (`5cdc43916`/`cda0271d3`, 2025-07), which also removed `compare \`on\` csvChainLength` from `comparePraos` — so the file's "before" and "after" snippets are from structurally different functions.

### C-6 · HIS-10 · citation chain

- `TxCert.hs:805-817` at `1eb20eab31^` → `eras/conway/impl/src/Cardano/Ledger/Conway/TxCert.hs:855-872`. The quoted hunk itself is faithful.
- The consumer chain is wrong twice. `certsTotalRefundsTxBody` is not on the conservation path. Replacement:
  > Consumer chain: `Shelley.validateValueNotConservedUTxO` (`eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Utxo.hs:520-526`) → `shelleyConsumed` → `getConsumedMaryValue` (`eras/mary/impl/src/Cardano/Ledger/Mary/UTxO.hs:80`) → `getTotalRefundsTxBody` (`eras/conway/impl/src/Cardano/Ledger/Conway/TxBody.hs:358-359`) → `conwayTotalRefundsTxCerts` (`eras/conway/impl/src/Cardano/Ledger/Conway/TxCert.hs:147`) → `conwayDRepRefundsTxCerts`. The Conway call site is `eras/babbage/impl/src/Cardano/Ledger/Babbage/Rules/Utxo.hs:393`, not `eras/alonzo/impl/.../Utxo.hs:552` (which serves Alonzo only).
- `Rules/Ledger.hs:378` → `:377` (`:442` is right).

**The crux of HIS-10 survives**, and it was worth checking: conservation *is* evaluated for `IsValid False`. `babbageUtxoValidation` runs `Shelley.validateValueNotConservedUTxO` with no `isPhase2Valid` guard; the collateral-only accounting is in the *state update* (`eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/Utxo.hs:777-798`), not in the validation. So the finding is real.

### C-7 · HIS-12 · the new failure shape and the test vector

**Claim**: *"the per-script `apply` now produces a `NoCostModel` for each offending script, interleaved with any `BadTranslation` / `NoRedeemer` errors from the same fold."*

**Truth**: `merge`'s third clause short-circuits (`eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Plutus/Evaluate.hs:178-185`):
```haskell
gg (Right _) (Left cs) = Left cs          -- apply is never run
```
so at most **one** `apply`-derived error can appear; only `NoRedeemer` errors accumulate. **Replacement text**:

> the per-script `apply` now produces `NoCostModel` for the *first* needed Plutus script (in `scriptsNeeded` order) that has a redeemer and a missing cost model, instead of one for the numerically lowest missing language. `merge`'s `gg (Right _) (Left cs) = Left cs` clause means at most one `apply`-derived error is ever emitted; only `NoRedeemer` errors accumulate alongside it.

The test vector as written does not distinguish old from new (two PlutusV1 scripts give `[NoCostModel PlutusV1]` either way). **Replacement**:

> **Test vector**: Alonzo tx at PV5 with a PlutusV2 script first and a PlutusV1 script second, both with redeemers, `costModels` empty. Historical: `CollectErrors [NoCostModel PlutusV1]` (`Set.lookupMin` picks the lowest language). Current: `CollectErrors [NoCostModel PlutusV2]` (first in `scriptsNeeded` order). A second distinguishing shape: a needed script with no redeemer ordered *before* a script with a missing cost model — historical `[NoCostModel …]`, current `[NoRedeemer …]`.

Line ref: *"Before `:155-177`"* → `:155-180` (`usedLanguages` is at `:180`). The "after" refs `:97-101` and `:159` are exact.

### C-8 · HIS-14 · the evidence chain is missing the commit that actually removed the tripwire

`224b3c8205` (2025-05-02) was already a no-op for the node. `3c97d156f5` (2025-02-12, Alexey Kuleshevich, "Change `ApplyBlock` validatioon interface") switched `applyTick` to `asoValidation = ValidateNone` and deleted `applyTickOpts`'s `err msg = error $ "Panic! applyTick failed: " <> show msg`. Under `ValidateNone` the STS interpreter returns `val` without evaluating any `Predicate` clause, so from that date **no TICK-subrule predicate is evaluated at all**. Add to Evidence:

> - `3c97d156f5` (2025-02-12, Alexey Kuleshevich, "Change `ApplyBlock` validatioon interface") switched `applyTick` to `asoValidation = ValidateNone` and dropped `error "Panic! applyTick failed"`. This, not `224b3c8205`, is where `CorruptRewardUpdate` stopped being a tripwire; the later `?!`→`assert` change was already a no-op for the node.

This also upgrades the exposure claim from assertion to proof. While `UnexpectedDepositPot` was live (to 2024-05-02), `applyTick` ran `ValidateAll` and any predicate failure went through `err msg = error "Panic! applyTick failed: …"` (`c6942ff6be^:eras/shelley/impl/src/Cardano/Ledger/Shelley/API/Validation.hs:77-90,161-167`). A firing would have crashed every node; mainnet did not halt. The same covers `CorruptRewardUpdate` to 2025-02-12. **Replacement** for *"neither predicate ever fired on mainnet"*: state that argument.

Line ref: *"before `NewEpoch.hs:264-268`"* starts mid-signature; use `:260-268`. The "after `:235`" is exact.

### C-9 · HIS-15 · a second, much larger CBOR renumbering is omitted

`b39fca8334` did not only delete `WithdrawalsNotInRewardsDELEGS` (tag 1) — it renumbered `DelplFailure` from **tag 2 to tag 1**. Historical tags (`4f62c34c0d:eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Delegs.hs:156-186`): `0 = DelegateeNotRegisteredDELEG`, `1 = WithdrawalsNotInRewardsDELEGS`, `2 = DelplFailure`. HEAD has only `1 = DelplFailure` (`Rules/Delegs.hs:157-176`). **Insertion**:

> `ShelleyDelegsPredFailure` also lost `WithdrawalsNotInRewardsDELEGS` (tag 1), and `DelplFailure` was renumbered **tag 2 → tag 1** in the same commit. Every historical pre-Conway `DelegsFailure` wrapping a DELPL failure — i.e. every POOL and every DELEG failure, not just `DelegateeNotRegisteredDELEG` — was encoded at DELEGS tag 2 and no longer decodes; a modern blob at tag 1 decodes on an old node as `WithdrawalsNotInRewardsDELEGS`, a type error rather than a decode error. `ShelleyLedgerPredFailure` gained tags 2 and 3 (`ShelleyWithdrawalsMissingAccounts`, `ShelleyIncompleteWithdrawals`; `Rules/Ledger.hs:235-236`).

Line ref: *"current check at `Rules/Deleg.hs:291-294`"* is correct at `d77aaa244b` but not at HEAD, where it is `:329-331`.

### C-10 · HIS-20 · the stated consequence does not follow

**Claim**: *"The DRep stake distribution feeds RATIFY, so a wrongly-cleared delegation changes ratification outcomes."*

**Truth**: it does not, immediately. `computeDRepDistr`/`addToDRepDistr` drops delegations to credentials absent from `vsDReps` — both at HEAD (`eras/conway/impl/src/Cardano/Ledger/Conway/Governance/DRepPulser.hs:228-241`) and historically at `7cb30c27fe` (`:235-242`):
```haskell
        DRepCredential cred
          | Map.member cred regDReps -> updatedDistr
          | otherwise -> distr
```
A dangling delegation and a cleared one contribute identically. **Replacement**:

> The immediate `dRepDistr` is *unchanged*: `computeDRepDistr` drops delegations to credentials absent from `vsDReps`, historically and now. The divergence is latent in `CertState` and becomes RATIFY-visible only if the same DRep credential is **re-registered** before the state is repaired: historically the dangling delegators snap back to it, whereas under current source they were cleared. The PV9→PV10 `HARDFORK` rule `updateDRepDelegations` (`eras/conway/impl/src/Cardano/Ledger/Conway/Rules/HardFork.hs:82-104`) strips delegations to non-existent DReps, which **converges** the two states for every delegator whose DRep was not re-registered in the interim. Narrow the settling query to: a DRep un-registered in epochs 507–510, with ≥1 delegator, **and later re-registered before the PV10 hard fork**.

Two further citation errors:
- `preserveIncorrectDelegation` is a *parameter*, supplied as `(pvMajor pv < natVersion @10)` at `eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Deleg.hs:290` and `:301`; `:350-380` is where it is consumed (`:366`).
- The `66b2b85165` residual is **inverted**. Per the code and its in-source comment, predefined DReps get correct `unDelegReDelegDRep` handling in all phases; the preserved PV9 bug applies to `DRepCredential` delegatees during bootstrap. Replacement: *"`66b2b85165` restored the PV9 quirk for **`DRepCredential`** delegatees, and not for predefined DReps, which were already handled correctly during bootstrap."* The `Map.adjust`-is-a-no-op observation and the bootstrap-reachability argument (`DelegateeDRepNotRegisteredDELEG` skipped, `Rules/Deleg.hs:228-229`) are both correct.
- "Before" quote should be `pure certState { certVState = vState {vsDReps = Map.delete cred vsDReps} }`.

### C-11 · HIS-26 · the abort threshold and the `ScriptIntegrityHash` consequence

- *"if it carries fewer than 251 parameters, aborts deserialisation"* — in the lenient path `costModelInitParamCount` is never consulted. `mkCostModelsLenient` calls `mkCostModel` (`libs/cardano-ledger-core/src/Cardano/Ledger/Plutus/CostModels.hs:278-291`), which for `PlutusV4` runs `PV3.mkEvaluationContext` and fails on Plutus's own `CMTooFewParamsError`. `costModelInitParamCount` is used only by `guardNumberOfParameters` (JSON/genesis, `:194-203`) and by `decodeCostModelLegacy` (decoder version < 9, PlutusV1/V2 only). Replace with *"fewer parameters than the pinned `plutus-ledger-api` `PV3.mkEvaluationContext` requires"*.
- The `ScriptIntegrityHash` consequence is vacuous for Conway: `eraMaxLanguage = PlutusV3` (`eras/conway/impl/src/Cardano/Ledger/Conway/Scripts.hs:98`) and `toPlutusScript` returns `Nothing` for `SPlutusV4`, so no Conway transaction can carry a PlutusV4 script and `getLanguageView` is never asked for it. Drop *"which changes `ScriptIntegrityHash` computation for any transaction using that language"*; the surviving consequence is the decoder failure, plus a `costModelsValid`/`costModelsUnknown` split invisible on the wire.
- Add: `Procedures.hs:929`'s `ifDecoderVersionAtLeast (natVersion @12)` is **not** a gate on this — both branches call `decodeProtVer @era`. Same trap as HIS-19.

### C-12 · HIS-24 · one supporting sentence is wrong, and `EraUnbounded` survives

- *"For a replaying node all era transitions are `TransitionKnown` from the ledger state"* is incorrect. `mostRecentTransitionInfo` (`ouroboros-consensus/.../HardFork/Combinator/State.hs:141-144`) yields `TransitionKnown` only when `singleEraTransition'` returns `Just`; for the last era the code knows about, `shelleyTriggerHardFork = TriggerHardForkNotDuringThisExecution` → `Nothing` → `TransitionUnknown (ledgerTipSlot curState)` → `applySafeZone`, a tip-relative bound. Replacement: *"The removed branch was reachable only when the telescope tip sat in the last era the code knows about. A modern node replaying pre-Conway history never reaches it, so the change bites only at the chain tip: the last era's end is now `applySafeZone` from `TransitionUnknown (ledgerTipSlot)` — a bound that advances with the tip — instead of `EraUnbounded`."*
- `EraUnbounded` still exists and is still reachable, via `eraSafeZone = UnsafeIndefiniteSafeZone` (`State/Infra.hs:293-295`, `History/Summary.hs:256-272`) and via the `unsafeExtendSafeZone` escape hatch (`Qry.hs:562-568`). `CardanoBlock` never uses the former — only the `*EraParamsNeverHardForks` single-era variants do — so the headline holds, but say it that way.
- Evidence list omits the third file: `fixEndBound` was deleted from `ouroboros-consensus/src/Ouroboros/Consensus/HardFork/History/Summary.hs`, not from the two files named.

### C-13 · HIS-25 · "deleted" should be "moved"

The `SelfIssued` machinery was not deleted; the same commit re-homed it as the `BlockSupportsMetrics.isSelfIssued` method. At HEAD it is `ouroboros-consensus-cardano/src/shelley/Ouroboros/Consensus/Shelley/Node.hs:80-98`, and `shelleyBlockIssuerVKeys` is still a `BlockConfig` field (`shelley/…/Ledger/Config.hs:79-83`). Only its influence on the chain order was removed. Line ref: the removed clause is at `TPraos.hs:311`, not `:308`. Worth adding that HEAD documents the real motivation as *objectivity* for diffusion pipelining, citing this commit (`Block/SupportsDiffusionPipelining.hs:135-137`).

### C-14 · HIS-11 · line references

- *"Before `Rules/Utxow.hs:408-420` at `869117ec0b^`"* truncates before the load-bearing `else` branch, which is at `:423-425`. Use `:408-427`.
- *"After `:405-418`"* resolves to nothing; at HEAD it is `eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Utxow.hs:389-399`.
- Test vector: at HEAD both constructors carry `NonEmptySet ScriptHash` (`Utxow.hs:121-122`, `:135-136`), so the historical payload `MissingScriptWitnessesUTXOW (Set.fromList [])` is **unrepresentable** today. That sharpens the finding; say it. Current side should read `ExtraneousScriptWitnessesUTXOW (NES.singleton s2)`.
- Minor: `284e6791bd` introduced the gate as `missingScriptsSymmetricDifference pp = pvMajor (getField @"_protocolVersion" pp) > 6` (taking `pp`, literal `6`); the `pv`/`natVersion @6` form quoted is a later refactor.

### C-15 · HIS-13 · the description of the current code is stale

At HEAD it is neither `Map.lookup` nor `UM.extractStakingCredential` (`UMap.hs` no longer exists), and it does not short-circuit — `failOnJust` still runs and simply yields `Nothing`. `eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Deleg.hs:309-321`. Replacement: *"The current rule derives both checks from one account lookup; for an absent credential the balance check yields `Nothing`, so only `StakeKeyNotRegisteredDELEG` is emitted."* Add that `StakeKeyNonZeroAccountBalanceDELEG` now takes `Coin`, not `Maybe Coin` (`Rules/Deleg.hs:130-131`), so the historical `… Nothing` payload is unrepresentable — the CBOR shape changed, not only the failure count.

### C-16 · HIS-18 · the un-gated window was one week, not two

`eaae11f900` 2024-09-17 → `9f66649899` 2024-09-24. Also `Gov.hs:550-551` → `:549-550`, and in 2024 the predicate was spelled `HF.bootstrapPhase`, not `hardforkConwayBootstrapPhase` (same definition). Two caveats worth adding: `c2c95f79bf`'s phrase *"pre-Conway era"* is garbled — the check exists only in Conway, so it must mean the PV9 bootstrap phase — and the replay result is a claim in a commit message that cannot be independently verified offline.

### C-17 · HIS-19 · the settling query does not cover sub-claim 3

The `gov_action_proposal` query settles restrictions 1 and 2. Restriction 3 is about block *headers*. Add: `SELECT epoch_no, proto_major, count(*) FROM block GROUP BY 1,2 ORDER BY 1;` compared against each epoch's on-chain major. Whether any such header exists cannot be known offline. Also `Gov.hs:499-509` → `:488-499`.

### C-18 · HIS-22 · the commit ordering as printed inverts the narrative

See Commit verification. `9b0c43596d` (introduction) is an ancestor of `5197446d07` (fix); both were committed 2025-10-30. Print commit dates or state the topological order explicitly, otherwise the fix appears to predate the bug by six days.

### C-19 · HIS-04, HIS-08, HIS-01 · smaller citation points

- **HIS-04**: *"After: `…/Decoding/DecCBOR.hs:236-253`"* is correct **at HEAD**, but `613a76a2e6` itself left the code in `Decoder.hs` (the commit touches no other source file); the move to `DecCBOR.hs` came later. Say "current" rather than "after". Also: the CDDL change affected **both** `ipv4` and `ipv6` — `ipv6 = bytes .size (16 .. 1024)` → `bytes .size 16` — and the deleted comment reads in full: *"It is not possible to express a bytestring with no upper bound in CDDL, that's why the upper bound is set to 1024. In reality there is no such upper bound on the bytestring."* That comment is itself the best documentary evidence that the leniency was believed load-bearing, and is worth quoting in full.
- **HIS-08**: the commit body says *"pre-Alonzo eras"*, while the finding scopes it to decoder versions 2–8. The finding's scoping is the more accurate one (the normalisation sits outside both `ifDecoderVersionAtLeast` wrappers at `Address.hs:461-476`, so it applies at every version, and is only observable where a garbage pointer can survive decoding, i.e. below version 9). Note the disagreement rather than leaving the body unqualified. `Address.hs:459-476` is **exact**.
- **HIS-01**: at `53d2d44f76` the switch lived in `Shelley.Spec.Ledger.HardForks` (`shelley/chain-and-ledger/executable-spec/src/Shelley/Spec/Ledger/HardForks.hs`), not `shelley/.../HardForks.hs`. Worth adding that the conclusion is robust to whether `53d2d44f76` shipped in the node released for the Alonzo fork: the `else` branch it introduced *is* the pre-existing behaviour, so PV5 evaluates `resolution` either way.

---

## Refutations

No finding is refuted in full. Three specific claims are.

### R-1 · HIS-06 · "Existing golden data: `8c956b8c1a` **deleted** 16 lines of it, including the case that pinned the old rule"

False on both counts. `--numstat` gives `1 15` for `Test/Consensus/Protocol/Praos/SelectView.hs`. The 15 deleted lines (`8c956b8c1a^:SelectView.hs:66-78`) are a TODO comment plus
```haskell
     genIssueNo = pure 1
```
replaced by `csvIssueNo <- choose (1, 10)`. That was a workaround which *disabled* issue-number randomisation **because** the old rule was non-transitive; the commit **enabled** it. No case ever pinned the old rule: `tests_chainOrder` (`ouroboros-consensus/src/unstable-consensus-testlib/Test/Ouroboros/Consensus/Protocol.hs:27-33`) checks only `prop_lawfulEqAndTotalOrd` and `preferCandidate`/`Ord` consistency.

**Replacement text**: *"**Existing golden data**: NONE. `8c956b8c1a` changed `Test/Consensus/Protocol/Praos/SelectView.hs` by +1/−15, but what it deleted was the `genIssueNo = pure 1` workaround (and its TODO) that had *suppressed* issue-number randomisation because the old rule was non-transitive; it was replaced by `csvIssueNo <- choose (1, 10)`. `tests_chainOrder` tests only the `ChainOrder`/`Ord` laws, never a concrete ordering, so nothing pins either rule."*

### R-2 · HIS-05 · "the rule-level gate is gone" as a source-vs-chain divergence

Refuted. The gate is present at `Metadata.hs:157` and reproduces the historical era behaviour; the residual minor-version asymmetry is settled NONE from mainnet `epoch_param`. See C-3.

### R-3 · HIS-09 · "**CONFIRMED in principle** — pool operators who delegate to their own pool are the normal case"

Refuted as stated: that case is excluded by `notPoolOwner`. See the Exposure audit and C-4. The finding's *code* claims all hold; only the exposure verdict and its mechanism are wrong.

---

## Gaps

Ungated changes of exactly the shape this file hunts, which it does not report.

### GAP-1 · Babbage and Conway lost the Plutus script-context `EpochInfo` extension on 2026-05-22 · CONSENSUS-CRITICAL

The single most consequential thing this review found, and it is the mirror image of HIS-02.

Until `973493bade^`, the script context for **every** Alonzo-and-later era was built through the shared Alonzo UTXOS helper:
```haskell
-- eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/Utxos.hs:207 @ 973493bade^
    scriptsWithContext =
      collectPlutusScriptsWithContext (unsafeLinearExtendEpochInfo slot ei) sysSt pp tx utxo
```
`275df11290` (2026-05-22, "Introduce `LEDGERS` for Alonzo and pass `unsafeLinearExtendEpochInfo`") and `e78cb80643` (same day, "Use precomputed plutus contexts in Alonzo UTXOS") moved the extension into the **Alonzo** LEDGERS rule only:

| Path | Alonzo | Babbage / Conway / Dijkstra |
|---|---|---|
| Block validation (LEDGERS → `mkStAnnTx`) | `Rules/Ledgers.hs:129` — `unsafeLinearExtendEpochInfo slot ei` | `eras/babbage/impl/…/Rules/Ledgers.hs:133` — raw `ei` |
| `ApplyTx` / mempool | `Cardano/Ledger/Alonzo.hs:88` — extended | `Shelley/API/Mempool.hs:285` `defaultApplyTxWithValidation` — `epochInfo globals`, un-extended |
| `OutsideForecast` (UTXO) | extended | extended (shared, `Alonzo/Rules/Utxo.hs:395`) |

`type instance EraRule "LEDGERS" ConwayEra = Babbage.LEDGERS ConwayEra` (`eras/conway/impl/src/Cardano/Ledger/Conway/Era.hs:244`), so Conway inherits the un-extended path. The context reaches the script through `mkAlonzoStAnnTx`'s `ltiEpochInfo = ei` (`eras/alonzo/impl/src/Cardano/Ledger/Alonzo.hs:145`) and is consumed at `eras/babbage/impl/src/Cardano/Ledger/Babbage/Rules/Utxos.hs:142`, `:205`.

**Why this matters.** HIS-07 establishes that from `3c602e12b4` (2022-11-21) onward a Babbage or Conway transaction whose validity upper bound lies past the forecast horizon **passes** `validateOutsideForecast`, because that check uses the extended `EpochInfo` at every version. Under current source the same transaction then has its script context built with the *un-extended* `EpochInfo`, so `transValidityInterval` returns `Left`, producing `TimeTranslationPastHorizon` → `CollectErrors` → the transaction is rejected. The reference tree is internally inconsistent for Babbage and Conway, and `04e535fa1e`'s own rationale — *"we perform this extension universally, since its use is guarded by the earlier check"* — no longer holds there.

**Exposure**: UNKNOWN. It requires a PV7+ block containing a transaction with a redeemer and an `invalidHereafter` past that block's forecast horizon. HIS-07's settling query, widened past Babbage, is the right instrument:
```sql
SELECT b.block_no, tx.hash, tx.invalid_hereafter, b.slot_no
FROM tx JOIN block b ON tx.block_id = b.id
WHERE b.epoch_no >= 365 AND tx.invalid_hereafter > b.slot_no + 129600
  AND EXISTS (SELECT 1 FROM redeemer r WHERE r.tx_id = tx.id);
```
**Cannot be known offline.** It is also worth reporting upstream: this looks like a refactoring regression, not a rule change.

### GAP-2 · `3c97d156f5` — TICK subrule predicates stopped being evaluated at all (2025-02-12) · INTEROP

See C-8. `applyTick` switched to `asoValidation = ValidateNone` and lost its `error "Panic! applyTick failed"`. This is the change that actually removed the tripwire HIS-14 is about, it is ungated, and it is broader than `CorruptRewardUpdate`: from that date **no** TICK-subrule predicate is evaluated on the block-application path. HIS-14 should cite it, and a reimplementer should know that the current tree's TICK predicates are decorative.

### GAP-3 · `b39fca8334` renumbered `DelplFailure` from DELEGS tag 2 to tag 1 · INTEROP

See C-9. HIS-15 reports the *deletion* of tag 0 and tag 1 but not the *renumbering* of tag 2, which is by far the wider-reaching half: it affects every historical pre-Conway `ApplyTxError` wrapping any POOL or DELEG failure, and a modern blob at tag 1 mis-decodes on an old node as `WithdrawalsNotInRewardsDELEGS`.

### GAP-4 · The file's era ⇄ PV table has no evidence line

Lines 25–38 assert nine mainnet hard-fork epochs with no citation, and the file's method section names only two repositories, neither of which contains that information. The table happens to be exactly right (verified above against mainnet `epoch_param`), but as written it is the weakest-sourced part of a file whose whole value is provenance. Add the source, and remove the "unverified offline" hedge on the PV6 row.

---

## Overall assessment

This is a strong first pass. The archaeology is real: every one of the 49 commits exists, all but one are ancestors of `master`, and the before/after quotations are verbatim in every case I checked — including the four hardest ones (`613a76a2e6`, `7b125cebdb`, `3c602e12b4`, `5d1ed3ec00`). The systematic sweep is provably complete: every function that ever lived in `HardForks.hs` or `SoftForks.hs` is accounted for, either as a surviving `hardfork*` predicate or as a reported finding. That is the part that would have been easiest to get wrong and it is right.

The weakness is not in the archaeology but in the *classification*. Two findings (HIS-05, HIS-09) describe gates that are still in the tree — one in a decoder keyed on `eraProtVerLow`, one in `filterRewards` — and both are filed under "divergences that stop or corrupt a from-genesis sync" with CONSENSUS-CRITICAL severity, which the file's own Behaviour paragraphs contradict. They are real reimplementation traps and belong in the catalogue; they are not source-vs-chain divergences. One exposure claim (HIS-09) is CONFIRMED on an argument that names the one case the code excludes.

Set against that, one exposure verdict was too *pessimistic* in a way that matters more: fifteen findings are declared unanswerable offline, and four of them are answerable from a mainnet db-sync dump sitting in the `cardano-node` repository — including the two that the file itself identifies as contingent on a single fact (HIS-05's minor versions, HIS-32's deposits). Both resolve in the file's favour. The lesson for the next pass is the one the brief anticipated: the search boundary was drawn at two repositories, and the evidence was in a third.

**The three that would break a from-genesis sync first**, in the order a syncing node would hit them:

1. **HIS-03** (Shelley, epoch 208 onward) — `Coin` lost `decodeInteger`. A decoder-level over-rejection reachable from the transaction-body `fee` field, at the very first Shelley block that carries a non-canonical `Coin`. Nothing downstream can recover from it, and the current source looks perfectly reasonable.
2. **HIS-04** (Shelley, epoch 208 onward) — IPv4/IPv6 relay addresses lost trailing-byte tolerance. Same class, same era, and the strongest documentary case in the file: a deliberate three-year leniency, a CDDL comment saying *"in reality there is no such upper bound"*, and a commit that removed both "regardless of decoder version". One padded relay address in one pool registration stops the sync.
3. **HIS-02 + GAP-1** (Alonzo, epoch 290 onward) — the forecast-horizon problem, which is the only one confirmed by first-hand testimony to exist on chain. A correct bounded era summary without the linear extension stops at the first such Alonzo block; and the same mechanism is now missing from Babbage and Conway in the reference itself, so a reimplementer who copies today's Haskell inherits a second, newer inconsistency on top of the first.

HIS-09, previously ranked first in the file's own summary, drops out of this list: current source computes PV2 rewards correctly, so the risk is only that a reimplementer follows the stale `findMax` comment — and even then, the affected credentials are narrower than claimed.
