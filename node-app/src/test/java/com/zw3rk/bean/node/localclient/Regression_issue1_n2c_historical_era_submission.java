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
package com.zw3rk.bean.node.localclient;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.MuxChannel;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.handshake.NodeToClientHandshake;
import com.zw3rk.bean.network.protocols.localtxsubmission.LocalTxSubmission;
import com.zw3rk.bean.network.protocols.localtxsubmission.LocalTxSubmissionMessage;
import com.zw3rk.bean.testkit.HistoricalEraFixtures;
import com.zw3rk.bean.testkit.HistoricalEraFixtures.ChainTx;
import java.lang.foreign.MemorySegment;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.channels.Channels;
import java.nio.channels.SocketChannel;
import java.nio.file.Path;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * issue#1, N2C: a LocalTxSubmission {@code GenTx} of a historical era is decoded and matched to the
 * ledger's era, as upstream's {@code addLocalTxs} → {@code applyHelper} → {@code matchTx} does
 * (ouroboros-consensus {@code 0ce94ef21} {@code MiniProtocol/LocalTxSubmission/Server.hs:21-38},
 * {@code HardFork/Combinator/Mempool.hs:445-525}, {@code InjectTxs.hs:215-247}). A matching tx is
 * accepted; one that does not match gets upstream's {@code HardForkApplyTxErrWrongEra} reject, in
 * band. Before the fix every pre-Conway tag was a text reject {@code "malformed GenTx: unsupported
 * GenTx era index"} that no Haskell client can decode.
 */
final class Regression_issue1_n2c_historical_era_submission {

  private static final long MAGIC = 42L;
  private static final int LOCAL_TX_SUBMISSION = 6;
  private static final HexFormat HEX = HexFormat.of();

  /** The upstream GenTx of a real transaction of its own era. */
  private static byte[] genTxOf(ChainTx t) {
    if (t.era() == 0) {
      return new CborWriter()
          .writeArrayHeader(2)
          .writeUInt(0)
          .writeArrayHeader(2)
          .writeUInt(0)
          .writeEncoded(t.tx())
          .toByteArray();
    }
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(t.era())
        .writeCborInCbor(t.tx())
        .toByteArray();
  }

  /** {@code [[txEra, name], [ledgerEra, name]]}. */
  private static byte[] wrongEra(int txEra, String txName, int ledgerEra, String ledgerName) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeArrayHeader(2)
        .writeUInt(txEra)
        .writeText(txName)
        .writeArrayHeader(2)
        .writeUInt(ledgerEra)
        .writeText(ledgerName)
        .toByteArray();
  }

  private interface Client {
    LocalTxSubmissionMessage submit(byte[] genTx);
  }

  private interface Body {
    void run(Client client) throws Exception;
  }

  private static void withClient(Mempool mempool, Body body) throws Exception {
    Path socket = Path.of("/tmp", "cb-issue1-" + System.nanoTime() + ".sock");
    try (NodeToClientServer server = new NodeToClientServer(socket, MAGIC, mempool)) {
      server.start();
      try (SocketChannel channel = SocketChannel.open(StandardProtocolFamily.UNIX)) {
        channel.connect(UnixDomainSocketAddress.of(socket));
        Mux mux =
            new Mux(
                new StreamBearer(
                    Channels.newInputStream(channel), Channels.newOutputStream(channel)));
        mux.start();
        try {
          assertTrue(NodeToClientHandshake.negotiate(mux.channel(0), MAGIC).accepted());
          MuxChannel submission = mux.channel(LOCAL_TX_SUBMISSION);
          body.run(
              genTx -> {
                submission.send(LocalTxSubmission.submitTx(genTx));
                return submission.receive(LocalTxSubmission::decode);
              });
        } finally {
          mux.close();
        }
      }
    }
  }

  @Test
  @Timeout(60)
  @DisplayName("(+) a historical tx whose bytes are a Conway tx is accepted, held as Conway")
  void matchableHistoricalTxsAreAccepted() throws Exception {
    for (String label :
        List.of(
            "shelley-payment",
            "allegra-payment",
            "mary-payment",
            "alonzo-payment",
            "babbage-producer")) {
      ChainTx t = HistoricalEraFixtures.chainTx(label);
      Mempool mempool = Mempool.witnessesValid(4L << 20);
      withClient(
          mempool,
          client -> {
            LocalTxSubmissionMessage reply = client.submit(genTxOf(t));
            assertInstanceOf(LocalTxSubmissionMessage.AcceptTx.class, reply, label + ": " + reply);
          });
      assertEquals(1, mempool.size(), label);
      assertArrayEquals(t.txId(), mempool.snapshot().get(0).transaction().txId(), label);
      com.zw3rk.bean.cbor.TxEnvelope.Parts parts = com.zw3rk.bean.cbor.TxEnvelope.read(t.tx(), 9);
      assertArrayEquals(
          com.zw3rk.bean.cbor.TxEnvelope.conway(
              parts.body(), parts.witnessSet(), true, parts.auxiliaryData()),
          mempool.snapshot().get(0).standalone(),
          label + ": the received parts, in the Conway envelope");
    }
  }

  @Test
  @Timeout(60)
  @DisplayName("(-) raw Byron and an era-specific field get upstream's WrongEra reject, in band")
  void unmatchableHistoricalTxsGetTheWrongEraReject() throws Exception {
    Mempool mempool = Mempool.witnessesValid(4L << 20);
    withClient(
        mempool,
        client -> {
          LocalTxSubmissionMessage.RejectTx byron =
              assertInstanceOf(
                  LocalTxSubmissionMessage.RejectTx.class,
                  client.submit(genTxOf(HistoricalEraFixtures.chainTx("byron-tx"))));
          assertArrayEquals(wrongEra(0, "Byron", 6, "Conway"), byron.reason());
          LocalTxSubmissionMessage.RejectTx shelley =
              assertInstanceOf(
                  LocalTxSubmissionMessage.RejectTx.class,
                  client.submit(genTxOf(HistoricalEraFixtures.chainTx("shelley-update"))));
          assertArrayEquals(wrongEra(1, "Shelley", 6, "Conway"), shelley.reason());
          LocalTxSubmissionMessage.RejectTx alonzo =
              assertInstanceOf(
                  LocalTxSubmissionMessage.RejectTx.class,
                  client.submit(genTxOf(HistoricalEraFixtures.chainTx("alonzo-update"))));
          assertArrayEquals(wrongEra(4, "Alonzo", 6, "Conway"), alonzo.reason());
          LocalTxSubmissionMessage.RejectTx babbage =
              assertInstanceOf(
                  LocalTxSubmissionMessage.RejectTx.class,
                  client.submit(
                      genTxOf(HistoricalEraFixtures.chainTx("babbage-empty-collateral"))));
          assertArrayEquals(wrongEra(5, "Babbage", 6, "Conway"), babbage.reason());
          // The connection is still up: a Conway submission on it is answered.
          assertInstanceOf(
              LocalTxSubmissionMessage.AcceptTx.class,
              client.submit(genTxOf(HistoricalEraFixtures.chainTx("conway-payment"))));
        });
    assertEquals(1, mempool.size(), "only the Conway tx is held");
  }

  @Test
  @Timeout(60)
  @DisplayName("(-) a matched tx that breaks a Conway rule gets the Conway ledger's own reject")
  void matchedButInvalidGetsTheConwayFailure() throws Exception {
    Mempool full = new Mempool(new java.util.HashMap<>(), null, 0, 4L << 20);
    withClient(
        full,
        client -> {
          LocalTxSubmissionMessage.RejectTx reject =
              assertInstanceOf(
                  LocalTxSubmissionMessage.RejectTx.class,
                  client.submit(genTxOf(HistoricalEraFixtures.chainTx("babbage-spender"))));
          // encodeEitherMismatch Right: [[6, ApplyTxError]] — the era's own failure
          // (BadInputsUTxO),
          // not a mismatch.
          assertArrayEquals(HEX.parseHex("818206"), java.util.Arrays.copyOf(reject.reason(), 3));
        });
  }

  @Test
  @Timeout(60)
  @DisplayName(
      "(=) every upstream golden GenTx gets an answer; past Dijkstra and malformed stay text")
  void everyGoldenIsAnsweredAndBadInputStaysRejected() throws Exception {
    Mempool mempool = Mempool.witnessesValid(4L << 20);
    withClient(
        mempool,
        client -> {
          for (String era : HistoricalEraFixtures.ERAS) {
            LocalTxSubmissionMessage reply =
                client.submit(HistoricalEraFixtures.golden("GenTx_" + era));
            assertTrue(
                reply instanceof LocalTxSubmissionMessage.AcceptTx
                    || reply instanceof LocalTxSubmissionMessage.RejectTx,
                era + ": " + reply);
            if (reply instanceof LocalTxSubmissionMessage.RejectTx r) {
              String text = new String(r.reason(), java.nio.charset.StandardCharsets.ISO_8859_1);
              assertTrue(
                  !text.contains("unsupported GenTx era index"),
                  era + ": judged, not refused for its era tag: " + text);
            }
          }
          // Q2: an index past Dijkstra and a historical arm without tag 24 are text rejects; the
          // connection stays up.
          for (String bad : List.of("8208" + "d8184483a0a0f6", "8205" + "84a0a0f5f6")) {
            LocalTxSubmissionMessage.RejectTx r =
                assertInstanceOf(
                    LocalTxSubmissionMessage.RejectTx.class, client.submit(HEX.parseHex(bad)));
            assertEquals(3, new CborReader(MemorySegment.ofArray(r.reason())).peekMajorType(), bad);
          }
          assertInstanceOf(
              LocalTxSubmissionMessage.AcceptTx.class,
              client.submit(genTxOf(HistoricalEraFixtures.chainTx("conway-payment"))));
        });
  }

  @Test
  @Timeout(60)
  @DisplayName("(-) N4: a Conway tx relabelled with an older era gets a text reject, in band")
  void relabelledConwayTxsAreRefusedAsMalformed() throws Exception {
    Mempool mempool = Mempool.witnessesValid(4L << 20);
    withClient(
        mempool,
        client -> {
          for (com.zw3rk.bean.testkit.MislabelledEraTxs.Case c :
              com.zw3rk.bean.testkit.MislabelledEraTxs.all()) {
            byte[] genTx =
                new CborWriter()
                    .writeArrayHeader(2)
                    .writeUInt(c.era())
                    .writeCborInCbor(c.tx())
                    .toByteArray();
            LocalTxSubmissionMessage.RejectTx r =
                assertInstanceOf(
                    LocalTxSubmissionMessage.RejectTx.class, client.submit(genTx), c.label());
            assertEquals(
                3,
                new CborReader(MemorySegment.ofArray(r.reason())).peekMajorType(),
                c.label() + ": a text reject (Q2), not an accept or a WrongEra");
          }
          assertInstanceOf(
              LocalTxSubmissionMessage.AcceptTx.class,
              client.submit(genTxOf(HistoricalEraFixtures.chainTx("conway-payment"))),
              "the connection is still up");
        });
    assertEquals(1, mempool.size(), "only the Conway tx is held");
  }
}
