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
package com.zw3rk.bean.network.protocols.leios.regression;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.leios.EndorserBlock;
import com.zw3rk.bean.network.protocols.leios.LeiosBlockNotify;
import com.zw3rk.bean.network.protocols.leios.LeiosBlockNotifyClient;
import com.zw3rk.bean.network.protocols.leios.LeiosBlockNotifyServer;
import com.zw3rk.bean.network.protocols.leios.LeiosProducerStore;
import com.zw3rk.bean.network.protocols.leios.LeiosVote;
import com.zw3rk.bean.network.protocols.leios.LeiosVotesClient;
import com.zw3rk.bean.network.protocols.leios.LeiosVotesServer;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Regression for task #88 — the Leios pull-based streaming mini-protocols (LeiosBlockNotify, and
 * the same-shaped LeiosVotes/LeiosAnnounce) did NOT stream continuously: a live follower stalled
 * after the first credit window.
 *
 * <p><b>The bug.</b> The consumer sent a single {@code RequestNext(credit)} then only looped on
 * {@code channel.receive()}; the producer answered a {@code RequestNext} by sending whatever {@code
 * source.poll(credit)} returned <em>right now</em> (non-blocking) and looped back to {@code
 * receive()} waiting for the next {@code RequestNext} that never came. So offers published
 * <em>after</em> the lone {@code RequestNext} were never pushed, and the client never re-granted
 * credit. A live follower received only the offers available at connect, then silently stalled
 * forever (the finite path worked only because {@code finished()} eventually sent {@code Done}).
 *
 * <p><b>The fix (verified here).</b> Credit-windowed streaming with a blocking producer in
 * lockstep: the server {@code awaitNext()}s each offer (blocking until one is available or the
 * source is finished), and the client re-grants credit each window. This test publishes offer #1,
 * waits for the long-lived follower to receive it, then publishes offer #2 <em>without</em> {@code
 * markComplete()} and asserts the follower receives #2 too — bounded by a latch so the (old) stall
 * fails fast instead of hanging.
 */
final class Regression_leios_notify_streaming_stall {

  private Mux clientMux;
  private Mux serverMux;
  private ServerSocket listener;
  private Socket clientSocket;
  private Socket serverSocket;

  @AfterEach
  void tearDown() {
    close(clientMux);
    close(serverMux);
    close(clientSocket);
    close(serverSocket);
    close(listener);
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

  private static void close(AutoCloseable c) {
    if (c != null) {
      try {
        c.close();
      } catch (Exception ignored) {
        // best-effort teardown
      }
    }
  }

  private static EndorserBlock ebFor(byte[] tx) {
    return new EndorserBlock(
        List.of(
            new EndorserBlock.TxRef(com.zw3rk.bean.crypto.Blake2b.hash256(tx), tx.length)));
  }

  /**
   * Continuous streaming: a long-lived follower must keep receiving offers published AFTER the
   * first credit window, with the source never marked complete. The old code stalls (offer #2 never
   * delivered).
   */
  @Test
  @Timeout(30)
  void notifyKeepsStreamingOffersPublishedAfterFirstWindow()
      throws IOException, InterruptedException {
    LeiosProducerStore store = new LeiosProducerStore();

    byte[] tx1 = new byte[] {1, 2, 3};
    EndorserBlock eb1 = ebFor(tx1);
    store.publishEb(100L, eb1, List.of(tx1)); // offer #1 available at connect

    List<byte[]> received = new CopyOnWriteArrayList<>();
    CountDownLatch first = new CountDownLatch(1);
    CountDownLatch second = new CountDownLatch(2);

    wire();
    // Producer is the RESPONDER (sends M=1, receives the follower's M=0 requests).
    Thread.ofVirtual()
        .name("notify-server")
        .start(
            new LeiosBlockNotifyServer(
                    serverMux.responderChannel(MiniProtocolId.LEIOS_BLOCK_NOTIFY), store)
                ::run);
    // Long-lived follower: small credit window so a single RequestNext cannot cover both offers —
    // the client MUST re-grant credit for the second offer to arrive.
    Thread.ofVirtual()
        .name("notify-follower")
        .start(
            () ->
                new LeiosBlockNotifyClient(clientMux.channel(MiniProtocolId.LEIOS_BLOCK_NOTIFY), 1)
                    .run(
                        offer -> {
                          if (offer instanceof LeiosBlockNotify.BlockOffer o) {
                            received.add(o.ebHash());
                            first.countDown();
                            second.countDown();
                          }
                        }));

    assertTrue(
        first.await(10, TimeUnit.SECONDS), "follower received offer #1 (the connect-time EB)");
    assertArrayEquals(eb1.id(), received.get(0), "offer #1 is the first published EB");

    // Now publish a SECOND EB — WITHOUT markComplete — after the follower's first window is done.
    byte[] tx2 = new byte[] {4, 5, 6, 7};
    EndorserBlock eb2 = ebFor(tx2);
    store.publishEb(200L, eb2, List.of(tx2));

    // The OLD code stalls here: the server is blocked awaiting another RequestNext that never comes
    // and the client never re-grants credit. The fix delivers offer #2.
    assertTrue(
        second.await(10, TimeUnit.SECONDS),
        "follower received offer #2 published AFTER the first credit window (continuous"
            + " streaming)");
    assertArrayEquals(eb2.id(), received.get(1), "offer #2 is the second published EB");
  }

  /**
   * Same continuous-streaming property for LeiosVotes (identical client/server shape): a vote
   * published after the first window must still reach a long-lived follower.
   */
  @Test
  @Timeout(30)
  void votesKeepStreamingVotesPublishedAfterFirstWindow() throws IOException, InterruptedException {
    LeiosProducerStore store = new LeiosProducerStore();
    LeiosVote v1 = new LeiosVote.Persistent(new byte[8], 0, new byte[32], new byte[48]);
    store.publishVote(v1); // vote #1 available at connect

    List<LeiosVote> received = new CopyOnWriteArrayList<>();
    CountDownLatch first = new CountDownLatch(1);
    CountDownLatch second = new CountDownLatch(2);

    wire();
    Thread.ofVirtual()
        .name("votes-server")
        .start(
            new LeiosVotesServer(
                    serverMux.responderChannel(MiniProtocolId.LEIOS_VOTES), store.votesSource())
                ::run);
    Thread.ofVirtual()
        .name("votes-follower")
        .start(
            () ->
                new LeiosVotesClient(clientMux.channel(MiniProtocolId.LEIOS_VOTES), 1)
                    .run(
                        v -> {
                          received.add(v);
                          first.countDown();
                          second.countDown();
                        }));

    assertTrue(first.await(10, TimeUnit.SECONDS), "follower received vote #1");

    LeiosVote v2 = new LeiosVote.Persistent(new byte[8], 1, new byte[32], new byte[48]);
    store.publishVote(v2); // vote #2 — WITHOUT markComplete

    assertTrue(
        second.await(10, TimeUnit.SECONDS),
        "follower received vote #2 published AFTER the first credit window");
  }

  /**
   * Negative / edge: a source that finishes mid-window must still deliver its remaining offers,
   * then {@code Done}, and the synchronous client run returns without re-granting. (The finite
   * path.)
   */
  @Test
  @Timeout(30)
  void finishMidWindowDeliversRemainingThenDone() throws IOException, InterruptedException {
    LeiosProducerStore store = new LeiosProducerStore();
    byte[] tx = new byte[] {9, 8, 7};
    EndorserBlock eb = ebFor(tx);
    store.publishEb(300L, eb, List.of(tx));
    store.markComplete(); // finite source: one offer, then the stream ends with Done

    List<byte[]> received = new CopyOnWriteArrayList<>();
    wire();
    CountDownLatch served = new CountDownLatch(1);
    Thread.ofVirtual()
        .name("notify-server")
        .start(
            () -> {
              new LeiosBlockNotifyServer(
                      serverMux.responderChannel(MiniProtocolId.LEIOS_BLOCK_NOTIFY), store)
                  .run();
              served.countDown();
            });

    // A generous window (16): the client must still terminate on Done after the lone offer.
    new LeiosBlockNotifyClient(clientMux.channel(MiniProtocolId.LEIOS_BLOCK_NOTIFY), 16)
        .run(
            offer -> {
              if (offer instanceof LeiosBlockNotify.BlockOffer o) {
                received.add(o.ebHash());
              }
            });

    assertArrayEquals(eb.id(), received.get(0), "the one finite offer was delivered");
    assertTrue(received.size() == 1, "exactly one offer, no spurious extras");
    assertTrue(served.await(10, TimeUnit.SECONDS), "the server terminated after Done");
  }
}
