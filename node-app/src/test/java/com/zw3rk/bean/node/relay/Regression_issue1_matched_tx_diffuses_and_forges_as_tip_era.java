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
package com.zw3rk.bean.node.relay;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.TxEnvelope;
import com.zw3rk.bean.consensus.BlockForge;
import com.zw3rk.bean.ledger.conway.BlockBody;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.MuxChannel;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.txsubmission2.TxSubmission2;
import com.zw3rk.bean.network.protocols.txsubmission2.TxSubmission2Client;
import com.zw3rk.bean.network.protocols.txsubmission2.TxSubmission2Message;
import com.zw3rk.bean.testkit.HistoricalEraFixtures;
import com.zw3rk.bean.testkit.HistoricalEraFixtures.ChainTx;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * issue#1: a historical-era transaction that matched the tip era is held, re-diffused and forged as
 * a tip-era transaction, as upstream does — its mempool holds the matched tx at the ledger's index
 * ({@code applyHelper}, ouroboros-consensus {@code 0ce94ef21} {@code
 * HardFork/Combinator/Mempool.hs:523}) and announces {@code txId (txForgetValidated tx)} of it
 * ({@code NodeKernel.hs:921}). The txid and the witnesses are the received ones.
 */
final class Regression_issue1_matched_tx_diffuses_and_forges_as_tip_era {

  private final List<Mux> muxes = new ArrayList<>();

  @AfterEach
  void tearDown() {
    muxes.forEach(Mux::close);
  }

  private static Mempool holding(ChainTx t) {
    Mempool mempool = Mempool.witnessesValid(4L << 20);
    assertInstanceOf(Mempool.Accepted.class, mempool.admitFromEra(t.era(), t.tx(), true));
    return mempool;
  }

  @Test
  @Timeout(60)
  @DisplayName("(+) a matched Shelley tx is announced and served under the Conway arm, same txid")
  void matchedTxIsDiffusedUnderTheTipArm() throws Exception {
    ChainTx t = HistoricalEraFixtures.chainTx("shelley-payment");
    Mempool mempool = holding(t);
    PipedInputStream clientIn = new PipedInputStream(1 << 16);
    PipedInputStream serverIn = new PipedInputStream(1 << 16);
    Mux ours = new Mux(new StreamBearer(clientIn, new PipedOutputStream(serverIn)));
    Mux peer = new Mux(new StreamBearer(serverIn, new PipedOutputStream(clientIn)));
    muxes.add(ours);
    muxes.add(peer);
    ours.start();
    peer.start();
    TxSubmission2Client client =
        new TxSubmission2Client(
            ours.channel(MiniProtocolId.TX_SUBMISSION2),
            MempoolTxProvider.unsafeAllowRelaxed(mempool),
            mempool::tipEraIndex);
    Thread.ofVirtual().start(client::run);
    MuxChannel inbound = peer.responderChannel(MiniProtocolId.TX_SUBMISSION2);
    assertInstanceOf(TxSubmission2Message.Init.class, inbound.receive(TxSubmission2::decode));
    inbound.send(TxSubmission2.encode(new TxSubmission2Message.RequestTxIds(true, 0, 1)));
    TxSubmission2Message.ReplyTxIds ids =
        assertInstanceOf(
            TxSubmission2Message.ReplyTxIds.class, inbound.receive(TxSubmission2::decode));
    assertEquals(1, ids.txIds().size());
    assertEquals(6, ids.txIds().get(0).era(), "announced under the Conway arm");
    assertArrayEquals(t.txId(), ids.txIds().get(0).txId(), "with the chain txid");
    inbound.send(
        TxSubmission2.encode(new TxSubmission2Message.RequestTxs(List.of(t.txId()), List.of(6))));
    TxSubmission2Message.ReplyTxs txs =
        assertInstanceOf(
            TxSubmission2Message.ReplyTxs.class, inbound.receive(TxSubmission2::decode));
    assertEquals(6, txs.eraOf(0), "served under the Conway arm");
    TxEnvelope.Parts parts = TxEnvelope.read(t.tx(), 9);
    assertArrayEquals(
        TxEnvelope.conway(parts.body(), parts.witnessSet(), true, parts.auxiliaryData()),
        txs.txs().get(0),
        "the received parts in the Conway envelope (what a stock node relays)");
  }

  @Test
  @DisplayName("(+) a matched Shelley and Babbage tx forge into a valid Conway body, same txids")
  void matchedTxsForgeIntoAConwayBody() {
    List<ChainTx> fixtures =
        List.of(
            HistoricalEraFixtures.chainTx("shelley-payment"),
            HistoricalEraFixtures.chainTx("babbage-producer"));
    Mempool mempool = Mempool.witnessesValid(4L << 20);
    for (ChainTx t : fixtures) {
      assertInstanceOf(Mempool.Accepted.class, mempool.admitFromEra(t.era(), t.tx(), true));
    }
    BlockBody forged =
        BlockForge.body(mempool.snapshot().stream().map(tx -> tx.toRawTx().orElseThrow()).toList());
    // The strict Conway body decoder (preConway = false) reads it back.
    ConwayBlockBody decoded =
        ConwayBlockBody.decode(
            List.of(
                forged.transactionBodies(),
                forged.transactionWitnessSets(),
                forged.auxiliaryDataSet(),
                forged.invalidTransactions()));
    assertEquals(2, decoded.transactions().size());
    for (int i = 0; i < fixtures.size(); i++) {
      ChainTx t = fixtures.get(i);
      TxEnvelope.Parts parts = TxEnvelope.read(t.tx(), 9);
      assertArrayEquals(t.txId(), decoded.transactions().get(i).tx().txId(), t.label());
      assertArrayEquals(
          parts.witnessSet(), decoded.transactions().get(i).witnessBytes(), t.label() + ": wits");
      assertTrue(decoded.transactions().get(i).valid(), t.label());
    }
  }
}
