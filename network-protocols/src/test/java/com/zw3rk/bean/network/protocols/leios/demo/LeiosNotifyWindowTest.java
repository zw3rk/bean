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

import static com.zw3rk.bean.network.protocols.leios.demo.LeiosNotifyLoopback.W36_REQUEST_NEXT;
import static com.zw3rk.bean.network.protocols.leios.demo.LeiosNotifyLoopback.W41_CANCELED;
import static com.zw3rk.bean.network.protocols.leios.demo.LeiosNotifyLoopback.W41_DONE;
import static com.zw3rk.bean.network.protocols.leios.demo.LeiosNotifyLoopback.W41_QUIT;
import static com.zw3rk.bean.network.protocols.leios.demo.LeiosNotifyLoopback.W41_REQUEST_NEXT;
import static com.zw3rk.bean.network.protocols.leios.demo.LeiosNotifyLoopback.readHex;
import static com.zw3rk.bean.network.protocols.leios.demo.LeiosNotifyLoopback.sendHex;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.mux.MuxChannel;
import com.zw3rk.bean.network.mux.MuxException;
import com.zw3rk.bean.network.protocols.leios.LeiosResourceLimits.WireGeneration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The LeiosNotify request window ({@link LeiosNotifyWindow}): the depth property, the accounting
 * (never more than the depth outstanding, one new request per reply), a reconnect starting from
 * zero, a burst of replies, and the W41 quit reading every reply still owed. Also pins what bean's
 * own notify SERVER does with a pipelining client (the Haskell client pipelines 100).
 */
final class LeiosNotifyWindowTest {

  private static final long SHORT_NANOS = TimeUnit.MILLISECONDS.toNanos(200);

  private static DemoLeiosNotify.Vote vote(int seat) {
    byte[] rbHash = new byte[32];
    java.util.Arrays.fill(rbHash, (byte) 7);
    byte[] sig = new byte[48];
    java.util.Arrays.fill(sig, (byte) seat);
    sig[0] |= (byte) 0x80; // the vote decoder requires the compressed-G1 flag
    return new DemoLeiosNotify.Vote(rbHash, seat, sig);
  }

  private static byte[] votesW36(int seat) {
    return new DemoLeiosNotify.Votes(List.of(vote(seat))).encode(WireGeneration.W36);
  }

  /** How many requests arrive on {@code producer} within a short quiet period. */
  private static int drainRequests(MuxChannel producer, String requestHex) {
    int n = 0;
    while (true) {
      byte[] item;
      try {
        item = producer.receiveItem(SHORT_NANOS);
      } catch (MuxException quiet) {
        return n;
      }
      assertEquals(requestHex, LeiosNotifyLoopback.HEX.formatHex(item));
      n++;
    }
  }

  @Test
  @DisplayName(
      "depth property: absent/true/garbage = 64, 0/1/false/negative = 1, N kept, >100 clamped")
  void resolveDepth() {
    int d = LeiosNotifyWindow.DEFAULT_DEPTH;
    assertEquals(64, d);
    assertEquals(d, LeiosNotifyWindow.resolveDepth(null));
    assertEquals(d, LeiosNotifyWindow.resolveDepth(""));
    assertEquals(d, LeiosNotifyWindow.resolveDepth("  "));
    assertEquals(d, LeiosNotifyWindow.resolveDepth("true"));
    assertEquals(d, LeiosNotifyWindow.resolveDepth("ON"));
    assertEquals(d, LeiosNotifyWindow.resolveDepth("lots"));
    assertEquals(1, LeiosNotifyWindow.resolveDepth("0"));
    assertEquals(1, LeiosNotifyWindow.resolveDepth("1"));
    assertEquals(1, LeiosNotifyWindow.resolveDepth("false"));
    assertEquals(1, LeiosNotifyWindow.resolveDepth(" off "));
    assertEquals(1, LeiosNotifyWindow.resolveDepth("-5"));
    assertEquals(1, LeiosNotifyWindow.resolveDepth("-99999999999999999999"));
    assertEquals(2, LeiosNotifyWindow.resolveDepth("2"));
    assertEquals(64, LeiosNotifyWindow.resolveDepth(" 64 "));
    assertEquals(100, LeiosNotifyWindow.resolveDepth("100"));
    assertEquals(100, LeiosNotifyWindow.resolveDepth("101"));
    assertEquals(100, LeiosNotifyWindow.resolveDepth("100000"));
    assertEquals(100, LeiosNotifyWindow.resolveDepth("99999999999999999999"), "past int range");
    assertEquals(100, LeiosNotifyWindow.resolveDepth("+0128"));
    assertThrows(IllegalArgumentException.class, () -> new LeiosNotifyWindow(0, null));
    assertThrows(
        IllegalArgumentException.class,
        () -> new LeiosNotifyWindow(LeiosNotifyWindow.MAX_DEPTH + 1, null));
  }

  @Test
  @DisplayName("unset property: forConnection is the default depth and registers its counters")
  void unsetPropertyIsTheDefaultDepth() {
    String before = System.getProperty(LeiosNotifyWindow.DEPTH_PROPERTY);
    System.clearProperty(LeiosNotifyWindow.DEPTH_PROPERTY);
    try {
      LeiosNotifyWindow w = LeiosNotifyWindow.forConnection("t", "unset-test");
      assertEquals(LeiosNotifyWindow.DEFAULT_DEPTH, w.depth());
      assertNotNull(w.stats());
      assertEquals(w.stats(), LeiosNotifyPipelineStats.shared().link("t:unset-test"));
      w.close();
    } finally {
      if (before != null) {
        System.setProperty(LeiosNotifyWindow.DEPTH_PROPERTY, before);
      }
    }
  }

  @Test
  @DisplayName("depth 1 opt-out: forConnection is depth 1 and registers no counters")
  void depthOneOptOutRegistersNothing() {
    String before = System.getProperty(LeiosNotifyWindow.DEPTH_PROPERTY);
    System.setProperty(LeiosNotifyWindow.DEPTH_PROPERTY, "1");
    try {
      LeiosNotifyWindow w = LeiosNotifyWindow.forConnection("t", "optout-test");
      assertEquals(1, w.depth());
      assertEquals(null, w.stats());
      assertEquals(null, LeiosNotifyPipelineStats.shared().link("t:optout-test"));
    } finally {
      if (before != null) {
        System.setProperty(LeiosNotifyWindow.DEPTH_PROPERTY, before);
      } else {
        System.clearProperty(LeiosNotifyWindow.DEPTH_PROPERTY);
      }
    }
  }

  @Test
  @Timeout(30)
  @DisplayName("depth 1 is today's loop: the next request goes out only on the next receive")
  void depthOneIsRequestReceiveLockstep() throws Exception {
    try (LeiosNotifyLoopback link = new LeiosNotifyLoopback()) {
      MuxChannel producer = link.producer();
      LeiosNotifyWindow window = new LeiosNotifyWindow(1, null);
      LinkedBlockingQueue<byte[]> got = new LinkedBlockingQueue<>();
      Thread consumer =
          Thread.ofVirtual()
              .start(() -> got.add(window.receive(link.consumer(), WireGeneration.W36)));
      assertEquals(W36_REQUEST_NEXT, readHex(producer));
      assertEquals(0, drainRequests(producer, W36_REQUEST_NEXT), "one request, no more");
      producer.send(votesW36(1));
      assertNotNull(got.poll(10, TimeUnit.SECONDS));
      consumer.join();
      assertEquals(0, window.outstanding());
      // Between receives nothing is outstanding and nothing is sent.
      assertEquals(0, drainRequests(producer, W36_REQUEST_NEXT));
    }
  }

  @Test
  @Timeout(30)
  @DisplayName("depth N: the first receive sends N, every later receive sends exactly one")
  void windowFillsOnceThenRefillsOnePerReply() throws Exception {
    int depth = 8;
    try (LeiosNotifyLoopback link = new LeiosNotifyLoopback()) {
      MuxChannel producer = link.producer();
      LeiosNotifyPipelineStats stats = new LeiosNotifyPipelineStats();
      LeiosNotifyWindow window = new LeiosNotifyWindow(depth, stats.connect("t:fill"));
      LinkedBlockingQueue<byte[]> got = new LinkedBlockingQueue<>();
      Thread consumer =
          Thread.ofVirtual()
              .start(
                  () -> {
                    for (int i = 0; i < 3; i++) {
                      got.add(window.receive(link.consumer(), WireGeneration.W36));
                    }
                  });
      assertEquals(depth, drainRequests(producer, W36_REQUEST_NEXT), "the whole window at once");
      for (int i = 0; i < 3; i++) {
        producer.send(votesW36(i));
        assertArrayEquals(votesW36(i), got.poll(10, TimeUnit.SECONDS));
      }
      consumer.join();
      // Replies 1 and 2 were each replaced on the following receive; reply 3 not yet.
      assertEquals(2, drainRequests(producer, W36_REQUEST_NEXT));
      assertEquals(depth - 1, window.outstanding());
      LeiosNotifyPipelineStats.Link counters = stats.link("t:fill");
      assertEquals(depth + 2, counters.requests());
      assertEquals(3, counters.replies());
      String line = stats.report();
      assertTrue(line.contains("t:fill out=" + (depth - 1) + " rep=3"), line);
      assertTrue(stats.report().contains("t:fill out=" + (depth - 1) + " rep=0"), "marginal");
    }
  }

  @Test
  @Timeout(60)
  @DisplayName("a burst of replies never lets the producer see more than N outstanding")
  void burstNeverExceedsDepth() throws Exception {
    int depth = LeiosNotifyWindow.MAX_DEPTH;
    int replies = 1_000;
    try (LeiosNotifyLoopback link = new LeiosNotifyLoopback()) {
      MuxChannel producer = link.producer();
      LeiosNotifyWindow window = new LeiosNotifyWindow(depth, null);
      Thread consumer =
          Thread.ofVirtual()
              .start(
                  () -> {
                    for (int i = 0; i < replies; i++) {
                      window.receive(link.consumer(), WireGeneration.W36);
                    }
                  });
      // The producer's own credit count, exactly as upstream keeps it (NodeToNode.hs:636-642):
      // +1 per request, ExcessiveRequests when a request arrives while it already holds `depth`.
      int credits = 0;
      int maxCredits = 0;
      int sent = 0;
      long bursts = 0;
      while (sent < replies) {
        // Take every request that has arrived (the first blocking), then spend every credit at
        // once: the burst a vote broadcast produces.
        byte[] request = producer.receiveItem(TimeUnit.SECONDS.toNanos(10));
        while (request != null) {
          assertEquals(W36_REQUEST_NEXT, LeiosNotifyLoopback.HEX.formatHex(request));
          assertTrue(credits < depth, "ExcessiveRequests: a request beyond " + depth);
          credits++;
          maxCredits = Math.max(maxCredits, credits);
          try {
            request = producer.receiveItem(TimeUnit.MILLISECONDS.toNanos(5));
          } catch (MuxException quiet) {
            request = null;
          }
        }
        bursts++;
        while (credits > 0 && sent < replies) {
          producer.send(votesW36(sent % 256));
          credits--;
          sent++;
        }
      }
      consumer.join();
      assertEquals(depth, maxCredits, "the producer saw the full window, never more");
      assertTrue(bursts < replies, "replies went out in bursts: " + bursts);
      // The last receive topped up to `depth` and took one reply.
      assertEquals(depth - 1, window.outstanding());
    }
  }

  @Test
  @Timeout(30)
  @DisplayName("a reconnect starts a new window: N fresh requests, the old gauge drops to 0")
  void reconnectResetsTheWindow() throws Exception {
    int depth = 4;
    LeiosNotifyPipelineStats stats = new LeiosNotifyPipelineStats();
    for (int connection = 1; connection <= 2; connection++) {
      try (LeiosNotifyLoopback link = new LeiosNotifyLoopback()) {
        MuxChannel producer = link.producer();
        LeiosNotifyWindow window = new LeiosNotifyWindow(depth, stats.connect("t:reconnect"));
        Thread consumer =
            Thread.ofVirtual()
                .start(
                    () -> {
                      try {
                        window.receive(link.consumer(), WireGeneration.W36);
                      } catch (MuxException closed) {
                        // the test closes the link with the request unanswered
                      }
                    });
        assertEquals(depth, drainRequests(producer, W36_REQUEST_NEXT), "connection " + connection);
        assertEquals(depth, stats.link("t:reconnect").outstanding.get());
        link.client.close();
        consumer.join();
        window.close();
        assertEquals(0, stats.link("t:reconnect").outstanding.get());
      }
    }
    assertEquals(2, stats.link("t:reconnect").connections.sum());
    assertEquals(2L * depth, stats.link("t:reconnect").requests());
  }

  @Test
  @Timeout(30)
  @DisplayName("W41 quit with N outstanding: MsgQuit, every owed reply (Canceled), then MsgDone")
  void w41QuitReadsEveryOwedReply() throws Exception {
    int depth = 5;
    try (LeiosNotifyLoopback link = new LeiosNotifyLoopback()) {
      MuxChannel producer = link.producer();
      LeiosNotifyWindow window = new LeiosNotifyWindow(depth, null);
      java.util.concurrent.atomic.AtomicReference<Throwable> failed =
          new java.util.concurrent.atomic.AtomicReference<>();
      Thread consumer =
          Thread.ofVirtual()
              .start(
                  () -> {
                    try {
                      window.receive(link.consumer(), WireGeneration.W41);
                      LeiosNotifyConsumer.quit(
                          link.consumer(), WireGeneration.W41, window.outstanding());
                    } catch (Throwable t) {
                      failed.set(t);
                    }
                  });
      assertEquals(depth, drainRequests(producer, W41_REQUEST_NEXT));
      producer.send(new DemoLeiosNotify.Votes(List.of(vote(1))).encode(WireGeneration.W41));
      // No refill (that waits for the next receive), then the quit for the depth - 1 still owed.
      assertEquals(W41_QUIT, readHex(producer));
      for (int i = 0; i < depth - 1; i++) {
        sendHex(producer, W41_CANCELED);
      }
      sendHex(producer, W41_DONE);
      consumer.join(10_000);
      assertTrue(!consumer.isAlive(), "the quit completed");
      assertEquals(null, failed.get());
    }
  }

  @Test
  @Timeout(30)
  @DisplayName("W41 quit: owed replies that never come time out under the MsgDone deadline")
  void w41QuitOwedRepliesAreBounded() throws Exception {
    try (LeiosNotifyLoopback link = new LeiosNotifyLoopback()) {
      long start = System.nanoTime();
      // Three requests owed; the producer reads the quit and answers nothing at all.
      assertThrows(
          MuxException.class,
          () ->
              LeiosNotifyConsumer.quit(
                  link.consumer(), WireGeneration.W41, 3, TimeUnit.MILLISECONDS.toNanos(300)));
      long millis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
      assertTrue(millis < 5_000, "bounded by the deadline, took " + millis + " ms");
      assertEquals(W41_QUIT, readHex(link.producer()));
    }
  }

  @Test
  @Timeout(30)
  @DisplayName("window.quit (W41) reads every owed reply, zeroes the window and counts the quit")
  void windowQuitDrainsAndCounts() throws Exception {
    int depth = 6;
    try (LeiosNotifyLoopback link = new LeiosNotifyLoopback()) {
      MuxChannel producer = link.producer();
      LeiosNotifyPipelineStats stats = new LeiosNotifyPipelineStats();
      LeiosNotifyWindow window = new LeiosNotifyWindow(depth, stats.connect("t:quit"));
      java.util.concurrent.atomic.AtomicReference<Throwable> failed =
          new java.util.concurrent.atomic.AtomicReference<>();
      Thread consumer =
          Thread.ofVirtual()
              .start(
                  () -> {
                    try {
                      window.receive(link.consumer(), WireGeneration.W41);
                      window.quit(link.consumer(), WireGeneration.W41);
                    } catch (Throwable t) {
                      failed.set(t);
                    }
                  });
      assertEquals(depth, drainRequests(producer, W41_REQUEST_NEXT));
      producer.send(new DemoLeiosNotify.Votes(List.of(vote(1))).encode(WireGeneration.W41));
      assertEquals(W41_QUIT, readHex(producer));
      for (int i = 0; i < depth - 1; i++) {
        sendHex(producer, W41_CANCELED);
      }
      sendHex(producer, W41_DONE);
      consumer.join(10_000);
      assertEquals(null, failed.get());
      assertEquals(0, window.outstanding());
      assertEquals(1, stats.link("t:quit").quits());
      assertEquals(0, stats.link("t:quit").outstanding.get());
    }
  }

  @Test
  @Timeout(30)
  @DisplayName("server, W36: 100 pipelined requests get 100 replies, in log order")
  void w36ServerAnswersPipelinedRequestsInOrder() throws Exception {
    serverAnswersPipelinedRequests(WireGeneration.W36);
  }

  @Test
  @Timeout(30)
  @DisplayName("server, W41: 100 pipelined requests get 100 replies, then quit → Canceled/Done")
  void w41ServerAnswersPipelinedRequestsInOrder() throws Exception {
    serverAnswersPipelinedRequests(WireGeneration.W41);
  }

  /**
   * bean as the PRODUCER for a client that pipelines {@link LeiosNotifyWindow#MAX_DEPTH} requests,
   * as the Haskell client does: every request is answered, none is dropped, in source order.
   */
  private static void serverAnswersPipelinedRequests(WireGeneration wire) throws Exception {
    int depth = LeiosNotifyWindow.MAX_DEPTH;
    LeiosRelayStore store = new LeiosRelayStore();
    java.util.concurrent.atomic.AtomicBoolean running =
        new java.util.concurrent.atomic.AtomicBoolean(true);
    try (LeiosNotifyLoopback link = new LeiosNotifyLoopback()) {
      DemoLeiosNotifyServer.Source source = store.notificationSource(wire);
      Thread server =
          Thread.ofVirtual()
              .start(
                  () ->
                      new DemoLeiosNotifyServer(
                              link.producer(),
                              source,
                              "test",
                              com.zw3rk.bean.network.protocols.ProtocolViolationLog.shared(),
                              wire)
                          .serve(running::get));
      MuxChannel consumer = link.consumer();
      for (int i = 0; i < depth; i++) {
        LeiosNotifyConsumer.requestNext(consumer, wire);
      }
      for (int i = 0; i < depth; i++) {
        store.putVotes(List.of(vote(i)));
      }
      List<Integer> seats = new ArrayList<>();
      for (int i = 0; i < depth; i++) {
        DemoLeiosNotify m =
            LeiosNotifyConsumer.reply(consumer.receiveItem(TimeUnit.SECONDS.toNanos(10)), wire);
        seats.add(((DemoLeiosNotify.Votes) m).votes().getFirst().voterId());
      }
      List<Integer> expected = new ArrayList<>();
      for (int i = 0; i < depth; i++) {
        expected.add(i);
      }
      assertEquals(expected, seats);
      if (wire.atLeast(WireGeneration.W41)) {
        // Three more outstanding with nothing to say, then quit: each is canceled, then Done.
        for (int i = 0; i < 3; i++) {
          LeiosNotifyConsumer.requestNext(consumer, wire);
        }
        LeiosNotifyConsumer.quit(consumer, wire, 3);
      }
      running.set(false);
      server.interrupt(); // the link closing below releases a server parked on its channel
    }
  }
}
