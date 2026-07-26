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

import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.node.DiffusionObserver;
import com.zw3rk.bean.node.DiffusionPath;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * Regression for DIFF-2 (task #194, {@code
 * lode/reports/2026-07-13-node-relay-sentry-deep-review.md}).
 *
 * <p>{@link com.zw3rk.bean.network.protocols.blockfetch.BlockFetchServer} preflights every
 * body in a range via {@link ChainReader#peekBlock} <em>before</em> serving it via {@link
 * ChainReader#block}. The relay's outermost per-connection decorator {@link
 * ParkTrackingChainReader} used to inherit the {@link ChainReader} interface default {@code
 * peekBlock(p) -> block(p)}, which — dispatched on the decorator — routed straight into {@code
 * ParkTrackingChainReader.block -> LoggingChainReader.block -> DiffusionObserver.onPull}. So every
 * served block was counted as a wire pull <b>twice</b> (once on preflight, once on serve), and a
 * range refused mid-preflight recorded phantom pulls for blocks never sent — inflating the
 * relay-diffusion CSV we steer adoption work by.
 *
 * <p>The fix forwards {@code peekBlock} to the delegate so the non-observing preflight path never
 * reaches the counting {@code onPull} hook. This test builds the exact production decorator stack
 * ({@link RelayService#perPeerDiffusionReader}: {@code ParkTrackingChainReader} over {@code
 * LoggingChainReader} over the window) over a counting spy and asserts that {@code peekBlock}
 * records <b>zero</b> pulls while only a real {@code block} serve increments the counter. It also
 * guards the PERF-17 class: a future decorator silently reintroducing a peek→block fall-through.
 */
final class Regression_194_diff2_peekblock_no_pull_doublecount {

  /**
   * A stand-in for the relay's shared window: serves a body for any point. It counts {@code block}
   * vs {@code peekBlock} separately and overrides {@code peekBlock} to read WITHOUT touching the
   * block counter — a non-observing availability probe, exactly what the preflight wants. The
   * production window's {@code block} is likewise non-observing (only {@code
   * LoggingChainReader.block} feeds {@code onPull}), so the load-bearing invariant is the {@code
   * onPull} count below.
   */
  private static final class CountingWindow implements ChainReader {
    final AtomicInteger blockCalls = new AtomicInteger();
    final AtomicInteger peekCalls = new AtomicInteger();

    @Override
    public Tip tip() {
      return new Tip(Point.ORIGIN, 0);
    }

    @Override
    public Optional<Point> findIntersect(List<Point> points) {
      return Optional.of(Point.ORIGIN);
    }

    @Override
    public Optional<ChainReader.ServedHeader> nextHeader(Point cursor) {
      return Optional.empty();
    }

    @Override
    public Optional<byte[]> block(Point point) {
      blockCalls.incrementAndGet();
      return Optional.of(new byte[] {(byte) point.slotNo()});
    }

    @Override
    public Optional<byte[]> peekBlock(Point point) {
      peekCalls.incrementAndGet();
      return Optional.of(new byte[] {(byte) point.slotNo()});
    }
  }

  /** Counts diffusion pulls — the exact quantity written to the relay-diffusion CSV. */
  private static final class PullCounter implements DiffusionObserver {
    final AtomicInteger pulls = new AtomicInteger();

    @Override
    public void onPull(byte[] blockHash, long slot, String peer, DiffusionPath path) {
      pulls.incrementAndGet();
    }
  }

  @Test
  void peekBlockPreflightRecordsNoPullThroughTheRelayDecoratorChain() {
    CountingWindow window = new CountingWindow();
    PullCounter pulls = new PullCounter();
    // The EXACT production stack: ParkTrackingChainReader over LoggingChainReader over the window.
    ChainReader reader =
        RelayService.perPeerDiffusionReader(
            window, "inbound:1.2.3.4:3001", new RelayPeerRegistry(), pulls);

    // BlockFetchServer.contiguousAvailablePoints preflights each body via peekBlock. Ten preflight
    // probes must not look like ten wire pulls.
    for (int i = 0; i < 10; i++) {
      Optional<byte[]> peeked = reader.peekBlock(Point.at(100 + i, new byte[32]));
      assertTrue(
          peeked.isPresent(), "preflight still resolves the body (availability check works)");
    }

    assertEquals(0, pulls.pulls.get(), "peekBlock preflight must record ZERO diffusion pulls");
    assertEquals(
        0,
        window.blockCalls.get(),
        "peekBlock must NOT route through the counting block() path (no double read/count)");
    assertEquals(
        10, window.peekCalls.get(), "peekBlock forwards to the window's non-observing peek");

    // A real BlockFetch serve — and only that — is a wire pull.
    Optional<byte[]> served = reader.block(Point.at(200, new byte[32]));
    assertTrue(served.isPresent(), "the real serve returns the body");
    assertEquals(1, pulls.pulls.get(), "exactly one pull per real block() serve — no double count");
    assertEquals(1, window.blockCalls.get(), "the real serve reads the window exactly once");
  }
}
