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
package com.zw3rk.bean.network.protocols.peerselection;

import com.zw3rk.bean.network.protocols.peersharing.PeerAddress;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

/**
 * Client-side <b>live peer discovery</b> over the PeerSharing mini-protocol (N2N id 10), gap #100:
 * periodically asks our established peers for the peers <em>they</em> know, and feeds the routable
 * results into a discovered pool that the peer-selection / follow path then dials — so the outbound
 * peer set is grown by gossip rather than a static relay list (eclipse resistance). Mirrors the
 * upstream governor's discovery policy (ouroboros-network@1671947b, {@code
 * PeerSelection/Governor/Monitor.hs} {@code jobPeerShare}): a pull from established peers, gated by
 * willingness, with the results admitted only if routable.
 *
 * <p>The wire interaction itself is the existing {@link
 * com.zw3rk.bean.network.protocols.peersharing.PeerSharingClient} (MsgShareRequest(amount) →
 * MsgSharePeers([peer])); this class is the <em>policy</em> around it, behind a {@link
 * PeerSharingQuerier} seam so it is exercised both against an in-memory fake and the real client
 * over a mux without sockets.
 *
 * <p><b>Exclusions on every admit</b> (the safety contract):
 *
 * <ul>
 *   <li><b>self</b> — a peer may share our own advertised address back; never add ourselves;
 *   <li><b>already-known</b> — addresses already in the dialed set are not re-discovered;
 *   <li><b>recently-failed</b> — an address whose dial recently failed is held out for a cool-off,
 *       so discovery does not immediately re-surface a dead endpoint (cf. {@link
 *       PeerSelectionLoop}'s cool-off);
 *   <li><b>non-dialable</b> — only genuinely <em>dialable</em> peers are admitted ({@link
 *       PublicAddressFilter#isDialablePeer}, PS-1 + #163): a routable public address (so a peer
 *       cannot steer us at loopback / an internal host / a multicast group / the CGNAT range) on a
 *       plausible stable LISTENING port (never an ephemeral inbound SOURCE port);
 *   <li><b>willingness</b> — a peer that did not enable PeerSharing in the handshake is never asked
 *       (an unexpected request makes many peers reset the connection), via {@link
 *       PeerSharingQuerier#isWilling}.
 * </ul>
 *
 * <p>The pool is capped at {@code maxPool} (bounding memory + so a chatty peer cannot inflate it)
 * and deduped. <b>Thread-safe:</b> the discovered pool and the cool-off map are concurrent, so the
 * discovery thread may grow the pool while the follow thread reads {@link #discovered()} / {@link
 * #poolSupplier()}. This is a deliberate, documented concurrent-collection use (cross-thread by
 * design), not the immutable-data default.
 */
public final class PeerSharingDiscovery {

  /**
   * Cool-off base after a dial failure — doubles per strike, capped at {@link #COOLOFF_MAX_NANOS}.
   */
  public static final long COOLOFF_BASE_NANOS = CoolOffPolicy.COOLOFF_BASE_NANOS;

  /** Cool-off ceiling — a repeatedly-dead address is held out of re-discovery at most this long. */
  public static final long COOLOFF_MAX_NANOS = CoolOffPolicy.COOLOFF_MAX_NANOS;

  /**
   * Bound on tracked cool-off addresses — caps memory against a long tail of distinct dead peers.
   */
  public static final int MAX_COOLOFF_ENTRIES = CoolOffPolicy.MAX_COOLOFF_ENTRIES;

  private final PeerSharingQuerier querier;
  private final Supplier<Set<PeerAddress>> established;
  private final Supplier<Set<PeerAddress>> known;
  private final Supplier<Set<PeerAddress>> self;
  private final int maxPool;
  private final Supplier<Long> nanoTime;

  // Discovered, dialable candidates — keyed for O(1) dedup, insertion-ordered for a stable
  // supplier.
  // Concurrent: grown by the discovery thread, read by the follow thread (see the class doc).
  private final Set<PeerAddress> discovered =
      java.util.Collections.newSetFromMap(new ConcurrentHashMap<>());
  // NET2-1: insertion order of the pooled addresses (best-effort under concurrency), so a full
  // pool can evict the OLDEST entry for a novel peer instead of halting discovery forever.
  private final Deque<PeerAddress> admissionOrder = new ConcurrentLinkedDeque<>();
  private final Map<PeerAddress, Long> cooloffUntil = new ConcurrentHashMap<>();
  private final Map<PeerAddress, Integer> cooloffStrikes =
      Collections.synchronizedMap(new LinkedHashMap<>(16, 0.75f, true));
  // Round-robin cursor over the established peers, so successive rounds ask different peers.
  private final AtomicLong cursor = new AtomicLong();

  private PeerSharingDiscovery(
      PeerSharingQuerier querier,
      Supplier<Set<PeerAddress>> established,
      Supplier<Set<PeerAddress>> known,
      Supplier<Set<PeerAddress>> self,
      int maxPool,
      Supplier<Long> nanoTime) {
    this.querier = Objects.requireNonNull(querier, "querier");
    this.established = Objects.requireNonNull(established, "established");
    this.known = Objects.requireNonNull(known, "known");
    this.self = Objects.requireNonNull(self, "self");
    if (maxPool <= 0) {
      throw new IllegalArgumentException("maxPool must be positive: " + maxPool);
    }
    this.maxPool = maxPool;
    this.nanoTime = Objects.requireNonNull(nanoTime, "nanoTime");
  }

  /**
   * Run one discovery round: pick the next willing established peer, ask it for up to {@code
   * amount} peers, and admit the routable, novel ones into the pool. A no-op when there is no
   * willing established peer. When the pool is full, stale (already-known/self) entries are dropped
   * first and then the oldest pooled entry is evicted per novel admission, so discovery keeps
   * refreshing instead of halting at {@code maxPool}. Returns the number of newly-admitted
   * addresses.
   */
  public int discoverOnce(int amount) {
    PeerAddress asker = nextWillingPeer();
    if (asker == null) {
      return 0;
    }
    // Snapshot the exclusion sets once per round (they are cheap, and a consistent view avoids
    // racing the suppliers mid-round).
    Set<PeerAddress> knownNow = known.get();
    Set<PeerAddress> selfNow = self.get();
    // NET2-1: never let stale pool entries pin the pool at maxPool forever — drop pooled entries
    // that have since become established/known or our own address before admitting.
    Set<PeerAddress> stale = null;
    for (PeerAddress p : discovered) {
      if (knownNow.contains(p) || selfNow.contains(p)) {
        if (stale == null) {
          stale = new HashSet<>();
        }
        stale.add(p);
      }
    }
    if (stale != null) {
      discovered.removeAll(stale);
      admissionOrder.removeIf(stale::contains);
    }
    List<PeerAddress> shared = safeRequest(asker, amount);
    if (shared.isEmpty()) {
      return 0;
    }
    long now = nanoTime.get();
    int admitted = 0;
    for (PeerAddress peer : shared) {
      if (discovered.contains(peer)) {
        continue; // dedup: already pooled — never evict for a duplicate
      }
      if (!admit(peer, knownNow, selfNow, now)) {
        continue;
      }
      // NET2-1: the pool is full but this peer is novel and admissible — evict the oldest pooled
      // entry so discovery keeps refreshing instead of halting permanently at maxPool.
      while (discovered.size() >= maxPool && !evictOldest()) {
        break; // nothing evictable (should not happen) — keep the pool as is
      }
      if (discovered.size() >= maxPool) {
        break; // still full — cannot admit without exceeding the bound
      }
      if (discovered.add(peer)) {
        admissionOrder.addLast(peer);
        admitted++;
      }
    }
    return admitted;
  }

  /**
   * NET2-1: remove the oldest pooled address (by admission order, best-effort) from the discovery
   * pool. Returns whether an entry was evicted.
   */
  private boolean evictOldest() {
    PeerAddress oldest;
    while ((oldest = admissionOrder.pollFirst()) != null) {
      if (discovered.remove(oldest)) {
        return true;
      }
    }
    // Fallback: the order queue is drained (e.g. a concurrent recordFailure) but the pool is
    // still full — drop one pooled entry directly so a novel peer can still be admitted.
    var it = discovered.iterator();
    if (it.hasNext()) {
      return discovered.remove(it.next());
    }
    return false;
  }

  /**
   * Decide whether a peer-shared address is admissible: genuinely dialable (routable public address
   * on a plausible listening port — PS-1 + #163), not ourselves, not already in the dialed set, and
   * not currently cooling off after a recent dial failure.
   */
  private boolean admit(
      PeerAddress peer, Set<PeerAddress> knownNow, Set<PeerAddress> selfNow, long now) {
    if (peer == null) {
      return false;
    }
    if (selfNow.contains(peer) || knownNow.contains(peer)) {
      return false;
    }
    // #163: reject the whole undialable class up front — CGNAT (100.64/10) / RFC1918 / loopback
    // source addresses and ephemeral SOURCE ports the producer would otherwise audition + evict.
    if (!PublicAddressFilter.isDialablePeer(peer)) {
      return false;
    }
    return !coolingOff(peer, now);
  }

  /**
   * Record that a discovered address failed to connect (or dropped us) — hold it out of
   * re-discovery for a doubling back-off and drop it from the pool, so a dead endpoint re-shared by
   * a peer is not immediately re-surfaced and re-dialed. Called by the connection manager / follow
   * path on a failed dial.
   */
  public void recordFailure(PeerAddress peer) {
    if (peer == null) {
      return;
    }
    discovered.remove(peer);
    admissionOrder.remove(peer); // keep the NET2-1 eviction order consistent with the pool
    long now = nanoTime.get();
    synchronized (cooloffStrikes) {
      int strikes = cooloffStrikes.merge(peer, 1, Integer::sum);
      long backoff = CoolOffPolicy.backoffNanos(strikes);
      cooloffUntil.put(peer, now + backoff);
      // Bound memory: a long-running dialer sees many distinct dead addresses; cap the tracked set,
      // sweeping lapsed cool-off entries first and then evicting the least-recently-failed entry so
      // it cannot grow without bound.
      if (cooloffStrikes.size() > MAX_COOLOFF_ENTRIES) {
        java.util.Iterator<PeerAddress> lapsedIt = cooloffStrikes.keySet().iterator();
        while (lapsedIt.hasNext() && cooloffStrikes.size() > MAX_COOLOFF_ENTRIES) {
          PeerAddress candidate = lapsedIt.next();
          Long until = cooloffUntil.get(candidate);
          if (until == null) {
            lapsedIt.remove();
          } else if (until <= now) {
            lapsedIt.remove();
            cooloffUntil.remove(candidate, until);
          }
        }
      }
      while (cooloffStrikes.size() > MAX_COOLOFF_ENTRIES) {
        java.util.Iterator<PeerAddress> it = cooloffStrikes.keySet().iterator();
        if (!it.hasNext()) {
          break;
        }
        PeerAddress oldest = it.next();
        cooloffStrikes.remove(oldest);
        cooloffUntil.remove(oldest);
      }
    }
  }

  /** Whether an address is still cooling off (prunes its expiry entry once it lapses). */
  private boolean coolingOff(PeerAddress peer, long now) {
    Long until = cooloffUntil.get(peer);
    if (until == null) {
      return false;
    }
    if (until <= now) {
      cooloffUntil.remove(
          peer, until); // lapsed — eligible again (strikes persist to escalate a relapse)
      return false;
    }
    return true;
  }

  /**
   * The next established peer to ask, willing and not currently cooling off — round-robined across
   * rounds so we spread requests over our connected peers (and don't hammer one). {@code null} when
   * there is none.
   */
  private PeerAddress nextWillingPeer() {
    List<PeerAddress> candidates = new ArrayList<>();
    long now = nanoTime.get();
    for (PeerAddress p : established.get()) {
      if (querier.isWilling(p) && !coolingOff(p, now)) {
        candidates.add(p);
      }
    }
    if (candidates.isEmpty()) {
      return null;
    }
    int idx = (int) (Math.floorMod(cursor.getAndIncrement(), candidates.size()));
    return candidates.get(idx);
  }

  private List<PeerAddress> safeRequest(PeerAddress asker, int amount) {
    try {
      List<PeerAddress> r = querier.requestPeers(asker, amount);
      return r == null ? List.of() : r;
    } catch (RuntimeException e) {
      return List.of(); // best-effort discovery — a failed share is not fatal
    }
  }

  /** An immutable snapshot of the currently-discovered, dialable pool. */
  public Set<PeerAddress> discovered() {
    return Set.copyOf(discovered);
  }

  /** How many addresses the cool-off currently tracks (bounded by {@link #MAX_COOLOFF_ENTRIES}). */
  public int cooloffTrackedCount() {
    return cooloffStrikes.size();
  }

  /**
   * The discovered pool as a supplier of {@code host:port} strings — the contribution merged into
   * the follow path's peer supplier so discovered peers actually get dialed. Drops any address that
   * has since started cooling off.
   */
  public Supplier<List<String>> poolSupplier() {
    return () -> {
      long now = nanoTime.get();
      Set<String> out = new LinkedHashSet<>();
      for (PeerAddress p : discovered) {
        if (!coolingOff(p, now)) {
          var sa = p.socketAddress();
          out.add(sa.getHostString() + ":" + sa.getPort());
        }
      }
      return List.copyOf(out);
    };
  }

  // ---- the wire seam ----------------------------------------------------------------------

  /**
   * Runs the PeerSharing client interaction against an established peer. The mux-backed default
   * composes {@link com.zw3rk.bean.network.protocols.peersharing.PeerSharingClient} over the
   * peer's connection; the test fake answers in-memory.
   */
  public interface PeerSharingQuerier {

    /**
     * Ask {@code from} for up to {@code amount} peers; empty on a decline / failure / empty pool.
     */
    List<PeerAddress> requestPeers(PeerAddress from, int amount);

    /**
     * Whether {@code peer} negotiated PeerSharing in the handshake — only willing peers are asked
     * (an unexpected request resets the connection on many nodes). Default {@code true}.
     */
    default boolean isWilling(PeerAddress peer) {
      return true;
    }
  }

  // ---- builder ----------------------------------------------------------------------------

  public static Builder builder(PeerSharingQuerier querier) {
    return new Builder(querier);
  }

  /** Fluent construction — every source defaults to empty / a sensible value if left unset. */
  public static final class Builder {
    private final PeerSharingQuerier querier;
    private Supplier<Set<PeerAddress>> established = Set::of;
    private Supplier<Set<PeerAddress>> known = Set::of;
    private Supplier<Set<PeerAddress>> self = Set::of;
    private int maxPool = 1024;
    private Supplier<Long> nanoTime = System::nanoTime;

    private Builder(PeerSharingQuerier querier) {
      this.querier = querier;
    }

    /** The currently-connected (established) peers we may ask for more peers. */
    public Builder established(Supplier<Set<PeerAddress>> established) {
      this.established = established;
      return this;
    }

    /** The addresses already in the dialed set — discovery never re-adds these. */
    public Builder known(Supplier<Set<PeerAddress>> known) {
      this.known = known;
      return this;
    }

    /** Our own advertised addresses — excluded so we never add ourselves. */
    public Builder self(Set<PeerAddress> self) {
      Set<PeerAddress> frozen = Set.copyOf(self);
      this.self = () -> frozen;
      return this;
    }

    /** Our own advertised addresses as a live source (e.g. when the advertised set changes). */
    public Builder self(Supplier<Set<PeerAddress>> self) {
      this.self = self;
      return this;
    }

    /** Cap on the discovered pool (bounds memory; a chatty peer cannot inflate it past this). */
    public Builder maxPool(int maxPool) {
      this.maxPool = maxPool;
      return this;
    }

    /** Test seam: the clock for cool-off timing (defaults to {@link System#nanoTime}). */
    public Builder nanoTime(Supplier<Long> nanoTime) {
      this.nanoTime = nanoTime;
      return this;
    }

    public PeerSharingDiscovery build() {
      return new PeerSharingDiscovery(querier, established, known, self, maxPool, nanoTime);
    }
  }
}
