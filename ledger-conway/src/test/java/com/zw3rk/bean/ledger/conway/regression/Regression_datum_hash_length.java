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
package com.zw3rk.bean.ledger.conway.regression;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

/**
 * Regression: an output {@code datum_option} datum hash ({@code [0, hash32]}) must be exactly 32
 * bytes; a wrong-length hash must be rejected at decode (the wrong-length-hash / Poison-Piggy
 * class). bean read it with no length check. Surfaced by the transaction fuzzer; fixed in {@code
 * ConwayOutputCodec.decodeDatumOption}.
 */
final class Regression_datum_hash_length {

  private static byte[] fill(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /** A standalone tx with one (babbage-map) output carrying a {@code hashLen}-byte datum hash. */
  private static byte[] txWithDatumHash(int hashLen) {
    byte[] output =
        new CborWriter()
            .writeMapHeader(3)
            .writeUInt(0)
            .writeBytes(com.zw3rk.bean.testkit.TestAddresses.enterprise(0x10))
            .writeUInt(1)
            .writeUInt(1_000_000)
            .writeUInt(2)
            .writeArrayHeader(2)
            .writeUInt(0)
            .writeBytes(fill(hashLen, 0x77))
            .toByteArray();
    byte[] body =
        new CborWriter()
            .writeMapHeader(3)
            .writeUInt(0)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(fill(32, 0x0A))
            .writeUInt(0)
            .writeUInt(1)
            .writeArrayHeader(1)
            .writeEncoded(output)
            .writeUInt(2)
            .writeUInt(0)
            .toByteArray();
    byte[] wits = new CborWriter().writeMapHeader(0).toByteArray();
    return new CborWriter()
        .writeArrayHeader(4)
        .writeEncoded(body)
        .writeEncoded(wits)
        .writeBool(true)
        .writeNull()
        .toByteArray();
  }

  @Test
  void wrongLengthDatumHashFailsToDecode() {
    assertThrows(
        RuntimeException.class,
        () -> ConwayTx.decodeTransaction(txWithDatumHash(33)),
        "a 33-byte output datum hash must fail to decode");
    assertThrows(
        RuntimeException.class,
        () -> ConwayTx.decodeTransaction(txWithDatumHash(31)),
        "a 31-byte output datum hash must fail to decode");
  }

  @Test
  void correctLengthDatumHashStillDecodes() {
    assertDoesNotThrow(() -> ConwayTx.decodeTransaction(txWithDatumHash(32)));
  }
}
