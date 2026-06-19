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
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

/** Multi-account signing for coin control: each input is witnessed by its own account's key. */
final class SignerMultiAccountTest {

  private static final HexFormat HEX = HexFormat.of();
  private static final int NETWORK = AddressBuilder.NETWORK_TESTNET;

  private static byte[] enterpriseAddr(HdWallet w, int account) {
    byte[] pkHash = w.paymentKeyHash(account, HdWallet.ROLE_EXTERNAL, 0);
    return Bech32.decode(AddressBuilder.buildEnterpriseAddress(pkHash, NETWORK)).data();
  }

  private static CoinSelector.Utxo utxo(int seed, long lovelace, byte[] addr) {
    return new CoinSelector.Utxo(Blake2b.hash256(new byte[] {(byte) seed}), 0, lovelace, addr);
  }

  @Test
  void inputsFromTwoAccountsAreEachWitnessedByTheirOwnKey() {
    HdWallet wallet = HdWallet.fromMnemonic(com.zw3rk.bean.wallet.core.Bip39.generate());
    byte[] a0 = enterpriseAddr(wallet, 0);
    byte[] a1 = enterpriseAddr(wallet, 1);
    CoinSelector.Utxo u0 = utxo(1, 10_000_000, a0);
    CoinSelector.Utxo u1 = utxo(2, 10_000_000, a1);

    BuiltTransaction tx =
        assertInstanceOf(
                BuildResult.Built.class,
                TransactionBuilder.buildExplicit(
                    List.of(u0, u1),
                    a0,
                    5_000_000,
                    a0,
                    false,
                    TransactionBuilder.DEFAULT_MIN_FEE_A,
                    TransactionBuilder.DEFAULT_MIN_FEE_B,
                    0))
            .transaction();

    Map<String, Integer> accountByTxIn =
        Map.of(
            HEX.formatHex(u0.txId()) + "#0", 0,
            HEX.formatHex(u1.txId()) + "#0", 1);
    var witnesses = Signer.witnesses(tx, wallet, accountByTxIn, NETWORK);

    Set<String> vkeys =
        witnesses.stream().map(wit -> HEX.formatHex(wit.vkey())).collect(Collectors.toSet());
    String expect0 =
        HEX.formatHex(
            Ed25519.derivePublicKey(wallet.paymentSigningKey(0, HdWallet.ROLE_EXTERNAL, 0)));
    String expect1 =
        HEX.formatHex(
            Ed25519.derivePublicKey(wallet.paymentSigningKey(1, HdWallet.ROLE_EXTERNAL, 0)));

    assertEquals(2, witnesses.size(), "two distinct accounts → two witnesses");
    assertTrue(vkeys.contains(expect0), "account 0's input is witnessed by account 0's key");
    assertTrue(vkeys.contains(expect1), "account 1's input is witnessed by account 1's key");

    // Each signature verifies against the txid.
    byte[] txId = Blake2b.hash256(tx.bodyCbor());
    for (var wit : witnesses) {
      assertTrue(Ed25519.verify(wit.vkey(), txId, wit.signature()), "witness signature is valid");
    }
  }

  @Test
  void twoInputsFromTheSameAddressProduceOneWitness() {
    HdWallet wallet = HdWallet.fromMnemonic(com.zw3rk.bean.wallet.core.Bip39.generate());
    byte[] a0 = enterpriseAddr(wallet, 0);
    CoinSelector.Utxo u0 = utxo(1, 6_000_000, a0);
    CoinSelector.Utxo u1 = utxo(2, 6_000_000, a0); // same address, different output

    BuiltTransaction tx =
        assertInstanceOf(
                BuildResult.Built.class,
                TransactionBuilder.buildExplicit(
                    List.of(u0, u1),
                    a0,
                    0,
                    a0,
                    true,
                    TransactionBuilder.DEFAULT_MIN_FEE_A,
                    TransactionBuilder.DEFAULT_MIN_FEE_B,
                    0))
            .transaction();
    Map<String, Integer> accountByTxIn =
        Map.of(HEX.formatHex(u0.txId()) + "#0", 0, HEX.formatHex(u1.txId()) + "#0", 0);

    assertEquals(
        1, Signer.witnesses(tx, wallet, accountByTxIn, NETWORK).size(), "one witness per vkey");
  }
}
