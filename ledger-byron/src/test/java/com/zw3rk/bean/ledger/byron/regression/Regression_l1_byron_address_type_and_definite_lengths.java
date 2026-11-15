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
package com.zw3rk.bean.ledger.byron.regression;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.cbor.CborException;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.byron.ByronAddress;
import com.zw3rk.bean.ledger.byron.ByronTx;
import java.io.ByteArrayOutputStream;
import java.util.Arrays;
import java.util.zip.CRC32;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * L1 (integration review): the Byron address decode accepted three forms that upstream's decode
 * refuses at both pins (cardano-ledger {@code a8202cd7f3} and {@code 226b002d5}, the files are
 * identical):
 *
 * <ul>
 *   <li>an address type other than 0 or 2: {@code DecCBOR AddrType} is {@code
 *       decodeWord8Canonical} followed by {@code 0 -> ATVerKey; 2 -> ATRedeem; tag -> cborError
 *       (DecoderErrorUnknownTag "AddrType")} ({@code Cardano/Chain/Common/AddrSpendingData.hs:
 *       108-113});
 *   <li>an indefinite-length tag-24 payload: {@code decodeCrcProtected} reads it with {@code
 *       decodeUnknownCborDataItem = decodeNestedCborBytes = decodeNestedCborTag >> decodeBytes}
 *       ({@code Cardano/Chain/Common/CBOR.hs:97-98, 125-140}; {@code
 *       libs/cardano-ledger-binary/.../Decoding.hs:239}), and {@code decodeBytes} is definite-only
 *       below decoder version 12 ({@code Decoding/Decoder.hs:353-363}; plain cborg {@code
 *       decodeBytes} at {@code 226b002d5}); Byron decodes at {@code byronProtVer};
 *   <li>an indefinite-length root: an {@code AbstractHash} read as a {@code ShortByteString} by
 *       {@code decodeByteArray}, definite-only on the same terms ({@code
 *       Cardano/Crypto/Hashing.hs:155-165}, {@code Decoder.hs:1379-1384}).
 * </ul>
 *
 * With {@value ByronTx#ADDRESS_ENFORCE_PROPERTY} on by default, each now fails the block decode.
 */
final class Regression_l1_byron_address_type_and_definite_lengths {

  private static final byte[] ROOT = filled(28, 0x5A);
  private static final byte[] NO_ATTRIBUTES = new CborWriter().writeMapHeader(0).toByteArray();

  @AfterEach
  void clearSwitch() {
    System.clearProperty(ByronTx.ADDRESS_ENFORCE_PROPERTY);
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static long crc32(byte[] data) {
    CRC32 crc = new CRC32();
    crc.update(data);
    return crc.getValue();
  }

  /** {@code [root, {}, type]} with a definite root. */
  private static byte[] payload(int type) {
    return new CborWriter()
        .writeArrayHeader(3)
        .writeBytes(ROOT)
        .writeEncoded(NO_ATTRIBUTES)
        .writeUInt(type)
        .toByteArray();
  }

  /** {@code [root, {}, 0]} whose root is an indefinite byte string of two chunks. */
  private static byte[] payloadWithIndefiniteRoot() {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    out.write(0x83);
    out.write(0x5F); // indefinite-length byte string
    out.writeBytes(new CborWriter().writeBytes(Arrays.copyOfRange(ROOT, 0, 14)).toByteArray());
    out.writeBytes(new CborWriter().writeBytes(Arrays.copyOfRange(ROOT, 14, 28)).toByteArray());
    out.write(0xFF);
    out.writeBytes(NO_ATTRIBUTES);
    out.write(0x00);
    return out.toByteArray();
  }

  /** {@code [24(bstr payload), crc32(payload)]} with a definite payload byte string. */
  private static byte[] address(byte[] payload) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeCborInCbor(payload)
        .writeUInt(crc32(payload))
        .toByteArray();
  }

  /** As {@link #address}, the payload an indefinite byte string of two chunks (same CRC). */
  private static byte[] addressWithIndefinitePayload(byte[] payload) {
    int half = payload.length / 2;
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    out.write(0x82);
    out.writeBytes(new CborWriter().writeTag(24).toByteArray());
    out.write(0x5F);
    out.writeBytes(new CborWriter().writeBytes(Arrays.copyOfRange(payload, 0, half)).toByteArray());
    out.writeBytes(
        new CborWriter()
            .writeBytes(Arrays.copyOfRange(payload, half, payload.length))
            .toByteArray());
    out.write(0xFF);
    out.writeBytes(new CborWriter().writeUInt(crc32(payload)).toByteArray());
    return out.toByteArray();
  }

  /** A main block of one transaction paying {@code address} 7 lovelace. */
  private static byte[] blockPaying(byte[] address) {
    byte[] outRef =
        new CborWriter().writeArrayHeader(2).writeBytes(new byte[32]).writeUInt(0).toByteArray();
    byte[] tx =
        new CborWriter()
            .writeArrayHeader(3)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeUInt(0)
            .writeCborInCbor(outRef)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeEncoded(address)
            .writeUInt(7)
            .writeMapHeader(0)
            .toByteArray();
    byte[] txPayload =
        new CborWriter()
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeEncoded(tx)
            .writeArrayHeader(0)
            .toByteArray();
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(1)
        .writeArrayHeader(3)
        .writeUInt(0)
        .writeArrayHeader(4)
        .writeEncoded(txPayload)
        .writeUInt(0)
        .writeUInt(0)
        .writeUInt(0)
        .writeArrayHeader(1) // extra: [{}]
        .writeMapHeader(0)
        .toByteArray();
  }

  private static void assertRefusedEverywhere(byte[] address) {
    assertThrows(IllegalArgumentException.class, () -> ByronAddress.decode(address));
    assertThrows(
        IllegalArgumentException.class,
        () -> ByronAddress.decodeRootInto(address, new byte[28], 0));
    assertThrows(CborException.class, () -> ByronTx.decodeBlockTxs(blockPaying(address)));
  }

  // ── (−) refused ────────────────────────────────────────────────────────────────────────────

  @Test
  void anAddressTypeOtherThanZeroOrTwoIsRefused() {
    for (int type : new int[] {1, 3, 23, 24, 255}) {
      assertRefusedEverywhere(address(payload(type)));
    }
  }

  @Test
  void anIndefiniteLengthPayloadIsRefused() {
    byte[] address = addressWithIndefinitePayload(payload(0));
    assertRefusedEverywhere(address);
  }

  @Test
  void anIndefiniteLengthRootIsRefused() {
    assertRefusedEverywhere(address(payloadWithIndefiniteRoot()));
  }

  @Test
  void theEscapeHatchStillCountsAndAcceptsThem() {
    System.setProperty(ByronTx.ADDRESS_ENFORCE_PROPERTY, "false");
    long before = ByronTx.malformedAddressCount();
    for (byte[] address :
        new byte[][] {
          address(payload(1)),
          addressWithIndefinitePayload(payload(0)),
          address(payloadWithIndefiniteRoot())
        }) {
      assertEquals(1, ByronTx.decodeBlockTxs(blockPaying(address)).size());
    }
    assertEquals(before + 3, ByronTx.malformedAddressCount());
  }

  // ── (+) accepted ───────────────────────────────────────────────────────────────────────────

  @Test
  void definiteAddressesOfTypeZeroAndTwoAreAccepted() {
    for (int type : new int[] {0, 2}) {
      byte[] address = address(payload(type));
      assertArrayEquals(address, ByronAddress.encode(ROOT, NO_ATTRIBUTES, type));
      ByronAddress decoded = ByronAddress.decode(address);
      assertEquals(type, decoded.addrType());
      byte[] root = new byte[28];
      ByronAddress.decodeRootInto(address, root, 0);
      assertArrayEquals(ROOT, root);
      long before = ByronTx.malformedAddressCount();
      assertDoesNotThrow(() -> ByronTx.decodeBlockTxs(blockPaying(address)));
      assertEquals(before, ByronTx.malformedAddressCount());
    }
  }
}
