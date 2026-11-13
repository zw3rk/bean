#!/usr/bin/env python3
"""Flatten the Haskell node's GetLeiosCommittee (tag 41) and GetStakePoolState (tag 40) answers.

Offline helper for LeiosCertOracleCheck (consensus test, gated). Input: the two raw result CBOR files
that ~/leios-ref/lsq_query.py on the Haskell reference node writes (see tools/leios-oracle/README in
LeiosCertOracleCheck's javadoc). Output, in OUTDIR:

  seats-<E>.tsv       seat  weightNum  weightDen  keyHex|-     (Haskell 'set' committee, epoch E)
  seats-<E+1>.tsv     same for the 'mark' committee (epoch E+1)
  seats-current.tsv   alias of seats-<E>.tsv  (kept for the older scripts)
  seats-future.tsv    alias of seats-<E+1>.tsv
  pools.tsv           poolIdHex  blsKeyHex|-                   (registered on-chain BLS key per pool)

seats-<epoch>.tsv is the name LeiosCertOracleCheck reads. The -current/-future aliases are written
always; the epoch-numbered files only when EPOCH is given (the CBOR answers do not carry it).

usage: oracle_extract.py COMMITTEE_CBOR STAKEPOOLSTATE_CBOR OUTDIR [EPOCH]
Read-only; never touches a node.
"""
import os
import sys


def decode(b):
    def dec(i):
        ib = b[i]
        mt, ai = ib >> 5, ib & 31
        i += 1
        if ai < 24:
            n = ai
        elif ai == 24:
            n = b[i]; i += 1
        elif ai == 25:
            n = int.from_bytes(b[i:i + 2], "big"); i += 2
        elif ai == 26:
            n = int.from_bytes(b[i:i + 4], "big"); i += 4
        elif ai == 27:
            n = int.from_bytes(b[i:i + 8], "big"); i += 8
        else:
            n = None
        if mt == 0:
            return n, i
        if mt in (2, 3):
            return b[i:i + n], i + n
        if mt in (4, 5):
            out = []
            per = 2 if mt == 5 else 1
            cnt = None if n is None else n * per
            while (cnt is None and b[i] != 0xFF) or (cnt is not None and len(out) < cnt):
                v, i = dec(i)
                out.append(v)
            if cnt is None:
                i += 1
            return (out, i)
        if mt == 6:
            v, i = dec(i)
            return ("tag", n, v), i
        if mt == 7:
            return (None if ai == 22 else bool(ai == 21)), i
        raise ValueError("unsupported cbor head %02x at %d" % (ib, i - 1))

    v, end = dec(0)
    assert end == len(b), "trailing bytes"
    return v


def seat_rows(seats):
    rows = []
    for idx, (w, key) in enumerate(seats):
        tag, n, ratio = w
        assert tag == "tag" and n == 30, w
        k = key[0].hex() if key else "-"  # StrictMaybe, list form
        rows.append("%d\t%d\t%d\t%s" % (idx, ratio[0], ratio[1], k))
    return rows


def main():
    com = decode(open(sys.argv[1], "rb").read())
    sps = decode(open(sys.argv[2], "rb").read())
    out = sys.argv[3]
    os.makedirs(out, exist_ok=True)
    cur, fut = com
    cur_text = "\n".join(seat_rows(cur)) + "\n"
    fut_text = "\n".join(seat_rows(fut[0] if fut else [])) + "\n"
    names = {"current": cur_text, "future": fut_text}
    if len(sys.argv) > 4:
        epoch = int(sys.argv[4])
        names[str(epoch)] = cur_text
        names[str(epoch + 1)] = fut_text
    for name, text in names.items():
        with open(out + "/seats-" + name + ".tsv", "w") as f:
            f.write(text)
    # map pairs were flattened by decode(): [k0, v0, k1, v1, ...]
    with open(out + "/pools.tsv", "w") as f:
        for pid, st in zip(sps[0::2], sps[1::2]):
            bls = st[1]  # encodeNullStrictMaybe: null or [[pk96, pop48], epoch]
            f.write("%s\t%s\n" % (pid.hex(), bls[0][0].hex() if bls else "-"))
    print("current seats %d, future seats %d, pools %d" % (len(cur), len(fut[0]) if fut else 0, len(sps) // 2))


main()
