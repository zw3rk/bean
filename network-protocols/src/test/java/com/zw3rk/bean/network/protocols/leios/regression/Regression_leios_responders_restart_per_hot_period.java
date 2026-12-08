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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.MuxChannel;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.ProtocolViolation;
import com.zw3rk.bean.network.protocols.ProtocolViolationLog;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.network.protocols.handshake.HandshakeClient;
import com.zw3rk.bean.network.protocols.handshake.HandshakeResult;
import com.zw3rk.bean.network.protocols.leios.LeiosResourceLimits.WireGeneration;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosFetch;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosNotify;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosNotifyServer;
import com.zw3rk.bean.network.protocols.leios.demo.DemoPoint;
import com.zw3rk.bean.network.protocols.leios.demo.LeiosRelayStore;
import com.zw3rk.bean.network.protocols.leios.demo.LeiosServable;
import com.zw3rk.bean.network.protocols.relay.LoopbackBind;
import com.zw3rk.bean.network.protocols.relay.RelayServer;
import java.net.Socket;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Regression: the Leios responders (LeiosNotify 18, LeiosFetch 19) on a {@link RelayServer}
 * connection served ONE protocol instance and then retired their channel.
 *
 * <p>Upstream restarts every hot mini-protocol on each warm→hot promotion (ouroboros-network {@code
 * 7732e7ec}, {@code PeerStateActions.hs}); on demotion it sends LeiosNotify {@code MsgQuit} and
 * waits up to {@code deactivateTimeout} (300 s) for the reply. After the first hot period ended
 * (cleanly: {@code MsgCanceled}, then {@code MsgDone}), the next period's {@code RequestNext} and
 * {@code MsgQuit} got no reply, and the peer dropped the connection 300 s later. A probe on a W49
 * relay showed exactly that. The same hang followed a violation.
 *
 * <p>The fix restarts both responders per instance, each LeiosNotify instance on a fresh
 * subscription (the previous one closed). Every case runs two hot periods on ONE connection; each
 * is RED before the fix, where the second period's reply never comes.
 */
final class Regression_leios_responders_restart_per_hot_period {

  private static final long MAGIC = 164;
  private static final WireGeneration WIRE = WireGeneration.W49;
  private static final long REPLY_NANOS = Duration.ofSeconds(5).toNanos();
  private static final DemoPoint POINT = new DemoPoint(7, new byte[32]);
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

  /** A notification source the test feeds; {@link #DROP} makes {@code next()} report a lag drop. */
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

  private static void await(BooleanSupplier condition, String what) throws InterruptedException {
    long deadline = System.nanoTime() + REPLY_NANOS;
    while (!condition.getAsBoolean()) {
      if (System.nanoTime() > deadline) {
        throw new AssertionError("not within 5 s: " + what);
      }
      Thread.sleep(10);
    }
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

  private static DemoLeiosFetch receiveFetch(MuxChannel channel) {
    return DemoLeiosFetch.decode(channel.receiveItem(REPLY_NANOS), WIRE);
  }

  /** One period that ends parked: a request nothing answers, then the quit. */
  private static void parkedPeriod(MuxChannel notify) {
    send(notify, new DemoLeiosNotify.RequestNext());
    send(notify, new DemoLeiosNotify.Quit());
    assertInstanceOf(DemoLeiosNotify.Canceled.class, receiveNotify(notify));
    assertInstanceOf(DemoLeiosNotify.Done.class, receiveNotify(notify));
  }

  private static byte[] malformed() {
    return new CborWriter().writeArrayHeader(1).writeUInt(7).toByteArray();
  }

  /** The probe's shape, on the real store: two parked periods, each closed by the quit. */
  @Test
  @Timeout(30)
  void aSecondHotPeriodIsAnsweredOnTheRealStore() throws Exception {
    List<ProtocolViolation> recorded = new CopyOnWriteArrayList<>();
    try (RelayServer relay = LoopbackBind.relay(MAGIC, emptyReader())) {
      relay.leiosRelay(new LeiosRelayStore(), WIRE);
      relay.violationLog(ProtocolViolationLog.counting(recorded::add));
      relay.start();
      try (Socket socket = new Socket()) {
        MuxChannel notify = connect(socket, relay).channel(DemoLeiosNotify.MINI_PROTOCOL_ID);
        parkedPeriod(notify); // period 1
        parkedPeriod(notify); // period 2: RED before the fix (no reply)
        parkedPeriod(notify); // and every one after
      }
    }
    assertEquals(List.of(), recorded, "clean periods record no violation");
  }

  /** Content in both periods, each from its own subscription; the previous one is closed. */
  @Test
  @Timeout(30)
  void eachHotPeriodServesFromAFreshSubscription() throws Exception {
    ScriptedServable store = new ScriptedServable();
    try (RelayServer relay = LoopbackBind.relay(MAGIC, emptyReader())) {
      relay.leiosRelay(store, WIRE);
      relay.start();
      try (Socket socket = new Socket()) {
        MuxChannel notify = connect(socket, relay).channel(DemoLeiosNotify.MINI_PROTOCOL_ID);
        await(() -> store.sources.size() == 1, "period 1 subscribes");

        // Period 1: one notification, then a parked request cancelled by the quit.
        send(notify, new DemoLeiosNotify.RequestNext());
        store.sources.get(0).queue.add(new DemoLeiosNotify.BlockTxsOffer(POINT));
        assertEquals(new DemoLeiosNotify.BlockTxsOffer(POINT), receiveNotify(notify));
        parkedPeriod(notify);
        await(() -> store.sources.size() == 2, "period 2 subscribes afresh");
        assertTrue(store.sources.get(0).closed, "period 1's subscription is closed");

        // Period 2: served from the new subscription only.
        send(notify, new DemoLeiosNotify.RequestNext());
        store.sources.get(1).queue.add(new DemoLeiosNotify.BlockOffer(POINT, 99));
        assertEquals(new DemoLeiosNotify.BlockOffer(POINT, 99), receiveNotify(notify));
        send(notify, new DemoLeiosNotify.Quit());
        assertInstanceOf(DemoLeiosNotify.Done.class, receiveNotify(notify));
        await(() -> store.sources.size() == 3, "period 3 subscribes afresh");
        assertTrue(store.sources.get(1).closed, "period 2's subscription is closed");
        assertFalse(store.sources.get(2).closed, "the armed subscription stays open");
      }
    }
  }

  /** LeiosFetch also answers in the second period. */
  @Test
  @Timeout(30)
  void leiosFetchAnswersInTheSecondHotPeriod() throws Exception {
    try (RelayServer relay = LoopbackBind.relay(MAGIC, emptyReader())) {
      relay.leiosRelay(new ScriptedServable(), WIRE);
      relay.start();
      try (Socket socket = new Socket()) {
        MuxChannel fetch = connect(socket, relay).channel(DemoLeiosFetch.MINI_PROTOCOL_ID);
        for (int period = 1; period <= 3; period++) {
          fetch.send(new DemoLeiosFetch.BlockRequest(POINT).encode(WIRE));
          DemoLeiosFetch.Block block =
              assertInstanceOf(DemoLeiosFetch.Block.class, receiveFetch(fetch), "period " + period);
          assertEquals(EB.references().size(), block.references().size());
          fetch.send(new DemoLeiosFetch.Done().encode(WIRE));
        }
      }
    }
  }

  /** A violation ends that instance and is recorded, and the next period is still served. */
  @Test
  @Timeout(30)
  void aViolationInPeriodOneDoesNotPreventPeriodTwo() throws Exception {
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
        await(() -> store.sources.size() == 1, "period 1 subscribes");

        notify.send(malformed());
        fetch.send(malformed());
        await(() -> recorded.size() == 2, "both violations are recorded: " + recorded);
        assertTrue(recorded.stream().anyMatch(v -> v.detail().contains("leios-notify")));
        assertTrue(recorded.stream().anyMatch(v -> v.detail().contains("leios-fetch")));

        await(() -> store.sources.size() == 2, "the next instance subscribes afresh");
        assertTrue(store.sources.get(0).closed, "the violated instance's subscription is closed");
        send(notify, new DemoLeiosNotify.RequestNext());
        store.sources.get(1).queue.add(new DemoLeiosNotify.BlockTxsOffer(POINT));
        assertEquals(new DemoLeiosNotify.BlockTxsOffer(POINT), receiveNotify(notify));
        parkedPeriod(notify);

        fetch.send(new DemoLeiosFetch.BlockRequest(POINT).encode(WIRE));
        assertInstanceOf(DemoLeiosFetch.Block.class, receiveFetch(fetch));
        assertEquals(2, recorded.size(), "nothing else is recorded: " + recorded);
      }
    }
  }

  /**
   * The next period's subscription opens when the previous one ends, so a long warm period can see
   * it dropped for lag before the first request. That drop is renewed (nothing was sent on it yet),
   * so the period is still served.
   */
  @Test
  @Timeout(30)
  void aSubscriptionDroppedWhileWarmIsRenewedBeforeTheFirstReply() throws Exception {
    List<ProtocolViolation> recorded = new CopyOnWriteArrayList<>();
    ScriptedServable store = new ScriptedServable();
    try (RelayServer relay = LoopbackBind.relay(MAGIC, emptyReader())) {
      relay.leiosRelay(store, WIRE);
      relay.violationLog(ProtocolViolationLog.counting(recorded::add));
      relay.start();
      try (Socket socket = new Socket()) {
        MuxChannel notify = connect(socket, relay).channel(DemoLeiosNotify.MINI_PROTOCOL_ID);
        parkedPeriod(notify);
        await(() -> store.sources.size() == 2, "period 2 subscribes");
        store.sources.get(1).queue.add(ScriptedSource.DROP); // dropped while the peer is warm

        send(notify, new DemoLeiosNotify.RequestNext());
        await(() -> store.sources.size() == 3, "the dropped subscription is renewed");
        assertTrue(store.sources.get(1).closed, "the dropped subscription is closed");
        store.sources.get(2).queue.add(new DemoLeiosNotify.BlockTxsOffer(POINT));
        assertEquals(new DemoLeiosNotify.BlockTxsOffer(POINT), receiveNotify(notify));
        send(notify, new DemoLeiosNotify.Quit());
        assertInstanceOf(DemoLeiosNotify.Done.class, receiveNotify(notify));
      }
    }
    assertEquals(List.of(), recorded, "a lag drop is not a violation");
  }
}
