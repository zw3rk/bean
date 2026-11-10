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
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * <b>EB phase timers</b> (default off): splits what bean does for an endorser block it announces,
 * from forge to the voters having what they need, into build, store, announcement-to-first-offer,
 * per-peer LeiosFetch serving and last-tx-served. One {@code ⏱ eb-phases} line per announced EB.
 *
 * <p>Switched on with {@code -D}{@value #PROPERTY}{@code =true}. Off, no instance is installed and
 * every hook site is {@code EbPhaseTimers t = active(); if (t != null)} — one volatile read, no
 * clock read, no allocation. On, the hooks take {@link System#nanoTime()} stamps and touch a
 * bounded map under one monitor; nothing is logged per transaction or per request. It changes no decision.
 *
 * <p>Only EBs this node announced are tracked: a serve or offer for any other EB hash is ignored.
 * The line is emitted {@link #DEFAULT_FLUSH_MILLIS} after the EB was published (serving continues
 * for a while after the vote window), or by {@link #flush}.
 *
 * <p>Fields: {@code build} = tx selection + EB body build + hash (forge thread); {@code store} =
 * producer-store publish + demo-store mirror; {@code firstOffer} = median over peers of
 * announcement put to the first {@code BlockOffer}/{@code BlockTxsOffer} sent to that peer;
 * {@code serve} = LeiosFetch {@code BlockTxsRequest} replies, with the per-request total
 * (lookup + encode + write) p50/max, and {@code perTxUs} = that total per tx served; {@code
 * lastServed} = announcement put to the last tx reply written, maximum over peers.
 */
public final class EbPhaseTimers {

  /** The switch; default false. */
  public static final String PROPERTY = "cardano.bean.leios.ebPhaseTimers";

  /** Delay between an EB being published and its line being emitted. */
  public static final long DEFAULT_FLUSH_MILLIS = 60_000L;

  private static final System.Logger LOG = System.getLogger(EbPhaseTimers.class.getName());
  private static final HexFormat HEX = HexFormat.of();
  private static final int MAX_TRACKED = 32;
  private static final int MAX_REQUEST_SAMPLES = 4096;

  private static volatile EbPhaseTimers active;

  /** The installed timers, or {@code null} (off) — the whole hot-path gate. */
  public static EbPhaseTimers active() {
    return active;
  }

  /** Install (or, with {@code null}, remove) the process-wide timers. */
  public static void install(EbPhaseTimers timers) {
    active = timers;
  }

  /** Whether the system property asks for the timers. */
  public static boolean propertyOn() {
    return Boolean.getBoolean(PROPERTY);
  }

  /** The numbers of one finished line, for the metrics hook. Durations are -1 when unobserved. */
  public record Report(
      String eb,
      int txs,
      long bytes,
      long buildMs,
      long storeMs,
      long firstOfferMs,
      int peers,
      int requests,
      long servedTxs,
      long requestP50Ms,
      long requestMaxMs,
      long perTxUs,
      long lastServedMs) {}

  private static final class Peer {
    long firstAnnounceSentNanos;
    long firstOfferNanos;
    long lastServedNanos;
    int requests;
    long txs;
  }

  private static final class Eb {
    int txs;
    long bytes;
    long buildNanos = -1;
    long storeNanos;
    long announcedNanos;
    long lookupNanos;
    long encodeNanos;
    long writeNanos;
    final Map<String, Peer> peers = new LinkedHashMap<>();
    long[] requestNanos = new long[16];
    int requestCount;
  }

  private static final class FlushThreads {
    static final ScheduledExecutorService SCHEDULER =
        Executors.newSingleThreadScheduledExecutor(
            r -> {
              Thread t = new Thread(r, "eb-phase-timers-flush");
              // WS78: diagnostics only. A dead flush thread stops the eb-phases lines; it must
              // never halt the producer, so it logs instead of taking NodeFatal.HANDLER.
              t.setUncaughtExceptionHandler(
                  (th, e) ->
                      LOG.log(
                          System.Logger.Level.WARNING,
                          "eb-phase-timers flush thread died; EB phase lines stop",
                          e));
              t.setDaemon(true);
              return t;
            });
  }

  private final Consumer<String> sink;
  private final long flushMillis;
  private final Object lock = new Object();
  private final Map<String, Eb> ebs = new LinkedHashMap<>();
  private volatile Consumer<Report> reportListener = r -> {};

  /** Production timers logging at INFO, flushing {@link #DEFAULT_FLUSH_MILLIS} after publish. */
  public EbPhaseTimers() {
    this(line -> LOG.log(System.Logger.Level.INFO, line), DEFAULT_FLUSH_MILLIS);
  }

  /** Explicit sink; a negative {@code flushMillis} never schedules (tests call {@link #flush}). */
  public EbPhaseTimers(Consumer<String> sink, long flushMillis) {
    this.sink = sink;
    this.flushMillis = flushMillis;
  }

  /** Be told each finished report (the Prometheus histograms); replaces any earlier listener. */
  public void setReportListener(Consumer<Report> listener) {
    this.reportListener = listener == null ? r -> {} : listener;
  }

  // ------------------------------------------------------------------ producer side

  /**
   * An EB was built and published: {@code buildNanos} for selection + body + hash, {@code
   * storeNanos} for the producer-store publish and the demo-store mirror. Starts the flush clock.
   */
  public void published(
      byte[] ebHash, int txs, long bytes, long buildNanos, long storeNanos) {
    String key = HEX.formatHex(ebHash);
    synchronized (lock) {
      Eb e = ebs.computeIfAbsent(key, k -> new Eb());
      e.txs = txs;
      e.bytes = bytes;
      e.buildNanos = buildNanos;
      e.storeNanos += storeNanos;
      while (ebs.size() > MAX_TRACKED) {
        var it = ebs.entrySet().iterator();
        it.next();
        it.remove();
      }
    }
    if (flushMillis >= 0) {
      FlushThreads.SCHEDULER.schedule(() -> flush(ebHash), flushMillis, TimeUnit.MILLISECONDS);
    }
  }

  /** The announcement is about to be handed to the notification log: the t=0 of the peer phases. */
  public void announced(byte[] ebHash) {
    long now = System.nanoTime();
    synchronized (lock) {
      Eb e = ebs.computeIfAbsent(HEX.formatHex(ebHash), k -> new Eb());
      if (e.announcedNanos == 0) {
        e.announcedNanos = now;
      }
      while (ebs.size() > MAX_TRACKED) { // announced-only entries are capped like published()
        var it = ebs.entrySet().iterator();
        it.next();
        it.remove();
      }
    }
  }

  // ------------------------------------------------------------------ notify / fetch side

  /** A LeiosNotify message was written to {@code peer}; only announcement and offers count. */
  public void notifySent(DemoLeiosNotify served, String peer) {
    byte[] hash;
    boolean offer;
    switch (served) {
      case DemoLeiosNotify.BlockAnnouncement a -> {
        hash = a.announcement().ebHash();
        offer = false;
      }
      case DemoLeiosNotify.BlockOffer o -> {
        hash = o.point().ebHash();
        offer = true;
      }
      case DemoLeiosNotify.BlockTxsOffer o -> {
        hash = o.point().ebHash();
        offer = true;
      }
      default -> {
        return;
      }
    }
    long now = System.nanoTime();
    synchronized (lock) {
      Eb e = ebs.get(HEX.formatHex(hash));
      if (e == null) {
        return;
      }
      Peer p = e.peers.computeIfAbsent(peer, k -> new Peer());
      if (offer) {
        if (p.firstOfferNanos == 0) {
          p.firstOfferNanos = now;
        }
      } else if (p.firstAnnounceSentNanos == 0) {
        p.firstAnnounceSentNanos = now;
      }
    }
  }

  /**
   * One {@code BlockTxsRequest} was answered: {@code txs} bodies, the three stages in nanoseconds.
   * Called after the reply was written.
   */
  public void served(
      byte[] ebHash,
      String peer,
      int txs,
      long lookupNanos,
      long encodeNanos,
      long writeNanos) {
    long now = System.nanoTime();
    synchronized (lock) {
      Eb e = ebs.get(HEX.formatHex(ebHash));
      if (e == null) {
        return;
      }
      Peer p = e.peers.computeIfAbsent(peer, k -> new Peer());
      p.requests++;
      p.txs += txs;
      p.lastServedNanos = now;
      e.lookupNanos += lookupNanos;
      e.encodeNanos += encodeNanos;
      e.writeNanos += writeNanos;
      if (e.requestCount < MAX_REQUEST_SAMPLES) {
        if (e.requestCount == e.requestNanos.length) {
          e.requestNanos = Arrays.copyOf(e.requestNanos, e.requestCount * 2);
        }
        e.requestNanos[e.requestCount++] = lookupNanos + encodeNanos + writeNanos;
      }
    }
  }

  // ------------------------------------------------------------------ line

  /** Emit and forget this EB's line. Returns the line, or {@code null} if it was not tracked. */
  public String flush(byte[] ebHash) {
    String key = HEX.formatHex(ebHash);
    Eb e;
    synchronized (lock) {
      e = ebs.remove(key);
    }
    if (e == null) {
      return null;
    }
    Report r = report(key.substring(0, 12), e);
    String line = render(r, e);
    try {
      sink.accept(line);
      reportListener.accept(r);
    } catch (RuntimeException failed) {
      // A timer must never disturb the path it observes.
    }
    return line;
  }

  private static Report report(String ebShort, Eb e) {
    List<Long> offerMs = new ArrayList<>();
    long lastServed = -1;
    long servedTxs = 0;
    for (Peer p : e.peers.values()) {
      servedTxs += p.txs;
      if (e.announcedNanos != 0 && p.firstOfferNanos != 0) {
        offerMs.add(Math.max(0, p.firstOfferNanos - e.announcedNanos) / 1_000_000L);
      }
      if (e.announcedNanos != 0 && p.lastServedNanos != 0) {
        lastServed = Math.max(lastServed, (p.lastServedNanos - e.announcedNanos) / 1_000_000L);
      }
    }
    long[] req = Arrays.copyOf(e.requestNanos, e.requestCount);
    Arrays.sort(req);
    long total = e.lookupNanos + e.encodeNanos + e.writeNanos;
    int served = (int) e.peers.values().stream().filter(p -> p.requests > 0).count();
    return new Report(
        ebShort,
        e.txs,
        e.bytes,
        e.buildNanos < 0 ? -1 : e.buildNanos / 1_000_000L,
        e.storeNanos / 1_000_000L,
        offerMs.isEmpty() ? -1 : offerMs.stream().sorted().toList().get(offerMs.size() / 2),
        served,
        e.requestCount,
        servedTxs,
        req.length == 0 ? -1 : req[Math.max(0, (int) Math.ceil(req.length / 2.0) - 1)] / 1_000_000L,
        req.length == 0 ? -1 : req[req.length - 1] / 1_000_000L,
        servedTxs == 0 ? -1 : total / 1_000L / servedTxs,
        lastServed);
  }

  private static String render(Report r, Eb e) {
    return "⏱ eb-phases: eb="
        + r.eb()
        + " txs="
        + r.txs()
        + " bytes="
        + r.bytes()
        + " build="
        + ms(r.buildMs())
        + " store="
        + ms(r.storeMs())
        + " firstOffer="
        + ms(r.firstOfferMs())
        + " serve{peers="
        + r.peers()
        + ", reqs="
        + r.requests()
        + ", txs="
        + r.servedTxs()
        + ", p50="
        + ms(r.requestP50Ms())
        + ", max="
        + ms(r.requestMaxMs())
        + ", perTxUs="
        + (r.perTxUs() < 0 ? "n/a" : Long.toString(r.perTxUs()))
        + ", lookupUs="
        + e.lookupNanos / 1_000L
        + ", encodeUs="
        + e.encodeNanos / 1_000L
        + ", writeUs="
        + e.writeNanos / 1_000L
        + "} lastServed="
        + ms(r.lastServedMs());
  }

  private static String ms(long v) {
    return v < 0 ? "n/a" : v + "ms";
  }
}
