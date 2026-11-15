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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.api.LedgerTransactionProjection;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.Arrays;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;

/**
 * Regression test for Z-DJTXID: {@link DijkstraTransactionProjection#fromBody} must project the
 * true Dijkstra transaction identifier ({@code Blake2b.hash256(body)} from {@link
 * DijkstraTransaction#txId()}), matching {@code txIdTxBody} in {@code cardano-ledger} ({@code
 * libs/cardano-ledger-core/src/Cardano/Ledger/Core/TxCert.hs} / {@code Cardano.Ledger.Core} {@code
 * HashAnnotated TxBody}: Blake2b-256 of the raw {@code MemoBytes} of the full on-wire {@code
 * DijkstraTxBody}), rather than {@code DijkstraTx.decodeBody(body).conway().txId()} which hashes
 * the normalized Conway-only body after stripping Dijkstra fields (keys 14, 23, 25, 26).
 */
final class Regression_z_djtxid_projection_txid {

  private static byte[] resource(String path) {
    try (InputStream in = Regression_z_djtxid_projection_txid.class.getResourceAsStream(path)) {
      if (in == null) {
        throw new IllegalStateException("missing test resource: " + path);
      }
      return in.readAllBytes();
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private static byte[] hex(String h) {
    return HexFormat.of().parseHex(h.replace(" ", ""));
  }

  @Test
  void goldenDijkstraBodyProjectsRawBodyTxIdInsteadOfStrippedConwayTxId() {
    byte[] tx = resource("/golden/dijkstra-tx.cbor");
    byte[] body = DijkstraTx.decodeTransaction(tx, LeiosPrototype.W42).rawBody();

    DijkstraTransaction decoded = DijkstraTx.decodeBody(body);
    LedgerTransactionProjection.TransactionView view =
        DijkstraTransactionProjection.fromBody(body, true);

    assertFalse(
        Arrays.equals(decoded.txId(), decoded.conway().txId()),
        "golden Dijkstra body has Dijkstra-only keys so raw txId differs from stripped Conway"
            + " txId");
    assertArrayEquals(Blake2b.hash256(body), view.txId());
    assertArrayEquals(decoded.txId(), view.txId());
  }

  @Test
  void dijkstraBodyWithPerCertDepositsProjectsRawBodyTxId() {
    // Minimal Dijkstra body with key 0 (inputs), key 1 (outputs), key 2 (fee), and key 23
    // (per_cert_deposits = {0: 2_000_000}).
    byte[] body =
        hex(
            "a4"
                + " 00 d90102 81 82 5820"
                + " 0000000000000000000000000000000000000000000000000000000000000000 00"
                + " 01 81 82 581d60" + "00".repeat(28) + " 1a000dbba0"
                + " 02 1a000186a0"
                + " 17 a1 00 1a001e8480");

    DijkstraTransaction decoded = DijkstraTx.decodeBody(body);
    LedgerTransactionProjection.TransactionView view =
        DijkstraTransactionProjection.fromBody(body, true);

    assertFalse(
        Arrays.equals(decoded.txId(), decoded.conway().txId()),
        "stripping key 23 changes the Conway-only body hash");
    assertArrayEquals(Blake2b.hash256(body), view.txId());
    assertArrayEquals(decoded.txId(), view.txId());
  }
}
