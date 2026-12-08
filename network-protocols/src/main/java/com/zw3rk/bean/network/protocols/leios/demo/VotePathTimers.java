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
package com.zw3rk.bean.network.protocols.leios.demo;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/**
 * <b>Vote-path timers</b> (default off): splits the time from an EB announcement to our vote into
 * closure fetch, validation, waiting for the vote window, signing and emission, one {@code ⏱️
 * vote-path} line per EB we vote on (or decline) plus a periodic percentile summary.
 *
 * <p>Switched on with {@code -D}{@value #PROPERTY}{@code =true}. Off, no instance is installed and
 * every hook is {@code VotePathTimers t = active(); if (t != null)} — one volatile read, no
 * allocation. On, the hooks take {@link System#nanoTime()} stamps and touch a bounded map under one
 * monitor; nothing is logged per transaction (per-tx validation times land in a primitive {@code
 * long[]} and are reduced to p50/p99/max once per EB). It changes no decision.
 *
 * <p><b>Phases</b> (wall-clock milliseconds unless noted):
 *
 * <ul>
 *   <li>{@code announce→fetchStart}: first sight of the announcement to the first {@code
 *       MsgLeiosBlockTxsRequest} on any connection;
 *   <li>{@code fetch}: first request to the closure deposited in the store ("last byte held"), with
 *       the request count, distinct peers and the slowest request. Racing ladder rungs all record,
 *       so {@code reqs} counts losers too;
 *   <li>{@code validate}: the vote-time closure check ({@code ENFORCE}: before the vote, on the
 *       path, {@code validateOnPath=yes}; {@code ENFORCE} with the pre-window check: before the
 *       window opened, off the path, {@code validateOnPath=no(pre-window)}; {@code MONITOR}: after
 *       the window, so {@code validateOnPath=no(post-vote monitor)} and it only explains what
 *       ENFORCE would cost);
 *   <li>{@code readyBeforeWindow}: window open minus closure held; <b>negative = the closure was
 *       held only after the window opened</b>;
 *   <li>{@code sign}: BLS signing of our seats' votes; {@code emit}: vote handed to the relay store
 *       / backhaul ({@code publishOwnVotes}, including delivery to our own tally).
 * </ul>
 */
public final class VotePathTimers {

  /** The switch; default false. */
  public static final String PROPERTY = "cardano.bean.leios.votePathTimers";

  private static final System.Logger LOG = System.getLogger(VotePathTimers.class.getName());
  private static final HexFormat HEX = HexFormat.of();
  private static final int MAX_TRACKED = 64;
  private static final int MAX_REQS = 64;
  private static final int MAX_SAMPLES = 8192;
  private static final int DETAIL_REQS = 8;
  static final long DEFAULT_SUMMARY_MILLIS = 5 * 60_000L;

  /** The {@code txs}/{@code bytes} value meaning the closure size is not known; rendered "?". */
  public static final int UNKNOWN_SIZE = -1;

  private static volatile VotePathTimers active;

  /** The installed timers, or {@code null} (off) — the whole hot-path gate. */
  public static VotePathTimers active() {
    return active;
  }

  /** Install (or, with {@code null}, remove) the process-wide timers. */
  public static void install(VotePathTimers timers) {
    active = timers;
  }

  /** Whether the system property asks for the timers. */
  public static boolean propertyOn() {
    return Boolean.getBoolean(PROPERTY);
  }

  /** Where the vote-time closure check ran, relative to the vote window and the vote. */
  public enum ValidatePlacement {
    /** ENFORCE, inside the window, before the vote: the check is on the vote path. */
    ON_PATH("yes"),
    /** ENFORCE, before the window opened: the vote at window open reads the cached verdict. */
    PRE_WINDOW("no(pre-window)"),
    /** MONITOR, after the vote left: it only explains what ENFORCE would cost. */
    POST_VOTE("no(post-vote monitor)");

    private final String label;

    ValidatePlacement(String label) {
      this.label = label;
    }

    /** The {@code validateOnPath=} value this placement renders as. */
    public String label() {
      return label;
    }
  }

  /** One closure sub-request (a {@code MsgLeiosBlockTxsRequest} and its reply). */
  private record Req(String peer, int txs, long bytes, long millis, boolean ok) {}

  /** Fetch-side facts for one EB, keyed by EB hash. */
  private static final class Fetch {
    long firstStartNanos;
    long firstStartWall;
    long heldNanos;
    long heldWall;
    final List<Req> reqs = new ArrayList<>();
  }

  /** Per-vote-decision facts, keyed by announcing-RB hash. */
  private static final class Vote {
    String eb = "?";
    // The EB closure's size; -1 = not known. Only a held closure has a size: a window declined
    // before the vote pulse ever saw the closure (tip-not-announcer, no-closure) must render "?",
    // never 0, or a 487-tx EB reads as an empty one.
    int txs = UNKNOWN_SIZE;
    long bytes = UNKNOWN_SIZE;
    long announceSeenWall;
    long windowOpenWall; // 0 = unknown
    long pulseHeldWall; // first pulse that saw the closure (fallback for "held")
    boolean validated;
    long validateNanos;
    // Reduced at validated() time so a retained record holds three longs, not the whole array.
    long perTxP50;
    long perTxP99;
    long perTxMax;
    int perTxCount;
    // Witness triples the shared verification cache answered during this validation (no Ed25519
    // ran for them); -1 = an older caller that did not report one.
    long cacheHits = -1;
    long emitWall; // when the batch was handed over; the end of announce-to-vote
    ValidatePlacement validatePlacement = ValidatePlacement.POST_VOTE;
    long signNanos = -1;
    long emitNanos = -1;
    boolean done;
  }

  /** Reusable per-validation sink for per-tx apply nanos; one per thread. */
  public static final class TxSink {
    long[] ns = new long[64];
    int n;

    /** Record one transaction's apply time. */
    public void add(long nanos) {
      if (n == ns.length) {
        ns = Arrays.copyOf(ns, n * 2);
      }
      ns[n++] = nanos;
    }
  }

  private final Consumer<String> sink;
  private final LongSupplier wallMillis;
  private final long summaryMillis;
  private final ThreadLocal<TxSink> txSink = new ThreadLocal<>();
  private final Object lock = new Object();
  private final Map<String, Fetch> fetches = new LinkedHashMap<>();
  private final Map<String, Vote> votes = new LinkedHashMap<>();

  // Summary state (guarded by lock): samples since the last summary, per phase.
  private static final String[] PHASES = {
    "announce->fetchStart", "fetch", "validate", "readyBeforeWindow", "sign", "emit", "total"
  };
  private final List<long[]> samples = new ArrayList<>();
  private final int[] sampleCount = new int[PHASES.length];
  private long lastSummaryWall;
  private int summaryEbs;
  private int summaryVoted;
  private int windowLate;
  private long lateMillisSum;
  private long lateValidatePathMillisSum;
  private long latePathMillisSum;

  /** Production timers logging at INFO. */
  public VotePathTimers() {
    this(
        line -> LOG.log(System.Logger.Level.INFO, line),
        System::currentTimeMillis,
        DEFAULT_SUMMARY_MILLIS);
  }

  /** Explicit sink and clock, for tests. */
  public VotePathTimers(Consumer<String> sink, LongSupplier wallMillis, long summaryMillis) {
    this.sink = sink;
    this.wallMillis = wallMillis;
    this.summaryMillis = summaryMillis;
    this.lastSummaryWall = wallMillis.getAsLong();
    for (int i = 0; i < PHASES.length; i++) {
      samples.add(new long[256]);
    }
  }

  // ------------------------------------------------------------------ fetch side

  /**
   * One closure sub-request finished (reply received, or failed/timed out with {@code ok=false}).
   * {@code startNanos} is the {@link System#nanoTime()} taken just before the request was sent.
   */
  public void fetchRequest(
      byte[] ebHash, String peer, int txs, long bytes, long startNanos, boolean ok) {
    long endNanos = System.nanoTime();
    long now = wallMillis.getAsLong();
    synchronized (lock) {
      Fetch f = fetchFor(ebHash);
      if (f.reqs.isEmpty() || startNanos - f.firstStartNanos < 0) {
        f.firstStartNanos = startNanos;
        f.firstStartWall = now - (endNanos - startNanos) / 1_000_000L;
      }
      if (f.reqs.size() < MAX_REQS) {
        f.reqs.add(new Req(peer, txs, bytes, (endNanos - startNanos) / 1_000_000L, ok));
      }
    }
  }

  /** The closure was deposited in the store: the last byte is held. First deposit wins. */
  public void fetchHeld(byte[] ebHash) {
    long nanos = System.nanoTime();
    long now = wallMillis.getAsLong();
    synchronized (lock) {
      Fetch f = fetchFor(ebHash);
      if (f.heldWall == 0) {
        f.heldNanos = nanos;
        f.heldWall = now;
      }
    }
  }

  private Fetch fetchFor(byte[] ebHash) {
    String key = HEX.formatHex(ebHash);
    Fetch f = fetches.get(key);
    if (f == null) {
      f = new Fetch();
      fetches.put(key, f);
      evict(fetches);
    }
    return f;
  }

  private static <V> void evict(Map<String, V> map) {
    while (map.size() > MAX_TRACKED) {
      var it = map.entrySet().iterator();
      it.next();
      it.remove();
    }
  }

  // ------------------------------------------------------------------ validation sink

  /** Open the calling thread's per-tx sink for one validation. Pair with {@link #closeTxSink}. */
  public TxSink openTxSink() {
    TxSink s = new TxSink();
    txSink.set(s);
    return s;
  }

  /** Close the calling thread's sink. */
  public void closeTxSink() {
    txSink.remove();
  }

  /** The calling thread's open sink, or {@code null}. */
  public TxSink currentTxSink() {
    return txSink.get();
  }

  // ------------------------------------------------------------------ vote side

  /**
   * The closure first seen held by the vote pulse (always floored at the window open). Records the
   * announcement context; later calls for the same RB keep the first. {@code txs}/{@code bytes} are
   * the held closure's transaction count and summed transaction bytes ({@link #UNKNOWN_SIZE} when
   * not known); the first known size is kept.
   */
  public void closureSeen(
      byte[] rbHash,
      byte[] ebHash,
      int txs,
      long bytes,
      long announceSeenWall,
      long windowOpenWall,
      long pulseHeldWall) {
    synchronized (lock) {
      Vote v = voteFor(rbHash);
      if (v.announceSeenWall == 0) {
        v.eb = HEX.formatHex(ebHash);
        v.announceSeenWall = announceSeenWall;
        v.windowOpenWall = windowOpenWall;
        v.pulseHeldWall = pulseHeldWall;
      }
      recordSize(v, txs, bytes);
    }
  }

  /** Keep the first known closure size; an unknown one never overwrites or fakes a size. */
  private static void recordSize(Vote v, int txs, long bytes) {
    if (v.txs == UNKNOWN_SIZE && txs >= 0 && bytes >= 0) {
      v.txs = txs;
      v.bytes = bytes;
    }
  }

  /** The vote-time closure check ran: {@code nanos} total over {@code sink}'s transactions. */
  public void validated(byte[] rbHash, long nanos, TxSink perTx, boolean onPath) {
    validated(
        rbHash, nanos, perTx, onPath ? ValidatePlacement.ON_PATH : ValidatePlacement.POST_VOTE, -1);
  }

  /**
   * As {@link #validated(byte[], long, TxSink, boolean)}, also recording {@code cacheHits} —
   * witness triples the shared verification cache answered, so no Ed25519 ran for them.
   */
  public void validated(byte[] rbHash, long nanos, TxSink perTx, boolean onPath, long cacheHits) {
    validated(
        rbHash,
        nanos,
        perTx,
        onPath ? ValidatePlacement.ON_PATH : ValidatePlacement.POST_VOTE,
        cacheHits);
  }

  /**
   * As {@link #validated(byte[], long, TxSink, boolean)}, naming where the check ran. The first
   * record per RB wins: a later re-check (a W42 parity change) does not overwrite it.
   */
  public void validated(byte[] rbHash, long nanos, TxSink perTx, ValidatePlacement placement) {
    validated(rbHash, nanos, perTx, placement, -1);
  }

  /**
   * As {@link #validated(byte[], long, TxSink, ValidatePlacement)}, also recording {@code
   * cacheHits} — witness triples the shared verification cache answered, so no Ed25519 ran for
   * them.
   */
  public void validated(
      byte[] rbHash, long nanos, TxSink perTx, ValidatePlacement placement, long cacheHits) {
    synchronized (lock) {
      Vote v = voteFor(rbHash);
      if (v.validated) {
        return;
      }
      v.validated = true;
      v.validateNanos = nanos;
      v.validatePlacement = placement;
      v.cacheHits = cacheHits;
      if (perTx != null && perTx.n > 0) {
        long[] t = Arrays.copyOf(perTx.ns, perTx.n);
        Arrays.sort(t);
        v.perTxP50 = pct(t, 50);
        v.perTxP99 = pct(t, 99);
        v.perTxMax = t[t.length - 1];
        v.perTxCount = t.length;
      }
    }
  }

  /** Signing of our seats' votes took {@code nanos} (summed over seats). */
  public void signed(byte[] rbHash, long nanos) {
    synchronized (lock) {
      voteFor(rbHash).signNanos = nanos;
    }
  }

  /** The vote batch was handed to the relay store / backhaul in {@code nanos}. */
  public void emitted(byte[] rbHash, long nanos) {
    synchronized (lock) {
      Vote v = voteFor(rbHash);
      v.emitNanos = nanos;
      v.emitWall = wallMillis.getAsLong();
    }
  }

  /** Whether this RB already has its line (or never had a record). */
  public boolean pending(byte[] rbHash) {
    synchronized (lock) {
      Vote v = votes.get(HEX.formatHex(rbHash));
      return v != null && !v.done;
    }
  }

  private Vote voteFor(byte[] rbHash) {
    String key = HEX.formatHex(rbHash);
    Vote v = votes.get(key);
    if (v == null) {
      v = new Vote();
      votes.put(key, v);
      evict(votes);
    }
    return v;
  }

  /**
   * A declined window: ensure a record exists (a decline can precede any closure sighting), then
   * {@link #finish} it as {@code declined:<reason>}. The closure size stays unknown unless an
   * earlier {@link #closureSeen} recorded it.
   */
  public void declined(
      byte[] rbHash, byte[] ebHash, long announceSeenWall, long windowOpenWall, String reason) {
    declined(rbHash, ebHash, UNKNOWN_SIZE, UNKNOWN_SIZE, announceSeenWall, windowOpenWall, reason);
  }

  /**
   * As {@link #declined(byte[], byte[], long, long, String)}, with the closure size if it is held
   * at decline time ({@link #UNKNOWN_SIZE} otherwise). A window declined before the vote pulse saw
   * the closure (the tip never matched the announcer) can still hold it: the fetch ran regardless.
   */
  public void declined(
      byte[] rbHash,
      byte[] ebHash,
      int txs,
      long bytes,
      long announceSeenWall,
      long windowOpenWall,
      String reason) {
    synchronized (lock) {
      Vote v = voteFor(rbHash);
      if (v.announceSeenWall == 0) {
        v.eb = HEX.formatHex(ebHash);
        v.announceSeenWall = announceSeenWall;
        v.windowOpenWall = windowOpenWall;
      }
      recordSize(v, txs, bytes);
    }
    finish(rbHash, "declined:" + reason);
  }

  /**
   * The decision is final: emit this RB's line ({@code outcome} is {@code voted} or {@code
   * declined:<reason>}) and fold it into the summary. Exactly once per RB.
   */
  public void finish(byte[] rbHash, String outcome) {
    String line;
    String summary = null;
    synchronized (lock) {
      String key = HEX.formatHex(rbHash);
      Vote v = votes.get(key);
      if (v == null || v.done) {
        return;
      }
      v.done = true;
      line = render(key, v, outcome);
      summaryEbs++;
      if (outcome.equals("voted")) {
        summaryVoted++;
      }
      long now = wallMillis.getAsLong();
      if (now - lastSummaryWall >= summaryMillis) {
        summary = renderSummary(now);
      }
    }
    emit(line);
    if (summary != null) {
      emit(summary);
    }
  }

  /** Emit the summary now (tests, shutdown). Returns the line. */
  public String summaryNow() {
    String s;
    synchronized (lock) {
      s = renderSummary(wallMillis.getAsLong());
    }
    emit(s);
    return s;
  }

  // ------------------------------------------------------------------ rendering

  private String render(String rbHex, Vote v, String outcome) {
    Fetch f = fetches.get(v.eb);
    StringBuilder sb = new StringBuilder(384);
    sb.append("⏱️ vote-path rb=")
        .append(rbHex, 0, Math.min(12, rbHex.length()))
        .append(" eb=")
        .append(v.eb, 0, Math.min(12, v.eb.length()))
        .append(" txs=")
        .append(v.txs == UNKNOWN_SIZE ? "?" : Integer.toString(v.txs))
        .append(" bytes=")
        .append(v.bytes == UNKNOWN_SIZE ? "?" : Long.toString(v.bytes));

    long a2f = -1;
    long fetchMs = -1;
    long heldWall = v.pulseHeldWall;
    String heldSrc = "pulse";
    if (f != null && !f.reqs.isEmpty()) {
      if (v.announceSeenWall != 0) {
        a2f = Math.max(0, f.firstStartWall - v.announceSeenWall);
      }
      if (f.heldWall != 0) {
        fetchMs = (f.heldNanos - f.firstStartNanos) / 1_000_000L;
        heldWall = f.heldWall;
        heldSrc = "fetch";
      }
    }
    sb.append(" announce→fetchStart=").append(ms(a2f)).append(" fetch=").append(ms(fetchMs));
    if (f != null && !f.reqs.isEmpty()) {
      long maxReq = 0;
      java.util.Set<String> peers = new java.util.HashSet<>();
      for (Req r : f.reqs) {
        maxReq = Math.max(maxReq, r.millis());
        peers.add(r.peer());
      }
      sb.append(" (reqs=")
          .append(f.reqs.size())
          .append(" peers=")
          .append(peers.size())
          .append(" maxReqMs=")
          .append(maxReq)
          .append(" detail=[");
      for (int i = 0; i < Math.min(DETAIL_REQS, f.reqs.size()); i++) {
        Req r = f.reqs.get(i);
        sb.append(i == 0 ? "" : ",")
            .append(r.peer())
            .append(':')
            .append(r.txs())
            .append("tx/")
            .append(r.bytes())
            .append("B/")
            .append(r.millis())
            .append("ms")
            .append(r.ok() ? "" : "!");
      }
      sb.append("])");
    } else {
      sb.append(" (reqs=0 peers=0 maxReqMs=n/a)");
    }

    long validateMs = -1;
    if (v.validated) {
      validateMs = v.validateNanos / 1_000_000L;
      sb.append(" validate=").append(validateMs);
      if (v.perTxCount > 0) {
        sb.append(" (perTx p50=")
            .append(v.perTxP50 / 1_000)
            .append(" p99=")
            .append(v.perTxP99 / 1_000)
            .append(" max=")
            .append(v.perTxMax / 1_000)
            .append("µs n=")
            .append(v.perTxCount);
      } else {
        sb.append(" (perTx n/a");
      }
      // The vote-time pre-verify consults the shared witness verification cache (populated by
      // mempool admission and earlier validations), so entries whose witnesses already verified
      // skip Ed25519; every entry is still decoded from raw bytes and applied in order against
      // the announcer ledger (LeiosEbValidatingGate.validateForVote).
      sb.append(", cacheHits=").append(v.cacheHits < 0 ? 0 : v.cacheHits).append(')');
      sb.append(" validateOnPath=").append(v.validatePlacement.label());
    } else {
      sb.append(" validate=n/a (perTx n/a, cacheHits=0)");
    }

    long ready = Long.MIN_VALUE;
    if (v.windowOpenWall != 0 && heldWall != 0) {
      ready = v.windowOpenWall - heldWall;
    }
    sb.append(" readyBeforeWindow=")
        .append(ready == Long.MIN_VALUE ? "n/a" : Long.toString(ready))
        .append(" heldSrc=")
        .append(heldSrc);
    long signMs = v.signNanos < 0 ? -1 : v.signNanos / 1_000_000L;
    long emitMs = v.emitNanos < 0 ? -1 : v.emitNanos / 1_000_000L;
    sb.append(" sign=").append(ms(signMs)).append(" emit=").append(ms(emitMs));
    sb.append(" outcome=").append(outcome);

    long total = -1;
    if (v.announceSeenWall != 0 && v.emitWall != 0 && outcome.equals("voted")) {
      // Stamped at emit, not at finish: under MONITOR the line is finished after the deadline.
      total = Math.max(0, v.emitWall - v.announceSeenWall);
    }
    // Fold into the summary.
    add(0, a2f);
    add(1, fetchMs);
    add(2, validateMs);
    if (ready != Long.MIN_VALUE) {
      add(3, ready);
    }
    add(4, signMs);
    add(5, emitMs);
    add(6, total);
    if (ready != Long.MIN_VALUE && ready < 0) {
      windowLate++;
      long late = -ready;
      lateMillisSum += late;
      long onPathValidate =
          v.validatePlacement == ValidatePlacement.ON_PATH && validateMs > 0 ? validateMs : 0;
      lateValidatePathMillisSum += onPathValidate;
      latePathMillisSum += late + onPathValidate + Math.max(0, signMs) + Math.max(0, emitMs);
    }
    return sb.toString();
  }

  private void add(int phase, long value) {
    if (value == -1 && phase != 3) {
      return; // not observed (readyBeforeWindow is signed and handled by the caller)
    }
    long[] arr = samples.get(phase);
    int n = sampleCount[phase];
    if (n >= MAX_SAMPLES) {
      return;
    }
    if (n == arr.length) {
      arr = Arrays.copyOf(arr, n * 2);
      samples.set(phase, arr);
    }
    arr[n] = value;
    sampleCount[phase] = n + 1;
  }

  private String renderSummary(long now) {
    StringBuilder sb = new StringBuilder(384);
    sb.append("⏱️ vote-path summary window=")
        .append((now - lastSummaryWall) / 1000)
        .append("s ebs=")
        .append(summaryEbs)
        .append(" voted=")
        .append(summaryVoted);
    for (int i = 0; i < PHASES.length; i++) {
      int n = sampleCount[i];
      sb.append(' ').append(PHASES[i]).append("(ms)=");
      if (n == 0) {
        sb.append("n/a");
        continue;
      }
      long[] s = Arrays.copyOf(samples.get(i), n);
      Arrays.sort(s);
      sb.append("p50:")
          .append(pct(s, 50))
          .append("/p90:")
          .append(pct(s, 90))
          .append("/p99:")
          .append(pct(s, 99))
          .append("/n:")
          .append(n);
    }
    sb.append(" windowLate=").append(windowLate);
    if (windowLate > 0) {
      sb.append(" (lateMsAvg=")
          .append(lateMillisSum / windowLate)
          .append(" validateShareOfPostWindowPath=")
          .append(
              String.format(
                  Locale.ROOT,
                  "%.2f",
                  latePathMillisSum == 0
                      ? 0.0
                      : lateValidatePathMillisSum / (double) latePathMillisSum))
          .append(')');
    }
    lastSummaryWall = now;
    summaryEbs = 0;
    summaryVoted = 0;
    windowLate = 0;
    lateMillisSum = 0;
    lateValidatePathMillisSum = 0;
    latePathMillisSum = 0;
    Arrays.fill(sampleCount, 0);
    return sb.toString();
  }

  /** Nearest-rank percentile of an ascending array. */
  static long pct(long[] ascending, int p) {
    int idx = (int) Math.ceil(p / 100.0 * ascending.length) - 1;
    return ascending[Math.max(0, Math.min(ascending.length - 1, idx))];
  }

  private static String ms(long v) {
    return v < 0 ? "n/a" : Long.toString(v);
  }

  private void emit(String line) {
    try {
      sink.accept(line);
    } catch (RuntimeException failed) {
      // A timer must never disturb the path it observes.
    }
  }
}
