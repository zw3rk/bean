#!/usr/bin/env python3
"""Reproduce the Blake2b ground truth used by the `hash` vectors.

Cardano uses Blake2b-256 (32-byte digest) for block/tx hashes and Blake2b-224
(28-byte digest) for key and script hashes, both unkeyed. Python's hashlib
implements the same primitive, so any vector whose preimage is a stated byte
string can be checked without a Haskell toolchain.

Usage:  python3 tools/blake2b.py 256 80 80 a0      # concat-then-hash of digests
        python3 tools/blake2b.py --raw 256 8080a0  # hash of the literal bytes
"""
import sys


def digest(size_bits: int, data: bytes) -> bytes:
    import hashlib

    return hashlib.blake2b(data, digest_size=size_bits // 8).digest()


def main(argv: list[str]) -> int:
    raw = "--raw" in argv
    argv = [a for a in argv if a != "--raw"]
    if len(argv) < 3:
        print(__doc__)
        return 2
    size = int(argv[1])
    parts = [bytes.fromhex(a) for a in argv[2:]]
    if raw:
        print(digest(size, b"".join(parts)).hex())
        return 0
    # Segment form: hash each part, concatenate the digests, hash again.
    inner = b"".join(digest(size, p) for p in parts)
    for part, hex_part in zip(parts, argv[2:]):
        print(f"  h({hex_part}) = {digest(size, part).hex()}")
    print(f"preimage = {inner.hex()}")
    print(f"digest   = {digest(size, inner).hex()}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main(sys.argv))
