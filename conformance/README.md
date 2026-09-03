# Conformance with the Haskell node

Bean must behave identically to the Haskell `cardano-node` — not similarly.
A single disagreement about a hash preimage, a rounding direction, or the epoch
at which a proposal expires is a chain fork.

This directory catalogues the places where the Haskell implementation does
something a from-scratch implementation would not naturally do, and turns each
one into a test vector.

## Layout

| Path | What it is |
|---|---|
| `CATALOGUE.md` | Generated index: every finding, by severity and domain. Start here. |
| `catalogue/*.md` | The findings themselves, one file per domain. Authoritative prose. |
| `vectors/<domain>/<ID>.json` | Executable test vectors, one file per finding. |
| `MANIFEST.json` | Generated machine-readable index tying findings to vectors. |
| `VECTORS.md` | The vector file format and what each status means. |
| `generators/` | Scripts that regenerate ground truth from the Haskell sources. |
| `tools/` | The generator and the checking scripts. |

## What counts as a finding

Not "the ledger charges a fee" — that is in the specification and anyone
implementing from the specification gets it right. A finding is a place where
the code and the obvious reading come apart:

- **Bug compatibility.** Behaviour kept because the chain already depends on it.
  The PlutusV1 language view is CBOR-encoded twice; the pre-protocol-version-3
  reward aggregation drops all but one reward per credential. Both are wrong on
  purpose and must stay wrong.
- **Version-gated behaviour.** A rule that changes at a protocol major, often
  mid-era. Conway spans majors 9, 10 and 11 and several checks differ across them.
- **Hash preimages.** Anywhere bytes are concatenated, ordered, or re-used
  as-received rather than re-encoded.
- **Ordering that becomes an index.** Redeemer pointers, certificate application
  order, the sort that decides which witness matches which script.
- **Arithmetic.** Rounding direction, integer division, fixed point where a
  reimplementation would reach for a `double`.
- **Failure predicates.** The exact boundary, and which rule reports it — a
  transaction that fails for the *right reason at the wrong altitude* still
  diverges when a client depends on the reason.

Severity is about consequence, not effort:

| Severity | Consequence |
|---|---|
| `CONSENSUS-CRITICAL` | Chain fork, or a valid block rejected. |
| `VALIDITY` | A transaction or block wrongly accepted or rejected. |
| `INTEROP` | Peers, clients or operator tooling break; the chain holds. |
| `COSMETIC` | Observable but harmless. |

## Provenance

Every finding cites `file:line` in one of the sibling checkouts, read at these
revisions:

| Repo | Revision |
|---|---|
| `cardano-ledger` | `a8202cd7f3` |
| `ouroboros-consensus` | `0ce94ef21` |
| `cardano-node` | `a38eac60b` (11.1.0-34) |
| `ouroboros-network` | `4b3ab76`, read from the nix store |

Protocol-version gates used to live in `Cardano.Ledger.HardForks`. That module
is gone; the predicates now live in each era's `Era.hs`. Anything citing
`HardForks.hs` is either historical or stale — treat it as suspect.

## Ground truth

Expected values are only worth what their provenance is worth. `VECTORS.md`
defines the four levels; in short:

1. Copy from a Haskell golden file where one exists. `tools/check_golden.py`
   lists which of the catalogue's claimed golden paths actually resolve on disk,
   ranked by how many findings cite them.
2. Otherwise run the Haskell. Neither `ghc` nor `cabal` is on `PATH` here, but
   `nix` is: `cd ../cardano-ledger && nix develop -c cabal repl <package>`.
3. Otherwise compute the value from an unambiguous primitive — `tools/blake2b.py`
   reproduces any vector whose preimage is a stated byte string.
4. A value read off the source by hand is marked `GROUND_TRUTH_PENDING` and is
   **not** authoritative until re-derived by one of the above.

## Working on this

```sh
python3 conformance/tools/build_manifest.py          # regenerate CATALOGUE.md + MANIFEST.json
python3 conformance/tools/build_manifest.py --check  # fail if they are stale
python3 conformance/tools/check_golden.py            # resolve claimed golden paths
python3 conformance/tools/blake2b.py 256 80 80 a0    # reproduce a hash vector
```

Edit `catalogue/*.md` and `vectors/**`; never edit `CATALOGUE.md` or
`MANIFEST.json` by hand.
