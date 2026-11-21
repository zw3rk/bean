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
package com.zw3rk.bean.network.protocols.era;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.testkit.HistoricalEraFixtures;
import com.zw3rk.bean.testkit.HistoricalEraFixtures.ChainTx;
import java.lang.foreign.MemorySegment;
import java.util.HexFormat;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * issue#1: {@link GenTxWire}, the GenTx/GenTxId wire model of every era, against upstream's golden
 * encodings and real chain transactions.
 */
final class Regression_issue1_gentx_wire_every_era {

  private static final HexFormat HEX = HexFormat.of();

  private static CborReader reader(byte[] b) {
    return new CborReader(MemorySegment.ofArray(b));
  }

  @Test
  @DisplayName("(+) every upstream GenTx and GenTxId round-trips: arm, payload, id bytes")
  void goldensRoundTrip() {
    for (int era = 0; era < 8; era++) {
      String name = HistoricalEraFixtures.ERAS.get(era);
      byte[] genTxId = HistoricalEraFixtures.golden("GenTxId_" + name);
      int[] arm = new int[1];
      byte[] hash = GenTxWire.readGenTxId(reader(genTxId), arm);
      assertEquals(era, GenTxWire.eraOf(arm[0]), name);
      CborWriter w = new CborWriter();
      GenTxWire.writeGenTxId(w, arm[0], hash);
      assertArrayEquals(genTxId, w.toByteArray(), name + ": GenTxId re-encodes byte-exact");

      GenTxWire.SourceTx tx =
          GenTxWire.readGenTx(reader(HistoricalEraFixtures.golden("GenTx_" + name)));
      assertEquals(era, tx.era(), name);
    }
  }

  @Test
  @DisplayName("(+) the Byron id is the hash of the Tx inside the ATxAux, as on chain")
  void byronIdIsTheChainTxid() {
    ChainTx byron = HistoricalEraFixtures.chainTx("byron-tx");
    byte[] payload =
        new CborWriter().writeArrayHeader(2).writeUInt(0).writeEncoded(byron.tx()).toByteArray();
    assertEquals(0, GenTxWire.requireByronPayload(payload));
    assertArrayEquals(byron.txId(), GenTxWire.byronPayloadId(payload));
  }

  @Test
  @DisplayName("(+) every real historical Shelley-family tx has its own era's shape")
  void realTxsHaveTheirEraShape() {
    for (ChainTx t : HistoricalEraFixtures.chainTxs()) {
      if (t.era() >= 1 && t.era() <= 5) {
        assertDoesNotThrow(() -> GenTxWire.requireHistoricalShape(t.era(), t.tx()), t.label());
      }
    }
  }

  @Test
  @DisplayName("(-) bytes that are not a tx of the named era are refused by the source-era check")
  void foreignShapesAreRefused() {
    // A Babbage payment under the Shelley arm: Shelley has no is_valid flag.
    byte[] babbage = HistoricalEraFixtures.chainTx("babbage-empty-collateral").tx();
    assertThrows(RuntimeException.class, () -> GenTxWire.requireHistoricalShape(1, babbage));
    // A Conway-only body key (19, voting procedures) under the Babbage arm.
    byte[] withKey19 =
        HEX.parseHex("84" + "a4" + "0080" + "0180" + "0200" + "13a0" + "a0" + "f5" + "f6");
    assertThrows(RuntimeException.class, () -> GenTxWire.requireHistoricalShape(5, withKey19));
    // A Shelley body without its required ttl (key 3).
    byte[] noTtl = HEX.parseHex("83" + "a3" + "0080" + "0180" + "0200" + "a0" + "f6");
    assertThrows(RuntimeException.class, () -> GenTxWire.requireHistoricalShape(1, noTtl));
    // A Plutus V2 witness (key 6) under the Alonzo arm.
    byte[] v2UnderAlonzo =
        HEX.parseHex("84" + "a3" + "0080" + "0180" + "0200" + "a10680" + "f5" + "f6");
    assertThrows(RuntimeException.class, () -> GenTxWire.requireHistoricalShape(4, v2UnderAlonzo));
    assertDoesNotThrow(() -> GenTxWire.requireHistoricalShape(5, v2UnderAlonzo), "Babbage has V2");
  }
}
