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
package com.zw3rk.bean.ledger.conway;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * OWNER 2026-11-02, "align to tip+1": the mempool judges a transaction's validity interval {@code
 * [invalid_before, invalid_hereafter)} at the successor of its tip, as upstream's {@code
 * tickLedgerState (ForgeInUnknownSlot st)} does (ouroboros-consensus {@code 2416493b}, {@code
 * Mempool/Impl/Common.hs}: {@code Origin -> minimumPossibleSlotNo}, {@code NotOrigin s -> succ s}),
 * and the forge at its own slot ({@code ForgeInKnownSlot}). No wall clock is read: an expired tx
 * leaves at the next adopted block.
 */
final class Regression_mempool_validity_at_tip_plus_one {

  private static final long COIN = 2_000_000L;
  private static final ProtocolParams PARAMS = new ProtocolParams(0, 0);

  @Test
  @DisplayName("(-/+) invalid_hereafter = tip+1 is refused, = tip+2 is admitted")
  void invalidHereafterIsJudgedAtTheSuccessorOfTheTip() {
    Mempool m = atTip(10);
    assertEquals(11, m.currentSlot(), "the judged slot is the successor of the tip");
    assertInstanceOf(Mempool.Rejected.class, m.admit(tx(0, -1, 11)), "11 < 11 is false");
    assertInstanceOf(Mempool.Accepted.class, m.admit(tx(1, -1, 12)));
  }

  @Test
  @DisplayName("(+/-) invalid_before = tip+1 is admitted, = tip+2 is refused")
  void invalidBeforeIsJudgedAtTheSuccessorOfTheTip() {
    Mempool m = atTip(10);
    assertInstanceOf(Mempool.Accepted.class, m.admit(tx(0, 11, -1)), "11 <= 11");
    assertInstanceOf(Mempool.Rejected.class, m.admit(tx(1, 12, -1)), "not valid before 12");
  }

  @Test
  @DisplayName("(+/-) at Origin the judged slot is minimumPossibleSlotNo, 0")
  void atOriginTheJudgedSlotIsZero() {
    Mempool m = new Mempool(seededBase(), null, -1, 1 << 20); // no tip: Origin
    assertEquals(0, m.currentSlot());
    assertInstanceOf(Mempool.Rejected.class, m.admit(tx(0, -1, 0)), "expired at slot 0");
    assertInstanceOf(Mempool.Accepted.class, m.admit(tx(1, -1, 1)));
    assertInstanceOf(Mempool.Accepted.class, m.admit(tx(2, 0, -1)));
    assertInstanceOf(Mempool.Rejected.class, m.admit(tx(3, 1, -1)), "not valid before 1");
    m.setCurrentSlot(-1); // a rollback to ORIGIN
    assertEquals(0, m.currentSlot());
  }

  @Test
  @DisplayName("(+/-) the next block's revalidation judges at its successor: drops, keeps")
  void theRevalidationAfterABlockJudgesAtItsSuccessor() {
    Mempool m = atTip(10);
    byte[] expiresAt12 = tx(0, -1, 12);
    byte[] expiresAt13 = tx(1, -1, 13);
    assertInstanceOf(Mempool.Accepted.class, m.admit(expiresAt12));
    assertInstanceOf(Mempool.Accepted.class, m.admit(expiresAt13));
    m.pruneConfirmed(List.of(input(90)), 11); // a foreign block at slot 11: judged at 12
    assertFalse(m.hasTx(txidOf(expiresAt12)), "12 < 12 is false: dropped at the block");
    assertTrue(m.hasTx(txidOf(expiresAt13)), "valid at 12");
    assertEquals(12, m.currentSlot());
  }

  @Test
  @DisplayName("(+) no wall clock: nothing expires between blocks (the E44 eviction is inert)")
  void withoutAWallClockAHeldTxLeavesOnlyAtTheNextBlock() {
    Mempool m = atTip(10);
    byte[] tx = tx(0, -1, 12);
    assertInstanceOf(Mempool.Accepted.class, m.admit(tx));
    assertFalse(m.wallClockWired());
    assertEquals(0, m.evictExpired(), "inert without a clock");
    assertTrue(m.hasTx(txidOf(tx)), "still held until a block moves the tip");
  }

  @Test
  @DisplayName("(+/-) the forge re-judges at the forging slot itself, unchanged")
  void theForgeJudgesAtTheForgingSlot() {
    Map<Transaction.Input, UtxoEntry> base = seededBase();
    Mempool m = new Mempool(base, PARAMS, -1, 1 << 20);
    m.setCurrentSlot(10);
    byte[] tx = tx(0, -1, 501);
    assertInstanceOf(Mempool.Accepted.class, m.admit(tx));
    assertTrue(contains(m.forgeSnapshotUnder(500L, PARAMS, 10), tx), "valid at slot 500");
    assertFalse(contains(m.forgeSnapshotUnder(501L, PARAMS, 10), tx), "not at 501, not at 502");
    assertEquals(11, m.currentSlot(), "the live mempool still judges at its tip's successor");
  }

  // ---- helpers ---------------------------------------------------------------------------------

  private static Mempool atTip(long tip) {
    Mempool m = new Mempool(seededBase(), null, -1, 1 << 20);
    m.setCurrentSlot(tip);
    return m;
  }

  private static boolean contains(List<Mempool.Tx> txs, byte[] cbor) {
    byte[] id = txidOf(cbor);
    return txs != null
        && txs.stream().anyMatch(t -> java.util.Arrays.equals(t.transaction().txId(), id));
  }

  private static Map<Transaction.Input, UtxoEntry> seededBase() {
    Map<Transaction.Input, UtxoEntry> base = new HashMap<>();
    for (int i = 0; i < 100; i++) {
      base.put(new Transaction.Input(input(i), 0), UtxoEntry.ofCoin(COIN));
    }
    return base;
  }

  private static byte[] txidOf(byte[] cbor) {
    return Mempool.Tx.decode(cbor).transaction().txId();
  }

  private static byte[] input(int i) {
    byte[] id = new byte[32];
    id[0] = (byte) i;
    id[1] = (byte) (i >> 8);
    return id;
  }

  /** Spend input {@code i}, one output, fee 0, with the given bounds ({@code -1}: absent). */
  private static byte[] tx(int i, long invalidBefore, long invalidHereafter) {
    int keys = 3 + (invalidHereafter >= 0 ? 1 : 0) + (invalidBefore >= 0 ? 1 : 0);
    CborWriter w =
        new CborWriter()
            .writeMapHeader(keys)
            .writeUInt(0)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(input(i))
            .writeUInt(0)
            .writeUInt(1)
            .writeArrayHeader(1)
            .writeMapHeader(2)
            .writeUInt(0)
            .writeBytes(com.zw3rk.bean.testkit.TestAddresses.noCredential())
            .writeUInt(1)
            .writeUInt(COIN)
            .writeUInt(2)
            .writeUInt(0);
    if (invalidHereafter >= 0) {
      w.writeUInt(3).writeUInt(invalidHereafter);
    }
    if (invalidBefore >= 0) {
      w.writeUInt(8).writeUInt(invalidBefore);
    }
    byte[] wits = new CborWriter().writeMapHeader(0).toByteArray();
    return new CborWriter()
        .writeArrayHeader(4)
        .writeEncoded(w.toByteArray())
        .writeEncoded(wits)
        .writeBool(true)
        .writeNull()
        .toByteArray();
  }

  private static byte[] fill(int n, int b) {
    byte[] a = new byte[n];
    java.util.Arrays.fill(a, (byte) b);
    return a;
  }
}
