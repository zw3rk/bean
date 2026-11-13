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
package com.zw3rk.bean.node;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.Transaction;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * ZD64: {@link PendingParentOffers} re-decoded every fetched block's transactions through the
 * one-argument {@code Mempool.Tx.decode}, which pins protocol major 9, so a Dijkstra block's
 * transactions got the Conway-era rules (and never the Dijkstra admission seam) and the
 * pending-parent speculation silently never ran on the current era. The discriminating
 * transaction names a {@code required_signers} element as a key credential array: Dijkstra's
 * {@code decodeGuards} takes it at decoder version 12, Conway's {@code Set (KeyHash Guard)}
 * refuses it (Q9: cardano-ledger {@code Conway/TxBody.hs:134, :227}, {@code
 * Dijkstra/TxBody.hs:1418-1438} at {@code a8202cd7f3}). It used to propose a hard fork to major
 * 13, which T1 (accept what either revision accepts: conway-1.22.1.0 admits major 13 at every
 * decoder version) made valid under Conway too, so it no longer discriminated.
 */
final class Regression_zd64_pending_parent_decodes_at_the_blocks_major {

  private static final HexFormat HEX = HexFormat.of();

  /** {@code {0: [], 1: [], 2: 0, 14: [[0, key-hash]]}}: a required signer as a key credential. */
  private static byte[] credentialSignerBody() {
    return HEX.parseHex(
        "a4008001800200" // 0: [], 1: [], 2: 0
            + "0e81" // 14: [signer]
            + "8200" + "581c" + "61".repeat(28)); // [0, h28]
  }

  private static ConwayBlockBody blockOfOneTx() {
    byte[] body = credentialSignerBody();
    Transaction placeholder = new Transaction(ConwayTx.txId(body), List.of(), List.of(), 0L);
    return new ConwayBlockBody(
        List.of(
            new ConwayBlockBody.BlockTransaction(
                placeholder, body, null, new byte[] {(byte) 0xa0}, null, true)));
  }

  @Test
  void aDijkstraBlocksTransactionsDecodeAtTheBlocksMajor() {
    assertEquals(1, PendingParentOffers.txsOf(blockOfOneTx(), 12).size());
  }

  @Test
  void theConwayMajorStillRefusesWhatOnlyDijkstraAccepts() {
    // The (-) case: this is what the hard-coded major 9 did to a major-12 block.
    assertThrows(RuntimeException.class, () -> PendingParentOffers.txsOf(blockOfOneTx(), 9));
  }

  @Test
  void theOneArgumentDecodeIsGoneFromTheOfferPath() throws IOException {
    Path rel = Path.of("src/main/java/com/zw3rk/bean/node/PendingParentOffers.java");
    String text = Files.readString(Files.exists(rel) ? rel : Path.of("node-app").resolve(rel));
    String code = text.replaceAll("(?s)/\\*.*?\\*/", "").replaceAll("//[^\n]*", "");
    assertFalse(code.contains("Mempool.Tx.decode(w.toByteArray())"));
  }
}
