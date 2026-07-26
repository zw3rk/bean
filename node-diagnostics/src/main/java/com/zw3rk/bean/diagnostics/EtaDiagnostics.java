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
package com.zw3rk.bean.diagnostics;

import com.zw3rk.bean.consensus.GenesisVrfReplay;
import com.zw3rk.bean.consensus.LeadershipScheduleProbe;
import com.zw3rk.bean.consensus.TPraosVrf;
import com.zw3rk.bean.consensus.praos.PraosNonceCheckpoint;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.ledger.conway.Nonce;
import com.zw3rk.bean.ledger.conway.PraosNonces;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.storage.ImmutableDb;
import com.zw3rk.bean.storage.ImmutableDb.StoredBlock;
import java.io.IOException;
import java.math.BigInteger;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;

/**
 * Stable, JDK-shaped access to the node's epoch-nonce diagnostics. Operator tools can inspect a
 * settled nonce checkpoint, continue its pure Praos fold, and probe leader slots without importing
 * mutable node wiring or ledger implementation records.
 */
public final class EtaDiagnostics {

  private static final long MAX_STORED_BLOCKS = 100_000_000L;
  private static final int MAX_RAW_GENESIS_BYTES = 16 * 1024 * 1024;

  private EtaDiagnostics() {}

  /** The five immutable nonces carried by the Praos chain-dependent state. */
  public record NonceState(
      byte[] epoch, byte[] evolving, byte[] candidate, byte[] lab, byte[] lastEpochBlock) {
    public NonceState {
      epoch = epoch.clone();
      evolving = evolving.clone();
      candidate = candidate.clone();
      lab = lab.clone();
      lastEpochBlock = lastEpochBlock.clone();
    }

    @Override
    public byte[] epoch() {
      return epoch.clone();
    }

    @Override
    public byte[] evolving() {
      return evolving.clone();
    }

    @Override
    public byte[] candidate() {
      return candidate.clone();
    }

    @Override
    public byte[] lab() {
      return lab.clone();
    }

    @Override
    public byte[] lastEpochBlock() {
      return lastEpochBlock.clone();
    }
  }

  /** A settled checkpoint expressed only with JDK values and defensive copies. */
  public record Checkpoint(
      long slot, byte[] hash, long epoch, NonceState nonces, Map<String, Long> opcertCounters) {
    public Checkpoint {
      hash = hash.clone();
      opcertCounters = Map.copyOf(opcertCounters);
    }

    @Override
    public byte[] hash() {
      return hash.clone();
    }
  }

  /** The last stored point discovered without running the nonce fold. */
  public record ImmutableTip(long blocksVisited, long slot, long blockNo, byte[] hash) {
    public ImmutableTip {
      if (blocksVisited < 1 || slot < 0 || blockNo < 0) {
        throw new IllegalArgumentException("invalid immutable tip counters");
      }
      hash = exactCopy(hash, 32, "hash");
    }

    @Override
    public byte[] hash() {
      return hash.clone();
    }
  }

  /**
   * One already-validated Praos header contribution used to continue a settled-store refold.
   *
   * <p>The byte arrays are copied on construction and access. Babbage and later block arms are
   * accepted; TPraos needs its separate nonce VRF and therefore cannot be represented by this
   * record.
   */
  public record HeaderContribution(
      int blockArm, long slot, byte[] previousHash, byte[] vrfOutput, byte[] headerHash) {

    public HeaderContribution {
      if (blockArm < 6 || blockArm > 255) {
        throw new IllegalArgumentException("blockArm must identify Babbage or a later era");
      }
      if (slot < 0) {
        throw new IllegalArgumentException("slot must be non-negative");
      }
      previousHash = exactCopy(previousHash, 32, "previousHash");
      vrfOutput = exactCopy(vrfOutput, 64, "vrfOutput");
      headerHash = exactCopy(headerHash, 32, "headerHash");
    }

    @Override
    public byte[] previousHash() {
      return previousHash.clone();
    }

    @Override
    public byte[] vrfOutput() {
      return vrfOutput.clone();
    }

    @Override
    public byte[] headerHash() {
      return headerHash.clone();
    }
  }

  /** Bounded inputs for an offline immutable-store nonce refold and optional continuation. */
  public record RefoldRequest(
      Path immutableDb,
      byte[] initialNonce,
      long epochLength,
      long securityParameter,
      double activeSlotCoefficient,
      long maxStoredBlocks,
      List<HeaderContribution> continuation) {

    private static final int MAX_CONTINUATION_HEADERS = 1_000_000;

    public RefoldRequest {
      Objects.requireNonNull(immutableDb, "immutableDb");
      initialNonce = exactCopy(initialNonce, 32, "initialNonce");
      if (epochLength < 1) {
        throw new IllegalArgumentException("epochLength must be positive");
      }
      if (securityParameter < 1) {
        throw new IllegalArgumentException("securityParameter must be positive");
      }
      if (!(activeSlotCoefficient > 0.0 && activeSlotCoefficient <= 1.0)) {
        throw new IllegalArgumentException("activeSlotCoefficient must be in (0,1]");
      }
      if (maxStoredBlocks < 1 || maxStoredBlocks > MAX_STORED_BLOCKS) {
        throw new IllegalArgumentException(
            "maxStoredBlocks must be in [1," + MAX_STORED_BLOCKS + "]");
      }
      Objects.requireNonNull(continuation, "continuation");
      if (continuation.size() > MAX_CONTINUATION_HEADERS) {
        throw new IllegalArgumentException(
            "continuation exceeds " + MAX_CONTINUATION_HEADERS + " headers");
      }
      continuation = List.copyOf(continuation);
    }

    @Override
    public byte[] initialNonce() {
      return initialNonce.clone();
    }
  }

  /** Whether a transition was first observed in the settled store or a peer continuation. */
  public enum TransitionSource {
    STORE("store"),
    PEER("peer");

    private final String legacyLabel;

    TransitionSource(String legacyLabel) {
      this.legacyLabel = legacyLabel;
    }
  }

  /** One structured epoch transition, including the exact legacy refold rendering inputs. */
  public record Transition(
      long epoch, byte[] nonce, long slot, OptionalLong blockNo, TransitionSource source) {
    public Transition {
      if (epoch < 0 || slot < 0) {
        throw new IllegalArgumentException("transition epoch and slot must be non-negative");
      }
      nonce = exactCopy(nonce, 32, "nonce");
      Objects.requireNonNull(blockNo, "blockNo");
      if (blockNo.isPresent() && blockNo.getAsLong() < 0) {
        throw new IllegalArgumentException("transition blockNo must be non-negative");
      }
      Objects.requireNonNull(source, "source");
      if (source == TransitionSource.STORE && blockNo.isEmpty()) {
        throw new IllegalArgumentException("store transition requires a block number");
      }
      if (source == TransitionSource.PEER && blockNo.isPresent()) {
        throw new IllegalArgumentException("peer transition must not carry a block number");
      }
    }

    @Override
    public byte[] nonce() {
      return nonce.clone();
    }

    /** Render the byte-identical line emitted by the legacy EtaRefold tool. */
    public String legacyLine() {
      return "epoch "
          + epoch
          + " → η="
          + HexFormat.of().formatHex(nonce)
          + " (first block: slot "
          + slot
          + (blockNo.isPresent() ? ", block " + blockNo.getAsLong() : "")
          + ", "
          + source.legacyLabel
          + ")";
    }
  }

  /** Immutable outcome of a bounded refold, including the final tip and epoch transitions. */
  public record RefoldResult(
      long storedBlocksFolded,
      long continuationHeadersFolded,
      long tipSlot,
      byte[] tipHash,
      long currentEpoch,
      NonceState nonces,
      byte[] nextEpochNonce,
      boolean nextEpochNonceFrozen,
      List<String> transitions,
      List<Transition> transitionDetails) {

    public RefoldResult {
      if (storedBlocksFolded < 0 || continuationHeadersFolded < 0 || tipSlot < -1) {
        throw new IllegalArgumentException("negative refold counters");
      }
      Objects.requireNonNull(tipHash, "tipHash");
      if (tipHash.length != 0 && tipHash.length != 32) {
        throw new IllegalArgumentException("tipHash must be empty or exactly 32 bytes");
      }
      tipHash = tipHash.clone();
      Objects.requireNonNull(nonces, "nonces");
      nextEpochNonce = exactCopy(nextEpochNonce, 32, "nextEpochNonce");
      transitions = List.copyOf(transitions);
      transitionDetails = List.copyOf(transitionDetails);
      if (!transitions.equals(transitionDetails.stream().map(Transition::legacyLine).toList())
          && !transitionDetails.isEmpty()) {
        throw new IllegalArgumentException(
            "transition strings must exactly render transitionDetails");
      }
    }

    /** Source-compatible result for callers that do not carry structured transition details. */
    public RefoldResult(
        long storedBlocksFolded,
        long continuationHeadersFolded,
        long tipSlot,
        byte[] tipHash,
        long currentEpoch,
        NonceState nonces,
        byte[] nextEpochNonce,
        boolean nextEpochNonceFrozen,
        List<String> transitions) {
      this(
          storedBlocksFolded,
          continuationHeadersFolded,
          tipSlot,
          tipHash,
          currentEpoch,
          nonces,
          nextEpochNonce,
          nextEpochNonceFrozen,
          transitions,
          List.of());
    }

    @Override
    public byte[] tipHash() {
      return tipHash.clone();
    }

    @Override
    public byte[] nextEpochNonce() {
      return nextEpochNonce.clone();
    }
  }

  /**
   * Observer for a streaming refold. Store transitions arrive while the immutable copy is folded;
   * {@link #onStoreFolded} is invoked exactly once before a peer stream is opened; peer transitions
   * then arrive as their headers are consumed.
   */
  public interface RefoldObserver {
    void onTransition(Transition transition);

    void onStoreFolded(RefoldResult stored);
  }

  /** O(1)-space sink for one trusted peer header at a time. */
  @FunctionalInterface
  public interface PeerHeaderSink {
    void accept(HeaderContribution header);
  }

  /**
   * Caller-owned peer stream. Network transport stays outside this diagnostics boundary and feeds
   * only immutable {@link HeaderContribution} values into the supplied sink.
   */
  @FunctionalInterface
  public interface PeerHeaderStream {
    void stream(PeerHeaderSink sink) throws IOException;
  }

  private static final RefoldObserver IGNORE_REFOLD_EVENTS =
      new RefoldObserver() {
        @Override
        public void onTransition(Transition transition) {}

        @Override
        public void onStoreFolded(RefoldResult stored) {}
      };

  /** Read a fail-closed settled nonce checkpoint. Corrupt or absent input returns empty. */
  public static Optional<Checkpoint> readCheckpoint(Path file) {
    return PraosNonceCheckpoint.readFrom(file).map(EtaDiagnostics::fromCheckpoint);
  }

  /**
   * Compute Shelley η₀ as Blake2b-256 of the exact raw genesis file bytes.
   *
   * <p>The input is copied before hashing; reformatting the JSON intentionally changes the result.
   */
  public static byte[] initialNonce(byte[] rawShelleyGenesis) {
    Objects.requireNonNull(rawShelleyGenesis, "rawShelleyGenesis");
    if (rawShelleyGenesis.length == 0 || rawShelleyGenesis.length > MAX_RAW_GENESIS_BYTES) {
      throw new IllegalArgumentException(
          "raw Shelley genesis length must be in [1," + MAX_RAW_GENESIS_BYTES + "]");
    }
    return TPraosVrf.initialNonce(rawShelleyGenesis.clone());
  }

  /**
   * Inspect the last immutable point without running the nonce fold.
   *
   * <p>Every stored block counts against {@code maxStoredBlocks}. The input root and all entries
   * are traversed without following symbolic links.
   */
  public static Optional<ImmutableTip> inspectImmutable(Path immutableDb, long maxStoredBlocks)
      throws IOException {
    Objects.requireNonNull(immutableDb, "immutableDb");
    if (maxStoredBlocks < 1 || maxStoredBlocks > MAX_STORED_BLOCKS) {
      throw new IllegalArgumentException(
          "maxStoredBlocks must be in [1," + MAX_STORED_BLOCKS + "]");
    }
    requireBoundedImmutableTree(immutableDb, maxStoredBlocks);
    try (ImmutableDb db = ImmutableDb.openReadOnly(immutableDb, maxStoredBlocks)) {
      long size = db.size();
      if (size > maxStoredBlocks) {
        throw new IllegalArgumentException(
            "immutable store exceeds maxStoredBlocks=" + maxStoredBlocks);
      }
      Optional<StoredBlock> tip = db.tip();
      return tip.map(
          stored -> new ImmutableTip(size, stored.slotNo(), stored.blockNo(), stored.hash()));
    }
  }

  private static void requireBoundedImmutableTree(Path root, long maxStoredBlocks)
      throws IOException {
    long maximumEntries =
        maxStoredBlocks > (Long.MAX_VALUE - 1_024) / 4
            ? Long.MAX_VALUE
            : maxStoredBlocks * 4 + 1_024;
    if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) {
      throw new IllegalArgumentException("immutable-db is not a regular directory: " + root);
    }
    long entries = 0;
    try (var paths = Files.walk(root)) {
      var iterator = paths.iterator();
      while (iterator.hasNext()) {
        Path path = iterator.next();
        if (!path.equals(root)) {
          if (entries >= maximumEntries) {
            throw new IllegalArgumentException(
                "immutable-db exceeds its entry ceiling of " + maximumEntries);
          }
          entries++;
        }
        BasicFileAttributes attributes =
            Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (attributes.isSymbolicLink()) {
          throw new IllegalArgumentException(
              "immutable-db contains a symbolic link: " + root.relativize(path));
        }
      }
    }
  }

  /**
   * Refold the parsed Praos portion of an immutable store and then apply trusted continuation
   * headers. Any malformed block or broken continuation link fails closed.
   */
  public static RefoldResult refold(RefoldRequest request) throws IOException {
    return refoldStreaming(request, IGNORE_REFOLD_EVENTS, sink -> {});
  }

  /**
   * Refold the immutable copy and then consume a caller-owned peer stream one header at a time.
   *
   * <p>The store observer fires before {@code peerHeaders.stream(...)} is invoked, so an operator
   * tool can print its durable frontier before dialing. Neither network nor storage implementation
   * types cross this supported boundary.
   */
  public static RefoldResult refoldStreaming(
      RefoldRequest request, RefoldObserver observer, PeerHeaderStream peerHeaders)
      throws IOException {
    Objects.requireNonNull(request, "request");
    Objects.requireNonNull(observer, "observer");
    Objects.requireNonNull(peerHeaders, "peerHeaders");
    requireBoundedImmutableTree(request.immutableDb(), request.maxStoredBlocks());
    RefoldSession session = new RefoldSession(request, observer);
    session.foldStore();
    observer.onStoreFolded(session.result());
    for (HeaderContribution header : request.continuation()) {
      session.acceptPeerHeader(header);
    }
    peerHeaders.stream(session::acceptPeerHeader);
    return session.result();
  }

  private static final class RefoldSession {
    private final RefoldRequest request;
    private final RefoldObserver observer;
    private final GenesisVrfReplay replay;
    private final List<String> transitions = new ArrayList<>();
    private final List<Transition> transitionDetails = new ArrayList<>();
    private long stored;
    private long visited;
    private long continued;
    private long tipSlot = -1;
    private byte[] tipHash = new byte[0];
    private long lastEpoch;

    private RefoldSession(RefoldRequest request, RefoldObserver observer) {
      this.request = request;
      this.observer = observer;
      replay =
          new GenesisVrfReplay(
              request.initialNonce(),
              EpochSchedule.fromGenesis(request.epochLength()),
              request.securityParameter(),
              request.activeSlotCoefficient());
      lastEpoch = replay.currentEpoch();
    }

    private void foldStore() throws IOException {
      try (ImmutableDb immutableDb =
          ImmutableDb.openReadOnly(request.immutableDb(), request.maxStoredBlocks())) {
        Optional<StoredBlock> cursor = immutableDb.next(null);
        while (cursor.isPresent()) {
          StoredBlock storedBlock = cursor.orElseThrow();
          if (visited >= request.maxStoredBlocks()) {
            throw new IllegalArgumentException(
                "immutable store exceeds maxStoredBlocks=" + request.maxStoredBlocks());
          }
          visited++;
          BlockView block;
          try {
            block = BlockView.decode(storedBlock.body());
          } catch (RuntimeException malformed) {
            throw new IllegalArgumentException(
                "malformed immutable block at slot " + storedBlock.slotNo(), malformed);
          }
          if (block.isParsed()) {
            BlockHeader header = block.header();
            replay.advanceTrustedPraos(
                block.eraIndex(), header.slot(), header.prevHash(), header.vrfOutput());
            stored++;
            recordTransition(
                header.slot(), OptionalLong.of(storedBlock.blockNo()), TransitionSource.STORE);
          }
          tipSlot = storedBlock.slotNo();
          tipHash = storedBlock.hash();
          cursor = immutableDb.next(storedBlock.hash());
        }
      }
    }

    private void acceptPeerHeader(HeaderContribution header) {
      Objects.requireNonNull(header, "header");
      if (continued >= RefoldRequest.MAX_CONTINUATION_HEADERS) {
        throw new IllegalArgumentException(
            "continuation exceeds " + RefoldRequest.MAX_CONTINUATION_HEADERS + " headers");
      }
      if (tipHash.length != 0 && !Arrays.equals(tipHash, header.previousHash())) {
        throw new IllegalArgumentException(
            "continuation is not contiguous at slot " + header.slot());
      }
      if (tipSlot >= 0 && header.slot() <= tipSlot) {
        throw new IllegalArgumentException("continuation slots must increase");
      }
      replay.advanceTrustedPraos(
          header.blockArm(), header.slot(), header.previousHash(), header.vrfOutput());
      continued++;
      tipSlot = header.slot();
      tipHash = header.headerHash();
      recordTransition(header.slot(), OptionalLong.empty(), TransitionSource.PEER);
    }

    private void recordTransition(long slot, OptionalLong blockNo, TransitionSource source) {
      int before = transitionDetails.size();
      lastEpoch =
          addTransition(transitions, transitionDetails, replay, lastEpoch, slot, blockNo, source);
      if (transitionDetails.size() != before) {
        observer.onTransition(transitionDetails.getLast());
      }
    }

    private RefoldResult result() {
      return new RefoldResult(
          stored,
          continued,
          tipSlot,
          tipHash,
          replay.currentEpoch(),
          fromPraos(replay.nonces()),
          replay.nextEpochNonce().value(),
          replay.nextEpochNonceFrozen(),
          transitions,
          transitionDetails);
    }
  }

  /**
   * Apply one Praos block contribution to a diagnostic state. A zero-length {@code labNonce}
   * denotes the neutral genesis predecessor.
   */
  public static NonceState applyBlock(
      NonceState state,
      byte[] vrfOutput,
      byte[] labNonce,
      long slot,
      long firstSlotNextEpoch,
      long stabilityWindow) {
    PraosNonces advanced =
        toPraos(state)
            .applyBlock(
                vrfOutput,
                labNonce.length == 0 ? Nonce.NEUTRAL : new Nonce(labNonce),
                slot,
                firstSlotNextEpoch,
                stabilityWindow);
    return fromPraos(advanced);
  }

  /** Compute {@code candidate ⭒ lastEpochBlock}, the nonce that becomes active at the boundary. */
  public static byte[] nextEpochNonce(NonceState state) {
    return toPraos(state).nextEpochNonce().value();
  }

  /**
   * Probe every slot in {@code [fromSlot, toSlot)} through the production leader predicate.
   * Fractions are supplied as JDK integers so callers do not couple to the ledger's ratio type.
   */
  public static List<Long> leaderSlots(
      long fromSlot,
      long toSlot,
      byte[] epochNonce,
      byte[] vrfSecret,
      BigInteger sigmaNumerator,
      BigInteger sigmaDenominator,
      BigInteger activeSlotsNumerator,
      BigInteger activeSlotsDenominator) {
    if (fromSlot < 0 || toSlot < fromSlot) {
      throw new IllegalArgumentException("invalid slot range [" + fromSlot + "," + toSlot + ")");
    }
    Ratio sigma = new Ratio(sigmaNumerator, sigmaDenominator);
    Ratio activeSlots = new Ratio(activeSlotsNumerator, activeSlotsDenominator);
    return LeadershipScheduleProbe.probe(
            new LeadershipScheduleProbe.Request(
                fromSlot, toSlot, epochNonce, vrfSecret, sigma, activeSlots))
        .leaderSlots();
  }

  /**
   * Format the schedule probe's stable operator banner. Ratios are normalized exactly as they are
   * for the production leader predicate while keeping the public boundary JDK-only.
   */
  public static String scheduleProbeBanner(
      byte[] epochNonce,
      long fromSlot,
      long toSlot,
      BigInteger sigmaNumerator,
      BigInteger sigmaDenominator,
      BigInteger activeSlotsNumerator,
      BigInteger activeSlotsDenominator) {
    Ratio sigma = new Ratio(sigmaNumerator, sigmaDenominator);
    Ratio activeSlots = new Ratio(activeSlotsNumerator, activeSlotsDenominator);
    return String.format(
        "η-probe: η=%s slots [%d,%d) f=%s σ=%s/%s",
        HexFormat.of().formatHex(epochNonce),
        fromSlot,
        toSlot,
        activeSlots,
        sigma.numerator(),
        sigma.denominator());
  }

  private static Checkpoint fromCheckpoint(PraosNonceCheckpoint checkpoint) {
    return new Checkpoint(
        checkpoint.slot(),
        checkpoint.hash(),
        checkpoint.epoch(),
        fromPraos(checkpoint.nonces()),
        checkpoint.opcertCounters());
  }

  private static NonceState fromPraos(PraosNonces nonces) {
    return new NonceState(
        nonces.epoch().value(),
        nonces.evolving().value(),
        nonces.candidate().value(),
        nonces.lab().value(),
        nonces.lastEpochBlock().value());
  }

  private static PraosNonces toPraos(NonceState state) {
    return new PraosNonces(
        nonce(state.epoch()),
        nonce(state.evolving()),
        nonce(state.candidate()),
        nonce(state.lab()),
        nonce(state.lastEpochBlock()));
  }

  private static Nonce nonce(byte[] bytes) {
    return bytes.length == 0 ? Nonce.NEUTRAL : new Nonce(bytes);
  }

  private static long addTransition(
      List<String> transitions,
      List<Transition> transitionDetails,
      GenesisVrfReplay replay,
      long previousEpoch,
      long slot,
      OptionalLong blockNo,
      TransitionSource source) {
    long epoch = replay.currentEpoch();
    if (epoch != previousEpoch) {
      Transition transition =
          new Transition(epoch, replay.epochNonce().value(), slot, blockNo, source);
      transitionDetails.add(transition);
      transitions.add(transition.legacyLine());
    }
    return epoch;
  }

  private static byte[] exactCopy(byte[] bytes, int expected, String name) {
    Objects.requireNonNull(bytes, name);
    if (bytes.length != expected) {
      throw new IllegalArgumentException(name + " must be exactly " + expected + " bytes");
    }
    return bytes.clone();
  }
}
