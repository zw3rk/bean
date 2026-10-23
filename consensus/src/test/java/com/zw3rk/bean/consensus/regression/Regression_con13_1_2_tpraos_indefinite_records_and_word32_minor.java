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
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.ConsensusHeaderProjection;
import com.zw3rk.bean.consensus.HeaderFacts;
import com.zw3rk.bean.consensus.PraosHeader;
import com.zw3rk.bean.consensus.TPraosHeader;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

/**
 * CON13-1 &amp; CON13-2: {@link TPraosHeader#decode} required definite-length CBOR arrays for the
 * outer header and {@code header_body} (rejecting valid indefinite-length {@code 9f ... ff}
 * encodings the node accepts) and narrowed {@code protocolMinor} with {@code Math.toIntExact},
 * rejecting valid {@code Word32} values in {@code 0x8000_0000..0xFFFF_FFFF}. {@link HeaderFacts}
 * and {@link ConsensusHeaderProjection} refused those minors too.
 *
 * <p>Each adversarial case below fails pre-fix (throws or rejects) and passes post-fix; each
 * control passes both pre- and post-fix.
 */
final class Regression_con13_1_2_tpraos_indefinite_records_and_word32_minor {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /** A TPraos header with configurable record framing and protocol version. */
  static byte[] tpraosHeader(boolean outerIndef, boolean bodyIndef, long major, long minor) {
    CborWriter body = new CborWriter();
    if (bodyIndef) {
      body.beginIndefiniteArray();
    } else {
      body.writeArrayHeader(TPraosHeader.HEADER_BODY_FIELDS);
    }
    body.writeUInt(1)
        .writeUInt(100)
        .writeBytes(filled(32, 0x11))
        .writeBytes(filled(32, 0xA0))
        .writeBytes(filled(32, 0x22))
        .writeArrayHeader(2)
        .writeBytes(filled(64, 0x33))
        .writeBytes(filled(80, 0x44))
        .writeArrayHeader(2)
        .writeBytes(filled(64, 0x55))
        .writeBytes(filled(80, 0x66))
        .writeUInt(4)
        .writeBytes(filled(32, 0x77))
        .writeBytes(filled(32, 0x88))
        .writeUInt(0)
        .writeUInt(0)
        .writeBytes(filled(64, 0x99))
        .writeUInt(major)
        .writeUInt(minor);
    if (bodyIndef) {
      body.writeBreak();
    }
    CborWriter outer = new CborWriter();
    if (outerIndef) {
      outer.beginIndefiniteArray();
    } else {
      outer.writeArrayHeader(2);
    }
    outer.writeEncoded(body.toByteArray()).writeBytes(filled(448, 0xAA));
    if (outerIndef) {
      outer.writeBreak();
    }
    return outer.toByteArray();
  }

  /** A definite-length Praos (Conway 10-field) header with the given protocol version. */
  static byte[] praosHeader(long major, long minor) {
    CborWriter body = new CborWriter();
    body.writeArrayHeader(PraosHeader.HEADER_BODY_FIELDS)
        .writeUInt(1)
        .writeUInt(100)
        .writeBytes(filled(32, 0x11))
        .writeBytes(filled(32, 0xA0))
        .writeBytes(filled(32, 0x22))
        .writeArrayHeader(2)
        .writeBytes(filled(64, 0x33))
        .writeBytes(filled(80, 0x44))
        .writeUInt(4)
        .writeBytes(filled(32, 0x77))
        .writeArrayHeader(4)
        .writeBytes(filled(32, 0x88))
        .writeUInt(0)
        .writeUInt(0)
        .writeBytes(filled(64, 0x99))
        .writeArrayHeader(2)
        .writeUInt(major)
        .writeUInt(minor);
    return new CborWriter()
        .writeArrayHeader(2)
        .writeEncoded(body.toByteArray())
        .writeBytes(filled(448, 0xAA))
        .toByteArray();
  }

  @Test
  void indefiniteOuterAndBodyWithWord32MinorDecode() {
    byte[] header = tpraosHeader(true, true, 7, 0x8000_0000L);

    TPraosHeader decoded = TPraosHeader.decode(header);
    assertEquals(0x8000_0000L, decoded.protocolMinorWord32());
    assertEquals(1L, decoded.blockNo());
    assertEquals(100L, decoded.slot());

    HeaderFacts facts = HeaderFacts.decode(HeaderFacts.Era.ALONZO, header);
    assertEquals(0x8000_0000L, facts.protocolMinorWord32());
    assertEquals(7, facts.protocolMajor());

    ConsensusHeaderProjection projection =
        ConsensusHeaderProjection.decode(ConsensusHeaderProjection.Era.ALONZO, header);
    assertEquals(0x8000_0000L, projection.protocolMinorWord32());
  }

  @Test
  void maxWord32MinorDecodesDefinite() {
    byte[] header = tpraosHeader(false, false, 7, 0xFFFF_FFFFL);

    assertEquals(0xFFFF_FFFFL, TPraosHeader.decode(header).protocolMinorWord32());
    assertEquals(
        0xFFFF_FFFFL, HeaderFacts.decode(HeaderFacts.Era.ALONZO, header).protocolMinorWord32());
  }

  @Test
  void minorAboveWord32IsRejected() {
    byte[] header = tpraosHeader(false, false, 7, 0x1_0000_0000L);
    assertThrows(IllegalArgumentException.class, () -> TPraosHeader.decode(header));
  }

  @Test
  void trailingBytesAfterTheHeaderAreRejected() {
    byte[] header = tpraosHeader(false, false, 7, 2);
    byte[] trailed = Arrays.copyOf(header, header.length + 1);
    trailed[header.length] = 0x00;
    assertThrows(IllegalArgumentException.class, () -> TPraosHeader.decode(trailed));
    // Sanity: the untrailed header itself decodes.
    assertEquals(2L, TPraosHeader.decode(header).protocolMinorWord32());
  }

  @Test
  void definiteHeadersAgreeAcrossDecoders() {
    byte[] tpraos = tpraosHeader(false, false, 7, 2);
    TPraosHeader tp = TPraosHeader.decode(tpraos);
    HeaderFacts tpFacts = HeaderFacts.decode(HeaderFacts.Era.ALONZO, tpraos);
    ConsensusHeaderProjection tpProjection =
        ConsensusHeaderProjection.decode(ConsensusHeaderProjection.Era.ALONZO, tpraos);
    assertEquals(tp.protocolMajor(), tpFacts.protocolMajor());
    assertEquals(tp.protocolMinorWord32(), tpFacts.protocolMinorWord32());
    assertEquals(tp.protocolMinorWord32(), tpProjection.protocolMinorWord32());
    assertArrayEquals(tp.blockBodyHash(), tpFacts.blockBodyHash());

    byte[] praos = praosHeader(10, 0x8000_0000L);
    PraosHeader ph = PraosHeader.decode(praos);
    HeaderFacts phFacts = HeaderFacts.decode(HeaderFacts.Era.CONWAY, praos);
    ConsensusHeaderProjection phProjection =
        ConsensusHeaderProjection.decode(ConsensusHeaderProjection.Era.CONWAY, praos);
    assertEquals(0x8000_0000L, ph.protocolMinorWord32());
    assertEquals(ph.protocolMinorWord32(), phFacts.protocolMinorWord32());
    assertEquals(ph.protocolMinorWord32(), phProjection.protocolMinorWord32());
    assertEquals(ph.protocolMajor(), phFacts.protocolMajor());
    assertArrayEquals(ph.blockBodyHash(), phFacts.blockBodyHash());
  }
}
