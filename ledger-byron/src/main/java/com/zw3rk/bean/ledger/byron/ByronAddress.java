/*
 * Copyright 2026 zw3rk pte. ltd.
 * Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.zw3rk.bean.ledger.byron;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborSegments;
import com.zw3rk.bean.cbor.CborWriter;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.zip.CRC32;

/**
 * A decoded Byron address (CIP-0019 Byron CDDL):
 *
 * <pre>
 *   BYRON_ADDRESS  = [ #6.24(bstr &lt;&lt;payload&gt;&gt;), uint32 crc32 ]
 *   payload        = [ bytes .size 28, attributes, addr_type ]   ; root = blake2b224(sha3_256(..))
 * </pre>
 *
 * <p>The {@code crc32} covers the <b>serialized payload</b> (the inner bytestring content), so a
 * correct decode reproduces it — {@link #decode} fails loud on a mismatch, which makes the CRC the
 * structural-integrity check that validates the Base58 + CBOR decode against real addresses.
 *
 * <p>This is decode-only: it reads the 28-byte {@code root} (which is itself the address hash — the
 * spending-data preimage is <em>not</em> carried by an address), the raw {@code attributes} map,
 * and the {@code addrType}. The full root recomputation from a public key (SHA3-256 then
 * Blake2b-224) is performed during spending witness verification in {@link
 * ByronWitness#derivedAddressRoot(byte[])}.
 *
 * <p><b>byte[] accessors return internal references</b> — treat {@link #raw()}, {@link #root()},
 * and {@link #attributesCbor()} as read-only; use {@link #toCbor()} for a defensive copy of the
 * wire bytes.
 */
public record ByronAddress(byte[] raw, byte[] root, byte[] attributesCbor, int addrType, long crc) {

  public ByronAddress {
    raw = raw.clone();
    root = root.clone();
    attributesCbor = attributesCbor.clone();
  }

  /** Decode a Byron address from its Base58 text form. */
  public static ByronAddress fromBase58(String base58) {
    return decode(Base58.decode(base58));
  }

  /**
   * Decode a Byron address from its CBOR bytes, validating the embedded CRC32. The bytes must be
   * <em>exactly</em> one address — trailing bytes are rejected, so {@link #toCbor()} and {@link
   * #encode()} always agree for a decoded address.
   *
   * @throws IllegalArgumentException if the bytes are not a CRC-valid Byron address
   */
  public static ByronAddress decode(byte[] cbor) {
    return decode(cbor, true);
  }

  /**
   * As {@link #decode(byte[])} without HC49's canonicity rules and L1's definite-length and
   * address-type rules: the CRC and the {@code [root, attributes, addrType]} structure are checked,
   * the payload and root may be indefinite byte strings, the attributes need only be a map from a
   * Word8 key to a byte string (any length form, any key order) and the address type any unsigned
   * integer up to 255. For {@link ByronTxRules#addressFacts} only, so that the network-magic and
   * unknown-attribute rules still judge an address whose sole fault is its canonicity (HC12 × HC49);
   * such an address is still refused by {@link #decode(byte[])}.
   *
   * @throws IllegalArgumentException if the bytes are not a CRC-valid Byron address structure
   */
  static ByronAddress decodeStructure(byte[] cbor) {
    return decode(cbor, false);
  }

  private static ByronAddress decode(byte[] cbor, boolean canonical) {
    try {
      CborReader r = new CborReader(MemorySegment.ofArray(cbor));
      if (r.readArrayHeader() != 2) {
        throw new IllegalArgumentException("Byron address must be a 2-element array");
      }
      // The tag-24 payload stays a slice of the input: the CRC and the field decode below
      // both read it without copying it to a byte[] first.
      // L1: upstream reads the payload with decodeNestedCborBytes = tag 24 >> decodeBytes, which is
      // definite-only below decoder version 12 (Byron decodes at byronProtVer = 1).
      MemorySegment payload =
          canonical ? r.readCborInCborDefinite() : r.readCborInCbor(); // tag-24 bstr content
      long crc = r.readUInt();
      if (r.hasRemaining()) {
        // A Byron address is exactly the 2-element array; trailing bytes are not part of it. Left
        // unchecked, they were kept in `raw` — so `toCbor()` returned the junk-bearing bytes while
        // `encode()` re-serialized the clean form, and the two disagreed for the same address.
        throw new IllegalArgumentException("trailing bytes after a Byron address");
      }
      long recomputed = crc32(payload);
      if (recomputed != crc) {
        throw new IllegalArgumentException(
            "Byron address CRC32 mismatch: encoded "
                + crc
                + " but payload hashes to "
                + recomputed);
      }
      CborReader p = new CborReader(payload);
      if (p.readArrayHeader() != 3) {
        throw new IllegalArgumentException("Byron address payload must be a 3-element array");
      }
      // L1: the root is an AbstractHash, read as a ShortByteString by decodeByteArray: definite-only
      // below decoder version 12 (Cardano/Crypto/Hashing.hs:155-165).
      byte[] root =
          CborSegments.bytes(canonical ? p.readByteStringDefinite() : p.readByteString());
      if (root.length != 28) {
        throw new IllegalArgumentException(
            "Byron address root must be 28 bytes, got " + root.length);
      }
      byte[] attributes = p.readRawItem().toArray(ValueLayout.JAVA_BYTE);
      final int addrType;
      if (canonical) {
        requireAttributesShape(attributes);
        addrType = readCanonicalWord8(p);
      } else {
        requireAttributesStructure(attributes);
        long type = p.readUInt();
        if (type < 0 || type > 255) {
          throw new IllegalArgumentException("Byron address type must be a Word8");
        }
        addrType = (int) type;
      }
      if (p.hasRemaining()) {
        // Same reason inside the tag-24 payload: junk after `[root, attributes, addrType]` would be
        // covered by the CRC yet dropped by any re-encode.
        throw new IllegalArgumentException("trailing bytes after a Byron address payload");
      }
      return new ByronAddress(cbor, root, attributes, addrType, crc);
    } catch (IllegalArgumentException e) {
      throw e;
    } catch (RuntimeException e) {
      throw new IllegalArgumentException("malformed Byron address CBOR", e);
    }
  }

  /**
   * Decode a Byron address from its CBOR bytes, validating the embedded CRC32 and full payload
   * structure exactly as {@link #decode(byte[])} does, and copy its 28-byte root into {@code
   * dst[dstOffset .. dstOffset + 28)} without allocating the {@link ByronAddress} record or cloning
   * the raw/attributes arrays.
   *
   * @throws IllegalArgumentException if the bytes are not a CRC-valid Byron address
   */
  public static void decodeRootInto(byte[] cbor, byte[] dst, int dstOffset) {
    try {
      CborReader r = new CborReader(MemorySegment.ofArray(cbor));
      if (r.readArrayHeader() != 2) {
        throw new IllegalArgumentException("Byron address must be a 2-element array");
      }
      MemorySegment payload = r.readCborInCborDefinite(); // L1: definite only, as decode
      long crc = r.readUInt();
      if (r.hasRemaining()) {
        throw new IllegalArgumentException("trailing bytes after a Byron address");
      }
      long recomputed = crc32(payload);
      if (recomputed != crc) {
        throw new IllegalArgumentException(
            "Byron address CRC32 mismatch: encoded "
                + crc
                + " but payload hashes to "
                + recomputed);
      }
      CborReader p = new CborReader(payload);
      if (p.readArrayHeader() != 3) {
        throw new IllegalArgumentException("Byron address payload must be a 3-element array");
      }
      MemorySegment root = p.readByteStringDefinite(); // L1: definite only, as decode
      if (root.byteSize() != 28) {
        throw new IllegalArgumentException(
            "Byron address root must be 28 bytes, got " + root.byteSize());
      }
      requireAttributesShape(p.readRawItem().toArray(ValueLayout.JAVA_BYTE));
      readCanonicalWord8(p);
      if (p.hasRemaining()) {
        throw new IllegalArgumentException("trailing bytes after a Byron address payload");
      }
      MemorySegment.copy(root, ValueLayout.JAVA_BYTE, 0, dst, dstOffset, 28);
    } catch (IllegalArgumentException e) {
      throw e;
    } catch (RuntimeException e) {
      throw new IllegalArgumentException("malformed Byron address CBOR", e);
    }
  }

  /**
   * ZD120 / HC49: the attributes of an address are {@code Attributes AddrAttributes}, read by
   * {@code decCBORAttributes} as {@code Map Word8 ByteString} at {@code byronProtVer = 1}, below 2,
   * so by {@code decodeMapSkel} (cardano-ledger {@code a8202cd7f3}, {@code
   * Byron/Chain/Common/Attributes.hs:213-222}, {@code libs/cardano-ledger-binary/.../Decoder.hs:
   * 726-756, :800-813}; identical at {@code cardano-ledger-conway-1.22.1.0}): a definite-length map
   * whose keys are strictly increasing (descending or repeated keys are a canonicity violation),
   * each key a Word8 and each value a definite byte string, read whole and with nothing after it.
   * Then the two attributes the ledger interprets ({@code AddrAttributes.hs}): key 1, the HD
   * derivation path, is one canonical definite byte string read whole ({@code decodeFull
   * byronProtVer}, {@code decodeBytesCanonical}), and key 2, the network magic, is a canonical
   * Word32 read whole ({@code decodeWord32Canonical}). Any other item is refused, a CRC that covers
   * it notwithstanding: the CRC is the forger's to compute.
   */
  private static void requireAttributesShape(byte[] attributes) {
    CborReader a = new CborReader(MemorySegment.ofArray(attributes));
    long pairs = a.readMapHeader();
    if (pairs < 0) {
      throw new IllegalArgumentException("Byron address attributes must be a definite-length map");
    }
    long previous = -1;
    for (long i = 0; i < pairs; i++) {
      long key = a.readUInt();
      if (key < 0 || key > 255) {
        throw new IllegalArgumentException(
            "Byron address attribute key must be a Word8, was " + Long.toUnsignedString(key));
      }
      if (key <= previous) {
        throw new IllegalArgumentException(
            "Byron address attribute keys must be strictly increasing: " + key + " after " + previous);
      }
      previous = key;
      byte[] value = CborSegments.bytes(a.readByteStringDefinite());
      if (key == 1) {
        requireCanonicalByteString(value);
      } else if (key == 2 && !isCanonicalWord32(value)) {
        throw new IllegalArgumentException(
            "Byron address network magic must be a canonical Word32");
      }
    }
    if (a.hasRemaining()) {
      throw new IllegalArgumentException("trailing bytes after the Byron address attributes");
    }
  }

  /**
   * The ZD120 structure of the attributes without HC49's canonicity rules: a map (definite or
   * indefinite, keys in any order) from a Word8 key to a byte string, with nothing after it. Only
   * for {@link #decodeStructure}.
   */
  private static void requireAttributesStructure(byte[] attributes) {
    CborReader a = new CborReader(MemorySegment.ofArray(attributes));
    long pairs = a.readMapHeader();
    for (long i = 0; pairs < 0 ? !a.tryReadBreak() : i < pairs; i++) {
      long key = a.readUInt();
      if (key < 0 || key > 255) {
        throw new IllegalArgumentException(
            "Byron address attribute key must be a Word8, was " + Long.toUnsignedString(key));
      }
      a.readByteString();
    }
    if (a.hasRemaining()) {
      throw new IllegalArgumentException("trailing bytes after the Byron address attributes");
    }
  }

  /**
   * The address type, read as upstream's {@code decodeWord8Canonical} (Chain/Common/
   * AddrSpendingData.hs:108-113, identical at {@code a8202cd7f3} and {@code
   * cardano-ledger-conway-1.22.1.0}): the shortest head, at most 255. {@code 18 00} for 0 is refused.
   * L1: the {@code DecCBOR AddrType} instance then accepts only tag 0 ({@code ATVerKey}) and 2
   * ({@code ATRedeem}); any other tag fails the decode with {@code DecoderErrorUnknownTag "AddrType"}
   * (tag 1, once scripts, never appeared on chain), so 1 and 3..255 are refused here too.
   */
  private static int readCanonicalWord8(CborReader p) {
    int head = p.peekHeadByte();
    long value = p.readUInt();
    if (value > 255 || head > 0x18 || (head == 0x18 && value < 24)) {
      throw new IllegalArgumentException("Byron address type must be a canonical Word8");
    }
    if (value != 0 && value != 2) {
      throw new IllegalArgumentException(
          "Byron address type must be 0 (ATVerKey) or 2 (ATRedeem), was " + value);
    }
    return (int) value;
  }

  /** {@code decodeFull byronProtVer} of {@code decodeBytesCanonical}: one shortest-head bstr. */
  private static void requireCanonicalByteString(byte[] cbor) {
    if (cbor.length == 0 || (cbor[0] & 0xe0) != 0x40 || (cbor[0] & 0x1f) == 0x1f) {
      throw new IllegalArgumentException("Byron address derivation path must be a byte string");
    }
    int info = cbor[0] & 0x1f;
    CborReader path = new CborReader(MemorySegment.ofArray(cbor));
    long len = path.readByteString().byteSize();
    boolean canonicalHeader =
        (info < 24 && len == info)
            || (info == 24 && len >= 24 && len <= 0xffL)
            || (info == 25 && len > 0xffL && len <= 0xffffL)
            || (info == 26 && len > 0xffffL && len <= 0xffff_ffffL)
            || (info == 27 && Long.compareUnsigned(len, 0xffff_ffffL) > 0);
    if (!canonicalHeader || path.hasRemaining()) {
      throw new IllegalArgumentException("Byron address derivation path is not canonical");
    }
  }

  /** cborg {@code decodeWord32Canonical} over exactly {@code cbor}: shortest head, <= 2^32-1. */
  private static boolean isCanonicalWord32(byte[] cbor) {
    if (cbor.length == 0 || (cbor[0] & 0xe0) != 0) {
      return false;
    }
    int info = cbor[0] & 0x1f;
    if (info < 24) {
      return cbor.length == 1;
    }
    int width =
        switch (info) {
          case 24 -> 1;
          case 25 -> 2;
          case 26 -> 4;
          default -> -1;
        };
    if (width < 0 || cbor.length != 1 + width) {
      return false;
    }
    long value = 0;
    for (int i = 1; i < cbor.length; i++) {
      value = (value << 8) | (cbor[i] & 0xffL);
    }
    return switch (width) {
      case 1 -> value >= 24;
      case 2 -> value > 0xffL;
      default -> value > 0xffffL;
    };
  }

  /**
   * Recompute the CRC32 over the payload and compare to the encoded value (an invariant of decode).
   */
  public boolean crcValid() {
    CborReader r = new CborReader(MemorySegment.ofArray(raw));
    r.readArrayHeader();
    MemorySegment payload = r.readCborInCbor();
    return crc32(payload) == crc;
  }

  /**
   * Whether the attribute map is empty (a plain Yoroi-style address with no derivation path/magic).
   */
  public boolean attributesEmpty() {
    return new CborReader(MemorySegment.ofArray(attributesCbor)).readMapHeader() == 0;
  }

  /** A defensive copy of the original wire (CBOR) bytes. */
  public byte[] toCbor() {
    return raw.clone();
  }

  /**
   * Re-encode an address from its components to the canonical Byron wire form, computing the CRC32
   * over the freshly serialized payload: {@code [ #6.24(bstr [root, attributes, addrType]), crc32
   * ]}. For a well-formed address this reproduces the original bytes; it is also the construction
   * path for a newly built address (e.g. from a verified bootstrap-witness root, M8.8).
   */
  public static byte[] encode(byte[] root, byte[] attributesCbor, int addrType) {
    byte[] payload =
        new CborWriter()
            .writeArrayHeader(3)
            .writeBytes(root)
            .writeEncoded(attributesCbor) // the attribute map, spliced verbatim
            .writeUInt(addrType)
            .toByteArray();
    return new CborWriter()
        .writeArrayHeader(2)
        .writeCborInCbor(payload) // tag-24 wrapped payload
        .writeUInt(crc32(payload))
        .toByteArray();
  }

  /**
   * This address re-encoded from its components — reproduces {@link #toCbor()} for a valid address.
   */
  public byte[] encode() {
    return encode(root, attributesCbor, addrType);
  }

  /** The Base58 text form (the address as it appears to users / on the wire as a string). */
  public String toBase58() {
    return Base58.encode(encode());
  }

  private static long crc32(byte[] data) {
    CRC32 crc = new CRC32();
    crc.update(data);
    return crc.getValue();
  }

  /** As {@link #crc32(byte[])}, over a slice: no copy of the payload to hash. */
  private static long crc32(MemorySegment data) {
    CRC32 crc = new CRC32();
    crc.update(data.asByteBuffer());
    return crc.getValue();
  }
}
