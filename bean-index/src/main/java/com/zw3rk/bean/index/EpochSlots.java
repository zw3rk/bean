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
package com.zw3rk.bean.index;

import java.util.function.LongUnaryOperator;

/**
 * The per-network epoch→first-absolute-slot map for the epoch-scoped Rich routes ({@code
 * tx_outs_epoch}, {@code epoch_block_protocols}). These need to translate a Koios {@code epoch_no}
 * to the slot range {@code [firstSlot(e), firstSlot(e+1))}.
 *
 * <p>The mapping uses the standard, fixed era constants — accurate for the <b>Shelley and later</b>
 * eras (the range these analytics endpoints care about). Mainnet has a Byron prefix (epochs 0–207
 * at 21600 slots) then Shelley+ from epoch 208 at slot 4492800 (432000-slot epochs). The
 * Shelley-genesis testnets (Preview, Preprod) use 86400-slot epochs from genesis; their handful of
 * ancient Byron epochs are not modelled (irrelevant to these routes).
 */
public final class EpochSlots {

  private EpochSlots() {}

  private static final long MAINNET_SHELLEY_EPOCH = 208;
  private static final long MAINNET_SHELLEY_SLOT = 4_492_800L;
  private static final long BYRON_EPOCH_SLOTS = 21_600;
  private static final long SHELLEY_EPOCH_SLOTS = 432_000;
  private static final long TESTNET_EPOCH_SLOTS = 86_400;

  /**
   * The epoch→first-slot function for {@code network} ({@code mainnet}, else a Shelley-genesis
   * testnet).
   */
  public static LongUnaryOperator forNetwork(String network) {
    return "mainnet".equalsIgnoreCase(network)
        ? EpochSlots::mainnetFirstSlot
        : e -> e * TESTNET_EPOCH_SLOTS;
  }

  /**
   * The inverse — the {@code slot→epoch} function for {@code network}. The exact inverse of {@link
   * #forNetwork}: {@code epochOf(firstSlot(e)) == e} and {@code firstSlot(epochOf(s)) <= s <
   * firstSlot(epochOf(s)+1)}. Needed by the ledger-accounting projection to detect epoch boundaries
   * during the fold (the block carries only its slot). Byron-prefix aware on mainnet.
   */
  public static LongUnaryOperator epochOfNetwork(String network) {
    return "mainnet".equalsIgnoreCase(network)
        ? EpochSlots::mainnetEpochOf
        : s -> s / TESTNET_EPOCH_SLOTS;
  }

  private static long mainnetFirstSlot(long epoch) {
    return epoch < MAINNET_SHELLEY_EPOCH
        ? epoch * BYRON_EPOCH_SLOTS
        : MAINNET_SHELLEY_SLOT + (epoch - MAINNET_SHELLEY_EPOCH) * SHELLEY_EPOCH_SLOTS;
  }

  private static long mainnetEpochOf(long slot) {
    // Byron covers [0, MAINNET_SHELLEY_SLOT) = 208 × 21600; Shelley+ is 432000-slot epochs after
    // it.
    return slot < MAINNET_SHELLEY_SLOT
        ? slot / BYRON_EPOCH_SLOTS
        : MAINNET_SHELLEY_EPOCH + (slot - MAINNET_SHELLEY_SLOT) / SHELLEY_EPOCH_SLOTS;
  }
}
