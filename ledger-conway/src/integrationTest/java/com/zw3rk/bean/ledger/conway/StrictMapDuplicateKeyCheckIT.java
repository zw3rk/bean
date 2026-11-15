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
 * Drives the {@link RejectDifferentialHarness} with <b>only</b> the {@link
 * StrictMapDuplicateKeyCheck} (workstream B3 / CBOR-03) over real settled Conway transaction
 * bodies. Two proofs, the pair every B-check must give before it could ever be flipped to enforce:
 *
 * <ul>
 *   <li><b>a duplicate multiasset key is refused</b> — originally the lenient decoder merged an
 *       injected duplicate and the monitor recorded one divergence. Since c50cbd6d4 ("reject
 *       duplicate multiasset keys in Conway") the production decoder rejects the duplicate itself
 *       ({@code ConwayOutputCodec.decodeMultiAssetStrict}, intended per the OWNER rule that any tx
 *       decode error refuses the block), so decoder rejection supersedes the monitor for these
 *       inputs. Non-vacuity of the check is kept by driving it directly on the same bytes; and
 *   <li><b>zero false-rejects over settled history</b> — the vendored real Preview Conway block
 *       (always present) and, when supplied, a full real ImmutableDB replay, both yield zero
 *       divergences: no network-accepted body ever carried a duplicate multiasset key, so a strict
 *       reject there would be a false-reject.
 * </ul>
 *
 * <p>The check is registered exactly as any B-check is — {@code Check.of(ID, C::inspect)} — and the
 * harness is used unmodified, so this class only <em>consumes</em> the shared engine.
 */
final class StrictMapDuplicateKeyCheckIT {

  /**
   * A 29-byte testnet enterprise address ({@code 0x60}, zero key hash) as CBOR bytes: an output
   * address the decoder can read (HC2 refuses the 1-byte {@code 41 00} these fixtures carried).
   */
  private static final String OUT_ADDR = "581d60" + "00".repeat(28);

  /** The B3 check registered into the harness — nothing else, so a divergence is attributable. */
  private static final List<Check> CHECKS =
      List.of(Check.of(StrictMapDuplicateKeyCheck.ID, StrictMapDuplicateKeyCheck::inspect));

  private static final String P1 = "581c11111111111111111111111111111111111111111111111111111111";

  // ────────────────────────── proof (a): the monitor detects a divergence ──────────────────────

  @Test
  @Timeout(60)
  void aDuplicateMintAssetKeyIsRejectedByTheDecoder() {
    // A real-shape Conway body whose mint carries one policy with a duplicated asset-name key
    // (a2{ "A" => 1, "A" => 2 }). cardano-ledger's decodeMapEnforceNoDuplicates (v>=9) rejects it;
    // bean's decodeBody now rejects it too (c50cbd6d4; it used to merge 1+2=3 and accept).
    byte[] duplicated = mintBody("a1" + P1 + "a2 4141 01 4141 02");

    Result result = RejectDifferentialHarness.runBodies(List.of(duplicated), CHECKS);

    System.out.printf(
        "[reject-diff] injected dup: bodies=%d lenientRejected=%d divergences=%d %s%n",
        result.bodiesSeen(),
        result.lenientRejectedBodies(),
        result.divergences().size(),
        result.divergences());

    // The production decoder (c50cbd6d4) rejects the body itself: it never enters the check set.
    assertEquals(0, result.bodiesSeen(), "the production decoder rejects the injected body");
    assertEquals(1, result.lenientRejectedBodies());
    assertEquals(0, result.divergenceCount(StrictMapDuplicateKeyCheck.ID));
    // Non-vacuity of the check itself, independent of the decoder.
    assertThrows(RuntimeException.class, () -> StrictMapDuplicateKeyCheck.inspect(duplicated));
  }

  @Test
  @Timeout(60)
  void aDupFreeBodyAlongsideTheInjectedOneStaysClean() {
    // A dup-free mint is accepted and stays clean; the duplicate one is rejected by the
    // production decoder (c50cbd6d4) and so counted as lenient-rejected.
    byte[] dupFree = mintBody("a1" + P1 + "a2 4141 01 4142 02"); // distinct asset keys
    byte[] duplicated = mintBody("a1" + P1 + "a2 4141 01 4141 02"); // duplicated asset key

    Result result = RejectDifferentialHarness.runBodies(List.of(dupFree, duplicated), CHECKS);

    assertEquals(1, result.bodiesSeen(), "only the dup-free body is accepted");
    assertEquals(1, result.lenientRejectedBodies(), "the duplicate-key body is decoder-rejected");
    assertEquals(List.of(), result.divergences(), "the accepted dup-free body stays clean");
    assertThrows(RuntimeException.class, () -> StrictMapDuplicateKeyCheck.inspect(duplicated));
  }

  @Test
  @Timeout(60)
  void aDuplicateInsideAnOutputValueIsRejectedByTheDecoder() {
    // The duplicate lives in an output value's multiasset, not the mint — proving the output-
    // navigation path reaches the same node-dup-rejecting decoder.
    byte[] duplicated =
        outputBody("a2 00 " + OUT_ADDR + " 01 82 1a000f4240 a1" + P1 + "a2 4141 01 4141 02");

    Result result = RejectDifferentialHarness.runBodies(List.of(duplicated), CHECKS);

    assertEquals(0, result.bodiesSeen(), "the production decoder rejects the output body");
    assertEquals(1, result.lenientRejectedBodies());
    assertEquals(0, result.divergenceCount(StrictMapDuplicateKeyCheck.ID));
    assertThrows(RuntimeException.class, () -> StrictMapDuplicateKeyCheck.inspect(duplicated));
  }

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
        "a strict dup-key check must not reject any transaction on settled history (0"
            + " false-rejects)");
  }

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
        "no strict dup-key check may false-reject any transaction across settled history");
  }

  // ────────────────────────── fixtures ──────────────────────────

  private static byte[] mintBody(String multiasset) {
    return hex(
        "a4"
            + "00 81 82 5820 0000000000000000000000000000000000000000000000000000000000000000 00"
            + "01 81 82 " + OUT_ADDR + " 1a000dbba0"
            + "02 1a000186a0"
            + "09"
            + multiasset);
  }

  private static byte[] outputBody(String outputMap) {
    return hex(
        "a3"
            + "00 81 82 5820 0000000000000000000000000000000000000000000000000000000000000000 00"
            + "01 81"
            + outputMap
            + "02 1a000186a0");
  }

  private static byte[] hex(String h) {
    return HexFormat.of().parseHex(h.replace(" ", ""));
  }

  private static byte[] readResource(String path) throws IOException {
    try (InputStream in = StrictMapDuplicateKeyCheckIT.class.getResourceAsStream(path)) {
      if (in == null) {
        throw new IOException("classpath resource not found: " + path);
      }
      return in.readAllBytes();
    }
  }
}
