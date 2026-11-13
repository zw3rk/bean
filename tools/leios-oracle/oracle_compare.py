#!/usr/bin/env python3
"""Compare the Haskell node's committee with bean's `committee seats:` log line.

usage: [ORACLE_EPOCH=E] oracle_compare.py OUTDIR BEAN_SEATS_TSV TIMESTAMP [LOCAL_SEATS "a b c"]

With ORACLE_EPOCH the committee is read from seats-<E>.tsv (the name LeiosCertOracleCheck uses),
otherwise from the seats-current.tsv alias.

OUTDIR is the oracle_extract.py output; BEAN_SEATS_TSV has lines `ts<TAB>seat<TAB>pool12<TAB>stake`
(from committee-seats.log, one block per refresh); TIMESTAMP picks the block. Seat->pool on the
Haskell side is derived from the on-chain registered BLS key (GetStakePoolState) of the pool that
owns the seat's verification key, so it is independent of bean's ledger fold.
"""
import os
import sys
from fractions import Fraction

out, bean_tsv, ts = sys.argv[1], sys.argv[2], sys.argv[3]
locals_ = set(int(x) for x in sys.argv[4].split()) if len(sys.argv) > 4 else set()

seats_name = "seats-" + os.environ.get("ORACLE_EPOCH", "current") + ".tsv"
seats = [l.rstrip("\n").split("\t") for l in open(out + "/" + seats_name) if l.strip()]
key2pool = {}
for l in open(out + "/pools.tsv"):
    pid, k = l.rstrip("\n").split("\t")
    key2pool.setdefault(k, []).append(pid)
bean = {int(s): (p, int(st)) for t, s, p, st in
        (l.rstrip("\n").split("\t") for l in open(bean_tsv)) if t == ts}
total = sum(st for _, st in bean.values())
print("bean seats %d, bean stake total %d, haskell seats %d" % (len(bean), total, len(seats)))

pool_mismatch, key_dups, stake_mismatch, unmatched = [], [], [], []
for s in seats:
    i, n, d, k = int(s[0]), int(s[1]), int(s[2]), s[3]
    pools = key2pool.get(k, [])
    if len(pools) != 1:
        (key_dups if pools else unmatched).append((i, pools))
        hp = None
    else:
        hp = pools[0]
    bp, bst = bean.get(i, (None, None))
    if hp is None or bp is None or not hp.startswith(bp):
        pool_mismatch.append((i, hp and hp[:12], bp))
    if bst is not None and Fraction(n, d) != Fraction(bst, total):
        stake_mismatch.append((i, "%d/%d" % (n, d), "%d/%d" % (bst, total)))
print("seat->pool mismatches (haskell key-owner vs bean): %d %s" % (len(pool_mismatch), pool_mismatch[:10]))
print("seats whose key matches no / several registered pools: %d / %d" % (len(unmatched), len(key_dups)))
print("seat weight mismatches (haskell n/d vs bean stake/total): %d %s" % (len(stake_mismatch), stake_mismatch[:5]))
if locals_:
    bad = [i for i in sorted(locals_) if any(m[0] == i for m in pool_mismatch)]
    print("our local seats %d, mismatching %d %s" % (len(locals_), len(bad), bad))

# Optional 5th arg: emit the "hybrid" committee for a block Haskell can no longer serve (a past
# epoch): bean's seat order and stake, with the Haskell chain's registered BLS key per pool. Only
# the keys are independent in that file; order and stake are bean's own.
if len(sys.argv) > 5:
    pools = [l.rstrip("\n").split("\t") for l in open(out + "/pools.tsv")]
    with open(sys.argv[5], "w") as f:
        for i in sorted(bean):
            p, st = bean[i]
            m = [k for pid, k in pools if pid.startswith(p)]
            assert len(m) == 1, (i, p, len(m))
            f.write("%d\t%d\t%d\t%s\n" % (i, st, total, m[0]))
