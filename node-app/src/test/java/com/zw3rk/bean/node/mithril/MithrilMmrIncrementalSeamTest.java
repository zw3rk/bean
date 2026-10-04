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
package com.zw3rk.bean.node.mithril;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * {@link MithrilMmr}'s public incremental seam (round-2 architect decision item 5, {@code
 * lode/plan/2026-10-04-mithril-full-signer-implementation.md} §8): {@link MithrilMmr.Peak} is now
 * public, and {@link MithrilMmr#appendLeaves} / {@link MithrilMmr#bag} let a caller build an MMR a
 * few leaves at a time (the incremental use {@link TxRangeRootStore}'s persisted peaks and {@code
 * ImmutableDigestCache}'s incremental trio digester both need) rather than only ever folding a
 * whole leaf list at once via {@link MithrilMmr#computeRoot}. Proves byte-exact agreement with
 * {@link MithrilMmr#computeRoot} on: the upstream golden vector, the real mainnet CDB(659,9233)
 * root (27,702 leaves, fed in several chunks — the actual shape MW5's incremental digester needs),
 * and the fresh real single-leaf vector (mainnet range [3300,3315)) this freeze's TxRangeRootStore
 * v2 change is built on.
 */
final class MithrilMmrIncrementalSeamTest {

  private static String hex(byte[] b) {
    return HexFormat.of().formatHex(b);
  }

  @Test
  void appendLeavesThenBagReproducesComputeRootOnTheGoldenFiveLeafVector() {
    List<byte[]> leaves = new ArrayList<>();
    for (String s : List.of("golden-1", "golden-2", "golden-3", "golden-4", "golden-5")) {
      leaves.add(s.getBytes(StandardCharsets.UTF_8));
    }
    byte[] viaComputeRoot = MithrilMmr.computeRoot(leaves);
    List<MithrilMmr.Peak> peaks = MithrilMmr.appendLeaves(List.of(), leaves);
    byte[] viaSeam = MithrilMmr.bag(peaks);
    assertArrayEquals(viaComputeRoot, viaSeam);
    assertEquals("3bbced153528697ecde7345a22e50115306478353619411523e804f2323fd921", hex(viaSeam));
  }

  @Test
  void appendLeavesIsTrulyIncrementalOneLeafAtATimeOverTheGoldenVector() {
    List<String> names = List.of("golden-1", "golden-2", "golden-3", "golden-4", "golden-5");
    List<MithrilMmr.Peak> peaks = List.of();
    for (String s : names) {
      peaks = MithrilMmr.appendLeaves(peaks, List.of(s.getBytes(StandardCharsets.UTF_8)));
    }
    assertEquals(
        "3bbced153528697ecde7345a22e50115306478353619411523e804f2323fd921",
        hex(MithrilMmr.bag(peaks)));
  }

  @Test
  void bagOfASinglePeakReturnsItUnmerged() {
    byte[] leaf = "solo".getBytes(StandardCharsets.UTF_8);
    List<MithrilMmr.Peak> peaks = MithrilMmr.appendLeaves(List.of(), List.of(leaf));
    assertEquals(1, peaks.size());
    assertEquals(0, peaks.get(0).height());
    assertArrayEquals(leaf, MithrilMmr.bag(peaks));
    assertArrayEquals(leaf, MithrilMmr.computeRoot(List.of(leaf)));
  }

  @Test
  void bagOfZeroPeaksThrows() {
    assertThrows(IllegalArgumentException.class, () -> MithrilMmr.bag(List.of()));
  }

  @Test
  void peakHasValueEqualityAndDoesNotAliasTheCallersArray() {
    byte[] mutable = {1, 2, 3};
    MithrilMmr.Peak p = new MithrilMmr.Peak(0, mutable);
    mutable[0] = (byte) 0xFF;
    assertArrayEquals(new byte[] {1, 2, 3}, p.node());
    assertEquals(new MithrilMmr.Peak(2, new byte[] {9}), new MithrilMmr.Peak(2, new byte[] {9}));
  }

  @Test
  void peakRejectsAnEmptyNodeOrNegativeHeight() {
    assertThrows(IllegalArgumentException.class, () -> new MithrilMmr.Peak(0, new byte[0]));
    assertThrows(IllegalArgumentException.class, () -> new MithrilMmr.Peak(-1, new byte[] {1}));
  }

  @Test
  void theRealMainnetCdb9233RootIsReproducedIncrementallyInSeveralChunks() {
    // Real data (MithrilTestVectors, MW6): 27,702 digest-hex leaves. Feed them in uneven chunks
    // through appendLeaves — exactly the incremental shape MW5's trio digester needs (append one
    // newly-sealed chunk's 3 leaves at a time without re-folding the whole history) — and confirm
    // the final bag() matches both the published certified root and MithrilMmr.computeRoot's own
    // whole-list result.
    MithrilTestVectors.CdbVector v = MithrilTestVectors.cdb9233();
    assertEquals(27702, v.digestsInOrder().size());
    List<byte[]> allLeaves = new ArrayList<>(v.digestsInOrder().size());
    for (String digest : v.digestsInOrder()) {
      allLeaves.add(digest.getBytes(StandardCharsets.UTF_8));
    }

    List<MithrilMmr.Peak> peaks = List.of();
    int i = 0;
    int[] chunkSizes = {
      1, 2, 3, 96, 1000, 9999
    }; // deliberately uneven, including a single trio-ish 3
    int chunkIdx = 0;
    while (i < allLeaves.size()) {
      int size = chunkSizes[Math.min(chunkIdx, chunkSizes.length - 1)];
      int end = Math.min(i + size, allLeaves.size());
      peaks = MithrilMmr.appendLeaves(peaks, allLeaves.subList(i, end));
      i = end;
      chunkIdx++;
    }
    byte[] incremental = MithrilMmr.bag(peaks);
    byte[] whole = MithrilMmr.computeRoot(allLeaves);
    assertArrayEquals(whole, incremental);
    assertEquals(v.expectedMerkleRootHex(), hex(incremental));
  }

  // The fresh real single-leaf vector (mainnet range [3300,3315)) is exercised through this exact
  // seam already, in TxRangeRootStoreV2SingleLeafRealDataTest
  // #aStoreFedThisRootViaTheNewIncrementalMmrSeamReproducesTheSameRawLeaf — not duplicated here.
}
