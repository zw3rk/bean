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
package com.zw3rk.bean.node.relay;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.protocols.relay.RelayServer;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * Phase-1 (2026-07-17 relay-freshness RCA): {@link RelayFollower#followNetwork} keeps a relay's
 * served window FRESH by following a public network node. Where the current relay only advances the
 * window on the producer's forge-triggered block-push (so it froze between forges and a leader
 * could not intersect it), a network follow tracks the canonical tip. This drives {@code
 * followNetwork} against a real {@link RelayServer} serving a Conway fixture chain and asserts the
 * window reaches the served tip — the freshness the spike showed against the live bootstrap, now
 * deterministic.
 *
 * <p>{@code followNetwork} uses the shared-window {@link
 * com.zw3rk.bean.node.follow.FollowPolicy#networkFollow networkFollow policy} (re-anchor to
 * the leading tip, so a crypto-free relay never grinds pre-Conway history from an ORIGIN intersect),
 * so it co-writes the window with the egress block-push exactly as {@link RelaySwarm} does (re-anchor
 * forward, never wipe). The second test drives TWO concurrent follows into one window (the fanout:
 * "follow multiple upstreams for a tighter tip") and asserts the co-write is safe.
 */
final class RelayNetworkFollowTest {

  private static final long MAGIC = 2L; // preview

  @Test
  @Timeout(30)
  void followNetworkFillsTheWindowToTheServedTip(@TempDir Path dir) throws Exception {
    List<RelayChainFixtures.Blk> chain = RelayChainFixtures.chain(8);
    ChainDb chainDb = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2);
    RelayChainFixtures.seed(chainDb, chain);
    long servedTipBlockNo = chain.get(chain.size() - 1).blockNo();

    AtomicBoolean running = new AtomicBoolean(true);
    try (RelayServer relay = new RelayServer(0, MAGIC, new ChainDbChainReader(chainDb))) {
      relay.start();
      WindowedChainReader window = new WindowedChainReader(2500, 2500);

      Thread follower =
          Thread.ofVirtual()
              .name("network-follow-test")
              .start(
                  () ->
                      RelayFollower.followNetwork(
                          "localhost", relay.port(), MAGIC, window, running::get, 200L));

      // The network follow should carry the window up to the served tip (fresh), not leave it
      // empty.
      awaitTrue(
          () -> !window.tip().point().isOrigin() && window.tip().blockNo() == servedTipBlockNo,
          20_000L);

      assertTrue(window.headerCount() > 0, "network follow filled the window (not empty)");
      assertEquals(
          servedTipBlockNo,
          window.tip().blockNo(),
          "network follow carried the window to the served (canonical) tip — fresh");

      running.set(false);
      follower.interrupt();
      follower.join(5_000);
    }
  }

  /**
   * Fanout ("follow multiple upstreams for a tighter tip"): TWO concurrent network-follows co-write
   * ONE shared window. The official bootstrap hostname load-balances over several regional relay
   * IPs, so the relay follows a bounded subset of them at once — whichever peer delivers a block
   * first advances the window. This asserts the co-write is SAFE — two writers carry the shared
   * window to the served tip and never empty or corrupt it — the multi-writer property the
   * production swarm already relies on (each machine follows every sibling into one window), here
   * made deterministic for the network-follow fanout.
   */
  @Test
  @Timeout(30)
  void twoConcurrentFollowsCoWriteTheWindowToTheServedTip(@TempDir Path dir) throws Exception {
    List<RelayChainFixtures.Blk> chain = RelayChainFixtures.chain(8);
    ChainDb chainDb = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2);
    RelayChainFixtures.seed(chainDb, chain);
    long servedTipBlockNo = chain.get(chain.size() - 1).blockNo();

    AtomicBoolean running = new AtomicBoolean(true);
    // Two independent upstreams serving the same canonical chain (as the play.dev relays do).
    try (RelayServer upstreamA = new RelayServer(0, MAGIC, new ChainDbChainReader(chainDb));
        RelayServer upstreamB = new RelayServer(0, MAGIC, new ChainDbChainReader(chainDb))) {
      upstreamA.start();
      upstreamB.start();
      WindowedChainReader window = new WindowedChainReader(2500, 2500);

      Thread followA =
          Thread.ofVirtual()
              .name("network-follow-A")
              .start(
                  () ->
                      RelayFollower.followNetwork(
                          "localhost", upstreamA.port(), MAGIC, window, running::get, 200L));
      Thread followB =
          Thread.ofVirtual()
              .name("network-follow-B")
              .start(
                  () ->
                      RelayFollower.followNetwork(
                          "localhost", upstreamB.port(), MAGIC, window, running::get, 200L));

      awaitTrue(
          () -> !window.tip().point().isOrigin() && window.tip().blockNo() == servedTipBlockNo,
          20_000L);

      assertTrue(window.headerCount() > 0, "two co-writing follows filled the window (not empty)");
      assertEquals(
          servedTipBlockNo,
          window.tip().blockNo(),
          "two concurrent follows carried the shared window to the served tip — never emptied it");

      running.set(false);
      followA.interrupt();
      followB.interrupt();
      followA.join(5_000);
      followB.join(5_000);
    }
  }

  private static void awaitTrue(java.util.function.BooleanSupplier cond, long timeoutMillis)
      throws InterruptedException {
    long deadline = System.nanoTime() + timeoutMillis * 1_000_000L;
    while (!cond.getAsBoolean() && System.nanoTime() < deadline) {
      Thread.sleep(50L);
    }
  }
}
