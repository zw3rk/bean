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

import com.zw3rk.bean.cbor.CborException;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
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
 * The reject-differential gate for {@link StrictRedeemerTagCheck} (review workstream B2 / CBOR-02,
 * numeric/enum domain). Unlike the mint / donation checks, a redeemer lives in the {@code
 * witness_set}, not the {@code transaction_body}, so this check is <em>witness-set-centric</em> and
 * cannot reuse {@link RejectDifferentialHarness}'s body-centric {@code runConwayBlocks} / {@code
 * runBodies} engine (which is left unchanged). Instead the differential loop here decodes each
 * settled block with the production {@link ConwayBlockBody#decode} — whose success is itself the
 * lenient-accept evidence for every transaction's witness set (it calls {@link
 * ConwayTx#decodeWitnessSet} internally) — and runs the strict check alongside, recording a
 * divergence whenever the strict check throws where the lenient decoder accepted. It reuses the
 * harness's {@link RejectDifferentialHarness#readChunkBlocks} helper for the opt-in soak.
 *
 * <p>Two proofs, mirroring the mint template:
 *
 * <ul>
 *   <li><b>zero false-rejects over settled history</b> — the vendored real Preview Conway block
 *       (always present) and, when supplied, a full real ImmutableDB replay, both yield zero
 *       divergences; and
 *   <li><b>the strict check actually fires</b> — an injected witness set whose redeemer tag is
 *       {@code 2^32} throws in {@link StrictRedeemerTagCheck#inspect} standalone. Historically the
 *       lenient decoder accepted that vector (its {@code (int)} cast aliased it to {@code Spend =
 *       0}) and the harness recorded it as exactly one divergence; since the C-CRIT-01 fix the
 *       lenient {@link ConwayTx#decodeWitnessSet} reads the tag via {@code readSmallTag(5)} too,
 *       so the same vector is a <em>both-reject</em> — the injected tests now pin that agreement
 *       from both sides (lenient rejects, strict rejects, zero divergences).
 * </ul>
 *
 * <p>Source of soundness (why an out-of-enum tag is a genuine node reject, so the strict reader can
 * never false-reject settled history): cardano-ledger decodes the redeemer tag through a {@code
 * Word8} enum decoder ({@code Alonzo/TxWits.hs} {@code decCBORGroup} → {@code Alonzo/Scripts.hs}
 * {@code instance DecCBOR Tag} via {@code word8ToTag}), which fails on any value outside the enum,
 * and the Conway CDDL states the closed set {@code redeemer_tag = 0 / 1 / 2 / 3 / 4 / 5}. See
 * {@link StrictRedeemerTagCheck}.
 */
final class StrictRedeemerTagHarnessIT {

  // ────────────────────────── proof (b): zero over the settled corpus ──────────────────────────

  @Test
  @Timeout(60)
  void zeroDivergencesOverTheVendoredSettledBlock() throws IOException {
    byte[] block = readResource("/corpus/preview-conway-block-txs.cbor");
    RedeemerResult result = runOverBlocks(List.of(block));

    System.out.printf(
        "[reject-diff redeemer] vendored: conwayBlocks=%d witnessSets=%d divergences=%d%n",
        result.conwayBlocks, result.witnessSets, result.divergences.size());

    assertTrue(result.conwayBlocks > 0, "the vendored fixture is a Conway block");
    assertTrue(result.witnessSets > 0, "the vendored block carries at least one witness set");
    assertEquals(
        List.of(),
        result.divergences,
        "a strict redeemer-tag check must not reject any witness set on settled history (0"
            + " false-rejects)");
  }

  // ─────────────── proof (a): the strict check fires; the hot path agrees (C-CRIT-01) ──────────

  @Test
  @Timeout(60)
  void theAliasedRedeemerTagIsABothReject() {
    // A real-shape Conway witness_set whose single redeemer tag is 2^32 — one past the Word8 the
    // node decodes the tag as. Before the C-CRIT-01 fix bean's lenient decodeWitnessSet read it as
    // (int) 2^32 == 0 (Spend) and accepted, and this harness recorded exactly one divergence. The
    // hot path now reads the tag via readSmallTag(5) itself, so lenient and strict agree: both
    // reject, and a both-reject is outside the accepted set — no divergence by definition.
    byte[] aliased = redeemerWitnessSet("1b0000000100000000"); // tag = 2^32

    // The lenient hot path rejects the aliased tag (C-CRIT-01;
    // Regression_crit01_discriminant_uint64_alias covers every aliased-discriminant site).
    assertThrows(
        CborException.class,
        () -> ConwayTx.decodeWitnessSet(aliased),
        "the lenient decoder must reject the aliased-tag witness set since C-CRIT-01");
    // The strict monitor still fires on the raw bytes, independently of the lenient path.
    assertThrows(
        CborException.class,
        () -> StrictRedeemerTagCheck.inspect(aliased),
        "the strict check must reject the aliased tag standalone");

    RedeemerResult result = runOverWitnessSets(List.of(aliased));

    System.out.printf(
        "[reject-diff redeemer] injected: witnessSets=%d divergences=%d %s%n",
        result.witnessSets, result.divergences.size(), result.divergences);

    assertEquals(0, result.witnessSets, "a lenient-rejected witness set never enters the diff");
    assertEquals(List.of(), result.divergences, "both-reject => no divergence");
  }

  @Test
  @Timeout(60)
  void aValidTagAlongsideTheInjectedOneStaysClean() {
    // Confirms the gate distinguishes: a valid-tag witness set is lenient-accepted and
    // strict-clean, while the aliased one is a both-reject (lenient-rejected since C-CRIT-01, so
    // it never enters the accepted set) — neither all-pass nor all-fail.
    byte[] validTag = redeemerWitnessSet("00"); // tag 0 = Spend
    byte[] aliasedTag = redeemerWitnessSet("1b0000000100000000"); // tag = 2^32

    RedeemerResult result = runOverWitnessSets(List.of(validTag, aliasedTag));

    assertEquals(1, result.witnessSets, "only the valid-tag witness set is lenient-accepted");
    assertEquals(
        List.of(),
        result.divergences,
        "the valid tag is strict-clean and the aliased tag is a both-reject");
  }

  @Test
  @Timeout(60)
  void aLegacyArrayFormTagIsAlsoChecked() {
    // The legacy Alonzo list redeemer form must be navigated + tag-checked too: an aliased tag in
    // a [tag, index, data, ex_units] list element is rejected by BOTH readers — the lenient hot
    // path (C-CRIT-01) and the standalone strict check — so the harness sees a both-reject.
    byte[] aliasedLegacy = legacyRedeemerWitnessSet("1b0000000100000000");
    assertThrows(
        CborException.class,
        () -> ConwayTx.decodeWitnessSet(aliasedLegacy),
        "the lenient decoder must reject the legacy-form aliased tag since C-CRIT-01");
    assertThrows(
        CborException.class,
        () -> StrictRedeemerTagCheck.inspect(aliasedLegacy),
        "the strict check must reject the legacy-form aliased tag standalone");

    RedeemerResult result = runOverWitnessSets(List.of(aliasedLegacy));
    assertEquals(0, result.witnessSets, "a lenient-rejected witness set never enters the diff");
    assertEquals(List.of(), result.divergences, "both-reject => no divergence");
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

    RedeemerResult result = runOverBlocks(blocks);
    System.out.printf(
        "[reject-diff redeemer] immutable soak: conwayBlocks=%d witnessSets=%d divergences=%d%n",
        result.conwayBlocks, result.witnessSets, result.divergences.size());
    result.divergences.stream().limit(20).forEach(d -> System.out.println("  DIVERGENCE " + d));

    assertTrue(result.witnessSets > 0, "the soak replayed at least one settled witness set");
    assertEquals(
        List.of(),
        result.divergences,
        "no strict redeemer-tag check may false-reject any witness set across settled history");
  }

  // ────────────────────────── the witness-set differential engine ──────────────────────────

  /**
   * One recorded divergence: a witness set the strict check rejects but the lenient path accepts.
   */
  private record RedeemerDivergence(int blockIndex, int index, String reason) {}

  private record RedeemerResult(
      long conwayBlocks, long witnessSets, List<RedeemerDivergence> divergences) {}

  /**
   * Replay settled block bytes: decode each Conway block with the production {@link
   * ConwayBlockBody#decode} (lenient accept oracle) and run the strict redeemer-tag check on every
   * transaction's raw witness bytes.
   */
  private static RedeemerResult runOverBlocks(Iterable<byte[]> blocks) {
    List<RedeemerDivergence> divergences = new ArrayList<>();
    long conwayBlocks = 0;
    long witnessSets = 0;
    int blockIndex = -1;
    for (byte[] blk : blocks) {
      blockIndex++;
      BlockView view;
      try {
        view = BlockView.decode(blk);
      } catch (RuntimeException notABlock) {
        continue;
      }
      if (!view.isConway()) {
        continue;
      }
      ConwayBlockBody body;
      try {
        body = ConwayBlockBody.decode(view.bodySegments());
      } catch (RuntimeException lenientReject) {
        continue; // a settled block the production decoder rejects is a bean bug, not ours
      }
      conwayBlocks++;
      List<ConwayBlockBody.BlockTransaction> txs = body.transactions();
      for (int ti = 0; ti < txs.size(); ti++) {
        witnessSets++;
        inspect(txs.get(ti).witnessBytes(), blockIndex, ti, divergences);
      }
    }
    return new RedeemerResult(conwayBlocks, witnessSets, divergences);
  }

  /**
   * Run the strict check over a list of raw witness-set bytes: each is first put through the
   * production lenient {@link ConwayTx#decodeWitnessSet} (a set the lenient path rejects is not
   * part of the accepted set, so it is skipped — both reject ⇒ no divergence); only an accepted set
   * is handed to the strict check.
   */
  private static RedeemerResult runOverWitnessSets(List<byte[]> witnessSets) {
    List<RedeemerDivergence> divergences = new ArrayList<>();
    long seen = 0;
    for (int i = 0; i < witnessSets.size(); i++) {
      byte[] ws = witnessSets.get(i);
      try {
        ConwayTx.decodeWitnessSet(ws);
      } catch (RuntimeException lenientReject) {
        continue;
      }
      seen++;
      inspect(ws, -1, i, divergences);
    }
    return new RedeemerResult(0, seen, divergences);
  }

  private static void inspect(
      byte[] witnessBytes, int blockIndex, int index, List<RedeemerDivergence> out) {
    try {
      StrictRedeemerTagCheck.inspect(witnessBytes);
    } catch (RuntimeException strictReject) {
      out.add(
          new RedeemerDivergence(
              blockIndex,
              index,
              strictReject.getClass().getSimpleName() + ": " + strictReject.getMessage()));
    }
  }

  // ────────────────────────── fixtures ──────────────────────────

  /**
   * A minimal Conway {@code witness_set} carrying one redeemer in the <b>Conway map form</b>
   * ({@code { [tag, index] => [data, ex_units] }}) with the given encoded tag, a zero index, an
   * empty Constr datum, and zero ExUnits. The lenient decoder accepts the envelope, so only the tag
   * domain is under test.
   */
  private static byte[] redeemerWitnessSet(String tagHex) {
    return HexFormat.of()
        .parseHex(
            ("a1" // map(1)
                    + "05" // key 5 (redeemers)
                    + "a1" // map(1) — Conway map form
                    + "82 " // key: array(2) [tag, index]
                    + tagHex
                    + "00" // index = 0
                    + "82 " // value: array(2) [data, ex_units]
                    + "d87980" // data: 121([]) — an empty Constr (valid plutus_data)
                    + "82 00 00") // ex_units [mem=0, steps=0]
                .replace(" ", ""));
  }

  /**
   * As {@link #redeemerWitnessSet} but the <b>legacy Alonzo list form</b> ({@code [ [tag, index,
   * data, ex_units], ... ]}).
   */
  private static byte[] legacyRedeemerWitnessSet(String tagHex) {
    return HexFormat.of()
        .parseHex(
            ("a1" // map(1)
                    + "05" // key 5 (redeemers)
                    + "81" // array(1) — legacy list form
                    + "84 " // element: array(4) [tag, index, data, ex_units]
                    + tagHex
                    + "00" // index = 0
                    + "d87980" // data: 121([])
                    + "82 00 00") // ex_units [mem=0, steps=0]
                .replace(" ", ""));
  }

  private static byte[] readResource(String path) throws IOException {
    try (InputStream in = StrictRedeemerTagHarnessIT.class.getResourceAsStream(path)) {
      if (in == null) {
        throw new IOException("classpath resource not found: " + path);
      }
      return in.readAllBytes();
    }
  }
}
