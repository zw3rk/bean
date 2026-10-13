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
package com.zw3rk.bean.diagnostics.checkpoint;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.praos.PraosNonceCheckpoint;
import com.zw3rk.bean.diagnostics.checkpoint.LedgerCheckpointResume.Validated;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.DRepActivity;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.LedgerStateCheckpointCodec;
import com.zw3rk.bean.ledger.conway.Nonce;
import com.zw3rk.bean.ledger.conway.PraosNonces;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import com.zw3rk.bean.ledger.conway.VoteDelegationState;
import com.zw3rk.bean.ledger.conway.governance.GovStateCheckpointCodec;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * A governance checkpoint of the current format whose state tracks no DRep expiry is not resumed
 * from: the boot gate answers "no checkpoint", without throwing, and the node folds afresh from its
 * snapshot, whose {@code VState} has the expiries.
 *
 * <p>RATIFY leaves a DRep out of both sides of the ratio when it is not registered or when {@code
 * reCurrentEpoch > drepExpiry} (cardano-ledger {@code a8202cd7f3} {@code
 * eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Ratify.hs:264-267}; the same lines in the
 * relays' {@code cardano-ledger-conway-1.22.1.0}). A governance fold that could not read a
 * transaction, or that had no epoch or no {@code dRepActivity} for a fold that moves an expiry,
 * stops tracking the expiries, and its format-4 checkpoint stores "none". A node resumed from it
 * keeps that state whatever it folds, and tallies every later boundary with the conservative pair
 * (nobody expired, each Yes proven), which under-ratifies. Formats 1 to 3 were already refused for
 * the same lack ({@code Regression_b003_checkpoint_without_drep_expiry_is_refused}); this is the
 * format that can hold the expiries and does not.
 *
 * <p>The gate keeps no memory of a refusal. The checkpoint the fresh fold writes is judged on its
 * own: with its expiries it is resumed at the next boot, and without them (the fold lost them
 * again, for a cause that is the same on every boot of a build) it is refused again, which is one
 * more fold from the snapshot and never a boot that fails.
 */
final class Regression_x10_untracked_gov_checkpoint_is_refused {

  private static final long SETTLED_SLOT = 102L;
  private static final byte[] SETTLED_HASH = hashFor(3);
  private static final Credential DREP = new Credential(false, cred28(0xD0));

  /** The vote-delegation half of the checkpoint: one registered DRep, protocol major 10. */
  private static VoteDelegationState oneRegisteredDRep() {
    return VoteDelegationState.restore(Map.of(), Set.of(DREP), Map.of(), 10);
  }

  /** Format 4, a registered DRep, and no expiry for it: what a fold that lost them checkpoints. */
  private static byte[] untrackedGovernance() {
    return GovStateCheckpointCodec.encode(GovState.EMPTY, oneRegisteredDRep());
  }

  /** The same checkpoint with its expiries: the DRep's, and a dormant-epoch counter of 2. */
  private static byte[] trackedGovernance() {
    return GovStateCheckpointCodec.encode(
        GovState.EMPTY.withDRepActivity(DRepActivity.of(Map.of(DREP, 650L), 2L)),
        oneRegisteredDRep());
  }

  @Test
  void aCurrentFormatCheckpointWithoutDRepExpiriesIsNotResumedAndTheGateDoesNotThrow(
      @TempDir Path dir) throws Exception {
    try (ChainDb db = settledChain(dir)) {
      LedgerCheckpoint untracked = checkpoint(untrackedGovernance());
      // The blob is well-formed and of the current format: the refusal is about what it lacks.
      GovStateCheckpointCodec.GovStateCheckpoint decoded =
          GovStateCheckpointCodec.decode(untracked.governance());
      assertFalse(decoded.legacyWithoutDRepActivity(), "fixture: the current format, not 1 to 3");
      assertFalse(decoded.legacyWithoutMajor(), "fixture: the current format, not 1");
      assertFalse(decoded.gov().drepActivity().tracked(), "fixture: it tracks no DRep expiry");
      assertTrue(decoded.voteDelegation().isRegistered(DREP), "fixture: yet a DRep is registered");

      ByteArrayOutputStream err = new ByteArrayOutputStream();
      PrintStream savedErr = System.err;
      Optional<Validated> v;
      try {
        System.setErr(new PrintStream(err, true, StandardCharsets.UTF_8));
        v =
            assertDoesNotThrow(
                () ->
                    LedgerCheckpointResume.validate(
                        Optional.of(untracked), db, overlayPoint(), nonceCk()),
                "the gate never throws: the node must boot");
      } finally {
        System.setErr(savedErr);
      }
      assertTrue(
          v.isEmpty(),
          "a gov checkpoint that tracks no DRep expiry is not resumed from; the node refolds from"
              + " its snapshot (every other predicate holds here: overlay, settled chain, eta)");
      String said = err.toString(StandardCharsets.UTF_8);
      assertTrue(
          said.contains("slot " + SETTLED_SLOT + " NOT honoured")
              && said.contains("no DRep expiry"),
          "and the boot says which checkpoint it did not honour and why:\n" + said);
    }
  }

  /**
   * The valid neighbour: a state that tracks the expiries and holds none (no DRep is registered and
   * no epoch was dormant, what a chain without DReps checkpoints) is resumed. Only "not tracked" is
   * refused, never "nothing to track".
   */
  @Test
  void aCheckpointThatTracksNoDRepBecauseNoneIsRegisteredIsHonoured(@TempDir Path dir)
      throws Exception {
    try (ChainDb db = settledChain(dir)) {
      LedgerCheckpoint empty =
          checkpoint(
              GovStateCheckpointCodec.encode(
                  GovState.EMPTY.withDRepActivity(DRepActivity.EMPTY), VoteDelegationState.EMPTY));
      Optional<Validated> v =
          LedgerCheckpointResume.validate(Optional.of(empty), db, overlayPoint(), nonceCk());
      assertTrue(v.isPresent(), "a tracked state without a DRep is resumed from");
      DRepActivity resumed =
          LedgerCheckpointResume.restoreGovernance(v.orElseThrow()).gov().drepActivity();
      assertTrue(resumed.tracked(), "and the resumed governance state still tracks the expiries");
      assertEquals(Map.of(), resumed.expiries());
      assertEquals(0L, resumed.numDormantEpochs());
    }
  }

  /**
   * The refusal does not repeat by itself. The boot reads the checkpoint through the store; after a
   * refused one the node folds from its snapshot and its settled checkpointer overwrites the file.
   * That checkpoint is honoured when the fold kept the expiries, and refused again, still without a
   * throw, when the fold lost them again.
   */
  @Test
  void theCheckpointTheFreshFoldWritesIsJudgedOnItsOwn(@TempDir Path dir) throws Exception {
    Path store = dir.resolve("store");
    java.nio.file.Files.createDirectories(store);
    try (ChainDb db = settledChain(dir)) {
      LedgerCheckpointStore.write(store, checkpoint(untrackedGovernance()));
      assertTrue(
          LedgerCheckpointResume.validate(
                  LedgerCheckpointStore.load(store), db, overlayPoint(), nonceCk())
              .isEmpty(),
          "boot 1: the checkpoint without expiries is refused, so the node folds afresh");

      // The fresh fold started from the snapshot's VState and kept the expiries.
      LedgerCheckpointStore.write(store, checkpoint(trackedGovernance()));
      Optional<Validated> next =
          LedgerCheckpointResume.validate(
              LedgerCheckpointStore.load(store), db, overlayPoint(), nonceCk());
      assertTrue(next.isPresent(), "boot 2: the checkpoint that fold wrote is resumed from");
      DRepActivity resumed =
          LedgerCheckpointResume.restoreGovernance(next.orElseThrow()).gov().drepActivity();
      assertEquals(650L, resumed.expiryOf(DREP).orElseThrow(), "with the DRep's expiry");
      assertEquals(2L, resumed.numDormantEpochs(), "and the dormant-epoch counter");

      // A fold that lost the expiries again writes "none" again: refused again, never a throw.
      LedgerCheckpointStore.write(store, checkpoint(untrackedGovernance()));
      Optional<Validated> again =
          assertDoesNotThrow(
              () ->
                  LedgerCheckpointResume.validate(
                      LedgerCheckpointStore.load(store), db, overlayPoint(), nonceCk()));
      assertTrue(again.isEmpty(), "the next boot folds from the snapshot once more");
    }
  }

  // ---- fixtures (as LedgerCheckpointResumeTest builds them) ------------------------------------

  private static LedgerCheckpoint checkpoint(byte[] governance) {
    return new LedgerCheckpoint(Point.at(SETTLED_SLOT, SETTLED_HASH), sigmaBytes(), governance);
  }

  private static LedgerPoint overlayPoint() {
    return new LedgerPoint(SETTLED_SLOT, SETTLED_HASH);
  }

  private static ChainDb settledChain(Path dir) {
    ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 1);
    db.addBlock(new ChainDb.Block(0, 100, hashFor(1), hashFor(0), new byte[] {1}, new byte[] {2}));
    db.addBlock(new ChainDb.Block(1, 101, hashFor(2), hashFor(1), new byte[] {1}, new byte[] {2}));
    db.addBlock(new ChainDb.Block(2, 102, hashFor(3), hashFor(2), new byte[] {1}, new byte[] {2}));
    db.addBlock(new ChainDb.Block(3, 103, hashFor(4), hashFor(3), new byte[] {1}, new byte[] {2}));
    db.awaitSettled();
    return db;
  }

  private static Optional<PraosNonceCheckpoint> nonceCk() {
    Nonce n = Nonce.NEUTRAL;
    return Optional.of(
        new PraosNonceCheckpoint(
            SETTLED_SLOT, SETTLED_HASH, 0L, new PraosNonces(n, n, n, n, n), Map.of()));
  }

  private static byte[] sigmaBytes() {
    LedgerState ls = new LedgerState();
    StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of());
    ls.seedSnapshots(empty, empty, empty, 7L);
    return LedgerStateCheckpointCodec.encode(ls.snapshot());
  }

  private static byte[] cred28(int b) {
    byte[] a = new byte[28];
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
