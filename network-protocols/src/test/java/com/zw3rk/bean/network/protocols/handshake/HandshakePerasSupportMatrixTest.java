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
import java.util.NavigableMap;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Wave P0.5 handshake matrix: v14 / v15 / v16(4-field) / v16(5-field) / v17(W49) × local ×
 * remote perasSupport proves {@code acceptedPerasSupport == (local && remote)} exactly when the
 * negotiated version carries the field, and {@code false} otherwise — including a 4-field v16
 * under the W49 pin (field at v17) and a 5-field v16 decoded under that pin. NET4-1 oversized
 * 64-bit handshake fields stay rejected.
 */
final class HandshakePerasSupportMatrixTest {

  private static final long MAGIC = 164L;

  private Mux clientMux;
  private Mux serverMux;

  @AfterEach
  void tearDown() {
    Handshake.usePerasSupportFromVersion(16);
    HandshakeClient.useMaxNegotiableVersion(16);
    if (clientMux != null) {
      clientMux.close();
    }
    if (serverMux != null) {
      serverMux.close();
    }
  }

  private static void useGate(int version) {
    Handshake.usePerasSupportFromVersion(version);
    HandshakeClient.useMaxNegotiableVersion(Math.max(16, version));
  }

  private static CborReader readerOf(byte[] bytes) {
    return new CborReader(MemorySegment.ofArray(bytes));
  }

  @Test
  void agreedPerasSupportIsLocalAndRemoteOnlyAtFieldCarryingVersions() {
    for (int v : new int[] {14, 15}) {
      useGate(16);
      assertFalse(Handshake.agreedPerasSupport(v, true, true), "v" + v + " carries no field");
    }
    useGate(16);
    for (boolean local : new boolean[] {false, true}) {
      for (boolean remote : new boolean[] {false, true}) {
        assertEquals(
            local && remote,
            Handshake.agreedPerasSupport(16, local, remote),
            "v16 prototype (field at 16): local=" + local + " remote=" + remote);
      }
    }
    useGate(17);
    assertFalse(
        Handshake.agreedPerasSupport(16, true, true),
        "four-field v16 on W49 (field at 17) never negotiates Peras");
    for (boolean local : new boolean[] {false, true}) {
      for (boolean remote : new boolean[] {false, true}) {
        assertEquals(
            local && remote,
            Handshake.agreedPerasSupport(17, local, remote),
            "v17 W49: local=" + local + " remote=" + remote);
      }
    }
  }

  @Test
  void decodedPerasSupportIsStoredVerbatimAndMissingFieldDecodesFalse() {
    useGate(16);
    // v16 five-field (prototype): the bool is stored, not discarded.
    VersionData five = decodeOne(16, true);
    assertTrue(five.perasSupport(), "decoded fifth bool must be stored");
    assertFalse(decodeOne(16, false).perasSupport());
    // v14: four fields on the wire, stored false.
    assertFalse(decodeOne(14, true).perasSupport(), "no fifth field on the wire at v14");

    useGate(17);
    // Four-field v16 (W49 pin shape): stored false.
    assertFalse(decodeOne(16, true).perasSupport(), "four-field v16 carries no perasSupport");
    // Five-field v16 decoded under the W49 gate: stored verbatim, but negotiation gates it off.
    VersionData fiveUnderW49 = decodeOne(16, true, 5);
    assertTrue(fiveUnderW49.perasSupport(), "raw decoded bool is stored");
    assertFalse(
        Handshake.agreedPerasSupport(16, true, fiveUnderW49.perasSupport()),
        "v16 < gate 17 never negotiates Peras on");
    // v17 five-field.
    assertTrue(decodeOne(17, true).perasSupport());
  }

  /** Decode a one-version proposal for {@code version} carrying perasSupport when arity allows. */
  private static VersionData decodeOne(int version, boolean peras) {
    int arity = version >= Handshake.perasSupportFromVersion() ? 5 : 4;
    return decodeOne(version, peras, arity);
  }

  private static VersionData decodeOne(int version, boolean peras, int arity) {
    CborWriter w = new CborWriter();
    w.writeArrayHeader(2).writeUInt(0);
    w.writeMapHeader(1);
    w.writeUInt(version);
    w.writeArrayHeader(arity).writeUInt(MAGIC).writeBool(false).writeUInt(0).writeBool(false);
    if (arity == 5) {
      w.writeBool(peras);
    }
    NavigableMap<Integer, VersionData> offers = Handshake.decodeOffers(readerOf(w.toByteArray()));
    VersionData data = offers.get(version);
    assertFalse(data.malformed(), "v" + version + " arity " + arity + " must decode");
    return data;
  }

  @Test
  void encodingWritesTheStoredBoolOnlyAtFieldCarryingVersions() {
    VersionData on = new VersionData(MAGIC, false, 0, false, true);
    assertFalse(new VersionData(MAGIC, false, 0, false).perasSupport(), "4-arg defaults false");

    useGate(16);
    assertTrue(lastBoolOfAccept(16, on), "v16 prototype encodes the stored true");
    useGate(17);
    CborReader r16 = readerOf(Handshake.acceptVersion(16, on));
    r16.readArrayHeader();
    r16.readUInt();
    r16.readUInt();
    assertEquals(4, r16.readArrayHeader(), "v16 stays four fields under the W49 gate");
    assertTrue(lastBoolOfAccept(17, on), "v17 encodes the stored true");
    assertFalse(
        lastBoolOfAccept(17, new VersionData(MAGIC, false, 0, false)),
        "default version data encodes false");
  }

  private static boolean lastBoolOfAccept(int version, VersionData data) {
    CborReader r = readerOf(Handshake.acceptVersion(version, data));
    r.readArrayHeader();
    r.readUInt();
    r.readUInt();
    r.readArrayHeader();
    r.readUInt();
    r.readBool();
    r.readUInt();
    r.readBool();
    return r.readBool();
  }

  @Test
  void net4_1OversizedHandshakeFieldsStayRejected() {
    useGate(16);
    // Oversized message tag (2^32+1 narrows to 1 = AcceptVersion if unchecked).
    CborWriter tag = new CborWriter();
    tag.writeArrayHeader(3).writeUInt((1L << 32) + 1).writeUInt(16);
    assertThrows(
        HandshakeException.class, () -> Handshake.decodeResponse(readerOf(tag.toByteArray())));

    // Oversized accepted version number.
    CborWriter version = new CborWriter();
    version.writeArrayHeader(3).writeUInt(1).writeUInt(1L << 32);
    assertThrows(
        HandshakeException.class, () -> Handshake.decodeResponse(readerOf(version.toByteArray())));

    // Oversized peerSharing flag (2^32 narrows to 0 if unchecked).
    byte[] sharing = acceptWithPeerSharing(1L << 32);
    assertThrows(
        HandshakeException.class, () -> Handshake.decodeResponse(readerOf(sharing)));

    // Oversized refuse code (2^32+2 narrows to 2 = Refused if unchecked).
    CborWriter refuse = new CborWriter();
    refuse.writeArrayHeader(2).writeUInt(2);
    refuse.writeArrayHeader(3).writeUInt((1L << 32) + 2).writeUInt(16).writeText("x");
    assertThrows(
        HandshakeException.class, () -> Handshake.decodeResponse(readerOf(refuse.toByteArray())));
  }

  private static byte[] acceptWithPeerSharing(long peerSharing) {
    CborWriter w = new CborWriter();
    w.writeArrayHeader(3).writeUInt(1).writeUInt(14);
    w.writeArrayHeader(4)
        .writeUInt(MAGIC)
        .writeBool(false)
        .writeUInt(peerSharing)
        .writeBool(false);
    return w.toByteArray();
  }

  private void connect() throws IOException {
    PipedInputStream clientIn = new PipedInputStream(1 << 16);
    PipedInputStream serverIn = new PipedInputStream(1 << 16);
    clientMux = new Mux(new StreamBearer(clientIn, new PipedOutputStream(serverIn)));
    serverMux = new Mux(new StreamBearer(serverIn, new PipedOutputStream(clientIn)));
    clientMux.start();
    serverMux.start();
  }

  private record Negotiation(HandshakeResult client, HandshakeResult server) {}

  private Negotiation negotiateEndToEnd(int version, boolean local, boolean remote)
      throws IOException, InterruptedException {
    connect();
    AtomicReference<HandshakeResult> serverResult = new AtomicReference<>();
    Thread server =
        Thread.ofVirtual()
            .start(
                () -> {
                  try {
                    serverResult.set(
                        HandshakeServer.respond(
                            serverMux.responderChannel(MiniProtocolId.HANDSHAKE),
                            MAGIC,
                            version,
                            version,
                            0,
                            HandshakeServer.DEFAULT_PROPOSAL_TIMEOUT_NANOS,
                            remote));
                  } catch (RuntimeException e) {
                    serverResult.set(new HandshakeResult.Refused("server failed: " + e));
                  }
                });
    HandshakeResult clientResult =
        HandshakeClient.negotiate(
            clientMux.channel(MiniProtocolId.HANDSHAKE),
            MAGIC,
            version,
            version,
            true,
            0,
            local,
            HandshakeClient.DEFAULT_RESPONSE_TIMEOUT_NANOS);
    server.join(15_000);
    return new Negotiation(clientResult, serverResult.get());
  }

  @Test
  @Timeout(30)
  void endToEndMatrixPrototypeV16() throws IOException, InterruptedException {
    useGate(16);
    for (boolean local : new boolean[] {false, true}) {
      for (boolean remote : new boolean[] {false, true}) {
        Negotiation n = negotiateEndToEnd(16, local, remote);
        boolean expected = local && remote;
        HandshakeResult.Accepted client =
            assertInstanceOf(HandshakeResult.Accepted.class, n.client());
        HandshakeResult.Accepted server =
            assertInstanceOf(HandshakeResult.Accepted.class, n.server());
        assertEquals(expected, client.acceptedPerasSupport(), "client local=" + local);
        assertEquals(expected, server.acceptedPerasSupport(), "server remote=" + remote);
        assertEquals(expected, clientMux.acceptedPerasSupport(), "client mux flag");
        assertEquals(expected, serverMux.acceptedPerasSupport(), "server mux flag");
        clientMux.close();
        serverMux.close();
        clientMux = null;
        serverMux = null;
      }
    }
  }

  @Test
  @Timeout(30)
  void endToEndPreFieldVersionsNeverNegotiatePeras() throws IOException, InterruptedException {
    useGate(16);
    for (int version : new int[] {14, 15}) {
      Negotiation n = negotiateEndToEnd(version, true, true);
      assertFalse(
          assertInstanceOf(HandshakeResult.Accepted.class, n.client()).acceptedPerasSupport(),
          "v" + version + " cannot negotiate Peras");
      assertFalse(clientMux.acceptedPerasSupport());
      clientMux.close();
      serverMux.close();
      clientMux = null;
      serverMux = null;
    }
    // W49 pin: four-field v16 with both sides willing still negotiates no Peras; v17 does the iff.
    useGate(17);
    Negotiation v16 = negotiateEndToEnd(16, true, true);
    assertFalse(v16.client().acceptedPerasSupport(), "4-field v16 under W49 never negotiates");
    assertFalse(clientMux.acceptedPerasSupport());
    clientMux.close();
    serverMux.close();
    clientMux = null;
    serverMux = null;

    Negotiation v17 = negotiateEndToEnd(17, true, true);
    assertTrue(v17.client().acceptedPerasSupport(), "v17 with both willing negotiates Peras");
    assertTrue(clientMux.acceptedPerasSupport());
    assertTrue(serverMux.acceptedPerasSupport());
  }

  @Test
  @Timeout(30)
  void endToEndW49V17RequiresBothSides() throws IOException, InterruptedException {
    useGate(17);
    Negotiation n = negotiateEndToEnd(17, true, false);
    assertFalse(n.client().acceptedPerasSupport(), "remote false blocks negotiation");
    assertFalse(serverMux.acceptedPerasSupport());
  }
}
