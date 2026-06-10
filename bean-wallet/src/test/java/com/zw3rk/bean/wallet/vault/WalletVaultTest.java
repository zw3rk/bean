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
package com.zw3rk.bean.wallet.vault;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.wallet.core.HdWallet;
import com.zw3rk.bean.wallet.vault.WalletVault.Kind;
import com.zw3rk.bean.wallet.vault.WalletVault.StoredWallet;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class WalletVaultTest {

  private static final String MNEMONIC =
      "art forum devote street sure rather head chuckle guard poverty release quote oak craft"
          + " enemy";

  @Test
  void roundTripsMultipleWalletsWithTheRightPassphrase(@TempDir Path dir) throws Exception {
    Path vault = dir.resolve("wallet.bnv");
    List<StoredWallet> wallets =
        List.of(
            new StoredWallet("Main Wallet", Kind.MNEMONIC, MNEMONIC),
            new StoredWallet("Cold Key", Kind.PRIVATE_KEY, "ab".repeat(32)));

    WalletVault.save(vault, wallets, "correct horse".toCharArray());
    assertTrue(WalletVault.exists(vault));

    List<StoredWallet> loaded = WalletVault.load(vault, "correct horse".toCharArray());
    assertEquals(wallets, loaded);
  }

  @Test
  void wrongPassphraseFailsTheGcmTag(@TempDir Path dir) throws Exception {
    Path vault = dir.resolve("wallet.bnv");
    WalletVault.save(
        vault, List.of(new StoredWallet("W", Kind.MNEMONIC, MNEMONIC)), "right".toCharArray());

    assertThrows(
        GeneralSecurityException.class, () -> WalletVault.load(vault, "wrong".toCharArray()));
  }

  @Test
  void tamperedCiphertextIsRejected(@TempDir Path dir) throws Exception {
    Path vault = dir.resolve("wallet.bnv");
    WalletVault.save(
        vault, List.of(new StoredWallet("W", Kind.MNEMONIC, MNEMONIC)), "pass".toCharArray());

    byte[] blob = Files.readAllBytes(vault);
    blob[blob.length - 1] ^= 0x01; // flip a bit in the GCM tag
    Files.write(vault, blob);

    assertThrows(
        GeneralSecurityException.class, () -> WalletVault.load(vault, "pass".toCharArray()));
  }

  @Test
  void storedMnemonicReconstructsTheSameWallet() {
    StoredWallet sw = new StoredWallet("W", Kind.MNEMONIC, MNEMONIC);
    HdWallet fromVault = WalletVault.toHdWallet(sw);
    HdWallet direct = HdWallet.fromMnemonic(MNEMONIC);

    assertArrayEquals(
        direct.paymentKeyHash(0, 0, 0),
        fromVault.paymentKeyHash(0, 0, 0),
        "a wallet rebuilt from the vault must derive the same keys");
  }
}
