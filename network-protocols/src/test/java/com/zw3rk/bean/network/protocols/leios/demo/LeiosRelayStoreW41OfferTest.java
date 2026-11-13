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
import static com.zw3rk.bean.network.protocols.leios.demo.LeiosNotifyLoopback.W41_REQUEST_NEXT;
import static com.zw3rk.bean.network.protocols.leios.demo.LeiosNotifyLoopback.readHex;
import static com.zw3rk.bean.network.protocols.leios.demo.LeiosNotifyLoopback.sendHex;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.protocols.ProtocolViolationLog;
import com.zw3rk.bean.network.protocols.leios.LeiosResourceLimits.WireGeneration;
import java.io.IOException;
import java.io.InputStream;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * LF4 (w41 step 4): what {@link LeiosRelayStore} offers to an rc-2026w41 LeiosNotify subscriber.
 *
 * <p>The rule, ouroboros-consensus {@code 5cc95f4c} (rc-2026w41), {@code hLeiosNotifyServer},
 * {@code
 * ouroboros-consensus-diffusion/src/ouroboros-consensus-diffusion/Ouroboros/Consensus/Network/NodeToNode.hs:766-932}:
 * the per-peer queue records each point announced to the peer ({@code olnAnnounced}, {@code
 * :794-806}); an offer goes out only for a point announced on that connection, each part (body,
 * closure) at most once ({@code offer} and {@code recordOffer}, {@code :886-907}), and only while
 * {@code ebSlot >= immutableTip + LeiosMinOfferLead} ({@code leiosOfferRelayDecision}, {@code
 * ouroboros-consensus/src/ouroboros-consensus/LeiosDemoLogic.hs:2349-2359}; default 3600, {@code
 * :2380-2381}). The body offer states {@code encodeLeiosEbSize} of the EB ({@code
 * Ouroboros/Consensus/Leios/Types.hs:269-272}, carried by {@code AcquiredEb}, {@code
 * Storage/LeiosDB/Impl/SQLite/Insert.hs:203, 209}). A receiver disconnects a peer that breaks any
 * of it ({@code checkLeiosBlockOffer}, {@code LeiosDemoLogic.hs:2203-2234}). The w36 line ({@code
 * cbd10033}, what bean speaks today) has none of it, and its subscriber here is the oracle that
 * stays unchanged. The cardano-ledger trees the remediation pins ({@code a8202cd7f3}, {@code
 * cardano-ledger-conway-1.22.1.0}) carry no Leios mini-protocol.
 *
 * <p>The announcement is live w32 wire (magic 164, 2026-08-20): the announcing header of RB 51942,
 * slot 1,126,429, announcing EB {@code 659c6a28…56ce0} (see {@code
 * Regression_w32_leios_notify_announcement_is_an_rb_header}).
 */
final class LeiosRelayStoreW41OfferTest {

  private static final long SLOT = 1_126_429L;

  private static final byte[] EB_HASH =
      HEX.parseHex("659c6a286cffe25ad0a187ee606f413a2fd912e2815488315009b4a34d556ce0");

  private static final DemoPoint POINT = new DemoPoint(SLOT, EB_HASH);

  /** A fixed EB: two references, of 100 and 70,000 bytes. */
  private static final List<DemoLeiosFetch.TxRef> REFS =
      List.of(
          new DemoLeiosFetch.TxRef(filled(32, 0xA1), 100),
          new DemoLeiosFetch.TxRef(filled(32, 0xB2), 70_000));

  private static final DemoLeiosFetch.Block EB = new DemoLeiosFetch.Block(REFS);

  /**
   * {@code encodeLeiosEbSize} by hand: {@code cborIntBytesSize 2} = 1, then per reference 34 (a
   * 32-byte string with its 2-byte head) plus the size's head: 100 takes 2 bytes, 70,000 takes 5.
   */
  private static final long REFERENCE_LIST_SIZE = 1 + (34 + 2) + (34 + 5);

  /** What bean's W36 wire offers for the same EB: the closure's byte sum. */
  private static final long CLOSURE_BYTES = 100 + 70_000;

  private static final List<byte[]> TXS = List.of(new byte[100], new byte[70_000]);

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static DemoLeiosNotify.BlockAnnouncement announcement() throws IOException {
    try (InputStream in =
        LeiosRelayStoreW41OfferTest.class.getResourceAsStream(
            "/leios/notify-w32-announcement-rb51942.cbor")) {
      return assertInstanceOf(
          DemoLeiosNotify.BlockAnnouncement.class, DemoLeiosNotify.decode(in.readAllBytes()));
    }
  }

  private static DemoLeiosNotify.Votes votes(int seed) {
    byte[] rb = filled(32, seed);
    byte[] sig = filled(48, seed + 1);
    return new DemoLeiosNotify.Votes(List.of(new DemoLeiosNotify.Vote(rb, seed, sig)));
  }

  @Test
  @DisplayName("the fixed EB's reference-list size, by hand, is the length of its canonical bytes")
  void theReferenceListSizeHasTwoRoutes() {
    assertEquals(76, REFERENCE_LIST_SIZE);
    assertEquals(REFERENCE_LIST_SIZE, EB.ebBytes().length, "encodeLeiosEb's own byte length");
    assertEquals(REFERENCE_LIST_SIZE, LeiosOfferDiscipline.offeredSize(EB));
  }

  @Test
  @Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
  @DisplayName("(+) a new W41 subscriber is sent the announcement, then the offers (forge order)")
  void announcementThenOffersInTheForgeOrder() throws Exception {
    LeiosRelayStore store = new LeiosRelayStore();
    DemoLeiosNotifyServer.Source sub = store.notificationSource(WireGeneration.W41);
    // The producer deposits the EB and its closure before the announcing header exists.
    store.putEb(POINT, EB);
    store.putTxs(POINT, TXS);
    DemoLeiosNotify.BlockAnnouncement announcement = announcement();
    assertTrue(store.putAnnouncement(announcement));

    assertEquals(announcement, sub.next(), "the announcement comes first");
    DemoLeiosNotify.BlockOffer offer =
        assertInstanceOf(DemoLeiosNotify.BlockOffer.class, sub.next());
    assertEquals(POINT, offer.point());
    assertEquals(REFERENCE_LIST_SIZE, offer.ebSize(), "the reference-list size, not the closure's");
    assertEquals(new DemoLeiosNotify.BlockTxsOffer(POINT), sub.next());

    // The bytes, written from the upstream encoder (LeiosDemoOnlyTestNotify.hs:303-336 at
    // 5cc95f4c): [4, [eraIdx, #6.24(header)]] and [5, [slot, ebHash], word32 size].
    assertEquals(
        "8204" + HEX.formatHex(announcement.rbHeader()),
        HEX.formatHex(announcement.encode(WireGeneration.W41)));
    assertEquals(
        "8305" + "82" + "1a0011301d" + "5820" + HEX.formatHex(EB_HASH) + "184c",
        HEX.formatHex(offer.encode(WireGeneration.W41)));
  }

  @Test
  @Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
  @DisplayName("(+) announcement first, then each part offered as it arrives (relay order)")
  void announcementFirstThenEachPartAsItArrives() throws Exception {
    LeiosRelayStore store = new LeiosRelayStore();
    DemoLeiosNotifyServer.Source sub = store.notificationSource(WireGeneration.W41);
    DemoLeiosNotify.BlockAnnouncement announcement = announcement();
    store.putAnnouncement(announcement);
    store.putEb(POINT, EB);
    store.putTxs(POINT, TXS);

    assertEquals(announcement, sub.next());
    assertEquals(new DemoLeiosNotify.BlockOffer(POINT, REFERENCE_LIST_SIZE), sub.next());
    assertEquals(new DemoLeiosNotify.BlockTxsOffer(POINT), sub.next());
  }

  @Test
  @Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
  @DisplayName("(-) an EB never announced on the connection is not offered on it")
  void anUnannouncedEbIsNotOffered() throws Exception {
    LeiosRelayStore store = new LeiosRelayStore();
    DemoLeiosNotifyServer.Source sub = store.notificationSource(WireGeneration.W41);
    store.putEb(POINT, EB);
    store.putTxs(POINT, TXS);
    DemoLeiosNotify.Votes sentinel = votes(7);
    store.putVotes(sentinel.votes());

    assertEquals(sentinel, sub.next(), "both offers were held back: nothing announced them");
  }

  @Test
  @Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
  @DisplayName("(-) each part is offered at most once per connection")
  void eachPartAtMostOncePerConnection() throws Exception {
    LeiosRelayStore store = new LeiosRelayStore();
    DemoLeiosNotifyServer.Source w41 = store.notificationSource(WireGeneration.W41);
    DemoLeiosNotifyServer.Source w36 = store.notificationSource();
    DemoLeiosNotify.BlockAnnouncement announcement = announcement();
    store.putAnnouncement(announcement);
    store.putEb(POINT, EB);
    store.putTxs(POINT, TXS);
    store.putTxs(POINT, TXS); // a repeat deposit publishes a second closure offer
    assertFalse(store.putAnnouncement(announcement), "a point is announced once");
    DemoLeiosNotify.Votes sentinel = votes(9);
    store.putVotes(sentinel.votes());

    assertEquals(announcement, w41.next());
    assertEquals(new DemoLeiosNotify.BlockOffer(POINT, REFERENCE_LIST_SIZE), w41.next());
    assertEquals(new DemoLeiosNotify.BlockTxsOffer(POINT), w41.next());
    assertEquals(sentinel, w41.next(), "the second closure offer did not go out again");

    // (=) The W36 subscriber on the same store still gets both closure offers, as before.
    assertEquals(new DemoLeiosNotify.BlockOffer(POINT, CLOSURE_BYTES), w36.next());
    assertEquals(new DemoLeiosNotify.BlockTxsOffer(POINT), w36.next());
    assertEquals(new DemoLeiosNotify.BlockTxsOffer(POINT), w36.next());
    assertEquals(sentinel, w36.next());
  }

  @Test
  @Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
  @DisplayName("(-) no offer below the lead: ebSlot < immutable tip + LeiosMinOfferLead")
  void noOfferBelowTheLead() throws Exception {
    LeiosRelayStore store = new LeiosRelayStore();
    store.setOfferLead(() -> SLOT - 3_599, 3_600); // SLOT = tip + 3599, one short
    DemoLeiosNotifyServer.Source sub = store.notificationSource(WireGeneration.W41);
    DemoLeiosNotify.BlockAnnouncement announcement = announcement();
    store.putEb(POINT, EB);
    store.putTxs(POINT, TXS);
    store.putAnnouncement(announcement);
    DemoLeiosNotify.Votes sentinel = votes(11);
    store.putVotes(sentinel.votes());

    assertEquals(announcement, sub.next(), "the lead holds back offers, not announcements");
    assertEquals(sentinel, sub.next(), "neither part was offered");
  }

  @Test
  @Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
  @DisplayName("(+) an offer exactly at the lead goes out (ebSlot == immutable tip + lead)")
  void anOfferAtTheLeadGoesOut() throws Exception {
    LeiosRelayStore store = new LeiosRelayStore();
    store.setOfferLead(() -> SLOT - 3_600, 3_600);
    DemoLeiosNotifyServer.Source sub = store.notificationSource(WireGeneration.W41);
    DemoLeiosNotify.BlockAnnouncement announcement = announcement();
    store.putEb(POINT, EB);
    store.putAnnouncement(announcement);

    assertEquals(announcement, sub.next());
    assertEquals(new DemoLeiosNotify.BlockOffer(POINT, REFERENCE_LIST_SIZE), sub.next());
  }

  @Test
  @Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
  @DisplayName("W43-OPS-2: offers held by the lead are counted apart from offers sent")
  void heldAndSentOffersAreCounted() throws Exception {
    // Below the lead: both parts (body, closure) are held and none is sent.
    LeiosRelayStore held = new LeiosRelayStore();
    held.setOfferLead(() -> SLOT - 3_599, 3_600);
    DemoLeiosNotifyServer.Source heldSub = held.notificationSource(WireGeneration.W41);
    held.putEb(POINT, EB);
    held.putTxs(POINT, TXS);
    held.putAnnouncement(announcement());
    DemoLeiosNotify.Votes sentinel = votes(21);
    held.putVotes(sentinel.votes());
    heldSub.next(); // announcement
    assertEquals(sentinel, heldSub.next());
    assertEquals(2, held.offersHeldByLead(), "body and closure offers were held");
    assertEquals(0, held.offersSent());

    // At the lead: both parts go out and none is held.
    LeiosRelayStore sent = new LeiosRelayStore();
    sent.setOfferLead(() -> SLOT - 3_600, 3_600);
    DemoLeiosNotifyServer.Source sentSub = sent.notificationSource(WireGeneration.W41);
    sent.putEb(POINT, EB);
    sent.putTxs(POINT, TXS);
    sent.putAnnouncement(announcement());
    sentSub.next(); // announcement
    sentSub.next(); // body offer
    sentSub.next(); // closure offer
    assertEquals(2, sent.offersSent());
    assertEquals(0, sent.offersHeldByLead());
  }

  @Test
  @Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
  @DisplayName("(=) a W41 subscription is seeded with votes only; a W36 one as before")
  void aW41SeedIsVotesOnly() throws Exception {
    LeiosRelayStore store = new LeiosRelayStore();
    store.putEb(POINT, EB);
    store.putTxs(POINT, TXS);
    store.putAnnouncement(announcement());
    DemoLeiosNotify.Votes seeded = votes(13);
    store.putVotes(seeded.votes());

    DemoLeiosNotifyServer.Source w41 = store.notificationSource(WireGeneration.W41);
    DemoLeiosNotifyServer.Source w36 = store.notificationSource();
    DemoLeiosNotify.Votes later = votes(15);
    store.putVotes(later.votes());

    assertEquals(seeded, w41.next(), "the vote seed, and no offer of an EB not announced here");
    assertEquals(later, w41.next());

    assertEquals(new DemoLeiosNotify.BlockOffer(POINT, CLOSURE_BYTES), w36.next());
    assertEquals(new DemoLeiosNotify.BlockTxsOffer(POINT), w36.next());
    assertEquals(seeded, w36.next());
    assertEquals(later, w36.next(), "and never the announcement");
  }

  @Test
  @Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
  @DisplayName("(+) on the wire, a W41 subscriber's first two replies are [4, header] then [5, …]")
  void onTheWireTheAnnouncementPrecedesTheOffer() throws Exception {
    LeiosRelayStore store = new LeiosRelayStore();
    DemoLeiosNotify.BlockAnnouncement announcement = announcement();
    AtomicBoolean running = new AtomicBoolean(true);
    try (LeiosNotifyLoopback wire = new LeiosNotifyLoopback()) {
      DemoLeiosNotifyServer server =
          new DemoLeiosNotifyServer(
              wire.producer(),
              store.notificationSource(WireGeneration.W41),
              "peer-under-test",
              ProtocolViolationLog.counting(v -> {}),
              WireGeneration.W41);
      Thread served = Thread.ofVirtual().start(() -> server.serve(running::get));
      store.putEb(POINT, EB);
      store.putTxs(POINT, TXS);
      store.putAnnouncement(announcement);

      sendHex(wire.consumer(), W41_REQUEST_NEXT);
      assertEquals("8204" + HEX.formatHex(announcement.rbHeader()), readHex(wire.consumer()));
      sendHex(wire.consumer(), W41_REQUEST_NEXT);
      assertEquals(
          "8305" + "82" + "1a0011301d" + "5820" + HEX.formatHex(EB_HASH) + "184c",
          readHex(wire.consumer()));
      sendHex(wire.consumer(), W41_REQUEST_NEXT);
      assertEquals(
          "8206" + "82" + "1a0011301d" + "5820" + HEX.formatHex(EB_HASH), readHex(wire.consumer()));
      running.set(false);
      served.interrupt();
    }
  }
}
