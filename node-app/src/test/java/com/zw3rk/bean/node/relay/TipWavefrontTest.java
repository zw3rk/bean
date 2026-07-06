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

  private static TipArrival tip(long blk, long tms, String hash8) {
    return new TipArrival("preview", blk, blk * 20, hash8, "pull", tms);
  }
}
