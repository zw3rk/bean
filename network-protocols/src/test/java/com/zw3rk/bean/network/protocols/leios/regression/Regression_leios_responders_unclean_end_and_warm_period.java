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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.management.HotSpotDiagnosticMXBean;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.MuxChannel;
import com.zw3rk.bean.network.mux.MuxException;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.ProtocolViolation;
import com.zw3rk.bean.network.protocols.ProtocolViolationLog;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.network.protocols.handshake.HandshakeClient;
import com.zw3rk.bean.network.protocols.handshake.HandshakeResult;
import com.zw3rk.bean.network.protocols.keepalive.KeepAliveClient;
import com.zw3rk.bean.network.protocols.leios.LeiosResourceLimits.WireGeneration;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosFetch;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosNotify;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosNotifyServer;
import com.zw3rk.bean.network.protocols.leios.demo.DemoPoint;
import com.zw3rk.bean.network.protocols.leios.demo.LeiosServable;
import com.zw3rk.bean.network.protocols.relay.LoopbackBind;
import com.zw3rk.bean.network.protocols.relay.RelayServer;
import java.lang.management.ManagementFactory;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.function.BooleanSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Regression for two defects of the per-period restart of the Leios responders on a {@link
 * RelayServer} connection (f2e9c16cd).
 *
 * <ol>
 *   <li><b>The subscription opened when the previous period ended.</b> It then collected the whole
 *       warm period and served it on promotion: votes past their deadline ({@code
 *       ExnLeiosVoteTooLate}) and announcements past the client's age bound. Upstream builds its
 *       server on the first message of the period (ouroboros-network {@code 7732e7ec}, {@code
 *       StartOnDemand}). Now the subscription opens on the period's first request.
 *   <li><b>A restart after an unclean end.</b> After a lag drop, a source fault or a violation, the
 *       peer may still have requests outstanding and the W41+ reader may still be parked on the
 *       channel. A new instance then answered from a state the peer is not in and raced that reader
 *       for the peer's next message. Now only a clean end restarts; any other end retires the
 *       channel, which also ends the reader.
 * </ol>
 */
final class Regression_leios_responders_unclean_end_and_warm_period {

  private static final long MAGIC = 164;
  private static final WireGeneration WIRE = WireGeneration.W49;
  private static final long REPLY_NANOS = Duration.ofSeconds(5).toNanos();
  private static final long SILENCE_NANOS = Duration.ofSeconds(1).toNanos();
  private static final DemoPoint POINT = new DemoPoint(7, new byte[32]);
  private static final String READER = "leios-notify-w41-reader";
  private static final DemoLeiosFetch.Block EB =
      new DemoLeiosFetch.Block(List.of(new DemoLeiosFetch.TxRef(new byte[32], 7)));

  /** A dormant chain: the diffusion responders run, they have nothing to serve. */
  private static ChainReader emptyReader() {
    return new ChainReader() {
      @Override
      public Tip tip() {
        return new Tip(Point.ORIGIN, 0);
      }

      @Override
      public Optional<Point> findIntersect(List<Point> points) {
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

  /**
   * A store with one notification log; like {@code LeiosRelayStore}, a subscription sees only what
   * is appended after it opened.
   */
  private static final class LogServable implements LeiosServable {
    private final List<DemoLeiosNotify> log = new ArrayList<>(); // guarded by this
    final List<LogSource> sources = new CopyOnWriteArrayList<>();

    synchronized void append(DemoLeiosNotify notification) {
      log.add(notification);
      notifyAll();
    }

    @Override
    public synchronized DemoLeiosNotifyServer.Source notificationSource() {
      LogSource source = new LogSource(log.size());
      sources.add(source);
      return source;
    }

    @Override
    public Optional<DemoLeiosFetch.Block> block(DemoPoint point) {
      return Optional.empty();
    }

    @Override
    public List<byte[]> txs(DemoPoint point, List<DemoLeiosFetch.ChunkBitmap> bitmaps) {
      return List.of();
    }

    final class LogSource implements DemoLeiosNotifyServer.Source, AutoCloseable {
      private int cursor; // guarded by LogServable.this
      volatile boolean closed;

      LogSource(int cursor) {
        this.cursor = cursor;
      }

      @Override
      public DemoLeiosNotify next() throws InterruptedException {
        synchronized (LogServable.this) {
          while (cursor >= log.size()) {
            LogServable.this.wait();
          }
          return log.get(cursor++);
        }
      }

      @Override
      public void close() {
        closed = true;
      }
    }
  }

  /** A source the test feeds; {@link #DROP} makes {@code next()} report a lag drop. */
  private static final class ScriptedSource implements DemoLeiosNotifyServer.Source, AutoCloseable {
    static final Object DROP = new Object();
    final LinkedBlockingQueue<Object> queue = new LinkedBlockingQueue<>();
    volatile boolean closed;

    @Override
    public DemoLeiosNotify next() throws InterruptedException {
      Object next = queue.take();
      if (next == DROP) {
        throw new DemoLeiosNotifyServer.SubscriptionDroppedException();
      }
      return (DemoLeiosNotify) next;
    }

    @Override
    public void close() {
      closed = true;
    }
  }

  /** A servable that records every subscription it hands out and serves {@link #EB}. */
  private static final class ScriptedServable implements LeiosServable {
    final List<ScriptedSource> sources = new CopyOnWriteArrayList<>();

    @Override
    public DemoLeiosNotifyServer.Source notificationSource() {
      ScriptedSource source = new ScriptedSource();
      sources.add(source);
      return source;
    }

    @Override
    public Optional<DemoLeiosFetch.Block> block(DemoPoint point) {
      return POINT.equals(point) ? Optional.of(EB) : Optional.empty();
    }

    @Override
    public List<byte[]> txs(DemoPoint point, List<DemoLeiosFetch.ChunkBitmap> bitmaps) {
      return List.of();
    }
  }

  /** The live LeiosNotify W41+ reader threads in this JVM (virtual threads included). */
  private static int readers() throws Exception {
    Path dir = Files.createTempDirectory("leios-readers");
    Path file = dir.resolve("threads.json"); // dumpThreads refuses an existing file
    try {
      ManagementFactory.getPlatformMXBean(HotSpotDiagnosticMXBean.class)
          .dumpThreads(file.toString(), HotSpotDiagnosticMXBean.ThreadDumpFormat.JSON);
      Matcher m =
          Pattern.compile("\"name\"\\s*:\\s*\"" + READER + "\"")
              .matcher(Files.readString(file, StandardCharsets.UTF_8));
      int count = 0;
      while (m.find()) {
        count++;
      }
      return count;
    } finally {
      Files.deleteIfExists(file);
      Files.deleteIfExists(dir);
    }
  }

  @FunctionalInterface
  private interface Condition {
    boolean holds() throws Exception;
  }

  private static void await(Condition condition, String what) throws Exception {
    long deadline = System.nanoTime() + REPLY_NANOS;
    while (!condition.holds()) {
      if (System.nanoTime() > deadline) {
        throw new AssertionError("not within 5 s: " + what);
      }
      Thread.sleep(10);
    }
  }

  private static void awaitTrue(BooleanSupplier condition, String what) throws Exception {
    await(condition::getAsBoolean, what);
  }

  private static Mux connect(Socket socket, RelayServer relay) throws Exception {
    socket.connect(LoopbackBind.address(relay.port()), 5000);
    Mux mux = new Mux(new StreamBearer(socket.getInputStream(), socket.getOutputStream()));
    mux.start();
    assertInstanceOf(
        HandshakeResult.Accepted.class,
        HandshakeClient.negotiate(mux.channel(MiniProtocolId.HANDSHAKE), MAGIC));
    return mux;
  }

  private static void send(MuxChannel channel, DemoLeiosNotify message) {
    channel.send(message.encode(WIRE));
  }

  private static DemoLeiosNotify receiveNotify(MuxChannel channel) {
    return DemoLeiosNotify.decode(channel.receiveItem(REPLY_NANOS), WIRE);
  }

  private static byte[] malformed() {
    return new CborWriter().writeArrayHeader(1).writeUInt(7).toByteArray();
  }

  /** The bearer still carries diffusion: KeepAlive round-trips. */
  private static void assertBearerServes(Mux mux) {
    assertEquals(
        0x51,
        new KeepAliveClient(mux.channel(MiniProtocolId.KEEP_ALIVE)).probe(0x51),
        "the bearer stays up");
  }

  /**
   * What the store published while the peer was warm is not served when it is promoted again: the
   * period's subscription opens on its first request. RED on f2e9c16cd, whose subscription opened
   * when period 1 ended and served the warm-period entry first.
   */
  @Test
  @Timeout(30)
  void aPromotionAfterALongWarmPeriodServesNothingOlderThanThePeriodStart() throws Exception {
    LogServable store = new LogServable();
    DemoLeiosNotify duringPeriodOne =
        new DemoLeiosNotify.BlockTxsOffer(new DemoPoint(1, new byte[32]));
    DemoLeiosNotify whileWarm = new DemoLeiosNotify.BlockTxsOffer(new DemoPoint(2, new byte[32]));
    DemoLeiosNotify duringPeriodTwo = new DemoLeiosNotify.BlockTxsOffer(POINT);
    try (RelayServer relay = LoopbackBind.relay(MAGIC, emptyReader())) {
      relay.leiosRelay(store, WIRE);
      relay.start();
      try (Socket socket = new Socket()) {
        MuxChannel notify = connect(socket, relay).channel(DemoLeiosNotify.MINI_PROTOCOL_ID);

        // Period 1: one notification, then the quit with nothing outstanding.
        send(notify, new DemoLeiosNotify.RequestNext());
        awaitTrue(() -> store.sources.size() == 1, "period 1 subscribes on its first request");
        store.append(duringPeriodOne);
        assertEquals(duringPeriodOne, receiveNotify(notify));
        send(notify, new DemoLeiosNotify.Quit());
        assertInstanceOf(DemoLeiosNotify.Done.class, receiveNotify(notify));

        // Warm: long enough for any eager restart to have subscribed, then the store moves on.
        awaitTrue(() -> store.sources.get(0).closed, "period 1's subscription is closed");
        Thread.sleep(300);
        store.append(whileWarm);
        assertEquals(1, store.sources.size(), "no subscription while the peer is warm");

        // Period 2: only what is published after its first request.
        send(notify, new DemoLeiosNotify.RequestNext());
        awaitTrue(() -> store.sources.size() == 2, "period 2 subscribes on its first request");
        store.append(duringPeriodTwo);
        assertEquals(duringPeriodTwo, receiveNotify(notify), "the warm-period entry is not served");
        send(notify, new DemoLeiosNotify.RequestNext());
        send(notify, new DemoLeiosNotify.Quit());
        assertInstanceOf(DemoLeiosNotify.Canceled.class, receiveNotify(notify));
        assertInstanceOf(DemoLeiosNotify.Done.class, receiveNotify(notify));
      }
    }
  }

  /**
   * A lag drop after something went out ends the instance uncleanly (no {@code MsgDone}): no new
   * instance starts, the old reader ends, and the bearer stays up. RED on f2e9c16cd, which
   * restarted and left two readers on the channel.
   */
  @Test
  @Timeout(30)
  void aLagDropAfterAReplyDoesNotRestartAndLeavesNoReader() throws Exception {
    List<ProtocolViolation> recorded = new CopyOnWriteArrayList<>();
    ScriptedServable store = new ScriptedServable();
    try (RelayServer relay = LoopbackBind.relay(MAGIC, emptyReader())) {
      relay.leiosRelay(store, WIRE);
      relay.violationLog(ProtocolViolationLog.counting(recorded::add));
      relay.start();
      try (Socket socket = new Socket()) {
        Mux mux = connect(socket, relay);
        MuxChannel notify = mux.channel(DemoLeiosNotify.MINI_PROTOCOL_ID);

        send(notify, new DemoLeiosNotify.RequestNext());
        awaitTrue(() -> store.sources.size() == 1, "the period subscribes");
        store.sources.get(0).queue.add(new DemoLeiosNotify.BlockTxsOffer(POINT));
        assertEquals(new DemoLeiosNotify.BlockTxsOffer(POINT), receiveNotify(notify));
        await(() -> readers() == 1, "the instance's reader is parked on the channel");

        // A request is outstanding when the subscription is dropped for lag.
        send(notify, new DemoLeiosNotify.RequestNext());
        store.sources.get(0).queue.add(ScriptedSource.DROP);
        awaitTrue(() -> store.sources.get(0).closed, "the dropped subscription is closed");
        await(() -> readers() == 0, "no reader survives the unclean end");

        // Nothing answers any more, and nothing new subscribes.
        send(notify, new DemoLeiosNotify.RequestNext());
        assertThrows(MuxException.class, () -> notify.receiveItem(SILENCE_NANOS));
        assertEquals(1, store.sources.size(), "no instance restarted");
        assertEquals(0, readers(), "no second reader");
        assertBearerServes(mux);
      }
    }
    assertEquals(List.of(), recorded, "a lag drop is not a violation");
  }

  /**
   * A violation with a request outstanding is recorded, ends both Leios instances, and restarts
   * neither; the old reader ends and the bearer stays up. RED on f2e9c16cd, which restarted after a
   * violation.
   */
  @Test
  @Timeout(30)
  void aViolationDoesNotRestartAndLeavesNoReader() throws Exception {
    List<ProtocolViolation> recorded = new CopyOnWriteArrayList<>();
    ScriptedServable store = new ScriptedServable();
    try (RelayServer relay = LoopbackBind.relay(MAGIC, emptyReader())) {
      relay.leiosRelay(store, WIRE);
      relay.violationLog(ProtocolViolationLog.counting(recorded::add));
      relay.start();
      try (Socket socket = new Socket()) {
        Mux mux = connect(socket, relay);
        MuxChannel notify = mux.channel(DemoLeiosNotify.MINI_PROTOCOL_ID);
        MuxChannel fetch = mux.channel(DemoLeiosFetch.MINI_PROTOCOL_ID);

        send(notify, new DemoLeiosNotify.RequestNext());
        awaitTrue(() -> store.sources.size() == 1, "the period subscribes");
        await(() -> readers() == 1, "the instance's reader is parked on the channel");
        notify.send(malformed());
        fetch.send(malformed());
        awaitTrue(() -> recorded.size() == 2, "both violations are recorded: " + recorded);
        assertTrue(recorded.stream().anyMatch(v -> v.detail().contains("leios-notify")));
        assertTrue(recorded.stream().anyMatch(v -> v.detail().contains("leios-fetch")));
        awaitTrue(() -> store.sources.get(0).closed, "the instance's subscription is closed");
        await(() -> readers() == 0, "no reader survives the violation");

        send(notify, new DemoLeiosNotify.RequestNext());
        assertThrows(MuxException.class, () -> notify.receiveItem(SILENCE_NANOS));
        fetch.send(new DemoLeiosFetch.BlockRequest(POINT).encode(WIRE)); // held: answered if alive
        assertThrows(MuxException.class, () -> fetch.receiveItem(SILENCE_NANOS));
        assertEquals(1, store.sources.size(), "no instance restarted");
        assertEquals(0, readers(), "no second reader");
        assertEquals(2, recorded.size(), "nothing else is recorded: " + recorded);
        assertBearerServes(mux);
      }
    }
  }
}
