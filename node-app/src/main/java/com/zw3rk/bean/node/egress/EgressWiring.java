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

import com.zw3rk.bean.network.mux.EgressBudget;
import com.zw3rk.bean.network.mux.EgressCredit;
import com.zw3rk.bean.network.mux.EgressFresh;
import com.zw3rk.bean.network.mux.EgressMeter;
import com.zw3rk.bean.network.mux.EgressPolicy;
import com.zw3rk.bean.network.mux.NodeFatal;
import com.zw3rk.bean.network.protocols.peerselection.DnsResolver;
import com.zw3rk.bean.network.protocols.peerselection.LedgerPeers;
import com.zw3rk.bean.network.protocols.peerselection.RelayAccessPoint;
import com.zw3rk.bean.network.protocols.peersharing.PeerAddress;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * Boot wiring of N2N egress: resolves the {@link EgressSettings}, logs them, builds the node-wide
 * {@link EgressPolicy} (with the {@link EgressBudget}, {@link EgressCredit} and {@link EgressFresh}
 * when scheduled) and installs it before the first connection, and runs its node-wide threads: the
 * local roots' periodic re-resolution, the big-ledger pool relays' index ({@link
 * #startPoolRelays}), and the periodic meter and budget lines. {@link #close()} uninstalls it and
 * stops both, so an in-process boot harness leaves nothing behind.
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

  /** How often the big-ledger pools' relays are read and resolved (PoolRelays.hs, 1871 s). */
  static final long POOL_POLL_SECONDS = 1871;

  private static volatile EgressWiring current;

  private final EgressSettings settings;
  private final EgressPolicy policy;
  private final EgressFresh fresh;
  private final EgressPolicy previous;
  private final List<Thread> threads = new ArrayList<>();
  private volatile boolean closed;

  /** {@code policy} null: inert (both the meter and the scheduler off), nothing installed. */
  private EgressWiring(EgressSettings settings, EgressPolicy policy, EgressFresh fresh) {
    this.settings = settings;
    this.policy = policy;
    this.fresh = fresh;
    this.previous = policy == null ? null : EgressPolicy.install(policy);
    if (policy != null) {
      current = this;
    }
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
    return start(settings, localRootSpecs, extraHosts, EgressPolicy.UNCHARGED_NO_LEIOS);
  }

  /**
   * As above, with the protocols never charged to credit on this node's wire ({@link
   * EgressPolicy#UNCHARGED_DEMO_WIRE} and friends). With both the meter and the scheduler off
   * nothing is installed and no thread starts: every mux stays exactly as before.
   */
  public static EgressWiring start(
      EgressSettings settings,
      List<String> localRootSpecs,
      List<String> extraHosts,
      Set<Integer> uncharged) {
    if (!settings.scheduled() && !settings.meter()) {
      LOG.log(System.Logger.Level.INFO, settings.describe());
      return new EgressWiring(settings, null, null);
    }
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
    EgressBudget budget = null;
    EgressCredit credit = null;
    EgressFresh fresh = null;
    if (settings.scheduled()) {
      // freshMax 0 until the first adopted block sizes it: no credit before then, as upstream's
      // freshMaxBytesOf answers 0 when the view cannot be forecast (NodeKernel.hs:1071-1083)
      fresh = new EgressFresh(-1, 0);
      credit =
          new EgressCredit(fresh::bytes, fresh::freshMax, EgressCredit.DEFAULT_STRANGER_LOCK_NANOS);
      budget =
          new EgressBudget(
              EgressBudget.Config.defaults(settings.budgetMbps(), new SecureRandom().nextLong())
                  .withLocalRootExpress(settings.localRootExpress()));
    }
    EgressPolicy policy =
        new EgressPolicy(
            meter,
            budget,
            credit,
            uncharged,
            literalAddresses(hosts),
            hosts,
            EgressPolicy.DEFAULT_TENURE_NANOS,
            System::nanoTime);
    LOG.log(
        System.Logger.Level.INFO,
        settings.describe()
            + (budget != null ? " [" + budget.describe() + "]" : "")
            + "; local roots "
            + hosts);
    EgressWiring w = new EgressWiring(settings, policy, fresh);
    w.startResolver(hosts);
    if (meter != null || budget != null) {
      w.startMeterLog(meter, budget);
    }
    return w;
  }

  /** The fresh-bytes counter the credit buckets refill from, or null when unscheduled. */
  public EgressFresh fresh() {
    return fresh;
  }

  /** The fresh-bytes counter of the installed scheduled policy, or null. */
  public static EgressFresh installedFresh() {
    EgressWiring w = current;
    return w != null && !w.closed && EgressPolicy.installed() == w.policy ? w.fresh : null;
  }

  /**
   * Keep the credit buckets' address index in step with the ledger's big-ledger pools: every {@link
   * #POOL_POLL_SECONDS} (upstream's {@code prPollInterval = 1871}), take the pools carrying the top
   * 90% of stake ({@link LedgerPeers#accumulatedBig}), resolve every relay to its IPs, and {@link
   * EgressCredit#rebuild} when the pool count changed (empty buckets) or {@link
   * EgressCredit#reindex} otherwise (buckets kept), as {@code PoolRelays.hs} does. A no-op when
   * unscheduled. A failed poll keeps what was published; an empty one retries after a minute.
   */
  public void startPoolRelays(Supplier<List<LedgerPeers.PoolRelays>> pools, DnsResolver dns) {
    EgressCredit credit = policy == null ? null : policy.credit();
    if (credit == null || closed) {
      return;
    }
    Thread t =
        Thread.ofVirtual()
            .name("egress-pool-relays")
            // WS78: node-wide; a failing poll is caught and logged, the last index stands, so
            // only an Error escapes, and that halts the node.
            .uncaughtExceptionHandler(NodeFatal.HANDLER)
            .unstarted(
                () -> {
                  int built = -1;
                  java.util.Map<RelayAccessPoint, List<InetAddress>> known =
                      new java.util.HashMap<>();
                  while (!closed) {
                    long next = POOL_POLL_SECONDS;
                    try {
                      List<LedgerPeers.PoolRelays> all = pools.get();
                      if (all == null || all.isEmpty()) {
                        next = 60;
                      } else {
                        List<List<InetAddress>> byPool = resolveBig(all, dns, known);
                        java.util.Map<InetAddress, int[]> index = EgressCredit.indexOf(byPool);
                        if (byPool.size() != built) {
                          credit.rebuild(byPool.size(), index);
                          built = byPool.size();
                          LOG.log(
                              System.Logger.Level.INFO,
                              "egress: "
                                  + built
                                  + " big-ledger pools, "
                                  + index.size()
                                  + " relay addresses indexed (buckets rebuilt empty)");
                        } else {
                          credit.reindex(index);
                        }
                      }
                    } catch (RuntimeException e) {
                      next = 60;
                      LOG.log(
                          System.Logger.Level.WARNING,
                          "egress: big-ledger pool relays not refreshed (" + e + ")");
                    }
                    if (!sleep(TimeUnit.SECONDS.toMillis(next))) {
                      return;
                    }
                  }
                });
    threads.add(t);
    t.start();
  }

  /** How long one poll waits for all its lookups; a slower one keeps its last answer. */
  static final long RESOLVE_ROUND_SECONDS = 30;

  /**
   * The big-ledger pools' relays, each resolved to its addresses, in stake order. Every relay is
   * looked up at once, each on its own virtual thread, within {@link #RESOLVE_ROUND_SECONDS}. A
   * lookup that answers replaces what was {@code known} of that relay; one that fails, answers
   * nothing or is too slow keeps the last answer, as upstream's {@code PoolRelays} keeps a name's
   * last known addresses on a failed lookup. {@code known} is pruned to the relays listed now.
   */
  static List<List<InetAddress>> resolveBig(
      List<LedgerPeers.PoolRelays> all,
      DnsResolver dns,
      java.util.Map<RelayAccessPoint, List<InetAddress>> known) {
    List<LedgerPeers.PoolRelays> big = List.copyOf(LedgerPeers.accumulatedBig(all).values());
    Set<RelayAccessPoint> relays = new LinkedHashSet<>();
    big.forEach(p -> relays.addAll(p.relays()));
    java.util.Map<RelayAccessPoint, java.util.concurrent.Future<List<InetAddress>>> lookups =
        new java.util.LinkedHashMap<>();
    // not try-with-resources: close() would wait for a lookup that ignores the interrupt
    java.util.concurrent.ExecutorService exec =
        java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor();
    try {
      for (RelayAccessPoint relay : relays) {
        lookups.put(
            relay,
            exec.submit(
                () -> {
                  List<InetAddress> addrs = new ArrayList<>();
                  for (PeerAddress pa : dns.resolve(relay)) {
                    addrs.add(pa.socketAddress().getAddress());
                  }
                  return addrs;
                }));
      }
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(RESOLVE_ROUND_SECONDS);
      for (var e : lookups.entrySet()) {
        try {
          List<InetAddress> got =
              e.getValue().get(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
          if (!got.isEmpty()) {
            known.put(e.getKey(), List.copyOf(got));
          }
        } catch (java.util.concurrent.ExecutionException
            | java.util.concurrent.TimeoutException failed) {
          e.getValue().cancel(true); // keep the last answer for this relay
        } catch (InterruptedException interrupted) {
          Thread.currentThread().interrupt();
          lookups.values().forEach(f -> f.cancel(true));
          break;
        }
      }
    } finally {
      exec.shutdownNow();
    }
    known.keySet().retainAll(relays);
    List<List<InetAddress>> out = new ArrayList<>();
    for (LedgerPeers.PoolRelays pool : big) {
      Set<InetAddress> addrs = new LinkedHashSet<>();
      for (RelayAccessPoint relay : pool.relays()) {
        addrs.addAll(known.getOrDefault(relay, List.of()));
      }
      out.add(List.copyOf(addrs));
    }
    return out;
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
                  java.util.Map<String, Integer> failedRounds = new java.util.HashMap<>();
                  while (!closed) {
                    try {
                      resolveRound(hosts, known, failedRounds, h -> InetAddress.getAllByName(h));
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

  /** A name that fails to resolve this many rounds in a row is dropped (3 x 1871 s, about 94 min). */
  static final int EVICT_AFTER_FAILED_ROUNDS = 3;

  /** A name lookup; the seam of {@link #resolveRound}. */
  @FunctionalInterface
  interface NameLookup {
    InetAddress[] lookup(String host) throws UnknownHostException;
  }

  /**
   * One resolution round over the local roots' names. A name that answers replaces its entry in
   * {@code known}. A name that fails keeps its last answer, as upstream does, for {@link
   * #EVICT_AFTER_FAILED_ROUNDS} rounds in a row; then it is evicted, so a dead name does not stay
   * a local root (and free egress) for the life of the process. {@code failedRounds} counts the
   * consecutive failures per name.
   */
  static void resolveRound(
      Set<String> hosts,
      java.util.Map<String, List<InetAddress>> known,
      java.util.Map<String, Integer> failedRounds,
      NameLookup lookup) {
    for (String h : hosts) {
      try {
        InetAddress[] got = lookup.lookup(h);
        if (got == null || got.length == 0) {
          throw new UnknownHostException(h + " answered no address");
        }
        known.put(h, List.of(got));
        failedRounds.remove(h);
      } catch (UnknownHostException e) {
        int failed = failedRounds.merge(h, 1, Integer::sum);
        if (failed >= EVICT_AFTER_FAILED_ROUNDS) {
          known.remove(h);
          LOG.log(
              System.Logger.Level.WARNING,
              "egress: local root "
                  + h
                  + " did not resolve for "
                  + failed
                  + " rounds ("
                  + e.getMessage()
                  + "); dropped from the local-root addresses");
        } else {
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
    }
  }

  private void startMeterLog(EgressMeter meter, EgressBudget budget) {
    // without the meter, the budget's own line still comes once a minute, so the schedule is
    // visible whenever it is enforced
    long intervalMillis =
        TimeUnit.SECONDS.toMillis(meter != null ? settings.meterIntervalSeconds() : 60);
    double reference = settings.bytesPerSecond() > 0 ? settings.bytesPerSecond() : 0;
    Thread t =
        Thread.ofVirtual()
            .name("egress-meter")
            // WS78: node-wide diagnostics; a failing line is caught per round, only an Error
            // escapes, and that halts the node.
            .uncaughtExceptionHandler(NodeFatal.HANDLER)
            .unstarted(
                () -> {
                  EgressMeter.Snapshot prev =
                      meter == null ? null : meter.snapshot(System.nanoTime());
                  EgressBudget.Stats prevStats = budget == null ? null : budget.stats();
                  while (sleep(intervalMillis)) {
                    try {
                      if (meter != null) {
                        EgressMeter.Snapshot cur = meter.snapshot(System.nanoTime());
                        LOG.log(
                            System.Logger.Level.INFO, EgressMeter.describe(prev, cur, reference));
                        prev = cur;
                      }
                      if (budget != null) {
                        EgressBudget.Stats cur = budget.stats();
                        LOG.log(System.Logger.Level.INFO, budget.describe(prevStats, cur));
                        prevStats = cur;
                      }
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
    if (policy != null) {
      EgressPolicy.install(previous);
    }
    if (current == this) {
      current = null;
    }
  }
}
