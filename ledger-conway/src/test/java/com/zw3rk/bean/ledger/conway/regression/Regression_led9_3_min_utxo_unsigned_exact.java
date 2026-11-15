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
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.ConwayApplyTxErr;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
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
 * LED9-3: the min-UTxO rule is unsigned and exact. {@code coinsPerUtxoByte} is a {@code
 * CoinPerByte} (an unsigned {@code Word64}), the product {@code (160 + size) * price} is compared
 * exactly, and the output coin is compared as an unsigned {@code Word64}.
 *
 * <p>bean skipped the rule when {@code coinsPerUtxoByte <= 0} (reading an unsigned price with bit
 * 63 set as "disabled"), multiplied in a signed {@code long} (wrapping the minimum negative, so
 * every output passed), and compared the output coin as a signed {@code long} (refusing an output
 * whose coin has bit 63 set even when it covers the minimum).
 */
final class Regression_led9_3_min_utxo_unsigned_exact {

  private static final Transaction.Input SPENT = input(0x01);

  // ---- the defect ---------------------------------------------------------------------------

  /** (−) A price with bit 63 set is a price, not a disabled rule: the output is too small. */
  @Test
  void aPriceWithBit63SetIsEnforced() {
    long price = Long.MIN_VALUE; // 2^63
    LedgerValidator validator = validator(price, 10_000_000L);
    ValidationException refused =
        assertThrows(
            ValidationException.class,
            () -> validator.applyTransaction(tx(10_000_000L), new WitnessSet(List.of())),
            "2^63 per byte prices a 160-byte overhead past any 10 ADA output");
    ConwayApplyTxErr.BabbageOutputTooSmall failure =
        assertInstanceOf(
            ConwayApplyTxErr.BabbageOutputTooSmall.class,
            refused.structuredError().orElse(null),
            refused.getMessage());
    assertEquals(1, failure.entries().size());
    // (160 + 0) * 2^63 needs 71 bits: past what a coin carries, reported as -1.
    assertEquals(-1L, failure.entries().get(0).minimumRequired());
    assertTrue(validator.contains(SPENT), "a refused transaction spends nothing");
  }

  /** (−) A product past {@code Long.MAX_VALUE} does not wrap negative: the output is too small. */
  @Test
  void anOverflowingProductIsComparedExactly() {
    long price = 1L << 56; // (160 + 0) * price = 11_529_215_046_068_469_760, fits u64, not i64
    BigInteger exact = BigInteger.valueOf(160).multiply(BigInteger.valueOf(price));
    LedgerValidator validator = validator(price, 10_000_000L);
    ValidationException refused =
        assertThrows(
            ValidationException.class,
            () -> validator.applyTransaction(tx(10_000_000L), new WitnessSet(List.of())),
            "the signed product wraps, the exact one does not");
    ConwayApplyTxErr.BabbageOutputTooSmall failure =
        assertInstanceOf(
            ConwayApplyTxErr.BabbageOutputTooSmall.class,
            refused.structuredError().orElse(null),
            refused.getMessage());
    assertEquals(1, failure.entries().size());
    assertEquals(exact.longValue(), failure.entries().get(0).minimumRequired());
  }

  /** (−) The exact minimum is what the rule charges: unit-check {@code minUtxoExact}. */
  @Test
  void minUtxoExactIsUnsignedAndExact() {
    assertEquals(
        BigInteger.valueOf(160).multiply(BigInteger.ONE.shiftLeft(63)),
        new ProtocolParams(0, 0, 0, 0, 0, Long.MIN_VALUE).minUtxoExact(0));
    assertEquals(
        BigInteger.valueOf(260).multiply(BigInteger.valueOf(4_310L)),
        new ProtocolParams(0, 0, 0, 0, 0, 4_310L).minUtxoExact(100));
    assertEquals(BigInteger.ZERO, new ProtocolParams(0, 0, 0, 0, 0, 0).minUtxoExact(100));
  }

  // ---- the valid neighbours -----------------------------------------------------------------

  /** (+) An output coin with bit 63 set covers a small minimum: compared unsigned, it passes. */
  @Test
  void anOutputCoinWithBit63SetCoversASmallMinimum() {
    LedgerValidator validator = validator(4_310L, -1L);
    assertDoesNotThrow(
        () -> validator.applyTransaction(tx(-1L), new WitnessSet(List.of())),
        "2^64 - 1 covers (160 + 0) * 4310");
    assertFalse(validator.contains(SPENT), "the funded output is admitted");
  }

  /** (+) A zero price still disables the rule. */
  @Test
  void aZeroPriceDisablesTheRule() {
    LedgerValidator validator = validator(0L, 1L);
    assertDoesNotThrow(
        () -> validator.applyTransaction(tx(1L), new WitnessSet(List.of())),
        "no price, no minimum");
  }

  // ---- fixtures --------------------------------------------------------------------------------

  private static LedgerValidator validator(long coinsPerUtxoByte, long funded) {
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(SPENT, UtxoEntry.ofCoin(funded));
    return new LedgerValidator(utxo, new ProtocolParams(0, 0, 0, 0, 0, coinsPerUtxoByte));
  }

  /** A balanced transaction paying everything to a Shelley enterprise address. */
  private static Transaction tx(long coin) {
    byte[] address = com.zw3rk.bean.testkit.TestAddresses.enterprise(0x55);
    address[0] = (byte) 0x60;
    return new Transaction(
        filled(32, 0x5A),
        List.of(SPENT),
        List.of(new Transaction.Output(address, Transaction.Value.ada(coin), 0)),
        0,
        0,
        0,
        Certificates.NONE,
        Transaction.Collateral.NONE,
        List.of(),
        Transaction.ValidityInterval.ALWAYS,
        MultiAsset.EMPTY,
        List.of(),
        -1,
        -1,
        List.of(),
        List.of(),
        List.of(),
        true,
        new Governance.TxGovernance(List.of(), Map.of()));
  }

  private static Transaction.Input input(int fill) {
    return new Transaction.Input(filled(32, fill), 0);
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }
}
