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
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.cbor.TxEnvelope;
import com.zw3rk.bean.cbor.TxPartGrammar;
import com.zw3rk.bean.ledger.conway.Addresses;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.DelegationCerts;
import com.zw3rk.bean.ledger.conway.CertState;
import com.zw3rk.bean.ledger.conway.GenesisDelegations;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.IncrementalStake;
import com.zw3rk.bean.ledger.conway.RewardAccountView;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.Governance.GovActionId;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.LedgerStateCheckpointCodec;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.NonMyopicFold;
import com.zw3rk.bean.ledger.conway.Pots;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.RatifyRules.GovRelation;
import com.zw3rk.bean.ledger.conway.RewardsCalculator;
import com.zw3rk.bean.ledger.conway.SnapshotLoader;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.TxStakeCerts;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.TxLevelProjection;
import com.zw3rk.bean.ledger.conway.UpdateProposals;
import com.zw3rk.bean.ledger.conway.VoteDelegationState;
import com.zw3rk.bean.ledger.conway.governance.GovStateCheckpointCodec;
import java.io.IOException;
import java.lang.foreign.MemorySegment;
import java.math.BigInteger;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.TreeMap;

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

  private static final System.Logger LOG =
      System.getLogger(LedgerAccountingProvider.class.getName());
  private static final int LEGACY_CHECKPOINT_PAYLOAD_ARITY = 17;
  private static final int CHECKPOINT_PAYLOAD_ARITY = 21;
  private static final HexFormat HEX = HexFormat.of();
  private static final Comparator<byte[]> UNSIGNED_BYTES = Arrays::compareUnsigned;
  // Package-private: also referenced from LedgerAccountingProviderCheckpointCodec's map codecs
  // and LedgerAccountingRewardPulser. Ordering is the historical one (a key hash before a script
  // hash, then the 28 hash bytes unsigned ascending); the lambda below is exactly that order
  // without the per-comparison {@code hash()} clones of the old
  // {@code comparing(isScript).thenComparing(hash)} chain.
  static final Comparator<Credential> CREDENTIAL_ORDER =
      (left, right) -> {
        int script = Boolean.compare(left.isScript(), right.isScript());
        return script != 0
            ? script
            : Arrays.compareUnsigned(left.hashReadOnly(), right.hashReadOnly());
      };
  static final Comparator<Transaction.Input> INPUT_ORDER =
      Comparator.comparing(Transaction.Input::txId, UNSIGNED_BYTES)
          .thenComparingLong(Transaction.Input::index);
  static final Comparator<String> STRING_ORDER = Comparator.naturalOrder();

  private final ChainIdentity identity;
  private final Configuration configuration;
  private final LedgerState ledger;

  /**
   * The transaction-level projection this provider folds a Dijkstra block's bodies with, pinned at
   * construction (the armed one, else Conway's identity). It is the same process-wide seam the node
   * folds with, read once here so a provider's fold does not change under it when another component
   * re-arms (the pin is not persisted: a restored provider pins again).
   */
  private final TxLevelProjection levels;

  private final Deque<LocalUndo> localJournal = new ArrayDeque<>();
  private final Map<String, Long> lifetimeBlocks = new HashMap<>();
  private final Map<String, Long> lifetimePoolRewards = new HashMap<>();
  private final Map<Transaction.Input, Long> liveOutputCoins = new HashMap<>();

  /**
   * Immutable snapshots of the maps {@link #state()} serves, rebuilt lazily and invalidated on the
   * single writer's next mutation (boundary merges and rollback for the lifetime maps; every
   * applied block and rollback for the per-epoch block counts). Sharing one immutable instance
   * across {@link StateView}s is safe: it is never mutated after publication, so a view never
   * observes a later mutation, and {@code Map.copyOf} on it is an O(1) no-op. Plain fields like
   * the rest of this class: callers serialize mutations.
   */
  private Map<String, Long> cachedBlocksThisEpoch;
  private Map<String, Long> cachedLifetimeBlocks;
  private Map<String, Long> cachedLifetimePoolRewards;

  /**
   * P1-2: the SHA-256 of {@link #rawProtocol}, recomputed only when the parameters change. A
   * mainnet fold crosses 13.6M blocks but fewer than 20 protocol-parameter changes, so hashing
   * per {@link #state()} call cost one SHA-256 per block for a value that never moved. The digest
   * is cleared eagerly wherever {@code rawProtocol} is assigned (see {@link #setRawProtocol}) and
   * rechecked by content ({@link #protocolSha256}), so an in-place mutation of a retained array
   * cannot serve a stale digest either.
   */
  private byte[] cachedProtocolBytes;
  private byte[] cachedProtocolSha256;

  /**
   * TEST-ONLY (S6) equivalence switch. When false (the production default) the per-block {@code
   * LocalUndo} frame is a diff: per-key priors for the lifetime maps, and the protocol bytes and
   * block fingerprint kept by reference. When true the legacy whole-copy frame is built instead, so
   * equivalence of the two frames can be proven. Never set in production.
   */
  private boolean copyFramesForEquivalenceTestOnly;

  /**
   * TEST-ONLY (S6): select the legacy whole-copy {@code LocalUndo} frame ({@code true}) or the diff
   * frame ({@code false}, the default). Test code only; never call in production.
   */
  void useCopyFramesForEquivalenceTestOnly(boolean copyFrames) {
    this.copyFramesForEquivalenceTestOnly = copyFrames;
  }

  private String era;
  private Frontier frontier = Frontier.origin();
  private Frontier rollbackFloor = Frontier.origin();

  /**
   * P1-2: latched when a settled {@link #applySettled} fold fails mid-block. Without a per-block
   * undo frame the partial fold cannot be rewound, so the provider halts fail-closed ({@link
   * #ensureUsable}) until it is restored from a checkpoint. Validation failures before the fold
   * starts never latch this: they change nothing.
   */
  private boolean settledFailed;

  private byte[] lastBlockFingerprint;
  private long txThisEpoch;
  private byte[] rawProtocol;
  private boolean protocolComplete;
  private GovState govState;
  private VoteDelegationState voteDelegation;
  private GovRelation relation;
  private LedgerAccountingGovernanceState governanceState;

  /**
   * DEBUG-EPOCHSTATE live assembly: the per-pool likelihood histories and current reward pot,
   * seeded from the snapshot's {@code esNonMyopic} and advanced at every reward boundary with a
   * computed update. Unseeded on a from-genesis or restored provider without the seed (tag 8
   * refuses there); not journalled, not checkpointed — checkpoint resume of the fold is an open
   * item (the seed carries the snapshot point's histories, replayed boundaries advance them).
   */
  private NonMyopicFold nonMyopicFold = new NonMyopicFold();

  private long pendingTreasuryDonation;
  private LedgerAccountingPreConwayState preConwayState;
  private byte[] genesisSeedCheckpoint;

  /**
   * T3: the protocol major the next reward update rewards under and the registrations its pulser
   * started with. Held by a fold from genesis, the only one that rewards an epoch below protocol
   * major 7; {@code null} for a fold seeded in Conway, whose updates follow the later rules.
   */
  private LedgerAccountingRewardPulser rewardPulser;

  /**
   * The state right after the most recent epoch boundary this provider crossed ({@link
   * #lastBoundaryState}). A diagnostic read-out: not journalled, not checkpointed.
   */
  private BoundaryState lastBoundaryState;

  /** See {@link #setBoundaryReadout}. */
  private boolean boundaryReadout = true;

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
    // The Leios generation decides the Dijkstra EPOCH order and the withdrawal arithmetic. It is
    // read from the process-wide seam ONCE, here, and handed to the ledger explicitly, so the
    // fold of this provider is a function of its construction and not of whatever the process
    // arms later. A provider built while nothing is armed (pinned below W42) refuses every Dijkstra
    // block.
    ledger.setLeiosPrototype(LeiosPrototype.active());
    // The indexer is an accounting library, not a live node: a treasury that an enacted
    // withdrawal would drive below zero is a divergence from the chain (upstream never floors), so
    // it fails the block instead of being clamped.
    ledger.setStrictTreasury(true);
    this.levels = TxLevelProjection.active();
    setRawProtocol(copy(rawProtocol));
    this.protocolComplete = protocolComplete;
    this.govState = Objects.requireNonNull(govState, "govState");
    this.voteDelegation = Objects.requireNonNull(voteDelegation, "voteDelegation");
    this.relation = Objects.requireNonNull(relation, "relation");
    this.governanceState =
        LedgerAccountingGovernanceState.unavailable(govState, voteDelegation, relation);
    validateProtocol(this.rawProtocol, protocolComplete);
    if (this.rawProtocol != null) {
      ledger.seedPoolDeposit(
          SnapshotLoader.protocolParamsFromArray(this.rawProtocol).poolDeposit());
    }
    seedLedgerKeyDeposit();
    ledger.enableJournal(configuration.maxRollbackDepth());
  }

  /**
   * X38: the {@code keyDeposit} the ledger fold records at a tag-0 stake registration is the one of
   * {@link #rawProtocol}, the parameters in force, and follows them wherever they change
   * (boundaries, rollback). Without them it is unknown ({@code -1}), so the fold records nothing
   * rather than a value a restored checkpoint carried from elsewhere.
   */
  private void seedLedgerKeyDeposit() {
    ledger.seedKeyDeposit(
        rawProtocol == null
            ? -1L
            : SnapshotLoader.protocolParamsFromArray(rawProtocol).keyDeposit());
  }

  /**
   * Assign the protocol parameters, invalidating the cached SHA-256. Every {@code rawProtocol}
   * mutation funnels through here (epoch boundaries, rollback restore, construction) so {@link
   * #protocolSha256} can never serve a digest of older parameters.
   */
  private void setRawProtocol(byte[] next) {
    rawProtocol = next;
    cachedProtocolBytes = null;
    cachedProtocolSha256 = null;
  }

  /**
   * The SHA-256 of the current protocol parameters, hashing only when they actually changed (see
   * {@link #cachedProtocolSha256}). Returns {@code null} when no parameters are in force. The
   * returned array is the live cache: every caller passes it straight into {@link
   * ProtocolIdentity}, whose compact constructor clones it.
   */
  private byte[] protocolSha256() {
    byte[] raw = rawProtocol;
    if (raw == null) {
      return null;
    }
    byte[] digest = cachedProtocolSha256;
    if (digest == null || !Arrays.equals(raw, cachedProtocolBytes)) {
      digest = sha256(raw);
      cachedProtocolBytes = raw.clone();
      cachedProtocolSha256 = digest;
    }
    return digest;
  }

  /**
   * Convert an exact legacy ledger checkpoint. The settled frontier becomes the parent and rollback
   * floor; the streamed UTxO supplies both the aggregate and per-output spend index.
   */
  static LedgerAccountingProvider fromLedgerCheckpoint(
      ChainIdentity identity,
      String era,
      Configuration configuration,
      byte[] ledgerCheckpoint,
      byte[] rawProtocol,
      boolean protocolComplete,
      Frontier settledFrontier,
      Iterable<UtxoSeed> liveUtxo,
      long pendingTreasuryDonation) {
    Objects.requireNonNull(ledgerCheckpoint, "ledgerCheckpoint");
    Objects.requireNonNull(settledFrontier, "settledFrontier");
    Objects.requireNonNull(liveUtxo, "liveUtxo");
    if (pendingTreasuryDonation < 0) {
      throw new IllegalArgumentException("pending treasury donation must be non-negative");
    }
    LedgerState ledger = new LedgerState();
    ledger.restore(LedgerStateCheckpointCodec.decode(ledgerCheckpoint.clone()));
    Map<Transaction.Input, Long> liveOutputCoins =
        LedgerAccountingSnapshotSeed.seedExactUtxo(ledger, liveUtxo, null);
    LedgerAccountingProvider provider =
        new LedgerAccountingProvider(
            identity,
            era,
            configuration,
            ledger,
            rawProtocol,
            protocolComplete,
            GovState.EMPTY,
            VoteDelegationState.EMPTY,
            new GovRelation(
                Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty()));
    provider.frontier = settledFrontier;
    provider.rollbackFloor = settledFrontier;
    provider.liveOutputCoins.putAll(liveOutputCoins);
    provider.pendingTreasuryDonation = pendingTreasuryDonation;
    return provider;
  }

  /**
   * Construct the complete accounting fold at the Byron genesis boundary.
   *
   * <p>The exact Byron genesis UTxO is derived from both funding maps and retained so protocol
   * versions 0 and 1 can spend it before the provider observes the version-2 Shelley transition. On
   * a network without a Byron prefix the initial funds of the Shelley genesis are live outputs too,
   * and are not in the reserves ({@code LedgerAccountingGenesisSeed.parseShelleyInitialFunds}). The
   * caller-supplied identity must itself be derived from these exact genesis inputs.
   */
  public static LedgerAccountingProvider fromGenesis(
      ChainIdentity identity, Configuration configuration, GenesisInputs genesisInputs) {
    Objects.requireNonNull(genesisInputs, "genesisInputs");
    requireIdentityGenesis(identity, genesisInputs);
    LedgerAccountingGenesisSeed.Seeded seed = seedGenesis(configuration, genesisInputs);
    byte[] genesisCheckpoint = LedgerAccountingGenesisSeed.encode(seed);
    LedgerAccountingProvider provider =
        new LedgerAccountingProvider(
            identity,
            seed.initialEra(),
            seed.configuration(),
            seed.ledger(),
            seed.rawProtocol(),
            false,
            GovState.EMPTY,
            VoteDelegationState.EMPTY,
            new GovRelation(
                Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty()));
    provider.preConwayState = seed.preConway();
    provider.rewardPulser =
        LedgerAccountingRewardPulser.fromGenesis(
            genesisInputs.shelleyJson(),
            genesisInputs.epochSchedule(),
            protocolMajorOf(seed.rawProtocol()));
    provider.governanceState =
        LedgerAccountingGovernanceState.fromGenesis(genesisInputs.conwayJson());
    provider.genesisSeedCheckpoint = genesisCheckpoint;
    seed.liveUtxo()
        .forEach(
            (input, coin) ->
                provider.liveOutputCoins.put(
                    new Transaction.Input(input.transactionId(), input.index()), coin));
    return provider;
  }

  /**
   * Seed directly from exact node snapshot-state bytes. The provider owns every decoded ledger
   * object and retains only the raw protocol array needed for later epoch enactment.
   */
  public static LedgerAccountingProvider fromSnapshotState(
      ChainIdentity identity,
      Configuration configuration,
      GenesisInputs genesisInputs,
      byte[] snapshotState,
      Frontier expectedFrontier,
      Iterable<UtxoSeed> liveUtxo) {
    Objects.requireNonNull(genesisInputs, "genesisInputs");
    requireIdentityGenesis(identity, genesisInputs);
    LedgerAccountingGenesisSeed.Seeded genesis = seedGenesis(configuration, genesisInputs);
    LedgerAccountingProvider provider =
        fromSnapshotState(
            identity, "CONWAY", configuration, snapshotState, expectedFrontier, liveUtxo);
    provider.genesisSeedCheckpoint = LedgerAccountingGenesisSeed.encode(genesis);
    requireSnapshotSchedule(
        genesisInputs.epochSchedule(), provider.frontier, provider.ledger.currentEpoch());
    return provider;
  }

  static LedgerAccountingProvider fromSnapshotState(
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
    if (!era.equals(seed.era())) {
      throw new IllegalArgumentException(
          "snapshot era " + seed.era() + " does not match requested era " + era);
    }
    String protocolEra = eraForProtocol(protocolMajorOf(seed.rawProtocol()));
    if (!seed.era().equals(protocolEra)) {
      throw new IllegalArgumentException(
          "snapshot frontier era "
              + seed.era()
              + " disagrees with protocol-parameter era "
              + protocolEra);
    }
    LedgerAccountingProvider provider =
        new LedgerAccountingProvider(
            identity,
            era,
            configuration,
            seed.ledger(),
            seed.rawProtocol(),
            true,
            seed.governanceState().govState(),
            seed.governanceState().voteDelegation(),
            seed.governanceState().relation());
    provider.governanceState = seed.governanceState();
    provider.nonMyopicFold = seed.nonMyopicFold();
    if (!expectedFrontier.equals(seed.frontier())) {
      throw new IllegalArgumentException(
          "snapshot frontier "
              + seed.frontier()
              + " does not match expected frontier "
              + expectedFrontier);
    }
    provider.frontier = seed.frontier();
    provider.rollbackFloor = seed.frontier();
    provider.liveOutputCoins.putAll(seed.liveOutputCoins());
    provider.pendingTreasuryDonation = seed.pendingTreasuryDonation();
    return provider;
  }

  /**
   * Convert a frozen provider-v2 checkpoint only when an exact complete node snapshot proves every
   * facet omitted by v2 at the same chain tip.
   */
  public static LedgerAccountingProvider convertProviderV2(
      ChainIdentity identity,
      byte[] v2Checkpoint,
      Frontier exactTip,
      GenesisInputs genesisInputs,
      byte[] completeSupplementalSnapshot,
      Iterable<UtxoSeed> liveUtxo) {
    Objects.requireNonNull(exactTip, "exactTip");
    Objects.requireNonNull(genesisInputs, "genesisInputs");
    LedgerAccountingCheckpointCodec.Decoded framing =
        LedgerAccountingCheckpointCodec.unwrap(
            Objects.requireNonNull(v2Checkpoint, "v2Checkpoint"));
    if (framing.version() != 2) {
      throw new IllegalArgumentException("convertProviderV2 requires a provider-v2 checkpoint");
    }
    LedgerAccountingProvider legacy = restoreCheckpoint(identity, v2Checkpoint, true);
    if (!legacy.frontier.equals(exactTip)) {
      throw new IllegalArgumentException(
          "provider-v2 frontier " + legacy.frontier + " does not match exact tip " + exactTip);
    }
    LedgerAccountingProvider supplemental =
        fromSnapshotState(
            identity,
            legacy.configuration,
            genesisInputs,
            completeSupplementalSnapshot,
            exactTip,
            liveUtxo);
    requireSameCore(legacy, supplemental, "provider-v2");
    supplemental.txThisEpoch = legacy.txThisEpoch;
    supplemental.lifetimeBlocks.putAll(legacy.lifetimeBlocks);
    supplemental.lifetimePoolRewards.putAll(legacy.lifetimePoolRewards);
    supplemental.lastBlockFingerprint = copy(legacy.lastBlockFingerprint);
    supplemental.pendingTreasuryDonation = legacy.pendingTreasuryDonation;
    supplemental.rollbackFloor = exactTip;
    return supplemental;
  }

  /**
   * Convert a legacy ledger checkpoint only when a complete node snapshot proves the same exact
   * core state and supplies every later governance/genesis facet.
   */
  public static LedgerAccountingProvider fromLegacyLedgerCheckpoint(
      ChainIdentity identity,
      Configuration configuration,
      GenesisInputs genesisInputs,
      byte[] legacyLedgerCheckpoint,
      byte[] completeSupplementalSnapshot,
      Frontier exactTip,
      Iterable<UtxoSeed> liveUtxo,
      LegacyAccumulators accumulators) {
    Objects.requireNonNull(legacyLedgerCheckpoint, "legacyLedgerCheckpoint");
    Objects.requireNonNull(exactTip, "exactTip");
    Objects.requireNonNull(accumulators, "accumulators");
    LedgerAccountingProvider supplemental =
        fromSnapshotState(
            identity,
            configuration,
            genesisInputs,
            completeSupplementalSnapshot,
            exactTip,
            liveUtxo);
    LedgerState legacyLedger = new LedgerState();
    legacyLedger.restore(LedgerStateCheckpointCodec.decode(legacyLedgerCheckpoint.clone()));
    byte[] legacyCore = LedgerStateCheckpointCodec.encode(legacyLedger.snapshot());
    byte[] supplementalCore = LedgerStateCheckpointCodec.encode(supplemental.ledger.snapshot());
    if (!MessageDigest.isEqual(legacyCore, supplementalCore)) {
      throw new IllegalArgumentException(
          "legacy ledger checkpoint does not match complete supplemental snapshot");
    }
    supplemental.txThisEpoch = accumulators.txThisEpoch();
    supplemental.lifetimeBlocks.putAll(accumulators.lifetimeBlocks());
    supplemental.lifetimePoolRewards.putAll(accumulators.lifetimePoolRewards());
    supplemental.rollbackFloor = exactTip;
    return supplemental;
  }

  /**
   * Restore a provider checkpoint, requiring the caller's exact chain identity. Wrong identities,
   * unknown versions, malformed/truncated data, a checksum mismatch, and trailing bytes all fail
   * closed. The SHA-256 checksum detects accidental corruption; it does not authenticate an
   * untrusted checkpoint.
   */
  public static LedgerAccountingProvider restore(
      ChainIdentity expectedIdentity, byte[] checkpoint) {
    return restoreCheckpoint(expectedIdentity, checkpoint, false);
  }

  /**
   * As {@link #restore(ChainIdentity, byte[])}, from a checkpoint file ({@link #checkpointTo}, or
   * {@link #checkpoint()}'s bytes written to a file). The file is mapped, not read into one array,
   * so a checkpoint larger than a Java array (2 GiB; a mainnet fold from genesis passes it in the
   * Alonzo era) restores; the same checks apply.
   */
  public static LedgerAccountingProvider restore(ChainIdentity expectedIdentity, Path checkpoint)
      throws IOException {
    Objects.requireNonNull(checkpoint, "checkpoint");
    try (java.lang.foreign.Arena arena = java.lang.foreign.Arena.ofConfined()) {
      LedgerAccountingCheckpointCodec.SegmentDecoded decoded =
          LedgerAccountingCheckpointCodec.readFrom(checkpoint, arena);
      return restoreCheckpoint(expectedIdentity, decoded.version(), decoded.payload(), false);
    }
  }

  private static LedgerAccountingProvider restoreCheckpoint(
      ChainIdentity expectedIdentity, byte[] checkpoint, boolean allowLegacyV2) {
    Objects.requireNonNull(expectedIdentity, "expectedIdentity");
    LedgerAccountingCheckpointCodec.Decoded decodedCheckpoint =
        LedgerAccountingCheckpointCodec.unwrap(Objects.requireNonNull(checkpoint, "checkpoint"));
    return restoreCheckpoint(
        expectedIdentity,
        decodedCheckpoint.version(),
        MemorySegment.ofArray(decodedCheckpoint.payload()),
        allowLegacyV2);
  }

  private static LedgerAccountingProvider restoreCheckpoint(
      ChainIdentity expectedIdentity,
      int checkpointVersion,
      MemorySegment payload,
      boolean allowLegacyV2) {
    Objects.requireNonNull(expectedIdentity, "expectedIdentity");
    record Version(int version) {}
    Version decodedCheckpoint = new Version(checkpointVersion);
    if (decodedCheckpoint.version() == 2 && !allowLegacyV2) {
      throw new IllegalArgumentException(
          "provider checkpoint v2 requires convertProviderV2 with exact supplemental state");
    }

    CborReader r = new CborReader(payload);
    requireArray(
        r,
        decodedCheckpoint.version() == 2
            ? LEGACY_CHECKPOINT_PAYLOAD_ARITY
            : CHECKPOINT_PAYLOAD_ARITY,
        "accounting provider checkpoint payload");
    ChainIdentity identity = LedgerAccountingProviderCheckpointCodec.readIdentity(r);
    if (!expectedIdentity.equals(identity)) {
      throw new IllegalArgumentException(
          "accounting provider checkpoint chain identity "
              + identity
              + " does not match expected "
              + expectedIdentity);
    }
    String era = r.readTextString();
    Configuration configuration = LedgerAccountingProviderCheckpointCodec.readConfiguration(r);
    Frontier frontier = LedgerAccountingProviderCheckpointCodec.readFrontier(r);
    long txThisEpoch = r.readUInt();
    Map<String, Long> lifetimeBlocks =
        LedgerAccountingProviderCheckpointCodec.readStringLongMap(r, "lifetime blocks");
    Map<String, Long> lifetimeRewards =
        LedgerAccountingProviderCheckpointCodec.readStringLongMap(r, "lifetime rewards");
    byte[] rawProtocol = LedgerAccountingProviderCheckpointCodec.readOptionalBytes(r);
    boolean protocolComplete = r.readBool();
    GovRelation relation = LedgerAccountingProviderCheckpointCodec.readRelation(r);
    byte[] ledgerCheckpoint = CborSegments.bytes(r.readByteString());
    Map<Credential, Long> liveStake =
        LedgerAccountingProviderCheckpointCodec.readCredentialLongMap(r);
    LedgerAccountingProviderCheckpointCodec.DecodedLiveIndex liveIndex =
        LedgerAccountingProviderCheckpointCodec.readLiveIndexAndPointerStake(r);
    Map<Transaction.Input, Long> liveOutputCoins =
        LedgerAccountingProviderCheckpointCodec.readInputLongMap(r, "live-output coins");
    long pendingTreasuryDonation = r.readUInt();
    if (pendingTreasuryDonation < 0) {
      throw new IllegalStateException("checkpoint pending treasury donation exceeds signed coin");
    }
    byte[] lastBlockFingerprint = LedgerAccountingProviderCheckpointCodec.readOptionalBytes(r);
    byte[] boundaryCheckpoint = CborSegments.bytes(r.readByteString());
    Frontier rollbackFloor =
        decodedCheckpoint.version() == 2
            ? frontier
            : LedgerAccountingProviderCheckpointCodec.readFrontier(r);
    byte[] preConwayCheckpoint =
        decodedCheckpoint.version() == 2
            ? null
            : LedgerAccountingProviderCheckpointCodec.readOptionalBytes(r);
    byte[] genesisSeedCheckpoint =
        decodedCheckpoint.version() == 2
            ? null
            : LedgerAccountingProviderCheckpointCodec.readOptionalBytes(r);
    byte[] rewardPulserCheckpoint =
        decodedCheckpoint.version() == 2
            ? null
            : LedgerAccountingProviderCheckpointCodec.readOptionalBytes(r);
    requireConsumed(r, "accounting provider checkpoint payload");
    if (!rollbackFloor.equals(frontier)) {
      throw new IllegalStateException(
          "checkpoint restore floor must equal its frontier because no rollback journal is"
              + " serialized");
    }
    LedgerAccountingCheckpointCodec.validateFrontier(frontier, lastBlockFingerprint);
    LedgerAccountingCheckpointCodec.validateLiveStake(
        liveStake,
        liveIndex.index(),
        liveIndex.byPointer(),
        liveIndex.pointerIndex(),
        liveOutputCoins);

    LedgerState ledger = new LedgerState();
    ledger.restore(LedgerStateCheckpointCodec.decode(ledgerCheckpoint));
    ledger.restoreIncrementalStake(
        liveStake, liveIndex.index(), liveIndex.byPointer(), liveIndex.pointerIndex());
    LedgerAccountingGovernanceState restoredGovernance;
    if (decodedCheckpoint.version() == 2) {
      GovStateCheckpointCodec.GovStateCheckpoint boundaryState =
          GovStateCheckpointCodec.decode(boundaryCheckpoint);
      restoredGovernance =
          LedgerAccountingGovernanceState.unavailable(
              boundaryState.gov(), boundaryState.voteDelegation(), relation);
    } else {
      restoredGovernance = LedgerAccountingGovernanceState.decode(boundaryCheckpoint);
      if (!restoredGovernance.relation().equals(relation)) {
        throw new IllegalStateException(
            "provider checkpoint governance relation disagrees with its core relation");
      }
    }
    LedgerAccountingProvider provider =
        new LedgerAccountingProvider(
            identity,
            era,
            configuration,
            ledger,
            rawProtocol,
            protocolComplete,
            restoredGovernance.govState(),
            restoredGovernance.voteDelegation(),
            restoredGovernance.relation());
    provider.governanceState = restoredGovernance;
    provider.frontier = frontier;
    provider.rollbackFloor = rollbackFloor;
    provider.txThisEpoch = txThisEpoch;
    provider.lifetimeBlocks.putAll(lifetimeBlocks);
    provider.lifetimePoolRewards.putAll(lifetimeRewards);
    provider.lastBlockFingerprint = lastBlockFingerprint;
    provider.liveOutputCoins.putAll(liveOutputCoins);
    provider.pendingTreasuryDonation = pendingTreasuryDonation;
    provider.preConwayState =
        preConwayCheckpoint == null
            ? null
            : LedgerAccountingPreConwayState.decode(preConwayCheckpoint);
    // LED13-2: a checkpoint resumed pre-Conway resolves pointer-address stake again.
    ledger.setPointerStakeActive(
        provider.preConwayState != null && !provider.preConwayState.arrayIsConway());
    if (genesisSeedCheckpoint != null) {
      LedgerAccountingGenesisSeed.Seeded genesis =
          LedgerAccountingGenesisSeed.decode(genesisSeedCheckpoint);
      if (!genesis.configuration().equals(configuration)) {
        throw new IllegalStateException(
            "provider checkpoint genesis configuration disagrees with its core configuration");
      }
    }
    provider.genesisSeedCheckpoint = genesisSeedCheckpoint;
    provider.rewardPulser =
        rewardPulserCheckpoint == null
            ? null
            : LedgerAccountingRewardPulser.decode(rewardPulserCheckpoint);
    return provider;
  }

  /**
   * Fold one ordered block whose transaction witness sets the caller does not supply. Epoch
   * rotation, rewards, stake certificates, fee accounting, governance enactment, and the rollback
   * journal are one atomic provider operation.
   *
   * <p>Without witness sets the fold cannot judge who signed a transaction. A pre-Conway block with
   * a valid transaction that proposes a protocol-parameter update or carries a genesis-key
   * delegation certificate is therefore refused here, with an {@link IllegalArgumentException} that
   * says so: fold it with {@link #apply(Block, List)}. Every other block folds as before. A
   * Dijkstra block under a Leios generation below W42 is refused with an {@link
   * IllegalStateException} ({@link #apply(Block, List, List)}).
   */
  public ApplyResult apply(Block block) {
    return apply(block, List.of());
  }

  /**
   * Fold one ordered block together with its {@code transaction_witness_sets}: one raw witness set
   * per transaction, in the order of {@link Block#transactions()}, as the block carries them beside
   * its transaction bodies. An empty list supplies none ({@link #apply(Block)}).
   *
   * <p>The witness sets are what gives a pre-Conway protocol-parameter update its authority. An
   * update is accumulated only when each proposer is a genesis key and that key's current delegate
   * signed the transaction; a genesis-key delegation certificate only when the genesis key signed
   * it ({@code GenesisDelegations} cites the rules). A block that fails either is refused whole,
   * with an {@link IllegalArgumentException}, and the provider is left as it was: the node refuses
   * that block too, so no chain contains it. Nothing else is read from a witness set, and none is
   * read for a transaction that carries neither or whose scripts failed.
   *
   * @throws IllegalArgumentException if the list is neither empty nor one witness set per
   *     transaction, or is given for a block of Byron transactions
   * @throws IllegalStateException for a Dijkstra block under a Leios generation below W42 ({@link
   *     #apply(Block, List, List)})
   */
  public ApplyResult apply(Block block, List<byte[]> transactionWitnessSets) {
    return apply(block, transactionWitnessSets, null);
  }

  /**
   * {@link #apply(Block, List)} for a block that states the closure of the Endorser Block it
   * certifies, with the default sorted reward-delta emission. A Dijkstra block (protocol major 12)
   * MUST state it ({@code List.of()} when it certifies none): the fold cannot tell "certifies
   * nothing" from "the caller forgot the closure", and would silently drop the closure's stake
   * flow, fees and withdrawals. {@code null} is "not stated", which only an earlier era's block may
   * be.
   *
   * <p>The closure's transactions are folded onto the parent state BEFORE the epoch tick and before
   * the block's own transactions, as the node folds them ({@code LedgerStateTracker.apply}, WS92:
   * upstream applies the closure onto the parent's unticked ledger state and then ticks), so a
   * boundary the block opens freezes their stake flow and fees into its mark. Their views and
   * withdrawals lead those of the result. They are Conway-format bodies without witness sets.
   *
   * @param certifiedClosure the closure's transactions in closure order, or {@code null}
   * @throws IllegalArgumentException as {@link #apply(Block, List)}, and for an unstated closure on
   *     a Dijkstra block or a non-empty one on any earlier era's block
   * @throws IllegalStateException if the block is a Dijkstra block (protocol major 12) and this
   *     provider's Leios generation is below W42: the Dijkstra EPOCH order and withdrawal
   *     arithmetic are the W42 generation's, so the block is refused before any state is touched
   *     rather than folded with Conway's order
   */
  public ApplyResult apply(
      Block block, List<byte[]> transactionWitnessSets, List<BlockTransaction> certifiedClosure) {
    return apply(block, transactionWitnessSets, certifiedClosure, null);
  }

  /**
   * As {@link #apply(Block, List, List)}, optionally streaming every epoch-boundary reward delta to
   * {@code rewardConsumer} as it is collected, in ledger-map iteration order, without sorting.
   * Indexers that persist deltas into an order-insensitive store (e.g. RocksDB) can supply a
   * consumer and skip sorting ~1M entries in Java per boundary; the per-credential multiset
   * delivered is exactly the sorted path's.
   *
   * <p>A {@code null} consumer (or the three-argument overload) keeps the historical behavior: the
   * deltas are sorted by credential ({@link #CREDENTIAL_ORDER}) and no streaming happens. With a
   * non-null consumer each delta is delivered to the consumer instead and the {@link
   * BoundaryResult#rewardDeltas} lists of the returned result are empty (zero-list streaming: no
   * ~1M-entry list is ever allocated); the streamed multiset is exactly the sorted path's. Callers
   * that need the deltas after the call must either pass {@code null} or retain them in their own
   * consumer.
   *
   * <p>Streamed deltas are provisional until the call returns normally: a failure later in the
   * same block means the consumer already saw deltas the fold never commits, and there is no
   * committed copy to check a retry against — redelivering the block resends them.
   *
   * @param rewardConsumer the per-delta sink, or {@code null} for the default sorted emission
   */
  public ApplyResult apply(
      Block block,
      List<byte[]> transactionWitnessSets,
      List<BlockTransaction> certifiedClosure,
      RewardDeltaConsumer rewardConsumer) {
    FoldOutcome outcome =
        applyInternal(block, transactionWitnessSets, certifiedClosure, rewardConsumer, false);
    return new ApplyResult(
        state(), outcome.boundaries(), outcome.withdrawals(), outcome.transactions());
  }

  /**
   * Fold one settled block during backfill, without per-block live-follow overhead: no
   * full-block CBOR re-encoding and SHA-256 ({@code blockFingerprint}, only needed for live
   * redelivery detection), no per-block {@code LocalUndo} allocation ({@link #snapshotLocal},
   * only needed when a later rollback is possible), and no {@link #state()} snapshot (no
   * per-block {@code Map.copyOf(blocksThisEpoch)} or protocol hash; read {@link #frontier()},
   * {@link #currentEpoch()} and {@link #era()} for the tip instead).
   *
   * <p>The fold itself — validation, decoding, epoch ticks, reward computation — is exactly
   * {@link #apply(Block, List, List, RewardDeltaConsumer)}'s: same accepted blocks, same {@link
   * BoundaryResult}s, same withdrawals and transaction views, same frontier. What changes is only
   * provenance bookkeeping, and it is fail-closed:
   *
   * <ul>
   *   <li>Any retained rollback journal is cleared and the rollback floor advances to the applied
   *       tip, so a later {@link #rollbackTo} below the settled floor refuses cleanly.
   *   <li>No block fingerprint is stored, so a later live {@link #apply} redelivery of a settled
   *       tip is refused (it cannot prove byte-exactness); a settled redelivery of the settled
   *       tip is accepted by {@code (blockNo, point)} — without re-comparing validity flags,
   *       witness sets or the certified closure — and returns an empty outcome without refolding.
   *   <li>Transitioning from {@code applySettled} to live {@code apply} is seamless: the frontier,
   *       era and epoch the next live block must extend are exact.
   *   <li>A mid-fold failure halts the provider ({@link #settledFailed}, see {@link
   *       #ensureUsable}): without a per-block undo frame a partial settled fold cannot be rewound,
   *       so the failure is rethrown and every later call fails closed until the provider is
   *       restored from a checkpoint. Validation failures before the fold starts do not halt.
   * </ul>
   *
   * @param rewardConsumer as {@link #apply(Block, List, List, RewardDeltaConsumer)}: every
   *     boundary delta is streamed to it and the outcome's delta lists are empty. Streamed deltas
   *     are provisional until this call returns normally: a later failure in the same block means
   *     the consumer already saw deltas the fold never commits, and a retry resends them.
   */
  public SettledApplyResult applySettled(
      Block block,
      List<byte[]> transactionWitnessSets,
      List<BlockTransaction> certifiedClosure,
      RewardDeltaConsumer rewardConsumer) {
    FoldOutcome outcome =
        applyInternal(block, transactionWitnessSets, certifiedClosure, rewardConsumer, true);
    return new SettledApplyResult(
        outcome.appliedFrontier(),
        outcome.era(),
        outcome.currentEpoch(),
        outcome.boundaries(),
        outcome.withdrawals(),
        outcome.transactions());
  }

  /**
   * As {@link #applySettled(Block, List, List, RewardDeltaConsumer)} with the default sorted
   * reward-delta emission (no streaming).
   */
  public SettledApplyResult applySettled(
      Block block,
      List<byte[]> transactionWitnessSets,
      List<BlockTransaction> certifiedClosure) {
    return applySettled(block, transactionWitnessSets, certifiedClosure, null);
  }

  /**
   * The shared fold behind {@link #apply} and {@link #applySettled}: identical validation,
   * decoding and ledger effects in both postures. {@code settled} selects only the provenance
   * bookkeeping (fingerprint, undo journal, floor, result snapshot) described on {@link
   * #applySettled}.
   */
  private FoldOutcome applyInternal(
      Block block,
      List<byte[]> transactionWitnessSets,
      List<BlockTransaction> certifiedClosure,
      RewardDeltaConsumer rewardConsumer,
      boolean settled) {
    ensureUsable();
    Objects.requireNonNull(block, "block");
    List<BlockTransaction> stated = certifiedClosure == null ? null : List.copyOf(certifiedClosure);
    if (stated != null) {
      validateTransactionArms(block.protocolMajor(), stated);
    }
    List<byte[]> witnessSets = requireWitnessSets(block, transactionWitnessSets);
    if (!identity.equals(block.chain())) {
      throw new IllegalArgumentException(
          "block chain identity " + block.chain() + " does not match provider " + identity);
    }
    String blockEra = eraForProtocol(block.protocolMajor());
    if (blockEra != null && eraOrder(blockEra) < eraOrder(era)) {
      throw new IllegalArgumentException(
          "block protocol era " + blockEra + " precedes provider era " + era);
    }
    // The Dijkstra EPOCH order and withdrawal arithmetic are the W42 generation's, pinned at
    // construction. A provider pinned lower would fold every major-12 boundary with Conway's
    // order, silently: refuse the block before any state is touched.
    if ("DIJKSTRA".equals(blockEra) && !ledger.leiosPrototype().atLeast(LeiosPrototype.W42)) {
      throw new IllegalStateException(
          "a Dijkstra block needs the W42 generation, but this provider was built under "
              + ledger.leiosPrototype());
    }
    requireClosureStatement(block, blockEra, stated);
    // P1-2: settled backfill never proves a redelivery byte-exact (nothing downstream can roll it
    // back to), so the full-block CBOR re-encoding + SHA-256 is skipped for settled blocks. The
    // live path takes its fingerprint eagerly here; a block number already at the tip then
    // compares it below.
    byte[] fingerprint = settled ? null : blockFingerprint(block, witnessSets, stated);
    long currentBlockNo = frontier.blockNo().orElse(-1L);
    Point tip = frontier.point().orElse(null);
    if (block.blockNo() <= currentBlockNo) {
      if (block.blockNo() == currentBlockNo && tip != null && tip.equals(block.point())) {
        if (settled) {
          // Settled redeliveries replay from immutable storage, where (blockNo, point) already
          // identifies the delivery: no hash is spent re-proving it, and the validity flags,
          // witness sets and certified closure are not re-compared. The outcome is empty,
          // exactly as a live exact redelivery's, and nothing is refolded.
          return FoldOutcome.emptyAt(frontier, era, ledger.currentEpoch());
        }
        if (lastBlockFingerprint != null
            && MessageDigest.isEqual(lastBlockFingerprint, fingerprint)) {
          return FoldOutcome.emptyAt(frontier, era, ledger.currentEpoch());
        }
      }
      throw new IllegalArgumentException(
          "block "
              + block.blockNo()
              + " is not an exact redelivery of provider tip block "
              + currentBlockNo);
    }
    boolean droppedByronEbb =
        isDroppedByronEbbGap(block, blockEra, currentBlockNo, tip, ledger.currentEpoch(), era);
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
    if (block.blockNo() != expectedBlockNo && !droppedByronEbb) {
      throw new IllegalArgumentException(
          "non-contiguous block " + block.blockNo() + " after " + currentBlockNo);
    }
    if (ledger.currentEpoch() >= 0 && block.epoch() < ledger.currentEpoch()) {
      throw new IllegalArgumentException(
          "block epoch " + block.epoch() + " precedes accounting epoch " + ledger.currentEpoch());
    }

    List<DecodedEffects> closure =
        stated == null ? List.of() : decodeTransactions(block, stated, List.of());
    List<DecodedEffects> transactions =
        decodeTransactions(block, block.transactions(), witnessSets);
    // WB-11 (Astra N4): this judges the STAMP, not the era. Bean's own Conway blocks stamp
    // major 8 (the workbench shape), so when S8 wires this provider in, this test must read
    // the block's era (arm), not its stamped major — or bean's own blocks misroute here.
    if (block.protocolMajor() >= 2 && block.protocolMajor() <= 8 && preConwayState == null) {
      throw new IllegalStateException(
          "known pre-Conway replay requires exact genesis/update state");
    }
    Frontier appliedFrontier = Frontier.at(block.point(), block.blockNo());
    List<DecodedEffects> everyTransaction = new ArrayList<>(closure);
    everyTransaction.addAll(transactions);
    boolean redeemStashReturnedInTick = false;
    List<LedgerGovernanceProjection.ActionId> boundaryRemovedActions = new ArrayList<>();
    Map<String, long[]> boundaryPoolSplit = new HashMap<>();
    boolean returnsRedeemStash =
        preConwayState != null
            && blockEra != null
            && eraOrder(era) <= eraOrder("SHELLEY")
            && eraOrder(blockEra) >= eraOrder("ALLEGRA");
    Set<Transaction.Input> stashTouched =
        returnsRedeemStash && preConwayState.redeemStash() != null
            ? preConwayState.redeemStash()
            : Set.of();
    // P1-2: settled backfill cannot roll back (the floor advances to the tip below), so no
    // per-block LocalUndo is allocated: no touched/prior-output sets and no pre-Conway snapshot.
    LocalUndo before =
        settled ? null : snapshotLocal(appliedFrontier, everyTransaction, stashTouched);
    ledger.beginBlock(new LedgerPoint(block.point().slot(), block.point().hash()));
    try {
      if (preConwayState != null && block.protocolMajor() >= 0) {
        preConwayState.observeBlockEra(block.protocolMajor());
      }
      List<BoundaryResult> boundaryResults = new ArrayList<>();
      List<WithdrawalDelta> withdrawals = new ArrayList<>();
      List<LedgerTransactionProjection.TransactionView> transactionViews = new ArrayList<>();
      // WS92: a certified Endorser Block's closure belongs to the epoch of the parent state it is
      // applied onto: fold it BEFORE the boundary this block may open, so that boundary's SNAP
      // freezes its stake flow and fees (LedgerStateTracker.apply folds it first for the same
      // reason). Its views and withdrawals lead the result's, in fold order.
      foldTransactions(block, closure, 0, withdrawals, transactionViews);
      // P34: in a Shelley-based era a tick that is not to the next epoch changes nothing: no
      // boundary, no reward update, no protocol-parameter update, no era translation (NEWEPOCH,
      // `if eNo /= succ eNoL then pure src`, cardano-ledger a8202cd7f3
      // Shelley/Rules/NewEpoch.hs:155 and Conway/Rules/NewEpoch.hs:161;
      // cardano-ledger-conway-1.22.1.0 :158 and :165). The fold stays in its epoch, as the node's
      // ledger does. It used to cross one boundary per skipped epoch, the first of them already
      // in the block's era. A Byron fold keeps its own loop.
      boolean skipsAnEpoch =
          !"BYRON".equals(era)
              && ledger.currentEpoch() >= 0
              && block.epoch() > Math.addExact(ledger.currentEpoch(), 1L);
      while (!skipsAnEpoch && ledger.currentEpoch() >= 0 && ledger.currentEpoch() < block.epoch()) {
        long completedEpoch = ledger.currentEpoch();
        // T3: the parameters in force during the completed epoch are the prevPParams of the next
        // epoch, whose update rewards it (Shelley/Rules/Epoch.hs:182-183). Read before this
        // boundary changes them.
        int completedMajor =
            rewardPulser == null || rawProtocol == null ? -1 : protocolMajorOf(rawProtocol);
        // A copy: the tick below rotates nesBcur in place, while the EpochView built after it
        // still reports the completed epoch's counts.
        Map<String, Long> completedBlocks = ledger.blocksThisEpoch();
        Optional<Pots> completedPots = ledger.pots();
        Optional<com.zw3rk.bean.ledger.conway.PoolDistribution> distribution =
            ledger.poolDistributionForEpoch(completedEpoch);
        // P12: a boundary crossed while the fold is still in Byron pays no reward update. A Byron
        // ledger state has no pots, and the first Shelley state starts with `nesRu = SNothing`, an
        // empty treasury and the genesis reserves (cardano-ledger a8202cd7f3,
        // Shelley/API/ByronTranslation.hs:109, :137-148; NEWEPOCH applies an update only when one
        // exists, Shelley/Rules/NewEpoch.hs:158-164). `era` is the era of the block before this
        // one, so this covers every Byron boundary and the boundary into the first Shelley epoch.
        // HC18: an epoch whose last block (the tip this block extends) lies inside the randomness
        // stabilisation window never started its pulser upstream, and its boundary applies no
        // update (RewardsCalculator.rewardPulserStarted).
        RewardsCalculator.Result rewards =
            "BYRON".equals(era)
                ? null
                : rewardUpdate(completedEpoch, tip == null ? Long.MIN_VALUE : tip.slot());
        // DEBUG-EPOCHSTATE live assembly: fold this boundary's fresh likelihoods and spendable
        // pot into the NonMyopic histories (updateNonMyopic) before the tick rotates the
        // snapshots the next boundary reads.
        if (rewards != null) {
          advanceNonMyopicFold(nonMyopicFold, rewards);
        }
        if (rewards != null && boundaryReadout) {
          // RewardsCalculator.ATTRIBUTION_PROPERTY: split each pool's update into what is paid at
          // this boundary (a registered credential) and what applyRUpd sends to the treasury.
          // Registration does not change inside the tick, so this is the application's view.
          for (RewardsCalculator.Share share : rewards.shares()) {
            long[] split = boundaryPoolSplit.computeIfAbsent(share.poolId(), k -> new long[4]);
            int at = share.leader() ? 0 : 2;
            split[at] += share.amount();
            if (ledger.isRegistered(share.credential())) {
              split[at + 1] += share.amount();
            }
          }
        }
        // S6: per-key priors for the diff frame, captured where the boundary merges. In the
        // legacy copy mode the frame already holds the whole pre-image, so the prior puts are
        // no-ops; the inserted sets are still recorded so both modes restore identically.
        // P1-2: settled backfill keeps no undo frame (there is nothing to roll back to), so the
        // prior capture is skipped while the merge itself folds identically.
        if (!settled) {
          completedBlocks
              .keySet()
              .forEach(
                  pool ->
                      recordLifetimePrior(
                          before.lifetimeBlocks(),
                          before.lifetimeBlockInserted(),
                          pool,
                          lifetimeBlocks));
        }
        completedBlocks.forEach((pool, count) -> lifetimeBlocks.merge(pool, count, Long::sum));
        // The lifetime maps changed: drop their cached StateView snapshots (rebuilt lazily).
        cachedLifetimeBlocks = null;
        cachedLifetimePoolRewards = null;
        if (rewards != null) {
          if (!settled) {
            rewards
                .poolRewards()
                .keySet()
                .forEach(
                    pool ->
                        recordLifetimePrior(
                            before.lifetimePoolRewards(),
                            before.lifetimeRewardInserted(),
                            pool,
                            lifetimePoolRewards));
          }
          rewards
              .poolRewards()
              .forEach((pool, amount) -> lifetimePoolRewards.merge(pool, amount, Long::sum));
        }
        // The pre-Conway MIR rule of this boundary (none once the fold is in Conway; the
        // Babbage-to-Conway translation drops the epoch's MIR, Conway/Translation.hs).
        Runnable mirRule = null;
        if (preConwayState != null && !preConwayState.arrayIsConway()) {
          LedgerAccountingPreConwayState.BoundaryResult preConwayBoundary =
              preConwayState.atEpochBoundary(completedEpoch);
          if (preConwayBoundary.changed()) {
            setRawProtocol(preConwayState.currentArray());
            protocolComplete = preConwayBoundary.conwayReached();
            ledger.seedPoolDeposit(
                SnapshotLoader.protocolParamsFromArray(rawProtocol).poolDeposit());
            seedLedgerKeyDeposit();
            // The reward constants (rho, tau, a0, nOpt) and the decentralisation parameter of the
            // parameters just adopted are in force from the epoch entered: the update rewarding it
            // reads them as its prevPParams (Shelley/LedgerState/PulsingReward.hs:120).
            LOG.log(
                System.Logger.Level.INFO,
                "[accounting] boundary into "
                    + (completedEpoch + 1)
                    + ": pre-Conway parameters "
                    + (preConwayBoundary.winnerApplied() ? "updated" : "")
                    + (preConwayBoundary.hardForkApplied() ? " translated" : "")
                    + ", protocol major "
                    + protocolMajorOf(rawProtocol)
                    + ", d "
                    + preConwayState.decentralisation());
            ledger.stageRewardParamsWithDecentralisation(
                completedEpoch + 1,
                SnapshotLoader.rewardParamsFromArray(rawProtocol)
                    .withDecentralisation(preConwayState.decentralisation()));
          }
          LedgerAccountingPreConwayState.InstantaneousRewards ir =
              preConwayState.takeInstantaneousRewards();
          if (!preConwayBoundary.conwayReached() && !ir.isEmpty()) {
            mirRule =
                () ->
                    ledger.applyInstantaneousRewards(
                        ir.fromReserves(),
                        ir.fromTreasury(),
                        ir.deltaReserves(),
                        ir.deltaTreasury());
          }
          if (preConwayBoundary.conwayReached()) {
            // LED13-2: Conway stops resolving pointer-address stake (SnapShots.hs:649).
            ledger.setPointerStakeActive(false);
            governanceState = governanceState.activateGenesis(completedEpoch + 1L);
            govState = governanceState.govState();
            voteDelegation = governanceState.voteDelegation();
            relation = governanceState.relation();
          }
        }
        long completedTransactions = txThisEpoch;
        txThisEpoch = 0;
        // LED29-2: the EPOCH rule is the block's era's, not the prototype's alone. A W36+
        // fold crossing a Conway boundary must run Conway's order (SNAP before POOLREAP);
        // only a Dijkstra block takes the Dijkstra order (POOLREAP before SNAP).
        boolean dijkstraEpochRule =
            ledger.leiosPrototype().atLeast(LeiosPrototype.W42) && "DIJKSTRA".equals(blockEra);
        // M8: Dijkstra's EPOCH applies the enacted treasury withdrawals and returns the removed
        // actions' deposits BEFORE SNAP (Dijkstra/Rules/Epoch.hs:176-177, :191-214), so the tick
        // is handed what RATIFY decided and the mark it freezes includes the credits. This is what
        // LedgerStateTracker.advanceEpochTo does on its Dijkstra branch. Conway's order keeps its
        // effects after the tick (below, unchanged).
        LedgerAccountingGovernanceState.BoundaryPlan dijkstraPlan = null;
        if (dijkstraEpochRule && governanceState.supplementalAvailable()) {
          dijkstraPlan =
              governanceState.plan(
                  rawProtocol, completedEpoch + 1, completedPots.map(Pots::treasury).orElse(0L));
          ledger.tickEpoch(
              rewards, dijkstraPlan.withdrawalsByCredential(), dijkstraPlan.removedIds(), true);
        } else {
          // The Shelley-to-Allegra translation runs before the first Allegra NEWEPOCH (the
          // hard-fork combinator translates the state, then ticks it in the new era), so the MIR
          // rule of that boundary sees the returned coin in the reserves. After applyRUpd and
          // before MIR: the reward update's deltas commute with the return, and the update was
          // computed from the reserves before it, as the pulser was.
          Runnable afterRewardUpdate = mirRule;
          if (returnsRedeemStash
              && !"BYRON".equals(era)
              && completedEpoch + 1 == block.epoch()
              && !redeemStashReturnedInTick) {
            Runnable mir = mirRule;
            redeemStashReturnedInTick = true;
            afterRewardUpdate =
                () -> {
                  returnRedeemStashToReserves();
                  if (mir != null) {
                    mir.run();
                  }
                };
          }
          ledger.tickEpoch(rewards, Map.of(), List.of(), dijkstraEpochRule, afterRewardUpdate);
        }
        transferPendingTreasuryDonation();
        if (completedMajor >= 0) {
          rewardPulser = rewardPulser.nextEpoch(completedMajor);
        }
        List<RewardDelta> emitted =
            rewards == null
                ? List.of()
                : emitRewardDeltas(rewards.rewards(), rewardConsumer);
        // P1-2: with a streaming consumer the outcome's delta list is empty (zero-list
        // streaming), so the paid total is summed from the reward map itself — the same
        // multiset, and wrapping addition commutes, so the total is identical either way.
        // Without a consumer the emitted list already holds every delta: sum it instead of
        // walking the ~1M-entry map a second time.
        long rewardsPaid =
            rewards == null
                ? 0L
                : rewardConsumer != null
                    ? rewards.rewards().values().stream().mapToLong(Long::longValue).sum()
                    : emitted.stream().mapToLong(RewardDelta::amount).sum();
        EpochView completed =
            new EpochView(
                completedEpoch,
                completedPots
                    .map(value -> new PotsView(value.treasury(), value.reserves(), value.fees()))
                    .orElse(new PotsView(0L, 0L, 0L)),
                distribution
                    .map(com.zw3rk.bean.ledger.conway.PoolDistribution::totalActiveStake)
                    .orElse(0L),
                distribution.map(value -> value.pools().size()).orElse(0),
                rewardsPaid,
                distribution
                    .map(
                        value -> {
                          Map<String, Long> stakes = new LinkedHashMap<>();
                          value
                              .pools()
                              .forEach(
                                  pool ->
                                      stakes.put(HEX.formatHex(pool.poolId()), pool.totalStake()));
                          return Map.copyOf(stakes);
                        })
                    .orElse(Map.of()),
                completedBlocks,
                completedTransactions);
        if (rawProtocol == null) {
          throw new IllegalStateException(
              "cannot emit exact epoch history without protocol parameters");
        }
        List<LedgerGovernanceProjection.ActionId> enacted = List.of();
        List<LedgerGovernanceProjection.ActionId> expired = List.of();
        boolean installed = false;
        if (governanceState.supplementalAvailable()) {
          // P6: RATIFY is bounded by the treasury held through the completed epoch (upstream's
          // ensTreasury, frozen when the pulser was created), not by the pot after the tick and
          // the donation transfer above. Without pots the bound is 0 and a withdrawal stalls.
          LedgerAccountingGovernanceState.Boundary governanceBoundary =
              dijkstraPlan != null
                  ? governanceState.complete(dijkstraPlan, ledger, true)
                  : governanceState.enact(
                      ledger,
                      rawProtocol,
                      completedEpoch + 1,
                      true,
                      completedPots.map(Pots::treasury).orElse(0L));
          governanceState = governanceBoundary.state();
          govState = governanceState.govState();
          voteDelegation = governanceState.voteDelegation();
          relation = governanceState.relation();
          setRawProtocol(governanceBoundary.candidateProtocol());
          protocolComplete = true;
          ledger.seedPoolDeposit(SnapshotLoader.protocolParamsFromArray(rawProtocol).poolDeposit());
          seedLedgerKeyDeposit();
          // C24: the ledger half schedules each tabled action's deposit return from its own
          // govActionLifetime, and tracks no deposit at all while that is unseeded. A from-genesis
          // fold first learns the lifetime here, at the boundary that installs the Conway array;
          // every later boundary keeps it equal to the installed array's index 26, the same value
          // governanceState.apply stamps on the action (cardano-ledger a8202cd7f3,
          // Conway/Rules/Gov.hs:562-563: the expiry is read from the pparams in force). Not
          // journaled by the ledger: LocalUndo carries the prior value.
          ledger.seedGovActionLifetime(requireProtocolUInt(26, "govActionLifetime"));
          // L-RWPP: the enacted rho/tau/a0/nOpt, in force from the epoch just entered.
          ledger.stageRewardParams(
              completedEpoch + 1, SnapshotLoader.rewardParamsFromArray(rawProtocol));
          enacted =
              governanceBoundary.enacted().stream()
                  .map(LedgerAccountingProvider::neutralActionId)
                  .toList();
          expired =
              governanceBoundary.expired().stream()
                  .map(LedgerAccountingProvider::neutralActionId)
                  .toList();
          governanceBoundary.removed().stream()
              .map(LedgerAccountingProvider::neutralActionId)
              .forEach(boundaryRemovedActions::add);
          installed = true;
        }
        boundaryResults.add(
            new BoundaryResult(
                completedEpoch + 1,
                new ProtocolIdentity(
                    blockEra == null ? era : blockEra, protocolSha256(), protocolComplete),
                enacted,
                expired,
                installed,
                completed,
                emitted));
      }
      if ("BYRON".equals(era) && blockEra != null && !"BYRON".equals(blockEra)) {
        absorbByronFees();
      }
      if (returnsRedeemStash && !redeemStashReturnedInTick) {
        // A fold that enters Allegra (or later) straight from Byron: after the Byron fees.
        returnRedeemStashToReserves();
      }
      if (!boundaryResults.isEmpty() && boundaryReadout) {
        lastBoundaryState =
            captureBoundaryState(block, boundaryResults, boundaryRemovedActions, boundaryPoolSplit);
      }
      if (preConwayState != null) {
        // The tick to this block's slot: a genesis re-delegation whose slot has come signs from
        // here on (adoptGenesisDelegs, after NEWEPOCH; Shelley/Rules/Tick.hs:178-179 at
        // a8202cd7f3, :179-180 at cardano-ledger-conway-1.22.1.0).
        preConwayState.adoptGenesisDelegations(block.point().slot());
      }
      // T3: the first block of a Shelley-based epoch after its randomness stabilisation window
      // starts the reward pulser, which reads the accounts registered before that block's
      // transactions (Shelley/Rules/Rupd.hs:121-130, Tick.hs:275; LedgerAccountingRewardPulser).
      String foldEra = blockEra == null ? era : blockEra;
      if (rewardPulser != null
          && !"BYRON".equals(foldEra)
          && rewardPulser.startsBefore(ledger.currentEpoch(), block.point().slot())) {
        rewardPulser = rewardPulser.started(ledger.registeredStakeCredentials());
      }
      boolean poolBlockRecorded =
          block.issuerPoolId() != null && !isOverlaySlot(block);
      if (poolBlockRecorded) {
        ledger.recordBlock(HEX.formatHex(block.issuerPoolId()));
      }
      foldTransactions(block, transactions, closure.size(), withdrawals, transactionViews);
      ledger.commitBlock();

      if (settled) {
        // Settled backfill never rolls back: drop any retained live journal and pin the floor at
        // the tip, so a later rollbackTo below it refuses cleanly (see applySettled).
        localJournal.clear();
        rollbackFloor = appliedFrontier;
      } else {
        localJournal.addLast(before);
        while (localJournal.size() > configuration.maxRollbackDepth()) {
          rollbackFloor = localJournal.removeFirst().appliedFrontier();
        }
      }
      frontier = appliedFrontier;
      // No fingerprint is stored for a settled block (none was taken): a later live redelivery of
      // it is refused fail-closed, while a settled redelivery is tolerated by (blockNo, point).
      lastBlockFingerprint = fingerprint;
      if (blockEra != null) {
        era = blockEra;
      }
      // P1-2: the epoch block counts only move when this block made one (a pool block outside an
      // overlay slot) or rotated the epoch at a boundary; every other block — Byron, epoch-0, or
      // pool-less — keeps the cached StateView snapshot instead of copying ~3k pool entries.
      if (poolBlockRecorded || !boundaryResults.isEmpty()) {
        cachedBlocksThisEpoch = null;
      }
      return new FoldOutcome(
          appliedFrontier,
          era,
          ledger.currentEpoch(),
          boundaryResults,
          withdrawals,
          transactionViews);
    } catch (RuntimeException | Error failure) {
      if (settled) {
        // Without a per-block undo frame a partial settled fold cannot be rewound: latch the
        // halt first, so a failing ledger rewind still leaves the provider fail-closed (see
        // applySettled). The ledger core rewind is attempted next; the provider-level maps may
        // hold the partial fold, so nothing may read them again either way.
        settledFailed = true;
        try {
          ledger.rollbackTo(new LedgerPoint(block.point().slot(), block.point().hash()));
        } catch (RuntimeException | Error rollbackFailure) {
          failure.addSuppressed(rollbackFailure);
        }
        throw failure;
      }
      ledger.rollbackTo(new LedgerPoint(block.point().slot(), block.point().hash()));
      restoreLocal(before);
      throw failure;
    }
  }

  /**
   * Whether a failed settled fold halted this provider fail-closed (see {@link #settledFailed}).
   * The from-genesis fold checks this on a refusal to skip its final checkpoint and diagnostics,
   * which would otherwise throw instead of exiting 1.
   */
  public boolean isHalted() {
    return settledFailed;
  }

  /**
   * Fail-closed guard for a provider halted by a failed settled fold (see {@link #settledFailed}):
   * anything that would read or advance the possibly partial in-memory fold refuses instead. Every
   * public reader and writer calls this, except {@link #frontier()}, {@link #currentEpoch()} and
   * {@link #era()}, which a failure never assigns and so stay open as the halted tip's identity.
   */
  private void ensureUsable() {
    if (settledFailed) {
      throw new IllegalStateException(
          "provider halted after a failed settled apply; restore from a checkpoint");
    }
  }

  /**
   * Whether the incoming block has the one audited contiguity exception: the Byron EBB omitted by
   * the projection decoder.
   *
   * <p>A Byron epoch-boundary block is empty and shares a slot with its successor. The decoder
   * therefore omits the EBB to preserve a strictly increasing projection, leaving the provider to
   * observe annotated block {@code N} followed by {@code N+2}. The accounting wrapper has no
   * decoded EBB parent and therefore retains ordinary provenance by naming the current provider
   * frontier as the incoming block's parent. The block advances into exactly the next epoch and
   * retains its true point and block number. Every part of the Byron/number/epoch signature is
   * required; a same-epoch, larger, or non-Byron gap remains invalid.
   */
  private static boolean isDroppedByronEbbGap(
      Block block,
      String blockEra,
      long currentBlockNo,
      Point tip,
      long currentEpoch,
      String currentEra) {
    if (isAfterDroppedGenesisEbb(block, blockEra, currentBlockNo, tip, currentEra)) {
      return true;
    }
    return currentBlockNo >= 0
        && currentBlockNo <= Long.MAX_VALUE - 2
        && tip != null
        && "BYRON".equals(currentEra)
        && "BYRON".equals(blockEra)
        && (block.protocolMajor() == 0 || block.protocolMajor() == 1)
        && block.blockNo() == currentBlockNo + 2
        && currentEpoch >= 0
        && currentEpoch < Long.MAX_VALUE
        && block.epoch() == currentEpoch + 1;
  }

  /**
   * The first block of a chain that starts with a Byron genesis EBB: the EBB is block number 0, so
   * the first main block, the first one the projection decoder delivers, is block number 1 (an EBB
   * has the block number of its predecessor and the block after it one more, ouroboros-consensus
   * {@code 0ce94ef21} {@code
   * ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Block/EBB.hs}; mainnet's first
   * main block, slot 0, is block 1). Only at origin, only Byron, only block 1 of epoch 0.
   */
  private static boolean isAfterDroppedGenesisEbb(
      Block block, String blockEra, long currentBlockNo, Point tip, String currentEra) {
    return currentBlockNo == -1L
        && tip == null
        && "BYRON".equals(currentEra)
        && "BYRON".equals(blockEra)
        && (block.protocolMajor() == 0 || block.protocolMajor() == 1)
        && block.blockNo() == 1L
        && block.epoch() == 0L;
  }

  /**
   * Roll back every applied block strictly after {@code target}. Origin is an exact target. A
   * target older than the retained window fails closed rather than returning a partly rewound
   * state. Restored checkpoints carry no in-memory inverse closures, so their frontier is the
   * rollback floor until new blocks are applied.
   */
  public void rollbackTo(Frontier target) {
    Objects.requireNonNull(target, "target");
    ensureUsable();
    if (compareFrontierPosition(target, frontier) > 0) {
      throw new IllegalArgumentException(
          "rollback target " + target + " is after frontier " + frontier);
    }
    if (target.equals(frontier)) {
      return;
    }
    if (compareFrontierPosition(target, rollbackFloor) < 0) {
      throw new IllegalStateException(
          "rollback target " + target + " is older than rollback floor " + rollbackFloor);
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
   * S7 (X7, design §2.5): a capture of this provider's state at the retained point {@code target}.
   *
   * <p>Accounts and certificates answer lazily through the ledger core's {@link
   * LedgerState#lookupAt}/{@link LedgerState#certStateAt} first-touch priors, which are recorded in
   * every posture, so no typed priors are needed and {@link LedgerState#pinAt} is never called.
   * The LAP-local state (governance, vote delegation, committee, protocol parameters, treasury) is
   * captured eagerly as values: the whole-object priors of the first frame newer than the point,
   * or the live values when the point is the tip. The UTxO coin of an output is reconstructed
   * lazily from the live coin map overridden by the oldest prior in the frames newer than the
   * point (the C.8.5 rule); the sink-level {@code UtxoPin} that S8's {@code LapLiveLedger} holds is
   * not part of this provider view.
   *
   * <p>Empty means the point is not retained: the journal holds no frame applied at it (that
   * includes the tip once the journal is empty, e.g. right after a rollback to the floor), it is
   * after the tip, or it is off the folded chain. A view held while further blocks apply keeps
   * answering for its own point; once the point's priors have left the window, the lazy reads
   * fail closed with {@link StateUnavailable} (today's {@code historyPinStale} →
   * {@code STATE_UNAVAILABLE} rule).
   * The eager values never throw.
   *
   * <p>No behaviour change: this is not wired to any consumer (S8/S9 do that). The header
   * component is NOT part of this view (S5 owns X2+X3, which waits for U0's tick hook); {@link
   * PointView#frontier()} is the point-keyed seam it will look up.
   *
   * <p>The provider is single-writer and unsynchronized: call between applies (S8 takes the
   * adoption ordering lock, R2), never while another thread applies or rolls back. A view does
   * not pin the window: a concurrent apply or rollback can evict its point, and the next lazy
   * read then throws {@link StateUnavailable} instead of answering for another point.
   */
  public Optional<PointView> viewAt(Frontier target) {
    Objects.requireNonNull(target, "target");
    ensureUsable();
    if (!retains(target)) {
      return Optional.empty();
    }
    if (target.equals(frontier)) {
      return Optional.of(
          new CapturedView(
              target,
              govState,
              voteDelegation,
              governanceState,
              copy(rawProtocol),
              ledger.pots()));
    }
    for (LocalUndo frame : localJournal) {
      if (compareFrontierPosition(frame.appliedFrontier(), target) > 0) {
        return Optional.of(
            new CapturedView(
                target,
                frame.govState(),
                frame.voteDelegation(),
                frame.governanceState(),
                frame.rawProtocol(),
                frame.pots()));
      }
    }
    // The gate above accepted the point but no frame is newer than it and it is not the tip:
    // the journal is not the contiguous chain this method assumes. Fail closed, change nothing.
    return Optional.empty();
  }

  /**
   * Whether {@code target} names state this provider still retains: an applied point of a
   * retained frame, and the ledger core agrees ({@link LedgerState#retainsExactly}). The tip
   * qualifies exactly when its frame is still journalled; after a rollback to the floor the
   * journal is empty and even the tip reads empty. A pre-image parent below the oldest retained
   * applied point reads empty even though the oldest frame's whole-object priors describe it,
   * because the accounts and certificates at that point need the point's own ledger entry, which
   * has left the window.
   *
   * <p>Expected difference from S3 for S8's D comparison: S3's {@code TrackerLiveLedger.viewAt}
   * accepts any journal anchor through {@code retainsExactly}, not only a snapshot seed with no
   * frames folded yet but also the floor the anchor moves to on eviction while frames still exist
   * ({@code LedgerState} anchor advance on evict). It answers such a point from the tracker's
   * live state, while this view returns empty there, since a provider with no frame applied at
   * the point has no priors to answer from and its lazy reads would fail closed anyway. Note for
   * S8: at that eviction-moved floor, S3's lazy reads would fail too, because {@code lookupAt}
   * rejects an anchor that eviction moved.
   */
  private boolean retains(Frontier target) {
    boolean framed = false;
    for (LocalUndo frame : localJournal) {
      if (target.equals(frame.appliedFrontier())) {
        framed = true;
        break;
      }
    }
    return framed && ledger.retainsExactly(ledgerPointOf(target));
  }

  /** Maps a retained provider frontier to the ledger-core point its history is keyed by. */
  private static LedgerPoint ledgerPointOf(Frontier target) {
    return target
        .point()
        .map(point -> new LedgerPoint(point.slot(), point.hash()))
        .orElseGet(() -> new LedgerPoint(-1L, new byte[0]));
  }

  /**
   * S7 (X7): the provider-level point-in-time read surface. Accounts, certificates and UTxO coins
   * read lazily at {@link #frontier()}; governance, vote delegation, committee, protocol parameters
   * and treasury are the values captured by {@link #viewAt}. Not wired to any consumer in S7.
   *
   * <p><b>Confinement.</b> A view is bound to the single writer that captured it: call the lazy
   * reads on the same thread between that writer's applies (S8 takes the adoption ordering lock,
   * R2). The lazy reads walk the journal and the live coin map without taking a lock, so a
   * concurrent apply or rollback can only surface as {@link StateUnavailable} (the retention
   * re-check), never as another point's data — but S9's MONITOR worker must still take S8's lock
   * for each lazy read rather than reading a held view from another thread bare.
   */
  public interface PointView {
    /** The retained point this view answers for; the point key S5's header lookup will take. */
    Frontier frontier();

    /**
     * The requested reward accounts at this point, via first-touch priors. The balances and
     * membership are the point's; {@code version()} is the provider's live accounts version, not
     * the point's (the counter is never journalled). Throws {@link StateUnavailable} once the
     * point has left the window.
     */
    RewardAccountView.Accounts accounts(Collection<Credential> credentials);

    /**
     * The validation-relevant certificate state at this point, via first-touch priors. Throws
     * {@link StateUnavailable} once the point has left the window.
     */
    CertState certState(Collection<Credential> credentials, Collection<String> poolIds);

    /** The governance proposals, votes and committee state captured at this point. */
    GovState govState();

    /** The DRep delegation captured at this point. */
    VoteDelegationState voteDelegation();

    /** The constitutional committee captured at this point, absent when unwired. */
    Optional<CommitteeView> committee();

    /**
     * The raw protocol-parameter bytes in force at this point (the {@link #protocol()} view's
     * source), copied at capture; empty when the provider holds none.
     */
    Optional<byte[]> protocolParams();

    /** The treasury captured at this point; empty when the ledger holds no pots. */
    OptionalLong treasury();

    /**
     * The lovelace of a UTxO output at this point: the live coin overridden by the oldest prior in
     * the frames newer than the point (C.8.5). Empty means the output did not exist at this point.
     * Throws {@link StateUnavailable} once the point has left the window.
     */
    OptionalLong utxoCoinAt(Transaction.Input input);
  }

  /**
   * A view's point has left the retained window. Maps to {@code
   * AnchoredBranchLedger.Outcome.STATE_UNAVAILABLE} when S9 wires the branch gate to this view.
   */
  public static final class StateUnavailable extends RuntimeException {
    private static final long serialVersionUID = 1L;

    public StateUnavailable(String message) {
      super(message);
    }
  }

  /**
   * The {@link PointView} capture: LAP-local state as eager values, accounts, certificates and
   * UTxO coins as lazy first-touch reads that re-check retention on every call, so a view held
   * across applies keeps answering for its own point and fails closed after eviction.
   */
  private final class CapturedView implements PointView {
    private final Frontier point;
    private final GovState govState;
    private final VoteDelegationState voteDelegation;
    private final LedgerAccountingGovernanceState governanceState;
    private final byte[] rawProtocol;
    private final Optional<Pots> pots;

    private CapturedView(
        Frontier point,
        GovState govState,
        VoteDelegationState voteDelegation,
        LedgerAccountingGovernanceState governanceState,
        byte[] rawProtocol,
        Optional<Pots> pots) {
      this.point = point;
      this.govState = govState;
      this.voteDelegation = voteDelegation;
      this.governanceState = governanceState;
      this.rawProtocol = rawProtocol;
      this.pots = pots;
    }

    @Override
    public Frontier frontier() {
      return point;
    }

    @Override
    public RewardAccountView.Accounts accounts(Collection<Credential> credentials) {
      Objects.requireNonNull(credentials, "credentials");
      requireRetained();
      return ledger
          .lookupAt(ledgerPointOf(point), credentials)
          .orElseThrow(() -> new StateUnavailable("no retained account state for " + point));
    }

    @Override
    public CertState certState(Collection<Credential> credentials, Collection<String> poolIds) {
      Objects.requireNonNull(credentials, "credentials");
      Objects.requireNonNull(poolIds, "poolIds");
      requireRetained();
      return ledger
          .certStateAt(ledgerPointOf(point), credentials, poolIds)
          .orElseThrow(() -> new StateUnavailable("no retained certificate state for " + point));
    }

    @Override
    public GovState govState() {
      return govState;
    }

    @Override
    public VoteDelegationState voteDelegation() {
      return voteDelegation;
    }

    @Override
    public Optional<CommitteeView> committee() {
      return governanceState.committee();
    }

    @Override
    public Optional<byte[]> protocolParams() {
      return rawProtocol == null ? Optional.empty() : Optional.of(copy(rawProtocol));
    }

    @Override
    public OptionalLong treasury() {
      return pots.isPresent() ? OptionalLong.of(pots.get().treasury()) : OptionalLong.empty();
    }

    @Override
    public OptionalLong utxoCoinAt(Transaction.Input input) {
      Objects.requireNonNull(input, "input");
      requireRetained();
      boolean touched = false;
      boolean present = false;
      long coin = 0L;
      var frames = localJournal.descendingIterator();
      while (frames.hasNext()) {
        LocalUndo frame = frames.next();
        if (compareFrontierPosition(frame.appliedFrontier(), point) <= 0) {
          break;
        }
        if (frame.absentOutputCoins().contains(input)) {
          touched = true;
          present = false;
        } else {
          Long prior = frame.priorOutputCoins().get(input);
          if (prior != null) {
            touched = true;
            present = true;
            coin = prior;
          }
        }
      }
      if (touched) {
        return present ? OptionalLong.of(coin) : OptionalLong.empty();
      }
      Long live = liveOutputCoins.get(input);
      return live == null ? OptionalLong.empty() : OptionalLong.of(live);
    }

    private void requireRetained() {
      if (!retains(point)) {
        throw new StateUnavailable("point " + point + " left the retained window");
      }
    }
  }

  /**
   * TEST-ONLY (S6): per-frame size of the retained {@code LocalUndo} journal, oldest first. Entry
   * counts are exact; {@code codecBytes} is the exact checkpoint-encoding size of the five
   * per-block frame components (lifetime block priors, lifetime reward priors, protocol bytes,
   * fingerprint, touched output coins), which dominates the frame. The small inserted sets are not
   * encoded.
   */
  record FrameStats(
      int lifetimeBlockEntries,
      int lifetimeRewardEntries,
      int outputCoinEntries,
      long codecBytes) {}

  /** TEST-ONLY (S6): snapshot of the retained journal's per-frame sizes. Test code only. */
  List<FrameStats> frameStatsForTestOnly() {
    List<FrameStats> stats = new ArrayList<>(localJournal.size());
    for (LocalUndo undo : localJournal) {
      CborWriter writer = new CborWriter();
      LedgerAccountingProviderCheckpointCodec.writeStringLongMap(writer, undo.lifetimeBlocks());
      LedgerAccountingProviderCheckpointCodec.writeStringLongMap(
          writer, undo.lifetimePoolRewards());
      LedgerAccountingProviderCheckpointCodec.writeOptionalBytes(writer, undo.rawProtocol());
      LedgerAccountingProviderCheckpointCodec.writeOptionalBytes(
          writer, undo.lastBlockFingerprint());
      LedgerAccountingProviderCheckpointCodec.writeInputLongMap(writer, undo.priorOutputCoins());
      long codecBytes = writer.toByteArray().length;
      stats.add(
          new FrameStats(
              undo.lifetimeBlocks().size() + undo.lifetimeBlockInserted().size(),
              undo.lifetimePoolRewards().size() + undo.lifetimeRewardInserted().size(),
              undo.priorOutputCoins().size() + undo.absentOutputCoins().size(),
              codecBytes));
    }
    return List.copyOf(stats);
  }

  /**
   * A deterministic, versioned, identity-bound checkpoint with an accidental-corruption checksum.
   * The checksum is not an authenticity boundary.
   */
  public byte[] checkpoint() {
    // The wrap is over the sections directly: no concatenated payload array, one pre-sized writer
    // and one hash pass. Bit-for-bit identical to wrapping the concatenation (see wrapSections).
    return LedgerAccountingCheckpointCodec.wrapSections(checkpointSections());
  }

  /**
   * Write the checkpoint of {@link #checkpoint()} to {@code out}, byte for byte the same, in O(1)
   * Java heap: every section — the ledger state with its mark/set/go stake snapshots, rewards and
   * delegations, the per-credential stake, the per-output stake index, the live output coins —
   * streams through a 64 KiB buffer instead of materializing a contiguous multi-hundred-megabyte
   * {@code byte[]}. A first pass over a discarding stream measures the payload and hashes it; the
   * second streams the bytes. The caller's stream is flushed, never closed. The provider must be
   * quiescent across the call, as for {@link #checkpoint()}.
   */
  public void checkpointTo(java.io.OutputStream out) throws IOException {
    Objects.requireNonNull(out, "out");
    LedgerAccountingCheckpointCodec.writeTo(out, streamingPayload());
  }

  /**
   * Write the checkpoint of {@link #checkpoint()} to {@code file}, byte for byte the same, in O(1)
   * Java heap (see {@link #checkpointTo(java.io.OutputStream)}): the payload streams straight into
   * a sibling temporary file, which is forced to disk and moved into place atomically, so a
   * checkpoint past the size of a Java array can be written. {@link #restoreFrom(ChainIdentity,
   * Path)} (and {@link #restore(ChainIdentity, Path)}) read it back.
   */
  public void checkpointTo(Path file) throws IOException {
    Objects.requireNonNull(file, "file");
    LedgerAccountingCheckpointCodec.writeTo(file, streamingPayload());
  }

  /**
   * As {@link #restore(ChainIdentity, Path)}: restore a provider checkpoint from {@code file}
   * without ever holding it whole — the file is mapped read-only and the SHA-256 is verified in
   * chunks, so restoring a multi-hundred-megabyte mainnet checkpoint never allocates a giant
   * {@code byte[]} via {@code Files.readAllBytes()}. The same identity, version, ordering and
   * hash checks apply.
   */
  public static LedgerAccountingProvider restoreFrom(ChainIdentity expectedIdentity, Path checkpoint)
      throws IOException {
    return restore(expectedIdentity, checkpoint);
  }

  /**
   * The checkpoint payload's inputs, captured once so the measure and write passes of {@link
   * #checkpointTo} encode identical bytes. Maps are the live views (never copied whole); the
   * second pass re-hashes and fails closed if the provider was mutated mid-write.
   */
  private record CheckpointData(
      LedgerState.Snapshot snapshot,
      Map<Credential, Long> credentialStake,
      Map<Transaction.Input, IncrementalStake.StakeRef> stakeIndex,
      Map<Addresses.StakePointer, Long> pointerStake,
      Map<Transaction.Input, IncrementalStake.PointerStakeRef> pointerIndex,
      byte[] governanceBytes,
      byte[] preConwayBytes,
      byte[] pulserBytes,
      byte[] rawProtocol,
      byte[] lastBlockFingerprint,
      byte[] genesisSeedCheckpoint,
      String era,
      long txThisEpoch,
      Map<String, Long> lifetimeBlocks,
      Map<String, Long> lifetimePoolRewards,
      Map<Transaction.Input, Long> liveOutputCoins,
      long pendingTreasuryDonation,
      boolean protocolComplete,
      Frontier frontier,
      Frontier rollbackFloor) {}

  /** Capture, encode the small sub-states of, and validate this provider's checkpoint payload. */
  private CheckpointData captureCheckpointData() {
    ensureUsable();
    byte[] governanceBytes = governanceState.encode();
    byte[] preConwayBytes = preConwayState == null ? null : preConwayState.encode();
    byte[] pulserBytes = rewardPulser == null ? null : rewardPulser.encode();
    CheckpointData data =
        new CheckpointData(
            ledger.snapshot(),
            ledger.incrementalStakeByCredential(),
            ledger.incrementalStakeIndex(),
            ledger.incrementalStakeByPointer(),
            ledger.incrementalStakePointerIndex(),
            governanceBytes,
            preConwayBytes,
            pulserBytes,
            rawProtocol,
            lastBlockFingerprint,
            genesisSeedCheckpoint,
            era,
            txThisEpoch,
            lifetimeBlocks,
            lifetimePoolRewards,
            liveOutputCoins,
            pendingTreasuryDonation,
            protocolComplete,
            frontier,
            rollbackFloor);
    if (eraOrder(data.era()) < eraOrder("CONWAY") && preConwayState == null) {
      throw new IllegalStateException(
          "cannot checkpoint pre-Conway accounting without exact pre-Conway update state");
    }
    LedgerAccountingCheckpointCodec.validateFrontier(data.frontier(), data.lastBlockFingerprint());
    if (compareFrontierPosition(data.rollbackFloor(), data.frontier()) > 0) {
      throw new IllegalStateException("provider rollback floor is after its frontier");
    }
    LedgerAccountingCheckpointCodec.validateLiveStake(
        data.credentialStake(),
        data.stakeIndex(),
        data.pointerStake(),
        data.pointerIndex(),
        data.liveOutputCoins());
    return data;
  }

  /**
   * The {@link #checkpoint()} payload as a re-runnable streaming encoder: the captured data plus
   * the ledger snapshot's measured length, so both passes agree on every byte-string head.
   */
  private LedgerAccountingCheckpointCodec.PayloadEncoder streamingPayload() {
    CheckpointData data = captureCheckpointData();
    long snapshotLength =
        LedgerStateCheckpointCodec.encodeTo(
            data.snapshot(),
            java.io.OutputStream.nullOutputStream(),
            LedgerAccountingCheckpointCodec.STREAM_BUFFER_BYTES);
    return payloadBytes -> writeCheckpointPayload(payloadBytes, data, snapshotLength);
  }

  /**
   * Encode the checkpoint payload — the exact field sequence of {@link #checkpointSections}, hence
   * bit-for-bit the same bytes — to {@code payloadBytes} through a 64 KiB streaming writer. Large
   * embedded byte strings (the ledger snapshot above all) cross as head-then-chunks, never as one
   * array held by the writer.
   */
  private void writeCheckpointPayload(
      java.io.OutputStream payloadBytes, CheckpointData data, long snapshotLength)
      throws IOException {
    CborWriter writer =
        CborWriter.streaming(payloadBytes, LedgerAccountingCheckpointCodec.STREAM_BUFFER_BYTES);
    writer.writeArrayHeader(CHECKPOINT_PAYLOAD_ARITY);
    LedgerAccountingProviderCheckpointCodec.writeIdentity(writer, identity);
    writer.writeText(data.era());
    LedgerAccountingProviderCheckpointCodec.writeConfiguration(writer, configuration);
    LedgerAccountingProviderCheckpointCodec.writeFrontier(writer, data.frontier());
    writer.writeUInt(data.txThisEpoch());
    LedgerAccountingProviderCheckpointCodec.writeStringLongMap(writer, data.lifetimeBlocks());
    LedgerAccountingProviderCheckpointCodec.writeStringLongMap(writer, data.lifetimePoolRewards());
    LedgerAccountingProviderCheckpointCodec.writeOptionalBytes(writer, data.rawProtocol());
    writer.writeBool(data.protocolComplete());
    LedgerAccountingProviderCheckpointCodec.writeRelation(writer, relation);
    writer.writeByteStringHeader(snapshotLength);
    writer.flush();
    LedgerStateCheckpointCodec.encodeTo(
        data.snapshot(), payloadBytes, LedgerAccountingCheckpointCodec.STREAM_BUFFER_BYTES);
    LedgerAccountingProviderCheckpointCodec.writeCredentialLongMap(writer, data.credentialStake());
    LedgerAccountingProviderCheckpointCodec.writeLiveIndex(
        writer, data.stakeIndex(), data.pointerStake(), data.pointerIndex());
    LedgerAccountingProviderCheckpointCodec.writeInputLongMap(writer, data.liveOutputCoins());
    writer.writeUInt(data.pendingTreasuryDonation());
    LedgerAccountingProviderCheckpointCodec.writeOptionalBytes(
        writer, data.lastBlockFingerprint());
    writeEmbeddedBytes(writer, payloadBytes, data.governanceBytes());
    // The in-memory rollback journal is intentionally not serialized. A restored provider can
    // therefore roll back no farther than the checkpoint frontier, regardless of the live
    // instance's retained rollback window.
    LedgerAccountingProviderCheckpointCodec.writeFrontier(writer, data.frontier());
    LedgerAccountingProviderCheckpointCodec.writeOptionalBytes(writer, data.preConwayBytes());
    LedgerAccountingProviderCheckpointCodec.writeOptionalBytes(
        writer, data.genesisSeedCheckpoint());
    LedgerAccountingProviderCheckpointCodec.writeOptionalBytes(writer, data.pulserBytes());
    writer.flush();
  }

  /** Append {@code bytes} (non-null) as one byte string, in chunks, never held whole. */
  private static void writeEmbeddedBytes(
      CborWriter writer, java.io.OutputStream raw, byte[] bytes) throws IOException {
    writer.writeByteStringHeader(bytes.length);
    writer.flush();
    LedgerAccountingCheckpointCodec.writeChunked(raw, bytes);
  }

  /**
   * An initial {@link CborWriter} capacity for {@code estimate} payload bytes: the estimate
   * itself, so a full section lands in one allocation instead of doubling up from the 64-byte
   * default (hundreds of megabytes of repeated copies on a mainnet checkpoint). Estimates come
   * from the provider's own in-memory maps — trusted local sizes, never wire-declared counts
   * (ZD136) — and only size the buffer; the encoded bytes are identical either way.
   */
  private static int writerCapacity(long estimate) {
    return (int) Math.min(Integer.MAX_VALUE - 8, Math.max(16L, estimate));
  }

  /** Upper bound for one {@code writeStringLongMap} pool map (56-hex pool ids, uint counts). */
  private static long stringLongMapEstimate(Map<String, Long> values) {
    return 16L + (long) values.size() * 80L;
  }

  /** Upper bound for the per-credential stake map (credential tag + 28-byte hash, uint). */
  private static long credentialLongMapEstimate(Map<Credential, Long> values) {
    return 16L + (long) values.size() * 56L;
  }

  /**
   * Upper bound for the live-stake index section (input key plus stake ref per entry; pointer
   * stake only when present).
   */
  private static long liveIndexEstimate(
      Map<Transaction.Input, IncrementalStake.StakeRef> values,
      Map<Addresses.StakePointer, Long> byPointer,
      Map<Transaction.Input, IncrementalStake.PointerStakeRef> pointerIndex) {
    return 32L
        + (long) values.size() * 96L
        + (long) byPointer.size() * 32L
        + (long) pointerIndex.size() * 96L;
  }

  /** Upper bound for the all-output coin index (input key plus coin per entry). */
  private static long inputLongMapEstimate(Map<Transaction.Input, Long> values) {
    return 16L + (long) values.size() * 64L;
  }

  private static long optionalBytesLength(byte[] value) {
    return value == null ? 0L : (long) value.length;
  }

  /** The checkpoint payload, as the consecutive sections of its CBOR array. */
  private List<byte[]> checkpointSections() {
    ensureUsable();
    List<byte[]> sections = new ArrayList<>();
    // The sub-encodings are produced before their writer is sized, so each writer starts at (an
    // upper bound of) its final size. Pure encodings of the same state — no byte changes.
    byte[] ledgerSnapshot = LedgerStateCheckpointCodec.encode(ledger.snapshot());
    byte[] governanceBytes = governanceState.encode();
    byte[] preConwayBytes = preConwayState == null ? null : preConwayState.encode();
    byte[] pulserBytes = rewardPulser == null ? null : rewardPulser.encode();
    Map<Credential, Long> credentialStake = ledger.incrementalStakeByCredential();
    Map<Transaction.Input, IncrementalStake.StakeRef> stakeIndex = ledger.incrementalStakeIndex();
    Map<Addresses.StakePointer, Long> pointerStake = ledger.incrementalStakeByPointer();
    Map<Transaction.Input, IncrementalStake.PointerStakeRef> pointerIndex =
        ledger.incrementalStakePointerIndex();
    CborWriter payload =
        new CborWriter(
            writerCapacity(
                2048L
                    + ledgerSnapshot.length
                    + optionalBytesLength(rawProtocol)
                    + stringLongMapEstimate(lifetimeBlocks)
                    + stringLongMapEstimate(lifetimePoolRewards)));
    payload.writeArrayHeader(CHECKPOINT_PAYLOAD_ARITY);
    LedgerAccountingProviderCheckpointCodec.writeIdentity(payload, identity);
    payload.writeText(era);
    LedgerAccountingProviderCheckpointCodec.writeConfiguration(payload, configuration);
    LedgerAccountingProviderCheckpointCodec.writeFrontier(payload, frontier);
    payload.writeUInt(txThisEpoch);
    LedgerAccountingProviderCheckpointCodec.writeStringLongMap(payload, lifetimeBlocks);
    LedgerAccountingProviderCheckpointCodec.writeStringLongMap(payload, lifetimePoolRewards);
    LedgerAccountingProviderCheckpointCodec.writeOptionalBytes(payload, rawProtocol);
    payload.writeBool(protocolComplete);
    LedgerAccountingProviderCheckpointCodec.writeRelation(payload, relation);
    payload.writeBytes(ledgerSnapshot);
    sections.add(payload.toByteArray());
    payload = new CborWriter(writerCapacity(credentialLongMapEstimate(credentialStake)));
    LedgerAccountingProviderCheckpointCodec.writeCredentialLongMap(payload, credentialStake);
    sections.add(payload.toByteArray());
    payload =
        new CborWriter(writerCapacity(liveIndexEstimate(stakeIndex, pointerStake, pointerIndex)));
    LedgerAccountingProviderCheckpointCodec.writeLiveIndex(
        payload, stakeIndex, pointerStake, pointerIndex);
    sections.add(payload.toByteArray());
    payload = new CborWriter(writerCapacity(inputLongMapEstimate(liveOutputCoins)));
    LedgerAccountingProviderCheckpointCodec.writeInputLongMap(payload, liveOutputCoins);
    sections.add(payload.toByteArray());
    payload =
        new CborWriter(
            writerCapacity(
                512L
                    + governanceBytes.length
                    + optionalBytesLength(preConwayBytes)
                    + optionalBytesLength(genesisSeedCheckpoint)
                    + optionalBytesLength(pulserBytes)
                    + optionalBytesLength(lastBlockFingerprint)));
    payload.writeUInt(pendingTreasuryDonation);
    LedgerAccountingProviderCheckpointCodec.writeOptionalBytes(payload, lastBlockFingerprint);
    payload.writeBytes(governanceBytes);
    // The in-memory rollback journal is intentionally not serialized. A restored provider can
    // therefore roll back no farther than the checkpoint frontier, regardless of the live
    // instance's retained rollback window.
    LedgerAccountingProviderCheckpointCodec.writeFrontier(payload, frontier);
    if (eraOrder(era) < eraOrder("CONWAY") && preConwayState == null) {
      throw new IllegalStateException(
          "cannot checkpoint pre-Conway accounting without exact pre-Conway update state");
    }
    LedgerAccountingProviderCheckpointCodec.writeOptionalBytes(payload, preConwayBytes);
    LedgerAccountingProviderCheckpointCodec.writeOptionalBytes(payload, genesisSeedCheckpoint);
    LedgerAccountingProviderCheckpointCodec.writeOptionalBytes(payload, pulserBytes);
    sections.add(payload.toByteArray());
    LedgerAccountingCheckpointCodec.validateFrontier(frontier, lastBlockFingerprint);
    if (compareFrontierPosition(rollbackFloor, frontier) > 0) {
      throw new IllegalStateException("provider rollback floor is after its frontier");
    }
    LedgerAccountingCheckpointCodec.validateLiveStake(
        credentialStake, stakeIndex, pointerStake, pointerIndex, liveOutputCoins);
    return sections;
  }

  /** Current immutable provider state and provenance. */
  public StateView state() {
    ensureUsable();
    Optional<PotsView> pots =
        ledger.pots().map(value -> new PotsView(value.treasury(), value.reserves(), value.fees()));
    Optional<ProtocolIdentity> protocol =
        rawProtocol == null
            ? Optional.empty()
            : Optional.of(new ProtocolIdentity(era, protocolSha256(), protocolComplete));
    // The three pool maps are cached immutable snapshots: the lifetime maps only change at epoch
    // boundaries and the epoch's block counts only at most once per applied block, so repeated
    // reads between mutations share one instance. StateView's compact constructor Map.copyOfs an
    // already-immutable map as an O(1) no-op — no 3k-5k copy per block anymore.
    Map<String, Long> blocksView = cachedBlocksThisEpoch;
    if (blocksView == null) {
      blocksView = Map.copyOf(ledger.blocksThisEpochView());
      cachedBlocksThisEpoch = blocksView;
    }
    Map<String, Long> lifetimeView = cachedLifetimeBlocks;
    if (lifetimeView == null) {
      lifetimeView = Map.copyOf(lifetimeBlocks);
      cachedLifetimeBlocks = lifetimeView;
    }
    Map<String, Long> rewardsView = cachedLifetimePoolRewards;
    if (rewardsView == null) {
      rewardsView = Map.copyOf(lifetimePoolRewards);
      cachedLifetimePoolRewards = rewardsView;
    }
    return new StateView(
        identity,
        era,
        frontier,
        ledger.currentEpoch(),
        txThisEpoch,
        blocksView,
        lifetimeView,
        rewardsView,
        pots,
        ledger.circulation(configuration.maxLovelaceSupply()),
        protocol,
        Optional.of(pendingTreasuryDonation));
  }

  /**
   * The current frontier (tip), without copying any pool map. Backfill/indexer loops that poll the
   * tip once per block should read this instead of {@link #state()} when they need nothing else.
   */
  public Frontier frontier() {
    return frontier;
  }

  /**
   * The current accounting epoch, without copying any pool map. See {@link #frontier()}.
   */
  public long currentEpoch() {
    return ledger.currentEpoch();
  }

  /**
   * The era of the last applied block, without copying any pool map. See {@link #frontier()}.
   */
  public String era() {
    return era;
  }

  /** Immutable accounting data for one staking credential. */
  public AccountView account(LedgerStateEventProjection.Credential credential) {
    ensureUsable();
    Credential internal = internalCredential(credential);
    return new AccountView(
        credential,
        ledger.isRegistered(internal),
        ledger.utxoStakeOf(internal),
        ledger.rewardBalanceOf(internal));
  }

  /** Immutable pool distribution for {@code epoch}, when that snapshot is available. */
  public Optional<PoolDistributionView> poolDistribution(long epoch) {
    ensureUsable();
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
    ensureUsable();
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
            new ProtocolIdentity(era, protocolSha256(), protocolComplete),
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
            protocolComplete ? params.govActionDeposit() : null,
            optimalPoolCount()));
  }

  /**
   * Current live and set-snapshot accounting for one registered pool. Reads the live {@link
   * LedgerState} in place — the params lookup, the delegation scan and the set-snapshot row are
   * all O(1) or single-pass over live maps, never a {@link LedgerState#snapshot()} bulk copy.
   */
  public Optional<CurrentPoolView> currentPool(byte[] poolId) {
    ensureUsable();
    Objects.requireNonNull(poolId, "poolId");
    if (poolId.length != 28) {
      throw new IllegalArgumentException("poolId must be 28 bytes");
    }
    String poolHex = HEX.formatHex(poolId);
    // O(1) live lookup with the same current-then-frozen fallback the snapshot copy served.
    Optional<com.zw3rk.bean.ledger.conway.PoolParameters> paramsOpt =
        ledger.currentPoolParametersOf(poolHex);
    if (paramsOpt.isEmpty()) {
      return Optional.empty();
    }
    com.zw3rk.bean.ledger.conway.PoolParameters params = paramsOpt.orElseThrow();
    long delegated = 0L;
    long ownerDelegated = 0L;
    Set<Credential> owners = Set.copyOf(params.owners());
    // The live delegation map is scanned in place: no LedgerState.snapshot() copy. Byte-wise
    // comparison answers exactly the hex comparison it replaces (both sides are fixed 28-byte
    // hashes), without allocating a hex string per delegator.
    for (Map.Entry<Credential, byte[]> entry : ledger.delegationsView().entrySet()) {
      byte[] delegatedPool = entry.getValue();
      Credential credential = entry.getKey();
      if (delegatedPool == null || credential == null) {
        // No live writer stores a null pool or credential (the map is a ConcurrentHashMap once
        // the fold starts); skipped the way the snapshot's copies could never match either.
        continue;
      }
      if (!Arrays.equals(poolId, delegatedPool)) {
        continue;
      }
      long stake = Math.addExact(ledger.utxoStakeOf(credential), ledger.rewardBalanceOf(credential));
      delegated = Math.addExact(delegated, stake);
      if (owners.contains(credential)) {
        ownerDelegated = Math.addExact(ownerDelegated, stake);
      }
    }
    OptionalLong setStake = ledger.setSnapshotStakeByPoolOf(poolHex);
    return Optional.of(
        new CurrentPoolView(poolId, delegated, ownerDelegated, setStake, optimalPoolCount()));
  }

  /**
   * Current live and set-snapshot accounting for every registered pool, in a single O(P + D)
   * pass over the live {@link LedgerState} (P pools, D delegations) — the batch twin of {@link
   * #currentPool}. Keys are lowercase pool-id hex; each value equals the corresponding {@code
   * currentPool} view. The returned map is immutable.
   *
   * <p>Callers that list all pools (Cardanoscan {@code /api/v1/pool/list}) must use this: one
   * pass serves every pool, where per-pool {@code currentPool} calls rescan the delegation map
   * once per pool.
   */
  public Map<String, CurrentPoolView> currentPools() {
    ensureUsable();
    Map<String, com.zw3rk.bean.ledger.conway.PoolParameters> current =
        ledger.currentPoolParamsView();
    Map<String, com.zw3rk.bean.ledger.conway.PoolParameters> frozen = ledger.poolParamsView();
    if (current.isEmpty() && frozen.isEmpty()) {
      return Map.of();
    }
    // The registered set is the union of the current and frozen params (the same fallback
    // currentPool answers per pool), in sorted-hex order for a deterministic listing.
    Map<String, com.zw3rk.bean.ledger.conway.PoolParameters> paramsByPool = new TreeMap<>();
    paramsByPool.putAll(frozen);
    paramsByPool.putAll(current);
    // Owner sets up front (small per-pool data): the single delegation pass tests membership
    // without materializing per-pool member lists.
    Map<String, Set<Credential>> ownersByPool = new HashMap<>();
    for (Map.Entry<String, com.zw3rk.bean.ledger.conway.PoolParameters> e : paramsByPool.entrySet()) {
      if (!e.getValue().owners().isEmpty()) {
        ownersByPool.put(e.getKey(), Set.copyOf(e.getValue().owners()));
      }
    }
    // One pass over the live delegation map: per-pool [delegated, ownerDelegated] sums.
    Map<String, long[]> sums = new HashMap<>();
    for (Map.Entry<Credential, byte[]> entry : ledger.delegationsView().entrySet()) {
      byte[] delegatedPool = entry.getValue();
      Credential credential = entry.getKey();
      if (delegatedPool == null || credential == null) {
        continue;
      }
      long stake = Math.addExact(ledger.utxoStakeOf(credential), ledger.rewardBalanceOf(credential));
      String hex = HEX.formatHex(delegatedPool);
      if (!paramsByPool.containsKey(hex)) {
        continue;
      }
      long[] total = sums.computeIfAbsent(hex, k -> new long[2]);
      total[0] = Math.addExact(total[0], stake);
      Set<Credential> owners = ownersByPool.get(hex);
      if (owners != null && owners.contains(credential)) {
        total[1] = Math.addExact(total[1], stake);
      }
    }
    OptionalLong optimal = optimalPoolCount();
    Map<String, CurrentPoolView> out = new TreeMap<>();
    for (Map.Entry<String, com.zw3rk.bean.ledger.conway.PoolParameters> e : paramsByPool.entrySet()) {
      String poolHex = e.getKey();
      long[] total = sums.get(poolHex);
      long delegated = total == null ? 0L : total[0];
      long ownerDelegated = total == null ? 0L : total[1];
      out.put(
          poolHex,
          new CurrentPoolView(
              HEX.parseHex(poolHex),
              delegated,
              ownerDelegated,
              ledger.setSnapshotStakeByPoolOf(poolHex),
              optimal));
    }
    return Map.copyOf(out);
  }

  /** Committee state is absent when the source checkpoint did not contain that facet. */
  public Optional<CommitteeView> committee() {
    ensureUsable();
    return governanceState.committee();
  }

  /**
   * DEBUG-EPOCHSTATE live assembly: advance {@code fold} across one reward boundary from the
   * computed update's fresh likelihoods and spendable pot (upstream {@code updateNonMyopic}, {@code
   * PulsingReward.hs:311-330}). No-ops while the fold is unseeded (a from-genesis or restored
   * provider without the snapshot seed): tag 8 refuses there instead of serving a partial fold.
   * Package-visible for the boundary test.
   */
  static void advanceNonMyopicFold(NonMyopicFold fold, RewardsCalculator.Result rewards) {
    if (!fold.seeded()) {
      return;
    }
    fold.advance(rewards.freshLikelihoods(), rewards.availableRewards());
  }

  /**
   * DEBUG-EPOCHSTATE live assembly: the verbatim resignation-anchor item bytes per cold credential
   * (gate 2: canonical {@code 82 url hash} form). A defensive copy; empty when the committee
   * carries no anchors.
   */
  public Map<LedgerStateEventProjection.Credential, byte[]> committeeResignationAnchors() {
    ensureUsable();
    Map<LedgerStateEventProjection.Credential, byte[]> out = new LinkedHashMap<>();
    governanceState
        .committeeResignationAnchors()
        .forEach((credential, anchor) -> out.put(neutralCredential(credential), anchor.clone()));
    return Map.copyOf(out);
  }

  /**
   * DEBUG-EPOCHSTATE live assembly: the DRep expiry epoch per registered DRep (VState {@code
   * vsDReps}). A defensive copy; empty when governance is unavailable.
   */
  public Map<LedgerStateEventProjection.Credential, Long> drepExpiries() {
    ensureUsable();
    Map<LedgerStateEventProjection.Credential, Long> out = new LinkedHashMap<>();
    governanceState
        .govState()
        .drepActivity()
        .expiries()
        .forEach((credential, expiry) -> out.put(neutralCredential(credential), expiry));
    return Map.copyOf(out);
  }

  /**
   * DEBUG-EPOCHSTATE live assembly: whether the NonMyopic fold carries the snapshot seed. Tag 8
   * refuses while false.
   */
  public boolean nonMyopicSeeded() {
    ensureUsable();
    return nonMyopicFold.seeded();
  }

  /**
   * DEBUG-EPOCHSTATE live assembly: the fold's current reward pot ({@code rewardPotNM}). Throws
   * while {@link #nonMyopicSeeded} is false.
   */
  public long nonMyopicRewardPot() {
    ensureUsable();
    if (!nonMyopicFold.seeded()) {
      throw new IllegalStateException("NonMyopic fold is not seeded");
    }
    return nonMyopicFold.rewardPot();
  }

  /**
   * DEBUG-EPOCHSTATE live assembly: the fold's current per-pool histories (pool id to 100
   * weights), defensively copied. Throws while {@link #nonMyopicSeeded} is false.
   */
  public Map<byte[], java.util.List<Float>> nonMyopicHistories() {
    ensureUsable();
    if (!nonMyopicFold.seeded()) {
      throw new IllegalStateException("NonMyopic fold is not seeded");
    }
    return nonMyopicFold.histories();
  }

  /** Governance tallies are absent when the source checkpoint did not contain that facet. */
  public Optional<ActionTallyView> actionTally(LedgerGovernanceProjection.ActionId actionId) {
    ensureUsable();
    Objects.requireNonNull(actionId, "actionId");
    return governanceState.actionTally(actionId, ledger, rawProtocol);
  }

  /**
   * Return the set-snapshot voting power of a currently registered credential. Empty means either
   * that the checkpoint had no set snapshot or the DRep is unknown.
   */
  public OptionalLong drepVotingPower(LedgerStateEventProjection.Credential credential) {
    ensureUsable();
    Objects.requireNonNull(credential, "credential");
    if (governanceState.supplementalAvailable()) {
      return governanceState.drepVotingPower(credential, ledger);
    }
    // O(1) live check: a LedgerState.snapshot() bulk copy just to test this boolean repeats the
    // 1.3M-credential copy currentPool used to pay per call.
    if (ledger.stakeSnapshots().isEmpty()) {
      return OptionalLong.empty();
    }
    Credential internal = internalCredential(credential);
    if (!voteDelegation.isRegistered(internal)) {
      return OptionalLong.empty();
    }
    long power = 0L;
    for (Map.Entry<Credential, DelegationCerts.DRep> delegation :
        voteDelegation.delegations().entrySet()) {
      if (delegation.getValue() instanceof DelegationCerts.DRep.Credentialed target
          && target.credential().equals(internal)) {
        power = Math.addExact(power, ledger.setSnapshotStakeOf(delegation.getKey()));
      }
    }
    return OptionalLong.of(power);
  }

  /**
   * The reward update applied at the boundary out of {@code completedEpoch}, whose last block lies
   * at {@code lastBlockSlot}, or {@code null} when there is none. Without a pulser state (a fold
   * resumed from a snapshot or an older checkpoint) the epoch schedule and window are unknown and
   * every boundary computes one, as before HC18.
   */
  private RewardsCalculator.Result rewardUpdate(long completedEpoch, long lastBlockSlot) {
    if (configuration.slotCoefficientInverse() == 0 || configuration.epochLength() == 0) {
      return null;
    }
    if (rewardPulser != null && !rewardPulser.pulsed(completedEpoch, lastBlockSlot)) {
      return null;
    }
    if (rewardPulser != null
        && rewardPulser.rewardedMajor() < RewardsCalculator.FORGO_PREFILTER_MAJOR
        && rewardPulser.registeredAtStart() == null) {
      // HC18: the block that passed the window started the pulser and read the registrations
      // (startsBefore), so a pulsed epoch below major 7 always holds them. Without them T3's
      // prefilter would be silently off; refuse instead.
      throw new IllegalStateException(
          "epoch "
              + completedEpoch
              + " pulsed below protocol major "
              + RewardsCalculator.FORGO_PREFILTER_MAJOR
              + " but its pulser holds no registration set");
    }
    if (rewardPulser == null) {
      return ledger
          .computeRewardUpdate(
              configuration.slotCoefficientInverse(),
              configuration.epochLength(),
              configuration.maxLovelaceSupply())
          .orElse(null);
    }
    // T3: under the protocol major of the rewarded epoch and the registrations its pulser read.
    return ledger
        .computeRewardUpdate(
            configuration.slotCoefficientInverse(),
            configuration.epochLength(),
            configuration.maxLovelaceSupply(),
            rewardPulser.rewardedMajor(),
            rewardPulser.registeredAtStart())
        .orElse(null);
  }

  /**
   * P12: the translation from Byron, at the first block of a later era. The first Shelley state has
   * an empty fee pot and holds in its reserves everything the maximum supply leaves once the UTxO
   * is counted ({@code utxosFees = Coin 0} and {@code reserves = maxLovelaceSupply <-> sumCoinUTxO
   * utxoShelley}, cardano-ledger {@code a8202cd7f3}, {@code
   * Shelley/API/ByronTranslation.hs:137-139, :166}; the same lines at {@code
   * cardano-ledger-conway-1.22.1.0}). A Byron fee left the UTxO and went nowhere else, so the fees
   * the fold accrued through Byron move into the reserves, and the frozen fee snapshot of the first
   * Shelley epoch is empty ({@code esSnapshots = emptySnapShots}, {@code :149}). Not journaled by
   * the ledger: {@code LocalUndo} carries the prior pots and the prior snapshot.
   */
  /**
   * The Shelley-to-Allegra translation's {@code returnRedeemAddrsToReserves} over the stash the
   * Byron-to-Shelley translation took (cardano-ledger {@code a8202cd7f3} {@code
   * Shelley/LedgerState/NewEpochState.hs:126-145}, {@code Allegra/Translation.hs:59-72};
   * ouroboros-consensus {@code 0ce94ef21} {@code Cardano/CanHardFork.hs:441-495}): each stashed
   * output leaves the UTxO and its coin joins the reserves. Run when the fold enters Allegra (or a
   * later era) from Shelley or Byron, after the boundary's tick; the order does not change a pot,
   * as the tick only adds the reward update's deltas.
   */
  private void returnRedeemStashToReserves() {
    Set<Transaction.Input> stash = preConwayState.takeRedeemStash();
    long returned = 0L;
    for (Transaction.Input input : stash) {
      Long coin = liveOutputCoins.remove(input);
      if (coin == null) {
        // Shelley cannot spend a redeem output (its witness is not a bootstrap witness), so a
        // stashed output is always still live here; a missing one is a fold divergence.
        throw new IllegalStateException(
            "redeem stash output " + input + " is not in the UTxO at the Allegra translation");
      }
      returned = Math.addExact(returned, coin);
    }
    Pots pots =
        ledger
            .pots()
            .orElseThrow(
                () -> new IllegalStateException("cannot return the redeem stash without pots"));
    ledger.restorePots(
        new Pots(pots.treasury(), Math.addExact(pots.reserves(), returned), pots.fees()),
        ledger.rewardFeeSnapshot());
    LOG.log(
        System.Logger.Level.INFO,
        "[accounting] Allegra translation: returned "
            + stash.size()
            + " redeem (AVVM) output(s), "
            + returned
            + " lovelace, to the reserves");
  }

  private BoundaryState captureBoundaryState(
      Block block,
      List<BoundaryResult> boundaries,
      List<LedgerGovernanceProjection.ActionId> removedActions,
      Map<String, long[]> poolSplit) {
    long utxoLovelace = 0L;
    for (long coin : liveOutputCoins.values()) {
      utxoLovelace = Math.addExact(utxoLovelace, coin);
    }
    // Totals below read the ledger's in-place sums: the old code copied each 1M+-entry map (or
    // rebuilt the per-pool grouping just to sum it) and then summed the copy. All amounts are
    // non-negative, so the totals are identical without the copies.
    long stakeDeposits = ledger.stakeDepositsTotal();
    long bootstrapStakeDeposits = ledger.bootstrapStakeDepositsTotal();
    long poolDeposits = ledger.poolDepositsTotal();
    long drepDeposits = ledger.drepDepositsTotal();
    long proposalDeposits = ledger.proposalDepositsTotal();
    Map<String, Long> mark = Map.of();
    long markTotal = 0L;
    long setTotal = 0L;
    long goTotal = 0L;
    Optional<com.zw3rk.bean.ledger.conway.StakeSnapshots> snapshots = ledger.stakeSnapshots();
    if (snapshots.isPresent()) {
      mark = Map.copyOf(snapshots.orElseThrow().mark().stakeByPool());
      for (long stake : mark.values()) {
        markTotal = Math.addExact(markTotal, stake);
      }
      // The set/go distributions are not retained — only their totals — so sum the snapshots
      // directly instead of building (and discarding) their per-pool groupings.
      setTotal = snapshots.orElseThrow().set().totalStake();
      goTotal = snapshots.orElseThrow().go().totalStake();
    }
    Pots pots = ledger.pots().orElse(new Pots(0L, 0L, 0L));
    return new BoundaryState(
        ledger.currentEpoch(),
        block.point().slot(),
        new PotsView(pots.treasury(), pots.reserves(), pots.fees()),
        ledger.rewardFeeSnapshot(),
        stakeDeposits,
        bootstrapStakeDeposits,
        poolDeposits,
        drepDeposits,
        proposalDeposits,
        ledger.rewardBalanceTotal(),
        ledger.registeredStakeCount(),
        utxoLovelace,
        liveOutputCoins.size(),
        ledger.registeredPoolCount(),
        mark,
        markTotal,
        setTotal,
        goTotal,
        protocolMajorOrMinusOne(),
        preConwayState == null ? "0" : preConwayState.decentralisation().toString(),
        List.copyOf(boundaries),
        List.copyOf(removedActions),
        splitView(poolSplit));
  }

  private static Map<String, List<Long>> splitView(Map<String, long[]> poolSplit) {
    Map<String, List<Long>> out = new java.util.TreeMap<>();
    poolSplit.forEach((pool, v) -> out.put(pool, List.of(v[0], v[1], v[2], v[3])));
    return out;
  }

  /**
   * Whether {@link #lastBoundaryState} is captured (on by default). The read-out walks every live
   * output and copies the mark snapshot at each boundary (seconds on mainnet, once per epoch); a
   * consumer that never reads it may turn it off. Not checkpointed: a restored provider starts on.
   */
  public void setBoundaryReadout(boolean on) {
    ensureUsable();
    this.boundaryReadout = on;
  }

  private int protocolMajorOrMinusOne() {
    return rawProtocol == null ? -1 : protocolMajorOf(rawProtocol);
  }

  /**
   * The state right after the most recent epoch boundary this provider crossed, before the block
   * that crossed it folded its transactions: the pots, deposits, reward balances, UTxO and stake
   * snapshots the chain's epoch-boundary state holds. Empty before the first boundary and after a
   * restore, and always empty while {@link #setBoundaryReadout} has the read-out off. A diagnostic
   * read-out for comparing the fold with chain truth at every boundary; not journalled (a rollback
   * across a boundary leaves the read-out of the rolled-back boundary).
   */
  public Optional<BoundaryState> lastBoundaryState() {
    ensureUsable();
    return Optional.ofNullable(lastBoundaryState);
  }

  /** The fold's divergence counters ({@link LedgerState#withdrawalMismatches}). */
  public Diagnostics diagnostics() {
    ensureUsable();
    return new Diagnostics(
        ledger.withdrawalMismatches(),
        ledger.withdrawalMismatchDelta(),
        ledger.withdrawalOverdrawals());
  }

  /**
   * The reward balance of every credential that holds one (credential to lovelace), as a fresh
   * sorted copy. Costs a full copy of the reward map: for occasional dumps, not per block.
   */
  public Map<LedgerStateEventProjection.Credential, Long> rewardBalances() {
    ensureUsable();
    Map<LedgerStateEventProjection.Credential, Long> out = new LinkedHashMap<>();
    ledger.rewardBalancesView().entrySet().stream()
        .sorted(Map.Entry.comparingByKey(CREDENTIAL_ORDER))
        .forEach(entry -> out.put(neutralCredential(entry.getKey()), entry.getValue()));
    return out;
  }

  /**
   * A full read-out of the ledger's accounting state, for comparison with a dump of a stock node's
   * ledger snapshot at the same point: every registered credential with its reward balance and
   * delegated pool, each stake snapshot (mark, set, go) per credential, the pots, the frozen fee
   * snapshot and the blocks made. Costs a full copy of the ledger's maps: for a handful of points,
   * not per block. Credential keys are {@code k:<hex>} / {@code s:<hex>}; pools lower-case hex.
   */
  public LedgerDump dump() {
    ensureUsable();
    LedgerState.Snapshot snap = ledger.snapshot();
    Map<String, Long> balances = new java.util.TreeMap<>();
    Map<String, String> pools = new java.util.TreeMap<>();
    for (Credential c : snap.registeredStake()) {
      String key = credentialKey(c);
      balances.put(key, snap.rewardBalances().getOrDefault(c, 0L));
      byte[] pool = snap.delegations().get(c);
      pools.put(key, pool == null ? "-" : HEX.formatHex(pool));
    }
    List<Map<String, Long>> stakes = new ArrayList<>();
    List<Map<String, String>> stakePools = new ArrayList<>();
    snap.snapshots()
        .ifPresent(
            s -> {
              for (com.zw3rk.bean.ledger.conway.StakeSnapshot one :
                  List.of(s.mark(), s.set(), s.go())) {
                Map<String, Long> stake = new java.util.TreeMap<>();
                Map<String, String> pool = new java.util.TreeMap<>();
                one.delegations()
                    .forEach(
                        (c, p) -> {
                          String key = credentialKey(c);
                          stake.put(key, one.stake().getOrDefault(c, 0L));
                          pool.put(key, HEX.formatHex(p));
                        });
                stakes.add(stake);
                stakePools.add(pool);
              }
            });
    Pots pots = ledger.pots().orElse(new Pots(0L, 0L, 0L));
    return new LedgerDump(
        ledger.currentEpoch(),
        new PotsView(pots.treasury(), pots.reserves(), pots.fees()),
        ledger.rewardFeeSnapshot(),
        balances,
        pools,
        stakes,
        stakePools,
        Map.copyOf(snap.blocksPrevEpoch()),
        Map.copyOf(snap.blocksThisEpoch()),
        ledger.registeredPoolCount());
  }

  private static String credentialKey(Credential c) {
    return (c.isScript() ? "s:" : "k:") + HEX.formatHex(c.hash());
  }

  /** See {@link #dump()}. {@code stakes}/{@code stakePools}: mark, set, go (empty if unseeded). */
  public record LedgerDump(
      long epoch,
      PotsView pots,
      long rewardFeeSnapshot,
      Map<String, Long> rewardBalances,
      Map<String, String> delegatedPool,
      List<Map<String, Long>> stakes,
      List<Map<String, String>> stakePools,
      Map<String, Long> blocksPrevEpoch,
      Map<String, Long> blocksThisEpoch,
      int registeredPools) {}

  /** Divergence counters of a fold over a validated chain: all zero when the fold is exact. */
  public record Diagnostics(
      long withdrawalMismatches, long withdrawalMismatchDelta, long withdrawalOverdrawals) {}

  /**
   * See {@link #lastBoundaryState()}. Pool ids are lower-case hex. {@code crossingSlot} is the slot
   * of the block that crossed the boundary. {@code poolRewardSplit}: per pool {@code [leader
   * computed, leader paid, member computed, member paid]} of the reward update applied at the
   * boundary, filled only under {@link RewardsCalculator#ATTRIBUTION_PROPERTY}; "paid" is the part
   * credited to a registered credential, the rest goes to the treasury.
   */
  public record BoundaryState(
      long enteredEpoch,
      long crossingSlot,
      PotsView pots,
      long rewardFeeSnapshot,
      long stakeDeposits,
      long bootstrapStakeDeposits,
      long poolDeposits,
      long drepDeposits,
      long proposalDeposits,
      long rewardBalances,
      int registeredCredentials,
      long utxoLovelace,
      int utxoOutputs,
      int registeredPools,
      Map<String, Long> markStakeByPool,
      long markTotal,
      long setTotal,
      long goTotal,
      int protocolMajor,
      String decentralisation,
      List<BoundaryResult> boundaries,
      List<LedgerGovernanceProjection.ActionId> removedActionIds,
      Map<String, List<Long>> poolRewardSplit) {
    public BoundaryState {
      poolRewardSplit = Map.copyOf(poolRewardSplit);
      markStakeByPool = Map.copyOf(markStakeByPool);
      boundaries = List.copyOf(boundaries);
      removedActionIds = List.copyOf(removedActionIds);
    }
  }

  private void absorbByronFees() {
    Optional<Pots> held = ledger.pots();
    if (held.isEmpty()) {
      return;
    }
    Pots pots = held.orElseThrow();
    ledger.restorePots(
        new Pots(pots.treasury(), Math.addExact(pots.reserves(), pots.fees()), 0L), 0L);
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
    // restorePots, not seedPots: a donation moves only the treasury and must leave the frozen
    // ssFee alone (seedPots would re-derive it from the live fee pot).
    ledger.restorePots(
        new Pots(
            Math.addExact(pots.treasury(), pendingTreasuryDonation), pots.reserves(), pots.fees()),
        ledger.rewardFeeSnapshot());
    pendingTreasuryDonation = 0;
  }

  private long collateralFee(DecodedEffects effects) {
    Transaction transaction = effects.transaction();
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

  /**
   * Whether the block's slot is an overlay slot of its epoch under the {@code d} in force: such a
   * block (produced by a genesis delegate) is not a block made ({@code incrBlocks (isOverlaySlot
   * firstSlotNo (pp ^. ppDG) slot)}, cardano-ledger {@code a8202cd7f3} {@code
   * Shelley/BlockBody/Internal.hs:303-312}, {@code Shelley/Rules/Bbody.hs:249}; {@code
   * isOverlaySlot firstSlotNo dval slot = step s < step (s + 1)} with {@code step x = ceiling (x *
   * d)} and {@code s = slot - firstSlotNo}, {@code libs/cardano-ledger-core/src/Cardano/Ledger/
   * Slot.hs:125-130}). From Babbage {@code d} is 0 and no slot is an overlay slot.
   */
  private boolean isOverlaySlot(Block block) {
    if (preConwayState == null || preConwayState.arrayIsConway()) {
      return false;
    }
    // Only the TPraos eras have an overlay schedule: a Babbage-or-later block is never in an
    // overlay slot, even while the fold's array still lags in an older shape (a genesis that
    // starts at a later protocol version translates one era per boundary).
    String blockEra = eraForProtocol(block.protocolMajor());
    if (blockEra == null || eraOrder(blockEra) > eraOrder("ALONZO")) {
      return false;
    }
    com.zw3rk.bean.ledger.conway.Ratio d = preConwayState.decentralisation();
    if (d.numerator().signum() == 0) {
      return false;
    }
    long first = preConwayState.firstSlotOf(block.epoch());
    BigInteger s = BigInteger.valueOf(block.point().slot() - first);
    return ceilingTimes(s, d).compareTo(ceilingTimes(s.add(BigInteger.ONE), d)) < 0;
  }

  /** {@code ceiling (x * d)} for a non-negative {@code x} and a non-negative ratio {@code d}. */
  private static BigInteger ceilingTimes(BigInteger x, com.zw3rk.bean.ledger.conway.Ratio d) {
    BigInteger[] qr = x.multiply(d.numerator()).divideAndRemainder(d.denominator());
    return qr[1].signum() == 0 ? qr[0] : qr[0].add(BigInteger.ONE);
  }

  /** The certificates without their MIR, which the pre-Conway fold defers to the boundary. */
  private static TxStakeCerts withoutMir(TxStakeCerts certs) {
    return new TxStakeCerts(
        certs.poolDelegations(),
        certs.stakeRegistrations(),
        certs.stakeDeregistrations(),
        certs.poolRegistrations(),
        certs.poolRetirements(),
        certs.registrationDeposits(),
        List.of(),
        certs.ordered().stream()
            .filter(c -> !(c instanceof com.zw3rk.bean.ledger.conway.StakeDelegationCerts.MirMove))
            .toList(),
        certs.drepCerts(),
        certs.delegatorChanges());
  }

  /** Byron: the live redeem outputs the Byron-to-Shelley translation will stash. */
  private void followByronRedeemOutputs(Transaction transaction) {
    List<Transaction.Input> redeemOutputs = new ArrayList<>();
    for (int index = 0; index < transaction.outputs().size(); index++) {
      if (LedgerAccountingGenesisSeed.isRedeemAddress(transaction.outputs().get(index).address())) {
        redeemOutputs.add(new Transaction.Input(transaction.txId(), index));
      }
    }
    preConwayState.followByronRedeemOutputs(transaction.inputs(), redeemOutputs);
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

  /**
   * Fold already-decoded transactions in order, in the ledger's current epoch: the per-transaction
   * half of {@link #apply(Block, List)}, shared by a Dijkstra block's certified closure (folded
   * before the epoch tick) and the block's own transactions (after it). Appends each transaction's
   * withdrawals and projection to the given lists. Mutates; the caller owns the undo frame.
   *
   * <p>{@code txIxBase} is the number of transactions folded before this list in the same block
   * (the certified closure's, when the block's own transactions follow it): the closure and the
   * block are one ordered sequence at one slot, so the certificate pointer {@code (slot, txIx,
   * certIx)} of a registration must not repeat across the two lists (a restart at 0 made the
   * closure's and the block's first transactions collide). The pointer map is inert from Conway on
   * ({@code pointerStakeActive} is false there), so this keeps the state unambiguous rather than
   * changing a result.
   */
  private void foldTransactions(
      Block block,
      List<DecodedEffects> transactions,
      int txIxBase,
      List<WithdrawalDelta> withdrawals,
      List<LedgerTransactionProjection.TransactionView> transactionViews) {
    // A Dijkstra hierarchy folds as several levels; the epoch's transaction count is of
    // transactions (the fee-bearing level of each), as the node counts them.
    txThisEpoch += transactions.stream().filter(DecodedEffects::feeBearing).count();
    // LED13-2: the 0-based transaction index positions each registration's certificate pointer
    // (slot, txIx, certIx) for pre-Conway pointer-address stake resolution.
    for (int txIx = 0; txIx < transactions.size(); txIx++) {
      DecodedEffects effects = transactions.get(txIx);
      Transaction transaction = effects.transaction();
      if (effects.valid()) {
        ledger.applyTransaction(transaction);
        // The fee is the top-level transaction's alone: a sub-level carries none (Dijkstra
        // Shelley/Rules/Utxo.hs:602, updateUTxOStateNoFees).
        ledger.accrueFees(effects.feeBearing() ? transaction.fee() : 0L);
        foldValidOutputs(transaction);
        if (preConwayState != null && "BYRON".equals(eraForProtocol(block.protocolMajor()))) {
          followByronRedeemOutputs(transaction);
        }
        pendingTreasuryDonation = Math.addExact(pendingTreasuryDonation, transaction.donation());
        TxStakeCerts certificates = effects.stakeCertificates();
        if (!certificates.mirMoves().isEmpty()
            && preConwayState != null
            && !preConwayState.arrayIsConway()) {
          // MIR accumulates in the epoch's instantaneous rewards (DELEG) and moves the pots and
          // credits the accounts only at the boundary (the MIR rule): never at the transaction.
          int major = protocolMajorOf(rawProtocol);
          for (com.zw3rk.bean.ledger.conway.StakeDelegationCerts.MirMove mir :
              certificates.mirMoves()) {
            preConwayState.accumulateMir(mir, major);
          }
          certificates = withoutMir(certificates);
        }
        if (certificates.hasLedgerEffect()) {
          ledger.applyStakeCerts(certificates, block.point().slot(), txIxBase + txIx);
        }
        if (effects.bodyFormat() == LedgerStateEventProjection.BodyFormat.CONWAY) {
          long drepActivity =
              governanceState.supplementalAvailable()
                  ? requireProtocolUInt(29, "dRepActivity")
                  : 0L;
          long govActionLifetime =
              governanceState.supplementalAvailable()
                  ? requireProtocolUInt(26, "govActionLifetime")
                  : 0L;
          // P5: the version in force decides how reg_drep sets its expiry: version 9 leaves the
          // dormant-epoch counter out (cardano-ledger a8202cd7f3,
          // Conway/Rules/GovCert.hs:278-292).
          int protocolMajor =
              governanceState.supplementalAvailable()
                  ? protocolMajorOf(rawProtocol)
                  : VoteDelegationState.POST_BOOTSTRAP_MAJOR;
          governanceState =
              governanceState.apply(
                  transaction.txId(),
                  effects.governance(),
                  effects.voteDelegations(),
                  effects.events(),
                  Math.max(0L, ledger.currentEpoch()),
                  drepActivity,
                  govActionLifetime,
                  protocolMajor);
          govState = governanceState.govState();
          voteDelegation = governanceState.voteDelegation();
          relation = governanceState.relation();
        } else {
          govState = govState.applyTx(transaction.txId(), effects.governance());
          voteDelegation = voteDelegation.applyTx(effects.voteDelegations());
        }
        withdrawals.addAll(effects.withdrawals());
        if (!effects.genesisDelegations().isEmpty()) {
          if (preConwayState == null) {
            throw new IllegalStateException(
                "pre-Conway genesis delegation requires exact genesis/update state");
          }
          preConwayState.delegateGenesisKeys(
              effects.genesisDelegations(), effects.witnesses(), block.point().slot());
        }
        if (effects.preConwayUpdate().isPresent()) {
          if (preConwayState == null) {
            throw new IllegalStateException(
                "pre-Conway update requires exact genesis/update state");
          }
          preConwayState.collect(
              effects.preConwayUpdate().orElseThrow(),
              effects.witnesses(),
              block.point().slot(),
              block.epoch());
        }
      } else {
        long collateralFee = collateralFee(effects);
        ledger.applyInvalidTransactionCollateral(transaction);
        ledger.accrueFees(collateralFee);
        foldInvalidCollateral(transaction);
      }
      if (effects.projection() != null) {
        transactionViews.add(effects.projection());
      }
    }
  }

  /**
   * A Dijkstra block must say which Endorser Block closure it certifies (an empty list for none),
   * and no earlier era carries one. Without the statement the fold cannot tell "certifies nothing"
   * from "the caller forgot the closure", and would silently drop the closure's stake flow, fees
   * and withdrawals.
   */
  private static void requireClosureStatement(
      Block block, String blockEra, List<BlockTransaction> closure) {
    boolean dijkstra = "DIJKSTRA".equals(blockEra);
    if (dijkstra && closure == null) {
      throw new IllegalArgumentException(
          "protocol major "
              + block.protocolMajor()
              + " is the Dijkstra era: the block must state its certified closure (an empty list"
              + " when it certifies none)");
    }
    if (!dijkstra && closure != null && !closure.isEmpty()) {
      throw new IllegalArgumentException(
          "only a Dijkstra block certifies an Endorser Block closure, not protocol major "
              + block.protocolMajor());
    }
  }

  /**
   * S6: capture the pre-merge prior of one lifetime-map key into the pending frame. First touch
   * wins: a frame whose block crosses several boundaries merges the same pool twice, and only the
   * pre-block value restores correctly. In diff mode the frame starts empty and this records
   * exactly the merged keys; in legacy copy mode the frame already holds the whole pre-image and
   * the guarded put is a no-op. Keys absent before the merge go to the inserted set so the restore
   * can remove them.
   */
  private static void recordLifetimePrior(
      Map<String, Long> framePriors,
      Set<String> frameInserted,
      String pool,
      Map<String, Long> live) {
    if (framePriors.containsKey(pool) || frameInserted.contains(pool)) {
      return;
    }
    if (live.containsKey(pool)) {
      framePriors.put(pool, live.get(pool));
    } else {
      frameInserted.add(pool);
    }
  }

  private LocalUndo snapshotLocal(
      Frontier appliedFrontier,
      List<DecodedEffects> transactions,
      Set<Transaction.Input> boundaryTouched) {
    Set<Transaction.Input> touched = new LinkedHashSet<>(boundaryTouched);
    for (DecodedEffects effects : transactions) {
      Transaction transaction = effects.transaction();
      if (effects.valid()) {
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
    // S6: the diff frame seeds empty lifetime priors (the boundary merge records exactly the
    // merged keys) and keeps the protocol bytes and fingerprint by reference; the legacy copy
    // frame keeps the whole pre-image copies. The output coins were already per-key; the record
    // keeps one copy instead of two.
    return new LocalUndo(
        appliedFrontier,
        era,
        frontier,
        txThisEpoch,
        copyFramesForEquivalenceTestOnly ? new HashMap<>(lifetimeBlocks) : new HashMap<>(),
        new HashSet<>(),
        copyFramesForEquivalenceTestOnly ? new HashMap<>(lifetimePoolRewards) : new HashMap<>(),
        new HashSet<>(),
        copyFramesForEquivalenceTestOnly ? copy(rawProtocol) : rawProtocol,
        protocolComplete,
        govState,
        voteDelegation,
        relation,
        governanceState,
        copyFramesForEquivalenceTestOnly ? copy(lastBlockFingerprint) : lastBlockFingerprint,
        pendingTreasuryDonation,
        ledger.pots(),
        ledger.rewardFeeSnapshot(),
        ledger.poolDeposit(),
        ledger.govActionLifetime(),
        preConwayState == null ? null : preConwayState.snapshot(),
        rewardPulser,
        priorOutputCoins,
        absentOutputCoins);
  }

  private void restoreLocal(LocalUndo undo) {
    era = undo.era();
    frontier = undo.frontier();
    txThisEpoch = undo.txThisEpoch();
    // S6: identical in both modes, by construction, so the copy/diff comparison stays
    // meaningful: the inserted sets remove exactly the keys this block's boundary merges
    // created; the priors restore exactly the keys they touched. In copy mode the priors are
    // the whole pre-image, so remove-inserted + putAll equals the old clear + putAll (every
    // live key not in the pre-image is, by definition, an inserted key of this frame). The
    // independence of the two modes comes from the recorded checkpoints, not from divergent
    // restore code: copy folds keep full pre-images, diff folds keep first-touch priors, and
    // the tests compare both against the per-block bytes recorded before any rollback.
    undo.lifetimeBlockInserted().forEach(lifetimeBlocks::remove);
    lifetimeBlocks.putAll(undo.lifetimeBlocks());
    undo.lifetimeRewardInserted().forEach(lifetimePoolRewards::remove);
    lifetimePoolRewards.putAll(undo.lifetimePoolRewards());
    // Rollback restored both the lifetime maps and the ledger's epoch block counts.
    cachedLifetimeBlocks = null;
    cachedLifetimePoolRewards = null;
    cachedBlocksThisEpoch = null;
    setRawProtocol(copy(undo.rawProtocol()));
    protocolComplete = undo.protocolComplete();
    govState = undo.govState();
    voteDelegation = undo.voteDelegation();
    relation = undo.relation();
    governanceState = undo.governanceState();
    lastBlockFingerprint = copy(undo.lastBlockFingerprint());
    pendingTreasuryDonation = undo.pendingTreasuryDonation();
    // Restore the frozen ssFee captured with the pots; seedPots would re-derive it from the live
    // fee pot and a rollback would silently move it (L-CKPT).
    undo.pots().ifPresent(p -> ledger.restorePots(p, undo.rewardFeeSnapshot()));
    ledger.seedPoolDeposit(undo.poolDeposit());
    seedLedgerKeyDeposit(); // from the rawProtocol restored above
    ledger.seedGovActionLifetime(undo.govActionLifetime());
    if (preConwayState != null && undo.preConwaySnapshot() != null) {
      preConwayState.restore(undo.preConwaySnapshot());
    } else if (undo.preConwaySnapshot() == null) {
      preConwayState = null;
    }
    rewardPulser = undo.rewardPulser();
    undo.absentOutputCoins().forEach(liveOutputCoins::remove);
    liveOutputCoins.putAll(undo.priorOutputCoins());
  }

  /**
   * The auxiliary per-transaction decodings of one body (everything {@link #decodeTransactions}
   * reads off {@code rawBody} besides the base {@link ConwayTx#decodeBody} and the already-decoded
   * projection): the stake and vote-delegation certificates, the governance procedures and
   * votes, the explicit total collateral, and — pre-Conway only — the protocol-parameter update
   * and the genesis delegations.
   */
  static record AuxiliaryEffects(
      TxStakeCerts stakeCertificates,
      DelegationCerts.TxDelegations voteDelegations,
      Governance.TxGovernance governance,
      OptionalLong explicitTotalCollateral,
      Optional<UpdateProposals.Update> preConwayUpdate,
      List<GenesisDelegations.Certificate> genesisDelegations) {}

  /**
   * P1-3: decode every auxiliary part of one normalized transaction body in a single map walk, so
   * each CBOR key of {@code rawBody} is decoded once instead of once per decoder. Keys 4
   * (certificates), 6 (update), 17 (total collateral), 19 (votes) and 20 (proposals) are cut as
   * raw value slices in the walk and then decoded through each helper's own value-level decoder,
   * so every well-formed body and every body with a single malformed part behaves exactly as the
   * legacy six-decoder bundle did (missing keys, malformed values, set-tag tolerance, {@code
   * TxPartGrammar} normalization, era gating).
   *
   * <p>One deliberate difference: the legacy bundle ran its collateral decoder last, after the
   * update, certificate, delegation and governance decoders, while this walk reads key 17 during
   * the scan, before any value decoder runs — and the two governance values decode in encounter
   * order ({@code proposalsFirst}). A body that is malformed in two places at once is refused
   * either way, but the reported error (which decoder's exception surfaces) can differ from the
   * legacy order. No folded block can carry such a body: {@link ConwayTx#decodeBody} runs first
   * in both postures and already refuses every repeated top-level body key.
   *
   * <p>Two shapes the legacy bundle itself disagrees on never reach the value decoders here: a
   * repeated key of interest, or a key outside the {@code int} range (which {@code
   * Governance.fromTxBody} range-checks while the others skip). Either falls back to {@link
   * #decodeAuxiliaryLegacy} — literally the old six-decoder bundle — so those inputs behave
   * bit-for-bit as before, including standalone inputs no fold ever sees.
   *
   * @param normalizedBody the body bytes after {@code TxPartGrammar.normalize(..., BODY)}
   */
  static AuxiliaryEffects decodeAuxiliarySinglePass(
      byte[] normalizedBody, int protocolMajor, boolean preConway) {
    CborReader r = new CborReader(MemorySegment.ofArray(normalizedBody));
    long n = r.readMapHeader();
    boolean indefinite = n < 0;
    byte[] certsValue = null;
    boolean seenCerts = false;
    byte[] updateValue = null;
    boolean seenUpdate = false;
    byte[] votesValue = null;
    boolean seenVotes = false;
    byte[] proposalsValue = null;
    boolean seenProposals = false;
    // Encounter order of the governance keys: a body whose key 20 precedes key 19 decodes
    // proposals first, the order Governance.fromTxBody meets them in.
    boolean proposalsFirst = false;
    boolean seenGov = false;
    OptionalLong totalCollateral = OptionalLong.empty();
    for (long i = 0; indefinite ? !r.tryReadBreak() : i < n; i++) {
      long key = r.readUInt();
      // readUInt returns a negative long for keys >= 2^63; without the low-end check such a
      // key would wrap through the (int) cast below and alias a small key.
      if (key < 0 || key > Integer.MAX_VALUE) {
        return decodeAuxiliaryLegacy(normalizedBody, protocolMajor, preConway);
      }
      switch ((int) key) {
        case 4 -> {
          if (seenCerts) {
            return decodeAuxiliaryLegacy(normalizedBody, protocolMajor, preConway);
          }
          seenCerts = true;
          certsValue = CborSegments.bytes(r.readRawItem());
        }
        case 6 -> {
          if (seenUpdate) {
            return decodeAuxiliaryLegacy(normalizedBody, protocolMajor, preConway);
          }
          seenUpdate = true;
          if (preConway) {
            updateValue = CborSegments.bytes(r.readRawItem());
          } else {
            r.skipValue();
          }
        }
        case 17 -> {
          if (totalCollateral.isPresent()) {
            throw new IllegalStateException("duplicate transaction_body key 17");
          }
          totalCollateral = OptionalLong.of(r.readUInt());
        }
        case 19 -> {
          if (seenVotes) {
            return decodeAuxiliaryLegacy(normalizedBody, protocolMajor, preConway);
          }
          seenVotes = true;
          votesValue = CborSegments.bytes(r.readRawItem());
          if (!seenGov) {
            seenGov = true;
            proposalsFirst = false;
          }
        }
        case 20 -> {
          if (seenProposals) {
            return decodeAuxiliaryLegacy(normalizedBody, protocolMajor, preConway);
          }
          seenProposals = true;
          proposalsValue = CborSegments.bytes(r.readRawItem());
          if (!seenGov) {
            seenGov = true;
            proposalsFirst = true;
          }
        }
        default -> r.skipValue();
      }
    }
    if (r.hasRemaining()) {
      throw new IllegalStateException("trailing bytes after transaction_body");
    }
    // Decode phase: key 17 was already read during the scan above, so unlike the legacy
    // bundle (collateral last) a body malformed in key 17 and one other part fails here on the
    // key-17 error. Bodies with at most one malformed part fail on the same decoder either way.
    // Governance keeps encounter order (see proposalsFirst): both parts malformed fails on the
    // first-encountered one, as fromTxBody does.
    Optional<UpdateProposals.Update> update = Optional.empty();
    if (preConway && updateValue != null) {
      update = UpdateProposals.updateFromValue(updateValue, protocolMajor);
    }
    List<GenesisDelegations.Certificate> genesis =
        preConway && certsValue != null
            ? GenesisDelegations.certificatesFromValue(certsValue)
            : List.of();
    TxStakeCerts stake = TxStakeCerts.EMPTY;
    DelegationCerts.TxDelegations delegations = DelegationCerts.TxDelegations.EMPTY;
    if (certsValue != null) {
      stake =
          StakeDelegationCerts.decodeCertificates(
              new CborReader(MemorySegment.ofArray(certsValue)));
      delegations =
          DelegationCerts.decodeCertificates(new CborReader(MemorySegment.ofArray(certsValue)));
    }
    Governance.TxGovernance governance =
        Governance.fromBodyParts(votesValue, proposalsValue, proposalsFirst);
    return new AuxiliaryEffects(
        stake, delegations, governance, totalCollateral, update, genesis);
  }

  /**
   * The pre-P1-3 auxiliary bundle: the six legacy per-key decoders over the same body, each
   * walking the whole map on its own. Kept as the exact behavioral oracle for {@link
   * #decodeAuxiliarySinglePass} (equivalence tests and timing baselines) and as its fallback for
   * repeated or out-of-range keys. Package-visible so the tests exercise this exact path.
   *
   * @param normalizedBody the body bytes after {@code TxPartGrammar.normalize(..., BODY)} (each
   *     legacy decoder normalizes idempotently, so passing already-normalized bytes changes
   *     nothing)
   */
  static AuxiliaryEffects decodeAuxiliaryLegacy(
      byte[] normalizedBody, int protocolMajor, boolean preConway) {
    Optional<UpdateProposals.Update> update =
        preConway
            ? UpdateProposals.fromTxBody(normalizedBody, protocolMajor)
            : Optional.empty();
    List<GenesisDelegations.Certificate> genesis =
        preConway ? GenesisDelegations.certificatesOf(normalizedBody) : List.of();
    TxStakeCerts stake = StakeDelegationCerts.fromTxBody(normalizedBody);
    DelegationCerts.TxDelegations delegations = DelegationCerts.fromTxBody(normalizedBody);
    Governance.TxGovernance governance = Governance.fromTxBody(normalizedBody);
    OptionalLong collateral = explicitTotalCollateral(normalizedBody);
    return new AuxiliaryEffects(stake, delegations, governance, collateral, update, genesis);
  }

  /**
   * The witness sets of {@link #apply(Block, List)}, copied: none, or one per transaction of a
   * block of body transactions.
   */
  private static List<byte[]> requireWitnessSets(Block block, List<byte[]> witnessSets) {
    Objects.requireNonNull(witnessSets, "transactionWitnessSets");
    if (witnessSets.isEmpty()) {
      return List.of();
    }
    if (witnessSets.size() != block.transactions().size()) {
      throw new IllegalArgumentException(
          "block has "
              + block.transactions().size()
              + " transactions but "
              + witnessSets.size()
              + " transaction witness sets");
    }
    List<byte[]> copies = new ArrayList<>(witnessSets.size());
    for (int index = 0; index < witnessSets.size(); index++) {
      if (!(block.transactions().get(index) instanceof BodyTransaction)) {
        throw new IllegalArgumentException("a Byron transaction has no transaction witness set");
      }
      copies.add(Objects.requireNonNull(witnessSets.get(index), "transaction witness set").clone());
    }
    return List.copyOf(copies);
  }

  /**
   * The witnesses a pre-Conway transaction is judged by: those of its witness set when the caller
   * supplied one and the transaction carries something a signature authorizes, else none. A
   * transaction that carries neither an update nor a genesis delegation has its witness set left
   * undecoded, and so has one whose scripts failed: neither of the two is folded from it.
   */
  private static GenesisDelegations.Witnesses witnessesOf(
      Block block,
      List<byte[]> witnessSets,
      int index,
      boolean phase2Valid,
      Transaction transaction,
      Optional<UpdateProposals.Update> update,
      List<GenesisDelegations.Certificate> genesisDelegations) {
    boolean needed =
        phase2Valid
            && (!genesisDelegations.isEmpty()
                || update.filter(value -> !value.isEmpty()).isPresent());
    if (!needed || witnessSets.isEmpty()) {
      return GenesisDelegations.Witnesses.notSupplied();
    }
    // A PRE_CONWAY body under an unknown protocol version is read as the last pre-Conway major.
    int major = block.protocolMajor() >= 0 ? block.protocolMajor() : 8;
    return GenesisDelegations.Witnesses.of(transaction.txId(), witnessSets.get(index), major);
  }

  private List<DecodedEffects> decodeTransactions(
      Block block, List<BlockTransaction> arms, List<byte[]> witnessSets) {
    List<DecodedEffects> decoded = new ArrayList<>(arms.size());
    // A Byron transaction may spend an output of an earlier transaction of the same block: the
    // inputs resolve against the UTxO as the block's earlier transactions leave it (Byron UTXO is
    // a fold over the block's transactions in order), not against the UTxO before the block.
    Map<Transaction.Input, Long> byronCreated = new HashMap<>();
    Set<Transaction.Input> byronSpent = new java.util.HashSet<>();
    for (int index = 0; index < arms.size(); index++) {
      BlockTransaction input = arms.get(index);
      if (input instanceof BodyTransaction body) {
        boolean preConway = body.bodyFormat() == LedgerStateEventProjection.BodyFormat.PRE_CONWAY;
        if (!preConway
            && block.protocolMajor() >= DIJKSTRA_MAJOR
            && levels.foldsAsLevels(body.bodyCbor())) {
          decoded.addAll(decodeLevels(block, body));
          continue;
        }
        Transaction transaction = ConwayTx.decodeBody(body.bodyCbor(), preConway);
        byte[] rawBody = body.bodyCbor();
        // P1-3: the six auxiliary per-key decodings below used to walk rawBody six separate
        // times; one shared walk cuts each key's value once (see decodeAuxiliarySinglePass).
        // L1: the update names only parameters of the block's era (its protocol major).
        AuxiliaryEffects auxiliary =
            decodeAuxiliarySinglePass(
                TxPartGrammar.normalize(rawBody, TxPartGrammar.Part.BODY),
                block.protocolMajor(),
                preConway);
        decoded.add(
            new DecodedEffects(
                transaction,
                body.phase2Valid(),
                LedgerTransactionProjection.fromDecodedBody(
                    transaction,
                    rawBody,
                    body.phase2Valid(),
                    projectionDecoderVersion(block.protocolMajor(), preConway)),
                auxiliary.stakeCertificates(),
                auxiliary.voteDelegations(),
                auxiliary.governance(),
                body.phase2Valid()
                    ? LedgerStateEventProjection.fromTransaction(transaction)
                    : LedgerStateEventProjection.Events.EMPTY,
                body.bodyFormat(),
                auxiliary.explicitTotalCollateral(),
                withdrawalDeltas(transaction),
                auxiliary.preConwayUpdate(),
                auxiliary.genesisDelegations(),
                witnessesOf(
                    block,
                    witnessSets,
                    index,
                    body.phase2Valid(),
                    transaction,
                    auxiliary.preConwayUpdate(),
                    auxiliary.genesisDelegations())));
      } else if (input instanceof ByronTransaction byron) {
        // CN34: Byron's UTxO validation takes the inputs as a SET (Validation.hs:227 `S.fromList`),
        // so a repeated input counts once in the fee balance and each copy passes the membership
        // check on its own. Dedupe, keeping first-seen order; never refuse the block for a repeat.
        List<Transaction.Input> inputs =
            byron.inputs().stream()
                .map(value -> new Transaction.Input(value.transactionId(), value.index()))
                .distinct()
                .toList();
        List<Transaction.Output> outputs =
            byron.outputs().stream()
                .map(
                    value ->
                        new Transaction.Output(
                            value.address(), Transaction.Value.ada(value.value().lovelace())))
                .toList();
        long inputCoin = 0L;
        Set<Transaction.Input> unique = new LinkedHashSet<>();
        for (Transaction.Input ref : inputs) {
          unique.add(ref);
          Long coin =
              byronSpent.contains(ref)
                  ? null
                  : byronCreated.containsKey(ref)
                      ? byronCreated.get(ref)
                      : liveOutputCoins.get(ref);
          if (coin == null) {
            throw new IllegalArgumentException(
                "Byron transaction consumes missing live output " + ref);
          }
          inputCoin = Math.addExact(inputCoin, coin);
        }
        byronSpent.addAll(unique);
        for (int out = 0; out < outputs.size(); out++) {
          byronCreated.put(
              new Transaction.Input(byron.transactionId(), out), outputs.get(out).value().coin());
        }
        long outputCoin = 0L;
        for (Transaction.Output output : outputs) {
          outputCoin = Math.addExact(outputCoin, output.value().coin());
        }
        long fee = Math.subtractExact(inputCoin, outputCoin);
        if (fee < 0) {
          throw new IllegalArgumentException("Byron outputs exceed consumed inputs");
        }
        decoded.add(
            new DecodedEffects(
                new Transaction(byron.transactionId(), inputs, outputs, fee),
                true,
                null,
                TxStakeCerts.EMPTY,
                DelegationCerts.TxDelegations.EMPTY,
                Governance.TxGovernance.EMPTY,
                LedgerStateEventProjection.Events.EMPTY,
                null,
                OptionalLong.empty(),
                List.of(),
                Optional.empty(),
                List.of(),
                GenesisDelegations.Witnesses.notSupplied()));
      } else {
        throw new IllegalStateException("unsupported block transaction arm " + input.getClass());
      }
    }
    return List.copyOf(decoded);
  }

  /** The protocol major of the Dijkstra era ({@link #eraForProtocol}). */
  private static final int DIJKSTRA_MAJOR = 12;

  /**
   * The decoder version a projected body is framed at: 12 for a Dijkstra block (protocol major
   * {@code >=} {@link #DIJKSTRA_MAJOR}), the Conway version 9 otherwise — so a Dijkstra pool
   * registration's {@code leios_key} slot is read where the block decoder at 12 admitted it, and
   * the same slot is still refused under a Conway block, with every sub-12 major framed exactly
   * as before. A pre-Conway body likewise keeps the Conway framing it was always projected at
   * ({@link TxPartGrammar#normalize} above is version-neutral either way).
   */
  private static int projectionDecoderVersion(int protocolMajor, boolean preConway) {
    return !preConway && protocolMajor >= DIJKSTRA_MAJOR
        ? TxEnvelope.DIJKSTRA_DECODER_VERSION
        : TxEnvelope.CONWAY_DECODER_VERSION;
  }

  /**
   * Decode a Dijkstra body the level projection folds through its levels (a {@code
   * sub_transactions} hierarchy, or a single level carrying a Dijkstra-only key such as {@code
   * direct_deposits}): one {@link DecodedEffects} per level, sub levels first in wire order and
   * then the parent, which is how the node folds them ({@code LedgerStateTracker.applyHierarchy}).
   * Each level is a transaction of its own for the fold: its own id, its own withdrawals (every
   * level's reach {@code withdrawals()}, once, in fold order), its own certificates and governance
   * (the state threads from level to level), its own projection. Only the parent carries the fee.
   *
   * <p>A hierarchy marked phase-2 invalid folds its parent alone through the ordinary collateral
   * arm (the invalid arm applies no sub level, CN35), as does a single-level body marked invalid.
   * Levels need the W42 generation.
   */
  private List<DecodedEffects> decodeLevels(Block block, BodyTransaction body) {
    // The level rules (a sub level's withdrawal subtracts the declared amount, direct deposits) are
    // the W42 generation's. A projection armed under an earlier generation would fold them with
    // Conway's arithmetic, silently: refuse instead.
    if (!ledger.leiosPrototype().atLeast(LeiosPrototype.W42)) {
      throw new IllegalStateException(
          "a Dijkstra body with levels needs the W42 generation, but this provider was built under "
              + ledger.leiosPrototype());
    }
    List<TxLevelProjection.TxLevel> projected = levels.levelsOf(body.bodyCbor());
    if (!body.phase2Valid() && projected.size() != 1) {
      // CN35: the invalid arm consumes the collateral of the PARENT alone: upstream checks the sub
      // levels but leaves them unapplied (Dijkstra SubUtxo.hs:264-265) and reaches
      // updateUTxOState with the parent only (Dijkstra/Rules/Utxo.hs:457). Fold the fee-bearing
      // parent through the ordinary single-level collateral arm and drop the sub levels.
      projected = projected.stream().filter(TxLevelProjection.TxLevel::feeBearing).toList();
      if (projected.size() != 1) {
        throw new IllegalArgumentException(
            "a phase-2-invalid Dijkstra hierarchy has " + projected.size() + " parent levels");
      }
    }
    boolean valid = body.phase2Valid();
    List<DecodedEffects> decodedLevels = new ArrayList<>(projected.size());
    for (TxLevelProjection.TxLevel level : projected) {
      Transaction transaction = level.tx();
      byte[] rawBody = level.rawBody();
      // P1-3: same single-pass auxiliary decode as ordinary bodies (levels are Dijkstra bodies,
      // never pre-Conway, so no update or genesis delegation is decoded — exactly as before).
      AuxiliaryEffects auxiliary =
          decodeAuxiliarySinglePass(
              TxPartGrammar.normalize(rawBody, TxPartGrammar.Part.BODY),
              block.protocolMajor(),
              false);
      decodedLevels.add(
          new DecodedEffects(
              transaction,
              valid,
              LedgerTransactionProjection.fromDecodedBody(
                  transaction,
                  rawBody,
                  valid,
                  projectionDecoderVersion(block.protocolMajor(), false)),
              auxiliary.stakeCertificates(),
              auxiliary.voteDelegations(),
              auxiliary.governance(),
              valid
                  ? LedgerStateEventProjection.fromTransaction(transaction)
                  : LedgerStateEventProjection.Events.EMPTY,
              body.bodyFormat(),
              auxiliary.explicitTotalCollateral(),
              withdrawalDeltas(transaction),
              Optional.empty(),
              List.of(),
              GenesisDelegations.Witnesses.notSupplied(),
              level.feeBearing()));
    }
    return decodedLevels;
  }

  private static OptionalLong explicitTotalCollateral(byte[] rawBody) {
    CborReader reader = reader(TxPartGrammar.normalize(rawBody, TxPartGrammar.Part.BODY)); // WS75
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

  /**
   * The identity of one delivery of a block: every input of the fold. Without witness sets it is
   * the fingerprint of the block alone, as it always was; with them it also covers each witness
   * set, so a redelivery under other witnesses is not the same delivery.
   */
  private static byte[] blockFingerprint(
      Block block, List<byte[]> witnessSets, List<BlockTransaction> closure) {
    byte[] blockAlone = blockFingerprint(block);
    if (witnessSets.isEmpty() && closure == null) {
      return blockAlone;
    }
    long witnessBytes = 0L;
    for (byte[] witnessSet : witnessSets) {
      witnessBytes += witnessSet.length;
    }
    // The witness-set form keeps its two-element shape; a stated closure widens it to three, so a
    // block's fingerprint with and without a closure statement can never collide. Pre-sized from
    // the parts, like the block form below.
    CborWriter writer =
        new CborWriter(
                writerCapacity(
                    64L + blockAlone.length + witnessBytes + transactionBodiesLength(closure)))
            .writeArrayHeader(closure == null ? 2 : 3)
            .writeBytes(blockAlone);
    writer.writeArrayHeader(witnessSets.size());
    witnessSets.forEach(writer::writeBytes);
    if (closure != null) {
      writeTransactions(writer, closure);
    }
    return sha256(writer.toByteArray());
  }

  /**
   * The sum of the transaction body lengths a fingerprint re-encodes ({@code 0} for a null or
   * Byron-only closure): the pre-size for the fingerprint writer. Byron transactions contribute
   * only their small inline form; over-sizing slightly just leaves slack.
   */
  private static long transactionBodiesLength(List<BlockTransaction> transactions) {
    if (transactions == null) {
      return 0L;
    }
    long bodies = 0L;
    for (BlockTransaction transaction : transactions) {
      if (transaction instanceof BodyTransaction body) {
        bodies += body.bodyCbor().length;
      } else {
        bodies += 128L;
      }
    }
    return bodies + (long) transactions.size() * 32L;
  }

  private static byte[] blockFingerprint(Block block) {
    // One allocation for the whole re-encoding: the fingerprint runs per live block, and the old
    // 64-byte writer doubled through every transaction body. Identical bytes, sized upfront.
    CborWriter writer =
        new CborWriter(writerCapacity(512L + transactionBodiesLength(block.transactions())))
            .writeArrayHeader(9);
    LedgerAccountingProviderCheckpointCodec.writeIdentity(writer, block.chain());
    writer.writeUInt(block.blockNo());
    if (block.parent().isPresent()) {
      writer.writeArrayHeader(1);
      LedgerAccountingProviderCheckpointCodec.writePoint(writer, block.parent().orElseThrow());
    } else {
      writer.writeArrayHeader(0);
    }
    LedgerAccountingProviderCheckpointCodec.writePoint(writer, block.point());
    writer.writeUInt(block.epoch());
    writer.writeUInt(block.protocolMajor() + 1L);
    writer.writeUInt(block.protocolMinor() + 1L);
    LedgerAccountingProviderCheckpointCodec.writeOptionalBytes(writer, block.issuerPoolId());
    writeTransactions(writer, block.transactions());
    return sha256(writer.toByteArray());
  }

  private static void writeTransactions(CborWriter writer, List<BlockTransaction> transactions) {
    writer.writeArrayHeader(transactions.size());
    for (BlockTransaction transaction : transactions) {
      if (transaction instanceof BodyTransaction body) {
        writer
            .writeArrayHeader(4)
            .writeUInt(0)
            .writeBytes(body.bodyCbor())
            .writeBool(body.phase2Valid())
            .writeUInt(body.bodyFormat().ordinal());
      } else if (transaction instanceof ByronTransaction byron) {
        writer.writeArrayHeader(4).writeUInt(1).writeBytes(byron.transactionId());
        writer.writeArrayHeader(byron.inputs().size());
        for (LedgerDryRun.InputRef input : byron.inputs()) {
          writer.writeArrayHeader(2).writeBytes(input.transactionId()).writeUInt(input.index());
        }
        writer.writeArrayHeader(byron.outputs().size());
        for (LedgerTransactionProjection.Output output : byron.outputs()) {
          writer
              .writeArrayHeader(2)
              .writeBytes(output.address())
              .writeUInt(output.value().lovelace());
        }
      }
    }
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

  static void requireSameCore(
      LedgerAccountingProvider legacy, LedgerAccountingProvider supplemental, String sourceLabel) {
    if (!legacy.identity.equals(supplemental.identity)
        || !legacy.frontier.equals(supplemental.frontier)
        || !legacy.configuration.equals(supplemental.configuration)
        || !legacy.era.equals(supplemental.era)
        || legacy.protocolComplete != supplemental.protocolComplete
        || !Arrays.equals(legacy.rawProtocol, supplemental.rawProtocol)
        || !MessageDigest.isEqual(
            GovStateCheckpointCodec.encode(legacy.govState, legacy.voteDelegation),
            GovStateCheckpointCodec.encode(supplemental.govState, supplemental.voteDelegation))
        || !legacy.relation.equals(supplemental.relation)
        || legacy.pendingTreasuryDonation != supplemental.pendingTreasuryDonation
        || !legacy.liveOutputCoins.equals(supplemental.liveOutputCoins)
        || !legacy
            .ledger
            .incrementalStakeByCredential()
            .equals(supplemental.ledger.incrementalStakeByCredential())
        || !legacy
            .ledger
            .incrementalStakeIndex()
            .equals(supplemental.ledger.incrementalStakeIndex())
        || !legacy
            .ledger
            .incrementalStakeByPointer()
            .equals(supplemental.ledger.incrementalStakeByPointer())
        || !legacy
            .ledger
            .incrementalStakePointerIndex()
            .equals(supplemental.ledger.incrementalStakePointerIndex())
        || !MessageDigest.isEqual(
            LedgerStateCheckpointCodec.encode(legacy.ledger.snapshot()),
            LedgerStateCheckpointCodec.encode(supplemental.ledger.snapshot()))) {
      throw new IllegalArgumentException(
          sourceLabel + " core state does not match complete supplemental snapshot");
    }
  }

  private static LedgerAccountingGenesisSeed.Seeded seedGenesis(
      Configuration configuration, GenesisInputs genesisInputs) {
    return LedgerAccountingGenesisSeed.seed(
        "BYRON",
        genesisInputs.byronJson(),
        genesisInputs.shelleyJson(),
        genesisInputs.alonzoJson(),
        genesisInputs.conwayJson(),
        genesisInputs.requiresNetworkMagic(),
        configuration,
        internalSchedule(genesisInputs.epochSchedule()),
        genesisInputs.genesisDirectory(),
        LedgerAccountingGenesisSeed.keepZeroOutputsByDefault());
  }

  private static void requireIdentityGenesis(ChainIdentity identity, GenesisInputs genesisInputs) {
    Objects.requireNonNull(identity, "identity");
    ChainIdentity derived =
        ChainIdentity.fromGenesis(
            identity.network(), identity.networkId(), identity.networkMagic(), genesisInputs);
    if (!MessageDigest.isEqual(identity.genesisHash(), derived.genesisHash())) {
      throw new IllegalArgumentException(
          "chain identity genesis hash does not match the exact genesis inputs");
    }
  }

  private static LedgerAccountingPreConwayState.EpochSchedule internalSchedule(
      EpochSchedule schedule) {
    return new LedgerAccountingPreConwayState.EpochSchedule(
        schedule.transitionEpoch(),
        schedule.transitionSlot(),
        schedule.beforeEpochSlots(),
        schedule.afterEpochSlots());
  }

  private static void requireSnapshotSchedule(
      EpochSchedule schedule, Frontier frontier, long currentEpoch) {
    Point tip =
        frontier
            .point()
            .orElseThrow(
                () -> new IllegalArgumentException("a snapshot-state seed must have a chain tip"));
    if (currentEpoch < 0) {
      throw new IllegalArgumentException("snapshot-state has no current epoch");
    }
    long first = schedule.firstSlotOf(currentEpoch);
    long next = schedule.firstSlotOf(Math.addExact(currentEpoch, 1L));
    if (tip.slot() < first || tip.slot() >= next) {
      throw new IllegalArgumentException(
          "snapshot tip slot "
              + tip.slot()
              + " is outside genesis epoch "
              + currentEpoch
              + " range ["
              + first
              + ", "
              + next
              + ")");
    }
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

  static String requireEra(String era) {
    Objects.requireNonNull(era, "era");
    if (eraOrder(era) < 0) {
      throw new IllegalArgumentException("unsupported accounting era " + era);
    }
    return era;
  }

  private static int eraOrder(String era) {
    return switch (era) {
      case "BYRON" -> 0;
      case "SHELLEY" -> 1;
      case "ALLEGRA" -> 2;
      case "MARY" -> 3;
      case "ALONZO" -> 4;
      case "BABBAGE" -> 5;
      case "CONWAY" -> 6;
      case "DIJKSTRA" -> 7;
      default -> -1;
    };
  }

  /**
   * The accounting era a protocol major belongs to, or {@code null} for an unknown ({@code -1})
   * major. The windows are the ones the canonical era registry ({@code network.protocols.era.Era})
   * publishes; ledger-conway may not depend on that module, so {@code
   * LedgerAccountingProtocolEraTest} checks this table against it for every major.
   *
   * <p>Fails closed (A-ERA): a major whose era this provider does not implement — any major above
   * Dijkstra's (12) — is refused. It must never fall through to Conway, which would fold a later
   * era's block with the Conway rules, silently. Dijkstra's own limits are enforced in {@link
   * #apply(Block, List)}: a body with levels is folded through the pinned {@link TxLevelProjection}
   * (and refused when that projection is the Conway identity, whose decoder does not read it), and
   * the block must state its certified closure.
   *
   * @throws IllegalArgumentException for a major above Dijkstra's window
   */
  static String eraForProtocol(int protocolMajor) {
    if (protocolMajor < 0) {
      return null;
    }
    return switch (protocolMajor) {
      case 0, 1 -> "BYRON";
      case 2 -> "SHELLEY";
      case 3 -> "ALLEGRA";
      case 4 -> "MARY";
      case 5, 6 -> "ALONZO";
      case 7, 8 -> "BABBAGE";
      case 9, 10, 11 -> "CONWAY";
      case 12 -> "DIJKSTRA";
      default ->
          throw new IllegalArgumentException(
              "protocol major "
                  + protocolMajor
                  + " names no era the accounting provider knows; refusing rather than folding it"
                  + " with the Conway rules");
    };
  }

  private static int protocolMajorOf(byte[] rawProtocol) {
    CborReader protocol = reader(rawProtocol);
    long arity = protocol.readArrayHeader();
    int majorIndex =
        switch (Math.toIntExact(arity)) {
          case 18, 25 -> 14;
          case 23, 30, 31 -> 12;
          default ->
              throw new IllegalArgumentException(
                  "unsupported protocol-parameter shape with " + arity + " fields");
        };
    for (int index = 0; index < majorIndex; index++) {
      protocol.skipValue();
    }
    if (arity >= 30) {
      requireArray(protocol, 2, "protocol version");
    }
    return Math.toIntExact(protocol.readUInt());
  }

  private static void validateProtocolVersion(int major, int minor) {
    if ((major == -1) != (minor == -1)) {
      throw new IllegalArgumentException(
          "protocol major and minor must either both be unknown or both be known");
    }
    if (major < -1 || minor < -1) {
      throw new IllegalArgumentException("protocol version components must be non-negative");
    }
  }

  // WB-11 (Astra N4): the major here is the header STAMP. Bean's own Conway blocks stamp
  // major 8, so when S8 wires this provider in, callers judging bean-forged blocks must pass
  // the block's era (arm), not its stamped major — or Conway-format bodies misroute to the
  // PRE_CONWAY branch below.
  private static void validateTransactionArms(
      int protocolMajor, List<BlockTransaction> transactions) {
    for (BlockTransaction transaction : transactions) {
      Objects.requireNonNull(transaction, "transaction");
      if (protocolMajor < 0) {
        if (transaction instanceof ByronTransaction) {
          throw new IllegalArgumentException(
              "unknown protocol cannot safely identify a Byron transaction");
        }
        continue;
      }
      if (protocolMajor <= 1) {
        if (!(transaction instanceof ByronTransaction)) {
          throw new IllegalArgumentException("Byron protocol requires explicit Byron transactions");
        }
      } else if (protocolMajor <= 8) {
        if (!(transaction instanceof BodyTransaction body)
            || body.bodyFormat() != LedgerStateEventProjection.BodyFormat.PRE_CONWAY) {
          throw new IllegalArgumentException(
              "pre-Conway protocol requires PRE_CONWAY body transactions");
        }
      } else if (!(transaction instanceof BodyTransaction body)
          || body.bodyFormat() != LedgerStateEventProjection.BodyFormat.CONWAY) {
        throw new IllegalArgumentException("Conway protocol requires CONWAY body transactions");
      }
    }
  }

  private static Credential internalCredential(LedgerStateEventProjection.Credential credential) {
    return new Credential(credential.script(), credential.hash());
  }

  private static LedgerStateEventProjection.Credential neutralCredential(Credential credential) {
    return new LedgerStateEventProjection.Credential(credential.isScript(), credential.hash());
  }

  /**
   * Entry counts at and above which the sorted reward-delta emission switches from {@link
   * Arrays#sort} to {@link Arrays#parallelSort}. Both are deterministic for the total {@link
   * #CREDENTIAL_ORDER} over distinct map keys; the parallel path only engages on mainnet-scale
   * updates (hundreds of thousands of credentials) where it wins by multiples.
   */
  private static final int REWARD_SORT_PARALLEL_THRESHOLD = 1 << 15;

  /**
   * One boundary's reward deltas from the reward update's credential map. With a {@code null}
   * consumer this is the historical emission: the deltas sorted by credential ({@link
   * #CREDENTIAL_ORDER}), built from a flat array sort with no stream, collector, or
   * per-comparison allocation. With a consumer each delta is delivered to it in ledger-map
   * iteration order and the returned list is empty (P1-2 zero-list streaming: the ~1M-entry list
   * is never allocated; the streamed multiset is exactly the sorted path's). Package-visible so
   * the equivalence tests exercise this exact path.
   */
  static List<RewardDelta> emitRewardDeltas(
      Map<Credential, Long> rewardMap, RewardDeltaConsumer rewardConsumer) {
    if (rewardMap.isEmpty()) {
      return List.of();
    }
    if (rewardConsumer != null) {
      for (Map.Entry<Credential, Long> entry : rewardMap.entrySet()) {
        rewardConsumer.accept(neutralCredential(entry.getKey()), entry.getValue());
      }
      return List.of();
    }
    @SuppressWarnings("unchecked")
    Map.Entry<Credential, Long>[] entries =
        rewardMap.entrySet().toArray(new Map.Entry[0]);
    Comparator<Map.Entry<Credential, Long>> byCredential =
        (left, right) -> CREDENTIAL_ORDER.compare(left.getKey(), right.getKey());
    if (entries.length >= REWARD_SORT_PARALLEL_THRESHOLD) {
      Arrays.parallelSort(entries, byCredential);
    } else {
      Arrays.sort(entries, byCredential);
    }
    List<RewardDelta> emitted = new ArrayList<>(entries.length);
    for (Map.Entry<Credential, Long> entry : entries) {
      emitted.add(new RewardDelta(neutralCredential(entry.getKey()), entry.getValue()));
    }
    return Collections.unmodifiableList(emitted);
  }

  private static LedgerGovernanceProjection.ActionId neutralActionId(GovActionId actionId) {
    return new LedgerGovernanceProjection.ActionId(actionId.txId(), actionId.index());
  }

  private static List<WithdrawalDelta> withdrawalDeltas(Transaction transaction) {
    List<WithdrawalDelta> withdrawals = new ArrayList<>(transaction.withdrawalEntries().size());
    for (Transaction.Withdrawal withdrawal : transaction.withdrawalEntries()) {
      byte[] reward = withdrawal.rewardAccount();
      if (reward.length != 29) {
        throw new IllegalArgumentException("reward account must be 29 bytes");
      }
      int kind = Byte.toUnsignedInt(reward[0]) >>> 4;
      if (kind != 0xe && kind != 0xf) {
        throw new IllegalArgumentException("unsupported reward-account credential kind");
      }
      withdrawals.add(
          new WithdrawalDelta(
              new LedgerStateEventProjection.Credential(
                  kind == 0xf, Arrays.copyOfRange(reward, 1, reward.length)),
              withdrawal.coin()));
    }
    return List.copyOf(withdrawals);
  }

  private OptionalLong optimalPoolCount() {
    return protocolUIntAt(8);
  }

  private OptionalLong protocolUIntAt(int field) {
    if (rawProtocol == null) {
      return OptionalLong.empty();
    }
    CborReader protocol = reader(rawProtocol);
    long arity = protocol.readArrayHeader();
    if (arity >= 0 && arity <= field) {
      return OptionalLong.empty();
    }
    for (int index = 0; index < field; index++) {
      protocol.skipValue();
    }
    return OptionalLong.of(protocol.readUInt());
  }

  private long requireProtocolUInt(int field, String label) {
    OptionalLong value = protocolUIntAt(field);
    if (value.isEmpty()) {
      throw new IllegalStateException(
          "exact " + label + " is absent from the current protocol parameters");
    }
    return value.orElseThrow();
  }

  private static CborReader reader(byte[] value) {
    return new CborReader(MemorySegment.ofArray(value));
  }

  private static byte[] copy(byte[] value) {
    return value == null ? null : value.clone();
  }

  private static byte[] sha256(byte[] value) {
    return LedgerAccountingCheckpointCodec.sha256(value);
  }

  // Package-private: also called from LedgerAccountingProviderCheckpointCodec's field readers.
  static void requireArray(CborReader reader, long expected, String label) {
    long actual = reader.readArrayHeader();
    if (actual != expected) {
      throw new IllegalStateException(label + " expected " + expected + " fields, got " + actual);
    }
  }

  static void requireConsumed(CborReader reader, String label) {
    if (reader.hasRemaining()) {
      throw new IllegalStateException(label + " has trailing data");
    }
  }

  private record DecodedEffects(
      Transaction transaction,
      boolean valid,
      LedgerTransactionProjection.TransactionView projection,
      TxStakeCerts stakeCertificates,
      DelegationCerts.TxDelegations voteDelegations,
      Governance.TxGovernance governance,
      LedgerStateEventProjection.Events events,
      LedgerStateEventProjection.BodyFormat bodyFormat,
      OptionalLong explicitTotalCollateral,
      List<WithdrawalDelta> withdrawals,
      Optional<UpdateProposals.Update> preConwayUpdate,
      List<GenesisDelegations.Certificate> genesisDelegations,
      GenesisDelegations.Witnesses witnesses,
      boolean feeBearing) {

    /** A top-level (fee-bearing) transaction, as every pre-Dijkstra transaction is. */
    DecodedEffects(
        Transaction transaction,
        boolean valid,
        LedgerTransactionProjection.TransactionView projection,
        TxStakeCerts stakeCertificates,
        DelegationCerts.TxDelegations voteDelegations,
        Governance.TxGovernance governance,
        LedgerStateEventProjection.Events events,
        LedgerStateEventProjection.BodyFormat bodyFormat,
        OptionalLong explicitTotalCollateral,
        List<WithdrawalDelta> withdrawals,
        Optional<UpdateProposals.Update> preConwayUpdate,
        List<GenesisDelegations.Certificate> genesisDelegations,
        GenesisDelegations.Witnesses witnesses) {
      this(
          transaction,
          valid,
          projection,
          stakeCertificates,
          voteDelegations,
          governance,
          events,
          bodyFormat,
          explicitTotalCollateral,
          withdrawals,
          preConwayUpdate,
          genesisDelegations,
          witnesses,
          true);
    }
  }

  /**
   * S6: the lifetime prior maps and inserted sets stay mutable between the snapshot and the journal
   * push: the boundary merge records exactly the keys it touches. Afterwards they are only read
   * (restore, measurement). The provider is single-writer, so this is safe.
   */
  private record LocalUndo(
      Frontier appliedFrontier,
      String era,
      Frontier frontier,
      long txThisEpoch,
      Map<String, Long> lifetimeBlocks,
      Set<String> lifetimeBlockInserted,
      Map<String, Long> lifetimePoolRewards,
      Set<String> lifetimeRewardInserted,
      byte[] rawProtocol,
      boolean protocolComplete,
      GovState govState,
      VoteDelegationState voteDelegation,
      GovRelation relation,
      LedgerAccountingGovernanceState governanceState,
      byte[] lastBlockFingerprint,
      long pendingTreasuryDonation,
      Optional<Pots> pots,
      long rewardFeeSnapshot,
      long poolDeposit,
      long govActionLifetime,
      LedgerAccountingPreConwayState.Snapshot preConwaySnapshot,
      LedgerAccountingRewardPulser rewardPulser,
      Map<Transaction.Input, Long> priorOutputCoins,
      Set<Transaction.Input> absentOutputCoins) {

    private LocalUndo {
      // S6: rawProtocol and lastBlockFingerprint are kept by reference (diff) or copied once at
      // the call site (legacy copy mode): no copy here. The accessors below still hand out owned
      // copies, keeping the class's copy-out contract.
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

    /**
     * Derive the checkpoint identity from the exact network coordinates and genesis inputs.
     *
     * <p>The digest is domain-separated canonical CBOR, so consumers never invent an otherwise
     * unavailable genesis-hash literal.
     */
    public static ChainIdentity fromGenesis(
        String network, int networkId, long networkMagic, GenesisInputs genesisInputs) {
      Objects.requireNonNull(genesisInputs, "genesisInputs");
      long genesisMagic =
          LedgerAccountingGenesisSeed.parseByronProtocolMagic(genesisInputs.byronJson());
      if (networkMagic != genesisMagic) {
        throw new IllegalArgumentException(
            "networkMagic "
                + networkMagic
                + " does not match Byron genesis protocolMagic "
                + genesisMagic);
      }
      // T19: RequiresMagic is a genesis input and is bound as a tenth item; RequiresNoMagic
      // keeps the nine-item digest every existing identity was derived with.
      boolean requiresMagic =
          genesisInputs.requiresNetworkMagic() == RequiresNetworkMagic.REQUIRES_MAGIC;
      CborWriter identity =
          new CborWriter()
              .writeArrayHeader(requiresMagic ? 10 : 9)
              .writeText("bean-ledger-accounting-chain-identity-v1")
              .writeText(Objects.requireNonNull(network, "network"))
              .writeUInt(networkId)
              .writeUInt(networkMagic)
              .writeText(genesisInputs.byronJson())
              .writeText(genesisInputs.shelleyJson())
              .writeText(genesisInputs.alonzoJson())
              .writeText(genesisInputs.conwayJson());
      EpochSchedule schedule = genesisInputs.epochSchedule();
      identity
          .writeArrayHeader(4)
          .writeUInt(schedule.transitionEpoch())
          .writeUInt(schedule.transitionSlot())
          .writeUInt(schedule.beforeEpochSlots())
          .writeUInt(schedule.afterEpochSlots());
      if (requiresMagic) {
        identity.writeText("RequiresMagic");
      }
      return new ChainIdentity(network, networkId, networkMagic, sha256(identity.toByteArray()));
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

  /**
   * Piecewise-constant epoch schedule spanning one hard-fork transition. The transition slot is the
   * first slot of {@code transitionEpoch}.
   */
  public record EpochSchedule(
      long transitionEpoch, long transitionSlot, long beforeEpochSlots, long afterEpochSlots) {

    public EpochSchedule {
      if (transitionEpoch < 0 || transitionSlot < 0) {
        throw new IllegalArgumentException("epoch transition coordinates must be non-negative");
      }
      if (beforeEpochSlots <= 0 || afterEpochSlots <= 0) {
        throw new IllegalArgumentException("epoch lengths must be positive");
      }
      long impliedPrefix = Math.multiplyExact(transitionEpoch, beforeEpochSlots);
      if (impliedPrefix != transitionSlot) {
        throw new IllegalArgumentException(
            "transition slot "
                + transitionSlot
                + " does not equal transitionEpoch * beforeEpochSlots "
                + impliedPrefix);
      }
    }

    long firstSlotOf(long epoch) {
      if (epoch < 0) {
        throw new IllegalArgumentException("epoch must be non-negative");
      }
      if (epoch < transitionEpoch) {
        return Math.multiplyExact(epoch, beforeEpochSlots);
      }
      return Math.addExact(
          transitionSlot, Math.multiplyExact(epoch - transitionEpoch, afterEpochSlots));
    }
  }

  /**
   * The Byron {@code RequiresNetworkMagic} setting of the node configuration, which is not part of
   * any genesis document: cardano-node reads it from the configuration key {@code
   * RequiresNetworkMagic}, {@code RequiresNoMagic} when the key is absent ({@code
   * cardano-node/src/Cardano/Node/Configuration/POM.hs:598-599}), into the Byron {@code
   * configReqNetMagic} ({@code Cardano/Node/Protocol/Byron.hs:92-99}; cardano-ledger {@code
   * eras/byron/ledger/impl/src/Cardano/Chain/Genesis/Config.hs:81, :106-110} at {@code a8202cd7f3}
   * and at {@code cardano-ledger-conway-1.22.1.0}).
   *
   * <p>T19: it decides the network magic of the AVVM redeem addresses of the genesis UTxO, {@code
   * makeNetworkMagic (configProtocolMagic config)} ({@code Chain/UTxO/GenesisUTxO.hs:22-28}, {@code
   * Chain/Common/NetworkMagic.hs:80-83}, both revisions): with {@code RequiresMagic} each address
   * carries the protocol magic as its attribute 2, with {@code RequiresNoMagic} it carries none.
   */
  public enum RequiresNetworkMagic {
    REQUIRES_NO_MAGIC,
    REQUIRES_MAGIC;

    /**
     * The setting a node configuration's {@code RequiresNetworkMagic} value names, {@code null}
     * when the key is absent. The words are those of the setting's JSON reader ({@code
     * eras/byron/crypto/src/Cardano/Crypto/ProtocolMagic.hs:136-150}, both revisions); any other
     * value is refused.
     */
    public static RequiresNetworkMagic fromNodeConfig(String value) {
      if (value == null) {
        return REQUIRES_NO_MAGIC;
      }
      return switch (value) {
        case "RequiresNoMagic", "NMMustBeNothing" -> REQUIRES_NO_MAGIC;
        case "RequiresMagic", "NMMustBeJust" -> REQUIRES_MAGIC;
        default ->
            throw new IllegalArgumentException(
                "RequiresNetworkMagic must be RequiresNoMagic or RequiresMagic: " + value);
      };
    }
  }

  /**
   * Exact immutable genesis inputs used to create and later prove a provider checkpoint: the four
   * genesis documents, the epoch schedule, and the node configuration's {@link
   * RequiresNetworkMagic} (T19), which the Byron genesis UTxO depends on, and the directory beside
   * the genesis files (X17 b), which an {@code extraConfig.initialFunds} {@code "file"} is read
   * from. The file is bound to the identity by the hash the Shelley genesis names for it.
   *
   * @param genesisDirectory the directory of the genesis files, or {@code null} when there is none
   *     (a genesis that names an initial funds file is then refused)
   */
  public record GenesisInputs(
      String byronJson,
      String shelleyJson,
      String alonzoJson,
      String conwayJson,
      EpochSchedule epochSchedule,
      RequiresNetworkMagic requiresNetworkMagic,
      java.nio.file.Path genesisDirectory) {

    public GenesisInputs {
      byronJson = requireJson(byronJson, "byronJson");
      shelleyJson = requireJson(shelleyJson, "shelleyJson");
      alonzoJson = requireJson(alonzoJson, "alonzoJson");
      conwayJson = requireJson(conwayJson, "conwayJson");
      Objects.requireNonNull(epochSchedule, "epochSchedule");
      Objects.requireNonNull(requiresNetworkMagic, "requiresNetworkMagic");
    }

    /** The inputs with a {@code RequiresNetworkMagic} and no genesis directory. */
    public GenesisInputs(
        String byronJson,
        String shelleyJson,
        String alonzoJson,
        String conwayJson,
        EpochSchedule epochSchedule,
        RequiresNetworkMagic requiresNetworkMagic) {
      this(
          byronJson,
          shelleyJson,
          alonzoJson,
          conwayJson,
          epochSchedule,
          requiresNetworkMagic,
          null);
    }

    /**
     * The inputs of a node whose configuration does not set {@code RequiresNetworkMagic}: {@link
     * RequiresNetworkMagic#REQUIRES_NO_MAGIC}, as cardano-node reads it then.
     */
    public GenesisInputs(
        String byronJson,
        String shelleyJson,
        String alonzoJson,
        String conwayJson,
        EpochSchedule epochSchedule) {
      this(
          byronJson,
          shelleyJson,
          alonzoJson,
          conwayJson,
          epochSchedule,
          RequiresNetworkMagic.REQUIRES_NO_MAGIC);
    }

    private static String requireJson(String value, String label) {
      Objects.requireNonNull(value, label);
      if (value.isBlank()) {
        throw new IllegalArgumentException(label + " must not be blank");
      }
      return value;
    }
  }

  /**
   * Exact non-ledger counters required when importing a legacy accounting checkpoint.
   *
   * <p>Pending treasury donation is deliberately absent: legacy checkpoints did not source it, so
   * conversion retains the exact value decoded from the supplemental node snapshot.
   */
  public record LegacyAccumulators(
      long txThisEpoch, Map<String, Long> lifetimeBlocks, Map<String, Long> lifetimePoolRewards) {

    public LegacyAccumulators {
      if (txThisEpoch < 0) {
        throw new IllegalArgumentException("legacy accounting counters must be non-negative");
      }
      lifetimeBlocks = nonNegativeStringLongMap(lifetimeBlocks, "lifetimeBlocks");
      lifetimePoolRewards = nonNegativeStringLongMap(lifetimePoolRewards, "lifetimePoolRewards");
    }

    private static Map<String, Long> nonNegativeStringLongMap(
        Map<String, Long> values, String label) {
      Objects.requireNonNull(values, label);
      Map<String, Long> copy = new LinkedHashMap<>();
      values.forEach(
          (key, value) -> {
            if (key == null || key.isBlank() || value == null || value < 0) {
              throw new IllegalArgumentException(label + " contains an invalid entry");
            }
            copy.put(key, value);
          });
      return Map.copyOf(copy);
    }
  }

  /** One transaction arm accepted by the accounting fold. */
  public sealed interface BlockTransaction permits BodyTransaction, ByronTransaction {}

  /**
   * A Shelley-family transaction body paired with its phase-2 result and decoder format. Its
   * witness set is not part of it: a block carries the witness sets beside the bodies, and so does
   * {@link #apply(Block, List)}.
   */
  public record BodyTransaction(
      byte[] bodyCbor, boolean phase2Valid, LedgerStateEventProjection.BodyFormat bodyFormat)
      implements BlockTransaction {

    public BodyTransaction {
      bodyCbor = Objects.requireNonNull(bodyCbor, "bodyCbor").clone();
      Objects.requireNonNull(bodyFormat, "bodyFormat");
    }

    @Override
    public byte[] bodyCbor() {
      return bodyCbor.clone();
    }
  }

  /** A Byron transaction represented without pretending that it has Shelley witnesses. */
  public record ByronTransaction(
      byte[] transactionId,
      List<LedgerDryRun.InputRef> inputs,
      List<LedgerTransactionProjection.Output> outputs)
      implements BlockTransaction {

    public ByronTransaction {
      transactionId = Objects.requireNonNull(transactionId, "transactionId").clone();
      inputs = List.copyOf(Objects.requireNonNull(inputs, "inputs"));
      outputs = List.copyOf(Objects.requireNonNull(outputs, "outputs"));
      if (transactionId.length != 32) {
        throw new IllegalArgumentException("Byron transaction id must be 32 bytes");
      }
      for (LedgerTransactionProjection.Output output : outputs) {
        if (output.address().length == 0) {
          throw new IllegalArgumentException("Byron output address must not be empty");
        }
        if (!output.value().assets().isEmpty()) {
          throw new IllegalArgumentException("Byron output cannot contain multi-assets");
        }
      }
    }

    @Override
    public byte[] transactionId() {
      return transactionId.clone();
    }
  }

  /** One ordered block input; every byte array is copied at construction and access. */
  public record Block(
      ChainIdentity chain,
      long blockNo,
      Optional<Point> parent,
      Point point,
      long epoch,
      int protocolMajor,
      int protocolMinor,
      byte[] issuerPoolId,
      List<BlockTransaction> transactions) {

    public Block {
      Objects.requireNonNull(chain, "chain");
      parent = parent == null ? Optional.empty() : parent;
      Objects.requireNonNull(point, "point");
      Objects.requireNonNull(transactions, "transactions");
      if (blockNo < 0 || epoch < 0) {
        throw new IllegalArgumentException("blockNo and epoch must be non-negative");
      }
      validateProtocolVersion(protocolMajor, protocolMinor);
      if (issuerPoolId != null && issuerPoolId.length != 28) {
        throw new IllegalArgumentException(
            "issuerPoolId must be 28 bytes, was " + issuerPoolId.length);
      }
      issuerPoolId = copy(issuerPoolId);
      transactions = List.copyOf(transactions);
      validateTransactionArms(protocolMajor, transactions);
    }

    @Override
    public byte[] issuerPoolId() {
      return copy(issuerPoolId);
    }
  }

  /** One exact live UTxO output used to seed the continuable per-output stake index. */
  public record UtxoSeed(LedgerDryRun.InputRef input, LedgerTransactionProjection.Output output) {

    public UtxoSeed {
      Objects.requireNonNull(input, "input");
      Objects.requireNonNull(output, "output");
      if (output.address().length == 0) {
        throw new IllegalArgumentException("seed output address must not be empty");
      }
    }
  }

  /**
   * Candidate boundary result; the installed flag records monitor versus enforce behavior. {@code
   * rewardDeltas} is in credential order under the default {@link #apply(Block, List, List)}
   * emission, and empty when a {@link RewardDeltaConsumer} is supplied (zero-list streaming: the
   * deltas were delivered to the consumer instead — the same multiset).
   */
  public record BoundaryResult(
      long enteredEpoch,
      ProtocolIdentity candidateProtocol,
      List<LedgerGovernanceProjection.ActionId> enactedActionIds,
      List<LedgerGovernanceProjection.ActionId> expiredActionIds,
      boolean installed,
      EpochView completedEpoch,
      List<RewardDelta> rewardDeltas) {

    public BoundaryResult {
      Objects.requireNonNull(candidateProtocol, "candidateProtocol");
      enactedActionIds = List.copyOf(enactedActionIds);
      expiredActionIds = List.copyOf(expiredActionIds);
      Objects.requireNonNull(completedEpoch, "completedEpoch");
      rewardDeltas = List.copyOf(rewardDeltas);
    }
  }

  /** Result of one block fold. */
  public record ApplyResult(
      StateView state,
      List<BoundaryResult> boundaries,
      List<WithdrawalDelta> withdrawals,
      List<LedgerTransactionProjection.TransactionView> transactions) {

    public ApplyResult {
      Objects.requireNonNull(state, "state");
      boundaries = List.copyOf(boundaries);
      withdrawals = List.copyOf(withdrawals);
      transactions = List.copyOf(transactions);
    }
  }

  /**
   * Result of one settled block fold ({@link #applySettled}): the same boundaries, withdrawals
   * and transaction views {@link #apply} would return, without the per-block {@link StateView}
   * snapshot. Backfill loops that apply thousands of blocks per second read the tip from {@link
   * #frontier()}, {@link #currentEpoch()} and {@link #era()} instead of paying a {@code
   * Map.copyOf(blocksThisEpoch)} and a protocol hash per block.
   */
  public record SettledApplyResult(
      Frontier frontier,
      String era,
      long currentEpoch,
      List<BoundaryResult> boundaries,
      List<WithdrawalDelta> withdrawals,
      List<LedgerTransactionProjection.TransactionView> transactions) {

    public SettledApplyResult {
      Objects.requireNonNull(frontier, "frontier");
      era = requireEra(era);
      boundaries = List.copyOf(boundaries);
      withdrawals = List.copyOf(withdrawals);
      transactions = List.copyOf(transactions);
    }

    /** Convenience view of the frontier point; empty only at origin. */
    public Optional<Point> tip() {
      return frontier.point();
    }
  }

  /**
   * The shared fold outcome behind {@link #apply} and {@link #applySettled}: what the fold
   * computed, before each posture wraps it in its own result snapshot.
   */
  private record FoldOutcome(
      Frontier appliedFrontier,
      String era,
      long currentEpoch,
      List<BoundaryResult> boundaries,
      List<WithdrawalDelta> withdrawals,
      List<LedgerTransactionProjection.TransactionView> transactions) {

    /** An empty outcome at the current tip: a redelivery that refolds nothing. */
    static FoldOutcome emptyAt(Frontier tip, String era, long currentEpoch) {
      return new FoldOutcome(tip, era, currentEpoch, List.of(), List.of(), List.of());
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
      Long govActionDeposit,
      OptionalLong optimalPoolCount) {

    public ProtocolView {
      Objects.requireNonNull(identity, "identity");
    }
  }

  /** Immutable ada pots. */
  public record PotsView(long treasury, long reserves, long fees) {}

  /** One ordered withdrawal emitted only by the block that contains it. */
  public record WithdrawalDelta(LedgerStateEventProjection.Credential credential, long amount) {

    public WithdrawalDelta {
      Objects.requireNonNull(credential, "credential");
      if (amount < 0) {
        throw new IllegalArgumentException("withdrawal amount must be non-negative");
      }
    }
  }

  /**
   * A per-credential reward-delta sink for {@link #apply(Block, List, List, RewardDeltaConsumer)}.
   * Indexers that persist deltas into an order-insensitive store supply one to skip the
   * credential sort; the delivered multiset is exactly the default emission's. Every delivery is
   * provisional until the {@code apply} / {@code applySettled} call returns normally: a later
   * failure in the same block leaves delivered deltas uncommitted, and a retry resends them.
   */
  @FunctionalInterface
  public interface RewardDeltaConsumer {
    /**
     * Receives one epoch-boundary reward credit, in ledger-map iteration order (unsorted). Called
     * once per credited credential of each boundary the applied block crosses, before {@link
     * #apply(Block, List, List, RewardDeltaConsumer)} returns.
     */
    void accept(LedgerStateEventProjection.Credential credential, long amount);
  }

  /**
   * One reward credit emitted at an epoch boundary. Ordered by credential under the default
   * emission; see {@link BoundaryResult} when a {@link RewardDeltaConsumer} is supplied.
   */
  public record RewardDelta(LedgerStateEventProjection.Credential credential, long amount) {

    public RewardDelta {
      Objects.requireNonNull(credential, "credential");
      if (amount < 0) {
        throw new IllegalArgumentException("reward amount must be non-negative");
      }
    }
  }

  /** Accounting totals for the epoch completed by a boundary. */
  public record EpochView(
      long epoch,
      PotsView pots,
      long totalActiveStake,
      int poolCount,
      long rewardsPaid,
      Map<String, Long> activeStakePerPool,
      Map<String, Long> blocksPerPool,
      long transactions) {

    public EpochView {
      Objects.requireNonNull(pots, "pots");
      activeStakePerPool = Map.copyOf(activeStakePerPool);
      blocksPerPool = Map.copyOf(blocksPerPool);
    }
  }

  /** Current accounting for a pool without operational metadata. */
  public record CurrentPoolView(
      byte[] poolId,
      long delegatedStake,
      long ownerDelegatedStake,
      OptionalLong setSnapshotStake,
      OptionalLong optimalPoolCount) {

    public CurrentPoolView {
      poolId = Objects.requireNonNull(poolId, "poolId").clone();
      setSnapshotStake = setSnapshotStake == null ? OptionalLong.empty() : setSnapshotStake;
      optimalPoolCount = optimalPoolCount == null ? OptionalLong.empty() : optimalPoolCount;
    }

    @Override
    public byte[] poolId() {
      return poolId.clone();
    }
  }

  /** Current constitutional-committee accounting state. */
  public record CommitteeView(
      boolean present,
      OptionalLong currentEpoch,
      RationalView threshold,
      List<CommitteeMemberView> members) {

    public CommitteeView {
      currentEpoch = currentEpoch == null ? OptionalLong.empty() : currentEpoch;
      Objects.requireNonNull(threshold, "threshold");
      members = List.copyOf(members);
    }
  }

  /** One constitutional-committee member. */
  public record CommitteeMemberView(
      LedgerStateEventProjection.Credential cold,
      Optional<LedgerStateEventProjection.Credential> hot,
      long termEpoch,
      boolean resigned) {

    public CommitteeMemberView {
      Objects.requireNonNull(cold, "cold");
      hot = hot == null ? Optional.empty() : hot;
    }
  }

  /** Current ratification ratios for one governance action. */
  public record ActionTallyView(
      LedgerGovernanceProjection.ActionId actionId,
      RationalView drep,
      RationalView spo,
      Optional<RationalView> committee) {

    public ActionTallyView {
      Objects.requireNonNull(actionId, "actionId");
      Objects.requireNonNull(drep, "drep");
      Objects.requireNonNull(spo, "spo");
      committee = committee == null ? Optional.empty() : committee;
    }
  }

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
      LedgerStateEventProjection.Credential credential,
      boolean registered,
      long utxoStake,
      long rewards) {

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
