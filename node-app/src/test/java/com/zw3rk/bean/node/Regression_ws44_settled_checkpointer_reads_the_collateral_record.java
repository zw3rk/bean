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
package com.zw3rk.bean.node;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.consensus.runtime.CollateralFeeSource;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.consensus.runtime.GovernanceTracker;
import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.consensus.utxo.MultiForkUtxoSink;
import com.zw3rk.bean.consensus.utxo.SnapshotUtxoLsm;
import com.zw3rk.bean.diagnostics.checkpoint.LedgerCheckpoint;
import com.zw3rk.bean.diagnostics.checkpoint.LedgerCheckpointStore;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.Pots;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.storage.BloomFilter;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.CollateralFeeStore;
import com.zw3rk.bean.storage.ImmutableDb;
import com.zw3rk.bean.storage.LsmUtxoStore;
import com.zw3rk.bean.storage.MultiForkUtxo;
import com.zw3rk.bean.storage.RawUtxoStore;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.OptionalInt;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * WS44: the settled checkpointer folds σ alone, k blocks after the live composite, so it has no
 * UTxO to resolve a phase-2-invalid transaction's collateral. It must read the same per-block
 * record the live UTxO sink wrote. Unwired, its σ quarantines on the missing record and the
 * checkpointer never writes again (its census gate), so a TRUST resume falls back to the fresh fold
 * forever; wired, the checkpoint equals the live pair at the settled point, byte for byte.
 *
 * <p>The pair is armed through the production {@code LedgerStage.armSettledPair}, the live side is
 * {@code NodeBootstrap.composeFollowSink} over a real multi-fork UTxO sink with the node's store.
 */
final class Regression_ws44_settled_checkpointer_reads_the_collateral_record {

  private static final LedgerPoint SEED = new LedgerPoint(100, Ws39SettledFixtures.hashFor(0));
  private static final byte[] COLLATERAL_TX = Ws39SettledFixtures.filled(32, 0x0C);
  private static final long COLLATERAL = 5_000_000L;

  @Test
  void theSettledCheckpointCarriesTheForfeitedCollateral(@TempDir Path dir) throws Exception {
    try (RawUtxoStore raw =
            RawUtxoStore.build(
                dir.resolve("base"),
                List.of(new RawUtxoStore.Entry(COLLATERAL_TX, 0, txOut(COLLATERAL))).iterator());
        LsmUtxoStore overlay =
            LsmUtxoStore.create(dir.resolve("overlay"), BloomFilter.DEFAULT_BITS_PER_KEY);
        CollateralFeeStore store = CollateralFeeStore.open(dir.resolve("collateral-fees"));
        ChainDb db = chain(dir.resolve("chain"))) {
      SnapshotUtxoLsm lsm = new SnapshotUtxoLsm(null, 0, raw, overlay, SEED, 16, 8, null);
      MultiForkUtxoSink forkSink =
          new MultiForkUtxoSink(new MultiForkUtxo(lsm.settledBacking(), "main"), "main", lsm, SEED);
      LedgerStateTracker liveSigma = sigma();
      liveSigma.setCollateralFeeSource(CollateralFeeSource.of(store)); // as LedgerStage wires it
      GovernanceTracker liveGov = new GovernanceTracker();
      LedgerStateTracker settledSigma = sigma();
      LedgerStage.SettledArm arm =
          LedgerStage.armSettledPair(
              liveSigma,
              liveGov,
              settledSigma,
              new GovernanceTracker(),
              OptionalInt.empty(),
              dir,
              SEED);
      BlockSink live =
          arm.bracket()
              .apply(
                  NodeBootstrap.composeFollowSink(
                      lsm, forkSink, liveGov, null, null, liveSigma, null, null, null, null,
                      store));

      byte[][] atSettled = new byte[1][];
      Ws39SettledFixtures.follow(
          db, live, at -> atSettled[0] = Ws39SettledFixtures.sigmaBytes(liveSigma));
      assertEquals(
          50L + COLLATERAL,
          liveSigma.ledgerState().pots().orElseThrow().fees(),
          "fixture: the live σ accrued the recorded collateral");

      Ws39SettledFixtures.writeEtaCheckpoint(dir, Ws39SettledFixtures.point(db, 0));
      assertTrue(
          arm.checkpointer().advance(db).isPresent(),
          "the settled σ folds the invalid transaction cleanly and the checkpoint is written"
              + " (census "
              + settledSigma.sigmaFoldCensus().total()
              + ")");
      LedgerCheckpoint written = LedgerCheckpointStore.load(dir).orElseThrow();
      assertArrayEquals(atSettled[0], written.sigma(), "σ with the collateral fee equals live");
    }
  }

  /** A preview-schedule σ with seeded pots, journaling like the live one. */
  private static LedgerStateTracker sigma() {
    LedgerState ls = new LedgerState();
    StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of());
    ls.seedPots(new Pots(100L, 1_000L, 50L));
    ls.seedSnapshots(empty, empty, empty, 0L);
    return new LedgerStateTracker(ls, EpochSchedule.forNetwork("preview"));
  }

  /** k=1: block 0 (one phase-2-invalid transaction) is settled once block 1 is stored. */
  private static ChainDb chain(Path dir) {
    ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 1);
    db.addBlock(
        new ChainDb.Block(
            0,
            110,
            Ws39SettledFixtures.hashFor(1),
            Ws39SettledFixtures.hashFor(0),
            header(),
            block(List.of(invalidBody()), true)));
    db.addBlock(
        new ChainDb.Block(
            1,
            120,
            Ws39SettledFixtures.hashFor(2),
            Ws39SettledFixtures.hashFor(1),
            header(),
            block(List.of(), false)));
    db.awaitSettled();
    return db;
  }

  /** {@code {0: [], 1: [], 2: 170000, 13: [collateral]}} — no key 16, no key 17. */
  private static byte[] invalidBody() {
    return new CborWriter()
        .writeMapHeader(4)
        .writeUInt(0)
        .writeArrayHeader(0)
        .writeUInt(1)
        .writeArrayHeader(0)
        .writeUInt(2)
        .writeUInt(170_000L)
        .writeUInt(13)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(COLLATERAL_TX)
        .writeUInt(0)
        .toByteArray();
  }

  private static byte[] txOut(long coin) {
    byte[] address = new byte[29];
    address[0] = 0x60; // enterprise
    Arrays.fill(address, 1, 29, (byte) 0x21);
    return new CborWriter()
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(address)
        .writeUInt(1)
        .writeUInt(coin)
        .toByteArray();
  }

  private static byte[] block(List<byte[]> bodies, boolean firstInvalid) {
    CborWriter w =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(BlockView.CONWAY_BLOCK)
            .writeArrayHeader(5)
            .writeEncoded(header())
            .writeArrayHeader(bodies.size());
    for (byte[] b : bodies) {
      w.writeEncoded(b);
    }
    w.writeArrayHeader(bodies.size());
    for (int i = 0; i < bodies.size(); i++) {
      w.writeMapHeader(0);
    }
    w.writeMapHeader(0);
    if (firstInvalid) {
      w.writeArrayHeader(1).writeUInt(0);
    } else {
      w.writeArrayHeader(0);
    }
    return w.toByteArray();
  }

  private static byte[] header() {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeArrayHeader(10)
        .writeUInt(1)
        .writeUInt(1)
        .writeBytes(new byte[32])
        .writeBytes(new byte[32])
        .writeBytes(new byte[32])
        .writeArrayHeader(2)
        .writeBytes(new byte[64])
        .writeBytes(new byte[80])
        .writeUInt(1)
        .writeBytes(new byte[32])
        .writeArrayHeader(4)
        .writeBytes(new byte[32])
        .writeUInt(0)
        .writeUInt(0)
        .writeBytes(new byte[64])
        .writeArrayHeader(2)
        .writeUInt(9)
        .writeUInt(0)
        .writeBytes(new byte[448])
        .toByteArray();
  }
}
