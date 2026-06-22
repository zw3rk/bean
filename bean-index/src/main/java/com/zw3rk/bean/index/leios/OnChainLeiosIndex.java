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

import com.zw3rk.bean.index.IndexPoint;
import com.zw3rk.bean.index.IngestBlock;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.TreeMap;

/**
 * The <b>on-chain</b> Leios certificate index (bean-index Leios plan, Phase&nbsp;C): per Dijkstra
 * ranking block, records the presence of the two trailing {@code StrictMaybe} cert segments — seg4
 * {@code leios_cert} and seg5 {@code peras_cert} — and the raw {@code leios_cert} bytes. Identity
 * is confirmed (rb-81117 golden + {@code cardano-ledger@leios-prototype}); the certs themselves are
 * <b>not parsed</b> (the cert CDDL is not yet frozen).
 *
 * <p>Unlike the off-chain {@link LeiosEbIndex} (which follows the EB layer over a separate
 * connection and is <em>not</em> rollback-coupled, only retention-bounded), this index is fed by
 * the same {@code ChainEvent} stream as the UTxO/ledger/handle projections and <b>rolls back with
 * the RB chain</b>. It therefore mirrors {@code LedgerProjection}: an inverse-op journal bounded to
 * {@code maxRollbackDepth} (the security parameter {@code k}) so a rollback past the bound is
 * refused rather than silently corrupting the index.
 *
 * <p>Conway blocks (no Leios carrier) and Dijkstra blocks whose {@code leios_cert} is CBOR {@code
 * null} both advance the tip but record no certifying RB; only an RB carrying a present {@code
 * leios_cert} is recorded as "certifying". Off-chain (a non-Dijkstra net), nothing is ever recorded
 * and {@link #apply} is a cheap tip advance — so this index is always-on (see {@code
 * BeanIndexMain}).
 *
 * <p><b>Thread-safety.</b> Like the chain-event projections it joins, this index is fed on the
 * single bus/follower thread but queried from concurrent RPC virtual threads (the {@code
 * ChainEvent} bus publishes <em>outside</em> the index monitor). All public methods are {@code
 * synchronized} on this instance so writes and reads never race — the mutated state ({@code
 * TreeMap} + undo log) is not concurrent-safe on its own. Reads are infrequent, so the coarse lock
 * is negligible.
 */
public final class OnChainLeiosIndex {

  /** Default {@code k}-bounded rollback depth (mirrors {@code InMemoryIndex.DEFAULT_MAX_…}). */
  public static final int DEFAULT_MAX_ROLLBACK_DEPTH = 2160;

  /**
   * One Dijkstra ranking block's on-chain Leios cert footprint: its {@code (slot, blockNo)},
   * whether each cert segment is present, and the raw {@code leios_cert} bytes (when present). The
   * {@code leios_cert} bytes are deliberately <b>not parsed</b> — Phase&nbsp;C records presence +
   * raw bytes only. The {@code byte[]} is defensively copied in/out (CLAUDE.md byte[]-copy rule).
   *
   * <p>TODO(plan §6 C.1): once the cert CDDL freezes, parse {@code leiosCert} to extract the
   * certified EB hash and join it to {@link LeiosEbIndex}'s EB records (the RB→cert→EB link). Until
   * then this carries presence + raw bytes only.
   */
  public record CertifyingRb(
      long slot,
      long blockNo,
      boolean leiosCertPresent,
      Optional<byte[]> leiosCert,
      boolean perasCertPresent) {
    public CertifyingRb {
      Objects.requireNonNull(leiosCert, "leiosCert");
      if (slot < 0) {
        throw new IllegalArgumentException("slot must be non-negative: " + slot);
      }
      if (blockNo < 0) {
        throw new IllegalArgumentException("blockNo must be non-negative: " + blockNo);
      }
      leiosCert = leiosCert.map(byte[]::clone);
    }

    /** The raw {@code leios_cert} bytes, if present. <b>Returns a copy.</b> */
    @Override
    public Optional<byte[]> leiosCert() {
      return leiosCert.map(byte[]::clone);
    }
  }

  // Certifying RBs (those whose leios_cert is present), keyed by slot for range queries. A given
  // slot has at most one RB on the chain we follow, so slot is a sufficient key here.
  private final TreeMap<Long, CertifyingRb> certifying = new TreeMap<>();

  private final Deque<Undo> undoLog = new ArrayDeque<>();
  private final int maxRollbackDepth;
  private IndexPoint tip;

  public OnChainLeiosIndex() {
    this(DEFAULT_MAX_ROLLBACK_DEPTH);
  }

  public OnChainLeiosIndex(int maxRollbackDepth) {
    if (maxRollbackDepth < 1) {
      throw new IllegalArgumentException("maxRollbackDepth must be >= 1");
    }
    this.maxRollbackDepth = maxRollbackDepth;
  }

  // ================================ ingest ======================================================

  /**
   * Fold one block. A Dijkstra RB carrying a present {@code leios_cert} is recorded as a certifying
   * RB; any other block (Conway, or a Dijkstra RB with a null {@code leios_cert}) only advances the
   * tip. The tip always advances so a later {@link #rollbackTo} can find this block's point.
   */
  public synchronized void apply(IngestBlock block) {
    Objects.requireNonNull(block, "block");
    if (tip != null && block.point().compareTo(tip) <= 0) {
      throw new IllegalArgumentException(
          "non-monotonic apply: " + block.point() + " <= tip " + tip);
    }
    Undo undo = new Undo(tip);
    Optional<IngestBlock.RbLeios> leios = block.leios();
    if (leios.isPresent() && leios.get().leiosCert().isPresent()) {
      IngestBlock.RbLeios rb = leios.get();
      long slot = block.slot();
      CertifyingRb record =
          new CertifyingRb(slot, block.blockNo(), true, rb.leiosCert(), rb.perasCert().isPresent());
      CertifyingRb prev = certifying.put(slot, record);
      // The inverse op restores whatever was at this slot (normally nothing — the chain is linear).
      undo.add(() -> putOrRemove(slot, prev));
    }
    undoLog.addLast(undo);
    while (undoLog.size() > maxRollbackDepth) {
      undoLog.removeFirst();
    }
    tip = block.point();
  }

  // ================================ rollback ====================================================

  /** Roll back to {@code target} (which must be a previously applied point, within {@code k}). */
  public synchronized void rollbackTo(IndexPoint target) {
    Objects.requireNonNull(target, "target");
    while (tip != null && tip.compareTo(target) > 0 && !undoLog.isEmpty()) {
      Undo undo = undoLog.removeLast();
      undo.undoAll();
      tip = undo.previousTip;
    }
    if (!target.equals(tip)) {
      throw new IllegalArgumentException(
          "cannot roll back to " + target + " (tip now " + tip + ")");
    }
  }

  /** Roll the index all the way back to genesis (the empty pre-fold state). */
  public synchronized void rollbackToOrigin() {
    while (!undoLog.isEmpty()) {
      undoLog.removeLast().undoAll();
    }
    tip = null;
  }

  // ================================ queries =====================================================

  public synchronized Optional<IndexPoint> tip() {
    return Optional.ofNullable(tip);
  }

  /** Total certifying RBs currently retained (those whose {@code leios_cert} is present). */
  public synchronized int certifyingRbCount() {
    return certifying.size();
  }

  /**
   * The slots of every certifying RB in {@code [fromSlot, toSlot]} (inclusive), in ascending slot
   * order — the RBs whose body carries a present {@code leios_cert}. (Presence only; joining the
   * cert to a certified EB hash is deferred — TODO(plan §6 C.1).)
   */
  public synchronized List<Long> certifyingRbs(long fromSlot, long toSlot) {
    if (fromSlot > toSlot) {
      return List.of();
    }
    return new ArrayList<>(certifying.subMap(fromSlot, true, toSlot, true).keySet());
  }

  /**
   * The full certifying-RB record at {@code slot}, if that slot's RB carried a present {@code
   * leios_cert}; else empty.
   */
  public synchronized Optional<CertifyingRb> certifyingRbAt(long slot) {
    return Optional.ofNullable(certifying.get(slot));
  }

  /**
   * The raw {@code leios_cert} bytes at {@code slot}, if that slot's RB carried one. <b>Returns a
   * copy.</b> Deliberately raw — the cert is not parsed (TODO(plan §6 C.1)).
   */
  public synchronized Optional<byte[]> leiosCertAt(long slot) {
    CertifyingRb r = certifying.get(slot);
    return r == null ? Optional.empty() : r.leiosCert();
  }

  // ================================ internals ===================================================

  private void putOrRemove(long slot, CertifyingRb prev) {
    if (prev == null) {
      certifying.remove(slot);
    } else {
      certifying.put(slot, prev);
    }
  }

  /** A block's inverse-op journal + the tip to restore on rollback (mirrors LedgerProjection). */
  private static final class Undo {
    private final IndexPoint previousTip;
    private final Deque<Runnable> inverse = new ArrayDeque<>();

    Undo(IndexPoint previousTip) {
      this.previousTip = previousTip;
    }

    void add(Runnable r) {
      inverse.push(r);
    }

    void undoAll() {
      while (!inverse.isEmpty()) {
        inverse.pop().run();
      }
    }
  }
}
