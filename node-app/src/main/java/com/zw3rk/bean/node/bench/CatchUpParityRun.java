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
package com.zw3rk.bean.node.bench;

import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.consensus.utxo.SnapshotUtxoLsm;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.node.CatchUpParityComposition;
import com.zw3rk.bean.node.ReorgCoordinator;
import com.zw3rk.bean.node.sync.ResidueLedgerStore;
import com.zw3rk.bean.node.sync.SettledCatchUpBoot;
import com.zw3rk.bean.node.sync.SettledCatchUpStore;
import com.zw3rk.bean.node.sync.SyncTimers;
import com.zw3rk.bean.storage.ChainDb;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.Supplier;

/**
 * One driver of the catch-up parity gate (plan {@code
 * lode/plan/2026-10-07-fast-sync-node-default.md}, section 5, as changed by review R4).
 *
 * <p>A driver boots the PRODUCTION composition ({@link CatchUpParityComposition}), feeds it the
 * same blocks, and takes {@link StateDigest}s at the points the plan lists. Three drivers:
 *
 * <ul>
 *   <li>{@link Driver#CONVENTIONAL}: every block through the follower's checks and the follow sink
 *       ({@code NodeFollower.persistFollowedBlock}), in adoption chunks of {@value #ADOPT_CHUNK}.
 *   <li>{@link Driver#STAGE}: the first blocks, up to the handoff block H, through the settled
 *       catch-up stage's {@link SettledCatchUpStore} over the core sink, in fetch-unit batches,
 *       then the nonce checkpoint write of the stage's handoff; then the rest as the follower.
 *   <li>{@link Driver#RESIDUE}: the OLD turbo residue store ({@link ResidueLedgerStore}) in place
 *       of the stage, reachable only here. It advances the UTxO directly and bypasses the composed
 *       sink, so the gate must fail on it; that is the proof the gate is not vacuous.
 * </ul>
 *
 * <p>After H both drivers continue through the volatile tail with the production follow apply (the
 * follow sink), exactly as the follower would: the digests are taken at H, after the first adoption
 * above H, at the end of the tail, and, if asked, after a rollback of {@code rollback} blocks (into
 * the stage-stored span when {@code rollback > tail}) and the re-apply of those blocks. Light
 * digests are also taken at every epoch boundary and every candidate-freeze slot crossed.
 *
 * <p>The crash variants ({@link Stop}) stop the node at the handoff or some blocks into the tail,
 * boot it again over the same database directory, feed it what the stop lost, and go on: the
 * digests must be those of an uninterrupted run.
 */
public final class CatchUpParityRun {

  /** The follower's per-adoption chunk ({@code ChainDbReorgExecutor.DEFAULT_MAX_ADOPT_CHUNK}). */
  static final int ADOPT_CHUNK = 512;

  public enum Driver {
    CONVENTIONAL,
    STAGE,
    RESIDUE
  }

  /** A fault injected into the stream before the driver sees it. */
  public enum Fault {
    NONE,
    /** One block's body no longer matches the body hash its header commits to. */
    BODY,
    /** One block's header no longer verifies (the last byte of the KES signature changed). */
    KES
  }

  /**
   * A stop of the node during a run, followed by its boot over the same database directory.
   *
   * @param atHandoff stop when the settled span is done and, in the stage driver, the handoff
   *     checkpoint is written: before any settled checkpointer has run
   * @param inTail stop after this many blocks of the tail were adopted (the first of them is the
   *     {@code adopt} block); 0 skips
   * @param kill the stop is a kill: the volatile part of the chain store is not kept, so the store
   *     comes back at its immutable tip, k blocks down, as after a SIGKILL. The driver then feeds
   *     the lost blocks again: through the stage up to H and its handoff (the stage driver), then
   *     as the follower. False is a clean stop, which keeps the volatile part. Every other store is
   *     closed cleanly in both cases
   */
  public record Stop(boolean atHandoff, int inTail, boolean kill) {

    /** No stop. */
    public static final Stop NONE = new Stop(false, 0, false);

    public Stop {
      if (inTail < 0) {
        throw new IllegalArgumentException("inTail must not be negative");
      }
    }
  }

  /**
   * @param fullChecks the follower's body, header and ledger checks (the real-data run); false is
   *     the applier alone (synthetic fixtures, whose headers carry no real signatures)
   * @param tail blocks after H that only the follower applies; H is the last block minus the tail
   * @param rollback blocks to roll back after the tail, then re-apply; 0 skips the variant
   * @param batch the stage's fetch-unit batch
   * @param limit use only the first {@code limit} blocks; 0 means all
   * @param fault the injected fault, at block index {@code faultAt}
   * @param restartAfter stage only: close and re-boot the composition after this many stored blocks
   *     (the kill-and-resume variant), then continue; 0 skips the variant
   * @param settledDigest take the settled checkpoint and pulser sidecar items at H and at the end
   * @param handoff write the stage's nonce checkpoint at the handoff block (the expected side of a
   *     fault comparison, which models the node before the bad block, has none)
   * @param utxoScan scan the whole live UTxO set once, at the end (minutes on mainnet); the touched
   *     set is digested at every point either way
   * @param stop the stops of the crash variants; {@link Stop#NONE} for none
   */
  public record Plan(
      Driver driver,
      boolean fullChecks,
      int tail,
      int rollback,
      int batch,
      int limit,
      Fault fault,
      int faultAt,
      int restartAfter,
      boolean settledDigest,
      boolean utxoScan,
      boolean handoff,
      Stop stop) {

    public Plan {
      if (tail < 0 || rollback < 0 || batch < 1 || limit < 0) {
        // AD36: a negative limit used to mean "all blocks"; 0 is the documented "all".
        throw new IllegalArgumentException(
            "tail, rollback and limit must be non-negative and batch positive");
      }
      stop = stop == null ? Stop.NONE : stop;
    }

    public static Plan of(Driver driver, boolean fullChecks, int tail, int rollback) {
      return new Plan(
          driver,
          fullChecks,
          tail,
          rollback,
          100,
          0,
          Fault.NONE,
          0,
          0,
          false,
          true,
          true,
          Stop.NONE);
    }

    public Plan withStop(Stop s) {
      return new Plan(
          driver,
          fullChecks,
          tail,
          rollback,
          batch,
          limit,
          fault,
          faultAt,
          restartAfter,
          settledDigest,
          utxoScan,
          handoff,
          s);
    }

    public Plan withFault(Fault f, int at) {
      return new Plan(
          driver,
          fullChecks,
          tail,
          rollback,
          batch,
          limit,
          f,
          at,
          restartAfter,
          settledDigest,
          utxoScan,
          handoff,
          stop);
    }

    public Plan withLimit(int n) {
      return new Plan(
          driver,
          fullChecks,
          tail,
          rollback,
          batch,
          n,
          fault,
          faultAt,
          restartAfter,
          settledDigest,
          utxoScan,
          handoff,
          stop);
    }

    public Plan withRestartAfter(int n) {
      return new Plan(
          driver,
          fullChecks,
          tail,
          rollback,
          batch,
          limit,
          fault,
          faultAt,
          n,
          settledDigest,
          utxoScan,
          handoff,
          stop);
    }

    public Plan withSettledDigest(boolean on) {
      return new Plan(
          driver,
          fullChecks,
          tail,
          rollback,
          batch,
          limit,
          fault,
          faultAt,
          restartAfter,
          on,
          utxoScan,
          handoff,
          stop);
    }

    public Plan withUtxoScan(boolean on) {
      return new Plan(
          driver,
          fullChecks,
          tail,
          rollback,
          batch,
          limit,
          fault,
          faultAt,
          restartAfter,
          settledDigest,
          on,
          handoff,
          stop);
    }

    public Plan withHandoff(boolean on) {
      return new Plan(
          driver,
          fullChecks,
          tail,
          rollback,
          batch,
          limit,
          fault,
          faultAt,
          restartAfter,
          settledDigest,
          utxoScan,
          on,
          stop);
    }

    public Plan withBatch(int n) {
      return new Plan(
          driver,
          fullChecks,
          tail,
          rollback,
          n,
          limit,
          fault,
          faultAt,
          restartAfter,
          settledDigest,
          utxoScan,
          handoff,
          stop);
    }
  }

  /**
   * What a run produced. {@code digest} carries the compared items ({@code H.*}, {@code adopt.*},
   * {@code end.*}, {@code rollback.*}, {@code boundary.*}, {@code freeze.*}) and the informational
   * ones ({@code run.*}, {@code time.*}), which {@link #compared} leaves out.
   */
  public record Outcome(StateDigest digest, long blocks, long stored, long millis, String refusal) {

    /** The digest without its informational items. */
    public StateDigest compared() {
      return digest.comparable();
    }
  }

  private final Supplier<CatchUpParityComposition> boot;
  private final Plan plan;
  private final List<byte[]> input;
  private final EpochSchedule epochs;
  private final long startSlot;
  private final java.util.function.BiFunction<
          CatchUpParityComposition, BlockSink, SettledCatchUpStore.Checks>
      checksOverride;
  private final SettledCatchUpBoot.Handoff handoffOverride;
  private final StateDigest out = StateDigest.empty();
  private final java.util.Set<Transaction.Input> touched = new java.util.LinkedHashSet<>();
  private int touchedUpTo;
  private CatchUpParityComposition comp;
  private BoundarySink.State boundaryState;
  private BlockSink coreWrapped;
  private BlockSink followWrapped;
  private SettledCatchUpBoot.Deps deps;

  /** True while a stop's lost blocks are fed again: their crossings were already digested. */
  private boolean refeeding;

  private CatchUpParityRun(
      Supplier<CatchUpParityComposition> boot,
      Plan plan,
      List<byte[]> blocks,
      EpochSchedule epochs,
      long startSlot,
      java.util.function.BiFunction<CatchUpParityComposition, BlockSink, SettledCatchUpStore.Checks>
          checksOverride,
      SettledCatchUpBoot.Handoff handoffOverride) {
    this.checksOverride = checksOverride;
    this.handoffOverride = handoffOverride;
    this.boot = boot;
    this.plan = plan;
    this.input = blocks;
    this.epochs = epochs;
    this.startSlot = startSlot;
  }

  /**
   * Run one driver. {@code boot} opens the production composition over this run's own database
   * directory; it is called again for the restart variant, over the same directory.
   *
   * @param blocks the era-tagged blocks after the snapshot point, in chain order
   */
  public static Outcome run(
      Supplier<CatchUpParityComposition> boot, List<byte[]> blocks, Plan plan, EpochSchedule epochs)
      throws Exception {
    return run(boot, blocks, plan, epochs, null);
  }

  /**
   * As above, with the checks supplied by the caller instead of the follower's: a test seam for
   * fixtures whose headers carry no real signatures. The function gets the composition and the sink
   * the applier must fold into, and returns the checks (body, header, ledger may be null).
   */
  public static Outcome run(
      Supplier<CatchUpParityComposition> boot,
      List<byte[]> blocks,
      Plan plan,
      EpochSchedule epochs,
      java.util.function.BiFunction<CatchUpParityComposition, BlockSink, SettledCatchUpStore.Checks>
          checksOverride)
      throws Exception {
    return run(boot, blocks, plan, epochs, checksOverride, null);
  }

  /**
   * As above, with the stage's handoff writer supplied by the caller: a test seam for a writer that
   * refuses or writes nothing, which the gate must fail on. Used by the STAGE driver only.
   */
  public static Outcome run(
      Supplier<CatchUpParityComposition> boot,
      List<byte[]> blocks,
      Plan plan,
      EpochSchedule epochs,
      java.util.function.BiFunction<CatchUpParityComposition, BlockSink, SettledCatchUpStore.Checks>
          checksOverride,
      SettledCatchUpBoot.Handoff handoffOverride)
      throws Exception {
    long t0 = System.nanoTime();
    CatchUpParityRun r =
        new CatchUpParityRun(boot, plan, blocks, epochs, 0, checksOverride, handoffOverride);
    try {
      return r.execute(t0);
    } finally {
      if (r.comp != null) {
        r.comp.close();
      }
    }
  }

  /**
   * Tamper the first block at or after {@code faultAt} that can carry the fault (an empty block has
   * no body bytes to change) and return its index. An index outside the run is a clear error, not
   * an {@link IndexOutOfBoundsException} that loses the digest (ZD171).
   */
  static int placeFault(
      List<byte[]> blocks, int faultAt, java.util.function.UnaryOperator<byte[]> tamper) {
    int n = blocks.size();
    int at = faultAt;
    if (at < 0 || at >= n) {
      throw new IllegalArgumentException(
          "faultAt " + at + " is outside the " + n + " block(s) of this run");
    }
    byte[] bad;
    while ((bad = tamper.apply(blocks.get(at))) == null) {
      if (++at >= n) {
        throw new IllegalArgumentException("no block from " + faultAt + " can carry a fault");
      }
    }
    blocks.set(at, bad);
    return at;
  }

  private Outcome execute(long t0) throws Exception {
    List<byte[]> blocks =
        new ArrayList<>(
            plan.limit() > 0 && plan.limit() < input.size()
                ? input.subList(0, plan.limit())
                : input);
    int n = blocks.size();
    if (plan.fault() != Fault.NONE) {
      int at = placeFault(blocks, plan.faultAt(), this::tamper);
      out.put("run.faultAt", at);
    }
    out.put("run.driver", plan.driver()).put("run.fullChecks", plan.fullChecks());
    int tail = Math.min(plan.tail(), n);
    int h = n - tail; // blocks [0, h) are the settled span, (h-1) is H
    attach();
    String refusal = null;
    long stored = 0;
    Phase phase = Phase.SETTLED;
    try {
      long settledStart = System.nanoTime();
      SyncTimers timers = comp.syncTimers();
      timers
          .runStarted(); // W0: the per-phase lines of the settled span, off unless the flag is set
      refusal = driveSettled(blocks, h);
      out.put("time.phase.settledSpan", (System.nanoTime() - settledStart) / 1_000_000L);
      stored = resumeIndex(blocks);
      boolean complete = refusal == null;
      // Only the stage writes a handoff checkpoint: a conventional node writes none, and the gate
      // compares what the stage leaves with the follower's own validator state, so the reference
      // run must not run the stage's writer (review of FS-W3: the file would equal itself).
      SettledCatchUpBoot.Handoff writer =
          handoffOverride != null ? handoffOverride : deps != null ? deps.handoff() : null;
      if (complete && h > 0 && plan.handoff() && plan.driver() == Driver.STAGE && writer != null) {
        out.put("run.handoffRequired", true);
        SyncTimers.Span handoffSpan = timers.start();
        out.put("run.handoffWritten", writer.write(tipPoint()));
        timers.stop(SyncTimers.Phase.STAGE_HANDOFF, handoffSpan, 1);
      }
      timers.runEnded("settled-span " + plan.driver().name().toLowerCase(java.util.Locale.ROOT));
      if (complete && plan.stop().atHandoff()) {
        stopAndResume(blocks, h, h);
      }
      take("H", blocks, (int) stored);
      if (!complete) {
        take("end", blocks, (int) stored);
        out.put("run.refusal", refusal);
        return done(t0, n, stored, refusal);
      }
      phase = Phase.TAIL;
      long tailStart = System.nanoTime();
      long tailDigests = 0;
      timers.runStarted();
      if (tail > 0) {
        followApply(blocks.subList(h, h + 1), true);
        take("adopt", blocks, h + 1);
        tailDigests = digestMillis("adopt");
        int next = h + 1;
        if (plan.stop().inTail() > 0) {
          int stopAt = Math.min(n, h + plan.stop().inTail());
          followApply(blocks.subList(next, stopAt), true);
          stopAndResume(blocks, h, stopAt);
          next = stopAt;
        }
        if (next < n) {
          followApply(blocks.subList(next, n), true);
        }
      }
      out.put("time.phase.tail", (System.nanoTime() - tailStart) / 1_000_000L - tailDigests);
      timers.runEnded("tail " + plan.driver().name().toLowerCase(java.util.Locale.ROOT));
      take("end", blocks, n);
      if (plan.rollback() > 0 && n > plan.rollback()) {
        rollbackAndReapply(blocks, plan.rollback());
        take("rollback", blocks, n);
      }
    } catch (SettledCatchUpStore.Refusal r) {
      refusal = r.reason();
      out.put("run.refusal." + phase, refusal + ": " + r.getMessage());
    } catch (RuntimeException failed) {
      // A driver that cannot finish does not pass the gate: record why, and the missing digests
      // are differences.
      refusal = "error";
      out.put("run.error." + phase, failed.toString());
    }
    return done(t0, n, stored, refusal);
  }

  private enum Phase {
    SETTLED,
    TAIL
  }

  private Outcome done(long t0, int n, long stored, String refusal) {
    long ms = (System.nanoTime() - t0) / 1_000_000L;
    out.put("run.stored", stored).put("run.blocks", n).put("time.millis", ms);
    return new Outcome(out, n, stored, ms, refusal);
  }

  // ── the settled span ──

  /**
   * The handoff of a stage that ran again after a kill (the first one is written in {@link
   * #execute}, under the same condition). The writer is the one of the composition booted after the
   * stop. One refusal is a refusal: the run keeps {@code run.handoffWritten} true only when every
   * handoff was written.
   */
  private void handOffAgain(int h) {
    SettledCatchUpBoot.Handoff writer =
        handoffOverride != null ? handoffOverride : deps != null ? deps.handoff() : null;
    if (h > 0 && plan.handoff() && plan.driver() == Driver.STAGE && writer != null) {
      boolean writtenBefore = "true".equals(out.items().get("run.handoffWritten"));
      out.put("run.handoffWritten", writer.write(tipPoint()) && writtenBefore);
    }
  }

  /**
   * Stop the node after the first {@code applied} blocks and boot it again over the same database
   * directory (a {@link Stop}). A kill drops the volatile part of the chain store first, so the
   * store comes back at its immutable tip; the blocks above it are then fed again, as the network
   * would deliver them to the restarted node: the settled span through this driver's own path (the
   * stage runs again and hands off again), the tail as the follower. The digests taken before the
   * stop stand, and a boundary or freeze slot crossed a second time is not digested again.
   */
  private void stopAndResume(List<byte[]> blocks, int h, int applied) throws Exception {
    java.nio.file.Path volatileFragment = comp.dbDir().resolve("volatile-fragment");
    comp.close();
    if (plan.stop().kill()) {
      java.nio.file.Files.deleteIfExists(volatileFragment);
    }
    attach();
    int at = resumeIndex(blocks);
    out.put("run.stop.resumedAt." + applied, at);
    refeeding = true;
    try {
      if (at < h) {
        String refusal = driveSettled(blocks, at, h);
        if (refusal != null) {
          throw new IllegalStateException("the settled span was refused after a stop: " + refusal);
        }
        handOffAgain(h);
        at = h;
      }
      if (at < applied) {
        followApply(blocks.subList(at, applied), true);
      }
    } finally {
      refeeding = false;
    }
  }

  /** Drive blocks [0, h). Returns the refusal reason that ended it early, or null. */
  private String driveSettled(List<byte[]> blocks, int h) throws Exception {
    return driveSettled(blocks, 0, h);
  }

  /** As above for blocks [from, h): the settled span again, above what a kill left stored. */
  private String driveSettled(List<byte[]> blocks, int from, int h) throws Exception {
    switch (plan.driver()) {
      case CONVENTIONAL -> {
        try {
          // Every block through the follower's checks and the follow sink; the adoption chunk is
          // the follower's, and a refusal ends the drive like a refused fetch does.
          for (int i = from; i < h; i += ADOPT_CHUNK) {
            followApply(blocks.subList(i, Math.min(h, i + ADOPT_CHUNK)), true);
          }
          return null;
        } catch (SettledCatchUpStore.Refusal r) {
          return r.reason();
        }
      }
      case STAGE -> {
        return driveStage(blocks, from, h);
      }
      case RESIDUE -> {
        return driveResidue(blocks, from, h);
      }
    }
    throw new AssertionError();
  }

  private String driveStage(List<byte[]> blocks, int from, int h) throws Exception {
    SettledCatchUpStore store = newStore(blocks, h);
    int i = from;
    // The kill-and-resume variant inside the span applies to the first drive only.
    boolean restarted = plan.restartAfter() <= 0 || from > 0;
    while (i < h) {
      if (!restarted && i >= plan.restartAfter()) {
        // Kill and resume: the process goes away with the stored span in the ChainDb and the sinks;
        // the next boot replays it through the core sink (SnapshotBoot), and the stage resumes at
        // the ChainDb tip, as a restarted node does.
        restarted = true;
        comp.close();
        attach();
        store = newStore(blocks, h);
        i = resumeIndex(blocks);
        continue;
      }
      int to = Math.min(h, i + plan.batch());
      if (!restarted) {
        to = Math.min(to, plan.restartAfter());
      }
      try {
        store.applyAndStore(blocks.subList(i, to));
      } catch (SettledCatchUpStore.Refusal r) {
        return r.reason();
      }
      i = to;
    }
    return null;
  }

  private SettledCatchUpStore newStore(List<byte[]> blocks, int h) {
    SettledCatchUpStore.Checks checks = checks(coreWrapped);
    SettledCatchUpStore store =
        new SettledCatchUpStore(
            comp.chainDb(),
            comp.snapshotPoint(),
            checks,
            p -> true, // offline: the boundary is confirmed by the harness, which holds the chain
            () -> null,
            () -> {},
            comp.syncTimers());
    if (h > 0) {
      store.settledBoundary(ParityBlocks.meta(blocks.get(h - 1)).blockNo());
    }
    return store;
  }

  /** The checks of this run over {@code sink}: the follower's, a test's, or the applier alone. */
  private SettledCatchUpStore.Checks checks(BlockSink sink) {
    if (checksOverride != null) {
      return checksOverride.apply(comp, sink);
    }
    return plan.fullChecks()
        ? deps.checks()
        : new SettledCatchUpStore.Checks(null, null, null, comp.applier(sink));
  }

  /** The index after the block the ChainDb tip names. */
  private int resumeIndex(List<byte[]> blocks) {
    byte[] tip = comp.chainDb().tip().map(b -> b.hash()).orElse(null);
    if (tip == null) {
      return 0;
    }
    for (int i = 0; i < blocks.size(); i++) {
      if (Arrays.equals(ParityBlocks.meta(blocks.get(i)).hash(), tip)) {
        return i + 1;
      }
    }
    throw new IllegalStateException("the restarted ChainDb tip is not on the input chain");
  }

  private String driveResidue(List<byte[]> blocks, int from, int h) throws Exception {
    // The old path, as it was wired: the UTxO overlay applied directly, witnesses stubbed (the
    // old path's own batch verifier is not under test), no header fold.
    if (!(comp.snapshotUtxo() instanceof SnapshotUtxoLsm lsm)) {
      throw new IllegalStateException("the residue path needs the LSM UTxO");
    }
    ResidueLedgerStore store =
        new ResidueLedgerStore(comp.chainDb(), lsm, batch -> 0, b -> {}, comp.snapshotPoint());
    for (int i = from; i < h; i += plan.batch()) {
      store.applyAndStore(blocks.subList(i, Math.min(h, i + plan.batch())));
    }
    return null;
  }

  // ── the follower ──

  /**
   * The follower's apply for a run of blocks: its checks (when {@code verify} and the plan has
   * them), then store and fold of each block into the FOLLOW sink, in adoption chunks.
   */
  private void followApply(List<byte[]> run, boolean verify) {
    SettledCatchUpStore.Checks checks = checks(followWrapped);
    SettledCatchUpStore.Applier applier = comp.applier(followWrapped);
    // W0: the same phases, with the same names, as the multi-peer follower records them. The
    // harness has no network, so header intake is the decode alone and there is no body fetch.
    SyncTimers timers = comp.syncTimers();
    for (int from = 0; from < run.size(); from += ADOPT_CHUNK) {
      List<byte[]> chunk = run.subList(from, Math.min(run.size(), from + ADOPT_CHUNK));
      List<ChainDb.Block> stored = new ArrayList<>(chunk.size());
      for (byte[] raw : chunk) {
        ChainDb.Block block = ParityBlocks.chainBlock(raw);
        if (verify && checks != null) {
          SyncTimers.Span intake = timers.start();
          BlockHeader header = BlockHeader.decode(block.header());
          timers.stop(SyncTimers.Phase.FOLLOW_HEADER_INTAKE, intake, 1);
          if (checks.body() != null) {
            SyncTimers.Span bodySpan = timers.start();
            checks.body().verify(raw, header);
            timers.stop(SyncTimers.Phase.FOLLOW_BODY_CHECK, bodySpan, 1);
          }
          if (checks.header() != null) {
            SyncTimers.Span headerSpan = timers.start();
            checks.header().verify(header);
            timers.stop(SyncTimers.Phase.FOLLOW_HEADER_CHECK, headerSpan, 1);
          }
        }
        stored.add(block);
      }
      if (verify && checks != null && checks.ledger() != null) {
        List<ReorgCoordinator.ForkBlock> branch = new ArrayList<>(stored.size());
        for (int i = 0; i < stored.size(); i++) {
          ChainDb.Block b = stored.get(i);
          branch.add(
              new ReorgCoordinator.ForkBlock(
                  b, new LedgerPoint(b.slotNo(), b.hash()), chunk.get(i)));
        }
        SyncTimers.Span gateSpan = timers.start();
        checks.ledger().judge(branch);
        timers.stop(SyncTimers.Phase.FOLLOW_GATE, gateSpan, branch.size());
      }
      for (int i = 0; i < stored.size(); i++) {
        ChainDb.Block b = stored.get(i);
        SyncTimers.Span reorgSpan = timers.start();
        applier.apply(b, new LedgerPoint(b.slotNo(), b.hash()), chunk.get(i));
        timers.stop(SyncTimers.Phase.FOLLOW_REORG, reorgSpan, 1);
      }
    }
  }

  private void rollbackAndReapply(List<byte[]> blocks, int r) {
    int n = blocks.size();
    ParityBlocks.Meta target = ParityBlocks.meta(blocks.get(n - 1 - r));
    if (!comp.chainDb().rollbackTo(target.hash())) {
      throw new IllegalStateException("the ChainDb refused a rollback of " + r + " blocks");
    }
    followWrapped.rollbackTo(new LedgerPoint(target.slot(), target.hash()));
    // Re-apply the rolled-back blocks: the follower already validated them, and the header
    // validator stands past them, so only the store and fold run again.
    followApply(blocks.subList(n - r, n), false);
  }

  // ── plumbing ──

  private void attach() throws Exception {
    comp = boot.get();
    long window = comp.praos().randomnessStabilisationWindow();
    long start = comp.snapshotPoint() == null ? startSlot : comp.snapshotPoint().slotNo();
    if (boundaryState == null) {
      boundaryState = new BoundarySink.State(epochs, start);
    }
    coreWrapped =
        new BoundarySink(comp.coreSink(), epochs, window, boundaryState, this::onCrossing);
    followWrapped =
        new BoundarySink(comp.followSink(), epochs, window, boundaryState, this::onCrossing);
    deps =
        plan.fullChecks()
            ? comp.stageDeps(
                List.of("127.0.0.1:1", "127.0.0.1:2"),
                plan.driver() == Driver.STAGE ? coreWrapped : followWrapped)
            : null;
    if (plan.fullChecks() && deps == null) {
      throw new IllegalStateException("the stage wiring needs a snapshot boot with a core sink");
    }
  }

  private void onCrossing(BoundarySink.Crossing crossing) {
    if (!refeeding) {
      out.absorb(crossing.label(), StateDigest.light(comp));
    }
  }

  private long digestMillis(String label) {
    String v = out.items().get("time.digest." + label);
    return v == null ? 0 : Long.parseLong(v);
  }

  /** Digest the state after the first {@code applied} blocks of the input. */
  private void take(String label, List<byte[]> blocks, int applied) {
    touch(blocks, applied);
    long t0 = System.nanoTime();
    boolean scan = plan.utxoScan() && label.equals("end");
    out.absorb(label, StateDigest.full(comp, plan.settledDigest(), touched, scan));
    out.put("time.digest." + label, (System.nanoTime() - t0) / 1_000_000L);
  }

  /** Add the outputs spent or created by blocks [touchedUpTo, applied) to the touched set. */
  private void touch(List<byte[]> blocks, int applied) {
    for (; touchedUpTo < applied; touchedUpTo++) {
      BlockView view = BlockView.decode(blocks.get(touchedUpTo));
      if (!view.isConway()) {
        continue;
      }
      for (ConwayBlockBody.BlockTransaction btx :
          ConwayBlockBody.decode(view.bodySegments()).transactions()) {
        if (!btx.decoded()) {
          continue;
        }
        Transaction tx = btx.tx();
        touched.addAll(tx.inputs());
        for (int i = 0; i < tx.outputs().size(); i++) {
          touched.add(new Transaction.Input(tx.txId(), i));
        }
        if (tx.collateral() != null) {
          touched.addAll(tx.collateral().inputs());
          if (tx.collateral().returnOutput() != null) {
            touched.add(new Transaction.Input(tx.txId(), tx.outputs().size()));
          }
        }
      }
    }
  }

  private Point tipPoint() {
    return comp.chainDb().tip().map(b -> Point.at(b.slotNo(), b.hash())).orElseThrow();
  }

  private byte[] tamper(byte[] raw) {
    return plan.fault() == Fault.BODY
        ? ParityBlocks.tamperBody(raw)
        : ParityBlocks.tamperKesSignature(raw);
  }
}
