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
package com.zw3rk.bean.node.forge;

import com.zw3rk.bean.consensus.AsyncForgeTelemetry;
import com.zw3rk.bean.consensus.BlockForge;
import com.zw3rk.bean.consensus.ForgeLoop;
import com.zw3rk.bean.consensus.ForgeTelemetrySink;
import com.zw3rk.bean.consensus.SlotClock;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.crypto.Vrf;
import com.zw3rk.bean.ledger.conway.PraosNonces;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.network.mux.NodeFatal;
import com.zw3rk.bean.node.ForgeAdoptionLedger;
import com.zw3rk.bean.node.LocliTraceHookup;
import com.zw3rk.bean.node.StrayInterrupt;
import com.zw3rk.bean.node.perf.jfr.ForgeEvents;
import com.zw3rk.bean.observability.trace.TraceEvents;
import com.zw3rk.bean.storage.ChainDb;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.IntSupplier;
import java.util.function.LongFunction;

/**
 * Wires bean's block production into the full node (the G7 {@code --producer} path): forge on the
 * <em>followed</em> node's {@link ChainDb} tip, each slot, with the <b>live</b> Praos nonce
 * (maintained across epoch boundaries by {@link BlockProducer}) and this pool's live relative stake
 * σ — the inputs the standalone {@code ForgeServeMain} devnet driver could only approximate (static
 * η, σ = 1). Block bodies are drawn from the shared mempool, so a tx submitted over N2C is forged
 * into bean's next block and the produced block is served to peers over the existing N2N
 * responders.
 *
 * <p>Runs the per-slot loop on a dedicated platform thread (#65, for precise slot-boundary wakeups)
 * until {@code running} turns false. The forge writes to the same {@code ChainDb} the follow loop
 * appends to ({@link ForgeLoop#forgeSlot} is synchronized + {@code ChainDb.addBlock} links on the
 * tip); on a sole-producer devnet the follow adds nothing concurrently, so there is no contention.
 */
public final class ProducerService {

  private static final System.Logger LOG = System.getLogger(ProducerService.class.getName());

  private ProducerService() {}

  // --- forge-metrics CSV (perf D9; R-loadable, one row per forged block) ---
  // No mutable static field: the file on disk is the only state. The path is NETWORK-SCOPED by
  // default — forge-metrics-<network>.csv — so a preview and a preprod producer on the same host
  // write SEPARATE files instead of intermixing into one; an explicit -Dbean.forge.csv overrides it
  // verbatim. Resolved per-run inside start() (the network is a runtime arg), then threaded to the
  // appender, so there is no class-load-time global path.
  static final String FORGE_CSV_PROPERTY = "bean.forge.csv";
  static final String FORGE_CSV_BASE = "forge-metrics.csv";
  // Public: the stable R-loadable contract, pinned by Regression_forge_metrics_header_stable so it
  // can never be widened (a wider row breaks the R read.csv of every existing forge PDF).
  public static final String FORGE_CSV_HEADER =
      "ts_iso,slot,block_no,pool,total_ms,wake_ms,work_ms,sigma_ms,vrf_ms,kes_ms,enc_ms,"
          + "append_ms,residual_ms,hash\n";
  // Forge events are rare (one per led slot, all pools share the file), so a coarse lock is fine.
  private static final Object FORGE_CSV_LOCK = new Object();

  // --- led-slot outcome CSV (FAD-09; auditable denominator for forge adoption) ---
  static final String LED_SLOT_CSV_PROPERTY = "bean.ledslot.csv";
  static final String LED_SLOT_CSV_BASE = "led-slot-outcomes.csv";
  private static final String LED_SLOT_CSV_HEADER =
      "ts_iso,network,slot,pool,reason,eligible_led,forged,block_no,hash\n";
  private static final Object LED_SLOT_CSV_LOCK = new Object();

  /**
   * Build one CSV row (all timing columns as fractional ms from nanos). Pure so the exact
   * R-loadable format is unit-testable without touching the filesystem; {@code tsIso} is injected
   * for determinism. Public so the regression that pins the stable header can also pin the row
   * shape.
   *
   * <p>{@code totalNanos}/{@code wakeNanos} are threaded (and formatted) exactly like the stage
   * columns — {@code %.3f} over nanos/1e6 — so the announce/total split keeps its sub-ms precision
   * (issue #148: they were previously {@code %d} over whole ms, so the forge PDF only ever showed
   * 1ms/2ms/3ms buckets and truncated genuinely sub-ms timing).
   */
  public static String forgeCsvRow(
      String tsIso,
      String poolId,
      ForgeLoop.Forged b,
      long totalNanos,
      long wakeNanos,
      long produceNanos,
      long sigmaNanos,
      ForgeLoop.StageTiming st,
      long residualNanos) {
    return String.format(
        Locale.ROOT,
        "%s,%d,%d,%s,%.3f,%.3f,%.3f,%.3f,%.3f,%.3f,%.3f,%.3f,%.3f,%s\n",
        tsIso,
        b.slot(),
        b.blockNo(),
        poolId.substring(0, Math.min(16, poolId.length())),
        totalNanos / 1e6,
        wakeNanos / 1e6,
        produceNanos / 1e6,
        sigmaNanos / 1e6,
        st.vrfNanos() / 1e6,
        st.kesNanos() / 1e6,
        st.encNanos() / 1e6,
        st.appendNanos() / 1e6,
        residualNanos / 1e6,
        HexFormat.of().formatHex(b.hash()));
  }

  /**
   * Append one row of forge-stage timing to {@code forgeCsv} (writing the header to a fresh file).
   * Best effort: a CSV failure logs and is swallowed — telemetry must never break a forge.
   */
  private static void appendForgeCsv(
      Path forgeCsv,
      String poolId,
      ForgeLoop.Forged b,
      long totalNanos,
      long wakeNanos,
      long produceNanos,
      long sigmaNanos,
      ForgeLoop.StageTiming st,
      long residualNanos) {
    String row =
        forgeCsvRow(
            Instant.now().toString(),
            poolId,
            b,
            totalNanos,
            wakeNanos,
            produceNanos,
            sigmaNanos,
            st,
            residualNanos);
    appendCsv(forgeCsv, FORGE_CSV_HEADER, row, FORGE_CSV_LOCK, "forge-metrics csv: append failed");
  }

  /** The network-scoped led-slot outcome CSV path. */
  public static Path ledSlotCsvPath(String network) {
    return com.zw3rk.bean.node.MetricsCsvPath.fromProperty(
        LED_SLOT_CSV_PROPERTY, network, LED_SLOT_CSV_BASE);
  }

  static String ledSlotCsvRow(
      String tsIso,
      String network,
      long slot,
      String poolId,
      BlockProducer.OutcomeReason reason,
      Boolean eligibleLed,
      Optional<ForgeLoop.Forged> forged) {
    String shortPool = poolId.substring(0, Math.min(16, poolId.length()));
    String eligible = eligibleLed == null ? "" : Boolean.toString(eligibleLed.booleanValue());
    String blockNo = forged.map(b -> Long.toString(b.blockNo())).orElse("");
    String hash = forged.map(b -> HexFormat.of().formatHex(b.hash())).orElse("");
    return String.format(
        Locale.ROOT,
        "%s,%s,%d,%s,%s,%s,%s,%s,%s\n",
        tsIso,
        network,
        slot,
        shortPool,
        reasonName(reason),
        eligible,
        Boolean.toString(forged.isPresent()),
        blockNo,
        hash);
  }

  private static void appendLedSlotCsv(
      Path ledSlotCsv, String network, long slot, PoolForge pf, String tsIso) {
    if (!shouldWriteLedSlotRow(pf)) {
      return;
    }
    String row =
        ledSlotCsvRow(
            tsIso, network, slot, pf.pool().poolId(), pf.reason(), pf.eligibleLed(), pf.forged());
    appendCsv(
        ledSlotCsv,
        LED_SLOT_CSV_HEADER,
        row,
        LED_SLOT_CSV_LOCK,
        "led-slot-outcomes csv: append failed");
  }

  /**
   * #165 (FT2): route the per-slot led-slot denominator row through the SAME async {@link
   * ForgeTelemetrySink} drain the forge-metrics/stage-detail CSVs use, so the {@code synchronized}
   * open-append-close disk write in {@link #appendLedSlotCsv} leaves the block-producer thread. It
   * was the ~0.8 ms of post-work bookkeeping that ran (still on the forge thread) BEFORE {@code
   * total_ms} was sampled, so it both stole time from the forge thread every led slot and made
   * {@code total_ms} read late. The cheap {@link #shouldWriteLedSlotRow} gate stays inline so the
   * ~19/20 non-led pools submit nothing — only slots that actually produce a denominator row hand a
   * task to the drain, and in submission (forge) order (before this block's forge-metrics rows,
   * matching the prior on-disk order).
   */
  public static void submitLedSlotRow(
      ForgeTelemetrySink telemetry,
      Path ledSlotCsv,
      String network,
      long slot,
      PoolForge pf,
      String tsIso) {
    if (!shouldWriteLedSlotRow(pf)) {
      return;
    }
    telemetry.submit(() -> appendLedSlotCsv(ledSlotCsv, network, slot, pf, tsIso));
  }

  private static boolean shouldWriteLedSlotRow(PoolForge pf) {
    return ForgeAdoptionLedger.recordsLedSlot(pf.reason(), pf.eligibleLed());
  }

  private static String reasonName(BlockProducer.OutcomeReason reason) {
    return reason.name().toLowerCase(Locale.ROOT);
  }

  // --- forge-restarts CSV (#61; R-loadable, one row per producer (re)start) ---
  // The sibling of forge-metrics-<network>.csv in the SAME dir (forge-metrics.R derives it the same
  // way), so a running producer self-annotates its build version + restart time into the file the R
  // report reads — replacing the manual append the deploy swap script used to do. Header is exactly
  // "ts_iso,network,version" (the format the R restart-marker code parses).
  static final String FORGE_RESTARTS_BASE = "forge-restarts.csv";
  private static final String FORGE_RESTARTS_HEADER = "ts_iso,network,version\n";
  // Restarts are written once per startup, to a DIFFERENT file from the per-forge metrics; an
  // independent lock keeps the header-then-row write atomic without coupling to the forge path.
  private static final Object FORGE_RESTARTS_LOCK = new Object();

  /** The forge-restarts CSV path: the network-scoped sibling of the forge-metrics path. */
  static Path forgeRestartsPath(String network) {
    // Fully qualified to match start()'s usage — MetricsCsvPath lives in the parent `node` package.
    Path metrics =
        com.zw3rk.bean.node.MetricsCsvPath.fromProperty(
            FORGE_CSV_PROPERTY, network, FORGE_CSV_BASE);
    return com.zw3rk.bean.node.MetricsCsvPath.sibling(metrics, network, FORGE_RESTARTS_BASE);
  }

  /**
   * Build one restart row: {@code ts_iso,network,version} (newline-terminated for append). Pure +
   * package-private so the exact R-loadable format is unit-testable; {@code tsIso} is injected.
   */
  static String forgeRestartsRow(String tsIso, String network, String version) {
    return tsIso + "," + network + "," + version + "\n";
  }

  /**
   * Append one restart row to {@code restartsCsv}: write the header to a fresh/empty file,
   * otherwise APPEND so the restart history accumulates across deploys (never truncate). Best
   * effort — a CSV failure logs and is swallowed so telemetry never breaks startup.
   */
  static void appendForgeRestart(Path restartsCsv, String tsIso, String network, String version) {
    String row = forgeRestartsRow(tsIso, network, version);
    appendCsv(
        restartsCsv,
        FORGE_RESTARTS_HEADER,
        row,
        FORGE_RESTARTS_LOCK,
        "forge-restarts csv: append failed");
  }

  // --- forge-run CSV (WP1; R-loadable run provenance, one row per producer (re)start) ---
  // A NEW SIBLING of forge-metrics-<network>.csv (never widening it), so the forge PDF is
  // self-describing: which bundle/protocol/era/flags actually forged, so Leios timings can't be
  // misread as Dijkstra or as --leios-produce when they were Conway major 11 without it.
  static final String FORGE_RUN_BASE = "forge-run.csv";
  static final String FORGE_RUN_HEADER =
      "ts_iso,network,bundle_sha,git_sha,protocol_major,resolved_era,leios_wire,leios_produce,forge_dijkstra,forge_veto_mode,pool_count,listen_port,peer_mode,peer_rank,follow_pipeline_depth,jvm_xmx,cmdline_hash\n";
  private static final Object FORGE_RUN_LOCK = new Object();

  // --- forge-stage-detail CSV (WP2 + WP3b; R-loadable, one row per forged block) ---
  // A NEW SIBLING carrying the VRF-cache status + the split KES/pre-sign sub-stages, keyed by
  // ts_iso,slot,block_no,pool,hash so it joins to forge-metrics/outcomes/diffusion without touching
  // the stable forge-metrics header.
  static final String FORGE_STAGE_DETAIL_BASE = "forge-stage-detail.csv";
  // WP-fullness: three columns APPENDED at the END (never reordered/inserted) so R's read.csv and
  // the header-order golden stay stable — block_bytes = the serialized block-BODY size (the value
  // stamped into the header's hbBodySize + sized against maxBlockBodySize), tx_count = txs carried,
  // fullness_pct = 100 · block_bytes / maxBlockBodySize. Old CSVs (without these) still render.
  static final String FORGE_STAGE_DETAIL_HEADER =
      "ts_iso,slot,block_no,pool,hash,vrf_cache_status,vrf_cache_hit,schedule_epoch,"
          + "schedule_present,schedule_covers_slot,schedule_build_inflight,vrf_ms,kes_evolve_ms,"
          + "forge_gate_ms,tip_read_ms,body_build_ms,body_hash_or_cert_ms,header_body_ms,"
          + "kes_sign_ms,enc_ms,append_ms,block_bytes,tx_count,fullness_pct,prebuilt,"
          + "append_backlog_ms,append_monitor_ms,append_locked_ms,append_commit_ms,append_gc_ms\n";
  private static final Object FORGE_STAGE_DETAIL_LOCK = new Object();

  // --- forge-schedule-build CSV (WP2, off the forge path; one row per leadership-schedule build)
  // ---
  static final String FORGE_SCHEDULE_BUILD_BASE = "forge-schedule-build.csv";
  static final String FORGE_SCHEDULE_BUILD_HEADER =
      "build_start_ts,build_finish_ts,build_ms,schedule_epoch,from_slot,to_slot,pool_count,"
          + "nonzero_sigma_pool_count,vrf_proves_attempted,leader_slots_found,build_result\n";
  private static final Object FORGE_SCHEDULE_BUILD_LOCK = new Object();

  // --- forge-loop-health CSV (FAD-15; one row per detected producer-loop slot leap) ---
  // This stays a sibling file instead of widening forge-metrics. Absence of data rows means no
  // detected leap; any row is an adoption-risk signal for the ops gate.
  static final String FORGE_LOOP_HEALTH_BASE = "forge-loop-health.csv";
  static final String FORGE_LOOP_HEALTH_HEADER = "ts_iso,network,from_slot,to_slot,leaped_slots\n";
  private static final Object FORGE_LOOP_HEALTH_LOCK = new Object();

  /** The network-scoped forge-run CSV path (sibling of the forge-metrics path). */
  static Path forgeRunPath(String network) {
    Path metrics =
        com.zw3rk.bean.node.MetricsCsvPath.fromProperty(
            FORGE_CSV_PROPERTY, network, FORGE_CSV_BASE);
    return com.zw3rk.bean.node.MetricsCsvPath.sibling(metrics, network, FORGE_RUN_BASE);
  }

  /** The network-scoped forge-schedule-build CSV path (sibling of the forge-metrics path). */
  public static Path scheduleBuildPath(String network) {
    Path metrics =
        com.zw3rk.bean.node.MetricsCsvPath.fromProperty(
            FORGE_CSV_PROPERTY, network, FORGE_CSV_BASE);
    return com.zw3rk.bean.node.MetricsCsvPath.sibling(metrics, network, FORGE_SCHEDULE_BUILD_BASE);
  }

  /**
   * The forge-stage-detail CSV path: the network-scoped sibling of the already-resolved {@code
   * forgeCsv} metrics path, so both land in the same directory (an explicit {@code
   * -Dbean.forge.csv} override's directory is preserved).
   */
  static Path stageDetailPath(Path forgeCsv, String network) {
    return com.zw3rk.bean.node.MetricsCsvPath.sibling(forgeCsv, network, FORGE_STAGE_DETAIL_BASE);
  }

  /**
   * Classify the follow topology into the {@code peer_mode} provenance label. {@code relay-backed}
   * = the NAT'd producer dials OUT to relays (relays configured); {@code multi-peer} = it follows
   * several peers (explicit {@code --peers} or a {@code --ledger-peers} target); {@code
   * single-target} otherwise (a single {@code --target} or the default named-network relay). Pure.
   */
  public static String peerMode(boolean relaysConfigured, boolean multiPeer) {
    if (relaysConfigured) {
      return "relay-backed";
    }
    if (multiPeer) {
      return "multi-peer";
    }
    return "single-target";
  }

  /** The {@code -Xmx} heap bound from the JVM's input arguments, or {@code unknown}. Pure. */
  static String resolveJvmXmx(List<String> jvmArgs) {
    for (String a : jvmArgs) {
      if (a.startsWith("-Xmx")) {
        return a.substring("-Xmx".length());
      }
    }
    return "unknown";
  }

  /**
   * A short, stable identity hash of the exact command line (JVM args + the {@code
   * sun.java.command} main-class-and-args) — a fingerprint that changes when the launch changes, so
   * two runs with different flags are distinguishable in the provenance CSV. Pure; not
   * security-sensitive.
   */
  static String cmdlineHash(List<String> jvmArgs, String command) {
    String joined = String.join(" ", jvmArgs) + "\0" + (command == null ? "" : command);
    try {
      byte[] digest =
          MessageDigest.getInstance("SHA-256").digest(joined.getBytes(StandardCharsets.UTF_8));
      return HexFormat.of().formatHex(digest).substring(0, 12);
    } catch (NoSuchAlgorithmException e) {
      return "unknown";
    }
  }

  /**
   * Build one WP1 run-provenance row (verbatim column order; newline-terminated for append). Pure +
   * package-private so the exact R-loadable format is unit-testable without a real JVM/clock.
   */
  static String forgeRunRow(
      String tsIso,
      String network,
      String bundleSha,
      String gitSha,
      int protocolMajor,
      String resolvedEra,
      String leiosWire,
      boolean leiosProduce,
      boolean forgeDijkstra,
      String forgeVetoMode,
      int poolCount,
      int listenPort,
      String peerMode,
      String peerRank,
      int followPipelineDepth,
      String jvmXmx,
      String cmdlineHash) {
    return String.join(
            ",",
            tsIso,
            network,
            bundleSha,
            gitSha,
            Integer.toString(protocolMajor),
            resolvedEra,
            leiosWire,
            Boolean.toString(leiosProduce),
            Boolean.toString(forgeDijkstra),
            forgeVetoMode,
            Integer.toString(poolCount),
            Integer.toString(listenPort),
            peerMode,
            peerRank,
            Integer.toString(followPipelineDepth),
            jvmXmx,
            cmdlineHash)
        + "\n";
  }

  /**
   * Append a preformatted row to a CSV, writing {@code header} first to a fresh/empty file. DRY-9:
   * the sole open-append-close body every {@code appendXCsv} helper shares; {@code label} carries
   * each call site's own failed-append warning text (so the collapse is byte-identical to every
   * inline copy it replaces).
   */
  private static void appendCsv(Path csv, String header, String row, Object lock, String label) {
    synchronized (lock) {
      try {
        if (!Files.exists(csv) || Files.size(csv) == 0) {
          Files.writeString(csv, header, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        }
        Files.writeString(csv, row, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
      } catch (IOException e) {
        LOG.log(System.Logger.Level.WARNING, label + ": " + e);
      }
    }
  }

  /**
   * Testable core of the run-provenance write: gate on {@code producerMode}, then append one row.
   * Returns whether a row was written. Best effort — a CSV failure never breaks startup.
   */
  static boolean recordRun(boolean producerMode, Path runCsv, String row) {
    if (!producerMode) {
      return false;
    }
    appendCsv(
        runCsv,
        FORGE_RUN_HEADER,
        row,
        FORGE_RUN_LOCK,
        "forge telemetry csv: append failed (" + runCsv.getFileName() + ")");
    return true;
  }

  /**
   * Record this run's provenance to {@code forge-run-<network>.csv} (WP1). Gathers the JVM args
   * (for {@code jvm_xmx} + {@code cmdline_hash}) and the current instant, then writes one row.
   * Gated on {@code producerMode} — a pure relay/follower forges nothing. The caller supplies the
   * already-resolved config/era/flags (it holds the {@code NodeConfig}); the runtime bits are read
   * here so the pure formatter stays testable.
   */
  public static boolean recordRun(
      boolean producerMode,
      String network,
      String bundleSha,
      String gitSha,
      int protocolMajor,
      String resolvedEra,
      String leiosWire,
      boolean leiosProduce,
      boolean forgeDijkstra,
      String forgeVetoMode,
      int poolCount,
      int listenPort,
      String peerMode,
      String peerRank,
      int followPipelineDepth) {
    if (!producerMode) {
      return false;
    }
    List<String> jvmArgs = ManagementFactory.getRuntimeMXBean().getInputArguments();
    String row =
        forgeRunRow(
            Instant.now().truncatedTo(ChronoUnit.SECONDS).toString(),
            network,
            bundleSha,
            gitSha,
            protocolMajor,
            resolvedEra,
            leiosWire,
            leiosProduce,
            forgeDijkstra,
            forgeVetoMode,
            poolCount,
            listenPort,
            peerMode,
            peerRank,
            followPipelineDepth,
            resolveJvmXmx(jvmArgs),
            cmdlineHash(jvmArgs, System.getProperty("sun.java.command")));
    return recordRun(producerMode, forgeRunPath(network), row);
  }

  /** The lowercase CSV label of a VRF-cache status (e.g. {@code no_schedule}). */
  static String vrfCacheStatusLabel(ForgeLoop.VrfCacheStatus status) {
    return status.name().toLowerCase(Locale.ROOT);
  }

  /**
   * Block fullness as a percentage of the {@code maxBlockBodySize} protocol parameter: {@code 100 ·
   * bodyBytes / maxBlockBodySize}, clamped to {@code 0} when the denominator is non-positive (never
   * NaN/∞ in the CSV). Pure so the gauge is unit-testable. A body larger than the parameter (never
   * legal on-chain) is reported honestly as {@code > 100}, not clamped, so a mis-sized forge shows.
   */
  static double fullnessPct(long bodyBytes, long maxBlockBodySize) {
    if (maxBlockBodySize <= 0) {
      return 0.0;
    }
    return 100.0 * bodyBytes / maxBlockBodySize;
  }

  /**
   * Build one WP2/WP3b stage-detail row (verbatim column order; sub-ms stages as fractional ms).
   * Pure + package-private so the exact R-loadable format is unit-testable; {@code tsIso} injected.
   * The three trailing columns ({@code block_bytes,tx_count,fullness_pct}) are the block-body size,
   * tx count, and {@link #fullnessPct} against {@code maxBlockBodySize} — appended so the
   * historical column order is untouched. The last column, {@code prebuilt}, is {@code hit}, {@code
   * miss(<reason>)} or {@code off} (see {@link ForgeBodyPrebuild}).
   */
  static String stageDetailRow(
      String tsIso,
      ForgeLoop.Forged b,
      String poolId,
      ForgeLoop.VrfCacheStatus status,
      long scheduleEpoch,
      boolean schedulePresent,
      boolean scheduleCoversSlot,
      boolean buildInflight,
      ForgeLoop.StageTiming st,
      long maxBlockBodySize,
      String prebuilt) {
    return String.format(
        Locale.ROOT,
        "%s,%d,%d,%s,%s,%s,%s,%d,%s,%s,%s,%.3f,%.3f,%.3f,%.3f,%.3f,%.3f,%.3f,%.3f,%.3f,%.3f,"
            + "%d,%d,%.3f,%s,%.3f,%.3f,%.3f,%.3f,%.3f\n",
        tsIso,
        b.slot(),
        b.blockNo(),
        poolId.substring(0, Math.min(16, poolId.length())),
        HexFormat.of().formatHex(b.hash()),
        vrfCacheStatusLabel(status),
        Boolean.toString(status == ForgeLoop.VrfCacheStatus.HIT),
        scheduleEpoch,
        Boolean.toString(schedulePresent),
        Boolean.toString(scheduleCoversSlot),
        Boolean.toString(buildInflight),
        st.vrfNanos() / 1e6,
        st.kesEvolveNanos() / 1e6,
        st.forgeGateNanos() / 1e6,
        st.tipReadNanos() / 1e6,
        st.bodyBuildNanos() / 1e6,
        st.bodyHashOrCertNanos() / 1e6,
        st.headerBodyNanos() / 1e6,
        st.kesSignNanos() / 1e6,
        st.encNanos() / 1e6,
        st.appendNanos() / 1e6,
        b.bodySize(),
        b.txCount(),
        fullnessPct(b.bodySize(), maxBlockBodySize),
        prebuilt,
        st.appendBacklogNanos() / 1e6,
        st.appendMonitorNanos() / 1e6,
        st.appendLockedNanos() / 1e6,
        st.appendCommitNanos() / 1e6,
        st.appendGcNanos() / 1e6);
  }

  /** Append one stage-detail row (writing the header to a fresh file). Best effort. */
  private static void appendStageDetailCsv(
      Path stageDetailCsv,
      String poolId,
      ForgeLoop.Forged b,
      ForgeLoop.VrfCacheStatus status,
      long scheduleEpoch,
      boolean schedulePresent,
      boolean scheduleCoversSlot,
      boolean buildInflight,
      ForgeLoop.StageTiming st,
      long maxBlockBodySize,
      String prebuilt) {
    String row =
        stageDetailRow(
            Instant.now().toString(),
            b,
            poolId,
            status,
            scheduleEpoch,
            schedulePresent,
            scheduleCoversSlot,
            buildInflight,
            st,
            maxBlockBodySize,
            prebuilt);
    appendCsv(
        stageDetailCsv,
        FORGE_STAGE_DETAIL_HEADER,
        row,
        FORGE_STAGE_DETAIL_LOCK,
        "forge telemetry csv: append failed (" + stageDetailCsv.getFileName() + ")");
  }

  /** Build one WP2 schedule-build row (verbatim column order). Pure + package-private. */
  static String scheduleBuildRow(LeadershipScheduleProvider.ScheduleBuild r) {
    return String.join(
            ",",
            r.buildStartTs(),
            r.buildFinishTs(),
            Long.toString(r.buildMs()),
            Long.toString(r.scheduleEpoch()),
            Long.toString(r.fromSlot()),
            Long.toString(r.toSlot()),
            Integer.toString(r.poolCount()),
            Integer.toString(r.nonzeroSigmaPoolCount()),
            Long.toString(r.vrfProvesAttempted()),
            Integer.toString(r.leaderSlotsFound()),
            r.buildResult().name().toLowerCase(Locale.ROOT))
        + "\n";
  }

  /** Append one schedule-build row to {@code forge-schedule-build-<network>.csv}. Best effort. */
  public static void appendScheduleBuildCsv(Path csv, LeadershipScheduleProvider.ScheduleBuild r) {
    appendCsv(
        csv,
        FORGE_SCHEDULE_BUILD_HEADER,
        scheduleBuildRow(r),
        FORGE_SCHEDULE_BUILD_LOCK,
        "forge telemetry csv: append failed (" + csv.getFileName() + ")");
  }

  /**
   * Record this node's (re)start + build version to {@code forge-restarts-<network>.csv} — the
   * source for the forge PDF's restart/version markers (#61). Gated on {@code producerMode}: a pure
   * relay/follower forges nothing, so it has no forge-restarts timeline and writes nothing. The
   * timestamp is the current UTC instant truncated to whole seconds (ISO-8601, e.g. {@code
   * 2026-06-29T12:07:05Z}). Returns whether a row was written.
   */
  public static boolean recordRestart(boolean producerMode, String network, String version) {
    return recordRestart(
        producerMode,
        forgeRestartsPath(network),
        Instant.now().truncatedTo(ChronoUnit.SECONDS).toString(),
        network,
        version);
  }

  /**
   * Testable core of {@link #recordRestart(boolean, String, String)} with the path + timestamp
   * injected, so the gate and the on-disk format are unit-testable without a real clock or cwd.
   */
  static boolean recordRestart(
      boolean producerMode, Path restartsCsv, String tsIso, String network, String version) {
    if (!producerMode) {
      return false;
    }
    appendForgeRestart(restartsCsv, tsIso, network, version);
    return true;
  }

  /**
   * One pool's forge state on the shared producer thread: its {@link BlockProducer} (the per-slot
   * leadership + nonce-maintenance step), the {@link ForgeLoop} (for its per-stage forge timing),
   * the {@code poolId} (the cold-key hex, for the metrics CSV), the σ-lookup nanos side-channel
   * (reset each slot, read after a forge), and the nullable post-forge hook ({@code onForged}, e.g.
   * the mempool drain). The {@code loop}/{@code onForged} are read only on the forged-block path;
   * {@code loop} is never null in production, but the consolidated step ({@link #produceAll}) does
   * not touch it, so it is left unvalidated to keep that step unit-testable with stub producers.
   */
  public record PoolProducer(
      BlockProducer producer,
      ForgeLoop loop,
      String poolId,
      java.util.concurrent.atomic.AtomicLong sigmaLookupNanos,
      Consumer<ForgeLoop.Forged> onForged,
      // The pre-built forge body of this pool's next leader slot; null when not wired.
      ForgeBodyPrebuild prebuild) {
    /** The shape without a pre-build cache. */
    public PoolProducer(
        BlockProducer producer,
        ForgeLoop loop,
        String poolId,
        java.util.concurrent.atomic.AtomicLong sigmaLookupNanos,
        Consumer<ForgeLoop.Forged> onForged) {
      this(producer, loop, poolId, sigmaLookupNanos, onForged, null);
    }
  }

  /**
   * The outcome of one pool in a single consolidated slot step: the pool, what it forged (empty
   * when it did not lead or skipped), how long its {@code produce()} took (for the forge-metrics
   * work split), the normalized reason, and whether this row belongs in the eligible-led-slot
   * denominator. {@code eligibleLed == null} means the runner could not know leadership because a
   * chain-level gate fired before VRF/schedule evaluation.
   */
  public record PoolForge(
      PoolProducer pool,
      Optional<ForgeLoop.Forged> forged,
      long produceNanos,
      BlockProducer.OutcomeReason reason,
      Boolean eligibleLed) {}

  /**
   * Parameter object for {@link #buildPoolProducer}. Its components are {@code buildPoolProducer}'s
   * former positional parameters, in the same order (their per-component comments carried
   * verbatim); {@code buildPoolProducer} destructures them straight back into identically named
   * locals at the top of the method, so its body is byte-for-byte unchanged.
   */
  public record PoolProducerSpec(
      ChainDb chainDb,
      PoolKeys keys,
      EpochSchedule epochs,
      SlotClock slotClock,
      long slotsPerKesPeriod,
      int maxKesEvolutions,
      int protocolMajor,
      PraosNonces seedNonces,
      long seedEpoch,
      long stabilityWindow,
      Ratio activeSlotCoeff,
      LongFunction<List<com.zw3rk.bean.ledger.conway.RawTx>> pendingTxs,
      Consumer<ForgeLoop.Forged> onForged,
      LongFunction<Ratio> sigmaForEpoch,
      BlockProducer.FollowEpochNonce followEpochNonce,
      ForgeLoop.ForgeableGate forgeableGate,
      java.util.function.LongFunction<Optional<byte[]>> leiosCertSource,
      IntSupplier protocolMajorForForge,
      java.util.function.LongSupplier maxBlockBodySize,
      // #168 (LX2): the Dijkstra Leios header-format mode (--leios-header-mode). AUTO (default)
      // follows the detector below; v1/v2 force 10-/12-field. See ForgeLoop.setLeiosHeaderMode.
      com.zw3rk.bean.consensus.LeiosHeaderMode leiosHeaderMode,
      // #168 (LX2): the shared network-format detector; its shouldForgeV2 is the AUTO-mode verdict
      // for this pool's ForgeLoop, so the forge auto-switches 10→12-field with no operator action.
      com.zw3rk.bean.consensus.LeiosHeaderFormatDetector leiosHeaderDetector,
      // The pool's pre-built forge body cache (null = none); handed to the producer loop.
      ForgeBodyPrebuild prebuild,
      // WB-11: the schedule's birth era (empty when unconfigured). The forge shapes its blocks
      // by this era, not by the stamped ledger major.
      java.util.Optional<com.zw3rk.bean.network.protocols.era.Era> birthEra,
      // The ledger's enacted protocol major (null = unknown); lifts the forged era above the birth
      // era after a governance hard fork. See ForgeLoop#setLedgerMajorSupplier.
      IntSupplier ledgerMajor) {
    /** The shape without a pre-build cache. */
    public PoolProducerSpec(
        ChainDb chainDb,
        PoolKeys keys,
        EpochSchedule epochs,
        SlotClock slotClock,
        long slotsPerKesPeriod,
        int maxKesEvolutions,
        int protocolMajor,
        PraosNonces seedNonces,
        long seedEpoch,
        long stabilityWindow,
        Ratio activeSlotCoeff,
        LongFunction<List<com.zw3rk.bean.ledger.conway.RawTx>> pendingTxs,
        Consumer<ForgeLoop.Forged> onForged,
        LongFunction<Ratio> sigmaForEpoch,
        BlockProducer.FollowEpochNonce followEpochNonce,
        ForgeLoop.ForgeableGate forgeableGate,
        java.util.function.LongFunction<Optional<byte[]>> leiosCertSource,
        IntSupplier protocolMajorForForge,
        java.util.function.LongSupplier maxBlockBodySize,
        com.zw3rk.bean.consensus.LeiosHeaderMode leiosHeaderMode,
        com.zw3rk.bean.consensus.LeiosHeaderFormatDetector leiosHeaderDetector,
        java.util.Optional<com.zw3rk.bean.network.protocols.era.Era> birthEra) {
      this(
          chainDb,
          keys,
          epochs,
          slotClock,
          slotsPerKesPeriod,
          maxKesEvolutions,
          protocolMajor,
          seedNonces,
          seedEpoch,
          stabilityWindow,
          activeSlotCoeff,
          pendingTxs,
          onForged,
          sigmaForEpoch,
          followEpochNonce,
          forgeableGate,
          leiosCertSource,
          protocolMajorForForge,
          maxBlockBodySize,
          leiosHeaderMode,
          leiosHeaderDetector,
          null,
          birthEra,
          null);
    }
  }

  /**
   * Build one pool's forge state — everything {@link #start} does <em>except</em> spawning the
   * runner thread: the {@link ForgeLoop} (with the leader-only forgeable gate installed if any),
   * the {@link ForgeService} (built with leap-logging OFF — the consolidated runner logs leaps
   * once), the σ-lookup telemetry wrapper, the {@link BlockProducer}, and the off-path KES warm-up.
   * The result is handed to {@link #runConsolidated}, which drives any number of pools from ONE
   * shared platform thread (#104).
   */
  public static PoolProducer buildPoolProducer(PoolProducerSpec spec) {
    var chainDb = spec.chainDb();
    var keys = spec.keys();
    var epochs = spec.epochs();
    var slotClock = spec.slotClock();
    var slotsPerKesPeriod = spec.slotsPerKesPeriod();
    var maxKesEvolutions = spec.maxKesEvolutions();
    var protocolMajor = spec.protocolMajor();
    // Resolved at construction so an invalid -Dcardano.bean.forge.protocolMinor fails the boot.
    var protocolMinor = BlockForge.protocolMinor();
    var seedNonces = spec.seedNonces();
    var seedEpoch = spec.seedEpoch();
    var stabilityWindow = spec.stabilityWindow();
    var activeSlotCoeff = spec.activeSlotCoeff();
    var pendingTxs = spec.pendingTxs();
    var onForged = spec.onForged();
    var sigmaForEpoch = spec.sigmaForEpoch();
    var followEpochNonce = spec.followEpochNonce();
    var forgeableGate = spec.forgeableGate();
    var leiosCertSource = spec.leiosCertSource();
    var protocolMajorForForge = spec.protocolMajorForForge();
    var maxBlockBodySize = spec.maxBlockBodySize();
    var leiosHeaderMode = spec.leiosHeaderMode();
    var leiosHeaderDetector = spec.leiosHeaderDetector();

    Vrf.KeyPair vrf = new Vrf.KeyPair(keys.vrfVerificationKey(), keys.vrfSecretKey());
    ForgeLoop loop =
        new ForgeLoop(
            chainDb,
            vrf,
            keys.coldVerificationKey(),
            keys.opcert(),
            keys.kes(),
            slotsPerKesPeriod,
            maxKesEvolutions,
            protocolMajor,
            protocolMinor);
    // #137: install the leader-only forgeable gate (the event-driven late-spin) on this pool's
    // loop. Consulted inside forgeSlot AFTER leadership, so it runs only on slots bean leads — the
    // one point with that knowledge. null ⇒ veto OFF ⇒ the loop's default always-true gate.
    if (forgeableGate != null) {
      loop.setForgeableGate(forgeableGate);
    }
    // A led slot whose build loses the append race to a newer tip is re-forged on that tip, but
    // only while the wall clock is still inside the slot.
    loop.setSlotStillOpen(s -> slotClock.currentSlot(Clock.systemUTC()) <= s);
    loop.setSlotRemainingNanos(
        s -> Duration.between(Instant.now(), slotClock.startOf(s + 1)).toNanos());
    // M9 T2.6 (Leios): install the certificate source so a forged Dijkstra RB embeds a ready quorum
    // certificate (within its inclusion deadline) in body segment 4. null ⇒ the ForgeLoop's default
    // always-empty source ⇒ a CBOR-null leios_cert (the pre-Leios behaviour, flag off).
    if (leiosCertSource != null) {
      loop.setLeiosCertSource(leiosCertSource);
    }
    // Peras Wave P5: install the boot forge inclusion source (null unless a --peras boot armed
    // one) so a Dijkstra forge entering/continuing cooldown embeds the latest Peras cert in the
    // body's third field, inside the pack budget ProducerWiring reserved for it. Null ⇒ the
    // loop's always-empty default (CBOR-null peras segment, byte-identical to today).
    var perasCertSource = com.zw3rk.bean.node.ProducerWiring.perasCertForgeSource();
    if (perasCertSource != null) {
      loop.setPerasCertSource(perasCertSource);
    }
    loop.setProtocolMajorSupplier(protocolMajorForForge);
    // WB-11: the schedule's birth era shapes the forged blocks (empty ⇒ the legacy rule judges
    // the stamped major alone). Read per forge through the spec, as the ForgeLoop documents —
    // the scheduled birth is fixed at boot, but the indirection keeps tests (and any future
    // dynamic spec) honest.
    loop.setBirthEra(spec::birthEra);
    loop.setLedgerMajorSupplier(spec.ledgerMajor());
    loop.setMaxBlockBodySizeSupplier(maxBlockBodySize);
    // #168 (LX2): the --leios-header-mode gate. AUTO (default) reads the shared detector's live
    // verdict (10-field until the network definitively moves to 12-field, then auto-switch); v1/v2
    // force it. Default (AUTO + empty detector) ⇒ the 10-field forge, byte-identical to today.
    loop.setLeiosHeaderMode(leiosHeaderMode);
    if (leiosHeaderDetector != null) {
      loop.setLeiosHeaderAutoVerdict(leiosHeaderDetector::shouldForgeV2);
    }
    // logLeaps=false (#104): the consolidated runner logs slot leaps once for the shared thread, so
    // each per-pool service stays quiet (else N pools would print the same line) but still COUNTS.
    ForgeService service = new ForgeService(loop, slotClock, pendingTxs, false);
    // σ-lookup telemetry (perf D9): wrap the caller's sigmaForEpoch to record its own duration, so
    // the producer can attribute the upstream (pre-forgeSlot) part of produce() — the σ lookup
    // streams the whole pool distribution, the suspected ~25ms chunk. The shared producer thread
    // calls each pool's produce() sequentially, so the last recorded value pairs with that pool's
    // just-produced block (the side-channel is per-pool — its own AtomicLong, carried in
    // PoolProducer).
    java.util.concurrent.atomic.AtomicLong sigmaLookupNanos =
        new java.util.concurrent.atomic.AtomicLong();
    LongFunction<Ratio> timedSigma =
        epoch -> {
          long t = System.nanoTime();
          Ratio r = sigmaForEpoch.apply(epoch);
          sigmaLookupNanos.set(System.nanoTime() - t);
          return r;
        };
    BlockProducer producer =
        new BlockProducer(
            service::tick,
            slotClock::currentSlot,
            epochs,
            stabilityWindow,
            activeSlotCoeff,
            seedNonces,
            seedEpoch,
            timedSigma,
            followEpochNonce);

    String poolId = HexFormat.of().formatHex(keys.coldVerificationKey());
    // Proactive KES-expiry status at boot (CONS-7): surface an expired / soon-to-expire opcert
    // IMMEDIATELY at startup — not after weeks of silent led-but-skipped slots (the preprod
    // no-forge, which hid for ~55 days because the only KES signal was the per-led-slot skip).
    logKesStatus(
        loop,
        slotClock.currentSlot(Clock.systemUTC()),
        ForgeLoop.poolLabel(keys.coldVerificationKey()),
        "boot");
    // #73: warm the KES key OFF the forge path. A fresh key is generated at the opcert's period on
    // every start; the first forge would otherwise evolve it forward to the current period — the
    // one-time ~30 ms `kes` catch-up seen on a just-restarted node. Pre-pay it on a background
    // thread (warmKesKey is synchronized with forgeSlot, so a concurrent leadership check just
    // waits
    // it out).
    Thread.ofVirtual()
        .name("kes-warmup-" + poolId.substring(0, Math.min(8, poolId.length())))
        // WS78: node-wide: an unhandled failure in the KES warm-up halts.
        .uncaughtExceptionHandler(NodeFatal.HANDLER)
        .start(
            () -> {
              try {
                int evolved = loop.warmKesKey(slotClock.currentSlot(Clock.systemUTC()));
                if (evolved > 0) {
                  LOG.log(
                      System.Logger.Level.INFO,
                      String.format(
                          "🔥 KES key warmed: %d period(s) pre-evolved (pool %s…) — first forge"
                              + " skips the catch-up",
                          evolved, poolId.substring(0, Math.min(16, poolId.length()))));
                }
              } catch (RuntimeException e) {
                LOG.log(System.Logger.Level.WARNING, "KES warm-up skipped: " + e);
              }
            });
    return new PoolProducer(producer, loop, poolId, sigmaLookupNanos, onForged, spec.prebuild());
  }

  /**
   * Log a pool's KES opcert standing — at boot, on each KES-period rollover (the periodic ~hourly
   * check in {@link #runConsolidated}), and on every forged block in the run-up (ForgeLoop's ⚒️
   * line) — so an expired or soon-to-expire opcert surfaces from the logs BEFORE it silently stops
   * forging. {@code why} labels the trigger. This closes the gap that hid the preprod KES expiry
   * for ~55 days: the only prior KES signal was the per-led-slot skip, which a non-leading pool (or
   * one not yet at a leader slot) never emits.
   */
  private static void logKesStatus(ForgeLoop loop, long slot, String label, String why) {
    ForgeLoop.KesStatus ks = loop.kesStatus(slot);
    if (ks.expired()) {
      LOG.log(
          System.Logger.Level.INFO,
          String.format(
              "🔑 [kes] pool=%s (%s) ✗ OPCERT EXPIRED — keyPeriod=%d outside [0,%d); this pool"
                  + " CANNOT forge until the opcert is re-issued",
              label, why, ks.keyPeriod(), ks.maxPeriods()));
    } else if (ks.expiringSoon()) {
      LOG.log(
          System.Logger.Level.INFO,
          String.format(
              "🔑 [kes] pool=%s (%s) ⚠ opcert expiring in %d period(s) (~%.0f days) — rotate"
                  + " before it stops forging",
              label, why, ks.periodsRemaining(), ks.periodsRemaining() * 1.5));
    } else {
      LOG.log(
          System.Logger.Level.INFO,
          String.format(
              "🔑 [kes] pool=%s (%s) opcert ok — %d/%d periods used, %d (~%.0f days) left",
              label,
              why,
              ks.keyPeriod(),
              ks.maxPeriods(),
              ks.periodsRemaining(),
              ks.periodsRemaining() * 1.5));
    }
  }

  /**
   * The network-scoped forge-metrics CSV path: {@code forge-metrics-<network>.csv} unless {@code
   * -Dbean.forge.csv} overrides it verbatim. Resolved ONCE per producer (the network is a runtime
   * arg) and threaded to {@link #runConsolidated}, so there is no class-load-time global path.
   */
  public static Path forgeCsvPath(String network) {
    return com.zw3rk.bean.node.MetricsCsvPath.fromProperty(
        FORGE_CSV_PROPERTY, network, FORGE_CSV_BASE);
  }

  static Path loopHealthPath(Path forgeCsv, String network) {
    return com.zw3rk.bean.node.MetricsCsvPath.sibling(forgeCsv, network, FORGE_LOOP_HEALTH_BASE);
  }

  static String loopHealthRow(
      String tsIso, String network, long fromSlot, long toSlot, long leapedSlots) {
    return String.format(
        Locale.ROOT, "%s,%s,%d,%d,%d%n", tsIso, network, fromSlot, toSlot, leapedSlots);
  }

  static void appendLoopHealthCsv(
      Path loopHealthCsv,
      String tsIso,
      String network,
      long fromSlot,
      long toSlot,
      long leapedSlots) {
    String row = loopHealthRow(tsIso, network, fromSlot, toSlot, leapedSlots);
    appendCsv(
        loopHealthCsv,
        FORGE_LOOP_HEALTH_HEADER,
        row,
        FORGE_LOOP_HEALTH_LOCK,
        "forge-loop-health csv: append failed");
  }

  /**
   * Drive {@code pools} from ONE shared platform thread (#104), checking every pool each slot —
   * replacing the previous one-platform-thread-per-pool model. With 20 pools × 2 producers = 40
   * busy-spinning threads contending for 8 cores, the forge thread was descheduled past slot
   * boundaries and silently dropped uncontested leader slots (the {@code ⚠ forge loop leaped}
   * warning). One thread for all pools removes that contention.
   *
   * <p>Per slot, on the named {@code block-producer} thread: detect a loop-level slot leap once
   * (log it; the per-pool services count but stay quiet); check the chain-level {@code mayForge}
   * gate once for all pools (it depends only on the tip, identical for every pool); produce the
   * leading pool(s) and emit their leadership + forged-block metrics; then perform ONE shared
   * sleep/spin to the next slot boundary.
   *
   * <p><b>Schedule-driven forge (#75).</b> When {@code scheduleProvider} is non-null it supplies
   * the pool indices leading THIS slot from a precomputed per-epoch {@link LeadershipSchedule} — so
   * a non-led slot runs <em>no</em> VRF check for any pool and a led slot runs {@code produce()}
   * only for the elected pool(s) ({@link #produceScheduled}), collapsing the ~7-20 ms serial batch
   * of all ~20 pools' per-slot VRF leader checks that delayed the announce. When the provider is
   * null, or it has no schedule for the epoch yet (a fresh boundary, or σ still settling), the loop
   * falls back to the live per-slot check over every pool ({@link #produceAll}) — always correct,
   * never a missed forge.
   *
   * @return the producer thread (already started)
   */
  public static Thread runConsolidated(
      List<PoolProducer> pools,
      String network,
      SlotClock slotClock,
      BooleanSupplier mayForge,
      LeadershipScheduleProvider scheduleProvider,
      boolean spinToBoundary,
      long spinPreBoundaryMillis,
      com.zw3rk.bean.node.LatencyStats latency,
      Path forgeCsv,
      int protocolMajor,
      long maxBlockBodySize,
      ForgeAdoptionLedger adoptionLedger,
      BooleanSupplier running,
      // #178 (FG-1): a holder the MONITOR forge-veto gate reads for its async log sink. Published
      // with this run's shared drain below (before the producer thread starts), so the gate's
      // per-forge log leaves the forge critical path. Null (older callers / tests) ⇒ not published,
      // and the gate keeps its safe inline DIRECT default.
      java.util.concurrent.atomic.AtomicReference<ForgeTelemetrySink> monitorForgeVetoTelemetry) {
    return runConsolidated(
        pools,
        network,
        slotClock,
        mayForge,
        scheduleProvider,
        spinToBoundary,
        spinPreBoundaryMillis,
        latency,
        forgeCsv,
        protocolMajor,
        maxBlockBodySize,
        adoptionLedger,
        running,
        monitorForgeVetoTelemetry,
        LoopClock.SYSTEM);
  }

  /**
   * As above, with the loop's time source and sleeps injected ({@link LoopClock}). Production uses
   * {@link LoopClock#SYSTEM}; tests drive whole iterations under a simulated clock.
   */
  static Thread runConsolidated(
      List<PoolProducer> pools,
      String network,
      SlotClock slotClock,
      BooleanSupplier mayForge,
      LeadershipScheduleProvider scheduleProvider,
      boolean spinToBoundary,
      long spinPreBoundaryMillis,
      com.zw3rk.bean.node.LatencyStats latency,
      Path forgeCsv,
      int protocolMajor,
      long maxBlockBodySize,
      ForgeAdoptionLedger adoptionLedger,
      BooleanSupplier running,
      java.util.concurrent.atomic.AtomicReference<ForgeTelemetrySink> monitorForgeVetoTelemetry,
      LoopClock loopClock) {
    Path ledSlotCsv = ledSlotCsvPath(network);
    // The effective header minor, resolved once here (fails the boot on an invalid property).
    final int protocolMinor = BlockForge.protocolMinor();
    // Wake-jitter fix (#65): a DEDICATED PLATFORM thread (not a virtual one). The loop sleeps to
    // each
    // slot boundary; on a virtual thread the unpark queues behind bean's hundreds of other VTs
    // (peers × ChainSync/BlockFetch/KeepAlive/serve) waiting for a carrier, so it woke ~57 ms late
    // under load. A platform thread is scheduled directly by the OS (~1-5 ms granularity). #104:
    // ONE
    // such thread now serves ALL pools — never per-pool — so 40 platform threads no longer contend.
    // WP2/WP3b: the per-forge stage-detail sibling (VRF-cache status + split KES stages) lands in
    // the same dir as forge-metrics; resolved once and shared (chain-level, like forgeCsv).
    final Path stageDetailCsv = stageDetailPath(forgeCsv, network);
    final Path loopHealthCsv = loopHealthPath(forgeCsv, network);
    // #141 (P0.3 announce-first): ONE shared, bounded, single-consumer FIFO drain lifts the
    // per-forge telemetry off this block-producer thread — the ForgeLoop post-append log AND the
    // CSV rows below. Installed on every pool's ForgeLoop so its forge log fires here too; the CSV
    // writes route through the SAME drain, so all telemetry for the whole chain stays in submission
    // (forge) order. Closed in the finally below to flush on shutdown. See
    // lode/plan/forge-adoption-diffusion-improvement-plan.md §P0.3.
    final AsyncForgeTelemetry telemetry = new AsyncForgeTelemetry();
    for (PoolProducer pp : pools) {
      pp.loop().setTelemetrySink(telemetry);
    }
    // #178 (FG-1): publish this shared drain to the MONITOR forge-veto gate (built in
    // ProducerWiring
    // before this drain existed), so its per-forge log routes here — off the forge critical path —
    // instead of an inline synchronized System.err.printf. Set BEFORE the producer thread starts,
    // so
    // the gate (which only runs on that thread) always sees the async drain, never the DIRECT
    // fallback.
    if (monitorForgeVetoTelemetry != null) {
      monitorForgeVetoTelemetry.set(telemetry);
    }
    return Thread.ofPlatform()
        .name(PRODUCER_THREAD_NAME)
        // WS78: node-wide (the forge loop): an unhandled failure halts the node.
        .uncaughtExceptionHandler(NodeFatal.HANDLER)
        // BEAN-AR-20260818-22: DAEMON, like every other worker this node starts
        // (ConsensusScheduler, LeadershipScheduleEmitter, LeadershipScheduleProvider). This was the
        // only non-daemon thread in the node, and that is what turned a main-thread death into an
        // unsupervisable zombie: if anything escapes the follow loops, main ends, and a non-daemon
        // producer keeps the JVM alive — forging on a tip that will never advance again, with no
        // sockets, while the supervisor waits for an exit that cannot come because the supervisor
        // restarts only on JVM exit. As a daemon the JVM exits with main and the supervisor does
        // its
        // job. Nothing legitimate wants a producer outliving the follow loop that feeds it a tip:
        // that state produces only blocks on a frozen chain.
        .daemon()
        .start(
            () -> {
              LOG.log(
                  System.Logger.Level.INFO,
                  String.format(
                      "⚒️  block producer started (%d pool(s) on %s, protocol %d.%d)",
                      pools.size(), network, protocolMajor, protocolMinor));
              try {
                long lastSlot =
                    -1; // #104: loop-level leap tracking (one shared thread, one tracker)
                // Periodic KES-expiry surfacing: re-check ~hourly so an opcert at/near its end
                // shows
                // in
                // the logs throughout the run-up — not silently (the preprod failure).
                // Single-threaded
                // loop ⇒ a plain map is fine. expiring-soon re-logs once per KES period
                // (escalating);
                // expired re-logs every check (forging is broken until rotated).
                long producedSlot = -1; // REVIEW fix: watermark only once the pass ran
                long nextKesCheck = 0;
                java.util.Map<String, Integer> kesWarnedPeriod = new java.util.HashMap<>();
                while (running.getAsBoolean()) {
                  // Stray interrupts (lode/postmortem/2026-11-21-lsm-shared-arena-close-
                  // interrupts-reader.md): nothing in bean interrupts this thread to stop it — it
                  // stops when `running` goes false, within one slot. An interrupt while `running`
                  // holds used to end the loop silently (the node ran on and never forged again).
                  // It is absorbed now (cleared, counted, logged) and the loop carries on; a
                  // status still set here is cleared before the produce pass's channel writes.
                  // An interrupted wait re-reads the clock: inside the slot already produced the
                  // ZD75 guard below only waits out the boundary, so no slot is produced twice.
                  if (!StrayInterrupt.absorbPending(PRODUCER_THREAD_NAME, running.getAsBoolean())) {
                    return;
                  }
                  long slot = Long.MIN_VALUE;
                  boolean produceAttempted = false;
                  try {
                    Instant now = loopClock.now();
                    Clock clock = Clock.fixed(now, ZoneOffset.UTC);
                    slot = slotClock.currentSlot(clock);
                    final long currentSlot = slot;
                    // #104 LOOP-LEVEL leap detection (ONCE for all pools): the shared thread drives
                    // every pool, so the warning belongs here, not per pool. A leap means the loop
                    // stalled past a boundary and consumed slot(s) un-evaluated — possibly an
                    // uncontested leader slot, silently lost. The per-pool services count their own
                    // leaps (skippedSlots) but were built logLeaps=false to avoid N duplicate
                    // lines.
                    long leaped = ForgeService.slotsLeaped(lastSlot, slot);
                    if (leaped > 0) {
                      appendLoopHealthCsv(
                          loopHealthCsv, now.toString(), network, lastSlot, slot, leaped);
                      LOG.log(
                          System.Logger.Level.WARNING,
                          String.format(
                              "⚠ forge loop leaped %d→%d — %d slot(s) [%d..%d] never evaluated"
                                  + " (an uncontested leader slot in this gap is silently lost;"
                                  + " #104)",
                              lastSlot, slot, leaped, lastSlot + 1, slot - 1));
                    }
                    // ZD75: the boundary wake can land a sub-millisecond INSIDE the slot just
                    // produced
                    // (the non-spin sleep floors its millisecond count). Re-running the pass then
                    // would re-count the slot's led/adoption bookkeeping; the slot was handled, so
                    // only wait out the boundary.
                    boolean alreadyProduced = slotAlreadyProduced(producedSlot, slot);
                    lastSlot = Math.max(lastSlot, slot);
                    if (alreadyProduced) {
                      Instant handledBoundary = slotClock.startOf(slot + 1);
                      waitForBoundary(
                          spinToBoundary, spinPreBoundaryMillis, handledBoundary, loopClock);
                      continue;
                    }
                    // KE-1 (#179): warm every pool's KES key to THIS slot's period BEFORE the
                    // produce pass, so the forge path's evolveTo is always a no-op (kes_evolve ~0).
                    // The per-period evolved-key cache lives in ForgeLoop, but the one-time
                    // from-base catch-up (0 → currentPeriod, ~30 ms — #73) could still land on the
                    // forge path if the background warm virtual thread races the first forge after
                    // a (re)start. Pre-warming here on the producer thread removes that race and
                    // pre-pays each ~hourly period boundary OFF the forge-timing window. It is a
                    // synchronized, forward-only, window-clamped no-op on all but the rare boundary
                    // slot, so it is a cheap arithmetic check per pool the rest of the time.
                    warmPools(pools, slot);
                    if (slot >= nextKesCheck) {
                      nextKesCheck = slot + 3600; // ~hourly
                      for (PoolProducer pp : pools) {
                        ForgeLoop.KesStatus ks = pp.loop().kesStatus(slot);
                        if (!ks.expired() && !ks.expiringSoon()) {
                          continue;
                        }
                        String label = ForgeLoop.poolLabel(HexFormat.of().parseHex(pp.poolId()));
                        Integer lastWarned = kesWarnedPeriod.get(label);
                        // expiring-soon → once per KES period (escalating); expired → every check.
                        if (ks.expired() || lastWarned == null || lastWarned != ks.keyPeriod()) {
                          logKesStatus(pp.loop(), slot, label, "periodic");
                          kesWarnedPeriod.put(label, ks.keyPeriod());
                        }
                      }
                    }
                    // #75 schedule-driven: consult the precomputed leadership schedule (O(1)).
                    // Present
                    // ⇒ forge ONLY the elected pool(s), skipping the per-slot VRF batch for the
                    // rest;
                    // empty (no schedule yet / provider disabled) ⇒ fall back to the live per-slot
                    // check over every pool. G3 enforce-prep: mayForge is a CHAIN-LEVEL gate (tip
                    // forgeable?), identical for every pool, so it is checked ONCE per slot inside
                    // either step. In monitor mode it logs an advisory but returns true; in enforce
                    // mode false ⇒ no pool builds on a tip bean considers illegitimate. The slot is
                    // still slept through, keeping alignment.
                    Optional<int[]> scheduled =
                        scheduleProvider == null
                            ? Optional.empty()
                            : scheduleProvider.leadersAt(slot);
                    produceAttempted = true;
                    producedSlot = Math.max(producedSlot, slot);
                    List<PoolForge> outcomes =
                        scheduled.isPresent()
                            ? produceScheduledForLocalSlot(pools, scheduled.get(), clock, mayForge)
                            : produceAllForLocalSlot(pools, clock, mayForge);
                    // A2: the schedule's per-pool verdict for this slot (null on the
                    // no-schedule fallback, where every pool went through produce()).
                    boolean[] scheduledElected =
                        scheduled.map(ids -> scheduledLeaders(pools.size(), ids)).orElse(null);
                    // #165 (FT2): the ANNOUNCE instant — sampled the moment produce() (which
                    // announces first, #141) returns, BEFORE the per-outcome bookkeeping below.
                    // This
                    // anchors total_ms at "slot start → block bytes ready", not at the later
                    // metrics-emit point after emitLeadership + the led-slot write +
                    // adoptionLedger.
                    Instant producedAt = loopClock.now();
                    // Adopt appended blocks before isolated telemetry. Adoption failure must
                    // stop production: ChainDb and the derived ledger may otherwise diverge.
                    emitOutcomesIsolated(
                        currentSlot,
                        outcomes,
                        pf -> {
                          // bean.forge.* (live-perf D9): a per-slot, per-pool leadership outcome
                          // (the same one event each pool's own thread used to emit), and the forge
                          // metrics when led.
                          maybeEmitScheduleSkippedLeadership(
                              currentSlot, scheduledElected, pools, pf);
                          emitLeadership(currentSlot, pf);
                          String tsIso = now.toString();
                          // #165 (FT2): off the forge thread — the synchronized led-slot disk write
                          // no longer runs before total_ms is sampled (routed through the shared
                          // drain).
                          submitLedSlotRow(telemetry, ledSlotCsv, network, currentSlot, pf, tsIso);
                          if (adoptionLedger != null) {
                            adoptionLedger.onLedSlot(
                                network,
                                currentSlot,
                                pf.pool().poolId(),
                                pf.reason(),
                                pf.eligibleLed(),
                                pf.forged(),
                                tsIso);
                          }
                          pf.forged()
                              .ifPresent(
                                  b ->
                                      emitForgedMetrics(
                                          pf.pool(),
                                          b,
                                          pf.produceNanos(),
                                          now,
                                          producedAt,
                                          slotClock,
                                          latency,
                                          forgeCsv,
                                          stageDetailCsv,
                                          scheduleProvider,
                                          maxBlockBodySize,
                                          telemetry));
                        });
                    // ONE shared sleep/spin to the next slot boundary for all pools.
                    Instant nextBoundary = slotClock.startOf(slot + 1);
                    // Pre-build the next leader slot's body ahead of its boundary (off-thread,
                    // never
                    // awaited), so the slot-time forge reuses it instead of packing for ~250 ms.
                    prebuildNextLeaderSlot(
                        pools,
                        scheduleProvider,
                        slot + 1,
                        nextBoundary,
                        loopClock,
                        slotClock.slotLength().toMillis());
                    waitForBoundary(spinToBoundary, spinPreBoundaryMillis, nextBoundary, loopClock);
                  } catch (InterruptedException e) {
                    if (!StrayInterrupt.absorb(PRODUCER_THREAD_NAME, running.getAsBoolean())) {
                      return;
                    }
                  } catch (RuntimeException e) {
                    if (e instanceof LocalAdoptionFailure) {
                      return; // already reported fatal; do not continue after a returning halter
                    }
                    if (NodeFatal.failIfNodeWide("block-producer", e)) {
                      throw e;
                    }
                    // A transient slot failure need not kill the producer loop. If it happened
                    // before produceAttempted (e.g. warmPools / scheduleProvider), back off up to
                    // 50 ms so the slot can still be retried; once produceAttempted is true, sleep
                    // to the next slot boundary so the slot is never double-forged (IF-FORGE-1).
                    LOG.log(
                        System.Logger.Level.WARNING, "block producer: slot skipped on error: " + e);
                    try {
                      long toBoundaryMs =
                          slot >= 0
                              ? Math.max(
                                  1L,
                                  Duration.between(loopClock.now(), slotClock.startOf(slot + 1))
                                      .toMillis())
                              : Math.max(1L, slotClock.slotLength().toMillis());
                      long backoffMs =
                          produceAttempted
                              ? toBoundaryMs
                              : Math.max(1L, Math.min(50L, toBoundaryMs));
                      loopClock.sleepMillis(backoffMs);
                    } catch (InterruptedException ie) {
                      // The rest of this back-off is skipped; produceAttempted's slot is still
                      // guarded by ZD75 at the top of the next pass.
                      if (!StrayInterrupt.absorb(PRODUCER_THREAD_NAME, running.getAsBoolean())) {
                        break;
                      }
                    } catch (RuntimeException ignored) {
                    }
                  }
                }
              } finally {
                for (PoolProducer pp : pools) {
                  if (pp.prebuild() != null) {
                    pp.prebuild().close();
                  }
                }
                // #141: flush queued telemetry (forge logs + CSV rows) before the thread exits.
                telemetry.close();
              }
            });
  }

  /** The consolidated loop's thread name (thread dumps, {@link StrayInterrupt}'s count). */
  public static final String PRODUCER_THREAD_NAME = "block-producer";

  /**
   * Whether the consolidated loop already produced {@code slot} (ZD75): {@code slot} is not past
   * the last slot it handled. A non-advancing clock read inside a handled slot must not re-run the
   * pass.
   */
  static boolean slotAlreadyProduced(long lastSlot, long slot) {
    return lastSlot >= 0 && slot <= lastSlot;
  }

  /**
   * Wait for {@code nextBoundary}, measured from a FRESH clock read: the produce pass and any
   * pre-build sleep before this call consumed time, so a timestamp taken at the top of the
   * iteration would overshoot the boundary by that much (a leader slot forged a slot late).
   *
   * <p>With {@code spin}: sleep to {@code spinPreBoundaryMillis} before the boundary, then
   * busy-spin the remainder for a precise wakeup, removing the Thread.sleep overshoot from {@code
   * wake} (#71; the window must exceed the sleep jitter, ~12 ms under macOS). Without: one sleep.
   */
  static void waitForBoundary(boolean spin, long spinPreBoundaryMillis, Instant nextBoundary)
      throws InterruptedException {
    waitForBoundary(spin, spinPreBoundaryMillis, nextBoundary, LoopClock.SYSTEM);
  }

  /** As above, reading time and sleeping through {@code clock}. */
  static void waitForBoundary(
      boolean spin, long spinPreBoundaryMillis, Instant nextBoundary, LoopClock clock)
      throws InterruptedException {
    if (spin) {
      long sleepMs =
          sleepBeforeSpinMillis(
              clock.now().toEpochMilli(), nextBoundary.toEpochMilli(), spinPreBoundaryMillis);
      if (sleepMs > 0) {
        clock.sleepMillis(sleepMs);
      }
      long remainingNanos = Duration.between(clock.now(), nextBoundary).toNanos();
      if (remainingNanos > 0) {
        long deadline = clock.nanoTime() + remainingNanos;
        while (clock.nanoTime() < deadline) {
          clock.onSpinWait();
        }
      }
    } else {
      clock.sleepMillis(Math.max(1, Duration.between(clock.now(), nextBoundary).toMillis()));
    }
  }

  /**
   * When {@code nextSlot} is a leader slot per the precomputed schedule, sleep until its pre-build
   * lead ({@link ForgeBodyPrebuild#leadMs}, adaptive) before its boundary and start the first
   * elected pool's body pre-build and, when wired, its certifying variant (see {@link
   * ForgeBodyPrebuild}). The build runs on its own thread and is never awaited: the boundary wake
   * is unchanged, and a build still running there is a miss. Does nothing without a schedule, for a
   * slot nobody leads, with pre-building off, or when less than half the lead time is left (a late
   * pass would only race the boundary).
   */
  static void prebuildNextLeaderSlot(
      List<PoolProducer> pools,
      LeadershipScheduleProvider scheduleProvider,
      long nextSlot,
      Instant nextSlotStart)
      throws InterruptedException {
    prebuildNextLeaderSlot(pools, scheduleProvider, nextSlot, nextSlotStart, LoopClock.SYSTEM);
  }

  /** As above, reading time and sleeping through {@code clock}, with no slot-length cap. */
  static void prebuildNextLeaderSlot(
      List<PoolProducer> pools,
      LeadershipScheduleProvider scheduleProvider,
      long nextSlot,
      Instant nextSlotStart,
      LoopClock clock)
      throws InterruptedException {
    prebuildNextLeaderSlot(pools, scheduleProvider, nextSlot, nextSlotStart, clock, 0L);
  }

  /**
   * How much of a slot an adaptive lead may never take: the trigger runs after the previous slot's
   * forge, and a pre-build started too early sees that slot's block land under it ({@code
   * miss(tip)}).
   */
  static final long SLOT_LEAD_MARGIN_MS = 250L;

  /**
   * As above, capping each adaptive lead at {@code slotLengthMs - }{@link #SLOT_LEAD_MARGIN_MS}
   * (never below the configured {@code prebuildMs}; {@code slotLengthMs <= 0}: no cap). Each
   * variant starts at its OWN lead, the longer one first: the certifying lead never moves the plain
   * build, and the certifying variant is only armed (it then checks the slot is certifiable). The
   * skip for a pass that reaches the slot too late keeps the configured {@code prebuildMs / 2}, so
   * a long adaptive lead cannot cost a back-to-back leader slot its pre-build.
   */
  static void prebuildNextLeaderSlot(
      List<PoolProducer> pools,
      LeadershipScheduleProvider scheduleProvider,
      long nextSlot,
      Instant nextSlotStart,
      LoopClock clock,
      long slotLengthMs)
      throws InterruptedException {
    if (scheduleProvider == null) {
      return;
    }
    Optional<int[]> leaders = scheduleProvider.leadersAt(nextSlot);
    if (leaders.isEmpty()) {
      return;
    }
    for (int idx : leaders.get()) {
      if (idx < 0 || idx >= pools.size()) {
        continue;
      }
      ForgeBodyPrebuild prebuild = pools.get(idx).prebuild();
      if (prebuild == null || !prebuild.enabled()) {
        return; // the first elected pool is the one that forges; nothing to pre-build for it
      }
      long untilStartMs = Duration.between(clock.now(), nextSlotStart).toMillis();
      long base = prebuild.prebuildMs();
      if (untilStartMs < base / 2) {
        return;
      }
      // The adaptive leads (ForgePrebuildLead), each capped below one slot.
      long cap =
          slotLengthMs > 0 ? Math.max(base, slotLengthMs - SLOT_LEAD_MARGIN_MS) : Long.MAX_VALUE;
      long plainLead = Math.min(prebuild.leadMs(), cap);
      long certLead =
          prebuild.certifyingWired() ? Math.min(prebuild.certifyingLeadMs(), cap) : Long.MIN_VALUE;
      if (certLead > plainLead) {
        sleepToLead(clock, nextSlotStart, certLead);
        prebuild.armCertifying(nextSlot, nextSlotStart, clock::now);
      }
      sleepToLead(clock, nextSlotStart, plainLead);
      // The start and clock arm the item-4a re-arm (a no-op while its flag is off).
      prebuild.prebuild(nextSlot, nextSlotStart, clock::now);
      if (certLead != Long.MIN_VALUE && certLead <= plainLead) {
        sleepToLead(clock, nextSlotStart, certLead);
        prebuild.armCertifying(nextSlot, nextSlotStart, clock::now);
      }
      return;
    }
  }

  /** Sleep until {@code leadMs} before {@code start} (no sleep when that is already past). */
  private static void sleepToLead(LoopClock clock, Instant start, long leadMs)
      throws InterruptedException {
    long sleepMs = Duration.between(clock.now(), start).toMillis() - leadMs;
    if (sleepMs > 0) {
      clock.sleepMillis(sleepMs);
    }
  }

  /**
   * KE-1 (#179): warm every pool's KES key forward to {@code slot}'s period, so a subsequent {@code
   * produce()} for the same slot signs the already-evolved cached key with zero forge-path
   * evolution ({@code kes_evolve} → ~0). Each call is {@link ForgeLoop#warmKesKey}, which is
   * synchronized with the forge, forward-only, idempotent, and clamped to the opcert window — a
   * pure arithmetic no-op on every slot except the rare period boundary (and the first slot after a
   * cold start, whose one-time catch-up it moves off the forge-timing window and out of the
   * background-warm race). Pure (no I/O), so the invariant is unit-testable with stub pools.
   */
  static void warmPools(List<PoolProducer> pools, long slot) {
    for (PoolProducer pp : pools) {
      pp.loop().warmKesKey(slot);
    }
  }

  /**
   * The consolidated per-slot step: forge every pool that leads {@code clock}'s slot, returning
   * each pool's outcome (forged-or-not + its {@code produce()} nanos). {@code mayForge} is the
   * chain-level gate — identical for every pool, so it is checked ONCE here; a veto returns one
   * observable {@code CHAIN_VETO} outcome per pool and {@code produce()} is never called. Pure-ish
   * (no sleep, no I/O), so the "forge every leader, not just one" contract is unit-testable with
   * stub producers. (#104)
   */
  public static List<PoolForge> produceAll(
      List<PoolProducer> pools, Clock clock, BooleanSupplier mayForge) {
    if (mayForge != null && !mayForge.getAsBoolean()) {
      List<PoolForge> vetoed = new ArrayList<>(pools.size());
      for (PoolProducer pp : pools) {
        vetoed.add(
            new PoolForge(pp, Optional.empty(), 0L, BlockProducer.OutcomeReason.CHAIN_VETO, null));
      }
      return vetoed;
    }
    List<PoolForge> outcomes = new ArrayList<>(pools.size());
    for (PoolProducer pp : pools) {
      outcomes.add(produceOne(pp, clock, null));
    }
    return outcomes;
  }

  /**
   * Production variant: this node has one linear local chain, so one successful forge ends slot.
   */
  static List<PoolForge> produceAllForLocalSlot(
      List<PoolProducer> pools, Clock clock, BooleanSupplier mayForge) {
    List<PoolForge> outcomes = new ArrayList<>(pools.size());
    if (mayForge != null && !mayForge.getAsBoolean()) {
      for (PoolProducer pp : pools) {
        outcomes.add(
            new PoolForge(pp, Optional.empty(), 0L, BlockProducer.OutcomeReason.CHAIN_VETO, null));
      }
      return outcomes;
    }
    boolean forged = false;
    for (PoolProducer pp : pools) {
      if (forged) {
        outcomes.add(suppressed(pp, null));
      } else {
        PoolForge outcome = produceOne(pp, clock, null);
        outcomes.add(outcome);
        forged = outcome.forged().isPresent();
      }
    }
    return outcomes;
  }

  /**
   * The SCHEDULE-DRIVEN per-slot step (#75): forge only the pools the precomputed {@link
   * LeadershipSchedule} elected for this slot ({@code leaderIndices}), running {@code produce()} —
   * and thus the VRF cert computation — for those and <b>no others</b>. Non-elected pools get an
   * empty-forged outcome <em>without</em> a {@code produce()} call (no VRF), so the
   * announce-critical work is O(elected), <b>independent of pool count</b> — the fix for the ~7-20
   * ms serial-VRF batch (#104 forged the slot only after all ~20 pools' leader checks ran). The
   * returned list still has one entry per pool, in order, so the caller emits per-pool leadership
   * telemetry exactly as the live path does. {@code mayForge} is the chain-level gate, checked
   * ONCE; a veto returns per-pool outcomes, marking scheduled leaders as {@code FORGE_VETO} and
   * non-leaders as {@code NOT_LED}. Pure-ish (no sleep/I/O), so the no-VRF-batch contract is
   * unit-testable with stub producers.
   */
  public static List<PoolForge> produceScheduled(
      List<PoolProducer> pools, int[] leaderIndices, Clock clock, BooleanSupplier mayForge) {
    boolean[] elected = scheduledLeaders(pools.size(), leaderIndices);
    if (mayForge != null && !mayForge.getAsBoolean()) {
      List<PoolForge> vetoed = new ArrayList<>(pools.size());
      for (int i = 0; i < pools.size(); i++) {
        vetoed.add(
            new PoolForge(
                pools.get(i),
                Optional.empty(),
                0L,
                elected[i]
                    ? BlockProducer.OutcomeReason.FORGE_VETO
                    : BlockProducer.OutcomeReason.NOT_LED,
                elected[i]));
      }
      return vetoed;
    }
    List<PoolForge> outcomes = new ArrayList<>(pools.size());
    for (int i = 0; i < pools.size(); i++) {
      PoolProducer pp = pools.get(i);
      if (elected[i]) {
        outcomes.add(produceOne(pp, clock, true));
      } else {
        // NOT elected this slot: no produce(), no VRF. Report "did not lead" for telemetry parity.
        outcomes.add(
            new PoolForge(pp, Optional.empty(), 0L, BlockProducer.OutcomeReason.NOT_LED, false));
      }
    }
    return outcomes;
  }

  /** Schedule-driven production variant with the same one-local-block-per-slot invariant. */
  static List<PoolForge> produceScheduledForLocalSlot(
      List<PoolProducer> pools, int[] leaderIndices, Clock clock, BooleanSupplier mayForge) {
    boolean[] elected = scheduledLeaders(pools.size(), leaderIndices);
    if (mayForge != null && !mayForge.getAsBoolean()) {
      List<PoolForge> vetoed = new ArrayList<>(pools.size());
      for (int i = 0; i < pools.size(); i++) {
        vetoed.add(
            new PoolForge(
                pools.get(i),
                Optional.empty(),
                0L,
                elected[i]
                    ? BlockProducer.OutcomeReason.FORGE_VETO
                    : BlockProducer.OutcomeReason.NOT_LED,
                elected[i]));
      }
      return vetoed;
    }
    List<PoolForge> outcomes = new ArrayList<>(pools.size());
    boolean forged = false;
    for (int i = 0; i < pools.size(); i++) {
      PoolProducer pp = pools.get(i);
      if (!elected[i]) {
        outcomes.add(
            new PoolForge(pp, Optional.empty(), 0L, BlockProducer.OutcomeReason.NOT_LED, false));
      } else if (forged) {
        outcomes.add(suppressed(pp, true));
      } else {
        PoolForge outcome = produceOne(pp, clock, true);
        outcomes.add(outcome);
        forged = outcome.forged().isPresent();
      }
    }
    return outcomes;
  }

  private static PoolForge suppressed(PoolProducer pool, Boolean eligibleLed) {
    return new PoolForge(
        pool, Optional.empty(), 0L, BlockProducer.OutcomeReason.LOCAL_SLOT_SUPPRESSED, eligibleLed);
  }

  /**
   * A2: the locli per-slot leadership trace for a pool the schedule-driven pass did not send
   * through {@code produce()}. A pool that went through {@code produce()} already emitted its
   * {@code StartLeadershipCheck}, the context trio and the verdict from {@code ForgeLoop} —
   * re-emitting here would double-count the slot in locli — so this only fires when the pool's
   * producer did not run this slot ({@code lastSlot} is older) and forged nothing. The check, the
   * trio ({@code BlockContext} from the live tip, {@code LedgerState}, {@code LedgerView}) and the
   * verdict are the schedule-driven equivalents of the live path's lines, in upstream's order. The
   * verdict is the precomputed schedule's: the consolidated loop only elects the pools the schedule
   * names, and the schedule's election is bit-identical to the live forge's, so the check the forge
   * skipped is exactly this lookup. A no-schedule pass ({@code electedOrNull} null) emits nothing:
   * every pool ran the live VRF check there (or its leadership is unknown). Public for tests (the
   * consolidated loop is its only production caller).
   */
  public static void maybeEmitScheduleSkippedLeadership(
      long slot, boolean[] electedOrNull, List<PoolProducer> pools, PoolForge outcome) {
    if (electedOrNull == null || outcome.forged().isPresent()) {
      return;
    }
    if (outcome.pool().producer().lastSlot() == slot) {
      return;
    }
    int idx = pools.indexOf(outcome.pool());
    if (idx < 0 || idx >= electedOrNull.length) {
      return;
    }
    boolean elected = electedOrNull[idx];
    LocliTraceHookup.emit(() -> TraceEvents.forgeStartLeadershipCheck(slot));
    // F2: the per-slot forge context trio (BlockContext/LedgerState/LedgerView), in upstream's
    // order between the check and the verdict — the same lines the ForgeLoop leadership callback
    // emits on a produced slot, so locli sees the trio on every checked slot, not just led ones.
    // The verdict below is unchanged: the schedule's election for a pool that never ran produce().
    com.zw3rk.bean.node.ProducerWiring.emitForgeSlotContext(slot);
    LocliTraceHookup.emit(
        () -> elected ? TraceEvents.forgeNodeIsLeader(slot) : TraceEvents.forgeNodeNotLeader(slot));
  }

  /**
   * Adopt each appended block before emitting its isolated per-pool bookkeeping. Telemetry failures
   * may skip a row; local adoption failures cannot leave production running on stale derived state.
   */
  public static void emitOutcomesIsolated(
      long slot, List<PoolForge> outcomes, Consumer<PoolForge> perOutcome) {
    for (PoolForge pf : outcomes) {
      if (pf.forged().isPresent() && pf.pool().onForged() != null) {
        try {
          pf.pool().onForged().accept(pf.forged().orElseThrow());
        } catch (RuntimeException e) {
          if (!NodeFatal.failIfNodeWide("block-producer-local-adoption", e)) {
            NodeFatal.fail("block-producer-local-adoption", e);
          }
          // Also stop an unarmed harness or a returning test halter at the outer slot catch.
          throw new LocalAdoptionFailure(e);
        }
      }
      try {
        perOutcome.accept(pf);
      } catch (RuntimeException e) {
        if (NodeFatal.failIfNodeWide("block-producer-bookkeeping", e)) {
          throw e;
        }
        String poolId = pf.pool() != null ? String.valueOf(pf.pool().poolId()) : "?";
        LOG.log(
            System.Logger.Level.WARNING,
            String.format(
                "block producer: pool %s bookkeeping skipped at slot %d (pass continues): %s",
                poolId, slot, e));
      }
    }
  }

  private static final class LocalAdoptionFailure extends RuntimeException {
    private LocalAdoptionFailure(RuntimeException cause) {
      super("failed to adopt an appended local block", cause);
    }
  }

  private static boolean[] scheduledLeaders(int poolCount, int[] leaderIndices) {
    boolean[] elected = new boolean[poolCount];
    for (int idx : leaderIndices) {
      if (idx >= 0 && idx < elected.length) { // defensive: a schedule can only elect known pools
        elected[idx] = true;
      }
    }
    return elected;
  }

  private static PoolForge produceOne(PoolProducer pp, Clock clock, Boolean scheduledLeader) {
    pp.sigmaLookupNanos().set(0); // honest 0 if σ wasn't looked up this slot
    long produceStart = System.nanoTime();
    try {
      Optional<ForgeLoop.Forged> forged = pp.producer().produce(clock);
      BlockProducer.OutcomeReason reason = outcomeReason(pp, forged);
      return new PoolForge(
          pp,
          forged,
          System.nanoTime() - produceStart,
          reason,
          eligibleLed(reason, scheduledLeader));
    } catch (RuntimeException e) {
      if (NodeFatal.failIfNodeWide("block-producer-production", e)) {
        throw e;
      }
      return new PoolForge(
          pp,
          Optional.empty(),
          System.nanoTime() - produceStart,
          BlockProducer.OutcomeReason.EXCEPTION,
          scheduledLeader);
    }
  }

  private static BlockProducer.OutcomeReason outcomeReason(
      PoolProducer pp, Optional<ForgeLoop.Forged> forged) {
    if (forged.isPresent()) {
      return BlockProducer.OutcomeReason.FORGED;
    }
    BlockProducer.OutcomeReason producerReason = pp.producer().lastOutcomeReason();
    if (producerReason == BlockProducer.OutcomeReason.NO_ETA
        || producerReason == BlockProducer.OutcomeReason.NO_SIGMA
        || producerReason == BlockProducer.OutcomeReason.EMPTY_CHAIN_PAST_HORIZON) {
      return producerReason;
    }
    if (pp.loop() == null) {
      return producerReason;
    }
    ForgeLoop.ForgeDecision decision = pp.loop().lastDecision();
    if (decision.slot() != pp.producer().lastSlot()) {
      return producerReason;
    }
    return switch (decision.reason()) {
      case FORGED -> BlockProducer.OutcomeReason.FORGED;
      case KES_EXPIRED -> BlockProducer.OutcomeReason.KES_EXPIRED;
      case FORGE_VETO -> BlockProducer.OutcomeReason.FORGE_VETO;
      case TIP_MOVED -> BlockProducer.OutcomeReason.TIP_MOVED;
      case BLOCK_TOO_LARGE -> BlockProducer.OutcomeReason.BLOCK_TOO_LARGE;
      case ERA_NOT_FORGEABLE -> BlockProducer.OutcomeReason.ERA_NOT_FORGEABLE;
      case ALREADY_APPENDED -> BlockProducer.OutcomeReason.ALREADY_APPENDED;
      case NOT_LED -> producerReason;
    };
  }

  private static Boolean eligibleLed(BlockProducer.OutcomeReason reason, Boolean scheduledLeader) {
    if (scheduledLeader != null) {
      return scheduledLeader;
    }
    return switch (reason) {
      case FORGED,
          KES_EXPIRED,
          FORGE_VETO,
          TIP_MOVED,
          BLOCK_TOO_LARGE,
          ERA_NOT_FORGEABLE,
          ALREADY_APPENDED,
          EXCEPTION ->
          Boolean.TRUE;
      case NOT_LED -> Boolean.FALSE;
      case NO_ETA, NO_SIGMA, EMPTY_CHAIN_PAST_HORIZON, CHAIN_VETO, LOCAL_SLOT_SUPPRESSED -> null;
    };
  }

  /**
   * Emit one forged block's telemetry: the JFR {@code Forged} event, the {@link
   * com.zw3rk.bean.node.LatencyStats} samples, the forge-metrics CSV row, the {@code ⚒️ forged
   * block …} line. {@code now} is the slot's sampled wall-clock instant (for the {@code wake}
   * split); {@code produceNanos} is
   * how long this pool's {@code produce()} took (the {@code work} split). {@code producedAt} is the
   * announce instant (produce() completion) that anchors {@code total_ms} (#165).
   */
  private static void emitForgedMetrics(
      PoolProducer pp,
      ForgeLoop.Forged b,
      long produceNanos,
      Instant now,
      Instant producedAt,
      SlotClock slotClock,
      com.zw3rk.bean.node.LatencyStats latency,
      Path forgeCsv,
      Path stageDetailCsv,
      LeadershipScheduleProvider scheduleProvider,
      long maxBlockBodySize,
      ForgeTelemetrySink telemetry) {
    long produceMs = produceNanos / 1_000_000;
    // Total + wake are kept in NANOS (issue #148) so the forge-metrics CSV total_ms/wake_ms columns
    // carry sub-ms precision like every other timing column; the coarse ms locals below feed only
    // LatencyStats (a whole-ms summary) and the human-readable ⚒️ forged-block log line.
    long totalNanos = emitForged(b, slotClock, producedAt); // slot start → bytes ready (announce)
    long totalMs = totalNanos / 1_000_000;
    // Split the total: `wake` = how late the producer thread woke after the slot boundary (the
    // scheduling/jitter term); `work` = produce() itself (leadership VRF + KES sign + encode +
    // append, further broken down by ForgeLoop's per-stage line).
    long wakeNanos = Math.max(0, Duration.between(slotClock.startOf(b.slot()), now).toNanos());
    long wakeMs = wakeNanos / 1_000_000;
    // Attribute `work` (produceNanos): σ-lookup (timedSigma) + forgeSlot stages (ForgeLoop
    // side-channel) + a residual (nonce advance, mempool snapshot, dispatch). All from nanos so
    // sub-ms stages survive in the CSV; LatencyStats keeps the coarse ms summary.
    long sigmaNanos = pp.sigmaLookupNanos().get();
    ForgeLoop.StageTiming st = pp.loop().lastStageTiming();
    long residualNanos =
        Math.max(
            0,
            produceNanos
                - sigmaNanos
                - st.vrfNanos()
                - st.kesNanos()
                - st.encNanos()
                - st.appendNanos());
    latency.record("forge", totalMs, b.slot());
    latency.record("forge.wake", wakeMs, b.slot());
    latency.record("forge.work", produceMs, b.slot());
    latency.record("forge.sigma", sigmaNanos / 1_000_000, b.slot());
    latency.record("forge.kes", st.kesNanos() / 1_000_000, b.slot());
    latency.record("forge.append", st.appendNanos() / 1_000_000, b.slot());
    latency.record("forge.residual", residualNanos / 1_000_000, b.slot());
    // WP2/WP3b: the sibling stage-detail row — the VRF-cache status (the preprod cache-miss
    // diagnostic), the schedule-readiness snapshot for this slot, and the split KES/pre-sign
    // sub-stages. Sampled HERE on the forge thread (the side-channels + schedule reflect THIS
    // slot; the next slot would overwrite them), then written off-thread below.
    ForgeLoop.VrfCacheStatus vrfCacheStatus = pp.loop().lastVrfCacheStatus();
    long scheduleEpoch =
        scheduleProvider != null ? scheduleProvider.scheduleEpochOf(b.slot()) : -1L;
    boolean schedulePresent =
        scheduleProvider != null && scheduleProvider.schedulePresent(b.slot());
    boolean scheduleCovers = scheduleProvider != null && scheduleProvider.scheduleCovers(b.slot());
    boolean buildInflight = scheduleProvider != null && scheduleProvider.buildInFlight(b.slot());
    // The pre-built-body outcome of THIS forge (the cache's last consultation; the producer thread
    // is its only consumer, so it describes the block just forged).
    final String prebuiltStatus = pp.prebuild() == null ? "off" : pp.prebuild().lastStatus();
    // #141 (P0.3 announce-first): the two CSV appends + the ⚒️ forged-block line are
    // fire-and-forget
    // telemetry — route them through the SAME single-consumer FIFO drain the ForgeLoop forge log
    // uses, so they leave the block-producer thread yet stay in forge (submission) order: block N's
    // rows always land before block N+1's, and both CSV files stay mutually consistent per block.
    telemetry.submit(
        () -> {
          appendForgeCsv(
              forgeCsv,
              pp.poolId(),
              b,
              totalNanos,
              wakeNanos,
              produceNanos,
              sigmaNanos,
              st,
              residualNanos);
          appendStageDetailCsv(
              stageDetailCsv,
              pp.poolId(),
              b,
              vrfCacheStatus,
              scheduleEpoch,
              schedulePresent,
              scheduleCovers,
              buildInflight,
              st,
              maxBlockBodySize,
              prebuiltStatus);
          LOG.log(
              System.Logger.Level.INFO,
              String.format(
                  "⚒️  forged block %d at slot %d (wake %dms + work %dms = %dms after slot"
                      + " start), hash %s",
                  b.blockNo(),
                  b.slot(),
                  wakeMs,
                  produceMs,
                  totalMs,
                  HexFormat.of().formatHex(b.hash())));
        });
  }

  /**
   * #71 spin-to-boundary: millis to sleep before busy-spinning to the slot boundary — i.e. until
   * {@code preBoundaryMillis} before it, clamped to {@code >= 0} (a slot we are already inside the
   * spin window of, or late for, sleeps 0 and spins/forges at once). Pure (no clock) so the policy
   * is unit-testable; the busy-spin itself is wall-clock and shows up in {@code forge-metrics}
   * {@code wake_ms}.
   */
  static long sleepBeforeSpinMillis(long nowMillis, long boundaryMillis, long preBoundaryMillis) {
    return Math.max(0, boundaryMillis - preBoundaryMillis - nowMillis);
  }

  // --- bean.forge.* JFR emission (live-perf D9; free when no recording is active) ---

  private static void emitLeadership(long slot, PoolForge pf) {
    ForgeEvents.Leadership ev = new ForgeEvents.Leadership();
    if (ev.shouldCommit()) {
      ev.slot = slot;
      ev.forged = pf.forged().isPresent();
      ev.reason = reasonName(pf.reason());
      ev.eligibleLed = Boolean.TRUE.equals(pf.eligibleLed());
      ev.commit();
    }
  }

  /**
   * Emit the JFR event and return how late after the slot's start the forged bytes were ready, in
   * NANOS (issue #148 — so the forge-metrics {@code total_ms} column keeps its sub-ms precision;
   * the JFR event field stays whole ms as its schema requires).
   *
   * <p>#165 (FT2): the delay is measured to {@code producedAt} — the announce instant sampled when
   * {@code produce()} returned — NOT a fresh {@code Instant.now()} at the metrics-emit point. The
   * emit point runs after ~0.8 ms of post-work bookkeeping (emitLeadership, the led-slot CSV write,
   * adoptionLedger), so anchoring here made {@code total_ms} read late; the block was already
   * served during the append stage (announce-first, #141), so the announce instant is the honest
   * anchor.
   */
  public static long emitForged(ForgeLoop.Forged b, SlotClock slotClock, Instant producedAt) {
    long firstByteDelayNanos = Duration.between(slotClock.startOf(b.slot()), producedAt).toNanos();
    ForgeEvents.Forged ev = new ForgeEvents.Forged();
    if (ev.shouldCommit()) {
      ev.slot = b.slot();
      ev.blockNo = b.blockNo();
      ev.firstByteDelayMs = firstByteDelayNanos / 1_000_000; // timeliness (JFR schema is whole ms)
      ev.commit();
    }
    return firstByteDelayNanos;
  }
}
