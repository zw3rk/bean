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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import java.lang.foreign.MemorySegment;
import java.util.Arrays;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * CBOR39-1: {@code DelegDepositMismatch} encodes as nested {@code [7, [provided, expected]]} (a
 * {@code Mismatch Word64}) and decodes both that and the legacy flat {@code [7, provided,
 * expected]}.
 */
final class Cbor39_1DelegDepositMismatchTest {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  @Test
  void encodesDelegDepositMismatchAsNestedMismatch() {
    byte[] cbor = HardForkApplyTxErrCodec.encode(new ConwayApplyTxErr.DelegDepositMismatch(7, 5));

    CborReader r = new CborReader(MemorySegment.ofArray(cbor));
    assertEquals(1, r.readArrayHeader(), "encodeEitherMismatch [Right]");
    assertEquals(2, r.readArrayHeader(), "encodeNS [eraIndex, failures]");
    assertEquals(HardForkApplyTxErrCodec.CONWAY_ERA_INDEX, r.readUInt());
    assertEquals(1, r.readArrayHeader(), "one predicate failure");
    assertEquals(2, r.readArrayHeader());
    assertEquals(2, r.readUInt(), "ConwayCertsFailure");
    assertEquals(2, r.readArrayHeader());
    assertEquals(1, r.readUInt(), "CertFailure");
    assertEquals(2, r.readArrayHeader());
    assertEquals(1, r.readUInt(), "DelegFailure");
    assertEquals(2, r.readArrayHeader(), "nested [7, [provided, expected]]");
    assertEquals(7, r.readUInt(), "DepositIncorrectDELEG tag");
    assertEquals(2, r.readArrayHeader(), "Mismatch [supplied, expected]");
    assertEquals(7, r.readUInt(), "provided");
    assertEquals(5, r.readUInt(), "expected");

    Optional<ConwayApplyTxErr> back = HardForkApplyTxErrCodec.decodeFirst(cbor);
    assertEquals(
        new ConwayApplyTxErr.DelegDepositMismatch(7, 5), back.orElseThrow(), "round-trips");
  }

  /** The legacy flat {@code [7, provided, expected]} envelope still decodes. */
  private static byte[] legacyFlatEnvelope(long provided, long expected) {
    return new CborWriter()
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeUInt(HardForkApplyTxErrCodec.CONWAY_ERA_INDEX)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeUInt(2)
        .writeArrayHeader(2)
        .writeUInt(1)
        .writeArrayHeader(2)
        .writeUInt(1)
        .writeArrayHeader(3)
        .writeUInt(7)
        .writeUInt(provided)
        .writeUInt(expected)
        .toByteArray();
  }

  @Test
  void decodesLegacyFlatDelegDepositMismatch() {
    Optional<ConwayApplyTxErr> back = HardForkApplyTxErrCodec.decodeFirst(legacyFlatEnvelope(7, 5));
    assertEquals(new ConwayApplyTxErr.DelegDepositMismatch(7, 5), back.orElseThrow());
  }

  @Test
  void rejectsDelegDepositMismatchWithWrongArity() {
    // [7, [provided]] — a 1-element Mismatch is neither the nested nor the flat form.
    byte[] bad =
        new CborWriter()
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeUInt(HardForkApplyTxErrCodec.CONWAY_ERA_INDEX)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeUInt(2)
            .writeArrayHeader(2)
            .writeUInt(1)
            .writeArrayHeader(2)
            .writeUInt(1)
            .writeArrayHeader(2)
            .writeUInt(7)
            .writeArrayHeader(1)
            .writeUInt(7)
            .toByteArray();
    assertTrue(HardForkApplyTxErrCodec.decodeFirst(bad).isEmpty());
  }
}
