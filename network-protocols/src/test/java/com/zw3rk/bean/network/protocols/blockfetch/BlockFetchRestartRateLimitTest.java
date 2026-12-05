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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.MuxChannel;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.ProtocolViolationLog;
import com.zw3rk.bean.network.protocols.Tip;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

final class BlockFetchRestartRateLimitTest {

  @Test
  @Timeout(15)
  void cleanRestartsPreserveConnectionBudgetAndRefusalThrottle() throws Exception {
    PipedInputStream clientIn = new PipedInputStream(1 << 16);
    PipedInputStream serverIn = new PipedInputStream(1 << 16);
    Mux clientMux = new Mux(new StreamBearer(clientIn, new PipedOutputStream(serverIn)));
    Mux serverMux = new Mux(new StreamBearer(serverIn, new PipedOutputStream(clientIn)));
    Thread serving = null;
    try {
      clientMux.start();
      serverMux.start();
      ByteRateLimiter limiter = new ByteRateLimiter(4_096, 1_000, () -> 0L);
      OneBlockChain chain = new OneBlockChain();
      BlockFetchServer server =
          new BlockFetchServer(
              serverMux.responderChannel(MiniProtocolId.BLOCK_FETCH),
              chain,
              "peer",
              ProtocolViolationLog.shared(),
              1,
              4_096,
              limiter);
      assertTrue(server.capExceededLogDue(0));
      serving = Thread.ofVirtual().start(server::runRestartingOnCleanExit);
      MuxChannel channel = clientMux.channel(MiniProtocolId.BLOCK_FETCH);
      BlockFetchClient client = new BlockFetchClient(channel);
      for (int cycle = 0; cycle < 4; cycle++) {
        assertEquals(1, client.fetchRange(chain.point, chain.point).size());
        channel.send(BlockFetch.clientDone());
      }
      // The clock never advances: the four sessions must spend exactly one shared burst.
      assertEquals(1_000_000L, limiter.reserve(1));
      assertFalse(server.capExceededLogDue(1), "ClientDone must not reset refusal throttling");
    } finally {
      clientMux.close();
      serverMux.close();
      if (serving != null) {
        serving.join(2_000);
        assertFalse(serving.isAlive(), "closing the bearer must end the restart loop");
      }
    }
  }

  private static final class OneBlockChain implements ChainReader {
    private final Point point = Point.at(1, new byte[32]);
    private final byte[] body = new byte[1_024];

    @Override
    public Tip tip() {
      return new Tip(point, 0);
    }

    @Override
    public Optional<Point> findIntersect(List<Point> candidates) {
      return candidates.stream().filter(point::equals).findFirst();
    }

    @Override
    public Optional<ServedHeader> nextHeader(Point cursor) {
      return cursor.isOrigin() ? Optional.of(new ServedHeader(point, body)) : Optional.empty();
    }

    @Override
    public Optional<byte[]> block(Point requested) {
      return point.equals(requested) ? Optional.of(body) : Optional.empty();
    }

    @Override
    public OptionalLong blockSize(Point requested) {
      return point.equals(requested) ? OptionalLong.of(body.length) : OptionalLong.empty();
    }
  }
}
