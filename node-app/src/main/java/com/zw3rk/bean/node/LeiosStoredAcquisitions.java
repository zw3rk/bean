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
package com.zw3rk.bean.node;

import com.zw3rk.bean.network.mux.NodeFatal;
import com.zw3rk.bean.node.leios.LeiosRestartReemit;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.EbTxStore;
import com.zw3rk.bean.storage.ImmutableDb.StoredBlock;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.function.LongPredicate;

/**
 * BF-6: the {@link LeiosRestartReemit.Source} over the local chain and the durable EB closure
 * store. Walks back from the chain tip while the block's vote window can still be open, and yields
 * each announcing RB whose closure (keyed by announce slot and EB hash) is stored. The store's own
 * BF-3 re-hash runs on the read; {@link LeiosRestartReemit} re-hashes again before it re-emits.
 */
final class LeiosStoredAcquisitions implements LeiosRestartReemit.Source {

  private static final System.Logger LOG =
      System.getLogger(LeiosStoredAcquisitions.class.getName());

  /** Hard bound on the walk; the open-window stop ends it after a handful of blocks. */
  static final int MAX_BLOCKS = 2160;

  private final ChainDb chainDb;
  private final EbTxStore store;

  LeiosStoredAcquisitions(ChainDb chainDb, EbTxStore store) {
    this.chainDb = Objects.requireNonNull(chainDb, "chainDb");
    this.store = Objects.requireNonNull(store, "store");
  }

  /**
   * The lazy-path lookup over {@code store}: the lock-free in-memory index answers a miss, so only
   * an EB that is actually stored costs a positional read (on the store's reader threads).
   */
  static LeiosRestartReemit.ClosureLookup lookup(EbTxStore store) {
    Objects.requireNonNull(store, "store");
    return (slot, ebHash) ->
        store.contains(slot, ebHash) ? store.get(slot, ebHash) : Optional.empty();
  }

  @Override
  public List<LeiosRestartReemit.StoredAcquisition> scan(LongPredicate stillOpen) {
    List<LeiosRestartReemit.StoredAcquisition> found = new ArrayList<>();
    StoredBlock block = chainDb.tip().orElse(null);
    for (int seen = 0; block != null && seen < MAX_BLOCKS; seen++) {
      if (!stillOpen.test(block.slotNo())) {
        break; // this window and every older one is closed
      }
      storedAcquisition(block).ifPresent(found::add);
      if (block.blockNo() <= 0) {
        break;
      }
      block = chainDb.atNumber(block.blockNo() - 1).orElse(null);
    }
    return found;
  }

  private Optional<LeiosRestartReemit.StoredAcquisition> storedAcquisition(StoredBlock block) {
    Optional<byte[]> eb;
    try {
      eb = LeiosAnnouncementBlockSink.announcedEb(block.body());
    } catch (RuntimeException undecodable) {
      return Optional.empty(); // the adoption observer already reported it when it was adopted
    }
    if (eb.isEmpty()) {
      return Optional.empty();
    }
    try {
      return store
          .get(block.slotNo(), eb.get())
          .filter(txs -> !txs.isEmpty())
          .map(
              txs ->
                  new LeiosRestartReemit.StoredAcquisition(
                      block.hash(), block.slotNo(), eb.get(), txs));
    } catch (RuntimeException readFailed) {
      NodeFatal.failIfNodeWide("BF-6 stored closure read", readFailed);
      LOG.log(
          System.Logger.Level.WARNING,
          "🗳 BF-6 stored closure read failed at slot " + block.slotNo() + ": " + readFailed);
      return Optional.empty();
    }
  }
}
