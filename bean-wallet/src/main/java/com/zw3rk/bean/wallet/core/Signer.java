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
import java.util.List;

/**
 * Transaction signing: computes the txid, signs with payment keys, and assembles the
 * witness set + full transaction.
 */
public final class Signer {

  private Signer() {}

  /**
   * Sign a built transaction.  For each input, finds the correct derivation
   * path from the UTxO address bytes (falling back to sequential index if
   * the address is unavailable).
   */
  public static byte[] sign(BuiltTransaction built, HdWallet wallet, int account, int network) {
    byte[] txId = Blake2b.hash256(built.bodyCbor());

    List<TxCborEncoder.VkeyWitness> witnesses = new ArrayList<>();
    for (int i = 0; i < built.selectedUtxos().size(); i++) {
      CoinSelector.Utxo utxo = built.selectedUtxos().get(i);
      int[] path = {HdWallet.ROLE_EXTERNAL, i};
      if (utxo.address() != null) {
        path = wallet.findPaymentAddressPath(utxo.address(), account, network, 200);
      }
      int role = path[0] >= 0 ? path[0] : HdWallet.ROLE_EXTERNAL;
      int index = path[1] >= 0 ? path[1] : i;
      byte[] signingKey = wallet.paymentSigningKey(account, role, index);
      byte[] vkey = Ed25519.derivePublicKey(signingKey);
      byte[] signature = Ed25519.sign(signingKey, txId);
      witnesses.add(new TxCborEncoder.VkeyWitness(vkey, signature));
    }

    byte[] witnessSet = TxCborEncoder.encodeWitnessSet(witnesses);
    return TxCborEncoder.encodeFullTx(built.bodyCbor(), witnessSet, true);
  }

  public static byte[] txId(byte[] bodyCbor) {
    return Blake2b.hash256(bodyCbor);
  }
}
