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
package com.zw3rk.bean.index;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.AssetId;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody.BlockTransaction;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.Transaction;
import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The one-time CIP-25 backfill write path ({@link RocksDbIndex#backfillCip25} + the projection
 * markers) used by {@link Cip25BackfillMain} to populate {@code ASSET_CIP25} for an existing store
 * (#96, Phase 5). It writes only the CF (idempotent, last-write-wins in fold order), and the
 * rebuilding/current markers toggle {@link RocksDbReadView#cip25ProjectionReady()}.
 */
final class RocksDbCip25BackfillTest {

  private static final byte[] ADDR = Fixtures.baseAddress(0x01, 0x02);
  private static final AssetId BEAN = Fixtures.asset(0x0A, "BEAN");

  private static IngestBlock mint(long slot, int hash, long blockNo, String name) {
    MultiAsset one = Fixtures.oneAsset(BEAN, 1);
    Transaction tx =
        Fixtures.txMint(
            hash, List.of(), List.of(Fixtures.assetOut(ADDR, 2_000_000L, one)), one);
    BlockTransaction btx =
        Fixtures.btx(tx, Fixtures.emptyWits(), Fixtures.aux721(BEAN, name, "ipfs://" + name), true);
    return new IngestBlock(Fixtures.point(slot, hash), blockNo, List.of(btx));
  }

  @Test
  void backfillPopulatesTheCfIdempotentlyAndTogglesReady(@TempDir Path dir) throws IOException {
    Path store = dir.resolve("store");
    List<IngestBlock> blocks =
        List.of(mint(100, 0xA1, 1, "v1"), mint(200, 0xA2, 2, "v2")); // re-mint: latest wins

    try (RocksDbIndex rocks = RocksDbIndex.open(store)) {
      // Simulate an existing store whose ASSET_CIP25 CF must be (re)built.
      rocks.markCip25ProjectionRebuildingPublic();
      for (IngestBlock b : blocks) {
        rocks.backfillCip25(b);
      }
      // Latest positive mint wins, exactly like the ingest capture.
      assertEquals(
          "v2",
          rocks.cip25Record(KalxasFixtures.asset(BEAN)).orElseThrow().metadata().name());
      rocks.markCip25ProjectionCurrent();

      // Idempotent: a second fold over the same blocks changes nothing.
      for (IngestBlock b : blocks) {
        rocks.backfillCip25(b);
      }
      assertEquals(
          "v2",
          rocks.cip25Record(KalxasFixtures.asset(BEAN)).orElseThrow().metadata().name());
    }

    try (RocksDbReadView view = RocksDbReadView.openReadOnly(store)) {
      assertTrue(view.cip25ProjectionReady(), "backfill stamped the projection current");
      assertEquals(
          "v2",
          view.cip25Record(KalxasFixtures.asset(BEAN)).orElseThrow().metadata().name());
    }
  }

  @Test
  void rebuildingMarkerMakesTheProjectionNotReady(@TempDir Path dir) throws IOException {
    Path store = dir.resolve("store");
    try (RocksDbIndex rocks = RocksDbIndex.open(store)) {
      rocks.markCip25ProjectionRebuildingPublic();
    }
    try (RocksDbReadView view = RocksDbReadView.openReadOnly(store)) {
      assertFalse(view.cip25ProjectionReady(), "a store mid-rebuild is not CIP-25 ready");
    }
  }
}
