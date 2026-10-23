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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.storage.CollateralFeeStore;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;
import java.util.List;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * STO13-1: {@link CollateralFeeStore#open} trusted a stale {@code complete-from-genesis} marker
 * even when the data file was missing (fresh empty file, history gone) or the scan truncated a torn
 * tail. The marker suppresses the startup collateral-fee backfill, so a store with incomplete
 * history claimed completeness and the σ-only boot skipped the rebuild.
 *
 * <p>Each stale-marker case below fails pre-fix (the marker survives) and passes post-fix; the
 * clean-reopen control passes both pre- and post-fix.
 */
final class Regression_sto13_1_collateral_fee_store_stale_complete_marker {

  private static byte[] filled(int b) {
    byte[] a = new byte[32];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static void recordAndMark(Path dir) {
    try (CollateralFeeStore s = CollateralFeeStore.open(dir)) {
      s.record(10L, filled(0xA1), List.of(new CollateralFeeStore.Fee(filled(0x01), 5L)));
      s.markCompleteFromGenesis();
      assertTrue(s.completeFromGenesis());
    }
  }

  @Test
  void aTornTailClearsAStaleCompleteMarker(@TempDir Path dir) throws Exception {
    recordAndMark(dir);
    Path data = dir.resolve(CollateralFeeStore.DATA_FILE);
    // A crash mid-append: half a record after the good one.
    Files.write(data, Arrays.copyOf(Files.readAllBytes(data), 40), StandardOpenOption.APPEND);

    try (CollateralFeeStore s = CollateralFeeStore.open(dir)) {
      assertFalse(
          s.completeFromGenesis(),
          "a truncated torn tail means history may be incomplete: the marker must go");
      assertFalse(
          Files.exists(dir.resolve(CollateralFeeStore.COMPLETE_FILE)),
          "the stale marker file is removed");
      assertEquals(OptionalLong.of(5L), s.fee(filled(0xA1), filled(0x01)));
    }
  }

  @Test
  void aMissingDataFileClearsAStaleCompleteMarker(@TempDir Path dir) throws Exception {
    recordAndMark(dir);
    // The log is lost (operator error, failed restore) while the marker survives.
    Files.delete(dir.resolve(CollateralFeeStore.DATA_FILE));

    try (CollateralFeeStore s = CollateralFeeStore.open(dir)) {
      assertFalse(
          s.completeFromGenesis(), "a missing data file means no history: the marker must go");
      assertFalse(
          Files.exists(dir.resolve(CollateralFeeStore.COMPLETE_FILE)),
          "the stale marker file is removed");
    }
  }

  @Test
  void aCleanReopenPreservesTheCompleteMarker(@TempDir Path dir) {
    recordAndMark(dir);

    try (CollateralFeeStore s = CollateralFeeStore.open(dir)) {
      assertTrue(s.completeFromGenesis(), "an intact store keeps its marker");
      assertEquals(OptionalLong.of(5L), s.fee(filled(0xA1), filled(0x01)));
    }
  }
}
