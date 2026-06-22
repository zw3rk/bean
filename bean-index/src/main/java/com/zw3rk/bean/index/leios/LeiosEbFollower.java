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
package com.zw3rk.bean.index.leios;

import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.protocols.handshake.HandshakeClient;
import com.zw3rk.bean.network.protocols.handshake.HandshakeResult;
import com.zw3rk.bean.network.protocols.keepalive.KeepAliveClient;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosFetch;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosNotify;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosNotifyServer;
import com.zw3rk.bean.network.protocols.leios.demo.LeiosRelayStore;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * The bean-index <b>EB-layer follower</b> (plan §5 B.1): a thin runnable that opens a
 * <b>dedicated</b> N2N connection to a Leios relay — separate from bean-index's ledger follow — and
 * feeds the off-chain EB layer (EBs, votes, EB tx bodies) into a {@link LeiosEbSink} (e.g. {@link
 * LeiosEbIndex}).
 *
 * <p><b>Why a dedicated connection.</b> The live relay withholds {@code LeiosNotify} when the same
 * connection also runs continuous chain-sync / block-fetch (plan §3 0.3, {@code testnet-wire.md}),
 * so this follower must NOT share bean-index's ledger-follow mux — it dials its own.
 *
 * <p><b>How.</b> It reuses the proven {@code network-protocols} driver {@link
 * com.zw3rk.bean.network.protocols.leios.demo.LeiosEbFollower#followInto} (handshake → mux
 * 18/19 → drain offers, fetch + hash-verify, store), which deposits into a {@link LeiosRelayStore}.
 * To feed the sink without storing wire types, it subscribes to that store's notification source
 * <em>before</em> draining: as the driver stores each EB / tx batch / vote, the store broadcasts a
 * notification, and a drain thread normalizes the stored value via {@link LeiosWireAdapter} and
 * pushes it to the sink. The connection + run-loop are the only part this class owns; the protocol
 * mechanics stay in {@code network-protocols} (this is the part {@code LeiosFollowMain} does in
 * node-app, rewritten minimally and without any node-app dependency).
 *
 * <p>The live socket run-loop ({@link #follow}) is exercised by a gated integration test in a later
 * chunk, not unit-tested here; the testable logic lives in {@link LeiosEbIndex} / {@link
 * LeiosWireAdapter}.
 */
public final class LeiosEbFollower implements AutoCloseable {

  /** The live Leios prototype testnet (CIP-0164; {@code LeiosFollowMain} defaults). */
  public static final String DEFAULT_HOST = "leios-node.play.dev.cardano.org";

  public static final int DEFAULT_PORT = 3001;

  /** magic-164 — the Leios prototype network (Dijkstra from genesis). */
  public static final long DEFAULT_MAGIC = 164L;

  private static final int CONNECT_TIMEOUT_MILLIS = 10_000;
  private static final int KEEP_ALIVE_COOKIE = 0x1234;
  private static final long KEEP_ALIVE_PERIOD_MILLIS = 15_000;
  private static final long RECONNECT_BACKOFF_MILLIS = 5_000;

  /** How many LeiosNotify notifications to drain per {@code followInto} batch before re-arming. */
  private static final int NOTIFICATIONS_PER_BATCH = 256;

  private final String host;
  private final int port;
  private final long magic;
  private final LeiosEbSink sink;
  private final AtomicBoolean running = new AtomicBoolean(true);

  public LeiosEbFollower(String host, int port, long magic, LeiosEbSink sink) {
    this.host = host;
    this.port = port;
    this.magic = magic;
    this.sink = sink;
  }

  /** Convenience: follow the live Leios prototype testnet. */
  public LeiosEbFollower(LeiosEbSink sink) {
    this(DEFAULT_HOST, DEFAULT_PORT, DEFAULT_MAGIC, sink);
  }

  /**
   * Run the EB-layer follow loop until {@link #close()} (or the thread is interrupted): dial,
   * handshake, drain the EB layer into the sink, reconnect with backoff on disconnect. Blocks the
   * calling thread — run it on its own (virtual) thread.
   */
  public void follow() {
    while (running.get()) {
      try (Mux mux = Mux.connectTcp(host, port, CONNECT_TIMEOUT_MILLIS)) {
        HandshakeResult hs =
            HandshakeClient.negotiate(mux.channel(MiniProtocolId.HANDSHAKE), magic);
        if (!(hs instanceof HandshakeResult.Accepted)) {
          // refused — back off and retry; the relay may not be up yet.
          backoff();
          continue;
        }

        KeepAliveClient keepAlive = new KeepAliveClient(mux.channel(MiniProtocolId.KEEP_ALIVE));
        keepAlive.probe(KEEP_ALIVE_COOKIE);
        Thread.ofVirtual().name("leios-index-keepalive").start(() -> keepAliveLoop(keepAlive));

        drain(mux);
      } catch (RuntimeException disconnected) {
        // connection ended — fall through to the backoff + reconnect.
      }
      if (running.get()) {
        backoff();
      }
    }
  }

  /**
   * Drain the EB layer on an open connection: subscribe to a {@link LeiosRelayStore}, run the
   * {@code network-protocols} {@link
   * com.zw3rk.bean.network.protocols.leios.demo.LeiosEbFollower#followInto follower driver}
   * into it (which fetches + hash-verifies + stores), and a sibling thread forwards each stored
   * EB/tx/vote into the sink (normalized by {@link LeiosWireAdapter}).
   */
  private void drain(Mux mux) {
    LeiosRelayStore store = new LeiosRelayStore();
    // Subscribe BEFORE driving the follower so the drain thread sees every notification the driver
    // triggers as it stores (the store fans each putEb/putTxs/putVotes out to subscribers).
    DemoLeiosNotifyServer.Source source = store.notificationSource();
    Thread forwarder =
        Thread.ofVirtual().name("leios-index-forwarder").start(() -> forwardToSink(store, source));

    try {
      var notify = mux.channel(DemoLeiosNotify.MINI_PROTOCOL_ID);
      var fetch = mux.channel(DemoLeiosFetch.MINI_PROTOCOL_ID);
      // Reuse the proven network-protocols driver: it drains LeiosNotify, fetches over LeiosFetch,
      // hash-verifies, and deposits into the store. Loop it so a long-lived follow keeps draining
      // (followInto returns after a Done or the batch cap).
      while (running.get()) {
        com.zw3rk.bean.network.protocols.leios.demo.LeiosEbFollower.followInto(
            notify, fetch, store, NOTIFICATIONS_PER_BATCH);
      }
    } finally {
      forwarder.interrupt();
    }
  }

  /**
   * Drain a <b>bounded</b> batch on an open connection and feed the sink — the same store →
   * forwarder → sink path as the live {@link #drain}, but it runs exactly one {@code followInto}
   * pass of {@code maxNotifications} and then forwards exactly {@code expectedNotifications}
   * already-enqueued notifications into the sink synchronously (no infinite loop, no background
   * thread). Package-visible for the loopback integration test, which stands up the demo servers
   * over a loopback mux and asserts the index ends up with the expected EBs/votes — proving the
   * follower → sink → index path end to end. Not used by the live {@link #follow} loop.
   *
   * <p>The subscription is created <em>before</em> the driver runs, so it starts empty and then
   * receives one broadcast per store mutation: a {@code BlockOffer} per stored EB, a {@code
   * BlockTxsOffer} per stored tx batch, and a {@code Votes} per vote batch. The caller controls the
   * loopback producer, so it knows {@code expectedNotifications} exactly and this never blocks on
   * an empty queue.
   *
   * @return the driver's acquire/verify stats for the batch
   */
  com.zw3rk.bean.network.protocols.leios.demo.LeiosEbFollower.Stats drainBatch(
      Mux mux, int maxNotifications, int expectedNotifications) throws InterruptedException {
    LeiosRelayStore store = new LeiosRelayStore();
    DemoLeiosNotifyServer.Source source = store.notificationSource();
    var notify = mux.channel(DemoLeiosNotify.MINI_PROTOCOL_ID);
    var fetch = mux.channel(DemoLeiosFetch.MINI_PROTOCOL_ID);
    // Drive the follower first so the store is fully populated; the subscription queue then holds
    // one notification per stored put (block offers + the txs offer) plus the vote batches seen.
    var stats =
        com.zw3rk.bean.network.protocols.leios.demo.LeiosEbFollower.followInto(
            notify, fetch, store, maxNotifications);
    // Drain the already-enqueued notifications into the sink (all present, so next() never blocks).
    for (int i = 0; i < expectedNotifications; i++) {
      forwardOne(store, source.next());
    }
    return stats;
  }

  /**
   * Forward stored EBs/txs/votes into the sink. Reads the store's broadcast notifications (one per
   * {@code putEb}/{@code putTxs}/{@code putVotes}), pulls the corresponding value back out of the
   * store, normalizes it, and feeds the sink. Idempotent at the sink, so re-delivery is harmless.
   */
  private void forwardToSink(LeiosRelayStore store, DemoLeiosNotifyServer.Source source) {
    try {
      while (running.get()) {
        forwardOne(store, source.next()); // next() blocks until the next stored notification
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    } catch (RuntimeException ended) {
      // store closed / connection torn down — the follow loop reconnects.
    }
    // The store's subscription is per-connection; the store is discarded when drain() returns, so
    // there is nothing to unsubscribe (DemoLeiosNotifyServer.Source has no public close()).
  }

  /**
   * Forward one stored broadcast notification into the sink: pull the corresponding value back out
   * of the store, normalize it via {@link LeiosWireAdapter}, and feed the sink. Idempotent at the
   * sink, so re-delivery is harmless. Shared by the live {@link #forwardToSink} loop and the
   * bounded {@link #drainBatch}.
   */
  private void forwardOne(LeiosRelayStore store, DemoLeiosNotify n) {
    switch (n) {
      case DemoLeiosNotify.BlockOffer offer ->
          store
              .block(offer.point())
              .ifPresent(
                  eb ->
                      sink.onEb(
                          LeiosWireAdapter.toEbRecord(offer.point(), eb),
                          LeiosWireAdapter.toEbTxRefs(offer.point(), eb)));
      case DemoLeiosNotify.BlockTxsOffer txOffer ->
          store
              .block(txOffer.point())
              .ifPresent(
                  eb -> {
                    // Ensure the EB itself is indexed (offer may arrive tx-first on a reconnect),
                    // then hand the raw tx bodies to the gated Conway decode.
                    sink.onEb(
                        LeiosWireAdapter.toEbRecord(txOffer.point(), eb),
                        LeiosWireAdapter.toEbTxRefs(txOffer.point(), eb));
                    List<byte[]> bodies =
                        store.txs(
                            txOffer.point(), DemoLeiosFetch.selectFirst(eb.references().size()));
                    sink.onEbTxs(txOffer.point().ebHash(), bodies);
                  });
      case DemoLeiosNotify.Votes v -> sink.onVotes(adaptVotes(v.votes()));
      default -> {
        /* bare announcement / request — nothing stored to forward */
      }
    }
  }

  private static List<VoteRecord> adaptVotes(List<DemoLeiosNotify.Vote> votes) {
    return votes.stream().map(LeiosWireAdapter::toVoteRecord).toList();
  }

  private void keepAliveLoop(KeepAliveClient keepAlive) {
    try {
      while (running.get()) {
        Thread.sleep(KEEP_ALIVE_PERIOD_MILLIS);
        if (running.get()) {
          keepAlive.probe(KEEP_ALIVE_COOKIE);
        }
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    } catch (RuntimeException ended) {
      // connection ended / shutting down (MuxException is a RuntimeException) — the follow loop
      // reconnects.
    }
  }

  private void backoff() {
    try {
      Thread.sleep(RECONNECT_BACKOFF_MILLIS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      running.set(false);
    }
  }

  /** Stop the follow loop; the in-flight connection is torn down by the surrounding try-with. */
  @Override
  public void close() {
    running.set(false);
  }
}
