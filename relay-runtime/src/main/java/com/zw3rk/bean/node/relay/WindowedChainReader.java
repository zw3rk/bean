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
import com.zw3rk.bean.network.protocols.blockfetch.FetchedBlockVerifier;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.node.follow.FollowBlock;
import com.zw3rk.bean.node.follow.FollowSink;
import com.zw3rk.bean.storage.ChainDb;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Consumer;

/**
 * The light relay's chain view (the M58 light-relay window): a bounded, <b>ledger-free</b> {@link
 * ChainReader} fed by a single trusted upstream (bean), holding only
 *
 * <ul>
 *   <li>a <b>header ring</b> — a contiguous suffix of the chain's headers, capped at {@code
 *       maxHeaders} (set to {@code k + margin}, so any legitimate rollback target — within {@code
 *       k} of the tip — is still present), and
 *   <li>a <b>recent-body cache</b> — block bodies keyed by header hash, capped at {@code maxBodies}
 *       with insertion-order eviction (consistent with the header window); a miss for a point whose
 *       header is still in the window falls back to an <b>on-demand upstream refetch</b> ({@link
 *       BodyFetcher}).
 * </ul>
 *
 * <p>This is structurally what {@code storage.ChainDb}'s recent fragment already is, and it serves
 * through the same {@code ChainSyncServer}/{@code BlockFetchServer} responders that {@link
 * ChainDbChainReader} feeds. It differs from {@code ChainDb}/{@code ChainDbChainReader} in exactly
 * two ways (per {@code lode/research/networking/light-relay-design.md} §2.2, §8a): it <b>relaxes
 * ingest</b> (it validates nothing — it trusts the single upstream — keeping only the {@code
 * prevHash}-links-the-tip check so the window stays a single linked chain) and it <b>caps with a
 * bounded cache</b> instead of settling deeper-than-{@code k} blocks to an on-disk {@code
 * ImmutableDb}.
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
 * rollback bump a monotone {@code tipVersion} and signal a <b>dedicated tip-change condition</b> so
 * {@link #awaitNextHeader} is event-driven (a freshly followed block is rolled forward to a parked
 * peer with ~zero added latency — the diffusion-critical path). The one exception is the upstream
 * refetch in {@link #block}, which runs <b>outside</b> the lock (it may do network I/O) so it never
 * stalls the follow-loop's {@link #addBlock}.
 *
 * <p><b>#197 (wedge-birth RCA, lode/reports/2026-07-18-197-wedge-birth-rca.md):</b> the tip wait is
 * parked in by every downstream peer's {@code serve-chainsync} <em>virtual</em> thread — the
 * highest-population wait in the fan-out relay JVM — and a virtual thread's {@code Object.wait}
 * pins its carrier whenever the JEP 491 preempt-freeze fails (an uncompensated VM-level park;
 * enough simultaneous failures capture the whole scheduler). {@code awaitTipChange} therefore parks
 * on a {@code ReentrantLock}/{@code Condition} (LockSupport — the designed virtual-thread yield
 * point) and never touches the instance monitor; {@code tipVersion}/{@code closed} are volatile so
 * it re-checks them off the monitor. Mirrors {@code storage.ChainDb}'s PERF-15 tip-change condition
 * and {@code Mempool.awaitChange} ({@code 6ca149ab4}). Lock order: instance monitor → {@code
 * tipLock} (the signalers hold the monitor); the waiter takes {@code tipLock} only, so there is no
 * inversion.
 */
public final class WindowedChainReader implements ChainReader, FollowSink, AutoCloseable {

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
    Entry {
      // Defensively copy the byte[] fields (CLAUDE.md): the window holds this entry long-term and
      // serves its header verbatim to every peer, so it must not alias a caller's array.
      hash = hash.clone();
      prevHash = prevHash.clone();
      header = header.clone();
    }

    Point point() {
      return Point.at(slotNo, hash);
    }
  }

  private static final HexFormat HEX = HexFormat.of();

  // TW-1 (#173): the ingest-path label carried by each per-block arrival line, so the wavefront
  // tooling can tell HOW a block entered the served window. Both full-block paths (pull-follow +
  // the SW-2 producer push) and both header-only swarm paths are distinguished.
  private static final String VIA_PULL = "pull"; // full block via the RelayFollower pull-follow
  private static final String VIA_HEADER = "swarm-hdr"; // header-only intra-swarm gossip (#32 cold)
  private static final String VIA_REANCHOR =
      "reanchor"; // swarm re-anchor jump to a leading sibling

  private final int maxHeaders;
  private final BodyFetcher refetch; // nullable — no upstream refetch wired (then a miss is a miss)
  // TW-1 (#173): the per-block tip-arrival emit. arrivalSink is nullable ⇒ no arrival emit (the
  // default for non-relay / test windows), so the line is paid for ONLY where wired (the fly
  // relay).
  private final String arrivalNet;
  private final Consumer<TipArrival> arrivalSink;

  // The header ring (oldest first) + hash/number indices, all guarded by `this`.
  private final Deque<Entry> window = new ArrayDeque<>();
  private final Map<String, Entry> byHash = new HashMap<>();
  private final Map<Long, Entry> byNumber = new HashMap<>();
  // Where block bodies live (RAM or off-heap on disk) — see BodyStore. Accessed only under `this`.
  private final BodyStore bodies;

  // Volatile so the #197 off-monitor tip wait (awaitTipChange) re-checks them without the
  // instance monitor; written only while holding it (single-writer read-modify-write for the ++).
  private volatile long tipVersion;
  private volatile boolean closed;
  private boolean deepBackfillClaimed;

  // #197: the dedicated tip-change condition every serve-chainsync virtual thread parks on
  // (never the instance monitor — see the class javadoc). Signalled by bumpTip() and close().
  private final java.util.concurrent.locks.ReentrantLock tipLock =
      new java.util.concurrent.locks.ReentrantLock();
  private final java.util.concurrent.locks.Condition tipChanged = tipLock.newCondition();

  /** A RAM-backed window with no upstream refetch — a body-cache miss is served as missing. */
  public WindowedChainReader(int maxHeaders, int maxBodies) {
    this(maxHeaders, new InMemoryBodyStore(maxBodies), null);
  }

  /** A RAM-backed window with an upstream refetch hook for body-cache misses. */
  public WindowedChainReader(int maxHeaders, int maxBodies, BodyFetcher refetch) {
    this(maxHeaders, new InMemoryBodyStore(maxBodies), refetch);
  }

  /**
   * @param maxHeaders header-window cap; set to {@code k + margin} (Preview k=432, preprod/mainnet
   *     k=2160) so any legitimate rollback target is still in the window
   * @param bodies where bodies are kept (RAM via {@link InMemoryBodyStore}, or off-heap via {@link
   *     DiskBodyStore}); the window evicts/reorgs it in step with the header ring
   * @param refetch on-demand upstream body fetch on a cache miss (may be {@code null})
   */
  public WindowedChainReader(int maxHeaders, BodyStore bodies, BodyFetcher refetch) {
    this(maxHeaders, bodies, refetch, "?", null);
  }

  /**
   * As above, plus the TW-1 (#173) tip-diffusion arrival emit: on each NEW block adopted into the
   * served window (any ingest path), {@code arrivalSink} receives one {@link TipArrival} tagged
   * with {@code arrivalNet}. A {@code null} sink (every constructor above) means no arrival emit —
   * the line is paid for only where the relay wires it (production fan-out machines).
   *
   * @param arrivalNet the short network name stamped on each arrival line (e.g. {@code preview})
   * @param arrivalSink where each arrival is emitted (typically {@code a -> println(a.logLine())});
   *     {@code null} ⇒ arrival emit off
   */
  public WindowedChainReader(
      int maxHeaders,
      BodyStore bodies,
      BodyFetcher refetch,
      String arrivalNet,
      Consumer<TipArrival> arrivalSink) {
    if (maxHeaders < 1) {
      throw new IllegalArgumentException("maxHeaders must be >= 1");
    }
    this.maxHeaders = maxHeaders;
    this.bodies = bodies;
    this.refetch = refetch;
    this.arrivalNet = arrivalNet == null ? "?" : arrivalNet;
    this.arrivalSink = arrivalSink;
  }

  // ---- ingest (relaxed: trust the single upstream, keep only linkage) ---------------------------

  /**
   * Append {@code block} to the window. The only check is that it links the current tip ({@code
   * prevHash} == tip hash) — no validation; the upstream already validated. Evicts the oldest
   * header(s) (and their bodies) beyond {@code maxHeaders}. Returns {@code false} if the block does
   * not extend our chain (then the follow loop should roll back first).
   */
  @Override
  public boolean addBlock(FollowBlock block) {
    return addBlock(block, VIA_PULL);
  }

  /** Adapter for the retained node's current ChainDb-backed block source. */
  public boolean addBlock(ChainDb.Block block) {
    return addBlock(followBlock(block), VIA_PULL);
  }

  /**
   * As {@link #addBlock(ChainDb.Block)} but tagging the TW-1 (#173) arrival line with {@code via} —
   * the ingest path the block arrived by. The RelayFollower pull path uses the default {@code
   * "pull"}; the SW-2 producer push ({@link RelayBlockPushServer}) passes {@code "push"}, so both
   * full-block ingest paths are measured in the wavefront and distinguishable.
   */
  @Override
  public boolean addBlock(FollowBlock block, String via) {
    TipArrival arrival;
    synchronized (this) {
      Entry tip = window.peekLast();
      if (tip != null && !java.util.Arrays.equals(tip.hash(), block.prevHash())) {
        return false; // does not extend our chain
      }
      // The Entry compact constructor clones the byte[] fields, so we pass the block's arrays
      // directly.
      Entry entry =
          new Entry(
              block.blockNo(), block.slotNo(), block.hash(), block.prevHash(), block.header());
      window.addLast(entry);
      byHash.put(key(entry.hash()), entry);
      byNumber.put(entry.blockNo(), entry);
      // RELAY-12 note: the body write stays under the monitor and BEFORE bumpTip() on purpose —
      // store-before-announce, so a downstream peer that pulls the body the instant it sees the new
      // header (via nextHeader) finds it in the store rather than triggering a wasteful refetch of
      // a
      // block we just received. The write is an OS-buffered append (no fsync), i.e. a page-cache
      // memcpy of µs order — negligible vs the cold serve-path pread that RELAY-12 moved off the
      // monitor above. Moving it out would need a two-phase reserve/commit + an
      // announce-before-store
      // window that regresses diffusion latency — a strictly worse trade.
      bodies.put(
          entry.hash(), block.body()); // the store copies; bounds itself / is bounded by remove
      while (window.size() > maxHeaders) {
        Entry old = window.removeFirst();
        byHash.remove(key(old.hash()));
        byNumber.remove(old.blockNo());
        bodies.remove(old.hash());
      }
      bumpTip();
      arrival = buildArrival(block.blockNo(), block.slotNo(), block.hash(), via);
    }
    emitArrival(arrival); // outside the lock — a stdout line must never stall a concurrent addBlock
    return true;
  }

  /** Adapter for the retained node's current ChainDb-backed block source. */
  public boolean addBlock(ChainDb.Block block, String via) {
    return addBlock(followBlock(block), via);
  }

  /**
   * Append a <b>header only</b> (no body) — the traffic-minimizing intra-swarm path (#58 W8.3): a
   * swarm machine gossips headers cheaply and holds only the header until a consumer actually asks
   * for the block, at which point {@link #block} pulls the one body on demand via the {@link
   * BodyFetcher} and caches it. Same single check as {@link #addBlock} (it must link the tip);
   * returns {@code false} if it does not extend our chain. Requires a {@code refetch} be wired
   * (else a body request for this header is an unrecoverable miss).
   */
  public boolean addHeader(long blockNo, long slotNo, byte[] hash, byte[] prevHash, byte[] header) {
    TipArrival arrival;
    synchronized (this) {
      Entry tip = window.peekLast();
      if (tip != null && !java.util.Arrays.equals(tip.hash(), prevHash)) {
        return false; // does not extend our chain
      }
      Entry entry = new Entry(blockNo, slotNo, hash, prevHash, header);
      window.addLast(entry);
      byHash.put(key(entry.hash()), entry);
      byNumber.put(entry.blockNo(), entry);
      // No bodies.put — the body is pulled on demand (block()) from a peer and cached then.
      while (window.size() > maxHeaders) {
        Entry old = window.removeFirst();
        byHash.remove(key(old.hash()));
        byNumber.remove(old.blockNo());
        bodies.remove(old.hash());
      }
      bumpTip();
      arrival = buildArrival(blockNo, slotNo, hash, VIA_HEADER); // header-only swarm gossip path
    }
    emitArrival(arrival);
    return true;
  }

  /**
   * Fix S/FAD-03 (swarm re-anchor-to-leading-tip): install a header-only entry that is STRICTLY
   * AHEAD of the current tip ({@code blockNo > } tip blockNo) WITHOUT the {@link #addHeader}
   * tip-linkage check, dropping the stale tail below it. A swarm follower that has drifted below
   * every sibling's retained window uses this to jump forward to the fleet's leading tip instead of
   * freezing: the follow engine re-anchors at the trusted sibling's tip and forward-anchors the
   * first block past the gap here; every subsequent block links normally onto this new tip via
   * {@link #addHeader}/{@link #addBlock}.
   *
   * <p><b>Advance-only, never empty.</b> The {@code blockNo > } tip guard means this can only ever
   * advance the advertised tip forward, and the method replaces the window atomically with the new
   * anchor so there is no retained cursor below an unreachable gap. It never leaves the served tip
   * at {@code ORIGIN(-1)}, so it cannot re-open the #33 fleet-wide wipe cascade. Downstream peers
   * whose cursors were in the dropped tail must re-intersect rather than being stranded below a
   * higher advertised tip. Returns {@code false} (a no-op) when {@code blockNo} is not strictly
   * greater than the current tip — so it can never be driven by an equal / behind sibling.
   */
  public boolean reanchorAhead(
      long blockNo, long slotNo, byte[] hash, byte[] prevHash, byte[] header) {
    TipArrival arrival;
    synchronized (this) {
      Entry tip = window.peekLast();
      if (tip != null && blockNo <= tip.blockNo()) {
        return false; // advance-only: never rewrite the tail, never drive off an equal/behind
        // sibling
      }
      window.clear();
      byHash.clear();
      byNumber.clear();
      bodies.clear();
      Entry entry = new Entry(blockNo, slotNo, hash, prevHash, header);
      window.addLast(entry);
      byHash.put(key(entry.hash()), entry);
      byNumber.put(entry.blockNo(), entry);
      // No bodies.put — like addHeader, the body is pulled on demand (block()) once a consumer
      // asks.
      while (window.size() > maxHeaders) {
        Entry old = window.removeFirst();
        byHash.remove(key(old.hash()));
        byNumber.remove(old.blockNo());
        bodies.remove(old.hash());
      }
      bumpTip();
      arrival = buildArrival(blockNo, slotNo, hash, VIA_REANCHOR); // swarm re-anchor jump forward
    }
    emitArrival(arrival);
    return true;
  }

  /**
   * RELAY-1: atomically re-anchor the (egress) window at {@code block} as the sole new anchor —
   * clear the stale tail and install this FULL block (with body) in ONE synchronized step, so the
   * served window is NEVER observably empty. This is the EGRESS bounded-tip re-anchor's install
   * ({@link com.zw3rk.bean.node.follow.FollowPolicy#boundedTipReanchor}): when a resume sits
   * too deep below the producer tip, the egress jumps to the producer's leading tip and installs
   * that tip block here, so {@code tip() != ORIGIN} and downstream peers carry the chain
   * immediately.
   *
   * <p>Unlike {@link #reanchorAhead} (the swarm laggard's advance-only, body-on-demand header
   * install), this is the sole-upstream authority's re-anchor: it stores a body and does not
   * require the block to be strictly ahead (a producer reorg may re-anchor at an equal/lower height
   * on a different fork). Because it replaces the window atomically and never leaves it empty, it
   * cannot open the #33 {@code relayTipSlot=-1} cascade nor strand parked downstream peers on a
   * momentarily empty window (the RELAY-1 fleet-collapse the old {@code rollbackTo(ORIGIN)} wipe
   * caused). Returns {@code true} (it always installs).
   */
  public boolean reanchorTo(FollowBlock block) {
    TipArrival arrival;
    synchronized (this) {
      window.clear();
      byHash.clear();
      byNumber.clear();
      bodies.clear();
      Entry entry =
          new Entry(
              block.blockNo(), block.slotNo(), block.hash(), block.prevHash(), block.header());
      window.addLast(entry);
      byHash.put(key(entry.hash()), entry);
      byNumber.put(entry.blockNo(), entry);
      bodies.put(entry.hash(), block.body()); // the store copies
      bumpTip();
      arrival = buildArrival(block.blockNo(), block.slotNo(), block.hash(), VIA_REANCHOR);
    }
    emitArrival(arrival);
    return true;
  }

  /** Adapter for the retained node's current ChainDb-backed block source. */
  public boolean reanchorTo(ChainDb.Block block) {
    return reanchorTo(followBlock(block));
  }

  private static FollowBlock followBlock(ChainDb.Block block) {
    return new FollowBlock(
        block.blockNo(),
        block.slotNo(),
        block.hash(),
        block.prevHash(),
        block.header(),
        block.body());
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
        bodies.clear();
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
      byHash.remove(key(dropped.hash()));
      byNumber.remove(dropped.blockNo());
      bodies.remove(dropped.hash());
    }
    bumpTip();
    return true;
  }

  /**
   * Wake any awaiters (parked at the tip) and release the body store (close files, delete disk).
   */
  @Override
  public synchronized void close() {
    tipLock.lock();
    try {
      closed = true; // volatile write under tipLock: waiters re-check under the same lock (#197)
      tipChanged.signalAll();
    } finally {
      tipLock.unlock();
    }
    try {
      bodies.close();
    } catch (Exception ignored) {
      // best-effort cleanup of the (disk) body store on shutdown
    }
  }

  // ---- observability ---------------------------------------------------------------------------

  /** The number of headers currently in the window. */
  public synchronized int headerCount() {
    return window.size();
  }

  /** The configured header-window capacity (the header ring cap). */
  @Override
  public int maxHeaders() {
    return maxHeaders;
  }

  /**
   * The block number of {@code point} when it is a block still held in the window (the bounded-tip
   * egress re-anchor uses this to measure the resolved resume point's true chain depth below the
   * producer tip). {@link Point#ORIGIN} is block 0; an evicted / unknown point is empty.
   */
  @Override
  public synchronized java.util.OptionalLong blockNoAt(Point point) {
    if (point.isOrigin()) {
      return java.util.OptionalLong.of(0L);
    }
    Entry e = byHash.get(key(point.hash()));
    return e == null ? java.util.OptionalLong.empty() : java.util.OptionalLong.of(e.blockNo());
  }

  @Override
  public synchronized boolean claimDeepBackfill() {
    if (deepBackfillClaimed) {
      return false;
    }
    deepBackfillClaimed = true;
    return true;
  }

  @Override
  public synchronized void releaseDeepBackfillClaim() {
    deepBackfillClaimed = false;
  }

  /** True when the oldest retained block is block 0 — only then may we serve from the origin. */
  public synchronized boolean holdsGenesis() {
    Entry anchor = window.peekFirst();
    return anchor != null && anchor.blockNo() == 0;
  }

  /** Monotone tip version; bumped on every forward append and every rollback. */
  public long tipVersion() {
    return tipVersion; // volatile read — no monitor needed (#197)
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
    Entry entry;
    BodyStore.PendingRead pending;
    synchronized (this) {
      // RELAY-12/PERF-7: resolve the body's read plan (an index lookup only) under the monitor, but
      // do the actual byte read OUTSIDE it (below). A cold, page-cache-missing disk read must never
      // be held under `this` — it would serialize the serve path against tip()/nextHeader() for
      // every parked ChainSync responder, against every other body read, and against ingest.
      Optional<BodyStore.PendingRead> located = bodies.locate(point.hash());
      if (located.isPresent()) {
        pending = located.get();
        entry = null;
      } else {
        // Only refetch a body whose header we actually hold (a point within our window).
        entry = byHash.get(key);
        if (refetch == null || entry == null) {
          return Optional.empty();
        }
        pending = null;
      }
    }
    if (pending != null) {
      Optional<byte[]> read = pending.read(); // outside the monitor (RELAY-12)
      if (read.isPresent()) {
        // Content-addressed bytes for this exact point — correct to serve even if a concurrent
        // reorg evicted the entry between locate() and now (the peer asked while we still held it).
        return read;
      }
      // The body's segment was unlinked mid-read (a concurrent reorg). Fall through to a refetch:
      // re-resolve the header under the monitor; if it too is gone, it is an honest miss.
      synchronized (this) {
        entry = byHash.get(key);
        if (refetch == null || entry == null) {
          return Optional.empty();
        }
      }
    }
    Optional<BlockHeader> expectedHeader = parsedHeader(entry);
    // The upstream refetch may do network I/O — run it OUTSIDE the lock so it never stalls
    // addBlock.
    Optional<byte[]> fetched = refetch.fetch(point);
    if (fetched.isEmpty()) {
      return Optional.empty();
    }
    byte[] body = fetched.get();
    if (expectedHeader.isPresent()) {
      try {
        body = FetchedBlockVerifier.verify(body, expectedHeader.get(), point).bareBlock();
      } catch (RuntimeException corrupt) {
        return Optional.empty();
      }
    }
    synchronized (this) {
      if (byHash.containsKey(key)) { // may have been evicted while we fetched
        bodies.put(point.hash(), body);
      }
    }
    return Optional.of(body);
  }

  /**
   * DIFF-1: whether {@code cursor} is still on the served window — the disambiguator the {@code
   * ChainSyncResponder} needs to tell an at-tip park from an un-serveable cursor when {@link
   * #nextHeader} is empty. A cursor is serveable iff we can resolve it to a held point (the tip, or
   * an interior block whose successor simply has not arrived), which is exactly {@link
   * #findIntersect} on the single cursor: it also encodes ADR-0020 (origin serveable only while we
   * hold genesis). The three un-serveable cases collapse to an empty intersection: an origin cursor
   * on a non-archival window, a cursor that fell off the back, and a cursor the window was
   * re-anchored past — for all three the responder ends so the peer reconnects and re-intersects,
   * rather than wedging in an unbounded MustReply park.
   */
  @Override
  public synchronized boolean servesCursor(Point cursor) {
    return findIntersect(List.of(cursor)).isPresent();
  }

  @Override
  public synchronized Optional<Point> rollbackPoint(Point cursor) {
    if (cursor.isOrigin() || byHash.containsKey(key(cursor.hash()))) {
      return Optional.empty(); // origin is always on chain; a retained cursor was not reorged away
    }
    Entry anchor = window.peekFirst();
    if (anchor == null) {
      return Optional.empty(); // empty window — nothing to roll back to
    }
    // Off-chain cursor. Roll the peer back to the window anchor (the deepest point we hold) ONLY
    // when the anchor is genuinely an ANCESTOR — i.e. the cursor is at/after the anchor in slot, so
    // a reorg dropped a fork the cursor was on (the window >= k + margin > any legitimate rollback,
    // so the common ancestor is in the window). A cursor OLDER than the anchor is a peer that fell
    // off the back of the window, or one we re-anchored past (ADR-0020 non-archival re-anchor): the
    // anchor is AHEAD of it, so a "rollback" to the anchor would be a forward roll to a point the
    // peer never had — a ChainSync violation that honest peers treat as misbehaviour. Such a peer
    // must re-intersect / fetch the gap from an archival node (design §6 edge case 3); we return
    // empty rather than emit a bogus rollback. (ChainDbChainReader does not hit this: its settled
    // blocks are never evicted, so an old on-chain cursor stays retrievable.)
    return cursor.slotNo() >= anchor.slotNo() ? Optional.of(anchor.point()) : Optional.empty();
  }

  /**
   * Up to {@code max} chain points for a resume {@code MsgFindIntersect}, newest first: the tip,
   * then ancestors at exponentially growing depths (0, 1, 2, 4, 8, …) within the window. Offering
   * this ladder (not just the tip) lets the follow loop re-anchor on a <em>small</em> upstream
   * rollback by intersecting at a still-shared deeper point — a small rollback instead of clearing
   * the whole window. Empty when the window is empty.
   */
  public synchronized List<Point> recentCheckpoints(int max) {
    List<Point> points = new ArrayList<>();
    Entry tip = window.peekLast();
    if (tip == null) {
      return points;
    }
    long anchorNo = window.peekFirst().blockNo();
    long offset = 0;
    long step = 1;
    while (points.size() < max) {
      long blockNo = tip.blockNo() - offset;
      if (blockNo < anchorNo) {
        break;
      }
      Entry e = byNumber.get(blockNo);
      if (e != null) {
        points.add(e.point());
      }
      offset += step;
      step *= 2;
    }
    return points;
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

  private boolean isClosed() {
    return closed; // volatile read — no monitor needed (#197)
  }

  // ---- internals -------------------------------------------------------------------------------

  /**
   * Block until {@code tipVersion} differs from {@code lastVersion}, we close, or time runs out.
   *
   * <p>#197: parks on the dedicated {@link #tipChanged} condition, never the instance monitor — the
   * caller is a downstream peer's serve-chainsync <em>virtual</em> thread, and a monitor wait there
   * is the carrier-pinning primitive of the all-peers wedge. Missed-wakeup-free: {@code
   * tipVersion}/{@code closed} are volatile, published before the signal, and re-checked under
   * {@code tipLock} before parking.
   */
  private void awaitTipChange(long lastVersion, long remainingNanos) {
    long deadline = System.nanoTime() + remainingNanos;
    tipLock.lock();
    try {
      while (tipVersion == lastVersion && !closed) {
        long left = deadline - System.nanoTime();
        if (left <= 0) {
          return;
        }
        tipChanged.awaitNanos(left); // spurious wakeups re-checked by the loop
      }
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
    } finally {
      tipLock.unlock();
    }
  }

  /**
   * Bump the tip version and wake every parked {@link #awaitTipChange}. Caller holds {@code this}
   * (lock order: instance monitor → {@code tipLock}, never reversed).
   */
  private void bumpTip() {
    tipLock.lock();
    try {
      tipVersion++; // volatile write under tipLock: waiters re-check under the same lock
      tipChanged.signalAll();
    } finally {
      tipLock.unlock();
    }
  }

  /**
   * TW-1 (#173): build the arrival event for a just-adopted block, or {@code null} when no sink is
   * wired (so no work — not even the hash8 slice — is done off the relay). Called under {@code
   * this}; emitted by {@link #emitArrival} OUTSIDE the lock.
   */
  private TipArrival buildArrival(long blockNo, long slotNo, byte[] hash, String via) {
    if (arrivalSink == null) {
      return null;
    }
    return new TipArrival(
        arrivalNet, blockNo, slotNo, TipArrival.hash8(hash), via, System.currentTimeMillis());
  }

  /** Emit a built arrival (no-op when the sink is off / nothing was built). */
  private void emitArrival(TipArrival arrival) {
    if (arrival != null && arrivalSink != null) {
      arrivalSink.accept(arrival);
    }
  }

  private static Optional<BlockHeader> parsedHeader(Entry entry) {
    try {
      BlockHeader header = BlockHeader.decode(entry.header());
      return header.isParsed() ? Optional.of(header) : Optional.empty();
    } catch (RuntimeException syntheticOrCorruptHeader) {
      return Optional.empty();
    }
  }

  private static String key(byte[] hash) {
    return HEX.formatHex(hash);
  }
}
