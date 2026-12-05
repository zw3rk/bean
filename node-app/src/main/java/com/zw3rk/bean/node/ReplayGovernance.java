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
import com.zw3rk.bean.consensus.runtime.GovernanceTracker;
import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.consensus.utxo.LiveUtxo;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.Pots;
import com.zw3rk.bean.node.localclient.SnapshotNodeQueryState;
import com.zw3rk.bean.node.relay.ChainDbChainReader;
import com.zw3rk.bean.storage.ChainDb;
import java.util.Objects;
import java.util.Optional;

/**
 * The governance half of a snapshot boot's follow sink, for a harness that replays settled blocks
 * without a running node (the monitored soak). It makes the same calls {@link LedgerStage} makes
 * ({@code buildGovernance}, {@code buildRatifyMonitor}) and composes the sink in the follower's
 * order ({@link NodeBootstrap#composeFollowSink}): UTxO, pre-fold capture and governance, the
 * one-shot and protocol-version enactors, the ledger-state tracker, and the RATIFY monitor last.
 *
 * <p>WS45: a ledger-state tracker without the monitor returns only the deposits of proposals whose
 * own lifetime has ended. The follower also returns, at the same boundary, the enacted ids and
 * every other id the boundary removes — the siblings of an enacted action and the descendants of an
 * expired or removed one ({@link RatifyMonitor#removedDueToEnactmentForEpoch}). Without this sink
 * the soak's proposal-deposit total is not the follower's.
 *
 * <p>V3CM: the harness's block validator is handed to the one-shot enactor and the RATIFY monitor,
 * as {@link LedgerStage} and {@link ValidationStage} hand the node's. It then follows the
 * parameters each boundary enacts and the served protocol major, and it holds where they may be
 * unknown (C5-PP). Without it the validator judged every epoch under the snapshot's array: from
 * preview's epoch-736 PlutusV3 cost-model growth on, the soak hashed V3 language views with the
 * stale vector. No mempool is handed over (the harness has none).
 */
public final class ReplayGovernance {

  /**
   * The governance tracker, the monitor, the composed follow sink, the committee view and the
   * served state. {@code committeeSource} is the committee view the node's block validator judges
   * the COMMITTEE_CERTS / COMMITTEE_VOTERS rules against (NDC-4 committee, {@link
   * CommitteeStateSource}), or null when the snapshot keeps no committee seed (those rules then
   * judge and count nothing). {@code served} is the served state the monitor and the enactors keep
   * current (the source of the served protocol parameters).
   */
  public record Wiring(
      GovernanceTracker governance,
      RatifyMonitor monitor,
      BlockSink sink,
      java.util.function.Supplier<com.zw3rk.bean.ledger.conway.ConstitutionalCommitteeState>
          committeeSource,
      SnapshotNodeQueryState served) {}

  /**
   * SOAK-WIRE: hand {@code validator} the enacted governance view the node's block validator reads
   * (the prev-action roots, the constitution's guardrails), from the same lambdas {@link
   * GovernanceBoot#wireEnactedGovView} installs on a node: the served pparams and {@code
   * governed}'s monitor's enacted chain. Only for a validator {@link #snapshotBoot} was not given:
   * for one it was given, the monitor already wired the node's own view (with its staleness test
   * and boot relation), and this call would replace it with a looser one.
   */
  public static void wireEnactedGovView(BlockValidator validator, Wiring governed) {
    wireEnactedGovView(validator, governed.served()::protocolParametersCbor, governed.monitor());
  }

  /** {@link #wireEnactedGovView(BlockValidator, Wiring)} over an explicit served-pparams source. */
  static void wireEnactedGovView(
      BlockValidator validator,
      java.util.function.Supplier<byte[]> servedPParams,
      RatifyMonitor monitor) {
    GovernanceBoot.wireEnactedGovView(validator, null, servedPParams, monitor::enactedChain);
  }

  private ReplayGovernance() {}

  /**
   * Build the snapshot-boot governance over {@code ledger} and compose the follow sink.
   *
   * @param snapshotStateBytes the snapshot {@code state} the ledger tracker was seeded from
   * @param utxo the live UTxO the sink applies first
   * @param chainDb the replay's chain store (the served state's tip reader)
   * @param network the network name ({@code preview}, {@code preprod}, {@code mainnet})
   * @param basePoint the snapshot's chain point
   * @param ledger the snapshot-seeded ledger-state tracker
   * @throws IllegalStateException when the snapshot does not arm the governance tracker or the
   *     monitor, so a soak never silently runs without the deposit returns
   */
  public static Wiring snapshotBoot(
      byte[] snapshotStateBytes,
      LiveUtxo utxo,
      ChainDb chainDb,
      String network,
      LedgerPoint basePoint,
      LedgerStateTracker ledger,
      BlockValidator validator) {
    return snapshotBoot(
        snapshotStateBytes,
        utxo,
        chainDb,
        network,
        basePoint,
        ledger,
        com.zw3rk.bean.storage.CollateralFeeStore.inMemory(),
        validator);
  }

  /**
   * As above, recording each block's forfeited collateral into {@code collateralFees} from the UTxO
   * slot and pointing {@code ledger} at it, as the node does (WS44).
   *
   * @param validator the harness's block validator, built from the snapshot's parameters, which the
   *     enactors keep current; {@code null} only for a caller that judges no block
   */
  public static Wiring snapshotBoot(
      byte[] snapshotStateBytes,
      LiveUtxo utxo,
      ChainDb chainDb,
      String network,
      LedgerPoint basePoint,
      LedgerStateTracker ledger,
      com.zw3rk.bean.storage.CollateralFeeStore collateralFees,
      BlockValidator validator) {
    return snapshotBoot(
        snapshotStateBytes, utxo, null, chainDb, network, basePoint, ledger, collateralFees, validator);
  }

  /**
   * As above, with {@code utxoSink} applying the blocks to the UTxO instead of {@code utxo} itself
   * (HC21's oracle: the production {@code MultiForkUtxoSink} over the same store, so UTxO pins and
   * settles behave as on the node); {@code null} is {@code utxo}.
   */
  public static Wiring snapshotBoot(
      byte[] snapshotStateBytes,
      LiveUtxo utxo,
      BlockSink utxoSink,
      ChainDb chainDb,
      String network,
      LedgerPoint basePoint,
      LedgerStateTracker ledger,
      com.zw3rk.bean.storage.CollateralFeeStore collateralFees,
      BlockValidator validator) {
    Objects.requireNonNull(snapshotStateBytes, "snapshotStateBytes");
    Objects.requireNonNull(utxo, "utxo");
    Objects.requireNonNull(ledger, "ledger");
    SnapshotNodeQueryState served =
        new SnapshotNodeQueryState(snapshotStateBytes, utxo, new ChainDbChainReader(chainDb));
    FullNodeMain.GovernanceWiring wiring =
        FullNodeMain.buildGovernance(
            snapshotStateBytes,
            served,
            network,
            basePoint,
            false,
            utxo,
            Optional.empty(),
            validator,
            null,
            () -> ledger.ledgerState().pots().map(Pots::treasury).orElse(0L),
            Optional.empty(),
            Optional.empty(),
            ledger::stageEnactedRewardParams);
    GovernanceTracker governance = wiring.governanceTracker();
    if (governance == null) {
      throw new IllegalStateException("snapshot did not arm the governance tracker");
    }
    // StatefulValidationWiring seeds the served major the same way: it is already in force.
    try {
      governance.seedProtocolMajor(
          Math.toIntExact(GovernanceBoot.enactedProtocolMajor(served).getAsLong()));
    } catch (RuntimeException unreadable) {
      // keep the compiled-in default, as the node does
    }
    RatifyMonitor monitor =
        FullNodeMain.buildRatifyMonitor(
            wiring.ratifySeed(), governance, ledger, served, validator, null);
    if (monitor == null) {
      throw new IllegalStateException("snapshot did not arm the RATIFY monitor");
    }
    ledger.setCollateralFeeSource(
        com.zw3rk.bean.consensus.runtime.CollateralFeeSource.of(collateralFees));
    BlockSink sink =
        NodeBootstrap.composeFollowSink(
            utxo,
            utxoSink,
            governance,
            wiring.pvEnactor(),
            wiring.govEnactor(),
            ledger,
            null,
            monitor,
            null,
            null,
            collateralFees);
    // NDC-4 committee (SOAK-WIRE): the composition the node uses in LedgerStage, so a soak's block
    // validator judges and counts the committee rules instead of reporting judged == 0.
    CommitteeStateSource committee =
        CommitteeStateSource.of(
            governance,
            wiring.ratifySeed() == null ? null : wiring.ratifySeed().committee(),
            wiring.ratifySeed() == null ? null : wiring.ratifySeed().epochs()::epochOf);
    return new Wiring(governance, monitor, sink, committee.supplier(), served);
  }
}
