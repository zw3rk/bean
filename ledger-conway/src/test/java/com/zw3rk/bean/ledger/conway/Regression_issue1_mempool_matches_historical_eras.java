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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.TxEnvelope;
import com.zw3rk.bean.testkit.HistoricalEraFixtures;
import com.zw3rk.bean.testkit.HistoricalEraFixtures.ChainTx;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * issue#1: {@link Mempool#admitFromEra}, bean's {@code matchTx} (ouroboros-consensus {@code
 * 0ce94ef21} {@code HardFork/Combinator/InjectTxs.hs:215-247}), on real historical transactions,
 * and {@link HardForkApplyTxErrCodec#encodeWrongEra} against upstream's golden encodings.
 */
final class Regression_issue1_mempool_matches_historical_eras {

  private static final HexFormat HEX = HexFormat.of();

  /** The payments whose bytes are also a Conway transaction. */
  private static final List<String> MATCHABLE =
      List.of(
          "shelley-payment",
          "allegra-payment",
          "mary-payment",
          "alonzo-payment",
          "babbage-producer");

  @Test
  @DisplayName("(+) the WrongEra encoder is byte-exact with upstream's goldens")
  void wrongEraEncoderMatchesUpstream() {
    assertArrayEquals(
        HistoricalEraFixtures.golden("ApplyTxErr_WrongEraByron"),
        HardForkApplyTxErrCodec.encodeWrongEra(1, 0),
        "[[1,\"Shelley\"],[0,\"Byron\"]]");
    assertArrayEquals(
        HistoricalEraFixtures.golden("ApplyTxErr_WrongEraShelley"),
        HardForkApplyTxErrCodec.encodeWrongEra(0, 1),
        "[[0,\"Byron\"],[1,\"Shelley\"]]");
    assertArrayEquals(
        HEX.parseHex(
            "8282"
                + "0065"
                + HEX.formatHex("Byron".getBytes())
                + "8206"
                + "66"
                + HEX.formatHex("Conway".getBytes())),
        HardForkApplyTxErrCodec.encodeWrongEra(0, 6));
  }

  @Test
  @DisplayName("(-) raw Byron never matches a Conway or a Dijkstra ledger")
  void byronIsAlwaysWrongEra() {
    byte[] payload =
        HEX.parseHex("8200" + HEX.formatHex(HistoricalEraFixtures.chainTx("byron-tx").tx()));
    Mempool conway = Mempool.witnessesValid(4L << 20);
    Mempool.Rejected r =
        assertInstanceOf(Mempool.Rejected.class, conway.admitFromEra(0, payload, true));
    assertEquals(new Mempool.EraMismatch(0, 6), r.wrongEra().orElseThrow());
    Mempool dijkstra = Mempool.witnessesValid(4L << 20);
    dijkstra.setDijkstraTip(() -> true);
    r = assertInstanceOf(Mempool.Rejected.class, dijkstra.admitFromEra(0, payload, true));
    assertEquals(new Mempool.EraMismatch(0, 7), r.wrongEra().orElseThrow());
    assertEquals(0, conway.size() + dijkstra.size(), "nothing is admitted");
  }

  @Test
  @DisplayName(
      "(-) a historical tx Conway's decoder refuses (key 6 update, empty collateral) is WrongEra")
  void eraSpecificFieldIsWrongEra() {
    // Body key 6 (update) is gone in Conway (Conway/TxBody.hs:259, invalidField); a supplied empty
    // collateral set (key 13) is refused by Conway's guarded field (Conway/TxBody.hs:221-226), as
    // it was not in Babbage (a real mainnet Babbage tx carries one).
    for (String label : List.of("shelley-update", "alonzo-update", "babbage-empty-collateral")) {
      ChainTx t = HistoricalEraFixtures.chainTx(label);
      Mempool mempool = Mempool.witnessesValid(4L << 20);
      Mempool.Rejected r =
          assertInstanceOf(
              Mempool.Rejected.class, mempool.admitFromEra(t.era(), t.tx(), true), label);
      assertEquals(new Mempool.EraMismatch(t.era(), 6), r.wrongEra().orElseThrow(), label);
      assertTrue(r.structured().isEmpty(), label + ": a mismatch, not a ledger-rule failure");
      assertEquals(0, mempool.size(), label);
    }
  }

  @Test
  @DisplayName("(+) a historical tx whose bytes are a Conway tx is admitted as itself: txid, bytes")
  void matchableTxIsAdmittedUnchanged() {
    for (String label : MATCHABLE) {
      ChainTx t = HistoricalEraFixtures.chainTx(label);
      Mempool mempool = Mempool.witnessesValid(4L << 20);
      Mempool.Result result = mempool.admitFromEra(t.era(), t.tx(), true);
      Mempool.Accepted accepted =
          assertInstanceOf(Mempool.Accepted.class, result, label + ": " + result);
      assertArrayEquals(t.txId(), accepted.txId(), label + ": the txid is the chain txid");
      Mempool.Tx held = mempool.snapshot().get(0);
      // Held as a Conway transaction: the received body, witnesses and aux verbatim, in the
      // envelope a stock node re-encodes for it (Alonzo/Tx.hs:489-513, a definite Rec of four).
      TxEnvelope.Parts parts = TxEnvelope.read(t.tx(), 9);
      assertArrayEquals(
          TxEnvelope.conway(parts.body(), parts.witnessSet(), true, parts.auxiliaryData()),
          held.standalone(),
          label + ": the Conway envelope of the received parts");
      assertEquals(6, mempool.tipEraIndex(), label);
    }
  }

  @Test
  @DisplayName("(+/-) a matched Babbage tx is judged by the Conway rules: admitted with its input")
  void matchedTxIsJudgedByTheTipRules() {
    ChainTx producer = HistoricalEraFixtures.chainTx("babbage-producer");
    ChainTx spender = HistoricalEraFixtures.chainTx("babbage-spender");
    Transaction produced = ConwayTx.decodeBody(TxEnvelope.read(producer.tx(), 7).body(), true);
    assertArrayEquals(producer.txId(), produced.txId());
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(
        new Transaction.Input(producer.txId(), 0),
        LedgerValidator.entryOf(produced.outputs().get(0)));

    // (+) Its only input exists: admitted under full Conway validation, same txid.
    Mempool full = new Mempool(utxo, null, 0, 4L << 20);
    Mempool.Result ok = full.admitFromEra(spender.era(), spender.tx(), true);
    Mempool.Accepted accepted = assertInstanceOf(Mempool.Accepted.class, ok, ok.toString());
    assertArrayEquals(spender.txId(), accepted.txId());

    // (-) Its input is missing: the Conway ledger's own failure, not an era mismatch.
    Mempool empty = new Mempool(new HashMap<>(), null, 0, 4L << 20);
    Mempool.Rejected bad =
        assertInstanceOf(
            Mempool.Rejected.class, empty.admitFromEra(spender.era(), spender.tx(), true));
    assertTrue(bad.wrongEra().isEmpty(), "matched, so not WrongEra: " + bad);
    // IL1 (CN78): every input spent, so the MEMPOOL rule's duplicate guard answers before LEDGER's
    // BadInputsUTxO (Conway/Rules/Mempool.hs:116-123).
    assertInstanceOf(
        ConwayApplyTxErr.MempoolFailure.class, bad.structured().orElseThrow(), bad.reason());
  }

  @Test
  @DisplayName("(=) the Conway and Dijkstra arms take the unchanged admission path")
  void currentErasAreUnchanged() {
    ChainTx t = HistoricalEraFixtures.chainTx("conway-payment");
    Mempool a = Mempool.witnessesValid(4L << 20);
    Mempool b = Mempool.witnessesValid(4L << 20);
    Mempool.Result viaEra = a.admitFromEra(6, t.tx(), true);
    Mempool.Result plain = b.admit(t.tx(), true);
    assertEquals(plain.getClass(), viaEra.getClass());
    assertEquals(b.size(), a.size());
  }

  @Test
  @DisplayName("(-) N4: a Conway tx relabelled Babbage fails the Babbage (block-path) decoder")
  void sourceEraDecoderRefusesARelabelledConwayTx() {
    com.zw3rk.bean.testkit.MislabelledEraTxs.Case c =
        com.zw3rk.bean.testkit.MislabelledEraTxs.of("babbage-conway-cert");
    Mempool mempool = Mempool.witnessesValid(4L << 20);
    Mempool.Rejected r =
        assertInstanceOf(Mempool.Rejected.class, mempool.admitFromEra(c.era(), c.tx(), true));
    assertTrue(r.reason().startsWith("not a Babbage transaction"), r.reason());
    assertTrue(r.wrongEra().isEmpty(), "a source-era decode failure, not a mismatch");
    assertEquals(0, mempool.size());
    // The real historical txs pass the same source-era decoder.
    for (String label : MATCHABLE) {
      ChainTx t = HistoricalEraFixtures.chainTx(label);
      assertInstanceOf(
          Mempool.Accepted.class,
          Mempool.witnessesValid(4L << 20).admitFromEra(t.era(), t.tx(), true),
          label);
    }
  }
}
