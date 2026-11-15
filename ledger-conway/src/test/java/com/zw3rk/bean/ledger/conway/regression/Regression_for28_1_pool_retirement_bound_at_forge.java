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

import com.zw3rk.bean.ledger.conway.Cert;
import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.MempoolTxs;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.TxLevelProjection;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * FOR28-1: the pre-sign forge re-check bounds every {@code pool_retirement} certificate against the
 * forging slot's epoch ({@code cEpoch < rEpoch && rEpoch <= cEpoch + eMax}, {@code
 * Pool.hs:198-206}) — on every level of a multi-level Dijkstra transaction, not just the top. A
 * {@code PoolRetire} admitted in epoch {@code E} for {@code E + 1} is still forgeable in {@code E}
 * but must be withheld from a block forged in {@code E + 1}, where stock nodes would refuse it.
 */
final class Regression_for28_1_pool_retirement_bound_at_forge {

  /** Mainnet, preprod and preview all run eMax = 18. */
  private static final long E_MAX = 18;

  private static final long EPOCH_E = 10;

  private static final long SLOT_IN_E = 100;
  private static final long SLOT_IN_E_PLUS_1 = 5_000;

  private static final long COIN = 2_000_000L;

  private static final byte[] POOL = filled(28, 0x71);

  // ---- (+) retained in the admitting epoch ------------------------------------------------------

  @Test
  void aRetirementForTheNextEpochIsRetainedWhileForgingInItsAdmittingEpoch() {
    Mempool mempool = mempool();
    Mempool.Tx tx = retireTx(0x11, EPOCH_E + 1);
    List<Mempool.Tx> held = List.of(tx);

    assertEquals(
        1,
        Mempool.retainForgeable(held, held, null, mempool.forgeValidationState(SLOT_IN_E)).size(),
        "retireEpoch E+1 is inside (E, E+eMax] while forging in E");
  }

  @Test
  void retirementsAtEitherEndOfTheLegalIntervalAreRetained() {
    Mempool mempool = mempool();
    Mempool.Tx first = retireTx(0x21, EPOCH_E + 1);
    Mempool.Tx last = retireTx(0x22, EPOCH_E + E_MAX);
    List<Mempool.Tx> held = List.of(first, last);

    assertEquals(
        2,
        Mempool.retainForgeable(held, held, null, mempool.forgeValidationState(SLOT_IN_E)).size(),
        "both ends of (E, E+eMax] stay forgeable in E");
  }

  // ---- (−) withheld once the forging epoch reaches the retirement epoch ------------------------

  @Test
  void aRetirementForTheNextEpochIsWithheldWhenForgingInThatEpoch() {
    Mempool mempool = mempool();
    Mempool.Tx tx = retireTx(0x31, EPOCH_E + 1);
    List<Mempool.Tx> held = List.of(tx);

    assertTrue(
        Mempool.retainForgeable(held, held, null, mempool.forgeValidationState(SLOT_IN_E_PLUS_1))
            .isEmpty(),
        "cEpoch < rEpoch fails in E+1: the block would be refused by stock nodes");
  }

  @Test
  void aRetirementForTheCurrentEpochIsWithheldEvenInThatEpoch() {
    Mempool mempool = mempool();
    Mempool.Tx tx = retireTx(0x41, EPOCH_E);
    List<Mempool.Tx> held = List.of(tx);

    assertTrue(
        Mempool.retainForgeable(held, held, null, mempool.forgeValidationState(SLOT_IN_E))
            .isEmpty(),
        "the lower bound is strict: retireEpoch must exceed the forging epoch");
  }

  // ---- every Dijkstra level ---------------------------------------------------------------------

  @Test
  void aStaleRetirementOnASubLevelWithholdsTheWholeTransaction() {
    Mempool mempool = mempool();
    Transaction parent = paymentTx(0x51);
    Transaction staleSub = retireLevelTx(0x52, EPOCH_E + 1);
    Mempool.Tx tx = twoLevel(parent, staleSub);
    List<Mempool.Tx> held = List.of(tx);

    assertEquals(
        1,
        Mempool.retainForgeable(held, held, null, mempool.forgeValidationState(SLOT_IN_E)).size(),
        "the sub-level retirement is inside the bound while forging in E");
    assertTrue(
        Mempool.retainForgeable(held, held, null, mempool.forgeValidationState(SLOT_IN_E_PLUS_1))
            .isEmpty(),
        "a stale sub-level retirement withholds the whole multi-level transaction in E+1");
  }

  // ---- fixture ----------------------------------------------------------------------------------

  /**
   * Inputs are interned per tag: {@code Transaction.Input} is a record over a {@code byte[]}, so
   * the tip entry and the spending body must share the very array — equal bytes in two arrays do
   * not resolve ({@code BadInputsUTxO}).
   */
  private static final Map<Integer, Transaction.Input> INPUTS = new HashMap<>();

  private static Transaction.Input input(int tag) {
    return INPUTS.computeIfAbsent(tag, t -> new Transaction.Input(filled(32, t), 0));
  }

  /**
   * A full-validation mempool whose slot map answers E below slot 1000 and E+1 at and above, and
   * whose certificate source has the fixture pool registered — so the only rule standing between a
   * retirement and the forge is the retirement-epoch bound itself (an unregistered pool would be
   * refused first, by {@code POOL_RETIRE_REGISTERED}).
   */
  private static Mempool mempool() {
    Map<Transaction.Input, UtxoEntry> tip = new HashMap<>();
    for (int tag : new int[] {0x11, 0x21, 0x22, 0x31, 0x41, 0x51, 0x52}) {
      tip.put(input(tag), UtxoEntry.ofCoin(COIN));
    }
    Mempool mempool = new Mempool(tip, pparams(), 0, 1 << 20);
    mempool.setProtocolMajor(10);
    mempool.setEpochOfSlot(slot -> slot < 1000 ? EPOCH_E : EPOCH_E + 1);
    mempool.setCertStateSource(
        (credentials, pools) ->
            com.zw3rk.bean.ledger.conway.CertState.EMPTY.registerPool(poolHex(), 0));
    mempool.requireCertState();
    return mempool;
  }

  private static String poolHex() {
    return java.util.HexFormat.of().formatHex(POOL);
  }

  private static ProtocolParams pparams() {
    return new ProtocolParams(
        0, // minFeeA
        0, // minFeeB
        0, // keyDeposit
        0, // poolDeposit
        0, // maxTxSize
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

  private static Mempool.Tx retireTx(int id, long retireEpoch) {
    return MempoolTxs.of(retireLevelTx(id, retireEpoch));
  }

  private static Transaction retireLevelTx(int id, long retireEpoch) {
    Certificates certs =
        new Certificates(0, 0, false, 0, 0, List.of(new Cert.PoolRetire(POOL, retireEpoch)));
    return body(id, certs);
  }

  private static Transaction paymentTx(int id) {
    return body(id, Certificates.NONE);
  }

  private static Mempool.Tx twoLevel(Transaction parent, Transaction sub) {
    List<TxLevelProjection.TxLevel> levels =
        List.of(
            new TxLevelProjection.TxLevel(parent.txId(), null, parent, List.of(), true),
            new TxLevelProjection.TxLevel(sub.txId(), null, sub, List.of(), false));
    return new Mempool.Tx(
        parent,
        new WitnessSet(List.of()),
        MempoolTxs.of(parent).rawBody(),
        null,
        null,
        null,
        true,
        200,
        com.zw3rk.bean.ledger.conway.LedgerValidator.WithdrawalRule.EXACT_DRAIN,
        levels);
  }

  private static Transaction body(int id, Certificates certs) {
    byte[] address = new byte[29];
    address[0] = 0x60;
    // The tx id must differ from the spent input's tx id: an input naming the tx itself reads as
    // a missing mempool ancestor (the producer is held but not kept yet).
    return new Transaction(
        filled(32, 0x80 + id),
        List.of(input(id)),
        List.of(new Transaction.Output(address, Transaction.Value.ada(COIN))),
        0,
        0,
        0,
        certs,
        Transaction.Collateral.NONE,
        List.of(),
        Transaction.ValidityInterval.ALWAYS,
        MultiAsset.EMPTY,
        List.of(),
        -1,
        -1,
        List.of(),
        List.of());
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }
}
