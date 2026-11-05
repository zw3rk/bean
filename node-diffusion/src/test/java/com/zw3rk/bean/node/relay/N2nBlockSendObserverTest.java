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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.network.protocols.blockfetch.BlockFetchClient;
import com.zw3rk.bean.network.protocols.blockfetch.BlockFetchSendObservers;
import com.zw3rk.bean.network.protocols.blockfetch.BlockFetchServer;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** S3: N2nResponders passes the mux peer label into the installed send observer. */
final class N2nBlockSendObserverTest {

  private ServerSocket listener;
  private Mux ourMux;
  private Mux peerMux;

  @AfterEach
  void tearDown() throws IOException {
    BlockFetchSendObservers.reset();
    if (ourMux != null) {
      ourMux.close();
    }
    if (peerMux != null) {
      peerMux.close();
    }
    if (listener != null) {
      listener.close();
    }
  }

  @Test
  @Timeout(15)
  void duplexResponderUsesTheInstalledObserver() throws Exception {
    listener = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
    Socket ours = new Socket(InetAddress.getLoopbackAddress(), listener.getLocalPort());
    Socket theirs = listener.accept();
    ourMux = new Mux(new StreamBearer(ours.getInputStream(), ours.getOutputStream()));
    peerMux = new Mux(new StreamBearer(theirs.getInputStream(), theirs.getOutputStream()));
    ourMux.peerLabel("n2n-peer");
    ourMux.start();
    peerMux.start();

    Chain chain = new Chain();
    List<String> peers = new CopyOnWriteArrayList<>();
    List<byte[]> hashes = new CopyOnWriteArrayList<>();
    BlockFetchSendObservers.install(
        peer -> {
          peers.add(peer);
          return new BlockFetchServer.SendObserver() {
            @Override
            public void sendingBlock(byte[] blockHash) {
              hashes.add(blockHash == null ? null : blockHash.clone());
            }
          };
        });
    N2nResponders.start(ourMux, chain, null);
    List<byte[]> fetched =
        new BlockFetchClient(peerMux.channel(MiniProtocolId.BLOCK_FETCH))
            .fetchRange(chain.point(0), chain.point(1));
    assertEquals(2, fetched.size());
    assertEquals(List.of("n2n-peer"), peers);
    assertEquals(2, hashes.size());
    assertArrayEquals(chain.point(0).hash(), hashes.get(0));
    assertArrayEquals(chain.point(1).hash(), hashes.get(1));
  }

  private static final class Chain implements ChainReader {
    private final List<Point> points = new ArrayList<>();
    private final List<byte[]> blocks = new ArrayList<>();

    Chain() {
      for (int i = 0; i < 2; i++) {
        byte[] hash = new byte[32];
        hash[31] = (byte) (i + 1);
        points.add(Point.at(100L * (i + 1), hash));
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
      return Optional.of(Point.ORIGIN);
    }

    @Override
    public Optional<ServedHeader> nextHeader(Point cursor) {
      int idx = cursor.isOrigin() ? -1 : points.indexOf(cursor);
      if (idx < 0 && !cursor.isOrigin()) {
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
}
