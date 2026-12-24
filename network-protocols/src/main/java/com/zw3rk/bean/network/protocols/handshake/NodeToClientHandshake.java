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

import com.zw3rk.bean.cbor.CborException;
import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.network.mux.MuxChannel;
import java.util.ArrayList;
import java.util.List;
import java.util.NavigableMap;
import java.util.TreeMap;

/**
 * The Node-to-Client handshake (mini-protocol 0) — the first thing a local client such as {@code
 * cardano-cli} runs over the node's local socket. Structurally identical to the N2N handshake
 * (messages {@code propose=[0,table]}, {@code accept=[1,vnum,data]}, {@code refuse=[2,reason]}),
 * but two things differ (verified against {@code handshake-node-to-client.cddl}):
 *
 * <ul>
 *   <li>the on-the-wire version number carries bit&nbsp;15: {@code versionNumber = 0x8000 |
 *       version}, so {@code NodeToClientV16..V24} are {@code 32784..32792};
 *   <li>the version data is {@code [networkMagic, query]} ({@code query} a bool), not the N2N
 *       tuple.
 * </ul>
 *
 * <p>We are the responder (the node); a client proposes, and we decide for the single greatest
 * version both sides claim to support — never a lower one, even when its magic would match
 * (HS-MAGIC-N2C: N2C has no multi-network dispatch, unlike {@code
 * com.zw3rk.bean.network.protocols.relay.RelayServer}'s N2N dispatch, so it is always
 * upstream-exact). A magic match accepts; a mismatch at that version refuses with {@code Refused};
 * no common version number at all refuses with {@code VersionMismatch} (owner decision 2026-10-01).
 * The client-side methods exist for loopback tests.
 */
public final class NodeToClientHandshake {

  /** Bit 15: every N2C version number is {@code 0x8000 | version}. */
  private static final int VERSION_FLAG = 0x8000;

  /**
   * Lowest N2C version we negotiate (NodeToClientV16 — the first Conway-capable line we accept).
   */
  public static final int MIN_VERSION = 16;

  /**
   * Highest N2C version we negotiate. {@code NodeToClientV_24} is the latest <em>released</em>
   * version since cardano-node 12.0.0 (ouroboros-consensus #2612: {@code
   * latestReleasedNodeVersion} = {@code (NodeToNodeV_16, NodeToClientV_24)}), offered without
   * experimental protocols — on the V24 surface clients can use the {@code GetStakePoolState}
   * and {@code GetLeiosCommittee} queries.
   */
  public static final int MAX_VERSION = 24;

  private NodeToClientHandshake() {}

  /** The negotiated outcome. */
  public record Result(boolean accepted, int version, long networkMagic, String refuseReason) {
    public static Result accepted(int version, long networkMagic) {
      return new Result(true, version, networkMagic, null);
    }

    public static Result refused(String reason) {
      return new Result(false, -1, -1, reason);
    }
  }

  // ----- encoders -----

  /** {@code MsgProposeVersions}: offer every version in {@code [min, max]} with our magic. */
  public static byte[] proposeVersions(long networkMagic, int minVersion, int maxVersion) {
    CborWriter w = new CborWriter().writeArrayHeader(2).writeUInt(0); // [0, versionTable]
    w.writeMapHeader(maxVersion - minVersion + 1);
    for (int v = minVersion; v <= maxVersion; v++) { // ascending => canonical map keys
      w.writeUInt(VERSION_FLAG | v);
      writeVersionData(w, networkMagic);
    }
    return w.toByteArray();
  }

  /** {@code MsgAcceptVersion} for the negotiated version. */
  public static byte[] acceptVersion(int version, long networkMagic) {
    CborWriter w =
        new CborWriter().writeArrayHeader(3).writeUInt(1).writeUInt(VERSION_FLAG | version);
    writeVersionData(w, networkMagic);
    return w.toByteArray();
  }

  /**
   * {@code MsgQueryReply = [3, versionTable]}: every version we support with our version data, the
   * answer to a client that proposed with {@code query = true} (N-HS).
   */
  public static byte[] queryReply(long networkMagic) {
    CborWriter w = new CborWriter().writeArrayHeader(2).writeUInt(3);
    w.writeMapHeader(MAX_VERSION - MIN_VERSION + 1);
    for (int v = MIN_VERSION; v <= MAX_VERSION; v++) { // ascending => canonical map keys
      w.writeUInt(VERSION_FLAG | v);
      writeVersionData(w, networkMagic);
    }
    return w.toByteArray();
  }

  /**
   * {@code MsgRefuse} with {@code HandshakeDecodeError}: {@code [2, [1, version, text]]}, the reply
   * {@code acceptOrRefuse} gives when the chosen version's data does not decode (N-HS-RESIDUE).
   */
  public static byte[] refuseDecodeError(int version, String reason) {
    CborWriter w = new CborWriter().writeArrayHeader(2).writeUInt(2); // MsgRefuse
    w.writeArrayHeader(3).writeUInt(1).writeUInt(VERSION_FLAG | version).writeText(reason);
    return w.toByteArray();
  }

  /**
   * {@code MsgRefuse} with {@code Refused}: {@code [2, [2, version, text]]} — the reply {@code
   * acceptOrRefuse} gives when the chosen (greatest common) version's data decodes but {@code
   * acceptableVersion} refuses it, e.g. a network-magic mismatch (HS-MAGIC-N2C; owner decision
   * 2026-10-01). Same arity-3 refuseReason shape as {@link #refuseDecodeError}, tag 2 not 1; see
   * {@link Handshake#refuseRefused} for the primary-source citation (the N2N and N2C handshakes
   * share the same {@code RefuseReason} codec).
   */
  public static byte[] refuseRefused(int version, String reason) {
    CborWriter w = new CborWriter().writeArrayHeader(2).writeUInt(2); // MsgRefuse
    w.writeArrayHeader(3).writeUInt(2).writeUInt(VERSION_FLAG | version).writeText(reason);
    return w.toByteArray();
  }

  /** {@code MsgRefuse} with a {@code VersionMismatch} listing the versions we support. */
  public static byte[] refuseVersionMismatch(List<Integer> supportedVersions) {
    CborWriter w = new CborWriter().writeArrayHeader(2).writeUInt(2); // MsgRefuse
    w.writeArrayHeader(2).writeUInt(0); // refuseReason = [0, [versions]] (VersionMismatch)
    w.writeArrayHeader(supportedVersions.size());
    for (int v : supportedVersions) {
      w.writeUInt(VERSION_FLAG | v);
    }
    return w.toByteArray();
  }

  /** {@code nodeToClientVersionData = [networkMagic, query]} (we never query). */
  private static void writeVersionData(CborWriter w, long networkMagic) {
    w.writeArrayHeader(2).writeUInt(networkMagic).writeBool(false);
  }

  // ----- responder (the node accepts an inbound local client) -----

  /**
   * Accept the highest mutually-supported version whose magic matches, else refuse. A client that
   * set {@code query} on that version is probing, not connecting (N-HS): it gets {@code
   * MsgQueryReply} with our version table and no session, as {@code handshakeServerPeer} answers
   * {@code query agreedData} (the agreed {@code query} is the client's, since ours is false).
   */
  public static Result respond(MuxChannel handshake, long networkMagic) {
    NavigableMap<Integer, Offer> proposal = handshake.receive(NodeToClientHandshake::decodeOffers);
    int greatestCommonVersion = -1;
    for (int v = MAX_VERSION; v >= MIN_VERSION; v--) {
      Offer offer = proposal.get(v);
      if (offer == null) {
        continue; // not offered: takes no part in "the greatest common version"
      }
      if (offer.malformed()) {
        // N-HS-RESIDUE: only the chosen version's data is decoded; a failure is answered with
        // HandshakeDecodeError for that version, as acceptOrRefuse does.
        handshake.send(refuseDecodeError(v, offer.decodeError()));
        return Result.refused(
            "handshake decode error for N2C version " + v + ": " + offer.decodeError());
      }
      if (offer.networkMagic() == networkMagic) {
        if (offer.query()) {
          handshake.send(queryReply(networkMagic));
          return Result.refused("query reply sent (client probed versions, did not connect)");
        }
        handshake.send(acceptVersion(v, networkMagic));
        return Result.accepted(v, networkMagic);
      }
      // HS-MAGIC-N2C: `v` IS the greatest common version (the first one offered, scanning from
      // the top) and its magic does not match. N2C has no multi-network dispatch concept at all
      // (unlike com.zw3rk.bean.network.protocols.relay.RelayServer's N2N dispatch, the one
      // place HS-MAGIC-FALLBACK is intentionally kept, scoped by WS66) so it must behave exactly
      // as upstream: refuse, never retry a lower version.
      greatestCommonVersion = v;
      break;
    }
    if (greatestCommonVersion >= 0) {
      // HS-MAGIC-N2C (owner decision 2026-10-01): a common version number existed but its magic
      // did not match — upstream's acceptableVersion (NodeToClient/Version.hs) answers Refused
      // (wire code 2), never VersionMismatch (code 0, reserved for when no version number
      // overlaps at all; see below).
      String reason =
          "network magic " + networkMagic + " refused at N2C version " + greatestCommonVersion;
      handshake.send(refuseRefused(greatestCommonVersion, reason));
      return Result.refused(reason);
    }
    List<Integer> supported = new ArrayList<>();
    for (int v = MIN_VERSION; v <= MAX_VERSION; v++) {
      supported.add(v);
    }
    handshake.send(refuseVersionMismatch(supported));
    return Result.refused("no common N2C version with network magic " + networkMagic);
  }

  // ----- initiator (loopback tests) -----

  /** Propose {@code [MIN_VERSION, MAX_VERSION]} and read the response. */
  public static Result negotiate(MuxChannel handshake, long networkMagic) {
    handshake.send(proposeVersions(networkMagic, MIN_VERSION, MAX_VERSION));
    return handshake.receive(NodeToClientHandshake::decodeResponse);
  }

  // ----- decoders -----

  /**
   * One proposed version's data: {@code nodeToClientVersionData = [networkMagic, query]}, or the
   * reason it did not decode ({@link #malformed()}; the magic is then {@code -1}).
   */
  public record Offer(long networkMagic, boolean query, String decodeError) {
    public Offer(long networkMagic, boolean query) {
      this(networkMagic, query, null);
    }

    static Offer malformed(String decodeError) {
      return new Offer(-1, false, decodeError);
    }

    /** Whether this version's data did not decode. */
    public boolean malformed() {
      return decodeError != null;
    }
  }

  /**
   * Decode {@code MsgProposeVersions}: {@code version (flag stripped) => Offer}, as
   * ouroboros-network's {@code decodeVersions} ({@code Handshake/Codec.hs} at {@code a3d8017e7}): a
   * definite map; an unrecognised key is skipped with its value; the recognised keys must be
   * strictly ascending ("unordered version", which also refuses a repeat); a version's data is only
   * decoded when it is chosen, so a failure is kept in its {@link Offer} rather than failing the
   * proposal. cardano-cli and cardano-node write the table with {@code encodeVersions}, a definite
   * map in ascending order.
   */
  public static NavigableMap<Integer, Offer> decodeOffers(CborReader r) {
    long outerArity = r.readArrayHeader(); // [0, versionTable]
    if (outerArity != 2)
      throw new HandshakeException("MsgProposeVersions: expected outer arity 2, got " + outerArity);
    long tag = r.readUInt();
    if (tag != 0) {
      throw new HandshakeException("expected N2C MsgProposeVersions (0), got " + tag);
    }
    long n = r.readMapHeader();
    if (n < 0) {
      throw new HandshakeException("MsgProposeVersions: version table must be a definite map");
    }
    NavigableMap<Integer, Offer> versions = new TreeMap<>();
    int previous = -1;
    for (long i = 0; i < n; i++) {
      int version = knownVersion(r);
      if (version < 0) {
        r.skipValue(); // an unknown version's data is not ours to decode
        continue;
      }
      if (version <= previous) {
        throw new HandshakeException("codecHandshake.Propose: unordered version " + version);
      }
      previous = version;
      versions.put(version, decodeOffer(new CborReader(r.readRawItem())));
    }
    return versions;
  }

  /** Decode one version's data term; a failure is kept in the {@link Offer}, not thrown. */
  private static Offer decodeOffer(CborReader term) {
    try {
      long innerArity = term.readArrayHeader(); // [networkMagic, query]
      if (innerArity != 2) {
        throw new HandshakeException("versionData: expected arity 2, got " + innerArity);
      }
      long magic = term.readUInt();
      boolean query = term.readBool();
      return new Offer(magic, query);
    } catch (RuntimeException undecodable) {
      return Offer.malformed(
          undecodable.getMessage() == null
              ? undecodable.getClass().getSimpleName()
              : undecodable.getMessage());
    }
  }

  /**
   * Read one version-table key and return the N2C version it names, or -1 if it names none we know.
   * As in {@code nodeToClientVersionCodec}, a key counts only if it is an unsigned integer with bit
   * 15 set; the whole value is checked, so no key narrows onto a known version. Unknown keys are
   * skipped by {@code decodeVersions}, not rejected.
   */
  private static int knownVersion(CborReader r) {
    if (r.peekMajorType() != 0) {
      r.skipValue(); // not an unsigned integer: never a version number
      return -1;
    }
    long key = r.readUInt();
    if (key < 0 || (key & VERSION_FLAG) == 0) {
      return -1;
    }
    long version = key & ~(long) VERSION_FLAG;
    return version >= MIN_VERSION && version <= MAX_VERSION ? (int) version : -1;
  }

  /**
   * Decode {@code MsgAcceptVersion} / {@code MsgRefuse}. A {@code MsgQueryReply} (tag 3) is not a
   * session response and fails closed here — a querying client reads the version table off the wire
   * itself.
   */
  public static Result decodeResponse(CborReader r) {
    long arity = r.readArrayHeader();
    // N2C34-2: the tag is a 64-bit uint on the wire — bound it with an unsigned comparison before
    // narrowing, so a 2^32+k tag can never alias a known response tag.
    long tagRaw = r.readUInt();
    if (Long.compareUnsigned(tagRaw, 2L) > 0) {
      throw new CborException("unknown N2C handshake message tag " + tagRaw);
    }
    return switch ((int) tagRaw) {
      case 1 -> {
        if (arity != 3)
          throw new HandshakeException("MsgAcceptVersion: expected arity 3, got " + arity);
        // N2C34-2: the version is a 64-bit uint carrying bit 15 — require the flag set and no
        // bits above 0xFFFF before masking it off, so an unflagged N2N version or a high-bits
        // alias is never accepted as a valid N2C version.
        long versionRaw = r.readUInt();
        if ((versionRaw & ~0xFFFFL) != 0L || (versionRaw & VERSION_FLAG) == 0) {
          throw new CborException("N2C handshake version out of range: " + versionRaw);
        }
        int version = (int) (versionRaw & ~VERSION_FLAG);
        long innerArity = r.readArrayHeader(); // [networkMagic, query]
        if (innerArity != 2)
          throw new HandshakeException("versionData: expected arity 2, got " + innerArity);
        long magic = r.readUInt();
        r.readBool();
        yield Result.accepted(version, magic);
      }
      case 2 -> {
        if (arity != 2) throw new HandshakeException("MsgRefuse: expected arity 2, got " + arity);
        yield Result.refused("peer refused the handshake");
      }
      default -> throw new HandshakeException("unknown N2C handshake message tag " + tagRaw);
    };
  }
}
