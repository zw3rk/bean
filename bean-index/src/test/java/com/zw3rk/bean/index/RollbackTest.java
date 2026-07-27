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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.AssetId;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import java.math.BigInteger;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Rollback-aware index: precise reorg reversal via the inverse-op journal (ADR-0011; rules 4/8).
 */
final class RollbackTest {

  private final byte[] addrA = Fixtures.baseAddress(0x01, 0x02);
  private final byte[] addrB = Fixtures.baseAddress(0x03, 0x04);
  private final byte[] addrC = Fixtures.baseAddress(0x05, 0x06);
  private final AssetId bean = Fixtures.asset(0x0A, "BEAN");

  private static final IndexPoint A = Fixtures.point(100, 0xA1);
  private static final IndexPoint B = Fixtures.point(200, 0xB2);
  private static final IndexPoint C = Fixtures.point(300, 0xC3);

  private final OutputRef refA = new OutputRef(Fixtures.txId(0x10), 0);
  private final OutputRef refB = new OutputRef(Fixtures.txId(0x20), 0);
  private final OutputRef refC = new OutputRef(Fixtures.txId(0x30), 0);

  /** Apply the canonical 3-block chain A→B→C. */
  private void applyChain(InMemoryIndex idx) {
    idx.apply(
        new IngestBlock(
            A,
            1,
            List.of(
                Fixtures.btx(
                    Fixtures.tx(0x10, List.of(), List.of(Fixtures.adaOut(addrA, 1_000_000L)))))));
    MultiAsset mint = Fixtures.oneAsset(bean, 5);
    idx.apply(
        new IngestBlock(
            B,
            2,
            List.of(
                Fixtures.btx(
                    Fixtures.txMint(
                        0x20,
                        List.of(Fixtures.input(0x10, 0)),
                        List.of(Fixtures.assetOut(addrB, 2_000_000L, mint)),
                        mint)))));
    idx.apply(
        new IngestBlock(
            C,
            3,
            List.of(
                Fixtures.btx(
                    Fixtures.tx(0x30, List.of(), List.of(Fixtures.adaOut(addrC, 3_000_000L)))))));
  }

  @Test
  void rollbackUndoesBlocksPrecisely() {
    InMemoryIndex idx = new InMemoryIndex();
    applyChain(idx);
    assertEquals(3, idx.matchCount());

    // Undo block C only.
    idx.rollbackTo(B);
    assertEquals(B, idx.tip().orElseThrow());
    assertTrue(idx.getMatch(refC).isEmpty(), "C's output gone");
    assertTrue(idx.getMatch(refB).isPresent(), "B's output stays");
    assertFalse(idx.getMatch(refA).orElseThrow().isUnspent(), "A still spent by B");

    // Undo block B too — A's input un-spends, B's output + the mint vanish.
    idx.rollbackTo(A);
    assertEquals(A, idx.tip().orElseThrow());
    assertTrue(idx.getMatch(refA).orElseThrow().isUnspent(), "spend reversed");
    assertTrue(idx.getMatch(refB).isEmpty());
    assertEquals(BigInteger.ZERO, idx.assetSupply(KalxasFixtures.asset(bean)), "mint reversed");
    assertTrue(idx.assetFirstMintSlot(KalxasFixtures.asset(bean)).isEmpty());
    assertEquals(0, idx.matchesByAddress(addrB).size());
    assertEquals(1, idx.matchCount());
  }

  @Test
  void rollbackToOriginEmptiesIndex() {
    InMemoryIndex idx = new InMemoryIndex();
    applyChain(idx);
    idx.rollbackToOrigin();
    assertTrue(idx.tip().isEmpty());
    assertEquals(0, idx.matchCount());
    assertEquals(BigInteger.ZERO, idx.assetSupply(KalxasFixtures.asset(bean)));
  }

  @Test
  void reorgReappliesAfterRollback() {
    InMemoryIndex idx = new InMemoryIndex();
    applyChain(idx);
    idx.rollbackTo(A);
    // A competing block at slot 150 (> A) is now acceptable (monotonic from the new tip).
    IndexPoint bPrime = Fixtures.point(150, 0xBB);
    idx.apply(
        new IngestBlock(
            bPrime,
            2,
            List.of(
                Fixtures.btx(Fixtures.tx(0x21, List.of(), List.of(Fixtures.adaOut(addrB, 7L)))))));
    assertEquals(bPrime, idx.tip().orElseThrow());
    assertTrue(idx.getMatch(new OutputRef(Fixtures.txId(0x21), 0)).isPresent());
  }

  @Test
  void noopWhenTargetIsCurrentTip() {
    InMemoryIndex idx = new InMemoryIndex();
    applyChain(idx);
    idx.rollbackTo(C);
    assertEquals(C, idx.tip().orElseThrow());
    assertEquals(3, idx.matchCount());
  }

  // ---- negative --------------------------------------------------------------------------------

  @Test
  void rejectsUnknownTarget() {
    InMemoryIndex idx = new InMemoryIndex();
    applyChain(idx);
    // A point that was never a tip (slot between blocks) and one beyond the tip both fail.
    assertThrows(IllegalArgumentException.class, () -> idx.rollbackTo(Fixtures.point(150, 0xFF)));
    assertThrows(IllegalArgumentException.class, () -> idx.rollbackTo(Fixtures.point(999, 0xFF)));
  }

  @Test
  void rejectsRollbackBeyondRetainedWindow() {
    InMemoryIndex idx = new InMemoryIndex(2); // keep only the last 2 blocks' undo
    for (int n = 1; n <= 4; n++) {
      idx.apply(new IngestBlock(Fixtures.point(n * 100L, n), n, List.of()));
    }
    // The oldest reachable boundary is slot 200; rolling back to slot 100 is beyond the window.
    idx.rollbackTo(Fixtures.point(200, 2));
    assertThrows(IllegalArgumentException.class, () -> idx.rollbackTo(Fixtures.point(100, 1)));
  }
}
