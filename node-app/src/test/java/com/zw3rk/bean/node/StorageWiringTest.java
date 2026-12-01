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
package com.zw3rk.bean.node;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.utxo.SnapshotUtxoLsm;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.node.genesis.ShelleyGenesisInjection;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Wiring test for {@link StorageWiring} — the off-heap live-UTxO construction promoted out of
 * {@link FullNodeMain#main} (REUSE-3). Covers the two boot shapes that need no Mithril snapshot:
 * the pure relay (no stores) and the snapshot-less (shelley-genesis) seed with a fresh durable
 * overlay.
 */
final class StorageWiringTest {

  private static final LedgerPoint GENESIS = new LedgerPoint(0, new byte[32]);

  @Test
  void pureRelayWiresNoStores(@TempDir Path dbDir) throws Exception {
    // No snapshot tables and no shelley-genesis ⇒ a pure relay: both store references are null and
    // there is no overlay to resume — exactly what the shutdown hook + resume branches key off.
    com.zw3rk.bean.diagnostics.snapshot.SnapshotUtxoStores.Stores stores =
        StorageWiring.buildLiveUtxo(
            dbDir,
            /* tablesFile= */ null,
            0,
            /* shelleyGenesisFile= */ null,
            GenesisInjectionHolder.empty(),
            /* basePoint= */ null,
            GENESIS);
    assertNull(stores.rawUtxo(), "a pure relay wires no off-heap base store");
    assertNull(stores.snapshotUtxo(), "a pure relay wires no live UTxO overlay");
    assertFalse(stores.overlayResumed(), "no overlay ⇒ nothing resumed");
  }

  @Test
  void shelleyGenesisSeedsTheBaseAndAFreshOverlay(@TempDir Path dbDir) throws Exception {
    // A snapshot-less (create-testnet-data) net seeds the off-heap base from shelley-genesis
    // initialFunds and builds a FRESH LSM overlay from genesis. An empty initialFunds keeps the
    // assertion on the wiring (a 0-entry base, a live overlay, nothing resumed) rather than on
    // address parsing.
    Path genesisFile = dbDir.resolve("shelley-genesis.json");
    Files.writeString(genesisFile, "{\"initialFunds\":{}}");

    com.zw3rk.bean.diagnostics.snapshot.SnapshotUtxoStores.Stores stores =
        StorageWiring.buildLiveUtxo(
            dbDir,
            /* tablesFile= */ null,
            0,
            genesisFile,
            GenesisInjectionHolder.forBoot(
                Files.readString(genesisFile), genesisFile.toAbsolutePath().getParent()),
            /* basePoint= */ null,
            GENESIS);

    assertNotNull(stores.rawUtxo(), "the off-heap base is seeded from shelley-genesis");
    assertEquals(0, stores.rawUtxo().size(), "empty initialFunds ⇒ a 0-entry base");
    assertNotNull(stores.snapshotUtxo(), "the live UTxO overlay is wired over the seeded base");
    assertTrue(
        stores.snapshotUtxo() instanceof SnapshotUtxoLsm,
        "the live UTxO is the off-heap LSM (ADR-0022), the sole path");
    assertFalse(stores.overlayResumed(), "a first boot writes no checkpoint ⇒ a fresh overlay");

    stores.rawUtxo().close(); // release the mmap'd segments before @TempDir cleanup
  }

  @Test
  void unreadableGenesisFailsLoudlyRatherThanSeedingNothing(@TempDir Path dbDir) throws Exception {
    // A genesis matching NEITHER supported layout must stop the boot. The old reader matched the
    // top-level shape with no else-branch, so anything unrecognised became a silent 0-entry base —
    // the node then ran on an empty UTxO with no diagnostic at all. The shared injection parses on
    // the first seed (inside the from-genesis arm, before any entry is written), so the boot stops
    // there.
    Path genesisFile = dbDir.resolve("shelley-genesis.json");
    Files.writeString(genesisFile, "{\"initialFunds\": \"see the sidecar\"}");

    IllegalArgumentException failure =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                ShelleyGenesisInjection.parse(
                    Files.readString(genesisFile), genesisFile.toAbsolutePath().getParent()));
    assertTrue(
        failure.getMessage().contains("initialFunds"),
        "the failure names the block it could not read: " + failure.getMessage());

    // And the seed arm stays fail-closed: a genesis boot without the injection cannot run.
    IllegalStateException seedFailure =
        assertThrows(
            IllegalStateException.class,
            () ->
                StorageWiring.buildLiveUtxo(
                    dbDir,
                    /* tablesFile= */ null,
                    0,
                    genesisFile,
                    GenesisInjectionHolder.empty(),
                    /* basePoint= */ null,
                    GENESIS));
    assertTrue(
        seedFailure.getMessage().contains("injection"),
        "the fail-closed arm names the missing injection: " + seedFailure.getMessage());

    // And a malformed document fed through the wiring still stops the seed: the holder parses on
    // the first seed (inside the from-genesis arm, before any entry is written), so the
    // IllegalArgumentException surfaces from buildLiveUtxo itself.
    Path badDir = dbDir.resolve("bad");
    Files.createDirectory(badDir);
    Path badGenesis = badDir.resolve("shelley-genesis.json");
    Files.writeString(badGenesis, "{\"initialFunds\": \"see the sidecar\"}");
    IllegalArgumentException wiringFailure =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                StorageWiring.buildLiveUtxo(
                    badDir,
                    /* tablesFile= */ null,
                    0,
                    badGenesis,
                    GenesisInjectionHolder.forBoot(
                        Files.readString(badGenesis),
                        badGenesis.toAbsolutePath().getParent()),
                    /* basePoint= */ null,
                    GENESIS));
    assertTrue(
        wiringFailure.getMessage().contains("initialFunds"),
        "the wiring failure names the block it could not read: " + wiringFailure.getMessage());
  }
}
