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
package com.zw3rk.bean.node.mithril.history;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.plutus.uplc.UplcFlatEncoder;
import com.zw3rk.bean.plutus.uplc.UplcParser;
import java.util.Arrays;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * NDC-2 count-first evidence: with {@link HistoryBlockDecode#SCRIPT_WELL_FORMED_PROP} set, the
 * history decode scan also judges every Babbage-or-later transaction with {@code
 * ScriptWellFormedness} at its header's protocol major and reports a malformed script as a finding;
 * unset (the default, and what the decoder gate runs) it changes nothing.
 */
final class Regression_ndc2_history_scan_counts_script_well_formedness {

  @AfterEach
  void clearProperty() {
    System.clearProperty(HistoryBlockDecode.SCRIPT_WELL_FORMED_PROP);
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /** A Conway header (protocol major 9) committing to {@code bodyHash}. */
  private static byte[] header(byte[] bodyHash) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeArrayHeader(10)
        .writeUInt(1)
        .writeUInt(100)
        .writeNull()
        .writeBytes(filled(32, 0x11))
        .writeBytes(filled(32, 0x22))
        .writeArrayHeader(2)
        .writeBytes(filled(64, 0x33))
        .writeBytes(filled(80, 0x44))
        .writeUInt(4)
        .writeBytes(bodyHash)
        .writeArrayHeader(4)
        .writeBytes(filled(32, 0x55))
        .writeUInt(0)
        .writeUInt(0)
        .writeBytes(filled(64, 0x66))
        .writeArrayHeader(2)
        .writeUInt(9)
        .writeUInt(0)
        .writeBytes(filled(448, 0x77))
        .toByteArray();
  }

  private static byte[] block(byte[] header, byte[] bodies, byte[] witnesses) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(7)
        .writeArrayHeader(5)
        .writeEncoded(header)
        .writeEncoded(bodies)
        .writeEncoded(witnesses)
        .writeEncoded(new byte[] {(byte) 0xa0})
        .writeEncoded(new byte[] {(byte) 0x80})
        .toByteArray();
  }

  /** One transaction whose only output carries {@code scriptRef} (a V3 script's CBOR bytes). */
  private static byte[] blockWithOutputScriptRef(byte[] v3Cbor) {
    byte[] script =
        new CborWriter().writeArrayHeader(2).writeUInt(3).writeBytes(v3Cbor).toByteArray();
    byte[] output =
        new CborWriter()
            .writeMapHeader(3)
            .writeUInt(0)
            .writeBytes(enterprise())
            .writeUInt(1)
            .writeUInt(2_000_000)
            .writeUInt(3)
            .writeCborInCbor(script)
            .toByteArray();
    byte[] txBody =
        new CborWriter()
            .writeMapHeader(3)
            .writeUInt(0)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(filled(32, 0x99))
            .writeUInt(0)
            .writeUInt(1)
            .writeArrayHeader(1)
            .writeEncoded(output)
            .writeUInt(2)
            .writeUInt(0)
            .toByteArray();
    byte[] bodies = new CborWriter().writeArrayHeader(1).writeEncoded(txBody).toByteArray();
    byte[] witnesses = new CborWriter().writeArrayHeader(1).writeMapHeader(0).toByteArray();
    byte[] hash = new byte[32];
    try {
      hash = BlockView.decode(block(header(hash), bodies, witnesses)).computedBodyHash();
    } catch (RuntimeException refused) {
      // keep the zero hash; the decode below then reports the real refusal
    }
    return block(header(hash), bodies, witnesses);
  }

  private static byte[] enterprise() {
    byte[] addr = filled(29, 0x11);
    addr[0] = 0x60;
    return addr;
  }

  private static byte[] malformedV3() {
    return new CborWriter().writeBytes(new byte[] {0x01, 0x00, 0x00}).toByteArray();
  }

  private static byte[] wellFormedV3() {
    return new CborWriter()
        .writeBytes(
            UplcFlatEncoder.encode(
                UplcParser.toDeBruijn(UplcParser.parse("(program 1.0.0 (lam ctx (con unit ())))"))))
        .toByteArray();
  }

  @Test
  void aMalformedOutputScriptRefIsAFindingWhenTheScanIsOn() {
    System.setProperty(HistoryBlockDecode.SCRIPT_WELL_FORMED_PROP, "true");
    HistoryBlockDecode.Outcome o =
        HistoryBlockDecode.decode(blockWithOutputScriptRef(malformedV3()), null);
    assertEquals(1, o.txCount());
    assertEquals(1, o.findings().size(), o.findings().toString());
    HistoryBlockDecode.Finding f = o.findings().get(0);
    assertEquals(0, f.txIndex());
    assertTrue(f.cause().getMessage().contains("MalformedReferenceScripts"), f.cause().toString());
    assertTrue(f.cause().getMessage().contains("protocol major 9"), f.cause().toString());
  }

  @Test
  void aWellFormedOutputScriptRefIsNoFindingWhenTheScanIsOn() {
    System.setProperty(HistoryBlockDecode.SCRIPT_WELL_FORMED_PROP, "true");
    HistoryBlockDecode.Outcome o =
        HistoryBlockDecode.decode(blockWithOutputScriptRef(wellFormedV3()), null);
    assertEquals(1, o.txCount());
    assertEquals(0, o.findings().size(), o.findings().toString());
  }

  // ---- the generation the scan judges under (review round 2) ----------------------------------

  @AfterEach
  void clearGeneration() {
    System.clearProperty(LeiosPrototype.PROPERTY);
  }

  @Test
  void aBabbageOrConwayBlockIsJudgedAtTheProcessGeneration() {
    System.clearProperty(LeiosPrototype.PROPERTY);
    assertEquals(LeiosPrototype.active(), HistoryBlockDecode.scanGeneration(6));
    assertEquals(
        LeiosPrototype.active(), HistoryBlockDecode.scanGeneration(BlockView.CONWAY_BLOCK));
  }

  @Test
  void aDijkstraBlockIsNotJudgedUnderTheDefaultGeneration() {
    System.clearProperty(LeiosPrototype.PROPERTY);
    IllegalStateException e =
        assertThrows(
            IllegalStateException.class,
            () -> HistoryBlockDecode.scanGeneration(BlockView.DIJKSTRA_BLOCK));
    assertTrue(e.getMessage().contains(LeiosPrototype.PROPERTY), e.getMessage());
    System.setProperty(LeiosPrototype.PROPERTY, "  ");
    assertThrows(
        IllegalStateException.class,
        () -> HistoryBlockDecode.scanGeneration(BlockView.DIJKSTRA_BLOCK));
  }

  @Test
  void aDijkstraBlockIsJudgedAtTheNamedGeneration() {
    System.setProperty(LeiosPrototype.PROPERTY, "w36");
    assertEquals(
        LeiosPrototype.active(), HistoryBlockDecode.scanGeneration(BlockView.DIJKSTRA_BLOCK));
    System.setProperty(LeiosPrototype.PROPERTY, "not-a-generation");
    assertThrows(
        IllegalArgumentException.class,
        () -> HistoryBlockDecode.scanGeneration(BlockView.DIJKSTRA_BLOCK));
  }

  @Test
  void theDecoderGateDoesNotJudgeScriptsByDefault() {
    HistoryBlockDecode.Outcome o =
        HistoryBlockDecode.decode(blockWithOutputScriptRef(malformedV3()), null);
    assertEquals(1, o.txCount());
    assertEquals(0, o.findings().size(), "off by default: the decoder gate is unchanged");
  }
}
