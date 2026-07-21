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

import com.zw3rk.bean.network.mux.MuxChannel;

/**
 * Drives the initiator side of the handshake: propose our supported versions over the handshake
 * mini-protocol channel and decode the peer's reply.
 */
public final class HandshakeClient {

  /**
   * Highest N2N version we currently know how to encode. Advanced 14 → 16 (T24) to match the
   * current network: the leios-prototype (Musashi, magic 164) node and Conway mainnet offer {@code
   * NodeToNodeV_14 / V_15 / V_16}. All three map to the same {@code CardanoNodeToNodeVersion2}
   * (identical block/era codec), so this only changes which version is <em>named</em> at handshake,
   * never the block wire — but it stops a v16 peer negotiating <em>down</em> to v14. V_15 adds SRV
   * support; V_16 adds an (experimental) {@code perasSupport} versionData field that bean encodes
   * {@code false} (no Peras), so no Peras mini-protocol is ever negotiated on. Both the initiator
   * ({@link #negotiate}) and responder ({@link HandshakeServer#respond}) default to this ceiling.
   */
  public static final int MAX_VERSION = 16;

  private HandshakeClient() {}

  /** Negotiate over the full known version range as a pure initiator (we do not serve). */
  public static HandshakeResult negotiate(MuxChannel handshakeChannel, long networkMagic) {
    return negotiate(handshakeChannel, networkMagic, true);
  }

  /**
   * Negotiate over the full version range, declaring our diffusion mode: pass {@code
   * initiatorOnly=false} when this outbound connection ALSO runs the responder bundle (the
   * diffusing followers), so the peer may sync our chain back over it. Without it the peer is told
   * we never serve and never pulls our forged blocks (DIFF-1). See {@link
   * Handshake#proposeVersions(long, int, int, boolean)}.
   */
  public static HandshakeResult negotiate(
      MuxChannel handshakeChannel, long networkMagic, boolean initiatorOnly) {
    return negotiate(
        handshakeChannel, networkMagic, Handshake.MIN_VERSION, MAX_VERSION, initiatorOnly);
  }

  /** Negotiate proposing versions {@code [minVersion, maxVersion]} as a pure initiator. */
  public static HandshakeResult negotiate(
      MuxChannel handshakeChannel, long networkMagic, int minVersion, int maxVersion) {
    return negotiate(handshakeChannel, networkMagic, minVersion, maxVersion, true);
  }

  /** As above, declaring the diffusion mode ({@code initiatorOnly}). */
  public static HandshakeResult negotiate(
      MuxChannel handshakeChannel,
      long networkMagic,
      int minVersion,
      int maxVersion,
      boolean initiatorOnly) {
    return negotiate(handshakeChannel, networkMagic, minVersion, maxVersion, initiatorOnly, 0);
  }

  /**
   * As above, also requesting {@code peerSharing} (1 ⇒ ask the peer to share its known relays over
   * the PeerSharing mini-protocol — for discovering the wider relay set beyond the bootstraps).
   */
  public static HandshakeResult negotiate(
      MuxChannel handshakeChannel,
      long networkMagic,
      int minVersion,
      int maxVersion,
      boolean initiatorOnly,
      int peerSharing) {
    handshakeChannel.send(
        Handshake.proposeVersions(
            networkMagic, minVersion, maxVersion, initiatorOnly, peerSharing));
    HandshakeResult result = handshakeChannel.receive(Handshake::decodeResponse);
    return validateAccepted(result, networkMagic, minVersion, maxVersion);
  }

  /** Convenience: negotiate as a pure initiator requesting peer sharing. */
  public static HandshakeResult negotiateWithPeerSharing(
      MuxChannel handshakeChannel, long networkMagic) {
    return negotiate(handshakeChannel, networkMagic, Handshake.MIN_VERSION, MAX_VERSION, true, 1);
  }

  /**
   * #131: negotiate over the full range declaring both the diffusion mode ({@code initiatorOnly})
   * and our {@code peerSharing} willingness — for the producer's duplex outbound connections, which
   * are {@code initiatorOnly=false} (we serve our chain back) AND advertise {@code peerSharing=1}
   * so peers will share our address (more nodes discover and follow us → our forged blocks reach
   * more peers). The pure-initiator {@link #negotiateWithPeerSharing} can't express the duplex
   * mode.
   */
  public static HandshakeResult negotiate(
      MuxChannel handshakeChannel, long networkMagic, boolean initiatorOnly, int peerSharing) {
    return negotiate(
        handshakeChannel,
        networkMagic,
        Handshake.MIN_VERSION,
        MAX_VERSION,
        initiatorOnly,
        peerSharing);
  }

  /**
   * N2N-7: a peer's {@code Accepted} must name a version we actually proposed and echo the network
   * magic we offered. A MITM or compromised relay that "accepts" an unproposed version (a downgrade
   * lever) or a different network magic (wrong network) must be rejected per the Ouroboros
   * handshake spec, not silently accepted. Returns a {@link HandshakeResult.Refused} in those
   * cases; passes a valid {@code Accepted} (and any {@code Refused}) through unchanged.
   * Package-private for testing.
   */
  static HandshakeResult validateAccepted(
      HandshakeResult result, long networkMagic, int minVersion, int maxVersion) {
    if (!(result instanceof HandshakeResult.Accepted accepted)) {
      return result;
    }
    if (accepted.version() < minVersion || accepted.version() > maxVersion) {
      return new HandshakeResult.Refused(
          "peer accepted version "
              + accepted.version()
              + " outside the proposed range ["
              + minVersion
              + ".."
              + maxVersion
              + "]");
    }
    if (accepted.data().networkMagic() != networkMagic) {
      return new HandshakeResult.Refused(
          "peer echoed network magic "
              + accepted.data().networkMagic()
              + " != offered "
              + networkMagic);
    }
    return accepted;
  }
}
