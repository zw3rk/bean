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
package com.zw3rk.bean.node.relay;

import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.storage.ChainDb;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * The light relay's chain view (the M58 light-relay window): a bounded, <b>ledger-free</b> {@link
 * ChainReader} fed by a single trusted upstream (bean), holding only
 *
 * <ul>
 *   <li>a <b>header ring</b> — a contiguous suffix of the chain's headers, capped at {@code
 *       maxHeaders} (set to {@code k + margin}, so any legitimate rollback target — within {@code
 *       k} of the tip — is still present), and
 *   <li>a <b>recent-body LRU</b> — block bodies keyed by header hash, capped at {@code maxBodies};
 *       a body-cache miss for a point whose header is still in the window falls back to an
 *       <b>on-demand upstream refetch</b> ({@link BodyFetcher}).
 * </ul>
 *
 * <p>This is structurally what {@code storage.ChainDb}'s recent fragment already is, and it serves
 * through the same {@code ChainSyncServer}/{@code BlockFetchServer} responders that {@link
 * ChainDbChainReader} feeds. It differs from {@code ChainDb}/{@code ChainDbChainReader} in exactly
 * two ways (per {@code lode/research/networking/light-relay-design.md} §2.2, §8a): it <b>relaxes
 * ingest</b> (it validates nothing — it trusts the single upstream — keeping only the {@code
 * prevHash}-links-the-tip check so the window stays a single linked chain) and it <b>caps with an
 * LRU</b> instead of settling deeper-than-{@code k} blocks to an on-disk {@code ImmutableDb}.
 *
 * <p><b>#52-safe by construction:</b> there is no fork choice and no peer-discovered chain adoption
 * here — the window mirrors exactly one upstream. Downstream peers are pure consumers (§5).
 *
 * <p><b>ADR-0020 (non-archival):</b> the window refuses an origin-only sync unless it still {@link
 * #holdsGenesis holds block 0} — serving its oldest block as "the block after origin" would hand a
 * peer a chain with a broken {@code prevHash} link. A far-behind peer must fetch the early chain
 * from an archival/full node.
 *
 * <p><b>Thread-safety:</b> every method is {@code synchronized} on the instance; tip growth and
 * rollback bump a monotone {@code tipVersion} and {@code notifyAll()} so {@link #awaitNextHeader}
 * is event-driven (a freshly followed block is rolled forward to a parked peer with ~zero added
 * latency — the diffusion-critical path). The one exception is the upstream refetch in {@link
 * #block}, which runs <b>outside</b> the lock (it may do network I/O) so it never stalls the
 * follow-loop's {@link #addBlock}.
 */
public final class WindowedChainReader implements ChainReader, AutoCloseable {

  /**
   * Fetches a block body on a body-cache miss — the relay's upstream BlockFetch initiator. Returns
   * empty when the upstream cannot supply it (the block is then served as missing).
   */
  @FunctionalInterface
  public interface BodyFetcher {
    Optional<byte[]> fetch(Point point);
  }

  /** A header in the window: chain position + the verbatim era-tagged header bytes. */
  private record Entry(long blockNo, long slotNo, byte[] hash, byte[] prevHash, byte[] header) {
    Point point() {
      return Point.at(slotNo, hash);
    }
  }

  private static final HexFormat HEX = HexFormat.of();

  private final int maxHeaders;
  private final int maxBodies;
  private final BodyFetcher refetch; // nullable — no upstream refetch wired (then a miss is a miss)

  // The header ring (oldest first) + hash/number indices, all guarded by `this`.
  private final Deque<Entry> window = new ArrayDeque<>();
  private final Map<String, Entry> byHash = new HashMap<>();
  private final Map<Long, Entry> byNumber = new HashMap<>();
  // Recent-body LRU (access-order), guarded by `this`; evicts the eldest beyond maxBodies.
  private final LinkedHashMap<String, byte[]> bodyLru;

  private long tipVersion;
  private boolean closed;

  /** A window with no upstream refetch — a body-cache miss is served as missing. */
  public WindowedChainReader(int maxHeaders, int maxBodies) {
    this(maxHeaders, maxBodies, null);
  }

  /**
   * @param maxHeaders header-window cap; set to {@code k + margin} (Preview k=432, preprod/mainnet
   *     k=2160) so any legitimate rollback target is still in the window
   * @param maxBodies recent-body LRU cap; a miss within the window falls back to {@code refetch}
   * @param refetch on-demand upstream body fetch on a cache miss (may be {@code null})
   */
  public WindowedChainReader(int maxHeaders, int maxBodies, BodyFetcher refetch) {
    if (maxHeaders < 1 || maxBodies < 1) {
      throw new IllegalArgumentException("maxHeaders and maxBodies must be >= 1");
    }
    this.maxHeaders = maxHeaders;
    this.maxBodies = maxBodies;
    this.refetch = refetch;
    this.bodyLru =
        new LinkedHashMap<>(16, 0.75f, true) {
          @Override
          protected boolean removeEldestEntry(Map.Entry<String, byte[]> eldest) {
            return size() > WindowedChainReader.this.maxBodies;
          }
        };
  }

  // ---- ingest (relaxed: trust the single upstream, keep only linkage) ---------------------------

  /**
   * Append {@code block} to the window. The only check is that it links the current tip ({@code
   * prevHash} == tip hash) — no validation; the upstream already validated. Evicts the oldest
   * header(s) (and their bodies) beyond {@code maxHeaders}. Returns {@code false} if the block does
   * not extend our chain (then the follow loop should roll back first).
   */
  public synchronized boolean addBlock(ChainDb.Block block) {
    Entry tip = window.peekLast();
    if (tip != null && !java.util.Arrays.equals(tip.hash(), block.prevHash())) {
      return false; // does not extend our chain
    }
    Entry entry =
        new Entry(
            block.blockNo(),
            block.slotNo(),
            block.hash().clone(),
            block.prevHash().clone(),
            block.header().clone());
    window.addLast(entry);
    String key = key(entry.hash());
    byHash.put(key, entry);
    byNumber.put(entry.blockNo(), entry);
    bodyLru.put(key, block.body().clone());
    while (window.size() > maxHeaders) {
      Entry old = window.removeFirst();
      String oldKey = key(old.hash());
      byHash.remove(oldKey);
      byNumber.remove(old.blockNo());
      bodyLru.remove(oldKey);
    }
    bumpTip();
    return true;
  }

  /**
   * Roll the window back so {@code point} becomes the tip, dropping every later block (and its
   * body). {@link Point#ORIGIN} clears the window. Returns {@code false} when {@code point} is not
   * a (non-origin) block we still hold.
   */
  public synchronized boolean rollbackTo(Point point) {
    if (point.isOrigin()) {
      if (!window.isEmpty()) {
        window.clear();
        byHash.clear();
        byNumber.clear();
        bodyLru.clear();
        bumpTip();
      }
      return true;
    }
    Entry target = byHash.get(key(point.hash()));
    if (target == null) {
      return false; // unknown / already-evicted target
    }
    while (!window.isEmpty() && window.peekLast().blockNo() > target.blockNo()) {
      Entry dropped = window.removeLast();
      String key = key(dropped.hash());
      byHash.remove(key);
      byNumber.remove(dropped.blockNo());
      bodyLru.remove(key);
    }
    bumpTip();
    return true;
  }

  /** Wake any awaiters (parked at the tip) so the relay can shut down or re-anchor cleanly. */
  @Override
  public synchronized void close() {
    closed = true;
    notifyAll();
  }

  // ---- observability ---------------------------------------------------------------------------

  /** The number of headers currently in the window. */
  public synchronized int headerCount() {
    return window.size();
  }

  /** True when the oldest retained block is block 0 — only then may we serve from the origin. */
  public synchronized boolean holdsGenesis() {
    Entry anchor = window.peekFirst();
    return anchor != null && anchor.blockNo() == 0;
  }

  /** Monotone tip version; bumped on every forward append and every rollback. */
  public synchronized long tipVersion() {
    return tipVersion;
  }

  // ---- ChainReader -----------------------------------------------------------------------------

  @Override
  public synchronized Tip tip() {
    Entry tip = window.peekLast();
    return tip == null ? new Tip(Point.ORIGIN, 0) : new Tip(tip.point(), tip.blockNo());
  }

  @Override
  public synchronized Optional<Point> findIntersect(List<Point> points) {
    Entry best = null;
    for (Point p : points) {
      if (p.isOrigin()) {
        continue;
      }
      Entry e = byHash.get(key(p.hash()));
      if (e != null && (best == null || e.blockNo() > best.blockNo())) {
        best = e;
      }
    }
    if (best != null) {
      return Optional.of(best.point());
    }
    // ADR-0020: the origin is a valid intersection ONLY if we still hold genesis.
    if (holdsGenesis() && points.stream().anyMatch(Point::isOrigin)) {
      return Optional.of(Point.ORIGIN);
    }
    return Optional.empty();
  }

  @Override
  public synchronized Optional<ServedHeader> nextHeader(Point cursor) {
    Entry successor;
    if (cursor.isOrigin()) {
      if (!holdsGenesis()) {
        return Optional.empty(); // honest origin refusal (ADR-0020)
      }
      successor = window.peekFirst(); // the block after the origin is block 0
    } else {
      Entry current = byHash.get(key(cursor.hash()));
      if (current == null) {
        return Optional.empty(); // off-chain cursor — the responder will consult rollbackPoint
      }
      successor = byNumber.get(current.blockNo() + 1);
    }
    return successor == null
        ? Optional.empty() // at the tip
        : Optional.of(new ServedHeader(successor.point(), successor.header()));
  }

  @Override
  public Optional<byte[]> block(Point point) {
    if (point.isOrigin()) {
      return Optional.empty();
    }
    String key = key(point.hash());
    synchronized (this) {
      byte[] cached = bodyLru.get(key);
      if (cached != null) {
        return Optional.of(cached);
      }
      // Only refetch a body whose header we actually hold (a point within our window).
      if (refetch == null || !byHash.containsKey(key)) {
        return Optional.empty();
      }
    }
    // The upstream refetch may do network I/O — run it OUTSIDE the lock so it never stalls
    // addBlock.
    Optional<byte[]> fetched = refetch.fetch(point);
    if (fetched.isEmpty()) {
      return Optional.empty();
    }
    byte[] body = fetched.get();
    synchronized (this) {
      if (byHash.containsKey(key)) { // may have been evicted while we fetched
        bodyLru.put(key, body);
      }
    }
    return Optional.of(body);
  }

  @Override
  public synchronized Optional<Point> rollbackPoint(Point cursor) {
    if (cursor.isOrigin() || byHash.containsKey(key(cursor.hash()))) {
      return Optional.empty(); // origin is always on chain; a retained cursor was not reorged away
    }
    // Off-chain cursor: roll the peer back to the deepest point we still hold (the window anchor).
    // The window (>= k + margin) is deeper than any legitimate rollback (<= k), so the anchor is an
    // ancestor of any chain the peer could have synced from us. This mirrors ChainDbChainReader,
    // whose analog of the anchor is the settled (immutable) tip — conservative on the rare
    // rollback,
    // but correct; the steady-state diffusion path never reaches it.
    Entry anchor = window.peekFirst();
    return Optional.of(anchor == null ? Point.ORIGIN : anchor.point());
  }

  @Override
  public Optional<ServedHeader> awaitNextHeader(Point cursor, Duration timeout) {
    long deadlineNanos = System.nanoTime() + timeout.toNanos();
    while (true) {
      long version = tipVersion(); // read the version BEFORE the nextHeader check (close the race)
      Optional<ServedHeader> header = nextHeader(cursor);
      if (header.isPresent()) {
        return header;
      }
      long remainingNanos = deadlineNanos - System.nanoTime();
      if (remainingNanos <= 0) {
        return Optional.empty();
      }
      awaitTipChange(version, remainingNanos);
      if (isClosed()) {
        return Optional.empty(); // a closing relay releases parked peers promptly (no busy-spin)
      }
    }
  }

  private synchronized boolean isClosed() {
    return closed;
  }

  // ---- internals -------------------------------------------------------------------------------

  /**
   * Block until {@code tipVersion} differs from {@code lastVersion}, we close, or time runs out.
   */
  private synchronized void awaitTipChange(long lastVersion, long remainingNanos) {
    long deadline = System.nanoTime() + remainingNanos;
    while (tipVersion == lastVersion && !closed) {
      long left = deadline - System.nanoTime();
      if (left <= 0) {
        return;
      }
      try {
        wait(Math.max(1, left / 1_000_000L), (int) (left % 1_000_000L));
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
        return;
      }
    }
  }

  private void bumpTip() {
    tipVersion++;
    notifyAll();
  }

  private static String key(byte[] hash) {
    return HEX.formatHex(hash);
  }
}
