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
import java.util.ArrayList;
import java.util.List;
import java.util.NavigableMap;

/**
 * Drives the responder side of the handshake: decode the peer's proposed versions and accept the
 * highest one we both support whose network magic matches ours; otherwise refuse with {@code
 * Refused} when a common version number existed, or {@code VersionMismatch} when none did
 * (HS-MAGIC-N2C). The mirror of {@link HandshakeClient}.
 *
 * <p><b>HS-MAGIC-FALLBACK:</b> upstream picks the single greatest version both sides claim to
 * support — a plain version-NUMBER intersection, ignoring magic (ouroboros-network-framework {@code
 * Protocol/Handshake/Client.hs} {@code acceptOrRefuse}, {@code lookupGreatestCommonKey}) — and
 * decides accept/refuse for THAT version alone; its magic check ({@code
 * Ouroboros.Network.NodeToNode.Version}'s {@code acceptableVersion}) refuses the WHOLE handshake on
 * a mismatch, it never retries a lower version. {@link #decide} is upstream-exact by default. The
 * one exception is {@code com.zw3rk.bean.network.protocols.relay.RelayServer}'s multi-network
 * dispatch, which must pass {@code allowMagicFallback = true} to its own {@link #decide} call so a
 * peer whose proposal names an unrelated magic at a higher version than one this listener owns is
 * still served — every other listener (plain node, producer, a single-network relay) gets the
 * strict, Refused-on-mismatch behaviour.
 *
 * <p><b>HS-MAGIC-N2C (owner decision 2026-10-01):</b> the magic-mismatch refusal above is wire code
 * 2 ({@code Refused}), matching upstream's {@code acceptOrRefuse} {@code Refuse err -> Left
 * (Refused vNumber err)} — never wire code 0 ({@code VersionMismatch}), which upstream reserves for
 * its {@code Nothing} case (no version NUMBER in common at all). This applies whether the magic
 * mismatch is decided immediately (the strict, non-fallback path) or only after the relay's
 * magic-fallback scan above exhausts every lower candidate too — from the wire's perspective both
 * are "the greatest common version's magic did not match".
 */
public final class HandshakeServer {

  private HandshakeServer() {}

  /**
   * BEAN-AR-20260818-03 — <b>total wall-clock budget for receiving a peer's proposal</b>, used by
   * every overload that does not name its own. A socket read timeout cannot bound this: {@code
   * SO_TIMEOUT} restarts on any read that returns ≥ 1 byte, so a peer dribbling one byte per window
   * never trips it and holds its inbound connection slot until the reassembly cap tears the link (≈
   * 15.8 h on the 5 760-byte handshake cap) — instantly renewable, and only 8 source IPs are needed
   * to park all 256 slots. The proposal is the peer's <em>first</em> message and it is sent
   * immediately on connect, so the honest cost is one network round trip: upstream
   * ouroboros-network allows 10 s for the whole handshake, and 60 s here is 6× that — no conforming
   * peer can need it, while the adversarial hold drops from hours to a minute.
   */
  public static final long DEFAULT_PROPOSAL_TIMEOUT_NANOS = 60_000_000_000L;

  /** Respond over the full known version range {@code [MIN_VERSION, MAX_VERSION]}. */
  public static HandshakeResult respond(MuxChannel handshakeChannel, long networkMagic) {
    return respond(
        handshakeChannel, networkMagic, Handshake.MIN_VERSION, HandshakeClient.maxNegotiableVersion());
  }

  /** Respond over the full version range, advertising our {@code peerSharing} willingness. */
  public static HandshakeResult respond(
      MuxChannel handshakeChannel, long networkMagic, int peerSharing) {
    return respond(
        handshakeChannel,
        networkMagic,
        Handshake.MIN_VERSION,
        HandshakeClient.maxNegotiableVersion(),
        peerSharing);
  }

  /**
   * As {@link #respond(MuxChannel, long, int)} but with an explicit total wall-clock budget for
   * receiving the peer's proposal — what an untrusted inbound listener must pass
   * (BEAN-AR-20260818-03).
   */
  public static HandshakeResult respond(
      MuxChannel handshakeChannel, long networkMagic, int peerSharing, long proposalTimeoutNanos) {
    return respond(
        handshakeChannel,
        networkMagic,
        Handshake.MIN_VERSION,
        HandshakeClient.maxNegotiableVersion(),
        peerSharing,
        proposalTimeoutNanos);
  }

  /** Respond accepting a version in {@code [minVersion, maxVersion]}. */
  public static HandshakeResult respond(
      MuxChannel handshakeChannel, long networkMagic, int minVersion, int maxVersion) {
    return respond(
        handshakeChannel, networkMagic, minVersion, maxVersion, Handshake.PEER_SHARING_DISABLED);
  }

  /** As above, advertising our {@code peerSharing} willingness (0 disabled / 1 enabled). */
  public static HandshakeResult respond(
      MuxChannel handshakeChannel,
      long networkMagic,
      int minVersion,
      int maxVersion,
      int peerSharing) {
    return respond(
        handshakeChannel,
        networkMagic,
        minVersion,
        maxVersion,
        peerSharing,
        DEFAULT_PROPOSAL_TIMEOUT_NANOS);
  }

  /**
   * As above, with an explicit total wall-clock budget for receiving the peer's proposal
   * (BEAN-AR-20260818-03). A non-positive {@code proposalTimeoutNanos} waits indefinitely — never
   * pass that for an untrusted inbound peer; see {@link #DEFAULT_PROPOSAL_TIMEOUT_NANOS} for why a
   * per-read socket timeout is not a substitute.
   *
   * @throws com.zw3rk.bean.network.mux.MuxException if the proposal is not complete within the
   *     budget (the caller's teardown then frees the connection slot), or if the channel closes
   *     first
   */
  public static HandshakeResult respond(
      MuxChannel handshakeChannel,
      long networkMagic,
      int minVersion,
      int maxVersion,
      int peerSharing,
      long proposalTimeoutNanos) {
    return respond(
        handshakeChannel,
        networkMagic,
        minVersion,
        maxVersion,
        peerSharing,
        proposalTimeoutNanos,
        false);
  }

  /**
   * As {@link #respond(MuxChannel, long, int, int, int, long)}, declaring our {@code
   * perasSupport} answer (false unless explicitly enabled): the negotiated support is {@code
   * local && remote} gated on the accepted version, exposed as {@link
   * HandshakeResult#acceptedPerasSupport()} and recorded on the connection's mux.
   */
  public static HandshakeResult respond(
      MuxChannel handshakeChannel,
      long networkMagic,
      int minVersion,
      int maxVersion,
      int peerSharing,
      long proposalTimeoutNanos,
      boolean localPerasSupport) {
    NavigableMap<Integer, VersionData> proposal =
        receiveProposal(handshakeChannel, proposalTimeoutNanos);
    return decide(
        handshakeChannel,
        proposal,
        networkMagic,
        minVersion,
        maxVersion,
        peerSharing,
        false,
        localPerasSupport);
  }

  /**
   * Receive-only phase of the responder handshake (BEAN-AR-20260818-03): block for the peer's
   * proposal within {@code proposalTimeoutNanos}, decoded but not yet acted on. Split out from
   * {@link #decide} so a caller that owns more than one network magic can inspect the proposal
   * before choosing which network's rules — and which reply channel state — should answer it.
   *
   * @throws com.zw3rk.bean.network.mux.MuxException if the proposal is not complete within the
   *     budget (the caller's teardown then frees the connection slot), or if the channel closes
   *     first
   */
  public static NavigableMap<Integer, VersionData> receiveProposal(
      MuxChannel handshakeChannel, long proposalTimeoutNanos) {
    return handshakeChannel.receive(Handshake::decodeOffers, proposalTimeoutNanos);
  }

  /**
   * Decide-only phase of the responder handshake: given an already-received {@code proposal}, find
   * the single greatest version both sides claim to support, answer a query probe (N2N-11), accept,
   * or refuse — verbatim the second half of the original combined {@code respond}, extracted so
   * {@link #receiveProposal} can run first. Upstream-exact (HS-MAGIC-FALLBACK): equivalent to
   * {@code decide(.., allowMagicFallback = false)}; see that overload and the class javadoc.
   */
  public static HandshakeResult decide(
      MuxChannel handshakeChannel,
      NavigableMap<Integer, VersionData> proposal,
      long networkMagic,
      int minVersion,
      int maxVersion,
      int peerSharing) {
    return decide(
        handshakeChannel, proposal, networkMagic, minVersion, maxVersion, peerSharing, false);
  }

  /**
   * As {@link #decide(MuxChannel, NavigableMap, long, int, int, int)}, with {@code
   * allowMagicFallback} naming the HS-MAGIC-FALLBACK tolerance.
   *
   * <p>{@code false} (upstream-exact, the overload above): scan versions highest-to-lowest to find
   * the single greatest version offered — ouroboros-network's {@code lookupGreatestCommonKey}, a
   * version-NUMBER intersection that does not look at magic — and decide for THAT version alone:
   * malformed data refuses with a decode error, a query flag answers the probe, a magic mismatch
   * refuses the WHOLE handshake. No lower version is ever considered once the greatest common one
   * is found. This is what every listener except the one below must use.
   *
   * <p>{@code true}: after a magic mismatch at the greatest common version, keep scanning downward
   * for a LOWER common version whose magic does match, instead of refusing immediately. Upstream
   * has no such step. It exists only for {@code
   * com.zw3rk.bean.network.protocols.relay.RelayServer}'s multi-network dispatch: {@code
   * dispatchMagic} performs this identical descending scan to CHOOSE which network's magic to
   * decide against in the first place (so a peer whose proposal's top version names an unrelated/
   * foreign magic, but a lower version names a network this listener owns, is dispatched to that
   * owned network); this overload is what lets the ensuing {@code decide} call actually land the
   * peer there instead of re-refusing on the top version it was already passed over for. Never pass
   * {@code true} for a plain node, producer, or single-network relay listener.
   */
  public static HandshakeResult decide(
      MuxChannel handshakeChannel,
      NavigableMap<Integer, VersionData> proposal,
      long networkMagic,
      int minVersion,
      int maxVersion,
      int peerSharing,
      boolean allowMagicFallback) {
    return decide(
        handshakeChannel,
        proposal,
        networkMagic,
        minVersion,
        maxVersion,
        peerSharing,
        allowMagicFallback,
        false);
  }

  /** As {@link #decide(MuxChannel, NavigableMap, long, int, int, int, boolean)} with our perasSupport. */
  public static HandshakeResult decide(
      MuxChannel handshakeChannel,
      NavigableMap<Integer, VersionData> proposal,
      long networkMagic,
      int minVersion,
      int maxVersion,
      int peerSharing,
      boolean allowMagicFallback,
      boolean localPerasSupport) {
    // Prefer the highest mutually-supported version with a matching network magic.
    int greatestCommonVersion = -1;
    for (int version = maxVersion; version >= minVersion; version--) {
      VersionData offered = proposal.get(version);
      if (offered == null) {
        continue; // not offered: takes no part in "the greatest common version"
      }
      if (offered.malformed()) {
        // N-HS-RESIDUE: acceptOrRefuse decodes the chosen version's data only, and answers a
        // failure with HandshakeDecodeError for that version instead of failing the proposal.
        handshakeChannel.send(Handshake.refuseDecodeError(version, offered.decodeError()));
        return new HandshakeResult.Refused(
            "handshake decode error for version " + version + ": " + offered.decodeError());
      }
      if (greatestCommonVersion < 0) {
        // HS-MAGIC-N2C (owner decision 2026-10-01): `version` is the single greatest version
        // both sides claim to support (ouroboros-network's lookupGreatestCommonKey). A magic
        // mismatch here is upstream's `Refused`, never `VersionMismatch` (reserved below for
        // when no version number overlaps at all) — whether decided immediately (strict) or
        // only once the relay's magic-fallback scan below also finds no lower candidate.
        greatestCommonVersion = version;
      }
      if (offered.networkMagic() == networkMagic) {
        // N2N-11: a proposal with the query flag set is a capability probe — reply with
        // MsgQueryReply (the version table) rather than completing a handshake, per the spec.
        if (offered.query()) {
          handshakeChannel.send(
              Handshake.queryReply(networkMagic, minVersion, maxVersion, localPerasSupport));
          return new HandshakeResult.Refused(
              "query reply sent (peer probed versions, did not connect)", true);
        }
        // NET8-1: negotiate the intersection of the capabilities — the agreed version data
        // carries the peer's initiatorOnly offer and peerSharing only when both sides enable it.
        boolean agreedInitiatorOnly = offered.initiatorOnly();
        int agreedPeerSharing =
            (peerSharing == Handshake.PEER_SHARING_ENABLED
                    && offered.peerSharing() == Handshake.PEER_SHARING_ENABLED)
                ? Handshake.PEER_SHARING_ENABLED
                : Handshake.PEER_SHARING_DISABLED;
        boolean agreedPerasSupport =
            Handshake.agreedPerasSupport(version, localPerasSupport, offered.perasSupport());
        VersionData ours =
            new VersionData(
                networkMagic, agreedInitiatorOnly, agreedPeerSharing, false, agreedPerasSupport);
        HandshakeResult.Accepted accepted = new HandshakeResult.Accepted(version, ours);
        // HIGH-2: record the negotiated Peras support on the mux BEFORE sending
        // MsgAcceptVersion — a fast initiator sends its first 16/17 SDU immediately on receipt,
        // and that SDU must not race this flag and be torn down as unnegotiated.
        if (handshakeChannel.mux() != null) {
          handshakeChannel.mux().acceptedPerasSupport(accepted.acceptedPerasSupport());
        }
        handshakeChannel.send(Handshake.acceptVersion(version, ours));
        return accepted;
      }
      // HS-MAGIC-FALLBACK: `version` IS the greatest common version (the first one offered,
      // scanning from the top) and its magic does not match. Upstream refuses unconditionally
      // here; only the relay's multi-network dispatch may keep looking for a lower one.
      if (!allowMagicFallback) {
        break;
      }
    }
    if (greatestCommonVersion >= 0) {
      // HS-MAGIC-N2C: a common version number existed (greatestCommonVersion) but no magic ever
      // matched — upstream's acceptableVersion (NodeToNode/Version.hs) refuses with `Refused
      // vNumber reason`, never `VersionMismatch` (that reason lists OUR whole supported range,
      // which is only right when no version number overlaps at all; see the branch below). Keyed
      // to the greatest common version, exactly as upstream decides it — whether this is the
      // immediate strict refusal or the relay's magic-fallback scan found nothing either.
      String reason =
          "network magic "
              + networkMagic
              + " refused at version "
              + greatestCommonVersion
              + "; peer offered "
              + describe(proposal);
      handshakeChannel.send(Handshake.refuseRefused(greatestCommonVersion, reason));
      return new HandshakeResult.Refused(reason);
    }
    List<Integer> supported = new ArrayList<>();
    for (int version = minVersion; version <= maxVersion; version++) {
      supported.add(version);
    }
    handshakeChannel.send(Handshake.refuseVersionMismatch(supported));
    // Name what the peer offered so a refusal is diagnosable even for tunnelled peers that all
    // present as 127.0.0.1: their version range + network magic(s). A mismatch then identifies the
    // culprit (e.g. a preprod peer, magic 1, dialing a preview port — the refusal flood seen live).
    return new HandshakeResult.Refused(
        "no common version with network magic "
            + networkMagic
            + "; peer offered "
            + describe(proposal));
  }

  /**
   * Compact, log-friendly summary of a peer's proposal: its version range and distinct magic(s).
   */
  private static String describe(NavigableMap<Integer, VersionData> proposal) {
    if (proposal.isEmpty()) {
      return "nothing (empty proposal)";
    }
    java.util.TreeSet<Long> magics = new java.util.TreeSet<>();
    for (VersionData v : proposal.values()) {
      if (!v.malformed()) {
        magics.add(v.networkMagic());
      }
    }
    return "versions " + proposal.firstKey() + ".." + proposal.lastKey() + ", magic(s) " + magics;
  }
}
