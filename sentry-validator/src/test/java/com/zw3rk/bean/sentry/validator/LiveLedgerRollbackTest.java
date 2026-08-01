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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import java.io.IOException;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * §1a rollback (#17): a reorg undoes an applied block — created outputs disappear, a spent snapshot
 * input reappears, and the tip moves back. Deeper-than-window rollback is a no-op, and re-applying
 * the same block after a rollback reproduces the state (the reorg-then-readopt path).
 */
final class LiveLedgerRollbackTest {

  private static final byte[] PP_RAW = {1, 2, 3, 4};
  private static final byte[] BOOTSTRAP_ADDR = filled(29, 0x80);

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static byte[] block() throws IOException {
    try (var in =
        LiveLedgerRollbackTest.class.getResourceAsStream("/block/preview-conway-block-txs.cbor")) {
      return in.readAllBytes();
    }
  }

  private static byte[] bootstrapTxOut(long coin) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeBytes(BOOTSTRAP_ADDR)
        .writeUInt(coin)
        .toByteArray();
  }

  /** A created output of the block that the block does not itself re-spend (a surviving UTxO). */
  private static Transaction.Input survivingOutput(byte[] raw) {
    ConwayBlockBody body = ConwayBlockBody.decode(BlockView.decode(raw).bodySegments());
    Set<String> spent = new HashSet<>();
    HexFormat hex = HexFormat.of();
    for (ConwayBlockBody.BlockTransaction bt : body.transactions()) {
      if (bt.valid()) {
        for (Transaction.Input in : bt.tx().inputs()) {
          spent.add(hex.formatHex(in.txId()) + "#" + in.index());
        }
      }
    }
    for (ConwayBlockBody.BlockTransaction bt : body.transactions()) {
      if (!bt.valid()) {
        continue;
      }
      byte[] txId = ConwayTx.txId(bt.bodyBytes());
      List<byte[]> outs = ConwayTx.rawOutputs(bt.bodyBytes());
      for (int i = 0; i < outs.size(); i++) {
        if (!spent.contains(hex.formatHex(txId) + "#" + i)) {
          return new Transaction.Input(txId, i);
        }
      }
    }
    throw new IllegalStateException("fixture has no surviving output");
  }

  @Test
  void rollbackUndoesAppliedBlockCreates(@TempDir Path dir) throws Exception {
    byte[] raw = block();
    LedgerStatePoint base = new LedgerStatePoint(10, filled(32, 0));
    LedgerStatePoint p1 =
        new LedgerStatePoint(
            BlockView.decode(raw).header().slot(), BlockView.decode(raw).headerHash());
    Transaction.Input created = survivingOutput(raw);

    try (LiveLedgerState state =
        ValidatorTestState.at(
            dir.resolve("utxo"), PP_RAW, base, LiveLedgerState.SECURITY_PARAM_K)) {
      state.applyBlock(p1, raw);
      assertTrue(
          state.resolve(created.txId(), created.index()).isPresent(),
          "the created output exists after apply");
      assertEquals(p1.slot(), state.tip().orElseThrow().slot());

      state.rollbackTo(base);
      assertFalse(
          state.resolve(created.txId(), created.index()).isPresent(),
          "rollback removes the created output");
      assertEquals(base.slot(), state.tip().orElseThrow().slot(), "the tip moves back to base");
    }
  }

  @Test
  void rollbackRestoresASpentSnapshotInput(@TempDir Path dir) throws Exception {
    byte[] raw = block();
    // A snapshot input the block spends — flushed into a run so it takes the base-spend (tombstone)
    // path, exactly as a real snapshot UTxO would.
    Transaction.Input spent =
        ConwayBlockBody.decode(BlockView.decode(raw).bodySegments()).transactions().stream()
            .filter(ConwayBlockBody.BlockTransaction::valid)
            .filter(bt -> !bt.tx().inputs().isEmpty())
            .findFirst()
            .orElseThrow()
            .tx()
            .inputs()
            .get(0);

    LedgerStatePoint base = new LedgerStatePoint(6, filled(32, 0));
    LedgerStatePoint p1 =
        new LedgerStatePoint(
            BlockView.decode(raw).header().slot(), BlockView.decode(raw).headerHash());

    try (LiveLedgerState state =
        ValidatorTestState.seeded(
            dir.resolve("utxo"),
            PP_RAW,
            base,
            List.of(
                ValidatorTestState.output(
                    spent.txId(), spent.index(), bootstrapTxOut(5_000_000))))) {
      assertTrue(
          state.resolve(spent.txId(), spent.index()).isPresent(),
          "snapshot input present before the block");

      state.applyBlock(p1, raw);
      assertFalse(state.resolve(spent.txId(), spent.index()).isPresent(), "the block spends it");

      state.rollbackTo(base);
      assertTrue(
          state.resolve(spent.txId(), spent.index()).isPresent(),
          "rollback un-tombstones the snapshot input");
      assertEquals(base.slot(), state.tip().orElseThrow().slot());
    }
  }

  @Test
  void rollbackDeeperThanWindowIsANoOp(@TempDir Path dir) throws Exception {
    byte[] raw = block();
    LedgerStatePoint base = new LedgerStatePoint(10, filled(32, 0));
    LedgerStatePoint p1 =
        new LedgerStatePoint(
            BlockView.decode(raw).header().slot(), BlockView.decode(raw).headerHash());
    Transaction.Input created = survivingOutput(raw);

    try (LiveLedgerState state =
        ValidatorTestState.at(
            dir.resolve("utxo"), PP_RAW, base, LiveLedgerState.SECURITY_PARAM_K)) {
      state.applyBlock(p1, raw);
      state.rollbackTo(new LedgerStatePoint(1, filled(32, 0x77))); // unknown — below the window
      assertTrue(
          state.resolve(created.txId(), created.index()).isPresent(),
          "an out-of-window rollback changes nothing");
      assertEquals(p1.slot(), state.tip().orElseThrow().slot(), "the tip is unchanged");
    }
  }

  @Test
  void checkpointAndReopenResumeWithoutRescan(@TempDir Path dir) throws Exception {
    byte[] raw = block();
    Path lsm = dir.resolve("utxo");
    Path checkpoint = dir.resolve("resume.checkpoint");
    long slot = BlockView.decode(raw).header().slot();
    Transaction.Input created = survivingOutput(raw);

    LedgerStatePoint base = new LedgerStatePoint(1, filled(32, 0));
    LedgerStatePoint first = new LedgerStatePoint(slot, BlockView.decode(raw).headerHash());
    LedgerStatePoint volatileTip = new LedgerStatePoint(slot + 1, filled(32, 0x55));
    // With a one-block rollback window, advancing to volatileTip makes first the exact durable
    // floor. The consumer checkpoint must record first, never the newer volatile tip.
    try (LiveLedgerState s = ValidatorTestState.at(lsm, PP_RAW, base, 1).checkpointTo(checkpoint)) {
      s.applyBlock(first, raw);
      s.applyProjectedBlock(volatileTip, List.of());
      assertTrue(
          s.resolve(created.txId(), created.index()).isPresent(), "the output exists after apply");
      assertEquals(first, s.settledTip().orElseThrow());
      assertEquals(volatileTip, s.tip().orElseThrow());
    }

    Optional<LedgerStatePoint> resume = LiveLedgerState.readCheckpoint(checkpoint);
    assertTrue(resume.isPresent(), "the durable resume point was checkpointed");
    assertEquals(first, resume.get());

    // Reopen the persisted LSM at the checkpoint — no snapshot re-scan; the flushed output
    // survives.
    try (LiveLedgerState reopened =
        LiveLedgerState.reopen(lsm, PP_RAW, resume.get(), ValidatorTestState.chainIdentity())) {
      assertTrue(
          reopened.resolve(created.txId(), created.index()).isPresent(),
          "the flushed output survives a reopen");
      assertEquals(slot, reopened.tip().orElseThrow().slot(), "the tip resumes at the checkpoint");
    }
  }

  @Test
  void reapplyAfterRollbackReproducesState(@TempDir Path dir) throws Exception {
    byte[] raw = block();
    LedgerStatePoint base = new LedgerStatePoint(10, filled(32, 0));
    LedgerStatePoint p1 =
        new LedgerStatePoint(
            BlockView.decode(raw).header().slot(), BlockView.decode(raw).headerHash());
    Transaction.Input created = survivingOutput(raw);

    try (LiveLedgerState state =
        ValidatorTestState.at(
            dir.resolve("utxo"), PP_RAW, base, LiveLedgerState.SECURITY_PARAM_K)) {
      state.applyBlock(p1, raw);
      state.rollbackTo(base);
      state.applyBlock(p1, raw); // re-adopt the block after the reorg
      assertTrue(
          state.resolve(created.txId(), created.index()).isPresent(),
          "re-applying reproduces the created output");
      assertEquals(p1.slot(), state.tip().orElseThrow().slot());
    }
  }
}
