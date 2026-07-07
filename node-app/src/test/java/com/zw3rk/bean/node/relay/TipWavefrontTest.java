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
package com.zw3rk.bean.node.relay;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.node.relay.TipWavefront.Arrival;
import com.zw3rk.bean.node.relay.TipWavefront.BlockWavefront;
import com.zw3rk.bean.node.relay.TipWavefront.Observation;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link TipWavefront} — the align/render half of the tip-diffusion wavefront
 * (TW-1). Synthetic {@code [tip-arrival]} observations from several machines for the SAME block
 * hashes are aligned into a per-block wavefront; the expected arrival-per-machine, inter-machine
 * deltas, and slowest hop are known by construction (Synthetic ground truth — CLAUDE.md), so they
 * are asserted exactly with no fly/network dependency.
 */
final class TipWavefrontTest {

  private static Observation obs(
      String mach, String region, long blk, long tms, String hash8, String net) {
    return new Observation(mach, region, new TipArrival(net, blk, blk * 20, hash8, "pull", tms));
  }

  @Test
  void alignsOneBlockAcrossThreeMachinesWithDeltasAndSlowestHop() {
    // fra leads at t=1000; iad +300ms; gru +900ms (from the leader). Consecutive hops: 300, 600 →
    // slowest hop is 600ms, reached at gru. Spread (last-first) is 900ms.
    List<Observation> input =
        List.of(
            obs("iadmachine", "iad", 50000, 1300, "aabbccdd", "preview"),
            obs("gpumachine0", "gru", 50000, 1900, "aabbccdd", "preview"),
            obs("framachine0", "fra", 50000, 1000, "aabbccdd", "preview"));

    List<BlockWavefront> waves = TipWavefront.align(input);
    assertEquals(1, waves.size());
    BlockWavefront w = waves.get(0);

    assertEquals("preview", w.net());
    assertEquals(50000, w.blockNo());
    assertEquals("aabbccdd", w.hash8());
    assertEquals(1000, w.firstMillis());
    assertEquals(900, w.spreadMillis());
    assertEquals(600, w.slowestHopMillis());
    assertEquals("gpumachine0", w.slowestHopMachine());
    assertEquals("gru", w.slowestHopRegion());

    // Arrivals are leader-first, delta = tms - leaderTms.
    List<Arrival> arr = w.arrivals();
    assertEquals(3, arr.size());
    assertEquals("framachine0", arr.get(0).machineId());
    assertEquals(0, arr.get(0).deltaMillis());
    assertEquals("iadmachine", arr.get(1).machineId());
    assertEquals(300, arr.get(1).deltaMillis());
    assertEquals("gpumachine0", arr.get(2).machineId());
    assertEquals(900, arr.get(2).deltaMillis());
  }

  @Test
  void separatesBlocksAndOrdersMostRecentFirst() {
    List<Observation> input =
        List.of(
            obs("framachine0", "fra", 50000, 1000, "aaaa1111", "preview"),
            obs("iadmachine0", "iad", 50000, 1200, "aaaa1111", "preview"),
            obs("framachine0", "fra", 50001, 3000, "bbbb2222", "preview"),
            obs("iadmachine0", "iad", 50001, 3100, "bbbb2222", "preview"));

    List<BlockWavefront> waves = TipWavefront.align(input);
    assertEquals(2, waves.size());
    // most-recent (highest block) first
    assertEquals(50001, waves.get(0).blockNo());
    assertEquals(50000, waves.get(1).blockNo());
    assertEquals(100, waves.get(0).spreadMillis());
    assertEquals(200, waves.get(1).spreadMillis());
  }

  @Test
  void aSingleMachineWavefrontHasZeroSpreadAndSlowestHop() {
    List<Observation> input = List.of(obs("solo000000", "sjc", 77, 5000, "cccc3333", "leios"));
    List<BlockWavefront> waves = TipWavefront.align(input);
    assertEquals(1, waves.size());
    BlockWavefront w = waves.get(0);
    assertEquals(0, w.spreadMillis());
    assertEquals(0, w.slowestHopMillis());
    assertEquals(1, w.arrivals().size());
    assertEquals(0, w.arrivals().get(0).deltaMillis());
  }

  @Test
  void aRepeatedMachineObservationKeepsTheEarliestAdoption() {
    // the same machine may re-emit an arrival after a rollback/re-adopt; the wavefront must not
    // double-count it — the earliest (first adoption) is the diffusion truth.
    List<Observation> input =
        List.of(
            obs("framachine0", "fra", 50000, 1000, "aabbccdd", "preview"),
            obs("framachine0", "fra", 50000, 1500, "aabbccdd", "preview"),
            obs("iadmachine0", "iad", 50000, 1300, "aabbccdd", "preview"));
    List<BlockWavefront> waves = TipWavefront.align(input);
    assertEquals(1, waves.size());
    assertEquals(2, waves.get(0).arrivals().size());
    assertEquals(1000, waves.get(0).firstMillis());
    assertEquals(300, waves.get(0).spreadMillis());
  }

  @Test
  void observationTsvRoundTrips() {
    TipArrival a = new TipArrival("preview", 50000, 1000000, "aabbccdd", "push", 1234L);
    String tsv = TipWavefront.toObsTsv("framachine0", "fra", a);
    Observation o = TipWavefront.parseObservation(tsv).orElseThrow();
    assertEquals("framachine0", o.machineId());
    assertEquals("fra", o.region());
    assertEquals(a, o.arrival());
    // a non-OBS / noise line is dropped
    assertTrue(TipWavefront.parseObservation("some fly banner line").isEmpty());
    assertTrue(TipWavefront.parseObservation("OBS\tmach\tregion\tnot an arrival").isEmpty());
  }

  @Test
  void alignExposesThePerMachineIngestPath() {
    // The via each machine FIRST saw the block by is carried into the aligned arrival
    // (leader-first),
    // so the render can split direct/anycast-fed (pull) vs swarm-fed (push/swarm-hdr) hops.
    List<Observation> input =
        List.of(
            arriveVia("framachine0", "fra", 50000, 1000, "aabbccdd", "pull"),
            arriveVia("iadmachine0", "iad", 50000, 1300, "aabbccdd", "push"),
            arriveVia("grumachine0", "gru", 50000, 1900, "aabbccdd", "swarm-hdr"));
    List<Arrival> arr = TipWavefront.align(input).get(0).arrivals();
    assertEquals("pull", arr.get(0).via()); // leader fed directly from the anycast/upstream
    assertEquals("push", arr.get(1).via());
    assertEquals("swarm-hdr", arr.get(2).via());
  }

  @Test
  void toCsvEmitsHeaderThenARowPerRegionWithDeltaLeaderAndSlowestHop() {
    // fra leads @1000; iad +300; gru +900 (hops 300, 600 → slowest 600). Known by construction.
    List<Observation> input =
        List.of(
            arriveVia("framachine0", "fra", 50000, 1000, "aabbccdd", "pull"),
            arriveVia("iadmachine0", "iad", 50000, 1300, "aabbccdd", "push"),
            arriveVia("grumachine0", "gru", 50000, 1900, "aabbccdd", "swarm-hdr"));
    String csv = TipWavefront.toCsv(TipWavefront.align(input));
    String[] rows = csv.stripTrailing().split("\n");

    assertEquals(TipWavefront.CSV_HEADER, rows[0]);
    assertEquals(4, rows.length); // header + 3 arrivals

    // forge_ms_abs (TW-1d) is the block's ideal forge wall-clock = preview anchor + slot×1s. The
    // preview anchor is the verified 2022-10-25T00:00:00Z = 1666656000000 ms; slot 1000000 ⇒
    // 1666656000000 + 1000000×1000 = 1667656000000 (hand-computed ground truth, identical on every
    // region-row of the block).
    long forge = 1667656000000L;
    // Leader row: delta 0, is_leader true, via pull, slowest_hop 600, spread 900, + forge_ms_abs.
    assertEquals(
        "preview,50000,1000000,aabbccdd,fra,framachine0,pull,1000,0,true,600,900," + forge,
        rows[1]);
    // Laggards: is_leader false, monotone delta, per-block slowest_hop/spread/forge repeated.
    assertEquals(
        "preview,50000,1000000,aabbccdd,iad,iadmachine0,push,1300,300,false,600,900," + forge,
        rows[2]);
    assertEquals(
        "preview,50000,1000000,aabbccdd,gru,grumachine0,swarm-hdr,1900,900,false,600,900," + forge,
        rows[3]);
  }

  @Test
  void toCsvOrdersMostRecentBlockFirstAndTiedLeadersAreBothLeader() {
    // Two blocks (most-recent first) + a tie at the leader instant on block 50000.
    List<Observation> input =
        List.of(
            arriveVia("framachine0", "fra", 50000, 1000, "aaaa1111", "pull"),
            arriveVia("iadmachine0", "iad", 50000, 1000, "aaaa1111", "pull"), // tie → both leaders
            arriveVia("framachine0", "fra", 50001, 3000, "bbbb2222", "push"));
    String csv = TipWavefront.toCsv(TipWavefront.align(input));
    String[] rows = csv.stripTrailing().split("\n");

    assertEquals(4, rows.length); // header + 1 (blk 50001) + 2 (blk 50000)
    assertTrue(rows[1].startsWith("preview,50001,"), rows[1]); // most-recent block first
    assertTrue(rows[2].contains(",0,true,"), rows[2]); // tied leaders both delta 0 / is_leader true
    assertTrue(rows[3].contains(",0,true,"), rows[3]);
  }

  @Test
  void csvOnNoObservationsIsHeaderOnly() {
    // Optional-safe: no arrivals ⇒ a header-only CSV (the R renderer then draws the empty-note
    // PDF).
    String csv = TipWavefront.csv(List.of("fly banner noise", "not an OBS line"));
    assertEquals(TipWavefront.CSV_HEADER + "\n", csv);
  }

  @Test
  void csvFromObsLinesAlignsAcrossMachines() {
    String a = TipWavefront.toObsTsv("framachine0", "fra", tip(50000, 1000, "aabbccdd"));
    String b = TipWavefront.toObsTsv("iadmachine0", "iad", tip(50000, 1400, "aabbccdd"));
    String csv = TipWavefront.csv(List.of("noise", a, b));
    assertTrue(csv.startsWith(TipWavefront.CSV_HEADER + "\n"), csv);
    assertTrue(csv.contains("fra,framachine0,pull,1000,0,true"), csv);
    assertTrue(csv.contains("iad,iadmachine0,pull,1400,400,false"), csv);
  }

  @Test
  void aggregateRendersRecentBlocksWithSlowestHop() {
    String obs1 = TipWavefront.toObsTsv("framachine0", "fra", tip(50000, 1000, "aabbccdd"));
    String obs2 = TipWavefront.toObsTsv("gpumachine0", "gru", tip(50000, 1900, "aabbccdd"));
    String rendered = TipWavefront.aggregate(List.of("noise banner", obs1, obs2), 10);
    assertTrue(rendered.contains("aabbccdd"), rendered);
    assertTrue(rendered.contains("50000"), rendered);
    // the slowest hop (900ms) and its region surface in the render
    assertTrue(rendered.contains("900"), rendered);
    assertTrue(rendered.contains("gru"), rendered);
  }

  @Test
  void slotAnchorForAKnownNetIsTheVerifiedConstant() {
    // preview is Shelley-from-genesis, so its slot-0 anchor is the genesis systemStart
    // 2022-10-25T00:00:00Z = 1666656000000 ms (matches FullNodeMain.networkSystemStart). The
    // constant wins regardless of the observed arrival times (they don't fit it away).
    List<BlockWavefront> waves =
        TipWavefront.align(
            List.of(obsSlot("framachine0", "fra", 50000, 1000000, 999, "aa", "preview")));
    assertEquals(1666656000000L, TipWavefront.slotAnchorMillis("preview", waves).getAsLong());
    // preprod is the BYRON-CORRECTED virtual anchor 2022-06-20T00:00:00Z = 1655683200000 ms — NOT
    // the genesis systemStart 2022-06-01 (a naive systemStart×1s would be ~19 days off).
    assertEquals(1655683200000L, TipWavefront.slotAnchorMillis("preprod", List.of()).getAsLong());
  }

  @Test
  void slotAnchorForAnUnknownNetIsTheDataDerivedMedianFit() {
    // leios/Musashi has no verified constant → fit anchor = median over blocks of
    // (leaderArrival − slot×1s). Each block here is single-machine, so firstMillis = the arrival
    // ms.
    //   blk100 slot200 @1200000 → fit 1000000; blk101 slot210 @1210500 → fit 1000500;
    //   blk102 slot220 @1219000 → fit  999000. sorted fits [999000,1000000,1000500] → median
    // 1000000.
    List<BlockWavefront> waves =
        TipWavefront.align(
            List.of(
                obsSlot("m0", "fra", 100, 200, 1200000, "a1", "leios"),
                obsSlot("m1", "iad", 101, 210, 1210500, "a2", "leios"),
                obsSlot("m2", "gru", 102, 220, 1219000, "a3", "leios")));
    assertEquals(1000000L, TipWavefront.slotAnchorMillis("leios", waves).getAsLong());
    // …and forge_ms_abs(slot) = anchor + slot×1s.
    assertEquals(1000000L + 215 * 1000, TipWavefront.forgeMillis(1000000L, 215));
  }

  @Test
  void slotAnchorIsEmptyForAnUnknownNetWithNoFittableSlot() {
    // Unknown net + no positive slot ⇒ nothing to fit ⇒ empty (R then omits the reference line).
    List<BlockWavefront> waves =
        TipWavefront.align(List.of(obsSlot("m0", "fra", 5, 0, 1000, "a1", "magic-999")));
    assertTrue(TipWavefront.slotAnchorMillis("magic-999", waves).isEmpty());
  }

  @Test
  void csvForgeColumnIsBlankForAnUnfittableNet() {
    // A blank forge cell (unknown net, no slot) keeps the CSV schema intact — R reads NA and omits
    // the line rather than crashing.
    String csv = TipWavefront.csv(List.of(obsLine("m0", "fra", 5, 0, "a1", "magic-999")));
    String[] rows = csv.stripTrailing().split("\n");
    assertEquals(TipWavefront.CSV_HEADER, rows[0]);
    assertTrue(rows[1].endsWith(","), rows[1]); // trailing forge_ms_abs cell is empty
  }

  private static TipArrival tip(long blk, long tms, String hash8) {
    return new TipArrival("preview", blk, blk * 20, hash8, "pull", tms);
  }

  private static Observation obsSlot(
      String mach, String region, long blk, long slot, long tms, String hash8, String net) {
    return new Observation(mach, region, new TipArrival(net, blk, slot, hash8, "pull", tms));
  }

  private static String obsLine(
      String mach, String region, long blk, long slot, String hash8, String net) {
    return TipWavefront.toObsTsv(mach, region, new TipArrival(net, blk, slot, hash8, "pull", 1000));
  }

  private static Observation arriveVia(
      String mach, String region, long blk, long tms, String hash8, String via) {
    return new Observation(mach, region, new TipArrival("preview", blk, blk * 20, hash8, via, tms));
  }
}
