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
package com.zw3rk.bean.node.mithril.history;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.SegwitBlock;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.node.sync.SyntheticTxChain;
import com.zw3rk.bean.node.sync.SyntheticTxChain.In;
import com.zw3rk.bean.node.sync.SyntheticTxChain.Key;
import com.zw3rk.bean.node.sync.SyntheticTxChain.Out;
import java.io.IOException;
import java.io.InputStream;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * CN23: a Dijkstra (arm 8) block in the CIP-176 non-segregated form {@code [header, block_body]}
 * must yield one transaction hash per {@code transaction_body} (cardano-ledger {@code
 * eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Block.hs:28-29}), as the follow path reads it.
 * {@link DecodedBlock} used to hash the {@code block_body}'s own top-level fields as if they were
 * transaction bodies, which gave a wrong leaf for every such block (so a wrong CTx range root,
 * master MMR and signed-map root).
 */
final class DecodedBlockNonSegregatedDijkstraTest {

  private static final Key OWNER = Key.of(0x11);

  private static byte[] txBody(int n) {
    return SyntheticTxChain.body(
        List.of(new In(new byte[32], n)), List.of(new Out(OWNER.address(), 1_000_000L + n)), 200_000);
  }

  /** {@code [8, [header, block_body]}: a real Conway header, w36 body {@code [txs, nil, nil]}. */
  private static byte[] nonSegregatedBlock(byte[]... bodies) throws IOException {
    byte[] conway;
    try (InputStream in =
        DecodedBlockNonSegregatedDijkstraTest.class.getResourceAsStream(
            "/block/preview-conway-block.cbor")) {
      conway = in.readAllBytes();
    }
    byte[] header = SegwitBlock.decode(conway).header();
    CborWriter txs = new CborWriter().writeArrayHeader(bodies.length);
    for (byte[] body : bodies) {
      txs.writeArrayHeader(4)
          .writeEncoded(body)
          .writeEncoded(new CborWriter().writeMapHeader(0).toByteArray()) // witness set
          .writeNull() // no auxiliary data
          .writeBool(true);
    }
    byte[] blockBody =
        new CborWriter()
            .writeArrayHeader(3)
            .writeEncoded(txs.toByteArray())
            .writeNull() // leios_certificate
            .writeNull() // peras_certificate
            .toByteArray();
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(8)
        .writeArrayHeader(2)
        .writeEncoded(header)
        .writeEncoded(blockBody)
        .toByteArray();
  }

  @Test
  void cn23_aNonSegregatedDijkstraBlockHashesEachTransactionBody() throws IOException {
    byte[] b0 = txBody(0);
    byte[] b1 = txBody(1);
    DecodedBlock decoded =
        DecodedBlock.decode(nonSegregatedBlock(b0, b1), HistoryFixtures.PREVIEW);
    assertEquals(8, decoded.eraTag());
    assertEquals(2, decoded.txHashes().size(), "one hash per transaction, not per body field");
    assertArrayEquals(ConwayTx.txId(b0), decoded.txHashes().get(0));
    assertArrayEquals(ConwayTx.txId(b1), decoded.txHashes().get(1));
  }

  @Test
  void cn23_anEmptyNonSegregatedBlockHasNoTransactions() throws IOException {
    assertEquals(
        0, DecodedBlock.decode(nonSegregatedBlock(), HistoryFixtures.PREVIEW).txHashes().size());
  }

  @Test
  void cn23_theSegregatedPathIsUnchanged() throws IOException {
    // (+) a real segregated Conway block still decodes by its segments (the Koios-oracle tests in
    // DecodedBlockRealExcerptTest cover the hashes); here only that the era is not misrouted.
    byte[] conway;
    try (InputStream in =
        DecodedBlockNonSegregatedDijkstraTest.class.getResourceAsStream(
            "/block/preview-conway-block-txs.cbor")) {
      conway = in.readAllBytes();
    }
    DecodedBlock decoded = DecodedBlock.decode(conway, HistoryFixtures.PREVIEW);
    assertEquals(7, decoded.eraTag());
    assertEquals(SegwitBlock.decode(conway).transactionBodies().size(), decoded.txHashes().size());
  }
}
