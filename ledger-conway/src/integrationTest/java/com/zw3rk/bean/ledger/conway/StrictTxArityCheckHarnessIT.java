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

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody.BlockTransaction;
import com.zw3rk.bean.ledger.conway.RejectDifferentialHarness.Check;
import com.zw3rk.bean.ledger.conway.RejectDifferentialHarness.Divergence;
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
 * Drives the reject-differential discipline for the {@link StrictTxArityCheck} monitor (review
 * workstream B5 / CBOR-05) over <b>real settled Conway transactions</b>, giving the same two proofs
 * the harness gives any B-check.
 *
 * <h2>Corpus adaptation — why envelopes are reconstructed</h2>
 *
 * <p>{@link RejectDifferentialHarness}'s {@link Check} contract inspects a raw {@code
 * transaction_body}, and its settled corpus is exactly that: bodies extracted from settled blocks.
 * But B5 is about the <b>standalone-tx envelope</b> {@code [body, wits, is_valid, aux/null]} — the
 * {@code toCBORForMempoolSubmission} shape N2C / direct-mempool callers submit and {@link
 * ConwayTx#decodeTransaction} decodes. That envelope is a <em>mempool/wire</em> format; it is
 * <b>never persisted</b> (a block stores the segregated-witness parallel arrays, not per-tx
 * envelopes), so no settled corpus contains it directly. We therefore <b>reconstruct</b> each
 * settled transaction's canonical envelope from the very components {@link ConwayBlockBody} decoded
 * out of the block ({@link BlockTransaction#bodyBytes()}, {@link BlockTransaction#witnessBytes()},
 * {@link BlockTransaction#valid()}, {@link BlockTransaction#auxBytes()}) — byte-for-byte the {@code
 * encodeListLen 4 <> body <> wits <> is_valid <> (aux/null)} the node emits — and run the arity
 * check over those. Every reconstruction is thus a genuine settled transaction in its
 * wire-submission form.
 *
 * <p>Because this check needs the <em>envelope</em> decoder as its accept oracle (not the {@code
 * transaction_body} decoder the shared engine uses), the replay loop is a small local {@link
 * #runEnvelopes} built on the harness's own {@link Check} / {@link Divergence} types — it does not
 * modify the shared {@link RejectDifferentialHarness}, and it registers only this check.
 *
 * <ul>
 *   <li><b>zero false-rejects over settled history</b> — every reconstructed settled envelope is
 *       accepted by the lenient {@link ConwayTx#decodeTransaction} <em>and</em> the strict check,
 *       so the divergence list is empty; and
 *   <li><b>an over-declared envelope is refused</b> — an injected declared-longer envelope ({@code
 *       0x85} wrapping four parts) was originally lenient-accepted and flagged as one divergence.
 *       Since f530a0083 (D-ENV-CONWAYTX, one upstream envelope grammar; record size must be 3 or 4,
 *       first enforced in consensus by 2da73c4ce) {@link ConwayTx#decodeTransaction} rejects it
 *       itself ({@code TxEnvelope.read}, intended per the OWNER rule that any tx decode error
 *       refuses the block), so decoder rejection supersedes the monitor for this input.
 *       Non-vacuity of the check is kept by driving it directly on the same bytes.
 * </ul>
 */
final class StrictTxArityCheckHarnessIT {

  /**
   * A 29-byte testnet enterprise address ({@code 0x60}, zero key hash) as CBOR bytes: an output
   * address the decoder can read (HC2 refuses the 1-byte {@code 41 00} these fixtures carried).
   */
  private static final String OUT_ADDR = "581d60" + "00".repeat(28);

  /** The B5 check registered into the (local) envelope replay — only this check. */
  private static final List<Check> CHECKS =
      List.of(Check.of(StrictTxArityCheck.ID, StrictTxArityCheck::inspect));

  // ────────────────────────── proof (b): zero over the settled corpus ──────────────────────────

  @Test
  @Timeout(60)
  void zeroDivergencesOverReconstructedSettledEnvelopes() throws IOException {
    List<byte[]> envelopes =
        reconstructEnvelopes(readResource("/corpus/preview-conway-block-txs.cbor"));

    List<Divergence> divergences = runEnvelopes(envelopes, CHECKS);

    System.out.printf(
        "[b5-arity] vendored: envelopes=%d divergences=%d%n", envelopes.size(), divergences.size());

    assertTrue(envelopes.size() > 0, "the vendored block reconstructs at least one tx envelope");
    assertEquals(
        List.of(),
        divergences,
        "the arity check must not reject any settled transaction's envelope (0 false-rejects)");
  }

  // ────────────────────────── proof (a): the monitor detects a divergence ──────────────────────

  @Test
  @Timeout(60)
  void aDeclaredLongerEnvelopeIsRejectedByTheDecoder() {
    // A real-shape Conway envelope whose array header over-declares its length: 0x85 ("array of 5")
    // carrying only the four real parts. decodeTransaction rejects it (TxEnvelope.read, n=5 out of
    // the [3,4] band), so it never reaches the monitor; the check, driven directly, also fires.
    byte[] declaredLonger =
        HexFormat.of()
            .parseHex(
                ("85"
                        + "a3"
                        + "  00 81 82 5820"
                        + "  0000000000000000000000000000000000000000000000000000000000000000 00"
                        + "  01 81 82 " + OUT_ADDR + " 1a000dbba0"
                        + "  02 1a000186a0"
                        + "a0" //  empty witness set
                        + "f5" //  is_valid = true
                        + "f6") //  aux = null
                    .replace(" ", ""));

    List<Divergence> divergences = runEnvelopes(List.of(declaredLonger), CHECKS);

    System.out.printf("[b5-arity] injected: divergences=%d %s%n", divergences.size(), divergences);

    assertThrows(
        RuntimeException.class,
        () -> ConwayTx.decodeTransaction(declaredLonger),
        "the production envelope decoder rejects the over-declared envelope");
    assertEquals(List.of(), divergences, "decoder-rejected, so it never reaches the monitor");
    assertThrows(RuntimeException.class, () -> StrictTxArityCheck.inspect(declaredLonger));
  }

  // ────────────────────────── the full settled soak (opt-in) ──────────────────────────

  /**
   * The full reject-differential soak: reconstruct the standalone-tx envelope of <em>every</em>
   * settled Conway transaction in a real ImmutableDB and assert the arity check never fires. Opt-in
   * — set {@code -Dcardano.bean.strictdiff.immutable=<dir>} (and optionally {@code
   * -Dcardano.bean.strictdiff.chunks=<n>}); skipped when absent so CI stays on the vendored block.
   * This is the disk-speed synthesis of a live zero-false-reject soak — reproducible in CI rather
   * than a one-off operational result — over far more transactions than the thin vendored fixture.
   */
  @Test
  @Timeout(600)
  void zeroDivergencesOverARealImmutableDb() throws IOException {
    Path immutable =
        Path.of(System.getProperty("cardano.bean.strictdiff.immutable", "/nonexistent"));
    Assumptions.assumeTrue(
        Files.isDirectory(immutable),
        "settled ImmutableDB absent (set -Dcardano.bean.strictdiff.immutable=<dir> to run the"
            + " soak)");

    List<byte[]> envelopes = new ArrayList<>();
    try (Stream<Path> chunks = Files.list(immutable)) {
      List<Path> chunkFiles =
          chunks
              .filter(p -> p.getFileName().toString().endsWith(".chunk"))
              .sorted(Comparator.comparing(p -> p.getFileName().toString()))
              .limit(Integer.getInteger("cardano.bean.strictdiff.chunks", 200))
              .toList();
      Assumptions.assumeTrue(!chunkFiles.isEmpty(), "no .chunk files under " + immutable);
      for (Path chunk : chunkFiles) {
        for (byte[] blk : RejectDifferentialHarness.readChunkBlocks(Files.readAllBytes(chunk))) {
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
          for (BlockTransaction tx : body.transactions()) {
            envelopes.add(reconstructEnvelope(tx));
          }
        }
      }
    }

    List<Divergence> divergences = runEnvelopes(envelopes, CHECKS);
    System.out.printf(
        "[b5-arity] immutable soak: envelopes=%d divergences=%d%n",
        envelopes.size(), divergences.size());
    divergences.stream().limit(20).forEach(d -> System.out.println("  DIVERGENCE " + d));

    assertTrue(envelopes.size() > 0, "the soak reconstructed at least one settled Conway envelope");
    assertEquals(
        List.of(),
        divergences,
        "the arity check must not false-reject any transaction envelope across settled history");
  }

  // ────────────────────────── envelope replay engine (local — envelope oracle) ──────────────────

  /**
   * Replay a list of standalone-tx envelopes, mirroring {@link RejectDifferentialHarness#runBodies}
   * but with {@link ConwayTx#decodeTransaction} (the envelope decoder) as the accept oracle: an
   * envelope the lenient decoder rejects is not part of the accepted set and is skipped (both
   * reject ⇒ no divergence); only a lenient-accepted envelope is handed to the strict checks, so a
   * recorded divergence is always a genuine accept-vs-reject split.
   */
  private static List<Divergence> runEnvelopes(List<byte[]> envelopes, List<Check> checks) {
    List<Divergence> divergences = new ArrayList<>();
    for (int i = 0; i < envelopes.size(); i++) {
      byte[] env = envelopes.get(i);
      try {
        ConwayTx.decodeTransaction(env); // production lenient envelope decode = the accept oracle
      } catch (RuntimeException lenientReject) {
        continue; // lenient also rejects ⇒ not a divergence
      }
      for (Check check : checks) {
        try {
          check.inspect(env);
        } catch (RuntimeException strictReject) {
          divergences.add(
              new Divergence(
                  check.id(),
                  -1,
                  i,
                  "",
                  strictReject.getClass().getSimpleName() + ": " + strictReject.getMessage()));
        }
      }
    }
    return divergences;
  }

  // ────────────────────────── corpus reconstruction ──────────────────────────

  /**
   * Reconstruct each settled transaction's canonical standalone-tx envelope from a vendored settled
   * Conway block. {@link ConwayBlockBody} decodes the block's segregated-witness parts; each {@link
   * BlockTransaction} is re-serialized as {@code encodeListLen 4 <> body <> wits <> is_valid <>
   * (aux/null)} — the Conway {@code toCBORForMempoolSubmission} shape.
   */
  private static List<byte[]> reconstructEnvelopes(byte[] block) {
    BlockView view = BlockView.decode(block);
    assertTrue(view.isConway(), "the vendored fixture is a Conway block");
    ConwayBlockBody body = ConwayBlockBody.decode(view.bodySegments());
    List<byte[]> envelopes = new ArrayList<>();
    for (BlockTransaction tx : body.transactions()) {
      envelopes.add(reconstructEnvelope(tx));
    }
    return envelopes;
  }

  /**
   * Re-serialize one settled transaction as its canonical Conway standalone-tx envelope {@code
   * encodeListLen 4 <> body <> wits <> is_valid <> (aux/null)} (the {@code
   * toCBORForMempoolSubmission} shape), from the raw component bytes {@link ConwayBlockBody}
   * preserved.
   */
  private static byte[] reconstructEnvelope(BlockTransaction tx) {
    CborWriter w =
        new CborWriter()
            .writeArrayHeader(4)
            .writeEncoded(tx.bodyBytes())
            .writeEncoded(tx.witnessBytes())
            .writeBool(tx.valid());
    if (tx.auxBytes() != null) {
      w.writeEncoded(tx.auxBytes());
    } else {
      w.writeNull();
    }
    return w.toByteArray();
  }

  private static byte[] readResource(String path) throws IOException {
    try (InputStream in = StrictTxArityCheckHarnessIT.class.getResourceAsStream(path)) {
      if (in == null) {
        throw new IOException("classpath resource not found: " + path);
      }
      return in.readAllBytes();
    }
  }
}
