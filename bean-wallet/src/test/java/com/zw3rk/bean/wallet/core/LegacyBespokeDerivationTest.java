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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Ed25519;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;

/**
 * Recovery guard for the pre-WALLET-2 bespoke derivation ({@link DerivationScheme#LEGACY_BESPOKE}).
 *
 * <p>{@link LegacyBespokeDerivation} is a <em>verbatim</em> preservation of the shipped-but-wrong
 * scheme (git-diffable against the old {@code Bip32Ed25519}); a wallet already created by an older
 * bean build must keep deriving its old addresses so its funds are not orphaned. The pinned hash
 * below is therefore self-referential by design — its job is to fail loudly if a future refactor
 * ever changes legacy recovery. The important interop fact is proven separately: the legacy scheme
 * derives <em>different</em> addresses than the correct CIP-1852 scheme for the same mnemonic.
 */
final class LegacyBespokeDerivationTest {

  private static final HexFormat HEX = HexFormat.of();
  private static final String MNEMONIC =
      "art forum devote street sure rather head chuckle guard poverty release quote oak craft enemy";

  /** Frozen legacy m/1852'/1815'/0'/0/0 payment key hash for MNEMONIC (recovery regression). */
  private static final String LEGACY_PAYMENT_KEY_HASH =
      "8b9da5ef259e3c102a0c0af66eb62633af9a85ebe6961e8213924816";

  private static HdWallet legacy() {
    return HdWallet.fromMnemonic(MNEMONIC, "", DerivationScheme.LEGACY_BESPOKE);
  }

  @Test
  void legacyRecoveryIsStable() {
    assertArrayEquals(
        HEX.parseHex(LEGACY_PAYMENT_KEY_HASH),
        legacy().paymentKeyHash(0, HdWallet.ROLE_EXTERNAL, 0),
        "legacy recovery must reproduce the same key hash a pre-fix bean derived");
  }

  @Test
  void legacyAndCip1852DivergeForTheSameMnemonic() {
    byte[] legacyHash = legacy().paymentKeyHash(0, HdWallet.ROLE_EXTERNAL, 0);
    byte[] cip1852Hash = HdWallet.fromMnemonic(MNEMONIC).paymentKeyHash(0, HdWallet.ROLE_EXTERNAL, 0);
    assertFalse(
        java.util.Arrays.equals(legacyHash, cip1852Hash),
        "the two schemes MUST derive different addresses — that is why migration is needed");
  }

  @Test
  void schemeIsRecordedOnTheWallet() {
    assertEquals(DerivationScheme.LEGACY_BESPOKE, legacy().scheme());
    assertEquals(DerivationScheme.CIP1852, HdWallet.fromMnemonic(MNEMONIC).scheme());
  }

  @Test
  void rawPrivateKeyImportStaysLegacy() {
    HdWallet w = HdWallet.fromPrivateKey(new byte[32]);
    assertEquals(DerivationScheme.LEGACY_BESPOKE, w.scheme());
  }

  @Test
  void legacySignatureVerifiesUnderItsPublicKey() {
    HdWallet w = legacy();
    byte[] pub = w.paymentPublicKey(0, HdWallet.ROLE_EXTERNAL, 0);
    byte[] msg = "legacy".getBytes();
    byte[] sig = w.signPayment(0, HdWallet.ROLE_EXTERNAL, 0, msg);
    assertTrue(Ed25519.verify(pub, msg, sig));
  }
}
