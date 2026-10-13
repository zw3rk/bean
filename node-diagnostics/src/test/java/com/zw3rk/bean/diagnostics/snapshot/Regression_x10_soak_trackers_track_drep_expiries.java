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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.consensus.runtime.GovernanceTracker;
import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.consensus.utxo.SnapshotUtxoLsm;
import com.zw3rk.bean.diagnostics.checkpoint.LedgerCheckpointResume;
import com.zw3rk.bean.diagnostics.checkpoint.LedgerCheckpointSoakEngine;
import com.zw3rk.bean.diagnostics.checkpoint.LedgerCheckpointSoakEngine.Config;
import com.zw3rk.bean.diagnostics.checkpoint.LedgerCheckpointSoakEngine.RestoredTrackers;
import com.zw3rk.bean.diagnostics.checkpoint.LedgerCheckpointSoakEngine.RestoredTrackersFactory;
import com.zw3rk.bean.diagnostics.checkpoint.LedgerCheckpointSoakEngine.SoakReport;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.DRepActivity;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.LedgerStateCheckpointCodec;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import com.zw3rk.bean.ledger.conway.VoteDelegationState;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.storage.BloomFilter;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import com.zw3rk.bean.storage.LsmUtxoStore;
import com.zw3rk.bean.storage.RawUtxoStore;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The #157 real-db soak seeds its governance trackers with the DRep expiries of the snapshot's
 * {@code VState} and gives each of them {@code dRepActivity}, so the checkpoints it writes pass the
 * boot gate ({@link LedgerCheckpointResume#validate}) at every boundary, also past a block that
 * moves an expiry. The gate does not resume from a governance checkpoint whose state tracks no DRep
 * expiry, and a soak tracker seeded as before (the decoded governance state alone) writes exactly
 * that: the engine then reports the gate's refusal at every boundary it re-derives.
 *
 * <p>RATIFY leaves a DRep out of both sides of the ratio when it is not registered or when {@code
 * reCurrentEpoch > drepExpiry} (cardano-ledger {@code a8202cd7f3} {@code
 * eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Ratify.hs:264-267}; the same lines in the
 * relays' {@code cardano-ledger-conway-1.22.1.0}). The expiries a fold moves here are {@code
 * reg_drep}'s and {@code update_drep}'s ({@code Rules/GovCert.hs:210-232}, {@code :256-270} and
 * {@code computeDRepExpiryVersioned} at {@code :278-292}; relays {@code :213-235}, {@code :259-273}
 * and {@code :281-295}).
 */
final class Regression_x10_soak_trackers_track_drep_expiries {

  private static final EpochSchedule PREVIEW = EpochSchedule.forNetwork("preview");
  private static final long B1 = 86_500L; // epoch 1
  private static final long B2 = 173_000L; // epoch 2
  private static final long LIFETIME = 6L;
  private static final long DREP_ACTIVITY = 20L;

  /** Registered in the snapshot, expiring after epoch 30. */
  private static final Credential D1 = Credential.keyHash(fill(28, 0xD1));

  /** Registered by the first folded block. */
  private static final Credential D2 = Credential.keyHash(fill(28, 0xD2));

  /** {@code VState = [vsDReps, vsCommitteeState, vsNumDormantEpochs]}: D1, one dormant epoch. */
  private static byte[] snapshotVState() {
    CborWriter w = new CborWriter().writeArrayHeader(3).writeMapHeader(1);
    w.writeArrayHeader(2).writeUInt(0).writeBytes(D1.hash());
    // DRepState = [drepExpiry, drepAnchor, drepDeposit, drepDelegs]
    w.writeArrayHeader(4).writeUInt(30).writeArrayHeader(0).writeUInt(500_000_000L);
    w.writeArrayHeader(0);
    return w.writeMapHeader(0).writeUInt(1).toByteArray();
  }

  private static VoteDelegationState snapshotDelegations() {
    return VoteDelegationState.restore(Map.of(), Set.of(D1));
  }

  /** The soak's governance seed: the snapshot's state with its {@code VState}'s expiries. */
  private static GovState seededAsTheSoakSeeds(PrintStream progress) {
    return RealDbSoakRunner.withSnapshotDRepActivity(
        GovState.EMPTY, Regression_x10_soak_trackers_track_drep_expiries::snapshotVState, progress);
  }

  @Test
  void theSoakSeedTracksTheSnapshotsExpiriesAndItsCheckpointsPassTheGate(@TempDir Path dir)
      throws Exception {
    ByteArrayOutputStream said = new ByteArrayOutputStream();
    PrintStream out = new PrintStream(said, true, StandardCharsets.UTF_8);
    GovState seed = seededAsTheSoakSeeds(out);
    assertTrue(seed.drepActivity().tracked(), "the seed tracks the snapshot's DRep expiries");
    assertEquals(30L, seed.drepActivity().expiryOf(D1).orElseThrow(), "drepExpiry of vsDReps");
    assertEquals(1L, seed.drepActivity().numDormantEpochs(), "vsNumDormantEpochs");

    try (ChainDb db = chain(dir.resolve("chain"))) {
      Stores stores = newStores(dir.resolve("overlay"));
      GovernanceTracker fresh =
          RealDbSoakRunner.governanceTracker(
              seed, snapshotDelegations(), PREVIEW, LIFETIME, DREP_ACTIVITY);
      SoakReport report =
          LedgerCheckpointSoakEngine.run(
              db,
              stores.utxo,
              seededSigma(),
              fresh,
              PREVIEW,
              SNAPSHOT,
              dir.resolve("work"),
              restoreAsTheSoakRestores(),
              Config.defaults(),
              out);
      stores.close();

      String log = said.toString(StandardCharsets.UTF_8);
      assertEquals(2, report.boundariesCrossed(), "the chain crosses two epoch boundaries");
      assertEquals(2, report.rederiveChecks(), "the gate ran at both");
      assertEquals(
          0,
          report.rederiveDivergences(),
          "a checkpoint of the seeded tracker passes the boot gate at every boundary:\n" + log);
      assertEquals(
          1, report.shadowCrossings(), "the pair restored at the first boundary crossed the next");
      assertEquals(0, report.shadowDivergences(), "and folded the DRep update as the fresh pair");
      assertTrue(report.tipShadowMatch(), "to the tip");
      assertTrue(report.clean(), "zero divergence:\n" + log);

      // The fold moved two expiries and still tracks them: it had dRepActivity for both.
      DRepActivity folded = fresh.govState().drepActivity();
      assertTrue(folded.tracked(), "the fold kept tracking past a reg_drep and an update_drep");
      assertEquals(
          0L + DREP_ACTIVITY,
          folded.expiryOf(D2).orElseThrow(),
          "reg_drep in epoch 0, bootstrap phase: epoch + dRepActivity");
      assertEquals(
          2L + DREP_ACTIVITY - 1L,
          folded.expiryOf(D1).orElseThrow(),
          "update_drep in epoch 2: epoch + dRepActivity - the dormant epoch of the snapshot");
    }
  }

  /**
   * The gate still refuses what the soak wrote before: the same chain under a tracker seeded with
   * the decoded governance state alone. Every boundary's checkpoint tracks no DRep expiry, so the
   * engine counts the gate's refusal at each and restores nothing.
   */
  @Test
  void aSoakTrackerWithoutTheSnapshotsExpiriesIsRefusedAtEveryBoundary(@TempDir Path dir)
      throws Exception {
    ByteArrayOutputStream said = new ByteArrayOutputStream();
    PrintStream out = new PrintStream(said, true, StandardCharsets.UTF_8);
    try (ChainDb db = chain(dir.resolve("chain"))) {
      Stores stores = newStores(dir.resolve("overlay"));
      GovernanceTracker unseeded =
          RealDbSoakRunner.governanceTracker(
              GovState.EMPTY, snapshotDelegations(), PREVIEW, LIFETIME, DREP_ACTIVITY);
      SoakReport report =
          LedgerCheckpointSoakEngine.run(
              db,
              stores.utxo,
              seededSigma(),
              unseeded,
              PREVIEW,
              SNAPSHOT,
              dir.resolve("work"),
              restoreAsTheSoakRestores(),
              Config.defaults(),
              out);
      stores.close();

      assertFalse(unseeded.govState().drepActivity().tracked(), "fixture: no expiry is tracked");
      assertEquals(2, report.rederiveChecks());
      assertEquals(
          2, report.rederiveDivergences(), "the gate refuses the checkpoint of each boundary");
      assertEquals(0, report.shadowCrossings(), "so no pair is restored from one");
      assertFalse(report.clean(), "and the soak is not clean");
      assertTrue(
          said.toString(StandardCharsets.UTF_8).contains("DIVERGENCE (validate)"),
          "the engine names the gate");
    }
  }

  /** A {@code VState} of another shape leaves the seed without expiries and the soak says so. */
  @Test
  void anUnreadableVStateLeavesTheSeedUntrackedAndSaysSo() {
    ByteArrayOutputStream said = new ByteArrayOutputStream();
    byte[] twoFields =
        new CborWriter().writeArrayHeader(2).writeMapHeader(0).writeMapHeader(0).toByteArray();
    GovState seed =
        RealDbSoakRunner.withSnapshotDRepActivity(
            GovState.EMPTY, () -> twoFields, new PrintStream(said, true, StandardCharsets.UTF_8));
    assertFalse(seed.drepActivity().tracked(), "no expiry is guessed");
    assertTrue(
        said.toString(StandardCharsets.UTF_8).contains("snapshot DRep expiries unavailable"),
        said.toString(StandardCharsets.UTF_8));
    assertEquals(
        -1L, RealDbSoakRunner.dRepActivityOrUnknown(twoFields), "nor a dRepActivity from garbage");
  }

  /**
   * The fresh, the settled and every restored governance tracker of the soak are built by {@code
   * governanceTracker}, and the snapshot seed goes through {@code withSnapshotDRepActivity}. A real
   * run needs an immutable db and a snapshot bundle this module has no fixture for, so the wiring
   * is pinned on the source, as {@code RealDbSoakRunnerTest} pins the protocol-major seed.
   */
  @Test
  void everyGovernanceTrackerOfTheSoakIsBuiltWithTheExpiriesWiring() throws Exception {
    String source = Files.readString(sourceFile());
    assertEquals(
        1,
        occurrences(source, "new GovernanceTracker("),
        "one construction site: governanceTracker, which also sets dRepActivity");
    int built = source.indexOf("static GovernanceTracker governanceTracker(");
    assertTrue(built >= 0, "governanceTracker exists");
    assertTrue(
        source.indexOf("new GovernanceTracker(") > built
            && source.indexOf(".setDRepActivity(") > built,
        "and is where the tracker is constructed and given dRepActivity");
    assertEquals(
        2,
        occurrences(source, "withSnapshotDRepActivity("),
        "the snapshot seed is given the VState's expiries (the definition and its one call)");
    assertTrue(
        source.contains("() -> SnapshotLoader.rawVState(snapshot)"),
        "from the VState of the snapshot the soak boots from");
  }

  // ---- the soak's restore, with this test's sigma ---------------------------------------------

  /** Sigma as the engine's own test restores it; governance as {@code RealDbSoakRunner} does. */
  private static RestoredTrackersFactory restoreAsTheSoakRestores() {
    return (validated, overlay) -> {
      LedgerState ls = new LedgerState();
      ls.restore(LedgerStateCheckpointCodec.decode(validated.checkpoint().sigma()));
      overlay.forEachLiveOutput(ls::seedUtxo);
      var gc = LedgerCheckpointResume.restoreGovernance(validated);
      return new RestoredTrackers(
          new LedgerStateTracker(ls, PREVIEW),
          RealDbSoakRunner.governanceTracker(
              gc.gov(), gc.voteDelegation(), PREVIEW, LIFETIME, DREP_ACTIVITY));
    };
  }

  // ---- fixtures (the chain shape of LedgerCheckpointSoakEngineTest) ---------------------------

  private static final LedgerPoint SNAPSHOT = new LedgerPoint(50, hashFor(0));

  /**
   * Four blocks on a k=1 store: {@code reg_drep} D2 in epoch 0, the first block of epoch 1, {@code
   * update_drep} D1 in the first block of epoch 2, and the volatile tip.
   */
  private static ChainDb chain(Path dir) {
    ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 1);
    db.addBlock(block(0, 100, block(certBody(regDRep(D2)))));
    db.addBlock(block(1, B1, block()));
    db.addBlock(block(2, B2, block(certBody(updateDRep(D1)))));
    db.addBlock(block(3, B2 + 10, block()));
    db.awaitSettled();
    return db;
  }

  private static ChainDb.Block block(long no, long slot, byte[] raw) {
    return new ChainDb.Block(no, slot, hashFor(no + 1), hashFor(no), bareHeader(), raw);
  }

  private static LedgerStateTracker seededSigma() {
    LedgerState ls = new LedgerState();
    StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of());
    ls.seedSnapshots(empty, empty, empty, 0L);
    return new LedgerStateTracker(ls, PREVIEW);
  }

  private record Stores(SnapshotUtxoLsm utxo, AutoCloseable[] toClose) {
    void close() throws Exception {
      for (AutoCloseable c : toClose) {
        c.close();
      }
    }
  }

  private static Stores newStores(Path dir) throws Exception {
    byte[] address = new byte[29];
    address[0] = 0x60;
    Arrays.fill(address, 1, 29, (byte) 1);
    byte[] output =
        new CborWriter()
            .writeMapHeader(2)
            .writeUInt(0)
            .writeBytes(address)
            .writeUInt(1)
            .writeUInt(9_000L)
            .toByteArray();
    RawUtxoStore base =
        RawUtxoStore.build(
            dir.resolve("base"),
            List.of(new RawUtxoStore.Entry(fill(32, 0xAA), 0, output)).iterator());
    LsmUtxoStore overlay =
        LsmUtxoStore.create(dir.resolve("overlay"), BloomFilter.DEFAULT_BITS_PER_KEY);
    SnapshotUtxoLsm utxo = new SnapshotUtxoLsm(null, 0, base, overlay, SNAPSHOT, 16, 8, null);
    return new Stores(utxo, new AutoCloseable[] {overlay, base});
  }

  /** {@code reg_drep = (16, drep_credential, coin, anchor / nil)}. */
  private static byte[] regDRep(Credential drep) {
    return new CborWriter()
        .writeArrayHeader(4)
        .writeUInt(16)
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeBytes(drep.hash())
        .writeUInt(500_000_000L)
        .writeNull()
        .toByteArray();
  }

  /** {@code update_drep = (18, drep_credential, anchor / nil)}. */
  private static byte[] updateDRep(Credential drep) {
    return new CborWriter()
        .writeArrayHeader(3)
        .writeUInt(18)
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeBytes(drep.hash())
        .writeNull()
        .toByteArray();
  }

  /** A transaction body with no input, no output, a zero fee and one certificate. */
  private static byte[] certBody(byte[] certificate) {
    return new CborWriter()
        .writeMapHeader(4)
        .writeUInt(0)
        .writeArrayHeader(0)
        .writeUInt(1)
        .writeArrayHeader(0)
        .writeUInt(2)
        .writeUInt(0)
        .writeUInt(4)
        .writeArrayHeader(1)
        .writeEncoded(certificate)
        .toByteArray();
  }

  private static byte[] block(byte[]... txBodies) {
    CborWriter b =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(BlockView.CONWAY_BLOCK)
            .writeArrayHeader(5)
            .writeEncoded(bareHeader())
            .writeArrayHeader(txBodies.length);
    for (byte[] body : txBodies) {
      b.writeEncoded(body);
    }
    b.writeArrayHeader(txBodies.length);
    for (int i = 0; i < txBodies.length; i++) {
      b.writeMapHeader(0);
    }
    return b.writeMapHeader(0).writeArrayHeader(0).toByteArray();
  }

  private static byte[] bareHeader() {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeArrayHeader(10)
        .writeUInt(1)
        .writeUInt(1)
        .writeBytes(new byte[32])
        .writeBytes(new byte[32])
        .writeBytes(new byte[32])
        .writeArrayHeader(2)
        .writeBytes(new byte[64])
        .writeBytes(new byte[80])
        .writeUInt(1)
        .writeBytes(new byte[32])
        .writeArrayHeader(4)
        .writeBytes(new byte[32])
        .writeUInt(0)
        .writeUInt(0)
        .writeBytes(new byte[64])
        .writeArrayHeader(2)
        .writeUInt(9)
        .writeUInt(0)
        .writeBytes(new byte[448])
        .toByteArray();
  }

  private static int occurrences(String source, String needle) {
    int count = 0;
    for (int at = source.indexOf(needle); at >= 0; at = source.indexOf(needle, at + 1)) {
      count++;
    }
    return count;
  }

  private static Path sourceFile() {
    Path inModule =
        Path.of(
            "src",
            "main",
            "java",
            "com",
            "zw3rk",
            "bean",
            "diagnostics",
            "snapshot",
            "RealDbSoakRunner.java");
    return List.of(Path.of("node-diagnostics").resolve(inModule), inModule).stream()
        .filter(Files::isRegularFile)
        .findFirst()
        .orElseThrow(() -> new IllegalStateException("RealDbSoakRunner source not found"));
  }

  private static byte[] fill(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static byte[] hashFor(long n) {
    byte[] h = new byte[32];
    for (int i = 0; i < 8; i++) {
      h[i] = (byte) (n >>> (8 * i));
    }
    return h;
  }
}
