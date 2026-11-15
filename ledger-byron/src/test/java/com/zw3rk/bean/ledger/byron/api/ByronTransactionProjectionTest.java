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
package com.zw3rk.bean.ledger.byron.api;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.byron.ByronAddress;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.RecordComponent;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Contract tests for the immutable, owner-neutral Byron transaction projection. */
final class ByronTransactionProjectionTest {

  @Test
  void projectsRealBlocksAndPreservesTransactionInputAndOutputOrder() throws IOException {
    List<ByronTransactionProjection.TransactionView> real =
        ByronTransactionProjection.fromBlock(resource("mainnet-byron-block-multitx.cbor"));

    assertEquals(3, real.size(), "the real mainnet fixture carries three transactions");
    assertEquals(
        List.of(730_769_000_000L, 416_666_000_000L, 598_794_000_000L),
        real.stream().map(tx -> tx.outputs().getFirst().coin()).toList(),
        "transaction and output order remain wire order");

    byte[] firstInput = filled(32, 0x11);
    byte[] secondInput = filled(32, 0x22);
    byte[] firstAddress = address(0x31);
    byte[] secondAddress = address(0x32);
    List<ByronTransactionProjection.TransactionView> synthetic =
        ByronTransactionProjection.fromBlock(
            block(
                List.of(new InputWire(firstInput, 7), new InputWire(secondInput, 9)),
                List.of(
                    new OutputWire(firstAddress, 4_000_000), new OutputWire(secondAddress, 2))));

    ByronTransactionProjection.TransactionView transaction = synthetic.getFirst();
    assertEquals(2, transaction.inputs().size());
    assertArrayEquals(firstInput, transaction.inputs().get(0).txId());
    assertEquals(7, transaction.inputs().get(0).index());
    assertArrayEquals(secondInput, transaction.inputs().get(1).txId());
    assertEquals(9, transaction.inputs().get(1).index());
    assertEquals(2, transaction.outputs().size());
    assertArrayEquals(firstAddress, transaction.outputs().get(0).address());
    assertEquals(4_000_000, transaction.outputs().get(0).coin());
    assertArrayEquals(secondAddress, transaction.outputs().get(1).address());
    assertEquals(2, transaction.outputs().get(1).coin());
  }

  @Test
  void acceptsExactRawAndTag24WrappedBlocksAndKeepsEbbEmpty() throws IOException {
    byte[] raw = resource("mainnet-byron-block-1tx.cbor");
    byte[] tagged = new CborWriter().writeCborInCbor(raw).toByteArray();

    ByronTransactionProjection.TransactionView direct =
        ByronTransactionProjection.fromBlock(raw).getFirst();
    ByronTransactionProjection.TransactionView wrapped =
        ByronTransactionProjection.fromBlock(tagged).getFirst();

    assertEquals("6497b33b10fa2619", HexFormat.of().formatHex(direct.txId()).substring(0, 16));
    assertArrayEquals(direct.txId(), wrapped.txId());
    assertArrayEquals(direct.inputs().getFirst().txId(), wrapped.inputs().getFirst().txId());
    assertArrayEquals(
        direct.outputs().getFirst().address(), wrapped.outputs().getFirst().address());
    assertEquals(direct.outputs().getFirst().coin(), wrapped.outputs().getFirst().coin());
    assertTrue(
        ByronTransactionProjection.fromBlock(resource("preprod-byron-block-0.cbor")).isEmpty(),
        "an exact Byron EBB carries no transaction projection");
  }

  @Test
  void snapshotsEveryArrayAndCollectionAtConstructionAndAccess() {
    byte[] raw =
        block(
            List.of(new InputWire(filled(32, 0x11), 7)),
            List.of(new OutputWire(address(0x41), 4_000_000)));
    byte[] expectedRaw = raw.clone();
    ByronTransactionProjection.TransactionView projected =
        ByronTransactionProjection.fromBlock(raw).getFirst();
    byte[] expectedTxId = projected.txId();
    byte[] expectedInput = projected.inputs().getFirst().txId();
    byte[] expectedAddress = projected.outputs().getFirst().address();

    Arrays.fill(raw, (byte) 0);
    mutate(projected.txId());
    mutate(projected.inputs().getFirst().txId());
    mutate(projected.outputs().getFirst().address());

    assertFalse(Arrays.equals(expectedRaw, raw), "the caller's source was actually mutated");
    assertArrayEquals(expectedTxId, projected.txId());
    assertArrayEquals(expectedInput, projected.inputs().getFirst().txId());
    assertArrayEquals(expectedAddress, projected.outputs().getFirst().address());
    assertThrows(UnsupportedOperationException.class, () -> projected.inputs().clear());
    assertThrows(UnsupportedOperationException.class, () -> projected.outputs().clear());

    byte[] directTxId = filled(32, 0x51);
    byte[] directInput = filled(32, 0x52);
    byte[] directAddress = new byte[] {0x53};
    ByronTransactionProjection.TransactionView directlyConstructed =
        new ByronTransactionProjection.TransactionView(
            directTxId,
            List.of(new ByronTransactionProjection.InputReference(directInput, 3)),
            List.of(new ByronTransactionProjection.Output(directAddress, 99)));
    mutate(directTxId);
    mutate(directInput);
    mutate(directAddress);
    assertArrayEquals(filled(32, 0x51), directlyConstructed.txId());
    assertArrayEquals(filled(32, 0x52), directlyConstructed.inputs().getFirst().txId());
    assertArrayEquals(new byte[] {0x53}, directlyConstructed.outputs().getFirst().address());
  }

  @Test
  void rejectsMalformedTruncatedTrailingAndNonByronInputs() throws IOException {
    byte[] raw = resource("mainnet-byron-block-1tx.cbor");

    assertThrows(RuntimeException.class, () -> ByronTransactionProjection.fromBlock(new byte[0]));
    assertThrows(
        RuntimeException.class,
        () -> ByronTransactionProjection.fromBlock(Arrays.copyOf(raw, raw.length - 1)));
    assertThrows(
        RuntimeException.class,
        () ->
            ByronTransactionProjection.fromBlock(
                new CborWriter().writeEncoded(raw).writeUInt(0).toByteArray()),
        "the facade accepts exactly one era-tagged block item");
    assertThrows(
        RuntimeException.class,
        () ->
            ByronTransactionProjection.fromBlock(
                new CborWriter()
                    .writeArrayHeader(2)
                    .writeUInt(7)
                    .writeArrayHeader(0)
                    .toByteArray()),
        "a non-Byron era arm is outside this facade");
    assertThrows(
        RuntimeException.class,
        () ->
            ByronTransactionProjection.fromBlock(
                new CborWriter().writeTag(42).writeBytes(raw).toByteArray()),
        "only the existing tag-24 wrapper is accepted");
  }

  @Test
  void publicApiContainsOnlyOwnDtosJdkPrimitivesAndByteArrays() {
    assertTrue(Modifier.isPublic(ByronTransactionProjection.class.getModifiers()));
    assertTrue(Modifier.isFinal(ByronTransactionProjection.class.getModifiers()));

    for (Class<?> type :
        List.of(
            ByronTransactionProjection.class,
            ByronTransactionProjection.TransactionView.class,
            ByronTransactionProjection.InputReference.class,
            ByronTransactionProjection.Output.class)) {
      for (Constructor<?> constructor : type.getDeclaredConstructors()) {
        if (Modifier.isPublic(constructor.getModifiers())) {
          for (Class<?> parameter : constructor.getParameterTypes()) {
            assertAllowed(parameter, constructor.toString());
          }
        }
      }
      for (Method method : type.getDeclaredMethods()) {
        if (Modifier.isPublic(method.getModifiers())) {
          assertAllowed(method.getReturnType(), method.toString());
          for (Class<?> parameter : method.getParameterTypes()) {
            assertAllowed(parameter, method.toString());
          }
        }
      }
      if (type.isRecord()) {
        for (RecordComponent component : type.getRecordComponents()) {
          assertAllowed(component.getType(), component.toString());
          assertFalse(
              component
                      .getGenericType()
                      .getTypeName()
                      .contains("com.zw3rk.bean.ledger.byron.")
                  && !component
                      .getGenericType()
                      .getTypeName()
                      .contains(ByronTransactionProjection.class.getName()),
              () -> "record component leaks a Byron implementation type: " + component);
        }
      }
    }
  }

  private static void assertAllowed(Class<?> type, String signature) {
    boolean allowed =
        type.isPrimitive()
            || type == byte[].class
            || type.getName().startsWith("java.")
            || type.getName().startsWith(ByronTransactionProjection.class.getName() + "$");
    assertTrue(
        allowed, () -> "owner-external signature leaks " + type.getName() + ": " + signature);
  }

  private static byte[] block(List<InputWire> inputs, List<OutputWire> outputs) {
    CborWriter transaction = new CborWriter().writeArrayHeader(3).writeArrayHeader(inputs.size());
    for (InputWire input : inputs) {
      byte[] reference =
          new CborWriter()
              .writeArrayHeader(2)
              .writeBytes(input.txId())
              .writeUInt(input.index())
              .toByteArray();
      transaction.writeArrayHeader(2).writeUInt(0).writeCborInCbor(reference);
    }
    transaction.writeArrayHeader(outputs.size());
    for (OutputWire output : outputs) {
      transaction.writeArrayHeader(2).writeEncoded(output.address()).writeUInt(output.coin());
    }
    transaction.writeMapHeader(0);

    byte[] payload =
        new CborWriter()
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeEncoded(transaction.toByteArray())
            .writeArrayHeader(0)
            .toByteArray();
    byte[] body =
        new CborWriter()
            .writeArrayHeader(4)
            .writeEncoded(payload)
            .writeArrayHeader(0)
            .writeArrayHeader(0)
            .writeArrayHeader(0)
            .toByteArray();
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(1)
        .writeArrayHeader(3)
        .writeArrayHeader(0)
        .writeEncoded(body)
        .writeArrayHeader(1) // extra: [{}], the empty ExtraBodyData
        .writeMapHeader(0)
        .toByteArray();
  }

  private static byte[] resource(String name) throws IOException {
    try (InputStream in =
        ByronTransactionProjectionTest.class.getResourceAsStream("/byron/" + name)) {
      if (in == null) {
        throw new IllegalStateException("fixture not found: " + name);
      }
      return in.readAllBytes();
    }
  }

  private static byte[] filled(int size, int value) {
    byte[] result = new byte[size];
    Arrays.fill(result, (byte) value);
    return result;
  }

  private static void mutate(byte[] bytes) {
    bytes[0] ^= (byte) 0xff;
  }

  private record InputWire(byte[] txId, long index) {}

  private record OutputWire(byte[] address, long coin) {}

  /** A CRC-valid Byron address whose root is {@code b} repeated (the decode refuses others). */
  private static byte[] address(int b) {
    return ByronAddress.encode(filled(28, b), new CborWriter().writeMapHeader(0).toByteArray(), 0);
  }
}
