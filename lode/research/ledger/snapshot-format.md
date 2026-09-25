---
type: Research
title: "Conway ledger snapshot — format, acquisition, decode (M2)"
---

# Conway ledger snapshot — format, acquisition, decode (M2)

Multi-agent research (web + local cardano-ledger source), reconciled here. The
headline: modern snapshots are **UTxO-HD** — the UTxO is split out of
`NewEpochState` into a separate **MemPack**-encoded `tables` file (not CBOR).

## Acquisition (Preview, Conway) — chosen route

**Amaru's published Preview snapshots on Cloudflare R2.** No synced node, no
Mithril key management. URL: `https://pub-b844360df4774bb092a2bb2043b888e5.r2.dev/<slot>.<hash>.tar.gz`.
Epochs 646/647/648 are published. We use **epoch 646**:
`55900798.fa9a65c8e47415e16e1409b9876f62848f9838cfffb60172dcd980c425a7d26f`.
Fetched to `snapshots/preview/<point>/` (gitignored; ~222 MB gz, ~400 MB on disk).

Tarball contents:
- `meta` (69 B): `{"backend":"utxohd-mem","checksum":<crc>,"tablesCodecVersion":1}`. A real
  node writes `crc = crcOfConcat(crc32(state), crc32(tables))`: the CRC-32 of the two CRCs as
  ASCII decimal, concatenated (ouroboros-consensus `V2/InMemory.hs`, `Util/CRC.hs`). Verified on
  preview e1431 (node 11.1.2): `1513168799 = crc32("376451221" ++ "4019612950")`.
- `state` (~9.3 MB): `ExtLedgerState` CBOR — the `[1,[ledgerState,headerState]]`
  wrapper, **with an empty UTxO map** (UTxO-HD splits it out).
- `tables/` (~369 MB): the UTxO, a MemPack map (the InMemory backing store dump).
- `bootstrap.headers.json`: Amaru's headers around the point (ignore for ledger).

(Mithril `cardano-database --include-ancillary` yields the same `utxohd-mem`
directory but with more setup + an uncertified ancillary key; use only for an
arbitrary recent point.)

## Supported owner-external reader contract

`ledger-conway` exposes
`com.zw3rk.bean.ledger.conway.api.LedgerSnapshotReader` as the narrow
snapshot boundary for split consumers. `open(snapshotDir, networkId, limits)`
requires regular non-symlink `meta` and `state` files plus either
`tables/tvar` or the legacy flat `tables`; it checks `utxohd-mem`, table codec
1, the checksum (the node's `crcOfConcat` form, or the older state-only CRC),
and configured state/table/allocation bounds before
publishing values.

The byte contract is deliberately asymmetric:

- `Header.rawProtocolParametersCbor` is an owned copy of the **exact source
  item** from `state`. It is retained byte-for-byte because N2C consumers can
  need the snapshot's deployed positional-array representation.
- `Output.canonicalTxOutCbor` is **not** a captured or verbatim table value.
  MemPack is decoded to copied address/value/datum/reference-script semantics,
  an inline datum is validated as one well-formed data item but exposed as its
  **exact on-chain bytes** (upstream `BinaryData`; order and repeated map keys
  untouched), so Blake2b-256 of `InlineDatum.cbor()` is the datum hash; assets are sorted
  deterministically, and a fresh Conway TxOut map is encoded. Inline datums and
  reference scripts retain their exact source bytes inside that fresh outer encoding,
  because their identities are hashes of those exact bytes (a datum: Blake2b-256;
  a script: Blake2b-224 of the language tag plus the bytes); both native and
  Plutus values expose that owned 28-byte script hash.

Outputs are read through one active, forward-only, creator-thread-confined
cursor. The cursor reports a declared count for definite maps and a consumed
count for both map forms, validates complete EOF at exhaustion, and releases
its channel and mapping arena on close or decode failure. The reader does not
retain every TxIn merely to prove global uniqueness—that would violate the
bounded-heap purpose—so an importing keyed store must reject duplicate
references.

## Decode path — `state` → PParams (CBOR; our codec handles it)

```
state        = [ 1, [ ledgerState, headerState ] ]
ledgerState  = telescope8< … , [2, shelleyLedgerState@conway], … >   ; HardForkState, already at Conway
shelleyLedgerState = [ withOrigin<tip>, NewEpochState, transition, perasCertRound ]
NewEpochState  = array(7) [ nesEL, nesBprev, nesBcur, nesEs, nesRu, nesPd, stashedAVVM ]
EpochState     = array(4) [ accountState, LedgerState(=esLState, index 1), snapshots, nonMyopic ]
LedgerState    = array(2) [ CertState(index 0), UTxOState(index 1) ]    ; cert state encoded FIRST
UTxOState      = array(6) [ utxo(EMPTY here), deposited, fees, GovState(index 3), stakeDistr, donation ]
ConwayGovState = array(7) [ proposals, committee, constitution, curPParams(index 3), prevPParams, future, drepPulser ]
PParams(Conway)= positional array; idx 0 minFeeA, 1 minFeeB, 5 keyDeposit, 6 poolDeposit, 14 coinsPerUTxOByte, …
```
Reachable with a generic CBOR **skipValue** (we have it): step into arrays,
length-skip CertState/proposals/etc., decode `cgsCurPParams`. **Caveat:** the
local `cardano-ledger` checkout is stale (pre-release Conway: 3-field GovState,
no MemPack); use the **released** 7-field `ConwayGovState` (PParams at idx 3) and
verify the PParams field order against released `Conway/PParams.hs`.

## Decode path — `tables/tvar` → UTxO (MemPack, the hard part)

Outer is CBOR, contents are MemPack:
```
tvar      = array(1) [ utxo-map ]
utxo-map  = { * txin_bytes => txout_bytes }    ; CBOR map (indefinite on disk: 81 bf …)
txin_bytes  = CBOR bstr wrapping  BigEndianTxIn  = 32 raw txid bytes ++ 2-byte big-endian TxIx  (always 34 B)
txout_bytes = CBOR bstr wrapping  MemPack(CardanoTxOut) (era-tagged; Conway→Babbage TxOut)
```
So iterate with our CBOR reader (array(1), then map of bstr=>bstr), then MemPack-
decode each key/value. **MemPack TxIn**: easy (32 + small index). **MemPack
TxOut**: `packTagM tag` then compact-address + compact-value — the fiddly bit
(tag 0 `[addr,val]`, 1 `+datumHash`, 4 `+inlineData`, 5 `+datum+script`, 2/3
Ada-only). Gate on `tablesCodecVersion==1`; validate `meta.checksum` (see `meta`
above).

## Hashes (all Blake2b-256) — CONFIRMED live in M2 task 14

- **tx id** = Blake2b-256(canonical `transaction_body` bytes).
- **block_body_hash** = Blake2b-256( H(tx_bodies) ‖ H(tx_wits) ‖ H(aux) ‖ H(invalid) ),
  each segment hashed first (Conway segwit, 4 components). ✓ verified.
- **header hash** = Blake2b-256( CBOR of `[header_body, kes_signature]` ). ✓ verified
  (equals the chain-sync Point hash).

## Minimal forward-validation rules (Conway phase-1)

Per tx, against the UTxO: (1) inputs exist + non-empty; (2) value preserved
(`Σ in + withdrawals + refunds == Σ out + fee + deposits + donation`; mint adjusts
assets; simplest first cut `Σin == Σout + fee`); (3) `fee ≥ txSize*minFeeA +
minFeeB` (+ ref-script tier, defer); (4) min-UTxO / network-id / validity-interval;
(5) **UTXOW**: each vkey witness Ed25519-valid over the tx id (done, task 16) +
completeness vs required signers. Start with vkey-only payment txs; layer in
deposits/withdrawals/mint, then scripts/collateral/script-data-hash.

## Risks (ranked)

1. **MemPack UTxO table** — undocumented, MemPack, encoder/decoder asymmetry by
   `tablesCodecVersion`. Decode against observed bytes; round-trip a few + check count/CRC.
2. **Stale local ledger** vs released wire format (GovState/PParams). Use released CDDL/source.
3. Skipping CertState/Proposals to reach PParams — large; use generic skip, don't interpret.
4. min-fee ref-script tiering, script-data-hash, collateral — defer (non-script txs dominate).

Full agent report + source citations: see git history / this session's research.

## CONFIRMED (2026-06-07) — implemented + verified against the real snapshot

- **PParams walk** → minFeeA=44, minFeeB=155381 from the real `state` (SnapshotLoader).
- **MemPack TxIn**: 32-byte txid + 2-byte **big-endian** index (the consensus
  `BigEndianTxIx` wrapper; generic MemPack ints are little-endian).
- **MemPack TxOut value**: **no era tag** (bare Babbage TxOut). 1-byte ctor tag:
  0/1/4/5 = `CompactAddr` (VarLen len + CIP-19 bytes) then `CompactValue`
  (tag 0 ada / 1 multi-asset) then the **coin as a VarLen** (base-128 big-endian,
  NOT a raw Word64); 2/3 = ada-only (credential + 32-byte Addr28Extra) then
  `CompactForm Coin` (`0x00` + VarLen). On-disk value = MemPack blob inside a
  CBOR byte string (TablesCodecVersion1). Loaded 2,453,241 entries; all coins
  positive; total ≈ 30 G₳ (verified via SnapshotUtxoIT + forward value conservation).
- **tx size for min-fee**: a no-aux tx serializes as the **3-element**
  `[body, wits, isValid]` — the null aux slot is omitted (verified: a tx paying
  exactly min-fee reconciles only without the null byte).
- **Forward validation** (PreviewForwardValidationIT): inputs-exist +
  vkey-witnesses + ADA value-conservation (cert-free) + min-fee, applied
  block-by-block from the snapshot point.

## CONFIRMED (2026-06-07, cont.) — payment credentials + witness completeness

The MemPack TxOut now also yields the **payment credential** (key/script + the
28-byte hash), verified against cardano-ledger source (pinned commit
`faa7a9dc`, `mempack` upstream) and against live consensus:

- **CompactAddr (tags 0/1/4/5)**: the value is `CompactForm (Value era)` (Mary
  compact: ADA + multi-asset); we read the coin as its first VarLen. The address
  is raw CIP-19 — header **bit 4 (0x10) = payment is a script**, bytes [1,29) =
  the 28-byte payment hash (`Cardano.Ledger.Address`: `payCredIsScript = 4`).
  Header **bit 7 = Byron/bootstrap** (no Shelley credential).
- **Addr28Extra (tags 2/3)**: a 32-byte blob of four **host-endian** (LE here)
  `Word64` `(w0,w1,w2,w3)` with **no byte-swap** in MemPack. The payment hash is
  the big-endian rendering `BE(w0)‖BE(w1)‖BE(w2)‖BE(high 32 bits of w3)`
  (`PackedBytes28`); **w3 bit 0 set ⇒ key hash, clear ⇒ script** (the *opposite*
  polarity of the CIP-19 header bit). The leading staking `Credential` is a
  1-byte tag (**0 = script, 1 = key** — yet another polarity) + 28 bytes.
- **TxOut tag histogram** of the Preview epoch-646 snapshot (2,453,241 entries):
  `[0]=1,291,421 [1]=18,503 [2]=866,066 [3]=894 [4]=260,092 [5]=16,265` — so the
  Addr28Extra path is ~35% of the UTxO. All decoded with the map parsing to the
  exact entry count (byte-walk lengths correct for every tag).
- **Live witness completeness**: a forward tx spent an Addr28Extra (tag 2/3)
  input and its required vkey witness matched (`Blake2b-224(vkey)` ==
  decoded key hash), so the Addr28Extra decode is verified against consensus.

## CONFIRMED (2026-06-07, cont.) — multi-asset value (MemPack CompactValue)

The TxOut value for tags 0/1/4/5 is a MemPack `CompactForm (MaryValue)`
(`MaryCompactValue`), verified against cardano-ledger
`Cardano.Ledger.Mary.Value` at commit **`faa7a9dc347697b11d4da5b7818b1731e11aeeef`**
(note: the earlier-recorded `…faa7a9dceae…` was a wrong hash; content was right):

- **Value tag byte**: `0x00` ada-only (then VarLen coin); `0x01` multi-asset
  (then VarLen coin, VarLen `numMA`, then a `Length`-prefixed `rep` blob). This is
  a separate tag from the TxOut constructor tag, and tags 0/1/4/5 can be either.
- **rep layout** (`n` = numMA; all offsets relative to rep start; words are
  host-endian/LE; no byteswap, same as Addr28Extra): region A = `n×u64`
  quantities at `8i`; B = `n×u16` policyId offsets at `8n+2i`; C = `n×u16`
  asset-name offsets at `10n+2i`; D = unique 28-byte policyIds; E = unique
  asset-name bytes. Asset-name **length is not stored** — it runs from its offset
  to the next distinct-greater offset, else the rep end (so an empty name's
  offset is the rep end → length 0).
- **Quantities** are unsigned `u64`; **policyId** 28 bytes; **assetName** 0–32 bytes.
- **CBOR side**: output values `[coin, {policy=>{name=>amount}}]` and the mint
  field (tx_body key 9, signed amounts — burns are negative) decode to the same
  `MultiAsset` bundle.
- **Live verification**: forward validation enforces per-asset conservation
  `Σ output − Σ input == mint`; 26 multi-asset txs across 184 Preview blocks all
  conserve, so the rep decode is verified against consensus.

## Phase-1 validation — implemented (all live-verified vs Preview)

Forward validation (PreviewForwardValidationIT) now enforces, per tx:
inputs-exist; vkey-witness validity + completeness (key-locked inputs +
required_signers); native-script satisfaction (script-locked inputs);
ADA value conservation (incl. certificate deposits); native-asset
conservation (`Σ out − Σ in == mint`); min-fee; maxTxSize; min-UTxO
(`(160+size)·coinsPerUTxOByte`); output network id; and the validity
interval vs the block slot. Phase-2-failed txs consume collateral.

**Still deferred:** Plutus phase-2 (script execution — see the PluC
reference); the **reference-script min-fee tier** (needs reference-input
script resolution; the current min-fee safely *under*-approximates, so it
never false-rejects); minting-policy script satisfaction; and the
withdrawal/cert/governance witness requirements (the spent-input +
required_signers subset is enforced).

## M2.6 — epoch boundary (nonce + stake distribution + rewards, all verified)

- **Praos nonces** loaded from the headerState + the evolution mechanism
  implemented (see [praos-nonce.md](../crypto/praos-nonce.md)).
- **PoolDistr (`nesPd`)** loaded — 259 Preview pools, total active stake
  ~472e12, relative stakes sum to exactly 1.0 (`SnapshotLoader.loadPoolDistr`).
  Conway layout `[ {poolId => [Rational, totalStake, vrf]}, totalActiveStake ]`.
- **Stake distribution** decoded and verified: aggregating a `SnapShot` by pool
  reproduces `PoolDistr` exactly (259/259), built from the **`set`** snapshot.
- **Rewards** recomputed and verified bit-exact vs the snapshot's `nesRu` (all
  3879 credits, ΔT, ΔR) — see [rewards.md](rewards.md).
- **VERSION DRIFT resolved** (was: a blocker). The research commit
  `faa7a9dc347…` describes `SnapShot` as 3 fields `[stake, delegations,
  poolParams]`, but the Preview snapshot encodes it with **2 fields**: field 0 a
  combined `{credential => [coin, poolId]}` map (stake + delegation together) and
  field 1 a `{poolId => 10-field reward-state row}` map (a *non-canonical* row,
  not the 9-field `PoolParams` group — see rewards.md for the decoded layout).
  Cracked empirically from the bytes and confirmed by the bit-exact `nesRu` /
  `PoolDistr` matches; the external cardano-node oracle was not needed.
