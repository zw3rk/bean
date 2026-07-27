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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.AssetId;
import java.io.IOException;
import java.math.BigInteger;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class LayeredLsmIndexTest {

  @Test
  void patchesBaseSpendsAndRollsBackToBaseTip(@TempDir Path dir) throws IOException {
    byte[] addr = Fixtures.baseAddress(0x01, 0x02);
    OutputRef baseRef = new OutputRef(Fixtures.txId(0x10), 0);
    IndexPoint baseTip = Fixtures.point(100, 0xA1);

    try (OffHeapIndex base = new OffHeapIndex(dir, 4096)) {
      base.apply(
          new IngestBlock(
              baseTip,
              1,
              List.of(
                  Fixtures.btx(
                      Fixtures.tx(
                          0x10, List.of(), List.of(Fixtures.adaOut(addr, 1_000_000L)))))));
      LayeredLsmIndex layered = new LayeredLsmIndex(base);

      layered.apply(
          new IngestBlock(
              Fixtures.point(200, 0xB2),
              2,
              List.of(
                  Fixtures.btx(
                      Fixtures.tx(
                          0x20,
                          List.of(Fixtures.input(0x10, 0)),
                          List.of(Fixtures.adaOut(addr, 900_000L)))))));

      Match spent = layered.getMatch(baseRef).orElseThrow();
      assertFalse(spent.isUnspent(), "base-created output is patched with live spend");
      assertEquals(baseRef, layered.spentBy(Fixtures.txId(0x20)).getFirst().ref());
      assertFalse(layered.matchesByAddress(addr).getFirst().isUnspent());

      layered.rollbackTo(baseTip);

      assertTrue(layered.getMatch(baseRef).orElseThrow().isUnspent());
      assertTrue(layered.spentBy(Fixtures.txId(0x20)).isEmpty());
      assertEquals(baseTip, layered.tip().orElseThrow());
    }
  }

  @Test
  void mergesOverlayCreatesAndSupplyThenClearsAtBaseTip(@TempDir Path dir) throws IOException {
    byte[] baseAddr = Fixtures.baseAddress(0x01, 0x02);
    byte[] liveAddr = Fixtures.baseAddress(0x03, 0x04);
    AssetId asset = Fixtures.asset(0xAA, "TOK");
    var indexedAsset = KalxasFixtures.asset(asset);
    IndexPoint baseTip = Fixtures.point(100, 0xA1);

    try (OffHeapIndex base = new OffHeapIndex(dir, 4096)) {
      base.apply(
          new IngestBlock(
              baseTip,
              1,
              List.of(
                  Fixtures.btx(
                      Fixtures.txMint(
                          0x10,
                          List.of(),
                          List.of(
                              Fixtures.assetOut(
                                  baseAddr, 1_000_000L, Fixtures.oneAsset(asset, 5))),
                          Fixtures.oneAsset(asset, 5))))));
      LayeredLsmIndex layered = new LayeredLsmIndex(base);

      layered.apply(
          new IngestBlock(
              Fixtures.point(200, 0xB2),
              2,
              List.of(
                  Fixtures.btx(
                      Fixtures.txMint(
                          0x20,
                          List.of(),
                          List.of(
                              Fixtures.assetOut(
                                  liveAddr, 2_000_000L, Fixtures.oneAsset(asset, 7))),
                          Fixtures.oneAsset(asset, 7))))));

      assertEquals(2, layered.matchesByAsset(indexedAsset).size());
      assertEquals(BigInteger.valueOf(12), layered.assetSupply(indexedAsset));
      assertEquals(100, layered.assetFirstMintSlot(indexedAsset).orElseThrow());
      assertTrue(layered.mintedAssets().contains(indexedAsset));

      layered.rollbackTo(baseTip);

      assertEquals(1, layered.matchesByAsset(indexedAsset).size());
      assertEquals(BigInteger.valueOf(5), layered.assetSupply(indexedAsset));
      assertEquals(baseTip, layered.tip().orElseThrow());
    }
  }

  @Test
  void rejectsRollbackBelowBaseTip(@TempDir Path dir) throws IOException {
    IndexPoint baseTip = Fixtures.point(100, 0xA1);
    try (OffHeapIndex base = new OffHeapIndex(dir, 4096)) {
      base.apply(new IngestBlock(baseTip, 1, List.of()));
      LayeredLsmIndex layered = new LayeredLsmIndex(base);

      assertThrows(
          IllegalArgumentException.class, () -> layered.rollbackTo(Fixtures.point(50, 0x50)));
      assertThrows(IllegalArgumentException.class, layered::rollbackToOrigin);
    }
  }
}
