#!/usr/bin/env python3
# Copyright 2026 zw3rk pte. ltd.; Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
# Licensed under the Apache License, Version 2.0 (NOTICE).
"""Extract the uplc-turbo benchmark subset from the pinned corpus tarball.

    turbo_subset.py TARBALL TARBALL_SHA256 REFERENCE_REPORT_JSON SUBSET_DIR

The scenario's reference report (cardano-node, 10,000 ids) fixes which benchmarks bean reports:
exactly those ids, in the report's order, never more (a bigger report inflates every node's
denominator). Only those entries are extracted from the ~500k-script tarball, into
SUBSET_DIR/<epoch>/<id> (the layout of the tarball), and the id list is recorded in
SUBSET_DIR/ids.tsv (one `id<TAB>epoch` line per benchmark, reference order).

Idempotent: SUBSET_DIR/.key holds sha256(tarball sha256 + id list); a matching key and a complete
tree end the run without reading the tarball. The extracted files come from a corpus that carries no
licence: SUBSET_DIR lives in the gitignored cache and is never committed.
"""
import contextlib
import hashlib
import json
import os
import shutil
import subprocess
import sys
import tarfile


@contextlib.contextmanager
def _open_tar(tarball):
    if tarball.endswith(".zst"):
        proc = subprocess.Popen(["zstd", "-dc", tarball], stdout=subprocess.PIPE)
        try:
            with tarfile.open(fileobj=proc.stdout, mode="r|") as tar:
                yield tar
        finally:
            proc.stdout.close()
            proc.wait()
    else:
        with tarfile.open(tarball, mode="r|*") as tar:
            yield tar


def main(argv):
    if len(argv) != 5:
        sys.exit(__doc__)
    tarball, tar_sha, ref_json, subset = argv[1:]
    with open(ref_json, encoding="utf-8") as f:
        ids = [b["bench"] for b in json.load(f)["benchmarks"]]
    if len(ids) != len(set(ids)):
        sys.exit("turbo_subset: duplicate ids in the reference report")
    if any("/" in i or i.startswith(".") for i in ids):
        sys.exit("turbo_subset: refusing an id that is not a plain file name")
    key = hashlib.sha256((tar_sha.strip() + "\n" + "\n".join(ids)).encode()).hexdigest()

    key_file = os.path.join(subset, ".key")
    ids_file = os.path.join(subset, "ids.tsv")
    if os.path.exists(key_file) and os.path.exists(ids_file):
        with open(key_file, encoding="utf-8") as f:
            if f.read().strip() == key:
                with open(ids_file, encoding="utf-8") as g:
                    rows = [line.rstrip("\n").split("\t") for line in g if line.strip()]
                if len(rows) == len(ids) and all(
                    os.path.exists(os.path.join(subset, e, i)) for i, e in rows
                ):
                    print(f"turbo_subset: {len(ids)} ids already extracted ({subset})")
                    return

    shutil.rmtree(subset, ignore_errors=True)
    os.makedirs(subset)
    wanted = set(ids)
    epoch_of = {}
    with _open_tar(tarball) as tar:
        for member in tar:
            if not member.isfile():
                continue
            name = member.name
            base = os.path.basename(name)
            if base not in wanted or base in epoch_of:
                continue
            epoch = os.path.basename(os.path.dirname(name))
            if not (epoch.isascii() and epoch.isdigit()):
                sys.exit(f"turbo_subset: {name}: parent directory is not an epoch number")
            data = tar.extractfile(member).read()
            os.makedirs(os.path.join(subset, epoch), exist_ok=True)
            with open(os.path.join(subset, epoch, base), "wb") as out:
                out.write(data)
            epoch_of[base] = epoch
            if len(epoch_of) == len(wanted):
                break
    missing = [i for i in ids if i not in epoch_of]
    if missing:
        shutil.rmtree(subset, ignore_errors=True)
        sys.exit(f"turbo_subset: {len(missing)} ids not in the tarball, first: {missing[0]}")
    with open(ids_file, "w", encoding="utf-8") as f:
        for i in ids:
            f.write(f"{i}\t{epoch_of[i]}\n")
    with open(key_file, "w", encoding="utf-8") as f:
        f.write(key + "\n")
    print(f"turbo_subset: extracted {len(ids)} ids into {subset}")


if __name__ == "__main__":
    main(sys.argv)
