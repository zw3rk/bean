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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * End-to-end test: mnemonic → HD keys → addresses → transaction → signing → CBOR.
 * Tests the full wallet core pipeline without needing a running node.
 */
final class WalletE2ETest {

  private static final HexFormat HEX = HexFormat.of();
  private static final int NETWORK = AddressBuilder.NETWORK_TESTNET;

  @Test
  void mnemonicToAddresses() {
    String mnemonic = Bip39.generate();
    assertTrue(Bip39.validate(mnemonic));

    HdWallet wallet = HdWallet.fromMnemonic(mnemonic);
    assertNotNull(wallet);

    for (int i = 0; i < 5; i++) {
      byte[] pkHash = wallet.paymentKeyHash(0, 0, i);
      assertEquals(28, pkHash.length);

      String addr = AddressBuilder.buildEnterpriseAddress(pkHash, NETWORK);
      assertTrue(addr.startsWith("addr_test1"));
    }

    byte[] stakeHash = wallet.stakingKeyHash(0);
    assertEquals(28, stakeHash.length);

    String stakeAddr = AddressBuilder.buildStakeAddress(stakeHash, NETWORK);
    assertTrue(stakeAddr.startsWith("stake_test1"));
  }

  @Test
  void transactionRoundTrip() {
    String mnemonic = Bip39.generate();
    HdWallet wallet = HdWallet.fromMnemonic(mnemonic);

    byte[] pkHash = wallet.paymentKeyHash(0, 0, 0);
    String addr = AddressBuilder.buildEnterpriseAddress(pkHash, NETWORK);
    var decoded = Bech32.decode(addr);
    assertNotNull(decoded);

    // Build a self-payment
    List<TxCborEncoder.TxInput> inputs = new ArrayList<>();
    inputs.add(new TxCborEncoder.TxInput(Blake2b.hash256(new byte[]{42}), 0));

    byte[] body = TxCborEncoder.encodeTxBody(inputs,
        decoded.data(), 1_000_000L, decoded.data(), 500_000L, 200_000L, 0);

    assertNotNull(body);
    assertTrue(body.length > 0);

    // Sign (BIP32-Ed25519 extended signing under the derived payment key)
    byte[] txId = Blake2b.hash256(body);
    byte[] vkey = wallet.paymentPublicKey(0, 0, 0);
    byte[] sig = wallet.signPayment(0, 0, 0, txId);

    assertEquals(64, sig.length);
    assertTrue(Ed25519.verify(vkey, txId, sig));

    List<TxCborEncoder.VkeyWitness> witnesses = new ArrayList<>();
    witnesses.add(new TxCborEncoder.VkeyWitness(vkey, sig));
    byte[] witnessSet = TxCborEncoder.encodeWitnessSet(witnesses);
    byte[] fullTx = TxCborEncoder.encodeFullTx(body, witnessSet, true);

    assertTrue(fullTx.length > body.length);

    System.out.println("Transaction: " + fullTx.length + " bytes");
    System.out.println("  TxId: " + HEX.formatHex(txId));
  }

  @Test
  void certificateConstruction() {
    String mnemonic = Bip39.generate();
    HdWallet wallet = HdWallet.fromMnemonic(mnemonic);

    byte[] stakeHash = wallet.stakingKeyHash(0);
    byte[] poolHash = Blake2b.hash224(new byte[32]);

    byte[] regCert = CertificateBuilder.buildStakeRegistration(stakeHash);
    assertNotNull(regCert);

    byte[] delCert = CertificateBuilder.buildStakeDelegation(stakeHash, poolHash);
    assertNotNull(delCert);

    byte[] certArray = CertificateBuilder.encodeCertificateArray(regCert, delCert);
    CborReader r = new CborReader(MemorySegment.ofArray(certArray));
    assertEquals(2, r.readArrayHeader());

    System.out.println("Stake registration cert: " + HEX.formatHex(regCert));
    System.out.println("Stake delegation cert: " + HEX.formatHex(delCert));
  }

  @Test
  void seedDerivation() {
    String mnemonic = Bip39.generate();
    byte[] seed1 = Bip39.toSeed(mnemonic, "");
    byte[] seed2 = Bip39.toSeed(mnemonic, "");
    assertEquals(64, seed1.length);
    assertTrue(HEX.formatHex(seed1).equals(HEX.formatHex(seed2)), "seed must be deterministic");
  }

  @Test
  void bech32RoundTrip() {
    String mnemonic = Bip39.generate();
    HdWallet wallet = HdWallet.fromMnemonic(mnemonic);
    byte[] pkHash = wallet.paymentKeyHash(0, 0, 0);

    String addr = AddressBuilder.buildEnterpriseAddress(pkHash, NETWORK);
    var decoded = Bech32.decode(addr);
    assertNotNull(decoded);
    assertEquals("addr_test", decoded.hrp());
    assertEquals(29, decoded.data().length);
    assertEquals(0x60, decoded.data()[0] & 0xFF); // type 6 + network 0
  }

  @Test
  void hdDeterminism() {
    String mnemonic = Bip39.generate();
    HdWallet w1 = HdWallet.fromMnemonic(mnemonic);
    HdWallet w2 = HdWallet.fromMnemonic(mnemonic);

    byte[] pk1 = w1.paymentKeyHash(0, 0, 0);
    byte[] pk2 = w2.paymentKeyHash(0, 0, 0);
    assertEquals(HEX.formatHex(pk1), HEX.formatHex(pk2));
  }
}
