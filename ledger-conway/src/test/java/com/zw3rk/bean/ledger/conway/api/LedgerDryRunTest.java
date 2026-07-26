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
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import com.zw3rk.bean.plutus.uplc.UplcAst;
import com.zw3rk.bean.plutus.uplc.UplcFlatEncoder;
import com.zw3rk.bean.plutus.uplc.UplcParser;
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

  private static final byte[] ADDRESS = filled(29, 0x10);

  private static byte[] filled(int size, int value) {
    byte[] bytes = new byte[size];
    Arrays.fill(bytes, (byte) value);
    return bytes;
  }

  private static LedgerDryRun.InputRef input(int marker) {
    return new LedgerDryRun.InputRef(filled(32, marker), 0);
  }

  private static byte[] body(
      LedgerDryRun.InputRef spent,
      long inputCoin,
      long fee,
      OptionalLong invalidHereafter,
      List<LedgerDryRun.InputRef> collateral,
      List<LedgerDryRun.InputRef> references) {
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
        .writeBytes(ADDRESS)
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
        .writeEncoded(witnesses)
        .writeBool(true)
        .writeNull()
        .toByteArray();
  }

  private static byte[] noWitnesses() {
    return new CborWriter().writeMapHeader(0).toByteArray();
  }

  private static WitnessSet.PlutusScript v3Script(String source) {
    UplcAst.Program program = UplcParser.toDeBruijn(UplcParser.parse(source));
    return new WitnessSet.PlutusScript(
        WitnessSet.PlutusScript.Language.V3, UplcFlatEncoder.encode(program));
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
    Map<LedgerDryRun.InputRef, UtxoEntry> base =
        new HashMap<>(Map.of(spent, UtxoEntry.ofCoin(1_000_000)));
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
    assertInstanceOf(ConwayApplyTxErr.BadInputsUtxo.class, outcome.structuredError().orElseThrow());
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
                LedgerDryRun.ValidationMode.FULL));

    assertFalse(outcome.accepted());
    assertEquals(LedgerDryRun.Rejection.MALFORMED_TRANSACTION, outcome.rejection());
    assertArrayEquals(new byte[0], outcome.transactionId());
    assertTrue(outcome.reason().startsWith("malformed transaction:"));
    assertTrue(outcome.structuredError().isEmpty());
  }

  @Test
  void phaseOneDefersButFullModeRejectsAFailingPlutusScript() {
    LedgerDryRun.InputRef spent = input(0x0C);
    WitnessSet.PlutusScript failing = v3Script("(program 1.0.0 (lam ctx (error)))");
    UtxoEntry scriptLocked =
        new UtxoEntry(1_000_000, Credential.scriptHash(failing.scriptHash()), MultiAsset.EMPTY);
    byte[] tx =
        standalone(
            body(spent, 1_000_000, 0, OptionalLong.empty(), List.of(), List.of()),
            witnesses(failing));
    LedgerDryRun.InputResolver resolver =
        ref -> ref.equals(spent) ? Optional.of(scriptLocked) : Optional.empty();

    LedgerDryRun.Outcome phaseOne =
        LedgerDryRun.validate(
            request(tx, resolver, OptionalLong.empty(), LedgerDryRun.ValidationMode.PHASE_ONE));
    LedgerDryRun.Outcome full =
        LedgerDryRun.validate(
            request(tx, resolver, OptionalLong.empty(), LedgerDryRun.ValidationMode.FULL));

    assertTrue(phaseOne.accepted(), "phase-one-only callers explicitly defer Plutus");
    assertFalse(full.accepted());
    assertEquals(LedgerDryRun.Rejection.PHASE_TWO, full.rejection());
    assertTrue(full.reason().startsWith("phase-2 script failure:"));
  }

  @Test
  void fullModeEvaluatesAgainstThePreSpendView() {
    LedgerDryRun.InputRef spent = input(0x0E);
    WitnessSet.PlutusScript passing = v3Script("(program 1.0.0 (lam ctx (con unit ())))");
    UtxoEntry scriptLocked =
        new UtxoEntry(1_000_000, Credential.scriptHash(passing.scriptHash()), MultiAsset.EMPTY);
    byte[] tx =
        standalone(
            body(spent, 1_000_000, 0, OptionalLong.empty(), List.of(), List.of()),
            witnesses(passing));

    LedgerDryRun.Outcome outcome =
        LedgerDryRun.validate(
            request(
                tx,
                ref -> ref.equals(spent) ? Optional.of(scriptLocked) : Optional.empty(),
                OptionalLong.empty(),
                LedgerDryRun.ValidationMode.FULL));

    assertTrue(
        outcome.accepted(),
        "phase two must still resolve the script-locked input after phase one spent its overlay");
  }

  @Test
  void validatesTheIntervalOnlyWhenAValidationSlotIsPresent() {
    LedgerDryRun.InputRef spent = input(0x0D);
    UtxoEntry funding = UtxoEntry.ofCoin(1_000_000);
    byte[] tx =
        standalone(
            body(spent, 1_000_000, 0, OptionalLong.of(50), List.of(), List.of()), noWitnesses());
    LedgerDryRun.InputResolver resolver =
        ref -> ref.equals(spent) ? Optional.of(funding) : Optional.empty();

    assertTrue(
        LedgerDryRun.validate(
                request(tx, resolver, OptionalLong.empty(), LedgerDryRun.ValidationMode.PHASE_ONE))
            .accepted(),
        "bean-index has no at-tip slot and must preserve its prior skip");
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
    Map<LedgerDryRun.InputRef, UtxoEntry> base =
        Map.of(
            spent,
            UtxoEntry.ofCoin(1_000_000),
            collateral,
            UtxoEntry.ofCoin(500_000),
            reference,
            UtxoEntry.ofCoin(2_000_000));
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
  void isStatelessUnderConcurrencyAndContainsResolverFailures() throws Exception {
    LedgerDryRun.InputRef spent = input(0x21);
    UtxoEntry funding = UtxoEntry.ofCoin(1_000_000);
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
                LedgerDryRun.ValidationMode.FULL));
    assertFalse(internal.accepted());
    assertEquals(LedgerDryRun.Rejection.INTERNAL_ERROR, internal.rejection());
    assertEquals("internal validation error: resolver offline", internal.reason());
  }
}
