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
package com.zw3rk.bean.network.protocols.handshake;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.StreamBearer;
import java.io.IOException;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.lang.foreign.MemorySegment;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * N-HS-RESIDUE: the responder decodes a proposal as ouroboros-network does
 * ({@code ouroboros-network/framework/lib/Ouroboros/Network/Protocol/Handshake/Codec.hs} and
 * {@code Client.hs} {@code acceptOrRefuse}, at {@code a3d8017e7}).
 *
 * <ul>
 *   <li>(a) {@code decodeVersions} reads a definite map whose recognised keys are strictly
 *       ascending; an out-of-order or repeated recognised version fails the message. bean accepted
 *       both, and an indefinite map. Unrecognised keys do not take part in the order.
 *   <li>(b) only the chosen version's data is decoded; if it fails, the reply is {@code MsgRefuse
 *       (HandshakeDecodeError version text)}. bean failed the whole proposal instead, even for a
 *       version it would not choose.
 * </ul>
 */
final class Regression_n_hs_residue_decode_versions {

  private static final long MAGIC = 2;
  private static final int N2C = 0x8000;
  /** Bound the wait for a reply, so a responder that never answers fails fast. */
  private static final long REPLY_NANOS = 5_000_000_000L;

  private Mux clientMux;
  private Mux serverMux;

  @AfterEach
  void tearDown() {
    if (clientMux != null) {
      clientMux.close();
    }
    if (serverMux != null) {
      serverMux.close();
    }
  }

  // ---- proposal builders -------------------------------------------------------------------

  /** A version entry: its key and a writer for its data term. */
  private record Entry(long key, java.util.function.Consumer<CborWriter> data) {}

  private static Entry n2n(int version) {
    return new Entry(
        version,
        w -> w.writeArrayHeader(4).writeUInt(MAGIC).writeBool(false).writeUInt(0).writeBool(false));
  }

  private static Entry n2nArity3(int version) {
    return new Entry(version, w -> w.writeArrayHeader(3).writeUInt(MAGIC).writeBool(false).writeUInt(0));
  }

  private static Entry n2c(int version) {
    return new Entry(N2C | version, w -> w.writeArrayHeader(2).writeUInt(MAGIC).writeBool(false));
  }

  private static Entry n2cBareMagic(int version) {
    return new Entry(N2C | version, w -> w.writeUInt(MAGIC));
  }

  private static byte[] proposal(Entry... entries) {
    CborWriter w = new CborWriter().writeArrayHeader(2).writeUInt(0).writeMapHeader(entries.length);
    for (Entry e : entries) {
      w.writeUInt(e.key());
      e.data().accept(w);
    }
    return w.toByteArray();
  }

  private static byte[] indefiniteProposal(Entry... entries) {
    CborWriter w = new CborWriter().writeArrayHeader(2).writeUInt(0);
    w.writeEncoded(new byte[] {(byte) 0xbf});
    for (Entry e : entries) {
      w.writeUInt(e.key());
      e.data().accept(w);
    }
    return w.writeBreak().toByteArray();
  }

  private static CborReader reader(byte[] bytes) {
    return new CborReader(MemorySegment.ofArray(bytes));
  }

  // ---- (a) order, repeats, definite map ----------------------------------------------------

  /** (−) N2N: an out-of-order or repeated recognised version fails the proposal. */
  @Test
  void n2nRefusesUnorderedAndRepeatedVersions() {
    for (byte[] bad :
        List.of(
            proposal(n2n(15), n2n(14)),
            proposal(n2n(14), n2n(14)),
            indefiniteProposal(n2n(14), n2n(15)))) {
      assertThrows(HandshakeException.class, () -> Handshake.decodeOffers(reader(bad)));
    }
  }

  /** (+) N2N: unrecognised keys are skipped and take no part in the order. */
  @Test
  void n2nSkipsUnrecognisedKeysWithoutOrdering() {
    var offers =
        Handshake.decodeOffers(reader(proposal(n2n(14), n2n(99), n2n(3), n2n(15), n2c(16))));
    assertEquals(Set.of(14, 15), offers.keySet());
    // bean's own encoder (the shape cardano-node's encodeVersions writes) still decodes.
    assertEquals(
        10,
        Handshake.decodeOffers(reader(Handshake.proposeVersions(MAGIC, 7, 16, false))).size());
  }

  /** (−) N2C: an out-of-order or repeated recognised version fails the proposal. */
  @Test
  void n2cRefusesUnorderedAndRepeatedVersions() {
    for (byte[] bad :
        List.of(
            proposal(n2c(17), n2c(16)),
            proposal(n2c(16), n2c(16)),
            indefiniteProposal(n2c(16), n2c(17)))) {
      assertThrows(HandshakeException.class, () -> NodeToClientHandshake.decodeOffers(reader(bad)));
    }
  }

  /** (+) N2C: cardano-cli's ascending table decodes; unrecognised keys take no part. */
  @Test
  void n2cAcceptsAscendingTablesAndSkipsUnrecognisedKeys() {
    var offers =
        NodeToClientHandshake.decodeOffers(reader(proposal(n2c(16), n2n(14), n2c(9), n2c(17))));
    assertEquals(Set.of(16, 17), offers.keySet());
    assertEquals(
        8,
        NodeToClientHandshake.decodeOffers(reader(NodeToClientHandshake.proposeVersions(MAGIC, 16, 23)))
            .size());
  }

  // ---- (b) only the chosen version's data is decoded ---------------------------------------

  private void connect() throws IOException {
    PipedInputStream clientIn = new PipedInputStream(1 << 16);
    PipedInputStream serverIn = new PipedInputStream(1 << 16);
    clientMux = new Mux(new StreamBearer(clientIn, new PipedOutputStream(serverIn)));
    serverMux = new Mux(new StreamBearer(serverIn, new PipedOutputStream(clientIn)));
    clientMux.start();
    serverMux.start();
  }

  /** The server's reply as {@code "accept:<version>"} or {@code "decodeError:<version>"}. */
  private static String reply(CborReader r) {
    r.readArrayHeader();
    long tag = r.readUInt();
    if (tag == 1) {
      return "accept:" + (r.readUInt() & ~N2C);
    }
    if (tag == 2) {
      r.readArrayHeader();
      long code = r.readUInt();
      if (code == 1) {
        long version = r.readUInt() & ~N2C;
        r.readTextString();
        return "decodeError:" + version;
      }
      return "refuse:" + code;
    }
    return "tag:" + tag;
  }

  private <T> String exchange(byte[] proposal, Supplier<T> serve, AtomicReference<T> result)
      throws InterruptedException {
    Thread server = Thread.ofVirtual().start(() -> result.set(serve.get()));
    var channel = clientMux.channel(MiniProtocolId.HANDSHAKE);
    channel.send(proposal);
    String answer = channel.receive(Regression_n_hs_residue_decode_versions::reply, REPLY_NANOS);
    server.join(java.time.Duration.ofSeconds(5));
    return answer;
  }

  /** (−) N2N: the chosen (highest) version's data is malformed: HandshakeDecodeError for it. */
  @Test
  @Timeout(15)
  void n2nAnswersAMalformedChosenVersionWithHandshakeDecodeError()
      throws IOException, InterruptedException {
    connect();
    AtomicReference<HandshakeResult> result = new AtomicReference<>();
    String answer =
        exchange(
            proposal(n2n(14), n2nArity3(15)),
            () -> HandshakeServer.respond(serverMux.responderChannel(MiniProtocolId.HANDSHAKE), MAGIC),
            result);
    assertEquals("decodeError:15", answer);
    var refused = assertInstanceOf(HandshakeResult.Refused.class, result.get());
    assertTrue(refused.reason().contains("decode error"), refused.reason());
  }

  /** (+) N2N: malformed data for a version that is not chosen does not matter. */
  @Test
  @Timeout(15)
  void n2nIgnoresMalformedDataOfAVersionItDoesNotChoose()
      throws IOException, InterruptedException {
    connect();
    AtomicReference<HandshakeResult> result = new AtomicReference<>();
    String answer =
        exchange(
            proposal(n2nArity3(14), n2n(15)),
            () -> HandshakeServer.respond(serverMux.responderChannel(MiniProtocolId.HANDSHAKE), MAGIC),
            result);
    assertEquals("accept:15", answer);
    assertInstanceOf(HandshakeResult.Accepted.class, result.get());
  }

  /** (−) N2C: the chosen version's data is malformed: HandshakeDecodeError for it. */
  @Test
  @Timeout(15)
  void n2cAnswersAMalformedChosenVersionWithHandshakeDecodeError()
      throws IOException, InterruptedException {
    connect();
    AtomicReference<NodeToClientHandshake.Result> result = new AtomicReference<>();
    String answer =
        exchange(
            proposal(n2c(16), n2cBareMagic(17)),
            () ->
                NodeToClientHandshake.respond(
                    serverMux.responderChannel(MiniProtocolId.HANDSHAKE), MAGIC),
            result);
    assertEquals("decodeError:17", answer);
    assertTrue(!result.get().accepted());
  }

  /** (+) N2C: malformed data for a version that is not chosen does not matter. */
  @Test
  @Timeout(15)
  void n2cIgnoresMalformedDataOfAVersionItDoesNotChoose()
      throws IOException, InterruptedException {
    connect();
    AtomicReference<NodeToClientHandshake.Result> result = new AtomicReference<>();
    String answer =
        exchange(
            proposal(n2cBareMagic(16), n2c(17)),
            () ->
                NodeToClientHandshake.respond(
                    serverMux.responderChannel(MiniProtocolId.HANDSHAKE), MAGIC),
            result);
    assertEquals("accept:17", answer);
    assertTrue(result.get().accepted());
  }
}
