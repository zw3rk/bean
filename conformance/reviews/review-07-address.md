# Review of catalogue 07 — addresses, credentials, hashes, key/signature encodings

Reviewed file: `conformance/catalogue/07-address-crypto-encodings.md` (ADR-01 .. ADR-47).

Ground truth read at these HEADs (all read-only):

- `cardano-ledger` `a8202cd7f3` (2026-09-02)
- `cardano-base` `5d20803c` (2025-05-15) — working tree has a modified `flake.lock` and `flake.nix`, see the Ed25519 section
- `ouroboros-consensus` `0ce94ef21` (2026-09-01)

Method: every cited `file:line` was opened; every byte-level claim that could be recomputed was recomputed with Python (`hashlib`, `zlib`, a self-tested pure-Python Ed25519). The IOHK libsodium fork's C source was read from the nix store (`/nix/store/5w6fpxr52xi3a61zy334p6j2zh9ngjbp-source`, the `src` of `libsodium-vrf-dbb48cc.drv`). Neither `Cardano.Ledger.HardForks` file exists any more (`libs/cardano-ledger-core/src/Cardano/Ledger/HardForks.hs`, `eras/shelley/impl/src/Cardano/Ledger/Shelley/HardForks.hs`: both absent); the catalogue cites none, all gates it cites live in `Shelley/Era.hs` or `Shelley/SoftForks.hs` and were checked there.

All paths below are relative to `/Users/angerman/Projects/iohk/` unless absolute.

## Verdict summary

| Verdict | Count | IDs |
|---|---|---|
| CONFIRMED | 36 | ADR-01, 02, 03, 05, 06, 07, 08, 09, 10, 11, 12, 13, 15, 17, 18, 20, 21, 23, 24, 25, 26, 27, 28, 29, 30, 32, 34, 36, 39, 40, 41, 42, 43, 44, 46, 47 (several carry a severity re-grade or a resolved UNVERIFIED note, but no factual correction) |
| CORRECTED | 9 | ADR-04, 14, 16, 19, 22, 31, 33, 35, 37 |
| REFUTED (in substance) | 1 | ADR-38 |
| UNVERIFIABLE | 0 standalone | one residual point inside ADR-33 (fork-vs-upstream diff of `ed25519_ref10.c`); everything else about it is now established |
| DUPLICATE | 1 | ADR-45 (fold into ADR-44); additionally ADR-07's test vector belongs to ADR-08 |

Counting rule: an entry is CONFIRMED when the claim and its cited lines hold; CORRECTED when a stated fact, number, or line reference is wrong but the finding survives; REFUTED when the naive-implementation trap does not exist in the deployed system. 36 + 9 + 1 + 1 = 47.

Highest-risk items, verified outcomes:

- **ADR-04** ladder: confirmed, with two precision corrections (the gate is the *decoder* version = `eraProtVerLow`, and Byron addresses never get junk tolerance).
- **ADR-08** `mkPtrNormalized`: confirmed (all-or-nothing reset), plus a new gap (the lenient Word64 accumulator wraps modulo 2^64).
- **ADR-09 vs ADR-25**: reconciled below; both hold, on different objects.
- **ADR-25** TxId `b5380ee4…`: **confirmed** — body span `[1, 5911)` = 5910 bytes of `eras/conway/impl/golden/tx.cbor`, Blake2b-256 reproduces exactly. No independent recorded id exists in the repo; the golden's vkey witnesses do not sign this body (explained below), so the confirmation rests on the definition, which is itself confirmed from code.
- **ADR-33** Ed25519: established from C source — the pinned fork is upstream libsodium **1.0.18 + VRF**, and `crypto_sign_ed25519_verify_detached` is the standard upstream strict verifier. A stock library is usable **only if** it matches the libsodium strict profile (details below).
- **ADR-38** KES `assert`: the assert is compiled out, but the period is bounded by consensus/ledger before KES verification is ever called; the "reference is laxer than a bounds check" trap does not exist.

## The ADR-09 vs ADR-25 reconciliation

Both are true; they talk about two different byte stores.

1. **TxId hashes the exact wire bytes of the TxBody, always.** `txIdTxBody = TxId . hashAnnotated` (`cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/Core.hs:666-667`). `hashAnnotated` uses `originalBytes = fromShort . mbBytes` (`libs/cardano-ledger-core/src/Cardano/Ledger/MemoBytes/Internal.hs:200`), and `mbBytes` is the slice captured by `withSlice`/`decodeAnnotated` at decode time (`MemoBytes/Internal.hs:178`, `302-304`). That slice contains every TxOut's address bytes exactly as transmitted: overlong pointer varints (accepted at decoder version >= 9, ADR-06) and trailing junk (accepted at decoder version < 7, ADR-04) are inside the hashed bytes. Nothing in `Address.hs` can alter them.

2. **`CompactAddr` is a *decoded value*, and it is not always the wire bytes.** `fromCborBothAddr` (`libs/cardano-ledger-core/src/Cardano/Ledger/Address.hs:459-476`) returns `(addr, cAddrNormalized)` where, at lines 470-475:
   - `Addr _ _ (StakeRefPtr _)` -> `compactAddr addr` (fresh minimal re-serialisation, **every decoder version**, including >= 9);
   - anything else -> `cAddr`, which is (a) the whole CBOR bytestring for versions >= 7 (`fromCborRigorousBothAddr`, lines 483-487), or (b) the consumed prefix only for versions < 7 (`fromCborBackwardsBothAddr`, lines 496-502: `BS.take bytesConsumed`).
   This `CompactAddr` is what the `TxOut` stores (`eras/shelley/impl/src/Cardano/Ledger/Shelley/TxOut.hs:57,159-162`; `eras/alonzo/impl/src/Cardano/Ledger/Alonzo/TxOut.hs:391-412`; `eras/babbage/impl/src/Cardano/Ledger/Babbage/TxOut.hs:512-514`) and what is emitted when a `TxOut` is re-encoded (`Babbage/TxOut.hs:506-510`, `encCBOR addr`).

Exactly when each statement holds:

| Address shape | Decoder version | `CompactAddr` == wire bytes? | TxBody bytes (TxId preimage) == wire? |
|---|---|---|---|
| Shelley base / enterprise, no junk | any | yes (encoding is unique anyway) | yes |
| Shelley base / enterprise / pointer + trailing junk | < 7 | **no** — cropped to consumed prefix (`Address.hs:500-502`) | yes, junk included |
| Shelley pointer, minimal varints | any | yes (re-serialisation is byte-identical) | yes |
| Shelley pointer, non-minimal varints (e.g. `80 80 02`) | >= 9 (accepted by `decodePtr`) | **no** — re-serialised minimal (`Address.hs:472-473`) | yes, overlong bytes included |
| Shelley pointer, overflowing field | < 9 (`decodePtrLenient`) | **no** — re-serialised as `Ptr 0 0 0` (or the wrapped value, see Gap 1) | yes |
| Byron | any | yes — raw buffer kept (`Address.hs:700-703`), whatever CBOR forms the Byron decoder tolerated | yes |

Consequence for a Java implementation: keep the TxBody's wire bytes for `TxId`; never recompute a TxId from re-serialised TxOuts. Separately, model the UTxO's address as the *normalised* `CompactAddr` shown above, because ledger-state serialisation (snapshots, `DecShareCBOR`) and `TxOut` re-encoding emit the normalised bytes.

## Byte layouts

All confirmed by reading the encoder (`putAddr`, `Address.hs:278-304`; `putAccountAddress`, `306-316`; `putPtr`, `347-351`) and decoder (`decodeAddrStateLenientT`, `643-675`; `decodeAccountAddressT`, `938-955`).

### Shelley `Addr` (payment address) header byte (`Address.hs:263-276`, `546-577`, table at `614-641`)

| Bit | Meaning | Source |
|---|---|---|
| 7 | Byron flag — only the exact byte `0x82` is Byron (`isByronAddress = (== headerByron)`, `550-551`); any other value with bit 7 set is rejected | `546-552`, `663-666` |
| 6 | `notBaseAddr`: 0 = base, 1 = pointer or enterprise | `266-267`, `575-576` |
| 5 | if bit6 = 0: stake credential is script; if bit6 = 1: enterprise (no stake ref) | `269-273`, `567-572` |
| 4 | payment credential is script | `275-276`, `563-564` |
| 3,2,1 | must be zero: `headerNonShelleyBits = 0b10000010 .|. 0b00001100 = 0x8E`; check `header .&. 0x8E == 0` | `554-555`, `663-666` |
| 0 | network: 1 = Mainnet, 0 = Testnet | `557-560` |

Valid Shelley `Addr` header values: exactly `{00,01,10,11,20,21,30,31,40,41,50,51,60,61,70,71}` (16). `0x82` routes to Byron. Everything else (including `0x02`, `0x04`, `0x08`, `0x80`, `0x81`, `0x83`-`0x8F`, `0xE0`-`0xF1`) is rejected by the `Addr` decoder.

Payload after the header byte:

| Shape (bit6, bit5) | Layout | Total length |
|---|---|---|
| base (0, x) | `hdr ‖ payCred[28] ‖ stakeCred[28]` | 57 |
| pointer (1, 0) | `hdr ‖ payCred[28] ‖ varint(slot) ‖ varint(txIx) ‖ varint(certIx)` | 32..40 under strict decoding (slot 1..5 bytes, txIx 1..3, certIx 1..3); unbounded under lenient decoding |
| enterprise (1, 1) | `hdr ‖ payCred[28]` | 29 |
| Byron (`0x82`) | entire buffer is Byron CBOR (below) | variable |

Credentials are raw 28-byte Blake2b-224 digests, no length prefix (`putCredential`, `327-330`; `decodeHash`, `747-767`, `hashLen = 28` via `ADDRHASH`).

### `AccountAddress` (reward account) (`Address.hs:889-955`)

`hdr ‖ cred[28]`, 29 bytes. `headerIsAccountAddress h = h .&. 0b11101110 == 0b11100000` (`931`): bits 7,6,5 = 111, bits 3,2,1 = 000, bit 4 = script, bit 0 = mainnet. Valid values exactly `{E0, E1, F0, F1}`. `ensureBufIsConsumed` is unconditional (`953`); there is no version gate anywhere in this decoder.

### Pointer field varint (`Address.hs:353-373` encode, `808-826` decode)

Base-128, 7 data bits per byte, **most-significant group first**, continuation bit (0x80) set on every byte except the last. Widths (strict decoder only, `832-872`): slot = Word32, at most 5 groups, first byte must satisfy `b0 & 0xF0 == 0x80` (4 + 7·4 = 32 bits); txIx and certIx = Word16, at most 3 groups, first byte must satisfy `b0 & 0xFC == 0x80` (2 + 7·2 = 16 bits). The first-byte check runs only when the maximum group count is reached (`d7last`), so 1- and 2-group (Word16) / 1..4-group (Word32) encodings are never range-checked and cannot overflow. Non-minimal encodings with leading `0x80` groups are accepted up to the group limit. Lenient decoder (`876-883`): unlimited groups into a `Word64` accumulator (see Gap 1).

Computed reference encodings (all reproduced here from the encoder definition):

```
0        -> 00
127      -> 7f
128      -> 81 00            (golden ptrHex "81000203" = slot 128, txIx 2, certIx 3)
300      -> 82 2c            (LEB128 would be ac 02 — discriminating vector)
16383    -> ff 7f
16384    -> 81 80 00
65535    -> 83 ff 7f         (max Word16, 3 groups, first byte & 0xFC == 0x80)
65536    -> 84 80 00         (rejected as Word16: "More than 16bits was supplied")
2^21     -> 81 80 80 00
2^32-1   -> 8f ff ff ff 7f   (max Word32)
```

### Byron `Address` wire form (`eras/byron/ledger/impl/src/Cardano/Chain/Common/Address.hs:156-166`, `CBOR.hs:106-140`)

```
82                                  ; array(2)
  d8 18                             ; tag 24
  58 <n>  (or 59 nnnn …)            ; bytes(n) = body
    83                              ; array(3)
      58 1c <28-byte addrRoot>      ; AddressHash = Blake2b-224(SHA3-256(cbor(Address')))
      a<k> { 1: bytes(cbor(HDAddressPayload)), 2: bytes(cbor(uint32 magic)) }   ; attributes map, each key optional
      <addrType>                    ; 00 = ATVerKey, 02 = ATRedeem (canonical Word8)
  <crc32>                           ; CBOR uint of crc32(body); minimal uint encoding, so 1..5 bytes
```

- CRC covers the **body bytes only** (the `83 …` array), not the tag-24/bytes wrapper — verified: `zlib.crc32(body) = 0x03F38741` for `Address0`, `0x159ACA79` for `Address3`; CRC over `d818 5846 ‖ body` gives `0x0036A6EA` (wrong).
- CRC polynomial: zlib / IEEE 802.3 CRC-32 (`Data.Digest.CRC32` from `digest`, `CBOR.hs:63`); confirmed by recomputation.
- Attribute map values are CBOR bytestrings wrapping a serialized payload: key 1 value = `58 22 58 20 <32 bytes>` (34-byte bytestring holding `bytes(32)`), key 2 value = `45 1a xx xx xx xx` (5-byte bytestring holding a bare `uint32`), see ADR-16 correction.
- Hash preimage `Address'` (`Address.hs:119-138`) is `[addrType, addrSpendingData, attributes]` = `83 00 82 00 58 40 <64-byte XPub> a1 01 58 22 58 20 <32-byte HD payload>` for `Address0`; canonical-only decode (`decodeListLenCanonical`, `136`). Recomputed root: `abeaaa8f95c4529bb494e648c2e8e3522713f466a9dec1f1decea1b7` — matches the golden. Single Blake2b-224 without the SHA3 step gives `1ddbaf1c…` (wrong), so the double hash is discriminating.

Golden `Address0` (80 bytes), fully checked: `82 d818 5846 83 581c abeaaa8f…decea1b7 a1 01 5822 5820 7447…356b 00 1a03f38741`.

### Hash widths

| 28 bytes (Blake2b-224, `ADDRHASH`, `Keys/Internal.hs:132`) | 32 bytes (Blake2b-256, `HASH`, `Hashes.hs:119`) |
|---|---|
| `KeyHash r` (all 11 roles, `Keys/Internal.hs:71-82,135`) | `TxId` (`TxIn.hs:64`) |
| `ScriptHash` (`Hashes.hs:169-170`) | `DataHash` (`Hashes.hs:144`), `TxAuxDataHash` (`222`) |
| Byron `AddressHash` (`AddressHash.hs`, `AbstractHash Blake2b_224`) | `ScriptIntegrityHash` (`Alonzo/TxBody.hs:125`), `AnchorDataHash` (`BaseTypes.hs:985-989`) |
| | `VRFVerKeyHash` (`Hashes.hs:196-197`), `HashHeader` (`380`) |
| | Byron `TxId`/`GenesisHash` (`eras/byron/crypto/src/Cardano/Crypto/Hashing.hs:261`, `Genesis/Hash.hs:17-19`) |
| | KES `VerKeyKES (Sum6KES … Blake2b_256)` |
| | `PoolMetadata.pmHash`: untyped `ByteArray` (`State/StakePool.hs:324`), any length on decode (`631-633`), `<= 32` enforced by POOL rule for `pv > (4,0)` |

Reference digests (recomputed): Blake2b-224("") = `836cc68931c2e4e3e838602eca1902591d216837bafddfe6f0c8cb07`; Blake2b-256("") = `0e5751c026e543b2e8ab2eb06099daa1d1e5df47778f7787faab45cdf12fe3a8`.

### Key / signature sizes

| Object | Size | Source |
|---|---|---|
| Ed25519 verkey / sig / serialized signkey (seed) | 32 / 64 / 32 | `cardano-base/cardano-crypto-class/src/Cardano/Crypto/DSIGN/Ed25519.hs:135-153` |
| VRF (PraosVRF, draft-03): pk / sk / seed / proof / output | 32 / 64 / 32 / 80 / 64 | `cardano-crypto-praos/cbits/vrf03/crypto_vrf_ietfdraft03.h:16-32` |
| VRF (PraosBatchCompat, draft-13, not used on chain): proof | 128 | `cbits/vrf13_batchcompat/crypto_vrf_ietfdraft13.h:19-21`, `PraosBatchCompat.hs:204` |
| KES `Sum6KES Ed25519 Blake2b_256` (mainnet): vk / sig / signkey | 32 / 448 / 608 | `KES/Sum.hs:196-205` (sig = 64 + 64·n; sk = 32 + 96·n) |
| KES `CompactSum6KES` (unused on chain): vk / sig | 32 / 288 | `KES/CompactSum.hs:228-236` + `CompactSingle.hs:118` (sig = 96 + 32·n) |

## Ed25519 acceptance semantics

Established from source:

1. **Which library.** `cardano-base/flake.lock:767-781` pins `input-output-hk/libsodium` at `dbb48cce5429cb6585c9034f002568964f1ce567` (input `sodium`, consumed by `iohk-nix` at line 536). The `cardano-node` checkout in this workspace pins the **same** rev (`cardano-node/flake.lock:1610-1618`), so this is the library the node binary links. Its source is `/nix/store/5w6fpxr52xi3a61zy334p6j2zh9ngjbp-source`: `configure.ac:2` = `AC_INIT([libsodium],[1.0.18]`, `ChangeLog` head = "Version 1.0.18", plus `src/libsodium/crypto_vrf/{ietfdraft03,ietfdraft13}` added in `src/libsodium/Makefile.am:87-95`. The derivation (`libsodium-vrf-dbb48cc.drv`) builds with `configureFlags = --enable-static`, no `CFLAGS`, no patches.

2. **Which function.** Haskell `verifyDSIGN` (`Ed25519.hs:210-221`) -> `c_crypto_sign_ed25519_verify_detached` (`Libsodium/C.hs:195-200`) -> `crypto_sign_ed25519_verify_detached` -> `_crypto_sign_ed25519_verify_detached(…, prehashed = 0)` (`src/libsodium/crypto_sign/ed25519/ref10/open.c:13-64`). Result is `res == 0` ⇒ accept.

3. **Acceptance criteria (non-`ED25519_COMPAT` branch; `ED25519_COMPAT` is not defined anywhere in `configure.ac`, the private headers, or the derivation).** In order, `open.c:31-54`:
   - reject if `S` (sig[32..64]) is not canonical, i.e. `S >= L` (`sc25519_is_canonical`, `crypto_core/ed25519/ref10/ed25519_ref10.c:2646`);
   - reject if `R` (sig[0..32]) is in the small-order blacklist (`ge25519_has_small_order`, `1214`: the 8-torsion points and their non-canonical aliases);
   - reject if the public key encoding is non-canonical (y >= p) (`ge25519_is_canonical`, `1197`) or the public key is small-order;
   - reject if `A` does not decode as a curve point (`ge25519_frombytes_negate_vartime`, `373`);
   - `h = SHA-512(R ‖ A ‖ M) mod L`; compute `R' = [S]B − [h]A` with `ge25519_double_scalarmult_vartime`, encode, and require **byte equality** `R' == R` (`crypto_verify_32`), i.e. an unbatched, **non-cofactored** check; a non-canonically-encoded `R` fails because the recomputed encoding is canonical.
   This is exactly upstream libsodium's post-1.0.16 strict profile. It is **not** fork-specific; the catalogue's "fork-specific semantics" premise is refuted on substance while its pinned-fork fact stands.

4. **What this means for Java.** A stock Ed25519 library is acceptable **iff** it implements all of: canonical-S rejection, small-order R and A rejection, canonical-A-encoding rejection, and the non-cofactored equation with byte comparison of R. RFC 8032-only implementations (e.g. `java.security` `Ed25519` in JDK 15+, BouncyCastle's default) reject `S >= L` but generally **accept** small-order `R`/`A`, so they are laxer than the reference on those inputs; they must be wrapped with explicit small-order and canonical-encoding checks, or the "Taming the many EdDSAs" (Chalkias et al.) libsodium-profile vectors must be used to prove equivalence.

Remaining unknown (UNVERIFIABLE here): whether `open.c` and `ed25519_ref10.c` in the fork are byte-identical to upstream 1.0.18 (no upstream 1.0.18 tarball is in the nix store to diff; only 1.0.20 outputs exist). The code read is the well-known upstream logic and the fork's changes are confined to `crypto_vrf`, but a `diff` against the upstream 1.0.18 tarball is the evidence that would close this.

The modified `cardano-base/flake.lock` in this checkout: 56 insertions / 21 deletions, all in `hackage-for-stackage`, `haskell.nix`, `hls*`, `iserv-proxy` and related tool inputs; it does **not** touch the `sodium` input (`git diff flake.lock | grep -c '"sodium"'` = 0). `flake.nix` differs only by commenting out `ghcid = "0.8.9"`. So the pinned libsodium for this review is unambiguously `dbb48cce…`.

## Corrections

| ID | Catalogue claim | Actual truth | `file:line` | Exact replacement text |
|---|---|---|---|---|
| ADR-04 | Tiers keyed on "PV" as if the on-chain protocol version; junk tolerance described for all addresses | The gate is the **decoder version**, which consensus sets to `eraProtVerLow @era` for every block/tx of an era (`eraDecoder`), so it is per era: Shelley 2, Allegra 3, Mary 4, Alonzo 5 (all < 7, fully lenient), Babbage 7 (ptr-lenient, no junk), Conway 9, Dijkstra 12 (strict). A Babbage block at on-chain PV 8 still decodes with version 7. Trailing junk is **never** tolerated for Byron addresses because `decodeBootstrapAddress` runs `decodeFull'` over the entire buffer; the reference test excludes Byron from the junk case. | `cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/Core/Era.hs:259-260`; `ouroboros-consensus/ouroboros-consensus-cardano/src/shelley/Ouroboros/Consensus/Shelley/Ledger/Block.hs:322-329`; `libs/cardano-ledger-core/internal/Cardano/Ledger/Internal/Definition/Era.hs:92-141`; `Address.hs:700-703`; `AddressSpec.hs:144-145` | Replace "PV<7 / PV 7-8 / PV>=9" with "decoder version < 7 (Shelley, Allegra, Mary, Alonzo) / 7-8 (Babbage) / >= 9 (Conway, Dijkstra); the decoder version is `eraProtVerLow` of the block's era, not the current protocol-parameter version". Add: "Junk tolerance applies only to Shelley-shaped addresses; a Byron address followed by any extra byte fails at every version (`Address.hs:700-703`)." Replace the paraphrased test quote with the real order: lines 149-160 (>= 7 must fail) and 163-170 (<= 6 must succeed). Name the tier functions: `fromCborBackwardsBothAddr` (495-503) → `decodeAddrStateLenientT True True`; `fromCborRigorousBothAddr True` (479-488) → `… True False`; `fromCborRigorousBothAddr False` → `… False False`; pointer paths `decodePtrLenient` (780-789) vs `decodePtr` (769-778); junk check `ensureBufIsConsumed` (678-692) gated at 672-673. |
| ADR-14 | "recomputes `crc32 body` over the tag-24-wrapped inner bytes"; polynomial UNVERIFIED | CRC is over `body = Plain.serialize x`, the inner `83 …` array **without** the tag-24/bytes wrapper; on decode `decodeUnknownCborDataItem` strips the wrapper before `crc32 body`. Polynomial is zlib/IEEE CRC-32 — verified: `crc32(inner 70 bytes of Address0) = 0x03F38741`, `crc32(inner 77 bytes of Address3) = 0x159ACA79`; over the wrapped bytes it is `0x0036A6EA`. | `eras/byron/ledger/impl/src/Cardano/Chain/Common/CBOR.hs:106-109,125-140,63,97-98`; `libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding.hs:239-240` | "`decodeCrcProtected` recomputes `crc32` over the inner serialized 3-tuple (the bytes inside the tag-24 bytestring, e.g. the 70 bytes `83 581c … 00` of `Address0`), never over the wrapper. The CRC is the zlib/IEEE 802.3 CRC-32 (reflected polynomial `0xEDB88320`, init and xor-out `0xFFFFFFFF`), confirmed against `Address0` (`0x03F38741`) and `Address3` (`0x159ACA79`). The CRC is encoded as a minimal CBOR uint, so it occupies 1-5 bytes." Remove the UNVERIFIED marker. |
| ADR-16 | Address3's attribute-2 payload is `0x1a0098414d` | 9973261 = `0x982E0D`; the golden holds `02 45 1a 00 98 2e 0d` — key 2, a 5-byte CBOR bytestring wrapping `uint32(9973261)`. `0x98414D` is 9978189. Address4 likewise holds `02 45 1a 00 a9 8d e7` (= 11111911). | `eras/byron/ledger/impl/golden/cbor/common/Address3` (bytes 0x47-0x4D), `Address4`; `testlib/Test/Cardano/Chain/Common/Example.hs:74,79` | "`Address3`'s key-2 entry is `02 45 1a00982e0d`: the map value is a CBOR bytestring (`45`) whose content is the bare canonical `uint32(9973261) = 1a00982e0d` — not the tagged-list `82 01 1a00982e0d` form used by the standalone `NetworkMagic` codec." |
| ADR-19 | Byron checks at `Validation.hs:97-99, 283-296` | Tx-level check is at `249-250` (`validateTx`), address-level at `288-289` inside `validateTxOutNM` (`281-296`); lines 90-105 are the `TxValidationError` type. Shelley check at `Utxo.hs:551-565` (`> 64` at 562) is also invoked by Allegra, Alonzo, Babbage and Dijkstra UTXO rules (Mary/Conway inherit). | `eras/byron/ledger/impl/src/Cardano/Chain/UTxO/Validation.hs:249-250,281-296`; `eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Utxo.hs:551-565`; `eras/{allegra,alonzo,babbage,dijkstra}/impl/src/Cardano/Ledger/*/Rules/Utxo.hs` | Replace the citations with the lines above and add: "Byron accepts unknown-attribute length <= 127; Shelley+ accepts (HD payload + unknown attrs) <= 64; both checks are unconditional within their era." |
| ADR-22 | Blake2b-256("") = `0e5751c026e543b2e8ab2eb06099daa1d1e5df47778f7787faab45cdf12fe3a` | The value has 63 hex digits; the correct 32-byte digest ends in `…12fe3a8`. | recomputed with `hashlib.blake2b(b"", digest_size=32)` | `0e5751c026e543b2e8ab2eb06099daa1d1e5df47778f7787faab45cdf12fe3a8` |
| ADR-31 | Byron TxId is "a 32-byte Blake2b-256/SHA3-based Byron tx hash" | Byron `TxId = Hash Tx = AbstractHash Blake2b_256`, computed over the transaction's original bytes (`hashDecoded`) — a single Blake2b-256, no SHA3 anywhere. | `eras/byron/crypto/src/Cardano/Crypto/Hashing.hs:261,264-269` | "Byron TxIds are a single Blake2b-256 over the tx's original CBOR bytes (`Hashing.hs:261,268-269`); the SHA3-256 step exists only in `AddressHash` (ADR-17)." |
| ADR-33 | Non-canonical-S / small-order handling is "fork-specific", boundary UNVERIFIED, "would require reading the pinned fork's C source (not vendored)" | Source is in the nix store and was read: the fork is upstream 1.0.18 + `crypto_vrf`; the verifier is the upstream strict one (criteria listed in the Ed25519 section). | `/nix/store/5w6fpxr52xi3a61zy334p6j2zh9ngjbp-source/src/libsodium/crypto_sign/ed25519/ref10/open.c:26-54`; `crypto_core/ed25519/ref10/ed25519_ref10.c:1197,1214,2646`; `configure.ac:2` | Replace the trap and vector paragraphs with: "Accept iff: S < L; R and A not small-order (libsodium blacklist); A canonically encoded; A on curve; encode([S]B − [h]A) == R byte-for-byte (non-cofactored). This equals upstream libsodium >= 1.0.16 strict mode; any Java library must be shown equivalent on the Chalkias et al. libsodium-profile vectors, in particular it must reject small-order R and A, which RFC 8032-only verifiers accept." |
| ADR-35 | "era/protocol-version-dependent (selection logic lives in ouroboros-consensus)"; trap: "fail to parse blocks from whichever era uses the OTHER variant" | There is no selection. `StandardCrypto` fixes `VRF = PraosVRF` (draft-03, 80-byte proof) and consensus instantiates every Shelley-based era with `StandardCrypto`; `PraosBatchCompatVRF` has no non-test use in cardano-ledger or ouroboros-consensus. | `cardano-ledger/libs/cardano-protocol/src/Cardano/Protocol/Crypto.hs:44-48`; `ouroboros-consensus/ouroboros-consensus-cardano/src/ouroboros-consensus-cardano/Ouroboros/Consensus/Cardano.hs:42-45` | "Applies to: all eras, always `PraosVRF` (IETF draft-03, 80-byte proof, 64-byte output). `PraosBatchCompatVRF` (draft-13, 128-byte proof) is shipped and tested but is not used on chain; the pinned fork rev `dbb48cce` contains both `ietfdraft03` and `ietfdraft13` C sources (`Makefile.am:87-95`). The naive trap is implementing draft-13 (or accepting 128-byte proofs) rather than draft-03." |
| ADR-37 | "CompactSum6KES sig=256B, CompactSum7KES sig=288B"; mainnet variant UNVERIFIED | The compact base case is `CompactSingleKES` whose signature is `SizeSigDSIGN + SizeVerKeyDSIGN = 96`, so CompactSum_n = 96 + 32·n: CompactSum6 = **288**, CompactSum7 = **320**. Sum sizes (448/512) are right. Mainnet uses `Sum6KES Ed25519DSIGN Blake2b_256` (448-byte signatures); CompactSum is unused on chain. | `cardano-base/cardano-crypto-class/src/Cardano/Crypto/KES/CompactSingle.hs:118`; `CompactSum.hs:113-134,228-236`; `Sum.hs:79-100,196-205`; `cardano-ledger/libs/cardano-protocol/src/Cardano/Protocol/Crypto.hs:47` | "Sum_n signature = 64·(n+1) bytes (Sum6 = 448, Sum7 = 512); CompactSum_n signature = 96 + 32·n bytes (CompactSum6 = 288, CompactSum7 = 320); sign-key = 32 + 96·n for both (Sum6 = 608). Mainnet: `Sum6KES Ed25519DSIGN Blake2b_256` (`Crypto.hs:47`), 64 periods, `maxKESEvolutions` = 62." |

Minor line-reference tidy-ups (no factual change): ADR-01 table is at `Address.hs:614-641`; ADR-13 "third byte pair after `82`" should read "the two bytes immediately after `82` are `d818`, followed by `5846`"; ADR-24 instances are at `Hashes.hs:354,358,362`; ADR-27 instance at `Tx.hs:391-395`; ADR-32 at `MemoBytes/Internal.hs:183-187`; ADR-47 at `Credential.hs:319-344`; ADR-20's "wait:" sentence should simply say "key 1 (HD payload) present, key 2 absent".

## Refutations

**ADR-38 — KES `assert` makes the reference laxer than an explicit bound.** The factual half is right: `assert (t == 0)` at `cardano-base/cardano-crypto-class/src/Cardano/Crypto/KES/Single.hs:93` (also `123`, `151`; import at `44`) is compiled out because nothing in `cardano-crypto-class.cabal:37-44` or `cabal.project` passes `-fno-ignore-asserts` or `-O0`, and cabal's default `-O1` implies `-fignore-asserts`. The conclusion is wrong: the period handed to `verifyKES` is bounded before KES is reached, in both protocol implementations:

- `ouroboros-consensus/ouroboros-consensus-protocol/src/ouroboros-consensus-protocol/Ouroboros/Consensus/Protocol/Praos.hs:636-640`: `c0 <= kp ?! KESBeforeStartOCERT`, `kp_ < c0_ + praosMaxKESEvo ?! KESAfterEndOCERT`, then `t = kp_ - c0_` and `KES.verifySignedKES () vk_hot t …`.
- `cardano-ledger/libs/cardano-protocol-tpraos/src/Cardano/Protocol/TPraos/Rules/OCert.hs:86-93`: identical checks, `verifySignedKES () vk_hot t bhb sigma`.

With mainnet `maxKESEvolutions = 62` (`cardano-node/configuration/cardano/mainnet-shelley-genesis.json:66`) and `Sum6KES` total periods = 64, `t ∈ [0, 61]` always. There is no on-chain input for which a bounds-checking reimplementation rejects something the reference accepts. For completeness: with the assert stripped, `SumKES.verifyKES` (`Sum.hs:182-188`) routes any `t >= 2^depth` to the rightmost leaf, i.e. verifies as period `2^depth − 1`; a Java implementation should instead enforce the OCERT bounds and reject `t >= totalPeriods`. Re-grade to INTEROP.

**ADR-33 (premise only).** The "fork-specific acceptance semantics" premise is refuted by the source (see the Ed25519 section); the finding survives with corrected content because the strict-profile requirement is real and consensus-critical.

**ADR-35 (premise only).** The "era-dependent VRF variant" premise is refuted (see Corrections); the size/algorithm finding survives.

## Severity re-grades

| ID | Current | Correct | Why |
|---|---|---|---|
| ADR-06 | VALIDITY | CONSENSUS-CRITICAL | Decides whether a Conway+ TxOut decodes; a block with an overlong-but-in-range pointer is valid for the reference and must be valid for the reimplementation. |
| ADR-13 | VALIDITY | CONSENSUS-CRITICAL | A Byron address that fails to decode makes the enclosing block invalid; same class as ADR-15/17 which are already CONSENSUS-CRITICAL. |
| ADR-14 | VALIDITY | CONSENSUS-CRITICAL | Same reasoning as ADR-13; CRC mismatch is a hard decode failure inside block validation. |
| ADR-19 | VALIDITY | CONSENSUS-CRITICAL | It is a UTXO-rule predicate that decides block validity, like ADR-41/43. |
| ADR-30 | VALIDITY | CONSENSUS-CRITICAL | PV-gated POOL-rule predicate; wrong gate = wrong block validity during replay, exactly like ADR-43. |
| ADR-42 | VALIDITY | CONSENSUS-CRITICAL | Same UTXO-rule class as ADR-41 (currently CONSENSUS-CRITICAL); grade them together. |
| ADR-11 | VALIDITY | INTEROP | Internal invariant of an in-memory cache type; no wire or validity effect. |
| ADR-38 | CONSENSUS-CRITICAL / VALIDITY | INTEROP | Refuted in substance (see above). |
| ADR-16 | INTEROP | VALIDITY | Decoding a testnet Byron address wrongly changes `getNetwork`, which feeds `WrongNetwork` (ADR-41). |

## Duplicates

- **ADR-45 into ADR-44.** ADR-45 has no behaviour of its own; it is the contrast sentence for ADR-44. Keep ADR-44, fold the `byron.cddl:34,56` citation into its Evidence.
- **ADR-07's test vector into ADR-08.** ADR-07's only vector (`TxIx 70000` -> whole `Ptr` reset) is ADR-08's behaviour. Keep ADR-07 for the widths (`BaseTypes.hs:925,954`, `Credential.hs:231-233`) and point its vector at ADR-08.
- ADR-24 and ADR-25 share a test vector but make different claims (no domain tag vs. exact wire bytes); keep both.
- ADR-12 and ADR-20 are reference-data entries consumed by others; keep both, they are correctly labelled INTEROP.

## Vector quality

Discriminating "malformed but accepted" and "malformed and rejected" vectors are present and correct: ADR-04 (junk accepted at decoder version <= 6, rejected at >= 7, `AddressSpec.hs:137-170`), ADR-06 (`80 80 02` accepted, `80 80 80 02` rejected), ADR-08 (clamp), ADR-01/02/10 header rejects. Improvements:

| ID | Problem | Improved vector |
|---|---|---|
| ADR-03/04 | The strict-reject side has no concrete bytes | Use the repo's own: `addressWithExtraneousBytes` (`AddressSpec.hs:289-297`), a 68-byte mainnet base address (`01aa5c…`) with 11 extra bytes; `decodeAddr` must return `Nothing` (`AddressSpec.hs:98-99`), while CBOR-decoding it as `CompactAddr` at version 6 must succeed and yield the 57-byte prefix. |
| ADR-05 | `81000203` only distinguishes byte order at value 128 | Add slot = 300 -> `82 2c` (LEB128 gives `ac 02`), txIx = 16384 -> `81 80 00`, slot = 2^32−1 -> `8f ff ff ff 7f`. |
| ADR-06 | No Word32 case, no boundary case | txIx `83 ff 7f` (65535) accepted; `84 80 00` (65536) rejected "More than 16bits"; slot `8f ff ff ff 7f` accepted; `90 80 80 80 00` (2^32) rejected "More than 32bits"; slot `80 80 80 80 80 05` (6 groups) rejected "too many bytes". |
| ADR-08 | Only the clamp case | Add the wraparound case from Gap 1: slot varint of 11 bytes `81 80 80 80 80 80 80 80 80 80 00` (= 2^70) followed by `02 03` decodes leniently to `Ptr (SlotNo32 0) (TxIx 2) (CertIx 3)`, **not** to `Ptr 0 0 0` and not rejected. |
| ADR-10 | Fine; add the existing property | `propDeserializeAccountAddressErrors` (`AddressSpec.hs:261-287`) flips bits {1,2,3,5,6,7} and appends/drops bytes; all must fail. |
| ADR-15 | Only Address0/Address3 | Add `Address1` (attributes `a0`: mainnet, no HD path, 43 bytes total) and `Address4` (`a1 02 45 1a00a98de7`: testnet 11111911, no HD path). |
| ADR-16 | Wrong hex | `02 45 1a00982e0d` (see Corrections). |
| ADR-19 | Only the 65-byte reject | Add 64 bytes -> accepted (Shelley+), and Byron: 127 -> accepted, 128 -> rejected. |
| ADR-22 | Truncated digest | See Corrections. |
| ADR-26 | "any known pubkey" is not a vector | Blake2b-224 of the golden's 32-byte input `31613261336134613561366137613861` (ASCII of hex "1a2a3a4a5a6a7a8a") = `8a4d111f71a79169c50bcbc27e1e20b6e13e87ff8f33edc3cab419d4` (`Golden/Address.hs:141,189`, recomputed). Independent real-key vector: pubkey of the all-zero seed `3b6a27bcceb6a42d62a3a8d02a6f0d73653215771de243a63ac048a18b59da29` -> KeyHash `cb9358529df4729c3246a2a033cb9821abbfd16de4888005904abc41` (computed here, not in any repo golden). |
| ADR-28 | No bytes | PlutusV1 LangDepView tag = `41 00` (bytestring wrapping `00`); PlutusV2 tag = `01`. |
| ADR-30 | "PV 4.1" never existed on mainnet | Use `ProtVer 4 0` accept vs `ProtVer 5 0` reject, and the boundary 32 accept / 33 reject. |
| ADR-36 | No bytes | Blake2b-256(`00`×32 ‖ `01`×32) = `037f2da1eddaee436a85dccc072245e47bc40f159a9c435e2751299636b1ef03`; swapping the halves must give a different digest. |
| ADR-38 | "UNVERIFIED without building" | Replace with the OCERT bound vectors: `kp = c0 + 61` accepted, `kp = c0 + 62` rejected with `KESAfterEndOCERT`, `kp = c0 − 1` rejected with `KESBeforeStartOCERT` (`Praos.hs:636-637`). |

## Missing golden data

All claimed paths exist and contain what is claimed, with two exceptions:

| Claimed path | Status |
|---|---|
| `eras/byron/ledger/impl/golden/cbor/common/Address0..Address4`, `AddrSpendingData_{VerKey,Redeem}`, `AddrType_{R,VK}` | exist; `Address0` == `Address`; contents verified (CRC, root, magic) |
| `eras/shelley/test-suite/test/Test/Cardano/Ledger/Shelley/Serialisation/Golden/Address.hs` | exists, 223 lines; hexes at 56-104 and 132-185 as quoted; key hashes recomputed |
| `libs/cardano-ledger-core/test/Test/Cardano/Ledger/AddressSpec.hs:137-170` (`propDecompactAddrWithJunk`) | exists; catalogue's quotation is paraphrased and reordered (real order: 149-160 then 163-170) |
| `cardano-base/cardano-crypto-tests/test_vectors/vrf_ver03_*`, `vrf_ver13_*` | 14 files exist; `standard_10` contents match the quoted sk/pk/pi/beta |
| `eras/conway/impl/golden/tx.cbor`, `eras/alonzo/impl/golden/tx.cbor`, `translations.cbor` | exist |
| `eras/alonzo/test-suite/golden/hex-block-node-issue-4228.cbor` | exists (139,322 bytes) |
| `libs/cardano-ledger-binary/testlib/Test/Cardano/Ledger/Binary/Golden.hs`, `Plain/Golden.hs` | exist |
| **`eras/shelley/impl/golden/translations.cbor`** (ADR-31) | **does not exist**; only `eras/alonzo/impl/golden/` and `eras/conway/impl/golden/` have `translations.cbor`. Drop the citation. |
| **A recorded TxId for `eras/conway/impl/golden/tx.cbor`** (ADR-25 "compare against the golden TxId recorded alongside it") | **none exists**. The file is produced by `cborAnnGoldenSpec … "golden/tx.cbor" (eraProtVerLow @era) (exampleTx @era)` (`libs/cardano-ledger-core/testlib/Test/Cardano/Ledger/Era.hs:164-168`) and no test asserts its id. Its two vkey witnesses (keys `8a88e3dd…` and `3b6a27bc…`, the latter is the all-zero-seed key) do **not** verify over `b5380ee4…` (checked with a self-tested pure-Python Ed25519), because `exampleShelleyBasedTx` signs the base body (`eras/shelley/impl/testlib/Test/Cardano/Ledger/Shelley/Examples.hs:374`) and `exampleConwayTx` then mutates the body (`eras/conway/impl/testlib/Test/Cardano/Ledger/Conway/Examples.hs:116-121`, e.g. `feeTxBodyL .~ Coin 3`). So the golden is a serialization vector, not a validly witnessed transaction; `b5380ee4e37f4a0099113855696b2c4f883a9cf66325b8b0e1df9487c965bd65` is its id by definition (`Core.hs:667`, `MemoBytes/Internal.hs:302-304`), confirmed by recomputation over bytes `[1, 5911)`. The catalogue should say so rather than promise a recorded id. |

## Gaps

1. **Lenient varint accumulator wraps modulo 2^64.** `decode7BitVarLength` (`Address.hs:819-825`) does `acc shiftL 7 .|. …` on the accumulator type; `decodeVariableLengthWord64` (`876-883`) loops with `fix` for any number of groups. For more than 10 groups the `Word64` silently discards high bits, so an absurd encoding such as `81 80 80 80 80 80 80 80 80 80 00` (2^70) decodes to slot **0** and `mkPtrNormalized` then sees an in-range value and keeps the other two fields. Risk: a Java decoder using `BigInteger`/`long`-overflow detection would produce `Ptr 0 0 0` or reject; the reference produces `Ptr 0 txIx certIx`. Applies wherever `decodePtrLenient` runs (decoder version < 9 and `decompactAddr`). Not covered by the catalogue.

2. **Byron addresses accept non-canonical outer CBOR.** Only `Address'` (the hash preimage) is decoded canonically (`Common/Address.hs:131-138`). The wrapper uses `enforceSize` = plain `decodeListLen` (`libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/Decoder.hs:1353-1354`), `decodeBytes`, and `decCBOR @Word32` for the CRC, all of which accept non-minimal length/int encodings (e.g. `98 02` for array(2), `59 00 46` for bytes(70)). Such an address is accepted and its raw bytes are retained in `CompactAddr` (`Address.hs:700-703`). Risk: a canonical-only Java CBOR parser rejects addresses the reference accepts. Not verified empirically; verifiable by feeding `98 02 d818 5846 … ` to `decodeAddr`.

3. **`isBootstrapCompactAddr` tests only bit 7** (`Address.hs:972-973`) and `isPayCredScriptCompactAddr` only bit 4 (`967-969`). Safe on validated `CompactAddr`, but a reimplementation that classifies compact bytes must not treat these as decoders: `0x80`-prefixed bytes are not Byron addresses.

4. **Ledger-state `TxOut` decoding is version-independent and fully lenient.** `DecShareCBOR (BabbageTxOut era)` uses `decodeBabbageTxOut fromCborBackwardsBothAddr` (`eras/babbage/impl/src/Cardano/Ledger/Babbage/TxOut.hs:520-531`) for non-MemPack encodings, regardless of decoder version. Only matters for consuming reference snapshots/state; not chain data.

5. **`Ptr` inside ledger state has its own PV-9 gate.** The catalogue left the `DecCBORGroup Ptr` call site UNVERIFIED (ADR-08). It is `Map Ptr (Credential Staking)` in `ShelleyAccounts` (`eras/shelley/impl/src/Cardano/Ledger/Shelley/State/Account.hs:96`) and `sisPtrStake` (`State/Stake.hs:59`) — state serialization, gated at `Credential.hs:360-364` on decoder version 9. Same threshold as the address path; low risk, but state-format consumers must know.

6. **Testnet Byron address on mainnet.** A Byron address carrying key 2 decodes as `NetworkTestnet` and `getNetwork` returns `Testnet` (`Address.hs:173-178`), which `validateWrongNetwork` (`Shelley/Rules/Utxo.hs:481-492`) rejects on mainnet, and `validateTxOutNM` (`Byron Validation.hs:293`) rejected in the Byron era. The catalogue never states that the Byron network discriminator feeds ADR-41; add a cross-reference.

7. **`AccountAddress` never had leniency, but its container might.** Withdrawal keys are decoded through `Map AccountAddress Coin` (`Address.hs:980-982`); duplicate-key and ordering rules of the map decoder are outside this catalogue and should be covered by the CBOR catalogue (01).

8. **ADR-29's two Anchor decoders are wire-identical.** `decodeAnchor = decodeRecordNamed "Anchor" (const 2) (Anchor <$> decCBOR <*> decCBOR)` vs `decode (RecD Anchor <! From <! From)` (`BaseTypes.hs:1003-1011`) — both fixed 2-element records. Likewise ADR-47: `Summands` is implemented as `decodeRecordSum` (`Coders.hs:479,514`), the same function `decodeCredential` calls (`Decoder.hs:660-665`), so the PV-12 gates in both findings are refactors with no acceptance-set change. The catalogue's UNVERIFIED markers on both can be removed.

9. **ADR-12's "real key material" is ASCII.** `paymentKey = keyBlake2b224 (B16.encode "1a2a3a4a5a6a7a8a")` (`Golden/Address.hs:189`): the 32-byte "verification key" is the ASCII string `31613261…3861`, not an Ed25519 point. The vectors are still exact (recomputed), but do not use them as evidence of a key -> hash pipeline with real keys; use the zero-seed vector in the Vector quality table for that.
