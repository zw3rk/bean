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

import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.Mempool;
import java.io.ByteArrayOutputStream;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;

/**
 * V11 of reports/ENV-SECURITY.md at admission (WS73). N2C admission decodes the aux slot with the
 * tip era's decoder version, as upstream decodes a GenTx with {@code eraProtVerLow} of its era
 * (cardano-ledger {@code a8202cd7f3} {@code Core/Era.hs:259-260}; consensus {@code 0ce94ef21}
 * {@code Shelley/Ledger/Mempool.hs:261-266}). An aux item no stock node decodes must never be
 * admitted, because bean relays the aux bytes verbatim and a peer whose decoder fails on a tx in
 * {@code MsgReplyTxs} shuts the whole connection down (ouroboros-network {@code 1.2.0.0}).
 */
final class Regression_d_env_aux_typed_at_admission {

  private static final HexFormat HEX = HexFormat.of();

  private static final String B =
      "a30081825820000000000000000000000000000000000000000000000000000000000000000100018002" + "00";
  private static final String W = "a0";

  private static byte[] tx(String aux) {
    ByteArrayOutputStream o = new ByteArrayOutputStream();
    for (String h : new String[] {"84", B, W, "f5", aux}) {
      byte[] b = HEX.parseHex(h);
      o.write(b, 0, b.length);
    }
    return o.toByteArray();
  }

  private static Mempool.Result admit(String aux, boolean dijkstraTip) {
    Mempool mempool = Mempool.witnessesValid(4 << 20);
    if (dijkstraTip) {
      mempool.setDijkstraTip(() -> true);
    }
    return mempool.admit(tx(aux), /* localOrigin= */ true);
  }

  private static void assertRefusedAsMalformed(Mempool.Result result, String what) {
    Mempool.Rejected rejected = assertInstanceOf(Mempool.Rejected.class, result, what);
    assertTrue(rejected.reason().startsWith("malformed transaction"), rejected.reason());
  }

  @Test
  void aUintInTheAuxSlotIsRefusedOnBothTips() {
    // decodeTxAuxDataByTokenType: "Failed to decode AlonzoTxAuxData" (Alonzo/TxAuxData.hs:313).
    assertRefusedAsMalformed(admit("00", false), "Conway tip");
    assertRefusedAsMalformed(admit("00", true), "Dijkstra tip");
  }

  @Test
  void aByteStringInTheAuxSlotIsRefusedOnBothTips() {
    assertRefusedAsMalformed(admit("4100", false), "Conway tip");
    assertRefusedAsMalformed(admit("4100", true), "Dijkstra tip");
  }

  @Test
  void anOversizedMetadatumIsRefusedAtDecode() {
    // decodeMetadatum: "bytes .size (0..64)" (Metadata.hs:166-170).
    assertRefusedAsMalformed(admit("a1015841" + "00".repeat(65), false), "Conway tip");
  }

  @Test
  void plutusV4InAuxDataIsRefusedOnAConwayTipAndDecodedOnADijkstraTip() {
    // guardPlutus PlutusV4 needs decoder version 12 (Language.hs:643-651); a Conway-era tx decodes
    // at version 9.
    String aux = "d90103a10581" + "4100";
    assertRefusedAsMalformed(admit(aux, false), "Conway tip");
    Mempool.Result dijkstra = admit(aux, true);
    assertTrue(
        !(dijkstra instanceof Mempool.Rejected r) || !r.reason().startsWith("malformed"),
        "a Dijkstra tip decodes it: " + dijkstra);
  }
}
