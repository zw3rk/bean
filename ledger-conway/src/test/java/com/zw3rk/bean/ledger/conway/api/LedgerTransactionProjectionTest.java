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
package com.zw3rk.bean.ledger.conway.api;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.math.BigInteger;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * Contract tests for the immutable, owner-safe transaction projection used by downstream wallets
 * and transaction tooling.
 */
final class LedgerTransactionProjectionTest {

  private static final byte[] INPUT_A = filled(32, 0x11);
  private static final byte[] INPUT_B = filled(32, 0x22);
  private static final byte[] ADDRESS_A = com.zw3rk.bean.testkit.TestAddresses.enterprise(0x31);
  private static final byte[] ADDRESS_B = com.zw3rk.bean.testkit.TestAddresses.enterprise(0x30);
  private static final byte[] POLICY = filled(28, 0x41);
  private static final byte[] ASSET_A = new byte[] {0x01};
  private static final byte[] ASSET_B = new byte[] {0x02, 0x03};
  private static final BigInteger LARGE_QUANTITY =
      BigInteger.ONE.shiftLeft(63).add(BigInteger.valueOf(17));

  @Test
  void projectsBlockTransactionsInWireOrderWithValuesValidityAndExactComponents() {
    byte[] firstBody = body(INPUT_A, 7, ADDRESS_A, 4_000_000, 170_000, true);
    byte[] secondBody = body(INPUT_B, 9, ADDRESS_B, 2_000_000, 180_000, false);
    byte[] firstWitnesses = new CborWriter().writeMapHeader(0).toByteArray();
    byte[] secondWitnesses = new CborWriter().writeMapHeader(0).toByteArray();
    byte[] auxiliaryData =
        new CborWriter().writeMapHeader(1).writeUInt(7).writeText("projection").toByteArray();

    List<LedgerTransactionProjection.TransactionView> projected =
        LedgerTransactionProjection.fromBlockSegments(
            List.of(
                array(firstBody, secondBody),
                array(firstWitnesses, secondWitnesses),
                new CborWriter()
                    .writeMapHeader(1)
                    .writeUInt(0)
                    .writeEncoded(auxiliaryData)
                    .toByteArray(),
                new CborWriter().writeArrayHeader(1).writeUInt(1).toByteArray()));

    assertEquals(2, projected.size(), "transaction ordering follows the block body vector");
    assertThrows(
        UnsupportedOperationException.class,
        () -> projected.add(projected.get(0)),
        "the transaction vector is immutable");

    LedgerTransactionProjection.TransactionView first = projected.get(0);
    assertArrayEquals(Blake2b.hash256(firstBody), first.txId());
    assertEquals(170_000, first.fee());
    assertTrue(first.phase2Valid());
    assertEquals(1, first.inputs().size());
    assertArrayEquals(INPUT_A, first.inputs().get(0).txId());
    assertEquals(7, first.inputs().get(0).index());
    assertEquals(2, first.outputs().size(), "output ordering follows the transaction body");
    assertArrayEquals(ADDRESS_A, first.outputs().get(0).address());
    assertEquals(4_000_000, first.outputs().get(0).value().lovelace());
    assertEquals(2, first.outputs().get(0).value().assets().size());
    assertArrayEquals(POLICY, first.outputs().get(0).value().assets().get(0).policyId());
    assertArrayEquals(ASSET_A, first.outputs().get(0).value().assets().get(0).assetName());
    assertEquals(LARGE_QUANTITY, first.outputs().get(0).value().assets().get(0).quantity());
    assertArrayEquals(ASSET_B, first.outputs().get(0).value().assets().get(1).assetName());
    assertEquals(BigInteger.valueOf(23), first.outputs().get(0).value().assets().get(1).quantity());
    assertEquals(1_000_000, first.outputs().get(1).value().lovelace());
    assertTrue(first.outputs().get(1).value().assets().isEmpty());

    assertArrayEquals(firstBody, first.components().bodyCbor());
    assertArrayEquals(firstWitnesses, first.components().witnessSetCbor());
    assertArrayEquals(auxiliaryData, first.components().auxiliaryDataCbor());
    assertTrue(first.components().hasAuxiliaryData());
    assertArrayEquals(
        standalone(firstBody, firstWitnesses, true, auxiliaryData), first.standaloneCbor());

    LedgerTransactionProjection.TransactionView second = projected.get(1);
    assertArrayEquals(Blake2b.hash256(secondBody), second.txId());
    assertFalse(second.phase2Valid(), "the invalid-transactions vector is phase-2 validity");
    assertFalse(second.components().hasAuxiliaryData());
    assertNull(second.components().auxiliaryDataCbor());
    assertArrayEquals(
        standalone(secondBody, secondWitnesses, false, null), second.standaloneCbor());
  }

  @Test
  void singleAssetOutputProjectsWithoutSorting() {
    // The dominant multi-asset shape: one policy, one asset. The projection must carry it in wire
    // order without the sort pass, and the standalone envelope must match the classic encoding.
    byte[] output =
        new CborWriter()
            .writeMapHeader(2)
            .writeUInt(0)
            .writeBytes(ADDRESS_A)
            .writeUInt(1)
            .writeArrayHeader(2)
            .writeUInt(4_000_000)
            .writeMapHeader(1)
            .writeBytes(POLICY)
            .writeMapHeader(1)
            .writeBytes(ASSET_A)
            .writeInteger(BigInteger.valueOf(5))
            .toByteArray();
    byte[] body =
        new CborWriter()
            .writeMapHeader(3)
            .writeUInt(0)
            .writeTag(258)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(INPUT_A)
            .writeUInt(7)
            .writeUInt(1)
            .writeArrayHeader(1)
            .writeEncoded(output)
            .writeUInt(2)
            .writeUInt(170_000)
            .toByteArray();
    byte[] witnesses = new CborWriter().writeMapHeader(0).toByteArray();

    LedgerTransactionProjection.TransactionView projected =
        LedgerTransactionProjection.fromBody(
            body, true, LedgerStateEventProjection.BodyFormat.CONWAY);

    assertEquals(1, projected.outputs().size());
    assertEquals(4_000_000, projected.outputs().get(0).value().lovelace());
    assertEquals(1, projected.outputs().get(0).value().assets().size());
    assertArrayEquals(POLICY, projected.outputs().get(0).value().assets().get(0).policyId());
    assertArrayEquals(ASSET_A, projected.outputs().get(0).value().assets().get(0).assetName());
    assertEquals(BigInteger.valueOf(5), projected.outputs().get(0).value().assets().get(0).quantity());
    assertArrayEquals(standalone(body, witnesses, true, null), projected.standaloneCbor());
  }

  @Test
  void standaloneProjectionAndEveryArrayOrCollectionAreDefensivelyImmutable() {
    byte[] body = body(INPUT_A, 7, ADDRESS_A, 4_000_000, 170_000, true);
    byte[] witnesses = new CborWriter().writeMapHeader(0).toByteArray();
    byte[] auxiliary =
        new CborWriter().writeMapHeader(1).writeUInt(9).writeText("bytes").toByteArray();
    byte[] standalone = standalone(body, witnesses, false, auxiliary);
    byte[] expectedStandalone = standalone.clone();

    LedgerTransactionProjection.TransactionView projected =
        LedgerTransactionProjection.fromStandalone(standalone);
    assertArrayEquals(expectedStandalone, projected.standaloneCbor());
    assertFalse(projected.phase2Valid());

    standalone[0] ^= 0x01;
    mutate(projected.txId());
    mutate(projected.inputs().get(0).txId());
    mutate(projected.outputs().get(0).address());
    mutate(projected.outputs().get(0).value().assets().get(0).policyId());
    mutate(projected.outputs().get(0).value().assets().get(0).assetName());
    mutate(projected.components().bodyCbor());
    mutate(projected.components().witnessSetCbor());
    mutate(projected.components().auxiliaryDataCbor());
    mutate(projected.standaloneCbor());

    assertArrayEquals(expectedStandalone, projected.standaloneCbor());
    assertArrayEquals(Blake2b.hash256(body), projected.txId());
    assertArrayEquals(INPUT_A, projected.inputs().get(0).txId());
    assertArrayEquals(ADDRESS_A, projected.outputs().get(0).address());
    assertArrayEquals(POLICY, projected.outputs().get(0).value().assets().get(0).policyId());
    assertArrayEquals(ASSET_A, projected.outputs().get(0).value().assets().get(0).assetName());
    assertArrayEquals(body, projected.components().bodyCbor());
    assertArrayEquals(witnesses, projected.components().witnessSetCbor());
    assertArrayEquals(auxiliary, projected.components().auxiliaryDataCbor());
    assertThrows(
        UnsupportedOperationException.class,
        () -> projected.inputs().clear(),
        "inputs are immutable");
    assertThrows(
        UnsupportedOperationException.class,
        () -> projected.outputs().clear(),
        "outputs are immutable");
    assertThrows(
        UnsupportedOperationException.class,
        () -> projected.outputs().get(0).value().assets().clear(),
        "native assets are immutable");
  }

  @Test
  void eraNeutralStandaloneProjectionSupportsConwayAndDijkstraEnvelopesExplicitly() {
    byte[] body = body(INPUT_A, 7, ADDRESS_A, 4_000_000, 170_000, true);
    byte[] witnesses = new CborWriter().writeMapHeader(0).toByteArray();
    byte[] auxiliary =
        new CborWriter().writeMapHeader(1).writeUInt(9).writeText("era-neutral").toByteArray();
    byte[] conway = standalone(body, witnesses, false, auxiliary);
    byte[] dijkstra = dijkstraStandalone(body, witnesses, auxiliary);

    LedgerTransactionProjection.TransactionView projectedConway =
        LedgerTransactionProjection.fromEraNeutralStandalone(conway);
    LedgerTransactionProjection.TransactionView projectedDijkstra =
        LedgerTransactionProjection.fromEraNeutralStandalone(dijkstra);

    assertFalse(projectedConway.phase2Valid(), "Conway retains the explicit is_valid flag");
    assertTrue(
        projectedDijkstra.phase2Valid(),
        "Dijkstra has no is_valid field and therefore carries declared-valid semantics");
    assertArrayEquals(conway, projectedConway.standaloneCbor());
    assertArrayEquals(dijkstra, projectedDijkstra.standaloneCbor());
    assertArrayEquals(projectedConway.txId(), projectedDijkstra.txId());
    assertEquals(projectedConway.outputs().size(), projectedDijkstra.outputs().size());
    assertArrayEquals(
        projectedConway.outputs().getFirst().address(),
        projectedDijkstra.outputs().getFirst().address());
    assertEquals(
        projectedConway.outputs().getFirst().value(),
        projectedDijkstra.outputs().getFirst().value());

    assertThrows(
        RuntimeException.class,
        () ->
            LedgerTransactionProjection.fromEraNeutralStandalone(
                replaceFirstByte(conway, (byte) 0x85)),
        "the era-neutral seam accepts exactly the three- and four-element envelopes");
  }

  @Test
  void malformedAndTruncatedInputsFailClosed() {
    byte[] body = body(INPUT_A, 7, ADDRESS_A, 4_000_000, 170_000, true);
    byte[] witnesses = new CborWriter().writeMapHeader(0).toByteArray();
    byte[] standalone = standalone(body, witnesses, true, null);

    assertThrows(
        RuntimeException.class,
        () -> LedgerTransactionProjection.fromStandalone(dijkstraStandalone(body, witnesses, null)),
        "this Conway projection must reject the three-element Dijkstra envelope");
    assertThrows(
        RuntimeException.class, () -> LedgerTransactionProjection.fromStandalone(new byte[0]));
    assertThrows(
        RuntimeException.class,
        () ->
            LedgerTransactionProjection.fromStandalone(
                Arrays.copyOf(standalone, standalone.length - 1)));
    assertThrows(
        RuntimeException.class,
        () -> LedgerTransactionProjection.fromStandalone(replaceFirstByte(standalone, (byte) 0x85)),
        "an over-declared standalone envelope must not pass through the projection");

    byte[] bodies = array(body);
    byte[] witnessVector = array(witnesses);
    byte[] emptyAux = new CborWriter().writeMapHeader(0).toByteArray();
    byte[] emptyInvalid = new CborWriter().writeArrayHeader(0).toByteArray();
    assertThrows(
        RuntimeException.class,
        () -> LedgerTransactionProjection.fromBlockSegments(List.of(bodies, witnessVector)));
    assertThrows(
        RuntimeException.class,
        () ->
            LedgerTransactionProjection.fromBlockSegments(
                List.of(
                    Arrays.copyOf(bodies, bodies.length - 1),
                    witnessVector,
                    emptyAux,
                    emptyInvalid)));
    assertThrows(
        RuntimeException.class,
        () ->
            LedgerTransactionProjection.fromBlockSegments(
                List.of(
                    bodies,
                    new CborWriter().writeArrayHeader(0).toByteArray(),
                    emptyAux,
                    emptyInvalid)),
        "mismatched body and witness vectors must fail closed");
  }

  @Test
  void publicApiDoesNotExposeMutableLedgerImplementationFamilies() {
    Set<String> rejected =
        Set.of(
            "com.zw3rk.bean.ledger.conway.ConwayBlockBody",
            "com.zw3rk.bean.ledger.conway.ConwayTx",
            "com.zw3rk.bean.ledger.conway.Transaction");

    List<Class<?>> apiTypes =
        List.of(
            LedgerTransactionProjection.class,
            LedgerTransactionProjection.TransactionView.class,
            LedgerTransactionProjection.Input.class,
            LedgerTransactionProjection.Output.class,
            LedgerTransactionProjection.Value.class,
            LedgerTransactionProjection.Asset.class,
            LedgerTransactionProjection.Components.class);
    for (Class<?> apiType : apiTypes) {
      for (Method method : apiType.getDeclaredMethods()) {
        if (Modifier.isPublic(method.getModifiers())) {
          assertNoRejectedType(method.toGenericString(), rejected);
        }
      }
      for (Constructor<?> constructor : apiType.getDeclaredConstructors()) {
        if (Modifier.isPublic(constructor.getModifiers())) {
          assertNoRejectedType(constructor.toGenericString(), rejected);
        }
      }
    }
  }

  private static void assertNoRejectedType(String signature, Set<String> rejected) {
    for (String type : rejected) {
      assertFalse(
          signature.contains(type), () -> "rejected implementation type leaked: " + signature);
    }
  }

  private static byte[] body(
      byte[] inputTxId,
      long inputIndex,
      byte[] address,
      long lovelace,
      long fee,
      boolean multiAsset) {
    CborWriter writer =
        new CborWriter()
            .writeMapHeader(3)
            .writeUInt(0)
            .writeTag(258)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(inputTxId)
            .writeUInt(inputIndex)
            .writeUInt(1)
            .writeArrayHeader(2)
            .writeMapHeader(2)
            .writeUInt(0)
            .writeBytes(address)
            .writeUInt(1);
    if (multiAsset) {
      writer
          .writeArrayHeader(2)
          .writeUInt(lovelace)
          .writeMapHeader(1)
          .writeBytes(POLICY)
          .writeMapHeader(2)
          .writeBytes(ASSET_A)
          .writeInteger(LARGE_QUANTITY)
          .writeBytes(ASSET_B)
          .writeInteger(BigInteger.valueOf(23));
    } else {
      writer.writeUInt(lovelace);
    }
    return writer
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(com.zw3rk.bean.testkit.TestAddresses.enterprise(0x51))
        .writeUInt(1)
        .writeUInt(1_000_000)
        .writeUInt(2)
        .writeUInt(fee)
        .toByteArray();
  }

  private static byte[] array(byte[]... items) {
    CborWriter writer = new CborWriter().writeArrayHeader(items.length);
    for (byte[] item : items) {
      writer.writeEncoded(item);
    }
    return writer.toByteArray();
  }

  private static byte[] standalone(byte[] body, byte[] witnesses, boolean valid, byte[] auxiliary) {
    CborWriter writer =
        new CborWriter()
            .writeArrayHeader(4)
            .writeEncoded(body)
            .writeEncoded(witnesses)
            .writeBool(valid);
    if (auxiliary == null) {
      writer.writeNull();
    } else {
      writer.writeEncoded(auxiliary);
    }
    return writer.toByteArray();
  }

  private static byte[] dijkstraStandalone(byte[] body, byte[] witnesses, byte[] auxiliary) {
    CborWriter writer =
        new CborWriter().writeArrayHeader(3).writeEncoded(body).writeEncoded(witnesses);
    if (auxiliary == null) {
      writer.writeNull();
    } else {
      writer.writeEncoded(auxiliary);
    }
    return writer.toByteArray();
  }

  private static byte[] filled(int size, int value) {
    byte[] bytes = new byte[size];
    Arrays.fill(bytes, (byte) value);
    return bytes;
  }

  private static void mutate(byte[] bytes) {
    if (bytes != null && bytes.length > 0) {
      bytes[0] ^= 0x01;
    }
  }

  private static byte[] replaceFirstByte(byte[] bytes, byte first) {
    byte[] replaced = bytes.clone();
    replaced[0] = first;
    return replaced;
  }
}
