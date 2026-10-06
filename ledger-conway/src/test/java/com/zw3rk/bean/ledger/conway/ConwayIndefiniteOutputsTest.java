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

import static com.zw3rk.bean.ledger.conway.IndefHex.h32;
import static com.zw3rk.bean.ledger.conway.IndefHex.hex;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

/**
 * CBD T2-B, outputs: the {@code datum_option} record and the legacy array output, either spelling.
 *
 * <p>{@code datum_option = [0, hash32 // 1, data]} is {@code Summands "Datum"} below decoder
 * version 12 and {@code decodeRecordSum "Datum"} from it ({@code
 * libs/cardano-ledger-core/src/Cardano/Ledger/Plutus/Data.hs:303-319}, {@code a8202cd7f3}); both
 * read the array with {@code decodeListLikeT}, so the indefinite spelling is accepted at every
 * version. The legacy array output reads its optional datum hash after {@code decodeBreakOr}
 * ({@code eras/babbage/impl/src/Cardano/Ledger/Babbage/TxOut.hs:546-583}). Mirrors dataset samples
 * {@code conway:datum_option/valid/00001-f8b33a6fe0b66645} and {@code
 * conway:transaction_output/valid} (hand-built bytes).
 */
class ConwayIndefiniteOutputsTest {

  private static final String ADDR = "581d" + "e0" + "11".repeat(28);
  private static final String COIN = "1a000f4240";
  private static final String HASH = h32("22");

  private static Transaction.Output decode(String output) {
    Transaction tx = ConwayTx.decodeBody(hex(IndefHex.body(0, "80", "81" + output, "")));
    assertEquals(1, tx.outputs().size());
    return tx.outputs().get(0);
  }

  private static String mapOutput(String datum) {
    return "a3 00" + ADDR + "01" + COIN + "02" + datum;
  }

  @Test
  void indefiniteHashDatumOptionIsAccepted() {
    Transaction.Output o = decode(mapOutput("9f 00 " + HASH + " ff"));
    assertNotNull(o.datum());
    assertArrayEquals(hex(HASH.substring(4)), o.datum().hash());
    assertNull(o.datum().inline());
  }

  @Test
  void indefiniteInlineDatumOptionIsAccepted() {
    Transaction.Output o = decode(mapOutput("9f 01 d81841 00 ff"));
    assertNotNull(o.datum());
    assertArrayEquals(hex("00"), o.datum().inline());
  }

  @Test
  void definiteDatumOptionTwinsStillDecode() {
    assertArrayEquals(hex(HASH.substring(4)), decode(mapOutput("82 00 " + HASH)).datum().hash());
    assertArrayEquals(hex("00"), decode(mapOutput("82 01 d81841 00")).datum().inline());
  }

  @Test
  void indefiniteDatumOptionWithAnExcessTermIsRefused() {
    assertThrows(RuntimeException.class, () -> decode(mapOutput("9f 00 " + HASH + " 00 ff")));
  }

  @Test
  void indefiniteDatumOptionWithoutItsBreakIsRefused() {
    assertThrows(RuntimeException.class, () -> decode(mapOutput("9f 00 " + HASH)));
  }

  @Test
  void legacyIndefiniteOutputKeepsItsDatumHash() {
    Transaction.Output o = decode("9f " + ADDR + COIN + HASH + " ff");
    assertNotNull(o.datum(), "the datum hash must not be dropped");
    assertArrayEquals(hex(HASH.substring(4)), o.datum().hash());
  }

  @Test
  void legacyIndefiniteTwoElementOutputHasNoDatum() {
    assertNull(decode("9f " + ADDR + COIN + " ff").datum());
  }

  @Test
  void legacyDefiniteOutputsStillDecode() {
    assertArrayEquals(hex(HASH.substring(4)), decode("83 " + ADDR + COIN + HASH).datum().hash());
    assertNull(decode("82 " + ADDR + COIN).datum());
  }

  @Test
  void legacyIndefiniteOutputWithAnExcessTermIsRefused() {
    assertThrows(RuntimeException.class, () -> decode("9f " + ADDR + COIN + HASH + " 00 ff"));
  }
}
