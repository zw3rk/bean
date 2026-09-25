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

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborSegments;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.LedgerStateCheckpointCodec;
import com.zw3rk.bean.ledger.conway.Pots;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.RewardParams;
import com.zw3rk.bean.ledger.conway.RewardsCalculator;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import java.lang.foreign.MemorySegment;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * L-CKPT — a ledger checkpoint must carry the frozen fee snapshot ({@code ssFee}, {@link
 * LedgerState#rewardFeeSnapshot()}).
 *
 * <p>SNAP freezes the fee pot at the epoch boundary. The next reward update consumes that frozen
 * value, not the live pot, which keeps accruing the current epoch's fees. The checkpoint did not
 * carry the frozen value, so {@code restore} re-derived it from the live pot. A checkpoint cut
 * after fees accrued mid-epoch therefore resumed with a reward pot that included this epoch's fees
 * one epoch too early: a reward and σ divergence from the chain until the next freeze.
 */
final class Regression_l_ckpt_checkpoint_carries_the_frozen_fee_snapshot {

  private static final long FROZEN_FEES = 50_000_000L;
  private static final long ACCRUED_SINCE_BOUNDARY = 30_000_000L;

  /** A state whose frozen ssFee (50 ADA) differs from its live fee pot (80 ADA). */
  private static LedgerState midEpoch() {
    LedgerState s = new LedgerState();
    StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of());
    s.seedSnapshots(empty, empty, empty, 0L);
    s.seedPots(new Pots(0L, 14_999_999_099_000_000L, FROZEN_FEES)); // ssFee := 50 ADA
    s.seedRewardParams(new RewardParams(Ratio.of(3, 1000), Ratio.of(1, 5), Ratio.of(3, 10), 150));
    s.accrueFees(ACCRUED_SINCE_BOUNDARY); // the live pot moves on; the frozen value must not
    return s;
  }

  private static RewardsCalculator.Result rewardUpdate(LedgerState s) {
    return s.computeRewardUpdate(20, 21_600, 45_000_000_000_000_000L).orElseThrow();
  }

  @Test
  void aMidEpochCheckpointRestoresTheFrozenFeeSnapshotNotTheLivePot() {
    LedgerState orig = midEpoch();
    assertEquals(FROZEN_FEES, orig.rewardFeeSnapshot(), "precondition: ssFee is the frozen value");
    assertEquals(
        FROZEN_FEES + ACCRUED_SINCE_BOUNDARY,
        orig.pots().orElseThrow().fees(),
        "precondition: the live pot has moved on");

    LedgerState restored = new LedgerState();
    restored.restore(
        LedgerStateCheckpointCodec.decode(LedgerStateCheckpointCodec.encode(orig.snapshot())));

    assertEquals(
        FROZEN_FEES,
        restored.rewardFeeSnapshot(),
        "restore must reinstate the frozen ssFee, not re-derive it from the live fee pot");
    assertEquals(
        rewardUpdate(orig).feesConsumed(),
        rewardUpdate(restored).feesConsumed(),
        "the first post-restore reward update must consume the same fees as an uninterrupted run");
  }

  @Test
  void theFrozenFeeSnapshotIsByteExactAcrossReencode() {
    byte[] first = LedgerStateCheckpointCodec.encode(midEpoch().snapshot());
    LedgerState restored = new LedgerState();
    restored.restore(LedgerStateCheckpointCodec.decode(first));
    assertArrayEquals(first, LedgerStateCheckpointCodec.encode(restored.snapshot()));
  }

  @Test
  void aCheckpointWithoutTheFieldStillLoadsAndFallsBackToTheLivePot() {
    // Backward compatibility: a v2–v7 checkpoint has a 3-element pots entry and no frozen fee
    // snapshot. It must still decode (a producer restart needs no wipe) and restore exactly as it
    // always did — with ssFee re-derived from the live pot.
    byte[] legacy = asLegacyV7(LedgerStateCheckpointCodec.encode(midEpoch().snapshot()));
    LedgerState restored = new LedgerState();
    restored.restore(LedgerStateCheckpointCodec.decode(legacy));
    assertEquals(FROZEN_FEES + ACCRUED_SINCE_BOUNDARY, restored.rewardFeeSnapshot());
  }

  /**
   * Re-frame the current encoding as the v7 layout: version word 7 and the pots entry (payload item
   * 3) cut back to {@code [treasury, reserves, fees]}. Built by re-reading the encoder's own output
   * so the fixture cannot drift from what the encoder writes.
   */
  private static byte[] asLegacyV7(byte[] current) {
    CborReader r = new CborReader(MemorySegment.ofArray(current));
    long arity = r.readArrayHeader();
    CborWriter w = new CborWriter().writeArrayHeader(arity).writeText(r.readTextString());
    r.readUInt(); // the current version word
    w.writeUInt(7);
    w.writeEncoded(CborSegments.bytes(r.readRawItem())); // snapshots
    w.writeEncoded(CborSegments.bytes(r.readRawItem())); // reward balances
    long potsArity = r.readArrayHeader(); // pots — present in midEpoch()
    w.writeArrayHeader(3).writeUInt(r.readUInt()).writeUInt(r.readUInt()).writeUInt(r.readUInt());
    for (long i = 3; i < potsArity; i++) {
      r.skipValue();
    }
    for (long i = 3; i < arity - 2; i++) {
      w.writeEncoded(CborSegments.bytes(r.readRawItem()));
    }
    return w.toByteArray();
  }
}
