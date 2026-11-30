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
package com.zw3rk.bean.network.protocols;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncClient;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncMessage;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncResponder;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncServer;
import com.zw3rk.bean.network.protocols.keepalive.KeepAliveClient;
import com.zw3rk.bean.network.protocols.keepalive.KeepAliveServer;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * NET16-1: the N2N responders enforce a client-agency idle timeout ({@code SingClient = 97s} for
 * KeepAlive, {@code SingIdle = 3373s} for ChainSync) while the N2C responder keeps {@code
 * noTimeLimits}. A silent KeepAlive peer makes {@code run()} exit cleanly on the timeout; a
 * ChainSync peer that has engaged and then goes silent likewise (see the WB-FIX1 test); a ChainSync
 * peer that never speaks arms no timer (upstream StartOnDemand) and the responder ends only when
 * the bearer closes; timely requests are still answered; and the LocalChainSync path (initial tip
 * probe, untimed by default) does not time out.
 */
final class Regression_net16_1_responder_idle_agency_timeouts {

  private static final long SHORT_TIMEOUT_MILLIS = 50L;

  private Mux clientMux;
  private Mux serverMux;
  private Thread serverThread;

  @AfterEach
  void tearDown() throws InterruptedException {
    if (clientMux != null) {
      clientMux.close();
    }
    if (serverMux != null) {
      serverMux.close();
    }
    if (serverThread != null) {
      serverThread.join(5_000);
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

  @Test
  @Timeout(15)
  void agencyTimeoutDefaultsMatchUpstream() {
    assertEquals(97_000L, KeepAliveServer.DEFAULT_IDLE_TIMEOUT_MILLIS);
    assertEquals(3_373_000L, ChainSyncServer.DEFAULT_IDLE_TIMEOUT_MILLIS);
    assertEquals(
        ChainSyncResponder.DEFAULT_IDLE_TIMEOUT_MILLIS,
        ChainSyncServer.DEFAULT_IDLE_TIMEOUT_MILLIS);
  }

  @Test
  @Timeout(15)
  void keepAliveServerWithShortTimeoutAnswersTimelyProbes() throws Exception {
    wire();
    serverThread =
        Thread.ofVirtual()
            .start(
                new KeepAliveServer(
                        serverMux.responderChannel(MiniProtocolId.KEEP_ALIVE),
                        "test",
                        ProtocolViolationLog.shared(),
                        SHORT_TIMEOUT_MILLIS)
                    ::run);

    KeepAliveClient client = new KeepAliveClient(clientMux.channel(MiniProtocolId.KEEP_ALIVE));
    assertEquals(0x1234, client.probe(0x1234), "timely probe is echoed despite the timeout");
    assertTrue(serverThread.isAlive(), "the server keeps serving after a timely probe");
  }

  @Test
  @Timeout(30)
  void silentKeepAliveClientMakesRunExitOnTimeout() throws Exception {
    wire();
    serverThread =
        Thread.ofVirtual()
            .start(
                new KeepAliveServer(
                        serverMux.responderChannel(MiniProtocolId.KEEP_ALIVE),
                        "test",
                        ProtocolViolationLog.shared(),
                        SHORT_TIMEOUT_MILLIS)
                    ::run);

    // The peer never sends a probe: run() must exit cleanly on the idle timeout.
    serverThread.join(10_000);
    assertFalse(serverThread.isAlive(), "a silent peer must not park the responder forever");
  }

  @Test
  @Timeout(15)
  void chainSyncServerWithShortTimeoutAnswersTimelyRequests() throws Exception {
    wire();
    OneBlockChain chain = new OneBlockChain();
    serverThread =
        Thread.ofVirtual()
            .start(
                new ChainSyncServer(
                        serverMux.responderChannel(MiniProtocolId.CHAIN_SYNC),
                        chain,
                        SHORT_TIMEOUT_MILLIS)
                    ::run);

    ChainSyncClient client = new ChainSyncClient(clientMux.channel(MiniProtocolId.CHAIN_SYNC));
    ChainSyncMessage found = client.findIntersect(List.of(Point.ORIGIN));
    assertInstanceOf(ChainSyncMessage.IntersectFound.class, found);
    ChainSyncMessage rollback = client.requestNext();
    assertTrue(assertInstanceOf(ChainSyncMessage.RollBackward.class, rollback).point().isOrigin());
    assertTrue(serverThread.isAlive(), "the server keeps serving after timely requests");
  }

  @Test
  @Timeout(30)
  void silentChainSyncClientDoesNotArmTimeoutButRunExitsWhenBearerCloses() throws Exception {
    wire();
    serverThread =
        Thread.ofVirtual()
            .start(
                new ChainSyncServer(
                        serverMux.responderChannel(MiniProtocolId.CHAIN_SYNC),
                        new OneBlockChain(),
                        SHORT_TIMEOUT_MILLIS)
                    ::run);

    // WB-FIX1 (upstream StartOnDemand): the idle deadline arms only after the peer's first
    // ChainSync message, so a peer that never speaks ChainSync does not time the responder out.
    serverThread.join(10 * SHORT_TIMEOUT_MILLIS);
    assertTrue(serverThread.isAlive(), "a never-engaged peer must not arm the idle timeout");

    // Not forever: the responder is bounded by the bearer. Closing the client mux ends the
    // connection and run() must return promptly (a fully silent connection is bounded by the
    // KeepAlive responder's 97 s timer, whose exit makes the supervisor close the mux).
    clientMux.close();
    serverThread.join(10_000);
    assertFalse(serverThread.isAlive(), "a silent peer must not park the responder forever");
  }

  @Test
  @Timeout(30)
  void tipProbeResponderByDefaultDoesNotTimeOut() throws Exception {
    wire();
    // The LocalChainSyncServer path (answerInitialTipProbe = true, upstream noTimeLimits):
    // its default idle timeout is untimed, so a quiet client must NOT be dropped.
    serverThread =
        Thread.ofVirtual()
            .start(
                new ChainSyncResponder(
                        serverMux.responderChannel(MiniProtocolId.CHAIN_SYNC),
                        new OneBlockChain(),
                        ChainReader.ServedHeader::header,
                        true)
                    ::run);

    Thread.sleep(500); // several times the short timeout used above
    assertTrue(
        serverThread.isAlive(), "the N2C tip-probe responder must not time out a quiet client");
  }

  /** A single-block chain for the responder to serve. */
  private static final class OneBlockChain implements ChainReader {
    private final Point point = Point.at(100L, new byte[32]);
    private final byte[] header = new CborWriter().writeBytes(new byte[] {1, 2, 3}).toByteArray();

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
}
