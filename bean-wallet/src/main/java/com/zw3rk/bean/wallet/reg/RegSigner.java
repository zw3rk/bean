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
package com.zw3rk.bean.wallet.reg;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.wallet.core.TxCborEncoder;
import com.zw3rk.bean.wallet.core.TxCborEncoder.VkeyWitness;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;

/**
 * Signs a transaction body with <b>raw ed25519 secret keys</b> (cardano-cli {@code *.skey} files),
 * as opposed to {@link com.zw3rk.bean.wallet.core.Signer} which signs with HD-derived wallet
 * keys. A pool registration is witnessed by keys that are not part of an HD tree — the funding
 * payment key, the pool cold key, and each owner's stake key — so it needs this explicit-key path.
 *
 * <p>Each witness is {@code [vkey, signature]} where the signature is Ed25519 over the txid ({@code
 * Blake2b-256(body)}); the public key is derived from the secret key (BouncyCastle), so no separate
 * {@code *.vkey} file is required. Witnesses are de-duplicated by public key — the canonical
 * witness set carries one entry per distinct signer even if a key appears twice.
 */
public final class RegSigner {

  private static final HexFormat HEX = HexFormat.of();

  private RegSigner() {}

  /** The transaction id of a body: {@code Blake2b-256} of the body CBOR. */
  public static byte[] txId(byte[] bodyCbor) {
    return Blake2b.hash256(bodyCbor);
  }

  /** The de-duplicated vkey witnesses over {@code bodyCbor} for the given secret keys. */
  public static List<VkeyWitness> witnesses(byte[] bodyCbor, List<byte[]> secretKeys) {
    byte[] txId = txId(bodyCbor);
    List<VkeyWitness> witnesses = new ArrayList<>();
    Set<String> seen = new HashSet<>();
    for (byte[] sk : secretKeys) {
      byte[] vkey = Ed25519.derivePublicKey(sk);
      if (!seen.add(HEX.formatHex(vkey))) {
        continue; // one witness per distinct signer
      }
      byte[] sig = Ed25519.sign(sk, txId);
      witnesses.add(new VkeyWitness(vkey, sig));
    }
    return witnesses;
  }

  /**
   * Sign {@code bodyCbor} with {@code secretKeys} and assemble the full Conway-form transaction
   * {@code [body, witness_set, is_valid=true, auxiliary_data=null]}. On a Dijkstra tip the node
   * reshapes this to the 3-element form at mempool admission (the body — hence the txid — is
   * unchanged), so this is the correct shape to submit over N2C on the Leios testnet.
   */
  public static byte[] signTx(byte[] bodyCbor, List<byte[]> secretKeys) {
    byte[] witnessSet = TxCborEncoder.encodeWitnessSet(witnesses(bodyCbor, secretKeys));
    return TxCborEncoder.encodeFullTx(bodyCbor, witnessSet, true);
  }
}
