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
package com.zw3rk.bean.node;

import com.zw3rk.bean.node.forge.BlockProducer;
import java.util.concurrent.atomic.AtomicLong;

/**
 * A thread-safe holder for the <b>live epoch nonce η of the currently-selected chain</b> — the
 * bridge that lets the block {@link BlockProducer} read the network η under the <b>multi-peer</b>
 * follow path, mirroring what the single-peer path gets from {@code
 * HeaderMonitor.liveEpochNonce()}. It also carries the <b>best network tip slot</b> a peer has
 * announced ({@link #observeNetworkTip}/{@link #networkTipSlot}), the same follow→producer bridge
 * the producer's caught-up gate ({@link ForgeSyncGate}) reads to avoid forging on a stale tip.
 *
 * <p>Why this exists: the producer forges with the FOLLOW's η (the network's, folded from every
 * block of the selected chain — never a self-evolved one, which would fork on a multi-producer
 * chain). On the single-peer path {@code NodeFollower} feeds {@code HeaderMonitor}, whose forward
 * fold gives that η. {@code MultiPeerFollower} cannot reuse that monitor — it reorgs across peers,
 * and the monitor's fold has no rollback — so each peer instead carries its own rollback-correct
 * {@link PeerHeaderValidator}. After the cross-peer fork choice adopts a run, the <em>winning</em>
 * validator's η is, by construction, the selected chain's η: the follower publishes it here and the
 * producer reads it. Implements {@link BlockProducer.FollowEpochNonce} directly so it drops into
 * the producer in place of the single-peer lambda.
 *
 * <p>η is per-epoch (constant within an epoch, finalised at the boundary from settled history), so
 * a value published on one adoption stays correct for every slot of that epoch; {@link #forEpoch}
 * returns it only when the selected chain has reached the queried epoch, else {@code null} ⇒ the
 * producer skips the slot (better a missed slot than a block with a stale η the network rejects).
 */
public final class LiveEpochNonce implements BlockProducer.FollowEpochNonce, EpochNonceView {

  /**
   * The (epoch, η, next-epoch η) triple, published atomically as one immutable value behind a single
   * volatile reference (the same torn-free pattern as {@link ForgeSyncGate.BestCandidateTip}). One
   * volatile read in {@link #forEpoch} therefore sees a consistent triple — critical now that
   * forEpoch reads <em>two</em> of the three fields ({@code epoch} to gate, then {@code nonce} or
   * {@code nextNonce}): with the former three-separate-volatiles layout a concurrent {@link #set}
   * could interleave a stale {@code epoch} with a fresh {@code nextNonce}, so a boundary query could
   * return the wrong epoch's η. {@code null} until the first publish.
   */
  private record Published(long epoch, byte[] nonce, byte[] nextNonce, boolean nextNonceFrozen) {
    // Defensive copy on INPUT so the set() caller's arrays never leak into the holder. The accessors
    // return the stored reference directly (no per-read clone) — forEpoch hands the array back
    // read-only per the class contract (matching HeaderMonitor.liveEpochNonce()), so callers must
    // NOT mutate what forEpoch/nextEpochNonce return.
    private Published {
      nonce = nonce.clone();
      nextNonce = nextNonce.clone();
    }
  }

  private volatile Published published = null;

  // The best (highest) tip slot any peer has announced over ChainSync — the network's best-known
  // tip. Multi-writer (one virtual thread per peer), so a running max under an atomic.
  // Long.MIN_VALUE
  // until the first announcement, which the gate treats as "unknown ⇒ caught up" (fail-open).
  private final AtomicLong networkTipSlot = new AtomicLong(Long.MIN_VALUE);

  // Wall-clock millis of the most recent observeNetworkTip — the caught-up gate's liveness signal
  // (#68). A stalled follow stops calling observeNetworkTip, so a frozen running-max tip (which on
  // the announced-tip axis looks identical to "caught up") can be told apart from a live one by
  // this
  // stamp's age. Long.MIN_VALUE until the first observation. Multi-writer (one thread per peer).
  private final AtomicLong networkTipObservedAtMillis = new AtomicLong(Long.MIN_VALUE);

  /**
   * Observe a peer's announced ChainSync tip slot; keeps the running max across peers and stamps
   * the observation time. Even a lagging announcement (a slot below the current max) refreshes the
   * timestamp — the follow is still delivering RollForwards, i.e. it is live (#68).
   */
  public void observeNetworkTip(long slot) {
    networkTipSlot.accumulateAndGet(slot, Math::max);
    networkTipObservedAtMillis.set(System.currentTimeMillis());
  }

  /** The best network tip slot a peer has announced, or {@code Long.MIN_VALUE} before any. */
  public long networkTipSlot() {
    return networkTipSlot.get();
  }

  /**
   * Wall-clock millis of the most recent {@link #observeNetworkTip}, or {@code Long.MIN_VALUE}
   * before any. The caught-up gate ({@link ForgeSyncGate}) treats an old stamp as a stalled/blind
   * follow and falls back to the wall-clock backstop rather than trusting the frozen running max.
   */
  public long networkTipObservedAtMillis() {
    return networkTipObservedAtMillis.get();
  }

  /**
   * Publish the selected chain's nonces. Called by the follow after an adoption with the winning
   * validator's current epoch, its η, and the projected η of the <b>next</b> epoch (for the
   * leadership-schedule emitter). The bytes are defensively copied.
   *
   * <p>{@code nextNonceFrozen} is #201's fix and is <b>not</b> optional: η(E+1) is {@code candidate
   * ⭒ lastEpochBlock}, and the candidate keeps evolving with every block until <em>our own</em>
   * chain passes {@code firstSlot(E+1) − 4k/f}. Publishing a projection taken before that point
   * hands every consumer a nonce the next block invalidates — on mainnet 2026-08-02, while node-1
   * caught up from the #156 wedge, that produced two disjoint leadership schedules for epoch 646
   * and two for 647, the wrong one of each installed in the producer's forge-facing schedule. Pass
   * {@link com.zw3rk.bean.node.PeerHeaderValidator#nextEpochNonceFrozen()}; when it is false,
   * {@link #forEpoch}/{@link #nextEpochNonce} withhold the projection and every consumer defers.
   */
  public void set(long epoch, byte[] nonce, byte[] nextNonce, boolean nextNonceFrozen) {
    // One atomic publish of the whole tuple (the record's constructor defensively copies the
    // arrays); a single volatile store, so a reader never sees a torn (epoch, η, next-η, frozen).
    this.published = new Published(epoch, nonce, nextNonce, nextNonceFrozen);
  }

  /**
   * Bootstrap seed: publish a <em>statically-known</em> epoch η when nothing has been published yet
   * (i.e. before any chain adoption). Returns {@code true} iff it seeded.
   *
   * <p>Why this exists — the genesis chicken-and-egg. On a snapshot-less, multi-producer
   * from-genesis devnet, {@code liveEpochNonce} is normally fed only by {@code MultiPeerFollower}'s
   * η publish on a chain <em>adoption</em>. At genesis no peer has forged a block yet, so there is
   * no adoption, so {@link #forEpoch} returns {@code null} for every epoch, so the producer skips
   * every slot and never forges — a permanent deadlock where each bean waits for the others to
   * forge first. But the genesis epoch's η is not a discovered value: it is the neutral nonce
   * (proto-devnet extra-entropy NeutralNonce), the same on every bean. Seeding it here breaks the
   * deadlock: the producer forges its genesis-epoch slots with the canonical neutral η, the first
   * forged block is adopted, and from then on the real per-adoption {@link #set} publishes take
   * over.
   *
   * <p>Idempotent and safe against a live feed: it only writes while {@code epoch ==
   * Long.MIN_VALUE} (nothing published), so it never clobbers a real adoption's η, and re-seeding
   * (or seeding after the chain has moved on) is a no-op. {@code nonce}/{@code nextNonce} are
   * defensively copied.
   */
  public synchronized boolean seedIfUnset(long epoch, byte[] nonce, byte[] nextNonce) {
    if (this.published != null) {
      return false; // a real (or earlier) publish already governs; never clobber it
    }
    // A statically-known genesis η, not a projection off a partial fold — frozen by construction.
    set(epoch, nonce, nextNonce, /* nextNonceFrozen= */ true);
    return true;
  }

  /**
   * The selected chain's η for {@code epoch}. Returns η for the published epoch, and — the FOLLOW-6
   * fix — {@code nextNonce} for the <b>immediate next</b> epoch; otherwise {@code null} (the producer
   * then skips the slot). The returned array is the internal reference — callers must not mutate it
   * (matches {@code HeaderMonitor.liveEpochNonce()}'s contract).
   *
   * <p><b>Why serve the next epoch (FOLLOW-6).</b> η is published only on the <em>adoption</em> of a
   * block in an epoch, so at an epoch boundary {@code forEpoch(E+1)} used to be {@code null} for the
   * first slots of E+1 — no E+1 block is adopted yet (bean itself may lead the first slot) — and the
   * producer forfeited those leader slots (~{@code 20·f·σ}/epoch). But η(E+1) = candidate ⭒
   * lastEpochBlock is <em>frozen a randomness-stability window before the boundary</em>, so once the
   * follow's tip is in epoch E the holder's {@code nextNonce} already carries the network-correct
   * η(E+1). Serving it lets the producer forge the first slots of the new epoch.
   *
   * <p>Two conditions from the review are honoured by construction: <em>wall-clock has crossed the
   * boundary</em> — the producer only queries {@code forEpoch(E+1)} when the wall-clock slot is in
   * E+1; and <em>the tip is caught up to the last pre-boundary block</em> — the producer's
   * independent caught-up gate ({@link ForgeSyncGate}, via {@code mayForge}) blocks forging while the
   * follow lags, so a lagging follow whose {@code nextNonce} is not yet the finalized projection can
   * never forge a stale η here. Epochs two or more ahead stay {@code null}: their η is not yet
   * knowable.
   */
  @Override
  public byte[] forEpoch(long epoch) {
    Published p = published; // one volatile read ⇒ a consistent (epoch, η, next-η) triple
    if (p == null) {
      return null; // nothing published yet
    }
    if (p.epoch() == epoch) {
      return p.nonce();
    }
    if (epoch == p.epoch() + 1) {
      // FOLLOW-6: the finalized η of the immediate next epoch — but only once our own fold froze
      // the candidate it is built from (#201); before that it is a moving projection, not an η.
      return p.nextNonceFrozen() ? p.nextNonce() : null;
    }
    return null;
  }

  /** The epoch the selected chain is in, or {@code Long.MIN_VALUE} before the first publish. */
  public long currentEpoch() {
    Published p = published;
    return p == null ? Long.MIN_VALUE : p.epoch();
  }

  /**
   * The η for the epoch <em>after</em> {@link #currentEpoch()} (for the next-epoch leadership
   * schedule), or {@code null} before the first publish <b>and while the publishing validator has
   * not frozen its candidate nonce</b> (#201 — see {@link #set}). Internal reference — read-only.
   */
  public byte[] nextEpochNonce() {
    Published p = published;
    return p == null || !p.nextNonceFrozen() ? null : p.nextNonce();
  }
}
