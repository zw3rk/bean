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
import java.util.Arrays;
import org.junit.jupiter.api.Test;

/**
 * CN19: the mempool budgets the stock node's multi-dimensional measure ({@code Shelley/Ledger/
 * Mempool.hs} {@code txMeasure}): a transaction costs its size plus the 4-byte {@code
 * perTxOverhead}, and its summed redeemer ExUnits are budgeted too, each against 2x the per-block
 * maximum ({@code Capacity.hs} {@code computeMempoolCapacity}). Before the fix bean budgeted raw
 * bytes only, so it admitted transaction sets the reference rejects.
 */
final class Regression_cn19_mempool_measure {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /**
   * A standalone Conway tx spending a fresh input into an address the spender signs for (mirrors
   * {@code MempoolTxCountCapTest#standaloneTx}).
   */
  private static byte[] standaloneTx(int n) {
    byte[] rawBody =
        new CborWriter()
            .writeMapHeader(3)
            .writeUInt(0)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(filled(32, n))
            .writeUInt(0)
            .writeUInt(1)
            .writeArrayHeader(1)
            .writeMapHeader(2)
            .writeUInt(0)
            .writeBytes(MempoolTxs.spenderAddress())
            .writeUInt(1)
            .writeUInt(1000)
            .writeUInt(2)
            .writeUInt(0)
            .toByteArray();
    byte[] wits = MempoolTxs.spenderWitnessSet(rawBody);
    return new CborWriter()
        .writeArrayHeader(4)
        .writeEncoded(rawBody)
        .writeEncoded(wits)
        .writeBool(true)
        .writeNull()
        .toByteArray();
  }

  private static ProtocolParams params(long maxBlockExMem) {
    return new ProtocolParams(
        0, 0, 0, 0, 0, 0, Ratio.ZERO, 0, 0, 0, 0, 0, 0, CostModels.EMPTY, Ratio.ZERO, Ratio.ZERO, 0,
        maxBlockExMem, 20_000_000_000L);
  }

  /** CN19 (+): a tx's byte measure is its size plus the 4-byte per-tx overhead, and it fits. */
  @Test
  void cn19_measureIsSizePlusPerTxOverheadAndAFittingSetIsAdmitted() {
    byte[] a = standaloneTx(1);
    byte[] b = standaloneTx(2);
    assertEquals(a.length + 4, Mempool.measure(Mempool.Tx.decode(a)));
    Mempool pool = Mempool.witnessesValid((long) a.length + b.length + 2 * Mempool.PER_TX_OVERHEAD);
    assertInstanceOf(Mempool.Accepted.class, pool.admit(a));
    assertInstanceOf(Mempool.Accepted.class, pool.admit(b));
    assertEquals(2, pool.size(), "exactly the budget: both held");
    assertEquals(a.length + b.length + 8L, pool.byteSize());
  }

  /** CN19 (-): a set that fits as raw bytes but not with the per-tx overhead does not all fit. */
  @Test
  void cn19_rawBytesFitButOverheadDoesNotIsRefused() {
    byte[] a = standaloneTx(1);
    byte[] b = standaloneTx(2);
    long rawOnly = (long) a.length + b.length + 7; // < raw + 2 * 4
    Mempool pool = Mempool.witnessesValid(rawOnly);
    assertInstanceOf(Mempool.Accepted.class, pool.admit(a));
    assertInstanceOf(Mempool.Accepted.class, pool.admit(b));
    assertEquals(1, pool.size(), "reference counts bytes + 4 per tx: two txs need raw + 8");
    assertEquals(a.length + 4L, pool.byteSize());
  }

  /**
   * CN19 regression: each non-byte dimension is budgeted at twice the per-block maximum. (A
   * transaction with redeemers cannot be admitted through a relaxed mempool, which defers phase 2,
   * so the per-dimension rule is pinned directly.)
   */
  @Test
  void cn19_eachExtraDimensionIsBudgetedAtTwiceTheBlockMaximum() {
    assertTrue(Mempool.fitsDim(1500, 500, 1000), "2000 = 2 x 1000 exactly fits");
    assertFalse(Mempool.fitsDim(1500, 501, 1000), "2001 > 2 x 1000 is refused");
    assertTrue(Mempool.fitsDim(0, 5, 0), "no maximum, no bound");
    assertTrue(
        Mempool.fitsDim(Long.MAX_VALUE / 2, 1, Long.MAX_VALUE),
        "an unbounded sentinel must not wrap negative and refuse everything");
  }

  /** CN19 (+): with parameters set, a plain transaction still fits every dimension. */
  @Test
  void cn19_plainTransactionFitsTheExtraDimensionsWithParametersSet() {
    Mempool pool = Mempool.witnessesValid(1 << 20);
    pool.setProtocolParams(params(1000));
    assertInstanceOf(Mempool.Accepted.class, pool.admit(standaloneTx(1)));
    assertEquals(1, pool.size());
  }
}
