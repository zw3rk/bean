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

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

/**
 * Diagnostic (not an assertion gate): dump the BEAN pools' <em>certified</em> delegated stake
 * across the mark/set/go snapshots of two consecutive Preview snapshots, to locate the σ-drift
 * (#35) — does bean's self-freeze drop pools the certified distribution carries? Point at the two
 * states with {@code -Dsnapshot.e=…} / {@code -Dsnapshot.e1=…}; skipped if absent.
 */
final class BeanStakeDriftDiagnosticIT {

  // The 10 BEAN pool-id prefixes (first 6 bytes of the 28-byte pool id), from the producer log.
  private static final List<String> BEAN =
      List.of(
          "49ce724ccef4",
          "83232a31a7f3",
          "f1944857489a",
          "e5344c3cc284",
          "98c8abb2d4bc",
          "d5854d7bc2e5",
          "25267055211d",
          "0505176ec91c",
          "e28eb38204b5",
          "63284bbf1e56");

  // Two node-written ledger snapshots, resolved under the SnapshotFixtures root; both are absent by
  // default, so the diagnostic skips. Point at a running node's on-disk states directly with
  // -Dsnapshot.e=…/db/NETWORK/db/ledger/SLOT/state and -Dsnapshot.e1=….
  private static final String E =
      System.getProperty(
          "snapshot.e", SnapshotFixtures.path("preview-deploy/ledger/114911284/state"));
  private static final String E1 =
      System.getProperty("snapshot.e1", SnapshotFixtures.path("preview/ledger/115079141/state"));

  private static byte[] load(String p) throws IOException {
    Path path = Path.of(p);
    Assumptions.assumeTrue(Files.isRegularFile(path), "snapshot state not present: " + path);
    return Files.readAllBytes(path);
  }

  private static String beanLabel(String poolHex) {
    for (int i = 0; i < BEAN.size(); i++) {
      if (poolHex.startsWith(BEAN.get(i))) {
        return "BEAN" + (i + 1);
      }
    }
    return null;
  }

  /** Dump each snapshot index's (mark/set/go) BEAN-pool stake for one state. */
  private static void dump(String name, byte[] state) {
    long epoch = SnapshotLoader.loadEpoch(state);
    String[] idxName = {"mark(=pd e+1)", "set(=pd e)", "go(=pd e-1)"};
    System.out.printf("%n=== %s  epoch=%d ===%n", name, epoch);
    for (int idx = 0; idx < 3; idx++) {
      StakeSnapshot snap = SnapshotLoader.loadStakeSnapshot(state, idx);
      Map<String, Long> byPool = snap.stakeByPool();
      long total = byPool.values().stream().mapToLong(Long::longValue).sum();
      System.out.printf(
          "  [%d] %-14s pools=%d totalStake=%d%n", idx, idxName[idx], byPool.size(), total);
      for (Map.Entry<String, Long> e : byPool.entrySet()) {
        String lbl = beanLabel(e.getKey());
        if (lbl != null) {
          System.out.printf(
              "       %-7s %s stake=%d%n", lbl, e.getKey().substring(0, 16), e.getValue());
        }
      }
    }
  }

  @Test
  void dumpBeanPoolStakeAcrossCertifiedSnapshots() throws IOException {
    dump("snapshot@e", load(E));
    dump("snapshot@e1", load(E1));
  }
}
