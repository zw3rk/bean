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
package com.zw3rk.bean.network.protocols.blockfetch;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * w35-readiness action 3 (heal telemetry): upstream {@code ouroboros-consensus} removed the
 * on-arrival "LeiosWibble" repair in prototype-2026w35 (nfrisby's {@code 37ebad8}, "Undo the
 * LeiosWibble") — which makes bean's own accept-either ingress verify and serve-egress rewrite (the
 * SAME mechanism, kept because the live magic-164 chain is still mixed-convention — see the class
 * javadoc) <b>more lenient than the network it now talks to</b>. Before this change the heal fired
 * completely silently: no counter, no log line, so there was no way to tell whether — post
 * w35-rollout — bean is still healing real wire corruption or the class has gone extinct.
 *
 * <p>This is telemetry ONLY: it must not change any accept/reject/serve decision. Every assertion
 * below that a body is (or is not) accepted/healed is unchanged from the pre-existing behaviour
 * pinned by {@code Regression_dijkstra_nonseg_bodyhash_definite_txarray} and {@code
 * Regression_66035_dijkstra_nonseg_bodyhash_indefinite_committed}; this test only adds assertions
 * on the new counter and log line.
 */
final class DijkstraNonSegregatedBodyHealTelemetryTest {

  private static byte[] fakeTx(int i) {
    return new CborWriter().writeArrayHeader(1).writeUInt(i).toByteArray();
  }

  private static List<byte[]> fakeTxs(int n) {
    List<byte[]> txs = new ArrayList<>(n);
    for (int i = 0; i < n; i++) {
      txs.add(fakeTx(i));
    }
    return txs;
  }

  private static byte[] resource(String name) throws IOException {
    try (InputStream in =
        DijkstraNonSegregatedBodyHealTelemetryTest.class.getResourceAsStream("/leios/" + name)) {
      if (in == null) {
        throw new IllegalStateException("missing /leios/" + name);
      }
      return in.readAllBytes();
    }
  }

  /** Run {@code body} with {@code System.out} captured, restoring it afterwards. */
  private static String captureOut(Runnable body) {
    ByteArrayOutputStream buf = new ByteArrayOutputStream();
    PrintStream saved = System.out;
    try {
      System.setOut(new PrintStream(buf, true, StandardCharsets.UTF_8));
      body.run();
    } finally {
      System.setOut(saved);
    }
    return buf.toString(StandardCharsets.UTF_8);
  }

  /**
   * A definite-committed body (>23 txs, so DEFINITE/ENCODE_SEQ actually diverge) whose wire framing
   * was corrupted to indefinite — block 67555's class, synthesised the way {@code
   * Regression_199_n2c_localchainsync_bodyhash_healing} builds its fixture. The definite-rewrite
   * heal must fire to match it.
   */
  private static byte[] corruptedWireBody(List<byte[]> txs) {
    return DijkstraNonSegregatedBody.serialize(
        DijkstraNonSegregatedBody.Framing.ENCODE_SEQ,
        Optional.empty(),
        txs,
        Optional.empty(),
        Optional.empty());
  }

  private static byte[] committedHashFor(List<byte[]> txs) {
    byte[] definiteBody =
        DijkstraNonSegregatedBody.serialize(
            Optional.empty(), txs, Optional.empty(), Optional.empty());
    return Blake2b.hash256(definiteBody);
  }

  // ---- ingress accept-either verify (DijkstraNonSegregatedBody.bodyHashMatches)
  // ------------------

  @Test
  void bodyHashMatches_healFires_countsAndLogsOnce() throws IOException {
    List<byte[]> txs = fakeTxs(30);
    byte[] wireBody = corruptedWireBody(txs);
    byte[] committedHash = committedHashFor(txs);
    long before = DijkstraNonSegregatedBody.healFiredCount();

    boolean[] matched = new boolean[1];
    String out =
        captureOut(
            () -> matched[0] = DijkstraNonSegregatedBody.bodyHashMatches(wireBody, committedHash));

    assertTrue(
        matched[0], "accept-either must still accept the healable body (unchanged behaviour)");
    assertEquals(
        before + 1,
        DijkstraNonSegregatedBody.healFiredCount(),
        "the heal counter ticks exactly once");
    assertTrue(out.contains("HEAL"), "an INFO line documenting the heal is emitted: <" + out + ">");
  }

  @Test
  void bodyHashMatches_verbatimMatch_noHealNoLogNoCount() throws IOException {
    List<byte[]> txs = fakeTxs(30);
    // Verbatim already matches its own hash (no corruption) — the heal path must not fire.
    byte[] definiteBody =
        DijkstraNonSegregatedBody.serialize(
            Optional.empty(), txs, Optional.empty(), Optional.empty());
    byte[] committedHash = Blake2b.hash256(definiteBody);
    long before = DijkstraNonSegregatedBody.healFiredCount();

    boolean[] matched = new boolean[1];
    String out =
        captureOut(
            () ->
                matched[0] =
                    DijkstraNonSegregatedBody.bodyHashMatches(definiteBody, committedHash));

    assertTrue(matched[0]);
    assertEquals(
        before,
        DijkstraNonSegregatedBody.healFiredCount(),
        "a verbatim match must not tick the heal counter");
    assertEquals("", out, "a verbatim match must not log anything");
  }

  @Test
  void bodyHashMatches_genuinelyInvalid_noHealNoLogNoCount() {
    List<byte[]> txs = fakeTxs(30);
    byte[] wireBody = corruptedWireBody(txs);
    byte[] wrongHash = new byte[32];
    Arrays.fill(wrongHash, (byte) 0xAB);
    long before = DijkstraNonSegregatedBody.healFiredCount();

    boolean[] matched = new boolean[1];
    String out =
        captureOut(
            () -> matched[0] = DijkstraNonSegregatedBody.bodyHashMatches(wireBody, wrongHash));

    assertFalse(matched[0], "neither framing matches — must still be rejected (unchanged)");
    assertEquals(
        before,
        DijkstraNonSegregatedBody.healFiredCount(),
        "a rejection must not tick the heal counter");
    assertEquals("", out, "a rejection must not log a heal line");
  }

  // ---- serve-egress rewrite (DijkstraNonSegregatedBody.bodyMatchingCommitment, via
  // BlockView.canonicalBareBlock) -------------------------------------------------------------

  @Test
  void bodyMatchingCommitment_healFires_countsAndLogsOnce() throws IOException {
    List<byte[]> txs = fakeTxs(30);
    byte[] wireBody = corruptedWireBody(txs);
    byte[] committedHash = committedHashFor(txs);
    long before = DijkstraNonSegregatedBody.healFiredCount();

    byte[][] healed = new byte[1][];
    String out =
        captureOut(
            () ->
                healed[0] =
                    DijkstraNonSegregatedBody.bodyMatchingCommitment(wireBody, committedHash));

    assertArrayEquals(
        committedHash,
        Blake2b.hash256(healed[0]),
        "the healed body still hashes to the commitment");
    assertFalse(Arrays.equals(wireBody, healed[0]), "sanity: the body actually was rewritten");
    assertEquals(
        before + 1,
        DijkstraNonSegregatedBody.healFiredCount(),
        "the heal counter ticks exactly once");
    assertTrue(out.contains("HEAL"), "an INFO line documenting the heal is emitted: <" + out + ">");
  }

  @Test
  void bodyMatchingCommitment_alreadyMatching_noHealNoLogNoCount() {
    List<byte[]> txs = fakeTxs(30);
    byte[] definiteBody =
        DijkstraNonSegregatedBody.serialize(
            Optional.empty(), txs, Optional.empty(), Optional.empty());
    byte[] committedHash = Blake2b.hash256(definiteBody);
    long before = DijkstraNonSegregatedBody.healFiredCount();

    byte[][] served = new byte[1][];
    String out =
        captureOut(
            () ->
                served[0] =
                    DijkstraNonSegregatedBody.bodyMatchingCommitment(definiteBody, committedHash));

    assertArrayEquals(definiteBody, served[0], "an already-matching body is returned verbatim");
    assertEquals(before, DijkstraNonSegregatedBody.healFiredCount(), "no heal, no tick");
    assertEquals("", out, "no heal, no log line");
  }

  /** The real block-67555 fixture, routed through the production serve egress. */
  @Test
  void canonicalBareBlock_realFixture_healFires() throws IOException {
    byte[] bare = BlockView.unwrapFetchedBlock(resource("rb-67555-dijkstra-nonseg-330tx.cbor"));
    long before = DijkstraNonSegregatedBody.healFiredCount();

    byte[][] served = new byte[1][];
    String out = captureOut(() -> served[0] = BlockView.canonicalBareBlock(bare));

    assertFalse(Arrays.equals(bare, served[0]), "sanity: the real fixture really is healed");
    assertEquals(
        before + 1,
        DijkstraNonSegregatedBody.healFiredCount(),
        "BlockView.canonicalBareBlock's heal is observable through the shared counter");
    assertTrue(out.contains("HEAL"), "an INFO line documenting the heal is emitted: <" + out + ">");
  }

  /** Guard: a Conway block never touches the heal path at all. */
  @Test
  void canonicalBareBlock_conwayBlock_noHeal() throws IOException {
    byte[] bare = BlockView.unwrapFetchedBlock(resource("blk-17246-conway.cbor"));
    long before = DijkstraNonSegregatedBody.healFiredCount();

    String out = captureOut(() -> BlockView.canonicalBareBlock(bare));

    assertEquals(before, DijkstraNonSegregatedBody.healFiredCount());
    assertEquals("", out);
  }
}
