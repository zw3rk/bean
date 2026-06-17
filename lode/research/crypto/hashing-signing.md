---
type: Research
title: "Hashing & signing (pure-JVM via BouncyCastle)"
---

# Hashing & signing (pure-JVM via BouncyCastle)

These are the pure-Java primitives; no native code. License: BouncyCastle (MIT).

## Blake2b

- `org.bouncycastle.crypto.digests.Blake2bDigest(int bits)`.
- **Blake2b-256** (32B) = `HASH` — block/header/tx hashes, VRF input/leader/nonce.
- **Blake2b-224** (28B) = `ADDRHASH` — key/script hashes inside addresses.
- Hash over a `MemorySegment` slice directly (zero-copy) on the hot path.

## Ed25519

- `org.bouncycastle.crypto.signers.Ed25519Signer` (RFC 8032). 32B vk, 64B sig.
- Used for: tx vkey witnesses, operational-cert cold-key signatures, and as the
  KES leaf primitive.
- Ed25519-BIP32 (extended/HD keys) is **wallet-only** — a node never needs it.

## secp256k1 (deferred — Plutus phase-2)

- ECDSA: BouncyCastle `ECDSASigner` over the `secp256k1` curve.
- Schnorr (BIP340): **not** in BouncyCastle → native libsecp256k1 via FFM.
- Only required when we execute Plutus scripts (post-M2); skipped until then.

## Performance

- Batch Ed25519 verification across a block's witnesses where possible.
- Run CPU-bound verification on a bounded platform-thread pool, not virtual
  threads (which are for blocking I/O).
