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
import com.zw3rk.bean.network.protocols.objectdiffusion.PerasSessionRegistry;

/**
 * Drives the initiator side of the handshake: propose our supported versions over the handshake
 * mini-protocol channel and decode the peer's reply.
 */
public final class HandshakeClient {

  /**
   * Highest N2N version we currently know how to encode. Advanced 14 → 16 (T24) to match the
   * current network: the leios-prototype (magic 164) node and Conway mainnet offer {@code
   * NodeToNodeV_14 / V_15 / V_16}. All three map to the same {@code CardanoNodeToNodeVersion2}
   * (identical block/era codec), so this only changes which version is <em>named</em> at handshake,
   * never the block wire — but it stops a v16 peer negotiating <em>down</em> to v14. V_15 adds SRV
   * support; V_16 adds an (experimental) {@code perasSupport} versionData field (V_17 on the
   * rc-2026w49 pin), encoded from the local offer (false unless explicitly enabled) and
   * negotiated {@code local && remote} gated on the version. Both the initiator
   * ({@link #negotiate}) and responder ({@link HandshakeServer#respond}) default to {@link
   * #maxNegotiableVersion()}, which a W49 boot raises to 17 for {@code NodeToNodeV_17}.
   */
  public static final int MAX_VERSION = 16;

  /**
   * Highest N2N version this process offers or accepts. Defaults to {@link #MAX_VERSION}; a {@code
   * --leios} boot for the rc-2026w49 generation raises it to 17 ({@link #useMaxNegotiableVersion})
   * so bean offers and accepts the {@code NodeToNodeV_17} the respin negotiates Leios over. All
   * other generations stay on 16, byte-for-byte as before. Volatile: the boot writes it once
   * before any handshake runs; tests set and reset it around the W49 cases.
   */
  private static volatile int maxNegotiableVersion = MAX_VERSION;

  /**
   * The highest N2N version this process offers ({@code proposeVersions}) or accepts ({@code
   * Handshake.knownVersion}): 17 once a W49 boot raised it, else {@link #MAX_VERSION}.
   */
  public static int maxNegotiableVersion() {
    return maxNegotiableVersion;
  }

  /**
   * Composition-root setter for {@link #maxNegotiableVersion()}: a {@code --leios} boot calls it
   * once with 17 for the W49 generation and 16 otherwise. Tests only: reset to {@link
   * #MAX_VERSION} afterwards.
   */
  public static void useMaxNegotiableVersion(int version) {
    if (version < Handshake.MIN_VERSION) {
      throw new IllegalArgumentException("max negotiable N2N version below MIN_VERSION: " + version);
    }
    maxNegotiableVersion = version;
  }

  /**
   * BEAN-AR2-20260818-15 — <b>total wall-clock budget for the peer's reply to our proposal</b>,
   * used by every overload that does not name its own. The client-side mirror of {@link
   * HandshakeServer#DEFAULT_PROPOSAL_TIMEOUT_NANOS}.
   *
   * <p>{@code negotiate} used an untimed {@code MuxChannel.receive}, which parks on {@code
   * awaitUninterruptibly}: no socket read timeout and no thread interrupt ends that wait, only the
   * peer closing the connection. The dial set is remote-influenceable (IOG bootstraps, on-chain
   * relay registrations, PeerSharing gossip) and several dial paths are single-threaded, so one
   * unresponsive candidate parks the whole path indefinitely.
   *
   * <p><b>What the peer owes.</b> Once we have sent {@code MsgProposeVersions} the peer holds
   * agency and owes exactly one reply — {@code MsgAcceptVersion}, {@code MsgRefuse} or {@code
   * MsgQueryReply}. There is no handshake state in which a conforming peer legitimately waits (this
   * is not a blocking TxSubmission2 request or a ChainSync {@code MustReply} at the tip): upstream
   * ouroboros-network bounds it at {@code shortWait} in {@code timeLimitsHandshake}, and gives the
   * whole handshake 10 s. 60 s is six times that, so no conforming peer — however slow, however
   * many pieces it arrives in — can be dropped by it, while an unresponsive one costs a minute
   * instead of the connection's lifetime.
   */
  public static final long DEFAULT_RESPONSE_TIMEOUT_NANOS = 60_000_000_000L;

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
        handshakeChannel,
        networkMagic,
        Handshake.MIN_VERSION,
        maxNegotiableVersion(),
        initiatorOnly);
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
    return negotiate(
        handshakeChannel,
        networkMagic,
        minVersion,
        maxVersion,
        initiatorOnly,
        peerSharing,
        DEFAULT_RESPONSE_TIMEOUT_NANOS);
  }

  /**
   * As above, with an explicit total wall-clock budget for the peer's reply (BEAN-AR2-20260818-15).
   * A non-positive {@code responseTimeoutNanos} waits indefinitely — never pass that for a dialled
   * peer; see {@link #DEFAULT_RESPONSE_TIMEOUT_NANOS} for why the socket layer is no substitute.
   *
   * @throws com.zw3rk.bean.network.mux.MuxException if the peer's reply is not complete within
   *     the budget (the caller's teardown then frees the dial slot), or if the channel closes first
   */
  public static HandshakeResult negotiate(
      MuxChannel handshakeChannel,
      long networkMagic,
      int minVersion,
      int maxVersion,
      boolean initiatorOnly,
      int peerSharing,
      long responseTimeoutNanos) {
    // Wave P4: the default offer comes from the boot-installed Peras session registry
    // (--peras only; false and byte-identical when nothing is installed).
    return negotiate(
        handshakeChannel,
        networkMagic,
        minVersion,
        maxVersion,
        initiatorOnly,
        peerSharing,
        PerasSessionRegistry.localPerasSupport(),
        responseTimeoutNanos);
  }

  /**
   * As {@link #negotiate(MuxChannel, long, int, int, boolean, int, long)}, also declaring our
   * {@code perasSupport} offer: the negotiated support is {@code local && remote} gated on the
   * accepted version carrying the field, exposed as {@link
   * HandshakeResult#acceptedPerasSupport()} and recorded on the connection's mux (the mux refuses
   * SDUs on Peras 16/17 unless it was negotiated).
   */
  public static HandshakeResult negotiate(
      MuxChannel handshakeChannel,
      long networkMagic,
      int minVersion,
      int maxVersion,
      boolean initiatorOnly,
      int peerSharing,
      boolean perasSupport,
      long responseTimeoutNanos) {
    // HIGH-2: when proposing perasSupport=true, provisionally admit inbound 16/17 SDUs on the
    // mux while the proposal is in flight — a responder's back-to-back MsgAcceptVersion + first
    // Peras SDU otherwise races this thread (mux-ingress delivers proto 0, then reads proto
    // 16/17 before negotiate() resumes) and tears down a valid connection. Enforced at finalize
    // below: a 16/17 SDU that arrived before MsgAcceptVersion, or any such SDU when the final
    // agreed support is false, tears the connection down as a protocol violation.
    var mux = handshakeChannel.mux();
    // Provisional admission only when the negotiated version can actually carry perasSupport:
    // below the gate version agreed support is always false, so a 16/17 SDU stays fail-closed.
    if (perasSupport && maxVersion >= Handshake.perasSupportFromVersion() && mux != null) {
      mux.provisionalPerasSupport(true);
    }
    try {
      handshakeChannel.send(
          Handshake.proposeVersions(
              networkMagic, minVersion, maxVersion, initiatorOnly, peerSharing, perasSupport));
      HandshakeResult result =
          handshakeChannel.receive(Handshake::decodeResponse, responseTimeoutNanos);
      HandshakeResult negotiated =
          combineCapabilities(
              validateAccepted(result, networkMagic, minVersion, maxVersion),
              initiatorOnly,
              peerSharing,
              perasSupport);
      if (mux != null) {
        boolean agreed =
            negotiated instanceof HandshakeResult.Accepted accepted
                && accepted.acceptedPerasSupport();
        // Atomic finalize under the mux's gate lock (HIGH-2): a concurrently demuxed 16/17
        // SDU is either counted here or judged against the finalized flag — never in between.
        boolean violation = mux.finalizePerasSupport(agreed);
        if (violation) {
          mux.close();
          throw new HandshakeException(
              "Peras mini-protocol SDU arrived before MsgAcceptVersion or perasSupport was"
                  + " not negotiated (protocol violation; connection torn down)");
        }
      }
      return negotiated;
    } catch (RuntimeException e) {
      if (mux != null) {
        boolean violation = mux.finalizePerasSupport(false);
        if (violation) {
          mux.close();
          if (e instanceof HandshakeException) {
            throw e;
          }
          throw new HandshakeException(
              "Peras mini-protocol SDU arrived before MsgAcceptVersion or perasSupport was"
                  + " not negotiated (protocol violation; connection torn down): "
                  + e.getMessage());
        }
      }
      throw e;
    }
  }

  /** Negotiate over the full range declaring diffusion mode, peerSharing and perasSupport. */
  public static HandshakeResult negotiate(
      MuxChannel handshakeChannel,
      long networkMagic,
      boolean initiatorOnly,
      int peerSharing,
      boolean perasSupport) {
    return negotiate(
        handshakeChannel,
        networkMagic,
        Handshake.MIN_VERSION,
        maxNegotiableVersion(),
        initiatorOnly,
        peerSharing,
        perasSupport,
        DEFAULT_RESPONSE_TIMEOUT_NANOS);
  }

  /** Convenience: negotiate as a pure initiator requesting peer sharing. */
  public static HandshakeResult negotiateWithPeerSharing(
      MuxChannel handshakeChannel, long networkMagic) {
    return negotiate(
        handshakeChannel, networkMagic, Handshake.MIN_VERSION, maxNegotiableVersion(), true, 1);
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
        maxNegotiableVersion(),
        initiatorOnly,
        peerSharing);
  }

  /**
   * NET8-1: intersect the accepted remote capabilities with ours — the initiator side of the
   * negotiation the responder performs in {@link HandshakeServer#decide}. A peer that "accepts"
   * with {@code initiatorOnly} set constrains us to initiator-only (either side serving suffices to
   * advertise it); {@code peerSharing} is enabled only when both sides asked for it. A {@link
   * HandshakeResult.Refused} passes through unchanged. Package-private for testing.
   */
  static HandshakeResult combineCapabilities(
      HandshakeResult result, boolean initiatorOnly, int peerSharing) {
    return combineCapabilities(result, initiatorOnly, peerSharing, false);
  }

  /** As {@link #combineCapabilities(HandshakeResult, boolean, int)} with our perasSupport offer. */
  static HandshakeResult combineCapabilities(
      HandshakeResult result, boolean initiatorOnly, int peerSharing, boolean localPerasSupport) {
    if (!(result instanceof HandshakeResult.Accepted accepted)) {
      return result;
    }
    VersionData remote = accepted.data();
    boolean agreedInitiatorOnly = remote.initiatorOnly() || initiatorOnly;
    int agreedPeerSharing =
        (peerSharing == Handshake.PEER_SHARING_ENABLED
                && remote.peerSharing() == Handshake.PEER_SHARING_ENABLED)
            ? Handshake.PEER_SHARING_ENABLED
            : Handshake.PEER_SHARING_DISABLED;
    boolean agreedPerasSupport =
        Handshake.agreedPerasSupport(accepted.version(), localPerasSupport, remote.perasSupport());
    return new HandshakeResult.Accepted(
        accepted.version(),
        new VersionData(
            remote.networkMagic(),
            agreedInitiatorOnly,
            agreedPeerSharing,
            remote.query(),
            agreedPerasSupport));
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
