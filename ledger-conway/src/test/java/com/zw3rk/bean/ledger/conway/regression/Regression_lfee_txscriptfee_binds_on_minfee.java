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

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.ValidationException;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import java.math.BigInteger;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * <b>L-FEE</b> — the Conway minimum fee must include {@code txscriptfee}, the execution-unit term.
 *
 * <p>cardano-ledger: {@code getConwayMinFeeTx = alonzoMinFeeTx <+> tierRefScriptFee …} and {@code
 * alonzoMinFeeTx = shelleyMinFee <+> txscriptfee (prices pp) (totExUnits tx)}. bean's {@code
 * ProtocolParams.minFee} was {@code size*minFeeA + minFeeB + tierRefScriptFee} only — the whole
 * execution-unit term was absent from the tree. A script transaction therefore cleared bean's
 * min-fee at the price of a <em>non-script</em> transaction of the same size, so bean's producer
 * would pack and forge underpriced Plutus transactions and its mempool would admit and diffuse
 * them; the network charges the script fee and rejects them.
 *
 * <p><b>The rounding is load-bearing.</b> {@code txscriptfee} is
 * {@code ceiling(mem*priceMem + steps*priceSteps)} — the ceiling of one exact rational SUM
 * (FEE-41). Not a floor, and not a per-component ceiling: {@code ceil(a)+ceil(b)} exceeds {@code
 * ceil(a+b)} whenever both parts have fractional remainders, which would over-charge and
 * false-reject a transaction the network accepts. {@link #perComponentCeilingWouldOverchargeByOne}
 * pins the discriminator on values chosen so the two readings differ by exactly 1 lovelace.
 */
final class Regression_lfee_txscriptfee_binds_on_minfee {

  /** Mainnet-shaped prices: priceMem 0.0577, priceSteps 0.0000721. */
  private static final Ratio PRICE_MEM = Ratio.of(577, 10_000);
  private static final Ratio PRICE_STEPS = Ratio.of(721, 10_000_000);

  private static final long MIN_FEE_A = 44;
  private static final long MIN_FEE_B = 155_381;
  private static final long SIZE = 1_000;

  // ---- (−) a script tx paying only the size fee must be rejected -------------------------------

  @Test
  void aScriptTxPayingOnlyTheSizeFeeIsRejected() {
    long mem = 2_000_000L;
    long steps = 500_000_000L;
    long sizeFee = SIZE * MIN_FEE_A + MIN_FEE_B;
    long scriptFee = ceilingOfSum(mem, steps);
    assertTrue(scriptFee > 0, "the fixture must actually carry a script fee");

    // Exactly the old minimum: enough for the size terms, one lovelace short of the script term.
    long fee = sizeFee + scriptFee - 1;

    ValidationException rejected =
        assertThrows(
            ValidationException.class,
            () -> validate(fee, mem, steps),
            "a transaction one lovelace below sizeFee+txscriptfee must be refused — before L-FEE"
                + " bean charged the size terms alone and accepted it");
    assertTrue(
        rejected.getMessage().contains("below min-fee"),
        "the refusal must be the min-fee rule: " + rejected.getMessage());
  }

  // ---- (+) paying the exact ceiling-of-sum is accepted -----------------------------------------

  @Test
  void aScriptTxPayingTheExactCeilingOfTheSumIsAccepted() {
    long mem = 2_000_000L;
    long steps = 500_000_000L;
    long fee = SIZE * MIN_FEE_A + MIN_FEE_B + ceilingOfSum(mem, steps);

    assertDoesNotThrow(
        () -> validate(fee, mem, steps),
        "paying exactly size terms + ceiling(mem*priceMem + steps*priceSteps) must be accepted;"
            + " charging more would false-reject a transaction the network takes");
  }

  // ---- (−) the rounding discriminator: ceiling-of-sum, not per-component ceiling ---------------

  @Test
  void perComponentCeilingWouldOverchargeByOne() {
    // mem*priceMem = 10 * 577/10000   = 0.577      (fractional)
    // steps*priceSteps = 10 * 721/1e7 = 0.000721   (fractional)
    // ceiling of the SUM        = ceil(0.577721) = 1
    // per-component ceiling sum = 1 + 1           = 2
    long mem = 10L;
    long steps = 10L;
    assertEquals(1L, ceilingOfSum(mem, steps), "ceiling of the exact rational sum");
    assertEquals(
        2L,
        ceilingPerComponent(mem, steps),
        "the wrong reading — kept here so the discriminator is explicit");

    long fee = SIZE * MIN_FEE_A + MIN_FEE_B + 1; // the CORRECT minimum

    assertDoesNotThrow(
        () -> validate(fee, mem, steps),
        "paying the ceiling-of-sum must be accepted; a per-component ceiling would demand 2 and"
            + " false-reject this transaction");
  }

  @Test
  void oneLovelaceBelowTheCeilingOfSumIsStillRejected() {
    long mem = 10L;
    long steps = 10L;
    long fee = SIZE * MIN_FEE_A + MIN_FEE_B; // script term rounds up to 1, so this is short

    assertThrows(
        ValidationException.class,
        () -> validate(fee, mem, steps),
        "a sub-lovelace script cost still rounds UP to 1 — a floor would let this through");
  }

  // ---- golden: Alonzo goldenMinFee at the pinned prices ----------------------------------------

  @Test
  void txscriptfeeMatchesTheAlonzoGoldenAtPinnedPrices() {
    // Alonzo/Golden.hs pins prices 0.0577 / 0.0000721; at 10 mem / 10 steps the script fee is
    // ceil(0.577 + 0.000721) = 1. The arithmetic is asserted directly so a prices-decode change
    // cannot silently move the fee.
    assertEquals(Ratio.of(577, 10_000), PRICE_MEM, "priceMem 0.0577");
    assertEquals(Ratio.of(721, 10_000_000), PRICE_STEPS, "priceSteps 0.0000721");
    assertEquals(1L, ceilingOfSum(10L, 10L));
    // 1000 mem / 1_000_000 steps: 57.7 + 72.1 = 129.8 -> 130
    assertEquals(130L, ceilingOfSum(1_000L, 1_000_000L));
  }

  // ---- harness ---------------------------------------------------------------------------------

  /** Drive the mempool-facing admission rule, which is the path a producer packs against. */
  private static void validate(long fee, long exUnitsMem, long exUnitsSteps) {
    Transaction.Input spent = new Transaction.Input(filled(32, 0x01), 0);
    byte[] txId = Blake2b.hash256(new byte[] {1});
    Transaction tx =
        new Transaction(txId, List.of(spent), List.of(output(1_000_000)), fee);
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(spent, UtxoEntry.ofCoin(100_000_000L));
    new LedgerValidator(utxo, pparams())
        .requireFeeAndSize(tx, witnessSetWith(exUnitsMem, exUnitsSteps), SIZE);
  }

  private static ProtocolParams pparams() {
    return new ProtocolParams(
        MIN_FEE_A,
        MIN_FEE_B,
        0, // keyDeposit
        0, // poolDeposit
        0, // maxTxSize (0 = no limit)
        0, // coinsPerUtxoByte
        Ratio.ZERO, // minFeeRefScriptCostPerByte
        0, // collateralPercentage
        0, // maxValSize
        0, // maxCollateralInputs
        0, // maxTxExUnitsMem
        0, // maxTxExUnitsSteps
        0, // govActionDeposit
        null, // costModels
        PRICE_MEM,
        PRICE_STEPS);
  }

  private static WitnessSet witnessSetWith(long exUnitsMem, long exUnitsSteps) {
    return new WitnessSet(
        List.of(), // vkey witnesses
        List.of(), // bootstrap witnesses
        List.of(), // native scripts
        List.of(), // plutus v1
        List.of(), // plutus v2
        List.of(), // plutus v3
        List.of(), // plutus datums
        List.of(
            new WitnessSet.Redeemer(
                WitnessSet.Redeemer.Tag.SPEND, 0, null, null, exUnitsMem, exUnitsSteps)));
  }

  /** {@code ceiling(mem*priceMem + steps*priceSteps)} — the upstream reading. */
  private static long ceilingOfSum(long mem, long steps) {
    Ratio sum =
        Ratio.ofLong(mem).multiply(PRICE_MEM).add(Ratio.ofLong(steps).multiply(PRICE_STEPS));
    return ceiling(sum);
  }

  /** The WRONG reading, kept only as the discriminator in the test above. */
  private static long ceilingPerComponent(long mem, long steps) {
    return ceiling(Ratio.ofLong(mem).multiply(PRICE_MEM))
        + ceiling(Ratio.ofLong(steps).multiply(PRICE_STEPS));
  }

  private static long ceiling(Ratio r) {
    BigInteger[] qr = r.numerator().divideAndRemainder(r.denominator());
    BigInteger q = qr[0];
    if (qr[1].signum() > 0) {
      q = q.add(BigInteger.ONE);
    }
    return q.longValueExact();
  }

  private static Transaction.Output output(long coin) {
    return new Transaction.Output(filled(29, 0x60), Transaction.Value.ada(coin));
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }
}
