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
package com.zw3rk.bean.node.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.network.protocols.relay.RelayServer;
import com.zw3rk.bean.node.follow.FollowBlock;
import com.zw3rk.bean.node.follow.N2nFollowEngine;
import com.zw3rk.bean.node.relay.ChainDbChainReader;
import com.zw3rk.bean.node.relay.RelayChainFixtures;
import com.zw3rk.bean.node.relay.RelayChainFixtures.Blk;
import com.zw3rk.bean.node.relay.RelayFollower;
import com.zw3rk.bean.node.relay.WindowedChainReader;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

final class Regression_87_relay_ingress_deep_backfill_reconnect {

  private static final long MAGIC = 2L; // Preview

  private static byte[] nonGenesisPrev() {
    byte[] p = new byte[32];
    Arrays.fill(p, (byte) 0xAB);
    return p;
  }

  private static FollowBlock stored(Blk b) {
    return new FollowBlock(
        b.blockNo(), b.slot(), b.headerHash(), b.prevHash(), b.ns8Header(), b.body());
  }

  private static ChainDb nonGenesisProducer(Path dir, int k, int count, List<Blk> outChain) {
    ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("up")), k);
    List<Blk> chain = RelayChainFixtures.chainFrom(100, count, nonGenesisPrev(), 5_000);
    RelayChainFixtures.seed(db, chain);
    db.awaitSettled();
    outChain.addAll(chain);
    return db;
  }

  private static void await(BooleanSupplier condition, long timeoutMillis)
      throws InterruptedException {
    long deadline = System.nanoTime() + timeoutMillis * 1_000_000L;
    while (!condition.getAsBoolean()) {
      if (System.nanoTime() > deadline) {
        throw new AssertionError("condition not met within " + timeoutMillis + " ms");
      }
      Thread.sleep(20);
    }
  }

  private static Thread follow(int port, WindowedChainReader window, AtomicBoolean running) {
    return Thread.ofVirtual()
        .name("test-relay-ingress-follow")
        .start(() -> RelayFollower.follow("localhost", port, MAGIC, window, running::get, 20));
  }

  @Test
  @Timeout(30)
  void ingressDeepBackfillsAShallowlyAnchoredWindow(@TempDir Path dir) throws Exception {
    List<Blk> chain = new ArrayList<>();
    ChainDb producerDb = nonGenesisProducer(dir, 2, 6, chain); // blocks 100..105; tip 105
    assertFalse(producerDb.holdsGenesis(), "the producer is snapshot-based");
    Blk tip = chain.get(chain.size() - 1);
    Blk immutableTip = chain.get(chain.size() - 1 - 2);

    AtomicBoolean running = new AtomicBoolean(true);
    Thread follower = null;
    try (RelayServer producer =
        new RelayServer(0, MAGIC, new ChainDbChainReader(producerDb, /* relayBackfill= */ true))) {
      producer.start();

      WindowedChainReader window = new WindowedChainReader(4, 4);
      assertTrue(window.addBlock(stored(tip)), "seed the shallow tip-only window");
      assertEquals(1, window.headerCount());
      assertTrue(window.findIntersect(List.of(immutableTip.point())).isEmpty());

      follower = follow(producer.port(), window, running);
      await(() -> window.findIntersect(List.of(immutableTip.point())).isPresent(), 20_000);

      assertEquals(tip.blockNo(), window.tip().blockNo(), "window tip still follows the producer");
      assertTrue(window.findIntersect(List.of(immutableTip.point())).isPresent());
      assertTrue(window.findIntersect(List.of(Point.ORIGIN)).isEmpty(), "ADR-0020 still holds");
    } finally {
      running.set(false);
      if (follower != null) {
        follower.interrupt();
        follower.join(3_000);
      }
      producerDb.close();
    }
  }

  @Test
  @Timeout(40)
  void ingressDeepBackfillResumesPartialProgressAcrossReconnects(@TempDir Path dir)
      throws Exception {
    List<Blk> chain = new ArrayList<>();
    int k = 70;
    ChainDb producerDb = nonGenesisProducer(dir, k, 90, chain);
    assertFalse(producerDb.holdsGenesis(), "the producer is snapshot-based");
    Blk tip = chain.get(chain.size() - 1);
    Blk immutableTip = chain.get(chain.size() - 1 - k);

    AtomicBoolean running = new AtomicBoolean(true);
    Thread follower = null;
    ChainReader upstream = new ChainDbChainReader(producerDb, /* relayBackfill= */ true);
    try (RelayServer producer =
        new RelayServer(
            0,
            MAGIC,
            upstream,
            null,
            (reader, peer) ->
                new DropAfterBlocksReader(reader, N2nFollowEngine.FETCH_BATCH_BLOCKS))) {
      producer.start();

      WindowedChainReader window = new WindowedChainReader(100, 100);
      assertTrue(window.addBlock(stored(tip)), "seed the shallow near-tip window");
      follower = follow(producer.port(), window, running);

      try {
        await(() -> tip.point().equals(window.tip().point()) && window.headerCount() > 50, 30_000);
      } catch (AssertionError timedOut) {
        throw new AssertionError(
            "window tip=" + window.tip() + ", headers=" + window.headerCount(), timedOut);
      }

      assertEquals(new Tip(tip.point(), tip.blockNo()), window.tip());
      assertTrue(
          window.findIntersect(List.of(immutableTip.point())).isPresent(),
          "the initial immutable-tip anchor survived reconnects and the follow converged");
    } finally {
      running.set(false);
      if (follower != null) {
        follower.interrupt();
        follower.join(3_000);
      }
      producerDb.close();
    }
  }

  private static final class DropAfterBlocksReader implements ChainReader {
    private final ChainReader delegate;
    private final int dropAfterBlocks;
    private int servedBlocks;

    DropAfterBlocksReader(ChainReader delegate, int dropAfterBlocks) {
      this.delegate = delegate;
      this.dropAfterBlocks = dropAfterBlocks;
    }

    @Override
    public Tip tip() {
      return delegate.tip();
    }

    @Override
    public Optional<Point> findIntersect(List<Point> points) {
      return delegate.findIntersect(points);
    }

    @Override
    public Optional<ServedHeader> nextHeader(Point cursor) {
      return delegate.nextHeader(cursor);
    }

    @Override
    public Optional<byte[]> block(Point point) {
      if (servedBlocks >= dropAfterBlocks) {
        throw new RuntimeException("simulated upstream block-fetch drop");
      }
      Optional<byte[]> block = delegate.block(point);
      if (block.isPresent()) {
        servedBlocks++;
      }
      return block;
    }

    @Override
    public Optional<byte[]> peekBlock(Point point) {
      return delegate.peekBlock(point);
    }

    @Override
    public Optional<Point> rollbackPoint(Point cursor) {
      return delegate.rollbackPoint(cursor);
    }

    @Override
    public Optional<ServedHeader> awaitNextHeader(Point cursor, Duration timeout) {
      return delegate.awaitNextHeader(cursor, timeout);
    }
  }
}
