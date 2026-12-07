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
package com.zw3rk.bean.node.mithril;

import com.zw3rk.bean.diagnostics.mithril.MithrilCertificate;
import com.zw3rk.bean.diagnostics.mithril.ProtocolMessage;
import com.zw3rk.bean.network.mux.NodeFatal;
import com.zw3rk.bean.node.mithril.MithrilEntityFlags.Mode;
import com.zw3rk.bean.node.mithril.MithrilSignerLoop.TickOutcome;
import com.zw3rk.bean.node.perf.MetricsSections;
import com.zw3rk.bean.observability.Cdf;
import com.zw3rk.bean.storage.ChainDb;
import java.io.IOException;
import java.lang.System.Logger.Level;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.LongPredicate;
import java.util.function.LongSupplier;

/**
 * The three new signed entities ({@code CardanoStakeDistribution}, {@code CardanoDatabase}, {@code
 * CardanoTransactions}) behind {@link MithrilEntityFlags}, run beside {@link MithrilSignerLoop}'s
 * unchanged {@code MithrilStakeDistribution} path (plan section 5 S2, section 9).
 *
 * <h2>Isolation (nothing here can delay MSD, the follow loop or forging)</h2>
 *
 * The runtime owns ONE virtual worker thread; the signer loop's tick only sets a flag ({@link
 * #kick()}, never blocks) and merges the last finished outcome ({@link #drain()}). A hanging
 * aggregator call, a slow digest or a throwing builder therefore stalls only this worker: the loop
 * thread still signs MSD on its own cadence. Per-kind work runs in its own try/catch, so one kind's
 * failure never blocks the next. The worker never touches the forge path; it reads the chain
 * through {@link ChainDb#tip()} (lock-free) and the stores' own read paths.
 *
 * <h2>One run</h2>
 *
 * A <b>full</b> run (the loop's tick) first drives the store maintainers with bounded work ({@link
 * SettledRangeAppender}, {@link CdbCacheExtender}), then walks the kinds in enum order (MSD only in
 * {@link Mode#SHADOW}, then CSD, CDB, CTx). A <b>CTx</b> run (the {@link CtxArm} wake-up, at most 5
 * s apart) walks only CTx. At most ONE signature is POSTed per run, the first remaining kind in
 * enum order, as the stock signer picks one type per cycle (draft section 2 item 1). Per kind:
 *
 * <ol>
 *   <li>mode OFF: skipped (CDB OFF leaves the legacy CardanoDatabase path in the loop untouched);
 *   <li>allowed this epoch? {@code protocol-configuration(E-1)} (M9) and, when required, the
 *       advertised features; unknown configuration fails closed;
 *   <li>SHADOW, or SIGN while the policy has the kind disabled: {@link ShadowComparator} against
 *       the newest sealed artifacts, never a POST; clean matches re-enable an automatic disable;
 *   <li>SIGN: beacon, (CSD) boundary guard, {@link EntityPolicy#admit} (ledger terminal state,
 *       attempt budget, per-kind backoff), M7 hold, registration + eligibility, build, lottery,
 *       POST.
 * </ol>
 *
 * <p>Only a real POST is recorded as an attempt; a not-ready kind never burns the attempt budget.
 * 201/202 and a terminal 4xx (including 410) record a terminal outcome, so no identical body is
 * ever sent twice, across restarts too ({@link FileBeaconLedger}). A 5xx or network failure records
 * an attempt; two consecutive 500s auto-disable the kind ({@link EntityPolicy}).
 *
 * <h2>Upstream behaviour mirrored (all at mithril 3f6cb73f)</h2>
 *
 * <ul>
 *   <li>One entity is signed per cycle: mithril-signer/src/services/certifier.rs:109-122.
 *   <li>POST answers 201/202/410/404/500: mithril-aggregator/src/http_server/routes/
 *       signatures_routes.rs:113-148.
 *   <li>The buffered 202 is replaced by a later one of the same (type, party): mithril-aggregator/
 *       src/database/query/buffered_single_signature/
 *       insert_or_replace_buffered_single_signature.rs:45.
 *   <li>Allowed entity types of epoch E come from protocol-configuration(E-1) ({@code
 *       configuration_for_aggregation}): mithril-signer/src/services/epoch_service.rs:217-223.
 *   <li>A signer whose epoch differs from the aggregator's waits: mithril-signer/src/runtime/
 *       state_machine.rs:237-259 (see {@link #settingsAdvertising}).
 * </ul>
 *
 * <h2>M7 (never two beacons ahead)</h2>
 *
 * The aggregator buffers a 202 with {@code insert or replace} per (type, party), so a second beacon
 * posted while the first is still buffered loses the first. After a 202 the next, different beacon
 * of that kind is held until the first appears among the sealed artifacts or the kind's open window
 * ({@link #holdWindowNanos}) has passed; both outcomes are counted.
 */
final class MithrilEntityRuntime implements AutoCloseable {

  private static final System.Logger LOG = System.getLogger(MithrilEntityRuntime.class.getName());

  /** How long the cached features and epoch settings stay fresh. */
  static final long SETTINGS_TTL_NANOS = Duration.ofSeconds(30).toNanos();

  /** Minimum spacing of the sealed-artifact polls of one kind (shadow and the M7 hold). */
  static final long ARTIFACT_POLL_NANOS = Duration.ofSeconds(30).toNanos();

  /** Wall-clock budget for the maintainers per full run. */
  static final long MAINTENANCE_BUDGET_NANOS = Duration.ofSeconds(2).toNanos();

  /** How long a signer set without bean's own key stays cached before it is read again. */
  static final long NOT_ELIGIBLE_RETRY_NANOS = Duration.ofSeconds(60).toNanos();

  /** How often the counters are summarised at INFO. */
  static final long SUMMARY_INTERVAL_NANOS = Duration.ofMinutes(5).toNanos();

  /** Sealed artifacts examined per shadow poll. */
  private static final int SHADOW_EXAMINE = 3;

  private static final int MAX_NOT_COMPARABLE = 256;

  private static final int MAX_AWAITING_SEAL = 16;

  private static final SignedEntityKind[] SIGNING_ORDER = {
    SignedEntityKind.CARDANO_STAKE_DISTRIBUTION,
    SignedEntityKind.CARDANO_DATABASE,
    SignedEntityKind.CARDANO_TRANSACTIONS
  };

  /** Everything the runtime is built from (tests build it directly with fakes). */
  record Wiring(
      MithrilEntityFlags flags,
      Map<SignedEntityKind, EntityMessageBuilder> builders,
      BeaconLedger ledger,
      EntityPolicy policy,
      MithrilMetrics metrics,
      MithrilChainObserver observer,
      SignerAggregatorClient aggregator,
      MithrilSignerKeyCustody custody,
      MithrilSignerLoop.SignerContext context,
      LotteryParamsSource lottery,
      LongPredicate registeredAtRecordingEpoch,
      LongSupplier volatileTipBlockNo,
      LongPredicate csdBoundarySettled,
      boolean requireEntityAdvertised,
      SettledRangeAppender appender,
      CdbCacheExtender extender,
      ChainDb armChainDb,
      AutoCloseable resources,
      boolean inline,
      LongSupplier nanoClock,
      Path heldDir,
      LongSupplier wallClockMillis) {

    /** Without a persisted M7 hold (the in-memory behaviour). */
    Wiring(
        MithrilEntityFlags flags,
        Map<SignedEntityKind, EntityMessageBuilder> builders,
        BeaconLedger ledger,
        EntityPolicy policy,
        MithrilMetrics metrics,
        MithrilChainObserver observer,
        SignerAggregatorClient aggregator,
        MithrilSignerKeyCustody custody,
        MithrilSignerLoop.SignerContext context,
        LotteryParamsSource lottery,
        LongPredicate registeredAtRecordingEpoch,
        LongSupplier volatileTipBlockNo,
        LongPredicate csdBoundarySettled,
        boolean requireEntityAdvertised,
        SettledRangeAppender appender,
        CdbCacheExtender extender,
        ChainDb armChainDb,
        AutoCloseable resources,
        boolean inline,
        LongSupplier nanoClock) {
      this(
          flags,
          builders,
          ledger,
          policy,
          metrics,
          observer,
          aggregator,
          custody,
          context,
          lottery,
          registeredAtRecordingEpoch,
          volatileTipBlockNo,
          csdBoundarySettled,
          requireEntityAdvertised,
          appender,
          extender,
          armChainDb,
          resources,
          inline,
          nanoClock,
          null,
          System::currentTimeMillis);
    }
  }

  private final Wiring w;
  private final Map<SignedEntityKind, EntityMessageBuilder> builders;
  private final Semaphore wake = new Semaphore(0);
  private final AtomicBoolean fullPending = new AtomicBoolean();
  private final AtomicBoolean ctxPending = new AtomicBoolean();
  private final ConcurrentHashMap<String, LongAdder> counters = new ConcurrentHashMap<>();

  // Worker-confined state (the worker, or the one caller in inline mode).
  private final Map<SignedEntityKind, Long> lastArtifactPoll =
      new EnumMap<>(SignedEntityKind.class);

  /** Sealed artifacts that could not be compared (in memory only): not re-fetched every poll. */
  private final Set<String> notComparable = new HashSet<>();

  private final Map<SignedEntityKind, Held> held = new EnumMap<>(SignedEntityKind.class);

  /** Beacons bean signed (201/202) and not yet compared with their sealed certificate. */
  private final Map<SignedEntityKind, Map<String, Signed>> awaitingSeal =
      new EnumMap<>(SignedEntityKind.class);

  /** What bean signed for a beacon: the full message, kept as signed (no recomputation later). */
  private record Signed(Beacon beacon, ProtocolMessage message) {}

  private final Map<SignedEntityKind, Long> lastSealPoll = new EnumMap<>(SignedEntityKind.class);
  // Insertion-ordered so the oldest in-flight timers are the ones evicted (ZD195).
  private final Map<String, MithrilMetrics.Timing> visibleSince =
      java.util.Collections.synchronizedMap(new java.util.LinkedHashMap<>());
  private SignerAggregatorClient.EpochSettings settings;
  private long settingsAt;
  private SignerAggregatorClient.AggregatorFeatures features;
  private long featuresAt;
  private SignerAggregatorClient.ProtocolConfiguration configuration;
  private long configurationEpoch = Long.MIN_VALUE;
  private long configurationFailedAt;
  private long configurationFailedEpoch = Long.MIN_VALUE;
  private long signerSetEpoch = Long.MIN_VALUE;
  private long signerSetAt;
  private boolean signerSetEligible;
  private List<MithrilAvk.Party> signerSet = List.of();
  // PERF-ALLOC-S2-07: the epoch's cached aggregate verification key and this signer's index in
  // it, so signing ticks skip the full-set AVK rebuild. Refreshed with the signer set (and when
  // the epoch or key changes); only populated while eligible, since signerIndex throws for a
  // key outside the set.
  private long cachedAvkEpoch = Long.MIN_VALUE;
  private byte[] cachedAvkOwnVk;
  private MithrilAvk.Avk cachedAvk;
  private int cachedSignerIndex = -1;
  private long seedEpoch = Long.MIN_VALUE;
  private long seedAt;
  private MithrilSignerLoop.SeedParts seed;
  private boolean postedThisRun;
  private String lastMaintenanceError;
  private long lastSummaryAt;

  private TickOutcome pending;
  private volatile Thread worker;
  private volatile CtxArm arm;
  private volatile boolean stopping;
  private volatile MetricsSections.Registration metricsRegistration;

  /** Set once a non-fatal Throwable escaped opt-in entity code: no non-MSD code runs again. */
  private volatile boolean faulted;

  private record Held(String key, long atNanos) {}

  // ------------------------------------------------------------------------------ held file

  private Path heldFile(SignedEntityKind kind) {
    return w.heldDir() == null ? null : w.heldDir().resolve(kind.wireTag() + ".held");
  }

  /** Remember the queued beacon across a restart: its key, then the wall-clock millis (atomic). */
  private void persistHeld(SignedEntityKind kind, Held h) {
    Path f = heldFile(kind);
    if (f == null) {
      return;
    }
    try {
      Files.createDirectories(f.getParent());
      Path tmp = f.resolveSibling(f.getFileName() + ".tmp");
      writeDurably(
          tmp,
          (h.key() + "\n" + w.wallClockMillis().getAsLong())
              .getBytes(java.nio.charset.StandardCharsets.UTF_8));
      Files.move(tmp, f, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
      forceDirectory(f.getParent());
    } catch (IOException | RuntimeException e) {
      count("held_persist_errors");
      LOG.log(
          Level.WARNING,
          () -> "mithril: cannot persist the M7 hold of " + kind.wireTag() + ": " + e);
    }
  }

  /**
   * Write {@code bytes} to {@code tmp} and fsync it before the caller's atomic move (ZD196):
   * after a power loss the renamed hold file must carry its payload, not be empty or torn.
   */
  static void writeDurably(Path tmp, byte[] bytes) throws IOException {
    try (java.nio.channels.FileChannel ch =
        java.nio.channels.FileChannel.open(
            tmp,
            StandardOpenOption.CREATE,
            StandardOpenOption.WRITE,
            StandardOpenOption.TRUNCATE_EXISTING)) {
      java.nio.ByteBuffer buf = java.nio.ByteBuffer.wrap(bytes);
      while (buf.hasRemaining()) {
        ch.write(buf);
      }
      ch.force(true);
    }
  }

  /** fsync the directory so the rename is durable; a filesystem that cannot is tolerated. */
  static void forceDirectory(Path dir) throws IOException {
    try (java.nio.channels.FileChannel ch =
        java.nio.channels.FileChannel.open(dir, StandardOpenOption.READ)) {
      ch.force(true);
    } catch (UnsupportedOperationException | java.nio.file.AccessDeniedException ignored) {
      // not forceable here; the rename itself is still atomic
    }
  }

  private void clearHeld(SignedEntityKind kind) {
    held.remove(kind);
    Path f = heldFile(kind);
    if (f != null) {
      try {
        Files.deleteIfExists(f);
      } catch (IOException e) {
        LOG.log(
            Level.WARNING,
            () -> "mithril: cannot clear the M7 hold of " + kind.wireTag() + ": " + e);
      }
    }
  }

  /** Reload the holds a previous run left (an unreadable file is ignored: no hold, as before). */
  private void loadHeld() {
    for (SignedEntityKind kind : SignedEntityKind.values()) {
      Path f = heldFile(kind);
      try {
        if (f == null || !Files.isRegularFile(f)) {
          continue;
        }
        String text = Files.readString(f);
        int nl = text.lastIndexOf('\n');
        long ageNanos =
            Math.max(
                    0,
                    w.wallClockMillis().getAsLong() - Long.parseLong(text.substring(nl + 1).trim()))
                * 1_000_000L;
        held.put(kind, new Held(text.substring(0, nl), w.nanoClock().getAsLong() - ageNanos));
      } catch (IOException | RuntimeException e) {
        LOG.log(
            Level.WARNING,
            () -> "mithril: ignoring an unreadable M7 hold of " + kind.wireTag() + ": " + e);
      }
    }
  }

  MithrilEntityRuntime(Wiring wiring) {
    this.w = wiring;
    this.builders = new EnumMap<>(SignedEntityKind.class);
    this.builders.putAll(wiring.builders());
    if (wiring.flags().msd() == Mode.SHADOW) {
      this.builders.putIfAbsent(
          SignedEntityKind.MITHRIL_STAKE_DISTRIBUTION, new MsdShadowBuilder());
    }
    this.lastSummaryAt = wiring.nanoClock().getAsLong();
    loadHeld();
  }

  /**
   * MSD has no entity part (upstream's message is the seed parts alone), so shadow is trivial: it
   * suppresses posting and produces no comparison evidence (see {@link MithrilEntityFlags.Mode}).
   */
  private static final class MsdShadowBuilder implements EntityMessageBuilder {
    @Override
    public SignedEntityKind kind() {
      return SignedEntityKind.MITHRIL_STAKE_DISTRIBUTION;
    }

    @Override
    public Optional<Beacon> beaconFor(TimePoint timePoint) {
      return Optional.of(new Beacon.MithrilStakeDistribution(timePoint.epoch()));
    }

    @Override
    public ProtocolMessage entityParts(Beacon beacon) {
      return new ProtocolMessage(new EnumMap<>(ProtocolMessage.PartKey.class));
    }
  }

  // ------------------------------------------------------------------------------ lifecycle

  /** Whether the loop's own MSD path may sign (false only in {@link Mode#SHADOW}). */
  boolean msdSigns() {
    return w.flags().msd() == Mode.SIGN;
  }

  Mode mode(SignedEntityKind kind) {
    return w.flags().mode(kind);
  }

  /** Start the worker and, for CTx, the tip-armed wake-up. A no-op for an inline runtime. */
  synchronized void start() {
    if (metricsRegistration == null) {
      metricsRegistration = MetricsSections.shared().register("mithril-entities", this::prometheus);
    }
    if (w.inline() || worker != null) {
      return;
    }
    worker =
        Thread.ofVirtual()
            .name("mithril-entities")
            .uncaughtExceptionHandler(NodeFatal.HANDLER)
            .start(this::workerLoop);
    if (w.armChainDb() != null && builders.containsKey(SignedEntityKind.CARDANO_TRANSACTIONS)) {
      CtxArm a = new CtxArm(w.armChainDb(), w.aggregator(), v -> armCtx());
      arm = a;
      a.start();
    }
  }

  /**
   * Request a full run. Never blocks: a worker still busy with an earlier run simply picks the flag
   * up when it finishes (flags coalesce, so a hung worker queues nothing). Inline runtimes (tests)
   * run it on the caller's thread.
   */
  void kick() {
    if (w.inline()) {
      runGuarded(true);
      return;
    }
    fullPending.set(true);
    wake.release();
  }

  /** Request a CTx-only run (the {@link CtxArm} wake-up). Never blocks. */
  void armCtx() {
    if (w.inline()) {
      return;
    }
    ctxPending.set(true);
    wake.release();
  }

  /**
   * Stop the worker and wait up to {@code timeout}; closes the stores only once the worker is gone.
   *
   * @return whether no worker is running when this returns
   */
  boolean stopAndJoin(Duration timeout) {
    long deadline = System.nanoTime() + timeout.toNanos(); // arm and worker share one bound
    stopping = true;
    Thread t = worker;
    if (t != null) {
      t.interrupt(); // both threads are told to stop before either is awaited
    }
    CtxArm a = arm;
    if (a != null) {
      a.close(timeout);
    }
    boolean exited = true;
    if (t != null) {
      try {
        exited = t.join(Duration.ofNanos(Math.max(0, deadline - System.nanoTime())));
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        exited = !t.isAlive();
      }
    }
    if (exited) {
      close();
    }
    return exited;
  }

  /** The {@code /metrics} text of this runtime (see {@link MithrilPrometheus}). */
  String prometheus() {
    return MithrilPrometheus.render(counters(), w.metrics(), w.policy()::isEnabled);
  }

  @Override
  public void close() {
    MetricsSections.Registration reg = metricsRegistration;
    if (reg != null) {
      reg.close();
    }
    try {
      if (w.resources() != null) {
        w.resources().close();
      }
    } catch (Exception e) {
      LOG.log(Level.WARNING, "mithril: closing the entity stores failed", e);
    }
  }

  private void workerLoop() {
    while (!Thread.currentThread().isInterrupted() && !stopping) {
      try {
        wake.tryAcquire(60, TimeUnit.SECONDS);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        return;
      }
      wake.drainPermits();
      boolean full = fullPending.getAndSet(false);
      boolean ctx = ctxPending.getAndSet(false);
      if (full) {
        runGuarded(true);
      } else if (ctx) {
        runGuarded(false);
      }
    }
  }

  // ------------------------------------------------------------------------------ outcomes

  /** The most significant outcome of the runs finished since the last call, then reset. */
  synchronized Optional<TickOutcome> drain() {
    TickOutcome p = pending;
    pending = null;
    return Optional.ofNullable(p);
  }

  private synchronized void merge(TickOutcome o) {
    if (o != null) {
      pending = pending == null ? o : MithrilSignerLoop.moreSignificant(pending, o);
    }
  }

  /** Counter snapshot (name to value), sorted; also what the periodic INFO summary prints. */
  Map<String, Long> counters() {
    Map<String, Long> out = new TreeMap<>();
    counters.forEach((k, v) -> out.put(k, v.sum()));
    return out;
  }

  private void count(String name) {
    counters.computeIfAbsent(name, k -> new LongAdder()).increment();
  }

  private void runGuarded(boolean full) {
    try {
      merge(run(full));
    } catch (Exception e) {
      count("run_errors");
      LOG.log(Level.WARNING, "mithril: entity run failed (will retry next cycle)", e);
    } catch (Throwable t) {
      onThrowable(t, "run");
    }
    try {
      logSummaryIfDue();
    } catch (RuntimeException e) {
      // Diagnostics only: a formatting fault must not end the worker, whose uncaught handler halts
      // the node (plan section 10 item 6).
      count("summary_errors");
      LOG.log(Level.WARNING, "mithril: entity summary failed: " + e);
    }
  }

  /**
   * Plan section 10 item 6. A {@link VirtualMachineError} other than {@link StackOverflowError}
   * follows the node-wide policy (WS78: report and halt, then rethrow so this thread ends too). Any
   * other {@link Throwable} in opt-in entity code disables the non-MSD entities (persisted) and
   * stops all non-MSD work in this runtime; MSD and forging are never touched.
   */
  private void onThrowable(Throwable t, String where) {
    if (t instanceof VirtualMachineError && !(t instanceof StackOverflowError)) {
      NodeFatal.fail("mithril-entities", t);
      if (t instanceof Error err) {
        throw err;
      }
    }
    faulted = true;
    count("entity_faults");
    LOG.log(
        Level.ERROR,
        "mithril: ENTITIES DISABLED after "
            + t.getClass().getName()
            + " in "
            + where
            + " — CSD, CDB and CTx will not sign or run until an operator re-enables them; MSD and"
            + " forging are unaffected",
        t);
    for (SignedEntityKind kind : SIGNING_ORDER) {
      try {
        w.policy().disable(kind, "Throwable in entity code: " + t.getClass().getName());
      } catch (RuntimeException persistFailed) {
        LOG.log(
            Level.WARNING,
            () -> "mithril: cannot persist the disable of " + kind + ": " + persistFailed);
      }
    }
  }

  private void logSummaryIfDue() {
    long now = w.nanoClock().getAsLong();
    if (now - lastSummaryAt < SUMMARY_INTERVAL_NANOS) {
      return;
    }
    lastSummaryAt = now;
    StringBuilder sb = new StringBuilder("mithril: entity counters");
    counters().forEach((k, v) -> sb.append(' ').append(k).append('=').append(v));
    for (SignedEntityKind kind : SignedEntityKind.values()) {
      for (MithrilMetrics.ResponseBucket b : MithrilMetrics.ResponseBucket.values()) {
        long n = w.metrics().responseCount(kind, b);
        if (n > 0) {
          sb.append(' ').append(kind.wireTag()).append('.').append(b).append('=').append(n);
        }
      }
      for (ShadowComparator.Verdict v : ShadowComparator.Verdict.values()) {
        long n = w.metrics().shadowCount(kind, v);
        if (n > 0) {
          sb.append(' ').append(kind.wireTag()).append(".shadow_").append(v).append('=').append(n);
        }
      }
    }
    for (SignedEntityKind kind : SignedEntityKind.values()) {
      for (MithrilMetrics.TimerName t : MithrilMetrics.TimerName.values()) {
        Cdf c = w.metrics().timerSnapshot(kind, t);
        if (c.count() > 0) {
          sb.append(' ')
              .append(kind.wireTag())
              .append('.')
              .append(t)
              .append("{n=")
              .append(c.count())
              .append(" p50=")
              .append(ms(c.p50()))
              .append(" p95=")
              .append(ms(c.percentile(0.95)))
              .append(" max=")
              .append(ms(c.max()))
              .append('}');
        }
      }
    }
    LOG.log(Level.INFO, sb.toString());
  }

  private static String ms(double nanos) {
    return String.format(Locale.ROOT, "%.2fms", nanos / 1_000_000.0);
  }

  // ------------------------------------------------------------------------------ one run

  /** One run; package-private so inline tests can read the outcome. */
  TickOutcome run(boolean full) throws IOException {
    count(full ? "runs_full" : "runs_ctx");
    long epoch = w.observer().currentEpoch();
    if (epoch < 0) {
      return TickOutcome.INIT;
    }
    if (full && !faulted) {
      maintain();
    }
    TimePoint tp = timePoint(epoch);
    postedThisRun = false;
    TickOutcome best = null;
    List<SignedEntityKind> kinds = new ArrayList<>();
    if (full) {
      if (w.flags().msd() == Mode.SHADOW) {
        kinds.add(SignedEntityKind.MITHRIL_STAKE_DISTRIBUTION);
      }
      kinds.addAll(Arrays.asList(SIGNING_ORDER));
    } else {
      kinds.add(SignedEntityKind.CARDANO_TRANSACTIONS);
    }
    for (SignedEntityKind kind : kinds) {
      if (faulted && kind != SignedEntityKind.MITHRIL_STAKE_DISTRIBUTION) {
        continue; // item 6: no non-MSD code after a Throwable
      }
      TickOutcome o;
      try {
        o = step(kind, tp);
      } catch (Exception e) {
        count("kind_errors_" + kind.wireTag());
        LOG.log(
            Level.WARNING,
            () -> "mithril: " + kind.wireTag() + " step failed (other entities unaffected): " + e);
        o = TickOutcome.ERROR;
      } catch (Throwable t) {
        onThrowable(t, kind.wireTag());
        o = TickOutcome.ERROR;
      }
      if (o != null) {
        best = best == null ? o : MithrilSignerLoop.moreSignificant(best, o);
      }
    }
    return best == null ? TickOutcome.NO_OPEN_MESSAGE : best;
  }

  private TimePoint timePoint(long epoch) {
    long ifn = -1;
    try {
      ifn = w.context().signableBeacon(w.observer().beacon()).immutableFileNumber();
    } catch (RuntimeException e) {
      // No settled tip yet: CDB has no beacon this run; the other kinds do not need it.
    }
    long tip = w.volatileTipBlockNo().getAsLong();
    return new TimePoint(epoch, ifn, tip < 0 ? Optional.empty() : Optional.of(tip));
  }

  /** An upkeep step that can fail with an IOException. */
  @FunctionalInterface
  interface IoStep<T> {
    T run() throws IOException;
  }

  /**
   * The wall-clock-bounded upkeep core: the appender loops until it is done or the budget is spent;
   * AD63: the extender tick is skipped once the budget is spent, so the budget bounds the whole run
   * (the next run starts a fresh budget).
   */
  static void runBounded(
      IoStep<SettledRangeAppender.Result> appender,
      IoStep<?> extender,
      java.util.function.LongSupplier nanoClock,
      long budgetNanos,
      Runnable onBlocked)
      throws IOException {
    long deadline = nanoClock.getAsLong() + budgetNanos;
    if (appender != null) {
      SettledRangeAppender.Result r;
      do {
        r = appender.run();
        if (r.state() == SettledRangeAppender.State.BLOCKED) {
          onBlocked.run();
        }
      } while (r.state() == SettledRangeAppender.State.MORE_PENDING
          && nanoClock.getAsLong() < deadline);
    }
    if (extender != null && nanoClock.getAsLong() < deadline) {
      extender.run();
    }
  }

  /** The bounded store upkeep: the range appender (time-boxed) and the digest cache extender. */
  private void maintain() {
    try {
      runBounded(
          w.appender() == null ? null : () -> w.appender().tick(),
          w.extender() == null ? null : () -> w.extender().tick(),
          w.nanoClock(),
          MAINTENANCE_BUDGET_NANOS,
          () -> count("ctx_appender_blocked"));
      lastMaintenanceError = null;
    } catch (IOException | RuntimeException e) {
      count("maintenance_errors");
      String msg = e.getClass().getSimpleName() + ": " + e.getMessage();
      if (!msg.equals(lastMaintenanceError)) {
        lastMaintenanceError = msg;
        LOG.log(Level.WARNING, "mithril: entity store maintenance failed: " + msg, e);
      }
    }
  }

  // ------------------------------------------------------------------------------ one kind

  private TickOutcome step(SignedEntityKind kind, TimePoint tp) throws IOException {
    Mode mode = w.flags().mode(kind);
    if (mode == Mode.OFF) {
      return null; // CDB OFF: the loop's legacy path owns CardanoDatabase
    }
    EntityMessageBuilder builder = builders.get(kind);
    if (builder == null) {
      return unavailable(kind); // its store could not be wired (logged at boot)
    }
    if (kind != SignedEntityKind.MITHRIL_STAKE_DISTRIBUTION) {
      Optional<SignerAggregatorClient.ProtocolConfiguration> pc = configurationFor(tp.epoch() - 1);
      if (pc.isEmpty()) {
        return unavailable(kind); // unknown allowed set: fail closed (M9)
      }
      if (!pc.get().allows(kind.wireTag())) {
        return TickOutcome.ENTITY_NOT_ADVERTISED;
      }
      if (w.requireEntityAdvertised() && !features().signs(kind.wireTag())) {
        return TickOutcome.ENTITY_NOT_ADVERTISED;
      }
    }
    if (mode == Mode.SIGN) {
      postSealCheck(kind);
    }
    boolean enabled = w.policy().isEnabled(kind);
    if (mode == Mode.SHADOW || !enabled) {
      TickOutcome shadow = shadow(kind, builder);
      if (mode == Mode.SIGN) {
        return disabled(kind); // SIGN but disabled: shadow only counts matches toward re-enable
      }
      return shadow;
    }
    return sign(kind, builder, tp);
  }

  private TickOutcome sign(SignedEntityKind kind, EntityMessageBuilder builder, TimePoint tp)
      throws IOException {
    long epoch = tp.epoch();
    if (kind == SignedEntityKind.CARDANO_DATABASE && tp.immutableFileNumber() < 0) {
      return unavailable(kind);
    }
    Optional<Beacon> beaconOpt = builder.beaconFor(tp);
    if (beaconOpt.isEmpty()) {
      return unavailable(kind);
    }
    Beacon beacon = beaconOpt.get();
    String key = BeaconLedger.beaconKey(beacon);
    if (kind == SignedEntityKind.CARDANO_STAKE_DISTRIBUTION
        && !w.csdBoundarySettled().test(epoch)) {
      count("csd_guard_waits");
      return unavailable(kind);
    }
    switch (w.policy().admit(beacon)) {
      case ENTITY_DISABLED:
        return disabled(kind);
      case BEACON_EXHAUSTED:
        return TickOutcome.ALREADY_SIGNED;
      case BACKOFF:
        return TickOutcome.NO_OPEN_MESSAGE;
      case PROCEED:
        break;
    }
    markVisible(kind, key);
    if (postedThisRun) {
      return TickOutcome.NO_OPEN_MESSAGE; // one open message at a time, in enum order
    }
    if (holdForPriorBeacon(kind, key)) {
      return TickOutcome.NO_OPEN_MESSAGE;
    }
    SignerAggregatorClient.EpochSettings current = settingsAdvertising(epoch);
    if (current == null) {
      // The aggregator has not moved to this epoch (or is ahead of bean): its live signer set and
      // seed parts are not fixed yet. Upstream waits this window out: mithril-signer
      // src/runtime/state_machine.rs:237-259 @3f6cb73f ("its epoch is behind the known epoch").
      count("epoch_skew_waits");
      return TickOutcome.NO_OPEN_MESSAGE;
    }
    long aggregatorEpoch = current.epoch();
    if (!w.registeredAtRecordingEpoch().test(MithrilSignerLoop.recordingEpoch(aggregatorEpoch))) {
      return TickOutcome.NO_OPEN_MESSAGE; // the loop has not registered this round yet
    }
    long label = MithrilSignerLoop.signingKeyLabel(epoch);
    Optional<byte[]> ownVkOpt = w.custody().loadedVerificationKey(label);
    if (ownVkOpt.isEmpty()) {
      return TickOutcome.NOT_ELIGIBLE;
    }
    byte[] ownVk = ownVkOpt.get();
    List<MithrilAvk.Party> parties = signerSetFor(epoch, ownVk);
    if (parties.stream().noneMatch(p -> Arrays.equals(p.vk96(), ownVk))) {
      return TickOutcome.NOT_ELIGIBLE;
    }
    Optional<MithrilSignerLoop.SeedParts> seedParts = seedPartsFor(epoch);
    if (seedParts.isEmpty()) {
      return TickOutcome.NO_OPEN_MESSAGE;
    }
    ProtocolMessage entity;
    MithrilMetrics.Timing timing = w.metrics().startTimer(kind, timerFor(kind));
    try {
      entity = builder.entityParts(beacon);
    } catch (RuntimeException notComputable) {
      count("unavailable_" + kind.wireTag());
      LOG.log(
          Level.WARNING,
          () ->
              "mithril: " + kind.wireTag() + " " + key + " cannot be built now: " + notComputable);
      return unavailable(kind); // never recorded as an attempt
    } finally {
      timing.stop();
    }
    EnumMap<ProtocolMessage.PartKey, String> parts = new EnumMap<>(ProtocolMessage.PartKey.class);
    parts.putAll(entity.parts());
    parts.put(
        ProtocolMessage.PartKey.NEXT_AGGREGATE_VERIFICATION_KEY,
        seedParts.get().nextAggregateVerificationKeyHex());
    parts.put(
        ProtocolMessage.PartKey.NEXT_PROTOCOL_PARAMETERS,
        seedParts.get().nextProtocolParametersJson());
    parts.put(ProtocolMessage.PartKey.CURRENT_EPOCH, Long.toString(epoch));
    SignerAggregatorClient.ProtocolParams params = w.lottery().forEpoch(epoch, settings().params());
    Optional<String> body =
        MithrilSingleSignature.build(
            beacon.entityTypeJson(),
            new ProtocolMessage(parts),
            w.custody().blsSecretKey(label),
            params,
            w.custody().partyId(),
            cachedAvk,
            cachedSignerIndex);
    int attempt = w.ledger().attempts(kind, key) + 1;
    if (body.isEmpty()) {
      w.ledger().record(kind, key, TickOutcome.LOTTERY_LOST, attempt);
      visibleSince.remove(visibleKey(kind, key));
      return TickOutcome.LOTTERY_LOST;
    }
    return submit(kind, beacon, key, body.get(), attempt, new ProtocolMessage(parts));
  }

  private TickOutcome submit(
      SignedEntityKind kind,
      Beacon beacon,
      String key,
      String body,
      int attempt,
      ProtocolMessage signedMessage) {
    w.policy().recordAttemptStarted(beacon);
    MithrilMetrics.Timing visible = visibleSince.remove(visibleKey(kind, key));
    if (visible != null) {
      visible.stop(); // beacon-visible to POST
    }
    postedThisRun = true;
    SignerAggregatorClient.SignatureOutcome result;
    try {
      result = w.aggregator().registerSignatures(body);
    } catch (AggregatorHttpException e) {
      int status = e.statusCode();
      w.metrics().recordResponse(kind, status);
      w.policy().onHttpStatus(kind, status);
      if (e.isClientError()) {
        // 410 (already certified) is success upstream; 400/404 are terminal. Never re-POST.
        w.ledger().record(kind, key, TickOutcome.ALREADY_SIGNED, attempt);
        LOG.log(
            Level.INFO,
            () ->
                "mithril: "
                    + kind.wireTag()
                    + " "
                    + key
                    + " answered HTTP "
                    + status
                    + " — terminal, not retrying");
        return TickOutcome.ALREADY_SIGNED;
      }
      w.ledger().record(kind, key, TickOutcome.ERROR, attempt);
      LOG.log(
          Level.WARNING,
          () ->
              "mithril: "
                  + kind.wireTag()
                  + " "
                  + key
                  + " POST failed with HTTP "
                  + status
                  + " (attempt "
                  + attempt
                  + ")");
      return TickOutcome.ERROR;
    } catch (IOException e) {
      w.ledger().record(kind, key, TickOutcome.ERROR, attempt);
      LOG.log(
          Level.WARNING,
          () ->
              "mithril: "
                  + kind.wireTag()
                  + " "
                  + key
                  + " POST failed ("
                  + e
                  + ", attempt "
                  + attempt
                  + ")");
      return TickOutcome.ERROR;
    }
    boolean queued = result == SignerAggregatorClient.SignatureOutcome.QUEUED;
    int status = queued ? 202 : 201;
    w.metrics().recordResponse(kind, status);
    w.policy().onHttpStatus(kind, status);
    w.ledger().record(kind, key, TickOutcome.SIGNED, attempt);
    Map<String, Signed> awaiting =
        awaitingSeal.computeIfAbsent(kind, k -> new java.util.LinkedHashMap<>());
    awaiting.put(key, new Signed(beacon, signedMessage));
    while (awaiting.size() > MAX_AWAITING_SEAL) {
      awaiting.remove(awaiting.keySet().iterator().next()); // bounded: the oldest is dropped
    }
    if (queued) {
      Held h = new Held(BeaconLedger.beaconKey(beacon), w.nanoClock().getAsLong());
      held.put(kind, h);
      persistHeld(kind, h);
    } else {
      clearHeld(kind);
    }
    LOG.log(
        Level.INFO,
        () ->
            "mithril: submitted single signature for "
                + kind.wireTag()
                + " "
                + key
                + " ("
                + status
                + ")");
    return TickOutcome.SIGNED;
  }

  // ------------------------------------------------------------------------------ shadow

  private TickOutcome shadow(SignedEntityKind kind, EntityMessageBuilder builder)
      throws IOException {
    long now = w.nanoClock().getAsLong();
    Long last = lastArtifactPoll.get(kind);
    if (last != null && now - last < ARTIFACT_POLL_NANOS) {
      return null;
    }
    lastArtifactPoll.put(kind, now);
    int examined = 0;
    for (SignerAggregatorClient.ArtifactEntry art : w.aggregator().artifacts(kind)) {
      String key = BeaconLedger.beaconKey(art.beacon());
      if (w.ledger().handled(kind, key) || notComparable.contains(visibleKey(kind, key))) {
        continue;
      }
      if (++examined > SHADOW_EXAMINE) {
        break;
      }
      Optional<SignerAggregatorClient.CertificateEntry> sealed =
          w.aggregator().certificate(art.certificateHash());
      if (sealed.isEmpty() || sealed.get().beacon().isEmpty()) {
        continue;
      }
      ShadowComparator.Result r;
      try {
        r = ShadowComparator.compare(sealed.get(), builder);
      } catch (RuntimeException cannotCompare) {
        count("shadow_unavailable_" + kind.wireTag());
        if (notComparable.size() >= MAX_NOT_COMPARABLE) {
          notComparable.clear(); // bounded; at worst a few artifacts are fetched again
        }
        notComparable.add(visibleKey(kind, key)); // e.g. a CSD epoch whose mark is gone
        LOG.log(
            Level.DEBUG,
            () ->
                "mithril: shadow "
                    + kind.wireTag()
                    + " "
                    + key
                    + " not comparable: "
                    + cannotCompare);
        continue;
      }
      w.metrics().recordShadowResult(kind, r.verdict());
      w.policy().onShadowResult(kind, r.verdict());
      w.ledger().record(kind, key, TickOutcome.SHADOW_ONLY, 1);
      if (r.isMatch()) {
        LOG.log(Level.INFO, () -> "mithril: shadow MATCH " + kind.wireTag() + " " + key);
      } else {
        LOG.log(
            Level.WARNING,
            () ->
                "mithril: shadow MISMATCH "
                    + kind.wireTag()
                    + " "
                    + key
                    + " first differing part: "
                    + r.firstDifferingPart().orElse(null));
      }
      return TickOutcome.SHADOW_ONLY;
    }
    return TickOutcome.NO_OPEN_MESSAGE;
  }

  // ------------------------------------------------------------------------------ post-seal

  /**
   * What bean signed against what the network sealed: every part, seed parts included, and the
   * signed-message hash. Nothing is recomputed and nothing is copied from the certificate, so a
   * seed-part error or a sign-time data divergence is a MISMATCH.
   */
  private static ShadowComparator.Result compareSigned(
      ProtocolMessage signed, MithrilCertificate sealed) {
    ProtocolMessage expected = sealed.protocolMessage();
    Optional<ProtocolMessage.PartKey> firstDiff = Optional.empty();
    for (ProtocolMessage.PartKey k : ProtocolMessage.PartKey.values()) {
      if (!expected.part(k).equals(signed.part(k))) {
        firstDiff = Optional.of(k);
        break;
      }
    }
    boolean match = firstDiff.isEmpty() && signed.computeHash().equals(sealed.signedMessage());
    return new ShadowComparator.Result(
        match ? ShadowComparator.Verdict.MATCH : ShadowComparator.Verdict.MISMATCH,
        firstDiff,
        expected,
        signed);
  }

  /**
   * Plan section 10 item 7. Once a beacon bean signed appears among the sealed artifacts, compare
   * bean's own message for it with the sealed certificate's. A MISMATCH disables the kind like a
   * shadow MISMATCH ({@link EntityPolicy#onShadowResult}). Held in memory only: a beacon signed
   * before a restart is not checked. At most one artifact listing per kind per {@link
   * #ARTIFACT_POLL_NANOS}, and only while something is awaited; an aggregator failure here never
   * blocks signing.
   */
  private void postSealCheck(SignedEntityKind kind) {
    Map<String, Signed> awaiting = awaitingSeal.get(kind);
    if (awaiting == null || awaiting.isEmpty()) {
      return;
    }
    long now = w.nanoClock().getAsLong();
    Long last = lastSealPoll.get(kind);
    if (last != null && now - last < ARTIFACT_POLL_NANOS) {
      return;
    }
    lastSealPoll.put(kind, now);
    try {
      for (SignerAggregatorClient.ArtifactEntry art : w.aggregator().artifacts(kind)) {
        String key = BeaconLedger.beaconKey(art.beacon());
        if (!awaiting.containsKey(key)) {
          continue;
        }
        Optional<SignerAggregatorClient.CertificateEntry> sealed =
            w.aggregator().certificate(art.certificateHash());
        if (sealed.isEmpty() || sealed.get().beacon().isEmpty()) {
          continue; // not readable yet: asked again next poll
        }
        Signed signed = awaiting.remove(key);
        ShadowComparator.Result r;
        try {
          r = compareSigned(signed.message(), sealed.get().certificate());
        } catch (RuntimeException cannotCompare) {
          count("post_seal_unavailable_" + kind.wireTag());
          continue;
        }
        w.metrics().recordShadowResult(kind, r.verdict());
        w.policy().onShadowResult(kind, r.verdict());
        if (r.isMatch()) {
          count("post_seal_match_" + kind.wireTag());
          LOG.log(Level.INFO, () -> "mithril: post-seal MATCH " + kind.wireTag() + " " + key);
        } else {
          count("post_seal_mismatch_" + kind.wireTag());
          LOG.log(
              Level.ERROR,
              () ->
                  "mithril: post-seal MISMATCH "
                      + kind.wireTag()
                      + " "
                      + key
                      + " — what bean signed differs from the sealed certificate (first differing"
                      + " part: "
                      + r.firstDifferingPart().orElse(null)
                      + "); the entity is disabled");
        }
      }
    } catch (IOException e) {
      count("post_seal_errors");
      LOG.log(Level.DEBUG, () -> "mithril: post-seal check of " + kind.wireTag() + ": " + e);
    }
  }

  // ------------------------------------------------------------------------------ M7 hold

  private static long holdWindowNanos(SignedEntityKind kind) {
    return switch (kind) {
      case CARDANO_TRANSACTIONS, CARDANO_DATABASE -> Duration.ofMinutes(10).toNanos();
      case CARDANO_STAKE_DISTRIBUTION -> Duration.ofMinutes(30).toNanos();
      case MITHRIL_STAKE_DISTRIBUTION -> Duration.ofMinutes(60).toNanos();
    };
  }

  /**
   * M7: whether a different beacon of {@code kind} was queued (202) and is still neither sealed nor
   * past its open window, so posting {@code key} now would overwrite it in the aggregator's buffer.
   */
  private boolean holdForPriorBeacon(SignedEntityKind kind, String key) throws IOException {
    Held h = held.get(kind);
    if (h == null || h.key().equals(key)) {
      return false;
    }
    long now = w.nanoClock().getAsLong();
    if (now - h.atNanos() >= holdWindowNanos(kind)) {
      clearHeld(kind);
      count("m7_window_expired_" + kind.wireTag());
      return false;
    }
    Long last = lastArtifactPoll.get(kind);
    if (last == null || now - last >= ARTIFACT_POLL_NANOS) {
      lastArtifactPoll.put(kind, now);
      for (SignerAggregatorClient.ArtifactEntry a : w.aggregator().artifacts(kind)) {
        if (BeaconLedger.beaconKey(a.beacon()).equals(h.key())) {
          clearHeld(kind);
          return false;
        }
      }
    }
    count("m7_held_" + kind.wireTag());
    return true;
  }

  // ------------------------------------------------------------------------------ cached reads

  private SignerAggregatorClient.EpochSettings settings() throws IOException {
    long now = w.nanoClock().getAsLong();
    if (settings == null || now - settingsAt >= SETTINGS_TTL_NANOS) {
      settings = w.aggregator().epochSettings();
      settingsAt = now;
    }
    return settings;
  }

  /**
   * The aggregator's {@code /epoch-settings} when it advertises exactly {@code epoch} (its {@code
   * epoch_of_current_data}, mithril-aggregator src/services/message.rs:177), else null. A cached
   * answer for another epoch is never trusted: the aggregator is asked again.
   */
  private SignerAggregatorClient.EpochSettings settingsAdvertising(long epoch) throws IOException {
    SignerAggregatorClient.EpochSettings s = settings();
    if (s.epoch() != epoch) {
      settings = null;
      s = settings();
    }
    return s.epoch() == epoch ? s : null;
  }

  private SignerAggregatorClient.AggregatorFeatures features() throws IOException {
    long now = w.nanoClock().getAsLong();
    if (features == null || now - featuresAt >= SETTINGS_TTL_NANOS) {
      features = w.aggregator().features();
      featuresAt = now;
    }
    return features;
  }

  /** {@code protocol-configuration(epoch)}, a present value memoised, a miss retried per minute. */
  private Optional<SignerAggregatorClient.ProtocolConfiguration> configurationFor(long epoch)
      throws IOException {
    if (configuration != null && configurationEpoch == epoch) {
      return Optional.of(configuration);
    }
    long now = w.nanoClock().getAsLong();
    if (configurationFailedEpoch == epoch
        && now - configurationFailedAt < LotteryParamsSource.RETRY_NANOS) {
      return Optional.empty();
    }
    Optional<SignerAggregatorClient.ProtocolConfiguration> pc;
    try {
      pc = w.aggregator().protocolConfiguration(epoch);
    } catch (IOException e) {
      configurationFailedEpoch = epoch;
      configurationFailedAt = now;
      throw e;
    }
    if (pc.isPresent()) {
      configuration = pc.get();
      configurationEpoch = epoch;
      configurationFailedEpoch = Long.MIN_VALUE;
    } else {
      configurationFailedEpoch = epoch;
      configurationFailedAt = now;
    }
    return pc;
  }

  /**
   * The signer set of {@code epoch}. Only a set that contains bean's own key is memoised for the
   * epoch (it is then fixed); a set without it is re-read after {@link #NOT_ELIGIBLE_RETRY_NANOS}.
   * The caller has already required the aggregator to advertise {@code epoch}.
   */
  private List<MithrilAvk.Party> signerSetFor(long epoch, byte[] ownVk) {
    long now = w.nanoClock().getAsLong();
    boolean fresh =
        signerSetEpoch == epoch
            && (signerSetEligible || now - signerSetAt < NOT_ELIGIBLE_RETRY_NANOS);
    if (!fresh) {
      signerSet = w.context().registeredSignerSet(epoch);
      signerSetEpoch = epoch;
      signerSetAt = now;
      signerSetEligible = signerSet.stream().anyMatch(p -> Arrays.equals(p.vk96(), ownVk));
    }
    // PERF-ALLOC-S2-07: refresh the cached AVK with the signer set (and when the epoch or key
    // changes). signerIndex throws for a key outside the set, so rebuild only for a registered
    // key — an unregistered key never reaches a signing call (the caller returns NOT_ELIGIBLE).
    if (!fresh) {
      if (signerSetEligible) {
        rebuildAvkCache(epoch, ownVk);
      }
    } else if (cachedAvk == null
        || cachedAvkEpoch != epoch
        || !Arrays.equals(cachedAvkOwnVk, ownVk)) {
      if (signerSet.stream().anyMatch(p -> Arrays.equals(p.vk96(), ownVk))) {
        rebuildAvkCache(epoch, ownVk);
      }
    }
    return signerSet;
  }

  /** Rebuild the cached AVK and signer index for {@code ownVk} over the current signer set. */
  private void rebuildAvkCache(long epoch, byte[] ownVk) {
    cachedAvk = MithrilAvk.build(signerSet);
    cachedSignerIndex = MithrilAvk.signerIndex(cachedAvk, ownVk);
    cachedAvkEpoch = epoch;
    cachedAvkOwnVk = ownVk.clone();
  }

  private Optional<MithrilSignerLoop.SeedParts> seedPartsFor(long epoch) {
    long now = w.nanoClock().getAsLong();
    if (seed != null && seedEpoch == epoch && now - seedAt < SETTINGS_TTL_NANOS * 2) {
      return Optional.of(seed);
    }
    Optional<MithrilSignerLoop.SeedParts> s = w.context().openCardanoDatabaseMessage(epoch);
    if (s.isPresent()) {
      seed = s.get();
      seedEpoch = epoch;
      seedAt = now;
    }
    return s;
  }

  // ------------------------------------------------------------------------------ helpers

  private static MithrilMetrics.TimerName timerFor(SignedEntityKind kind) {
    return switch (kind) {
      case CARDANO_STAKE_DISTRIBUTION -> MithrilMetrics.TimerName.MARK_READ;
      case CARDANO_DATABASE -> MithrilMetrics.TimerName.DIGEST;
      case CARDANO_TRANSACTIONS, MITHRIL_STAKE_DISTRIBUTION -> MithrilMetrics.TimerName.TAIL_BUILD;
    };
  }

  private static String visibleKey(SignedEntityKind kind, String key) {
    return kind.wireTag() + "\u0000" + key;
  }

  /** Start the beacon-visible to POST timer the first time a beacon is seen. */
  private void markVisible(SignedEntityKind kind, String key) {
    synchronized (visibleSince) {
      evictOldestBeyond(visibleSince, MAX_VISIBLE_TIMERS - 1); // bounded, oldest first
      visibleSince.computeIfAbsent(
          visibleKey(kind, key),
          k -> w.metrics().startTimer(kind, MithrilMetrics.TimerName.BEACON_VISIBLE_TO_POST));
    }
  }

  private static final int MAX_VISIBLE_TIMERS = 64;

  /**
   * Drop the oldest entries of an insertion-ordered {@code map} until at most {@code max} remain.
   * Beacons that never reached a POST are the oldest; the in-flight (newest) timers are kept, so a
   * slow regime does not lose the very measurement it exists to make (ZD195).
   */
  static <V> void evictOldestBeyond(Map<String, V> map, int max) {
    synchronized (map) {
      var it = map.entrySet().iterator();
      while (map.size() > max && it.hasNext()) {
        it.next();
        it.remove();
      }
    }
  }

  private static TickOutcome unavailable(SignedEntityKind kind) {
    return switch (kind) {
      case CARDANO_STAKE_DISTRIBUTION -> TickOutcome.CARDANO_STAKE_DISTRIBUTION_UNAVAILABLE;
      case CARDANO_DATABASE -> TickOutcome.CARDANO_DATABASE_UNAVAILABLE;
      case CARDANO_TRANSACTIONS -> TickOutcome.CARDANO_TRANSACTIONS_UNAVAILABLE;
      case MITHRIL_STAKE_DISTRIBUTION -> TickOutcome.NO_OPEN_MESSAGE;
    };
  }

  private static TickOutcome disabled(SignedEntityKind kind) {
    return switch (kind) {
      case CARDANO_STAKE_DISTRIBUTION -> TickOutcome.CARDANO_STAKE_DISTRIBUTION_DISABLED;
      case CARDANO_DATABASE -> TickOutcome.CARDANO_DATABASE_DISABLED;
      case CARDANO_TRANSACTIONS -> TickOutcome.CARDANO_TRANSACTIONS_DISABLED;
      case MITHRIL_STAKE_DISTRIBUTION -> TickOutcome.NO_OPEN_MESSAGE;
    };
  }
}
