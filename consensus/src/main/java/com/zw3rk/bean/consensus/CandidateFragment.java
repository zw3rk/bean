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
package com.zw3rk.bean.consensus;

import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.List;
import java.util.Optional;

/**
 * A per-peer candidate chain: an anchored, bounded sequence of <em>validated</em> Conway headers,
 * maintained from one peer's ChainSync stream — extend on RollForward, truncate on RollBackward
 * (Stage C1 of {@code lode/plan/chain-selection-multi-peer.md}). Its tip {@link SelectView} is what
 * chain selection (Stage D/E) compares across peers via {@link ChainOrder}; its headers name the
 * bodies to BlockFetch once the chain is chosen.
 *
 * <p>The fragment hangs off an <b>anchor</b> hash (the intersection with our chain). A header is
 * admitted only if it links to the current tip (its {@code prevHash} matches) <em>and</em> passes
 * the injected {@link HeaderVerifier} (the Praos header validation — wired to {@code HeaderMonitor}
 * in Stage C2; injected here so the fragment bookkeeping is testable without the crypto/nonce
 * state). The fragment is a sliding window bounded to {@code maxLength} headers (~{@code k}): a
 * reorg is bounded by {@code k}, so headers older than that are never needed; when the window
 * overflows the oldest header is dropped and the anchor advances to it.
 *
 * <p>Not thread-safe across peers by sharing — each peer owns its own fragment on its own virtual
 * thread; methods are {@code synchronized} so a reader (selection) sees a consistent snapshot.
 */
public final class CandidateFragment {

  /** Validates a header before it is admitted to a fragment (the Praos header check). */
  @FunctionalInterface
  public interface HeaderVerifier {
    boolean verify(BlockHeader header);
  }

  /** A fragment entry: the header plus its cached identity hash (so we don't re-hash on scans). */
  private record Entry(BlockHeader header, byte[] hash) {}

  private final HeaderVerifier verifier;
  private final int maxLength;
  private final Deque<Entry> entries = new ArrayDeque<>();
  private byte[] anchorHash;

  // #124: the tip, published LOCK-FREE for the hot read path. The producer's mayForge reads every
  // peer's tip each slot (CandidateRegistry.candidateTips → frag.tip, ×20 pools) — it must never
  // block on this fragment's monitor, which extend() holds across verifier.verify (header VRF/KES).
  // A peer in a catch-up burst rapid-firing extend() would otherwise starve tip(); and because
  // candidateTips() holds the registry lock while calling tip(), ALL forge threads + selection then
  // freeze on the registry monitor (proven 48–188 s leaps). The writers publish the tip here under
  // this monitor; tip() reads the volatile WITHOUT locking. See
  // lode/research/consensus/forge-on-fork-stall.md.
  private volatile SelectView tipSnapshot; // null ⇒ no headers yet

  public CandidateFragment(byte[] anchorHash, HeaderVerifier verifier, int maxLength) {
    if (maxLength < 1) {
      throw new IllegalArgumentException("maxLength must be positive: " + maxLength);
    }
    this.anchorHash = anchorHash.clone();
    this.verifier = verifier;
    this.maxLength = maxLength;
  }

  /**
   * Admit {@code header} to the fragment on a RollForward. Returns {@code false} (leaving the
   * fragment unchanged) if it does not link to the current tip or fails the verifier — a peer that
   * sends such a header is offering an invalid/forked candidate. On success the bounded window
   * slides: an overflowing oldest header is dropped and the anchor advances to it.
   */
  public synchronized boolean extend(BlockHeader header) {
    byte[] tipHash = entries.isEmpty() ? anchorHash : entries.peekLast().hash();
    if (!Arrays.equals(header.prevHash(), tipHash)) {
      return false; // does not extend the candidate tip
    }
    if (!verifier.verify(header)) {
      return false; // Praos-invalid header — not admitted
    }
    entries.addLast(new Entry(header, header.headerHash()));
    while (entries.size() > maxLength) {
      anchorHash = entries.removeFirst().hash();
    }
    tipSnapshot = SelectView.from(header); // #124: publish the new tip lock-free for readers
    return true;
  }

  /**
   * Truncate the fragment on a RollBackward so {@code toHash} is the new tip. Returns {@code true}
   * when {@code toHash} is the anchor (the fragment empties) or a header within it (later headers
   * dropped); {@code false} when {@code toHash} is below the anchor — a reorg deeper than this
   * fragment, which the caller must handle by re-intersecting with the peer.
   */
  public synchronized boolean rollback(byte[] toHash) {
    if (Arrays.equals(toHash, anchorHash)) {
      entries.clear();
      tipSnapshot = null; // #124: republish (the fragment is now empty)
      return true;
    }
    boolean present = entries.stream().anyMatch(e -> Arrays.equals(e.hash(), toHash));
    if (!present) {
      return false; // below the anchor — re-intersect
    }
    while (!entries.isEmpty() && !Arrays.equals(entries.peekLast().hash(), toHash)) {
      entries.removeLast();
    }
    tipSnapshot = entries.isEmpty() ? null : SelectView.from(entries.peekLast().header()); // #124
    return true;
  }

  /**
   * The candidate tip's {@link SelectView} (empty when the fragment holds no headers yet). Read
   * LOCK-FREE off the volatile {@link #tipSnapshot} the writers publish (#124) — so the producer's
   * per-slot {@code mayForge} (via {@code CandidateRegistry.candidateTips}) never blocks on this
   * fragment's monitor, which {@link #extend} holds across header verification.
   */
  public Optional<SelectView> tip() {
    return Optional.ofNullable(tipSnapshot);
  }

  /** The candidate tip's identity hash (a reference; do not mutate). */
  public synchronized Optional<byte[]> tipHash() {
    return entries.isEmpty() ? Optional.empty() : Optional.of(entries.peekLast().hash());
  }

  /** The headers in the fragment, oldest-first (a snapshot copy). */
  public synchronized List<BlockHeader> headers() {
    List<BlockHeader> out = new ArrayList<>(entries.size());
    for (Entry e : entries) {
      out.add(e.header());
    }
    return out;
  }

  /** The hash the fragment currently hangs off (a reference; do not mutate). */
  public synchronized byte[] anchorHash() {
    return anchorHash;
  }

  public synchronized int size() {
    return entries.size();
  }

  public synchronized boolean isEmpty() {
    return entries.isEmpty();
  }
}
