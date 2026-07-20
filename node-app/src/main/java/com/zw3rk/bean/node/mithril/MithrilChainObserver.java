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
package com.zw3rk.bean.node.mithril;

import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.network.protocols.era.Era;
import java.util.Map;
import java.util.Optional;

/**
 * bean's answer to the stock Mithril signer's {@code ChainObserver} trait (design phase S3, {@code
 * lode/plan/bean-native-mithril.md} §3 + §7.1; source-cited digest {@code
 * lode/research/mithril/bean-native-signer.md}). The stock signer's {@code ChainObserver} asks its
 * cardano-node (via {@code cardano-cli} or N2C LocalStateQuery) for the current epoch, chain point,
 * era, KES period, stake distribution, and era-marker datums
 * (`internal/cardano-node/mithril-cardano-node-chain/src/chain_observer/interface.rs`). bean
 * needs no external node for any of this — it answers from its own ledger/store, reusing the
 * exact machinery that already drives Praos leader election, never a second, forked computation
 * (the owner's reuse directive; the {@link #stakeDistribution} σ-equivalence gate in
 * {@code BeanMithrilChainObserverSigmaEquivalenceTest} pins this).
 *
 * <p><b>Not implemented here:</b> {@code get_current_kes_period} (trivial once wired —
 * {@code tipSlot / slotsPerKESPeriod} off the genesis params bean already has, no new source) and
 * {@code get_current_datums} (the Mithril era-marker read, OQ-5 — deferred; this observer only
 * covers the four queries {@code lode/plan/bean-native-mithril.md} §S3 scopes: epoch, beacon, era,
 * tip, stake distribution).
 */
public interface MithrilChainObserver {

  /**
   * The node's current epoch (bean's ledger-fold position — {@link
   * com.zw3rk.bean.ledger.conway.PoolDistributionSource#currentEpoch}), or a negative
   * sentinel if no chain has been followed yet (mirrors {@code LedgerState#currentEpoch}'s {@code
   * -1}-when-unseeded contract — never {@code null}, never a thrown exception, so a caller can
   * cheaply check readiness before calling {@link #beacon()} / {@link #stakeDistribution}).
   */
  long currentEpoch();

  /**
   * The current Mithril {@code CardanoDbBeacon} + network name.
   *
   * @throws MithrilChainObserverException if the epoch or the immutable-settled frontier is not
   *     yet known (pre-genesis / unseeded).
   */
  MithrilBeacon beacon();

  /** The Cardano ledger era bean's follower is currently in (Conway, Dijkstra, …). */
  Era currentEra();

  /**
   * The node's current chain tip ({@code get_current_chain_point}), or {@link Optional#empty()} at
   * genesis (no block followed yet) — the same empty-at-genesis convention {@link
   * com.zw3rk.bean.node.localclient.NodeQueryState#tip()} already uses, deliberately kept
   * consistent rather than throwing (a fresh/unsynced node is a normal, not exceptional, state).
   */
  Optional<Tip> tip();

  /**
   * The per-pool stake distribution ({@code get_current_stake_distribution}) governing Mithril STM
   * lottery eligibility for {@code epoch} — {@code hex(poolId) -> stake in Lovelace}. This is
   * <b>exactly</b> the {@code set}/{@code mark} snapshot cardano-ledger's {@code nesPd} aggregates
   * for Praos leader election ({@link
   * com.zw3rk.bean.ledger.conway.PoolDistributionSource#poolDistributionForEpoch}) — the same
   * numbers, re-keyed to hex and stripped to the total-stake field Mithril's {@code StakeDistribution}
   * wants; never a second/independent stake computation. See {@code BeanMithrilChainObserver}'s
   * class Javadoc for exactly which snapshot ({@code set} vs {@code mark}) answers which epoch.
   *
   * @throws MithrilChainObserverException if {@code epoch} is outside the (at most two) epochs this
   *     observer can currently answer — pre-genesis, rolled-back-into, or too far in the future.
   */
  Map<String, Long> stakeDistribution(long epoch);
}
