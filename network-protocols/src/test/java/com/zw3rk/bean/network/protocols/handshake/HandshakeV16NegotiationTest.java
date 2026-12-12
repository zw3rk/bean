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
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * T24 — bean must negotiate the N2N handshake version the current leios-prototype (magic
 * 164) node uses. That node offers {@code NodeToNodeV_14 / V_15 / V_16} (all mapped to the same
 * {@code CardanoNodeToNodeVersion2}, so the block/era codec is identical; V_15 = SRV support, V_16
 * = experimental Peras); verified against IntersectMBO/ouroboros-network pin {@code 4b3ab7664} —
 * {@code Cardano/Network/NodeToNode/Version.hs} + {@code node-to-node-version-data-v16.cddl}. Bean
 * previously capped its max at {@code 14} ({@code HandshakeClient.MAX_VERSION}), so a v16 peer
 * negotiated <em>down</em> to v14; this asserts bean now accepts v16.
 *
 * <p>V_16 carried one trailing versionData field, {@code perasSupport} (bool), on the W42
 * prototype line: {@code [networkMagic, initiatorOnlyDiffusionMode, peerSharing, query,
 * perasSupport]}. Upstream ouroboros-network {@code 7732e7ec} moved that field to V_17+, so bean
 * encodes v16 as four fields by default (matching what live W49 relays accept) and only sends
 * five at v16 after an explicit W42 {@code --leios} boot. bean does not run Peras, so it always
 * encodes {@code perasSupport = false}; the negotiated support is {@code min(false, peer)} =
 * unsupported, so no Peras mini-protocol ever runs against bean.
 */
final class HandshakeV16NegotiationTest {

  private static final long MAGIC = 164L; // leios-prototype network magic

  private Mux clientMux;
  private Mux serverMux;

  @AfterEach
  void tearDown() {
    Handshake.usePerasSupportFromVersion(17);
    if (clientMux != null) {
      clientMux.close();
    }
    if (serverMux != null) {
      serverMux.close();
    }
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
   * A verbatim {@code MsgProposeVersions} as a current leios-prototype peer sends it: offers N2N
   * 14/15/16, with v16 carrying the arity-5 versionData whose trailing {@code perasSupport} bool is
   * {@code true} (a Peras-capable peer). Hand-built rather than via {@link HandshakeClient} so the
   * proposal offers v16 regardless of bean's own {@code MAX_VERSION} (the point of the test).
   */
  private static byte[] leiosPrototypePropose(long magic) {
    CborWriter w = new CborWriter();
    w.writeArrayHeader(2).writeUInt(0); // MsgProposeVersions
    w.writeMapHeader(3);
    for (int v : new int[] {14, 15}) { // pre-Peras: [magic, initiatorOnly, peerSharing, query]
      w.writeUInt(v);
      w.writeArrayHeader(4).writeUInt(magic).writeBool(false).writeUInt(0).writeBool(false);
    }
    // v16: adds the trailing perasSupport bool — here true, a Peras-capable peer.
    w.writeUInt(16);
    w.writeArrayHeader(5)
        .writeUInt(magic)
        .writeBool(false)
        .writeUInt(0)
        .writeBool(false)
        .writeBool(true);
    return w.toByteArray();
  }

  @Test
  @Timeout(15)
  void serverAcceptsV16FromALeiosPrototypePeer() throws IOException, InterruptedException {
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
    peer.send(leiosPrototypePropose(MAGIC));
    HandshakeResult reply = peer.receive(Handshake::decodeResponse);
    server.join();

    HandshakeResult.Accepted accepted = assertInstanceOf(HandshakeResult.Accepted.class, reply);
    assertEquals(16, accepted.version(), "bean must accept N2N v16, not cap at v14");
    assertEquals(MAGIC, accepted.data().networkMagic());
    HandshakeResult.Accepted serverAccepted =
        assertInstanceOf(HandshakeResult.Accepted.class, serverResult.get());
    assertEquals(16, serverAccepted.version());
  }

  @Test
  void v16AcceptVersionDataIsArity4ByDefault() {
    byte[] accept = Handshake.acceptVersion(16, VersionData.server(MAGIC));
    CborReader r = new CborReader(MemorySegment.ofArray(accept));
    assertEquals(3, r.readArrayHeader()); // [1, version, data]
    assertEquals(1, r.readUInt());
    assertEquals(16, r.readUInt());
    assertEquals(4, r.readArrayHeader()); // four fields at v16: no perasSupport by default
    assertEquals(MAGIC, r.readUInt()); // networkMagic
    assertFalse(r.readBool()); // initiatorOnlyDiffusionMode = false (a serving relay)
    assertEquals(0, r.readUInt()); // peerSharing
    assertFalse(r.readBool()); // query
  }

  @Test
  void v16AcceptVersionDataIsArity5WithPerasSupportFalseUnderW42() {
    Handshake.usePerasSupportFromVersion(16); // an explicit W42 --leios boot keeps 5-field v16
    try {
      byte[] accept = Handshake.acceptVersion(16, VersionData.server(MAGIC));
      CborReader r = new CborReader(MemorySegment.ofArray(accept));
      assertEquals(3, r.readArrayHeader()); // [1, version, data]
      assertEquals(1, r.readUInt());
      assertEquals(16, r.readUInt());
      assertEquals(5, r.readArrayHeader()); // arity-5 versionData at v16 (perasSupport appended)
      assertEquals(MAGIC, r.readUInt()); // networkMagic
      assertFalse(r.readBool()); // initiatorOnlyDiffusionMode = false (a serving relay)
      assertEquals(0, r.readUInt()); // peerSharing
      assertFalse(r.readBool()); // query
      assertFalse(r.readBool()); // perasSupport = false — bean does not run Peras
    } finally {
      Handshake.usePerasSupportFromVersion(17);
    }
  }

  @Test
  void proposeOffersUpToV16() {
    byte[] propose =
        Handshake.proposeVersions(MAGIC, Handshake.MIN_VERSION, HandshakeClient.MAX_VERSION);
    CborReader r = new CborReader(MemorySegment.ofArray(propose));
    r.readArrayHeader(); // [0, map]
    r.readUInt();
    long entries = r.readMapHeader();
    assertEquals(16 - Handshake.MIN_VERSION + 1, entries, "bean offers through v16");
    assertEquals(16, HandshakeClient.MAX_VERSION, "MAX_VERSION advanced to the leios-era ceiling");
  }

  @Test
  void preV16VersionDataStaysArity4() {
    byte[] propose = Handshake.proposeVersions(MAGIC, 14, 15);
    CborReader r = new CborReader(MemorySegment.ofArray(propose));
    r.readArrayHeader(); // [0, map]
    r.readUInt();
    assertEquals(2, r.readMapHeader());
    for (int v = 14; v <= 15; v++) {
      assertEquals(v, r.readUInt());
      assertEquals(4, r.readArrayHeader(), "no perasSupport before v16");
      r.readUInt(); // magic
      r.readBool(); // initiatorOnly
      r.readUInt(); // peerSharing
      r.readBool(); // query
    }
  }
}
