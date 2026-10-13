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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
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
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * A node must still boot on a store written by a build from before the governance checkpoint held
 * DRep expiries (format 3 and older; the build deployed on 2026-10-13 writes format 3). It may not
 * resume from that checkpoint: RATIFY leaves a DRep out of the ratio when {@code reCurrentEpoch >
 * drepExpiry} (cardano-ledger {@code a8202cd7f3} {@code
 * eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Ratify.hs:267}), the expiry moves with every
 * DRep vote, {@code update_drep} and dormant epoch ({@code Rules/Certs.hs:266-338}), and a format-3
 * checkpoint holds none of it. The boot gate therefore answers "no checkpoint", without throwing,
 * and the node folds afresh from its snapshot, whose {@code VState} has the expiries.
 */
final class Regression_b003_checkpoint_without_drep_expiry_is_refused {

  private static final long SETTLED_SLOT = 102L;
  private static final byte[] SETTLED_HASH = hashFor(3);

  /** The gov blob of the deployed build: format 3, a registered DRep, protocol major 10. */
  private static byte[] formatThreeGovernance() {
    CborWriter w = new CborWriter();
    w.writeArrayHeader(11).writeText("bean-gov-checkpoint").writeUInt(3);
    w.writeMapHeader(0); // tabled
    w.writeMapHeader(0); // votes
    w.writeMapHeader(0); // meta
    w.writeMapHeader(0); // delegations
    w.writeArrayHeader(1).writeArrayHeader(2).writeBool(false).writeBytes(cred28(0xD0)); // DReps
    w.writeUInt(10); // enacted major
    w.writeMapHeader(0); // drepDelegs
    w.writeNull(); // snapshotEpoch
    w.writeMapHeader(0); // snapshot pulser
    return w.toByteArray();
  }

  @Test
  void aCheckpointOfTheDeployedBuildIsNotResumedAndTheGateDoesNotThrow(@TempDir Path dir)
      throws Exception {
    try (ChainDb db = settledChain(dir)) {
      LedgerCheckpoint old =
          new LedgerCheckpoint(
              Point.at(SETTLED_SLOT, SETTLED_HASH), sigmaBytes(), formatThreeGovernance());
      // The blob itself is well-formed: the refusal below is about what it lacks.
      assertTrue(GovStateCheckpointCodec.decode(old.governance()).legacyWithoutDRepActivity());

      Optional<Validated> v =
          assertDoesNotThrow(
              () ->
                  LedgerCheckpointResume.validate(
                      Optional.of(old), db, new LedgerPoint(SETTLED_SLOT, SETTLED_HASH), nonceCk()),
              "the gate never throws: the node must boot");
      assertTrue(
          v.isEmpty(),
          "a gov checkpoint without DRep expiries is not resumed from; the node refolds from its"
              + " snapshot (every other predicate holds here: overlay, settled chain, eta)");
    }
  }

  /** The valid neighbour: the same checkpoint in format 4, with its expiries, is honoured. */
  @Test
  void theSameCheckpointWithItsExpiriesIsHonoured(@TempDir Path dir) throws Exception {
    try (ChainDb db = settledChain(dir)) {
      byte[] gov =
          GovStateCheckpointCodec.encode(
              GovState.EMPTY.withDRepActivity(
                  DRepActivity.of(Map.of(new Credential(false, cred28(0xD0)), 650L), 0)),
              VoteDelegationState.EMPTY);
      LedgerCheckpoint current =
          new LedgerCheckpoint(Point.at(SETTLED_SLOT, SETTLED_HASH), sigmaBytes(), gov);
      Optional<Validated> v =
          LedgerCheckpointResume.validate(
              Optional.of(current), db, new LedgerPoint(SETTLED_SLOT, SETTLED_HASH), nonceCk());
      assertTrue(v.isPresent(), "format 4 is resumed from");
      assertTrue(
          LedgerCheckpointResume.restoreGovernance(v.orElseThrow())
              .gov()
              .drepActivity()
              .expiryOf(new Credential(false, cred28(0xD0)))
              .isPresent(),
          "and the resumed governance state holds the expiry");
    }
  }

  // ---- fixtures (as LedgerCheckpointResumeTest builds them) ------------------------------------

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
