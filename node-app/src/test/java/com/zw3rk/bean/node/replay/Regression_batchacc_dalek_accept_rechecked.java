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

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import com.zw3rk.bean.ledger.conway.Witnessing;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * C-BATCHACC: the replay and bulk-sync witness pass ({@link MultiEraReplay#verifyWitnessBatch})
 * gives libsodium's verdict, signature by signature. It used to run ed25519-dalek's batch verifier,
 * which accepts signatures libsodium (and so cardano-node) rejects; that path is removed. The
 * negative case is the smallest such signature; the positive case is every real vkey witness in the
 * repository's block fixtures.
 */
final class Regression_batchacc_dalek_accept_rechecked {

  private static final String CONWAY_FIXTURE = "/block/preview-conway-block-txs.cbor";

  /**
   * Public key = identity (order 1), R = identity, S = 0: dalek's batch equation holds trivially.
   */
  private static WitnessSet.VkeyWitness smallOrderForgery() {
    byte[] identity = new byte[32];
    identity[0] = 1;
    byte[] sig = new byte[64];
    System.arraycopy(identity, 0, sig, 0, 32);
    return new WitnessSet.VkeyWitness(identity, sig);
  }

  /** A real transaction carrying the forged witness (the forgery signs any message). */
  private static Witnessing.TxWitnesses forgedTx() throws IOException {
    Witnessing.TxWitnesses real = MultiEraReplay.witnessBatchOfBlock(read(CONWAY_FIXTURE)).get(0);
    return new Witnessing.TxWitnesses(real.tx(), new WitnessSet(List.of(smallOrderForgery())));
  }

  @Test
  void smallOrderForgeryIsRejected() throws IOException {
    WitnessSet.VkeyWitness forged = smallOrderForgery();
    assertFalse(
        Ed25519.verify(forged.vkey(), new byte[32], forged.signature()),
        "the Ed25519 backend rejects the small-order key");
    assertFalse(MultiEraReplay.verifyWitnessBatch(List.of(forgedTx())));
  }

  @Test
  void smallOrderForgeryIsRejectedAmongRealWitnesses() throws IOException {
    List<Witnessing.TxWitnesses> batch =
        new ArrayList<>(
            MultiEraReplay.witnessBatchOfBlock(read("/block/preview-babbage-block-invalid.cbor")));
    batch.add(batch.size() / 2, forgedTx());
    assertFalse(MultiEraReplay.verifyWitnessBatch(batch));
  }

  /** The segregated real blocks that carry vkey witnesses (Babbage: 10, Conway: 1). */
  @ParameterizedTest
  @ValueSource(strings = {"/block/preview-babbage-block-invalid.cbor", CONWAY_FIXTURE})
  void everyRealWitnessIsStillAccepted(String fixture) throws IOException {
    List<Witnessing.TxWitnesses> batch = MultiEraReplay.witnessBatchOfBlock(read(fixture));
    assertFalse(Witnessing.flattenVkeyVerifications(batch).isEmpty(), fixture + " has witnesses");
    assertTrue(MultiEraReplay.verifyWitnessBatch(batch), fixture);
  }

  /**
   * The real 330-transaction magic-164 Dijkstra block (non-segregated body). The replay's segwit
   * decoder cannot read this shape, so its witnesses are checked on the same per-signature verify
   * directly, each against the hash of its raw transaction body.
   */
  @Test
  void everyWitnessOfTheReal330TransactionDijkstraBlockIsStillAccepted() throws IOException {
    BlockView view = BlockView.decode(read("/leios/rb-67555-dijkstra-nonseg-330tx.cbor"));
    int checked = 0;
    for (ConwayBlockBody.BlockTransaction tx :
        ConwayBlockBody.decodeNonSegregated(view.bodySegments().get(0)).transactions()) {
      byte[] txId = Blake2b.hash256(tx.bodyBytes());
      for (WitnessSet.VkeyWitness w : tx.witnessSet().vkeyWitnesses()) {
        assertTrue(Ed25519.verify(w.vkey(), txId, w.signature()), "witness " + checked);
        checked++;
      }
    }
    assertTrue(checked > 0, "the fixture carries vkey witnesses");
  }

  private static byte[] read(String resource) throws IOException {
    try (InputStream in =
        Regression_batchacc_dalek_accept_rechecked.class.getResourceAsStream(resource)) {
      assertTrue(in != null, "missing fixture " + resource);
      return in.readAllBytes();
    }
  }
}
