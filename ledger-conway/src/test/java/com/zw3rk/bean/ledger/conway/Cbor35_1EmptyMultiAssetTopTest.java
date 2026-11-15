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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborException;
import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.cbor.TxEnvelope;
import java.lang.foreign.MemorySegment;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

/**
 * CBOR35-1: the {@code [coin, {}]} empty-outer-multiasset form is accepted at Conway decoder
 * versions (PV 9..11, {@code allowEmptyMultiAssetTop}) and rejected at Dijkstra decoder version 12+
 * with {@code "Empty Assets are not allowed"} ({@code Cardano/Ledger/Mary/Value.hs:334-353}).
 */
final class Cbor35_1EmptyMultiAssetTopTest {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /** Post-Alonzo map output {0: addr, 1: [coin, {}]}. */
  private static byte[] mapOutput(byte[] address, long coin) {
    return new CborWriter()
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(address)
        .writeUInt(1)
        .writeArrayHeader(2)
        .writeUInt(coin)
        .writeMapHeader(0) // empty outer multiasset {}
        .toByteArray();
  }

  /** Legacy array output [addr, [coin, {}]]. */
  private static byte[] legacyOutput(byte[] address, long coin) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeBytes(address)
        .writeArrayHeader(2)
        .writeUInt(coin)
        .writeMapHeader(0) // empty outer multiasset {}
        .toByteArray();
  }

  private static CborReader reader(byte[] bytes) {
    return new CborReader(MemorySegment.ofArray(bytes));
  }

  @Test
  void conwayAcceptsEmptyMultiAssetMapForm() {
    Transaction.Output out =
        ConwayOutputCodec.decodeSizedOutput(
            reader(mapOutput(com.zw3rk.bean.testkit.TestAddresses.enterprise(0x00), 1_000_000)), false, true);
    assertEquals(1_000_000, out.value().coin());
    assertTrue(out.value().multiAsset().isEmpty(), "[coin, {}] decodes to an ada-only value");
  }

  @Test
  void conwayAcceptsEmptyMultiAssetLegacyForm() {
    Transaction.Output out =
        ConwayOutputCodec.decodeSizedOutput(
            reader(legacyOutput(com.zw3rk.bean.testkit.TestAddresses.enterprise(0x00), 2_000_000)), false, true);
    assertEquals(2_000_000, out.value().coin());
    assertTrue(out.value().multiAsset().isEmpty(), "[coin, {}] decodes to an ada-only value");
  }

  @Test
  void dijkstraRejectsEmptyMultiAssetMapForm() {
    assertThrows(
        CborException.class,
        () ->
            ConwayOutputCodec.decodeSizedOutput(
                reader(mapOutput(com.zw3rk.bean.testkit.TestAddresses.enterprise(0x00), 1_000_000)), false, false));
  }

  @Test
  void dijkstraRejectsEmptyMultiAssetLegacyForm() {
    assertThrows(
        CborException.class,
        () ->
            ConwayOutputCodec.decodeSizedOutput(
                reader(legacyOutput(com.zw3rk.bean.testkit.TestAddresses.enterprise(0x00), 1_000_000)), false, false));
  }

  @Test
  void dijkstraStillAcceptsAdaOnlyValue() {
    // A bare-coin value carries no multiasset map at all and stays legal at version 12+.
    byte[] output =
        new CborWriter()
            .writeMapHeader(2)
            .writeUInt(0)
            .writeBytes(com.zw3rk.bean.testkit.TestAddresses.enterprise(0x00))
            .writeUInt(1)
            .writeUInt(1_000_000)
            .toByteArray();
    Transaction.Output out = ConwayOutputCodec.decodeSizedOutput(reader(output), false, false);
    assertEquals(1_000_000, out.value().coin());
  }

  /** A tx_body {0: set[input], 1: [output-with-[coin,{}]], 2: fee}. */
  private static byte[] txBody(byte[] output) {
    return new CborWriter()
        .writeMapHeader(3)
        .writeUInt(0)
        .writeTag(258)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(filled(32, 0xAB))
        .writeUInt(0)
        .writeUInt(1)
        .writeArrayHeader(1)
        .writeEncoded(output)
        .writeUInt(2)
        .writeUInt(170_000)
        .toByteArray();
  }

  @Test
  void bodyWithEmptyMultiAssetDecodesAtConwayVersion() {
    Transaction tx =
        ConwayTx.decodeBody(
            txBody(mapOutput(com.zw3rk.bean.testkit.TestAddresses.enterprise(0x00), 1_000_000)),
            false,
            ConwayTx.BodyLevel.TOP_LEVEL,
            TxEnvelope.CONWAY_DECODER_VERSION);
    assertEquals(1, tx.outputs().size());
    assertEquals(1_000_000, tx.outputs().get(0).value().coin());
  }

  @Test
  void bodyWithEmptyMultiAssetFailsAtDijkstraVersion() {
    assertThrows(
        CborException.class,
        () ->
            ConwayTx.decodeBody(
                txBody(mapOutput(com.zw3rk.bean.testkit.TestAddresses.enterprise(0x00), 1_000_000)),
                false,
                ConwayTx.BodyLevel.TOP_LEVEL,
                TxEnvelope.DIJKSTRA_DECODER_VERSION));
  }

  @Test
  void emptyMintMapIsRefusedAtDijkstraVersion() {
    // DUPASSET-4: "no mint" is key 9 ABSENT. A supplied empty mint map fails the body decode at
    // every Leios pin (Dijkstra/TxBody.hs:384-390 failOnMempty "Mint" at d93c6546/505fa722/
    // 9df9f98c; and decodeDijkstra's non-empty outer map, Mary/Value.hs:324), as Conway's
    // fieldGuarded "Mint" does (Conway/TxBody.hs:214-218). This test pinned the opposite.
    byte[] body =
        new CborWriter()
            .writeMapHeader(4)
            .writeUInt(0)
            .writeTag(258)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(filled(32, 0xAB))
            .writeUInt(0)
            .writeUInt(1)
            .writeArrayHeader(1)
            .writeEncoded(adaOnlyOutput())
            .writeUInt(2)
            .writeUInt(170_000)
            .writeUInt(9)
            .writeMapHeader(0)
            .toByteArray();
    IllegalStateException refused =
        assertThrows(
            IllegalStateException.class,
            () ->
                ConwayTx.decodeBody(
                    body,
                    false,
                    ConwayTx.BodyLevel.TOP_LEVEL,
                    TxEnvelope.DIJKSTRA_DECODER_VERSION));
    assertTrue(refused.getMessage().contains("'Mint' must be non-empty"), refused.getMessage());
  }

  private static byte[] adaOnlyOutput() {
    return new CborWriter()
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(com.zw3rk.bean.testkit.TestAddresses.enterprise(0x00))
        .writeUInt(1)
        .writeUInt(1_000_000)
        .toByteArray();
  }
}
