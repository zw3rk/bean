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

import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.consensus.runtime.ConwayShapedBody;
import com.zw3rk.bean.consensus.runtime.GovernanceTracker;
import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.ledger.conway.CertState;
import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * A {@link BlockSink} that keeps the live {@link CertState} current with the followed chain
 * (HE-B2.5, {@code lode/plan/certstate.md}) — the delegation/pool/deposit/DRep state, folded from
 * every Conway block's valid transactions. The same value-immutable, checkpoint/rollback discipline
 * as {@link GovernanceTracker}/{@link LedgerStateTracker}: each block's certificates fold into a
 * new {@code CertState}; a per-block checkpoint history (bounded by {@code k}) lets a reorg restore
 * the exact common-ancestor state; application is idempotent per chain point (the follow loop can
 * re-deliver a block).
 *
 * <p><b>Phase-2-failed txs apply no certificates</b> — only valid ({@code is_valid = true}) txs are
 * folded, matching the ledger (an invalid tx consumes only its collateral).
 *
 * <p><b>Not yet wired into the follow loop.</b> Live enablement needs the bootstrap snapshot to
 * <em>seed</em> the CertState (a mid-chain snapshot has pools/credentials already registered; an
 * EMPTY seed would wrongly treat every pool as a first registration) — the snapshot cert-state load
 * + the cardano-node cross-check are B2.6 in the sub-plan. This component is the populator that
 * step wires in; HE-B4 (pool-reg conservation) and HE-B3 (gov-state checks) then read {@link
 * #state()}.
 */
public final class CertStateTracker implements BlockSink {

  /** Default rollback-history depth (the security parameter k). */
  static final int DEFAULT_HISTORY_DEPTH = 2160;

  private final Deque<Checkpoint> history = new ArrayDeque<>();
  private final CertState seed;
  private final Supplier<ProtocolParams> pparams;
  private final int maxHistory;

  private CertState certState;
  private LedgerPoint currentPoint;
  // True once the oldest checkpoint was evicted: the seed is then no longer the state "before the
  // oldest retained checkpoint", so a rollback below that checkpoint cannot be restored.
  private boolean evicted;

  /** Seed from a snapshot's cert state (or {@link CertState#EMPTY} for a fresh chain). */
  public CertStateTracker(CertState seed, Supplier<ProtocolParams> pparams) {
    this(seed, pparams, DEFAULT_HISTORY_DEPTH);
  }

  /** As above, with an explicit rollback-history depth (tests use a small one). */
  CertStateTracker(CertState seed, Supplier<ProtocolParams> pparams, int maxHistory) {
    this.seed = seed;
    this.certState = seed;
    this.pparams = pparams;
    this.maxHistory = maxHistory;
  }

  @Override
  public synchronized void applyBlock(LedgerPoint point, byte[] rawBlock) {
    BlockView block = BlockView.decode(rawBlock);
    if (!block.isConway() && !block.isDijkstra()) {
      return; // pre-Conway / unknown eras carry no Conway-shaped certificates
    }
    if (currentPoint != null && point.slot() <= currentPoint.slot()) {
      // AD7: the guard compares slots, but a point carries a hash. A DIFFERENT block at the CURRENT
      // slot with no intervening rollbackTo is a same-slot fork folded without a switch, not a
      // re-delivery: fail loud like the wired siblings (LedgerStateTracker, GovernanceTracker)
      // instead of silently dropping it.
      if (point.slot() == currentPoint.slot() && !point.equals(currentPoint)) {
        throw new IllegalStateException(
            "applyBlock: a different block at the current slot ("
                + point
                + " vs already-applied "
                + currentPoint
                + ") with no intervening rollbackTo — same-slot fork folded without a switch");
      }
      return; // idempotent per point — the follow loop can re-deliver a block
    }
    // A Dijkstra ranking block folds its Conway-shaped transactions — the legacy segregated first
    // four segments, or the CIP-176 non-segregated body — via ConwayShapedBody, exactly as the
    // UTxO sinks do (MultiForkUtxoSink, CollateralFeeRecorder, ParallelSettledReplay).
    ConwayBlockBody body = ConwayShapedBody.of(block);
    for (ConwayBlockBody.BlockTransaction bt : body.transactions()) {
      // An undecodable transaction (ConwayBlockBody#pair) carries a placeholder with no
      // certificates; fold nothing rather than fold an empty set as if that were its content. The
      // σ-fold census records the same transaction and quarantines every σ-dependent decision.
      if (bt.valid() && bt.decoded()) {
        foldCerts(bt.tx().certificates());
      }
    }
    commitCheckpoint(point);
  }

  /**
   * Fold one transaction's certificates into the running state, recording deposits at the current
   * protocol parameters (the deposit a cert without an explicit amount paid). Package-visible so
   * tests can drive the fold without assembling a full block.
   */
  synchronized void foldCerts(Certificates certs) {
    if (certs == null || certs.isEmpty()) {
      return;
    }
    ProtocolParams pp = pparams == null ? null : pparams.get();
    long keyDeposit = pp == null ? 0 : pp.keyDeposit();
    long poolDeposit = pp == null ? 0 : pp.poolDeposit();
    certState = certState.applyCertificates(certs, keyDeposit, poolDeposit, 0);
  }

  /** Snapshot the state after the block at {@code point} (for reorg restore) and advance. */
  synchronized void commitCheckpoint(LedgerPoint point) {
    history.addLast(new Checkpoint(point, certState));
    // maxHistory + 1 checkpoints: a rollback of exactly maxHistory (= k) blocks targets the
    // checkpoint k blocks behind the tip, which must still be retained.
    while (history.size() > maxHistory + 1) {
      history.removeFirst();
      evicted = true;
    }
    currentPoint = point;
  }

  @Override
  public synchronized void rollbackTo(LedgerPoint point) {
    if (point == null) {
      return;
    }
    if (currentPoint != null && point.slot() == currentPoint.slot() && !point.equals(currentPoint)) {
      // AD7: a same-slot rollback target that is not our tip names a sibling this tracker never
      // folded; treating it as idempotent would leave the state on the losing branch silently.
      throw new IllegalStateException(
          "rollbackTo: target " + point + " is a different block at the current slot (" + currentPoint
              + ")");
    }
    if (currentPoint != null && point.slot() >= currentPoint.slot()) {
      return; // forward / idempotent — not a real rewind
    }
    if (evicted && !history.isEmpty() && history.peekFirst().point().slot() > point.slot()) {
      // ZD155: the state at the target was evicted. Restoring the seed (or the oldest retained
      // state) while advancing currentPoint would desync state from point silently — fail loud and
      // leave the tracker untouched.
      throw new IllegalStateException(
          "rollbackTo: target slot "
              + point.slot()
              + " is deeper than the retained history (oldest checkpoint slot "
              + history.peekFirst().point().slot()
              + ")");
    }
    while (!history.isEmpty() && history.peekLast().point().slot() > point.slot()) {
      history.removeLast();
    }
    certState = history.isEmpty() ? seed : history.peekLast().state();
    currentPoint = point;
  }

  /** The current cert state (the consumers HE-B3/B4 read this). */
  public synchronized CertState state() {
    return certState;
  }

  @Override
  public synchronized Optional<LedgerPoint> appliedPoint() {
    return Optional.ofNullable(currentPoint);
  }

  private record Checkpoint(LedgerPoint point, CertState state) {}
}
