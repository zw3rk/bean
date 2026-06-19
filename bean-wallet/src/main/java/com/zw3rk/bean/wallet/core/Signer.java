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

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Transaction signing: computes the txid, signs with payment keys, and assembles the witness set +
 * full transaction.
 */
public final class Signer {

  private static final HexFormat HEX = HexFormat.of();

  private Signer() {}

  /**
   * Sign a built transaction. For each input, finds the correct derivation path from the UTxO
   * address bytes (falling back to sequential index if the address is unavailable).
   */
  public static byte[] sign(BuiltTransaction built, HdWallet wallet, int account, int network) {
    byte[] txId = Blake2b.hash256(built.bodyCbor());

    List<TxCborEncoder.VkeyWitness> witnesses = new ArrayList<>();
    for (int i = 0; i < built.selectedUtxos().size(); i++) {
      CoinSelector.Utxo utxo = built.selectedUtxos().get(i);
      HdWallet.DerivationPath path = new HdWallet.DerivationPath(HdWallet.ROLE_EXTERNAL, i);
      if (utxo.address() != null) {
        path = wallet.findPaymentAddressPath(utxo.address(), account, network, 200).orElse(path);
      }
      int role = path.role();
      int index = path.index();
      byte[] signingKey = wallet.paymentSigningKey(account, role, index);
      byte[] vkey = Ed25519.derivePublicKey(signingKey);
      byte[] signature = Ed25519.sign(signingKey, txId);
      witnesses.add(new TxCborEncoder.VkeyWitness(vkey, signature));
    }

    byte[] witnessSet = TxCborEncoder.encodeWitnessSet(witnesses);
    return TxCborEncoder.encodeFullTx(built.bodyCbor(), witnessSet, true);
  }

  /**
   * Sign a built transaction whose inputs may belong to DIFFERENT accounts (coin control). Each
   * input's owning account is looked up from {@code accountByTxIn} (keyed by {@code "txidHex#ix"},
   * defaulting to account 0); its derivation path is then resolved from the UTxO address within
   * that account, exactly as the single-account signer does. Witnesses are de-duplicated by vkey,
   * so two inputs sharing an address produce one witness (the canonical witness set).
   */
  public static byte[] sign(
      BuiltTransaction built, HdWallet wallet, Map<String, Integer> accountByTxIn, int network) {
    byte[] witnessSet =
        TxCborEncoder.encodeWitnessSet(witnesses(built, wallet, accountByTxIn, network));
    return TxCborEncoder.encodeFullTx(built.bodyCbor(), witnessSet, true);
  }

  /** The de-duplicated vkey witnesses for a multi-account spend (extracted for testability). */
  static List<TxCborEncoder.VkeyWitness> witnesses(
      BuiltTransaction built, HdWallet wallet, Map<String, Integer> accountByTxIn, int network) {
    byte[] txId = Blake2b.hash256(built.bodyCbor());
    List<TxCborEncoder.VkeyWitness> witnesses = new ArrayList<>();
    Set<String> seen = new HashSet<>(); // one witness per distinct vkey
    for (CoinSelector.Utxo utxo : built.selectedUtxos()) {
      String key = HEX.formatHex(utxo.txId()) + "#" + utxo.index();
      int account = accountByTxIn.getOrDefault(key, 0);
      HdWallet.DerivationPath path = new HdWallet.DerivationPath(HdWallet.ROLE_EXTERNAL, 0);
      if (utxo.address() != null) {
        path = wallet.findPaymentAddressPath(utxo.address(), account, network, 200).orElse(path);
      }
      int role = path.role();
      int index = path.index();
      byte[] signingKey = wallet.paymentSigningKey(account, role, index);
      byte[] vkey = Ed25519.derivePublicKey(signingKey);
      if (!seen.add(HEX.formatHex(vkey))) {
        continue;
      }
      byte[] signature = Ed25519.sign(signingKey, txId);
      witnesses.add(new TxCborEncoder.VkeyWitness(vkey, signature));
    }
    return witnesses;
  }

  public static byte[] txId(byte[] bodyCbor) {
    return Blake2b.hash256(bodyCbor);
  }
}
