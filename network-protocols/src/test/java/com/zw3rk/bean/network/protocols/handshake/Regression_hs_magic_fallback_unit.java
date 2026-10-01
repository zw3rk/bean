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
 * HS-MAGIC-FALLBACK: upstream ouroboros-network decides accept/refuse for the SINGLE greatest
 * version both sides claim to support — a plain version-NUMBER intersection, ignoring magic
 * (ouroboros-network-framework {@code Protocol/Handshake/Client.hs}'s {@code acceptOrRefuse} /
 * {@code lookupGreatestCommonKey}, verified at {@code 0.19.2.0} and unchanged since {@code
 * 0.1.0.0}) — and that version's own magic check ({@code Ouroboros.Network.NodeToNode.Version}'s
 * {@code acceptableVersion}, {@code ouroboros-network-api-0.16.0.0} lines 124-138) refuses the
 * WHOLE handshake on a mismatch; it never retries a lower version.
 *
 * <p>bean's responder used to keep scanning past a mismatched top (greatest-common) version,
 * looking for a lower one whose magic matched, unconditionally. That tolerance is now scoped to
 * {@link com.zw3rk.bean.network.protocols.relay.RelayServer}'s multi-network dispatch only,
 * via {@link HandshakeServer#decide(MuxChannel, NavigableMap, long, int, int, int, boolean)}'s
 * {@code allowMagicFallback} flag — every other listener (plain node, producer, a single-network
 * relay) uses the 6-arg {@link HandshakeServer#decide} overload, which must behave exactly as
 * upstream: Refused, no fallback.
 */
final class Regression_hs_magic_fallback_unit {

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

  /** A back-to-back mux pair (as {@code HandshakeServerTest}); returns the SERVER's channel. */
  private MuxChannel serverHandshakeChannel() throws IOException {
    PipedInputStream clientIn = new PipedInputStream(1 << 16);
    PipedInputStream serverIn = new PipedInputStream(1 << 16);
    clientMux = new Mux(new StreamBearer(clientIn, new PipedOutputStream(serverIn)));
    serverMux = new Mux(new StreamBearer(serverIn, new PipedOutputStream(clientIn)));
    clientMux.start();
    serverMux.start();
    return serverMux.responderChannel(MiniProtocolId.HANDSHAKE);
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

  /** (-) upstream-exact default: refuse on the greatest common version's magic mismatch. */
  @Test
  @Timeout(15)
  void defaultDecideRefusesInsteadOfFallingBackToALowerMatchingVersion() throws IOException {
    MuxChannel handshakeChannel = serverHandshakeChannel();
    HandshakeResult result =
        HandshakeServer.decide(
            handshakeChannel,
            mixedMagicProposal(),
            OUR_MAGIC,
            Handshake.MIN_VERSION,
            HandshakeClient.MAX_VERSION,
            Handshake.PEER_SHARING_DISABLED);
    assertInstanceOf(
        HandshakeResult.Refused.class,
        result,
        "upstream decides ONLY the greatest common version ("
            + HandshakeClient.MAX_VERSION
            + ") and must refuse on its magic mismatch, never fall back to version "
            + Handshake.MIN_VERSION
            + " — got "
            + result);
  }

  /** (+) the relay-dispatch overload keeps today's tolerance when explicitly asked for it. */
  @Test
  @Timeout(15)
  void magicFallbackOverloadStillAcceptsTheLowerMatchingVersionForRelayDispatch()
      throws IOException {
    MuxChannel handshakeChannel = serverHandshakeChannel();
    HandshakeResult result =
        HandshakeServer.decide(
            handshakeChannel,
            mixedMagicProposal(),
            OUR_MAGIC,
            Handshake.MIN_VERSION,
            HandshakeClient.MAX_VERSION,
            Handshake.PEER_SHARING_DISABLED,
            true);
    HandshakeResult.Accepted accepted = assertInstanceOf(HandshakeResult.Accepted.class, result);
    assertEquals(
        Handshake.MIN_VERSION,
        accepted.version(),
        "falls back to the lower version whose magic matches");
    assertEquals(OUR_MAGIC, accepted.data().networkMagic());
  }
}
