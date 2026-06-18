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
package com.zw3rk.bean.network.protocols.leios;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.mux.MuxChannel;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosFetch;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosFetchServer;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosNotify;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosNotifyServer;
import com.zw3rk.bean.network.protocols.leios.demo.DemoPoint;
import com.zw3rk.bean.network.protocols.leios.demo.LeiosEbFollower;
import com.zw3rk.bean.network.protocols.leios.demo.LeiosRelayStore;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The full <b>relay pipeline</b> over loopback: an upstream node A serves an EB; bean B
 * <b>follows</b> A into its own {@link LeiosRelayStore} (verifying the EB + tx hashes) and then
 * <b>serves</b> that store to a downstream node C. C learns the EB from B's offer and fetches it —
 * and it is <b>byte-exact across both hops</b> (C's recomputed EB hash equals the point A minted it
 * with). This is bean acting as a genuine store-and-forward Leios relay (follow → store → serve),
 * the realisation that the per-component loopback + live tests compose into.
 */
final class LeiosRelayChainLoopbackTest {

  @Test
  @Timeout(45)
  void beanFollowsUpstreamThenServesDownstream() throws Exception {
    // Upstream A's EB + tx bodies. The EB references each tx by tx_hash = Blake2b256(tx body) —
    // IOG's full-tx-hash convention — so the follower's verify-as-you-go check passes.
    byte[] tx0 = {1, 2, 3};
    byte[] tx1 = {4, 5};
    DemoLeiosFetch.Block eb =
        new DemoLeiosFetch.Block(
            List.of(
                new DemoLeiosFetch.TxRef(
                    com.zw3rk.bean.crypto.Blake2b.hash256(tx0), tx0.length),
                new DemoLeiosFetch.TxRef(
                    com.zw3rk.bean.crypto.Blake2b.hash256(tx1), tx1.length)));
    DemoPoint point = new DemoPoint(99, eb.computeEbHash());
    LeiosRelayStore upstream = new LeiosRelayStore();
    upstream.putEb(point, eb);
    upstream.putTxs(point, List.of(tx0, tx1));
    upstream.putVotes(List.of(new DemoLeiosNotify.Vote(99, point.ebHash(), 3, new byte[48])));

    LeiosRelayStore relay = new LeiosRelayStore(); // bean B's store, populated by following A
    AtomicBoolean running = new AtomicBoolean(true);

    try (LoopbackMuxes ab = new LoopbackMuxes();
        LoopbackMuxes bc = new LoopbackMuxes()) {
      // ---- A serves its store to B ----
      serve(ab, upstream, running);

      // ---- B follows A into its own store (verify-as-you-go) ----
      LeiosEbFollower.Stats stats =
          LeiosEbFollower.followInto(
              ab.client.channel(DemoLeiosNotify.MINI_PROTOCOL_ID),
              ab.client.channel(DemoLeiosFetch.MINI_PROTOCOL_ID),
              relay,
              2); // B's subscription is seeded with A's held EB: BlockOffer + BlockTxsOffer
      assertEquals(1, stats.ebsStored(), "B stored the EB it followed");
      assertEquals(2, stats.verifiedTxs(), "B hash-verified both EB txs");
      assertTrue(relay.block(point).isPresent(), "the EB is now in B's store");

      // ---- B serves its store to C ----
      serve(bc, relay, running);

      // ---- C learns the EB from B's offer and fetches it ----
      MuxChannel notifyC = bc.client.channel(DemoLeiosNotify.MINI_PROTOCOL_ID);
      notifyC.send(new DemoLeiosNotify.RequestNext().encode());
      DemoLeiosNotify.BlockOffer offer =
          assertInstanceOf(
              DemoLeiosNotify.BlockOffer.class, DemoLeiosNotify.decode(notifyC.receiveItem()));

      MuxChannel fetchC = bc.client.channel(DemoLeiosFetch.MINI_PROTOCOL_ID);
      fetchC.send(new DemoLeiosFetch.BlockRequest(offer.point()).encode());
      DemoLeiosFetch.Block got =
          assertInstanceOf(DemoLeiosFetch.Block.class, DemoLeiosFetch.decode(fetchC.receiveItem()));

      // Byte-exact across A → B → C.
      assertArrayEquals(
          point.ebHash(), got.computeEbHash(), "EB hash preserved across both relay hops");
      assertEquals(eb.references().size(), got.references().size());
    } finally {
      running.set(false);
    }
  }

  /** Run the LeiosNotify + LeiosFetch responders for {@code store} on {@code muxes.server}. */
  private static void serve(LoopbackMuxes muxes, LeiosRelayStore store, AtomicBoolean running) {
    MuxChannel fetchResponder = muxes.server.responderChannel(DemoLeiosFetch.MINI_PROTOCOL_ID);
    MuxChannel notifyResponder = muxes.server.responderChannel(DemoLeiosNotify.MINI_PROTOCOL_ID);
    Thread.ofVirtual()
        .start(() -> new DemoLeiosFetchServer(fetchResponder, store).serve(running::get));
    Thread.ofVirtual()
        .start(
            () ->
                new DemoLeiosNotifyServer(notifyResponder, store.notificationSource())
                    .serve(running::get));
  }
}
