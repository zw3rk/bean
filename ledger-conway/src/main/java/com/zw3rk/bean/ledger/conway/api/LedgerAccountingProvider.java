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
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.DelegationCerts;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.Governance.GovActionId;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment.CommitteeMember;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment.CommitteeState;
import com.zw3rk.bean.ledger.conway.IncrementalStake;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.LedgerStateCheckpointCodec;
import com.zw3rk.bean.ledger.conway.LiveRatifyInputs;
import com.zw3rk.bean.ledger.conway.Pots;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.RatifyLoop;
import com.zw3rk.bean.ledger.conway.RatifyRules.GovRelation;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.RewardsCalculator;
import com.zw3rk.bean.ledger.conway.SnapshotLoader;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.TxStakeCerts;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.VoteDelegationState;
import com.zw3rk.bean.ledger.conway.governance.GovStateCheckpointCodec;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.math.BigInteger;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;

/**
 * zw3rk-owned accounting, epoch-boundary, rollback, and checkpoint provider for owner-external
 * indexers.
 *
 * <p>This is deliberately not a general ledger engine. Its input is an exact snapshot/checkpoint
 * plus an ordered block stream. Its output is immutable accounting value data. The mutable ledger
 * state, certificate fold, reward rotation, governance relation, protocol-parameter enactment, and
 * checkpoint snapshot remain private to this class.
 *
 * <p>The provider is not internally synchronized: callers must serialize mutations. Returned values
 * may be read from other threads because all arrays and collections cross the boundary as owned
 * copies.
 */
public final class LedgerAccountingProvider {

  private static final int CHECKPOINT_PAYLOAD_ARITY = 17;
  private static final HexFormat HEX = HexFormat.of();
  private static final Comparator<byte[]> UNSIGNED_BYTES = Arrays::compareUnsigned;
  private static final Comparator<Credential> CREDENTIAL_ORDER =
      Comparator.comparing(Credential::isScript).thenComparing(Credential::hash, UNSIGNED_BYTES);
  private static final Comparator<Transaction.Input> INPUT_ORDER =
      Comparator.comparing(Transaction.Input::txId, UNSIGNED_BYTES)
          .thenComparingLong(Transaction.Input::index);
  private static final Comparator<String> STRING_ORDER = Comparator.naturalOrder();

  private final ChainIdentity identity;
  private final Configuration configuration;
  private final LedgerState ledger;
  private final Deque<LocalUndo> localJournal = new ArrayDeque<>();
  private final Map<String, Long> lifetimeBlocks = new HashMap<>();
  private final Map<String, Long> lifetimePoolRewards = new HashMap<>();
  private final Map<Transaction.Input, Long> liveOutputCoins = new HashMap<>();

  private String era;
  private Frontier frontier = Frontier.origin();
  private byte[] lastBlockFingerprint;
  private long txThisEpoch;
  private byte[] rawProtocol;
  private boolean protocolComplete;
  private GovState govState;
  private VoteDelegationState voteDelegation;
  private GovRelation relation;
  private long pendingTreasuryDonation;

  private LedgerAccountingProvider(
      ChainIdentity identity,
      String era,
      Configuration configuration,
      LedgerState ledger,
      byte[] rawProtocol,
      boolean protocolComplete,
      GovState govState,
      VoteDelegationState voteDelegation,
      GovRelation relation) {
    this.identity = Objects.requireNonNull(identity, "identity");
    this.era = requireEra(era);
    this.configuration = Objects.requireNonNull(configuration, "configuration");
    this.ledger = Objects.requireNonNull(ledger, "ledger");
    this.rawProtocol = copy(rawProtocol);
    this.protocolComplete = protocolComplete;
    this.govState = Objects.requireNonNull(govState, "govState");
    this.voteDelegation = Objects.requireNonNull(voteDelegation, "voteDelegation");
    this.relation = Objects.requireNonNull(relation, "relation");
    validateProtocol(this.rawProtocol, protocolComplete);
    if (this.rawProtocol != null) {
      ledger.seedPoolDeposit(
          SnapshotLoader.protocolParamsFromArray(this.rawProtocol).poolDeposit());
    }
    ledger.enableJournal(configuration.maxRollbackDepth());
  }

  /**
   * Convert an exact legacy ledger checkpoint. The settled frontier becomes the parent and rollback
   * floor; the boundary seed is reconstructed solely from raw standalone transactions, and the
   * streamed UTxO supplies both the aggregate and per-output spend index.
   */
  public static LedgerAccountingProvider fromLedgerCheckpoint(
      ChainIdentity identity,
      String era,
      Configuration configuration,
      byte[] ledgerCheckpoint,
      byte[] rawProtocol,
      boolean protocolComplete,
      Frontier settledFrontier,
      BoundaryStateSeed boundarySeed,
      Iterable<UtxoSeed> liveUtxo,
      long pendingTreasuryDonation) {
    Objects.requireNonNull(ledgerCheckpoint, "ledgerCheckpoint");
    Objects.requireNonNull(settledFrontier, "settledFrontier");
    Objects.requireNonNull(boundarySeed, "boundarySeed");
    Objects.requireNonNull(liveUtxo, "liveUtxo");
    if (pendingTreasuryDonation < 0) {
      throw new IllegalArgumentException("pending treasury donation must be non-negative");
    }
    LedgerState ledger = new LedgerState();
    ledger.restore(LedgerStateCheckpointCodec.decode(ledgerCheckpoint.clone()));
    Map<Transaction.Input, Long> liveOutputCoins =
        LedgerAccountingSnapshotSeed.seedExactUtxo(ledger, liveUtxo, null);
    LedgerAccountingSnapshotSeed.BoundaryState boundary =
        LedgerAccountingSnapshotSeed.fromBoundarySeed(boundarySeed);
    LedgerAccountingProvider provider =
        new LedgerAccountingProvider(
            identity,
            era,
            configuration,
            ledger,
            rawProtocol,
            protocolComplete,
            boundary.govState(),
            boundary.voteDelegation(),
            boundary.relation());
    provider.frontier = settledFrontier;
    provider.liveOutputCoins.putAll(liveOutputCoins);
    provider.pendingTreasuryDonation = pendingTreasuryDonation;
    return provider;
  }

  /**
   * Seed directly from exact node snapshot-state bytes. The provider owns every decoded ledger
   * object and retains only the raw protocol array needed for later epoch enactment.
   */
  public static LedgerAccountingProvider fromSnapshotState(
      ChainIdentity identity,
      String era,
      Configuration configuration,
      byte[] snapshotState,
      Frontier expectedFrontier,
      Iterable<UtxoSeed> liveUtxo) {
    Objects.requireNonNull(snapshotState, "snapshotState");
    Objects.requireNonNull(expectedFrontier, "expectedFrontier");
    Objects.requireNonNull(liveUtxo, "liveUtxo");
    LedgerAccountingSnapshotSeed.Seeded seed =
        LedgerAccountingSnapshotSeed.fromSnapshot(snapshotState, liveUtxo);
    LedgerAccountingProvider provider =
        new LedgerAccountingProvider(
            identity,
            era,
            configuration,
            seed.ledger(),
            seed.rawProtocol(),
            true,
            seed.govState(),
            seed.voteDelegation(),
            seed.relation());
    if (!expectedFrontier.equals(seed.frontier())) {
      throw new IllegalArgumentException(
          "snapshot frontier "
              + seed.frontier()
              + " does not match expected frontier "
              + expectedFrontier);
    }
    provider.frontier = seed.frontier();
    provider.liveOutputCoins.putAll(seed.liveOutputCoins());
    provider.pendingTreasuryDonation = seed.pendingTreasuryDonation();
    return provider;
  }

  /**
   * Restore a provider checkpoint, requiring the caller's exact chain identity. Wrong identities,
   * unknown versions, malformed/truncated data, a checksum mismatch, and trailing bytes all fail
   * closed. The SHA-256 checksum detects accidental corruption; it does not authenticate an
   * untrusted checkpoint.
   */
  public static LedgerAccountingProvider restore(
      ChainIdentity expectedIdentity, byte[] checkpoint) {
    Objects.requireNonNull(expectedIdentity, "expectedIdentity");
    byte[] payload =
        LedgerAccountingCheckpointCodec.unwrap(Objects.requireNonNull(checkpoint, "checkpoint"));

    CborReader r = reader(payload);
    requireArray(r, CHECKPOINT_PAYLOAD_ARITY, "accounting provider checkpoint payload");
    ChainIdentity identity = readIdentity(r);
    if (!expectedIdentity.equals(identity)) {
      throw new IllegalArgumentException(
          "accounting provider checkpoint chain identity "
              + identity
              + " does not match expected "
              + expectedIdentity);
    }
    String era = r.readTextString();
    Configuration configuration = readConfiguration(r);
    Frontier frontier = readFrontier(r);
    long txThisEpoch = r.readUInt();
    Map<String, Long> lifetimeBlocks = readStringLongMap(r, "lifetime blocks");
    Map<String, Long> lifetimeRewards = readStringLongMap(r, "lifetime rewards");
    byte[] rawProtocol = readOptionalBytes(r);
    boolean protocolComplete = r.readBool();
    GovRelation relation = readRelation(r);
    byte[] ledgerCheckpoint = bytes(r.readByteString());
    Map<Credential, Long> liveStake = readCredentialLongMap(r);
    Map<Transaction.Input, IncrementalStake.StakeRef> liveIndex = readLiveIndex(r);
    Map<Transaction.Input, Long> liveOutputCoins = readInputLongMap(r, "live-output coins");
    long pendingTreasuryDonation = r.readUInt();
    if (pendingTreasuryDonation < 0) {
      throw new IllegalStateException("checkpoint pending treasury donation exceeds signed coin");
    }
    byte[] lastBlockFingerprint = readOptionalBytes(r);
    byte[] boundaryCheckpoint = bytes(r.readByteString());
    requireConsumed(r, "accounting provider checkpoint payload");
    LedgerAccountingCheckpointCodec.validateFrontier(frontier, lastBlockFingerprint);
    LedgerAccountingCheckpointCodec.validateLiveStake(liveStake, liveIndex, liveOutputCoins);

    LedgerState ledger = new LedgerState();
    ledger.restore(LedgerStateCheckpointCodec.decode(ledgerCheckpoint));
    ledger.restoreIncrementalStake(liveStake, liveIndex);
    GovStateCheckpointCodec.GovStateCheckpoint boundaryState =
        GovStateCheckpointCodec.decode(boundaryCheckpoint);
    LedgerAccountingProvider provider =
        new LedgerAccountingProvider(
            identity,
            era,
            configuration,
            ledger,
            rawProtocol,
            protocolComplete,
            boundaryState.gov(),
            boundaryState.voteDelegation(),
            relation);
    provider.frontier = frontier;
    provider.txThisEpoch = txThisEpoch;
    provider.lifetimeBlocks.putAll(lifetimeBlocks);
    provider.lifetimePoolRewards.putAll(lifetimeRewards);
    provider.lastBlockFingerprint = lastBlockFingerprint;
    provider.liveOutputCoins.putAll(liveOutputCoins);
    provider.pendingTreasuryDonation = pendingTreasuryDonation;
    return provider;
  }

  /**
   * Fold one ordered block. Epoch rotation, rewards, stake certificates, fee accounting, optional
   * boundary evaluation, and the rollback journal are one atomic provider operation.
   */
  public ApplyResult apply(Block block) {
    Objects.requireNonNull(block, "block");
    if (!identity.equals(block.chain())) {
      throw new IllegalArgumentException(
          "block chain identity " + block.chain() + " does not match provider " + identity);
    }
    if (!era.equals(block.era())) {
      throw new IllegalArgumentException(
          "block era " + block.era() + " does not match provider era " + era);
    }
    byte[] fingerprint = blockFingerprint(block);
    long currentBlockNo = frontier.blockNo().orElse(-1L);
    Point tip = frontier.point().orElse(null);
    if (block.blockNo() <= currentBlockNo) {
      if (block.blockNo() == currentBlockNo
          && tip != null
          && tip.equals(block.point())
          && lastBlockFingerprint != null
          && MessageDigest.isEqual(lastBlockFingerprint, fingerprint)) {
        return new ApplyResult(state(), List.of());
      }
      throw new IllegalArgumentException(
          "block "
              + block.blockNo()
              + " is not an exact redelivery of provider tip block "
              + currentBlockNo);
    }
    Optional<Point> expectedParent = Optional.ofNullable(tip);
    if (!block.parent().equals(expectedParent)) {
      throw new IllegalArgumentException(
          "block parent " + block.parent() + " does not match provider tip " + expectedParent);
    }
    if (tip != null && block.point().slot() <= tip.slot()) {
      throw new IllegalArgumentException(
          "block slot " + block.point().slot() + " is not strictly after tip slot " + tip.slot());
    }
    long expectedBlockNo = Math.addExact(currentBlockNo, 1L);
    if (block.blockNo() != expectedBlockNo) {
      throw new IllegalArgumentException(
          "non-contiguous block " + block.blockNo() + " after " + currentBlockNo);
    }
    if (ledger.currentEpoch() >= 0 && block.epoch() < ledger.currentEpoch()) {
      throw new IllegalArgumentException(
          "block epoch " + block.epoch() + " precedes accounting epoch " + ledger.currentEpoch());
    }

    Map<Long, BoundaryInput> boundaries = boundaryMap(block.boundaries());
    if (ledger.currentEpoch() >= 0) {
      for (long epoch : boundaries.keySet()) {
        if (epoch <= ledger.currentEpoch() || epoch > block.epoch()) {
          throw new IllegalArgumentException(
              "boundary input epoch "
                  + epoch
                  + " is outside ("
                  + ledger.currentEpoch()
                  + ","
                  + block.epoch()
                  + "]");
        }
      }
    } else if (!boundaries.isEmpty()) {
      throw new IllegalArgumentException("an unseeded provider cannot consume boundary inputs");
    }

    List<DecodedEffects> transactions = decodeTransactions(block);
    Frontier appliedFrontier = Frontier.at(block.point(), block.blockNo());
    LocalUndo before = snapshotLocal(appliedFrontier, transactions);
    ledger.beginBlock(new LedgerPoint(block.point().slot(), block.point().hash()));
    try {
      List<BoundaryResult> boundaryResults = new ArrayList<>();
      while (ledger.currentEpoch() >= 0 && ledger.currentEpoch() < block.epoch()) {
        long completedEpoch = ledger.currentEpoch();
        Map<String, Long> completedBlocks = ledger.blocksThisEpoch();
        RewardsCalculator.Result rewards = rewardUpdate();
        completedBlocks.forEach((pool, count) -> lifetimeBlocks.merge(pool, count, Long::sum));
        if (rewards != null) {
          rewards
              .poolRewards()
              .forEach((pool, amount) -> lifetimePoolRewards.merge(pool, amount, Long::sum));
        }
        txThisEpoch = 0;
        ledger.tickEpoch(rewards);
        transferPendingTreasuryDonation();
        BoundaryInput input = boundaries.get(completedEpoch + 1);
        if (input != null) {
          boundaryResults.add(evaluateBoundary(input));
        }
      }
      if (block.issuerPoolId() != null) {
        ledger.recordBlock(HEX.formatHex(block.issuerPoolId()));
      }
      txThisEpoch += transactions.size();
      for (DecodedEffects effects : transactions) {
        ConwayTx.DecodedTransaction decoded = effects.transaction();
        if (decoded.valid()) {
          Transaction transaction = decoded.body();
          ledger.applyTransaction(transaction);
          ledger.accrueFees(transaction.fee());
          foldValidOutputs(transaction);
          pendingTreasuryDonation = Math.addExact(pendingTreasuryDonation, transaction.donation());
          TxStakeCerts certificates = effects.stakeCertificates();
          if (!certificates.isEmpty()) {
            ledger.applyStakeCerts(certificates);
          }
          govState = govState.applyTx(transaction.txId(), effects.governance());
          voteDelegation = voteDelegation.applyTx(effects.voteDelegations());
        } else {
          long collateralFee = collateralFee(effects);
          ledger.applyInvalidTransactionCollateral(decoded.body());
          ledger.accrueFees(collateralFee);
          foldInvalidCollateral(decoded.body());
        }
      }
      ledger.commitBlock();

      localJournal.addLast(before);
      while (localJournal.size() > configuration.maxRollbackDepth()) {
        localJournal.removeFirst();
      }
      frontier = appliedFrontier;
      lastBlockFingerprint = fingerprint;
      return new ApplyResult(state(), boundaryResults);
    } catch (RuntimeException | Error failure) {
      ledger.rollbackTo(new LedgerPoint(block.point().slot(), block.point().hash()));
      restoreLocal(before);
      throw failure;
    }
  }

  /**
   * Roll back every applied block strictly after {@code target}. Origin is an exact target. A
   * target older than the retained window fails closed rather than returning a partly rewound
   * state. Restored checkpoints carry no in-memory inverse closures, so their frontier is the
   * rollback floor until new blocks are applied.
   */
  public void rollbackTo(Frontier target) {
    Objects.requireNonNull(target, "target");
    if (compareFrontierPosition(target, frontier) > 0) {
      throw new IllegalArgumentException(
          "rollback target " + target + " is after frontier " + frontier);
    }
    if (target.equals(frontier)) {
      return;
    }
    boolean represented = false;
    for (var iterator = localJournal.descendingIterator(); iterator.hasNext(); ) {
      LocalUndo undo = iterator.next();
      if (target.equals(undo.frontier())) {
        represented = true;
        break;
      }
    }
    if (!represented) {
      if (localJournal.isEmpty()
          || compareFrontierPosition(target, localJournal.peekFirst().frontier()) < 0) {
        throw new IllegalStateException(
            "rollback target " + target + " is older than the retained provider journal");
      }
      throw new IllegalArgumentException(
          "rollback target " + target + " is not an exact retained provider point");
    }
    LedgerPoint ledgerTarget =
        target
            .point()
            .map(point -> new LedgerPoint(point.slot(), point.hash()))
            .orElseGet(() -> new LedgerPoint(-1L, new byte[0]));
    ledger.rollbackTo(ledgerTarget);
    while (!target.equals(frontier)) {
      if (localJournal.isEmpty()) {
        throw new IllegalStateException(
            "provider journal ended before the validated rollback target");
      }
      restoreLocal(localJournal.removeLast());
    }
  }

  /**
   * A deterministic, versioned, identity-bound checkpoint with an accidental-corruption checksum.
   * The checksum is not an authenticity boundary.
   */
  public byte[] checkpoint() {
    CborWriter payload = new CborWriter();
    payload.writeArrayHeader(CHECKPOINT_PAYLOAD_ARITY);
    writeIdentity(payload, identity);
    payload.writeText(era);
    writeConfiguration(payload, configuration);
    writeFrontier(payload, frontier);
    payload.writeUInt(txThisEpoch);
    writeStringLongMap(payload, lifetimeBlocks);
    writeStringLongMap(payload, lifetimePoolRewards);
    writeOptionalBytes(payload, rawProtocol);
    payload.writeBool(protocolComplete);
    writeRelation(payload, relation);
    payload.writeBytes(LedgerStateCheckpointCodec.encode(ledger.snapshot()));
    writeCredentialLongMap(payload, ledger.incrementalStakeByCredential());
    writeLiveIndex(payload, ledger.incrementalStakeIndex());
    writeInputLongMap(payload, liveOutputCoins);
    payload.writeUInt(pendingTreasuryDonation);
    writeOptionalBytes(payload, lastBlockFingerprint);
    payload.writeBytes(GovStateCheckpointCodec.encode(govState, voteDelegation));
    byte[] payloadBytes = payload.toByteArray();
    LedgerAccountingCheckpointCodec.validateFrontier(frontier, lastBlockFingerprint);
    LedgerAccountingCheckpointCodec.validateLiveStake(
        ledger.incrementalStakeByCredential(), ledger.incrementalStakeIndex(), liveOutputCoins);
    return LedgerAccountingCheckpointCodec.wrap(payloadBytes);
  }

  /** Current immutable provider state and provenance. */
  public StateView state() {
    Optional<PotsView> pots =
        ledger.pots().map(value -> new PotsView(value.treasury(), value.reserves(), value.fees()));
    Optional<ProtocolIdentity> protocol =
        rawProtocol == null
            ? Optional.empty()
            : Optional.of(new ProtocolIdentity(era, sha256(rawProtocol), protocolComplete));
    return new StateView(
        identity,
        era,
        frontier,
        ledger.currentEpoch(),
        txThisEpoch,
        ledger.blocksThisEpoch(),
        lifetimeBlocks,
        lifetimePoolRewards,
        pots,
        ledger.circulation(configuration.maxLovelaceSupply()),
        protocol,
        Optional.of(pendingTreasuryDonation));
  }

  /** Immutable accounting data for one staking credential. */
  public AccountView account(CredentialRef credential) {
    Credential internal = credential.toInternal();
    return new AccountView(
        credential,
        ledger.isRegistered(internal),
        ledger.utxoStakeOf(internal),
        ledger.rewardBalanceOf(internal));
  }

  /** Immutable pool distribution for {@code epoch}, when that snapshot is available. */
  public Optional<PoolDistributionView> poolDistribution(long epoch) {
    return ledger
        .poolDistributionForEpoch(epoch)
        .map(
            distribution ->
                new PoolDistributionView(
                    epoch,
                    distribution.totalActiveStake(),
                    distribution.pools().stream()
                        .map(
                            pool ->
                                new PoolStakeView(
                                    pool.poolId(),
                                    pool.vrfKeyHash(),
                                    pool.stakeNumerator(),
                                    pool.stakeDenominator(),
                                    pool.totalStake()))
                        .toList()));
  }

  /** The 12-field protocol-parameter view needed by network/accounting consumers. */
  public Optional<ProtocolView> protocol() {
    if (rawProtocol == null) {
      return Optional.empty();
    }
    ProtocolParams params = SnapshotLoader.protocolParamsFromArray(rawProtocol);
    RationalView priceMemory =
        params.priceMem() == null
            ? null
            : new RationalView(params.priceMem().numerator(), params.priceMem().denominator());
    RationalView priceSteps =
        params.priceSteps() == null
            ? null
            : new RationalView(params.priceSteps().numerator(), params.priceSteps().denominator());
    return Optional.of(
        new ProtocolView(
            new ProtocolIdentity(era, sha256(rawProtocol), protocolComplete),
            params.minFeeA(),
            params.minFeeB(),
            params.keyDeposit(),
            params.poolDeposit(),
            params.maxTxSize(),
            protocolComplete ? params.coinsPerUtxoByte() : null,
            protocolComplete ? params.collateralPercentage() : null,
            protocolComplete ? params.maxValSize() : null,
            protocolComplete ? params.maxCollateralInputs() : null,
            protocolComplete ? priceMemory : null,
            protocolComplete ? priceSteps : null,
            protocolComplete ? params.govActionDeposit() : null));
  }

  private BoundaryResult evaluateBoundary(BoundaryInput input) {
    if (input.enteredEpoch() != ledger.currentEpoch()) {
      throw new IllegalArgumentException(
          "boundary input epoch "
              + input.enteredEpoch()
              + " does not match entered epoch "
              + ledger.currentEpoch());
    }
    if (rawProtocol == null) {
      throw new IllegalStateException(
          "cannot evaluate a boundary without exact raw protocol parameters");
    }
    Map<Credential, Long> stake = credentialAmounts(input.stakeByCredential());
    Map<Credential, Long> pools = credentialAmounts(input.poolStakeByCredential());
    Set<Credential> expired = new LinkedHashSet<>();
    input.expiredDReps().forEach(value -> expired.add(value.toInternal()));
    Map<GovActionId, Long> expiry = new HashMap<>();
    input
        .actionExpiries()
        .forEach(value -> expiry.put(value.actionId().toInternal(), value.expiresAfter()));

    CommitteeState committee =
        new CommitteeState(
            input.committee().members().stream()
                .map(
                    member ->
                        new CommitteeMember(
                            member.hotCredential().map(CredentialRef::toInternal), member.active()))
                .toList(),
            new Ratio(input.committee().quorumNumerator(), input.committee().quorumDenominator()),
            input.committee().elected(),
            input.committee().healthy());
    GovernanceEnactment.Inputs inputs =
        LiveRatifyInputs.assemble(
            voteDelegation,
            credential -> stake.getOrDefault(credential, 0L),
            pools,
            expired::contains,
            committee,
            action -> expiry.getOrDefault(action, Long.MAX_VALUE));
    RatifyLoop.Outcome outcome =
        GovernanceEnactment.enactForEpoch(
            govState, rawProtocol, relation, input.enteredEpoch(), inputs);
    ledger.returnEnactedProposalDeposits(outcome.enactedIds());
    relation = outcome.enacted();
    List<GovActionId> removed = new ArrayList<>(outcome.enactedIds());
    removed.addAll(outcome.expiredIds());
    govState = govState.removeProposals(removed);
    byte[] candidate = outcome.pparams().clone();
    if (input.enforce()) {
      rawProtocol = candidate.clone();
      protocolComplete = true;
      ledger.seedPoolDeposit(SnapshotLoader.protocolParamsFromArray(candidate).poolDeposit());
    }
    return new BoundaryResult(
        input.enteredEpoch(),
        new ProtocolIdentity(era, sha256(candidate), true),
        outcome.enactedIds().stream().map(ActionId::fromInternal).toList(),
        outcome.expiredIds().stream().map(ActionId::fromInternal).toList(),
        input.enforce());
  }

  private RewardsCalculator.Result rewardUpdate() {
    if (configuration.slotCoefficientInverse() == 0 || configuration.epochLength() == 0) {
      return null;
    }
    return ledger
        .computeRewardUpdate(
            configuration.slotCoefficientInverse(),
            configuration.epochLength(),
            configuration.maxLovelaceSupply())
        .orElse(null);
  }

  private void transferPendingTreasuryDonation() {
    if (pendingTreasuryDonation == 0) {
      return;
    }
    Pots pots =
        ledger
            .pots()
            .orElseThrow(
                () ->
                    new IllegalStateException(
                        "cannot transfer treasury donations without exact pots"));
    ledger.seedPots(
        new Pots(
            Math.addExact(pots.treasury(), pendingTreasuryDonation), pots.reserves(), pots.fees()));
    pendingTreasuryDonation = 0;
  }

  private long collateralFee(DecodedEffects effects) {
    Transaction transaction = effects.transaction().body();
    long collateralInputs = 0;
    for (Transaction.Input input : transaction.collateral().inputs()) {
      Long coin = liveOutputCoins.get(input);
      if (coin == null) {
        throw new IllegalStateException(
            "cannot derive invalid transaction collateral from missing live output " + input);
      }
      collateralInputs = Math.addExact(collateralInputs, coin);
    }
    Transaction.Output returned = transaction.collateral().returnOutput();
    long returnCoin = returned == null ? 0 : returned.value().coin();
    long derived = Math.subtractExact(collateralInputs, returnCoin);
    if (derived < 0) {
      throw new IllegalStateException("invalid transaction collateral return exceeds its inputs");
    }
    if (effects.explicitTotalCollateral().isPresent()
        && effects.explicitTotalCollateral().orElseThrow() != derived) {
      throw new IllegalStateException(
          "explicit total collateral "
              + effects.explicitTotalCollateral().orElseThrow()
              + " does not match inputs minus return "
              + derived);
    }
    return derived;
  }

  private void foldValidOutputs(Transaction transaction) {
    transaction.inputs().forEach(liveOutputCoins::remove);
    for (int index = 0; index < transaction.outputs().size(); index++) {
      Transaction.Output output = transaction.outputs().get(index);
      liveOutputCoins.put(new Transaction.Input(transaction.txId(), index), output.value().coin());
    }
  }

  private void foldInvalidCollateral(Transaction transaction) {
    transaction.collateral().inputs().forEach(liveOutputCoins::remove);
    Transaction.Output returned = transaction.collateral().returnOutput();
    if (returned != null) {
      liveOutputCoins.put(
          new Transaction.Input(transaction.txId(), transaction.outputs().size()),
          returned.value().coin());
    }
  }

  private LocalUndo snapshotLocal(Frontier appliedFrontier, List<DecodedEffects> transactions) {
    Set<Transaction.Input> touched = new LinkedHashSet<>();
    for (DecodedEffects effects : transactions) {
      Transaction transaction = effects.transaction().body();
      if (effects.transaction().valid()) {
        touched.addAll(transaction.inputs());
        for (int index = 0; index < transaction.outputs().size(); index++) {
          touched.add(new Transaction.Input(transaction.txId(), index));
        }
      } else {
        touched.addAll(transaction.collateral().inputs());
        if (transaction.collateral().returnOutput() != null) {
          touched.add(new Transaction.Input(transaction.txId(), transaction.outputs().size()));
        }
      }
    }
    Map<Transaction.Input, Long> priorOutputCoins = new HashMap<>();
    Set<Transaction.Input> absentOutputCoins = new LinkedHashSet<>();
    for (Transaction.Input input : touched) {
      Long prior = liveOutputCoins.get(input);
      if (prior == null) {
        absentOutputCoins.add(input);
      } else {
        priorOutputCoins.put(input, prior);
      }
    }
    return new LocalUndo(
        appliedFrontier,
        era,
        frontier,
        txThisEpoch,
        Map.copyOf(lifetimeBlocks),
        Map.copyOf(lifetimePoolRewards),
        copy(rawProtocol),
        protocolComplete,
        govState,
        voteDelegation,
        relation,
        copy(lastBlockFingerprint),
        pendingTreasuryDonation,
        ledger.pots(),
        ledger.poolDeposit(),
        Map.copyOf(priorOutputCoins),
        Set.copyOf(absentOutputCoins));
  }

  private void restoreLocal(LocalUndo undo) {
    era = undo.era();
    frontier = undo.frontier();
    txThisEpoch = undo.txThisEpoch();
    lifetimeBlocks.clear();
    lifetimeBlocks.putAll(undo.lifetimeBlocks());
    lifetimePoolRewards.clear();
    lifetimePoolRewards.putAll(undo.lifetimePoolRewards());
    rawProtocol = copy(undo.rawProtocol());
    protocolComplete = undo.protocolComplete();
    govState = undo.govState();
    voteDelegation = undo.voteDelegation();
    relation = undo.relation();
    lastBlockFingerprint = copy(undo.lastBlockFingerprint());
    pendingTreasuryDonation = undo.pendingTreasuryDonation();
    undo.pots().ifPresent(ledger::seedPots);
    ledger.seedPoolDeposit(undo.poolDeposit());
    undo.absentOutputCoins().forEach(liveOutputCoins::remove);
    liveOutputCoins.putAll(undo.priorOutputCoins());
  }

  private static List<DecodedEffects> decodeTransactions(Block block) {
    List<DecodedEffects> decoded = new ArrayList<>(block.standaloneTransactions().size());
    for (byte[] bytes : block.standaloneTransactions()) {
      CborReader envelope = reader(bytes);
      long arity = envelope.readArrayHeader();
      if (arity != 4) {
        throw new IllegalStateException(
            "Conway standalone transaction must have 4 items, was " + arity);
      }
      requireSingleItem(bytes, "standalone transaction");
      ConwayTx.DecodedTransaction transaction = ConwayTx.decodeTransaction(bytes);
      byte[] rawBody = transaction.rawBody();
      decoded.add(
          new DecodedEffects(
              transaction,
              StakeDelegationCerts.fromTxBody(rawBody),
              DelegationCerts.fromTxBody(rawBody),
              Governance.fromTxBody(rawBody),
              explicitTotalCollateral(rawBody)));
    }
    return List.copyOf(decoded);
  }

  private static OptionalLong explicitTotalCollateral(byte[] rawBody) {
    CborReader reader = reader(rawBody);
    long count = reader.readMapHeader();
    boolean indefinite = count < 0;
    OptionalLong total = OptionalLong.empty();
    for (long index = 0; indefinite ? !reader.tryReadBreak() : index < count; index++) {
      long key = reader.readUInt();
      if (key == 17L) {
        if (total.isPresent()) {
          throw new IllegalStateException("duplicate transaction_body key 17");
        }
        total = OptionalLong.of(reader.readUInt());
      } else {
        reader.skipValue();
      }
    }
    requireConsumed(reader, "transaction body");
    return total;
  }

  private static byte[] blockFingerprint(Block block) {
    CborWriter writer = new CborWriter().writeArrayHeader(9);
    writeIdentity(writer, block.chain());
    writer.writeText(block.era());
    writer.writeUInt(block.blockNo());
    if (block.parent().isPresent()) {
      writer.writeArrayHeader(1);
      writePoint(writer, block.parent().orElseThrow());
    } else {
      writer.writeArrayHeader(0);
    }
    writePoint(writer, block.point());
    writer.writeUInt(block.epoch());
    writeOptionalBytes(writer, block.issuerPoolId());
    List<byte[]> transactions = block.standaloneTransactions();
    writer.writeArrayHeader(transactions.size());
    transactions.forEach(writer::writeBytes);
    writer.writeArrayHeader(block.boundaries().size());
    block.boundaries().forEach(boundary -> writeBoundaryFingerprint(writer, boundary));
    return sha256(writer.toByteArray());
  }

  private static void writeBoundaryFingerprint(CborWriter writer, BoundaryInput boundary) {
    writer.writeArrayHeader(7);
    writer.writeUInt(boundary.enteredEpoch());
    writeCredentialAmounts(writer, boundary.stakeByCredential());
    writeCredentialAmounts(writer, boundary.poolStakeByCredential());
    List<CredentialRef> expired = new ArrayList<>(boundary.expiredDReps());
    expired.sort(
        Comparator.comparing(CredentialRef::script)
            .thenComparing(CredentialRef::hash, UNSIGNED_BYTES));
    writer.writeArrayHeader(expired.size());
    expired.forEach(value -> writeCredentialRef(writer, value));
    CommitteeInput committee = boundary.committee();
    writer.writeArrayHeader(5).writeArrayHeader(committee.members().size());
    for (CommitteeMemberInput member : committee.members()) {
      writer.writeArrayHeader(2);
      if (member.hotCredential().isPresent()) {
        writer.writeArrayHeader(1);
        writeCredentialRef(writer, member.hotCredential().orElseThrow());
      } else {
        writer.writeArrayHeader(0);
      }
      writer.writeBool(member.active());
    }
    writer.writeBytes(committee.quorumNumerator().toByteArray());
    writer.writeBytes(committee.quorumDenominator().toByteArray());
    writer.writeBool(committee.elected());
    writer.writeBool(committee.healthy());
    writer.writeArrayHeader(boundary.actionExpiries().size());
    for (ActionExpiry expiry : boundary.actionExpiries()) {
      writer.writeArrayHeader(2);
      writeActionId(writer, expiry.actionId());
      writer.writeUInt(expiry.expiresAfter());
    }
    writer.writeBool(boundary.enforce());
  }

  private static void writeCredentialAmounts(
      CborWriter writer, List<CredentialAmount> credentialAmounts) {
    writer.writeArrayHeader(credentialAmounts.size());
    for (CredentialAmount amount : credentialAmounts) {
      writer.writeArrayHeader(2);
      writeCredentialRef(writer, amount.credential());
      writer.writeUInt(amount.lovelace());
    }
  }

  private static void writeCredentialRef(CborWriter writer, CredentialRef credential) {
    writer.writeArrayHeader(2).writeBool(credential.script()).writeBytes(credential.hash());
  }

  private static void writeActionId(CborWriter writer, ActionId action) {
    writer.writeArrayHeader(2).writeBytes(action.transactionId()).writeUInt(action.index());
  }

  private static Map<Long, BoundaryInput> boundaryMap(List<BoundaryInput> inputs) {
    Map<Long, BoundaryInput> out = new LinkedHashMap<>();
    long previous = -1;
    for (BoundaryInput input : inputs) {
      if (input.enteredEpoch() <= previous) {
        throw new IllegalArgumentException(
            "boundary inputs must be strictly ordered by entered epoch");
      }
      previous = input.enteredEpoch();
      out.put(input.enteredEpoch(), input);
    }
    return out;
  }

  private static int compareFrontierPosition(Frontier left, Frontier right) {
    if (left.atOrigin()) {
      return right.atOrigin() ? 0 : -1;
    }
    if (right.atOrigin()) {
      return 1;
    }
    return Long.compare(left.blockNo().orElseThrow(), right.blockNo().orElseThrow());
  }

  private static Map<Credential, Long> credentialAmounts(List<CredentialAmount> amounts) {
    Map<Credential, Long> out = new LinkedHashMap<>();
    for (CredentialAmount amount : amounts) {
      Credential credential = amount.credential().toInternal();
      if (out.putIfAbsent(credential, amount.lovelace()) != null) {
        throw new IllegalArgumentException("duplicate credential amount: " + amount.credential());
      }
    }
    return out;
  }

  private static void validateProtocol(byte[] rawProtocol, boolean protocolComplete) {
    if (protocolComplete && rawProtocol == null) {
      throw new IllegalArgumentException(
          "complete protocol identity requires raw protocol parameters");
    }
    if (rawProtocol != null) {
      SnapshotLoader.protocolParamsFromArray(rawProtocol);
    }
  }

  private static String requireEra(String era) {
    Objects.requireNonNull(era, "era");
    if (!"CONWAY".equals(era)) {
      throw new IllegalArgumentException("ledger accounting provider supports only era CONWAY");
    }
    return era;
  }

  private static void requireSingleItem(byte[] value, String label) {
    CborReader r = reader(value);
    r.readRawItem();
    requireConsumed(r, label);
  }

  private static CborReader reader(byte[] value) {
    return new CborReader(MemorySegment.ofArray(value));
  }

  private static byte[] bytes(MemorySegment segment) {
    return segment.toArray(ValueLayout.JAVA_BYTE);
  }

  private static byte[] copy(byte[] value) {
    return value == null ? null : value.clone();
  }

  private static byte[] sha256(byte[] value) {
    try {
      return MessageDigest.getInstance("SHA-256").digest(value);
    } catch (NoSuchAlgorithmException impossible) {
      throw new IllegalStateException("SHA-256 unavailable", impossible);
    }
  }

  private static void requireArray(CborReader reader, long expected, String label) {
    long actual = reader.readArrayHeader();
    if (actual != expected) {
      throw new IllegalStateException(label + " expected " + expected + " fields, got " + actual);
    }
  }

  private static void requireConsumed(CborReader reader, String label) {
    if (reader.hasRemaining()) {
      throw new IllegalStateException(label + " has trailing data");
    }
  }

  private static void writeIdentity(CborWriter w, ChainIdentity identity) {
    w.writeArrayHeader(4)
        .writeText(identity.network())
        .writeUInt(identity.networkId())
        .writeUInt(identity.networkMagic())
        .writeBytes(identity.genesisHash());
  }

  private static ChainIdentity readIdentity(CborReader r) {
    requireArray(r, 4, "chain identity");
    return new ChainIdentity(
        r.readTextString(), Math.toIntExact(r.readUInt()), r.readUInt(), bytes(r.readByteString()));
  }

  private static void writeConfiguration(CborWriter w, Configuration configuration) {
    w.writeArrayHeader(4)
        .writeUInt(configuration.maxLovelaceSupply())
        .writeUInt(configuration.slotCoefficientInverse())
        .writeUInt(configuration.epochLength())
        .writeUInt(configuration.maxRollbackDepth());
  }

  private static Configuration readConfiguration(CborReader r) {
    requireArray(r, 4, "accounting configuration");
    return new Configuration(
        r.readUInt(), r.readUInt(), r.readUInt(), Math.toIntExact(r.readUInt()));
  }

  private static void writeFrontier(CborWriter w, Frontier frontier) {
    if (frontier.atOrigin()) {
      w.writeArrayHeader(0);
    } else {
      w.writeArrayHeader(2);
      writePoint(w, frontier.point().orElseThrow());
      w.writeUInt(frontier.blockNo().orElseThrow());
    }
  }

  private static Frontier readFrontier(CborReader r) {
    long size = r.readArrayHeader();
    if (size == 0) {
      return Frontier.origin();
    }
    if (size != 2) {
      throw new IllegalStateException("frontier expected 0 or 2 values, got " + size);
    }
    return Frontier.at(readPoint(r), r.readUInt());
  }

  private static void writePoint(CborWriter w, Point point) {
    w.writeArrayHeader(2).writeUInt(point.slot()).writeBytes(point.hash());
  }

  private static Point readPoint(CborReader r) {
    requireArray(r, 2, "point");
    return new Point(r.readUInt(), bytes(r.readByteString()));
  }

  private static void writeOptionalBytes(CborWriter w, byte[] value) {
    if (value == null) {
      w.writeArrayHeader(0);
    } else {
      w.writeArrayHeader(1).writeBytes(value);
    }
  }

  private static byte[] readOptionalBytes(CborReader r) {
    long size = r.readArrayHeader();
    if (size == 0) {
      return null;
    }
    if (size != 1) {
      throw new IllegalStateException("optional bytes expected 0 or 1 values, got " + size);
    }
    return bytes(r.readByteString());
  }

  private static void writeStringLongMap(CborWriter w, Map<String, Long> values) {
    List<String> keys = values.keySet().stream().sorted(STRING_ORDER).toList();
    w.writeMapHeader(keys.size());
    for (String key : keys) {
      w.writeText(key).writeUInt(values.get(key));
    }
  }

  private static Map<String, Long> readStringLongMap(CborReader r, String label) {
    long count = r.readMapHeader();
    Map<String, Long> out = new LinkedHashMap<>(capacity(count));
    String previous = null;
    for (long i = 0; i < count; i++) {
      String key = r.readTextString();
      if (previous != null && previous.compareTo(key) >= 0) {
        throw new IllegalStateException(label + " keys are not in strict byte order");
      }
      if (out.put(key, r.readUInt()) != null) {
        throw new IllegalStateException(label + " contains duplicate key " + key);
      }
      previous = key;
    }
    return out;
  }

  private static void writeCredentialLongMap(CborWriter w, Map<Credential, Long> values) {
    List<Credential> keys = values.keySet().stream().sorted(CREDENTIAL_ORDER).toList();
    w.writeMapHeader(keys.size());
    for (Credential credential : keys) {
      writeCredential(w, credential);
      w.writeUInt(values.get(credential));
    }
  }

  private static Map<Credential, Long> readCredentialLongMap(CborReader r) {
    long count = r.readMapHeader();
    Map<Credential, Long> out = new LinkedHashMap<>(capacity(count));
    Credential previous = null;
    for (long i = 0; i < count; i++) {
      Credential credential = readCredential(r);
      if (previous != null && CREDENTIAL_ORDER.compare(previous, credential) >= 0) {
        throw new IllegalStateException("live-stake credentials are not in strict order");
      }
      if (out.put(credential, r.readUInt()) != null) {
        throw new IllegalStateException("duplicate live-stake credential");
      }
      previous = credential;
    }
    return out;
  }

  private static void writeLiveIndex(
      CborWriter w, Map<Transaction.Input, IncrementalStake.StakeRef> values) {
    List<Transaction.Input> keys = values.keySet().stream().sorted(INPUT_ORDER).toList();
    w.writeMapHeader(keys.size());
    for (Transaction.Input input : keys) {
      w.writeArrayHeader(2).writeBytes(input.txId()).writeUInt(input.index());
      IncrementalStake.StakeRef value = values.get(input);
      w.writeArrayHeader(2);
      writeCredential(w, value.credential());
      w.writeUInt(value.coin());
    }
  }

  private static Map<Transaction.Input, IncrementalStake.StakeRef> readLiveIndex(CborReader r) {
    long count = r.readMapHeader();
    Map<Transaction.Input, IncrementalStake.StakeRef> out = new LinkedHashMap<>(capacity(count));
    Transaction.Input previous = null;
    for (long i = 0; i < count; i++) {
      requireArray(r, 2, "live-stake input");
      Transaction.Input input = new Transaction.Input(bytes(r.readByteString()), r.readUInt());
      if (previous != null && INPUT_ORDER.compare(previous, input) >= 0) {
        throw new IllegalStateException("live-stake inputs are not in strict order");
      }
      requireArray(r, 2, "live-stake value");
      IncrementalStake.StakeRef value =
          new IncrementalStake.StakeRef(readCredential(r), r.readUInt());
      if (out.put(input, value) != null) {
        throw new IllegalStateException("duplicate live-stake input");
      }
      previous = input;
    }
    return out;
  }

  private static void writeInputLongMap(CborWriter w, Map<Transaction.Input, Long> values) {
    List<Transaction.Input> keys = values.keySet().stream().sorted(INPUT_ORDER).toList();
    w.writeMapHeader(keys.size());
    for (Transaction.Input input : keys) {
      w.writeArrayHeader(2).writeBytes(input.txId()).writeUInt(input.index());
      w.writeUInt(values.get(input));
    }
  }

  private static Map<Transaction.Input, Long> readInputLongMap(CborReader r, String label) {
    long count = r.readMapHeader();
    Map<Transaction.Input, Long> out = new LinkedHashMap<>(capacity(count));
    Transaction.Input previous = null;
    for (long i = 0; i < count; i++) {
      requireArray(r, 2, label + " input");
      Transaction.Input input = new Transaction.Input(bytes(r.readByteString()), r.readUInt());
      if (previous != null && INPUT_ORDER.compare(previous, input) >= 0) {
        throw new IllegalStateException(label + " inputs are not in strict order");
      }
      if (out.put(input, r.readUInt()) != null) {
        throw new IllegalStateException(label + " contains a duplicate input");
      }
      previous = input;
    }
    return out;
  }

  private static void writeCredential(CborWriter w, Credential credential) {
    w.writeArrayHeader(2).writeBool(credential.isScript()).writeBytes(credential.hash());
  }

  private static Credential readCredential(CborReader r) {
    requireArray(r, 2, "credential");
    return new Credential(r.readBool(), bytes(r.readByteString()));
  }

  private static void writeRelation(CborWriter w, GovRelation relation) {
    w.writeArrayHeader(4);
    writeOptionalActionId(w, relation.committee());
    writeOptionalActionId(w, relation.constitution());
    writeOptionalActionId(w, relation.hardFork());
    writeOptionalActionId(w, relation.pparams());
  }

  private static GovRelation readRelation(CborReader r) {
    requireArray(r, 4, "enacted-action relation");
    return new GovRelation(
        readOptionalActionId(r),
        readOptionalActionId(r),
        readOptionalActionId(r),
        readOptionalActionId(r));
  }

  private static void writeOptionalActionId(CborWriter w, Optional<GovActionId> value) {
    if (value.isEmpty()) {
      w.writeArrayHeader(0);
    } else {
      w.writeArrayHeader(1);
      writeActionId(w, value.orElseThrow());
    }
  }

  private static Optional<GovActionId> readOptionalActionId(CborReader r) {
    long size = r.readArrayHeader();
    if (size == 0) {
      return Optional.empty();
    }
    if (size != 1) {
      throw new IllegalStateException("optional action id expected 0 or 1 values, got " + size);
    }
    return Optional.of(readActionId(r));
  }

  private static void writeActionId(CborWriter w, GovActionId value) {
    w.writeArrayHeader(2).writeBytes(value.txId()).writeUInt(value.index());
  }

  private static GovActionId readActionId(CborReader r) {
    requireArray(r, 2, "action id");
    return new GovActionId(bytes(r.readByteString()), Math.toIntExact(r.readUInt()));
  }

  private static int capacity(long count) {
    if (count > Integer.MAX_VALUE) {
      throw new IllegalStateException("checkpoint collection is too large: " + count);
    }
    return Math.max(16, Math.toIntExact(count * 2));
  }

  private record DecodedEffects(
      ConwayTx.DecodedTransaction transaction,
      TxStakeCerts stakeCertificates,
      DelegationCerts.TxDelegations voteDelegations,
      Governance.TxGovernance governance,
      OptionalLong explicitTotalCollateral) {}

  private record LocalUndo(
      Frontier appliedFrontier,
      String era,
      Frontier frontier,
      long txThisEpoch,
      Map<String, Long> lifetimeBlocks,
      Map<String, Long> lifetimePoolRewards,
      byte[] rawProtocol,
      boolean protocolComplete,
      GovState govState,
      VoteDelegationState voteDelegation,
      GovRelation relation,
      byte[] lastBlockFingerprint,
      long pendingTreasuryDonation,
      Optional<Pots> pots,
      long poolDeposit,
      Map<Transaction.Input, Long> priorOutputCoins,
      Set<Transaction.Input> absentOutputCoins) {

    private LocalUndo {
      rawProtocol = copy(rawProtocol);
      lastBlockFingerprint = copy(lastBlockFingerprint);
      pots = pots == null ? Optional.empty() : pots;
      priorOutputCoins = Map.copyOf(priorOutputCoins);
      absentOutputCoins = Set.copyOf(absentOutputCoins);
    }

    @Override
    public byte[] rawProtocol() {
      return copy(rawProtocol);
    }

    @Override
    public byte[] lastBlockFingerprint() {
      return copy(lastBlockFingerprint);
    }
  }

  /** Exact network identity bound into every checkpoint. */
  public record ChainIdentity(
      String network, int networkId, long networkMagic, byte[] genesisHash) {

    public ChainIdentity {
      Objects.requireNonNull(network, "network");
      Objects.requireNonNull(genesisHash, "genesisHash");
      if (network.isBlank()) {
        throw new IllegalArgumentException("network must not be blank");
      }
      if (networkId < 0 || networkId > 15) {
        throw new IllegalArgumentException("networkId must be a four-bit value");
      }
      if (networkMagic < 0) {
        throw new IllegalArgumentException("networkMagic must be non-negative");
      }
      if (genesisHash.length != 32) {
        throw new IllegalArgumentException(
            "genesisHash must be 32 bytes, was " + genesisHash.length);
      }
      genesisHash = genesisHash.clone();
    }

    @Override
    public byte[] genesisHash() {
      return genesisHash.clone();
    }

    @Override
    public boolean equals(Object other) {
      return other instanceof ChainIdentity value
          && network.equals(value.network)
          && networkId == value.networkId
          && networkMagic == value.networkMagic
          && Arrays.equals(genesisHash, value.genesisHash);
    }

    @Override
    public int hashCode() {
      int hash = network.hashCode();
      hash = 31 * hash + networkId;
      hash = 31 * hash + Long.hashCode(networkMagic);
      return 31 * hash + Arrays.hashCode(genesisHash);
    }
  }

  /** Immutable chain point. */
  public record Point(long slot, byte[] hash) implements Comparable<Point> {

    public Point {
      Objects.requireNonNull(hash, "hash");
      if (slot < 0) {
        throw new IllegalArgumentException("slot must be non-negative");
      }
      if (hash.length != 32) {
        throw new IllegalArgumentException("point hash must be 32 bytes, was " + hash.length);
      }
      hash = hash.clone();
    }

    @Override
    public byte[] hash() {
      return hash.clone();
    }

    @Override
    public int compareTo(Point other) {
      int slotOrder = Long.compare(slot, other.slot);
      return slotOrder != 0 ? slotOrder : Arrays.compareUnsigned(hash, other.hash);
    }

    @Override
    public boolean equals(Object other) {
      return other instanceof Point value && slot == value.slot && Arrays.equals(hash, value.hash);
    }

    @Override
    public int hashCode() {
      return 31 * Long.hashCode(slot) + Arrays.hashCode(hash);
    }
  }

  /** Exact chain frontier: either origin, or a point paired with its annotated block number. */
  public record Frontier(Optional<Point> point, OptionalLong blockNo) {

    public Frontier {
      point = point == null ? Optional.empty() : point;
      blockNo = blockNo == null ? OptionalLong.empty() : blockNo;
      if (point.isPresent() != blockNo.isPresent()) {
        throw new IllegalArgumentException(
            "frontier point and block number must either both be present or both be absent");
      }
      if (blockNo.isPresent() && blockNo.orElseThrow() < 0) {
        throw new IllegalArgumentException("frontier block number must be non-negative");
      }
    }

    public static Frontier origin() {
      return new Frontier(Optional.empty(), OptionalLong.empty());
    }

    public static Frontier at(Point point, long blockNo) {
      return new Frontier(
          Optional.of(Objects.requireNonNull(point, "point")), OptionalLong.of(blockNo));
    }

    public boolean atOrigin() {
      return point.isEmpty();
    }
  }

  /** Reward and rollback configuration fixed for a provider/checkpoint lifetime. */
  public record Configuration(
      long maxLovelaceSupply, long slotCoefficientInverse, long epochLength, int maxRollbackDepth) {

    public Configuration {
      if (maxLovelaceSupply <= 0) {
        throw new IllegalArgumentException("maxLovelaceSupply must be positive");
      }
      if (slotCoefficientInverse < 0 || epochLength < 0) {
        throw new IllegalArgumentException("reward parameters must be non-negative");
      }
      if ((slotCoefficientInverse == 0) != (epochLength == 0)) {
        throw new IllegalArgumentException(
            "slotCoefficientInverse and epochLength must both be zero or both positive");
      }
      if (maxRollbackDepth < 1) {
        throw new IllegalArgumentException("maxRollbackDepth must be positive");
      }
    }
  }

  /** One ordered block input; every byte array is copied at construction and access. */
  public record Block(
      ChainIdentity chain,
      String era,
      long blockNo,
      Optional<Point> parent,
      Point point,
      long epoch,
      byte[] issuerPoolId,
      List<byte[]> standaloneTransactions,
      List<BoundaryInput> boundaries) {

    public Block {
      Objects.requireNonNull(chain, "chain");
      era = requireEra(era);
      parent = parent == null ? Optional.empty() : parent;
      Objects.requireNonNull(point, "point");
      Objects.requireNonNull(standaloneTransactions, "standaloneTransactions");
      Objects.requireNonNull(boundaries, "boundaries");
      if (blockNo < 0 || epoch < 0) {
        throw new IllegalArgumentException("blockNo and epoch must be non-negative");
      }
      if (issuerPoolId != null && issuerPoolId.length != 28) {
        throw new IllegalArgumentException(
            "issuerPoolId must be 28 bytes, was " + issuerPoolId.length);
      }
      issuerPoolId = copy(issuerPoolId);
      standaloneTransactions =
          standaloneTransactions.stream()
              .map(value -> Objects.requireNonNull(value, "standalone transaction").clone())
              .toList();
      boundaries = List.copyOf(boundaries);
    }

    @Override
    public byte[] issuerPoolId() {
      return copy(issuerPoolId);
    }

    @Override
    public List<byte[]> standaloneTransactions() {
      return standaloneTransactions.stream().map(byte[]::clone).toList();
    }
  }

  /** One exact live UTxO output used to seed the continuable per-output stake index. */
  public record UtxoSeed(byte[] transactionId, long index, byte[] address, long lovelace) {

    public UtxoSeed {
      transactionId = Objects.requireNonNull(transactionId, "transactionId").clone();
      address = Objects.requireNonNull(address, "address").clone();
      if (transactionId.length != 32) {
        throw new IllegalArgumentException("seed transaction id must be 32 bytes");
      }
      if (index < 0 || lovelace < 0) {
        throw new IllegalArgumentException("seed output index and lovelace must be non-negative");
      }
      if (address.length == 0) {
        throw new IllegalArgumentException("seed output address must not be empty");
      }
    }

    @Override
    public byte[] transactionId() {
      return transactionId.clone();
    }

    @Override
    public byte[] address() {
      return address.clone();
    }
  }

  /** A raw standalone Conway transaction used to reconstruct current boundary state. */
  public record SeedTransaction(byte[] transactionId, byte[] standaloneTransaction) {

    public SeedTransaction {
      transactionId = Objects.requireNonNull(transactionId, "transactionId").clone();
      standaloneTransaction =
          Objects.requireNonNull(standaloneTransaction, "standaloneTransaction").clone();
      if (transactionId.length != 32) {
        throw new IllegalArgumentException("seed transaction id must be 32 bytes");
      }
    }

    @Override
    public byte[] transactionId() {
      return transactionId.clone();
    }

    @Override
    public byte[] standaloneTransaction() {
      return standaloneTransaction.clone();
    }
  }

  /** Owner-neutral enacted-action roots needed when converting a legacy boundary state. */
  public record ActionRelation(
      Optional<ActionId> committee,
      Optional<ActionId> constitution,
      Optional<ActionId> hardFork,
      Optional<ActionId> protocolParameters) {

    public ActionRelation {
      committee = committee == null ? Optional.empty() : committee;
      constitution = constitution == null ? Optional.empty() : constitution;
      hardFork = hardFork == null ? Optional.empty() : hardFork;
      protocolParameters = protocolParameters == null ? Optional.empty() : protocolParameters;
    }

    public static ActionRelation root() {
      return new ActionRelation(
          Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty());
    }

    GovRelation toInternal() {
      return new GovRelation(
          committee.map(ActionId::toInternal),
          constitution.map(ActionId::toInternal),
          hardFork.map(ActionId::toInternal),
          protocolParameters.map(ActionId::toInternal));
    }
  }

  /**
   * Owner-neutral legacy boundary seed. Transactions must be the current proposal/vote/delegation
   * fold in chain order; provider checkpoints retain the resulting private state directly.
   */
  public record BoundaryStateSeed(List<SeedTransaction> transactions, ActionRelation relation) {

    public BoundaryStateSeed {
      transactions = List.copyOf(Objects.requireNonNull(transactions, "transactions"));
      Objects.requireNonNull(relation, "relation");
    }

    public static BoundaryStateSeed empty() {
      return new BoundaryStateSeed(List.of(), ActionRelation.root());
    }

    public static BoundaryStateSeed fromTransactions(List<SeedTransaction> transactions) {
      return new BoundaryStateSeed(transactions, ActionRelation.root());
    }
  }

  /** One staking/key credential represented without exposing the ledger's credential type. */
  public record CredentialRef(boolean script, byte[] hash) {

    public CredentialRef {
      Objects.requireNonNull(hash, "hash");
      if (hash.length != 28) {
        throw new IllegalArgumentException("credential hash must be 28 bytes, was " + hash.length);
      }
      hash = hash.clone();
    }

    @Override
    public byte[] hash() {
      return hash.clone();
    }

    private Credential toInternal() {
      return new Credential(script, hash);
    }

    @Override
    public boolean equals(Object other) {
      return other instanceof CredentialRef value
          && script == value.script
          && Arrays.equals(hash, value.hash);
    }

    @Override
    public int hashCode() {
      return 31 * Boolean.hashCode(script) + Arrays.hashCode(hash);
    }
  }

  /** An immutable governance action id. */
  public record ActionId(byte[] transactionId, int index) {

    public ActionId {
      Objects.requireNonNull(transactionId, "transactionId");
      if (transactionId.length != 32) {
        throw new IllegalArgumentException(
            "action transaction id must be 32 bytes, was " + transactionId.length);
      }
      if (index < 0) {
        throw new IllegalArgumentException("action index must be non-negative");
      }
      transactionId = transactionId.clone();
    }

    @Override
    public byte[] transactionId() {
      return transactionId.clone();
    }

    private GovActionId toInternal() {
      return new GovActionId(transactionId, index);
    }

    private static ActionId fromInternal(GovActionId value) {
      return new ActionId(value.txId(), value.index());
    }

    @Override
    public boolean equals(Object other) {
      return other instanceof ActionId value
          && index == value.index
          && Arrays.equals(transactionId, value.transactionId);
    }

    @Override
    public int hashCode() {
      return 31 * Arrays.hashCode(transactionId) + index;
    }
  }

  /** One credential's active stake at an epoch boundary. */
  public record CredentialAmount(CredentialRef credential, long lovelace) {

    public CredentialAmount {
      Objects.requireNonNull(credential, "credential");
      if (lovelace < 0) {
        throw new IllegalArgumentException("lovelace must be non-negative");
      }
    }
  }

  /** One action's expiry epoch. */
  public record ActionExpiry(ActionId actionId, long expiresAfter) {

    public ActionExpiry {
      Objects.requireNonNull(actionId, "actionId");
      if (expiresAfter < 0) {
        throw new IllegalArgumentException("expiresAfter must be non-negative");
      }
    }
  }

  /** Committee member input for one boundary. */
  public record CommitteeMemberInput(Optional<CredentialRef> hotCredential, boolean active) {

    public CommitteeMemberInput {
      hotCredential = hotCredential == null ? Optional.empty() : hotCredential;
    }
  }

  /** Exact committee input for one boundary. */
  public record CommitteeInput(
      List<CommitteeMemberInput> members,
      BigInteger quorumNumerator,
      BigInteger quorumDenominator,
      boolean elected,
      boolean healthy) {

    public CommitteeInput {
      members = List.copyOf(Objects.requireNonNull(members, "members"));
      Objects.requireNonNull(quorumNumerator, "quorumNumerator");
      Objects.requireNonNull(quorumDenominator, "quorumDenominator");
      if (quorumNumerator.signum() < 0 || quorumDenominator.signum() <= 0) {
        throw new IllegalArgumentException("committee quorum must be a non-negative ratio");
      }
    }
  }

  /**
   * Value-only boundary input. Proposals, votes, and vote delegations are folded privately from the
   * block stream; stake, expiry, and committee inputs are explicit values rather than callbacks.
   */
  public record BoundaryInput(
      long enteredEpoch,
      List<CredentialAmount> stakeByCredential,
      List<CredentialAmount> poolStakeByCredential,
      Set<CredentialRef> expiredDReps,
      CommitteeInput committee,
      List<ActionExpiry> actionExpiries,
      boolean enforce) {

    public BoundaryInput {
      if (enteredEpoch < 0) {
        throw new IllegalArgumentException("enteredEpoch must be non-negative");
      }
      stakeByCredential =
          List.copyOf(Objects.requireNonNull(stakeByCredential, "stakeByCredential"));
      poolStakeByCredential =
          List.copyOf(Objects.requireNonNull(poolStakeByCredential, "poolStakeByCredential"));
      expiredDReps = Set.copyOf(Objects.requireNonNull(expiredDReps, "expiredDReps"));
      Objects.requireNonNull(committee, "committee");
      actionExpiries = List.copyOf(Objects.requireNonNull(actionExpiries, "actionExpiries"));
    }
  }

  /** Candidate boundary result; the installed flag records monitor versus enforce behavior. */
  public record BoundaryResult(
      long enteredEpoch,
      ProtocolIdentity candidateProtocol,
      List<ActionId> enactedActionIds,
      List<ActionId> expiredActionIds,
      boolean installed) {

    public BoundaryResult {
      Objects.requireNonNull(candidateProtocol, "candidateProtocol");
      enactedActionIds = List.copyOf(enactedActionIds);
      expiredActionIds = List.copyOf(expiredActionIds);
    }
  }

  /** Result of one block fold. */
  public record ApplyResult(StateView state, List<BoundaryResult> boundaries) {

    public ApplyResult {
      Objects.requireNonNull(state, "state");
      boundaries = List.copyOf(boundaries);
    }
  }

  /** Protocol provenance without exposing the decoded implementation record. */
  public record ProtocolIdentity(String era, byte[] sha256, boolean complete) {

    public ProtocolIdentity {
      era = requireEra(era);
      Objects.requireNonNull(sha256, "sha256");
      if (sha256.length != 32) {
        throw new IllegalArgumentException("protocol SHA-256 must be 32 bytes");
      }
      sha256 = sha256.clone();
    }

    @Override
    public byte[] sha256() {
      return sha256.clone();
    }

    @Override
    public boolean equals(Object other) {
      return other instanceof ProtocolIdentity value
          && era.equals(value.era)
          && complete == value.complete
          && Arrays.equals(sha256, value.sha256);
    }

    @Override
    public int hashCode() {
      int hash = 31 * era.hashCode() + Boolean.hashCode(complete);
      return 31 * hash + Arrays.hashCode(sha256);
    }
  }

  /** Exact rational value. */
  public record RationalView(BigInteger numerator, BigInteger denominator) {

    public RationalView {
      Objects.requireNonNull(numerator, "numerator");
      Objects.requireNonNull(denominator, "denominator");
      if (denominator.signum() <= 0) {
        throw new IllegalArgumentException("denominator must be positive");
      }
    }
  }

  /** The narrow 12-field protocol view served by accounting/network consumers. */
  public record ProtocolView(
      ProtocolIdentity identity,
      long minFeeA,
      long minFeeB,
      long keyDeposit,
      long poolDeposit,
      long maxTxSize,
      Long coinsPerUtxoByte,
      Long collateralPercentage,
      Long maxValueSize,
      Long maxCollateralInputs,
      RationalView priceMemory,
      RationalView priceSteps,
      Long govActionDeposit) {

    public ProtocolView {
      Objects.requireNonNull(identity, "identity");
    }
  }

  /** Immutable ada pots. */
  public record PotsView(long treasury, long reserves, long fees) {}

  /** Immutable current state and checkpoint provenance. */
  public record StateView(
      ChainIdentity chain,
      String era,
      Frontier frontier,
      long currentEpoch,
      long transactionsThisEpoch,
      Map<String, Long> blocksThisEpoch,
      Map<String, Long> lifetimeBlocks,
      Map<String, Long> lifetimePoolRewards,
      Optional<PotsView> pots,
      Optional<Long> circulation,
      Optional<ProtocolIdentity> protocol,
      Optional<Long> pendingTreasuryDonation) {

    public StateView {
      Objects.requireNonNull(chain, "chain");
      era = requireEra(era);
      Objects.requireNonNull(frontier, "frontier");
      blocksThisEpoch = Map.copyOf(blocksThisEpoch);
      lifetimeBlocks = Map.copyOf(lifetimeBlocks);
      lifetimePoolRewards = Map.copyOf(lifetimePoolRewards);
      pots = pots == null ? Optional.empty() : pots;
      circulation = circulation == null ? Optional.empty() : circulation;
      protocol = protocol == null ? Optional.empty() : protocol;
      pendingTreasuryDonation =
          pendingTreasuryDonation == null ? Optional.empty() : pendingTreasuryDonation;
      if (pendingTreasuryDonation.isPresent() && pendingTreasuryDonation.orElseThrow() < 0) {
        throw new IllegalArgumentException("pending treasury donation must be non-negative");
      }
    }

    /** Convenience view of the frontier point; empty only at origin. */
    public Optional<Point> tip() {
      return frontier.point();
    }
  }

  /** Immutable account accounting view. */
  public record AccountView(
      CredentialRef credential, boolean registered, long utxoStake, long rewards) {

    public AccountView {
      Objects.requireNonNull(credential, "credential");
    }
  }

  /** Immutable pool entry. */
  public record PoolStakeView(
      byte[] poolId,
      byte[] vrfKeyHash,
      long stakeNumerator,
      long stakeDenominator,
      long totalStake) {

    public PoolStakeView {
      poolId = Objects.requireNonNull(poolId, "poolId").clone();
      vrfKeyHash = copy(vrfKeyHash);
    }

    @Override
    public byte[] poolId() {
      return poolId.clone();
    }

    @Override
    public byte[] vrfKeyHash() {
      return copy(vrfKeyHash);
    }

    @Override
    public boolean equals(Object other) {
      return other instanceof PoolStakeView value
          && Arrays.equals(poolId, value.poolId)
          && Arrays.equals(vrfKeyHash, value.vrfKeyHash)
          && stakeNumerator == value.stakeNumerator
          && stakeDenominator == value.stakeDenominator
          && totalStake == value.totalStake;
    }

    @Override
    public int hashCode() {
      int hash = 31 * Arrays.hashCode(poolId) + Arrays.hashCode(vrfKeyHash);
      hash = 31 * hash + Long.hashCode(stakeNumerator);
      hash = 31 * hash + Long.hashCode(stakeDenominator);
      return 31 * hash + Long.hashCode(totalStake);
    }
  }

  /** Immutable pool distribution for one epoch. */
  public record PoolDistributionView(long epoch, long totalActiveStake, List<PoolStakeView> pools) {

    public PoolDistributionView {
      pools = List.copyOf(pools);
    }
  }
}
