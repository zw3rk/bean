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

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.ProtocolException;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * W42-DEV-8-N1. Upstream {@code blockMatchesHeader} (ouroboros-consensus {@code 840e789b} {@code
 * Shelley/Ledger/Block.hs:224-236}) rejects a body that carries both a Leios certificate and
 * transactions, and rejects a header cert bit that disagrees with the body. The body hash does not
 * cover either claim. Bean's fold applies ranking-block transactions before the closure, so the two
 * orders agree only while a CertRB body is empty.
 */
final class W42Dev8N1CertRbTransactionsTest {

  @Test
  void refusesAw36CertRbThatAlsoCarriesTransactions() {
    ProtocolException ex =
        assertThrows(
            ProtocolException.class, () -> verify(bodyW36(true, true), true), "w36 cert + txs");
    assertTrue(ex.getMessage().contains("never both"), ex.getMessage());
  }

  @Test
  void refusesAw35CertRbThatAlsoCarriesTransactions() {
    ProtocolException ex =
        assertThrows(
            ProtocolException.class, () -> verify(bodyW35(true, true), true), "w35 cert + txs");
    assertTrue(ex.getMessage().contains("never both"), ex.getMessage());
  }

  @Test
  void refusesWhenTheHeaderCertBitDisagreesWithTheBody() {
    ProtocolException ex =
        assertThrows(
            ProtocolException.class,
            () -> verify(bodyW36(false, true), true),
            "header cert bit set, body has transactions and no certificate");
    assertTrue(ex.getMessage().contains("does not match"), ex.getMessage());
  }

  @Test
  void acceptsACertRbWhoseTransactionListIsEmpty() {
    assertDoesNotThrow(() -> verify(bodyW36(true, false), true));
  }

  @Test
  void acceptsARankingBlockWithTransactionsAndNoCertificate() {
    assertDoesNotThrow(() -> verify(bodyW36(false, true), false));
  }

  private static void verify(byte[] body, boolean headerCertified) {
    byte[] header = header(body, headerCertified);
    byte[] raw =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(BlockView.DIJKSTRA_BLOCK)
            .writeArrayHeader(2)
            .writeEncoded(header)
            .writeEncoded(body)
            .toByteArray();
    BlockView view = BlockView.decode(raw);
    FetchedBlockVerifier.verify(
        raw, view.header(), Point.at(view.header().slot(), view.headerHash()));
  }

  /** A w36 body: {@code [[* block_transaction], leios_certificate/nil, peras_certificate/nil]}. */
  private static byte[] bodyW36(boolean certificate, boolean transaction) {
    return DijkstraNonSegregatedBody.serializeW36(
        transaction ? List.of(tx()) : List.of(),
        certificate ? Optional.of(cert()) : Optional.empty(),
        Optional.empty());
  }

  /** A w35 body: invalid set, transactions, leios certificate, peras certificate. */
  private static byte[] bodyW35(boolean certificate, boolean transaction) {
    return DijkstraNonSegregatedBody.serialize(
        Optional.empty(),
        transaction ? List.of(tx()) : List.of(),
        certificate ? Optional.of(cert()) : Optional.empty(),
        Optional.empty());
  }

  private static byte[] tx() {
    return new CborWriter().writeArrayHeader(1).writeUInt(1).toByteArray();
  }

  /** Not nil and not the legacy empty-array placeholder, so the slot reads as a certificate. */
  private static byte[] cert() {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeBytes(new byte[] {1})
        .writeBytes(new byte[48])
        .toByteArray();
  }

  private static byte[] header(byte[] body, boolean certified) {
    byte[] zero32 = new byte[32];
    byte[] headerBody =
        new CborWriter()
            .writeArrayHeader(12)
            .writeUInt(25)
            .writeUInt(1700)
            .writeNull()
            .writeBytes(zero32)
            .writeBytes(zero32)
            .writeArrayHeader(2)
            .writeBytes(new byte[64])
            .writeBytes(new byte[80])
            .writeUInt(body.length)
            .writeBytes(Blake2b.hash256(body))
            .writeArrayHeader(4)
            .writeBytes(zero32)
            .writeUInt(0)
            .writeUInt(0)
            .writeBytes(new byte[64])
            .writeArrayHeader(2)
            .writeUInt(12)
            .writeUInt(0)
            .writeBool(certified)
            .writeNull()
            .toByteArray();
    return new CborWriter()
        .writeArrayHeader(2)
        .writeEncoded(headerBody)
        .writeBytes(new byte[448])
        .toByteArray();
  }
}
