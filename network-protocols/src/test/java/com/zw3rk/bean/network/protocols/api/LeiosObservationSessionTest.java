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
package com.zw3rk.bean.network.protocols.api;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.protocols.leios.EndorserBlock;
import com.zw3rk.bean.network.protocols.leios.LeiosBlockNotify;
import com.zw3rk.bean.network.protocols.leios.LeiosFetch;
import java.time.Duration;
import java.util.List;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

final class LeiosObservationSessionTest {

  @Test
  void observationIsExplicitlyExperimentalEncodedAndOwned() {
    byte[] id = new byte[32];
    byte[] raw = {0x01, 0x02};
    LeiosObservationSession.Observation observation =
        new LeiosObservationSession.Observation(
            LeiosObservationSession.EXPERIMENTAL_VERSION,
            LeiosObservationSession.Kind.ENDORSER_BLOCK,
            OptionalLong.of(42),
            id,
            LeiosObservationSession.Encoding.CANONICAL_REENCODED,
            OptionalInt.of(0),
            raw);
    id[0] = 9;
    raw[0] = 9;
    observation.objectId()[1] = 9;
    observation.payloadCbor()[1] = 9;

    assertTrue(observation.experimentalVersion().contains("pre-freeze"));
    assertArrayEquals(new byte[32], observation.objectId());
    assertArrayEquals(new byte[] {0x01, 0x02}, observation.payloadCbor());
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new LeiosObservationSession.Observation(
                "stable-v1",
                LeiosObservationSession.Kind.VOTE,
                OptionalLong.empty(),
                new byte[32],
                LeiosObservationSession.Encoding.CANONICAL_REENCODED,
                OptionalInt.empty(),
                new byte[] {1}));
  }

  @Test
  void observationNamesPerKindEncodingWithoutBlanketCanonicalClaim() {
    var names =
        java.util.Arrays.stream(LeiosObservationSession.Observation.class.getRecordComponents())
            .map(java.lang.reflect.RecordComponent::getName)
            .collect(java.util.stream.Collectors.toSet());
    assertTrue(names.contains("encoding"));
    assertTrue(names.contains("payloadCbor"));
    assertTrue(!names.contains("canonicalCbor"));
    assertTrue(!names.contains("rawCbor"));
  }

  @Test
  void opaqueTransactionPreservesPossiblyNonCanonicalReceivedBytes() {
    byte[] nonCanonical = {(byte) 0x9f, 0x01, (byte) 0xff};
    var observation =
        new LeiosObservationSession.Observation(
            LeiosObservationSession.EXPERIMENTAL_VERSION,
            LeiosObservationSession.Kind.TRANSACTION,
            OptionalLong.of(42),
            new byte[32],
            LeiosObservationSession.Encoding.OPAQUE_RECEIVED,
            OptionalInt.empty(),
            nonCanonical);

    nonCanonical[1] = 9;

    assertEquals(LeiosObservationSession.Encoding.OPAQUE_RECEIVED, observation.encoding());
    assertArrayEquals(new byte[] {(byte) 0x9f, 0x01, (byte) 0xff}, observation.payloadCbor());
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new LeiosObservationSession.Observation(
                LeiosObservationSession.EXPERIMENTAL_VERSION,
                LeiosObservationSession.Kind.TRANSACTION,
                OptionalLong.empty(),
                new byte[32],
                LeiosObservationSession.Encoding.CANONICAL_REENCODED,
                OptionalInt.empty(),
                new byte[] {1}));
  }

  @Test
  void deterministicSourceSurfacesCorruptionAndCloseWithoutDialing() throws Exception {
    AtomicInteger polls = new AtomicInteger();
    LeiosObservationSession.Source source =
        new LeiosObservationSession.Source() {
          private boolean closed;

          @Override
          public LeiosObservationSession.Item poll(Duration timeout) {
            polls.incrementAndGet();
            return closed
                ? new LeiosObservationSession.Item.Failure(
                    LeiosObservationSession.FailureKind.CLOSED, "closed")
                : new LeiosObservationSession.Item.Failure(
                    LeiosObservationSession.FailureKind.CORRUPTION, "bad cbor");
          }

          @Override
          public void close() {
            closed = true;
          }
        };

    try (LeiosObservationSession session = LeiosObservationSession.fromSource(source)) {
      LeiosObservationSession.ObservationException error =
          assertThrows(
              LeiosObservationSession.ObservationException.class,
              () -> session.poll(Duration.ZERO));
      assertEquals(LeiosObservationSession.FailureKind.CORRUPTION, error.kind());
    }
    try (LeiosObservationSession session = LeiosObservationSession.fromSource(source)) {
      session.close();
      LeiosObservationSession.ObservationException closed =
          assertThrows(
              LeiosObservationSession.ObservationException.class,
              () -> session.poll(Duration.ZERO));
      assertEquals(LeiosObservationSession.FailureKind.CLOSED, closed.kind());
      assertEquals(2, polls.get(), "poll after close must drain the source's explicit CLOSED item");
    }
  }

  @Test
  void settingsRejectUnboundedCreditAndQueueInputs() {
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new LeiosObservationSession.Settings(
                "peer", 3001, 164, 0, 64, Duration.ofSeconds(1), Duration.ofSeconds(1)));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new LeiosObservationSession.Settings(
                "peer", 3001, 164, 1, 0, Duration.ofSeconds(1), Duration.ofSeconds(1)));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new LeiosObservationSession.Settings(
                "peer",
                3001,
                164,
                1,
                Integer.MAX_VALUE,
                Duration.ofSeconds(1),
                Duration.ofSeconds(1)));
  }

  @Test
  void blockTxOffersFetchAtSlotZeroAndDuplicateFetchesAreBoundedPerSession() {
    LeiosObservationSession.OfferFetchPolicy policy =
        new LeiosObservationSession.OfferFetchPolicy(2);
    byte[] firstHash = filled(32, 1);
    LeiosBlockNotify.BlockTxsOffer first = new LeiosBlockNotify.BlockTxsOffer(firstHash, 3);

    LeiosObservationSession.OfferFetch firstFetch = policy.firstFetch(first).orElseThrow();

    assertTrue(firstFetch.observedSlot().isEmpty());
    assertEquals(0L, firstFetch.fetchSlot());
    assertArrayEquals(firstHash, firstFetch.objectId());
    assertTrue(policy.firstFetch(first).isEmpty(), "a duplicate must not redial LeiosFetch");

    policy.firstFetch(new LeiosBlockNotify.BlockOffer(11, filled(32, 2), 1)).orElseThrow();
    policy.firstFetch(new LeiosBlockNotify.BlockOffer(12, filled(32, 3), 1)).orElseThrow();
    assertEquals(2, policy.rememberedOffers(), "the per-session dedup window must stay bounded");
    assertFalse(
        policy.firstFetch(first).isEmpty(), "the oldest hash is fetchable after bounded eviction");
  }

  /**
   * Bean-local observer rule, no ledger rule (nothing to cite at the pin or in the relays): an
   * endorser block learned from a slot-less BlockTxsOffer is observed without a slot, and a later
   * BlockOffer for the same hash is still fetched, with its real announce slot.
   */
  @Test
  void blockOfferAfterBlockTxsOfferIsStillFetchedAtItsAnnounceSlot() {
    LeiosObservationSession.OfferFetchPolicy policy =
        new LeiosObservationSession.OfferFetchPolicy(8);
    byte[] hash = filled(32, 5);

    assertTrue(policy.firstFetch(new LeiosBlockNotify.BlockTxsOffer(hash, 3)).isPresent());
    LeiosObservationSession.OfferFetch second =
        policy.firstFetch(new LeiosBlockNotify.BlockOffer(9, hash, 1)).orElseThrow();
    assertEquals(java.util.OptionalLong.of(9), second.observedSlot());
    assertTrue(policy.firstFetch(new LeiosBlockNotify.BlockOffer(9, hash, 1)).isEmpty());

    EndorserBlock block = new EndorserBlock(List.of(new EndorserBlock.TxRef(filled(32, 1), 11)));
    List<LeiosObservationSession.Observation> slotless =
        LeiosObservationSession.blockObservations(
            java.util.OptionalLong.empty(),
            block.id(),
            new LeiosFetch.Block(block, List.of(filled(3, 7))));
    assertTrue(slotless.stream().allMatch(o -> o.slot().isEmpty()), "never a fabricated slot 0");
  }

  /**
   * Valid neighbour (bean-local observer rule, nothing to cite at the pin or in the relays): a
   * BlockOffer followed by the BlockTxsOffer that normally accompanies it for the same endorser
   * block yields the single slotted fetch; the slot-less offer is not fetched a second time.
   */
  @Test
  void blockTxsOfferAfterBlockOfferDoesNotFetchTwiceForTheSlot() {
    LeiosObservationSession.OfferFetchPolicy policy =
        new LeiosObservationSession.OfferFetchPolicy(8);
    byte[] hash = filled(32, 6);
    assertEquals(
        java.util.OptionalLong.of(4),
        policy
            .firstFetch(new LeiosBlockNotify.BlockOffer(4, hash, 1))
            .orElseThrow()
            .observedSlot());
    assertTrue(policy.firstFetch(new LeiosBlockNotify.BlockTxsOffer(hash, 1)).isEmpty());
    assertEquals(1, policy.rememberedOffers());
  }

  /**
   * Bean-local observer rule: a slot-less offer upgraded by a BlockOffer keeps one window entry,
   * and a batch holding both requests for one hash asks the peer for that hash once, slotted.
   */
  @Test
  void aBatchNeverRequestsOneHashTwiceAndKeepsTheSlottedRequest() {
    byte[] hash = filled(32, 8);
    LeiosObservationSession.OfferFetch slotless =
        new LeiosObservationSession.OfferFetch(java.util.OptionalLong.empty(), 0L, hash);
    LeiosObservationSession.OfferFetch slotted =
        new LeiosObservationSession.OfferFetch(java.util.OptionalLong.of(9), 9L, hash);
    byte[] other = filled(32, 9);
    LeiosObservationSession.OfferFetch otherFetch =
        new LeiosObservationSession.OfferFetch(java.util.OptionalLong.empty(), 0L, other);

    List<LeiosObservationSession.OfferFetch> collapsed =
        LeiosObservationSession.collapseByHash(List.of(slotless, otherFetch, slotted));

    assertEquals(2, collapsed.size());
    assertEquals(java.util.OptionalLong.of(9), collapsed.get(0).observedSlot());
    assertArrayEquals(hash, collapsed.get(0).objectId());
    assertArrayEquals(other, collapsed.get(1).objectId());
    assertEquals(
        java.util.OptionalLong.of(9),
        LeiosObservationSession.collapseByHash(List.of(slotted, slotless)).get(0).observedSlot());
  }

  /**
   * Bean-local observer rule: a block fetched for a slot-less offer is observed without a slot
   * (never slot 0), one fetched for a BlockOffer carries its announce slot, and a request the peer
   * did not answer is returned as unresolved.
   */
  @Test
  void resolvedBlocksCarryTheSlotOfTheirOfferAndNeverSlotZero() {
    EndorserBlock a = new EndorserBlock(List.of(new EndorserBlock.TxRef(filled(32, 1), 11)));
    EndorserBlock b = new EndorserBlock(List.of(new EndorserBlock.TxRef(filled(32, 2), 12)));
    EndorserBlock c = new EndorserBlock(List.of(new EndorserBlock.TxRef(filled(32, 3), 13)));
    List<LeiosObservationSession.OfferFetch> requests =
        List.of(
            new LeiosObservationSession.OfferFetch(java.util.OptionalLong.empty(), 0L, a.id()),
            new LeiosObservationSession.OfferFetch(java.util.OptionalLong.of(7), 7L, b.id()),
            new LeiosObservationSession.OfferFetch(java.util.OptionalLong.empty(), 0L, c.id()));
    List<LeiosObservationSession.Observation> seen = new java.util.ArrayList<>();

    List<LeiosObservationSession.OfferFetch> unresolved =
        LeiosObservationSession.resolveBlocks(
            requests,
            List.of(
                new LeiosFetch.Block(b, List.of(filled(3, 7))),
                new LeiosFetch.Block(a, List.of(filled(3, 7)))),
            seen::add);

    assertEquals(1, unresolved.size());
    assertArrayEquals(c.id(), unresolved.getFirst().objectId());
    assertEquals(4, seen.size());
    // b is answered first (EB + one tx), then a.
    assertEquals(java.util.OptionalLong.of(7), seen.get(0).slot());
    assertEquals(java.util.OptionalLong.of(7), seen.get(1).slot());
    assertTrue(seen.get(2).slot().isEmpty(), "slot-less offer must not be labelled slot 0");
    assertTrue(seen.get(3).slot().isEmpty(), "slot-less offer must not be labelled slot 0");
  }

  @Test
  void partialBlockFetchesRemainObservableWithoutRejectingTheEndorserBlock() {
    EndorserBlock block =
        new EndorserBlock(
            List.of(
                new EndorserBlock.TxRef(filled(32, 1), 11),
                new EndorserBlock.TxRef(filled(32, 2), 22)));

    List<LeiosObservationSession.Observation> observations =
        LeiosObservationSession.blockObservations(
            42, block.id(), new LeiosFetch.Block(block, List.of(filled(3, 7))));

    assertEquals(2, observations.size(), "one EB plus the one available transaction body");
    assertEquals(LeiosObservationSession.Kind.ENDORSER_BLOCK, observations.getFirst().kind());
    assertEquals(OptionalInt.of(1), observations.getFirst().fetchedTransactionCount());
    assertEquals(LeiosObservationSession.Kind.TRANSACTION, observations.get(1).kind());
    assertEquals(OptionalInt.empty(), observations.get(1).fetchedTransactionCount());
  }

  /**
   * CN38: a slot is an unsigned 64-bit wire word (network.base.cddl:23). A slot of 2^63 or more is
   * a negative Java long and was refused with an IllegalArgumentException that failed the session.
   */
  @Test
  void slotsAtOrAbove2Pow63AreAcceptedAsUnsignedWords() {
    for (long wireSlot : new long[] {Long.MIN_VALUE, -1L}) { // 2^63 and 2^64-1
      LeiosObservationSession.OfferFetchPolicy policy =
          new LeiosObservationSession.OfferFetchPolicy(4);
      LeiosObservationSession.OfferFetch fetch =
          policy.firstFetch(new LeiosBlockNotify.BlockOffer(wireSlot, filled(32, 4), 1)).orElseThrow();
      assertEquals(OptionalLong.of(wireSlot), fetch.observedSlot());
      assertEquals(wireSlot, fetch.fetchSlot());
      LeiosObservationSession.Observation observation =
          new LeiosObservationSession.Observation(
              LeiosObservationSession.EXPERIMENTAL_VERSION,
              LeiosObservationSession.Kind.OFFER,
              OptionalLong.of(wireSlot),
              filled(32, 4),
              LeiosObservationSession.Encoding.CANONICAL_REENCODED,
              OptionalInt.empty(),
              new byte[] {1});
      assertEquals(OptionalLong.of(wireSlot), observation.slot());
    }
  }

  /** (+) An ordinary slot is unchanged by CN38. */
  @Test
  void ordinarySlotsStillWork() {
    LeiosObservationSession.OfferFetchPolicy policy =
        new LeiosObservationSession.OfferFetchPolicy(4);
    assertEquals(
        OptionalLong.of(7),
        policy.firstFetch(new LeiosBlockNotify.BlockOffer(7, filled(32, 5), 1)).orElseThrow().observedSlot());
  }

  private static byte[] filled(int size, int value) {
    byte[] bytes = new byte[size];
    java.util.Arrays.fill(bytes, (byte) value);
    return bytes;
  }
}
