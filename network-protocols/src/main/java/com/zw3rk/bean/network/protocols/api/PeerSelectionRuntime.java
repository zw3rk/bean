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

import com.zw3rk.bean.network.mux.NodeFatal;
import com.zw3rk.bean.network.mux.PeerThreadFailures;
import com.zw3rk.bean.network.protocols.peerselection.ConnectionManager;
import com.zw3rk.bean.network.protocols.peerselection.PeerConnection;
import com.zw3rk.bean.network.protocols.peerselection.PeerSelectionLoop;
import com.zw3rk.bean.network.protocols.peerselection.PeerSelectionTargets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.LockSupport;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Session-owned peer-selection runtime with only facade-owned transport capabilities and snapshots.
 *
 * <p>Every access to the mutable governor is serialized by {@code loopLock}; callers never observe
 * its live sets. Instead, the runtime publishes a complete immutable snapshot after each serialized
 * step. Lifecycle changes and connection registration share a second lock, so close cannot miss a
 * runner, revive a stopped loop, or leave a dial that completes late registered.
 */
public final class PeerSelectionRuntime implements AutoCloseable {
  private static final Duration SHUTDOWN_TIMEOUT = Duration.ofSeconds(5);

  private enum Lifecycle {
    NEW,
    RUNNING,
    CLOSING,
    CLOSED
  }

  private final PeerSelectionLoop loop;
  private final Duration idle;
  private final ExecutorService ownedExecutor;
  private final ReentrantLock lifecycleLock = new ReentrantLock();
  private final Condition lifecycleChanged = lifecycleLock.newCondition();
  private final ReentrantLock loopLock = new ReentrantLock();
  private final Map<PeerDeliveryObserver.Peer, ManagedConnection> liveConnections =
      new LinkedHashMap<>();
  private final Set<Thread> ownedJobThreads = ConcurrentHashMap.newKeySet();
  private final List<RuntimeException> ownerCloseFailures = new java.util.ArrayList<>();

  private volatile Lifecycle lifecycle = Lifecycle.NEW;
  private boolean converging;
  private int inFlightDials;
  private int inFlightJobs;
  private volatile Thread runner;
  private volatile Thread convergingThread;
  private volatile Thread closeCoordinator;
  private RuntimeException terminalCloseFailure;
  private volatile Snapshot published = new Snapshot(Set.of(), Set.of(), Set.of(), false);
  private volatile Roots publishedRoots = new Roots(Set.of(), Set.of());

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
    idle = settings.idle();
    this.ownedExecutor = ownedExecutor;
    ConnectionManager manager = peer -> connect(transport, PeerDeliveryObserver.fromInternal(peer));
    Executor retainedExecutor = command -> executeOwned(executor, command);
    loop =
        new PeerSelectionLoop(
            manager,
            settings.targets().toInternal(),
            retainedExecutor,
            settings.roots().configured().stream()
                .map(PeerDeliveryObserver::toInternal)
                .collect(java.util.stream.Collectors.toUnmodifiableSet()),
            settings.roots().local().stream()
                .map(PeerDeliveryObserver::toInternal)
                .collect(java.util.stream.Collectors.toUnmodifiableSet()),
            observer.internalMetrics());
    loopLock.lock();
    try {
      publish(false);
    } finally {
      loopLock.unlock();
    }
  }

  /** Create a runtime whose jobs use owned virtual threads. Call {@link #start()} to run it. */
  public static PeerSelectionRuntime open(
      Settings settings, Transport transport, PeerDeliveryObserver observer) {
    // WS78: each job acts on one peer (connect, activate, deactivate, close): per-connection. Its
    // body contains a RuntimeException itself; an Error is counted and logged by the handler.
    ExecutorService executor =
        Executors.newThreadPerTaskExecutor(
            Thread.ofVirtual()
                .name("peer-selection-job")
                .uncaughtExceptionHandler(
                    PeerThreadFailures.endsConnection(
                        "peer-selection-job", "peer-selection", () -> {}))
                .factory());
    return new PeerSelectionRuntime(settings, transport, observer, executor, executor);
  }

  /** Package-private deterministic factory for offline unit tests. */
  static PeerSelectionRuntime createDeterministic(
      Settings settings, Transport transport, PeerDeliveryObserver observer, Executor executor) {
    return new PeerSelectionRuntime(settings, transport, observer, executor, null);
  }

  /** Start the owner-managed, serialized control task exactly once. */
  public void start() {
    lifecycleLock.lock();
    try {
      requireOpen();
      if (lifecycle == Lifecycle.RUNNING) {
        return;
      }
      if (converging) {
        throw new IllegalStateException("synchronous convergence is in progress");
      }
      // WS78: node-wide (the owner's single control task): an unhandled failure halts.
      Thread task =
          Thread.ofVirtual()
              .name("peer-selection-api")
              .uncaughtExceptionHandler(NodeFatal.HANDLER)
              .unstarted(this::runLoop);
      runner = task;
      lifecycle = Lifecycle.RUNNING;
      published =
          new Snapshot(published.known(), published.established(), published.active(), true);
      task.start();
    } finally {
      lifecycleLock.unlock();
    }
  }

  /** Run at most {@code maxTicks} synchronously while the asynchronous runner is not active. */
  public int converge(int maxTicks) {
    if (maxTicks < 0) {
      throw new IllegalArgumentException("maxTicks must be non-negative");
    }
    lifecycleLock.lock();
    try {
      requireOpen();
      if (lifecycle == Lifecycle.RUNNING || converging) {
        throw new IllegalStateException("peer-selection loop is already being driven");
      }
      converging = true;
      convergingThread = Thread.currentThread();
    } finally {
      lifecycleLock.unlock();
    }
    try {
      loopLock.lock();
      try {
        int ticks = loop.runUntilSettled(maxTicks);
        publish(false);
        return ticks;
      } finally {
        loopLock.unlock();
      }
    } finally {
      lifecycleLock.lock();
      try {
        convergingThread = null;
        converging = false;
        lifecycleChanged.signalAll();
      } finally {
        lifecycleLock.unlock();
      }
    }
  }

  /** Atomically publish a new target for the control loop's next serialized tick. */
  public void setTargets(Targets targets) {
    Objects.requireNonNull(targets, "targets");
    Thread task;
    loopLock.lock();
    try {
      lifecycleLock.lock();
      try {
        requireOpen();
        loop.setTargets(targets.toInternal());
        publish(lifecycle == Lifecycle.RUNNING);
        task = runner;
      } finally {
        lifecycleLock.unlock();
      }
    } finally {
      loopLock.unlock();
    }
    if (task != null) {
      LockSupport.unpark(task);
    }
  }

  /**
   * Queue a complete configured/local-root replacement for the next serialized actor tick.
   *
   * <p>Each call is linearized when it is enqueued; the governor applies queued replacements FIFO.
   * Retired roots are reclassified as ordinary known peers, never synchronously disconnected by
   * this method.
   */
  public void replaceRoots(Roots roots) {
    Objects.requireNonNull(roots, "roots");
    Set<com.zw3rk.bean.network.protocols.peersharing.PeerAddress> configured =
        roots.configured().stream()
            .map(PeerDeliveryObserver::toInternal)
            .collect(java.util.stream.Collectors.toUnmodifiableSet());
    Set<com.zw3rk.bean.network.protocols.peersharing.PeerAddress> local =
        roots.local().stream()
            .map(PeerDeliveryObserver::toInternal)
            .collect(java.util.stream.Collectors.toUnmodifiableSet());
    Thread task;
    loopLock.lock();
    try {
      lifecycleLock.lock();
      try {
        requireOpen();
        loop.replaceRoots(configured, local);
        task = runner;
      } finally {
        lifecycleLock.unlock();
      }
    } finally {
      loopLock.unlock();
    }
    if (task != null) {
      LockSupport.unpark(task);
    }
  }

  /** Return the last atomically published, immutable peer-set snapshot. */
  public Snapshot snapshot() {
    return published;
  }

  /** Return the last configured/local roots applied and published by the control actor. */
  public Roots roots() {
    return publishedRoots;
  }

  /**
   * Idempotently stop and join the runner, cancel/await every owned job, close every registered or
   * late-arriving connection exactly once, and publish a terminal snapshot.
   */
  @Override
  public void close() {
    Thread task;
    List<ManagedConnection> connections;
    boolean coordinate;
    lifecycleLock.lock();
    try {
      if (lifecycle == Lifecycle.CLOSED) {
        rethrowTerminalCloseFailure();
        return;
      }
      if (lifecycle == Lifecycle.CLOSING) {
        if (ownsCurrentTask()) {
          return;
        }
        awaitClosed();
        rethrowTerminalCloseFailure();
        return;
      }
      lifecycle = Lifecycle.CLOSING;
      task = runner;
      runner = null;
      connections = List.copyOf(liveConnections.values());
      liveConnections.clear();
      coordinate = ownsCurrentTask();
      lifecycleChanged.signalAll();
    } finally {
      lifecycleLock.unlock();
    }

    if (coordinate) {
      Thread coordinator =
          Thread.ofVirtual()
              .name("peer-selection-close")
              .uncaughtExceptionHandler(NodeFatal.HANDLER)
              .unstarted(() -> finishClose(task, connections));
      closeCoordinator = coordinator;
      coordinator.start();
      return;
    }
    closeCoordinator = Thread.currentThread();
    finishClose(task, connections);
    lifecycleLock.lock();
    try {
      rethrowTerminalCloseFailure();
    } finally {
      lifecycleLock.unlock();
    }
  }

  private void finishClose(Thread task, List<ManagedConnection> connections) {
    if (task != null) {
      task.interrupt();
      LockSupport.unpark(task);
    }
    List<Runnable> cancelledJobs = List.of();
    if (ownedExecutor != null) {
      cancelledJobs = ownedExecutor.shutdownNow();
    }
    for (Runnable cancelled : cancelledJobs) {
      if (cancelled instanceof OwnedJob ownedJob) {
        ownedJob.cancelBeforeStart();
      }
    }
    RuntimeException failure = null;
    for (ManagedConnection connection : connections) {
      try {
        connection.close();
      } catch (RuntimeException closeFailure) {
        failure = accumulate(failure, closeFailure);
      }
    }
    try {
      join(task, SHUTDOWN_TIMEOUT, "peer-selection runner");
    } catch (RuntimeException closeFailure) {
      failure = accumulate(failure, closeFailure);
    }
    try {
      awaitExecutor();
    } catch (RuntimeException closeFailure) {
      failure = accumulate(failure, closeFailure);
    }

    List<ManagedConnection> residue;
    lifecycleLock.lock();
    try {
      try {
        awaitConvergence();
      } catch (RuntimeException closeFailure) {
        failure = accumulate(failure, closeFailure);
      }
      try {
        awaitDials();
      } catch (RuntimeException closeFailure) {
        failure = accumulate(failure, closeFailure);
      }
      try {
        awaitJobs();
      } catch (RuntimeException closeFailure) {
        failure = accumulate(failure, closeFailure);
      }
      // A dial completing during close rejects itself before registration. This drain is defensive
      // against a connection that was registered immediately before CLOSING acquired the lock.
      residue = List.copyOf(liveConnections.values());
      liveConnections.clear();
    } finally {
      lifecycleLock.unlock();
    }
    for (ManagedConnection connection : residue) {
      try {
        connection.close();
      } catch (RuntimeException closeFailure) {
        failure = accumulate(failure, closeFailure);
      }
    }

    lifecycleLock.lock();
    try {
      for (RuntimeException closeFailure : ownerCloseFailures) {
        failure = accumulate(failure, closeFailure);
      }
      ownerCloseFailures.clear();
      terminalCloseFailure = failure;
      lifecycle = Lifecycle.CLOSED;
      published = new Snapshot(Set.of(), Set.of(), Set.of(), false);
      lifecycleChanged.signalAll();
    } finally {
      lifecycleLock.unlock();
    }
  }

  private void runLoop() {
    try {
      while (isRunning() && !Thread.currentThread().isInterrupted()) {
        loopLock.lock();
        try {
          loop.tick();
          publish(lifecycle == Lifecycle.RUNNING && runner == Thread.currentThread());
        } finally {
          loopLock.unlock();
        }
        LockSupport.parkNanos(idle.toNanos());
      }
    } finally {
      boolean closeFromRunner;
      lifecycleLock.lock();
      try {
        closeFromRunner = runner == Thread.currentThread() && lifecycle == Lifecycle.RUNNING;
      } finally {
        lifecycleLock.unlock();
      }
      if (closeFromRunner) {
        // An unexpected runner exit is terminal. The runner itself performs the same complete
        // close path (join skips the current thread), so no caller can observe a permanently
        // CLOSING runtime or revive a stale task.
        close();
      }
    }
  }

  private Optional<PeerConnection> connect(
      Transport transport, PeerDeliveryObserver.Peer requestedPeer) {
    lifecycleLock.lock();
    try {
      if (lifecycle == Lifecycle.CLOSING || lifecycle == Lifecycle.CLOSED) {
        return Optional.empty();
      }
      inFlightDials++;
    } finally {
      lifecycleLock.unlock();
    }

    Optional<Connection> result;
    try {
      result = Objects.requireNonNull(transport.connect(requestedPeer), "transport result");
    } catch (RuntimeException failure) {
      result = Optional.empty();
    }

    Connection candidate = result.orElse(null);
    boolean matchesRequestedPeer = false;
    if (candidate != null) {
      try {
        matchesRequestedPeer = requestedPeer.equals(candidate.peer());
      } catch (RuntimeException ignored) {
        // A malformed owner capability is rejected and closed below.
      }
    }

    ManagedConnection accepted = null;
    Connection rejected = null;
    ManagedConnection previous = null;
    lifecycleLock.lock();
    try {
      if (candidate != null) {
        if (!matchesRequestedPeer
            || lifecycle == Lifecycle.CLOSING
            || lifecycle == Lifecycle.CLOSED) {
          rejected = candidate;
        } else {
          accepted = new ManagedConnection(requestedPeer, candidate);
          previous = liveConnections.put(requestedPeer, accepted);
        }
      }
    } finally {
      lifecycleLock.unlock();
    }
    try {
      if (previous != null) {
        previous.close();
      }
      if (rejected != null) {
        closeAndRecord(rejected);
      }
    } finally {
      lifecycleLock.lock();
      try {
        inFlightDials--;
        lifecycleChanged.signalAll();
      } finally {
        lifecycleLock.unlock();
      }
    }
    return Optional.ofNullable(accepted);
  }

  private final class ManagedConnection implements PeerConnection {
    private final PeerDeliveryObserver.Peer key;
    private final Connection external;
    private final AtomicBoolean closed = new AtomicBoolean();
    private final CountDownLatch terminated = new CountDownLatch(1);

    private ManagedConnection(PeerDeliveryObserver.Peer key, Connection external) {
      this.key = key;
      this.external = external;
    }

    @Override
    public com.zw3rk.bean.network.protocols.peersharing.PeerAddress peer() {
      return PeerDeliveryObserver.toInternal(key);
    }

    @Override
    public void activate() {
      if (!closed.get()) {
        external.activate();
      }
    }

    @Override
    public void deactivate() {
      if (!closed.get()) {
        external.deactivate();
      }
    }

    @Override
    public List<com.zw3rk.bean.network.protocols.peersharing.PeerAddress> sharePeers(
        int amount) {
      if (closed.get()) {
        return List.of();
      }
      List<PeerDeliveryObserver.Peer> discovered = external.discover(amount);
      if (discovered == null) {
        return List.of();
      }
      return discovered.stream().limit(amount).map(PeerDeliveryObserver::toInternal).toList();
    }

    @Override
    public void close() {
      if (!closed.compareAndSet(false, true)) {
        awaitClose();
        return;
      }
      try {
        lifecycleLock.lock();
        try {
          liveConnections.remove(key, this);
        } finally {
          lifecycleLock.unlock();
        }
        closeAndRecord(external);
      } finally {
        terminated.countDown();
      }
    }

    @Override
    public boolean isAlive() {
      return !closed.get() && external.isAlive();
    }

    @Override
    public boolean isPeerSharingCapable() {
      return !closed.get() && external.supportsPeerSharing();
    }

    private void awaitClose() {
      try {
        if (!terminated.await(SHUTDOWN_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS)) {
          throw new IllegalStateException("peer-selection connection close did not complete");
        }
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
        throw new IllegalStateException(
            "interrupted while awaiting peer-selection connection", interrupted);
      }
    }
  }

  private void publish(boolean running) {
    published =
        new Snapshot(
            loop.knownPeers().stream()
                .map(PeerDeliveryObserver::fromInternal)
                .collect(java.util.stream.Collectors.toUnmodifiableSet()),
            loop.establishedPeers().stream()
                .map(PeerDeliveryObserver::fromInternal)
                .collect(java.util.stream.Collectors.toUnmodifiableSet()),
            loop.activePeers().stream()
                .map(PeerDeliveryObserver::fromInternal)
                .collect(java.util.stream.Collectors.toUnmodifiableSet()),
            running);
    publishedRoots =
        new Roots(
            loop.configuredRoots().stream()
                .map(PeerDeliveryObserver::fromInternal)
                .collect(java.util.stream.Collectors.toUnmodifiableSet()),
            loop.localRoots().stream()
                .map(PeerDeliveryObserver::fromInternal)
                .collect(java.util.stream.Collectors.toUnmodifiableSet()));
  }

  private boolean isRunning() {
    lifecycleLock.lock();
    try {
      return lifecycle == Lifecycle.RUNNING && runner == Thread.currentThread();
    } finally {
      lifecycleLock.unlock();
    }
  }

  private void requireOpen() {
    if (lifecycle == Lifecycle.CLOSING || lifecycle == Lifecycle.CLOSED) {
      throw new IllegalStateException("peer-selection runtime is closed");
    }
  }

  private void awaitDials() {
    long remaining = SHUTDOWN_TIMEOUT.toNanos();
    while (inFlightDials > 0 && remaining > 0) {
      try {
        remaining = lifecycleChanged.awaitNanos(remaining);
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
        throw new IllegalStateException("interrupted while awaiting peer dials", interrupted);
      }
    }
    if (inFlightDials != 0) {
      throw new IllegalStateException("peer-selection dials did not stop within shutdown timeout");
    }
  }

  private void awaitJobs() {
    long remaining = SHUTDOWN_TIMEOUT.toNanos();
    while (inFlightJobs > 0 && remaining > 0) {
      try {
        remaining = lifecycleChanged.awaitNanos(remaining);
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
        throw new IllegalStateException(
            "interrupted while awaiting peer-selection jobs", interrupted);
      }
    }
    if (inFlightJobs != 0) {
      throw new IllegalStateException("peer-selection jobs did not stop within shutdown timeout");
    }
  }

  private void awaitConvergence() {
    long remaining = SHUTDOWN_TIMEOUT.toNanos();
    while (converging && remaining > 0) {
      try {
        remaining = lifecycleChanged.awaitNanos(remaining);
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
        throw new IllegalStateException(
            "interrupted while awaiting peer-selection convergence", interrupted);
      }
    }
    if (converging) {
      throw new IllegalStateException(
          "peer-selection convergence did not stop within shutdown timeout");
    }
  }

  private void awaitClosed() {
    long remaining = SHUTDOWN_TIMEOUT.toNanos();
    while (lifecycle != Lifecycle.CLOSED && remaining > 0) {
      try {
        remaining = lifecycleChanged.awaitNanos(remaining);
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
        throw new IllegalStateException("interrupted while awaiting close", interrupted);
      }
    }
    if (lifecycle != Lifecycle.CLOSED) {
      throw new IllegalStateException("peer-selection close did not complete");
    }
  }

  private void awaitExecutor() {
    if (ownedExecutor == null) {
      return;
    }
    try {
      if (!ownedExecutor.awaitTermination(SHUTDOWN_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS)) {
        throw new IllegalStateException("peer-selection jobs did not stop within shutdown timeout");
      }
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(
          "interrupted while awaiting peer-selection jobs", interrupted);
    }
  }

  private static void join(Thread task, Duration timeout, String description) {
    if (task == null || task == Thread.currentThread()) {
      return;
    }
    try {
      task.join(timeout.toMillis());
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("interrupted while awaiting " + description, interrupted);
    }
    if (task.isAlive()) {
      throw new IllegalStateException(description + " did not stop within shutdown timeout");
    }
  }

  private boolean ownsCurrentTask() {
    Thread current = Thread.currentThread();
    return current == runner
        || current == convergingThread
        || current == closeCoordinator
        || ownedJobThreads.contains(current);
  }

  private void executeOwned(Executor executor, Runnable command) {
    OwnedJob ownedJob = new OwnedJob(command);
    lifecycleLock.lock();
    try {
      inFlightJobs++;
    } finally {
      lifecycleLock.unlock();
    }
    try {
      executor.execute(ownedJob);
    } catch (RuntimeException rejected) {
      ownedJob.cancelBeforeStart();
      throw rejected;
    }
  }

  private final class OwnedJob implements Runnable {
    private final Runnable command;
    private final AtomicBoolean claimed = new AtomicBoolean();

    private OwnedJob(Runnable command) {
      this.command = command;
    }

    @Override
    public void run() {
      if (!claimed.compareAndSet(false, true)) {
        return;
      }
      Thread current = Thread.currentThread();
      ownedJobThreads.add(current);
      try {
        command.run();
      } finally {
        ownedJobThreads.remove(current);
        complete();
      }
    }

    private void cancelBeforeStart() {
      if (claimed.compareAndSet(false, true)) {
        complete();
      }
    }

    private void complete() {
      lifecycleLock.lock();
      try {
        inFlightJobs--;
        lifecycleChanged.signalAll();
      } finally {
        lifecycleLock.unlock();
      }
    }
  }

  private void closeAndRecord(Connection connection) {
    try {
      connection.close();
    } catch (RuntimeException closeFailure) {
      lifecycleLock.lock();
      try {
        ownerCloseFailures.add(closeFailure);
        lifecycleChanged.signalAll();
      } finally {
        lifecycleLock.unlock();
      }
    }
  }

  private void rethrowTerminalCloseFailure() {
    if (terminalCloseFailure != null) {
      throw terminalCloseFailure;
    }
  }

  private static RuntimeException accumulate(
      RuntimeException current, RuntimeException additional) {
    if (current == null) {
      return additional;
    }
    current.addSuppressed(additional);
    return current;
  }

  /** Complete owner-neutral configured/local root value. */
  public record Roots(
      Set<PeerDeliveryObserver.Peer> configured, Set<PeerDeliveryObserver.Peer> local) {
    public Roots {
      configured = Set.copyOf(Objects.requireNonNull(configured, "configured"));
      local = Set.copyOf(Objects.requireNonNull(local, "local"));
      if (configured.size() > 10_000 || local.size() > 10_000) {
        throw new IllegalArgumentException("peer root sets must contain at most 10000 entries");
      }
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
      Roots roots = new Roots(rootPeers, localRoots);
      rootPeers = roots.configured();
      localRoots = roots.local();
      Objects.requireNonNull(idle, "idle");
      if (idle.isNegative() || idle.isZero()) {
        throw new IllegalArgumentException("idle must be positive");
      }
    }

    /** The legacy root components as the dynamic replacement value. */
    public Roots roots() {
      return new Roots(rootPeers, localRoots);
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
}
