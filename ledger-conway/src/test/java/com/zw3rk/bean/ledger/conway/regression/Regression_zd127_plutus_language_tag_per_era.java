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

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.MemPackTxOut;
import com.zw3rk.bean.ledger.conway.PlutusLanguageTag;
import com.zw3rk.bean.ledger.conway.PlutusLanguageTag.SnapshotEra;
import java.lang.foreign.MemorySegment;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;

/**
 * ZD127 follow-up: the MemPack Plutus {@code Language} tag is bounded per era. Conway's unpacker
 * accepts tags 0..2 (cardano-ledger {@code 9df9f98c}, {@code Conway/Scripts.hs:193-200}),
 * Dijkstra's 0..3 ({@code Dijkstra/Scripts.hs:446-462}). One helper, {@link PlutusLanguageTag}, serves both
 * snapshot readers.
 */
final class Regression_zd127_plutus_language_tag_per_era {

  private static final HexFormat HEX = HexFormat.of();
  private static final String ENTERPRISE =
      "1d60986cdecfc4f555a8605d621505a4a82c25c574f59fd0b79e2acdaf";
  private static final String ADA_VALUE = "0200eedd01";

  private static MemorySegment output(int language) {
    return MemorySegment.ofArray(
        HEX.parseHex(
            "05" + ENTERPRISE + ADA_VALUE + "00" + "01" + String.format("%02x", language)
                + "03aabbcc"));
  }

  /** (+) The helper accepts exactly the era's range. */
  @Test
  void theHelperAcceptsTheEraRange() {
    for (int tag = 0; tag <= 2; tag++) {
      assertEquals(tag, PlutusLanguageTag.require(SnapshotEra.CONWAY, tag));
    }
    for (int tag = 0; tag <= 3; tag++) {
      assertEquals(tag, PlutusLanguageTag.require(SnapshotEra.DIJKSTRA, tag));
    }
  }

  /** (-) Conway refuses V4; Dijkstra refuses beyond V4. */
  @Test
  void theHelperRefusesOutsideTheEraRange() {
    assertThrows(
        IllegalStateException.class, () -> PlutusLanguageTag.require(SnapshotEra.CONWAY, 3));
    assertThrows(
        IllegalStateException.class, () -> PlutusLanguageTag.require(SnapshotEra.DIJKSTRA, 4));
    assertThrows(
        IllegalStateException.class, () -> PlutusLanguageTag.require(SnapshotEra.DIJKSTRA, -1));
  }

  /** (-) A Conway snapshot's MemPack reference script with Language 3 is refused. */
  @Test
  void aConwaySnapshotRefusesAV4ReferenceScript() {
    IllegalStateException refusal =
        assertThrows(
            IllegalStateException.class,
            () -> MemPackTxOut.toUtxoEntry(output(3), 0, SnapshotEra.CONWAY));
    assertTrue(refusal.getMessage().contains("Language tag"), refusal.getMessage());
    assertDoesNotThrow(() -> MemPackTxOut.toUtxoEntry(output(2), 0, SnapshotEra.CONWAY));
  }

  /** (+) A Dijkstra snapshot's Language 3 decodes as script type 4 (PlutusV4). */
  @Test
  void aDijkstraSnapshotCarriesAV4ReferenceScript() {
    byte[] cbor = MemPackTxOut.toConwayTxOut(output(3), 0, SnapshotEra.DIJKSTRA);
    assertTrue(HEX.formatHex(cbor).endsWith("820443aabbcc"), HEX.formatHex(cbor));
  }
}
