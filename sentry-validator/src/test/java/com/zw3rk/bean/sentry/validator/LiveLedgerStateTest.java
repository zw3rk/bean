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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.api.LedgerDryRun;
import com.zw3rk.bean.ledger.conway.api.LedgerIndexingProjection;
import com.zw3rk.bean.ledger.conway.api.LedgerTransactionProjection;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import java.io.IOException;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The deep validator's live-ledger foundation (#86): resolve over an off-heap UTxO, evolve by a
 * real Conway block (create / spend), idempotency per chain point, and the protocol-params hash.
 * Uses a real captured Preview Conway block as the evolve input so the create/spend paths are
 * exercised against genuine TxOut bytes (not a hand-rolled fixture).
 */
final class LiveLedgerStateTest {

  private static final byte[] PP_RAW = protocolParamsCbor();

  private static byte[] protocolParamsCbor() {
    CborWriter writer = new CborWriter().writeArrayHeader(15);
    long[] fields = {44, 155_381, 0, 16_384, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0};
    for (long field : fields) {
      writer.writeUInt(field);
    }
    return writer.toByteArray();
  }

  private static byte[] block() throws IOException {
    try (var in =
        LiveLedgerStateTest.class.getResourceAsStream("/block/preview-conway-block-txs.cbor")) {
      return in.readAllBytes();
    }
  }

  /** The set of inputs (txidHex#ix) every valid tx in the block spends. */
  private static Set<String> spentInBlock(ConwayBlockBody body) {
    Set<String> spent = new HashSet<>();
    HexFormat hex = HexFormat.of();
    for (ConwayBlockBody.BlockTransaction bt : body.transactions()) {
      if (bt.valid()) {
        for (Transaction.Input in : bt.tx().inputs()) {
          spent.add(hex.formatHex(in.txId()) + "#" + in.index());
        }
      }
    }
    return spent;
  }

  @Test
  void resolvesAnOutputCreatedByAnAppliedBlock(@TempDir Path dir) throws Exception {
    byte[] raw = block();
    BlockView view = BlockView.decode(raw);
    assertTrue(view.isConway(), "fixture must be a Conway block");
    ConwayBlockBody body = ConwayBlockBody.decode(view.bodySegments());
    Set<String> spent = spentInBlock(body);
    HexFormat hex = HexFormat.of();

    try (LiveLedgerState state = ValidatorTestState.empty(dir.resolve("utxo"), PP_RAW)) {
      assertTrue(state.tip().isEmpty(), "no tip before any block is applied");
      state.applyBlock(new LedgerStatePoint(view.header().slot(), view.headerHash()), raw);
      assertEquals(view.header().slot(), state.tip().orElseThrow().slot());

      // Find an output the block creates but does NOT itself re-spend (a surviving UTxO), and
      // assert
      // it resolves to exactly the entry its raw Conway TxOut bytes decode to.
      boolean checkedOne = false;
      for (ConwayBlockBody.BlockTransaction bt : body.transactions()) {
        if (!bt.valid()) {
          continue;
        }
        byte[] txId = ConwayTx.txId(bt.bodyBytes());
        List<byte[]> outs = ConwayTx.rawOutputs(bt.bodyBytes());
        for (int i = 0; i < outs.size(); i++) {
          if (spent.contains(hex.formatHex(txId) + "#" + i)) {
            continue; // spent within the same block — would not survive
          }
          Optional<byte[]> got = state.resolve(txId, i);
          assertTrue(got.isPresent(), "a surviving created output must resolve");
          assertArrayEquals(
              outs.get(i), got.orElseThrow(), "resolved bytes must be the exact created TxOut");
          checkedOne = true;
          break;
        }
        if (checkedOne) {
          break;
        }
      }
      assertTrue(checkedOne, "the fixture block must create at least one surviving output");
    }
  }

  @Test
  void spentInputBecomesUnresolvable(@TempDir Path dir) throws Exception {
    byte[] raw = block();
    BlockView view = BlockView.decode(raw);
    ConwayBlockBody body = ConwayBlockBody.decode(view.bodySegments());

    // A valid tx's first input — the block will spend it.
    Transaction.Input spentInput = null;
    byte[] someTxOut = null;
    for (ConwayBlockBody.BlockTransaction bt : body.transactions()) {
      if (bt.valid() && !bt.tx().inputs().isEmpty()) {
        spentInput = bt.tx().inputs().get(0);
        someTxOut = ConwayTx.rawOutputs(bt.bodyBytes()).get(0); // a real Conway TxOut to seed with
        break;
      }
    }
    assertTrue(
        spentInput != null && someTxOut != null, "fixture must have a valid tx with an input");

    try (LiveLedgerState state =
        ValidatorTestState.seeded(
            dir.resolve("utxo"),
            PP_RAW,
            new LedgerStatePoint(0, new byte[32]),
            List.of(ValidatorTestState.output(spentInput.txId(), spentInput.index(), someTxOut)))) {
      assertTrue(
          state.resolve(spentInput.txId(), spentInput.index()).isPresent(),
          "seeded input resolves before the spend");
      state.applyBlock(new LedgerStatePoint(view.header().slot(), view.headerHash()), raw);
      assertTrue(
          state.resolve(spentInput.txId(), spentInput.index()).isEmpty(),
          "a spent input must not resolve at the new tip");
    }
  }

  @Test
  void absentInputResolvesEmpty(@TempDir Path dir) throws Exception {
    try (LiveLedgerState state = ValidatorTestState.empty(dir.resolve("utxo"), PP_RAW)) {
      byte[] txId = new byte[32];
      txId[0] = (byte) 0xAB;
      assertTrue(state.resolve(txId, 0).isEmpty(), "unknown input resolves empty");
    }
  }

  @Test
  void rawLookupAndProtocolParameterSnapshotOwnTheirBytes(@TempDir Path dir) throws Exception {
    byte[] txId = new byte[32];
    txId[0] = 0x35;
    byte[] txOut =
        new CborWriter()
            .writeArrayHeader(2)
            .writeBytes(new byte[29])
            .writeUInt(1_000_000)
            .toByteArray();
    byte[] expectedTxOut = txOut.clone();
    byte[] suppliedPparams = PP_RAW.clone();
    try (LiveLedgerState state =
        ValidatorTestState.seeded(
            dir.resolve("utxo"),
            suppliedPparams,
            new LedgerStatePoint(0, new byte[32]),
            List.of(ValidatorTestState.output(txId, 2, txOut)))) {
      suppliedPparams[0] ^= 0x7F;
      LedgerDryRun.InputRef input = new LedgerDryRun.InputRef(txId, 2);
      byte[] raw = state.resolveRaw(input).orElseThrow();
      assertArrayEquals(expectedTxOut, raw);
      raw[0] ^= 0x7F;
      assertArrayEquals(
          expectedTxOut, state.resolveRaw(input).orElseThrow(), "raw TxOut lookup must copy");

      LiveLedgerState.ProtocolParamsSnapshot snapshot = state.protocolParamsSnapshot();
      assertArrayEquals(PP_RAW, snapshot.cbor());
      assertEquals(
          HexFormat.of().formatHex(Blake2b.hash256(snapshot.cbor())),
          snapshot.hash(),
          "the raw bytes and hash must come from one paired snapshot");
      snapshot.cbor()[0] ^= 0x7F;
      assertArrayEquals(
          PP_RAW,
          state.protocolParamsSnapshot().cbor(),
          "the active protocol-parameter CBOR must be retained and copied");
    }
  }

  @Test
  void repinUpdatesProtocolParamsAndHash(@TempDir Path dir) throws Exception {
    byte[] raw2 = PP_RAW.clone();
    raw2[raw2.length - 1] = 1;
    try (LiveLedgerState state = ValidatorTestState.empty(dir.resolve("utxo"), PP_RAW)) {
      String before = state.protocolParamsHash();
      state.repin(raw2); // a governance ParameterChange re-pins the exact bytes
      raw2[0] ^= 0x7F;
      assertNotEquals(before, state.protocolParamsHash(), "the verdict's pparams hash follows");
      assertEquals(
          state.protocolParamsSnapshot().hash(),
          state.protocolParamsHash(),
          "raw CBOR and hash are swapped as one snapshot");
      assertEquals(
          HexFormat.of().formatHex(Blake2b.hash256(state.protocolParamsSnapshot().cbor())),
          state.protocolParamsHash(),
          "the hash is Blake2b-256 of the retained new pparams CBOR");
    }
  }

  @Test
  void applyIsIdempotentPerChainPoint(@TempDir Path dir) throws Exception {
    byte[] raw = block();
    BlockView view = BlockView.decode(raw);
    long slot = view.header().slot();

    try (LiveLedgerState state = ValidatorTestState.empty(dir.resolve("utxo"), PP_RAW)) {
      state.applyBlock(new LedgerStatePoint(slot, view.headerHash()), raw);
      assertEquals(slot, state.tip().orElseThrow().slot());

      // Re-delivering the same point, and an earlier point, are both no-ops (the tip does not move
      // and nothing is double-applied — a re-apply would otherwise re-spend/re-create).
      state.applyBlock(new LedgerStatePoint(slot, view.headerHash()), raw);
      state.applyBlock(new LedgerStatePoint(slot - 1, view.headerHash()), raw);
      assertEquals(slot, state.tip().orElseThrow().slot(), "tip must not regress on re-delivery");
    }
  }

  @Test
  void protocolParamsHashIsStableAndContentAddressed(@TempDir Path dir) throws Exception {
    try (LiveLedgerState a = ValidatorTestState.empty(dir.resolve("a"), PP_RAW);
        LiveLedgerState b = ValidatorTestState.empty(dir.resolve("b"), new byte[] {9, 9, 9})) {
      String expected = HexFormat.of().formatHex(Blake2b.hash256(PP_RAW));
      assertEquals(expected, a.protocolParamsHash(), "hash is Blake2b-256 of the pparams CBOR");
      assertEquals(a.protocolParamsHash(), a.protocolParamsHash(), "hash is stable");
      assertNotEquals(
          a.protocolParamsHash(), b.protocolParamsHash(), "different pparams ⇒ different hash");
    }
  }

  @Test
  void missingExactConwayOutputCborFailsClosed(@TempDir Path dir) throws Exception {
    LedgerIndexingProjection.IndexingView semanticOnly =
        LedgerIndexingProjection.historicalValueOnly(
            filled(0x44),
            List.of(),
            List.of(
                new LedgerTransactionProjection.Output(
                    new byte[29], new LedgerTransactionProjection.Value(1, List.of()))));
    try (LiveLedgerState state = ValidatorTestState.empty(dir.resolve("utxo"), PP_RAW)) {
      assertThrows(
          IllegalArgumentException.class,
          () ->
              state.applyProjectedBlock(
                  new LedgerStatePoint(1, filled(0x55)), List.of(semanticOnly)));
      assertTrue(state.tip().isEmpty(), "a missing exact output must not advance the tip");
    }
  }

  @Test
  void sameBlockCreateThenSpendCancelsFromTheNetDelta(@TempDir Path dir) throws Exception {
    byte[] firstBody = transactionBody(List.of(), 1_000_000);
    LedgerIndexingProjection.IndexingView first = projection(firstBody, true);
    byte[] secondBody =
        transactionBody(
            List.of(new LedgerTransactionProjection.Input(first.transaction().txId(), 0)), 900_000);
    LedgerIndexingProjection.IndexingView second = projection(secondBody, true);

    try (LiveLedgerState state = ValidatorTestState.empty(dir.resolve("utxo"), PP_RAW)) {
      state.applyProjectedBlock(new LedgerStatePoint(1, filled(0x66)), List.of(first, second));
      assertTrue(
          state.resolve(first.transaction().txId(), 0).isEmpty(),
          "an output spent later in its own block must not enter the store");
      assertArrayEquals(
          second.effects().createdOutputs().getFirst().output().exactCbor(),
          state.resolve(second.transaction().txId(), 0).orElseThrow());
    }
  }

  @Test
  void phaseTwoInvalidProjectionAppliesOnlyCollateralEffects(@TempDir Path dir) throws Exception {
    byte[] ordinaryInput = filled(0x71);
    byte[] collateralInput = filled(0x72);
    byte[] address = new byte[29];
    java.util.Arrays.fill(address, (byte) 0x80);
    byte[] body =
        new CborWriter()
            .writeMapHeader(6)
            .writeUInt(0)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(ordinaryInput)
            .writeUInt(0)
            .writeUInt(1)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(address)
            .writeUInt(1_000_000)
            .writeUInt(2)
            .writeUInt(170_000)
            .writeUInt(13)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(collateralInput)
            .writeUInt(3)
            .writeUInt(16)
            .writeArrayHeader(2)
            .writeBytes(address)
            .writeUInt(500_000)
            .writeUInt(17)
            .writeUInt(500_000)
            .toByteArray();
    LedgerIndexingProjection.IndexingView invalid = projection(body, false);
    assertEquals(1, invalid.effects().spends().size());
    assertArrayEquals(collateralInput, invalid.effects().spends().getFirst().input().txId());
    assertEquals(1, invalid.effects().createdOutputs().size());

    try (LiveLedgerState state =
        ValidatorTestState.seeded(
            dir.resolve("utxo"),
            PP_RAW,
            new LedgerStatePoint(0, filled(0)),
            List.of(
                ValidatorTestState.output(
                    collateralInput, 3, bootstrapOutput(address, 500_000))))) {
      state.applyProjectedBlock(new LedgerStatePoint(1, filled(0x73)), List.of(invalid));
      assertTrue(state.resolve(collateralInput, 3).isEmpty(), "collateral input must be consumed");
      assertTrue(
          state.resolve(invalid.transaction().txId(), 0).isEmpty(),
          "an invalid transaction's ordinary output must not apply");
      assertArrayEquals(
          invalid.effects().createdOutputs().getFirst().output().exactCbor(),
          state.resolve(invalid.transaction().txId(), 1).orElseThrow(),
          "the collateral return applies at the ledger output index");
    }
  }

  private static LedgerIndexingProjection.IndexingView projection(
      byte[] body, boolean phase2Valid) {
    byte[] standalone =
        new CborWriter()
            .writeArrayHeader(4)
            .writeEncoded(body)
            .writeMapHeader(0)
            .writeBool(phase2Valid)
            .writeNull()
            .toByteArray();
    return LedgerIndexingProjection.fromStandalone(standalone);
  }

  private static byte[] transactionBody(
      List<LedgerTransactionProjection.Input> inputs, long outputCoin) {
    CborWriter writer =
        new CborWriter().writeMapHeader(3).writeUInt(0).writeArrayHeader(inputs.size());
    for (LedgerTransactionProjection.Input input : inputs) {
      writer.writeArrayHeader(2).writeBytes(input.txId()).writeUInt(input.index());
    }
    return writer
        .writeUInt(1)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(new byte[29])
        .writeUInt(outputCoin)
        .writeUInt(2)
        .writeUInt(0)
        .toByteArray();
  }

  private static byte[] bootstrapOutput(byte[] address, long coin) {
    return new CborWriter().writeArrayHeader(2).writeBytes(address).writeUInt(coin).toByteArray();
  }

  private static byte[] filled(int value) {
    byte[] bytes = new byte[32];
    java.util.Arrays.fill(bytes, (byte) value);
    return bytes;
  }
}
