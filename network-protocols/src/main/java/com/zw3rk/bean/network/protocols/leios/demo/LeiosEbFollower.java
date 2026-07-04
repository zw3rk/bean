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
package com.zw3rk.bean.network.protocols.leios.demo;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.MuxChannel;
import com.zw3rk.bean.network.protocols.handshake.HandshakeClient;
import com.zw3rk.bean.network.protocols.handshake.HandshakeResult;
import com.zw3rk.bean.network.protocols.keepalive.KeepAliveClient;
import com.zw3rk.bean.network.protocols.keepalive.KeepAliveRunner;
import java.util.Arrays;
import java.util.function.BooleanSupplier;

/**
 * The <b>EB-layer follower</b> client driver: drains {@code LeiosNotify} (mux 18) and, for each
 * offer, fetches over {@code LeiosFetch} (mux 19) and deposits the result into a {@link
 * LeiosRelayStore} — <b>verifying as it goes</b> (the EB hashes to the offered point; each tx
 * hashes to its EB reference). Reused by the runnable follower and by the relay tests; storing into
 * a {@link LeiosRelayStore} is what lets bean <em>re-serve</em> what it followed (follow → store →
 * serve).
 *
 * <p>The fetch contract matches the live relay (verified): tx bodies are requested only after a
 * {@code BlockTxsOffer}, and only after fetching the EB body to learn the tx count.
 */
public final class LeiosEbFollower {

  private LeiosEbFollower() {}

  private static final int CONNECT_TIMEOUT_MILLIS = 10_000;
  private static final int KEEP_ALIVE_COOKIE = 0x1234;
  private static final long KEEP_ALIVE_PERIOD_MILLIS = 15_000;
  private static final long RECONNECT_BACKOFF_MILLIS = 5_000;

  /** How many LeiosNotify notifications to drain per {@link #followInto} batch before re-arming. */
  private static final int NOTIFICATIONS_PER_BATCH = 256;

  /** Result of a follow run: how much was acquired + verified. */
  public record Stats(int ebsStored, int txBatchesStored, int votesStored, int verifiedTxs) {}

  /**
   * Run a <b>dedicated-connection</b> EB-layer follow loop until {@code running} goes false (or the
   * calling thread is interrupted): dial {@code host:port}, handshake ({@code magic}), keep-alive,
   * then loop {@link #followInto} into {@code store} — reconnecting with backoff on disconnect.
   * Blocks the calling thread; run it on its own (virtual) thread.
   *
   * <p><b>Why dedicated.</b> The live Leios relay withholds {@code LeiosNotify} when the same
   * connection also runs continuous chain-sync / block-fetch (see {@code testnet-wire.md}); the EB
   * layer must dial its own link, separate from the ledger follow. Extracted here from the
   * bean-index B.1 follower so the node-app producer and bean-index share one implementation (the
   * protocol mechanics already live in {@link #followInto}).
   *
   * <p>The caller re-serves / folds what lands in {@code store} (a {@link LeiosRelayStore} fans
   * each {@code putEb}/{@code putTxs}/{@code putVotes} out to its subscribers), so this method only
   * owns the connection + run-loop.
   */
  public static void follow(
      String host, int port, long magic, LeiosRelayStore store, BooleanSupplier running) {
    while (running.getAsBoolean()) {
      try (Mux mux = Mux.connectTcp(host, port, CONNECT_TIMEOUT_MILLIS)) {
        HandshakeResult hs =
            HandshakeClient.negotiate(mux.channel(MiniProtocolId.HANDSHAKE), magic);
        if (!(hs instanceof HandshakeResult.Accepted)) {
          // refused — back off and retry; the relay may not be up yet.
          backoff(running);
          continue;
        }
        KeepAliveClient keepAlive = new KeepAliveClient(mux.channel(MiniProtocolId.KEEP_ALIVE));
        keepAlive.probe(KEEP_ALIVE_COOKIE);
        Thread.ofVirtual()
            .name("leios-eb-keepalive")
            .start(
                () ->
                    KeepAliveRunner.runPeriodic(
                        keepAlive,
                        KEEP_ALIVE_COOKIE,
                        KEEP_ALIVE_PERIOD_MILLIS,
                        running,
                        mux::close));

        MuxChannel notify = mux.channel(DemoLeiosNotify.MINI_PROTOCOL_ID);
        MuxChannel fetch = mux.channel(DemoLeiosFetch.MINI_PROTOCOL_ID);
        // followInto returns after a Done or the batch cap; loop it so a long-lived follow keeps
        // draining the EB layer into the store.
        while (running.getAsBoolean()) {
          followInto(notify, fetch, store, NOTIFICATIONS_PER_BATCH);
        }
      } catch (RuntimeException disconnected) {
        // connection ended (MuxException is a RuntimeException) — fall through to
        // backoff+reconnect.
      }
      if (running.getAsBoolean()) {
        backoff(running);
      }
    }
  }

  private static void backoff(BooleanSupplier running) {
    try {
      Thread.sleep(RECONNECT_BACKOFF_MILLIS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  /**
   * Drain up to {@code maxNotifications} notifications, fetching + verifying + storing each offer.
   * Caps tx fetches at the first 64 of an EB (one TxBitmaps chunk).
   */
  public static Stats followInto(
      MuxChannel notify, MuxChannel fetch, LeiosRelayStore store, int maxNotifications) {
    int ebs = 0;
    int txBatches = 0;
    int votes = 0;
    int verifiedTxs = 0;
    for (int i = 0; i < maxNotifications; i++) {
      notify.send(new DemoLeiosNotify.RequestNext().encode());
      switch (DemoLeiosNotify.decode(notify.receiveItem())) {
        case DemoLeiosNotify.BlockOffer offer -> {
          DemoLeiosFetch.Block eb = fetchBlock(fetch, offer.point());
          if (Arrays.equals(eb.computeEbHash(), offer.point().ebHash())) {
            store.putEb(offer.point(), eb);
            ebs++;
          }
        }
        case DemoLeiosNotify.BlockTxsOffer txOffer -> {
          DemoLeiosFetch.Block eb = fetchBlock(fetch, txOffer.point());
          // #126 fetch-before-fold: we fetched the EB body here only to size its txs — RETAIN it so
          // the relay store is self-consistent. A BlockTxsOffer can arrive without a preceding
          // BlockOffer, which used to leave the store with txs but no body; a downstream fetch (or
          // the EbFoldingBlockSink fold via txsForSlot) would then request a body we never stored,
          // throwing "no EB body". Store it when absent + it hashes to the offered point (the same
          // guard the BlockOffer branch applies). Not counted in `ebsStored` — that tallies
          // BlockOffer-discovered EBs; this is a store-consistency repair.
          if (store.block(txOffer.point()).isEmpty()
              && Arrays.equals(eb.computeEbHash(), txOffer.point().ebHash())) {
            store.putEb(txOffer.point(), eb);
          }
          int want = Math.min(eb.references().size(), 64);
          if (want > 0) {
            fetch.send(
                new DemoLeiosFetch.BlockTxsRequest(
                        txOffer.point(), DemoLeiosFetch.selectFirst(want))
                    .encode());
            if (DemoLeiosFetch.decode(fetch.receiveItem()) instanceof DemoLeiosFetch.BlockTxs txs) {
              for (int t = 0; t < txs.txs().size(); t++) {
                if (Arrays.equals(
                    Blake2b.hash256(txs.txs().get(t)), eb.references().get(t).txHash())) {
                  verifiedTxs++;
                }
              }
              store.putTxs(txOffer.point(), txs.txs());
              txBatches++;
            }
          }
        }
        case DemoLeiosNotify.Votes v -> {
          store.putVotes(v.votes());
          votes += v.votes().size();
        }
        case DemoLeiosNotify.Done ignored -> {
          return new Stats(ebs, txBatches, votes, verifiedTxs);
        }
        default -> {
          /* bare announcement — nothing to fetch */
        }
      }
    }
    return new Stats(ebs, txBatches, votes, verifiedTxs);
  }

  private static DemoLeiosFetch.Block fetchBlock(MuxChannel fetch, DemoPoint point) {
    fetch.send(new DemoLeiosFetch.BlockRequest(point).encode());
    DemoLeiosFetch reply = DemoLeiosFetch.decode(fetch.receiveItem());
    if (reply instanceof DemoLeiosFetch.Block block) {
      return block;
    }
    throw new IllegalStateException("expected a Block for " + point + " but got " + reply);
  }
}
