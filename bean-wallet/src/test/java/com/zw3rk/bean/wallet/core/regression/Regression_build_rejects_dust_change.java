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

import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.wallet.core.BuildResult;
import com.zw3rk.bean.wallet.core.CoinSelector;
import com.zw3rk.bean.wallet.core.TransactionBuilder;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Regression (WALLET-7 / F3): the auto-selecting {@link TransactionBuilder#build} emitted a
 * sub-min-UTxO dust change output while its sibling {@link TransactionBuilder#buildExplicit}
 * rejected it. A change output below the 1-ADA min-UTxO floor is rejected on-chain, so the wallet
 * built transactions the network would refuse.
 *
 * <p>The fix applies the same dust check in {@code build}: a change in {@code (0, MIN_UTXO)}
 * returns {@link BuildResult.DustChange}, matching {@code buildExplicit}.
 */
final class Regression_build_rejects_dust_change {

  private static final long A = TransactionBuilder.DEFAULT_MIN_FEE_A;
  private static final long B = TransactionBuilder.DEFAULT_MIN_FEE_B;

  /** A 29-byte enterprise (key-hash) testnet address filled with {@code b}. */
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
  void changeBelowMinUtxoIsReportedAsDustNotEmitted() {
    // A single 5-ADA UTxO, sending 4.5 ADA: ~0.5 ADA surplus minus the ~0.17 ADA fee leaves ~0.33
    // ADA change — non-zero but below the 1-ADA min-UTxO floor: dust.
    CoinSelector.Utxo utxo = new CoinSelector.Utxo(txId(0x11), 0, 5_000_000L, addr(0x11));
    BuildResult result =
        TransactionBuilder.build(List.of(utxo), addr(0x22), 4_500_000L, addr(0x33), A, B, 0);

    BuildResult.DustChange dust =
        assertInstanceOf(
            BuildResult.DustChange.class,
            result,
            "build must reject a change in (0, min-UTxO) as dust, like buildExplicit");
    assertTrue(dust.change() > 0 && dust.change() < TransactionBuilder.MIN_UTXO_LOVELACE);
  }

  @Test
  void amplyFundedSendStillBuildsWithHealthyChange() {
    // Control: a send that leaves change well above the floor still builds (the dust check must not
    // reject a legitimate change).
    CoinSelector.Utxo utxo = new CoinSelector.Utxo(txId(0x11), 0, 10_000_000L, addr(0x11));
    BuildResult result =
        TransactionBuilder.build(List.of(utxo), addr(0x22), 5_000_000L, addr(0x33), A, B, 0);
    BuildResult.Built built = assertInstanceOf(BuildResult.Built.class, result);
    assertTrue(built.transaction().change() >= TransactionBuilder.MIN_UTXO_LOVELACE);
  }
}
