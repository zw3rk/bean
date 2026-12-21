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
package com.zw3rk.bean.network.protocols.objectdiffusion;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.MuxChannel;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.ProtocolViolation;
import com.zw3rk.bean.network.protocols.ProtocolException;
import com.zw3rk.bean.network.protocols.ProtocolViolationLog;
import com.zw3rk.bean.network.protocols.ProtocolViolationType;
import java.util.concurrent.CopyOnWriteArrayList;
import java.io.IOException;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.NavigableMap;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * All eleven upstream ObjectDiffusion protocol errors (4 inbound + 7 outbound), each driven by a
 * scripted rogue peer over a paired mux: the detecting driver must throw the typed {@link
 * ObjectDiffusionProtocolException.Kind} and tear the connection down (mux closed).
 */
final class ObjectDiffusionProtocolErrorsTest {

  private static final ObjectDiffusion.Codec<Long, Long> CODEC =
      new ObjectDiffusion.Codec<Long, Long>(
          (w, id) -> w.writeUInt(id), CborReader::readUInt, (w, o) -> w.writeUInt(o), CborReader::readUInt);

  private Mux clientMux;
  private Mux serverMux;
  /** L-1: per-test counting violation log — every typed error must record exactly one violation. */
  private ProtocolViolationLog violations;
  private final List<ProtocolViolation> recordedViolations = new CopyOnWriteArrayList<>();

  @AfterEach
  void tearDown() {
    if (clientMux != null) {
      clientMux.close();
    }
    if (serverMux != null) {
      serverMux.close();
    }
  }

  private void connect() throws IOException {
    recordedViolations.clear();
    violations = ProtocolViolationLog.counting(recordedViolations::add);
    PipedInputStream aIn = new PipedInputStream(1 << 16);
    PipedInputStream bIn = new PipedInputStream(1 << 16);
    PipedOutputStream aOut = new PipedOutputStream(bIn);
    PipedOutputStream bOut = new PipedOutputStream(aIn);
    clientMux = new Mux(new StreamBearer(aIn, aOut));
    serverMux = new Mux(new StreamBearer(bIn, bOut));
    clientMux.acceptedPerasSupport(true);
    serverMux.acceptedPerasSupport(true);
    clientMux.start();
    serverMux.start();
  }

  private MuxChannel clientChannel() {
    return clientMux.channel(MiniProtocolId.PERAS_CERT);
  }

  private MuxChannel serverChannel() {
    return serverMux.responderChannel(MiniProtocolId.PERAS_CERT);
  }

  private static ObjectDiffusionInbound.PoolWriter<Long, Long> sink() {
    return new ObjectDiffusionInbound.PoolWriter<>() {
      private final List<Long> got = new ArrayList<>();

      @Override
      public Long idOf(Long object) {
        return object;
      }

      @Override
      public synchronized boolean hasObject(Long id) {
        return got.contains(id);
      }

      @Override
      public synchronized void addObjects(List<Long> objects) {
        got.addAll(objects);
      }
    };
  }

  private static ObjectDiffusionOutbound.PoolReader<Long, Long> pool(List<Long> objects) {
    return new ObjectDiffusionOutbound.PoolReader<>() {
      @Override
      public Long idOf(Long object) {
        return object;
      }

      @Override
      public long zeroTicket() {
        return -1L;
      }

      @Override
      public NavigableMap<Long, Long> objectsAfter(long ticket, int max) {
        NavigableMap<Long, Long> out = new TreeMap<>();
        for (long t = ticket + 1; t < objects.size() && out.size() < max; t++) {
          out.put(t, objects.get((int) t));
        }
        return out;
      }

      @Override
      public NavigableMap<Long, Long> awaitObjectsAfter(long ticket, int max) {
        return objectsAfter(ticket, max);
      }
    };
  }

  private void sendClient(ObjectDiffusion<Long, Long> message) {
    clientChannel().send(CODEC.encode(message));
  }

  private void sendServer(ObjectDiffusion<Long, Long> message) {
    serverChannel().send(CODEC.encode(message));
  }

  private ObjectDiffusion<Long, Long> recvClient() {
    return clientChannel().receive(CODEC::decode);
  }

  private ObjectDiffusion<Long, Long> recvServer() {
    return serverChannel().receive(CODEC::decode);
  }

  /** Start the inbound driver; returns its error capture and thread. */
  private Thread startInbound(ObjectDiffusion.Caps caps, AtomicReference<Throwable> error) {
    ObjectDiffusionInbound<Long, Long> inbound =
        new ObjectDiffusionInbound<Long, Long>(
            clientChannel(), CODEC, caps, sink(), "rogue-server", violations, null);
    return Thread.ofVirtual()
        .name("rogue-test-inbound")
        .uncaughtExceptionHandler((t, e) -> error.compareAndSet(null, e))
        .start(inbound::run);
  }

  /** Start the outbound driver; returns its error capture and thread. */
  private Thread startOutbound(int maxUnacked, List<Long> objects, AtomicReference<Throwable> error) {
    ObjectDiffusionOutbound<Long, Long> outbound =
        new ObjectDiffusionOutbound<Long, Long>(
            serverChannel(), CODEC, maxUnacked, pool(objects), "rogue-client", violations);
    return Thread.ofVirtual()
        .name("rogue-test-outbound")
        .uncaughtExceptionHandler((t, e) -> error.compareAndSet(null, e))
        .start(outbound::run);
  }

  private ObjectDiffusionProtocolException.Kind awaitKind(
      Thread driver, AtomicReference<Throwable> error) throws InterruptedException {
    driver.join(TimeUnit.SECONDS.toMillis(10));
    assertEquals(Thread.State.TERMINATED, driver.getState(), "driver thread must have exited");
    Throwable thrown = error.get();
    ObjectDiffusionProtocolException typed =
        assertInstanceOf(ObjectDiffusionProtocolException.class, thrown, "driver threw: " + thrown);
    // L-1: the detecting driver must have recorded exactly one PROTOCOL_STATE violation.
    assertEquals(1, violations.total(), "exactly one violation recorded: " + recordedViolations);
    assertEquals(1, violations.count(ProtocolViolationType.PROTOCOL_STATE));
    assertEquals("PROTOCOL_STATE", recordedViolations.get(0).type().name());
    return typed.kind();
  }

  // ---- inbound errors (rogue server) ------------------------------------------------------------------

  @Test
  @Timeout(20)
  void inboundIdsNotRequested() throws Exception {
    connect();
    AtomicReference<Throwable> error = new AtomicReference<>();
    Thread client = startInbound(new ObjectDiffusion.Caps(10, 10, 10), error);
    assertInstanceOf(ObjectDiffusion.Init.class, recvServer());
    ObjectDiffusion.RequestObjectIds<Long, Long> req =
        assertInstanceOf(ObjectDiffusion.RequestObjectIds.class, recvServer());
    assertEquals(10, req.req(), "blocking request size");
    sendServer(new ObjectDiffusion.ReplyObjectIds<>(List.of(1L, 2L, 3L, 4L, 5L, 6L, 7L, 8L, 9L, 10L, 11L)));
    assertEquals(
        ObjectDiffusionProtocolException.Kind.OBJECT_IDS_NOT_REQUESTED, awaitKind(client, error));
    assertFalse(clientChannel().isOpen(), "violation must tear the connection down");
  }

  @Test
  @Timeout(20)
  void inboundIdsDuplicate() throws Exception {
    connect();
    AtomicReference<Throwable> error = new AtomicReference<>();
    Thread client = startInbound(new ObjectDiffusion.Caps(10, 10, 10), error);
    assertInstanceOf(ObjectDiffusion.Init.class, recvServer());
    recvServer(); // blocking ids request
    sendServer(new ObjectDiffusion.ReplyObjectIds<>(List.of(5L, 5L)));
    assertEquals(ObjectDiffusionProtocolException.Kind.OBJECT_IDS_DUPLICATE, awaitKind(client, error));
    assertFalse(clientChannel().isOpen());
  }

  @Test
  @Timeout(20)
  void inboundIdsAlreadyKnown() throws Exception {
    connect();
    AtomicReference<Throwable> error = new AtomicReference<>();
    // maxObjsReq=1 keeps id 2 unacknowledged in the FIFO while ids are re-announced.
    Thread client = startInbound(new ObjectDiffusion.Caps(10, 10, 1), error);
    assertInstanceOf(ObjectDiffusion.Init.class, recvServer());
    recvServer(); // blocking ids request (req=10)
    sendServer(new ObjectDiffusion.ReplyObjectIds<>(List.of(1L, 2L)));
    assertInstanceOf(ObjectDiffusion.RequestObjects.class, recvServer()); // [1]
    assertInstanceOf(ObjectDiffusion.RequestObjectIds.class, recvServer()); // pipelined ids
    sendServer(new ObjectDiffusion.ReplyObjects<>(List.of(1L))); // acks 1 only; 2 still in FIFO
    recvServer(); // RequestObjects[2]
    recvServer(); // pipelined ids request
    sendServer(new ObjectDiffusion.ReplyObjectIds<>(List.of(2L))); // re-announce of a live id
    assertEquals(
        ObjectDiffusionProtocolException.Kind.OBJECT_IDS_ALREADY_KNOWN, awaitKind(client, error));
    assertFalse(clientChannel().isOpen());
  }

  @Test
  @Timeout(20)
  void inboundObjectsDifferentThanRequested() throws Exception {
    connect();
    AtomicReference<Throwable> error = new AtomicReference<>();
    Thread client = startInbound(new ObjectDiffusion.Caps(10, 10, 10), error);
    assertInstanceOf(ObjectDiffusion.Init.class, recvServer());
    recvServer(); // blocking ids request
    sendServer(new ObjectDiffusion.ReplyObjectIds<>(List.of(1L, 2L)));
    ObjectDiffusion.RequestObjects<Long, Long> objsReq =
        assertInstanceOf(ObjectDiffusion.RequestObjects.class, recvServer());
    assertEquals(List.of(1L, 2L), objsReq.ids());
    recvServer(); // pipelined ids request
    sendServer(new ObjectDiffusion.ReplyObjects<>(List.of(1L, 3L))); // swapped 2 for unrequested 3
    assertEquals(
        ObjectDiffusionProtocolException.Kind.OBJECTS_DIFFERENT_THAN_REQUESTED,
        awaitKind(client, error));
    assertFalse(clientChannel().isOpen());
  }

  // ---- outbound errors (rogue client) ------------------------------------------------------------------

  @Test
  @Timeout(20)
  void outboundAckedTooMany() throws Exception {
    connect();
    AtomicReference<Throwable> error = new AtomicReference<>();
    Thread server = startOutbound(10, List.of(), error);
    sendClient(new ObjectDiffusion.Init<>());
    sendClient(new ObjectDiffusion.RequestObjectIds<>(false, 1, 1)); // ack 1 with empty FIFO
    assertEquals(
        ObjectDiffusionProtocolException.Kind.ACKED_TOO_MANY_OBJECT_IDS, awaitKind(server, error));
    assertFalse(serverChannel().isOpen());
  }

  @Test
  @Timeout(20)
  void outboundRequestedNothingBlocking() throws Exception {
    connect();
    AtomicReference<Throwable> error = new AtomicReference<>();
    Thread server = startOutbound(10, List.of(100L), error);
    sendClient(new ObjectDiffusion.Init<>());
    sendClient(new ObjectDiffusion.RequestObjectIds<>(true, 0, 0));
    assertEquals(
        ObjectDiffusionProtocolException.Kind.REQUESTED_NOTHING, awaitKind(server, error));
    assertFalse(serverChannel().isOpen());
  }

  @Test
  @Timeout(20)
  void outboundRequestedNothingNonBlocking() throws Exception {
    connect();
    AtomicReference<Throwable> error = new AtomicReference<>();
    Thread server = startOutbound(10, List.of(100L), error);
    sendClient(new ObjectDiffusion.Init<>());
    sendClient(new ObjectDiffusion.RequestObjectIds<>(false, 0, 0));
    assertEquals(
        ObjectDiffusionProtocolException.Kind.REQUESTED_NOTHING, awaitKind(server, error));
    assertFalse(serverChannel().isOpen());
  }

  @Test
  @Timeout(20)
  void outboundRequestedTooMany() throws Exception {
    connect();
    AtomicReference<Throwable> error = new AtomicReference<>();
    Thread server = startOutbound(10, List.of(), error);
    sendClient(new ObjectDiffusion.Init<>());
    sendClient(new ObjectDiffusion.RequestObjectIds<>(false, 0, 11)); // 11 > maxUnacked 10
    assertEquals(
        ObjectDiffusionProtocolException.Kind.REQUESTED_TOO_MANY_OBJECT_IDS, awaitKind(server, error));
    assertFalse(serverChannel().isOpen());
  }

  @Test
  @Timeout(20)
  void outboundRequestNonBlocking() throws Exception {
    connect();
    AtomicReference<Throwable> error = new AtomicReference<>();
    Thread server = startOutbound(10, List.of(), error);
    sendClient(new ObjectDiffusion.Init<>());
    sendClient(new ObjectDiffusion.RequestObjectIds<>(false, 0, 1)); // FIFO empty: must block
    assertEquals(
        ObjectDiffusionProtocolException.Kind.REQUEST_NON_BLOCKING, awaitKind(server, error));
    assertFalse(serverChannel().isOpen());
  }

  @Test
  @Timeout(20)
  void outboundRequestBlocking() throws Exception {
    connect();
    AtomicReference<Throwable> error = new AtomicReference<>();
    Thread server = startOutbound(10, List.of(100L), error);
    sendClient(new ObjectDiffusion.Init<>());
    sendClient(new ObjectDiffusion.RequestObjectIds<>(true, 0, 1));
    ObjectDiffusion.ReplyObjectIds<Long, Long> reply =
        assertInstanceOf(ObjectDiffusion.ReplyObjectIds.class, recvClient());
    assertEquals(List.of(100L), reply.ids());
    sendClient(new ObjectDiffusion.RequestObjectIds<>(true, 0, 1)); // 100 still unacknowledged
    assertEquals(
        ObjectDiffusionProtocolException.Kind.REQUEST_BLOCKING, awaitKind(server, error));
    assertFalse(serverChannel().isOpen());
  }

  @Test
  @Timeout(20)
  void outboundRequestedUnavailableObject() throws Exception {
    connect();
    AtomicReference<Throwable> error = new AtomicReference<>();
    Thread server = startOutbound(10, List.of(100L), error);
    sendClient(new ObjectDiffusion.Init<>());
    sendClient(new ObjectDiffusion.RequestObjectIds<>(true, 0, 1));
    assertInstanceOf(ObjectDiffusion.ReplyObjectIds.class, recvClient());
    sendClient(new ObjectDiffusion.RequestObjects<>(List.of(99L))); // never announced
    assertEquals(
        ObjectDiffusionProtocolException.Kind.REQUESTED_UNAVAILABLE_OBJECT, awaitKind(server, error));
    assertFalse(serverChannel().isOpen());
  }

  @Test
  @Timeout(20)
  void outboundRequestedDuplicateObject() throws Exception {
    connect();
    AtomicReference<Throwable> error = new AtomicReference<>();
    Thread server = startOutbound(10, List.of(100L), error);
    sendClient(new ObjectDiffusion.Init<>());
    sendClient(new ObjectDiffusion.RequestObjectIds<>(true, 0, 1));
    assertInstanceOf(ObjectDiffusion.ReplyObjectIds.class, recvClient());
    sendClient(new ObjectDiffusion.RequestObjects<>(List.of(100L, 100L)));
    assertEquals(
        ObjectDiffusionProtocolException.Kind.REQUESTED_DUPLICATE_OBJECT, awaitKind(server, error));
    assertFalse(serverChannel().isOpen());
    assertTrue(server.isAlive() == false);
  }

  @Test
  @Timeout(20)
  void outboundRejectsNonInitFirstMessage() throws Exception {
    connect();
    AtomicReference<Throwable> error = new AtomicReference<>();
    Thread server = startOutbound(10, List.of(100L), error);
    sendClient(new ObjectDiffusion.RequestObjectIds<>(true, 0, 1)); // no MsgInit
    server.join(TimeUnit.SECONDS.toMillis(10));
    assertEquals(Thread.State.TERMINATED, server.getState());
    assertTrue(error.get() != null, "driver must fail on a missing MsgInit");
    assertFalse(serverChannel().isOpen());
  }

  // ---- H-4/M-5/M-1 regressions -----------------------------------------------------------

  @Test
  @Timeout(20)
  void outboundReRequestOfAlreadyServedObjectRejected() throws Exception {
    connect();
    AtomicReference<Throwable> error = new AtomicReference<>();
    Thread server = startOutbound(10, List.of(100L), error);
    sendClient(new ObjectDiffusion.Init<>());
    sendClient(new ObjectDiffusion.RequestObjectIds<>(true, 0, 1));
    assertInstanceOf(ObjectDiffusion.ReplyObjectIds.class, recvClient());
    sendClient(new ObjectDiffusion.RequestObjects<>(List.of(100L)));
    assertInstanceOf(ObjectDiffusion.ReplyObjects.class, recvClient());
    // H-4: same id again without ack — the 10,000x amplification vector must be refused.
    sendClient(new ObjectDiffusion.RequestObjects<>(List.of(100L)));
    assertEquals(
        ObjectDiffusionProtocolException.Kind.REQUESTED_UNAVAILABLE_OBJECT, awaitKind(server, error));
  }

  @Test
  @Timeout(20)
  void outboundEmptyRequestObjectsRejected() throws Exception {
    connect();
    AtomicReference<Throwable> error = new AtomicReference<>();
    Thread server = startOutbound(10, List.of(100L), error);
    sendClient(new ObjectDiffusion.Init<>());
    sendClient(new ObjectDiffusion.RequestObjectIds<>(true, 0, 1));
    assertInstanceOf(ObjectDiffusion.ReplyObjectIds.class, recvClient());
    sendClient(new ObjectDiffusion.RequestObjects<>(List.of()));
    assertEquals(
        ObjectDiffusionProtocolException.Kind.REQUESTED_NOTHING, awaitKind(server, error));
  }

  @Test
  @Timeout(20)
  void inboundDuplicateObjectsForOneIdRejected() throws Exception {
    connect();
    AtomicReference<Throwable> error = new AtomicReference<>();
    Thread client = startInbound(new ObjectDiffusion.Caps(10, 10, 10), error);
    assertInstanceOf(ObjectDiffusion.Init.class, recvServer());
    recvServer(); // blocking ids request
    sendServer(new ObjectDiffusion.ReplyObjectIds<>(List.of(1L)));
    assertInstanceOf(ObjectDiffusion.RequestObjects.class, recvServer()); // [1]
    recvServer(); // pipelined ids request
    sendServer(new ObjectDiffusion.ReplyObjects<>(List.of(1L, 1L))); // M-5 duplicate copies
    assertEquals(
        ObjectDiffusionProtocolException.Kind.OBJECTS_DIFFERENT_THAN_REQUESTED,
        awaitKind(client, error));
  }

  @Test
  @Timeout(20)
  void inboundShortWaitTimesOutOnSilentServer() throws Exception {
    connect();
    AtomicReference<Throwable> error = new AtomicReference<>();
    // M-1: 300 ms shortWait for the objects reply the rogue server never sends.
    ObjectDiffusionInbound<Long, Long> inbound =
        new ObjectDiffusionInbound<Long, Long>(
            clientChannel(),
            CODEC,
            new ObjectDiffusion.Caps(10, 10, 10),
            sink(),
            "rogue-server",
            violations,
            null,
            300_000_000L);
    Thread client =
        Thread.ofVirtual()
            .name("rogue-test-inbound-shortwait")
            .uncaughtExceptionHandler((t, e) -> error.compareAndSet(null, e))
            .start(inbound::run);
    assertInstanceOf(ObjectDiffusion.Init.class, recvServer());
    recvServer(); // blocking ids request
    sendServer(new ObjectDiffusion.ReplyObjectIds<>(List.of(1L)));
    assertInstanceOf(ObjectDiffusion.RequestObjects.class, recvServer()); // [1] — then silence
    client.join(TimeUnit.SECONDS.toMillis(5));
    assertEquals(Thread.State.TERMINATED, client.getState(), "shortWait must end the wait");
    assertEquals(null, error.get(), "a shortWait timeout is a clean mux end, not a violation");
    // NEW HIGH-1: the timeout must tear the connection down (no pinned unread channel).
    assertTrue(clientMux.isClosed(), "shortWait timeout must close the client mux");
  }

  @Test
  @Timeout(20)
  void drainShortWaitTimeoutSendsNoMsgDone() throws Exception {
    connect();
    AtomicReference<Throwable> error = new AtomicReference<>();
    java.util.concurrent.atomic.AtomicBoolean terminate =
        new java.util.concurrent.atomic.AtomicBoolean(false);
    ObjectDiffusionInbound<Long, Long> inbound =
        new ObjectDiffusionInbound<Long, Long>(
            clientChannel(),
            CODEC,
            new ObjectDiffusion.Caps(10, 10, 10),
            sink(),
            "rogue-server",
            violations,
            terminate::get,
            300_000_000L);
    Thread client =
        Thread.ofVirtual()
            .name("rogue-test-inbound-drain-timeout")
            .uncaughtExceptionHandler((th, e) -> error.compareAndSet(null, e))
            .start(inbound::run);
    assertInstanceOf(ObjectDiffusion.Init.class, recvServer());
    recvServer(); // blocking ids request
    sendServer(new ObjectDiffusion.ReplyObjectIds<>(List.of(1L)));
    assertInstanceOf(ObjectDiffusion.RequestObjects.class, recvServer()); // [1]
    recvServer(); // pipelined ids request — its reply is now owed during drain()
    terminate.set(true);
    sendServer(new ObjectDiffusion.ReplyObjects<>(List.of(1L))); // collected, then drain() waits
    client.join(TimeUnit.SECONDS.toMillis(5));
    assertEquals(Thread.State.TERMINATED, client.getState(), "drain timeout must end the driver");
    assertTrue(clientMux.isClosed(), "drain shortWait timeout must close the mux (NEW HIGH-1)");
    // Zero MsgDone ([5]): the server must observe teardown, never a Done message, because
    // the server still held agency (the drained ids reply never arrived).
    try {
      ObjectDiffusion<Long, Long> stray =
          serverChannel().receive(CODEC::decode, 500_000_000L);
      fail("expected teardown during drain, got stray message (MsgDone?): " + stray);
    } catch (com.zw3rk.bean.network.mux.MuxException expected) {
      // teardown observed — no MsgDone was sent
    }
  }

  @Test
  @Timeout(20)
  void drainRejectsOutOfStateReply() throws Exception {
    connect();
    AtomicReference<Throwable> error = new AtomicReference<>();
    java.util.concurrent.atomic.AtomicBoolean terminate =
        new java.util.concurrent.atomic.AtomicBoolean(false);
    ObjectDiffusionInbound<Long, Long> inbound =
        new ObjectDiffusionInbound<Long, Long>(
            clientChannel(),
            CODEC,
            new ObjectDiffusion.Caps(10, 10, 10),
            sink(),
            "rogue-server",
            violations,
            terminate::get,
            5_000_000_000L);
    Thread client =
        Thread.ofVirtual()
            .name("rogue-test-inbound-drain-outofstate")
            .uncaughtExceptionHandler((th, e) -> error.compareAndSet(null, e))
            .start(inbound::run);
    assertInstanceOf(ObjectDiffusion.Init.class, recvServer());
    recvServer(); // blocking ids request
    sendServer(new ObjectDiffusion.ReplyObjectIds<>(List.of(1L)));
    assertInstanceOf(ObjectDiffusion.RequestObjects.class, recvServer()); // [1]
    recvServer(); // pipelined ids request
    terminate.set(true);
    sendServer(new ObjectDiffusion.ReplyObjects<>(List.of(1L))); // collected -> drain() next
    // drain() owes MsgReplyObjectIds for the pipelined ids request; a second
    // MsgReplyObjects is out of state and must be rejected (M-5).
    sendServer(new ObjectDiffusion.ReplyObjects<>(List.of(1L)));
    client.join(TimeUnit.SECONDS.toMillis(10));
    assertEquals(Thread.State.TERMINATED, client.getState());
    Throwable thrown = error.get();
    assertInstanceOf(ProtocolException.class, thrown, "driver threw: " + thrown);
    assertEquals(1, violations.total(), "exactly one violation recorded: " + recordedViolations);
    assertEquals(1, violations.count(ProtocolViolationType.PROTOCOL_STATE));
    assertTrue(clientMux.isClosed(), "out-of-state drain reply tears the connection down");
  }
}
