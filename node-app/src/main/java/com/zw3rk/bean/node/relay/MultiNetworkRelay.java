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

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * A single relay <b>process</b> running N independent single-network {@link RelayService} instances
 * (preview + preprod + leios) — one JVM, N networks. Each instance is a <i>complete</i>
 * single-network relay: its own magic, header window, public fan-out {@code RelayServer},
 * upstream-listen port (the NAT'd producer dials in), pool cold vkey and swarm. There is <b>no
 * cross-network coupling</b> — separate chains / genesis / magic never share a window — only the
 * shared JVM (and, where enabled, the shared fly diffusion discovery).
 *
 * <p><b>Why one JVM:</b> the target is the small 256 MB fly microVM, which exposes ~207 MiB and
 * OOM-kills a JVM around ~150 MiB RSS. Two tuned JVMs do not fit; one does. The bean-sentry already
 * proves preview+preprod+mainnet co-resident in a single 256 MB VM, and the relay (no ledger / no
 * validation / no native crypto) is lighter still. So multi-network must be a single process
 * holding N instances — exactly this class. See {@code lode/plan/multi-network-relay.md} (the
 * 4-port model, the {@code --net} spec, and the memory budget).
 *
 * <p><b>Start-what-you-can fault isolation (#101 A4).</b> The owner requirement is that one network
 * stalling/failing must never take down the others in the same JVM. So construction + start is
 * <b>per-network independent</b>: each net is built and started in its own try/catch, and a net that
 * fails to bind or start is SKIPPED (its partial service closed) rather than aborting the process.
 * The relay runs as long as at least one net is up, and throws only if <em>every</em> net fails
 * (nothing to serve). A cross-net <b>port collision</b>, by contrast, is a config bug for the whole
 * invocation (not an environmental transient), so it stays FATAL — detected up front. A silently
 * degraded relay is worse than a dead one, so a partial start is LOUD: a startup summary plus a
 * periodic reminder while any net is down (fleet-health greps the {@code ⚠ relay:} prefix).
 *
 * <p>Built from a {@code List<RelayService.Config>} (one per network — produced by {@code
 * RelayMain}'s {@code --net} parsing) so it is constructible and testable without a process: build
 * it, {@link #start()} it, and assert the started {@link RelayService}s are listening.
 */
public final class MultiNetworkRelay implements AutoCloseable {

  /** How often the degraded-state reminder re-prints while any net is down (a silent relay is bad). */
  private static final long FAILED_NET_REMINDER_INTERVAL_MILLIS = 600_000L; // 10 min

  private final List<RelayService.Config> configs; // one per network, in supplied order (immutable)
  private final SwarmPeers sharedSwarmPeers; // the one discovery shared across nets, or null

  /** The networks successfully started, in start order. Populated by {@link #start()}. */
  private final List<RelayService> started = new ArrayList<>();

  private boolean startAttempted = false;
  private volatile boolean closed = false;

  /**
   * Build the multi-network relay from one resolved config per network. All the networks run on the
   * SAME fly machines ({@code <app>.internal} is network-agnostic), so when any config opts into the
   * swarm we build <b>one</b> {@link SwarmPeers#forFlyApp()} discovery shared across every service —
   * one AAAA poll for the whole process, not one per network (MN3). Construction does not bind any
   * port; that (and start) happens per-net in {@link #start()} so one net's bind/start failure never
   * aborts the others.
   *
   * @param configs one resolved config per network — must be non-empty, with distinct ports
   * @throws IOException declared for the {@link SwarmPeers#forFlyApp()} discovery bring-up
   */
  public MultiNetworkRelay(List<RelayService.Config> configs) throws IOException {
    this(configs, anySwarm(configs) ? SwarmPeers.forFlyApp() : null);
  }

  /**
   * As {@link #MultiNetworkRelay(List)} but with the shared {@link SwarmPeers} supplied directly, so
   * the discovery is injectable (no real DNS / fly environment) for tests. {@code sharedSwarmPeers}
   * is threaded into every {@link RelayService}; a service whose config has {@code swarm=false}
   * ignores it. Package-visible.
   *
   * @param configs one resolved config per network — must be non-empty, with distinct ports
   * @param sharedSwarmPeers the one discovery shared across the networks, or {@code null} for none
   * @throws IOException declared for parity with the public constructor
   */
  MultiNetworkRelay(List<RelayService.Config> configs, SwarmPeers sharedSwarmPeers)
      throws IOException {
    if (configs == null || configs.isEmpty()) {
      throw new IllegalArgumentException("a multi-network relay needs at least one network config");
    }
    // FATAL up front: two nets sharing a listen/upstream port is a config bug for the whole
    // invocation, not an environmental transient — fail loudly here rather than silently running
    // one net degraded. (An externally pre-bound port is different: that is a per-net bind failure
    // handled as a start-what-you-can skip in start().)
    requireDistinctPorts(configs);
    this.configs = List.copyOf(configs);
    this.sharedSwarmPeers = sharedSwarmPeers;
  }

  /** True if any config opted into the fly diffusion swarm — then one shared discovery is built. */
  private static boolean anySwarm(List<RelayService.Config> configs) {
    return configs != null && configs.stream().anyMatch(RelayService.Config::swarm);
  }

  /** Reject a cross-net port collision (config bug ⇒ FATAL for the whole invocation). */
  private static void requireDistinctPorts(List<RelayService.Config> configs) {
    Set<Integer> seen = new HashSet<>();
    for (RelayService.Config cfg : configs) {
      for (int port : new int[] {cfg.listenPort(), cfg.upstreamListenPort()}) {
        if (port > 0 && !seen.add(port)) {
          throw new IllegalArgumentException(
              "cross-net relay port collision on :"
                  + port
                  + " — each network needs distinct listen/upstream ports");
        }
      }
    }
  }

  /**
   * Start each network's relay independently (construct + start), returning the number that came up.
   * A net that fails to bind or start is SKIPPED (its partially-built service closed) so a sibling
   * net is never taken down with it (#101 A4). Throws only if EVERY net fails — then there is
   * nothing to serve and the process should exit.
   *
   * @return the number of networks successfully started (≥ 1 on normal return)
   */
  public synchronized int start() {
    if (startAttempted) {
      throw new IllegalStateException("MultiNetworkRelay.start() is single-use");
    }
    startAttempted = true;
    List<FailedNet> failures = new ArrayList<>();
    for (RelayService.Config cfg : configs) {
      String net = RelayHeartbeat.networkName(cfg.networkMagic());
      RelayService svc = null;
      try {
        svc = new RelayService(cfg, sharedSwarmPeers);
        svc.start();
        started.add(svc);
      } catch (IOException | RuntimeException e) {
        // Skip this net; close whatever it did construct so its ports/threads do not leak.
        if (svc != null) {
          try {
            svc.close();
          } catch (RuntimeException ignored) {
            // best-effort — the start failure is the reported cause
          }
        }
        failures.add(new FailedNet(net, e));
        System.err.printf("⚠ relay: net %s FAILED to start: %s%n", net, e);
      }
    }
    if (started.isEmpty()) {
      // Nothing to serve — surface every cause rather than swallowing them (the process exits).
      IllegalStateException allFailed =
          new IllegalStateException(
              "relay: all " + configs.size() + " networks failed to start: " + summarize(failures));
      failures.forEach(f -> allFailed.addSuppressed(f.cause()));
      throw allFailed;
    }
    if (failures.isEmpty()) {
      System.out.printf("✅ relay: started %d/%d nets%n", started.size(), configs.size());
    } else {
      // LOUD: a partially-degraded relay must never look healthy. Fleet-health greps `⚠ relay:`.
      System.out.printf(
          "⚠ relay: started %d/%d nets — %s%n",
          started.size(), configs.size(), summarize(failures));
      startFailedNetReminder(List.copyOf(failures));
    }
    return started.size();
  }

  /** Re-print the degraded-state line every 10 min while the process runs, so it is never silent. */
  private void startFailedNetReminder(List<FailedNet> failures) {
    Thread.ofVirtual()
        .name("relay-net-failed-reminder")
        .start(
            () -> {
              while (!closed) {
                try {
                  Thread.sleep(FAILED_NET_REMINDER_INTERVAL_MILLIS);
                } catch (InterruptedException interrupted) {
                  Thread.currentThread().interrupt();
                  return;
                }
                if (closed) {
                  return;
                }
                System.out.printf(
                    "⚠ relay: STILL degraded — started %d/%d nets — %s%n",
                    started.size(), configs.size(), summarize(failures));
              }
            });
  }

  private static String summarize(List<FailedNet> failures) {
    return failures.stream()
        .map(f -> f.net() + " FAILED: " + f.cause())
        .collect(Collectors.joining("; "));
  }

  /**
   * The number of networks this process is CONFIGURED to relay — the "N" in "started M/N". This is
   * stable across {@link #start()}; {@link #services()} is the subset that actually came up.
   */
  public int networkCount() {
    return configs.size();
  }

  /** The started per-network relay instances (immutable, in start order) — for logging + tests. */
  public List<RelayService> services() {
    return List.copyOf(started);
  }

  /**
   * Close every started network's relay, best-effort: a failure closing one must never skip the
   * rest. The first failure (if any) is re-thrown once every instance has been closed, so an error
   * is surfaced rather than swallowed.
   */
  @Override
  public void close() {
    closed = true; // stop the degraded-state reminder
    closeAll(started);
  }

  /** Close all of {@code instances}, never letting one failure skip the rest; rethrow the first. */
  private static void closeAll(List<RelayService> instances) {
    RuntimeException first = null;
    for (RelayService service : instances) {
      try {
        service.close();
      } catch (RuntimeException e) {
        if (first == null) {
          first = e;
        }
      }
    }
    if (first != null) {
      throw first;
    }
  }

  /** A network that failed to bind/start, with the cause — for the loud degraded-state summary. */
  private record FailedNet(String net, Throwable cause) {}
}
