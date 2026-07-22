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

import com.zw3rk.bean.node.relay.RelayFleetHealthMain.Fork;
import com.zw3rk.bean.node.relay.RelayFleetHealthMain.HealthRow;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * {@link RelayFleetHealthMain#detectForks} is the pure, fleet-wide FORK signal (goal #2): a fork is
 * two or more relays on the <b>same</b> net reporting the <b>same</b> block number with
 * <b>different</b> tip hashes — as distinct from a mere lag (a relay simply behind at a lower
 * height), which must never be flagged. No network I/O; every case here is a plain {@link
 * HealthRow} fixture, mirroring {@code RelayFleetHealthMainTest}'s fixture style.
 */
final class RelayForkDetectionTest {

  private static final String HASH_A =
      "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
  private static final String HASH_B =
      "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb";
  private static final String HASH_C =
      "cccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccc";

  // --- positive: a real fork -------------------------------------------------

  @Test
  void twoRowsSameNetAndBlockNoDifferentHashIsOneForkWithBothRegionsMapped() {
    List<HealthRow> rows =
        List.of(row("fra", "preview", 1000L, HASH_A), row("iad", "preview", 1000L, HASH_B));

    List<Fork> forks = RelayFleetHealthMain.detectForks(rows);

    assertEquals(1, forks.size(), "exactly one fork at (preview, 1000)");
    Fork f = forks.get(0);
    assertEquals("preview", f.net());
    assertEquals(1000L, f.blockNo());
    assertEquals(List.of("fra"), f.regionsByHash().get(HASH_A), "fra is on branch A");
    assertEquals(List.of("iad"), f.regionsByHash().get(HASH_B), "iad is on branch B");
  }

  @Test
  void threeWaySplitSizesEachBranchCorrectly() {
    List<HealthRow> rows =
        List.of(
            row("fra", "preview", 500L, HASH_A),
            row("iad", "preview", 500L, HASH_A), // fra + iad agree on branch A
            row("nrt", "preview", 500L, HASH_B), // nrt alone on branch B
            row("syd", "preview", 500L, HASH_C)); // syd alone on branch C

    List<Fork> forks = RelayFleetHealthMain.detectForks(rows);

    assertEquals(1, forks.size(), "still one fork event at this (net, blockNo)");
    Map<String, List<String>> branches = forks.get(0).regionsByHash();
    assertEquals(3, branches.size(), "three distinct branches");
    assertEquals(List.of("fra", "iad"), branches.get(HASH_A), "branch A has two regions");
    assertEquals(List.of("nrt"), branches.get(HASH_B), "branch B has one region");
    assertEquals(List.of("syd"), branches.get(HASH_C), "branch C has one region");
  }

  @Test
  void multipleNetsEachGetTheirOwnForkEntries() {
    List<HealthRow> rows =
        List.of(
            row("fra", "preview", 100L, HASH_A),
            row("iad", "preview", 100L, HASH_B),
            row("fra", "preprod", 200L, HASH_A),
            row("iad", "preprod", 200L, HASH_C));

    List<Fork> forks = RelayFleetHealthMain.detectForks(rows);

    assertEquals(2, forks.size(), "one fork per net");
    assertTrue(forks.stream().anyMatch(f -> f.net().equals("preview") && f.blockNo() == 100L));
    assertTrue(forks.stream().anyMatch(f -> f.net().equals("preprod") && f.blockNo() == 200L));
  }

  // --- negative: no fork ------------------------------------------------------

  @Test
  void sameNetBlockNoAndHashIsNotAFork() {
    List<HealthRow> rows =
        List.of(
            row("fra", "preview", 1000L, HASH_A),
            row("iad", "preview", 1000L, HASH_A),
            row("nrt", "preview", 1000L, HASH_A));

    assertEquals(List.of(), RelayFleetHealthMain.detectForks(rows), "the fleet agrees — no fork");
  }

  @Test
  void differentBlockNumbersIsALagNotAFork() {
    // One relay is simply behind — ambiguous whether it would land on the same branch once it
    // catches up. That's the divergence-walk's job (explicitly out of scope here), not a fork.
    List<HealthRow> rows =
        List.of(row("fra", "preview", 1000L, HASH_A), row("iad", "preview", 999L, HASH_B));

    assertEquals(
        List.of(), RelayFleetHealthMain.detectForks(rows), "different heights -> lag, not fork");
  }

  @Test
  void unknownBlockNoRowsAreIgnored() {
    List<HealthRow> rows =
        List.of(
            row("fra", "preview", 1000L, HASH_A),
            row("iad", "preview", -1L, HASH_B), // unknown height — never groups into a fork
            unreachableRow("nrt", "preview", 1000L, HASH_C)); // unreachable — also ignored

    assertEquals(
        List.of(),
        RelayFleetHealthMain.detectForks(rows),
        "an unknown-height row and an unreachable row can't be placed on either branch");
  }

  @Test
  void emptyInputHasNoForks() {
    assertEquals(List.of(), RelayFleetHealthMain.detectForks(List.of()));
  }

  @Test
  void emptyTipHashRowsDoNotCountAsADistinctBranch() {
    // A reachable row at a known height but with an unknown/empty hash (shouldn't normally occur
    // together, but must be handled defensively) never manufactures a second branch on its own.
    List<HealthRow> rows =
        List.of(row("fra", "preview", 1000L, HASH_A), row("iad", "preview", 1000L, ""));

    assertEquals(
        List.of(),
        RelayFleetHealthMain.detectForks(rows),
        "a single non-empty hash plus an unknown one is not ≥2 distinct non-empty hashes");
  }

  // --- helpers -----------------------------------------------------------------

  private static HealthRow row(String region, String net, long blockNo, String hash) {
    return new HealthRow(region, net, true, 14, blockNo, hash, blockNo, -1L, false, -1, 1L, "");
  }

  private static HealthRow unreachableRow(String region, String net, long blockNo, String hash) {
    return new HealthRow(region, net, false, 0, -1L, hash, blockNo, -1L, false, -1, 1L, "");
  }
}
