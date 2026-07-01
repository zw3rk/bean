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
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.TxStakeCerts;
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
 * <p><b>Scope (this increment).</b> The engine seeds + folds + ticks + rolls back, and exposes the
 * live query surface (σ / pots / circulation / reward balances). At the epoch boundary it ticks
 * <em>without</em> a reward update ({@code tickEpoch(null)}): σ rotates and retired pools are
 * reaped live, but reward balances and pots stay at their seeded values until the reward-update
 * pass (which needs per-pool blocks-produced tracking, i.e. the block issuer) lands. That is the
 * only value that is "as-of-snapshot" rather than live; everything the fold touches (UTxO stake →
 * σ, delegations, pool registration/retirement, fees) is current. Thread-confined: like {@link
 * LedgerProjection} it runs on the single index-writer thread (or is externally synchronized).
 */
public final class LedgerAccountingProjection {

  private final LedgerState ledger;
  private final LongUnaryOperator epochOf; // absolute slot → epoch (boundary detection)
  private final long maxLovelaceSupply; // for circulation = maxLovelaceSupply − reserves
  private IndexPoint tip;

  /**
   * @param ledger a {@link LedgerState} already seeded from the bootstrap snapshot (or empty for a
   *     from-genesis fold that seeds at the Shelley boundary); journaling is enabled here
   * @param epochOf maps an absolute slot to its epoch (Byron-prefix aware on mainnet)
   * @param maxLovelaceSupply the network's max lovelace supply (circulation denominator)
   * @param maxRollbackDepth how many blocks the rollback journal retains (≥ the security param k)
   */
  public LedgerAccountingProjection(
      LedgerState ledger, LongUnaryOperator epochOf, long maxLovelaceSupply, int maxRollbackDepth) {
    this.ledger = Objects.requireNonNull(ledger, "ledger");
    this.epochOf = Objects.requireNonNull(epochOf, "epochOf");
    this.maxLovelaceSupply = maxLovelaceSupply;
    if (maxRollbackDepth < 1) {
      throw new IllegalArgumentException("maxRollbackDepth must be >= 1");
    }
    ledger.enableJournal(maxRollbackDepth);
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
      ledger.tickEpoch(null); // reward-update pass (needs blocks-per-pool) is a later increment
    }
    // 2) Fold the transactions: valid → apply + fees + stake certs; invalid → collateral only.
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
