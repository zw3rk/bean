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
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;

final class TxCborEncoderTest {

  private static final HexFormat HEX = HexFormat.of();

  @Test
  void encodeSimpleTxBody() {
    List<TxCborEncoder.TxInput> inputs = new ArrayList<>();
    inputs.add(new TxCborEncoder.TxInput(Blake2b.hash256(new byte[]{1}), 0));

    byte[] addr = {0x60, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0};

    byte[] body = TxCborEncoder.encodeTxBody(
        inputs, addr, 1_000_000L, addr, 500_000L, 200_000L, 0);

    assertNotNull(body);
    assertTrue(body.length > 0);

    CborReader r = new CborReader(MemorySegment.ofArray(body));
    long entries = r.readMapHeader();
    assertTrue(entries >= 3, "body should have at least 3 map entries");

    System.out.println("TxBody: " + body.length + " bytes");
    System.out.println("   fee estimate: " + (44 * body.length + 155381));
  }

  @Test
  void fullTransactionRoundTrip() {
    HdWallet wallet = HdWallet.fromMnemonic(Bip39.generate());
    byte[] pkHash = wallet.paymentKeyHash(0, 0, 0);
    String addr = AddressBuilder.buildEnterpriseAddress(pkHash, AddressBuilder.NETWORK_TESTNET);

    List<TxCborEncoder.TxInput> inputs = new ArrayList<>();
    inputs.add(new TxCborEncoder.TxInput(Blake2b.hash256(new byte[]{1}), 0));

    var decoded = Bech32.decode(addr);
    byte[] addrBytes = decoded.data();

    byte[] body = TxCborEncoder.encodeTxBody(
        inputs, addrBytes, 1_000_000L, addrBytes, 500_000L, 200_000L, 0);

    byte[] txId = Blake2b.hash256(body);
    byte[] vkey = wallet.paymentPublicKey(0, 0, 0);
    byte[] sig = com.zw3rk.bean.crypto.Ed25519.sign(
        wallet.paymentSigningKey(0, 0, 0), txId);

    List<TxCborEncoder.VkeyWitness> witnesses = new ArrayList<>();
    witnesses.add(new TxCborEncoder.VkeyWitness(vkey, sig));

    byte[] witnessSet = TxCborEncoder.encodeWitnessSet(witnesses);
    byte[] fullTx = TxCborEncoder.encodeFullTx(body, witnessSet, true);

    assertNotNull(fullTx);
    assertTrue(fullTx.length > body.length);

    System.out.println("FullTx: " + fullTx.length + " bytes");
    System.out.println("  TxId: " + HEX.formatHex(txId));
  }
}
