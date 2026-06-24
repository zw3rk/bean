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
package com.zw3rk.bean.storage.regression;

import static org.junit.jupiter.api.Assertions.assertInstanceOf;

import com.zw3rk.bean.storage.BloomFilter;
import com.zw3rk.bean.storage.LsmUtxoStore;
import com.zw3rk.bean.storage.UtxoLookup;
import java.nio.file.Path;
import java.util.Arrays;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regression: oldest-level compaction must NOT drop a tombstone that shadows a value in the
 * immutable snapshot base beneath the overlay (the {@code SnapshotUtxoLsm}/{@code CompositeSettled}
 * composition). The overlay's "oldest level" is not the true bottom — the base is — so dropping
 * such a tombstone <b>resurrects a spent base UTxO</b> (a latent double-spend the B5 differential
 * surfaced). The {@link LsmUtxoStore.BaseFloor} guard keeps those tombstones.
 *
 * <p>Without the guard the first assertion below fails: the merged oldest run drops A's tombstone,
 * so {@code lookup} returns {@code Absent} and the (still-present) base value would shine through.
 */
final class Regression_overlay_compaction_keeps_base_tombstones {

  private static final int BPK = BloomFilter.DEFAULT_BITS_PER_KEY;

  private static byte[] key(int fill) {
    byte[] k = new byte[32];
    Arrays.fill(k, (byte) fill);
    return k;
  }

  @Test
  void overlayKeepsATombstoneShadowingTheBase(@TempDir Path dir) throws Exception {
    byte[] a = key(0xA1);
    try (LsmUtxoStore overlay = LsmUtxoStore.create(dir, BPK, /* fanout */ 2)) {
      overlay.setBaseFloor((txId, ix) -> Arrays.equals(txId, a)); // A still lives in the base
      overlay.put(a, 0, new byte[] {1, 2, 3}, 1);
      overlay.flush(1); // run: A = Present
      overlay.delete(a, 0, 2);
      overlay.flush(2); // run: A = Tombstone → two level-0 runs trigger an oldest-level merge
      overlay.compactFully();
      // The tombstone is KEPT (it shadows the base), so A reads as spent — not resurrected.
      assertInstanceOf(
          UtxoLookup.Tombstone.class,
          overlay.lookup(a, 0),
          "a base-shadowing tombstone must survive oldest-level compaction");
    }
  }

  @Test
  void standaloneStillReclaimsTombstonesWithNothingBeneath(@TempDir Path dir) throws Exception {
    byte[] b = key(0xB2);
    try (LsmUtxoStore standalone = LsmUtxoStore.create(dir, BPK, /* fanout */ 2)) {
      // No base floor: the normal LSM behaviour — an oldest-level tombstone with nothing older to
      // shadow is reclaimed (space), and the key reads Absent.
      standalone.put(b, 0, new byte[] {9}, 1);
      standalone.flush(1);
      standalone.delete(b, 0, 2);
      standalone.flush(2);
      standalone.compactFully();
      assertInstanceOf(
          UtxoLookup.Absent.class,
          standalone.lookup(b, 0),
          "with no base beneath, an oldest-level tombstone is reclaimed");
    }
  }
}
