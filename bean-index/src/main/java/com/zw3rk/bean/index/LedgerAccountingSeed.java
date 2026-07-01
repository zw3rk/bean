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
package com.zw3rk.bean.index;

import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.SnapshotGovStateLoader;
import com.zw3rk.bean.ledger.conway.SnapshotLoader;
import java.util.HashMap;
import java.util.Map;

/**
 * Seeds a {@link LedgerState} for the accounting projection from a Conway ledger-state snapshot's
 * {@code state} bytes — the same recipe the node's {@code FullNodeMain} uses to seed its live
 * tracker (reuse, per rule 3), but the bean-index variant seeds the per-credential UTxO stake
 * directly from the snapshot's {@code utxosStakeDistr} ({@link
 * LedgerState#seedIncrementalStakeByCredential}) rather than replaying the whole UTxO — the index
 * already holds the UTxO for its own routes.
 *
 * <p>Essential fields (snapshots, pool params/VRF, pots, reward params, block counts, rewards,
 * delegations, incremental stake) are seeded directly; N2C-only extras (current pool params,
 * relays, raw wire, per-credential deposits, tabled gov-action deposit returns) are best-effort — a
 * decode hiccup degrades that one facet, never the whole accounting state.
 */
public final class LedgerAccountingSeed {

  private LedgerAccountingSeed() {}

  /**
   * Seed {@code ls} from the snapshot {@code state} bytes. Throws only on a genuinely unusable
   * snapshot.
   */
  public static void seedFromSnapshotState(LedgerState ls, byte[] state) {
    long epoch = SnapshotLoader.loadEpoch(state);
    ls.seedSnapshots(
        SnapshotLoader.loadStakeSnapshot(state, 0),
        SnapshotLoader.loadStakeSnapshot(state, 1),
        SnapshotLoader.loadStakeSnapshot(state, 2),
        epoch);
    ls.seedPoolVrf(SnapshotLoader.loadPoolDistr(state));
    ls.seedPoolVrfKeys(SnapshotLoader.loadStakePoolVrfKeys(state));
    ls.seedPoolParams(SnapshotLoader.loadPoolParameters(state, 2)); // the go snapshot (reward calc)
    ls.seedPots(SnapshotLoader.loadPots(state));
    ls.seedRewardParams(SnapshotLoader.loadRewardParams(state));
    ls.seedBlocksPrevEpoch(SnapshotLoader.loadBlocks(state, true));
    ls.seedBlocksThisEpoch(SnapshotLoader.loadBlocks(state, false));

    Map<Credential, Long> rewards = new HashMap<>();
    Map<Credential, byte[]> delegations = new HashMap<>();
    SnapshotLoader.loadAccounts(state)
        .forEach(
            (cred, account) -> {
              rewards.put(cred, account.rewards());
              if (account.poolDelegation() != null) {
                delegations.put(cred, account.poolDelegation());
              }
            });
    ls.seedRewards(rewards);
    ls.seedDelegations(delegations);
    ls.seedIncrementalStakeByCredential(SnapshotLoader.loadIncrementalStakeCredMap(state));

    // N2C-only / best-effort extras — degrade one facet, never the whole accounting state.
    best(() -> ls.seedCurrentPoolParams(SnapshotLoader.loadCurrentPoolParameters(state)));
    best(() -> ls.seedPoolRelays(SnapshotLoader.loadStakePoolParams(state)));
    best(() -> ls.seedStakeDeposits(SnapshotLoader.loadAccountDeposits(state)));
    best(
        () -> {
          var gov = SnapshotGovStateLoader.decode(SnapshotLoader.rawConwayGovState(state));
          ls.seedProposalDeposits(gov.govState().tabledProposals(), gov.expiresAfter());
          ls.seedGovActionLifetime(
              SnapshotLoader.loadGovActionLifetime(SnapshotLoader.rawProtocolParams(state)));
        });
  }

  /** The optimal-pool-count (k / nOpt) for saturation, from the snapshot's reward params. */
  public static long optimalPoolCount(byte[] state) {
    return SnapshotLoader.loadRewardParams(state).nOpt();
  }

  private static void best(Runnable r) {
    try {
      r.run();
    } catch (RuntimeException e) {
      System.err.println("[bean-index] accounting seed (best-effort) skipped a facet: " + e);
    }
  }
}
