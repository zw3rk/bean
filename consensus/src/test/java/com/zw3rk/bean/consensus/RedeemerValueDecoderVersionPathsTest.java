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
package com.zw3rk.bean.consensus;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.leios.LeiosEbTx;
import com.zw3rk.bean.ledger.conway.RawTx;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * CBD T2-B: the redeemer map value {@code [data, ex_units]} spelled as an indefinite-length array
 * is valid from decoder version 12 (Dijkstra) ({@code DecCBOR.hs:289-302}). The forge pack and the
 * Leios endorser-block closure fold read a transaction that the mempool or the endorser block
 * admitted at 12, so they must not judge it at the Conway version. Hand-built bytes; the definite
 * twin must still pack and decode.
 */
final class RedeemerValueDecoderVersionPathsTest {

  // An enterprise address: a reward-account header (e0) is not an output address, and its unused
  // header bit fails the decode of an output (F4, as upstream's decodeAddrStateLenientT).
  private static final String ADDR = "581d60" + "11".repeat(28);
  private static final String BODY =
      "a3 00 81 82 5820" + "ab".repeat(32) + " 00 01 81 a2 00 " + ADDR + " 01 01 02 00";
  private static final String INDEF_WITNESS = "a1 05 a1 82 00 00 9f 00 82 01 02 ff";
  private static final String DEFINITE_WITNESS = "a1 05 a1 82 00 00 82 00 82 01 02";

  private static byte[] hex(String... parts) {
    return HexFormat.of().parseHex(String.join("", parts).replace(" ", ""));
  }

  @Test
  void theForgePackKeepsADijkstraTransactionWithTheIndefiniteTupleAndItsDefiniteTwin() {
    RawTx indef = new RawTx(hex(BODY), hex(INDEF_WITNESS), null, true);
    RawTx definite = new RawTx(hex(BODY), hex(DEFINITE_WITNESS), null, true);
    BlockPacker.Packed<RawTx> packed =
        BlockPacker.packRaw(List.of(indef, definite), new BlockPacker.Limits(1_000_000, 10, 10));
    assertEquals(2, packed.selected().size());
    assertEquals(2, packed.exUnitsMem(), "1 + 1 declared by the two redeemers");
    assertEquals(4, packed.exUnitsSteps());
  }

  @Test
  void theEndorserBlockClosureFoldDecodesTheIndefiniteTupleAndItsDefiniteTwin() {
    for (String ws : new String[] {INDEF_WITNESS, DEFINITE_WITNESS}) {
      LeiosEbTx.Info info = LeiosEbTx.inspect(hex("84 ", BODY, " ", ws, " f5 f6"));
      assertEquals(1, info.inputs());
      assertTrue(info.valid());
    }
  }
}
