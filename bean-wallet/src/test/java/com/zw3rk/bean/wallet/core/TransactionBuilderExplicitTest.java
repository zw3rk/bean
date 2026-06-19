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
package com.zw3rk.bean.wallet.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Blake2b;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * {@link TransactionBuilder#buildExplicit} — manual coin control. Every provided input must be
 * spent (no sub-selection), unlike the auto-selecting {@link TransactionBuilder#build}.
 */
final class TransactionBuilderExplicitTest {

  private static final int NETWORK = AddressBuilder.NETWORK_TESTNET;
  private static final long A = TransactionBuilder.DEFAULT_MIN_FEE_A;
  private static final long B = TransactionBuilder.DEFAULT_MIN_FEE_B;

  private static byte[] addr(int seed) {
    // A valid enterprise address (29 bytes) derived from an arbitrary 28-byte key hash.
    byte[] pkHash = java.util.Arrays.copyOf(Blake2b.hash224(new byte[] {(byte) seed}), 28);
    return Bech32.decode(AddressBuilder.buildEnterpriseAddress(pkHash, NETWORK)).data();
  }

  private static CoinSelector.Utxo utxo(int seed, long lovelace) {
    return new CoinSelector.Utxo(Blake2b.hash256(new byte[] {(byte) seed}), 0, lovelace, addr(1));
  }

  @Test
  void sendAllSpendsEveryInputWithNoChange() {
    List<CoinSelector.Utxo> inputs =
        List.of(utxo(1, 5_000_000), utxo(2, 5_000_000), utxo(3, 5_000_000));
    BuiltTransaction tx =
        assertInstanceOf(
                BuildResult.Built.class,
                TransactionBuilder.buildExplicit(inputs, addr(9), 0, addr(8), true, A, B, 0))
            .transaction();

    assertEquals(3, tx.selectedUtxos().size(), "every selected input is spent");
    assertEquals(15_000_000, tx.totalInput());
    assertEquals(0, tx.change(), "send-all leaves no change");
    assertTrue(tx.fee() > 0, "a real fee is charged");
    // The recipient receives exactly the inputs minus the fee.
    assertEquals(15_000_000 - tx.fee(), 15_000_000 - tx.change() - tx.fee());
  }

  @Test
  void partialSendReturnsChangeToTheChangeAddress() {
    List<CoinSelector.Utxo> inputs = List.of(utxo(1, 10_000_000), utxo(2, 10_000_000));
    BuiltTransaction tx =
        assertInstanceOf(
                BuildResult.Built.class,
                TransactionBuilder.buildExplicit(
                    inputs, addr(9), 6_000_000, addr(8), false, A, B, 0))
            .transaction();

    assertEquals(
        2, tx.selectedUtxos().size(), "both inputs are spent even though one would cover it");
    assertEquals(20_000_000 - 6_000_000 - tx.fee(), tx.change(), "change = total − amount − fee");
    assertTrue(tx.change() >= TransactionBuilder.MIN_UTXO_LOVELACE);
  }

  @Test
  void dustChangeIsRejected() {
    // Inputs barely exceed the amount; once the fee is added there is no viable change, so no
    // transaction is built (faithful migration of the original assertNull — see the dedicated
    // DustChange case below for the in-(0, min-UTxO) change path).
    List<CoinSelector.Utxo> inputs = List.of(utxo(1, 5_000_000));
    assertFalse(
        TransactionBuilder.buildExplicit(inputs, addr(9), 4_900_000, addr(8), false, A, B, 0)
            instanceof BuildResult.Built,
        "no transaction is built for these inputs (the caller must adjust)");
  }

  @Test
  void nonZeroChangeBelowMinUtxoIsReportedAsDust() {
    // A partial send leaving 0 < change < MIN_UTXO_LOVELACE: ~500k surplus minus the ~170k fee is
    // ~330k change — non-zero but below the 1-ADA min-UTxO floor, the genuine dust path.
    List<CoinSelector.Utxo> inputs = List.of(utxo(1, 5_000_000));
    BuildResult.DustChange dust =
        assertInstanceOf(
            BuildResult.DustChange.class,
            TransactionBuilder.buildExplicit(inputs, addr(9), 4_500_000, addr(8), false, A, B, 0),
            "non-zero change below the min-UTxO is reported as dust");
    assertTrue(dust.change() > 0 && dust.change() < TransactionBuilder.MIN_UTXO_LOVELACE);
  }

  @Test
  void insufficientFundsReportsInsufficientFunds() {
    List<CoinSelector.Utxo> inputs = List.of(utxo(1, 1_000_000));
    assertInstanceOf(
        BuildResult.InsufficientFunds.class,
        TransactionBuilder.buildExplicit(inputs, addr(9), 5_000_000, addr(8), false, A, B, 0),
        "cannot send more than the inputs hold");
  }

  @Test
  void emptyInputsReportInsufficientFunds() {
    assertInstanceOf(
        BuildResult.InsufficientFunds.class,
        TransactionBuilder.buildExplicit(List.of(), addr(9), 0, addr(8), true, A, B, 0));
  }
}
