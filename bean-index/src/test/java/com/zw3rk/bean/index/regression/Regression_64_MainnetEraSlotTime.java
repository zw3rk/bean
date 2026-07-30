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

import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.index.EpochSlots;
import com.zw3rk.bean.index.EpochTime;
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
 * times were left null-stubbed for exactly this reason. The fix consumes the public owner-neutral
 * ledger-conway {@link SlotClock} through the {@link EpochTime} facade.
 *
 * <p>The clock's own full boundary parity is pinned by {@code EpochTimeSlotClockParityTest}; this
 * regression keeps the smallest consumer proof through the production {@link ScanBlockApi}
 * reshaper.
 */
final class Regression_64_MainnetEraSlotTime {

  private static final long SHELLEY_FIRST_SLOT = 4_492_800L; // mainnet epoch 208 (208 × 21600)

  private static EpochTime mainnetClock() {
    SlotClock clock =
        new SlotClock(
            Instant.parse("2017-09-23T21:44:51Z").toEpochMilli(),
            SHELLEY_FIRST_SLOT,
            20_000L,
            1_000L);
    return new EpochTime(clock, EpochSlots.forNetwork("mainnet"));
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
  void scanBlockUsesTheShelleySlotLengthPastTheBoundary() {
    EpochTime epochTime = mainnetClock();
    SlotClock clock = epochTime.clock();
    String json =
        ScanBlockApi.block(
            filled(32, 0xBB),
            headerAtSlot(SHELLEY_FIRST_SLOT + 3_600),
            List.of(),
            OptionalLong.of(208),
            clock);
    assertTrue(json.contains("\"timestamp\":\"2020-07-29T22:44:51Z\""), json);
  }
}
