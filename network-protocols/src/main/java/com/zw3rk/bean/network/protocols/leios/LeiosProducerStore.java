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
package com.zw3rk.bean.network.protocols.leios;

import com.zw3rk.bean.crypto.Blake2b;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

/**
 * The CIP-faithful <b>producer-side store-and-forward</b> for bean as a Leios block producer /
 * relay (CIP-0164 §3, §7; ADR-0020, T2.3). A forging node {@link #publishEb publishes} each
 * Endorser Block (with its referenced transaction bodies) and its committee {@link #publishVote
 * votes} here; the three Leios responders serve straight off it:
 *
 * <ul>
 *   <li>{@link LeiosBlockNotifyServer.Source} — announces each held EB ({@code BlockOffer slot,
 *       eb_hash, eb_size}) to downstream peers;
 *   <li>{@link LeiosFetchServer.Responder} — serves an EB body (the real {@link EndorserBlock}) and
 *       its transactions by hash / index;
 *   <li>{@link LeiosVotesServer.Source} — diffuses committee votes.
 * </ul>
 *
 * <p>This is the CIP-faithful counterpart to the demo-wire {@code LeiosRelayStore}: it keys EBs by
 * the real {@link EndorserBlock#id()} (Blake2b-256 of the CIP CBOR), so a downstream fetch hashes
 * the body back to the announced hash byte-exactly (CBOR-in-CBOR tag-24 discipline). Transactions
 * are kept in EB-reference order so a {@code BlockTxsRequest} by index selects the right ones.
 *
 * <p><b>Thread-safe, blocking source.</b> Forge threads {@link #publishEb publish} / {@link
 * #publishVote} while server threads consume; the offer/vote queues are drained once per item (a
 * single downstream consumer per store in the producer model — a multi-peer relay uses the
 * per-subscriber {@code LeiosRelayStore} instead). A single {@link ReentrantLock} (with two {@link
 * Condition}s) guards both queues and the {@code complete} flag, so {@link
 * LeiosBlockNotifyServer.Source#awaitNext()} / {@link LeiosVotesServer.Source#awaitNext()} block
 * the server thread until an item is available or the store is marked complete — and {@link
 * #markComplete()} wakes every waiter so the notify/votes streams end cleanly with {@code Done}
 * once drained. The non-blocking {@link #poll}/{@link #pollVotes}/{@link #finished} remain for
 * callers that snapshot the queues directly (tests and the node's producer notifier). This is the
 * only mutable surface; it is fully confined behind the lock.
 */
public final class LeiosProducerStore
    implements LeiosFetchServer.Responder, LeiosBlockNotifyServer.Source {

  /** EB hash → its body + referenced transactions, served by LeiosFetch. */
  private final Map<EbKey, LeiosFetch.Block> ebs = new ConcurrentHashMap<>();

  /**
   * PERF-BYTES-4-6: a binary EB-hash key (equality identical to the old hex-{@code String} keys;
   * hex is never materialised).
   */
  private record EbKey(byte[] bytes, int hash) {
    static EbKey of(byte[] ebHash) {
      byte[] copy = ebHash.clone();
      return new EbKey(copy, Arrays.hashCode(copy));
    }

    /**
     * A lookup-only key over {@code ebHash} without cloning it. For read-only map lookups only;
     * paths that retain keys keep using {@link #of}.
     */
    static EbKey wrap(byte[] ebHash) {
      return new EbKey(ebHash, Arrays.hashCode(ebHash));
    }

    @Override
    public boolean equals(Object o) {
      return o instanceof EbKey k && Arrays.equals(bytes, k.bytes);
    }

    @Override
    public int hashCode() {
      return hash;
    }
  }

  /**
   * CON2-3 retention bound: at most this many forged EBs (with their cloned transaction bodies) are
   * held, evicting oldest-published first. 8,192 matches the demo-wire {@code
   * LeiosRelayStore.MAX_RETAINED_EBS} convention — far above the announce→certify + closure-fetch
   * working set, so a still-needed EB is never dropped on an honest net, while a long-running
   * producer's heap stays flat. An evicted EB degrades exactly like never having been offered it.
   */
  static final int MAX_RETAINED_EBS = 8_192;

  /**
   * EB hashes in publication order — the FIFO eviction order for {@link #ebs}. Guarded by {@link
   * #lock}, mutated atomically with {@link #ebs} and {@link #offerQueue} in {@link #publishEb}.
   */
  private final Deque<EbKey> ebOrder = new ArrayDeque<>();

  /** Guards {@link #offerQueue}, {@link #voteQueue} and {@link #complete}. */
  private final ReentrantLock lock = new ReentrantLock();

  /** Signalled when an offer is published or the store is completed. */
  private final Condition offerReady = lock.newCondition();

  /** Signalled when a vote is published or the store is completed. */
  private final Condition voteReady = lock.newCondition();

  /** Pending EB-availability offers to diffuse over LeiosBlockNotify, in publication order. */
  private final Deque<LeiosBlockNotify> offerQueue = new ArrayDeque<>();

  /** Pending committee votes to diffuse over LeiosVotes, in publication order. */
  private final Deque<LeiosVote> voteQueue = new ArrayDeque<>();

  /** Set once no more EBs/votes will be published — ends the notify/votes streams with Done. */
  private boolean complete = false;

  /**
   * Publish a forged EB (its body + the referenced transaction bodies, in reference order) for the
   * announcing slot {@code slot}. It is then announced over LeiosBlockNotify and servable over
   * LeiosFetch, keyed by {@link EndorserBlock#id()}.
   */
  public void publishEb(long slot, EndorserBlock eb, List<byte[]> txsInRefOrder) {
    publishEb(slot, eb, txsInRefOrder, PhaseMarks.NONE);
  }

  /** As {@link #publishEb(long, EndorserBlock, List)}, reporting its sub-steps to {@code marks}. */
  public void publishEb(
      long slot, EndorserBlock eb, List<byte[]> txsInRefOrder, PhaseMarks marks) {
    // PERF-ALLOC-4-2: encode once; LeiosFetch.Block clones every tx itself, so hand it the
    // caller's list directly instead of pre-cloning every entry here.
    byte[] encoded = eb.encode();
    byte[] ebHash = Blake2b.hash256(encoded);
    EbKey key = EbKey.of(ebHash);
    LeiosFetch.Block block = new LeiosFetch.Block(eb, txsInRefOrder);
    LeiosBlockNotify offer = new LeiosBlockNotify.BlockOffer(slot, ebHash, encoded.length);
    marks.mark("storeEncode");
    lock.lock();
    try {
      marks.mark("storeLockWait");
      if (!ebs.containsKey(key)) {
        ebOrder.addLast(key);
      }
      ebs.put(key, block);
      while (ebOrder.size() > MAX_RETAINED_EBS) {
        ebs.remove(ebOrder.removeFirst());
      }
      offerQueue.addLast(offer);
      while (offerQueue.size() > MAX_RETAINED_EBS) {
        offerQueue.removeFirst();
      }
      offerReady.signalAll(); // wake a server blocked in awaitNext()
      marks.mark("storeInsert");
    } finally {
      lock.unlock();
    }
    marks.mark("storeUnlock");
  }

  /**
   * Publish a committee vote for diffusion over LeiosVotes. The queue is bounded like {@link
   * #offerQueue}: a stalled LeiosVotes server must not pin an unbounded tail of superseded votes.
   */
  public void publishVote(LeiosVote vote) {
    lock.lock();
    try {
      voteQueue.addLast(vote);
      while (voteQueue.size() > MAX_RETAINED_EBS) {
        voteQueue.removeFirst();
      }
      voteReady.signalAll(); // wake a server blocked in votesSource().awaitNext()
    } finally {
      lock.unlock();
    }
  }

  /** Signal that no more EBs/votes will be published, so the notify/votes streams may end. */
  public void markComplete() {
    lock.lock();
    try {
      complete = true;
      // Wake every waiter so a drained, completed stream ends with Done.
      offerReady.signalAll();
      voteReady.signalAll();
    } finally {
      lock.unlock();
    }
  }

  /** Whether {@link #markComplete()} has been called. */
  public boolean finished() {
    lock.lock();
    try {
      return complete;
    } finally {
      lock.unlock();
    }
  }

  // ---- LeiosBlockNotifyServer.Source ----------------------------------------

  @Override
  public Optional<LeiosBlockNotify> awaitNext() throws InterruptedException {
    lock.lock();
    try {
      while (offerQueue.isEmpty()) {
        if (complete) {
          return Optional.empty(); // finished and drained
        }
        offerReady.await();
      }
      return Optional.of(offerQueue.removeFirst());
    } finally {
      lock.unlock();
    }
  }

  /**
   * Up to {@code max} pending offers (drained, non-blocking) — for callers that snapshot directly.
   */
  public List<LeiosBlockNotify> poll(int max) {
    return drain(offerQueue, max);
  }

  // ---- votes diffusion ------------------------------------------------------

  /** Up to {@code max} pending votes (drained, non-blocking). */
  public List<LeiosVote> pollVotes(int max) {
    return drain(voteQueue, max);
  }

  /** Block until the next vote is available (removed) or the store is completed (empty). */
  private Optional<LeiosVote> awaitNextVote() throws InterruptedException {
    lock.lock();
    try {
      while (voteQueue.isEmpty()) {
        if (complete) {
          return Optional.empty(); // finished and drained
        }
        voteReady.await();
      }
      return Optional.of(voteQueue.removeFirst());
    } finally {
      lock.unlock();
    }
  }

  /**
   * A {@link LeiosVotesServer.Source} view over this store's vote queue — a separate adapter
   * (rather than implementing the interface on the store) because the notify and votes sources
   * share an {@code awaitNext()} signature but differ in element type.
   */
  public LeiosVotesServer.Source votesSource() {
    return LeiosProducerStore.this::awaitNextVote;
  }

  // ---- LeiosFetchServer.Responder -------------------------------------------

  @Override
  public Optional<LeiosFetch.Block> block(byte[] ebHash) {
    return Optional.ofNullable(ebs.get(EbKey.wrap(ebHash)));
  }

  @Override
  public List<byte[]> txs(byte[] ebHash, List<Integer> indices) {
    LeiosFetch.Block held = ebs.get(EbKey.wrap(ebHash));
    if (held == null) {
      return List.of();
    }
    List<byte[]> all = held.txs();
    List<byte[]> out = new ArrayList<>(indices.size());
    for (int idx : indices) {
      if (idx >= 0 && idx < all.size()) {
        out.add(all.get(idx));
      }
    }
    return out;
  }

  /** Atomically remove and return up to {@code max} leading items of {@code queue}. */
  private <T> List<T> drain(Deque<T> queue, int max) {
    lock.lock();
    try {
      int n = Math.min(max, queue.size());
      if (n <= 0) {
        return List.of();
      }
      List<T> out = new ArrayList<>(n);
      for (int i = 0; i < n; i++) {
        out.add(queue.removeFirst());
      }
      return out;
    } finally {
      lock.unlock();
    }
  }
}
