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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * P22: the indexed (sidecar) open of the settled store applies the slot rule its segment scan
 * applies.
 *
 * <p>The rule is {@code prtlSeqChecks}: {@code unless (sL < slot)} fails with {@code
 * WrongSlotIntervalPrtclSeq}. At the pin (cardano-ledger a8202cd7f3): {@code
 * libs/cardano-protocol-tpraos/src/Cardano/Protocol/TPraos/Rules/Prtcl.hs:231}; the relays'
 * revision (cardano-ledger-conway-1.22.1.0) has the same line at {@code :236}. The store keeps its
 * coarser form, which needs no era knowledge: a slot never goes backwards, and at most two adjacent
 * records share one (a Byron epoch boundary block and its successor; ouroboros-consensus {@code
 * Byron/Ledger/HeaderValidation.hs}, {@code minimumNextSlotNo}).
 *
 * <p>The segment scan enforced that rule; the sidecar open, which exists to skip the scan, did not
 * compare adjacent slots at all. A store closed with such a run therefore reopened and served it,
 * although the same files without the sidecar were refused.
 */
final class Regression_p22_indexed_open_applies_the_scan_slot_rule {

  private static final String INDEX = "index";

  /** One block per segment, so a run crosses a segment boundary at every step. */
  private static SealPolicy perBlockSegments() {
    return new SealPolicy(40, 0, 0);
  }

  private static byte[] hash(int b) {
    byte[] h = new byte[32];
    h[31] = (byte) b;
    return h;
  }

  private static byte[] header(int b) {
    return new byte[] {(byte) (b + 100)};
  }

  private static byte[] body(int b) {
    return new byte[] {(byte) b, (byte) (b + 1), (byte) (b + 2)};
  }

  /** A stored {@code [arm, block]} body: arm 0 is a Byron EBB, arm 1 a Byron main block. */
  private static byte[] eraBody(int arm) {
    return new byte[] {(byte) 0x82, (byte) arm, 0x00};
  }

  /** Append blocks 0..n-1 at {@code slots} and close, which publishes the sidecar. */
  private static void writeAndClose(Path store, SealPolicy policy, long... slots) {
    try (ImmutableDb db = new ImmutableDb(store, policy)) {
      for (int i = 0; i < slots.length; i++) {
        // A repeated slot is only admitted as the Byron EBB (arm 0) then its main block (arm 1).
        boolean repeatsNext = i + 1 < slots.length && slots[i + 1] == slots[i];
        boolean repeatsPrev = i > 0 && slots[i - 1] == slots[i];
        byte[] stored = repeatsNext ? eraBody(0) : repeatsPrev ? eraBody(1) : body(i);
        // The refusal tests below need stores the checked append would already refuse (CN29).
        db.appendWithoutSlotRuleForTest(i, slots[i], hash(i), header(i), stored);
      }
    }
    assertTrue(Files.exists(store.resolve(INDEX)), "precondition: the sidecar was published");
  }

  private static StorageException reopenIsRefused(Path store, SealPolicy policy) {
    return assertThrows(
        StorageException.class,
        () -> {
          try (ImmutableDb reopened = new ImmutableDb(store, policy)) {
            reopened.tip(); // unreachable once the open refuses the store
          }
        },
        "a store with a slot run its own scan refuses must not open through the sidecar");
  }

  // ------------------------------------------------------------------------------- the refusals

  @Test
  void aSidecarWithASlotThatGoesBackwardsIsNotOpened(@TempDir Path dir) {
    Path store = dir.resolve("immutable");
    writeAndClose(store, SealPolicy.unlimited(), 10, 30, 20);

    StorageException refused = reopenIsRefused(store, SealPolicy.unlimited());
    assertTrue(
        refused.getMessage().contains("decreasing immutable slots"),
        "the refusal is the scan's own: " + refused.getMessage());
  }

  @Test
  void aSlotThatGoesBackwardsAcrossSegmentsIsNotOpened(@TempDir Path dir) {
    Path store = dir.resolve("immutable");
    writeAndClose(store, perBlockSegments(), 10, 30, 20);

    StorageException refused = reopenIsRefused(store, perBlockSegments());
    assertTrue(
        refused.getMessage().contains("decreasing immutable slots"),
        "the refusal is the scan's own: " + refused.getMessage());
  }

  @Test
  void aSidecarWithThreeRecordsInOneSlotIsNotOpened(@TempDir Path dir) {
    Path store = dir.resolve("immutable");
    writeAndClose(store, SealPolicy.unlimited(), 10, 10, 10);

    StorageException refused = reopenIsRefused(store, SealPolicy.unlimited());
    assertTrue(
        refused.getMessage().contains("repeated immutable slot"),
        "the refusal is the scan's own: " + refused.getMessage());
  }

  // ------------------------------------------------------------------- the valid neighbours

  @Test
  void anAdvancingRunStillOpensThroughTheSidecar(@TempDir Path dir) {
    Path store = dir.resolve("immutable");
    writeAndClose(store, SealPolicy.unlimited(), 10, 20, 30);

    try (ImmutableDb reopened = new ImmutableDb(store)) {
      assertEquals(0, reopened.recoveryScanCountForTest(), "the fast open did not fall back");
      assertEquals(3, reopened.sidecarRecordIdentityInspectionCountForTest());
      assertEquals(3, reopened.size());
      assertEquals(30, reopened.tip().orElseThrow().slotNo());
    }
  }

  @Test
  void anEpochBoundaryPairStillOpensThroughTheSidecar(@TempDir Path dir) {
    Path single = dir.resolve("single-segment");
    writeAndClose(single, SealPolicy.unlimited(), 10, 20, 20, 30);
    try (ImmutableDb reopened = new ImmutableDb(single)) {
      assertEquals(0, reopened.recoveryScanCountForTest(), "the fast open did not fall back");
      assertEquals(4, reopened.size());
      assertEquals(20, reopened.atNumber(1).orElseThrow().slotNo());
      assertEquals(20, reopened.atNumber(2).orElseThrow().slotNo());
    }

    Path segmented = dir.resolve("per-block-segments");
    writeAndClose(segmented, perBlockSegments(), 10, 20, 20, 30);
    try (ImmutableDb reopened = new ImmutableDb(segmented, perBlockSegments())) {
      assertEquals(0, reopened.recoveryScanCountForTest(), "the fast open did not fall back");
      assertEquals(4, reopened.size());
      assertEquals(30, reopened.tip().orElseThrow().slotNo());
    }
  }
}
