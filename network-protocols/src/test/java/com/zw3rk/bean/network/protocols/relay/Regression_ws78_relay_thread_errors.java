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
package com.zw3rk.bean.network.protocols.relay;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.NodeFatal;
import com.zw3rk.bean.network.mux.PeerThreadFailures;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncClient;
import com.zw3rk.bean.network.protocols.handshake.HandshakeClient;
import com.zw3rk.bean.network.protocols.handshake.HandshakeResult;
import com.zw3rk.bean.network.protocols.txsubmission2.TxConsumer;
import com.zw3rk.bean.network.protocols.txsubmission2.TxSubmission2;
import com.zw3rk.bean.network.protocols.txsubmission2.TxSubmission2Message;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BiFunction;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * WS78: an {@link Error} on an inbound relay thread. The accept loop is node-wide, so an Error
 * there halts the node with exit code 70 (an armed recording halter stands in for the JVM halt). A
 * connection's own threads are per-connection: an Error ends that connection, and is counted under
 * the thread's role. Before WS78 the TxSubmission2 responder died alone and left the bearer serving
 * with ingest dead (WS77); the others died with one stderr line and no count.
 */
final class Regression_ws78_relay_thread_errors {

  private static final long MAGIC = 42L;

  private static ChainReader reader(boolean poisonIntersect) {
    return new ChainReader() {
      @Override
      public Tip tip() {
        return new Tip(Point.ORIGIN, 0);
      }

      @Override
      public Optional<Point> findIntersect(List<Point> points) {
        if (poisonIntersect) {
          throw new StackOverflowError("injected in the ChainSync responder");
        }
        return Optional.empty();
      }

      @Override
      public Optional<ServedHeader> nextHeader(Point cursor) {
        return Optional.empty();
      }

      @Override
      public Optional<byte[]> block(Point point) {
        return Optional.empty();
      }
    };
  }

  private static final TxConsumer POISONED_CONSUMER =
      new TxConsumer() {
        @Override
        public boolean hasTx(byte[] txId) {
          throw new StackOverflowError("injected in the TxSubmission2 responder");
        }

        @Override
        public void receive(byte[] tx) {}
      };

  private static RelayServer relay(
      ServerSocket socket,
      ChainReader reader,
      TxConsumer consumer,
      BiFunction<ChainReader, String, ChainReader> perPeer) {
    return new RelayServer(
        socket, MAGIC, reader, consumer, perPeer, p -> {}, p -> {}, 256, false, false);
  }

  private static Mux dialAndHandshake(RelayServer relay) throws IOException {
    Socket socket = new Socket();
    socket.connect(LoopbackBind.address(relay.port()), 5000);
    Mux mux = new Mux(new StreamBearer(socket.getInputStream(), socket.getOutputStream()));
    mux.start();
    assertInstanceOf(
        HandshakeResult.Accepted.class,
        HandshakeClient.negotiate(mux.channel(MiniProtocolId.HANDSHAKE), MAGIC));
    return mux;
  }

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
  void anErrorInTheAcceptLoopHaltsTheNode() throws Exception {
    List<Integer> halts = new CopyOnWriteArrayList<>();
    NodeFatal.Halter previous = NodeFatal.arm(halts::add);
    ServerSocket poisoned =
        new ServerSocket(0, 50, LoopbackBind.address()) {
          @Override
          public Socket accept() throws IOException {
            return new Socket() {
              @Override
              public InetAddress getInetAddress() {
                throw new StackOverflowError("injected in the accept loop's cap path");
              }
            };
          }
        };
    try (RelayServer relay = relay(poisoned, reader(false), null, (base, peer) -> base)) {
      relay.start();
      await(() -> !halts.isEmpty(), "the accept loop's Error reaches NodeFatal");
      assertEquals(List.of(NodeFatal.EXIT_CODE), halts);
    } finally {
      NodeFatal.arm(previous);
    }
  }

  @Test
  @Timeout(30)
  void anErrorOnTheConnectionThreadEndsThatConnection() throws Exception {
    long before = PeerThreadFailures.shared().failures("relay-connection");
    try (RelayServer relay =
        relay(
            LoopbackBind.serverSocket(),
            reader(false),
            null,
            (base, peer) -> {
              throw new StackOverflowError("injected on the relay-connection thread");
            })) {
      relay.start();
      Mux client = dialAndHandshake(relay);
      await(client::isClosed, "the connection is closed");
      await(
          () -> PeerThreadFailures.shared().failures("relay-connection") == before + 1,
          "the relay-connection failure is counted");
    }
  }

  @Test
  @Timeout(30)
  void anErrorInTheChainSyncResponderEndsTheConnection() throws Exception {
    long before = PeerThreadFailures.shared().failures("chainsync-server");
    try (RelayServer relay =
        relay(LoopbackBind.serverSocket(), reader(true), null, (base, peer) -> base)) {
      relay.start();
      Mux client = dialAndHandshake(relay);
      Thread.ofVirtual()
          .start(
              () -> {
                try {
                  new ChainSyncClient(client.channel(MiniProtocolId.CHAIN_SYNC))
                      .findIntersect(List.of(Point.ORIGIN));
                } catch (RuntimeException closed) {
                  // the server ends the connection instead of replying
                }
              });
      await(client::isClosed, "the connection is closed");
      await(
          () -> PeerThreadFailures.shared().failures("chainsync-server") == before + 1,
          "the chainsync-server failure is counted");
    }
  }

  @Test
  @Timeout(30)
  void anErrorInTheTxSubmission2ResponderEndsTheConnection() throws Exception {
    long before = PeerThreadFailures.shared().failures("txsub2-server");
    try (RelayServer relay =
        relay(
            LoopbackBind.serverSocket(), reader(false), POISONED_CONSUMER, (base, peer) -> base)) {
      relay.start();
      Mux client = dialAndHandshake(relay);
      var txsub = client.channel(MiniProtocolId.TX_SUBMISSION2);
      txsub.send(TxSubmission2.encode(new TxSubmission2Message.Init()));
      assertInstanceOf(
          TxSubmission2Message.RequestTxIds.class, txsub.receive(TxSubmission2::decode));
      txsub.send(
          TxSubmission2.encode(
              new TxSubmission2Message.ReplyTxIds(
                  List.of(new TxSubmission2Message.TxIdAndSize(new byte[32], 100)))));
      await(client::isClosed, "the connection is closed (before WS78 the bearer stayed up)");
      await(
          () -> PeerThreadFailures.shared().failures("txsub2-server") == before + 1,
          "the txsub2-server failure is counted");
      assertTrue(client.isClosed());
    }
  }
}
