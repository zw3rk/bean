# VRF & KES (rule 10 reference trail)

Reference: `cardano-base` (crypto-class, crypto-praos) and
`cardano-ledger/.../Cardano/Ledger/Crypto.hs` (StandardCrypto). We never
implement a primitive; we bind/compose vetted ones.

## StandardCrypto (mainnet)

`DSIGN = Ed25519`, `KES = Sum6KES Ed25519 Blake2b_256`,
`VRF = PraosVRF (ietf draft-13 batch-compat)`,
`HASH = Blake2b_256`, `ADDRHASH = Blake2b_224`.

## VRF — native, unavoidable

- Construction: **ECVRF-ED25519-SHA512-Elligator2**, batch-compatible variant
  (`crypto_vrf_ietfdraft13_*_batchcompat`). **proof = 128B, output = 64B.**
  ⚠️ The batch-compat proof is **128 bytes**, *not* the 80 of plain draft-13:
  the batchable encoding carries the two announcement points (Gamma‖U‖V‖s)
  instead of (Gamma‖c‖s), so it is 32B larger. cardano's PraosVRF uses the
  batch-compat variant, so the `vrf_cert` proof in a Conway header is 128B.
  Query the size from the library (`crypto_vrf_ietfdraft13_bytes_batchcompat`);
  never hard-code it — an 80-byte buffer silently overflows/corrupts.
- Source: IOG libsodium fork (`input-output-hk/libsodium` @ `dbb48cce…`), via
  `iohk-nix`'s crypto overlay → `pkgs.libsodium-vrf`. Bound through Java **FFM**
  (hand-written downcall handles, not jextract) in `crypto/SodiumVrf.java`. See
  [ADR-0003](../../decisions/0003-ffm-for-libsodium-vrf.md).
- **Implemented + verified** (`SodiumVrfTest`): `crypto_vrf_seed_keypair`,
  `crypto_vrf_ietfdraft13_{prove,verify,proof_to_hash}_batchcompat` (sizes
  pk 32 / sk 64 / seed 32 / proof 128 / output 64, all queried from the lib);
  `sodium_init()` once in a
  static block; prove/verify/proof→hash round-trip + determinism + negatives.
  Loads `libsodium.dylib` via `SymbolLookup.libraryLookup` (nix sets the loader
  path); needs `--enable-native-access` (the build sets it).
- Leader election (`ouroboros-consensus/.../Praos/VRF.hs`) — all over the 64-byte
  **output** (`proof_to_hash`), never the 128-byte proof:
  `input = Blake2b256(word64BE(slot) ‖ nonce)`;
  `leaderValue = bytesToNatural(Blake2b256("L" ‖ output))` vs a threshold from
  the active-slot coefficient `f` and pool relative stake;
  nonce contribution = `Blake2b256(Blake2b256("N" ‖ output))` (a *double* hash —
  see [praos-nonce.md](praos-nonce.md)).
- **Only needed from M3.** M1/M2 do not call VRF. The leadership decision, the
  forge, and the header-validation verify side are digested in
  [../consensus/header-and-forge.md](../consensus/header-and-forge.md).

## KES — composition, not a primitive

- `Sum6KES` = 6-level binary-tree sum composition (MMM scheme) over a `SingleKES`
  leaf = Ed25519. 2^6 = 64 evolving periods. **Signature = 448 bytes**
  (= 64 ed25519 sig + 6 × (2 × 32-byte verkeys)).
- We implement the composition (`crypto/Sum6Kes.java`) over BouncyCastle Ed25519
  + Blake2b-256. Verkey of a node = `Blake2b256(rawVk0 ‖ rawVk1)`; a `Sum_n`
  signature is `subSig ‖ vk0 ‖ vk1` (sub-sig first, then the two 32-byte child
  vkeys), verified by recursing into the half selected by the period bit. Seed
  expansion: `(Blake2b256(0x01 ‖ seed), Blake2b256(0x02 ‖ seed))`. Evolution
  switches to the right subtree (regenerated from its seed) at the half-period
  boundary, dropping the spent subtree's key (forward security). Layout, vkey
  hash and seed expansion all confirmed against `Cardano.Crypto.KES.{Sum,Single}`
  and `Cardano.Crypto.Seed.expandSeed`.
- **KES signs `serialize'(pvMajor, header_body)`** — the CBOR bytes of the
  10-field header_body array (`Praos/Header.hs`), not a raw concat. (Used by the
  forge loop, M3.5.)
- Verified: full sign/verify/evolve round-trip across all 64 periods
  (`Sum6KesTest`). Byte-exact interop vs cardano-base (a golden vector, or a
  stock node verifying our forged block) is the M3.5 devnet cross-check.

## Open questions

- ~~confirm `crypto_vrf_ietfdraft13_*` (incl. `*_batchcompat`) symbol names~~
  **RESOLVED**: `nm -gU` on the flake's `libsodium-vrf-1.0.18`
  (`…/lib/libsodium.23.dylib`) shows `crypto_vrf_ietfdraft13_prove_batchcompat`,
  `…_verify_batchcompat`, `…_proof_to_hash_batchcompat`, `…_outputbytes` (and the
  non-batchcompat variants). The native VRF path is viable; the FFM binding
  (downcall handles + `--enable-native-access`) is the next M3.2 step.
- ~~confirm the exact KES raw serialization byte layout vs cardano-base~~
  **RESOLVED** (M3.1): `subSig ‖ vk0 ‖ vk1`, vkey = `Blake2b256(rawVk0 ‖ rawVk1)`,
  seed expansion `(H(0x01‖s), H(0x02‖s))` — implemented in `Sum6Kes`, round-trip
  verified; byte-exact interop is the M3.5 cross-check.
