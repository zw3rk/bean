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

import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.MuxChannel;
import com.zw3rk.bean.network.mux.StreamBearer;
import java.io.IOException;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.util.NavigableMap;
import java.util.TreeMap;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Owner decision 2026-10-01 (WS70): on a magic mismatch at the greatest common version, upstream
 * ouroboros-network replies {@code Refused versionNumber text} (wire code 2;
 * ouroboros-network-framework {@code Protocol/Handshake/Client.hs}'s {@code acceptOrRefuse}, {@code
 * Refuse err -> Left (Refused vNumber err)}), never {@code VersionMismatch} (wire code 0, {@code
 * acceptOrRefuse}'s {@code Nothing} case — reserved for when no version NUMBER overlaps at all).
 * {@link HandshakeServer#decide}'s strict (non-relay) path used to answer every magic mismatch with
 * {@code VersionMismatch}, even when a common version number plainly existed. This proves the
 * strict (6-arg {@link HandshakeServer#decide}) path now sends the upstream-correct wire code;
 * {@link
 * com.zw3rk.bean.network.protocols.relay.Regression_hs_magic_n2n_refused_fallback_exhausted}
 * covers the relay's multi-network dispatch when ITS fallback scan also finds nothing.
 */
final class Regression_hs_magic_n2n_refused_wire_code {

  private static final long OUR_MAGIC = 2; // Preview
  private static final long FOREIGN_MAGIC = 999;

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

  /** A back-to-back mux pair; index 0 is the client's channel, index 1 the server's. */
  private MuxChannel[] handshakeChannels() throws IOException {
    PipedInputStream clientIn = new PipedInputStream(1 << 16);
    PipedInputStream serverIn = new PipedInputStream(1 << 16);
    clientMux = new Mux(new StreamBearer(clientIn, new PipedOutputStream(serverIn)));
    serverMux = new Mux(new StreamBearer(serverIn, new PipedOutputStream(clientIn)));
    clientMux.start();
    serverMux.start();
    return new MuxChannel[] {
      clientMux.channel(MiniProtocolId.HANDSHAKE),
      serverMux.responderChannel(MiniProtocolId.HANDSHAKE)
    };
  }

  /**
   * A proposal naming the HIGHEST version ({@link HandshakeClient#MAX_VERSION}) with a magic we do
   * not own, and the LOWEST version ({@link Handshake#MIN_VERSION}) with {@link #OUR_MAGIC}. The
   * greatest common version here is unambiguously {@code MAX_VERSION}.
   */
  private static NavigableMap<Integer, VersionData> mixedMagicProposal() {
    NavigableMap<Integer, VersionData> proposal = new TreeMap<>();
    proposal.put(HandshakeClient.MAX_VERSION, new VersionData(FOREIGN_MAGIC, false, 0, false));
    proposal.put(Handshake.MIN_VERSION, new VersionData(OUR_MAGIC, false, 0, false));
    return proposal;
  }

  @Test
  @Timeout(15)
  void strictRefusalWireCodeIsRefusedNotVersionMismatch() throws IOException {
    MuxChannel[] channels = handshakeChannels();
    HandshakeResult result =
        HandshakeServer.decide(
            channels[1],
            mixedMagicProposal(),
            OUR_MAGIC,
            Handshake.MIN_VERSION,
            HandshakeClient.MAX_VERSION,
            Handshake.PEER_SHARING_DISABLED); // the 6-arg, upstream-exact overload
    assertInstanceOf(HandshakeResult.Refused.class, result);

    HandshakeResult clientSeen = channels[0].receive(Handshake::decodeResponse, 5_000_000_000L);
    HandshakeResult.Refused refused = assertInstanceOf(HandshakeResult.Refused.class, clientSeen);
    assertTrue(
        refused.reason().contains("Refused(v" + HandshakeClient.MAX_VERSION),
        "upstream's Refused, keyed to the greatest common version: " + refused.reason());
    assertFalse(
        refused.reason().contains("VersionMismatch"),
        "VersionMismatch is only for when no version number overlaps at all: " + refused.reason());
  }

  @Test
  @Timeout(15)
  void wireCodeIsAnIntegerTwoNotZero() throws IOException {
    MuxChannel[] channels = handshakeChannels();
    HandshakeServer.decide(
        channels[1],
        mixedMagicProposal(),
        OUR_MAGIC,
        Handshake.MIN_VERSION,
        HandshakeClient.MAX_VERSION,
        Handshake.PEER_SHARING_DISABLED);
    long code =
        channels[0].receive(
            r -> {
              r.readArrayHeader(); // [2, refuseReason]
              long tag = r.readUInt();
              if (tag != 2) {
                throw new AssertionError("expected MsgRefuse (2), got " + tag);
              }
              r.readArrayHeader(); // refuseReason's own array
              return r.readUInt(); // refuseReason code
            },
            5_000_000_000L);
    assertEquals(2L, code, "Refused (2), not VersionMismatch (0)");
  }
}
