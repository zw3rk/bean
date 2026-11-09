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
package com.zw3rk.bean.consensus;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.crypto.OperationalCert;
import java.lang.foreign.MemorySegment;
import java.util.Arrays;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** The settable header protocol-minor fingerprint ({@link BlockForge#protocolMinor()}). */
class BlockForgeProtocolMinorTest {

  @AfterEach
  void clearProperty() {
    System.clearProperty(BlockForge.PROTOCOL_MINOR_PROPERTY);
  }

  @Test
  void unsetDefaultsTo67() {
    System.clearProperty(BlockForge.PROTOCOL_MINOR_PROPERTY);
    assertEquals(67, BlockForge.protocolMinor());
  }

  @Test
  void validValuesApply() {
    System.setProperty(BlockForge.PROTOCOL_MINOR_PROPERTY, "0");
    assertEquals(0, BlockForge.protocolMinor());
    System.setProperty(BlockForge.PROTOCOL_MINOR_PROPERTY, "69");
    assertEquals(69, BlockForge.protocolMinor());
    System.setProperty(BlockForge.PROTOCOL_MINOR_PROPERTY, String.valueOf(Integer.MAX_VALUE));
    assertEquals(Integer.MAX_VALUE, BlockForge.protocolMinor());
  }

  @Test
  void invalidValuesFailNamingTheProperty() {
    for (String bad : new String[] {"-1", "abc", "4294967296", "", "6.5"}) {
      System.setProperty(BlockForge.PROTOCOL_MINOR_PROPERTY, bad);
      IllegalArgumentException e =
          assertThrows(IllegalArgumentException.class, BlockForge::protocolMinor, bad);
      assertTrue(e.getMessage().contains(BlockForge.PROTOCOL_MINOR_PROPERTY), e.getMessage());
      assertTrue(e.getMessage().contains("=" + bad + ":"), e.getMessage());
    }
  }

  @Test
  void forgedHeaderCarriesTheOverriddenMinor() {
    System.setProperty(BlockForge.PROTOCOL_MINOR_PROPERTY, "69");
    assertEquals(69, headerMinor(BlockForge.protocolMinor()));
    System.clearProperty(BlockForge.PROTOCOL_MINOR_PROPERTY);
    assertEquals(67, headerMinor(BlockForge.protocolMinor()));
  }

  /** Builds a header_body with the given minor and reads [major, minor] back from idx 9. */
  private static int headerMinor(int minor) {
    int major = 11;
    byte[] headerBody =
        BlockForge.headerBody(
            42L,
            1000L,
            null,
            bytes(5, 32),
            bytes(6, 32),
            new BlockForge.VrfCert(bytes(1, 64), bytes(2, 80)),
            999L,
            bytes(7, 32),
            new OperationalCert(bytes(3, 32), 0L, 0L, bytes(4, 64)),
            major,
            minor);
    CborReader r = new CborReader(MemorySegment.ofArray(headerBody));
    assertEquals(10, r.readArrayHeader());
    for (int i = 0; i < 9; i++) {
      r.readRawItem();
    }
    assertEquals(2, r.readArrayHeader());
    assertEquals(major, r.readUInt());
    return (int) r.readUInt();
  }

  private static byte[] bytes(int fill, int len) {
    byte[] b = new byte[len];
    Arrays.fill(b, (byte) fill);
    return b;
  }
}
