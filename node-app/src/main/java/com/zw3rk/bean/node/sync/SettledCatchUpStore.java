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
package com.zw3rk.bean.node.sync;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.ProtocolException;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.network.protocols.chainsync.EraHeaderPoint;
import com.zw3rk.bean.network.protocols.era.Era;
import com.zw3rk.bean.node.ReorgCoordinator;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ChainExtension;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.function.Supplier;

/**
 * The {@link SyncStore} of the settled catch-up stage
 * (lode/plan/2026-10-07-fast-sync-node-default.md, sections 3.3 and 3.4). It replaces {@link
 * ResidueLedgerStore} on the node path.
 *
 * <p><b>One path, one set of checks.</b> The stage changes only how blocks arrive: the fetch engine
 * ({@link TurboResidueCatchUp}) delivers them in order and in parallel. This store then does what
 * the follower does, with the follower's own instances (they come in through {@link Checks}), per
 * in-order batch:
 *
 * <ol>
 *   <li>the chain link of every block onto the previous one (nothing is stored out of order);
 *   <li>the body check against the header of the same block ({@link Checks#body});
 *   <li>the header check in order ({@link Checks#header}), so η is evolved by a validating
 *       validator;
 *   <li>the boundary of the batch is confirmed by (slot, hash) with a strict majority of the probed
 *       peers ({@link BoundaryConfirmer}, review R2);
 *   <li>the ledger judge over the whole batch, synchronously, in every posture the gate has ({@link
 *       Checks#ledger}; review R3: judged blocks equal stored blocks, nothing is dropped);
 *   <li>store then fold, block by block, through the follower's own store-then-apply ({@link
 *       Checks#applier}), which rolls the store back to the parent when the fold throws.
 * </ol>
 *
 * A failed check ends the stage <em>before</em> the block is stored; the follower then continues
 * from the last stored block, in its own posture. The stage never writes ledger state through any
 * path but {@link Checks#applier}. A refusal is a {@link Refusal} with a reason from {@link
 * SettledCatchUpMetrics.Reason}. An {@link Error} is not a refusal: it ends the boot loudly.
 *
 * <p>Closes the findings named in {@code DEFECTS.md} (D1: no nonce is folded before a refusal, the
 * store holds no nonce) and the plan's V1 to V9: no second decoder, a body commitment, header
 * validation, phase-1 and phase-2 through the follower's gate, one fold path.
 *
 * <p>Not thread-safe: driven from the single {@link FromGenesisSync} store thread.
 */
public final class SettledCatchUpStore implements SyncStore {

  /** Verify a fetched block against the header of the same block. Throws on refusal. */
  @FunctionalInterface
  public interface BodyCheck {
    void verify(byte[] eraTaggedBlock, BlockHeader header);
  }

  /** Verify one header in chain order, evolving the validator it belongs to. Throws on refusal. */
  @FunctionalInterface
  public interface HeaderCheck {
    void verify(BlockHeader header);
  }

  /** Judge a whole batch synchronously. Throws on refusal. A gate that is off is {@code null}. */
  @FunctionalInterface
  public interface LedgerJudge {
    void judge(List<ReorgCoordinator.ForkBlock> batch);

    /**
     * How many leading blocks of the chunk can be judged in one piece against the state the sink
     * stands at now: those in the epoch of the first block. The stage judges that leg, stores and
     * folds it, then asks again for the rest, which is then judged against the real state after the
     * epoch transition. The default is the whole chunk.
     */
    default int judgeablePrefix(List<ReorgCoordinator.ForkBlock> chunk) {
      return chunk.size();
    }
  }

  /**
   * Store a block and fold it into the composed sink, rolling the store back if the fold throws.
   */
  public interface Applier {
    void apply(ChainDb.Block block, LedgerPoint point, byte[] raw);

    /**
     * The point the composed sink has applied up to ({@link
     * com.zw3rk.bean.consensus.runtime.BlockSink#appliedPoint}). Empty means the sink imposes
     * no resume constraint, as in the follower. The default is empty.
     */
    default Optional<LedgerPoint> appliedPoint() {
      return Optional.empty();
    }
  }

  /** Whether a strict majority of the probed peers hold the block at this point. */
  @FunctionalInterface
  public interface BoundaryConfirmer {
    boolean confirm(Point boundary);
  }

  /**
   * The follower's checks and fold, as the stage runs them. {@code body}, {@code header} and {@code
   * ledger} may be null where a posture has none.
   */
  public record Checks(BodyCheck body, HeaderCheck header, LedgerJudge ledger, Applier applier) {}

  /** A refusal that ends the stage. {@link #reason()} is a {@link SettledCatchUpMetrics.Reason}. */
  public static final class Refusal extends ProtocolException {
    private final String reason;

    public Refusal(String reason, String message) {
      super(message);
      this.reason = reason;
    }

    public Refusal(String reason, String message, Throwable cause) {
      super(message, cause);
      this.reason = reason;
    }

    public String reason() {
      return reason;
    }
  }

  private final ChainDb chainDb;
  private final Point snapshotPoint;
  private final Checks checks;
  private final BoundaryConfirmer confirmer;
  private final Supplier<String> stopReason;
  private final Runnable heartbeat;
  private final SyncTimers timers;

  // Wall clock at the end of the previous batch, for stage.fetch-wait; 0 before the first batch.
  private long lastBatchEndNanos;

  // The header hash of the last block stored: the continuity anchor. Seeded from the ChainDb tip on
  // a
  // resume, else the snapshot hash, so the first block must link onto S.
  private byte[] lastHash;
  private long storedBlocks;
  // The highest block number this pass may store (quorum tip - k), set by the engine per pass.
  private long boundary = Long.MAX_VALUE;
  // The height of the snapshot point as the peers answered it; -1 until the engine sets it.
  private long snapshotHeight = -1;
  private long judgedBlocks;
  private long chainLinkViolations;
  private long bodyRefusals;
  private long headerRefusals;
  private long ledgerRefusals;

  /**
   * @param stopReason returns a reason (for example {@code shutdown} or {@code budget}) once the
   *     stage must stop, else {@code null}; read once per batch
   * @param heartbeat runs once per batch before it is checked (the stage uses it to keep the
   *     network-tip observation fresh, review R1)
   */
  public SettledCatchUpStore(
      ChainDb chainDb,
      Point snapshotPoint,
      Checks checks,
      BoundaryConfirmer confirmer,
      Supplier<String> stopReason,
      Runnable heartbeat) {
    this(chainDb, snapshotPoint, checks, confirmer, stopReason, heartbeat, SyncTimers.OFF);
  }

  /**
   * As above, with the per-phase timers of fast-sync plan W0 ({@code -Dcardano.bean.sync.timers}).
   * {@link SyncTimers#OFF} installs nothing.
   */
  public SettledCatchUpStore(
      ChainDb chainDb,
      Point snapshotPoint,
      Checks checks,
      BoundaryConfirmer confirmer,
      Supplier<String> stopReason,
      Runnable heartbeat,
      SyncTimers timers) {
    this.timers = timers;
    this.chainDb = chainDb;
    this.snapshotPoint = snapshotPoint;
    this.checks = checks;
    this.confirmer = confirmer;
    this.stopReason = stopReason;
    this.heartbeat = heartbeat;
    byte[] anchor = snapshotPoint == null || snapshotPoint.isOrigin() ? null : snapshotPoint.hash();
    this.lastHash = chainDb.tip().map(b -> b.hash()).orElse(anchor);
  }

  @Override
  public void settledBoundary(long blockNo) {
    this.boundary = blockNo;
  }

  @Override
  public void snapshotHeight(long blockNo) {
    this.snapshotHeight = blockNo;
  }

  @Override
  public Optional<Point> resumePoint() {
    return chainDb
        .tip()
        .map(b -> Point.at(b.slotNo(), b.hash()))
        .or(() -> Optional.ofNullable(snapshotPoint));
  }

  /**
   * The most blocks judged and stored as one unit: the follower's own per-adoption cap ({@code
   * ChainDbReorgExecutor.DEFAULT_MAX_ADOPT_CHUNK}). The judge starts from the live tip, so a chunk
   * is judged, stored and folded before the next chunk is judged.
   */
  static final int MAX_CHUNK = 512;

  @Override
  public void applyAndStore(List<byte[]> eraTaggedBlocks) {
    // stage.fetch-wait: the time since the previous batch ended is what this thread waited for the
    // fetch engine (the first batch has no predecessor, so none is recorded).
    if (timers.enabled() && lastBatchEndNanos != 0) {
      timers.recordWait(
          SyncTimers.Phase.STAGE_FETCH_WAIT,
          System.nanoTime() - lastBatchEndNanos,
          eraTaggedBlocks.size());
    }
    try {
      applyAndStoreBatch(eraTaggedBlocks);
    } finally {
      if (timers.enabled()) {
        lastBatchEndNanos = System.nanoTime();
      }
    }
  }

  private void applyAndStoreBatch(List<byte[]> eraTaggedBlocks) {
    heartbeat.run();
    stopIfRequested();
    if (!sinkAtStoreTip()) {
      throw new Refusal(
          SettledCatchUpMetrics.Reason.SINK_NOT_AT_STORE,
          "settled catch-up: the composed sink stands at "
              + checks.applier().appliedPoint().orElseThrow()
              + " but the store resumes at "
              + resumePoint().orElseThrow()
              + "; folding over the difference would leave a wrong state, so the stage stores"
              + " nothing and the follower heals it");
    }
    List<Meta> metas = new ArrayList<>(eraTaggedBlocks.size());
    SyncTimers.Span decodeSpan = timers.start();
    for (byte[] block : eraTaggedBlocks) {
      metas.add(decodeMeta(block));
    }
    timers.stop(SyncTimers.Phase.STAGE_DECODE, decodeSpan, metas.size());
    // The first block off the snapshot anchor must be block snapshotHeight + 1. The height came
    // from the peers' headers, which nothing had checked; a majority holds this block by (slot,
    // hash), so its number is the authenticated one. A mismatch stores nothing.
    if (snapshotHeight >= 0 && chainDb.tip().isEmpty() && !metas.isEmpty()) {
      long first = metas.get(0).blockNo;
      if (first != snapshotHeight + 1) {
        throw new Refusal(
            SettledCatchUpMetrics.Reason.SNAPSHOT_HEIGHT_MISMATCH,
            "settled catch-up: the peers placed the snapshot at height "
                + snapshotHeight
                + " but the first block after it is block "
                + first
                + "; the settled boundary cannot be trusted, so the stage stores nothing");
      }
    }
    // The follower's own extension rule for the whole batch first (A-HIGH-03): hash link, and,
    // where the parent's position is authoritative, exact block-number succession (and a later
    // slot where the store enforces exact extensions). Nothing of the batch is stored otherwise.
    SyncTimers.Span linkSpan = timers.start();
    ChainExtension.Parent parent =
        lastHash == null
            ? null
            : chainDb
                .extensionParent(lastHash)
                .orElseGet(() -> ChainExtension.Parent.hashOnly(lastHash));
    for (Meta m : metas) {
      if (parent != null
          && !ChainExtension.isExtension(
              parent,
              m.blockNo,
              m.slot,
              m.prevHash,
              chainDb.enforcesExactChainExtensions(),
              parent.positioned())) {
        chainLinkViolations++;
        throw new Refusal(
            SettledCatchUpMetrics.Reason.CHAIN_LINK,
            "settled catch-up chain-link break at block "
                + m.blockNo
                + ": it does not extend the previous block (hash link or block number)");
      }
      parent = new ChainExtension.Parent(m.blockNo, m.slot, m.hash);
    }
    timers.stop(SyncTimers.Phase.STAGE_DECODE, linkSpan, 0);
    // R2: only the prefix of the batch that a strict majority of the probed peers hold, by (slot,
    // hash), is checked, stored and folded. The checks below therefore never evolve a validator
    // over a block the majority does not hold.
    // The settled boundary is a block number: no block above it is checked, stored or folded.
    int allowed = 0;
    while (allowed < metas.size() && metas.get(allowed).blockNo <= boundary) {
      allowed++;
    }
    List<Meta> eligible = metas.subList(0, allowed);
    SyncTimers.Span confirmSpan = timers.start();
    int confirmed = confirmedPrefix(eligible);
    timers.stop(SyncTimers.Phase.STAGE_CONFIRM, confirmSpan, eligible.size());
    for (int from = 0; from < confirmed; from += MAX_CHUNK) {
      int to = Math.min(confirmed, from + MAX_CHUNK);
      if (from > 0) {
        stopIfRequested();
      }
      storeChunk(metas.subList(from, to), eraTaggedBlocks.subList(from, to));
    }
    if (confirmed < eligible.size()) {
      throw new Refusal(
          SettledCatchUpMetrics.Reason.BOUNDARY_UNCONFIRMED,
          "settled catch-up: a strict majority of the probed peers does not hold block "
              + metas.get(confirmed).blockNo
              + " (slot "
              + metas.get(confirmed).slot
              + "); stored the "
              + confirmed
              + " confirmed block(s) of this batch");
    }
    if (allowed < metas.size()) {
      throw new Refusal(
          SettledCatchUpMetrics.Reason.ABOVE_SETTLED_BOUNDARY,
          "settled catch-up: block "
              + metas.get(allowed).blockNo
              + " is above the settled boundary (block "
              + boundary
              + " = quorum tip - k); stored the "
              + allowed
              + " block(s) of this batch up to it");
    }
  }

  /**
   * Plan 3.4, row "Composed sink": the composed sink stands exactly at the store's resume point
   * (the ChainDb tip, else the snapshot point). A sink that is behind it (a stop-on-failure boot
   * replay) or ahead of it would make the fold skip or repeat blocks; the follower heals that case
   * itself. A sink with no applied point imposes no constraint, as in the follower.
   */
  public boolean sinkAtStoreTip() {
    Optional<LedgerPoint> sink = checks.applier().appliedPoint();
    Optional<Point> store = resumePoint();
    return sink.isEmpty()
        || store.isEmpty()
        || (sink.get().slot() == store.get().slotNo()
            && Arrays.equals(sink.get().hash(), store.get().hash()));
  }

  private void stopIfRequested() {
    String reason = stopReason.get();
    if (reason != null) {
      throw new Refusal(reason, "settled catch-up stopped: " + reason);
    }
  }

  /**
   * How many leading blocks of the batch the majority holds. One probe round when the whole batch
   * is held (the normal case); else a binary search, which assumes what Praos gives: peers share
   * every block below their fork point.
   */
  private int confirmedPrefix(List<Meta> metas) {
    int n = metas.size();
    if (n == 0 || confirmer.confirm(point(metas.get(n - 1)))) {
      return n;
    }
    int lo = 0; // blocks [0, lo) are confirmed
    int hi = n - 1; // block hi is not
    while (lo < hi) {
      int mid = (lo + hi) >>> 1;
      if (confirmer.confirm(point(metas.get(mid)))) {
        lo = mid + 1;
      } else {
        hi = mid;
      }
    }
    return lo;
  }

  private static Point point(Meta m) {
    return Point.at(m.slot, m.hash);
  }

  /** Check, judge, then store and fold one chunk. A failed check stores nothing of the chunk. */
  private void storeChunk(List<Meta> metas, List<byte[]> blocks) {
    List<ChainDb.Block> stored = new ArrayList<>(metas.size());
    for (int i = 0; i < metas.size(); i++) {
      Meta m = metas.get(i);
      byte[] block = blocks.get(i);
      BlockHeader header;
      SyncTimers.Span headerDecode = timers.start();
      try {
        header = BlockHeader.decode(m.ns8Header);
      } catch (RuntimeException failed) {
        headerRefusals++;
        throw new Refusal(
            SettledCatchUpMetrics.Reason.HEADER_REFUSED,
            "the header of block " + m.blockNo + " does not decode: " + failed,
            failed);
      }
      timers.stop(SyncTimers.Phase.STAGE_DECODE, headerDecode, 0);
      // The block is stored under the fields of the light reader; the follower uses the typed
      // header. They must be the same block.
      if (header.blockNo() != m.blockNo
          || header.slot() != m.slot
          || !java.util.Arrays.equals(header.prevHash(), m.prevHash)
          || !java.util.Arrays.equals(header.headerHash(), m.hash)) {
        headerRefusals++;
        throw new Refusal(
            SettledCatchUpMetrics.Reason.HEADER_REFUSED,
            "the typed header and the light reader disagree on block " + m.blockNo);
      }
      if (checks.body() != null) {
        SyncTimers.Span bodySpan = timers.start();
        try {
          checks.body().verify(block, header);
          timers.stop(SyncTimers.Phase.STAGE_BODY_CHECK, bodySpan, 1);
        } catch (RuntimeException failed) {
          bodyRefusals++;
          throw new Refusal(
              SettledCatchUpMetrics.Reason.BODY_REFUSED,
              "the body of block " + m.blockNo + " failed the follower's fetch check: " + failed,
              failed);
        }
      }
      if (checks.header() != null) {
        SyncTimers.Span headerSpan = timers.start();
        try {
          checks.header().verify(header);
          timers.stop(SyncTimers.Phase.STAGE_HEADER_CHECK, headerSpan, 1);
        } catch (RuntimeException failed) {
          headerRefusals++;
          throw new Refusal(
              SettledCatchUpMetrics.Reason.HEADER_REFUSED,
              "the header of block " + m.blockNo + " failed validation: " + failed,
              failed);
        }
      }
      stored.add(new ChainDb.Block(m.blockNo, m.slot, m.hash, m.prevHash, m.ns8Header, block));
    }
    // R3: the same judge as the follower's gate, synchronous, over every block, before the block is
    // stored. Never dropped: judged blocks equal stored blocks. A chunk is judged in LEGS of one
    // epoch: the epoch transition (reward payout, snapshot rotation, enactment) is applied by the
    // fold of the first block of the new epoch, so the blocks past a boundary can only be judged
    // against the real state once the blocks before them are folded. A chunk inside one epoch is a
    // single leg, which is the whole chunk judged before any of it is stored.
    List<ReorgCoordinator.ForkBlock> branch = new ArrayList<>(stored.size());
    for (int i = 0; i < stored.size(); i++) {
      ChainDb.Block b = stored.get(i);
      branch.add(
          new ReorgCoordinator.ForkBlock(b, new LedgerPoint(b.slotNo(), b.hash()), blocks.get(i)));
    }
    int from = 0;
    while (from < stored.size()) {
      int to = stored.size();
      if (checks.ledger() != null) {
        List<ReorgCoordinator.ForkBlock> rest = branch.subList(from, stored.size());
        int leg = Math.max(1, Math.min(rest.size(), checks.ledger().judgeablePrefix(rest)));
        to = from + leg;
        judgeLeg(branch.subList(from, to), metas.get(from).blockNo);
      }
      applyLeg(stored, blocks, from, to);
      from = to;
    }
  }

  /** Judge one leg, counting a refusal. Throws {@link Refusal}. */
  private void judgeLeg(List<ReorgCoordinator.ForkBlock> leg, long firstBlockNo) {
    SyncTimers.Span span = timers.start();
    try {
      checks.ledger().judge(leg);
      timers.stop(SyncTimers.Phase.STAGE_JUDGE, span, leg.size());
    } catch (RuntimeException failed) {
      ledgerRefusals++;
      if (failed instanceof Refusal refusal) {
        throw refusal;
      }
      throw new Refusal(
          SettledCatchUpMetrics.Reason.LEDGER_REFUSED,
          "the ledger judge refused the chunk starting at block " + firstBlockNo + ": " + failed,
          failed);
    }
    judgedBlocks += leg.size();
  }

  /** Store and fold blocks {@code [from, to)} in order. */
  private void applyLeg(List<ChainDb.Block> stored, List<byte[]> blocks, int from, int to) {
    for (int i = from; i < to; i++) {
      ChainDb.Block b = stored.get(i);
      SyncTimers.Span span = timers.start();
      try {
        checks.applier().apply(b, new LedgerPoint(b.slotNo(), b.hash()), blocks.get(i));
        timers.stop(SyncTimers.Phase.STAGE_STORE_FOLD, span, 1);
      } catch (RuntimeException failed) {
        // The applier has rolled the store back to the parent (NodeFollower#persistFollowedBlock).
        throw new Refusal(
            SettledCatchUpMetrics.Reason.APPLY_FAILED,
            "folding block "
                + b.blockNo()
                + " failed; the store was rolled back to its parent: "
                + failed,
            failed);
      }
      if (chainDb.get(b.hash()).isEmpty()) {
        chainLinkViolations++;
        throw new Refusal(
            SettledCatchUpMetrics.Reason.CHAIN_LINK,
            "settled catch-up block " + b.blockNo() + " did not extend the ChainDb");
      }
      lastHash = b.hash();
      storedBlocks++;
    }
  }

  @Override
  public long storedBlocks() {
    return storedBlocks;
  }

  @Override
  public OptionalLong storedTipBlockNo() {
    return chainDb.tip().map(b -> OptionalLong.of(b.blockNo())).orElseGet(OptionalLong::empty);
  }

  @Override
  public long chainLinkViolations() {
    return chainLinkViolations;
  }

  /** The stage has no witness pass of its own: the follower's ledger judge checks witnesses. */
  @Override
  public long witnessViolations() {
    return 0;
  }

  /** Blocks the ledger judge saw. Equals {@link #storedBlocks()} when the judge is wired (R3). */
  public long judgedBlocks() {
    return judgedBlocks;
  }

  @Override
  public long bodyRefusals() {
    return bodyRefusals;
  }

  @Override
  public long headerRefusals() {
    return headerRefusals;
  }

  @Override
  public long ledgerRefusals() {
    return ledgerRefusals;
  }

  /** One block's chain metadata and its ns8 era-tagged header, the form the ChainDb stores. */
  private record Meta(long blockNo, long slot, byte[] hash, byte[] prevHash, byte[] ns8Header) {}

  /**
   * Extract the metadata of an era-tagged segwit block. The residue is post-Conway (arm 2 or
   * higher) by construction, so an earlier arm is a hard error.
   */
  private static Meta decodeMeta(byte[] eraTaggedBlock) {
    CborReader r = new CborReader(MemorySegment.ofArray(eraTaggedBlock));
    r.readArrayHeader(); // [arm, eraBlock]
    int arm = (int) r.readUInt();
    if (arm < 2) {
      throw new ProtocolException(
          "unexpected pre-segwit (Byron) block arm " + arm + " in a Conway-snapshot residue");
    }
    r.readArrayHeader(); // eraBlock = [header, bodies, witnessSets, aux, invalid?]
    byte[] bareHeader = r.readRawItem().toArray(ValueLayout.JAVA_BYTE);
    EraHeaderPoint p = EraHeaderPoint.fromSegwitHeader(arm, bareHeader);
    int telescopeIndex = Era.forBlockArm(arm).map(Era::telescopeIndex).orElse(arm);
    byte[] ns8Header =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(telescopeIndex)
            .writeCborInCbor(bareHeader)
            .toByteArray();
    return new Meta(p.blockNo(), p.slot(), p.headerHash(), p.prevHash(), ns8Header);
  }
}
