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

import com.zw3rk.bean.cbor.CborWriter;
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

/** FAD-21: invalid BlockFetch ranges must not make a public responder scan or serve to tip. */
final class Regression_FAD21_blockfetch_range_preflight_cap {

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
  void rangeAtResponderCapIsServed() throws Exception {
    CountingChain chain = new CountingChain(16);
    BlockFetchClient client = connect(chain, 4);

    List<byte[]> fetched = client.fetchRange(chain.point(2), chain.point(5));

    assertEquals(4, fetched.size(), "inclusive range at the cap is still valid");
    assertEquals(4, chain.blockCalls, "only the wire-served blocks are observed as pulls");
  }

  @Test
  @Timeout(15)
  void overLimitRangeIsRejectedBeforeAnyBlockIsServed() throws Exception {
    CountingChain chain = new CountingChain(16);
    BlockFetchClient client = connect(chain, 4);

    List<byte[]> fetched = client.fetchRange(chain.point(2), chain.point(6));

    assertTrue(fetched.isEmpty(), "an over-limit responder range is rejected");
    assertEquals(0, chain.blockCalls, "range preflight must not emit observable block pulls");
    assertTrue(chain.nextHeaderCalls <= 4, "preflight stopped at the responder cap");
  }

  @Test
  @Timeout(15)
  void detachedEndpointDoesNotForceLinearScanToTip() throws Exception {
    CountingChain chain = new CountingChain(128);
    Point detached = chain.detachedPoint();
    BlockFetchClient client = connect(chain, 8);

    List<byte[]> fetched = client.fetchRange(chain.point(2), detached);

    assertTrue(fetched.isEmpty(), "a non-descendant endpoint is rejected");
    assertEquals(0, chain.blockCalls, "detached range preflight must not serve bodies");
    assertTrue(
        chain.nextHeaderCalls <= 8,
        "detached endpoint must stop at the responder cap, not scan all the way to tip");
  }

  private BlockFetchClient connect(CountingChain chain, int maxRangeBlocks) throws IOException {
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
                    "fad21-regression",
                    ProtocolViolationLog.shared(),
                    maxRangeBlocks)
                ::run);
    return new BlockFetchClient(clientMux.channel(MiniProtocolId.BLOCK_FETCH));
  }

  private static final class CountingChain implements ChainReader {
    private final List<Point> points = new ArrayList<>();
    private final List<byte[]> blocks = new ArrayList<>();
    private final Point detached;
    private int blockCalls;
    private int peekCalls;
    private int nextHeaderCalls;

    CountingChain(int n) {
      for (int i = 0; i < n; i++) {
        byte[] hash = new byte[32];
        hash[31] = (byte) i;
        points.add(Point.at(100L * i, hash));
        blocks.add(new CborWriter().writeBytes(("blk" + i).getBytes()).toByteArray());
      }
      byte[] detachedHash = new byte[32];
      detachedHash[30] = 0x21;
      detachedHash[31] = 0x21;
      detached = Point.at(999_999L, detachedHash);
    }

    Point point(int i) {
      return points.get(i);
    }

    Point detachedPoint() {
      return detached;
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
      return Optional.of(new ServedHeader(points.get(next), blocks.get(next)));
    }

    @Override
    public Optional<byte[]> block(Point point) {
      blockCalls++;
      return lookup(point);
    }

    @Override
    public Optional<byte[]> peekBlock(Point point) {
      peekCalls++;
      return lookup(point).or(() -> point.equals(detached) ? Optional.of(new byte[] {0x21}) : Optional.empty());
    }

    private Optional<byte[]> lookup(Point point) {
      int idx = points.indexOf(point);
      return idx < 0 ? Optional.empty() : Optional.of(blocks.get(idx));
    }
  }
}
