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
import static com.zw3rk.bean.network.protocols.leios.demo.LeiosNotifyLoopback.readHex;
import static com.zw3rk.bean.network.protocols.leios.demo.LeiosNotifyLoopback.sendHex;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.protocols.ProtocolException;
import com.zw3rk.bean.network.protocols.leios.LeiosResourceLimits.WireGeneration;
import java.io.IOException;
import java.io.InputStream;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * LF4 (w41 step 4): the <b>receiving</b> side of the rc-2026w41 offer discipline, one test per rule
 * with its valid neighbour.
 *
 * <p>The rule, ouroboros-consensus {@code 5cc95f4c} (rc-2026w41), {@code
 * ouroboros-consensus/src/ouroboros-consensus/LeiosDemoLogic.hs}: {@code checkLeiosBlockOffer}
 * ({@code :2203-2234}) refuses, in this order, (1) an offer below the slot the peer's state is
 * pruned to ({@code ExnLeiosOfferTooOld}), (2) a body offered already on this connection ({@code
 * ExnLeiosRepeatedOffer}), (3) a size of 0 or above {@code maxLeiosEbBytesSize} = 600,000 ({@code
 * ExnLeiosBlockOfferTooBig}; {@code LeiosDemoOnlyTestFetch.hs:217-218}), (4) a point this peer did
 * not announce on this connection, same slot and same EB hash ({@code
 * ExnLeiosBlockOfferWithoutAnnouncement}; {@code announcedIt}, {@code :2240-2244}); {@code
 * checkLeiosClosureOffer} ({@code :2252-2272}) applies 1, 2 and 4. The state is pruned to the
 * immutable tip before each check ({@code
 * ouroboros-consensus-diffusion/.../Ouroboros/Consensus/Network/NodeToNode.hs:629-641}; {@code
 * pruneLeiosNotifyPeerStateToImmTip}, {@code LeiosDemoLogic.hs:2162-2182}). Upstream disconnects;
 * bean ends the Leios mini-protocol. The w36 line ({@code cbd10033}) checks none of this. The
 * cardano-ledger trees the remediation pins ({@code a8202cd7f3}, {@code
 * cardano-ledger-conway-1.22.1.0}) carry no Leios mini-protocol.
 */
final class LeiosOfferDisciplineReceiverTest {

  /** The live w32 announcement of RB 51942: slot 1,126,429, EB {@code 659c6a28…56ce0}. */
  private static final long SLOT = 1_126_429L;

  private static final byte[] EB_HASH =
      HEX.parseHex("659c6a286cffe25ad0a187ee606f413a2fd912e2815488315009b4a34d556ce0");

  private static final DemoPoint POINT = new DemoPoint(SLOT, EB_HASH);

  private static final LeiosClosureSource PEER = new LeiosClosureSource("peer.example", 3001, 164);

  private static DemoLeiosNotify.BlockAnnouncement announcement() throws IOException {
    try (InputStream in =
        LeiosOfferDisciplineReceiverTest.class.getResourceAsStream(
            "/leios/notify-w32-announcement-rb51942.cbor")) {
      return assertInstanceOf(
          DemoLeiosNotify.BlockAnnouncement.class, DemoLeiosNotify.decode(in.readAllBytes()));
    }
  }

  private static LeiosOfferDiscipline.Receiver announced() throws IOException {
    LeiosOfferDiscipline.Receiver receiver =
        new LeiosOfferDiscipline.Receiver(LeiosOfferDiscipline.ORIGIN);
    receiver.accept(announcement());
    return receiver;
  }

  @Test
  @DisplayName("the announced point is the header's slot and its leios_announcement's EB hash")
  void theAnnouncedPointIsHeaderSlotAndEbHash() throws IOException {
    assertEquals(POINT, LeiosOfferDiscipline.announcedPoint(announcement()).orElseThrow());
    // A pre-w32 pair carries no header, so no slot: it announces no point.
    DemoLeiosNotify.BlockAnnouncement pair =
        new DemoLeiosNotify.BlockAnnouncement(new DemoLeiosNotify.Announcement(EB_HASH, 76));
    assertTrue(LeiosOfferDiscipline.announcedPoint(pair).isEmpty());
  }

  // ---- rule 1: too old ----------------------------------------------------------------------

  @Test
  @DisplayName("(-) rule 1: an offer below the immutable tip is refused (ExnLeiosOfferTooOld)")
  void rule1OfferBelowTheImmutableTip() throws IOException {
    AtomicLong tip = new AtomicLong(0);
    LeiosOfferDiscipline.Receiver receiver = new LeiosOfferDiscipline.Receiver(tip::get);
    receiver.accept(announcement());
    tip.set(SLOT + 1);
    ProtocolException body =
        assertThrows(ProtocolException.class, () -> receiver.checkBlockOffer(POINT, 76));
    assertTrue(body.getMessage().contains("ExnLeiosOfferTooOld"), body.getMessage());
    ProtocolException closure =
        assertThrows(ProtocolException.class, () -> receiver.checkClosureOffer(POINT));
    assertTrue(closure.getMessage().contains("ExnLeiosOfferTooOld"), closure.getMessage());
  }

  @Test
  @DisplayName("(+) rule 1: an offer AT the immutable tip slot is not too old (strict <)")
  void rule1OfferAtTheImmutableTip() throws IOException {
    AtomicLong tip = new AtomicLong(0);
    LeiosOfferDiscipline.Receiver receiver = new LeiosOfferDiscipline.Receiver(tip::get);
    receiver.accept(announcement());
    tip.set(SLOT);
    assertDoesNotThrow(() -> receiver.checkBlockOffer(POINT, 76));
    assertDoesNotThrow(() -> receiver.checkClosureOffer(POINT));
  }

  // ---- rule 2: repeated ---------------------------------------------------------------------

  @Test
  @DisplayName("(-) rule 2: a second body or closure offer is refused (ExnLeiosRepeatedOffer)")
  void rule2RepeatedOffer() throws IOException {
    LeiosOfferDiscipline.Receiver receiver = announced();
    receiver.checkBlockOffer(POINT, 76);
    receiver.checkClosureOffer(POINT);
    ProtocolException body =
        assertThrows(ProtocolException.class, () -> receiver.checkBlockOffer(POINT, 76));
    assertTrue(body.getMessage().contains("ExnLeiosRepeatedOffer"), body.getMessage());
    ProtocolException closure =
        assertThrows(ProtocolException.class, () -> receiver.checkClosureOffer(POINT));
    assertTrue(closure.getMessage().contains("ExnLeiosRepeatedOffer"), closure.getMessage());
  }

  @Test
  @DisplayName("(+) rule 2: body and closure are independent, in either order")
  void rule2BodyAndClosureAreIndependent() throws IOException {
    LeiosOfferDiscipline.Receiver closureFirst = announced();
    assertDoesNotThrow(() -> closureFirst.checkClosureOffer(POINT));
    assertDoesNotThrow(() -> closureFirst.checkBlockOffer(POINT, 76));
    LeiosOfferDiscipline.Receiver alone = announced();
    assertDoesNotThrow(() -> alone.checkClosureOffer(POINT));
  }

  // ---- rule 3: size -------------------------------------------------------------------------

  @Test
  @DisplayName("(-) rule 3: a body offer of 0 or above 600,000 bytes is refused (TooBig)")
  void rule3SizeOutsideOneTo600000() throws IOException {
    for (long size : new long[] {0, 600_001, -1}) {
      LeiosOfferDiscipline.Receiver receiver = announced();
      ProtocolException e =
          assertThrows(ProtocolException.class, () -> receiver.checkBlockOffer(POINT, size));
      assertTrue(e.getMessage().contains("ExnLeiosBlockOfferTooBig"), e.getMessage());
    }
  }

  @Test
  @DisplayName("(+) rule 3: 1 and 600,000 bytes are accepted; the size is otherwise free")
  void rule3SizeBounds() throws IOException {
    for (long size : new long[] {1, 600_000, 70_100}) {
      LeiosOfferDiscipline.Receiver receiver = announced();
      assertDoesNotThrow(() -> receiver.checkBlockOffer(POINT, size));
    }
  }

  // ---- rule 4: announced on this connection -------------------------------------------------

  @Test
  @DisplayName("(-) rule 4: an offer of an EB this peer did not announce is refused")
  void rule4OfferWithoutAnnouncement() throws IOException {
    LeiosOfferDiscipline.Receiver none =
        new LeiosOfferDiscipline.Receiver(LeiosOfferDiscipline.ORIGIN);
    ProtocolException body =
        assertThrows(ProtocolException.class, () -> none.checkBlockOffer(POINT, 76));
    assertTrue(
        body.getMessage().contains("ExnLeiosBlockOfferWithoutAnnouncement"), body.getMessage());
    ProtocolException closure =
        assertThrows(ProtocolException.class, () -> none.checkClosureOffer(POINT));
    assertTrue(
        closure.getMessage().contains("ExnLeiosClosureOfferWithoutAnnouncement"),
        closure.getMessage());

    // The same EB hash at another slot, or another EB at the announced slot, is not announced.
    LeiosOfferDiscipline.Receiver receiver = announced();
    assertThrows(
        ProtocolException.class,
        () -> receiver.checkBlockOffer(new DemoPoint(SLOT + 1, EB_HASH), 76));
    byte[] other = EB_HASH.clone();
    other[0] ^= 1;
    assertThrows(
        ProtocolException.class, () -> receiver.checkClosureOffer(new DemoPoint(SLOT, other)));
  }

  @Test
  @DisplayName("(+) rule 4: an offer of the announced point is accepted")
  void rule4AnnouncedOffer() throws IOException {
    LeiosOfferDiscipline.Receiver receiver = announced();
    assertDoesNotThrow(() -> receiver.checkBlockOffer(POINT, 76));
    assertDoesNotThrow(() -> receiver.checkClosureOffer(POINT));
  }

  @Test
  @DisplayName("(-) the checks run in upstream's order: too old before unannounced")
  void tooOldIsCheckedBeforeTheAnnouncement() {
    LeiosOfferDiscipline.Receiver receiver = new LeiosOfferDiscipline.Receiver(() -> SLOT + 1);
    ProtocolException e =
        assertThrows(ProtocolException.class, () -> receiver.checkBlockOffer(POINT, 0));
    assertTrue(e.getMessage().contains("ExnLeiosOfferTooOld"), e.getMessage());
  }

  // ---- the send-side lead -------------------------------------------------------------------

  @Test
  @DisplayName("mayOffer: ebSlot >= tip + lead, Origin as slot 0, no overflow on a huge lead")
  void mayOfferBoundaries() {
    assertTrue(LeiosOfferDiscipline.mayOffer(3_600, 0, 3_600));
    assertFalse(LeiosOfferDiscipline.mayOffer(3_599, 0, 3_600));
    assertTrue(LeiosOfferDiscipline.mayOffer(3_599, -1, 3_599), "a negative tip is Origin");
    assertFalse(LeiosOfferDiscipline.mayOffer(10, 11, 0), "below the tip, even with no lead");
    assertTrue(LeiosOfferDiscipline.mayOffer(10, 10, 0));
    assertFalse(LeiosOfferDiscipline.mayOffer(Long.MAX_VALUE, 1, Long.MAX_VALUE));
  }

  // ---- the consumer loops -------------------------------------------------------------------

  @Test
  @DisplayName("(-) LeiosNotifyConsumer.reply under W41 refuses an unannounced offer; W36 reads it")
  void consumerReplyHoldsTheOfferToTheRules() {
    byte[] w41Offer = new DemoLeiosNotify.BlockOffer(POINT, 76).encode(WireGeneration.W41);
    LeiosOfferDiscipline.Receiver w41 =
        new LeiosOfferDiscipline.Receiver(LeiosOfferDiscipline.ORIGIN);
    assertThrows(
        ProtocolException.class,
        () -> LeiosNotifyConsumer.reply(w41Offer, WireGeneration.W41, w41));

    byte[] w36Offer = new DemoLeiosNotify.BlockOffer(POINT, 70_100).encode();
    LeiosOfferDiscipline.Receiver w36 =
        new LeiosOfferDiscipline.Receiver(LeiosOfferDiscipline.ORIGIN);
    assertEquals(
        new DemoLeiosNotify.BlockOffer(POINT, 70_100),
        LeiosNotifyConsumer.reply(w36Offer, WireGeneration.W36, w36),
        "the w36 line has no offer discipline");
  }

  @Test
  @Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
  @DisplayName("(-) the offer intake under W41 ends on an unannounced offer before the book")
  void intakeRefusesAnUnannouncedOffer() throws Exception {
    try (LeiosNotifyLoopback wire = new LeiosNotifyLoopback()) {
      Thread.ofVirtual()
          .start(
              () -> {
                readHex(wire.producer());
                sendHex(
                    wire.producer(),
                    HEX.formatHex(
                        new DemoLeiosNotify.BlockOffer(POINT, 76).encode(WireGeneration.W41)));
              });
      LeiosOfferBook book = new LeiosOfferBook();
      assertThrows(
          ProtocolException.class,
          () ->
              LeiosOfferIntake.drain(
                  wire.consumer(),
                  PEER,
                  new LeiosRelayStore(),
                  book,
                  LeiosVoteDedupGate.DISABLED,
                  4,
                  null,
                  LeiosVoteTrace.Hop.OFF,
                  WireGeneration.W41));
      assertTrue(book.bodyOfferers(POINT).isEmpty(), "the refused offer reached no book");
    }
  }

  @Test
  @Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
  @DisplayName("(+) the offer intake under W41 records an offer that follows its announcement")
  void intakeRecordsAnAnnouncedOffer() throws Exception {
    DemoLeiosNotify.BlockAnnouncement announcement = announcement();
    try (LeiosNotifyLoopback wire = new LeiosNotifyLoopback()) {
      Thread.ofVirtual()
          .start(
              () -> {
                readHex(wire.producer());
                sendHex(wire.producer(), HEX.formatHex(announcement.encode(WireGeneration.W41)));
                readHex(wire.producer());
                sendHex(
                    wire.producer(),
                    HEX.formatHex(
                        new DemoLeiosNotify.BlockOffer(POINT, 76).encode(WireGeneration.W41)));
              });
      LeiosOfferBook book = new LeiosOfferBook();
      LeiosOfferIntake.Stats stats =
          LeiosOfferIntake.drain(
              wire.consumer(),
              PEER,
              new LeiosRelayStore(),
              book,
              LeiosVoteDedupGate.DISABLED,
              2,
              null,
              LeiosVoteTrace.Hop.OFF,
              WireGeneration.W41);
      assertEquals(new LeiosOfferIntake.Stats(1, 0, 0, 1), stats);
      assertFalse(book.bodyOfferers(POINT).isEmpty());
    }
  }
}
