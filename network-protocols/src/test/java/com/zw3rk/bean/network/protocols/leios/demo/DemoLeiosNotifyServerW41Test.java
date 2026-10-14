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

import static com.zw3rk.bean.network.protocols.leios.demo.LeiosNotifyLoopback.HEX;
import static com.zw3rk.bean.network.protocols.leios.demo.LeiosNotifyLoopback.W36_DONE;
import static com.zw3rk.bean.network.protocols.leios.demo.LeiosNotifyLoopback.W36_REQUEST_NEXT;
import static com.zw3rk.bean.network.protocols.leios.demo.LeiosNotifyLoopback.W41_CANCELED;
import static com.zw3rk.bean.network.protocols.leios.demo.LeiosNotifyLoopback.W41_DONE;
import static com.zw3rk.bean.network.protocols.leios.demo.LeiosNotifyLoopback.W41_QUIT;
import static com.zw3rk.bean.network.protocols.leios.demo.LeiosNotifyLoopback.W41_REQUEST_NEXT;
import static com.zw3rk.bean.network.protocols.leios.demo.LeiosNotifyLoopback.readHex;
import static com.zw3rk.bean.network.protocols.leios.demo.LeiosNotifyLoopback.sendHex;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.protocols.ProtocolViolation;
import com.zw3rk.bean.network.protocols.ProtocolViolationLog;
import com.zw3rk.bean.network.protocols.leios.LeiosResourceLimits.WireGeneration;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * LF4 (w41 step 3): the LeiosNotify <b>producer</b> ends the protocol the rc-2026w41 way.
 *
 * <p>The rule, ouroboros-consensus {@code 5cc95f4c}, {@code
 * ouroboros-consensus/src/ouroboros-consensus/LeiosDemoOnlyTestNotify.hs}: {@code MsgQuit} takes
 * {@code StIdle} to the server-agency {@code StQuit} ({@code :208-209, 213-216}); the server's
 * lookahead peer ({@code leiosNotifyServerPeerLookahead}, {@code :636-722}) reads the next request
 * while it waits for content, and on {@code MsgQuit} sets its quit flag, so every request still
 * outstanding is answered with {@code MsgCanceled} ({@code responder}, {@code :650-655}), and
 * {@code MsgDone} follows the last one ({@code drain}, {@code :710-722}; with nothing outstanding
 * at once, {@code :671-673}). The server accepts only {@code MsgLeiosNotificationRequestNext} and
 * {@code MsgQuit} from the client (decoder {@code :362-396}, {@code SingIdle}). The w36 line
 * ({@code 7db3f7c0} / {@code cbd10033}) had no {@code MsgQuit}: the client ended with {@code
 * MsgDone [5]}, and bean's W36 server is the oracle that stays unchanged. The two cardano-ledger
 * trees the remediation pins ({@code a8202cd7f3}; {@code cardano-ledger-conway-1.22.1.0}) carry no
 * Leios mini-protocol; it exists only under {@code --leios}.
 */
final class DemoLeiosNotifyServerW41Test {

  private static final long JOIN_MILLIS = 10_000;

  private static DemoLeiosNotify.Votes votes(int seed) {
    byte[] rb = new byte[32];
    byte[] sig = new byte[48];
    for (int i = 0; i < rb.length; i++) {
      rb[i] = (byte) (seed + i);
    }
    for (int i = 0; i < sig.length; i++) {
      sig[i] = (byte) (seed - i);
    }
    return new DemoLeiosNotify.Votes(List.of(new DemoLeiosNotify.Vote(rb, seed, sig)));
  }

  /**
   * A source that hands out {@code ready}, then has nothing more to announce: {@code next()} parks
   * (interruptibly, as every production source does) and signals {@link #parked} when it does.
   */
  private static final class ScriptedSource implements DemoLeiosNotifyServer.Source, AutoCloseable {
    private final BlockingQueue<DemoLeiosNotify> ready = new LinkedBlockingQueue<>();
    final CountDownLatch parked = new CountDownLatch(1);
    final AtomicBoolean closed = new AtomicBoolean();
    final AtomicInteger interrupted = new AtomicInteger();

    ScriptedSource(DemoLeiosNotify... notifications) {
      ready.addAll(List.of(notifications));
    }

    @Override
    public DemoLeiosNotify next() throws InterruptedException {
      DemoLeiosNotify n = ready.poll();
      if (n != null) {
        return n;
      }
      parked.countDown();
      try {
        return ready.take();
      } catch (InterruptedException e) {
        interrupted.incrementAndGet();
        throw e;
      }
    }

    @Override
    public void close() {
      closed.set(true);
    }
  }

  /** A server under test, running on its own thread, with its violations recorded. */
  private static final class Served {
    final List<ProtocolViolation> violations = new CopyOnWriteArrayList<>();
    final Thread thread;

    Served(LeiosNotifyLoopback wire, DemoLeiosNotifyServer.Source source, WireGeneration gen) {
      ProtocolViolationLog log = ProtocolViolationLog.counting(violations::add);
      DemoLeiosNotifyServer server =
          new DemoLeiosNotifyServer(wire.producer(), source, "peer-under-test", log, gen);
      thread =
          Thread.ofVirtual().name("w41-server-under-test").start(() -> server.serve(() -> true));
    }

    /** Whether {@link DemoLeiosNotifyServer#serve} returned within the join budget. */
    boolean returned() throws InterruptedException {
      return thread.join(java.time.Duration.ofMillis(JOIN_MILLIS));
    }
  }

  @Test
  @Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
  @DisplayName("(+) MsgQuit with nothing outstanding is answered with MsgDone [0] at once")
  void quitWithNothingOutstanding() throws Exception {
    try (LeiosNotifyLoopback wire = new LeiosNotifyLoopback()) {
      ScriptedSource source = new ScriptedSource();
      Served served = new Served(wire, source, WireGeneration.W41);

      sendHex(wire.consumer(), W41_QUIT);

      assertEquals(W41_DONE, readHex(wire.consumer()), "MsgDone answers MsgQuit");
      assertTrue(served.returned(), "serve ends after MsgDone");
      assertTrue(source.closed.get(), "the subscription is released");
      assertEquals(List.of(), served.violations);
    }
  }

  @Test
  @Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
  @DisplayName(
      "(+) MsgQuit with n requests outstanding on an empty source: n x MsgCanceled [2], then [0]")
  void quitWithRequestsOutstandingOnAnEmptySource() throws Exception {
    try (LeiosNotifyLoopback wire = new LeiosNotifyLoopback()) {
      ScriptedSource source = new ScriptedSource();
      Served served = new Served(wire, source, WireGeneration.W41);

      // Three pipelined requests; the first parks the server in Source.next() (nothing to say).
      for (int i = 0; i < 3; i++) {
        sendHex(wire.consumer(), W41_REQUEST_NEXT);
      }
      assertTrue(source.parked.await(10, TimeUnit.SECONDS), "the server waits for content");
      sendHex(wire.consumer(), W41_QUIT);

      for (int i = 0; i < 3; i++) {
        assertEquals(W41_CANCELED, readHex(wire.consumer()), "request " + i + " is canceled");
      }
      assertEquals(W41_DONE, readHex(wire.consumer()), "MsgDone after the last MsgCanceled");
      assertTrue(served.returned(), "serve ends after MsgDone");
      assertEquals(1, source.interrupted.get(), "the quit woke the server out of Source.next()");
      assertTrue(source.closed.get(), "the subscription is released");
      assertEquals(List.of(), served.violations);
    }
  }

  @Test
  @Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
  @DisplayName("(+) content is served on the W41 table; a later MsgQuit cancels the parked request")
  void contentThenQuit() throws Exception {
    DemoLeiosNotify.Votes first = votes(7);
    try (LeiosNotifyLoopback wire = new LeiosNotifyLoopback()) {
      ScriptedSource source = new ScriptedSource(first);
      Served served = new Served(wire, source, WireGeneration.W41);

      sendHex(wire.consumer(), W41_REQUEST_NEXT);
      assertEquals(
          HEX.formatHex(first.encode(WireGeneration.W41)),
          readHex(wire.consumer()),
          "MsgLeiosVotes [7, …] on the W41 table");

      sendHex(wire.consumer(), W41_REQUEST_NEXT);
      assertTrue(source.parked.await(10, TimeUnit.SECONDS));
      sendHex(wire.consumer(), W41_QUIT);

      assertEquals(W41_CANCELED, readHex(wire.consumer()));
      assertEquals(W41_DONE, readHex(wire.consumer()));
      assertTrue(served.returned());
      assertEquals(List.of(), served.violations);
    }
  }

  @Test
  @Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
  @DisplayName("(-) a consumer that sends the producer's MsgDone or MsgCanceled is a violation")
  void consumerSendingProducerMessages() throws Exception {
    for (String producerOnly : List.of(W41_DONE, W41_CANCELED)) {
      try (LeiosNotifyLoopback wire = new LeiosNotifyLoopback()) {
        ScriptedSource source = new ScriptedSource(votes(1));
        Served served = new Served(wire, source, WireGeneration.W41);

        sendHex(wire.consumer(), producerOnly);

        assertTrue(served.returned(), producerOnly + " ends the protocol");
        assertEquals(1, served.violations.size(), producerOnly + " is attributed to the peer");
        assertEquals("peer-under-test", served.violations.getFirst().peer());
        assertTrue(source.closed.get());
      }
    }
  }

  @Test
  @Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
  @DisplayName(
      "(=) the W36 server is unchanged: RequestNext [0] → content [4, …], Done [5] ends it")
  void w36ServerUnchanged() throws Exception {
    DemoLeiosNotify.Votes first = votes(3);
    try (LeiosNotifyLoopback wire = new LeiosNotifyLoopback()) {
      ScriptedSource source = new ScriptedSource(first);
      Served served = new Served(wire, source, WireGeneration.W36);

      sendHex(wire.consumer(), W36_REQUEST_NEXT);
      String reply = readHex(wire.consumer());
      assertEquals(HEX.formatHex(first.encode()), reply);
      assertTrue(reply.startsWith("8204"), "MsgLeiosVotes is key 4 on the W36 table");

      sendHex(wire.consumer(), W36_DONE);
      assertTrue(served.returned(), "the consumer's Done [5] ends the W36 server");
      assertEquals(List.of(), served.violations);
      assertFalse(source.parked.getCount() == 0, "the W36 server never waited for content");
    }
  }
}
