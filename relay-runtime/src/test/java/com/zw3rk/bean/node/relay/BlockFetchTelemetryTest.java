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

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.network.protocols.blockfetch.BlockFetchClient;
import com.zw3rk.bean.network.protocols.blockfetch.BlockFetchServer;
import com.zw3rk.bean.node.DiffusionObserver;
import java.io.IOException;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** FAD-16: BlockFetch preflight must not be counted as peer pull telemetry. */
final class BlockFetchTelemetryTest {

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

  private BlockFetchClient connect(ChainReader chain) throws IOException {
    PipedInputStream clientIn = new PipedInputStream(1 << 16);
    PipedInputStream serverIn = new PipedInputStream(1 << 16);
    clientMux = new Mux(new StreamBearer(clientIn, new PipedOutputStream(serverIn)));
    serverMux = new Mux(new StreamBearer(serverIn, new PipedOutputStream(clientIn)));
    clientMux.start();
    serverMux.start();
    Thread.ofVirtual()
        .start(
            new BlockFetchServer(serverMux.responderChannel(MiniProtocolId.BLOCK_FETCH), chain)
                ::run);
    return new BlockFetchClient(clientMux.channel(MiniProtocolId.BLOCK_FETCH));
  }

  @Test
  @Timeout(15)
  void completeRangeRecordsExactlyOnePullPerServedBlock() throws IOException {
    FakeChain chain = new FakeChain(5);
    List<Long> pulls = new CopyOnWriteArrayList<>();
    LoggingChainReader observed =
        new LoggingChainReader(
            chain,
            "peer",
            new DiffusionObserver() {
              @Override
              public void onPull(byte[] hash, long slot, String peer) {
                pulls.add(slot);
              }
            });
    BlockFetchClient client = connect(observed);

    List<byte[]> fetched = client.fetchRange(chain.point(1), chain.point(3));

    assertEquals(3, fetched.size(), "the wire range is served");
    assertEquals(List.of(100L, 200L, 300L), pulls, "one pull per block actually sent");
    assertEquals(4, chain.peekCalls, "range preflight checks both endpoints and each served block");
    assertEquals(3, chain.blockCalls, "send loop reads each body once");
  }

  @Test
  @Timeout(15)
  void failedRangeRecordsNoPulls() throws IOException {
    FakeChain chain = new FakeChain(5, 2);
    List<Long> pulls = new CopyOnWriteArrayList<>();
    LoggingChainReader observed =
        new LoggingChainReader(
            chain,
            "peer",
            new DiffusionObserver() {
              @Override
              public void onPull(byte[] hash, long slot, String peer) {
                pulls.add(slot);
              }
            });
    BlockFetchClient client = connect(observed);

    List<byte[]> fetched = client.fetchRange(chain.point(1), chain.point(3));

    assertTrue(fetched.isEmpty(), "the server advertises no blocks for a sparse range");
    assertTrue(pulls.isEmpty(), "preflight checks are not reported as peer pulls");
    assertEquals(3, chain.peekCalls, "preflight stopped at the missing interior body");
    assertEquals(0, chain.blockCalls, "no body was wire-served");
  }

  private static final class FakeChain implements ChainReader {
    private final List<Point> points = new ArrayList<>();
    private final List<byte[]> blocks = new ArrayList<>();
    private final Set<Integer> missingBodies = new HashSet<>();
    int blockCalls;
    int peekCalls;

    FakeChain(int n, int... missingBodies) {
      for (int missing : missingBodies) {
        this.missingBodies.add(missing);
      }
      for (int i = 0; i < n; i++) {
        byte[] hash = new byte[32];
        hash[31] = (byte) i;
        points.add(Point.at(100L * i, hash));
        blocks.add(new CborWriter().writeBytes(("blk" + i).getBytes()).toByteArray());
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
      Point best = null;
      int bestIdx = -1;
      for (Point candidate : candidates) {
        int idx = points.indexOf(candidate);
        if (idx > bestIdx) {
          bestIdx = idx;
          best = candidate;
        }
      }
      return Optional.ofNullable(best);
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
      blockCalls++;
      return body(point);
    }

    @Override
    public Optional<byte[]> peekBlock(Point point) {
      peekCalls++;
      return body(point);
    }

    private Optional<byte[]> body(Point point) {
      int idx = points.indexOf(point);
      return idx < 0 || missingBodies.contains(idx)
          ? Optional.empty()
          : Optional.of(blocks.get(idx));
    }
  }
}
