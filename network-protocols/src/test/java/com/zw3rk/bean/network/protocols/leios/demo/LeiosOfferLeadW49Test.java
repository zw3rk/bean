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

import static com.zw3rk.bean.network.protocols.leios.demo.LeiosNotifyLoopback.HEX;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.protocols.leios.LeiosResourceLimits.WireGeneration;
import java.io.IOException;
import java.io.InputStream;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * rc-2026w49 has no offer lead. Its release notes say {@code LeiosMinOfferLead} "is ignored: this
 * node has no such limit" (ouroboros-leios {@code b7e5a9447}, {@code CHANGELOG.md:33}); the pinned
 * ouroboros-consensus {@code a65b396b} has no such setting, and its LeiosNotify server relays every
 * notification of its log ({@code
 * Ouroboros/Consensus/Network/NodeToNode/LeiosNotify.hs:191-223}).
 *
 * <p>Regression (w49devnet, run 20261204-194520): bean kept the w41 default of 3600 slots, so on a
 * fresh chain (immutable tip at Origin) it withheld the offer of every endorser block below slot
 * 3600. A peer fetches a body only after an offer, so none of bean's EBs could certify. W41/W42
 * keep the configured lead.
 */
final class LeiosOfferLeadW49Test {

  /** The first EB announced on the devnet run: slot 84, far below the 3600-slot lead. */
  private static final long DEVNET_EB_SLOT = 84L;

  @Test
  @DisplayName("(+) W49: the lead is 0 whatever is configured")
  void w49HasNoLead() {
    assertEquals(
        0L,
        LeiosOfferDiscipline.effectiveMinOfferLead(
            WireGeneration.W49, LeiosOfferDiscipline.DEFAULT_MIN_OFFER_LEAD));
    assertEquals(0L, LeiosOfferDiscipline.effectiveMinOfferLead(WireGeneration.W49, 30L));
    assertEquals(0L, LeiosOfferDiscipline.effectiveMinOfferLead(WireGeneration.W49, 0L));
  }

  @Test
  @DisplayName("(=) W41/W42 keep the configured lead (magic-164 W42 unchanged)")
  void earlierGenerationsKeepTheConfiguredLead() {
    for (WireGeneration g : List.of(WireGeneration.W41, WireGeneration.W42)) {
      assertEquals(
          LeiosOfferDiscipline.DEFAULT_MIN_OFFER_LEAD,
          LeiosOfferDiscipline.effectiveMinOfferLead(
              g, LeiosOfferDiscipline.DEFAULT_MIN_OFFER_LEAD),
          g.name());
      assertEquals(1_200L, LeiosOfferDiscipline.effectiveMinOfferLead(g, 1_200L), g.name());
    }
  }

  @Test
  @DisplayName("regression: a fresh-chain EB is offerable under W49, withheld under the w41 lead")
  void freshChainEbIsOfferableOnlyWithoutTheLead() {
    long w49 =
        LeiosOfferDiscipline.effectiveMinOfferLead(
            WireGeneration.W49, LeiosOfferDiscipline.DEFAULT_MIN_OFFER_LEAD);
    long w42 =
        LeiosOfferDiscipline.effectiveMinOfferLead(
            WireGeneration.W42, LeiosOfferDiscipline.DEFAULT_MIN_OFFER_LEAD);
    assertTrue(LeiosOfferDiscipline.mayOffer(DEVNET_EB_SLOT, -1L, w49), "Origin tip, W49");
    assertFalse(LeiosOfferDiscipline.mayOffer(DEVNET_EB_SLOT, -1L, w42), "Origin tip, W42 lead");
  }

  @Test
  @Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
  @DisplayName("(+) a W49 subscriber is offered an EB just above the immutable tip")
  void w49SubscriberIsOfferedJustAboveTheImmutableTip() throws Exception {
    LeiosRelayStore store = storeWithLead(WireGeneration.W49);
    DemoLeiosNotifyServer.Source sub = store.notificationSource(WireGeneration.W49);
    DemoLeiosNotify.BlockAnnouncement announcement = deposit(store);

    assertEquals(announcement, sub.next(), "the announcement comes first");
    DemoLeiosNotify.BlockOffer offer =
        assertInstanceOf(DemoLeiosNotify.BlockOffer.class, sub.next());
    assertEquals(POINT, offer.point());
    assertEquals(new DemoLeiosNotify.BlockTxsOffer(POINT), sub.next());
    assertEquals(2, store.offersSent());
    assertEquals(0, store.offersHeldByLead());
  }

  @Test
  @Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
  @DisplayName("(-) the same EB on a W42 link is still held by the configured lead")
  void w42SubscriberIsStillHeldByTheLead() throws Exception {
    LeiosRelayStore store = storeWithLead(WireGeneration.W42);
    DemoLeiosNotifyServer.Source sub = store.notificationSource(WireGeneration.W42);
    DemoLeiosNotify.BlockAnnouncement announcement = deposit(store);
    DemoLeiosNotify.Votes sentinel =
        new DemoLeiosNotify.Votes(
            List.of(new DemoLeiosNotify.Vote(new byte[32], 7, new byte[48])));
    store.putVotes(sentinel.votes());

    assertEquals(announcement, sub.next());
    assertEquals(sentinel, sub.next(), "neither part was offered");
    assertEquals(2, store.offersHeldByLead());
    assertEquals(0, store.offersSent());
  }

  /**
   * A store whose lead is set as ProductionStage sets it: the default lead through {@link
   * LeiosOfferDiscipline#effectiveMinOfferLead}, and an immutable tip {@code DEVNET_EB_SLOT} slots
   * below the EB, as on the devnet's young chain.
   */
  private static LeiosRelayStore storeWithLead(WireGeneration generation) {
    LeiosRelayStore store = new LeiosRelayStore();
    store.setOfferLead(
        () -> SLOT - DEVNET_EB_SLOT,
        LeiosOfferDiscipline.effectiveMinOfferLead(
            generation, LeiosOfferDiscipline.DEFAULT_MIN_OFFER_LEAD));
    return store;
  }

  private static DemoLeiosNotify.BlockAnnouncement deposit(LeiosRelayStore store)
      throws IOException {
    store.putEb(
        POINT, new DemoLeiosFetch.Block(List.of(new DemoLeiosFetch.TxRef(new byte[32], 100))));
    store.putTxs(POINT, List.of(new byte[100]));
    DemoLeiosNotify.BlockAnnouncement announcement = announcement();
    assertTrue(store.putAnnouncement(announcement));
    return announcement;
  }

  // The live w32 announcement fixture (RB 51942) of LeiosRelayStoreW41OfferTest: its slot is
  // the announced EB's, so this point is what the store pairs it with.
  private static final long SLOT = 1_126_429L;

  private static final byte[] EB_HASH =
      HEX.parseHex("659c6a286cffe25ad0a187ee606f413a2fd912e2815488315009b4a34d556ce0");

  private static final DemoPoint POINT = new DemoPoint(SLOT, EB_HASH);

  private static DemoLeiosNotify.BlockAnnouncement announcement() throws IOException {
    try (InputStream in =
        LeiosOfferLeadW49Test.class.getResourceAsStream(
            "/leios/notify-w32-announcement-rb51942.cbor")) {
      return assertInstanceOf(
          DemoLeiosNotify.BlockAnnouncement.class, DemoLeiosNotify.decode(in.readAllBytes()));
    }
  }
}
