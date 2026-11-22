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
package com.zw3rk.bean.node;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.MuxException;
import com.zw3rk.bean.network.mux.PeerThreadFailures;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.ProtocolException;
import com.zw3rk.bean.network.protocols.leios.LeiosResourceLimits.WireGeneration;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosNotify;
import com.zw3rk.bean.network.protocols.leios.demo.LeiosNotifyConsumer;
import com.zw3rk.bean.network.protocols.leios.demo.LeiosRelayStore;
import com.zw3rk.bean.network.protocols.leios.demo.LeiosVoteMalformedException;
import com.zw3rk.bean.network.protocols.leios.demo.LeiosVoteUncompressedSignatureException;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Owner 2026-11-22, "fix: full disconnect": NodeFollower's demo-wire consumer closes the whole
 * connection on a LeiosNotify protocol violation, as upstream does (rc-2026w47 {@code throwIO
 * LeiosNotifyMalformedVote}; a message that fails to decode kills the connection) and as bean's
 * standing follower and offer intake do. Before, a {@code catch (RuntimeException ignored)} ended
 * only the consumer and kept the connection. Every other failure keeps that old behaviour: the case
 * the catch was written for is the connection dropping under the consumer (a {@link MuxException}).
 */
final class Regression_w47_r5_node_follower_closes_on_leios_violation {

  /** A connected pair of muxes over loopback; the client is the follower's connection. */
  private static final class Muxes implements AutoCloseable {
    final Mux client;
    final Mux server;
    private final ServerSocket listener;
    private final Socket clientSocket;
    private final Socket serverSocket;

    Muxes() throws IOException {
      listener = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
      clientSocket = new Socket(listener.getInetAddress(), listener.getLocalPort());
      serverSocket = listener.accept();
      client =
          new Mux(new StreamBearer(clientSocket.getInputStream(), clientSocket.getOutputStream()));
      server =
          new Mux(new StreamBearer(serverSocket.getInputStream(), serverSocket.getOutputStream()));
      client.start();
      server.start();
    }

    @Override
    public void close() throws IOException {
      client.close();
      server.close();
      clientSocket.close();
      serverSocket.close();
      listener.close();
    }
  }

  private static DemoLeiosNotify.Vote vote(int firstByte) {
    byte[] sig = new byte[48];
    sig[0] = (byte) firstByte;
    sig[47] = 1;
    return new DemoLeiosNotify.Vote(new byte[32], 3, sig);
  }

  /** The real decode refusal: a flag-clear signature in a MsgLeiosVotes. */
  private static void decodeFlagClear() {
    byte[] wire = new DemoLeiosNotify.Votes(List.of(vote(0x00))).encode(WireGeneration.W42);
    LeiosNotifyConsumer.reply(wire, WireGeneration.W42);
  }

  /** The real in-window refusal: a store whose point check refuses everything. */
  private static void malformedInWindow() {
    LeiosRelayStore store = new LeiosRelayStore();
    store.setVotable(rb -> true, sig -> false);
    store.putVotes(List.of(vote(0x80)));
  }

  private static boolean closesTheConnection(Runnable consumer) throws Exception {
    try (Muxes m = new Muxes()) {
      NodeFollower.consumeDemoLeiosEb(m.client, consumer);
      return m.client.isClosed();
    }
  }

  @Test
  @Timeout(30)
  void aDecodeRefusalClosesTheConnection() throws Exception {
    assertThrows(LeiosVoteUncompressedSignatureException.class, () -> decodeFlagClear());
    long before = PeerThreadFailures.shared().failures(NodeFollower.DEMO_EB_VIOLATION_ROLE);
    assertTrue(closesTheConnection(() -> decodeFlagClear()));
    assertEquals(
        before + 1, PeerThreadFailures.shared().failures(NodeFollower.DEMO_EB_VIOLATION_ROLE));
  }

  @Test
  @Timeout(30)
  void anInWindowNonPointClosesTheConnection() throws Exception {
    assertThrows(LeiosVoteMalformedException.class, () -> malformedInWindow());
    long before = PeerThreadFailures.shared().failures(NodeFollower.DEMO_EB_VIOLATION_ROLE);
    assertTrue(closesTheConnection(() -> malformedInWindow()));
    assertEquals(
        before + 1, PeerThreadFailures.shared().failures(NodeFollower.DEMO_EB_VIOLATION_ROLE));
  }

  @Test
  @Timeout(30)
  void aW41DisciplineViolationClosesTheConnection() throws Exception {
    assertTrue(
        closesTheConnection(
            () -> {
              throw new ProtocolException("LeiosNotify: MsgCanceled before our MsgQuit");
            }));
  }

  @Test
  @Timeout(30)
  void aDroppedConnectionOrATransientFailureKeepsTheOldBehaviour() throws Exception {
    long before = PeerThreadFailures.shared().failures(NodeFollower.DEMO_EB_VIOLATION_ROLE);
    assertFalse(
        closesTheConnection(
            () -> {
              throw new MuxException("mux channel 18 receiveItem: bearer closed");
            }),
        "a dropped bearer ends the consumer only, as before");
    assertFalse(
        closesTheConnection(
            () -> {
              throw new IllegalArgumentException("a transient fault that is not a protocol one");
            }),
        "a non-protocol failure ends the consumer only, as before");
    assertFalse(closesTheConnection(() -> {}), "a consumer that ends normally closes nothing");
    assertEquals(
        before, PeerThreadFailures.shared().failures(NodeFollower.DEMO_EB_VIOLATION_ROLE));
  }
}
