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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.ChainReader.ServedHeader;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.ProtocolViolationLog;
import com.zw3rk.bean.network.protocols.Tip;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * NET-16: the BlockFetch responder paces sustained bulk serving per peer. Without the fix
 * back-to-back ~70-byte {@code RequestRange} frames elicited 8 MiB batches at line rate with no
 * per-peer limit; now serving past the burst budget sleeps at the bounded rate (pacing keeps sync
 * correct — every block is still served — instead of refusing).
 */
final class Regression_net16_blockfetch_serve_rate {

  private Mux clientMux;
  private Mux serverMux;

  @AfterEach
  void tearDown() {
    if (clientMux != null) {
      clientMux.close();
    }
    if (serverMux != null) {
      serverMux.close();
    }
  }

  @Test
  void tokenBucketBurstsThenPaces() {
    AtomicLong now = new AtomicLong(0);
    ByteRateLimiter limiter = new ByteRateLimiter(1_000, 1_000, now::get);
    assertEquals(0, limiter.reserve(600), "within burst: no wait");
    assertEquals(0, limiter.reserve(400), "burst exactly spent: no wait");
    long waitNanos = limiter.reserve(500);
    assertTrue(
        waitNanos >= 499_000_000L && waitNanos <= 501_000_000L,
        "500 overdrawn bytes at 1000 B/s waits ~500 ms, got " + waitNanos + " ns");
    now.addAndGet(500_000_000L);
    assertEquals(0, limiter.reserve(500), "after the wait elapses: no further wait");
  }

  /** A 4-block chain of ~800-byte bodies. */
  private static final class BigChain implements ChainReader {
    private final List<Point> points = new ArrayList<>();
    private final List<byte[]> blocks = new ArrayList<>();

    BigChain() {
      for (int i = 0; i < 4; i++) {
        byte[] hash = new byte[32];
        hash[31] = (byte) i;
        points.add(Point.at(100L * i, hash));
        byte[] block = new byte[800 + i];
        Arrays.fill(block, (byte) (i + 1));
        blocks.add(block);
      }
    }

    @Override
    public Tip tip() {
      return new Tip(points.get(points.size() - 1), points.size() - 1);
    }

    @Override
    public Optional<Point> findIntersect(List<Point> candidates) {
      return Optional.of(points.get(0));
    }

    @Override
    public Optional<ServedHeader> nextHeader(Point cursor) {
      int idx = cursor.isOrigin() ? -1 : points.indexOf(cursor);
      int next = idx + 1;
      if (idx < -1 || next >= points.size()) {
        return Optional.empty();
      }
      return Optional.of(new ServedHeader(points.get(next), blocks.get(next)));
    }

    @Override
    public Optional<byte[]> block(Point point) {
      int idx = points.indexOf(point);
      return idx < 0 ? Optional.empty() : Optional.of(blocks.get(idx));
    }

    @Override
    public OptionalLong blockSize(Point point) {
      int idx = points.indexOf(point);
      return idx < 0 ? OptionalLong.empty() : OptionalLong.of(blocks.get(idx).length);
    }
  }

  @Test
  @Timeout(60)
  void sustainedBulkServingIsPacedNotRefused() throws Exception {
    BigChain chain = new BigChain();
    PipedInputStream clientIn = new PipedInputStream(1 << 16);
    PipedInputStream serverIn = new PipedInputStream(1 << 16);
    clientMux = new Mux(new StreamBearer(clientIn, new PipedOutputStream(serverIn)));
    serverMux = new Mux(new StreamBearer(serverIn, new PipedOutputStream(clientIn)));
    clientMux.start();
    serverMux.start();
    // Burst 1000 bytes, then 2000 B/s: the ~2400-byte batch must sleep ~700 ms.
    ByteRateLimiter limiter = new ByteRateLimiter(1_000, 2_000, System::nanoTime);
    Thread server =
        Thread.ofVirtual()
            .start(
                new BlockFetchServer(
                        serverMux.responderChannel(MiniProtocolId.BLOCK_FETCH),
                        chain,
                        "peer",
                        ProtocolViolationLog.shared(),
                        4_096,
                        8L * 1024 * 1024,
                        limiter)
                    ::run);
    BlockFetchClient client = new BlockFetchClient(clientMux.channel(MiniProtocolId.BLOCK_FETCH));
    long startNanos = System.nanoTime();
    List<byte[]> fetched = client.fetchRange(chain.points.get(0), chain.points.get(2));
    long elapsedMillis = (System.nanoTime() - startNanos) / 1_000_000L;
    assertEquals(3, fetched.size(), "pacing serves every block — nothing is refused");
    assertTrue(
        elapsedMillis >= 400,
        "a ~2.4 kB batch past the 1 kB burst at 2 kB/s must be paced ~700 ms, took "
            + elapsedMillis
            + " ms");
    server.join(5_000);
  }
}
