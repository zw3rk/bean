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
    return header(bodyHash, 9);
  }

  /** A Conway header carrying protocol major {@code major}, committing to {@code bodyHash}. */
  private static byte[] header(byte[] bodyHash, int major) {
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
        .writeUInt(major)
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
    return blockWithOutputScriptRef(v3Cbor, 9);
  }

  /**
   * {@link #blockWithOutputScriptRef(byte[])} whose header carries protocol major {@code major}.
   */
  private static byte[] blockWithOutputScriptRef(byte[] v3Cbor, int major) {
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
      hash = BlockView.decode(block(header(hash, major), bodies, witnesses)).computedBodyHash();
    } catch (RuntimeException refused) {
      // keep the zero hash; the decode below then reports the real refusal
    }
    return block(header(hash, major), bodies, witnesses);
  }

  private static byte[] enterprise() {
    byte[] addr = com.zw3rk.bean.testkit.TestAddresses.enterprise(0x11);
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
    System.setProperty(LeiosPrototype.PROPERTY, "w42");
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

  // ---- NDC-A17: judged at the ENACTED major, not the header's ----------------------------------

  /**
   * A V3 script using {@code ripemd_160}, a batch-5 builtin: available to PlutusV3 from Plomin (PV
   * 10), not at Chang (PV 9) (plutus-ledger-api {@code Spec/Versions.hs testPermittedBuiltins}). A
   * header stamped 10 over an enacted 9 therefore hides it from a scan that trusts the header.
   */
  private static byte[] ripemdV3() {
    return new CborWriter()
        .writeBytes(
            UplcFlatEncoder.encode(
                UplcParser.toDeBruijn(
                    UplcParser.parse("(program 1.0.0 (lam ctx (builtin ripemd_160)))"))))
        .toByteArray();
  }

  private static EnactedMajors enactedFrom(String... lines) {
    return EnactedMajors.parse(java.util.List.of(lines));
  }

  /** (-) The old scan trusted the header: a script malformed at the enacted 9 was MISSED. */
  @Test
  void aScriptMalformedAtTheEnactedMajorIsAFindingWhenTheHeaderSignalsTheNext() {
    System.setProperty(HistoryBlockDecode.SCRIPT_WELL_FORMED_PROP, "true");
    byte[] block = blockWithOutputScriptRef(ripemdV3(), 10);
    HistoryBlockDecode.Outcome o = HistoryBlockDecode.decode(block, null, enactedFrom("0 9"));
    assertEquals(1, o.findings().size(), o.findings().toString());
    assertTrue(
        o.findings().get(0).cause().getMessage().contains("at protocol major 9"),
        o.findings().get(0).cause().getMessage());
  }

  /** (+) The same block is clean once the table says the ledger enacted 10 from that slot. */
  @Test
  void theSameBlockIsCleanWhenTheEnactedMajorIsTheHeadersOwn() {
    System.setProperty(HistoryBlockDecode.SCRIPT_WELL_FORMED_PROP, "true");
    byte[] block = blockWithOutputScriptRef(ripemdV3(), 10);
    assertEquals(
        0, HistoryBlockDecode.decode(block, null, enactedFrom("0 9", "100 10")).findings().size());
  }

  /** (+) The enacted major is the table's floor entry at the block's slot (slot 100 here). */
  @Test
  void theTableIsReadAtTheBlocksSlot() {
    System.setProperty(HistoryBlockDecode.SCRIPT_WELL_FORMED_PROP, "true");
    byte[] block = blockWithOutputScriptRef(ripemdV3(), 10);
    // The block is at slot 100: the entry starting at 101 is not yet in force.
    assertEquals(
        1, HistoryBlockDecode.decode(block, null, enactedFrom("0 9", "101 10")).findings().size());
    assertEquals(
        0, HistoryBlockDecode.decode(block, null, enactedFrom("0 9", "100 10")).findings().size());
  }

  /**
   * (-) Without a table the scan cannot tell 9 from 10: a split verdict is neither clean nor a hit,
   * it is reported as UNDETERMINED so a clean count cannot hide it.
   */
  @Test
  void withoutATableASplitVerdictIsReportedAsUndetermined() {
    System.setProperty(HistoryBlockDecode.SCRIPT_WELL_FORMED_PROP, "true");
    byte[] block = blockWithOutputScriptRef(ripemdV3(), 10);
    HistoryBlockDecode.Outcome o = HistoryBlockDecode.decode(block, null, EnactedMajors.unknown());
    assertEquals(1, o.findings().size(), o.findings().toString());
    assertTrue(
        o.findings().get(0).cause().getMessage().contains("UNDETERMINED"),
        o.findings().get(0).cause().getMessage());
  }

  /** (-) Refused at both candidate majors is a definite hit, with no undetermined qualifier. */
  @Test
  void withoutATableARefusalAtBothCandidatesIsADefiniteHit() {
    System.setProperty(HistoryBlockDecode.SCRIPT_WELL_FORMED_PROP, "true");
    byte[] block = blockWithOutputScriptRef(malformedV3(), 10);
    HistoryBlockDecode.Outcome o = HistoryBlockDecode.decode(block, null, EnactedMajors.unknown());
    assertEquals(1, o.findings().size(), o.findings().toString());
    String message = o.findings().get(0).cause().getMessage();
    assertTrue(message.contains("MalformedReferenceScripts"), message);
    assertTrue(!message.contains("UNDETERMINED"), message);
  }

  /** (+) Accepted at both candidates is clean. */
  @Test
  void withoutATableAcceptanceAtBothCandidatesIsClean() {
    System.setProperty(HistoryBlockDecode.SCRIPT_WELL_FORMED_PROP, "true");
    byte[] block = blockWithOutputScriptRef(wellFormedV3(), 10);
    assertEquals(
        0, HistoryBlockDecode.decode(block, null, EnactedMajors.unknown()).findings().size());
  }

  /** The candidate below the header never leaves the block's own era (Conway enacts from 9). */
  @Test
  void theLowerCandidateStaysInsideTheBlocksEra() {
    assertEquals(7, HistoryBlockDecode.eraFloorMajor(6));
    assertEquals(9, HistoryBlockDecode.eraFloorMajor(BlockView.CONWAY_BLOCK));
    assertEquals(12, HistoryBlockDecode.eraFloorMajor(BlockView.DIJKSTRA_BLOCK));
  }

  // ---- the table format ----------------------------------------------------------------------

  @Test
  void theTableParsesCommentsAndTakesTheFloorEntry() {
    EnactedMajors t = enactedFrom("# header", "", "50 9  # chang", "200 10");
    assertTrue(t.at(10).isEmpty(), "before the first entry nothing is known");
    assertEquals(9, t.at(50).getAsInt());
    assertEquals(9, t.at(199).getAsInt());
    assertEquals(10, t.at(200).getAsInt());
    assertEquals(10, t.at(Long.MAX_VALUE).getAsInt());
  }

  @Test
  void aMalformedOrRegressingTableIsRefused() {
    assertThrows(IllegalArgumentException.class, () -> enactedFrom("100"));
    assertThrows(IllegalArgumentException.class, () -> enactedFrom("a 9"));
    assertThrows(IllegalArgumentException.class, () -> enactedFrom("1 9", "1 10"));
    assertThrows(IllegalArgumentException.class, () -> enactedFrom("1 10", "5 9"));
  }

  @Test
  void thePropertyNamesTheTableFileForTheTwoArgumentDecode(
      @org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) throws java.io.IOException {
    java.nio.file.Path table = dir.resolve("enacted.tsv");
    java.nio.file.Files.writeString(table, "0 9\n");
    System.setProperty(HistoryBlockDecode.SCRIPT_WELL_FORMED_PROP, "true");
    System.setProperty(EnactedMajors.PROPERTY, table.toString());
    try {
      HistoryBlockDecode.Outcome o =
          HistoryBlockDecode.decode(blockWithOutputScriptRef(ripemdV3(), 10), null);
      assertEquals(1, o.findings().size(), o.findings().toString());
      assertTrue(o.findings().get(0).cause().getMessage().contains("at protocol major 9"));
    } finally {
      System.clearProperty(EnactedMajors.PROPERTY);
    }
  }
}
