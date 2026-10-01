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
package com.zw3rk.bean.node.localclient;

import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.PeerThreadFailures;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.handshake.NodeToClientHandshake;
import com.zw3rk.bean.network.protocols.localstatequery.LocalStateQuery;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.channels.Channels;
import java.nio.channels.SocketChannel;
import java.nio.file.Path;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * WS78: an {@link Error} in a local client's mini-protocol responder ends that client's connection
 * and is counted under the responder's role. Before WS78 the responder died alone, with one stderr
 * line, and the client's other mini-protocols kept the connection open with that one dead.
 */
final class Regression_ws78_n2c_thread_errors {

  private static final int HANDSHAKE = 0;
  private static final int LOCAL_STATE_QUERY = 7;

  private static void await(BooleanSupplier cond, String what) throws InterruptedException {
    long deadline = System.nanoTime() + 10_000_000_000L;
    while (!cond.getAsBoolean()) {
      if (System.nanoTime() > deadline) {
        throw new AssertionError("not within 10 s: " + what);
      }
      Thread.sleep(20);
    }
  }

  @Test
  @Timeout(30)
  void anErrorInTheStateQueryResponderEndsThatClientsConnection() throws Exception {
    long magic = 42;
    Path socket = Path.of("/tmp", "cb-ws78-" + System.nanoTime() + ".sock");
    long before = PeerThreadFailures.shared().failures("local-statequery-server");
    try (NodeToClientServer server =
        new NodeToClientServer(
            socket,
            magic,
            Mempool.witnessesValid(1 << 20),
            query -> {
              throw new StackOverflowError("injected in the LocalStateQuery responder");
            })) {
      server.start();
      try (SocketChannel channel = SocketChannel.open(StandardProtocolFamily.UNIX)) {
        channel.connect(UnixDomainSocketAddress.of(socket));
        Mux mux =
            new Mux(
                new StreamBearer(
                    Channels.newInputStream(channel), Channels.newOutputStream(channel)));
        mux.start();
        assertTrue(NodeToClientHandshake.negotiate(mux.channel(HANDSHAKE), magic).accepted());
        mux.channel(LOCAL_STATE_QUERY).send(LocalStateQuery.acquireVolatileTip());
        mux.channel(LOCAL_STATE_QUERY).send(LocalStateQuery.query(new byte[] {0x00}));
        await(mux::isClosed, "the client's connection is closed");
        await(
            () -> PeerThreadFailures.shared().failures("local-statequery-server") == before + 1,
            "the local-statequery-server failure is counted");
      }
    }
  }
}
