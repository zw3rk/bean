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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;
import java.util.List;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** WS44: the durable per-block collateral-fee record — crash-safe, idempotent, keyed by hash. */
final class CollateralFeeStoreTest {

  private static byte[] filled(int b) {
    byte[] a = new byte[32];
    Arrays.fill(a, (byte) b);
    return a;
  }

  @Test
  void aRecordSurvivesAReopen(@TempDir Path dir) {
    try (CollateralFeeStore s = CollateralFeeStore.open(dir)) {
      s.record(
          133476231L,
          filled(0xB1),
          List.of(
              new CollateralFeeStore.Fee(filled(0x01), 4_441_796L),
              new CollateralFeeStore.Fee(filled(0x02), 12_633_592L)));
      assertEquals(OptionalLong.of(4_441_796L), s.fee(filled(0xB1), filled(0x01)));
    }
    try (CollateralFeeStore s = CollateralFeeStore.open(dir)) {
      assertEquals(OptionalLong.of(4_441_796L), s.fee(filled(0xB1), filled(0x01)));
      assertEquals(OptionalLong.of(12_633_592L), s.fee(filled(0xB1), filled(0x02)));
      assertEquals(OptionalLong.empty(), s.fee(filled(0xB1), filled(0x03)), "unknown tx");
      assertEquals(OptionalLong.empty(), s.fee(filled(0xB2), filled(0x01)), "unknown block");
      assertEquals(1, s.blockCount());
    }
  }

  @Test
  void theSameBlockHashOnAnotherForkNeverCollidesBecauseTheKeyIsTheHash(@TempDir Path dir) {
    try (CollateralFeeStore s = CollateralFeeStore.open(dir)) {
      s.record(10L, filled(0xA1), List.of(new CollateralFeeStore.Fee(filled(0x01), 5L)));
      s.record(10L, filled(0xA2), List.of(new CollateralFeeStore.Fee(filled(0x01), 7L)));
      assertEquals(OptionalLong.of(5L), s.fee(filled(0xA1), filled(0x01)));
      assertEquals(OptionalLong.of(7L), s.fee(filled(0xA2), filled(0x01)));
    }
  }

  @Test
  void reRecordingTheSameBlockIsANoOpOnDisk(@TempDir Path dir) throws Exception {
    try (CollateralFeeStore s = CollateralFeeStore.open(dir)) {
      List<CollateralFeeStore.Fee> fees = List.of(new CollateralFeeStore.Fee(filled(0x01), 5L));
      s.record(10L, filled(0xA1), fees);
      long size = Files.size(dir.resolve(CollateralFeeStore.DATA_FILE));
      s.record(10L, filled(0xA1), fees); // a re-applied block after a rollback
      assertEquals(size, Files.size(dir.resolve(CollateralFeeStore.DATA_FILE)));
    }
  }

  @Test
  void aTornTailIsTruncatedAndTheNextAppendLandsCleanly(@TempDir Path dir) throws Exception {
    try (CollateralFeeStore s = CollateralFeeStore.open(dir)) {
      s.record(10L, filled(0xA1), List.of(new CollateralFeeStore.Fee(filled(0x01), 5L)));
    }
    Path data = dir.resolve(CollateralFeeStore.DATA_FILE);
    long good = Files.size(data);
    // A crash mid-append: half a record after the good one.
    Files.write(data, Arrays.copyOf(Files.readAllBytes(data), 40), StandardOpenOption.APPEND);
    try (CollateralFeeStore s = CollateralFeeStore.open(dir)) {
      assertEquals(good, Files.size(data), "the torn tail is truncated at open");
      assertEquals(OptionalLong.of(5L), s.fee(filled(0xA1), filled(0x01)));
      s.record(11L, filled(0xA2), List.of(new CollateralFeeStore.Fee(filled(0x02), 6L)));
    }
    try (CollateralFeeStore s = CollateralFeeStore.open(dir)) {
      assertEquals(OptionalLong.of(5L), s.fee(filled(0xA1), filled(0x01)));
      assertEquals(OptionalLong.of(6L), s.fee(filled(0xA2), filled(0x02)));
    }
  }

  @Test
  void aCorruptedRecordStopsTheScanThere(@TempDir Path dir) throws Exception {
    try (CollateralFeeStore s = CollateralFeeStore.open(dir)) {
      s.record(10L, filled(0xA1), List.of(new CollateralFeeStore.Fee(filled(0x01), 5L)));
      s.record(11L, filled(0xA2), List.of(new CollateralFeeStore.Fee(filled(0x02), 6L)));
    }
    Path data = dir.resolve(CollateralFeeStore.DATA_FILE);
    byte[] bytes = Files.readAllBytes(data);
    bytes[bytes.length - 6] ^= 0x01; // flip a fee bit of the second record: its CRC fails
    Files.write(data, bytes);
    try (CollateralFeeStore s = CollateralFeeStore.open(dir)) {
      assertEquals(OptionalLong.of(5L), s.fee(filled(0xA1), filled(0x01)));
      assertEquals(OptionalLong.empty(), s.fee(filled(0xA2), filled(0x02)), "never a wrong fee");
    }
  }

  @Test
  void completenessIsDurableAndOnlySetExplicitly(@TempDir Path dir) {
    try (CollateralFeeStore s = CollateralFeeStore.open(dir)) {
      assertFalse(s.completeFromGenesis(), "a new store claims nothing");
      s.markCompleteFromGenesis();
      assertTrue(s.completeFromGenesis());
    }
    try (CollateralFeeStore s = CollateralFeeStore.open(dir)) {
      assertTrue(s.completeFromGenesis(), "the marker survives a reopen");
    }
  }

  @Test
  void anInMemoryStoreAnswersTheSame() {
    CollateralFeeStore s = CollateralFeeStore.inMemory();
    s.record(10L, filled(0xA1), List.of(new CollateralFeeStore.Fee(filled(0x01), 5L)));
    assertEquals(OptionalLong.of(5L), s.fee(filled(0xA1), filled(0x01)));
    s.markCompleteFromGenesis();
    assertTrue(s.completeFromGenesis());
  }
}
