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
import java.util.List;

/**
 * A single relay <b>process</b> running N independent single-network {@link RelayService} instances
 * (preview + preprod, and later mainnet) — one JVM, N networks. Each instance is a <i>complete</i>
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
 * <p>Built from a {@code List<RelayService.Config>} (one per network — produced by {@code
 * RelayMain}'s {@code --net} parsing) so it is constructible and testable without a process: build
 * it, {@link #start()} it, and assert every {@link RelayService} is listening.
 */
public final class MultiNetworkRelay implements AutoCloseable {

  /** The per-network relay instances, in the order their configs were supplied (immutable). */
  private final List<RelayService> services;

  /**
   * Build one {@link RelayService} per config, in order. All the networks run on the SAME fly
   * machines ({@code <app>.internal} is network-agnostic), so when any config opts into the swarm
   * we build <b>one</b> {@link SwarmPeers#forFlyApp()} discovery and share it across every service
   * — one AAAA poll for the whole process, not one per network (MN3). If any service fails to
   * construct (e.g. a port is already bound), the already-built services are rolled back (closed)
   * so a partial construction never leaks listeners.
   *
   * @param configs one resolved config per network — must be non-empty
   * @throws IOException if a {@link RelayService} fails to bind
   */
  public MultiNetworkRelay(List<RelayService.Config> configs) throws IOException {
    this(configs, anySwarm(configs) ? SwarmPeers.forFlyApp() : null);
  }

  /**
   * As {@link #MultiNetworkRelay(List)} but with the shared {@link SwarmPeers} supplied directly,
   * so the discovery is injectable (no real DNS / fly environment) for tests. {@code
   * sharedSwarmPeers} is threaded into every {@link RelayService}; a service whose config has
   * {@code swarm=false} ignores it. Package-visible.
   *
   * @param configs one resolved config per network — must be non-empty
   * @param sharedSwarmPeers the one discovery shared across the networks, or {@code null} for none
   * @throws IOException if a {@link RelayService} fails to bind
   */
  MultiNetworkRelay(List<RelayService.Config> configs, SwarmPeers sharedSwarmPeers)
      throws IOException {
    if (configs == null || configs.isEmpty()) {
      throw new IllegalArgumentException("a multi-network relay needs at least one network config");
    }
    List<RelayService> built = new ArrayList<>(configs.size());
    try {
      for (RelayService.Config cfg : configs) {
        built.add(new RelayService(cfg, sharedSwarmPeers));
      }
    } catch (IOException | RuntimeException e) {
      // Roll back: close every service we did manage to construct, best-effort, before propagating.
      closeAll(built);
      throw e;
    }
    this.services = List.copyOf(built);
  }

  /** True if any config opted into the fly diffusion swarm — then one shared discovery is built. */
  private static boolean anySwarm(List<RelayService.Config> configs) {
    return configs != null && configs.stream().anyMatch(RelayService.Config::swarm);
  }

  /** Start every network's relay (follow/listen its upstream + fan out to public peers). */
  public void start() {
    for (RelayService service : services) {
      service.start();
    }
  }

  /** The number of networks this process is relaying. */
  public int networkCount() {
    return services.size();
  }

  /** The per-network relay instances (immutable, in config order) — for logging + tests. */
  public List<RelayService> services() {
    return services;
  }

  /**
   * Close every network's relay, best-effort: a failure closing one must never skip the rest. The
   * first failure (if any) is re-thrown once every instance has been closed, so an error is
   * surfaced rather than swallowed.
   */
  @Override
  public void close() {
    closeAll(services);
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
}
