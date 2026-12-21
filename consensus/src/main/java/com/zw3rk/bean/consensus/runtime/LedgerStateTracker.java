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

import com.zw3rk.bean.consensus.ConsensusConstants;
import com.zw3rk.bean.ledger.conway.BoundaryViewHandle;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.PoolDistribution;
import com.zw3rk.bean.ledger.conway.PoolDistributionSource;
import com.zw3rk.bean.ledger.conway.RewardsCalculator;
import com.zw3rk.bean.ledger.conway.SigmaFoldCensus;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts;
import com.zw3rk.bean.ledger.conway.TickedLedgerView;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.TxLevelProjection;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.LongFunction;

/**
 * A {@link BlockSink} that keeps the live <b>cert / stake / pool state</b> ({@link LedgerState})
 * current with the followed chain — plan 1b/1c ({@code lode/plan/block-producer-readiness.md}), the
 * sibling of {@link GovernanceTracker} for the stake side. As each Conway block is applied it folds
 * every <em>valid</em> transaction's stake-side certificates ({@link
 * StakeDelegationCerts#fromTxBody}) into the running state, so that — once the incremental-stake
 * and snapshot-rotation increments land — a per-epoch {@link PoolDistribution} can be served to the
 * Praos header validator ({@link PoolDistributionSource}, the seam that removes the header
 * monitor's epoch-boundary pause).
 *
 * <p>Only {@code is_valid = true} transactions are folded: a phase-2-failed transaction has its
 * collateral consumed but its body's certificates are not applied (mirrors {@link
 * GovernanceTracker}).
 *
 * <p><b>Mutable state behind a synchronization contract</b> (mirroring {@link GovernanceTracker} /
 * {@code SnapshotUtxo}): the follow loop applies blocks on one thread; consumers (the header
 * validator) read on others, so every method is {@code synchronized} and the held {@link
 * LedgerState} is only ever touched under this monitor. Application is idempotent per chain point —
 * a re-fetch/re-apply after a transient follow failure must not double-apply a certificate.
 *
 * <p><b>Rollback.</b> Each block is bracketed by {@link LedgerState#beginBlock}/{@link
 * LedgerState#commitBlock} so {@link #rollbackTo} undoes a reorg precisely (the bounded per-block
 * inverse log, enabled on the live path). The state is restored bit-for-bit before the new chain
 * re-applies forward — the prerequisite for serving leadership validation across a reorg.
 */
public final class LedgerStateTracker
    implements BlockSink,
        PoolDistributionSource,
        com.zw3rk.bean.ledger.conway.RewardAccountView,
        TickedLedgerView.Source {

  private static final System.Logger LOG = System.getLogger(LedgerStateTracker.class.getName());

  /**
   * The undo-log depth used when a caller names none — <b>mainnet's</b> k. k is per-network
   * (K-KPARAM), so the live composition root passes the k it resolved from this network's genesis;
   * this default serves the schedule-only constructors (tests, offline replays) that have no
   * network to resolve from.
   */
  private static final int DEFAULT_UNDO_DEPTH_K = ConsensusConstants.MAINNET_SECURITY_PARAM_K;

  private final LedgerState ledgerState;
  private final EpochSchedule epochs;
  // Reward-calculation network constants (slotCoeffInverse = 1/f, epoch slot length, total ada
  // supply); maxSupply == 0 means do not compute live rewards (tick without an update).
  private final long slotCoeffInverse;
  private final long epochLength;
  private final long maxSupply;

  /**
   * CON-15: this network's Ouroboros security parameter k, for the leadership-settlement window
   * {@code ceil(3k/f)}. Wired by the composition root via {@link #setSecurityParamK}; negative (the
   * default) means unknown, in which case the settlement frontier falls back to the legacy {@code
   * 3/10 · epochLength} approximation (exact on every {@code epochLength == 10k/f} network).
   */
  private long securityParamK = -1;

  /**
   * HC18: this network's randomness stabilisation window {@code ceiling (4k / f)} in slots, from
   * the genesis Praos parameters, or negative (the default) when not wired. Wired, a boundary out
   * of an epoch whose last block lies inside the window applies no reward update, as upstream's
   * pulser never started ({@link RewardsCalculator#rewardPulserStarted}); unwired, every boundary
   * computes one, as before. Kept apart from {@link #securityParamK}, which the composition root
   * floors at mainnet's k for the undo depth.
   */
  private long randomnessWindow = -1;

  // Volatile: written only under this monitor (at commit / rollback), but read lock-free by
  // appliedPointLockFree() so a forge-thread pulse never waits for a fold.
  private volatile LedgerPoint currentPoint;

  /**
   * Peras Wave P5: rollback-coupled {@code latestPerasCertOnChainRound} (upstream {@code
   * ExtLedgerState[2].perasState}). Keyed by folded slot: a block carrying an in-body Peras cert
   * records its round at its slot when {@link #perasTrackingEnabled} is set (only on a {@code
   * --peras} boot with cert enforcement), and {@link #rollbackTo(LedgerPoint)} prunes every slot
   * after the rollback point — so a fork switch that rolls back the block carrying a cooldown cert
   * restores the prior on-chain round instead of leaving a monotonic side-variable lying. Empty
   * (and never populated) with tracking off: zero behaviour change when {@code --peras} is off.
   * Guarded by this tracker's monitor like every other folded state here.
   */
  private final java.util.NavigableMap<Long, com.zw3rk.bean.consensus.peras.PerasRoundNo>
      perasCertRoundBySlot = new java.util.TreeMap<>();

  /**
   * H-2 settled baseline: the latest on-chain Peras cert round over history that has been compacted
   * out of {@link #perasCertRoundBySlot} (seeded from an arity-3 snapshot's {@code PerasState},
   * advanced on compaction past the settled/rollback horizon). It is a FLOOR over settled history —
   * settled blocks are beyond the k-block rollback horizon by definition, so the baseline is never
   * rolled back; {@link #latestPerasCertOnChainRound()} returns {@code max(baseline,
   * perasCertRoundBySlot)} (C-2 monotonic maximum, never {@code lastKey()}). R2 NEW H-2: the latest
   * round is also mirrored into the ledger state's checkpoint field ({@link
   * LedgerState#setPerasLatestCertOnChainRoundForCheckpoint}) on every record / seed / rollback /
   * compaction, so the TRUST {@code LedgerCheckpoint} persists it atomically (codec v18) and a
   * resume re-seeds the baseline without refolding settled blocks.
   */
  private com.zw3rk.bean.consensus.peras.PerasRoundNo settledPerasCertOnChainRound;

  /**
   * Wave P5 R2 (NEW C-2): a lightweight immutable capture of the ledger facts Peras epoch
   * provisioning needs, taken under this monitor at an epoch boundary (or a cross-epoch rollback)
   * so the provisioning callback itself runs OUTSIDE the monitor — never a {@code
   * LedgerState.snapshot()} deep copy held across committee construction / WAL / BLS work.
   *
   * @param epoch the epoch entered (forward transition) or landed on (rollback)
   * @param tipSlot the slot that crossed the boundary (or the rollback point's slot)
   * @param poolDistribution the entered epoch's pool distribution, when the snapshots serve it
   * @param prevPoolDistribution the prior epoch's distribution, when served
   * @param currentPoolParams defensive copy of the live current pool parameters
   * @param poolLeiosKeys defensive copy of the Dijkstra tag-19 Leios voting keys
   */
  public record PerasEpochSnapshot(
      long epoch,
      long tipSlot,
      Optional<PoolDistribution> poolDistribution,
      Optional<PoolDistribution> prevPoolDistribution,
      Map<String, com.zw3rk.bean.ledger.conway.PoolParameters> currentPoolParams,
      Map<String, LedgerState.LeiosKeyState> poolLeiosKeys) {
    public PerasEpochSnapshot {
      poolDistribution = poolDistribution == null ? Optional.empty() : poolDistribution;
      prevPoolDistribution = prevPoolDistribution == null ? Optional.empty() : prevPoolDistribution;
      currentPoolParams = currentPoolParams == null ? Map.of() : Map.copyOf(currentPoolParams);
      poolLeiosKeys = poolLeiosKeys == null ? Map.of() : Map.copyOf(poolLeiosKeys);
    }
  }

  /** Epoch-transition hook (C-4 provisioning refresh); invoked OUTSIDE this monitor (R2 C-2). */
  private volatile Runnable perasEpochTransitionHook;

  private volatile java.util.function.Consumer<PerasEpochSnapshot> perasEpochTransitionConsumer;

  /** Install the epoch-transition hook the composition root uses to re-provision Peras contexts. */
  public void setPerasEpochTransitionHook(Runnable hook) {
    this.perasEpochTransitionHook = hook;
  }

  /** Install the snapshot-carrying epoch-transition hook (R2 C-2; runs outside this monitor). */
  public void setPerasEpochTransitionHook(java.util.function.Consumer<PerasEpochSnapshot> hook) {
    this.perasEpochTransitionConsumer = hook;
  }

  /**
   * Fire a captured epoch transition: run the provisioning callback OUTSIDE this tracker's monitor
   * (R2 C-2). The snapshot is a LOCAL value returned by the synchronized fold/rollback core only
   * after its commit succeeded (R3 C-2/M-2: no shared mutable pending field, so a rejected block
   * can never leak an uncommitted epoch into the live resolver, and concurrent wrappers can never
   * drop or double-drain each other's snapshot). Best-effort: a provisioning failure never wedges
   * the fold (contexts defer to the next boundary/boot).
   */
  private void firePerasEpochTransition(PerasEpochSnapshot pending) {
    if (pending == null) {
      return;
    }
    try {
      var consumer = perasEpochTransitionConsumer;
      if (consumer != null) {
        consumer.accept(pending);
      } else {
        Runnable hook = perasEpochTransitionHook;
        if (hook != null) {
          hook.run();
        }
      }
    } catch (RuntimeException provisioningFailed) {
      // best-effort by contract (see advanceEpochTo)
    }
  }

  /**
   * R3 H-2: capture a provisioning snapshot of the CURRENT folded epoch on demand (for the {@code
   * --peers} re-provision retry in LedgerStage's live tick, which runs after {@code
   * LiveEpochNonce.set} publishes the nonce the first hook attempt could not yet see).
   */
  public synchronized PerasEpochSnapshot capturePerasEpochSnapshotAt(long tipSlot) {
    return capturePerasEpochSnapshot(tipSlot);
  }

  /** Capture the lightweight provisioning snapshot. Caller holds this monitor. */
  private PerasEpochSnapshot capturePerasEpochSnapshot(long tipSlot) {
    long epoch = ledgerState.currentEpoch();
    return new PerasEpochSnapshot(
        epoch,
        tipSlot,
        epoch >= 0 ? ledgerState.poolDistributionForEpoch(epoch) : Optional.empty(),
        epoch > 0 ? ledgerState.poolDistributionForEpoch(epoch - 1) : Optional.empty(),
        ledgerState.currentPoolParams(),
        new java.util.HashMap<>(ledgerState.poolLeiosKeys()));
  }

  /** Newest uncompacted cert-bearing entries retained (rollback-safety bound, see record path). */
  static final int MAX_UNCOMPACTED_PERAS_ENTRIES = 4096;

  private volatile boolean perasTrackingEnabled;

  /**
   * Enable/disable in-body Peras cert tracking (set once at boot from the {@code --peras} posture).
   */
  public synchronized void setPerasTrackingEnabled(boolean enabled) {
    this.perasTrackingEnabled = enabled;
  }

  public boolean perasTrackingEnabled() {
    return perasTrackingEnabled;
  }

  /**
   * Seed the settled baseline from an arity-3 snapshot's {@code PerasState} (H-2): blocks at or
   * before the snapshot point are never refolded, so without this the tracker would report Origin
   * after a snapshot boot whose settled chain already carries a cooldown cert. Monotonic: a stale
   * smaller seed never lowers an existing baseline.
   */
  public synchronized void seedSettledPerasCertOnChainRound(
      com.zw3rk.bean.consensus.peras.PerasRoundNo round) {
    java.util.Objects.requireNonNull(round, "round");
    if (settledPerasCertOnChainRound == null
        || round.compareTo(settledPerasCertOnChainRound) > 0) {
      settledPerasCertOnChainRound = round;
    }
    syncPerasCheckpointRoundLocked();
  }

  /**
   * R2 H-2: mirror the tracker's latest on-chain round into the ledger state's checkpoint field so
   * {@code LedgerState.snapshot()} (and thus the TRUST {@code LedgerCheckpoint}) carries it
   * atomically. Caller holds this monitor.
   */
  private void syncPerasCheckpointRoundLocked() {
    var latest = latestPerasCertOnChainRoundLocked();
    ledgerState.setPerasLatestCertOnChainRoundForCheckpoint(
        latest.isPresent()
            ? java.util.OptionalLong.of(latest.get().value())
            : java.util.OptionalLong.empty());
  }

  /** The settled baseline round (H-2 diagnostics/tests), empty = nothing settled/seeded. */
  public synchronized Optional<com.zw3rk.bean.consensus.peras.PerasRoundNo>
      settledPerasCertOnChainRound() {
    return Optional.ofNullable(settledPerasCertOnChainRound);
  }

  /**
   * Record that the block folded at {@code point} carries the in-body Peras cert for {@code round}
   * (C-2 monotonic): a round at or below the current running maximum is IGNORED — an older valid
   * cert included at a later slot can never regress {@link #latestPerasCertOnChainRound()}.
   * Rollback of the block that SET the maximum still restores the prior maximum by pruning its slot
   * entry (see {@link #rollbackTo}).
   */
  public synchronized void recordPerasCertOnChain(
      LedgerPoint point, com.zw3rk.bean.consensus.peras.PerasRoundNo round) {
    java.util.Objects.requireNonNull(point, "point");
    java.util.Objects.requireNonNull(round, "round");
    var prior = latestPerasCertOnChainRoundLocked();
    if (prior.isPresent() && round.compareTo(prior.get()) <= 0) {
      return; // C-2: never regress the running maximum
    }
    perasCertRoundBySlot.merge(
        point.slot(),
        round,
        (a, b) -> Long.compareUnsigned(a.value(), b.value()) >= 0 ? a : b);
    compactPerasCertRoundsLocked();
    syncPerasCheckpointRoundLocked();
  }

  /**
   * H-2 compaction: fold every entry at a slot strictly below {@code horizonSlot} into the settled
   * baseline and drop it, bounding RAM. The caller supplies a horizon that is beyond the rollback
   * reach (a settled slot, or the automatic newest-{@link #MAX_UNCOMPACTED_PERAS_ENTRIES} bound in
   * the record path: cert-bearing blocks within the tracker's k-block undo depth number at most k,
   * far below the retained bound).
   */
  public synchronized void compactPerasCertRoundsBefore(long horizonSlot) {
    var head = perasCertRoundBySlot.headMap(horizonSlot, false);
    if (!head.isEmpty()) {
      for (var round : head.values()) {
        if (settledPerasCertOnChainRound == null
            || round.compareTo(settledPerasCertOnChainRound) > 0) {
          settledPerasCertOnChainRound = round;
        }
      }
      head.clear();
    }
    syncPerasCheckpointRoundLocked();
  }

  private void compactPerasCertRoundsLocked() {
    int excess = perasCertRoundBySlot.size() - MAX_UNCOMPACTED_PERAS_ENTRIES;
    if (excess <= 0) {
      return;
    }
    var it = perasCertRoundBySlot.entrySet().iterator();
    for (int i = 0; i < excess && it.hasNext(); i++) {
      var round = it.next().getValue();
      if (settledPerasCertOnChainRound == null
          || round.compareTo(settledPerasCertOnChainRound) > 0) {
        settledPerasCertOnChainRound = round;
      }
      it.remove();
    }
  }

  private Optional<com.zw3rk.bean.consensus.peras.PerasRoundNo> latestPerasCertOnChainRoundLocked() {
    com.zw3rk.bean.consensus.peras.PerasRoundNo best = settledPerasCertOnChainRound;
    for (var round : perasCertRoundBySlot.values()) {
      if (best == null || round.compareTo(best) > 0) {
        best = round;
      }
    }
    return Optional.ofNullable(best);
  }

  /**
   * The latest on-chain Peras cert round on the currently folded chain: the monotonic maximum over
   * the settled baseline and every retained slot entry (C-2/H-2), rollback-coupled through {@link
   * #rollbackTo} slot pruning for uncompacted entries.
   */
  public synchronized Optional<com.zw3rk.bean.consensus.peras.PerasRoundNo>
      latestPerasCertOnChainRound() {
    return latestPerasCertOnChainRoundLocked();
  }

  /**
   * R3 C-1: the latest Peras cert round on the folded chain AT OR BEFORE {@code anchor} — the
   * branch-scoped starting point for pre-commit cert-monotonicity enforcement in the branch gates
   * (SinglePeerValidationWindow / MultiPeerBranchLedgerGate), which must judge a candidate fork
   * against its ANCESTOR's round, never the adopted tip's. Empty when tracking is off; for {@code
   * Origin} (or a null/negative-slot anchor) only the settled baseline counts, since no block at or
   * before Origin can carry a cert.
   */
  public synchronized Optional<com.zw3rk.bean.consensus.peras.PerasRoundNo>
      latestPerasCertRoundNoAt(LedgerPoint anchor) {
    if (!perasTrackingEnabled) {
      return Optional.empty();
    }
    com.zw3rk.bean.consensus.peras.PerasRoundNo best = settledPerasCertOnChainRound;
    if (anchor != null && anchor.slot() >= 0) {
      for (var round : perasCertRoundBySlot.headMap(anchor.slot(), true).values()) {
        if (best == null || round.compareTo(best) > 0) {
          best = round;
        }
      }
    }
    return Optional.ofNullable(best);
  }

  /** Long-valued view of {@link #latestPerasCertRoundNoAt(LedgerPoint)}. */
  public synchronized Optional<Long> latestPerasCertOnChainRoundAt(LedgerPoint anchor) {
    return latestPerasCertRoundNoAt(anchor)
        .map(com.zw3rk.bean.consensus.peras.PerasRoundNo::value);
  }

  /**
   * After a successful fold commit: when tracking is on, read the folded block's Peras cert slot
   * and record its round at {@code point}. A malformed present cert is skipped (never thrown into
   * the fold): the validator's BBODY gate is what refuses such a block, and tracking must not wedge
   * adoption of an otherwise-foldable block.
   */
  private void notePerasCertFromFoldedBlock(LedgerPoint point, BlockView block) {
    if (!perasTrackingEnabled) {
      return;
    }
    perasCertRoundOfBlock(block).ifPresent(round -> recordPerasCertOnChain(point, round));
  }

  /**
   * The round of the in-body Peras cert {@code block} carries, when its slot strictly decodes (M-1:
   * one CBOR byte string covering the whole slot). Empty for an absent, malformed or unreadable
   * slot — the stateless validator's BBODY gate is what refuses such a block, and extraction here
   * never wedges the fold.
   */
  public static Optional<com.zw3rk.bean.consensus.peras.PerasRoundNo> perasCertRoundOfBlock(
      BlockView block) {
    try {
      var slot = com.zw3rk.bean.consensus.leios.DijkstraBlock.extractPerasCert(block);
      if (slot.isEmpty()) {
        return Optional.empty();
      }
      byte[] slotBytes = slot.get();
      var probe =
          new com.zw3rk.bean.cbor.CborReader(java.lang.foreign.MemorySegment.ofArray(slotBytes));
      if (probe.peekMajorType() != 2) {
        return Optional.empty();
      }
      byte[] certCbor = probe.readByteString().toArray(java.lang.foreign.ValueLayout.JAVA_BYTE);
      if (probe.hasRemaining()) {
        return Optional.empty();
      }
      return Optional.of(com.zw3rk.bean.consensus.peras.PerasCert.decode(certCbor).roundNo());
    } catch (RuntimeException unreadable) {
      return Optional.empty();
    }
  }

  /**
   * R2 NEW C-1 branch-scoped cert monotonicity: {@code certRound} must be strictly greater than the
   * latest on-chain round of the BRANCH this block folds onto (the tracker's state after any
   * fork-point rollback, threaded forward per folded block) — never the adopted live tip's round,
   * which fetch-time validation cannot know for a competing fork. Throws {@link
   * IllegalStateException} (a consensus violation; the fold's frame rolls back) on a regressing or
   * duplicate round.
   */
  static void checkPerasCertMonotonicity(
      Optional<com.zw3rk.bean.consensus.peras.PerasRoundNo> certRound,
      Optional<com.zw3rk.bean.consensus.peras.PerasRoundNo> branchLatest) {
    if (certRound.isPresent()
        && branchLatest.isPresent()
        && certRound.get().compareTo(branchLatest.get()) <= 0) {
      throw new IllegalStateException(
          "Peras cert monotonicity violated on this branch: cert round "
              + certRound.get().unsignedValue()
              + " <= branch latest on-chain round "
              + branchLatest.get().unsignedValue()
              + " (PerasCertValidationFailed)");
    }
  }

  /**
   * Mithril boot stall (2026-11-18): the point the SEEDED state is exactly at — the verified
   * snapshot's AnnTip — while nothing has been folded yet ({@link #currentPoint} {@code null}). The
   * point-exact reads ({@link #lookupAt}, {@link #certStateAt}) answer it from the live state, as
   * they do for {@code currentPoint}; without it the branch ledger gate found no state at the
   * snapshot point and held the first branch of a fresh snapshot boot for ever. Upstream opens the
   * LedgerDB from a snapshot as an empty sequence ANCHORED at the snapshot state, and a lookup of
   * the anchor's point returns that state (ouroboros-consensus 0ce94ef21: Storage/LedgerDB/V2.hs
   * :90-99 {@code initFromSnapshot}, V2/LedgerSeq.hs:508-510 {@code rollback} to the anchor). It is
   * never consulted once a block has been folded.
   */
  private volatile LedgerPoint seedAnchor;

  /**
   * Record the point the seeded state is at (the snapshot AnnTip). Call at boot, before the first
   * {@link #applyBlock}; this is a seed, not a fold. See {@link #seedAnchor}.
   */
  public synchronized void seedAnchor(LedgerPoint point) {
    ledgerState.seedHistoryPoint(point);
    this.seedAnchor = point;
  }

  /** The point the live state is exactly at: the last fold, else the seed anchor, else null. */
  private LedgerPoint liveStatePoint() {
    return currentPoint != null ? currentPoint : seedAnchor;
  }

  /**
   * The chain point this tracker's reward and registration state has actually been folded to, or
   * {@code null} before the first successful apply.
   *
   * <p>Exposed so a caller can establish that the reward-account state, the UTxO and the chain
   * store genuinely agree on one point before treating derived state as reconciled — the forge's
   * mempool-readiness seed needs that, and taking the chain tip alone would name a point the
   * accounts have not reached (#204). {@code synchronized} like every other accessor here: the
   * follow thread advances {@code currentPoint} under this same monitor.
   */
  /**
   * As {@link #appliedPoint()} but without the monitor: the volatile point published at each block
   * commit and rollback. Never blocks behind a fold, so the Leios vote pulse (which also runs on
   * the forge thread) can use it.
   */
  public Optional<LedgerPoint> appliedPointLockFree() {
    return Optional.ofNullable(currentPoint);
  }

  @Override
  public synchronized Optional<LedgerPoint> appliedPoint() {
    return Optional.ofNullable(currentPoint);
  }

  // #31: epoch → the GovActionIds ratified-and-enacted entering that epoch, whose deposits must be
  // returned to their return accounts (the enact counterpart of the expiry return done in
  // LedgerState.tickEpoch).
  //
  // WHO WIRES IT (K-ENACTSEED corrected this comment; it named the wrong condition twice, and the
  // wrong one at :818 below — the divergence is what let the real gap hide): FullNodeMain installs
  // RatifyMonitor::enactedIdsForEpoch iff it could build a RatifyMonitor at all, which needs a
  // governance tracker and a RATIFY seed — a snapshot's decoded gov state, or a conway-genesis
  // beside the shelley genesis carrying the voting thresholds. It is NOT gated on
  // -Dcardano.bean.ratify.enact: that flag gates only whether the candidate PPARAMS are applied to
  // consensus-visible state, while upstream returns an enacted action's deposit regardless
  // (Conway Epoch.hs:314-335). Before K-ENACTSEED the condition was "a snapshot exists", so a
  // from-genesis producer silently kept the default below and never returned an enacted deposit.
  //
  // The default is the honest fail-closed case — a boot with no seed knows of no enactments — and
  // then the deposit is returned later, by the expiry pass, instead of never.
  private LongFunction<Collection<Governance.GovActionId>> enactedIdsForEpoch = e -> List.of();

  /**
   * Epoch → deposits to return because the boundary removed them, other than the enacted and the
   * expired ids themselves: the siblings of an enacted action and the descendants of a removed or
   * expired one. Empty unless the boot wires it; the ledger state alone knows no proposal lineage,
   * so without it those deposits return only when each proposal's own lifetime ends. Evaluated at
   * the same instant as {@link #enactedIdsForEpoch}, so both read the governance state from before
   * that boundary's prune.
   */
  private LongFunction<Collection<Governance.GovActionId>> removedDueToEnactmentForEpoch =
      e -> List.of();

  /**
   * WS58: epoch → the {@code protocol_param_update} maps of the ParameterChange actions enacted
   * entering it, in enactment order. σ applies them at that boundary ({@link
   * LedgerState#applyEnactedParameterUpdates}). Empty unless the boot wires the RATIFY monitor's
   * answer, and evaluated at the same instant as {@link #enactedIdsForEpoch}.
   */
  private LongFunction<List<byte[]>> enactedParameterUpdatesForEpoch = e -> List.of();

  /**
   * WS58: epoch → the treasury withdrawals enacted entering it, per credential (upstream's {@code
   * ensWithdrawals}). σ applies them at that boundary ({@link
   * LedgerState#applyEnactedWithdrawals}). Empty unless the boot wires the RATIFY monitor's answer;
   * evaluated at the same instant as {@link #enactedIdsForEpoch}.
   */
  private LongFunction<Map<com.zw3rk.bean.ledger.conway.Credential, Long>>
      enactedTreasuryWithdrawalsForEpoch = e -> Map.of();

  /**
   * FS-J2: whether any of the four governance sources above was ever installed, so the boundary
   * this tracker folds can differ from the one {@link #tickedView} runs without them. Never reset:
   * a source that was installed and later cleared still leaves this true, which only makes a judge
   * abstain where it could have ruled.
   */
  private boolean governanceInputs;

  /**
   * A14: what the boundary into one epoch takes from governance, as the four sources above will
   * answer it to the fold of that boundary's first block: the enacted ids, the other ids whose
   * deposits return with them, the enacted treasury withdrawals per credential, and the enacted
   * parameter updates.
   */
  public record BoundaryGovernance(
      Collection<Governance.GovActionId> enactedIds,
      Collection<Governance.GovActionId> removedDueToEnactment,
      Map<com.zw3rk.bean.ledger.conway.Credential, Long> treasuryWithdrawals,
      List<byte[]> parameterUpdates) {

    /** The boundary enacts and removes nothing. */
    public static final BoundaryGovernance NONE =
        new BoundaryGovernance(List.of(), List.of(), Map.of(), List.of());

    public BoundaryGovernance {
      enactedIds = List.copyOf(enactedIds);
      removedDueToEnactment = List.copyOf(removedDueToEnactment);
      treasuryWithdrawals =
          java.util.Collections.unmodifiableMap(new java.util.LinkedHashMap<>(treasuryWithdrawals));
      parameterUpdates = List.copyOf(parameterUpdates);
    }
  }

  /**
   * A14: the four answers of {@link BoundaryGovernance} for a boundary this tracker has yet to
   * cross, asked WITHOUT changing whoever answers (production: {@code
   * RatifyMonitor.boundaryGovernanceForEpoch}). Empty when they cannot be known before the fold.
   * Only {@link #tickedView} asks it; the fold keeps asking the four sources.
   */
  private LongFunction<Optional<BoundaryGovernance>> boundaryGovernance = e -> Optional.empty();

  /**
   * A14: wire the side-effect-free answer to what each boundary takes from governance (see {@link
   * #boundaryGovernance}). {@code null} restores none: the view is then run without the governance
   * outcome, as before.
   */
  public synchronized void setBoundaryGovernance(LongFunction<Optional<BoundaryGovernance>> query) {
    this.boundaryGovernance = query == null ? e -> Optional.empty() : query;
  }

  /**
   * WS39: where this LIVE tracker reports what it was told beyond each block, so the settled
   * checkpointer's own tracker can be told the same at the same point. Null on every other tracker.
   */
  private RatifyDecisionLog decisionLog;

  /**
   * P2-A: the shared daemon pool that precomputes epoch reward updates off the fold thread. One
   * pool for every tracker (a per-tracker thread would leak across thousands of unit-test
   * trackers); daemon threads with a distinctive name so a stray never blocks JVM exit.
   */
  private static final AtomicInteger PULSER_THREAD_SEQ = new AtomicInteger();

  private static final ExecutorService REWARD_PULSER_EXECUTOR =
      Executors.newFixedThreadPool(
          Math.max(1, Math.min(2, Runtime.getRuntime().availableProcessors() / 2)),
          runnable -> {
            Thread thread =
                new Thread(
                    runnable, "bean-reward-pulser-" + PULSER_THREAD_SEQ.incrementAndGet());
            thread.setDaemon(true);
            return thread;
          });

  /**
   * P2-A: the in-flight (or completed) background reward precomputation, with the exact inputs it
   * was computed from. Held under this tracker's monitor; the fold thread never reads the {@code
   * future}'s value off-monitor.
   */
  private record PrecomputedRewards(
      LedgerState.RewardComputeInputs inputs, CompletableFuture<RewardsCalculator.Result> future) {}

  /** P2-A: the live precomputation slot, or null when none is armed. Under this monitor. */
  private PrecomputedRewards precomputedRewards;

  /** P2-A: cache outcomes, so tests (and operators) can see the precompute working. */
  private long precomputedRewardHits;

  private long precomputedRewardMisses;

  /** P2-A: how many boundary reward updates came from the background precomputation. */
  synchronized long precomputedRewardHits() {
    return precomputedRewardHits;
  }

  /** P2-A: how many boundary reward updates fell back to the synchronous computation. */
  synchronized long precomputedRewardMisses() {
    return precomputedRewardMisses;
  }

  /**
   * P2-A test seam: whether a precomputation for {@code epoch} is currently armed (in flight or
   * completed and unconsumed). Lets tests deterministically assert reuse across {@link #tickedView}
   * and {@link #applyBlock}, and invalidation on rollback or mutation, without timing flakiness:
   * arming is synchronous under this monitor, only the computation itself runs in the background.
   */
  synchronized boolean hasPrecomputedRewardsForEpoch(long epoch) {
    return precomputedRewards != null
        && !precomputedRewards.future().isCancelled()
        && precomputedRewards.inputs().epoch() == epoch;
  }

  /** The block {@link #applyDecodedBlock} is folding, or null between blocks. */
  private LedgerPoint foldingPoint;

  /** WS39: report this tracker's non-fold inputs to {@code log} (the live tracker only). */
  public synchronized void recordDecisionsInto(RatifyDecisionLog log) {
    this.decisionLog = log;
  }

  /**
   * The σ-fold failure posture (see {@link #recordFoldFailure} / {@link #setFoldFailureEnforce}):
   * MONITOR by default — count + banner + keep folding, because wedging the follow on one payload
   * we cannot decode is worse than a σ that is missing it and says so. {@code
   * -Dcardano.bean.sigma.fold.enforce=true} flips it to ENFORCE for a soak.
   *
   * <p>It is a LOCAL verdict, so it never applies on the certificate-authority fold path ({@link
   * #applyCertifiedBlock}) — there it would wedge the follow on a block a network quorum certified.
   */
  private boolean foldFailureEnforce = Boolean.getBoolean("cardano.bean.sigma.fold.enforce");

  /**
   * The transaction-level projection this fold uses, or {@code null} for the process-wide
   * {@linkplain TxLevelProjection#active() armed} one (the normal case — {@code node-app} arms the
   * Dijkstra projection at boot, and nothing armed means the inert Conway identity). Set explicitly
   * only by a test that wants one tracker to fold differently from the process.
   *
   * <p>Resolved lazily rather than captured at construction, so a tracker built before the boot
   * sequence arms still folds with the armed projection.
   */
  private TxLevelProjection txLevels;

  /**
   * WS44: where the fee a phase-2-invalid transaction forfeited is read — the per-block record the
   * UTxO sink wrote ({@code CollateralFeeRecorder}). {@link CollateralFeeSource#NONE} until the
   * composition root wires the node's store, so an unwired tracker quarantines rather than guess.
   */
  private CollateralFeeSource collateralFees = CollateralFeeSource.NONE;

  /** The missing-record banner is printed once per tracker; the census carries the count. */
  private boolean collateralFeeQuarantineLogged;

  /**
   * Read forfeited collateral fees from {@code source} (null restores {@link
   * CollateralFeeSource#NONE}).
   */
  public synchronized void setCollateralFeeSource(CollateralFeeSource source) {
    this.collateralFees = source == null ? CollateralFeeSource.NONE : source;
  }

  /** Where this tracker reads forfeited collateral fees (a σ-only fold beside it shares it). */
  public synchronized CollateralFeeSource collateralFeeSource() {
    return collateralFees;
  }

  /**
   * Fold this tracker's transactions through {@code levels} instead of the process-wide armed
   * projection. {@code null} restores the armed one. Tests only; production arms once, at boot.
   */
  public synchronized void setTxLevelProjection(TxLevelProjection levels) {
    this.txLevels = levels;
  }

  /** The projection in force for this tracker — the explicit one, else the process's. */
  private TxLevelProjection txLevels() {
    TxLevelProjection explicit = txLevels;
    return explicit != null ? explicit : TxLevelProjection.active();
  }

  /**
   * How often the σ-fold failure banner repeats once the first ones have been printed (mirrors
   * {@code EbFoldingBlockSink.FRONTIER_SKIP_LOG_EVERY}). The banner carries the cause; the count is
   * carried by the census, which the periodic status lines never suppress.
   */
  private static final long FOLD_FAILURE_LOG_EVERY = 1_000;

  /** Start from empty state with no epoch schedule (a fresh chain / unit tests): never ticks. */
  public LedgerStateTracker() {
    this(new LedgerState(), null);
  }

  public LedgerStateTracker(LedgerState ledgerState) {
    this(ledgerState, null);
  }

  /**
   * A schedule-only constructor: freezes + rotates the snapshots at each boundary and enables the
   * undo log, but does <em>not</em> compute live rewards (ticks without a reward update) — for
   * tests and the schedule without the network reward constants.
   */
  public LedgerStateTracker(LedgerState ledgerState, EpochSchedule epochs) {
    this(ledgerState, epochs, 0, 0, 0);
  }

  /**
   * The full live constructor: the {@code epochs} schedule drives the boundary freeze + rotation (+
   * enables the rollback undo log), and the reward constants ({@code slotCoeffInverse = 1/f}, epoch
   * slot length, total ada supply) let it compute + apply the epoch reward update at each boundary.
   */
  public LedgerStateTracker(
      LedgerState ledgerState,
      EpochSchedule epochs,
      long slotCoeffInverse,
      long epochLength,
      long maxSupply) {
    this(ledgerState, epochs, slotCoeffInverse, epochLength, maxSupply, DEFAULT_UNDO_DEPTH_K);
  }

  /**
   * As above, with this network's Ouroboros k as the undo log's depth (K-KPARAM). The log must
   * cover every rollback the committed store admits, so the composition root passes the same k it
   * bounded {@code ChainDb} with — 108 on magic-164, 432 on Preview, 2160 on mainnet/preprod —
   * rather than the compiled mainnet value on every network.
   */
  public LedgerStateTracker(
      LedgerState ledgerState,
      EpochSchedule epochs,
      long slotCoeffInverse,
      long epochLength,
      long maxSupply,
      int undoDepthK) {
    this.ledgerState = ledgerState;
    this.epochs = epochs;
    this.slotCoeffInverse = slotCoeffInverse;
    this.epochLength = epochLength;
    this.maxSupply = maxSupply;
    // sigma-7a: the live follow path this tracker drives parses ONLY Babbage+ blocks (in practice
    // Conway/Dijkstra), and from Babbage cardano-ledger REMOVES the decentralisation parameter at
    // the pparams level -- the getter is hardwired `ppDG = to (const minBound)`
    // (Conway/PParams.hs:855, Dijkstra/PParams.hs:417) -- so the reward update's d is 0 REGARDLESS
    // of what the shelley-genesis JSON carries. musashi's genesis says decentralisationParam = 1
    // (a create-testnet-data default); un-retired it forced eta = 1 and apparent-performance = 1
    // for EVERY pool (Rewards.efficiency / apparentPerformance d >= 0.8 caps), erasing the
    // per-pool block-luck reward variance that orders near-equal pools -- bean's Leios seat table
    // permuted against the network's and every own vote/cert bit named the wrong seat (sigma-7).
    // The offline GenesisStakingReplay replays pre-Babbage epochs by driving LedgerState directly
    // (never through this tracker) and manages d itself per epoch; it is unaffected.
    ledgerState.setDecentralisation(com.zw3rk.bean.ledger.conway.Ratio.ZERO);
    if (epochs != null) {
      ledgerState.enableJournal(undoDepthK);
    }
  }

  /**
   * #166 diagnostic: confirm the overlay-gap rebuild seam (tracker SKIP vs APPLY). Off by default.
   */
  private static final boolean RESUME_DIAG = Boolean.getBoolean("cardano.bean.tracker.resumediag");

  /**
   * #31: wire the gated recurring-enact's enacted-id source — {@code epoch →} the actions enacted
   * entering it, whose deposits {@link #advanceEpochTo} then returns inside the boundary's undo
   * frame. Left at the empty default (monitor-only) keeps the enacted return a no-op.
   */
  public synchronized void setEnactedIdsForEpoch(
      LongFunction<Collection<Governance.GovActionId>> source) {
    this.enactedIdsForEpoch = source;
    this.governanceInputs |= source != null;
  }

  /**
   * CON-15: wire this network's Ouroboros security parameter k so the leadership-settlement
   * frontier is computed as {@code ceil(3k/f)} from the genesis Praos parameters instead of the
   * legacy {@code 3/10 · epochLength} identity (which assumes {@code epochLength == 10k/f} and
   * under-estimates the settlement window on custom devnets). A non-positive value clears the
   * wiring (legacy approximation). The composition root passes the same k it bounded {@code
   * ChainDb} with.
   */
  public synchronized void setSecurityParamK(long k) {
    this.securityParamK = k > 0 ? k : -1;
  }

  /**
   * HC18: wire the randomness stabilisation window {@code ceiling (4k / f)} (slots) that decides
   * whether an epoch has a reward update ({@link #randomnessWindow}). A non-positive value clears
   * it.
   */
  public synchronized void setRandomnessStabilisationWindow(long slots) {
    this.randomnessWindow = slots > 0 ? slots : -1;
  }

  /**
   * Wire the ids whose deposits return at the same boundary as the enacted ones because the
   * boundary removed them: a competitor's enactment (siblings and their descendants), or an expired
   * ancestor (its descendants). Empty keeps the enacted return unchanged.
   */
  public synchronized void setRemovedDueToEnactmentForEpoch(
      LongFunction<Collection<Governance.GovActionId>> source) {
    this.removedDueToEnactmentForEpoch = source;
    this.governanceInputs |= source != null;
  }

  /**
   * WS58: wire the enacted parameter updates σ applies at each boundary (see {@link
   * #enactedParameterUpdatesForEpoch}). Empty keeps σ's parameters as seeded.
   */
  public synchronized void setEnactedParameterUpdatesForEpoch(LongFunction<List<byte[]>> source) {
    this.enactedParameterUpdatesForEpoch = source == null ? e -> List.of() : source;
    this.governanceInputs |= source != null;
  }

  /**
   * WS58: wire the enacted treasury withdrawals σ applies at each boundary (see {@link
   * #enactedTreasuryWithdrawalsForEpoch}). Empty applies none.
   */
  public synchronized void setEnactedTreasuryWithdrawalsForEpoch(
      LongFunction<Map<com.zw3rk.bean.ledger.conway.Credential, Long>> source) {
    this.enactedTreasuryWithdrawalsForEpoch = source == null ? e -> Map.of() : source;
    this.governanceInputs |= source != null;
  }

  /**
   * WS58: the treasury withdrawals enacted entering {@code epoch}, reported to the settled
   * checkpointer's log like the deposit returns.
   */
  private Map<com.zw3rk.bean.ledger.conway.Credential, Long> withdrawalsAtBoundary(long epoch) {
    Map<com.zw3rk.bean.ledger.conway.Credential, Long> withdrawals =
        enactedTreasuryWithdrawalsForEpoch.apply(epoch);
    if (withdrawals == null) {
      withdrawals = Map.of();
    }
    if (decisionLog != null) {
      decisionLog.sigmaTreasuryWithdrawals(foldingPoint, epoch, withdrawals);
    }
    return withdrawals;
  }

  /**
   * WS58: apply the parameter updates enacted entering {@code epoch} to σ, inside the boundary's
   * undo frame. The answer is reported to the settled checkpointer's log like the deposit returns.
   */
  private void applyEnactedParameterUpdates(long epoch) {
    List<byte[]> updates = enactedParameterUpdatesForEpoch.apply(epoch);
    if (decisionLog != null) {
      decisionLog.sigmaParameterUpdates(foldingPoint, epoch, updates);
    }
    if (updates != null && !updates.isEmpty()) {
      ledgerState.applyEnactedParameterUpdates(epoch, updates);
    }
  }

  /**
   * One sample per epoch this tracker crosses, taken after the boundary tick and before the
   * triggering block's transactions. Null unless installed. The callback runs on the fold thread,
   * inside this monitor, and must only read this tracker's ledger state (it may still mutate its
   * OWN private state, as WS89's cert-committee warmer does — see below).
   */
  @FunctionalInterface
  public interface EpochBoundaryObserver {
    void onBoundary(long enteredEpoch, long slot, RewardsCalculator.Result update);
  }

  private EpochBoundaryObserver epochBoundaryObserver;

  /**
   * Install or clear the boundary observer. {@code null} unless a soak installs one, or — in
   * production — {@code LeiosBootWiring#ledgerCertVerifier} warms the Leios certificate committee's
   * cache here (WS89): that cache can only ever be built while this tracker is in the committee's
   * epoch or the one before, so a from-genesis refold that crosses epochs far faster than the
   * node's periodic wall-clock warmer must catch each one synchronously, in-fold, right here. One
   * slot only — a caller that needs a second observer on the same tracker must compose both into
   * one.
   */
  public synchronized void setEpochBoundaryObserver(EpochBoundaryObserver observer) {
    this.epochBoundaryObserver = observer;
  }

  /**
   * Enacted ids plus {@code removedDueToEnactment}, for the one {@code returnProposalDeposits}
   * step. The enacted source is applied first so its parameter-update side effect keeps today's
   * timing. An empty removal source returns the enacted collection as-is.
   */
  private Collection<Governance.GovActionId> depositsReturnedAtBoundary(long epoch) {
    Collection<Governance.GovActionId> enacted = enactedIdsForEpoch.apply(epoch);
    Collection<Governance.GovActionId> removed = removedDueToEnactmentForEpoch.apply(epoch);
    if (decisionLog != null) {
      decisionLog.sigmaDepositReturns(foldingPoint, epoch, enacted, removed);
    }
    if (removed == null || removed.isEmpty()) {
      return enacted == null ? List.of() : enacted;
    }
    List<Governance.GovActionId> ids = new ArrayList<>();
    if (enacted != null) {
      ids.addAll(enacted);
    }
    ids.addAll(removed);
    return ids;
  }

  /**
   * Called once the deposit return is in the balances the pulser must see, and before this block's
   * transactions are folded. Conway calls it after {@code returnEnactedProposalDeposits} (SNAP
   * already ran; cardano-ledger {@code a8202cd7f3} {@code Epoch.hs:376} is after {@code :331}). W36
   * calls it after SNAP, which on that arm is after the return. The monitor re-reads stake into the
   * freeze it already stored. It does not replace that freeze's governance.
   */
  private java.util.function.LongConsumer afterEpochTick = epoch -> {};

  public synchronized void setAfterEpochTick(java.util.function.LongConsumer hook) {
    this.afterEpochTick = hook == null ? epoch -> {} : hook;
  }

  /**
   * L-RWPP: an enact sink applied {@code enactedPParams} (a served Conway positional array) as the
   * pparams in force from {@code epochInForce} on; hand its ρ/τ/a₀/nOpt to the reward calculation,
   * which uses them for the reward of {@code epochInForce} and later (see {@link
   * LedgerState#stageRewardParams}). An unchanged enactment is a no-op. An array that cannot be
   * decoded leaves the parameters as they were and says so — the reward update then keeps the
   * previous values, which is what happened before this sink existed.
   */
  public synchronized void stageEnactedRewardParams(long epochInForce, byte[] enactedPParams) {
    if (decisionLog != null) {
      decisionLog.sigmaStageRewardParams(currentPoint, epochInForce, enactedPParams);
    }
    try {
      ledgerState.stageRewardParams(
          epochInForce,
          com.zw3rk.bean.ledger.conway.SnapshotLoader.rewardParamsFromArray(enactedPParams));
    } catch (RuntimeException e) {
      LOG.log(
          System.Logger.Level.WARNING,
          "L-RWPP: enacted pparams for epoch "
              + epochInForce
              + " carry no readable reward parameters; the reward update keeps the previous"
              + " rho/tau/a0/nOpt: "
              + e);
    }
  }

  @Override
  public void applyBlock(LedgerPoint point, byte[] rawBlock) {
    applyBlock(point, rawBlock, List.of());
  }

  /**
   * #167 — apply a rolled-forward ranking block <em>together with</em> the transaction bodies of
   * the Endorser Block(s) it anchors (Linear Leios). Folds each EB tx body, then the RB (its epoch
   * tick, then its own txs), all inside the SAME undo frame — so an EB-carried stake / pool /
   * delegation cert counts toward σ exactly like an RB-carried one, and a reorg reverses both
   * together.
   *
   * <p>Without this override the tracker inherited the {@link BlockSink} default 3-arg (which drops
   * the EB txs, RB-only), so an EB-carried delegation was invisible to leadership σ — the CertState
   * twin of the from-genesis-utxo-eb-gap the UTxO sink fixed in #129/#131, blocking #114 (a
   * delegation that lands in an EB must count). Off the Leios path the follow feeds an empty EB
   * list (leios-wire NONE ⇒ no EB txs), so this is byte-for-byte the prior RB-only fold.
   *
   * <p>Each EB tx body is folded through {@link #applyTxBody} — the same defensive, best-effort
   * path as an RB tx (a decode failure is caught + skipped, never stalling the follow); the demo
   * wire's synthetic EB payloads simply do not decode as Conway txs and are skipped. Order is
   * upstream's (WS92): the EB txs onto the unticked parent state, THEN the epoch tick, THEN the
   * RB's own txs — so a closure certified by the first block of an epoch lands in the epoch that
   * ends, as in ouroboros-consensus {@code Forker.hs:651-662}. (An upstream CertRB carries no RB
   * txs, {@code Shelley/Ledger/Forge.hs:132-142}, so the RB/EB order only matters at the tick.)
   */
  @Override
  public void applyBlock(LedgerPoint point, byte[] rawBlock, List<byte[]> endorserBlockTxBodies) {
    // Decode the block, then fold it through the shared core below — passing no precomputed body so
    // it derives ConwayShapedBody.of inside the undo frame, exactly as before. R2 C-2/R3 C-2: the
    // fold runs under this monitor; the core returns the captured Peras epoch snapshot as a LOCAL
    // (only after commitBlock succeeds) and the caller fires it AFTER the monitor exits.
    PerasEpochSnapshot pending;
    synchronized (this) {
      pending =
          applyDecodedBlock(
              point, BlockView.decode(rawBlock), null, endorserBlockTxBodies, FoldAuthority.LOCAL);
    }
    firePerasEpochTransition(pending);
  }

  /**
   * <b>The certificate wins, here too.</b> Fold a certifying RB and the closure of the EB a network
   * quorum certified — the same fold as {@link #applyBlock(LedgerPoint, byte[], List)} with one
   * difference: the σ-fold ENFORCE posture does not apply, so a transaction this fold cannot apply
   * is counted in the census and skipped, never rethrown.
   *
   * <p>ENFORCE is a LOCAL VERDICT mechanism ("stop at the first divergence rather than measure
   * it"), and letting a local verdict veto a quorum-certified closure is precisely what {@code
   * EbFoldingBlockSink#foldOnCertificate} exists to stop. Left in force here it did worse than the
   * silent divergence that fix removed: the UTxO sink skips the undecodable entry while σ rethrows,
   * the composite rolls the frame back, the follower is re-presented the same CertRB, and it
   * crash/reconnect loops for ever — a wedged producer instead of a drifting one.
   *
   * <p>The exemption is deliberately narrow. It covers the whole block, because a rethrow anywhere
   * inside this frame unwinds the certified closure with it, and it covers ONLY this entry point:
   * an ordinary block presented through {@link #applyBlock} keeps the full enforce contract.
   *
   * <p><b>Every route that folds a certified closure comes through here</b> — including Gate B's
   * agreement (FOLD) and the settled-frontier skip, which an earlier revision left on {@link
   * #applyBlock}. That was wrong, and the reasoning is worth keeping because it is easy to
   * re-derive: a Gate B FOLD verdict is a statement about GATE B's validator, not about whether
   * this fold can apply the same bytes, and skipping Gate B is no statement at all. The two
   * validators are independent — Gate B can accept a closure whose entries this fold cannot decode,
   * and below the settled frontier Gate B never runs, so this may be σ's FIRST look at it. The
   * authority follows the CERTIFICATE, never Gate B's opinion or its absence. Routing any certified
   * fold back through {@link #applyBlock} reinstates the crash/reconnect loop above, and on the
   * FOLD route that is the common path, not an edge case.
   */
  @Override
  public void applyCertifiedBlock(
      LedgerPoint point, byte[] rawBlock, List<byte[]> certifiedClosure) {
    PerasEpochSnapshot pending;
    synchronized (this) {
      pending =
          applyDecodedBlock(
              point, BlockView.decode(rawBlock), null, certifiedClosure, FoldAuthority.CERTIFICATE);
    }
    firePerasEpochTransition(pending);
  }

  /**
   * Who decides whether a transaction this fold cannot apply refuses the whole block: bean alone
   * ({@link #LOCAL} — the σ-fold ENFORCE posture may rethrow) or a network quorum's certificate
   * ({@link #CERTIFICATE} — it never may). See {@link #applyCertifiedBlock}.
   */
  private enum FoldAuthority {
    LOCAL,
    CERTIFICATE
  }

  /**
   * Fast-restart parallel-replay seam (part 3): fold a block whose decode was precomputed off the
   * fold thread. A {@code decoded} carrier reuses its shared {@link BlockView} + {@link
   * ConwayBlockBody} (byte-identical to {@link #applyBlock} — the same {@code
   * ConwayShapedBody.of(view)} object the serial fold would build); a {@code !decoded} carrier (or
   * one with no view) re-decodes via {@link #applyBlock}, reproducing the serial path exactly. Only
   * ever driven on the boot-replay thread.
   */
  @Override
  public void applyDecoded(PreDecodedBlock pre) {
    if (!pre.decoded() || pre.view() == null) {
      applyBlock(pre.point(), pre.rawBlock(), pre.endorserBlockTxBodies());
      return;
    }
    PerasEpochSnapshot pending;
    synchronized (this) {
      pending =
          applyDecodedBlock(
              pre.point(),
              pre.view(),
              txLevels != null ? null : pre.body(),
              pre.endorserBlockTxBodies(),
              FoldAuthority.LOCAL);
    }
    firePerasEpochTransition(pending);
  }

  /**
   * The shared fold core of {@link #applyBlock} — folds one decoded block's stake-side state into
   * the running {@link LedgerState}. {@code providedBody}, when non-null, is the block's
   * already-decoded {@link ConwayShapedBody} body (the parallel-replay fast path); when {@code
   * null} the body is derived here via {@code ConwayShapedBody.of(block)} <em>inside</em> the undo
   * frame, byte-for-byte as the pre-part-3 code did (so a malformed body still rolls the frame back
   * precisely). Every step — the parse guard, per-point idempotency, EB fold, epoch-boundary tick,
   * per-tx fold, commit — is identical whichever way the body arrives.
   */
  /**
   * Caller holds this tracker's monitor (the apply wrappers synchronize, then fire the returned
   * Peras snapshot outside it). Returns the epoch-transition snapshot to provision, as a LOCAL —
   * captured only AFTER {@code commitBlock()} succeeds (R3 C-2: a block that throws anywhere below
   * returns nothing, so no uncommitted epoch can leak into the live resolver) — or null when this
   * block crossed no epoch boundary (or tracking/dry-run suppresses it).
   */
  private PerasEpochSnapshot applyDecodedBlock(
      LedgerPoint point,
      BlockView block,
      ConwayBlockBody providedBody,
      List<byte[]> endorserBlockTxBodies,
      FoldAuthority authority) {
    // Conway and Dijkstra share the Praos header + the first four Conway body segments (Dijkstra
    // appends two Leios StrictMaybe cert segments, which ConwayBlockBody.decode ignores by reading
    // by index). On a from-genesis Dijkstra net (magic-164) the staking-ledger tracker MUST fold
    // both — skipping non-Conway blocks froze the CertState at the genesis seed, so every
    // registered
    // pool read back registered=false / σ=0 and the node could never be VRF-elected (leios-m8
    // §Stage
    // 1; the graft's textual auto-merge regressed this to master's Conway-only gate).
    if (!block.isParsed()) {
      return null; // skip eras bean does not parse; fold Conway AND Dijkstra (the Leios RB era)
    }
    // Idempotent per point: ignore a block at or before the point we've already folded. This also
    // guards the EB fold below — the EB certs of an already-folded RB must never be double-applied.
    if (currentPoint != null && point.slot() <= currentPoint.slot()) {
      // DEF-3 (mirror of SnapshotUtxoLsm.applyDiff): the guard compares slots, but LedgerPoint
      // carries a hash. A DIFFERENT block at the CURRENT slot with no intervening rollbackTo is
      // not re-delivery — it is a multi-leader slot being folded without the fork switch that
      // must precede it (a fork switch calls rollbackTo, which moves currentPoint back below this
      // slot, so the legitimate path never reaches here). Silently discarding it would let a
      // wrong σ/CertState persist unseen; fail loud instead. The same point re-delivered
      // (catch-up→live overlap / batch re-fetch) remains legitimate and is skipped.
      if (point.slot() == currentPoint.slot() && !point.equals(currentPoint)) {
        throw new IllegalStateException(
            "applyBlock: a different block at the current slot ("
                + point
                + " vs already-applied "
                + currentPoint
                + ") with no intervening rollbackTo — same-slot fork folded without a switch");
      }
      // L-TRACK: the same hash-blindness one slot down (SnapshotUtxoLsm.applyDiff's second half).
      // An earlier block is normally re-delivery of one we folded, but the slot test alone cannot
      // tell it from a block we NEVER folded, whose certificates, withdrawals and stake flow would
      // then be lost from σ for good. Inside the undo journal's window every folded block has a
      // frame, so absence proves novelty; below it we cannot tell, and those stay skipped.
      if (point.slot() < currentPoint.slot() && ledgerState.journalProvesNovel(point)) {
        throw new IllegalStateException(
            "applyBlock: a block at an earlier slot ("
                + point
                + ", current "
                + currentPoint
                + ") that this tracker never applied — not re-delivery but σ loss; a fork switch"
                + " must call rollbackTo before its blocks fold");
      }
      if (RESUME_DIAG) {
        LOG.log(
            System.Logger.Level.WARNING,
            String.format(
                "[tracker] SKIP slot %d (currentPoint=%d)", point.slot(), currentPoint.slot()));
      }
      return null;
    }
    if (RESUME_DIAG && currentPoint == null) {
      LOG.log(
          System.Logger.Level.WARNING,
          String.format("[tracker] FIRST APPLY at slot %d", point.slot()));
    }
    // A1/STATE-01: the point we roll the CertState back to if ANY step below throws after the frame
    // is opened — the parent (the last committed block). Captured before beginBlock, so a
    // decode/mutation failure leaves the state bit-for-bit at the parent and currentPoint
    // untouched.
    final LedgerPoint priorPoint = currentPoint;
    // R3 C-2: the epoch this block ENTERS from — compared after commitBlock below to decide whether
    // this committed block crossed a boundary. Captured as a local; never stored in shared state.
    final long epochBeforeBlock = ledgerState.currentEpoch();
    // Open this block's undo frame, fold a certified EB's closure onto the UNTICKED parent state,
    // then cross any epoch boundary the block passes BEFORE folding its own transactions (the new
    // mark is frozen from the prior epoch's final state, matching the ledger's TICK) — all recorded
    // into the frame so a reorg undoes the whole block precisely.
    ledgerState.beginBlock(point, priorPoint);
    foldingPoint = point;
    try {
      // WS92: the closure of the EB this block certifies (or anchors) belongs to the epoch of the
      // block that ANNOUNCED it, not to this block's. Upstream applies it onto the parent's
      // unticked ledger state and only then tickThenApply-s the CertRB (ouroboros-consensus
      // 27fa649 Storage/LedgerDB/Forker.hs:651-662, reapply :574-594, V2/LedgerSeq.hs:298-311;
      // Shelley/Ledger/Leios.hs:150-159), so when the CertRB opens a new epoch the boundary's
      // SNAP freezes the closure's stake flow into the mark and its fees into ssFee (cardano-ledger
      // a8202cd7f3 Shelley/Rules/Snap.hs:80,96,101). Folding it after the tick put it in the next
      // epoch: magic-164 epoch 33, pool 0505176e's two delegators 10,398,843 lovelace high each.
      // Each EB tx body is folded like an RB tx via applyTxBody — its stake certs into
      // CertState/σ, its input/output flow into the incremental stake, its fee into the reward pot
      // (#167). Empty off the Leios path (leios-wire NONE), so this loop is inert there.
      if (endorserBlockTxBodies != null) {
        // D12 review: a frame that folds closure bodies pins no boundary view (see advanceEpochTo).
        closureFolded = !endorserBlockTxBodies.isEmpty();
        if (decisionLog != null && !endorserBlockTxBodies.isEmpty()) {
          decisionLog.sigmaClosure(point, endorserBlockTxBodies); // WS95: the settled σ checks it
        }
        foldClosureEntries(point, endorserBlockTxBodies, authority);
      }
      advanceEpochTo(point.slot(), block.isDijkstra());
      // Count this block toward its producer's per-epoch tally (nesBcur), after any boundary tick
      // so
      // it lands in the epoch it belongs to. The producer's pool id is hash224(issuer cold vkey).
      // The issuer comes from the typed header the block was decoded with, so the fold agrees with
      // the ChainSync and BlockFetch paths on every header form they admit.
      ledgerState.recordBlock(block.header().issuerVkeyHash());
      // Conway, a legacy segregated Dijkstra ranking block, or a CIP-176 non-segregated Dijkstra
      // body (a single block_body element) — ConwayShapedBody dispatches on the shape. A raw
      // bodySegments() decode indexed segment [1] on the one-element non-segregated body and threw
      // AIOOBE, re-wedging catch-up at the Conway→Dijkstra fork (#184). Part 3: reuse the body the
      // parallel replay already decoded off the fold thread, else derive it here (byte-identical).
      // The body is decoded under this tracker's own projection: the Dijkstra decoder that judges
      // whether a transaction decodes at all is then the one that folds it below. A transaction
      // no era decoder reads refuses the block here (ConwayBlockBody#pair), and the catch below
      // rolls the frame back.
      ConwayBlockBody body =
          providedBody != null ? providedBody : ConwayShapedBody.of(block, false, txLevels());
      for (ConwayBlockBody.BlockTransaction bt : body.transactions()) {
        if (!bt.decoded() && !txLevels().claimsRawParts(bt.bodyBytes(), bt.witnessBytes())) {
          // A transaction of a Dijkstra block that the Dijkstra decoder reads and the projection
          // does not claim. A body with key 23–27 is claimed and folded by applyTxBody through
          // levelsOf. From W36 a guarding redeemer (tag 6) is claimed too, and from W41 so are
          // Plutus V4 witness scripts, so those bodies fold below instead of being counted. What
          // remains is a novelty the projection does not fold. It is not a decode failure — a
          // transaction no era decoder reads refuses the block in ConwayBlockBody#pair and never
          // reaches this loop — so the block stands, and σ must know what it is missing: nothing
          // of this transaction — its certificates, registrations, pool params, withdrawals, fee
          // or input/output flow — is in the stake state, and the fold never revisits it. Count
          // it here, with mutated=false
          // (nothing was touched: this fold has not run a single mutation for this transaction).
          // The census is monotone, so sigmaDependentStateReady() stays false and leadership stays
          // vetoed until a clean refold — which is the correct posture, because σ really is wrong.
          // This source is the census drop. It is not the Conway probe line, which fires first and
          // is re-judged before anything is counted.
          recordFoldFailure(
              "RB tx (Conway refused the body; the level projection did not claim it)",
              ledgerState.undoMark(),
              false,
              bt.decodeFailure(),
              authority);
          continue;
        }
        if (bt.valid()) {
          applyTxBody(bt.bodyBytes(), bt.decoded() ? bt.tx() : null, "RB tx", authority);
        } else {
          // #159: a phase-2-INVALID tx still mutates the UTxO via its collateral (the off-heap UTxO
          // sink consumes the collateral inputs + produces the collateral-return output). The
          // incremental stake (σ's UTxO half) must mirror that or it drifts from the UTxO — the
          // valid-only fold dropped the stake-bearing collateral returns, under-counting σ.
          applyInvalidCollateral(point, bt.bodyBytes(), bt.decoded() ? bt.tx() : null, authority);
        }
      }
      // R2 NEW C-1: branch-scoped Peras cert monotonicity, enforced HERE (the branch-stateful
      // fold) before commit — the branch latest is this tracker's state after any fork-point
      // rollback, threaded forward by each folded block's record below. A regressing/duplicate
      // cert throws inside the frame, so the block rolls back unadopted. Fetch-time validation
      // deliberately does NOT know this (a competing fork's ancestor round differs from the
      // adopted tip's).
      if (perasTrackingEnabled) {
        checkPerasCertMonotonicity(
            perasCertRoundOfBlock(block), latestPerasCertOnChainRoundLocked());
      }
      ledgerState.commitBlock();
      currentPoint = point;
      // Peras P5: rollback-coupled on-chain cert round, recorded only after the commit above
      // (a block whose fold throws never reaches here) and only when tracking is enabled.
      notePerasCertFromFoldedBlock(point, block);
      // R3 C-2: capture the Peras epoch-transition snapshot ONLY NOW — after commitBlock and the
      // monotonicity check above succeeded — as a local returned to the unsynchronized wrapper.
      // A block that threw earlier (regressing cert, malformed body, ...) never reaches here, so
      // no uncommitted epoch leaks into the live resolver (the R2 pendingPerasEpoch bug).
      PerasEpochSnapshot committedTransition =
          !dryRunning
                  && perasTrackingEnabled
                  && ledgerState.currentEpoch() != epochBeforeBlock
              ? capturePerasEpochSnapshot(point.slot())
              : null;
      // P2-A: the live block-adoption path re-arms the background reward precomputation once this
      // epoch's pulser has started (a no-op before the randomness window or on identical inputs).
      maybeStartRewardPrecompute(point.slot());
      return committedTransition;
    } catch (RuntimeException | Error e) {
      // A1/STATE-01: a decode/mutation throw after beginBlock (e.g. a malformed body reaching
      // ConwayShapedBody.of AFTER recordBlock mutated) must leave NO partial state. Undo this
      // block's still-open frame — rollbackTo(priorPoint) reverses the open frame first, then any
      // committed block newer than the parent (there is none — this is the newest), so the
      // CertState
      // lands exactly at the parent. currentPoint is left unchanged, so the follow loop's retry
      // re-applies the block cleanly. Rethrow so NodeFollower also rewinds the composite + ChainDb.
      ledgerState.rollbackTo(priorPoint);
      throw e;
    } finally {
      foldingPoint = null;
      closureFolded = false;
    }
  }

  /**
   * Fold one transaction into the running state: its input/output flow into the incremental stake,
   * and its stake-side certificates into the delegation/registration/pool maps. Package-visible for
   * unit testing without a full block.
   *
   * <p><b>#173 — accept both EB wire shapes (the CertState twin of the UTxO sink's #172-B fix).</b>
   * An RB tx (and our own EB forge / the #167 vectors) hands a bare {@code transaction_body}
   * <b>map</b>; the Leios EB layer instead diffuses <b>standalone Conway transactions</b> ({@code
   * serialize' tx = [body, witness_set, valid, auxiliary_data]}, a CBOR <b>array</b> — the form
   * {@link ConwayTx#decodeTransaction} and {@code UtxoBlockDiff.applyEndorserTx} document). The
   * prior fold assumed the map form and called {@code decodeBody} unconditionally, so a standalone
   * transaction threw {@code "expected major type 5 but found major type 4"} — which the
   * best-effort catch then <em>silently swallowed</em>, dropping every EB-carried delegation /
   * pool-reg from σ / CertState (invisible to leadership). We now sniff the top-level CBOR major
   * type: an <b>array</b> is a standalone tx (recover its body bytes + {@code is_valid}); a
   * <b>map</b> is a bare body (always valid). {@code applyTransaction} keys on the body, so the
   * fold is identical once the body is recovered.
   *
   * <p><b>Below W42, a standalone entry with {@code is_valid = false} is refused, not folded as
   * collateral (WS44).</b> No below-W42 Dijkstra rule admits it: {@code decodeDijkstraTopTx} fails
   * with "Value `false` not allowed for `isPhase2Valid`" (cardano-ledger {@code a8202cd7f3} {@code
   * Dijkstra/Tx.hs:154}); phase-2 invalidity is a block-level {@code invalid_transactions} set,
   * which reaches σ through {@link #applyInvalidCollateral} instead. The UTxO fold refuses the same
   * entry below W42 ({@code UtxoBlockDiff.applyEndorserTx}, P2b) and governance does not table it,
   * so σ skips it and counts the skip. Under W42 this method is not the closure path: {@link
   * #foldW42ClosureEntry} folds {@code is_valid = false} as the parent's collateral, and the fee is
   * the UTxO sink's record. Folding that collateral below W42 consumed stake the UTxO sink left
   * unspent and accrued {@code total_collateral} the ledger never collected.
   *
   * <p><b>Atomic + counted, not silent.</b> A failure is caught and the transaction is skipped — it
   * must never propagate out and stall the follow loop (cf. {@link GovernanceTracker}; a synthetic
   * magic-164 EB payload that hash-verifies but is not a Conway tx is simply skipped). But a
   * skipped body is <em>not</em> free: the fold advances past it and never revisits it, so its
   * delegations, registrations, pool params, retirements, withdrawals and UTxO flow are missing
   * from σ forever. Every skip therefore goes through {@link #recordFoldFailure}, which (a) unwinds
   * any partial mutation through the block's undo journal so the skip really is all-or-nothing, and
   * (b) counts it into the {@link SigmaFoldCensus} the node's periodic status lines report. The
   * prior code printed one {@code System.err} line and moved on, which is why an EB-carried
   * delegation could go missing from σ unnoticed (see the #173 paragraph above — the same catch
   * swallowed it).
   */
  synchronized void applyTxBody(byte[] bodyBytes) {
    applyTxBody(bodyBytes, "tx", FoldAuthority.LOCAL);
  }

  /**
   * Fold a certified closure's entries onto the current state, in order: the one loop the block
   * fold and the judge's ticked view (Q8) share, so they cannot drift apart.
   */
  private void foldClosureEntries(
      LedgerPoint point, List<byte[]> entries, FoldAuthority authority) {
    for (byte[] ebBody : entries) {
      if (LeiosPrototype.active().atLeast(LeiosPrototype.W42)) {
        foldW42ClosureEntry(point, ebBody, authority);
      } else {
        applyTxBody(ebBody, "EB tx", authority);
      }
    }
  }

  /**
   * One W42 closure entry. It is a 4-element {@code block_transaction}. {@code is_valid = false}
   * folds the parent's collateral, the same path a ranking block uses, and does not apply outputs,
   * certificates, or withdrawals. A 3-element or bare entry throws, and the block frame rolls back:
   * the closure is not applied in part. Below W42 {@link #applyTxBody} still opens the mempool
   * envelope.
   */
  private void foldW42ClosureEntry(LedgerPoint point, byte[] entry, FoldAuthority authority) {
    ConwayBlockBody.BlockTransaction bt = ConwayBlockBody.decodeBlockTransaction(entry, txLevels());
    if (bt.valid()) {
      applyTxBody(bt.bodyBytes(), bt.decoded() ? bt.tx() : null, "EB tx", authority);
    } else {
      applyInvalidCollateral(point, bt.bodyBytes(), bt.decoded() ? bt.tx() : null, authority);
    }
  }

  /**
   * As {@link #applyTxBody(byte[])}, naming the fold the body came from so a census entry is
   * actionable, and who may refuse the whole block if it cannot be folded. {@code "RB tx"} — a
   * transaction of a ranking block the network accepted: a failure is unambiguously a bean-side σ
   * hole. {@code "EB tx"} — an Endorser-Block-carried body (#167): a real one is equally
   * load-bearing for σ, but the {@code --leios-wire demo} wire also diffuses synthetic payloads
   * that were never Conway transactions, so the label is what lets an operator tell "the demo wire
   * is noisy" from "we are dropping chain transactions". {@code authority} is bean's own ENFORCE
   * posture ({@link FoldAuthority#LOCAL}) or a network quorum's certificate, which never refuses —
   * see {@link #applyCertifiedBlock}.
   */
  private synchronized void applyTxBody(byte[] bodyBytes, String source, FoldAuthority authority) {
    applyTxBody(bodyBytes, null, source, authority);
  }

  /**
   * As {@link #applyTxBody(byte[], String, FoldAuthority)}, reusing an already-decoded {@code
   * Transaction} when the caller holds one (a block transaction the block decode admitted): the
   * single-level branch folds it directly instead of calling {@code ConwayTx.decodeBody(rawBody)}
   * again, and the certificate scan is skipped when it carries none.
   */
  private synchronized void applyTxBody(
      byte[] bodyBytes, Transaction preDecoded, String source, FoldAuthority authority) {
    // The savepoint for this transaction's mutations inside the block's undo frame, taken BEFORE
    // any decode so a mid-mutation throw can be unwound precisely (see recordFoldFailure).
    final int mark = ledgerState.undoMark();
    boolean mutated = false;
    try {
      // A Dijkstra sub_transactions hierarchy cannot go through ConwayTx.decodeTransaction — the
      // Conway decoder refuses body key 23 — so the standalone envelope is opened STRUCTURALLY
      // first. On magic-164 the key-23 payload arrived on the EB route (a standalone transaction)
      // two hours before it arrived in a ranking block, so without this the σ fold would still
      // count a drop for exactly the shape the UTxO sink now folds, and the two halves would
      // disagree. Mirrors UtxoBlockDiff.openEnvelope, as isCborArray already mirrors its twin.
      TxLevelProjection levelsProj = txLevels();
      // One structural envelope opening per EB entry: the body bytes and the is_valid flag come
      // out of this single TxEnvelope.read instead of the body + isValid double parse.
      StandaloneTxEnvelope.Opened opened = StandaloneTxEnvelope.tryOpen(bodyBytes);
      byte[] rawBody = opened == null ? null : opened.rawBody();
      ConwayTx.DecodedTransaction standalone = null;
      boolean foldsAsLevels = rawBody != null && levelsProj.foldsAsLevels(rawBody);
      if (foldsAsLevels) {
        // Dijkstra top-level `is_valid=false` is a decode failure upstream
        // (decodeDijkstraTopTx: "Value `false` not allowed"), not a collateral fold. Failing here
        // keeps σ off the collateral branch below, matching the UTxO path.
        if (rawBody != bodyBytes && !opened.valid()) {
          throw new IllegalStateException(
              "applyTxBody: Dijkstra hierarchy entry carries is_valid=false, which no Dijkstra"
                  + " transaction rule admits (phase-2 invalidity is a block-level"
                  + " invalid_transactions index set)");
        }
      } else if (preDecoded == null && StandaloneTxEnvelope.isCborArray(bodyBytes)) {
        // Standalone transaction wire form [body, witness_set, valid, aux] — recover the body bytes
        // and its is_valid flag (Dijkstra drops the flag ⇒ decodeTransaction defaults valid=true).
        // The envelope was already split by tryOpen above, so decode from its parts directly.
        // Skipped when the caller already decoded the body (preDecoded): the block decode admitted
        // it, so the refusal check below cannot fire.
        ConwayTx.DecodedTransaction decoded =
            opened != null && opened.parts() != null
                ? ConwayTx.decodeTransactionParts(opened.parts())
                : ConwayTx.decodeTransaction(bodyBytes);
        if (!decoded.valid()) {
          // WS44: refused before any mutation (a clean drop), exactly as the UTxO fold refuses it.
          throw new IllegalStateException(
              "applyTxBody: Endorser-Block closure entry carries is_valid=false, which no Dijkstra"
                  + " transaction rule admits (phase-2 invalidity is a block-level"
                  + " invalid_transactions index set)");
        }
        standalone = decoded;
        rawBody = decoded.rawBody();
      } else if (preDecoded == null) {
        // Bare transaction body map (an RB tx / our own EB forge / #167 vectors) — always valid.
        rawBody = bodyBytes;
      }
      // else: the caller already decoded the body — the structural rawBody from tryOpen stands.
      // Every branch above either proved the entry valid or threw.
      if (foldsAsLevels) {
        // A body the projection folds through levelsOf: a sub_transactions hierarchy, or a
        // single-level body carrying key 24, 25, 26 or 27. Decode every level and every level's
        // stake certificates BEFORE touching the state (the same decode-then-mutate discipline the
        // single-level branch below uses), then fold them. See #applyHierarchy for the rules.
        List<TxLevelProjection.TxLevel> levels = levelsProj.levelsOf(rawBody);
        List<StakeDelegationCerts.TxStakeCerts> certsPerLevel = new ArrayList<>(levels.size());
        for (TxLevelProjection.TxLevel level : levels) {
          // A level without certificates contributes nothing: skip the body-map walk.
          certsPerLevel.add(
              level.tx().certificates().isEmpty()
                  ? StakeDelegationCerts.TxStakeCerts.EMPTY
                  : StakeDelegationCerts.fromTxBody(level.rawBody()));
        }
        mutated = true; // everything below mutates; a throw past here needs the undo unwind
        applyHierarchy(levels, certsPerLevel);
      } else {
        // The standalone branch already decoded this exact body (strict verdict rules, which the
        // re-read's LENIENT rules can only agree with past that admission); reuse it instead of
        // decoding the same bytes a second time. A caller-held decode wins over both.
        Transaction tx;
        if (preDecoded != null) {
          tx = preDecoded;
        } else if (standalone != null) {
          tx = standalone.body();
        } else {
          tx = ConwayTx.decodeBody(rawBody);
        }
        // A certificate-free body contributes no stake certs: skip the body-map walk.
        StakeDelegationCerts.TxStakeCerts certs =
            tx.certificates().isEmpty()
                ? StakeDelegationCerts.TxStakeCerts.EMPTY
                : StakeDelegationCerts.fromTxBody(rawBody);
        mutated = true; // everything below mutates; a throw past here needs the undo unwind
        ledgerState.applyTransaction(tx);
        ledgerState.accrueFees(tx.fee()); // fees fund the next epoch's reward pot
        // A-MED-17a: a valid tx's treasury_donation (tx body key 22) accrues into the pending
        // donation pot, which the epoch boundary moves into the treasury (cardano-ledger
        // updateTreasuryDonation + EPOCH casTreasury <>~ utxosDonation). Dropping it drifted the
        // live treasury permanently low by Σ donations.
        ledgerState.accrueTreasuryDonation(tx);
        if (certs.hasLedgerEffect()) {
          ledgerState.applyStakeCerts(certs);
        }
      }
    } catch (RuntimeException e) {
      recordFoldFailure(source, mark, mutated, e, authority);
    }
  }

  /**
   * Fold one Dijkstra {@code sub_transactions} hierarchy into the stake state — the σ half of the
   * D-series apply increment, measured against cardano-ledger @ {@code 9edd1c664…} (the deployed
   * Musashi pin; {@code lode/plan/dijkstra-sub-transaction-fold.md}).
   *
   * <p><b>Every level, in fold order.</b> Sub levels first, in CBOR wire order, then the parent
   * ({@code Rules/Ledger.hs:373-387} + {@code Rules/SubLedgers.hs:128-135}, a sequential {@code
   * foldM} over the whole {@code LedgerState}). Order matters here in a way it does not for the
   * UTxO half: the certificate state is threaded level to level.
   *
   * <p><b>Per level:</b> the input/output flow into the incremental stake, the treasury donation
   * ({@code Rules/SubUtxo.hs:276} — a sub level may carry key 22), and the stake-side certificates
   * ({@code Rules/SubLedger.hs:259}, SUBCERTS). Governance proposal deposits come along inside
   * {@code LedgerState.applyTransaction}, keyed by {@code tx.txId()} — which for a sub level is the
   * SUB body's id, exactly as {@code Rules/SubLedger.hs:270} builds its {@code GovEnv}.
   *
   * <p><b>The fee is the parent's, once.</b> A {@code sub_transaction_body} cannot carry key 2 at
   * all and its UTXO rule is the fee-free {@code updateUTxOStateNoFees} ({@code
   * Shelley/Rules/Utxo.hs:602}), so the fee is taken from the fee-bearing level rather than summed
   * — a zero default would be right today and a silent double-count the day a projection changed.
   *
   * <p><b>Sub-level withdrawals and certificates, by generation.</b> From {@code prototype-2026w36}
   * on a sub level's withdrawal is taken inside {@code applyTransaction} (E16), and its
   * certificates are applied below, before the next level runs (T15): the Leios testnet's ledger
   * {@code d93c6546}, the pin {@code a8202cd7f3} and {@code cardano-ledger-conway-1.22.1.0} all
   * carry a sub level's certificate state into the next level and the parent ({@code
   * Rules/Ledger.hs:401-467}; the relays {@code :421-424}). The {@code prototype-2026w35} ledger
   * ({@code f3104f00}) neither takes a sub-level withdrawal nor keeps a valid parent's sub-level
   * certificate state ({@code Rules/Ledger.hs:390}, {@code :414}, {@code :455}), so the projection
   * refuses such a w35 hierarchy (#204) and this fold counts it instead. It does not reproduce the
   * upstream survival of SUBCERTS/SUBGOV past an {@code is_valid=false} parent: that arm is
   * unreachable in bean (a hierarchy needing phase-2 is deferred wholesale), so it stays deferred
   * rather than being implemented from a reading.
   *
   * <p>Mutation only: the caller decodes the levels and their certificates first and raises its
   * {@code mutated} flag immediately before calling, so a decode failure leaves the state untouched
   * and a mutation failure unwinds to the caller's mark rather than being mis-reported as a clean
   * skip.
   */
  private void applyHierarchy(
      List<TxLevelProjection.TxLevel> levels,
      List<StakeDelegationCerts.TxStakeCerts> certsPerLevel) {
    for (int i = 0; i < levels.size(); i++) {
      TxLevelProjection.TxLevel level = levels.get(i);
      ledgerState.applyTransaction(level.tx());
      if (level.feeBearing()) {
        ledgerState.accrueFees(level.tx().fee());
      }
      ledgerState.accrueTreasuryDonation(level.tx());
      StakeDelegationCerts.TxStakeCerts certs = certsPerLevel.get(i);
      if (certs.hasLedgerEffect()) {
        ledgerState.applyStakeCerts(certs);
      }
    }
  }

  /**
   * The single exit for a transaction the stake fold could not apply — the point that used to be a
   * bare {@code System.err} line.
   *
   * <p><b>Behaviour, and why (matching the house pattern).</b> Fail-closed on the live follow path
   * is not an option: this catch also sees genuinely-foreign payloads (the Leios demo wire diffuses
   * synthetic EB bodies that are not Conway transactions), and a bean-side decoder gap at a hard
   * fork would throw on a block the whole network accepted — {@link #applyDecodedBlock} would roll
   * back and rethrow, the follower would rewind, refetch the same block and throw again, wedging
   * every bean node simultaneously. That is the failure the WP9 closure-fetch fallback was built to
   * avoid (banner + fold body-only rather than park). So the default is <b>monitor</b>: drop the
   * transaction, keep the follow alive, and make the divergence loud and <em>countable</em>. The
   * enforce half of the Gate B pattern is available behind {@link #setFoldFailureEnforce} / {@code
   * -Dcardano.bean.sigma.fold.enforce} (default off, for a soak that wants to stop at the first
   * divergence rather than measure it) — but only under {@link FoldAuthority#LOCAL}: a
   * quorum-certified closure is folded in monitor whatever the posture ({@link
   * #applyCertifiedBlock}).
   *
   * <p><b>All-or-nothing.</b> {@code mutated} is set only once decoding has fully succeeded, so a
   * decode-phase failure never touched the state. A mutation-phase failure (a bug in {@code
   * applyTransaction} / {@code applyStakeCerts}, or a cert shape they mishandle) is unwound to
   * {@code mark} through the block's undo journal — the same inverse closures a reorg uses. On the
   * live path the journal is always enabled, so this always succeeds; where it cannot (an
   * unjournalled tracker), the failure is counted as {@code PARTIAL} — σ is then internally
   * inconsistent, and the census says so rather than pretending the transaction was merely skipped.
   */
  private void recordFoldFailure(
      String what, int mark, boolean mutated, RuntimeException e, FoldAuthority authority) {
    boolean clean = !mutated || ledgerState.undoToMark(mark);
    if (dryRunning) {
      // Q8: a closure entry the judge's ticked view could not fold. The view is undone whole and
      // is not the fold: it must neither count a drop in the census (monotone, it quarantines the
      // node) nor refuse. The fold of the real block reports the same entry itself.
      return;
    }
    String at = currentPoint == null ? "origin" : String.valueOf(currentPoint.slot());
    String reason = what + " @ " + at + ": " + e;
    SigmaFoldCensus census = ledgerState.sigmaFoldCensus();
    long total = clean ? census.recordDropped(reason) : census.recordPartial(reason);
    if (foldFailureEnforce && authority == FoldAuthority.LOCAL) {
      throw e; // ENFORCE (opt-in): applyDecodedBlock rolls the frame back and rewinds the follow
    }
    // On FoldAuthority.CERTIFICATE the rethrow is skipped whatever the posture: a network quorum
    // certified this closure, and a local verdict that refuses it wedges the follow on a block the
    // network accepted (see #applyCertifiedBlock). The census entry above is the whole report.
    // The failure-site line carries the CAUSE, which is worth printing once and then sampling —
    // repeating one decoder gap ten thousand times is the log-noise problem the census replaces
    // (cf. EbFoldingBlockSink's FRONTIER_SKIP_LOG_EVERY). The count itself is never suppressed: the
    // node's periodic status lines re-report the census on every tick for as long as it runs.
    if (total > FOLD_FAILURE_LOG_EVERY && total % FOLD_FAILURE_LOG_EVERY != 0) {
      return;
    }
    LOG.log(
        System.Logger.Level.WARNING,
        String.format(
            "⚠️ σ DIVERGENCE: %s failed to fold and was DROPPED; the fold is CONTINUING%s. Its"
                + " delegations / registrations / pool params / withdrawals / UTxO flow are"
                + " missing from σ and are never retried. σ-fold drops so far: %d. Cause: %s",
            what,
            clean ? "" : " — and it was PARTIALLY APPLIED, so σ is now internally inconsistent",
            total,
            e));
  }

  /**
   * The σ-fold census for this tracker's state — how many transactions the stake fold (this tracker
   * and the boot replay that seeded the same {@link LedgerState}) failed to apply. Read by the
   * node's periodic status lines; the whole point of the counter is that it outlives the log line.
   */
  public synchronized SigmaFoldCensus sigmaFoldCensus() {
    return ledgerState.sigmaFoldCensus();
  }

  /**
   * Whether this state may drive leadership and stateful admission. Follow remains live after a
   * fold gap, but the monotone census quarantines every σ-dependent decision until a deterministic
   * restart/refold publishes a fresh, clean tracker.
   */
  public boolean sigmaDependentStateReady() {
    return ledgerState.sigmaFoldCensus().clean();
  }

  /**
   * Flip the σ-fold failure posture: {@code false} (the default) = MONITOR — count, banner, and
   * keep folding; {@code true} = ENFORCE — rethrow, so {@link #applyDecodedBlock} rolls the block
   * back and the follow rewinds rather than carrying a known-divergent σ. Mirrors Gate B's
   * monitor/enforce split; enforce is owner-gated because it can stall the follow on a payload we
   * simply cannot decode.
   *
   * <p>It governs {@link #applyBlock} only. {@link #applyCertifiedBlock} always monitors, for the
   * same reason Gate B's rejection no longer drops a certified closure.
   */
  public synchronized void setFoldFailureEnforce(boolean enforce) {
    this.foldFailureEnforce = enforce;
  }

  // The structural EB-payload seam (StandaloneTxEnvelope) — isCborArray / body / isValid used to
  // live here as three private statics. They moved out unchanged when the governance fold needed
  // exactly the same answers for exactly the same payloads: two copies of "what is the body, and is
  // it valid?" is how the two folds would drift apart on one certified EB.

  /**
   * #159: fold a phase-2-invalid tx's collateral into the incremental stake (the off-heap UTxO sink
   * applies it; σ must mirror it). Only the collateral moves — no regular outputs, no certificates.
   * Defensive (best-effort, like {@link #applyTxBody}): a decode failure must never stall the
   * follow — but it is counted, not swallowed. Dropping a collateral fold desynchronises σ's UTxO
   * half from the off-heap UTxO sink, which DOES apply it: the exact #159 drift class.
   *
   * <p>For a Dijkstra {@code sub_transactions} hierarchy the collateral is the <b>parent's
   * alone</b> and there is nothing else to fold: the parent's {@code is_valid} reaches every sub
   * level through {@code SubLedgerEnv} ({@code Rules/Ledger.hs:384} → {@code
   * Rules/SubLedger.hs:291}) and {@code dijkstraSubUtxoTransition} returns the state unchanged when
   * it is false ({@code Rules/SubUtxo.hs:265-278}), while a {@code sub_transaction_body} cannot
   * carry collateral at all (keys 13/16/17 are refused at decode). Mirrors {@code
   * UtxoBlockDiff.applyLevels}'s invalid arm.
   */
  private synchronized void applyInvalidCollateral(
      LedgerPoint point, byte[] bodyBytes, Transaction preDecoded, FoldAuthority authority) {
    final int mark = ledgerState.undoMark();
    boolean mutated = false;
    try {
      Transaction tx;
      byte[] txId;
      if (txLevels().foldsAsLevels(bodyBytes)) {
        List<TxLevelProjection.TxLevel> levels = txLevels().levelsOf(bodyBytes);
        TxLevelProjection.TxLevel parent = levels.get(levels.size() - 1); // last in fold order
        tx = parent.tx();
        txId = parent.txId();
      } else if (preDecoded != null) {
        tx = preDecoded;
        // The record accessor hands out the decoded id array itself (no copy, no second hash
        // pass): the pre-decoded transaction was built from these same bytes.
        txId = tx.txId();
      } else {
        tx = ConwayTx.decodeBody(bodyBytes);
        // The decoded transaction carries its own id (Blake2b-256 of these same bytes): no
        // second hash pass.
        txId = tx.txId();
      }
      mutated = true;
      ledgerState.applyInvalidTransactionCollateral(tx);
      accrueForfeitedCollateral(point, tx, txId);
    } catch (RuntimeException e) {
      recordFoldFailure("invalid-tx collateral", mark, mutated, e, authority);
    }
  }

  /**
   * WS44: the forfeited collateral is fee income ({@code utxosFees <> collAdaBalance},
   * cardano-ledger {@code a8202cd7f3} {@code Babbage/Rules/Utxo.hs:494,499}), and its amount is the
   * collateral inputs' coin resolved in the UTxO minus the return ({@code
   * Babbage/Collateral.hs:30-41}), which only the UTxO sink can compute. It records the amount per
   * block ({@link CollateralFeeSource}); this reads it. {@code total_collateral} (key 17) is not
   * used: when it is absent — the preprod case of WS35 — it said nothing, and the fee pot, the
   * reward pot and every reward came up short.
   *
   * <p>A missing record is never guessed: σ quarantines instead ({@link #quarantineMissingFee}).
   */
  private void accrueForfeitedCollateral(LedgerPoint point, Transaction tx, byte[] txId) {
    Transaction.Collateral col = tx.collateral();
    if (col == null || col.inputs().isEmpty()) {
      return; // no collateral input, nothing forfeited (upstream refuses it: NoCollateralInputs)
    }
    java.util.OptionalLong fee = collateralFees.collateralFee(point.hash(), txId);
    if (fee.isPresent()) {
      ledgerState.accrueFees(fee.getAsLong());
      return;
    }
    if (dryRunning) {
      // Q8: the judge's view runs before the certifying block is adopted, so the UTxO sink has not
      // recorded this fee (it keys it by that block's hash, which the view does not have). Neither
      // guess it nor write the census: the view is withheld (see dryRunUnresolved).
      dryRunUnresolved = true;
      return;
    }
    quarantineMissingFee(point, txId);
  }

  /**
   * No record for a forfeited collateral: σ's fee pot is short by an unknown amount, so every
   * reward computed from it would be wrong. Count it in the σ census as a partial fold — which is
   * what quarantines σ-dependent decisions ({@link #sigmaDependentStateReady()}: the forge veto
   * {@code ProducerWiring.composeSigmaReadiness} and the mempool's admission gate) while the follow
   * stays live — and say so loudly once. Never throws: the follow must not stop on it, whatever the
   * σ-fold posture.
   */
  private void quarantineMissingFee(LedgerPoint point, byte[] txId) {
    if (dryRunning) {
      return; // never from the judge's dry run: the census is monotone and not journalled
    }
    String reason =
        "collateral fee of phase-2-invalid tx "
            + HexFormat.of().formatHex(txId)
            + " in block "
            + point
            + " was never recorded by a UTxO sink — fee pot short by an unknown amount";
    ledgerState.sigmaFoldCensus().recordPartial(reason);
    if (!collateralFeeQuarantineLogged) {
      collateralFeeQuarantineLogged = true;
      LOG.log(
          System.Logger.Level.WARNING,
          "🚨 σ QUARANTINED: "
              + reason
              + ". Following continues; leadership and σ-dependent admission stay vetoed until a"
              + " fold with the record (a restart after the UTxO sink has recorded it, or the"
              + " from-genesis re-fold) publishes a clean tracker.");
    }
  }

  /**
   * Runaway-loop backstop for {@link #advanceEpochTo} (MEDIUM-07): a never-legitimate epoch gap.
   */
  private static final long MAX_EPOCH_ADVANCE = 100_000L;

  /**
   * Freeze + rotate the stake snapshots for every epoch boundary between the current epoch and the
   * epoch of {@code slot}. A no-op without an epoch schedule or before the snapshots are seeded (a
   * fresh chain / unit test). Normally advances by one epoch; the loop also handles a multi-epoch
   * gap (e.g. resuming after downtime). Package-visible for unit testing without a full block.
   */
  synchronized void advanceEpochTo(long slot) {
    advanceEpochTo(slot, true);
  }

  /**
   * As {@link #advanceEpochTo(long)}, knowing whether the block that crosses the boundary is a
   * Dijkstra block (WS92). Upstream the EPOCH rule is the era's (cardano-ledger {@code d93c6546}
   * {@code Conway/Rules/Epoch.hs:290,333} vs {@code Dijkstra/Rules/Epoch.hs:194-195,233-239}), and
   * the first block of an epoch is in that epoch's era, so Dijkstra's order applies only when the
   * network is W36 AND this block is a Dijkstra block; a Conway block on a W36 network (magic-164
   * epochs 0-3) crosses with Conway's order. {@code dijkstraBlock = true} (the one-argument form)
   * leaves the generation alone to decide, as before WS92. A multi-epoch gap crosses every
   * intermediate boundary with this block's era — exact unless the gap spans the hard fork itself.
   */
  synchronized void advanceEpochTo(long slot, boolean dijkstraBlock) {
    if (epochs == null || ledgerState.currentEpoch() < 0) {
      return;
    }
    // D12: a handle on the transition is kept only for a fold that crosses exactly one boundary,
    // never for the dry run of tickedView (that transition is undone: nothing of it happened), and
    // never for a frame that folded a certified closure first: the closure's withdrawals drained
    // accounts of the parent state the handle is addressed by, so parent balances plus the handle's
    // credits would overstate them. The judge then abstains, as before D12.
    final long fromEpoch = ledgerState.currentEpoch();
    final LedgerPoint boundaryParent = currentPoint;
    final Map<com.zw3rk.bean.ledger.conway.Credential, Long> creditTap =
        epochs.epochOf(slot) == fromEpoch + 1
                && !dryRunning
                && !closureFolded
                && boundaryParent != null
            ? new java.util.HashMap<>()
            : null;
    RewardsCalculator.Result update;
    ledgerState.tapRewardCredits(creditTap);
    try {
      update = crossBoundaries(slot, dijkstraBlock);
    } finally {
      ledgerState.tapRewardCredits(null);
    }
    // C-4/R2 NEW C-2/R3 C-2: a completed epoch transition re-provisions Peras epoch contexts.
    // NEVER on a dry run (tickedView's transition is undone — the live resolver must not mutate).
    // R3: NO snapshot is captured or stored here — advanceEpochTo runs mid-fold, before the
    // block's monotonicity check and commitBlock, so anything captured now could leak from a
    // block that later throws. applyDecodedBlock captures the snapshot as a local AFTER commit
    // (comparing against its pre-block epoch) and the wrapper fires it outside this monitor.
    if (creditTap != null && ledgerState.currentEpoch() == fromEpoch + 1) {
      pinBoundaryView(
          new BoundaryViewHandle(
              fromEpoch,
              fromEpoch + 1,
              boundaryParent,
              slot,
              update == null ? Map.of() : java.util.Collections.unmodifiableMap(update.rewards()),
              creditTap));
    }
  }

  /**
   * P2-A: arm (or keep) the background precomputation of this epoch's reward update, once the
   * reward pulser has definitively started for it. Called at the end of {@link #applyDecodedBlock}
   * with the just-committed slot: when that slot already lies past {@code firstSlotOf(epoch) +
   * randomnessWindow}, every later last-block slot of this epoch does too, so the boundary that
   * ends this epoch will compute an update — and the inputs it will use ({@link
   * LedgerState#captureRewardComputeInputs}) are already stable (the {@code go} snapshot, its
   * frozen parameters, {@code nesBprev}, the frozen fee pot and the in-force reward params no
   * longer change mid-epoch; only the live fee accrual and {@code nesBcur} move, and neither enters
   * the update). Before the window, arming would waste CPU on an update HC18 never applies.
   * Re-arming with identical inputs is a no-op (the first future is kept); changed inputs cancel
   * the stale future and launch a new one. Only the fold thread calls this, under this monitor.
   */
  private void maybeStartRewardPrecompute(long committedSlot) {
    if (epochs == null || maxSupply <= 0 || ledgerState.currentEpoch() < 0) {
      return;
    }
    long epoch = ledgerState.currentEpoch();
    boolean pulsed =
        randomnessWindow <= 0
            || RewardsCalculator.rewardPulserStarted(
                committedSlot, epochs.firstSlotOf(epoch), randomnessWindow);
    if (!pulsed) {
      return;
    }
    Optional<LedgerState.RewardComputeInputs> opt = ledgerState.captureRewardComputeInputs();
    if (opt.isEmpty()) {
      return;
    }
    LedgerState.RewardComputeInputs inputs = opt.get();
    if (precomputedRewards != null && precomputedRewards.inputs().matches(inputs)) {
      return;
    }
    if (precomputedRewards != null) {
      precomputedRewards.future().cancel(false);
    }
    CompletableFuture<RewardsCalculator.Result> future =
        CompletableFuture.supplyAsync(
            () ->
                RewardsCalculator.compute(
                    inputs.go(),
                    inputs.poolParams(),
                    inputs.blocksPrevEpoch(),
                    inputs.pots(),
                    inputs.feePot(),
                    inputs.rewardParams(),
                    slotCoeffInverse,
                    epochLength,
                    maxSupply),
            REWARD_PULSER_EXECUTOR);
    precomputedRewards = new PrecomputedRewards(inputs, future);
  }

  /**
   * P2-A: the epoch's reward update for a boundary {@link #crossBoundaries} is about to tick — from
   * the background precomputation when it is armed for exactly the inputs the synchronous {@link
   * LedgerState#computeRewardUpdate} would use now, else synchronously. The precomputation runs the
   * same pure {@link RewardsCalculator#compute} over the same inputs, so a consumed hit is
   * bit-for-bit the synchronous update. A {@code dryRunning} ({@link #tickedView}) consume keeps
   * the slot armed, so the immediately following {@link #applyDecodedBlock} hits the same completed
   * future with no recomputation; a live consume evicts it (the 80-180 MB map must not outlive its
   * boundary). Any failure or mismatch falls back to the synchronous computation. Only the fold /
   * dry-run paths call this, under this monitor.
   */
  private RewardsCalculator.Result resolveRewardUpdate(boolean pulsed) {
    if (maxSupply <= 0 || !pulsed) {
      return null;
    }
    Optional<LedgerState.RewardComputeInputs> current = ledgerState.captureRewardComputeInputs();
    if (precomputedRewards != null
        && current.isPresent()
        && precomputedRewards.inputs().matches(current.get())) {
      try {
        RewardsCalculator.Result result = precomputedRewards.future().join();
        precomputedRewardHits++;
        if (!dryRunning) {
          precomputedRewards = null;
        }
        return result;
      } catch (CompletionException | CancellationException e) {
        // The background computation failed or was cancelled: fall through to synchronous.
      }
    }
    precomputedRewardMisses++;
    if (!dryRunning) {
      precomputedRewards = null;
    }
    return ledgerState.computeRewardUpdate(slotCoeffInverse, epochLength, maxSupply).orElse(null);
  }

  /** The body of {@link #advanceEpochTo}; returns the last reward update it applied, or null. */
  private RewardsCalculator.Result crossBoundaries(long slot, boolean dijkstraBlock) {
    long target = epochs.epochOf(slot);
    // MEDIUM-07: runaway-loop backstop. A single advance never legitimately crosses many epochs
    // (blocks are minutes apart, so per-call target-currentEpoch is 0..a few; even resuming from a
    // snapshot seeds currentEpoch first). A header with an implausible slot (e.g. 2^63) would make
    // epochOf(slot) astronomically large and spin this loop ~2^63/epochLength times. The live path
    // already rejects such a slot upstream (HeaderSlotBound); this is defence-in-depth for any
    // replay/apply path that reaches here without that gate. 100000 epochs (~1370y on mainnet) can
    // never be a real gap, so it cannot break from-genesis catch-up (which advances per block).
    long epochGap = target - ledgerState.currentEpoch();
    if (epochGap > MAX_EPOCH_ADVANCE) {
      throw new IllegalStateException(
          "advanceEpochTo: implausible epoch gap "
              + epochGap
              + " for slot "
              + slot
              + " — the slot bound should have rejected this upstream");
    }
    // Ledger EPOCH transitions apply per boundary crossed, in one call — the pinned contract
    // (`advancesEpochAtBoundaries`, `advanceEpochToRejectsAnImplausibleSlotGap`, the A14
    // governance-outcome tests): each crossed boundary owes its EPOCH transition (reward update,
    // snapshot rotation, enacted returns, governance outcomes), and a legitimate multi-epoch
    // advance completes in one call. CON-13's upstream single-transition rule governs the Praos
    // NONCE folds — see `GenesisVrfReplay.tickTo`, `PeerHeaderValidator.tickTo`,
    // `HeaderMonitor`'s tick and `BlockProducer` — not the ledger EPOCH rule (upstream's own
    // NEWEPOCH no-ops on multi-epoch jumps rather than single-stepping, so single-stepping here
    // would not be upstream-exact either).
    RewardsCalculator.Result lastUpdate = null;
    // HC18: the last block folded in the epoch being completed — the parent of the crossing block
    // for the first boundary; a further boundary of a multi-epoch advance completes an epoch with
    // no block at all.
    long lastBlockSlot = currentPoint == null ? Long.MIN_VALUE : currentPoint.slot();
    boolean lastBlockKnown = currentPoint != null;
    while (ledgerState.currentEpoch() < target) {
      // Compute the epoch's reward update from the pre-tick state (go snapshot + nesBprev + pots),
      // then tick — applying it, freezing the new mark (now reflecting credited rewards) and
      // rotating. Without the reward constants (maxSupply == 0) we tick without an update. HC18:
      // nor when the epoch's last block lies inside the randomness stabilisation window — no
      // pulser started upstream, so NEWEPOCH applies none (RewardsCalculator.rewardPulserStarted).
      // Without the window, or before this tracker has folded a block, every boundary computes
      // one, as before.
      boolean pulsed =
          randomnessWindow <= 0
              || !lastBlockKnown
              || RewardsCalculator.rewardPulserStarted(
                  lastBlockSlot, epochs.firstSlotOf(ledgerState.currentEpoch()), randomnessWindow);
      RewardsCalculator.Result update = resolveRewardUpdate(pulsed);
      lastBlockSlot = Long.MIN_VALUE;
      lastUpdate = update;
      // #31: return the deposits of gov actions ENACTED entering this epoch — the ratification
      // counterpart of tickEpoch's expiry return. Either way it is inside this block's undo frame
      // (reorg-reversible — advanceEpochTo runs between beginBlock and commitBlock).
      //
      // enactedIdsForEpoch is LIVE, not inert, on any boot that has a RATIFY seed (see the field's
      // javadoc for the exact condition): RatifyMonitor returns the candidate's real ids even in
      // monitor mode, so the W36 pre-tick evaluation below is real behaviour. K-ENACTSEED corrected
      // "unconditionally" here: until it landed, the wiring required a SNAPSHOT, so on the
      // from-genesis magic-164 producer this call really was a no-op and 2 × 100 000 ADA of enacted
      // deposits were never returned. Two earlier drafts of this comment each named a different
      // wrong condition; the field's javadoc is now the single statement of it.
      //
      // WHERE it sits relative to the freeze is the network's EPOCH rule (see LedgerState.tickEpoch
      // for both revisions). The epoch ARGUMENT is the same in both arms — the epoch being entered
      // — and only the evaluation TIME moves: under W36 the ids must be known BEFORE the tick,
      // because the deposits have to be back in the accounts the freeze reads. That makes
      // RatifyMonitor.enactedIdsForEpoch compute its candidate against pre-boundary balances rather
      // than post-boundary ones; neither timing is upstream-exact (upstream RATIFY consumes a DRep
      // pulser snapshotted a boundary earlier), and the pre-tick one is the only one consistent
      // with returning those deposits before the freeze. The W35 arm's timing is left exactly as
      // deployed.
      //
      // The generation is read off the ledger state, not off LeiosPrototype.active() directly, so
      // the two halves of one boundary can never disagree: a state folding W36 while this call site
      // read W35 would return the enacted deposits on the far side of the freeze from every other
      // boundary effect. In production the state carries no override and the two are identical.
      if (ledgerState.leiosPrototype().atLeast(LeiosPrototype.W42) && dijkstraBlock) {
        // Dijkstra Epoch.hs:191-214 — return enacted ∪ removedDueToEnactment before SNAP.
        // Dropping the tracked entry is bean's deposit-obligation update, and it happens in
        // that return, so the obligation moves before the freeze too.
        // WS58: Dijkstra Epoch.hs:176-177 applies the enacted treasury withdrawals between POOLREAP
        // and the deposit returns, so the tick takes them too.
        long entering = ledgerState.currentEpoch() + 1;
        Collection<Governance.GovActionId> returned = depositsReturnedAtBoundary(entering);
        ledgerState.tickEpoch(update, withdrawalsAtBoundary(entering), returned, true);
        // WS58: the pparams the boundary put in force (Dijkstra Epoch.hs:187). No stake moves.
        applyEnactedParameterUpdates(ledgerState.currentEpoch());
        // SNAP just froze the mark from the pre-body ledger. Stake in the pulser for this epoch
        // is that mark; the enacted ids above already came from the previous pulser.
        afterEpochTick.accept(ledgerState.currentEpoch());
      } else {
        // WS92: Conway's order, named explicitly — on a W36 network the generation alone would
        // pick Dijkstra's, which is wrong for a Conway-era boundary.
        ledgerState.tickEpoch(update, Map.of(), List.of(), false);
        // WS58: Conway Epoch.hs:303-304 — applyEnactedWithdrawals, after SNAP and POOLREAP and
        // before returnProposalDeposits (:332-333), so the pulser below sees the credits.
        ledgerState.applyEnactedWithdrawals(withdrawalsAtBoundary(ledgerState.currentEpoch()));
        // Conway Epoch.hs:289 then :331-357 — SNAP already ran inside the tick. The return,
        // and the obligation drop fused with it, follow the freeze. :376 snapshots the pulser
        // after that return, so re-read stake into the freeze already stored. The governance
        // snapshot is unchanged.
        ledgerState.returnEnactedProposalDeposits(
            depositsReturnedAtBoundary(ledgerState.currentEpoch()));
        // WS58: the pparams the boundary put in force (Conway Epoch.hs:327). No stake moves.
        applyEnactedParameterUpdates(ledgerState.currentEpoch());
        afterEpochTick.accept(ledgerState.currentEpoch());
      }
      EpochBoundaryObserver observer = epochBoundaryObserver;
      if (observer != null) {
        // After the tick, including the W35 post-SNAP deposit return, and before this block's txs.
        observer.onBoundary(ledgerState.currentEpoch(), slot, update);
      }
    }
    return lastUpdate;
  }

  /**
   * How many boundaries' handles are pinned (D12): only the newest is useful (the judge reads the
   * boundary just crossed), and each holds a reward map of 80-180 MB at mainnet size.
   */
  public static final int BOUNDARY_VIEWS_RETAINED = 1;

  /**
   * D12: the handles on the real transitions this tracker folded, newest last. Copy-on-write behind
   * one reference, so {@link #boundaryView} takes no monitor and the fold publishes with one
   * volatile write; at most {@link #BOUNDARY_VIEWS_RETAINED} entries, so what they hold (the reward
   * update's map, by reference) is bounded and released by eviction.
   */
  private final java.util.concurrent.atomic.AtomicReference<BoundaryViewHandle[]> boundaryViews =
      new java.util.concurrent.atomic.AtomicReference<>(new BoundaryViewHandle[0]);

  /**
   * Test seam (package-private): run inside {@link #tickedView}'s dry run, after the transition and
   * before its undo. Null in production.
   */
  volatile Runnable dryRunFaultForTest;

  /** True while {@link #tickedView} runs its transition, which is undone. Under this monitor. */
  private boolean dryRunning;

  /**
   * Q8: set when the dry run met a fact only the real fold can supply (the fee of a forfeited
   * collateral, recorded by the UTxO sink once the block is adopted). The view is then not shown:
   * the judge abstains on everything that reads the state after the transition, rather than judge
   * on a fee pot short by an unknown amount. Under this monitor.
   */
  private boolean dryRunUnresolved;

  /** True while the open frame has folded closure bodies onto the parent. Under this monitor. */
  private boolean closureFolded;

  private void pinBoundaryView(BoundaryViewHandle handle) {
    BoundaryViewHandle[] held = boundaryViews.get();
    java.util.List<BoundaryViewHandle> next = new java.util.ArrayList<>(held.length + 1);
    for (BoundaryViewHandle h : held) {
      // The same boundary folded again (a re-apply after a rollback): the newest replaces it.
      if (!(h.enteredEpoch() == handle.enteredEpoch() && h.parent().equals(handle.parent()))) {
        next.add(h);
      }
    }
    next.add(handle);
    while (next.size() > BOUNDARY_VIEWS_RETAINED) {
      next.remove(0);
    }
    boundaryViews.set(next.toArray(new BoundaryViewHandle[0]));
  }

  @Override
  public Optional<BoundaryViewHandle> boundaryView(long enteredEpoch, LedgerPoint parent) {
    if (parent == null) {
      return Optional.empty();
    }
    for (BoundaryViewHandle h : boundaryViews.get()) {
      if (h.enteredEpoch() == enteredEpoch && h.parent().equals(parent)) {
        return Optional.of(h);
      }
    }
    return Optional.empty();
  }

  @Override
  public void rollbackTo(LedgerPoint point) {
    if (point == null) {
      return;
    }
    // R2 C-2/L-3.2/R3 C-2: a rollback that crosses an epoch boundary returns its provisioning
    // snapshot as a LOCAL from under the monitor; fire it outside (see rollbackToLocked).
    PerasEpochSnapshot pending;
    synchronized (this) {
      pending = rollbackToLocked(point);
    }
    firePerasEpochTransition(pending);
  }

  /**
   * The rollback body; caller holds this monitor. Returns the provisioning snapshot to fire
   * outside the monitor when this rollback crossed an epoch boundary, else null.
   */
  private PerasEpochSnapshot rollbackToLocked(LedgerPoint point) {
    long epochBefore = ledgerState.currentEpoch();
    // Precise undo: reverse every block newer than the point (plan item 4), then track the point so
    // a re-apply of the rolled-back range is not skipped by the idempotency guard.
    ledgerState.rollbackTo(point);
    // Peras P5: the on-chain cert round is rollback-coupled with the folded chain — entries at
    // slots after the rollback point belong to the abandoned fork and must not survive it.
    perasCertRoundBySlot.tailMap(point.slot(), false).clear();
    syncPerasCheckpointRoundLocked();
    if (currentPoint == null || point.slot() < currentPoint.slot()) {
      currentPoint = point;
    }
    // R2 C-2/L-3.2/R3 C-2: rolling back across an epoch boundary re-provisions the rolled-back
    // epoch's Peras contexts — captured here as a local, fired outside the monitor by rollbackTo.
    PerasEpochSnapshot rollbackTransition =
        !dryRunning
                && perasTrackingEnabled
                && epochBefore >= 0
                && ledgerState.currentEpoch() != epochBefore
            ? capturePerasEpochSnapshot(point.slot())
            : null;
    // P2-A: rollback invalidates any armed precomputation unconditionally — the inputs it was
    // captured from may no longer hold, and re-checking pulsing against the rewound point is
    // exactly what the next applyDecodedBlock re-arm does if it is still past the window.
    if (precomputedRewards != null) {
      precomputedRewards.future().cancel(false);
      precomputedRewards = null;
    }
    return rollbackTransition;
  }

  /**
   * FS-J2: the state a block judge reads, as the fold of the block at {@code request.slot()} will
   * find it after the epoch transition and before that block's transactions, without this tracker
   * moving.
   *
   * <p><b>The same transition.</b> This calls {@link #advanceEpochTo}, the method the fold calls,
   * inside {@link LedgerState#dryRun}'s scratch undo frame: the reward update is computed and paid,
   * the snapshots rotate, retired pools are reaped and their deposits refunded, expired proposal
   * deposits return and the donations reach the treasury, exactly as {@link #applyBlock} will do
   * it. The answers are copied out and the frame is undone. Nothing here computes a reward or a
   * refund of its own.
   *
   * <p><b>What it leaves out, and why.</b> The fold also asks the RATIFY monitor what the boundary
   * enacts ({@link #enactedIdsForEpoch}, {@link #removedDueToEnactmentForEpoch}, {@link
   * #enactedTreasuryWithdrawalsForEpoch}, {@link #enactedParameterUpdatesForEpoch}), reports its
   * answers to the settled checkpointer ({@link #decisionLog}) and calls {@link #afterEpochTick}
   * and the boundary observer. Each of those changes state outside this tracker (the monitor stores
   * a pulser freeze on the first question it is asked for an epoch), so the dry run asks none of
   * them.
   *
   * <p><b>The governance outcome (A14).</b> In their place the dry run takes the same four answers
   * from {@link #boundaryGovernance}, a question that changes nothing, when the state crosses one
   * boundary and that question has an answer: the enacted treasury withdrawals then leave the
   * treasury and the returned proposal deposits enter the accounts (or the treasury, for a return
   * account that is not registered), exactly as the fold will do it, and the view says so ({@link
   * TickedLedgerView#governanceOutcome}). Without an answer the dry run runs with the empty sources
   * an unwired tracker has; the view says so ({@link TickedLedgerView#governanceInputs}) and names
   * the accounts a returned proposal deposit can still credit, and the judge abstains on those and
   * on the treasury.
   *
   * <p><b>Cost.</b> One epoch transition: on mainnet the reward update over the {@code go} snapshot
   * and a freeze of the live stake, the same work the fold then does again. Once per boundary a
   * synchronous judge crosses.
   *
   * <p><b>Locks.</b> The governance outcome is asked before this tracker's monitor is taken, and
   * used only if the tracker has not moved in between: its source takes its own monitor and reads
   * the governance state, and a judge on another thread holding this monitor while it waits for
   * those would invert the order the fold takes them in.
   *
   * @return empty when there is no schedule, the state is not seeded, the slot is not past a
   *     boundary this tracker has yet to cross, the journal is off, or the transition threw an
   *     exception. An {@link Error} in the dry run is reported to {@code NodeFatal} and rethrown:
   *     its undo may not have completed, so the live state is not known to be the chain's.
   */
  @Override
  public Optional<TickedLedgerView> tickedView(TickedLedgerView.Request request) {
    LongFunction<Optional<BoundaryGovernance>> query = null;
    long askedFor = Long.MIN_VALUE;
    LedgerPoint askedAt = null;
    synchronized (this) {
      long from = ledgerState.currentEpoch();
      if (epochs != null && from >= 0 && governanceInputs) {
        long target = epochs.epochOf(request.slot());
        // Only for one boundary: the outcome of a second one depends on the pulser the first
        // stores, which does not exist yet.
        if (target == from + 1) {
          query = boundaryGovernance;
          askedFor = target;
          askedAt = currentPoint;
        }
      }
    }
    BoundaryGovernance asked = query == null ? null : boundaryGovernanceOf(query, askedFor);
    return tickedView(request, asked, askedFor, askedAt);
  }

  /**
   * {@link #tickedView(TickedLedgerView.Request)} with the governance outcome {@code asked} for the
   * boundary into {@code askedFor} while the tracker stood at {@code askedAt}; null runs the
   * transition without one.
   */
  private synchronized Optional<TickedLedgerView> tickedView(
      TickedLedgerView.Request request,
      BoundaryGovernance asked,
      long askedFor,
      LedgerPoint askedAt) {
    long from = ledgerState.currentEpoch();
    if (epochs == null || from < 0) {
      return Optional.empty();
    }
    long target = epochs.epochOf(request.slot());
    if (target <= from || target - from > MAX_EPOCH_ADVANCE) {
      return Optional.empty();
    }
    // A14: the outcome the fold will take at this boundary, if it was asked for this boundary of
    // this state (a fold in between, on another thread, discards it).
    BoundaryGovernance outcome =
        asked != null
                && governanceInputs
                && target == from + 1
                && target == askedFor
                && java.util.Objects.equals(currentPoint, askedAt)
            ? asked
            : null;
    java.util.Set<com.zw3rk.bean.ledger.conway.Credential> pending =
        new java.util.LinkedHashSet<>();
    for (LedgerState.ProposalDeposit deposit : ledgerState.proposalDeposits().values()) {
      if (deposit.returnCredential() != null) {
        pending.add(deposit.returnCredential());
      }
    }
    // The sources and hooks the fold consults at a boundary, put aside for the dry run and put
    // back in the finally below. advanceEpochTo itself is not touched.
    LongFunction<Collection<Governance.GovActionId>> enactedIds = enactedIdsForEpoch;
    LongFunction<Collection<Governance.GovActionId>> removed = removedDueToEnactmentForEpoch;
    LongFunction<List<byte[]>> parameterUpdates = enactedParameterUpdatesForEpoch;
    LongFunction<Map<com.zw3rk.bean.ledger.conway.Credential, Long>> withdrawals =
        enactedTreasuryWithdrawalsForEpoch;
    RatifyDecisionLog log = decisionLog;
    java.util.function.LongConsumer afterTick = afterEpochTick;
    EpochBoundaryObserver observer = epochBoundaryObserver;
    BoundaryGovernance taken = outcome == null ? BoundaryGovernance.NONE : outcome;
    enactedIdsForEpoch = e -> taken.enactedIds();
    removedDueToEnactmentForEpoch = e -> taken.removedDueToEnactment();
    enactedParameterUpdatesForEpoch = e -> taken.parameterUpdates();
    enactedTreasuryWithdrawalsForEpoch = e -> taken.treasuryWithdrawals();
    decisionLog = null;
    afterEpochTick = e -> {};
    epochBoundaryObserver = null;
    Optional<TickedLedgerView> view;
    Error broken = null;
    dryRunning = true;
    dryRunUnresolved = false;
    try {
      view =
          ledgerState.dryRun(
              () -> {
                // Q8: the fold applies a certified closure onto the unticked parent, then ticks.
                foldClosureEntries(currentPoint, request.closure(), FoldAuthority.LOCAL);
                advanceEpochTo(request.slot(), request.dijkstraBlock());
                Runnable fault = dryRunFaultForTest;
                if (fault != null) {
                  fault.run();
                }
              },
              () -> {
                Map<TickedLedgerView.VrfQuery, Optional<String>> owners =
                    new java.util.LinkedHashMap<>();
                for (TickedLedgerView.VrfQuery q : request.vrfQueries()) {
                  owners.put(q, ledgerState.poolVrfKeyHashOwner(q.vrfKeyHashHex(), q.poolIdHex()));
                }
                Map<TickedLedgerView.BlsQuery, Optional<String>> blsOwners =
                    new java.util.LinkedHashMap<>();
                for (TickedLedgerView.BlsQuery q : request.blsQueries()) {
                  blsOwners.put(q, poolBlsKeyHashOwner(q.blsKeyHashHex(), q.poolIdHex()));
                }
                return new TickedLedgerView(
                    from,
                    ledgerState.currentEpoch(),
                    ledgerState.lookup(request.rewardCredentials()),
                    validationCertState(request.certCredentials(), request.poolIds()),
                    owners,
                    blsOwners,
                    ledgerState
                        .pots()
                        .map(pots -> java.util.OptionalLong.of(pots.treasury()))
                        .orElse(java.util.OptionalLong.empty()),
                    governanceInputs,
                    pending,
                    outcome != null);
              });
      if (dryRunUnresolved) {
        view = Optional.empty();
      }
    } catch (RuntimeException failed) {
      // The undo already ran (LedgerState.dryRun undoes in a finally). The fold of this block will
      // meet the same failure and report it; the judge is told only that there is no view.
      LOG.log(
          System.Logger.Level.WARNING,
          "[tracker] no view of the state after the epoch transition into epoch "
              + target
              + " (slot "
              + request.slot()
              + "): the dry run threw and was undone: "
              + failed);
      view = Optional.empty();
    } catch (Error failed) {
      // DEEP-STACK review F1: the dry run moved the LIVE state, and an Error can have cut its undo
      // short (LedgerState.dryRun undoes in a finally, and that finally is not safe against an
      // Error of its own). Nothing proves the state is the one the chain folded, so the Error is
      // node-wide below, after the epoch check — never a verdict a gate could turn into INVALID.
      broken = failed;
      view = Optional.empty();
    } finally {
      dryRunning = false;
      dryRunUnresolved = false;
      enactedIdsForEpoch = enactedIds;
      removedDueToEnactmentForEpoch = removed;
      enactedParameterUpdatesForEpoch = parameterUpdates;
      enactedTreasuryWithdrawalsForEpoch = withdrawals;
      decisionLog = log;
      afterEpochTick = afterTick;
      epochBoundaryObserver = observer;
    }
    if (broken != null) {
      long now = ledgerState.currentEpoch();
      com.zw3rk.bean.network.mux.NodeFatal.fail(
          Thread.currentThread().getName()
              + " (dry run of the epoch transition into epoch "
              + target
              + "; after the undo the state is in epoch "
              + now
              + (now == from ? ", as before" : ", NOT " + from)
              + ")",
          broken);
      throw broken;
    }
    if (ledgerState.currentEpoch() != from) {
      // The undo is the journal a reorg across a boundary relies on. If it did not put the epoch
      // back, this state is no longer the state the chain folded, and nothing may be built on it.
      throw new IllegalStateException(
          "the dry run of the epoch transition was not undone: the state is in epoch "
              + ledgerState.currentEpoch()
              + ", it was in "
              + from);
    }
    return view;
  }

  /**
   * A14: the answer of {@code query} for the boundary into {@code epoch}, or null when there is
   * none or asking threw (the view is then run without the outcome and says so). Called without
   * this tracker's monitor (see {@link #tickedView(TickedLedgerView.Request)}).
   */
  private static BoundaryGovernance boundaryGovernanceOf(
      LongFunction<Optional<BoundaryGovernance>> query, long epoch) {
    try {
      Optional<BoundaryGovernance> answer = query.apply(epoch);
      return answer == null ? null : answer.orElse(null);
    } catch (RuntimeException failed) {
      LOG.log(
          System.Logger.Level.WARNING,
          "[tracker] no governance outcome for the view of the epoch transition into epoch "
              + epoch
              + "; the treasury of that view is not settled: "
              + failed);
      return null;
    }
  }

  /**
   * FS-J2: the pools whose registration the boundary into {@code epoch} changes, read without
   * running it: POOLREAP removes every pool whose retirement epoch is at or before {@code epoch},
   * and activates every staged re-registration ({@code LedgerState.reapRetiredPools}, which starts
   * with {@code activateFutureStakePools}). A staged re-registration is activated by the NEXT
   * boundary whatever its epoch, so every staged pool is in the answer.
   */
  @Override
  public synchronized java.util.Set<String> poolsChangedAtBoundary(long epoch) {
    java.util.Set<String> changed = new java.util.LinkedHashSet<>();
    for (Map.Entry<String, Long> retiring : ledgerState.pendingRetirements().entrySet()) {
      if (retiring.getValue() <= epoch) {
        changed.add(retiring.getKey());
      }
    }
    changed.addAll(ledgerState.futureStakePools().keySet());
    return changed;
  }

  @Override
  public synchronized Optional<PoolDistribution> poolDistributionForEpoch(long epoch) {
    return ledgerState.poolDistributionForEpoch(epoch);
  }

  /**
   * L-CERT-SEATS: the Leios committee's candidate distribution for {@code epoch} — every pool
   * registered at the governing snapshot's freeze instant, zero stake included, unlike {@link
   * #poolDistributionForEpoch} ({@code nesPd}). See {@link
   * LedgerState#leiosCommitteeDistributionForEpoch}. The sole source for both the certificate
   * verifier and the producer's vote committee.
   */
  public synchronized Optional<PoolDistribution> leiosCommitteeDistributionForEpoch(long epoch) {
    return ledgerState.leiosCommitteeDistributionForEpoch(epoch);
  }

  @Override
  public synchronized long currentEpoch() {
    return ledgerState.currentEpoch();
  }

  /** The reward calculation's {@code 1/f}, as the composition root wired it (KGP-RESIDUE). */
  public long slotCoeffInverse() {
    return slotCoeffInverse;
  }

  /**
   * #159 — a consistent snapshot of the live incremental per-credential UTxO stake (a defensive
   * copy taken under the fold monitor, so a concurrent {@code applyBlock} cannot mutate it
   * mid-read). {@code StakeConsistencyCheck} diffs it against a fresh UTxO re-scan to find
   * σ-maintenance drift.
   */
  public synchronized java.util.Map<com.zw3rk.bean.ledger.conway.Credential, Long>
      incrementalStakeByCredential() {
    return new java.util.HashMap<>(ledgerState.incrementalStakeByCredential());
  }

  /**
   * #166 diagnostic: a consistent snapshot of the incremental stake's per-output index ({@code
   * outRef → (credential, coin)}), for the outRef-level σ-consistency probe (diff vs the off-heap
   * UTxO's outRefs to name the exact missing-produce / extra-consume). Defensive copy under the
   * monitor.
   */
  public synchronized java.util.Map<
          Transaction.Input, com.zw3rk.bean.ledger.conway.IncrementalStake.StakeRef>
      incrementalStakeIndex() {
    return new java.util.HashMap<>(ledgerState.incrementalStakeIndex());
  }

  /**
   * #149 data-flow frontier: the highest epoch whose leadership σ is settled + immutable.
   *
   * <p>{@code poolDistributionForEpoch} serves the {@code set} for {@code current} and the {@code
   * mark} for {@code current + 1}. The {@code set} (frozen at the start of {@code current - 1}) is
   * always ≥ one full epoch deep ⇒ immutable. The {@code mark} (frozen at the start of {@code
   * current}) is immutable only once the start of {@code current} is beyond the rollback horizon —
   * {@code k} blocks ≈ {@code k/f} slots; we use {@code 3k/f = 0.3·epochLength} (since {@code epoch
   * = 10k/f}) for margin. Until then a reorg could re-freeze the {@code mark} (the #35 "self-frozen
   * mark drops delegations" class), so a leadership reject must NOT be based on it. Hence the
   * frontier is {@code current}, advancing to {@code current + 1} once the fold is that deep into
   * the current epoch.
   */
  @Override
  public synchronized long leadershipSettledEpoch() {
    long c = ledgerState.currentEpoch();
    if (c < 0 || epochs == null || currentPoint == null || epochLength <= 0) {
      return settledEpoch(c, -1, 0, 0); // not seeded / no fold position
    }
    return settledEpoch(
        c,
        currentPoint.slot(),
        epochs.firstSlotOf(c),
        epochLength,
        securityParamK,
        slotCoeffInverse);
  }

  /**
   * #149 data-flow frontier (pure). The {@code set} (σ for the current epoch, frozen at the start
   * of {@code current-1}) is always ≥ a full epoch deep ⇒ immutable, so the frontier is at least
   * {@code currentEpoch}. The {@code mark} (σ for {@code current+1}, frozen at the start of the
   * current epoch) is immutable only once the start of the current epoch is beyond the rollback
   * horizon — {@code k} blocks ≈ {@code k/f} slots; we use {@code 3k/f = 0.3·epochLength} (since
   * {@code epoch = 10k/f}) for margin. So the frontier advances to {@code currentEpoch + 1} once
   * the fold is that deep into the current epoch. {@code currentEpoch < 0} (unseeded) ⇒ {@link
   * Long#MIN_VALUE} (the consumer skips leadership); {@code epochLength <= 0} or no fold position ⇒
   * just {@code currentEpoch}.
   */
  static long settledEpoch(
      long currentEpoch, long foldedSlot, long firstSlotOfCurrent, long epochLength) {
    return settledEpoch(currentEpoch, foldedSlot, firstSlotOfCurrent, epochLength, -1, 0);
  }

  /**
   * CON-15: as {@link #settledEpoch(long, long, long, long)}, with the stability window computed as
   * {@code ceil(3k/f)} from the genesis Praos parameters whenever {@code securityParamK > 0} and
   * {@code slotCoeffInverse = 1/f > 0} are known. Otherwise (and on every {@code epochLength ==
   * 10k/f} network, where the two formulas agree exactly) the legacy {@code 3/10 · epochLength}
   * approximation applies, so callers without genesis parameters keep byte-identical behaviour.
   */
  static long settledEpoch(
      long currentEpoch,
      long foldedSlot,
      long firstSlotOfCurrent,
      long epochLength,
      long securityParamK,
      long slotCoeffInverse) {
    if (currentEpoch < 0) {
      return Long.MIN_VALUE;
    }
    if (epochLength <= 0 || foldedSlot < firstSlotOfCurrent) {
      return currentEpoch;
    }
    long stabilityWindowSlots = stabilityWindowSlots(epochLength, securityParamK, slotCoeffInverse);
    return (foldedSlot - firstSlotOfCurrent) >= stabilityWindowSlots
        ? currentEpoch + 1
        : currentEpoch;
  }

  /**
   * CON-15: the leadership-settlement window in slots — {@code ceil(3k/f)} from the genesis Praos
   * parameters when known, else the legacy {@code 3/10 · epochLength} identity (exact when {@code
   * epochLength == 10k/f}).
   */
  static long stabilityWindowSlots(long epochLength, long securityParamK, long slotCoeffInverse) {
    if (securityParamK > 0 && slotCoeffInverse > 0) {
      return (long) Math.ceil(3.0 * securityParamK * slotCoeffInverse);
    }
    return 3 * epochLength / 10;
  }

  /**
   * ISVALID-GAPS item 1: the treasury in force during {@code epoch} ({@code casTreasury}), for the
   * treasury-value rule. Empty when the pots are not tracked, or when {@code epoch} is not the
   * epoch this state has folded into. The second case is the first block of an epoch: this state
   * crosses the boundary only while it applies that block, so before then it holds the previous
   * epoch's treasury, which is not the one that block's transactions are judged against. A negative
   * {@code epoch} asks for the current treasury.
   */
  public synchronized java.util.OptionalLong treasuryInEpoch(long epoch) {
    if (epoch >= 0 && epoch != ledgerState.currentEpoch()) {
      return java.util.OptionalLong.empty();
    }
    return ledgerState
        .pots()
        .map(pots -> java.util.OptionalLong.of(pots.treasury()))
        .orElse(java.util.OptionalLong.empty());
  }

  /**
   * The live cert/stake/pool state as of the last applied block.
   *
   * @deprecated fold-l0 S4e: readers move onto the {@code LiveLedger} (S4a–S4d move the mempool,
   *     forge, N2C/relay and Leios-poll reads to {@code atTip}, {@code viewAt} and {@code tip}).
   *     New readers must not use this seam; the remaining uses are counted by {@code
   *     scripts/check-live-ledger-consumers.sh} and go away at L3.
   */
  @Deprecated
  public synchronized LedgerState ledgerState() {
    return ledgerState;
  }

  /**
   * The live delegation-map size for the {@code LedgerMetrics} trace, read under the tracker's
   * monitor so it belongs to exactly one applied block (upstream reads its current ledger
   * atomically the same way).
   */
  public synchronized int delegationCount() {
    return ledgerState.delegationCount();
  }

  /**
   * CKD (owner decision 2026-11-23) + CKD-cred (owner decision 2026-11-24): let the settled
   * checkpointer's tracker share this tracker's per-output stake entries <b>and</b> its
   * credential-keyed accounting maps (delegations + registered stake, stake deposits, bootstrap
   * stake deposits, DRep deposits, reward balances). Makes the stake index readable from another
   * thread, seeds {@code settled} as a sharing copy (call before either tracker folds a block, both
   * at the same seed point), and has {@code settled} reuse this tracker's entries for the outputs,
   * certificates and rewards it folds later. Returns {@code false}, sharing nothing, once this
   * tracker has folded a block: its state is then no longer the seed point's, and the caller must
   * seed {@code settled} from the UTxO and the snapshot itself. CKD-cred C2: also returns {@code
   * false}, sharing nothing, when the settled state's six credential maps do not hold the same
   * seed-point contents as this tracker's (a future seed-path change must fail closed into the
   * UTxO-rescan fallback, never overwrite the settled payload with live's).
   */
  public synchronized boolean shareIncrementalStakeWith(LedgerState settled) {
    if (currentPoint != null) {
      return false;
    }
    if (!settled.credentialSeedEquals(ledgerState)) {
      return false;
    }
    ledgerState.makeIncrementalStakeIndexConcurrent();
    if (!settled.shareIncrementalStakeFrom(ledgerState)) {
      return false;
    }
    settled.shareCredentialMapsFrom(ledgerState);
    settled.internIncrementalStakeAgainst(ledgerState);
    settled.internCredentialMapsAgainst(ledgerState);
    return true;
  }

  /**
   * CKD instrumentation ({@code -Dcardano.bean.ledger.checkpoint.shareStats=true}): {@code [indexed
   * outputs, entries shared with the live tracker]} of this (the settled) tracker. Under this
   * tracker's monitor; the live index it reads is concurrent ({@link #shareIncrementalStakeWith}).
   * O(index size).
   */
  public synchronized long[] incrementalStakeShareStats(LedgerState live) {
    return new long[] {
      ledgerState.incrementalStakeIndexedOutputs(),
      ledgerState.incrementalStakeEntriesSharedWith(live)
    };
  }

  /** WS11: stake credentials in {@code drep}'s {@code drepDelegs}. Empty is unknown or none. */
  public synchronized java.util.Set<com.zw3rk.bean.ledger.conway.Credential> drepDelegatorsOf(
      com.zw3rk.bean.ledger.conway.Credential drep) {
    return ledgerState.delegatorsOf(drep);
  }

  /**
   * The enacted major for this σ fold's {@code drepDelegs} index. Crossing into 10 rebuilds the
   * sets. {@code registeredDReps} is the DRep credentials still registered at that moment.
   */
  public synchronized void setDRepDelegationProtocolMajor(
      int major, java.util.Set<com.zw3rk.bean.ledger.conway.Credential> registeredDReps) {
    if (decisionLog != null) {
      decisionLog.sigmaDRepMajor(currentPoint, major, registeredDReps);
    }
    ledgerState.setDRepDelegationProtocolMajor(major, registeredDReps);
  }

  /**
   * Install the major already in force without the major-10 migration. From-genesis boot calls this
   * before the first certificate. The listener in validation is not attached yet, so the governance
   * tracker's seed does not reach {@link com.zw3rk.bean.ledger.conway.LedgerState} on its own.
   */
  public synchronized void seedDRepDelegationProtocolMajor(int major) {
    ledgerState.seedDRepDelegationProtocolMajor(major);
  }

  /**
   * WS11: whether an {@code unreg_drep} or stake deregistration folded here cleared {@code staker}.
   * False when the set was not restored (pre-v10 checkpoint).
   */
  public synchronized boolean drepDelegationCleared(
      com.zw3rk.bean.ledger.conway.Credential staker) {
    return ledgerState.drepDelegationCleared(staker);
  }

  /**
   * Immutable targeted parent-state snapshot for phase-1 certificate validation. Resolving the
   * requested stake credentials and pools under this monitor makes the projection atomic with
   * respect to block application/reorg without copying the full registered-stake population.
   */
  public synchronized com.zw3rk.bean.ledger.conway.CertState certStateForValidation(
      java.util.Collection<com.zw3rk.bean.ledger.conway.Credential> credentials,
      java.util.Collection<String> poolIds) {
    return validationCertState(credentials, poolIds);
  }

  /**
   * The reward-account resolver for the withdrawal drain rule (#204) — <b>this</b> is the
   * production boundary the mempool and forge wire, never the raw {@link LedgerState}.
   *
   * <p>{@link LedgerState} is explicitly not synchronized and carries a confinement contract, while
   * the mempool is driven by many protocol threads. Resolving the whole batch here, under the same
   * monitor that {@link #applyBlock} and {@link #rollbackTo} hold, gives the validator a view that
   * is atomic with respect to block application and reorg: for a transaction withdrawing from
   * several accounts, no followed block can be observed as applied for one account and not another.
   */
  @Override
  public synchronized com.zw3rk.bean.ledger.conway.RewardAccountView.Accounts lookup(
      java.util.Collection<com.zw3rk.bean.ledger.conway.Credential> credentials) {
    return ledgerState.lookup(credentials);
  }

  /**
   * HC21: the points a past-point acquire can name, oldest first (the journal's anchor, then every
   * retained block), read under this tracker's monitor.
   */
  public synchronized java.util.List<LedgerPoint> retainedPoints() {
    return ledgerState.retainedPoints();
  }

  /**
   * Fold-l0 S3: whether {@code point} is retained — the journal's anchor (when known) or an exact
   * retained frame — without the typed-priors gate (see {@link
   * com.zw3rk.bean.ledger.conway.LedgerState#retainsExactly}). The default node posture runs with
   * priors off, so the live adapter's retention gates read this. No applied-point clause: the tip's
   * frame is in the journal whenever anything is folded, and a bare applied-point check would
   * accept a below-floor point the journal just emptied — diverging from {@code retainedPoints}
   * with priors on.
   */
  public synchronized boolean retainsExactly(LedgerPoint point) {
    return ledgerState.retainsExactly(point);
  }

  /**
   * One-line retained range for the wbheld ancestor diagnostic ({@code
   * -Dcardano.bean.multipeer.ledgerGate.ancestorDiag=true}): the journal's retained points window
   * and the applied tip. Read-only; callers log it when a fork's ancestor has no account or
   * certificate state.
   */
  public synchronized String diagRetainedRange() {
    java.util.List<LedgerPoint> retained = ledgerState.retainedPoints();
    String window =
        retained.isEmpty()
            ? "none"
            : retained.get(0).slot()
                + ".."
                + retained.get(retained.size() - 1).slot()
                + "#"
                + retained.size();
    java.util.Optional<LedgerPoint> tip = appliedPointLockFree();
    return "journal=["
        + window
        + "] tip="
        + (tip.isEmpty() ? "none" : String.valueOf(tip.get().slot()));
  }

  /**
   * Fold-l0 S3: the epoch {@code slot} falls in on the fold's own schedule — the authority a
   * past-point view's epoch is read from (never the live epoch of a later point). {@code -1} when
   * this tracker was built without a schedule (then no boundary ever ticks either, and a past
   * view's treasury reads the live pots through {@code treasuryInEpoch(-1)}, as at the tip).
   */
  public synchronized long epochOfSlot(long slot) {
    EpochSchedule schedule = epochs;
    return schedule == null ? -1L : schedule.epochOf(slot);
  }

  /**
   * HC21: switch the journal's typed priors off for good (no past-point view is ever taken), so the
   * journal costs what it did before HC21; see {@link LedgerState#recordTypedPriors}.
   */
  public synchronized void disableTypedPriors() {
    ledgerState.recordTypedPriors(false);
  }

  /** HC21: whether the journal records typed priors (a volatile read; no monitor). */
  public boolean recordsTypedPriors() {
    return ledgerState.recordsTypedPriors();
  }

  /**
   * HC21: the ledger pins held now, read without the monitor (a racy read of a list size, for a
   * metrics gauge that must not wait for a fold).
   */
  public int pinCountLockFree() {
    return ledgerState.pinCount();
  }

  /**
   * HC21 Origin: on a from-genesis boot, name {@link LedgerPoint#ORIGIN} as the journal's anchor
   * (the state before the first block is the genesis state), so a past-point acquire of Origin
   * resolves while it is the window's anchor. Ignored once a block is journaled or an anchor is
   * known.
   *
   * @return whether the anchor is now Origin
   */
  public synchronized boolean seedOriginAnchor() {
    if (!ledgerState.retainedPoints().isEmpty() || appliedPointLockFree().isPresent()) {
      return ledgerState.retainedPoints().equals(java.util.List.of(LedgerPoint.ORIGIN));
    }
    ledgerState.seedJournalAnchor(LedgerPoint.ORIGIN);
    return ledgerState.retainedPoints().equals(java.util.List.of(LedgerPoint.ORIGIN));
  }

  /**
   * HC21 R3-1: publish the anchor slot of the past-point window of length {@code k}; see {@link
   * LedgerState#publishPastPointWindow}.
   */
  public synchronized void publishPastPointWindow(int k) {
    ledgerState.publishPastPointWindow(k);
  }

  /** HC21 R3-1: the past-point window's anchor slot, without the monitor (a volatile read). */
  public long pastPointAnchorSlotLockFree() {
    return ledgerState.pastPointAnchorSlot();
  }

  /**
   * HC21 F6: the entries the pins' merged prior overlays copied, read without the monitor (a
   * volatile, for a metrics gauge); see {@link LedgerState#pinOverlayEntries}.
   */
  public long pinOverlayEntriesLockFree() {
    return ledgerState.pinOverlayEntries();
  }

  /** HC21: pin the ledger state at a retained point; see {@link LedgerState#pinAt}. */
  public synchronized Optional<com.zw3rk.bean.ledger.conway.LedgerState.Pin> pinAt(
      LedgerPoint point) {
    return ledgerState.pinAt(point);
  }

  /** HC21: release a pin taken with {@link #pinAt}. Idempotent. */
  public synchronized void releasePin(com.zw3rk.bean.ledger.conway.LedgerState.Pin pin) {
    ledgerState.releasePin(pin);
  }

  /**
   * HC21: run {@code read} on the ledger state at {@code pin}'s point, under this tracker's monitor
   * (the view reads the live maps through an overlay, so it must not escape {@code read}).
   */
  public synchronized <R> R readAt(
      com.zw3rk.bean.ledger.conway.LedgerState.Pin pin,
      java.util.function.Function<com.zw3rk.bean.ledger.conway.LedgerState, R> read) {
    return read.apply(ledgerState.viewOf(pin));
  }

  /** Exact, read-only reward-account projection at a retained canonical point. */
  public synchronized Optional<com.zw3rk.bean.ledger.conway.RewardAccountView.Accounts> lookupAt(
      LedgerPoint point,
      java.util.Collection<com.zw3rk.bean.ledger.conway.Credential> credentials) {
    LedgerPoint live = liveStatePoint();
    if (live != null && live.equals(point)) {
      return Optional.of(ledgerState.lookup(credentials));
    }
    return ledgerState.lookupAt(point, credentials);
  }

  /** Exact validation-relevant stake-account/pool membership at a retained point. */
  public synchronized Optional<com.zw3rk.bean.ledger.conway.CertState> certStateAt(
      LedgerPoint point,
      java.util.Collection<com.zw3rk.bean.ledger.conway.Credential> credentials,
      java.util.Collection<String> poolIds) {
    LedgerPoint live = liveStatePoint();
    if (live != null && live.equals(point)) {
      return Optional.of(validationCertState(credentials, poolIds));
    }
    return ledgerState.certStateAt(point, credentials, poolIds);
  }

  /**
   * Staleness of a reward/cert-history pin taken at {@code point}, mirroring {@code
   * SnapshotUtxoLsm.parentPinStale} for the OTHER bounded-retention structure {@code
   * BlockValidator.captureParentFork} pins at MONITOR hand-off (K-KPARAM / WS33 stale-pin review).
   * False while {@code point} is still the applied tip — the same fast path {@link #lookupAt} and
   * {@link #certStateAt} take, so a fresh pin is never wrongly called stale — otherwise true once
   * the bounded undo journal ({@link com.zw3rk.bean.ledger.conway.LedgerState#journalRetains}) has
   * evicted it. The returned supplier is read again, later, off the async MONITOR worker thread:
   * {@link #appliedPoint} stays {@code synchronized} for that read, and {@code journalRetains} is a
   * single {@code volatile} field read, so neither needs this method itself to hold the tracker's
   * lock.
   *
   * <p>WS57 L2b: {@code journalRetains} alone is slot-only — it reads {@code true} whenever {@code
   * point}'s SLOT is inside the window even when a reorg replaced that exact block, because {@code
   * oldestRetainedSlot} tracks the window's age bound, not which specific points are in it. A pin
   * taken at a parent that a reorg then rolled past reads as "not stale", the lazy {@code
   * pinnedRewards}/{@code pinnedCerts} lookup ({@code LedgerState.lookupAt}/{@code certStateAt}, an
   * exact slot+hash match) then finds nothing and throws, and the caller (the MONITOR gate) counts
   * a thrown validation as {@code INVALID} — a false divergence, not staleness. Once the point is
   * no longer the live tip AND the fast check still claims it is retained, confirm with the exact
   * O(k) walk ({@link com.zw3rk.bean.ledger.conway.LedgerState#journalRetainsExactly}) before
   * answering "fresh": a point missing from the exact walk is on a branch this journal no longer
   * has, so it counts stale even though its slot number alone still falls inside the window.
   */
  public java.util.function.BooleanSupplier historyPinStale(LedgerPoint point) {
    if (point == null) {
      return () -> false;
    }
    return () -> {
      // CON39-1: the journal walks below iterate LedgerState.history, which onBlockAdopted and
      // onRollback mutate on the follower thread — hold this tracker's monitor for the whole
      // evaluation so the walk cannot race a mutation (ConcurrentModificationException / torn
      // ArrayDeque reads on the monitor worker).
      synchronized (LedgerStateTracker.this) {
        if (point.equals(appliedPoint().orElse(null))) {
          return false;
        }
        if (!ledgerState.journalRetains(point)) {
          return true;
        }
        return !ledgerState.journalRetainsExactly(point);
      }
    };
  }

  private com.zw3rk.bean.ledger.conway.CertState validationCertState(
      java.util.Collection<com.zw3rk.bean.ledger.conway.Credential> credentials,
      java.util.Collection<String> poolIds) {
    java.util.Map<com.zw3rk.bean.ledger.conway.Credential, Long> registered =
        new java.util.LinkedHashMap<>();
    for (com.zw3rk.bean.ledger.conway.Credential credential : credentials) {
      if (ledgerState.isRegistered(credential)) {
        // L-REFUND: carry the deposit the credential ACTUALLY PAID, not a membership marker, so
        // the deregistration-refund rule can compare against it (upstream's checkInvalidRefund
        // reads the recorded deposit, never the current parameter). LedgerState already holds it —
        // seeded from the bootstrap snapshot's DState accounts (SnapshotLoader.loadAccountDeposits
        // → seedStakeDeposits) and folded from post-snapshot reg certs, with per-block reorg undo
        // — and this projection was throwing it away.
        //
        // stakeDepositOf is empty when the amount is genuinely unknown (a deprecated tag-0
        // registration records no coin; a snapshot whose account-deposit seed did not run supplies
        // none). That maps to DEPOSIT_UNKNOWN, NOT to 0L: a consumer must be able to tell
        // "deposited nothing" from "we do not know", because 0L would make every honest
        // deregistration look like an over-refund. Unknown degrades to the parameter bound, never
        // to a rejection.
        registered.put(
            credential,
            ledgerState
                .stakeDepositOf(credential)
                .orElse(com.zw3rk.bean.ledger.conway.CertState.DEPOSIT_UNKNOWN));
      }
    }
    java.util.Map<String, Long> pools = new java.util.LinkedHashMap<>();
    // WS53 (WS51 finding H1): seed each requested pool's ACTIVE and STAGED (future,
    // POOLREAP-pending) VRF key hash too, so a validation pass folding certificates on top of
    // this snapshot (CertState#applyPoolRegisterCert) judges a re-registration against the state
    // it will actually meet — not just membership. A pool not yet registered contributes neither
    // (it is a brand-new registration to whichever validation pass sees it first).
    java.util.Map<String, String> poolActiveVrf = new java.util.LinkedHashMap<>();
    java.util.Map<String, String> poolFutureVrf = new java.util.LinkedHashMap<>();
    // W49: the same seeding for the BLS-key maps — raw 192-byte keys hex-encoded (hashing and
    // canonicalisation are the rule's business, via its injected verifier). A pool not yet
    // registered contributes neither; a keyless pool contributes no BLS entry.
    java.util.Map<String, String> poolActiveBls = new java.util.LinkedHashMap<>();
    java.util.Map<String, String> poolFutureBls = new java.util.LinkedHashMap<>();
    // Dijkstra pool-owner witness rule (poolOwnersWitnessRequired): the active and pending
    // parameters of each requested pool, as comparable fingerprints, so the witness check of a
    // re-registration meets the state it will actually see.
    java.util.Map<String, String> poolActiveParams = new java.util.LinkedHashMap<>();
    java.util.Map<String, String> poolFutureParams = new java.util.LinkedHashMap<>();
    java.util.HexFormat hex = java.util.HexFormat.of();
    for (String poolId : poolIds) {
      if (ledgerState.isPoolRegistered(poolId)) {
        pools.put(poolId, 0L);
        ledgerState
            .poolVrfKeyHash(poolId)
            .ifPresent(vrf -> poolActiveVrf.put(poolId, hex.formatHex(vrf)));
        ledgerState
            .poolFutureVrfKeyHash(poolId)
            .ifPresent(vrf -> poolFutureVrf.put(poolId, hex.formatHex(vrf)));
        ledgerState
            .poolBlsKey(poolId)
            .ifPresent(bls -> poolActiveBls.put(poolId, hex.formatHex(bls)));
        ledgerState
            .poolFutureBlsKey(poolId)
            .ifPresent(bls -> poolFutureBls.put(poolId, hex.formatHex(bls)));
        ledgerState.poolParamsFingerprint(poolId).ifPresent(fp -> poolActiveParams.put(poolId, fp));
        ledgerState
            .poolFutureParamsFingerprint(poolId)
            .ifPresent(fp -> poolFutureParams.put(poolId, fp));
      }
    }
    // L-REFUND-DREPSEED: the deposit each requested DRep's registration recorded, so a
    // cross-block unreg_drep_cert meets upstream's exact equality instead of the parameter bound.
    // A DRep with no record (e.g. restored from a pre-v9 checkpoint) is simply absent: the refund
    // rule then falls back to the bound, never rejects.
    java.util.Map<com.zw3rk.bean.ledger.conway.Credential, Long> dreps =
        new java.util.LinkedHashMap<>();
    for (com.zw3rk.bean.ledger.conway.Credential credential : credentials) {
      ledgerState.drepDepositOf(credential).ifPresent(d -> dreps.put(credential, d));
    }
    return new com.zw3rk.bean.ledger.conway.CertState(
        registered,
        java.util.Map.of(),
        pools,
        dreps,
        java.util.Map.of(),
        poolActiveVrf,
        poolFutureVrf,
        poolActiveBls,
        poolFutureBls,
        poolActiveParams,
        poolFutureParams,
        com.zw3rk.bean.ledger.conway.ConstitutionalCommitteeState.UNKNOWN);
  }

  /** The account-state transition version, read under the tracker's monitor (#204). */
  @Override
  public synchronized long accountsVersion() {
    return ledgerState.accountsVersion();
  }

  /** σ-drift instrumentation (#35): live active stake delegated to {@code poolIdHex} right now. */
  public synchronized long liveDelegatedStake(String poolIdHex) {
    return ledgerState.liveDelegatedStake(poolIdHex);
  }

  /**
   * The relays {@code poolIdHex} currently advertises on-chain (from the latest pool registration
   * we have applied), for the relay self-health check. Empty if the pool is unknown / has no relay.
   */
  public synchronized java.util.List<com.zw3rk.bean.ledger.conway.Relay> relaysOf(
      String poolIdHex) {
    return ledgerState.relaysOf(poolIdHex);
  }

  /** σ-drift instrumentation (#35): live count of credentials delegating to {@code poolIdHex}. */
  public synchronized int liveDelegatorCount(String poolIdHex) {
    return ledgerState.liveDelegatorCount(poolIdHex);
  }

  /**
   * σ-drift instrumentation (#35): whether {@code poolIdHex}'s VRF key is in the registered set.
   */
  public synchronized boolean isPoolRegistered(String poolIdHex) {
    return ledgerState.isPoolRegistered(poolIdHex);
  }

  /**
   * WS47: the live {@link LedgerValidator.PoolVrfKeyHashSource} — the pool id (hex), other than
   * {@code excludePoolIdHex}, currently registered or staged with VRF key hash {@code vrfHex}. See
   * {@link LedgerState#poolVrfKeyHashOwner}.
   */
  public synchronized Optional<String> poolVrfKeyHashOwner(String vrfHex, String excludePoolIdHex) {
    return ledgerState.poolVrfKeyHashOwner(vrfHex, excludePoolIdHex);
  }

  /**
   * W42-7-R1: {@link LedgerState#poolVrfKeyHashOccurrences}, under this tracker's lock. The ledger
   * itself is unsynchronized.
   */
  public synchronized int poolVrfKeyHashOccurrences(
      String vrfHex, java.util.Set<String> excludePoolIds) {
    return ledgerState.poolVrfKeyHashOccurrences(vrfHex, excludePoolIds);
  }

  /**
   * W49: the live BLS-ownership source for {@link
   * com.zw3rk.bean.ledger.conway.LedgerValidator.PoolBlsKeyHashSource} — the pool id (hex), other
   * than {@code excludePoolIdHex}, currently registered or staged with the BLS key hashing to
   * {@code blsKeyHashHex} (hex of blake2b-256 over the canonical 192-byte key, {@code hashBlsKey}).
   * A pool whose stored key does not canonicalise is skipped (fail-open, like the rule: it was
   * admitted unverified, and the tip cannot judge it). Runs under this tracker's lock.
   */
  public synchronized java.util.Optional<String> poolBlsKeyHashOwner(
      String blsKeyHashHex, String excludePoolIdHex) {
    byte[] target;
    try {
      target = java.util.HexFormat.of().parseHex(blsKeyHashHex);
    } catch (IllegalArgumentException notHex) {
      return java.util.Optional.empty();
    }
    java.util.Set<String> poolIds = new java.util.LinkedHashSet<>(ledgerState.registeredPoolIds());
    poolIds.addAll(ledgerState.futureStakePools().keySet());
    for (String poolId : poolIds) {
      if (poolId.equals(excludePoolIdHex)) {
        continue;
      }
      if (matchesBlsHash(poolId, target)) {
        return java.util.Optional.of(poolId);
      }
    }
    return java.util.Optional.empty();
  }

  /** Whether pool {@code poolId}'s active or staged BLS key hashes to {@code target}. */
  private boolean matchesBlsHash(String poolId, byte[] target) {
    // A slot that does not structure-decode under the armed generation (mixed-generation
    // state, which one process never produces) carries no fingerprint: same fail-closed
    // treatment as an undecodable key in hashMatches below.
    java.util.Optional<byte[]> active = poolKeyOrEmpty(poolId, false);
    java.util.Optional<byte[]> future = poolKeyOrEmpty(poolId, true);
    return (active.isPresent() && hashMatches(active.get(), target))
        || (future.isPresent() && hashMatches(future.get(), target));
  }

  /** {@code poolBlsKey}/{@code poolFutureBlsKey}, or empty when the slot has no W49 shape. */
  private java.util.Optional<byte[]> poolKeyOrEmpty(String poolId, boolean future) {
    try {
      return future ? ledgerState.poolFutureBlsKey(poolId) : ledgerState.poolBlsKey(poolId);
    } catch (RuntimeException unstructured) {
      return java.util.Optional.empty();
    }
  }

  /** Whether {@code rawKey}'s canonical blake2b-256 hash equals {@code target}. */
  private static boolean hashMatches(byte[] rawKey, byte[] target) {
    try {
      byte[] canonical = com.zw3rk.bean.crypto.BlsVote.canonicalPublicKeyW49(rawKey);
      return java.util.Arrays.equals(com.zw3rk.bean.crypto.Blake2b.hash256(canonical), target);
    } catch (RuntimeException undecodable) {
      // Admitted unverified (fail-open) with a key that does not even decode: the tip cannot
      // judge it, so it does not claim it.
      return false;
    }
  }

  /**
   * The live BLS source for admission, forge and the block path. Runs under this tracker's lock.
   */
  public synchronized com.zw3rk.bean.ledger.conway.LedgerValidator.PoolBlsKeyHashSource
      poolBlsKeyHashSource() {
    return this::poolBlsKeyHashOwner;
  }

  /**
   * The live VRF source for admission, forge, and the block path. {@code owner} is the pre-W42
   * query; {@code occurrencesExcluding} is the W42 count. Both run under this tracker's lock.
   */
  public synchronized LedgerValidator.PoolVrfKeyHashSource poolVrfKeyHashSource() {
    return new LedgerValidator.PoolVrfKeyHashSource() {
      @Override
      public Optional<String> owner(String vrfHex, String excludePoolIdHex) {
        return poolVrfKeyHashOwner(vrfHex, excludePoolIdHex);
      }

      @Override
      public int occurrencesExcluding(String vrfHex, java.util.Set<String> excludePoolIds) {
        return poolVrfKeyHashOccurrences(vrfHex, excludePoolIds);
      }
    };
  }

  /** The point of the last applied block — for the multi-peer tracker/chainDb consistency check. */
  public synchronized Optional<LedgerPoint> trackerPoint() {
    return Optional.ofNullable(currentPoint);
  }
}
