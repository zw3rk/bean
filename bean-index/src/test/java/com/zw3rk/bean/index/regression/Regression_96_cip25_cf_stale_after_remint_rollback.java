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
package com.zw3rk.bean.index.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.index.Fixtures;
import com.zw3rk.bean.index.IndexPoint;
import com.zw3rk.bean.index.IngestBlock;
import com.zw3rk.bean.index.KalxasFixtures;
import com.zw3rk.bean.index.RocksDbIndex;
import com.zw3rk.bean.ledger.conway.AssetId;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody.BlockTransaction;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.Transaction;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regression for #96 (fold-free CNT metadata via the {@code ASSET_CIP25} CF). The new incremental
 * CIP-25 projection must roll back like {@link com.zw3rk.bean.index.AssetMetadataProjection}
 * - the exact drift class of the just-fixed stale-{@code holderCount}-after-spend leaderboard bug.
 * A re-mint that overwrites an asset's metadata inside the volatile window and is then rolled back
 * must restore the <b>prior</b> latest-mint-wins snapshot, not leave the re-mint's metadata (stale)
 * and not delete it (lost).
 *
 * <p>This passes only because capture writes through the block's {@code ctx.put} journal (the same
 * {@code UndoOp} that inverts a value overwrite); a capture written outside the batch would leave
 * {@code cip25Record} returning M2 after the rollback.
 */
final class Regression_96_cip25_cf_stale_after_remint_rollback {

  private static final byte[] ADDR = Fixtures.baseAddress(0x01, 0x02);
  private static final AssetId BEAN = Fixtures.asset(0x0A, "BEAN");

  private static BlockTransaction mint(int fill, String name, String image) {
    MultiAsset one = Fixtures.oneAsset(BEAN, 1);
    Transaction tx =
        Fixtures.txMint(fill, List.of(), List.of(Fixtures.assetOut(ADDR, 2_000_000L, one)), one);
    return Fixtures.btx(tx, Fixtures.emptyWits(), Fixtures.aux721(BEAN, name, image), true);
  }

  @Test
  void reMintRolledBackRestoresPriorMetadata(@TempDir Path dir) throws Exception {
    IndexPoint a = Fixtures.point(100, 0xA1);
    IndexPoint b = Fixtures.point(200, 0xB2);

    try (RocksDbIndex rocks = RocksDbIndex.open(dir)) {
      // Block A: mint BEAN with metadata M1.
      rocks.apply(new IngestBlock(a, 1, List.of(mint(0x10, "M1", "ipfs://1"))));
      assertEquals(
          "M1",
          rocks.cip25Record(KalxasFixtures.asset(BEAN)).orElseThrow().metadata().name());

      // Block B (volatile window): re-mint BEAN with metadata M2 (overwrites the CF value).
      rocks.apply(new IngestBlock(b, 2, List.of(mint(0x11, "M2", "ipfs://2"))));
      assertEquals(
          "M2",
          rocks.cip25Record(KalxasFixtures.asset(BEAN)).orElseThrow().metadata().name());

      // Roll back block B: the generic value-restoring journal must restore M1 (not M2, not empty).
      rocks.rollbackTo(a);
      assertEquals(
          "M1",
          rocks.cip25Record(KalxasFixtures.asset(BEAN)).orElseThrow().metadata().name(),
          "re-mint rolled back -> prior metadata restored byte-for-byte");

      // Roll back block A too: the first mint's metadata is deleted (prev was null).
      rocks.rollbackToOrigin();
      assertTrue(
          rocks.cip25Record(KalxasFixtures.asset(BEAN)).isEmpty(),
          "a fully rolled-back first mint leaves no metadata");
    }
  }
}
