# leios-oracle

Offline helpers that compare bean's Leios committee and certificates with the Haskell reference
node. They only read files; they never touch a node.

## Inputs

- `committee.cbor`: the raw `GetLeiosCommittee` (tag 41) answer from the reference node.
- `stakepoolstate.cbor`: the raw `GetStakePoolState` (tag 40) answer.
  Both come from `~/leios-ref/lsq_query.py` on the reference host.
- `cert-shadow-leios.csv` and `committee-seats.log` from the bean node under test.

## Commands

```sh
# 1. Flatten the Haskell answers. EPOCH is the epoch of the 'set' committee.
python3 oracle_extract.py committee.cbor stakepoolstate.cbor OUTDIR EPOCH

# 2. Compare the committee seat by seat with bean's `committee seats:` log lines.
ORACLE_EPOCH=EPOCH python3 oracle_compare.py OUTDIR bean-seats.tsv TIMESTAMP ["local seat ids"]

# 3. Verify every certificate in cert-shadow-leios.csv against that committee
#    (copy cert-shadow-leios.csv into OUTDIR first).
LEIOS_ORACLE_DIR=OUTDIR nix develop -c gradle --no-daemon :consensus:test \
  --tests '*LeiosCertOracleCheck' -i
```

## Outputs (in OUTDIR)

| File | Content |
| --- | --- |
| `seats-<E>.tsv` | seat, weight numerator, weight denominator, BLS key hex or `-` (committee of epoch E) |
| `seats-<E+1>.tsv` | the same for the next epoch's committee |
| `seats-current.tsv`, `seats-future.tsv` | aliases of the two files above (older scripts) |
| `pools.tsv` | pool id hex, registered BLS key hex or `-` |

`LeiosCertOracleCheck` reads `seats-<epoch>.tsv`, so run `oracle_extract.py` with `EPOCH` for it.
Without `EPOCH` only the `-current` and `-future` names are written.
