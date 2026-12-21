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

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import java.util.Collection;
import java.util.NavigableMap;
import java.util.TreeMap;

/**
 * Codec for the Node-to-Node handshake mini-protocol (protocol 0). Verified against the CDDL in
 * handshake-node-to-node.cddl plus NodeToNode/Version.hs:
 *
 * <pre>
 *   msgProposeVersions = [0, { versionNumber =&gt; versionData }]
 *   msgAcceptVersion   = [1, versionNumber, versionData]
 *   msgRefuse          = [2, refuseReason]
 *   versionData (v≤10)    = [networkMagic, initiatorOnly]
 *   versionData (v11..15) = [networkMagic, initiatorOnly, peerSharing, query]
 *   versionData (v16)     = [networkMagic, initiatorOnly, peerSharing, query] (+ perasSupport
 *                           on the prototype line, which sends five fields at v16)
 *   versionData (v≥17)    = [networkMagic, initiatorOnly, peerSharing, query, perasSupport]
 * </pre>
 *
 * Map keys (version numbers) are written in ascending order, as canonical CBOR requires. The
 * arities track IntersectMBO/ouroboros-network {@code Cardano/Network/NodeToNode/Version.hs} (pin
 * {@code 4b3ab7664}) + the {@code node-to-node-version-data-v14/v16.cddl} specs; the rc-2026w49
 * pin moves the {@code perasSupport} field from v16 to v17 ({@code Version.hs:161,198-200} at
 * ouroboros-network {@code 7732e7ec}), which {@link #perasSupportFromVersion()} follows once a
 * W49 boot raises it. Decode accepts four or five fields at v16 in every generation.
 */
public final class Handshake {

  /** Lowest N2N protocol version we know how to encode version data for. */
  public static final int MIN_VERSION = 7;

  /** The version at and above which version data gains peerSharing + query. */
  private static final int PEER_SHARING_FROM = 11;

  /**
   * The version at and above which version data gains a trailing {@code perasSupport} bool.
   * Defaults to 16 (NodeToNodeV_16, "experimental" Peras); a {@code --leios} boot for the
   * rc-2026w49 generation raises it to 17 ({@link #usePerasSupportFromVersion}), matching the
   * respin pin (cardano-diffusion {@code Version.hs:161,198-200}: the field is sent and required
   * exactly at {@code >= minPerasVersion = V17}). The encoded bool is the proposing side's
   * {@link VersionData#perasSupport()} (false unless explicitly enabled); the negotiated support
   * is {@link #agreedPerasSupport(int, boolean, boolean)}. Volatile: the boot writes it once
   * before any handshake runs; tests set and reset it around the W49 cases.
   */
  private static volatile int perasSupportFrom = 16;

  /**
   * The version at and above which version data carries the trailing {@code perasSupport} bool:
   * 17 once a W49 boot raised it, else 16 (the prototype line).
   */
  public static int perasSupportFromVersion() {
    return perasSupportFrom;
  }

  /**
   * Composition-root setter for {@link #perasSupportFromVersion()}: a {@code --leios} boot calls
   * it once with 17 for the W49 generation and 16 otherwise. Tests only: reset to 16 afterwards.
   */
  public static void usePerasSupportFromVersion(int version) {
    if (version < PEER_SHARING_FROM) {
      throw new IllegalArgumentException(
          "peras version-data field cannot start below PEER_SHARING_FROM: " + version);
    }
    perasSupportFrom = version;
  }

  /**
   * The negotiated {@code perasSupport}: upstream's {@code min(local, remote)}, gated on the
   * negotiated {@code version} actually carrying the field ({@code version >=
   * perasSupportFromVersion()}). Never {@code true} on a pre-field version (v14/v15, or a
   * four-field v16 on the W49 pin), whatever either side stored. Total and side-effect-free.
   */
  public static boolean agreedPerasSupport(int version, boolean local, boolean remote) {
    return version >= perasSupportFrom && local && remote;
  }

  /**
   * Sentinel values for the handshake message tags, per handshake-node-to-node.cddl: 0 =
   * MsgProposeVersions, 1 = MsgAcceptVersion, 2 = MsgRefuse, 3 = MsgQueryReply. These serve as
   * discriminators throughout encode/decode; using named constants makes the wire-format intent
   * explicit.
   */
  private static final int TAG_PROPOSE = 0;

  private static final int TAG_ACCEPT = 1;
  private static final int TAG_REFUSE = 2;
  private static final int TAG_QUERY_REPLY = 3;

  private Handshake() {}

  /**
   * Encode {@code MsgProposeVersions} offering every version in {@code [minVersion, maxVersion]}
   * with the given network magic and a client-style (initiator-only) version data.
   */
  public static byte[] proposeVersions(long networkMagic, int minVersion, int maxVersion) {
    return proposeVersions(networkMagic, minVersion, maxVersion, true);
  }

  /**
   * As above, but the dialer declares its <b>diffusion mode</b>: {@code initiatorOnly=false}
   * advertises <em>InitiatorAndResponder</em> — "I also serve" — so the peer may
   * ChainSync/BlockFetch back from us over this same connection. <b>Required for an outbound
   * connection on which we run the responder bundle</b> (the diffusing followers): with the default
   * {@code initiatorOnly=true} the peer is told we never serve and so never pulls our chain — which
   * is why forged blocks never reached the relays we dial (DIFF-1). A pure client (one-shot follow,
   * peer-sharing probe) keeps {@code initiatorOnly=true}.
   */
  public static byte[] proposeVersions(
      long networkMagic, int minVersion, int maxVersion, boolean initiatorOnly) {
    return proposeVersions(
        networkMagic, minVersion, maxVersion, initiatorOnly, PEER_SHARING_DISABLED);
  }

  /**
   * {@code peerSharing} wire values: 0 = disabled, 1 = enabled (we will share/accept addresses).
   */
  public static final int PEER_SHARING_DISABLED = 0;

  public static final int PEER_SHARING_ENABLED = 1;

  /**
   * As above, also declaring whether we want <b>peer sharing</b> ({@code peerSharing=1} ⇒ the peer
   * may share its known relays with us over the PeerSharing mini-protocol; {@code 0} = no). Needed
   * to discover the wider relay set beyond the bootstrap seeds (a parallel from-genesis sync fans
   * BlockFetch across many discovered peers). Only meaningful for versions ≥ 11.
   */
  public static byte[] proposeVersions(
      long networkMagic, int minVersion, int maxVersion, boolean initiatorOnly, int peerSharing) {
    return proposeVersions(
        networkMagic, minVersion, maxVersion, initiatorOnly, peerSharing, false);
  }

  /**
   * As {@link #proposeVersions(long, int, int, boolean, int)}, also declaring our {@code
   * perasSupport} offer (encoded only at versions carrying the field; default {@code false} —
   * Peras stays off until explicitly enabled).
   */
  public static byte[] proposeVersions(
      long networkMagic,
      int minVersion,
      int maxVersion,
      boolean initiatorOnly,
      int peerSharing,
      boolean perasSupport) {
    if (minVersion < MIN_VERSION || maxVersion < minVersion) {
      throw new IllegalArgumentException("invalid version range " + minVersion + ".." + maxVersion);
    }
    VersionData self =
        new VersionData(networkMagic, initiatorOnly, peerSharing, false, perasSupport);
    CborWriter w = new CborWriter();
    w.writeArrayHeader(2).writeUInt(TAG_PROPOSE); // MsgProposeVersions tag
    w.writeMapHeader(maxVersion - minVersion + 1);
    for (int v = minVersion; v <= maxVersion; v++) { // ascending => canonical map keys
      w.writeUInt(v);
      writeVersionData(w, v, self);
    }
    return w.toByteArray();
  }

  /** Encode one version's data, choosing the arity that matches the version. */
  public static void writeVersionData(CborWriter w, int version, VersionData data) {
    if (version >= perasSupportFromVersion()) {
      // perasSupportFrom+: append the trailing perasSupport bool from the version data (the
      // local offer/answer; false unless explicitly enabled). Under W49 that is v17+ (v16 stays
      // 4 fields, as the respin pin sends it).
      w.writeArrayHeader(5)
          .writeUInt(data.networkMagic())
          .writeBool(data.initiatorOnly())
          .writeUInt(data.peerSharing())
          .writeBool(data.query())
          .writeBool(data.perasSupport());
    } else if (version >= PEER_SHARING_FROM) {
      w.writeArrayHeader(4)
          .writeUInt(data.networkMagic())
          .writeBool(data.initiatorOnly())
          .writeUInt(data.peerSharing())
          .writeBool(data.query());
    } else {
      w.writeArrayHeader(2).writeUInt(data.networkMagic()).writeBool(data.initiatorOnly());
    }
  }

  // ----- responder side (we accept an inbound peer) -----

  /**
   * Decode {@code MsgProposeVersions}: the peer's offered {@code version => data} map, restricted
   * to the versions we know ({@code [MIN_VERSION, HandshakeClient.maxNegotiableVersion()]}).
   *
   * <p>N-HS-RESIDUE: this follows ouroboros-network's {@code decodeVersions} ({@code
   * ouroboros-network/framework/lib/Ouroboros/Network/Protocol/Handshake/Codec.hs} at {@code
   * a3d8017e7}). The table is read with {@code decodeMapLen}, so it must be definite. Each key and
   * value is read as a term; a key the version codec does not recognise is skipped with its value.
   * The recognised keys must be strictly ascending, or the message fails ("unordered version"),
   * which also refuses a repeated version. A version's data is decoded only when that version is
   * chosen ({@code acceptOrRefuse}), so data that does not decode is kept as {@link
   * VersionData#malformed} and answered with {@code HandshakeDecodeError} if it is picked.
   *
   * <p>cardano-node and cardano-cli encode the table with {@code encodeVersions}, a definite map in
   * ascending key order ({@code Map.foldMapWithKey}), so no real peer is refused by the order rule.
   */
  public static NavigableMap<Integer, VersionData> decodeOffers(CborReader r) {
    expectArity(r.readArrayHeader(), 2, "MsgProposeVersions [0, map]");
    long tag = r.readUInt();
    if (tag != TAG_PROPOSE) {
      throw new HandshakeException("expected MsgProposeVersions (0), got " + tag);
    }
    long n = r.readMapHeader();
    if (n < 0) {
      throw new HandshakeException("MsgProposeVersions: version table must be a definite map");
    }
    NavigableMap<Integer, VersionData> versions = new TreeMap<>();
    int previous = -1;
    for (long i = 0; i < n; i++) {
      int version = knownVersion(r);
      if (version < 0) {
        r.skipValue(); // an unrecognised version's data is not decoded
        continue;
      }
      if (version <= previous) {
        throw new HandshakeException("codecHandshake.Propose: unordered version " + version);
      }
      previous = version;
      versions.put(version, decodeVersionDataOrMalformed(r, version));
    }
    return versions;
  }

  /**
   * One version-table key, or -1 when it names no version we know. As {@code
   * nodeToNodeVersionCodec}, only an unsigned integer naming a known version counts; the whole
   * value is compared, so no wide key narrows onto a known one.
   */
  private static int knownVersion(CborReader r) {
    if (r.peekMajorType() != 0) {
      r.skipValue(); // not an unsigned integer: never a version number
      return -1;
    }
    long key = r.readUInt();
    return key >= MIN_VERSION && key <= HandshakeClient.maxNegotiableVersion() ? (int) key : -1;
  }

  /** Read one version's data as a whole term, then decode it; a failure is kept, not thrown. */
  private static VersionData decodeVersionDataOrMalformed(CborReader r, int version) {
    CborReader term = new CborReader(r.readRawItem());
    try {
      VersionData data = decodeVersionData(term, version);
      if (term.hasRemaining()) {
        throw new HandshakeException("versionData: trailing bytes");
      }
      return data;
    } catch (RuntimeException undecodable) {
      return VersionData.malformed(
          undecodable.getMessage() == null
              ? undecodable.getClass().getSimpleName()
              : undecodable.getMessage());
    }
  }

  /** Encode {@code MsgAcceptVersion} for the negotiated version. */
  public static byte[] acceptVersion(int version, VersionData data) {
    CborWriter w = new CborWriter();
    w.writeArrayHeader(3).writeUInt(TAG_ACCEPT).writeUInt(version);
    writeVersionData(w, version, data);
    return w.toByteArray();
  }

  /**
   * Encode {@code MsgQueryReply} (tag 3): the version table we support, returned to a peer that
   * proposed with the {@code query} flag set (N2N-11) instead of accepting. Same {@code {version =>
   * data}} shape as the proposal, with our server-side version data.
   */
  public static byte[] queryReply(long networkMagic, int minVersion, int maxVersion) {
    return queryReply(networkMagic, minVersion, maxVersion, false);
  }

  /** As {@link #queryReply(long, int, int)}, declaring our {@code perasSupport} answer. */
  public static byte[] queryReply(
      long networkMagic, int minVersion, int maxVersion, boolean perasSupport) {
    CborWriter w = new CborWriter();
    w.writeArrayHeader(2).writeUInt(TAG_QUERY_REPLY);
    w.writeMapHeader(maxVersion - minVersion + 1);
    for (int v = minVersion; v <= maxVersion; v++) { // ascending => canonical map keys
      w.writeUInt(v);
      writeVersionData(w, v, VersionData.server(networkMagic, perasSupport));
    }
    return w.toByteArray();
  }

  /** Encode {@code MsgRefuse} with a {@code VersionMismatch} listing the versions we support. */
  public static byte[] refuseVersionMismatch(Collection<Integer> supportedVersions) {
    CborWriter w = new CborWriter();
    w.writeArrayHeader(2).writeUInt(TAG_REFUSE); // MsgRefuse
    w.writeArrayHeader(2).writeUInt(0); // refuseReason = [0, [versions]] (VersionMismatch)
    w.writeArrayHeader(supportedVersions.size());
    for (int v : supportedVersions) {
      w.writeUInt(v);
    }
    return w.toByteArray();
  }

  /**
   * Encode {@code MsgRefuse} with {@code Refused}: {@code [2, [2, version, text]]} — the reply
   * {@code acceptOrRefuse} gives when the chosen (greatest common) version's data decodes but
   * {@code acceptableVersion} refuses it, e.g. a network-magic mismatch (HS-MAGIC-N2C; owner
   * decision 2026-10-01). Verified against {@code cddl/specs/handshake-node-to-node.cddl}'s {@code
   * refuseReasonRefused = [2, versionNumber, tstr]} and {@code
   * Ouroboros.Network.Protocol.Handshake.Codec}'s {@code encodeRefuseReason} ({@code
   * ouroboros-network-framework-0.19.2.0}), which encodes it with the same arity-3 shape as {@link
   * #refuseDecodeError}, just tag 2 instead of 1.
   */
  public static byte[] refuseRefused(int version, String reason) {
    CborWriter w = new CborWriter();
    w.writeArrayHeader(2).writeUInt(TAG_REFUSE); // MsgRefuse
    w.writeArrayHeader(3).writeUInt(2).writeUInt(version).writeText(reason);
    return w.toByteArray();
  }

  /**
   * Encode {@code MsgRefuse} with {@code HandshakeDecodeError}: {@code [2, [1, version, text]]},
   * the reply {@code acceptOrRefuse} gives when the chosen version's data does not decode.
   */
  public static byte[] refuseDecodeError(int version, String reason) {
    CborWriter w = new CborWriter();
    w.writeArrayHeader(2).writeUInt(TAG_REFUSE); // MsgRefuse
    w.writeArrayHeader(3).writeUInt(1).writeUInt(version).writeText(reason);
    return w.toByteArray();
  }

  /** Decode a handshake response: {@code MsgAcceptVersion} or {@code MsgRefuse}. */
  public static HandshakeResult decodeResponse(CborReader r) {
    long arity = r.readArrayHeader(); // outer array; the count depends on the tag below
    long tag = r.readUInt();
    // NET4-1: the tag is a 64-bit uint on the wire; narrowing it before the range check would
    // accept 2^32+k whenever k names a known tag. Only the tags we handle (0..3) narrow safely;
    // anything else (including uints >= 2^63, which read back negative) is malformed.
    if (tag < 0 || tag > 3) {
      throw new HandshakeException("handshake message tag out of range: " + tag);
    }
    return switch ((int) tag) {
      case TAG_ACCEPT -> {
        expectArity(arity, 3, "MsgAcceptVersion [1, version, data]");
        int version = checkedVersion(r.readUInt());
        yield new HandshakeResult.Accepted(version, decodeVersionData(r, version));
      }
      case TAG_REFUSE -> {
        expectArity(arity, 2, "MsgRefuse [2, reason]");
        yield new HandshakeResult.Refused(decodeRefuseReason(r));
      }
      case TAG_QUERY_REPLY -> {
        expectArity(arity, 2, "MsgQueryReply [3, table]");
        yield new HandshakeResult.Refused("peer replied to a version query (msg 3)");
      }
      default -> throw new HandshakeException("unknown handshake message tag " + tag);
    };
  }

  /** Reject a handshake frame whose element count does not match the shape its tag implies. */
  private static void expectArity(long actual, int expected, String what) {
    if (actual != expected) {
      throw new HandshakeException(what + " expected arity " + expected + ", got " + actual);
    }
  }

  /**
   * Decode one version's data with the shape {@code version} defines (HC83), as {@code
   * nodeToNodeCodecCBORTerm version} does (cardano-diffusion 1.3.0.1 {@code
   * api/lib/Cardano/Network/NodeToNode/Version.hs:191-225}; identical at ouroboros-network {@code
   * 2f1c154f}; amaru {@code protocol_messages/version_data.rs:194-215}):
   *
   * <ul>
   *   <li>below v11: {@code [magic, initiatorOnly]};
   *   <li>v11..v15: {@code [magic, initiatorOnly, peerSharing, query]};
   *   <li>v16+: the same plus a trailing {@code perasSupport} bool — exactly five fields — on the
   *       prototype line; the rc-2026w49 pin sends that fifth field only at v17+ ({@code
   *       Version.hs:198-200}), so v16 is four fields there.
   * </ul>
   *
   * <p>v16 accepts four OR five fields in every generation (accept what either upstream pin
   * accepts: the prototype line sends five, the respin pin four). Any other arity, or a non-bool
   * fifth field, is a decode error for that version, which the responder answers with {@code
   * HandshakeDecodeError} if it picks the version (N-HS-RESIDUE). This used to accept arity 2 or
   * 4+ for every version (Postel, after leios-era nodes proposed v16's five fields while bean
   * decoded every offered version): a v14 offer with two fields then completed with
   * peerSharing/query silently defaulted. Versions bean does not know are skipped undecoded
   * ({@link #decodeOffers}), so a newer version's longer data can never reach this. The decoded
   * perasSupport bool is stored verbatim in {@link VersionData#perasSupport()} (false when the
   * wire form carried no fifth field); negotiation gates it via {@link #agreedPerasSupport}.
   */
  private static VersionData decodeVersionData(CborReader r, int version) {
    long arity = r.readArrayHeader();
    int perasFrom = perasSupportFromVersion();
    // HIGH-3: v16 accepts four OR five fields in every generation, regardless of whether the
    // perasSupport field's home version is 16 (prototype line) or 17 (rc-2026w49 pin) — the
    // 4-field form is what a W49/TxOutboundV2 peer proposes at v16 to a default node.
    boolean v16Five = version == 16 && arity == 5;
    boolean v16Four = version == 16 && arity == 4;
    int expected =
        version >= perasFrom ? 5 : version >= PEER_SHARING_FROM ? 4 : 2;
    if (arity != expected && !v16Five && !v16Four) {
      throw new HandshakeException(
          "versionData for v" + version + ": expected arity " + expected + ", got " + arity);
    }
    long magic = r.readUInt();
    boolean initiatorOnly = r.readBool();
    int peerSharing = 0;
    boolean query = false;
    if (expected >= 4 || v16Five || v16Four) {
      // NET4-1: peerSharing is a 0/1 flag; a wider uint narrowing onto 0/1 is malformed.
      long peerSharingWire = r.readUInt();
      if (peerSharingWire < 0 || peerSharingWire > 1) {
        throw new HandshakeException("peerSharing out of range: " + peerSharingWire);
      }
      peerSharing = (int) peerSharingWire;
      query = r.readBool();
    }
    boolean perasSupport = false;
    if (arity == 5) { // the fifth bool is present iff the wire form carried five fields
      perasSupport = r.readBool(); // perasSupport: must be a bool; stored for negotiation
    }
    return new VersionData(magic, initiatorOnly, peerSharing, query, perasSupport);
  }

  private static String decodeRefuseReason(CborReader r) {
    r.readArrayHeader();
    long code = r.readUInt();
    // NET4-1: the refuse code is 0..2; a wider uint narrowing onto one of them is malformed.
    if (code < 0 || code > 2) {
      throw new HandshakeException("refuse code out of range: " + code);
    }
    return switch ((int) code) {
      case 0 -> "VersionMismatch; peer supports " + readVersionList(r);
      case 1 ->
          "HandshakeDecodeError(v" + checkedVersion(r.readUInt()) + "): " + r.readTextString();
      case 2 -> "Refused(v" + checkedVersion(r.readUInt()) + "): " + r.readTextString();
      default -> throw new HandshakeException("refuse code out of range: " + code);
    };
  }

  /**
   * NET4-1: a version number is a positive {@code int} on the wire; anything wider is malformed
   * rather than truncated.
   */
  private static int checkedVersion(long version) {
    if (version < 0 || version > Integer.MAX_VALUE) {
      throw new HandshakeException("version number out of range: " + version);
    }
    return (int) version;
  }

  private static String readVersionList(CborReader r) {
    long n = r.readArrayHeader();
    StringBuilder sb = new StringBuilder("[");
    if (n < 0) { // indefinite
      boolean first = true;
      while (!r.tryReadBreak()) {
        if (!first) {
          sb.append(',');
        }
        sb.append(checkedVersion(r.readUInt()));
        first = false;
      }
    } else {
      for (long i = 0; i < n; i++) {
        if (i > 0) {
          sb.append(',');
        }
        sb.append(checkedVersion(r.readUInt()));
      }
    }
    return sb.append(']').toString();
  }
}
