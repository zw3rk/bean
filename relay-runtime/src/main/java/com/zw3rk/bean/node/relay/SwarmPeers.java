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

import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.function.BooleanSupplier;

/**
 * Discovers the other machines in a fly.io app (#58 W8.1/W8.2): resolves {@code
 * <FLY_APP_NAME>.internal} (fly's private 6PN IPv6 DNS) to <b>all</b> the app's machine addresses,
 * excludes self, and <b>re-polls periodically</b> so a newly-added (or restarted) machine is picked
 * up and a departed one dropped. The resolved hosts are the swarm's body-pull + header-follow peers
 * (each reached over the private 6PN net — the trust boundary, so no producer-auth intra-swarm).
 *
 * <p>The DNS resolver is injectable so the discovery logic (filtering, self-exclusion, dedup) is
 * unit-testable without real DNS or a fly environment.
 */
final class SwarmPeers {

  /** Resolves a DNS name to a list of address strings (AAAA). */
  @FunctionalInterface
  interface Resolver {
    List<String> resolve(String name) throws Exception;
  }

  private final String internalName; // e.g. "my-app.internal"
  private final Set<String> selfAddresses; // our own 6PN addresses, excluded from the peer set
  private final Resolver resolver;
  private volatile List<String> peers = List.of();

  SwarmPeers(String internalName, Set<String> selfAddresses, Resolver resolver) {
    this.internalName = internalName;
    this.selfAddresses = Set.copyOf(selfAddresses);
    this.resolver = resolver;
  }

  /** The most recently discovered peer hosts (6PN IPv6 strings), excluding self. */
  List<String> peers() {
    return peers;
  }

  /** Re-resolve {@code <app>.internal} now, replacing the peer set (self excluded, deduped). */
  void refresh() {
    List<String> resolved;
    try {
      resolved = resolver.resolve(internalName);
    } catch (Exception unresolved) {
      // DNS hiccup / not in a fly env — keep the last good set rather than dropping all peers
      return;
    }
    Set<String> next = new LinkedHashSet<>();
    for (String addr : resolved) {
      String norm = normalize(addr);
      if (!selfAddresses.contains(norm)) {
        next.add(norm);
      }
    }
    peers = List.copyOf(next);
  }

  /** Re-poll every {@code intervalMillis} on a virtual thread until {@code running} goes false. */
  void start(long intervalMillis, BooleanSupplier running) {
    refresh(); // an initial resolve before the first sleep
    Thread.ofVirtual()
        .name("swarm-discovery")
        .start(
            () -> {
              while (running.getAsBoolean()) {
                try {
                  Thread.sleep(intervalMillis);
                } catch (InterruptedException interrupted) {
                  Thread.currentThread().interrupt();
                  return;
                }
                refresh();
              }
            });
  }

  /** Strip an IPv6 scope-id suffix ({@code %eth0}) so addresses compare equal across sources. */
  private static String normalize(String addr) {
    int pct = addr.indexOf('%');
    return pct < 0 ? addr : addr.substring(0, pct);
  }

  // ---- production wiring ------------------------------------------------------------------------

  /**
   * Build the discovery for the current fly app: {@code <FLY_APP_NAME>.internal}, excluding our own
   * IPv6 addresses, using the system DNS for AAAA. Returns {@code null} if {@code FLY_APP_NAME} is
   * unset (not a fly environment) — the caller then runs without a swarm.
   */
  static SwarmPeers forFlyApp() {
    String appName = System.getenv("FLY_APP_NAME");
    if (appName == null || appName.isBlank()) {
      return null;
    }
    String internalName = internalDnsName(appName, System.getenv("FLY_PROCESS_GROUP"));
    return new SwarmPeers(internalName, localIpv6Addresses(), SwarmPeers::resolveAaaa);
  }

  /**
   * The fly 6PN internal DNS name whose AAAA records are this machine's swarm peers (RELAY-5). When
   * a {@code processGroup} is known ({@code FLY_PROCESS_GROUP}) the caller scopes discovery to its
   * OWN process group via fly's per-group name {@code <group>.process.<app>.internal} — so a leios
   * machine never dials {@code relays}-group machines on its :3003 port (nothing listens there → a
   * permanent refused-dial loop + dead body-fetch fan-out), and vice versa. Absent a group (a
   * single-group app, or off fly), it falls back to the app-wide {@code <app>.internal}, unchanged.
   */
  static String internalDnsName(String appName, String processGroup) {
    if (processGroup == null || processGroup.isBlank()) {
      return appName + ".internal";
    }
    return processGroup.strip() + ".process." + appName + ".internal";
  }

  /** System DNS AAAA resolution: all IPv6 addresses {@code name} resolves to. */
  private static List<String> resolveAaaa(String name) throws Exception {
    List<String> out = new ArrayList<>();
    for (InetAddress a : InetAddress.getAllByName(name)) {
      if (a instanceof Inet6Address) {
        out.add(normalize(a.getHostAddress()));
      }
    }
    return out;
  }

  /** Our own IPv6 addresses across all interfaces — excluded so we never follow ourselves. */
  private static Set<String> localIpv6Addresses() {
    Set<String> self = new LinkedHashSet<>();
    try {
      for (NetworkInterface nif :
          java.util.Collections.list(NetworkInterface.getNetworkInterfaces())) {
        for (InetAddress a : java.util.Collections.list(nif.getInetAddresses())) {
          if (a instanceof Inet6Address) {
            self.add(normalize(a.getHostAddress()));
          }
        }
      }
    } catch (Exception ignored) {
      // best-effort self-exclusion; a missed self-address only wastes one self-connection
    }
    return self;
  }
}
