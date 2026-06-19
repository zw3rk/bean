---
type: Research
title: "Ed25519 batch verification (settled-history replay only) — safety model, integration, results"
---

# Ed25519 batch verification — settled-history replay only

> **Result.** The from-genesis replay verifies UTXOW witnesses with **ed25519-dalek's
> `verify_batch`** (a fused Pippenger multi-scalar multiplication) instead of one verify
> at a time. Measured **1.98–2.82× on real mainnet witness density** (203k vs 72k
> verify/s on the Babbage window), and it accepts **exactly** the settled history the
> strict per-verify does (`witness=0` across Byron→Shelley, 170,930 segwit txs). It is
> used **only** to re-validate *settled* history (the ImmutableDB, ≥ k deep); the live
> node's volatile window stays on the libsodium per-verify path.

## 1. Why batch — and why libsodium can't

A single Ed25519 verify is dominated by two variable-base scalar multiplications. A
*batch* verifier checks the random-linear-combination identity
`[Σ −zᵢsᵢ]B + Σ[zᵢ]Rᵢ + Σ[zᵢhᵢ]Aᵢ = 0` with **one** fused Pippenger multi-scalar
multiplication over the whole batch — the per-signature cost amortises away. **libsodium
has no fused MSM** (its `crypto_scalarmult_ed25519_*` do one point at a time), so a
libsodium-composed "batch" is ~2× *slower*, not faster (measured — see
[genesis-sync-profile.md](genesis-sync-profile.md) §5). ed25519-dalek (RustCrypto
curve25519) does, so we bind its `verify_batch` over FFM. Rule 10: this is dalek's
primitive, not ours — we only marshal bytes across the boundary.

## 2. The cofactor safety model — why this is sound for settled history only

Ed25519 has cofactor 8 (8 small-order "torsion" points outside the prime-order subgroup),
so verification is ambiguous at the edges:

- **Strict / cofactorless** (`[S]B = R + [h]A`): libsodium `crypto_sign_verify_detached`,
  which also rejects small-order `R`/`A`. This is **what cardano-node runs**, so bean's
  per-verify path matches the network's accept set exactly (CRY-1).
- **Cofactored** (`[8][S]B = [8]R + [8][h]A`): batch verification is inherently this — it
  *additionally* accepts adversarial torsion signatures the strict check rejects.

The two **agree on every honestly-produced (torsion-free) signature** and diverge only on
crafted torsion signatures. The key observation:

> **Settled chain history is torsion-free by definition.** Every signature in the
> ImmutableDB (≥ k = 2160 deep on mainnet) was already accepted by the network's *strict*
> check — otherwise that block would never have settled. And strict-valid ⟹ batch-valid
> (multiplying a true `[S]B = R+[h]A` by 8 stays true). So on settled history, batch
> accepts **exactly** the set strict does. There is nothing for the cofactored batch to
> wrongly accept.

Hence the deployment rule, which bean satisfies structurally:

1. **Strict on the volatile window** (< k from tip) — the live node's
   `ChainSync`/`BlockFetch` tip path keeps libsodium per-verify, so bean adopts the same
   chain as the network.
2. **Batch only on ≥ k-deep settled blocks** — the **ImmutableDB *is* exactly that**
   (cardano-node only writes a block there once it is k-deep), so the from-genesis
   *replay* is batch-safe by construction.

This does **not** rest on "enough other nodes use strict" beyond the standard Praos
honest-majority assumption that already secures the chain — that assumption is what makes
the settled chain torsion-free in the first place.

*Optional hardening (not implemented, not needed for replay):* a cheap per-signature
small-order / non-canonical pre-check makes cofactored batch ≡ strict even on adversarial
input, which would let the volatile window batch too. *Batch failure* (corruption/bug,
never on valid settled history) does not say which signature failed, so it falls back to
per-signature on the safe path (`DalekBatchVerifier` does this per chunk).

## 3. Integration — confined to the replay engine

The batch verifier is **injected into the replay instance**, never installed as a global
backend (which would leak the cofactored accept set into the live node — `Witnessing
.allVkeyWitnessesValid` is shared with the live `BlockValidator`).

- **`crypto-ffi-sodium/native/ed25519-batch/`** — the in-repo Rust crate (a C-ABI shim
  over `ed25519_dalek::verify_batch`). Built by `make ed25519-batch-lib` (nix-provided
  cargo/rustc) into `target/release/libed25519batch.{dylib,so}`. `Cargo.lock` is tracked;
  `target/` is git-ignored.
- **`Ed25519BatchNative`** (crypto-ffi-sodium) — the FFM downcall leaf (ADR-0008); raw
  bytes only, no ledger types. Resolves the lib via
  `-Dcardano.bean.libed25519batch.path` else `System.mapLibraryName("ed25519batch")`,
  mirroring `Bls12381`.
- **`MultiEraReplay.BatchVerifier`** (node-app) — an optional, per-instance verifier;
  `useBatchVerifier(...)` installs it, `null` ⇒ the safe per-verify path.
- **`DalekBatchVerifier`** (node-app, composition root) — adapts a flattened
  `Witnessing.VkeyVerification` list to chunked native calls across cores (512/chunk),
  with a per-chunk per-verify fallback for any malformed element. `create()` returns empty
  if the cdylib is absent → the replay keeps libsodium per-verify.
- **`GenesisReplayMain`** installs it best-effort; the live node never does.

`Witnessing.flattenVkeyVerifications` (ledger-conway) is the shared flattening both the
per-verify path and the batch path consume — it stays native-free (dep-direction gate).

## 4. Measurements (8-core laptop, mainnet ImmutableDB)

Witness A/B (`make`/`gradle :node-app:witnessBench`), libsodium per-verify vs dalek batch,
**both accept** the (valid, settled) batch:

| Window | vkey verifications | per-verify | dalek batch | speed-up |
|---|---|---|---|---|
| chunk 250 (early Shelley) | 2,421 | 74k/s | 172k/s | **2.32×** |
| chunk 208 (early Shelley) | 8,644 | 93k/s | 247k/s | **2.65×** |
| chunk 4800 (Babbage) | 13,953 | 69k/s | 137k/s | **1.98×** |
| chunks 4800–4810 (Babbage) | 216,751 | 72k/s | 203k/s | **2.82×** |

dalek wins **per chunk at every density**, so no size threshold is needed (tiny batches
cost microseconds either way). End-to-end correctness gate: a from-genesis replay across
the Byron→Shelley boundary with the dalek batch installed validated 170,930 segwit txs
with **dangling=0 witness=0 conservation=0** — identical to the per-verify oracle —
at 98,867 tx/s (warm).

(Isolated raw-throughput from the earlier experiment — synthetic, no marshalling — was up
to 5.1× parallel; the in-integration 2–2.8× includes flatten + chunk + native marshalling
on real data. Still the dominant lever on the witness-heavy Alonzo/Babbage eras that own
the bulk of a full from-genesis run's wall time.)

## 5. Provenance

ed25519-dalek 2.2.0 (RustCrypto), `features = ["batch"]`, built reproducibly via
`Cargo.lock` with nix-provided cargo/rustc 1.95. Supersedes the raw experiment in
[ed25519-batch-experiment/](ed25519-batch-experiment/README.md). Safety model cross-checks
the CRY-1 analysis in [the security audit](../../audit-2026-06-12-security.md) and the
libsodium accept-set note in the `crypto/.../Ed25519.java` javadoc.
