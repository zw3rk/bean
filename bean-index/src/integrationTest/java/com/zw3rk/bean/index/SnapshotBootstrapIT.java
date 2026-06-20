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
package com.zw3rk.bean.index;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HexFormat;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Bootstrap the whole index from the real Amaru Preview epoch-646 snapshot ({@code state} + MemPack
 * {@code tables/tvar}) and confirm it is a full serving index: every snapshot UTxO becomes an
 * unspent match anchored at the snapshot point, the secondary keys are rebuilt (by-address
 * resolves), and the index tip is the snapshot's chain point. Also reports the bootstrap wall-clock
 * — the empirical "snapshot → serving index" time. Skipped unless the snapshot is present (~377 MB,
 * gitignored); point elsewhere with {@code -Dsnapshot.dir=…}.
 */
final class SnapshotBootstrapIT {

  private static final String DEFAULT_DIR =
      "/Users/angerman/Projects/iohk/cardano-bean/snapshots/preview/"
          + "55900798.fa9a65c8e47415e16e1409b9876f62848f9838cfffb60172dcd980c425a7d26f";

  @Test
  @Timeout(300)
  void bootstrapsAFullServingIndexFromASnapshot() throws Exception {
    Path dir = Path.of(System.getProperty("snapshot.dir", DEFAULT_DIR));
    Assumptions.assumeTrue(
        Files.isDirectory(dir) && Files.isRegularFile(dir.resolve("state")),
        "snapshot not present: " + dir);

    InMemoryIndex index = new InMemoryIndex();
    long t0 = System.nanoTime();
    SnapshotBootstrap.Result r = SnapshotBootstrap.run(index, dir, /* testnet */ 0);
    double seconds = (System.nanoTime() - t0) / 1e9;
    System.out.printf(
        "[SnapshotBootstrapIT] bootstrapped %d UTxOs in %.1fs (%.0f entries/s) → tip slot %d%n",
        r.entries(), seconds, r.entries() / Math.max(seconds, 1e-9), r.tip().slot());

    assertTrue(
        r.entries() > 1_000_000, "Preview snapshot has millions of UTxOs, got " + r.entries());
    assertEquals(r.entries(), index.matchCount(), "every snapshot UTxO became one match");
    assertEquals(r.tip(), index.tip().orElseThrow(), "index anchored at the snapshot chain point");

    // The first observed table entry (txid 00000c33…7c0b #1, per SnapshotUtxoIT) resolves as an
    // unspent match anchored at the snapshot point, with its by-address secondary key rebuilt.
    byte[] knownTxId =
        HexFormat.of().parseHex("00000c339a7d28e08060a69e3d9adf16846382f59a4d321f8b9580ffdb597c0b");
    Match known = index.getMatch(new OutputRef(knownTxId, 1)).orElseThrow();
    assertTrue(known.isUnspent(), "a snapshot UTxO is unspent");
    assertEquals(r.tip(), known.createdAt(), "anchored at the snapshot point (no per-output slot)");
    assertTrue(known.coin() > 0, "coin preserved");
    assertTrue(
        index.matchesByAddress(known.address()).contains(known), "by-address query resolves it");
  }
}
