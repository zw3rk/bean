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
package com.zw3rk.bean.index.validation;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.index.IndexPoint;
import com.zw3rk.bean.ledger.conway.api.LedgerDryRun;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * Contract tests for bean-index's local, quarantined classification over the supported ledger
 * dry-run facade.
 */
final class DryRunValidatorTest {

  private static final String NETWORK = "preview";
  private static final IndexPoint TIP = new IndexPoint(123, filled(32, 0xAB));

  @Test
  void acceptsABalancedTransactionThroughTheRawOutputResolver() {
    LedgerDryRun.InputRef funded = input(0x0A);
    Map<LedgerDryRun.InputRef, byte[]> base = new HashMap<>(Map.of(funded, txOut(1_000_000)));
    byte[] body = body(funded, 1_000_000, 0);

    ValidationResult result = validator(base).validateDryRun(standalone(body), TIP, NETWORK);

    ValidationResult.Accept accept =
        assertInstanceOf(
            ValidationResult.Accept.class, result, "balanced transaction must accept: " + result);
    assertArrayEquals(Blake2b.hash256(body), accept.txId());
    assertEquals(TIP, accept.tip());
    assertEquals(NETWORK, accept.network());
    assertTrue(accept.accepted());
  }

  @Test
  void classifiesMissingInputWithoutLeakingThePrivateLedgerErrorModel() {
    LedgerDryRun.InputRef missing = input(0x0B);

    ValidationResult result =
        validator(Map.of()).validateDryRun(standalone(body(missing, 1_000_000, 0)), TIP, NETWORK);

    ValidationResult.Reject reject =
        assertInstanceOf(ValidationResult.Reject.class, result, "missing input must reject");
    assertFalse(reject.accepted());
    assertEquals(ValidationResult.Rejection.UNRESOLVED_INPUT, reject.failure().code());
    assertTrue(reject.rejectReason().contains("input not found in UTxO"));
    assertTrue(
        reject.failure().hardForkApplyTxErrCbor().isPresent(),
        "the supported HardForkApplyTxErr wire evidence is retained");
    assertEquals(TIP, reject.tip());
    assertEquals(NETWORK, reject.network());
  }

  @Test
  void mapsMalformedCborToAStableLocalRejection() {
    ValidationResult result =
        validator(Map.of()).validateDryRun(new byte[] {0x18, 0x2A}, TIP, NETWORK);

    ValidationResult.Reject reject =
        assertInstanceOf(ValidationResult.Reject.class, result, "malformed CBOR must not escape");
    assertEquals(ValidationResult.Rejection.MALFORMED_TRANSACTION, reject.failure().code());
    assertTrue(reject.rejectReason().startsWith("malformed transaction:"));
    assertTrue(reject.failure().hardForkApplyTxErrCbor().isEmpty());
    assertArrayEquals(new byte[0], reject.txId());
  }

  @Test
  void dryRunNeverMutatesTheResolverBackingMap() {
    LedgerDryRun.InputRef funded = input(0x0C);
    byte[] rawOutput = txOut(1_000_000);
    Map<LedgerDryRun.InputRef, byte[]> base = new HashMap<>(Map.of(funded, rawOutput));
    Map<LedgerDryRun.InputRef, byte[]> snapshot = new HashMap<>(base);

    ValidationResult result =
        validator(base).validateDryRun(standalone(body(funded, 1_000_000, 0)), TIP, NETWORK);

    assertInstanceOf(ValidationResult.Accept.class, result, "precondition failed: " + result);
    assertEquals(snapshot.keySet(), base.keySet());
    assertSame(rawOutput, base.get(funded), "the facade must not replace caller-owned raw output");
    assertArrayEquals(snapshot.get(funded), base.get(funded));
  }

  @Test
  void resultAndStructuredEvidenceOwnEveryByteArray() {
    LedgerDryRun.InputRef missing = input(0x0D);
    ValidationResult.Reject reject =
        assertInstanceOf(
            ValidationResult.Reject.class,
            validator(Map.of())
                .validateDryRun(standalone(body(missing, 1_000_000, 0)), TIP, NETWORK));
    byte[] expectedId = reject.txId();
    byte[] expectedWire = reject.failure().hardForkApplyTxErrCbor().orElseThrow();

    mutate(reject.txId());
    mutate(reject.failure().hardForkApplyTxErrCbor().orElseThrow());

    assertArrayEquals(expectedId, reject.txId());
    assertArrayEquals(expectedWire, reject.failure().hardForkApplyTxErrCbor().orElseThrow());

    byte[] constructorId = filled(32, 0x66);
    byte[] constructorWire = new byte[] {0x01, 0x02};
    ValidationResult.Reject constructed =
        ValidationResult.reject(
            constructorId,
            TIP,
            NETWORK,
            "local",
            ValidationResult.Rejection.PHASE_ONE,
            Optional.of(constructorWire));
    mutate(constructorId);
    mutate(constructorWire);
    assertArrayEquals(filled(32, 0x66), constructed.txId());
    assertArrayEquals(
        new byte[] {0x01, 0x02}, constructed.failure().hardForkApplyTxErrCbor().orElseThrow());
  }

  @Test
  void localResultJsonRetainsTheStableAcceptRejectShape() {
    byte[] txId = filled(32, 0x22);
    ValidationResult.Accept accept = ValidationResult.accept(txId, TIP, "pre\"view");
    ValidationResult.Reject reject =
        ValidationResult.reject(
            txId,
            TIP,
            NETWORK,
            "bad\ninput",
            ValidationResult.Rejection.PHASE_ONE,
            Optional.empty());

    String acceptedJson = accept.toJson("node", "params", 456);
    String rejectedJson = reject.toJson("node", "params", 457);
    assertTrue(acceptedJson.contains("\"network\":\"pre\\\"view\""));
    assertTrue(acceptedJson.contains("\"result\":\"accept\""));
    assertTrue(acceptedJson.contains("\"reject_reason\":\"\""));
    assertTrue(rejectedJson.contains("\"result\":\"reject\""));
    assertTrue(rejectedJson.contains("\"reject_reason\":\"bad\\ninput\""));
    assertTrue(rejectedJson.contains("\"tip_slot\":123"));
  }

  @Test
  void publicConsumerBoundaryContainsOnlyLocalJdkAndSupportedLedgerApiTypes() {
    List<Class<?>> types =
        List.of(
            DryRunValidator.class,
            ValidationResult.class,
            ValidationResult.Accept.class,
            ValidationResult.Reject.class,
            ValidationResult.Rejection.class,
            ValidationResult.StructuredFailure.class);

    for (Class<?> type : types) {
      for (Method method : type.getDeclaredMethods()) {
        if (Modifier.isPublic(method.getModifiers())) {
          assertOwnerNeutral(method.toGenericString());
        }
      }
      for (Constructor<?> constructor : type.getDeclaredConstructors()) {
        if (Modifier.isPublic(constructor.getModifiers())) {
          assertOwnerNeutral(constructor.toGenericString());
        }
      }
    }
  }

  @Test
  void constructorRejectsNullResolverBeforeAnyValidation() {
    assertThrows(NullPointerException.class, () -> new DryRunValidator(null, null, -1, null));
  }

  private static DryRunValidator validator(Map<LedgerDryRun.InputRef, byte[]> base) {
    return new DryRunValidator(input -> Optional.ofNullable(base.get(input)), null, -1, null);
  }

  private static LedgerDryRun.InputRef input(int marker) {
    return new LedgerDryRun.InputRef(filled(32, marker), 0);
  }

  private static byte[] body(LedgerDryRun.InputRef input, long inputCoin, long fee) {
    return new CborWriter()
        .writeMapHeader(3)
        .writeUInt(0)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(input.transactionId())
        .writeUInt(input.index())
        .writeUInt(1)
        .writeArrayHeader(1)
        .writeEncoded(txOut(inputCoin - fee))
        .writeUInt(2)
        .writeUInt(fee)
        .toByteArray();
  }

  private static byte[] txOut(long coin) {
    return new CborWriter()
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(filled(29, 0x80))
        .writeUInt(1)
        .writeUInt(coin)
        .toByteArray();
  }

  private static byte[] standalone(byte[] body) {
    return new CborWriter()
        .writeArrayHeader(4)
        .writeEncoded(body)
        .writeMapHeader(0)
        .writeBool(true)
        .writeNull()
        .toByteArray();
  }

  private static byte[] filled(int size, int value) {
    byte[] bytes = new byte[size];
    Arrays.fill(bytes, (byte) value);
    return bytes;
  }

  private static void mutate(byte[] bytes) {
    if (bytes.length > 0) {
      bytes[0] ^= 0x01;
    }
  }

  private static void assertOwnerNeutral(String signature) {
    String allowed = signature.replace("com.zw3rk.bean.ledger.conway.api.", "");
    assertFalse(
        allowed.contains("com.zw3rk.bean.ledger.conway."),
        () -> "private ledger model leaked: " + signature);
  }
}
