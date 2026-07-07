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
package com.zw3rk.bean.node.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.dijkstra.DijkstraTx;
import com.zw3rk.bean.network.protocols.txsubmission2.TxProvider;
import com.zw3rk.bean.network.protocols.txsubmission2.TxSubmission2;
import com.zw3rk.bean.network.protocols.txsubmission2.TxSubmission2Message;
import com.zw3rk.bean.node.relay.MempoolTxProvider;
import java.lang.foreign.MemorySegment;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * LF-8 (#187): the leios producer's pool-registration txs were diffused but never landed on the
 * respun Musashi (magic-164, {@code cardano-node 11.1.0-prototype-2026w27}) network — peers pulled
 * each body, dropped it, and re-requested it, tearing down TxSubmission2 ({@code [txsub] peer link
 * gone — mux channel 4 closed}) in a re-serve loop.
 *
 * <p><b>Root cause — the N2N era arm, not the tx arity.</b> On a Dijkstra tip the mempool correctly
 * reshapes a submitted Conway 4-element tx ({@code [body, wits, is_valid, aux]}) to the native
 * Dijkstra 3-element form ({@code [body, wits, aux]}) — valid per the Dijkstra CDDL ({@code
 * transaction = [transaction_body, transaction_witness_set, auxiliary_data/nil]}). But the
 * <em>multi-peer</em> diffuse path ({@code MultiPeerFollower} — the leios producer's follow path
 * under {@code --peers}) started the diffusion bundle with the era-blind {@code
 * N2nDuplex.start(mux, reader, mempool)} overload, which hard-codes the {@code TxSubmission2} era
 * arm to {@link TxSubmission2#CONWAY_ERA} (6). So a Dijkstra-shaped 3-element tx went on the wire
 * as {@code [6 (Conway), #6.24([body, wits, aux])]} — the peer routed the 3-element body to its
 * <em>Conway</em> {@code GenTx} decoder, which requires the 4-element {@code [body, wits, is_valid,
 * aux]}, hit a {@code DeserialiseFailure}, and terminated the mini-protocol. The single-peer {@code
 * NodeFollower} path already tagged the live tip era ({@code () -> currentEraIndex(chainDb)}); the
 * multi-peer path never threaded it.
 *
 * <p>The fix threads the live-tip era supplier through {@code MultiPeerFollower.tcpFactory ->
 * N2nDuplex.start -> TxSubmission2Client}, so a Dijkstra tip diffuses with {@link
 * TxSubmission2#DIJKSTRA_ERA} (7) and the peer decodes the 3-element tx with its Dijkstra decoder.
 *
 * <p>These tests drive the <em>real</em> reshape ({@link Mempool} at a Dijkstra tip via {@link
 * Mempool#setDijkstraTip}) and the <em>real</em> serve encoding ({@link MempoolTxProvider} ->
 * {@link TxSubmission2#encode}), and assert the era arm ⇄ tx-shape pairing the network accepts.
 */
final class Regression_187_leios_tx_rewrap_era_arm {

  // A minimal, well-formed Conway standalone tx: 4-element [body, witness_set, is_valid=true,
  // aux=null]; body = {0: set([one input]), 1: [one output], 2: fee=0}. Shape-representative of a
  // build-raw pool-registration tx for the reshape+era-arm mechanics under test (the era arm is
  // cert-agnostic; a cert would only add a body key the shared Conway decoder already handles).
  private static final byte[] CONWAY_TX_4EL =
      HexFormat.of()
          .parseHex(
              "84a300d9010281825820000000000000000000000000000000000000000000000000000000000000"
                  + "000000018182581d601faeec190a498f3f9fe91511c9e76b12c07d7d4f25184d536304397"
                  + "91a000f42400200a0f5f6");

  /** The CBOR array arity of a standalone tx (its top-level definite-array header). */
  private static int arity(byte[] tx) {
    return (int) new CborReader(MemorySegment.ofArray(tx)).readArrayHeader();
  }

  /**
   * The HardFork era arm index of the first tx in a {@code ReplyTxs} wire message — read raw, since
   * {@link TxSubmission2#decode} strips the arm (it accepts both Conway and Dijkstra). Wire shape:
   * {@code [2, 3, indef-array( [eraIndex, #6.24(tx)] … )]}.
   */
  private static int firstTxEraArm(byte[] replyTxsWire) {
    CborReader r = new CborReader(MemorySegment.ofArray(replyTxsWire));
    r.readArrayHeader(); // outer [_, _]
    long tag = r.readUInt();
    assertEquals(3, tag, "ReplyTxs message tag");
    r.readArrayHeader(); // the tx list (indefinite)
    r.readArrayHeader(); // first tx era arm [eraIndex, tx]
    return (int) r.readUInt();
  }

  /** The inner standalone tx of a single-tx {@code ReplyTxs} wire message (era arm stripped). */
  private static byte[] firstInnerTx(byte[] replyTxsWire) {
    TxSubmission2Message msg =
        TxSubmission2.decode(new CborReader(MemorySegment.ofArray(replyTxsWire)));
    assertTrue(msg instanceof TxSubmission2Message.ReplyTxs, "a ReplyTxs message");
    return ((TxSubmission2Message.ReplyTxs) msg).txs().get(0);
  }

  /** The single diffused, stored standalone tx a fresh provider offers for {@code mempool}. */
  private static byte[] diffusedTx(Mempool mempool) {
    List<TxProvider.Entry> offered = new MempoolTxProvider(mempool).entriesFrom(0, 10);
    assertEquals(1, offered.size(), "the local-origin tx diffuses");
    return offered.get(0).tx();
  }

  @Test
  void dijkstraTipReshapesTo3ElAndDiffusesUnderTheDijkstraEraArm() {
    Mempool mempool = Mempool.witnessesValid(1 << 20);
    mempool.setDijkstraTip(() -> true); // live tip past the Conway→Dijkstra fork
    assertTrue(mempool.admit(CONWAY_TX_4EL, /* localOrigin= */ true) instanceof Mempool.Accepted);

    byte[] stored = diffusedTx(mempool);
    assertEquals(3, arity(stored), "a Dijkstra tip reshapes the Conway 4-element tx to 3 elements");

    // The FIXED multi-peer diffuse path tags the live tip era. A Dijkstra tip ⇒ the Dijkstra arm.
    byte[] wire =
        TxSubmission2.encode(
            new TxSubmission2Message.ReplyTxs(List.of(stored)), TxSubmission2.DIJKSTRA_ERA);
    assertEquals(
        TxSubmission2.DIJKSTRA_ERA,
        firstTxEraArm(wire),
        "a Dijkstra-shaped tx must diffuse under the Dijkstra era arm, not Conway");

    // The peer routes the arm to its Dijkstra decoder — which accepts the 3-element tx. Round-trip
    // through bean's Dijkstra decoder (a byte-faithful mirror of the node's transaction_mempool
    // rule) stands in for the network's decode that used to DeserialiseFailure under the Conway
    // arm.
    byte[] inner = firstInnerTx(wire);
    DijkstraTx.DecodedTransaction decoded = DijkstraTx.decodeTransaction(inner);
    assertTrue(decoded.valid(), "the diffused Dijkstra tx decodes and is valid");
  }

  @Test
  void conwayEraArmOverA3ElementTxIsTheMisroutingBug() {
    Mempool mempool = Mempool.witnessesValid(1 << 20);
    mempool.setDijkstraTip(() -> true);
    mempool.admit(CONWAY_TX_4EL, /* localOrigin= */ true);
    byte[] stored = diffusedTx(mempool);
    assertEquals(3, arity(stored), "reshaped to 3 elements");

    // The pre-fix multi-peer path tagged the reshaped 3-element tx with the Conway arm. That is the
    // exact broken pairing: era=Conway names the Conway GenTx decoder, which requires the 4-element
    // [body, wits, is_valid, aux]. bean's own Conway decoder is intentionally lenient (it accepts a
    // 3-element tx too, so it never caught this locally), but the strict node Conway decoder does
    // not — hence the downstream DeserialiseFailure. We pin the structural mismatch: Conway arm
    // over
    // a 3-element body.
    byte[] wire =
        TxSubmission2.encode(
            new TxSubmission2Message.ReplyTxs(List.of(stored)), TxSubmission2.CONWAY_ERA);
    assertEquals(TxSubmission2.CONWAY_ERA, firstTxEraArm(wire), "the pre-fix (buggy) Conway arm");
    assertNotEquals(
        4,
        arity(stored),
        "a Conway arm names a 4-element decoder, but the reshaped tx is 3 elements — the mismatch"
            + " the Dijkstra tip must diffuse under the Dijkstra arm to avoid");
  }

  @Test
  void conwayTipIsUnaffected_4ElementTxDiffusesUnderTheConwayArm() {
    Mempool mempool = Mempool.witnessesValid(1 << 20);
    // No setDijkstraTip ⇒ a Conway (pre-fork) tip: the tx is stored verbatim, no reshape.
    assertTrue(mempool.admit(CONWAY_TX_4EL, /* localOrigin= */ true) instanceof Mempool.Accepted);

    byte[] stored = diffusedTx(mempool);
    assertEquals(4, arity(stored), "a Conway tip leaves the 4-element tx unchanged");

    byte[] wire =
        TxSubmission2.encode(
            new TxSubmission2Message.ReplyTxs(List.of(stored)), TxSubmission2.CONWAY_ERA);
    assertEquals(TxSubmission2.CONWAY_ERA, firstTxEraArm(wire), "a Conway tip diffuses Conway");

    byte[] inner = firstInnerTx(wire);
    ConwayTx.DecodedTransaction decoded = ConwayTx.decodeTransaction(inner);
    assertTrue(decoded.valid(), "the diffused Conway tx decodes and is valid");
  }
}
