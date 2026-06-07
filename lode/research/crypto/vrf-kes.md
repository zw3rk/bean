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
  (`crypto_vrf_ietfdraft13_*`). proof = 80B, output = 64B.
- Source: IOG libsodium fork (`input-output-hk/libsodium` @ `dbb48cce…`), via
  `iohk-nix`'s crypto overlay → `pkgs.libsodium-vrf`. Bound through Java **FFM**
  (jextract) in the `crypto-ffi-sodium` module. See
  [ADR-0003](../../decisions/0003-ffm-for-libsodium-vrf.md).
- Leader election (`ouroboros-consensus/.../Praos/VRF.hs`):
  `input = Blake2b256(word64BE(slot) ‖ nonce)`;
  `leaderValue = bytesToNatural(Blake2b256("L" ‖ output80))` vs a threshold from
  the active-slot coefficient `f` and pool relative stake;
  nonce contribution = `Blake2b256("N" ‖ output80)`.
- **Only needed from M3.** M1/M2 do not call VRF.

## KES — composition, not a primitive

- `Sum6KES` = 6-level binary-tree sum composition (MMM scheme) over a `SingleKES`
  leaf = Ed25519. 2^6 = 64 evolving periods. **Signature = 448 bytes**
  (= 64 ed25519 sig + 6 × (2 × 32-byte verkeys)).
- We implement the composition (`crypto-kes` module) over BouncyCastle Ed25519 +
  Blake2b-256. Verkey of a node = `Blake2b256(vk0 ‖ vk1)`; a `Sum_n` signature is
  `(subSig, vk0, vk1)`, verified by recursing into the half selected by the
  period bit.
- **KES signs `serialize'(pvMajor, header_body)`** — the CBOR bytes of the
  10-field header_body array (`Praos/Header.hs`), not a raw concat.
- Cross-validate byte-for-byte against `cardano-crypto-tests` vectors (M3.1).

## Open questions

- **OPEN:** confirm `crypto_vrf_ietfdraft13_*` (incl. `*_batchcompat`) symbol
  names in the pinned `libsodium-vrf` via `nm`/jextract before M3.
- **OPEN:** confirm the exact KES raw serialization byte layout vs cardano-base.
