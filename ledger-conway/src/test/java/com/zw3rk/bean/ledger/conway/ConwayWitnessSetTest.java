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
package com.zw3rk.bean.ledger.conway;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.cbor.CborWriter;
import org.junit.jupiter.api.Test;

/**
 * Regression: the transaction_witness_set map keys must follow Conway (0=vkey, 1=native,
 * 2=bootstrap, 3=plutus_v1, 4=plutus_data, 5=redeemer, 6=plutus_v2, 7=plutus_v3). The decoder
 * previously used Babbage-minus-bootstrap numbering (4=redeemer), so it read a tx's plutus_data
 * (key 4) as redeemers and threw on the {@code TAG 121} Plutus constructor — failing every block
 * with a Plutus transaction and dropping its UTxOs.
 */
final class ConwayWitnessSetTest {

  /** A Plutus Data constructor 0 with no fields: {@code #6.121([])}. */
  private static byte[] constr0() {
    return new CborWriter().writeTag(121).writeArrayHeader(0).toByteArray();
  }

  @Test
  void decodesPlutusDataAtKey4AndConwayMapRedeemersAtKey5() {
    byte[] witness =
        new CborWriter()
            .writeMapHeader(3)
            .writeUInt(0) // vkey witnesses
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(new byte[32])
            .writeBytes(new byte[64])
            .writeUInt(4) // plutus_data (NOT redeemers)
            .writeArrayHeader(1)
            .writeEncoded(constr0())
            .writeUInt(5) // redeemers — Conway map form { [tag, index] => [data, ex_units] }
            .writeMapHeader(1)
            .writeArrayHeader(2)
            .writeUInt(0) // tag = spend
            .writeUInt(0) // index
            .writeArrayHeader(2)
            .writeEncoded(constr0()) // data
            .writeArrayHeader(2)
            .writeUInt(1_000_000) // ex_units mem
            .writeUInt(500_000_000) // ex_units steps
            .toByteArray();

    WitnessSet ws = ConwayTx.decodeWitnessSet(witness);

    assertEquals(1, ws.vkeyWitnesses().size());
    assertEquals(1, ws.plutusDatums().size(), "key 4 is plutus_data, not redeemers");
    assertEquals(1, ws.redeemers().size(), "key 5 is redeemers (Conway map form)");
    assertEquals(WitnessSet.Redeemer.Tag.SPEND, ws.redeemers().get(0).tag());
  }

  @Test
  void decodesLegacyArrayFormRedeemers() {
    byte[] witness =
        new CborWriter()
            .writeMapHeader(1)
            .writeUInt(5) // redeemers — legacy array form [ [tag, index, data, ex_units] ]
            .writeArrayHeader(1)
            .writeArrayHeader(4)
            .writeUInt(1) // tag = mint
            .writeUInt(2) // index
            .writeEncoded(constr0()) // data
            .writeArrayHeader(2)
            .writeUInt(10) // ex_units mem
            .writeUInt(20) // ex_units steps
            .toByteArray();

    WitnessSet ws = ConwayTx.decodeWitnessSet(witness);

    assertEquals(1, ws.redeemers().size());
    assertEquals(WitnessSet.Redeemer.Tag.MINT, ws.redeemers().get(0).tag());
    assertEquals(2, ws.redeemers().get(0).index());
  }
}
