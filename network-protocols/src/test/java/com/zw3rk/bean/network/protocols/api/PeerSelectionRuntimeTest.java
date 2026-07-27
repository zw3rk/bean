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
package com.zw3rk.bean.network.protocols.api;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

final class PeerSelectionRuntimeTest {

  private static final PeerDeliveryObserver.Peer PEER =
      new PeerDeliveryObserver.Peer(new byte[] {127, 0, 0, 1}, 3001);

  private static PeerDeliveryObserver.Peer peer(int lastOctet) {
    return new PeerDeliveryObserver.Peer(
        new byte[] {127, 0, 0, (byte) lastOctet}, 3001);
  }

  @Test
  void deterministicTransportLifecycleStaysBehindFacadeTypes() {
    AtomicBoolean activated = new AtomicBoolean();
    AtomicBoolean closed = new AtomicBoolean();
    PeerSelectionRuntime.Transport transport =
        peer ->
            Optional.of(
                new PeerSelectionRuntime.Connection() {
                  @Override
                  public PeerDeliveryObserver.Peer peer() {
                    return peer;
                  }

                  @Override
                  public void activate() {
                    activated.set(true);
                  }

                  @Override
                  public void deactivate() {
                    activated.set(false);
                  }

                  @Override
                  public List<PeerDeliveryObserver.Peer> discover(int limit) {
                    return List.of();
                  }

                  @Override
                  public boolean isAlive() {
                    return !closed.get();
                  }

                  @Override
                  public boolean supportsPeerSharing() {
                    return false;
                  }

                  @Override
                  public void close() {
                    closed.set(true);
                  }
                });
    PeerSelectionRuntime.Settings settings =
        new PeerSelectionRuntime.Settings(
            new PeerSelectionRuntime.Targets(0, 1, 1, 1),
            Set.of(),
            Set.of(PEER),
            Duration.ofMillis(1));

    try (PeerSelectionRuntime runtime =
        PeerSelectionRuntime.createDeterministic(
            settings, transport, new PeerDeliveryObserver(), Runnable::run)) {
      runtime.converge(8);
      assertTrue(activated.get());
      assertEquals(Set.of(PEER), runtime.snapshot().active());
    }
    assertTrue(closed.get());
  }

  @Test
  void rootReplacementsAreAppliedFifoWithoutAbruptlyClosingAnActivePeer() {
    PeerDeliveryObserver.Peer firstRoot = peer(1);
    PeerDeliveryObserver.Peer intermediateConfigured = peer(2);
    PeerDeliveryObserver.Peer intermediateLocal = peer(3);
    PeerDeliveryObserver.Peer finalConfigured = peer(4);
    PeerDeliveryObserver.Peer finalLocal = peer(5);
    AtomicInteger closes = new AtomicInteger();
    PeerSelectionRuntime.Transport transport =
        candidate ->
            Optional.of(
                new PeerSelectionRuntime.Connection() {
                  @Override
                  public PeerDeliveryObserver.Peer peer() {
                    return candidate;
                  }

                  @Override
                  public void activate() {}

                  @Override
                  public void deactivate() {}

                  @Override
                  public List<PeerDeliveryObserver.Peer> discover(int limit) {
                    return List.of();
                  }

                  @Override
                  public boolean isAlive() {
                    return true;
                  }

                  @Override
                  public boolean supportsPeerSharing() {
                    return false;
                  }

                  @Override
                  public void close() {
                    closes.incrementAndGet();
                  }
                });
    PeerSelectionRuntime runtime =
        PeerSelectionRuntime.createDeterministic(
            new PeerSelectionRuntime.Settings(
                new PeerSelectionRuntime.Targets(0, 5, 1, 1),
                Set.of(firstRoot),
                Set.of(),
                Duration.ofMillis(1)),
            transport,
            new PeerDeliveryObserver(),
            Runnable::run);
    runtime.converge(8);

    runtime.replaceRoots(
        new PeerSelectionRuntime.Roots(
            Set.of(intermediateConfigured), Set.of(intermediateLocal)));
    runtime.replaceRoots(
        new PeerSelectionRuntime.Roots(Set.of(finalConfigured), Set.of(finalLocal)));

    assertEquals(
        new PeerSelectionRuntime.Roots(Set.of(firstRoot), Set.of()), runtime.roots());
    assertFalse(
        runtime.snapshot().known().contains(intermediateConfigured),
        "root changes wait for the actor's next serialized tick");

    runtime.converge(1);

    assertEquals(
        new PeerSelectionRuntime.Roots(Set.of(finalConfigured), Set.of(finalLocal)),
        runtime.roots());
    assertEquals(
        Set.of(
            firstRoot,
            intermediateConfigured,
            intermediateLocal,
            finalConfigured,
            finalLocal),
        runtime.snapshot().known(),
        "both queued replacements apply in FIFO order before the final roots are published");
    assertEquals(Set.of(firstRoot), runtime.snapshot().active());
    assertEquals(0, closes.get(), "replacing roots must not abruptly close an active peer");

    runtime.close();
    assertEquals(1, closes.get(), "runtime close still owns the retained connection");
    assertThrows(
        IllegalStateException.class,
        () -> runtime.replaceRoots(new PeerSelectionRuntime.Roots(Set.of(), Set.of())));
  }

  @Test
  void deadWarmConnectionIsReapedAndRedialed() {
    AtomicInteger dials = new AtomicInteger();
    AtomicReference<AtomicBoolean> currentAlive = new AtomicReference<>();
    PeerSelectionRuntime.Transport transport =
        peer -> {
          dials.incrementAndGet();
          AtomicBoolean alive = new AtomicBoolean(true);
          currentAlive.set(alive);
          return Optional.of(connection(peer, new AtomicBoolean(false), alive));
        };
    PeerSelectionRuntime runtime =
        PeerSelectionRuntime.createDeterministic(
            new PeerSelectionRuntime.Settings(
                new PeerSelectionRuntime.Targets(0, 1, 1, 0),
                Set.of(),
                Set.of(PEER),
                Duration.ofMillis(1)),
            transport,
            new PeerDeliveryObserver(),
            Runnable::run);

    runtime.converge(8);
    currentAlive.get().set(false);
    runtime.converge(8);

    assertTrue(dials.get() >= 2, "a dead warm connection must free its slot and be redialed");
    assertEquals(Set.of(PEER), runtime.snapshot().established());
    runtime.close();
  }

  @Test
  @Timeout(10)
  void ownerCallbackCanCloseRuntimeWithoutWaitingForItsOwnJob() {
    PeerSelectionRuntime[] holder = new PeerSelectionRuntime[1];
    PeerSelectionRuntime.Transport transport =
        peer -> {
          holder[0].close();
          return Optional.empty();
        };
    holder[0] =
        PeerSelectionRuntime.createDeterministic(
            new PeerSelectionRuntime.Settings(
                new PeerSelectionRuntime.Targets(0, 1, 1, 0),
                Set.of(),
                Set.of(PEER),
                Duration.ofMillis(1)),
            transport,
            new PeerDeliveryObserver(),
            Runnable::run);

    holder[0].converge(4);
    holder[0].close();

    assertFalse(holder[0].snapshot().running());
    assertTrue(holder[0].snapshot().known().isEmpty());
    assertTrue(holder[0].snapshot().established().isEmpty());
    assertTrue(holder[0].snapshot().active().isEmpty());
  }

  @Test
  @Timeout(10)
  void ownerLivenessCallbackCanCloseSynchronousConvergenceWithoutWaitingOnItself() {
    PeerSelectionRuntime[] holder = new PeerSelectionRuntime[1];
    holder[0] =
        PeerSelectionRuntime.createDeterministic(
            new PeerSelectionRuntime.Settings(
                new PeerSelectionRuntime.Targets(0, 1, 1, 0),
                Set.of(),
                Set.of(PEER),
                Duration.ofMillis(1)),
            peer ->
                Optional.of(
                    new PeerSelectionRuntime.Connection() {
                      @Override
                      public PeerDeliveryObserver.Peer peer() {
                        return peer;
                      }

                      @Override
                      public void activate() {}

                      @Override
                      public void deactivate() {}

                      @Override
                      public List<PeerDeliveryObserver.Peer> discover(int limit) {
                        return List.of();
                      }

                      @Override
                      public boolean isAlive() {
                        holder[0].close();
                        return false;
                      }

                      @Override
                      public boolean supportsPeerSharing() {
                        return false;
                      }

                      @Override
                      public void close() {}
                    }),
            new PeerDeliveryObserver(),
            Runnable::run);

    holder[0].converge(8);
    holder[0].close();

    assertTrue(holder[0].snapshot().established().isEmpty());
    assertTrue(holder[0].snapshot().active().isEmpty());
  }

  @Test
  @Timeout(10)
  void targetUpdateCannotDeadlockAgainstSynchronousJobDispatch() throws Exception {
    CountDownLatch executorEntered = new CountDownLatch(1);
    CountDownLatch releaseExecutor = new CountDownLatch(1);
    Executor barrierExecutor =
        command -> {
          executorEntered.countDown();
          try {
            releaseExecutor.await();
          } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
          }
          command.run();
        };
    PeerSelectionRuntime runtime =
        PeerSelectionRuntime.createDeterministic(
            new PeerSelectionRuntime.Settings(
                new PeerSelectionRuntime.Targets(0, 1, 1, 0),
                Set.of(),
                Set.of(PEER),
                Duration.ofMillis(1)),
            peer -> Optional.empty(),
            new PeerDeliveryObserver(),
            barrierExecutor);
    Thread convergence = Thread.ofVirtual().start(() -> runtime.converge(1));
    assertTrue(executorEntered.await(5, TimeUnit.SECONDS));
    CountDownLatch setterStarted = new CountDownLatch(1);
    Thread setter =
        Thread.ofVirtual()
            .start(
                () -> {
                  setterStarted.countDown();
                  runtime.setTargets(new PeerSelectionRuntime.Targets(0, 1, 1, 0));
                });
    assertTrue(setterStarted.await(5, TimeUnit.SECONDS));
    Thread.sleep(50);

    releaseExecutor.countDown();
    convergence.join(1_000);
    setter.join(1_000);

    boolean completed = !convergence.isAlive() && !setter.isAlive();
    if (completed) {
      runtime.close();
    }
    assertTrue(completed, "setTargets and dispatch must use one non-inverting lock order");
  }

  @Test
  @Timeout(3)
  void ownerConnectionCloseCanReenterRuntimeCloseWithoutSelfWait() {
    AtomicReference<PeerSelectionRuntime> holder = new AtomicReference<>();
    AtomicBoolean callbackReturned = new AtomicBoolean();
    PeerSelectionRuntime runtime =
        PeerSelectionRuntime.createDeterministic(
            new PeerSelectionRuntime.Settings(
                new PeerSelectionRuntime.Targets(0, 1, 1, 0),
                Set.of(),
                Set.of(PEER),
                Duration.ofMillis(1)),
            peer ->
                Optional.of(
                    new PeerSelectionRuntime.Connection() {
                      @Override
                      public PeerDeliveryObserver.Peer peer() {
                        return peer;
                      }

                      @Override
                      public void activate() {}

                      @Override
                      public void deactivate() {}

                      @Override
                      public List<PeerDeliveryObserver.Peer> discover(int limit) {
                        return List.of();
                      }

                      @Override
                      public boolean isAlive() {
                        return true;
                      }

                      @Override
                      public boolean supportsPeerSharing() {
                        return false;
                      }

                      @Override
                      public void close() {
                        holder.get().close();
                        callbackReturned.set(true);
                      }
                    }),
            new PeerDeliveryObserver(),
            Runnable::run);
    holder.set(runtime);
    runtime.converge(8);

    assertDoesNotThrow(runtime::close);

    assertTrue(callbackReturned.get());
    assertTrue(runtime.snapshot().known().isEmpty());
    assertTrue(runtime.snapshot().established().isEmpty());
    assertTrue(runtime.snapshot().active().isEmpty());
  }

  @Test
  void terminalCloseAggregatesOwnerConnectionFailuresAndClearsLiveSets() {
    PeerSelectionRuntime runtime =
        PeerSelectionRuntime.createDeterministic(
            new PeerSelectionRuntime.Settings(
                new PeerSelectionRuntime.Targets(0, 1, 1, 1),
                Set.of(),
                Set.of(PEER),
                Duration.ofMillis(1)),
            peer ->
                Optional.of(
                    new PeerSelectionRuntime.Connection() {
                      @Override
                      public PeerDeliveryObserver.Peer peer() {
                        return peer;
                      }

                      @Override
                      public void activate() {}

                      @Override
                      public void deactivate() {}

                      @Override
                      public List<PeerDeliveryObserver.Peer> discover(int limit) {
                        return List.of();
                      }

                      @Override
                      public boolean isAlive() {
                        return true;
                      }

                      @Override
                      public boolean supportsPeerSharing() {
                        return false;
                      }

                      @Override
                      public void close() {
                        throw new IllegalStateException("owner close failed");
                      }
                    }),
            new PeerDeliveryObserver(),
            Runnable::run);
    runtime.converge(8);

    IllegalStateException failure = assertThrows(IllegalStateException.class, runtime::close);

    assertEquals("owner close failed", failure.getMessage());
    assertTrue(runtime.snapshot().known().isEmpty());
    assertTrue(runtime.snapshot().established().isEmpty());
    assertTrue(runtime.snapshot().active().isEmpty());
  }

  @Test
  void targetAndSnapshotInvariantsAreFailClosedAndImmutable() {
    assertThrows(
        IllegalArgumentException.class, () -> new PeerSelectionRuntime.Targets(0, 1, 0, 1));
    PeerSelectionRuntime.Snapshot snapshot =
        new PeerSelectionRuntime.Snapshot(Set.of(PEER), Set.of(PEER), Set.of(), false);
    assertFalse(snapshot.running());
    assertThrows(UnsupportedOperationException.class, () -> snapshot.known().clear());

    LinkedHashSet<PeerDeliveryObserver.Peer> configured = new LinkedHashSet<>(Set.of(PEER));
    LinkedHashSet<PeerDeliveryObserver.Peer> local = new LinkedHashSet<>(Set.of(peer(2)));
    PeerSelectionRuntime.Roots roots = new PeerSelectionRuntime.Roots(configured, local);
    configured.clear();
    local.clear();
    assertEquals(Set.of(PEER), roots.configured());
    assertEquals(Set.of(peer(2)), roots.local());
    assertThrows(UnsupportedOperationException.class, () -> roots.configured().clear());
    assertThrows(
        NullPointerException.class, () -> new PeerSelectionRuntime.Roots(null, Set.of()));
    assertThrows(
        NullPointerException.class, () -> new PeerSelectionRuntime.Roots(Set.of(), null));

    Set<PeerDeliveryObserver.Peer> tooMany = new LinkedHashSet<>();
    for (int i = 0; i <= 10_000; i++) {
      tooMany.add(
          new PeerDeliveryObserver.Peer(
              new byte[] {10, 0, (byte) (i >>> 8), (byte) i}, i + 1));
    }
    assertThrows(
        IllegalArgumentException.class,
        () -> new PeerSelectionRuntime.Roots(tooMany, Set.of()));
  }

  @Test
  void publicSurfaceDoesNotExposeNetworkImplementationObjects() {
    Set<String> forbidden =
        Set.of("Mux", "MuxChannel", "Bearer", "Socket", "Thread", "PeerSelectionLoop");
    for (var method : PeerSelectionRuntime.class.getMethods()) {
      String signature = method.toGenericString();
      assertTrue(
          forbidden.stream().noneMatch(signature::contains),
          () -> "implementation object leaked by " + signature);
    }
  }

  @Test
  void aRunningControlLoopRejectsConcurrentSynchronousConvergence() {
    PeerSelectionRuntime.Settings settings =
        new PeerSelectionRuntime.Settings(
            new PeerSelectionRuntime.Targets(0, 0, 0, 0), Set.of(), Set.of(), Duration.ofMillis(1));
    try (PeerSelectionRuntime runtime =
        PeerSelectionRuntime.open(
            settings, ignored -> Optional.empty(), new PeerDeliveryObserver())) {
      runtime.start();
      assertThrows(IllegalStateException.class, () -> runtime.converge(1));
    }
  }

  @Test
  @Timeout(10)
  void closeWaitsForAndClosesAConnectionThatFinishesDialingLate() throws Exception {
    CountDownLatch dialing = new CountDownLatch(1);
    CountDownLatch releaseDial = new CountDownLatch(1);
    AtomicBoolean connectionClosed = new AtomicBoolean();
    PeerSelectionRuntime.Transport transport =
        peer -> {
          dialing.countDown();
          boolean interrupted = false;
          while (releaseDial.getCount() != 0) {
            try {
              releaseDial.await();
            } catch (InterruptedException cancellation) {
              interrupted = true;
            }
          }
          if (interrupted) {
            Thread.currentThread().interrupt();
          }
          return Optional.of(connection(peer, connectionClosed));
        };
    PeerSelectionRuntime.Settings settings =
        new PeerSelectionRuntime.Settings(
            new PeerSelectionRuntime.Targets(0, 1, 1, 1),
            Set.of(),
            Set.of(PEER),
            Duration.ofMillis(1));
    PeerSelectionRuntime runtime =
        PeerSelectionRuntime.open(settings, transport, new PeerDeliveryObserver());
    runtime.start();
    assertTrue(dialing.await(5, TimeUnit.SECONDS));

    Thread closer = Thread.ofVirtual().start(runtime::close);
    try {
      Thread.sleep(50);
      assertTrue(closer.isAlive(), "close must retain and cancel/await an in-flight dial");
    } finally {
      releaseDial.countDown();
    }
    closer.join(5_000);

    assertFalse(closer.isAlive());
    assertTrue(connectionClosed.get(), "a dial that completes after closing starts must be closed");
    assertFalse(runtime.snapshot().running());
    assertThrows(IllegalStateException.class, runtime::start);
  }

  private static PeerSelectionRuntime.Connection connection(
      PeerDeliveryObserver.Peer peer, AtomicBoolean closed) {
    return connection(peer, closed, new AtomicBoolean(true));
  }

  private static PeerSelectionRuntime.Connection connection(
      PeerDeliveryObserver.Peer peer, AtomicBoolean closed, AtomicBoolean alive) {
    return new PeerSelectionRuntime.Connection() {
      @Override
      public PeerDeliveryObserver.Peer peer() {
        return peer;
      }

      @Override
      public void activate() {}

      @Override
      public void deactivate() {}

      @Override
      public List<PeerDeliveryObserver.Peer> discover(int limit) {
        return List.of();
      }

      @Override
      public boolean isAlive() {
        return !closed.get() && alive.get();
      }

      @Override
      public boolean supportsPeerSharing() {
        return false;
      }

      @Override
      public void close() {
        closed.set(true);
      }
    };
  }
}
