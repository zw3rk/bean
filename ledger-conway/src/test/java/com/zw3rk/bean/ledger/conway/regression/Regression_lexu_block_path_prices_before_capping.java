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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.ValidationException;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * <b>L-EXU</b> — the block path priced execution units <em>before</em> capping them, so the
 * min-fee rule could be handed an aggregate no {@code long} can hold.
 *
 * <p>Introduced by {@code bb245a21f} (the L-FEE {@code txscriptfee} term). {@code
 * LedgerValidator.applyBlockTransaction} ran {@code requireMinFee} at rule 3 and {@code
 * requireExUnits} — the {@code maxTxExUnits} cap — only at rule 7. A redeemer's declared {@code
 * ex_units} are two unranged wire {@code uint}s, so a followed block can carry 18 distinct
 * redeemers each declaring {@code mem = 2^63−1}. Two failure modes followed, both on a block a
 * slot leader can actually forge:
 *
 * <ul>
 *   <li><b>The wedge.</b> {@code 18 · (2^63−1) · 577/10000 = 9 579 394 197 477 370 154 >
 *       Long.MAX_VALUE}, so {@code Ratio.ceilingToLong()} raised an {@link ArithmeticException}
 *       — <em>not</em> a {@link ValidationException}. {@code BlockValidator} catches only {@code
 *       ValidationException} and {@code NodeFollower} catches nothing, so on a single-peer follow
 *       the throw escapes {@code divergencesInAccountsPass} (skipping {@code endBlock()}), the
 *       block is never persisted, and every re-fetch re-throws: a permanent halt.
 *   <li><b>The negative minimum.</b> Tuned slightly lower the script term lands just under {@code
 *       Long.MAX_VALUE} and the four-term {@code long} sum in {@code ProtocolParams.minFee} wraps
 *       <em>negative</em>, so {@code tx.fee() < minFee} is false and a transaction paying nothing
 *       clears the minimum. On the block path that was masked one rule later by {@code
 *       requireExUnits}; on {@code requireFeeAndSize} — the overload every admission path must use
 *       ({@code Mempool:4393}) — nothing masks it.
 * </ul>
 *
 * <p><b>The fix has two halves and both are load-bearing.</b> Reordering {@code requireExUnits}
 * ahead of {@code requireMinFee} (mirroring the mempool, LED-1) is not sufficient on its own: the
 * cap is a no-op whenever {@code maxTxExUnits} is unset (a tool, a test, or any {@code
 * ProtocolParams} that never decoded key 20), and the admission overload does not run the cap at
 * all. So the arithmetic itself is made exact — the whole four-term minimum is accumulated as a
 * {@link BigInteger} and compared against the declared fee in that domain, exactly as upstream's
 * {@code Coin} (an unbounded {@code Integer}) does.
 *
 * <p><b>No false reject.</b> Exact arithmetic can only change the verdict where the {@code long}
 * form was already wrong. Upstream computes the minimum in unbounded {@code Integer}; a minimum
 * above {@code Long.MAX_VALUE} is one no fee can meet (the max ada supply is {@code 45e15}), so
 * upstream rejects those transactions too, with {@code FeeTooSmallUTxO}. The (+) cases below pin
 * that everything in range prices identically to before, on both the admission and the block path.
 */
final class Regression_lexu_block_path_prices_before_capping {

  /** Mainnet prices: priceMem 0.0577, priceSteps 0.0000721. */
  private static final Ratio PRICE_MEM = Ratio.of(577, 10_000);

  private static final Ratio PRICE_STEPS = Ratio.of(721, 10_000_000);

  private static final long MIN_FEE_A = 44;
  private static final long MIN_FEE_B = 155_381;

  /** Mainnet maxTxExUnits. */
  private static final long MAX_EXUNITS_MEM = 14_000_000L;

  private static final long MAX_EXUNITS_STEPS = 10_000_000_000L;

  /** The review's figure: 18 redeemers each declaring the largest wire-legal mem. */
  private static final int REDEEMERS = 18;

  private static final long FUNDED = 100_000_000L;

  private static final Transaction.Input SPENT = new Transaction.Input(filled(32, 0x01), 0);

  // ---- (−) the wedge: an overflowing script fee must be a ValidationException ------------------

  @Test
  void anOverflowingScriptFeeIsAValidationFailureNotAnArithmeticException() {
    List<BigInteger> mems = maxedMems();
    assertTrue(
        pricedExactly(mems).compareTo(BigInteger.valueOf(Long.MAX_VALUE)) > 0,
        "the fixture must actually exceed the long domain — that is the whole defect");

    ValidationException rejected =
        assertThrows(
            ValidationException.class,
            () -> admit(0L, mems),
            "an ex-units aggregate no long can price must be refused as a VALIDATION failure;"
                + " before L-EXU Ratio.ceilingToLong raised a bare ArithmeticException, which"
                + " BlockValidator does not catch and NodeFollower does not catch at all");
    assertTrue(
        rejected.getMessage().contains("below min-fee"),
        "the refusal is the min-fee rule: " + rejected.getMessage());
  }

  @Test
  void theBlockPathDoesNotWedgeWhenTheExUnitsCapIsUnset() {
    // maxTxExUnits = 0 (unset) — requireExUnits is a no-op, so reordering it ahead of the min-fee
    // rule cannot save this path. Only the exact arithmetic can. This is the single-peer wedge: an
    // escaping ArithmeticException here is a block that is never persisted and re-throws on every
    // re-fetch.
    ConwayBlockBody.BlockTransaction blockTx = blockTx(0L, maxedMems());

    assertThrows(
        ValidationException.class,
        () -> validator(0, 0).applyBlockTransaction(blockTx),
        "the followed-block path must refuse it as a validation failure, never escape with an"
            + " ArithmeticException — the single-peer follow halt");
  }

  @Test
  void theBlockPathCapsBeforeItPrices() {
    // One redeemer a single unit over mainnet's maxTxExUnitsMem: the declared aggregate is a plain
    // ExUnitsTooBigUTxO, priceable in a long, and that is the rule the block path must reach FIRST
    // — the mempool already orders it this way (LED-1). Before the reorder the priced minimum
    // (199 381 + 807 681) refused it as "below min-fee" instead.
    ConwayBlockBody.BlockTransaction blockTx =
        blockTx(0L, List.of(BigInteger.valueOf(MAX_EXUNITS_MEM + 1)));

    ValidationException rejected =
        assertThrows(
            ValidationException.class,
            () -> validator(MAX_EXUNITS_MEM, MAX_EXUNITS_STEPS).applyBlockTransaction(blockTx),
            "the cap must bind before the fee term is priced");
    assertTrue(
        rejected.getMessage().contains("ExUnitsTooBigUTxO"),
        "the block path must report the cap, not a priced minimum: " + rejected.getMessage());
  }

  @Test
  void theBlockPathNeverPricesAnAggregateTheCapWouldRefuse() {
    // The wire-domain fixture: 18 × (2^63−1) mem overflows requireExUnits' own signed aggregate,
    // which is itself a ValidationException. Either way the refusal must come from the ex-units
    // rule — the min-fee rule must never be handed this aggregate.
    ConwayBlockBody.BlockTransaction blockTx = blockTx(0L, maxedMems());

    ValidationException rejected =
        assertThrows(
            ValidationException.class,
            () -> validator(MAX_EXUNITS_MEM, MAX_EXUNITS_STEPS).applyBlockTransaction(blockTx));
    assertTrue(
        rejected.getMessage().contains("execution units"),
        "the refusal must come from the ex-units rule: " + rejected.getMessage());
    assertFalse(
        rejected.getMessage().contains("below min-fee"),
        "the fee rule must never have priced it: " + rejected.getMessage());
  }

  // ---- (−) the negative minimum ----------------------------------------------------------------

  @Test
  void aNearOverflowScriptFeeMustNotWrapTheMinimumNegative() {
    List<BigInteger> mems = nearOverflowMems();
    BigInteger scriptFee = pricedExactly(mems);

    assertTrue(
        scriptFee.compareTo(BigInteger.valueOf(Long.MAX_VALUE)) <= 0,
        "the fixture prices INSIDE the long domain — ceilingToLong does not throw here");
    assertTrue(
        scriptFee.add(BigInteger.valueOf(sizeFee())).compareTo(BigInteger.valueOf(Long.MAX_VALUE))
            > 0,
        "…but the four-term sum leaves it: that is what used to wrap negative");

    ValidationException rejected =
        assertThrows(
            ValidationException.class,
            () -> admit(0L, mems),
            "a transaction paying ZERO against a ~9.2e18 lovelace minimum must be refused; the"
                + " long sum wrapped negative, so `tx.fee() < minFee` was false and admission"
                + " accepted it");
    assertTrue(
        rejected.getMessage().contains("below min-fee"),
        "the refusal is the min-fee rule: " + rejected.getMessage());
    assertFalse(
        rejected.getMessage().contains("below min-fee -"),
        "a NEGATIVE minimum in the reject text would mean the wrap is still there: "
            + rejected.getMessage());
  }

  // ---- (+) nothing in range moves ---------------------------------------------------------------

  @Test
  void aCanonicalScriptTransactionIsStillAdmitted() {
    // A perfectly ordinary Plutus transaction, inside both the cap and the long domain, paying
    // exactly size terms + ceiling(mem·priceMem + steps·priceSteps). Tightening the arithmetic
    // must not cost it one lovelace (#156).
    long mem = 2_000_000L;
    long steps = 500_000_000L;
    long fee = sizeFee() + canonicalScriptFee(mem, steps);

    assertDoesNotThrow(
        () ->
            validator(MAX_EXUNITS_MEM, MAX_EXUNITS_STEPS)
                .requireFeeAndSize(
                    tx(fee), witnessSet(List.of(BigInteger.valueOf(mem)), steps), SIZE),
        "the canonical script transaction must still be admitted");
  }

  @Test
  void oneLovelaceShortIsStillRejected() {
    long mem = 2_000_000L;
    long steps = 500_000_000L;
    long fee = sizeFee() + canonicalScriptFee(mem, steps) - 1;

    assertThrows(
        ValidationException.class,
        () ->
            validator(MAX_EXUNITS_MEM, MAX_EXUNITS_STEPS)
                .requireFeeAndSize(
                    tx(fee), witnessSet(List.of(BigInteger.valueOf(mem)), steps), SIZE),
        "exactness must not have loosened the rule either");
  }

  @Test
  void aCanonicalBlockTransactionStillValidates() {
    // The reorder moves a rule on the followed-block path, so the no-false-reject side is
    // load-bearing: an ordinary, balanced, redeemer-free transaction must still be followed.
    long fee = sizeFee();
    ConwayBlockBody.BlockTransaction blockTx = blockTx(tx(fee), witnessSet(List.of(), 0L));

    assertDoesNotThrow(
        () -> validator(MAX_EXUNITS_MEM, MAX_EXUNITS_STEPS).applyBlockTransaction(blockTx),
        "a canonical block transaction must still validate after the reorder");
  }

  @Test
  void theOrdinaryMinimumIsBitForBitUnchanged() {
    // The non-script overloads are the ones every existing caller uses; they must be identical.
    ProtocolParams pp = pparams(MAX_EXUNITS_MEM, MAX_EXUNITS_STEPS);
    assertEquals(SIZE * MIN_FEE_A + MIN_FEE_B, pp.minFee(SIZE), "linear term only");
    assertEquals(SIZE * MIN_FEE_A + MIN_FEE_B, pp.minFee(SIZE, 0), "no reference scripts");
    assertEquals(
        SIZE * MIN_FEE_A + MIN_FEE_B,
        pp.minFee(SIZE, 0, BigInteger.ZERO, BigInteger.ZERO),
        "no execution units");
  }

  // ---- harness ----------------------------------------------------------------------------------

  /** The block-transaction size both the fee and {@code maxTxSize} are charged against. */
  private static final long SIZE = 1_000;

  private static long sizeFee() {
    return SIZE * MIN_FEE_A + MIN_FEE_B;
  }

  private static long canonicalScriptFee(long mem, long steps) {
    return ceiling(
            Ratio.ofLong(mem).multiply(PRICE_MEM).add(Ratio.ofLong(steps).multiply(PRICE_STEPS)))
        .longValueExact();
  }

  /** {@link #REDEEMERS} redeemers each declaring the largest wire-legal {@code mem}. */
  private static List<BigInteger> maxedMems() {
    List<BigInteger> mems = new ArrayList<>();
    for (int i = 0; i < REDEEMERS; i++) {
      mems.add(BigInteger.valueOf(Long.MAX_VALUE));
    }
    return mems;
  }

  /**
   * The largest total mem whose priced value still fits a {@code long}, split over {@link
   * #REDEEMERS} wire-legal redeemers. Derived rather than pinned so a price change cannot leave a
   * stale constant that no longer straddles the boundary.
   */
  private static List<BigInteger> nearOverflowMems() {
    BigInteger total =
        BigInteger.valueOf(Long.MAX_VALUE)
            .multiply(BigInteger.valueOf(10_000))
            .divide(BigInteger.valueOf(577));
    BigInteger per = total.divide(BigInteger.valueOf(REDEEMERS));
    List<BigInteger> mems = new ArrayList<>();
    for (int i = 0; i < REDEEMERS - 1; i++) {
      mems.add(per);
    }
    mems.add(total.subtract(per.multiply(BigInteger.valueOf(REDEEMERS - 1))));
    for (BigInteger m : mems) {
      assertTrue(
          m.compareTo(BigInteger.valueOf(Long.MAX_VALUE)) <= 0,
          "each redeemer must stay inside the wire domain");
    }
    return mems;
  }

  /** {@code ceiling(Σmem · priceMem)} as the unbounded rational the ledger computes. */
  private static BigInteger pricedExactly(List<BigInteger> mems) {
    BigInteger total = BigInteger.ZERO;
    for (BigInteger m : mems) {
      total = total.add(m);
    }
    return ceiling(new Ratio(total, BigInteger.ONE).multiply(PRICE_MEM));
  }

  private static BigInteger ceiling(Ratio r) {
    BigInteger[] qr = r.numerator().divideAndRemainder(r.denominator());
    return qr[1].signum() > 0 ? qr[0].add(BigInteger.ONE) : qr[0];
  }

  /** Drive the admission overload — the one with no cap ahead of it to mask the arithmetic. */
  private static void admit(long fee, List<BigInteger> mems) {
    validator(MAX_EXUNITS_MEM, MAX_EXUNITS_STEPS)
        .requireFeeAndSize(tx(fee), witnessSet(mems, 0L), SIZE);
  }

  private static LedgerValidator validator(long maxExUnitsMem, long maxExUnitsSteps) {
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(SPENT, UtxoEntry.ofCoin(FUNDED));
    return new LedgerValidator(utxo, pparams(maxExUnitsMem, maxExUnitsSteps));
  }

  /** Balanced: the single input funds the single output plus the declared fee. */
  private static Transaction tx(long fee) {
    return new Transaction(
        Blake2b.hash256(new byte[] {1}), List.of(SPENT), List.of(output(FUNDED - fee)), fee);
  }

  private static ConwayBlockBody.BlockTransaction blockTx(long fee, List<BigInteger> mems) {
    return blockTx(tx(fee), witnessSet(mems, 0L));
  }

  private static ConwayBlockBody.BlockTransaction blockTx(Transaction tx, WitnessSet ws) {
    // size() = 1 (3-element array header) + |body| + |wits| + 1 (the null auxiliary slot). The
    // exact bytes are immaterial here — only that the charged size is the one sizeFee() assumes.
    byte[] wits = new byte[10];
    byte[] body = new byte[(int) SIZE - 1 - wits.length - 1];
    ConwayBlockBody.BlockTransaction blockTx =
        new ConwayBlockBody.BlockTransaction(tx, body, ws, wits, null, /* valid= */ true);
    assertEquals(SIZE, blockTx.size(), "the fixture must be charged the size sizeFee() assumes");
    return blockTx;
  }

  private static ProtocolParams pparams(long maxExUnitsMem, long maxExUnitsSteps) {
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
        maxExUnitsMem,
        maxExUnitsSteps,
        0, // govActionDeposit
        null, // costModels
        PRICE_MEM,
        PRICE_STEPS);
  }

  /** One SPEND redeemer per declared mem, at distinct indices (nothing dedupes them away). */
  private static WitnessSet witnessSet(List<BigInteger> mems, long stepsEach) {
    List<WitnessSet.Redeemer> redeemers = new ArrayList<>();
    for (int i = 0; i < mems.size(); i++) {
      redeemers.add(
          new WitnessSet.Redeemer(
              WitnessSet.Redeemer.Tag.SPEND,
              i,
              null,
              null,
              mems.get(i).longValueExact(),
              stepsEach));
    }
    return new WitnessSet(
        List.of(), List.of(), List.of(), List.of(), List.of(), List.of(), List.of(), redeemers);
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
