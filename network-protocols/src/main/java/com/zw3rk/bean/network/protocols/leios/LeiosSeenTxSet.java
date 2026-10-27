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
 * seen (and validated) in Endorser Blocks, so the node can skip re-validating them when the same
 * transactions reappear in a later certified EB. Re-validating whole transaction sequences against
 * multiple divergent ledger states is the protocol's central cost; this set is the work-reuse
 * shortcut.
 *
 * <p><b>Mutable, confined</b>: mutable state is permitted only when it stays confined to one owner,
 * so this type is not thread-safe and callers must guard it externally. Pure, freeze-independent —
 * it keys on transaction hashes only.
 */
public final class LeiosSeenTxSet {

  /**
   * Default cap on tracked transaction hashes (T144): without a bound a long-lived node accumulates
   * every observed id forever. 64K 32-byte hashes keyed by buffer is on the order of a few MB —
   * enough to cover the EB overlap window the reuse set exists for.
   */
  public static final int MAX_SEEN_TXS = 65_536;

  /**
   * Insertion-ordered FIFO with drop-oldest eviction: the reuse set only needs recent EBs (an old
   * entry evicted here is simply re-validated on reappearance — a bounded extra cost, never a
   * correctness loss).
   */
  private final LinkedHashMap<ByteBuffer, Boolean> seen;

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
          protected boolean removeEldestEntry(Map.Entry<ByteBuffer, Boolean> eldest) {
            return size() > LeiosSeenTxSet.this.maxSeen;
          }
        };
  }

  /**
   * Record a transaction hash as seen; returns {@code true} if it was newly added. The binary
   * {@code byte[]} path (T145): no hex {@code String} is allocated on the hot probe path.
   */
  public boolean markSeen(byte[] txHash) {
    return seen.put(ByteBuffer.wrap(txHash.clone()), Boolean.TRUE) == null;
  }

  /**
   * Record a transaction hash as seen, borrowing the caller's buffer position (T145): reads the
   * remaining bytes without allocating a hex {@code String}. The bytes are copied; the buffer's
   * position is unchanged.
   */
  public boolean markSeen(ByteBuffer txHash) {
    ByteBuffer copy = ByteBuffer.allocate(txHash.remaining());
    copy.put(txHash.duplicate());
    copy.flip();
    return seen.put(copy, Boolean.TRUE) == null;
  }

  /** Mark every transaction an EB references as seen. */
  public void markAllSeen(EndorserBlock eb) {
    for (EndorserBlock.TxRef ref : eb.references()) {
      markSeen(ref.txHash());
    }
  }

  /**
   * Whether a transaction hash has already been seen (so its validation can be reused). The binary
   * {@code byte[]} path (T145): a {@link ByteBuffer#wrap} view, no hex {@code String}.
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
