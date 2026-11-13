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

import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.node.perf.MetricsSections;
import com.zw3rk.bean.storage.ChainDb;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.LongConsumer;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;

/**
 * Boot glue of the settled catch-up stage: the fast way over the settled residue of a snapshot boot
 * (lode/plan/2026-10-07-fast-sync-node-default.md, sections 3.2 to 3.4, with the binding changes of
 * its "Independent review"). It replaces {@code TurboResidueBoot}.
 *
 * <p><b>The switch.</b> {@code -Dcardano.bean.sync.fastCatchUp=true} runs the stage; the default is
 * {@code false} in this workstream (the flip is workstream W7, after the parity gate). {@code
 * BEAN_TURBO_RESIDUE} is a deprecated alias: any value logs one WARNING and changes nothing, except
 * {@code 0} or {@code false}, which forces the stage off.
 *
 * <p><b>What the stage is.</b> The turbo fetch engine ({@link TurboResidueCatchUp}) delivers the
 * blocks of {@code (S, quorum tip − k]} in order and in parallel. {@link SettledCatchUpStore} then
 * runs the follower's own checks and the follower's own store-then-fold on each batch. One path
 * advances ledger state (the composed core sink) and one set of checks applies (the follower's).
 *
 * <p><b>The stage opens no connection the operator did not configure.</b> It fetches from the
 * follow set the operator configured: {@code --peers}, and, when {@code --ledger-peers N} is set,
 * the governor set that replaces it (the roots first, then public ledger-pool relays; {@code
 * PeerSelectionStage}). The engine runs with a closed pool (see {@link TurboResidueCatchUp}), so
 * there is no PeerSharing refill and no harvested ledger relay joins that set. With {@code
 * --ledger-peers} the minimum of {@link #MIN_RESPONDING_PEERS} and the strict majority are counted
 * over public relays, not over one configured root (owner decision D9).
 *
 * <p><b>What it guarantees</b> (each is a red-first test of workstream W4):
 *
 * <ul>
 *   <li>R1: before the first block is stored, the stage publishes its quorum tip and the time it
 *       saw it through {@link Deps#tipPublisher()}, the seam the follower uses for the network tip,
 *       so the forge gate reports "behind the network" and the producer cannot forge during the
 *       stage. A producer with no such seam does not run the stage.
 *   <li>R2: the boundary of every batch, and the handoff block, are confirmed by (slot, hash) with
 *       a strict majority of the probed peers before the batch is stored and before any nonce
 *       checkpoint is written.
 *   <li>The settled boundary is a block number: per pass the store takes {@code quorum tip − k} and
 *       stores no block above it; the handoff is refused above it; the snapshot height is asked of
 *       {@link #MIN_RESPONDING_PEERS} distinct peers; the answers of those that reply must agree
 *       (fewer replies are not refused by the probe), and the first validated block off S must
 *       follow it.
 *   <li>R3: the ledger judge is synchronous and never dropped.
 *   <li>R5: every probe has a deadline, the stage reads {@link Deps#running()} per batch and per
 *       pass, and a wall-clock budget bounds it.
 *   <li>R6: every early end is a WARNING and a count in {@code
 *       bean_sync_fast_catchup_fallback_total{reason}}.
 * </ul>
 *
 * <p><b>Failure model.</b> A {@link RuntimeException} (a refusal, a peer fault, a failed fold, a
 * refused or throwing handoff writer) ends the stage at WARNING and the follower takes over from
 * the last stored block. An {@link Error} is not caught: it ends the boot loudly, as it does
 * anywhere else in the node. "The follower takes over" does not cover it.
 *
 * <p><b>Findings this stage closes</b> (lode/plan/2026-10-07-fast-sync-node-default.md section 2,
 * and the untracked {@code DEFECTS.md} of the repository root; the stage is off by default until
 * W7):
 *
 * <ul>
 *   <li>V1, V2 (second decoder, no body commitment): the body check is the follower's {@code
 *       FetchedBlockVerifier} path; {@code MultiEraReplay} is not on this path.
 *   <li>V3 and DEFECTS D1 (no header validation, nonce folded before the store refuses): every
 *       header goes through the follower's validator before its block is stored, and no nonce is
 *       folded by the store.
 *   <li>V4, V5 and DEFECTS C5 (the default gate drops a catch-up chunk above its queue budget): the
 *       ledger judge runs synchronously over every chunk and is never dropped (review R3).
 *   <li>V6 to V9: the only state writer is the composed core sink, in the follower's order.
 *   <li>Review R1 (forging during the stage), R2 (boundary by hash), R5 (stalls, shutdown, budget)
 *       and R6 (visible fallback), R7 (the follower's instances).
 * </ul>
 *
 * Not closed here: DEFECTS C6 ({@code HeaderMonitor} in enforce admits an issuer with no stake)
 * applies to the single-peer path, which keeps {@code HeaderMonitor#check} as the follower does. C7
 * and C20 belong to the separate tools' {@code ChainStore}, which this stage does not use.
 *
 * <p>The minimum number of distinct responding peers is {@link #MIN_RESPONDING_PEERS} (the review's
 * recommendation D9, pending the owner). Below it the multi-peer stage does not run and says so.
 */
public final class SettledCatchUpBoot {

  private static final System.Logger LOG = System.getLogger(SettledCatchUpBoot.class.getName());

  /** The switch. Read once, at boot. */
  public static final String PROPERTY = "cardano.bean.sync.fastCatchUp";

  /** The wall-clock budget of the whole stage, in minutes. */
  public static final String BUDGET_PROPERTY = "cardano.bean.sync.fastCatchUp.budgetMinutes";

  /** The deprecated alias of the old turbo residue switch. */
  public static final String DEPRECATED_ENV = "BEAN_TURBO_RESIDUE";

  /** Review recommendation D9: the stage runs only if this many distinct peers answer the probe. */
  public static final int MIN_RESPONDING_PEERS = 2;

  /** The default wall-clock budget of the stage. */
  public static final long DEFAULT_BUDGET_MINUTES = 180;

  private static final long PROBE_DEADLINE_MILLIS = 15_000L;
  private static final AtomicBoolean METRICS_REGISTERED = new AtomicBoolean();

  private SettledCatchUpBoot() {}

  /** Runs the fetch engine and confirms a boundary. The test seam. */
  interface CatchUpEngine {
    TurboResidueCatchUp.Result run(SyncStore store, Point snapshotPoint);

    /** Whether a strict majority of the probed peers hold the block at {@code boundary}. */
    boolean confirm(Point boundary);

    /** Release what the engine holds. Called once, after the handoff confirmation. */
    default void close() {}
  }

  /** Writes the handoff state after the last stored block. Returns false when it refused. */
  @FunctionalInterface
  public interface Handoff {
    boolean write(Point handoffTip);
  }

  /**
   * Everything the stage needs from the node. Built only when the switch is on (see {@link
   * #maybeRunMultiPeer}), from the follower's own instances.
   *
   * @param peers {@code host:port} of the follow set; also the fetch set
   * @param byronSlotsPerEpoch used only for a Byron arm, which a Conway residue never has
   * @param securityParam k, the settled and volatile boundary depth in blocks
   * @param producing whether the node forges
   * @param running the node's running flag
   * @param tipPublisher the network-tip seam of the forge gate (slot of the quorum tip); null when
   *     the node has none
   * @param minPeers the minimum number of distinct peers that must answer the probe
   * @param checks the follower's checks and fold
   * @param handoff the nonce checkpoint writer (multi-peer), or null (single-peer: the header
   *     monitor stands at the handoff)
   * @param budgetMillis the wall-clock budget of the whole stage
   */
  public record Deps(
      List<String> peers,
      long networkMagic,
      long byronSlotsPerEpoch,
      long securityParam,
      Point snapshotPoint,
      ChainDb chainDb,
      boolean producing,
      BooleanSupplier running,
      LongConsumer tipPublisher,
      int minPeers,
      SettledCatchUpStore.Checks checks,
      Handoff handoff,
      long budgetMillis,
      SyncTimers timers) {

    public Deps {
      java.util.Objects.requireNonNull(timers, "timers (use SyncTimers.OFF)");
    }

    /** Deps with no per-phase timers ({@link SyncTimers#OFF}). */
    public Deps(
        List<String> peers,
        long networkMagic,
        long byronSlotsPerEpoch,
        long securityParam,
        Point snapshotPoint,
        ChainDb chainDb,
        boolean producing,
        BooleanSupplier running,
        LongConsumer tipPublisher,
        int minPeers,
        SettledCatchUpStore.Checks checks,
        Handoff handoff,
        long budgetMillis) {
      this(
          peers,
          networkMagic,
          byronSlotsPerEpoch,
          securityParam,
          snapshotPoint,
          chainDb,
          producing,
          running,
          tipPublisher,
          minPeers,
          checks,
          handoff,
          budgetMillis,
          SyncTimers.OFF);
    }
  }

  /**
   * What a call did. {@code fallbackReason} is null when the stage ran to its handoff or was off.
   */
  public record Report(boolean ran, long blocksStored, String fallbackReason) {
    static final Report OFF = new Report(false, 0, null);
  }

  /** Where the switches are read from. The test seam. */
  record Settings(
      UnaryOperator<String> property, UnaryOperator<String> env, long probeDeadlineMillis) {
    static Settings system() {
      return new Settings(System::getProperty, System::getenv, PROBE_DEADLINE_MILLIS);
    }
  }

  /** The wall-clock budget of the stage in milliseconds, from {@link #BUDGET_PROPERTY}. */
  public static long budgetMillis() {
    long minutes = Long.getLong(BUDGET_PROPERTY, DEFAULT_BUDGET_MINUTES);
    return Math.max(1, minutes) * 60_000L;
  }

  /** The switch alone: whether the stage is on. */
  public static boolean enabled() {
    return enabled(Settings.system(), "boot");
  }

  static boolean enabled(Settings settings, String path) {
    String alias = settings.env().apply(DEPRECATED_ENV);
    boolean aliasOff = false;
    if (alias != null && !alias.isBlank()) {
      aliasOff = alias.equals("0") || alias.equalsIgnoreCase("false");
      LOG.log(
          System.Logger.Level.WARNING,
          "[settled-catch-up] "
              + DEPRECATED_ENV
              + " is deprecated and ignored on the "
              + path
              + " path"
              + (aliasOff
                  ? ", except that 0 or false forces the stage off"
                  : ": it changes nothing")
              + ". Use -D"
              + PROPERTY
              + "=true|false.");
    }
    String p = settings.property().apply(PROPERTY);
    boolean on = p != null && p.trim().equalsIgnoreCase("true");
    return on && !aliasOff;
  }

  /** The MULTI-PEER ({@code --peers}) boot call. */
  public static Report maybeRunMultiPeer(Supplier<Deps> deps) {
    return run("multi-peer", deps, Settings.system(), SettledCatchUpBoot::realEngine);
  }

  /**
   * The SINGLE-PEER ({@code --target}) boot call. The stage does not run on this path in this
   * workstream: the single-peer follower judges each block with {@code BlockValidator#check} (which
   * throws in the default enforce posture), validates its context before the header state, folds
   * headers through {@code HeaderMonitor} and prunes the mempool, and the stage drives none of
   * that. One peer is also below {@link #MIN_RESPONDING_PEERS}. With the switch on this logs one
   * WARNING and counts one fallback, so the operator sees that the switch did nothing here.
   */
  public static Report maybeRunSinglePeer() {
    return runSinglePeer(Settings.system());
  }

  static Report runSinglePeer(Settings settings) {
    registerMetrics();
    if (!enabled(settings, "single-peer")) {
      return Report.OFF;
    }
    return fallback(
        "single-peer",
        SettledCatchUpMetrics.Reason.TOO_FEW_PEERS,
        "--target names one peer and the stage needs at least "
            + MIN_RESPONDING_PEERS
            + "; the single-peer follower's own per-block checks are not driven by the stage");
  }

  private static void registerMetrics() {
    if (METRICS_REGISTERED.compareAndSet(false, true)) {
      MetricsSections.shared().register("settled-catch-up", SettledCatchUpMetrics::render);
    }
  }

  static CatchUpEngine realEngine(TurboResidueCatchUp.Config config) {
    TurboResidueCatchUp engine = new TurboResidueCatchUp(config);
    return new CatchUpEngine() {
      @Override
      public TurboResidueCatchUp.Result run(SyncStore store, Point snapshotPoint) {
        return engine.run(store, snapshotPoint);
      }

      @Override
      public boolean confirm(Point boundary) {
        return engine.confirmBoundary(boundary);
      }

      @Override
      public void close() {
        engine.close();
      }
    };
  }

  /** Builds the engine for a configuration. */
  @FunctionalInterface
  interface EngineFactory {
    CatchUpEngine create(TurboResidueCatchUp.Config config);
  }

  static Report run(
      String path, Supplier<Deps> depsSupplier, Settings settings, EngineFactory engines) {
    registerMetrics();
    if (!enabled(settings, path)) {
      return Report.OFF;
    }
    Deps d;
    try {
      d = depsSupplier.get();
    } catch (RuntimeException e) {
      return fallback(path, SettledCatchUpMetrics.Reason.UNWIRED, "cannot build the stage: " + e);
    }
    if (d == null || d.snapshotPoint() == null || d.snapshotPoint().isOrigin()) {
      // Nothing went wrong (a Leios or from-genesis boot has no snapshot): one INFO line, no count.
      LOG.log(
          System.Logger.Level.INFO,
          "[settled-catch-up] "
              + path
              + " stage not run: not a snapshot boot — the follower catches up normally");
      return new Report(false, 0, SettledCatchUpMetrics.Reason.UNWIRED);
    }
    List<FromGenesisSync.Peer> peers = parsePeers(d.peers());
    if (peers.size() < Math.max(1, d.minPeers())) {
      return fallback(
          path,
          SettledCatchUpMetrics.Reason.TOO_FEW_PEERS,
          peers.size() + " usable peer(s) configured; the stage needs at least " + d.minPeers());
    }
    if (d.producing() && d.tipPublisher() == null) {
      // R1: a producer must be told "behind the network" before the first store. Without the seam
      // the forge gate fails open, so the stage must not run.
      return fallback(
          path,
          SettledCatchUpMetrics.Reason.UNWIRED,
          "this producer has no network-tip signal for the forge gate");
    }
    long deadline = System.nanoTime() + d.budgetMillis() * 1_000_000L;
    Supplier<String> stopReason =
        () ->
            !d.running().getAsBoolean()
                ? SettledCatchUpMetrics.Reason.SHUTDOWN
                : System.nanoTime() - deadline > 0 ? SettledCatchUpMetrics.Reason.BUDGET : null;
    AtomicReference<Tip> lastQuorumTip = new AtomicReference<>();
    TurboResidueCatchUp.Config cfg =
        TurboResidueCatchUp.Config.forNetwork(
                peers, d.networkMagic(), d.byronSlotsPerEpoch(), d.securityParam())
            .withGuards(
                new TurboResidueCatchUp.Guards(
                    stopReason,
                    d.minPeers(),
                    settings.probeDeadlineMillis(),
                    tip -> {
                      lastQuorumTip.set(tip);
                      publish(d, tip);
                    }));
    CatchUpEngine engine = engines.create(cfg);
    try {
      return runStage(path, d, peers.size(), engine, stopReason, lastQuorumTip);
    } finally {
      engine.close();
    }
  }

  private static Report runStage(
      String path,
      Deps d,
      int peerCount,
      CatchUpEngine engine,
      Supplier<String> stopReason,
      AtomicReference<Tip> lastQuorumTip) {
    SettledCatchUpStore store =
        new SettledCatchUpStore(
            d.chainDb(),
            d.snapshotPoint(),
            d.checks(),
            engine::confirm,
            stopReason,
            () -> {
              Tip t = lastQuorumTip.get();
              if (t != null) {
                publish(d, t);
              }
            },
            d.timers());
    LOG.log(
        System.Logger.Level.INFO,
        String.format(
            "[settled-catch-up] %s stage over the settled residue from snapshot slot %d via %d"
                + " peer(s) (k=%d)",
            path, d.snapshotPoint().slotNo(), peerCount, d.securityParam()));
    TurboResidueCatchUp.Result result;
    try {
      result = engine.run(store, d.snapshotPoint());
    } catch (RuntimeException e) {
      // The blocks stored before the fault stay stored, so they are reported and counted.
      SettledCatchUpMetrics.blocks(store.storedBlocks());
      Report r = fallback(path, SettledCatchUpMetrics.Reason.ERROR, "the stage threw: " + e);
      return new Report(store.storedBlocks() > 0, store.storedBlocks(), r.fallbackReason());
    }
    SettledCatchUpMetrics.blocks(store.storedBlocks());
    String ended = result.fallbackReason();
    if (ended != null) {
      // R6: every early end is one WARNING and one count, whatever ended it.
      SettledCatchUpMetrics.fallback(ended);
      LOG.log(
          System.Logger.Level.WARNING,
          "[settled-catch-up] "
              + path
              + " stage ended early ("
              + ended
              + "): "
              + store.storedBlocks()
              + " blocks stored; no nonce checkpoint is written and the follower takes over from"
              + " the last stored block");
      return new Report(store.storedBlocks() > 0, store.storedBlocks(), ended);
    }
    try {
      return handOff(path, d, engine, store, lastQuorumTip);
    } catch (RuntimeException e) {
      // The stage is never a boot dependency: a throw from the sink check, the confirmation or the
      // checkpoint writer is one counted WARNING, and the follower takes over. An Error is not
      // caught.
      return fallback(
          path,
          SettledCatchUpMetrics.Reason.CHECKPOINT_REFUSED,
          "the handoff threw: " + e + "; writing no further state",
          store.storedBlocks());
    }
  }

  /** The handoff: every check that must hold before the nonce checkpoint seeds the follower. */
  private static Report handOff(
      String path,
      Deps d,
      CatchUpEngine engine,
      SettledCatchUpStore store,
      AtomicReference<Tip> lastQuorumTip) {
    if (store.storedBlocks() == 0 || d.chainDb().tip().isEmpty()) {
      return new Report(false, 0, null);
    }
    Point tip = d.chainDb().tip().map(b -> Point.at(b.slotNo(), b.hash())).orElseThrow();
    // Plan 3.4: the composed sink must stand at the handoff block H before a checkpoint seeds the
    // follower with the state at H.
    if (!store.sinkAtStoreTip()) {
      return fallback(
          path,
          SettledCatchUpMetrics.Reason.SINK_NOT_AT_STORE,
          "the composed sink does not stand at the handoff block at slot "
              + tip.slotNo()
              + "; writing no nonce checkpoint",
          store.storedBlocks());
    }
    // The settled boundary, by block number: the handoff block is at or below the last quorum tip
    // minus k. A nonce checkpoint at a volatile block would seed the follower with a state a
    // reorg can undo.
    Tip quorum = lastQuorumTip.get();
    long tipBlockNo = d.chainDb().tip().map(b -> b.blockNo()).orElseThrow();
    if (quorum == null) {
      // Nothing bounds the handoff: the real engine publishes a quorum tip before every pass.
      return fallback(
          path,
          SettledCatchUpMetrics.Reason.NO_TIP_QUORUM,
          "no quorum tip was published, so the handoff block is not bounded; writing no nonce"
              + " checkpoint",
          store.storedBlocks());
    }
    if (tipBlockNo > quorum.blockNo() - d.securityParam()) {
      return fallback(
          path,
          SettledCatchUpMetrics.Reason.ABOVE_SETTLED_BOUNDARY,
          "the handoff block "
              + tipBlockNo
              + " is above the settled boundary (quorum tip "
              + quorum.blockNo()
              + " - k "
              + d.securityParam()
              + "); writing no nonce checkpoint",
          store.storedBlocks());
    }
    // R2: the handoff block is confirmed again, by (slot, hash), right before the checkpoint that
    // seeds the follower is written.
    if (!engine.confirm(tip)) {
      return fallback(
          path,
          SettledCatchUpMetrics.Reason.BOUNDARY_UNCONFIRMED,
          "a majority of the probed peers does not hold the handoff block at slot "
              + tip.slotNo()
              + "; writing no nonce checkpoint",
          store.storedBlocks());
    }
    SyncTimers.Span handoffSpan = d.timers().start();
    boolean handoffWritten = d.handoff() == null || d.handoff().write(tip);
    d.timers().stop(SyncTimers.Phase.STAGE_HANDOFF, handoffSpan, 1);
    if (!handoffWritten) {
      return fallback(
          path,
          SettledCatchUpMetrics.Reason.CHECKPOINT_REFUSED,
          "the nonce checkpoint was refused; the follower re-derives η from the snapshot",
          store.storedBlocks());
    }
    return new Report(true, store.storedBlocks(), null);
  }

  private static void publish(Deps d, Tip tip) {
    if (d.tipPublisher() != null) {
      d.tipPublisher().accept(tip.point().slotNo());
    }
  }

  private static Report fallback(String path, String reason, String why) {
    return fallback(path, reason, why, 0);
  }

  /** As above, after {@code stored} blocks were stored: they stay stored and are reported. */
  private static Report fallback(String path, String reason, String why, long stored) {
    SettledCatchUpMetrics.fallback(reason);
    LOG.log(
        System.Logger.Level.WARNING,
        "[settled-catch-up] "
            + path
            + " stage not run or ended ("
            + reason
            + "): "
            + why
            + " — the follower catches up normally");
    return new Report(stored > 0, stored, reason);
  }

  /** Parse {@code host:port} follow strings into fetch peers (unparseable ones dropped). */
  static List<FromGenesisSync.Peer> parsePeers(List<String> hostPorts) {
    java.util.Set<FromGenesisSync.Peer> out = new java.util.LinkedHashSet<>();
    for (String hp : hostPorts) {
      int c = hp.lastIndexOf(':');
      if (c <= 0) {
        continue;
      }
      String host = hp.substring(0, c);
      if (host.startsWith("[") && host.endsWith("]")) {
        host = host.substring(1, host.length() - 1); // strip [ipv6] brackets
      }
      try {
        out.add(new FromGenesisSync.Peer(host, Integer.parseInt(hp.substring(c + 1))));
      } catch (NumberFormatException skip) {
        // a non-numeric port: drop this peer
      }
    }
    return new ArrayList<>(out); // one entry per host:port, in the operator's order
  }
}
