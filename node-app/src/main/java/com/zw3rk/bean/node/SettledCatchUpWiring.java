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

import com.zw3rk.bean.consensus.leios.LeiosParams;
import com.zw3rk.bean.consensus.praos.PraosNonceCheckpoint;
import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.PoolDistributionSource;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.node.genesis.ShelleyGenesis;
import com.zw3rk.bean.node.localclient.SnapshotNodeQueryState;
import com.zw3rk.bean.node.sync.SettledCatchUpBoot;
import com.zw3rk.bean.node.sync.SettledCatchUpMetrics;
import com.zw3rk.bean.node.sync.SettledCatchUpStore;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb.StoredBlock;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.function.LongFunction;
import java.util.function.LongSupplier;

/**
 * Builds the {@link SettledCatchUpBoot.Deps} of the settled catch-up stage out of the follower's
 * own instances (review R7). It lives in this package because the follower's checks are
 * package-private. Every construction site is shared with the follower, not re-derived:
 *
 * <ul>
 *   <li>the body check is {@link MultiPeerFollower#verifyFetchedForkBlock} with the strict-wire
 *       posture {@code StrictWireValidation.enforcementConfigured()} read as {@code
 *       checkOnFetchTask} reads it, the body-size ceiling of {@link
 *       MultiPeerFollowBoot#maxBlockBodySizeSource} and the validator's block-body-size judge;
 *   <li>the header check is a {@link PeerHeaderValidator} built by {@link
 *       MultiPeerFollowBoot#validatorFactory} from {@link MultiPeerFollowBoot#snapshotSeed} (the
 *       resumable checkpoint, else the snapshot), over the epoch schedule of {@link
 *       FullNodeMain#followEpochSchedule} and the stability window of {@link PraosParams}. The
 *       stage is multi-peer only: the single-peer ({@code --target}) path does not run it;
 *   <li>the ledger judge is {@link MultiPeerBranchLedgerGate} from {@link
 *       MultiPeerFollowBoot#configuredGate}, with the network's k, called synchronously;
 *   <li>the store and fold is {@link NodeFollower#persistFollowedBlock}, with its rollback of the
 *       store when the fold throws.
 * </ul>
 *
 * <p>The follower builds its own gate object later in {@code followMultiPeer}; both come from the
 * same construction site, with the same mode, strict-wire posture, ancestor reconstruction and k.
 */
public final class SettledCatchUpWiring {

  private SettledCatchUpWiring() {}

  /** The follower's own store-then-fold into {@code sink}, with its rollback of the store. */
  public static SettledCatchUpStore.Applier applier(ChainDb chainDb, BlockSink sink) {
    return new SettledCatchUpStore.Applier() {
      @Override
      public void apply(ChainDb.Block block, LedgerPoint point, byte[] raw) {
        NodeFollower.persistFollowedBlock(chainDb, sink, point, block, raw);
      }

      @Override
      public Optional<LedgerPoint> appliedPoint() {
        return sink.appliedPoint();
      }
    };
  }

  /** The body check of the follower's fetch boundary. */
  static SettledCatchUpStore.BodyCheck bodyCheck(
      LongSupplier maxBlockBodySize, BiConsumer<BlockView, Point> bodySizeJudge) {
    return (block, header) ->
        MultiPeerFollower.verifyFetchedForkBlock(
            block,
            header,
            maxBlockBodySize.getAsLong(),
            bodySizeJudge,
            com.zw3rk.bean.ledger.conway.StrictWireValidation.enforcementConfigured());
  }

  /** The ledger judge: the gate, called synchronously (never the monitor queue), never dropped. */
  static SettledCatchUpStore.LedgerJudge ledgerJudge(MultiPeerBranchLedgerGate gate) {
    if (gate == null) {
      return null; // mode off or no validator: the follower has no ledger stage either
    }
    return new SettledCatchUpStore.LedgerJudge() {
      @Override
      public int judgeablePrefix(List<ReorgCoordinator.ForkBlock> chunk) {
        // The epoch boundary, and (X20) a certified Endorser Block closure the gate does not hold.
        return gate.judgeablePrefix(chunk);
      }

      @Override
      public void judge(List<ReorgCoordinator.ForkBlock> batch) {
        ChainDbReorgExecutor.BranchLedgerValidator.Verdict v = gate.validate(true, batch);
        SettledCatchUpMetrics.gate(
            gate.validatedBranches(),
            gate.divergentBranches(),
            gate.phase2DivergentBranches(),
            gate.unavailableBranches(),
            gate.refusedBranches());
        if (v.refuse()) {
          throw new SettledCatchUpStore.Refusal(
              SettledCatchUpMetrics.Reason.LEDGER_REFUSED,
              "the ledger gate refused the batch: " + v.detail());
        }
      }
    };
  }

  /** The multi-peer stage. Built only when the switch is on. */
  public static SettledCatchUpBoot.Deps multiPeer(
      List<String> peers,
      NetworkTarget target,
      String network,
      byte[] snapshotStateBytes,
      Point snapshotPoint,
      PraosParams praos,
      ChainDb chainDb,
      Path dbDir,
      BlockSink coreSink,
      BlockValidator blockValidator,
      AnchoredBranchLedger ancestors,
      boolean producing,
      BooleanSupplier running,
      LiveEpochNonce liveEpochNonce,
      PoolDistributionSource liveDistribution,
      SnapshotNodeQueryState snapshotQueryState,
      Optional<ShelleyGenesis> shelleyGenesis) {
    return multiPeer(
        peers,
        target,
        network,
        snapshotStateBytes,
        snapshotPoint,
        praos,
        chainDb,
        dbDir,
        coreSink,
        blockValidator,
        ancestors,
        producing,
        running,
        liveEpochNonce,
        liveDistribution,
        snapshotQueryState,
        shelleyGenesis,
        null);
  }

  /** As above, with the header VRF-key binding posture resolved once at boot (null ⇒ enforce). */
  public static SettledCatchUpBoot.Deps multiPeer(
      List<String> peers,
      NetworkTarget target,
      String network,
      byte[] snapshotStateBytes,
      Point snapshotPoint,
      PraosParams praos,
      ChainDb chainDb,
      Path dbDir,
      BlockSink coreSink,
      BlockValidator blockValidator,
      AnchoredBranchLedger ancestors,
      boolean producing,
      BooleanSupplier running,
      LiveEpochNonce liveEpochNonce,
      PoolDistributionSource liveDistribution,
      SnapshotNodeQueryState snapshotQueryState,
      Optional<ShelleyGenesis> shelleyGenesis,
      com.zw3rk.bean.consensus.VrfKeyBinding vrfKeyBinding) {
    return multiPeer(
        peers,
        target,
        network,
        snapshotStateBytes,
        snapshotPoint,
        praos,
        chainDb,
        dbDir,
        coreSink,
        blockValidator,
        ancestors,
        producing,
        running,
        liveEpochNonce,
        liveDistribution,
        snapshotQueryState,
        shelleyGenesis,
        vrfKeyBinding,
        v -> {});
  }

  /** As the VRF-key-binding overload, with the per-phase timers of fast-sync plan W0. */
  public static SettledCatchUpBoot.Deps multiPeer(
      List<String> peers,
      NetworkTarget target,
      String network,
      byte[] snapshotStateBytes,
      Point snapshotPoint,
      PraosParams praos,
      ChainDb chainDb,
      Path dbDir,
      BlockSink coreSink,
      BlockValidator blockValidator,
      AnchoredBranchLedger ancestors,
      boolean producing,
      BooleanSupplier running,
      LiveEpochNonce liveEpochNonce,
      PoolDistributionSource liveDistribution,
      SnapshotNodeQueryState snapshotQueryState,
      Optional<ShelleyGenesis> shelleyGenesis,
      com.zw3rk.bean.consensus.VrfKeyBinding vrfKeyBinding,
      com.zw3rk.bean.node.sync.SyncTimers timers) {
    return multiPeer(
        peers,
        target,
        network,
        snapshotStateBytes,
        snapshotPoint,
        praos,
        chainDb,
        dbDir,
        coreSink,
        blockValidator,
        ancestors,
        producing,
        running,
        liveEpochNonce,
        liveDistribution,
        snapshotQueryState,
        shelleyGenesis,
        vrfKeyBinding,
        v -> {},
        timers,
        null);
  }

  /**
   * As above, with the Leios parameter schedule the header validator judges Dijkstra headers
   * against. Null keeps the pre-W42-DEV-1 behaviour: {@code leiosParamsAt} stays null.
   */
  public static SettledCatchUpBoot.Deps multiPeer(
      List<String> peers,
      NetworkTarget target,
      String network,
      byte[] snapshotStateBytes,
      Point snapshotPoint,
      PraosParams praos,
      ChainDb chainDb,
      Path dbDir,
      BlockSink coreSink,
      BlockValidator blockValidator,
      AnchoredBranchLedger ancestors,
      boolean producing,
      BooleanSupplier running,
      LiveEpochNonce liveEpochNonce,
      PoolDistributionSource liveDistribution,
      SnapshotNodeQueryState snapshotQueryState,
      Optional<ShelleyGenesis> shelleyGenesis,
      com.zw3rk.bean.consensus.VrfKeyBinding vrfKeyBinding,
      com.zw3rk.bean.node.sync.SyncTimers timers,
      LongFunction<LeiosParams> leiosParamsForEpoch) {
    return multiPeer(
        peers,
        target,
        network,
        snapshotStateBytes,
        snapshotPoint,
        praos,
        chainDb,
        dbDir,
        coreSink,
        blockValidator,
        ancestors,
        producing,
        running,
        liveEpochNonce,
        liveDistribution,
        snapshotQueryState,
        shelleyGenesis,
        vrfKeyBinding,
        v -> {},
        timers,
        leiosParamsForEpoch);
  }

  /**
   * As above, and {@code validatorObserver} is handed the header validator the stage's checks use:
   * the parity harness digests its nonce tuple. The node passes none.
   */
  static SettledCatchUpBoot.Deps multiPeer(
      List<String> peers,
      NetworkTarget target,
      String network,
      byte[] snapshotStateBytes,
      Point snapshotPoint,
      PraosParams praos,
      ChainDb chainDb,
      Path dbDir,
      BlockSink coreSink,
      BlockValidator blockValidator,
      AnchoredBranchLedger ancestors,
      boolean producing,
      BooleanSupplier running,
      LiveEpochNonce liveEpochNonce,
      PoolDistributionSource liveDistribution,
      SnapshotNodeQueryState snapshotQueryState,
      Optional<ShelleyGenesis> shelleyGenesis,
      com.zw3rk.bean.consensus.VrfKeyBinding vrfKeyBinding,
      java.util.function.Consumer<PeerHeaderValidator> validatorObserver) {
    return multiPeer(
        peers,
        target,
        network,
        snapshotStateBytes,
        snapshotPoint,
        praos,
        chainDb,
        dbDir,
        coreSink,
        blockValidator,
        ancestors,
        producing,
        running,
        liveEpochNonce,
        liveDistribution,
        snapshotQueryState,
        shelleyGenesis,
        vrfKeyBinding,
        validatorObserver,
        com.zw3rk.bean.node.sync.SyncTimers.OFF,
        null);
  }

  /**
   * As above, with the per-phase timers of fast-sync plan W0 ({@code -Dcardano.bean.sync.timers});
   * {@code SyncTimers.OFF} installs nothing.
   */
  static SettledCatchUpBoot.Deps multiPeer(
      List<String> peers,
      NetworkTarget target,
      String network,
      byte[] snapshotStateBytes,
      Point snapshotPoint,
      PraosParams praos,
      ChainDb chainDb,
      Path dbDir,
      BlockSink coreSink,
      BlockValidator blockValidator,
      AnchoredBranchLedger ancestors,
      boolean producing,
      BooleanSupplier running,
      LiveEpochNonce liveEpochNonce,
      PoolDistributionSource liveDistribution,
      SnapshotNodeQueryState snapshotQueryState,
      Optional<ShelleyGenesis> shelleyGenesis,
      com.zw3rk.bean.consensus.VrfKeyBinding vrfKeyBinding,
      java.util.function.Consumer<PeerHeaderValidator> validatorObserver,
      com.zw3rk.bean.node.sync.SyncTimers timers,
      LongFunction<LeiosParams> leiosParamsForEpoch) {
    if (snapshotStateBytes == null || coreSink == null) {
      return null; // not a snapshot boot, or no composed core sink to fold through
    }
    // The stage dials with this validator. A W41 boot with no schedule must fail here, before
    // that dial, for the same reason followMultiPeer does (W42-DEV-2).
    MultiPeerFollowBoot.requireLeiosScheduleWhenW41HeadersAreJudged(leiosParamsForEpoch);
    EpochSchedule epochs = FullNodeMain.followEpochSchedule(false, shelleyGenesis, network);
    long stabilityWindow = praos.randomnessStabilisationWindow();
    MultiPeerFollowBoot.SnapshotSeed seed =
        MultiPeerFollowBoot.snapshotSeed(snapshotStateBytes, snapshotPoint, chainDb, dbDir, epochs);
    PeerHeaderValidator validator =
        MultiPeerFollowBoot.withCompleteOcertBaseline(
                MultiPeerFollowBoot.validatorFactory(
                    seed.nonces(),
                    seed.epoch(),
                    seed.ocert(),
                    seed.leadershipGateEpoch(),
                    seed.poolDistr(),
                    epochs,
                    praos,
                    liveDistribution,
                    snapshotQueryState,
                    vrfKeyBinding,
                    leiosParamsForEpoch))
            .get();
    foldStoredChain(validator, chainDb, seed.seedPoint(), snapshotPoint);
    validatorObserver.accept(validator);
    SettledCatchUpStore.HeaderCheck headerCheck =
        header -> {
          if (!validator.verify(header)) {
            throw new SettledCatchUpStore.Refusal(
                SettledCatchUpMetrics.Reason.HEADER_REFUSED,
                "the header validator refused slot " + header.slot());
          }
        };
    SettledCatchUpStore.Checks checks =
        checks(headerCheck, blockValidator, ancestors, chainDb, coreSink, snapshotQueryState);
    SettledCatchUpBoot.Handoff handoff =
        tip ->
            com.zw3rk.bean.node.TurboResidueNonceCheckpoint.writeAtHandoff(
                    chainDb,
                    seed.nonces(),
                    seed.epoch(),
                    seed.ocert(),
                    seed.seedPoint() != null ? seed.seedPoint().hash() : snapshotPoint.hash(),
                    seed.seedBlockNo(),
                    epochs,
                    stabilityWindow,
                    PraosNonceCheckpoint.defaultPath(dbDir),
                    folded -> validatorAgrees(validator, folded, tip))
                .isPresent();
    return new SettledCatchUpBoot.Deps(
        peers,
        target.magic(),
        21600, // Byron slots per epoch: only read for a Byron arm, which a Conway residue never has
        praos.securityParam(),
        snapshotPoint,
        chainDb,
        producing,
        running,
        liveEpochNonce == null ? null : liveEpochNonce::observeNetworkTip,
        SettledCatchUpBoot.MIN_RESPONDING_PEERS,
        checks,
        handoff,
        SettledCatchUpBoot.budgetMillis(),
        timers);
  }

  private static SettledCatchUpStore.Checks checks(
      SettledCatchUpStore.HeaderCheck headerCheck,
      BlockValidator blockValidator,
      AnchoredBranchLedger ancestors,
      ChainDb chainDb,
      BlockSink coreSink,
      SnapshotNodeQueryState snapshotQueryState) {
    LongSupplier maxBody =
        snapshotQueryState == null
            ? () -> 0
            : MultiPeerFollowBoot.maxBlockBodySizeSource(snapshotQueryState);
    BiConsumer<BlockView, Point> bodySizeJudge =
        blockValidator == null ? (view, point) -> {} : blockValidator::judgeBlockBodySize;
    MultiPeerBranchLedgerGate gate =
        MultiPeerFollowBoot.configuredGate(
            blockValidator, MultiPeerBranchLedgerGate.configuredMode(), ancestors, chainDb);
    return new SettledCatchUpStore.Checks(
        bodyCheck(maxBody, bodySizeJudge),
        headerCheck,
        ledgerJudge(gate),
        applier(chainDb, coreSink));
  }

  /**
   * Bring a freshly seeded validator to the ChainDb tip, as the follower does for a resume: with
   * {@link MultiPeerFollower#fastForwardToAnchor}, the follower's own code. The blocks stored by an
   * earlier, interrupted stage were validated when they were stored, so they are folded without
   * crypto, streamed one header at a time. Fails (and the stage does not run) when the stored chain
   * does not descend from the seed or the fold does not reach the tip, which the follower refuses
   * too (the #78 seed-gap guard and fold-truncation check).
   */
  static void foldStoredChain(
      PeerHeaderValidator validator, ChainDb chainDb, Point seedPoint, Point snapshotPoint) {
    Optional<StoredBlock> tip = chainDb.tip();
    if (tip.isEmpty()) {
      return; // nothing stored: the seed state is already right
    }
    Point seed = seedPoint != null && seedPoint.hash() != null ? seedPoint : snapshotPoint;
    if (!MultiPeerFollower.fastForwardToAnchor(validator, chainDb, seed, tip.get().hash())) {
      throw new IllegalStateException(
          "the chain store does not descend from the seed point or has a gap before its tip: a"
              + " stale store, so the stage does not run (the follower refuses it too)");
    }
  }

  /** Whether the validating validator's state is the state of the checkpoint folded from disk. */
  static boolean validatorAgrees(
      PeerHeaderValidator validator, PraosNonceCheckpoint folded, Point tip) {
    return validator.lastFoldedSlot() == tip.slotNo()
        && validator.currentEpoch() == folded.epoch()
        && validator.praosNonces().equals(folded.nonces())
        && validator.opcertCountersSnapshot().equals(folded.opcertCounters());
  }
}
