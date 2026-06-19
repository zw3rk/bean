---
type: Research
title: "Ed25519 batch-verify experiment (curve25519-dalek) — reproducible shim"
---

# Ed25519 batch-verify experiment (curve25519-dalek)

> **Superseded — now shipped.** This was the proof-of-concept. The verifier is integrated
> (settled-history replay only): in-repo crate `crypto-ffi-sodium/native/ed25519-batch/`,
> FFM binding `Ed25519BatchNative`, injected via `MultiEraReplay.BatchVerifier`. Build with
> `make ed25519-batch-lib`. Full safety model, integration, and in-product measurements:
> [../ed25519-batch.md](../ed25519-batch.md). This page is kept as the original experiment record.

A minimal Rust `cdylib` shim around `ed25519-dalek`'s `verify_batch` (which uses
curve25519-dalek's fused **multiscalar multiplication** / Pippenger), used to
measure whether batch verification beats bean's per-verify libsodium path. Result
and context: [../genesis-sync-profile.md](../genesis-sync-profile.md) §5.

## Build + benchmark (not wired into the gradle build — experiment only)

```sh
nix shell nixpkgs#cargo nixpkgs#rustc -c bash -c 'cd this-dir && cargo build --release'
# → target/release/libed25519batch.dylib ; FFM-bind ed25519_batch_verify(n, *pks, *msgs, *sigs, msg_len)
```

## Measured (real mainnet witnesses, Babbage chunk 3500–3504, 163,156 sigs)

| path | single-thread | parallel (8 cores) |
|---|---|---|
| libsodium `crypto_sign_verify_detached` | 7,600/s | 31,500/s |
| **dalek `verify_batch` (B≈512)** | **31,789/s (4.2×)** | **161,059/s (5.1×)** |

Correct: the full 163K batch verifies (=1); a single flipped signature or pubkey
makes the batch reject (=0).

## Caveat — accept set (CRY-1)

Batch verification is **cofactored**; libsodium single-verify is **cofactorless**.
They agree on all honestly-produced signatures (so it is exact for a from-genesis
replay of on-chain history), but can diverge on adversarial small-order/torsion
inputs. For a **live** node accepting network signatures, keep per-verify libsodium
(or re-verify the batch's failures individually) to preserve the exact accept set.
