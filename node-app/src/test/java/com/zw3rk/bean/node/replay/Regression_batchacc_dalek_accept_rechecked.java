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
package com.zw3rk.bean.node.replay;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import com.zw3rk.bean.ledger.conway.Witnessing;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * C-BATCHACC: a chunk that ed25519-dalek's {@code verify_batch} accepts must still get libsodium's
 * verdict. dalek's batch runs no small-order or canonical-encoding checks, so it accepts signatures
 * libsodium (and so cardano-node) rejects. The negative case is the smallest such signature; the
 * positive case is every real vkey witness in the repository's block fixtures. Gated on the {@code
 * libed25519batch} cdylib, like {@link DalekBatchVerifierTest}.
 */
final class Regression_batchacc_dalek_accept_rechecked {

  private static MultiEraReplay.BatchVerifier dalek;

  @BeforeAll
  static void requireNativeLib() {
    String p = System.getProperty("cardano.bean.libed25519batch.path");
    assumeTrue(
        p != null && Files.isRegularFile(Path.of(p)),
        "libed25519batch not built — skipping the dalek re-check regression");
    dalek = DalekBatchVerifier.create().orElse(null);
    assumeTrue(dalek != null, "dalek batch verifier could not load");
  }

  /** Public key = identity (order 1), R = identity, S = 0: dalek's equation holds trivially. */
  private static Witnessing.VkeyVerification smallOrderForgery() {
    byte[] identity = new byte[32];
    identity[0] = 1;
    byte[] sig = new byte[64];
    System.arraycopy(identity, 0, sig, 0, 32);
    byte[] msg = new byte[32];
    msg[0] = 42;
    return new Witnessing.VkeyVerification(identity, msg, sig);
  }

  @Test
  void smallOrderForgeryIsRejected() {
    Witnessing.VkeyVerification forged = smallOrderForgery();
    assertFalse(
        Ed25519.verify(forged.vkey(), forged.message(), forged.signature()),
        "libsodium rejects the small-order key");
    assertFalse(dalek.allValid(List.of(forged)), "a dalek accept must not override libsodium");
  }

  @Test
  void smallOrderForgeryIsRejectedInsideAFullChunkOfValidSignatures() {
    Random rnd = new Random(7);
    List<Witnessing.VkeyVerification> v = new ArrayList<>();
    for (int i = 0; i < 511; i++) {
      byte[] secret = new byte[32];
      rnd.nextBytes(secret);
      byte[] msg = new byte[32];
      rnd.nextBytes(msg);
      v.add(
          new Witnessing.VkeyVerification(
              Ed25519.derivePublicKey(secret), msg, Ed25519.sign(secret, msg)));
    }
    v.add(300, smallOrderForgery());
    assertFalse(dalek.allValid(v));
  }

  /** The segregated real blocks that carry vkey witnesses (Babbage: 10, Conway: 1). */
  @ParameterizedTest
  @ValueSource(
      strings = {
        "/block/preview-babbage-block-invalid.cbor",
        "/block/preview-conway-block-txs.cbor"
      })
  void everyRealWitnessIsStillAccepted(String fixture) throws IOException {
    assertAcceptedByBoth(
        fixture,
        Witnessing.flattenVkeyVerifications(MultiEraReplay.witnessBatchOfBlock(read(fixture))));
  }

  /** The real 330-transaction magic-164 Dijkstra block (non-segregated body). */
  @Test
  void everyWitnessOfTheReal330TransactionDijkstraBlockIsStillAccepted() throws IOException {
    String fixture = "/leios/rb-67555-dijkstra-nonseg-330tx.cbor";
    BlockView view = BlockView.decode(read(fixture));
    List<Witnessing.VkeyVerification> v = new ArrayList<>();
    for (ConwayBlockBody.BlockTransaction tx :
        ConwayBlockBody.decodeNonSegregated(view.bodySegments().get(0)).transactions()) {
      byte[] txId = Blake2b.hash256(tx.bodyBytes()); // the id is the hash of the raw body bytes
      for (WitnessSet.VkeyWitness w : tx.witnessSet().vkeyWitnesses()) {
        v.add(new Witnessing.VkeyVerification(w.vkey(), txId, w.signature()));
      }
    }
    assertAcceptedByBoth(fixture, v);
  }

  private static void assertAcceptedByBoth(String fixture, List<Witnessing.VkeyVerification> v) {
    assertFalse(v.isEmpty(), fixture + " must carry vkey witnesses");
    assertTrue(
        v.stream().allMatch(w -> Ed25519.verify(w.vkey(), w.message(), w.signature())),
        "libsodium accepts every witness of the real fixture " + fixture);
    assertEquals(true, dalek.allValid(v), fixture + " (" + v.size() + " witnesses)");
  }

  private static byte[] read(String resource) throws IOException {
    try (InputStream in =
        Regression_batchacc_dalek_accept_rechecked.class.getResourceAsStream(resource)) {
      assertTrue(in != null, "missing fixture " + resource);
      return in.readAllBytes();
    }
  }
}
