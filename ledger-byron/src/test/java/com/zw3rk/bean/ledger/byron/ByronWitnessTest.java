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
package com.zw3rk.bean.ledger.byron;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.InputStream;
import java.util.Base64;
import org.junit.jupiter.api.Test;

/**
 * Byron transaction-witness verification (genesis-sync M8.5) on a real <b>mainnet</b> Byron tx: the
 * input witness's Ed25519 signature over {@code signTag ‖ CBOR(magic) ‖ CBOR(Hash txId)} verifies,
 * and a tampered signature / wrong magic is rejected. The signature scheme is cracked + confirmed
 * at scale by {@code MainnetByronWitnessIT} (every witness in the Byron era). The address-binding
 * derivation is cross-checked against the independent {@link ByronGenesisUtxo} redeem-address path.
 */
final class ByronWitnessTest {

  private static final long MAINNET_MAGIC = 764_824_073;

  private static byte[] resource(String name) throws IOException {
    try (InputStream in = ByronWitnessTest.class.getResourceAsStream("/byron/" + name)) {
      if (in == null) {
        throw new IllegalStateException("fixture not found: " + name);
      }
      return in.readAllBytes();
    }
  }

  @Test
  void verifiesTheWitnessOfARealMainnetByronTx() throws IOException {
    ByronTx tx = ByronTx.decodeBlockTxs(resource("mainnet-byron-block-1tx.cbor")).get(0);
    assertTrue(tx.witnesses().size() >= 1, "the tx carries at least one input witness");
    for (ByronWitness w : tx.witnesses()) {
      assertTrue(
          w.verifySignature(tx.txId(), MAINNET_MAGIC),
          "the real mainnet witness signature must verify");
    }
  }

  @Test
  void rejectsATamperedSignatureAndAWrongMagic() throws IOException {
    ByronTx tx = ByronTx.decodeBlockTxs(resource("mainnet-byron-block-1tx.cbor")).get(0);
    ByronWitness w = tx.witnesses().get(0);

    // Flip a byte of the signature → must fail.
    byte[] badSig = w.sig().clone();
    badSig[0] ^= 0x01;
    ByronWitness tampered = new ByronWitness(w.redeem(), w.key(), badSig);
    assertFalse(tampered.verifySignature(tx.txId(), MAINNET_MAGIC), "a tampered signature fails");

    // The magic is part of the signed message, so the wrong network rejects the (valid) signature.
    assertFalse(w.verifySignature(tx.txId(), 42), "a wrong protocol magic fails");
  }

  @Test
  void redeemWitnessAddressRootMatchesTheGenesisRedeemAddress() {
    // A redeem witness's derived address root (empty attrs) must equal the redeem address root that
    // ByronGenesisUtxo derives for the same key — two independent code paths, same Byron address.
    byte[] redeemKey =
        Base64.getUrlDecoder().decode("-0BJDi-gauylk4LptQTgjMeo7kY9lTCbZv12vwOSTZk=");
    ByronWitness w = new ByronWitness(true, redeemKey, new byte[64]);
    byte[] derivedRoot = w.derivedAddressRoot(new byte[] {(byte) 0xa0}); // empty attribute map
    ByronAddress genesisAddress = ByronAddress.decode(ByronGenesisUtxo.redeemAddress(redeemKey));
    assertArrayEquals(
        genesisAddress.root(), derivedRoot, "witness binding must match the genesis address root");
  }

  @Test
  void aVkWitnessKeyDerivesADifferentRootThanRedeem() {
    // The AddrType (0 vs 2) and spending-data tag differ, so the same key bytes hash to a different
    // address root for a VK vs a redeem witness — guarding against type confusion in binding.
    byte[] key = new byte[64];
    for (int i = 0; i < key.length; i++) {
      key[i] = (byte) i;
    }
    byte[] vkRoot =
        new ByronWitness(false, key, new byte[64]).derivedAddressRoot(new byte[] {(byte) 0xa0});
    byte[] redeemRoot =
        new ByronWitness(true, java.util.Arrays.copyOf(key, 32), new byte[64])
            .derivedAddressRoot(new byte[] {(byte) 0xa0});
    assertFalse(java.util.Arrays.equals(vkRoot, redeemRoot), "VK and redeem roots must differ");
  }
}
