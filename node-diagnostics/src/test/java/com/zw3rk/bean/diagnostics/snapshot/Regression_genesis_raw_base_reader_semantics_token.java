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
package com.zw3rk.bean.diagnostics.snapshot;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.storage.RawUtxoStore;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * <b>BEAN-ADR-20260817-05 — a genesis raw base built by an older reader must not be reused.</b>
 *
 * <p>The raw-base cache key is (network id, base point, source kind, source digest). The digest is
 * over the genesis <b>bytes</b>, so it detects a changed file and nothing else. Before {@code
 * 1319f3eb2} the genesis reader matched only the legacy top-level {@code initialFunds}/{@code
 * staking} layout, with no else-branch: against a genesis in cardano-ledger's {@code extraConfig}
 * injection layout — which is what upstream re-pinned magic 164 to — it published a <b>0-entry</b>
 * raw base with no warning and no exception.
 *
 * <p>On the next (warm) boot the fixed bean recomputed the same key from the same unchanged bytes,
 * matched its own poisoned manifest, and reused the 0-entry generation: the fixed reader was never
 * invoked. The degradation was asymmetric, because {@code GenesisStakeDistribution} re-parses the
 * genesis on every boot and does read {@code extraConfig} — so σ and reserves came out correct
 * against an empty UTxO base, a state strictly more inconsistent than before the fix. Discarding
 * {@code db/<net>/utxo*} was written down only as a shell comment in the supervisor, whose sole wipe
 * is gated on the genesis bytes changing.
 *
 * <p>The fix puts a reader-semantics token in the {@code sourceKind} half of the key ({@code
 * SnapshotGeneration#SOURCE_KIND_GENESIS}), so a reader change invalidates every previously
 * published genesis generation by construction. This test pins the consequence — the number of
 * entries the boot ends up serving — not merely the key field.
 */
final class Regression_genesis_raw_base_reader_semantics_token {

  /** The {@code sourceKind} the pre-{@code 1319f3eb2} bean wrote into its manifests. */
  private static final String PRE_FIX_SOURCE_KIND = "shelley-genesis";

  private static final int NETWORK_ID = 0;

  /**
   * (−) The poisoned generation must be REJECTED. A pre-fix bean publishes a 0-entry genesis base
   * from these exact bytes; the fixed bean then boots against the same untouched cache and the same
   * untouched genesis file, and must re-read it with the fixed reader instead of reusing the empty
   * base. Red before the fix: the manifest matched, no build ran, and the boot served 0 entries.
   */
  @Test
  void aGenerationBuiltByTheOldGenesisReaderIsRejected(@TempDir Path root) throws Exception {
    Path genesis = writeGenesis(root);
    Path baseCache = root.resolve("utxo");
    LedgerPoint genesisPoint = new LedgerPoint(0, new byte[32]);

    // The pre-fix bean: the top-level-only reader saw nothing to seed and published 0 entries.
    AtomicInteger poisonedBuilds = new AtomicInteger();
    SnapshotGeneration.Opened poisoned =
        SnapshotGeneration.openOrBuild(
            baseCache,
            genesis,
            /* auxiliaryFile= */ null,
            PRE_FIX_SOURCE_KIND,
            NETWORK_ID,
            genesisPoint,
            entryCountFactory(poisonedBuilds, 0),
            false,
            ignored -> {});
    try (RawUtxoStore store = poisoned.store()) {
      assertEquals(0L, store.size(), "the pre-fix reader seeded nothing");
    }
    assertEquals(1, poisonedBuilds.get());

    // The fixed bean's warm boot: same cache, same genesis bytes, fixed reader.
    AtomicInteger fixedBuilds = new AtomicInteger();
    try (SnapshotUtxoStores.Stores stores =
        SnapshotUtxoStores.build(
            root.resolve("db"),
            baseCache,
            null,
            NETWORK_ID,
            genesis,
            genesisPoint,
            genesisPoint,
            entryCountFactory(fixedBuilds, 3))) {
      assertEquals(
          1,
          fixedBuilds.get(),
          "the fixed reader must actually run — a generation whose manifest carries the OLD"
              + " reader-semantics token can never be reused");
      assertEquals(
          3L,
          stores.rawUtxo().size(),
          "…and the boot serves the re-read genesis UTxO, not the 0-entry base the old reader"
              + " published from the very same bytes");
    }
  }

  /**
   * (+) The legitimate warm boot still reuses. Two consecutive boots of the same bean over the same
   * genesis rebuild nothing — the token invalidates a reader change, not every restart. (A bean
   * version in the key would have rebuilt here, which is why the key carries a token instead.)
   */
  @Test
  void aWarmBootOfTheSameReaderStillReusesItsGeneration(@TempDir Path root) throws Exception {
    Path genesis = writeGenesis(root);
    Path baseCache = root.resolve("utxo");
    LedgerPoint genesisPoint = new LedgerPoint(0, new byte[32]);
    AtomicInteger builds = new AtomicInteger();

    try (SnapshotUtxoStores.Stores first =
        SnapshotUtxoStores.build(
            root.resolve("db-boot-1"),
            baseCache,
            null,
            NETWORK_ID,
            genesis,
            genesisPoint,
            genesisPoint,
            entryCountFactory(builds, 3))) {
      assertEquals(3L, first.rawUtxo().size());
    }
    try (SnapshotUtxoStores.Stores second =
        SnapshotUtxoStores.build(
            root.resolve("db-boot-2"),
            baseCache,
            null,
            NETWORK_ID,
            genesis,
            genesisPoint,
            genesisPoint,
            entryCountFactory(builds, 3))) {
      assertEquals(3L, second.rawUtxo().size(), "the reused base serves the same entries");
    }

    assertEquals(1, builds.get(), "the second boot reuses the published generation");
  }

  /**
   * (+/−) The token must not silently drift back to the pre-fix literal: that literal is the key
   * half a poisoned mainnet/leios cache still carries on disk.
   */
  @Test
  void theGenesisTokenIsVersionedAwayFromThePreFixLiteral() {
    assertNotEquals(
        PRE_FIX_SOURCE_KIND,
        SnapshotGeneration.SOURCE_KIND_GENESIS,
        "the genesis source kind must carry a reader-semantics version, or an already-published"
            + " poisoned generation matches again");
    assertTrue(
        SnapshotGeneration.SOURCE_KIND_GENESIS.startsWith(PRE_FIX_SOURCE_KIND + "-v"),
        "…and it stays a recognisable, bumpable version of the same source kind");
  }

  /** A genesis file whose BYTES never change across the boots in this test. */
  private static Path writeGenesis(Path root) throws IOException {
    return Files.writeString(root.resolve("shelley-genesis.json"), "{\"initialFunds\":{}}\n");
  }

  /**
   * A raw-base factory standing in for one genesis reader: it publishes exactly {@code entries}
   * outputs from the same bytes, which is precisely how the pre-fix (0) and fixed (n) readers differ.
   */
  private static SnapshotUtxoStores.RawBaseFactory entryCountFactory(
      AtomicInteger builds, int entries) {
    return new SnapshotUtxoStores.RawBaseFactory() {
      @Override
      public RawUtxoStore fromTables(Path tablesFile, int networkId, Path utxoDir) {
        throw new AssertionError("genesis-backed test must not use tables");
      }

      @Override
      public RawUtxoStore fromGenesis(Path shelleyGenesisFile, Path utxoDir) throws IOException {
        builds.incrementAndGet();
        List<RawUtxoStore.Entry> seed = new java.util.ArrayList<>();
        for (int i = 0; i < entries; i++) {
          byte[] txId = new byte[32];
          txId[0] = (byte) i;
          seed.add(new RawUtxoStore.Entry(txId, 0, new byte[] {(byte) i}));
        }
        return RawUtxoStore.build(utxoDir, seed.iterator());
      }
    };
  }
}
