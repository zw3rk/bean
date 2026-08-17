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
package com.zw3rk.bean.ledger.conway;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * RCA + regression for the {@code G1c-rewards-live} σ-drift (plan {@code
 * lode/plan/block-producer-readiness.md}). A node bootstrapped from a Conway snapshot must seed the
 * <em>current</em> epoch's per-pool block counts ({@code nesBcur}), not just the previous epoch's
 * ({@code nesBprev}). Mithril snapshots sit near the <b>end</b> of their epoch, so {@code nesBcur}
 * already holds almost the whole epoch's blocks. If the bootstrap discards it, then at the first
 * epoch boundary the rotation {@code nesBprev ← nesBcur} carries an empty count, and the reward
 * calculation <em>two</em> epochs out under-credits exactly the pools that made those lost blocks —
 * a per-pool (non-uniform ⇒ ratio-changing) deficit that drifts σ low and compounds.
 *
 * <p>This uses two <b>consecutive-epoch</b> Preview snapshots as the oracle: snapshot@e (near the
 * end of epoch e) and snapshot@(e+1). The latter's {@code nesBprev} is epoch e's <em>full</em>
 * block count — the ground truth for what a node bootstrapped from snapshot@e must carry as {@code
 * nesBprev} after crossing the e→(e+1) boundary. Point at them with {@code -Dsnapshot.state.e=…}
 * and {@code -Dsnapshot.state.e1=…}; skipped if either is absent.
 */
final class BlockCountSeedDriftIT {

  // Two consecutive-epoch node-written ledger snapshots, resolved under the SnapshotFixtures root;
  // both are absent by default, so this suite skips. Point at a running node's on-disk states
  // directly with -Dsnapshot.state.e=…/db/NETWORK/db/ledger/SLOT/state (and .e1 likewise).
  private static final String DEFAULT_E =
      System.getProperty(
          "snapshot.state.e", SnapshotFixtures.path("preview-deploy/ledger/114911284/state"));
  private static final String DEFAULT_E1 =
      System.getProperty(
          "snapshot.state.e1", SnapshotFixtures.path("preview/ledger/114929500/state"));

  private static byte[] load(String path) throws IOException {
    Path p = Path.of(path);
    Assumptions.assumeTrue(Files.isRegularFile(p), "snapshot state not present: " + p);
    return Files.readAllBytes(p);
  }

  private static long sum(Map<String, Long> m) {
    return m.values().stream().mapToLong(Long::longValue).sum();
  }

  /**
   * Seed exactly as {@code FullNodeMain.buildLedgerStateTracker} does, optionally seeding nesBcur.
   */
  private static LedgerState seed(byte[] state, boolean seedNesBcur) {
    LedgerState ls = new LedgerState();
    ls.seedSnapshots(
        SnapshotLoader.loadStakeSnapshot(state, 0),
        SnapshotLoader.loadStakeSnapshot(state, 1),
        SnapshotLoader.loadStakeSnapshot(state, 2),
        SnapshotLoader.loadEpoch(state));
    ls.seedBlocksPrevEpoch(SnapshotLoader.loadBlocks(state, true)); // nesBprev (epoch e-1)
    if (seedNesBcur) {
      ls.seedBlocksThisEpoch(SnapshotLoader.loadBlocks(state, false)); // nesBcur (epoch e so far)
    }
    return ls;
  }

  @Test
  @Timeout(120)
  void nesBcurOfTheSnapshotEpochMustSurviveTheBoundary() throws IOException {
    byte[] e = load(DEFAULT_E);
    byte[] e1 = load(DEFAULT_E1);

    long epochE = SnapshotLoader.loadEpoch(e);
    long epochE1 = SnapshotLoader.loadEpoch(e1);
    Assumptions.assumeTrue(epochE1 == epochE + 1, "snapshots must be consecutive epochs");

    Map<String, Long> bcurE = SnapshotLoader.loadBlocks(e, false); // epoch e blocks (≈ full)
    Map<String, Long> bprevE1 =
        SnapshotLoader.loadBlocks(e1, true); // epoch e blocks, FULL (oracle)

    long sumBcurE = sum(bcurE);
    long sumTruth = sum(bprevE1);
    System.out.printf(
        "epoch e=%d: snapshot nesBcur sum=%d (%d pools); oracle snapshot@(e+1) nesBprev sum=%d (%d"
            + " pools)%n",
        epochE, sumBcurE, bcurE.size(), sumTruth, bprevE1.size());

    // Sanity: the snapshot near the end of epoch e really does carry almost the whole epoch — its
    // nesBcur is within a small tail of the full count the next snapshot records as nesBprev.
    assertTrue(sumBcurE > 0, "snapshot nesBcur is empty — wrong snapshot or decode bug");
    assertTrue(
        sumBcurE >= sumTruth * 9 / 10,
        "snapshot nesBcur (" + sumBcurE + ") should be ≈ the full epoch (" + sumTruth + ")");

    // The bug, made concrete: bootstrap WITHOUT seeding nesBcur, cross the e→(e+1) boundary with no
    // blocks observed in-between (as this offline test does), and nesBprev collapses to empty.
    LedgerState buggy = seed(e, /* seedNesBcur= */ false);
    buggy.tickEpoch(); // crosses e→(e+1): nesBprev ← nesBcur (empty)
    long buggyBprev = bprevE1.keySet().stream().mapToLong(buggy::blocksPrevEpochOf).sum();
    System.out.printf(
        "  WITHOUT nesBcur seed: post-boundary nesBprev sum=%d (collapsed)%n", buggyBprev);

    // The fix: seed nesBcur; after the boundary nesBprev carries the snapshot's epoch-e count,
    // which
    // matches the oracle's full count within the post-snapshot tail (blocks a live follow would
    // add).
    LedgerState fixed = seed(e, /* seedNesBcur= */ true);
    fixed.tickEpoch();
    long fixedBprev = bprevE1.keySet().stream().mapToLong(fixed::blocksPrevEpochOf).sum();
    System.out.printf(
        "  WITH nesBcur seed:    post-boundary nesBprev sum=%d (oracle=%d)%n",
        fixedBprev, sumTruth);

    // Regression assertions: the buggy path is a near-total collapse; the fixed path reproduces the
    // snapshot's nesBcur exactly (offline, no live blocks) and lands within 10% of the oracle.
    assertEquals(sumBcurE, fixedBprev, "fixed nesBprev must equal the seeded nesBcur");
    assertTrue(
        fixedBprev >= sumTruth * 9 / 10,
        "fixed nesBprev (" + fixedBprev + ") must be ≈ the oracle full count (" + sumTruth + ")");
    assertTrue(
        buggyBprev < sumTruth / 10,
        "buggy nesBprev ("
            + buggyBprev
            + ") should be a near-total collapse vs oracle "
            + sumTruth);
  }
}
