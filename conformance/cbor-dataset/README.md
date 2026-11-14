# CBOR dataset conformance

Does bean decode exactly what the Haskell decoder decodes? A disagreement on any wire byte is a
potential chain fork. This directory runs bean's production decoders against the deterministic CBOR
corpus of `r2rationality/cardano-cbor-dataset` and records every disagreement.

## The dataset

| | |
|---|---|
| Source | <https://github.com/r2rationality/cardano-cbor-dataset> |
| Pin | the full commit id in [`pin`](pin) (`bf426babc99c0d9d214f7f692847d671eca62185`, 2026-10-02) |
| Generated at ledger | `6176e413b2be9880c23cedbdaa899f9752693b22` (the dataset's `Dockerfile`) |
| Eras | Conway (protocol version 11.0) and Dijkstra (12.0), read from the dataset's own `dataset/reports/<era>/latest.json`, never hard-coded |
| Licence | **none**: the dataset has no licence file |

Because the dataset has no licence, **no dataset file, and no bytes copied from one, may enter this
repository** (not as a resource, not as a hex literal, not in a commit message). The corpus lives
only in the gitignored cache `.cache/cbor-dataset`. A regression test in the normal suite uses a
hand-built minimal input and cites the sample id it was derived from.

The generating ledger revision is NOT one of bean's pins (mainnet `a8202cd7f3`, Leios `d93c6546`).
The owner accepted this on 2026-10-06. A divergence that exists only because of that difference is
recorded as such, with the upstream source cited at both revisions.

Layout (dataset README, *Output layout*): `dataset/<era>/<rule>/valid/NNNNN-<sha>.input.cbor` with
`.expected.cbor` beside it, and `dataset/<era>/<rule>/invalid-zap-{0,1,2,3}/...input.cbor`. The
directory is the oracle: `valid` means the Haskell decoder accepts, every `invalid-zap-N` means it
rejects (`-0` is generator output the decoder rejects, `-1..3` are mutations).

## Running it

```
make cbor-dataset-fetch    # NETWORK, explicit. Fetches the pin into .cache/cbor-dataset and verifies it
make cbor-dataset-check    # no network. Runs :ledger-conway:cborDatasetTest :ledger-dijkstra:cborDatasetTest
```

* **Fetch is the only network step.** `conformance/cbor-dataset/fetch.sh` runs `git fetch --depth 1
  <url> <full sha>`, refuses unless `FETCH_HEAD` equals the pin, checks out that commit, and writes
  `.verified-commit`. The content is verified by git's own object ids: a commit id is the SHA-1 of
  the commit object, which names the tree, which names every blob, so a clean checkout of the
  pinned id is the pinned content. A separate archive SHA-256 would be a second pin to keep in step
  with the first and would add nothing the object ids do not already give. `transfer.fsckObjects`
  is on. `CBOR_DATASET_URL` and `CBOR_DATASET_DIR` override the URL and the cache location.
* **Nothing else touches the network.** `gradle test`, `make check` and `make policy-check` never
  need the corpus: the era tests carry the JUnit tag `cbor-dataset`, `test` excludes it, and
  `cborDatasetTest` runs only it.
* **Never vacuous, never silent.** `cbor-dataset-check` first runs `fetch.sh --verify` (the cache
  is the pinned commit and has not been touched). If the corpus is missing, or not at the pin, or
  does not match the Haskell reference report's counts (a truncated fetch), it fails with a plain
  message naming `make cbor-dataset-fetch`.
  After Gradle, the target also asserts that both era tests EXECUTED in this run (a fresh
  `build/test-results/cborDatasetTest/TEST-*.xml` with `tests>=1` per module), so a renamed or
  untagged class cannot pass with zero tests.
* **The fetch only replaces a cache it made.** A `CBOR_DATASET_DIR` that exists, is not empty and
  holds no `.verified-commit` is refused, never deleted.
* Output: one summary line per rule on the console, `build/reports/cbor-dataset/<era>.json` in each
  module (`ledger-conway`, `ledger-dijkstra`), and `BUILD SUCCESSFUL` only if the ratchet is exact.
* `cbor.dataset.timeoutMillis` (default 20000) is the per-sample wall-clock bound.

### Bumping the pin

1. Edit [`pin`](pin) to the new full 40-hex commit id.
2. `make cbor-dataset-fetch`, then `make cbor-dataset-check`. New divergences fail; so do
   acknowledged entries that vanished.
3. Triage the change in its own commit with `make cbor-dataset-baseline` (rewrites the acknowledged
   files, keeping the status of every entry that survives) and review the diff.

## What each sample is judged on

Bean's outcome per sample is exactly one of four classes, never folded together:

| Class | Meaning |
|---|---|
| `ACCEPT` | the decoder returned |
| `REJECT` | the decoder threw one of the rejection types its mapping declares |
| `CRASH` | it threw anything else (`NullPointerException`, `IndexOutOfBoundsException`, `StackOverflowError`, `OutOfMemoryError`, ...) |
| `HANG` | it exceeded the per-sample bound (the worker is interrupted and abandoned) |

A `CRASH` or `HANG` on ANY sample, valid or zapped, is a finding of its own, since a hostile peer
can send those bytes. It never counts as a correct rejection. Samples of a rule in state `UNMAPPED`
are counted as `NOT_RUN` and listed; the report of an era with any is not `successful`.

Verdicts: a `valid` sample must be accepted and, for a `ROUND_TRIP` rule, bean's re-encoding must
equal `.expected.cbor`; an `invalid-zap-N` sample must be rejected.

* **Normaliser.** The re-encoding of a rule NOT in the hashed list is normalised per the dataset
  README (*Normalization specification*) before it is compared: indefinite to definite containers,
  chunked strings joined, minimal heads, bignums folded to native heads when the value fits,
  rationals reduced. `CborNormalizer` is independent of bean's own reader and writer. It is tested
  against hand-built vectors in the normal suite (`CborNormalizerTest`) and, at check time, against
  the dataset's own `normalization-vectors/` (fetched, never vendored): a wrong normaliser fails the
  run before any rule is judged.
* **Hashed rules** (`auxiliary_data`, `native_script`, `transaction_witness_set`, `header`,
  `redeemers`, `plutus_data`, `transaction_body`) are never normalised: a re-encoding must equal the
  `.expected.cbor` and the `.input.cbor` bytes exactly.
* Bean's output is never compared with itself: the reference is always the `.expected.cbor` file.

## The three rule states

Every (era, rule) has one explicit entry in its era's mapping file
(`ledger-conway/src/test/java/.../conway/ConwayCborDatasetMappings.java`,
`ledger-dijkstra/src/test/java/.../dijkstra/DijkstraCborDatasetMappings.java`), and the run fails if
a corpus rule has no entry or an entry names no corpus rule.

| State | Meaning |
|---|---|
| `ROUND_TRIP` | decode, re-encode with bean's own encoder, compare |
| `DECODE_ONLY(reason)` | bean has no encoder for this type; the reason says where its bytes come from instead |
| `UNMAPPED(reason)` | bean has no decoder entry point for this rule, or it is not mapped yet |

A mapped rule cites its production decoder entry point as `file:line`: the one the node uses for
bytes from the wire or from a block, not a test-only decoder. Where that entry point decodes a
larger structure, the sample is embedded in the smallest wrapper that reaches it and a sample with
bytes after the item is rejected (the mapping says so). Each mapping also declares the throwable
types its decoder uses to reject.

**The framing gate.** A wrapper must pass the same framing gate production applies, at the decoder
version of the report's protocol version, before it reaches the rule's decoder: every Conway or
Dijkstra transaction body and witness set first goes through `TxPartGrammar`
(`TxPartGrammar.check(part, Part, TxEnvelope.decoderVersionFor(protocolMajor))`, then
`TxPartGrammar.normalize`), as `ConwayBlockBody.java:343` and `ConwayTx.java:136` do. Below decoder
version 12 that gate refuses the ordinary indefinite `[a, b, ...]` form of every `RecD` record
(`anchor`, `gov_action_id`, `voting_procedure`, `proposal_procedure`, `ex_units`, `value`) and
accepts the header-first form. A mapping that calls the inner decoder on raw bytes accepts what
production never lets through and records a harness artefact as a divergence. The Conway `value`
mapping is the worked example, with a hand-built test (`ConwayCborDatasetMappingsTest`).

**A `ROUND_TRIP` codec must call a production encoder** (or return the bytes bean itself stores and
hashes, as Conway `plutus_data` does), never an encoder written inside the mapping: that would
measure test code. When bean has no encoder reachable from the module, the rule is `DECODE_ONLY`
with that reason (Dijkstra `block_body`). Before relying on that, check the production encoders
of the stock node's `EncCBOR` in `ledger-conway` (`StockShapes`/`StockCbor.reencode`, `StockTxOut.encode`),
which `ledger-dijkstra` reaches through `api(project(":ledger-conway"))`.

**One mapping per rule.** The harness takes one entry point per rule. Several rules have more than
one production decoder (`credential`: `DijkstraCredentials` for body keys 14/24/26, the Conway
decoders for certificates and voters; `value`: outputs and mint; `plutus_data`: witness datum,
redeemer data, inline datum). Only one can be checked per rule; whether a rule may carry several
named entry points is an open decision for CBD-C / CBD-D.

A mapping may not declare a rejection type that also covers `NullPointerException`,
`IndexOutOfBoundsException`, `ClassCastException`, `ArithmeticException`, `StackOverflowError` or
`OutOfMemoryError` (`Throwable`, `Exception`, `RuntimeException`, `Error`, ...): those are `CRASH`
and the `RuleMapping` constructor refuses such a type.

Mapping files are per era, so the workstreams that map the remaining rules (CBD-C for Conway,
CBD-D for Dijkstra) edit different files. Every rule not yet mapped is listed as `UNMAPPED` with a
`PENDING CBD-C` / `PENDING CBD-D` reason; replace the entry, never add a second.

## The ratchet

Divergences are recorded exactly, not fixed here. `acknowledged/<era>/<rule>.txt` holds one tab
separated line per divergence:

```
<sample id>  <expected verdict>  <bean outcome class>  <note>  <status>
value/valid/00004-8f53011f531e44f7   ACCEPT   ACCEPT   REENCODE_DIFFERS   UNTRIAGED
```

* `note` is `-`, or the detail that tells divergences of one outcome apart: `REENCODE_DIFFERS`,
  `REENCODE_UNNORMALISABLE`, or the throwable class of a `CRASH`.
* `status` is `UNTRIAGED` (every baseline entry), `BUG` or `ACCEPTED`. Triage, that is fixing bean or
  classifying a divergence as accepted, is the workstream after the baseline.
* The check passes only when the actual divergence set EQUALS the acknowledged set: a new
  divergence fails, and so does an entry that no longer diverges. A rule without a file has none.
* A harness or mapping mistake is not a divergence: fix the harness.

## Report

`build/reports/cbor-dataset/<era>.json` follows the dataset's own *Report output format* (`corpus`,
`protocol_version`, `successful`, `totals`, `rules`, `failures[sample, rule, class, reason]`) so it
compares directly with the Haskell `dataset/reports/<era>/latest.json`. The extra top-level
`harness` object carries what the format has no place for: each rule's state, entry point and
reason, and its counts of the four outcome classes and of samples not run.

## Where things are

| Path | What |
|---|---|
| `testkit/.../testkit/cbordataset/` | the harness: corpus walker, runner, normaliser, ratchet, report |
| `testkit/src/test/.../cbordataset/` | the harness's own tests, on a hand-built corpus (normal suite) |
| `ledger-*/src/test/.../*CborDataset*` | per-era mappings and the tagged test |
| `buildSrc/.../CborDatasetSupport.kt` | the `cborDatasetTest` Gradle task, shared by both modules |
| `conformance/cbor-dataset/{pin,fetch.sh,acknowledged/}` | the pin, the fetch, the ratchet |

## Baseline at CBD0

CBD0 wires one valid-bearing rule per era as proof (value, plutus_data, credential); the other
rules are `UNMAPPED` pending CBD-C and CBD-D. The numbers below are measured in the default
configuration: `cardano.bean.strict-wire.enforce` is off (`StrictWireValidation` is default-off). The
acknowledged files are the record. Each era has its own table so CBD-C and CBD-D edit different
lines.

### Conway (protocol 11.0)

CBD-C maps all 25 Conway rules; every acknowledged Conway entry is `UNTRIAGED` (triage, meaning
fixing bean or classifying a divergence as accepted, is the next workstream), except the verified
`ACCEPTED` set `gov_action` (the hard-fork protocol version union rule, see its row).

Wire rules run through `ConwayTx.decodeTransaction(tx, 11)` (the TxSubmission2/mempool decoder:
`TxEnvelope.read`, the framing gate at decoder version 9, then `decodeBody`/`decodeWitnessSet`) with
the sample embedded in the smallest standalone transaction that reaches its decoder. `block` and
`header` use `BlockView.decode` and `BlockHeader.decodeConway`. Each mapping cites file:line in
`ConwayCborDatasetMappings`; a sample with a byte after the item is rejected by the mapping.
Zap columns are agreements out of the samples present (a rule can lack a severity).

Chunked (indefinite-length) byte and text strings are refused below decoder version 12 in every
typed position of a transaction part (`TxPartGrammar`, as cardano-ledger-binary's `decodeBytes`,
`decodeByteArray` and `decodeString`), except in Plutus Data and metadata. This cleared 515 Conway
entries (`conway-chunked-strings-accepted`); the rest of the zap columns are other causes.

Plutus Data is refused wherever the ledger decodes it (`TxPartGrammar`, `PlutusDataGrammar`): witness-set
key 4, a redeemer's data and the content of an inline datum, which must also be `#6.24` over a byte string
holding exactly one value. The rule has no decoder-version gate (`fromPlainDecoder`, cardano-ledger
`Plutus/Data.hs:99-103`; plutus-core `PlutusCore/Data.hs:208-307`). It cleared 192 Conway and 1,014 Dijkstra
entries (`plutus-data-kept-raw`); the 300 Conway `plutus_data` entries stay acknowledged until the mapping
runs the gate before the typed decoder.

A `script_ref` (output key 3, in an output list, a collateral return and a Dijkstra sub-transaction) is
read as cardano-ledger's `decodeCIC "Script"` reads it (`TxPartGrammar`, `TxAuxDataGrammar.scriptRefPayload`;
`Babbage/TxOut.hs:640, :657-660, :769-776`, `Alonzo/Scripts.hs:728-759`, `Allegra/Scripts.hs:235-245`): `#6.24`
over a byte string (definite below 12) holding one `[type, script]` record and nothing after it; a key or
script hash of exactly 28 bytes, a slot that is an unsigned integer; chunked strings, native tag 6 and Plutus V4
from decoder version 12 only. A block that holds a malformed `script_ref` is refused as a block. It cleared
all 311 Conway and 300 Dijkstra `script` entries and one `transaction_output` entry per era
(`ref-script-errors-swallowed`). `ConwayOutputCodec.decodeReferenceScript` throws on a script it cannot
read; the stored-output read (`decodeTxOutEntry`) never throws and counts what it cannot read
(`ConwayOutputCodec.unreadableStoredScripts`). The reference-script hash of the guard script and of Plutus V4
is carried, not checked against a Haskell hash: that is open.

A transaction field outside the size, range or arity its Haskell type admits is refused on every path that
decodes a transaction (cluster `tail`, T2-J; `ConwayCbor.readHash`, `readBoundedText`, `readWord16`, `TxFieldRefused`):
a hash of the wrong length (`PackedBytes n`, `DecCBOR.hs:547-553`), a `Url` or `DnsName` over 128 UTF-8 bytes (64 below
decoder version 9, `BaseTypes.hs:645-698`), a relay that is not tag 0..2 of exact arity or whose port is above 65535 or
whose address is not 4 or 16 bytes (`StakePool.hs:435-449`), an anchor that is not a two-field record of text and a 32-byte
hash (a proposal and a constitution anchor is not optional), a legacy output with a datum hash that is not 32 bytes or
with more than three terms (`Babbage/TxOut.hs:559-582`), an input index above 65535 (`TxIx` is a `Word16` at the pin,
`BaseTypes.hs:925-928`), a hard-fork major above 13 or, from decoder version 12, a minor above `Word32` (below 12 a `Natural`: the union rule of the `gov_action` row),
and a vkey witness of the wrong size. `ConwayBlockBody` rethrows `TxFieldRefused`, so the block is refused as the network
refuses it instead of the transaction being contained. Stored data is read as it stands (the stored-output read, the
stored native-script reader, the archive, fold and snapshot governance readers). Cleared: 129 Conway and 815 Dijkstra
entries (392 of the 409 `tail` entries; the others were cleared earlier, or belong to another cluster, or are the bootstrap
witness owner gate); no valid sample is refused because of a bound.

| Rule | State | valid | zap-0 | zap-1..3 | CRASH | Notes |
|---|---|---|---|---|---|---|
| `auxiliary_data` | `ROUND_TRIP` (hashed: stored `rawAuxiliaryData`) | 47/49 | 51/51 | 300/300 | 0 | the 2 refused valid samples use the ordinary indefinite `[metadata, scripts]` record, refused below decoder version 12 (`TxAuxDataGrammar`) |
| `block` | `ROUND_TRIP` (`BlockView.blockBytes`; no valid sample today) | 0/0 | 100/100 | 300/300 | 0 | all 400 samples agree (REJECT). The 221 `ArrayIndexOutOfBoundsException` entries cleared: `BlockView.decode` read an indefinite-length outer block array as an element count of -1; it now reads the era's record (Conway 5 items, then the break for an indefinite array), as upstream `decodeListLikeT` (T2-E). `SegwitBlock.decode` reads an indefinite outer array the same way |
| `certificate` | `ROUND_TRIP` (`ConwayEncoders.certificate`) | 35/35 | 65/65 | 300/300 | 0 | agrees on every sample; the size and range bounds of the typed fields (`ConwayCbor.readHash`, `readBoundedText`, `readWord16`) refuse a block that holds a field the Haskell type does not admit (T2-J) |
| `cost_models` | `ROUND_TRIP` (`CostModels.encodeCbor`) | 100/100 | 0/0 | 0/0 | 0 | not the wire entry point: a transaction carries cost_models only as key 18 of a `protocol_param_update`, which the grammar walk types (`PParamUpdateGrammar`, T2-I); `CostModels.decode` is the typed reader of `SnapshotLoader.java:271` and node-app `PreConwayPParamUpdate.java:187`. Through the wire (`{18: sample}` in a parameter change) all 100 are accepted and `StockShapes.COST_MODELS` re-encodes all 100 equal, so the baseline does not depend on the choice. No rejected sample exists |
| `credential` | `ROUND_TRIP` (`StockShapes.CREDENTIAL`) | 50/50 | 50/50 | 100/100 | 0 | the 50 unmutated generator credentials the reference rejects hold a chunked string, refused below decoder version 12 (`TxPartGrammar`, `CborReader.skipValueDefiniteStrings`) |
| `datum_option` | `ROUND_TRIP` (`ConwayEncoders.datumOption`) | 55/55 | 45/45 | 300/300 | 0 | the inline datum must be `#6.24` over bytes holding exactly one Plutus Data value (`TxPartGrammar`, T2-G) |
| `drep` | `ROUND_TRIP` (`ConwayEncoders.drep`) | 29/60 | 40/40 | 100/100 | 0 | the 31 refused valid samples are indefinite-length |
| `gov_action` | `ROUND_TRIP` (`StockShapes.GOV_ACTION`) | 365/365 | 255/255 | 1780/1800 | 0 | the `protocol_param_update` of a parameter change is typed by the grammar walk (T2-I). The 20 zap entries are `ACCEPTED`: each is a `hard_fork_initiation` whose version the dataset's ledger (`6176e413`, as bean's pin `a8202cd7f3`) refuses and the relays' release (`cardano-ledger-conway-1.22.1.0`, cardano-node 11.0.1) accepts, and bean accepts what either accepts (owner, 2026-10-13; `54cf61649`). 18 have a minor above `Word32` (15 a bignum, 3 a 64-bit head; 3 of them also major 13): at `6176e413` `pvMinor` is a `Word32` (`BaseTypes.hs:211, :243-244`), at 1.22.1.0 a `Natural` below decoder version 12 (`BaseTypes.hs:209, :240-247`). 2 have major 13 with a `Word32` minor: `6176e413` bounds the major at `succ (ProtVerHigh ConwayEra)` = 12 (`Internal/Definition/Era.hs:133`; `decodeProtVer`, `BaseTypes.hs:253-263`, `Procedures.hs:940, :956`), 1.22.1.0 reads plain `decCBOR` (`Procedures.hs:863`) bounded by `MaxVersion` 13. Checked against the Haskell decoders themselves: cardano-cli 10.15.1.0 (conway-1.21.0.0, the same ProtVer decoder as 1.22.1.0) decodes all 20; cardano-cli 11.2.2.0 (conway-1.23.0.0, the pin's rule) refuses all 20 (`expected word32` 18, `Version 13 exceeds the maximum expected version of Version 12` 2). Regression: `Regression_govaction_cbor_hard_fork_version_union_rule` |
| `header` | `ROUND_TRIP` (hashed: `rawHeader`) | 0/0 | 100/100 | 300/300 | 0 | reject-only; fixed by T2-D (cluster header-decoder-skips-fields): every header is read by `PraosHeaderCodec` at decoder version 9 (Conway) / 12 (Dijkstra), with the exact field sizes, `Word32` bounds and chunked-string gate of the Haskell decoder |
| `header_body` | `ROUND_TRIP` (`PraosHeaderCodec.Header.canonicalBody`; no valid sample today) | 0/0 | 100/100 | 300/300 | 0 | as `header` |
| `native_script` | `ROUND_TRIP` (hashed: `rawScript`) | 46/46 | 54/54 | 300/300 | 0 | agrees on every sample; the size and range bounds of the typed fields (`ConwayCbor.readHash`, `readBoundedText`, `readWord16`) refuse a block that holds a field the Haskell type does not admit (T2-J) |
| `plutus_data` | `ROUND_TRIP` (hashed, stored bytes) | 100/100 | - | 0/300 | 0 | production refuses all 300 (`TxPartGrammar` Plutus Data gate, T2-G); the mapping calls the typed witness-set decoder below that gate, so they stay acknowledged until the mapping edit of T2-G is approved |
| `proposal_procedure` | `ROUND_TRIP` (`StockShapes.PROPOSAL_PROCEDURE`) | 3/3 | 97/97 | 300/300 | 0 | agrees on every sample; the size and range bounds of the typed fields (`ConwayCbor.readHash`, `readBoundedText`, `readWord16`) refuse a block that holds a field the Haskell type does not admit (T2-J) |
| `protocol_param_update` | `ROUND_TRIP` (`StockShapes.PPARAMS_UPDATE`) | 14/14 | 86/86 | 300/300 | 0 | agrees on every sample: the update is typed as `DecCBOR (PParamsUpdate era)` types it, by the grammar walk on every wire and block path (`PParamUpdateGrammar`, T2-I) and again by `EnactedParamUpdate` at enactment |
| `redeemer` | `ROUND_TRIP` (`ConwayEncoders.redeemer`) | 47/47 | 53/53 | 300/300 | 0 | the redeemer's data must be one Plutus Data value (`TxPartGrammar`, T2-G) |
| `redeemers` | `ROUND_TRIP` (hashed: `ScriptIntegrity.witnessPieces`) | 2/2 | 98/98 | 300/300 | 0 | |
| `relay` | `ROUND_TRIP` (`StockShapes.RELAY`) | 47/47 | 53/53 | 300/300 | 0 | agrees on every sample; the size and range bounds of the typed fields (`ConwayCbor.readHash`, `readBoundedText`, `readWord16`) refuse a block that holds a field the Haskell type does not admit (T2-J) |
| `script` | `ROUND_TRIP` (`ConwayEncoders.referenceScript`) | 89/89 | 11/11 | 300/300 | 0 | agrees on every sample: the `script_ref` of an output is read by the `TxPartGrammar` reference-script gate at the era's decoder version (`TxAuxDataGrammar.scriptRefPayload`, T2-H): hash exactly 28 bytes, slot an unsigned integer, chunked strings from 12, native tag 6 and Plutus V4 from 12, no byte after the script |
| `transaction` | `ROUND_TRIP` (`ConwayTx.encodeTransaction`; no valid sample today) | 0/0 | 100/100 | 300/300 | 0 | |
| `transaction_body` | `ROUND_TRIP` (hashed: `rawBody`; no valid sample today) | 0/0 | 100/100 | 300/300 | 0 | |
| `transaction_input` | `ROUND_TRIP` (`ConwayEncoders.transactionInput`) | 50/50 | 50/50 | 200/200 | 0 | agrees on every sample; the size and range bounds of the typed fields (`ConwayCbor.readHash`, `readBoundedText`, `readWord16`) refuse a block that holds a field the Haskell type does not admit (T2-J) |
| `transaction_output` | `ROUND_TRIP` (`StockTxOut.encode`) | 26/26 | 74/74 | 300/300 | 0 | agrees on every sample; the size and range bounds of the typed fields (`ConwayCbor.readHash`, `readBoundedText`, `readWord16`) refuse a block that holds a field the Haskell type does not admit (T2-J) |
| `transaction_witness_set` | `ROUND_TRIP` (hashed: `rawWitnessSet`; no valid sample today) | 0/0 | 100/100 | 300/300 | 0 | |
| `value` | `ROUND_TRIP` (`MaryValueEncoder`) | 53/53 | 47/47 | 300/300 | 0 | agrees on every sample: a coin of 2^63 or more is a `Word64` and `MaryValueEncoder` writes it back unsigned (T2-C) |
| `voting_procedure` | `ROUND_TRIP` (`ConwayEncoders.votingProcedure`) | 7/7 | 93/93 | 300/300 | 0 | agrees on every sample; the size and range bounds of the typed fields (`ConwayCbor.readHash`, `readBoundedText`, `readWord16`) refuse a block that holds a field the Haskell type does not admit (T2-J) |

HANG: 0 on every rule. `ROUND_TRIP` through a `StockShapes` shape, `StockTxOut` or a `ConwayEncoders`
production encoder re-encodes the sample bytes itself after the wire decoder accepted them; an encoder refusal returns no bytes
(`REENCODE_UNNORMALISABLE` on a valid sample) and never turns an accepted mutation into a REJECT.
Several rules have more than one production decoder; one mapping per rule is the open decision
CBD0 recorded.

### Dijkstra (protocol 12.0), CBD-D baseline

All 31 rules are mapped (none `UNMAPPED`). Numbers are `agree/total` per directory, from `make
cbor-dataset-check`; every divergence is recorded in `acknowledged/dijkstra/<rule>.txt`
(`UNTRIAGED` except the verified `ACCEPTED` sets: `account_balance_intervals`, `block`,
`header`, `header_body`). `CRASH` and `HANG` are listed separately: 0 `CRASH`, 0 `HANG`.

| Rule | State | valid | zap-0 | zap-1 | zap-2 | zap-3 | Crash | Notes |
|---|---|---|---|---|---|---|---|---|
| `account_balance_interval` | `DECODE_ONLY` | 60/100 | - | 100/100 | 100/100 | 100/100 | 0 | `account_balance_interval must be a 2-element [lower, upper], got -1` (40): an indefinite-length array |
| `account_balance_intervals` | `DECODE_ONLY` | 0/100 | - | 100/100 | 100/100 | 100/100 | 0 | 6176 keys are `credential`; W36 wants `reward_account` (d93c6546) so all 100 valid are refused; W35 flips this rule and the one above; all 100 entries `ACCEPTED`, every sample failing with the verified credential-key refusal (`AccountBalanceIntervals.java:261`) |
| `auxiliary_data` | `ROUND_TRIP` | 100/100 | - | 100/100 | 100/100 | 100/100 | 0 | agrees on every sample |
| `block` | `DECODE_ONLY` | 0/0 | 98/100 | 100/100 | 100/100 | 100/100 | 0 | the 162 `CRASH` entries cleared (T2-E, outer block array read as the era's record): 96 now REJECT as the reference does. Of the 66 invalid samples that then reached the body decoder and were ACCEPTED (a leniency the crash hid), the typed header reader (T2-D) refuses most behind the header the Haskell decoder refuses and the Plutus Data gate clears three more (`invalid-zap-1/00003-376e5f0c165bac0c`, `invalid-zap-1/00069-c6c6fac6490e7cbe`, `invalid-zap-2/00026-f331b937296b0edc`); 11 remained while a transaction no decoder reads was contained (4 zap-0, 6 zap-2, 1 zap-3). The block decoder now refuses a Dijkstra block when neither the Conway nor the Dijkstra decoder reads one of its transactions, which clears 10 of them (first refusal: a fee of 2^63 or more 5, top-level key 24 under `W35` 4, a wrong major type 1); two remain (`invalid-zap-0/00003-f3244b7306dd0cb1` and `invalid-zap-0/00098-8f570fb8a22de3aa`), both `ACCEPTED` in `acknowledged/dijkstra/block.txt` as the TPraos-vs-Praos header wrapper discrepancy (`BHeader` per `app/LedgerRules.hs:189`, bean reading a Praos header as in the 10 `ACCEPTED` `header.txt` entries; offsets `[0]=0x9f`, `[1]=0x82`, `[2]=0x8c` verified in both). Reachability through BlockFetch of the old crash was never proven; a block the arity check refuses is reported as an undecodable block by `FetchedBlockVerifier` |
| `block_body` | `DECODE_ONLY` | 42/100 | - | 100/100 | 99/100 | 100/100 | 0 | 58 valid refused: 28 for the outer array arity (`must be a definite 3- or 4-element array`, less the 19 indefinite-outer-array samples CON3-1 accepts at d62faadff), the other 30 because no bean decoder reads one of their transactions, which refuses the block as the Haskell decoder fails the body (`Dijkstra/BlockBody/Internal.hs:198-201`). They are refusals the transaction rules already carry, not new ones: a fee, an `invalid_before` or a treasury donation of 2^63 or more, `account_balance_intervals` keyed by `credential`, top-level key 24 or 27 under `W35`, which the block path's judge runs under here (each remaining entry of `acknowledged/dijkstra/block_body.txt` names its refusal). 20 more agree than before: 19 on the 4-element indefinite outer array, and `00086-e76304d8414aac42` on a W42 witness novelty on the block path. `00013-37edf8d89c3378ea` carries one the Conway decoder refuses (`unknown redeemer tag 6`) and the Dijkstra decoder reads, so the block is kept with that transaction typed by the single W42 witness decoder. 65 of the 66 zap samples accepted behind a contained transaction are now refused; one remains (`invalid-zap-2/00034-98709672e96b1bf9`, kept for the same guard-arm witness set; what the Haskell decoder refuses in it is not triaged) |
| `certificate` | `ROUND_TRIP` (`ConwayEncoders.certificate`) | 100/100 | - | 100/100 | 100/100 | 100/100 | 0 | agrees on every sample; the size and range bounds of the typed fields (`ConwayCbor.readHash`, `readBoundedText`, `readWord16`) refuse a block that holds a field the Haskell type does not admit (T2-J) |
| `certificates` | `ROUND_TRIP` (`ConwayEncoders.certificates`) | 100/100 | - | 100/100 | 100/100 | 100/100 | 0 | agrees on every sample; the size and range bounds of the typed fields (`ConwayCbor.readHash`, `readBoundedText`, `readWord16`) refuse a block that holds a field the Haskell type does not admit (T2-J) |
| `cost_models` | `ROUND_TRIP` | 100/100 | - | 100/100 | 100/100 | 100/100 | 0 | embedded as key 18 of a parameter-change update, verdict the wire path, which types the update (`PParamUpdateGrammar`, T2-I) and so the cost-model map; re-encoding `StockShapes.COST_MODELS`. `CostModels.decode` alone: valid 100/100, zap 300/300 (finding below) |
| `credential` | `ROUND_TRIP` | 55/100 | - | 100/100 | - | - | 0 | `credential must be a 2-element [type, hash] ... got -1` (45): an indefinite-length array; re-encoding `StockShapes.CREDENTIAL` agrees on all 55 accepted |
| `datum_option` | `ROUND_TRIP` (`ConwayEncoders.datumOption`) | 100/100 | - | 100/100 | 100/100 | 100/100 | 0 | the inline datum must be `#6.24` over bytes holding exactly one Plutus Data value (`TxPartGrammar`, T2-G) |
| `drep` | `ROUND_TRIP` (`ConwayEncoders.drep`) | 48/100 | - | 100/100 | - | - | 0 | `trailing bytes after transaction_body` (52) |
| `gov_action` | `ROUND_TRIP` | 100/100 | - | 100/100 | 100/100 | 100/100 | 0 | agrees on every sample; the update of a parameter change is typed by the grammar walk (T2-I) |
| `header` | `ROUND_TRIP` | 0/0 | 90/100 | 100/100 | 100/100 | 100/100 | 0 | reject-only; 10 `ACCEPTED` entries remain: the dataset decodes the rule with the TPraos `BHeader` (`app/LedgerRules.hs:190-191`), and the header type the Leios testnet node runs (consensus `7db3f7c0`, `Protocol/Praos/Header.hs:249-298`) accepts them. The reference header type is that one: 153 zap-0 samples (90 `header`, 63 `header_body`) that the ledger's own `Leios.Header` would accept are refused, as the node refuses them |
| `header_body` | `DECODE_ONLY` | 0/0 | 63/100 | 100/100 | 100/100 | 100/100 | 0 | as `header`; 37 `ACCEPTED` entries remain |
| `native_script` | `DECODE_ONLY` | 100/100 | - | 100/100 | 100/100 | 100/100 | 0 | agrees on every sample; the size and range bounds of the typed fields (`ConwayCbor.readHash`, `readBoundedText`, `readWord16`) refuse a block that holds a field the Haskell type does not admit (T2-J) |
| `plutus_data` | `ROUND_TRIP` | 100/100 | - | 100/100 | 100/100 | 100/100 | 0 | agrees on every sample: the mapping goes through the envelope, so the Plutus Data gate of `TxPartGrammar` runs (T2-G) |
| `proposal_procedure` | `ROUND_TRIP` | 100/100 | - | 100/100 | 100/100 | 100/100 | 0 | agrees on every sample; the update of a parameter change is typed by the grammar walk (T2-I) |
| `proposal_procedures` | `DECODE_ONLY` | 100/100 | - | 100/100 | 100/100 | 100/100 | 0 | agrees on every sample; the update of a parameter change is typed by the grammar walk (T2-I) |
| `protocol_param_update` | `ROUND_TRIP` | 100/100 | - | 100/100 | 100/100 | 100/100 | 0 | verdict the wire path (`DijkstraTx.decodeTransaction`, `TxEnvelope.read` at decoder version 12), which types the update (`PParamUpdateGrammar`, T2-I: Dijkstra keys 0-11 and 16-48, `Word64` ratio terms); re-encoding `StockShapes.PPARAMS_UPDATE`. `EnactedParamUpdate` reads the same typed reader |
| `redeemers` | `DECODE_ONLY` | 100/100 | - | 100/100 | 100/100 | 100/100 | 0 | agrees on every sample: the 13 zap samples the fallback accepted are refused by the single W42 witness decoder (duplicate pointers keep last-wins, `ExUnits` stay `Int64`); not `ROUND_TRIP` because `ScriptIntegrity.witnessPieces` (`ScriptIntegrity.java:216`), which cuts the container bytes from the raw witness set, is package-private to `ledger-conway` |
| `relay` | `ROUND_TRIP` | 100/100 | - | 100/100 | 100/100 | 100/100 | 0 | agrees on every sample; the size and range bounds of the typed fields (`ConwayCbor.readHash`, `readBoundedText`, `readWord16`) refuse a block that holds a field the Haskell type does not admit (T2-J) |
| `script` | `ROUND_TRIP` (`ConwayEncoders.referenceScript`; the guard script is typed by `NativeScript.decodeChecked` at version 12) | 100/100 | - | 100/100 | 100/100 | 100/100 | 0 | agrees on every sample: the `TxPartGrammar` reference-script gate (T2-H); `ConwayOutputCodec.decodeReferenceScript` throws on a script it cannot read (the stored-output read counts and logs), and carries the hash alone for the guard script and Plutus V4 |
| `sub_transaction_body` | `DECODE_ONLY` | 0/100 | - | 100/100 | 100/100 | 100/100 | 0 | every valid refused, at the sub-body's input set (45), map key read (43), 2^63 validity-start slot (2), others |
| `transaction` | `ROUND_TRIP` | 0/100 | - | 100/100 | 100/100 | 100/100 | 0 | every valid refused: at the input set decode (40), a map-key read (41+8), certificates (5), 2^63 fee (2), others |
| `transaction_body` | `ROUND_TRIP` | 0/100 | - | 100/100 | 100/100 | 100/100 | 0 | as `transaction` |
| `transaction_input` | `ROUND_TRIP` (`ConwayEncoders.transactionInput`) | 100/100 | - | 100/100 | 100/100 | - | 0 | agrees on every sample; the size and range bounds of the typed fields (`ConwayCbor.readHash`, `readBoundedText`, `readWord16`) refuse a block that holds a field the Haskell type does not admit (T2-J) |
| `transaction_output` | `ROUND_TRIP` | 100/100 | - | 100/100 | 100/100 | 100/100 | 0 | agrees on every sample; the size and range bounds of the typed fields (`ConwayCbor.readHash`, `readBoundedText`, `readWord16`) refuse a block that holds a field the Haskell type does not admit (T2-J) |
| `transaction_witness_set` | `ROUND_TRIP` | 100/100 | - | 100/100 | 100/100 | 100/100 | 0 | agrees on every sample: the 46 zap samples the fallback accepted are refused by the single W42 witness decoder, which types the guard arm, the guarding redeemer tag 6 and key-8 scripts |
| `value` | `ROUND_TRIP` | 100/100 | - | 100/100 | 100/100 | 100/100 | 0 | agrees on every sample: a coin of 2^63 or more is a `Word64` and `MaryValueEncoder` writes it back unsigned (T2-C) |
| `voting_procedure` | `ROUND_TRIP` (`ConwayEncoders.votingProcedure`) | 100/100 | - | 100/100 | 100/100 | 100/100 | 0 | agrees on every sample; the size and range bounds of the typed fields (`ConwayCbor.readHash`, `readBoundedText`, `readWord16`) refuse a block that holds a field the Haskell type does not admit (T2-J) |
| `voting_procedures` | `DECODE_ONLY` | 100/100 | - | 100/100 | 100/100 | 100/100 | 0 | agrees on every sample; the size and range bounds of the typed fields (`ConwayCbor.readHash`, `readBoundedText`, `readWord16`) refuse a block that holds a field the Haskell type does not admit (T2-J) |

Totals: 11,900 samples, ACCEPT 2,397, REJECT 9,503, CRASH 0, HANG 0, divergences 503 in 8
acknowledged files (a rule with no divergence has no file). 453 of
the 2,800 valid samples are refused (30 of them `block_body` samples whose transaction was contained before the block decoder refused a block for it; T2-C: the 46 `value` re-encodings and two samples whose only remaining refusal was a key-21 `current_treasury_value` of 2^63 or more now agree). Most refusals are a `CborException`
from a definite-length read (`expected major type 4 but found major type 7` is a break byte where
an array item was expected); the dataset's generator emits indefinite-length containers (`9f .. ff`,
`bf .. ff`) widely, and a throwaway probe (not kept) with a hand-built indefinite `transaction_input` record in an
otherwise minimal body reproduced one of these sites. Not every one of the 1,423 was root-caused to that
single reason: the failure site of each rule is in the Notes column, the sample ids in the
acknowledged files.

#### How each Dijkstra rule is reached

* **Transaction path** (the rules inside a transaction): the sample is embedded in the smallest
  transaction `[ {0: [], 1: [], 2: 0}, {}, nil ]` with the sample in the one slot it belongs to and
  run through `DijkstraTx.decodeTransaction` (`TxEnvelope.read` at decoder version 12, the
  level-aware Dijkstra body decoder, the reused Conway body and witness decoders, the Dijkstra
  novelties), then the lazily typed views of body keys 14, 23, 24, 25 and 26 are forced, as the
  validator reads them (key 27, `startingAccountBalanceIntervalsDecoded`, is not forced: nothing in
  `src/main` calls that method, only its definition at `DijkstraTransaction.java:184`). Governance
  rules also run `Governance.fromTxBody`; `protocol_param_update` takes its verdict from the wire
  path alone, where the grammar walk types it. The mapping file cites file:line for every entry point.
* **Block path**: `block_body` is `ConwayBlockBody.decodeNonSegregated` at protocol major 12 and
  `block` is `BlockView.decode` + `ConwayShapedBody.of`, both under the era judge the node arms,
  passed explicitly (`DijkstraTxLevels.INSTANCE`; a process that arms none refuses every
  `sub_transactions` hierarchy, which the node keeps). That path decodes a transaction with the
  Conway body and witness decoders first. When they refuse it, the Dijkstra decoder judges it
  (`ConwayBlockBody.pairAtMajor`, `DijkstraTxLevels.requireEraDecodes`: the body at the top level,
  every field kept raw, every sub-transaction, the witness set). A transaction it reads is kept as
  raw parts (`decoded() == false`) and the body decodes, so the mapping reports ACCEPT; a
  transaction neither decoder reads refuses the block, as the Haskell decoder fails the whole body
  (`decodeSeq decodeDijkstraTopTxInBlock`, `Dijkstra/BlockBody/Internal.hs:198-201` at the pin).
  Until that refusal the body decoder **contained** such a transaction and the node adopted the
  block, so the mapping reported ACCEPT for it. What moved when containment ended:
  * 75 zap samples (65 `block_body`, 10 `block`) the Haskell decoder rejects and the node accepted
    are now refused and left the ratchet. This is agreement of the verdict only. 69 of them are
    refused first by a refusal that also refuses valid samples (a fee, an `invalid_before` or a
    treasury donation of 2^63 or more: 35; top-level key 24 or 27 under `W35`: 34), which does not
    show that bean reaches the mutated byte; the other 6 are a wrong major type (5) and an asset
    amount of 0 (1).
  * 31 valid `block_body` samples that read as agreement are now `ACCEPT`/`REJECT` divergences in
    the ratchet. Bean never decoded their transaction (`reports/CBD-D-contained-valid-block-body.txt`
    named them); the refusals are the ones the `transaction`, `transaction_body` and
    `account_balance_intervals` rows carry. They are bean refusing what the Haskell decoder reads,
    so on a chain that carried such a transaction bean would stop following at that block.
  * One valid sample (`00013-37edf8d89c3378ea`) and one zap sample
    (`invalid-zap-2/00034-98709672e96b1bf9`) hold a transaction only the Dijkstra decoder reads (a
    guard-arm native script in the witness set) and stay ACCEPT. Since the single W42 witness
    decoder, such a transaction is kept typed, not as raw parts; the block path types witness
    sets at the W42 era generation (`DijkstraTxLevels.requireEraDecodes`).

  Earlier rounds counted a contained transaction as REJECT (21/100 valid, 4,153 divergences in
  total), then as ACCEPT (53/100 valid).
* `ROUND_TRIP` is used where a production encoder or a stored verbatim part exists: `transaction`
  (`TxEnvelope.dijkstra`), the hashed `transaction_body`, `transaction_witness_set`,
  `auxiliary_data`, `plutus_data`, `header` (bytes bean keeps), `value` (`MaryValueEncoder`), and,
  after the wire verdict, the production encoders of `ledger-conway`: `ConwayEncoders` for
  `certificate`, `certificates`, `datum_option`, `drep`, `script`, `transaction_input` and
  `voting_procedure` (NDC-13: written from the typed objects, never a hash input), and the
  stock-node encoders `credential` (`StockShapes.CREDENTIAL`), `gov_action`, `proposal_procedure`,
  `protocol_param_update`, `cost_models`, `relay` (`StockCbor.reencode`) and `transaction_output`
  (`StockTxOut.encode`). A
  sample the wire accepts but the stock encoder refuses is a re-encoding divergence, never a REJECT.
  Every other rule is `DECODE_ONLY` with its reason in the mapping.
* The decoder version is fixed by production at 12 (`TxEnvelope.DIJKSTRA_DECODER_VERSION`,
  `LeiosSpecPin.ERA_PROTOCOL_MAJOR`) for 28 rules; `rules(ctx)` fails when the report's major is not
  12 instead of silently measuring at 12.
* **`cost_models` and `protocol_param_update` take their verdict from the wire path.** A transaction
  carries cost models only as key 18 of a parameter-change update, and the grammar walk types the
  update as `DecCBOR (PParamsUpdate era)` does (`PParamUpdateGrammar`, T2-I), so the wire verdict is
  the typed one. `Governance` keeps the update as bytes and `EnactedParamUpdate` reads it with the same
  reader at enactment.
* **Context**: every Dijkstra decode runs under the Leios prototype generation `W36`, passed
  explicitly (`DijkstraCborDatasetMappings.PROTOTYPE`). `W36` is the generation of bean's Leios pin
  (`d93c6546` keeps its shapes) and the only one that admits the top-level body keys 24 and 27 the
  dataset's bodies carry. The armed default `W35` differs only for `account_balance_interval(s)`
  (measured: 0/100 and 1/100 valid agree, versus 60/100 and 0/100 under `W36`); the other 29 rules
  are identical under both (`logs/cbdd-sensitivity-w35.log`).
  One decode is not passed its generation: the era judge of the block path
  (`DijkstraTxLevels.INSTANCE`) decodes under the process's armed generation, which is the default
  `W35` in this harness. Measured with `W36` armed as well, every verdict of `block` and
  `block_body` is the same (the same 80 divergences). What differs is the first refusal of the
  samples refused under `W35` for top-level key 24 or 27: the 18 valid ones are refused under `W36`
  by a fee or an `invalid_before` of 2^63 or more or by the `credential` key of
  `account_balance_intervals`; the 34 zap ones are refused under `W36` too, first by a fee, an
  `invalid_before` or a treasury donation of 2^63 or more (27), a wrong major type (3), a set tag
  other than 258, a 1-byte anchor data hash, a 1-byte credential hash and a mint amount of 0 (one
  each). Both generations, every sample of the two rules, each refused transaction with the Conway
  and the Dijkstra refusal: `logs/b090-containment-r2-probe.tsv`.

#### Separate findings: readers that are not a transaction or block verdict

These readers are NOT the verdict of any rule above; their results are listed so the next
workstream can triage them.

* **`EnactedParamUpdate.decode`** reads the reward-formula fields of a parameter-change update at
  enactment, inside `catch (RuntimeException)` that logs and skips (`ledger-conway`
  `LedgerState.java:2453-2462`). It was not a verdict and refused 85 valid samples (an indefinite
  tag-30 list) and crashed on a zero denominator; since T2-I it reads the update with the typed reader
  of the transaction gate (`PParamUpdateGrammar`), so it agrees with the gate on all 400 samples. It
  reads at the widest rules (`Rules.STORED`: Dijkstra key set, integer ratio terms), because the era of
  a stored proposal is not kept.
* **`CostModels.decode`** (`CostModels.java:82`), reached by `SnapshotLoader.java:271` and
  `PreConwayPParamUpdate.java:187` and by no transaction: valid 100/100 accepted, zap 300/300
  rejected.

#### Dataset ledger `6176e413` versus bean's Leios pin `d93c6546`

`eras/dijkstra/impl/cddl/data/dijkstra.cddl` at the two revisions (diff):

| Rule | `6176e413` | `d93c6546` | Effect on the baseline |
|---|---|---|---|
| `account_balance_intervals` (:831 / :840) | `{+ credential => account_balance_interval}` | `{+ reward_account => ...}` | all 100 valid refused under `W36`; recorded UNTRIAGED |
| `starting_account_balance_intervals` (:909 / :918) | keyed by `credential` | keyed by `reward_account` | no rule of its own; reached through body key 27 |
| `block_body` (:104 / :109) | `[invalid_transactions/nil, [* transaction], leios, peras]` | `[[* block_transaction], leios, peras]` | bean reads both by arity (4 = `W35`, 3 = `W36`); the dataset is the 4-element form |
| `transaction` (:5) vs `block_transaction` (:8) / `mempool_transaction` (:21) | `transaction = [body, ws, aux]`, `transaction_mempool` also admits `is_valid = true` | `block_transaction` adds a trailing `bool`; `mempool_transaction = [body, ws, aux]` | the dataset rule `transaction` has no namesake at `d93c6546`; mapped to the wire entry `DijkstraTx.decodeTransaction` |
| `protocol_param_update` | keys 0-39 | adds Leios keys 40-48 | the dataset cannot exercise keys 40-48; the typed reader (T2-I) takes the key set of the Leios pin |

Everything else in the CDDL is identical at the two revisions (`diff` of the two files is those five
hunks plus the move of `nonempty_set`). Neither revision is bean's mainnet pin `a8202cd7f3`.
