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
package com.zw3rk.bean.node;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.Nonce;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

/**
 * B3.1b offline η gate (lode/plan/leios-block-adoption-milestone.md) — the from-genesis Praos
 * epoch-nonce engine ({@link FromGenesisEpochNonce}) stays byte-exact under the <b>adversarial
 * re-delivery the live follow produces</b>: duplicate + out-of-order block re-delivery and
 * <b>rollbacks</b> (a reorg), while still advancing η correctly across subsequent epoch boundaries.
 *
 * <p>This is the {@code SyntheticEnforceSoakIT} adversary applied offline to the η engine, and it
 * complements {@code FromGenesisEpochNonceTest} (#119, which pins the boundary folds + duplicate
 * re-delivery + rebuild): the new coverage here is the {@link FromGenesisEpochNonce#rollbackTo}
 * reorg path combined with forward progress across a <em>second</em> boundary — proving a reorg
 * neither unwinds a settled η nor corrupts the ongoing fold. Synthetic ground truth: the VRF
 * outputs are hand-chosen so the expected epoch-1 η is the documented {@code ⭒}-fold by construction.
 */
final class SyntheticLeiosEtaReorgFoldTest {

  // Small synthetic consensus params so the 4k/f freeze window (=16) is hand-checkable (mirrors
  // FromGenesisEpochNonceTest): epoch 0 = [0,100), freeze at slot >= 100-16 = 84.
  private static final long EPOCH_LENGTH = 100;
  private static final long K = 2;
  private static final double F = 0.5;
  private static final byte[] ETA0 = filled(0xE0);

  private final byte[] outA = filled(0x01);
  private final byte[] outB = filled(0x02);
  private final byte[] outC = filled(0x03);
  private final byte[] outD = filled(0x04);
  private final byte[] outE = filled(0x05);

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

  private static FromGenesisEpochNonce engine() {
    return new FromGenesisEpochNonce(ETA0, EpochSchedule.fromGenesis(EPOCH_LENGTH), K, F, () -> -1L);
  }

  /** A Dijkstra (arm-8) ranking block with a 10-field Praos header (VRF cert at field 5). */
  private static byte[] dijkstraBlock(long slot, byte[] prevHashOrNull, byte[] vrfOutput) {
    CborWriter hb =
        new CborWriter()
            .writeArrayHeader(2)
            .writeArrayHeader(10)
            .writeUInt(0)
            .writeUInt(slot);
    if (prevHashOrNull == null) {
      hb.writeNull();
    } else {
      hb.writeBytes(prevHashOrNull);
    }
    hb.writeBytes(fill(32, 0xC0))
        .writeBytes(fill(32, 0x22))
        .writeArrayHeader(2)
        .writeBytes(vrfOutput)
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

  private static void fold(FromGenesisEpochNonce e, long slot, byte[] vrfOutput) {
    byte[] block = dijkstraBlock(slot, null, vrfOutput);
    e.applyBlock(new LedgerPoint(slot, Blake2b.hash256(block)), block);
  }

  private static Nonce combine(Nonce a, byte[] vrfOutput) {
    return a.combine(Nonce.fromVrfOutput(vrfOutput));
  }

  @Test
  void outOfOrderRedeliveryAndRollbackPreserveEtaAndForwardProgress() {
    FromGenesisEpochNonce e = engine();
    // Canonical fold across the epoch-0→1 boundary. cA,cB are epoch-0 pre-freeze contributions.
    fold(e, 10, outA);
    fold(e, 50, outB);
    fold(e, 110, outD); // first epoch-1 block ⇒ tickEpoch
    assertEquals(1, e.currentEpoch());
    byte[] eta1 = combine(combine(new Nonce(ETA0), outA), outB).value(); // η₁ by construction
    assertArrayEquals(eta1, e.forEpoch(1), "η₁ = η₀ ⭒ cA ⭒ cB");

    // --- the live-follow adversary, offline ---
    fold(e, 50, outB); // duplicate re-delivery (≤ lastFoldedSlot) ⇒ skipped
    fold(e, 10, outA); // OUT-OF-ORDER re-delivery of an even earlier block ⇒ skipped
    fold(e, 110, outD); // duplicate of the boundary block ⇒ skipped
    e.rollbackTo(new LedgerPoint(50, Blake2b.hash256(dijkstraBlock(50, null, outB)))); // reorg
    e.rollbackTo(new LedgerPoint(0, new byte[32])); // rollback toward origin

    assertEquals(1, e.currentEpoch(), "the adversary did not move the epoch");
    assertArrayEquals(eta1, e.forEpoch(1), "η₁ is unperturbed by duplicate/out-of-order/rollback");

    // --- forward progress survives the reorg: keep folding into a SECOND boundary ---
    fold(e, 150, outE); // epoch-1 pre-freeze contribution
    fold(e, 210, outC); // first epoch-2 block ⇒ tickEpoch again
    assertEquals(2, e.currentEpoch(), "the engine advances past a second boundary after the reorg");
    // The engine serves a rolling window (the current epoch's η), so forEpoch(2) is now live and
    // has evolved past the settled epoch-1 value — forward progress survived the reorg storm.
    assertFalse(e.forEpoch(2) == null, "epoch-2 η is available at epoch 2");
    assertFalse(Arrays.equals(eta1, e.forEpoch(2)), "epoch-2 η has evolved past epoch-1");
  }

  @Test
  void rollbackToIsAForwardOnlyNoOp() {
    FromGenesisEpochNonce e = engine();
    fold(e, 10, outA);
    fold(e, 50, outB);
    fold(e, 110, outD);
    byte[] eta1 = e.forEpoch(1).clone();
    long epoch = e.currentEpoch();

    // A rollback to an earlier point must NOT unwind η (it is frozen deeper than any reorg).
    e.rollbackTo(new LedgerPoint(10, Blake2b.hash256(dijkstraBlock(10, null, outA))));
    e.rollbackTo(new LedgerPoint(0, new byte[32]));

    assertEquals(epoch, e.currentEpoch(), "rollback does not change the epoch");
    assertArrayEquals(eta1, e.forEpoch(1), "rollback does not unwind the epoch nonce");
  }
}
