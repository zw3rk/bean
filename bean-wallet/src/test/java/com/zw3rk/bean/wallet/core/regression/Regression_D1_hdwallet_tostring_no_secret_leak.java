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
import static org.junit.jupiter.api.Assertions.assertFalse;

import com.zw3rk.bean.wallet.core.HdWallet;
import com.zw3rk.bean.wallet.state.WalletAction;
import com.zw3rk.bean.wallet.state.WalletState;
import java.util.HexFormat;
import java.util.Locale;
import org.junit.jupiter.api.Test;

/**
 * Regression for D1 (KEY-01 / DEEP WALLET-1): {@link HdWallet#toString()} used to render the root
 * <em>private</em> key as hex ({@code "HdWallet[root=" + hex(rootKey.key()) + "]"}), so a stray
 * {@code log.debug(wallet)} — or the generated {@code toString} of any record embedding an {@code
 * HdWallet} ({@link WalletState.WalletInfo}, {@link WalletAction.AddWallet}) — leaked the seed to
 * logs. The fix redacts to a stable non-secret id derived from the root <em>public</em> key.
 *
 * <p>This test scans every secret-bearing {@code toString()} for the known secret bytes and fails on
 * any match (either hex case), and asserts the id is stable across calls.
 */
final class Regression_D1_hdwallet_tostring_no_secret_leak {

  /** A wallet whose root private key is exactly {@code secret} (fromPrivateKey uses it directly). */
  private static byte[] knownSecret() {
    byte[] secret = new byte[32];
    for (int i = 0; i < secret.length; i++) {
      secret[i] = (byte) (0xA0 + i);
    }
    return secret;
  }

  private static void assertNoSecret(String rendered, byte[] secret) {
    String lower = HexFormat.of().formatHex(secret);
    String upper = lower.toUpperCase(Locale.ROOT);
    assertFalse(
        rendered.toLowerCase(Locale.ROOT).contains(lower),
        "toString leaked the root private key: " + rendered);
    assertFalse(rendered.contains(upper), "toString leaked the root private key: " + rendered);
  }

  @Test
  void toStringDoesNotLeakRootPrivateKey() {
    byte[] secret = knownSecret();
    HdWallet wallet = HdWallet.fromPrivateKey(secret);

    assertNoSecret(wallet.toString(), secret);
    // Records that embed HdWallet: their generated toString delegates to HdWallet.toString().
    assertNoSecret(new WalletState.WalletInfo("w", wallet).toString(), secret);
    assertNoSecret(new WalletAction.AddWallet("w", wallet).toString(), secret);
  }

  @Test
  void toStringIsStableAndNonSecret() {
    HdWallet wallet = HdWallet.fromPrivateKey(knownSecret());
    // A redacted id must be deterministic for a given key (so logs stay correlatable).
    assertEquals(wallet.toString(), wallet.toString());
    // Distinct keys must render distinct ids (the id still identifies the wallet).
    byte[] other = knownSecret();
    other[0] ^= 0x01;
    HdWallet another = HdWallet.fromPrivateKey(other);
    assertFalse(wallet.toString().equals(another.toString()), "distinct keys must render distinctly");
  }
}
