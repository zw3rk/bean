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

import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.BooleanSupplier;

/**
 * Per-link counters of the pipelined LeiosNotify consumers ({@link LeiosNotifyWindow}), and the
 * once-a-minute status line that reports them as <b>rates between samples</b>, never as cumulative
 * totals.
 *
 * <p>One process-wide instance ({@link #shared()}): the links are created on a dozen independent
 * reconnect loops and read by one reporter, the same shape as {@code ClosurePullTimers.active()}.
 * It holds only counters, and only at depth above 1 — the unarmed node registers nothing.
 *
 * <p>With {@link LeiosNotifyDiag#DIAG_PROPERTY} armed the totals also carry {@code majSilent},
 * the majority-silent episodes so far (see {@link #trackMajoritySilent}); disarmed the line is
 * exactly the shape above.
 *
 * <p>The line reads, per link ({@code role:host:port}): {@code out} the requests outstanding now,
 * {@code rep} replies in the last interval, {@code votes} votes received, {@code offers}/{@code
 * ann} offers and announcements, {@code busy%} the share of the interval the receive thread spent
 * between receives (handling a reply rather than waiting for one), {@code conn} connections opened,
 * and on the standing link the off-loop offer worker's {@code q} queue depth, {@code done} offers
 * handled, {@code spill} offers handed to the closure ladder because the queue was full, and {@code
 * left} offers handed to it because the worker had stopped (the connection ended).
 */
public final class LeiosNotifyPipelineStats {

  private static final System.Logger LOG =
      System.getLogger(LeiosNotifyPipelineStats.class.getName());

  private static final LeiosNotifyPipelineStats SHARED = new LeiosNotifyPipelineStats();

  /** How often the reporter logs. */
  static final long REPORT_PERIOD_MILLIS = TimeUnit.MINUTES.toMillis(1);

  private final ConcurrentHashMap<String, Link> links = new ConcurrentHashMap<>();
  private final AtomicBoolean reporterStarted = new AtomicBoolean();

  /** The process-wide instance the production windows report into. */
  public static LeiosNotifyPipelineStats shared() {
    return SHARED;
  }

  /** A fresh, private instance (tests). */
  LeiosNotifyPipelineStats() {}

  /** One link's counters. Writers: its receive thread and its offer worker. */
  public static final class Link {
    final String label;
    final LongAdder requests = new LongAdder();
    final LongAdder replies = new LongAdder();
    final LongAdder voteMessages = new LongAdder();
    final LongAdder votes = new LongAdder();
    final LongAdder offers = new LongAdder();
    final LongAdder announcements = new LongAdder();
    final LongAdder busyNanos = new LongAdder();
    final LongAdder waitNanos = new LongAdder();
    final LongAdder connections = new LongAdder();
    final AtomicInteger outstanding = new AtomicInteger();
    final AtomicInteger offerQueue = new AtomicInteger();
    final LongAdder offersHandled = new LongAdder();
    final LongAdder offersSpilled = new LongAdder();
    final LongAdder offersLeft = new LongAdder();
    final LongAdder quits = new LongAdder();

    /** The previous report's readings, for the marginal rates; touched by the reporter only. */
    private final long[] last = new long[Field.values().length];

    Link(String label) {
      this.label = label;
    }

    void disconnect() {
      outstanding.set(0);
      offerQueue.set(0);
    }

    /** Requests sent so far on this link, across its connections (tests/ops). */
    public long requests() {
      return requests.sum();
    }

    /** Replies received so far on this link (tests/ops). */
    public long replies() {
      return replies.sum();
    }

    /** Votes received so far on this link (tests/ops). */
    public long votes() {
      return votes.sum();
    }

    /** Offers handed to the closure ladder because the offer queue was full (tests/ops). */
    public long offersSpilled() {
      return offersSpilled.sum();
    }

    /** W41 quits that read every owed reply and the producer's {@code MsgDone} (tests/ops). */
    public long quits() {
      return quits.sum();
    }

    /** Offers handed to the closure ladder because the worker had stopped (tests/ops). */
    public long offersLeft() {
      return offersLeft.sum();
    }

    long read(Field f) {
      return switch (f) {
        case REPLIES -> replies.sum();
        case VOTES -> votes.sum();
        case OFFERS -> offers.sum();
        case ANNOUNCEMENTS -> announcements.sum();
        case BUSY -> busyNanos.sum();
        case WAIT -> waitNanos.sum();
        case HANDLED -> offersHandled.sum();
        case SPILLED -> offersSpilled.sum();
        case LEFT -> offersLeft.sum();
      };
    }
  }

  /** The cumulative counters a report turns into per-interval deltas. */
  enum Field {
    REPLIES,
    VOTES,
    OFFERS,
    ANNOUNCEMENTS,
    BUSY,
    WAIT,
    HANDLED,
    SPILLED,
    LEFT
  }

  /** The counters for {@code label}, created on first use; counts one more connection. */
  Link connect(String label) {
    Link link = links.computeIfAbsent(label, Link::new);
    link.connections.increment();
    return link;
  }

  /** The counters for {@code label}, or {@code null} (tests). */
  Link link(String label) {
    return links.get(label);
  }

  /**
   * Start the once-a-minute reporter on a virtual thread, at most once per instance; it stops when
   * {@code running} goes false.
   */
  public void startReporter(BooleanSupplier running) {
    if (!reporterStarted.compareAndSet(false, true)) {
      return;
    }
    Thread.ofVirtual()
        .name("leios-notify-pipeline-stats")
        // WS78: node-wide; it catches its own RuntimeException, anything else halts (NodeFatal).
        .uncaughtExceptionHandler(com.zw3rk.bean.network.mux.NodeFatal.HANDLER)
        .start(
            () -> {
              try {
                while (running.getAsBoolean()) {
                  Thread.sleep(REPORT_PERIOD_MILLIS);
                  String line = report();
                  if (line != null) {
                    LOG.log(System.Logger.Level.INFO, line);
                  }
                }
              } catch (InterruptedException stopped) {
                Thread.currentThread().interrupt();
              } catch (RuntimeException e) {
                LOG.log(System.Logger.Level.WARNING, "🌿 notify-pipe: reporter stopped: " + e);
              }
            });
  }

  /**
   * One status line: every link's deltas since the previous call (the first call reports from
   * zero), or {@code null} when no link exists. Called by one thread at a time.
   *
   * <p>With {@link LeiosNotifyDiag#DIAG_PROPERTY} armed this also runs the majority-silent alarm
   * (see {@link #trackMajoritySilent}) and appends its episode counter; disarmed the line is
   * exactly what it always was.
   */
  synchronized String report() {
    if (links.isEmpty()) {
      return null;
    }
    Map<String, Link> sorted = new TreeMap<>(links);
    StringBuilder line = new StringBuilder(64 + 128 * sorted.size());
    long totalReplies = 0;
    long totalVotes = 0;
    int totalOut = 0;
    int silentLinks = 0;
    int depth = LeiosNotifyWindow.configuredDepth();
    StringBuilder perLink = new StringBuilder();
    for (Link link : sorted.values()) {
      long[] now = new long[Field.values().length];
      for (Field f : Field.values()) {
        now[f.ordinal()] = link.read(f);
      }
      long dReplies = now[Field.REPLIES.ordinal()] - link.last[Field.REPLIES.ordinal()];
      long dVotes = now[Field.VOTES.ordinal()] - link.last[Field.VOTES.ordinal()];
      long dOffers = now[Field.OFFERS.ordinal()] - link.last[Field.OFFERS.ordinal()];
      long dAnn = now[Field.ANNOUNCEMENTS.ordinal()] - link.last[Field.ANNOUNCEMENTS.ordinal()];
      long dBusy = now[Field.BUSY.ordinal()] - link.last[Field.BUSY.ordinal()];
      long dWait = now[Field.WAIT.ordinal()] - link.last[Field.WAIT.ordinal()];
      long dHandled = now[Field.HANDLED.ordinal()] - link.last[Field.HANDLED.ordinal()];
      long dSpilled = now[Field.SPILLED.ordinal()] - link.last[Field.SPILLED.ordinal()];
      long dLeft = now[Field.LEFT.ordinal()] - link.last[Field.LEFT.ordinal()];
      System.arraycopy(now, 0, link.last, 0, now.length);
      int out = link.outstanding.get();
      totalReplies += dReplies;
      totalVotes += dVotes;
      totalOut += out;
      if (out == depth && dReplies == 0) {
        silentLinks++;
      }
      long busyPct = dBusy + dWait <= 0 ? 0 : Math.round(100.0 * dBusy / (dBusy + dWait));
      perLink
          .append(" | ")
          .append(link.label)
          .append(" out=")
          .append(out)
          .append(" rep=")
          .append(dReplies)
          .append(" votes=")
          .append(dVotes)
          .append(" offers=")
          .append(dOffers)
          .append(" ann=")
          .append(dAnn)
          .append(" busy=")
          .append(busyPct)
          .append("% conn=")
          .append(link.connections.sum());
      if (dHandled != 0 || dSpilled != 0 || dLeft != 0 || link.offerQueue.get() != 0) {
        perLink
            .append(" q=")
            .append(link.offerQueue.get())
            .append(" done=")
            .append(dHandled)
            .append(" spill=")
            .append(dSpilled)
            .append(" left=")
            .append(dLeft);
      }
    }
    String alarmToken = trackMajoritySilent(silentLinks, sorted.size());
    line.append("🌿 notify-pipe (per ")
        .append(REPORT_PERIOD_MILLIS / 1000)
        .append(" s): depth=")
        .append(depth)
        .append(" links=")
        .append(sorted.size())
        .append(" out=")
        .append(totalOut)
        .append(" rep=")
        .append(totalReplies)
        .append(" votes=")
        .append(totalVotes)
        .append(alarmToken)
        .append(perLink);
    return line.toString();
  }

  /** Consecutive majority-silent samples (a healthy sample resets). Guarded by {@code this}. */
  private int silentSamples;

  /** Whether a majority-silent episode is open (exactly one WARN per open and per close). */
  private boolean silentEpisode;

  /** Majority-silent episodes so far; the counter on the periodic status line. */
  private long silentEpisodes;

  /** Silent samples since the last in-episode thread dump (the rate limit). */
  private int samplesSinceDump;

  /** Majority-silent episodes so far (tests/ops). */
  synchronized long silentEpisodes() {
    return silentEpisodes;
  }

  /** Whether a majority-silent episode is currently open (tests/ops). */
  synchronized boolean inSilentEpisode() {
    return silentEpisode;
  }

  /**
   * The majority-silent alarm (see {@link LeiosNotifyDiag#DIAG_PROPERTY}): when a strict majority
   * of the registered notify links is fully outstanding ({@code out == depth}) with zero replies
   * in the interval, for {@link LeiosNotifyDiag#SILENT_SAMPLES_TO_ALARM} consecutive samples, the
   * intake as a whole has stalled — one node-wide WARN opens the episode and the JVM dumps its
   * notify (virtual) threads in-process; the first healthy sample closes it with one more WARN. A
   * single wedged upstream can never open an episode while the other links answer. Returns the
   * status-line counter token (empty when the diagnostics are off, so the line is unchanged).
   *
   * <p>Called under the same monitor as {@link #report}.
   */
  private String trackMajoritySilent(int silentLinks, int totalLinks) {
    if (!LeiosNotifyDiag.enabled()) {
      silentSamples = 0;
      samplesSinceDump = 0;
      silentEpisode = false;
      return "";
    }
    if (LeiosNotifyDiag.majoritySilent(silentLinks, totalLinks)) {
      silentSamples++;
      if (!silentEpisode) {
        if (silentSamples >= LeiosNotifyDiag.SILENT_SAMPLES_TO_ALARM) {
          silentEpisode = true;
          silentEpisodes++;
          samplesSinceDump = 0;
          LOG.log(
              System.Logger.Level.WARNING,
              "🌿 notify-pipe: MAJORITY-SILENT start: "
                  + silentLinks
                  + "/"
                  + totalLinks
                  + " notify links fully outstanding with zero replies for "
                  + silentSamples
                  + " consecutive samples — dumping leios-/notify threads");
          LOG.log(System.Logger.Level.INFO, LeiosNotifyDiag.dumpNotifyThreads());
        }
      } else if (++samplesSinceDump >= LeiosNotifyDiag.DUMP_EVERY_SILENT_SAMPLES) {
        samplesSinceDump = 0;
        LOG.log(
            System.Logger.Level.INFO,
            "🌿 notify-pipe: still MAJORITY-SILENT ("
                + silentLinks
                + "/"
                + totalLinks
                + " links, "
                + silentSamples
                + " consecutive samples):\n"
                + LeiosNotifyDiag.dumpNotifyThreads());
      }
    } else if (silentEpisode) {
      silentEpisode = false;
      silentSamples = 0;
      samplesSinceDump = 0;
      LOG.log(
          System.Logger.Level.WARNING,
          "🌿 notify-pipe: MAJORITY-SILENT end: "
              + silentLinks
              + "/"
              + totalLinks
              + " notify links silent — the intake is answering again");
    } else {
      silentSamples = 0;
      samplesSinceDump = 0;
    }
    return " majSilent=" + silentEpisodes;
  }
}
