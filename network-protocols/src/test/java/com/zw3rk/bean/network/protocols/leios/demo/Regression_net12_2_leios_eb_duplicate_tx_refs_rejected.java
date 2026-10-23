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
 * NET12-2: an EB body whose reference list repeats a {@code txHash} is refused with {@code
 * MsgLeiosBlock duplicate tx hashes} before any size check, and is never stored.
 */
final class Regression_net12_2_leios_eb_duplicate_tx_refs_rejected {

  private static final long SLOT = 1_126_429L;

  private static final byte[] FIXTURE_EB_HASH =
      HEX.parseHex("659c6a286cffe25ad0a187ee606f413a2fd912e2815488315009b4a34d556ce0");

  private static final byte[] TX_A = filled(100, 0x11);
  private static final byte[] TX_B = filled(300, 0x22);

  /** Two references to the same transaction: the duplicate {@code txHash}. */
  private static final List<DemoLeiosFetch.TxRef> DUP_REFS =
      List.of(
          new DemoLeiosFetch.TxRef(Blake2b.hash256(TX_A), TX_A.length),
          new DemoLeiosFetch.TxRef(Blake2b.hash256(TX_A), TX_B.length));

  private static final DemoLeiosFetch.Block DUP_EB = new DemoLeiosFetch.Block(DUP_REFS);

  private static final DemoPoint DUP_POINT = new DemoPoint(SLOT, DUP_EB.computeEbHash());

  private static final long DUP_EB_SIZE = DemoLeiosFetch.announcedEbSize(DUP_REFS);

  private static final List<DemoLeiosFetch.TxRef> GOOD_REFS =
      List.of(
          new DemoLeiosFetch.TxRef(Blake2b.hash256(TX_A), TX_A.length),
          new DemoLeiosFetch.TxRef(Blake2b.hash256(TX_B), TX_B.length));

  private static final DemoLeiosFetch.Block GOOD_EB = new DemoLeiosFetch.Block(GOOD_REFS);

  private static final DemoPoint GOOD_POINT = new DemoPoint(SLOT, GOOD_EB.computeEbHash());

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
        Regression_net12_2_leios_eb_duplicate_tx_refs_rejected.class.getResourceAsStream(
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

  /** A W41 peer that announces the duplicate-hash EB, offers its body, and serves it. */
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
                    notify.send(announcing(DUP_POINT.ebHash()).encode(WireGeneration.W41));
                    assertEquals(W41_REQUEST_NEXT, readHex(notify));
                    notify.send(
                        new DemoLeiosNotify.BlockOffer(DUP_POINT, DUP_EB_SIZE)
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
                          assertEquals(DUP_POINT, r.point());
                          fetch.send(DUP_EB.encode(WireGeneration.W41));
                        }
                        case DemoLeiosFetch.BlockTxsRequest r -> {
                          peer.fetchRequests.add("txs");
                          assertEquals(DUP_POINT, r.point());
                          List<Integer> idx = DemoLeiosFetch.selectedIndices(r.bitmaps());
                          List<byte[]> txs = idx.stream().map(i -> TX_A).toList();
                          fetch.send(
                              new DemoLeiosFetch.BlockTxs(DUP_POINT, r.bitmaps(), txs)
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
  @DisplayName("(-) a body repeating a tx hash is refused before the size check, never stored")
  void duplicateTxHashBodyIsRefusedBeforeTheSizeCheck() {
    LeiosRelayStore store = new LeiosRelayStore();
    // A wrong offered size too: before the fix the body was stored, then refused for its size.
    LeiosEbFollower.EbBodyRejected refused =
        assertThrows(
            LeiosEbFollower.EbBodyRejected.class,
            () ->
                LeiosEbFollower.checkW41Body(
                    DUP_POINT, DUP_EB, DUP_EB_SIZE + 1, Long.MAX_VALUE, store));
    assertTrue(
        refused.getMessage().contains("MsgLeiosBlock duplicate tx hashes"), refused.getMessage());
    assertTrue(store.block(DUP_POINT).isEmpty(), "a duplicate-hash body is never stored");
  }

  @Test
  @DisplayName("(+) a body with distinct tx hashes passes the reference check")
  void distinctTxHashBodyPasses() {
    LeiosRelayStore store = new LeiosRelayStore();
    assertDoesNotThrow(
        () ->
            LeiosEbFollower.checkW41Body(
                GOOD_POINT,
                GOOD_EB,
                DemoLeiosFetch.announcedEbSize(GOOD_REFS),
                TX_A.length + TX_B.length,
                store));
  }

  @Test
  @Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
  @DisplayName("(-) followInto under W41 refuses the duplicate-hash EB and stores nothing")
  void followIntoRefusesTheDuplicateHashEb() throws Exception {
    try (LeiosNotifyLoopback wire = new LeiosNotifyLoopback()) {
      ScriptedPeer peer = w41Peer(wire);
      LeiosRelayStore store = new LeiosRelayStore();
      LeiosEbFollower.EbBodyRejected refused =
          assertThrows(
              LeiosEbFollower.EbBodyRejected.class,
              () -> followW41(wire, store, slot -> TX_A.length + TX_B.length));
      assertTrue(
          refused.getMessage().contains("MsgLeiosBlock duplicate tx hashes"), refused.getMessage());
      assertTrue(store.block(DUP_POINT).isEmpty());
      peer.join();
      assertEquals(List.of("block"), peer.fetchRequests, "no closure is requested");
    }
  }
}
