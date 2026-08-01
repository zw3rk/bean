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
package com.zw3rk.bean.sentry.validator;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.api.LedgerDryRun;
import com.zw3rk.bean.ledger.conway.api.LedgerTransactionProjection;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import java.io.IOException;
import java.nio.file.Path;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The phase-1 dry-run validator (#74): an unresolved-input tx rejects at the tip, the verdict
 * carries the tip + pparams hash it was judged under, and — the quarantine invariant — validation
 * never mutates the live UTxO. The <em>accept</em> side (a settled, network-accepted tx must
 * accept) is the #76 cross-check oracle's gate (it needs real predecessor UTxO), per the
 * synthesize-soaks principle.
 */
final class DryRunValidatorTest {

  private static final byte[] PP_RAW = protocolParamsCbor();

  private static byte[] protocolParamsCbor() {
    CborWriter writer = new CborWriter().writeArrayHeader(15);
    long[] fields = {44, 155_381, 0, 16_384, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0};
    for (long field : fields) {
      writer.writeUInt(field);
    }
    return writer.toByteArray();
  }

  /** A captured tx (exact standalone bytes) from the first tx of a real Conway block. */
  private static CapturedTxFeed.CapturedTx capturedTx() throws IOException {
    byte[] raw;
    try (var in =
        DryRunValidatorTest.class.getResourceAsStream("/block/preview-conway-block-txs.cbor")) {
      raw = in.readAllBytes();
    }
    LedgerTransactionProjection.TransactionView projected =
        LedgerTransactionProjection.fromBlockSegments(BlockView.decode(raw).bodySegments()).get(0);
    return new CapturedTxFeed.CapturedTx(
        "preview", HexFormat.of().formatHex(projected.txId()), projected.standaloneCbor());
  }

  private static byte[] block() throws IOException {
    try (var in =
        DryRunValidatorTest.class.getResourceAsStream("/block/preview-conway-block-txs.cbor")) {
      return in.readAllBytes();
    }
  }

  @Test
  void settledFlagIsTrueAtBaseAndFalseAtAVolatileTip(@TempDir Path dir) throws Exception {
    CapturedTxFeed.CapturedTx captured = capturedTx();
    LedgerStatePoint base = new LedgerStatePoint(5, new byte[32]);
    try (LiveLedgerState state =
        ValidatorTestState.at(
            dir.resolve("utxo"), PP_RAW, base, LiveLedgerState.SECURITY_PARAM_K)) {
      assertTrue(
          new DryRunValidator(0).validate(captured, state).settled(),
          "at the snapshot base the tip is settled (reorg-proof)");
      state.applyBlock(block()); // advance the tip past base → volatile
      assertFalse(
          new DryRunValidator(0).validate(captured, state).settled(),
          "a verdict at a volatile (within-k) tip is not settled");
    }
  }

  @Test
  void rejectsWhenInputsDoNotResolveAtTheTip(@TempDir Path dir) throws Exception {
    CapturedTxFeed.CapturedTx captured = capturedTx();
    try (LiveLedgerState state = ValidatorTestState.empty(dir.resolve("utxo"), PP_RAW)) {
      DryRunValidator.Verdict v = new DryRunValidator(0).validate(captured, state);
      assertEquals(DryRunValidator.Result.REJECT, v.result(), "no inputs resolve ⇒ reject at tip");
      assertFalse(v.rejectReason().isBlank(), "a reject must carry a reason");
      assertEquals(
          DryRunValidator.REJECT_UNRESOLVED_INPUT,
          v.rejectClass(),
          "an unresolved input is a transient (UTxO-lag) class, not genuine (§6)");
      assertEquals("preview", v.network());
      assertEquals(captured.txId(), v.txId());
      assertEquals(state.protocolParamsHash(), v.protocolParamsHash());
    }
  }

  @Test
  void rejectClassIsGenuineWhenAllInputsResolveButARuleFails(@TempDir Path dir) throws Exception {
    // Seed the input so it resolves, then spend it with output > input (value-conservation fails).
    // All inputs resolved + a rule violation ⇒ genuine reject (the real adversarial finding, §6).
    byte[] bootstrapAddr = new byte[29];
    java.util.Arrays.fill(bootstrapAddr, (byte) 0x80);
    byte[] inTxId = new byte[32];
    inTxId[0] = (byte) 0x55;
    byte[] seedOut =
        new com.zw3rk.bean.cbor.CborWriter()
            .writeArrayHeader(2)
            .writeBytes(bootstrapAddr)
            .writeUInt(1_000_000)
            .toByteArray();
    CborWriter w = new CborWriter();
    w.writeMapHeader(3);
    w.writeUInt(0).writeArrayHeader(1).writeArrayHeader(2).writeBytes(inTxId).writeUInt(0);
    w.writeUInt(1)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(bootstrapAddr)
        .writeUInt(2_000_000);
    w.writeUInt(2).writeUInt(0);
    byte[] body = w.toByteArray();
    byte[] standalone = standalone(body);
    LedgerTransactionProjection.TransactionView projected =
        LedgerTransactionProjection.fromStandalone(standalone);
    var captured =
        new CapturedTxFeed.CapturedTx(
            "preview", HexFormat.of().formatHex(projected.txId()), standalone);

    try (LiveLedgerState state =
        ValidatorTestState.seeded(
            dir.resolve("utxo"),
            PP_RAW,
            new LedgerStatePoint(10, new byte[32]),
            java.util.List.of(ValidatorTestState.output(inTxId, 0, seedOut)))) {
      DryRunValidator.Verdict v = new DryRunValidator(0).validate(captured, state);
      assertEquals(DryRunValidator.Result.REJECT, v.result(), "1M in, 2M out ⇒ conservation fails");
      assertEquals(
          DryRunValidator.REJECT_GENUINE,
          v.rejectClass(),
          "all inputs resolved + rule fail ⇒ genuine");
    }
  }

  /**
   * Wrap a tx body in the standalone {@code [body, wits, valid, aux]} envelope (empty witnesses).
   */
  private static byte[] standalone(byte[] body) {
    return new CborWriter()
        .writeArrayHeader(4)
        .writeEncoded(body)
        .writeMapHeader(0) // empty witness_set (a Conway witness set is a map)
        .writeBool(true)
        .writeNull()
        .toByteArray();
  }

  @Test
  void verdictCarriesTheTipItWasJudgedAt(@TempDir Path dir) throws Exception {
    CapturedTxFeed.CapturedTx captured = capturedTx();
    byte[] tipHash = new byte[32];
    tipHash[0] = (byte) 0xC0;
    LedgerStatePoint tip = new LedgerStatePoint(987_654L, tipHash);
    try (LiveLedgerState state =
        ValidatorTestState.at(dir.resolve("utxo"), PP_RAW, tip, LiveLedgerState.SECURITY_PARAM_K)) {
      DryRunValidator.Verdict v = new DryRunValidator(0).validate(captured, state);
      assertEquals(987_654L, v.tipSlot(), "the verdict is relative to the live tip's slot");
      assertEquals(HexFormat.of().formatHex(tipHash), v.tipHash());
      assertEquals(state.protocolParamsHash(), v.protocolParamsHash());
    }
  }

  @Test
  void validationDoesNotMutateTheLiveUtxo(@TempDir Path dir) throws Exception {
    CapturedTxFeed.CapturedTx captured = capturedTx();
    LedgerTransactionProjection.TransactionView projected =
        LedgerTransactionProjection.fromStandalone(captured.standaloneCbor());
    LedgerTransactionProjection.Input input = projected.inputs().get(0);
    // Seed exactly the first input as a known unspent output (a real Conway TxOut from the tx).
    byte[] aTxOut = ConwayTx.rawOutputs(projected.components().bodyCbor()).get(0);

    LedgerStatePoint tip = new LedgerStatePoint(100L, new byte[32]);
    try (LiveLedgerState state =
        ValidatorTestState.seeded(
            dir.resolve("utxo"),
            PP_RAW,
            tip,
            java.util.List.of(ValidatorTestState.output(input.txId(), input.index(), aTxOut)))) {
      assertTrue(
          state.resolve(input.txId(), input.index()).isPresent(),
          "seeded input present before validation");

      new DryRunValidator(0).validate(captured, state); // accept or reject — must not mutate

      assertTrue(
          state.resolve(input.txId(), input.index()).isPresent(),
          "the live UTxO is read-only — validation must never spend a live output (quarantine)");
      assertEquals(100L, state.tip().orElseThrow().slot(), "the live tip must not move");
    }
  }

  @Test
  void mapsMalformedAndInternalFacadeOutcomesToNonGenuineClasses(@TempDir Path dir)
      throws Exception {
    CapturedTxFeed.CapturedTx malformed =
        new CapturedTxFeed.CapturedTx("preview", "captured-id", new byte[] {0x01});
    try (LiveLedgerState state = ValidatorTestState.empty(dir.resolve("malformed"), PP_RAW)) {
      DryRunValidator.Verdict verdict = new DryRunValidator(0).validate(malformed, state);
      assertEquals(DryRunValidator.Result.REJECT, verdict.result());
      assertEquals(DryRunValidator.REJECT_MALFORMED_TRANSACTION, verdict.rejectClass());
      assertNotEquals(DryRunValidator.REJECT_GENUINE, verdict.rejectClass());
    }

    CapturedTxFeed.CapturedTx captured = capturedTx();
    try (LiveLedgerState state =
        ValidatorTestState.at(
            dir.resolve("internal"),
            new byte[] {0x01},
            new LedgerStatePoint(7, new byte[32]),
            LiveLedgerState.SECURITY_PARAM_K)) {
      DryRunValidator.Verdict verdict = new DryRunValidator(0).validate(captured, state);
      assertEquals(DryRunValidator.Result.REJECT, verdict.result());
      assertEquals(DryRunValidator.REJECT_INTERNAL_ERROR, verdict.rejectClass());
      assertTrue(verdict.settled(), "the base-point verdict is settled");
      assertNotEquals(
          DryRunValidator.REJECT_GENUINE,
          verdict.rejectClass(),
          "an internal failure must never enter settled-genuine alerting");
    }
  }

  @Test
  void acceptsTheFacadeOwnedSlotClock(@TempDir Path dir) throws Exception {
    LedgerDryRun.SlotClock clock = new LedgerDryRun.SlotClock(0, 100, 20_000, 1_000);
    try (LiveLedgerState state = ValidatorTestState.empty(dir.resolve("utxo"), PP_RAW)) {
      DryRunValidator.Verdict verdict = new DryRunValidator(0, clock).validate(capturedTx(), state);
      assertEquals(DryRunValidator.REJECT_UNRESOLVED_INPUT, verdict.rejectClass());
    }
  }
}
