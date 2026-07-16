---
type: Research
title: "BIP32-Ed25519 / CIP-1852 (Icarus) HD derivation — bean-wallet"
date: 2026-07-16
---

# BIP32-Ed25519 / CIP-1852 (Icarus) HD key derivation

This is the reference for bean-wallet's hierarchical-deterministic key derivation
(`bean-wallet/.../core/Bip32Ed25519.java`, `HdWallet.java`, and the native curve ops in
`crypto-ffi-sodium/.../sodium/SodiumBip32Ed25519.java`). It fixes finding **D4 / WALLET-2**: the
predecessor was a bespoke single-HMAC chain (32-byte clamped key, big-endian indices, a public key
mistakenly derived by re-hashing the scalar as an RFC-8032 seed) that produced addresses **no other
Cardano wallet could reproduce**. This document pins the real scheme and its provenance.

## The scheme (verified against the reference)

Primary reference: **input-output-hk/cardano-crypto** — `cbits/encrypted_sign.c` (master clamp,
child derivation, scalar adds) and `cbits/ed25519/ed25519.c` (extended signing, `VARIANT_CODE`),
which is what **cardano-addresses** (and hence Daedalus/Yoroi/Eternl) uses. Spec: `Ed25519_BIP.pdf`
(BIP32-Ed25519), CIP-0003 (Icarus), CIP-1852 (`m / 1852' / 1815' / account' / role / index`).

- **Master (Icarus).** From the BIP-39 **entropy** (not the mnemonic-string seed):
  `out = PBKDF2-HMAC-SHA512(password = passphrase, salt = entropy, c = 4096, dkLen = 96)`.
  Then `kL = out[0..32]` clamped `kL[0] &= 0xF8; kL[31] &= 0x1F; kL[31] |= 0x40` (the Icarus
  "force-3rd-bit" clamp — clears bits 7, 6, 5 then sets bit 6), `kR = out[32..64]`,
  `chainCode = out[64..96]`. Note the password/salt order and that the clamp clears the 3rd-highest
  bit — both are easy to get wrong (`encrypted_sign.c:122-125`, `generateNew` in `Wallet.hs`).
- **Extended keys** are 64 bytes `kL‖kR` throughout (not a 32-byte seed).
- **Child derivation** (`encrypted_sign.c` `wallet_encrypted_derive_private`, V2):
  `Z = HMAC-SHA512(cc, T_Z ‖ P ‖ LE32(i))`, `C = HMAC-SHA512(cc, T_C ‖ P ‖ LE32(i))`, where
  - hardened (`i ≥ 2^31`): `P = kL‖kR`, `T_Z = 0x00`, `T_C = 0x01`;
  - non-hardened: `P = A` (parent public key), `T_Z = 0x02`, `T_C = 0x03`;
  - `kL' = kL + 8·trunc28(Z[0..32])` as a 256-bit little-endian add with the carry-out **dropped**
    (`multiply8_v2(_, Z, 28)` + `scalar_add_no_overflow`);
  - `kR' = Z[32..64] + kR (mod 2^256)` (`add_256bits_v2`);
  - `cc' = C[32..64]`. Indices are **little-endian** (V2).
- **Public key** `A = [kL]·B` (compressed Ed25519 point). **Signing** is extended-Ed25519:
  `r = SHA512(kR ‖ m) mod ℓ`, `R = [r]·B`, `S = (r + SHA512(R ‖ A ‖ m)·kL) mod ℓ`, signature `R‖S`
  — byte-identical to the reference and verifying under `A`.

## Rule-10 compliance (crypto policy)

We never roll curve arithmetic. Everything above is HMAC / PBKDF2 / SHA-512 (JCA + BouncyCastle
`PKCS5S2ParametersGenerator`) plus integer scalar adds — **except** the Ed25519 group operations
`[kL]·B` and mod-ℓ scalar arithmetic, which BouncyCastle's `rfc8032.Ed25519` does not expose (it only
signs/derives from a 32-byte seed it hashes internally). Those are taken from **libsodium**
(`crypto_scalarmult_ed25519_base_noclamp`, `crypto_core_ed25519_scalar_reduce/mul/add`) via FFM in
the sanctioned native leaf `SodiumBip32Ed25519` (ADR-0008; `bean-wallet → crypto-ffi-sodium` is a
downward edge and bean-wallet is on the native-access allow-list). This is the same
"compose over a vetted library" pattern as KES-over-BouncyCastle and VRF/BLS-over-native.

## Test vectors & provenance

Golden `TestVector` from **IntersectMBO/cardano-addresses** (Apache-2.0), directory
`test/golden/addresses_art_forum_devote_street_sure_rather_head_chuckle_guard_poverty_release_quote_oak_craft_enemy`
and the sibling `test/golden/inspects…` file, for the canonical recovery phrase
`art forum devote street sure rather head chuckle guard poverty release quote oak craft enemy`
(empty passphrase). The bech32 key material was decoded to raw bytes; assertions live in
`Bip32Ed25519VectorTest` and `GoldenVectorTest`:

| item | value |
|---|---|
| entropy | `0ccb74f36b7da1649a8144675522d4d8097c6412` |
| root kL | `b8f2bece9bdfe2b0282f5bad705562ac996efb6af96b648f4445ec44f47ad95c` |
| root kR | `10e3d72f26ed075422a36ed8585c745a0e1150bcceba2357d058636991f38a37` |
| root cc | `91e248de509c070d812ab2fda57860ac876bc489192c1ef4ce253c197ee219a4` |
| addr0 pubkey (m/1852'/1815'/0'/0/0) | `489ef28ea97f719ee7768645fc74b811c271e5d7ef06c2310854db30158e945d` |
| payment vkh (role 0) | `79467c69a9ac66280174d09d62575ba955748b21dec3b483a9469a65` |
| stake vkh (role 2) | `cc339a35f9e0fe039cf510c761d4dd29040c48e9657fdac7e9c01d94` |
| enterprise addr (testnet) | `addr_test1vpu5vlrf4xkxv2qpwngf6cjhtw542ayty80v8dyr49rf5eg57c2qv` |
| base addr (testnet, stake0) | `addr_test1qpu5vlrf4xkxv2qpwngf6cjhtw542ayty80v8dyr49rf5ewvxwdrt70qlcpeeagscasafhffqsxy36t90ldv06wqrk2qum8x5w` |

The four `GoldenVectorTest` mnemonics (15/18/21/24 words) come from the same cardano-addresses golden
set. cardano-addresses' address strings are emitted for the test network tags 0/3/6, so only the
tag-0 (testnet) strings are asserted against bean's `AddressBuilder`; the authoritative derivation
output is otherwise pinned via the raw key/xprv/xpub/hash bytes above.

## Migration / versioning (do not orphan existing wallets)

The fix **changes derived addresses**. `DerivationScheme{CIP1852, LEGACY_BESPOKE}` is recorded on each
wallet; new wallets are `CIP1852`, the old scheme is preserved verbatim in `LegacyBespokeDerivation`
for recovery, `HdWallet` warns on legacy load, and `WalletVault` v2 persists the scheme (a v1 vault —
created before the fix — reconstructs every wallet as `LEGACY_BESPOKE` so its funds keep their old
addresses). `LegacyBespokeDerivationTest` pins legacy recovery and proves the two schemes diverge.
