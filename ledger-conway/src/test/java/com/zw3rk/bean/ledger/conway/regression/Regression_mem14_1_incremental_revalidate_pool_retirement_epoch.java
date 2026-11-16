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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.Cert;
import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.MempoolTxs;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * MEM14-1 — the incremental revalidate path must re-judge a held transaction's {@code
 * pool_retirement} epoch, exactly as the full rebuild does.
 *
 * <p>{@code Mempool.incrementalDropReason} re-ran {@code requireValidityInterval} when the slot
 * advanced (TX-4) but skipped {@code requirePoolRetirementEpoch}, which the full rebuild runs. A
 * retirement announced for epoch {@code e} is legal while the current epoch is {@code e - 1} and
 * becomes {@code StakePoolRetirementWrongEpochPOOL} once epoch {@code e} is entered ({@code cepoch
 * < e}, strictly). A transaction admitted in epoch 0 retiring its pool in epoch 1 therefore stayed
 * held — and forgeable — after the boundary, while every stock node refuses it.
 */
final class Regression_mem14_1_incremental_revalidate_pool_retirement_epoch {

  /** Short epochs so the test crosses a boundary by advancing the slot. */
  private static final long EPOCH_LENGTH = 100;

  /** Mainnet/preprod/preview all run eMax = 18. */
  private static final long E_MAX = 18;

  private static final byte[] POOL_ID = MempoolTxs.keyHash(0xA7);

  private static final Transaction.Input SPENT = new Transaction.Input(filled(32, 0x02), 0);

  private static final long FUNDED = 10_000_000L;

  /**
   * (−) A retirement for epoch 1, admitted in epoch 0, must be evicted by the incremental
   * revalidate once epoch 1 is entered — before the fix it stayed held.
   */
  @Test
  void aRetirementThatBecomesCurrentIsEvictedByIncrementalRevalidate() {
    Mempool mempool = mempool();
    mempool.setCurrentSlot(50); // epoch 0
    assertTrue(
        mempool.add(txRetiring(1)), "a retirement one epoch out is legal at admission (epoch 0)");
    assertEquals(1, mempool.size());

    mempool.setCurrentSlot(EPOCH_LENGTH); // epoch 1: the announced epoch is now current
    mempool.revalidate();
    assertEquals(
        0,
        mempool.size(),
        "epoch 1 entered: retiring in epoch 1 is StakePoolRetirementWrongEpochPOOL,"
            + " so the incremental revalidate must evict the transaction");
  }

  /**
   * (+) A retirement still in the future survives the same incremental revalidate — eviction must
   * not drop a transaction whose certificate is still legal.
   */
  @Test
  void aRetirementStillInTheFutureSurvivesIncrementalRevalidate() {
    Mempool mempool = mempool();
    mempool.setCurrentSlot(50); // epoch 0
    assertTrue(mempool.add(txRetiring(2)), "a retirement two epochs out is legal at admission");
    assertEquals(1, mempool.size());

    mempool.setCurrentSlot(EPOCH_LENGTH); // epoch 1: epoch 2 is still (cepoch, cepoch + eMax]
    mempool.revalidate();
    assertEquals(
        1,
        mempool.size(),
        "epoch 1 entered: retiring in epoch 2 is still legal, so the transaction must be kept");
  }

  // ---- harness ----------------------------------------------------------------------------------

  private static Mempool mempool() {
    Map<Transaction.Input, UtxoEntry> tip = new HashMap<>();
    tip.put(SPENT, UtxoEntry.ofCoin(FUNDED));
    Mempool mempool = new Mempool(tip, pparams(), -1, 1 << 20);
    mempool.setEpochOfSlot(slot -> slot / EPOCH_LENGTH);
    return mempool;
  }

  private static Mempool.Tx txRetiring(long retirementEpoch) {
    Transaction tx =
        new Transaction(
            Blake2b.hash256(new byte[] {(byte) retirementEpoch}),
            List.of(SPENT),
            List.of(new Transaction.Output(com.zw3rk.bean.testkit.TestAddresses.noCredential(), Transaction.Value.ada(FUNDED))),
            0,
            0,
            0,
            new Certificates(
                0, 0, false, 0, 0, List.of(new Cert.PoolRetire(POOL_ID, retirementEpoch))),
            new Transaction.Collateral(List.of(), null, 0));
    return MempoolTxs.signedOf(tx);
  }

  private static ProtocolParams pparams() {
    return new ProtocolParams(
        0, // minFeeA — the fee rule is not what this test is about
        0, // minFeeB
        0, // keyDeposit
        0, // poolDeposit
        0, // maxTxSize (0 is unchecked)
        0, // coinsPerUtxoByte
        Ratio.ZERO, // minFeeRefScriptCostPerByte
        0, // collateralPercentage
        0, // maxValSize
        0, // maxCollateralInputs
        0, // maxTxExUnitsMem
        0, // maxTxExUnitsSteps
        0, // govActionDeposit
        null, // costModels
        Ratio.ZERO, // priceMem
        Ratio.ZERO, // priceSteps
        0, // maxBlockBodySize
        0, // maxBlockExUnitsMem
        0, // maxBlockExUnitsSteps
        0, // drepDeposit
        E_MAX);
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }
}
