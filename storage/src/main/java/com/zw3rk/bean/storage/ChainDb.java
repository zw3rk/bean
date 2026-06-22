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
package com.zw3rk.bean.storage;

import com.zw3rk.bean.storage.ImmutableDb.StoredBlock;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * The chain database: the most recent {@code k} blocks live in an in-memory, rollback-able
 * <em>volatile</em> fragment; once a block is more than {@code k} deep it can no longer be rolled
 * back, so it <em>settles</em> into the {@link ImmutableDb}. A unified read API (tip / get / next /
 * findIntersect) spans both stores, so callers — the ChainSync/BlockFetch relay servers — see a
 * single chain.
 *
 * <p>Blocks extend the chain only if they link to the current tip (their {@code prevHash} matches
 * it); a rollback may rewind within the volatile fragment but never into the settled chain. The
 * volatile fragment is held under the instance lock (it is at most {@code k} blocks); the settled
 * bulk is served from the {@link ImmutableDb}'s own concurrent indices.
 */
public final class ChainDb implements AutoCloseable {

  /**
   * A block extending the chain: its position, hashes, the verbatim ns8 header, and the whole-block
   * bytes (the relay re-serves header and body byte-for-byte).
   */
  public record Block(
      long blockNo, long slotNo, byte[] hash, byte[] prevHash, byte[] header, byte[] body) {
    public Block {
      hash = hash.clone();
      prevHash = prevHash.clone();
      header = header.clone();
      body = body.clone();
    }
  }

  private final ImmutableDb immutable;
  private final int k;
  private final Deque<StoredBlock> recent = new ArrayDeque<>();
  private final Map<String, StoredBlock> recentByHash = new HashMap<>();
  private final Map<Long, StoredBlock> recentByNumber = new HashMap<>();

  // Tip-change event source. A monotone counter, bumped under the instance monitor on every forward
  // append, lets a reader BLOCK until the chain grows instead of polling: ChainSync serves a forged
  // block to every parked peer the instant addBlock fires notifyAll, with no poll latency. Guarded
  // by `this` — the same monitor that already serialises every mutation and volatile-fragment read.
  private long tipVersion;
  private boolean closed;

  public ChainDb(ImmutableDb immutable, int k) {
    this.immutable = immutable;
    this.k = k;
  }

  /** The settled-chain store (exposed for inspection / promotion checks). */
  public ImmutableDb immutable() {
    return immutable;
  }

  /**
   * Extend the chain with {@code block}. Returns {@code false} (without changing anything) if the
   * block does not link to the current tip. Once the volatile fragment exceeds {@code k}, its
   * oldest block settles into the ImmutableDb.
   */
  public synchronized boolean addBlock(Block block) {
    StoredBlock currentTip = volatileTip();
    byte[] tipHash =
        currentTip != null
            ? currentTip.hash()
            : immutable.tip().map(StoredBlock::hash).orElse(null);
    if (tipHash != null && !java.util.Arrays.equals(tipHash, block.prevHash())) {
      return false; // does not extend our chain
    }
    StoredBlock stored =
        new StoredBlock(
            block.blockNo(), block.slotNo(), block.hash(), block.header(), block.body());
    recent.addLast(stored);
    recentByHash.put(key(stored.hash()), stored);
    recentByNumber.put(stored.blockNo(), stored);
    while (recent.size() > k) {
      StoredBlock settled = recent.removeFirst();
      recentByHash.remove(key(settled.hash()));
      recentByNumber.remove(settled.blockNo());
      immutable.append(
          settled.blockNo(), settled.slotNo(), settled.hash(), settled.header(), settled.body());
    }
    tipVersion++;
    notifyAll(); // wake ChainSync servers parked in awaitTipChange — announce the new tip at once
    return true;
  }

  /**
   * Monotone version of the tip; changes on every forward append (see {@link #addBlock}). Read it
   * <em>before</em> a {@link #nextHeader} check, then pass it to {@link #awaitTipChange} so a block
   * that lands in between is not missed.
   */
  public synchronized long tipVersion() {
    return tipVersion;
  }

  /**
   * Block until {@link #tipVersion()} differs from {@code lastSeenVersion} (the chain grew), the db
   * is closed, or {@code timeout} elapses — event-driven, no polling. Makes no guarantee about
   * which of those woke it; the caller re-checks {@link #nextHeader}. This is the low-latency
   * replacement for a poll loop: the {@code notifyAll} in {@link #addBlock} releases waiters the
   * instant a block is adopted/forged.
   */
  public synchronized void awaitTipChange(long lastSeenVersion, java.time.Duration timeout) {
    long deadlineNanos = System.nanoTime() + timeout.toNanos();
    while (tipVersion == lastSeenVersion && !closed) {
      long remainingMillis = (deadlineNanos - System.nanoTime()) / 1_000_000L;
      if (remainingMillis <= 0) {
        return; // timed out
      }
      try {
        wait(remainingMillis);
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
        return;
      }
    }
  }

  /**
   * Roll the chain back so {@code hash} becomes the tip, dropping every later block. Returns {@code
   * false} if {@code hash} is unknown or already settled (rolling into the immutable chain is
   * forbidden).
   */
  public synchronized boolean rollbackTo(byte[] hash) {
    if (recentByHash.containsKey(key(hash))) {
      while (!recent.isEmpty() && !java.util.Arrays.equals(recent.peekLast().hash(), hash)) {
        StoredBlock dropped = recent.removeLast();
        recentByHash.remove(key(dropped.hash()));
        recentByNumber.remove(dropped.blockNo());
      }
      return true;
    }
    // Rolling back exactly to the settled tip (dropping the whole volatile
    // fragment) is fine; rolling into the settled chain is not.
    if (immutable.tip().map(t -> java.util.Arrays.equals(t.hash(), hash)).orElse(false)) {
      recent.clear();
      recentByHash.clear();
      recentByNumber.clear();
      return true;
    }
    return false;
  }

  /**
   * Atomically replace the volatile suffix after {@code commonAncestorHash} with the alternative
   * branch {@code newBlocks} (the storage half of a reorg). The ChainDb stays a single linear chain
   * — competing branches live header-only outside it; a switch re-applies the chosen branch's
   * already-fetched bodies (Stage C). Returns {@code false} (changing nothing) when the switch is
   * refused.
   *
   * <p>Refused when:
   *
   * <ul>
   *   <li>the ancestor is not a valid rollback target — i.e. it is neither in the volatile fragment
   *       nor the settled tip. A settled-but-not-tip ancestor means a rollback deeper than {@code
   *       k} (a fork past the immutable chain), which honest Praos never requires — the caller
   *       should suspect the peer.
   *   <li>the branch does not link: {@code newBlocks[0]} must extend the ancestor and each
   *       subsequent block its predecessor. Linkage is validated <em>before</em> any mutation, so a
   *       malformed branch leaves the chain untouched (never truncated).
   * </ul>
   *
   * <p>As defence-in-depth against an unexpected failure mid-apply (e.g. an I/O error settling a
   * shared-prefix block), the displaced suffix is snapshotted and restored on any exception, so a
   * failed switch never leaves a truncated chain.
   */
  public synchronized boolean switchToFork(byte[] commonAncestorHash, List<Block> newBlocks) {
    // Bootstrap: an empty chain store (a fresh start from a snapshot) has no stored block to anchor
    // to — the ancestor is the chain's anchor point (e.g. the snapshot point), and the branch is
    // the
    // initial chain extending it. There is nothing to roll back; addBlock accepts the first block
    // (no tip to link against) and the linkage pre-check below ties it to the named ancestor.
    boolean empty = recent.isEmpty() && immutable.tip().isEmpty();

    // Otherwise the ancestor must be a valid rollback target within the volatile fragment (or the
    // settled tip). A deeper ancestor is a >k reorg — refuse.
    boolean ancestorInVolatile = recentByHash.containsKey(key(commonAncestorHash));
    boolean ancestorIsSettledTip =
        immutable
            .tip()
            .map(t -> java.util.Arrays.equals(t.hash(), commonAncestorHash))
            .orElse(false);
    if (!empty && !ancestorInVolatile && !ancestorIsSettledTip) {
      return false;
    }

    // Validate the whole branch links from the ancestor BEFORE mutating, so a malformed branch is a
    // pure no-op (no partial truncation).
    byte[] expectedPrev = commonAncestorHash;
    for (Block b : newBlocks) {
      if (!java.util.Arrays.equals(b.prevHash(), expectedPrev)) {
        return false;
      }
      expectedPrev = b.hash();
    }

    // Snapshot the displaced suffix (the volatile blocks after the ancestor, in order) for restore.
    List<StoredBlock> displaced =
        empty ? List.of() : suffixAfter(commonAncestorHash, ancestorIsSettledTip);

    try {
      if (!empty) {
        rollbackTo(commonAncestorHash);
      }
      for (Block b : newBlocks) {
        if (!addBlock(b)) {
          // Unreachable after the linkage pre-check, but guard rather than corrupt the chain.
          throw new IllegalStateException("validated fork block unexpectedly failed to link");
        }
      }
      return true;
    } catch (RuntimeException failure) {
      restoreVolatileSuffix(commonAncestorHash, displaced);
      return false;
    }
  }

  /** The volatile blocks strictly after {@code ancestorHash}, oldest-first. */
  private List<StoredBlock> suffixAfter(byte[] ancestorHash, boolean ancestorIsSettledTip) {
    List<StoredBlock> suffix = new java.util.ArrayList<>();
    if (ancestorIsSettledTip) {
      suffix.addAll(recent); // the whole volatile fragment is displaced
      return suffix;
    }
    boolean past = false;
    for (StoredBlock sb : recent) {
      if (past) {
        suffix.add(sb);
      }
      if (java.util.Arrays.equals(sb.hash(), ancestorHash)) {
        past = true;
      }
    }
    return suffix;
  }

  /**
   * Restore a previously-displaced suffix after a failed switch: rewind to the ancestor, re-append.
   */
  private void restoreVolatileSuffix(byte[] ancestorHash, List<StoredBlock> suffix) {
    if (!rollbackTo(ancestorHash)) {
      // The ancestor is not a stored block (a bootstrap switch into an empty store) — clear the
      // volatile fragment back to empty so a failed bootstrap leaves no partial chain.
      recent.clear();
      recentByHash.clear();
      recentByNumber.clear();
    }
    for (StoredBlock sb : suffix) {
      recent.addLast(sb);
      recentByHash.put(key(sb.hash()), sb);
      recentByNumber.put(sb.blockNo(), sb);
    }
  }

  // STOR-6: the read methods hold the instance monitor ONLY for the in-memory volatile-fragment
  // lookup (the non-thread-safe recent* maps), then do the settled-chain read on the lock-free
  // ImmutableDb OUTSIDE the monitor. So a query's disk I/O no longer blocks addBlock (block
  // adoption), restoring ImmutableDb's concurrent-read design that the old blanket synchronized
  // wrappers defeated. Correctness across the settle boundary: addBlock holds the monitor across
  // recent.removeFirst()+immutable.append(), so a fragment miss here is followed by an immutable
  // hit
  // (the block has fully settled) — never a false miss.

  /** The current chain tip across both stores. */
  public Optional<StoredBlock> tip() {
    StoredBlock t;
    synchronized (this) {
      t = volatileTip();
    }
    return t != null ? Optional.of(t) : immutable.tip();
  }

  /** Look a block up by header hash in either store. */
  public Optional<StoredBlock> get(byte[] hash) {
    StoredBlock v;
    synchronized (this) {
      v = recentByHash.get(key(hash));
    }
    return v != null ? Optional.of(v) : immutable.get(hash);
  }

  /**
   * The block after {@code afterHash} (or the first block when {@code afterHash} is {@code null}),
   * spanning the volatile/immutable boundary.
   */
  public Optional<StoredBlock> next(byte[] afterHash) {
    if (afterHash == null) {
      Optional<StoredBlock> first = immutable.next(null);
      if (first.isPresent()) {
        return first;
      }
      synchronized (this) {
        return Optional.ofNullable(recent.peekFirst());
      }
    }
    return get(afterHash).flatMap(from -> atNumber(from.blockNo() + 1));
  }

  /**
   * Up to {@code max} checkpoints for a ChainSync {@code MsgFindIntersect}, newest first: the tip
   * plus ancestors at exponentially growing offsets back from it (0, 1, 2, 4, 8, …), spanning the
   * volatile/immutable boundary. Offering this list — rather than the tip alone — lets a peer
   * locate the deepest <em>common</em> ancestor even when our tip is on a losing fork (e.g. a block
   * we forged that lost the height race): a single-point intersect returns {@code
   * IntersectNotFound} for an off-chain tip and the follow then wedges, re-offering the same dead
   * tip forever; the spaced list re-anchors on the shared block so the longer chain can be fetched
   * and adopted. The exponential spacing keeps the list short (~log₂ of the fork depth) while still
   * reaching the full {@code k}-deep volatile fragment. Empty when the chain is empty. (Read
   * pattern matches {@link #next}: not globally synchronised, so a concurrent {@code addBlock} may
   * make a deep checkpoint marginally stale — harmless for a best-effort intersect hint.)
   */
  public List<StoredBlock> recentCheckpoints(int max) {
    StoredBlock tip = tip().orElse(null);
    if (tip == null || max <= 0) {
      return List.of();
    }
    List<StoredBlock> checkpoints = new ArrayList<>(max);
    long tipNo = tip.blockNo();
    long offset = 0;
    while (checkpoints.size() < max && tipNo - offset >= 0) {
      Optional<StoredBlock> at = atNumber(tipNo - offset);
      if (at.isEmpty()) {
        break; // walked past the earliest retained block (snapshot-bootstrapped start / genesis)
      }
      checkpoints.add(at.get());
      offset = offset == 0 ? 1 : offset * 2; // 0,1,2,4,8,… exponentially-spaced ancestors
    }
    return checkpoints;
  }

  /** The latest of {@code candidates} present on our chain — the best intersection. */
  public Optional<byte[]> findIntersect(List<byte[]> candidates) {
    StoredBlock best = null;
    for (byte[] candidate : candidates) {
      StoredBlock block = get(candidate).orElse(null);
      if (block != null && (best == null || block.blockNo() > best.blockNo())) {
        best = block;
      }
    }
    return best == null ? Optional.empty() : Optional.of(best.hash());
  }

  /** Total blocks across both stores. */
  public long size() {
    long recentSize;
    synchronized (this) {
      recentSize = recent.size();
    }
    return immutable.size() + recentSize;
  }

  /** The slot of the oldest retained block across both stores, or empty when empty (ADR-0020). */
  public synchronized java.util.OptionalLong firstSlot() {
    if (immutable.size() > 0) {
      return immutable.firstSlot();
    }
    StoredBlock first = recent.peekFirst();
    return first == null
        ? java.util.OptionalLong.empty()
        : java.util.OptionalLong.of(first.slotNo());
  }

  /**
   * True when the oldest block we hold is block 0, so the origin is a valid intersection to serve
   * from. The chain's first block lives in the settled store once anything has settled, otherwise
   * in the volatile fragment (ADR-0020 §4 — the relay origin-intersect fix reads this).
   */
  public synchronized boolean holdsGenesis() {
    if (immutable.size() > 0) {
      return immutable.holdsGenesis();
    }
    StoredBlock first = recent.peekFirst();
    return first != null && first.blockNo() == 0;
  }

  /**
   * Prune settled blocks older than {@code horizonSlot}, returning the number removed. Only the
   * settled store is touched; the volatile (rollback-able) fragment is always retained (ADR-0020).
   */
  public long pruneBelow(long horizonSlot) {
    return immutable.pruneBelow(horizonSlot);
  }

  @Override
  public synchronized void close() {
    closed = true;
    notifyAll(); // release any ChainSync server parked in awaitTipChange so it can shut down
    immutable.close();
  }

  private Optional<StoredBlock> atNumber(long blockNo) {
    StoredBlock v;
    synchronized (this) {
      v = recentByNumber.get(blockNo);
    }
    return v != null ? Optional.of(v) : immutable.atNumber(blockNo);
  }

  private StoredBlock volatileTip() {
    return recent.peekLast();
  }

  private static final java.util.HexFormat HEX = java.util.HexFormat.of();

  private static String key(byte[] hash) {
    return HEX.formatHex(hash);
  }
}
