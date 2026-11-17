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
package com.zw3rk.bean.ledger.conway;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborSegments;
import com.zw3rk.bean.cbor.CborWriter;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.ByteOrder;
import java.util.zip.CRC32;

/**
 * Extract the payment {@link Credential} from a Cardano address.
 *
 * <p>Two on-the-wire representations occur:
 *
 * <ul>
 *   <li><b>CIP-19 (Shelley) bytes</b> — the address as serialised in transaction outputs and in the
 *       MemPack {@code CompactAddr} forms (TxOut tags 0/1/4/5). Byte 0 is the header: bit 7 set
 *       marks a Byron/bootstrap address (no Shelley credential), otherwise bit 4 set marks the
 *       payment credential as a script, and bytes [1, 29) are the 28-byte credential hash.
 *       (Verified against cardano-ledger {@code Cardano.Ledger.Address}: {@code payCredIsScript =
 *       4}, {@code headerIsPaymentScript}.)
 *   <li><b>{@code Addr28Extra}</b> — the packed payment-hash form used by the MemPack ada-only
 *       TxOut tags 2/3. A 32-byte blob of four host-endian {@code Word64} {@code (w0,w1,w2,w3)};
 *       the 28-byte hash is the big-endian rendering {@code BE(w0)‖BE(w1)‖BE(w2)‖BE(high 32 bits of
 *       w3)} ({@code PackedBytes28}), and {@code w3} bit 0 set means the payment credential is a
 *       <em>key</em> hash (clear means a script). (Verified against {@code
 *       Cardano.Ledger.Alonzo.TxOut.decodeAddress28}.)
 * </ul>
 */
public final class Addresses {

  private Addresses() {}

  private static final int BYRON_HEADER_BIT = 0x80; // header bit 7
  private static final int NOT_BASE_BIT = 0x40; // header bit 6 (set => enterprise/pointer/reward)
  private static final int STAKE_SCRIPT_BIT = 0x20; // header bit 5 (base addr: stake is a script)
  private static final int PAYMENT_SCRIPT_BIT = 0x10; // header bit 4
  private static final int NETWORK_NIBBLE = 0x0F; // header low nibble = network id
  private static final int BASE_ADDRESS_LEN = 57; // header + 28-byte payment + 28-byte stake

  /**
   * A discriminated payment-address decode. A valid bootstrap address can never be confused with
   * short/malformed bytes or with an entry whose legacy constructor retained no address.
   */
  public sealed interface PaymentAddress
      permits PaymentAddress.Shelley,
          PaymentAddress.Bootstrap,
          PaymentAddress.Malformed,
          PaymentAddress.Unknown {

    /**
     * A valid Shelley output address: its payment credential and, for a pointer address, the {@code
     * stakePointer} its stake reference names ({@code null} for a base or an enterprise address,
     * and for an entry rebuilt from a credential alone).
     */
    record Shelley(Credential credential, StakePointer stakePointer) implements PaymentAddress {
      /** A Shelley address known by its payment credential only: no stake pointer. */
      public Shelley(Credential credential) {
        this(credential, null);
      }
    }

    /** A CRC-valid Byron address with its exact root, attributes, type, and Shelley network id. */
    record Bootstrap(byte[] root, byte[] attributesCbor, int addressType, int networkId)
        implements PaymentAddress {
      public Bootstrap {
        root = root.clone();
        attributesCbor = attributesCbor.clone();
      }

      @Override
      public byte[] root() {
        return root.clone();
      }

      @Override
      public byte[] attributesCbor() {
        return attributesCbor.clone();
      }
    }

    /** Address bytes that are neither a valid Shelley output address nor a valid Byron address. */
    record Malformed(byte[] raw, String reason) implements PaymentAddress {
      public Malformed {
        raw = raw.clone();
      }

      @Override
      public byte[] raw() {
        return raw.clone();
      }
    }

    /** A legacy/synthetic UTxO entry whose constructor supplied no raw output address. */
    record Unknown() implements PaymentAddress {}
  }

  /** Shared non-null marker for legacy/synthetic UTxO entries with no retained raw address. */
  public static final PaymentAddress UNKNOWN_PAYMENT_ADDRESS = new PaymentAddress.Unknown();

  /**
   * The canonical encoding of a valid Byron (bootstrap) address: what the stock node holds as its
   * {@code CompactAddr} ({@code compactAddr = serialiseAddr}, {@code Address.hs:427-428}) and
   * {@code putAddr} writes ({@code :279-280}), {@code serialize byronProtVer} of the decoded
   * value. The payload array is written with its shortest head ({@code 83}), the attribute map and
   * every value likewise, and the CRC is recomputed over the canonical payload bytes — a wide
   * payload head ({@code 9803}) decodes but re-encodes as {@code 83} with a new CRC. Throws {@link
   * IllegalStateException} when the bytes are not a valid Byron address.
   */
  static byte[] canonicalBootstrapAddress(byte[] address) {
    if (!(decodePaymentAddress(address) instanceof PaymentAddress.Bootstrap bootstrap)) {
      throw new IllegalStateException("not a valid Byron address");
    }
    CborReader attributes = new CborReader(MemorySegment.ofArray(bootstrap.attributesCbor()));
    long entries = attributes.readMapHeader();
    if (entries < 0) {
      throw new IllegalStateException("bootstrap address attributes must be a definite map");
    }
    CborWriter rewritten = new CborWriter(bootstrap.attributesCbor().length);
    rewritten.writeMapHeader(entries);
    for (long index = 0; index < entries; index++) {
      rewritten.writeUInt(attributes.readUInt());
      rewritten.writeBytes(CborSegments.bytes(attributes.readByteStringDefinite()));
    }
    byte[] payload =
        new CborWriter(rewritten.size() + 64)
            .writeArrayHeader(3)
            .writeBytes(bootstrap.root())
            .writeEncoded(rewritten.toByteArray())
            .writeUInt(bootstrap.addressType())
            .toByteArray();
    CRC32 crc = new CRC32();
    crc.update(payload);
    return new CborWriter(payload.length + 16)
        .writeArrayHeader(2)
        .writeCborInCbor(payload)
        .writeUInt(crc.getValue())
        .toByteArray();
  }

  /**
   * Decode one raw output address without throwing. This is deliberately separate from {@link
   * #paymentCredentialOf(byte[])}: the legacy accessor preserves its old nullable contract, while
   * validation that needs Byron semantics consumes this exhaustive result.
   */
  public static PaymentAddress decodePaymentAddress(byte[] address) {
    if (address == null || address.length == 0) {
      return malformed(address, "address is empty");
    }
    if ((address[0] & 0xff) == 0x82) {
      return decodeBootstrapAddress(address);
    }
    int type = (address[0] & 0xff) >>> 4;
    boolean validLength =
        switch (type) {
          case 0, 1, 2, 3 -> address.length == BASE_ADDRESS_LEN;
          case 4, 5 -> address.length >= 32;
          case 6, 7 -> address.length == 29;
          default -> false;
        };
    if (!validLength) {
      return malformed(address, "invalid Shelley output address shape");
    }
    return new PaymentAddress.Shelley(paymentCredentialOf(address), stakePointerOf(address));
  }

  /**
   * L-NET-POINTER: the reason upstream's transaction-output address decoder refuses {@code address}
   * in the era whose lowest protocol major is at most {@code protocolMajor}, or {@code null} when
   * it accepts it.
   *
   * <p>cardano-ledger {@code a8202cd7f3}, {@code libs/cardano-ledger-core/src/Cardano/Ledger/
   * Address.hs}: {@code fromCborBothAddr} picks one of three modes from the decoder version, which
   * is the era's {@code eraProtVerLow} (consensus decodes a block and a mempool transaction with
   * {@code eraDecoder}). Era boundaries fall on majors 7 (Babbage) and 9 (Conway), so the enacted
   * major selects the same mode:
   *
   * <ul>
   *   <li>below 7, {@code fromCborBackwardsBothAddr}: trailing bytes are allowed and a pointer is
   *       three unbounded variable-length words ({@code decodePtrLenient});
   *   <li>7 and 8, {@code fromCborRigorousBothAddr True}: the whole address must be consumed, the
   *       pointer is still unbounded;
   *   <li>9 and above, {@code fromCborRigorousBothAddr False}: the whole address must be consumed
   *       and the pointer is {@code decodePtr}, a 32-bit slot and two 16-bit indices.
   * </ul>
   *
   * <p>Every mode refuses a Shelley header with any of the unused bits {@code 0b1000_1110} set
   * ({@code headerNonShelleyBits}; the network is bit 0 alone) and decodes a Byron address, header
   * {@code 0x82}, with {@code decodeFull'}, which consumes all of it.
   */
  public static String outputAddressViolation(byte[] address, int protocolMajor) {
    if (address == null || address.length == 0) {
      return "address is empty";
    }
    int header = address[0] & 0xff;
    if (header == 0x82) {
      return decodeBootstrapAddress(address) instanceof PaymentAddress.Malformed malformed
          ? malformed.reason()
          : null;
    }
    if ((header & 0x8e) != 0) {
      return "invalid Shelley address header: unused bits set";
    }
    int offset = 1 + 28; // header + payment credential hash
    if ((header & NOT_BASE_BIT) == 0) {
      offset += 28; // base address: stake credential hash
    } else if ((header & STAKE_SCRIPT_BIT) == 0 && offset <= address.length) {
      // pointer address
      offset =
          protocolMajor >= 9
              ? boundedPointer(address, offset)
              : lenientVarWord(address, lenientVarWord(address, lenientVarWord(address, offset)));
      if (offset < 0) {
        return "invalid pointer in Shelley address";
      }
    }
    if (offset > address.length) {
      return "Shelley address too short";
    }
    if (protocolMajor >= 7 && offset != address.length) {
      return "trailing bytes after Shelley address";
    }
    return null;
  }

  /** {@code decodePtr}: 32-bit slot, 16-bit tx index, 16-bit cert index; next offset or -1. */
  private static int boundedPointer(byte[] address, int offset) {
    int slotEnd = boundedVarWord(address, offset, 32);
    return boundedVarWord(address, boundedVarWord(address, slotEnd, 16), 16);
  }

  /**
   * {@code decodeVariableLengthWord32} / {@code Word16}: at most {@code ceil(bits / 7)} seven-bit
   * groups, the last with its continuation bit clear. An encoding that uses every group must leave
   * the spare high bits of its first group zero. Returns the next offset, or -1.
   */
  private static int boundedVarWord(byte[] address, int offset, int bits) {
    if (offset < 0) {
      return -1;
    }
    int groups = (bits + 6) / 7; // 5 for 32 bits, 3 for 16 bits
    for (int i = 0; i < groups; i++) {
      if (offset + i >= address.length) {
        return -1; // "Not enough bytes for decoding"
      }
      if ((address[offset + i] & 0x80) == 0) {
        if (i == groups - 1) {
          // The first byte must be the continuation bit followed by (7*groups - bits) zero bits:
          // 0b1111_0000 for 32 bits, 0b1111_1100 for 16 bits.
          int spare = 7 * groups - bits;
          int mask = 0xff & ~((1 << (7 - spare)) - 1);
          if ((address[offset] & mask) != 0x80) {
            return -1; // "More than N bits was supplied"
          }
        }
        return offset + i + 1;
      }
    }
    return -1; // "too many bytes."
  }

  /** {@code decodeVariableLengthWord64}: groups until one has its continuation bit clear. */
  private static int lenientVarWord(byte[] address, int offset) {
    if (offset < 0) {
      return -1;
    }
    for (int i = offset; i < address.length; i++) {
      if ((address[i] & 0x80) == 0) {
        return i + 1;
      }
    }
    return -1;
  }

  private static PaymentAddress decodeBootstrapAddress(byte[] address) {
    try {
      CborReader outer = new CborReader(MemorySegment.ofArray(address));
      if (outer.readArrayHeader() != 2) {
        throw new IllegalStateException("bootstrap address must contain two fields");
      }
      // The payload is CBOR-in-CBOR read with decodeBytes: definite-only below decoder version
      // 12, and Byron decodes at byronProtVer (Cardano/Chain/Common/CBOR.hs:97-98). An
      // indefinite-length payload (byron-payload-indefinite) is malformed.
      byte[] payload = outer.readCborInCborDefinite().toArray(ValueLayout.JAVA_BYTE);
      long encodedCrc = outer.readUInt();
      if (Long.compareUnsigned(encodedCrc, 0xffff_ffffL) > 0 || outer.hasRemaining()) {
        throw new IllegalStateException("invalid bootstrap address envelope");
      }
      CRC32 crc = new CRC32();
      crc.update(payload);
      if (crc.getValue() != encodedCrc) {
        throw new IllegalStateException("bootstrap address CRC mismatch");
      }

      CborReader inner = new CborReader(MemorySegment.ofArray(payload));
      if (inner.readArrayHeader() != 3) {
        throw new IllegalStateException("bootstrap address payload must contain three fields");
      }
      // The root and every attribute value are typed byte strings read with decodeBytes:
      // definite-only at byronProtVer.
      byte[] root = CborSegments.bytes(inner.readByteStringDefinite());
      if (root.length != 28) {
        throw new IllegalStateException("bootstrap address root must be 28 bytes");
      }
      BootstrapAttributes attributes = readBootstrapAttributes(inner);
      // The type is decodeWord8Canonical (Chain/Common/AddrSpendingData.hs:108-113): the shortest
      // head, so `18 00` for 0 is refused.
      int typeHead = inner.peekHeadByte();
      long addressType = inner.readUInt();
      if (typeHead >= 0x18 || (addressType != 0 && addressType != 2) || inner.hasRemaining()) {
        throw new IllegalStateException("invalid bootstrap address type or trailing bytes");
      }
      return new PaymentAddress.Bootstrap(
          root, attributes.cbor(), (int) addressType, attributes.networkId());
    } catch (RuntimeException malformed) {
      return malformed(
          address,
          malformed.getMessage() == null
              ? malformed.getClass().getSimpleName()
              : malformed.getMessage());
    }
  }

  /** The attribute map of a decoded Byron address: its verbatim bytes and network. */
  private record BootstrapAttributes(byte[] cbor, int networkId) {}

  /**
   * Read the Byron attribute map at the reader's cursor. Upstream decodes it at {@code
   * byronProtVer} with {@code decodeMapSkel} ({@code Binary/Decoding/Decoder.hs:726-756}): a
   * definite-length map (an indefinite one is malformed) whose keys are strictly increasing
   * (descending or repeated keys violate canonicity). The walk returns the map's verbatim bytes —
   * the map holds exactly {@code size} entries, so nothing after it is consumed.
   *
   * <p>Mainnet has no network-magic attribute; key 2 identifies every Byron testnet address.
   */
  private static BootstrapAttributes readBootstrapAttributes(CborReader inner) {
    long start = inner.position();
    long size = inner.readMapHeader();
    if (size < 0) {
      throw new IllegalStateException("bootstrap address attributes must be a definite map");
    }
    int networkId = 1;
    long previousKey = -1;
    for (long index = 0; index < size; index++) {
      long key = inner.readUInt();
      if (Long.compareUnsigned(key, 0xffL) > 0 || key <= previousKey) {
        throw new IllegalStateException("invalid bootstrap address attribute key");
      }
      previousKey = key;
      if (key == 1) {
        // LED11-1: key 1 is the HD derivation path, an HDAddressPayload (Cardano/Chain/Common/
        // AddrAttributes.hs:121-138,178-179) decoded with decodeFull' byronProtVer: one canonical
        // definite-length CBOR byte string read whole, of any length — decodeBytesCanonical
        // (cardano-ledger a8202cd7f3 AddrAttributes.hs:179, libs/cardano-ledger-binary
        // Decoding/Decoder.hs:1391-1392) checks the head is canonical and caps nothing.
        // An indefinite item, a non-bytestring, a non-canonical header or trailing bytes is one
        // upstream never decodes, so an address carrying one is malformed. This dedicated check
        // also rejects the indefinite-length form, so the definite-only read below only guards
        // the other keys.
        // decodeBytes below version 12 takes a definite outer string only (Decoder.hs:358-363 at
        // a8202cd7f3, :1261-1262 at the relays' tag), so the indefinite form is refused here.
        if (inner.peekHeadByte() == 0x5f) {
          throw new IllegalStateException("invalid bootstrap derivation-path attribute");
        }
        byte[] value = CborSegments.bytes(inner.readByteStringDefinite());
        if (value.length == 0 || (value[0] & 0xff) == 0x5f) {
          throw new IllegalStateException("invalid bootstrap derivation-path attribute");
        }
        CborReader path = new CborReader(MemorySegment.ofArray(value));
        if (path.peekMajorType() != 2) {
          throw new IllegalStateException("invalid bootstrap derivation-path attribute");
        }
        int ai = value[0] & 0x1f;
        long len = path.readByteString().byteSize();
        boolean canonicalHeader =
            (ai < 24 && len == ai)
                || (ai == 24 && len >= 24 && len <= 0xffL)
                || (ai == 25 && len > 0xffL && len <= 0xffffL)
                || (ai == 26 && len > 0xffffL && len <= 0xffff_ffffL)
                || (ai == 27 && Long.compareUnsigned(len, 0xffff_ffffL) > 0);
        if (!canonicalHeader || path.hasRemaining()) {
          throw new IllegalStateException("invalid bootstrap derivation-path attribute");
        }
        continue;
      }
      // Every other attribute value is a typed byte string read with decodeBytes: definite-only at
      // byronProtVer. An indefinite-length value is malformed.
      byte[] value = CborSegments.bytes(inner.readByteStringDefinite());
      if (key == 2) {
        // HC85 residual: upstream reads it with decodeFullDecoder … decodeWord32Canonical
        // (Chain/Common/AddrAttributes.hs, identical at a8202cd7f3 and conway-1.22.1.0): the
        // shortest head for the value, a Word32, nothing after it.
        if (!isCanonicalWord32(value)) {
          throw new IllegalStateException("invalid bootstrap network-magic attribute");
        }
        networkId = 0;
      }
    }
    return new BootstrapAttributes(inner.copyBytes(start, inner.position()), networkId);
  }

  /**
   * Whether {@code cbor} is exactly one unsigned integer that fits a Word32 in its shortest head,
   * cborg's {@code decodeWord32Canonical} run with {@code decodeFullDecoder}: a one-byte head below
   * 24, then widths 1, 2 and 4 with the value above what the narrower width holds. A wider head, a
   * non-minimal head, another major type or a byte after the integer is refused.
   */
  static boolean isCanonicalWord32(byte[] cbor) {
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
   * Q8: the size of the attributes of the Byron (bootstrap) address {@code address}, upstream's
   * {@code bootstrapAddressAttrsSize}, or {@code -1} when the bytes are not a Byron address that
   * decodes.
   *
   * <p>cardano-ledger {@code a8202cd7f3}, {@code
   * libs/cardano-ledger-core/src/Cardano/Ledger/Address.hs:334-340}:
   *
   * <pre>{@code
   * bootstrapAddressAttrsSize (BootstrapAddress addr) =
   *   maybe 0 payloadLen derivationPath + Byron.unknownAttributesLength attrs
   * }</pre>
   *
   * The Byron attributes are a map from a one-byte key to a byte string ({@code
   * eras/byron/ledger/impl/src/Cardano/Chain/Common/Attributes.hs:213-235}), and {@code
   * AddrAttributes.hs:121-143} knows two keys:
   *
   * <ul>
   *   <li>key 1, the HD derivation path: its value is the CBOR of a byte string, the {@code
   *       HDAddressPayload} ({@code :178-179}), and what counts is the length of that inner
   *       payload;
   *   <li>key 2, the network magic: a known attribute, so it does not count.
   * </ul>
   *
   * Every other key is an unknown attribute and counts the length of its value ({@code
   * unknownAttributesLength}, {@code Attributes.hs:140-142}). The relays' {@code
   * cardano-ledger-conway-1.22.1.0} has the same function at the same lines, and identical Byron
   * files.
   *
   * <p>Upstream does not decode an address whose key-1 value is not one byte string read whole, so
   * it never measures one. Here such a value counts its own length, which is larger than any
   * payload it could hold: an address measured over the bound this way is one upstream refuses too,
   * and nothing else about that value is judged here.
   */
  public static long bootstrapAttributesSize(byte[] address) {
    if (address == null
        || address.length == 0
        || (address[0] & 0xff) != 0x82
        || !(decodeBootstrapAddress(address) instanceof PaymentAddress.Bootstrap bootstrap)) {
      return -1;
    }
    CborReader reader = new CborReader(MemorySegment.ofArray(bootstrap.attributesCbor()));
    long entries = reader.readMapHeader();
    long size = 0;
    for (long index = 0; entries < 0 ? !reader.tryReadBreak() : index < entries; index++) {
      long key = reader.readUInt();
      byte[] value = CborSegments.bytes(reader.readByteString());
      if (key == 1) {
        size += derivationPathPayloadLength(value);
      } else if (key != 2) {
        size += value.length;
      }
    }
    return size;
  }

  /** The length of the byte string {@code value} is the CBOR of, or of {@code value} itself. */
  private static long derivationPathPayloadLength(byte[] value) {
    try {
      CborReader payload = new CborReader(MemorySegment.ofArray(value));
      if (payload.peekMajorType() == 2) {
        long length = payload.readByteString().byteSize();
        if (!payload.hasRemaining()) {
          return length;
        }
      }
    } catch (RuntimeException notAByteString) {
      // counted whole, below
    }
    return value.length;
  }

  private static PaymentAddress.Malformed malformed(byte[] raw, String reason) {
    return new PaymentAddress.Malformed(raw == null ? new byte[0] : raw, reason);
  }

  /**
   * The network of an output address (0 = testnet, 1 = mainnet), upstream's {@code getNetwork}
   * (cardano-ledger {@code a8202cd7f3}, {@code
   * libs/cardano-ledger-core/src/Cardano/Ledger/Address.hs:173-178}; the same lines at the relays'
   * {@code cardano-ledger-conway-1.22.1.0}):
   *
   * <ul>
   *   <li>a Shelley address: the low nibble of its header;
   *   <li>a Byron (bootstrap) address, header {@code 0x82}: read from its attributes, {@code
   *       Testnet} when the network-magic attribute (key 2) is present and {@code Mainnet}
   *       otherwise ({@code aaNetworkMagic}: {@code NetworkTestnet _} or {@code
   *       NetworkMainOrStage}).
   * </ul>
   *
   * {@code -1} for bytes that are neither: an empty address, a Byron address that does not decode,
   * any other header with bit 7 set. Those have no network to compare; the address-shape rule
   * ({@link #outputAddressViolation}) is what refuses them.
   */
  public static int networkId(byte[] address) {
    if (address.length < 1) {
      return -1;
    }
    if ((address[0] & 0xff) == 0x82) {
      return decodeBootstrapAddress(address) instanceof PaymentAddress.Bootstrap bootstrap
          ? bootstrap.networkId()
          : -1;
    }
    if ((address[0] & BYRON_HEADER_BIT) != 0) {
      return -1;
    }
    return address[0] & NETWORK_NIBBLE;
  }

  /**
   * The payment credential of a CIP-19 address, or {@code null} for a Byron/bootstrap address
   * (which has no Shelley credential) or any address too short to carry a 29-byte payment prefix.
   */
  public static Credential paymentCredentialOf(byte[] address) {
    if (address.length < 29 || (address[0] & BYRON_HEADER_BIT) != 0) {
      return null; // Byron/bootstrap or malformed: no payment key/script hash
    }
    boolean isScript = (address[0] & PAYMENT_SCRIPT_BIT) != 0;
    byte[] hash = new byte[28];
    System.arraycopy(address, 1, hash, 0, 28);
    return new Credential(isScript, hash);
  }

  /**
   * As {@link #paymentCredentialOf(byte[])} but reading the address directly from a segment (the
   * MemPack {@code CompactAddr} hot path), copying only the 28-byte hash rather than the whole
   * address.
   */
  public static Credential paymentCredentialOf(MemorySegment seg, long offset, long length) {
    if (length < 29) {
      return null;
    }
    int header = seg.get(ValueLayout.JAVA_BYTE, offset) & 0xFF;
    if ((header & BYRON_HEADER_BIT) != 0) {
      return null; // Byron/bootstrap
    }
    boolean isScript = (header & PAYMENT_SCRIPT_BIT) != 0;
    byte[] hash = new byte[28];
    MemorySegment.copy(seg, ValueLayout.JAVA_BYTE, offset + 1, hash, 0, 28);
    return new Credential(isScript, hash);
  }

  /**
   * The stake credential of a CIP-19 <b>base</b> address (bytes [29, 57), a key hash unless header
   * bit 5 marks it a script), or {@code null} for any other address shape
   * (enterprise/pointer/reward/Byron have no inline stake credential). Verified against
   * cardano-ledger {@code Cardano.Ledger.Address}: {@code notBaseAddr = 6}, {@code
   * stakeCredIsScript = 5}.
   */
  public static Credential stakeCredentialOf(byte[] address) {
    if (address.length < BASE_ADDRESS_LEN
        || (address[0] & (BYRON_HEADER_BIT | NOT_BASE_BIT)) != 0) {
      return null; // not a base address: no inline stake credential
    }
    boolean isScript = (address[0] & STAKE_SCRIPT_BIT) != 0;
    byte[] hash = new byte[28];
    System.arraycopy(address, 29, hash, 0, 28);
    return new Credential(isScript, hash);
  }

  /**
   * The certificate pointer a pointer address names as its stake reference: slot, transaction index
   * and certificate index, as the Haskell ledger holds them ({@code Ptr SlotNo32 TxIx CertIx}).
   */
  public record StakePointer(long slot, int txIx, int certIx) {
    /** What a pointer with a field outside its width is read as ({@code mkPtrNormalized}). */
    public static final StakePointer ZERO = new StakePointer(0, 0, 0);
  }

  /**
   * The stake pointer of a CIP-19 <b>pointer</b> address (header bit 6 set, bit 5 clear: types 4
   * and 5), or {@code null} for any other address shape and for a pointer that does not read. A
   * Plutus script sees it as {@code StakingPtr slot txIx certIx} ({@code transStakeReference},
   * cardano-ledger {@code a8202cd7f3}, {@code libs/cardano-ledger-core/src/Cardano/Ledger/Plutus/
   * TxInfo.hs:133-137}).
   *
   * <p>This is the read of an address the ledger already holds, {@code decompactAddr} ({@code
   * libs/cardano-ledger-core/src/Cardano/Ledger/Address.hs:431-433}), not the refusing read of a
   * new output ({@link #outputAddressViolation}): bytes after the pointer are ignored, and the
   * three fields are {@code decodePtrLenient} ({@code Address.hs:780-788}), each a run of seven-bit
   * groups of any length accumulated in 64 bits (earlier bits fall off the top, as {@code shiftL}
   * on a {@code Word64} does, {@code Address.hs:808-826, 876-882}). {@code mkPtrNormalized} then
   * keeps the pointer only when the slot fits 32 bits and both indices fit 16 bits, and otherwise
   * answers the zero pointer ({@code libs/cardano-ledger-core/src/Cardano/Ledger/
   * Credential.hs:279-285}). A new Conway output must already fit ({@code decodePtr}), so both
   * reads agree on it.
   */
  public static StakePointer stakePointerOf(byte[] address) {
    if (address == null
        || address.length < 1
        || (address[0] & (BYRON_HEADER_BIT | NOT_BASE_BIT | STAKE_SCRIPT_BIT)) != NOT_BASE_BIT) {
      return null; // Byron, base or enterprise: the stake reference is not a pointer
    }
    long[] fields = new long[3];
    int offset = 1 + 28; // header + payment credential hash
    for (int field = 0; field < fields.length; field++) {
      long word = 0;
      int group;
      do {
        if (offset >= address.length) {
          return null; // "Not enough bytes for decoding": never a held address
        }
        group = address[offset++] & 0xff;
        word = (word << 7) | (group & 0x7f);
      } while ((group & 0x80) != 0);
      fields[field] = word;
    }
    if (Long.compareUnsigned(fields[0], 0xffff_ffffL) > 0
        || Long.compareUnsigned(fields[1], 0xffffL) > 0
        || Long.compareUnsigned(fields[2], 0xffffL) > 0) {
      return StakePointer.ZERO;
    }
    return new StakePointer(fields[0], (int) fields[1], (int) fields[2]);
  }

  /**
   * The staking credential of a CIP-19 <b>reward (stake) account</b> — the 29-byte {@code header ‖
   * 28-byte hash} a withdrawal names (tx_body key 5). The header type nibble is {@code 14} (key) or
   * {@code 15} (script); any other shape (base/enterprise/pointer/Byron) returns {@code null}.
   * Distinct from {@link #stakeCredentialOf}: a reward account's type nibble has bit 7 set, so the
   * Byron shortcut there must not be applied — the type is checked explicitly. Used to debit the
   * named credential's reward balance when a tx withdraws it (the reward half of σ, #160).
   */
  public static Credential rewardAccountCredential(byte[] rewardAccount) {
    if (rewardAccount == null || rewardAccount.length != 29) {
      return null;
    }
    int type = (rewardAccount[0] & 0xFF) >>> 4; // header high nibble (CIP-19 address type)
    if (type != 14 && type != 15) {
      return null; // not a reward/stake account
    }
    byte[] hash = new byte[28];
    System.arraycopy(rewardAccount, 1, hash, 0, 28);
    return new Credential(type == 15, hash); // type 15 ⇒ script, type 14 ⇒ key
  }

  /**
   * Whether {@code account} is an account (reward) address as upstream's decoder reads one: exactly
   * 29 bytes, a header for which {@code headerIsAccountAddress} holds ({@code header .&. 0b11101110
   * == 0b11100000}, so {@code e0}, {@code e1}, {@code f0} or {@code f1}: bit 4 is the kind of the
   * credential, bit 0 the network) and the 28-byte credential hash.
   *
   * <p>cardano-ledger {@code a8202cd7f3}, {@code
   * libs/cardano-ledger-core/src/Cardano/Ledger/Address.hs:930-932} and {@code
   * decodeAccountAddressT} at {@code :938-955}, which ends with {@code ensureBufIsConsumed}. The
   * relays' {@code cardano-ledger-conway-1.22.1.0} has the same at {@code :923-925} and {@code
   * :931-948}. The decoder has no version gate.
   *
   * <p>Narrower than {@link #rewardAccountCredential}, which takes any network nibble.
   */
  public static boolean isAccountAddress(byte[] account) {
    return account != null && account.length == 29 && (account[0] & 0b1110_1110) == 0b1110_0000;
  }

  /** As {@link #stakeCredentialOf(byte[])} but reading directly from a segment. */
  public static Credential stakeCredentialOf(MemorySegment seg, long offset, long length) {
    if (length < BASE_ADDRESS_LEN) {
      return null;
    }
    int header = seg.get(ValueLayout.JAVA_BYTE, offset) & 0xFF;
    if ((header & (BYRON_HEADER_BIT | NOT_BASE_BIT)) != 0) {
      return null;
    }
    boolean isScript = (header & STAKE_SCRIPT_BIT) != 0;
    byte[] hash = new byte[28];
    MemorySegment.copy(seg, ValueLayout.JAVA_BYTE, offset + 29, hash, 0, 28);
    return new Credential(isScript, hash);
  }

  /**
   * The payment credential packed in a MemPack {@code Addr28Extra} (a 32-byte segment of four
   * little-endian {@code Word64}). The hash is rendered big-endian from {@code w0,w1,w2} and the
   * high 32 bits of {@code w3}; {@code w3} bit 0 set selects a key hash, clear selects a script
   * hash.
   */
  public static Credential fromAddr28Extra(MemorySegment seg, long offset) {
    long w0 = seg.get(LONG_NATIVE, offset);
    long w1 = seg.get(LONG_NATIVE, offset + 8);
    long w2 = seg.get(LONG_NATIVE, offset + 16);
    long w3 = seg.get(LONG_NATIVE, offset + 24);
    byte[] hash = new byte[28];
    putLongBE(hash, 0, w0);
    putLongBE(hash, 8, w1);
    putLongBE(hash, 16, w2);
    putIntBE(hash, 24, (int) (w3 >>> 32)); // top 32 bits of w3 = last 4 hash bytes
    boolean isScript = (w3 & 0x1L) == 0; // bit 0 set => key hash, clear => script hash
    return new Credential(isScript, hash);
  }

  /**
   * The network id packed in a MemPack {@code Addr28Extra}: bit 1 of {@code w3}, set for Mainnet
   * (id 1) and clear for Testnet (id 0). cardano-ledger {@code 9df9f98c}, {@code
   * eras/alonzo/impl/src/Cardano/Ledger/Alonzo/TxOut.hs:132} {@code decodeAddress28} ({@code
   * network = if d `testBit` 1 then Mainnet else Testnet}) and {@code :265-268} {@code
   * encodeAddress28}.
   */
  public static int networkIdOfAddr28Extra(MemorySegment seg, long offset) {
    return (int) ((seg.get(LONG_NATIVE, offset + 24) >>> 1) & 1L);
  }

  /** Test-friendly overload over a heap byte[32]. */
  public static Credential fromAddr28Extra(byte[] addr28) {
    if (addr28.length != 32) {
      throw new IllegalArgumentException("Addr28Extra must be 32 bytes, was " + addr28.length);
    }
    return fromAddr28Extra(MemorySegment.ofArray(addr28), 0);
  }

  // MemPack Word64 is the writer's host order. cardano-node writes little-endian.
  // On a little-endian JVM this is the same order nativeOrder() returns.
  private static final ValueLayout.OfLong LONG_NATIVE =
      ValueLayout.JAVA_LONG_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN);

  private static void putLongBE(byte[] out, int off, long v) {
    for (int i = 0; i < 8; i++) {
      out[off + i] = (byte) (v >>> (56 - 8 * i));
    }
  }

  private static void putIntBE(byte[] out, int off, int v) {
    for (int i = 0; i < 4; i++) {
      out[off + i] = (byte) (v >>> (24 - 8 * i));
    }
  }
}
