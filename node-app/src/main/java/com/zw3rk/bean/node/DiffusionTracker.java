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

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.function.IntSupplier;
import java.util.function.LongSupplier;

/**
 * Measures how fast a block we forge reaches the network. The producer {@link #register}s each
 * forged block (by hash); the serve paths then call {@link #onAnnounce} when we roll its header
 * forward to a peer over ChainSync and {@link #onPull} when a peer pulls the whole block over
 * BlockFetch (wired via {@code LoggingChainReader} → {@link DiffusionObserver}). For each block it
 * records, relative to the forge instant, the <b>first announce</b> and the <b>first up to 10
 * pulls</b>, then writes one row to {@code forge-diffusion.csv} after a settle window.
 *
 * <p>Why a settle window: announce lands within milliseconds but pulls trickle in over seconds, so
 * a block's row is flushed {@code flushAfterMillis} after it was forged (a per-block virtual-thread
 * timer) — long enough to capture the fast fan-out we care about, after which late pulls are
 * dropped. The map is self-bounding (entries removed on flush) with a hard cap as a backstop.
 *
 * <p>Thread-safe: {@code onAnnounce}/{@code onPull} run on many peer-serving virtual threads;
 * announce is a first-wins CAS and pulls are appended under the entry's lock. Times use {@link
 * System#nanoTime()} (monotonic, JVM-wide) so producer and serve threads share one timeline.
 * Best-effort: a CSV write failure is logged and swallowed — telemetry never breaks diffusion.
 */
public final class DiffusionTracker implements DiffusionObserver {

  static final int MAX_PULLS = 10;
  private static final int MAX_TRACKED = 256; // backstop; entries normally leave on flush
  // #102: bound on early (pre-register) announces stashed by hash — mostly non-forged catch-up
  // serves that are never registered, so cap it and evict oldest-first.
  private static final int MAX_PENDING_ANNOUNCE = 512;
  private static final long DEFAULT_FLUSH_MS = 30_000;
  // Network-scoped default so a preview and a preprod producer on the same host write SEPARATE
  // files (forge-diffusion-<network>.csv) instead of intermixing into one — overridable verbatim
  // with -Dbean.diffusion.csv. Resolved per-instance (the network is only known at construction),
  // not in a static field, so two trackers in one JVM could even target different files.
  static final String DIFFUSION_CSV_PROPERTY = "bean.diffusion.csv";
  static final String DIFFUSION_CSV_BASE = "forge-diffusion.csv";
  // #48: ready_consumers is a TRAILING column (appended at the end, after pull10_ms) so older rows
  // written before this build — and the live producer until it is redeployed — still parse: a
  // reader that selects by column name simply ignores it, and a positional reader of the first 16
  // fields is unaffected. It carries the parked-at-tip consumer count sampled at the forge instant.
  static final String CSV_HEADER =
      "forged_iso,slot,block_no,hash,announce_ms,n_pulls,"
          + "pull1_ms,pull2_ms,pull3_ms,pull4_ms,pull5_ms,"
          + "pull6_ms,pull7_ms,pull8_ms,pull9_ms,pull10_ms,ready_consumers\n";

  private final Map<String, Entry> entries = new ConcurrentHashMap<>();
  // #102: announce times that arrived BEFORE register() — the append→serve race (ForgeLoop appends
  // the block, making it servable, before the producer registers it here). Keyed by hash,
  // backfilled
  // onto the entry the moment the forged block is registered, so the announce timing isn't lost.
  private final Map<String, Long> pendingAnnounce = new ConcurrentHashMap<>();
  private final LongSupplier nowNanos;
  private final Consumer<String> csvSink;
  private final long flushAfterMillis;
  // The resolved CSV path this tracker's default file-appender writes to (network-scoped unless a
  // -D override is set). Unused when an explicit csvSink is injected (the test seam).
  private final Path csvPath;
  private final boolean autoFlush;
  // #48: samples the count of consumers parked at our tip, read at the forge instant (register) so
  // ready_consumers reflects readiness WHEN we forged, not seconds later at flush. Default returns
  // -1 ("unknown / not wired") which renders as a blank column — so the tracker stays decoupled
  // from ConsumerRegistry (it only needs an int) and an un-wired tracker behaves as before.
  private final IntSupplier readyConsumers;

  /**
   * Production: nanoTime clock, append to the network-scoped {@code forge-diffusion-<network>.csv}
   * (overridable with {@code -Dbean.diffusion.csv}), 30s settle window.
   */
  public DiffusionTracker(String network) {
    this(System::nanoTime, null, DEFAULT_FLUSH_MS, true, () -> -1, network);
  }

  /**
   * Production with consumer-readiness wired: as {@link #DiffusionTracker(String)} but {@code
   * readyConsumers} (e.g. {@code registry::parkedAtTipCount}) is sampled at each forge to populate
   * the {@code ready_consumers} column (#48).
   */
  public DiffusionTracker(IntSupplier readyConsumers, String network) {
    this(System::nanoTime, null, DEFAULT_FLUSH_MS, true, readyConsumers, network);
  }

  /**
   * Test seam: inject the clock and the row sink, and disable the timer so flushes are explicit. A
   * null {@code csvSink} uses the default file appender. Readiness is unknown (blank column). With
   * an injected sink the on-disk path is never used, so the network is irrelevant here.
   */
  DiffusionTracker(
      LongSupplier nowNanos, Consumer<String> csvSink, long flushAfterMillis, boolean autoFlush) {
    this(nowNanos, csvSink, flushAfterMillis, autoFlush, () -> -1, null);
  }

  /** As above, plus the readiness sampler (for the {@code ready_consumers} column, #48). */
  DiffusionTracker(
      LongSupplier nowNanos,
      Consumer<String> csvSink,
      long flushAfterMillis,
      boolean autoFlush,
      IntSupplier readyConsumers) {
    this(nowNanos, csvSink, flushAfterMillis, autoFlush, readyConsumers, null);
  }

  /** Full constructor: as above plus the {@code --network} used to scope the default CSV path. */
  DiffusionTracker(
      LongSupplier nowNanos,
      Consumer<String> csvSink,
      long flushAfterMillis,
      boolean autoFlush,
      IntSupplier readyConsumers,
      String network) {
    this.nowNanos = nowNanos;
    this.csvPath = MetricsCsvPath.fromProperty(DIFFUSION_CSV_PROPERTY, network, DIFFUSION_CSV_BASE);
    this.csvSink = csvSink != null ? csvSink : this::appendToFile;
    this.flushAfterMillis = flushAfterMillis;
    this.autoFlush = autoFlush;
    this.readyConsumers = readyConsumers;
  }

  /** Begin tracking a freshly forged block. Call right after the block's bytes are ready. */
  public void register(byte[] hash, long slot, long blockNo) {
    String key = HexFormat.of().formatHex(hash);
    // #48: sample the parked-at-tip consumer count NOW (the forge instant), freezing it on the
    // entry — readiness at the moment we forged, not at flush seconds later.
    Entry e =
        new Entry(
            slot, blockNo, key, Instant.now(), nowNanos.getAsLong(), readyConsumers.getAsInt());
    // #102 race fix: the block is servable the instant ForgeLoop appends it — BEFORE this register
    // —
    // so a tip-following peer's RollForward can fire onAnnounce first (it stashed the time by
    // hash).
    // Backfill it here so the announce is captured (the symptom was announce recorded for ~1/36
    // forges, pulls fine). A stash arriving before register clamps to the forge instant in flush.
    Long early = pendingAnnounce.remove(key);
    if (early != null) {
      e.announceNanos.set(early);
    }
    entries.put(key, e);
    if (entries.size() > MAX_TRACKED) {
      evictOldest();
    }
    if (autoFlush) {
      Thread.ofVirtual()
          .name("diffusion-flush-" + slot)
          .start(
              () -> {
                try {
                  Thread.sleep(flushAfterMillis);
                } catch (InterruptedException ie) {
                  Thread.currentThread().interrupt();
                  return;
                }
                flush(key);
              });
    }
  }

  @Override
  public void onAnnounce(byte[] blockHash, long slot, String peer) {
    String key = HexFormat.of().formatHex(blockHash);
    Entry e = entries.get(key);
    if (e != null) {
      e.announceNanos.compareAndSet(Long.MIN_VALUE, nowNanos.getAsLong()); // first announce wins
      return;
    }
    // #102: the header may be served before register() runs for a freshly-forged block (append
    // races register). Stash the first announce by hash; register() backfills it. Bounded — most
    // stashed hashes are non-forged catch-up serves that are never registered, so evict oldest.
    if (pendingAnnounce.size() >= MAX_PENDING_ANNOUNCE) {
      var it = pendingAnnounce.keySet().iterator();
      if (it.hasNext()) {
        it.next();
        it.remove();
      }
    }
    pendingAnnounce.putIfAbsent(key, nowNanos.getAsLong());
  }

  @Override
  public void onPull(byte[] blockHash, long slot, String peer) {
    Entry e = entries.get(HexFormat.of().formatHex(blockHash));
    if (e == null) {
      return;
    }
    long t = nowNanos.getAsLong();
    synchronized (e.pullNanos) {
      if (e.pullNanos.size() < MAX_PULLS) {
        e.pullNanos.add(t);
      }
    }
  }

  /** Emit the row for {@code key} (if still tracked) and stop tracking it. Idempotent. */
  void flush(String key) {
    Entry e = entries.remove(key);
    if (e == null) {
      return; // already flushed
    }
    long a = e.announceNanos.get();
    // #102: a backfilled announce (served before register) can predate the register-captured forge
    // instant by microseconds — clamp to 0 (it was served essentially at forge), never negative.
    double announceMs = a == Long.MIN_VALUE ? Double.NaN : Math.max(0.0, (a - e.forgeNanos) / 1e6);
    List<Long> pulls;
    synchronized (e.pullNanos) {
      pulls = new ArrayList<>(e.pullNanos);
    }
    Collections.sort(pulls); // ascending arrival order (defensive against concurrent appends)
    double[] pullMs = new double[pulls.size()];
    for (int i = 0; i < pulls.size(); i++) {
      pullMs[i] = (pulls.get(i) - e.forgeNanos) / 1e6;
    }
    csvSink.accept(
        diffusionCsvRow(
            e.forgedAt.toString(),
            e.slot,
            e.blockNo,
            e.hashHex,
            announceMs,
            pullMs,
            e.readyConsumers));
  }

  /**
   * Build one CSV row. Pure + package-private so the R-loadable format is unit-testable. A {@code
   * NaN} announce or absent pull is written as an empty field (R reads it as NA).
   */
  static String diffusionCsvRow(
      String forgedIso,
      long slot,
      long blockNo,
      String hashHex,
      double announceMs,
      double[] pullMs,
      int readyConsumers) {
    StringBuilder sb = new StringBuilder(176);
    sb.append(forgedIso)
        .append(',')
        .append(slot)
        .append(',')
        .append(blockNo)
        .append(',')
        .append(hashHex)
        .append(',')
        .append(Double.isNaN(announceMs) ? "" : String.format(Locale.ROOT, "%.3f", announceMs))
        .append(',')
        .append(pullMs.length);
    for (int i = 0; i < MAX_PULLS; i++) {
      sb.append(',');
      if (i < pullMs.length) {
        sb.append(String.format(Locale.ROOT, "%.3f", pullMs[i]));
      }
    }
    // #48: trailing ready_consumers. A negative value (unknown / not wired) ⇒ blank, so the row is
    // identical to the pre-#48 format plus one empty field — older tooling reads it as NA.
    sb.append(',');
    if (readyConsumers >= 0) {
      sb.append(readyConsumers);
    }
    return sb.append('\n').toString();
  }

  /** Evict the oldest-forged tracked entry (backstop only; entries normally leave on flush). */
  private void evictOldest() {
    entries.entrySet().stream()
        .min((x, y) -> Long.compare(x.getValue().forgeNanos, y.getValue().forgeNanos))
        .ifPresent(oldest -> entries.remove(oldest.getKey()));
  }

  // Instance-scoped (each tracker owns its csvPath); flushes are serialized per tracker.
  private synchronized void appendToFile(String row) {
    try {
      if (!Files.exists(csvPath) || Files.size(csvPath) == 0) {
        Files.writeString(
            csvPath, CSV_HEADER, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
      }
      Files.writeString(csvPath, row, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
    } catch (IOException e) {
      System.err.println("forge-diffusion csv: append failed: " + e);
    }
  }

  private static final class Entry {
    final long slot;
    final long blockNo;
    final String hashHex;
    final Instant forgedAt;
    final long forgeNanos;
    final int readyConsumers; // #48: parked-at-tip count frozen at the forge instant (-1 = unknown)
    final AtomicLong announceNanos = new AtomicLong(Long.MIN_VALUE);
    final List<Long> pullNanos = new ArrayList<>(); // guarded by itself; capped at MAX_PULLS

    Entry(
        long slot,
        long blockNo,
        String hashHex,
        Instant forgedAt,
        long forgeNanos,
        int readyConsumers) {
      this.slot = slot;
      this.blockNo = blockNo;
      this.hashHex = hashHex;
      this.forgedAt = forgedAt;
      this.forgeNanos = forgeNanos;
      this.readyConsumers = readyConsumers;
    }
  }
}
