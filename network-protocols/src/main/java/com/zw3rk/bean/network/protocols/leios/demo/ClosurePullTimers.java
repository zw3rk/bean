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

import java.util.Arrays;
import java.util.EnumMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * <b>Closure-pull timers</b> (default off): one {@code ⏱️ closure-pull} line per closure pull, and
 * a periodic {@code ⏱️ closure-pull-summary}, so pull latency can be read by the connection that
 * carried it and by that connection's age.
 *
 * <p><b>Why (rc-2026w44).</b> ouroboros-network {@code 2f1c154f} adds an egress scheduler that is
 * on by default ({@code EgressBudgetMbps} 250). It serves peers in strict tiers: local root,
 * partner, big-ledger pool, stranger, rest. A stranger's own credit bucket stays locked for {@value
 * #STRANGER_LOCK_MILLIS} ms from the start of each connection ({@code esStrangerLock = 887}, {@code
 * PoolAllowances.mkEgressRule}), so a connection younger than that is served only from what the
 * other tiers leave idle. bean dialled a fresh connection for every closure pull, so every pull ran
 * inside that lock. These timers measure the cost before and after IOG nodes take w44, and before
 * and after bean reuses long-lived links.
 *
 * <p>Switched on with {@code -D}{@value #PROPERTY}{@code =true}. Off, no instance is installed and
 * every hook is one volatile read ({@link #active()}) or one {@link ScopedValue#isBound()}; nothing
 * is allocated. On, each pull allocates one small {@link Pull} and the summary state sits under one
 * monitor. It changes no decision.
 *
 * <p><b>Per-pull line fields:</b>
 *
 * <ul>
 *   <li>{@code path}: who asked. {@code RACE} and {@code ROTATE} are ladder rungs, {@code HEDGE}
 *       and {@code JOIN} sources a racing rung added later ({@link LeiosClosureHedge}), {@code
 *       DIRECTED} is the offer-directed dial, {@code OFFER} the standing link's on-offer pull,
 *       {@code SWEEP} the CertRB backstop, {@code UNTAGGED} anything else;
 *   <li>{@code rung}: the ladder rung, {@code -} off the ladder;
 *   <li>{@code src}: the peer;
 *   <li>{@code conn}: the connection that carried the requests: {@code FRESH} (dialled for this
 *       pull), {@code LINK} (a long-lived intake link reused), {@code STANDING} (the standing EB
 *       connection);
 *   <li>{@code age_ms}: that connection's age when the first request went out ({@code -1} unknown).
 *       For {@code FRESH} it is the dial and handshake time;
 *   <li>{@code locked}: {@code age_ms < }{@value #STRANGER_LOCK_MILLIS}: inside upstream's stranger
 *       lock;
 *   <li>{@code setup_ms}: connect and handshake time ({@code 0} for a reused connection);
 *   <li>{@code ms}: the whole pull, wall clock; {@code outcome}: the {@link ClosureFetchOutcome};
 *   <li>{@code bytes}: LeiosFetch reply bytes received (body and txs); {@code txs}: bodies
 *       verified;
 *   <li>{@code fallback}: {@code LINK} when a link pull fell short and the pull went on over a
 *       fresh dial, {@code -} otherwise.
 * </ul>
 *
 * <p>The summary line gives counts, held counts, p50/p90/max and outcomes per {@code conn} and lock
 * state ({@code locked}, {@code aged}), plus held pulls per path and rung. USAGE.md ("Closure-pull
 * timers") has an offline aggregation of the per-pull lines.
 */
public final class ClosurePullTimers {

  /** The switch; default false. */
  public static final String PROPERTY = "cardano.bean.leios.closurePullTimers";

  /** Upstream {@code esStrangerLock} (887 s, {@code ON@2f1c154f Configuration.hs:138}), in ms. */
  public static final long STRANGER_LOCK_MILLIS = 887_000L;

  /** Path label: an in-window racing rung. */
  public static final String PATH_RACE = "RACE";

  /** Path label: a rotating (one source per rung) rung. */
  public static final String PATH_ROTATE = "ROTATE";

  /** Path label: the offer-directed dial. */
  public static final String PATH_DIRECTED = "DIRECTED";

  /** Path label: a source a racing rung added after a hedge interval without a winner. */
  public static final String PATH_HEDGE = "HEDGE";

  /** Path label: a closure-offerer whose offer arrived mid-race and joined it at once. */
  public static final String PATH_JOIN = "JOIN";

  /** Path label: the standing link's on-offer pull. */
  public static final String PATH_OFFER = "OFFER";

  /** Path label: the CertRB backstop sweep. */
  public static final String PATH_SWEEP = "SWEEP";

  /** Path label: a pull nobody tagged. */
  public static final String PATH_UNTAGGED = "UNTAGGED";

  /** Rung value for a pull that is not a ladder rung. */
  public static final int NO_RUNG = -1;

  /** The connection that carried a pull. */
  public enum Conn {
    /** Dialled for this pull and closed after it. */
    FRESH,
    /** A long-lived intake link, reused. */
    LINK,
    /** The standing EB connection. */
    STANDING,
    /** No request went out (the pull ended before it had a connection). */
    NONE
  }

  private static final System.Logger LOG = System.getLogger(ClosurePullTimers.class.getName());
  private static final HexFormat HEX = HexFormat.of();
  static final long DEFAULT_SUMMARY_MILLIS = 5 * 60_000L;
  private static final int MAX_SAMPLES = 4096;

  private static volatile ClosurePullTimers active;

  /** The pull in progress on this thread, bound by {@link #within}. */
  private static final ScopedValue<Pull> CURRENT = ScopedValue.newInstance();

  /** The installed timers, or {@code null} (off) — the whole hot-path gate. */
  public static ClosurePullTimers active() {
    return active;
  }

  /** Install (or, with {@code null}, remove) the process-wide timers. */
  public static void install(ClosurePullTimers timers) {
    active = timers;
  }

  /** Whether the system property asks for the timers. */
  public static boolean propertyOn() {
    return Boolean.getBoolean(PROPERTY);
  }

  /**
   * Install production timers if the property asks for them and none are installed yet. Returns
   * whether timers are active afterwards.
   */
  public static synchronized boolean installFromProperty() {
    if (active == null && propertyOn()) {
      active = new ClosurePullTimers();
    }
    return active != null;
  }

  /**
   * One pull's facts. The asker creates it ({@link #begin}); the fetch fills in the connection and
   * the bytes through {@link #current()}; the asker finishes it ({@link #finish}). Confined to the
   * thread that runs the pull.
   */
  public static final class Pull {
    final String path;
    final int rung;
    final String source;
    final DemoPoint point;
    final long startNanos;
    Conn conn = Conn.NONE;
    long ageMillis = -1;
    long setupNanos;
    long bytes;
    int txs;
    ClosureFetchOutcome reported;
    String fellBackFrom;

    Pull(String path, int rung, String source, DemoPoint point, long startNanos) {
      this.path = path;
      this.rung = rung;
      this.source = source;
      this.point = point;
      this.startNanos = startNanos;
    }

    /** The connection the requests go out on, its age when the first one goes out, and setup. */
    public void connection(Conn conn, long ageMillis, long setupNanos) {
      this.conn = conn;
      this.ageMillis = ageMillis;
      this.setupNanos = setupNanos;
    }

    /** One LeiosFetch reply of {@code n} bytes arrived. */
    public void received(long n) {
      bytes += n;
    }

    /** {@code n} more tx bodies verified. */
    public void verified(int n) {
      txs += n;
    }

    /**
     * A {@code conn} pull fell short and the pull continues on another connection: the line keeps
     * the connection it ended on and records this one as {@code fallback}.
     */
    public void fellBack(Conn from) {
      this.fellBackFrom = from.name();
    }

    /** The outcome the fetch itself reported (used when the asker only sees a boolean). */
    public void reported(ClosureFetchOutcome outcome) {
      this.reported = outcome;
    }

    /** The reported outcome, or {@code SERVED}/{@code FETCH_FAILED} from {@code held}. */
    public ClosureFetchOutcome reportedOr(boolean held) {
      if (reported != null) {
        return reported;
      }
      return held ? ClosureFetchOutcome.SERVED : ClosureFetchOutcome.FETCH_FAILED;
    }
  }

  /** The pull bound on this thread, or {@code null}. */
  public static Pull current() {
    return CURRENT.isBound() ? CURRENT.get() : null;
  }

  /**
   * Start one pull record, or return {@code null} when the timers are off. {@code rung} is {@link
   * #NO_RUNG} off the ladder.
   */
  public static Pull begin(String path, int rung, Object source, DemoPoint point) {
    if (active == null) {
      return null;
    }
    return new Pull(path, rung, String.valueOf(source), point, System.nanoTime());
  }

  /** Run {@code body} with {@code pull} bound as {@link #current()}; {@code null} runs it bare. */
  public static <T> T within(Pull pull, Supplier<T> body) {
    if (pull == null) {
      return body.get();
    }
    return ScopedValue.where(CURRENT, pull).call(body::get);
  }

  /** Finish {@code pull} with {@code outcome} on the installed timers; no-op when either is off. */
  public static void finish(Pull pull, ClosureFetchOutcome outcome) {
    ClosurePullTimers t = active;
    if (pull != null && t != null) {
      t.record(pull, outcome);
    }
  }

  /** Per {@code conn/locked} summary bucket. */
  private static final class Bucket {
    int n;
    int held;
    long bytes;
    long[] ms = new long[64];
    int samples;
    final Map<ClosureFetchOutcome, Integer> outcomes = new EnumMap<>(ClosureFetchOutcome.class);

    void add(long millis, ClosureFetchOutcome outcome, long b) {
      n++;
      bytes += b;
      if (outcome.held() && outcome != ClosureFetchOutcome.ALREADY_HELD) {
        held++;
      }
      outcomes.merge(outcome, 1, Integer::sum);
      if (samples < MAX_SAMPLES) {
        if (samples == ms.length) {
          ms = Arrays.copyOf(ms, samples * 2);
        }
        ms[samples++] = millis;
      }
    }
  }

  private final Consumer<String> sink;
  private final LongSupplier wallMillis;
  private final long summaryMillis;
  private final Object lock = new Object();
  private final Map<String, Bucket> buckets = new TreeMap<>();
  private final Map<String, Integer> heldByRung = new LinkedHashMap<>();
  private long lastSummaryWall;
  private long totalPulls;

  /** Appended to each summary (the fetch-link status); {@code null} = nothing. */
  private volatile Supplier<String> status;

  /** Production timers logging at INFO. */
  public ClosurePullTimers() {
    this(
        line -> LOG.log(System.Logger.Level.INFO, line),
        System::currentTimeMillis,
        DEFAULT_SUMMARY_MILLIS);
  }

  /** Explicit sink and clock, for tests. */
  public ClosurePullTimers(Consumer<String> sink, LongSupplier wallMillis, long summaryMillis) {
    this.sink = sink;
    this.wallMillis = wallMillis;
    this.summaryMillis = summaryMillis;
    this.lastSummaryWall = wallMillis.getAsLong();
  }

  /** Record one finished pull: emit its line and fold it into the summary. */
  void record(Pull p, ClosureFetchOutcome outcome) {
    long millis = (System.nanoTime() - p.startNanos) / 1_000_000L;
    boolean locked = p.ageMillis >= 0 && p.ageMillis < STRANGER_LOCK_MILLIS;
    String line =
        "⏱️ closure-pull path="
            + p.path
            + " rung="
            + (p.rung < 0 ? "-" : Integer.toString(p.rung))
            + " src="
            + p.source
            + " eb="
            + hex12(p.point)
            + " slot="
            + (p.point == null ? -1 : p.point.slot())
            + " conn="
            + p.conn
            + " age_ms="
            + p.ageMillis
            + " locked="
            + (p.ageMillis < 0 ? "?" : locked ? "yes" : "no")
            + " setup_ms="
            + p.setupNanos / 1_000_000L
            + " ms="
            + millis
            + " outcome="
            + outcome
            + " bytes="
            + p.bytes
            + " txs="
            + p.txs
            + " fallback="
            + (p.fellBackFrom == null ? "-" : p.fellBackFrom);
    String summary = null;
    long now = wallMillis.getAsLong();
    synchronized (lock) {
      totalPulls++;
      String key = p.conn + "/" + (p.ageMillis < 0 ? "unknown" : locked ? "locked" : "aged");
      buckets.computeIfAbsent(key, k -> new Bucket()).add(millis, outcome, p.bytes);
      if (outcome.held() && outcome != ClosureFetchOutcome.ALREADY_HELD) {
        heldByRung.merge(p.path + (p.rung < 0 ? "" : Integer.toString(p.rung)), 1, Integer::sum);
      }
      if (now - lastSummaryWall >= summaryMillis) {
        summary = renderSummary(now);
      }
    }
    sink.accept(line);
    if (summary != null) {
      sink.accept(summary);
    }
  }

  /** Emit the summary now (tests, shutdown). Returns the line. */
  public String summaryNow() {
    String summary;
    synchronized (lock) {
      summary = renderSummary(wallMillis.getAsLong());
    }
    sink.accept(summary);
    return summary;
  }

  /** Append {@code status} (for example {@code LeiosFetchLinks::status}) to every summary. */
  public void setStatus(Supplier<String> status) {
    this.status = status;
  }

  /** Pulls recorded since construction (tests/ops). */
  public long totalPulls() {
    synchronized (lock) {
      return totalPulls;
    }
  }

  /** Caller holds {@link #lock}. Resets the window. */
  private String renderSummary(long now) {
    StringBuilder sb = new StringBuilder("⏱️ closure-pull-summary window_s=");
    sb.append((now - lastSummaryWall) / 1000);
    for (Map.Entry<String, Bucket> e : buckets.entrySet()) {
      Bucket b = e.getValue();
      long[] sorted = Arrays.copyOf(b.ms, b.samples);
      Arrays.sort(sorted);
      sb.append(" | ")
          .append(e.getKey())
          .append(" n=")
          .append(b.n)
          .append(" held=")
          .append(b.held)
          .append(" p50=")
          .append(pct(sorted, 50))
          .append(" p90=")
          .append(pct(sorted, 90))
          .append(" max=")
          .append(sorted.length == 0 ? 0 : sorted[sorted.length - 1])
          .append(" bytes=")
          .append(b.bytes)
          .append(" outcomes=");
      boolean first = true;
      for (Map.Entry<ClosureFetchOutcome, Integer> o : b.outcomes.entrySet()) {
        sb.append(first ? "" : ",").append(o.getKey()).append(':').append(o.getValue());
        first = false;
      }
    }
    sb.append(" | held_by_rung=").append(heldByRung.isEmpty() ? "-" : heldByRung.toString());
    Supplier<String> extra = status;
    if (extra != null) {
      sb.append(" | ").append(extra.get());
    }
    buckets.clear();
    heldByRung.clear();
    lastSummaryWall = now;
    return sb.toString();
  }

  private static long pct(long[] sorted, int p) {
    if (sorted.length == 0) {
      return 0;
    }
    int idx = (int) Math.min(sorted.length - 1, ((long) p * sorted.length) / 100);
    return sorted[idx];
  }

  private static String hex12(DemoPoint point) {
    if (point == null || point.ebHash() == null) {
      return "?";
    }
    String hex = HEX.formatHex(point.ebHash());
    return hex.length() <= 12 ? hex : hex.substring(0, 12);
  }
}
