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

import com.zw3rk.bean.ledger.conway.AssetId;
import java.io.IOException;
import java.math.BigInteger;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Snapshot persist + resume yields a query-equivalent index (ADR-0011; rules 4/8). */
final class IndexSnapshotTest {

  @TempDir Path dir;

  private final byte[] addrA = Fixtures.baseAddress(0x01, 0x02);
  private final byte[] addrB = Fixtures.baseAddress(0x03, 0x04);
  private final AssetId bean = Fixtures.asset(0x0A, "BEAN");

  private InMemoryIndex populated() {
    InMemoryIndex idx = new InMemoryIndex();
    idx.apply(
        new IngestBlock(
            Fixtures.point(100, 0xA1),
            1,
            List.of(
                Fixtures.btx(
                    Fixtures.txMint(
                        0x10,
                        List.of(),
                        List.of(Fixtures.adaOut(addrA, 1_000_000L), Fixtures.assetOut(addrB, 2_000_000L, Fixtures.oneAsset(bean, 7))),
                        Fixtures.oneAsset(bean, 7))))));
    // Spend addrA's output so the snapshot includes a completed lifecycle.
    idx.apply(
        new IngestBlock(
            Fixtures.point(200, 0xB2),
            2,
            List.of(Fixtures.btx(Fixtures.tx(0x20, List.of(Fixtures.input(0x10, 0)), List.of(Fixtures.adaOut(addrB, 900_000L)))))));
    return idx;
  }

  @Test
  void saveThenLoadIsQueryEquivalent() throws IOException {
    InMemoryIndex original = populated();
    IndexSnapshot.save(original, dir.resolve("snap"));
    InMemoryIndex loaded = IndexSnapshot.load(dir.resolve("snap"));

    assertEquals(original.tip(), loaded.tip());
    assertEquals(original.matchCount(), loaded.matchCount());
    assertEquals(original.allMatches(), loaded.allMatches(), "match set survives the round-trip");
    assertEquals(BigInteger.valueOf(7), loaded.assetSupply(bean));
    assertEquals(100L, loaded.assetFirstMintSlot(bean).orElseThrow());

    // Secondary keys were rebuilt from the matches.
    assertEquals(
        original.matchesByAddress(addrB), loaded.matchesByAddress(addrB), "address index rebuilt");
    assertEquals(original.matchesByAsset(bean), loaded.matchesByAsset(bean), "asset index rebuilt");
    assertEquals(
        original.getMatch(new OutputRef(Fixtures.txId(0x10), 0)),
        loaded.getMatch(new OutputRef(Fixtures.txId(0x10), 0)),
        "spent match restored with its spend");
  }

  @Test
  void resumedIndexContinuesFollowing() throws IOException {
    IndexSnapshot.save(populated(), dir.resolve("snap"));
    InMemoryIndex loaded = IndexSnapshot.load(dir.resolve("snap"));

    // A later block applies on top of the resumed tip.
    loaded.apply(
        new IngestBlock(
            Fixtures.point(300, 0xC3),
            3,
            List.of(Fixtures.btx(Fixtures.tx(0x30, List.of(), List.of(Fixtures.adaOut(addrA, 5L)))))));
    assertEquals(Fixtures.point(300, 0xC3), loaded.tip().orElseThrow());
    // And rolls back to the resumed tip.
    loaded.rollbackTo(Fixtures.point(200, 0xB2));
    assertEquals(Fixtures.point(200, 0xB2), loaded.tip().orElseThrow());
  }
}
