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
package com.zw3rk.bean.node.p2p;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.Map;

/**
 * Per-peer quality tracker that computes the <b>real</b> cardano-node hot-peer ranking signal —
 * {@code upstreamyness + fetchynessBlocks}
 * (lode/research/networking/diffusion-reach-and-peer-selection.md §2b; ouroboros-network's {@code
 * policyPickHotPeersToDemote}) — to replace the freshness/RTT/recency <em>proxy</em> the {@link
 * ShadowGovernor#metrics} quality function currently collapses into one score.
 *
 * <ul>
 *   <li><b>upstreamyness</b> — how often a peer is the <em>first</em> to deliver a new block's
 *       header (a fresh source of chain). Per recent block, exactly one peer — the one with the
 *       smallest arrival time — earns the credit; later deliverers earn nothing.
 *   <li><b>fetchyness</b> — how many blocks were actually {@code BlockFetch}'d from the peer (its
 *       real contribution to the chain we adopted).
 * </ul>
 *
 * <p><b>The window is a logical block-clock.</b> Both signals decay with chain progress rather than
 * wall-clock: the tracker keeps the most recent {@code windowBlocks} distinct block numbers
 * (default {@value #DEFAULT_WINDOW_BLOCKS} ≈ a Praos stability window {@code k}). Each new block
 * number slides the window forward; the oldest block's first-delivery credit — and the fetches
 * attributed to it — age out together. A peer that stops being first / stops being fetched-from
 * therefore decays toward zero, exactly like the upstream's sliding-window metric, so {@link
 * #quality} stays meritocratic.
 *
 * <p>Fetches carry no block number of their own, so each {@link #recordFetch} is attributed to the
 * <em>frontier</em> bucket — the most-recently-created block bucket, i.e. "the chain position we
 * are at now". The fetch therefore ages out after ~{@code windowBlocks} further blocks arrive.
 * Fetches recorded before any header (no bucket yet) are held aside and folded into the first
 * bucket created, so they are counted immediately and still age out with the window.
 *
 * <h2>Synchronization contract</h2>
 *
 * Called from many per-peer virtual threads (each mini-protocol runs on its own). Every public
 * method is {@code synchronized} on this instance — a single small monitor guarding all state.
 * Justification: each {@code record*} is a multi-step transaction over coupled state — a block
 * bucket's first-holder, the bounded window of buckets, and the per-peer running aggregates ({@code
 * upstream}/{@code fetch}) which are maintained <em>incrementally</em> (credit moved on
 * reassignment, decremented on eviction). These must update atomically or the aggregates would
 * drift from the buckets; reads must observe a consistent snapshot of those aggregates. A single
 * lock is the simplest provably-correct choice — trying to keep several concurrent maps mutually
 * consistent would need a lock anyway. The critical sections are O(1) hash-map ops, so contention
 * is negligible next to the network I/O these threads spend their time on. No mutable static state
 * is used (rule: per-instance only).
 */
public final class PeerQualityTracker {

  /** Default sliding window: ≈ the Praos stability parameter {@code k} (recent-chain horizon). */
  public static final int DEFAULT_WINDOW_BLOCKS = 2160;

  /** One tracked block: the current first-deliverer and the per-peer fetches attributed to it. */
  private static final class Bucket {
    final long blockNo;
    String holder; // peer with the smallest arrival nanos seen so far for this block
    long holderNanos; // that smallest arrival time
    Map<String, Long> fetches; // peer → blocks fetched, attributed to this bucket (lazily created)

    Bucket(long blockNo, String holder, long holderNanos) {
      this.blockNo = blockNo;
      this.holder = holder;
      this.holderNanos = holderNanos;
    }
  }

  private final int windowBlocks;

  /** Buckets in insertion order: head = oldest (evicted first), tail = frontier (current). */
  private final Deque<Bucket> window = new ArrayDeque<>();

  /** blockNo → bucket, for O(1) reassignment when a block is re-delivered. */
  private final Map<Long, Bucket> byBlock = new HashMap<>();

  /** Running windowed first-delivery credit per peer (mirrors the buckets' holders). */
  private final Map<String, Long> upstream = new HashMap<>();

  /** Running windowed fetch contribution per peer (mirrors the buckets' fetches). */
  private final Map<String, Long> fetch = new HashMap<>();

  /** Fetches recorded before any block bucket existed; folded into the first bucket created. */
  private final Map<String, Long> orphanFetches = new HashMap<>();

  /** A tracker with the default {@value #DEFAULT_WINDOW_BLOCKS}-block window. */
  public PeerQualityTracker() {
    this(DEFAULT_WINDOW_BLOCKS);
  }

  /**
   * @param windowBlocks the number of most-recent distinct block numbers to keep; older blocks (and
   *     the fetches attributed to them) age out. Must be ≥ 1.
   */
  public PeerQualityTracker(int windowBlocks) {
    if (windowBlocks < 1) {
      throw new IllegalArgumentException("windowBlocks must be >= 1, was " + windowBlocks);
    }
    this.windowBlocks = windowBlocks;
  }

  /**
   * Record that {@code peer} delivered a header for {@code blockNo} at {@code arrivalNanos} (a
   * {@link System#nanoTime()} reading). The first deliverer of a block — the one with the smallest
   * {@code arrivalNanos} — owns its upstreamyness credit; an out-of-order call with a
   * <em>smaller</em> arrival time for the same block moves the credit. Re-deliveries with a larger
   * (or equal) time are no-ops for the credit. A genuinely new block number slides the window,
   * ageing out the oldest.
   */
  public synchronized void recordHeaderArrival(String peer, long blockNo, long arrivalNanos) {
    Bucket existing = byBlock.get(blockNo);
    if (existing != null) {
      // Same block re-delivered: move the credit iff this arrival is strictly earlier. Equal times
      // keep the incumbent (first writer wins) so the outcome is deterministic under any
      // interleave.
      if (arrivalNanos < existing.holderNanos) {
        adjust(upstream, existing.holder, -1);
        existing.holder = peer;
        existing.holderNanos = arrivalNanos;
        adjust(upstream, peer, +1);
      }
      return;
    }
    // A new block: create its bucket as the frontier and credit the deliverer.
    Bucket b = new Bucket(blockNo, peer, arrivalNanos);
    // Any pre-history fetches (recorded before the first bucket) attach here so they age out too.
    if (!orphanFetches.isEmpty()) {
      b.fetches = new HashMap<>(orphanFetches);
      orphanFetches.clear();
    }
    window.addLast(b);
    byBlock.put(blockNo, b);
    adjust(upstream, peer, +1);
    // Slide the window: evict the oldest block(s) beyond the cap, ageing out their credit +
    // fetches.
    while (window.size() > windowBlocks) {
      evictOldest();
    }
  }

  /**
   * Record that {@code blocks} blocks were {@code BlockFetch}'d from {@code peer}. Attributed to
   * the current frontier (most-recent block); ages out with the window. {@code blocks ≤ 0} is
   * ignored.
   */
  public synchronized void recordFetch(String peer, int blocks) {
    if (blocks <= 0) {
      return;
    }
    adjust(fetch, peer, blocks);
    Bucket frontier = window.peekLast();
    if (frontier == null) {
      // No block seen yet: hold aside until the first bucket exists, but count it now.
      adjust(orphanFetches, peer, blocks);
      return;
    }
    if (frontier.fetches == null) {
      frontier.fetches = new HashMap<>();
    }
    frontier.fetches.merge(peer, (long) blocks, Long::sum);
  }

  /** Windowed count of blocks {@code peer} was first to deliver (≥ 0; unknown peer → 0). */
  public synchronized double upstreamyness(String peer) {
    return upstream.getOrDefault(peer, 0L).doubleValue();
  }

  /** Windowed count of blocks fetched from {@code peer} (≥ 0; unknown peer → 0). */
  public synchronized double fetchyness(String peer) {
    return fetch.getOrDefault(peer, 0L).doubleValue();
  }

  /**
   * The peer's quality = {@link #upstreamyness} + {@link #fetchyness}; higher is healthier (more
   * worth keeping hot). An unknown peer scores {@code 0.0} (neutral) — the {@link
   * com.zw3rk.bean.network.protocols.peerselection.PeerMetrics} contract.
   */
  public synchronized double quality(String peer) {
    return upstream.getOrDefault(peer, 0L).doubleValue()
        + fetch.getOrDefault(peer, 0L).doubleValue();
  }

  // --- internals (all called under the instance lock) -------------------------

  /**
   * Drop the oldest bucket, decrementing its holder's credit and its peers' fetch contributions.
   */
  private void evictOldest() {
    Bucket old = window.pollFirst();
    if (old == null) {
      return;
    }
    byBlock.remove(old.blockNo);
    adjust(upstream, old.holder, -1);
    if (old.fetches != null) {
      old.fetches.forEach((p, c) -> adjust(fetch, p, -c.intValue()));
    }
  }

  /**
   * Add {@code delta} to {@code peer}'s counter, removing the entry when it reaches zero so absent
   * = zero (keeps the maps bounded by the live peer set, not by every peer ever seen).
   */
  private static void adjust(Map<String, Long> counter, String peer, long delta) {
    long updated = counter.getOrDefault(peer, 0L) + delta;
    if (updated == 0L) {
      counter.remove(peer);
    } else {
      counter.put(peer, updated);
    }
  }
}
