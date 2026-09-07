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
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * The one shared non-segregated Dijkstra {@code block_body} serializer + hash ({@link
 * DijkstraNonSegregatedBody}). Two consensus-critical properties:
 *
 * <ol>
 *   <li><b>Produce↔verify agreement</b> — the forge (serialize from parts) and the verifier
 *       (canonicalize a wire body) route through the same {@link
 *       DijkstraNonSegregatedBody#FRAMING}, so they compute the identical hash regardless of how a
 *       peer framed the wire tx array.
 *   <li><b>Byte-identical round-trip under the default</b> — a body whose tx array is already the
 *       default (definite) framing survives decode→re-encode unchanged, so bean's store/serve never
 *       corrupts a correctly-framed block (the decode→re-serialize→indefinite class of bug).
 * </ol>
 */
final class DijkstraNonSegregatedBodyTest {

  /** A synthetic "transaction": any opaque CBOR item (the codec never decodes a tx's interior). */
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

  /** A block_body with the tx array forced to a DEFINITE-length array (0x99 <count>). */
  private static byte[] definiteBody(List<byte[]> txs) {
    CborWriter w = new CborWriter().writeArrayHeader(4).writeNull().writeArrayHeader(txs.size());
    for (byte[] tx : txs) {
      w.writeEncoded(tx);
    }
    return w.writeNull().writeNull().toByteArray();
  }

  /** A block_body with the tx array forced to an INDEFINITE-length array (0x9f … 0xff). */
  private static byte[] indefiniteBody(List<byte[]> txs) {
    CborWriter w = new CborWriter().writeArrayHeader(4).writeNull().beginIndefiniteArray();
    for (byte[] tx : txs) {
      w.writeEncoded(tx);
    }
    return w.writeBreak().writeNull().writeNull().toByteArray();
  }

  // ---- the framing switch (both positions, without mutating the global default) ----

  @Test
  void framingSwitchLogic() {
    // DEFINITE is never indefinite, whatever the count.
    assertFalse(
        DijkstraNonSegregatedBody.usesIndefiniteTxArray(
            DijkstraNonSegregatedBody.Framing.DEFINITE, 0));
    assertFalse(
        DijkstraNonSegregatedBody.usesIndefiniteTxArray(
            DijkstraNonSegregatedBody.Framing.DEFINITE, 330));
    // ENCODE_SEQ mirrors cardano-ledger: definite ≤ 23, indefinite > 23.
    assertFalse(
        DijkstraNonSegregatedBody.usesIndefiniteTxArray(
            DijkstraNonSegregatedBody.Framing.ENCODE_SEQ, 23));
    assertTrue(
        DijkstraNonSegregatedBody.usesIndefiniteTxArray(
            DijkstraNonSegregatedBody.Framing.ENCODE_SEQ, 24));
    assertTrue(
        DijkstraNonSegregatedBody.usesIndefiniteTxArray(
            DijkstraNonSegregatedBody.Framing.ENCODE_SEQ, 330));
    // The default is the current-network-empirical definite convention.
    assertEquals(DijkstraNonSegregatedBody.Framing.DEFINITE, DijkstraNonSegregatedBody.FRAMING);
  }

  // ---- produce↔verify agreement (framing-agnostic) ----

  /** The forge's serialize(parts) and the verifier's hash of ANY wire framing agree. */
  @Test
  void produceAndVerifyAgreeRegardlessOfWireFraming() {
    List<byte[]> txs = fakeTxs(330); // > 23 so definite/indefinite framing actually differs
    byte[] produce =
        DijkstraNonSegregatedBody.serialize(
            Optional.empty(), txs, Optional.empty(), Optional.empty());
    byte[] expected = Blake2b.hash256(produce);
    // A verifier re-fetching the block hashes to the same value whether the peer framed the tx
    // array
    // definite or indefinite.
    assertArrayEquals(
        expected, DijkstraNonSegregatedBody.bodyHash(definiteBody(txs)), "definite wire");
    assertArrayEquals(
        expected, DijkstraNonSegregatedBody.bodyHash(indefiniteBody(txs)), "indefinite wire");
  }

  /** Under the default (DEFINITE) the definite/indefinite wire forms differ by exactly one byte. */
  @Test
  void oneBytePreimageDeltaUnderDefaultFraming() {
    List<byte[]> txs = fakeTxs(330);
    // definite tx-array header 0x99 01 4a (3 bytes) vs indefinite 0x9f + break 0xff (2 bytes).
    assertEquals(
        indefiniteBody(txs).length + 1,
        definiteBody(txs).length,
        "definite tx-array is one byte longer for a > 23-tx body");
    // serialize (default DEFINITE) emits the definite form.
    byte[] produce =
        DijkstraNonSegregatedBody.serialize(
            Optional.empty(), txs, Optional.empty(), Optional.empty());
    assertArrayEquals(definiteBody(txs), produce, "default framing is definite");
  }

  // ---- byte-identical round-trip (guards the store/serve decode→re-serialize corruption) ----

  /**
   * A definite-framed body (> 23 txs) survives canonicalize unchanged — no definite→indefinite
   * drift.
   */
  @Test
  void canonicalizeIsByteIdenticalOnDefaultFramedBody() {
    byte[] body = definiteBody(fakeTxs(300)); // > 23
    assertArrayEquals(
        body,
        DijkstraNonSegregatedBody.canonicalize(body),
        "a correctly (definite) framed body must re-serialize byte-identically");
  }

  /**
   * An indefinite wire body is re-framed to the default (definite) — the tolerated healing path.
   */
  @Test
  void canonicalizeReframesIndefiniteWireToDefault() {
    List<byte[]> txs = fakeTxs(50);
    assertArrayEquals(
        definiteBody(txs),
        DijkstraNonSegregatedBody.canonicalize(indefiniteBody(txs)),
        "an indefinite wire body re-frames to the default definite form");
  }

  /** The empty [nil,[],nil,nil] body (definite empty 0x80) is stable both ways. */
  @Test
  void emptyTransactionsBodyIsStable() {
    byte[] body =
        DijkstraNonSegregatedBody.serialize(
            Optional.empty(), List.of(), Optional.empty(), Optional.empty());
    assertArrayEquals(
        new byte[] {(byte) 0x84, (byte) 0xf6, (byte) 0x80, (byte) 0xf6, (byte) 0xf6}, body);
    assertArrayEquals(body, DijkstraNonSegregatedBody.canonicalize(body));
  }

  /** Present (non-nil) cert / invalid-set fields are spliced verbatim on both paths. */
  @Test
  void presentFieldsPreservedVerbatim() {
    byte[] invalid = new CborWriter().writeTag(258).writeArrayHeader(1).writeUInt(0).toByteArray();
    byte[] leios = new CborWriter().writeArrayHeader(2).writeUInt(1).writeUInt(2).toByteArray();
    byte[] produce =
        DijkstraNonSegregatedBody.serialize(
            Optional.of(invalid), fakeTxs(5), Optional.of(leios), Optional.empty());
    // Build the matching indefinite wire form with the same present fields.
    CborWriter w =
        new CborWriter().writeArrayHeader(4).writeEncoded(invalid).beginIndefiniteArray();
    for (byte[] tx : fakeTxs(5)) {
      w.writeEncoded(tx);
    }
    byte[] wire = w.writeBreak().writeEncoded(leios).writeNull().toByteArray();
    assertArrayEquals(
        Blake2b.hash256(produce),
        DijkstraNonSegregatedBody.bodyHash(wire),
        "present invalid-set + leios cert round-trip identically");
  }

  // ---- accept-either verify (the DEFAULT): verbatim OR definite-rewrite (#199) ----

  /**
   * (1) An INDEFINITE-committed body — the header commits {@code Blake2b256(verbatim indefinite
   * body)} (block 66035's class) — verifies via the verbatim framing. This is the case the
   * definite-only fix REJECTED.
   */
  @Test
  void acceptEitherMatchesIndefiniteCommitted() {
    List<byte[]> txs = fakeTxs(330); // > 23 so definite/indefinite differ
    byte[] wire = indefiniteBody(txs);
    byte[] committed = Blake2b.hash256(wire); // committed == verbatim (indefinite) hash
    assertTrue(
        DijkstraNonSegregatedBody.bodyHashMatches(wire, committed), "verbatim framing matches");
    // The definite-only recomputation would NOT match — proving accept-either is required.
    assertFalse(
        java.util.Arrays.equals(DijkstraNonSegregatedBody.bodyHash(wire), committed),
        "definite canonicalisation cannot reproduce an indefinite-committed hash");
  }

  /** (2) A DEFINITE-committed body received definite verifies via the verbatim framing. */
  @Test
  void acceptEitherMatchesDefiniteCommittedReceivedDefinite() {
    List<byte[]> txs = fakeTxs(330);
    byte[] wire = definiteBody(txs);
    byte[] committed = Blake2b.hash256(wire);
    assertTrue(DijkstraNonSegregatedBody.bodyHashMatches(wire, committed), "verbatim matches");
  }

  /**
   * (3) A DEFINITE-committed body whose wire tx-seq was corrupted to indefinite (block 67555's
   * class) verifies via the definite-rewrite fallback.
   */
  @Test
  void acceptEitherMatchesDefiniteCommittedReceivedIndefinite() {
    List<byte[]> txs = fakeTxs(330);
    byte[] committed = Blake2b.hash256(definiteBody(txs)); // header committed the definite hash
    byte[] wire = indefiniteBody(txs); // but the wire reframed it indefinite
    assertTrue(
        DijkstraNonSegregatedBody.bodyHashMatches(wire, committed),
        "definite-rewrite fallback matches the definite-committed hash");
  }

  /**
   * (4) A body that hashes under NEITHER framing to the committed hash is REJECTED (no
   * over-accept).
   */
  @Test
  void acceptEitherRejectsGenuinelyInvalidBody() {
    byte[] wire = indefiniteBody(fakeTxs(330));
    byte[] wrong = new byte[32];
    java.util.Arrays.fill(wrong, (byte) 0x11);
    assertFalse(
        DijkstraNonSegregatedBody.bodyHashMatches(wire, wrong),
        "neither verbatim nor definite framing matches — reject");
  }

  // ---- serve/store: bodyMatchingCommitment returns the framing the header committed ----

  /**
   * An indefinite-committed body is preserved VERBATIM (rewriting it would break 66035's class).
   */
  @Test
  void bodyMatchingCommitmentPreservesIndefiniteCommittedVerbatim() {
    byte[] wire = indefiniteBody(fakeTxs(330));
    byte[] committed = Blake2b.hash256(wire);
    assertArrayEquals(
        wire,
        DijkstraNonSegregatedBody.bodyMatchingCommitment(wire, committed),
        "verbatim already matches — serve/store unchanged");
  }

  /**
   * A definite-committed body reframed indefinite on the wire is healed to definite (67555's
   * class).
   */
  @Test
  void bodyMatchingCommitmentHealsDefiniteCommittedToDefinite() {
    List<byte[]> txs = fakeTxs(330);
    byte[] committed = Blake2b.hash256(definiteBody(txs));
    byte[] wire = indefiniteBody(txs);
    assertArrayEquals(
        definiteBody(txs),
        DijkstraNonSegregatedBody.bodyMatchingCommitment(wire, committed),
        "healed to the definite framing the header committed");
  }

  /** An unreconcilable body (neither framing matches) is left verbatim — fail closed. */
  @Test
  void bodyMatchingCommitmentLeavesUnreconcilableVerbatim() {
    byte[] wire = indefiniteBody(fakeTxs(330));
    byte[] wrong = new byte[32];
    assertArrayEquals(
        wire,
        DijkstraNonSegregatedBody.bodyMatchingCommitment(wire, wrong),
        "neither framing reconciles — leave untouched (a downstream verifier rejects it)");
  }

  // ---- negative ----

  /**
   * A body that is neither generation's non-segregated shape is hashed VERBATIM (fail closed).
   * (Arity 3 used to be the alien shape here; it is now the {@code prototype-2026w36} body, so the
   * unrecognised cases are an alien ARITY and a body whose arity matches but whose fields do not.)
   */
  @Test
  void unrecognisedBodyShapeIsHashedVerbatim() {
    byte[] alienArity =
        new CborWriter()
            .writeArrayHeader(5)
            .writeNull()
            .writeArrayHeader(0)
            .writeNull()
            .writeNull()
            .writeNull()
            .toByteArray();
    assertArrayEquals(
        alienArity,
        DijkstraNonSegregatedBody.canonicalize(alienArity),
        "an unrecognised shape must not be silently normalised");
    assertArrayEquals(
        Blake2b.hash256(alienArity),
        DijkstraNonSegregatedBody.bodyHash(alienArity),
        "fail-closed: hash the verbatim bytes (will simply not match a real header)");

    // w36 arity, but the transactions slot is nil rather than an array.
    byte[] malformedW36 =
        new CborWriter().writeArrayHeader(3).writeNull().writeNull().writeNull().toByteArray();
    assertArrayEquals(
        malformedW36,
        DijkstraNonSegregatedBody.canonicalize(malformedW36),
        "a body that cannot be read is hashed verbatim, never thrown out of the preimage");
    assertArrayEquals(
        Blake2b.hash256(malformedW36), DijkstraNonSegregatedBody.bodyHash(malformedW36));
  }
}
