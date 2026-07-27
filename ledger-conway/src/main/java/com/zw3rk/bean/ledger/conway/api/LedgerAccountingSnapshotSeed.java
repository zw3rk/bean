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
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.DelegationCerts;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.RatifyRules.GovRelation;
import com.zw3rk.bean.ledger.conway.SnapshotGovStateLoader;
import com.zw3rk.bean.ledger.conway.SnapshotLoader;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.VoteDelegationState;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;

/** Private exact seed assembly for the public accounting provider. */
final class LedgerAccountingSnapshotSeed {

  record Seeded(
      LedgerState ledger,
      byte[] rawProtocol,
      GovState govState,
      VoteDelegationState voteDelegation,
      GovRelation relation,
      LedgerAccountingProvider.Frontier frontier,
      Map<Transaction.Input, Long> liveOutputCoins,
      long pendingTreasuryDonation) {

    Seeded {
      rawProtocol = rawProtocol.clone();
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

  record BoundaryState(
      GovState govState, VoteDelegationState voteDelegation, GovRelation relation) {}

  private LedgerAccountingSnapshotSeed() {}

  static Seeded fromSnapshot(
      byte[] snapshotState, Iterable<LedgerAccountingProvider.UtxoSeed> liveUtxo) {
    byte[] state = snapshotState.clone();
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
    ledger.seedRewardParams(SnapshotLoader.loadRewardParams(state));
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
    ledger.seedDelegations(delegations);

    // These facets affect later accounting boundaries. A malformed facet fails the exact seed
    // rather than being silently dropped.
    ledger.seedCurrentPoolParams(SnapshotLoader.loadCurrentPoolParameters(state));
    ledger.seedPoolRelays(SnapshotLoader.loadStakePoolParams(state));
    ledger.seedStakeDeposits(SnapshotLoader.loadAccountDeposits(state));
    byte[] rawProtocol = SnapshotLoader.rawProtocolParams(state);
    ledger.seedPoolDeposit(SnapshotLoader.protocolParamsFromArray(rawProtocol).poolDeposit());
    var gov = SnapshotGovStateLoader.decode(SnapshotLoader.rawConwayGovState(state));
    ledger.seedProposalDeposits(gov.govState().tabledProposals(), gov.expiresAfter());
    ledger.seedGovActionLifetime(SnapshotLoader.loadGovActionLifetime(rawProtocol));

    Map<Transaction.Input, Long> liveOutputCoins =
        seedExactUtxo(ledger, liveUtxo, SnapshotLoader.loadIncrementalStakeCredMap(state));
    VoteDelegationState voteDelegation =
        VoteDelegationState.restore(
            SnapshotLoader.loadVoteDelegations(state), gov.dRepExpiry().keySet());
    return new Seeded(
        ledger,
        rawProtocol,
        gov.govState(),
        voteDelegation,
        gov.govRelation(),
        loadSnapshotFrontier(state),
        liveOutputCoins,
        loadPendingTreasuryDonation(state));
  }

  static Map<Transaction.Input, Long> seedExactUtxo(
      LedgerState ledger,
      Iterable<LedgerAccountingProvider.UtxoSeed> liveUtxo,
      Map<Credential, Long> expectedAggregate) {
    Map<Transaction.Input, Long> liveOutputCoins = new HashMap<>();
    for (LedgerAccountingProvider.UtxoSeed seed : liveUtxo) {
      Transaction.Input input = new Transaction.Input(seed.transactionId(), seed.index());
      if (liveOutputCoins.putIfAbsent(input, seed.lovelace()) != null) {
        throw new IllegalArgumentException("streamed live UTxO contains duplicate " + input);
      }
      ledger.seedUtxo(input, seed.address(), seed.lovelace());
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

  static BoundaryState fromBoundarySeed(LedgerAccountingProvider.BoundaryStateSeed seed) {
    GovState govState = GovState.EMPTY;
    VoteDelegationState voteDelegation = VoteDelegationState.EMPTY;
    for (LedgerAccountingProvider.SeedTransaction transaction : seed.transactions()) {
      ConwayTx.DecodedTransaction decoded =
          ConwayTx.decodeTransaction(transaction.standaloneTransaction());
      if (!decoded.valid()) {
        throw new IllegalArgumentException("a boundary seed transaction must be phase-2 valid");
      }
      if (!Arrays.equals(decoded.body().txId(), transaction.transactionId())) {
        throw new IllegalArgumentException(
            "boundary seed transaction id does not match its body hash");
      }
      govState =
          govState.applyTx(transaction.transactionId(), Governance.fromTxBody(decoded.rawBody()));
      voteDelegation = voteDelegation.applyTx(DelegationCerts.fromTxBody(decoded.rawBody()));
    }
    return new BoundaryState(govState, voteDelegation, seed.relation().toInternal());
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

  private static LedgerAccountingProvider.Frontier loadSnapshotFrontier(byte[] state) {
    CborReader reader = new CborReader(MemorySegment.ofArray(state));
    requireArray(reader, 2, "snapshot state");
    reader.readUInt();
    requireArray(reader, 2, "snapshot body");
    reader.skipValue();
    requireArray(reader, 2, "snapshot header state");
    long withOrigin = reader.readArrayHeader();
    if (withOrigin == 0) {
      return LedgerAccountingProvider.Frontier.origin();
    }
    if (withOrigin != 1) {
      throw new IllegalStateException(
          "snapshot frontier expected origin or one annotated tip, got " + withOrigin);
    }
    requireArray(reader, 2, "snapshot annotated era tip");
    long eraIndex = reader.readUInt();
    if (eraIndex != 6L) {
      throw new IllegalStateException(
          "snapshot frontier era index " + eraIndex + " is not Conway (6)");
    }
    requireArray(reader, 3, "snapshot annotated tip");
    long slot = reader.readUInt();
    byte[] hash = reader.readByteString().toArray(ValueLayout.JAVA_BYTE);
    long blockNo = reader.readUInt();
    return LedgerAccountingProvider.Frontier.at(
        new LedgerAccountingProvider.Point(slot, hash), blockNo);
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
    long actual = reader.readArrayHeader();
    if (actual != expected) {
      throw new IllegalStateException(label + " expected " + expected + " fields, got " + actual);
    }
  }
}
