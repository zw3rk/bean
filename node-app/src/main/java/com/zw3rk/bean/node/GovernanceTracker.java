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

import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.DelegationCerts;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.VoteDelegationState;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;

/**
 * A {@link BlockSink} that keeps the on-chain governance state current with the followed chain —
 * the first live-wiring step (increment 6a) of the live-pparams enactment milestone ({@code
 * lode/plan/conway-governance-pparam-enactment.md}). As each Conway block is applied it folds every
 * <em>valid</em> transaction's governance ({@link Governance#fromTxBody} → {@link GovState}) and
 * vote-delegation certificates ({@link DelegationCerts#fromTxBody} → {@link VoteDelegationState})
 * into the running state, so the (already unit-tested) RATIFY/ENACT engine has live inputs.
 *
 * <p>Only {@code is_valid = true} transactions are folded: a phase-2-failed transaction has its
 * collateral consumed but its body's effects — including any proposals/votes/certificates — are not
 * applied.
 *
 * <p><b>Mutable state behind a synchronization contract</b> (mirroring {@link
 * com.zw3rk.bean.node.localclient.SnapshotUtxo}): the follow loop applies blocks on one
 * thread; queries may read on others, so every method is {@code synchronized}. Application is
 * idempotent per chain point — a re-fetch/re-apply after a transient follow failure (the reconnect
 * path) must not double-table a proposal or double-record a vote.
 *
 * <p><b>Accumulation only (this increment).</b> Nothing yet consumes this state to change the
 * served pparams — that is the epoch-boundary trigger (increment 6e), which also needs the DRep
 * stake (from the UTxO), DRep-expiry + committee trackers, and the seed from the snapshot's {@code
 * ConwayGovState}. <b>Limitation:</b> {@link GovState}/{@link VoteDelegationState} are forward-only
 * immutable accumulators with no undo, so {@link #rollbackTo} cannot precisely revert a reorg; a
 * deep rollback needs re-derivation from a checkpoint. This is harmless while nothing serves from
 * the state, and must be addressed before increment 6e wires it to serving.
 */
public final class GovernanceTracker implements BlockSink {

  private GovState govState;
  private VoteDelegationState delegationState;
  private LedgerPoint currentPoint;

  /** Start from empty governance state (e.g. a fresh chain). */
  public GovernanceTracker() {
    this(GovState.EMPTY, VoteDelegationState.EMPTY);
  }

  /**
   * Seed from a snapshot's governance state (the resume case — increment 6b will populate these).
   */
  public GovernanceTracker(GovState govState, VoteDelegationState delegationState) {
    this.govState = govState;
    this.delegationState = delegationState;
  }

  @Override
  public synchronized void applyBlock(LedgerPoint point, byte[] rawBlock) {
    BlockView block = BlockView.decode(rawBlock);
    if (!block.isConway()) {
      return; // we follow only the Conway tip
    }
    // Idempotent per point: ignore a block at or before the point we've already folded.
    if (currentPoint != null && point.slot() <= currentPoint.slot()) {
      return;
    }
    ConwayBlockBody body = ConwayBlockBody.decode(block.bodySegments());
    for (ConwayBlockBody.BlockTransaction bt : body.transactions()) {
      if (bt.valid()) {
        applyTxBody(bt.bodyBytes());
      }
    }
    currentPoint = point;
  }

  /**
   * Fold one valid transaction body's governance (proposals + votes) and vote-delegation
   * certificates into the running state. Package-visible for unit testing without a full block.
   *
   * <p><b>Defensive:</b> a failure to decode the governance/delegation content of a single
   * transaction is caught and skipped — it must never propagate out and stall the follow loop. The
   * governance state feeds future enactment, not block validity, so a best-effort skip is safe and
   * far preferable to wedging the follower on one surprising transaction (cf. the non-canonical
   * integer that stalled the catch-up).
   */
  synchronized void applyTxBody(byte[] bodyBytes) {
    try {
      Governance.TxGovernance gov = Governance.fromTxBody(bodyBytes);
      if (!gov.isEmpty()) {
        govState = govState.applyTx(ConwayTx.txId(bodyBytes), gov);
      }
    } catch (RuntimeException e) {
      System.err.println("governance: skipping tx whose proposals/votes failed to decode: " + e);
    }
    try {
      DelegationCerts.TxDelegations delegations = DelegationCerts.fromTxBody(bodyBytes);
      if (!delegations.isEmpty()) {
        delegationState = delegationState.applyTx(delegations);
      }
    } catch (RuntimeException e) {
      System.err.println("governance: skipping tx whose delegation certs failed to decode: " + e);
    }
  }

  @Override
  public synchronized void rollbackTo(LedgerPoint point) {
    // No precise undo for the forward-only accumulators (see the class note). Track the point so a
    // subsequent re-apply of the rolled-back range is not skipped by the idempotency guard.
    if (point != null && (currentPoint == null || point.slot() < currentPoint.slot())) {
      currentPoint = point;
    }
  }

  /** The governance state (tabled proposals + votes) as of the last applied block. */
  public synchronized GovState govState() {
    return govState;
  }

  /** The vote-delegation state (staker → DRep, registered DReps) as of the last applied block. */
  public synchronized VoteDelegationState delegationState() {
    return delegationState;
  }
}
