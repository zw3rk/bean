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
package com.zw3rk.bean.node.leios;

import com.zw3rk.bean.node.forge.ForgeEbAdaptive;
import com.zw3rk.bean.node.forge.ForgeEbNetworkStats;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;
import java.util.function.LongUnaryOperator;
import java.util.function.Predicate;

/**
 * E35 inputs: collects what happened to the EBs WE announced and feeds {@link ForgeEbAdaptive}.
 *
 * <p>Per own EB it joins these facts, each from the place that already knows it:
 *
 * <ul>
 *   <li>the EB's size and the cap it was forged under: {@link #noteOwnEb}, called when the
 *       announcing RB is appended ({@code LeiosProducerService.announce});
 *   <li>the announcing RB's hash and slot: {@link #noteAnnounced}, called from {@code
 *       onRbAnnouncement} (a self-forged RB is observed at forge time);
 *   <li>the arrival time of every ACCEPTED peer vote on that RB, measured from the announce slot's
 *       onset: {@link #noteVote}. Arrival at this node is a proxy for arrival at a Haskell voter;
 *   <li>the network's certificate: {@link #noteCertified}, from the verifier of incoming RBs;
 *   <li>the blocks this node forged: {@link #noteForged};
 *   <li>bean's own tally ({@link TallyProbe}), a LOWER BOUND on the network's.
 * </ul>
 *
 * <p><b>Concurrency.</b> Every {@code note*} method is lock-free (concurrent maps; a per-EB monitor
 * only around its own vote list): the forge commit callback and the vote path never wait on a
 * tracker monitor. {@link #tick} runs on the vote pulse at most once per slot; it copies its
 * candidates, calls the probes (chain, tally) with no lock held, then decides.
 *
 * <p><b>Verdict (H1).</b> Only the announcing RB's DIRECT CHILD can carry its certificate. Once the
 * vote deadline plus the certification gap has passed, an EB is decided from that one block:
 *
 * <ul>
 *   <li>a certificate for the RB was observed, in the block currently on our chain as its child:
 *       CERTIFIED;
 *   <li>no child yet, or the child is not folded yet: wait (UNKNOWN while pending);
 *   <li>the child is too early to certify (gap rule) or, under W42, in another epoch: UNKNOWN,
 *       dropped, never a miss;
 *   <li>the child is a block WE forged without a certificate: UNKNOWN (bean heard too few votes,
 *       which says nothing about the voters);
 *   <li>bean's own tally reached tau yet no certificate formed: ambiguous, ignored;
 *   <li>otherwise NOT certified.
 * </ul>
 *
 * An EB whose RB is no longer on the chain is orphaned and ignored.
 */
public final class LeiosEbAdaptiveTracker {

  private static final System.Logger LOG = System.getLogger(LeiosEbAdaptiveTracker.class.getName());

  /** Most own EBs followed at once; the oldest is dropped (counted) beyond this. */
  static final int MAX_PENDING = 256;

  /** Most vote arrivals kept per EB (a committee has far fewer seats). */
  static final int MAX_VOTES = 1024;

  /** Slots a pending EB may wait for its announcement or its child before it is given up. */
  static final long EXPIRE_SLOTS = 600;

  /** Slots after the child's slot before its fold is assumed to have run. */
  static final long FOLD_SLOTS = 2;

  /** Entries kept in the certified / forged maps before the oldest are trimmed. */
  static final int MAX_REMEMBERED = 1024;

  /** The tally of one announcing RB. */
  public record Tally(int signers, double fraction, double tau) {}

  /** Where the tally comes from. */
  @FunctionalInterface
  public interface TallyProbe {
    Optional<Tally> at(byte[] rbHash);
  }

  /** The block after an announcing RB on our chain. */
  public record Child(long slot, byte[] hash) {}

  /** What our chain says about the RB after an announcing RB. */
  @FunctionalInterface
  public interface ChainProbe {
    /** The direct child of {@code rbHash} on our chain; empty while it has none. */
    Optional<Child> childOf(byte[] rbHash);
  }

  /** Slot arithmetic of the vote window, from the parameters in force at the announce slot. */
  public interface Window {
    /** The last slot a vote is in time. */
    long deadlineSlot(long announceSlot);

    /** Slots from the announcement to the earliest certifying block. */
    long certificationGap(long announceSlot);

    /**
     * Whether a block at {@code childSlot} may certify the EB announced at {@code announceSlot}:
     * the gap rule (inclusive under W42, strict before) and, under W42, the same epoch.
     */
    boolean mayCertify(long announceSlot, long childSlot);
  }

  /** The blocks that carried a certificate for one RB; a reorg can show several. */
  private static final class Carriers {
    final java.util.Set<String> hashes = ConcurrentHashMap.newKeySet();
    volatile long slot;
  }

  /** The size of an announced EB's transaction closure, when this node holds it. */
  public record Size(int txs, long bytes) {}

  /** Where the size of ANOTHER pool's EB comes from. */
  @FunctionalInterface
  public interface SizeProbe {
    Optional<Size> at(byte[] rbHash);
  }

  private static final class Pending {
    final String ebKey;
    /** Ours (feeds the controller) or another pool's (feeds only the network estimator). */
    final boolean own;
    // Not final: an EB of another pool is sized at the tick (tick-only writes).
    int txs;
    long bytes;
    final long capAtForge;
    /** The byte cap in force for this EB (the drawn size limit), 0 = none; set before publication. */
    long capBytesAtForge;
    volatile byte[] rbHash;
    volatile String rbKey;
    volatile long announceSlot = -1;
    /** Guarded by {@code this}: vote arrival offsets (ms after the announce slot's onset). */
    final List<Long> offsetsMs = new ArrayList<>();
    /** Set under this monitor once an own-EB carry-over copied the samples to a successor (AD42). */
    boolean retired;
    // The fields below are touched only by tick (one at a time).
    long firstSeenTick = -1;
    Tally atDeadline;
    double maxFraction;

    Pending(String ebKey, boolean own, int txs, long bytes, long capAtForge) {
      this.ebKey = ebKey;
      this.own = own;
      this.txs = txs;
      this.bytes = bytes;
      this.capAtForge = capAtForge;
    }
  }

  private final ForgeEbAdaptive controller;
  private final TallyProbe tallies;
  private final Window window;
  private final LongUnaryOperator slotStartMillis;
  private final Predicate<byte[]> onChain;
  private final ChainProbe chain;
  private final LongSupplier appliedCap;
  /** The closure byte cap an own EB was forged under, by announce slot (0 = none). */
  private volatile LongUnaryOperator appliedBytesAtSlot = slot -> 0L;
  /** The tx cap an own EB was forged under when a tx-count range drew it, by slot (0 = none). */
  private volatile LongUnaryOperator appliedTxsAtSlot = slot -> 0L;
  /** The all-EBs estimator, or null (off): statistics only, never feeds the forge. */
  private final ForgeEbNetworkStats network;

  private final SizeProbe sizes;
  private final LongSupplier nowMillis;

  private final Map<String, Pending> byEb = new ConcurrentHashMap<>();
  private final Map<String, Pending> byRb = new ConcurrentHashMap<>();
  /** Announcing-RB hash to the blocks (by hash) seen carrying a valid certificate for it. */
  private final Map<String, Carriers> certified = new ConcurrentHashMap<>();
  /** Hashes of blocks this node forged, to the slot. */
  private final Map<String, Long> forged = new ConcurrentHashMap<>();
  /** EBs of other pools already decided or dropped (a re-delivered announcement is not new). */
  private final Map<String, Long> decided = new ConcurrentHashMap<>();

  private final AtomicLong lastTickSlot = new AtomicLong(Long.MIN_VALUE);
  private final AtomicBoolean ticking = new AtomicBoolean();
  private final AtomicLong lastSummaryMillis = new AtomicLong();

  private final AtomicLong orphaned = new AtomicLong();
  private final AtomicLong dropped = new AtomicLong();
  private final AtomicLong expired = new AtomicLong();
  private final AtomicLong unknown = new AtomicLong();
  /** Other pools' EBs not decided (orphaned, uncertifiable child, no child, no tally). */
  private final AtomicLong netSkipped = new AtomicLong();
  private final AtomicLong probeFailures = new AtomicLong();

  /**
   * @param slotStartMillis the wall-clock epoch milliseconds a slot starts at (the onset)
   * @param onChain whether the announcing RB is still on our chain; false = orphaned
   * @param chain the direct child of an RB on our chain
   * @param appliedCap the tx cap the forge applies right now (0 = none)
   */
  public LeiosEbAdaptiveTracker(
      ForgeEbAdaptive controller,
      TallyProbe tallies,
      Window window,
      LongUnaryOperator slotStartMillis,
      Predicate<byte[]> onChain,
      ChainProbe chain,
      LongSupplier appliedCap) {
    this(
        controller,
        tallies,
        window,
        slotStartMillis,
        onChain,
        chain,
        appliedCap,
        null,
        null,
        System::currentTimeMillis);
  }

  /**
   * As above, plus the network estimator: every EB announced to us (ours and other pools') is
   * followed the same way and recorded in {@code network}; {@code sizes} gives the size of an EB
   * that is not ours, {@code nowMillis} the wall clock (freshness gate, review cadence).
   */
  public LeiosEbAdaptiveTracker(
      ForgeEbAdaptive controller,
      TallyProbe tallies,
      Window window,
      LongUnaryOperator slotStartMillis,
      Predicate<byte[]> onChain,
      ChainProbe chain,
      LongSupplier appliedCap,
      ForgeEbNetworkStats network,
      SizeProbe sizes,
      LongSupplier nowMillis) {
    this.controller = controller;
    this.tallies = tallies;
    this.window = window;
    this.slotStartMillis = slotStartMillis;
    this.onChain = onChain;
    this.chain = chain;
    this.appliedCap = appliedCap;
    this.network = network != null && network.config().enabled() ? network : null;
    this.sizes = sizes;
    this.nowMillis = nowMillis;
    if (this.network != null) {
      controller.setNetSteer(this.network.config().steer());
    }
  }

  public ForgeEbAdaptive controller() {
    return controller;
  }

  /** The network estimator, or null. */
  public ForgeEbNetworkStats network() {
    return network;
  }

  private static String key(byte[] hash) {
    return HexFormat.of().formatHex(hash);
  }

  private static String shortHex(byte[] hash) {
    String h = key(hash);
    return h.length() > 8 ? h.substring(0, 8) : h;
  }

  /** Where the byte cap an own EB was forged under comes from (the drawn size limit). */
  public void setAppliedBytesAtSlot(LongUnaryOperator appliedBytesAtSlot) {
    this.appliedBytesAtSlot = appliedBytesAtSlot;
  }

  /** Where the tx cap an own EB was forged under comes from when a tx-count range drew it. */
  public void setAppliedTxsAtSlot(LongUnaryOperator appliedTxsAtSlot) {
    this.appliedTxsAtSlot = appliedTxsAtSlot;
  }

  /** An EB of ours was appended (the announcing RB is in the chain). Lock-free. */
  public void noteOwnEb(byte[] ebHash, int txs, long bytes) {
    noteOwnEb(ebHash, txs, bytes, -1L);
  }

  /** As above, with the announce slot, which keys the byte cap the EB was forged under. */
  public void noteOwnEb(byte[] ebHash, int txs, long bytes, long slot) {
    if (txs <= 0) {
      return;
    }
    String k = key(ebHash);
    long drawnTxCap = slot < 0 ? 0L : appliedTxsAtSlot.applyAsLong(slot);
    Pending fresh =
        new Pending(k, true, txs, bytes, drawnTxCap > 0 ? drawnTxCap : appliedCap.getAsLong());
    fresh.capBytesAtForge = slot < 0 ? 0L : appliedBytesAtSlot.applyAsLong(slot);
    Pending old = byEb.put(k, fresh);
    if (old != null && old.rbKey != null) {
      boolean carry = !old.own && old.rbHash != null;
      if (!carry) {
        byRb.remove(old.rbKey, old); // do not leak the replaced entry's RB index
      }
      if (carry) { // AD42: the carry-over below repoints byRb (no gap where votes find nothing)
        // The announcement was observed before the append callback ran: it was followed as
        // another pool's EB. Carry the observation (and the votes seen so far) over to ours.
        fresh.announceSlot = old.announceSlot;
        fresh.rbKey = old.rbKey;
        fresh.rbHash = old.rbHash;
        // AD42: repoint the index first so new votes land on `fresh`; then copy under both
        // monitors and retire `old`, so a vote that resolved `old` earlier re-resolves (noteVote).
        byRb.put(fresh.rbKey, fresh);
        synchronized (old) {
          synchronized (fresh) {
            fresh.offsetsMs.addAll(old.offsetsMs);
          }
          old.retired = true;
        }
        if (byEb.get(k) != fresh) {
          byRb.remove(fresh.rbKey, fresh);
        }
      }
    }
  }

  /**
   * An announcing RB was observed. For an EB of ours this binds the announcement to it; for any
   * other EB, when the network estimator is on and the announcement is fresh, it is followed as
   * another pool's. Lock-free.
   */
  public void noteAnnounced(byte[] rbHash, long announceSlot, byte[] ebHash) {
    String ebKey = key(ebHash);
    Pending p = byEb.get(ebKey);
    if (p == null) {
      if (network != null) {
        followNetworkEb(ebKey, rbHash, announceSlot);
      }
      return;
    }
    if (p.rbHash == null) {
      String k = key(rbHash);
      p.announceSlot = announceSlot;
      p.rbKey = k;
      p.rbHash = rbHash.clone();
      byRb.put(k, p);
      if (byEb.get(p.ebKey) != p) {
        byRb.remove(k, p); // dropped or replaced meanwhile: undo the index entry
      }
    }
  }

  /** Follow another pool's EB: bounded, fresh announcements only (a catch-up replay is not). */
  private void followNetworkEb(String ebKey, byte[] rbHash, long announceSlot) {
    if (decided.containsKey(ebKey)
        || byEb.size() >= MAX_PENDING
        || nowMillis.getAsLong() - slotStartMillis.applyAsLong(announceSlot)
            > network.config().freshMs()) {
      return;
    }
    Pending p = new Pending(ebKey, false, -1, 0, 0);
    p.announceSlot = announceSlot;
    p.rbKey = key(rbHash);
    p.rbHash = rbHash.clone();
    if (byEb.putIfAbsent(ebKey, p) != null) {
      return;
    }
    byRb.put(p.rbKey, p);
    if (byEb.get(ebKey) != p) {
      byRb.remove(p.rbKey, p);
    }
  }

  /** A block this node forged (any RB): a child of ours is no evidence about the voters. */
  public void noteForged(byte[] blockHash, long slot) {
    forged.put(key(blockHash), slot);
  }

  /**
   * Whether {@code rbHash} announces an EB still being followed: one of ours, or (with the network
   * estimator on) another pool's.
   */
  public boolean follows(byte[] rbHash) {
    return byRb.containsKey(key(rbHash));
  }

  /**
   * A VALID certificate for {@code announcerHash} was observed in the block {@code carrierHash} at
   * {@code slot}. Every carrier is kept: after a reorg the current child may be a different block
   * than the first one seen, and the verdict matches by hash against the current child.
   */
  public void noteCertified(byte[] announcerHash, long slot, byte[] carrierHash) {
    Carriers c = certified.computeIfAbsent(key(announcerHash), k -> new Carriers());
    c.hashes.add(key(carrierHash));
    c.slot = Math.max(c.slot, slot);
  }

  /** A peer vote on {@code rbHash} was ACCEPTED by the tally at {@code arrivalMillis}. */
  public void noteVote(byte[] rbHash, long arrivalMillis) {
    String k = key(rbHash);
    // AD42: a Pending retired by noteOwnEb's carry-over is re-resolved, never written to.
    for (int attempt = 0; attempt < 4; attempt++) {
      Pending p = byRb.get(k);
      if (p == null) {
        return;
      }
      long offset = arrivalMillis - slotStartMillis.applyAsLong(p.announceSlot);
      synchronized (p) {
        if (p.retired) {
          continue;
        }
        if (p.offsetsMs.size() < MAX_VOTES) {
          p.offsetsMs.add(offset);
        }
        return;
      }
    }
  }

  private <V> void trim(Map<String, V> map, java.util.function.ToLongFunction<V> slotOf) {
    if (map.size() <= MAX_REMEMBERED) {
      return;
    }
    List<Map.Entry<String, V>> all = new ArrayList<>(map.entrySet());
    all.sort(java.util.Comparator.comparingLong(e -> slotOf.applyAsLong(e.getValue())));
    for (int i = 0; i < all.size() - MAX_REMEMBERED * 3 / 4; i++) {
      map.remove(all.get(i).getKey());
    }
  }

  private void drop(String ebKey, Pending p) {
    byEb.remove(ebKey);
    if (p.rbKey != null) {
      byRb.remove(p.rbKey);
    }
    if (!p.own) {
      decided.put(ebKey, p.announceSlot); // a re-delivered announcement must not follow it again
    }
  }

  /** Count one dropped EB: ours in the named counter, another pool's in {@code netSkipped}. */
  private void skip(Pending p, AtomicLong ownCounter) {
    (p.own ? ownCounter : netSkipped).incrementAndGet();
  }

  private static long[] offsetsOf(Pending p) {
    synchronized (p) {
      return p.offsetsMs.stream().mapToLong(Long::longValue).toArray();
    }
  }

  private ForgeEbNetworkStats.Kind classifyForNetwork(Pending p, double tau) {
    return network == null
        ? null
        : network.classifyMiss(tau > 0 ? p.maxFraction / tau : Double.NaN);
  }

  /** Feed the network estimator one decided EB. {@code kind} null = nothing to say. */
  private void recordNetwork(
      Pending p, ForgeEbNetworkStats.Kind kind, long[] offsets, double tau) {
    if (network == null || kind == null) {
      return;
    }
    long p50 = ForgeEbNetworkStats.percentile(offsets, 0.5);
    long p90 = ForgeEbNetworkStats.percentile(offsets, 0.9);
    double tallyOverTau = tau > 0 ? p.maxFraction / tau : Double.NaN;
    network.record(kind, p.txs, p.bytes, tallyOverTau, p50, p90, p.own);
    LOG.log(
        System.Logger.Level.DEBUG,
        "📐 eb-network: eb="
            + (p.own ? "own" : "other")
            + " rb="
            + shortHex(p.rbHash)
            + " kind="
            + kind
            + " txs="
            + p.txs
            + " bytes="
            + p.bytes
            + " tally="
            + String.format(java.util.Locale.ROOT, "%.3f", p.maxFraction)
            + " signers="
            + (p.atDeadline == null ? 0 : p.atDeadline.signers())
            + " p50Ms="
            + p50
            + " p90Ms="
            + p90);
  }

  /**
   * Advance to {@code nowSlot}, at most once per slot and never re-entrantly: snapshot tallies past
   * their deadline and decide the EBs whose window and certification gap have both passed.
   */
  public void tick(long nowSlot) {
    long last = lastTickSlot.get();
    if (nowSlot <= last || !lastTickSlot.compareAndSet(last, nowSlot)) {
      return;
    }
    if (!ticking.compareAndSet(false, true)) {
      return;
    }
    try {
      tickOnce(nowSlot);
    } finally {
      ticking.set(false);
    }
  }

  private void tickOnce(long nowSlot) {
    trim(certified, c -> c.slot);
    trim(forged, slot -> slot);
    trim(decided, slot -> slot);
    // Index entries whose EB was dropped or replaced (a race with noteAnnounced) are unreachable.
    byRb.entrySet().removeIf(e -> byEb.get(e.getValue().ebKey) != e.getValue());
    // Bound the pending set: the oldest (by announce slot, unannounced last) go first.
    if (byEb.size() > MAX_PENDING) {
      List<Map.Entry<String, Pending>> all = new ArrayList<>(byEb.entrySet());
      all.sort(
          java.util.Comparator.comparingLong(
              (Map.Entry<String, Pending> e) ->
                  e.getValue().announceSlot < 0 ? Long.MAX_VALUE : e.getValue().announceSlot));
      for (int i = 0; i < all.size() - MAX_PENDING; i++) {
        drop(all.get(i).getKey(), all.get(i).getValue());
        dropped.incrementAndGet();
      }
    }
    List<Map.Entry<String, Pending>> candidates = new ArrayList<>(byEb.entrySet());
    List<ForgeEbAdaptive.Outcome> ready = new ArrayList<>();
    for (Map.Entry<String, Pending> entry : candidates) {
      try {
        tickEntry(entry, nowSlot, ready);
      } catch (RuntimeException e) {
        // AD43: a throwing probe costs this EB one tick, never the other EBs' decisions.
        probeFailures.incrementAndGet();
        LOG.log(System.Logger.Level.WARNING, "eb-adaptive: probe failed for one EB: " + e);
      }
    }
    for (ForgeEbAdaptive.Outcome o : ready) {
      controller.onOutcome(o);
    }
    reviewNetwork();
  }

  /** The vote-timing samples held for the announcing RB (test and diagnostics). AD42. */
  int voteSamples(byte[] rbHash) {
    Pending p = byRb.get(key(rbHash));
    if (p == null) {
      return -1;
    }
    synchronized (p) {
      return p.offsetsMs.size();
    }
  }

  /** Probe failures survived by the tick (AD43). */
  public long probeFailureCount() {
    return probeFailures.get();
  }

  private void tickEntry(
      Map.Entry<String, Pending> entry, long nowSlot, List<ForgeEbAdaptive.Outcome> ready) {
    {
      Pending p = entry.getValue();
      if (p.firstSeenTick < 0) {
        p.firstSeenTick = nowSlot;
      }
      byte[] rb = p.rbHash;
      if (rb == null) {
        if (nowSlot - p.firstSeenTick > EXPIRE_SLOTS) {
          drop(entry.getKey(), p); // its announcement never arrived
          expired.incrementAndGet();
        }
        return;
      }
      long deadline = window.deadlineSlot(p.announceSlot);
      if (nowSlot <= deadline) {
        return;
      }
      if (p.atDeadline == null) {
        p.atDeadline = tallies.at(rb).orElse(null);
        if (p.atDeadline != null) {
          p.maxFraction = p.atDeadline.fraction();
        }
      }
      long evalSlot = deadline + window.certificationGap(p.announceSlot);
      if (!p.own && p.txs < 0 && sizes != null) {
        // Another pool's EB: its size is whatever closure this node holds for it. Asked on every
        // tick until the decision (the closure can arrive any time before it) and at the decision
        // itself; the probe is a plain size read.
        sizes
            .at(rb)
            .ifPresent(
                sz -> {
                  p.txs = sz.txs();
                  p.bytes = sz.bytes();
                });
      }
      if (nowSlot < evalSlot) {
        return;
      }
      boolean giveUp = nowSlot > evalSlot + EXPIRE_SLOTS;
      if (p.atDeadline == null) {
        if (giveUp) {
          drop(entry.getKey(), p);
          skip(p, expired);
        }
        return;
      }
      Tally now = tallies.at(rb).orElse(null);
      if (now != null) {
        p.maxFraction = Math.max(p.maxFraction, now.fraction());
      }
      if (!onChain.test(rb)) {
        drop(entry.getKey(), p);
        skip(p, orphaned);
        if (p.own) {
          LOG.log(
              System.Logger.Level.INFO,
              "📐 eb-adaptive: ignoring orphaned rb=" + shortHex(rb) + " (not on our chain)");
        }
        return;
      }
      Optional<Child> child = chain.childOf(rb);
      if (child.isEmpty() || nowSlot < child.get().slot() + FOLD_SLOTS) {
        if (giveUp) {
          drop(entry.getKey(), p);
          skip(p, unknown);
        }
        return; // no child yet, or its fold has not run: UNKNOWN for now
      }
      Child c = child.get();
      // By HASH: the current child must be one of the blocks seen carrying the certificate. A
      // slot would confuse two forks' blocks at one slot (a slot battle, a reorg to a sibling).
      Carriers carriers = certified.get(p.rbKey);
      boolean isCertified = carriers != null && carriers.hashes.contains(key(c.hash()));
      double tau = p.atDeadline.tau();
      long[] offsets = offsetsOf(p);
      // What the network estimator learns from this EB (null = nothing: the child could not have
      // certified it). A miss with no certificate is split into "the votes sufficed but nobody
      // embedded" and "the calibrated tally was below tau"; only the latter says anything about
      // the EB's size.
      ForgeEbNetworkStats.Kind netKind =
          isCertified ? ForgeEbNetworkStats.Kind.CERTIFIED : null;
      if (!isCertified) {
        String why = null;
        if (!window.mayCertify(p.announceSlot, c.slot())) {
          why = "its child at slot " + c.slot() + " could not certify (gap or epoch rule)";
        } else if (forged.containsKey(key(c.hash()))) {
          why = "its child is a block we forged without a certificate";
          // Bean declining to embed proves nothing about the votes unless bean's own tally
          // reached tau; otherwise judge it like any miss (bean may simply have heard too few).
          netKind =
              p.maxFraction >= tau
                  ? ForgeEbNetworkStats.Kind.NOT_EMBEDDED
                  : classifyForNetwork(p, tau);
        } else if (p.maxFraction >= tau) {
          why = "bean's tally reached tau but no certificate was seen";
          netKind = ForgeEbNetworkStats.Kind.NOT_EMBEDDED;
        } else {
          netKind = classifyForNetwork(p, tau);
        }
        if (why != null) {
          drop(entry.getKey(), p);
          skip(p, unknown);
          if (p.own) {
            LOG.log(
                System.Logger.Level.INFO,
                "📐 eb-adaptive: ignoring rb=" + shortHex(rb) + ": " + why);
          }
          recordNetwork(p, netKind, offsets, tau);
          return;
        }
      }
      drop(entry.getKey(), p);
      recordNetwork(p, netKind, offsets, tau);
      if (!p.own) {
        return; // another pool's EB teaches the estimator only, never the controller
      }
      long lateAfter = controller.config().lateAfterMs();
      int late = (int) java.util.Arrays.stream(offsets).filter(o -> o > lateAfter).count();
      ready.add(
          new ForgeEbAdaptive.Outcome(
              shortHex(rb),
              p.txs,
              p.bytes,
              p.capAtForge,
              p.capBytesAtForge,
              isCertified,
              p.maxFraction,
              p.atDeadline.tau(),
              offsets.length, // the late fraction is of the votes bean timed
              ForgeEbAdaptive.p90(offsets),
              late));
    }
  }

  /**
   * Once per review period: derive the target from the estimator, steer the controller's would-cap
   * toward it (bounded steps, never above it) and write the estimator state. Runs on the tick, off
   * the forge thread.
   */
  private void reviewNetwork() {
    if (network == null) {
      return;
    }
    long now = nowMillis.getAsLong();
    if (!network.reviewDue(now)) {
      return;
    }
    controller.setNetSteer(network.config().steer());
    controller.onNetworkReview(network.computeTarget(), now);
    network.persistIfDirty();
  }

  /** Write the estimator state now (shutdown). */
  public void flushNetwork() {
    if (network != null) {
      network.flush();
    }
  }

  /** The {@code 📐 eb-network} line, when due at {@code nowMillis}; empty otherwise or when off. */
  public Optional<String> networkSummaryDue(long nowMillis) {
    return network == null ? Optional.empty() : network.summaryDue(nowMillis);
  }

  /** Other pools' EBs followed to a decision that said nothing (see {@link #netSkippedCount}). */
  public long netSkippedCount() {
    return netSkipped.get();
  }

  /** The 5-minute summary, when due at {@code nowMillis}; empty otherwise. */
  public Optional<String> summaryDue(long nowMillis) {
    long last = lastSummaryMillis.get();
    if (nowMillis - last < controller.config().summaryMillis()
        || !lastSummaryMillis.compareAndSet(last, nowMillis)) {
      return Optional.empty();
    }
    return Optional.of(
        controller.summaryLine()
            + " pending="
            + byEb.size()
            + " orphaned="
            + orphaned.get()
            + " expired="
            + expired.get()
            + " unknown="
            + unknown.get()
            + " dropped="
            + dropped.get());
  }

  public long orphanedCount() {
    return orphaned.get();
  }

  public long unknownCount() {
    return unknown.get();
  }

  public int pendingCount() {
    return byEb.size();
  }
}
