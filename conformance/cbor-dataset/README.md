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
with that reason (Dijkstra `credential`).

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
fixing bean or classifying a divergence as accepted, is the next workstream).

Wire rules run through `ConwayTx.decodeTransaction(tx, 11)` (the TxSubmission2/mempool decoder:
`TxEnvelope.read`, the framing gate at decoder version 9, then `decodeBody`/`decodeWitnessSet`) with
the sample embedded in the smallest standalone transaction that reaches its decoder. `block` and
`header` use `BlockView.decode` and `BlockHeader.decodeConway`. Each mapping cites file:line in
`ConwayCborDatasetMappings`; a sample with a byte after the item is rejected by the mapping.
Zap columns are agreements out of the samples present (a rule can lack a severity).

| Rule | State | valid | zap-0 | zap-1..3 | CRASH | Notes |
|---|---|---|---|---|---|---|
| `auxiliary_data` | `ROUND_TRIP` (hashed: stored `rawAuxiliaryData`) | 47/49 | 51/51 | 300/300 | 0 | the 2 refused valid samples use the ordinary indefinite `[metadata, scripts]` record, refused below decoder version 12 (`TxAuxDataGrammar`) |
| `block` | `DECODE_ONLY` (no valid sample) | 0/0 | 39/100 | 140/300 | 221 | 221 `ArrayIndexOutOfBoundsException`. Trigger: all 221 start with `0x9f`, an indefinite-length block array; `BlockView.decode` reads `elements = -1`, its segment loop (`for (i = 1; i < elements; ...)`) adds nothing, and `ConwayBlockBody.decode` indexes the empty segment list. 47 carry `StrictBlockVectorCheck.java:109` <- `ConwayBlockBody.java:341`; 174 have no stack trace in the report (JVM fast-throw) |
| `certificate` | `DECODE_ONLY` (no encoder) | 15/35 | 38/65 | 293/300 | 0 | the 20 refused valid samples are indefinite-length certificates: the break is never consumed (`trailing bytes after transaction_body`) |
| `cost_models` | `ROUND_TRIP` (`CostModels.encodeCbor`) | 100/100 | 0/0 | 0/0 | 0 | not the wire entry point: a transaction keeps cost_models raw inside `protocol_param_update`; `CostModels.decode` is the typed reader of `SnapshotLoader.java:271` and node-app `PreConwayPParamUpdate.java:187`. Through the wire (`{18: sample}` in a parameter change) all 100 are accepted and `StockShapes.COST_MODELS` re-encodes all 100 equal, so the baseline does not depend on the choice. No rejected sample exists |
| `credential` | `ROUND_TRIP` (`StockShapes.CREDENTIAL`) | 50/50 | 0/50 | 100/100 | 0 | bean accepts every generator credential the reference rejects |
| `datum_option` | `DECODE_ONLY` (only encoder is inside `StockTxOut.encode`, exercised by `transaction_output`) | 30/55 | 25/45 | 199/300 | 0 | the 25 refused valid samples are indefinite-length (`must be a 2-element array, got -1`) |
| `drep` | `DECODE_ONLY` (encoder is node-app `StakingQueryCodec.writeDRep`, unreachable from ledger-conway tests) | 29/60 | 21/40 | 100/100 | 0 | the 31 refused valid samples are indefinite-length |
| `gov_action` | `ROUND_TRIP` (`StockShapes.GOV_ACTION`) | 10/33 | 56/67 | 293/300 | 0 | the 23 refused valid samples are indefinite-length |
| `header` | `ROUND_TRIP` (hashed: `rawHeader`) | 0/0 | 0/100 | 139/300 | 0 | bean accepts all 100 generator headers the reference rejects |
| `header_body` | `DECODE_ONLY` (no valid sample) | 0/0 | 0/100 | 143/300 | 0 | as `header`. `BlockHeader.decodeConway` skips vrf_vkey, the VRF proof, hot_vkey, kes_period and sigma; consensus `PraosHeader.decode` reads them but is unreachable from ledger-conway tests: triage must check `PraosHeader.decode` before treating these 518 divergences (`header`, `header_body`) as fork risks |
| `native_script` | `ROUND_TRIP` (hashed: `rawScript`) | 41/46 | 23/54 | 166/300 | 0 | the 5 refused valid samples are indefinite-length |
| `plutus_data` | `ROUND_TRIP` (hashed, stored bytes) | 100/100 | - | 0/300 | 0 | CBD0 |
| `proposal_procedure` | `ROUND_TRIP` (`StockShapes.PROPOSAL_PROCEDURE`) | 0/3 | 91/97 | 294/300 | 0 | the 3 valid samples hold an indefinite-length `gov_action` |
| `protocol_param_update` | `ROUND_TRIP` (`StockShapes.PPARAMS_UPDATE`) | 14/14 | 86/86 | 254/300 | 0 | the update is kept raw; its typed read is `EnactedParamUpdate` at enactment, which cannot refuse a block |
| `redeemer` | `DECODE_ONLY` (no encoder) | 47/47 | 53/53 | 219/300 | 0 | |
| `redeemers` | `ROUND_TRIP` (hashed: `ScriptIntegrity.witnessPieces`) | 2/2 | 97/98 | 292/300 | 0 | |
| `relay` | `ROUND_TRIP` (`StockShapes.RELAY`) | 26/47 | 23/53 | 243/300 | 0 | the 21 refused valid samples are indefinite-length |
| `script` | `DECODE_ONLY` (only encoder is inside `StockTxOut.encode`, exercised by `transaction_output`) | 89/89 | 0/11 | 0/300 | 0 | `decodeReferenceScript` accepts anything (`RefScript.NONE` on a malformed script) |
| `transaction` | `DECODE_ONLY` (no valid sample) | 0/0 | 100/100 | 300/300 | 0 | |
| `transaction_body` | `ROUND_TRIP` (hashed: `rawBody`; no valid sample today) | 0/0 | 100/100 | 300/300 | 0 | |
| `transaction_input` | `DECODE_ONLY` (no encoder) | 31/50 | 28/50 | 195/200 | 0 | the 19 refused valid samples are indefinite-length |
| `transaction_output` | `ROUND_TRIP` (`StockTxOut.encode`) | 19/26 | 43/74 | 278/300 | 0 | the 7 refused valid samples hold an indefinite-length `datum_option` |
| `transaction_witness_set` | `ROUND_TRIP` (hashed: `rawWitnessSet`; no valid sample today) | 0/0 | 100/100 | 299/300 | 0 | |
| `value` | `ROUND_TRIP` (`MaryValueEncoder`) | 31/53 | 23/47 | 300/300 | 0 | CBD0: a coin of 2^63 or more re-encodes wrong (signed `long`) |
| `voting_procedure` | `DECODE_ONLY` (no encoder) | 7/7 | 86/93 | 284/300 | 0 | |

HANG: 0 on every rule. `ROUND_TRIP` through a `StockShapes` shape or `StockTxOut` re-encodes the
sample bytes itself after the wire decoder accepted them; an encoder refusal returns no bytes
(`REENCODE_UNNORMALISABLE` on a valid sample) and never turns an accepted mutation into a REJECT.
Several rules have more than one production decoder; one mapping per rule is the open decision
CBD0 recorded.

### Dijkstra (protocol 12.0)

| Rule | State | valid | zap-1 | Notes |
|---|---|---|---|---|
| `credential` | `DECODE_ONLY` (no reachable encoder) | 55/100 | 100/100 | bean refuses the indefinite-length `[type, hash]` array that the Haskell decoder accepts |
