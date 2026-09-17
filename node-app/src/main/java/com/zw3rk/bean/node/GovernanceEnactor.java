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
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.consensus.runtime.GovernanceTracker;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.Enact;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.RatifyLoop;
import com.zw3rk.bean.ledger.conway.RatifyRules.GovRelation;
import com.zw3rk.bean.ledger.conway.SnapshotGovStateLoader;
import com.zw3rk.bean.ledger.conway.SnapshotGovStateLoader.SnapshotGovState;
import java.util.Arrays;
import java.util.Map;
import java.util.Optional;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Drives Conway RATIFY/ENACT at the epoch boundary so the served protocol parameters follow the
 * chain — the trigger that completes the live-pparams milestone ({@code
 * lode/plan/conway-governance-pparam-enactment.md}, increment 6 step 5/the epoch trigger). A {@link
 * BlockSink} in {@code FullNodeMain}'s follow sink: it watches followed-block slots for the epoch
 * boundary, and at the boundary runs {@link GovernanceEnactment#enactForEpoch} over the live {@link
 * GovState} (the snapshot seed folded with followed-block votes by {@link GovernanceTracker}) and
 * the snapshot's pre-computed ratification distributions, then writes the enacted pparams through
 * to the served state.
 *
 * <p><b>Fires exactly once, at the first boundary after bootstrap.</b> The snapshot's pulser
 * distributions ({@code psDRepDistr}/{@code psPoolDistr}) and committee are the distributions the
 * ledger ratifies the {@code E → E+1} boundary with (for a snapshot taken in epoch {@code E}). They
 * are stale for any later boundary, which bean cannot yet re-derive (DRep-stake tracking from the
 * UTxO is a follow-up). So this engages only for the {@code E → E+1} boundary — exactly the van
 * Rossem cross-fork case — and then disables. Later epochs' protocol-version changes are NOT
 * enacted for now: the {@link ProtocolVersionEnactor} only OBSERVES the followed headers (it must
 * not enact a header's major, which can be a fork SIGNAL above the enacted version — Preview
 * signalled PV12 over enacted PV11), so re-enacting a later boundary's version needs the
 * DRep-stake-tracking follow-up that would re-enable the tally each epoch. Until then a node run
 * well past its snapshot serves the last-enacted version (stale but correct), never a signalled
 * one.
 *
 * <p><b>Defensive:</b> any failure is caught and skipped — it must never propagate out and stall
 * the follow loop (cf. the non-canonical integer that wedged the catch-up). A failed or empty
 * enactment leaves the served pparams unchanged (the bootstrap snapshot's), degrading to "stale but
 * correct" rather than serving wrong pparams. The trigger is engaged by {@code FullNodeMain} only
 * when the {@link EpochSchedule} self-checks against the snapshot ({@code epochOf(snapshotSlot) ==
 * nesEL}).
 *
 * <p><b>Rollback:</b> like {@link GovernanceTracker}/{@link ProtocolVersionEnactor} there is no
 * precise undo; a deep reorg past the boundary would need re-derivation from a checkpoint. A
 * rollback to before the boundary re-arms the trigger (best-effort); the soak's forward catch-up
 * does not exercise a reorg across the fork. {@code synchronized}: the follow thread applies
 * blocks; the served-pparams supplier/consumer touch the volatile served pparams.
 */
public final class GovernanceEnactor implements BlockSink {

  private static final System.Logger LOG = System.getLogger(GovernanceEnactor.class.getName());

  private final EpochSchedule epochs;
  private final long targetEpoch; // the boundary we enact: bootstrapEpoch + 1
  private final SnapshotGovState seed;
  private final Map<Credential, Optional<Credential>> committeeHotAuthorizations;
  private final long committeeMinSize;
  private final Supplier<GovState> liveGovState;
  private final Supplier<byte[]> currentPParams;
  private final BiConsumer<Long, byte[]> enact;

  private GovRelation govRelation;
  private boolean enacted;
  private long skippedEnactments;

  public synchronized long skippedEnactments() {
    return skippedEnactments;
  }

  /**
   * @param epochs the per-network slot→epoch schedule (already self-checked vs the snapshot)
   * @param bootstrapEpoch the snapshot's epoch ({@code nesEL}); the trigger fires entering {@code
   *     bootstrapEpoch + 1}
   * @param seed the decoded snapshot governance seed (proposals/committee/roots + distributions)
   * @param committeeHotAuthorizations the committee cold→hot authorisations (from {@code VState})
   * @param committeeMinSize the {@code committee_min_size} protocol parameter
   * @param liveGovState supplies the live {@link GovState} (seed folded with followed-block votes)
   * @param currentPParams reads the current served PParams CBOR
   * @param enact applies updated served PParams CBOR (e.g. {@code SnapshotNodeQueryState::enact})
   */
  public GovernanceEnactor(
      EpochSchedule epochs,
      long bootstrapEpoch,
      SnapshotGovState seed,
      Map<Credential, Optional<Credential>> committeeHotAuthorizations,
      long committeeMinSize,
      Supplier<GovState> liveGovState,
      Supplier<byte[]> currentPParams,
      Consumer<byte[]> enact) {
    this(
        epochs,
        bootstrapEpoch,
        seed,
        committeeHotAuthorizations,
        committeeMinSize,
        liveGovState,
        currentPParams,
        (epoch, pparams) -> enact.accept(pparams));
  }

  /** Point-aware enactment callback used by production validation history. */
  public static GovernanceEnactor pointAware(
      EpochSchedule epochs,
      long bootstrapEpoch,
      SnapshotGovState seed,
      Map<Credential, Optional<Credential>> committeeHotAuthorizations,
      long committeeMinSize,
      Supplier<GovState> liveGovState,
      Supplier<byte[]> currentPParams,
      BiConsumer<Long, byte[]> enact) {
    return new GovernanceEnactor(
        epochs,
        bootstrapEpoch,
        seed,
        committeeHotAuthorizations,
        committeeMinSize,
        liveGovState,
        currentPParams,
        enact);
  }

  private GovernanceEnactor(
      EpochSchedule epochs,
      long bootstrapEpoch,
      SnapshotGovState seed,
      Map<Credential, Optional<Credential>> committeeHotAuthorizations,
      long committeeMinSize,
      Supplier<GovState> liveGovState,
      Supplier<byte[]> currentPParams,
      BiConsumer<Long, byte[]> enact) {
    this.epochs = epochs;
    this.targetEpoch = bootstrapEpoch + 1;
    this.seed = seed;
    this.committeeHotAuthorizations = committeeHotAuthorizations;
    this.committeeMinSize = committeeMinSize;
    this.liveGovState = liveGovState;
    this.currentPParams = currentPParams;
    this.enact = enact;
    this.govRelation = seed.govRelation();
  }

  @Override
  public synchronized void applyBlock(LedgerPoint point, byte[] rawBlock) {
    if (enacted) {
      return; // the one boundary we can enact has already been processed
    }
    try {
      if (epochs.epochOf(point.slot()) < targetEpoch) {
        return; // still before the boundary
      }
      runEnactment();
      enacted = true; // fire once; later boundaries' distributions are stale (see class note)
    } catch (RuntimeException e) {
      // Never stall the follow loop on an enactment failure; a stale served pparams blob is
      // degraded but recoverable, a wedged follower is not. Mark enacted so we do not retry every
      // block on a persistent failure.
      enacted = true;
      skippedEnactments++;
      LOG.log(
          System.Logger.Level.WARNING, "governance enactment skipped at the epoch boundary: " + e);
    }
  }

  /** Run RATIFY/ENACT for the boundary and write any enacted pparams to the served state. */
  private void runEnactment() {
    GovernanceEnactment.Inputs inputs =
        SnapshotGovStateLoader.buildInputs(
            seed, committeeHotAuthorizations, targetEpoch, committeeMinSize);
    byte[] before = currentPParams.get();
    RatifyLoop.Outcome outcome =
        GovernanceEnactment.enactForEpoch(
            liveGovState.get(), before, govRelation, targetEpoch, inputs);
    if (!Arrays.equals(outcome.pparams(), before)) {
      enact.accept(targetEpoch, outcome.pparams());
      govRelation = outcome.enacted();
      LOG.log(
          System.Logger.Level.INFO,
          String.format(
              "⚖️  governance enactment at epoch %d: enacted %d action(s), served protocol version"
                  + " now %d.%d",
              targetEpoch,
              outcome.enactedIds().size(),
              Enact.protocolVersionOf(outcome.pparams()).major(),
              Enact.protocolVersionOf(outcome.pparams()).minor()));
    }
  }

  @Override
  public synchronized void rollbackTo(LedgerPoint point) {
    // Best-effort re-arm: a rollback to before the boundary lets the trigger fire again when the
    // boundary is re-crossed. No precise undo of an already-enacted pparams blob (see class note);
    // the soak's forward catch-up does not reorg across the fork.
    if (point != null && epochs.epochOf(point.slot()) < targetEpoch) {
      enacted = false;
    }
  }
}
