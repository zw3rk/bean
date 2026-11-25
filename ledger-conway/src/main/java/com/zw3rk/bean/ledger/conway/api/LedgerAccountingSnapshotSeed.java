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
package com.zw3rk.bean.ledger.conway.api;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborSegments;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.DRepActivity;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.NonMyopicFold;
import com.zw3rk.bean.ledger.conway.NonMyopicLikelihoods;
import com.zw3rk.bean.ledger.conway.PoolParameters;
import com.zw3rk.bean.ledger.conway.RewardParams;
import com.zw3rk.bean.ledger.conway.SnapshotGovStateLoader;
import com.zw3rk.bean.ledger.conway.SnapshotLoader;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.VoteDelegationState;
import java.lang.foreign.MemorySegment;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Map;

/** Private exact seed assembly for the public accounting provider. */
final class LedgerAccountingSnapshotSeed {

  record Seeded(
      LedgerState ledger,
      byte[] rawProtocol,
      String era,
      LedgerAccountingGovernanceState governanceState,
      LedgerAccountingProvider.Frontier frontier,
      Map<Transaction.Input, Long> liveOutputCoins,
      long pendingTreasuryDonation,
      NonMyopicFold nonMyopicFold) {

    Seeded {
      rawProtocol = rawProtocol.clone();
      era = LedgerAccountingProvider.requireEra(era);
      liveOutputCoins = Map.copyOf(liveOutputCoins);
      if (pendingTreasuryDonation < 0) {
        throw new IllegalArgumentException(
            "snapshot pending treasury donation exceeds signed coin");
      }
    }

    @Override
    public byte[] rawProtocol() {
      return rawProtocol.clone();
    }
  }

  private LedgerAccountingSnapshotSeed() {}

  static Seeded fromSnapshot(
      byte[] snapshotState, Iterable<LedgerAccountingProvider.UtxoSeed> liveUtxo) {
    byte[] state = snapshotState.clone();
    SnapshotTip tip = loadSnapshotTip(state);
    LedgerState ledger = new LedgerState();
    long epoch = SnapshotLoader.loadEpoch(state);
    ledger.seedSnapshots(
        SnapshotLoader.loadStakeSnapshot(state, 0),
        SnapshotLoader.loadStakeSnapshot(state, 1),
        SnapshotLoader.loadStakeSnapshot(state, 2),
        epoch);
    ledger.seedPoolVrf(SnapshotLoader.loadPoolDistr(state));
    ledger.seedPoolVrfKeys(SnapshotLoader.loadStakePoolVrfKeys(state));
    ledger.seedPoolParams(SnapshotLoader.loadPoolParameters(state, 2));
    ledger.seedPots(SnapshotLoader.loadPots(state));
    ledger.seedLiveFeePot(SnapshotLoader.loadUtxosFees(state));
    // LED12-2: the reward update at the next boundary rewards epoch E - 1, so it reads the
    // previous-epoch parameters (cgsPrevPParams, field 4); the current ones (field 3) are staged
    // at the snapshot epoch for the boundary after. Staging is a no-op when both are equal, so
    // snapshots with cgsCurPParams == cgsPrevPParams seed byte-identical checkpoints.
    RewardParams curRewardParams = SnapshotLoader.loadRewardParams(state);
    RewardParams prevRewardParams = SnapshotLoader.loadPreviousRewardParams(state, curRewardParams);
    ledger.seedRewardParams(prevRewardParams);
    ledger.stageRewardParams(epoch, curRewardParams);
    ledger.seedBlocksPrevEpoch(SnapshotLoader.loadBlocks(state, true));
    ledger.seedBlocksThisEpoch(SnapshotLoader.loadBlocks(state, false));

    Map<Credential, Long> rewards = new HashMap<>();
    Map<Credential, byte[]> delegations = new HashMap<>();
    SnapshotLoader.loadAccounts(state)
        .forEach(
            (credential, account) -> {
              rewards.put(credential, account.rewards());
              if (account.poolDelegation() != null) {
                delegations.put(credential, account.poolDelegation());
              }
            });
    ledger.seedRewards(rewards);
    // AR2-01: the accounting seed carried the identical delegated-only filter. Registration
    // membership is the accounts map's key set; delegation is a separate fact about a subset.
    ledger.seedRegisteredStake(rewards.keySet());
    ledger.seedDelegations(delegations);

    // These facets affect later accounting boundaries. A malformed facet fails the exact seed
    // rather than being silently dropped.
    ledger.seedCurrentPoolParams(SnapshotLoader.loadCurrentPoolParameters(state));
    ledger.seedPoolRelays(SnapshotLoader.loadStakePoolParams(state));
    ledger.seedStakeDeposits(SnapshotLoader.loadAccountDeposits(state));
    // L-REFUND-DREPSEED: and every pre-snapshot DRep's recorded deposit (VState DRepState field 2).
    ledger.seedDRepDeposits(
        SnapshotGovStateLoader.decodeDRepDeposits(SnapshotLoader.rawVState(state)));
    // DEBUG-EPOCHSTATE gate 1: and every pre-snapshot DRep's verbatim anchor (VState DRepState
    // field 1). Absent keys (SNothing anchors) stay absent.
    ledger.seedDRepAnchors(
        SnapshotGovStateLoader.decodeDRepAnchors(SnapshotLoader.rawVState(state)));
    ledger.seedDRepDelegators(
        SnapshotGovStateLoader.decodeDRepDelegators(SnapshotLoader.rawVState(state)));
    byte[] rawProtocol = SnapshotLoader.rawProtocolParams(state);
    ledger.seedPoolDeposit(SnapshotLoader.protocolParamsFromArray(rawProtocol).poolDeposit());
    // spsDeposit when the era carries it. A short StakePoolState contributes nothing.
    ledger.seedPoolDeposits(SnapshotLoader.loadPoolDeposits(state));
    // Same hole as the live tracker: psRetiring is not replayed, and POOLREAP refunds only the
    // seeded map. A PState shorter than four fields contributes nothing.
    ledger.seedPendingRetirements(SnapshotLoader.loadPendingRetirements(state));
    // psFutureStakePoolParams is not replayed either. A PState shorter than three fields
    // contributes nothing. Activation is the boundary's, not this seed's.
    ledger.seedFutureStakePools(SnapshotLoader.loadFutureStakePoolParams(state));
    byte[] rawConwayGov = SnapshotLoader.rawConwayGovState(state);
    var gov = SnapshotGovStateLoader.decode(rawConwayGov);
    // LED12-1: adopt the snapshot's completed RatifyState (DRComplete) at the first boundary.
    // Synthetic hand-built test snapshots may write a CBOR null/empty RatifyState; only that falls
    // back to pulser tallying. A RatifyState that is present and does not decode fails the seed
    // (ZD38): the fallback re-tallies the first boundary against live inputs and diverges.
    SnapshotGovStateLoader.DecodedRatifyState snapshotRatify =
        SnapshotGovStateLoader.decodeRatifyStateIfPresent(rawConwayGov);
    ledger.seedProposalDeposits(gov.govState().tabledProposals(), gov.expiresAfter());
    ledger.seedGovActionLifetime(SnapshotLoader.loadGovActionLifetime(rawProtocol));

    Map<Transaction.Input, Long> liveOutputCoins =
        seedExactUtxo(ledger, liveUtxo, SnapshotLoader.loadIncrementalStakeCredMap(state));
    // P5: the DReps and the expiries the fold continues from are the snapshot point's own (the
    // VState's vsDReps and vsNumDormantEpochs). `gov.dRepExpiry()` is the DRep pulser's copy,
    // frozen at the boundary into the snapshot's epoch: it misses every vote, update, registration
    // and unregistration of that epoch.
    DRepActivity drepActivity =
        SnapshotGovStateLoader.decodeDRepActivity(SnapshotLoader.rawVState(state));
    // The registered set is the key set of that same map, so a DRep cannot have an expiry and no
    // registration. Upstream has one map for both: every boundary freezes vsDReps into the pulser
    // (cardano-ledger a8202cd7f3, Conway/Governance.hs:504), which gives a DRep its delegated
    // stake only when the map holds it (computeDRepDistr, Conway/Governance/DRepPulser.hs:240),
    // and RATIFY looks the DRep up in it (Conway/Rules/Ratify.hs:264). Seeded from the pulser's
    // copy, a DRep that registered in the snapshot's epoch lost its delegators' stake, and its No
    // the denominator, at every boundary after the one the snapshot's own pulser decides.
    VoteDelegationState voteDelegation =
        VoteDelegationState.restore(
            SnapshotLoader.loadVoteDelegations(state), drepActivity.expiries().keySet());
    // T5: the boundary after the snapshot ratifies the proposals and votes its DRep pulser froze at
    // the boundary into the snapshot's epoch (psProposals; cardano-ledger a8202cd7f3,
    // Conway/Governance.hs:510 and Conway/Rules/Epoch.hs:300-319). `gov.govState()` is the live
    // set, which also holds what was tabled and voted during the snapshot's epoch.
    // X36: and by that pulser's DRep and pool distributions and DRep expiries (`gov`). A silent
    // pool's default vote is read from the reward account of its registration at the snapshot
    // point, which the pulser's snapshot does not carry.
    LedgerAccountingGovernanceState governanceState =
        LedgerAccountingGovernanceState.fromSnapshot(
            gov,
            voteDelegation,
            SnapshotGovStateLoader.decodeCommitteeAuthorizations(SnapshotLoader.rawVState(state)),
            SnapshotGovStateLoader.decodeCommitteeResignationAnchors(
                SnapshotLoader.rawVState(state)),
            epoch,
            drepActivity,
            SnapshotGovStateLoader.decodePulsingProposals(rawConwayGov),
            pool ->
                ledger
                    .currentPoolParametersOf(HexFormat.of().formatHex(pool.hash()))
                    .map(PoolParameters::rewardAccount),
            snapshotRatify);
    // DEBUG-EPOCHSTATE live assembly: seed the NonMyopic fold from the snapshot's esNonMyopic
    // when it carries one; synthetic fixtures (3-field EpochState) stay unseeded and tag 8
    // refuses there. A present-but-undecodable arm fails the exact seed.
    NonMyopicFold nonMyopicFold = new NonMyopicFold();
    SnapshotLoader.rawEsNonMyopicIfPresent(state)
        .ifPresent(nm -> nonMyopicFold.seed(NonMyopicLikelihoods.decodeItem(nm)));
    return new Seeded(
        ledger,
        rawProtocol,
        tip.era(),
        governanceState,
        tip.frontier(),
        liveOutputCoins,
        loadPendingTreasuryDonation(state),
        nonMyopicFold);
  }

  static Map<Transaction.Input, Long> seedExactUtxo(
      LedgerState ledger,
      Iterable<LedgerAccountingProvider.UtxoSeed> liveUtxo,
      Map<Credential, Long> expectedAggregate) {
    Map<Transaction.Input, Long> liveOutputCoins = new HashMap<>();
    for (LedgerAccountingProvider.UtxoSeed seed : liveUtxo) {
      Transaction.Input input =
          new Transaction.Input(seed.input().transactionId(), seed.input().index());
      long lovelace = seed.output().value().lovelace();
      if (liveOutputCoins.putIfAbsent(input, lovelace) != null) {
        throw new IllegalArgumentException("streamed live UTxO contains duplicate " + input);
      }
      ledger.seedUtxo(input, seed.output().address(), lovelace);
    }
    if (expectedAggregate != null
        && !normalize(expectedAggregate).equals(normalize(ledger.incrementalStakeByCredential()))) {
      throw new IllegalArgumentException(
          "streamed live UTxO does not match the snapshot incremental-stake aggregate");
    }
    LedgerAccountingCheckpointCodec.validateLiveStake(
        ledger.incrementalStakeByCredential(), ledger.incrementalStakeIndex(), liveOutputCoins);
    return Map.copyOf(liveOutputCoins);
  }

  private static Map<Credential, Long> normalize(Map<Credential, Long> values) {
    Map<Credential, Long> normalized = new HashMap<>();
    values.forEach(
        (credential, amount) -> {
          if (amount != 0) {
            normalized.put(credential, amount);
          }
        });
    return normalized;
  }

  private record SnapshotTip(LedgerAccountingProvider.Frontier frontier, String era) {}

  private static SnapshotTip loadSnapshotTip(byte[] state) {
    CborReader reader = new CborReader(MemorySegment.ofArray(state));
    requireArray(reader, 2, "snapshot state");
    reader.readUInt();
    requireArray(reader, 2, "snapshot body");
    reader.skipValue();
    requireArray(reader, 2, "snapshot header state");
    long withOrigin = reader.readArrayHeader();
    if (withOrigin == 0) {
      throw new IllegalStateException("a snapshot-state seed must carry an annotated chain tip");
    }
    if (withOrigin != 1) {
      throw new IllegalStateException(
          "snapshot frontier expected origin or one annotated tip, got " + withOrigin);
    }
    requireArray(reader, 2, "snapshot annotated era tip");
    long eraIndex = reader.readUInt();
    if (eraIndex != 6L) {
      throw new IllegalStateException(
          "accounting snapshot-state must be exact Conway era index 6, got " + eraIndex);
    }
    requireArray(reader, 3, "snapshot annotated tip");
    long slot = reader.readUInt();
    byte[] hash = CborSegments.bytes(reader.readByteString());
    long blockNo = reader.readUInt();
    return new SnapshotTip(
        LedgerAccountingProvider.Frontier.at(
            new LedgerAccountingProvider.Point(slot, hash), blockNo),
        "CONWAY");
  }

  private static long loadPendingTreasuryDonation(byte[] state) {
    CborReader reader = new CborReader(MemorySegment.ofArray(state));
    walkToNewEpochState(reader);
    enterAndSkipTo(reader, 3, "NewEpochState");
    enterAndSkipTo(reader, 1, "EpochState");
    enterAndSkipTo(reader, 1, "LedgerState");
    enterAndSkipTo(reader, 5, "UTxOState");
    return reader.readUInt();
  }

  private static void walkToNewEpochState(CborReader reader) {
    requireArray(reader, 2, "snapshot state");
    reader.readUInt();
    requireArray(reader, 2, "snapshot body");
    long arms = reader.readArrayHeader();
    if (arms < 1) {
      throw new IllegalStateException("snapshot ledger telescope has no current era");
    }
    for (long index = 0; index < arms - 1; index++) {
      reader.skipValue();
    }
    requireArray(reader, 2, "snapshot current era");
    reader.skipValue();
    requireArray(reader, 2, "snapshot versioned ledger state");
    reader.readUInt();
    enterAndSkipTo(reader, 1, "Shelley ledger state");
  }

  private static void enterAndSkipTo(CborReader reader, int index, String label) {
    long arity = reader.readArrayHeader();
    if (arity >= 0 && arity <= index) {
      throw new IllegalStateException(
          label + " does not contain required field " + index + " (arity " + arity + ")");
    }
    for (int skipped = 0; skipped < index; skipped++) {
      if (arity < 0 && reader.atBreak()) {
        throw new IllegalStateException(label + " ended before required field " + index);
      }
      reader.skipValue();
    }
  }

  private static void requireArray(CborReader reader, long expected, String label) {
    LedgerAccountingProvider.requireArray(reader, expected, label);
  }
}
