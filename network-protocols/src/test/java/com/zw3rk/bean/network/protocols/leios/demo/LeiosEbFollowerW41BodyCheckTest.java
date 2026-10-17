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
import static com.zw3rk.bean.network.protocols.leios.demo.LeiosNotifyLoopback.W36_REQUEST_NEXT;
import static com.zw3rk.bean.network.protocols.leios.demo.LeiosNotifyLoopback.W41_REQUEST_NEXT;
import static com.zw3rk.bean.network.protocols.leios.demo.LeiosNotifyLoopback.readHex;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.network.mux.MuxChannel;
import com.zw3rk.bean.network.mux.MuxException;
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
 * LF4 (w41 step 8): an EB body a W41 peer serves is held to the rc-2026w41 arrival checks: its size
 * must be the size its offer stated, and its closure may declare at most {@code
 * maxEndorserBlockTxsSize} transaction bytes.
 *
 * <p>The rule, ouroboros-consensus {@code 5cc95f4c} (rc-2026w41), {@code processLeiosBlock} ({@code
 * ouroboros-consensus/src/ouroboros-consensus/LeiosDemoLogic.hs:896-1170}): the body's {@code
 * encodeLeiosEbSize} must equal the offered size ({@code :939-941}), else {@code
 * ExnLeiosBlockWrongSize} once the well-hashed body is stored ({@code :1166-1168}); the sum of its
 * declared transaction sizes must not exceed {@code maxEndorserBlockTxsSize} forecast for the EB's
 * slot ({@code :907-912}; the bound rides the request, {@code assignBody}, {@code :575-600}), else
 * the body is not stored and {@code ExnLeiosClosureTooBig} ends the connection ({@code :996-1012,
 * 1169-1170}). Both are peer-punishing exceptions ({@code :1960-1981}). Neither exists on the w36
 * line ({@code cbd10033}, {@code 7db3f7c0}), so the W36 follower is the unchanged oracle. The
 * cardano-ledger trees the remediation pins ({@code a8202cd7f3}, {@code
 * cardano-ledger-conway-1.22.1.0}) carry no Leios mini-protocol.
 *
 * <p>The announcement is the live w32 header of RB 51942 (slot 1,126,429) with the EB hash it
 * announces replaced by the hash of this test's EB, so the offer discipline admits the offer.
 */
final class LeiosEbFollowerW41BodyCheckTest {

  private static final long SLOT = 1_126_429L;

  /** The EB hash the live header announces; replaced in {@link #announcing}. */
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

  /** {@code encodeLeiosEbSize}: {@code cborIntBytesSize 2} + (34 + 2) + (34 + 3). */
  private static final long EB_SIZE = 1 + 36 + 37;

  /** The transaction bytes the EB declares. */
  private static final long CLOSURE = 400;

  /** Per fetch reply: long enough for a loopback, short enough that a missing reply is quick. */
  private static final long REPLY_TIMEOUT_NANOS = TimeUnit.SECONDS.toNanos(3);

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /** The live w32 announcement of RB 51942, announcing {@code ebHash} instead of its own EB. */
  private static DemoLeiosNotify.BlockAnnouncement announcing(byte[] ebHash) throws IOException {
    DemoLeiosNotify.BlockAnnouncement live;
    try (InputStream in =
        LeiosEbFollowerW41BodyCheckTest.class.getResourceAsStream(
            "/leios/notify-w32-announcement-rb51942.cbor")) {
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
  private static final class Peer {
    final List<Throwable> unexpected = new CopyOnWriteArrayList<>();
    final List<String> fetchRequests = new CopyOnWriteArrayList<>();
    Thread thread;

    void join() throws InterruptedException {
      thread.join(TimeUnit.SECONDS.toMillis(20));
      assertEquals(List.of(), unexpected);
    }
  }

  /** How the scripted peer offers the EB. */
  private enum Offer {
    BODY,
    CLOSURE
  }

  /**
   * A W41 peer that announces {@link #POINT}, offers it ({@code offer}, with {@code offeredSize}
   * for a body offer), serves the body on request, and serves the closure on request.
   */
  private static Peer w41Peer(LeiosNotifyLoopback wire, Offer offer, long offeredSize) {
    Peer peer = new Peer();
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
                        (offer == Offer.BODY
                                ? new DemoLeiosNotify.BlockOffer(POINT, offeredSize)
                                : new DemoLeiosNotify.BlockTxsOffer(POINT))
                            .encode(WireGeneration.W41));
                    serveFetch(fetch, peer, WireGeneration.W41);
                  } catch (Throwable t) {
                    peer.unexpected.add(t);
                  }
                });
    return peer;
  }

  /**
   * Answer the body request and then every closure request until the follower stops asking.
   *
   * <p>{@code wire} is the table the follower speaks. A W41 {@code BlockRequest} is key 1; the W36
   * decoder reads that key as a {@code Block} and would never answer. The W36 case stays on {@link
   * WireGeneration#W36}.
   */
  private static void serveFetch(MuxChannel fetch, Peer peer, WireGeneration wire) {
    while (true) {
      byte[] item;
      try {
        item = fetch.receiveItem(TimeUnit.SECONDS.toNanos(5));
      } catch (MuxException quiet) {
        return; // the follower asks for nothing more
      }
      switch (DemoLeiosFetch.decode(item, wire)) {
        case DemoLeiosFetch.BlockRequest r -> {
          peer.fetchRequests.add("block");
          assertEquals(POINT, r.point());
          fetch.send(EB.encode(wire));
        }
        case DemoLeiosFetch.BlockTxsRequest r -> {
          peer.fetchRequests.add("txs");
          assertEquals(POINT, r.point());
          List<Integer> idx = DemoLeiosFetch.selectedIndices(r.bitmaps());
          List<byte[]> txs = idx.stream().map(i -> i == 0 ? TX_A : TX_B).toList();
          fetch.send(new DemoLeiosFetch.BlockTxs(POINT, r.bitmaps(), txs).encode(wire));
        }
        default -> throw new AssertionError("unexpected fetch message " + HEX.formatHex(item));
      }
    }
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
  @DisplayName("the fixed EB: its reference-list size by hand is its encoded length")
  void theFixedEbSizes() {
    assertEquals(74, EB_SIZE);
    assertEquals(EB_SIZE, DemoLeiosFetch.announcedEbSize(REFS));
    assertEquals(EB_SIZE, EB.ebBytes().length, "encodeLeiosEb's own byte length");
    assertEquals(CLOSURE, EB.totalTxBytes());
  }

  // ---- body size = offered size --------------------------------------------------------------

  @Test
  @Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
  @DisplayName("(-) W41: a body whose size is not the offered size ends the connection, kept")
  void w41WrongSizeBodyIsRefused() throws Exception {
    try (LeiosNotifyLoopback wire = new LeiosNotifyLoopback()) {
      Peer peer = w41Peer(wire, Offer.BODY, EB_SIZE + 1);
      LeiosRelayStore store = new LeiosRelayStore();
      LeiosEbFollower.EbBodyRejected refused =
          assertThrows(
              LeiosEbFollower.EbBodyRejected.class, () -> followW41(wire, store, slot -> CLOSURE));
      assertTrue(refused.getMessage().contains("ExnLeiosBlockWrongSize"), refused.getMessage());
      assertTrue(store.block(POINT).isPresent(), "the well-hashed body is kept");
      assertFalse(store.hasTxs(POINT), "its closure is not fetched from this peer");
      peer.join();
      assertEquals(List.of("block"), peer.fetchRequests);
    }
  }

  @Test
  @Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
  @DisplayName("(+) W41: a body of the offered size is stored and its closure fetched")
  void w41OfferedSizeBodyIsAccepted() throws Exception {
    try (LeiosNotifyLoopback wire = new LeiosNotifyLoopback()) {
      Peer peer = w41Peer(wire, Offer.BODY, EB_SIZE);
      LeiosRelayStore store = new LeiosRelayStore();
      LeiosEbFollower.Stats stats = followW41(wire, store, slot -> CLOSURE);
      assertEquals(1, stats.ebsStored());
      assertTrue(store.block(POINT).isPresent());
      assertTrue(store.hasTxs(POINT), "the closure was pulled and verified");
      peer.join();
      assertEquals(List.of("block", "txs"), peer.fetchRequests);
    }
  }

  // ---- Σ declared tx sizes <= maxEndorserBlockTxsSize ---------------------------------------

  @Test
  @Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
  @DisplayName("(-) W41: a body whose closure is over maxEndorserBlockTxsSize is refused, unstored")
  void w41ClosureTooBigIsRefused() throws Exception {
    try (LeiosNotifyLoopback wire = new LeiosNotifyLoopback()) {
      Peer peer = w41Peer(wire, Offer.BODY, EB_SIZE);
      LeiosRelayStore store = new LeiosRelayStore();
      List<Long> askedFor = new CopyOnWriteArrayList<>();
      LeiosEbFollower.EbBodyRejected refused =
          assertThrows(
              LeiosEbFollower.EbBodyRejected.class,
              () ->
                  followW41(
                      wire,
                      store,
                      slot -> {
                        askedFor.add(slot);
                        return CLOSURE - 1;
                      }));
      assertTrue(refused.getMessage().contains("ExnLeiosClosureTooBig"), refused.getMessage());
      assertTrue(store.block(POINT).isEmpty(), "never stored, so never offered on");
      assertFalse(store.hasTxs(POINT));
      assertTrue(askedFor.contains(SLOT), "the bound in force at the EB's slot: " + askedFor);
      peer.join();
      assertEquals(List.of("block"), peer.fetchRequests, "no closure is requested");
    }
  }

  @Test
  @Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
  @DisplayName("(+) W41: a closure exactly at maxEndorserBlockTxsSize is accepted")
  void w41ClosureAtTheBoundIsAccepted() throws Exception {
    try (LeiosNotifyLoopback wire = new LeiosNotifyLoopback()) {
      Peer peer = w41Peer(wire, Offer.BODY, EB_SIZE);
      LeiosRelayStore store = new LeiosRelayStore();
      followW41(wire, store, slot -> CLOSURE);
      assertTrue(store.hasTxs(POINT));
      peer.join();
    }
  }

  @Test
  @Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
  @DisplayName("(-) W41: a body fetched on a closure offer is held to the closure bound too")
  void w41ClosureOfferBodyOverTheBoundIsRefused() throws Exception {
    try (LeiosNotifyLoopback wire = new LeiosNotifyLoopback()) {
      Peer peer = w41Peer(wire, Offer.CLOSURE, 0);
      LeiosRelayStore store = new LeiosRelayStore();
      LeiosEbFollower.EbBodyRejected refused =
          assertThrows(
              LeiosEbFollower.EbBodyRejected.class,
              () -> followW41(wire, store, slot -> CLOSURE - 1));
      assertTrue(refused.getMessage().contains("ExnLeiosClosureTooBig"), refused.getMessage());
      assertTrue(store.block(POINT).isEmpty());
      peer.join();
      assertEquals(List.of("block"), peer.fetchRequests);
    }
  }

  @Test
  @Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
  @DisplayName("(+) W41: a closure offer within the bound is stored and pulled")
  void w41ClosureOfferWithinTheBoundIsAccepted() throws Exception {
    try (LeiosNotifyLoopback wire = new LeiosNotifyLoopback()) {
      Peer peer = w41Peer(wire, Offer.CLOSURE, 0);
      LeiosRelayStore store = new LeiosRelayStore();
      followW41(wire, store, slot -> CLOSURE);
      assertTrue(store.block(POINT).isPresent());
      assertTrue(store.hasTxs(POINT));
      peer.join();
    }
  }

  // ---- no bound known: nothing is fetched (assignBody, LeiosDemoLogic.hs:583) ----------------

  @Test
  @Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
  @DisplayName("(+) W41 without a closure bound: the offer is not fetched")
  void w41WithoutABoundFetchesNothing() throws Exception {
    try (LeiosNotifyLoopback wire = new LeiosNotifyLoopback()) {
      Peer peer = w41Peer(wire, Offer.BODY, EB_SIZE);
      LeiosRelayStore store = new LeiosRelayStore();
      LeiosEbFollower.Stats stats =
          LeiosEbFollower.followInto(
              wire.consumer(),
              wire.client.channel(DemoLeiosFetch.MINI_PROTOCOL_ID),
              store,
              2,
              REPLY_TIMEOUT_NANOS,
              null,
              null,
              LeiosVoteDedupGate.DISABLED,
              LeiosVoteTrace.Hop.OFF,
              WireGeneration.W41);
      assertEquals(0, stats.ebsStored());
      assertTrue(store.block(POINT).isEmpty());
      peer.join();
      assertEquals(List.of(), peer.fetchRequests);
    }
  }

  // ---- W36: unchanged -------------------------------------------------------------------------

  @Test
  @Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
  @DisplayName("(=) W36: a body of another size than offered is stored and pulled, as before")
  void w36ReadsNoBodyCheck() throws Exception {
    try (LeiosNotifyLoopback wire = new LeiosNotifyLoopback()) {
      Peer peer = new Peer();
      MuxChannel notify = wire.producer();
      MuxChannel fetch = wire.server.responderChannel(DemoLeiosFetch.MINI_PROTOCOL_ID);
      peer.thread =
          Thread.ofVirtual()
              .start(
                  () -> {
                    try {
                      assertEquals(W36_REQUEST_NEXT, readHex(notify));
                      // The w36 offer states the closure sum, which is not the reference size.
                      notify.send(new DemoLeiosNotify.BlockOffer(POINT, CLOSURE).encode());
                      serveFetch(fetch, peer, WireGeneration.W36);
                    } catch (Throwable t) {
                      peer.unexpected.add(t);
                    }
                  });
      LeiosRelayStore store = new LeiosRelayStore();
      LeiosEbFollower.Stats stats =
          LeiosEbFollower.followInto(
              wire.consumer(),
              wire.client.channel(DemoLeiosFetch.MINI_PROTOCOL_ID),
              store,
              1,
              REPLY_TIMEOUT_NANOS);
      assertEquals(1, stats.ebsStored());
      assertTrue(store.hasTxs(POINT));
      peer.join();
      assertEquals(List.of("block", "txs"), peer.fetchRequests);
    }
  }
}
