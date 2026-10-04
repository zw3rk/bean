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
package com.zw3rk.bean.node.mithril;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.node.mithril.SettledRangeAppender.SettledBlocks;
import com.zw3rk.bean.node.mithril.SettledRangeAppenderTest.FakeStore;
import com.zw3rk.bean.storage.ImmutableDb;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The production adapter {@link SettledBlocks#of(ImmutableDb)} over a REAL mainnet block: mainnet
 * block 12,760,446 (29 transactions; provenance in {@link
 * VolatileTxTailRealBlockPhase2InvalidTest}) stored in a temp {@link ImmutableDb}.
 */
final class SettledBlocksRealBlockTest {

  private static final long BLOCK = 12_760_446L;

  private static ImmutableDb dbWithRealBlock(Path dir) throws IOException {
    String resource = "/mithril/ctx-real-data/mainnet-block-12760446-phase2-invalid.cbor";
    byte[] raw;
    try (InputStream in = SettledBlocksRealBlockTest.class.getResourceAsStream(resource)) {
      if (in == null) {
        throw new IOException("test resource not found: " + resource);
      }
      raw = in.readAllBytes();
    }
    BlockView view = BlockView.decode(raw);
    BlockHeader header = view.header();
    ImmutableDb db = new ImmutableDb(dir);
    db.append(header.blockNo(), header.slot(), view.headerHash(), view.headerCbor(), raw);
    return db;
  }

  @Test
  void theAdapterDecodesTheRealBlockToItsTwentyNineTransactions(@TempDir Path dir)
      throws IOException {
    SettledBlocks blocks = SettledBlocks.of(dbWithRealBlock(dir.resolve("db")));
    assertEquals(OptionalLong.of(BLOCK), blocks.tipBlockNo());
    BlockSource b = blocks.block(BLOCK).orElseThrow();
    assertEquals(BLOCK, b.blockNo());
    assertEquals(29, b.txHashes().size());
    assertTrue(blocks.block(BLOCK - 1).isEmpty());
  }

  @Test
  void aWindowWhoseFirstBlocksAreMissingIsBlockedWithoutAppending(@TempDir Path dir)
      throws IOException {
    SettledBlocks blocks = SettledBlocks.of(dbWithRealBlock(dir.resolve("db")));
    FakeStore store = new FakeStore(12_760_425L);
    List<String> warnings = new ArrayList<>();
    SettledRangeAppender.Result r =
        new SettledRangeAppender(store, blocks, 8, warnings::add).tick();
    assertEquals(SettledRangeAppender.State.BLOCKED, r.state());
    assertEquals(0, r.appended() + r.empty());
    assertEquals(12_760_425L, store.settledEnd());
    assertEquals(1, warnings.size());
  }
}
