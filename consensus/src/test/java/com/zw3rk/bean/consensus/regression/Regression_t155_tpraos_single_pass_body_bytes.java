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
package com.zw3rk.bean.consensus.regression;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.consensus.TPraosHeader;
import java.io.IOException;
import java.io.InputStream;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import org.junit.jupiter.api.Test;

/**
 * T155: {@code TPraosHeaderVerify.verifyKesAndOpcert} walked the header bytes twice (a manual
 * outer-array parse for the KES-signed {@code header_body}, then a full {@code TPraosHeader.decode}
 * over the same bytes). {@link TPraosHeader#decodeWithBodyBytes} captures the exact raw body bytes
 * by position in the same single pass. The captured span must equal the old second walk's raw item
 * — definite and indefinite framing alike (break byte included) — and decode the same header.
 */
final class Regression_t155_tpraos_single_pass_body_bytes {

  private static byte[] fixture(String name) throws IOException {
    try (InputStream in =
        Regression_t155_tpraos_single_pass_body_bytes.class.getResourceAsStream(
            "/header/" + name)) {
      if (in == null) {
        throw new IllegalStateException("fixture /header/" + name + " not found");
      }
      return in.readAllBytes();
    }
  }

  /** The pre-T155 two-walk extraction: the raw item after the outer array header. */
  private static byte[] oldWalkBodyBytes(byte[] header) {
    CborReader r = new CborReader(MemorySegment.ofArray(header));
    r.readArrayHeader(); // [header_body, kes_signature]
    return r.readRawItem().toArray(ValueLayout.JAVA_BYTE);
  }

  @Test
  void realAlonzoHeadersYieldIdenticalBodyBytes() throws IOException {
    for (String name :
        new String[] {"preview-alonzo-header.cbor", "preview-alonzo-header-1.cbor"}) {
      byte[] header = fixture(name);
      TPraosHeader.DecodedWithBody decoded = TPraosHeader.decodeWithBodyBytes(header);
      assertEquals(TPraosHeader.decode(header), decoded.header(), "same header in " + name);
      assertArrayEquals(oldWalkBodyBytes(header), decoded.bodyBytes(), "same body span " + name);
    }
  }

  @Test
  void definiteAndIndefiniteFramingYieldIdenticalBodyBytes() {
    for (boolean outerIndef : new boolean[] {false, true}) {
      for (boolean bodyIndef : new boolean[] {false, true}) {
        byte[] header =
            Regression_con13_1_2_tpraos_indefinite_records_and_word32_minor.tpraosHeader(
                outerIndef, bodyIndef, 7, 0);
        TPraosHeader.DecodedWithBody decoded = TPraosHeader.decodeWithBodyBytes(header);
        assertEquals(TPraosHeader.decode(header), decoded.header());
        assertArrayEquals(
            oldWalkBodyBytes(header),
            decoded.bodyBytes(),
            "outerIndef=" + outerIndef + " bodyIndef=" + bodyIndef);
      }
    }
  }
}
