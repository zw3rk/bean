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

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.MuxChannel;
import com.zw3rk.bean.network.mux.StreamBearer;
import java.io.IOException;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * HS-MAGIC-N2C (found by WS66, fixed here): {@link NodeToClientHandshake#respond} had the textually
 * identical HS-MAGIC-FALLBACK bug on the N2C side — on a magic mismatch at the greatest common
 * version it kept scanning DOWN for a lower version whose magic matched, unconditionally. N2C has
 * no multi-network dispatch concept at all (unlike {@code
 * com.zw3rk.bean.network.protocols.relay.RelayServer}'s N2N dispatch, which is the one place
 * HS-MAGIC-FALLBACK is intentionally kept, scoped by WS66), so it must behave exactly like a
 * single-network N2N listener: refuse on the greatest common version's magic mismatch, never fall
 * back.
 */
final class Regression_hs_magic_n2c_strict {

  private static final long OUR_MAGIC = 2;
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
   * A hand-built {@code MsgProposeVersions} naming {@link NodeToClientHandshake#MAX_VERSION} at a
   * magic we do not own and {@link NodeToClientHandshake#MIN_VERSION} at {@link #OUR_MAGIC}. The
   * greatest common version is unambiguously {@code MAX_VERSION}. Keys are the N2C flagged version
   * numbers ({@code 0x8000 | v}), written in ascending order as {@code decodeOffers} requires.
   */
  private static byte[] mixedMagicProposal() {
    CborWriter w = new CborWriter();
    w.writeArrayHeader(2).writeUInt(0); // [0, versionTable]
    w.writeMapHeader(2);
    w.writeUInt(0x8000 | NodeToClientHandshake.MIN_VERSION);
    w.writeArrayHeader(2).writeUInt(OUR_MAGIC).writeBool(false);
    w.writeUInt(0x8000 | NodeToClientHandshake.MAX_VERSION);
    w.writeArrayHeader(2).writeUInt(FOREIGN_MAGIC).writeBool(false);
    return w.toByteArray();
  }

  /**
   * (-) upstream-exact: refuse on the greatest common version's magic mismatch, never fall back.
   */
  @Test
  @Timeout(15)
  void respondRefusesInsteadOfFallingBackToALowerMatchingVersion() throws IOException {
    MuxChannel[] channels = handshakeChannels();
    channels[0].send(mixedMagicProposal());
    NodeToClientHandshake.Result result = NodeToClientHandshake.respond(channels[1], OUR_MAGIC);
    assertFalse(
        result.accepted(),
        "N2C must decide ONLY the greatest common version ("
            + NodeToClientHandshake.MAX_VERSION
            + ") and refuse on its magic mismatch, never fall back to version "
            + NodeToClientHandshake.MIN_VERSION
            + " — got "
            + result);
  }

  /**
   * (+) the wire code for this refusal must be upstream's {@code Refused} (2), not {@code
   * VersionMismatch} (0) — {@link NodeToClientHandshake#decodeResponse} collapses both to "peer
   * refused the handshake" (it never surfaces the distinction), so this reads the raw CBOR
   * directly, as other handshake tests already do for similar wire-level checks.
   */
  @Test
  @Timeout(15)
  void refusalWireCodeIsRefusedNotVersionMismatch() throws IOException {
    MuxChannel[] channels = handshakeChannels();
    channels[0].send(mixedMagicProposal());
    NodeToClientHandshake.respond(channels[1], OUR_MAGIC);
    long refuseReasonCode =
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
    assertEquals(
        2L,
        refuseReasonCode,
        "upstream's Refused (code 2) for a magic mismatch at the greatest common version, not"
            + " VersionMismatch (code 0)");
  }
}
