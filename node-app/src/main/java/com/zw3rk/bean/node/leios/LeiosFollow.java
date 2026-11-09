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

import com.zw3rk.bean.crypto.BytesKey;
import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.MuxException;
import com.zw3rk.bean.network.mux.PeerThreadFailures;
import com.zw3rk.bean.network.protocols.leios.FreshestFirstFetchPolicy.Offer;
import com.zw3rk.bean.network.protocols.leios.LeiosAnnounceClient;
import com.zw3rk.bean.network.protocols.leios.LeiosBlockNotify;
import com.zw3rk.bean.network.protocols.leios.LeiosBlockNotifyClient;
import com.zw3rk.bean.network.protocols.leios.LeiosFetch;
import com.zw3rk.bean.network.protocols.leios.LeiosFetchClient;
import com.zw3rk.bean.network.protocols.leios.LeiosVotesClient;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.NavigableSet;
import java.util.TreeSet;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BooleanSupplier;

/**
 * The Leios consumer half of the follow loop (CIP-0164; M8.1): over a handshaken {@link Mux}, run
 * the four Leios mini-protocol consumers and a freshest-first fetch worker so the node learns which
 * Endorser Blocks exist, pulls their bodies + referenced transactions, and receives committee votes
 * — handing each to a {@link LeiosFollowSink} (which verifies certs + applies certified EBs to the
 * ledger). Mirrors how {@code N2nDuplex.start} layers the diffusion bundle onto the same
 * connection.
 *
 * <p><b>Flag-gated by construction:</b> {@link NodeFollower} only calls this when a sink is
 * supplied, because opening the Leios mini-protocol ids against a peer that does not speak Leios
 * (today's Preview/mainnet relays) would trip the peer's unassigned-protocol guard and tear the
 * connection down. It is wired and loopback-proven now, ready to enable against the Leios testnet
 * (cardano-node 11.x+, ~2026-06-23) once its wire/ids are pinned.
 *
 * <p>PIN-AT-BUILD: the mux ids + message wire are provisional (see {@code
 * network-protocols/leios}).
 */
public final class LeiosFollow {

  private LeiosFollow() {}

  /** Default per-stream credit granted to upstream producers. */
  public static final int DEFAULT_CREDIT = 64;

  /** Start the Leios consumers + fetch worker on virtual threads; returns immediately. */
  public static void start(Mux mux, LeiosFollowSink sink, BooleanSupplier running) {
    start(mux, sink, running, DEFAULT_CREDIT);
  }

  /** As {@link #start(Mux, LeiosFollowSink, BooleanSupplier)} with an explicit stream credit. */
  public static void start(Mux mux, LeiosFollowSink sink, BooleanSupplier running, int credit) {
    OfferQueue offers = new OfferQueue(running);

    Thread.ofVirtual()
        .name("leios-announce")
        .uncaughtExceptionHandler(
            PeerThreadFailures.endsConnectionOnError("leios-announce-client", mux))
        .start(
            () ->
                new LeiosAnnounceClient(mux.channel(MiniProtocolId.LEIOS_ANNOUNCE), credit)
                    .run(
                        a -> {
                          sink.announced(a);
                          offers.add(new Offer(a.slot(), a.ebHash(), 0));
                        }));

    Thread.ofVirtual()
        .name("leios-notify")
        .uncaughtExceptionHandler(
            PeerThreadFailures.endsConnectionOnError("leios-notify-client", mux))
        .start(
            () ->
                new LeiosBlockNotifyClient(mux.channel(MiniProtocolId.LEIOS_BLOCK_NOTIFY), credit)
                    .run(
                        offer -> {
                          if (offer instanceof LeiosBlockNotify.BlockOffer bo) {
                            offers.add(new Offer(bo.slot(), bo.ebHash(), bo.ebSize()));
                            // A BlockNotify offer IS an EB announcement (slot + hash). Notify the
                            // sink so a consumer that keys voting/cert state by the announce slot
                            // (LeiosProducerService) learns it even when the upstream serves only
                            // LeiosBlockNotify and not the separate LeiosAnnounce stream (the
                            // producer store does exactly that). Height is unknown here (0).
                            sink.announced(
                                new com.zw3rk.bean.network.protocols.leios.LeiosAnnounce
                                    .BlockAnnouncement(bo.slot(), bo.ebHash(), 0));
                          }
                          // BlockTxsOffer is handled implicitly: an EB's txs come with its Block.
                        }));

    Thread.ofVirtual()
        .name("leios-votes")
        .uncaughtExceptionHandler(
            PeerThreadFailures.endsConnectionOnError("leios-votes-client", mux))
        .start(
            () ->
                new LeiosVotesClient(mux.channel(MiniProtocolId.LEIOS_VOTES), credit)
                    .run(sink::voteReceived));

    LeiosFetchClient fetch = new LeiosFetchClient(mux.channel(MiniProtocolId.LEIOS_FETCH));
    Thread.ofVirtual()
        .name("leios-fetch")
        .uncaughtExceptionHandler(
            PeerThreadFailures.endsConnectionOnError("leios-fetch-client", mux))
        .start(() -> fetchLoop(offers, fetch::fetchBlocks, sink, running));
  }

  /**
   * Pull the freshest outstanding EB, deliver it to the sink, repeat until shutdown. A closed
   * channel ends the worker quietly; any other failure (a protocol violation, a sink bug) is not
   * swallowed (ZD16) but propagates to the thread's WS78 handler, which logs and counts it.
   */
  static void fetchLoop(
      OfferQueue offers,
      java.util.function.Function<List<byte[]>, List<LeiosFetch.Block>> fetch,
      LeiosFollowSink sink,
      BooleanSupplier running) {
    try {
      while (running.getAsBoolean()) {
        Offer next = offers.takeFreshest();
        if (next == null) {
          return; // shutdown
        }
        for (LeiosFetch.Block block : fetch.apply(List.of(next.ebHash()))) {
          sink.ebFetched(block.eb(), block.txs());
        }
      }
    } catch (MuxException channelGone) {
      // the connection dropped — the follow loop will reconnect and restart us.
    }
  }

  /**
   * Outstanding fetch offers, de-duplicated by EB hash, with freshest-first selection. An offer can
   * arrive from both LeiosAnnounce and LeiosBlockNotify; the one with the known (larger) size wins.
   * The fetch worker blocks on {@link #takeFreshest} until work or shutdown. Package-private as a
   * test seam (Regression_197_leios_offerqueue_carrier_pinning).
   *
   * <p>#197 (wedge-birth RCA, lode/reports/2026-07-18-197-wedge-birth-rca.md): the fetch worker is
   * the {@code leios-fetch} <em>virtual</em> thread and idles here in a 200 ms re-check loop — the
   * exact shape of the Mempool wedge birth, where a vthread's {@code Object.wait} pins its carrier
   * whenever the JEP 491 preempt-freeze fails (an uncompensated VM-level park). The queue is
   * therefore guarded by a {@code ReentrantLock} whose {@code Condition} parks via LockSupport —
   * the designed virtual-thread yield point — never by a monitor wait. Mirrors {@code
   * Mempool.awaitChange} ({@code 6ca149ab4}).
   */
  static final class OfferQueue {
    /**
     * NET-2: the follow path drains one EB per fetch round-trip while the announce/notify streams
     * feed at wire speed, so a hostile upstream announcing distinct EB hashes faster than fetch RTT
     * grew this map without bound. The cap keeps at most this many distinct offers; beyond it the
     * incoming offer is dropped (drop-newest: the queued set the worker is draining is never
     * displaced by the flood) and counted in {@link #droppedOfferCount}. 1024 distinct EBs far
     * exceeds any honest announce→certify window while bounding the retained bytes to ~64 KiB of
     * hashes plus offer records.
     */
    static final int MAX_OFFERS = 1024;

    private final ReentrantLock lock = new ReentrantLock();
    private final Condition offered = lock.newCondition();
    private final Map<BytesKey, Offer> byHash = new HashMap<>();
    // Freshest-first order (highest slot, ties by unsigned EB hash — the same winner {@link
    // FreshestFirstFetchPolicy#pickFreshest} picks) maintained incrementally under {@link #lock},
    // so the fetch worker takes the freshest in O(log N) instead of scanning every offer.
    private final NavigableSet<Offer> byFreshness =
        new TreeSet<>(
            Comparator.comparingLong(Offer::slot)
                .thenComparing(Offer::ebHash, Arrays::compareUnsigned));
    private final BooleanSupplier running;
    private final java.util.concurrent.atomic.AtomicLong droppedOffers =
        new java.util.concurrent.atomic.AtomicLong();

    OfferQueue(BooleanSupplier running) {
      this.running = running;
    }

    void add(Offer offer) {
      lock.lock();
      try {
        BytesKey key = BytesKey.of(offer.ebHash());
        Offer prev = byHash.get(key);
        Offer next = prev == null || offer.ebSize() > prev.ebSize() ? offer : prev;
        if (next != offer) {
          // Known hash with a known (larger) size wins — the queued offer stands.
          offered.signalAll();
          return;
        }
        if (prev != null) {
          byFreshness.remove(prev);
        } else if (byHash.size() >= MAX_OFFERS) {
          // A genuinely new entry past the cap: drop it (drop-newest) rather than growing.
          droppedOffers.incrementAndGet();
          return;
        }
        byHash.put(key, offer);
        byFreshness.add(offer);
        offered.signalAll();
      } finally {
        lock.unlock();
      }
    }

    /** Offers dropped by the {@link #MAX_OFFERS} cap — 0 in every honest run. */
    long droppedOfferCount() {
      return droppedOffers.get();
    }

    /** Queued distinct offers — never above {@link #MAX_OFFERS}. */
    int queuedOfferCount() {
      lock.lock();
      try {
        return byHash.size();
      } finally {
        lock.unlock();
      }
    }

    /** Block until an offer is available (return the freshest, removing it) or shutdown (null). */
    Offer takeFreshest() {
      lock.lock();
      try {
        while (byHash.isEmpty()) {
          if (!running.getAsBoolean()) {
            return null;
          }
          try {
            // Same 200 ms shutdown re-poll cadence as the previous lock.wait(200); an add()
            // signal still wakes the worker immediately (spurious wakeups re-checked by the loop).
            offered.awaitNanos(200_000_000L);
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
          }
        }
        Offer best = byFreshness.last();
        byFreshness.remove(best);
        byHash.remove(BytesKey.of(best.ebHash()));
        return best;
      } finally {
        lock.unlock();
      }
    }
  }
}
