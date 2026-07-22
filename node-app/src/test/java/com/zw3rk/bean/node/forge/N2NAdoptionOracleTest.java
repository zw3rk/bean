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
package com.zw3rk.bean.node.forge;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.node.forge.N2NAdoptionOracle.PeerObservation;
import com.zw3rk.bean.node.forge.N2NAdoptionOracle.Prober;
import com.zw3rk.bean.node.relay.RelayFleetHealthMain.Target;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for the N2N adoption oracle — the wire-native replacement for the Koios/KleioScan HTTP
 * oracles. It asks live network peers, over one ChainSync {@code findIntersect} per forged block,
 * "is this block on your selected chain?" and aggregates a quorum verdict.
 *
 * <p>The tests exercise the two pure surfaces with no network I/O:
 *
 * <ul>
 *   <li>{@link N2NAdoptionOracle#classify} — the quorum aggregation, including the <b>asymmetric
 *       fail-soft</b> contract inherited from {@link AdoptionStatus}: never a false {@code
 *       ORPHANED}. A single peer that still holds the block blocks an orphan verdict; a
 *       possibly-windowed peer's miss on a too-deep block is ignored; and any ambiguity (split
 *       votes, not-seen-yet, too few witnesses, shallow depth) resolves to {@code UNKNOWN}.
 *   <li>{@link N2NAdoptionOracle#verdict} driven by an injected {@link Prober} — the slot lookup,
 *       hash parsing, and end-to-end mapping from peer observations to a verdict.
 * </ul>
 */
final class N2NAdoptionOracleTest {

  private static final int MIN_CONF = 3; // ADOPTED needs the block buried >= 3 deep on a peer
  private static final long ORPHAN_GAP = 3; // ORPHANED needs peers >= 3 past its height without it
  private static final long MAX_DEPTH =
      10_000; // not-found is orphan-evidence only within this depth
  private static final int MIN_REACHABLE = 1; // at least one witness must answer

  private static PeerObservation found(long peerTip) {
    return new PeerObservation(true, true, peerTip);
  }

  private static PeerObservation notFound(long peerTip) {
    return new PeerObservation(true, false, peerTip);
  }

  private static final PeerObservation UNREACHABLE = new PeerObservation(false, false, -1);

  // --------------------------------------------------------------------------------------- //
  // classify() — the pure quorum heart                                                       //
  // --------------------------------------------------------------------------------------- //

  @Test
  void quorumHoldsBlockDeeply_isAdopted() {
    // Both reachable peers carry block 100 with their tips well past it (depth 5 >= 3).
    AdoptionStatus s =
        N2NAdoptionOracle.classify(
            100, List.of(found(105), found(107)), MIN_CONF, ORPHAN_GAP, MAX_DEPTH, MIN_REACHABLE);
    assertEquals(AdoptionStatus.ADOPTED, s);
  }

  @Test
  void quorumMovedPastWithoutBlock_isOrphaned() {
    // Neither peer holds block 100 and both are >= 3 blocks past that height on another chain.
    AdoptionStatus s =
        N2NAdoptionOracle.classify(
            100,
            List.of(notFound(104), notFound(106)),
            MIN_CONF,
            ORPHAN_GAP,
            MAX_DEPTH,
            MIN_REACHABLE);
    assertEquals(AdoptionStatus.ORPHANED, s);
  }

  @Test
  void foundButShallow_isUnknown_notAdopted() {
    // The peer has the block but it is still its tip (depth 0 < 3) — not settled enough to trust.
    AdoptionStatus s =
        N2NAdoptionOracle.classify(
            100, List.of(found(100), found(101)), MIN_CONF, ORPHAN_GAP, MAX_DEPTH, MIN_REACHABLE);
    assertEquals(AdoptionStatus.UNKNOWN, s);
  }

  @Test
  void notFoundButPeerNotYetPast_isUnknown_notOrphaned() {
    // Peers do not have block 100 yet but their tips are only at/just below its height — this is
    // "not seen yet", NOT an orphan. Must be UNKNOWN (the not-seen-yet ambiguity).
    AdoptionStatus s =
        N2NAdoptionOracle.classify(
            100,
            List.of(notFound(100), notFound(101)),
            MIN_CONF,
            ORPHAN_GAP,
            MAX_DEPTH,
            MIN_REACHABLE);
    assertEquals(AdoptionStatus.UNKNOWN, s);
  }

  @Test
  void notFoundButTooDeep_isUnknown_notOrphaned() {
    // A possibly-windowed peer is far past the block (depth 50_000 > MAX_DEPTH) and does not hold
    // it — but that deep it may simply not retain the block, so the miss is uninformative. Must NOT
    // be a false ORPHANED. (This is the windowed-relay guard a live probe surfaced.)
    AdoptionStatus s =
        N2NAdoptionOracle.classify(
            100,
            List.of(notFound(50_100), notFound(50_100)),
            MIN_CONF,
            ORPHAN_GAP,
            MAX_DEPTH,
            MIN_REACHABLE);
    assertEquals(AdoptionStatus.UNKNOWN, s);
  }

  @Test
  void splitVote_oneHolds_neverFalseOrphan() {
    // One peer still holds the block, one is well past without it. A held block must veto ORPHANED.
    AdoptionStatus s =
        N2NAdoptionOracle.classify(
            100,
            List.of(found(110), notFound(110)),
            MIN_CONF,
            ORPHAN_GAP,
            MAX_DEPTH,
            MIN_REACHABLE);
    assertEquals(AdoptionStatus.UNKNOWN, s);
  }

  @Test
  void anyPeerHoldsBlock_blocksOrphan_evenIfMinorityFound() {
    // 1 of 3 holds it, 2 are past without it. anyHolds=true ⇒ ORPHANED is vetoed ⇒ UNKNOWN.
    AdoptionStatus s =
        N2NAdoptionOracle.classify(
            100,
            List.of(found(120), notFound(120), notFound(120)),
            MIN_CONF,
            ORPHAN_GAP,
            MAX_DEPTH,
            MIN_REACHABLE);
    assertEquals(AdoptionStatus.UNKNOWN, s);
  }

  @Test
  void tooFewReachable_isUnknown() {
    // Only unreachable peers — no witnesses, cannot conclude anything.
    AdoptionStatus s =
        N2NAdoptionOracle.classify(
            100,
            List.of(UNREACHABLE, UNREACHABLE),
            MIN_CONF,
            ORPHAN_GAP,
            MAX_DEPTH,
            /* minReachable */ 1);
    assertEquals(AdoptionStatus.UNKNOWN, s);
  }

  @Test
  void belowMinReachableThreshold_isUnknown() {
    // One reachable peer holds it deeply, but the caller demands >= 2 witnesses.
    AdoptionStatus s =
        N2NAdoptionOracle.classify(
            100,
            List.of(found(110), UNREACHABLE),
            MIN_CONF,
            ORPHAN_GAP,
            MAX_DEPTH,
            /* minReachable */ 2);
    assertEquals(AdoptionStatus.UNKNOWN, s);
  }

  @Test
  void singleAuthoritativePeerHoldsDeeply_isAdopted() {
    // With minReachable=1 a lone reachable peer that buries the block is a majority of 1 → ADOPTED.
    AdoptionStatus s =
        N2NAdoptionOracle.classify(
            100,
            List.of(found(110), UNREACHABLE),
            MIN_CONF,
            ORPHAN_GAP,
            MAX_DEPTH,
            /* minReachable */ 1);
    assertEquals(AdoptionStatus.ADOPTED, s);
  }

  // --------------------------------------------------------------------------------------- //
  // verdict() — slot lookup + hash parse + probe, via an injected Prober                     //
  // --------------------------------------------------------------------------------------- //

  private static final String HASH_HEX =
      "aabbccddeeff00112233445566778899aabbccddeeff00112233445566778899";

  private static final List<Target> PEERS =
      List.of(
          new Target("leios", "peer1.example", 3001, 164),
          new Target("leios", "peer2.example", 3001, 164));

  private static N2NAdoptionOracle oracle(Map<Long, Long> blockNoToSlot, Prober prober) {
    return new N2NAdoptionOracle(
        PEERS, blockNoToSlot, prober, MIN_CONF, ORPHAN_GAP, MAX_DEPTH, MIN_REACHABLE);
  }

  @Test
  void verdict_allPeersHoldBlock_isAdopted() {
    // Every peer reports IntersectFound at the offered point, tip well past the block.
    N2NAdoptionOracle o = oracle(Map.of(69349L, 1_836_727L), (peer, point) -> found(69349L + 10));
    assertEquals(AdoptionStatus.ADOPTED, o.verdict(69349L, HASH_HEX));
  }

  @Test
  void verdict_peersMovedPast_isOrphaned() {
    N2NAdoptionOracle o =
        oracle(Map.of(69349L, 1_836_727L), (peer, point) -> notFound(69349L + 10));
    assertEquals(AdoptionStatus.ORPHANED, o.verdict(69349L, HASH_HEX));
  }

  @Test
  void verdict_unknownBlockNo_isUnknown() {
    // No slot for this blockNo ⇒ cannot build a Point ⇒ fail-soft UNKNOWN, no probe attempted.
    Prober boom =
        (peer, point) -> {
          throw new AssertionError("prober must not be called when the slot is unknown");
        };
    assertEquals(AdoptionStatus.UNKNOWN, oracle(Map.of(), boom).verdict(69349L, HASH_HEX));
  }

  @Test
  void verdict_blankHash_isUnknown() {
    Prober boom =
        (peer, point) -> {
          throw new AssertionError("prober must not be called for a blank hash");
        };
    assertEquals(AdoptionStatus.UNKNOWN, oracle(Map.of(69349L, 1L), boom).verdict(69349L, "  "));
  }

  @Test
  void verdict_offersTheForgedBlocksPoint() {
    // The oracle must offer Point[slot, hash] built from the CSV slot + forged hash — that exact
    // point is what findIntersect membership hinges on.
    long slot = 1_836_727L;
    Prober assertingProber =
        (peer, point) -> {
          assertEquals(slot, point.slotNo(), "offered point must carry the CSV slot");
          assertEquals(HASH_HEX, HexFormat.of().formatHex(point.hash()), "offered point hash");
          return found(69349L + 100); // peer tip (blockNo) well past the forged block ⇒ deep
        };
    // 0x prefix + case are tolerated by the hash parse.
    assertEquals(
        AdoptionStatus.ADOPTED,
        oracle(Map.of(69349L, slot), assertingProber).verdict(69349L, "0x" + HASH_HEX));
  }
}
