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
package com.zw3rk.bean.network.protocols.blockfetch;

import com.zw3rk.bean.cbor.CborException;
import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.cbor.StrictCborReader;
import com.zw3rk.bean.cbor.TxPartGrammar;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.network.protocols.chainsync.PqHeaderCodec;
import com.zw3rk.bean.network.protocols.chainsync.PraosHeaderCodec;
import com.zw3rk.bean.network.protocols.era.DijkstraIntake;
import com.zw3rk.bean.network.protocols.era.Era;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * A view of a fetched block: its era, decoded header, and the raw bytes of the header and the four
 * body segments. From these we can (a) recompute the header hash — which is the block's identity,
 * matching the chain-sync Point hash — and (b) recompute the {@code block_body_hash} the header
 * commits to. Both are verified against a live relay in PreviewBlockHashIT.
 *
 * <p>Conway block = {@code [header, transaction_bodies, transaction_witness_sets,
 * auxiliary_data_set, invalid_transactions]}; era index here is the {@code cardanoBlock} union arm
 * (conway = 7, vs the header ns8's 6).
 */
public record BlockView(
    int eraIndex, BlockHeader header, byte[] headerCbor, List<byte[]> bodySegments, byte[] raw) {

  public BlockView {
    headerCbor = headerCbor.clone();
    bodySegments = copySegments(bodySegments);
    raw = raw.clone();
  }

  private static List<byte[]> copySegments(List<byte[]> segments) {
    if (segments instanceof DecodedSegments) {
      return List.copyOf(segments);
    }
    return segments.stream().map(byte[]::clone).toList();
  }

  private static final class DecodedSegments extends ArrayList<byte[]> {
    DecodedSegments(int capacity) {
      super(capacity);
    }
  }

  /** Conway's arm in the cardanoBlock union (block-fetch/block.cddl); from the era registry. */
  public static final int CONWAY_BLOCK = Era.CONWAY.blockArm();

  /** Dijkstra's (Leios) arm in the cardanoBlock union; from the era registry. */
  public static final int DIJKSTRA_BLOCK = Era.DIJKSTRA.blockArm();

  /** The decoder version a Conway block is decoded at ({@code eraProtVerLow @ConwayEra}). */
  private static final int CONWAY_DECODER_VERSION = 9;

  public boolean isConway() {
    return eraIndex == CONWAY_BLOCK;
  }

  /** A Dijkstra (Leios) ranking block — a Praos header + four Conway + two Leios body segments. */
  public boolean isDijkstra() {
    return eraIndex == DIJKSTRA_BLOCK;
  }

  /**
   * A Dijkstra block whose body is the <b>CIP-176 non-segregated</b> {@code block_body} — a
   * <em>single</em> element after the header ({@code [header, block_body]}), where {@code
   * block_body = [invalid_transactions/nil, [*transaction], leios_certificate/nil,
   * peras_certificate/nil]}. This is the shape the respun magic-164 net forges after the
   * Conway→Dijkstra fork.
   *
   * <p>Distinguished from the legacy segregated Leios ranking block ({@code [header, seg₀ … seg₅]},
   * six segwit segments) purely by the element count: a segregated block always has ≥3 parallel
   * segments, a non-segregated body is exactly one. The two commit their {@code block_body_hash}
   * differently — {@code Blake2b256(block_body with a definite-length transactions array)} (see
   * {@link DijkstraNonSegregatedBody}) vs the merkle {@code Blake2b256(‖ Blake2b256(segᵢ))} — so
   * {@link #computedBodyHash()} must branch on this (task #184, LF-5).
   */
  public boolean isNonSegregatedDijkstra() {
    return isDijkstra() && bodySegments.size() == 1;
  }

  /**
   * A block whose Praos header and segwit body segments bean parses — Conway <em>or</em> Dijkstra.
   * Both carry the 10-field Praos header layout and the four Conway body segments (Dijkstra appends
   * two Leios {@code StrictMaybe} segments: the announced EB and its certificate). Eras bean does
   * not yet parse are returned by {@link #decode} as an un-parsed sentinel (null header). The
   * follower must adopt every parsed block — skipping Dijkstra here would silently wedge a follower
   * at the Conway→Dijkstra hard fork.
   */
  public boolean isParsed() {
    return isConway() || isDijkstra();
  }

  /** The era of this block, if it is one the registry recognises (Conway, Dijkstra, …). */
  public Optional<Era> era() {
    return Era.forBlockArm(eraIndex);
  }

  /**
   * Fail loudly if this is not a parsed era (neither Conway nor Dijkstra). {@link #decode} returns
   * an un-parsed era as a sentinel (era index only, empty header/segments) so a follower can
   * recognise and skip it; the header/body hashes below are meaningless then, so they assert a
   * parsed era first: assert the era and fail loudly rather than reading meaningless fields. The
   * message names the era when the registry knows it.
   */
  public void requireParsed() {
    if (!isParsed()) {
      throw new IllegalStateException(
          "expected a parsed (Conway or Dijkstra) block but got "
              + era().map(Era::displayName).orElse("an unknown era")
              + " (cardanoBlock arm "
              + eraIndex
              + ")");
    }
  }

  /**
   * Strip the single CBOR-in-CBOR (tag 24) wrapper that the BlockFetch {@code MsgBlock} carries
   * around the block bytes, returning the <b>bare</b> {@code cardanoBlock} union arm ({@code [7,
   * conway_block]} / {@code [8, dijkstra_block]}).
   *
   * <p>This is the form the chain store must keep as a block's body so re-serving it adds exactly
   * one tag-24 again — matching what the forge path stores. Storing the fetched bytes verbatim
   * (which still carry BlockFetch's tag-24) instead double-wraps the block on re-serve, and a
   * downstream fetcher that unwraps once is left looking at the inner {@code #6.24(...)} (a CBOR
   * tag, major type 6) where it expects the {@code cardanoBlock} array (major type 4) — the
   * asymmetric "expected major type 4 but found major type 6" desync on a relay's re-served
   * (followed) block (task #89). Idempotent: bytes that are already a bare {@code cardanoBlock}
   * array (major type 4) are returned unchanged, so it is safe on either form.
   */
  public static byte[] unwrapFetchedBlock(byte[] fetchedBlockBytes) {
    CborReader r = new CborReader(MemorySegment.ofArray(fetchedBlockBytes));
    if (r.peekMajorType() == 6) { // BlockFetch's #6.24(...) wrapper around the cardanoBlock arm
      return r.readCborInCbor().toArray(ValueLayout.JAVA_BYTE);
    }
    return fetchedBlockBytes; // already bare (forge path / already-unwrapped) — leave as is
  }

  /**
   * Re-frame a bare block's non-segregated Dijkstra body's {@code transactions} array to the
   * framing its header <em>committed</em>, so a forwarded/stored body always hashes to its header —
   * ACCEPT-EITHER aware (the live magic-164 chain is mixed-convention):
   *
   * <ul>
   *   <li>an <b>indefinite-committed</b> body whose verbatim bytes already match (block 66035's
   *       class) is preserved <b>verbatim</b> — bean must NOT rewrite it to definite, which would
   *       break the very block it just accepted;
   *   <li>a <b>definite-committed</b> body a still-buggy producer/relay reframed indefinite on the
   *       wire (block 67555's class) is healed back to <b>definite</b>, so bean stops propagating a
   *       one-byte-short body that no longer hashes to the header.
   * </ul>
   *
   * <p>Apply on the BlockFetch-serve egress. The header (and thus the block's identity / {@code
   * headerHash}) is unchanged; only the body's tx-array framing is normalised, and only when the
   * received framing does not already match the committed hash. A <b>no-op</b> (returns the input
   * array unchanged, allocating nothing) for Conway, a segregated Dijkstra ranking block, an
   * unparsed era, an undecodable input, or a body already in the committed framing (bean's own
   * forges, indefinite-committed blocks, ≤23-tx bodies). See {@link
   * DijkstraNonSegregatedBody#bodyMatchingCommitment} (mirrors nfrisby's {@code LeiosWibble}).
   */
  public static byte[] canonicalBareBlock(byte[] bareBlock) {
    Objects.requireNonNull(bareBlock, "bareBlock");
    // Fast path: a definite 2-element legacy segregated Dijkstra ranking block (arm 8, a
    // header plus LEGACY_DIJKSTRA_SEGMENTS body parts) is never a non-segregated body, so decode
    // would return it untouched — skip the parse when the Dijkstra era runs.
    if (bareBlock.length >= 3
        && (bareBlock[0] & 0xFF) == 0x82
        && (bareBlock[1] & 0xFF) == DIJKSTRA_BLOCK
        && (bareBlock[2] & 0xFF) == (0x80 | (LEGACY_DIJKSTRA_SEGMENTS + 1))
        && Era.dijkstraEnabled()) {
      return bareBlock;
    }
    // Fast path: a definite 2-element array (0x82) with a minimal (< 24) non-Dijkstra era tag is
    // never a non-segregated Dijkstra body, so decode would return it untouched — skip the parse.
    // Dijkstra (arm 8), tag-24-wrapped, indefinite, or non-minimal era encodings take the decode
    // path unchanged.
    if (bareBlock.length >= 2
        && (bareBlock[0] & 0xFF) == 0x82
        && (bareBlock[1] & 0xFF) < 0x18
        && (bareBlock[1] & 0xFF) != DIJKSTRA_BLOCK) {
      return bareBlock;
    }
    final NonSegregatedDijkstraSlice slice;
    try {
      slice = decodeNonSegregatedDijkstra(bareBlock);
    } catch (RuntimeException malformed) {
      return bareBlock; // undecodable — leave untouched (fail closed)
    }
    if (slice == null) {
      return bareBlock; // Conway / segregated / unparsed — the tx-array reshaping does not apply
    }
    byte[] canonicalBody =
        DijkstraNonSegregatedBody.bodyMatchingCommitment(slice.body(), slice.bodyHash());
    if (canonicalBody == slice.body()) {
      return bareBlock; // already the committed framing (or unreconcilable) — no re-encode, no
      // alloc
    }
    byte[] headerCbor = slice.headerCbor();
    CborWriter w = new CborWriter(headerCbor.length + canonicalBody.length + 16);
    w.writeArrayHeader(2);
    w.writeUInt(slice.eraIndex());
    w.writeArrayHeader(2);
    w.writeEncoded(headerCbor);
    w.writeEncoded(canonicalBody);
    return w.toByteArray();
  }

  private record NonSegregatedDijkstraSlice(
      int eraIndex, byte[] headerCbor, byte[] bodyHash, byte[] body) {}

  /**
   * The header and single body of a non-segregated Dijkstra block without building the owning
   * {@link BlockView}: the same CBOR framing, header, single-body-segment, break and trailing-byte
   * checks {@link #decode} applies (including the LF2 Dijkstra-era admission gate), so {@link
   * #canonicalBareBlock} heals exactly the blocks the full decode would route to the commitment
   * check.
   */
  private static NonSegregatedDijkstraSlice decodeNonSegregatedDijkstra(byte[] bareBlock)
      throws CborException {
    CborReader r = new CborReader(MemorySegment.ofArray(bareBlock));
    if (r.peekMajorType() == 6) {
      r = new CborReader(r.readCborInCbor());
    }
    long outerLen = r.readArrayHeader();
    if (outerLen != 2) {
      throw new CborException("BlockView: outer block must be 2-element array, got " + outerLen);
    }
    int eraIndex = new StrictCborReader(r).readSmallTag(255);
    if (eraIndex != DIJKSTRA_BLOCK) {
      return null;
    }
    final CborReader at = r;
    DijkstraIntake.admit(
        DijkstraIntake.Intake.BLOCK,
        Era.DIJKSTRA,
        () -> {
          at.readArrayHeader();
          return DijkstraIntake.blockOf(at.readRawItem());
        });
    long blockLen = r.readArrayHeader();
    if (blockLen >= 0 && blockLen != 2) {
      return null;
    }
    byte[] sliceHeaderBytes;
    byte[] sliceBodyHash;
    if (PqHeaderCodec.iogHeaders()) {
      com.zw3rk.bean.network.protocols.chainsync.IogPqHeaderCodec.Header pq =
          com.zw3rk.bean.network.protocols.chainsync.IogPqHeaderCodec.read(r);
      sliceHeaderBytes = pq.headerBytes();
      sliceBodyHash = pq.bodyHash();
    } else if (PqHeaderCodec.pqHeaders()) {
      PqHeaderCodec.Header pq = PqHeaderCodec.read(r);
      sliceHeaderBytes = pq.headerBytes();
      sliceBodyHash = pq.bodyHash();
    } else {
      PraosHeaderCodec.Header typedHeader =
          PraosHeaderCodec.readForSummary(r, BlockHeader.DIJKSTRA_ERA);
      sliceHeaderBytes = typedHeader.headerBytes();
      sliceBodyHash = typedHeader.bodyHash();
    }
    long bodyStart = r.position();
    r.skipValue();
    byte[] body = r.copyBytes(bodyStart, r.position());
    if (blockLen < 0 && !r.tryReadBreak()) {
      throw new CborException("BlockView: missing break after indefinite-length block");
    }
    if (outerLen < 0 && !r.tryReadBreak()) {
      throw new CborException("BlockView: missing break after indefinite-length outer wrapper");
    }
    if (r.hasRemaining()) {
      throw new CborException("BlockView: trailing bytes after outer block");
    }
    return new NonSegregatedDijkstraSlice(eraIndex, sliceHeaderBytes, sliceBodyHash, body);
  }

  /** Body segments of a Conway block; the block record has this many plus the header. */
  private static final int CONWAY_SEGMENTS = 4;

  /** Body segments of bean's legacy segregated Dijkstra ranking block (four Conway + two Leios). */
  private static final int LEGACY_DIJKSTRA_SEGMENTS = 6;

  private static void requireArity(boolean ok, long elements, String what) {
    if (!ok) {
      throw new CborException(what + ": unexpected array length " + elements);
    }
  }

  /**
   * Decode the era, header, and raw body segments from era-tagged block bytes. A Dijkstra block
   * (arm 8) in a process that does not run the Dijkstra era ({@code --leios} off) is refused by
   * name ({@link DijkstraIntake.Refused}, LF2).
   */
  public static BlockView decode(byte[] blockBytes) {
    return decode(blockBytes, true);
  }

  /**
   * Decode and validate the block header and body framing exactly as {@link #decode(byte[])} does,
   * without allocating copies of each body segment. Used by telemetry-only paths that inspect only
   * the block's header and point.
   */
  public static BlockView decodeHeaderOnly(byte[] blockBytes) {
    return decode(blockBytes, false);
  }

  private static BlockView decode(byte[] blockBytes, boolean copyBodySegments) {
    CborReader r = new CborReader(MemorySegment.ofArray(blockBytes));
    if (r.peekMajorType() == 6) { // optional tag-24 wrapper (Serialised form)
      r = new CborReader(r.readCborInCbor());
    }
    // cardanoBlock = [eraIdx, eraBlock]: the consensus HFC decodeNS reads exactly a definite pair
    // (ouroboros-consensus 0ce94ef215, HardFork/Combinator/AcrossEras.hs:145-146: enforceSize
    // "decodeNS" 2, which is decodeListLen then matchSize, cardano-binary FromCBOR.hs:174-185; the
    // Leios fork 6dc84b8fea, Serialisation/Common.hs:418-419, alike; the rule is in neither ledger
    // tree), so any other framing is refused here rather than ignored.
    long pair = r.readArrayHeader();
    requireArity(pair == 2, pair, "era wrapper");
    // D-REFTYPE: upstream decodeNS reads the era with decodeWord8 (fails above 255). Checked
    // before narrowing, so 0x1_0000_0006 no longer dispatches as Conway; an unknown small era
    // still yields the skip sentinel.
    int era = new StrictCborReader(r).readSmallTag(255);
    if (era != CONWAY_BLOCK && era != DIJKSTRA_BLOCK) {
      // A recognised-but-not-yet-parsed era (Byron..Babbage backward, or a future arm) or an
      // unknown one: header is null, empty headerCbor, no body segments — a follower can identify
      // and skip it. Conway and Dijkstra (Leios) are the eras we parse; both carry a Praos-shaped
      // header and segregated-witness body segments.
      return new BlockView(era, null, new byte[0], List.of(), blockBytes);
    }
    if (era == DIJKSTRA_BLOCK) {
      // LF2 (gate G2): dispatched by the tag, then refused by name in a process that does not run
      // the Dijkstra era (--leios off), before any of its body is read — never skipped as an
      // unknown era. The log line names the block by its header hash.
      final CborReader at = r;
      DijkstraIntake.admit(
          DijkstraIntake.Intake.BLOCK,
          Era.DIJKSTRA,
          () -> {
            at.readArrayHeader();
            return DijkstraIntake.blockOf(at.readRawItem());
          });
    }
    long elements = r.readArrayHeader(); // [header, ...body segments]; -1 when indefinite
    // The header is read through the typed codec on the block reader itself, not sliced by a
    // structural skip first: the codec ends the header where the node's decoder does, including the
    // consensus form `9f ff body sig` that a skip would cut after two bytes.
    int headerEra = era == CONWAY_BLOCK ? BlockHeader.CONWAY_ERA : BlockHeader.DIJKSTRA_ERA;
    // The summary read: BlockView keeps the header bytes and the parsed fields, never the
    // bodyBytes/announcementRaw copies. On a PQ network the header is PQ-form and the classical
    // fixed-size reader refuses it, so dispatch on the same boot-armed gate BlockHeader uses.
    BlockHeader header;
    byte[] headerCbor;
    if (PqHeaderCodec.iogHeaders()) {
      com.zw3rk.bean.network.protocols.chainsync.IogPqHeaderCodec.Header pq =
          com.zw3rk.bean.network.protocols.chainsync.IogPqHeaderCodec.read(r);
      headerCbor = pq.headerBytes();
      header = BlockHeader.of(pq, headerEra);
    } else if (PqHeaderCodec.pqHeaders()) {
      PqHeaderCodec.Header pq = PqHeaderCodec.read(r);
      headerCbor = pq.headerBytes();
      header = BlockHeader.of(pq, headerEra);
    } else {
      PraosHeaderCodec.Header typedHeader = PraosHeaderCodec.readForSummary(r, headerEra);
      headerCbor = typedHeader.headerBytes();
      header = BlockHeader.of(typedHeader, headerEra);
    }
    // WS75 (D-ENV-RECD-QUIRK): a segregated segment ends where the node's decoder ends it, which is
    // not where a structural skip does once a transaction part holds a record framed header-first
    // (`9f ff f1 … fk`, accepted below decoder version 12 — TxPartGrammar). The node decodes a
    // block
    // at its era's eraProtVerLow (Core/Era.hs:259-260): Conway 9, Dijkstra 12. A CIP-176
    // non-segregated body (one element) is a single Dijkstra item, read whole.
    int decoderVersion =
        era == CONWAY_BLOCK ? CONWAY_DECODER_VERSION : TxPartGrammar.RECORD_FIELDS_INSIDE_VERSION;
    // The record arity is the era's, never the walk's: upstream decodeRecordNamed reads exactly
    // the record's items and, for an indefinite array, then REQUIRES the break (cardano-ledger
    // a8202cd7f3 Binary/Decoding/Decoder.hs:690-699: definite -> matchSize, indefinite ->
    // decodeBreakOr else "Excess terms in array"; Conway BlockBody.hs:47-55 const 5, Dijkstra
    // Block.hs:34-42 const 2, at the Leios pin d93c6546 and at a8202cd7f3 alike). So an indefinite
    // block reads exactly its items then the break, and a
    // definite one must have an arity the era knows: a short view can never be built.
    boolean indefinite = elements < 0;
    int segmentCount;
    boolean segregated;
    if (era == CONWAY_BLOCK) {
      segmentCount = CONWAY_SEGMENTS;
      segregated = true;
      requireArity(indefinite || elements == CONWAY_SEGMENTS + 1, elements, "Conway block");
    } else if (indefinite || elements == 2) {
      segmentCount = 1; // CIP-176 block_body, read whole
      segregated = false;
    } else {
      // The Leios pin takes exactly 2 (Dijkstra/Block.hs:39 const 2). The only other definite form
      // is bean's own legacy segregated record (DijkstraBlock.encode: four Conway segments plus the
      // announced EB and certificate), kept for the blocks bean's legacy forge wrote.
      requireArity(elements == LEGACY_DIJKSTRA_SEGMENTS + 1, elements, "Dijkstra block");
      segmentCount = (int) elements - 1;
      segregated = true;
    }
    List<byte[]> segments = copyBodySegments ? new DecodedSegments(segmentCount) : List.of();
    for (int i = 0; i < segmentCount; i++) {
      long start = r.position();
      if (segregated) {
        TxPartGrammar.skipBodySegment(r, i, decoderVersion);
      } else {
        r.skipValue();
      }
      if (copyBodySegments) {
        segments.add(r.copyBytes(start, r.position()));
      }
    }
    if (indefinite && !r.tryReadBreak()) {
      throw new CborException("block: excess terms in indefinite-length array");
    }
    // Conway and Dijkstra share the 10-field Praos header layout; only the era label differs. The
    // extra Dijkstra body segments (announced_eb, certificate) are kept verbatim so
    // computedBodyHash
    // — Blake2b256(‖ Blake2b256(segᵢ)) over ALL segments — matches the header's committed hash.
    if (r.hasRemaining()) {
      // A block is read whole wherever the node reads one, so bytes after it are an error on every
      // path: the block-fetch client (SerialiseNodeToNode.hs:123 unwrapCBORinCBOR, and
      // ouroboros-network 2fb69829a1, api/lib/Ouroboros/Network/Block.hs:477-483 fromSerialised:
      // "trailing bytes in CBOR-in-CBOR") and the store readers
      // (Storage/ImmutableDB/Impl/Iterator.hs:741-754 and Storage/VolatileDB/Impl.hs:341-354:
      // TrailingDataError). Callers hand this method exactly one block: a fetched tag-24 payload,
      // a stored body (bean's stores frame it by length), a chunk slice cut at the block's end, or
      // a forged block.
      throw new CborException("block: trailing bytes after the era-tagged block");
    }
    return new BlockView(era, header, headerCbor, segments, blockBytes);
  }

  /**
   * The era block alone, {@code [header, segment…]}: a definite array over the <b>retained</b>
   * header and body segments, without the {@code cardanoBlock} era wrapper and without BlockFetch's
   * tag 24. The header and every segment are memoised or pre-encoded upstream ({@code Praos/
   * BlockHeader.hs:141}; {@code Alonzo/BlockBody/Internal.hs:82-89, 136-139} {@code
   * encodePreEncoded}, cardano-ledger {@code a8202cd7f3}), so they are spliced verbatim and only
   * the outer header is written fresh. Never a hash input and never on the forwarding path: the
   * block id and the body hash stay on {@link #headerCbor} and {@link #bodySegments}; BlockFetch
   * serves {@link #raw}.
   */
  public byte[] blockBytes() {
    requireParsed();
    CborWriter w = new CborWriter(headerCbor.length + 64);
    w.writeArrayHeader(1L + bodySegments.size()).writeEncoded(headerCbor);
    for (byte[] segment : bodySegments) {
      w.writeEncoded(segment);
    }
    return w.toByteArray();
  }

  /**
   * The block's identity: Blake2b-256 of the header CBOR — under {@link
   * com.zw3rk.bean.network.protocols.chainsync.PraosHeaderCodec.Rules#W49} the body-and-signature
   * hash for a Dijkstra header (see {@link
   * com.zw3rk.bean.network.protocols.chainsync.BlockHeader#headerHash}). Equals the chain-sync
   * Point hash the relay uses to name this block.
   */
  public byte[] headerHash() {
    requireParsed(); // an un-parsed era has empty headerCbor — refuse to hash nothing
    return header.headerHash();
  }

  /**
   * ACCEPT-EITHER body-hash verify against a header's committed {@code block_body_hash} — the
   * DEFAULT verify for a fetched block. For a CIP-176 <b>non-segregated</b> Dijkstra body this
   * routes through {@link DijkstraNonSegregatedBody#bodyHashMatches}: the committed hash is valid
   * iff it equals {@code Blake2b256} of EITHER the verbatim received body OR the definite-rewritten
   * body (the live magic-164 chain is mixed-convention — bean forges definite-committed blocks, the
   * Haskell node indefinite-committed ones). For Conway / legacy segregated Leios ranking blocks it
   * is the exact merkle-of-segments equality ({@link #computedBodyHash()}), unchanged.
   *
   * <p>The block-fetch verifier, the follow path, the observer capture flag, and the indexer all
   * route their body-hash check through this one method, so bean accepts a block iff its body
   * hashes to the header under either framing — and never over-accepts a body carrying different
   * transactions (that matches neither framing). Mirrors ouroboros-consensus {@code 93a137b61}
   * (nfrisby's {@code LeiosWibble}).
   */
  public boolean bodyHashMatches(byte[] committedHash) {
    requireParsed(); // an un-parsed era has no body segments — refuse to fabricate a verdict
    if (isNonSegregatedDijkstra()) {
      return DijkstraNonSegregatedBody.bodyHashMatches(bodySegments.get(0), committedHash);
    }
    return Arrays.equals(computedBodyHash(), committedHash);
  }

  /**
   * Recompute the {@code block_body_hash} the header commits to.
   *
   * <ul>
   *   <li><b>Non-segregated Dijkstra (CIP-176):</b> the {@code block_body}'s {@code transactions}
   *       array is re-framed to {@link DijkstraNonSegregatedBody#FRAMING} (default definite) and
   *       hashed — the same {@link DijkstraNonSegregatedBody} routine the forge commits through, so
   *       produce and verify cannot diverge. This <b>tolerates</b> a wire body whose tx array a
   *       still-buggy producer/relay emitted indefinite (one byte short): re-framing to the
   *       committed convention lets bean accept the live block-67555 / 330-tx block instead of
   *       stranding. The convention is a documented switch, not a silent canonicalisation — see
   *       {@link DijkstraNonSegregatedBody} and {@code
   *       lode/research/dijkstra/nonsegregated-bodyhash.md}. See {@link
   *       #isNonSegregatedDijkstra()}.
   *   <li><b>Alonzo→Conway and the legacy segregated Leios ranking block:</b> {@code Blake2b256(‖
   *       Blake2b256(segmentᵢ))} — each parallel segwit segment (tx_bodies, tx_witness_sets,
   *       auxiliary_data_set, invalid_transactions, …) hashed, concatenated, hashed again.
   * </ul>
   *
   * Must equal the header's declared body hash; the block-fetch verifier rejects a block whose body
   * does not hash to what its header committed.
   */
  public byte[] computedBodyHash() {
    requireParsed(); // an un-parsed era has no body segments — refuse to fabricate a body hash
    if (isNonSegregatedDijkstra()) {
      // Route through the ONE shared serializer the forge commits through
      // (DijkstraNonSegregatedBody,
      // FRAMING switch, default definite) so produce and verify can never diverge, and so bean
      // tolerates an indefinite-framed wire body from a still-buggy producer/relay — NOT the
      // merkle-of-segments below (which would double-hash a one-element body). Task #184/#199,
      // LF-5.
      return DijkstraNonSegregatedBody.bodyHash(bodySegments.get(0));
    }
    byte[] concat = new byte[bodySegments.size() * 32];
    int offset = 0;
    for (byte[] segment : bodySegments) {
      byte[] segHash = Blake2b.hash256(segment);
      System.arraycopy(segHash, 0, concat, offset, 32);
      offset += 32;
    }
    return Blake2b.hash256(concat);
  }

  /**
   * D-BSIZE: the actual body size upstream's BBODY compares with the header's declared {@code
   * block_body_size} ({@code WrongBlockBodySizeBBODY}): the length of the body bytes the header's
   * {@code block_body_hash} commits to.
   *
   * <ul>
   *   <li><b>Segregated</b> (Alonzo→Conway, legacy segregated Leios RB): the summed verbatim
   *       segments — upstream's {@code encCBORGroup} concatenates exactly those slices
   *       (cardano-ledger {@code a8202cd7f3}, {@code Alonzo/BlockBody/Internal.hs:102,180-185}).
   *   <li><b>Non-segregated Dijkstra</b>: the framing the header committed ({@link
   *       DijkstraNonSegregatedBody#committedBodyLength}). Upstream measures and hashes the same
   *       memoized bytes, so a verbatim-committed body counts as received; block 67555 (declared 66
   *       007, received indefinite in 66 006 bytes) counts in its committed definite framing.
   * </ul>
   *
   * <p>The received length alone is wrong for 67555's class, the definite length alone for every
   * body the Haskell forger commits indefinite (more than 23 transactions).
   */
  public long committedBodySize() {
    requireParsed();
    if (isNonSegregatedDijkstra()) {
      return DijkstraNonSegregatedBody.committedBodyLength(bodySegments.get(0), header.bodyHash());
    }
    long size = 0;
    for (byte[] segment : bodySegments) {
      size += segment.length;
    }
    return size;
  }

  /**
   * A compact, human-readable structural dump of the body-hash computation — for diagnosing a live
   * {@code block-fetch body hash mismatch} (which body construction / which segment diverges from
   * the header's committed hash). Names the era arm, the body shape, each segment's size + major
   * type + Blake2b-256, and <b>both</b> candidate constructions (flat single-hash and
   * merkle-of-segments) so an operator can see at a glance which one the header expects.
   */
  public String bodyHashDiagnostics() {
    StringBuilder sb = new StringBuilder();
    sb.append("arm=").append(eraIndex);
    sb.append(isConway() ? " (Conway)" : isDijkstra() ? " (Dijkstra)" : " (unparsed)");
    sb.append(" bodyShape=").append(isNonSegregatedDijkstra() ? "non-segregated" : "segregated");
    sb.append(" segments=").append(bodySegments.size());
    HexFormat hex = HexFormat.of();
    byte[] concat = new byte[bodySegments.size() * 32];
    for (int i = 0; i < bodySegments.size(); i++) {
      byte[] seg = bodySegments.get(i);
      byte[] h = Blake2b.hash256(seg);
      System.arraycopy(h, 0, concat, i * 32, 32);
      sb.append("\n  seg[")
          .append(i)
          .append("] len=")
          .append(seg.length)
          .append(" major=")
          .append(seg.length == 0 ? -1 : (seg[0] & 0xFF) >>> 5)
          .append(" H=")
          .append(hex.formatHex(h));
    }
    if (isParsed()) {
      sb.append("\n  DECLARED header.bodyHash = ").append(hex.formatHex(header.bodyHash()));
      sb.append(" (size ").append(header.bodySize()).append(')');
    }
    if (!bodySegments.isEmpty()) {
      sb.append("\n  candidate flat     Blake2b256(seg[0] verbatim)          = ")
          .append(hex.formatHex(Blake2b.hash256(bodySegments.get(0))));
      // The corrected non-segregated rule: the body with its transactions array normalised to
      // definite length (the forge's committed preimage). Matches the header when seg[0] is the
      // non-segregated CIP-176 body.
      sb.append("\n  candidate canonical Blake2b256(definite tx-array body) = ")
          .append(hex.formatHex(DijkstraNonSegregatedBody.bodyHash(bodySegments.get(0))));
    }
    sb.append("\n  candidate merkle   Blake2b256(‖ Blake2b256(segᵢ))        = ")
        .append(hex.formatHex(Blake2b.hash256(concat)));
    return sb.toString();
  }
}
