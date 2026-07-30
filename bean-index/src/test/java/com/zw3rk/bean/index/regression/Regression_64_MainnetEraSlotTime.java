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
package com.zw3rk.bean.index.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.index.EpochSlots;
import com.zw3rk.bean.index.EpochTime;
import com.zw3rk.bean.index.GenesisAccounting;
import com.zw3rk.bean.index.http.scan.ScanBlockApi;
import com.zw3rk.bean.ledger.conway.api.LedgerDryRun.SlotClock;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;

/**
 * Regression for task&nbsp;#64 (the mainnet era-schedule wall-clock). Mainnet's <b>Byron prefix</b>
 * runs 20s slots until the Shelley hard-fork slot (4&nbsp;492&nbsp;800), then 1s slots — so a
 * single {@code slotLength} cannot map a slot to its wall-clock. Before #64 mainnet block/tx/epoch
 * times were left null-stubbed for exactly this reason. The fix reuses the owner-neutral
 * ledger-conway {@link SlotClock} (Byron-prefix schedule) via {@link
 * GenesisAccounting#parseEpochTime(String, String, java.util.function.LongUnaryOperator)}.
 *
 * <p>This pins the piecewise conversion at both ends of the boundary, driven through the production
 * {@link ScanBlockApi} reshaper + the {@link EpochTime} epoch clock, and cross-checks two <b>real,
 * documented mainnet wall-clocks</b>: the chain genesis (epoch&nbsp;0, 2017-09-23T21:44:51Z) and
 * the Shelley hard fork (epoch&nbsp;208 / slot&nbsp;4&nbsp;492&nbsp;800, 2020-07-29T21:44:51Z).
 */
final class Regression_64_MainnetEraSlotTime {

  // A minimal mainnet shelley-genesis: systemStart is the chain slot-0 wall-clock (= the Byron
  // genesis start), slotLength is the Shelley-onward 1s. The Byron-prefix boundary + 20s slot
  // length
  // come from the ledger network schedule, not this JSON.
  private static final String MAINNET_SHELLEY_GENESIS =
      """
      {
        "systemStart": "2017-09-23T21:44:51Z",
        "slotLength": 1,
        "epochLength": 432000,
        "maxLovelaceSupply": 45000000000000000
      }
      """;

  private static final long SHELLEY_FIRST_SLOT = 4_492_800L; // mainnet epoch 208 (208 × 21600)

  private static EpochTime mainnetClock() {
    return GenesisAccounting.parseEpochTime(
        MAINNET_SHELLEY_GENESIS, "mainnet", EpochSlots.forNetwork("mainnet"));
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /** A synthetic Conway header at {@code slot} (only the slot matters for the timestamp). */
  private static BlockHeader headerAtSlot(long slot) {
    return new BlockHeader(
        7, // eraIndex (Conway arm)
        1, // blockNo
        slot,
        filled(32, 0xAA), // prevHash
        filled(28, 0x11), // issuerVkeyHash
        filled(32, 0xCC), // vrfOutput
        1, // bodySize
        filled(32, 0xDD), // bodyHash
        0, // opcertCounter
        9, // protocolMajor
        0, // protocolMinor
        new byte[0]); // rawHeader (empty ⇒ crypto stubbed, irrelevant here)
  }

  @Test
  void byronPrefixSlotUses20sLength() {
    // Byron slot 21600 (mainnet epoch 1 first slot): systemStart + 21600 · 20s = +5 days.
    EpochTime epochTime = mainnetClock();
    SlotClock clock = epochTime.clock();
    assertEquals(Instant.parse("2017-09-28T21:44:51Z"), epochTime.at(21_600));

    String json =
        ScanBlockApi.block(
            filled(32, 0xBB), headerAtSlot(21_600), List.of(), OptionalLong.of(1), clock);
    assertTrue(json.contains("\"timestamp\":\"2017-09-28T21:44:51Z\""), json);
  }

  @Test
  void shelleySlotUses1sLengthPastTheBoundary() {
    // The boundary slot 4492800 is the Shelley hard fork — a real, documented mainnet wall-clock.
    EpochTime epochTime = mainnetClock();
    SlotClock clock = epochTime.clock();
    assertEquals(Instant.parse("2020-07-29T21:44:51Z"), epochTime.at(SHELLEY_FIRST_SLOT));
    // 3600 slots past the boundary = +3600 · 1s = +1h (NOT +20h, which a single 20s length would
    // give) — the piecewise length is exercised at the Shelley side.
    String json =
        ScanBlockApi.block(
            filled(32, 0xBB),
            headerAtSlot(SHELLEY_FIRST_SLOT + 3_600),
            List.of(),
            OptionalLong.of(208),
            clock);
    assertTrue(json.contains("\"timestamp\":\"2020-07-29T22:44:51Z\""), json);
  }

  @Test
  void epochStartTimesCrossTheByronShelleyBoundary() {
    EpochTime clock = mainnetClock();
    // Epoch 0 = chain genesis (all-Byron first slot 0).
    assertEquals(Instant.parse("2017-09-23T21:44:51Z"), clock.startOf(0));
    // Epoch 208 = the Shelley hard fork (first slot 4492800, all-Byron elapsed at 20s).
    assertEquals(Instant.parse("2020-07-29T21:44:51Z"), clock.startOf(208));
    // Epoch 209 = one Shelley epoch (432000 slots · 1s = 5 days) past the boundary.
    assertEquals(Instant.parse("2020-08-03T21:44:51Z"), clock.startOf(209));
    assertEquals(clock.startOf(209), clock.endOf(208), "epoch end = next epoch start");
  }
}
