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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.consensus.SegwitBlock;
import com.zw3rk.bean.ledger.conway.Transaction;
import java.io.IOException;
import java.io.InputStream;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * A-MED-16 (2026-08-17 pre-publication catalogue) — {@link MultiEraReplay} silently absorbed
 * unresolved <b>segwit-era</b> (Shelley→Conway) inputs: the fold merely dropped the transaction's
 * value-conservation check and moved on, without incrementing {@code danglingInputs}. Only the Byron
 * carry counted them.
 *
 * <p>{@code danglingInputs} is the detection channel for the σ-7 duplicate-outRef class (an input the
 * carried UTxO cannot resolve means the fold's UTxO has diverged from the chain's), and the
 * from-genesis diagnostics assert it is zero — so the whole segwit range reported a clean 0 while the
 * UTxO diverged. Both folds now count it: the serial one and the shard-parallel one, identically.
 *
 * <p>Driven over a real Conway block <b>with transactions</b> applied to an <em>unseeded</em> replay,
 * so every input genuinely fails to resolve and the expected count is exact (the pre-existing
 * path-equivalence test runs on a zero-transaction fixture, which is why this could not have been
 * caught there).
 */
final class Regression_amed16_segwit_dangling_inputs_counted {

  /** The real Conway block with transactions, wrapped in its ns8 era tag as the fold expects. */
  private static byte[] eraTaggedConwayBlockWithTxs() throws IOException {
    try (InputStream in =
        Regression_amed16_segwit_dangling_inputs_counted.class.getResourceAsStream(
            "/block/preview-conway-block-txs.cbor")) {
      if (in == null) {
        throw new IllegalStateException("fixture /block/preview-conway-block-txs.cbor not found");
      }
      // The fixture is ALREADY the era-tagged form [blockArm, [header, segment…]] the fold expects
      // (SegwitBlock.decode's contract), so it is handed to applyBlocks verbatim.
      byte[] raw = in.readAllBytes();
      assertEquals(7, SegwitBlock.decode(raw).blockArm(), "fixture is a Conway (arm 7) block");
      return raw;
    }
  }

  /** The block's transaction inputs — the exact number of dangles an unseeded fold must report. */
  private static int inputsInBlock() throws IOException {
    try (InputStream in =
        Regression_amed16_segwit_dangling_inputs_counted.class.getResourceAsStream(
            "/block/preview-conway-block-txs.cbor")) {
      SegwitBlock block = SegwitBlock.decode(in.readAllBytes());
      List<Transaction> txs = ConwayTx.decodeBodies(block.segments().get(0));
      int inputs = 0;
      for (Transaction tx : txs) {
        inputs += tx.inputs().size();
      }
      assertTrue(inputs > 0, "precondition: the fixture carries transactions with inputs");
      return inputs;
    }
  }

  @Test
  void anUnresolvedSegwitInputIsCountedByTheShardParallelFold() throws IOException {
    MultiEraReplay replay = new MultiEraReplay(2_000_000L);
    replay.applyBlocks(List.of(eraTaggedConwayBlockWithTxs()));

    assertEquals(
        inputsInBlock(),
        replay.danglingInputs(),
        "every input an unseeded fold cannot resolve must be counted — the σ-7 detection channel"
            + " reported 0 for the whole segwit range before the fix");
  }

  @Test
  void theSerialFoldReportsTheSameCount() throws IOException {
    MultiEraReplay serial = new MultiEraReplay(2_000_000L);
    serial.forceSerialFold(true);
    serial.applyBlocks(List.of(eraTaggedConwayBlockWithTxs()));

    MultiEraReplay parallel = new MultiEraReplay(2_000_000L);
    parallel.applyBlocks(List.of(eraTaggedConwayBlockWithTxs()));

    assertEquals(
        serial.danglingInputs(),
        parallel.danglingInputs(),
        "the serial and shard-parallel folds must report the same divergence count");
    assertEquals(inputsInBlock(), serial.danglingInputs(), "…and it is the exact input count");
  }

  @Test
  void aFoldWhoseInputsAllResolveStillReportsZero() throws IOException {
    // The counter must not become noisy: seed the carried UTxO with exactly the block's inputs, and
    // the fold reports a clean 0 (what a well-formed from-genesis replay asserts).
    byte[] eraTagged = eraTaggedConwayBlockWithTxs();
    MultiEraReplay replay = new MultiEraReplay(2_000_000L);
    try (InputStream in =
        Regression_amed16_segwit_dangling_inputs_counted.class.getResourceAsStream(
            "/block/preview-conway-block-txs.cbor")) {
      SegwitBlock block = SegwitBlock.decode(in.readAllBytes());
      for (Transaction tx : ConwayTx.decodeBodies(block.segments().get(0))) {
        for (Transaction.Input input : tx.inputs()) {
          replay.seedOutput(input.txId(), input.index(), 1_000_000L);
        }
      }
    }
    replay.applyBlocks(List.of(eraTagged));
    assertEquals(0, replay.danglingInputs(), "a fold whose inputs all resolve reports no dangles");
  }
}
