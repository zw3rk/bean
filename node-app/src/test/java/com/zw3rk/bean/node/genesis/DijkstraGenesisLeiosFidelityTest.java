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
package com.zw3rk.bean.node.genesis;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.leios.LeiosParams;
import com.zw3rk.bean.consensus.leios.LeiosVoteTiming;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.node.leios.LeiosParamsSchedule;
import com.zw3rk.bean.node.leios.LeiosProducerService;
import java.io.InputStream;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

/**
 * LEIOS-W51 BF-2: the Leios genesis timing parameters reach {@link LeiosParams} with full fidelity,
 * and every window bean derives from them is the one upstream derives.
 *
 * <p>Upstream at the pins of cardano-node {@code 11.3.0.164} (cardano-ledger {@code df9c58053},
 * ouroboros-consensus {@code e77b540d0}): the three periods are {@code Milliseconds32} and are
 * applied as wall-clock durations, never rounded — votes open {@code 3·L_hdr} after the announcing
 * slot's onset, the cast round closes {@code L_vote} later, and a vote counts until {@code 3·L_hdr
 * + L_vote + L_diff} ({@code leiosVoteWindow}, {@code newVoteRound}). The one millisecond-to-slot
 * conversion is {@code minCertificationSlot}: a single ceiling over that total. The quorum
 * threshold is a {@code UnitInterval}, the exact reduced rational of the genesis decimal, and a
 * decimal past 19 places is refused, not rounded.
 *
 * <p>The node-gym S4 scenario synthesises {@code 999 / 9999 / 7000} ms and {@code τ = 0.99}; its
 * oracle closes the vote window at {@code 3·999 + 9999 = 12996} ms. The live magic-164 genesis
 * ({@code 1000 / 4000 / 7000} ms, {@code τ = 0.75}, {@code N_c = 900}; the {@code musashi-w49}
 * fixture carries the same Leios values) must keep exactly the parameters it had before.
 */
final class DijkstraGenesisLeiosFidelityTest {

  private static final long SLOT_MS = 1000;
  private static final long SIZE_RB = 90_112;

  private static String fixture(String name) throws Exception {
    try (InputStream in =
        DijkstraGenesisLeiosFidelityTest.class.getResourceAsStream("/genesis/" + name)) {
      if (in == null) {
        throw new IllegalStateException("fixture /genesis/" + name + " not found");
      }
      return new String(in.readAllBytes(), StandardCharsets.UTF_8);
    }
  }

  /** The live W49 genesis with its Leios timing and quorum keys replaced. */
  private static DijkstraGenesis withLeios(
      long announceMs, long voteMs, long diffuseMs, long committee, String quorum)
      throws Exception {
    String json = fixture("musashi-w49/dijkstra-genesis.json");
    json = replace(json, "leiosAnnouncementPeriodLength", Long.toString(announceMs));
    json = replace(json, "leiosVotePeriodLength", Long.toString(voteMs));
    json = replace(json, "leiosDiffusionPeriodLength", Long.toString(diffuseMs));
    json = replace(json, "leiosCommitteeSize", Long.toString(committee));
    json = replace(json, "leiosQuorumStakeThreshold", quorum);
    return DijkstraGenesis.parse(json);
  }

  private static String replace(String json, String key, String value) {
    String out = json.replaceFirst("\"" + key + "\":\\s*[0-9.eE+-]+", "\"" + key + "\": " + value);
    if (out.equals(json) && !json.contains("\"" + key + "\": " + value)) {
      throw new IllegalStateException("fixture has no numeric '" + key + "'");
    }
    return out;
  }

  /** The S4 genesis: 999 / 9999 / 7000 ms, N_c = 3, τ = 0.99. */
  private static DijkstraGenesis s4() throws Exception {
    return withLeios(999, 9999, 7000, 3, "0.99");
  }

  /** (+) The raw S4 genesis values survive into LeiosParams unrounded. */
  @Test
  void s4GenesisValuesSurviveIntoLeiosParams() throws Exception {
    LeiosParams p = s4().leiosParams(SLOT_MS, SIZE_RB);
    assertEquals(999, p.announcementPeriodMs());
    assertEquals(9999, p.votePeriodMs());
    assertEquals(7000, p.diffusionPeriodMs());
    assertEquals(99, p.tauNum(), "τ = 0.99 is exactly 99/100");
    assertEquals(100, p.tauDen());
    assertEquals(3, p.committeeSize());
  }

  /**
   * (+) The derived windows are upstream's, to the millisecond: open at +2997 ms (not the +3000 a
   * one-slot L_hdr would give), cast until +12996 ms (the S4 oracle's voteWindowCloseMs; not
   * +13000), counted until +19996 ms, and the certificate no earlier than ⌈19996/1000⌉ = 20 slots.
   */
  @Test
  void s4DerivedWindowsMatchUpstream() throws Exception {
    LeiosParams p = s4().leiosParams(SLOT_MS, SIZE_RB);
    LeiosVoteTiming t = p.voteTiming();
    assertEquals(2997, t.voteOpensMs());
    assertEquals(12_996, t.deadlineOffsetMs());
    assertEquals(19_996, p.voteUntilOffsetMs());
    assertEquals(20, p.minCertificationGap());

    long onset = 1_000_000;
    assertFalse(t.open(onset, onset + 2996), "the equivocation wait is 2997 ms, not 2 or 3 slots");
    assertTrue(t.open(onset, onset + 2997));
    assertTrue(t.within(onset, onset + 12_996), "the deadline instant itself is in time");
    assertTrue(t.tooLate(onset, onset + 12_997), "one millisecond after it is TooLate");
  }

  /**
   * (+) A diffusion period that is not a whole number of slots is kept exactly and decides the gap
   * as one ceiling over the total; the bean-internal slot count rounds up separately.
   */
  @Test
  void nonWholeDiffusionPeriodIsKeptExactly() throws Exception {
    LeiosParams p = withLeios(999, 9999, 7001, 3, "0.99").leiosParams(SLOT_MS, SIZE_RB);
    assertEquals(7001, p.diffusionPeriodMs());
    assertEquals(8, p.lDiff(), "the internal slot count rounds up");
    assertEquals(19_997, p.voteUntilOffsetMs());
    assertEquals(20, p.minCertificationGap(), "⌈19997 / 1000⌉");
  }

  /** (+) The gap is the ceiling of the total, not the sum of the per-period ceilings (17). */
  @Test
  void certificationGapIsOneCeilingOverTheTotal() throws Exception {
    LeiosParams p = withLeios(1500, 4000, 7000, 3, "0.75").leiosParams(SLOT_MS, SIZE_RB);
    assertEquals(3 * p.lHdr() + p.lVote() + p.lDiff(), 17);
    assertEquals(16, p.minCertificationGap(), "⌈(4500 + 4000 + 7000) / 1000⌉ = ⌈15.5⌉");
  }

  /** (+) The production path (the schedule, then the seating rebuild) keeps the exact values. */
  @Test
  void scheduleAndSeatingKeepTheExactValues() throws Exception {
    DijkstraGenesis g = withLeios(999, 9999, 7001, 3, "0.99");
    LeiosParams direct = g.leiosParams(SLOT_MS, SIZE_RB);
    LeiosParams scheduled =
        new LeiosParamsSchedule(g.leios().orElseThrow(), SLOT_MS, SIZE_RB, LeiosPrototype.W49)
            .paramsFor(0);
    assertEquals(direct, scheduled);

    LeiosParams captured = withLeios(999, 9999, 7001, 5, "0.99").leiosParams(SLOT_MS, SIZE_RB);
    LeiosParams seated = LeiosProducerService.seatingParamsFor(scheduled, captured);
    assertEquals(5, seated.committeeSize());
    assertEquals(999, seated.announcementPeriodMs());
    assertEquals(9999, seated.votePeriodMs());
    assertEquals(7001, seated.diffusionPeriodMs(), "not rebuilt from lDiff = 8 slots");
    assertEquals(scheduled.withCommitteeSize(5), seated);
  }

  /** (+) The operator banner states the applied milliseconds, not the rounded slot counts. */
  @Test
  void bannerStatesTheAppliedMilliseconds() throws Exception {
    String banner = s4().describe(SLOT_MS, SIZE_RB);
    assertTrue(banner.contains("L_hdr=999 L_vote=9999 L_diff=7000 ms"), banner);
    assertTrue(banner.contains("votes open +2997 ms"), banner);
    assertTrue(banner.contains("cast until +12996 ms"), banner);
    assertTrue(banner.contains("counted until +19996 ms"), banner);
    assertTrue(banner.contains("τ=99/100"), banner);
    assertTrue(banner.contains("cert gap=⌈19996/1000⌉=20 slots @ 1000 ms/slot"), banner);
    assertFalse(banner.contains("L_hdr=1 "), banner);
  }

  /** (+) A 19-decimal τ is read exactly: its denominator 10^19 is a legal Word64 term. */
  @Test
  void nineteenDecimalQuorumIsReadExactly() throws Exception {
    Ratio q =
        withLeios(1000, 4000, 7000, 3, "0.9900000000000000001")
            .leios()
            .orElseThrow()
            .quorumThreshold();
    assertEquals(new BigInteger("9900000000000000001"), q.numerator());
    assertEquals(BigInteger.TEN.pow(19), q.denominator());
  }

  /** (-) Past 19 decimals upstream refuses the genesis ("too precise"); so does bean. */
  @Test
  void quorumPastNineteenDecimalsIsRefused() {
    IllegalArgumentException e =
        assertThrows(
            IllegalArgumentException.class,
            () -> withLeios(1000, 4000, 7000, 3, "0.99000000000000000001"));
    assertTrue(e.getMessage().contains("19 decimals"), e.getMessage());
  }

  /**
   * (+) Invariance: the live magic-164 genesis yields exactly the LeiosParams it yielded before
   * BF-2 — every pre-existing component pinned, and equal to the slot-shaped record whose diffusion
   * period is {@code lDiff · slotLength} = 7000 ms, i.e. the new component adds no difference.
   */
  @Test
  void liveMagic164GenesisKeepsItsLeiosParams() throws Exception {
    DijkstraGenesis live = DijkstraGenesis.parse(fixture("musashi-w49/dijkstra-genesis.json"));
    LeiosParams p = live.leiosParams(SLOT_MS, SIZE_RB);
    assertEquals(1, p.lHdr());
    assertEquals(4, p.lVote());
    assertEquals(7, p.lDiff());
    assertEquals(SIZE_RB, p.sizeRb());
    assertEquals(40_000, p.sizeEb());
    assertEquals(260_000, p.sizeEbTx());
    assertEquals(1, p.sigmaCNum());
    assertEquals(1, p.sigmaCDen());
    assertEquals(3, p.tauNum());
    assertEquals(4, p.tauDen());
    assertEquals(900, p.committeeSize());
    assertEquals(14, p.minCertificationGap());
    assertEquals(1000, p.slotLengthMs());
    assertEquals(40_000, p.enactedSizeEb());
    assertEquals(1000, p.announcementPeriodMs());
    assertEquals(4000, p.votePeriodMs());
    assertEquals(7000, p.diffusionPeriodMs());
    assertEquals(new LeiosVoteTiming(3000, 4000), p.voteTiming());
    assertEquals(
        new LeiosParams(
            1, 4, 7, SIZE_RB, 40_000, 260_000, 1, 1, 3, 4, 900, 14, 1000, 40_000, 1000, 4000),
        p);
    assertEquals(
        p,
        new LeiosParamsSchedule(live.leios().orElseThrow(), SLOT_MS, SIZE_RB, live.prototype())
            .paramsFor(0));
  }
}
