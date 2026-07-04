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
package com.zw3rk.bean.network.protocols.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.ProtocolViolationLog;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.network.protocols.blockfetch.BlockFetchClient;
import com.zw3rk.bean.network.protocols.blockfetch.BlockFetchServer;
import java.io.IOException;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** FAD-14: public BlockFetch responders must cap response bytes as well as block count. */
final class Regression_FAD14_blockfetch_response_byte_budget {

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
  @Timeout(15)
  void rangeAtByteBudgetIsServed() throws Exception {
    SizedChain chain = new SizedChain(5, 128);
    BlockFetchClient client = connect(chain, 16, 256);

    List<byte[]> fetched = client.fetchRange(chain.point(1), chain.point(2));

    assertEquals(2, fetched.size(), "the inclusive range fits exactly inside the byte budget");
    assertEquals(2, chain.blockCalls, "only the wire-served blocks are counted as pulls");
  }

  @Test
  @Timeout(15)
  void overBudgetRangeIsRejectedBeforeAnyBlockIsServed() throws Exception {
    SizedChain chain = new SizedChain(6, 128);
    BlockFetchClient client = connect(chain, 16, 256);

    List<byte[]> fetched = client.fetchRange(chain.point(1), chain.point(3));

    assertTrue(fetched.isEmpty(), "an over-byte-budget responder range is rejected");
    assertEquals(0, chain.blockCalls, "byte preflight must not emit observable block pulls");
    assertTrue(chain.nextHeaderCalls <= 2, "preflight stops when the byte cap is exceeded");
  }

  @Test
  @Timeout(15)
  void singleOversizedBlockIsRejected() throws Exception {
    SizedChain chain = new SizedChain(3, 257);
    BlockFetchClient client = connect(chain, 16, 256);

    List<byte[]> fetched = client.fetchRange(chain.point(1), chain.point(1));

    assertTrue(fetched.isEmpty(), "one block larger than the peer budget is refused");
    assertEquals(0, chain.blockCalls, "oversized single-block ranges are rejected in preflight");
  }

  private BlockFetchClient connect(SizedChain chain, int maxRangeBlocks, long maxRangeBytes)
      throws IOException {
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
                    "fad14-regression",
                    ProtocolViolationLog.shared(),
                    maxRangeBlocks,
                    maxRangeBytes)
                ::run);
    return new BlockFetchClient(clientMux.channel(MiniProtocolId.BLOCK_FETCH));
  }

  private static final class SizedChain implements ChainReader {
    private final List<Point> points = new ArrayList<>();
    private final List<byte[]> blocks = new ArrayList<>();
    private int blockCalls;
    private int nextHeaderCalls;

    SizedChain(int n, int blockBytes) {
      for (int i = 0; i < n; i++) {
        byte[] hash = new byte[32];
        hash[31] = (byte) i;
        points.add(Point.at(100L * i, hash));
        byte[] body = new byte[blockBytes];
        body[0] = (byte) i;
        blocks.add(body);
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
      return candidates.stream().filter(points::contains).reduce((first, second) -> second);
    }

    @Override
    public Optional<ServedHeader> nextHeader(Point cursor) {
      nextHeaderCalls++;
      int idx = cursor.isOrigin() ? -1 : points.indexOf(cursor);
      int next = idx + 1;
      if (idx < -1 || next >= points.size()) {
        return Optional.empty();
      }
      return Optional.of(new ServedHeader(points.get(next), new byte[] {(byte) next}));
    }

    @Override
    public Optional<byte[]> block(Point point) {
      blockCalls++;
      return lookup(point);
    }

    @Override
    public Optional<byte[]> peekBlock(Point point) {
      return lookup(point);
    }

    private Optional<byte[]> lookup(Point point) {
      int idx = points.indexOf(point);
      return idx < 0 ? Optional.empty() : Optional.of(blocks.get(idx));
    }
  }
}
