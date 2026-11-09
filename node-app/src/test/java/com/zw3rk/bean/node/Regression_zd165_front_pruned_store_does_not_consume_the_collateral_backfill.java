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

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.CollateralFeeSource;
import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.CollateralFeeStore;
import com.zw3rk.bean.storage.ImmutableDb;
import com.zw3rk.bean.storage.RawUtxoStore;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * ZD165: the collateral-fee backfill marked the store complete-from-genesis whenever its scratch
 * UTxO stayed intact, including when a front-pruned chain made the replay refuse and fold zero
 * blocks. That consumed the one-time backfill permanently. It now marks complete only when the
 * chain really starts at genesis; the genesis-rooted case (WS44) is unchanged.
 */
final class Regression_zd165_front_pruned_store_does_not_consume_the_collateral_backfill {

  /** Two empty Conway blocks numbered {@code firstNo}, {@code firstNo + 1}. */
  private static ChainDb chainStartingAt(Path dir, long firstNo) {
    ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 1);
    for (int i = 0; i < 2; i++) {
      long n = firstNo + i;
      db.addBlock(
          new ChainDb.Block(n, 100 + 100 * i, hash(n + 1), hash(n), header(), emptyBlock()));
    }
    db.awaitSettled();
    return db;
  }

  private static void rebuild(ChainDb db, CollateralFeeStore store, Path dir) throws Exception {
    LedgerStateTracker sigma =
        Regression_ws44_from_genesis_rebuild_backfills_the_collateral_record.sigma();
    sigma.setCollateralFeeSource(CollateralFeeSource.of(store));
    try (RawUtxoStore genesis =
        RawUtxoStore.build(
            dir.resolve("genesis-base"),
            List.of(
                    new RawUtxoStore.Entry(
                        Regression_ws44_from_genesis_rebuild_backfills_the_collateral_record
                            .genesisTx(),
                        0,
                        Regression_ws44_from_genesis_rebuild_backfills_the_collateral_record
                            .genesisOut()))
                .iterator())) {
      SnapshotBoot.rebuildFromGenesisCertState(
          db,
          sigma,
          null,
          NodeConfig.LeiosWire.NONE,
          NetworkTarget.resolve("preview"),
          List.of(),
          store,
          genesis,
          0,
          dir.resolve("collateral-fee-backfill.tmp"));
    }
  }

  @Test
  void aFrontPrunedStoreLeavesTheBackfillPending(@TempDir Path dir) throws Exception {
    try (ChainDb db = chainStartingAt(dir.resolve("chain"), 40);
        CollateralFeeStore store = CollateralFeeStore.open(dir.resolve("collateral-fees"))) {
      rebuild(db, store, dir);
      assertFalse(store.completeFromGenesis(), "no genesis prefix, so the record is not complete");
    }
  }

  @Test
  void aGenesisRootedStoreStillCompletesTheBackfill(@TempDir Path dir) throws Exception {
    try (ChainDb db = chainStartingAt(dir.resolve("chain"), 0);
        CollateralFeeStore store = CollateralFeeStore.open(dir.resolve("collateral-fees"))) {
      rebuild(db, store, dir);
      assertTrue(store.completeFromGenesis());
    }
  }

  private static byte[] emptyBlock() {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(BlockView.CONWAY_BLOCK)
        .writeArrayHeader(5)
        .writeEncoded(header())
        .writeArrayHeader(0)
        .writeArrayHeader(0)
        .writeMapHeader(0)
        .writeArrayHeader(0)
        .toByteArray();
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

  private static byte[] hash(long n) {
    byte[] h = new byte[32];
    h[0] = (byte) n;
    h[31] = (byte) 0xF0;
    return h;
  }
}
