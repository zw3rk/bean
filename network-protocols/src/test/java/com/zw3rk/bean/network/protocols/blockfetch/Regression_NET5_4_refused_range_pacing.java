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
package com.zw3rk.bean.network.protocols.blockfetch;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.ProtocolViolationLog;
import com.zw3rk.bean.network.protocols.Tip;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * NET5-4: a refused {@code MsgRequestRange} ({@code CapExceeded} or {@code NotOnChain}) still pays
 * for the headers {@code preflight} walked. Without the charge a peer pipelines back-to-back
 * ~70-byte requests that each walk up to 4,096 headers before failing, with zero {@code paceFor}
 * delay and an unthrottled {@code INFO} log per refusal.
 *
 * <p>Each pacing sub-test drives exactly one refused fetch against a fresh server and makes exactly
 * one limiter probe: a {@code reserve} that cannot be satisfied zeroes the bucket, so a second
 * probe on the same limiter could never observe the post-refusal balance.
 */
final class Regression_NET5_4_refused_range_pacing {

  private Mux clientMux;
  private Mux serverMux;

  @AfterEach
  void tearDown() {
    closeMuxes();
  }

  /** A 4-block chain; unknown cursors miss (no origin-style fallthrough). */
  private static final class Chain implements ChainReader {
    private final List<Point> points = new ArrayList<>();
    private final List<byte[]> blocks = new ArrayList<>();

    Chain() {
      for (int i = 0; i < 4; i++) {
        byte[] hash = new byte[32];
        hash[31] = (byte) i;
        points.add(Point.at(100L * i, hash));
        blocks.add(new byte[] {(byte) i});
      }
    }

    Point point(int i) {
      return points.get(i);
    }

    @Override
    public Tip tip() {
      return new Tip(points.get(points.size() - 1), points.size() - 1);
    }

    @Override
    public Optional<Point> findIntersect(List<Point> candidates) {
      return candidates.stream().filter(points::contains).findFirst();
    }

    @Override
    public Optional<ServedHeader> nextHeader(Point cursor) {
      int idx = cursor.isOrigin() ? -1 : points.indexOf(cursor);
      if (idx < 0) {
        return Optional.empty();
      }
      int next = idx + 1;
      if (next >= points.size()) {
        return Optional.empty();
      }
      return Optional.of(new ServedHeader(points.get(next), blocks.get(next)));
    }

    @Override
    public Optional<byte[]> block(Point point) {
      int idx = points.indexOf(point);
      return idx < 0 ? Optional.empty() : Optional.of(blocks.get(idx));
    }
  }

  private void closeMuxes() {
    if (clientMux != null) {
      clientMux.close();
      clientMux = null;
    }
    if (serverMux != null) {
      serverMux.close();
      serverMux = null;
    }
  }

  private BlockFetchClient connect(
      Chain chain, int maxRangeBlocks, long maxRangeBytes, ByteRateLimiter limiter)
      throws Exception {
    PipedInputStream clientIn = new PipedInputStream(1 << 16);
    PipedInputStream serverIn = new PipedInputStream(1 << 16);
    clientMux = new Mux(new StreamBearer(clientIn, new PipedOutputStream(serverIn)));
    serverMux = new Mux(new StreamBearer(serverIn, new PipedOutputStream(clientIn)));
    clientMux.start();
    serverMux.start();
    Thread.ofVirtual()
        .start(
            new BlockFetchServer(
                    serverMux.responderChannel(MiniProtocolId.BLOCK_FETCH),
                    chain,
                    "peer",
                    ProtocolViolationLog.shared(),
                    maxRangeBlocks,
                    maxRangeBytes,
                    limiter)
                ::run);
    return new BlockFetchClient(clientMux.channel(MiniProtocolId.BLOCK_FETCH));
  }

  /**
   * One refused fetch against a fresh paced server: a frozen clock means no refill, so the returned
   * limiter's balance is exactly {@code 10_000} minus the refusal charge.
   */
  private ByteRateLimiter serveRefused(Chain chain, Point from, Point to, int maxRangeBlocks)
      throws Exception {
    AtomicLong now = new AtomicLong(0);
    ByteRateLimiter limiter = new ByteRateLimiter(10_000, 1_000, now::get);
    BlockFetchClient client = connect(chain, maxRangeBlocks, 8L * 1024 * 1024, limiter);
    try {
      assertTrue(client.fetchRange(from, to).isEmpty(), "a refused range answers MsgNoBlocks");
    } finally {
      closeMuxes();
    }
    return limiter;
  }

  @Test
  @Timeout(60)
  void capExceededRefusalDebitsLessThanTheFullBurst() throws Exception {
    Chain chain = new Chain();
    // Over the 2-block cap after walking 2 headers: charge max(1024, 2 * 1024) = 2048,
    // leaving 7952 — one byte past that must wait at 1000 B/s.
    ByteRateLimiter limiter = serveRefused(chain, chain.point(0), chain.point(3), 2);
    assertTrue(
        limiter.reserve(7_953) > 0,
        "one byte past the remaining 7952 must wait: the refusal debited 2048");
  }

  @Test
  @Timeout(60)
  void capExceededRefusalLeavesTheExactBalance() throws Exception {
    Chain chain = new Chain();
    ByteRateLimiter limiter = serveRefused(chain, chain.point(0), chain.point(3), 2);
    assertEquals(0, limiter.reserve(7_952), "the remaining balance is exactly 7952");
  }

  @Test
  @Timeout(60)
  void notOnChainRefusalDebitsLessThanTheFullBurst() throws Exception {
    // Off-chain after walking 1 header: charge max(1024, 1 * 1024) = 1024, leaving 8976.
    ByteRateLimiter limiter =
        serveRefused(new Chain(), Point.at(999, new byte[32]), Point.at(1000, new byte[32]), 4_096);
    assertTrue(
        limiter.reserve(8_977) > 0,
        "one byte past the remaining 8976 must wait: the refusal debited 1024");
  }

  @Test
  @Timeout(60)
  void notOnChainRefusalLeavesTheExactBalance() throws Exception {
    ByteRateLimiter limiter =
        serveRefused(new Chain(), Point.at(999, new byte[32]), Point.at(1000, new byte[32]), 4_096);
    assertEquals(0, limiter.reserve(8_976), "the remaining balance is exactly 8976");
  }

  @Test
  void preflightRecordsHeadersWalked() {
    Chain chain = new Chain();
    BlockFetchServer capped =
        new BlockFetchServer(null, chain, "peer", ProtocolViolationLog.shared(), 2);

    var over = capped.preflight(new BlockFetchRequest.RequestRange(chain.point(0), chain.point(3)));
    assertInstanceOf(
        BlockFetchServer.RangePreflight.CapExceeded.class, over, "over-cap range refuses");
    assertEquals(
        2,
        ((BlockFetchServer.RangePreflight.CapExceeded) over).headersWalked(),
        "CapExceeded records the walked headers");

    BlockFetchServer server =
        new BlockFetchServer(null, chain, "peer", ProtocolViolationLog.shared(), 4_096);
    var missing =
        server.preflight(
            new BlockFetchRequest.RequestRange(
                Point.at(999, new byte[32]), Point.at(1000, new byte[32])));
    assertInstanceOf(
        BlockFetchServer.RangePreflight.NotOnChain.class, missing, "off-chain range refuses");
    assertEquals(
        1,
        ((BlockFetchServer.RangePreflight.NotOnChain) missing).headersWalked(),
        "NotOnChain records the walked headers");

    var served =
        server.preflight(new BlockFetchRequest.RequestRange(chain.point(1), chain.point(3)));
    assertInstanceOf(
        BlockFetchServer.RangePreflight.Serve.class, served, "an in-cap range still serves");
  }

  @Test
  void refusedCostIsOneKibiPerHeaderFlooredAtOneKibi() {
    assertEquals(1024L, BlockFetchServer.refusedCost(0), "a zero-walk refusal still pays 1 KiB");
    assertEquals(1024L, BlockFetchServer.refusedCost(1));
    assertEquals(4096L, BlockFetchServer.refusedCost(4));
    assertEquals(4_096L * 1024L, BlockFetchServer.refusedCost(4_096));
  }

  @Test
  void capExceededLogsAreRateLimited() {
    BlockFetchServer server =
        new BlockFetchServer(null, new Chain(), "peer", ProtocolViolationLog.shared(), 2);
    long t0 = 1_000_000_000L;
    assertTrue(server.capExceededLogDue(t0), "the first refusal logs");
    assertFalse(server.capExceededLogDue(t0 + 1), "an immediate repeat is throttled");
    assertFalse(
        server.capExceededLogDue(t0 + 29_999_999_999L), "still throttled before the interval");
    assertTrue(server.capExceededLogDue(t0 + 30_000_000_000L), "logs again after the interval");
  }
}
