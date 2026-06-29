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
      boolean spinToBoundary,
      long spinPreBoundaryMillis,
      com.zw3rk.bean.node.LatencyStats latency,
      BooleanSupplier running) {
    // Network-scoped forge-metrics path (forge-metrics-<network>.csv unless -Dbean.forge.csv is
    // set). Resolved once per run and captured by the producer thread below.
    final Path forgeCsv =
        com.zw3rk.bean.node.MetricsCsvPath.fromProperty(
            FORGE_CSV_PROPERTY, network, FORGE_CSV_BASE);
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
    ForgeService service = new ForgeService(loop, slotClock, pendingTxs);
    // σ-lookup telemetry (perf D9): wrap the caller's sigmaForEpoch to record its own duration, so
    // the producer can attribute the upstream (pre-forgeSlot) part of produce() — the σ lookup
    // streams the whole pool distribution, the suspected ~25ms chunk. One producer thread per pool
    // calls produce() sequentially, so the last recorded value pairs with the just-produced block.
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
    // #73: warm the KES key OFF the forge path. A fresh key is generated at the opcert's period on
    // every start; the first forge would otherwise evolve it forward to the current period — the
    // one-time ~30 ms `kes` catch-up seen on a just-restarted node. Pre-pay it on a background
    // thread
    // (warmKesKey is synchronized with forgeSlot, so a concurrent leadership check just waits it
    // out).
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
    // Wake-jitter fix (#65): run the per-slot producer on a DEDICATED PLATFORM thread, not a
    // virtual one. The loop sleeps to each slot boundary; on a virtual thread the unpark queues
    // behind bean's hundreds of other VTs (peers × ChainSync/BlockFetch/KeepAlive/serve) waiting
    // for a carrier, so it woke ~57 ms late under load (measured 47 % of forge latency). A platform
    // thread is scheduled directly by the OS — Thread.sleep wakes within scheduler granularity
    // (~1-5 ms). One per pool (≤20) is cheap; it does CPU + brief I/O, never a fan-out, so it never
    // needs the VT scaling. No busy-spin (20 pools spinning every slot would burn cores for a
    // sub-ms gain); revisit a spin-to-boundary only if forge-metrics wake_ms stays high.
    Thread t =
        Thread.ofPlatform()
            .name("block-producer")
            .start(
                () -> {
                  System.out.printf(
                      "⚒️  block producer started (pool cold key %s…, protocol %d.%d)%n",
                      poolId.substring(0, Math.min(16, poolId.length())),
                      protocolMajor,
                      BlockForge.BEAN_PROTOCOL_MINOR);
                  while (running.getAsBoolean()) {
                    try {
                      Instant now = Instant.now();
                      Clock clock = Clock.fixed(now, ZoneOffset.UTC);
                      // G3 enforce-prep: only forge when the tip is forgeable (mayForge). In
                      // monitor
                      // mode mayForge logs an advisory but still returns true; in enforce mode it
                      // returns false when bean's header validation rejected the tip — so the
                      // producer never builds on a tip bean considers illegitimately produced. The
                      // slot is still slept through, so the loop stays aligned to slot boundaries.
                      if (mayForge == null || mayForge.getAsBoolean()) {
                        sigmaLookupNanos.set(0); // honest 0 if σ wasn't looked up this slot
                        long produceStart = System.nanoTime();
                        Optional<ForgeLoop.Forged> forged = producer.produce(clock);
                        long produceNanos = System.nanoTime() - produceStart;
                        long produceMs = produceNanos / 1_000_000;
                        // bean.forge.* (live-perf D9): a per-slot leadership outcome and, when we
                        // led, how late after slot start the block's bytes were ready.
                        emitLeadership(slotClock.currentSlot(clock), forged.isPresent());
                        forged.ifPresent(
                            b -> {
                              long totalMs = emitForged(b, slotClock); // slot start → bytes ready
                              // Split the total: `wake` = how late the producer thread woke after
                              // the slot boundary (the scheduling/jitter term we suspect
                              // dominates);
                              // `work` = produce() itself (leadership VRF + KES sign + encode +
                              // append, further broken down by ForgeLoop's per-stage line).
                              long wakeMs =
                                  Math.max(
                                      0,
                                      Duration.between(slotClock.startOf(b.slot()), now)
                                          .toMillis());
                              // Attribute `work` (produceNanos): σ-lookup (timedSigma) + forgeSlot
                              // stages (ForgeLoop side-channel) + a residual (nonce advance,
                              // mempool
                              // snapshot, dispatch). All from nanos so sub-ms stages survive in the
                              // CSV; LatencyStats keeps the coarse ms summary.
                              long sigmaNanos = sigmaLookupNanos.get();
                              ForgeLoop.StageTiming st = loop.lastStageTiming();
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
                              latency.record(
                                  "forge.append", st.appendNanos() / 1_000_000, b.slot());
                              latency.record("forge.residual", residualNanos / 1_000_000, b.slot());
                              appendForgeCsv(
                                  forgeCsv,
                                  poolId,
                                  b,
                                  totalMs,
                                  wakeMs,
                                  produceNanos,
                                  sigmaNanos,
                                  st,
                                  residualNanos);
                              System.out.printf(
                                  "⚒️  forged block %d at slot %d (wake %dms + work %dms ="
                                      + " %dms after slot start), hash %s%n",
                                  b.blockNo(),
                                  b.slot(),
                                  wakeMs,
                                  produceMs,
                                  totalMs,
                                  HexFormat.of().formatHex(b.hash()));
                              // Drain the mempool of exactly the txs this block carried (or any
                              // other post-forge hook). The snapshot the pendingTxs supplier
                              // captured for THIS forge tick is what onForged removes, so it
                              // stays precise: the loop is single-threaded, ChainDb.addBlock
                              // already rejected a same-slot rival, and by the next slot the
                              // drained txs are gone — no double-include across bean's pools.
                              if (onForged != null) {
                                onForged.accept(b);
                              }
                            });
                      }
                      long slot = slotClock.currentSlot(clock);
                      Instant nextBoundary = slotClock.startOf(slot + 1);
                      if (spinToBoundary) {
                        // #71: sleep to spinPreBoundaryMillis BEFORE the boundary, then busy-spin
                        // the remainder for a precise wakeup — removing the Thread.sleep overshoot
                        // from `wake`. The pre-boundary window must exceed the sleep jitter (~12 ms
                        // on darwin-2), else the sleep itself overshoots the boundary and the spin
                        // never engages. Recompute from a FRESH now (produce() consumed time).
                        long sleepMs =
                            sleepBeforeSpinMillis(
                                Instant.now().toEpochMilli(),
                                nextBoundary.toEpochMilli(),
                                spinPreBoundaryMillis);
                        if (sleepMs > 0) {
                          Thread.sleep(sleepMs);
                        }
                        long remainingNanos =
                            Duration.between(Instant.now(), nextBoundary).toNanos();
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
    return t;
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
