# Conformance edge cases: addresses, credentials, hashes, key/signature encodings

Cataloguing behaviours a from-scratch reimplementation (cardano-bean, Java) of Cardano
address/credential/hash/key encoding would get wrong. Scope: cardano-ledger address,
credential, and hash code (Shelley + Byron), and cardano-base cardano-crypto-class
(Ed25519/DSIGN, Praos VRF, KES). All source repos read-only; nothing modified.

Method: read `Address.hs` (999 lines) and `Credential.hs`/`BaseTypes.hs` in full for the
Shelley address/pointer/reward-account code; read the Byron address CBOR/CRC/hash code in
`eras/byron/ledger/impl`; read `Hashes.hs`/`SafeHash`/`MemoBytes` and the `TxId`/`hashAnnotated`
chain; read `cardano-crypto-class`/`cardano-crypto-praos` DSIGN/VRF/KES implementations and their
pinned libsodium forks; grepped for NOTE/WARNING/HACK/lenient/permissive/historical/pvMajor across
scope; cross-checked against CDDL specs, CHANGELOG.md/changelog.d, and golden test-vector files.

Findings are grouped by sub-area: (1) Shelley address header/decoder/pointer/CompactAddr/reward
account, (2) Byron/bootstrap address CBOR+CRC+hash, (3) hash types and SafeHash preimages
(including TxId), (4) Ed25519/VRF/KES cryptography, (5) bech32/base58/Network/CDDL context,
(6) findings added from the review's gap analysis.

56 findings total (ADR-01 .. ADR-56). Every finding cites a real file:line opened directly;
anything not independently confirmed is marked **UNVERIFIED** at the point of the claim.

**Review status.** ADR-01 .. ADR-47 were adversarially re-checked on 2026-09-03 against
`cardano-ledger` `a8202cd7f3`, `cardano-base` `5d20803c`, and `ouroboros-consensus` `0ce94ef21`
(`conformance/reviews/review-07-address.md`). Every finding now carries a `**Verified**` bullet:

| Stamp | Count | IDs |
|---|---|---|
| CONFIRMED | 36 | ADR-01, 02, 03, 05, 06, 07, 08, 09, 10, 11, 12, 13, 15, 17, 18, 20, 21, 23, 24, 25, 26, 27, 28, 29, 30, 32, 34, 36, 39, 40, 41, 42, 43, 44, 46, 47 |
| CORRECTED | 9 | ADR-04, 14, 16, 19, 22, 31, 33, 35, 37 |
| REFUTED | 2 | ADR-38 (the trap does not exist in the deployed system), ADR-45 (duplicate, folded into ADR-44) |
| NEW | 9 | ADR-48 .. ADR-56, from the review's gap analysis |

Severities were re-graded for nine findings: ADR-06, 13, 14, 19, 30 and 42 up to
CONSENSUS-CRITICAL; ADR-11 down to INTEROP; ADR-16 up to VALIDITY; ADR-38 to REFUTED.
IDs are stable — nothing was renumbered or reordered.

## 1. Shelley address header, decoder leniency, pointer encoding, CompactAddr, reward account

### ADR-01: Full Shelley address header byte table — 16 valid non-Byron/non-account values; bits 1-3 of the low nibble MUST be zero (not "reserved for future networks" as CDDL prose implies)
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the 16 valid header bytes are the acceptance set; reading bits 1–3 as a network-id field accepts addresses the reference rejects
- **Applies to**: all Shelley-onward eras
- **Behaviour**: In-source ASCII table (`cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/Address.hs:609-642`) documents the full 8-bit header layout. Bit meanings, confirmed by code: bit7 = Byron flag (only ever 0 for Shelley addresses reaching this branch), bit6 = `notBaseAddr` (0=base, 1=pointer/enterprise), bit5 = `isEnterpriseAddr`/`stakeCredIsScript` (context-dependent), bit4 = `payCredIsScript`, bit0 = network id (`headerNetworkId header = if header `testBit` 0 then Mainnet else Testnet`, `Address.hs:557-561`). Critically, bits 1-3 are validated to be exactly ZERO for any address not exactly matching the Byron header: `headerNonShelleyBits = headerByron .|. 0b00001100` (`Address.hs:554-555`) = `0x82 | 0x0C = 0x8E` = bits 7,3,2,1. The check `unless (header .&. headerNonShelleyBits == 0) $ failDecoding "Shelley Address" "Invalid header..."` (`Address.hs:663-666`) REJECTS any header with bit7 set (unless exactly Byron's 0x82) or bits 3/2/1 set. This means only 16 header-byte values are valid Shelley (non-Byron, non-reward) addresses: `{0x00,0x01,0x10,0x11,0x20,0x21,0x30,0x31,0x40,0x41,0x50,0x51,0x60,0x61,0x70,0x71}` — exactly matching the golden test hex prefixes (`"00"`,`"10"`,`"20"`,`"30"`,`"40"`,`"50"`,`"60"`,`"70"` for Testnet in `eras/shelley/test-suite/test/Test/Cardano/Ledger/Shelley/Serialisation/Golden/Address.hs:56-94`).
- **Naive-implementation trap**: A reimplementer following the CIP-19-style CDDL comment ("bits 3-0: network id", suggesting a 4-bit field reserved for future network IDs beyond mainnet/testnet) might accept any nibble value 0-15 as a valid "network id" and merely warn or default on unrecognized values (2-15) — the reference decoder does the OPPOSITE: it hard-REJECTS any header where bits 1-3 are nonzero, treating the "reserved" bits as must-be-zero, not "any value, unknown network." Header `0x02` (network id nibble = 2, i.e. "future network") is INVALID, not merely unrecognized.
- **Evidence**: `cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/Address.hs:554-561,663-666`
  ```haskell
  headerNonShelleyBits :: Header
  headerNonShelleyBits = headerByron .|. 0b00001100

  headerNetworkId :: Header -> Network
  headerNetworkId header
    | header `testBit` 0 = Mainnet
    | otherwise = Testnet
  ```
  ```haskell
  unless (header .&. headerNonShelleyBits == 0)
    $ failDecoding "Shelley Address"
    $ "Invalid header. Unused bits are not suppose to be set: " <> show header
  ```
- **Consequence if wrong**: Accepting an address header the reference node rejects (e.g. `0x02`, `0x04`, `0x08`) -> a reimplementation would accept a chain byte sequence a reference node would reject as an invalid block, or vice versa if the reimplementer instead rejects some of the 16 genuinely-valid headers.
- **Test vector**: `0x00 || <28-byte keyhash> || <28-byte keyhash>` must be ACCEPTED as `Addr Testnet (KeyHashObj ...) (StakeRefBase (KeyHashObj ...))`. `0x02 || <28-byte keyhash> || <28-byte keyhash>` (same payload, header with bit1 set) must be REJECTED. Ground truth: `eras/shelley/test-suite/test/Test/Cardano/Ledger/Shelley/Serialisation/Golden/Address.hs:56-105` for the accept cases; the reject case is derivable directly from the `headerNonShelleyBits` mask.
- **Existing golden data**: `cardano-ledger/eras/shelley/test-suite/test/Test/Cardano/Ledger/Shelley/Serialisation/Golden/Address.hs:48-224` (concrete hex for every base/pointer/enterprise/reward/Byron combination, MockCrypto and real ShelleyCrypto keys)

### ADR-02: Byron-address detection requires an EXACT full-byte match to 0x82 (the CBOR "array of length 2" byte) — not a "top-nibble = 1000" pattern match
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the exact byte `0x82` decides whether bytes route to Byron decoding or are rejected outright
- **Applies to**: all eras (Byron/Shelley disambiguation happens on every `Addr` decode)
- **Behaviour**: `headerByron :: Header; headerByron = 0b10000010` (`Address.hs:546-548`) = 0x82 = 130 decimal — this is literally the CBOR encoding of "definite-length array, 2 elements" (major type 4 = `0b100`, length 2 = `0b00010`), which is exactly the outer shape of every Byron address (`[tag24-wrapped-bytes, crc]`, a 2-element array — see the Byron ADR set). `isByronAddress = (== headerByron)` (`Address.hs:550-552`) is an EXACT equality check on the whole byte, not a mask on the top nibble. Consequently: the Byron/Shelley disambiguation is not really a deliberately-designed tag bit — it opportunistically checks "does this look like the start of a 2-element CBOR array," which happens to coincide with the documented CDDL convention (top nibble `1000`) only for this ONE specific byte value. Any other byte with top nibble `1000` (e.g. `0x80`-`0x81`, `0x83`-`0x8F`) is NOT treated as Byron and falls through to the Shelley branch, where it is immediately REJECTED by the `headerNonShelleyBits` check (ADR-01) because bit7 is set. **Note**: the in-source comment itself has a documentation bug — `headerByron = 0b10000010 -- 0x80` — the trailing comment says "0x80" but `0b10000010` is actually `0x82` (130 decimal, matching the surrounding prose "which encodes as 130"); the hex annotation is simply wrong in the reference source.
- **Naive-implementation trap**: Implementing Byron detection as "top nibble == `1000`" (matching the CDDL prose's documented bit-range convention, and matching the misleading `0x80` comment) instead of "byte == exactly `0x82`" will misclassify headers `0x80`,`0x81`,`0x83`-`0x8F` as Byron addresses (attempting Byron CBOR decode, which will fail) instead of correctly rejecting them outright as invalid Shelley headers — different code paths, different error semantics, and a reimplementer might even accidentally succeed in decoding SOME of those bytes as a differently-shaped Byron-like structure if their Byron CBOR decoder is itself lenient about the outer array length, compounding the bug.
- **Evidence**: `cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/Address.hs:546-552`
  ```haskell
  -- | Every Byron address starts with @[TkListLen 2]@, which encodes as 130 (or 0x80)
  headerByron :: Header
  headerByron = 0b10000010 -- 0x80

  isByronAddress :: Header -> Bool
  isByronAddress = (== headerByron)
  ```
- **Consequence if wrong**: Misrouted decode attempts for headers in `0x80-0x8F` (minus `0x82`) -> wrong error type or, worst case, a differently-lenient Byron-shaped decoder accepting bytes the reference correctly rejects.
- **Test vector**: `0x81 || <27 more bytes>` must be REJECTED (bit7 set, not exactly `0x82` -> caught by `headerNonShelleyBits`, "Invalid header"). `0x82 || <valid Byron CBOR body>` must be routed to Byron decoding.
- **Existing golden data**: `cardano-ledger/eras/shelley/test-suite/test/Test/Cardano/Ledger/Shelley/Serialisation/Golden/Address.hs:167-185` (Byron-in-Shelley-context golden vector: `"82d818582183581c4bf3c2ee...a0001ab4aad9a5"`, header byte `82` confirmed).

### ADR-03: TWO separate address decoders exist with opposite strictness defaults — `decodeAddr`/`decodeAddrEither` (always strict, used for JSON/hex/off-chain contexts) versus the `DecCBOR Addr` instance / `fromCborBothAddr` (protocol-version-gated leniency, used for actual on-chain bytes)
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the strict decoder cannot read historical on-chain addresses, so the wire path must keep the lenient one
- **Applies to**: all eras
- **Behaviour**: `decodeAddr`/`decodeAddrEither` (`Address.hs:579-595`) both bottom out in `decodeAddrStateT = decodeAddrStateLenientT False False` (`Address.hs:598-603`) — i.e. ALWAYS the fully-strict variant (no pointer leniency, no trailing-garbage tolerance), REGARDLESS of protocol version. In-source doc comment: "Strict decoder for an address from a `ByteString`. This will not let you decode some of the buggy addresses that have been placed on chain. This decoder is intended for addresses that are to be placed on chain today." (`Address.hs:586-588`). This function is used by the `FromJSON`/`ToJSONKey` instances (`parseAddr`, `Address.hs:256-261`) — i.e. for hex-string/API/config-file address parsing, NOT for actual TxOut CBOR decoding. By contrast, `instance DecCBOR Addr where decCBOR = fromCborAddr` (`Address.hs:379-381`) routes through `fromCborBothAddr` (`Address.hs:459-476`), which IS protocol-version-gated (see ADR-04) and can be lenient for historical protocol versions. **A byte sequence that is a genuinely-on-chain-valid Byron/Shelley TxOut address bytes for an OLD protocol version can FAIL `decodeAddr` while still being a legitimately-decodable historical on-chain address via the `DecCBOR`/`fromCborBothAddr` path.**
- **Naive-implementation trap**: A reimplementer who builds ONE address-parsing function and uses it uniformly for both "parse an address the user typed/API returned" and "parse a TxOut address from chain CBOR" will either (a) use the strict variant everywhere and fail to replay historical chain data containing legitimately-accepted-at-the-time malformed addresses, or (b) use the lenient variant everywhere and accept malformed hex/API input that the reference `cardano-cli`/ledger would reject as user error. The reference implementation deliberately maintains BOTH, chosen by context (wire/chain vs. everything else).
- **Evidence**: `cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/Address.hs:586-603,379-381`
  ```haskell
  -- | Strict decoder for an address from a `ByteString`. This will not let you decode some
  -- of the buggy addresses that have been placed on chain. This decoder is intended for
  -- addresses that are to be placed on chian today.
  decodeAddr :: forall m. MonadFail m => BS.ByteString -> m Addr
  decodeAddr bs = evalStateT (decodeAddrStateT bs) 0

  decodeAddrStateT :: (MonadFail m, AddressBuffer b) => b -> StateT Int m Addr
  decodeAddrStateT = decodeAddrStateLenientT False False
  ```
  ```haskell
  instance DecCBOR Addr where
    decCBOR = fromCborAddr
  ```
- **Consequence if wrong**: Chain-sync failure (rejecting historically-valid blocks) if the strict decoder is used for chain replay; or acceptance of malformed user/API input if the lenient decoder is used generically.
- **Test vector**: See ADR-04's overlong-pointer / trailing-garbage test vectors — the SAME malformed bytes must be REJECTED by `decodeAddr` but ACCEPTED by `fromCborBothAddr`/`DecCBOR Addr` when decoded under a pre-PV-7 protocol version context.
- **Existing golden data**: `cardano-ledger/libs/cardano-ledger-core/test/Test/Cardano/Ledger/AddressSpec.hs:105-106,172-178` (`propValidateNewDeserialize` compares `decodeAddr` against an "old implementation" reference decoder for round-trip agreement on well-formed addresses).

### ADR-04: Three-tier address-decoder leniency gated on the DECODER version (= `eraProtVerLow` of the block's era, NOT the on-chain protocol-parameter version): < 7 fully lenient, 7-8 (Babbage) pointer-lenient only, >= 9 (Conway+) fully strict — and Byron addresses never get junk tolerance at any version
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CORRECTED by review 2026-09-03 — the leniency gate is the decoder version (`eraProtVerLow @era`), not the on-chain protocol-parameter version, and Byron addresses never get junk tolerance
- **Deviation**: MUST-INHERIT — below decoder version 7 the reference tolerates malformed pointers *and* trailing junk, so a stricter Java parser cannot decode addresses that are on chain and Bean cannot sync; this is not a bug to fix
- **Applies to**: Shelley era onward, per era (decoder versions 2 through 12)
- **Behaviour**: `fromCborBothAddr` (`Address.hs:459-476`) branches:
  ```haskell
  fromCborBothAddr = do
    (addr, cAddr) <-
      ifDecoderVersionAtLeast
        (natVersion @7)
        ( ifDecoderVersionAtLeast
            (natVersion @9)
            (fromCborRigorousBothAddr False)
            (fromCborRigorousBothAddr True)
        )
        fromCborBackwardsBothAddr
  ```
  **What the gate actually reads.** `ifDecoderVersionAtLeast` consults the *decoder* version, which consensus fixes per era: every block and transaction of an era is decoded through `eraDecoder = toPlainDecoder Nothing (eraProtVerLow @era)` (`cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/Core/Era.hs:259-260`; call sites in `ouroboros-consensus/ouroboros-consensus-cardano/src/shelley/Ouroboros/Consensus/Shelley/Ledger/Block.hs:322-329`). `eraProtVerLow` is a per-era constant (`cardano-ledger/libs/cardano-ledger-core/internal/Cardano/Ledger/Internal/Definition/Era.hs:92-141`): **Shelley 2, Allegra 3, Mary 4, Alonzo 5, Babbage 7, Conway 9, Dijkstra 12**. It is *not* the current protocol-parameter version: a Babbage block mined while the chain is at on-chain protocol version 8 still decodes with version **7**, and a Conway block at on-chain version 10 or 11 still decodes with version **9**.

  Three regimes, each calling `decodeAddrStateLenientT isPtrLenient isLenient`:
  - **decoder version < 7 (Shelley, Allegra, Mary, Alonzo)**: `fromCborBackwardsBothAddr` (`Address.hs:495-503`) = `decodeAddrStateLenientT True True`. `isPtrLenient=True` selects `decodePtrLenient` (`Address.hs:780-789`), the unbounded `Word64` varint path clamped by `mkPtrNormalized` (ADR-08); `isLenient=True` skips `ensureBufIsConsumed`, so trailing junk after a fully-decoded address is TOLERATED and the returned `CompactAddr` is cropped to the consumed prefix (`BS.take bytesConsumed`, `Address.hs:500-502`). Doc comment: "Prior to Babbage era we did not check if a binary blob representing an address was fully consumed, so unfortunately we must preserve this behavior... We also need to allow bogus pointer address to be deserializeable prior to Babbage era." (`Address.hs:490-494`)
  - **decoder version 7-8 (Babbage)**: `fromCborRigorousBothAddr True` (`Address.hs:479-488`) = `decodeAddrStateLenientT True False`. Pointer leniency still on; trailing-junk tolerance off — `ensureBufIsConsumed` (`Address.hs:678-692`) now runs, gated at `Address.hs:672-673`. Doc comment: "Starting with Babbage we no longer allow addresses with garbage in them." (`Address.hs:478`)
  - **decoder version >= 9 (Conway, Dijkstra)**: `fromCborRigorousBothAddr False` = `decodeAddrStateLenientT False False`. Pointer fields go through `decodePtr` (`Address.hs:769-778`) and must fit Word32(slot)/Word16(txIx)/Word16(certIx) — a hard decode failure on overflow, not normalization (ADR-06) — and no trailing junk is tolerated.

  **Byron addresses are outside the junk ladder entirely.** A `0x82` header routes to `decodeBootstrapAddress` (`Address.hs:695-704`), which runs `decodeFull' byronProtVer` over the *whole* buffer (`bufToByteString buf`) and then advances the offset by `bufLength buf`. `decodeFull'` rejects any leftover bytes (ADR-46), so a Byron address followed by even one extra byte fails at EVERY decoder version, including 2-6. The reference's own property test encodes this explicitly by excluding Byron from the junk case (`AddressSpec.hs:144-145`: `AddrBootstrap _ -> pure $ serialiseAddr addr`).
- **Naive-implementation trap**: Two traps. (a) Implementing address decoding as a single strictness level (whichever one the reimplementer happens to test against modern mainnet data) breaks chain replay from genesis: pre-Babbage blocks legitimately contain addresses with garbage-padded pointer fields and/or trailing junk bytes that were VALID AT THE TIME. (b) Wiring the gate to the ledger's *current protocol version* rather than the block's era constant. These agree on mainnet only by accident — they disagree for every Babbage block after the 7->8 bump and every Conway block after the 9->10 bump, where a protocol-version-driven implementation would silently switch strictness tier mid-era and reject (or accept) addresses the reference does the opposite with. The gate to replicate is "which era is this block in", resolved through `eraProtVerLow`.
- **Evidence**: `cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/Address.hs:459-503` (quoted above); `cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/Core/Era.hs:259-260`
  ```haskell
  eraDecoder :: forall era t s. Era era => Decoder s t -> Plain.Decoder s t
  eraDecoder = toPlainDecoder Nothing (eraProtVerLow @era)
  ```
  Byron whole-buffer path, `Address.hs:700-703`:
  ```haskell
  decodeBootstrapAddress buf =
    case decodeFull' byronProtVer $ bufToByteString buf of
      Left e -> fail $ show e
      Right addr -> BootstrapAddress addr <$ modify' (+ bufLength buf)
  ```
- **Consequence if wrong**: Chain-sync/replay failure for any pre-Conway (pointer-overflow leniency) or pre-Babbage (trailing-junk leniency) block containing a malformed-but-historically-accepted address; or, with the gate keyed on the wrong version number, a strictness tier that flips at the wrong block within Babbage or Conway.
- **Test vector**: The reference's own property test `propDecompactAddrWithJunk` (`cardano-ledger/libs/cardano-ledger-core/test/Test/Cardano/Ledger/AddressSpec.hs:137-170`) checks the strict side FIRST (lines 149-160) and the lenient side second (lines 163-170):
  ```haskell
  -- (lines 144-145) Byron is excluded from the junk case entirely:
  bs <- case addr of
    AddrBootstrap _ -> pure $ serialiseAddr addr
    _ -> do
      let bs = serialiseAddr addr <> junk
      -- (149-160) ensure we fail decoding of compact addresses with junk at the end
      when (BS.length junk > 0) $ do
        forM_ [natVersion @7 .. maxBound] $ \version -> do
          let cbor = serialize' version bs
          forM_ (decodeFull' version cbor) $ \(cAddr :: CompactAddr) ->
            expectationFailure "unexpectedly was able to parse an address with junk at the end"
      pure bs
  -- (163-170) Ensure we drop off the junk at the end all the way through Alonzo
  forM_ [minBound .. natVersion @6] $ \version -> do
    let cbor = serialize' version bs
    cAddr :: CompactAddr <- either (error . show) pure $ decodeFull' version cbor
    decodeAddr (serialiseAddr (decompactAddr cAddr)) `shouldReturn` addr
  ```
  Concrete accept/reject pair, using the repo's own bytes: `addressWithExtraneousBytes` (`AddressSpec.hs:289-297`) is a 68-byte mainnet base address (`01aa5c…`) carrying 11 extra bytes past the 57-byte address. It must be REJECTED by `decodeAddr` (`AddressSpec.hs:98-99` asserts `Nothing`), REJECTED when CBOR-decoded as `CompactAddr` at decoder version >= 7, and ACCEPTED at version 6 — yielding a `CompactAddr` holding only the 57-byte prefix. Byron counter-case: any `Address0` golden byte string (ADR-20) with one `0xFF` appended must be REJECTED at every version 2..12, junk tolerance notwithstanding.
- **Existing golden data**: `cardano-ledger/libs/cardano-ledger-core/test/Test/Cardano/Ledger/AddressSpec.hs:137-170` (executable property test, directly portable as a conformance check), `AddressSpec.hs:289-297` (`addressWithExtraneousBytes`, concrete hex)

### ADR-05: Pointer varint encoding — base-128, MSB-continuation-bit, big-endian (most-significant 7-bit group first)
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the big-endian group order decides the decoded `Ptr`, hence stake attribution for that address
- **Applies to**: all eras (pointer/`StakeRefPtr` addresses)
- **Behaviour**: NOT CBOR — a bespoke variable-length encoding used only for the three `Ptr` fields inside a pointer address's byte buffer. Encode (`Address.hs:353-373`): `word64ToWord7s` splits a `Word64` into 7-bit groups, MOST-significant group first (`reverse . go` where `go` peels off low 7 bits via `shiftR n 7` recursively, then the whole list is reversed so the highest-order group comes first in the output); `putWord7s` sets the continuation bit (`0x80`) on every group except the LAST (least-significant) one: `putWord7s [Word7 x] = B.putWord8 x` (no continuation bit on the final/lowest-order byte), `putWord7s (Word7 x : xs) = B.putWord8 (x .|. 0x80) >> putWord7s xs` (continuation bit set on all preceding/higher-order bytes). Decode (`decode7BitVarLength`, `Address.hs:808-826`): reads one byte; if its bit7 is set, recurses accumulating `acc `shiftL` 7 .|. (byte & 0x7F)`; if bit7 is clear, that byte is the LAST group and decoding terminates.
- **Naive-implementation trap**: This is structurally similar to (but a DIFFERENT byte order than) Protobuf's LEB128 varint, which is little-endian (least-significant group first, continuation bit on all but the LAST group in encounter order but representing the LOW bits first). Cardano's pointer varint is effectively big-endian in group order (you must read left-to-right accumulating into the high bits) with the SAME "continuation bit on all but the final byte" convention as LEB128 but opposite group ordering — a reimplementer reaching for an off-the-shelf LEB128 library will get the WRONG byte order (though single-byte values under 128 happen to encode identically either way, masking the bug for small values, which is exactly the kind of trap that survives casual testing).
- **Evidence**: `cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/Address.hs:359-373`
  ```haskell
  putWord7s :: [Word7] -> Put
  putWord7s [] = pure ()
  putWord7s [Word7 x] = B.putWord8 x
  putWord7s (Word7 x : xs) = B.putWord8 (x .|. 0x80) >> putWord7s xs

  word64ToWord7s :: Word64 -> [Word7]
  word64ToWord7s = reverse . go
    where
      go n
        | n > 0x7F = (toWord7 . fromIntegral) n : go (shiftR n 7)
        | otherwise = [Word7 . fromIntegral $ n]

  putVariableLengthWord64 :: Word64 -> Put
  putVariableLengthWord64 = putWord7s . word64ToWord7s
  ```
- **Consequence if wrong**: Wrong `Ptr` (slot/txIx/certIx) value decoded for any pointer address whose fields exceed 127 -> wrong stake-delegation resolution for that address -> wrong stake attribution.
- **Test vector**: Golden vector `ptrHex = "81000203"` for `Ptr (SlotNo32 128) (TxIx 2) (CertIx 3)` (`eras/shelley/test-suite/.../Golden/Address.hs:123-126`): slot=128 encodes as TWO bytes `81 00` (0x81 = continuation-bit-set + low-7-bits `0000001`, then `0x00` = final byte, low-7-bits `0000000`; reassembled: `(0b0000001 << 7) | 0b0000000 = 128`, correct); txIx=2 and certIx=3 each encode as a SINGLE byte (`02`, `03`, no continuation bit, since both < 128).
- **Existing golden data**: `cardano-ledger/eras/shelley/test-suite/test/Test/Cardano/Ledger/Shelley/Serialisation/Golden/Address.hs:54,123-126,75-84,142-146,157-161` (ptr-in-isolation AND ptr-embedded-in-full-address golden vectors)

### ADR-06: Strict pointer decoding (`decodePtr`, PV>=9) bounds Word32/Word16 by TOTAL VALUE, but still tolerates overlong (non-minimal) byte encodings up to the maximum group count — only a 4th/6th continuation byte is a hard failure
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — requiring minimal encodings rejects a post-Conway pointer address the reference accepts
- **Applies to**: Conway era onward (PV >= 9) for pointer addresses — see ADR-04 for when this strict variant is even reached
- **Behaviour**: `decodeVariableLengthWord16`/`decodeVariableLengthWord32` (`Address.hs:832-872`) decode up to 3 (Word16) or 5 (Word32) 7-bit groups. The overflow check only fires on the FINAL possible group: e.g. for Word16, after consuming exactly 3 bytes, it checks `bufUnsafeIndex buf off0 .&. 0b11111100 == 0b10000000` — i.e. the FIRST byte must have its continuation bit set and its next 5 data bits all zero (only the low 2 data bits of the first byte may be nonzero), which bounds the total value to `2 + 7 + 7 = 16` bits. If a 4th group is present (i.e. the 3rd byte ALSO has its continuation bit set), decoding hard-fails with `"too many bytes."`. Critically: this scheme does NOT require the shortest/canonical encoding — a value that fits in a single byte (e.g. `txIx=2`) can ALSO be legally encoded across the full 3-byte form with leading zero-value continuation bytes (e.g. `0x80 0x80 0x02`, decoding to the same `2` — verify: first byte `0x80` masked `0b11111100`->`0b10000000`, matches expected, so this overlong form is NOT rejected by the overflow check, which only inspects the FIRST byte's bit pattern, not whether earlier groups were "necessary"), and the reference decoder ACCEPTS it, since minimality is never checked.
- **Naive-implementation trap**: A reimplementer might assume the strict (PV>=9) decoder enforces canonical/minimal-length varint encoding (a common, reasonable design choice for a "strict" mode) — it does NOT. It only enforces a maximum GROUP COUNT (hence a value-range bound), not minimal representation. Rejecting an overlong-but-in-range pointer encoding (e.g. `0x80 0x80 0x02` for txIx=2) under the reasoning "the strict decoder should require canonical form" is WRONG and diverges from the reference even post-Conway.
- **Evidence**: `cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/Address.hs:832-850`
  ```haskell
  decodeVariableLengthWord16 name buf = do
    off0 <- get
    let d7 = decode7BitVarLength name buf
        d7last acc = do
          res <- decode7BitVarLength name buf (\_ -> failDecoding name "too many bytes.") acc
          unless (bufUnsafeIndex buf off0 .&. 0b11111100 == 0b10000000) $
            failDecoding name "More than 16bits was supplied"
          pure res
    d7 (d7 d7last) 0
  ```
- **Consequence if wrong**: Rejecting a valid (if unusual) post-Conway pointer address that a reference node accepts -> block validation divergence (over-rejection).
- **Test vector**: Bytes `0x80 0x80 0x02` for a `TxIx` field, decoded strictly (PV>=9 context): must decode to `TxIx 2` successfully (NOT rejected for being non-minimal). Bytes `0x80 0x80 0x80 0x02` (4 groups) for the same field: must be REJECTED with "too many bytes."
- **Existing golden data**: NONE located specifically testing the overlong-but-valid case; the general varint golden vectors are in ADR-05's citation.

### ADR-07: `TxIx` and `CertIx` are 16-bit (`Word16`-backed); `SlotNo32` (the pointer's slot field) is 32-bit — resolves the "16-bit or 64-bit" question directly, with an explicit in-source rationale
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the field widths decide which pointers overflow and are therefore clamped
- **Applies to**: all eras
- **Behaviour**: `newtype TxIx = TxIx {unTxIx :: Word16}` and `newtype CertIx = CertIx {unCertIx :: Word16}` (`cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/BaseTypes.hs:925,954`). `newtype SlotNo32 = SlotNo32 Word32` (`cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/Credential.hs:233`), with an explicit rationale comment: "Pointers have been deprecated and aren't used anymore. For this reason we can safely use `Word32` for slots in pointers" (`Credential.hs:231-232`) — i.e. `SlotNo32` is DELIBERATELY narrower than the chain's general `SlotNo` (which is `Word64`-backed elsewhere in the codebase), justified specifically by pointer addresses being a dead/frozen feature.
- **Naive-implementation trap**: Using a 64-bit representation for `TxIx`/`CertIx` (a very reasonable assumption, since transaction/certificate indices are Word64 in most OTHER contexts in Cardano — e.g. `TxIn`'s own index field is often modeled as a wider integer in other parts of the codebase or in different libraries/tooling) will silently accept `TxIx`/`CertIx` values from a lenient (pre-Conway) pointer decode that exceed `Word16` range, when the reference implementation's own bound (post-normalization or under strict decode) caps them at `Word16`, and would ZERO-CLAMP the entire `Ptr` on overflow (see ADR-08) rather than widen the field.
- **Evidence**: `cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/BaseTypes.hs:925,954`
  ```haskell
  newtype TxIx = TxIx {unTxIx :: Word16}
  ...
  newtype CertIx = CertIx {unCertIx :: Word16}
  ```
  `cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/Credential.hs:231-233`
  ```haskell
  -- | Pointers have been deprecated and aren't used anymore. For this reason we can safely use
  -- `Word32` for slots in pointers
  newtype SlotNo32 = SlotNo32 Word32
  ```
- **Consequence if wrong**: Wrong bit-width assumption -> either compile-time impossibility to match the reference's overflow/clamping behavior, or accepting pointer values the reference would reject/clamp -> wrong `Ptr` value -> wrong stake-delegation resolution.
- **Test vector**: A `TxIx` field value of `70000` (exceeds `Word16` max 65535) encountered during LENIENT pointer decode (PV<9) must result in the ENTIRE `Ptr` being clamped to `Ptr (SlotNo32 0) (TxIx 0) (CertIx 0)` (see ADR-08), not a truncated/wrapped value like `70000 mod 65536 = 4464`.
- **Existing golden data**: NONE located with this exact overflow scenario; derivable directly from `mkPtrNormalized`'s implementation (ADR-08).

### ADR-08: `mkPtrNormalized` clamps the ENTIRE `Ptr` to all-zero `(SlotNo32 0, TxIx 0, CertIx 0)` if ANY ONE of its three fields overflows its bound — not per-field truncation, not per-field rejection
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the all-or-nothing clamp decides the `Ptr` value a pre-Conway address resolves to
- **Applies to**: Shelley through Babbage era pointer-address decoding (PV < 9, i.e. wherever `isPtrLenient=True` is reached — ADR-04), and a second, independent use site in `Credential.hs`'s own `Ptr` CBOR-group decoder (below)
- **Behaviour**: `cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/Credential.hs:279-286`:
  ```haskell
  -- | Construct a valid `Ptr`, while protecting against overflow. Constructs a `Ptr` with
  -- all zeros for its fields, whenever either one of them doesn't fit in without overflowing.
  -- ...In case of all valid arguments the `Ptr`s will be constructed with values unmodified.
  mkPtrNormalized :: Word64 -> Word64 -> Word64 -> Ptr
  mkPtrNormalized slotNo txIx certIx =
    fromMaybe (Ptr (SlotNo32 0) (TxIx 0) (CertIx 0)) $ do
      slotNo32 <- integralToBounded slotNo
      txIx16 <- integralToBounded txIx
      certIx16 <- integralToBounded certIx
      pure $ Ptr (SlotNo32 slotNo32) (TxIx txIx16) (CertIx certIx16)
  ```
  If ANY of the three `integralToBounded` conversions fails (value doesn't fit `Word32`/`Word16`/`Word16` respectively), the function short-circuits (via the `Maybe` monad) and returns a Ptr with ALL THREE fields zeroed — even if, say, only `certIx` overflowed and `slotNo`/`txIx` were both perfectly valid. This is the mechanism by which pre-Conway "garbage"/overlong pointer values get "normalized" rather than causing a hard decode failure (ADR-04's `isPtrLenient=True` path). This same function is ALSO used in the alternate CBOR-group-based `Ptr` decoder (`Credential.hs:363`, `decPtrNormalized = mkPtrNormalized <$> decCBOR <*> decCBOR <*> decCBOR`, itself gated by the SAME PV-9 threshold: `ifDecoderVersionAtLeast (natVersion @9) decPtrStrict decPtrNormalized`, `Credential.hs:364` — this second codec is used for `Ptr` values embedded in internal ledger STATE serialization, not the address wire format itself; the call sites are now resolved — `saPtrs` in `ShelleyAccounts` (`eras/shelley/impl/src/Cardano/Ledger/Shelley/State/Account.hs:96`) and `sisPtrStake` (`eras/shelley/impl/src/Cardano/Ledger/Shelley/State/Stake.hs:59`), see ADR-52 — and they independently corroborate the version-9 threshold).
- **Naive-implementation trap**: A reimplementer's very reasonable first instinct is per-field handling: truncate/wrap each field independently (e.g. `slotNo mod 2^32`), or reject the whole `Ptr` outright on ANY overflow (treating it as equivalent to the strict decoder), or reject/zero only the offending field while preserving the other two valid fields. ALL THREE of these are wrong: the reference always resets ALL THREE fields to zero together when ANY ONE overflows, and it does this as NORMALIZATION (decode succeeds with a "dangling"/degenerate `Ptr (0,0,0)`), not as a decode FAILURE.
- **Evidence**: `cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/Credential.hs:279-286` (quoted above)
- **Consequence if wrong**: Wrong `Ptr` value for any pre-Conway address whose original pointer encoding overflowed one field -> wrong (or a spuriously-successful-but-wrong) stake-delegation resolution -> wrong stake attribution for that specific historical address, propagating to reward calculations.
- **Test vector**: `mkPtrNormalized 100 2 70000` (certIx overflows Word16) must produce `Ptr (SlotNo32 0) (TxIx 0) (CertIx 0)` — NOT `Ptr (SlotNo32 100) (TxIx 2) (CertIx <wrapped-70000>)`. `mkPtrNormalized 100 2 3` (all valid) must produce `Ptr (SlotNo32 100) (TxIx 2) (CertIx 3)` unmodified.
- **Existing golden data**: NONE with an overflow case; `mkPtrNormalized`'s doc comment itself is effectively a golden specification.

### ADR-09: `CompactAddr`'s "preserves original bytes" invariant is BROKEN specifically for pointer (`StakeRefPtr`) addresses — always canonically re-serialized, discarding the original (possibly overlong or garbage-laden) wire bytes, regardless of protocol version
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the normalised `CompactAddr` is the bytes the UTxO entry stores and re-emits when re-encoded
- **Applies to**: all eras, specifically any address with `StakeRefPtr`
- **Behaviour**: `fromCborBothAddr` (`Address.hs:459-476`), AFTER calling the PV-gated inner decoder to get `(addr, cAddr)`, does:
  ```haskell
  let cAddrNormalized = case addr of
        Addr _ _ (StakeRefPtr _) -> compactAddr addr
        _ -> cAddr
  pure (addr, cAddrNormalized)
  ```
  For ANY successfully-decoded address whose `StakeReference` is `StakeRefPtr`, the `CompactAddr` returned is ALWAYS `compactAddr addr` — i.e. a FRESH, CANONICAL re-serialization of the (possibly pointer-normalized, per ADR-08) `Addr` value — NOT the original bytes (`cAddr`) that were actually decoded from the wire. This holds even at PV>=9 (strict decode) where an overlong-but-valid pointer encoding (ADR-06) was accepted: the `CompactAddr` stored will be the MINIMAL/canonical re-encoding of that pointer, discarding the original overlong byte pattern. Every OTHER address shape (base, enterprise, reward-in-`Addr`-position N/A since reward isn't part of `Addr`, and Byron) preserves the original decoded bytes (cropped for pre-Babbage trailing-garbage, per `fromCborBackwardsBothAddr`) in its `CompactAddr`.

  **Reconciliation with ADR-25.** ADR-25 says a TxId hashes the exact wire bytes; this finding says a pointer address's bytes are replaced. Both are true, because they describe two different byte stores, and the confusion between them is itself a trap. The TxId preimage is the TxBody's `MemoBytes` slice captured by `withSlice`/`decodeAnnotated` at decode time (`MemoBytes/Internal.hs:178,302-304`); nothing in `Address.hs` can touch it, so overlong pointer varints and trailing junk are inside the hashed bytes exactly as transmitted. `CompactAddr` is a separately-stored *decoded value* that the `TxOut` keeps (`eras/shelley/impl/src/Cardano/Ledger/Shelley/TxOut.hs:57,159-162`; `eras/alonzo/impl/src/Cardano/Ledger/Alonzo/TxOut.hs:391-412`; `eras/babbage/impl/src/Cardano/Ledger/Babbage/TxOut.hs:512-514`) and re-emits when the `TxOut` is re-encoded (`Babbage/TxOut.hs:506-510`). Per shape:

  | Address shape | Decoder version | `CompactAddr` == wire bytes? | TxBody bytes (TxId preimage) == wire? |
  |---|---|---|---|
  | Shelley base / enterprise, no junk | any | yes (the encoding is unique anyway) | yes |
  | Shelley base / enterprise / pointer + trailing junk | < 7 | **no** — cropped to the consumed prefix (`Address.hs:500-502`) | yes, junk included |
  | Shelley pointer, minimal varints | any | yes (re-serialisation is byte-identical) | yes |
  | Shelley pointer, non-minimal varints (e.g. `80 80 02`) | >= 9 (accepted by `decodePtr`) | **no** — re-serialised minimal (`Address.hs:472-473`) | yes, overlong bytes included |
  | Shelley pointer, overflowing field | < 9 (`decodePtrLenient`) | **no** — re-serialised as `Ptr 0 0 0`, or as the wrapped value (ADR-48) | yes |
  | Byron | any | yes — the raw buffer is kept (`Address.hs:700-703`), in whatever CBOR forms the Byron decoder tolerated | yes |

  So a pointer address is silently re-canonicalised in the UTxO's stored address whenever its wire form was non-minimal, overflowing, or junk-padded, while the very same wire bytes remain intact in the TxId preimage.
- **Naive-implementation trap**: A reimplementer building a `CompactAddr`-equivalent cache type on the general assumption "compact form = exactly the bytes I decoded, cached for reuse" (a very natural design, and TRUE for every other address shape) will get pointer addresses wrong: re-serializing a decoded pointer address for hashing, storage, or byte-equality comparison purposes must use the CANONICAL encoding, not whatever bytes happened to arrive on the wire — even when those wire bytes were themselves perfectly valid (just non-minimal) under the strict post-Conway decoder. The mirror trap, and the more damaging one, is resolving the apparent contradiction with ADR-25 by picking a side: keeping the original bytes everywhere gives wrong ledger-state serialisation, and normalising everywhere gives wrong TxIds. Model both stores separately — hold the TxBody's wire bytes for `TxId` and never recompute a TxId from re-serialised TxOuts, and hold the *normalised* `CompactAddr` for the UTxO entry, because snapshots, `DecShareCBOR`, and `TxOut` re-encoding all emit the normalised bytes.
- **Evidence**: `cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/Address.hs:459-476` (quoted above)
- **Consequence if wrong**: A reimplementation that caches/hashes/compares raw wire bytes for pointer addresses will diverge from the reference's `CompactAddr` byte content -> wrong UTxO-set byte-level equality/hash for any TxOut with a pointer-address payment target, potentially affecting anything keyed by raw compact-address bytes (efficient in-memory UTxO indices, snapshots).
- **Test vector**: Decode a pointer address whose wire-encoded `TxIx` uses the overlong form `0x80 0x80 0x02` (ADR-06, valid at PV>=9) instead of the minimal `0x02` — the resulting `CompactAddr`'s bytes must contain the MINIMAL encoding (`0x02`), not the original overlong bytes, even though the original wire bytes were accepted as valid input.
- **Existing golden data**: NONE with this exact overlong-pointer-then-compact scenario; general compact/address round-trip coverage at `cardano-ledger/libs/cardano-ledger-core/test/Test/Cardano/Ledger/AddressSpec.hs:180-189` (`propCompactAddrRoundTrip`, `propCompactSerializationAgree`).

### ADR-10: `AccountAddress` (reward/withdrawal-map-key address) has an entirely SEPARATE decoder from `Addr` — always strict, never protocol-version-gated, exact 4-value header set
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — reusing the lenient `Addr` path for account addresses accepts withdrawals the reference rejects
- **Applies to**: all eras
- **Behaviour**: `AccountAddress` (formerly `RewardAccount` — recently renamed; `RewardAccount` survives only as a deprecated pattern synonym, `Address.hs:194-196`, wire format unchanged) is a structurally different Haskell type from `Addr` (it is NOT one of `Addr`'s constructors) and is decoded via a wholly separate function, `decodeAccountAddressT` (`Address.hs:938-955`), which ALWAYS calls `ensureBufIsConsumed "AccountAddress" buf` unconditionally (`Address.hs:953`) — no lenient variant exists for account addresses, and there is no `ifDecoderVersionAtLeast` branching anywhere in `fromCborAccountAddress`/`decodeAccountAddress`. Valid headers: `headerIsAccountAddress header = header .&. 0b11101110 == 0b11100000` (`Address.hs:930-932`) — bits 7,6,5 must be `1,1,1`, bits 3,2,1 must be `0,0,0`, bits 4 and 0 are free — exactly the 4-value set `{0xE0, 0xE1, 0xF0, 0xF1}`, matching the golden vectors (`"e0"`/`"f0"` for testnet key/script, `eras/shelley/test-suite/.../Golden/Address.hs:96-104,163-166`).
- **Naive-implementation trap**: A reimplementer designing a single unified "parse any Cardano address" function covering base/pointer/enterprise/reward addresses uniformly (a natural design per CIP-19's shared header-byte convention) will diverge from the reference's actual type-level separation: `Addr` (TxOut payment target) and `AccountAddress` (withdrawal-map key / stake-registration target) are decoded by different functions with different leniency guarantees, in different CBOR contexts, and are never interchangeable at the type level even though their header-byte encoding shares the same physical byte-layout space. There is also no historical leniency for `AccountAddress` at all (unlike `Addr`) — assuming the same PV-7/PV-9 gates apply here too would be wrong.
- **Evidence**: `cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/Address.hs:930-955`
  ```haskell
  headerIsAccountAddress :: Header -> Bool
  headerIsAccountAddress header = header .&. 0b11101110 == 0b11100000

  decodeAccountAddressT buf = do
    guardLength "Header" 1 buf
    modify' (+ 1)
    let header = Header $ bufUnsafeIndex buf 0
    unless (headerIsAccountAddress header) $
      fail $ "Invalid header for the account address: " <> show header
    account <- if headerAccountAddressIsScript header
      then ScriptHashObj <$> decodeScriptHash buf
      else KeyHashObj <$> decodeKeyHash buf
    ensureBufIsConsumed "AccountAddress" buf
    pure $! AccountAddress (headerNetworkId header) (AccountId account)
  ```
- **Consequence if wrong**: A reimplementation that reuses `Addr`'s lenient decode path for `AccountAddress` bytes (e.g. from a withdrawal map key) would incorrectly tolerate malformed reward-account bytes that the reference always rejects -> accepting an invalid withdrawal that should cause the transaction to be rejected.
- **Test vector**: `0xE0 || <28-byte keyhash>` must decode to `AccountAddress Testnet (AccountId (KeyHashObj ...))`. `0xE0 || <28-byte keyhash> || 0xFF` (one trailing garbage byte) must be REJECTED — with NO protocol-version exception, unlike `Addr`.
- **Existing golden data**: `cardano-ledger/eras/shelley/test-suite/test/Test/Cardano/Ledger/Shelley/Serialisation/Golden/Address.hs:96-104,163-166`

### ADR-11: `decompactAddr` always uses the FULLY lenient decoder (`True True`) regardless of protocol version, and PANICS (Haskell `error`, uncatchable as a normal failure) if decoding somehow fails
- **Severity**: INTEROP (implementation-robustness note)
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MECHANISM-FREE — the lenient decode settings must be reproduced, but the reference's `error` on an unreachable input is a route: Bean may fail cleanly there
- **Applies to**: all eras, any code path converting a `CompactAddr` back to a structured `Addr`
- **Behaviour**: `decompactAddr (UnsafeCompactAddr sbs) = case runFail $ evalStateT (decodeAddrStateLenientT True True sbs) 0 of Right addr -> addr; Left err -> error ("Impossible: Malformed CompactAddr was allowed into the system. Decoder error: " ++ err)` (`Address.hs:431-440`). This ALWAYS uses the maximally-permissive decode settings (`isPtrLenient=True, isLenient=True`), UNCONDITIONALLY — not protocol-version-gated at all — on the theory that any `CompactAddr` already present "in the system" must have been validated at decode time (by whichever PV-gated path constructed it, ADR-04/A9) and is therefore guaranteed to be re-decodable leniently; if that invariant is somehow violated, the function crashes with an unrecoverable Haskell `error` rather than returning a checked failure.
- **Naive-implementation trap**: A reimplementer might reasonably make the "decompact" operation infallible-by-construction differently (e.g. by storing the already-decoded `Addr` alongside the compact bytes, avoiding re-decode entirely) — but if replicating this exact function signature/behavior (decode-on-demand from compact bytes), the decode step must use lenient settings even in modern (post-Conway) code paths, because a `CompactAddr` value could have been originally constructed from PRE-Conway chain data during a long-running/replaying node process, and must remain decodable without re-checking protocol-version-specific strictness at this point.
- **Evidence**: `cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/Address.hs:431-440`
  ```haskell
  decompactAddr (UnsafeCompactAddr sbs) =
    case runFail $ evalStateT (decodeAddrStateLenientT True True sbs) 0 of
      Right addr -> addr
      Left err -> error $ "Impossible: Malformed CompactAddr was allowed into the system. " ++ " Decoder error: " ++ err
  ```
- **Consequence if wrong**: A reimplementation using PV-current strictness for `decompactAddr` could spuriously fail (or throw a checked exception instead of matching the reference's crash-on-invariant-violation behavior) when decompacting a `CompactAddr` originally produced from historical, lenient-era chain data.
- **Test vector**: N/A (implementation-detail robustness property, not itself a wire format).
- **Existing golden data**: `cardano-ledger/libs/cardano-ledger-core/test/Test/Cardano/Ledger/AddressSpec.hs:130-135` (`propSameAsOldDecompactAddr`)

### ADR-12: Concrete Shelley address golden test vectors (ground truth for header byte + payload layout, real key material)
- **Severity**: INTEROP (reference data)
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the vectors pin the header byte and payload layout that decide acceptance
- **Applies to**: Shelley era onward
- **Behaviour**: `eras/shelley/test-suite/test/Test/Cardano/Ledger/Shelley/Serialisation/Golden/Address.hs:128-186` provides REAL (non-mock-crypto) hex vectors, e.g.:
  ```
  addrBaseKK, network=0: "008a4d111f71a79169c50bcbc27e1e20b6e13e87ff8f33edc3cab419d4" <> "08b2d658668c2e341ee5bda4477b63c5aca7ec7ae4e3d196163556a4"
  addrPtrK,   network=0: "408a4d111f71a79169c50bcbc27e1e20b6e13e87ff8f33edc3cab419d4" <> "81000203"
  addrBaseKK, network=1: "018a4d111f71a79169c50bcbc27e1e20b6e13e87ff8f33edc3cab419d4" <> "08b2d658668c2e341ee5bda4477b63c5aca7ec7ae4e3d196163556a4"
  rewardAcntK (Testnet):  "e008b2d658668c2e341ee5bda4477b63c5aca7ec7ae4e3d196163556a4"
  bootstrapAddr(Mainnet): "82d818582183581c4bf3c2ee56bfef278d65f7388c46efa12a1069698e474f77adf0cf6aa0001ab4aad9a5"
  ```
  Payment/staking key hashes are the real Blake2b-224 hash of a 32-byte input (`keyBlake2b224`, lines 197-209), giving an exact hash -> address-bytes test chain. **Caveat, see ADR-56**: that 32-byte input is the ASCII string `31613261336134613561366137613861`, not an Ed25519 point, so these vectors validate Blake2b-224 and address framing but do NOT exercise key deserialisation or a genuine verkey-to-hash pipeline. Use the zero-seed vector in ADR-56 for that.
- **Naive-implementation trap**: N/A — reference data, subject to the ADR-56 caveat above.
- **Evidence**: `cardano-ledger/eras/shelley/test-suite/test/Test/Cardano/Ledger/Shelley/Serialisation/Golden/Address.hs:128-224`
- **Consequence if wrong**: N/A.
- **Test vector**: All hex strings quoted above are exact expected outputs for the described `Addr`/`AccountAddress` values.
- **Existing golden data**: `cardano-ledger/eras/shelley/test-suite/test/Test/Cardano/Ledger/Shelley/Serialisation/Golden/Address.hs` (full file, both `MockCrypto` and `ShelleyCrypto` variants)

## 2. Byron / bootstrap addresses

### ADR-13: Byron address outer CBOR wrapper requires tag(24), strictly, everywhere
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — accepting any tag but 24 accepts Byron addresses the reference rejects
- **Applies to**: Byron era; and Shelley+ era whenever a `BootstrapAddress` appears in a `TxOut`
- **Behaviour**: A Byron address is `[ #6.24(bytes .cbor ([addrRoot, addrAttributes, addrType])), crc32 ]` (CDDL: `eras/byron/ledger/impl/cddl-spec/byron.cddl:56`). The tag on the inner bytestring MUST be exactly 24. `decodeNestedCborTag` (`cardano-ledger/libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding.hs:213-217`) throws `DecoderErrorUnknownTag` for any other tag value. No lenient/permissive variant of this check was found anywhere in the Byron address decode path.
- **Naive-implementation trap**: A reimplementer who treats "tag 24, CBOR-in-CBOR" as an implementation detail and just concatenates/embeds the inner bytes without emitting the tag byte will produce addresses that every reference decoder rejects; conversely one who accepts *any* tag (or no tag) when decoding will accept addresses the reference node rejects — a strictness mismatch in either direction.
- **Evidence**: `cardano-ledger/libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding.hs:213-217`
  ```haskell
  decodeNestedCborTag :: Decoder s ()
  decodeNestedCborTag = do
    t <- decodeTag
    when (t /= 24) $ cborError $ DecoderErrorUnknownTag "decodeNestedCborTag" t
  ```
- **Consequence if wrong**: Wrong bytes rejected as valid or valid bytes rejected -> block/tx rejected, or acceptance of an address the reference node would refuse to relay/include.
- **Test vector**: See ADR-20's `Address0` golden hex — the third byte pair after the outer `82` array-of-2 is `d818` (tag 24) followed by `5846` (bytestring len 0x46=70). Malformed variant to reject: same bytes with `d818` replaced by `d819` (tag 25) — a decoder that accepts this is wrong. Ground truth: re-derive via `cardano-ledger`'s own `Test.Cardano.Chain.Common.Example.exampleAddress` + `decodeFull'`.
- **Existing golden data**: `cardano-ledger/eras/byron/ledger/impl/golden/cbor/common/Address0` (and `Address1`-`Address4`)

### ADR-14: Byron address CRC32 is verified unconditionally on every decode (no lenient skip), and it covers the INNER serialised 3-tuple only — never the tag-24/bytestring wrapper
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CORRECTED by review 2026-09-03 — the CRC covers the inner serialised 3-tuple, not the tag-24-wrapped bytes, and the polynomial is confirmed as zlib/IEEE CRC-32
- **Deviation**: MUST-INHERIT — the CRC preimage is the inner 3-tuple, and the wrong byte range rejects every real Byron address
- **Applies to**: Byron era; Shelley+ `BootstrapAddress` decode
- **Behaviour**: `encodeCrcProtected` (`cardano-ledger/eras/byron/ledger/impl/src/Cardano/Chain/Common/CBOR.hs:106-109`) sets `body = Plain.serialize x`, the CBOR bytes of the inner `(addrRoot, attributes, addrType)` 3-tuple, and emits `encodeListLen 2 <> encodeUnknownCborDataItem body <> toCBOR (crc32 body)`. `encodeUnknownCborDataItem` adds the `d8 18` tag-24 and the bytestring header around `body`; the CRC is taken over `body` *before* that wrapping. `decodeCrcProtected` (`CBOR.hs:125-140`) mirrors it exactly: `decodeUnknownCborDataItem` (= `decodeNestedCborBytes`) strips the tag-24/bytestring wrapper and returns the inner bytes, then `crc32 body` is recomputed over those inner bytes and compared, `cborError` on mismatch. So the CRC preimage is the inner serialized 3-tuple (e.g. the 70 bytes `83 581c … 00` of `Address0`), **never** the wrapper bytes and never the full address.

  The CRC is the zlib / IEEE 802.3 CRC-32: reflected polynomial `0xEDB88320`, init `0xFFFFFFFF`, xor-out `0xFFFFFFFF`, from Hackage's `digest` package (`Data.Digest.CRC32`, imported at `CBOR.hs:63`). Confirmed by recomputation against the goldens: `crc32(inner 70 bytes of Address0) = 0x03F38741` (matches the golden's trailing `1a03f38741`) and `crc32(inner 77 bytes of Address3) = 0x159ACA79` (matches `1a159aca79`); the same function over the tag-24-wrapped bytes gives `0x0036A6EA`, which matches nothing. The CRC is encoded with `toCBOR @Word32`, i.e. a minimal CBOR uint, so it occupies 1-5 bytes depending on magnitude — not a fixed 5-byte `1a xxxxxxxx` field.
- **Naive-implementation trap**: Two traps, and the second is the one that survives casual testing. (a) Using the wrong CRC-32 variant (CRC-32C/Castagnoli, or an unreflected variant) silently produces addresses every conformant peer rejects. (b) Computing the correct CRC-32 over the *wrong byte range* — the natural reading of "CRC of the address body" is the tag-24-wrapped bytestring you just parsed, since that is the thing sitting in the outer array. It is not: strip `d8 18` and the bytestring header first. For `Address0` the two candidates are `0x03F38741` (right) and `0x0036A6EA` (wrong), so this is immediately discriminating. A third trap is assuming the CRC field is always 5 bytes; it is a minimal uint and a small CRC value encodes shorter.
- **Evidence**: `cardano-ledger/eras/byron/ledger/impl/src/Cardano/Chain/Common/CBOR.hs:106-109,125-140` and `libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding.hs:239-240`
  ```haskell
  encodeCrcProtected x =
    Plain.encodeListLen 2 <> encodeUnknownCborDataItem body <> toCBOR (crc32 body)
    where body = Plain.serialize x

  decodeCrcProtected = do
    enforceSize ("decodeCrcProtected: " <> show (typeOf (Proxy :: Proxy a))) 2
    body <- decodeUnknownCborDataItem      -- strips tag 24 + bytestring header
    expectedCrc <- decCBOR
    let actualCrc :: Word32
        actualCrc = crc32 body
    when (actualCrc /= expectedCrc) $ cborError (...)
    toCborError $ decodeFull' byronProtVer body
  ```
- **Consequence if wrong**: Every Byron/bootstrap address produced by a reimplementation using a mismatched CRC variant or byte range is rejected by every conformant peer; on the decode side, every real Byron address is rejected as corrupt, which for a Shelley+ `TxOut` carrying a `BootstrapAddress` is a hard block-validation failure.
- **Test vector**: `Address0` (80 bytes) = `82 d818 5846 <70-byte inner> 1a03f38741`. `crc32(inner)` must equal `0x03F38741`; `crc32(d818 5846 ‖ inner)` gives `0x0036A6EA` and must NOT be what the implementation computes. Second vector, `Address3` (87 bytes, testnet): inner is 77 bytes (`58 4d`), `crc32(inner) = 0x159ACA79`, matching its trailing `1a159aca79`. Negative case: the same `Address0` bytes with the last byte flipped (`…1a03f38740`) must be REJECTED.
- **Existing golden data**: `cardano-ledger/eras/byron/ledger/impl/golden/cbor/common/Address0`, `Address3` (both CRCs recomputed and matched)

### ADR-15: AddrAttributes CBOR map keys — 1=derivation path, 2=network magic; mainnet OMITS key 2 entirely
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the absence of attribute key 2 is the mainnet discriminator that feeds the `WrongNetwork` check
- **Applies to**: Byron era addresses (and Shelley+ `BootstrapAddress`)
- **Behaviour**: `AddrAttributes` (`cardano-ledger/eras/byron/ledger/impl/src/Cardano/Chain/Common/AddrAttributes.hs:83-143`) encodes as a CBOR map with integer keys: `1` -> HD derivation path payload, `2` -> testnet network magic (`Word32`). A mainnet address has **no key-2 entry at all** — `NetworkMainOrStage -> []` (lines 96-119: `networkMagicListWithIndices`). A testnet address always includes key 2. This absence/presence is the network discriminator for Byron addresses (also encoded in `getNetwork` at `cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/Address.hs:175-178`).
- **Naive-implementation trap**: A reimplementer might assume mainnet addresses carry `NetworkMagic=764824073` (or some sentinel) explicitly encoded like testnet does; in fact mainnet is signalled purely by the *absence* of a field, and adding a key-2 entry with the mainnet magic to an address would make it byte-different (and semantically a *different, non-canonical* encoding) from every real mainnet address, though the doc comment for key 1 at lines 73-81 is stale and doesn't even mention key 2 exists (a doc/code drift the reference implementers themselves have).
- **Evidence**: `cardano-ledger/eras/byron/ledger/impl/src/Cardano/Chain/Common/AddrAttributes.hs:96-119`
  ```haskell
  networkMagicListWithIndices = case networkMagic of
    NetworkMainOrStage -> []
    NetworkTestnet x -> [(2, \_ -> serialize byronProtVer x)]
  ```
- **Consequence if wrong**: Wrong network classification of a Byron address -> wrong stake/UTxO attribution, or generating addresses no wallet/explorer recognizes as mainnet.
- **Test vector**: `Address0` (mainnet, no key 2) vs `Address3` (testnet, `NetworkTestnet 9973261`, has key 2) golden files. Ground truth: `Test.Cardano.Chain.Common.Example.exampleAddress` / `exampleAddress4` (`testlib/Test/Cardano/Chain/Common/Example.hs:41-75`).
- **Existing golden data**: `cardano-ledger/eras/byron/ledger/impl/golden/cbor/common/Address0`, `Address3`

### ADR-16: The CBOR encoding of NetworkMagic INSIDE an address attribute differs from standalone NetworkMagic encoding
- **Severity**: VALIDITY
- **Verified**: CORRECTED by review 2026-09-03 — the attribute-2 hex was wrong — 9973261 is `0x982E0D`, so the wire bytes are `02 45 1a00982e0d`
- **Deviation**: MUST-INHERIT — the attribute holds a bare uint inside a bytestring, not the tagged-list form, so the wrong codec fails every testnet Byron address
- **Applies to**: Byron era testnet addresses
- **Behaviour**: A standalone `NetworkMagic` value (used elsewhere, e.g. in protocol handshakes) encodes as a tagged list: `NetworkMainOrStage -> encodeListLen 1 <> encCBOR @Word8 0`, `NetworkTestnet n -> encodeListLen 2 <> encCBOR @Word8 1 <> encCBOR n` (`cardano-ledger/eras/byron/ledger/impl/src/Cardano/Chain/Common/NetworkMagic.hs:60-70`). But *inside* `AddrAttributes` key 2, the value is just `serialize byronProtVer x` where `x :: Word32` is the bare magic number — a plain canonical CBOR unsigned integer, NOT the tagged-list form. Confirmed on decode: `AddrAttributes.hs:139-142` calls `decodeWord32Canonical` directly on the attribute value bytes. Note the extra layer that the `Attributes` container adds: every attribute map value is itself a CBOR bytestring wrapping the serialized payload, so on the wire key 2 appears as `02 45 1a…` — key `02`, then a 5-byte bytestring (`45`) whose content is the bare `1a xxxxxxxx` uint32.
- **Naive-implementation trap**: A reimplementer who has already written a `NetworkMagic` codec for handshakes and reuses it verbatim for address attributes will produce/parse the wrong bytes — this is an easy copy-paste trap because both are semantically "the network magic."
- **Evidence**: `cardano-ledger/eras/byron/ledger/impl/src/Cardano/Chain/Common/AddrAttributes.hs:139-142`
  ```haskell
  2 -> (\deriv -> Just $ acc {aaNetworkMagic = NetworkTestnet deriv})
         <$> toCborError (decodeFullDecoder byronProtVer "NetworkMagic" decodeWord32Canonical v)
  ```
- **Consequence if wrong**: Testnet Byron addresses fail to decode, or decode with the wrong magic value -> wrong network attribution.
- **Test vector**: `Address3`'s key-2 entry is `02 45 1a00982e0d`: the map value is a CBOR bytestring (`45`) whose content is the bare canonical `uint32(9973261) = 1a00982e0d` — not the tagged-list `82 01 1a00982e0d` form used by the standalone `NetworkMagic` codec. (9973261 = `0x00982E0D`; the earlier catalogue value `0x0098414D` is 9978189 and appears nowhere in the goldens.) Second vector: `Address4` holds `a1 02 45 1a00a98de7` — a testnet address with no HD payload, magic `0x00A98DE7` = 11111911. Ground truth: `exampleAddress3` / `exampleAddress4` (`eras/byron/ledger/impl/testlib/Test/Cardano/Chain/Common/Example.hs:74,79`), cross-checked byte-for-byte against the golden files.
- **Existing golden data**: `cardano-ledger/eras/byron/ledger/impl/golden/cbor/common/Address3` (bytes `0x47-0x4D` are the key-2 entry), `Address4`

### ADR-17: AddressHash preimage = Blake2b-224(SHA3-256(canonical CBOR of (AddrType, AddrSpendingData, Attributes)))
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the double hash over canonical CBOR is the address root every implementation must agree on
- **Applies to**: Byron era; and any code deriving a Byron address root hash / bootstrap witness verification
- **Behaviour**: `unsafeAddressHash = abstractHashFromDigest . secondHash . firstHash` (`cardano-ledger/eras/byron/ledger/impl/src/Cardano/Chain/Common/AddressHash.hs:1-26`), where `firstHash = SHA3-256 . serialize(byronProtVer)` and `secondHash = Blake2b-224` of the 32-byte SHA3 digest. The value hashed is the CBOR serialization of `Address'` = `(AddrType, AddrSpendingData, Attributes AddrAttributes)` — a **double hash**, and NOT the tag-24/CRC-wrapped wire bytes of the final address.
- **Naive-implementation trap**: (a) hashing only once (Blake2b-224 directly over the CBOR) instead of double-hashing via SHA3-256 first; (b) hashing the final wire-encoded address (including tag-24 wrapper and CRC) instead of the inner 3-tuple; (c) using a non-canonical CBOR encoding for the 3-tuple — the decoder for `Address'` is explicitly canonical-only (`decodeListLenCanonical`) specifically, per an in-source comment, "so that all implementations agree on the AddressHash" (`Address.hs:131-133`).
- **Evidence**: `cardano-ledger/eras/byron/ledger/impl/src/Cardano/Chain/Common/AddressHash.hs` (constructor) and `Address.hs:131-133`
  ```haskell
  unsafeAddressHash = abstractHashFromDigest . secondHash . firstHash
    where
      firstHash = CryptoHash.hashlazy . serialize byronProtVer   -- SHA3-256
      secondHash = CryptoHash.hash                                -- Blake2b-224
  ```
- **Consequence if wrong**: Wrong Byron address root hash -> addresses that don't match reference wallets/explorers -> funds sent to an address nobody can spend from, or bootstrap-witness verification failure (chain divergence if produced in a block).
- **Test vector**: `Address0` golden's `addrRoot` field = `abeaaa8f95c4529bb494e648c2e8e3522713f466a9dec1f1decea1b7` (28 bytes). Ground truth: recompute by CBOR-encoding `(ATVerKey, VerKeyASD <32-byte test key>, Attributes{aaVKDerivationPath=Nothing, aaNetworkMagic=NetworkMainOrStage})` canonically, SHA3-256, then Blake2b-224, and compare.
- **Existing golden data**: `cardano-ledger/eras/byron/ledger/impl/golden/cbor/common/Address0`

### ADR-18: `bootstrapKeyHash` reinterprets the 28-byte Byron root hash directly as a Shelley KeyHash (size coincidence, not a re-hash)
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the reinterpreted Byron root is the payment credential a bootstrap UTxO is spent against
- **Applies to**: Shelley+ eras, wherever a bootstrap-address payment credential is compared/used as a `KeyHash 'Payment`
- **Behaviour**: `bootstrapKeyHash (BootstrapAddress byronAddress) = KeyHash hash` where `hash = fromMaybe (error ...) $ Hash.hashFromBytes (Byron.abstractHashToBytes (Byron.addrRoot byronAddress))` (`cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/Address.hs:400-409`). This works ONLY because Blake2b-224 (28 bytes, the Byron `AddressHash` size) exactly equals the byte width of a Shelley `KeyHash`'s underlying `ADDRHASH` (also Blake2b-224, 28 bytes) — it is a raw byte reinterpretation, not a fresh hash computation.
- **Naive-implementation trap**: A reimplementer might assume a bootstrap address's payment credential requires re-deriving a KeyHash from a public key the normal Shelley way (hash the verification key bytes) — but for Byron addresses embedded via `AddrBootstrap`, the "KeyHash" IS the Byron `AddressHash` reinterpreted, and any hash-size mismatch (e.g. if a reimplementer's `ADDRHASH` differed from Byron's `AddressHash` size) would silently corrupt or crash this bytes reinterpretation.
- **Evidence**: `cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/Address.hs:400-409`
  ```haskell
  bootstrapKeyHash (BootstrapAddress byronAddress) =
    let root = Byron.addrRoot byronAddress
        bytes = Byron.abstractHashToBytes root
        !hash = fromMaybe (error "bootstrapKeyHash: incorrect hash length") $ Hash.hashFromBytes bytes
     in KeyHash hash
  ```
- **Consequence if wrong**: Wrong payment-credential identity for bootstrap-address UTxOs -> wrong stake/spending-authorization checks -> chain divergence if a reimplementation is used for validation.
- **Test vector**: Using `Address0`'s `addrRoot = abeaaa8f95c4529bb494e648c2e8e3522713f466a9dec1f1decea1b7`, the corresponding Shelley `KeyHash` bytes (hex) must be byte-identical to this root hash.
- **Existing golden data**: `cardano-ledger/eras/byron/ledger/impl/golden/cbor/common/Address0` (root hash); no golden vector found specifically pairing it with a `KeyHash` value.

### ADR-19: Attribute-size limits differ by era/layer — Byron tx validation caps unknown attrs at < 128 bytes; the Shelley+ UTXO rule caps (HD-derivation payload + unknown attrs) at <= 64 bytes — DO NOT conflate the two numbers
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CORRECTED by review 2026-09-03 — citations corrected to `Validation.hs:249-250,281-296` and `Utxo.hs:551-565`, and the per-era scope of each check stated
- **Deviation**: MUST-INHERIT — the two limits differ in bound, direction and scope, and each decides acceptance in its own era
- **Applies to**: Byron era (128-byte check) vs Shelley era onward (64-byte check), for TxOuts containing a `BootstrapAddress`
- **Behaviour**: Two distinct, non-interchangeable checks. Both are **unconditional within their era** — neither is protocol-version-gated.
  1. **Byron era.** `validateTx` (`cardano-ledger/eras/byron/ledger/impl/src/Cardano/Chain/UTxO/Validation.hs:241-255`) checks the transaction's own attributes at lines 249-250: `unknownAttributesLength (txAttributes tx) < 128 \`orThrowError\` TxValidationUnknownAttributes`. Separately, `validateTxOutNM` (`Validation.hs:281-296`) checks each output's *address* attributes at lines 288-289: `unknownAttributesLength (addrAttributes (txOutAddress txOut)) < 128 \`orThrowError\` TxValidationUnknownAddressAttributes`. Both count ONLY the unparsed/leftover attribute-map entries (`attrRemain`), and both are strict `<`, so the accepted range is 0..127 bytes. (`Validation.hs:90-105` is the `TxValidationError` sum type, not the checks.)
  2. **Shelley era onward.** `validateOutputBootAddrAttrsTooBig` (`cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Utxo.hs:551-565`) rejects when `bootstrapAddressAttrsSize addr > 64` (line 562). `bootstrapAddressAttrsSize` (`libs/cardano-ledger-core/src/Cardano/Ledger/Address.hs:334-340`) is `maybe 0 payloadLen derivationPath + Byron.unknownAttributesLength attrs` — it counts BOTH the known HD-derivation-path payload AND the unknown attrs, a strictly larger quantity than the Byron check's scope. The predicate is `>`, so the accepted range is 0..64 bytes. The Shelley function is invoked directly by the Allegra (`eras/allegra/impl/src/Cardano/Ledger/Allegra/Rules/Utxo.hs:221`), Alonzo (`eras/alonzo/.../Rules/Utxo.hs:565`), Babbage (`eras/babbage/.../Rules/Utxo.hs:407`) and Dijkstra (`eras/dijkstra/.../Rules/Utxo.hs:434`, and `SubUtxo.hs:250`) UTXO rules; Mary and Conway inherit their predecessor's rule. It is called from the Shelley UTXO rule at `Utxo.hs:404`.
- **Naive-implementation trap**: Applying the Byron 128-byte unknown-attrs-only rule to a Shelley-era TxOut (or vice versa) either over- or under-rejects transactions. The two checks look symmetric but differ on THREE axes at once: the limit (127 vs 64), the comparison direction (`< 128` accept vs `> 64` reject), and — the easiest to miss — the *scope* of what is counted (unknown attrs only vs HD payload plus unknown attrs). A bootstrap address with a 34-byte HD payload and 40 bytes of unknown attrs passes the Byron check (40 < 128) and fails the Shelley one (74 > 64).
- **Evidence**: `cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Utxo.hs:555-565`
  ```haskell
  validateOutputBootAddrAttrsTooBig outputs =
    failureOnNonEmpty outputsAttrsTooBig OutputBootAddrAttrsTooBig
    where
      outputsAttrsTooBig =
        filter
          ( \txOut -> case txOut ^. bootAddrTxOutF of
              Just addr -> bootstrapAddressAttrsSize addr > 64
              _ -> False
          )
          (toList outputs)
  ```
  `cardano-ledger/eras/byron/ledger/impl/src/Cardano/Chain/UTxO/Validation.hs:288-289`
  ```haskell
  unknownAttributesLength (addrAttributes (txOutAddress txOut))
    < 128
    `orThrowError` TxValidationUnknownAddressAttributes
  ```
- **Consequence if wrong**: Valid transactions with bootstrap-address outputs rejected, or invalid ones accepted, in whichever era's rule was mis-transcribed -> block-validation divergence. Because both checks are unconditional within their era, there is no protocol-version escape hatch to hide the mistake behind.
- **Test vector**: Four boundary cases, all decisive:
  - Shelley+: a `BootstrapAddress` whose HD-payload length plus unknown-attrs length totals exactly **64** must be ACCEPTED; exactly **65** must be REJECTED with `OutputBootAddrAttrsTooBig`.
  - Byron: a `TxOut` address with exactly **127** bytes of unknown attributes must be ACCEPTED; exactly **128** must be REJECTED with `TxValidationUnknownAddressAttributes`. The same two lengths on the *transaction's* own attributes give `TxValidationUnknownAttributes` (a different error constructor, same limit).
  - Scope discriminator: a bootstrap address with a 34-byte key-1 HD payload and 40 bytes of unknown attrs — accepted by Byron (40 < 128), rejected by Shelley+ (74 > 64). An implementation that counts only unknown attrs in the Shelley rule accepts it and diverges.
- **Existing golden data**: NONE located in either pass; check `eras/shelley/test-suite` for `OutputBootAddrAttrsTooBig` and `eras/byron/ledger/impl/test` for `TxValidationUnknownAddressAttributes` coverage.

### ADR-20: Byron address golden test vector, fully decoded (ground truth for CBOR shape + hash + CRC)
- **Severity**: INTEROP (reference data, not itself a bug)
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the byte-exact vector pins the Byron wire shape, CRC field and root hash
- **Applies to**: Byron era
- **Behaviour**: `cardano-ledger/eras/byron/ledger/impl/golden/cbor/common/Address0` corresponds to `exampleAddress` in `testlib/Test/Cardano/Chain/Common/Example.hs:41-46` (mainnet, HD payload absent — wait: per ADR-15, mainnet omits attribute key 2 but the derivation-path key 1 IS present for this vector; see hex breakdown below).
- **Naive-implementation trap**: N/A — this is a concrete byte-exact test vector to validate a from-scratch decoder/encoder against, listed here so it isn't re-derived by hand incorrectly.
- **Evidence**: `eras/byron/ledger/impl/golden/cbor/common/Address0` and
  `eras/byron/ledger/impl/testlib/Test/Cardano/Chain/Common/Example.hs:41-46`.
  **The golden file is not raw CBOR.** It is a text hex-dump, five lines of
  `<offset>: <32 hex digits>`; a reader that loads it as bytes gets 185 bytes of ASCII, not the
  80-byte address. Strip the `NN: ` prefixes and concatenate. Reconstruction re-verified
  2026-09-07 against the file and confirmed byte-identical (80 bytes), and the structure
  re-checked with `tools/cbor_inspect.py`: `array(2)[tag(24)(bytes[70]), uint 66291521]`,
  where 66291521 = `0x03F38741`, the trailing CRC. Full hex:
  ```
  82 d818 5846 83 581c abeaaa8f95c4529bb494e648c2e8e3522713f466a9dec1f1decea1b7
     a1 01 5822 5820 7447346a61306b466a4f38717a616932365a4d5055454a66457931356f78356b
     00
  1a03f38741
  ```
  (outer array-2, tag-24, bytestring len 0x46=70 wrapping: inner array-3 = addrRoot(28B) / Attributes-map{1: 34-byte HD payload blob} / addrType=0x00 (ATVerKey); then trailing CRC `0x03F38741`)
- **Consequence if wrong**: N/A (reference data).
- **Test vector**: Full hex above must decode to the structure shown; flipping any byte in the CRC field must be REJECTED (ADR-14); flipping the tag byte `d818`->`d819` must be REJECTED (ADR-13).
- **Existing golden data**: `cardano-ledger/eras/byron/ledger/impl/golden/cbor/common/Address0` (also `Address1`-`Address4`, `AddrSpendingData_VerKey`, `AddrSpendingData_Redeem`, `AddrType_R`, `AddrType_VK` in the same directory)

### ADR-21: `AddrType`/`AddrSpendingData` decode canonically and reject unknown tags; tag 1 ("script") is reserved-but-dead
- **Severity**: VALIDITY
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — tag 1 must be a hard decode error, not a recognised-but-unsupported variant
- **Applies to**: Byron era
- **Behaviour**: `Address'` (`cardano-ledger/eras/byron/ledger/impl/src/Cardano/Chain/Common/Address.hs:134-138`), `AddrSpendingData` (`AddrSpendingData.hs:73-113`), and `AddrType` (`AddrSpendingData.hs`) all use canonical-only decode primitives (`decodeListLenCanonical`, `decodeWord8Canonical`) and reject any tag other than 0 (`VerKeyASD`/`ATVerKey`) or 2 (`RedeemASD`/`ATRedeem`) via `DecoderErrorUnknownTag`. In-source comment: "Tag 1 was previously used for scripts, but never appeared on the chain" (`AddrSpendingData.hs:66,101`) — i.e. tag 1 is historically reserved but was never actually used, and a decoder must still reject it as unknown (not specially recognize-and-ignore it).
- **Naive-implementation trap**: Implementing tag 1 as a recognized-but-unsupported "script address" variant (since the comment mentions scripts) rather than an outright decode error — the reference decoder treats it identically to any other unknown tag: a hard rejection.
- **Evidence**: `cardano-ledger/eras/byron/ledger/impl/src/Cardano/Chain/Common/AddrSpendingData.hs:66,101` (comment: "Tag 1 was previously used for scripts, but never appeared on the chain")
- **Consequence if wrong**: Either accepting an invalid address (if tag 1 is wrongly treated as valid) or crashing/misclassifying instead of cleanly rejecting.
- **Test vector**: An `AddrSpendingData` CBOR value tagged `1` (any payload) must be REJECTED. Ground truth: attempt decode via `cardano-ledger`'s `Test.Cardano.Chain.Common.Example` types + `decodeFull'`.
- **Existing golden data**: `cardano-ledger/eras/byron/ledger/impl/golden/cbor/common/AddrSpendingData_VerKey`, `AddrSpendingData_Redeem` (positive vectors only; no golden "tag 1 rejected" vector found).


## 3. Hash types and SafeHash preimage construction

### ADR-22: Two hash-size regimes: HASH = Blake2b-256 (32 bytes) for "everything", ADDRHASH = Blake2b-224 (28 bytes) for addresses/key-hashes
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CORRECTED by review 2026-09-03 — the Blake2b-256 digest of the empty string was missing its final hex digit
- **Deviation**: MUST-INHERIT — 28 versus 32 bytes decides every `KeyHash`, `ScriptHash` and `TxId`
- **Applies to**: all eras
- **Behaviour**: `type HASH = Hash.Blake2b_256` (`cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/Hashes.hs:119`, with comment lines 117-118: "Hashing algorithm used for hashing everything, except addresses, for which `ADDRHASH` is used"), `type ADDRHASH = Hash.Blake2b_224` (`cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/Keys/Internal.hs:132`). Confirmed at the primitive level in cardano-base: `SizeHash Blake2b_224 = 28` and `SizeHash Blake2b_256 = 32` (`cardano-base/cardano-crypto-class/src/Cardano/Crypto/Hash/Blake2b.hs:27,32`).
- **Naive-implementation trap**: Using one hash width everywhere (e.g. always 32 bytes) breaks every `KeyHash`/`ScriptHash` (which must be 28). Conversely using 28 bytes everywhere breaks `TxId`/`DataHash`/`TxAuxDataHash` etc (which must be 32). This is the single most fundamental "which hash size" question and it is type-indexed per hash-tag `i`, not globally fixed.
- **Evidence**: `cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/Hashes.hs:117-119`
  ```haskell
  -- | Hashing algorithm used for hashing everything, except addresses, for
  -- which `ADDRHASH` is used.
  type HASH = Hash.Blake2b_256
  ```
- **Consequence if wrong**: Wrong hash -> wrong TxId / wrong KeyHash / wrong ScriptHash -> every downstream reference to that hash breaks; chain divergence if used for validation.
- **Test vector**: Blake2b-224("") = `836cc68931c2e4e3e838602eca1902591d216837bafddfe6f0c8cb07` (28 bytes, 56 hex digits); Blake2b-256("") = `0e5751c026e543b2e8ab2eb06099daa1d1e5df47778f7787faab45cdf12fe3a8` (32 bytes, 64 hex digits — the earlier catalogue value ended `…12fe3a` and was 63 digits, i.e. a hex digit short). Both recomputed with `hashlib.blake2b(b"", digest_size=28/32)`. Ground truth: any standard Blake2b implementation / RFC 7693 test vectors. Note that these are unkeyed Blake2b with the digest length set to 28 or 32 — NOT a truncation of Blake2b-512, which gives different bytes.
- **Existing golden data**: `cardano-ledger/libs/cardano-ledger-binary/testlib/Test/Cardano/Ledger/Binary/Golden.hs`, `Plain/Golden.hs`

### ADR-23: Full hash-type inventory, with one inconsistency (VRF key hash uses HASH not ADDRHASH) and one non-typed exception (PoolMetadataHash)
- **Severity**: INTEROP
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the per-type widths, `VRFVerKeyHash` at 32 bytes included, decide the bytes hashed and compared
- **Applies to**: all eras
- **Behaviour**: Inventory (all in `Hashes.hs` unless noted):
  - `ScriptHash = Hash.Hash ADDRHASH EraIndependentScript` — 28 bytes (`Hashes.hs:169-170`)
  - `KeyHash r = Hash.Hash ADDRHASH (VerKeyDSIGN DSIGN)` — 28 bytes, parametrized over 11 `KeyRole`s (`Keys/Internal.hs:135-137`, roles at `71-82`: GenesisRole, GenesisDelegate, Payment, Staking, StakePool, BlockIssuer, Witness, DRepRole, HotCommitteeRole, ColdCommitteeRole, Guard)
  - `TxId = SafeHash EraIndependentTxBody` — underlying 32-byte `Hash.Hash HASH i` (`TxIn.hs:64`)
  - `TxAuxDataHash = SafeHash EraIndependentTxAuxData` — 32 bytes (`Hashes.hs:222-224`)
  - `DataHash = SafeHash EraIndependentData` — 32 bytes (`Hashes.hs:144`)
  - `VRFVerKeyHash r = Hash.Hash HASH KeyRoleVRF` — **32 bytes, uses `HASH` not `ADDRHASH`** despite conceptually being a "key hash" like `KeyHash` (`Hashes.hs:196-198`) — an inconsistency worth calling out explicitly since every other "*Hash of a key*" type in the inventory is 28 bytes.
  - `ScriptIntegrityHash = SafeHash EraIndependentScriptIntegrity` — 32 bytes (`cardano-ledger/eras/alonzo/impl/src/Cardano/Ledger/Alonzo/TxBody.hs:125`)
  - `AnchorDataHash = SafeHash AnchorData` — 32 bytes (`cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/BaseTypes.hs:985-991`)
  - `HashHeader = Hash.Hash HASH EraIndependentBlockHeader` — 32 bytes (`Hashes.hs:380`)
  - `PoolMetadataHash`: **not a distinct hash newtype at all** — stored as `pmHash :: !ByteArray` inside `PoolMetadata`, an untyped raw byte array with NO compile-time size tag (`cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/State/StakePool.hs:322-324`); see ADR-30 for its runtime size enforcement.
  - Byron `GenesisHash = Hash Raw`, Byron's own separate hash type (`cardano-ledger/eras/byron/ledger/impl/src/Cardano/Chain/Genesis/Hash.hs:16-19`), outside the SafeHash architecture entirely.
- **Naive-implementation trap**: Assuming `PoolMetadataHash` is a fixed-size, type-safe 32-byte hash like everything else — it is actually an unvalidated (pre-PV-4) or 32-byte-capped (post-PV-4, see ADR-30) raw byte array. Also assuming `VRFVerKeyHash` is 28 bytes "because it's a key hash" — it's 32.
- **Evidence**: see file:line citations above, e.g. `cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/Hashes.hs:196-198`
  ```haskell
  type VRFVerKeyHash r = Hash.Hash HASH KeyRoleVRF
  ```
- **Consequence if wrong**: Wrong hash-size assumption in a typed reimplementation -> either compile-time-impossible-to-represent values, or runtime truncation/padding bugs.
- **Test vector**: N/A (structural).
- **Existing golden data**: NONE specifically enumerated; see general golden infra above.

### ADR-24: `hashAnnotated` / `SafeToHash.originalBytes` prepends NOTHING — no tag byte, no domain separator, no era marker
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — adding a domain-separation tag produces a hash that never matches the chain's
- **Applies to**: all eras, all `SafeHash`-based hash types
- **Behaviour**: `class SafeToHash t where originalBytes :: t -> ByteString` (`cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/Hashes.hs:341-343`); default hash construction `makeHashWithExplicitProxys _ x = SafeHash $ Hash.castHash (Hash.hashWith originalBytes x)` (`Hashes.hs:352`) hashes `originalBytes x` directly with zero prepended bytes. Base instances: `ShortByteString -> fromShort` (`Hashes.hs:355`), `ByteString -> id` (`Hashes.hs:359`), `Hash h i -> Hash.hashToBytes` (`Hashes.hs:363`, comment: "Hash of a hash... Do you even hash?"). The dominant real-world instance is `MemoBytes t`: `originalBytes = fromShort . mbBytes` (`cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/MemoBytes/Internal.hs:199-201`) — no tag, no era marker, no domain separator anywhere in this chain.
- **Naive-implementation trap**: A reimplementer with a cryptography background will very reasonably assume Cardano prepends a domain-separation tag byte before hashing different object types (this is common best practice, e.g. as TLS/Signal protocols do) — it does NOT. The hash preimage is exactly the object's own serialized bytes, nothing more. Adding a tag byte "for safety" produces a hash that will never match the reference chain's hash for that same logical object.
- **Evidence**: `cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/Hashes.hs:341-352`
  ```haskell
  class SafeToHash t where
    originalBytes :: t -> ByteString
  ...
  makeHashWithExplicitProxys _ x = SafeHash $ Hash.castHash (Hash.hashWith originalBytes x)
  ```
- **Consequence if wrong**: Every SafeHash-derived value (TxId, DataHash, TxAuxDataHash, ScriptIntegrityHash, AnchorDataHash...) computed by the reimplementation is wrong -> wrong hash, chain divergence.
- **Test vector**: Given any known TxBody CBOR bytes and its known reference TxId, Blake2b-256(rawTxBodyBytes) with NO prefix must equal the TxId. See ADR-25's test vector guidance.
- **Existing golden data**: `cardano-ledger/eras/alonzo/impl/golden/tx.cbor`, `translations.cbor`; per-era `golden/` directories under each `eras/*/impl/`.

### ADR-25: TxId = hash of the EXACT wire bytes of the TxBody (via cached Annotator bytes), NOT a canonical re-encoding
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — re-encoding the body before hashing gives a different `TxId` for any non-canonical wire encoding
- **Applies to**: all eras (Shelley onward; Byron has its own hash — see ADR-31)
- **Behaviour**: `txIdTxBody = TxId . hashAnnotated` (`cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/Core.hs:667`). `hashAnnotated` -> `originalBytes` on the `MemoBytes`-backed TxBody -> `mbBytes`, populated at decode time by `decodeMemoized`: `Annotated rawType lazyBytes <- decodeAnnotated rawTypeDecoder; pure $! mkMemoBytesForce rawType lazyBytes` (`cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/MemoBytes/Internal.hs:302-304`), where `lazyBytes` is captured via `withSlice`, recording the **exact byte range consumed off the wire** (`MemoBytes/Internal.hs:172-177`). **Two non-canonical-but-decodable CBOR encodings of the identical logical TxBody produce two DIFFERENT TxIds.** This is load-bearing for consensus.

  **Reconciliation with ADR-09.** ADR-09 says a pointer address's bytes are replaced by a canonical re-serialisation. That does not weaken this finding: the replacement happens in the `CompactAddr` the `TxOut` stores, a separate value, while the TxBody's `MemoBytes` slice keeps the transmitted bytes untouched — overlong pointer varints (ADR-06) and pre-Babbage trailing junk (ADR-04) are all inside the TxId preimage. The per-shape table in ADR-09 states exactly when each store diverges from the wire. Practical rule: keep the TxBody's wire bytes for `TxId`, and never recompute a TxId from re-serialised TxOuts.
- **Naive-implementation trap**: A reimplementer who parses a TxBody into a structured object and then re-serializes it canonically before hashing (a very natural thing to do in a clean-room implementation, especially one using an off-the-shelf CBOR library that doesn't preserve original bytes) will compute the WRONG TxId whenever the wire encoding wasn't already canonical — this can happen for old transactions, hand-crafted transactions, or transactions from tooling with different CBOR-encoding choices (e.g. definite vs indefinite length arrays/maps, alternate integer encodings).
- **Evidence**: `cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/Core.hs:667` and `cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/MemoBytes/Internal.hs:302-304`
  ```haskell
  txIdTxBody :: EraTxBody era => TxBody era -> TxId
  txIdTxBody = TxId . hashAnnotated
  ```
  ```haskell
  Annotated rawType lazyBytes <- decodeAnnotated rawTypeDecoder
  pure $! mkMemoBytesForce rawType lazyBytes
  ```
- **Consequence if wrong**: Wrong TxId -> wrong TxIn references in downstream transactions fail to resolve -> UTxO-set divergence -> chain-halting bug for a reimplementation node, or funds appearing unspendable.
- **Test vector**: `cardano-ledger/eras/conway/impl/golden/tx.cbor` is 6947 bytes and begins `84 b4 00 d9 0102 …`: the outer `84` is the 4-element transaction array, so the TxBody occupies bytes **`[1, 5911)`** — 5910 bytes, starting at the `b4` map header. `Blake2b-256` over exactly that span, with no prefix, gives

  ```
  b5380ee4e37f4a0099113855696b2c4f883a9cf66325b8b0e1df9487c965bd65
  ```

  recomputed here and reproducible with `hashlib.blake2b(data[1:5911], digest_size=32)`.

  **Two warnings about this vector.** First, **the repository states no id for this transaction**, so the value above holds *by definition* rather than by an independent golden: the file is produced by `cborAnnGoldenSpec … "golden/tx.cbor" (eraProtVerLow @era) (exampleTx @era)` (`libs/cardano-ledger-core/testlib/Test/Cardano/Ledger/Era.hs:164-168`) and no test asserts its id. The definition it satisfies is itself confirmed from code (`Core.hs:667`, `MemoBytes/Internal.hs:302-304`), so the digest is the right cross-check for "did I slice and hash the body correctly", but it is not independent confirmation of the *definition*. Second, **the golden's two vkey witnesses do not sign that body**, so this file must NOT be reused as a signature-verification vector: `exampleShelleyBasedTx` signs the base body (`eras/shelley/impl/testlib/Test/Cardano/Ledger/Shelley/Examples.hs:374`) and `exampleConwayTx` then mutates it (`eras/conway/impl/testlib/Test/Cardano/Ledger/Conway/Examples.hs:116-121`, e.g. `feeTxBodyL .~ Coin 3`), so the signatures are over a superseded body. Verified: neither witness key (`8a88e3dd…`, and `3b6a27bc…`, the all-zero-seed key) verifies over `b5380ee4…`. Treat it as a serialization vector only.

  Malformed-but-must-still-hash-correctly case: any valid-but-non-canonical CBOR TxBody (e.g. using an indefinite-length array where canonical form would use definite-length) must hash to a DIFFERENT TxId than its canonically-re-encoded counterpart — i.e., "malformed but decodable" here is about CBOR canonicity, not validity; both variants are individually valid inputs producing correctly-different outputs, which is itself the trap.
- **Existing golden data**: `cardano-ledger/eras/conway/impl/golden/tx.cbor` (6947 bytes; body span and digest above), `cardano-ledger/eras/alonzo/impl/golden/tx.cbor`, `cardano-ledger/eras/alonzo/test-suite/golden/hex-block-node-issue-4228.cbor` (139,322 bytes; named after a specific node issue — plausibly a historical decode/hash regression vector, worth follow-up by whoever picks this up). No recorded TxId accompanies any of them.

### ADR-26: `hashKey` (KeyHash) preimage = raw 32-byte Ed25519 verkey bytes, Blake2b-224, no prefix
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — hashing the CBOR-wrapped verkey yields the wrong credential
- **Applies to**: all eras
- **Behaviour**: `hashKey (VKey vk) = KeyHash $ DSIGN.hashVerKeyDSIGN vk` (`cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/Keys/Internal.hs:158-159`). In cardano-base: `hashVerKeyDSIGN = hashWith rawSerialiseVerKeyDSIGN` (`cardano-base/cardano-crypto-class/src/Cardano/Crypto/DSIGN/Class.hs:124-125`) — hashes `rawSerialiseVerKeyDSIGN vk` (the raw 32-byte Ed25519 public key, no CBOR wrapping) with `ADDRHASH` (Blake2b-224), truncating to 28 bytes.
- **Naive-implementation trap**: Hashing the CBOR-encoded verkey (which would add a bytestring-length prefix byte) instead of the raw 32-byte key produces the wrong KeyHash.
- **Evidence**: `cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/Keys/Internal.hs:158-159`
  ```haskell
  hashKey (VKey vk) = KeyHash $ DSIGN.hashVerKeyDSIGN vk
  ```
- **Consequence if wrong**: Wrong KeyHash -> wrong payment/staking credential -> wrong UTxO/stake attribution.
- **Test vector**: Any known Ed25519 pubkey + its known KeyHash (many available from mainnet block data / cardano-cli `key-hash` output). Ground truth: `Blake2b-224(raw_32_byte_pubkey)`.
- **Existing golden data**: NONE specifically located in this pass; cross-reference cardano-cli address/key golden tests (out of scope here).

### ADR-27: `ScriptIntegrityHash` preimage is a hand-built concatenation (NOT a `MemoBytes`/wire-bytes hash) — empty datum set contributes ZERO bytes, not an empty-CBOR-encoding
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — an empty datum set contributes zero bytes, and the concatenation is the script-integrity-hash preimage
- **Applies to**: Alonzo era onward, for any transaction with Plutus scripts
- **Behaviour**: `eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Tx.hs:388-394`:
  ```haskell
  instance Era era => SafeToHash (ScriptIntegrity era) where
    originalBytes (ScriptIntegrity m d l) =
      let dBytes = if null (d ^. unTxDatsL) then mempty else originalBytes d
          lBytes = serialize' (eraProtVerLow @era) (encodeLangViews l)
       in originalBytes m <> dBytes <> lBytes
  ```
  Comment at `Tx.hs:386-387`: "ScriptIntegrity is not transmitted over the network... we must use a reproducible serialization." This is the ONE exception to the general "hash the exact wire bytes" rule (ADR-25) — `ScriptIntegrity` is constructed and reproducibly re-serialized purpose-built for hashing, since it's never itself transmitted. Critically: if the datum set `d` is empty, its contribution is `mempty` (literally zero bytes appended), NOT a CBOR-encoded empty set/map (which would be 1+ bytes, e.g. `80` or `a0`).
- **Naive-implementation trap**: A reimplementer who always serializes `d` (even when empty, producing a non-empty CBOR encoding of an empty collection) produces the wrong `ScriptIntegrityHash` and rejects/produces invalid Alonzo+ transactions containing Plutus scripts but no datums.
- **Evidence**: `cardano-ledger/eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Tx.hs:386-394` (quoted above)
- **Consequence if wrong**: Wrong script-integrity hash -> Plutus transaction rejected as invalid (script data hash mismatch) even though scripts/redeemers/cost models are otherwise correct.
- **Test vector**: Construct a `ScriptIntegrity` with `m` (redeemers) present, `d` (datums) EMPTY, `l` (language views) present — the datum contribution to the hash preimage must be the empty string, verified by comparing the resulting hash against one computed with `d` omitted from the concatenation entirely (they must be identical) versus one computed with `d` CBOR-encoded-empty appended (must differ).
- **Existing golden data**: `cardano-ledger/eras/alonzo/impl/golden/tx.cbor` (contains a Plutus tx exercising ScriptIntegrityHash — not confirmed whether it has an empty datum set specifically).

### ADR-28: PlutusV1 "double-bagging" language-view encoding bug — deliberately preserved for ScriptIntegrityHash compatibility
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the double-bagged encoding is what every mainnet PlutusV1 transaction's `script_data_hash` was computed over
- **Applies to**: Alonzo era onward, ONLY for PlutusV1 scripts (PlutusV2/V3/V4 use the corrected encoding)
- **Behaviour**: `eras/alonzo/impl/src/Cardano/Ledger/Alonzo/PParams.hs:555-568`:
  ```haskell
  getLanguageView pp lang =
    case lang of
      PlutusV1 ->
        LangDepView -- The silly double bagging is to keep compatibility with a past bug
          (serialize' version (serialize' version lang))
          (serialize' version costModelEncoding)
      PlutusV2 -> latestLangDepView
      ...
    where
      latestLangDepView = LangDepView (serialize' version lang) costModelEncoding
  ```
  For PlutusV1 ONLY, the language-tag key is CBOR-encoded TWICE (a CBOR bytestring wrapping a CBOR-encoded tag) before being folded into the `ScriptIntegrityHash` preimage; PlutusV2+ encode it once. Companion bug at `PParams.hs:539-551` (`encodeCostModel`): PlutusV1 cost models are serialized with `encodeFoldableAsIndefLenList` (non-canonical, indefinite-length CBOR list) specifically because "the map of languages to cost models was mistakenly encoded using an indefinite CBOR map... when computing the script integrity hash," while PlutusV2+ use `encodeFoldableAsDefLenList` (canonical definite-length).
- **Naive-implementation trap**: A reimplementer computing `ScriptIntegrityHash` for a PlutusV1-only transaction using "obviously correct" canonical/single-encoded CBOR for both the language tag and cost model will get a HASH MISMATCH against every real PlutusV1 transaction on mainnet. This is an intentionally-preserved historical bug, not a hypothetical edge case — PlutusV1 transactions exist on mainnet today and must still validate.
- **Evidence**: `cardano-ledger/eras/alonzo/impl/src/Cardano/Ledger/Alonzo/PParams.hs:555-568` (quoted above), companion at `539-551`
- **Consequence if wrong**: All historical PlutusV1 transactions fail to re-validate under a from-scratch reimplementation -> chain-sync failure or incorrect rejection of historically-valid blocks.
- **Test vector**: Compute `ScriptIntegrityHash` for a transaction using only PlutusV1 scripts both (a) the buggy double-bagged/indefinite-length way and (b) the "obviously correct" way — (a) must match the real on-chain hash, (b) must NOT. Ground truth: any real mainnet PlutusV1 transaction's `script_data_hash` field, cross-checked via `cardano-cli` or a DB-sync record.
- **Existing golden data**: NONE specifically located for this exact case in this pass; likely present in `cardano-ledger/eras/alonzo/impl/test-suite` PParams/cost-model tests — worth follow-up.

### ADR-29: `AnchorDataHash` hashes arbitrary off-chain fetched content, not ledger CBOR — decode path also PV-gated
- **Severity**: VALIDITY
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — `Anchor` decodes as part of a transaction, so its acceptance set is fixed; only the content it names sits outside the ledger
- **Applies to**: Conway era onward (governance actions/votes/DReps/committee), and any PV >= 12 decode path
- **Behaviour**: `AnchorData` is `newtype AnchorData = AnchorData ByteString deriving newtype (SafeToHash)` with `instance HashAnnotated AnchorData AnchorData` (`cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/BaseTypes.hs:985-991`). An `Anchor` (governance-action/vote metadata) pairs a URL with `SafeHash AnchorData` — the hash covers WHATEVER RAW BYTES are fetched from that URL (e.g. a JSON governance-metadata document), entirely outside CBOR/ledger serialization; the ledger itself never fetches this content, only stores/checks the hash a submitter provides against content a client fetches separately. Also: `Anchor`'s `DecCBOR` instance branches by protocol version — `ifDecoderVersionAtLeast (natVersion @12) decodeAnchor $ decode $ RecD Anchor <! From <! From` (`BaseTypes.hs:1002-1006`) — two different decode code paths gated on `PV >= 12`.
- **Naive-implementation trap**: Assuming `AnchorDataHash` follows the same "hash the CBOR wire bytes" pattern as other ledger hashes (ADR-24/H4) — it doesn't; it's a hash over external, non-CBOR content whose byte-exactness depends on how that content is fetched/transmitted (encoding, line endings, BOM, etc, all matter and are outside ledger control). Also assuming a single decode path across all protocol versions when PV 12 changed it.
- **Evidence**: `cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/BaseTypes.hs:985-991, 1002-1006`
  ```haskell
  newtype AnchorData = AnchorData ByteString deriving newtype (SafeToHash)
  instance HashAnnotated AnchorData AnchorData
  ```
- **Consequence if wrong**: Governance-anchor hash validation mismatches are a metadata-integrity check only (not consensus-breaking on their own beyond whatever downstream governance rules key off it), but a wrong decode path pre/post PV-12 could reject valid governance actions.
- **Test vector**: N/A generically (content-dependent). The version-12 decoder swap is now settled: both branches are a fixed 2-element record over the same components and accept the same inputs (ADR-55), so no version-gated `Anchor` dispatch is needed in a reimplementation.
- **Existing golden data**: NONE located in this pass for Anchor/AnchorData specifically.

### ADR-30: PoolMetadataHash size is UNVALIDATED before protocol version 4.0, capped at 32 bytes only from PV > 4.0 onward
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — applying the 32-byte cap unconditionally rejects early-Shelley pool registrations that are on chain
- **Applies to**: Shelley era, protocol-version-gated (`pv > ProtVer 4 0`)
- **Behaviour**: `restrictPoolMetadataHash pv = pv > ProtVer (natVersion @4) 0` (`cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/SoftForks.hs:11-14`). Used in the Shelley POOL rule (`cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Pool.hs:245-250`):
  ```haskell
  when (SoftForks.restrictPoolMetadataHash pv) $
    forM_ sppMetadata $ \pmd ->
      let s = sizeofByteArray $ pmHash pmd
       in s <= fromIntegral (hashSize ([] @HASH)) ?! injectFailure (PoolMedataHashTooBig sppId s)
  ```
  Before PV > 4.0 (i.e. early Shelley), `pmHash` (a raw, untyped `ByteArray` — see ADR-23) could be ANY LENGTH and was accepted on-chain unchecked; only from PV 4.0 onward is a pool registration rejected if the metadata hash exceeds 32 bytes.
- **Naive-implementation trap**: A reimplementer validating historical pool-registration certificates (replaying from genesis, or building a general-purpose validator) who applies the 32-byte cap unconditionally will reject historically-valid early-Shelley pool registrations that had oversized (or undersized) "hash" values. This must be gated on the exact protocol version at validation time.
- **Evidence**: `cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Pool.hs:245-250` and `SoftForks.hs:11-14` (quoted above)
- **Consequence if wrong**: Rejecting historically-valid blocks (chain-sync failure) or accepting invalid ones post-hard-fork (validation-rule divergence).
- **Test vector**: A `PoolMetadata` with a 40-byte `pmHash` in a registration certificate at PV 4.0 exactly (`pv > (4,0)` is false, since `>` not `>=`) must be ACCEPTED; the same certificate at PV 4.1 or PV 5.0 must be REJECTED with `PoolMedataHashTooBig`.
- **Existing golden data**: NONE located specifically; check `eras/shelley/test-suite` POOL rule property tests.

### ADR-31: Byron-to-Shelley TxId translation is a direct byte reinterpretation, not a recompute — confirms cross-era hash-space identity
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CORRECTED by review 2026-09-03 — Byron TxIds are a single Blake2b-256 with no SHA3 step, and the claimed `eras/shelley/impl/golden/translations.cbor` does not exist
- **Deviation**: MUST-INHERIT — the Byron `TxId` bytes are reused unchanged, so re-hashing breaks every Shelley input spending a Byron output
- **Applies to**: the Byron/Shelley hard-fork boundary specifically
- **Behaviour**: `translateTxIdByronToShelley = TxId . unsafeMakeSafeHash . hashFromShortBytesE . Hashing.abstractHashToShort` (`cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/API/ByronTranslation.hs:43-47`) — takes Byron's already-computed `AbstractHash` bytes and reinterprets them directly as the Shelley `Hash HASH i` type via `unsafeMakeSafeHash`, with NO rehashing.

  What that Byron hash is: `Byron.TxId = Hash Tx = AbstractHash Blake2b_256 Tx` (`cardano-ledger/eras/byron/crypto/src/Cardano/Crypto/Hashing.hs:261`), computed by `hashDecoded = unsafeAbstractHash . LBS.fromStrict . recoverBytes` (`Hashing.hs:264-269`) over the transaction's **original CBOR bytes**. That is a **single Blake2b-256 with no SHA3 step anywhere** — the SHA3-256 pre-hash exists only in Byron's `AddressHash` construction (ADR-17), which is a different, 28-byte hash of a different preimage. So a Byron TxId and a Byron address root share neither algorithm nor width, and the byte reinterpretation here works because Byron's `TxId` and Shelley's `HASH` are the same 32-byte Blake2b-256.
- **Naive-implementation trap**: A reimplementer might assume Byron-era TxIds need to be "converted" or "upgraded" via some transformation when referenced from a Shelley-era transaction's inputs (e.g. spending a Byron-era UTxO from a Shelley tx) — they don't; the bytes are identical and directly reused. Getting this wrong breaks resolution of any Shelley-era transaction spending Byron-era outputs. A second trap sits upstream: computing the Byron TxId itself with the address-hash recipe (SHA3-256 then Blake2b) instead of a plain Blake2b-256 over the tx's original bytes. Byron uses two unrelated hash constructions and this is the one that does NOT involve SHA3.
- **Evidence**: `cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/API/ByronTranslation.hs:43-47`
  ```haskell
  translateTxIdByronToShelley =
    TxId . unsafeMakeSafeHash . hashFromShortBytesE . Hashing.abstractHashToShort
  ```
- **Consequence if wrong**: Shelley-era transactions spending Byron-era-originated UTxOs fail to resolve their inputs -> chain-sync/validation failure at exactly the hard-fork boundary and shortly after.
- **Test vector**: Any known Byron TxId (32 bytes) referenced as a TxIn in an early Shelley-era transaction must appear byte-identical in both eras' representations. Construction check: `Blake2b-256(<original CBOR bytes of a Byron Tx>)` with no prefix and no SHA3 step must equal that TxId.
- **Existing golden data**: `cardano-ledger/eras/alonzo/impl/golden/translations.cbor` and `cardano-ledger/eras/conway/impl/golden/translations.cbor`. **The previously cited `eras/shelley/impl/golden/translations.cbor` does not exist** — `eras/shelley/impl/golden/` contains only `pparams-update.json`, `pparams.json` and `tx.cbor`; only the Alonzo and Conway golden directories carry a `translations.cbor`. Neither of the two that do exist was confirmed to cover this Byron->Shelley TxId case specifically.

### ADR-32: `MemoBytes` `Eq`/`Ord` compare BOTH cached bytes AND decoded value — a structural-equality trap distinct from the hashing trap
- **Severity**: INTEROP
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — byte-level equality decides whether two differently-encoded values are the same ledger object in a set or map
- **Applies to**: all eras, any `MemoBytes`-backed type (TxBody, TxAuxData, Redeemers, Data, etc.)
- **Behaviour**: `x == y = mbBytes x == mbBytes y && mbRawType x == mbRawType y` (`cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/MemoBytes/Internal.hs:182-188`); `Ord` similarly: `comparing mbBytes <> comparing mbRawType`. Two `MemoBytes`-wrapped values that decode to logically-identical structured values but arrived via different (non-canonical) CBOR encodings are NOT `Eq` in Haskell's sense — consistent with (but a separate concern from) them also hashing differently per ADR-25.
- **Naive-implementation trap**: A reimplementer who models these ledger types with purely structural/semantic equality (a very natural OOP/Java choice — e.g. `equals()` comparing parsed fields) will diverge from the reference implementation's `Eq` behavior in any code path that relies on `Eq` for these types (e.g., mempool deduplication, testing/property-based comparison, certain internal set/map operations), even in cases where the hash also happens to differ (so the divergence is somewhat "self-consistent" with hashing, but still a distinct semantic to get right independently, e.g. if a reimplementation short-circuits equality checks before hashing for performance).
- **Evidence**: `cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/MemoBytes/Internal.hs:182-188`
  ```haskell
  instance Eq (MemoBytes t era) where
    x == y = mbBytes x == mbBytes y && mbRawType x == mbRawType y
  ```
- **Consequence if wrong**: Divergent mempool/set/map behavior for a reimplementation compared to the reference node in edge cases involving non-canonically-encoded but semantically-identical transactions.
- **Test vector**: N/A (semantic property, not a wire-format test).
- **Existing golden data**: NONE.


## 4. Ed25519, VRF, KES (cardano-base / cardano-crypto-class)

### ADR-33: Ed25519 verification is libsodium's STRICT profile — reject S >= L, small-order R, small-order or non-canonically-encoded A, and compare `[S]B - [h]A == R` bytewise (non-cofactored); an RFC 8032-only Java verifier is too LAX and must be wrapped
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CORRECTED by review 2026-09-03 — the fork-specific-acceptance-semantics premise is refuted; the verifier is upstream libsodium 1.0.18's strict profile
- **Deviation**: MUST-INHERIT — the verifier must accept exactly libsodium's strict set: rejecting more rejects valid witnesses, accepting more accepts invalid ones, so "be stricter about signatures" is not hardening here
- **Applies to**: all eras (every Ed25519 signature verification: transaction vkey witnesses, bootstrap witnesses, operational-certificate signatures, KES leaves)
- **Behaviour**: Haskell `verifyDSIGN` (`cardano-base/cardano-crypto-class/src/Cardano/Crypto/DSIGN/Ed25519.hs:210-221`) calls `c_crypto_sign_ed25519_verify_detached` (`cardano-base/cardano-crypto-class/src/Cardano/Crypto/Libsodium/C.hs:195-200`), i.e. libsodium's `crypto_sign_ed25519_verify_detached`, which is `_crypto_sign_ed25519_verify_detached(…, prehashed = 0)` (`src/libsodium/crypto_sign/ed25519/ref10/open.c:13-64`); `res == 0` means accept.

  The pinned library IS a fork — `input-output-hk/libsodium` at rev `dbb48cce5429cb6585c9034f002568964f1ce567`, pinned identically by `cardano-base/flake.lock:767-781` and `cardano-node/flake.lock:1610-1618`, so it is the library the node binary links. **But the fork does not change Ed25519.** Its source, read from the nix store (`/nix/store/5w6fpxr52xi3a61zy334p6j2zh9ngjbp-source`, the `src` of `libsodium-vrf-dbb48cc.drv`), is upstream libsodium **1.0.18** (`configure.ac:2` = `AC_INIT([libsodium],[1.0.18]`, `ChangeLog` head "Version 1.0.18") plus `crypto_vrf/ietfdraft03` and `crypto_vrf/ietfdraft13` (`src/libsodium/Makefile.am:87-95`). The derivation builds with `configureFlags = --enable-static` only — no `CFLAGS`, no patches — and `ED25519_COMPAT` is defined nowhere in `configure.ac`, the private headers, or the derivation, so the non-`ED25519_COMPAT` branch of `open.c` is what runs.

  That branch is upstream libsodium's post-1.0.16 **strict profile**. Accept iff ALL of the following hold (`open.c:26-54`, in this order):
  1. **`S` is canonical**, i.e. `S = sig[32..64]` interpreted little-endian satisfies `S < L` where `L = 2^252 + 27742317777372353535851937790883648493`; otherwise reject (`sc25519_is_canonical`, `src/libsodium/crypto_core/ed25519/ref10/ed25519_ref10.c:2646`).
  2. **`R` is not small-order**, i.e. `R = sig[0..32]` is not in libsodium's blacklist of the 8-torsion point encodings and their non-canonical aliases; otherwise reject (`ge25519_has_small_order`, `ed25519_ref10.c:1214`).
  3. **`A` is canonically encoded and not small-order**, i.e. the public key's `y` coordinate satisfies `y < p` (`ge25519_is_canonical`, `ed25519_ref10.c:1197`) and `A` is not in the same small-order blacklist; otherwise reject.
  4. **`A` decodes to a curve point** via `ge25519_frombytes_negate_vartime` (`ed25519_ref10.c:373`); otherwise reject.

  Then `h = SHA-512(R ‖ A ‖ M) mod L`, `R' = [S]B − [h]A` (`ge25519_double_scalarmult_vartime`), `R'` is encoded, and acceptance requires **byte equality** `R' == R` (`crypto_verify_32`) — an unbatched, **non-cofactored** check. A non-canonically-encoded `R` therefore also fails, because the recomputed encoding is always canonical.
- **Naive-implementation trap**: The trap is NOT "this fork has private semantics you cannot reproduce" — it does not. A stock Java Ed25519 library IS usable, but **only if it matches the four rejection rules and the non-cofactored byte comparison above**. An RFC 8032-only verifier is *not* sufficient: RFC 8032 permits accepting small-order points, and the common stock verifiers (`java.security`'s `Ed25519` in JDK 15+, BouncyCastle's default `Ed25519Signer`) reject `S >= L` but **accept** small-order `R` and `A`. Dropping such a library in unwrapped makes the reimplementation strictly *laxer* than the reference: it accepts signatures every reference node rejects. The fix is to wrap the library with explicit pre-checks for rules 1-4 (in particular the small-order blacklist for both `R` and `A`, and the `y < p` canonicity check on `A`) before delegating, and to confirm the underlying equation is non-cofactored (`encode([S]B − [h]A) == R` bytewise, NOT `[8][S]B == [8]R + [8][h]A`) — a cofactored verifier accepts a different set again.
- **Evidence**: `/nix/store/5w6fpxr52xi3a61zy334p6j2zh9ngjbp-source/src/libsodium/crypto_sign/ed25519/ref10/open.c:26-54` (the `src` of `libsodium-vrf-dbb48cc.drv`)
  ```c
  #ifdef ED25519_COMPAT
      if (sig[63] & 224) { return -1; }
  #else
      if (sc25519_is_canonical(sig + 32) == 0 ||
          ge25519_has_small_order(sig) != 0) {
          return -1;
      }
      if (ge25519_is_canonical(pk) == 0 ||
          ge25519_has_small_order(pk) != 0) {
          return -1;
      }
  #endif
      if (ge25519_frombytes_negate_vartime(&A, pk) != 0) { return -1; }
      ...
      ge25519_double_scalarmult_vartime(&R, h, &A, sig + 32);
      ge25519_tobytes(rcheck, &R);
      return crypto_verify_32(rcheck, sig) | ...
  ```
  Pin provenance: `cardano-node/flake.lock:1610-1618` and `cardano-base/flake.lock:767-781` carry the same `rev`. The modified `cardano-base/flake.lock` in this working tree touches only `hackage-for-stackage`, `haskell.nix`, `hls*`, `iserv-proxy` and related tool inputs — `git diff flake.lock | grep -c '"sodium"'` returns `0` — so the `sodium` input is untouched and the pin above is unambiguous.

  **UNVERIFIED** (this sub-claim only): a literal `diff` of the fork's `open.c` and `ed25519_ref10.c` against the upstream libsodium 1.0.18 release tarball was not possible, because no 1.0.18 tarball is present in the nix store (only 1.0.20 outputs). The code read above is the well-known upstream logic and the fork's added files are confined to `crypto_vrf/`, but that diff is the evidence that would close it.
- **Consequence if wrong**: A verifier that accepts small-order `R`/`A`, accepts a non-canonically-encoded `A`, or uses a cofactored equation will accept transaction witnesses, bootstrap witnesses, and operational certificates that every reference node rejects — the reimplementation follows a chain the network does not, on exactly the malleable/adversarial inputs an attacker controls.
- **Test vector**: Four rejection cases, each built from an otherwise-valid `(A, M, sig = R ‖ S)`; all four must be REJECTED, and all four are accepted by at least one common stock verifier:
  1. **`S >= L`**: replace `S` with `S + L` encoded little-endian in 32 bytes (possible whenever `S < 2^255 − L`). The naive equation `[S]B − [h]A == R` still holds, so an implementation that omits rule 1 accepts.
  2. **small-order `R`**: set `R` to the identity encoding `0100000000000000000000000000000000000000000000000000000000000000`, or any other entry of `ge25519_has_small_order`'s blacklist (`ed25519_ref10.c:1214`).
  3. **small-order `A`**: set the public key to the identity encoding above, or to `ecffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffff`; a forged `sig` satisfying the equation exists for these, and RFC 8032-only verifiers accept it.
  4. **non-canonically-encoded `A`**: a public key whose `y` coordinate is `>= p = 2^255 − 19` (e.g. the encoding of `y = p` or `y = p + 1` with the sign bit clear), which `ge25519_is_canonical` (`ed25519_ref10.c:1197`) rejects.

  Positive control: an ordinary valid signature must be ACCEPTED. Ground truth: the libsodium-profile expectations of the "Taming the Many EdDSAs" vector set (Chalkias, Efe, Weinberg); each vector's accept/reject must match `crypto_sign_ed25519_verify_detached` at rev `dbb48cce`.
- **Existing golden data**: `cardano-base/cardano-crypto-tests` general DSIGN test suite (no small-order/malleability vectors located in either pass); the authoritative artefact is the C source itself at `/nix/store/5w6fpxr52xi3a61zy334p6j2zh9ngjbp-source/src/libsodium/crypto_sign/ed25519/ref10/open.c`.

### ADR-34: Ed25519 verkey/sigkey/signature sizes — sign-key on-disk format is the 32-byte SEED only, never the 64-byte libsodium expanded secret key
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the 32-byte verkey and 64-byte signature widths are how a witness parses, and the seed-only sign key is the reference key-file format
- **Applies to**: all eras
- **Behaviour**: VerKey = 32 bytes (`CRYPTO_SIGN_ED25519_PUBLICKEYBYTES`), Signature = 64 bytes (`CRYPTO_SIGN_ED25519_BYTES`), SignKey *serialized* = 32-byte seed (`cardano-base/cardano-crypto-class/src/Cardano/Crypto/DSIGN/Ed25519.hs:135-153`). Comment repeated at multiple sites, e.g. `Ed25519.hs:141-150`: "Ed25519 secret key size is 32 octets; however, libsodium packs both the secret key and the public key into a 64-octet compound... we only serialize the 32-octet secret key part (the libsodium 'seed')." Also confirmed at the `DirectSerialise` instance (`Ed25519.hs:388-402`) for the mlocked variant.
- **Naive-implementation trap**: A reimplementer who serializes/compares the full 64-byte libsodium-style expanded secret key (seed + derived pubkey, or seed + hash-expanded scalar depending on convention) instead of just the 32-byte seed produces incompatible sign-key bytes — this breaks anything reading/writing Cardano's KES/cold-key files or any wire format carrying a raw Ed25519 signing key.
- **Evidence**: `cardano-base/cardano-crypto-class/src/Cardano/Crypto/DSIGN/Ed25519.hs:141-150`
- **Consequence if wrong**: Incompatible key file format -> operator-facing tooling (key generation, key rotation, cold-key management) breaks interop with reference `cardano-cli`.
- **Test vector**: `cardano-base/cardano-crypto-tests/src/Test/Crypto/Regressions.hs:29-33` — 33 zero bytes must be REJECTED as an Ed25519 VerKey deserialization (32-byte exact-length check):
  ```haskell
  testCase "Ed25519 sign key deserialization fails on 33 NUL bytes" $ do
    let actual = rawDeserialiseVerKeyDSIGN @Ed25519DSIGN . BS.replicate 33 $ 0
    assertEqual "" Nothing actual
  ```
- **Existing golden data**: `cardano-base/cardano-crypto-tests/src/Test/Crypto/Regressions.hs:29-33` (regression test, real negative test vector)

### ADR-35: VRF is ALWAYS `PraosVRF` (IETF draft-03, 80-byte proof) in every era — there is NO era or protocol-version selection; the draft-13 batch-compat variant (128-byte proof) ships and is tested but has no on-chain use
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CORRECTED by review 2026-09-03 — there is no era-dependent VRF selection; `StandardCrypto` fixes `PraosVRF` (draft-03) for every era
- **Deviation**: MUST-INHERIT — draft-13 is a different algorithm with a different proof length; every block header carries an 80-byte draft-03 proof
- **Applies to**: all eras, uniformly — `PraosVRF`, IETF draft-03, 80-byte proof, 64-byte output
- **Behaviour**: There is no selection logic to replicate. `StandardCrypto` fixes the VRF algorithm once, for every Shelley-based era: `instance Crypto StandardCrypto where type VRF StandardCrypto = VRF.PraosVRF` (`cardano-ledger/libs/cardano-protocol/src/Cardano/Protocol/Crypto.hs:46-48`, alongside `type KES StandardCrypto = KES.Sum6KES Ed25519DSIGN Blake2b_256`), and consensus instantiates every era with `StandardCrypto` (`ouroboros-consensus/ouroboros-consensus-cardano/src/ouroboros-consensus-cardano/Ouroboros/Consensus/Cardano.hs:42-45`). `PraosBatchCompatVRF` has no non-test use in either `cardano-ledger` or `ouroboros-consensus`.

  Both C implementations are nevertheless present in the pinned libsodium fork (rev `dbb48cce`, ADR-33): `src/libsodium/Makefile.am:87-95` builds `crypto_vrf/ietfdraft03/{prove,verify,vrf}.c` and `crypto_vrf/ietfdraft13/{prove,verify,vrf}.c`. The Haskell bindings are `cardano-base/cardano-crypto-praos/src/Cardano/Crypto/VRF/Praos.hs` (draft-03, `cbits/vrf03/`) and `.../PraosBatchCompat.hs` (draft-13, `cbits/vrf13_batchcompat/`, added in `cardano-crypto-praos` 2.1.1.0, `CHANGELOG.md:27-30`).

  Sizes (`cbits/vrf03/crypto_vrf_ietfdraft03.h:16-32`, `cbits/vrf13_batchcompat/crypto_vrf_ietfdraft13.h:19-21`):
  - **draft-03 (used on chain)**: PublicKey=32B, SecretKey=64B, Seed=32B, **proof/cert=80B**, output=64B
  - draft-13 batch-compat (not used on chain): PublicKey=32B, SecretKey=64B, Seed=32B, **proof/cert=128B** (the `_BATCHCOMPAT` constant, the one wired up at `PraosBatchCompat.hs:204`), output=64B
- **Naive-implementation trap**: The trap is NOT era-dependent dispatch — there is none, and building a version-gated VRF selector is wasted work that can only introduce a divergence. The real trap is picking the *wrong one of the two* and hardcoding it: implementing draft-13 (or accepting 128-byte proofs) because it is the newer IETF draft, the one whose name says "batch compat", and the one a fresh reading of the fork's `cbits/` might land on first. Every block header on chain carries an 80-byte draft-03 proof. The two drafts also differ in cryptographic construction, not only in proof length, so a 128-byte-proof verifier is not a superset — it is a different algorithm that will reject every real block.
- **Evidence**: `cardano-ledger/libs/cardano-protocol/src/Cardano/Protocol/Crypto.hs:46-48`
  ```haskell
  instance Crypto StandardCrypto where
    type KES StandardCrypto = KES.Sum6KES Ed25519DSIGN Blake2b_256
    type VRF StandardCrypto = VRF.PraosVRF
  ```
  `cardano-base/cardano-crypto-praos/cbits/vrf03/crypto_vrf_ietfdraft03.h:16-32` and `cbits/vrf13_batchcompat/crypto_vrf_ietfdraft13.h:19-21`
  ```
  #define crypto_vrf_ietfdraft03_BYTES 80U                 // proof/cert size — the on-chain one
  #define crypto_vrf_ietfdraft13_BYTES_BATCHCOMPAT 128U    // proof/cert size — never on chain
  ```
- **Consequence if wrong**: Implementing draft-13, or sizing the proof field at 128 bytes, makes block-header parsing consume the wrong byte count and makes leader-election verification fail on every block — total inability to follow the chain. Implementing an era-gated selector additionally risks switching algorithms at an era boundary where the reference does not.
- **Test vector**: Real golden VRF vectors exist with the SAME sk/pk pair for both drafts, so the pair is directly discriminating — `cardano-base/cardano-crypto-tests/test_vectors/vrf_ver03_standard_10` vs `vrf_ver13_standard_10`:
  ```
  # draft03 (the chain's algorithm): sk=9d61b19d…cae7f60, pk=d75a9801…707511a
  pi   (160 hex chars = 80 bytes):  b6b4699f…560f55edc256a787afe701677c0f602900
  beta (128 hex chars = 64 bytes):  5b49b554…cc

  # draft13 batchcompat (same sk/pk, different algorithm — must NOT be used):
  pi   (256 hex chars = 128 bytes): 7d9c633f…5860afcafa73589b023d14311c331a9ad15ff2fb37831e00f0acaa6d73bc9997b06501
  beta (128 hex chars = 64 bytes):  9d574bf9…c54
  ```
  A conformant implementation must reproduce the draft-03 `pi` and `beta` from the shared sk/pk, and must REJECT the draft-13 `pi` as a chain proof (wrong length, wrong construction). Loaded by `cardano-base/cardano-crypto-tests/src/Test/Crypto/VRF.hs:72-173`; all 14 files (`vrf_ver03_generated_{1-4}`, `vrf_ver03_standard_{10,11,12}` and the `vrf_ver13_*` equivalents) are directly usable ground truth. `standard_10`'s contents were re-read and match the quoted sk/pk/pi/beta.
- **Existing golden data**: `cardano-base/cardano-crypto-tests/test_vectors/vrf_ver03_*` and `vrf_ver13_*` (14 files, all present) — concrete hex vectors, directly portable to a Java test suite.

### ADR-36: KES VerKey (public-key) derivation at each tree level = plain byte-concatenation hash, NO tag/index byte to distinguish left/right children
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — a tag byte or CBOR framing changes every derived KES verification key above the leaf
- **Applies to**: all eras (KES is used for block-issuer operational keys throughout Shelley+)
- **Behaviour**: `hashPairOfVKeys = hashWith $ \(a, b) -> rawSerialiseVerKeyKES a <> rawSerialiseVerKeyKES b` (`cardano-base/cardano-crypto-class/src/Cardano/Crypto/KES/Class.hs:601-607`). The parent VerKey at each level of the binary sum-composition tree is simply `Hash(leftChildVKeyBytes <> rightChildVKeyBytes)` — no tag byte, no left/right index, no domain separator.
- **Naive-implementation trap**: A reimplementer who (very reasonably, to avoid ambiguity/second-preimage-style concerns) adds a tag/index byte to distinguish "this is the left-child concatenation" from "this is the right-child concatenation," or who CBOR-encodes the pair before hashing instead of raw-concatenating, produces the wrong VerKey hash at EVERY level of the tree above the leaf — a total break of KES key derivation.
- **Evidence**: `cardano-base/cardano-crypto-class/src/Cardano/Crypto/KES/Class.hs:601-607`
  ```haskell
  hashPairOfVKeys ::
    (KESAlgorithm d, HashAlgorithm h) =>
    (VerKeyKES d, VerKeyKES d) -> Hash h (VerKeyKES d, VerKeyKES d)
  hashPairOfVKeys =
    hashWith $ \(a, b) ->
      rawSerialiseVerKeyKES a <> rawSerialiseVerKeyKES b
  ```
- **Consequence if wrong**: Every derived KES public key at every non-leaf tree level is wrong -> cannot verify any block signed with an evolved KES key -> total consensus break for block-header verification.
- **Test vector**: Given two known 32-byte KES leaf VerKeys `a` and `b` (Blake2b-256-sized, since `SizeVerKeyKES (SumKES h d) = SizeHash h`), the parent VerKey must equal `Blake2b_256(a <> b)` exactly, with `a` first — order matters (left child first, not sorted/canonicalized).
- **Existing golden data**: `cardano-base/cardano-crypto-tests` KES property tests (general coverage; no specific golden hex vector for `hashPairOfVKeys` located in this pass).

### ADR-37: KES `Sum`/`CompactSum` signature-size growth formulas — mainnet is `Sum6KES Ed25519DSIGN Blake2b_256` (448-byte signatures) in EVERY era; CompactSum's base case is 96 bytes, so CompactSum6 = 288 and CompactSum7 = 320
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CORRECTED by review 2026-09-03 — the CompactSum signature sizes were wrong; the compact base is 96 bytes, so CompactSum6 = 288 and CompactSum7 = 320
- **Deviation**: MUST-INHERIT — a wrong KES signature length misaligns every following header field
- **Applies to**: all eras using KES (Shelley onward). Mainnet uses `Sum6KES Ed25519DSIGN Blake2b_256`, fixed by `StandardCrypto` for every era (`cardano-ledger/libs/cardano-protocol/src/Cardano/Protocol/Crypto.hs:47`) — there is no era-dependent choice, and `CompactSum` is not used on chain at all.
- **Behaviour**: Plain `SumKES` (`cardano-base/cardano-crypto-class/src/Cardano/Crypto/KES/Sum.hs:196-205`):
  ```haskell
  type SizeVerKeyKES (SumKES h d) = SizeHash h
  type SizeSignKeyKES (SumKES h d) = SizeSignKeyKES d + SeedSizeKES d + 2 * SizeVerKeyKES d
  type SizeSigKES (SumKES h d) = SizeSigKES d + SizeVerKeyKES d * 2
  ```
  Base case `SingleKES` over Ed25519: sig = 64B, vk = 32B. VerKey stays 32B (the Blake2b-256 hash size) at every depth; the signature grows by +64B per level (both children's 32-byte VerKeys). **Sum_n signature = 64·(n+1)**: Sum6 (64 periods) = **448**, Sum7 (128 periods) = **512**. Sign key = 32 + 96·n: Sum6 = **608**.

  `CompactSumKES` (`CompactSum.hs:228-236`) stores only ONE sibling VerKey per branch, reconstructing the other from the embedded child signature during verification (doc comment `CompactSum.hs:41-62`, reconstruction at `CompactSum.hs:379-388`):
  ```haskell
  type SizeVerKeyKES (CompactSumKES h d) = SizeHash h
  type SizeSignKeyKES (CompactSumKES h d) = SizeSignKeyKES d + SeedSizeKES d + SizeVerKeyKES d * 2
  type SizeSigKES (CompactSumKES h d) = SizeSigKES d + SizeVerKeyKES d
  ```
  The per-level growth is +32B, but **the base case is different**: `CompactSumKES` bottoms out in `CompactSingleKES`, not `SingleKES`, and `CompactSingleKES` carries the verification key inside its signature — `type SizeSigKES (CompactSingleKES d) = SizeSigDSIGN d + SizeVerKeyDSIGN d` (`CompactSingle.hs:118`) = 64 + 32 = **96**, not 64. So **CompactSum_n signature = 96 + 32·n**: CompactSum6 = **288**, CompactSum7 = **320**. (The catalogue previously stated 256 and 288, which is what you get by using the plain `SingleKES` 64-byte base with the compact +32/level growth — an easy and exactly-off-by-32 mistake.) Sign key = 32 + 96·n, identical to `SumKES`: only the transmitted signature shrinks, not the key material.

  | Variant | Periods | VerKey | Signature | SignKey |
  |---|---|---|---|---|
  | `Sum6KES` (**mainnet**) | 64 | 32 | **448** | 608 |
  | `Sum7KES` | 128 | 32 | 512 | 704 |
  | `CompactSum6KES` (unused on chain) | 64 | 32 | **288** | 608 |
  | `CompactSum7KES` (unused on chain) | 128 | 32 | **320** | 704 |

  Mainnet `maxKESEvolutions` = 62 (`cardano-node/configuration/cardano/mainnet-shelley-genesis.json:66`), against `Sum6KES`'s 64 total periods — see ADR-38 for how that bound is enforced.
- **Naive-implementation trap**: Hardcoding a signature size derived from the wrong base case. The four variants are all benchmarked in `cardano-base`'s own bench suite, which makes them look equally deployed; only `Sum6KES` reaches the chain. Within `CompactSum`, deriving `96 + 32·n` requires noticing that the compact tree's leaf is `CompactSingleKES` (96-byte signature, key embedded) rather than `SingleKES` (64-byte signature) — reading only the `CompactSumKES` size family and reusing the plain-Sum base gives 256/288 and a 32-byte offset in every parse. Also: assuming `CompactSum` shrinks the sign key because it shrinks the signature. It does not; the formulas are identical.
- **Evidence**: `cardano-base/cardano-crypto-class/src/Cardano/Crypto/KES/CompactSingle.hs:118`
  ```haskell
  type SizeSigKES (CompactSingleKES d) = SizeSigDSIGN d + SizeVerKeyDSIGN d   -- 64 + 32 = 96
  ```
  `cardano-base/cardano-crypto-class/src/Cardano/Crypto/KES/CompactSum.hs:228-236` and `Sum.hs:196-205` (quoted above); mainnet instantiation at `cardano-ledger/libs/cardano-protocol/src/Cardano/Protocol/Crypto.hs:47`
  ```haskell
  type KES StandardCrypto = KES.Sum6KES Ed25519DSIGN Blake2b_256
  ```
  VerKey reconstruction, `CompactSum.hs:379-388`:
  ```haskell
  verKeyFromSigKES ctxt t (SigCompactSumKES sigma vk_other) =
      VerKeyCompactSumKES $ hashPairOfVKeys (vk_0, vk_1)
    where
      t' | t < _T = t | otherwise = t - _T
      (vk_0, vk_1)
        | t < _T = (verKeyFromSigKES ctxt t' sigma, vk_other)
        | otherwise = (vk_other, verKeyFromSigKES ctxt t' sigma)
  ```
- **Consequence if wrong**: A wrong KES signature length makes block-header parsing consume the wrong byte count — every subsequent field is misaligned and no block validates. Total inability to follow the chain.
- **Test vector**: A mainnet block header's `SigKES` field must be exactly **448** bytes and its `VerKeyKES` exactly **32**; an operational certificate's KES verification key is likewise 32 bytes. A `Sum6KES` sign key serialises to 608 bytes. Structural check for the compact variants, should they ever be needed: `SizeSigKES (CompactSum6KES Ed25519DSIGN Blake2b_256)` = 96 + 32·6 = 288, and `CompactSum7` = 96 + 32·7 = 320 — 256/288 must NOT be produced. All four variants are exercised in `cardano-base/cardano-crypto-tests/src/Bench/Crypto/KES.hs:46-49`, which is where the sizes can be asserted directly.
- **Existing golden data**: NONE with concrete hex located in either pass; `cardano-base/cardano-crypto-tests` has property-based (not golden-hex) KES coverage. The size type families above are themselves the specification.

### ADR-38: REFUTED — the KES period bound does NOT rest on a stripped Haskell `assert`; consensus and the ledger bound the evolution index `t` to `[0, maxKESEvolutions)` in the OCERT rule before `verifyKES` is ever called
- **Severity**: REFUTED
- **Verified**: REFUTED by review 2026-09-03
- **Deviation**: n/a — refuted
- **Applies to**: all eras using KES — recorded here as a disproved trap, so it is not reimplemented as a leniency
- **Behaviour**: **The disproved claim** was: because `SingleKES.verifyKES` guards its period with `assert (t == 0)` and GHC strips `assert` under `-O`, the deployed reference does not enforce `t < totalPeriodsKES`, so a reimplementation that adds an explicit bounds check is *stricter* than the reference and would over-reject.

  The factual half is right. `assert (t == 0)` at `cardano-base/cardano-crypto-class/src/Cardano/Crypto/KES/Single.hs:93` (also `123`, `151`; import at `44`) is compiled out: nothing in `cardano-crypto-class.cabal:37-44` or `cabal.project` passes `-fno-ignore-asserts` or `-O0`, and cabal's default `-O1` implies `-fignore-asserts`. Neither `SumKES.verifyKES` (`Sum.hs:182-188`) nor the `CompactSumKES` path adds a top-level bound.

  The conclusion is wrong. `verifyKES` is never reached with an unbounded period, because both protocol implementations bound it first, in the OCERT rule, and derive `t` by subtraction only after the bound holds:
  - `ouroboros-consensus/ouroboros-consensus-protocol/src/ouroboros-consensus-protocol/Ouroboros/Consensus/Protocol/Praos.hs:636-640`: `c0 <= kp ?! KESBeforeStartOCERT c0 kp`, then `kp_ < c0_ + fromIntegral praosMaxKESEvo ?! KESAfterEndOCERT kp c0 praosMaxKESEvo`, then `let t = if kp_ >= c0_ then kp_ - c0_ else 0` and `KES.verifySignedKES () vk_hot t …`.
  - `cardano-ledger/libs/cardano-protocol-tpraos/src/Cardano/Protocol/TPraos/Rules/OCert.hs:86-93`: the identical pair of checks against `maxKESEvo`, the same `t` derivation, then `verifySignedKES () vk_hot t bhb sigma`.

  With mainnet `maxKESEvolutions = 62` (`cardano-node/configuration/cardano/mainnet-shelley-genesis.json:66`) and `Sum6KES`'s 64 total periods (ADR-37), `t ∈ [0, 61]` always, comfortably inside range. There is no on-chain input for which a bounds-checking reimplementation rejects something the reference accepts — the "reference is laxer than an explicit bounds check" trap does not exist in the deployed system.
- **Naive-implementation trap**: None as originally stated. The correct instruction for a reimplementation is the ordinary one: enforce the OCERT bounds (`c0 <= kp` and `kp < c0 + maxKESEvo`) as validation failures *before* KES verification, derive `t = kp - c0`, and additionally reject `t >= totalPeriodsKES` at the KES layer. That last check is safe to add: it can only fire on inputs the OCERT rule has already rejected. The one behaviour worth knowing, if a reimplementation somehow reaches `verifyKES` unbounded: with the assert stripped, `SumKES.verifyKES` (`Sum.hs:182-188`) routes any `t >= 2^depth` down the right-hand branch repeatedly and verifies it as the rightmost leaf, i.e. as period `2^depth − 1`. Do not replicate that; reject instead.
- **Evidence**: `ouroboros-consensus/ouroboros-consensus-protocol/src/ouroboros-consensus-protocol/Ouroboros/Consensus/Protocol/Praos.hs:636-640`
  ```haskell
  c0 <= kp ?! KESBeforeStartOCERT c0 kp
  kp_ < c0_ + fromIntegral praosMaxKESEvo ?! KESAfterEndOCERT kp c0 praosMaxKESEvo

  let t = if kp_ >= c0_ then kp_ - c0_ else 0
  ...
  KES.verifySignedKES () vk_hot t (Views.hvSigned b) (Views.hvSignature b)
  ```
  `cardano-ledger/libs/cardano-protocol-tpraos/src/Cardano/Protocol/TPraos/Rules/OCert.hs:86-93` (same checks, same `t`); the stripped assert itself at `cardano-base/cardano-crypto-class/src/Cardano/Crypto/KES/Single.hs:92-94`
  ```haskell
  verifyKES ctxt (VerKeySingleKES vk) t a (SigSingleKES sig) =
    assert (t == 0) $
      verifyDSIGN ctxt vk a sig
  ```
- **Consequence if wrong**: None in the original direction — a reimplementation cannot over-reject by bounding `t`, because the reference bounds it more tightly upstream. The real risk is the mirror image: omitting the OCERT bounds because the KES layer "looks unbounded", which under-rejects headers whose KES period falls outside the operational certificate's window.
- **Test vector**: The OCERT bounds, not the KES layer. With `maxKESEvo = 62` and an operational certificate starting at period `c0`: `kp = c0 + 61` must be ACCEPTED; `kp = c0 + 62` must be REJECTED with `KESAfterEndOCERT`; `kp = c0 − 1` must be REJECTED with `KESBeforeStartOCERT` (`Praos.hs:636-637`). Each rejection must occur before any KES signature verification is attempted.
- **Existing golden data**: `cardano-base/cardano-crypto-tests/src/Test/Crypto/KES.hs:702-726` (`prop_verifyKES_negative_period` — covers mismatched-but-in-range periods only; the out-of-range case is genuinely untested at the cardano-base layer, which is consistent with it being unreachable there). The enforcing code has no golden vectors located in either pass.

### ADR-39: Byron addresses ARE base58-encoded inside cardano-ledger itself (not just in cardano-cli), using the Bitcoin alphabet, over the FULL CBOR-serialized (tag-24+CRC) address
- **Severity**: INTEROP
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — `addrToBase58`/`decodeAddressBase58` live in the ledger, so a wrong alphabet or byte scope yields a different `Address` wherever a base58 address is parsed
- **Applies to**: Byron era
- **Behaviour**: `cardano-ledger/eras/byron/ledger/impl/src/Cardano/Chain/Common/Address.hs:218-248` implements base58 directly using `Data.ByteString.Base58` with `addrAlphabet = bitcoinAlphabet` (line 220). `addrToBase58 = encodeBase58 addrAlphabet . serialize' byronProtVer` (lines 222-223) encodes the FULL CBOR-serialized `Address` — i.e. the tag-24-wrapped, CRC-protected wire structure (ADR-13/B2), not some inner substructure. Decode (`decodeAddressBase58`, lines 233-243) base58-decodes then CBOR-`decodeFull's the result, rejecting with `DecoderErrorCustom "Address" "Invalid base58 representation of address"` on failure at either stage.
- **Naive-implementation trap**: Assuming base58 rendering is purely a CLI/display concern with no ledger-level significance — for Byron specifically, it is present in the ledger library itself and is the canonical human-readable textual form (unlike Shelley addresses, whose bech32 rendering — HRPs `addr`/`addr_test`/`stake`/`stake_test` — is defined entirely outside cardano-ledger, in `cardano-addresses`/`cardano-cli`; `rg -n "bech32|Bech32" cardano-ledger/libs/cardano-ledger-core/src` returns zero hits). A reimplementer must also use the Bitcoin base58 alphabet specifically (not e.g. Flickr's alternate alphabet) and must base58-encode the COMPLETE wire bytes (tag-24 + CRC included), not just the inner 3-tuple.
- **Evidence**: `cardano-ledger/eras/byron/ledger/impl/src/Cardano/Chain/Common/Address.hs:218-248`
  ```haskell
  addrAlphabet = bitcoinAlphabet
  addrToBase58 = encodeBase58 addrAlphabet . serialize' byronProtVer
  ```
- **Consequence if wrong**: Byron addresses rendered/parsed with the wrong alphabet or wrong byte scope produce strings incompatible with every real Byron wallet/explorer.
- **Test vector**: `Address0` golden hex (ADR-20) base58-encoded with the Bitcoin alphabet is the reference string; ground truth obtainable by running `cardano-ledger`'s own `addrToBase58` on the golden CBOR bytes, or cross-checking against any known Byron mainnet address string.
- **Existing golden data**: `cardano-ledger/eras/byron/ledger/impl/golden/cbor/common/Address0` (bytes only; no golden base58 STRING located in this pass — worth generating one for a test suite).

### ADR-40: `Network` = `{Testnet, Mainnet}` derives `Enum` giving Testnet=0, Mainnet=1 — matches the CIP-19 address-header network-id nibble
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — `Testnet = 0`, `Mainnet = 1` is the byte every network check compares
- **Applies to**: all eras
- **Behaviour**: `cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/BaseTypes.hs:885-888`:
  ```haskell
  data Network
    = Testnet
    | Mainnet
    deriving (Eq, Ord, Enum, Bounded, Show, Generic, NFData, ToJSON, FromJSON, NoThunks)
  ```
  `networkToWord8`/`word8ToNetwork` (lines 890-899) round-trip via the derived `Enum` ordering, REJECTING any `Word8` outside `{0,1}`. This is the strict, generic `Network` byte-codec — separate from (and presumably consistent with, though this specific cross-check wasn't independently re-verified in this fork) whatever the full Shelley address header-byte decoder does with its low nibble.
- **Naive-implementation trap**: Assuming `Mainnet = 0` (a very common convention elsewhere, e.g. "0 = default/first case") — here it is the OPPOSITE: `Testnet = 0`, `Mainnet = 1`, because `Testnet` is declared first in the data type and `Enum` assigns by declaration order.
- **Evidence**: `cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/BaseTypes.hs:885-888` (quoted above)
- **Consequence if wrong**: Swapped mainnet/testnet classification -> every address network check inverted -> catastrophic misclassification of every address in a reimplementation.
- **Test vector**: `word8ToNetwork 0 == Just Testnet`, `word8ToNetwork 1 == Just Mainnet`, `word8ToNetwork 2 == Nothing` (must be REJECTED — any value beyond the two-element enum).
- **Existing golden data**: NONE specific; trivially re-derivable from the `Enum` instance.

### ADR-41: TxOut address network-id and withdrawal-account network-id are validated per-output/per-withdrawal in the Shelley UTXO rule, not just once globally
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — every output and withdrawal is checked individually and all mismatches are reported together
- **Applies to**: all eras from Shelley onward (inherited unchanged through Allegra/Alonzo/Babbage/Conway/Dijkstra)
- **Behaviour**: `cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Utxo.hs:481-507`:
  ```haskell
  validateWrongNetwork netId outputs =
    failureOnNonEmptySet addrsWrongNetwork (WrongNetwork netId)
    where addrsWrongNetwork = filter (\a -> getNetwork a /= netId) (view addrTxOutL <$> toList outputs)

  validateWrongNetworkWithdrawal netId txb =
    failureOnNonEmptySet withdrawalsWrongNetwork (WrongNetworkWithdrawal netId)
    where withdrawalsWrongNetwork = filter (\a -> aaNetworkId a /= netId) (Map.keys . unWithdrawals $ txb ^. withdrawalsTxBodyL)
  ```
  EVERY TxOut address's embedded network-id bit AND every withdrawal account's network-id bit must individually match the ledger's configured `Network` — this is validated per-entry (via `filter` collecting ALL mismatches into one failure), not as a single aggregate check.
- **Naive-implementation trap**: Checking only the first mismatching output/withdrawal (short-circuiting) instead of collecting all mismatches — the reference implementation's error type (`WrongNetwork netId <set of bad addresses>`) implies (and callers may depend on) ALL violations being reported together, not just the first found. Also: forgetting to check withdrawals separately from outputs (they're two independent validation functions over two independent data structures).
- **Evidence**: `cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Utxo.hs:481-507` (quoted above)
- **Consequence if wrong**: Accepting a transaction with a wrong-network output/withdrawal (funds sent to a testnet-formatted address included in a mainnet block, or vice versa) -> block validation divergence from reference nodes.
- **Test vector**: A transaction with two TxOuts, one correct-network and one wrong-network, on a `Mainnet`-configured ledger, must be rejected with `WrongNetwork` naming the wrong-network address specifically (not silently accepting the correct one and only flagging the first).
- **Existing golden data**: NONE located in this pass; check `eras/shelley/test-suite` UTXO rule property tests for `WrongNetwork`.

### ADR-42: Separate, OPTIONAL TxBody-level network-id field (`WrongNetworkInTxBody`) — Alonzo era onward only, defaults to "always passes" when absent
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — an absent `networkId` field must always pass, and the field does not exist before Alonzo
- **Applies to**: Alonzo era onward
- **Behaviour**: `cardano-ledger/eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/Utxo.hs:449-459`:
  ```haskell
  -- Ensure if NetworkId is present in the txbody it matches the global NetworkId
  -- (txnetworkid txb = NetworkId) v (txnetworkid txb = diamond)
  validateWrongNetworkInTxBody netId txBody =
    case txBody ^. networkIdTxBodyL of
      SNothing -> pure ()
      SJust bid -> failureUnless (netId == bid) $ WrongNetworkInTxBody Mismatch {mismatchSupplied = bid, mismatchExpected = netId}
  ```
  This is a DISTINCT, optional `StrictMaybe Network` field directly on the TxBody (separate from any address's embedded network bit, ADR-41), introduced Alonzo-onward. `SNothing` always passes — the field is opt-in for a transaction submitter.
- **Naive-implementation trap**: Conflating this TxBody-level field with the per-address network checks (ADR-41) — they are independent checks on independent data, and this one didn't exist pre-Alonzo, so a reimplementation validating pre-Alonzo transactions must not look for (or require) this field at all.
- **Evidence**: `cardano-ledger/eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/Utxo.hs:449-459` (quoted above)
- **Consequence if wrong**: Rejecting a valid transaction that omits this optional field (treating absence as failure instead of automatic pass), or applying the check to pre-Alonzo eras where the field doesn't exist.
- **Test vector**: A TxBody with `networkIdTxBodyL = SNothing` must ALWAYS pass this specific check regardless of the ledger's configured network. A TxBody with `SJust Testnet` submitted to a `Mainnet`-configured ledger must be REJECTED with `WrongNetworkInTxBody`.
- **Existing golden data**: NONE located in this pass.

### ADR-43: Stake-pool reward-account network-id was UNVALIDATED before protocol version 5 — a genuine consensus-relevant hard-fork gate on pool registration certificates
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — applying the check before pv 5 rejects early-Shelley pool registrations that are on chain
- **Applies to**: Shelley era, protocol-version-gated (`pvMajor pv > 4`, i.e. effective from PV 5)
- **Behaviour**: `cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/Era.hs:246-251`:
  ```haskell
  -- Starting with protocol version 5, we will validate the network ID
  -- for the account address listed in stake pool registration certificates.
  hardforkAlonzoValidatePoolAccountAddressNetID :: ProtVer -> Bool
  hardforkAlonzoValidatePoolAccountAddressNetID pv = pvMajor pv > natVersion @4
  ```
  Used in the Shelley POOL rule (`cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Pool.hs:229-241`):
  ```haskell
  when (hardforkAlonzoValidatePoolAccountAddressNetID pv) $ do
    actualNetID <- liftSTS $ asks networkId
    let suppliedNetID = aaNetworkId sppAccountAddress
    actualNetID == suppliedNetID
      ?! injectFailure (WrongNetworkPOOL Mismatch{mismatchSupplied = suppliedNetID, mismatchExpected = actualNetID} sppId)
  ```
  Before PV 5 (early Shelley), a `RegPool` (stake pool registration) certificate's embedded reward/account address could carry the WRONG network id and STILL BE ACCEPTED on-chain — the check simply did not execute at all.
- **Naive-implementation trap**: A reimplementer replaying historical chain data from genesis (or building a general-purpose validator meant to work across all eras) who applies this network-id check unconditionally will REJECT historically-valid early-Shelley pool registrations that predate PV 5. This is exactly the "decoder/validator is more permissive in an earlier protocol version" pattern the task is looking for, but for a VALIDATION rule rather than a decode-leniency rule.
- **Evidence**: `cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/Era.hs:246-251` and `Rules/Pool.hs:229-241` (quoted above)
- **Consequence if wrong**: Chain-sync failure (rejecting historically-valid blocks containing pre-PV-5 pool registrations with mismatched network ids) if replaying from genesis without this exact gate.
- **Test vector**: A `RegPool` certificate with `aaNetworkId sppAccountAddress = Testnet` submitted to a `Mainnet`-configured ledger at PV 4.x must be ACCEPTED; the identical certificate at PV 5.0+ must be REJECTED with `WrongNetworkPOOL`.
- **Existing golden data**: NONE located in this pass; check `eras/shelley/test-suite` POOL rule tests for `WrongNetworkPOOL` / pre/post-PV-5 coverage.

### ADR-44: Shelley-onward CDDL specs define `address = bytes` — fully opaque, ZERO structural checking; the header-byte bit layout exists ONLY as a prose comment, not a machine-checkable rule
- **Severity**: INTEROP (spec-tooling trap, not a ledger bug)
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the acceptance set for an address is the Haskell decoder's, not the grammar's, which accepts every byte string
- **Applies to**: Shelley era onward (the Byron CDDL, by contrast, IS structural — folded in below)
- **Behaviour**: `cardano-ledger/eras/shelley/impl/cddl/data/shelley.cddl:77-108` (same block repeated verbatim across allegra/mary/alonzo/babbage/conway/dijkstra `.cddl` files):
  ```
  ; address format:
  ;   [ 8 bit header | payload ];
  ; shelley payment addresses:
  ;      bit 7: 0
  ;      bit 6: base/other
  ;      bit 5: pointer/enterprise [for base: stake cred is keyhash/scripthash]
  ;      bit 4: payment cred is keyhash/scripthash
  ;   bits 3-0: network id
  ; reward addresses:
  ;   bits 7-5: 111
  ;      bit 4: credential is keyhash/scripthash
  ;   bits 3-0: network id
  ; byron addresses:
  ;   bits 7-4: 1000
  ; 1001-1101: future formats
  address = bytes
  ```
  and `reward_account = bytes` (`shelley.cddl:178`) — likewise fully opaque. The header-byte bit-layout documentation (bit 7 = base/reward discriminator via the 0b1xxx / 0b111x patterns, bits 3-0 = network id, etc) exists ONLY as a prose comment block; the actual CDDL grammar rule accepts ANY byte string whatsoever as a valid `address`.
- **Naive-implementation trap**: A reimplementer building a CDDL-driven conformance/fuzzing tool (a very natural approach for "from-scratch, byte-exact" work) and trusting the CDDL as the source of truth for what's a "valid address" will find it validates EVERYTHING — including malformed headers, invalid header nibbles (`1001`-`1101`, explicitly marked "future formats" i.e. currently invalid), and garbage pointer encodings that the REAL ledger decoder (Address.hs) would reject. CDDL conformance is necessary but nowhere near sufficient for address validity; the actual rules live only in Haskell code (and are the subject of the Shelley Address.hs research stream of this task).
  **Byron is the counter-example, and it makes the gap concrete** (folded in from the former ADR-45). `cardano-ledger/eras/byron/ledger/impl/cddl-spec/byron.cddl:34,56` gives:
  ```
  addressid = blake2b-224
  address = [ #6.24(bytes .cbor ([addressid, addrattr, addrtype])), u64 ]
  ```
  The Byron grammar DOES encode the tag-24 wrapper, the inner 3-tuple, the 28-byte address id, and the `u64` CRC field machine-checkably — so a CDDL-driven harness genuinely catches Byron shape errors (ADR-13, ADR-20), and genuinely catches nothing at all for Shelley-onward addresses. The asymmetry is the point: CDDL coverage in this repo is not uniform, and a tool that treats it as uniform will believe it has address coverage it does not have. Even the Byron grammar stops short of the CRC *value* check (ADR-14) and the canonical-CBOR requirement on the hash preimage (ADR-17), both of which live only in Haskell.
- **Evidence**: `cardano-ledger/eras/shelley/impl/cddl/data/shelley.cddl:77-108` (quoted above; comment reproduced verbatim across babbage/conway/dijkstra cddl files too); contrast at `cardano-ledger/eras/byron/ledger/impl/cddl-spec/byron.cddl:34,56`
- **Consequence if wrong**: A CDDL-based test/fuzz harness built by a reimplementer will systematically under-test address validity — it cannot catch the classes of bugs this entire task exists to catalog.
- **Test vector**: Any byte string of any length (e.g. a single `0xFF` byte) passes CDDL `address = bytes` validation trivially, while being rejected by the real ledger decoder for having an invalid header nibble — demonstrating the gap directly.
- **Existing golden data**: `cardano-ledger/eras/shelley/impl/cddl/data/shelley.cddl` (and identical blocks in `allegra/mary/alonzo/babbage/conway/dijkstra` cddl files); `cardano-ledger/eras/byron/ledger/impl/cddl-spec/byron.cddl` for the structural contrast

### ADR-45: Folded into ADR-44
- **Severity**: FOLDED
- **Verified**: FOLDED by review 2026-09-03 — merged into ADR-44; nothing in it was wrong
- **Deviation**: n/a — folded
- **Applies to**: n/a — duplicate
- **Behaviour**: This entry had no behaviour of its own; it was the Byron-CDDL contrast sentence for ADR-44. Its content, including the `byron.cddl:34,56` citation, now lives in ADR-44.
- **Naive-implementation trap**: n/a — see ADR-44.
- **Evidence**: see ADR-44.
- **Consequence if wrong**: n/a.
- **Test vector**: n/a — see ADR-44.
- **Existing golden data**: n/a — see ADR-44.

### ADR-46: `decodeFullDecoder` (the CBOR strict baseline used almost everywhere) rejects ANY leftover bytes — makes address-decoder leniency (researched separately) a deliberate, narrow exception rather than general codebase policy
- **Severity**: INTEROP (context-setting finding)
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the strict no-leftover baseline decides acceptance everywhere the narrow address exceptions do not apply
- **Applies to**: all eras, all CBOR decoding EXCEPT the specific lenient address-decode paths covered elsewhere in this catalog
- **Behaviour**: `cardano-ledger/libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding.hs:107-125`:
  ```haskell
  decodeFullDecoder version lbl decoder bs =
    case deserialiseDecoder version decoder bs of
      Right (x, leftover) ->
        if BS.null leftover then pure x else Left $ DecoderErrorLeftover lbl leftover
      Left (e, _) -> Left $ DecoderErrorDeserialiseFailure lbl e
  ```
  This strict "no leftover bytes tolerated" behavior is the norm throughout cardano-ledger-binary. It makes any lenient address-decode path (documented separately for Shelley `Address.hs`) stand out explicitly as a deliberate, scoped exception — not evidence of a generally permissive codebase.
- **Naive-implementation trap**: Assuming leniency is scattered/inconsistent throughout the codebase (and therefore hard to enumerate) — in fact the DEFAULT is strict, and known lenient exceptions are narrow and specific (addresses being the main one), which is good news for a reimplementer: get the strict baseline right everywhere, then apply the specific documented exceptions only where they're documented to exist.
- **Evidence**: `cardano-ledger/libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding.hs:107-125` (quoted above)
- **Consequence if wrong**: Systematically over- or under-tolerant CBOR decoding across the whole codebase if this baseline strictness is not replicated as the default.
- **Test vector**: Any valid CBOR value followed by one extra trailing byte, decoded via the generic `decodeFullDecoder` path, must be REJECTED with `DecoderErrorLeftover`.
- **Existing golden data**: NONE specific; this is a general-purpose decoder behavior, exercised implicitly by nearly every golden CBOR test in the repo.

### ADR-47: `Credential` CBOR encoding is explicitly documented as UNVERSIONED (needed for node-to-client compat) — with a PV-12 internal decoder-combinator swap that appears wire-format-preserving
- **Severity**: COSMETIC (flagged for completeness; likely not behaviorally divergent, but touches a `pvMajor`-gated code path in credential decoding)
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MECHANISM-FREE — the wire format is unversioned and both branches accept the same inputs, so Bean needs one decoder and how it is written is free
- **Applies to**: all eras; PV 12 boundary specifically for the decoder implementation (not the wire format)
- **Behaviour**: `cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/Credential.hs:319-336`:
  ```haskell
  -- NOTE: Credential serialization is unversioned, because it is needed for node-to-client
  -- communication. It would be ok to change it in the future, but that will require change
  -- in consensus
  instance EncCBOR (Credential kr) where
    encCBOR = \case
      KeyHashObj kh -> encodeListLen 2 <> encCBOR (0 :: Word8) <> encCBOR kh
      ScriptHashObj hs -> encodeListLen 2 <> encCBOR (1 :: Word8) <> encCBOR hs

  instance Typeable kr => DecCBOR (Credential kr) where
    decCBOR =
      ifDecoderVersionAtLeast (natVersion @12) decodeCredential $
        decode $ Summands "Credential" $ \case
          0 -> SumD KeyHashObj <! From
          1 -> SumD ScriptHashObj <! From
          k -> Invalid k
      where
        decodeCredential = decodeRecordSum "Credential" $ \case
          0 -> do { kh <- decCBOR; pure (2, KeyHashObj kh) }
          1 -> do { sh <- decCBOR; pure (2, ScriptHashObj sh) }
          k -> invalidKey k
  ```
  Both branches decode the identical wire shape `[tag, hash]`, and this is now settled as an internal combinator refactor rather than an acceptance-set divergence: `Summands` is *implemented as* `decodeRecordSum` (`Coders.hs:479,514`), the same function `decodeCredential` calls directly, so both sides route through the same `decodeListLike` + `matchSize` machinery with the same arity and tag dispatch (`Decoder.hs:660-665`). See ADR-55.
- **Naive-implementation trap**: A reimplementer who spots this PV-12 gate might assume the wire format itself changed at PV 12 for `Credential` — the explicit comment says serialization is deliberately UNVERSIONED (kept stable across all PVs for node-to-client compatibility), so the wire bytes should NOT differ; only the internal Haskell decoder implementation differs.
- **Evidence**: `cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/Credential.hs:319-336` (quoted above)
- **Consequence if wrong**: If the two decoder combinators DO differ in malformed-input handling (unverified), a reimplementation could diverge on some malformed `Credential` CBOR depending on which "protocol version's" behavior it replicates — worth a follow-up differential test.
- **Test vector**: Malformed `Credential` CBOR (e.g. `[0, <keyhash>, <extra-element>]`, a 3-element list where 2 is expected; or a third summand tag `[2, <hash>]`) decoded under simulated decoder versions 11 and 12 must reject identically — the differential is expected to show no difference, since both branches are the same function (ADR-55). A reimplementation needs one `Credential` decoder, not two.
- **Existing golden data**: NONE located in either pass specific to this boundary.

## 6. Findings added from the 2026-09-03 review's gap analysis

### ADR-48: The LENIENT pointer varint decoder accumulates into a `Word64` and silently WRAPS modulo 2^64 — an eleven-group encoding of 2^70 decodes to slot 0 and is NOT clamped, so the other two fields survive
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: NEW 2026-09-03, added from review gap analysis
- **Deviation**: MUST-INHERIT — the reference wraps in 64 bits *before* the range test, so a `BigInteger` decoder clamps where it must not and a checked one rejects an address the reference accepts
- **Applies to**: every path that runs `decodePtrLenient` — address decoding at decoder version < 9 (Shelley, Allegra, Mary, Alonzo, Babbage; ADR-04), and `decompactAddr` at any version (ADR-11)
- **Behaviour**: `decode7BitVarLength` (`cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/Address.hs:819-825`) folds each 7-bit group into the accumulator with `acc \`shiftL\` 7 .|. fromIntegral b8`. The accumulator's type comes from the caller. The strict callers pin it to `Word16`/`Word32` and cap the group count at 3/5 (`Address.hs:832-872`), so they cannot overflow. The lenient caller does neither:
  ```haskell
  -- | This decoder is here only with the purpose of preserving old buggy behavior. Should
  -- not be used for anything else.
  decodeVariableLengthWord64 name buf = fix (decode7BitVarLength name buf) 0
  ```
  (`Address.hs:876-883`) — `fix` gives an **unbounded** group count into a **`Word64`** accumulator. Past ten groups the high bits are discarded silently: there is no overflow check, no group limit, and no error.

  The consequence is not the clamp everyone expects. `decodePtrLenient` (`Address.hs:780-789`) feeds the three decoded `Word64`s to `mkPtrNormalized`, which zeroes ALL THREE fields if ANY of them fails to fit (ADR-08) — but by then the wrapped value has already become an innocuous small number. An eleven-group slot encoding of 2^70 wraps to exactly **0** (2^70 mod 2^64 = 0, since 2^70 = 2^64 · 2^6), `mkPtrNormalized` sees `slot = 0` fitting `Word32` comfortably, and the `txIx`/`certIx` that follow are kept **unmodified**. The address decodes successfully to `Ptr (SlotNo32 0) (TxIx txIx) (CertIx certIx)` — neither rejected nor reset.
- **Naive-implementation trap**: A Java decoder is overwhelmingly likely to accumulate into a `BigInteger` (the safe-looking choice) or into a `long` with an overflow check (the careful-looking choice). Both diverge. `BigInteger` produces the true value 2^70, which then fails the `Word32` range test and triggers the all-zero clamp — `Ptr 0 0 0`, not `Ptr 0 txIx certIx`. An overflow-checking `long` rejects the address outright, which the reference never does on this path. The reference's behaviour is neither: it is **unchecked wraparound in 64 bits, applied before the range test**. Getting this right means reproducing the exact `(acc << 7) | b` fold in 64-bit two's-complement arithmetic with no group limit, and only then applying `mkPtrNormalized`. This is not reachable via the strict (Conway+) decoder, so it will never show up in testing against modern mainnet data — only in replay of pre-Conway blocks and in any `decompactAddr` round-trip.
- **Evidence**: `cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/Address.hs:819-825`
  ```haskell
  decode7BitVarLength name buf cont !acc = do
    guardLength name 1 buf
    offset <- state (\off -> (off, off + 1))
    let b8 = bufUnsafeIndex buf offset
    if b8 `testBit` 7
      then cont (acc `shiftL` 7 .|. fromIntegral (b8 `clearBit` 7))
      else pure (acc `shiftL` 7 .|. fromIntegral b8)
  ```
  `Address.hs:876-883` (the unbounded `Word64` driver, quoted above) and `Address.hs:784-788`
  ```haskell
  decodePtrLenient buf =
    mkPtrNormalized
      <$> decodeVariableLengthWord64 "SlotNo" buf
      <*> decodeVariableLengthWord64 "TxIx" buf
      <*> decodeVariableLengthWord64 "CertIx" buf
  ```
- **Consequence if wrong**: A different `Ptr` for a pre-Conway pointer address whose slot field was encoded absurdly wide -> a different stake-delegation resolution for that address -> different stake attribution, different rewards, and a diverging ledger state during replay. A rejecting implementation is worse still: it fails to decode a block the reference accepts, halting chain sync.
- **Test vector**: Field-level. The slot varint

  ```
  81 80 80 80 80 80 80 80 80 80 00        (11 groups, value 2^70)
  ```

  must decode leniently to **0**, not to 2^70 and not to an error. Groups are `1, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0`; the fold reaches `1 << 63` after ten groups and the eleventh shift discards the leading bit.

  Address-level, using the golden payment key hash from `eras/shelley/test-suite/.../Golden/Address.hs`, a 42-byte testnet pointer address (header `40`):

  ```
  40 8a4d111f71a79169c50bcbc27e1e20b6e13e87ff8f33edc3cab419d4 8180808080808080808000 02 03
  ```

  decoded at decoder version < 9 (or via `decompactAddr`) must yield exactly

  ```
  Addr Testnet (KeyHashObj 8a4d111f…cab419d4) (StakeRefPtr (Ptr (SlotNo32 0) (TxIx 2) (CertIx 3)))
  ```

  It must NOT yield `Ptr 0 0 0` (what a `BigInteger` decoder produces via the clamp), must NOT yield a slot of 2^70 or 2^32−1, and must NOT be rejected. Contrast the golden minimal form `40 8a4d…419d4 81000203` -> `Ptr (SlotNo32 128) (TxIx 2) (CertIx 3)` (ADR-05). At decoder version >= 9 the same 42 bytes must be REJECTED by `decodePtr` with "too many bytes." (six-plus groups for a Word32 slot).
- **Existing golden data**: NONE — no repository vector exercises a wrapping varint. The behaviour is fully determined by `decode7BitVarLength` plus `decodeVariableLengthWord64` above; the arithmetic was recomputed independently for this entry.

### ADR-49: Only the Byron address HASH PREIMAGE is decoded canonically — the outer array, the tag-24 bytestring, and the CRC uint all accept non-minimal CBOR, and such an address is accepted with its raw bytes retained
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: NEW 2026-09-03, added from review gap analysis
- **Deviation**: MUST-INHERIT — canonicity is scoped to the hash preimage, so a canonical-only Byron parser rejects addresses that are on chain
- **Applies to**: Byron era, and Shelley+ eras wherever a `BootstrapAddress` appears in a `TxOut`
- **Behaviour**: Byron enforces canonical CBOR in exactly one place, and it is not the wire wrapper. `Address'` — the 3-tuple that is hashed to form `addrRoot` — decodes with `decodeListLenCanonical` and canonical component decoders (`eras/byron/ledger/impl/src/Cardano/Chain/Common/Address.hs:131-138`), with the in-source justification "We need to use canonical encodings for @Address'@ so that all implementations agree on the `AddressHash`."

  Everything outside that preimage is decoded with ordinary, non-canonical primitives:
  - the outer 2-element array via `enforceSize` = `decodeListLen >>= matchSize` (`libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/Decoder.hs:1353-1354`), which checks the *count*, not the encoding of the count;
  - the tag-24 bytestring via `decodeUnknownCborDataItem` = `decodeNestedCborBytes` (`Chain/Common/CBOR.hs:97-98`), i.e. `decodeTag` plus `decodeBytes`;
  - the CRC via `decCBOR @Word32` (`CBOR.hs:135-137`).

  So `98 02` (array(2) with a 1-byte length) and `59 0046` (bytes(70) with a 2-byte length) are accepted where `82` and `58 46` are canonical, and a non-minimally-encoded CRC uint is accepted too. Such an address decodes, its CRC still checks out over the same inner bytes (ADR-14 — the CRC preimage is the inner tuple and does not change), its `addrRoot` still matches, and `decodeBootstrapAddress` retains **the raw buffer** as the `CompactAddr` (`Address.hs:700-703`), non-minimal wrapper bytes and all (ADR-09's per-shape table). **UNVERIFIED**: this was established by reading the decoders, not by feeding a hand-built non-minimal address through `decodeAddr`; the closing evidence is to decode `98 02 d818 5846 <inner 70 bytes> 1a03f38741` and confirm it yields the same `Address` as `Address0`.
- **Naive-implementation trap**: Reaching for a canonical-only CBOR parser for Byron addresses. It is the obvious choice — Byron *is* the era with the canonicity requirement, the in-source comment says so, and CIP-21-style strictness is the modern default. But the requirement is scoped to the hash preimage only, precisely because that is what must be reproducible across implementations. A canonical-only parser applied to the whole address rejects addresses the reference accepts, which for a Shelley+ `TxOut` is a hard block-validation failure. The correct split is: **strict canonical decoding inside the tag-24 payload, permissive decoding outside it.**
- **Evidence**: `cardano-ledger/eras/byron/ledger/impl/src/Cardano/Chain/Common/Address.hs:131-138`
  ```haskell
  -- We need to use canonical encodings for @Address'@ so that all implementations
  -- agree on the `AddressHash`. The components of the @Address'@ also have
  -- canonical encodings enforced.
  instance DecCBOR Address' where
    decCBOR = do
      len <- decodeListLenCanonical
      matchSize "Address'" 3 len
      fmap Address' $ (,,) <$> decCBOR <*> decCBOR <*> decCBOR
  ```
  versus the permissive wrapper, `libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/Decoder.hs:1353-1354`
  ```haskell
  enforceSize :: Text.Text -> Int -> Decoder s ()
  enforceSize lbl requestedSize = decodeListLen >>= matchSize lbl requestedSize
  ```
- **Consequence if wrong**: A canonical-only Byron decoder rejects any historically-recorded address whose wrapper used a non-minimal length — a decode failure inside block validation, i.e. chain-sync failure. Conversely, a decoder that is permissive *inside* the preimage computes a different `addrRoot` and rejects legitimate addresses for a CRC/root mismatch.
- **Test vector**: Take `Address0` (ADR-20) and rewrite only the wrapper: replace the leading `82` with `98 02`, and/or `58 46` with `59 0046`, leaving the 70 inner bytes and the CRC `1a03f38741` untouched. Each variant must be ACCEPTED and must decode to the identical `Address` value as `Address0`, with the identical `addrRoot` `abeaaa8f…decea1b7`. Negative control: making the same non-minimal substitution *inside* the inner 3-tuple (e.g. `98 03` for the inner `83`) must be REJECTED, because `decodeListLenCanonical` refuses it.
- **Existing golden data**: NONE — the goldens are all canonical. The variants above must be synthesised from `eras/byron/ledger/impl/golden/cbor/common/Address0`.

### ADR-50: `isBootstrapCompactAddr` and `isPayCredScriptCompactAddr` are single-BIT tests on byte 0, not decoders — safe only on an already-validated `CompactAddr`
- **Severity**: INTEROP
- **Verified**: NEW 2026-09-03, added from review gap analysis
- **Deviation**: MAY-HARDEN — internal classifiers over already-validated `CompactAddr` bytes; making them do the real header check changes no verdict
- **Applies to**: all eras, any code classifying compact address bytes without decoding them
- **Behaviour**: `cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/Address.hs:967-973`:
  ```haskell
  isPayCredScriptCompactAddr :: CompactAddr -> Bool
  isPayCredScriptCompactAddr (UnsafeCompactAddr bytes) =
    testBit (SBS.index bytes 0) payCredIsScript      -- bit 4 only

  isBootstrapCompactAddr :: CompactAddr -> Bool
  isBootstrapCompactAddr (UnsafeCompactAddr bytes) = testBit (SBS.index bytes 0) byron   -- bit 7 only
  ```
  Neither validates anything. `isBootstrapCompactAddr` tests **bit 7 alone**, whereas the actual Byron discriminator is equality with the whole byte `0x82` (ADR-02) — so on arbitrary bytes it answers "Byron" for `0x80`, `0x81`, `0x83`-`0xFF`, none of which the `Addr` decoder would route to Byron, and for `0xE0`-`0xF1`, which are account-address headers (ADR-10). `isPayCredScriptCompactAddr` tests bit 4 alone, which is meaningless for a Byron address. Both are correct as written *because* their argument is a `CompactAddr`, a type whose values can only be produced by a successful decode, so byte 0 is already known to be one of the 16 valid Shelley headers or exactly `0x82`.
- **Naive-implementation trap**: Lifting these one-liners out as general-purpose classifiers for raw address bytes — they read like exactly that, and they are the fast path a reimplementer will want for a UTxO index. Used on unvalidated input they misclassify silently, with no error to notice. In a Java port the invariant is not carried by the type system for free: if the compact-address wrapper can be constructed from arbitrary bytes (a `byte[]` field, a deserialised cache entry, a MemPack-decoded value), these predicates stop being safe. Either keep an equivalent "only constructible by a successful decode" invariant, or make the classifiers do the real header check (`b == 0x82` for Byron).
- **Evidence**: `cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/Address.hs:967-973` (quoted above); the real Byron test at `Address.hs:546-552` (`isByronAddress = (== headerByron)`, ADR-02)
- **Consequence if wrong**: A UTxO index or filter that classifies raw bytes with a bit-7 test treats `0x80`-prefixed and `0xE0`/`0xF0`-prefixed data as Byron addresses — wrong bucketing, and, if it then attempts a Byron decode, wrong error paths. Not consensus-breaking on validated data, hence INTEROP, but a silent corruption source on any path where the validation invariant is not actually held.
- **Test vector**: `isBootstrapCompactAddr` over byte 0 = `0x82` must be true and over `0x00`,`0x40`,`0x60`,`0x70` must be false — that much is shared with a correct implementation. The discriminating inputs are byte 0 = `0x80`, `0x81`, `0x8F`, `0xE0`, `0xF1`: the bit-7 predicate says "Byron" for all five, while `decodeAddr` rejects the first three outright (ADR-01/ADR-02) and routes the last two to `AccountAddress` (ADR-10). Document which of the two answers your implementation gives, and never feed it unvalidated bytes.
- **Existing golden data**: NONE; derivable from the header tables in ADR-01 and ADR-10.

### ADR-51: Ledger-STATE `TxOut` decoding is version-independent and always fully lenient — `DecShareCBOR` uses `fromCborBackwardsBothAddr` regardless of decoder version
- **Severity**: INTEROP
- **Verified**: NEW 2026-09-03, added from review gap analysis
- **Deviation**: MAY-HARDEN — ledger-state snapshot decoding only, never chain data — but here leniency is what lets Bean read a reference-produced snapshot at all
- **Applies to**: all eras from Babbage onward for the Babbage `TxOut` shape; matters only for consuming ledger-state snapshots, never for chain data
- **Behaviour**: The `DecCBOR` instance — the chain path — is version-gated as ADR-04 describes: `decCBOR = decodeBabbageTxOut fromCborBothAddr` (`eras/babbage/impl/src/Cardano/Ledger/Babbage/TxOut.hs:512-514`). The `DecShareCBOR` instance — the state path — is not:
  ```haskell
  decShareCBOR credsInterns = do
    txOut <-
      peekTokenType >>= \case
        TypeBytes -> decodeMemPack
        TypeBytesIndef -> decodeMemPack
        _ -> decodeBabbageTxOut fromCborBackwardsBothAddr
    pure $! internBabbageTxOut (interns credsInterns) txOut
  ```
  (`Babbage/TxOut.hs:520-531`). `fromCborBackwardsBothAddr` is the **fully lenient** decoder (`decodeAddrStateLenientT True True`, ADR-04's version-<7 tier): pointer leniency on, trailing-junk tolerance on, `CompactAddr` cropped to the consumed prefix. There is no `ifDecoderVersionAtLeast` anywhere on this branch, so a Conway or Dijkstra snapshot decodes its non-MemPack `TxOut`s with Shelley-era permissiveness.
- **Naive-implementation trap**: Assuming one `TxOut` decoder serves both purposes, and gating it on the decoder version because that is what the chain path does. A reimplementation that applies Conway strictness to a state snapshot will reject entries the reference reads back fine — entries that are in the snapshot precisely because they were accepted leniently when they arrived on chain years earlier. The two decoders are deliberately different and the state one must stay pinned to maximum leniency. Note also the shape dispatch: a `TypeBytes`/`TypeBytesIndef` token selects the MemPack path instead, which is a different encoding entirely.
- **Evidence**: `cardano-ledger/eras/babbage/impl/src/Cardano/Ledger/Babbage/TxOut.hs:520-531` (quoted above) versus `Babbage/TxOut.hs:512-514`
  ```haskell
  instance (EraScript era, Val (Value era)) => DecCBOR (BabbageTxOut era) where
    decCBOR = decodeBabbageTxOut fromCborBothAddr
  ```
- **Consequence if wrong**: Failure to load a reference-produced ledger state or snapshot, or a silently different `CompactAddr` for entries whose original bytes carried junk. No effect on block validity, hence INTEROP — but it blocks bootstrapping a reimplementation from a reference snapshot, which is the usual way one gets started.
- **Test vector**: A serialised `BabbageTxOut` whose address carries one trailing junk byte, decoded via the `DecShareCBOR` path at decoder version 9 or 12: must SUCCEED, with the junk dropped and the `CompactAddr` cropped to the address proper. The same bytes through the `DecCBOR` path at version 9: must FAIL. An implementation that shares one decoder between the two cannot satisfy both.
- **Existing golden data**: NONE located; the Alonzo (`eras/alonzo/impl/src/Cardano/Ledger/Alonzo/TxOut.hs:391-412`) and Shelley (`eras/shelley/impl/src/Cardano/Ledger/Shelley/TxOut.hs:57,159-162`) `TxOut` types have the analogous split.

### ADR-52: `Ptr` in ledger STATE has its own decoder-version-9 gate, independent of the address path — resolves ADR-08's open call-site question
- **Severity**: INTEROP
- **Verified**: NEW 2026-09-03, added from review gap analysis
- **Deviation**: MAY-HARDEN — ledger-state serialisation only; the `Ptr` codec inside an address is a separate, MUST-INHERIT one (ADR-05)
- **Applies to**: Shelley era onward, ledger-state serialization only (not the address wire format)
- **Behaviour**: ADR-08 identified a second `Ptr` codec, `DecCBORGroup Ptr`, gated on the same version-9 threshold as the address path but with its call site unresolved. The call sites are the two state structures that key maps by `Ptr`:
  - `saPtrs :: !(Map Ptr (Credential Staking))` in `ShelleyAccounts` (`cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/State/Account.hs:96`, with lenses at `175-182`);
  - `sisPtrStake :: !(Map.Map Ptr (CompactForm Coin))` in the Shelley incremental stake (`eras/shelley/impl/src/Cardano/Ledger/Shelley/State/Stake.hs:59`).

  Both serialise their keys through `DecCBORGroup Ptr` (`libs/cardano-ledger-core/src/Cardano/Ledger/Credential.hs:360-364`):
  ```haskell
  instance DecCBORGroup Ptr where
    decCBORGroup = do
      let decPtrStrict = Ptr <$> decCBOR <*> decCBOR <*> decCBOR
          decPtrNormalized = mkPtrNormalized <$> decCBOR <*> decCBOR <*> decCBOR
      ifDecoderVersionAtLeast (natVersion @9) decPtrStrict decPtrNormalized
  ```
  Same threshold as the address decoder, same `mkPtrNormalized` all-or-nothing clamp (ADR-08) below it — but a completely different encoding (three ordinary CBOR integers in a group, not the bespoke base-128 varints of ADR-05) and a completely different context.
- **Naive-implementation trap**: Two shapes for the same logical value. A reimplementer who writes one `Ptr` codec and reuses it will encode state pointers as address-style varints or address pointers as CBOR integers; either way the bytes are wrong. The shared version-9 threshold makes the two look like one mechanism, which is exactly what invites the merge. They are independent codecs that happen to have been tightened at the same era boundary.
- **Evidence**: `cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/Credential.hs:360-364` (quoted above); call sites at `eras/shelley/impl/src/Cardano/Ledger/Shelley/State/Account.hs:96` and `eras/shelley/impl/src/Cardano/Ledger/Shelley/State/Stake.hs:59`
- **Consequence if wrong**: Unreadable or wrongly-read ledger-state snapshots for any state containing registered pointer credentials. Pointers are a deprecated feature and no new ones are created, but historical state retains them, so this is a snapshot-compatibility concern rather than a validity one.
- **Test vector**: A `Ptr` encoded as a 3-element CBOR group with `certIx = 70000` (out of `Word16` range) must, at decoder version < 9, decode to `Ptr (SlotNo32 0) (TxIx 0) (CertIx 0)` — the same all-or-nothing clamp as ADR-08 — and at version >= 9 must FAIL to decode. Note the encoding: three plain CBOR uints, e.g. `18 64 02 03` for `Ptr 100 2 3`, and NOT the `Address.hs` varint form `64 02 03`.
- **Existing golden data**: NONE located; `mkPtrNormalized`'s doc comment (ADR-08) is the specification for the clamp, and the instance above for the shape.

### ADR-53: A Byron address's network discriminator feeds the Shelley `WrongNetwork` UTXO check — a testnet Byron address (attribute key 2 present) in a mainnet TxOut is a validity failure
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: NEW 2026-09-03, added from review gap analysis
- **Deviation**: MUST-INHERIT — a Byron address's attribute *is* its network id for the Shelley `WrongNetwork` check, so a bootstrap output's verdict depends on it
- **Applies to**: Byron era (its own check) and Shelley era onward (via the UTXO rule), for any TxOut holding a `BootstrapAddress`
- **Behaviour**: ADR-15 establishes that a Byron address signals testnet by *including* attribute key 2 and mainnet by *omitting* it. ADR-41 establishes that every TxOut address's network id is checked against the ledger's configured `Network`. The link between them is `getNetwork` (`cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/Address.hs:173-178`), which reads that attribute directly:
  ```haskell
  getNetwork :: Addr -> Network
  getNetwork (Addr n _ _) = n
  getNetwork (AddrBootstrap (BootstrapAddress byronAddr)) =
    case Byron.aaNetworkMagic . Byron.attrData . Byron.addrAttributes $ byronAddr of
      Byron.NetworkMainOrStage -> Mainnet
      Byron.NetworkTestnet _ -> Testnet
  ```
  This is the same `getNetwork` that `validateWrongNetwork` filters on (`eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Utxo.hs:481-492`), so a Byron address carrying key 2 in a TxOut on a mainnet-configured ledger produces a `WrongNetwork` failure and invalidates the transaction. Note what is NOT compared: the Shelley rule reduces the Byron `NetworkMagic` (a `Word32`) to a two-valued `Network` and compares that — the magic's numeric value is discarded, so a testnet Byron address with *any* magic fails identically on mainnet. The Byron era ran the stricter check: `validateTxOutNM` (`eras/byron/ledger/impl/src/Cardano/Chain/UTxO/Validation.hs:293-295`) compared the full `NetworkMagic` value against the expected one, `TxValidationNetworkMagicMismatch` on mismatch.
- **Naive-implementation trap**: Treating the Byron network attribute as Byron-only metadata that stops mattering after the hard fork, and defaulting `getNetwork` for bootstrap addresses to the ledger's configured network (or to `Mainnet`) instead of reading the attribute. That makes the check vacuously pass for every bootstrap output and accepts transactions the reference rejects. The inverse trap is carrying the Byron behaviour forward and comparing the magic *number* in Shelley+, which rejects nothing extra on mainnet but changes the failure surface on custom testnets, where a Byron address with a foreign magic is `Testnet` and passes.
- **Evidence**: `cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/Address.hs:173-178` (quoted above); the consumer at `cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Utxo.hs:481-492`; the Byron-era predecessor at `cardano-ledger/eras/byron/ledger/impl/src/Cardano/Chain/UTxO/Validation.hs:293-295`
- **Consequence if wrong**: Accepting a mainnet transaction with a testnet Byron output (or rejecting a legitimate one on a testnet) -> block-validation divergence, in the same class as ADR-41.
- **Test vector**: On a `Mainnet`-configured ledger, a TxOut whose address is the `Address3` golden (testnet, attribute `02 45 1a00982e0d`, ADR-16) must be REJECTED with `WrongNetwork`; the same TxOut with the `Address0` golden (mainnet, no key 2) must be ACCEPTED. `Address4` (testnet, magic 11111911, no HD payload) must also be REJECTED on mainnet, confirming that the magic's value is irrelevant to the Shelley-era decision.
- **Existing golden data**: `cardano-ledger/eras/byron/ledger/impl/golden/cbor/common/Address0` (mainnet), `Address3` and `Address4` (testnet) — the address halves of the vector exist; no UTXO-rule test pairing them with `WrongNetwork` was located.

### ADR-54: `AccountAddress` has no leniency, but its CONTAINER does have decoding rules this catalogue does not cover — withdrawals are a `Map AccountAddress Coin`
- **Severity**: INTEROP
- **Verified**: NEW 2026-09-03, added from review gap analysis
- **Deviation**: MUST-INHERIT — the withdrawal map's duplicate-key and ordering rules decide whether the transaction decodes at all
- **Applies to**: all eras; a scoping note, deliberately deferring to the CBOR catalogue
- **Behaviour**: ADR-10 establishes that `AccountAddress` itself is decoded strictly and unconditionally, with no version gate anywhere. That covers the 29 bytes of one key. It does not cover the map that holds them: `newtype Withdrawals = Withdrawals {unWithdrawals :: Map AccountAddress Coin}` with `deriving newtype (…, EncCBOR, DecCBOR)` (`cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/Address.hs:980-982`), and likewise `newtype DirectDeposits = DirectDeposits {unDirectDeposits :: Map AccountAddress Coin}`. The acceptance rules that then apply — whether duplicate keys are rejected or last-wins, whether keys must be in canonical order, whether indefinite-length maps are accepted, and whether any of that is version-gated — belong to the generic `Map` decoder, not to anything in `Address.hs`. They are in scope for the CBOR catalogue (01) and were not re-derived here.
- **Naive-implementation trap**: Concluding from ADR-10 that "reward accounts are fully strict, so withdrawals are fully specified" and building the withdrawal map with Java `Map` semantics (silently last-wins on duplicates, iteration order from the hash table). Key-level strictness says nothing about container-level acceptance; a duplicate-key withdrawal map is a real malformed-input case with a real reference answer, and it is not answered anywhere in this catalogue.
- **Evidence**: `cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/Address.hs:980-982`
  ```haskell
  newtype Withdrawals = Withdrawals {unWithdrawals :: Map AccountAddress Coin}
    deriving (Show, Eq, Ord, Generic)
    deriving newtype (NoThunks, NFData, EncCBOR, DecCBOR)
  ```
- **Consequence if wrong**: Divergent acceptance of a malformed withdrawal map — a transaction accepted or rejected differently from the reference — traced to a decoder this catalogue does not describe. Recorded here so the gap is explicit rather than assumed closed.
- **Test vector**: Deferred to catalogue 01. The cases to answer there: a withdrawal map with the same `AccountAddress` key twice; a map whose keys are not in canonical CBOR order; an indefinite-length map. For each, does the reference accept, and with which value?
- **Existing golden data**: NONE in this catalogue's scope.

### ADR-55: The PV-12 decoder swaps in `Anchor` and `Credential` are combinator refactors with identical acceptance sets — both go through `decodeRecordSum`/`decodeListLike`, resolving the open questions in ADR-29 and ADR-47
- **Severity**: INTEROP
- **Verified**: NEW 2026-09-03, added from review gap analysis
- **Deviation**: MECHANISM-FREE — both branches accept the same inputs, so Bean may use one decoder and drop the version gate entirely
- **Applies to**: all eras; the decoder-version-12 boundary specifically
- **Behaviour**: Two findings left a PV-12 decoder swap flagged as possibly divergent on malformed input. Neither is.

  **`Anchor` (ADR-29).** `cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/BaseTypes.hs:1003-1011`:
  ```haskell
  instance DecCBOR Anchor where
    decCBOR =
      ifDecoderVersionAtLeast (natVersion @12) decodeAnchor $
        decode $ RecD Anchor <! From <! From
      where
        decodeAnchor = decodeRecordNamed "Anchor" (const 2) $ Anchor <$> decCBOR <*> decCBOR
  ```
  Both branches are a fixed 2-element record over the same two component decoders, in the same order. `RecD … <! From <! From` compiles to a record decode of arity 2; `decodeRecordNamed "Anchor" (const 2)` is a record decode of arity 2. Same shape, same arity check, same components.

  **`Credential` (ADR-47).** The pre-12 branch uses `Summands`, which the `Coders` module implements *as* `decodeRecordSum`, the very function the post-12 `decodeCredential` calls directly (`libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/Decoder.hs:660-665`):
  ```haskell
  decodeRecordSum :: Text.Text -> (Word -> Decoder s (Int, a)) -> Decoder s a
  decodeRecordSum name decoder =
    snd <$> do
      decodeListLike name (decodeWord >>= decoder) $ \(size, _) n ->
        matchSize (Text.pack "Sum " <> name) size n
  ```
  So both branches route through the same `decodeListLike` + `matchSize` machinery, with the same tag dispatch (0 -> `KeyHashObj`, 1 -> `ScriptHashObj`, anything else invalid) and the same declared size of 2. The wire format is unversioned by explicit design (`Credential.hs:319-344`, "Credential serialization is unversioned, because it is needed for node-to-client communication"), and the acceptance set matches that intent.

  Both are refactors. The **UNVERIFIED** markers previously carried by ADR-29 and ADR-47 on this point are resolved: a reimplementation needs ONE decoder for each of these types, with no version gate.
- **Naive-implementation trap**: Building a version-gated dispatch for `Anchor` and `Credential` because the reference has an `ifDecoderVersionAtLeast` there. Two code paths that behave identically are two chances to make them differ; the gate is an artefact of an in-progress combinator migration, not a specification. The residual caution is narrow: the equality established here is at the level of "same combinator, same arity, same components", not a differential fuzz of every malformed input. If a divergence is ever observed, it would have to come from `decodeListLike`'s handling of indefinite-length encodings, which is shared by both branches anyway.
- **Evidence**: `cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/BaseTypes.hs:1003-1011` and `libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/Decoder.hs:660-665` (both quoted above); `Coders.hs:479,514` for the `Summands` -> `decodeRecordSum` implementation; `libs/cardano-ledger-core/src/Cardano/Ledger/Credential.hs:319-344`
- **Consequence if wrong**: None expected. Recorded to close two open items and to stop a reimplementation from spending effort on a version gate that carries no behaviour.
- **Test vector**: Differential, and expected to show no difference: decode `[0, <28-byte keyhash>]`, `[1, <28-byte scripthash>]`, `[2, <28-byte hash>]` (invalid tag), `[0, <keyhash>, <extra>]` (arity 3), and the indefinite-length forms of each, under simulated decoder versions 11 and 12. Every input must produce the same accept/reject on both sides. The same exercise for `Anchor` with a 1-, 2-, and 3-element record.
- **Existing golden data**: NONE located; the test above is a differential property, not a golden.

### ADR-56: ADR-12's "real key material" is ASCII, not an Ed25519 point — the golden address vectors are exact, but they do not exercise a key-to-hash pipeline
- **Severity**: INTEROP
- **Verified**: NEW 2026-09-03, added from review gap analysis
- **Deviation**: MUST-INHERIT — a coverage caveat, not a freedom: the verkey-to-`KeyHash` derivation it leaves untested (ADR-26) is itself acceptance-critical
- **Applies to**: Shelley era onward; a caveat on the reference data in ADR-12
- **Behaviour**: ADR-12 presents the Shelley golden address vectors as an end-to-end verkey -> hash -> address chain with "real key material". The hashes are real and the vectors are exact, but the input is not a key. `eras/shelley/test-suite/test/Test/Cardano/Ledger/Shelley/Serialisation/Golden/Address.hs:189`:
  ```haskell
  paymentKey = keyBlake2b224 $ B16.encode "1a2a3a4a5a6a7a8a"
  ```
  `B16.encode` hex-*encodes* the 16-byte ASCII string `1a2a3a4a5a6a7a8a`, producing the 32-byte ASCII string `31613261336134613561366137613861` — which is then hashed as if it were a verification key. It is not a point on Curve25519 and no signature can ever be produced for it. The staking key at line 191 is the same construction over `1c2c3c4c5c6c7c8c`.

  Recomputed and confirmed: `Blake2b-224(31613261336134613561366137613861)` = `8a4d111f71a79169c50bcbc27e1e20b6e13e87ff8f33edc3cab419d4` and `Blake2b-224(31633263336334633563366337633863)` = `08b2d658668c2e341ee5bda4477b63c5aca7ec7ae4e3d196163556a4`, exactly the hashes embedded in ADR-12's golden hex. So the vectors are perfectly good for validating **Blake2b-224 plus address framing**; they simply prove nothing about key handling.
- **Naive-implementation trap**: Passing these vectors and concluding the key-to-credential path is correct. Every real bug in that path — deserialising a 32-byte Ed25519 point, rejecting a 33-byte input (ADR-34), hashing the raw key rather than its CBOR encoding (ADR-26) — is invisible to a test whose "key" is an arbitrary 32-byte string that no deserialiser ever validates.
- **Evidence**: `cardano-ledger/eras/shelley/test-suite/test/Test/Cardano/Ledger/Shelley/Serialisation/Golden/Address.hs:141,189-191`
  ```haskell
  -- 32-byte verification key is expected, vk, ie., public key without chain code.
  -- The verification key undergoes Blake2b_224 hashing
  -- and should be 28-byte in the aftermath
  keyBlake2b224 :: BS.ByteString -> Credential kh
  ...
  paymentKey = keyBlake2b224 $ B16.encode "1a2a3a4a5a6a7a8a"
  ```
- **Consequence if wrong**: A false sense of coverage. No divergence follows from the vectors themselves — they are exact — only from trusting them to test more than they do.
- **Test vector**: Keep ADR-12's vectors for the framing, and add one with a genuine key. The Ed25519 public key of the all-zero 32-byte seed is
  ```
  pubkey  3b6a27bcceb6a42d62a3a8d02a6f0d73653215771de243a63ac048a18b59da29
  KeyHash cb9358529df4729c3246a2a033cb9821abbfd16de4888005904abc41
  ```
  (both computed independently for this entry; `Blake2b-224` of the raw 32 pubkey bytes, no CBOR wrapping, per ADR-26). Wrapped as a mainnet enterprise address that is header `61` followed by the 28 hash bytes. This key also appears as one of the two witness keys in `eras/conway/impl/golden/tx.cbor` (ADR-25), which is a convenient cross-check.
- **Existing golden data**: `cardano-ledger/eras/shelley/test-suite/test/Test/Cardano/Ledger/Shelley/Serialisation/Golden/Address.hs` (exact, but ASCII-keyed); the zero-seed vector above is in no repository golden.
