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
package com.zw3rk.bean.ledger.conway;

import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.MIN_BODY;
import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.bodyWith;
import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.bodyWithInput;
import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.bodyWithOutput;
import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.bstr;
import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.cat;
import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.hex;
import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.list1;
import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.tx;
import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.txWithBody;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborException;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.cbor.TxEnvelope;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * A chunked (indefinite-length) byte or text string in a typed transaction position is refused at
 * Conway's decoder version 9, on every path that decodes a transaction: the wire decoder, the
 * mempool, and the block-body decoder (cardano-ledger {@code a8202cd7f3} {@code
 * Decoding/Decoder.hs:358-363, :1379-1384, :1555-1560}; the decoder version is the era's {@code
 * eraProtVerLow}). From decoder version 12 (Dijkstra) the chunked form is valid. Plutus {@code
 * Data} and metadata take it at every version. Every input is hand-built from the rule's shape.
 */
final class ChunkedStringsDecoderVersionTest {

  private static final int MAINNET_MAJOR = 11;
  private static final int DIJKSTRA_MAJOR = 12;

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /** {@code 5f <chunk> <chunk> ff}: the payload split in two definite chunks at {@code at}. */
  private static byte[] chunkedBytes(byte[] payload, int at) {
    return cat(
        hex("5f"),
        bstr(Arrays.copyOfRange(payload, 0, at)),
        bstr(Arrays.copyOfRange(payload, at, payload.length)),
        hex("ff"));
  }

  private static final byte[] H28 = filled(28, 0x1c);
  private static final byte[] H32 = filled(32, 0x20);
  private static final byte[] ADDR = cat(hex("61"), filled(28, 0x2a));

  /** One position: the same value spelled definite and chunked. */
  private record Position(String mirrors, byte[] definiteTx, byte[] chunkedTx) {}

  private static List<Position> positions() {
    return List.of(
        new Position(
            "conway:transaction_input/invalid-zap-0/00002-521f68ad5c2fac17",
            txWithBody(bodyWithInput(cat(hex("82"), bstr(H32), hex("00")))),
            txWithBody(bodyWithInput(cat(hex("82"), chunkedBytes(H32, 16), hex("00"))))),
        new Position(
            "conway:transaction_output/invalid-zap-0 (address)",
            txWithBody(bodyWithOutput(cat(hex("a200"), bstr(ADDR), hex("011903e8")))),
            txWithBody(bodyWithOutput(cat(hex("a200"), chunkedBytes(ADDR, 1), hex("011903e8"))))),
        new Position(
            "conway:datum_option/invalid-zap-0/00006-09161eadc97d039b",
            txWithBody(
                bodyWithOutput(
                    cat(hex("a300"), bstr(ADDR), hex("011903e8"), hex("028200"), bstr(H32)))),
            txWithBody(
                bodyWithOutput(
                    cat(
                        hex("a300"),
                        bstr(ADDR),
                        hex("011903e8"),
                        hex("028200"),
                        chunkedBytes(H32, 16))))),
        new Position(
            "conway:credential/invalid-zap-0/00001-4b52ba691fc956ed",
            // Tag 2 (stake_delegation): tag 0 is refused at Dijkstra (no deposit-less certificates)
            txWithBody(bodyWith(4, list1(cat(hex("83028200"), bstr(H28), bstr(H28))))),
            txWithBody(
                bodyWith(
                    4, list1(cat(hex("83028200"), chunkedBytes(H28, 14), bstr(H28)))))),
        new Position(
            "conway:native_script/invalid-zap-0/00002-83fbca364f9940d6",
            tx(MIN_BODY, cat(hex("a101818200"), bstr(H28)), hex("f6")),
            tx(MIN_BODY, cat(hex("a101818200"), chunkedBytes(H28, 14)), hex("f6"))),
        new Position(
            "conway:transaction_witness_set/invalid-zap-3 (vkey witness)",
            tx(MIN_BODY, cat(hex("a1008182"), bstr(H32), bstr(filled(64, 0x40))), hex("f6")),
            tx(
                MIN_BODY,
                cat(hex("a1008182"), chunkedBytes(H32, 16), chunkedBytes(filled(64, 0x40), 32)),
                hex("f6"))));
  }

  /** Wire decoder (what {@code Mempool.Tx.decode} calls): minus at 9..11, plus elsewhere. */
  @Test
  void theWireDecoderRefusesAChunkedTypedStringAtConwayAndAcceptsItAtDijkstra() {
    for (Position p : positions()) {
      assertDoesNotThrow(
          () -> ConwayTx.decodeTransaction(p.definiteTx(), MAINNET_MAJOR), p.mirrors());
      assertThrows(
          CborException.class,
          () -> ConwayTx.decodeTransaction(p.chunkedTx(), MAINNET_MAJOR),
          p.mirrors());
      assertDoesNotThrow(
          () -> TxEnvelope.read(p.chunkedTx(), TxEnvelope.DIJKSTRA_DECODER_VERSION), p.mirrors());
      assertDoesNotThrow(
          () -> ConwayTx.decodeTransaction(p.chunkedTx(), DIJKSTRA_MAJOR), p.mirrors());
    }
  }

  private static final byte[] SECRET = filled(32, 0x42);
  private static final long INPUT_COIN = 10_000_000;
  private static final long FEE = 1_000_000;

  private static byte[] spendBody(Transaction.Input input, boolean chunked) {
    byte[] txId = chunked ? chunkedBytes(input.txId(), 16) : bstr(input.txId());
    byte[] address = chunked ? chunkedBytes(ADDR, 1) : bstr(ADDR);
    return cat(
        hex("a30081"),
        hex("82"),
        txId,
        hex("00"),
        hex("0181a200"),
        address,
        hex("01"),
        new CborWriter().writeUInt(INPUT_COIN - FEE).toByteArray(),
        hex("02"),
        new CborWriter().writeUInt(FEE).toByteArray());
  }

  private static byte[] signedWitnessSet(byte[] body, boolean chunked) {
    byte[] vkey = Ed25519.derivePublicKey(SECRET);
    byte[] signature = Ed25519.sign(SECRET, Blake2b.hash256(body));
    return cat(
        hex("a1008182"),
        chunked ? chunkedBytes(vkey, 16) : bstr(vkey),
        chunked ? chunkedBytes(signature, 32) : bstr(signature));
  }

  private static Mempool fullValidationMempool(Transaction.Input input) {
    byte[] keyHash = Blake2b.hash224(Ed25519.derivePublicKey(SECRET));
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(input, new UtxoEntry(INPUT_COIN, Credential.keyHash(keyHash), MultiAsset.EMPTY));
    Mempool mempool = new Mempool(utxo, new ProtocolParams(44, 155_381), 1, 1 << 20);
    assertTrue(mempool.isFullValidationEnabled(), "a ledger-backed, forge-safe mempool");
    return mempool;
  }

  /**
   * Mempool admission (and so the forge input): the definite twin of a signed spend is admitted;
   * the same spend with a chunked input tx id, address, vkey and signature, correctly signed over
   * its verbatim body, is refused as malformed and nothing reaches the forge.
   */
  @Test
  void theMempoolRefusesASignedTransactionWithChunkedTypedStrings() {
    Transaction.Input input = new Transaction.Input(H32, 0);

    byte[] definiteBody = spendBody(input, false);
    Mempool control = fullValidationMempool(input);
    assertInstanceOf(
        Mempool.Accepted.class,
        control.admit(tx(definiteBody, signedWitnessSet(definiteBody, false), hex("f6"))));

    byte[] body = spendBody(input, true);
    Mempool mempool = fullValidationMempool(input);
    Mempool.Result result = mempool.admit(tx(body, signedWitnessSet(body, true), hex("f6")));
    assertInstanceOf(Mempool.Rejected.class, result);
    assertTrue(mempool.bodyTxs().isEmpty(), "nothing for the forge to splice");
  }

  /** Block-body decoder: the part is refused for the block, it is not contained as a bad tx. */
  @Test
  void theBlockBodyDecoderRefusesAChunkedTransactionInsteadOfContainingIt() {
    Transaction.Input input = new Transaction.Input(H32, 0);
    for (boolean chunked : new boolean[] {false, true}) {
      byte[] body = spendBody(input, chunked);
      byte[] witnessSet = signedWitnessSet(body, chunked);
      List<byte[]> segments =
          List.of(cat(hex("81"), body), cat(hex("81"), witnessSet), hex("a0"), hex("80"));
      if (chunked) {
        assertThrows(CborException.class, () -> ConwayBlockBody.decode(segments));
      } else {
        ConwayBlockBody decoded = ConwayBlockBody.decode(segments);
        assertTrue(decoded.transactions().get(0).decoded());
      }
    }
  }

  /** A chunked string inside the auxiliary data set of a block is gated like the wire's. */
  @Test
  void theBlockAuxiliaryDataSetRefusesAChunkedNativeScriptHash() {
    Transaction.Input input = new Transaction.Input(H32, 0);
    byte[] body = spendBody(input, false);
    byte[] witnessSet = signedWitnessSet(body, false);
    byte[] aux = cat(hex("82a081"), hex("8200"), chunkedBytes(H28, 14));
    List<byte[]> segments =
        List.of(cat(hex("81"), body), cat(hex("81"), witnessSet), cat(hex("a100"), aux), hex("80"));
    assertThrows(CborException.class, () -> ConwayBlockBody.decode(segments));
  }

  /**
   * Controls the gate must keep: chunked bytes in Plutus Data (witness-set key 4 and a redeemer's
   * data: the Preview transaction at slot 114401367 holds a 70-byte string in chunks of 64 and 6)
   * and chunked text and bytes in metadata are valid at every version.
   */
  @Test
  void plutusDataAndMetadataStillTakeAChunkedStringAtConway() {
    byte[] seventy = filled(70, 0x07);
    byte[] chunkedData =
        cat(
            hex("5f"),
            bstr(Arrays.copyOfRange(seventy, 0, 64)),
            bstr(Arrays.copyOfRange(seventy, 64, 70)),
            hex("ff"));
    byte[] wits =
        cat(
            hex("a2"),
            hex("0481"),
            chunkedData,
            hex("05a1820000"),
            hex("82"),
            chunkedData,
            hex("820000"));
    assertDoesNotThrow(
        () -> ConwayTx.decodeTransaction(tx(MIN_BODY, wits, hex("f6")), MAINNET_MAJOR));

    byte[] aux = cat(hex("a200"), hex("7f61616162ff"), hex("01"), chunkedBytes(hex("0102"), 1));
    byte[] body = bodyWith(7, bstr(Blake2b.hash256(aux)));
    assertDoesNotThrow(() -> ConwayTx.decodeTransaction(tx(body, hex("a0"), aux), MAINNET_MAJOR));
  }
}
