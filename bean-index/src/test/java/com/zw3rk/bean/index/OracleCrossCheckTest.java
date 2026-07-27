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

import com.zw3rk.bean.index.OracleCrossCheck.OracleUtxo;
import com.zw3rk.bean.kalxas.model.MultiAsset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** The oracle UTxO cross-check comparison engine (ADR-0011; rules 4/8). */
final class OracleCrossCheckTest {

  private final byte[] addrA = Fixtures.baseAddress(0x01, 0x02);
  private final byte[] addrB = Fixtures.baseAddress(0x03, 0x04);
  private final OutputRef refA = new OutputRef(Fixtures.txId(0x10), 0);
  private final OutputRef refB = new OutputRef(Fixtures.txId(0x10), 1);

  private InMemoryIndex twoUnspentOutputs() {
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
                            Fixtures.adaOut(addrA, 1_000_000L),
                            Fixtures.adaOut(addrB, 2_000_000L)))))));
    return idx;
  }

  @Test
  void cleanWhenOracleMatches() {
    InMemoryIndex idx = twoUnspentOutputs();
    Map<OutputRef, OracleUtxo> oracle = new LinkedHashMap<>();
    oracle.put(refA, new OracleUtxo(1_000_000L, MultiAsset.EMPTY));
    oracle.put(refB, new OracleUtxo(2_000_000L, MultiAsset.EMPTY));

    OracleCrossCheck.Report report = OracleCrossCheck.compareUtxo(idx, oracle);
    assertTrue(report.isClean());
    assertEquals(0, report.divergences());
  }

  @Test
  void flagsMissingExtraAndMismatched() {
    InMemoryIndex idx = twoUnspentOutputs();
    OutputRef phantom = new OutputRef(Fixtures.txId(0x99), 0);
    Map<OutputRef, OracleUtxo> oracle = new LinkedHashMap<>();
    oracle.put(refA, new OracleUtxo(999L, MultiAsset.EMPTY)); // wrong coin -> mismatched
    oracle.put(
        phantom, new OracleUtxo(5L, MultiAsset.EMPTY)); // oracle has it, bean doesn't -> missing
    // refB is in bean but not in the oracle -> extraInBean

    OracleCrossCheck.Report report = OracleCrossCheck.compareUtxo(idx, oracle);
    assertFalse(report.isClean());
    assertEquals(List.of(phantom), report.missingInBean());
    assertEquals(List.of(refB), report.extraInBean());
    assertEquals(List.of(refA), report.mismatched());
  }

  @Test
  void spentOutputsAreNotInTheUnspentView() {
    InMemoryIndex idx = twoUnspentOutputs();
    // Spend refA in a later block.
    idx.apply(
        new IngestBlock(
            Fixtures.point(200, 0xB2),
            2,
            List.of(
                Fixtures.btx(
                    Fixtures.tx(
                        0x20,
                        List.of(Fixtures.input(0x10, 0)),
                        List.of(Fixtures.adaOut(addrB, 900_000L)))))));

    // Oracle (post-spend) has refB (original) + the new (tx20,0); refA is gone.
    Map<OutputRef, OracleUtxo> oracle = new LinkedHashMap<>();
    oracle.put(refB, new OracleUtxo(2_000_000L, MultiAsset.EMPTY));
    oracle.put(new OutputRef(Fixtures.txId(0x20), 0), new OracleUtxo(900_000L, MultiAsset.EMPTY));

    assertTrue(
        OracleCrossCheck.compareUtxo(idx, oracle).isClean(), "spent refA excluded from both");
  }
}
