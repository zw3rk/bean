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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.stream.Stream;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.constraints.IntRange;

/**
 * Property-based checks for {@link ImmutableDb#pruneBelow} (ADR-0013): whatever the chain length,
 * segment size, and horizon, pruning never drops a block at/above the horizon, only ever drops
 * blocks below it, keeps the tip, and survives a reopen. Slot == blockNo here so the horizon reads
 * directly in block terms.
 */
class ImmutableDbPruneProperties {

  private static byte[] hash(int b) {
    byte[] h = new byte[32];
    h[31] = (byte) b;
    h[30] = (byte) (b >> 8);
    return h;
  }

  private static byte[] header(int b) {
    return new byte[] {(byte) (b + 100)};
  }

  private static byte[] body(int b) {
    return new byte[] {(byte) b, (byte) (b + 1), (byte) (b + 2)};
  }

  @Property(tries = 150)
  void pruneKeepsEverythingAtOrAboveTheHorizon(
      @ForAll @IntRange(min = 1, max = 150) int n,
      @ForAll @IntRange(min = 1, max = 40) int sealEverySlots,
      @ForAll @IntRange(min = 0, max = 200) int horizon)
      throws IOException {
    Path dir = Files.createTempDirectory("immdb-prune-prop");
    try {
      Path store = dir.resolve("immutable");
      SealPolicy seal = new SealPolicy(Long.MAX_VALUE, sealEverySlots, 0);
      try (ImmutableDb db = new ImmutableDb(store, seal)) {
        for (int i = 0; i < n; i++) {
          db.append(i, i, hash(i), header(i), body(i)); // slot == blockNo
        }
        long removed = db.pruneBelow(horizon);

        assertEquals(n - 1, db.tip().orElseThrow().blockNo(), "tip is never pruned");
        assertEquals(n - removed, db.size(), "size accounts for exactly the removed blocks");
        for (int b = 0; b < n; b++) {
          boolean present = db.get(hash(b)).isPresent();
          if (b >= horizon) {
            assertTrue(present, "block " + b + " (≥ horizon " + horizon + ") must be kept");
          }
          if (!present) {
            assertTrue(b < horizon, "a pruned block (" + b + ") must be below the horizon");
          }
        }
      }
      // A reopen rebuilds exactly the retained chain from the surviving segment files.
      try (ImmutableDb db = new ImmutableDb(store, seal)) {
        assertEquals(n - 1, db.tip().orElseThrow().blockNo());
        for (int b = horizon; b < n; b++) {
          assertTrue(db.get(hash(b)).isPresent(), "kept block " + b + " survives reopen");
        }
      }
    } finally {
      deleteRecursively(dir);
    }
  }

  private static void deleteRecursively(Path dir) throws IOException {
    if (!Files.exists(dir)) {
      return;
    }
    try (Stream<Path> walk = Files.walk(dir)) {
      walk.sorted(Comparator.reverseOrder())
          .forEach(
              p -> {
                try {
                  Files.deleteIfExists(p);
                } catch (IOException e) {
                  throw new UncheckedIOException(e);
                }
              });
    }
  }
}
