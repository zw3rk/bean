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
package com.zw3rk.bean.consensus.regression;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.NonSegregatedBlockBody;
import com.zw3rk.bean.consensus.PraosHeader;
import com.zw3rk.bean.consensus.leios.DijkstraBlock;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import java.io.IOException;
import java.io.InputStream;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;

/**
 * WS84 (side finding of {@code reports/WS72.md} §7) — {@link NonSegregatedBlockBody#decode} reads
 * {@code readArrayHeader()} into {@code txCount} and loops {@code i < txCount}
 * (NonSegregatedBlockBody.java:165-171, pre-fix). The network's {@code prototype-2026w36} blocks
 * emit the {@code transactions} field as an <b>indefinite-length</b> array ({@code 9f … ff}), so
 * {@code readArrayHeader()} returns {@code -1}, the loop body never runs (0 &lt; -1 is false), and
 * {@code txCount} transactions are silently skipped: the reader is left sitting on the first array
 * element, so the very next read — {@code readStrictMaybe} for {@code leios_certificate} — reads
 * transaction 0 as if it were the certificate field.
 *
 * <p>Upstream (cardano-ledger {@code d93c654699c8f10c883a625168f65dd387abc695}) never special-cases
 * the array length: {@code DijkstraBlockBodyRaw}'s {@code DecCBOR} instance decodes {@code txs}
 * with {@code decodeSeq (decodeDijkstraTopTxInBlock @era)} ({@code
 * eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/BlockBody/Internal.hs:198-199}), and {@code
 * decodeSeq decoder = Seq.fromList <$> decodeCollection decodeListLenOrIndef decoder} ({@code
 * libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/Decoder.hs:1140-1142}). {@code
 * decodeCollection} bottoms out in {@code decodeListLikeWithCount} ({@code Decoder.hs:970-1001}),
 * whose length-or-indefinite dispatch is exactly the CBOR grammar:
 *
 * <pre>
 *   decodeLenOrIndef >>= \case
 *     Just len -> loop (\x -> pure (x >= len)) 0 mempty   -- definite: stop at len
 *     Nothing  -> loop (\_ -> decodeBreakOr) 0 mempty     -- indefinite: stop at the CBOR break
 * </pre>
 *
 * i.e. an indefinite array is read element-by-element until the {@code 0xFF} break is consumed —
 * never short-circuited by a negative count. {@link com.zw3rk.bean.cbor.CborReader} already
 * exposes the primitive upstream's {@code decodeBreakOr} needs: {@code tryReadBreak()}.
 *
 * <p>Real-data proof: {@code rb-84d03b63-dijkstra-nonseg-indefinite-txs.cbor} is a real magic-164
 * testnet block (WS72's offline replay, block 84d03b63…, {@code G/data/ws72/blocks/
 * malformed-84d03b63.body.bin}) whose body opens {@code 83 9f …} — a definite 3-field {@code
 * prototype-2026w36} body ({@code [transactions, leios_certificate/nil, peras_certificate/nil]})
 * whose first field is an indefinite-length {@code transactions} array. Ground truth (an
 * independent byte-level walk, not bean's decoder): 378 transactions, then {@code leios_certificate
 * = nil}, then {@code peras_certificate = nil}, consuming the body to its last byte — this block
 * does not carry a certificate at all (KleioScan lists it uncertified, WS72 §7). Pre-fix, bean's
 * decoder reports {@code txs=0} and a <em>present</em> {@code leiosCertificate} of 225 bytes —
 * transaction 0's bytes — which is exactly what {@code EbFoldingBlockSink.observeCertificate} flags
 * {@code "asserts leiosCertified=false but carries a leios_cert body segment"} (11,989 such false
 * "malformed" verdicts in the WS72 replay); under {@code
 * -Dcardano.bean.leios.cert.structural.enforce=true} (off by default — unchanged by this fix) that
 * malformed verdict REJECTS an otherwise valid block.
 */
final class Regression_w36_body_indefinite_transactions_array {

  /** Ground truth from an independent byte-level CBOR walk of the fixture (not bean's decoder). */
  private static final int EXPECTED_TX_COUNT = 378;

  private static final int FIRST_TX_LENGTH = 225;

  /** First 8 bytes of transaction 0 (a {@code block_transaction = [body, wits, aux/nil, bool]}). */
  private static final String FIRST_TX_PREFIX_HEX = "84a30081825820bd";

  private static byte[] fixture() throws IOException {
    try (InputStream in =
        Regression_w36_body_indefinite_transactions_array.class.getResourceAsStream(
            "/leios/rb-84d03b63-dijkstra-nonseg-indefinite-txs.cbor")) {
      return in.readAllBytes();
    }
  }

  @Test
  void decodesEveryTransactionOfAnIndefiniteLengthTransactionsArray() throws IOException {
    BlockView view = BlockView.decode(fixture());
    assertTrue(view.isDijkstra(), "arm-8 Dijkstra block");
    assertTrue(view.isNonSegregatedDijkstra(), "single [header, block_body] wire shape");
    byte[] rawBody = view.bodySegments().get(0);
    assertEquals(0x83, rawBody[0] & 0xFF, "3-field prototype-2026w36 body (definite array header)");
    assertEquals(0x9f, rawBody[1] & 0xFF, "transactions field is an INDEFINITE-length array (9f)");

    NonSegregatedBlockBody decoded = NonSegregatedBlockBody.decode(rawBody);

    assertEquals(
        EXPECTED_TX_COUNT,
        decoded.transactions().size(),
        "every transaction of the indefinite-length array must be read, not skipped");
    assertEquals(FIRST_TX_LENGTH, decoded.transactions().get(0).length, "transaction 0's length");
    assertEquals(
        FIRST_TX_PREFIX_HEX,
        HexFormat.of().formatHex(decoded.transactions().get(0), 0, 8),
        "transaction 0's bytes, not the leios_certificate field's");
    assertTrue(
        decoded.leiosCertificate().isEmpty(),
        "this block's leios_certificate field is CBOR nil — it must not be transaction 0's bytes");
    assertTrue(decoded.perasCertificate().isEmpty(), "this block's peras_certificate field is nil");
    assertArrayEquals(rawBody, decoded.rawBody(), "the original body bytes are preserved verbatim");
  }

  /**
   * The production symptom named in WS72 §7: {@link DijkstraBlock#extractLeiosCert} shares the same
   * decoder, and {@code EbFoldingBlockSink.leiosHeaderFacts}/{@code bodyHasTxs} call exactly this
   * method to decide whether a block "carries a leios_cert" and "asserts leiosCertified=false but
   * carries a leios_cert body segment" (a verdict that rejects the block once {@code
   * -Dcardano.bean.leios.cert.structural.enforce=true} — off by default, unchanged here). This
   * header is NOT leiosCertified, and (fixed) extraction must agree: no certificate.
   */
  @Test
  void extractLeiosCertAgreesWithTheHeaderOnARealUncertifiedBlock() throws IOException {
    BlockView view = BlockView.decode(fixture());
    PraosHeader header = PraosHeader.decode(view.headerCbor());

    assertFalse(header.leiosCertified(), "KleioScan lists this block as uncertified");
    assertTrue(
        DijkstraBlock.extractLeiosCert(view).isEmpty(),
        "a body decoder that mistakes transaction 0 for the certificate would disagree with the "
            + "header here, which EbFoldingBlockSink's R3 structural check reports as malformed");
  }
}
