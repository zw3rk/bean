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
import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.bodyWithOutput;
import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.bstr;
import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.cat;
import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.hex;
import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.tx;
import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.txWithBody;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborException;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * A Plutus {@code Data} value the ledger decoder cannot read, and an inline datum without the
 * {@code #6.24} wrapper, are refused on every path that decodes a transaction: the wire decoder,
 * the mempool, the block-body decoders (as a refusal of the block, not a contained transaction) and
 * the forge's input. The stored-output read is not gated. cardano-ledger {@code a8202cd7f3} ({@code
 * Plutus/Data.hs:99-103, :220-239}; plutus-core {@code PlutusCore/Data.hs:208-307}). Every input is
 * hand-built from the rule's shape; the dataset samples mirrored are {@code
 * conway:datum_option/invalid-zap-1/00073-baefd23a28650a01} (no wrapper) and {@code
 * conway:plutus_data/invalid-zap-1/00001-b8605f98285c1057} (a string over 64 bytes).
 */
final class PlutusDataGateCallersTest {

  private static final int MAINNET_MAJOR = 11;
  private static final int DIJKSTRA_MAJOR = 12;

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static final byte[] ADDR = cat(hex("61"), filled(28, 0x2a));
  private static final byte[] H32 = filled(32, 0x20);
  private static final byte[] SECRET = filled(32, 0x42);
  private static final long INPUT_COIN = 10_000_000;
  private static final long FEE = 1_000_000;

  /** A byte string of 64 bytes: a valid datum. */
  private static final byte[] VALID = bstr(filled(64, 0x11));

  /** A byte string of 65 bytes: not a Data value. */
  private static final byte[] NOT_DATA = bstr(filled(65, 0x11));

  /** {@code [1, #6.24(bytes)]}. */
  private static byte[] inlineDatum(byte[] data) {
    return cat(hex("8201d818"), bstr(data));
  }

  /** The same transaction with {@code data} in every position, one position per entry. */
  private static Map<String, byte[]> positions(byte[] data) {
    Map<String, byte[]> m = new LinkedHashMap<>();
    m.put("witness datum", tx(MIN_BODY, cat(hex("a10481"), data), hex("f6")));
    m.put(
        "redeemer data, map form",
        tx(MIN_BODY, cat(hex("a105a182000082"), data, hex("820000")), hex("f6")));
    m.put(
        "redeemer data, list form",
        tx(MIN_BODY, cat(hex("a10581840000"), data, hex("820000")), hex("f6")));
    m.put(
        "inline datum content",
        txWithBody(bodyWithOutput(cat(hex("a300"), bstr(ADDR), hex("010002"), inlineDatum(data)))));
    return m;
  }

  /** The wire decoder ({@code Mempool.Tx.decode}, N2N and N2C ingress). */
  @Test
  void theWireDecoderRefusesANotDataItemInEveryPositionAndAcceptsItsValidTwin() {
    for (int major : new int[] {MAINNET_MAJOR, DIJKSTRA_MAJOR}) {
      Map<String, byte[]> valid = positions(VALID);
      Map<String, byte[]> invalid = positions(NOT_DATA);
      for (String position : valid.keySet()) {
        // The list-form redeemer is refused from decoder version 12 on its own (a different rule).
        boolean listFormAtTwelve = position.endsWith("list form") && major == DIJKSTRA_MAJOR;
        if (!listFormAtTwelve) {
          assertDoesNotThrow(
              () -> ConwayTx.decodeTransaction(valid.get(position), major), position);
        }
        assertThrows(
            CborException.class,
            () -> ConwayTx.decodeTransaction(invalid.get(position), major),
            position + " / major " + major);
      }
    }
  }

  /** No wrapper tag: {@code [1, h'01']} (the sample id above) and a wrong tag. */
  @Test
  void anInlineDatumWithoutTheTag24WrapperIsRefusedOnTheWire() {
    for (byte[] option : List.of(hex("82014101"), hex("820100"), hex("8201d8194101"))) {
      byte[] t = txWithBody(bodyWithOutput(cat(hex("a300"), bstr(ADDR), hex("010002"), option)));
      assertThrows(CborException.class, () -> ConwayTx.decodeTransaction(t, MAINNET_MAJOR));
      assertThrows(CborException.class, () -> ConwayTx.decodeTransaction(t, DIJKSTRA_MAJOR));
    }
  }

  private static byte[] spendBody(Transaction.Input input, byte[] data) {
    return cat(
        hex("a30081"),
        hex("82"),
        bstr(input.txId()),
        hex("00"),
        hex("0181a300"),
        bstr(ADDR),
        hex("01"),
        new CborWriter().writeUInt(INPUT_COIN - FEE).toByteArray(),
        hex("02"),
        inlineDatum(data),
        hex("02"),
        new CborWriter().writeUInt(FEE).toByteArray());
  }

  private static byte[] signedWitnessSet(byte[] body) {
    byte[] vkey = Ed25519.derivePublicKey(SECRET);
    byte[] signature = Ed25519.sign(SECRET, Blake2b.hash256(body));
    return cat(hex("a1008182"), bstr(vkey), bstr(signature));
  }

  private static Mempool fullValidationMempool(Transaction.Input input, boolean dijkstraTip) {
    byte[] keyHash = Blake2b.hash224(Ed25519.derivePublicKey(SECRET));
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(input, new UtxoEntry(INPUT_COIN, Credential.keyHash(keyHash), MultiAsset.EMPTY));
    Mempool mempool = new Mempool(utxo, new ProtocolParams(44, 155_381), 1, 1 << 20);
    if (dijkstraTip) {
      mempool.setDijkstraTip(() -> true);
      assertEquals(12, mempool.protocolMajor());
    }
    assertTrue(mempool.isFullValidationEnabled(), "a ledger-backed, forge-safe mempool");
    return mempool;
  }

  /**
   * Mempool admission and the forge input, on a Conway tip and on a Dijkstra tip: a correctly
   * signed spend whose output carries a not-Data inline datum is refused as malformed and nothing
   * reaches the forge; the same spend with a valid datum is admitted.
   */
  @Test
  void theMempoolRefusesAnInlineDatumThatIsNotDataAndForgesNothing() {
    Transaction.Input input = new Transaction.Input(H32, 0);
    for (boolean dijkstraTip : new boolean[] {false, true}) {
      byte[] goodBody = spendBody(input, VALID);
      byte[] good = tx(goodBody, signedWitnessSet(goodBody), hex("f6"));
      if (dijkstraTip) {
        good = cat(hex("83"), goodBody, signedWitnessSet(goodBody), hex("f6"));
      }
      assertInstanceOf(
          Mempool.Accepted.class, fullValidationMempool(input, dijkstraTip).admit(good));

      byte[] badBody = spendBody(input, NOT_DATA);
      byte[] bad =
          dijkstraTip
              ? cat(hex("83"), badBody, signedWitnessSet(badBody), hex("f6"))
              : tx(badBody, signedWitnessSet(badBody), hex("f6"));
      Mempool mempool = fullValidationMempool(input, dijkstraTip);
      assertInstanceOf(Mempool.Rejected.class, mempool.admit(bad), "dijkstra tip " + dijkstraTip);
      assertTrue(mempool.bodyTxs().isEmpty(), "nothing for the forge to splice");
    }
  }

  /** The block-body decoder: the block is refused, the transaction is not contained. */
  @Test
  void theBlockBodyDecoderRefusesTheBlockInsteadOfContainingTheTransaction() {
    Transaction.Input input = new Transaction.Input(H32, 0);
    for (boolean witnessDatum : new boolean[] {false, true}) {
      for (byte[] data : List.of(VALID, NOT_DATA)) {
        byte[] body = spendBody(input, witnessDatum ? VALID : data);
        byte[] witnessSet =
            witnessDatum
                ? cat(
                    hex("a2008182"),
                    bstr(Ed25519.derivePublicKey(SECRET)),
                    bstr(Ed25519.sign(SECRET, Blake2b.hash256(body))),
                    hex("0481"),
                    data)
                : signedWitnessSet(body);
        List<byte[]> segments =
            List.of(cat(hex("81"), body), cat(hex("81"), witnessSet), hex("a0"), hex("80"));
        if (data == NOT_DATA) {
          assertThrows(
              CborException.class,
              () -> ConwayBlockBody.decode(segments),
              "witness datum " + witnessDatum);
        } else {
          assertTrue(ConwayBlockBody.decode(segments).transactions().get(0).decoded());
        }
      }
    }
  }

  /** The Dijkstra non-segregated block body: the same refusal. */
  @Test
  void theNonSegregatedBlockBodyRefusesTheBlockToo() {
    Transaction.Input input = new Transaction.Input(H32, 0);
    for (byte[] data : List.of(VALID, NOT_DATA)) {
      byte[] body = spendBody(input, data);
      CborWriter w = new CborWriter().writeArrayHeader(4).writeNull().writeArrayHeader(1);
      w.writeArrayHeader(3).writeEncoded(body).writeEncoded(hex("a0")).writeNull();
      w.writeNull().writeNull();
      byte[] block = w.toByteArray();
      if (data == NOT_DATA) {
        assertThrows(CborException.class, () -> ConwayBlockBody.decodeNonSegregated(block));
        assertThrows(
            CborException.class, () -> ConwayBlockBody.decodeNonSegregated(block, DIJKSTRA_MAJOR));
      } else {
        assertEquals(1, ConwayBlockBody.decodeNonSegregated(block).transactions().size());
      }
    }
  }

  /**
   * Stored data at rest is read without throwing: the stored-output read ({@code
   * ConwayTx.decodeTxOutEntry}, the UTxO snapshot and LSM reads) does not apply the gate, whatever
   * the inline datum holds.
   */
  @Test
  void theStoredOutputReadIsNotGated() {
    for (byte[] option : List.of(inlineDatum(NOT_DATA), hex("82014101"), inlineDatum(VALID))) {
      byte[] stored = cat(hex("a300"), bstr(ADDR), hex("01"), hex("1a000f4240"), hex("02"), option);
      assertDoesNotThrow(() -> ConwayTx.decodeTxOutEntry(stored));
    }
  }

  /**
   * {@code normalize} of a part and the transaction-level walks that read stored bytes never
   * refuse.
   */
  @Test
  void theStandaloneEnvelopeReaderRefusesWhatTheWireDecoderRefuses() {
    byte[] bad = positions(NOT_DATA).get("inline datum content");
    assertThrows(CborException.class, () -> com.zw3rk.bean.cbor.TxEnvelope.read(bad));
    assertDoesNotThrow(
        () ->
            com.zw3rk.bean.cbor.TxEnvelope.read(positions(VALID).get("inline datum content")));
  }
}
