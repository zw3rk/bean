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
package com.zw3rk.bean.wallet.core.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.wallet.core.BuildResult;
import com.zw3rk.bean.wallet.core.BuiltTransaction;
import com.zw3rk.bean.wallet.core.CoinSelector;
import com.zw3rk.bean.wallet.core.TransactionBuilder;
import com.zw3rk.bean.wallet.core.TxCborEncoder;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Regression: the transaction fee must be sized on the <b>full signed transaction</b> (body +
 * witness set + framing), not just the body.
 *
 * <p>The bug: {@code TransactionBuilder} computed {@code fee = minFeeB + body.length * minFeeA},
 * omitting the witness set (~104 bytes for a one-input tx) and the outer framing — underpaying by
 * ~4,700 lovelace. The wallet therefore built transactions the network rejected as {@code
 * FeeTooSmallUTxO}; they were admitted locally and even diffused to a relay, but never landed. The
 * fee must equal <em>exactly</em> {@code minFeeB + minFeeA * size} — no safety margin, which would
 * overpay every transaction.
 */
final class Regression_tx_fee_covers_full_signed_size {

  /** A 29-byte enterprise (key-hash) testnet address filled with {@code b}. */
  private static byte[] enterpriseAddr(int b) {
    byte[] a = new byte[29];
    a[0] = 0x60; // enterprise, testnet network id
    Arrays.fill(a, 1, 29, (byte) b);
    return a;
  }

  @Test
  void feeEqualsMinFeeOverTheFullSignedTransaction() {
    CoinSelector.Utxo utxo =
        new CoinSelector.Utxo(new byte[32], 0, 10_000_000L, enterpriseAddr(0x11));
    BuiltTransaction built =
        assertInstanceOf(
                BuildResult.Built.class,
                TransactionBuilder.build(
                    List.of(utxo),
                    enterpriseAddr(0x22), // recipient
                    5_000_000L,
                    enterpriseAddr(0x33), // change
                    TransactionBuilder.DEFAULT_MIN_FEE_A,
                    TransactionBuilder.DEFAULT_MIN_FEE_B,
                    1_000_000L),
                "the transaction builds")
            .transaction();

    // The exact min-fee size: the body + a one-vkey witness set (Signer emits one witness per
    // input — vkey 32B, signature 64B, both fixed-size), in the 3-element [body, wits, is_valid]
    // form the node charges the fee against (the trailing null-aux byte is excluded). This is the
    // exact minimum — no margin, no overpay.
    byte[] witnessSet =
        TxCborEncoder.encodeWitnessSet(
            List.of(new TxCborEncoder.VkeyWitness(new byte[32], new byte[64])));
    long minFeeSize = TxCborEncoder.minFeeSize(built.bodyCbor(), witnessSet);
    long expectedFee =
        TransactionBuilder.DEFAULT_MIN_FEE_B + minFeeSize * TransactionBuilder.DEFAULT_MIN_FEE_A;

    assertEquals(
        expectedFee, built.fee(), "fee is exactly minFeeB + minFeeA * min-fee tx size (no margin)");

    long bodyOnlyFee =
        TransactionBuilder.DEFAULT_MIN_FEE_B
            + built.bodyCbor().length * TransactionBuilder.DEFAULT_MIN_FEE_A;
    assertTrue(
        built.fee() > bodyOnlyFee,
        "fee accounts for the witness set, not only the body (the bug underpaid here)");
    // ...but it must NOT pay for the 4-element wire form's extra null-aux byte (that would
    // overpay).
    long fourElementFee =
        TransactionBuilder.DEFAULT_MIN_FEE_B
            + TxCborEncoder.encodeFullTx(built.bodyCbor(), witnessSet, true).length
                * TransactionBuilder.DEFAULT_MIN_FEE_A;
    assertTrue(built.fee() < fourElementFee, "fee does not overpay for the null-aux byte");
  }
}
