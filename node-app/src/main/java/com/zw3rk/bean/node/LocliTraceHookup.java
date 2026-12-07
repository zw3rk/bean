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
package com.zw3rk.bean.node;

import com.zw3rk.bean.ledger.conway.AdmissionMode;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.network.mux.NodeFatal;
import com.zw3rk.bean.ledger.conway.TxObserver;
import com.zw3rk.bean.observability.trace.LocliTraceEmitter;
import com.zw3rk.bean.observability.trace.TraceEvent;
import com.zw3rk.bean.observability.trace.TraceEvents;
import com.zw3rk.bean.observability.trace.TraceResources;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;

/**
 * Attaches the JSON-lines locli trace emitter ({@link LocliTraceEmitter}) to the running node's
 * real seams, so a harness that installs it with {@code BEAN_LOCLI_TRACE} set captures the
 * workbench core-subset trace stream (envelope {@code at/ns/data/sev/thread/host}; namespaces {@code Resources},
 * {@code LedgerMetrics}, {@code Forge.Loop.*}, {@code ChainSync.Client.DownloadedHeader},
 * {@code BlockFetch.*}, {@code ChainDB.AddBlockEvent}, {@code TxSubmission.TxInbound.*},
 * {@code Mempool.*}). {@code LedgerMetrics} is LIVE (F2): the sampler ({@link
 * com.zw3rk.bean.node.forge.LedgerMetricsSampler}) reads the maintained exact tip-UTxO count
 * ({@code Mempool#validationBaseSize} over the live view, backed by the store's counter) with
 * exact density/delegation reads; see {@code round7/trace-definitions.md}. A relaxed mempool
 * (no tip UTxO) still omits the line rather than guessing.
 *
 * <p>Attached today: the mempool admit seam ({@link Mempool#observe} — every admit verdict,
 * including rejects, becomes {@code Mempool.AddedTx}/{@code Mempool.RejectedTx}) and the
 * {@code Resources} namespace (a daemon loop emitting {@link TraceResources#snapshotMap} — JVM
 * plus OS/cgroup series, with the GHC-only counters documented as absent in {@link
 * TraceResources}). The remaining namespaces ({@code Forge.Loop}, ChainSync/BlockFetch client,
 * ChainDB, TxSubmission inbound, {@code Shutdown.Requesting}) have golden-covered emit factories
 * in {@link TraceEvents}; their per-event call sites emit through the {@link #installed} holder
 * (a volatile read plus null check when the trace is off): {@code forgedBlock} at {@code
 * ProducerWiring.onForged}, {@code downloadedHeader} on every accepted follower header, {@code
 * adoptedBlock} once per committed switch in {@code observeAdoptedHeaderFormat} (both flush and
 * re-anchor paths), {@code txInboundCollected} per received tx in {@code
 * MempoolTxConsumer.receive} (peer unattributed — the N2N layer hands the consumer bare bytes;
 * the admit seam attributes verdicts) followed by exactly one same-thread {@code
 * txInboundProcessed} ({@code accepted+rejected = 1}) after the verdict or the cap decision,
 * the per-slot forge context trio ({@code StartLeadershipCheck}, {@code BlockContext} from the
 * live chain tip, {@code LedgerState}, {@code LedgerView}) in the {@code ForgeLoop} leadership
 * callback, and {@code Shutdown.Requesting} first in the serve-stage shutdown hook. A throw
 * before a verdict emits no Processed. Still out: the runtime ledger snapshots (bean
 * writes none) and the generator summary (bean ships no tx-generator). The consensus-internal
 * per-slot values are in: the ticked-ledger predecessor and the forging mempool snapshot ride
 * the {@code Forge.Loop} seams, and the chain density plus delegation-map size ride the {@code
 * LedgerMetrics} sampler — all from live state, never guessed.
 *
 * <p>Activation is env-gated and off by default: {@code BEAN_LOCLI_TRACE} unset, blank or
 * {@code off} means {@link #maybeInstall(BootProbe)} is a no-op returning {@code null}. Otherwise
 * it names the sink — {@code stdout}, {@code stderr}, or a file path opened for append (parents
 * created). Production installs in {@code StorageStage}, after the mempool exists and before
 * authenticated relay clients dial; {@code onWired} installs only when that has not already
 * happened.
 * The install preserves the
 * LENIENT log observer by
 * chaining it behind the trace observer, so enabling the trace never drops the reject log.
 *
 * <p>The mempool count listener is installed with the emitter and translated inside {@link
 * #emit(java.util.function.Supplier)}. Every removal batch becomes {@code Mempool.RemoveTxs}
 * ({@code txs} is the list of {@code {"tx":{"txid"}}} objects, exactly as the reference node
 * renders it) — including a capacity or expiry eviction, which the admitted candidate's own
 * {@code Mempool.AddedTx} then follows. A rollback re-admit becomes one {@code Mempool.AddedTx}
 * per tx actually stored, each carrying the post-batch {@code numTxs} — an addition, not {@code
 * RemoveTxs}. {@code AddedTx.tx} stays {@code {"txid": hex}}; {@code RejectedTx} carries {@code
 * tx} as {@code {"txid": hex}} plus the verdict reason as {@code errdetails}. With the trace off
 * the listener stays at {@link Mempool.MempoolCountTrace#NOOP} and allocates nothing.
 */
public final class LocliTraceHookup {

  /** Env var naming the locli trace sink ({@code stdout}, {@code stderr}, or a file path). */
  public static final String LOCLI_TRACE_ENV = "BEAN_LOCLI_TRACE";

  /** Period between {@code Resources} snapshots ({@code -Dcardano.bean.locli.resourcesMillis}). */
  static final String RESOURCES_MILLIS_PROP = "cardano.bean.locli.resourcesMillis";

  /** Default {@code Resources} period: the node's resource-series cadence. */
  static final long DEFAULT_RESOURCES_MILLIS = 5_000L;

  private static final System.Logger LOG = System.getLogger(LocliTraceHookup.class.getName());

  private LocliTraceHookup() {}

  /**
   * The installed emitter, or {@code null} when the trace is off. Set once by {@link
   * #maybeInstall(Mempool, String, TxObserver)} on a successful install and cleared by {@link
   * Installation#close}. Process-lifetime: the production boot installs at most once and never
   * closes. Volatile so hot-path seams calling the {@code Supplier} overload pay one read and a
   * null check when off; tests replace it via {@link #setInstalledForTests} under try/finally.
   * Prefer a file sink: a {@code stdout} sink on an unread pipe would block the emitting thread
   * (including adoption under the selection monitor).
   */
  private static volatile LocliTraceEmitter installed;

  /**
   * Translates {@link Mempool.MempoolCountTrace} into locli lines through {@link
   * #emit(java.util.function.Supplier)}, so a trace-off holder never builds the hex list.
   * {@code AddedTx.tx} stays {@code {"txid"}}; {@code RejectedTx} carries {@code {"txid"}} plus
   * {@code errdetails}; {@code RemoveTxs.txs} renders the {@code {"tx":{"txid"}}} objects. Re-admit is {@code
   * AddedTx}, not {@code RemoveTxs}. One {@code AddedTx} per stored tx, all with the post-batch
   * {@code numTxs}.
   */
  private static final Mempool.MempoolCountTrace COUNT_TRACE =
      new Mempool.MempoolCountTrace() {
        @Override
        public void removed(List<byte[]> txIds, long numTxs, long bytes) {
          if (txIds == null || txIds.isEmpty()) {
            return;
          }
          emit(() -> TraceEvents.mempoolRemoveTxs(hexIds(txIds), numTxs, bytes));
        }

        @Override
        public void readmitted(List<byte[]> txIds, long numTxs, long bytes) {
          if (txIds == null || txIds.isEmpty()) {
            return;
          }
          for (byte[] id : txIds) {
            byte[] txId = id;
            emit(() -> TraceEvents.mempoolAddedTx(hex(txId), numTxs, bytes));
          }
        }
      };

  /** The count listener {@link #attachMempool} installs. Package-visible for tests. */
  static Mempool.MempoolCountTrace countTrace() {
    return COUNT_TRACE;
  }

  private static List<String> hexIds(List<byte[]> txIds) {
    ArrayList<String> out = new ArrayList<>(txIds.size());
    for (byte[] id : txIds) {
      if (id != null) {
        out.add(hex(id));
      }
    }
    return out;
  }

  /** The installed emitter, or {@code null} when the trace is off. */
  static LocliTraceEmitter installed() {
    return installed;
  }

  /**
   * Test seam: replaces the installed emitter and returns the previous one (possibly {@code
   * null}), so tests can capture seam emits without a sink file.
   */
  static LocliTraceEmitter setInstalledForTests(LocliTraceEmitter emitter) {
    LocliTraceEmitter previous = installed;
    installed = emitter;
    return previous;
  }

  /** Test seam: unpublishes the installed emitter (the trace-off state). */
  static void clearInstalledForTests() {
    installed = null;
  }

  /**
   * Emits one event to the installed emitter, or drops it when the trace is off. Never throws: a
   * trace must not break the node, so an emitter failure is logged and the event dropped (same
   * contract as the mempool observer in {@link #traceObserver}). Public because the relay
   * package's tx seam calls it; the holder itself stays package-visible.
   */
  public static void emit(TraceEvent event) {
    LocliTraceEmitter emitter = installed;
    if (emitter == null) {
      return;
    }
    try {
      emitter.emit(event);
    } catch (RuntimeException e) {
      LOG.log(System.Logger.Level.WARNING, "locli trace emit failed: " + e);
    }
  }

  /**
   * The seam form: builds the event lazily inside the guard. Java evaluates a call's arguments
   * before the call, so {@code emit(event)} builds (hex encodes, Blake2b hashes, {@code Map.of})
   * even when the trace is off — and any of that can throw outside the guard (live: a null parent
   * hash wedged a virgin chain before {@code prevHashHex} existed). Seams must call this
   * overload so that with the trace off the cost is exactly one volatile read plus return, and
   * no seam input can ever throw into node code. {@code prevHashHex} stays for the correct
   * genesis sentinel, not for safety. A supplier may return {@code null} to skip the line
   * (the live state had nothing exact to report); the skip is silent.
   */
  public static void emit(java.util.function.Supplier<TraceEvent> event) {
    LocliTraceEmitter emitter = installed;
    if (emitter == null) {
      return;
    }
    try {
      // A null event is a seam-level skip (the live state had nothing exact to report), not an
      // error: drop it silently so a skipped sample never logs a warning per slot.
      TraceEvent built = event.get();
      if (built != null) {
        emitter.emit(built);
      }
    } catch (RuntimeException e) {
      LOG.log(System.Logger.Level.WARNING, "locli trace emit failed: " + e);
    }
  }

  /** Lowercase hex, for hash bytes in seam emits. Public for the same reason as {@link #emit}. */
  public static String hex(byte[] bytes) {
    return java.util.HexFormat.of().formatHex(bytes);
  }

  /**
   * Opens the sink named by {@code spec}: {@code null}/blank/{@code off}/{@code none} disables
   * (returns {@code null}); {@code stdout}/{@code stderr} write to the process streams (never
   * closed, only flushed per line); anything else is a file path opened for append.
   */
  public static LocliTraceEmitter openEmitter(String spec) throws IOException {
    if (spec == null || spec.isBlank()) {
      return null;
    }
    String trimmed = spec.trim();
    if (trimmed.equalsIgnoreCase("off") || trimmed.equalsIgnoreCase("none")) {
      return null;
    }
    if (trimmed.equalsIgnoreCase("stdout") || trimmed.equalsIgnoreCase("-")) {
      return LocliTraceEmitter.async(
          new BufferedWriter(
              new OutputStreamWriter(
                  new java.io.FileOutputStream(java.io.FileDescriptor.out),
                  StandardCharsets.UTF_8),
              65_536));
    }
    if (trimmed.equalsIgnoreCase("stderr")) {
      return LocliTraceEmitter.async(
          new BufferedWriter(
              new OutputStreamWriter(
                  new java.io.FileOutputStream(java.io.FileDescriptor.err),
                  StandardCharsets.UTF_8),
              65_536));
    }
    Path path = Path.of(trimmed);
    Path parent = path.toAbsolutePath().getParent();
    if (parent != null) {
      Files.createDirectories(parent);
    }
    return LocliTraceEmitter.async(
        new BufferedWriter(
            new OutputStreamWriter(
                Files.newOutputStream(
                    path, StandardOpenOption.CREATE, StandardOpenOption.APPEND),
                StandardCharsets.UTF_8),
            65_536));
  }

  /** Opens the sink named by {@link #LOCLI_TRACE_ENV} (a no-op returning {@code null} when off). */
  public static LocliTraceEmitter openEmitter() throws IOException {
    return openEmitter(System.getenv(LOCLI_TRACE_ENV));
  }

  /**
   * Installs the trace on {@code mempool}: attaches the admit observer (chaining {@code
   * previouslyInstalled} behind it, so no installed observer is dropped) and starts the {@code
   * Resources} loop. {@code previouslyInstalled} is the observer the mempool already holds, or
   * {@code null} when none is installed. When {@link #installed} is already live this returns
   * {@code null} without opening a sink and without calling {@link Mempool#observe} or {@link
   * Mempool#setCountTrace}. {@link #clearInstalledForTests} and {@link Installation#close} clear
   * the holder, so a later install can run.
   */
  public static Installation maybeInstall(
      Mempool mempool, String spec, TxObserver previouslyInstalled) throws IOException {
    // A live emitter is the production install. Do not open another sink or re-attach observers.
    if (installed != null) {
      return null;
    }
    LocliTraceEmitter emitter = openEmitter(spec);
    if (emitter == null) {
      return null;
    }
    if (mempool == null) {
      emitter.close();
      return null;
    }
    // Publish the holder before the listener, so a count line emitted during attach is translated.
    installed = emitter;
    try {
      attachMempool(mempool, emitter, previouslyInstalled);
      ScheduledExecutorService resources = startResourcesLoop(emitter, resourcesPeriod());
      return new Installation(emitter, resources, mempool, previouslyInstalled);
    } catch (RuntimeException failed) {
      if (installed == emitter) {
        installed = null;
      }
      mempool.setCountTrace(null);
      try {
        emitter.close();
      } catch (IOException ignored) {
        // The original failure is the one the caller sees.
      }
      throw failed;
    }
  }

  /**
   * As {@link #maybeInstall(Mempool, String, TxObserver)} for {@code probe.mempool()}, or for
   * {@code null} when {@code probe} is null.
   */
  public static Installation maybeInstall(
      BootProbe probe, String spec, TxObserver previouslyInstalled) throws IOException {
    return maybeInstall(probe == null ? null : probe.mempool(), spec, previouslyInstalled);
  }

  /**
   * As {@link #maybeInstall(Mempool, String, TxObserver)} with the previously installed observer
   * defaulted from the admission mode: {@link FullNodeMain#rejectedTxLogObserver()} in LENIENT
   * mode (what {@code MempoolBoot} wires), {@code null} otherwise. Prefer the three-arg overload
   * when the caller knows what is actually installed — this default assumes {@code MempoolBoot}'s
   * wiring and would drop any other previously installed observer.
   */
  public static Installation maybeInstall(Mempool mempool, String spec) throws IOException {
    TxObserver next = null;
    if (mempool != null && mempool.admissionMode() == AdmissionMode.LENIENT) {
      next = FullNodeMain.rejectedTxLogObserver();
    }
    return maybeInstall(mempool, spec, next);
  }

  /** As {@link #maybeInstall(Mempool, String)} for {@code probe.mempool()} ({@code null}-safe). */
  public static Installation maybeInstall(BootProbe probe, String spec) throws IOException {
    return maybeInstall(probe == null ? null : probe.mempool(), spec);
  }

  /** As {@link #maybeInstall(Mempool, String)} with the sink from {@link #LOCLI_TRACE_ENV}. */
  public static Installation maybeInstall(Mempool mempool) throws IOException {
    return maybeInstall(mempool, System.getenv(LOCLI_TRACE_ENV));
  }

  /** As {@link #maybeInstall(BootProbe, String)} with the sink from {@link #LOCLI_TRACE_ENV}. */
  public static Installation maybeInstall(BootProbe probe) throws IOException {
    return maybeInstall(probe, System.getenv(LOCLI_TRACE_ENV));
  }

  /**
   * Attaches the trace observer to the mempool's admit seam via {@link MempoolObservers#chain},
   * with {@code next} (the previously installed observer, {@code null} when none) chained behind
   * it — never dropped. Replaces the mempool's single observer slot, so call once, before servers
   * start, after {@code MempoolBoot} wired admission, passing whatever is installed then.
   */
  public static void attachMempool(Mempool mempool, LocliTraceEmitter emitter, TxObserver next) {
    Objects.requireNonNull(mempool, "mempool");
    Objects.requireNonNull(emitter, "emitter");
    mempool.observe(mempoolObserver(emitter, mempool, next));
    mempool.setCountTrace(countTrace());
  }

  /**
   * The admit-seam observer: the trace line first, then {@code next}, combined with {@link
   * MempoolObservers#chain} (which also isolates the two from each other's failures). The
   * undecodable id renders as {@code "<undecodable>"}.
   */
  static TxObserver mempoolObserver(
      LocliTraceEmitter emitter, Mempool mempool, TxObserver next) {
    Objects.requireNonNull(emitter, "emitter");
    Objects.requireNonNull(mempool, "mempool");
    return MempoolObservers.chain(traceObserver(emitter, mempool), next);
  }

  /**
   * The trace half of the admit-seam observer: every verdict becomes one {@code Mempool.*} line
   * ({@code TraceMempoolAddedTx} on accept, {@code TraceMempoolRejectedTx} otherwise —
   * {@code RejectedTx} carries the verdict's reason as {@code errdetails} and {@code tx} as
   * {@code {txid}}, so the Phase A reject diagnosis can tally reasons). Never throws: the mempool
   * already ignores observer failures, but the trace must not depend on that.
   */
  private static TxObserver traceObserver(LocliTraceEmitter emitter, Mempool mempool) {
    java.util.HexFormat hex = java.util.HexFormat.of();
    return obs -> {
      try {
        String txid = obs.txId().map(hex::formatHex).orElse("<undecodable>");
        long numTxs = mempool.size();
        long bytes = mempool.byteSize();
        if (obs.verdict() == TxObserver.Verdict.ACCEPTED) {
          emitter.emit(TraceEvents.mempoolAddedTx(txid, numTxs, bytes));
        } else {
          emitter.emit(TraceEvents.mempoolRejectedTx(txid, obs.reason(), numTxs, bytes));
        }
      } catch (RuntimeException e) {
        LOG.log(System.Logger.Level.WARNING, "locli trace observer failed: " + e);
      }
    };
  }

  /**
   * Starts the daemon {@code Resources} loop: one {@link TraceResources#snapshot} line per
   * period. The thread is a daemon so it can never hold the JVM open on shutdown.
   */
  public static ScheduledExecutorService startResourcesLoop(
      LocliTraceEmitter emitter, Duration period) {
    Objects.requireNonNull(emitter, "emitter");
    Objects.requireNonNull(period, "period");
    ThreadFactory daemon =
        task -> {
          Thread thread = new Thread(task, "locli-resources");
          thread.setDaemon(true);
          // WS78: a node-wide thread's unhandled failure halts the node (fail-loud, never the
          // JVM-default silent print-and-die).
          thread.setUncaughtExceptionHandler(NodeFatal.HANDLER);
          return thread;
        };
    ScheduledExecutorService loop = Executors.newSingleThreadScheduledExecutor(daemon);
    long millis = Math.max(1L, period.toMillis());
    loop.scheduleAtFixedRate(
        () -> {
          try {
            emitter.emit(TraceResources.snapshot());
          } catch (RuntimeException e) {
            LOG.log(System.Logger.Level.WARNING, "locli Resources snapshot failed: " + e);
          }
        },
        millis,
        millis,
        TimeUnit.MILLISECONDS);
    return loop;
  }

  /** The {@code Resources} cadence: {@code -Dcardano.bean.locli.resourcesMillis}, else 5 s. */
  static Duration resourcesPeriod() {
    String raw = System.getProperty(RESOURCES_MILLIS_PROP);
    if (raw != null && !raw.isBlank()) {
      try {
        long millis = Long.parseLong(raw.trim());
        if (millis > 0) {
          return Duration.ofMillis(millis);
        }
      } catch (NumberFormatException e) {
        LOG.log(
            System.Logger.Level.WARNING,
            "ignoring invalid -D" + RESOURCES_MILLIS_PROP + "=" + raw + ": " + e);
      }
    }
    return Duration.ofMillis(DEFAULT_RESOURCES_MILLIS);
  }

  /**
   * A live install: the emitter, the {@code Resources} loop, and the mempool whose count listener
   * it owns.
   */
  public record Installation(
      LocliTraceEmitter emitter,
      ScheduledExecutorService resources,
      Mempool mempool,
      TxObserver previouslyInstalled)
      implements AutoCloseable {
    /** An installation that remembers no previous observer (restored to none on close). */
    public Installation(
        LocliTraceEmitter emitter, ScheduledExecutorService resources, Mempool mempool) {
      this(emitter, resources, mempool, null);
    }

    /**
     * Stops the {@code Resources} loop and flushes the emitter (process streams stay open).
     * Unpublishes the seam emitter first, then clears the count listener and the admit observer
     * (restoring the previously installed one), so a later removal allocates no id list and no
     * further seam line lands on a closed writer.
     */
    @Override
    public void close() throws IOException {
      if (installed == emitter) {
        installed = null;
      }
      if (mempool != null) {
        mempool.setCountTrace(null);
        // AD20: detach the admit observer attachMempool added, re-installing what was
        // there before it, so a later admit does not emit into the closed writer and warn.
        mempool.observe(previouslyInstalled);
      }
      resources.shutdownNow();
      emitter.close();
    }
  }
}
