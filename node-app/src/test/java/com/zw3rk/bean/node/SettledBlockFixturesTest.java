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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.diagnostics.snapshot.SnapshotBundleLoader;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import com.zw3rk.bean.storage.StorageException;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * {@link SettledBlockFixtures} builds synthetic blocks that the production boot path can read back
 * after S-IMM-CRC, without weakening the settled-store content check.
 *
 * <ul>
 *   <li><b>(−)</b> a block with a made-up identity, the old fixture shape, is refused once settled
 *       — the reason the helper is needed;
 *   <li><b>(+)</b> a 201-block helper chain settles, survives a restart through {@link
 *       FullNodeMain#openChainDb}, reads back byte-identically, and drives the depth guard;
 *   <li><b>(−)</b> the check still bites on helper blocks: one changed body byte is refused.
 * </ul>
 */
final class SettledBlockFixturesTest {

  private static final int K = 108;

  /** No snapshot: the store starts at origin, as a from-genesis boot does. */
  private static final SnapshotBundleLoader.Bundle FROM_ORIGIN =
      new SnapshotBundleLoader.Bundle(null, null, null, null, null);

  private static ChainDb openProduction(Path dir) {
    return FullNodeMain.openChainDb(
        dir, null, NetworkTarget.resolve("preview"), FROM_ORIGIN, false, K);
  }

  private static byte[] hash32(int n) {
    byte[] h = new byte[32];
    h[31] = (byte) n;
    h[30] = (byte) (n >>> 8);
    return h;
  }

  @Test
  void aMadeUpIdentityIsRefusedOnceSettled(@TempDir Path dir) {
    try (ImmutableDb db = new ImmutableDb(dir.resolve("immutable"))) {
      db.append(0, 0, hash32(0), new byte[] {0}, new byte[] {0x02});
    }
    try (ImmutableDb db =
        new ImmutableDb(
            dir.resolve("immutable"), FullNodeSettledVerificationTestSupport.verifier())) {
      assertThrows(
          StorageException.class,
          () -> db.atNumber(0),
          "a synthetic block whose bytes do not hash to its identity must be refused (S-IMM-CRC)");
    }
  }

  @Test
  void aHelperChainSettlesAndSurvivesTheProductionBootPath(@TempDir Path dir) {
    List<ChainDb.Block> chain = SettledBlockFixtures.chainFromOrigin(201, 100);
    try (ChainDb db = openProduction(dir)) {
      for (ChainDb.Block b : chain) {
        assertTrue(db.addBlock(b), "helper block " + b.blockNo() + " links and is stored");
      }
      db.awaitSettled();
      assertTrue(db.immutable().tip().isPresent(), "part of the chain has settled");
    }

    try (ChainDb db = openProduction(dir)) {
      assertEquals(200, db.tip().orElseThrow().blockNo(), "the restart restores the whole chain");
      long settledTip = db.immutable().tip().orElseThrow().blockNo();
      assertTrue(settledTip > 0, "blocks were read back through the settled store");
      for (int n = 0; n <= settledTip; n++) {
        ImmutableDb.StoredBlock read = db.immutable().atNumber(n).orElseThrow();
        assertArrayEquals(chain.get(n).hash(), read.hash(), "identity of block " + n);
        assertArrayEquals(chain.get(n).body(), read.body(), "body of block " + n);
      }

      assertFalse(
          db.rollbackTo(chain.get(0).hash()), "a 200-deep roll exceeds k=108 and is refused");
      assertEquals(200, db.tip().orElseThrow().blockNo(), "the refused roll leaves the chain");
      assertTrue(db.rollbackTo(chain.get(150).hash()), "a 50-deep roll is within k=108");
      assertEquals(150, db.tip().orElseThrow().blockNo());
    }
  }

  @Test
  void aChangedBodyByteInAHelperBlockIsStillRefused(@TempDir Path dir) {
    ChainDb.Block b = SettledBlockFixtures.block(0, 1, null);
    byte[] body = b.body().clone(); // the record hands out its own array
    body[body.length - 1] = (byte) 0xA0; // invalid_transactions [] → {}: valid CBOR, same length
    try (ImmutableDb db = new ImmutableDb(dir.resolve("immutable"))) {
      db.append(b.blockNo(), b.slotNo(), b.hash(), b.header(), body);
    }
    try (ImmutableDb db =
        new ImmutableDb(
            dir.resolve("immutable"), FullNodeSettledVerificationTestSupport.verifier())) {
      assertThrows(
          StorageException.class,
          () -> db.atNumber(0),
          "the helper must not open a hole in the check: a changed body byte is refused");
    }
    try (ImmutableDb db =
        new ImmutableDb(
            dir.resolve("immutable2"), FullNodeSettledVerificationTestSupport.verifier())) {
      db.append(b.blockNo(), b.slotNo(), b.hash(), b.header(), b.body());
      assertArrayEquals(
          b.body(), db.atNumber(0).orElseThrow().body(), "the intact helper block reads back");
    }
  }
}
