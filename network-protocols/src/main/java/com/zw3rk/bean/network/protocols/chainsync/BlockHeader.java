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
package com.zw3rk.bean.network.protocols.chainsync;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.network.protocols.era.Era;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.Optional;

/**
 * A partial view of a block header, decoded from the era-tagged {@code ns8} header bytes carried in
 * ChainSync's RollForward. We extract what we need to follow and to fetch bodies (era index, block
 * number, slot, body size + hash) plus the Praos chain-selection tiebreak inputs (the issuer
 * identity, the certified VRF output, and the operational-cert counter — see {@code
 * consensus/SelectView}). Verified against conway.cddl {@code header_body}.
 *
 * <p>Non-Conway eras (e.g. Byron near origin) are recognised by their index but not parsed — M1
 * only follows the Conway tip.
 *
 * <p><b>Mutability warning:</b> the {@code byte[]} accessors ({@link #prevHash}, {@link
 * #issuerVkeyHash}, {@link #vrfOutput}, {@link #bodyHash}, {@link #rawHeader}) return the record's
 * internal reference, not a copy. Do not mutate the returned arrays.
 */
public record BlockHeader(
    int eraIndex,
    long blockNo,
    long slot,
    byte[] prevHash,
    byte[] issuerVkeyHash,
    byte[] vrfOutput,
    long bodySize,
    byte[] bodyHash,
    long opcertCounter,
    long protocolMajor,
    long protocolMinor,
    byte[] rawHeader) {

  public BlockHeader {
    prevHash = prevHash.clone();
    issuerVkeyHash = issuerVkeyHash.clone();
    vrfOutput = vrfOutput.clone();
    bodyHash = bodyHash.clone();
    rawHeader = rawHeader.clone();
  }

  /** Conway's index in the ns8 era union (see base.cddl); from the era registry. */
  public static final int CONWAY_ERA = Era.CONWAY.telescopeIndex();

  /**
   * Dijkstra's ns8 index. Its (Leios) Ranking-Block header carries a <b>Praos-shaped 10-field
   * header_body</b> positionally identical to Conway for the fields a follower needs — so it is
   * parsed with the same reader (a <em>mocked</em> Dijkstra header decode; the block body + Leios
   * extensions are not validated). Verified live against the Leios testnet (M9.1).
   */
  public static final int DIJKSTRA_ERA = Era.DIJKSTRA.telescopeIndex();

  /** An empty hash, used for the genesis successor's null prev_hash. */
  private static final byte[] EMPTY_HASH = new byte[0];

  public boolean isConway() {
    return eraIndex == CONWAY_ERA;
  }

  /** A Dijkstra (Leios) header — Praos-shaped, parsed with the same 10-field reader as Conway. */
  public boolean isDijkstra() {
    return eraIndex == DIJKSTRA_ERA;
  }

  /**
   * The field count of a Leios-extended Dijkstra {@code header_body} (cardano-ledger #5889 +
   * ouroboros-consensus #2102) — the 10 pre-Leios fields plus {@code leios_certified} and {@code
   * leios_announcement}. Mirrors {@code PraosHeader.HEADER_BODY_FIELDS_LEIOS} in the consensus
   * module (which network-protocols must not depend on).
   */
  private static final int LEIOS_HEADER_BODY_FIELDS = 12;

  /**
   * Whether this (parsed Praos) header carries the 12-field Dijkstra Leios {@code header_body}
   * extension — i.e. the upstream 10→12-field change is present on the wire (task #168 / LX2). Read
   * on demand from the verbatim {@link #rawHeader} (a cheap re-read of the two leading CBOR array
   * headers), so it needs no extra record field. An un-parsed era (Byron near origin, etc.) — whose
   * {@code rawHeader} is the era-tagged outer bytes, not a {@code [header_body, sig]} — is {@code
   * false}. Used by the auto-detector to track the format bean adopts into its canonical chain.
   */
  public boolean hasLeiosHeaderExtension() {
    if (!isParsed()) {
      return false;
    }
    CborReader h = new CborReader(MemorySegment.ofArray(rawHeader));
    h.readArrayHeader(); // [header_body, body_signature]
    return h.readArrayHeader() == LEIOS_HEADER_BODY_FIELDS;
  }

  /**
   * A header bean fully parses — Conway <em>or</em> Dijkstra (both carry the 10-field Praos
   * header_body). The follower must adopt every parsed block; skipping a Dijkstra header would
   * silently wedge a follower at the Conway→Dijkstra hard fork. Headers of un-parsed eras (Byron
   * near origin, etc.) yield only an era index and are skipped.
   */
  public boolean isParsed() {
    return eraIndex == CONWAY_ERA || eraIndex == DIJKSTRA_ERA;
  }

  /** The era of this header, if it is one the registry recognises (Conway, Dijkstra, …). */
  public Optional<Era> era() {
    return Era.forTelescopeIndex(eraIndex);
  }

  /**
   * Fail loudly if this is not a Conway header. {@link #decode} deliberately returns a non-Conway
   * header un-parsed (era index only) so the follower can recognise and <em>skip</em> it (we only
   * fully parse Conway); but the Conway-only fields/hash are meaningless then, so any code that
   * consumes them must assert Conway first (CLAUDE.md: assert Conway, fail loudly). The message
   * names the era when the registry knows it (e.g. Dijkstra) rather than printing a bare index.
   */
  public void requireConway() {
    if (!isConway()) {
      throw new IllegalStateException(
          "expected a Conway header but got "
              + era().map(Era::displayName).orElse("an unknown era")
              + " (ns8 era index "
              + eraIndex
              + ")");
    }
  }

  /**
   * Fail loudly if this header is not one bean fully parses (Conway <em>or</em> Dijkstra). Both
   * share the 10-field Praos {@code header_body}, so the block/slot/prev/issuer/vrf/opcert fields a
   * follower or fork-choice reads ({@link com.zw3rk.bean.consensus.SelectView}) are populated
   * for both; only a pre-Conway / unknown era leaves them sentinel. Use this — not {@link
   * #requireConway} — wherever those Praos fields are consumed on the Leios (Dijkstra) tip.
   */
  public void requireParsed() {
    if (!isParsed()) {
      throw new IllegalStateException(
          "expected a parsed (Conway/Dijkstra) header but got "
              + era().map(Era::displayName).orElse("an unknown era")
              + " (ns8 era index "
              + eraIndex
              + ")");
    }
  }

  /**
   * Decode from the {@code ns8} header bytes ({@code [eraIndex, #6.24(header)]}). Conway headers
   * are fully parsed; other eras yield only the era index.
   */
  public static BlockHeader decode(byte[] ns8HeaderBytes) {
    CborReader r = new CborReader(MemorySegment.ofArray(ns8HeaderBytes));
    if (r.peekMajorType() == 6) { // optional outer tag-24 wrapper (Serialised form)
      r = new CborReader(r.readCborInCbor());
    }
    r.readArrayHeader(); // [eraIndex, eraHeader]
    int era = (int) r.readUInt();
    // Conway and Dijkstra (Leios) both carry a Praos-shaped header_body, positionally identical for
    // the fields a follower reads (block/slot/prev/issuer/vrf/bodySize/bodyHash/opcert/protocol);
    // any Leios header extensions sit after field 9 and are ignored. Parse both; other/unknown eras
    // stay a sentinel (era index only) so the follower can recognise and skip them.
    if (era != CONWAY_ERA && era != DIJKSTRA_ERA) {
      return new BlockHeader(
          era,
          -1,
          -1,
          EMPTY_HASH,
          EMPTY_HASH,
          EMPTY_HASH,
          -1,
          EMPTY_HASH,
          -1,
          -1,
          -1,
          ns8HeaderBytes);
    }

    // ChainSync sends the era header as a bare array; the "Serialised" form used
    // on disk and in BlockFetch wraps it in tag-24. Handle both (verified live).
    CborReader h = (r.peekMajorType() == 6) ? new CborReader(r.readCborInCbor()) : r;
    return readPraosFields(h, era);
  }

  /**
   * Decode-tolerant variant of {@link #decode} (SENTRY-9): returns empty when the header CBOR is
   * <em>malformed</em> rather than throwing. An unparsed <em>era</em> is <b>not</b> malformed — it
   * decodes to the era sentinel and is returned present (the caller skips it via {@link #isParsed}).
   * A follow loop must call this and {@code continue} on empty, so a single garbage header does not
   * throw out of the loop and tear the connection down — mirroring the exhaustively tolerant tx path.
   */
  public static Optional<BlockHeader> tryDecode(byte[] ns8HeaderBytes) {
    try {
      return Optional.of(decode(ns8HeaderBytes));
    } catch (RuntimeException malformed) {
      // Truncated frame, non-array CBOR, a header_body that isn't the expected shape, etc. Swallow
      // and let the caller skip this header (it stays undecodable; central decodes raw bytes anyway).
      return Optional.empty();
    }
  }

  /**
   * Decode a raw Conway header — {@code [header_body, body_signature]} — as it appears inside a
   * fetched block (already era-resolved, not era-tagged).
   */
  public static BlockHeader decodeConway(byte[] conwayHeaderBytes) {
    return readPraosFields(new CborReader(MemorySegment.ofArray(conwayHeaderBytes)), CONWAY_ERA);
  }

  /**
   * Decode a raw Dijkstra header — {@code [header_body, body_signature]} — as it appears inside a
   * fetched Leios ranking block (already era-resolved, not era-tagged). The {@code header_body} is
   * the same 10-field Praos layout as Conway; only the era label differs.
   */
  public static BlockHeader decodeDijkstra(byte[] dijkstraHeaderBytes) {
    return readPraosFields(
        new CborReader(MemorySegment.ofArray(dijkstraHeaderBytes)), DIJKSTRA_ERA);
  }

  /**
   * The block's identity hash: Blake2b-256 of the Conway header CBOR. Equals the chain-sync Point
   * hash the relay uses to name this block (verified live in PreviewBlockHashIT), so it gives the
   * Point needed to BlockFetch this block.
   */
  public byte[] headerHash() {
    // The hash is over the parsed [header_body, body_signature] bytes; valid for any Praos-shaped
    // (parsed) header — Conway or Dijkstra. An unparsed era's rawHeader is the era-tagged outer
    // bytes, not a header to hash, so reject those.
    if (eraIndex != CONWAY_ERA && eraIndex != DIJKSTRA_ERA) {
      throw new IllegalStateException(
          "headerHash on an unparsed era "
              + era().map(Era::displayName).orElse("unknown")
              + " (ns8 index "
              + eraIndex
              + ")");
    }
    return Blake2b.hash256(rawHeader);
  }

  /**
   * The block producer's pool id — Blake2b-224 of the issuer cold verification key (header_body
   * field 3) of a Conway header. This is the key used to count the blocks a pool made in an epoch
   * ({@code nesBcur}/{@code nesBprev}) for the reward calculation, and the same id the stake-pool
   * distribution is keyed by. Reads only up to field 3.
   */
  public static byte[] issuerPoolId(byte[] conwayHeaderBytes) {
    CborReader h = new CborReader(MemorySegment.ofArray(conwayHeaderBytes));
    h.readArrayHeader(); // header = [header_body, body_signature]
    h.readArrayHeader(); // header_body
    h.readUInt(); // 0 block_number
    h.readUInt(); // 1 slot
    readPrevHash(h); // 2 prev_hash
    byte[] issuerVkey = h.readByteString().toArray(ValueLayout.JAVA_BYTE); // 3 issuer cold vkey
    return Blake2b.hash224(issuerVkey);
  }

  private static BlockHeader readPraosFields(CborReader source, int eraIndex) {
    // Capture the [header_body, body_signature] bytes verbatim so we can hash
    // them for the block identity, then decode the fields we need from a copy.
    byte[] headerBytes = source.readRawItem().toArray(ValueLayout.JAVA_BYTE);
    CborReader h = new CborReader(MemorySegment.ofArray(headerBytes));
    h.readArrayHeader(); // header = [header_body, body_signature]
    h.readArrayHeader(); // header_body (10 fields)
    long blockNo = h.readUInt(); // 0 block_number
    long slot = h.readUInt(); // 1 slot
    byte[] prevHash = readPrevHash(h); // 2 prev_hash ($hash32 / nil at the genesis successor)
    byte[] issuerVkey = h.readByteString().toArray(ValueLayout.JAVA_BYTE); // 3 issuer cold vkey
    byte[] issuerVkeyHash = Blake2b.hash224(issuerVkey); // the pool id / issuer identity
    h.skipValue(); // 4 vrf_vkey
    h.readArrayHeader(); // 5 vrf_cert = [output, proof]
    // The certified VRF output — element 0, the raw bytes (not the proof, not a hash). This is the
    // Praos chain-selection tiebreak value (lower is preferred); see consensus/SelectView.
    byte[] vrfOutput = h.readByteString().toArray(ValueLayout.JAVA_BYTE);
    h.skipValue(); // the VRF proof (element 1)
    long bodySize = h.readUInt(); // 6 block_body_size
    byte[] bodyHash = h.readByteString().toArray(ValueLayout.JAVA_BYTE); // 7 block_body_hash
    h.readArrayHeader(); // 8 operational_cert = [hot_vkey, counter, kes_period, sigma]
    h.skipValue(); // hot_vkey
    long opcertCounter = h.readUInt(); // the operational-cert counter (issueNo)
    h.skipValue(); // kes_period
    h.skipValue(); // sigma
    h.readArrayHeader(); // 9 protocol_version = [major, minor]
    long protocolMajor = h.readUInt();
    long protocolMinor = h.readUInt();
    return new BlockHeader(
        eraIndex,
        blockNo,
        slot,
        prevHash,
        issuerVkeyHash,
        vrfOutput,
        bodySize,
        bodyHash,
        opcertCounter,
        protocolMajor,
        protocolMinor,
        headerBytes);
  }

  /** prev_hash is a 32-byte hash, or null for the genesis successor (then an empty array). */
  private static byte[] readPrevHash(CborReader h) {
    if (h.peekMajorType() == 7) {
      h.readNull();
      return EMPTY_HASH;
    }
    return h.readByteString().toArray(ValueLayout.JAVA_BYTE);
  }
}
