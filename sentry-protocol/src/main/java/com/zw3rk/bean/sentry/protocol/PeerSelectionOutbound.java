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
package com.zw3rk.bean.sentry.protocol;

import com.zw3rk.bean.network.protocols.peerselection.MutablePeerMetrics;
import com.zw3rk.bean.network.protocols.peerselection.PeerSelectionLoop;
import com.zw3rk.bean.network.protocols.peerselection.PeerSelectionTargets;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * One network's <b>outbound</b> capture driven by master's peer-selection framework: a {@link
 * CaptureConnectionManager} (connect + handshake + the capture follow on activate) under a {@link
 * PeerSelectionLoop} (the live cold→warm→hot governor with metrics-weighted churn, bounded retries,
 * PeerSharing discovery, and PS-1/PS-3 address filtering). This replaces the sentry's hand-rolled
 * {@code PeerPool} + governor + {@code SentryFollower} reconnect loop for a network
 * (lode/plan/sentry-outbound-on-peerselection.md).
 *
 * <p>Targets: {@code active == established == targetPeers} (capture from every connected peer — a
 * sentry wants maximum vantage; the framework keeps the <em>fastest</em> hot via {@code
 * byQuality}), with a wider {@code known} discovery pool. The sentry is ledger-free, so the
 * big-ledger-peer targets are zero.
 */
public final class PeerSelectionOutbound implements AutoCloseable {

  private final Network network;
  private final PeerSelectionLoop loop;
  private final int
      maxActive; // the configured active target — the ceiling setActiveTarget restores to
  private final int
      knownTarget; // discovery-pool size — kept wide while shedding so restore is fast
  private final AtomicBoolean started = new AtomicBoolean(false);
  private volatile Thread runner;

  /** How often the loop re-evaluates when fully settled (ms) — picks up cooled-down peer-shares. */
  private static final long IDLE_MILLIS = 2_000;

  public PeerSelectionOutbound(
      Network network,
      List<PeerAddress> seeds,
      int targetPeers,
      int connectTimeoutMillis,
      int readTimeoutMillis,
      boolean peerSharing,
      byte[] hmacSecret,
      String hmacKeyId,
      SentryEventSink sink,
      CaptureState state,
      CaptureConfig config,
      KnownSet knownSet,
      BodyCaptureCoordinator bodyCoordinator,
      List<com.zw3rk.bean.network.protocols.peersharing.PeerAddress> advertisedSelf) {
    this(
        network,
        seeds,
        targetPeers,
        connectTimeoutMillis,
        readTimeoutMillis,
        peerSharing,
        hmacSecret,
        hmacKeyId,
        sink,
        state,
        config,
        knownSet,
        bodyCoordinator,
        advertisedSelf,
        BundledGeoResolver.load(),
        "");
  }

  /**
   * As above, plus the Workstream B geo enrichment: an offline {@link GeoResolver} and the sensor's
   * own coarse {@code sensorRegion}, threaded into the {@link CaptureConnectionManager} so the
   * {@code peer_handshake_complete} event carries the coarse labels (lode/plan/bean-sentry-
   * enrichment-design.md §B).
   */
  public PeerSelectionOutbound(
      Network network,
      List<PeerAddress> seeds,
      int targetPeers,
      int connectTimeoutMillis,
      int readTimeoutMillis,
      boolean peerSharing,
      byte[] hmacSecret,
      String hmacKeyId,
      SentryEventSink sink,
      CaptureState state,
      CaptureConfig config,
      KnownSet knownSet,
      BodyCaptureCoordinator bodyCoordinator,
      List<com.zw3rk.bean.network.protocols.peersharing.PeerAddress> advertisedSelf,
      GeoResolver geoResolver,
      String sensorRegion) {
    this.network = network;
    // One metrics instance shared by the loop (byQuality reads it) + the capture (markServed feeds
    // the delivery signal) — so the loop keeps the peers that deliver fresh tips fastest.
    MutablePeerMetrics metrics = new MutablePeerMetrics();
    CaptureConnectionManager cm =
        new CaptureConnectionManager(
            network,
            connectTimeoutMillis,
            readTimeoutMillis,
            peerSharing,
            hmacSecret,
            hmacKeyId,
            sink,
            state,
            config,
            knownSet,
            bodyCoordinator,
            advertisedSelf,
            metrics,
            geoResolver,
            sensorRegion);
    int active =
        Math.min(100, Math.max(1, targetPeers)); // active ≤ MAX_ACTIVE; hot = capture slots
    int known = Math.min(10_000, Math.max(64, active * 8)); // a wide discovery pool, known ≥ active
    this.maxActive = active;
    this.knownTarget = known;
    // established == active (no warm-but-not-capturing tier); big-ledger targets = 0 (no ledger).
    // root target 0 — the seeds are passed as LOCAL roots below (a permanent bootstrap anchor,
    // never
    // forgotten) so `known`/`pool` can never drain to 0 and wedge with no peer to retry.
    PeerSelectionTargets targets = new PeerSelectionTargets(0, known, active, active, 0, 0, 0);
    this.loop =
        new PeerSelectionLoop(
            cm,
            targets,
            Executors.newVirtualThreadPerTaskExecutor(),
            Set.of(), // no churnable root peers
            roots(seeds), // the configured seeds are local roots — never forgotten
            metrics); // shared with the capture so deliveries weight the pick
  }

  /** Run the control loop on its own (virtual) thread until {@link #close()}. */
  public void start() {
    if (started.compareAndSet(false, true)) {
      runner =
          Thread.ofVirtual()
              .name("sentry-peerselect-" + network.tag())
              .start(() -> loop.run(IDLE_MILLIS));
    }
  }

  /** Peers currently being captured (hot) — for the heartbeat. */
  public int activePeers() {
    return loop.activePeers().size();
  }

  /** All discovered candidates (the pool) — for the heartbeat. */
  public int knownPeers() {
    return loop.knownPeers().size();
  }

  /** The configured active ceiling — what {@link #setActiveTarget} restores toward. */
  public int maxActiveTarget() {
    return maxActive;
  }

  /**
   * Set the active/established connection target (the memory-pressure governor sheds/restores
   * here). Clamped to {@code [1, maxActiveTarget()]}; the discovery pool ({@code known}) is left
   * wide so a restore reconnects quickly from already-known peers. Lowering it makes the loop
   * disconnect the excess established peers on its next ticks — directly shrinking the native
   * socket-I/O memory.
   */
  public void setActiveTarget(int activeTarget) {
    int a = Math.max(1, Math.min(maxActive, activeTarget));
    loop.setTargets(new PeerSelectionTargets(0, knownTarget, a, a, 0, 0, 0));
  }

  public Network network() {
    return network;
  }

  @Override
  public void close() {
    loop.stop();
  }

  /** The seed peers as the framework's address type (skipping any that don't resolve). */
  private static Set<com.zw3rk.bean.network.protocols.peersharing.PeerAddress> roots(
      List<PeerAddress> seeds) {
    Set<com.zw3rk.bean.network.protocols.peersharing.PeerAddress> out = new LinkedHashSet<>();
    for (PeerAddress p : seeds) {
      try {
        out.add(
            com.zw3rk.bean.network.protocols.peersharing.PeerAddress.of(
                InetAddress.getByName(p.host()), p.port()));
      } catch (UnknownHostException e) {
        System.err.println("bean-sentry: ignoring unresolvable seed " + p.host() + ":" + p.port());
      }
    }
    return out;
  }
}
