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
package com.zw3rk.bean.network.protocols.leios.demo;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.MuxChannel;
import com.zw3rk.bean.network.mux.StreamBearer;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * PLAN-RELAY-leios-carriage.md §7, A2 series: {@link LeiosVoteCarry#drain} forwards only {@code
 * Votes} batches and ignores every other {@link DemoLeiosNotify} kind — the votes-only consumer
 * role the relay's ingest thread plays on the authenticated producer backhaul.
 */
final class LeiosVoteCarryTest {

  private ServerSocket listener;
  private Socket clientSocket;
  private Socket serverSocket;
  private Mux clientMux; // plays the LeiosVoteCarry.drain() consumer role under test
  private Mux serverMux; // plays the scripted DemoLeiosNotify server

  @AfterEach
  void tearDown() throws IOException {
    if (clientMux != null) {
      clientMux.close();
    }
    if (serverMux != null) {
      serverMux.close();
    }
    if (listener != null) {
      listener.close();
    }
  }

  private void wire() throws IOException {
    listener = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
    clientSocket = new Socket(InetAddress.getLoopbackAddress(), listener.getLocalPort());
    serverSocket = listener.accept();
    clientSocket.setTcpNoDelay(true);
    serverSocket.setTcpNoDelay(true);
    clientMux =
        new Mux(new StreamBearer(clientSocket.getInputStream(), clientSocket.getOutputStream()));
    serverMux =
        new Mux(new StreamBearer(serverSocket.getInputStream(), serverSocket.getOutputStream()));
    clientMux.start();
    serverMux.start();
  }

  private static byte[] hash(int seed) {
    byte[] h = new byte[32];
    for (int i = 0; i < 32; i++) {
      h[i] = (byte) (seed + i);
    }
    return h;
  }

  private static DemoLeiosNotify.Vote vote(int seed) {
    byte[] sig = new byte[48];
    for (int i = 0; i < 48; i++) {
      sig[i] = (byte) (seed + i + 1);
    }
    sig[0] |= (byte) 0x80; // the vote decoder requires the compressed-G1 flag
    return new DemoLeiosNotify.Vote(hash(seed), seed & 0xFFFF, sig);
  }

  /** Serves a fixed, scripted sequence of notifications, then whatever {@code tail} does. */
  private static void serveScript(
      MuxChannel serverChannel, List<DemoLeiosNotify> script, Runnable tail) {
    Queue<DemoLeiosNotify> queue = new ArrayDeque<>(script);
    new DemoLeiosNotifyServer(serverChannel, () -> {
          DemoLeiosNotify next = queue.poll();
          if (next != null) {
            return next;
          }
          tail.run();
          return new DemoLeiosNotify.Done(); // unreachable if tail blocks/throws first
        })
        .serve(() -> true);
  }

  @Test
  @Timeout(15)
  void drainForwardsOnlyVotesAndIgnoresOffersAndAnnouncements() throws Exception {
    wire();
    DemoLeiosNotify.Vote v1 = vote(1);
    DemoLeiosNotify.Vote v2 = vote(2);
    List<DemoLeiosNotify> script =
        List.of(
            new DemoLeiosNotify.BlockAnnouncement(DemoLeiosNotify.Announcement.NONE),
            new DemoLeiosNotify.Votes(List.of(v1)),
            new DemoLeiosNotify.BlockOffer(new DemoPoint(1, hash(9)), 100),
            new DemoLeiosNotify.BlockTxsOffer(new DemoPoint(1, hash(9))),
            new DemoLeiosNotify.Votes(List.of(v2)),
            new DemoLeiosNotify.Done());
    MuxChannel serverChannel = serverMux.responderChannel(DemoLeiosNotify.MINI_PROTOCOL_ID);
    Thread.ofVirtual().start(() -> serveScript(serverChannel, script, () -> {}));

    List<DemoLeiosNotify.Vote> received = new ArrayList<>();
    LeiosVoteCarry.drain(
        clientMux.channel(DemoLeiosNotify.MINI_PROTOCOL_ID),
        votes -> {
          received.addAll(votes);
          return votes.size();
        },
        () -> true);

    assertEquals(List.of(v1, v2), received, "only the two Votes batches were forwarded, in order");
  }

  @Test
  @Timeout(15)
  void drainReturnsWhenThePeerSendsDone() throws Exception {
    wire();
    List<DemoLeiosNotify> script = List.of(new DemoLeiosNotify.Done());
    MuxChannel serverChannel = serverMux.responderChannel(DemoLeiosNotify.MINI_PROTOCOL_ID);
    Thread.ofVirtual().start(() -> serveScript(serverChannel, script, () -> {}));

    AtomicBoolean returned = new AtomicBoolean(false);
    LeiosVoteCarry.drain(
        clientMux.channel(DemoLeiosNotify.MINI_PROTOCOL_ID), votes -> votes.size(), () -> true);
    returned.set(true);

    assertTrue(returned.get(), "drain must return promptly on Done, not hang");
  }

  @Test
  @Timeout(15)
  void drainReturnsQuietlyWhenTheBearerDrops() throws Exception {
    wire();
    // Close the server side immediately, before the client ever gets a reply.
    serverMux.close();
    serverSocket.close();

    AtomicBoolean threw = new AtomicBoolean(false);
    try {
      LeiosVoteCarry.drain(
          clientMux.channel(DemoLeiosNotify.MINI_PROTOCOL_ID), votes -> votes.size(), () -> true);
    } catch (RuntimeException unexpected) {
      threw.set(true);
    }

    assertEquals(false, threw.get(), "a dropped bearer must return quietly, never throw");
  }
}
