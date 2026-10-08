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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.praos.PraosNonceCheckpoint;
import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.Nonce;
import com.zw3rk.bean.ledger.conway.PoolDistribution;
import com.zw3rk.bean.ledger.conway.PraosNonces;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.node.sync.SettledCatchUpBoot;
import com.zw3rk.bean.node.sync.SettledCatchUpMetrics;
import com.zw3rk.bean.node.sync.SettledCatchUpStore;
import com.zw3rk.bean.node.sync.SyntheticConwayChain;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Workstream W4, the production composition of the stage (supervisor finding, round 3): the real
 * {@link PeerHeaderValidator} from {@link MultiPeerFollowBoot#validatorFactory}, the validator
 * comparison that gates the nonce checkpoint, the fold of a stored chain on a resume, and {@link
 * SettledCatchUpWiring#multiPeer} over a synthesized snapshot.
 */
final class Regression_fs_w4_settled_catch_up_composition {

  private static final EpochSchedule TEN_SLOT_EPOCHS = new EpochSchedule(10, 0, 0, 10);
  private static final PraosParams PRAOS = new PraosParams(10, Ratio.of(3, 10), 129_600L, 62);
  private static final byte[] BASE = filled(32, 0xB0);

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static PraosNonces nonces(int b) {
    return new PraosNonces(
        new Nonce(filled(32, b)),
        new Nonce(filled(32, b + 1)),
        new Nonce(filled(32, b + 2)),
        new Nonce(filled(32, b + 3)),
        new Nonce(filled(32, b + 4)));
  }

  /** A validator built the way the follower builds one (the shared construction site). */
  private static PeerHeaderValidator validator(PraosNonces seed) {
    return MultiPeerFollowBoot.validatorFactory(
            seed,
            0L,
            new HashMap<>(),
            0L,
            new PoolDistribution(List.of(), 0L),
            TEN_SLOT_EPOCHS,
            PRAOS,
            null,
            null)
        .get();
  }

  /** Six stored blocks from {@code root}, slots 5 to 25, as a stage leaves them. */
  private static void fill(ChainDb db, byte[] root) {
    byte[] prev = root;
    long[] slots = {5, 7, 8, 15, 17, 25};
    for (int i = 0; i < slots.length; i++) {
      byte[] ns8 =
          SyntheticConwayChain.ns8Header(i, slots[i], prev, 0x30 + i, filled(32, 0xA0), 7 + i);
      byte[] hash = BlockHeader.decode(ns8).headerHash();
      assertTrue(db.addBlock(new ChainDb.Block(i, slots[i], hash, prev, ns8, new byte[] {1})));
      prev = hash;
    }
    db.awaitSettled();
  }

  private static Optional<PraosNonceCheckpoint> writeAt(
      ChainDb db, Path file, java.util.function.Predicate<PraosNonceCheckpoint> ok) {
    return TurboResidueNonceCheckpoint.writeAtHandoff(
        db,
        nonces(1),
        0L,
        new HashMap<>(),
        BASE,
        Long.MIN_VALUE,
        TEN_SLOT_EPOCHS,
        PRAOS.randomnessStabilisationWindow(),
        file,
        ok);
  }

  // ── (a) the comparison that gates the nonce checkpoint ──

  @Test
  void theCheckpointIsWrittenOnlyWhenTheValidatingValidatorHoldsTheFoldedState(@TempDir Path dir) {
    try (ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("chain.db")), 2160)) {
      fill(db, BASE);
      Point tip = db.tip().map(b -> Point.at(b.slotNo(), b.hash())).orElseThrow();
      Point snapshot = Point.at(1, BASE);

      PeerHeaderValidator equal = validator(nonces(1));
      SettledCatchUpWiring.foldStoredChain(equal, db, null, snapshot);
      Path file = dir.resolve("praos-nonce");
      assertTrue(
          writeAt(db, file, folded -> SettledCatchUpWiring.validatorAgrees(equal, folded, tip))
              .isPresent(),
          "a validator in the folded state lets the checkpoint be written");
      assertTrue(Files.exists(file));
      Files.delete(file);

      PeerHeaderValidator otherNonces = validator(nonces(0x70));
      SettledCatchUpWiring.foldStoredChain(otherNonces, db, null, snapshot);
      assertTrue(
          writeAt(
                  db,
                  file,
                  folded -> SettledCatchUpWiring.validatorAgrees(otherNonces, folded, tip))
              .isEmpty(),
          "a validator whose nonces differ refuses the checkpoint");
      assertTrue(Files.notExists(file), "and nothing is written");

      PeerHeaderValidator unfolded = validator(nonces(1));
      assertTrue(
          writeAt(db, file, folded -> SettledCatchUpWiring.validatorAgrees(unfolded, folded, tip))
              .isEmpty(),
          "a validator that has not reached the handoff tip refuses the checkpoint");
      assertTrue(Files.notExists(file));
    } catch (java.io.IOException e) {
      throw new AssertionError(e);
    }
  }

  // ── (b) a stored chain from an earlier, interrupted stage ──

  @Test
  void afterAResumeTheValidatorStandsAtTheStoredTip(@TempDir Path dir) {
    try (ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("chain.db")), 2160)) {
      fill(db, BASE);
      PeerHeaderValidator v = validator(nonces(1));
      SettledCatchUpWiring.foldStoredChain(v, db, null, Point.at(1, BASE));
      assertEquals(25L, v.lastFoldedSlot(), "folded through the stored tip");
      assertEquals(2L, v.currentEpoch(), "and in the epoch of the tip");
    }
  }

  @Test
  void aStoredChainThatDoesNotDescendFromTheSnapshotIsRefused(@TempDir Path dir) {
    try (ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("chain.db")), 2160)) {
      fill(db, filled(32, 0xC1)); // a store left by another snapshot
      PeerHeaderValidator v = validator(nonces(1));
      assertThrows(
          IllegalStateException.class,
          () -> SettledCatchUpWiring.foldStoredChain(v, db, null, Point.at(1, BASE)));
    }
  }

  // ── SettledCatchUpWiring#multiPeer over a synthesized snapshot ──

  private record Wired(SettledCatchUpBoot.Deps deps, Point snapshot) {}

  private static final class CountingSink implements BlockSink {
    @Override
    public void applyBlock(LedgerPoint point, byte[] rawBlock) {}

    @Override
    public void rollbackTo(LedgerPoint point) {}
  }

  private static SettledCatchUpBoot.Deps multiPeer(Path dir, ChainDb db, Point snapshot)
      throws Exception {
    Path state = dir.resolve("state");
    SnapshotBootFixture.writeState(state);
    return SettledCatchUpWiring.multiPeer(
        List.of("127.0.0.1:1", "127.0.0.1:2"),
        new NetworkTarget("127.0.0.1", 1, 2L),
        "preview",
        Files.readAllBytes(state),
        snapshot,
        PRAOS,
        db,
        dir,
        new CountingSink(),
        null,
        null,
        false,
        () -> true,
        null,
        null,
        null,
        Optional.empty());
  }

  @Test
  void aHeaderThatTheFollowersValidatorRefusesIsRefusedAndNothingIsStored(@TempDir Path dir)
      throws Exception {
    Point snapshot = Point.at(SnapshotBootFixture.SLOT, filled(32, 0xAB));
    try (ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("chain.db")), 2160)) {
      SettledCatchUpBoot.Deps deps = multiPeer(dir, db, snapshot);
      assertNotNull(deps);
      // A block that links onto the snapshot, with a header signature the validator cannot verify.
      byte[] block =
          SyntheticConwayChain.block(
              SnapshotBootFixture.BLOCK_NO + 1,
              SnapshotBootFixture.SLOT + 20,
              snapshot.hash(),
              0x31,
              filled(32, 0xA0),
              3);
      SettledCatchUpStore.Checks noBody =
          new SettledCatchUpStore.Checks(
              null, deps.checks().header(), null, deps.checks().applier());
      SettledCatchUpStore store =
          new SettledCatchUpStore(db, snapshot, noBody, p -> true, () -> null, () -> {});
      SettledCatchUpStore.Refusal refused =
          assertThrows(
              SettledCatchUpStore.Refusal.class, () -> store.applyAndStore(List.of(block)));
      assertEquals(SettledCatchUpMetrics.Reason.HEADER_REFUSED, refused.reason());
      assertTrue(db.tip().isEmpty(), "nothing was stored");
      assertEquals(1, store.headerRefusals());
    }
  }

  @Test
  void theStageIsNotBuiltOverAStoreThatDoesNotDescendFromTheSnapshot(@TempDir Path dir)
      throws Exception {
    Point snapshot = Point.at(SnapshotBootFixture.SLOT, filled(32, 0xAB));
    try (ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("chain.db")), 2160)) {
      fill(db, filled(32, 0xC1));
      assertThrows(IllegalStateException.class, () -> multiPeer(dir, db, snapshot));
    }
  }

  @Test
  void aSwitchedOnStageOverAStaleStoreIsAWarningAndACountNotAnEngine(@TempDir Path dir)
      throws Exception {
    Point snapshot = Point.at(SnapshotBootFixture.SLOT, filled(32, 0xAB));
    String saved = System.getProperty(SettledCatchUpBoot.PROPERTY);
    try (ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("chain.db")), 2160)) {
      fill(db, filled(32, 0xC1));
      System.setProperty(SettledCatchUpBoot.PROPERTY, "true");
      long before = SettledCatchUpMetrics.fallbackCount(SettledCatchUpMetrics.Reason.UNWIRED);
      SettledCatchUpBoot.Report report =
          SettledCatchUpBoot.maybeRunMultiPeer(
              () -> {
                try {
                  return multiPeer(dir, db, snapshot);
                } catch (Exception e) {
                  throw new IllegalStateException(e);
                }
              });
      assertFalse(report.ran());
      assertEquals(SettledCatchUpMetrics.Reason.UNWIRED, report.fallbackReason());
      assertEquals(
          before + 1, SettledCatchUpMetrics.fallbackCount(SettledCatchUpMetrics.Reason.UNWIRED));
    } finally {
      if (saved == null) {
        System.clearProperty(SettledCatchUpBoot.PROPERTY);
      } else {
        System.setProperty(SettledCatchUpBoot.PROPERTY, saved);
      }
    }
  }

  @Test
  void theStageGateCountersAreOnTheMetricsLine() {
    // Plan 3.3 item 3: a MONITOR divergence inside the stage is logged AND counted. The stage's own
    // gate object is on no follower line, so its outcomes are published by the stage.
    MultiPeerBranchLedgerGate gate =
        MultiPeerBranchLedgerGate.configure(
            new BlockValidator(Map.of(), null, -1),
            MultiPeerBranchLedgerGate.Mode.MONITOR,
            false,
            null,
            8);
    byte[] prev = filled(32, 0xB0);
    byte[] raw = SyntheticConwayChain.block(1, 101, prev, 0x30, filled(32, 0xA0), 3);
    byte[] hash = SyntheticConwayChain.hashOf(raw);
    ReorgCoordinator.ForkBlock block =
        new ReorgCoordinator.ForkBlock(
            new ChainDb.Block(1, 101, hash, prev, new byte[0], raw),
            new LedgerPoint(101, hash),
            raw);
    SettledCatchUpWiring.ledgerJudge(gate).judge(List.of(block));
    String text = SettledCatchUpMetrics.render();
    assertTrue(
        text.contains("bean_sync_fast_catchup_ledger_gate_total{outcome=\"validated\"} 1\n"), text);
    assertTrue(text.contains("{outcome=\"divergent\"} "), text);
    assertTrue(text.contains("{outcome=\"unavailable\"} "), text);
    assertTrue(text.contains("{outcome=\"refused\"} "), text);
    gate.close();
  }
}
