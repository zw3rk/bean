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

The cofactor is only *one* of three axes on which Ed25519 verifiers are known to disagree
on crafted edge cases — the others are small-order point rejection and non-canonical
encodings (`S ≥ L`, or a `y`-coordinate in `[p, 2²⁵⁵)`). Chalkias–Garillot–Nikolaenko,
*"Taming the many EdDSAs"* (2020), shows no two major implementations agree on all the edge
vectors, and the disagreements run in **both** directions: on cofactor + small-order
libsodium is the *stricter* one (so dalek's cofactored batch is more lenient), but on some
non-canonical-encoding vectors the strictness can flip. **They agree on every
honestly-produced signature** (canonical, non-small-order — i.e. everything any real wallet
or `cardano-cli` emits), which is the only thing on a settled chain. The key observation:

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

**libsodium stays authoritative — the batch is a pure accelerator (the safety net for both
directions).** The argument above handles the *batch-accepts* direction (sound on
torsion-free settled history). For the *batch-rejects* direction — a real invalid signature,
dalek's negligible random-scalar false-reject, or an edge-case vector dalek rejects but
libsodium would accept — `DalekBatchVerifier` **re-verifies the chunk per signature with the
libsodium (cardano-node-correct) path** and treats *that* as the answer. So a batch can only
ever speed up an accept, never flip it: the result on settled history is **exactly
libsodium's accept set**, regardless of which way any edge-case divergence runs. (This is why
we need not certify the precise direction of every "Taming the many EdDSAs" vector — the
fallback makes it moot.)

*Optional further hardening (not implemented, not needed):* a cheap per-signature
small-order / non-canonical pre-check would make cofactored batch ≡ strict even on the
*accept* direction, which would let the volatile window batch too.

### 2.1 Why "batch then fall back to per-verify" is safe here — and the DoS caveat

A reasonable objection (raised in review): a *batch-then-fallback* design is a **DoS vector**
on a live node. An attacker streams blocks of 999 valid signatures + 1 non-canonical one
(e.g. an unreduced scalar `S ≥ L`); each batch fails, the node re-verifies *everything* per
signature, drops out of the fused-MSM fast path, and stalls. The general objection is
correct — but it assumes the verifier is fed **live, attacker-controlled** input. Ours is not:

- **The poisoned batch can't reach this path.** We batch only the **ImmutableDB** (≥ k deep).
  For a block to be there, cardano-node already accepted it under *strict libsodium*, which
  **rejects non-canonical `S`** — so a poisoned block could never have settled. The only way
  adversarial bytes reach the verifier is a compromised local disk or a forged
  Mithril-certified snapshot, i.e. the attacker has already won. Live/mempool input never
  touches this path (it stays on libsodium per-verify).
- **The worst case is "libsodium speed", not an explosion.** The input is the *finite,
  non-adversarial* ImmutableDB; the fallback is per-**chunk** (512), not per-block. If every
  chunk somehow failed (e.g. disk corruption, or a decode bug yielding wrong txids) the
  replay simply runs at the libsodium baseline *and* surfaces the violations loudly — the
  correct outcome. Empirically the fallback ~never fires: the measured 2–2.8× speed-up is
  itself proof that batches are passing, not constantly falling back.
- **Non-determinism is a non-issue on canonical data.** dalek's random blinding only yields
  sporadic pass/fail near small-order / non-canonical signatures, which settled history does
  not contain; honest canonical signatures verify deterministically.

**If batch is ever extended to the live/volatile path** (it is not today), the naive fallback
*would* be unsafe and one of these is required instead: **(A)** a binary-search batch split to
isolate the offending signature in `O(log N)` rather than re-verifying the whole chunk, or
**(B)** a ZIP-215 batch engine (`ed25519-consensus`) with a deterministic, well-specified
accept criterion. Note (B) is *also cofactored*, so it matches cardano-node's accept set no
better than dalek on torsion/small-order inputs — it only removes the non-determinism — so a
libsodium reconciliation (or the §2 fallback) would still be needed for exact node parity.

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
  `Witnessing.VkeyVerification` list to chunked native calls across cores (512/chunk). A
  chunk dalek **rejects** (or one with a malformed element) is re-verified per signature on
  the libsodium path, which is authoritative — so the batch only ever accelerates an accept.
  `create()` returns empty if the cdylib is absent → the replay keeps libsodium per-verify.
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
