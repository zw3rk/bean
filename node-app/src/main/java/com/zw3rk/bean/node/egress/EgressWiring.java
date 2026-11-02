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
package com.zw3rk.bean.node.egress;

import com.zw3rk.bean.network.mux.EgressMeter;
import com.zw3rk.bean.network.mux.EgressPolicy;
import com.zw3rk.bean.network.mux.NodeFatal;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/**
 * Boot wiring of N2N egress: resolves the {@link EgressSettings}, logs them, builds the node-wide
 * {@link EgressPolicy} and installs it before the first connection, and runs its two node-wide
 * threads (the local roots' periodic re-resolution, and with the meter on the periodic meter line).
 * {@link #close()} uninstalls it and stops both, so an in-process boot harness leaves nothing
 * behind.
 *
 * <p><b>Local roots.</b> bean has no topology.json; the peers an operator configures are its local
 * roots: {@code --target} (the upstream relay), {@code --peers} (the governor's local roots),
 * {@code --relay} and {@code --relay-health} (the own relays), and {@value
 * #CLOSURE_PEERS_PROPERTY}. A connection is a local root when its IP is one of theirs (port
 * ignored, so an own relay connecting back from an ephemeral port counts) or when it was dialled by
 * one of their names.
 */
public final class EgressWiring implements AutoCloseable {

  private static final System.Logger LOG = System.getLogger(EgressWiring.class.getName());

  /** The closure-source peers' property (LeiosClosureSourceResolver.CLOSURE_PEERS_PROPERTY). */
  static final String CLOSURE_PEERS_PROPERTY = "cardano.bean.leios.closure.peers";

  /** How often the local roots' names are resolved again: upstream's pool-relay poll, 1871 s. */
  static final long RESOLVE_INTERVAL_SECONDS = 1871;

  private final EgressSettings settings;
  private final EgressPolicy policy;
  private final EgressPolicy previous;
  private final List<Thread> threads = new ArrayList<>();
  private volatile boolean closed;

  private EgressWiring(EgressSettings settings, EgressPolicy policy) {
    this.settings = settings;
    this.policy = policy;
    this.previous = EgressPolicy.install(policy);
  }

  public EgressSettings settings() {
    return settings;
  }

  public EgressPolicy policy() {
    return policy;
  }

  /**
   * Resolve, log and install. {@code localRootSpecs} are {@code host:port} (or {@code
   * host:port:magic}, {@code [v6]:port}) specs; {@code extraHosts} plain host names.
   */
  public static EgressWiring start(
      EgressSettings settings, List<String> localRootSpecs, List<String> extraHosts) {
    Set<String> hosts = new LinkedHashSet<>(extraHosts);
    for (String spec : localRootSpecs) {
      String h = hostOf(spec);
      if (h != null) {
        hosts.add(h);
      }
    }
    String closurePeers = System.getProperty(CLOSURE_PEERS_PROPERTY);
    if (closurePeers != null) {
      for (String spec : closurePeers.split(",")) {
        String h = hostOf(spec.trim());
        if (h != null) {
          hosts.add(h);
        }
      }
    }
    EgressMeter meter = settings.meter() ? new EgressMeter() : null;
    EgressPolicy policy =
        new EgressPolicy(
            meter,
            literalAddresses(hosts),
            hosts,
            EgressPolicy.DEFAULT_TENURE_NANOS,
            System::nanoTime);
    LOG.log(System.Logger.Level.INFO, settings.describeReference() + "; local roots " + hosts);
    EgressWiring w = new EgressWiring(settings, policy);
    w.startResolver(hosts);
    if (meter != null) {
      w.startMeterLog(meter);
    }
    return w;
  }

  /** The host of a {@code host:port[:magic]} or {@code [v6]:port} spec, or null if none. */
  static String hostOf(String spec) {
    if (spec == null || spec.isBlank()) {
      return null;
    }
    String s = spec.trim();
    if (s.startsWith("[")) {
      int end = s.indexOf(']');
      return end > 1 ? s.substring(1, end) : null;
    }
    int c = s.indexOf(':');
    return c < 0 ? s : (c == 0 ? null : s.substring(0, c));
  }

  /** The addresses of the hosts that are IP literals (no DNS at boot). */
  static Set<InetAddress> literalAddresses(Set<String> hosts) {
    Set<InetAddress> out = new HashSet<>();
    for (String h : hosts) {
      if (isIpLiteral(h)) {
        try {
          out.add(InetAddress.getByName(h)); // a literal: parsed, never looked up
        } catch (UnknownHostException ignored) {
          // not reachable for a literal
        }
      }
    }
    return out;
  }

  static boolean isIpLiteral(String h) {
    return h.matches("[0-9.]+") || h.contains(":");
  }

  /**
   * Resolve every name now and every {@link #RESOLVE_INTERVAL_SECONDS}; a failure keeps the last
   * answer for that name.
   */
  private void startResolver(Set<String> hosts) {
    if (hosts.stream().allMatch(EgressWiring::isIpLiteral)) {
      return;
    }
    Thread t =
        Thread.ofVirtual()
            .name("egress-local-roots")
            // WS78: node-wide; a resolution failure is caught per name and per round, so only an
            // Error escapes, and that halts the node.
            .uncaughtExceptionHandler(NodeFatal.HANDLER)
            .unstarted(
                () -> {
                  java.util.Map<String, List<InetAddress>> known = new java.util.HashMap<>();
                  while (!closed) {
                    try {
                      for (String h : hosts) {
                        try {
                          known.put(h, List.of(InetAddress.getAllByName(h)));
                        } catch (UnknownHostException e) {
                          LOG.log(
                              System.Logger.Level.WARNING,
                              "egress: local root "
                                  + h
                                  + " did not resolve ("
                                  + e.getMessage()
                                  + "); keeping "
                                  + known.getOrDefault(h, List.of()));
                        }
                      }
                      Set<InetAddress> all = new HashSet<>(literalAddresses(hosts));
                      known.values().forEach(all::addAll);
                      policy.localRootAddresses(all);
                    } catch (RuntimeException e) {
                      LOG.log(System.Logger.Level.WARNING, "egress: local-root resolution: " + e);
                    }
                    if (!sleep(TimeUnit.SECONDS.toMillis(RESOLVE_INTERVAL_SECONDS))) {
                      return;
                    }
                  }
                });
    threads.add(t);
    t.start();
  }

  private void startMeterLog(EgressMeter meter) {
    long intervalMillis = TimeUnit.SECONDS.toMillis(settings.meterIntervalSeconds());
    double reference = settings.bytesPerSecond() > 0 ? settings.bytesPerSecond() : 0;
    Thread t =
        Thread.ofVirtual()
            .name("egress-meter")
            // WS78: node-wide diagnostics; a failing line is caught per round, only an Error
            // escapes, and that halts the node.
            .uncaughtExceptionHandler(NodeFatal.HANDLER)
            .unstarted(
                () -> {
                  EgressMeter.Snapshot prev = meter.snapshot(System.nanoTime());
                  while (sleep(intervalMillis)) {
                    try {
                      EgressMeter.Snapshot cur = meter.snapshot(System.nanoTime());
                      LOG.log(System.Logger.Level.INFO, EgressMeter.describe(prev, cur, reference));
                      prev = cur;
                    } catch (RuntimeException e) {
                      LOG.log(System.Logger.Level.WARNING, "egress: meter line failed: " + e);
                    }
                  }
                });
    threads.add(t);
    t.start();
  }

  /** Sleep; false once closed or interrupted. */
  private boolean sleep(long millis) {
    if (closed) {
      return false;
    }
    try {
      Thread.sleep(millis);
      return !closed;
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return false;
    }
  }

  @Override
  public void close() {
    closed = true;
    threads.forEach(Thread::interrupt);
    EgressPolicy.install(previous);
  }
}
