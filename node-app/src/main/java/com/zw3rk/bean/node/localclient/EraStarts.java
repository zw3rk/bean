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
package com.zw3rk.bean.node.localclient;

/**
 * HC79: the start {@code Bound} of each era the public networks have entered, for {@code
 * QueryAnytime GetEraStart}. Each row is {@code {timeSeconds, slot, epoch}} for Byron (0) through
 * Conway (6); the time is seconds since the system start (written as picoseconds on the wire).
 *
 * <p>Source: amaru {@code crates/amaru-kernel/src/cardano/era_history.rs} (the third
 * implementation's era histories), cross-checked by arithmetic: after the Byron prefix every era
 * starts at {@code shelleySlot + (epoch - shelleyEpoch) * epochLength} and the time grows one
 * second per slot (mainnet Shelley 4,492,800 / 208 / 89,856,000 s; preprod 86,400 / 4 / 1,728,000
 * s; preview has no Byron prefix, and every era through Alonzo starts at genesis). Amaru's preview
 * Allegra row says epoch 5 at slot 0, which cannot hold with 86,400-slot epochs; it is epoch 0
 * here, like the rows around it.
 */
final class EraStarts {

  private EraStarts() {}

  private static final long MAINNET = 764_824_073L;
  private static final long PREPROD = 1L;
  private static final long PREVIEW = 2L;

  private static final long[][] MAINNET_STARTS = {
    {0, 0, 0},
    {89_856_000, 4_492_800, 208},
    {101_952_000, 16_588_800, 236},
    {108_432_000, 23_068_800, 251},
    {125_280_000, 39_916_800, 290},
    {157_680_000, 72_316_800, 365},
    {219_024_000, 133_660_800, 507},
  };

  private static final long[][] PREPROD_STARTS = {
    {0, 0, 0},
    {1_728_000, 86_400, 4},
    {2_160_000, 518_400, 5},
    {2_592_000, 950_400, 6},
    {3_024_000, 1_382_400, 7},
    {5_184_000, 3_542_400, 12},
    {70_416_000, 68_774_400, 163},
  };

  private static final long[][] PREVIEW_STARTS = {
    {0, 0, 0},
    {0, 0, 0},
    {0, 0, 0},
    {0, 0, 0},
    {0, 0, 0},
    {259_200, 259_200, 3},
    {55_814_400, 55_814_400, 646},
  };

  /**
   * The start of {@code era} on the network {@code magic}, or {@code null} when it is not known.
   * Byron (0) starts at genesis on every network.
   */
  static long[] start(long magic, int era) {
    if (era == 0) {
      return new long[] {0, 0, 0};
    }
    long[][] table =
        magic == MAINNET
            ? MAINNET_STARTS
            : magic == PREPROD ? PREPROD_STARTS : magic == PREVIEW ? PREVIEW_STARTS : null;
    if (table == null || era < 0 || era >= table.length) {
      return null;
    }
    return table[era].clone();
  }
}
