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
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.byron.ByronAddress;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.zip.CRC32;
import org.junit.jupiter.api.Test;

/**
 * ZD120: the attributes of a Byron address are {@code Map Word8 ByteString}, read whole by {@code
 * decCBORAttributes} (cardano-ledger {@code 9df9f98c}, {@code
 * Byron/Chain/Common/Attributes.hs:213-222}). {@code ByronAddress.decode} and {@code
 * decodeRootInto} read the attributes element as one opaque item of any shape, so a CRC-valid
 * address upstream refuses was accepted into the replayed UTxO. The CRC is no defence: the forger
 * computes it over the payload he wrote.
 */
final class Regression_zd120_byron_address_attributes_are_a_map {

  private static final HexFormat HEX = HexFormat.of();

  /** A CRC-valid address whose payload is {@code [root, <attributes>, 0]}. */
  private static byte[] address(String attributesHex) {
    byte[] root = new byte[28];
    Arrays.fill(root, (byte) 0x42);
    byte[] payload =
        new CborWriter()
            .writeArrayHeader(3)
            .writeBytes(root)
            .writeEncoded(HEX.parseHex(attributesHex))
            .writeUInt(0)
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
    assertThrows(
        IllegalArgumentException.class, () -> ByronAddress.decode(address), attributesHex);
    assertThrows(
        IllegalArgumentException.class,
        () -> ByronAddress.decodeRootInto(address, new byte[28], 0),
        attributesHex + " (decodeRootInto)");
  }

  /** (−) An attributes item that is not a map. */
  @Test
  void anAttributesItemThatIsNotAMapIsRefused() {
    assertRefused("80"); // an empty array
    assertRefused("01"); // an integer
    assertRefused("f6"); // null
    assertRefused("4100"); // a byte string
  }

  /** (−) A map whose key is not a Word8 or whose value is not a byte string. */
  @Test
  void aMapOfTheWrongKeyOrValueTypeIsRefused() {
    assertRefused("a1190100" + "41aa"); // key 256
    assertRefused("a10101"); // value 1
    assertRefused("a1616b41aa"); // text key
  }

  /** (+) The empty map, and the maps real addresses carry. */
  @Test
  void theEmptyMapAndOrdinaryAttributesDecode() {
    for (String attributes : new String[] {"a0", "a10341aa", "a2034101044100", "a2014140024105"}) {
      byte[] address = address(attributes);
      assertDoesNotThrow(() -> ByronAddress.decode(address), attributes);
      byte[] root = new byte[28];
      assertDoesNotThrow(() -> ByronAddress.decodeRootInto(address, root, 0), attributes);
      byte[] expected = new byte[28];
      Arrays.fill(expected, (byte) 0x42);
      assertArrayEquals(expected, root, attributes);
    }
  }
}
