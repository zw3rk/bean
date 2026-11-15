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
import static org.junit.jupiter.api.Assertions.assertThrows;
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
 * Drives the {@link RejectDifferentialHarness} with the proof-of-concept {@link
 * StrictMintQuantityCheck} over real settled Conway transaction bodies. Two proofs, mirroring the
 * two the harness exists to give any future B-check:
 *
 * <ul>
 *   <li><b>zero false-rejects over settled history</b> — the vendored real Preview Conway block
 *       (always present) and, when supplied, a full real ImmutableDB replay, both yield zero
 *       divergences; and
 *   <li><b>the injected out-of-{@code Int64} mint is refused</b> — originally (July 2026) the
 *       lenient decoder accepted it and the monitor recorded one divergence, proving the "zero"
 *       gate non-vacuous. Since 751ace7a2 ("enforce signed Int64 domain on mint asset
 *       quantities") the production decoder itself rejects it ({@code
 *       ConwayOutputCodec.requireAmountDomain}), which is the intended OWNER rule (any tx decode
 *       error refuses the block). Decoder rejection therefore supersedes the monitor for this
 *       input: it never reaches the check through the lenient path. Non-vacuity is kept by
 *       driving {@link StrictMintQuantityCheck} directly on the same bytes.
 * </ul>
 */
final class RejectDifferentialHarnessIT {

  /**
   * A 29-byte testnet enterprise address ({@code 0x60}, zero key hash) as CBOR bytes: an output
   * address the decoder can read (HC2 refuses the 1-byte {@code 41 00} these fixtures carried).
   */
  private static final String OUT_ADDR = "581d60" + "00".repeat(28);

  /** The proof-of-concept check registered into the harness. */
  private static final List<Check> CHECKS =
      List.of(Check.of(StrictMintQuantityCheck.ID, StrictMintQuantityCheck::inspect));

  // ────────────────────────── proof (b): zero over the settled corpus ──────────────────────────

  @Test
  @Timeout(60)
  void zeroDivergencesOverTheVendoredSettledBlock() throws IOException {
    byte[] block = readResource("/corpus/preview-conway-block-txs.cbor");
    Result result = RejectDifferentialHarness.runConwayBlocks(List.of(block), CHECKS);

    System.out.printf(
        "[reject-diff] vendored: conwayBlocks=%d bodies=%d lenientRejected=%d divergences=%d%n",
        result.conwayBlocksSeen(),
        result.bodiesSeen(),
        result.lenientRejectedBodies(),
        result.divergences().size());

    assertTrue(result.conwayBlocksSeen() > 0, "the vendored fixture is a Conway block");
    assertTrue(result.bodiesSeen() > 0, "the vendored block carries at least one transaction");
    assertEquals(
        List.of(),
        result.divergences(),
        "a strict check must not reject any transaction on settled history (0 false-rejects)");
  }

  // ────────────────────────── proof (a): the monitor detects a divergence ──────────────────────

  @Test
  @Timeout(60)
  void anOutOfDomainMintIsRejectedByTheDecoder() {
    // A real-shape Conway body whose single mint amount is 2^63 — one past Int64.MAX. The node's
    // decodeIntegerBounded64 rejects it; bean's decodeBody now does too (751ace7a2).
    byte[] malformed =
        HexFormat.of()
            .parseHex(
                ("a4"
                        + "00 81 82 5820"
                        + " 0000000000000000000000000000000000000000000000000000000000000000 00"
                        + "01 81 82 " + OUT_ADDR + " 1a000dbba0"
                        + "02 1a000186a0"
                        + "09 a1 581c 11111111111111111111111111111111111111111111111111111111"
                        + "      a1 4141 1b8000000000000000")
                    .replace(" ", ""));

    Result result = RejectDifferentialHarness.runBodies(List.of(malformed), CHECKS);

    System.out.printf(
        "[reject-diff] injected: bodies=%d lenientRejected=%d divergences=%d %s%n",
        result.bodiesSeen(),
        result.lenientRejectedBodies(),
        result.divergences().size(),
        result.divergences());

    // The production decoder (751ace7a2) now rejects the body itself: it never enters the check
    // set, so there is no divergence — decoder rejection is the stronger guarantee.
    assertEquals(0, result.bodiesSeen(), "the production decoder rejects the injected body");
    assertEquals(1, result.lenientRejectedBodies());
    assertEquals(0, result.divergenceCount(StrictMintQuantityCheck.ID));
    // Non-vacuity of the check itself, independent of the decoder: it still flags these bytes.
    assertThrows(RuntimeException.class, () -> StrictMintQuantityCheck.inspect(malformed));
  }

  @Test
  @Timeout(60)
  void aValidMintAlongsideTheInjectedOneStaysClean() {
    // The harness distinguishes: a valid-mint body is accepted and stays clean, while the
    // out-of-domain one is rejected by the production decoder (751ace7a2) — so it is counted as
    // lenient-rejected rather than reaching the check.
    byte[] validMint = mintBody("1a000f4240"); // +1_000_000 — a valid nonZeroInt64
    byte[] badMint = mintBody("1b8000000000000000"); // 2^63 — out of Int64

    Result result = RejectDifferentialHarness.runBodies(List.of(validMint, badMint), CHECKS);

    assertEquals(1, result.bodiesSeen(), "only the valid body is accepted");
    assertEquals(1, result.lenientRejectedBodies(), "the out-of-domain mint is decoder-rejected");
    assertEquals(List.of(), result.divergences(), "the accepted valid mint stays clean");
    assertThrows(RuntimeException.class, () -> StrictMintQuantityCheck.inspect(badMint));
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
        "[reject-diff] immutable soak: conwayBlocks=%d bodies=%d lenientRejected=%d"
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
        "no strict check may false-reject any transaction across settled history");
  }

  // ────────────────────────── fixtures ──────────────────────────

  private static byte[] mintBody(String amountHex) {
    return HexFormat.of()
        .parseHex(
            ("a4"
                    + "00 81 82 5820"
                    + " 0000000000000000000000000000000000000000000000000000000000000000 00"
                    + "01 81 82 " + OUT_ADDR + " 1a000dbba0"
                    + "02 1a000186a0"
                    + "09 a1 581c 11111111111111111111111111111111111111111111111111111111"
                    + "      a1 4141 "
                    + amountHex)
                .replace(" ", ""));
  }

  private static byte[] readResource(String path) throws IOException {
    try (InputStream in = RejectDifferentialHarnessIT.class.getResourceAsStream(path)) {
      if (in == null) {
        throw new IOException("classpath resource not found: " + path);
      }
      return in.readAllBytes();
    }
  }
}
