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
package com.zw3rk.bean.index.leios;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * The off-chain EB-layer projection (plan §5 B.2): apply normalized EBs/votes/tx-bodies and assert
 * the {@code queryLeios/*} answers — EBs-at-slot, votes-for-EB, voter participation histograms —
 * and that re-delivery is idempotent (deduped by {@code ebHash} / {@code (ebHash, voterId)}), and
 * that the gated EB-tx decode rate accounts {@code decodedTxs/totalTxs} correctly (rules 4/8).
 */
final class LeiosEbIndexTest {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    java.util.Arrays.fill(a, (byte) b);
    return a;
  }

  private static EbRecord eb(byte[] hash, long slot, int refs, long bytes) {
    return new EbRecord(hash, slot, refs, bytes, slot);
  }

  private static EbTxRefs refs(byte[] ebHash, byte[]... txHashes) {
    return new EbTxRefs(ebHash, List.of(txHashes));
  }

  private static VoteRecord vote(byte[] ebHash, int voterId, long slot) {
    return new VoteRecord(ebHash, voterId, slot, filled(48, 0x01), true);
  }

  // --- apply → query ------------------------------------------------------------------------

  @Test
  void indexesEndorserBlocksBySlot() {
    LeiosEbIndex idx = new LeiosEbIndex();
    byte[] eb1 = filled(32, 0x11);
    byte[] eb2 = filled(32, 0x12);
    byte[] eb3 = filled(32, 0x13);

    idx.onEb(eb(eb1, 100, 2, 300), refs(eb1, filled(32, 0xA1), filled(32, 0xA2)));
    idx.onEb(eb(eb2, 100, 1, 50), refs(eb2, filled(32, 0xA3)));
    idx.onEb(eb(eb3, 200, 0, 0), refs(eb3));

    assertEquals(3, idx.ebCount());
    assertEquals(2, idx.endorserBlocksAt(100).size(), "two EBs at slot 100, in arrival order");
    assertEquals(1, idx.endorserBlocksAt(200).size());
    assertTrue(idx.endorserBlocksAt(999).isEmpty(), "no EBs at an unseen slot");

    EbTxRefs r1 = idx.ebTxRefs(eb1).orElseThrow();
    assertEquals(2, r1.size());
    assertTrue(idx.ebTxRefs(filled(32, 0x99)).isEmpty(), "no refs for an unknown EB");
  }

  @Test
  void recordsAndQueriesVotesForAnEb() {
    LeiosEbIndex idx = new LeiosEbIndex();
    byte[] ebHash = filled(32, 0x21);
    idx.onEb(eb(ebHash, 10, 0, 0), refs(ebHash));

    idx.onVotes(List.of(vote(ebHash, 1, 10), vote(ebHash, 2, 10), vote(ebHash, 3, 10)));

    assertEquals(3, idx.votesFor(ebHash).size());
    assertTrue(idx.votesFor(filled(32, 0x99)).isEmpty(), "no votes for an unknown EB");
  }

  @Test
  void buildsVoterParticipationHistogramOverASlotRange() {
    LeiosEbIndex idx = new LeiosEbIndex();
    byte[] ebA = filled(32, 0x31); // slot 100
    byte[] ebB = filled(32, 0x32); // slot 150
    byte[] ebC = filled(32, 0x33); // slot 300 (out of the queried range)
    idx.onEb(eb(ebA, 100, 0, 0), refs(ebA));
    idx.onEb(eb(ebB, 150, 0, 0), refs(ebB));
    idx.onEb(eb(ebC, 300, 0, 0), refs(ebC));

    // voter 1 votes for A and B; voter 2 votes for A only; voter 3 votes for C (out of range).
    idx.onVotes(List.of(vote(ebA, 1, 100), vote(ebA, 2, 100)));
    idx.onVotes(List.of(vote(ebB, 1, 150)));
    idx.onVotes(List.of(vote(ebC, 3, 300)));

    Map<Integer, Long> hist = idx.voterParticipation(100, 200);
    assertEquals(2L, hist.get(1), "voter 1 voted for both in-range EBs (A, B)");
    assertEquals(1L, hist.get(2), "voter 2 voted for one in-range EB (A)");
    assertFalse(hist.containsKey(3), "voter 3 only voted for an out-of-range EB");
  }

  // --- idempotent re-delivery ---------------------------------------------------------------

  @Test
  void dedupesRedeliveredEndorserBlocksByHash() {
    LeiosEbIndex idx = new LeiosEbIndex();
    byte[] ebHash = filled(32, 0x41);

    idx.onEb(eb(ebHash, 100, 2, 300), refs(ebHash, filled(32, 0xA1), filled(32, 0xA2)));
    // re-delivery of the same EB hash (the relay seeds late subscribers) — must collapse.
    idx.onEb(eb(ebHash, 100, 2, 300), refs(ebHash, filled(32, 0xA1), filled(32, 0xA2)));

    assertEquals(1, idx.ebCount(), "duplicate EB hash collapses to one record");
    assertEquals(1, idx.endorserBlocksAt(100).size(), "and is listed once at its slot");
  }

  @Test
  void dedupesRedeliveredVotesByEbHashAndVoter() {
    LeiosEbIndex idx = new LeiosEbIndex();
    byte[] ebHash = filled(32, 0x51);
    idx.onEb(eb(ebHash, 10, 0, 0), refs(ebHash));

    idx.onVotes(List.of(vote(ebHash, 7, 10)));
    idx.onVotes(List.of(vote(ebHash, 7, 10))); // same (ebHash, voterId) re-delivered
    idx.onVotes(List.of(vote(ebHash, 8, 10))); // a distinct voter

    assertEquals(2, idx.votesFor(ebHash).size(), "(ebHash, voterId) dedupes; voter 7 counted once");
    assertEquals(1L, idx.voterParticipation(0, 100).get(7), "voter 7 participates once, not twice");
  }

  // --- gated EB-tx decode-rate accounting ---------------------------------------------------

  @Test
  void accountsZeroOfNForSyntheticNonConwayTxBodies() {
    LeiosEbIndex idx = new LeiosEbIndex();
    byte[] ebHash = filled(32, 0x61);
    idx.onEb(eb(ebHash, 10, 3, 0), refs(ebHash));

    // The prototype's EB tx bodies are synthetic load — they hash-verify but do NOT parse as Conway
    // transactions. Feeding garbage must never throw, and the rate must read 0/N.
    List<byte[]> synthetic = List.of(filled(40, 0xDE), filled(12, 0xAD), new byte[] {0x00});
    idx.onEbTxs(ebHash, synthetic);

    LeiosEbIndex.DecodeRate rate = idx.decodeRate(ebHash).orElseThrow();
    assertEquals(0, rate.decodedTxs(), "no synthetic body parses as Conway");
    assertEquals(3, rate.totalTxs(), "all N bodies are accounted for");
  }

  @Test
  void accountsOneOfOneForARealConwayTxBody() {
    LeiosEbIndex idx = new LeiosEbIndex();
    byte[] ebHash = filled(32, 0x71);
    idx.onEb(eb(ebHash, 10, 1, 0), refs(ebHash));

    idx.onEbTxs(ebHash, List.of(minimalConwayTx()));

    LeiosEbIndex.DecodeRate rate = idx.decodeRate(ebHash).orElseThrow();
    assertEquals(1, rate.decodedTxs(), "a real Conway tx decodes");
    assertEquals(1, rate.totalTxs());
  }

  @Test
  void accountsMixedDecodeRateAndNeverThrows() {
    LeiosEbIndex idx = new LeiosEbIndex();
    byte[] ebHash = filled(32, 0x72);
    idx.onEb(eb(ebHash, 10, 2, 0), refs(ebHash));

    idx.onEbTxs(ebHash, List.of(minimalConwayTx(), filled(20, 0xBE)));

    LeiosEbIndex.DecodeRate rate = idx.decodeRate(ebHash).orElseThrow();
    assertEquals(1, rate.decodedTxs(), "one of two parses as Conway");
    assertEquals(2, rate.totalTxs());
  }

  @Test
  void noDecodeRateUntilTxBodiesArrive() {
    LeiosEbIndex idx = new LeiosEbIndex();
    byte[] ebHash = filled(32, 0x81);
    idx.onEb(eb(ebHash, 10, 1, 100), refs(ebHash, filled(32, 0xC0)));

    assertTrue(idx.decodeRate(ebHash).isEmpty(), "no rate before any tx bodies are fetched");
  }

  // --- retention-bounded storage (plan §5 B.3) ----------------------------------------------

  @Test
  void evictsEndorserBlocksOlderThanTheRetentionWindow() {
    // Keep the last 100 slots. EBs at 100 and 150 are in window; advancing the high-water to 300
    // makes the cutoff 300-100=200, so the slot-100 and slot-150 EBs fall out and are evicted.
    LeiosEbIndex idx = new LeiosEbIndex(100);
    byte[] old1 = filled(32, 0x11); // slot 100
    byte[] old2 = filled(32, 0x12); // slot 150
    byte[] keep = filled(32, 0x13); // slot 300 (advances the high-water)
    idx.onEb(eb(old1, 100, 1, 10), refs(old1, filled(32, 0xA1)));
    idx.onEb(eb(old2, 150, 1, 10), refs(old2, filled(32, 0xA2)));
    assertEquals(2, idx.ebCount(), "both old EBs present before the window advances");

    idx.onEb(eb(keep, 300, 0, 0), refs(keep));

    assertEquals(1, idx.ebCount(), "the two EBs older than (300-100) are evicted");
    assertTrue(idx.endorserBlocksAt(100).isEmpty(), "slot 100 evicted from the slot index");
    assertTrue(idx.endorserBlocksAt(150).isEmpty(), "slot 150 evicted from the slot index");
    assertEquals(1, idx.endorserBlocksAt(300).size(), "the in-window EB remains queryable");
    assertTrue(idx.ebTxRefs(old1).isEmpty(), "evicted EB's tx-refs are gone");
    assertTrue(idx.ebTxRefs(keep).isPresent(), "the kept EB's tx-refs remain");
  }

  @Test
  void evictionAlsoDropsVotesAndDecodeRateOfExpiredEbs() {
    LeiosEbIndex idx = new LeiosEbIndex(50);
    byte[] old = filled(32, 0x21); // slot 100
    byte[] keep = filled(32, 0x22); // slot 200 (cutoff 200-50=150 → slot-100 EB expires)
    idx.onEb(eb(old, 100, 1, 10), refs(old, filled(32, 0xB0)));
    idx.onVotes(List.of(vote(old, 7, 100), vote(old, 8, 100)));
    idx.onEbTxs(old, List.of(filled(16, 0xCC)));
    assertEquals(2, idx.votesFor(old).size());
    assertTrue(idx.decodeRate(old).isPresent());

    idx.onEb(eb(keep, 200, 0, 0), refs(keep));

    assertEquals(0, idx.ebCount() - 1, "only the kept EB remains"); // ebCount()==1
    assertTrue(idx.votesFor(old).isEmpty(), "the expired EB's votes are evicted");
    assertTrue(idx.decodeRate(old).isEmpty(), "the expired EB's decode rate is evicted");
    assertFalse(
        idx.voterParticipation(0, 1_000).containsKey(7),
        "evicted votes no longer count toward participation");
  }

  @Test
  void retainsEverythingWhenUnbounded() {
    LeiosEbIndex idx = new LeiosEbIndex(LeiosEbIndex.UNBOUNDED);
    assertEquals(0, idx.retentionSlots(), "0 == unbounded");
    byte[] a = filled(32, 0x31); // slot 1
    byte[] b = filled(32, 0x32); // slot 1_000_000 (far past any default window)
    idx.onEb(eb(a, 1, 0, 0), refs(a));
    idx.onEb(eb(b, 1_000_000, 0, 0), refs(b));

    assertEquals(2, idx.ebCount(), "unbounded keeps the ancient EB even after a huge slot jump");
    assertEquals(1, idx.endorserBlocksAt(1).size());
  }

  @Test
  void exactlyWindowEdgeIsRetained() {
    // cutoff = highWater - retention; only EBs strictly below the cutoff are evicted, so an EB at
    // exactly (highWater - retention) is kept.
    LeiosEbIndex idx = new LeiosEbIndex(100);
    byte[] edge = filled(32, 0x41); // slot 100
    byte[] head = filled(32, 0x42); // slot 200 → cutoff = 100; slot 100 is NOT below 100
    idx.onEb(eb(edge, 100, 0, 0), refs(edge));
    idx.onEb(eb(head, 200, 0, 0), refs(head));

    assertEquals(2, idx.ebCount(), "an EB exactly on the window edge is retained");
    assertEquals(1, idx.endorserBlocksAt(100).size());
  }

  @Test
  void rejectsNegativeRetention() {
    org.junit.jupiter.api.Assertions.assertThrows(
        IllegalArgumentException.class, () -> new LeiosEbIndex(-1));
  }

  /**
   * A minimal well-formed standalone Conway transaction {@code [body, witness_set, valid, null]}
   * (the shape {@code ConwayTx.decodeTransaction} accepts; mirrors {@code ConwayTxTest}).
   */
  private static byte[] minimalConwayTx() {
    byte[] body =
        new CborWriter()
            .writeMapHeader(3)
            .writeUInt(0) // inputs
            .writeTag(258)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(filled(32, 0xAB))
            .writeUInt(0)
            .writeUInt(1) // outputs
            .writeArrayHeader(1)
            .writeMapHeader(2)
            .writeUInt(0)
            .writeBytes(filled(29, 0x00))
            .writeUInt(1)
            .writeUInt(1_000_000)
            .writeUInt(2) // fee
            .writeUInt(170_000)
            .toByteArray();
    byte[] wits = new CborWriter().writeMapHeader(0).toByteArray();
    return new CborWriter()
        .writeArrayHeader(4)
        .writeEncoded(body)
        .writeEncoded(wits)
        .writeBool(true)
        .writeNull()
        .toByteArray();
  }
}
