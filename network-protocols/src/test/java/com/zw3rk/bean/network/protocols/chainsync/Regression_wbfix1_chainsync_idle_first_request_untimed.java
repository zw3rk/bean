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
package com.zw3rk.bean.network.protocols.chainsync;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.ProtocolViolationLog;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.network.protocols.keepalive.KeepAliveClient;
import com.zw3rk.bean.network.protocols.keepalive.KeepAliveServer;
import com.zw3rk.bean.network.protocols.localchainsync.LocalChainSyncServer;
import com.zw3rk.bean.network.protocols.txsubmission2.TxConsumer;
import com.zw3rk.bean.network.protocols.txsubmission2.TxProvider;
import com.zw3rk.bean.network.protocols.txsubmission2.TxSubmission2;
import com.zw3rk.bean.network.protocols.txsubmission2.TxSubmission2Client;
import com.zw3rk.bean.network.protocols.txsubmission2.TxSubmission2Server;
import java.io.ByteArrayOutputStream;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * WB-FIX1 (6-dense-4h / WB-16): an idle-from-connect ChainSync responder must not tear down a
 * bearer that carries active sibling mini-protocols.
 *
 * <p>Upstream runs every N2N ChainSync server {@code StartOnDemand} (the thread is not started
 * until the first data is received for the mini-protocol), and the N2C bundle carries no protocol
 * time limits at all — so a peer that never speaks ChainSync (the benchmark generator runs {@code
 * chainSyncPeerNull}) never arms the 3373 s {@code StIdle} timer, and its submission bearer
 * survives. Bean started every responder eagerly at connect with the 3373 s receive deadline armed,
 * so the timer fired on a channel the peer had never used ({@code cs.r r0/s0}) and the MUX-W2
 * supervision closed the whole Bearer [REDACTED] TxSubmission2 + KeepAlive active.
 */
final class Regression_wbfix1_chainsync_idle_first_request_untimed {

  private static final long SHORT_TIMEOUT_MILLIS = 150L;
  private static final long OBSERVE_MILLIS = 900L;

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

  private void wire() throws Exception {
    PipedInputStream clientIn = new PipedInputStream(1 << 16);
    PipedInputStream serverIn = new PipedInputStream(1 << 16);
    clientMux = new Mux(new StreamBearer(clientIn, new PipedOutputStream(serverIn)));
    serverMux = new Mux(new StreamBearer(serverIn, new PipedOutputStream(clientIn)));
    clientMux.start();
    serverMux.start();
  }

  /** A single-block chain for the responder to serve. */
  private static final class OneBlockChain implements ChainReader {
    final Point point = Point.at(100L, new byte[32]);
    final byte[] header = new CborWriter().writeBytes(new byte[] {1, 2, 3}).toByteArray();

    @Override
    public Tip tip() {
      return new Tip(point, 0);
    }

    @Override
    public Optional<Point> findIntersect(List<Point> candidates) {
      return candidates.contains(Point.ORIGIN) ? Optional.of(Point.ORIGIN) : Optional.empty();
    }

    @Override
    public Optional<ServedHeader> nextHeader(Point cursor) {
      return cursor.isOrigin() ? Optional.of(new ServedHeader(point, header)) : Optional.empty();
    }

    @Override
    public Optional<byte[]> block(Point point) {
      return Optional.empty();
    }
  }

  private static TxProvider.Entry entry(int n) {
    byte[] body = new CborWriter().writeMapHeader(1).writeUInt(0).writeUInt(n).toByteArray();
    byte[] tx =
        new CborWriter()
            .writeArrayHeader(4)
            .writeEncoded(body)
            .writeMapHeader(0)
            .writeBool(true)
            .writeNull()
            .toByteArray();
    return new TxProvider.Entry(Blake2b.hash256(body), TxSubmission2.txWireSize(tx.length), tx);
  }

  /**
   * Reproducer: a submission bearer whose peer never speaks ChainSync — but actively submits
   * transactions and answers KeepAlive — survives past the ChainSync idle deadline. Fails on
   * origin/master (the responder exits on the deadline and the MUX-W2 supervision closes the
   * bearer, killing TxSubmission2 + KeepAlive with it).
   */
  @Test
  @Timeout(30)
  void silentChainSyncWithActiveSiblingsKeepsTheBearerUp() throws Exception {
    wire();
    ChainSyncServer chainSync =
        new ChainSyncServer(
            serverMux.responderChannel(MiniProtocolId.CHAIN_SYNC),
            new OneBlockChain(),
            "test-peer",
            ProtocolViolationLog.shared(),
            SHORT_TIMEOUT_MILLIS);
    // MUX-W2, as RelayServer.startResponder: ANY responder exit closes the whole bearer.
    Thread chainSyncThread =
        Thread.ofVirtual()
            .start(
                () -> {
                  try {
                    chainSync.run();
                  } finally {
                    serverMux.close();
                  }
                });
    CopyOnWriteArrayList<byte[]> received = new CopyOnWriteArrayList<>();
    TxConsumer consumer =
        new TxConsumer() {
          @Override
          public boolean hasTx(byte[] txId) {
            return false;
          }

          @Override
          public void receive(byte[] tx) {
            received.add(tx);
          }
        };
    Thread txServer =
        Thread.ofVirtual()
            .start(
                new TxSubmission2Server(
                        serverMux.responderChannel(MiniProtocolId.TX_SUBMISSION2), consumer)
                    ::run);
    Thread kaServer =
        Thread.ofVirtual()
            .start(
                new KeepAliveServer(serverMux.responderChannel(MiniProtocolId.KEEP_ALIVE))::run);

    List<TxProvider.Entry> entries = List.of(entry(1), entry(2));
    AtomicInteger available = new AtomicInteger(1);
    TxProvider provider =
        (from, max) -> entries.subList(from, Math.min(available.get(), from + max));
    Thread txClient =
        Thread.ofVirtual()
            .start(
                new TxSubmission2Client(
                        clientMux.channel(MiniProtocolId.TX_SUBMISSION2), provider)
                    ::run);
    KeepAliveClient keepAlive =
        new KeepAliveClient(
            clientMux.channel(MiniProtocolId.KEEP_ALIVE), Duration.ofMillis(500));
    AtomicLong lastProbeOkMs = new AtomicLong(-1);
    long start = System.nanoTime();
    long elapsed = 0;
    int probes = 0;
    while ((elapsed = (System.nanoTime() - start) / 1_000_000L) < OBSERVE_MILLIS) {
      if (elapsed >= 2 * SHORT_TIMEOUT_MILLIS) {
        available.set(2); // open the second tx only past the old deadline
      }
      assertEquals(probes, keepAlive.probe(probes), "keep-alive must keep flowing");
      lastProbeOkMs.set(elapsed);
      probes++;
      Thread.sleep(40);
    }

    assertTrue(
        chainSyncThread.isAlive(),
        "the never-engaged chain-sync responder must not exit on the idle timeout");
    assertTrue(!serverMux.isClosed() && !clientMux.isClosed(), "the Bearer [REDACTED] stay up");
    assertTrue(
        lastProbeOkMs.get() > 2 * SHORT_TIMEOUT_MILLIS,
        "keep-alive must flow past the old deadline");
    assertEquals(2, received.size(), "both submitted transactions must arrive");
    txClient.interrupt();
    txServer.interrupt();
    kaServer.interrupt();
  }

  /**
   * Negative (N2N parity with upstream): once the peer HAS engaged ChainSync and then goes silent,
   * the idle timeout still fires — and the teardown names the peer, the protocol and the reason.
   */
  @Test
  @Timeout(30)
  void engagedThenSilentChainSyncPeerStillTimesOutWithAnAttributedLogLine() throws Exception {
    wire();
    ChainSyncServer server =
        new ChainSyncServer(
            serverMux.responderChannel(MiniProtocolId.CHAIN_SYNC),
            new OneBlockChain(),
            "test-peer",
            ProtocolViolationLog.shared(),
            SHORT_TIMEOUT_MILLIS);
    Thread serverThread = Thread.ofVirtual().start(server::run);

    ByteArrayOutputStream captured = new ByteArrayOutputStream();
    PrintStream original = System.err;
    try {
      System.setErr(new PrintStream(captured, true, StandardCharsets.UTF_8));
      // Engage ChainSync, then go silent: the StIdle timer is now legitimately armed.
      ChainSyncClient client = new ChainSyncClient(clientMux.channel(MiniProtocolId.CHAIN_SYNC));
      assertInstanceOf(
          ChainSyncMessage.IntersectFound.class, client.findIntersect(List.of(Point.ORIGIN)));
      serverThread.join(10_000);
    } finally {
      System.setErr(original);
    }

    assertFalse(serverThread.isAlive(), "an engaged-then-silent peer must still time out");
    String log = captured.toString(StandardCharsets.UTF_8);
    assertTrue(
        log.contains("test-peer") && log.contains("chain-sync") && log.contains("idle"),
        "the idle teardown must name the peer, the protocol and the reason; stderr was: " + log);
  }

  /** Regression (N2C rule): the LocalChainSync default stays untimed around active siblings. */
  @Test
  @Timeout(30)
  void localChainSyncSessionWithActiveSiblingsSurvives() throws Exception {
    wire();
    LocalChainSyncServer chainSync =
        new LocalChainSyncServer(
            serverMux.responderChannel(MiniProtocolId.CHAIN_SYNC), new OneBlockChain());
    Thread chainSyncThread = Thread.ofVirtual().start(chainSync::run);
    Thread kaServer =
        Thread.ofVirtual()
            .start(
                new KeepAliveServer(serverMux.responderChannel(MiniProtocolId.KEEP_ALIVE))::run);

    KeepAliveClient keepAlive =
        new KeepAliveClient(
            clientMux.channel(MiniProtocolId.KEEP_ALIVE), Duration.ofMillis(500));
    long start = System.nanoTime();
    int probes = 0;
    while ((System.nanoTime() - start) / 1_000_000L < OBSERVE_MILLIS) {
      assertEquals(probes, keepAlive.probe(probes), "keep-alive must keep flowing");
      probes++;
      Thread.sleep(40);
    }

    assertTrue(chainSyncThread.isAlive(), "the N2C chain-sync responder must not time out");
    assertTrue(!serverMux.isClosed() && !clientMux.isClosed(), "the Bearer [REDACTED] stay up");
    assertTrue(probes > 0, "keep-alive traffic must have flowed");
    kaServer.interrupt();
  }

  /** The explicit override keeps working: a small deadline still applies once engaged. */
  @Test
  @Timeout(30)
  void serverIdleTimeoutMillisOverrideStillApplies() throws Exception {
    String property = "cardano.bean.chainsync.serverIdleTimeoutMillis";
    String previous = System.getProperty(property);
    System.setProperty(property, Long.toString(SHORT_TIMEOUT_MILLIS));
    try {
      wire();
      // Default constructor reads the override at construction.
      ChainSyncServer server =
          new ChainSyncServer(serverMux.responderChannel(MiniProtocolId.CHAIN_SYNC),
              new OneBlockChain());
      Thread serverThread = Thread.ofVirtual().start(server::run);
      ChainSyncClient client = new ChainSyncClient(clientMux.channel(MiniProtocolId.CHAIN_SYNC));
      assertInstanceOf(
          ChainSyncMessage.IntersectFound.class, client.findIntersect(List.of(Point.ORIGIN)));
      serverThread.join(10_000);
      assertFalse(serverThread.isAlive(), "the configured override deadline must still fire");
    } finally {
      if (previous == null) {
        System.clearProperty(property);
      } else {
        System.setProperty(property, previous);
      }
    }
  }
}
