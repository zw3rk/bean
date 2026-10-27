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
package com.zw3rk.bean.ledger.dijkstra;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;

/**
 * The <b>unit-level CDDL/golden drift detector</b> (M9.2 P0, {@code
 * lode/plan/m9.2-authoritative-leios-eb-validation.md} §3.4). The M9.2 seam confines the fragile
 * Dijkstra spec behind {@link PinnedCddl}; a spec bump that re-vendors the CDDL (or the golden tx)
 * without also bumping the pinned sha — or bumps the sha without re-vendoring — is a <b>stale
 * pin</b> and must fail closed here, at disk speed in CI, rather than diverge silently on the wire.
 *
 * <p>The mechanism is a sha-256 equality between the pinned constant ({@link
 * PinnedCddl#CDDL_SHA256} / {@link PinnedCddl#GOLDEN_TX_SHA256}) and the actual vendored artifact
 * ({@code /golden/dijkstra.cddl} and {@code /golden/dijkstra-tx.cbor}, both ported byte-for-byte
 * from {@code input-output-hk/cardano-ledger @ }{@link PinnedCddl#COMMIT}, Apache-2.0). The
 * positive tests guard against a stale pin; the negative test proves the detector actually
 * <em>fires</em> on drift (a single mutated byte is rejected).
 */
final class PinnedCddlDriftTest {

  private static byte[] resource(String path) {
    try (var in = PinnedCddlDriftTest.class.getResourceAsStream(path)) {
      if (in == null) {
        throw new IllegalStateException("missing test resource " + path);
      }
      return in.readAllBytes();
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private static String sha256(byte[] bytes) {
    try {
      return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  @Test
  void vendoredCddlMatchesThePinnedSha() {
    // The vendored dijkstra.cddl is the exact artifact the validator is pinned against; its sha-256
    // MUST equal PinnedCddl.CDDL_SHA256. If a re-pin re-vendors the CDDL without bumping the sha
    // (or
    // vice versa), this goes red — the stale-pin gate.
    byte[] cddl = resource("/golden/dijkstra.cddl");
    assertEquals(
        PinnedCddl.CDDL_SHA256,
        sha256(cddl),
        "vendored dijkstra.cddl sha must equal the pinned CDDL sha (else the pin is stale)");
    assertTrue(PinnedCddl.matchesCddl(cddl), "the drift detector accepts the pinned CDDL bytes");
  }

  @Test
  void aMutatedCddlIsDetectedAsDrifted() {
    // Prove the detector actually distinguishes drift: flip a single byte of the pinned CDDL and it
    // must be rejected. This is the "the spec moved" scenario converted into a caught failure.
    byte[] cddl = resource("/golden/dijkstra.cddl");
    byte[] mutated = cddl.clone();
    mutated[mutated.length / 2] ^= 0x01; // one flipped bit somewhere in the middle
    assertFalse(
        PinnedCddl.matchesCddl(mutated),
        "a mutated CDDL must NOT match the pinned sha (the detector fires on drift)");
    assertFalse(
        PinnedCddl.CDDL_SHA256.equals(sha256(mutated)), "the mutated sha differs from the pin");
  }

  @Test
  void goldenTxIsAtThePinnedRevision() {
    // The ported positive vector (golden tx.cbor) is provenance-pinned by sha too, so a silent
    // swap for a different-revision golden is caught. It is also byte-identical across the
    // 29c7e30 -> 9edd1c664 bump (the tx grammar is stable), which is why the port did not change
    // it.
    byte[] tx = resource("/golden/dijkstra-tx.cbor");
    assertEquals(
        PinnedCddl.GOLDEN_TX_SHA256,
        sha256(tx),
        "golden dijkstra-tx.cbor sha must equal the pinned golden sha");
    // and it still decodes cleanly at the pin (the positive vector, cross-referenced from
    // DijkstraTxTest#decodesUpstreamGoldenTransaction).
    assertTrue(
        DijkstraTx.decodeTransaction(tx, LeiosPrototype.W42).valid(),
        "the pinned golden tx decodes and is a valid standalone Dijkstra transaction");
  }
}
