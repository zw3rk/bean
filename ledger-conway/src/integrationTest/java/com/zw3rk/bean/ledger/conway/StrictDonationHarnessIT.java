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
 * Drives the {@link RejectDifferentialHarness} with {@link StrictDonationCheck} over real settled
 * Conway transaction bodies (review workstream B2 / CBOR-02, numeric/enum domain). The donation is
 * {@code transaction_body} key 22, so this check is body-centric exactly like the {@link
 * StrictMintQuantityCheck} template and reuses the same harness engine unchanged. Two proofs:
 *
 * <ul>
 *   <li><b>zero false-rejects over settled history</b> — the vendored real Preview Conway block
 *       (always present) and, when supplied, a full real ImmutableDB replay, both yield zero
 *       divergences; and
 *   <li><b>the monitor actually fires</b> — an injected zero-donation body (which the lenient
 *       decoder accepts) is recorded as exactly one divergence, so a "zero" over settled history is
 *       a real gate, not a monitor that silently passes everything.
 * </ul>
 *
 * <p>Source of soundness (why zero-donation is a genuine node reject, so the strict reader can
 * never false-reject settled history): cardano-ledger {@code Conway/TxBody.hs} decodes key 22 with
 * {@code decodePositiveCoin} ({@code Coin.hs}), which {@code fail}s on {@code n == 0}. See {@link
 * StrictDonationCheck}.
 */
final class StrictDonationHarnessIT {

  /**
   * A 29-byte testnet enterprise address ({@code 0x60}, zero key hash) as CBOR bytes: an output
   * address the decoder can read (HC2 refuses the 1-byte {@code 41 00} these fixtures carried).
   */
  private static final String OUT_ADDR = "581d60" + "00".repeat(28);

  /** The B2 donation check registered into the harness. */
  private static final List<Check> CHECKS =
      List.of(Check.of(StrictDonationCheck.ID, StrictDonationCheck::inspect));

  // ────────────────────────── proof (b): zero over the settled corpus ──────────────────────────

  @Test
  @Timeout(60)
  void zeroDivergencesOverTheVendoredSettledBlock() throws IOException {
    byte[] block = readResource("/corpus/preview-conway-block-txs.cbor");
    Result result = RejectDifferentialHarness.runConwayBlocks(List.of(block), CHECKS);

    System.out.printf(
        "[reject-diff donation] vendored: conwayBlocks=%d bodies=%d lenientRejected=%d"
            + " divergences=%d%n",
        result.conwayBlocksSeen(),
        result.bodiesSeen(),
        result.lenientRejectedBodies(),
        result.divergences().size());

    assertTrue(result.conwayBlocksSeen() > 0, "the vendored fixture is a Conway block");
    assertTrue(result.bodiesSeen() > 0, "the vendored block carries at least one transaction");
    assertEquals(
        List.of(),
        result.divergences(),
        "a strict donation check must not reject any transaction on settled history (0"
            + " false-rejects)");
  }

  // ────────────────────────── proof (a): the monitor detects a divergence ──────────────────────

  @Test
  @Timeout(60)
  void theMonitorFlagsAnInjectedZeroDonation() {
    // A real-shape Conway body whose treasury donation (key 22) is 0. The node's decodePositiveCoin
    // rejects it; bean's lenient decodeBody accepts it (plain readUInt).
    byte[] malformed = donationBody("00"); // 16 00 => donation = 0

    Result result = RejectDifferentialHarness.runBodies(List.of(malformed), CHECKS);

    System.out.printf(
        "[reject-diff donation] injected: bodies=%d lenientRejected=%d divergences=%d %s%n",
        result.bodiesSeen(),
        result.lenientRejectedBodies(),
        result.divergences().size(),
        result.divergences());

    // The lenient path accepted it (so it entered the check set), and the monitor flagged it.
    assertEquals(1, result.bodiesSeen(), "the lenient decoder accepts the injected body");
    assertEquals(0, result.lenientRejectedBodies());
    assertEquals(
        1,
        result.divergenceCount(StrictDonationCheck.ID),
        "the monitor must record the zero donation as a divergence");
  }

  @Test
  @Timeout(60)
  void aValidDonationAlongsideTheInjectedOneStaysClean() {
    // Confirms the harness distinguishes: a positive-donation body (node-accepted) yields no
    // divergence, while the zero one does — so the gate is neither all-pass nor all-fail.
    byte[] validDonation = donationBody("1a000f4240"); // +1_000_000 — a valid positive_coin
    byte[] zeroDonation = donationBody("00"); // 0 — rejected by decodePositiveCoin

    Result result =
        RejectDifferentialHarness.runBodies(List.of(validDonation, zeroDonation), CHECKS);

    assertEquals(2, result.bodiesSeen());
    assertEquals(1, result.divergences().size(), "only the zero donation diverges");
    assertEquals(
        1, result.divergences().get(0).txIndex(), "the second (zero) body is the divergent");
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
        "[reject-diff donation] immutable soak: conwayBlocks=%d bodies=%d lenientRejected=%d"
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
        "no strict donation check may false-reject any transaction across settled history");
  }

  // ────────────────────────── fixtures ──────────────────────────

  /**
   * A minimal real-shape Conway {@code transaction_body} carrying one input, one output, a fee, and
   * a treasury donation (key 22) with the given encoded coin. Mirrors the {@link
   * RejectDifferentialHarnessIT} mint fixture so the lenient decoder accepts the envelope and only
   * the donation domain is under test.
   */
  private static byte[] donationBody(String donationHex) {
    return HexFormat.of()
        .parseHex(
            ("a4"
                    + "00 81 82 5820"
                    + " 0000000000000000000000000000000000000000000000000000000000000000 00"
                    + "01 81 82 " + OUT_ADDR + " 1a000dbba0"
                    + "02 1a000186a0"
                    + "16 "
                    + donationHex)
                .replace(" ", ""));
  }

  private static byte[] readResource(String path) throws IOException {
    try (InputStream in = StrictDonationHarnessIT.class.getResourceAsStream(path)) {
      if (in == null) {
        throw new IOException("classpath resource not found: " + path);
      }
      return in.readAllBytes();
    }
  }
}
