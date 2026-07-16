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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.wallet.core.TxCborEncoder;
import com.zw3rk.bean.wallet.core.TxCborEncoder.Output;
import com.zw3rk.bean.wallet.core.TxCborEncoder.TxInput;
import com.zw3rk.bean.wallet.core.TxCborEncoder.VkeyWitness;
import java.lang.foreign.MemorySegment;
import java.util.List;
import org.junit.jupiter.api.Test;

class RegSignerTest {

  // Two distinct 32-byte ed25519 seeds (arbitrary but fixed).
  private static final byte[] SK_A = filled((byte) 0x11);
  private static final byte[] SK_B = filled((byte) 0x22);

  private static byte[] filled(byte b) {
    byte[] k = new byte[32];
    java.util.Arrays.fill(k, b);
    return k;
  }

  private static byte[] sampleBody() {
    byte[] cert =
        PoolRegistration.cert(
            new byte[28],
            new byte[32],
            0,
            170_000_000,
            1,
            1,
            new byte[29],
            List.of(new byte[28]),
            List.of(new PoolRegistration.Relay(3003, "x.zw3rkpool.com")),
            java.util.Optional.empty());
    TxInput in = new TxInput(new byte[32], 0);
    Output out = new Output(new byte[57], 9_000_000L);
    return TxCborEncoder.encodeCertTxBody(List.of(in), List.of(out), 500_000L, 0, List.of(cert));
  }

  @Test
  void certificate_tx_body_has_inputs_outputs_fee_and_certs() {
    byte[] body = sampleBody();
    CborReader r = new CborReader(MemorySegment.ofArray(body));
    assertEquals(4, r.readMapHeader(), "inputs, outputs, fee, certs (no ttl)");
    assertEquals(0, r.readUInt(), "key 0 = inputs");
    r.skipValue();
    assertEquals(1, r.readUInt(), "key 1 = outputs");
    r.skipValue();
    assertEquals(2, r.readUInt(), "key 2 = fee");
    assertEquals(500_000, r.readUInt());
    assertEquals(4, r.readUInt(), "key 4 = certificates");
    assertEquals(1, r.readArrayHeader(), "one certificate");
  }

  @Test
  void witnesses_verify_against_txid_and_are_deduplicated() {
    byte[] body = sampleBody();
    byte[] txId = Blake2b.hash256(body);

    // Duplicate SK_A to prove de-duplication: two entries collapse to one witness per distinct key.
    List<VkeyWitness> ws = RegSigner.witnesses(body, List.of(SK_A, SK_B, SK_A));
    assertEquals(2, ws.size(), "one witness per distinct signing key");

    for (VkeyWitness w : ws) {
      assertTrue(
          Ed25519.verify(w.vkey(), txId, w.signature()),
          "each witness signature must verify over the txid");
    }
  }

  @Test
  void signed_tx_is_conway_four_element_form() {
    byte[] body = sampleBody();
    byte[] tx = RegSigner.signTx(body, List.of(SK_A, SK_B));
    CborReader r = new CborReader(MemorySegment.ofArray(tx));
    assertEquals(4, r.readArrayHeader(), "[body, witnesses, is_valid, aux]");
  }
}
