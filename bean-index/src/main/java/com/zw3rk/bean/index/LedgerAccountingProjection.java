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

import com.zw3rk.bean.ledger.conway.ConwayBlockBody.BlockTransaction;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.PoolDistribution;
import com.zw3rk.bean.ledger.conway.Pots;
import com.zw3rk.bean.ledger.conway.RewardsCalculator;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.TxStakeCerts;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.function.LongUnaryOperator;

/**
 * The Tier-2.5 <b>ledger-accounting</b> projection — the reward / stake-distribution (σ) / pots
 * state an explorer needs beyond the UTxO/cert history, which the epoch-boundary reward rules
 * produce. It drives {@code ledger-conway}'s {@link LedgerState} (the validating node's byte-exact
 * engine — we <em>reuse</em> it, per rule 3) as it folds the same blocks the index does, seeded
 * from a Conway snapshot: {@link LedgerState#applyTransaction}/{@link LedgerState#applyStakeCerts}
 * per tx, {@link LedgerState#accrueFees} per block, and {@link LedgerState#tickEpoch} at each epoch
 * boundary (detected from the block slot via {@code epochOf}). It mirrors the node's {@code
 * LedgerStateTracker} fold loop, but lives in {@code bean-index} (which cannot depend on {@code
 * node-app}).
 *
 * <p><b>Rollback</b> is delegated to {@link LedgerState}'s own bounded inverse-op journal ({@link
 * LedgerState#enableJournal}, {@code beginBlock}/{@code commitBlock}, {@link
 * LedgerState#rollbackTo}) — no separate journal here. Each block (including any epoch tick it
 * crosses) is bracketed, so a reorg undoes the tick too.
 *
 * <p>Two boundary modes (constructor-selected): plain <b>σ-rotation</b> ({@code tickEpoch(null)} —
 * snapshots rotate + retired pools reap, reward balances/pots stay at seed) and <b>reward
 * evolution</b> (the reward update is computed from the per-pool blocks produced — via {@link
 * LedgerState#recordBlock} on each folded block's issuer — and applied, so reward balances +
 * treasury/reserves evolve exactly like the node). Per-epoch snapshot <em>retention</em> for the
 * historical pages is a follow-up. Thread-confined: like {@link LedgerProjection} it runs on the
 * single index-writer thread (or is externally synchronized).
 */
public final class LedgerAccountingProjection {

  private static final java.util.HexFormat HEX = java.util.HexFormat.of();

  private final LedgerState ledger;
  private final LongUnaryOperator epochOf; // absolute slot → epoch (boundary detection)
  private final long maxLovelaceSupply; // for circulation = maxLovelaceSupply − reserves
  private final long slotCoeffInverse; // 1/f for the reward calc (0 ⇒ reward evolution disabled)
  private final long epochLength; // slots per epoch, for the reward calc
  private final boolean rewardEvolution; // tick with a computed reward update vs a plain σ rotation
  private LedgerAccountingHistory
      history; // nullable — per-epoch retention for the historical pages
  private IndexPoint tip;

  /**
   * σ-rotation only: at the epoch boundary the stake snapshots rotate and retired pools are reaped,
   * but reward balances + pots stay at their seeded values (no reward update). Use when the
   * blocks-produced-per-pool input (the block issuer) or the reward-calc constants are not
   * available.
   *
   * @param ledger a {@link LedgerState} already seeded from the bootstrap snapshot; journaling is
   *     enabled here
   * @param epochOf maps an absolute slot to its epoch (Byron-prefix aware on mainnet)
   * @param maxLovelaceSupply the network's max lovelace supply (circulation denominator)
   * @param maxRollbackDepth how many blocks the rollback journal retains (≥ the security param k)
   */
  public LedgerAccountingProjection(
      LedgerState ledger, LongUnaryOperator epochOf, long maxLovelaceSupply, int maxRollbackDepth) {
    this(ledger, epochOf, maxLovelaceSupply, maxRollbackDepth, 0, 0);
  }

  /**
   * Reward-evolution mode: at each epoch boundary the reward update is computed (from the per-pool
   * blocks produced — {@link LedgerState#recordBlock} per folded block via the block issuer — the
   * go snapshot, the pots and the reward params) and applied, so reward balances +
   * treasury/reserves evolve exactly like the node's boundary. Enabled when {@code slotCoeffInverse
   * > 0}.
   *
   * @param slotCoeffInverse {@code 1/f} (the active-slot-coefficient inverse; {@code 20} on
   *     Cardano)
   * @param epochLength slots per epoch (86400 testnet / 432000 mainnet Shelley)
   */
  public LedgerAccountingProjection(
      LedgerState ledger,
      LongUnaryOperator epochOf,
      long maxLovelaceSupply,
      int maxRollbackDepth,
      long slotCoeffInverse,
      long epochLength) {
    this.ledger = Objects.requireNonNull(ledger, "ledger");
    this.epochOf = Objects.requireNonNull(epochOf, "epochOf");
    this.maxLovelaceSupply = maxLovelaceSupply;
    this.slotCoeffInverse = slotCoeffInverse;
    this.epochLength = epochLength;
    this.rewardEvolution = slotCoeffInverse > 0 && epochLength > 0;
    if (maxRollbackDepth < 1) {
      throw new IllegalArgumentException("maxRollbackDepth must be >= 1");
    }
    ledger.enableJournal(maxRollbackDepth);
  }

  /**
   * Retain a per-epoch {@link EpochHistory} snapshot in {@code store} at every epoch boundary this
   * projection crosses, so the cardanoscan historical pages serve real past-epoch data. Off by
   * default (no retention). Returns {@code this} for wiring convenience.
   *
   * <p>Safe to install once at wiring time; the projection captures on the ingest-writer thread and
   * the store is concurrent-read-safe. See {@link EpochHistory}/{@link LedgerAccountingHistory} for
   * why already-retained (settled) epochs need no rollback awareness.
   */
  public LedgerAccountingProjection retainHistoryIn(LedgerAccountingHistory store) {
    this.history = Objects.requireNonNull(store, "store");
    return this;
  }

  /** The per-epoch retention store, if one is installed. */
  public Optional<LedgerAccountingHistory> history() {
    return Optional.ofNullable(history);
  }

  /**
   * Fold one block: cross any epoch boundary first (freezing σ into the new snapshot), then apply
   * the block's transactions to the ledger. Bracketed by {@code beginBlock}/{@code commitBlock} so
   * the whole block — tick included — is a single rollback unit.
   */
  public void apply(IngestBlock block) {
    if (tip != null && block.point().compareTo(tip) <= 0) {
      throw new IllegalArgumentException(
          "non-monotonic block " + block.point() + " at or before tip " + tip);
    }
    ledger.beginBlock(new LedgerPoint(block.slot(), block.point().hash()));
    // 1) Tick every epoch boundary crossed since the last block, BEFORE folding this block's txs
    //    (matching the node's LedgerStateTracker.advanceEpochTo). Only when the ledger is seeded
    //    (currentEpoch ≥ 0) — an unseeded ledger has no snapshots to rotate.
    long targetEpoch = epochOf.applyAsLong(block.slot());
    while (ledger.currentEpoch() >= 0 && ledger.currentEpoch() < targetEpoch) {
      // Compute the boundary's reward update once, capture the just-completed epoch's snapshot from
      // the pre-tick state (its set distribution, nesBcur block counts and pots — none of which
      // survive the tick), then apply the very same update. Last-write-wins keying by epoch makes a
      // re-crossing after a rollback self-correcting (see EpochHistory / LedgerAccountingHistory).
      RewardsCalculator.Result update = rewardUpdate();
      captureCompletedEpoch(ledger.currentEpoch(), update);
      ledger.tickEpoch(update);
    }
    // 2) Count this block for its producer pool (the reward-calc input), after any boundary tick.
    if (block.hasIssuer()) {
      ledger.recordBlock(HEX.formatHex(block.issuerPoolId()));
    }
    // 3) Fold the transactions: valid → apply + fees + stake certs; invalid → collateral only.
    for (BlockTransaction btx : block.transactions()) {
      if (btx.valid()) {
        ledger.applyTransaction(btx.tx());
        ledger.accrueFees(btx.tx().fee());
        byte[] body = btx.bodyBytes();
        if (body != null && body.length > 0) {
          TxStakeCerts certs = StakeDelegationCerts.fromTxBody(body);
          if (!certs.isEmpty()) {
            ledger.applyStakeCerts(certs);
          }
        }
      } else {
        ledger.applyInvalidTransactionCollateral(btx.tx());
      }
    }
    ledger.commitBlock();
    tip = block.point();
  }

  /**
   * The reward update to apply at an epoch boundary: computed from the current state in
   * reward-evolution mode (so reward balances + pots evolve), or {@code null} for a plain σ
   * rotation.
   */
  private RewardsCalculator.Result rewardUpdate() {
    if (!rewardEvolution) {
      return null;
    }
    return ledger
        .computeRewardUpdate(slotCoeffInverse, epochLength, maxLovelaceSupply)
        .orElse(null);
  }

  /**
   * Retain a snapshot of the epoch that just completed, read from the ledger's <em>pre-tick</em>
   * state: the {@code set} distribution ({@link LedgerState#poolDistributionForEpoch} for the
   * current epoch), the in-progress block counts ({@code nesBcur}), the pots, and this boundary's
   * reward update ({@code update}). A no-op unless a history store is installed. Skipped (not
   * retained) if the pots are not seeded — unreachable for a snapshot-seeded projection, where pots
   * are always seeded alongside the snapshots.
   */
  private void captureCompletedEpoch(long epoch, RewardsCalculator.Result update) {
    if (history == null) {
      return;
    }
    Optional<Pots> pots = ledger.pots();
    if (pots.isEmpty()) {
      return; // no pots ⇒ cannot form a complete epoch snapshot (not a real snapshot-seeded config)
    }
    PoolDistribution dist = ledger.poolDistributionForEpoch(epoch).orElse(null);
    long totalActiveStake = dist == null ? 0L : dist.totalActiveStake();
    int poolCount = dist == null ? 0 : dist.pools().size();
    Map<String, Long> activeStakePerPool = new HashMap<>();
    if (dist != null) {
      for (PoolDistribution.PoolStake ps : dist.pools()) {
        activeStakePerPool.merge(HEX.formatHex(ps.poolId()), ps.totalStake(), Long::sum);
      }
    }
    long rewardsPaid = update == null ? 0L : update.effectiveRewards();
    Map<Credential, Long> rewardDeltas = update == null ? Map.of() : update.rewards();
    EpochHistory snapshot =
        new EpochHistory(
            epoch,
            pots.get(),
            totalActiveStake,
            poolCount,
            rewardsPaid,
            activeStakePerPool,
            ledger.blocksThisEpoch());
    history.record(snapshot, rewardDeltas);
  }

  /** Roll the ledger back to {@code target} (undoing every block newer than it, tick included). */
  public void rollbackTo(IndexPoint target) {
    ledger.rollbackTo(new LedgerPoint(target.slot(), target.hash()));
    tip = target;
  }

  // ---- query surface (delegates to the reused engine) ----------------------------------------

  /** The projection tip (the point of the last folded block), or empty before any block. */
  public Optional<IndexPoint> tip() {
    return Optional.ofNullable(tip);
  }

  /** The current epoch the ledger is in ({@code -1} until seeded). */
  public long currentEpoch() {
    return ledger.currentEpoch();
  }

  /**
   * The stake distribution (σ) for {@code epoch}: {@code set} for the current epoch, {@code mark}
   * for +1.
   */
  public Optional<PoolDistribution> poolDistributionForEpoch(long epoch) {
    return ledger.poolDistributionForEpoch(epoch);
  }

  /** The pots (treasury / reserves / fees), or empty until seeded. */
  public Optional<Pots> pots() {
    return ledger.pots();
  }

  /**
   * Circulating supply = {@code maxLovelaceSupply − reserves}, or empty until the pots are seeded.
   */
  public OptionalLong circulation() {
    return ledger.circulation(maxLovelaceSupply).map(OptionalLong::of).orElse(OptionalLong.empty());
  }

  /** The reward-account balance of a stake credential. */
  public long rewardBalanceOf(Credential stakeCredential) {
    return ledger.rewardBalanceOf(stakeCredential);
  }

  /** The live UTxO stake of a credential (the incremental-stake sum). */
  public long utxoStakeOf(Credential stakeCredential) {
    return ledger.utxoStakeOf(stakeCredential);
  }

  /** The underlying engine, for the reshapers that read a wider query surface directly. */
  public LedgerState ledger() {
    return ledger;
  }
}
