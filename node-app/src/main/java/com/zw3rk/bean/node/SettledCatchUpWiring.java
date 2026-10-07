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

import com.zw3rk.bean.consensus.praos.PraosNonceCheckpoint;
import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.PoolDistributionSource;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.node.genesis.ShelleyGenesis;
import com.zw3rk.bean.node.localclient.SnapshotNodeQueryState;
import com.zw3rk.bean.node.sync.SettledCatchUpBoot;
import com.zw3rk.bean.node.sync.SettledCatchUpMetrics;
import com.zw3rk.bean.node.sync.SettledCatchUpStore;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb.StoredBlock;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;

/**
 * Builds the {@link SettledCatchUpBoot.Deps} of the settled catch-up stage out of the follower's
 * own instances (review R7). It lives in this package because the follower's checks are
 * package-private. Every construction site is shared with the follower, not re-derived:
 *
 * <ul>
 *   <li>the body check is {@link MultiPeerFollower#verifyFetchedForkBlock} with the strict-wire
 *       posture {@code StrictWireValidation.enforcementConfigured()} read as {@code checkOnFetchTask}
 *       reads it, the body-size ceiling of {@link MultiPeerFollowBoot#maxBlockBodySizeSource} and
 *       the validator's block-body-size judge;
 *   <li>the header check is a {@link PeerHeaderValidator} built by {@link
 *       MultiPeerFollowBoot#validatorFactory} from {@link MultiPeerFollowBoot#snapshotSeed} (the
 *       resumable checkpoint, else the snapshot), over the epoch schedule of {@link
 *       FullNodeMain#followEpochSchedule} and the stability window of {@link PraosParams}; on the
 *       single-peer path it is {@link HeaderMonitor#check};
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
    return (block, point, raw) -> NodeFollower.persistFollowedBlock(chainDb, sink, point, block, raw);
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
    return batch -> {
      ChainDbReorgExecutor.BranchLedgerValidator.Verdict v = gate.validate(true, batch);
      if (v.refuse()) {
        throw new SettledCatchUpStore.Refusal(
            SettledCatchUpMetrics.Reason.LEDGER_REFUSED,
            "the ledger gate refused the batch: " + v.detail());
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
    if (snapshotStateBytes == null || coreSink == null) {
      return null; // not a snapshot boot, or no composed core sink to fold through
    }
    EpochSchedule epochs = FullNodeMain.followEpochSchedule(false, shelleyGenesis, network);
    long stabilityWindow = praos.randomnessStabilisationWindow();
    MultiPeerFollowBoot.SnapshotSeed seed =
        MultiPeerFollowBoot.snapshotSeed(snapshotStateBytes, snapshotPoint, chainDb, dbDir);
    PeerHeaderValidator validator =
        MultiPeerFollowBoot.validatorFactory(
                seed.nonces(),
                seed.epoch(),
                seed.ocert(),
                seed.leadershipGateEpoch(),
                seed.poolDistr(),
                epochs,
                praos,
                liveDistribution,
                snapshotQueryState)
            .get();
    foldStoredChain(validator, chainDb, seed.seedPoint(), snapshotPoint);
    SettledCatchUpStore.HeaderCheck headerCheck =
        header -> {
          if (!validator.verify(header)) {
            throw new SettledCatchUpStore.Refusal(
                SettledCatchUpMetrics.Reason.HEADER_REFUSED,
                "the header validator refused slot " + header.slot());
          }
        };
    SettledCatchUpStore.Checks checks = checks(headerCheck, blockValidator, ancestors, chainDb, coreSink, snapshotQueryState);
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
        SettledCatchUpBoot.budgetMillis());
  }

  /**
   * The single-peer stage. Its one peer is the operator's trust anchor, which the single-peer
   * follower already trusts entirely, so the stage asks for one responding peer. The header monitor
   * stands at the handoff, so no checkpoint is written. A single-peer producer has no network-tip
   * signal ({@code liveEpochNonce} is null on this path), so the stage does not run there.
   */
  public static SettledCatchUpBoot.Deps singlePeer(
      NetworkTarget target,
      Point snapshotPoint,
      byte[] snapshotStateBytes,
      PraosParams praos,
      ChainDb chainDb,
      BlockSink coreSink,
      BlockValidator blockValidator,
      AnchoredBranchLedger ancestors,
      HeaderMonitor headerMonitor,
      boolean producing,
      BooleanSupplier running,
      SnapshotNodeQueryState snapshotQueryState) {
    if (snapshotStateBytes == null || coreSink == null || headerMonitor == null) {
      return null;
    }
    SettledCatchUpStore.HeaderCheck headerCheck = headerMonitor::check; // as the follower does
    return new SettledCatchUpBoot.Deps(
        List.of(target.host() + ":" + target.port()),
        target.magic(),
        21600,
        praos.securityParam(),
        snapshotPoint,
        chainDb,
        producing,
        running,
        null,
        1,
        checks(headerCheck, blockValidator, ancestors, chainDb, coreSink, snapshotQueryState),
        null,
        SettledCatchUpBoot.budgetMillis());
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
   * Bring a freshly seeded validator to the ChainDb tip, as the follower does for a resume: the
   * blocks stored by an earlier, interrupted stage were validated when they were stored, so they are
   * folded without crypto. Fails (and the stage does not run) when the stored chain does not descend
   * from the seed, which the follower also refuses (the #78 seed-gap guard).
   */
  static void foldStoredChain(
      PeerHeaderValidator validator, ChainDb chainDb, Point seedPoint, Point snapshotPoint) {
    Optional<StoredBlock> seedStored =
        seedPoint != null && seedPoint.hash() != null
            ? chainDb.get(seedPoint.hash())
            : Optional.empty();
    Optional<StoredBlock> cur =
        seedStored.isPresent() ? chainDb.next(seedStored.get().hash()) : chainDb.next(null);
    if (cur.isEmpty()) {
      return; // nothing stored past the seed
    }
    if (seedStored.isEmpty()) {
      byte[] firstParent = BlockHeader.decode(cur.get().header()).prevHash();
      if (snapshotPoint != null && !Arrays.equals(firstParent, snapshotPoint.hash())) {
        throw new IllegalStateException(
            "the chain store's earliest block does not descend from the snapshot point: a stale"
                + " store, so the stage does not run (the follower refuses it too)");
      }
    }
    List<BlockHeader> headers = new ArrayList<>();
    while (cur.isPresent()) {
      headers.add(BlockHeader.decode(cur.get().header()));
      cur = chainDb.next(cur.get().hash());
    }
    validator.fastForwardThrough(headers);
  }

  /** Whether the validating validator's state is the state of the checkpoint folded from disk. */
  private static boolean validatorAgrees(
      PeerHeaderValidator validator, PraosNonceCheckpoint folded, Point tip) {
    return validator.lastFoldedSlot() == tip.slotNo()
        && validator.currentEpoch() == folded.epoch()
        && validator.praosNonces().equals(folded.nonces())
        && validator.opcertCountersSnapshot().equals(folded.opcertCounters());
  }
}
