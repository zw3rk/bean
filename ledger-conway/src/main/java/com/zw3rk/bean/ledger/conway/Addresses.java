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
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.ByteOrder;
import java.util.HashSet;
import java.util.Set;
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

    /** A valid Shelley output address and its payment credential. */
    record Shelley(Credential credential) implements PaymentAddress {}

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
    return new PaymentAddress.Shelley(paymentCredentialOf(address));
  }

  private static PaymentAddress decodeBootstrapAddress(byte[] address) {
    try {
      CborReader outer = new CborReader(MemorySegment.ofArray(address));
      if (outer.readArrayHeader() != 2) {
        throw new IllegalStateException("bootstrap address must contain two fields");
      }
      byte[] payload = outer.readCborInCbor().toArray(ValueLayout.JAVA_BYTE);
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
      byte[] root = CborSegments.bytes(inner.readByteString());
      if (root.length != 28) {
        throw new IllegalStateException("bootstrap address root must be 28 bytes");
      }
      byte[] attributes = inner.readRawItem().toArray(ValueLayout.JAVA_BYTE);
      int networkId = bootstrapNetworkId(attributes);
      long addressType = inner.readUInt();
      if ((addressType != 0 && addressType != 2) || inner.hasRemaining()) {
        throw new IllegalStateException("invalid bootstrap address type or trailing bytes");
      }
      return new PaymentAddress.Bootstrap(root, attributes, (int) addressType, networkId);
    } catch (RuntimeException malformed) {
      return malformed(
          address,
          malformed.getMessage() == null
              ? malformed.getClass().getSimpleName()
              : malformed.getMessage());
    }
  }

  /** Mainnet has no network-magic attribute; key 2 identifies every Byron testnet address. */
  private static int bootstrapNetworkId(byte[] attributes) {
    CborReader reader = new CborReader(MemorySegment.ofArray(attributes));
    long size = reader.readMapHeader();
    int networkId = 1;
    Set<Long> seen = new HashSet<>();
    for (long index = 0; size < 0 ? !reader.tryReadBreak() : index < size; index++) {
      long key = reader.readUInt();
      if (Long.compareUnsigned(key, 0xffL) > 0 || !seen.add(key)) {
        throw new IllegalStateException("invalid bootstrap address attribute key");
      }
      byte[] value = CborSegments.bytes(reader.readByteString());
      if (key == 2) {
        CborReader magic = new CborReader(MemorySegment.ofArray(value));
        long protocolMagic = magic.readUInt();
        if (Long.compareUnsigned(protocolMagic, 0xffff_ffffL) > 0 || magic.hasRemaining()) {
          throw new IllegalStateException("invalid bootstrap network-magic attribute");
        }
        networkId = 0;
      }
    }
    if (reader.hasRemaining()) {
      throw new IllegalStateException("trailing bytes after bootstrap address attributes");
    }
    return networkId;
  }

  private static PaymentAddress.Malformed malformed(byte[] raw, String reason) {
    return new PaymentAddress.Malformed(raw == null ? new byte[0] : raw, reason);
  }

  /**
   * The network id in a CIP-19 address header's low nibble (0 = testnet, 1 = mainnet), or {@code
   * -1} for a Byron/bootstrap or malformed address (whose network is encoded differently and is not
   * checked here).
   */
  public static int networkId(byte[] address) {
    if (address.length < 1 || (address[0] & BYRON_HEADER_BIT) != 0) {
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
   * host-endian {@code Word64}). The hash is rendered big-endian from {@code w0,w1,w2} and the high
   * 32 bits of {@code w3}; {@code w3} bit 0 set selects a key hash, clear selects a script hash.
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

  /** Test-friendly overload over a heap byte[32]. */
  public static Credential fromAddr28Extra(byte[] addr28) {
    if (addr28.length != 32) {
      throw new IllegalArgumentException("Addr28Extra must be 32 bytes, was " + addr28.length);
    }
    return fromAddr28Extra(MemorySegment.ofArray(addr28), 0);
  }

  private static final ValueLayout.OfLong LONG_NATIVE =
      ValueLayout.JAVA_LONG_UNALIGNED.withOrder(ByteOrder.nativeOrder());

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
