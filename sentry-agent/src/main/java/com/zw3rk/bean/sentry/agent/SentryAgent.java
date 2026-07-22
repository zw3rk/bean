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
package com.zw3rk.bean.sentry.agent;

import com.zw3rk.bean.sentry.protocol.BodyCaptureCoordinator;
import com.zw3rk.bean.sentry.protocol.BundledGeoResolver;
import com.zw3rk.bean.sentry.protocol.CapturePolicy;
import com.zw3rk.bean.sentry.protocol.CaptureState;
import com.zw3rk.bean.sentry.protocol.CoordinatorClient;
import com.zw3rk.bean.sentry.protocol.GeoResolver;
import com.zw3rk.bean.sentry.protocol.HttpCoordinatorClient;
import com.zw3rk.bean.sentry.protocol.KnownSet;
import com.zw3rk.bean.sentry.protocol.PeerAddress;
import com.zw3rk.bean.sentry.protocol.PeerPool;
import com.zw3rk.bean.sentry.protocol.PeerSelectionOutbound;
import com.zw3rk.bean.sentry.protocol.SensorIdentity;
import com.zw3rk.bean.sentry.protocol.SentryClock;
import com.zw3rk.bean.sentry.protocol.SentryConnector;
import com.zw3rk.bean.sentry.protocol.SentryFollower;
import com.zw3rk.bean.sentry.protocol.SentryInbound;
import com.zw3rk.bean.sentry.protocol.SpoolingEventSink;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * The edge agent. It opens one durable spool and follows {@code N} networks concurrently — one
 * {@link FollowGroup} per network (its own peer pool, {@link SentryFollower}, and seen-caches), all
 * sharing the {@link SpoolingEventSink}, coordinator client, body coordinator, and known-set (those
 * are network-keyed per call). Each event self-describes its connection's network, so one process
 * captures many networks (lode/plan/bean-sentry-multi-network.md). Capture and upload are decoupled
 * — a collector outage just lets the spool grow (bounded), never blocking capture (§6.2).
 */
public final class SentryAgent implements AutoCloseable {

  /** The agent version stamped on every event. */
  public static final String VERSION = "bean-sentry/0.1";

  /** How often the governor tops up a network's follow set toward its target. */
  private static final long GOVERNOR_INTERVAL_MILLIS = 2_000;

  /**
   * How often the governor re-resolves the seed DNS names (SENTRY-7), so a long-running sentry
   * recovers a rotated backbone DNS without a restart. Far coarser than the top-up tick — DNS TTLs
   * are minutes and re-resolution does blocking lookups.
   */
  private static final long SEED_RERESOLVE_INTERVAL_MILLIS = 300_000; // 5 min

  /** How often to print a one-line activity heartbeat to stderr (visible in `fly logs`). */
  private static final long HEARTBEAT_INTERVAL_MILLIS = 30_000;

  private final SentryConfig config;
  private final SpoolingEventSink sink;
  private final EventUploader uploader;
  private final List<FollowGroup> groups;
  private final AtomicBoolean running = new AtomicBoolean(true);

  // GLOBAL_DEDUP wiring (null unless the global-dedup profile + coordinator.url are configured).
  // Shared across every network — the coordinator/bloom/body paths are all keyed by network per
  // call.
  private final KnownSet knownSet;
  private final CoordinatorClient coordinatorClient;
  private final BodyCaptureCoordinator bodyCoordinator;

  /**
   * One network's follow set: its peer pool (also the PeerSharing sink), follower, and live count.
   */
  private static final class FollowGroup {
    final SentryConfig.NetworkUnit unit;
    final PeerPool pool;
    final SentryFollower follower;
    final SentryInbound inbound; // nullable — present when unit.inboundPort() > 0
    final PeerSelectionOutbound outbound; // nullable — present when outbound.peerselection is on
    final AtomicInteger activeFollowers = new AtomicInteger();

    FollowGroup(
        SentryConfig.NetworkUnit unit,
        PeerPool pool,
        SentryFollower follower,
        SentryInbound inbound,
        PeerSelectionOutbound outbound) {
      this.unit = unit;
      this.pool = pool;
      this.follower = follower;
      this.inbound = inbound;
      this.outbound = outbound;
    }
  }

  public SentryAgent(SentryConfig config, EventUploader uploader) {
    this.config = config;
    this.uploader = uploader;
    SensorIdentity identity =
        SensorIdentity.boot(config.sensorId(), config.network(), config.profile(), VERSION);
    SentryClock clock = new SentryClock(config.clockErrorBoundMicros());
    this.sink =
        SpoolingEventSink.open(
            identity,
            clock,
            config.spoolDir(),
            config.eventSegmentBytes(),
            config.eventMaxBytes(),
            config.rawSegmentBytes(),
            config.rawMaxBytes());

    // GLOBAL_DEDUP: stand up the (shared) bloom + body coordinator when the profile selects it and
    // a
    // coordinator URL is configured; otherwise the followers use the default spool-to-ingest path.
    boolean dedup =
        config.captureConfig().capturePolicy().mode() == CapturePolicy.Mode.GLOBAL_DEDUP
            && !config.coordinatorUrl().isEmpty();
    if (dedup) {
      this.knownSet = new KnownSet();
      this.coordinatorClient =
          new HttpCoordinatorClient(config.coordinatorUrl(), config.coordinatorToken());
      // R1: bound the body queue by BYTES (~25% of the heap, with an 8 MiB floor), not just count.
      long bodyQueueBytes = Math.max(8L << 20, Runtime.getRuntime().maxMemory() / 4);
      this.bodyCoordinator =
          new BodyCaptureCoordinator(coordinatorClient, 8192, 256, bodyQueueBytes);
    } else {
      this.knownSet = null;
      this.coordinatorClient = null;
      this.bodyCoordinator = null;
    }

    // One follow group per configured network. The shorter read timeout sheds dead peers faster
    // than
    // the mux's node-sized 135 s default (a sentry KeepAlives every 20 s).
    SentryConnector connector =
        SentryConnector.tcp(config.connectTimeoutMillis(), (int) config.readTimeoutMillis());
    // Workstream B: one offline geo/ASN resolver shared across networks (the bundled sample CSV;
    // the
    // production MaxMind .mmdb path is infra-gated). Resolution runs at dial, in-process, before
    // the
    // raw host is discarded — only the coarse label (ASN + org + country) ever leaves the process.
    GeoResolver geoResolver = BundledGeoResolver.load();
    List<FollowGroup> gs = new ArrayList<>();
    for (SentryConfig.NetworkUnit unit : config.networks()) {
      // Seed the pool with EVERY resolved address of each seed, not just one per name. A mainnet
      // backbone DNS name resolves to many relay IPs (~29 across the 3 backbones); dialing the name
      // alone uses one, so the pool would start at one candidate per name and depend entirely on
      // PeerSharing to find the rest — which mainnet backbones share unreliably (some regions saw
      // mainnet pool==seeds, i.e. nothing discovered, while preview/preprod expanded fine).
      List<PeerAddress> seeds = expandSeeds(unit.peers());
      PeerPool pool = new PeerPool(Math.max(1024, unit.targetPeers() * 64));
      pool.seed(seeds);
      // per-network seen-caches (a txid on preview ≠ preprod) — small: the fleet bloom does the
      // real
      // dedup, so this is just a short-window re-fetch guard (~72 B/entry). Shared with inbound
      // below.
      CaptureState state = CaptureState.create(config.seenTxMax(), config.seenBlockMax());
      SentryFollower follower =
          new SentryFollower(
              unit.network(),
              sink,
              config.hmacSecret(),
              config.hmacKeyId(),
              connector,
              state,
              config.captureConfig(),
              pool, // discovered peers for THIS network flow back into THIS pool
              knownSet,
              bodyCoordinator,
              advertisedSelf(config, unit), // answer PeerSharing with our own inbound endpoint
              geoResolver, // Workstream B: offline coarse geo/ASN labels resolved at dial
              config.region()); // the sensor's own coarse region (sensor_region)
      // Inbound capture (the dialer-pushes direction): when inboundPort > 0, peers dial us and push
      // their mempool — the half outbound following structurally cannot do (lode/plan/
      // bean-sentry-componentize.md). Shares this network's seen-cache + the dedup wiring. 0 ⇒
      // none.
      SentryInbound inbound = null;
      if (unit.inboundPort() > 0) {
        try {
          inbound =
              new SentryInbound(
                  unit.network(),
                  unit.inboundPort(),
                  sink,
                  config.hmacSecret(),
                  config.hmacKeyId(),
                  config.captureConfig(),
                  state, // shares seenTx with outbound AND feeds this listener's advertised tip
                  knownSet,
                  bodyCoordinator,
                  config.inboundMaxConnections()); // SENTRY-3: tier-appropriate inbound cap
        } catch (IOException e) {
          throw new UncheckedIOException(
              "bean-sentry: cannot bind inbound port "
                  + unit.inboundPort()
                  + " for "
                  + unit.network().tag(),
              e);
        }
      }
      // Staged cutover: when outbound.peerselection is on, drive this network's outbound through
      // master's PeerSelectionLoop (PeerSelectionOutbound) instead of the SentryFollower governor.
      PeerSelectionOutbound outbound =
          config.outboundPeerselection()
              ? new PeerSelectionOutbound(
                  unit.network(),
                  seeds,
                  unit.targetPeers(),
                  config.connectTimeoutMillis(),
                  (int) config.readTimeoutMillis(),
                  config.peerSharing(),
                  config.hmacSecret(),
                  config.hmacKeyId(),
                  sink,
                  state,
                  config.captureConfig(),
                  knownSet,
                  bodyCoordinator,
                  advertisedSelf(config, unit),
                  geoResolver, // Workstream B: offline coarse geo/ASN labels resolved at dial
                  config.region()) // the sensor's own coarse region (sensor_region)
              : null;
      gs.add(new FollowGroup(unit, pool, follower, inbound, outbound));
    }
    this.groups = List.copyOf(gs);
  }

  /**
   * The PeerSharing self-advertisement for {@code unit}: our public inbound endpoint(s) so peers
   * discover and dial us. Empty unless this network has an inbound listener AND an advertise
   * address is configured (best-effort discovery — the reliable path is registering as a pool
   * relay).
   */
  private static List<com.zw3rk.bean.network.protocols.peersharing.PeerAddress>
      advertisedSelf(SentryConfig config, SentryConfig.NetworkUnit unit) {
    if (unit.inboundPort() <= 0) {
      return List.of(); // no inbound listener ⇒ nothing dialable to advertise
    }
    List<com.zw3rk.bean.network.protocols.peersharing.PeerAddress> out = new ArrayList<>();
    addAdvertised(out, config.advertiseV4(), unit.inboundPort());
    addAdvertised(out, config.advertiseV6(), unit.inboundPort());
    return out;
  }

  /** Resolves a host to its addresses — {@link java.net.InetAddress#getAllByName} in production. */
  @FunctionalInterface
  interface HostResolver {
    java.net.InetAddress[] resolve(String host) throws java.net.UnknownHostException;
  }

  /**
   * Expand each seed to ALL its resolved addresses (deduped, ports preserved). A seed is usually a
   * DNS name (e.g. a mainnet backbone) that resolves to many relay IPs; seeding only the name
   * leaves the pool at one candidate per name and wholly dependent on PeerSharing — which mainnet
   * backbones share unreliably. An IP literal resolves to just itself. A seed that fails to resolve
   * is kept verbatim (the dialer will retry resolution), so this never drops a configured seed.
   */
  static List<PeerAddress> expandSeeds(List<PeerAddress> seeds) {
    return expandSeeds(seeds, java.net.InetAddress::getAllByName);
  }

  /**
   * Re-resolve {@code seeds} and offer the freshly-resolved addresses to {@code pool} (SENTRY-7).
   * The pool dedups, so already-known IPs are ignored and only a rotated / new backbone IP is
   * queued — letting a long-running sentry recover a DNS rotation without a restart. Does blocking
   * DNS, so it is called only from the governor's coarse re-resolve tick, never a hot path. (The
   * PeerSelectionOutbound path manages its own roots; this covers the deployed legacy PeerPool
   * path.)
   */
  static void reResolveInto(PeerPool pool, List<PeerAddress> seeds, HostResolver resolver) {
    pool.discovered(expandSeeds(seeds, resolver));
  }

  static List<PeerAddress> expandSeeds(List<PeerAddress> seeds, HostResolver resolver) {
    java.util.LinkedHashSet<PeerAddress> out = new java.util.LinkedHashSet<>();
    for (PeerAddress seed : seeds) {
      try {
        java.net.InetAddress[] addrs = resolver.resolve(seed.host());
        if (addrs.length == 0) {
          out.add(seed);
          continue;
        }
        for (java.net.InetAddress a : addrs) {
          out.add(new PeerAddress(a.getHostAddress(), seed.port()));
        }
      } catch (java.net.UnknownHostException e) {
        out.add(seed); // keep the raw seed; resolution is retried at dial time
      }
    }
    return List.copyOf(out);
  }

  private static void addAdvertised(
      List<com.zw3rk.bean.network.protocols.peersharing.PeerAddress> out,
      String addr,
      int port) {
    if (addr.isEmpty()) {
      return;
    }
    try {
      out.add(
          com.zw3rk.bean.network.protocols.peersharing.PeerAddress.of(
              java.net.InetAddress.getByName(addr), port));
    } catch (java.net.UnknownHostException e) {
      System.err.println("bean-sentry: ignoring unparseable advertise address: " + addr);
    }
  }

  /**
   * Start a governor per network (opens followers toward each network's target, growing the set as
   * PeerSharing discovers peers) plus the shared uploader, heartbeat, and bloom-refresh. Returns
   * immediately; everything runs on virtual threads.
   */
  public void start() {
    for (FollowGroup g : groups) {
      if (g.outbound != null) {
        g.outbound.start(); // framework-driven outbound (PeerSelectionLoop on its own thread)
      } else {
        Thread.ofVirtual()
            .name("sentry-governor-" + g.unit.network().tag())
            .start(() -> governorLoop(g));
      }
    }
    // Inbound capture listeners (the dialer-pushes direction): peers dial us and push their
    // mempool.
    for (FollowGroup g : groups) {
      if (g.inbound != null) {
        g.inbound.start();
      }
    }
    Thread.ofVirtual().name("sentry-uploader").start(this::uploadLoop);
    new MemoryWatch().start(); // arm the on-pressure class-histogram (OOM diagnostics)
    // Dynamic connection scaling: shed outbound peers when this machine's RSS climbs toward the
    // OOM ceiling, restore on recovery — per-machine + reactive (the OOMs are transient spikes, and
    // every region runs the same connection count). Only the PeerSelectionOutbound path is
    // scalable.
    List<PeerSelectionOutbound> scalable =
        groups.stream().map(g -> g.outbound).filter(o -> o != null).toList();
    long memLimit = MemoryWatch.effectiveMemoryLimitBytes();
    if (!scalable.isEmpty() && memLimit > 0) {
      new MemoryGovernor(memLimit, 3, scalable).start();
      System.err.printf(
          "🧮 sentry: memory governor armed (limit=%dMiB, floor=3/net)%n", memLimit >> 20);
    }
    Thread.ofVirtual().name("sentry-heartbeat").start(this::heartbeatLoop);
    if (bodyCoordinator != null) {
      bodyCoordinator.start(500); // drain the claim+PUT queue
      Thread.ofVirtual().name("sentry-bloom-refresh").start(this::bloomRefreshLoop);
    }
    StringBuilder nets = new StringBuilder();
    for (FollowGroup g : groups) {
      nets.append(g.unit.network().tag())
          .append("(seed=")
          .append(g.unit.peers().size())
          .append(",target=")
          .append(g.unit.targetPeers());
      if (g.inbound != null) {
        nets.append(",inbound=").append(g.unit.inboundPort());
      }
      nets.append(") ");
    }
    System.err.printf(
        "🛰  bean-sentry %s up: sensor=%s profile=%s networks=[%s] peer-sharing=%b spool=%s"
            + " out=%s%n",
        VERSION,
        config.sensorId(),
        config.profile(),
        nets.toString().trim(),
        config.peerSharing(),
        config.spoolDir(),
        config.outDir());
  }

  /**
   * Maintain up to the network's target concurrent followers, claiming the next discovered
   * candidate from its {@link PeerPool} whenever below target. Each follower follows its peer
   * (reconnecting on drops, abandoning a dead one after R3's cap) and feeds newly-shared addresses
   * back into the same pool; the {@code finally} frees the slot so the governor can rotate in a
   * fresh peer.
   */
  private void governorLoop(FollowGroup g) {
    long nextReResolve = System.currentTimeMillis() + SEED_RERESOLVE_INTERVAL_MILLIS;
    while (running.get()) {
      // SENTRY-7: periodically re-resolve the seed DNS names and offer any rotated/new backbone IPs
      // to the pool, so a DNS rotation is recovered without a restart (the pool dedups the rest).
      if (System.currentTimeMillis() >= nextReResolve) {
        reResolveInto(g.pool, g.unit.peers(), java.net.InetAddress::getAllByName);
        nextReResolve = System.currentTimeMillis() + SEED_RERESOLVE_INTERVAL_MILLIS;
      }
      while (g.activeFollowers.get() < g.unit.targetPeers()) {
        Optional<PeerAddress> next = g.pool.claim();
        if (next.isEmpty()) {
          break; // no untried candidate yet — wait for PeerSharing to discover more
        }
        PeerAddress peer = next.get();
        g.activeFollowers.incrementAndGet();
        Thread.ofVirtual()
            .name("sentry-follow-" + g.unit.network().tag() + "-" + peer)
            .start(
                () -> {
                  try {
                    g.follower.follow(peer, running::get);
                  } finally {
                    g.activeFollowers.decrementAndGet(); // R3: free the slot on abandon/stop
                  }
                });
      }
      try {
        Thread.sleep(GOVERNOR_INTERVAL_MILLIS);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        return;
      }
    }
  }

  private void uploadLoop() {
    while (running.get()) {
      try {
        Thread.sleep(config.uploadIntervalMillis());
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        return;
      }
      try {
        uploader.drainOnce(sink);
      } catch (RuntimeException e) {
        System.err.println("uploader cycle failed (will retry): " + e);
      }
    }
  }

  /** Print a one-line activity heartbeat to stderr so `fly logs` shows progress, per network. */
  private void heartbeatLoop() {
    while (running.get()) {
      try {
        Thread.sleep(HEARTBEAT_INTERVAL_MILLIS);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        return;
      }
      StringBuilder nets = new StringBuilder();
      for (FollowGroup g : groups) {
        // peers=connected/target, pool=discovered candidates (incl. seeds). pool>peers ⇒ discovered
        // peers are failing to connect; pool==seeds ⇒ PeerSharing yielded nothing.
        // peers connected/target + pool: from the framework loop when on, else the governor/pool.
        int connected = g.outbound != null ? g.outbound.activePeers() : g.activeFollowers.get();
        int pool = g.outbound != null ? g.outbound.knownPeers() : g.pool.knownCount();
        nets.append(g.unit.network().tag())
            .append(":")
            .append(connected)
            .append("/")
            .append(g.unit.targetPeers())
            .append("(pool=")
            .append(pool);
        if (g.inbound != null) {
          // in=inbound peers dialing us (the mempool source). 0 = nobody dials us yet.
          nets.append(",in=").append(g.inbound.inboundPeers());
        }
        nets.append(") ");
      }
      StringBuilder line =
          new StringBuilder(
              String.format(
                  "🛰  sentry: net[%s] events=%d spool-dropped=%d",
                  nets.toString().trim(), sink.publishedCount(), sink.droppedCount()));
      if (bodyCoordinator != null) {
        // drop split by reason: co=coordinator unreachable (a problem) · bp=backpressure (egress
        // can't keep up) · up=R2 PUT failed.
        line.append(
            String.format(
                " bodies[up=%d skip=%d drop=%d(co=%d bp=%d up=%d) queued=%dKiB]",
                bodyCoordinator.uploadedCount(),
                bodyCoordinator.skippedCount(),
                bodyCoordinator.droppedCount(),
                bodyCoordinator.droppedCoordinatorCount(),
                bodyCoordinator.droppedBackpressureCount(),
                bodyCoordinator.droppedUploadCount(),
                bodyCoordinator.queuedBytes() / 1024));
      }
      // Memory trend (heap leak vs off-heap/native/thread growth) every beat — OOM diagnostics.
      line.append(" | ").append(MemoryWatch.summary());
      System.err.println(line);
    }
  }

  /** Stop following, flush, do a final drain, and close the spools. */
  public void stop() {
    if (!running.compareAndSet(true, false)) {
      return;
    }
    for (FollowGroup g : groups) {
      if (g.inbound != null) {
        g.inbound.close();
      }
      if (g.outbound != null) {
        g.outbound.close();
      }
    }
    if (bodyCoordinator != null) {
      bodyCoordinator.close();
    }
    sink.flush();
    try {
      uploader.drainOnce(sink);
    } catch (RuntimeException ignored) {
      // best-effort final drain
    }
    sink.close();
  }

  /** Periodically pull every network's known-bodies bloom into the shared {@link KnownSet}. */
  private void bloomRefreshLoop() {
    while (running.get()) {
      try {
        for (FollowGroup g : groups) {
          String net = g.unit.network().tag();
          long have = knownSet.generation(net).orElse(0L);
          coordinatorClient.fetchBloom(net, have).ifPresent(b -> knownSet.update(net, b));
        }
        Thread.sleep(config.bloomRefreshIntervalMillis());
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        return;
      } catch (RuntimeException keepGoing) {
        // best-effort; a bloom fetch error just means we keep the current filter
      }
    }
  }

  @Override
  public void close() {
    stop();
  }

  /** The event sink — exposed for tests and for an in-process operator console. */
  public SpoolingEventSink sink() {
    return sink;
  }
}
