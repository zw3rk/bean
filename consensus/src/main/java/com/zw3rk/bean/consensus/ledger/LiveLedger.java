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
package com.zw3rk.bean.consensus.ledger;

import com.zw3rk.bean.consensus.runtime.PreDecodedBlock;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.PoolDistribution;
import com.zw3rk.bean.ledger.conway.PoolDistributionSource;
import com.zw3rk.bean.ledger.conway.RewardAccountView;
import com.zw3rk.bean.ledger.conway.TickedLedgerView;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * Ledger, Praos header state and UTxO at the selected tip, one undo frame per block, at most k
 * frames. Upstream's {@code ExtLedgerState}.
 *
 * <p><b>Threads.</b> One writer: the adoption thread holding the adoption ordering lock, in chain
 * order. Readers run on any thread.
 *
 * <p><b>M1 ({@link #tip()} and {@link #atTip()}).</b> Both read the one volatile {@link Tip} record
 * and take <b>no ordering lock</b>. The mempool is a monitor that calls its sources from inside
 * ({@code Mempool.java:69-72}, {@code :3377}, {@code :3491}), while the follow thread holds the
 * ordering lock and calls {@code pruneConfirmed}/{@code revalidate} ({@code
 * MempoolPruneBlockSink:509,688}); taking the lock in {@code atTip()} would deadlock. The R2
 * capture under the ordering lock is for {@link #viewAt(LedgerPoint)} only.
 *
 * <p><b>M3 ({@code header()}).</b> {@link LedgerView#header()} is a point-keyed history lookup. In
 * L0 it is unavailable on {@code --peers} (the {@code HeaderMonitor} sits outside the ordering lock
 * and is not fed there). {@link Tip#header()} follows the same rule.
 *
 * <p><b>Lock order</b> (outermost first): selection monitor, adoption ordering lock, the
 * implementation's monitor, the UTxO sink monitor, the LSM monitor.
 *
 * <p>This interface is also {@link PoolDistributionSource}, {@link RewardAccountView} and {@link
 * TickedLedgerView.Source}: the seams the tracker implements today.
 *
 * <p><b>Erratum 2026-11-30 (S4a; owner go; scope tightened after the S4 subset review).</b> The
 * tip publisher runs last in the follow composite, so while a member applies block N the tip still
 * names N-1 while the tracker already sits at N. Rule: no reader may mix a {@link #tip()}/{@link
 * #atTip()} read with live tracker state, and no member after SIGMA (MEMPOOL, RATIFY) may rely on
 * the tip naming the block being applied. A reader that needs block-N consistency reads the tracker
 * (from L2, LAP). Reads inside the composite that run before the tracker commits N are allowed:
 * the cert verifier in the UTXO phase and the boundary warm in SIGMA see an N-1 tip and an N-1
 * tracker alike. The reader that did mix them is {@code LeiosBootWiring.tipLedgerState} (typed
 * priors on, between SIGMA and TIP_PUBLISH: N-1 keys from the tip beside the tracker's block-N
 * distribution); it now serves through the LiveLedger only when the view's point is the tracker's
 * applied point. The MEMPOOL-phase revalidate would judge block N against N-1 certs, gov, epoch and
 * treasury with N UTxO and rewards, and a forge read between RATIFY and TIP_PUBLISH would see
 * ratifyEntered = E+1 against ledger epoch E, so the mempool keeps reading the tracker until LAP
 * becomes the live ledger (L1/L2). Acceptance test: {@code LiveLedgerInCompositeProbeTest}, kept
 * {@code @Disabled} until then.
 */
public interface LiveLedger
    extends PoolDistributionSource, RewardAccountView, TickedLedgerView.Source {

  /**
   * Applies one block: the header fold at the tick, the body and the UTxO form one frame. Writer
   * only.
   */
  Applied apply(PreDecodedBlock block);

  /** Applies a block whose Leios endorser-block {@code closure} is folded first, then the tick. */
  Applied applyCertified(PreDecodedBlock block, List<byte[]> closure);

  /**
   * Pops frames until the tip is {@code p}. The check comes first: when it fails, nothing changes
   * and {@link #tip()} is the same value afterwards (no partial pop). Writer only.
   *
   * @throws RollbackBeyondRetention if {@code p} is below the floor ({@link #canRollbackTo})
   */
  void rollbackTo(LedgerPoint p) throws RollbackBeyondRetention;

  /**
   * Whether {@link #rollbackTo} to {@code p} would succeed: {@code p} is the tip or a retained
   * frame's point, at or above the floor (the oldest frame's parent, or the cut point after a
   * restore).
   */
  boolean canRollbackTo(LedgerPoint p);

  /** The tip summary. Lock-free: one volatile record (ZD56, M1). Never null. */
  Tip tip();

  /**
   * A capture at the current tip; never empty. Reads the volatile tip record and takes no ordering
   * lock (M1). The caller closes the view.
   */
  LedgerView atTip();

  /**
   * A capture at the retained point {@code p}, taken under the ordering lock (R2). Empty means
   * {@code STATE_UNAVAILABLE}: {@code p} is not retained. The caller closes the view.
   */
  Optional<LedgerView> viewAt(LedgerPoint p);

  /** A discarded copy-on-write candidate state anchored at {@code anchor}. */
  BranchOverlay overlay(LedgerView anchor);

  /** The Leios committee's pool distribution for {@code epoch}, empty if not derivable yet. */
  Optional<PoolDistribution> leiosCommitteeDistributionForEpoch(long epoch);

  /** The pools whose registration the boundary into {@code epoch} changes. Read-only and cheap. */
  @Override
  Set<String> poolsChangedAtBoundary(long epoch);

  /**
   * The epoch the ledger has folded into. Redeclared because {@link PoolDistributionSource} gives
   * it a default and {@link TickedLedgerView.Source} does not.
   */
  @Override
  long currentEpoch();

  /** The result of one applied block. */
  record Applied(Tip tip) {}

  /** {@link #rollbackTo} refused: the point is below the floor, or not on the retained chain. */
  final class RollbackBeyondRetention extends Exception {
    private static final long serialVersionUID = 1L;

    public RollbackBeyondRetention(String message) {
      super(message);
    }
  }

  /**
   * A view's point has left the window, or the state was never kept (fail closed). Maps to {@code
   * AnchoredBranchLedger.Outcome.STATE_UNAVAILABLE}.
   */
  final class StateUnavailable extends RuntimeException {
    private static final long serialVersionUID = 1L;

    public StateUnavailable(String message) {
      super(message);
    }
  }
}
