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
package com.zw3rk.bean.node.sync;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.protocols.ProtocolException;
import com.zw3rk.bean.node.replay.MultiEraReplay;
import com.zw3rk.bean.storage.ImmutableDb;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * P22: the from-genesis store refuses a block whose slot does not advance past its predecessor's.
 *
 * <p>The rule is {@code prtlSeqChecks}: {@code unless (sL < slot)} fails with {@code
 * WrongSlotIntervalPrtclSeq}. At the pin (cardano-ledger a8202cd7f3): {@code
 * libs/cardano-protocol-tpraos/src/Cardano/Protocol/TPraos/Rules/Prtcl.hs:231}; the relays'
 * revision (cardano-ledger-conway-1.22.1.0) has the same line at {@code :236}. The running node
 * enforces it in the header envelope (ouroboros-consensus {@code HeaderValidation.hs}, {@code
 * validateEnvelope}: the slot must reach {@code minimumNextSlotNo}, by default {@code succ} of the
 * tip's slot).
 *
 * <p>One pair may share a slot: a Byron epoch boundary block and the main block after it
 * (ouroboros-consensus {@code Byron/Ledger/HeaderValidation.hs}, {@code minimumNextSlotNo}: only
 * the {@code (IsEBB, IsNotEBB)} transition keeps the slot). The boundary block's slot is the first
 * slot of its epoch (pin {@code
 * eras/byron/ledger/impl/src/Cardano/Chain/Byron/API/Validation.hs:183-196}).
 *
 * <p>The store compared previous hashes only, so a linked run with a slot that went backwards, or
 * with a slot above the signed 64-bit range, was appended and the import reported success.
 */
final class Regression_p22_chainstore_refuses_a_slot_that_does_not_advance {

  private static final byte[] ISSUER = SyntheticConwayChain.filled(32, 0xA0);
  private static final byte[] GENESIS_MARKER = new byte[0];
  private static final byte[] BYRON_GENESIS_HASH = SyntheticConwayChain.filled(32, 0x5F);

  private static byte[] conway(long blockNo, long slot, byte[] prevHash) {
    return SyntheticConwayChain.block(blockNo, slot, prevHash, 0x30 + (int) blockNo, ISSUER, 3);
  }

  private static ChainStore store(ImmutableDb db) {
    return new ChainStore(new MultiEraReplay(2_000_000L), db);
  }

  // ------------------------------------------------------------------------------- the refusals

  @Test
  void aSlotThatGoesBackwardsInsideABatchIsRefused(@TempDir Path dir) {
    byte[] b0 = conway(0, 10, GENESIS_MARKER);
    byte[] b1 = conway(1, 30, SyntheticConwayChain.hashOf(b0));
    byte[] b2 = conway(2, 20, SyntheticConwayChain.hashOf(b1));
    try (ImmutableDb db = new ImmutableDb(dir.resolve("chain.db"))) {
      ChainStore store = store(db);

      ProtocolException halted =
          assertThrows(
              ProtocolException.class,
              () -> store.applyAndStore(List.of(b0, b1, b2)),
              "slots 10, 30, 20: the third block does not advance");
      assertTrue(
          halted.getMessage().contains("slot"),
          "the halt names the condition: " + halted.getMessage());
      assertEquals(0, db.size(), "the batch is refused as a whole");
    }
  }

  @Test
  void aSlotThatGoesBackwardsAcrossTheStoredTipIsRefused(@TempDir Path dir) {
    byte[] b0 = conway(0, 10, GENESIS_MARKER);
    byte[] b1 = conway(1, 30, SyntheticConwayChain.hashOf(b0));
    byte[] b2 = conway(2, 20, SyntheticConwayChain.hashOf(b1));
    Path file = dir.resolve("chain.db");
    try (ImmutableDb db = new ImmutableDb(file)) {
      store(db).applyAndStore(List.of(b0, b1));
    }
    try (ImmutableDb db = new ImmutableDb(file)) {
      ChainStore resumed = store(db);

      assertThrows(
          ProtocolException.class,
          () -> resumed.applyAndStore(List.of(b2)),
          "slot 20 does not advance past the stored tip's slot 30");
      assertEquals(2, db.size(), "nothing was appended");
      assertArrayEquals(
          SyntheticConwayChain.hashOf(b1), db.tip().orElseThrow().hash(), "the tip is unchanged");
    }
  }

  @Test
  void twoShelleyFamilyBlocksCannotShareASlot(@TempDir Path dir) {
    byte[] b0 = conway(0, 10, GENESIS_MARKER);
    byte[] b1 = conway(1, 10, SyntheticConwayChain.hashOf(b0));
    try (ImmutableDb db = new ImmutableDb(dir.resolve("chain.db"))) {
      ChainStore store = store(db);

      assertThrows(
          ProtocolException.class,
          () -> store.applyAndStore(List.of(b0, b1)),
          "the slot must be strictly later (sL < slot)");
      assertEquals(0, db.size());
    }
  }

  @Test
  void aSlotAboveTheSigned64BitRangeIsRefused(@TempDir Path dir) {
    // 2^63 as a CBOR unsigned integer; it reads back as a negative long.
    byte[] b0 = conway(0, Long.MIN_VALUE, GENESIS_MARKER);
    try (ImmutableDb db = new ImmutableDb(dir.resolve("chain.db"))) {
      ChainStore store = store(db);

      assertThrows(
          ProtocolException.class,
          () -> store.applyAndStore(List.of(b0)),
          "the settled store cannot index this slot; the batch must be refused, not written");
      assertEquals(0, db.size());
    }
  }

  @Test
  void onlyTheBlockAfterABoundaryBlockMayShareItsSlot(@TempDir Path dir) {
    byte[] ebb = SyntheticByronChain.boundary(0, BYRON_GENESIS_HASH);
    byte[] first = SyntheticByronChain.main(0, 0, SyntheticByronChain.hashOf(ebb));
    byte[] sameSlotAgain = SyntheticByronChain.main(0, 0, SyntheticByronChain.hashOf(first));
    try (ImmutableDb db = new ImmutableDb(dir.resolve("chain.db"))) {
      ChainStore store = store(db);

      assertThrows(
          ProtocolException.class,
          () -> store.applyAndStore(List.of(ebb, first, sameSlotAgain)),
          "a main block after a main block must be in a later slot");
      assertEquals(0, db.size());
    }
  }

  @Test
  void aBoundaryBlockMustBeLaterThanItsPredecessor(@TempDir Path dir) {
    byte[] ebb0 = SyntheticByronChain.boundary(0, BYRON_GENESIS_HASH);
    // The first slot of epoch 1 (absolute slot 21600), then the boundary block of epoch 1 in the
    // same slot: only a boundary block's successor may share a slot, not its predecessor.
    byte[] main = SyntheticByronChain.main(1, 0, SyntheticByronChain.hashOf(ebb0));
    byte[] ebb1 = SyntheticByronChain.boundary(1, SyntheticByronChain.hashOf(main));
    try (ImmutableDb db = new ImmutableDb(dir.resolve("chain.db"))) {
      ChainStore store = store(db);

      assertThrows(ProtocolException.class, () -> store.applyAndStore(List.of(ebb0, main, ebb1)));
      assertEquals(0, db.size());
    }
  }

  // ------------------------------------------------------------------- the valid neighbours

  @Test
  void aStrictlyAdvancingRunStillStores(@TempDir Path dir) {
    byte[] b0 = conway(0, 10, GENESIS_MARKER);
    byte[] b1 = conway(1, 20, SyntheticConwayChain.hashOf(b0));
    byte[] b2 = conway(2, 30, SyntheticConwayChain.hashOf(b1));
    Path file = dir.resolve("chain.db");
    try (ImmutableDb db = new ImmutableDb(file)) {
      store(db).applyAndStore(List.of(b0, b1));
    }
    try (ImmutableDb db = new ImmutableDb(file)) {
      store(db).applyAndStore(List.of(b2));
      assertEquals(3, db.size(), "the run and its resumed continuation are stored");
      assertEquals(30, db.tip().orElseThrow().slotNo());
    }
  }

  @Test
  void aBoundaryBlockAndItsSuccessorShareASlot(@TempDir Path dir) {
    byte[] ebb0 = SyntheticByronChain.boundary(0, BYRON_GENESIS_HASH);
    byte[] m0 = SyntheticByronChain.main(0, 0, SyntheticByronChain.hashOf(ebb0)); // slot 0 again
    byte[] m1 = SyntheticByronChain.main(0, 21_599, SyntheticByronChain.hashOf(m0));
    byte[] ebb1 = SyntheticByronChain.boundary(1, SyntheticByronChain.hashOf(m1)); // slot 21600
    byte[] m2 =
        SyntheticByronChain.main(1, 0, SyntheticByronChain.hashOf(ebb1)); // slot 21600 again
    try (ImmutableDb db = new ImmutableDb(dir.resolve("chain.db"))) {
      ChainStore store = store(db);
      store.applyAndStore(List.of(ebb0, m0, m1, ebb1, m2));

      assertEquals(5, db.size(), "both epoch boundary pairs are stored");
      assertEquals(21_600, db.tip().orElseThrow().slotNo());
    }
  }

  @Test
  void theSuccessorOfAStoredBoundaryBlockSharesItsSlotAfterAReopen(@TempDir Path dir) {
    byte[] ebb0 = SyntheticByronChain.boundary(0, BYRON_GENESIS_HASH);
    byte[] m0 = SyntheticByronChain.main(0, 0, SyntheticByronChain.hashOf(ebb0));
    Path file = dir.resolve("chain.db");
    try (ImmutableDb db = new ImmutableDb(file)) {
      store(db).applyAndStore(List.of(ebb0));
    }
    try (ImmutableDb db = new ImmutableDb(file)) {
      // The stored tip is the boundary block: the resumed store must still let its successor in.
      store(db).applyAndStore(List.of(m0));
      assertEquals(2, db.size());
      assertArrayEquals(SyntheticByronChain.hashOf(m0), db.tip().orElseThrow().hash());
    }
  }
}
