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
import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.protocols.handshake.HandshakeClient;
import com.zw3rk.bean.network.protocols.handshake.HandshakeResult;
import com.zw3rk.bean.network.protocols.leios.LeiosBlockNotify;
import com.zw3rk.bean.network.protocols.leios.LeiosBlockNotifyClient;
import com.zw3rk.bean.network.protocols.leios.LeiosFetch;
import com.zw3rk.bean.network.protocols.leios.LeiosFetchClient;
import com.zw3rk.bean.network.protocols.leios.LeiosVotesClient;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/** Dedicated passive follower for off-chain Leios EB/vote diffusion. */
public final class LeiosEbFollower implements LeiosFollower {

  public static final int DEFAULT_CREDIT = 64;
  public static final int DEFAULT_FETCH_BATCH_SIZE = 64;
  public static final int DEFAULT_CONNECT_TIMEOUT_MILLIS = 10_000;
  private static final long VOTE_GRACEFUL_STOP_MILLIS = 1_000L;
  private static final int DEFAULT_SEEN_OFFERS = 8_192;

  @FunctionalInterface
  public interface ConnectionFactory {
    Mux connect() throws Exception;
  }

  @FunctionalInterface
  public interface Sleeper {
    void sleep(long millis) throws InterruptedException;
  }

  @FunctionalInterface
  interface NotificationStream {
    void run(Consumer<LeiosBlockNotify> sink) throws Exception;
  }

  interface EbFetcher {
    List<LeiosFetch.Block> blocks(List<byte[]> ebHashes);

    default void done() {}
  }

  @FunctionalInterface
  interface VoteStream {
    void run(Consumer<com.zw3rk.bean.network.protocols.leios.LeiosVote> sink)
        throws Exception;
  }

  private record Offer(long slot, byte[] ebHash) {
    Offer {
      ebHash = LeiosBytes.copyHash32(ebHash, "ebHash");
      if (slot < 0) {
        throw new IllegalArgumentException("slot must be non-negative: " + slot);
      }
    }

    byte[] copyHash() {
      return ebHash.clone();
    }
  }

  private final LeiosIndex index;
  private final ConnectionFactory connectionFactory;
  private final long networkMagic;
  private final long retentionSlots;
  private final int credit;
  private final int fetchBatchSize;
  private final int maxSeenOffers;
  private final LeiosBackoffPolicy backoffPolicy;
  private final Sleeper sleeper;
  private final Consumer<String> logger;
  private final AtomicBoolean running = new AtomicBoolean();
  private final AtomicBoolean closed = new AtomicBoolean();
  private final ArrayDeque<HashKey> seenOfferOrder = new ArrayDeque<>();
  private final Set<HashKey> seenOffers = new HashSet<>();
  private volatile Mux activeMux;
  private volatile Thread thread;
  private volatile long highWaterSlot;

  public LeiosEbFollower(
      LeiosIndex index, String host, int port, long networkMagic, long retentionSlots) {
    this(
        index,
        () ->
            Mux.connectTcp(
                host,
                port,
                DEFAULT_CONNECT_TIMEOUT_MILLIS,
                Mux.DEFAULT_READ_TIMEOUT_MILLIS,
                Mux.N2N_PROTOCOLS),
        networkMagic,
        retentionSlots,
        DEFAULT_CREDIT,
        DEFAULT_FETCH_BATCH_SIZE,
        DEFAULT_SEEN_OFFERS,
        new LeiosBackoffPolicy(),
        Thread::sleep,
        message -> System.out.println("[bean-index] " + message));
  }

  public LeiosEbFollower(
      LeiosIndex index,
      ConnectionFactory connectionFactory,
      long networkMagic,
      long retentionSlots,
      int credit,
      int fetchBatchSize,
      LeiosBackoffPolicy backoffPolicy,
      Sleeper sleeper) {
    this(
        index,
        connectionFactory,
        networkMagic,
        retentionSlots,
        credit,
        fetchBatchSize,
        backoffPolicy,
        sleeper,
        ignored -> {});
  }

  LeiosEbFollower(
      LeiosIndex index,
      ConnectionFactory connectionFactory,
      long networkMagic,
      long retentionSlots,
      int credit,
      int fetchBatchSize,
      LeiosBackoffPolicy backoffPolicy,
      Sleeper sleeper,
      Consumer<String> logger) {
    this(
        index,
        connectionFactory,
        networkMagic,
        retentionSlots,
        credit,
        fetchBatchSize,
        Math.max(DEFAULT_SEEN_OFFERS, fetchBatchSize * 16),
        backoffPolicy,
        sleeper,
        logger);
  }

  private LeiosEbFollower(
      LeiosIndex index,
      ConnectionFactory connectionFactory,
      long networkMagic,
      long retentionSlots,
      int credit,
      int fetchBatchSize,
      int maxSeenOffers,
      LeiosBackoffPolicy backoffPolicy,
      Sleeper sleeper,
      Consumer<String> logger) {
    this.index = Objects.requireNonNull(index, "index");
    this.connectionFactory = Objects.requireNonNull(connectionFactory, "connectionFactory");
    this.networkMagic = networkMagic;
    if (retentionSlots < 0) {
      throw new IllegalArgumentException("retentionSlots must be non-negative: " + retentionSlots);
    }
    if (fetchBatchSize < 1) {
      throw new IllegalArgumentException("fetchBatchSize must be >= 1");
    }
    if (credit < 1 || credit > 10_000) {
      throw new IllegalArgumentException("credit must be in [1,10000]: " + credit);
    }
    this.retentionSlots = retentionSlots;
    this.credit = credit;
    this.fetchBatchSize = fetchBatchSize;
    this.maxSeenOffers = maxSeenOffers;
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
    try (Mux mux = connectionFactory.connect()) {
      activeMux = mux;
      HandshakeResult handshake =
          HandshakeClient.negotiate(mux.channel(MiniProtocolId.HANDSHAKE), networkMagic);
      if (!(handshake instanceof HandshakeResult.Accepted)) {
        throw new IllegalStateException("Leios N2N handshake refused: " + handshake);
      }
      updateStatus("connected", Optional.empty());
      LeiosFetchClient fetch = new LeiosFetchClient(mux.channel(MiniProtocolId.LEIOS_FETCH));
      runProtocolSession(
          new LeiosBlockNotifyClient(mux.channel(MiniProtocolId.LEIOS_BLOCK_NOTIFY), credit)::run,
          new EbFetcher() {
            @Override
            public List<LeiosFetch.Block> blocks(List<byte[]> ebHashes) {
              return fetch.fetchBlocks(ebHashes);
            }

            @Override
            public void done() {
              fetch.done();
            }
          },
          new LeiosVotesClient(mux.channel(MiniProtocolId.LEIOS_VOTES), credit)::run,
          mux::close);
    } finally {
      activeMux = null;
    }
  }

  void runProtocolSession(
      NotificationStream notifications, EbFetcher fetcher, VoteStream votes, Runnable stopStreams)
      throws Exception {
    Objects.requireNonNull(notifications, "notifications");
    Objects.requireNonNull(fetcher, "fetcher");
    Objects.requireNonNull(votes, "votes");
    Objects.requireNonNull(stopStreams, "stopStreams");

    AtomicReference<Throwable> voteFailure = new AtomicReference<>();
    AtomicBoolean stoppingSession = new AtomicBoolean();
    Thread voteThread =
        Thread.ofVirtual()
            .name("bean-index-leios-votes")
            .start(
                () -> {
                  try {
                    votes.run(this::indexVote);
                  } catch (Throwable t) {
                    if (!closed.get() && !stoppingSession.get()) {
                      if (voteFailure.compareAndSet(null, t)) {
                        try {
                          stopStreams.run();
                        } catch (RuntimeException ignored) {
                          // The original vote-stream failure is what should drive reconnect.
                        }
                      }
                    }
                  }
                });
    List<Offer> pending = new ArrayList<>(fetchBatchSize);
    try {
      notifications.run(
          msg -> {
            switch (msg) {
              case LeiosBlockNotify.BlockOffer offer ->
                  queueOffer(new Offer(offer.slot(), offer.ebHash()), pending, fetcher);
              case LeiosBlockNotify.BlockTxsOffer offer ->
                  // BlockTxsOffer carries no slot in the CIP wire; use 0 (forward-graft #164).
                  queueOffer(new Offer(0L, offer.ebHash()), pending, fetcher);
              case LeiosBlockNotify.RequestNext ignored ->
                  throw new IllegalStateException("follower received RequestNext from notify");
              case LeiosBlockNotify.Done ignored -> {
                // The client consumes Done internally; keep the switch exhaustive for fake streams.
              }
            }
          });
      flushOffers(pending, fetcher);
    } finally {
      try {
        fetcher.done();
      } catch (RuntimeException e) {
        recordError("fetch done failed: " + e.getMessage());
      }
      joinWithin(voteThread, VOTE_GRACEFUL_STOP_MILLIS);
      stoppingSession.set(true);
      stopStreams.run();
      joinQuietly(voteThread);
    }
    Throwable failure = voteFailure.get();
    if (failure != null) {
      throw new IllegalStateException("Leios vote stream failed", failure);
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
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      } catch (Exception e) {
        long delay = backoffPolicy.nextDelayMillis();
        updateStatus("backing_off", Optional.ofNullable(e.getMessage()));
        logOperational("reconnect delayMillis=" + delay, Optional.ofNullable(e.getMessage()));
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

  private void queueOffer(Offer offer, Collection<Offer> pending, EbFetcher fetcher) {
    advanceHighWater(offer.slot());
    if (!rememberOffer(offer.ebHash())) {
      return;
    }
    pending.add(offer);
    if (pending.size() >= fetchBatchSize) {
      flushOffers(pending, fetcher);
    }
  }

  private void flushOffers(Collection<Offer> pending, EbFetcher fetcher) {
    if (pending.isEmpty()) {
      return;
    }
    Map<HashKey, Offer> offersByHash = new HashMap<>();
    List<byte[]> hashes = new ArrayList<>(pending.size());
    for (Offer offer : pending) {
      byte[] hash = offer.copyHash();
      hashes.add(hash);
      offersByHash.put(HashKey.copyOf(hash, "ebHash"), offer);
    }
    pending.clear();
    Set<HashKey> unresolved = new HashSet<>(offersByHash.keySet());
    List<LeiosFetch.Block> blocks;
    try {
      blocks = fetcher.blocks(hashes);
    } catch (RuntimeException e) {
      for (HashKey key : unresolved) {
        forgetOffer(key);
      }
      throw e;
    }
    for (LeiosFetch.Block block : blocks) {
      HashKey actualKey = HashKey.copyOf(block.eb().id(), "actualEbHash");
      boolean requested = offersByHash.containsKey(actualKey);
      if (indexFetchedBlock(offersByHash, block) || requested) {
        unresolved.remove(actualKey);
      }
    }
    for (HashKey key : unresolved) {
      forgetOffer(key);
      recordError("fetch did not return EB " + LeiosBytes.hex(key.copyBytes()));
    }
  }

  private boolean indexFetchedBlock(Map<HashKey, Offer> offersByHash, LeiosFetch.Block block) {
    byte[] actualHash = block.eb().id();
    Offer offer = offersByHash.get(HashKey.copyOf(actualHash, "actualEbHash"));
    if (offer == null) {
      recordError("fetched unrequested EB " + LeiosBytes.hex(actualHash));
      return false;
    }
    try {
      index.putEb(LeiosWireAdapter.toEb(offer.slot(), offer.copyHash(), block.eb()));
      index.putEbTxs(LeiosWireAdapter.toEbTxRefs(offer.copyHash(), block.eb()));
      int totalTxs = block.eb().referenceCount();
      int fetchedTxs = block.txs().size();
      boolean warning = fetchedTxs > totalTxs;
      if (fetchedTxs > totalTxs) {
        recordError("fetched more tx bodies than EB references for " + LeiosBytes.hex(actualHash));
      }
      index.putDecodeRate(
          LeiosWireAdapter.toDecodeRate(
              offer.copyHash(), Math.min(fetchedTxs, totalTxs), totalTxs));
      advanceHighWater(offer.slot());
      if (!warning) {
        updateStatus("connected", Optional.empty());
      }
      logOperational(
          "indexed-eb ebHash="
              + LeiosBytes.hex(actualHash)
              + " decodedTxs="
              + Math.min(fetchedTxs, totalTxs)
              + " totalTxs="
              + totalTxs,
          index.followerStatus().lastError());
      return true;
    } catch (RuntimeException e) {
      recordError("failed to index EB " + LeiosBytes.hex(actualHash) + ": " + e.getMessage());
      forgetOffer(HashKey.copyOf(actualHash, "actualEbHash"));
      return false;
    }
  }

  private void indexVote(com.zw3rk.bean.network.protocols.leios.LeiosVote vote) {
    LeiosVote indexed = LeiosWireAdapter.toVote(vote);
    index.putVotes(List.of(indexed));
    advanceHighWater(indexed.slot());
    logOperational(
        "indexed-vote ebHash="
            + LeiosBytes.hex(indexed.ebHash())
            + " voter="
            + LeiosBytes.hex(indexed.voter()),
        index.followerStatus().lastError());
  }

  private synchronized boolean rememberOffer(byte[] ebHash) {
    HashKey key = HashKey.copyOf(ebHash, "ebHash");
    if (!seenOffers.add(key)) {
      return false;
    }
    seenOfferOrder.addLast(key);
    while (seenOfferOrder.size() > maxSeenOffers) {
      seenOffers.remove(seenOfferOrder.removeFirst());
    }
    return true;
  }

  private synchronized void forgetOffer(HashKey key) {
    seenOffers.remove(key);
    seenOfferOrder.remove(key);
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
        new LeiosFollowerStatus(
            true, state, highWaterSlot, System.currentTimeMillis(), error));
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

  private static void joinQuietly(Thread thread) {
    try {
      thread.join(10_000);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  private static boolean joinWithin(Thread thread, long millis) {
    try {
      thread.join(millis);
      return !thread.isAlive();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return false;
    }
  }

  @Override
  public void close() {
    if (!closed.compareAndSet(false, true)) {
      return;
    }
    running.set(false);
    Mux mux = activeMux;
    if (mux != null) {
      mux.close();
    }
    Thread t = thread;
    if (t != null) {
      t.interrupt();
      joinQuietly(t);
    }
    index.updateFollowerStatus(
        new LeiosFollowerStatus(
            true, "stopped", highWaterSlot, System.currentTimeMillis(), Optional.empty()));
    logOperational("stopped", Optional.empty());
  }
}
