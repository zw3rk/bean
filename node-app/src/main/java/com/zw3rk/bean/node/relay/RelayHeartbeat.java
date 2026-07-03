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

import com.zw3rk.bean.network.protocols.Tip;
import java.util.Optional;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * The periodic relay-fleet health heartbeat (plan {@code lode/plan/relay-metrics-tracking.md} §B).
 * On each tick it reads the {@link RelayPeerRegistry} peer counts and the served window {@link Tip}
 * and emits one structured, scrapable line carrying:
 *
 * <ul>
 *   <li><b>external peers</b> — distinct real pools pulling on the fan-out port (the retire-socat
 *       readiness number), split from the fly-6PN swarm siblings, and further split out as
 *       <b>ext-parked</b> — the subset currently parked at the served tip (caught up, awaiting the
 *       next block), the sharpest "real pools follow us in real time" signal;
 *   <li><b>served tip</b> — slot + block number the relay is fanning out;
 *   <li><b>parked</b> — the tip did NOT advance across this heartbeat interval. This is the cheap,
 *       zero-extra-plumbing backhaul-stall detector: a following relay whose served tip is frozen
 *       is not receiving new blocks from its upstream (the {@code fly-proxy} backhaul stall class).
 *       It cannot see the producer's absolute tip without new upstream hooks (out of scope for this
 *       package, which deliberately touches only {@code RelayService} + the callbacks + {@code
 *       window.tip()}), so it reports forward-progress rather than an absolute lag number.
 * </ul>
 *
 * <p>The line is intentionally cheap for the 256&nbsp;MB relay box: one virtual thread that sleeps
 * for the interval and emits a single line (plan §6 prefers scrapable log lines over a metrics
 * server). {@link #csvHeader()}/{@link Sample#csvRow()} expose the same signal in CSV form so a
 * scraper or a future file writer can persist {@code relay-health-<net>.csv} (plan §5) without this
 * class opening a file on the disk-free relay.
 *
 * <p>Tick state (the previous tip slot) is confined to this instance; {@link #tick()} is {@code
 * synchronized} so the background loop and any observability caller stay consistent.
 */
public final class RelayHeartbeat implements AutoCloseable {

  /** Sentinel: no previous tip observed yet (so the first tick has no parked baseline). */
  private static final long NO_BASELINE = Long.MIN_VALUE;

  private final RelayPeerRegistry registry;
  private final Supplier<Tip> tip;
  private final String network;
  private final long intervalMillis;
  private final Consumer<String> lineSink;

  private long prevTipSlot = NO_BASELINE;
  private volatile Sample lastSample;
  private volatile boolean running;
  private volatile Thread thread;

  /** Production heartbeat: emit each line to stdout. */
  public RelayHeartbeat(
      RelayPeerRegistry registry, Supplier<Tip> tip, long networkMagic, long intervalMillis) {
    this(registry, tip, networkMagic, intervalMillis, System.out::println);
  }

  /**
   * As above, but with an injectable line sink (tests capture the emitted lines; a future package
   * could tee them to a CSV file / the sentry ingest).
   */
  public RelayHeartbeat(
      RelayPeerRegistry registry,
      Supplier<Tip> tip,
      long networkMagic,
      long intervalMillis,
      Consumer<String> lineSink) {
    this.registry = registry;
    this.tip = tip;
    this.network = networkName(networkMagic);
    this.intervalMillis = Math.max(1L, intervalMillis);
    this.lineSink = lineSink;
  }

  /** Begin ticking on a virtual thread every {@code intervalMillis} until {@link #close()}. */
  public void start() {
    running = true;
    thread =
        Thread.ofVirtual()
            .name("relay-heartbeat-" + network)
            .start(
                () -> {
                  while (running) {
                    try {
                      Thread.sleep(intervalMillis);
                    } catch (InterruptedException e) {
                      Thread.currentThread().interrupt();
                      return; // shutdown
                    }
                    if (!running) {
                      return;
                    }
                    try {
                      tick();
                    } catch (RuntimeException e) {
                      // A heartbeat must never take the relay down: log and keep beating.
                      System.err.println("relay heartbeat tick failed, continuing: " + e);
                    }
                  }
                });
  }

  /**
   * Compute + emit ONE heartbeat sample. Deterministic (no sleeping) so it is called by the
   * background loop and driven directly by tests. Updates the tip baseline used for the next tick's
   * parked detection.
   */
  public synchronized Sample tick() {
    Tip current = tip.get();
    long slot = current.point().slotNo();
    long block = current.blockNo();
    boolean firstTick = prevTipSlot == NO_BASELINE;
    long advance = firstTick ? 0L : slot - prevTipSlot;
    boolean parked = !firstTick && advance <= 0L; // no forward progress ⇒ possible backhaul stall
    prevTipSlot = slot;

    RelayPeerRegistry.Snapshot peers = registry.snapshot();
    Sample sample =
        new Sample(
            System.currentTimeMillis(),
            network,
            slot,
            block,
            advance,
            parked,
            peers.externalParkedPeers(),
            peers.externalPeers(),
            peers.internalPeers(),
            peers.activeConnections());
    lastSample = sample;
    lineSink.accept(sample.logLine());
    return sample;
  }

  /** The most recent emitted sample (for observability / a health probe), if any. */
  public Optional<Sample> lastSample() {
    return Optional.ofNullable(lastSample);
  }

  @Override
  public void close() {
    running = false;
    Thread t = thread;
    if (t != null) {
      t.interrupt(); // wake it out of the interval sleep so it exits promptly
    }
  }

  /**
   * The CSV header for a {@code relay-health-<net>.csv} stream (matches {@link Sample#csvRow()}).
   */
  public static String csvHeader() {
    return "ts_ms,net,served_tip_slot,served_tip_block,tip_advance,parked,external_parked_peers,"
        + "external_peers,internal_peers,active_conns";
  }

  /** Map a network magic to its short name; an unknown magic falls back to {@code magic-<n>}. */
  static String networkName(long magic) {
    if (magic == 764824073L) {
      return "mainnet";
    }
    if (magic == 2L) {
      return "preview";
    }
    if (magic == 1L) {
      return "preprod";
    }
    if (magic == 164L) {
      return "leios";
    }
    return "magic-" + magic;
  }

  /**
   * One heartbeat reading.
   *
   * @param timestampMillis wall-clock time of the tick
   * @param network the short network name ({@code preview}/{@code preprod}/{@code mainnet}/{@code
   *     leios} or {@code magic-<n>})
   * @param servedTipSlot the served window tip slot ({@code -1} at origin)
   * @param servedTipBlock the served window tip block number
   * @param tipAdvance slots gained since the previous tick ({@code 0} on the first tick; {@code
   *     <=0} ⇒ parked)
   * @param parked the tip did not advance across the interval — a backhaul-stall signal
   * @param externalParkedPeers distinct real external peers parked at the served tip (the sharpest
   *     retire-socat readiness number — real pools following us in real time)
   * @param externalPeers distinct real external peers currently pulling (the retire-socat number)
   * @param internalPeers distinct fly-6PN swarm siblings currently connected
   * @param activeConnections total live inbound connections
   */
  public record Sample(
      long timestampMillis,
      String network,
      long servedTipSlot,
      long servedTipBlock,
      long tipAdvance,
      boolean parked,
      int externalParkedPeers,
      int externalPeers,
      int internalPeers,
      int activeConnections) {

    /** A one-line, emoji-tagged, greppable heartbeat for the node log. */
    public String logLine() {
      return String.format(
          "💓 [relay %s] tip slot=%d blk=%d Δ=%d | peers ext-parked=%d ext=%d int=%d conns=%d%s",
          network,
          servedTipSlot,
          servedTipBlock,
          tipAdvance,
          externalParkedPeers,
          externalPeers,
          internalPeers,
          activeConnections,
          parked ? " ⚠ PARKED (backhaul stall?)" : "");
    }

    /** The CSV row matching {@link RelayHeartbeat#csvHeader()}. */
    public String csvRow() {
      return String.format(
          "%d,%s,%d,%d,%d,%d,%d,%d,%d,%d",
          timestampMillis,
          network,
          servedTipSlot,
          servedTipBlock,
          tipAdvance,
          parked ? 1 : 0,
          externalParkedPeers,
          externalPeers,
          internalPeers,
          activeConnections);
    }
  }
}
