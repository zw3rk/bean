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
   * Sign a built transaction.
   *
   * @param built the unsigned transaction
   * @param wallet the HD wallet for key derivation
   * @param account the HD account
   * @return the full signed transaction CBOR bytes
   */
  public static byte[] sign(BuiltTransaction built, HdWallet wallet, int account) {
    // Compute txid
    byte[] txId = Blake2b.hash256(built.bodyCbor());

    // Sign each input
    List<TxCborEncoder.VkeyWitness> witnesses = new ArrayList<>();
    for (int i = 0; i < built.inputs().size(); i++) {
      byte[] signingKey = wallet.paymentSigningKey(account, HdWallet.ROLE_EXTERNAL, i);
      byte[] vkey = Ed25519.derivePublicKey(signingKey);
      byte[] signature = Ed25519.sign(signingKey, txId);
      witnesses.add(new TxCborEncoder.VkeyWitness(vkey, signature));
    }

    // Encode witness set
    byte[] witnessSet = TxCborEncoder.encodeWitnessSet(witnesses);

    // Assemble full transaction
    return TxCborEncoder.encodeFullTx(built.bodyCbor(), witnessSet, true);
  }

  /**
   * Compute the transaction id (txid) — Blake2b-256 of the transaction body CBOR.
   */
  public static byte[] txId(byte[] bodyCbor) {
    return Blake2b.hash256(bodyCbor);
  }
}
