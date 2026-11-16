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
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.ConwayApplyTxErr;
import com.zw3rk.bean.ledger.conway.HardForkApplyTxErrCodec;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import com.zw3rk.bean.plutus.uplc.UplcAst;
import com.zw3rk.bean.plutus.uplc.UplcFlatEncoder;
import com.zw3rk.bean.plutus.uplc.UplcParser;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.GenericArrayType;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.lang.reflect.WildcardType;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

final class LedgerDryRunTest {

  /**
   * The resolved and created outputs' address: the fixture spender's key (F4), which {@link
   * #standalone} signs for. It was a header-0x80 "no credential" address, spendable with no witness,
   * until an unused header bit failed the decode of an output; every real address needs a witness.
   */
  private static final byte[] BOOTSTRAP_ADDRESS =
      com.zw3rk.bean.ledger.conway.MempoolTxs.spenderAddress();

  private static byte[] filled(int size, int value) {
    byte[] bytes = new byte[size];
    Arrays.fill(bytes, (byte) value);
    return bytes;
  }

  private static LedgerDryRun.InputRef input(int marker) {
    return new LedgerDryRun.InputRef(filled(32, marker), 0);
  }

  /**
   * A 29-byte Shelley enterprise (key) output address, testnet — the network nibble {@link
   * #scriptTxOut} uses. The default {@link #BOOTSTRAP_ADDRESS} is a Byron TxOut, and a Byron TxOut
   * in a transaction that runs a Plutus script fails the ScriptContext translation outright
   * (ByronTxOutInContext), so the two script-mode tests build their output at this address instead.
   * The created output's address is incidental to what they pin.
   */
  private static final byte[] SHELLEY_OUTPUT_ADDRESS = filled(29, 0x60);

  private static byte[] body(
      LedgerDryRun.InputRef spent,
      long inputCoin,
      long fee,
      OptionalLong invalidHereafter,
      List<LedgerDryRun.InputRef> collateral,
      List<LedgerDryRun.InputRef> references) {
    return body(spent, inputCoin, fee, invalidHereafter, collateral, references, BOOTSTRAP_ADDRESS);
  }

  private static byte[] body(
      LedgerDryRun.InputRef spent,
      long inputCoin,
      long fee,
      OptionalLong invalidHereafter,
      List<LedgerDryRun.InputRef> collateral,
      List<LedgerDryRun.InputRef> references,
      byte[] outputAddress) {
    int fields =
        3
            + (invalidHereafter.isPresent() ? 1 : 0)
            + (collateral.isEmpty() ? 0 : 1)
            + (references.isEmpty() ? 0 : 1);
    CborWriter writer = new CborWriter().writeMapHeader(fields);
    writer
        .writeUInt(0)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(spent.transactionId())
        .writeUInt(spent.index());
    writer
        .writeUInt(1)
        .writeArrayHeader(1)
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(outputAddress)
        .writeUInt(1)
        .writeUInt(inputCoin - fee);
    writer.writeUInt(2).writeUInt(fee);
    invalidHereafter.ifPresent(slot -> writer.writeUInt(3).writeUInt(slot));
    if (!collateral.isEmpty()) {
      writer.writeUInt(13).writeArrayHeader(collateral.size());
      for (LedgerDryRun.InputRef input : collateral) {
        writer.writeArrayHeader(2).writeBytes(input.transactionId()).writeUInt(input.index());
      }
    }
    if (!references.isEmpty()) {
      writer.writeUInt(18).writeArrayHeader(references.size());
      for (LedgerDryRun.InputRef input : references) {
        writer.writeArrayHeader(2).writeBytes(input.transactionId()).writeUInt(input.index());
      }
    }
    return writer.toByteArray();
  }

  private static byte[] standalone(byte[] body, byte[] witnesses) {
    return new CborWriter()
        .writeArrayHeader(4)
        .writeEncoded(body)
        .writeEncoded(withSpender(body, witnesses))
        .writeBool(true)
        .writeNull()
        .toByteArray();
  }

  /**
   * {@code witnesses} (a small definite map without key 0) with the fixture spender's vkey witness
   * over {@code body} as key 0, so an input resolved to {@link #BOOTSTRAP_ADDRESS} is witnessed.
   */
  private static byte[] withSpender(byte[] body, byte[] witnesses) {
    int head = witnesses[0] & 0xff;
    if (head < 0xa0 || head > 0xb6) {
      throw new IllegalArgumentException("fixture witness set must be a small definite map");
    }
    WitnessSet.VkeyWitness w =
        com.zw3rk.bean.ledger.conway.MempoolTxs.spender()
            .sign(com.zw3rk.bean.crypto.Blake2b.hash256(body));
    return new CborWriter()
        .writeMapHeader(head - 0xa0 + 1)
        .writeUInt(0)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(w.vkey())
        .writeBytes(w.signature())
        .writeEncoded(Arrays.copyOfRange(witnesses, 1, witnesses.length))
        .toByteArray();
  }

  private static byte[] noWitnesses() {
    return new CborWriter().writeMapHeader(0).toByteArray();
  }

  private static byte[] txOut(long coin) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeBytes(BOOTSTRAP_ADDRESS)
        .writeUInt(coin)
        .toByteArray();
  }

  private static byte[] scriptTxOut(long coin, byte[] scriptHash) {
    byte[] address = new byte[29];
    address[0] = 0x70; // enterprise, script credential
    System.arraycopy(scriptHash, 0, address, 1, scriptHash.length);
    return new CborWriter().writeArrayHeader(2).writeBytes(address).writeUInt(coin).toByteArray();
  }

  private static WitnessSet.PlutusScript v3Script(String source) {
    UplcAst.Program program = UplcParser.toDeBruijn(UplcParser.parse(source));
    return new WitnessSet.PlutusScript(
        WitnessSet.PlutusScript.Language.V3,
        new CborWriter().writeBytes(UplcFlatEncoder.encode(program)).toByteArray());
  }

  private static byte[] witnesses(WitnessSet.PlutusScript script) {
    return new CborWriter()
        .writeMapHeader(2)
        .writeUInt(5)
        .writeMapHeader(1)
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeUInt(0)
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeArrayHeader(2)
        .writeUInt(10_000_000)
        .writeUInt(10_000_000)
        .writeUInt(7)
        .writeArrayHeader(1)
        .writeBytes(script.cbor())
        .toByteArray();
  }

  private static LedgerDryRun.Request request(
      byte[] cbor,
      LedgerDryRun.InputResolver resolver,
      OptionalLong slot,
      LedgerDryRun.ValidationMode mode) {
    return new LedgerDryRun.Request(cbor, resolver, null, -1, null, slot, mode);
  }

  @Test
  void acceptsValidPhaseOneWithoutMutatingTheBase() {
    LedgerDryRun.InputRef spent = input(0x0A);
    Map<LedgerDryRun.InputRef, byte[]> base = new HashMap<>(Map.of(spent, txOut(1_000_000)));
    byte[] tx =
        standalone(
            body(spent, 1_000_000, 0, OptionalLong.empty(), List.of(), List.of()), noWitnesses());

    LedgerDryRun.Outcome outcome =
        LedgerDryRun.validate(
            request(
                tx,
                ref -> Optional.ofNullable(base.get(ref)),
                OptionalLong.empty(),
                LedgerDryRun.ValidationMode.PHASE_ONE));

    assertTrue(outcome.accepted());
    assertEquals(LedgerDryRun.Rejection.NONE, outcome.rejection());
    assertTrue(base.containsKey(spent), "the dry run must not spend from the caller's base");
    assertEquals(1, base.size(), "a produced output must not leak into the caller's base");
    byte[] id = outcome.transactionId();
    id[0] ^= 0x7F;
    assertFalse(Arrays.equals(id, outcome.transactionId()), "outcome owns its transaction id");
  }

  @Test
  void classifiesMissingOrdinaryInputAndPreservesTheStructuredError() {
    LedgerDryRun.InputRef missing = input(0x0B);
    byte[] tx =
        standalone(
            body(missing, 1_000_000, 0, OptionalLong.empty(), List.of(), List.of()), noWitnesses());

    LedgerDryRun.Outcome outcome =
        LedgerDryRun.validate(
            request(
                tx,
                ignored -> Optional.empty(),
                OptionalLong.empty(),
                LedgerDryRun.ValidationMode.PHASE_ONE));

    assertFalse(outcome.accepted());
    assertEquals(LedgerDryRun.Rejection.UNRESOLVED_INPUT, outcome.rejection());
    LedgerDryRun.StructuredFailure failure = outcome.structuredFailure().orElseThrow();
    assertEquals(LedgerDryRun.Rejection.UNRESOLVED_INPUT, failure.code());
    byte[] wire = failure.hardForkApplyTxErrCbor().orElseThrow();
    assertInstanceOf(
        ConwayApplyTxErr.BadInputsUtxo.class,
        HardForkApplyTxErrCodec.decodeFirst(wire).orElseThrow());
    wire[0] ^= 0x7F;
    assertFalse(
        Arrays.equals(wire, failure.hardForkApplyTxErrCbor().orElseThrow()),
        "the structured failure owns its HardForkApplyTxErr bytes");
    assertTrue(outcome.reason().contains("input not found in UTxO"));
  }

  @Test
  void mapsMalformedStandaloneCborToAStableOutcome() {
    LedgerDryRun.Outcome outcome =
        LedgerDryRun.validate(
            request(
                new byte[] {0x18, 0x2A},
                ignored -> Optional.empty(),
                OptionalLong.empty(),
                LedgerDryRun.ValidationMode.PHASE_ONE_AND_SCRIPTS));

    assertFalse(outcome.accepted());
    assertEquals(LedgerDryRun.Rejection.MALFORMED_TRANSACTION, outcome.rejection());
    assertArrayEquals(new byte[0], outcome.transactionId());
    assertTrue(outcome.reason().startsWith("malformed transaction:"));
    LedgerDryRun.StructuredFailure failure = outcome.structuredFailure().orElseThrow();
    assertEquals(LedgerDryRun.Rejection.MALFORMED_TRANSACTION, failure.code());
    assertTrue(failure.hardForkApplyTxErrCbor().isEmpty());
  }

  @Test
  void rejectsNonConwayAndOverdeclaredStandaloneEnvelopesBeforeDecode() {
    LedgerDryRun.InputRef spent = input(0x45);
    byte[] body = body(spent, 1_000_000, 0, OptionalLong.empty(), List.of(), List.of());
    byte[] witnesses = noWitnesses();
    byte[] dijkstra =
        new CborWriter()
            .writeArrayHeader(3)
            .writeEncoded(body)
            .writeEncoded(witnesses)
            .writeNull()
            .toByteArray();
    byte[] conway = standalone(body, witnesses);
    byte[] overdeclared = conway.clone();
    overdeclared[0] = (byte) 0x85;

    for (byte[] malformed : List.of(dijkstra, overdeclared)) {
      LedgerDryRun.Outcome outcome =
          LedgerDryRun.validate(
              request(
                  malformed,
                  ignored -> Optional.empty(),
                  OptionalLong.empty(),
                  LedgerDryRun.ValidationMode.PHASE_ONE));
      assertEquals(LedgerDryRun.Rejection.MALFORMED_TRANSACTION, outcome.rejection());
    }
  }

  @Test
  void phaseOneDefersButScriptModeRejectsAFailingPlutusScript() {
    LedgerDryRun.InputRef spent = input(0x0C);
    WitnessSet.PlutusScript failing = v3Script("(program 1.0.0 (lam ctx (error)))");
    byte[] scriptLocked = scriptTxOut(1_000_000, failing.scriptHash());
    // AR2-02: a redeemers-bearing tx must pledge collateral, so the fixture pledges a vkey-locked
    // entry. Without it the transaction is one no stock node would admit, and this test would be
    // measuring that instead of the phase-one/phase-two split it is about.
    LedgerDryRun.InputRef collateral = input(0x0D);
    byte[] tx =
        standalone(
            body(
                spent,
                1_000_000,
                0,
                OptionalLong.empty(),
                List.of(collateral),
                List.of(),
                SHELLEY_OUTPUT_ADDRESS),
            witnesses(failing));
    LedgerDryRun.InputResolver resolver =
        ref ->
            ref.equals(spent)
                ? Optional.of(scriptLocked)
                : ref.equals(collateral) ? Optional.of(txOut(5_000_000)) : Optional.empty();

    LedgerDryRun.Outcome phaseOne =
        LedgerDryRun.validate(
            request(tx, resolver, OptionalLong.empty(), LedgerDryRun.ValidationMode.PHASE_ONE));
    LedgerDryRun.Outcome scripts =
        LedgerDryRun.validate(
            request(
                tx,
                resolver,
                OptionalLong.empty(),
                LedgerDryRun.ValidationMode.PHASE_ONE_AND_SCRIPTS));

    assertTrue(phaseOne.accepted(), "phase-one-only callers explicitly defer Plutus");
    assertFalse(scripts.accepted());
    assertEquals(LedgerDryRun.Rejection.PHASE_TWO, scripts.rejection());
    assertTrue(scripts.reason().startsWith("phase-2 script failure:"));
  }

  @Test
  void scriptModeEvaluatesAgainstThePreSpendView() {
    LedgerDryRun.InputRef spent = input(0x0E);
    WitnessSet.PlutusScript passing = v3Script("(program 1.0.0 (lam ctx (con unit ())))");
    byte[] scriptLocked = scriptTxOut(1_000_000, passing.scriptHash());
    // AR2-02: see phaseOneDefersButScriptModeRejectsAFailingPlutusScript — a redeemers-bearing tx
    // must pledge collateral for any stock node to admit it.
    LedgerDryRun.InputRef collateral = input(0x0F);
    byte[] tx =
        standalone(
            body(
                spent,
                1_000_000,
                0,
                OptionalLong.empty(),
                List.of(collateral),
                List.of(),
                SHELLEY_OUTPUT_ADDRESS),
            witnesses(passing));

    LedgerDryRun.Outcome outcome =
        LedgerDryRun.validate(
            request(
                tx,
                ref ->
                    ref.equals(spent)
                        ? Optional.of(scriptLocked)
                        : ref.equals(collateral) ? Optional.of(txOut(5_000_000)) : Optional.empty(),
                OptionalLong.empty(),
                LedgerDryRun.ValidationMode.PHASE_ONE_AND_SCRIPTS));

    assertTrue(
        outcome.accepted(),
        "phase two must still resolve the script-locked input after phase one spent its overlay");
  }

  @Test
  void validatesTheIntervalOnlyWhenAValidationSlotIsPresent() {
    LedgerDryRun.InputRef spent = input(0x0D);
    byte[] funding = txOut(1_000_000);
    byte[] tx =
        standalone(
            body(spent, 1_000_000, 0, OptionalLong.of(50), List.of(), List.of()), noWitnesses());
    LedgerDryRun.InputResolver resolver =
        ref -> ref.equals(spent) ? Optional.of(funding) : Optional.empty();

    assertTrue(
        LedgerDryRun.validate(
                request(tx, resolver, OptionalLong.empty(), LedgerDryRun.ValidationMode.PHASE_ONE))
            .accepted(),
        "a caller with no at-tip slot must preserve its prior skip");
    LedgerDryRun.Outcome expired =
        LedgerDryRun.validate(
            request(tx, resolver, OptionalLong.of(100), LedgerDryRun.ValidationMode.PHASE_ONE));
    assertEquals(LedgerDryRun.Rejection.PHASE_ONE, expired.rejection());
    assertTrue(expired.reason().contains("expired"));
  }

  @Test
  void resolvesOrdinaryCollateralAndReferenceInputsButClassifiesOnlyOrdinaryLag() {
    LedgerDryRun.InputRef spent = input(0x11);
    LedgerDryRun.InputRef collateral = input(0x12);
    LedgerDryRun.InputRef reference = input(0x13);
    Map<LedgerDryRun.InputRef, byte[]> base =
        Map.of(spent, txOut(1_000_000), collateral, txOut(500_000), reference, txOut(2_000_000));
    List<LedgerDryRun.InputRef> resolved = new ArrayList<>();
    byte[] tx =
        standalone(
            body(
                spent, 1_000_000, 0, OptionalLong.empty(), List.of(collateral), List.of(reference)),
            noWitnesses());

    LedgerDryRun.Outcome outcome =
        LedgerDryRun.validate(
            request(
                tx,
                ref -> {
                  resolved.add(ref);
                  return Optional.ofNullable(base.get(ref));
                },
                OptionalLong.empty(),
                LedgerDryRun.ValidationMode.PHASE_ONE));

    assertTrue(outcome.accepted());
    assertEquals(List.of(spent, collateral, reference), resolved);
  }

  @Test
  void missingCollateralOrReferenceNeverProducesScriptValidationSuccess() {
    LedgerDryRun.InputRef spent = input(0x11);
    LedgerDryRun.InputRef collateral = input(0x12);
    LedgerDryRun.InputRef reference = input(0x13);
    Map<LedgerDryRun.InputRef, byte[]> base =
        new HashMap<>(
            Map.of(
                spent, txOut(1_000_000), collateral, txOut(500_000), reference, txOut(2_000_000)));
    byte[] tx =
        standalone(
            body(
                spent, 1_000_000, 0, OptionalLong.empty(), List.of(collateral), List.of(reference)),
            noWitnesses());
    assertTrue(
        LedgerDryRun.validate(
                request(
                    tx,
                    ref -> Optional.ofNullable(base.get(ref)),
                    OptionalLong.empty(),
                    LedgerDryRun.ValidationMode.PHASE_ONE_AND_SCRIPTS))
            .accepted());
    for (LedgerDryRun.InputRef missing : List.of(collateral, reference)) {
      Map<LedgerDryRun.InputRef, byte[]> incomplete = new HashMap<>(base);
      incomplete.remove(missing);
      LedgerDryRun.Outcome result =
          LedgerDryRun.validate(
              request(
                  tx,
                  ref -> Optional.ofNullable(incomplete.get(ref)),
                  OptionalLong.empty(),
                  LedgerDryRun.ValidationMode.PHASE_ONE_AND_SCRIPTS));
      assertEquals(LedgerDryRun.Rejection.PHASE_ONE, result.rejection(), result.reason());
    }
  }

  @Test
  void isStatelessUnderConcurrencyAndContainsResolverFailures() throws Exception {
    LedgerDryRun.InputRef spent = input(0x21);
    byte[] funding = txOut(1_000_000);
    byte[] tx =
        standalone(
            body(spent, 1_000_000, 0, OptionalLong.empty(), List.of(), List.of()), noWitnesses());
    LedgerDryRun.Request concurrent =
        request(
            tx,
            ref -> ref.equals(spent) ? Optional.of(funding) : Optional.empty(),
            OptionalLong.empty(),
            LedgerDryRun.ValidationMode.PHASE_ONE);

    try (var executor = Executors.newFixedThreadPool(8)) {
      List<java.util.concurrent.Future<LedgerDryRun.Outcome>> futures = new ArrayList<>();
      for (int i = 0; i < 64; i++) {
        futures.add(executor.submit(() -> LedgerDryRun.validate(concurrent)));
      }
      executor.shutdown();
      assertTrue(executor.awaitTermination(10, TimeUnit.SECONDS));
      for (var future : futures) {
        assertTrue(future.get().accepted());
      }
    }

    LedgerDryRun.Outcome internal =
        LedgerDryRun.validate(
            request(
                tx,
                ignored -> {
                  throw new IllegalStateException("resolver offline");
                },
                OptionalLong.empty(),
                LedgerDryRun.ValidationMode.PHASE_ONE_AND_SCRIPTS));
    assertFalse(internal.accepted());
    assertEquals(LedgerDryRun.Rejection.INTERNAL_ERROR, internal.rejection());
    assertEquals("internal validation error: resolver offline", internal.reason());
  }

  @Test
  void requestOwnsRawTransactionAndProtocolParameterBytes() {
    LedgerDryRun.InputRef spent = input(0x31);
    byte[] tx =
        standalone(
            body(spent, 1_000_000, 0, OptionalLong.empty(), List.of(), List.of()), noWitnesses());
    byte[] expectedTx = tx.clone();
    byte[] protocolParams = new CborWriter().writeArrayHeader(0).toByteArray();
    byte[] expectedProtocolParams = protocolParams.clone();
    LedgerDryRun.SlotClock clock = new LedgerDryRun.SlotClock(10, 20, 30, 40);
    LedgerDryRun.Request request =
        new LedgerDryRun.Request(
            tx,
            ignored -> Optional.empty(),
            protocolParams,
            -1,
            clock,
            OptionalLong.empty(),
            LedgerDryRun.ValidationMode.PHASE_ONE);

    tx[0] ^= 0x7F;
    protocolParams[0] ^= 0x7F;
    assertArrayEquals(expectedTx, request.transactionCbor());
    assertArrayEquals(expectedProtocolParams, request.protocolParamsCbor());
    request.transactionCbor()[0] ^= 0x7F;
    request.protocolParamsCbor()[0] ^= 0x7F;
    assertArrayEquals(expectedTx, request.transactionCbor());
    assertArrayEquals(expectedProtocolParams, request.protocolParamsCbor());
    assertEquals(clock, request.slotClock());
  }

  @Test
  void malformedResolverOutputIsContainedAtTheFacade() {
    LedgerDryRun.InputRef spent = input(0x32);
    byte[] mutableOutput = txOut(1_000_000);
    byte[] tx =
        standalone(
            body(spent, 1_000_000, 0, OptionalLong.empty(), List.of(), List.of()), noWitnesses());

    LedgerDryRun.Outcome outcome =
        LedgerDryRun.validate(
            request(
                tx,
                ref -> {
                  byte[] returned = mutableOutput;
                  mutableOutput[0] = (byte) 0xFF;
                  return Optional.of(returned);
                },
                OptionalLong.empty(),
                LedgerDryRun.ValidationMode.PHASE_ONE));

    assertFalse(outcome.accepted(), "a malformed resolver value must be contained");
    assertEquals(LedgerDryRun.Rejection.INTERNAL_ERROR, outcome.rejection());
  }

  @Test
  void publicApiContainsOnlyFacadeOwnedAndJdkTypes() {
    for (Class<?> type : allFacadeTypes()) {
      for (Constructor<?> constructor : type.getDeclaredConstructors()) {
        if (Modifier.isPublic(constructor.getModifiers())) {
          for (Type parameter : constructor.getGenericParameterTypes()) {
            assertPublicBoundaryType(parameter);
          }
        }
      }
      for (Method method : type.getDeclaredMethods()) {
        if (Modifier.isPublic(method.getModifiers())) {
          assertPublicBoundaryType(method.getGenericReturnType());
          for (Type parameter : method.getGenericParameterTypes()) {
            assertPublicBoundaryType(parameter);
          }
        }
      }
      for (Field field : type.getDeclaredFields()) {
        if (Modifier.isPublic(field.getModifiers())) {
          assertPublicBoundaryType(field.getGenericType());
        }
      }
    }
  }

  private static List<Class<?>> allFacadeTypes() {
    List<Class<?>> types = new ArrayList<>();
    types.add(LedgerDryRun.class);
    types.addAll(List.of(LedgerDryRun.class.getDeclaredClasses()));
    return types;
  }

  private static void assertPublicBoundaryType(Type type) {
    if (type instanceof Class<?> cls) {
      while (cls.isArray()) {
        cls = cls.getComponentType();
      }
      String packageName = cls.getPackageName();
      assertTrue(
          cls.isPrimitive()
              || packageName.startsWith("java.")
              || packageName.equals("com.zw3rk.bean.ledger.conway.api"),
          "implementation type leaked through public API: " + cls.getTypeName());
    } else if (type instanceof ParameterizedType parameterized) {
      assertPublicBoundaryType(parameterized.getRawType());
      for (Type argument : parameterized.getActualTypeArguments()) {
        assertPublicBoundaryType(argument);
      }
    } else if (type instanceof GenericArrayType array) {
      assertPublicBoundaryType(array.getGenericComponentType());
    } else if (type instanceof WildcardType wildcard) {
      for (Type bound : wildcard.getUpperBounds()) {
        assertPublicBoundaryType(bound);
      }
      for (Type bound : wildcard.getLowerBounds()) {
        assertPublicBoundaryType(bound);
      }
    } else {
      throw new AssertionError("unexpected public API type: " + type);
    }
  }
}
