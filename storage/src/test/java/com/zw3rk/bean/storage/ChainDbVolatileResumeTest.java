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
package com.zw3rk.bean.storage;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.storage.ImmutableDb.StoredBlock;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Fast-restart RCA part 2 — the ≤{@code k} volatile window must survive a restart on local disk, so
 * a restarted producer resumes at the VOLATILE (pre-restart) tip and the follow re-fetches only
 * blocks minted during downtime, not the whole last-{@code k} window over the network
 * (lode/research/consensus/fast-restart-rca.md).
 *
 * <p>{@code #18} (SettledSinkReplay) fixed only the SETTLED residue; the volatile fragment lived in
 * memory and was discarded on close, so the chain store came back at the settled tip ({@code
 * live − k}). These pin the sidecar: close persists the fragment, open reloads it, and a stale /
 * non-anchoring / corrupt sidecar is fail-safe-discarded (degrading to the prior network re-follow,
 * never a wrong chain). A reorg into the reloaded window still rolls back correctly.
 */
final class ChainDbVolatileResumeTest {

  private static byte[] hash(int b) {
    byte[] h = new byte[32];
    h[31] = (byte) b;
    return h;
  }

  private static ChainDb.Block block(int n) {
    byte[] prev = n == 0 ? new byte[0] : hash(n - 1);
    return new ChainDb.Block(
        n, 100L * n, hash(n), prev, syntheticHeader(n, prev), new byte[] {(byte) n});
  }

  /** A fork block at height {@code n} extending {@code prev}, distinguished by its hash tag. */
  private static ChainDb.Block forkBlock(int n, int prev, int tag) {
    byte[] h = new byte[32];
    h[31] = (byte) n;
    h[30] = (byte) tag; // fork discriminator so the fork hash differs from the canonical one
    byte[] prevHash = prev < 0 ? new byte[0] : hash(prev);
    return new ChainDb.Block(
        n, 100L * n + tag, h, prevHash, syntheticHeader(n, prevHash), new byte[] {(byte) n});
  }

  private static byte[] syntheticHeader(int n, byte[] prevHash) {
    byte[] header = new byte[1 + prevHash.length];
    header[0] = (byte) (n + 100);
    System.arraycopy(prevHash, 0, header, 1, prevHash.length);
    return header;
  }

  private static ChainDb open(Path dir, int k) {
    return new ChainDb(
        new ImmutableDb(dir.resolve("immutable")),
        k,
        dir.resolve("volatile-fragment"),
        ChainDbVolatileResumeTest::validPersistedBlock);
  }

  private static boolean validPersistedBlock(StoredBlock block, byte[] expectedParentHash) {
    if (block.body().length != 1 || block.header().length != 1 + expectedParentHash.length) {
      return false;
    }
    int n = Byte.toUnsignedInt(block.body()[0]);
    return block.blockNo() == n
        && block.slotNo() == 100L * n
        && block.header()[0] == (byte) (n + 100)
        && Arrays.equals(
            Arrays.copyOfRange(block.header(), 1, block.header().length), expectedParentHash)
        && Arrays.equals(block.hash(), hash(n));
  }

  @Test
  void resumesAtTheVolatileTipAfterRestart(@TempDir Path dir) {
    // k=2, five blocks: 0,1,2 settle into the ImmutableDb; 3,4 stay in the ≤k volatile fragment.
    try (ChainDb db = open(dir, 2)) {
      for (int i = 0; i < 5; i++) {
        db.addBlock(block(i));
      }
      db.awaitSettled();
      assertEquals(2, db.immutable().tip().orElseThrow().blockNo(), "0,1,2 settled");
      assertEquals(4, db.tip().orElseThrow().blockNo(), "volatile tip is block 4");
    } // close() persists the ≤k volatile fragment [3,4]

    assertTrue(
        Files.exists(dir.resolve("volatile-fragment")), "the volatile fragment was persisted");

    // Restart: a fresh ChainDb over the SAME immutable dir + sidecar.
    try (ChainDb db = open(dir, 2)) {
      // WITHOUT the fix the tip would be the SETTLED tip (block 2 — the ~36-min re-follow bug). With
      // the reload it is the VOLATILE tip (block 4), so the follow re-fetches only downtime blocks.
      assertEquals(
          4,
          db.tip().orElseThrow().blockNo(),
          "restart resumes at the VOLATILE tip (block 4), not the settled tip (block 2)");
      assertEquals(5, db.size(), "the whole chain [0..4] is present across both stores");
      // The reloaded volatile blocks are byte-exact and served from the volatile fragment (> durable
      // tip), so SettledSinkReplay's atNumber walk folds them into the live UTxO/σ.
      assertArrayEquals(block(3).body(), db.atNumber(3).orElseThrow().body());
      assertArrayEquals(block(4).header(), db.atNumber(4).orElseThrow().header());
      assertArrayEquals(hash(4), db.get(hash(4)).orElseThrow().hash());
      // The settled tip stays the reorg floor (#78 nonce checkpoint keys off it).
      assertEquals(2, db.settledTip().orElseThrow().blockNo());
    }
  }

  @Test
  void aReloadedFragmentReorgsFromTheDiskResumedTip(@TempDir Path dir) {
    // Persist [3,4] over settled [0,1,2] as above.
    try (ChainDb db = open(dir, 2)) {
      for (int i = 0; i < 5; i++) {
        db.addBlock(block(i));
      }
      db.awaitSettled();
    }

    // Reopen: recent = [3,4] (size 2 = k, so the async settler stays idle throughout — deterministic).
    try (ChainDb db = open(dir, 2)) {
      assertEquals(4, db.tip().orElseThrow().blockNo(), "reloaded volatile tip");
      // Reorg-during-downtime safety: the network forked at block 3 while we were down. Roll back
      // into the reloaded window to the common ancestor (block 3, depth 1 ≤ k) and adopt the
      // competing branch — exactly what the follow's findIntersect + ReorgCoordinator drive. It must
      // work from a DISK-resumed volatile tip, proving the reload is a valid resume point that the
      // normal reorg path reconciles.
      assertTrue(
          db.rollbackTo(hash(3)),
          "a reorg into the reloaded volatile window rolls back to the common ancestor");
      assertEquals(3, db.tip().orElseThrow().blockNo());
      assertTrue(
          db.addBlock(forkBlock(4, 3, 7)),
          "the competing branch is adopted onto the common ancestor from the reloaded tip");
      assertEquals(4, db.tip().orElseThrow().blockNo());
      // The settled tip (block 2) stays the reorg floor: a roll below it (into immutable history,
      // > k) is still refused — the reload never widens the accepted-rollback set.
      assertFalse(
          db.rollbackTo(hash(1)),
          "a roll below the settled tip (into immutable history) is still refused (> k)");
    }
  }

  @Test
  void discardsAStaleSidecarNotAnchoredToTheSettledTip(@TempDir Path dir) {
    // Persist a fragment anchored on settled tip block 2.
    try (ChainDb db = open(dir, 2)) {
      for (int i = 0; i < 5; i++) {
        db.addBlock(block(i));
      }
      db.awaitSettled();
    }
    // Corrupt the anchor: advance the immutable store so its tip is no longer block 2, then reopen
    // with the STALE sidecar. The anchor no longer matches → the fragment must be discarded, not
    // grafted onto a different chain.
    Path immDir = dir.resolve("immutable");
    try (ImmutableDb imm = new ImmutableDb(immDir)) {
      imm.append(3, 300L, hash(3), new byte[] {103}, new byte[] {3}, true); // settle block 3 too
    }
    try (ChainDb db = open(dir, 2)) {
      assertEquals(
          3,
          db.tip().orElseThrow().blockNo(),
          "the stale sidecar (anchored at block 2) is discarded; the tip is the advanced settled tip");
    }
  }

  @Test
  void aCorruptSidecarIsIgnored(@TempDir Path dir) throws Exception {
    try (ChainDb db = open(dir, 2)) {
      for (int i = 0; i < 5; i++) {
        db.addBlock(block(i));
      }
      db.awaitSettled();
    }
    // Truncate the sidecar to a garbage prefix — the reader must treat it as absent (never throw).
    Files.write(dir.resolve("volatile-fragment"), new byte[] {1, 2, 3});
    try (ChainDb db = open(dir, 2)) {
      assertEquals(
          2,
          db.tip().orElseThrow().blockNo(),
          "a corrupt sidecar is ignored; the tip falls back to the settled tip (network re-follow)");
    }
  }

  /**
   * CN70 (-, regression): one corrupt byte in the last block (digest mismatch) costs only that
   * block, not the whole k-window — the upstream VolatileDB parser keeps the valid prefix.
   */
  @Test
  void aCorruptLastBlockKeepsTheValidPrefix(@TempDir Path dir) throws Exception {
    try (ChainDb db = open(dir, 3)) {
      for (int i = 0; i < 6; i++) {
        db.addBlock(block(i));
      }
      db.awaitSettled();
    }
    Path file = dir.resolve("volatile-fragment");
    byte[] encoded = Files.readAllBytes(file);
    encoded[encoded.length - 1] ^= 1; // the last block's body: fails the whole-file digest
    Files.write(file, encoded);

    try (ChainDb db = open(dir, 3)) {
      assertEquals(
          4,
          db.tip().orElseThrow().blockNo(),
          "blocks 3 and 4 survive; only the corrupt block 5 is re-followed");
    }
  }

  /** CN70 (-): a valid digest with a bad last block (reload logic) also keeps the prefix. */
  @Test
  void anInvalidLastBlockWithAValidDigestKeepsThePrefix(@TempDir Path dir) throws Exception {
    try (ChainDb db = open(dir, 3)) {
      for (int i = 0; i < 6; i++) {
        db.addBlock(block(i));
      }
      db.awaitSettled();
    }
    Path file = dir.resolve("volatile-fragment");
    VolatileFragmentStore.Loaded loaded = VolatileFragmentStore.read(file, 3).orElseThrow();
    StoredBlock last = loaded.blocks().get(2);
    StoredBlock wrongHash =
        new StoredBlock(last.blockNo(), last.slotNo(), hash(99), last.header(), last.body());
    VolatileFragmentStore.write(
        file,
        loaded.anchorHash(),
        List.of(loaded.blocks().get(0), loaded.blocks().get(1), wrongHash));

    try (ChainDb db = open(dir, 3)) {
      assertEquals(4, db.tip().orElseThrow().blockNo());
    }
  }

  @Test
  void discardsAnAuthenticatedFragmentWhoseClaimedHashDoesNotMatchItsPayload(@TempDir Path dir)
      throws Exception {
    try (ChainDb db = open(dir, 2)) {
      for (int i = 0; i < 5; i++) {
        db.addBlock(block(i));
      }
      db.awaitSettled();
    }
    Path file = dir.resolve("volatile-fragment");
    VolatileFragmentStore.Loaded loaded = VolatileFragmentStore.read(file, 2).orElseThrow();
    StoredBlock first = loaded.blocks().get(0);
    StoredBlock wrongHash =
        new StoredBlock(
            first.blockNo(), first.slotNo(), hash(99), first.header(), first.body());
    VolatileFragmentStore.write(
        file, loaded.anchorHash(), List.of(wrongHash, loaded.blocks().get(1)));

    try (ChainDb db = open(dir, 2)) {
      assertEquals(
          2,
          db.tip().orElseThrow().blockNo(),
          "an authenticated but false claimed identity must not be exposed after recovery");
    }
  }

  @Test
  void discardsAnAuthenticatedFragmentThatDoesNotLinkToItsSettledParent(@TempDir Path dir)
      throws Exception {
    try (ChainDb db = open(dir, 2)) {
      for (int i = 0; i < 5; i++) {
        db.addBlock(block(i));
      }
      db.awaitSettled();
    }
    Path file = dir.resolve("volatile-fragment");
    VolatileFragmentStore.Loaded loaded = VolatileFragmentStore.read(file, 2).orElseThrow();
    StoredBlock first = loaded.blocks().get(0);
    StoredBlock wrongLink =
        new StoredBlock(
            first.blockNo(),
            first.slotNo(),
            first.hash(),
            syntheticHeader((int) first.blockNo(), hash(99)),
            first.body());
    VolatileFragmentStore.write(
        file, loaded.anchorHash(), List.of(wrongLink, loaded.blocks().get(1)));

    try (ChainDb db = open(dir, 2)) {
      assertEquals(
          2,
          db.tip().orElseThrow().blockNo(),
          "an authenticated but non-linking suffix must not be exposed after recovery");
    }
  }

  @Test
  void sidecarWithoutARecoveryValidatorPersistsButFailsClosedOnReopen(@TempDir Path dir) {
    Path sidecar = dir.resolve("volatile-fragment");
    try (ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2, sidecar)) {
      for (int i = 0; i < 5; i++) {
        db.addBlock(block(i));
      }
      db.awaitSettled();
    }
    assertTrue(Files.exists(sidecar), "the unvalidated constructor must still persist the sidecar");

    try (ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2, sidecar)) {
      assertEquals(
          2,
          db.tip().orElseThrow().blockNo(),
          "without an era-aware validator recovery must discard and network-refollow");
    }
  }

  @Test
  void withoutASidecarTheFragmentIsNotPersisted(@TempDir Path dir) {
    // The legacy 2-arg constructor (no sidecar path) must preserve the old behaviour exactly.
    try (ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2)) {
      for (int i = 0; i < 5; i++) {
        db.addBlock(block(i));
      }
      db.awaitSettled();
    }
    assertFalse(
        Files.exists(dir.resolve("volatile-fragment")), "no sidecar is written without a path");
    try (ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2)) {
      assertEquals(
          2,
          db.tip().orElseThrow().blockNo(),
          "without a sidecar the restart resumes at the settled tip (the legacy behaviour)");
    }
  }
}
