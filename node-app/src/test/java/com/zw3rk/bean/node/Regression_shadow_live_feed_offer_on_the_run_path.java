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

import com.zw3rk.bean.consensus.ChainOrder;
import com.zw3rk.bean.consensus.MultiPeerSelection;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.node.forge.PendingParent;
import com.zw3rk.bean.node.forge.PendingParentFeed;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The shadow was live on darwin-2 with {@code bean_forge_speculative_total} at zero samples and no
 * way to tell "no offer ever" from "offers that were never pending at an arm". This drives the
 * LIVE run path, {@link MultiPeerFollower#branchBuilderFor} (the fetch the reorg coordinator makes
 * for every adopted run), and asserts that a verified block that extends the tip reaches the shared
 * feed BEFORE it is adopted, that a block that does not extend the tip does not, and that every
 * outcome moves a counter.
 */
final class Regression_shadow_live_feed_offer_on_the_run_path {

  private static final long BLOCK_SIZE = 90_000L;
  private static final byte[] PARENT = filled32(0x11);

  private static byte[] filled32(int b) {
    byte[] a = new byte[32];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private final List<PendingParent> offers = new ArrayList<>();
  private final Consumer<PendingParent> subscriber = offers::add;
  private Map<String, Long> baseline = Map.of();

  @BeforeEach
  void attach() {
    baseline = ProducerWiring.SPECULATIVE_STATS.snapshot();
    PendingParentFeed.shared().clear();
    PendingParentFeed.shared().attachProducer(); // what productionForgeBody does for a shadow
    PendingParentFeed.shared().subscribe(subscriber);
  }

  @AfterEach
  void detach() {
    PendingParentFeed.shared().unsubscribe(subscriber);
    PendingParentFeed.shared().clear();
  }

  private long delta(String key) {
    return ProducerWiring.SPECULATIVE_STATS.count(key) - baseline.getOrDefault(key, 0L);
  }

  private static ChainDb chainWithTip(Path dir, byte[] tipHash) throws IOException {
    ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160);
    assertTrue(db.addBlock(new ChainDb.Block(3, 99, tipHash, new byte[32], new byte[] {1}, new byte[] {2})));
    return db;
  }

  private static MultiPeerFollower follower(ChainDb db) {
    MultiPeerFollower follower =
        new MultiPeerFollower(
            db,
            null,
            new MultiPeerSelection(ChainOrder.conway()),
            () -> {
              throw new IllegalStateException("no header validation on the run-fetch path");
            },
            8,
            addr -> {
              throw new IllegalStateException("no live connect in this unit test");
            },
            Point.ORIGIN,
            0L);
    follower.setMaxBlockBodySize(() -> 131_072L);
    follower.setMaxBlockBodySizeForSlot(slot -> 131_072L);
    return follower;
  }

  private static MultiPeerFollower.PeerSession sessionServing(byte[] block) {
    return new MultiPeerFollower.PeerSession() {
      @Override
      public com.zw3rk.bean.network.protocols.chainsync.ChainSyncMessage findIntersect(
          List<Point> points) {
        throw new UnsupportedOperationException();
      }

      @Override
      public void sendRequestNext() {
        throw new UnsupportedOperationException();
      }

      @Override
      public com.zw3rk.bean.network.protocols.chainsync.ChainSyncMessage receiveNext() {
        throw new UnsupportedOperationException();
      }

      @Override
      public List<byte[]> fetchRange(Point from, Point to) {
        return List.of(block);
      }

      @Override
      public void close() {}
    };
  }

  @Test
  void aVerifiedBlockAboveTheTipIsOfferedBeforeItIsAdopted(@TempDir Path dir) throws IOException {
    ChainDb db = chainWithTip(dir, PARENT);
    byte[] bare =
        Regression_con12_2_multipeer_follower_slot_aware_max_block_body_size.bare(
            4, 100, PARENT, BLOCK_SIZE);
    BlockHeader header =
        BlockHeader.decode(
            Regression_con12_2_multipeer_follower_slot_aware_max_block_body_size.hdr(bare));
    byte[] block =
        Regression_con12_2_multipeer_follower_slot_aware_max_block_body_size.conwayBlock(bare);

    var built = follower(db).branchBuilderFor("P", sessionServing(block)).build(List.of(header));

    assertTrue(built.isPresent(), "the run fetch succeeded");
    assertEquals(1, offers.size(), "the verified block reached the shared feed");
    PendingParent p = offers.get(0);
    assertArrayEquals(header.headerHash(), p.hash());
    assertArrayEquals(PARENT, p.prevHash());
    assertEquals(100, p.slot());
    assertEquals(0, p.txs().size(), "the transactions decode lazily, on request");
    // The block was NOT appended by the fetch: at offer time it was still pending.
    assertArrayEquals(PARENT, db.tip().orElseThrow().hash());
    assertEquals(1, delta("follow:fetched"));
    assertEquals(1, delta("follow:offered"));
  }

  @Test
  void aBlockThatDoesNotExtendTheTipIsNotOffered_andIsCounted(@TempDir Path dir)
      throws IOException {
    ChainDb db = chainWithTip(dir, PARENT);
    byte[] other = filled32(0x33);
    byte[] bare =
        Regression_con12_2_multipeer_follower_slot_aware_max_block_body_size.bare(
            4, 100, other, BLOCK_SIZE);
    BlockHeader header =
        BlockHeader.decode(
            Regression_con12_2_multipeer_follower_slot_aware_max_block_body_size.hdr(bare));
    byte[] block =
        Regression_con12_2_multipeer_follower_slot_aware_max_block_body_size.conwayBlock(bare);

    follower(db).branchBuilderFor("P", sessionServing(block)).build(List.of(header));

    assertEquals(0, offers.size());
    assertEquals(1, delta("follow:fetched"));
    assertEquals(1, delta("follow:not-above-tip"));
    assertEquals(0, delta("follow:offered"));
  }
}
