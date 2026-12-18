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

import com.zw3rk.bean.cbor.CborException;
import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.StrictCborReader;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.network.protocols.era.DijkstraIntake;
import com.zw3rk.bean.network.protocols.era.Era;
import java.lang.foreign.MemorySegment;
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
 * <p>{@link #protocolMajor} is header field 10's first number. For a Dijkstra header read under the
 * rc-2026w41 rules ({@link PraosHeaderCodec.Rules#W41}) that field is {@code
 * BlockHeaderVersionInfo}: the highest major the producer can fork into, any {@code Word32}, not
 * the block's protocol version (cardano-ledger {@code 505fa722} {@code
 * libs/cardano-ledger-core/src/Cardano/Ledger/Block.hs:147-166}).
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
   * Whether this (parsed Praos) header carries the 12-field Dijkstra Leios {@code header_body}
   * extension — i.e. the upstream 10→12-field change is present on the wire (task #168 / LX2). Read
   * on demand from the verbatim {@link #rawHeader} (a cheap re-read of the two leading CBOR array
   * headers, {@link PraosHeaderCodec#hasLeiosExtension}), so it needs no extra record field. An
   * un-parsed era (Byron near origin, etc.) — whose {@code rawHeader} is the era-tagged outer
   * bytes, not a {@code [header_body, sig]} — is {@code false}. Used by the auto-detector to track
   * the format bean adopts into its canonical chain.
   */
  public boolean hasLeiosHeaderExtension() {
    return isParsed()
        && PraosHeaderCodec.hasLeiosExtension(new CborReader(MemorySegment.ofArray(rawHeader)));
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
   * consumes them must assert Conway first and fail loudly otherwise. The message names the era
   * when the registry knows it (e.g. Dijkstra) rather than printing a bare index.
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
   * share the 10-field Praos {@code header_body}, so the block/slot/prev/issuer/vrf/opcert fields
   * consumed by followers and fork choice are populated for both; only a pre-Conway / unknown era
   * leaves them sentinel. Use this — not {@link #requireConway} — wherever those Praos fields are
   * consumed on the Leios (Dijkstra) tip.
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
   * are fully parsed; other eras yield only the era index. A Dijkstra header is parsed too, in a
   * process that runs the Dijkstra era; without {@code --leios} it is refused by name ({@link
   * DijkstraIntake.Refused}, LF2), which a follower must treat as the end of that peer's exchange.
   */
  public static BlockHeader decode(byte[] ns8HeaderBytes) {
    CborReader outer = new CborReader(MemorySegment.ofArray(ns8HeaderBytes));
    CborReader r = outer;
    if (r.peekMajorType() == 6) { // optional outer tag-24 wrapper (Serialised form)
      r = new CborReader(r.readCborInCbor());
      if (outer.hasRemaining()) {
        throw new CborException("trailing bytes after outer tag-24 header wrapper");
      }
    }
    // [eraIndex, eraHeader]: upstream's decodeNS is `enforceSize "decodeNS" 2`, a definite pair.
    StrictCborReader sr = new StrictCborReader(r);
    sr.readArrayHeaderExact(2);
    // D-REFTYPE: upstream decodeNS reads the era with decodeWord8 (fails above 255). Checked
    // before narrowing, so 0x1_0000_0006 no longer dispatches as Conway; an unknown small era
    // still yields the skip sentinel.
    int era = sr.readSmallTag(255);
    // Conway and Dijkstra (Leios) both carry a Praos-shaped header_body, positionally identical for
    // the fields a follower reads (block/slot/prev/issuer/vrf/bodySize/bodyHash/opcert/protocol);
    // any Leios header extensions sit after field 9 and are ignored. Parse both; other/unknown eras
    // stay a sentinel (era index only) so the follower can recognise and skip them.
    if (era == DIJKSTRA_ERA) {
      // LF2 (gate G2): dispatched by the tag, then refused by name in a process that does not run
      // the Dijkstra era (--leios off) — never skipped as an unknown era.
      final CborReader at = r;
      DijkstraIntake.admit(
          DijkstraIntake.Intake.HEADER,
          Era.DIJKSTRA,
          () ->
              DijkstraIntake.blockOf(
                  at.peekMajorType() == 6 ? at.readCborInCbor() : at.readRawItem()));
    }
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
    BlockHeader decoded = readPraosFields(h, era);
    if (r.hasRemaining()) {
      throw new CborException("trailing bytes after ns8 header envelope");
    }
    return decoded;
  }

  /**
   * Decode-tolerant variant of {@link #decode} (HDR-9): returns empty when the header CBOR is
   * <em>malformed</em> rather than throwing. An unparsed <em>era</em> is <b>not</b> malformed — it
   * decodes to the era sentinel and is returned present (the caller skips it via {@link
   * #isParsed}). A follow loop must call this and {@code continue} on empty, so a single garbage
   * header does not throw out of the loop and tear the connection down — mirroring the exhaustively
   * tolerant tx path. A Dijkstra header refused by name (LF2, {@link DijkstraIntake.Refused}) is
   * not malformed: the refusal propagates.
   */
  public static Optional<BlockHeader> tryDecode(byte[] ns8HeaderBytes) {
    try {
      return Optional.of(decode(ns8HeaderBytes));
    } catch (DijkstraIntake.Refused refused) {
      throw refused;
    } catch (RuntimeException malformed) {
      // Truncated frame, non-array CBOR, a header_body that isn't the expected shape, etc. Swallow
      // and let the caller skip this header (it stays undecodable; central decodes raw bytes
      // anyway).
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
   * The block's identity hash: Blake2b-256 of the header CBOR. Equals the chain-sync Point hash the
   * relay uses to name this block (verified live in PreviewBlockHashIT), so it gives the Point
   * needed to BlockFetch this block.
   *
   * <p>Under {@link PraosHeaderCodec.Rules#W49} a Dijkstra header instead hashes as Blake2b-256
   * over the original {@code header_body} bytes followed by the raw KES signature (cardano-ledger
   * {@code 40ab7c15}, for the Leios header at protocol version 12+). The bytes are re-read here
   * with the full (non-summary) codec, which retains them verbatim; the summary read every other
   * path uses drops them.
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
    if (PqHeaderCodec.iogHeaders()) {
      // IOG-profile identity: the Haskell MemoBytes hash over HeaderRaw — Blake2b-256 of the
      // whole header CBOR, for either era arm (the IOG header is a 10-field Praos body; there
      // is no 12-field Leios form in the profile).
      return Blake2b.hash256(rawHeader);
    }
    if (isDijkstra() && PqHeaderCodec.pqHeaders()) {
      // PQ identity, mirroring gouroboros' DijkstraBlockHeader.Hash(): a 12-field header hashes
      // as body‖signature; a 10-field header retains the full-header Blake2b-256 identity. The
      // W49 classical re-read below refuses PQ-form bytes outright, so dispatch here first.
      PqHeaderCodec.Header pq =
          PqHeaderCodec.read(new CborReader(MemorySegment.ofArray(rawHeader)));
      return pq.twelveFields()
          ? PraosHeaderCodec.w49DijkstraHeaderHash(pq.bodyBytes(), pq.kesSignature())
          : Blake2b.hash256(rawHeader);
    }
    if (isDijkstra() && PraosHeaderCodec.rules() == PraosHeaderCodec.Rules.W49) {
      PraosHeaderCodec.Header full =
          PraosHeaderCodec.read(
              new CborReader(MemorySegment.ofArray(rawHeader)),
              DIJKSTRA_ERA,
              PraosHeaderCodec.Rules.W49);
      return PraosHeaderCodec.w49DijkstraHeaderHash(full.bodyBytes(), full.kesSignature());
    }
    return Blake2b.hash256(rawHeader);
  }

  /**
   * The block producer's pool id of a raw Praos header, read through {@link PraosHeaderCodec}, the
   * one typed header reader, so it takes every header form the ChainSync and BlockFetch paths take
   * (including the Leios outer form {@code 9f ff body sig}). It is Blake2b-224 of the issuer cold
   * verification key (header_body field 3). The era is not known here: the Conway reader is tried
   * first, then the Dijkstra one. A caller that holds a decoded {@code BlockView} or {@link
   * BlockHeader} reads {@link #issuerVkeyHash} instead.
   */
  public static byte[] issuerPoolId(byte[] headerBytes) {
    try {
      return decodeConway(headerBytes).issuerVkeyHash();
    } catch (RuntimeException conwayRefused) {
      try {
        return decodeDijkstra(headerBytes).issuerVkeyHash();
      } catch (RuntimeException dijkstraRefused) {
        conwayRefused.addSuppressed(dijkstraRefused);
        throw conwayRefused;
      }
    }
  }

  /**
   * Decode a Praos {@code [header_body, body_signature]} through {@link PraosHeaderCodec}, the one
   * typed header reader: every field is typed and checked as the Haskell decoder checks it (chunked
   * byte strings below decoder version 12, field sizes, {@code Word32} bounds, the protocol major
   * bound, record arities). Review findings D-HDRARITY and CBD header-decoder-skips-fields.
   */
  private static BlockHeader readPraosFields(CborReader source, int eraIndex) {
    // On a PQ network every header carries CIP-0206 variable-length objects, which the classical
    // fixed-size reader refuses (first at the rc-2026w41 field-count check, then at the
    // fixed-size vkey/proof/signature reads). Dispatch to the PQ reader when the boot armed it —
    // the gate is armed only from an enabled pqCrypto genesis, whose headers are all PQ-form, so
    // there is no classical fallback to preserve (and CborReader has no rewind with which to
    // speculatively try one reader then the other on the same cursor).
    if (PqHeaderCodec.iogHeaders()) {
      IogPqHeaderCodec.Header pq = IogPqHeaderCodec.read(source);
      if (source.hasRemaining()) {
        throw new CborException("trailing bytes after block header");
      }
      return of(pq, eraIndex);
    }
    if (PqHeaderCodec.pqHeaders()) {
      PqHeaderCodec.Header pq = PqHeaderCodec.read(source);
      if (source.hasRemaining()) {
        throw new CborException("trailing bytes after block header");
      }
      return of(pq, eraIndex);
    }
    PraosHeaderCodec.Header header = PraosHeaderCodec.readForSummary(source, eraIndex);
    if (source.hasRemaining()) {
      throw new CborException("trailing bytes after block header");
    }
    return of(header, eraIndex);
  }

  /**
   * The header record for a PQ header read through {@link PqHeaderCodec}: the same summary fields
   * the classical summary carries, with the issuer identity as the pool key hash {@link
   * PqHeaderCodec.Header#poolKeyHash()} (the carried 28-byte hash in the reuse form, Blake2b-224 of
   * the cold key object in the classic form).
   */
  /**
   * The header record for an IOG-profile header read through {@link IogPqHeaderCodec}: the same
   * summary fields the classical summary carries, with the issuer identity as the carried 28-byte
   * issuer hash.
   */
  public static BlockHeader of(IogPqHeaderCodec.Header h, int eraIndex) {
    return new BlockHeader(
        eraIndex,
        h.blockNo(),
        h.slot(),
        h.prevHash(),
        h.poolKeyHash(),
        h.vrfOutput(),
        h.bodySize(),
        h.bodyHash(),
        h.counter(),
        h.protocolMajor(),
        h.protocolMinor(),
        h.headerBytes());
  }

  public static BlockHeader of(PqHeaderCodec.Header h, int eraIndex) {
    return new BlockHeader(
        eraIndex,
        h.blockNo(),
        h.slot(),
        h.prevHash(),
        h.poolKeyHash(),
        h.vrfOutput(),
        h.bodySize(),
        h.bodyHash(),
        h.counter(),
        h.protocolMajor(),
        h.protocolMinor(),
        h.headerBytes());
  }

  /**
   * The header record for an already-read typed header, so a caller that reads the header off a
   * larger reader (a block) parses the bytes once and keeps the cursor after the header.
   */
  public static BlockHeader of(PraosHeaderCodec.Header h, int eraIndex) {
    return new BlockHeader(
        eraIndex,
        h.blockNo(),
        h.slot(),
        h.prevHash(),
        Blake2b.hash224(h.issuerVkey()), // the pool id / issuer identity
        // The certified VRF output — the raw bytes (not the proof, not a hash): the Praos
        // chain-selection tiebreak value (lower is preferred); see consensus/SelectView.
        h.vrfOutput(),
        h.bodySize(),
        h.bodyHash(),
        h.counter(), // the operational-cert counter (issueNo)
        h.protocolMajor(),
        h.protocolMinor(),
        h.headerBytes());
  }
}
