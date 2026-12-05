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
package com.zw3rk.bean.diagnostics.snapshot;

import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.consensus.utxo.LiveUtxo;
import com.zw3rk.bean.diagnostics.checkpoint.LedgerCheckpointResume;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.RewardParams;
import com.zw3rk.bean.ledger.conway.SnapshotGovStateLoader;
import com.zw3rk.bean.ledger.conway.SnapshotGovStateLoader.SnapshotGovState;
import com.zw3rk.bean.ledger.conway.SnapshotLoader;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.function.Consumer;

/**
 * Shared construction of the live ledger-state tracker and governance bootstrap seed.
 *
 * <p>This class owns the exact TRUST-restore, snapshot-seed, fail-soft optional seed, and
 * governance epoch-schedule checks. A snapshot-less node supplies its already-parsed genesis
 * constants plus the one node-specific seeding callback.
 */
public final class SnapshotLedgerStateFactory {

  private static final System.Logger LOG =
      System.getLogger(SnapshotLedgerStateFactory.class.getName());

  private SnapshotLedgerStateFactory() {}

  /** Inputs needed to construct the snapshot-less genesis tracker. */
  public record GenesisBootstrap(
      long epochLength,
      long slotCoeffInverse,
      long maxLovelaceSupply,
      Consumer<LedgerState> seed) {}

  /** Governance state and epoch metadata decoded from the same snapshot. */
  public record GovernanceSeed(
      SnapshotGovState seed,
      Map<Credential, Optional<Credential>> committeeHotAuthorizations,
      Map<Credential, byte[]> committeeResignationAnchors,
      EpochSchedule epochs,
      long bootstrapEpoch,
      long committeeMinSize) {}

  /**
   * Decode the governance seed, returning null (and logging) when decoding or the epoch self-check
   * fails.
   */
  public static GovernanceSeed decodeGovernanceSeed(
      byte[] snapshotStateBytes,
      byte[] protocolParametersCbor,
      String network,
      LedgerPoint basePoint) {
    try {
      SnapshotGovState seed =
          SnapshotGovStateLoader.decode(SnapshotLoader.rawConwayGovState(snapshotStateBytes));
      Map<Credential, Optional<Credential>> committeeHotAuthorizations =
          SnapshotGovStateLoader.decodeCommitteeAuthorizations(
              SnapshotLoader.rawVState(snapshotStateBytes));
      Map<Credential, byte[]> committeeResignationAnchors =
          SnapshotGovStateLoader.decodeCommitteeResignationAnchors(
              SnapshotLoader.rawVState(snapshotStateBytes));
      long bootstrapEpoch = SnapshotLoader.loadEpoch(snapshotStateBytes);
      long committeeMinSize = SnapshotLoader.loadCommitteeMinSize(protocolParametersCbor);
      EpochSchedule epochs = EpochSchedule.forNetwork(network);
      if (basePoint == null || !epochs.agreesWith(basePoint.slot(), bootstrapEpoch)) {
        System.err.printf(
            "governance enactment disabled: epoch schedule for %s does not match the snapshot"
                + " (slot %s -> epoch %d, expected %d)%n",
            network,
            basePoint == null ? "?" : basePoint.slot(),
            basePoint == null ? -1 : epochs.epochOf(basePoint.slot()),
            bootstrapEpoch);
        return null;
      }
      return new GovernanceSeed(
          seed,
          committeeHotAuthorizations,
          committeeResignationAnchors,
          epochs,
          bootstrapEpoch,
          committeeMinSize);
    } catch (RuntimeException e) {
      LOG.log(
          System.Logger.Level.WARNING,
          "governance enactment disabled: failed to decode the snapshot seed: " + e);
      return null;
    }
  }

  /**
   * Build the live tracker from a validated checkpoint, genesis seed, or Mithril snapshot.
   *
   * <p>TRUST checkpoint restore failure aborts boot: the caller has already retained the
   * checkpoint UTxO overlay and replay floor, so falling back to snapshot ledger state would mix
   * two chain points. Without a resume, optional snapshot substructures remain fail-soft; failure
   * of the core <i>snapshot</i> seed logs and returns null.
   *
   * <p><b>The genesis seed is the exception: it fails closed</b> (BEAN-ADR-20260817-06). A caller
   * reaches the genesis branch only by having supplied a {@code GenesisBootstrap}, i.e. an operator
   * passed {@code --shelley-genesis} and asked for a seeded tracker. Swallowing that failure into a
   * null tracker was silent in exactly the configuration that matters: on a <b>cold</b> boot {@code
   * StorageWiring} parses the genesis first and the process dies loudly, but on a <b>warm</b> boot
   * the cached raw base means {@code StorageWiring} never parses, so this was the only reader — and
   * the snapshot-less boot's mempool starts relaxed, so {@code
   * FullNodeMain.requireProducerValidationStateSource} does not fire either. The node came up with
   * no σ, was never elected, and said so in one line on stderr.
   *
   * @param undoDepthK this network's Ouroboros k — the depth of the tracker's per-block inverse
   *     log. It must cover every rollback the committed store admits, so the composition root
   *     passes the same k it bounded the store with (K-KPARAM).
   */
  public static LedgerStateTracker build(
      byte[] snapshotStateBytes,
      LiveUtxo snapshotUtxo,
      String network,
      boolean snapshotNetworkSupported,
      Optional<GenesisBootstrap> genesis,
      Optional<LedgerCheckpointResume.Validated> resume,
      long snapshotSlotCoeffInverse,
      long snapshotMaxLovelaceSupply,
      int undoDepthK) {
    return build(
        snapshotStateBytes,
        snapshotUtxo,
        network,
        snapshotNetworkSupported,
        genesis,
        resume,
        snapshotSlotCoeffInverse,
        snapshotMaxLovelaceSupply,
        undoDepthK,
        undoDepthK);
  }

  /**
   * As above, with the network's <b>genesis</b> {@code securityParam} passed separately from the
   * undo depth. The undo log may be floored deeper than k (NDC-B15: the governance tracker keeps
   * 2160), but every stability computation -- here the leadership-settlement window {@code
   * ceil(3k/f)} -- must use the genesis k, as upstream's {@code computeStabilityWindow} does.
   *
   * @param genesisSecurityParamK the network's genesis k (108 magic-164, 432 Preview, 2160 mainnet)
   */
  public static LedgerStateTracker build(
      byte[] snapshotStateBytes,
      LiveUtxo snapshotUtxo,
      String network,
      boolean snapshotNetworkSupported,
      Optional<GenesisBootstrap> genesis,
      Optional<LedgerCheckpointResume.Validated> resume,
      long snapshotSlotCoeffInverse,
      long snapshotMaxLovelaceSupply,
      int undoDepthK,
      int genesisSecurityParamK) {
    return build(
        snapshotStateBytes,
        snapshotUtxo,
        network,
        snapshotNetworkSupported,
        genesis,
        resume,
        snapshotSlotCoeffInverse,
        snapshotMaxLovelaceSupply,
        undoDepthK,
        genesisSecurityParamK,
        null);
  }

  /**
   * As above, with the incremental-stake seed replaced by {@code incrementalStakeSeed} when it is
   * non-null (CKD: the settled checkpointer's tracker shares the live tracker's entries instead of
   * scanning the UTxO again). {@code null} scans {@code snapshotUtxo}, as before.
   */
  public static LedgerStateTracker build(
      byte[] snapshotStateBytes,
      LiveUtxo snapshotUtxo,
      String network,
      boolean snapshotNetworkSupported,
      Optional<GenesisBootstrap> genesis,
      Optional<LedgerCheckpointResume.Validated> resume,
      long snapshotSlotCoeffInverse,
      long snapshotMaxLovelaceSupply,
      int undoDepthK,
      int genesisSecurityParamK,
      java.util.function.Consumer<LedgerState> incrementalStakeSeed) {
    final java.util.function.Consumer<LedgerState> utxoSeed =
        incrementalStakeSeed != null
            ? incrementalStakeSeed
            : state -> snapshotUtxo.forEachLiveOutput(state::seedUtxo);
    if (resume.isPresent()
        && snapshotStateBytes != null
        && snapshotUtxo != null
        && snapshotNetworkSupported) {
      try {
        EpochSchedule epochs = EpochSchedule.forNetwork(network);
        LedgerState ls =
            LedgerCheckpointResume.restoreLedgerState(resume.get(), utxoSeed);
        System.out.printf(
            "↻ #157 TRUST resume: ledger-state tracker restored from the checkpoint at slot %d"
                + " (epoch %d) — incremental stake re-derived from the resumed overlay%n",
            resume.get().settledPoint().slot(), ls.currentEpoch());
        ls.seedJournalAnchor(resume.get().settledPoint()); // HC21: the anchor of past-point reads
        LedgerStateTracker tracker =
            new LedgerStateTracker(
                ls,
                epochs,
                snapshotSlotCoeffInverse,
                epochs.shelleyEpochLength(),
                snapshotMaxLovelaceSupply,
                undoDepthK);
        // CON-15: the GENESIS k (never the floored undo depth) — the leadership-settlement window
        // is `ceil(3k/f)` from the genesis Praos parameters, not `3/10 · epochLength`.
        tracker.setSecurityParamK(genesisSecurityParamK);
        return tracker;
      } catch (RuntimeException e) {
        // SnapshotBoot has already kept the checkpoint overlay and advanced the replay floor.
        // Only aborting boot preserves their agreement with the ledger-state tracker.
        throw new IllegalStateException(
            "TRUST resume: ledger-state restoration failed at checkpoint slot "
                + resume.get().settledPoint().slot(),
            e);
      }
    }

    if (snapshotStateBytes == null && genesis.isPresent()) {
      try {
        GenesisBootstrap bootstrap = genesis.orElseThrow();
        EpochSchedule epochs = EpochSchedule.fromGenesis(bootstrap.epochLength());
        LedgerState ls = new LedgerState();
        bootstrap.seed().accept(ls);
        System.out.printf(
            "📊 live ledger-state tracker seeded from shelley-genesis at epoch 0 "
                + "(%d pool(s) with σ>0, reward-bearing maxSupply=%d)%n",
            ls.poolDistributionForEpoch(0L).map(pd -> pd.pools().size()).orElse(0),
            bootstrap.maxLovelaceSupply());
        LedgerStateTracker tracker =
            new LedgerStateTracker(
                ls,
                epochs,
                bootstrap.slotCoeffInverse(),
                bootstrap.epochLength(),
                bootstrap.maxLovelaceSupply(),
                undoDepthK);
        // CON-15: the GENESIS k (never the floored undo depth) — the leadership-settlement window
        // is `ceil(3k/f)` from the genesis Praos parameters, not `3/10 · epochLength`.
        tracker.setSecurityParamK(genesisSecurityParamK);
        return tracker;
      } catch (RuntimeException e) {
        // Fail closed: --shelley-genesis was supplied, so a seed failure is a boot failure, not a
        // silently degraded node. The old `return null` here was reachable on a warm boot only —
        // the very boot on which nothing else parses the genesis. See the class javadoc above.
        throw new IllegalStateException(
            "from-genesis ledger-state tracker could not be seeded from the supplied"
                + " shelley-genesis: "
                + e,
            e);
      }
    }
    if (snapshotStateBytes == null || snapshotUtxo == null || !snapshotNetworkSupported) {
      return null;
    }

    try {
      EpochSchedule epochs = EpochSchedule.forNetwork(network);
      long snapshotEpoch = SnapshotLoader.loadEpoch(snapshotStateBytes);
      LedgerState ls = new LedgerState();
      ls.seedSnapshots(
          SnapshotLoader.loadStakeSnapshot(snapshotStateBytes, 0),
          SnapshotLoader.loadStakeSnapshot(snapshotStateBytes, 1),
          SnapshotLoader.loadStakeSnapshot(snapshotStateBytes, 2),
          snapshotEpoch);
      ls.seedPoolVrf(SnapshotLoader.loadPoolDistr(snapshotStateBytes));
      ls.seedPoolVrfKeys(SnapshotLoader.loadStakePoolVrfKeys(snapshotStateBytes));
      ls.seedPoolParams(SnapshotLoader.loadPoolParameters(snapshotStateBytes, 2));
      try {
        ls.seedCurrentPoolParams(SnapshotLoader.loadCurrentPoolParameters(snapshotStateBytes));
      } catch (RuntimeException e) {
        LOG.log(
            System.Logger.Level.WARNING,
            "current pool params unavailable (GetStakePoolParams may be stale): " + e);
      }
      try {
        ls.seedPoolRelays(SnapshotLoader.loadStakePoolParams(snapshotStateBytes));
      } catch (RuntimeException e) {
        LOG.log(
            System.Logger.Level.WARNING,
            "ledger-peer relays unavailable (peer discovery degraded): " + e);
      }
      try {
        ls.seedPoolRawWire(SnapshotLoader.loadStakePoolRawWire(snapshotStateBytes));
      } catch (RuntimeException e) {
        LOG.log(
            System.Logger.Level.WARNING,
            "pool relays/metadata raw-wire unavailable (N2C re-emit re-encoded): " + e);
      }
      ls.seedPots(SnapshotLoader.loadPots(snapshotStateBytes));
      // ssFee stays the reward-update input; the live pot is utxosFees (preview e1431).
      ls.seedLiveFeePot(SnapshotLoader.loadUtxosFees(snapshotStateBytes));
      // LED12-2: seed the previous-epoch parameters (cgsPrevPParams) for the next reward update
      // and stage the current ones at the snapshot epoch (a no-op when both are equal).
      RewardParams curRewardParams = SnapshotLoader.loadRewardParams(snapshotStateBytes);
      RewardParams prevRewardParams =
          SnapshotLoader.loadPreviousRewardParams(snapshotStateBytes, curRewardParams);
      ls.seedRewardParams(prevRewardParams);
      ls.stageRewardParams(snapshotEpoch, curRewardParams);
      ls.seedPoolDeposit(SnapshotLoader.loadProtocolParams(snapshotStateBytes).poolDeposit());
      // X38: the keyDeposit in force at the snapshot point, which a tag-0 registration records as
      // its account's deposit from here on (σ follows an enacted change, and the checkpoint keeps
      // it). Not on a checkpoint resume: that state carries its own.
      ls.seedKeyDeposit(SnapshotLoader.loadProtocolParams(snapshotStateBytes).keyDeposit());
      // spsDeposit, when this era's StakePoolState carries the uint. Absent → poolDeposit at reap.
      ls.seedPoolDeposits(SnapshotLoader.loadPoolDeposits(snapshotStateBytes));
      // A retirement certified before the snapshot is not in the replayed blocks. POOLREAP refunds
      // only pools already in pendingRetirements (mainnet e652: pool f340eef5… → epoch 653).
      ls.seedPendingRetirements(SnapshotLoader.loadPendingRetirements(snapshotStateBytes));
      // Same hole as psRetiring. POOLREAP activates field 2 after SNAP (Conway EPOCH). Seeding
      // without applying, or applying at seed time, would pay the wrong margin at the boundary.
      ls.seedFutureStakePools(SnapshotLoader.loadFutureStakePoolParams(snapshotStateBytes));
      ls.seedBlocksPrevEpoch(SnapshotLoader.loadBlocks(snapshotStateBytes, true));
      ls.seedBlocksThisEpoch(SnapshotLoader.loadBlocks(snapshotStateBytes, false));
      Map<Credential, Long> rewardBalances = new HashMap<>();
      Map<Credential, byte[]> delegations = new HashMap<>();
      SnapshotLoader.loadAccounts(snapshotStateBytes)
          .forEach(
              (cred, account) -> {
                rewardBalances.put(cred, account.rewards());
                if (account.poolDelegation() != null) {
                  delegations.put(cred, account.poolDelegation());
                }
              });
      ls.seedRewards(rewardBalances);
      // AR2-01: registration membership comes from the FULL accounts map, not from the delegated
      // subset. The DState accounts map IS the registered set, and it is already decoded here — the
      // delegation filter below is about who delegates, which is a different question. Seeding
      // membership from `delegations` alone made every registered-but-undelegated credential look
      // unregistered to the enforced #204 rules, false-rejecting chain-valid withdrawals.
      ls.seedRegisteredStake(rewardBalances.keySet());
      ls.seedDelegations(delegations);
      try {
        ls.seedStakeDeposits(SnapshotLoader.loadAccountDeposits(snapshotStateBytes));
      } catch (RuntimeException e) {
        LOG.log(
            System.Logger.Level.WARNING,
            "stake-deposit seed unavailable (GetStakeDelegDeposits falls back to keyDeposit): "
                + e);
      }
      try {
        // L-REFUND-DREPSEED: every pre-snapshot DRep's recorded deposit (VState DRepState field
        // 2), so its later unreg_drep_cert meets upstream's exact refund equality.
        ls.seedDRepDeposits(
            SnapshotGovStateLoader.decodeDRepDeposits(
                SnapshotLoader.rawVState(snapshotStateBytes)));
      } catch (RuntimeException e) {
        LOG.log(
            System.Logger.Level.WARNING,
            "DRep-deposit seed unavailable (unreg_drep refunds fall back to ppDRepDeposit): " + e);
      }
      try {
        SnapshotGovState govSeed =
            SnapshotGovStateLoader.decode(SnapshotLoader.rawConwayGovState(snapshotStateBytes));
        ls.seedProposalDeposits(govSeed.govState().tabledProposals(), govSeed.expiresAfter());
        ls.seedGovActionLifetime(
            SnapshotLoader.loadGovActionLifetime(
                SnapshotLoader.rawProtocolParams(snapshotStateBytes)));
        System.out.printf(
            "🏛️  seeded %d tabled gov-action deposits for boundary return%n",
            govSeed.govState().tabledProposals().size());
      } catch (RuntimeException e) {
        LOG.log(
            System.Logger.Level.WARNING,
            "gov-action deposit returns unavailable (σ may undercount proposers): " + e);
      }
      utxoSeed.accept(ls);
      // HC21: the snapshot point is the state before the first journaled block. Only past-point
      // reads use it, so a snapshot whose header-state tip cannot be read seeds no anchor (the
      // anchor's past-point acquire is then refused) instead of disabling the tracker.
      try {
        ls.seedJournalAnchor(SnapshotLoader.loadChainPoint(snapshotStateBytes));
      } catch (RuntimeException e) {
        LOG.log(System.Logger.Level.WARNING, "past-point journal anchor not seeded: " + e);
      }
      System.out.printf("📊 live ledger-state tracker seeded at epoch %d%n", snapshotEpoch);
      LedgerStateTracker tracker =
          new LedgerStateTracker(
              ls,
              epochs,
              snapshotSlotCoeffInverse,
              epochs.shelleyEpochLength(),
              snapshotMaxLovelaceSupply,
              undoDepthK);
      // CON-15: the GENESIS k (never the floored undo depth) — the leadership-settlement window
      // is `ceil(3k/f)` from the genesis Praos parameters, not `3/10 · epochLength`.
      tracker.setSecurityParamK(genesisSecurityParamK);
      return tracker;
    } catch (RuntimeException e) {
      LOG.log(System.Logger.Level.WARNING, "live ledger-state tracker disabled: " + e);
      return null;
    }
  }
}
