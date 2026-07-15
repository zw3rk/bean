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

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.wallet.core.BuildResult;
import com.zw3rk.bean.wallet.core.BuiltTransaction;
import com.zw3rk.bean.wallet.core.CoinSelector;
import com.zw3rk.bean.wallet.core.TransactionBuilder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Regression (WALLET-8 / F4): {@link CoinSelector#largestFirst} sized the fee with a per-input
 * constant (~42 bytes) far below the real per-input cost (input body + a ~100-byte vkey witness),
 * so with many small UTxOs it under-selected. {@link TransactionBuilder#build} then computed the
 * exact CBOR fee over that too-small input set and — because it never re-selected — returned a
 * spurious {@link BuildResult.InsufficientFunds} even though the wallet held far more than the
 * amount plus the real fee.
 *
 * <p>The fix iterates coin selection to a fixpoint against the exact fee (re-selecting with {@code
 * target = amount + fee} until the input set is stable) and raises the coin-selector per-input
 * estimate. The wallet's funds are then recognised: the outcome is no longer InsufficientFunds.
 */
final class Regression_build_reselects_for_exact_fee {

  private static final long A = TransactionBuilder.DEFAULT_MIN_FEE_A;
  private static final long B = TransactionBuilder.DEFAULT_MIN_FEE_B;

  private static byte[] addr(int b) {
    byte[] a = new byte[29];
    a[0] = 0x60; // enterprise, testnet network id
    Arrays.fill(a, 1, 29, (byte) b);
    return a;
  }

  private static byte[] txId(int b) {
    byte[] a = new byte[32];
    Arrays.fill(a, (byte) b);
    return a;
  }

  @Test
  void manySmallUtxosThatAreFundableAreNotRejectedAsInsufficient() {
    // 40 UTxOs of 0.25 ADA = 10 ADA total, sending 8 ADA. Covering 8 ADA needs ~33 inputs, whose
    // exact fee (~0.36 ADA of witnesses the old 42-byte/input estimate ignored) exceeds their
    // surplus — so the old build() reported InsufficientFunds. The 10-ADA wallet plainly covers 8
    // ADA + fee, so InsufficientFunds is WRONG. The re-select must recognise the funds.
    List<CoinSelector.Utxo> utxos = new ArrayList<>();
    for (int i = 0; i < 40; i++) {
      utxos.add(new CoinSelector.Utxo(txId(i), 0, 250_000L, addr(0x11)));
    }
    long total = utxos.stream().mapToLong(CoinSelector.Utxo::lovelace).sum();
    // The funds genuinely suffice: 10 ADA ≫ 8 ADA + any plausible fee for ~40 inputs (<0.5 ADA).
    assertTrue(total >= 8_000_000L + 500_000L, "precondition: the wallet is fundable");

    BuildResult result =
        TransactionBuilder.build(utxos, addr(0x22), 8_000_000L, addr(0x33), A, B, 0);

    // The core of the fix: the funds are recognised — no spurious InsufficientFunds. (For this
    // dust-boundary send from uniform small UTxOs the honest verdict is DustChange: a largest-first
    // minimal selection can only overshoot by <1 UTxO, so any change here is sub-min-UTxO. That is
    // correct guidance to the user — unlike the old lie that the funds did not exist.)
    assertFalse(
        result instanceof BuildResult.InsufficientFunds,
        "the wallet holds 10 ADA; an 8-ADA send must not be rejected as insufficient funds");
    assertInstanceOf(
        BuildResult.DustChange.class,
        result,
        "the honest verdict for a dust-boundary send is DustChange, not InsufficientFunds");
  }

  @Test
  void reselectFundsASendThatConsumesManyInputsAndLeavesHealthyChange() {
    // A wallet whose UTxOs are large enough that the marginal (last-selected) input leaves >1 ADA
    // change, so the fundable outcome is a real Built tx — exercising the same exact-fee sizing over
    // many inputs. This guards that the re-select does not over- or under-shoot a healthy send.
    List<CoinSelector.Utxo> utxos = new ArrayList<>();
    for (int i = 0; i < 12; i++) {
      utxos.add(new CoinSelector.Utxo(txId(i), 0, 3_000_000L, addr(0x11)));
    }
    BuildResult result =
        TransactionBuilder.build(utxos, addr(0x22), 7_000_000L, addr(0x33), A, B, 0);

    BuiltTransaction built = assertInstanceOf(BuildResult.Built.class, result).transaction();
    assertTrue(built.change() >= TransactionBuilder.MIN_UTXO_LOVELACE, "change is above min-UTxO");
    // Inputs cover amount + fee + change exactly (value conservation).
    assertTrue(built.totalInput() == 7_000_000L + built.fee() + built.change());
  }
}
