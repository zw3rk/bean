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

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.network.protocols.era.Era;
import java.lang.foreign.MemorySegment;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * <b>WS91.</b> {@code LocalStateQueryDispatcher}'s {@code epochNo()}, {@code genesisConfig()} and
 * {@code interpreter()} (GetEpochNo / GetGenesisConfig / GetEraHistory — what {@code cardano-cli
 * query tip}, {@code kes-period-info} and {@code leadership-schedule} all read) called {@code
 * EpochSchedule.forMagic(networkMagic)} directly. {@code forMagic} → {@code networkName} only names
 * preprod(1)/mainnet(764824073)/preview(2) and falls back to <b>preview</b> for every other magic —
 * so a from-genesis devnet like magic-164 ("leios"/musashi) was served preview's hard-coded {@code
 * epochLength 86400}, even though the real, respun genesis says {@code 21600} (the same stale-table
 * class WS90 found at {@code GovernanceBoot}, and the same one already fixed for this class's
 * {@code GetSystemStart} reply — see {@code systemStartMs} / {@code
 * BootServices.n2cSystemStartMillis}). A respin changes the genesis roughly every two weeks; the
 * per-magic table cannot track it. Pins the new, additive {@code epochScheduleOverride} (mirroring
 * {@code systemStartMs}'s existing pattern exactly) and {@code BootServices.n2cEpochSchedule}.
 */
final class Regression_ws91_n2c_epoch_schedule_from_genesis {

  private static final long RESPUN_EPOCH_LENGTH = 21_600L;
  private static final long MAGIC_164 = 164L;

  private static byte[] hex(String s) {
    s = s.replace(" ", "");
    byte[] out = new byte[s.length() / 2];
    for (int i = 0; i < out.length; i++) {
      out[i] = (byte) Integer.parseInt(s.substring(2 * i, 2 * i + 2), 16);
    }
    return out;
  }

  private static NodeQueryState atSlot(long slot) {
    return new NodeQueryState() {
      @Override
      public Optional<Tip> tip() {
        return Optional.of(new Tip(Point.at(slot, new byte[] {1}), 1));
      }
    };
  }

  /**
   * (−) Without the override, an unnamed magic (164) falls back to {@code forMagic}'s preview
   * default (86400-slot epochs) — slot 21700 (past the REAL respun genesis's first 21600-slot
   * boundary) is still epoch 0 under the stale 86400 table.
   */
  @Test
  void epochNoWithoutTheOverrideUsesTheStaleFallback() {
    LocalStateQueryDispatcher dispatcher =
        new LocalStateQueryDispatcher(MAGIC_164, atSlot(21_700), () -> Era.CONWAY, null);
    assertArrayEqualsEpoch(0, dispatcher);
  }

  /** (+) With the genesis-derived override, the same slot correctly falls in epoch 1. */
  @Test
  void epochNoUsesTheGenesisDerivedOverride() {
    LocalStateQueryDispatcher dispatcher =
        new LocalStateQueryDispatcher(
            MAGIC_164,
            atSlot(21_700),
            () -> Era.CONWAY,
            null,
            EpochSchedule.fromGenesis(RESPUN_EPOCH_LENGTH));
    assertArrayEqualsEpoch(1, dispatcher);
  }

  private static void assertArrayEqualsEpoch(long epoch, LocalStateQueryDispatcher dispatcher) {
    byte[] out = dispatcher.answer(hex("82 00 82 00 82 06 81 01")); // GetEpochNo
    CborReader r = new CborReader(MemorySegment.ofArray(out));
    assertEquals(1, r.readArrayHeader());
    assertEquals(epoch, r.readUInt());
  }

  /** (+) GetGenesisConfig's sgEpochLength follows the genesis override, not the stale table. */
  @Test
  void genesisConfigEpochLengthUsesTheOverride() {
    LocalStateQueryDispatcher dispatcher =
        new LocalStateQueryDispatcher(
            MAGIC_164,
            NodeQueryState.GENESIS,
            () -> Era.CONWAY,
            null,
            EpochSchedule.fromGenesis(RESPUN_EPOCH_LENGTH));
    CborReader r =
        new CborReader(MemorySegment.ofArray(dispatcher.answer(hex("82 00 82 00 82 06 81 0b"))));
    assertEquals(1, r.readArrayHeader()); // current-era success envelope
    assertEquals(15, r.readArrayHeader()); // LegacyShelleyGenesis's 15 fields
    r.readRawItem(); // sgSystemStart
    r.readUInt(); // sgNetworkMagic
    r.readUInt(); // sgNetworkId
    r.readArrayHeader(); // sgActiveSlotsCoeff
    r.readUInt();
    r.readUInt();
    r.readUInt(); // sgSecurityParam
    assertEquals(
        RESPUN_EPOCH_LENGTH,
        r.readUInt(),
        "sgEpochLength must track the genesis override (21600), not forMagic(164)'s"
            + " preview-fallback 86400");
  }

  /** (+) GetEraHistory (GetInterpreter)'s era epochSize follows the genesis override. */
  @Test
  void interpreterEpochSizeUsesTheOverride() {
    LocalStateQueryDispatcher dispatcher =
        new LocalStateQueryDispatcher(
            MAGIC_164,
            NodeQueryState.GENESIS,
            () -> Era.CONWAY,
            null,
            EpochSchedule.fromGenesis(RESPUN_EPOCH_LENGTH));
    byte[] out = dispatcher.answer(hex("82 00 82 02 81 00")); // GetInterpreter
    CborReader r = new CborReader(MemorySegment.ofArray(out));
    assertEquals(1, r.readArrayHeader()); // one open-ended era (no Byron prefix)
    r.readArrayHeader(); // EraSummary [start, end, params]
    r.readArrayHeader(); // start Bound [time, slot, epoch]
    r.readUInt();
    r.readUInt();
    r.readUInt();
    r.readRawItem(); // end = null
    r.readArrayHeader(); // EraParams [epochSize, slotLength, safeZone, genesisWindow]
    assertEquals(
        RESPUN_EPOCH_LENGTH,
        r.readUInt(),
        "era-history epochSize must track the genesis override, not the stale table");
  }
}
