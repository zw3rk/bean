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
package com.zw3rk.bean.node.relay;

import com.zw3rk.bean.node.DiffusionObserver;
import com.zw3rk.bean.node.DiffusionPath;
import com.zw3rk.bean.node.MetricsCsvPath;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/**
 * The relay fan-out diffusion timer (#99) — the relay-side mirror of the producer's {@link
 * com.zw3rk.bean.node.DiffusionTracker}. Wired per served connection via {@link
 * LoggingChainReader} → {@link DiffusionObserver}, it records, <b>per served block</b>, when the
 * relay <em>announces</em> the header to a peer (a ChainSync RollForward) and when peers
 * <em>pull</em> the block (BlockFetch) — split <b>external</b> (a real public pool) vs
 * <b>internal</b> (a fly-6PN swarm sibling) by the peer's classification ({@link
 * RelayPeerRegistry#isInternal}) — then flushes one row to {@code relay-diffusion-<net>.csv} after
 * a settle window. It is the fan-out counterpart to the #96 {@code ext-parked} gauge: that gauge
 * says <em>how many</em> external peers are parked at the tip; this says <em>when</em> the relay
 * announced each block and <em>when</em> external vs swarm peers actually pulled it, so a churning
 * external peer that connects but never fetches is visible.
 *
 * <p>The relay never forges, so — unlike {@code DiffusionTracker}, whose entries open on the
 * producer's {@code register(forgedHash)} — an entry here opens on the <b>first event</b> the
 * recorder sees for a block hash (an announce in the overwhelming common case; a bare pull
 * otherwise, so a peer fetching a block whose header it already knew is not lost). Every timing is
 * relative to that first-seen instant; {@code first_seen_iso} is the absolute wall-clock anchor
 * that lets the relay's fan-out events be laid onto the SAME timeline as the producer's
 * forge→diffusion (join by {@code hash}). See {@code scripts/forge-plots.R} (the relay fan-out
 * overlay) and {@code lode/plan/relay-metrics-tracking.md}.
 *
 * <p><b>Memory (256 MB box).</b> Self-bounding: an entry leaves the map on flush (a per-block
 * virtual-thread timer {@link #flushAfterMillis} after it opened), with a {@link #MAX_TRACKED}
 * backstop that evicts the oldest. Each entry holds only a handful of counters + first-wins
 * timestamps, so the resident footprint is bounded by the number of in-flight (un-flushed) blocks,
 * not by peer or history count.
 *
 * <p><b>Thread-safety.</b> {@code onAnnounce}/{@code onPull} run on many peer-serving virtual
 * threads; counters are atomics and each first-wins timestamp is a CAS, so no lock is held on the
 * hot path. Times use {@link System#nanoTime()} (monotonic) so all serve threads share one
 * timeline. Best-effort: a CSV write failure is logged and swallowed — telemetry never breaks
 * diffusion.
 */
public final class RelayDiffusionRecorder implements DiffusionObserver, AutoCloseable {

  private static final int MAX_TRACKED = 512; // backstop; entries normally leave on flush
  private static final long DEFAULT_FLUSH_MS = 30_000;
  // Network-scoped default so co-resident networks write SEPARATE files
  // (relay-diffusion-<network>.csv), overridable verbatim with -Dbean.relay.diffusion.csv.
  static final String CSV_PROPERTY = "bean.relay.diffusion.csv";
  static final String CSV_BASE = "relay-diffusion.csv";
  // 16 columns. All *_ms are milliseconds from first_seen (the entry-open instant, ≈ first
  // announce);
  // an absent value is blank (R reads it as NA). first_seen_iso + hash join a relay row onto the
  // producer's forge-diffusion-<net>.csv (which carries forged_iso + hash) for the same-timeline
  // overlay. ext_announce_ms/int_announce_ms are APPENDED at the end (never inserted mid-header) —
  // scripts/relay-reach-sample.sh reads this CSV POSITIONALLY, so every existing column index must
  // never move.
  static final String CSV_HEADER =
      "first_seen_iso,slot,hash,announce_ms,ext_announces,int_announces,"
          + "n_pulls,ext_pulls,int_pulls,first_pull_ms,first_pull_class,first_pull_peer,"
          + "ext_first_pull_ms,int_first_pull_ms,ext_announce_ms,int_announce_ms\n";

  private final Map<String, Entry> entries = new ConcurrentHashMap<>();
  private final LongSupplier nowNanos;
  private final Consumer<String> csvSink;
  private final long flushAfterMillis;
  private final boolean autoFlush;
  // Resolved (network-scoped) file the default appender writes to; unused when a sink is injected.
  private final Path csvPath;

  /**
   * Production: nanoTime clock, append to the network-scoped {@code relay-diffusion-<network>.csv}
   * (overridable with {@code -Dbean.relay.diffusion.csv}), 30s settle window.
   */
  public RelayDiffusionRecorder(String network) {
    this(System::nanoTime, null, DEFAULT_FLUSH_MS, true, network);
  }

  /**
   * Test seam: inject the clock + row sink and disable the timer so flushes are explicit. A null
   * {@code csvSink} uses the default file appender. With an injected sink the on-disk path is never
   * used, so the network is irrelevant here.
   */
  RelayDiffusionRecorder(
      LongSupplier nowNanos, Consumer<String> csvSink, long flushAfterMillis, boolean autoFlush) {
    this(nowNanos, csvSink, flushAfterMillis, autoFlush, null);
  }

  private RelayDiffusionRecorder(
      LongSupplier nowNanos,
      Consumer<String> csvSink,
      long flushAfterMillis,
      boolean autoFlush,
      String network) {
    this.nowNanos = nowNanos;
    this.csvPath = MetricsCsvPath.fromProperty(CSV_PROPERTY, network, CSV_BASE);
    this.csvSink = csvSink != null ? csvSink : this::appendToFile;
    this.flushAfterMillis = flushAfterMillis;
    this.autoFlush = autoFlush;
  }

  // Both the legacy 3-arg and the path-aware 4-arg overrides route to the same recorders; the serve
  // DiffusionPath is irrelevant here (the ext/int split is derived purely from the peer label — the
  // real client IP #96 recovers), so a RELAY_EGRESS-tagged peer is classified by its address, not
  // the path.
  @Override
  public void onAnnounce(byte[] blockHash, long slot, String peer) {
    recordAnnounce(blockHash, slot, peer);
  }

  @Override
  public void onAnnounce(byte[] blockHash, long slot, String peer, DiffusionPath path) {
    recordAnnounce(blockHash, slot, peer);
  }

  @Override
  public void onPull(byte[] blockHash, long slot, String peer) {
    recordPull(blockHash, slot, peer);
  }

  @Override
  public void onPull(byte[] blockHash, long slot, String peer, DiffusionPath path) {
    recordPull(blockHash, slot, peer);
  }

  private void recordAnnounce(byte[] blockHash, long slot, String peer) {
    long t =
        nowNanos.getAsLong(); // read once so an announce that OPENS the entry lands at ms 0.000
    Entry e = open(HexFormat.of().formatHex(blockHash), slot, t);
    if (RelayPeerRegistry.isInternal(peer)) {
      e.intAnnounces.incrementAndGet();
      e.intAnnounceNanos.compareAndSet(Long.MIN_VALUE, t); // first INTERNAL announce wins
    } else {
      e.extAnnounces.incrementAndGet();
      e.extAnnounceNanos.compareAndSet(Long.MIN_VALUE, t); // first EXTERNAL announce wins
    }
    e.announceNanos.compareAndSet(Long.MIN_VALUE, t); // first announce overall wins
  }

  private void recordPull(byte[] blockHash, long slot, String peer) {
    long t = nowNanos.getAsLong();
    Entry e = open(HexFormat.of().formatHex(blockHash), slot, t);
    boolean internal = RelayPeerRegistry.isInternal(peer);
    e.nPulls.incrementAndGet();
    if (internal) {
      e.intPulls.incrementAndGet();
      e.intFirstPullNanos.compareAndSet(Long.MIN_VALUE, t);
    } else {
      e.extPulls.incrementAndGet();
      e.extFirstPullNanos.compareAndSet(Long.MIN_VALUE, t);
    }
    // First pull overall (any class) wins → stamp its class + real IP. Only the CAS winner writes
    // the class/peer, so they always describe the block's first fetcher.
    if (e.firstPullNanos.compareAndSet(Long.MIN_VALUE, t)) {
      e.firstPullClass = internal ? "int" : "ext";
      e.firstPullPeer = RelayPeerRegistry.hostKey(peer); // strip the ephemeral :port → the real IP
    }
  }

  /**
   * Open (or return) the entry for {@code key}, anchoring its first-seen instant at {@code tNow}.
   */
  private Entry open(String key, long slot, long tNow) {
    Entry e =
        entries.computeIfAbsent(
            key,
            k -> {
              Entry ne = new Entry(slot, tNow, Instant.now());
              if (autoFlush) {
                scheduleFlush(k);
              }
              return ne;
            });
    if (entries.size() > MAX_TRACKED) {
      evictOldest();
    }
    return e;
  }

  /** Flush the entry for {@code key} (if still tracked) and stop tracking it. Idempotent. */
  void flush(String key) {
    Entry e = entries.remove(key);
    if (e == null) {
      return; // already flushed
    }
    csvSink.accept(
        csvRow(
            e.openIso.toString(),
            e.slot,
            key,
            rel(e.announceNanos.get(), e.openNanos),
            e.extAnnounces.get(),
            e.intAnnounces.get(),
            e.nPulls.get(),
            e.extPulls.get(),
            e.intPulls.get(),
            rel(e.firstPullNanos.get(), e.openNanos),
            e.firstPullClass,
            e.firstPullPeer,
            rel(e.extFirstPullNanos.get(), e.openNanos),
            rel(e.intFirstPullNanos.get(), e.openNanos),
            rel(e.extAnnounceNanos.get(), e.openNanos),
            rel(e.intAnnounceNanos.get(), e.openNanos)));
  }

  /**
   * Milliseconds of {@code nanos} after {@code openNanos}; NaN (⇒ blank) when unset. Clamped ≥0.
   */
  private static double rel(long nanos, long openNanos) {
    return nanos == Long.MIN_VALUE ? Double.NaN : Math.max(0.0, (nanos - openNanos) / 1e6);
  }

  /**
   * Build one CSV row. Pure + package-private so the R-loadable format is unit-testable. A {@code
   * NaN} time or a null class/peer is written as an empty field (R reads it as NA); the three
   * announce/pull counts are always numbers. {@code extAnnounceMs}/{@code intAnnounceMs} are
   * APPENDED last — see the {@link #CSV_HEADER} column-order note.
   */
  static String csvRow(
      String firstSeenIso,
      long slot,
      String hashHex,
      double announceMs,
      int extAnnounces,
      int intAnnounces,
      int nPulls,
      int extPulls,
      int intPulls,
      double firstPullMs,
      String firstPullClass,
      String firstPullPeer,
      double extFirstPullMs,
      double intFirstPullMs,
      double extAnnounceMs,
      double intAnnounceMs) {
    return new StringBuilder(192)
        .append(firstSeenIso)
        .append(',')
        .append(slot)
        .append(',')
        .append(hashHex)
        .append(',')
        .append(num(announceMs))
        .append(',')
        .append(extAnnounces)
        .append(',')
        .append(intAnnounces)
        .append(',')
        .append(nPulls)
        .append(',')
        .append(extPulls)
        .append(',')
        .append(intPulls)
        .append(',')
        .append(num(firstPullMs))
        .append(',')
        .append(firstPullClass == null ? "" : firstPullClass)
        .append(',')
        .append(firstPullPeer == null ? "" : firstPullPeer)
        .append(',')
        .append(num(extFirstPullMs))
        .append(',')
        .append(num(intFirstPullMs))
        .append(',')
        .append(num(extAnnounceMs))
        .append(',')
        .append(num(intAnnounceMs))
        .append('\n')
        .toString();
  }

  private static String num(double ms) {
    return Double.isNaN(ms) ? "" : String.format(Locale.ROOT, "%.3f", ms);
  }

  /** Start a per-block virtual-thread timer that flushes {@code key} after the settle window. */
  private void scheduleFlush(String key) {
    Thread.ofVirtual()
        .name("relay-diffusion-flush-" + key)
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

  /** Evict the oldest-opened tracked entry (backstop only; entries normally leave on flush). */
  private void evictOldest() {
    entries.entrySet().stream()
        .min((x, y) -> Long.compare(x.getValue().openNanos, y.getValue().openNanos))
        .ifPresent(oldest -> entries.remove(oldest.getKey()));
  }

  // Instance-scoped (each recorder owns its csvPath); flushes are serialized per recorder.
  private synchronized void appendToFile(String row) {
    try {
      if (!Files.exists(csvPath) || Files.size(csvPath) == 0) {
        Files.writeString(
            csvPath, CSV_HEADER, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
      }
      Files.writeString(csvPath, row, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
    } catch (IOException e) {
      System.err.println("relay-diffusion csv: append failed: " + e);
    }
  }

  /** Flush every still-tracked block (so shutdown does not lose in-flight rows). Idempotent. */
  @Override
  public void close() {
    for (String key : new ArrayList<>(entries.keySet())) {
      flush(key);
    }
  }

  private static final class Entry {
    final long slot;
    final long openNanos; // the first-seen instant (announce or pull) — the per-block t0
    final Instant openIso; // absolute wall-clock anchor for the forge-timeline correlation
    final AtomicInteger extAnnounces = new AtomicInteger();
    final AtomicInteger intAnnounces = new AtomicInteger();
    final AtomicInteger nPulls = new AtomicInteger();
    final AtomicInteger extPulls = new AtomicInteger();
    final AtomicInteger intPulls = new AtomicInteger();
    final AtomicLong announceNanos = new AtomicLong(Long.MIN_VALUE); // first announce (first-wins)
    final AtomicLong firstPullNanos = new AtomicLong(Long.MIN_VALUE); // first pull overall
    final AtomicLong extFirstPullNanos = new AtomicLong(Long.MIN_VALUE);
    final AtomicLong intFirstPullNanos = new AtomicLong(Long.MIN_VALUE);
    final AtomicLong extAnnounceNanos = new AtomicLong(Long.MIN_VALUE); // first EXTERNAL announce
    final AtomicLong intAnnounceNanos = new AtomicLong(Long.MIN_VALUE); // first INTERNAL announce
    volatile String firstPullClass; // set once by the first-pull CAS winner
    volatile String firstPullPeer; // the real IP of the block's first fetcher

    Entry(long slot, long openNanos, Instant openIso) {
      this.slot = slot;
      this.openNanos = openNanos;
      this.openIso = openIso;
    }
  }
}
