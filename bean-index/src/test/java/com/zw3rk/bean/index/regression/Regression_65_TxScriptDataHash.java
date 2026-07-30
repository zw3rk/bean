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
package com.zw3rk.bean.index.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.index.Fixtures;
import com.zw3rk.bean.index.Match;
import com.zw3rk.bean.index.http.scan.ScanStubs;
import com.zw3rk.bean.index.http.scan.ScanTestProjection;
import com.zw3rk.bean.index.http.scan.ScanTxApi;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.function.Function;
import org.junit.jupiter.api.Test;

/**
 * Regression for task #65 (cardanoscan transaction {@code scriptDataHash}). The script-integrity
 * hash (tx_body key 11) was null-stubbed because it is not modelled on the decoded {@link
 * Transaction}. It is now re-parsed from the body CBOR via {@link ConwayTx#scriptDataHash} and
 * served as hex by {@link ScanTxApi}. This pins: (1) the focused key-11 scan extracts the hash (and
 * returns {@code null} when the body declares none); (2) the reshaper serves it as hex, not the old
 * {@code null} stub; (3) the stub registry no longer lists the field as null.
 */
final class Regression_65_TxScriptDataHash {

  private static final Function<Transaction.Input, Optional<Match>> NO_RESOLVE =
      in -> Optional.empty();

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    java.util.Arrays.fill(a, (byte) b);
    return a;
  }

  private static Transaction tx() {
    return Fixtures.tx(
        0x10,
        List.of(Fixtures.input(0xA1, 0)),
        List.of(Fixtures.adaOut(Fixtures.baseAddress(0x06, 0x07), 6_000_000L)));
  }

  @Test
  void scriptDataHashReparsedFromBodyAndServed() {
    byte[] hash = filled(32, 0x5D);
    byte[] body =
        new CborWriter()
            .writeMapHeader(3)
            .writeUInt(0) // inputs
            .writeArrayHeader(0)
            .writeUInt(2) // fee
            .writeUInt(1000)
            .writeUInt(11) // script_data_hash
            .writeBytes(hash)
            .toByteArray();

    byte[] extracted = ConwayTx.scriptDataHash(body);
    assertEquals("5d".repeat(32), java.util.HexFormat.of().formatHex(extracted));

    String json =
        ScanTxApi.transaction(
            ScanTestProjection.of(tx(), true, new WitnessSet(List.of()), extracted),
            "cc".repeat(32),
            10,
            500,
            0,
            OptionalLong.of(4),
            null,
            input -> NO_RESOLVE.apply(new Transaction.Input(input.txId(), input.index())));
    assertTrue(json.contains("\"scriptDataHash\":\"" + "5d".repeat(32) + "\""), json);
  }

  @Test
  void bodyWithoutKey11YieldsNullHash() {
    byte[] body =
        new CborWriter()
            .writeMapHeader(2)
            .writeUInt(0)
            .writeArrayHeader(0)
            .writeUInt(2)
            .writeUInt(1000)
            .toByteArray();
    assertNull(ConwayTx.scriptDataHash(body));

    String json =
        ScanTxApi.transaction(
            ScanTestProjection.of(tx(), true),
            "cc".repeat(32),
            10,
            500,
            0,
            OptionalLong.of(4),
            null,
            input -> NO_RESOLVE.apply(new Transaction.Input(input.txId(), input.index())));
    assertTrue(json.contains("\"scriptDataHash\":null"), json);
  }

  @Test
  void stubRegistryNoLongerListsScriptDataHash() {
    assertFalse(
        ScanStubs.notesJson().contains("transaction.scriptDataHash"),
        "scriptDataHash is served now; it must not be listed as a null stub");
  }
}
