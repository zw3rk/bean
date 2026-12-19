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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.MuxChannel;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.ProtocolException;
import com.zw3rk.bean.network.protocols.ProtocolViolation;
import com.zw3rk.bean.network.protocols.ProtocolViolationLog;
import java.io.IOException;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Review of 8c9f1c9ed: poison the txids whose bodies failed, and only those. A fault that names
 * its txids (wrong size, repeated, wrong era arm) poisons exactly those; a fault that concerns no
 * body (an unrequested id, more bodies than asked) poisons none and is left to the redial backoff;
 * a {@code MsgReplyTxs} that does not decode at all poisons the whole request; a wrong kind of
 * message or a quiet peer poisons none.
 */
final class Regression_txsub2_poison_targets_failed_bodies {

  private final List<Mux> muxes = new CopyOnWriteArrayList<>();

  @BeforeEach
  void install() {
    PoisonTxIds.install(new PoisonTxIds(4096, 60_000_000_000L));
  }

  @AfterEach
  void tearDown() {
    muxes.forEach(Mux::close);
    PoisonTxIds.install(null);
  }

  private static byte[] tx(int n) {
    byte[] body = new CborWriter().writeMapHeader(1).writeUInt(0).writeUInt(n).toByteArray();
    return new CborWriter()
        .writeArrayHeader(4)
        .writeEncoded(body)
        .writeMapHeader(0)
        .writeBool(true)
        .writeNull()
        .toByteArray();
  }

  /** A tx whose body reads but whose envelope is cut short: undecodable, attributable. */
  private static byte[] cutTx(int n) {
    byte[] body = new CborWriter().writeMapHeader(1).writeUInt(0).writeUInt(n).toByteArray();
    byte[] out = new byte[body.length + 2];
    out[0] = (byte) 0x84;
    System.arraycopy(body, 0, out, 1, body.length);
    out[out.length - 1] = (byte) 0xa1; // a witness map that never ends
    return out;
  }

  private static byte[] bodyId(int n) {
    byte[] body = new CborWriter().writeMapHeader(1).writeUInt(0).writeUInt(n).toByteArray();
    return Blake2b.hash256(body);
  }

  private static byte[] txId(byte[] tx) {
    CborReader r = new CborReader(MemorySegment.ofArray(tx));
    r.readArrayHeader();
    return Blake2b.hash256(r.readRawItem().toArray(ValueLayout.JAVA_BYTE));
  }

  private static TxSubmission2Message.TxIdAndSize ad(byte[] id) {
    return new TxSubmission2Message.TxIdAndSize(id, 20);
  }

  private static Set<String> hexes(List<byte[]> ids) {
    return ids.stream().map(HexFormat.of()::formatHex).collect(Collectors.toSet());
  }

  // ----- onBadReply ----------------------------------------------------------------------------

  /** (+) An undecodable body poisons its own id; a good body beside it is not touched. */
  @Test
  void anUndecodableBodyPoisonsItsOwnIdOnly() {
    byte[] a = tx(1);
    byte[] bad = cutTx(2);
    List<byte[]> out =
        PoisonTxIds.onBadReply(
            List.of(ad(txId(a)), ad(bodyId(2))),
            new TxSubmission2Message.ReplyTxs(List.of(a, bad)),
            "p",
            new ProtocolException("undecodable"));
    assertEquals(hexes(List.of(bodyId(2))), hexes(out));
    assertFalse(PoisonTxIds.contains(txId(a)), "the decoded, verified body stays fetchable");
  }

  /** (+) A fault that names its ids poisons exactly those, though every body decoded. */
  @Test
  void aNamedFaultPoisonsExactlyTheNamedIds() {
    byte[] a = tx(3);
    byte[] b = tx(4);
    List<byte[]> out =
        PoisonTxIds.onBadReply(
            List.of(ad(txId(a)), ad(txId(b))),
            new TxSubmission2Message.ReplyTxs(List.of(a, b)),
            "p",
            PoisonTxIds.offending(new ProtocolException("size"), List.of(txId(b))));
    assertEquals(hexes(List.of(txId(b))), hexes(out));
  }

  /** (−) A fault about no body (an unrequested extra) poisons nothing. */
  @Test
  void aFaultAboutNoBodyPoisonsNothing() {
    byte[] a = tx(5);
    byte[] extra = tx(6);
    List<byte[]> out =
        PoisonTxIds.onBadReply(
            List.of(ad(txId(a))),
            new TxSubmission2Message.ReplyTxs(List.of(a, extra)),
            "p",
            new ProtocolException("not requested"));
    assertTrue(out.isEmpty(), "nothing poisoned");
    assertEquals(0, PoisonTxIds.installed().size());
  }

  /** (+) No reply at all (it did not decode): every requested id. */
  @Test
  void noDecodedReplyPoisonsTheWholeRequest() {
    List<byte[]> out =
        PoisonTxIds.onBadReply(
            List.of(ad(bodyId(7)), ad(bodyId(8))), null, "p", new ProtocolException("x"));
    assertEquals(hexes(List.of(bodyId(7), bodyId(8))), hexes(out));
  }

  // ----- on the wire ---------------------------------------------------------------------------

  private Mux[] connect() throws IOException {
    try (ServerSocket listener = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
      Socket client = new Socket(InetAddress.getLoopbackAddress(), listener.getLocalPort());
      Socket server = listener.accept();
      Mux c = new Mux(new StreamBearer(client.getInputStream(), client.getOutputStream()));
      Mux s = new Mux(new StreamBearer(server.getInputStream(), server.getOutputStream()));
      muxes.add(c);
      muxes.add(s);
      c.start();
      s.start();
      return new Mux[] {c, s};
    }
  }

  private static Thread serve(Mux server, TxInboundLogic logic, List<ProtocolViolation> flagged) {
    TxConsumer pool =
        new TxConsumer() {
          @Override
          public boolean hasTx(byte[] txId) {
            return false;
          }

          @Override
          public void receive(byte[] tx) {}
        };
    TxSubmission2Server responder =
        new TxSubmission2Server(
            server.responderChannel(MiniProtocolId.TX_SUBMISSION2),
            pool,
            "in test",
            ProtocolViolationLog.counting(flagged::add),
            new TxIngestActivity(System::nanoTime),
            TxSubmission2Server.IdlePolicy.defaults(),
            () -> {},
            false,
            logic);
    return Thread.ofVirtual().start(responder::run);
  }

  private static void offerAndAwaitRequest(
      MuxChannel prov, TxSubmission2Message.TxIdAndSize... ids) {
    prov.send(TxSubmission2.encode(new TxSubmission2Message.Init()));
    assertInstanceOf(TxSubmission2Message.RequestTxIds.class, prov.receive(TxSubmission2::decode));
    prov.send(TxSubmission2.encode(new TxSubmission2Message.ReplyTxIds(List.of(ids))));
    assertInstanceOf(TxSubmission2Message.RequestTxs.class, prov.receive(TxSubmission2::decode));
  }

  /** (+) A MsgReplyTxs that does not decode closes the link and poisons the request (V1). */
  @Test
  @Timeout(30)
  void aWholeReplyThatDoesNotDecodePoisonsTheRequest() throws Exception {
    Mux[] pair = connect();
    List<ProtocolViolation> flagged = new CopyOnWriteArrayList<>();
    Thread serving = serve(pair[1], TxInboundLogic.v1(), flagged);
    MuxChannel prov = pair[0].channel(MiniProtocolId.TX_SUBMISSION2);
    offerAndAwaitRequest(prov, ad(bodyId(9)));
    // [3, 5]: MsgReplyTxs whose transaction list is a number.
    prov.send(new CborWriter().writeArrayHeader(2).writeUInt(3).writeUInt(5).toByteArray());
    serving.join(10_000);

    assertEquals(1, flagged.size(), "a violation: " + flagged);
    assertTrue(PoisonTxIds.contains(bodyId(9)), "the requested id is poison");
  }

  /** (−) A well-formed message of the wrong kind where MsgReplyTxs is owed poisons nothing. */
  @Test
  @Timeout(30)
  void aWrongKindOfMessagePoisonsNothing() throws Exception {
    Mux[] pair = connect();
    List<ProtocolViolation> flagged = new CopyOnWriteArrayList<>();
    Thread serving = serve(pair[1], TxInboundLogic.v1(), flagged);
    MuxChannel prov = pair[0].channel(MiniProtocolId.TX_SUBMISSION2);
    offerAndAwaitRequest(prov, ad(bodyId(10)));
    prov.send(TxSubmission2.encode(new TxSubmission2Message.ReplyTxIds(List.of(ad(bodyId(11))))));
    serving.join(10_000);

    assertEquals(1, flagged.size(), "a violation: " + flagged);
    assertFalse(PoisonTxIds.contains(bodyId(10)));
    assertEquals(0, PoisonTxIds.installed().size());
  }

  /** (+) V2: of two bodies, the one off its advertised size is poison; the other is not. */
  @Test
  @Timeout(30)
  void aWrongSizedBodyAloneIsPoisonUnderV2() throws Exception {
    TxInboundV2Policy policy = TxInboundV2Policy.defaults();
    TxInboundLogic v2 =
        new TxInboundLogic(
            TxSubmissionLogicVersion.V2,
            new TxInboundV2Registry(policy, System::nanoTime, 99, l -> true),
            0);
    Mux[] pair = connect();
    List<ProtocolViolation> flagged = new CopyOnWriteArrayList<>();
    Thread serving = serve(pair[1], v2, flagged);
    MuxChannel prov = pair[0].channel(MiniProtocolId.TX_SUBMISSION2);
    byte[] a = tx(12);
    byte[] b = tx(13);
    offerAndAwaitRequest(
        prov,
        new TxSubmission2Message.TxIdAndSize(txId(a), TxSubmission2.advertisedTxSize(a.length)),
        new TxSubmission2Message.TxIdAndSize(
            txId(b), TxSubmission2.advertisedTxSize(b.length) + 1000));
    prov.send(TxSubmission2.encode(new TxSubmission2Message.ReplyTxs(List.of(a, b))));
    serving.join(10_000);

    assertEquals(1, flagged.size(), "a violation: " + flagged);
    assertTrue(flagged.getFirst().detail().contains("ProtocolErrorTxSizeError"), "" + flagged);
    assertTrue(PoisonTxIds.contains(txId(b)), "the wrong-sized body's id is poison");
    assertFalse(PoisonTxIds.contains(txId(a)), "the right-sized one is not");
  }
}
