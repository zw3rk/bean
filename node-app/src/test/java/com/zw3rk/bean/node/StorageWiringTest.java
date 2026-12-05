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
import java.io.IOException;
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

  /** A genesis boot as {@code BootConfigStage} drives it: the injection parsed once and shared. */
  private static com.zw3rk.bean.diagnostics.snapshot.SnapshotUtxoStores.Stores buildGenesisBoot(
      Path dbDir, Path genesisFile) throws Exception {
    return StorageWiring.buildLiveUtxo(
        dbDir,
        /* tablesFile= */ null,
        0,
        genesisFile,
        GenesisInjectionHolder.forBoot(
            Files.readString(genesisFile), genesisFile.toAbsolutePath().getParent()),
        /* basePoint= */ null,
        GENESIS);
  }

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

  /**
   * WB-27: a stuffed Shelley genesis plus its Byron sibling seed the reference's starting set. The
   * Shelley half keeps the zero-coin stuffed fund ({@code registerInitialFunds} inserts every
   * fund); the {@code genesis.byron.json} sibling contributes each funded Byron balance (the
   * Byron→Shelley carry-over) and not the zero placeholder. The second boot reuses the published
   * v3 generation — the store restart the defect acceptance requires.
   */
  @Test
  void stuffedShelleyPlusByronSiblingSeedTheReferenceStartingSet(@TempDir Path dbDir)
      throws Exception {
    Path genesisFile = dbDir.resolve("shelley-genesis.json");
    Files.writeString(
        genesisFile,
        "{\"initialFunds\": {}, \"extraConfig\": {\"initialFunds\": {\"data\":"
            + " {\"60353dfa8f7a333c0f4428730951eb48a0e194a4725616752a079127dd\":"
            + " 30000000000000000,"
            + " \"600000029c250ff3e2eff61c6963070d2a7c6fccc285fa9f063885271c\": 0}}}}");
    Files.writeString(
        dbDir.resolve("genesis.byron.json"),
        "{\"protocolConsts\": {\"protocolMagic\": 42}, \"startTime\": 1795718572,"
            + " \"nonAvvmBalances\":"
            + " {\"2657WMsDfac4x9k8K2uJ4AgRzMjESiunuBMoE37efQctC5jjf27pjuNGXA4BEDyDa\":"
            + " \"3000000000\","
            + " \"2657WMsDfac6mnZnZdwHi8V4bhjsMGJUB8Qq1T1W4phRs1Dr7Bszxo2SojaaafVTB\": \"0\"},"
            + " \"avvmDistr\": {}}");

    try (com.zw3rk.bean.diagnostics.snapshot.SnapshotUtxoStores.Stores stores =
        buildGenesisBoot(dbDir, genesisFile)) {
      assertEquals(
          3,
          stores.rawUtxo().size(),
          "1 carried Byron + 1 funded + 1 stuffed Shelley fund (the Byron zero dropped)");
      assertNotNull(stores.snapshotUtxo(), "the live UTxO overlay is wired over the seeded base");
      assertFalse(stores.overlayResumed(), "a first boot writes no checkpoint ⇒ a fresh overlay");
    }

    // The restart: the same bytes re-derive the same v3 key, so the published generation is
    // reused (not re-seeded) and serves the same 3 outputs.
    try (com.zw3rk.bean.diagnostics.snapshot.SnapshotUtxoStores.Stores reopened =
        buildGenesisBoot(dbDir, genesisFile)) {
      assertEquals(3, reopened.rawUtxo().size(), "the restart serves the same starting set");
    }
  }

  /**
   * WB-27: the Byron sibling joins the generation key. Adding it under unchanged Shelley bytes
   * must re-seed, not reuse the sibling-less base — otherwise the second boot would serve a
   * starting set 1 output short with no signal.
   */
  @Test
  void addingAByronSiblingReseedsRatherThanReusingTheBase(@TempDir Path dbDir) throws Exception {
    Path genesisFile = dbDir.resolve("shelley-genesis.json");
    Files.writeString(
        genesisFile,
        "{\"initialFunds\": {\"60353dfa8f7a333c0f4428730951eb48a0e194a4725616752a079127dd\":"
            + " 30000000000000000}}");
    try (com.zw3rk.bean.diagnostics.snapshot.SnapshotUtxoStores.Stores first =
        buildGenesisBoot(dbDir, genesisFile)) {
      assertEquals(1, first.rawUtxo().size(), "Shelley funds alone while no sibling exists");
    }

    // The Shelley bytes do not change; only the sibling appears.
    Files.writeString(
        dbDir.resolve("genesis.byron.json"),
        "{\"protocolConsts\": {\"protocolMagic\": 42}, \"startTime\": 0,"
            + " \"nonAvvmBalances\":"
            + " {\"2657WMsDfac4x9k8K2uJ4AgRzMjESiunuBMoE37efQctC5jjf27pjuNGXA4BEDyDa\":"
            + " \"3000000000\"},"
            + " \"avvmDistr\": {}}");
    try (com.zw3rk.bean.diagnostics.snapshot.SnapshotUtxoStores.Stores second =
        buildGenesisBoot(dbDir, genesisFile)) {
      assertEquals(
          2, second.rawUtxo().size(), "the sibling joins the key: re-seeded, not reused");
    }
  }

  /**
   * WB-27: a symlinked sibling is followed (like {@code ConwayGenesis.readSibling}); a dangling
   * one fails the boot loudly instead of seeding without the carry-over.
   */
  @Test
  void symlinkedByronSiblingIsFollowedAndDanglingFailsLoudly(@TempDir Path dbDir)
      throws Exception {
    Path genesisFile = dbDir.resolve("shelley-genesis.json");
    Files.writeString(genesisFile, "{\"initialFunds\":{}}");
    Path realByron = dbDir.resolve("real-byron.json");
    Files.writeString(
        realByron,
        "{\"protocolConsts\": {\"protocolMagic\": 42}, \"startTime\": 0,"
            + " \"nonAvvmBalances\":"
            + " {\"2657WMsDfac4x9k8K2uJ4AgRzMjESiunuBMoE37efQctC5jjf27pjuNGXA4BEDyDa\":"
            + " \"3000000000\"},"
            + " \"avvmDistr\": {}}");
    Path link = dbDir.resolve("genesis.byron.json");
    Files.createSymbolicLink(link, realByron);
    try (com.zw3rk.bean.diagnostics.snapshot.SnapshotUtxoStores.Stores stores =
        buildGenesisBoot(dbDir, genesisFile)) {
      assertEquals(1, stores.rawUtxo().size(), "the linked sibling's carry-over seeds");
    }

    Files.delete(realByron);
    IOException dangling =
        assertThrows(
            IOException.class,
            () ->
                buildGenesisBoot(dbDir, genesisFile));
    assertTrue(
        dangling.getMessage().contains("dangling"),
        "the failure names the dangling sibling: " + dangling.getMessage());
  }

  /**
   * WB-27 (−): a Byron sibling that exists but does not parse fails the boot loudly instead of
   * seeding silently without its carry-over — a 1-output-short starting set with no signal would
   * be the same class of silent mismatch the v3 reader token exists to prevent.
   */
  @Test
  void corruptByronSiblingFailsLoudlyRatherThanSeedingWithoutCarryOver(@TempDir Path dbDir)
      throws Exception {
    Path genesisFile = dbDir.resolve("shelley-genesis.json");
    Files.writeString(genesisFile, "{\"initialFunds\":{}}");
    Files.writeString(dbDir.resolve("genesis.byron.json"), "{\"nonAvvmBalances\": 42}");

    IllegalArgumentException failure =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                buildGenesisBoot(dbDir, genesisFile));
    assertTrue(
        failure.getMessage().contains("byron-genesis"),
        "the failure names the genesis it could not read: " + failure.getMessage());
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
