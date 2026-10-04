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

import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb.StoredBlock;
import java.util.Optional;
import java.util.function.LongPredicate;

/**
 * The CardanoStakeDistribution timing guard (plan section 9 ruling): sign at the tick after the
 * epoch boundary, as upstream does, but only once the chain tip is at least {@code minBlocks}
 * (default {@value #DEFAULT_MIN_BLOCKS}) blocks past the FIRST block of the new epoch, so a shallow
 * rollback across the boundary cannot revise the mark after a signature was posted (mark revision
 * on rollback: LedgerState recordedRotate undo).
 *
 * <p>"Tip is at least n blocks past the first block F of epoch E" is the same as "the block
 * numbered {@code tip - n} is at or after F", and blocks of one epoch are contiguous in block
 * number, so the test is: the block {@code n} below the tip lies in epoch {@code E} or later. No
 * search for F is needed. Reads only {@link ChainDb#tip()} and {@link ChainDb#atNumber} (lock-free
 * / read-only).
 */
final class CsdBoundaryGuard implements LongPredicate {

  /** Default distance past the first block of the new epoch. */
  static final int DEFAULT_MIN_BLOCKS = 5;

  /** System property overriding {@link #DEFAULT_MIN_BLOCKS}. */
  static final String MIN_BLOCKS_PROPERTY = "cardano.bean.mithril.csd.guard-blocks";

  private final ChainDb chainDb;
  private final EpochSchedule schedule;
  private final int minBlocks;

  CsdBoundaryGuard(ChainDb chainDb, EpochSchedule schedule, int minBlocks) {
    if (minBlocks < 0) {
      throw new IllegalArgumentException("minBlocks must be >= 0: " + minBlocks);
    }
    this.chainDb = chainDb;
    this.schedule = schedule;
    this.minBlocks = minBlocks;
  }

  /** The configured distance: the property when a non-negative integer, else the default. */
  static int minBlocksFromProperty(String raw) {
    if (raw == null) {
      return DEFAULT_MIN_BLOCKS;
    }
    try {
      int n = Integer.parseInt(raw.trim());
      return n >= 0 ? n : DEFAULT_MIN_BLOCKS;
    } catch (NumberFormatException e) {
      return DEFAULT_MIN_BLOCKS;
    }
  }

  /** Whether the tip is far enough past the first block of {@code epoch} (the signing epoch). */
  @Override
  public boolean test(long epoch) {
    Optional<StoredBlock> tip = chainDb.tip();
    if (tip.isEmpty()) {
      return false;
    }
    long probe = tip.get().blockNo() - minBlocks;
    if (probe < 0) {
      return false;
    }
    Optional<StoredBlock> block = chainDb.atNumber(probe);
    return block.isPresent() && schedule.epochOf(block.get().slotNo()) >= epoch;
  }
}
