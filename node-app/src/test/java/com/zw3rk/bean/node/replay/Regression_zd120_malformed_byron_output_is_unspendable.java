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
package com.zw3rk.bean.node.replay;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import com.zw3rk.bean.cbor.CborWriter;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.zip.CRC32;
import org.junit.jupiter.api.Test;

/**
 * ZD120 consequence: a Byron-shaped output address whose attributes are not a Word8-to-bytes map
 * is refused by {@code ByronAddress}. {@link OutputCredential} must not map it to {@code NONE},
 * which {@link FoldWitnessRule} treats as "no witness needed": the output would be spendable by
 * anyone. It maps to {@code UNSPENDABLE}, for which every spend lacks a witness.
 */
final class Regression_zd120_malformed_byron_output_is_unspendable {

  private static final HexFormat HEX = HexFormat.of();

  private static byte[] byronAddress(String attributesHex) {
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

  /** (-) Attributes that are not a map: unspendable, not NONE, and a spend is missing a witness. */
  @Test
  void aMalformedByronAddressIsUnspendableNotNone() {
    for (String attributes : new String[] {"01", "f6", "80", "a119010041aa"}) {
      byte[] credential = OutputCredential.ofAddress(byronAddress(attributes));
      assertEquals(OutputCredential.UNSPENDABLE, credential[0], attributes);
      assertNotEquals(OutputCredential.NONE, credential[0], attributes);
      assertNotNull(FoldWitnessRule.firstMissing(null, null, credential), attributes);
    }
  }

  /** (+) A well-formed Byron address is a bootstrap credential with its root. */
  @Test
  void aWellFormedByronAddressKeepsItsBootstrapRoot() {
    byte[] credential = OutputCredential.ofAddress(byronAddress("a0"));
    assertEquals(OutputCredential.BOOTSTRAP, credential[0]);
    byte[] root = new byte[28];
    Arrays.fill(root, (byte) 0x42);
    assertArrayEquals(root, Arrays.copyOfRange(credential, 1, 29));
  }

  /** (+) An address that is neither form (a reward account) still maps to NONE. */
  @Test
  void anAddressOfNeitherFormStillNeedsNoWitness() {
    byte[] credential = OutputCredential.ofAddress(new byte[] {(byte) 0xe1, 1, 2});
    assertEquals(OutputCredential.NONE, credential[0]);
  }
}
