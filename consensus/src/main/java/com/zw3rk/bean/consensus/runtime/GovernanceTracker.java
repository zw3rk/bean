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
package com.zw3rk.bean.consensus.runtime;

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
 * <p><b>Mutable state behind a synchronization contract</b> (mirroring the live UTxO state): the
 * follow loop applies blocks on one thread; queries may read on others, so every method is {@code
 * synchronized}. Application is idempotent per chain point — a re-fetch/re-apply after a transient
 * follow failure (the reconnect path) must not double-table a proposal or double-record a vote.
 *
 * <p><b>Precise rollback (Stage B2).</b> {@link GovState}/{@link VoteDelegationState} are immutable
 * values, so a per-block checkpoint is just a pair of references — cheap. We keep a bounded history
 * (the last {@code maxHistory} blocks, ≥ {@code k}) of {@code (point → state-after)} checkpoints; a
 * reorg's {@link #rollbackTo} restores the exact checkpoint at (or just before) the common
 * ancestor, so a reorg reverts governance state precisely — the gap that previously blocked serving
 * from this state across a reorg (plan {@code lode/plan/chain-selection-multi-peer.md} §B2). A
 * rollback below the bounded history (a &gt; {@code k} reorg, which the {@code ChainDb}/{@code
 * ReorgCoordinator} already refuse) restores the seed state. The DRep-stake / committee inputs to
 * enactment come from elsewhere; this tracker owns only the governance + vote-delegation
 * accumulators.
 */
public final class GovernanceTracker implements BlockSink {

  /**
   * Reorgs never exceed {@code k} (2160); a history this deep always covers a coordinated reorg.
   */
  private static final int DEFAULT_HISTORY_DEPTH = 2160;

  /** One block's worth of state, retained so a reorg can restore it exactly (immutable refs). */
  private record Checkpoint(LedgerPoint point, GovState govState, VoteDelegationState delegation) {}

  private final GovState seedGovState;
  private final VoteDelegationState seedDelegationState;
  private final int maxHistory;
  private final java.util.Deque<Checkpoint> history = new java.util.ArrayDeque<>();

  /**
   * task #27 — every transaction whose governance/delegation certs {@link #applyBlock}/{@link
   * #applyTxBody} failed to decode and skipped. Each drop is a <b>permanent</b> hole: the block
   * still commits, {@code currentPoint} advances past it, and it is never revisited — so {@link
   * #govState()}/{@link #delegationState()} (and every {@link #commitCheckpoint} taken afterward)
   * silently serve a plausible-but-incomplete view from that point on. A single stderr line at the
   * failure site scrolls away; this counter (and {@link #lastDropReason()}) is the one place that
   * fact survives, so any caller — a health check, a diagnostic, a human — can ask "has this
   * tracker's view ever been degraded?" instead of just trusting a clean-looking {@link GovState}.
   * Deliberately NOT rolled back on reorg (mirrors {@code SigmaFoldCensus}, the sibling fix for the
   * identical swallow shape in {@code LedgerStateTracker}): a decode failure is evidence of a bug in
   * this tracker's own decode path, which stays true even if the specific block that triggered it is
   * later rolled back.
   */
  private final java.util.concurrent.atomic.AtomicLong droppedTxCount =
      new java.util.concurrent.atomic.AtomicLong();

  /** The most recently dropped transaction's cause ({@code ""} while {@link #droppedTxCount} is 0). */
  private volatile String lastDropReason = "";

  /**
   * Maps a block's slot to its epoch ({@code gasProposedIn}) so a followed-block proposal is
   * recorded with the byte-exact {@code GovActionState} meta. {@code null} disables meta capture
   * (the legacy fold; post-snapshot proposals then stay out of the {@code GetProposals} reply, as
   * before).
   */
  private final java.util.function.LongUnaryOperator slotToEpoch;

  /**
   * Supplies the <em>currently-enacted</em> {@code govActionLifetime} pparam at fold time — {@code
   * gasExpiresAfter = gasProposedIn + govActionLifetime} (cardano-ledger {@code Gov.addAction},
   * where {@code pp} is the CURRENT protocol params at the action, not a frozen snapshot value). It
   * is a supplier, not a captured {@code long}, because {@code govActionLifetime} is itself
   * governance-updatable: a {@code ParameterChange} enacted between the snapshot point and a
   * later-tabled proposal makes the snapshot value stale. Reading it through this supplier each
   * fold uses the live effective value the enactment engine already produced ({@link
   * GovernanceEnactor} writes the enacted PParams CBOR through to the served state; the production
   * supplier reads {@code govActionLifetime} back from that same authoritative CBOR — no parallel
   * pparams source). A supplied value {@code < 0} disables meta capture (with {@link
   * #slotToEpoch}).
   */
  private final java.util.function.LongSupplier govActionLifetime;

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
    this(govState, delegationState, DEFAULT_HISTORY_DEPTH);
  }

  /**
   * Seed from a snapshot, also capturing the byte-exact {@code GovActionState} meta ({@code
   * gasProposedIn}/{@code gasExpiresAfter} + verbatim procedure) for proposals tabled by followed
   * blocks — so the N2C {@code GetProposals} reply can serve a post-snapshot proposal byte-exactly
   * (residual 2). {@code slotToEpoch} converts a block's slot to its epoch; {@code
   * govActionLifetime} supplies the <em>currently-enacted</em> lifetime pparam used for the expiry
   * (read each fold, so a governance {@code ParameterChange} to {@code govActionLifetime} is
   * reflected in the expiry of any proposal tabled after the change — see the field Javadoc).
   * Production wiring path (FullNodeMain).
   */
  public GovernanceTracker(
      GovState govState,
      VoteDelegationState delegationState,
      java.util.function.LongUnaryOperator slotToEpoch,
      java.util.function.LongSupplier govActionLifetime) {
    this(govState, delegationState, DEFAULT_HISTORY_DEPTH, slotToEpoch, govActionLifetime);
  }

  /**
   * A tracker for a <b>monotonic</b> replay that never rolls back (the from-genesis certification
   * driver): minimal checkpoint history, so it does not retain ~k copies of the {@link GovState} +
   * staker→DRep {@link VoteDelegationState} — at mainnet/Preprod scale (10⁵ delegations) the
   * default {@code k}-deep history is several GB and exhausts the heap over a long replay. Forward
   * folding needs no history; only {@code rollbackTo} consumes it, which a monotonic replay never
   * calls.
   */
  public static GovernanceTracker forMonotonicReplay() {
    return new GovernanceTracker(GovState.EMPTY, VoteDelegationState.EMPTY, 1);
  }

  /**
   * A {@code govActionLifetime} supplier that disables meta capture (the legacy / no-meta path).
   */
  private static final java.util.function.LongSupplier META_DISABLED = () -> -1L;

  /** As above, with an explicit rollback-history depth (for tests; production uses {@code k}). */
  GovernanceTracker(GovState govState, VoteDelegationState delegationState, int maxHistory) {
    this(govState, delegationState, maxHistory, null, META_DISABLED);
  }

  /** Full constructor: explicit history depth + the byte-exact GovActionState meta capture. */
  GovernanceTracker(
      GovState govState,
      VoteDelegationState delegationState,
      int maxHistory,
      java.util.function.LongUnaryOperator slotToEpoch,
      java.util.function.LongSupplier govActionLifetime) {
    this.seedGovState = govState;
    this.seedDelegationState = delegationState;
    this.govState = govState;
    this.delegationState = delegationState;
    this.maxHistory = maxHistory;
    this.slotToEpoch = slotToEpoch;
    this.govActionLifetime = govActionLifetime;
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
    // Collect the block's valid-tx governance + delegations, then fold each in a SINGLE batched
    // copy
    // of its backing maps (GovState/VoteDelegationState.applyAll) rather than one copy per tx. The
    // per-tx copy is O(map) per tx → O(map·txs) per epoch, which OOMs the from-genesis replay via
    // floating garbage in a gov/delegation-surge epoch (the retained state is tiny — the cost is
    // churn). Batching is result-identical (tx order preserved) and cuts the allocation by the
    // transactions-per-block factor.
    java.util.List<GovState.TxGov> govs = new java.util.ArrayList<>();
    java.util.List<DelegationCerts.TxDelegations> dels = new java.util.ArrayList<>();
    // The epoch this block is in (gasProposedIn) — for the byte-exact GovActionState meta of a
    // proposal this block tables. Read the CURRENTLY-ENACTED govActionLifetime now (this block's
    // epoch), so a ParameterChange that has already enacted a new lifetime is reflected in the
    // expiry of a proposal this block tables (cardano-ledger Gov.addAction uses the current pp, not
    // a frozen snapshot value). -1 (no slotToEpoch / lifetime) ⇒ no meta capture (legacy fold).
    long lifetime = govActionLifetime.getAsLong();
    long epoch =
        (slotToEpoch != null && lifetime >= 0) ? slotToEpoch.applyAsLong(point.slot()) : -1;
    for (ConwayBlockBody.BlockTransaction bt : body.transactions()) {
      if (!bt.valid()) {
        continue;
      }
      byte[] bodyBytes = bt.bodyBytes();
      try {
        // Capture the verbatim proposal_procedure CBOR too, so a post-snapshot proposal serialises
        // byte-exactly over GetProposals (31). When meta capture is on, table it with proposedIn =
        // this epoch and the raw procedures; otherwise fold meta-less (the legacy TxGov).
        Governance.TxGovernanceWithRaw gw = Governance.fromTxBodyWithRaw(bodyBytes);
        Governance.TxGovernance gov = gw.gov();
        if (!gov.isEmpty()) {
          govs.add(
              epoch >= 0
                  ? new GovState.TxGov(
                      ConwayTx.txId(bodyBytes), gov, gw.rawProcedures(), epoch, lifetime)
                  : new GovState.TxGov(ConwayTx.txId(bodyBytes), gov));
        }
      } catch (RuntimeException e) {
        recordDrop("proposals/votes", "slot " + point.slot(), e);
      }
      try {
        DelegationCerts.TxDelegations d = DelegationCerts.fromTxBody(bodyBytes);
        if (!d.isEmpty()) {
          dels.add(d);
        }
      } catch (RuntimeException e) {
        recordDrop("delegation certs", "slot " + point.slot(), e);
      }
    }
    govState = govState.applyAll(govs);
    delegationState = delegationState.applyAll(dels);
    commitCheckpoint(point);
  }

  /**
   * Record the state after applying the block at {@code point} so a later reorg can restore it
   * exactly, and advance {@code currentPoint}. Package-visible so tests can drive the
   * fold-then-commit rhythm without assembling a full block (cf. {@code applyTxBody}).
   */
  synchronized void commitCheckpoint(LedgerPoint point) {
    history.addLast(new Checkpoint(point, govState, delegationState));
    while (history.size() > maxHistory) {
      history.removeFirst();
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
    applyTxBody(bodyBytes, -1);
  }

  /**
   * Fold one valid tx body, recording the byte-exact {@code GovActionState} meta ({@code
   * gasProposedIn = epoch}, verbatim procedure, {@code gasExpiresAfter = epoch +
   * govActionLifetime}) for the proposals it tables when {@code epoch >= 0}. {@code epoch < 0}
   * folds meta-less (the legacy path). Package-visible for unit testing the meta capture without a
   * full block.
   */
  synchronized void applyTxBody(byte[] bodyBytes, long epoch) {
    // Read the CURRENTLY-ENACTED govActionLifetime now (see applyBlock / the field Javadoc): a
    // ParameterChange enacted before this tx is reflected in the tabled proposal's expiry.
    long lifetime = govActionLifetime.getAsLong();
    try {
      if (epoch >= 0 && lifetime >= 0) {
        Governance.TxGovernanceWithRaw gw = Governance.fromTxBodyWithRaw(bodyBytes);
        if (!gw.gov().isEmpty()) {
          govState =
              govState.applyAll(
                  java.util.List.of(
                      new GovState.TxGov(
                          ConwayTx.txId(bodyBytes),
                          gw.gov(),
                          gw.rawProcedures(),
                          epoch,
                          lifetime)));
        }
      } else {
        Governance.TxGovernance gov = Governance.fromTxBody(bodyBytes);
        if (!gov.isEmpty()) {
          govState = govState.applyTx(ConwayTx.txId(bodyBytes), gov);
        }
      }
    } catch (RuntimeException e) {
      recordDrop("proposals/votes", epoch >= 0 ? ("epoch " + epoch) : "epoch unknown", e);
    }
    try {
      DelegationCerts.TxDelegations delegations = DelegationCerts.fromTxBody(bodyBytes);
      if (!delegations.isEmpty()) {
        delegationState = delegationState.applyTx(delegations);
      }
    } catch (RuntimeException e) {
      recordDrop("delegation certs", epoch >= 0 ? ("epoch " + epoch) : "epoch unknown", e);
    }
  }

  /**
   * Count + name a dropped transaction (task #27): increments {@link #droppedTxCount}, records
   * {@link #lastDropReason}, and logs — with enough context (what failed, where, and the permanent
   * consequence) that the line is actionable rather than noise to scroll past.
   */
  private void recordDrop(String what, String where, RuntimeException cause) {
    String reason = what + " at " + where + ": " + cause;
    lastDropReason = reason;
    long total = droppedTxCount.incrementAndGet();
    System.err.println(
        "governance: DROPPED a tx whose "
            + reason
            + " — this tx's effect is now PERMANENTLY missing from the governance/delegation view"
            + " (total dropped so far: "
            + total
            + ")");
  }

  /**
   * Every transaction dropped since this tracker was created (never reset by a reorg — see the
   * field Javadoc). Zero means the governance/delegation view folded has applied every transaction
   * it was ever handed; nonzero means it is a KNOWN-incomplete, plausible-but-lossy view.
   */
  public long droppedTxCount() {
    return droppedTxCount.get();
  }

  /** The most recent drop's description ({@code ""} while {@link #droppedTxCount()} is 0). */
  public String lastDropReason() {
    return lastDropReason;
  }

  @Override
  public synchronized void rollbackTo(LedgerPoint point) {
    if (point == null) {
      return;
    }
    // Not a real rewind (forward / idempotent): leave the state and history as they are.
    if (currentPoint != null && point.slot() >= currentPoint.slot()) {
      return;
    }
    // Drop every checkpoint strictly after the target, then restore the latest surviving one — the
    // state as of the common ancestor. If none survives (the target is at/below the seed, i.e. a
    // reorg deeper than our bounded history — already refused upstream), restore the seed state.
    while (!history.isEmpty() && history.peekLast().point().slot() > point.slot()) {
      history.removeLast();
    }
    if (history.isEmpty()) {
      govState = seedGovState;
      delegationState = seedDelegationState;
    } else {
      Checkpoint restored = history.peekLast();
      govState = restored.govState();
      delegationState = restored.delegation();
    }
    currentPoint = point;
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
