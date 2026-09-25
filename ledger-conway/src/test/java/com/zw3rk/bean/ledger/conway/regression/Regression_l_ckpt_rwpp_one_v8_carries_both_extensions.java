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
package com.zw3rk.bean.ledger.conway.regression;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborSegments;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.LedgerStateCheckpointCodec;
import com.zw3rk.bean.ledger.conway.PoolParameters;
import com.zw3rk.bean.ledger.conway.Pots;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.RewardParams;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import java.lang.foreign.MemorySegment;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * L-CKPT and L-RWPP both moved the ledger checkpoint to v8, on separate branches. There is ONE v8,
 * and it carries both extensions, each self-describing in its own entry's element count:
 *
 * <ul>
 *   <li>L-CKPT — the pots entry, 3 → 4 elements (the frozen fee snapshot, {@code ssFee});
 *   <li>L-RWPP — the reward-params entry, 5 → 6 elements (the staged reward-formula params).
 * </ul>
 *
 * This pins that a v8 checkpoint with both present round-trips losslessly, that a checkpoint from
 * every earlier version v2–v7 still loads (a producer restart must not need a wipe), and that a
 * pre-v8 stream cannot smuggle the v8-only staged element.
 */
final class Regression_l_ckpt_rwpp_one_v8_carries_both_extensions {

  private static final byte[] POOL = filled(28, 0xAA);
  private static final String POOL_HEX = HexFormat.of().formatHex(POOL);
  private static final Credential OWNER = new Credential(false, filled(28, 0x01));
  private static final RewardParams BOOT =
      new RewardParams(Ratio.of(3, 1000), Ratio.of(1, 5), Ratio.of(3, 10), 500);
  private static final RewardParams ENACTED =
      new RewardParams(Ratio.of(6, 1000), Ratio.of(1, 5), Ratio.of(3, 10), 500);

  private static byte[] filled(int n, int b) {
    byte[] out = new byte[n];
    Arrays.fill(out, (byte) b);
    return out;
  }

  /**
   * A state past one boundary, with fees accrued since it — so the frozen fee snapshot differs from
   * the live fee pot — and optionally a staged reward-param enactment.
   */
  private static LedgerState state(boolean staged) {
    StakeSnapshot go = new StakeSnapshot(Map.of(OWNER, 1_000_000_000_000L), Map.of(OWNER, POOL));
    LedgerState s = new LedgerState();
    s.seedSnapshots(go, go, go, 100L);
    s.seedDelegations(Map.of(OWNER, POOL));
    s.seedRegisteredStake(List.of(OWNER));
    s.seedPoolParams(
        Map.of(
            POOL_HEX,
            new PoolParameters(
                0L, 340_000_000L, Ratio.of(1, 100), OWNER, List.of(OWNER), List.of())));
    s.seedPots(new Pots(0L, 8_000_000_000_000_000L, 5_000L));
    s.seedRewardParams(BOOT);
    s.tickEpoch(); // freezes ssFee = 5_000
    s.accrueFees(1_234L); // the live pot moves on; the frozen value must not
    if (staged) {
      s.stageRewardParams(s.currentEpoch(), ENACTED);
    }
    return s;
  }

  /** The element count of top-level payload item {@code index} (0 = the stake snapshots). */
  private static long arityOfPayloadItem(byte[] cbor, int index) {
    CborReader r = new CborReader(MemorySegment.ofArray(cbor));
    r.readArrayHeader();
    r.readTextString();
    r.readUInt();
    for (int i = 0; i < index; i++) {
      r.skipValue();
    }
    return r.readArrayHeader();
  }

  @Test
  void aV8CheckpointCarriesBothExtensionsLosslessly() {
    LedgerState s = state(true);
    assertNotEquals(
        s.pots().orElseThrow().fees(), s.rewardFeeSnapshot(), "precondition: they differ");
    byte[] cbor = LedgerStateCheckpointCodec.encode(s.snapshot());
    assertEquals(4L, arityOfPayloadItem(cbor, 2), "L-CKPT: pots carry the frozen fee snapshot");
    assertEquals(6L, arityOfPayloadItem(cbor, 3), "L-RWPP: reward params carry the staged map");

    LedgerState restored = new LedgerState();
    restored.restore(LedgerStateCheckpointCodec.decode(cbor));
    assertEquals(s.rewardFeeSnapshot(), restored.rewardFeeSnapshot(), "frozen ssFee survives");
    assertEquals(
        Map.of(s.currentEpoch(), ENACTED),
        restored.snapshot().stagedRewardParams(),
        "the staged enactment survives");
    assertArrayEquals(
        cbor,
        LedgerStateCheckpointCodec.encode(restored.snapshot()),
        "and everything else: the restored state re-encodes byte-identically");
  }

  @Test
  void everyEarlierVersionStillLoads() {
    LedgerState s = state(false);
    byte[] v8 = LedgerStateCheckpointCodec.encode(s.snapshot());
    for (int version = 2; version <= 7; version++) {
      byte[] old = downgrade(v8, version);
      LedgerState restored = new LedgerState();
      restored.restore(LedgerStateCheckpointCodec.decode(old));
      assertTrue(restored.snapshot().stagedRewardParams().isEmpty(), "v" + version + ": none");
      assertEquals(BOOT, restored.snapshot().rewardParams().orElseThrow(), "v" + version);
      assertEquals(s.pots(), restored.pots(), "v" + version + ": the pots themselves");
      assertEquals(
          s.pots().orElseThrow().fees(),
          restored.rewardFeeSnapshot(),
          "v" + version + ": no frozen value carried, so restore re-derives it from the pot");
      assertEquals(s.currentEpoch(), restored.currentEpoch(), "v" + version);
    }
  }

  @Test
  void aPreV8StreamCannotCarryTheStagedElement() {
    byte[] v8 = LedgerStateCheckpointCodec.encode(state(true).snapshot());
    byte[] claimsV7 = withVersionWord(v8, 7);
    assertThrows(IllegalStateException.class, () -> LedgerStateCheckpointCodec.decode(claimsV7));
  }

  // ---- fixtures built by re-reading what the encoder produced, so they cannot drift ------------

  private static byte[] withVersionWord(byte[] cbor, int version) {
    CborReader r = new CborReader(MemorySegment.ofArray(cbor));
    long arity = r.readArrayHeader();
    CborWriter w = new CborWriter().writeArrayHeader(arity).writeText(r.readTextString());
    r.readUInt();
    w.writeUInt(version);
    for (long i = 0; i < arity - 2; i++) {
      w.writeEncoded(CborSegments.bytes(r.readRawItem()));
    }
    return w.toByteArray();
  }

  /**
   * Re-frame a v8 encoding (nothing staged) as version {@code v}: stake snapshots at 4 (v7) / 3
   * (v3–v6) / 2 (v2) elements, pots back to 3, no Leios keys before v5 and no donation before v6
   * (top arity 21 / 20 / 19).
   */
  private static byte[] downgrade(byte[] v8, int v) {
    CborReader r = new CborReader(MemorySegment.ofArray(v8));
    long arity = r.readArrayHeader();
    long payload = arity - 2; // 19
    int keep = v >= 6 ? 19 : v == 5 ? 18 : 17;
    CborWriter w = new CborWriter().writeArrayHeader(keep + 2).writeText(r.readTextString());
    r.readUInt();
    w.writeUInt(v);

    // 0: [mark, set, go, epoch]
    r.readArrayHeader();
    w.writeArrayHeader(4);
    int snapshotFields = v >= 7 ? 4 : v >= 3 ? 3 : 2;
    for (int snapshot = 0; snapshot < 3; snapshot++) {
      long fields = r.readArrayHeader();
      w.writeArrayHeader(snapshotFields);
      for (long f = 0; f < fields; f++) {
        byte[] item = CborSegments.bytes(r.readRawItem());
        if (f < snapshotFields) {
          w.writeEncoded(item);
        }
      }
    }
    w.writeEncoded(CborSegments.bytes(r.readRawItem())); // epoch
    // 1: reward balances
    w.writeEncoded(CborSegments.bytes(r.readRawItem()));
    // 2: pots [treasury, reserves, fees, feeSnapshot] -> [treasury, reserves, fees]
    long pots = r.readArrayHeader();
    w.writeArrayHeader(3);
    for (long f = 0; f < pots; f++) {
      byte[] item = CborSegments.bytes(r.readRawItem());
      if (f < 3) {
        w.writeEncoded(item);
      }
    }
    // 3..: verbatim, dropping what version v did not have yet
    for (long i = 3; i < payload; i++) {
      byte[] item = CborSegments.bytes(r.readRawItem());
      if (i < keep) {
        w.writeEncoded(item);
      }
    }
    return w.toByteArray();
  }
}
