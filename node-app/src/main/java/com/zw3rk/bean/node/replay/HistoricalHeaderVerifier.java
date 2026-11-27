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
package com.zw3rk.bean.node.replay;

import com.zw3rk.bean.consensus.EpochBoundaries;
import com.zw3rk.bean.consensus.GenesisVrfReplay;
import com.zw3rk.bean.consensus.HeaderValidator;
import com.zw3rk.bean.consensus.LeaderElection;
import com.zw3rk.bean.consensus.PraosHeader;
import com.zw3rk.bean.consensus.SegwitBlock;
import com.zw3rk.bean.consensus.TPraosHeader;
import com.zw3rk.bean.consensus.TPraosHeaderVerify;
import com.zw3rk.bean.consensus.TPraosVrf;
import com.zw3rk.bean.consensus.runtime.ImmutableChunk;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.Nonce;
import com.zw3rk.bean.ledger.conway.PraosNonces;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.node.genesis.ShelleyGenesis;
import java.io.IOException;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;

/**
 * Stateful, from-genesis header verification for Preview's TPraos Alonzo and Praos Babbage blocks.
 * This component validates the consensus header and the committed block-body bytes. Ledger
 * transition validity remains the caller's responsibility.
 *
 * <p>Every candidate requires a complete epoch context from its candidate parent: the dynamic
 * epoch number, decentralisation parameter, active-slot coefficient, current genesis-delegation
 * map, and a complete lookup of the candidate issuer in the stake distribution. An omitted context
 * fails closed. Genesis delegation and stake state are separate because active overlay slots do
 * not consult the stake distribution, while stake slots require a present pool and its registered
 * VRF-key hash.
 *
 * <p>The supported chain starts at Preview block 0 / slot 0. Block acceptance advances the nonce
 * fold and chain point together; rejected candidates leave both unchanged. {@link #checkpoint} and
 * {@link #restore} let a caller validate competing branches from the exact same candidate parent.
 */
public final class HistoricalHeaderVerifier {
  public enum Failure {
    NONE,
    MISSING_EPOCH_CONTEXT,
    MISSING_GENESIS_DELEGATION_STATE,
    MISSING_STAKE_LOOKUP,
    MISSING_OPCERT_COUNTER_STATE,
    EPOCH_CONTEXT_MISMATCH,
    ERA_CONTEXT_MISMATCH,
    UNSUPPORTED_ERA,
    UNSUPPORTED_PARAMETERS,
    MALFORMED_BLOCK,
    CHAIN_CONTINUITY,
    BODY_COMMITMENT,
    OPCERT_COUNTER,
    VRF_KEY_UNKNOWN,
    VRF_KEY_BINDING,
    KES_OR_VRF,
    LEADERSHIP,
    NONCE_REPLAY
  }

  /** The candidate's exact parent state inputs for its own epoch and issuer. */
  public record EpochInputs(
      long epoch,
      int expectedEraTag,
      Ratio decentralisation,
      Ratio activeSlotCoeff,
      boolean genesisDelegationStateComplete,
      Map<String, ShelleyGenesis.GenDelegate> genesisDelegates,
      boolean stakeLookupComplete,
      Optional<ProducerStake> producerStake,
      boolean opcertCounterLookupComplete,
      OptionalLong previousOcertCounter) {
    public EpochInputs {
      if (decentralisation == null
          || activeSlotCoeff == null
          || genesisDelegates == null
          || producerStake == null
          || previousOcertCounter == null) {
        throw new IllegalArgumentException("epoch consensus inputs must be explicit");
      }
      genesisDelegates = Map.copyOf(genesisDelegates);
    }
  }

  /** Issuer's entry in the candidate epoch's active stake distribution. */
  public record ProducerStake(Ratio sigma, byte[] registeredVrfKeyHash) {
    public ProducerStake {
      if (sigma == null || registeredVrfKeyHash == null || registeredVrfKeyHash.length != 32) {
        throw new IllegalArgumentException("producer stake and 32-byte VRF key hash are required");
      }
      registeredVrfKeyHash = registeredVrfKeyHash.clone();
    }

    @Override
    public byte[] registeredVrfKeyHash() {
      return registeredVrfKeyHash.clone();
    }
  }

  public record HeaderRequest(
      int eraTag, long epoch, long slot, long opcertCounter, String issuerKeyHash) {}

  @FunctionalInterface
  public interface EpochInputsProvider {
    Optional<EpochInputs> forCandidate(HeaderRequest request);
  }

  public record ChainPoint(int eraTag, long blockNo, long slot, byte[] headerHash) {
    public ChainPoint {
      headerHash = headerHash.clone();
    }

    @Override
    public byte[] headerHash() {
      return headerHash.clone();
    }
  }

  public record Result(Failure failure, String detail, Optional<ChainPoint> point) {
    public boolean accepted() {
      return failure == Failure.NONE;
    }
  }

  /** Opaque candidate-parent snapshot for rollback and branch replay. */
  public static final class Checkpoint {
    private final Object owner;
    private final GenesisVrfReplay.State nonceState;
    private final ChainPoint point;

    private Checkpoint(Object owner, GenesisVrfReplay.State nonceState, ChainPoint point) {
      this.owner = owner;
      this.nonceState = nonceState;
      this.point = point;
    }
  }

  private final Object identity = new Object();
  private final ShelleyGenesis genesis;
  private final EpochBoundaries epochs;
  private final GenesisVrfReplay nonceReplay;
  private ChainPoint point;

  /** Construct at Preview origin from the exact Shelley-genesis bytes used to seed η₀. */
  public HistoricalHeaderVerifier(byte[] rawShelleyGenesis, EpochBoundaries epochs) {
    if (rawShelleyGenesis == null || epochs == null) {
      throw new IllegalArgumentException("raw Shelley genesis and epoch schedule are required");
    }
    this.genesis =
        ShelleyGenesis.parse(new String(rawShelleyGenesis, StandardCharsets.UTF_8));
    this.epochs = epochs;
    this.nonceReplay =
        new GenesisVrfReplay(
            TPraosVrf.initialNonce(rawShelleyGenesis),
            epochs,
            genesis.securityParam(),
            genesis.activeSlotsCoeff());
  }

  public Optional<ChainPoint> parent() {
    return Optional.ofNullable(point);
  }

  public Checkpoint checkpoint() {
    return new Checkpoint(identity, nonceReplay.state(), point);
  }

  public void restore(Checkpoint checkpoint) {
    if (checkpoint == null || checkpoint.owner != identity) {
      throw new IllegalArgumentException("checkpoint belongs to another verifier");
    }
    nonceReplay.restore(checkpoint.nonceState);
    point = checkpoint.point;
  }

  /** Verify one candidate and commit nonce/chain state only after every check passes. */
  public Result verify(ImmutableChunk.Block candidate, EpochInputsProvider inputProvider) {
    if (candidate == null || inputProvider == null) {
      return reject(Failure.MISSING_EPOCH_CONTEXT, "candidate and epoch input provider are required");
    }
    if (candidate.eraTag() != 5 && candidate.eraTag() != 6) {
      return reject(Failure.UNSUPPORTED_ERA, "only Alonzo arm 5 and Babbage arm 6 are supported");
    }

    final SegwitBlock block;
    final byte[] headerBytes;
    final long blockNo;
    final long slot;
    final Optional<byte[]> prevHash;
    final byte[] issuerVkey;
    final byte[] vrfVkey;
    final byte[] bodyHash;
    final byte[] vrfOutput;
    final long opcertCounter;
    try {
      block = SegwitBlock.decode(candidate.raw());
      if (block.blockArm() != candidate.eraTag()) {
        return reject(Failure.MALFORMED_BLOCK, "chunk era arm differs from decoded block arm");
      }
      headerBytes = block.header();
      if (candidate.eraTag() == 5) {
        TPraosHeader h = TPraosHeader.decode(headerBytes);
        blockNo = h.blockNo();
        slot = h.slot();
        prevHash = h.prevHash();
        issuerVkey = h.issuerVkey();
        vrfVkey = h.vrfVkey();
        bodyHash = h.blockBodyHash();
        vrfOutput = h.leaderVrf().output();
        opcertCounter = h.ocertN();
      } else {
        PraosHeader h = PraosHeader.decode(headerBytes);
        blockNo = h.blockNo();
        slot = h.slot();
        prevHash = h.prevHash();
        issuerVkey = h.issuerVkey();
        vrfVkey = h.vrfVkey();
        bodyHash = h.blockBodyHash();
        vrfOutput = h.vrfResult().output();
        opcertCounter = h.ocertN();
      }
    } catch (RuntimeException malformed) {
      return reject(Failure.MALFORMED_BLOCK, malformed.getMessage());
    }

    long epoch = epochs.epochOf(slot);
    String issuer = OverlayLeadership.issuerKeyHash(issuerVkey);
    Optional<EpochInputs> maybeInputs;
    try {
      maybeInputs =
          inputProvider.forCandidate(
              new HeaderRequest(candidate.eraTag(), epoch, slot, opcertCounter, issuer));
    } catch (RuntimeException unavailable) {
      return reject(Failure.MISSING_EPOCH_CONTEXT, unavailable.getMessage());
    }
    if (maybeInputs == null || maybeInputs.isEmpty()) {
      return reject(Failure.MISSING_EPOCH_CONTEXT, "candidate parent supplied no epoch context");
    }
    EpochInputs inputs = maybeInputs.orElseThrow();
    if (inputs.epoch() != epoch) {
      return reject(Failure.EPOCH_CONTEXT_MISMATCH, "leadership inputs belong to another epoch");
    }
    if (inputs.expectedEraTag() != candidate.eraTag()) {
      return reject(Failure.ERA_CONTEXT_MISMATCH, "candidate arm differs from parent era schedule");
    }
    if (!inputs.activeSlotCoeff().equals(genesis.activeSlotCoeffRatio())) {
      return reject(
          Failure.UNSUPPORTED_PARAMETERS,
          "active-slot coefficient differs from the nonce replay's genesis parameter");
    }
    if (!ratioInUnitInterval(inputs.decentralisation())
        || !ratioInUnitInterval(inputs.activeSlotCoeff())) {
      return reject(Failure.UNSUPPORTED_PARAMETERS, "d and f must lie in [0,1]");
    }
    if (!inputs.opcertCounterLookupComplete()) {
      return reject(
          Failure.MISSING_OPCERT_COUNTER_STATE,
          "candidate parent did not complete the issuer opcert-counter lookup");
    }
    long previousCounter = inputs.previousOcertCounter().orElse(0L);
    if (opcertCounter != previousCounter && opcertCounter != previousCounter + 1) {
      return reject(
          Failure.OPCERT_COUNTER,
          "opcert counter is outside candidate-parent {m, m+1} progression");
    }

    if (!parentMatches(blockNo, slot, prevHash, candidate.eraTag())) {
      return reject(Failure.CHAIN_CONTINUITY, "block number, slot, era, or parent hash mismatch");
    }
    if (!Arrays.equals(block.computedBodyHash(), bodyHash)) {
      return reject(Failure.BODY_COMMITMENT, "block body hash does not match the header");
    }

    byte[] registeredVrfHash;
    Optional<String> overlayDelegate;
    boolean genesisDelegationsRequired = inputs.decentralisation().compareTo(Ratio.ZERO) > 0;
    if (genesisDelegationsRequired && !inputs.genesisDelegationStateComplete()) {
      return reject(
          Failure.MISSING_GENESIS_DELEGATION_STATE,
          "candidate parent did not provide the genesis-delegation mapping");
    }
    if (genesisDelegationsRequired && inputs.genesisDelegates().isEmpty()) {
      return reject(
          Failure.MISSING_GENESIS_DELEGATION_STATE,
          "nonzero d requires a nonempty genesis-delegation mapping");
    }
    overlayDelegate =
        OverlayLeadership.expectedActiveOverlayDelegate(
            slot,
            inputs.decentralisation(),
            genesis,
            epochs.firstSlotOf(epoch),
            inputs.genesisDelegates());
    if (overlayDelegate.isPresent()) {
      if (!overlayDelegate.orElseThrow().equals(issuer)) {
        return reject(Failure.LEADERSHIP, "issuer is not the scheduled genesis overlay delegate");
      }
      Optional<ShelleyGenesis.GenDelegate> delegate =
          inputs.genesisDelegates().values().stream()
              .filter(d -> d.delegateKeyHash().equals(overlayDelegate.orElseThrow()))
              .findFirst();
      if (delegate.isEmpty()) {
        return reject(Failure.MISSING_GENESIS_DELEGATION_STATE, "scheduled overlay VRF key is missing");
      }
      try {
        registeredVrfHash = HexFormat.of().parseHex(delegate.orElseThrow().vrfKeyHash());
      } catch (IllegalArgumentException malformedHash) {
        return reject(Failure.MISSING_GENESIS_DELEGATION_STATE, "scheduled overlay VRF hash is malformed");
      }
      if (registeredVrfHash.length != 32) {
        return reject(Failure.MISSING_GENESIS_DELEGATION_STATE, "scheduled overlay VRF hash is not 32 bytes");
      }
    } else {
      if (!inputs.stakeLookupComplete()) {
        return reject(Failure.MISSING_STAKE_LOOKUP, "candidate parent did not complete the pool lookup");
      }
      if (inputs.producerStake().isEmpty()) {
        return reject(Failure.VRF_KEY_UNKNOWN, "issuer is absent from the epoch stake distribution");
      }
      registeredVrfHash = inputs.producerStake().orElseThrow().registeredVrfKeyHash();
    }
    if (!Arrays.equals(Blake2b.hash256(vrfVkey), registeredVrfHash)) {
      return reject(Failure.VRF_KEY_BINDING, "header VRF key does not match registered producer key");
    }

    byte[] epochNonce = epochNonceFor(epoch);
    if (epochNonce == null) {
      return reject(Failure.NONCE_REPLAY, "candidate epoch precedes or skips unsupported nonce state");
    }
    final Optional<byte[]> verifiedOutput;
    if (candidate.eraTag() == 5) {
      TPraosHeader header = TPraosHeader.decode(headerBytes);
      if (!TPraosHeaderVerify.verifyKesAndOpcert(
          headerBytes,
          genesis.slotsPerKesPeriod(),
          Math.toIntExact(genesis.maxKesEvolutions()))) {
        return reject(Failure.KES_OR_VRF, "TPraos operational certificate or KES signature failed");
      }
      verifiedOutput = TPraosVrf.verify(header, epochNonce);
    } else {
      boolean valid =
          HeaderValidator.verify(
              headerBytes,
              epochNonce,
              Ratio.ZERO,
              inputs.activeSlotCoeff(),
              genesis.slotsPerKesPeriod(),
              Math.toIntExact(genesis.maxKesEvolutions()),
              false,
              registeredVrfHash,
              null,
              false);
      verifiedOutput = valid ? Optional.of(vrfOutput) : Optional.empty();
    }
    if (verifiedOutput.isEmpty()) {
      return reject(Failure.KES_OR_VRF, "header KES/opcert or VRF certificate failed");
    }
    if (!Arrays.equals(verifiedOutput.orElseThrow(), vrfOutput)) {
      return reject(Failure.KES_OR_VRF, "verified VRF output differs from header output");
    }

    if (overlayDelegate.isEmpty()) {
      ProducerStake stake = inputs.producerStake().orElseThrow();
      BigInteger leaderValue =
          candidate.eraTag() == 5
              ? new BigInteger(1, verifiedOutput.orElseThrow())
              : LeaderElection.leaderValue(verifiedOutput.orElseThrow());
      BigInteger max =
          candidate.eraTag() == 5
              ? LeaderElection.TPRAOS_CERT_NAT_MAX
              : LeaderElection.CERT_NAT_MAX;
      if (!LeaderElection.isLeader(
          leaderValue, stake.sigma(), inputs.activeSlotCoeff(), max)) {
        return reject(Failure.LEADERSHIP, "VRF leader value does not clear the active-stake threshold");
      }
    }

    GenesisVrfReplay.State nonceBefore = nonceReplay.state();
    try {
      nonceReplay.advanceTrusted(block);
    } catch (RuntimeException badNonceState) {
      nonceReplay.restore(nonceBefore);
      return reject(Failure.NONCE_REPLAY, badNonceState.getMessage());
    }
    point = new ChainPoint(candidate.eraTag(), blockNo, slot, Blake2b.hash256(headerBytes));
    return new Result(Failure.NONE, "verified", Optional.of(point));
  }

  private boolean parentMatches(
      long blockNo, long slot, Optional<byte[]> prevHash, int eraTag) {
    if (point == null) {
      return blockNo == 0 && slot == 0 && prevHash.isEmpty() && eraTag == 5;
    }
    return blockNo == point.blockNo() + 1
        && slot > point.slot()
        && prevHash.isPresent()
        && Arrays.equals(prevHash.orElseThrow(), point.headerHash())
        && !(point.eraTag() == 6 && eraTag == 5);
  }

  private byte[] epochNonceFor(long epoch) {
    if (epoch < nonceReplay.currentEpoch()) {
      return null;
    }
    PraosNonces nonces = nonceReplay.nonces();
    if (epoch > nonceReplay.currentEpoch()) {
      nonces = nonces.tickEpoch();
    }
    Nonce nonce = nonces.epoch();
    return nonce.isNeutral() ? new byte[0] : nonce.value();
  }

  private static boolean ratioInUnitInterval(Ratio value) {
    return value.compareTo(Ratio.ZERO) >= 0 && value.compareTo(Ratio.ONE) <= 0;
  }

  private Result reject(Failure failure, String detail) {
    return new Result(failure, detail == null ? failure.name() : detail, Optional.ofNullable(point));
  }
}
