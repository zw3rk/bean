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
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.ProtocolViolationLog;
import java.io.IOException;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.NavigableMap;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Smoke replay of upstream {@code ObjectDiffusion/Smoke.hs} (and its PerasCert/PerasVote
 * specializations) over paired in-memory muxes: inbound client ↔ outbound server, ticket-cursor
 * ordering, pre-acknowledgement, multi-batch pipelining under tight caps, and a blocking wait
 * that completes when objects arrive late.
 */
final class ObjectDiffusionSmokeTest {

  private static final ObjectDiffusion.Codec<Long, Long> CODEC =
      new ObjectDiffusion.Codec<Long, Long>(
          (w, id) -> w.writeUInt(id), CborReader::readUInt, (w, o) -> w.writeUInt(o), CborReader::readUInt);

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

  private void connect() throws IOException {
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

  /** Ticket-indexed pool: ticket = insertion index (upstream smoke pool parity). */
  private static final class Pool implements ObjectDiffusionOutbound.PoolReader<Long, Long> {
    private final List<Long> objects = new ArrayList<>();

    Pool(List<Long> initial) {
      objects.addAll(initial);
    }

    synchronized void add(long object) {
      objects.add(object);
      notifyAll();
    }

    @Override
    public Long idOf(Long object) {
      return object;
    }

    @Override
    public long zeroTicket() {
      return -1L; // tickets are 0-based indices here; strictly-greater semantics
    }

    @Override
    public synchronized NavigableMap<Long, Long> objectsAfter(long ticket, int max) {
      NavigableMap<Long, Long> out = new TreeMap<>();
      for (long t = ticket + 1; t < objects.size() && out.size() < max; t++) {
        out.put(t, objects.get((int) t));
      }
      return out;
    }

    @Override
    public synchronized NavigableMap<Long, Long> awaitObjectsAfter(long ticket, int max)
        throws InterruptedException {
      while (ticket + 1 >= objects.size()) {
        wait();
      }
      return objectsAfter(ticket, max);
    }
  }

  private static final class Sink implements ObjectDiffusionInbound.PoolWriter<Long, Long> {
    final List<Long> received = new ArrayList<>();

    @Override
    public Long idOf(Long object) {
      return object;
    }

    @Override
    public synchronized boolean hasObject(Long id) {
      return received.contains(id);
    }

    @Override
    public synchronized void addObjects(List<Long> objects) {
      received.addAll(objects);
    }

    synchronized List<Long> snapshot() {
      return List.copyOf(received);
    }
  }

  private static void awaitUntil(String what, BooleanSupplier condition) throws InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
    while (!condition.getAsBoolean()) {
      if (System.nanoTime() > deadline) {
        fail("timed out waiting for: " + what);
      }
      Thread.sleep(10);
    }
  }

  private record Session(Pool pool, Sink sink, Thread client, Thread server, AtomicReference<Throwable> clientError, AtomicReference<Throwable> serverError) {}

  private Session start(List<Long> initial, ObjectDiffusion.Caps caps, BooleanSupplier terminate) throws IOException {
    connect();
    Pool pool = new Pool(initial);
    Sink sink = new Sink();
    AtomicReference<Throwable> clientError = new AtomicReference<>();
    AtomicReference<Throwable> serverError = new AtomicReference<>();
    ObjectDiffusionOutbound<Long, Long> outbound =
        new ObjectDiffusionOutbound<>(
            serverMux.responderChannel(MiniProtocolId.PERAS_CERT),
            CODEC,
            caps.maxUnacked(),
            pool,
            "smoke-server",
            ProtocolViolationLog.shared());
    ObjectDiffusionInbound<Long, Long> inbound =
        new ObjectDiffusionInbound<>(
            clientMux.channel(MiniProtocolId.PERAS_CERT),
            CODEC,
            caps,
            sink,
            "smoke-client",
            ProtocolViolationLog.shared(),
            terminate);
    Thread server =
        Thread.ofVirtual()
            .name("smoke-outbound")
            .uncaughtExceptionHandler((t, e) -> serverError.compareAndSet(null, e))
            .start(outbound::run);
    Thread client =
        Thread.ofVirtual()
            .name("smoke-inbound")
            .uncaughtExceptionHandler((t, e) -> clientError.compareAndSet(null, e))
            .start(inbound::run);
    return new Session(pool, sink, client, server, clientError, serverError);
  }

  @Test
  @Timeout(20)
  void transfersAllObjectsInOrderUnderTightCaps() throws Exception {
    // genProtocolConstants-style tight caps: pipelining must respect maxUnacked=5 throughout.
    List<Long> objects = List.of(11L, 22L, 33L, 44L, 55L, 66L, 77L, 88L, 99L, 111L, 122L, 133L);
    Session s = start(objects, new ObjectDiffusion.Caps(5, 3, 2), null);
    awaitUntil("all objects received", () -> s.sink().snapshot().equals(objects));
    assertEquals(objects, s.sink().snapshot(), "ticket order must be preserved end-to-end");
    assertTrue(s.clientError().get() == null, "client failed: " + s.clientError().get());
    assertTrue(s.serverError().get() == null, "server failed: " + s.serverError().get());
  }

  @Test
  @Timeout(20)
  void blockingWaitCompletesWhenObjectsArriveLate() throws Exception {
    Session s = start(List.of(), new ObjectDiffusion.Caps(10, 10, 10), null);
    Thread.sleep(150); // client is parked in its blocking ids request, server in its await
    s.pool().add(501L);
    s.pool().add(502L);
    s.pool().add(503L);
    awaitUntil("late objects received", () -> s.sink().snapshot().equals(List.of(501L, 502L, 503L)));
    assertTrue(s.clientError().get() == null, "client failed: " + s.clientError().get());
    assertTrue(s.serverError().get() == null, "server failed: " + s.serverError().get());
  }

  @Test
  @Timeout(20)
  void gracefulTerminateSendsDoneAfterDrain() throws Exception {
    AtomicBoolean terminate = new AtomicBoolean(false);
    Session s = start(List.of(7L, 8L), new ObjectDiffusion.Caps(10, 10, 10), terminate::get);
    awaitUntil("initial objects received", () -> s.sink().snapshot().equals(List.of(7L, 8L)));
    terminate.set(true);
    s.pool().add(9L); // releases the client's blocking wait; the drain then ends with MsgDone
    s.client().join(TimeUnit.SECONDS.toMillis(10));
    s.server().join(TimeUnit.SECONDS.toMillis(10));
    assertEquals(Thread.State.TERMINATED, s.client().getState(), "client must exit after MsgDone");
    assertEquals(Thread.State.TERMINATED, s.server().getState(), "server must exit on MsgDone");
    assertTrue(s.clientError().get() == null, "client failed: " + s.clientError().get());
    assertTrue(s.serverError().get() == null, "server failed: " + s.serverError().get());
  }

  @Test
  @Timeout(20)
  void preExistingObjectsArePreAcknowledgedNotReRequested() throws Exception {
    // Seed the sink with 2 and 4 as if learned from another peer before this session. The
    // seeding must happen before the drivers start, or the race makes the test vacuous.
    connect();
    Pool pool = new Pool(List.of(1L, 2L, 3L, 4L));
    Sink sink = new Sink();
    sink.addObjects(List.of(2L, 4L));
    AtomicReference<Throwable> clientError = new AtomicReference<>();
    AtomicReference<Throwable> serverError = new AtomicReference<>();
    ObjectDiffusion.Caps caps = new ObjectDiffusion.Caps(10, 10, 10);
    Thread server =
        Thread.ofVirtual()
            .name("smoke-outbound")
            .uncaughtExceptionHandler((t, e) -> serverError.compareAndSet(null, e))
            .start(
                new ObjectDiffusionOutbound<>(
                        serverMux.responderChannel(MiniProtocolId.PERAS_CERT),
                        CODEC,
                        caps.maxUnacked(),
                        pool,
                        "smoke-server",
                        ProtocolViolationLog.shared())
                    ::run);
    Thread client =
        Thread.ofVirtual()
            .name("smoke-inbound")
            .uncaughtExceptionHandler((t, e) -> clientError.compareAndSet(null, e))
            .start(
                new ObjectDiffusionInbound<>(
                        clientMux.channel(MiniProtocolId.PERAS_CERT),
                        CODEC,
                        caps,
                        sink,
                        "smoke-client",
                        ProtocolViolationLog.shared(),
                        null)
                    ::run);
    Session s = new Session(pool, sink, client, server, clientError, serverError);
    awaitUntil("all objects present exactly once", () -> s.sink().snapshot().size() == 4);
    List<Long> got = s.sink().snapshot();
    assertEquals(4, got.size(), "no object may be stored twice: " + got);
    assertTrue(got.containsAll(List.of(1L, 2L, 3L, 4L)), "missing objects: " + got);
    assertTrue(s.clientError().get() == null, "client failed: " + s.clientError().get());
  }
}
