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
import java.io.IOException;
import java.nio.charset.StandardCharsets;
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
  void oversizedVaultIsRejectedBeforeDecrypt(@TempDir Path dir) throws Exception {
    Path vault = dir.resolve("wallet.bnv");
    WalletVault.save(
        vault, List.of(new StoredWallet("W", Kind.MNEMONIC, MNEMONIC)), "pass".toCharArray());

    // Grow the vault well beyond a tiny bound; load with that bound must refuse before reading it
    // all in / attempting to decrypt.
    Files.write(vault, new byte[8192]);
    IOException ex =
        assertThrows(IOException.class, () -> WalletVault.load(vault, "pass".toCharArray(), 1024));
    assertTrue(
        ex.getMessage().toLowerCase().contains("too large"),
        "must fail with a size-bound error, not a decrypt error: " + ex.getMessage());
  }

  @Test
  void withinBoundVaultStillLoads(@TempDir Path dir) throws Exception {
    Path vault = dir.resolve("wallet.bnv");
    List<StoredWallet> wallets = List.of(new StoredWallet("W", Kind.MNEMONIC, MNEMONIC));
    WalletVault.save(vault, wallets, "pass".toCharArray());

    assertEquals(wallets, WalletVault.load(vault, "pass".toCharArray(), 1 << 20));
  }

  @Test
  void encodeUtf8MatchesStringEncodingWithoutAnImmutableStringCopy() {
    // The passphrase must reach scrypt through a wipeable byte buffer, not `new String(char[])`.
    // Byte-for-byte equality with the old String-based encoding proves (a) the char[]->UTF-8 path
    // is the one in use and (b) the derived scrypt key is unchanged (identical scrypt input).
    for (String s : new String[] {"", "ascii pass", "héllo café", "日本語パス", "emoji 😀 tail"}) {
      byte[] viaWipeable = WalletVault.encodeUtf8(s.toCharArray());
      assertArrayEquals(s.getBytes(StandardCharsets.UTF_8), viaWipeable, s);
      assertEquals(
          s.getBytes(StandardCharsets.UTF_8).length,
          viaWipeable.length,
          "no trailing padding from an over-allocated buffer");
    }
  }

  @Test
  void wipeableStreamZerosItsBackingBufferOnWipe() {
    WalletVault.WipeableByteArrayOutputStream bos = new WalletVault.WipeableByteArrayOutputStream();
    bos.writeBytes("super secret mnemonic bytes".getBytes(StandardCharsets.UTF_8));

    bos.wipe();

    for (byte b : bos.internalBuffer()) {
      assertEquals(0, b, "the serializer buffer that held mnemonics must be zeroed");
    }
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
