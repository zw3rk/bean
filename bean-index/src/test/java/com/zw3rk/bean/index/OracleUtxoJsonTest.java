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
package com.zw3rk.bean.index;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.AssetId;
import java.math.BigInteger;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** The oracle soak: parse a node's query-utxo JSON, then diff it against the index (rules 4/8). */
final class OracleUtxoJsonTest {

  private static final HexFormat HEX = HexFormat.of();

  @Test
  void parsesCardanoCliUtxoJson() {
    String tx = HEX.formatHex(Fixtures.txId(0x10));
    String policy = HEX.formatHex(Fixtures.hash28(0x0A));
    String json =
        "{\""
            + tx
            + "#0\":{\"address\":\"addr_test1xyz\",\"value\":{\"lovelace\":1000000}},\""
            + tx
            + "#1\":{\"address\":\"addr_test1abc\",\"value\":{\"lovelace\":2000000,\""
            + policy
            + "\":{\"42\":7}}}}";

    Map<OutputRef, OracleCrossCheck.OracleUtxo> map = OracleUtxoJson.parse(json);
    assertEquals(2, map.size());
    assertEquals(1_000_000L, map.get(new OutputRef(Fixtures.txId(0x10), 0)).coin());
    OracleCrossCheck.OracleUtxo u1 = map.get(new OutputRef(Fixtures.txId(0x10), 1));
    assertEquals(2_000_000L, u1.coin());
    assertEquals(
        BigInteger.valueOf(7),
        u1.assets().quantities().get(new AssetId(Fixtures.hash28(0x0A), HEX.parseHex("42"))));
  }

  @Test
  void cleanWhenIndexMatchesOracle() {
    byte[] addr = Fixtures.baseAddress(1, 2);
    InMemoryIndex idx = new InMemoryIndex();
    idx.apply(
        new IngestBlock(
            Fixtures.point(100, 0xA1),
            1,
            List.of(
                Fixtures.btx(
                    Fixtures.tx(0x10, List.of(), List.of(Fixtures.adaOut(addr, 1_000_000L)))))));
    String tx = HEX.formatHex(Fixtures.txId(0x10));
    Map<OutputRef, OracleCrossCheck.OracleUtxo> oracle =
        OracleUtxoJson.parse("{\"" + tx + "#0\":{\"value\":{\"lovelace\":1000000}}}");
    assertTrue(OracleCrossCheck.compareUtxo(idx, oracle).isClean());
  }

  @Test
  void detectsMissingExtraAndMismatch() {
    byte[] addr = Fixtures.baseAddress(1, 2);
    InMemoryIndex idx = new InMemoryIndex();
    idx.apply(
        new IngestBlock(
            Fixtures.point(100, 0xA1),
            1,
            List.of(
                Fixtures.btx(
                    Fixtures.tx(
                        0x10,
                        List.of(),
                        List.of(
                            Fixtures.adaOut(addr, 1_000_000L),
                            Fixtures.adaOut(addr, 5_000_000L)))))));
    String tx = HEX.formatHex(Fixtures.txId(0x10));
    String other = HEX.formatHex(Fixtures.txId(0x20));
    // tx#0 coin differs (mismatched); tx#1 is unspent in the index but absent from the oracle
    // (extraInBean); other#0 is in the oracle but the index never saw it (missingInBean).
    Map<OutputRef, OracleCrossCheck.OracleUtxo> oracle =
        OracleUtxoJson.parse(
            "{\""
                + tx
                + "#0\":{\"value\":{\"lovelace\":999}},\""
                + other
                + "#0\":{\"value\":{\"lovelace\":1}}}");

    OracleCrossCheck.Report r = OracleCrossCheck.compareUtxo(idx, oracle);
    assertFalse(r.isClean());
    assertEquals(1, r.mismatched().size(), "tx#0 coin differs");
    assertEquals(1, r.missingInBean().size(), "other#0 absent from the index");
    assertEquals(1, r.extraInBean().size(), "tx#1 in the index but not the oracle");
  }
}
