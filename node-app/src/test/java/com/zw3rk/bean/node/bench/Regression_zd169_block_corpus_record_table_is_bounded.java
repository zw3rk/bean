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
package com.zw3rk.bean.node.bench;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.IOException;
import org.junit.jupiter.api.Test;

/**
 * ZD169: the corpus SHA covers {@code blocks.dat} only, and the {@code blocks.idx} record table was
 * trusted wholesale. (+) records inside the data file pass. (-) a negative offset, a zero or
 * negative length, or a record running past the end is refused.
 */
final class Regression_zd169_block_corpus_record_table_is_bounded {

  @Test
  void recordsInsideTheDataFileAreAccepted() {
    assertDoesNotThrow(
        () -> BlockCorpus.validateRecords(new long[] {0, 10}, new int[] {10, 5}, 15));
  }

  @Test
  void aRecordPastTheEndIsRefused() {
    assertThrows(
        IOException.class,
        () -> BlockCorpus.validateRecords(new long[] {0, 10}, new int[] {10, 6}, 15));
  }

  @Test
  void aNegativeOffsetOrNonPositiveLengthIsRefused() {
    assertThrows(
        IOException.class, () -> BlockCorpus.validateRecords(new long[] {-1}, new int[] {1}, 15));
    assertThrows(
        IOException.class, () -> BlockCorpus.validateRecords(new long[] {0}, new int[] {0}, 15));
    assertThrows(
        IOException.class, () -> BlockCorpus.validateRecords(new long[] {0}, new int[] {-4}, 15));
  }

  @Test
  void anOffsetNearLongMaxDoesNotOverflowPastTheCheck() {
    assertThrows(
        IOException.class,
        () -> BlockCorpus.validateRecords(new long[] {Long.MAX_VALUE - 1}, new int[] {5}, 15));
  }
}
