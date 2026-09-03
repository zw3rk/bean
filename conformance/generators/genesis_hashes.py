#!/usr/bin/env python3
"""Reproduce the genesis-file hashes the node checks at startup.

Two different conventions are in play, and they are easy to get backwards:

  Shelley, Alonzo, Conway   blake2b-256 over the RAW FILE BYTES
  Byron                     blake2b-256 over the file RE-RENDERED as canonical
                            JSON — object keys sorted recursively, no
                            whitespace between tokens

Run against the mainnet configuration to confirm both:

    python3 conformance/generators/genesis_hashes.py \
        ../cardano-node/configuration/cardano
"""
from __future__ import annotations

import hashlib
import json
import sys
from pathlib import Path

RAW_BYTES = ("shelley", "alonzo", "conway")
CANONICAL_JSON = ("byron",)


def blake2b_256(data: bytes) -> str:
    return hashlib.blake2b(data, digest_size=32).hexdigest()


def canonical_json(obj: object) -> bytes:
    """Render as canonical JSON: keys sorted recursively, no insignificant whitespace.

    `sort_keys` sorts every nested object, and the separators drop the spaces
    Python would otherwise emit. `ensure_ascii` makes no difference for the
    mainnet genesis (it holds no non-ASCII), but canonical JSON forbids the
    \\uXXXX escapes it would produce, so it is disabled deliberately.
    """
    return json.dumps(obj, sort_keys=True, separators=(",", ":"), ensure_ascii=False).encode("utf-8")


def hash_genesis(path: Path, era: str) -> str:
    if era in CANONICAL_JSON:
        return blake2b_256(canonical_json(json.loads(path.read_text(encoding="utf-8"))))
    return blake2b_256(path.read_bytes())


def main(argv: list[str]) -> int:
    if len(argv) != 2:
        print(__doc__)
        return 2
    config_dir = Path(argv[1])
    config = json.loads((config_dir / "mainnet-config.json").read_text(encoding="utf-8"))

    failures = 0
    for era in RAW_BYTES + CANONICAL_JSON:
        key = era.capitalize()
        genesis = config_dir / config[f"{key}GenesisFile"]
        expected = config[f"{key}GenesisHash"]
        actual = hash_genesis(genesis, era)
        ok = actual == expected
        failures += not ok
        method = "canonical JSON" if era in CANONICAL_JSON else "raw file bytes"
        print(f"{era:<8} {method:<15} {'ok    ' if ok else 'FAILED'} {actual}")
        if not ok:
            print(f"{'':<8} {'':<15} expected {expected}")
    return 1 if failures else 0


if __name__ == "__main__":
    raise SystemExit(main(sys.argv))
