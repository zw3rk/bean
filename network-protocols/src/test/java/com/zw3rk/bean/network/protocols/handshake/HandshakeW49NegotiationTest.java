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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.MuxChannel;
import com.zw3rk.bean.network.mux.StreamBearer;
import java.io.IOException;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.lang.foreign.MemorySegment;
import java.util.NavigableMap;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The rc-2026w49 generation negotiates {@code NodeToNodeV_17} and moves the {@code perasSupport}
 * version-data field from v16 to v17 (ouroboros-network {@code 7732e7ec} {@code Version.hs:161,
 * 198-200}): v16 is four fields, v17 five. That is now the default ({@link
 * Handshake#perasSupportFromVersion()} defaults to 17); a W49 boot raises {@link
 * HandshakeClient#maxNegotiableVersion()} to 17, while a W42 {@code --leios} boot sets the field
 * back to v16. Decode accepts four or five fields at v16 in every generation (accept what either
 * upstream pin accepts); v17 still requires five.
 */
final class HandshakeW49NegotiationTest {

  private static final long MAGIC = 164L;

  private Mux clientMux;
  private Mux serverMux;

  @AfterEach
  void tearDown() {
    useDefaults();
    if (clientMux != null) {
      clientMux.close();
    }
    if (serverMux != null) {
      serverMux.close();
    }
  }

  /** Raise the W49 handshake settings (a W49 boot: ceiling and peras field both at 17). */
  private static void useW49() {
    HandshakeClient.useMaxNegotiableVersion(17);
    Handshake.usePerasSupportFromVersion(17);
  }

  /** Emulate a W42 {@code --leios} boot: ceiling stays 16 with the peras field at v16. */
  private static void useW42() {
    HandshakeClient.useMaxNegotiableVersion(16);
    Handshake.usePerasSupportFromVersion(16);
  }

  /** Restore the process defaults: ceiling 16, peras field at 17. */
  private static void useDefaults() {
    HandshakeClient.useMaxNegotiableVersion(HandshakeClient.MAX_VERSION);
    Handshake.usePerasSupportFromVersion(17);
  }

  private void connect() throws IOException {
    PipedInputStream clientIn = new PipedInputStream(1 << 16);
    PipedInputStream serverIn = new PipedInputStream(1 << 16);
    clientMux = new Mux(new StreamBearer(clientIn, new PipedOutputStream(serverIn)));
    serverMux = new Mux(new StreamBearer(serverIn, new PipedOutputStream(clientIn)));
    clientMux.start();
    serverMux.start();
  }

  /**
   * A verbatim {@code MsgProposeVersions} as the rc-2026w49 node sends it: N2N 14..17, v16 with
   * the four-field version data, v17 with five.
   */
  private static byte[] w49Propose(long magic) {
    CborWriter w = new CborWriter();
    w.writeArrayHeader(2).writeUInt(0); // MsgProposeVersions
    w.writeMapHeader(4);
    for (int v : new int[] {14, 15, 16}) { // pre-Peras shape: four fields
      w.writeUInt(v);
      w.writeArrayHeader(4).writeUInt(magic).writeBool(false).writeUInt(0).writeBool(false);
    }
    w.writeUInt(17);
    w.writeArrayHeader(5)
        .writeUInt(magic)
        .writeBool(false)
        .writeUInt(0)
        .writeBool(false)
        .writeBool(false);
    return w.toByteArray();
  }

  @Test
  @Timeout(15)
  void serverAcceptsV17FromARc2026w49Peer() throws IOException, InterruptedException {
    useW49();
    connect();
    AtomicReference<HandshakeResult> serverResult = new AtomicReference<>();
    Thread server =
        Thread.ofVirtual()
            .start(
                () ->
                    serverResult.set(
                        HandshakeServer.respond(
                            serverMux.responderChannel(MiniProtocolId.HANDSHAKE), MAGIC)));

    MuxChannel peer = clientMux.channel(MiniProtocolId.HANDSHAKE);
    peer.send(w49Propose(MAGIC));
    HandshakeResult reply = peer.receive(Handshake::decodeResponse);
    server.join();

    HandshakeResult.Accepted accepted = assertInstanceOf(HandshakeResult.Accepted.class, reply);
    assertEquals(17, accepted.version(), "a W49 boot must accept N2N v17");
    assertEquals(MAGIC, accepted.data().networkMagic());
    HandshakeResult.Accepted serverAccepted =
        assertInstanceOf(HandshakeResult.Accepted.class, serverResult.get());
    assertEquals(17, serverAccepted.version());
  }

  @Test
  void proposeOffersThroughV17UnderW49() {
    useW49();
    byte[] propose =
        Handshake.proposeVersions(
            MAGIC, Handshake.MIN_VERSION, HandshakeClient.maxNegotiableVersion());
    CborReader r = new CborReader(MemorySegment.ofArray(propose));
    r.readArrayHeader(); // [0, map]
    r.readUInt();
    assertEquals(17 - Handshake.MIN_VERSION + 1, r.readMapHeader(), "bean offers through v17");
  }

  @Test
  @Timeout(15)
  void convenienceNegotiateOffersThroughV17UnderW49() throws IOException, InterruptedException {
    useW49();
    connect();
    AtomicReference<HandshakeResult> clientResult = new AtomicReference<>();
    Thread client =
        Thread.ofVirtual()
            .start(
                () ->
                    clientResult.set(
                        HandshakeClient.negotiate(
                            clientMux.channel(MiniProtocolId.HANDSHAKE), MAGIC, true)));
    // Read the client's raw proposal: the offered versions must span through v17, or two W49
    // nodes would agree on v16 and never send perasSupport.
    MuxChannel server = serverMux.responderChannel(MiniProtocolId.HANDSHAKE);
    NavigableMap<Integer, VersionData> offered =
        Handshake.decodeOffers(readerOf(server.receiveItem()));
    assertEquals(17, offered.lastKey(), "outbound offers reach v17 under W49");
    server.send(Handshake.acceptVersion(17, VersionData.server(MAGIC)));
    client.join();
    HandshakeResult.Accepted accepted =
        assertInstanceOf(HandshakeResult.Accepted.class, clientResult.get());
    assertEquals(17, accepted.version());
  }

  @Test
  void v16AcceptDataIsArity4AndV17Arity5UnderW49() {
    useW49();
    byte[] accept16 = Handshake.acceptVersion(16, VersionData.server(MAGIC));
    CborReader r16 = new CborReader(MemorySegment.ofArray(accept16));
    r16.readArrayHeader();
    r16.readUInt();
    r16.readUInt();
    assertEquals(4, r16.readArrayHeader(), "v16 versionData is four fields under W49");

    byte[] accept17 = Handshake.acceptVersion(17, VersionData.server(MAGIC));
    CborReader r17 = new CborReader(MemorySegment.ofArray(accept17));
    r17.readArrayHeader();
    r17.readUInt();
    r17.readUInt();
    assertEquals(5, r17.readArrayHeader(), "v17 versionData carries perasSupport");
    // magic, initiatorOnly, peerSharing, query, perasSupport=false
    r17.readUInt();
    r17.readBool();
    r17.readUInt();
    r17.readBool();
    assertFalse(r17.readBool());
  }

  @Test
  void decodeAcceptsBothV16AritiesButRequiresFiveAtV17() {
    useW49();
    // v16 with four fields (the respin pin) decodes.
    NavigableMap<Integer, VersionData> four = Handshake.decodeOffers(readerOf(w49Propose(MAGIC)));
    assertFalse(four.get(16).malformed());
    assertFalse(four.get(17).malformed());

    // v16 with five fields (the prototype line) still decodes.
    CborWriter five = new CborWriter();
    five.writeArrayHeader(2).writeUInt(0);
    five.writeMapHeader(1);
    five.writeUInt(16);
    five.writeArrayHeader(5)
        .writeUInt(MAGIC)
        .writeBool(false)
        .writeUInt(0)
        .writeBool(false)
        .writeBool(false);
    assertFalse(Handshake.decodeOffers(readerOf(five.toByteArray())).get(16).malformed());

    // v17 with four fields is malformed on every generation.
    CborWriter bad = new CborWriter();
    bad.writeArrayHeader(2).writeUInt(0);
    bad.writeMapHeader(1);
    bad.writeUInt(17);
    bad.writeArrayHeader(4).writeUInt(MAGIC).writeBool(false).writeUInt(0).writeBool(false);
    assertTrue(Handshake.decodeOffers(readerOf(bad.toByteArray())).get(17).malformed());
  }

  @Test
  void decodeAcceptsBothV16AritiesUnderW42() {
    useW42(); // explicit W42 --leios boot: the field sits at v16, v16 still takes both arities
    // v16 with five fields (the prototype line) decodes.
    CborWriter five = new CborWriter();
    five.writeArrayHeader(2).writeUInt(0);
    five.writeMapHeader(1);
    five.writeUInt(16);
    five.writeArrayHeader(5)
        .writeUInt(MAGIC)
        .writeBool(false)
        .writeUInt(0)
        .writeBool(false)
        .writeBool(false);
    assertFalse(Handshake.decodeOffers(readerOf(five.toByteArray())).get(16).malformed());

    // v16 with four fields (the respin pin) decodes too.
    CborWriter four = new CborWriter();
    four.writeArrayHeader(2).writeUInt(0);
    four.writeMapHeader(1);
    four.writeUInt(16);
    four.writeArrayHeader(4).writeUInt(MAGIC).writeBool(false).writeUInt(0).writeBool(false);
    assertFalse(Handshake.decodeOffers(readerOf(four.toByteArray())).get(16).malformed());

    // ... and the encoder sends five at v16 under W42.
    byte[] accept16 = Handshake.acceptVersion(16, VersionData.server(MAGIC));
    CborReader r16 = new CborReader(MemorySegment.ofArray(accept16));
    r16.readArrayHeader();
    r16.readUInt();
    r16.readUInt();
    assertEquals(5, r16.readArrayHeader(), "v16 versionData carries perasSupport under W42");
  }

  @Test
  void defaultsStayOnV16WithTheFieldAtV17() {
    byte[] propose =
        Handshake.proposeVersions(
            MAGIC, Handshake.MIN_VERSION, HandshakeClient.maxNegotiableVersion());
    CborReader r = new CborReader(MemorySegment.ofArray(propose));
    r.readArrayHeader();
    r.readUInt();
    assertEquals(
        16 - Handshake.MIN_VERSION + 1, r.readMapHeader(), "default ceiling stays v16");
    assertEquals(17, Handshake.perasSupportFromVersion());
    // No entry carries perasSupport: v11..v16 are all four fields, so live W49 relays accept v16.
    for (int v = Handshake.MIN_VERSION; v <= 16; v++) {
      assertEquals(v, r.readUInt());
      if (v < 11) {
        assertEquals(2, r.readArrayHeader());
        r.readUInt();
        r.readBool();
      } else {
        assertEquals(4, r.readArrayHeader(), "default v" + v + " carries no perasSupport");
        r.readUInt();
        r.readBool();
        r.readUInt();
        r.readBool();
      }
    }
  }

  private static CborReader readerOf(byte[] bytes) {
    return new CborReader(MemorySegment.ofArray(bytes));
  }
}
