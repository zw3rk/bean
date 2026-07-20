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
package com.zw3rk.bean.node.sync;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.node.localclient.SnapshotUtxoLsm;
import com.zw3rk.bean.storage.BloomFilter;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import com.zw3rk.bean.storage.LsmUtxoStore;
import com.zw3rk.bean.storage.RawUtxoStore;
import java.nio.file.Path;
import java.util.Collections;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regression: TURBO catch-up must store the <b>ns8 era-tagged</b> header form ({@code
 * [telescopeIndex, #6.24(header)]}) in the {@link ChainDb}, exactly as the live follower does
 * ({@code MultiPeerFollower.ns8Wrap}) — not the bare {@code eraBlock[0]} Praos header.
 *
 * <p>The bare header cannot be {@link BlockHeader#decode}d (decode reads {@code [eraIndex,
 * eraHeader]}; a bare header's first element is the 10-field {@code header_body} array, so the era
 * {@code readUInt} throws). Every reader of a stored block's header — the ChainSync re-serve,
 * {@code chainDbTipView}, the settled-nonce fold, and the multi-peer #78 nonce checkpoint fold —
 * calls {@code BlockHeader.decode(stored.header())}, so a turbo-stored block with a bare header
 * wedges them. The {@code cardanoBlock} arm (Conway 7) is one above the ns8 telescope index (Conway
 * 6), so the fix must convert the arm, not store it verbatim.
 */
final class Regression_turbo_residue_stored_header_ns8_decodable {

  private static LedgerPoint base(Point p) {
    return new LedgerPoint(p.slotNo(), p.hash());
  }

  @Test
  void storedHeaderIsTheNs8FormAndDecodesToTheRightConwayPoint(@TempDir Path dir) throws Exception {
    byte[] issuer = SyntheticConwayChain.filled(32, 0xA0);
    byte[] snapshotHash = SyntheticConwayChain.filled(32, 0xB0);
    byte[] b0 = SyntheticConwayChain.block(100, 500, snapshotHash, 0x30, issuer, 3);
    byte[] b1 =
        SyntheticConwayChain.block(101, 505, SyntheticConwayChain.hashOf(b0), 0x31, issuer, 3);
    Point snapshotPoint = Point.at(0, snapshotHash);

    try (ChainDb chainDb = new ChainDb(new ImmutableDb(dir.resolve("chain.db")), 2160);
        RawUtxoStore rawBase =
            RawUtxoStore.build(dir.resolve("base"), Collections.emptyIterator());
        LsmUtxoStore overlay =
            LsmUtxoStore.create(dir.resolve("overlay"), BloomFilter.DEFAULT_BITS_PER_KEY)) {
      SnapshotUtxoLsm lsm =
          new SnapshotUtxoLsm(null, 0, rawBase, overlay, base(snapshotPoint), 2160, null);
      ResidueLedgerStore store =
          new ResidueLedgerStore(
              chainDb,
              lsm,
              blocks -> 0L, // pass-through witness verification (synthetic, no real witnesses)
              raw -> {}, // no-op nonce fold (the multi-peer path checkpoints after the run)
              snapshotPoint);

      store.applyAndStore(List.of(b0, b1));

      // The stored header of EVERY turbo block must round-trip through BlockHeader.decode as Conway
      // at the correct slot — the bare-header form threw here (the bug this pins).
      for (byte[] block : List.of(b0, b1)) {
        byte[] hash = SyntheticConwayChain.hashOf(block);
        var stored = chainDb.get(hash).orElseThrow(() -> new AssertionError("block not stored"));
        BlockHeader decoded = BlockHeader.decode(stored.header());
        assertTrue(decoded.isConway(), "stored header decodes as a Conway ns8 header");
        assertArrayEquals(hash, decoded.headerHash(), "decoded hash matches the block");
      }
      assertEquals(505, chainDb.tip().orElseThrow().slotNo(), "tip is the last settled block");
    }
  }
}
