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
package com.zw3rk.bean.node.mithril;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.storage.ImmutableDb;
import java.lang.foreign.MemorySegment;
import java.util.zip.CRC32;

/**
 * One block as it enters the cardano-node {@code ImmutableDB} chunk-file reconstruction — the input
 * to {@link ImmutableFileReconstructor}. It carries exactly the fields the {@code .chunk}/{@code
 * .secondary} framing needs and nothing bean cannot supply from its own settled store.
 *
 * <p><b>{@code body} is the on-disk chunk item, verbatim.</b> bean stores each settled block's body
 * as the bare HFC {@code cardanoBlock} union arm {@code [eraIdx, eraBlock]} (BlockFetch's tag-24
 * stripped by {@link com.zw3rk.bean.network.protocols.blockfetch.BlockView#unwrapFetchedBlock}
 * — see {@link ImmutableDb.StoredBlock}). A cardano-node {@code .chunk} file is exactly these bytes
 * concatenated ({@code Storage/ImmutableDB/Impl.hs::appendBlockImpl} writes {@code encodeDisk cfg
 * blk} back-to-back, no framing), so bean's {@code body} <em>is</em> the chunk item — proven by
 * bean's genesis-sync round-trip ({@code ImmutableChunk}) and re-verified here against a real trio.
 *
 * @param slot the block's absolute slot (an EBB shares its successor's slot; {@link
 *     ImmutableDb.StoredBlock#slotNo} for a bean-stored block)
 * @param isEbb whether this is a Byron epoch-boundary block (relative slot 0; {@code blockOrEBB}
 *     carries the epoch, not the slot). Always {@code false} for a Shelley-and-later block.
 * @param epochNo the EBB's epoch number (== its chunk number) — used only when {@code isEbb}
 * @param headerHash the 32-byte block identity (Blake2b-256 of the header CBOR; {@link
 *     ImmutableDb.StoredBlock#hash}) that the {@code .secondary} entry stores as {@code headerHash}
 * @param body the verbatim {@code [eraIdx, eraBlock]} chunk item
 */
public record ImmutableBlock(
    long slot, boolean isEbb, long epochNo, byte[] headerHash, byte[] body) {

  /** The {@code .secondary} {@code headerHash} field is always the 32-byte Blake2b-256 identity. */
  public static final int HASH_SIZE = 32;

  public ImmutableBlock {
    if (headerHash == null || body == null) {
      throw new IllegalArgumentException("headerHash and body must be non-null");
    }
    if (headerHash.length != HASH_SIZE) {
      throw new IllegalArgumentException(
          "headerHash must be " + HASH_SIZE + " bytes but was " + headerHash.length);
    }
    if (body.length == 0) {
      throw new IllegalArgumentException("body must be non-empty");
    }
    headerHash = headerHash.clone();
    body = body.clone();
  }

  /** A defensive copy of the block identity hash (the record accessor returns the internal ref). */
  @Override
  public byte[] headerHash() {
    return headerHash.clone();
  }

  /** A defensive copy of the verbatim chunk-item bytes (the record accessor returns the ref). */
  @Override
  public byte[] body() {
    return body.clone();
  }

  /**
   * The internal chunk-item reference (no copy) — for the reconstructor's hot concatenation path.
   */
  byte[] bodyRef() {
    return body;
  }

  /** The internal hash reference (no copy) — for the reconstructor's entry-writing path. */
  byte[] headerHashRef() {
    return headerHash;
  }

  /**
   * The {@code blockOrEBB} value the {@code .secondary} entry stores as its trailing {@code u64be}:
   * the epoch for an EBB, the slot for a regular block ({@code Secondary.hs::putBlockOrEBB}).
   */
  public long blockOrEbbValue() {
    return isEbb ? epochNo : slot;
  }

  /**
   * This block's relative-slot index in {@code info}'s chunk geometry: 0 for an EBB, else {@link
   * ImmutableChunkInfo#relativeSlotOfRegularBlock}.
   */
  public long relativeSlotIndex(ImmutableChunkInfo info) {
    return isEbb ? 0 : info.relativeSlotOfRegularBlock(slot);
  }

  /** The chunk (file) number this block belongs to. */
  public long chunkNo(ImmutableChunkInfo info) {
    return isEbb ? epochNo : info.chunkNoOfSlot(slot);
  }

  /**
   * The IEEE CRC-32 of the whole chunk-item bytes — {@code System.FS.CRC = java.util.zip.CRC32}.
   */
  int crc32() {
    CRC32 crc = new CRC32();
    crc.update(body);
    return (int) crc.getValue();
  }

  /**
   * The header's byte offset within {@code body} — the {@code .secondary} {@code headerOffset}. For
   * a Shelley-and-later block this is where the header item starts inside {@code [eraIdx, [header,
   * …]]}: right after the outer array header, the era tag, and the inner block array header (e.g.
   * {@code 82 07 85} ⇒ offset 3 for Conway), matching consensus's {@code
   * shelleyBinaryBlockInfo.headerOffset (=1) + 2} (the two-byte {@code CardanoBlock} envelope,
   * {@code Cardano/Node.hs::getHfcBinaryBlockInfo}). Derived structurally rather than hard-coded so
   * it stays correct across eras (and any multi-byte era tag).
   */
  int headerOffset() {
    return headerBounds()[0];
  }

  /** The header's length in bytes — the {@code .secondary} {@code headerSize}. */
  int headerSize() {
    return headerBounds()[1];
  }

  /**
   * {@code [headerOffset, headerSize]} of the first element of {@code eraBlock} within {@code
   * body}.
   */
  private int[] headerBounds() {
    CborReader r = new CborReader(MemorySegment.ofArray(body));
    r.readArrayHeader(); // [eraIdx, eraBlock]
    r.readUInt(); // eraIdx
    r.readArrayHeader(); // eraBlock = [header, …]
    int offset = Math.toIntExact(r.position());
    MemorySegment header = r.readRawItem(); // the whole header item, verbatim
    return new int[] {offset, Math.toIntExact(header.byteSize())};
  }

  /**
   * Adapt a bean settled block into reconstruction input. bean's {@link ImmutableDb.StoredBlock}
   * supplies the slot, the 32-byte identity hash, and the {@code [eraIdx, eraBlock]} body directly;
   * the caller states whether it is an EBB (always {@code false} for the Conway-and-later blocks
   * bean's snapshot-bootstrapped store holds — EBB classification of a deep Byron block needs the
   * Byron codec and is an S2 residual).
   */
  public static ImmutableBlock fromStored(
      ImmutableDb.StoredBlock block, boolean isEbb, long epochNo) {
    byte[] body = block.body();
    if (!isEbb) {
      byte[] canonical = canonicalizeHfcEnvelope(body);
      if (canonical != null) {
        body = canonical;
      }
    }
    return new ImmutableBlock(block.slotNo(), isEbb, epochNo, block.hash(), body);
  }

  /**
   * MTH37-1: canonicalize a non-minimal outer HFC {@code [eraIdx, eraBlock]} envelope to the
   * canonical 2-byte {@code [0x82, eraIdx]} prefix followed by the verbatim {@code eraBlock} slice
   * (upstream {@code Cardano/Consensus/Cardano/Node.hs}); only the outer wrapper is rewritten,
   * never the era block itself. Returns the canonical bytes, or {@code null} when {@code body} is
   * already canonical or is not a Shelley-and-later HFC envelope at all (an EBB, a non-array item,
   * any other arity, or an {@code eraIdx} outside {@code 2..23}).
   */
  private static byte[] canonicalizeHfcEnvelope(byte[] body) {
    if (body == null || body.length < 2) {
      return null;
    }
    try {
      CborReader r = new CborReader(MemorySegment.ofArray(body));
      if (r.peekMajorType() != 4) {
        return null;
      }
      long arity = r.readArrayHeader();
      if (arity != 2 && arity != -1) {
        return null; // some other array, indefinite or not — not the HFC pair
      }
      long eraIdx = r.readUInt();
      if (eraIdx < 2 || eraIdx > 23) {
        return null;
      }
      long headerEnd = r.position();
      long eraBlockStart = headerEnd;
      r.readRawItem(); // the eraBlock, verbatim (its own indefinite breaks stay untouched)
      long eraBlockEnd = r.position();
      boolean canonicalPrefix =
          headerEnd == 2 && (body[0] & 0xFF) == 0x82 && (body[1] & 0xFF) == eraIdx;
      if (canonicalPrefix && eraBlockEnd == body.length) {
        return null; // already canonical
      }
      boolean trailingBreak =
          eraBlockEnd + 1 == body.length && (body[(int) eraBlockEnd] & 0xFF) == 0xFF;
      if (eraBlockEnd != body.length && !trailingBreak) {
        return null; // trailing bytes past the break — not a recognized envelope, leave it
      }
      byte[] out = new byte[2 + (int) (eraBlockEnd - eraBlockStart)];
      out[0] = (byte) 0x82;
      out[1] = (byte) eraIdx;
      System.arraycopy(body, (int) eraBlockStart, out, 2, (int) (eraBlockEnd - eraBlockStart));
      return out;
    } catch (RuntimeException malformed) {
      return null; // not decodable as an envelope — leave the bytes untouched
    }
  }

  /** A regular (non-EBB) Shelley-and-later block — the common case for bean's settled store. */
  public static ImmutableBlock regular(ImmutableDb.StoredBlock block) {
    return fromStored(block, false, 0);
  }
}
