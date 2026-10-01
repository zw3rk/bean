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

import static org.junit.jupiter.api.Assertions.assertInstanceOf;

import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.PeerThreadFailures;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncClient;
import com.zw3rk.bean.network.protocols.txsubmission2.TxConsumer;
import com.zw3rk.bean.network.protocols.txsubmission2.TxProvider;
import com.zw3rk.bean.network.protocols.txsubmission2.TxSubmission2;
import com.zw3rk.bean.network.protocols.txsubmission2.TxSubmission2Message;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.List;
import java.util.Optional;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * WS78: an {@link Error} on a dialled-duplex connection's threads ends that connection and is
 * counted under the thread's role. Before WS78 the essential responders closed the bearer but the
 * Error left the thread uncounted, and the TxSubmission2 responder and the {@code tx-diffuse}
 * provider died alone with the bearer still up.
 */
final class Regression_ws78_duplex_thread_errors {

  private ServerSocket listener;
  private Mux ourMux; // the bean side under test
  private Mux peerMux; // the remote peer, driven by the test

  @AfterEach
  void tearDown() throws IOException {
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

  private void wire() throws IOException {
    listener = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
    Socket ours = new Socket(InetAddress.getLoopbackAddress(), listener.getLocalPort());
    Socket theirs = listener.accept();
    ourMux = new Mux(new StreamBearer(ours.getInputStream(), ours.getOutputStream()));
    peerMux = new Mux(new StreamBearer(theirs.getInputStream(), theirs.getOutputStream()));
    ourMux.peerLabel("ws78-duplex-peer");
    ourMux.start();
    peerMux.start();
  }

  private static ChainReader reader(boolean poisonIntersect) {
    return new ChainReader() {
      @Override
      public Tip tip() {
        return new Tip(Point.ORIGIN, 0);
      }

      @Override
      public Optional<Point> findIntersect(List<Point> points) {
        if (poisonIntersect) {
          throw new StackOverflowError("injected in the duplex ChainSync responder");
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
  void anErrorInTheChainSyncResponderEndsTheConnection() throws Exception {
    wire();
    long before = PeerThreadFailures.shared().failures("chainsync-server");
    N2nResponders.start(ourMux, reader(true), null);
    Thread.ofVirtual()
        .start(
            () -> {
              try {
                new ChainSyncClient(peerMux.channel(MiniProtocolId.CHAIN_SYNC))
                    .findIntersect(List.of(Point.ORIGIN));
              } catch (RuntimeException closed) {
                // the connection ends instead of a reply
              }
            });
    await(ourMux::isClosed, "the connection is closed");
    await(
        () -> PeerThreadFailures.shared().failures("chainsync-server") == before + 1,
        "the chainsync-server failure is counted");
  }

  @Test
  @Timeout(30)
  void anErrorInTheTxSubmission2ResponderEndsTheConnection() throws Exception {
    wire();
    long before = PeerThreadFailures.shared().failures("txsub2-server");
    TxConsumer poisoned =
        new TxConsumer() {
          @Override
          public boolean hasTx(byte[] txId) {
            throw new StackOverflowError("injected in the duplex TxSubmission2 responder");
          }

          @Override
          public void receive(byte[] tx) {}
        };
    N2nResponders.start(ourMux, reader(false), poisoned);
    var txsub = peerMux.channel(MiniProtocolId.TX_SUBMISSION2);
    txsub.send(TxSubmission2.encode(new TxSubmission2Message.Init()));
    assertInstanceOf(TxSubmission2Message.RequestTxIds.class, txsub.receive(TxSubmission2::decode));
    txsub.send(
        TxSubmission2.encode(
            new TxSubmission2Message.ReplyTxIds(
                List.of(new TxSubmission2Message.TxIdAndSize(new byte[32], 100)))));
    await(ourMux::isClosed, "the connection is closed (before WS78 the bearer stayed up)");
    await(
        () -> PeerThreadFailures.shared().failures("txsub2-server") == before + 1,
        "the txsub2-server failure is counted");
  }

  /** A connection whose first write throws an {@link Error} on the writing thread. */
  static Mux errorOnWrite(String peer) {
    Mux mux =
        new Mux(
            new com.zw3rk.bean.network.mux.MuxBearer() {
              private final java.util.concurrent.CountDownLatch closed =
                  new java.util.concurrent.CountDownLatch(1);

              @Override
              public void readFully(byte[] dst, int off, int len) {
                try {
                  closed.await();
                } catch (InterruptedException e) {
                  Thread.currentThread().interrupt();
                }
                throw new com.zw3rk.bean.network.mux.MuxException("closed");
              }

              @Override
              public void writeFully(byte[] src, int off, int len) {
                throw new StackOverflowError("injected on the writing thread");
              }

              @Override
              public void close() {
                closed.countDown();
              }
            });
    mux.peerLabel(peer);
    mux.start();
    return mux;
  }

  @Test
  @Timeout(30)
  void anErrorInTheBackhaulKeepAliveProberEndsTheConnection() throws Exception {
    long before = PeerThreadFailures.shared().failures("producer-upstream-keepalive");
    Mux mux = errorOnWrite("ws78-backhaul");
    RelayUpstreamClient.startBackhaulProber(mux, () -> true);
    await(mux::isClosed, "the connection is closed");
    await(
        () -> PeerThreadFailures.shared().failures("producer-upstream-keepalive") == before + 1,
        "the producer-upstream-keepalive failure is counted");
  }

  @Test
  @Timeout(30)
  void anErrorInTheTxDiffuseProviderEndsTheConnection() throws Exception {
    wire();
    long before = PeerThreadFailures.shared().failures("tx-diffuse");
    TxProvider poisoned =
        (fromIndex, max) -> {
          throw new StackOverflowError("injected in the tx-diffuse provider");
        };
    N2nDuplex.startProvider(ourMux, new N2nDuplex.TxSide(poisoned, null), () -> 6, () -> false);
    var txsub = peerMux.responderChannel(MiniProtocolId.TX_SUBMISSION2);
    assertInstanceOf(TxSubmission2Message.Init.class, txsub.receive(TxSubmission2::decode));
    txsub.send(TxSubmission2.encode(new TxSubmission2Message.RequestTxIds(true, 0, 3)));
    await(ourMux::isClosed, "the connection is closed (before WS78 tx-diffuse died alone)");
    await(
        () -> PeerThreadFailures.shared().failures("tx-diffuse") == before + 1,
        "the tx-diffuse failure is counted");
  }
}
