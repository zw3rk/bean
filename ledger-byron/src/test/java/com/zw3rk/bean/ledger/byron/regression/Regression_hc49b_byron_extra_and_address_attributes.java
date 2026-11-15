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

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborException;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.byron.ByronAddress;
import com.zw3rk.bean.ledger.byron.ByronTx;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.zip.CRC32;
import org.junit.jupiter.api.Test;

/**
 * HC49 residuals, each refused by cardano-ledger {@code a8202cd7f3} and by {@code
 * cardano-ledger-conway-1.22.1.0} alike:
 *
 * <ul>
 *   <li>a Byron block's {@code extra} is {@code enforceSize "ExtraBodyData" 1 >>
 *       dropEmptyAttributes}: a one-element array holding a definite empty map ({@code
 *       Byron/Chain/Block/Block.hs:326-335}, {@code Chain/Common/Attributes.hs:241-244});
 *   <li>an address's attributes are a {@code decodeMapSkel} map (definite, strictly increasing
 *       Word8 keys, definite byte-string values), key 2 a canonical Word32 ({@code
 *       decodeWord32Canonical}) and key 1 one canonical byte string ({@code AddrAttributes.hs},
 *       {@code Decoder.hs:726-756, :800-813}).
 * </ul>
 */
final class Regression_hc49b_byron_extra_and_address_attributes {

  private static final HexFormat HEX = HexFormat.of();

  private static byte[] blockWithExtra(String extraHex) {
    CborWriter w = new CborWriter().writeArrayHeader(2).writeUInt(1);
    w.writeArrayHeader(3);
    w.writeArrayHeader(0); // header: a stand-in item
    w.writeArrayHeader(4).writeArrayHeader(0).writeArrayHeader(0).writeArrayHeader(0);
    w.writeArrayHeader(0);
    w.writeEncoded(HEX.parseHex(extraHex));
    return w.toByteArray();
  }

  /** (-) The extra is exactly {@code [{}]}. */
  @Test
  void anExtraThatIsNotAnEmptyAttributesRecordIsRefused() {
    for (String extra :
        new String[] {
          "80", // []
          "a0", // {}
          "01", // 0
          "9fa0ff", // [_ {}]
          "81a10140", // [{1: h''}]
          "81bfff", // [{_ }]
          "82a0a0", // two elements
        }) {
      assertThrows(
          CborException.class, () -> ByronTx.decodeBlockTxs(blockWithExtra(extra)), extra);
    }
  }

  /** (+) {@code [{}]}, also with a non-minimal map length, decodes. */
  @Test
  void theEmptyExtraDecodes() {
    assertTrue(ByronTx.decodeBlockTxs(blockWithExtra("81a0")).isEmpty());
    assertTrue(ByronTx.decodeBlockTxs(blockWithExtra("81b800")).isEmpty());
  }

  private static byte[] address(String attributesHex) {
    return address(attributesHex, "00");
  }

  private static byte[] address(String attributesHex, String typeHex) {
    byte[] root = new byte[28];
    Arrays.fill(root, (byte) 0x42);
    byte[] payload =
        new CborWriter()
            .writeArrayHeader(3)
            .writeBytes(root)
            .writeEncoded(HEX.parseHex(attributesHex))
            .writeEncoded(HEX.parseHex(typeHex))
            .toByteArray();
    CRC32 crc = new CRC32();
    crc.update(payload);
    return new CborWriter()
        .writeArrayHeader(2)
        .writeCborInCbor(payload)
        .writeUInt(crc.getValue())
        .toByteArray();
  }

  private static void assertRefused(String attributesHex) {
    byte[] address = address(attributesHex);
    assertThrows(IllegalArgumentException.class, () -> ByronAddress.decode(address), attributesHex);
    assertThrows(
        IllegalArgumentException.class,
        () -> ByronAddress.decodeRootInto(address, new byte[28], 0),
        attributesHex + " (decodeRootInto)");
  }

  private static void assertAccepted(String attributesHex) {
    byte[] address = address(attributesHex);
    assertDoesNotThrow(() -> ByronAddress.decode(address), attributesHex);
    assertDoesNotThrow(
        () -> ByronAddress.decodeRootInto(address, new byte[28], 0), attributesHex);
  }

  /** (-) A map {@code decodeMapSkel} refuses: indefinite, unsorted, repeated, indefinite value. */
  @Test
  void anAttributesMapDecodeMapSkelRefusesIsRefused() {
    assertRefused("bf014100ff"); // an indefinite map
    assertRefused("a2044100034100"); // keys 4, 3: descending
    assertRefused("a2034100034100"); // key 3 twice
    assertRefused("a1035f4100ff"); // an indefinite byte-string value
  }

  /** (-) The network magic (key 2) is a canonical Word32 read whole. */
  @Test
  void aNonCanonicalNetworkMagicIsRefused() {
    assertRefused("a102451a00000005"); // 5 in a 4-byte head
    assertRefused("a102421805"); // 5 in a 1-byte head
    assertRefused("a102491b0000000000000005"); // 5 in an 8-byte head
    assertRefused("a102420500"); // a byte after the integer
    assertRefused("a102491b0000000100000000"); // 2^32
    assertRefused("a1024120"); // -1
  }

  /** (+) Canonical magics and an ordered map with unknown keys decode. */
  @Test
  void aCanonicalNetworkMagicAndKnownShapesDecode() {
    assertAccepted("a0");
    assertAccepted("a1024105");
    assertAccepted("a102421818");
    assertAccepted("a102451a2d964a09");
    assertAccepted("a2014140024105"); // key 1 an empty byte string, key 2 the magic
    assertAccepted("a203410018ff4100"); // unknown keys 3 and 255 are kept unparsed
  }

  /** (-) F5: key 1 is one canonical byte string read whole (decodeBytesCanonical). */
  @Test
  void aNonCanonicalDerivationPathIsRefused() {
    assertRefused("a101410a"); // the inner item is a uint, no byte string
    assertRefused("a101425800"); // an empty byte string in a one-byte-length head
    assertRefused("a101425fff"); // an indefinite inner string
    assertRefused("a101424000"); // a byte after the inner string
  }

  /** (-) F2: the address type is a canonical Word8 (decodeWord8Canonical): {@code 18 00} is not 0. */
  @Test
  void aNonCanonicalAddressTypeIsRefused() {
    for (String type : new String[] {"1800", "190000", "1801"}) {
      byte[] address = address("a0", type);
      assertThrows(IllegalArgumentException.class, () -> ByronAddress.decode(address), type);
      assertThrows(
          IllegalArgumentException.class,
          () -> ByronAddress.decodeRootInto(address, new byte[28], 0),
          type + " (decodeRootInto)");
    }
  }

  /**
   * (+) Canonical derivation paths and the address types 0 and 2 decode. L1 (integration review):
   * a canonical Word8 type other than 0 or 2 is refused too, as {@code DecCBOR AddrType} refuses
   * it ({@code AddrSpendingData.hs:108-113}); see {@code Regression_l1_byron_address_type_and_
   * definite_lengths}.
   */
  @Test
  void canonicalDerivationPathsAndAddressTypesDecode() {
    assertAccepted("a1014140"); // empty path
    assertAccepted("a10142410a"); // a one-byte path
    for (String type : new String[] {"00", "02"}) {
      byte[] address = address("a0", type);
      assertDoesNotThrow(() -> ByronAddress.decode(address), type);
    }
    for (String type : new String[] {"1818", "18ff"}) {
      byte[] address = address("a0", type);
      assertThrows(IllegalArgumentException.class, () -> ByronAddress.decode(address), type);
    }
  }
}
