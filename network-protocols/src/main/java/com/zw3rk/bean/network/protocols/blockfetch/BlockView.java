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

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.network.protocols.era.Era;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.ArrayList;
import java.util.List;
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
    bodySegments = bodySegments.stream().map(byte[]::clone).toList();
    raw = raw.clone();
  }

  /** Conway's arm in the cardanoBlock union (block-fetch/block.cddl); from the era registry. */
  public static final int CONWAY_BLOCK = Era.CONWAY.blockArm();

  /** Dijkstra's (Leios) arm in the cardanoBlock union; from the era registry. */
  public static final int DIJKSTRA_BLOCK = Era.DIJKSTRA.blockArm();

  public boolean isConway() {
    return eraIndex == CONWAY_BLOCK;
  }

  /** A Dijkstra (Leios) ranking block — a Praos header + four Conway + two Leios body segments. */
  public boolean isDijkstra() {
    return eraIndex == DIJKSTRA_BLOCK;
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
   * parsed era first (CLAUDE.md: assert the era, fail loudly otherwise). The message names the era
   * when the registry knows it.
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
   * around the block bytes, returning the <b>bare</b> {@code cardanoBlock} union arm ({@code
   * [7, conway_block]} / {@code [8, dijkstra_block]}).
   *
   * <p>This is the form the chain store must keep as a block's body so re-serving it adds exactly one
   * tag-24 again — matching what the forge path stores. Storing the fetched bytes verbatim (which
   * still carry BlockFetch's tag-24) instead double-wraps the block on re-serve, and a downstream
   * fetcher that unwraps once is left looking at the inner {@code #6.24(...)} (a CBOR tag, major
   * type 6) where it expects the {@code cardanoBlock} array (major type 4) — the asymmetric
   * "expected major type 4 but found major type 6" desync on a relay's re-served (followed) block
   * (task #89). Idempotent: bytes that are already a bare {@code cardanoBlock} array (major type 4)
   * are returned unchanged, so it is safe on either form.
   */
  public static byte[] unwrapFetchedBlock(byte[] fetchedBlockBytes) {
    CborReader r = new CborReader(MemorySegment.ofArray(fetchedBlockBytes));
    if (r.peekMajorType() == 6) { // BlockFetch's #6.24(...) wrapper around the cardanoBlock arm
      return r.readCborInCbor().toArray(ValueLayout.JAVA_BYTE);
    }
    return fetchedBlockBytes; // already bare (forge path / already-unwrapped) — leave as is
  }

  /** Decode the era, header, and raw body segments from era-tagged block bytes. */
  public static BlockView decode(byte[] blockBytes) {
    CborReader r = new CborReader(MemorySegment.ofArray(blockBytes));
    if (r.peekMajorType() == 6) { // optional tag-24 wrapper (Serialised form)
      r = new CborReader(r.readCborInCbor());
    }
    r.readArrayHeader(); // cardanoBlock = [eraIdx, eraBlock]
    int era = (int) r.readUInt();
    if (era != CONWAY_BLOCK && era != DIJKSTRA_BLOCK) {
      // A recognised-but-not-yet-parsed era (Byron..Babbage backward, or a future arm) or an
      // unknown one: header is null, empty headerCbor, no body segments — a follower can identify
      // and skip it. Conway and Dijkstra (Leios) are the eras we parse; both carry a Praos-shaped
      // header and segregated-witness body segments.
      return new BlockView(era, null, new byte[0], List.of(), blockBytes);
    }
    long elements = r.readArrayHeader(); // [header, ...body segments] (Conway 4, Dijkstra 6)
    byte[] headerCbor = r.readRawItem().toArray(ValueLayout.JAVA_BYTE);
    List<byte[]> segments = new ArrayList<>();
    for (long i = 1; i < elements; i++) {
      segments.add(r.readRawItem().toArray(ValueLayout.JAVA_BYTE));
    }
    // Conway and Dijkstra share the 10-field Praos header layout; only the era label differs. The
    // extra Dijkstra body segments (announced_eb, certificate) are kept verbatim so
    // computedBodyHash
    // — Blake2b256(‖ Blake2b256(segᵢ)) over ALL segments — matches the header's committed hash.
    BlockHeader header =
        era == CONWAY_BLOCK
            ? BlockHeader.decodeConway(headerCbor)
            : BlockHeader.decodeDijkstra(headerCbor);
    return new BlockView(era, header, headerCbor, segments, blockBytes);
  }

  /**
   * The block's identity: Blake2b-256 of the (Conway) header CBOR. Equals the chain-sync Point hash
   * the relay uses to name this block.
   */
  public byte[] headerHash() {
    requireParsed(); // an un-parsed era has empty headerCbor — refuse to hash nothing
    return Blake2b.hash256(headerCbor);
  }

  /**
   * Recompute the {@code block_body_hash}: Blake2b-256 of the concatenation of the Blake2b-256
   * hashes of each body segment (tx_bodies, tx_witness_sets, auxiliary_data_set,
   * invalid_transactions), in order. Must equal the header's declared body hash.
   */
  public byte[] computedBodyHash() {
    requireParsed(); // an un-parsed era has no body segments — refuse to fabricate a body hash
    byte[] concat = new byte[bodySegments.size() * 32];
    int offset = 0;
    for (byte[] segment : bodySegments) {
      byte[] segHash = Blake2b.hash256(segment);
      System.arraycopy(segHash, 0, concat, offset, 32);
      offset += 32;
    }
    return Blake2b.hash256(concat);
  }
}
