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
package com.zw3rk.bean.network.protocols.txsubmission2;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.network.protocols.ProtocolException;
import com.zw3rk.bean.testkit.HistoricalEraFixtures;
import com.zw3rk.bean.testkit.HistoricalEraFixtures.ChainTx;
import java.io.ByteArrayOutputStream;
import java.lang.foreign.MemorySegment;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * issue#1: TxSubmission2 decodes the txid and tx arms of <b>every</b> Cardano era, as upstream's
 * hard-fork codecs do on N2N V14..V16 ({@code SerialiseNodeToNode.hs:154-166}, every arm enabled by
 * {@code CardanoNodeToNodeVersion2}, {@code Cardano/Node.hs:285-298} at {@code 0ce94ef21}). The
 * oracle is upstream's own encoder: the {@code CardanoNodeToNodeVersion2} golden {@code GenTx_*} /
 * {@code GenTxId_*} files, plus real chain transactions of every historical era.
 *
 * <p>Before the fix, every pre-Conway arm was a {@code ProtocolException} ("not yet decodable"),
 * which ends the peer's responder.
 */
final class Regression_issue1_txsubmission2_decodes_every_era_arm {

  private static final HexFormat HEX = HexFormat.of();

  private static TxSubmission2Message decode(byte[] bytes) {
    return TxSubmission2.decode(new CborReader(MemorySegment.ofArray(bytes)));
  }

  private static byte[] cat(byte[]... parts) {
    ByteArrayOutputStream o = new ByteArrayOutputStream();
    for (byte[] p : parts) {
      o.write(p, 0, p.length);
    }
    return o.toByteArray();
  }

  /** {@code [1, [[genTxId, 100]]]}: a ReplyTxIds carrying {@code genTxId} verbatim. */
  private static byte[] replyTxIds(byte[] genTxId) {
    return cat(HEX.parseHex("820181" + "82"), genTxId, HEX.parseHex("1864"));
  }

  /** {@code [3, [genTx]]}: a ReplyTxs carrying {@code genTx} verbatim. */
  private static byte[] replyTxs(byte[] genTx) {
    return cat(HEX.parseHex("820381"), genTx);
  }

  /** The upstream {@code GenTx} of a real chain transaction of its own era. */
  private static byte[] genTxOf(ChainTx t) {
    if (t.era() == 0) {
      // [0, [0, ATxAux]]: a Byron MempoolTx, no tag 24 (MempoolPayload.hs:72-80).
      return cat(HEX.parseHex("8200" + "8200"), t.tx());
    }
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(t.era())
        .writeCborInCbor(t.tx())
        .toByteArray();
  }

  @Test
  @DisplayName("(+) every era's upstream GenTxId decodes, keeps its arm, and re-encodes byte-exact")
  void everyGoldenGenTxIdDecodesAndReencodes() {
    for (int era = 0; era < HistoricalEraFixtures.ERAS.size(); era++) {
      String name = HistoricalEraFixtures.ERAS.get(era);
      byte[] golden = HistoricalEraFixtures.golden("GenTxId_" + name);
      TxSubmission2Message.ReplyTxIds reply =
          assertInstanceOf(TxSubmission2Message.ReplyTxIds.class, decode(replyTxIds(golden)), name);
      TxSubmission2Message.TxIdAndSize id = reply.txIds().get(0);
      assertEquals(era, id.era() & 0xFF, name + ": the era arm is kept");
      assertArrayEquals(
          Arrays.copyOfRange(golden, golden.length - 32, golden.length), id.txId(), name);
      // Requesting it again writes upstream's bytes: [2, [_ genTxId ]].
      byte[] request =
          TxSubmission2.encode(
              new TxSubmission2Message.RequestTxs(List.of(id.txId()), List.of(id.era())));
      assertArrayEquals(
          cat(HEX.parseHex("82029f"), golden, HEX.parseHex("ff")), request, name + " re-encodes");
    }
  }

  @Test
  @DisplayName("(+) every era's upstream GenTx decodes in a ReplyTxs under its own arm")
  void everyGoldenGenTxDecodes() {
    for (int era = 0; era < HistoricalEraFixtures.ERAS.size(); era++) {
      String name = HistoricalEraFixtures.ERAS.get(era);
      byte[] golden = HistoricalEraFixtures.golden("GenTx_" + name);
      TxSubmission2Message.ReplyTxs reply =
          assertInstanceOf(TxSubmission2Message.ReplyTxs.class, decode(replyTxs(golden)), name);
      assertEquals(era, reply.eraOf(0) & 0xFF, name + ": the era arm is kept");
      CborReader r = new CborReader(MemorySegment.ofArray(golden));
      r.readArrayHeader();
      r.readUInt();
      byte[] payload =
          era == 0
              ? r.readRawItem().toArray(java.lang.foreign.ValueLayout.JAVA_BYTE)
              : r.readCborInCbor().toArray(java.lang.foreign.ValueLayout.JAVA_BYTE);
      assertArrayEquals(payload, reply.txs().get(0), name + ": the payload is kept verbatim");
    }
  }

  @Test
  @DisplayName("(+) a real chain tx of every era decodes, and its txid is the chain's")
  void realChainTxsDecodeAndHashAsOnChain() {
    for (ChainTx t : HistoricalEraFixtures.chainTxs()) {
      byte[] genTx = genTxOf(t);
      TxSubmission2Message.ReplyTxs reply =
          assertInstanceOf(TxSubmission2Message.ReplyTxs.class, decode(replyTxs(genTx)), t.label());
      byte[] payload = reply.txs().get(0);
      assertArrayEquals(
          t.txId(),
          TxSubmission2Server.txIdOf(payload, reply.eraOf(0)),
          t.label() + ": the body-binding txid is the chain txid");
    }
  }

  @Test
  @DisplayName("(+) a historical arm's body is framed at that era's decoder version, not at 12")
  void historicalArmReadsAtItsOwnDecoderVersion() {
    // A Babbage tx whose output value record is framed header-first (9f ff …): valid below decoder
    // version 12 (TxEnvelopeRecordFramingTest), so Babbage (7) and Conway (9) read it, Dijkstra
    // (12)
    // does not.
    String inputs = "d9010281825820" + "11".repeat(32) + "00";
    String ma = "a1581c" + "00".repeat(28) + "a1416101";
    byte[] body =
        HEX.parseHex(
            "a3"
                + "00"
                + inputs
                + "0181"
                + "82"
                + "4401020304"
                + "9fff1a000f4240"
                + ma
                + "021a00030d40");
    byte[] tx = cat(HEX.parseHex("84"), body, HEX.parseHex("a0" + "f5" + "f6"));
    assertArrayEquals(Blake2b.hash256(body), TxSubmission2Server.txIdOf(tx, 5), "Babbage reads it");
    assertArrayEquals(Blake2b.hash256(body), TxSubmission2Server.txIdOf(tx, 6), "Conway reads it");
    assertThrows(
        ProtocolException.class, () -> TxSubmission2Server.txIdOf(tx, 7), "Dijkstra does not");
  }

  @Test
  @DisplayName("(-) an era index past Dijkstra is still refused, in a txid and in a tx")
  void unknownEraIndexIsStillRefused() {
    byte[] hash = new byte[32];
    for (String era : List.of("08", "18ff", "1bffffffffffffffff", "1b0000000100000006")) {
      byte[] id = cat(HEX.parseHex("82" + era + "5820"), hash);
      assertThrows(ProtocolException.class, () -> decode(replyTxIds(id)), "txid era " + era);
      byte[] tx = HEX.parseHex("82" + era + "d81844" + "83a0a0f6");
      assertThrows(RuntimeException.class, () -> decode(replyTxs(tx)), "tx era " + era);
    }
  }

  @Test
  @DisplayName("(-) a malformed Byron arm is refused: unknown kind, a non-Byron payload, a flat id")
  void malformedByronArmIsRefused() {
    byte[] hash = new byte[32];
    // GenTxId [0, [4, h]]: kind 4 does not exist.
    assertThrows(
        ProtocolException.class, () -> decode(replyTxIds(cat(HEX.parseHex("820082045820"), hash))));
    // GenTxId [0, h]: a Shelley-shaped id under the Byron arm.
    assertThrows(
        RuntimeException.class, () -> decode(replyTxIds(cat(HEX.parseHex("82005820"), hash))));
    // GenTx [0, #6.24(tx)]: a Shelley-shaped tx under the Byron arm.
    assertThrows(
        RuntimeException.class, () -> decode(replyTxs(HEX.parseHex("8200d8184483a0a0f6"))));
    // GenTx [0, [0, [tx]]]: an ATxAux without its witnesses.
    assertThrows(
        RuntimeException.class, () -> decode(replyTxs(HEX.parseHex("82008200818380" + "80a0"))));
  }

  @Test
  @DisplayName("(-) a historical arm whose payload is not a tx of that era is refused at the codec")
  void historicalPayloadOfTheWrongShapeIsRefused() {
    // A Babbage payment (with is_valid) under the Shelley arm, and a Conway-only body key (19)
    // under the Babbage arm: not a tx of the named era, so upstream's source-era decoder fails.
    byte[] babbage = HistoricalEraFixtures.chainTx("babbage-empty-collateral").tx();
    byte[] underShelley =
        new CborWriter().writeArrayHeader(2).writeUInt(1).writeCborInCbor(babbage).toByteArray();
    assertThrows(RuntimeException.class, () -> decode(replyTxs(underShelley)));
    byte[] key19 =
        HEX.parseHex("84" + "a4" + "0080" + "0180" + "0200" + "13a0" + "a0" + "f5" + "f6");
    byte[] underBabbage =
        new CborWriter().writeArrayHeader(2).writeUInt(5).writeCborInCbor(key19).toByteArray();
    assertThrows(RuntimeException.class, () -> decode(replyTxs(underBabbage)));
  }
}
