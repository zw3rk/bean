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

import com.zw3rk.bean.network.protocols.peerselection.ConnectionManager;
import com.zw3rk.bean.network.protocols.peerselection.PeerConnection;
import com.zw3rk.bean.network.protocols.peerselection.PeerSelectionLoop;
import com.zw3rk.bean.network.protocols.peerselection.PeerSelectionTargets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Session-owned peer-selection runtime with only facade-owned transport capabilities and snapshots.
 *
 * <p>The control loop, mutable metrics, executor, tasks, and connection registry stay private.
 * Consumer transport values may perform connect/activate/deactivate/discover/close, but cannot
 * expose or receive a socket, mux, channel, bearer, thread, lock, or borrowed byte buffer.
 */
public final class PeerSelectionRuntime implements AutoCloseable {
  private final PeerSelectionLoop loop;
  private final Duration idle;
  private final ExecutorService ownedExecutor;
  private final Map<PeerDeliveryObserver.Peer, Connection> liveConnections =
      new ConcurrentHashMap<>();
  private final AtomicBoolean started = new AtomicBoolean();
  private final AtomicBoolean closed = new AtomicBoolean();
  private volatile Thread runner;

  private PeerSelectionRuntime(
      Settings settings,
      Transport transport,
      PeerDeliveryObserver observer,
      Executor executor,
      ExecutorService ownedExecutor) {
    Objects.requireNonNull(settings, "settings");
    Objects.requireNonNull(transport, "transport");
    Objects.requireNonNull(observer, "observer");
    Objects.requireNonNull(executor, "executor");
    this.idle = settings.idle();
    this.ownedExecutor = ownedExecutor;
    ConnectionManager manager =
        internalPeer ->
            transport
                .connect(PeerDeliveryObserver.fromInternal(internalPeer))
                .flatMap(
                    connection -> {
                      PeerDeliveryObserver.Peer expected =
                          PeerDeliveryObserver.fromInternal(internalPeer);
                      if (!expected.equals(connection.peer())) {
                        safeClose(connection);
                        return Optional.empty();
                      }
                      liveConnections.put(expected, connection);
                      return Optional.of(adapt(connection));
                    });
    loop =
        new PeerSelectionLoop(
            manager,
            settings.targets().toInternal(),
            executor,
            settings.rootPeers().stream()
                .map(PeerDeliveryObserver::toInternal)
                .collect(java.util.stream.Collectors.toUnmodifiableSet()),
            settings.localRoots().stream()
                .map(PeerDeliveryObserver::toInternal)
                .collect(java.util.stream.Collectors.toUnmodifiableSet()),
            observer.internalMetrics());
  }

  /** Create a runtime whose jobs use owned virtual threads. Call {@link #start()} to run it. */
  public static PeerSelectionRuntime open(
      Settings settings, Transport transport, PeerDeliveryObserver observer) {
    ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
    return new PeerSelectionRuntime(settings, transport, observer, executor, executor);
  }

  /** Package-private deterministic factory for offline unit tests. */
  static PeerSelectionRuntime createDeterministic(
      Settings settings, Transport transport, PeerDeliveryObserver observer, Executor executor) {
    return new PeerSelectionRuntime(settings, transport, observer, executor, null);
  }

  /** Start the owner-managed control task once. */
  public void start() {
    if (closed.get()) {
      throw new IllegalStateException("peer-selection runtime is closed");
    }
    if (started.compareAndSet(false, true)) {
      runner = Thread.ofVirtual().name("peer-selection-api").start(() -> loop.run(idle.toMillis()));
    }
  }

  /** Run at most {@code maxTicks} synchronously; useful for bounded bootstrap and offline tests. */
  public int converge(int maxTicks) {
    if (maxTicks < 0) {
      throw new IllegalArgumentException("maxTicks must be non-negative");
    }
    if (closed.get()) {
      throw new IllegalStateException("peer-selection runtime is closed");
    }
    return loop.runUntilSettled(maxTicks);
  }

  /** Atomically publish a new target for the control loop's next tick. */
  public void setTargets(Targets targets) {
    if (closed.get()) {
      throw new IllegalStateException("peer-selection runtime is closed");
    }
    loop.setTargets(Objects.requireNonNull(targets, "targets").toInternal());
  }

  /** Immutable, facade-owned peer-set snapshot. */
  public Snapshot snapshot() {
    return new Snapshot(
        loop.knownPeers().stream()
            .map(PeerDeliveryObserver::fromInternal)
            .collect(java.util.stream.Collectors.toUnmodifiableSet()),
        loop.establishedPeers().stream()
            .map(PeerDeliveryObserver::fromInternal)
            .collect(java.util.stream.Collectors.toUnmodifiableSet()),
        loop.activePeers().stream()
            .map(PeerDeliveryObserver::fromInternal)
            .collect(java.util.stream.Collectors.toUnmodifiableSet()),
        started.get() && !closed.get());
  }

  /** Idempotently stop the control task and close every owner-provided connection capability. */
  @Override
  public void close() {
    if (!closed.compareAndSet(false, true)) {
      return;
    }
    loop.stop();
    Thread currentRunner = runner;
    if (currentRunner != null) {
      currentRunner.interrupt();
    }
    for (Connection connection : liveConnections.values()) {
      safeClose(connection);
    }
    liveConnections.clear();
    if (ownedExecutor != null) {
      ownedExecutor.shutdownNow();
    }
  }

  /** Runtime configuration. Root/local-root sets are defensively snapshotted. */
  public record Settings(
      Targets targets,
      Set<PeerDeliveryObserver.Peer> rootPeers,
      Set<PeerDeliveryObserver.Peer> localRoots,
      Duration idle) {
    public Settings {
      Objects.requireNonNull(targets, "targets");
      rootPeers = Set.copyOf(Objects.requireNonNull(rootPeers, "rootPeers"));
      localRoots = Set.copyOf(Objects.requireNonNull(localRoots, "localRoots"));
      Objects.requireNonNull(idle, "idle");
      if (idle.isNegative() || idle.isZero()) {
        throw new IllegalArgumentException("idle must be positive");
      }
    }
  }

  /** Standard-tier governor targets. Big-ledger targets remain zero at this boundary. */
  public record Targets(int root, int known, int established, int active) {
    public Targets {
      if (root < 0
          || active < 0
          || active > established
          || established > known
          || root > known
          || active > 100
          || established > 1_000
          || known > 10_000) {
        throw new IllegalArgumentException(
            "targets require 0 <= active <= established <= known, root <= known, within caps");
      }
    }

    private PeerSelectionTargets toInternal() {
      return new PeerSelectionTargets(root, known, established, active, 0, 0, 0);
    }
  }

  /** Immutable peer-selection state. */
  public record Snapshot(
      Set<PeerDeliveryObserver.Peer> known,
      Set<PeerDeliveryObserver.Peer> established,
      Set<PeerDeliveryObserver.Peer> active,
      boolean running) {
    public Snapshot {
      known = Set.copyOf(Objects.requireNonNull(known, "known"));
      established = Set.copyOf(Objects.requireNonNull(established, "established"));
      active = Set.copyOf(Objects.requireNonNull(active, "active"));
      if (!known.containsAll(established) || !established.containsAll(active)) {
        throw new IllegalArgumentException("active must be a subset of established within known");
      }
    }
  }

  /** Owner-supplied connection capability; no networking implementation value is passed in. */
  @FunctionalInterface
  public interface Transport {
    Optional<Connection> connect(PeerDeliveryObserver.Peer peer);
  }

  /** A lifecycle capability identified only by a facade-owned peer value. */
  public interface Connection extends AutoCloseable {
    PeerDeliveryObserver.Peer peer();

    void activate();

    void deactivate();

    List<PeerDeliveryObserver.Peer> discover(int limit);

    boolean isAlive();

    boolean supportsPeerSharing();

    @Override
    void close();
  }

  private PeerConnection adapt(Connection external) {
    return new PeerConnection() {
      @Override
      public com.zw3rk.bean.network.protocols.peersharing.PeerAddress peer() {
        return PeerDeliveryObserver.toInternal(external.peer());
      }

      @Override
      public void activate() {
        external.activate();
      }

      @Override
      public void deactivate() {
        external.deactivate();
      }

      @Override
      public List<com.zw3rk.bean.network.protocols.peersharing.PeerAddress> sharePeers(
          int amount) {
        List<PeerDeliveryObserver.Peer> discovered = external.discover(amount);
        if (discovered == null) {
          return List.of();
        }
        return discovered.stream().limit(amount).map(PeerDeliveryObserver::toInternal).toList();
      }

      @Override
      public void close() {
        liveConnections.remove(external.peer(), external);
        external.close();
      }

      @Override
      public boolean isAlive() {
        return external.isAlive();
      }

      @Override
      public boolean isPeerSharingCapable() {
        return external.supportsPeerSharing();
      }
    };
  }

  private static void safeClose(Connection connection) {
    try {
      connection.close();
    } catch (RuntimeException ignored) {
      // Closing the rest of the owned capabilities remains mandatory.
    }
  }
}
