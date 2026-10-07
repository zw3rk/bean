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
package com.zw3rk.bean.node.regression;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.node.FromGenesisEpochNonce;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

/**
 * WS13 — a post-freeze hole does not veto the next epoch's η.
 *
 * <p>Epoch length 100, k = 2, f = 1/2, so {@code ceil(4k/f) = 16} and epoch 0's candidate freezes
 * at slot 84 ({@code firstSlot(1) - window}). The hole is a Dijkstra block (arm 8) whose body does
 * not decode, so the era word is known and the window is Conway's. A hole at slot 85 is after that
 * freeze, and a later block at slot 90 still supplies {@code lab}. {@code
 * PraosNonces.applyContribution} keeps the frozen candidate, so epoch 1's η ({@code candidate ⭒
 * lastEpochBlock}) does not contain slot 85's VRF. {@code tickEpoch} carries {@code evolving}
 * forward, so epoch 2 is tainted and stays vetoed.
 */
final class Regression_ws13_eta_post_freeze_hole_does_not_veto_the_next_epoch {

  private static final long EPOCH_LENGTH = 100;
  private static final long K = 2;
  private static final double F = 0.5;
  private static final byte[] ETA0 = filled(0xE0);

  /**
   * (−) Hole at slot 85, freeze at 84, a later block at slot 90 is folded. Epoch 1 is vetoed today.
   * It must be served. Epoch 2 stays vetoed.
   */
  @Test
  void aPostFreezeHoleWithALaterBlockDoesNotVetoTheNextEpoch() {
    FromGenesisEpochNonce live = engine();
    live.applyBlock(point(10, filled(0x01)), block(10, filled(0x01)));
    live.applyBlock(new LedgerPoint(85, filled(0xAA)), dijkstraHole());
    live.applyBlock(point(90, filled(0x03)), block(90, filled(0x03)));
    // Epoch 1's own candidate freezes at slot 184. Folding past it makes epoch 2's η servable
    // unless the hole's carried evolving nonce still vetoes it. Without this block, forEpoch(2)
    // is null only because the fold has not reached it.
    live.applyBlock(point(190, filled(0x04)), block(190, filled(0x04)));

    assertNotNull(
        live.forEpoch(1),
        "slot 85 is after the freeze at 84 and slot 90 still supplies lab, so epoch 1's η is"
            + " exact");
    assertNull(
        live.forEpoch(2),
        "the missing contribution is in the evolving nonce tickEpoch carries forward, so epoch 2"
            + " stays vetoed");
  }

  /** (+) A post-freeze hole that is the last block of the epoch taints lab, so epoch 1 stays vetoed. */
  @Test
  void aPostFreezeHoleThatIsTheLastBlockOfTheEpochVetoesTheNextEpoch() {
    FromGenesisEpochNonce live = engine();
    live.applyBlock(point(10, filled(0x01)), block(10, filled(0x01)));
    live.applyBlock(new LedgerPoint(90, filled(0xAB)), dijkstraHole());

    assertNull(
        live.forEpoch(1),
        "no later block in the epoch was folded, so lab is not the real last block's prev-hash");
  }

  private static FromGenesisEpochNonce engine() {
    return new FromGenesisEpochNonce(ETA0, EpochSchedule.fromGenesis(EPOCH_LENGTH), K, F, () -> 90L);
  }

  /**
   * Dijkstra era word, body not an array. Decode fails after the era word, so the hole keeps the
   * {@code ceil(4k/f)} window. Owner-approved 2026-09-28: the old bytes had no era word.
   */
  private static byte[] dijkstraHole() {
    return new CborWriter().writeArrayHeader(2).writeUInt(8).writeUInt(0).toByteArray();
  }

  private static LedgerPoint point(long slot, byte[] out) {
    return new LedgerPoint(slot, Blake2b.hash256(block(slot, out)));
  }

  private static byte[] filled(int b) {
    byte[] a = new byte[32];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static byte[] fill(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static byte[] block(long slot, byte[] vrfOutput) {
    CborWriter hb =
        new CborWriter()
            .writeArrayHeader(2)
            .writeArrayHeader(10)
            .writeUInt(0)
            .writeUInt(slot);
    hb.writeNull();
    hb.writeBytes(fill(32, 0xC0))
        .writeBytes(fill(32, 0x22))
        .writeArrayHeader(2)
        .writeBytes(java.util.Arrays.copyOf(vrfOutput, 64)) // OutputVRF is 64 bytes
        .writeBytes(fill(80, 0x44))
        .writeUInt(0)
        .writeBytes(fill(32, 0x00))
        .writeArrayHeader(4)
        .writeBytes(fill(32, 0x55))
        .writeUInt(0)
        .writeUInt(0)
        .writeBytes(fill(64, 0x66))
        .writeArrayHeader(2)
        .writeUInt(9)
        .writeUInt(0);
    byte[] header = hb.writeBytes(fill(448, 0x77)).toByteArray();
    byte[] emptyArr = new CborWriter().writeArrayHeader(0).toByteArray();
    byte[] emptyMap = new CborWriter().writeMapHeader(0).toByteArray();
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(8)
        .writeArrayHeader(7)
        .writeEncoded(header)
        .writeEncoded(emptyArr)
        .writeEncoded(emptyArr)
        .writeEncoded(emptyMap)
        .writeEncoded(emptyArr)
        .writeNull()
        .writeNull()
        .toByteArray();
  }
}
