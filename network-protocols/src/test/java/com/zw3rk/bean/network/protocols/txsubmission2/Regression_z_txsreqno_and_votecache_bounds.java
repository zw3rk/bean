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
package com.zw3rk.bean.network.protocols.txsubmission2;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.MuxChannel;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.ProtocolException;
import com.zw3rk.bean.network.protocols.peerselection.PeerSharingDiscovery;
import com.zw3rk.bean.network.protocols.peersharing.PeerAddress;
import java.io.IOException;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Regression tests for {@code Z-TXSREQNO}, {@code Z-TXS2STATE}, and {@code PeerSharingDiscovery}
 * cool-off eviction:
 *
 * <ol>
 *   <li>{@link TxSubmission2Client} rejects {@code blocking=true, reqNo=0} and {@code
 *       blocking=false, ackNo=0, reqNo=0}, while allowing a non-blocking ack-only request ({@code
 *       blocking=false, ackNo=1, reqNo=0}).
 *   <li>{@link TxSubmission2Client} rejects {@code ackNo > outstandingOrder.size()}, {@code
 *       blocking=true} with remaining unacknowledged txids, and {@code outstandingOrder.size() +
 *       reqNo > MAX_OUTSTANDING} before invoking {@link TxProvider#entriesFrom}, and preserves
 *       per-announcement FIFO ack accounting when the same txid is announced in multiple rounds.
 *   <li>{@link PeerSharingDiscovery} sweeps lapsed cool-off entries first and uses access order so
 *       re-struck peers are not evicted ahead of older entries when {@code cooloffStrikes} reaches
 *       {@code MAX_COOLOFF_ENTRIES}.
 * </ol>
 */
final class Regression_z_txsreqno_and_votecache_bounds {

  private static void runClientAgainstPeerMessages(
      TxProvider provider, TxSubmission2Message... peerMessages) throws IOException {
    PipedInputStream clientIn = new PipedInputStream(1 << 16);
    PipedInputStream serverIn = new PipedInputStream(1 << 16);
    try (Mux clientMux = new Mux(new StreamBearer(clientIn, new PipedOutputStream(serverIn)));
        Mux serverMux = new Mux(new StreamBearer(serverIn, new PipedOutputStream(clientIn)))) {
      clientMux.start();
      serverMux.start();
      MuxChannel serverChannel = serverMux.responderChannel(MiniProtocolId.TX_SUBMISSION2);
      for (TxSubmission2Message msg : peerMessages) {
        serverChannel.send(TxSubmission2.encode(msg));
      }
      TxSubmission2Client client =
          new TxSubmission2Client(clientMux.channel(MiniProtocolId.TX_SUBMISSION2), provider);
      try {
        client.run();
      } catch (ProtocolException violation) {
        // CN13: the scripted trailing consumer Done is a StIdle violation (reference codec:
        // "unexpected key") and is how these scripts end; any other violation propagates.
        if (!violation.getMessage().contains("MsgDone in StIdle")) {
          throw violation;
        }
      }
    }
  }

  @Test
  @Timeout(10)
  void txSubmission2ClientRejectsInvalidZeroReqNoAndAllowsNonBlockingAckOnlyRound()
      throws IOException {
    AtomicInteger entriesFromCalls = new AtomicInteger();
    TxProvider emptyProvider =
        (fromIndex, max) -> {
          entriesFromCalls.incrementAndGet();
          return List.of();
        };

    // blocking=false, ackNo=0, reqNo=0 -> rejected before entriesFrom
    assertThrows(
        ProtocolException.class,
        () ->
            runClientAgainstPeerMessages(
                emptyProvider,
                new TxSubmission2Message.RequestTxIds(false, 0, 0),
                new TxSubmission2Message.Done()),
        "non-blocking ackNo=0, reqNo=0 must be rejected with ProtocolException");
    assertEquals(0, entriesFromCalls.get());

    // blocking=true, ackNo=0, reqNo=0 -> rejected before entriesFrom
    assertThrows(
        ProtocolException.class,
        () ->
            runClientAgainstPeerMessages(
                emptyProvider,
                new TxSubmission2Message.RequestTxIds(true, 0, 0),
                new TxSubmission2Message.Done()),
        "blocking reqNo=0 must be rejected with ProtocolException");
    assertEquals(0, entriesFromCalls.get());

    // First round advertises 2 entries; second round is a non-blocking ack-only round
    // (blocking=false, ackNo=1, reqNo=0) leaving 1 entry unacknowledged (matching Outbound.hs:
    // non-blocking is valid when txsRemaining is non-empty), which must succeed without calling
    // entriesFrom(cursor, 0).
    byte[] txId1 = new byte[32];
    txId1[0] = 0x42;
    byte[] txId2 = new byte[32];
    txId2[0] = 0x43;
    TxProvider.Entry entry1 = new TxProvider.Entry(txId1, 100, new byte[] {(byte) 0x80});
    TxProvider.Entry entry2 = new TxProvider.Entry(txId2, 100, new byte[] {(byte) 0x80});
    AtomicInteger nonEmptyCalls = new AtomicInteger();
    TxProvider twoEntriesProvider =
        (fromIndex, max) -> {
          nonEmptyCalls.incrementAndGet();
          return fromIndex == 0 ? List.of(entry1, entry2) : List.of();
        };

    runClientAgainstPeerMessages(
        twoEntriesProvider,
        new TxSubmission2Message.RequestTxIds(true, 0, 2),
        new TxSubmission2Message.RequestTxIds(false, 1, 0),
        new TxSubmission2Message.Done());
    assertEquals(
        1,
        nonEmptyCalls.get(),
        "non-blocking ack-only round (ackNo=1, reqNo=0) with 1 remaining unacked txid must succeed"
            + " without calling entriesFrom");
  }

  @Test
  @Timeout(10)
  void txSubmission2ClientRejectsBlockingWithUnackedAndNonBlockingWithEmptyQueue() {
    byte[] txId1 = new byte[32];
    txId1[0] = 1;
    byte[] txId2 = new byte[32];
    txId2[0] = 2;
    List<TxProvider.Entry> entries =
        List.of(
            new TxProvider.Entry(txId1, 100, new byte[] {(byte) 0x80}),
            new TxProvider.Entry(txId2, 100, new byte[] {(byte) 0x80}));
    AtomicInteger entriesFromCalls = new AtomicInteger();
    TxProvider provider =
        (fromIndex, max) -> {
          entriesFromCalls.incrementAndGet();
          return fromIndex == 0 ? entries : List.of();
        };

    // First round advertises 2 txids; second round is blocking=true but only acks 1, leaving 1
    // unacknowledged txid in `outstandingOrder`.
    assertThrows(
        ProtocolException.class,
        () ->
            runClientAgainstPeerMessages(
                provider,
                new TxSubmission2Message.RequestTxIds(true, 0, 2),
                new TxSubmission2Message.RequestTxIds(true, 1, 1),
                new TxSubmission2Message.Done()),
        "blocking RequestTxIds with remaining unacknowledged txids must throw"
            + " ProtocolException");
    assertEquals(
        1, entriesFromCalls.get(), "second round must fail before calling provider.entriesFrom");

    // IF-TXS-5: non-blocking RequestTxIds(false, 0, 1) when `outstandingOrder` is initially empty
    // must be rejected before calling entriesFrom.
    AtomicInteger emptyQueueCalls = new AtomicInteger();
    TxProvider emptyQueueProvider =
        (fromIndex, max) -> {
          emptyQueueCalls.incrementAndGet();
          return entries;
        };
    assertThrows(
        ProtocolException.class,
        () ->
            runClientAgainstPeerMessages(
                emptyQueueProvider,
                new TxSubmission2Message.RequestTxIds(false, 0, 1),
                new TxSubmission2Message.Done()),
        "non-blocking RequestTxIds with empty unacknowledged queue must throw ProtocolException");
    assertEquals(0, emptyQueueCalls.get());

    // IF-TXS-5: when 1 txid is announced in round 1 and round 2 sends RequestTxIds(false, 1, 0),
    // `outstandingOrder` becomes empty after acknowledging 1 txid, which is invalid for a
    // non-blocking request (Ouroboros.Network.TxSubmission.Outbound:
    // ProtocolErrorRequestNonBlocking).
    AtomicInteger drainedQueueCalls = new AtomicInteger();
    TxProvider singleEntryProvider =
        (fromIndex, max) -> {
          drainedQueueCalls.incrementAndGet();
          return fromIndex == 0 ? List.of(entries.get(0)) : List.of();
        };
    assertThrows(
        ProtocolException.class,
        () ->
            runClientAgainstPeerMessages(
                singleEntryProvider,
                new TxSubmission2Message.RequestTxIds(true, 0, 1),
                new TxSubmission2Message.RequestTxIds(false, 1, 0),
                new TxSubmission2Message.Done()),
        "non-blocking RequestTxIds that drains unacknowledged queue to empty must throw"
            + " ProtocolException");
    assertEquals(1, drainedQueueCalls.get());
  }

  @Test
  @Timeout(10)
  void txSubmission2ClientRejectsAckNoExceedingOutstandingBeforeCallingEntriesFrom() {
    AtomicInteger entriesFromCalls = new AtomicInteger();
    TxProvider provider =
        (fromIndex, max) -> {
          entriesFromCalls.incrementAndGet();
          return List.of();
        };

    assertThrows(
        ProtocolException.class,
        () ->
            runClientAgainstPeerMessages(
                provider,
                new TxSubmission2Message.RequestTxIds(false, 1, 1),
                new TxSubmission2Message.Done()),
        "ackNo > outstandingOrder.size() must be rejected with ProtocolException");
    assertEquals(
        0,
        entriesFromCalls.get(),
        "provider.entriesFrom must not be called when ackNo > outstandingOrder.size()");
  }

  @Test
  @Timeout(10)
  void txSubmission2ClientRejectsReqNoExceedingMaxOutstandingBeforeCallingEntriesFrom() {
    AtomicInteger entriesFromCalls = new AtomicInteger();
    TxProvider provider =
        (fromIndex, max) -> {
          entriesFromCalls.incrementAndGet();
          return List.of();
        };

    assertThrows(
        ProtocolException.class,
        () ->
            runClientAgainstPeerMessages(
                provider,
                new TxSubmission2Message.RequestTxIds(true, 0, 1025),
                new TxSubmission2Message.Done()),
        "reqNo > MAX_OUTSTANDING must be rejected with ProtocolException");
    assertEquals(
        0,
        entriesFromCalls.get(),
        "provider.entriesFrom must not be called when reqNo > MAX_OUTSTANDING");
  }

  @Test
  @Timeout(10)
  void txSubmission2ClientTracksDuplicateAnnouncedTxIdsInFifoOrder() throws IOException {
    byte[] txIdA = new byte[32];
    txIdA[0] = (byte) 0xAA;
    byte[] txIdB = new byte[32];
    txIdB[0] = (byte) 0xBB;
    TxProvider.Entry entryA = new TxProvider.Entry(txIdA, 100, new byte[] {(byte) 0x81, 0x01});
    TxProvider.Entry entryB = new TxProvider.Entry(txIdB, 100, new byte[] {(byte) 0x81, 0x02});
    AtomicInteger callIndex = new AtomicInteger();
    TxProvider provider =
        (fromIndex, max) ->
            switch (callIndex.getAndIncrement()) {
              case 0 -> List.of(entryA);
              case 1 -> List.of(entryA);
              case 2 -> List.of(entryB);
              default -> List.of();
            };

    runClientAgainstPeerMessages(
        provider,
        new TxSubmission2Message.RequestTxIds(true, 0, 1),
        new TxSubmission2Message.RequestTxIds(false, 0, 1),
        new TxSubmission2Message.RequestTxIds(true, 2, 1),
        new TxSubmission2Message.Done());
    assertEquals(
        3,
        callIndex.get(),
        "acknowledging two announcements of the same txid must succeed and allow the third"
            + " blocking round");
  }

  @Test
  void peerSharingDiscoverySweepsLapsedEntriesAndPreservesRestruckPeers() {
    AtomicLong clock = new AtomicLong(1_000_000_000L);
    PeerAddress restruck = new PeerAddress.Ipv4(0x08080001L, 3001);
    PeerAddress lapsed = new PeerAddress.Ipv4(0x08080002L, 3001);
    PeerAddress asker = new PeerAddress.Ipv4(0x0A00000AL, 3001);
    PeerSharingDiscovery.PeerSharingQuerier querier =
        new PeerSharingDiscovery.PeerSharingQuerier() {
          @Override
          public List<PeerAddress> requestPeers(PeerAddress from, int amount) {
            return List.of(restruck, lapsed);
          }

          @Override
          public boolean isWilling(PeerAddress peer) {
            return true;
          }
        };
    PeerSharingDiscovery discovery =
        PeerSharingDiscovery.builder(querier)
            .established(() -> Set.of(asker))
            .known(Set::of)
            .self(Set.of())
            .maxPool(64)
            .nanoTime(clock::get)
            .build();

    // Strike both `restruck` and `lapsed` at t0.
    discovery.recordFailure(restruck);
    discovery.recordFailure(lapsed);

    // Advance past the 5-minute base cool-off so `lapsed`'s first strike expires, then re-strike
    // `restruck` (giving it a 10-minute backoff from t1 and refreshing its access order).
    clock.addAndGet(PeerSharingDiscovery.COOLOFF_BASE_NANOS + 1_000_000L);
    discovery.recordFailure(restruck);

    // Now record MAX_COOLOFF_ENTRIES - 1 distinct fresh failures at t1. Because `lapsed` has
    // expired at t1, sweeping lapsed entries reclaims `lapsed` first without evicting `restruck`.
    for (int i = 3; i <= PeerSharingDiscovery.MAX_COOLOFF_ENTRIES + 1; i++) {
      discovery.recordFailure(new PeerAddress.Ipv4(0x08080000L + i, 3001));
    }

    assertEquals(PeerSharingDiscovery.MAX_COOLOFF_ENTRIES, discovery.cooloffTrackedCount());
    assertEquals(1, discovery.discoverOnce(2));
    assertTrue(
        discovery.discovered().contains(lapsed),
        "lapsed peer must be admissible after its cool-off window expired");
    assertTrue(
        !discovery.discovered().contains(restruck),
        "actively cooling-off re-struck peer must not be evicted when lapsed entries are swept");
  }
}
