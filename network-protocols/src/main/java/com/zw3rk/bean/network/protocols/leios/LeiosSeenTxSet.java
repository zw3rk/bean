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

import java.nio.ByteBuffer;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The Leios <b>reuse set</b> {@code S} (CIP-0164 §9; M8.2): the set of transaction hashes already
 * applied by a <b>committed</b> Endorser Block on the chain its owner follows, so the node can skip
 * re-applying them when the same transactions reappear in a later certified EB. Re-validating whole
 * transaction sequences against multiple divergent ledger states is the protocol's central cost;
 * this set is the work-reuse shortcut.
 *
 * <p><b>DC27 — tied to the chain, not to the hash alone.</b> A hash-only set that is marked as soon
 * as a transaction is applied loses that transaction when the apply is discarded: a speculative
 * apply that never commits, or one a rollback / fork switch abandons, leaves the hash behind, and a
 * later apply on the original base skips a transaction that base never received. So, like the live
 * fold's {@code LeiosEbReuseSet} (node-app), every mark carries the slot of the block whose commit
 * applied it, and the owner keeps the set on its chain:
 *
 * <ul>
 *   <li><b>marked only after the commit sticks</b> — {@link #markSeen(long, byte[])} / {@link
 *       #markAllSeen(long, EndorserBlock)} are the caller's commit step; {@code
 *       LeiosEbApplicator.applyEb} only reads the set;
 *   <li><b>rolled back with its chain</b> — {@link #rollbackTo(long)} drops every mark made above
 *       the rollback slot, so a re-apply on the original base applies those transactions again.
 * </ul>
 *
 * <p><b>Mutable, confined</b>: mutable state is permitted only when it stays confined to one owner,
 * so this type is not thread-safe and callers must guard it externally. One set describes one
 * chain; a speculative branch that is not the owner's chain must not mark it.
 */
public final class LeiosSeenTxSet {

  /**
   * Default cap on tracked transaction hashes (T144): without a bound a long-lived node accumulates
   * every observed id forever. 64K 32-byte hashes keyed by buffer is on the order of a few MB —
   * enough to cover the EB overlap window the reuse set exists for.
   */
  public static final int MAX_SEEN_TXS = 65_536;

  /**
   * Hash → the slot of the commit that applied it. Insertion-ordered FIFO with drop-oldest
   * eviction: the reuse set only needs recent EBs (an old entry evicted here is simply re-applied
   * on reappearance — a bounded extra cost on a chain that carries a re-reference, never a skip of
   * a transaction the base lacks).
   */
  private final LinkedHashMap<ByteBuffer, Long> seen;

  private final int maxSeen;

  /** A set tracking up to {@link #MAX_SEEN_TXS} transaction hashes. */
  public LeiosSeenTxSet() {
    this(MAX_SEEN_TXS);
  }

  /**
   * A set tracking up to {@code maxSeen} transaction hashes (tests pin a small bound); the oldest
   * entry is evicted past the cap.
   */
  public LeiosSeenTxSet(int maxSeen) {
    if (maxSeen < 1) {
      throw new IllegalArgumentException("maxSeen must be positive: " + maxSeen);
    }
    this.maxSeen = maxSeen;
    int capacity = Math.min(maxSeen, 1024) + 1;
    this.seen =
        new LinkedHashMap<>(capacity) {
          @Override
          protected boolean removeEldestEntry(Map.Entry<ByteBuffer, Long> eldest) {
            return size() > LeiosSeenTxSet.this.maxSeen;
          }
        };
  }

  /**
   * Record that the commit of the block at {@code slot} applied {@code txHash}; returns {@code
   * true} if it was newly added. A hash already marked keeps its earlier slot (the commit that
   * first applied it), so a rollback above that slot does not drop it. The binary {@code byte[]}
   * path (T145): no hex {@code String} is allocated on the hot probe path.
   */
  public boolean markSeen(long slot, byte[] txHash) {
    return seen.putIfAbsent(ByteBuffer.wrap(txHash.clone()), slot) == null;
  }

  /**
   * {@link #markSeen(long, byte[])} borrowing the caller's buffer position (T145): reads the
   * remaining bytes without allocating a hex {@code String}. The bytes are copied; the buffer's
   * position is unchanged.
   */
  public boolean markSeen(long slot, ByteBuffer txHash) {
    ByteBuffer copy = ByteBuffer.allocate(txHash.remaining());
    copy.put(txHash.duplicate());
    copy.flip();
    return seen.putIfAbsent(copy, slot) == null;
  }

  /**
   * Mark every transaction {@code eb} references as applied by the commit of the block at {@code
   * slot} — call once the state {@code LeiosEbApplicator.applyEb} returned for {@code eb} is
   * committed. A reference the apply skipped was already marked and keeps its earlier slot.
   */
  public void markAllSeen(long slot, EndorserBlock eb) {
    for (EndorserBlock.TxRef ref : eb.references()) {
      markSeen(slot, ref.txHash());
    }
  }

  /**
   * Undo every mark made above {@code slot}: the commits that made them belong to the part of the
   * chain a rollback (or fork switch) to {@code slot} abandons, so their transactions are no longer
   * applied and must be applied again if a later apply references them.
   */
  public void rollbackTo(long slot) {
    seen.values().removeIf(markedAt -> markedAt > slot);
  }

  /**
   * Whether a transaction hash has been applied by a committed EB on this chain (so it is not
   * applied again). The binary {@code byte[]} path (T145): a {@link ByteBuffer#wrap} view, no hex
   * {@code String}.
   */
  public boolean seen(byte[] txHash) {
    return seen.containsKey(ByteBuffer.wrap(txHash));
  }

  /**
   * Whether the remaining bytes of {@code txHash} have already been seen, without allocating a hex
   * {@code String} (T145). The buffer's position is unchanged.
   */
  public boolean seen(ByteBuffer txHash) {
    return seen.containsKey(txHash);
  }

  /** Number of distinct transaction hashes tracked (never above the cap). */
  public int size() {
    return seen.size();
  }
}
