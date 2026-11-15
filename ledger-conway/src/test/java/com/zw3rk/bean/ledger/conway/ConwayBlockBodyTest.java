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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.api.LedgerTransactionProjection;
import java.math.BigInteger;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Re-pairing block body segments and reconstructing the standalone tx size. */
final class ConwayBlockBodyTest {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  @Test
  void pairsTransactionsAndComputesSize() {
    byte[] body =
        new CborWriter()
            .writeMapHeader(3)
            .writeUInt(0)
            .writeTag(258)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(filled(32, 0x01))
            .writeUInt(0)
            .writeUInt(1)
            .writeArrayHeader(1)
            .writeMapHeader(2)
            .writeUInt(0)
            .writeBytes(com.zw3rk.bean.testkit.TestAddresses.enterprise(0x00))
            .writeUInt(1)
            .writeUInt(1_000_000)
            .writeUInt(2)
            .writeUInt(170_000)
            .toByteArray();
    byte[] wits =
        new CborWriter()
            .writeMapHeader(1)
            .writeUInt(0)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(filled(32, 0x11))
            .writeBytes(filled(64, 0x22))
            .toByteArray();

    List<byte[]> segments =
        List.of(
            new CborWriter().writeArrayHeader(1).writeEncoded(body).toByteArray(), // tx_bodies
            new CborWriter().writeArrayHeader(1).writeEncoded(wits).toByteArray(), // tx_wits
            new CborWriter().writeMapHeader(0).toByteArray(), // auxiliary_data_set
            new CborWriter().writeArrayHeader(0).toByteArray()); // invalid_transactions

    ConwayBlockBody bb = ConwayBlockBody.decode(segments);
    assertEquals(1, bb.transactions().size());

    ConwayBlockBody.BlockTransaction bt = bb.transactions().get(0);
    assertTrue(bt.valid());
    assertNull(bt.auxBytes());
    assertEquals(170_000, bt.tx().fee());
    assertEquals(1, bt.witnessSet().vkeyWitnesses().size());
    // No aux => toCBORForSizeComputation = [body, wits, null] = array(3) head (1)
    // + body + wits + null 0xf6 (1). (is_valid is NOT part of the size encoding.)
    assertEquals(1L + body.length + wits.length + 1, bt.size());
  }

  @Test
  void constructsIsolatedTransitionalHistoricalValueOnlyTransaction() {
    byte[] transactionId = filled(32, 0x31);
    byte[] firstInputId = filled(32, 0x41);
    byte[] secondInputId = filled(32, 0x42);
    byte[] firstAddress = filled(37, 0x51);
    byte[] secondAddress = filled(43, 0x52);
    List<LedgerTransactionProjection.Input> inputs =
        List.of(
            new LedgerTransactionProjection.Input(firstInputId, 7),
            new LedgerTransactionProjection.Input(secondInputId, 9));
    List<LedgerTransactionProjection.Output> outputs =
        List.of(output(firstAddress, 4_000_000L), output(secondAddress, 2L));

    ConwayBlockBody.BlockTransaction first =
        ConwayBlockBody.valueOnlyHistoricalTransaction(transactionId, inputs, outputs);
    ConwayBlockBody.BlockTransaction second =
        ConwayBlockBody.valueOnlyHistoricalTransaction(transactionId, inputs, outputs);

    assertArrayEquals(transactionId, first.tx().txId());
    assertEquals(0L, first.tx().fee());
    assertEquals(2, first.tx().inputs().size());
    assertArrayEquals(firstInputId, first.tx().inputs().get(0).txId());
    assertEquals(7L, first.tx().inputs().get(0).index());
    assertArrayEquals(secondInputId, first.tx().inputs().get(1).txId());
    assertEquals(9L, first.tx().inputs().get(1).index());
    assertEquals(2, first.tx().outputs().size());
    assertArrayEquals(firstAddress, first.tx().outputs().get(0).address());
    assertEquals(4_000_000L, first.tx().outputs().get(0).value().coin());
    assertTrue(first.tx().outputs().get(0).value().multiAsset().isEmpty());
    assertArrayEquals(secondAddress, first.tx().outputs().get(1).address());
    assertEquals(2L, first.tx().outputs().get(1).value().coin());
    assertTrue(first.valid());
    assertArrayEquals(new byte[0], first.bodyBytes());
    assertArrayEquals(new byte[] {(byte) 0xa0}, first.witnessBytes());
    assertTrue(first.witnessSet().vkeyWitnesses().isEmpty());
    assertNull(first.auxBytes());

    assertNotSame(first.bodyBytes(), second.bodyBytes(), "empty body arrays are per-call");
    assertNotSame(first.witnessBytes(), second.witnessBytes(), "witness bytes are per-call");
    first.witnessBytes()[0] = 0;
    assertArrayEquals(new byte[] {(byte) 0xa0}, second.witnessBytes());

    Arrays.fill(transactionId, (byte) 0);
    Arrays.fill(firstInputId, (byte) 0);
    Arrays.fill(firstAddress, (byte) 0);
    assertArrayEquals(filled(32, 0x31), first.tx().txId());
    assertArrayEquals(filled(32, 0x41), first.tx().inputs().get(0).txId());
    assertArrayEquals(filled(37, 0x51), first.tx().outputs().get(0).address());
  }

  @Test
  void transitionalHistoricalValueOnlyTransactionRejectsNonByronShapes() {
    LedgerTransactionProjection.Input validInput =
        new LedgerTransactionProjection.Input(filled(32, 0x61), 0);
    LedgerTransactionProjection.Output validOutput = output(filled(29, 0x71), 1L);
    LedgerTransactionProjection.Asset asset =
        new LedgerTransactionProjection.Asset(filled(28, 0x72), new byte[] {0x01}, BigInteger.ONE);
    LedgerTransactionProjection.Output assetOutput =
        new LedgerTransactionProjection.Output(
            com.zw3rk.bean.testkit.TestAddresses.enterprise(0x73), new LedgerTransactionProjection.Value(1L, List.of(asset)));

    assertThrows(
        IllegalArgumentException.class,
        () ->
            ConwayBlockBody.valueOnlyHistoricalTransaction(
                filled(31, 0x31), List.of(validInput), List.of(validOutput)));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            ConwayBlockBody.valueOnlyHistoricalTransaction(
                filled(32, 0x31),
                List.of(new LedgerTransactionProjection.Input(filled(31, 0x61), 0)),
                List.of(validOutput)));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            ConwayBlockBody.valueOnlyHistoricalTransaction(
                filled(32, 0x31),
                List.of(new LedgerTransactionProjection.Input(filled(32, 0x61), -1)),
                List.of(validOutput)));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            ConwayBlockBody.valueOnlyHistoricalTransaction(
                filled(32, 0x31), List.of(validInput), List.of(assetOutput)));
    assertThrows(
        NullPointerException.class,
        () ->
            ConwayBlockBody.valueOnlyHistoricalTransaction(
                null, List.of(validInput), List.of(validOutput)));
    assertThrows(
        NullPointerException.class,
        () ->
            ConwayBlockBody.valueOnlyHistoricalTransaction(
                filled(32, 0x31),
                Arrays.asList((LedgerTransactionProjection.Input) null),
                List.of(validOutput)));
    assertThrows(
        NullPointerException.class,
        () ->
            ConwayBlockBody.valueOnlyHistoricalTransaction(
                filled(32, 0x31),
                List.of(validInput),
                Arrays.asList((LedgerTransactionProjection.Output) null)));
  }

  private static LedgerTransactionProjection.Output output(byte[] address, long lovelace) {
    return new LedgerTransactionProjection.Output(
        address, new LedgerTransactionProjection.Value(lovelace, List.of()));
  }
}
