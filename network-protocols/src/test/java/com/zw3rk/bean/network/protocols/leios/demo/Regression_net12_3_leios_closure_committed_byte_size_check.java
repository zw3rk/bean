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
 * NET12-3: fetched closure transactions are held to the byte size their EB references committed to
 * ({@code checkJobSize}): a batch whose actual serialized bytes differ from the committed {@code
 * txSize} total is refused with {@code MsgLeiosBlockTxs byte-size mismatch} and deposits nothing.
 */
final class Regression_net12_3_leios_closure_committed_byte_size_check {

  private static final long SLOT = 1_126_429L;

  private static final byte[] FIXTURE_EB_HASH =
      HEX.parseHex("659c6a286cffe25ad0a187ee606f413a2fd912e2815488315009b4a34d556ce0");

  private static final byte[] TX_A = filled(100, 0x11);
  private static final byte[] TX_B = filled(300, 0x22);

  /** Hashes of the real transactions, but sizes understated: 50 + 150 != 100 + 300. */
  private static final List<DemoLeiosFetch.TxRef> SMALL_REFS =
      List.of(
          new DemoLeiosFetch.TxRef(Blake2b.hash256(TX_A), 50),
          new DemoLeiosFetch.TxRef(Blake2b.hash256(TX_B), 150));

  private static final DemoLeiosFetch.Block SMALL_EB = new DemoLeiosFetch.Block(SMALL_REFS);

  private static final DemoPoint SMALL_POINT = new DemoPoint(SLOT, SMALL_EB.computeEbHash());

  private static final long SMALL_EB_SIZE = DemoLeiosFetch.announcedEbSize(SMALL_REFS);

  private static final List<DemoLeiosFetch.TxRef> GOOD_REFS =
      List.of(
          new DemoLeiosFetch.TxRef(Blake2b.hash256(TX_A), TX_A.length),
          new DemoLeiosFetch.TxRef(Blake2b.hash256(TX_B), TX_B.length));

  private static final DemoLeiosFetch.Block GOOD_EB = new DemoLeiosFetch.Block(GOOD_REFS);

  private static final DemoPoint GOOD_POINT = new DemoPoint(SLOT, GOOD_EB.computeEbHash());

  private static final long GOOD_EB_SIZE = DemoLeiosFetch.announcedEbSize(GOOD_REFS);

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
        Regression_net12_3_leios_closure_committed_byte_size_check.class.getResourceAsStream(
            "/leios/notify-w32-announcement-rb51942.cbor")) {
      live =
          assertInstanceOf(
              DemoLeiosNotify.BlockAnnouncement.class, DemoLeiosNotify.decode(in.readAllBytes()));
    }
    byte[] header = live.rbHeader().clone();
    int at = indexOf(header, FIXTURE_EB_HASH);
    assertTrue(at >= 0 && indexOf(header, FIXTURE_EB_HASH, at + 1) < 0, "one EB hash to replace");
    System.arraycopy(ebHash, 0, header, at, ebHash.length);
    return new DemoLeiosNotify.BlockAnnouncement(
        new DemoLeiosNotify.Announcement(ebHash, live.announcement().ebSize()), header);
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
    final List<String> fetchRequests = new CopyOnWriteArrayList<>();
    Thread thread;

    void join() throws InterruptedException {
      thread.join(TimeUnit.SECONDS.toMillis(20));
      assertEquals(List.of(), unexpected);
    }
  }

  /** A W41 peer that announces, body-offers, and serves {@code eb} with the real transactions. */
  private static ScriptedPeer w41Peer(
      LeiosNotifyLoopback wire, DemoPoint point, long offeredSize, DemoLeiosFetch.Block eb) {
    ScriptedPeer peer = new ScriptedPeer();
    MuxChannel notify = wire.producer();
    MuxChannel fetch = wire.server.responderChannel(DemoLeiosFetch.MINI_PROTOCOL_ID);
    peer.thread =
        Thread.ofVirtual()
            .start(
                () -> {
                  try {
                    assertEquals(W41_REQUEST_NEXT, readHex(notify));
                    notify.send(announcing(point.ebHash()).encode(WireGeneration.W41));
                    assertEquals(W41_REQUEST_NEXT, readHex(notify));
                    notify.send(
                        new DemoLeiosNotify.BlockOffer(point, offeredSize)
                            .encode(WireGeneration.W41));
                    while (true) {
                      byte[] item;
                      try {
                        item = fetch.receiveItem(TimeUnit.SECONDS.toNanos(5));
                      } catch (MuxException quiet) {
                        return; // the follower asks for nothing more
                      }
                      switch (DemoLeiosFetch.decode(item, WireGeneration.W41)) {
                        case DemoLeiosFetch.BlockRequest r -> {
                          peer.fetchRequests.add("block");
                          assertEquals(point, r.point());
                          fetch.send(eb.encode(WireGeneration.W41));
                        }
                        case DemoLeiosFetch.BlockTxsRequest r -> {
                          peer.fetchRequests.add("txs");
                          assertEquals(point, r.point());
                          List<Integer> idx = DemoLeiosFetch.selectedIndices(r.bitmaps());
                          List<byte[]> txs = idx.stream().map(i -> i == 0 ? TX_A : TX_B).toList();
                          fetch.send(
                              new DemoLeiosFetch.BlockTxs(point, r.bitmaps(), txs)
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

  /**
   * Answer one W42 closure request on {@code responder} with {@code reply}, then stop. The
   * request's own point and bitmaps select the published echo.
   */
  private static Thread w42ClosurePeer(
      MuxChannel responder,
      DemoLeiosFetch.BlockTxs reply,
      List<Throwable> unexpected,
      boolean echoRequest) {
    return Thread.ofVirtual()
        .start(
            () -> {
              try {
                byte[] item = responder.receiveItem(TimeUnit.SECONDS.toNanos(5));
                DemoLeiosFetch request = DemoLeiosFetch.decode(item, WireGeneration.W42);
                assertInstanceOf(DemoLeiosFetch.BlockTxsRequest.class, request);
                DemoLeiosFetch.BlockTxsRequest txRequest = (DemoLeiosFetch.BlockTxsRequest) request;
                DemoLeiosFetch.BlockTxs out =
                    echoRequest
                        ? new DemoLeiosFetch.BlockTxs(
                            txRequest.point(), txRequest.bitmaps(), reply.txs())
                        : reply;
                responder.send(out.encode(WireGeneration.W42));
              } catch (Throwable t) {
                unexpected.add(t);
              }
            });
  }

  @Test
  @DisplayName("(-) a batch whose bytes differ from the committed sizes is refused")
  void understatedBatchIsRefused() {
    LeiosRelayStore store = new LeiosRelayStore();
    LeiosEbFollower.EbBodyRejected refused =
        assertThrows(
            LeiosEbFollower.EbBodyRejected.class,
            () ->
                LeiosEbFollower.verifyBatchByteSize(
                    SMALL_POINT, List.of(0, 1), List.of(TX_A, TX_B), SMALL_REFS));
    assertTrue(
        refused.getMessage().contains("MsgLeiosBlockTxs byte-size mismatch"), refused.getMessage());
    assertFalse(store.hasTxs(SMALL_POINT));
  }

  @Test
  @DisplayName("(+) a batch whose bytes match the committed sizes passes")
  void matchingBatchPasses() {
    assertDoesNotThrow(
        () ->
            LeiosEbFollower.verifyBatchByteSize(
                GOOD_POINT, List.of(0, 1), List.of(TX_A, TX_B), GOOD_REFS));
  }

  @Test
  @Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
  @DisplayName("(-) W41 followInto refuses the understated closure and deposits nothing")
  void w41FollowIntoRefusesTheUnderstatedClosure() throws Exception {
    try (LeiosNotifyLoopback wire = new LeiosNotifyLoopback()) {
      ScriptedPeer peer = w41Peer(wire, SMALL_POINT, SMALL_EB_SIZE, SMALL_EB);
      LeiosRelayStore store = new LeiosRelayStore();
      LeiosEbFollower.EbBodyRejected refused =
          assertThrows(
              LeiosEbFollower.EbBodyRejected.class, () -> followW41(wire, store, slot -> 100_000));
      assertTrue(
          refused.getMessage().contains("MsgLeiosBlockTxs byte-size mismatch"),
          refused.getMessage());
      assertFalse(store.hasTxs(SMALL_POINT), "the understated closure is not deposited");
      peer.join();
      assertEquals(List.of("block", "txs"), peer.fetchRequests);
    }
  }

  @Test
  @Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
  @DisplayName("(+) W41 followInto accepts the closure whose sizes match")
  void w41FollowIntoAcceptsTheMatchingClosure() throws Exception {
    try (LeiosNotifyLoopback wire = new LeiosNotifyLoopback()) {
      ScriptedPeer peer = w41Peer(wire, GOOD_POINT, GOOD_EB_SIZE, GOOD_EB);
      LeiosRelayStore store = new LeiosRelayStore();
      LeiosEbFollower.Stats stats = followW41(wire, store, slot -> 100_000);
      assertEquals(1, stats.ebsStored());
      assertTrue(store.hasTxs(GOOD_POINT));
      peer.join();
      assertEquals(List.of("block", "txs"), peer.fetchRequests);
    }
  }

  @Test
  @Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
  @DisplayName("(-) W42 tag-pin pullClosure refuses the understated closure")
  void w42TagPinPullClosureRefusesTheUnderstatedClosure() throws Exception {
    try (LeiosNotifyLoopback wire = new LeiosNotifyLoopback()) {
      MuxChannel responder = wire.server.responderChannel(DemoLeiosFetch.MINI_PROTOCOL_ID);
      List<Throwable> unexpected = new CopyOnWriteArrayList<>();
      Thread peer =
          w42ClosurePeer(
              responder,
              new DemoLeiosFetch.BlockTxs(null, List.of(), List.of(TX_A, TX_B)),
              unexpected,
              false);
      LeiosRelayStore store = new LeiosRelayStore();
      LeiosEbFollower.EbBodyRejected refused =
          assertThrows(
              LeiosEbFollower.EbBodyRejected.class,
              () ->
                  LeiosEbFollower.pullClosure(
                      wire.client.channel(DemoLeiosFetch.MINI_PROTOCOL_ID),
                      SMALL_POINT,
                      SMALL_EB,
                      store,
                      REPLY_TIMEOUT_NANOS,
                      Long.MAX_VALUE,
                      WireGeneration.W42));
      assertTrue(
          refused.getMessage().contains("MsgLeiosBlockTxs byte-size mismatch"),
          refused.getMessage());
      assertFalse(store.hasTxs(SMALL_POINT));
      peer.join(TimeUnit.SECONDS.toMillis(20));
      assertEquals(List.of(), unexpected);
    }
  }

  @Test
  @Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
  @DisplayName("(+) W42 tag-pin pullClosure accepts the closure whose sizes match")
  void w42TagPinPullClosureAcceptsTheMatchingClosure() throws Exception {
    try (LeiosNotifyLoopback wire = new LeiosNotifyLoopback()) {
      MuxChannel responder = wire.server.responderChannel(DemoLeiosFetch.MINI_PROTOCOL_ID);
      List<Throwable> unexpected = new CopyOnWriteArrayList<>();
      Thread peer =
          w42ClosurePeer(
              responder,
              new DemoLeiosFetch.BlockTxs(null, List.of(), List.of(TX_A, TX_B)),
              unexpected,
              false);
      LeiosRelayStore store = new LeiosRelayStore();
      int pulled =
          LeiosEbFollower.pullClosure(
              wire.client.channel(DemoLeiosFetch.MINI_PROTOCOL_ID),
              GOOD_POINT,
              GOOD_EB,
              store,
              REPLY_TIMEOUT_NANOS,
              Long.MAX_VALUE,
              WireGeneration.W42);
      assertEquals(2, pulled);
      assertTrue(store.hasTxs(GOOD_POINT));
      peer.join(TimeUnit.SECONDS.toMillis(20));
      assertEquals(List.of(), unexpected);
    }
  }

  @Test
  @Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
  @DisplayName("(-) W42 published pullClosure refuses the understated closure")
  void w42PublishedPullClosureRefusesTheUnderstatedClosure() throws Exception {
    try (LeiosNotifyLoopback wire = new LeiosNotifyLoopback()) {
      MuxChannel responder = wire.server.responderChannel(DemoLeiosFetch.MINI_PROTOCOL_ID);
      List<Throwable> unexpected = new CopyOnWriteArrayList<>();
      Thread peer =
          w42ClosurePeer(
              responder,
              new DemoLeiosFetch.BlockTxs(null, List.of(), List.of(TX_A, TX_B)),
              unexpected,
              true);
      LeiosRelayStore store = new LeiosRelayStore();
      LeiosEbFollower.EbBodyRejected refused =
          assertThrows(
              LeiosEbFollower.EbBodyRejected.class,
              () ->
                  LeiosEbFollower.pullClosure(
                      wire.client.channel(DemoLeiosFetch.MINI_PROTOCOL_ID),
                      SMALL_POINT,
                      SMALL_EB,
                      store,
                      REPLY_TIMEOUT_NANOS,
                      Long.MAX_VALUE,
                      WireGeneration.W42));
      assertTrue(
          refused.getMessage().contains("MsgLeiosBlockTxs byte-size mismatch"),
          refused.getMessage());
      assertFalse(store.hasTxs(SMALL_POINT));
      peer.join(TimeUnit.SECONDS.toMillis(20));
      assertEquals(List.of(), unexpected);
    }
  }
}
