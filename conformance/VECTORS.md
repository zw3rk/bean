# Test vector format

A vector turns one catalogue finding into something a test runner can execute.
One file per finding: `vectors/<domain>/<FINDING-ID>.json`.

The catalogue (`catalogue/*.md`) is the authoritative prose record and carries the
evidence. A vector repeats only what a runner needs, and points back by `id`.

## Schema

```jsonc
{
  "id": "CBOR-13",                  // must match a finding in MANIFEST.json
  "title": "…",                     // short, copied from the catalogue heading
  "domain": "cbor",                 // must match the directory name
  "severity": "CONSENSUS-CRITICAL",
  "kind": "hash",                   // see "Kinds" below — selects the runner
  "appliesTo": {
    "eras": ["shelley", "allegra", "mary"],
    "protocolVersions": [2, 3, 4]   // major versions; omit if not version-gated
  },
  "groundTruth": {
    "method": "computed-locally",   // see "Ground truth" below
    "command": "…",                 // exact command that reproduces the expected values
    "verifiedAt": "2026-09-03"
  },
  "cases": [
    {
      "name": "empty-block-body",
      "given": { … },               // kind-specific input
      "expect": { … },              // kind-specific expected result
      "discriminates": "…"          // which wrong implementation this case catches
    }
  ],
  "status": "VERIFIED"
}
```

## Kinds

| kind | `given` | `expect` | what the runner does |
|---|---|---|---|
| `hash` | preimage parts as hex | `hash` hex | build the preimage, hash, compare |
| `encode` | a model value | `cbor` hex | encode, compare bytes exactly |
| `decode` | `cbor` hex | model value, or `error` | decode, compare or assert the failure |
| `roundtrip` | `cbor` hex | `cbor` hex (usually identical) | decode then re-encode, compare |
| `arithmetic` | named numeric inputs | named numeric outputs | evaluate the formula, compare exactly |
| `predicate` | rule inputs (tx, utxo, params) | `accept` or a named failure | run the rule, compare the verdict |
| `transition` | pre-state + input | post-state fields | apply the transition, compare the named fields |
| `select` | two candidate views | the winner | run chain selection, compare |
| `wire` | a byte sequence, or a message sequence | decoded message, or the reaction | run the codec / state machine |

`expect.error` names the Haskell constructor (e.g. `PPViewHashesDontMatch`) so a
Java implementation can assert it maps to the same condition, even if the type
name differs.

## Ground truth

`groundTruth.method` records how the expected values were obtained, in
descending order of trust:

- `haskell-golden` — copied from a golden file already committed in the Haskell
  repos. `source` names the path. Highest trust: this is what the node itself is
  tested against.
- `haskell-run` — produced by running the Haskell code. `command` is the exact
  invocation. Needs a Haskell toolchain (see below).
- `computed-locally` — derived from a primitive that is unambiguous and
  independently implementable (a Blake2b digest of a stated byte string, a
  fixed-point formula evaluated exactly). `command` is a runnable script.
- `derived-from-source` — read off the source by hand. `command` is empty and
  the vector carries `"status": "GROUND_TRUTH_PENDING"`: it states the intended
  expectation but has not been confirmed against a running implementation.
  **These must not be treated as authoritative until re-derived.**

Neither `ghc` nor `cabal` is on `PATH` in this checkout; `nix` is. For
`haskell-run` ground truth, use the development shell of the repo that owns the
code, e.g.

```sh
cd ../cardano-ledger && nix develop -c cabal repl cardano-ledger-shelley
```

## Status

| status | meaning |
|---|---|
| `SPEC_ONLY` | catalogued, no vector file yet |
| `GROUND_TRUTH_PENDING` | vector written, expected values not yet confirmed against Haskell |
| `VERIFIED` | expected values confirmed by golden file or by running the Haskell |
| `IMPLEMENTED` | a Bean test executes this vector |

**The bar for `VERIFIED` is every `expect` in the file, not most of them.** A
vector qualifies only when every value a runner would compare is either a byte
string, digest or constant reproduced locally, or copied from a committed
golden. The moment one case's `expect` is a ledger-rule verdict — accept or
reject, decode fails, a state transition — the whole vector is
`GROUND_TRUTH_PENDING`, however well confirmed its other cases are. Its
`statusNote` should then name in its first sentence which values *are*
confirmed, so the pending marker does not hide the work already done.

This is stricter than it first looks, and deliberately so. A vector that is
nine-tenths verified and labelled `VERIFIED` teaches a reader to trust the tenth
part, which is exactly the part nobody checked.

`conformance/tools/build_manifest.py` reads the status back out of each vector
file, so `MANIFEST.json` always reflects what is actually on disk.

## Consuming these from Bean

A vector is data, not a test. The intended shape is one small runner per `kind`,
each loading every file in `vectors/**` that declares that kind and asserting
over its `cases` — so adding a vector adds coverage without adding code.

What a runner owes the vector:

- **Assert the named failure, not just that something failed.** `expect.error`
  carries the Haskell constructor. Map it once, in one place, to whatever Bean
  raises, and assert through that mapping. A test that only checks "rejected"
  passes for a transaction rejected at the wrong altitude, which is exactly the
  divergence several findings are about.
- **Treat `expect` fields as exhaustive where they are present.** If a vector
  states `preimageLength`, check it; a hash that matches for the wrong reason is
  worth knowing about.
- **Honour `appliesTo`.** A case gated on a protocol version must run at that
  version. Several rules change inside Conway, across majors 9, 10 and 11, so
  "the Conway path" is not one path.
- **Skip loudly, never silently.** A vector whose `status` is
  `GROUND_TRUTH_PENDING` should run but report as pending, not vanish. The
  number of pending vectors is a measure of how much of the catalogue is still
  unconfirmed, and it should be visible in the build.
- **Fail on an unknown `kind` or an unparseable file.** Silence there means a
  vector was added and nothing ran it.

`discriminates` is not machine-readable and is not meant to be. It is there so
that when a case fails, whoever reads the failure learns what they got wrong
rather than only that they got something wrong.
