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

import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.bodyWithOutput;
import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.bstr;
import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.cat;
import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.hex;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.ADDR;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.assertBounded;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.bodyPair;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.h;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

/**
 * The legacy output {@code [addr, value, datum_hash]} is read by {@code oldTxOut}: 2 or 3 terms,
 * definite or indefinite, the third a 32-byte {@code DataHash} ({@code Babbage/TxOut.hs:559-582} at
 * {@code a8202cd7f3}, {@code :568} at {@code d93c6546}); "Wrong number of terms" and "Excess terms"
 * fail the decode. An inline datum must be {@code #6.24}: the transaction-part walk refuses it
 * already ({@code TxPartGrammar.datumOption}, {@code Plutus/Data.hs:220-223}), so the typed reader
 * needs no second check. Stored outputs are read without the check (ruling R4). Hand-built; mirrors
 * {@code conway:transaction_output/invalid-zap-1/00075-6c8d630f616ef166} and {@code
 * 00003-3a25e230b54bbb90}.
 */
final class LegacyOutputDatumHashBoundTest {

  private static final String W = "conway:transaction_output/invalid-zap-1/00075-6c8d630f616ef166";

  private static byte[] legacy(String head, byte[] datum, String tail) {
    return cat(hex(head), bstr(ADDR), hex("1903e8"), datum, hex(tail));
  }

  @Test
  void aDatumHashOfTheWrongSizeIsRefused() {
    for (int n : new int[] {0, 14, 31, 33}) {
      assertBounded(
          bodyPair(
              "legacy output datum hash of " + n,
              W,
              bodyWithOutput(legacy("83", h(32), "")),
              bodyWithOutput(legacy("83", h(n), ""))));
    }
    assertBounded(
        bodyPair(
            "indefinite legacy output datum hash of 7",
            "conway:transaction_output/invalid-zap-1/00003-3a25e230b54bbb90",
            bodyWithOutput(legacy("9f", h(32), "ff")),
            bodyWithOutput(legacy("9f", h(7), "ff"))));
  }

  @Test
  void aLegacyOutputHasTwoOrThreeTerms() {
    assertBounded(
        bodyPair(
            "definite legacy output with a 4th term",
            "Wrong number of terms in TxOut",
            bodyWithOutput(legacy("83", h(32), "")),
            bodyWithOutput(legacy("84", h(32), "00"))));
    assertBounded(
        bodyPair(
            "indefinite legacy output with a 4th term",
            "Excess terms in TxOut",
            bodyWithOutput(legacy("9f", h(32), "ff")),
            bodyWithOutput(legacy("9f", h(32), "00ff"))));
    assertBounded(
        bodyPair(
            "legacy output of one term",
            "Wrong number of terms in TxOut",
            bodyWithOutput(cat(hex("82"), bstr(ADDR), hex("1903e8"))),
            bodyWithOutput(cat(hex("81"), bstr(ADDR)))));
  }

  @Test
  void aValidLegacyOutputKeepsItsDatumHash() {
    byte[] datum = new byte[32];
    java.util.Arrays.fill(datum, (byte) 0x1c);
    for (String head : new String[] {"83", "9f"}) {
      byte[] body = bodyWithOutput(legacy(head, h(32), head.equals("9f") ? "ff" : ""));
      Transaction.Output o = ConwayTx.decodeBody(body, false).outputs().get(0);
      assertNotNull(o.datum(), head);
      assertArrayEquals(datum, o.datum().hash(), head);
    }
  }

  @Test
  void beforeConwayTheSameRuleHolds() {
    byte[] bad = bodyWithOutput(legacy("83", h(14), ""));
    assertThrows(TxFieldRefused.class, () -> ConwayTx.decodeBody(bad, true));
    assertDoesNotThrow(() -> ConwayTx.decodeBody(bodyWithOutput(legacy("83", h(32), "")), true));
  }

  /** Stored data at rest is read without throwing (ruling R4): the value is read as stored. */
  @Test
  void aStoredOutputIsReadWithoutTheCheck() {
    for (byte[] stored :
        new byte[][] {
          legacy("83", h(14), ""), legacy("9f", h(7), "ff"), legacy("84", h(32), "00"),
        }) {
      UtxoEntry entry = assertDoesNotThrow(() -> ConwayTx.decodeTxOutEntry(stored));
      assertEquals(1000L, entry.coin());
    }
    assertNotNull(ConwayTx.decodeTxOutEntry(legacy("83", h(32), "")).datum());
  }
}
