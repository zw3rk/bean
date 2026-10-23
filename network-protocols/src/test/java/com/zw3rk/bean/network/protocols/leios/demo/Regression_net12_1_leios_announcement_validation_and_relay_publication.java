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
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.network.mux.MuxChannel;
import com.zw3rk.bean.network.mux.MuxException;
import com.zw3rk.bean.network.protocols.ProtocolException;
import com.zw3rk.bean.network.protocols.leios.LeiosResourceLimits.WireGeneration;
import java.io.IOException;
import java.io.InputStream;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.function.LongUnaryOperator;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * NET12-1: a W41/W42 {@code BlockAnnouncement} is held to an announcement-validity predicate before
 * it is recorded, and an accepted announcement is published to {@link LeiosRelayStore} so
 * downstream W41/W42 subscribers receive the announcement prerequisite for subsequent body/closure
 * offers.
 */
final class Regression_net12_1_leios_announcement_validation_and_relay_publication {

  private static final long SLOT = 1_126_429L;

  private static final byte[] FIXTURE_EB_HASH =
      HEX.parseHex("659c6a286cffe25ad0a187ee606f413a2fd912e2815488315009b4a34d556ce0");

  private static final byte[] TX_A = filled(100, 0x11);
  private static final byte[] TX_B = filled(300, 0x22);

  private static final List<DemoLeiosFetch.TxRef> REFS =
      List.of(
          new DemoLeiosFetch.TxRef(Blake2b.hash256(TX_A), TX_A.length),
          new DemoLeiosFetch.TxRef(Blake2b.hash256(TX_B), TX_B.length));

  private static final DemoLeiosFetch.Block EB = new DemoLeiosFetch.Block(REFS);

  private static final DemoPoint POINT = new DemoPoint(SLOT, EB.computeEbHash());

  private static final long EB_SIZE = DemoLeiosFetch.announcedEbSize(REFS);

  private static final long CLOSURE = 400;

  private static final long REPLY_TIMEOUT_NANOS = TimeUnit.SECONDS.toNanos(3);

  private static final LeiosClosureSource PEER = new LeiosClosureSource("peer.example", 3001, 164);

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /** The live w32 announcement of RB 51942, announcing {@code ebHash} instead of its own EB. */
  private static DemoLeiosNotify.BlockAnnouncement announcing(byte[] ebHash) throws IOException {
    DemoLeiosNotify.BlockAnnouncement live;
    try (InputStream in =
        Regression_net12_1_leios_announcement_validation_and_relay_publication.class
            .getResourceAsStream("/leios/notify-w32-announcement-rb51942.cbor")) {
      live =
          assertInstanceOf(
              DemoLeiosNotify.BlockAnnouncement.class, DemoLeiosNotify.decode(in.readAllBytes()));
    }
    byte[] header = live.rbHeader().clone();
    int at = indexOf(header, FIXTURE_EB_HASH);
    assertTrue(at >= 0 && indexOf(header, FIXTURE_EB_HASH, at + 1) < 0, "one EB hash to replace");
    System.arraycopy(ebHash, 0, header, at, ebHash.length);
    DemoLeiosNotify.BlockAnnouncement patched =
        new DemoLeiosNotify.BlockAnnouncement(
            new DemoLeiosNotify.Announcement(ebHash, live.announcement().ebSize()), header);
    assertEquals(
        new DemoPoint(SLOT, ebHash), LeiosOfferDiscipline.announcedPoint(patched).orElseThrow());
    return patched;
  }

  private static int indexOf(byte[] haystack, byte[] needle) {
    return indexOf(haystack, needle, 0);
  }

  private static int indexOf(byte[] haystack, byte[] needle, int from) {
    for (int i = from; i + needle.length <= haystack.length; i++) {
      if (Arrays.equals(haystack, i, i + needle.length, needle, 0, needle.length)) {
        return i;
      }
    }
    return -1;
  }

  /** What the scripted peer saw and did; read after the follower returns or throws. */
  private static final class ScriptedPeer {
    final List<Throwable> unexpected = new CopyOnWriteArrayList<>();
    Thread thread;

    void join() throws InterruptedException {
      thread.join(TimeUnit.SECONDS.toMillis(20));
      assertEquals(List.of(), unexpected);
    }
  }

  /** A W41 peer that announces {@link #POINT}, offers its body, and serves body and closure. */
  private static ScriptedPeer w41Peer(LeiosNotifyLoopback wire) {
    ScriptedPeer peer = new ScriptedPeer();
    MuxChannel notify = wire.producer();
    MuxChannel fetch = wire.server.responderChannel(DemoLeiosFetch.MINI_PROTOCOL_ID);
    peer.thread =
        Thread.ofVirtual()
            .start(
                () -> {
                  try {
                    assertEquals(W41_REQUEST_NEXT, readHex(notify));
                    notify.send(announcing(POINT.ebHash()).encode(WireGeneration.W41));
                    assertEquals(W41_REQUEST_NEXT, readHex(notify));
                    notify.send(
                        new DemoLeiosNotify.BlockOffer(POINT, EB_SIZE).encode(WireGeneration.W41));
                    while (true) {
                      byte[] item;
                      try {
                        item = fetch.receiveItem(TimeUnit.SECONDS.toNanos(5));
                      } catch (MuxException quiet) {
                        return; // the follower asks for nothing more
                      }
                      switch (DemoLeiosFetch.decode(item, WireGeneration.W41)) {
                        case DemoLeiosFetch.BlockRequest r -> {
                          assertEquals(POINT, r.point());
                          fetch.send(EB.encode(WireGeneration.W41));
                        }
                        case DemoLeiosFetch.BlockTxsRequest r -> {
                          assertEquals(POINT, r.point());
                          List<Integer> idx = DemoLeiosFetch.selectedIndices(r.bitmaps());
                          List<byte[]> txs = idx.stream().map(i -> i == 0 ? TX_A : TX_B).toList();
                          fetch.send(
                              new DemoLeiosFetch.BlockTxs(POINT, r.bitmaps(), txs)
                                  .encode(WireGeneration.W41));
                        }
                        default ->
                            throw new AssertionError(
                                "unexpected fetch message " + HEX.formatHex(item));
                      }
                    }
                  } catch (Throwable t) {
                    peer.unexpected.add(t);
                  }
                });
    return peer;
  }

  private static LeiosEbFollower.Stats followW41(
      LeiosNotifyLoopback wire, LeiosRelayStore store, LongUnaryOperator maxEbTxsSizeAt) {
    return LeiosEbFollower.followInto(
        wire.consumer(),
        wire.client.channel(DemoLeiosFetch.MINI_PROTOCOL_ID),
        store,
        2,
        REPLY_TIMEOUT_NANOS,
        null,
        null,
        LeiosVoteDedupGate.DISABLED,
        LeiosVoteTrace.Hop.OFF,
        WireGeneration.W41,
        new LeiosOfferDiscipline.Receiver(LeiosOfferDiscipline.ORIGIN),
        maxEbTxsSizeAt);
  }

  @Test
  @DisplayName(
      "(-) a Receiver with a rejecting validator refuses the announcement before recording")
  void rejectedAnnouncementIsRefusedBeforeItIsRecorded() throws IOException {
    DemoLeiosNotify.BlockAnnouncement announcement = announcing(FIXTURE_EB_HASH);
    DemoPoint announced = LeiosOfferDiscipline.announcedPoint(announcement).orElseThrow();
    LeiosOfferDiscipline.Receiver receiver =
        new LeiosOfferDiscipline.Receiver(LeiosOfferDiscipline.ORIGIN, a -> false);
    ProtocolException refused =
        assertThrows(ProtocolException.class, () -> receiver.accept(announcement));
    assertTrue(refused.getMessage().contains("ExnLeiosInvalidAnnouncement"), refused.getMessage());
    ProtocolException unannounced =
        assertThrows(ProtocolException.class, () -> receiver.checkBlockOffer(announced, EB_SIZE));
    assertTrue(
        unannounced.getMessage().contains("ExnLeiosBlockOfferWithoutAnnouncement"),
        unannounced.getMessage());
  }

  @Test
  @DisplayName("(+) a Receiver with an accepting validator records the announcement")
  void acceptedAnnouncementIsRecorded() throws IOException {
    DemoLeiosNotify.BlockAnnouncement announcement = announcing(FIXTURE_EB_HASH);
    DemoPoint announced = LeiosOfferDiscipline.announcedPoint(announcement).orElseThrow();
    LeiosOfferDiscipline.Receiver receiver =
        new LeiosOfferDiscipline.Receiver(LeiosOfferDiscipline.ORIGIN, a -> true);
    assertDoesNotThrow(() -> receiver.accept(announcement));
    assertDoesNotThrow(() -> receiver.checkBlockOffer(announced, 76));

    // The 1-arg constructor keeps passing a -> true: pre-w32 headerless pairs still pass through.
    LeiosOfferDiscipline.Receiver legacy =
        new LeiosOfferDiscipline.Receiver(LeiosOfferDiscipline.ORIGIN);
    DemoLeiosNotify.BlockAnnouncement pair =
        new DemoLeiosNotify.BlockAnnouncement(
            new DemoLeiosNotify.Announcement(FIXTURE_EB_HASH, 76));
    assertDoesNotThrow(() -> legacy.accept(pair));
  }

  @Test
  @Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
  @DisplayName("(-) followInto publishes the accepted announcement to the relay store")
  void followIntoPublishesTheAnnouncementToTheRelayStore() throws Exception {
    try (LeiosNotifyLoopback wire = new LeiosNotifyLoopback()) {
      ScriptedPeer peer = w41Peer(wire);
      LeiosRelayStore store = new LeiosRelayStore();
      LeiosEbFollower.Stats stats = followW41(wire, store, slot -> CLOSURE);
      assertEquals(1, stats.ebsStored());
      assertTrue(store.block(POINT).isPresent());
      assertTrue(store.hasTxs(POINT));
      assertFalse(
          store.putAnnouncement(announcing(POINT.ebHash())),
          "the announcement was already published by followInto");
      peer.join();
    }
  }

  @Test
  @Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
  @DisplayName("(+) a downstream W41 subscriber receives the announcement, then the offer")
  void downstreamSubscriberReceivesTheAnnouncementThenTheOffer() throws Exception {
    try (LeiosNotifyLoopback wire = new LeiosNotifyLoopback()) {
      ScriptedPeer peer = w41Peer(wire);
      LeiosRelayStore store = new LeiosRelayStore();
      DemoLeiosNotifyServer.Source sub = store.notificationSource(WireGeneration.W41);
      followW41(wire, store, slot -> CLOSURE);
      assertEquals(announcing(POINT.ebHash()), sub.next(), "the announcement comes first");
      DemoLeiosNotify.BlockOffer offer =
          assertInstanceOf(DemoLeiosNotify.BlockOffer.class, sub.next());
      assertEquals(POINT, offer.point());
      peer.join();
    }
  }

  @Test
  @Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
  @DisplayName("(+) the offer intake publishes the announcement to the relay store")
  void offerIntakePublishesTheAnnouncement() throws Exception {
    DemoLeiosNotify.BlockAnnouncement announcement = announcing(POINT.ebHash());
    try (LeiosNotifyLoopback wire = new LeiosNotifyLoopback()) {
      Thread.ofVirtual()
          .start(
              () -> {
                readHex(wire.producer());
                wire.producer().send(announcement.encode(WireGeneration.W41));
              });
      LeiosRelayStore store = new LeiosRelayStore();
      DemoLeiosNotifyServer.Source sub = store.notificationSource(WireGeneration.W41);
      LeiosOfferIntake.Stats stats =
          LeiosOfferIntake.drain(
              wire.consumer(),
              PEER,
              store,
              new LeiosOfferBook(),
              LeiosVoteDedupGate.DISABLED,
              1,
              null,
              LeiosVoteTrace.Hop.OFF,
              WireGeneration.W41);
      assertEquals(new LeiosOfferIntake.Stats(0, 0, 0, 1), stats);
      assertEquals(announcement, sub.next(), "the intake published the announcement");
    }
  }
}
