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
package com.zw3rk.bean.ledger.conway;

import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The live NonMyopic fold for {@code DebugEpochState} (tag 8): the per-pool 100-weight likelihood
 * histories and the current reward pot, tracked across reward boundaries exactly as upstream's
 * {@code updateNonMyopic} does (cardano-ledger {@code a8202cd7f3} {@code
 * Shelley/LedgerState/PulsingReward.hs:311-330}).
 *
 * <p>Seeded once from the snapshot's {@code esNonMyopic} ({@link SnapshotLoader#rawEsNonMyopic}
 * via {@link NonMyopicLikelihoods#decodeItem}); every reward boundary with a computed update then
 * advances it with that update's {@link RewardsCalculator.Result#freshLikelihoods} and {@link
 * RewardsCalculator.Result#availableRewards}. A boundary with no computed update leaves it
 * untouched; serving tag 8 while unseeded is refused by the dispatcher (fail-closed: a fabricated
 * history is worse than none).
 *
 * <p>Pool identity is the 28-byte pool id. {@code byte[]} hashes by instance, so the fold
 * canonicalises one instance per pool id (hex) and routes every step through those instances —
 * otherwise {@link NonMyopicLikelihoods#updateHistories} would miss every cross-epoch lookup and
 * the 0.9 decay chain would silently restart each epoch. Pools absent from a boundary's fresh map
 * leave the fold (upstream's {@code VMap.mapWithKey} over the fresh map drops them too); a pool
 * that returns restarts from the zero history (upstream's {@code mempty}).
 */
public final class NonMyopicFold {

  private final Map<String, byte[]> ids = new LinkedHashMap<>();
  private Map<byte[], List<Float>> histories = new LinkedHashMap<>();
  private long rewardPot;
  private boolean seeded;

  /** The seed state: unseeded until {@link #seed} runs. */
  public boolean seeded() {
    return seeded;
  }

  /**
   * Seed from the snapshot's decoded {@code esNonMyopic}. Replaces any previous seed (a resume
   * re-seeds from its own point, never merges).
   */
  public void seed(NonMyopicLikelihoods.Decoded decoded) {
    ids.clear();
    Map<byte[], List<Float>> next = new LinkedHashMap<>();
    for (Map.Entry<byte[], List<Float>> e : decoded.likelihoods().entrySet()) {
      byte[] id = e.getKey().clone();
      ids.put(HexFormat.of().formatHex(id), id);
      next.put(id, new ArrayList<>(e.getValue()));
    }
    histories = next;
    rewardPot = decoded.rewardPot();
    seeded = true;
  }

  /**
   * Advance across one reward boundary: {@code fresh} is pool-id hex → 100 log-weights (the
   * update's {@code newLikelihoods}), {@code newPot} its spendable pot (the update's {@code
   * availableRewards} = upstream {@code rewR}). Throws when unseeded — advancing history that was
   * never seeded would fabricate the decay chain.
   */
  public void advance(Map<String, List<Float>> fresh, long newPot) {
    if (!seeded) {
      throw new IllegalStateException("NonMyopicFold advances only after seeding");
    }
    Map<byte[], List<Float>> aligned = new LinkedHashMap<>();
    for (Map.Entry<String, List<Float>> e : fresh.entrySet()) {
      byte[] id = ids.computeIfAbsent(e.getKey(), h -> HexFormat.of().parseHex(h));
      aligned.put(id, new ArrayList<>(e.getValue()));
    }
    histories = NonMyopicLikelihoods.updateHistories(histories, aligned);
    // Drop the canonical ids of pools that left the fold, so a returning pool restarts from
    // the zero history exactly as upstream's dropped VMap entry does.
    ids.keySet().retainAll(fresh.keySet());
    rewardPot = newPot;
  }

  /** The current reward pot ({@code rewardPotNM}). Valid only when {@link #seeded}. */
  public long rewardPot() {
    return rewardPot;
  }

  /**
   * The current per-pool histories (pool id → 100 weights). A deep copy: the caller may re-emit
   * but never alias the fold's live state.
   */
  public Map<byte[], List<Float>> histories() {
    Map<byte[], List<Float>> copy = new LinkedHashMap<>();
    for (Map.Entry<byte[], List<Float>> e : histories.entrySet()) {
      copy.put(e.getKey().clone(), new ArrayList<>(e.getValue()));
    }
    return copy;
  }
}
