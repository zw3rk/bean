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
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.api.LedgerDryRun;
import com.zw3rk.bean.ledger.conway.api.LedgerTransactionProjection;
import com.zw3rk.bean.storage.BloomFilter;
import com.zw3rk.bean.storage.LsmUtxoStore;
import java.io.IOException;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The node cross-check oracle (#76): settled, network-accepted txs must accept (a reject would be a
 * validator bug), the replay interleaves apply between txs (a later tx spends an earlier one's
 * output), and an unresolved input is flagged. Uses hand-built minimal conservation-balanced txs
 * over <b>bootstrap (no-credential) outputs</b> — so the accept path needs no signing — and the
 * real captured Conway block for the raw-block {@code run} path.
 */
final class OracleReplayTest {

  // Zero protocol-param fields ⇒ the pparams-driven checks (maxValSize / exUnits / coinsPerUtxoByte
  // / maxCollateralInputs) are no-ops, so an ada-only no-credential conservation-balanced tx is a
  // clean accept.
  private static final ProtocolParams PP = new ProtocolParams(44, 155_381);
  private static final byte[] PP_RAW = protocolParamsCbor();
  private static final byte[] BOOTSTRAP_ADDR = filled(29, 0x80); // type-8 ⇒ null payment credential

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /**
   * A Conway TxOut (legacy array {@code [address, coin]}) over the no-credential bootstrap address.
   */
  private static byte[] bootstrapTxOut(long coin) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeBytes(BOOTSTRAP_ADDR)
        .writeUInt(coin)
        .toByteArray();
  }

  private static byte[] protocolParamsCbor() {
    CborWriter writer = new CborWriter().writeArrayHeader(15);
    long[] fields = {44, 155_381, 0, 16_384, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0};
    for (long field : fields) {
      writer.writeUInt(field);
    }
    return writer.toByteArray();
  }

  /** A minimal tx body {@code {0:[[inTxId,inIx]], 1:[[addr,outCoin]], 2:fee}} (ada-only). */
  private static byte[] txBody(byte[] inTxId, long inIx, long outCoin, long fee) {
    CborWriter w = new CborWriter();
    w.writeMapHeader(3);
    w.writeUInt(0).writeArrayHeader(1).writeArrayHeader(2).writeBytes(inTxId).writeUInt(inIx);
    w.writeUInt(1)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(BOOTSTRAP_ADDR)
        .writeUInt(outCoin);
    w.writeUInt(2).writeUInt(fee);
    return w.toByteArray();
  }

  private static LedgerTransactionProjection.TransactionView blockTx(
      byte[] body, boolean phase2Valid) {
    byte[] standalone =
        new CborWriter()
            .writeArrayHeader(4)
            .writeEncoded(body)
            .writeMapHeader(0)
            .writeBool(phase2Valid)
            .writeNull()
            .toByteArray();
    return LedgerTransactionProjection.fromStandalone(standalone);
  }

  private static LsmUtxoStore freshStore(Path dir) throws IOException {
    return LsmUtxoStore.create(dir, BloomFilter.DEFAULT_BITS_PER_KEY);
  }

  @Test
  void acceptsASettledConservationBalancedTx(@TempDir Path dir) throws Exception {
    byte[] inTxId = filled(32, 0x11);
    LsmUtxoStore store = freshStore(dir);
    store.put(inTxId, 0, bootstrapTxOut(1_170_000), 0); // the input the tx will spend
    byte[] body = txBody(inTxId, 0, 1_000_000, 170_000); // 1_170_000 == 1_000_000 + 170_000

    try (LiveLedgerState state =
        new LiveLedgerState(store, PP, PP_RAW, new LedgerPoint(10, filled(32, 0)))) {
      OracleReplay.Result r =
          OracleReplay.replayBlock(
              "preview",
              state,
              new DryRunValidator(0),
              List.of(blockTx(body, true)),
              new LedgerPoint(11, filled(32, 1)),
              8);
      assertEquals(1, r.validated());
      assertEquals(0, r.rejected(), () -> "a settled tx must accept; rejects=" + r.rejects());
      assertTrue(r.clean());
      assertTrue(
          state.resolveRaw(new LedgerDryRun.InputRef(inTxId, 0)).isEmpty(), "input spent by apply");
      byte[] createdTxId = blockTx(body, true).txId();
      assertTrue(
          state.resolveRaw(new LedgerDryRun.InputRef(createdTxId, 0)).isPresent(),
          "the tx's output is created by apply");
      assertEquals(11, state.tip().orElseThrow().slot(), "the tip advances once per block");
    }
  }

  @Test
  void flagsAValidatorBugWhenASettledTxRejects(@TempDir Path dir) throws Exception {
    // Empty store ⇒ the input does not resolve ⇒ the validator rejects. Against settled data this
    // would be a validator bug; the oracle's job is to surface it (here we assert it does).
    byte[] body = txBody(filled(32, 0x22), 0, 1_000_000, 170_000);
    try (LiveLedgerState state =
        new LiveLedgerState(freshStore(dir), PP, PP_RAW, new LedgerPoint(5, filled(32, 0)))) {
      OracleReplay.Result r =
          OracleReplay.replayBlock(
              "preview",
              state,
              new DryRunValidator(0),
              List.of(blockTx(body, true)),
              new LedgerPoint(6, filled(32, 1)),
              8);
      assertEquals(1, r.validated());
      assertEquals(1, r.rejected());
      assertFalse(r.clean());
      assertEquals(1, r.rejects().size());
      assertFalse(r.rejects().get(0).reason().isBlank());
    }
  }

  @Test
  void interleavesApplySoALaterTxSpendsAnEarlierOutput(@TempDir Path dir) throws Exception {
    byte[] inTxId = filled(32, 0x33);
    LsmUtxoStore store = freshStore(dir);
    store.put(inTxId, 0, bootstrapTxOut(1_170_000), 0);
    byte[] body1 = txBody(inTxId, 0, 1_000_000, 170_000); // creates (txid1, 0) = 1_000_000
    byte[] body2 = txBody(blockTx(body1, true).txId(), 0, 900_000, 100_000);

    try (LiveLedgerState state =
        new LiveLedgerState(store, PP, PP_RAW, new LedgerPoint(20, filled(32, 0)))) {
      OracleReplay.Result r =
          OracleReplay.replayBlock(
              "preview",
              state,
              new DryRunValidator(0),
              List.of(blockTx(body1, true), blockTx(body2, true)),
              new LedgerPoint(21, filled(32, 1)),
              8);
      assertEquals(2, r.validated());
      assertEquals(
          0,
          r.rejected(),
          () -> "tx2 must see tx1's output (apply runs between txs); " + r.rejects());
    }
  }

  @Test
  void runDecodesRealBlocksAndAccumulates(@TempDir Path dir) throws Exception {
    byte[] raw;
    try (var in =
        OracleReplayTest.class.getResourceAsStream("/block/preview-conway-block-txs.cbor")) {
      raw = in.readAllBytes();
    }
    try (LiveLedgerState state = new LiveLedgerState(freshStore(dir), PP, PP_RAW, null)) {
      OracleReplay.Result r =
          OracleReplay.run("preview", state, new DryRunValidator(0), List.of(raw).iterator(), 100);
      assertTrue(r.validated() > 0, "the real block has is_valid txs to validate");
      // Empty state ⇒ none of the real block's inputs resolve ⇒ every is_valid tx rejects. This
      // proves run() decodes real blocks + accumulates; the all-accept gate runs over a snapshot.
      assertEquals(r.validated(), r.rejected());
    }
  }
}
