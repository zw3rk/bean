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

import com.zw3rk.bean.consensus.BlockForge;
import com.zw3rk.bean.consensus.ForgeLoop;
import com.zw3rk.bean.consensus.SlotClock;
import com.zw3rk.bean.crypto.sodium.SodiumVrf;
import com.zw3rk.bean.ledger.conway.PraosNonces;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.node.EpochSchedule;
import com.zw3rk.bean.node.perf.jfr.ForgeEvents;
import com.zw3rk.bean.storage.ChainDb;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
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
import java.util.function.LongFunction;
import java.util.function.Supplier;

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

  private ProducerService() {}

  // --- forge-metrics CSV (perf D9; R-loadable, one row per forged block) ---
  // No mutable static field: the file on disk is the only state. The path is NETWORK-SCOPED by
  // default — forge-metrics-<network>.csv — so a preview and a preprod producer on the same host
  // write SEPARATE files instead of intermixing into one; an explicit -Dbean.forge.csv overrides it
  // verbatim. Resolved per-run inside start() (the network is a runtime arg), then threaded to the
  // appender, so there is no class-load-time global path.
  static final String FORGE_CSV_PROPERTY = "bean.forge.csv";
  static final String FORGE_CSV_BASE = "forge-metrics.csv";
  private static final String FORGE_CSV_HEADER =
      "ts_iso,slot,block_no,pool,total_ms,wake_ms,work_ms,sigma_ms,vrf_ms,kes_ms,enc_ms,"
          + "append_ms,residual_ms,hash\n";
  // Forge events are rare (one per led slot, all pools share the file), so a coarse lock is fine.
  private static final Object FORGE_CSV_LOCK = new Object();

  /**
   * Build one CSV row (sub-ms stages as fractional ms from nanos). Pure + package-private so the
   * exact R-loadable format is unit-testable without touching the filesystem; {@code tsIso} is
   * injected for determinism.
   */
  static String forgeCsvRow(
      String tsIso,
      String poolId,
      ForgeLoop.Forged b,
      long totalMs,
      long wakeMs,
      long produceNanos,
      long sigmaNanos,
      ForgeLoop.StageTiming st,
      long residualNanos) {
    return String.format(
        Locale.ROOT,
        "%s,%d,%d,%s,%d,%d,%.3f,%.3f,%.3f,%.3f,%.3f,%.3f,%.3f,%s\n",
        tsIso,
        b.slot(),
        b.blockNo(),
        poolId.substring(0, Math.min(16, poolId.length())),
        totalMs,
        wakeMs,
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
      long totalMs,
      long wakeMs,
      long produceNanos,
      long sigmaNanos,
      ForgeLoop.StageTiming st,
      long residualNanos) {
    String row =
        forgeCsvRow(
            Instant.now().toString(),
            poolId,
            b,
            totalMs,
            wakeMs,
            produceNanos,
            sigmaNanos,
            st,
            residualNanos);
    synchronized (FORGE_CSV_LOCK) {
      try {
        if (!Files.exists(forgeCsv) || Files.size(forgeCsv) == 0) {
          Files.writeString(
              forgeCsv, FORGE_CSV_HEADER, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        }
        Files.writeString(forgeCsv, row, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
      } catch (IOException e) {
        System.err.println("forge-metrics csv: append failed: " + e);
      }
    }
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
    synchronized (FORGE_RESTARTS_LOCK) {
      try {
        if (!Files.exists(restartsCsv) || Files.size(restartsCsv) == 0) {
          Files.writeString(
              restartsCsv,
              FORGE_RESTARTS_HEADER,
              StandardOpenOption.CREATE,
              StandardOpenOption.APPEND);
        }
        Files.writeString(restartsCsv, row, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
      } catch (IOException e) {
        System.err.println("forge-restarts csv: append failed: " + e);
      }
    }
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
   * Start the producer thread. {@code seedNonces}/{@code seedEpoch} come from the snapshot (the
   * producer evolves them as it forges); {@code sigmaForEpoch} yields this pool's σ for an epoch
   * (the live ledger tracker on a real network; a fixed value on a sole-pool devnet); {@code
   * protocolMajor} is the chain's enacted major (the minor is the bean fingerprint). {@code
   * pendingTxs} supplies each block's body (drawn from the mempool — empty list ⇒ empty block);
   * {@code onForged} (nullable) runs after each forged block, e.g. to drain the mempool of the txs
   * it carried so they are not re-forged. {@code mayForge} (nullable, checked each slot before
   * forging) gates production on the tip being forgeable — it returns false when bean's header
   * validation rejected the current tip (G3 enforce-prep), so the producer never builds on a tip
   * bean considers illegitimately produced; null ⇒ always forge.
   *
   * <p>{@code network} (preview/preprod/mainnet) scopes the forge-metrics CSV by default —
   * forge-metrics-&lt;network&gt;.csv — so co-hosted producers don't intermix; {@code
   * -Dbean.forge.csv} still overrides verbatim.
   *
   * @return the producer thread (already started)
   */
  public static Thread start(
      String network,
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
      Supplier<List<com.zw3rk.bean.ledger.conway.RawTx>> pendingTxs,
      Consumer<ForgeLoop.Forged> onForged,
      LongFunction<Ratio> sigmaForEpoch,
      BlockProducer.FollowEpochNonce followEpochNonce,
      BooleanSupplier mayForge,
      java.util.function.LongPredicate forgeableGate,
      java.util.function.LongFunction<Optional<byte[]>> leiosCertSource,
      boolean spinToBoundary,
      long spinPreBoundaryMillis,
      com.zw3rk.bean.node.LatencyStats latency,
      BooleanSupplier running) {
    // Single-pool convenience: build the one pool and drive it on the shared consolidated runner,
    // so
    // there is exactly one producer code path (the multi-pool node and this wrapper share it).
    PoolProducer pool =
        buildPoolProducer(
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
            leiosCertSource);
    // A single pool never pays the multi-pool serial-VRF batch, so it needs no precomputed schedule
    // (null ⇒ the live per-slot path). The schedule optimization is wired only for the multi-pool
    // node (ProducerWiring), where the ~7-20 ms batch of 20 pools' VRF checks was the announce lag.
    return runConsolidated(
        List.of(pool),
        network,
        slotClock,
        mayForge,
        null,
        spinToBoundary,
        spinPreBoundaryMillis,
        latency,
        forgeCsvPath(network),
        protocolMajor,
        running);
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
      Consumer<ForgeLoop.Forged> onForged) {}

  /**
   * The outcome of one pool in a single consolidated slot step: the pool, what it forged (empty
   * when it did not lead), and how long its {@code produce()} took (for the forge-metrics work
   * split).
   */
  public record PoolForge(
      PoolProducer pool, Optional<ForgeLoop.Forged> forged, long produceNanos) {}

  /**
   * Build one pool's forge state — everything {@link #start} does <em>except</em> spawning the
   * runner thread: the {@link ForgeLoop} (with the leader-only forgeable gate installed if any),
   * the {@link ForgeService} (built with leap-logging OFF — the consolidated runner logs leaps
   * once), the σ-lookup telemetry wrapper, the {@link BlockProducer}, and the off-path KES warm-up.
   * The result is handed to {@link #runConsolidated}, which drives any number of pools from ONE
   * shared platform thread (#104).
   */
  public static PoolProducer buildPoolProducer(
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
      Supplier<List<com.zw3rk.bean.ledger.conway.RawTx>> pendingTxs,
      Consumer<ForgeLoop.Forged> onForged,
      LongFunction<Ratio> sigmaForEpoch,
      BlockProducer.FollowEpochNonce followEpochNonce,
      java.util.function.LongPredicate forgeableGate,
      java.util.function.LongFunction<Optional<byte[]>> leiosCertSource) {
    SodiumVrf.KeyPair vrf = new SodiumVrf.KeyPair(keys.vrfVerificationKey(), keys.vrfSecretKey());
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
            BlockForge.BEAN_PROTOCOL_MINOR);
    // #137: install the leader-only forgeable gate (the event-driven late-spin) on this pool's
    // loop. Consulted inside forgeSlot AFTER leadership, so it runs only on slots bean leads — the
    // one point with that knowledge. null ⇒ veto OFF ⇒ the loop's default always-true gate.
    if (forgeableGate != null) {
      loop.setForgeableGate(forgeableGate);
    }
    // M9 T2.6 (Leios): install the certificate source so a forged Dijkstra RB embeds a ready quorum
    // certificate (within its inclusion deadline) in body segment 4. null ⇒ the ForgeLoop's default
    // always-empty source ⇒ a CBOR-null leios_cert (the pre-Leios behaviour, flag off).
    if (leiosCertSource != null) {
      loop.setLeiosCertSource(leiosCertSource);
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
        .start(
            () -> {
              try {
                int evolved = loop.warmKesKey(slotClock.currentSlot(Clock.systemUTC()));
                if (evolved > 0) {
                  System.out.printf(
                      "🔥 KES key warmed: %d period(s) pre-evolved (pool %s…) — first forge skips"
                          + " the catch-up%n",
                      evolved, poolId.substring(0, Math.min(16, poolId.length())));
                }
              } catch (RuntimeException e) {
                System.err.println("KES warm-up skipped: " + e);
              }
            });
    return new PoolProducer(producer, loop, poolId, sigmaLookupNanos, onForged);
  }

  /**
   * Log a pool's KES opcert standing — at boot, on each KES-period rollover (the periodic ~hourly
   * check in {@link #runConsolidated}), and on every forged block in the run-up (ForgeLoop's ⚒️
   * line) — so an expired or soon-to-expire opcert surfaces from the logs BEFORE it silently stops
   * forging. {@code why} labels the trigger. This closes the gap that hid the preprod KES expiry for
   * ~55 days: the only prior KES signal was the per-led-slot skip, which a non-leading pool (or one
   * not yet at a leader slot) never emits.
   */
  private static void logKesStatus(ForgeLoop loop, long slot, String label, String why) {
    ForgeLoop.KesStatus ks = loop.kesStatus(slot);
    if (ks.expired()) {
      System.out.printf(
          "🔑 [kes] pool=%s (%s) ✗ OPCERT EXPIRED — keyPeriod=%d outside [0,%d); this pool CANNOT"
              + " forge until the opcert is re-issued%n",
          label, why, ks.keyPeriod(), ks.maxPeriods());
    } else if (ks.expiringSoon()) {
      System.out.printf(
          "🔑 [kes] pool=%s (%s) ⚠ opcert expiring in %d period(s) (~%.0f days) — rotate before it"
              + " stops forging%n",
          label, why, ks.periodsRemaining(), ks.periodsRemaining() * 1.5);
    } else {
      System.out.printf(
          "🔑 [kes] pool=%s (%s) opcert ok — %d/%d periods used, %d (~%.0f days) left%n",
          label,
          why,
          ks.keyPeriod(),
          ks.maxPeriods(),
          ks.periodsRemaining(),
          ks.periodsRemaining() * 1.5);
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
      BooleanSupplier running) {
    // Wake-jitter fix (#65): a DEDICATED PLATFORM thread (not a virtual one). The loop sleeps to
    // each
    // slot boundary; on a virtual thread the unpark queues behind bean's hundreds of other VTs
    // (peers × ChainSync/BlockFetch/KeepAlive/serve) waiting for a carrier, so it woke ~57 ms late
    // under load. A platform thread is scheduled directly by the OS (~1-5 ms granularity). #104:
    // ONE
    // such thread now serves ALL pools — never per-pool — so 40 platform threads no longer contend.
    return Thread.ofPlatform()
        .name("block-producer")
        .start(
            () -> {
              System.out.printf(
                  "⚒️  block producer started (%d pool(s) on %s, protocol %d.%d)%n",
                  pools.size(), network, protocolMajor, BlockForge.BEAN_PROTOCOL_MINOR);
              long lastSlot = -1; // #104: loop-level leap tracking (one shared thread, one tracker)
              // Periodic KES-expiry surfacing: re-check ~hourly so an opcert at/near its end shows in
              // the logs throughout the run-up — not silently (the preprod failure). Single-threaded
              // loop ⇒ a plain map is fine. expiring-soon re-logs once per KES period (escalating);
              // expired re-logs every check (forging is broken until rotated).
              long nextKesCheck = 0;
              java.util.Map<String, Integer> kesWarnedPeriod = new java.util.HashMap<>();
              while (running.getAsBoolean()) {
                try {
                  Instant now = Instant.now();
                  Clock clock = Clock.fixed(now, ZoneOffset.UTC);
                  long slot = slotClock.currentSlot(clock);
                  // #104 LOOP-LEVEL leap detection (ONCE for all pools): the shared thread drives
                  // every pool, so the warning belongs here, not per pool. A leap means the loop
                  // stalled past a boundary and consumed slot(s) un-evaluated — possibly an
                  // uncontested leader slot, silently lost. The per-pool services count their own
                  // leaps (skippedSlots) but were built logLeaps=false to avoid N duplicate lines.
                  long leaped = ForgeService.slotsLeaped(lastSlot, slot);
                  if (leaped > 0) {
                    System.err.printf(
                        "⚠ forge loop leaped %d→%d — %d slot(s) [%d..%d] never evaluated (an"
                            + " uncontested leader slot in this gap is silently lost; #104)%n",
                        lastSlot, slot, leaped, lastSlot + 1, slot - 1);
                  }
                  lastSlot = slot;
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
                  // ⇒ forge ONLY the elected pool(s), skipping the per-slot VRF batch for the rest;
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
                  List<PoolForge> outcomes =
                      scheduled.isPresent()
                          ? produceScheduled(pools, scheduled.get(), clock, mayForge)
                          : produceAll(pools, clock, mayForge);
                  for (PoolForge pf : outcomes) {
                    // bean.forge.* (live-perf D9): a per-slot, per-pool leadership outcome (the
                    // same
                    // one event each pool's own thread used to emit), and the forge metrics when
                    // led.
                    emitLeadership(slot, pf.forged().isPresent());
                    pf.forged()
                        .ifPresent(
                            b ->
                                emitForgedMetrics(
                                    pf.pool(),
                                    b,
                                    pf.produceNanos(),
                                    now,
                                    slotClock,
                                    latency,
                                    forgeCsv));
                  }
                  // ONE shared sleep/spin to the next slot boundary for all pools.
                  Instant nextBoundary = slotClock.startOf(slot + 1);
                  if (spinToBoundary) {
                    // #71: sleep to spinPreBoundaryMillis BEFORE the boundary, then busy-spin the
                    // remainder for a precise wakeup — removing the Thread.sleep overshoot from
                    // `wake`. The pre-boundary window must exceed the sleep jitter (~12 ms on
                    // darwin-2), else the sleep itself overshoots and the spin never engages.
                    // Recompute from a FRESH now (the produce pass consumed time).
                    long sleepMs =
                        sleepBeforeSpinMillis(
                            Instant.now().toEpochMilli(),
                            nextBoundary.toEpochMilli(),
                            spinPreBoundaryMillis);
                    if (sleepMs > 0) {
                      Thread.sleep(sleepMs);
                    }
                    long remainingNanos = Duration.between(Instant.now(), nextBoundary).toNanos();
                    if (remainingNanos > 0) {
                      long deadline = System.nanoTime() + remainingNanos;
                      while (System.nanoTime() < deadline) {
                        Thread.onSpinWait();
                      }
                    }
                  } else {
                    long sleepMs = Math.max(1, Duration.between(now, nextBoundary).toMillis());
                    Thread.sleep(sleepMs);
                  }
                } catch (InterruptedException e) {
                  Thread.currentThread().interrupt();
                  return;
                } catch (RuntimeException e) {
                  // Never let one slot's failure kill the producer loop.
                  System.err.println("block producer: slot skipped on error: " + e);
                }
              }
            });
  }

  /**
   * The consolidated per-slot step: forge every pool that leads {@code clock}'s slot, returning
   * each pool's outcome (forged-or-not + its {@code produce()} nanos). {@code mayForge} is the
   * chain-level gate — identical for every pool, so it is checked ONCE here; a veto returns an
   * empty list and {@code produce()} is never called for any pool. Pure-ish (no sleep, no I/O), so
   * the "forge every leader, not just one" contract is unit-testable with stub producers. (#104)
   */
  public static List<PoolForge> produceAll(
      List<PoolProducer> pools, Clock clock, BooleanSupplier mayForge) {
    if (mayForge != null && !mayForge.getAsBoolean()) {
      return List.of();
    }
    List<PoolForge> outcomes = new ArrayList<>(pools.size());
    for (PoolProducer pp : pools) {
      pp.sigmaLookupNanos().set(0); // honest 0 if σ wasn't looked up this slot
      long produceStart = System.nanoTime();
      Optional<ForgeLoop.Forged> forged = pp.producer().produce(clock);
      outcomes.add(new PoolForge(pp, forged, System.nanoTime() - produceStart));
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
   * ONCE; a veto returns an empty list (no pool forges), matching {@link #produceAll}. Pure-ish (no
   * sleep/I/O), so the no-VRF-batch contract is unit-testable with stub producers.
   */
  public static List<PoolForge> produceScheduled(
      List<PoolProducer> pools, int[] leaderIndices, Clock clock, BooleanSupplier mayForge) {
    if (mayForge != null && !mayForge.getAsBoolean()) {
      return List.of();
    }
    boolean[] elected = new boolean[pools.size()];
    for (int idx : leaderIndices) {
      if (idx >= 0 && idx < elected.length) { // defensive: a schedule can only elect known pools
        elected[idx] = true;
      }
    }
    List<PoolForge> outcomes = new ArrayList<>(pools.size());
    for (int i = 0; i < pools.size(); i++) {
      PoolProducer pp = pools.get(i);
      if (elected[i]) {
        pp.sigmaLookupNanos().set(0); // honest 0 if σ wasn't looked up this slot
        long produceStart = System.nanoTime();
        Optional<ForgeLoop.Forged> forged = pp.producer().produce(clock);
        outcomes.add(new PoolForge(pp, forged, System.nanoTime() - produceStart));
      } else {
        // NOT elected this slot: no produce(), no VRF. Report "did not lead" for telemetry parity.
        outcomes.add(new PoolForge(pp, Optional.empty(), 0L));
      }
    }
    return outcomes;
  }

  /**
   * Emit one forged block's telemetry: the JFR {@code Forged} event, the {@link
   * com.zw3rk.bean.node.LatencyStats} samples, the forge-metrics CSV row, the {@code ⚒️
   * forged block …} line, and the post-forge {@code onForged} hook (e.g. the mempool drain). {@code
   * now} is the slot's sampled wall-clock instant (for the {@code wake} split); {@code
   * produceNanos} is how long this pool's {@code produce()} took (the {@code work} split).
   */
  private static void emitForgedMetrics(
      PoolProducer pp,
      ForgeLoop.Forged b,
      long produceNanos,
      Instant now,
      SlotClock slotClock,
      com.zw3rk.bean.node.LatencyStats latency,
      Path forgeCsv) {
    long produceMs = produceNanos / 1_000_000;
    long totalMs = emitForged(b, slotClock); // slot start → bytes ready
    // Split the total: `wake` = how late the producer thread woke after the slot boundary (the
    // scheduling/jitter term); `work` = produce() itself (leadership VRF + KES sign + encode +
    // append, further broken down by ForgeLoop's per-stage line).
    long wakeMs = Math.max(0, Duration.between(slotClock.startOf(b.slot()), now).toMillis());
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
    appendForgeCsv(
        forgeCsv, pp.poolId(), b, totalMs, wakeMs, produceNanos, sigmaNanos, st, residualNanos);
    System.out.printf(
        "⚒️  forged block %d at slot %d (wake %dms + work %dms = %dms after slot start), hash %s%n",
        b.blockNo(), b.slot(), wakeMs, produceMs, totalMs, HexFormat.of().formatHex(b.hash()));
    // Drain the mempool of exactly the txs this block carried (or any other post-forge hook). The
    // snapshot the pendingTxs supplier captured for THIS forge tick is what onForged removes, so it
    // stays precise: the loop is single-threaded, ChainDb.addBlock already rejected a same-slot
    // rival, and by the next slot the drained txs are gone — no double-include across bean's pools.
    if (pp.onForged() != null) {
      pp.onForged().accept(b);
    }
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

  private static void emitLeadership(long slot, boolean forged) {
    ForgeEvents.Leadership ev = new ForgeEvents.Leadership();
    if (ev.shouldCommit()) {
      ev.slot = slot;
      ev.forged = forged;
      ev.commit();
    }
  }

  /** Emit the JFR event and return how late after the slot's start the forged bytes were ready. */
  private static long emitForged(ForgeLoop.Forged b, SlotClock slotClock) {
    long firstByteDelayMs = Duration.between(slotClock.startOf(b.slot()), Instant.now()).toMillis();
    ForgeEvents.Forged ev = new ForgeEvents.Forged();
    if (ev.shouldCommit()) {
      ev.slot = b.slot();
      ev.blockNo = b.blockNo();
      ev.firstByteDelayMs = firstByteDelayMs; // timeliness
      ev.commit();
    }
    return firstByteDelayMs;
  }
}
