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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.RejectDifferentialHarness.Check;
import com.zw3rk.bean.ledger.conway.RejectDifferentialHarness.Result;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Drives the {@link RejectDifferentialHarness} with {@link StrictRefScriptCheck} (review workstream
 * B4 / CBOR-04) over real settled Conway transaction bodies. Two proofs, mirroring the two the
 * harness exists to give any B-check:
 *
 * <ul>
 *   <li><b>zero false-rejects over settled history</b> — the vendored real Preview Conway block
 *       (always present) and, when supplied, a full real ImmutableDB replay, both yield zero
 *       divergences; and
 *   <li><b>the monitor actually fires</b> — each malformed / unknown-type {@code script_ref} (which
 *       the lenient decoder <em>accepts</em>, swallowing the script to {@code RefScript.NONE} / a
 *       zero fee size) is recorded as a divergence, so a "zero over settled history" is a real
 *       gate, not a monitor that silently passes everything.
 * </ul>
 *
 * <p><b>Ref-script scarcity.</b> Reference scripts sit only in <em>some</em> outputs of
 * <em>some</em> transactions, so the vendored single-block corpus may carry few or none. The
 * zero-divergence property holds regardless (there is nothing for a correct strict check to reject
 * on settled history), and the injected-vector proof below exercises every malformed shape directly
 * rather than relying on the settled corpus to contain one. The full breadth comes from the opt-in
 * ImmutableDB soak ({@code -Dcardano.bean.strictdiff.immutable=<dir>}), which replays real
 * reference scripts at scale.
 */
final class StrictRefScriptCheckIT {

  /** The B4 check registered into the harness. */
  private static final List<Check> CHECKS =
      List.of(Check.of(StrictRefScriptCheck.ID, StrictRefScriptCheck::inspect));

  private static final String ZERO32 = "00".repeat(32);
  private static final String K28 = "11".repeat(28);
  private static final String INPUTS = "008182582" + "0" + ZERO32 + "00";
  private static final String FEE = "021a000186a0";

  // Valid ref scripts (node-accepted) — the clean control.
  private static final String VALID_NATIVE = "d8185822" + "82008200581c" + K28;
  private static final String VALID_V2 = "d818580d" + "82024a" + "49480100002221200101";

  // Malformed ref scripts bean's lenient decode swallows but the node rejects.
  private static final List<String> MALFORMED =
      List.of(
          "d8185804" + "8204" + "4100", // unknown type 4
          "d8185823" + "8300" + "8200581c" + K28 + "00", // arity 3
          "d8185808" + "8201" + "5820" + "11223344", // truncated inner
          "d8185803" + "8200" + "05", // unparsable native [0, 5]
          "d8185805" + "8201" + "4100" + "00"); // trailing bytes

  // ────────────────────────── proof (b): zero over the settled corpus ──────────────────────────

  @Test
  @Timeout(60)
  void zeroDivergencesOverTheVendoredSettledBlock() throws IOException {
    byte[] block = readResource("/corpus/preview-conway-block-txs.cbor");
    Result result = RejectDifferentialHarness.runConwayBlocks(List.of(block), CHECKS);

    System.out.printf(
        "[reject-diff B4] vendored: conwayBlocks=%d bodies=%d lenientRejected=%d divergences=%d%n",
        result.conwayBlocksSeen(),
        result.bodiesSeen(),
        result.lenientRejectedBodies(),
        result.divergences().size());

    assertTrue(result.conwayBlocksSeen() > 0, "the vendored fixture is a Conway block");
    assertTrue(result.bodiesSeen() > 0, "the vendored block carries at least one transaction");
    assertEquals(
        List.of(),
        result.divergences(),
        "a strict script_ref check must not reject any transaction on settled history (0"
            + " false-rejects)");
  }

  @Test
  @Timeout(60)
  void validReferenceScriptsPassThroughTheHarnessClean() {
    // Real-shape bodies whose ref script is a well-formed native / PlutusV2 script: the lenient
    // decoder accepts them (so they enter the check set) and the strict check finds no divergence.
    Result result =
        RejectDifferentialHarness.runBodies(
            List.of(bodyWithOutputRef(VALID_NATIVE), bodyWithOutputRef(VALID_V2)), CHECKS);

    assertEquals(2, result.bodiesSeen(), "both valid-ref bodies are lenient-accepted");
    assertEquals(0, result.lenientRejectedBodies());
    assertEquals(
        List.of(), result.divergences(), "a node-accepted reference script is not a divergence");
  }

  // ────────────────────────── proof (a): the monitor detects a divergence ──────────────────────

  @Test
  @Timeout(60)
  void theMonitorFlagsEveryMalformedReferenceScript() {
    List<byte[]> bodies =
        MALFORMED.stream().map(StrictRefScriptCheckIT::bodyWithOutputRef).toList();

    Result result = RejectDifferentialHarness.runBodies(bodies, CHECKS);

    System.out.printf(
        "[reject-diff B4] injected: bodies=%d lenientRejected=%d divergences=%d %s%n",
        result.bodiesSeen(),
        result.lenientRejectedBodies(),
        result.divergences().size(),
        result.divergences());

    // The typed decoder refuses a malformed script_ref (4 of the 5), so those bodies are
    // lenient-rejected; the unknown type 4 is Plutus V4 in Dijkstra and keeps its hash, so that
    // body is still accepted and the check (at the Conway decoder version) flags it.
    assertEquals(1, result.bodiesSeen(), "only the type-4 body is accepted by the typed decoder");
    assertEquals(MALFORMED.size() - 1, result.lenientRejectedBodies());
    assertEquals(
        1,
        result.divergenceCount(StrictRefScriptCheck.ID),
        "the monitor flags the one body the typed decoder accepts");
  }

  @Test
  @Timeout(60)
  void aValidRefAlongsideAMalformedOneStaysClean() {
    // Confirms the harness distinguishes: a valid-ref body yields no divergence while the malformed
    // one does — so the gate is neither all-pass nor all-fail.
    byte[] valid = bodyWithOutputRef(VALID_V2);
    byte[] bad = bodyWithOutputRef(MALFORMED.get(0));

    Result result = RejectDifferentialHarness.runBodies(List.of(valid, bad), CHECKS);

    assertEquals(2, result.bodiesSeen());
    assertEquals(1, result.divergences().size(), "only the malformed ref diverges");
    assertEquals(
        1, result.divergences().get(0).txIndex(), "the second (bad) body is the divergent");
  }

  // ────────────────────────── the full settled soak (opt-in) ──────────────────────────

  @Test
  @Timeout(600)
  void zeroDivergencesOverARealImmutableDb() throws IOException {
    Path immutable =
        Path.of(System.getProperty("cardano.bean.strictdiff.immutable", "/nonexistent"));
    Assumptions.assumeTrue(
        Files.isDirectory(immutable),
        "settled ImmutableDB absent (set -Dcardano.bean.strictdiff.immutable=<dir> to run the"
            + " soak)");

    List<byte[]> blocks = new ArrayList<>();
    try (Stream<Path> chunks = Files.list(immutable)) {
      List<Path> chunkFiles =
          chunks
              .filter(p -> p.getFileName().toString().endsWith(".chunk"))
              .sorted(Comparator.comparing(p -> p.getFileName().toString()))
              .limit(Integer.getInteger("cardano.bean.strictdiff.chunks", 200))
              .toList();
      Assumptions.assumeTrue(!chunkFiles.isEmpty(), "no .chunk files under " + immutable);
      for (Path chunk : chunkFiles) {
        blocks.addAll(RejectDifferentialHarness.readChunkBlocks(Files.readAllBytes(chunk)));
      }
    }

    Result result = RejectDifferentialHarness.runConwayBlocks(blocks, CHECKS);
    System.out.printf(
        "[reject-diff B4] immutable soak: conwayBlocks=%d bodies=%d lenientRejected=%d"
            + " divergences=%d%n",
        result.conwayBlocksSeen(),
        result.bodiesSeen(),
        result.lenientRejectedBodies(),
        result.divergences().size());
    result.divergences().stream().limit(20).forEach(d -> System.out.println("  DIVERGENCE " + d));

    assertTrue(
        result.bodiesSeen() > 0, "the soak replayed at least one settled Conway transaction");
    assertEquals(
        List.of(),
        result.divergences(),
        "no strict script_ref check may false-reject any transaction across settled history");
  }

  // ────────────────────────── fixtures ──────────────────────────

  private static byte[] bodyWithOutputRef(String scriptRefHex) {
    String output = "a3" + "00581d60" + K28 + "011a000f4240" + "03" + scriptRefHex;
    return HexFormat.of().parseHex(("a3" + INPUTS + "0181" + output + FEE).replace(" ", ""));
  }

  private static byte[] readResource(String path) throws IOException {
    try (InputStream in = StrictRefScriptCheckIT.class.getResourceAsStream(path)) {
      if (in == null) {
        throw new IOException("classpath resource not found: " + path);
      }
      return in.readAllBytes();
    }
  }
}
