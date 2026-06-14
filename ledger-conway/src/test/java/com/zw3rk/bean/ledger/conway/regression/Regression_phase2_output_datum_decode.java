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
package com.zw3rk.bean.ledger.conway.regression;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

/**
 * Regression (B1): a Conway TxOut's datum (key 2 = {@code datum_option}) must be decoded into the
 * resolved {@code UtxoEntry} — both the legacy/explicit datum {@code hash} ({@code [0, hash32]})
 * and the Babbage+ {@code inline} datum ({@code [1, #6.24(bytes .cbor plutus_data)]}, unwrapped to
 * the inner plutus_data). The live phase-2 differential's remaining "INVALID but is_valid=true"
 * divergences are context-inspecting V3 scripts reading the spent output's / outputs' datums, which
 * bean previously dropped. See lode/research/plutus/phase2-live-differential.md.
 */
final class Regression_phase2_output_datum_decode {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static byte[] enterpriseAddr() {
    byte[] addr = new byte[29];
    addr[0] = 0x71; // enterprise, script payment, testnet
    System.arraycopy(filled(28, 0x33), 0, addr, 1, 28);
    return addr;
  }

  @Test
  void decodesAnExplicitDatumHash() {
    byte[] hash = filled(32, 0xD0);
    // {0:addr, 1:coin, 2:[0, hash32]}
    byte[] txOut =
        new CborWriter()
            .writeMapHeader(3)
            .writeUInt(0)
            .writeBytes(enterpriseAddr())
            .writeUInt(1)
            .writeUInt(2_000_000)
            .writeUInt(2)
            .writeArrayHeader(2)
            .writeUInt(0)
            .writeBytes(hash)
            .toByteArray();

    UtxoEntry e = ConwayTx.decodeTxOutEntry(txOut);
    assertNotNull(e.datum(), "datum_option must be decoded");
    assertArrayEquals(hash, e.datum().hash());
    assertNull(e.datum().inline(), "a datum-hash output has no inline datum");
  }

  @Test
  void decodesAnInlineDatumUnwrapped() {
    byte[] plutusData = new byte[] {0x18, 0x2a}; // Plutus Data: integer 42
    // {0:addr, 1:coin, 2:[1, #6.24(bytes .cbor plutus_data)]}
    byte[] txOut =
        new CborWriter()
            .writeMapHeader(3)
            .writeUInt(0)
            .writeBytes(enterpriseAddr())
            .writeUInt(1)
            .writeUInt(2_000_000)
            .writeUInt(2)
            .writeArrayHeader(2)
            .writeUInt(1)
            .writeCborInCbor(plutusData) // #6.24(bytes .cbor plutus_data)
            .toByteArray();

    UtxoEntry e = ConwayTx.decodeTxOutEntry(txOut);
    assertNotNull(e.datum(), "inline datum_option must be decoded");
    assertArrayEquals(plutusData, e.datum().inline(), "inline datum unwrapped to the inner data");
    assertNull(e.datum().hash(), "an inline-datum output has no datum hash");
  }

  @Test
  void anOutputWithoutADatumHasNone() {
    byte[] txOut =
        new CborWriter()
            .writeMapHeader(2)
            .writeUInt(0)
            .writeBytes(enterpriseAddr())
            .writeUInt(1)
            .writeUInt(2_000_000)
            .toByteArray();
    assertNull(ConwayTx.decodeTxOutEntry(txOut).datum());
  }
}
