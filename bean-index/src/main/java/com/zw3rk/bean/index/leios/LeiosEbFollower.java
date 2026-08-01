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
package com.zw3rk.bean.index.leios;

import com.zw3rk.bean.index.ingest.LeiosBackoffPolicy;
import com.zw3rk.bean.network.protocols.api.LeiosObservationSession;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/** Dedicated passive follower for owner-neutral off-chain Leios observations. */
public final class LeiosEbFollower implements LeiosFollower {

  public static final int DEFAULT_CREDIT = 64;
  public static final int DEFAULT_CONNECT_TIMEOUT_MILLIS = 10_000;
  private static final int DEFAULT_SEEN_OBJECTS = 8_192;
  private static final Duration POLL_INTERVAL = Duration.ofSeconds(1);
  private static final Duration READ_TIMEOUT = Duration.ofSeconds(30);

  @FunctionalInterface
  interface SessionFactory {
    ObservationStream connect();
  }

  interface ObservationStream extends AutoCloseable {
    Optional<LeiosObservationSession.Observation> poll(Duration timeout)
        throws InterruptedException, LeiosObservationSession.ObservationException;

    @Override
    void close();
  }

  @FunctionalInterface
  public interface Sleeper {
    void sleep(long millis) throws InterruptedException;
  }

  private final LeiosIndex index;
  private final SessionFactory sessionFactory;
  private final long retentionSlots;
  private final int maxSeenObjects;
  private final LeiosBackoffPolicy backoffPolicy;
  private final Sleeper sleeper;
  private final Consumer<String> logger;
  private final AtomicBoolean running = new AtomicBoolean();
  private final AtomicBoolean closed = new AtomicBoolean();
  private final ArrayDeque<HashKey> seenObjectOrder = new ArrayDeque<>();
  private final Set<HashKey> seenObjects = new HashSet<>();
  private volatile ObservationStream activeStream;
  private volatile Thread thread;
  private volatile long highWaterSlot;

  public LeiosEbFollower(
      LeiosIndex index, String host, int port, long networkMagic, long retentionSlots) {
    this(
        index,
        () ->
            stream(
                LeiosObservationSession.connect(
                    new LeiosObservationSession.Settings(
                        host,
                        port,
                        networkMagic,
                        DEFAULT_CREDIT,
                        LeiosObservationSession.MAX_QUEUE_CAPACITY,
                        Duration.ofMillis(DEFAULT_CONNECT_TIMEOUT_MILLIS),
                        READ_TIMEOUT))),
        retentionSlots,
        DEFAULT_SEEN_OBJECTS,
        new LeiosBackoffPolicy(),
        Thread::sleep,
        message -> System.out.println("[bean-index] " + message));
  }

  LeiosEbFollower(
      LeiosIndex index,
      SessionFactory sessionFactory,
      long retentionSlots,
      int maxSeenObjects,
      LeiosBackoffPolicy backoffPolicy,
      Sleeper sleeper,
      Consumer<String> logger) {
    this.index = Objects.requireNonNull(index, "index");
    this.sessionFactory = Objects.requireNonNull(sessionFactory, "sessionFactory");
    if (retentionSlots < 0) {
      throw new IllegalArgumentException("retentionSlots must be non-negative: " + retentionSlots);
    }
    if (maxSeenObjects < 1) {
      throw new IllegalArgumentException("maxSeenObjects must be positive");
    }
    this.retentionSlots = retentionSlots;
    this.maxSeenObjects = maxSeenObjects;
    this.backoffPolicy = Objects.requireNonNull(backoffPolicy, "backoffPolicy");
    this.sleeper = Objects.requireNonNull(sleeper, "sleeper");
    this.logger = Objects.requireNonNull(logger, "logger");
    this.highWaterSlot = Math.max(0, index.stats().highWaterSlot());
  }

  public void start() {
    if (closed.get()) {
      throw new IllegalStateException("LeiosEbFollower is closed");
    }
    if (!running.compareAndSet(false, true)) {
      return;
    }
    thread = Thread.ofVirtual().name("bean-index-leios-follow").start(this::runLoop);
  }

  public void runOnce() throws Exception {
    updateStatus("connecting", Optional.empty());
    try (ObservationStream stream = sessionFactory.connect()) {
      activeStream = stream;
      updateStatus("connected", Optional.empty());
      while (!closed.get() && !Thread.currentThread().isInterrupted()) {
        Optional<LeiosObservationSession.Observation> observation = stream.poll(POLL_INTERVAL);
        observation.ifPresent(this::acceptObservation);
      }
    } finally {
      activeStream = null;
    }
  }

  void acceptObservation(LeiosObservationSession.Observation observation) {
    Objects.requireNonNull(observation, "observation");
    switch (observation.kind()) {
      case OFFER -> observation.slot().ifPresent(this::advanceHighWater);
      case ENDORSER_BLOCK -> indexEndorserBlock(observation);
      case TRANSACTION -> {
        // The neutral session validates and accounts for fetched bodies before emitting the EB.
      }
      case VOTE -> indexVote(observation);
    }
  }

  private void runLoop() {
    while (running.get() && !Thread.currentThread().isInterrupted()) {
      try {
        runOnce();
        backoffPolicy.onSuccess();
        if (running.get()) {
          sleeper.sleep(backoffPolicy.initialDelayMillis());
        }
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
      } catch (Exception failure) {
        long delay = backoffPolicy.nextDelayMillis();
        updateStatus("backing_off", Optional.ofNullable(failure.getMessage()));
        logOperational("reconnect delayMillis=" + delay, Optional.ofNullable(failure.getMessage()));
        if (running.get()) {
          try {
            sleeper.sleep(delay);
          } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
          }
        }
      }
    }
  }

  private void indexEndorserBlock(LeiosObservationSession.Observation observation) {
    byte[] ebHash = observation.objectId();
    HashKey key = HashKey.copyOf(ebHash, "ebHash");
    if (!rememberObject(key)) {
      return;
    }
    try {
      LeiosEb eb = LeiosWireAdapter.toEb(observation);
      LeiosEbTxRefs refs = LeiosWireAdapter.toEbTxRefs(observation);
      int fetchedTxs = observation.fetchedTransactionCount().orElseThrow();
      int decodedTxs = Math.min(fetchedTxs, refs.size());
      boolean warning = fetchedTxs > refs.size();
      index.putEb(eb);
      index.putEbTxs(refs);
      index.putDecodeRate(LeiosWireAdapter.toDecodeRate(ebHash, decodedTxs, refs.size()));
      advanceHighWater(eb.slot());
      if (warning) {
        recordError("fetched more tx bodies than EB references for " + LeiosBytes.hex(ebHash));
      } else {
        updateStatus("connected", Optional.empty());
      }
      logOperational(
          "indexed-eb ebHash="
              + LeiosBytes.hex(ebHash)
              + " decodedTxs="
              + decodedTxs
              + " totalTxs="
              + refs.size(),
          index.followerStatus().lastError());
    } catch (RuntimeException failure) {
      forgetObject(key);
      recordError("failed to index EB " + LeiosBytes.hex(ebHash) + ": " + failure.getMessage());
    }
  }

  private void indexVote(LeiosObservationSession.Observation observation) {
    LeiosVote vote = LeiosWireAdapter.toVote(observation);
    index.putVotes(List.of(vote));
    advanceHighWater(vote.slot());
    logOperational(
        "indexed-vote ebHash="
            + LeiosBytes.hex(vote.ebHash())
            + " voter="
            + LeiosBytes.hex(vote.voter()),
        index.followerStatus().lastError());
  }

  private synchronized boolean rememberObject(HashKey key) {
    if (!seenObjects.add(key)) {
      return false;
    }
    seenObjectOrder.addLast(key);
    while (seenObjectOrder.size() > maxSeenObjects) {
      seenObjects.remove(seenObjectOrder.removeFirst());
    }
    return true;
  }

  private synchronized void forgetObject(HashKey key) {
    seenObjects.remove(key);
    seenObjectOrder.remove(key);
  }

  private synchronized void advanceHighWater(long slot) {
    if (slot > highWaterSlot) {
      highWaterSlot = slot;
      if (retentionSlots > 0 && highWaterSlot > retentionSlots) {
        long pruneBeforeSlot = highWaterSlot - retentionSlots;
        index.pruneBeforeSlot(pruneBeforeSlot);
        logOperational("retention-pruned beforeSlot=" + pruneBeforeSlot, Optional.empty());
      }
      updateStatus("connected", Optional.empty());
    }
  }

  private void recordError(String message) {
    Optional<String> error = Optional.of(message == null ? "unknown error" : message);
    updateStatus("connected", error);
    logOperational("error", error);
  }

  private void updateStatus(String state, Optional<String> error) {
    index.updateFollowerStatus(
        new LeiosFollowerStatus(true, state, highWaterSlot, System.currentTimeMillis(), error));
  }

  private void logOperational(String event, Optional<String> error) {
    LeiosStats stats = index.stats();
    long loggedHighWater = Math.max(stats.highWaterSlot(), highWaterSlot);
    logger.accept(
        "Leios follower "
            + event
            + " highWaterSlot="
            + loggedHighWater
            + " ebCount="
            + stats.ebCount()
            + " voteCount="
            + stats.voteCount()
            + " decodeRateCount="
            + stats.decodeRateCount()
            + " rbCertCount="
            + stats.rbCertCount()
            + " lastError="
            + error.orElse("-"));
  }

  private static ObservationStream stream(LeiosObservationSession session) {
    return new ObservationStream() {
      @Override
      public Optional<LeiosObservationSession.Observation> poll(Duration timeout)
          throws InterruptedException, LeiosObservationSession.ObservationException {
        return session.poll(timeout);
      }

      @Override
      public void close() {
        session.close();
      }
    };
  }

  private static void joinQuietly(Thread thread) {
    try {
      thread.join(10_000);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
    }
  }

  @Override
  public void close() {
    if (!closed.compareAndSet(false, true)) {
      return;
    }
    running.set(false);
    ObservationStream stream = activeStream;
    if (stream != null) {
      stream.close();
    }
    Thread active = thread;
    if (active != null) {
      active.interrupt();
      joinQuietly(active);
    }
    index.updateFollowerStatus(
        new LeiosFollowerStatus(
            true, "stopped", highWaterSlot, System.currentTimeMillis(), Optional.empty()));
    logOperational("stopped", Optional.empty());
  }
}
