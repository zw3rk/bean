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
package com.zw3rk.bean.diagnostics;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Blake2b;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * WS77 (WS75-REVIEW F4) — {@link Phase2Diagnostics} reads a block's transaction parts at the
 * decoder version of the block's era, as the node does: Conway (arm 7) at 9, Dijkstra (arm 8) at 12
 * (cardano-ledger {@code a8202cd7f3} {@code Core/Era.hs:259-260}; {@code
 * Internal/Definition/Era.hs:132,140}). The versions frame a {@code RecD} record differently
 * ({@code Decoding/Coders.hs:482}): at 12 the ordinary {@code 9f f1 … fk ff} is valid and the
 * header-first {@code 9f ff f1 … fk} is not; below 12 the reverse.
 *
 * <p>The scans read every block at 9, so they refused a valid Dijkstra block; and the captured
 * artifact's id check skipped the witness set as one CBOR item, which a header-first {@code
 * ex_units} (valid in a Conway redeemer) does not end at, so a valid Conway capture failed.
 */
final class Regression_ws77_phase2_diagnostics_reads_parts_at_the_block_version {

  private static final HexFormat HEX = HexFormat.of();

  private static final String ADDR = "581d60" + "aa".repeat(28);
  private static final String COIN = "1a001e8480";
  private static final String MA = "a1581c" + "bb".repeat(28) + "a1446265616e1903e8";
  private static final String INPUTS = "d9010281825820" + "77".repeat(32) + "00";
  private static final String FEE = "021a00030d40";

  /** A body with one output whose value record is framed {@code value}. */
  private static byte[] body(String value) {
    return HEX.parseHex("a3" + "00" + INPUTS + "01" + "81" + "82" + ADDR + value + FEE);
  }

  /** {@code [arm, [header {}, [body], [witnesses], {}, []]]}: the header is not read here. */
  private static byte[] block(int arm, byte[] body, String witnesses) {
    ByteArrayOutputStream o = new ByteArrayOutputStream();
    o.writeBytes(HEX.parseHex(String.format("82%02x85a081", arm)));
    o.writeBytes(body);
    o.writeBytes(HEX.parseHex("81" + witnesses + "a080"));
    return o.toByteArray();
  }

  /** Dijkstra (arm 8): the output value in the ordinary indefinite form, valid at 12. */
  private static final byte[] DIJKSTRA_BODY = body("9f" + COIN + MA + "ff");

  private static final byte[] DIJKSTRA_BLOCK = block(8, DIJKSTRA_BODY, "a0");

  /** Conway (arm 7): value and redeemer {@code ex_units} header-first, valid at 9. */
  private static final byte[] CONWAY_BODY = body("9fff" + COIN + MA);

  private static final byte[] CONWAY_BLOCK =
      block(
          7, CONWAY_BODY, "a1" + "05" + "a1" + "820000" + "82" + "d87980" + "9fff1903e81a000f4240");

  private static final PrintStream QUIET = new PrintStream(new ByteArrayOutputStream());

  private static Path immutableDbWith(Path dir, byte[] chunk) throws Exception {
    Files.write(dir.resolve("00000.chunk"), chunk);
    return dir;
  }

  private static Phase2Diagnostics.CaptureReport capture(Path dir, byte[] block, byte[] body)
      throws Exception {
    return Phase2Diagnostics.captureTransactions(
        new Phase2Diagnostics.CaptureRequest(
            immutableDbWith(dir, block), List.of(Blake2b.hash256(body)), 0, 0, 1 << 20, 10),
        QUIET);
  }

  @Test
  void capturesATransactionFromADijkstraBlock(@TempDir Path dir) throws Exception {
    Phase2Diagnostics.CaptureReport report = capture(dir, DIJKSTRA_BLOCK, DIJKSTRA_BODY);
    assertEquals(1, report.captured().size());
    assertEquals(
        HEX.formatHex(Blake2b.hash256(DIJKSTRA_BODY)), report.captured().get(0).transactionId());
  }

  @Test
  void capturesAHeaderFirstTransactionFromAConwayBlock(@TempDir Path dir) throws Exception {
    Phase2Diagnostics.CaptureReport report = capture(dir, CONWAY_BLOCK, CONWAY_BODY);
    assertEquals(1, report.captured().size());
    assertEquals(
        HEX.formatHex(Blake2b.hash256(CONWAY_BODY)), report.captured().get(0).transactionId());
  }

  @Test
  void scansADijkstraBlockForItsTarget(@TempDir Path dir) throws Exception {
    Phase2Diagnostics.RcaReport report =
        Phase2Diagnostics.analyzeImmutable(
            new Phase2Diagnostics.RcaRequest(
                immutableDbWith(dir, DIJKSTRA_BLOCK), new byte[32], 0, 0, 1 << 20, 10, null),
            QUIET);
    assertFalse(report.found(), "the Dijkstra block is read, and the target is not in it");
    assertTrue(report.transactionsScanned() >= 1, "its transaction was scanned");
  }
}
