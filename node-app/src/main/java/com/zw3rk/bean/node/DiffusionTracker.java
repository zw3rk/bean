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

import com.zw3rk.bean.network.mux.NodeFatal;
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
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.function.IntSupplier;
import java.util.function.LongSupplier;
import java.util.function.ToDoubleFunction;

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
 *
 * <p><b>Path buckets (A1).</b> Each event carries a {@link DiffusionPath}. Events on the relay
 * egress ({@link DiffusionPath#RELAY_EGRESS}) are recorded separately from the direct-peer paths
 * and written to the trailing {@code relay_announce_ms}/{@code relay_n_pulls} columns; every other
 * path (including a legacy 3-arg call with no path) feeds the original direct-peer columns. So the
 * relay egress that had no diffusion hooks is now attributed without disturbing the direct columns.
 */
public final class DiffusionTracker implements DiffusionObserver {

  private static final System.Logger LOG = System.getLogger(DiffusionTracker.class.getName());

  static final int MAX_PULLS = 10;
  private static final int MAX_TRACKED = 256; // backstop; entries normally leave on flush
  // #102: bound on early (pre-register) announces stashed by hash — mostly non-forged catch-up
  // serves that are never registered, so cap it and evict oldest-first.
  private static final int MAX_PENDING_ANNOUNCE = 512;
  // FAD-16: same race exists for BlockFetch pulls. Bound the stash separately so non-forged
  // catch-up range serves cannot grow memory unbounded before any producer register() appears.
  private static final int MAX_PENDING_PULL = 512;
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
  // A1: relay_announce_ms + relay_n_pulls are two MORE trailing columns (after ready_consumers),
  // breaking out the relay-egress serve path (producer → fly relay). The legacy announce_ms/n_pulls
  // columns keep carrying only the direct-peer paths, so pre-A1 rows and consumers still parse
  // byte-for-byte; a relay-only forge — which used to log announce=blank,n_pulls=0 while the block
  // LANDED — now records a non-zero relay metric. See lode/plan/relay-metrics-tracking.md §A.
  // P3.2 (6.1): distinct_pulls + first_external_pull_ms are two FURTHER trailing columns (after
  // relay_n_pulls) that measure REACH per block — how many DISTINCT external SPO peers pulled it,
  // and how fast the first external pull arrived. "External" excludes the relay-egress link and the
  // 10.2.0.1 WireGuard producer↔relay tunnel (see isExternalPeer), so a block that only reached our
  // own relay/tunnel reads distinct_pulls=0 even though relay_n_pulls>0 — the honest network-reach
  // signal the diffusion RCA needed. Both trail every earlier column, so pre-P3.2 positional/named
  // readers are byte-for-byte unaffected. See
  // lode/plan/forge-adoption-diffusion-improvement-plan.md
  // §P3.2 (6.1).
  static final String CSV_HEADER =
      "forged_iso,slot,block_no,hash,announce_ms,n_pulls,"
          + "pull1_ms,pull2_ms,pull3_ms,pull4_ms,pull5_ms,"
          + "pull6_ms,pull7_ms,pull8_ms,pull9_ms,pull10_ms,ready_consumers,"
          + "relay_announce_ms,relay_n_pulls,distinct_pulls,first_external_pull_ms\n";

  // #170 (Lat-2): the per-PULL detail sibling. The block-per-row forge-diffusion CSV records WHEN
  // pulls landed (pull1_ms..pull10_ms) but not WHO pulled or the RTT to them, so a ~70–200 ms
  // announce→first-pull gap couldn't be attributed (fly relay egress vs a direct SPO vs an outbound
  // swarm peer) or decomposed into network RTT vs the peer's fetch-decision latency. This is a
  // SEPARATE file (many rows per block, one per pull), so every existing forge-diffusion column and
  // consumer is byte-for-byte unchanged. Columns per pull: the block anchor (forged_iso/slot/
  // block_no/hash), the forge-relative pull_ms, the puller identity (peer label), rtt_ms (from the
  // shared per-peer RttTracker, #49 — blank when that peer has no probed sample, e.g. an inbound
  // responder-side peer we never dial), and the classified path (relay|ext|swarm|internal|unknown,
  // see classifyPullPath). See lode/plan/relay-metrics-tracking.md + task #170.
  static final String PULL_DETAIL_CSV_BASE = "forge-pull-detail.csv";

  static final String PULL_DETAIL_CSV_HEADER =
      "forged_iso,slot,block_no,hash,pull_ms,peer,rtt_ms,path\n";

  private static final long STASH_SLOT_WINDOW = 2_160L;

  private final Map<String, Entry> entries = new ConcurrentHashMap<>();
  // #102: announce times that arrived BEFORE register() — the append→serve race (ForgeLoop appends
  // the block, making it servable, before the producer registers it here). Keyed by hash,
  // backfilled
  // onto the entry the moment the forged block is registered, so the announce timing isn't lost.
  private final Map<String, Long> pendingAnnounce = boundedStash(MAX_PENDING_ANNOUNCE);
  // A1: the same append→register race, for the relay-egress bucket (the producer serving the relay
  // the header before it registers the forged block). Kept in its own map so a direct AND a relay
  // announce can both be stashed for one block; both are backfilled on register.
  private final Map<String, Long> pendingRelayAnnounce = boundedStash(MAX_PENDING_ANNOUNCE);
  // FAD-16: pre-register pulls are backfilled like announces. The samples keep first-ten timings;
  // the count tracks all pulls so the CSV denominator is not silently capped at 10.
  private final Map<String, PendingPulls> pendingPull = boundedStash(MAX_PENDING_PULL);
  private final Map<String, PendingPulls> pendingRelayPull = boundedStash(MAX_PENDING_PULL);
  private final java.util.concurrent.atomic.AtomicLong highestObservedSlot =
      new java.util.concurrent.atomic.AtomicLong(Long.MIN_VALUE);

  private static <V> Map<String, V> boundedStash(int maxEntries) {
    return java.util.Collections.synchronizedMap(
        new java.util.LinkedHashMap<>(maxEntries * 2, 0.75f, false) {
          @Override
          protected boolean removeEldestEntry(Map.Entry<String, V> eldest) {
            return size() > maxEntries;
          }
        });
  }

  private final LongSupplier nowNanos;
  private final Consumer<String> csvSink;
  // #170: the per-pull detail row sink (its own file, forge-pull-detail-<net>.csv) and the RTT
  // lookup. rttMillisForPeer maps a puller's LABEL (e.g. "outbound:1.2.3.4:3001") to its RTT in
  // millis, sourced from the shared KeepAlive RttTracker (#49) — returning Double.NaN when that
  // peer
  // has no probed sample. The tracker never MEASURES an RTT itself (it has no probe channel); it
  // only reads the value the follower's KeepAlive prover already recorded, so the value decomposes
  // the announce→pull gap without adding any network I/O. Default is "always unknown" (NaN), so an
  // un-wired tracker leaves rtt_ms blank rather than fabricating one.
  private final Consumer<String> pullDetailSink;
  private final ToDoubleFunction<String> rttMillisForPeer;
  private final long flushAfterMillis;
  // The resolved CSV path this tracker's default file-appender writes to (network-scoped unless a
  // -D override is set). Unused when an explicit csvSink is injected (the test seam).
  private final Path csvPath;
  // #170: the per-pull detail file (sibling of csvPath in the same directory,
  // forge-pull-detail-<net>.csv). Unused when an explicit pullDetailSink is injected.
  private final Path pullDetailPath;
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
    this(System::nanoTime, null, DEFAULT_FLUSH_MS, true, () -> -1, network, null, null);
  }

  /**
   * Production with consumer-readiness wired: as {@link #DiffusionTracker(String)} but {@code
   * readyConsumers} (e.g. {@code registry::parkedAtTipCount}) is sampled at each forge to populate
   * the {@code ready_consumers} column (#48).
   */
  public DiffusionTracker(IntSupplier readyConsumers, String network) {
    this(System::nanoTime, null, DEFAULT_FLUSH_MS, true, readyConsumers, network, null, null);
  }

  /**
   * Production with consumer-readiness AND the per-peer RTT view wired (#170). {@code
   * rttMillisForPeer} maps a puller's connection label to its RTT in millis (from the shared
   * KeepAlive {@link com.zw3rk.bean.network.protocols.keepalive.RttTracker}, #49), returning
   * {@link Double#NaN} for a peer with no probed sample. It is read at each pull to populate the
   * {@code rtt_ms} column of {@code forge-pull-detail-<net>.csv} — the tracker never measures an
   * RTT itself, so this decomposes the announce→pull gap without any extra network I/O.
   */
  public DiffusionTracker(
      IntSupplier readyConsumers, ToDoubleFunction<String> rttMillisForPeer, String network) {
    this(
        System::nanoTime,
        null,
        DEFAULT_FLUSH_MS,
        true,
        readyConsumers,
        network,
        null,
        rttMillisForPeer);
  }

  /**
   * Test seam: inject the clock and the row sink, and disable the timer so flushes are explicit. A
   * null {@code csvSink} uses the default file appender. Readiness is unknown (blank column). With
   * an injected sink the on-disk path is never used, so the network is irrelevant here.
   */
  DiffusionTracker(
      LongSupplier nowNanos, Consumer<String> csvSink, long flushAfterMillis, boolean autoFlush) {
    this(nowNanos, csvSink, flushAfterMillis, autoFlush, () -> -1, null, null, null);
  }

  /** As above, plus the readiness sampler (for the {@code ready_consumers} column, #48). */
  DiffusionTracker(
      LongSupplier nowNanos,
      Consumer<String> csvSink,
      long flushAfterMillis,
      boolean autoFlush,
      IntSupplier readyConsumers) {
    this(nowNanos, csvSink, flushAfterMillis, autoFlush, readyConsumers, null, null, null);
  }

  /**
   * Test seam for the #170 per-pull detail: inject the clock, the main-row sink, the pull-detail
   * sink, and the RTT view. Auto-flush off (explicit flushes). No file is ever touched. The RTT
   * view stands in for the shared {@link
   * com.zw3rk.bean.network.protocols.keepalive.RttTracker}.
   */
  static DiffusionTracker forTest(
      LongSupplier nowNanos,
      Consumer<String> csvSink,
      Consumer<String> pullDetailSink,
      long flushAfterMillis,
      boolean autoFlush,
      ToDoubleFunction<String> rttMillisForPeer) {
    return new DiffusionTracker(
        nowNanos,
        csvSink,
        flushAfterMillis,
        autoFlush,
        () -> -1,
        null,
        pullDetailSink,
        rttMillisForPeer);
  }

  /**
   * Full constructor: as above plus the {@code --network} used to scope the default CSV path, the
   * per-pull detail sink (#170) and the per-peer RTT view (#170). A {@code null} {@code
   * pullDetailSink} means: use the file appender when this is a production tracker (no injected
   * {@code csvSink}), else a no-op (so a test injecting only a main-row sink never writes a detail
   * file). A {@code null} {@code rttMillisForPeer} means "RTT always unknown" (blank column).
   */
  DiffusionTracker(
      LongSupplier nowNanos,
      Consumer<String> csvSink,
      long flushAfterMillis,
      boolean autoFlush,
      IntSupplier readyConsumers,
      String network,
      Consumer<String> pullDetailSink,
      ToDoubleFunction<String> rttMillisForPeer) {
    this.nowNanos = nowNanos;
    this.csvPath = MetricsCsvPath.fromProperty(DIFFUSION_CSV_PROPERTY, network, DIFFUSION_CSV_BASE);
    // The detail file is a sibling of the (network-scoped) diffusion CSV, in the same directory, so
    // R derives it the same way it derives the other siblings (forge-*-<net>.csv).
    this.pullDetailPath = MetricsCsvPath.sibling(csvPath, network, PULL_DETAIL_CSV_BASE);
    this.csvSink = csvSink != null ? csvSink : this::appendToFile;
    this.pullDetailSink =
        pullDetailSink != null
            ? pullDetailSink
            : (csvSink != null ? row -> {} : this::appendPullDetailToFile);
    this.rttMillisForPeer = rttMillisForPeer != null ? rttMillisForPeer : peer -> Double.NaN;
    this.flushAfterMillis = flushAfterMillis;
    this.autoFlush = autoFlush;
    this.readyConsumers = readyConsumers;
  }

  /** Begin tracking a freshly forged block. Call right after the block's bytes are ready. */
  public void register(byte[] hash, long slot, long blockNo) {
    observeSlot(slot);
    String key = HexFormat.of().formatHex(hash);
    // #48: sample the parked-at-tip consumer count NOW (the forge instant), freezing it on the
    // entry — readiness at the moment we forged, not at flush seconds later.
    Entry e =
        new Entry(
            slot, blockNo, key, Instant.now(), nowNanos.getAsLong(), readyConsumers.getAsInt());
    entries.put(key, e);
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
    // A1: backfill a relay-egress announce that raced ahead of register too (symmetric with #102).
    Long earlyRelay = pendingRelayAnnounce.remove(key);
    if (earlyRelay != null) {
      e.relayAnnounceNanos.set(earlyRelay);
    }
    PendingPulls earlyPulls = pendingPull.remove(key);
    if (earlyPulls != null) {
      e.addPulls(false, earlyPulls.snapshot());
    }
    PendingPulls earlyRelayPulls = pendingRelayPull.remove(key);
    if (earlyRelayPulls != null) {
      e.addPulls(true, earlyRelayPulls.snapshot());
    }
    if (entries.size() > MAX_TRACKED) {
      evictOldest();
    }
    if (autoFlush) {
      Thread.ofVirtual()
          .name("diffusion-flush-" + slot)
          // WS78: node-wide telemetry: an unhandled failure halts.
          .uncaughtExceptionHandler(NodeFatal.HANDLER)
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

  // A legacy 3-arg call has no path ⇒ treat it as a direct peer (never the relay egress), so an
  // un-migrated serve path can't masquerade as relay egress. The path-aware overloads route to the
  // same helpers with the real bucket. Both overrides call the helpers directly (not via the
  // interface default delegation) so the real recording logic runs regardless of which arity fired.
  @Override
  public void onAnnounce(byte[] blockHash, long slot, String peer) {
    recordAnnounce(HexFormat.of().formatHex(blockHash), slot, false);
  }

  @Override
  public void onAnnounce(byte[] blockHash, long slot, String peer, DiffusionPath path) {
    recordAnnounce(HexFormat.of().formatHex(blockHash), slot, path.isRelayEgress());
  }

  @Override
  public void onPull(byte[] blockHash, long slot, String peer) {
    recordPull(HexFormat.of().formatHex(blockHash), slot, false, peer);
  }

  @Override
  public void onPull(byte[] blockHash, long slot, String peer, DiffusionPath path) {
    recordPull(HexFormat.of().formatHex(blockHash), slot, path.isRelayEgress(), peer);
  }

  private boolean shouldStashUnregistered(long slot) {
    long high = observeSlot(slot);
    return high == Long.MIN_VALUE || slot >= high - STASH_SLOT_WINDOW;
  }

  private long observeSlot(long slot) {
    return highestObservedSlot.accumulateAndGet(slot, Math::max);
  }

  /** Record the first announce for {@code key} into the direct or relay bucket. */
  private void recordAnnounce(String key, long slot, boolean relay) {
    long t = nowNanos.getAsLong();
    Entry e = entries.get(key);
    if (e != null) {
      observeSlot(slot);
      // first announce wins, per bucket
      (relay ? e.relayAnnounceNanos : e.announceNanos).compareAndSet(Long.MIN_VALUE, t);
      return;
    }
    if (!shouldStashUnregistered(slot)) {
      return;
    }
    // #102: the header may be served before register() runs for a freshly-forged block (append
    // races register). Stash the first announce by hash in the matching bucket's map; register()
    // backfills it. Bounded — most stashed hashes are non-forged catch-up serves that are never
    // registered, so evict oldest.
    Map<String, Long> stash = relay ? pendingRelayAnnounce : pendingAnnounce;
    registryMissHook.run();
    stash.putIfAbsent(key, t);
    // AD8: register() may have run between the miss above and the stash write, after it drained the
    // stash: the entry is then in the registry and nobody would ever backfill this announce. Look
    // again and backfill it here (a remove is atomic, so only one side consumes the stash value).
    Entry late = entries.get(key);
    if (late != null) {
      Long stashed = stash.remove(key);
      if (stashed != null) {
        (relay ? late.relayAnnounceNanos : late.announceNanos)
            .compareAndSet(Long.MIN_VALUE, stashed);
      }
    }
  }

  /**
   * Test seam (AD8): run between a registry miss and the stash write of an announce or pull. A
   * no-op in production.
   */
  volatile Runnable registryMissHook = () -> {};

  /** Append a pull time for {@code key} into the direct or relay bucket (capped at MAX_PULLS). */
  private void recordPull(String key, long slot, boolean relay, String peer) {
    Entry e = entries.get(key);
    if (e == null && !shouldStashUnregistered(slot)) {
      return;
    }
    if (e != null) {
      observeSlot(slot);
    }
    long t = nowNanos.getAsLong();
    boolean external = isExternalPeer(peer, relay);
    // #170: read the RTT the KeepAlive prover already recorded for this peer (NaN when unknown) and
    // classify the serve path, so the pull carries WHO pulled + the network RTT + the path bucket
    // for the forge-pull-detail file. Reading, not measuring — no extra network I/O.
    double rttMillis = rttMillisForPeer.applyAsDouble(peer);
    PullDetail detail = new PullDetail(t, peer, rttMillis, classifyPullPath(peer, relay));
    if (e == null) {
      registryMissHook.run();
      recordPendingPull(key, relay, detail, external);
      // AD8: as in recordAnnounce, a register() that ran in the window has already drained the
      // stash; take back what this call just parked and attach it to the entry.
      Entry late = entries.get(key);
      if (late != null) {
        Map<String, PendingPulls> stash = relay ? pendingRelayPull : pendingPull;
        PendingPulls parked = stash.remove(key);
        if (parked != null) {
          late.addPulls(relay, parked.snapshot());
        }
      }
      return;
    }
    e.addPull(relay, detail, external);
  }

  private void recordPendingPull(String key, boolean relay, PullDetail detail, boolean external) {
    Map<String, PendingPulls> stash = relay ? pendingRelayPull : pendingPull;
    PendingPulls bucket;
    synchronized (stash) {
      bucket = stash.computeIfAbsent(key, ignored -> new PendingPulls());
    }
    bucket.add(detail, external);
  }

  /**
   * #170: classify the serve path of a pull for the detail file, from the puller's label and the
   * relay-egress flag. Mirrors the {@link #isExternalPeer} taxonomy (relay/internal are OUR own
   * links, ext/swarm are real network peers) and the {@code ConsumerSummaryLogger} label prefixes:
   *
   * <ul>
   *   <li>{@code relay} — the fly relay egress (a {@code relay-egress:} label or the {@link
   *       DiffusionPath#RELAY_EGRESS} path);
   *   <li>{@code internal} — the {@code 10.2.0.1} WG producer↔relay tunnel (our own link);
   *   <li>{@code swarm} — an outbound duplex peer we dialed (an {@code outbound:} label): our own
   *       extension into the network;
   *   <li>{@code ext} — any other peer, i.e. a direct external SPO (an {@code inbound:}/{@code
   *       socat:} label);
   *   <li>{@code unknown} — a {@code null}/untagged label.
   * </ul>
   */
  static String classifyPullPath(String peer, boolean relay) {
    if (relay || (peer != null && peer.startsWith("relay-egress:"))) {
      return "relay";
    }
    if (peer == null) {
      return "unknown";
    }
    if (peer.contains("10.2.0.1")) {
      return "internal";
    }
    if (peer.startsWith("outbound:")) {
      return "swarm";
    }
    return "ext";
  }

  /**
   * P3.2 (6.1): is {@code peer} a real EXTERNAL network peer — i.e. does a pull from it count as
   * network reach? External excludes (a) the relay egress ({@code relay} = true / a {@code
   * relay-egress:*} label), which is one hop to our own fly relay, not a distinct SPO; and (b) the
   * {@code 10.2.0.1} WireGuard producer↔relay tunnel, our own internal link. A {@code null} peer
   * (legacy/untagged serve) is conservatively treated as non-external so it can never inflate
   * reach. Everything else — including a real SPO arriving over the reverse-SSH tunnel as {@code
   * inbound:/127.0.0.1:<port>} — counts as external.
   */
  static boolean isExternalPeer(String peer, boolean relay) {
    if (relay || peer == null) {
      return false;
    }
    return !peer.startsWith("relay-egress:") && !peer.contains("10.2.0.1");
  }

  /**
   * The earlier of two nanoTimes, treating {@link Long#MIN_VALUE} as "unset" — so folding the first
   * external pull into an unset accumulator yields the pull's time (a plain {@code Math.min} would
   * keep the {@code MIN_VALUE} sentinel forever). Used by {@code firstExternalPullNanos}.
   */
  private static long earlier(long current, long candidate) {
    return current == Long.MIN_VALUE ? candidate : Math.min(current, candidate);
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
      // FAD-16: a backfilled pull can predate the register baseline by microseconds. It is an
      // at-forge pull, not negative diffusion latency.
      pullMs[i] = Math.max(0.0, (pulls.get(i) - e.forgeNanos) / 1e6);
    }
    int pullCount = e.pullCount.get();
    // A1: relay-egress bucket — first relay announce (clamped ≥0 like the direct one) and the count
    // of relay pulls. A relay-only forge lands here with the direct fields blank/0.
    long ra = e.relayAnnounceNanos.get();
    double relayAnnounceMs =
        ra == Long.MIN_VALUE ? Double.NaN : Math.max(0.0, (ra - e.forgeNanos) / 1e6);
    int relayPulls = e.relayPullCount.get();
    // P3.2 (6.1): reach — distinct external SPO pullers, and the latency to the first external pull
    // (clamped ≥0 like the announces; NaN ⇒ no external peer pulled ⇒ blank column).
    int distinctPulls = e.distinctExternalPeers.size();
    long fx = e.firstExternalPullNanos.get();
    double firstExternalPullMs =
        fx == Long.MIN_VALUE ? Double.NaN : Math.max(0.0, (fx - e.forgeNanos) / 1e6);
    csvSink.accept(
        diffusionCsvRow(
            e.forgedAt.toString(),
            e.slot,
            e.blockNo,
            e.hashHex,
            announceMs,
            pullMs,
            pullCount,
            e.readyConsumers,
            relayAnnounceMs,
            relayPulls,
            distinctPulls,
            firstExternalPullMs));
    // #170: emit the per-pull detail rows (who pulled + RTT + path) to the sibling file, after the
    // block-per-row diffusion row so the two files stay in lockstep per flushed block.
    emitPullDetails(e);
  }

  /**
   * #170: emit the per-pull detail rows for a flushed entry — one row per recorded pull across BOTH
   * the direct and relay buckets, forge-relative {@code pull_ms} ascending, carrying the puller
   * identity, the RTT read from the shared tracker at pull time, and the classified path. A
   * separate file, so the block-per-row diffusion CSV is untouched.
   */
  private void emitPullDetails(Entry e) {
    List<PullDetail> all = new ArrayList<>();
    synchronized (e.pullDetails) {
      all.addAll(e.pullDetails);
    }
    synchronized (e.relayPullDetails) {
      all.addAll(e.relayPullDetails);
    }
    if (all.isEmpty()) {
      return;
    }
    all.sort((x, y) -> Long.compare(x.nanos(), y.nanos())); // ascending arrival order
    for (PullDetail d : all) {
      // A backfilled pre-register pull can predate the forge baseline by microseconds; clamp ≥0.
      double pullMs = Math.max(0.0, (d.nanos() - e.forgeNanos) / 1e6);
      pullDetailSink.accept(
          pullDetailCsvRow(
              e.forgedAt.toString(),
              e.slot,
              e.blockNo,
              e.hashHex,
              pullMs,
              d.peer(),
              d.rttMillis(),
              d.path()));
    }
  }

  /**
   * Build one per-pull detail CSV row (#170). Pure + package-private so the R-loadable format is
   * unit-testable. {@code rtt_ms} is blank when {@code NaN} (that peer had no probed RTT sample — R
   * reads it as NA); {@code pull_ms} is forge-relative with 3 decimals; {@code peer} + {@code path}
   * are written verbatim (connection labels never carry a comma).
   */
  static String pullDetailCsvRow(
      String forgedIso,
      long slot,
      long blockNo,
      String hashHex,
      double pullMs,
      String peer,
      double rttMillis,
      String path) {
    StringBuilder sb = new StringBuilder(96);
    sb.append(forgedIso)
        .append(',')
        .append(slot)
        .append(',')
        .append(blockNo)
        .append(',')
        .append(hashHex)
        .append(',')
        .append(String.format(Locale.ROOT, "%.3f", pullMs))
        .append(',')
        .append(peer == null ? "" : peer)
        .append(',');
    if (!Double.isNaN(rttMillis)) {
      sb.append(String.format(Locale.ROOT, "%.3f", rttMillis));
    }
    return sb.append(',').append(path).append('\n').toString();
  }

  /**
   * Build one CSV row. Pure + package-private so the R-loadable format is unit-testable. A {@code
   * NaN} announce (direct or relay) or an absent pull is written as an empty field (R reads it as
   * NA); {@code relayPulls} is always a number (0 when the relay egress served nothing).
   */
  static String diffusionCsvRow(
      String forgedIso,
      long slot,
      long blockNo,
      String hashHex,
      double announceMs,
      double[] pullMs,
      int pullCount,
      int readyConsumers,
      double relayAnnounceMs,
      int relayPulls,
      int distinctPulls,
      double firstExternalPullMs) {
    StringBuilder sb = new StringBuilder(192);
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
        .append(pullCount);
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
    // A1: relay-egress columns. relay_announce_ms is blank when the relay was never served the
    // header (NaN), mirroring the direct announce_ms; relay_n_pulls is a plain count (0 = the relay
    // pulled nothing). Both trail ready_consumers so pre-A1 positional/named readers are
    // unaffected.
    sb.append(',');
    if (!Double.isNaN(relayAnnounceMs)) {
      sb.append(String.format(Locale.ROOT, "%.3f", relayAnnounceMs));
    }
    sb.append(',').append(relayPulls);
    // P3.2 (6.1): distinct_pulls (a plain count; 0 = no external peer pulled) then
    // first_external_pull_ms (blank when NaN ⇒ no external pull, mirroring announce_ms). Both trail
    // relay_n_pulls so every earlier column is byte-for-byte unchanged.
    sb.append(',').append(distinctPulls).append(',');
    if (!Double.isNaN(firstExternalPullMs)) {
      sb.append(String.format(Locale.ROOT, "%.3f", firstExternalPullMs));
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
      LOG.log(System.Logger.Level.WARNING, "forge-diffusion csv: append failed: " + e);
    }
  }

  // #170: the per-pull detail file appender. Instance-scoped + synchronized (like appendToFile);
  // flushes are serialized per tracker. Best-effort — a write failure is logged and swallowed so
  // telemetry never breaks diffusion.
  private synchronized void appendPullDetailToFile(String row) {
    try {
      if (!Files.exists(pullDetailPath) || Files.size(pullDetailPath) == 0) {
        Files.writeString(
            pullDetailPath,
            PULL_DETAIL_CSV_HEADER,
            StandardOpenOption.CREATE,
            StandardOpenOption.APPEND);
      }
      Files.writeString(pullDetailPath, row, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
    } catch (IOException e) {
      LOG.log(System.Logger.Level.WARNING, "forge-pull-detail csv: append failed: " + e);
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
    final AtomicInteger pullCount = new AtomicInteger();
    final List<Long> pullNanos = new ArrayList<>(); // guarded by itself; capped at MAX_PULLS
    // A1: relay-egress bucket (producer → fly relay). First relay announce + relay pulls, kept
    // apart
    // from the direct-peer fields so the trailing relay_announce_ms/relay_n_pulls columns are
    // exact.
    final AtomicLong relayAnnounceNanos = new AtomicLong(Long.MIN_VALUE);
    final AtomicInteger relayPullCount = new AtomicInteger();
    final List<Long> relayPullNanos = new ArrayList<>(); // guarded by itself; capped at MAX_PULLS
    // P3.2 (6.1): REACH — the set of DISTINCT external SPO peer labels that pulled this block (its
    // size is the distinct_pulls column) and the nanoTime of the FIRST external pull (first-wins
    // CAS-min). Both exclude the relay egress + the 10.2.0.1 WG tunnel (see isExternalPeer), so
    // they
    // measure real network reach, not our own relay/tunnel. The set is a concurrent key-set because
    // pulls arrive on many peer-serving virtual threads; it is naturally tiny (a handful of peers).
    final java.util.Set<String> distinctExternalPeers = ConcurrentHashMap.newKeySet();
    final AtomicLong firstExternalPullNanos = new AtomicLong(Long.MIN_VALUE);
    // #170: the per-pull detail (who/rtt/path) for each bucket, capped at MAX_PULLS exactly like
    // the
    // pull*_ms samples so the detail file is bounded identically. Guarded by itself.
    final List<PullDetail> pullDetails = new ArrayList<>();
    final List<PullDetail> relayPullDetails = new ArrayList<>();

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

    void addPull(boolean relay, PullDetail detail, boolean external) {
      AtomicInteger count = relay ? relayPullCount : pullCount;
      List<Long> samples = relay ? relayPullNanos : pullNanos;
      List<PullDetail> details = relay ? relayPullDetails : pullDetails;
      count.incrementAndGet();
      synchronized (samples) {
        if (samples.size() < MAX_PULLS) {
          samples.add(detail.nanos());
        }
      }
      // #170: keep the matching capped per-pull detail (peer/rtt/path).
      synchronized (details) {
        if (details.size() < MAX_PULLS) {
          details.add(detail);
        }
      }
      // P3.2 (6.1): fold an external pull into the per-block reach — distinct external peer +
      // earliest external pull time. Non-external (relay egress / WG tunnel / untagged) is skipped.
      if (external) {
        distinctExternalPeers.add(detail.peer());
        firstExternalPullNanos.accumulateAndGet(detail.nanos(), DiffusionTracker::earlier);
      }
    }

    void addPulls(boolean relay, PullSnapshot snapshot) {
      AtomicInteger count = relay ? relayPullCount : pullCount;
      List<Long> samples = relay ? relayPullNanos : pullNanos;
      List<PullDetail> details = relay ? relayPullDetails : pullDetails;
      count.addAndGet(snapshot.count());
      synchronized (samples) {
        for (long nanos : snapshot.samples()) {
          if (samples.size() >= MAX_PULLS) {
            break;
          }
          samples.add(nanos);
        }
      }
      // #170: backfill the pre-register per-pull details too.
      synchronized (details) {
        for (PullDetail d : snapshot.details()) {
          if (details.size() >= MAX_PULLS) {
            break;
          }
          details.add(d);
        }
      }
      // P3.2 (6.1): merge the pre-register external reach a stash accumulated (backfill on
      // register).
      distinctExternalPeers.addAll(snapshot.externalPeers());
      if (snapshot.firstExternalNanos() != Long.MIN_VALUE) {
        firstExternalPullNanos.accumulateAndGet(
            snapshot.firstExternalNanos(), DiffusionTracker::earlier);
      }
    }
  }

  /**
   * One pull's #170 detail: the pull {@link System#nanoTime()}, the puller's connection label, the
   * RTT to it in millis ({@code NaN} when the shared tracker has no probed sample for that peer),
   * and the classified path bucket (see {@link #classifyPullPath}).
   */
  private record PullDetail(long nanos, String peer, double rttMillis, String path) {}

  private static final class PendingPulls {
    private final List<Long> samples = new ArrayList<>();
    // #170: the matching capped per-pull details, backfilled onto the Entry on register.
    private final List<PullDetail> details = new ArrayList<>();
    private int count;
    // P3.2 (6.1): pre-register reach, backfilled onto the Entry on register. externalPeers is
    // uncapped (tiny — a handful of racing pulls); firstExternalNanos is the earliest external
    // pull.
    private final java.util.Set<String> externalPeers = new java.util.LinkedHashSet<>();
    private long firstExternalNanos = Long.MIN_VALUE;

    synchronized void add(PullDetail detail, boolean external) {
      count++;
      if (samples.size() < MAX_PULLS) {
        samples.add(detail.nanos());
      }
      if (details.size() < MAX_PULLS) {
        details.add(detail);
      }
      if (external) {
        externalPeers.add(detail.peer());
        if (firstExternalNanos == Long.MIN_VALUE || detail.nanos() < firstExternalNanos) {
          firstExternalNanos = detail.nanos();
        }
      }
    }

    synchronized PullSnapshot snapshot() {
      return new PullSnapshot(
          new ArrayList<>(samples),
          new ArrayList<>(details),
          count,
          new ArrayList<>(externalPeers),
          firstExternalNanos);
    }
  }

  private record PullSnapshot(
      List<Long> samples,
      List<PullDetail> details,
      int count,
      List<String> externalPeers,
      long firstExternalNanos) {}
}
