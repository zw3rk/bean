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

import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.ledger.conway.PoolDistribution;
import com.zw3rk.bean.ledger.conway.PoolDistributionSource;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.network.protocols.era.Era;
import com.zw3rk.bean.storage.ImmutableDb;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.function.Supplier;

/**
 * The bean-native {@link MithrilChainObserver}: every answer is sourced from state bean already
 * maintains for its own consensus/forge duties, so a Mithril signer needs no cardano-node socket
 * (design phase S3, {@code lode/plan/bean-native-mithril.md} §3).
 *
 * <h2>Sourcing, field by field</h2>
 *
 * <ul>
 *   <li><b>{@link #currentEpoch}</b> — {@code stakeSource.currentEpoch()}, i.e. {@code
 *       LedgerStateTracker}/{@code LedgerState}'s own fold position (the same value {@link
 *       com.zw3rk.bean.ledger.conway.PoolDistributionSource#currentEpoch} already exposes to
 *       the header validator).
 *   <li><b>{@link #stakeDistribution}</b> — {@code stakeSource.poolDistributionForEpoch(epoch)},
 *       re-keyed from {@code byte[] poolId} to lowercase hex and narrowed to each pool's {@link
 *       PoolDistribution.PoolStake#totalStake} (absolute Lovelace — <em>not</em> the {@code
 *       numerator/denominator} relative-stake pair Praos leader election also carries; Mithril's
 *       {@code StakeDistribution} wire type is a flat {@code PoolId -> Stake} map, source-cited
 *       {@code lode/research/mithril/bean-native-signer.md} §7.1). This is <b>exactly</b> the
 *       {@code set} snapshot (for {@code epoch == currentEpoch}) or the {@code mark} snapshot (for
 *       {@code epoch == currentEpoch + 1}) that governs Praos leader election for that epoch — see
 *       {@link com.zw3rk.bean.ledger.conway.LedgerState#poolDistributionForEpoch}'s Javadoc
 *       for the exact mark/set/go wiring. No second stake pipeline is computed; the σ-equivalence
 *       test ({@code BeanMithrilChainObserverSigmaEquivalenceTest}) pins that this class's output
 *       and the σ source's output are the same numbers for the same epoch.
 *   <li><b>{@link #currentEra}</b> / <b>{@link #tip}</b> — passed through from the caller-supplied
 *       suppliers (bean's follower already tracks both; this class stays decoupled from any one
 *       wiring — e.g. {@code FullNodeMain}'s {@code ChainDb}/{@code NodeFollower} — so it is
 *       trivially unit-testable without constructing a whole running node).
 *   <li><b>{@link #beacon}'s {@code immutableFileNumber}</b> — see below.
 * </ul>
 *
 * <h2>The beacon's {@code immutableFileNumber} — the 10·k chunk size (#12 fix)</h2>
 *
 * Mithril's {@code CardanoDbBeacon.immutable_file_number} identifies a cardano-node {@code
 * ImmutableDB} chunk file. This class derives it from bean's settled-tip slot via the ImmutableDB
 * chunk geometry {@link ImmutableChunkInfo}: {@code
 * chunkInfo.chunkNoOfSlot(immutableDb.tipSlot())}.
 *
 * <p>The divisor is the <b>chunk size</b>, not the epoch length: ouroboros-consensus's hard-fork
 * combinator sets the <em>whole chain's</em> {@code ImmutableDB} chunk size from the <b>first</b>
 * era's {@code ChunkInfo} — {@code "We use the chunk info from the first era"}, {@code
 * Ouroboros/Consensus/HardFork/Combinator/Node/InitStorage.hs} — i.e. the Byron genesis {@code
 * 10*k}: <b>21600</b> for mainnet/preprod, <b>4320</b> for preview ({@link
 * ImmutableChunkInfo#forNetwork}), <em>even for a network with no real Byron blocks</em>. This
 * corrects an earlier proxy (#12) that divided by {@link EpochSchedule#byronSlotsPerEpoch} — which
 * is the chunk size only where a Byron prefix exists (mainnet/preprod, 21600) but is the
 * <em>epoch</em> length (86400) for the Byron-less nets (preview/leios), giving the wrong chunk
 * number there. S2 verified the fix empirically: a real preview trio {@code 27201.chunk} holds slot
 * {@code 117508327}, and {@code 117508327 / 4320 = 27201}. The residual precision gap S2 fully
 * closes (byte-exact chunk identity, {@code .primary}/{@code .secondary} numbering, the
 * closed-vs-open boundary) is {@link MithrilImmutableDigester}'s job; this field is now the correct
 * chunk number containing the settled tip, which is what a {@code CardanoDbBeacon} names.
 *
 * <p>The slot fed into that division is deliberately {@link ImmutableDb#tipSlot()} — bean's own
 * settled (deeper-than-{@code k}, never-rolled-back) frontier — rather than the live/volatile chain
 * tip, because "immutable" is precisely what a cardano-node {@code ImmutableDB} (and bean's own
 * {@link ImmutableDb}) already means: content that will never reorg.
 */
public final class BeanMithrilChainObserver implements MithrilChainObserver {

  private final PoolDistributionSource stakeSource;
  private final ImmutableDb immutableDb;
  private final long networkMagic;
  private final ImmutableChunkInfo chunkInfo;
  private final Supplier<Era> eraSupplier;
  private final Supplier<Optional<Tip>> tipSupplier;

  /**
   * @param stakeSource the σ source to reuse verbatim (never recompute) — in the live node, {@code
   *     LedgerStateTracker}, which already implements {@link PoolDistributionSource} for Praos
   *     leader election.
   * @param immutableDb bean's settled-block store, whose {@link ImmutableDb#tipSlot()} anchors the
   *     beacon's {@code immutableFileNumber} proxy (see class Javadoc).
   * @param networkMagic the Cardano network magic — drives both the beacon's {@code network} name
   *     ({@link EpochSchedule#networkName}) and its ImmutableDB chunk geometry ({@link
   *     ImmutableChunkInfo#forNetwork}), so the two can never disagree.
   * @param eraSupplier the node's current era (e.g. {@code () -> currentEra} off the follower).
   * @param tipSupplier the node's current chain tip, empty at genesis.
   */
  public BeanMithrilChainObserver(
      PoolDistributionSource stakeSource,
      ImmutableDb immutableDb,
      long networkMagic,
      Supplier<Era> eraSupplier,
      Supplier<Optional<Tip>> tipSupplier) {
    this.stakeSource = stakeSource;
    this.immutableDb = immutableDb;
    this.networkMagic = networkMagic;
    // The ImmutableDB chunk geometry (S2) — the divisor for immutableFileNumber. networkName maps
    // every magic to preprod/mainnet/preview, all three of which ImmutableChunkInfo.forNetwork
    // knows,
    // so this never throws for a live magic (leios/magic-164 falls back to preview like forMagic).
    this.chunkInfo = ImmutableChunkInfo.forNetwork(EpochSchedule.networkName(networkMagic));
    this.eraSupplier = eraSupplier;
    this.tipSupplier = tipSupplier;
  }

  @Override
  public long currentEpoch() {
    return stakeSource.currentEpoch();
  }

  @Override
  public MithrilBeacon beacon() {
    long epoch = currentEpoch();
    if (epoch < 0) {
      throw new MithrilChainObserverException(
          "no epoch known yet — the ledger has not been seeded (pre-genesis)");
    }
    return new MithrilBeacon(EpochSchedule.networkName(networkMagic), epoch, immutableFileNumber());
  }

  @Override
  public Era currentEra() {
    return eraSupplier.get();
  }

  @Override
  public Optional<Tip> tip() {
    return tipSupplier.get();
  }

  @Override
  public Map<String, Long> stakeDistribution(long epoch) {
    PoolDistribution pd =
        stakeSource
            .poolDistributionForEpoch(epoch)
            .orElseThrow(
                () ->
                    new MithrilChainObserverException(
                        "no stake distribution available for epoch "
                            + epoch
                            + " (current epoch is "
                            + stakeSource.currentEpoch()
                            + "; only the current epoch's `set` and current+1's `mark` snapshot"
                            + " are available)"));
    HexFormat hex = HexFormat.of();
    Map<String, Long> byPool = new LinkedHashMap<>();
    for (PoolDistribution.PoolStake pool : pd.pools()) {
      byPool.put(hex.formatHex(pool.poolId()), pool.totalStake());
    }
    return Map.copyOf(byPool);
  }

  /**
   * The chunk number containing bean's settled-immutable tip slot — see the class Javadoc's S3-OQ-1
   * for exactly what this does and does not prove.
   */
  private long immutableFileNumber() {
    OptionalLong tipSlot = immutableDb.tipSlot();
    if (tipSlot.isEmpty()) {
      throw new MithrilChainObserverException(
          "no immutable-settled frontier yet — the store holds no blocks (pre-genesis)");
    }
    return chunkInfo.chunkNoOfSlot(tipSlot.getAsLong());
  }
}
