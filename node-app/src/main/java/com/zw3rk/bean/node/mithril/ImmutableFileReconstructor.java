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

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.List;

/**
 * Byte-exact reconstruction of a cardano-node {@code ImmutableDB} chunk trio ({@code NNNNN.chunk},
 * {@code NNNNN.primary}, {@code NNNNN.secondary}) from bean's own settled blocks — the hard,
 * previously-unproven core of the Mithril {@code CardanoDatabase} digest (design phase S2, {@code
 * lode/plan/bean-native-mithril.md} §2; {@code lode/research/mithril/REVIEW.md} §3.2). Every layout
 * constant below is re-derived from the local {@code ouroboros-consensus} source (rule 3) and
 * pinned byte-for-byte by a real preview trio in {@code MithrilImmutableTrioByteExactTest}.
 *
 * <h2>{@code .chunk} — {@code Storage/ImmutableDB/Impl.hs::appendBlockImpl}</h2>
 *
 * The chunk file is each block's {@code encodeDisk cfg blk} (= the bare {@code [eraIdx, eraBlock]}
 * item) written back-to-back with <b>no framing</b>. bean's stored {@code body} is exactly that
 * item, so the chunk is the concatenation of the blocks' bodies in chain order.
 *
 * <h2>{@code .secondary} — {@code Impl/Index/Secondary.hs::putEntry}</h2>
 *
 * A fixed 56-byte entry per block (32-byte {@code HeaderHash}), all multi-byte fields big-endian:
 *
 * <pre>
 *   blockOffset : u64be   cumulative byte offset of the block within the chunk file
 *   headerOffset: u16be   offset of the header within the block bytes (3 for a Conway block)
 *   headerSize  : u16be   header length in bytes
 *   checksum    : u32be   IEEE CRC-32 of the whole block bytes (System.FS.CRC = java.util.zip.CRC32)
 *   headerHash  : 32B     the block identity (Blake2b-256 of the header CBOR)
 *   blockOrEBB  : u64be   the slot (regular block) or the epoch (EBB)
 * </pre>
 *
 * <h2>{@code .primary} — {@code Impl/Index/Primary.hs}</h2>
 *
 * {@code currentVersionNumber = 1} (one byte) followed by {@code (nbSlots + 1)} big-endian {@code
 * u32} {@code SecondaryOffset}s. Offset 0 is always 0; a filled relative slot advances the running
 * offset by one {@code entrySize} (56), an empty slot repeats the previous offset ({@code
 * backfill}). A <b>sealed</b> chunk is padded to the chunk's last relative slot ({@code
 * backfillChunk}); an <b>open</b> (tip) chunk stops one past the last filled slot (the form the
 * vendored {@code 27201} trio is in).
 */
public final class ImmutableFileReconstructor {

  /** {@code Secondary.entrySize} for a 32-byte {@code HeaderHash}: 8+2+2+4+32+8. */
  public static final int SECONDARY_ENTRY_SIZE = 56;

  /** {@code Primary.currentVersionNumber}. */
  public static final byte PRIMARY_VERSION = 1;

  /** {@code Primary.secondaryOffsetSize} — a {@code SecondaryOffset} is a {@code Word32}. */
  private static final int SECONDARY_OFFSET_SIZE = 4;

  private ImmutableFileReconstructor() {}

  /**
   * The reconstructed trio for a single chunk. {@code chunk}/{@code primary}/{@code secondary} are
   * the exact bytes a cardano-node would have on disk for this chunk.
   */
  public record Trio(byte[] chunk, byte[] primary, byte[] secondary) {
    public Trio {
      chunk = chunk.clone();
      primary = primary.clone();
      secondary = secondary.clone();
    }

    @Override
    public byte[] chunk() {
      return chunk.clone();
    }

    @Override
    public byte[] primary() {
      return primary.clone();
    }

    @Override
    public byte[] secondary() {
      return secondary.clone();
    }

    /**
     * SHA-256 of each file hashed in place. The cloning accessors above stay for callers that need
     * owned bytes; hashing and measuring go through here so a read-once digest never copies the
     * file (a chunk file runs to the class's stated 128 MiB).
     */
    public byte[] sha256Chunk() {
      return sha256(chunk);
    }

    /** SHA-256 of the primary file, hashed in place. */
    public byte[] sha256Primary() {
      return sha256(primary);
    }

    /** SHA-256 of the secondary file, hashed in place. */
    public byte[] sha256Secondary() {
      return sha256(secondary);
    }

    /** Sum of the three files' lengths, without cloning (the accessors clone to read length). */
    public long totalLength() {
      return (long) chunk.length + primary.length + secondary.length;
    }

    /**
     * Read-only views of each file for byte-exact comparisons. The buffers share the record's
     * arrays (no copy) and reject writes, so the defensive-copy posture of the constructor and the
     * cloning accessors is unchanged.
     */
    public ByteBuffer chunkReadOnly() {
      return ByteBuffer.wrap(chunk).asReadOnlyBuffer();
    }

    /** Read-only view of the primary file. */
    public ByteBuffer primaryReadOnly() {
      return ByteBuffer.wrap(primary).asReadOnlyBuffer();
    }

    /** Read-only view of the secondary file. */
    public ByteBuffer secondaryReadOnly() {
      return ByteBuffer.wrap(secondary).asReadOnlyBuffer();
    }

    private static byte[] sha256(byte[] data) {
      try {
        return MessageDigest.getInstance("SHA-256").digest(data);
      } catch (NoSuchAlgorithmException e) {
        throw new IllegalStateException("SHA-256 unavailable", e); // every JVM ships it
      }
    }
  }

  /**
   * Reconstruct all three files for one chunk.
   *
   * @param blocks the chunk's blocks in chain order (which is ascending relative-slot order — an
   *     EBB first at relative slot 0, then regular blocks). Must be non-empty and strictly
   *     increasing in relative slot.
   * @param info the chunk geometry (per-network chunk size + EBB reservation)
   * @param sealed whether this chunk is complete (padded to the chunk size, {@code backfillChunk})
   *     — {@code true} for every chunk below the tip (the ones a Mithril beacon digests), {@code
   *     false} for the still-open tip chunk
   */
  public static Trio reconstruct(
      List<ImmutableBlock> blocks, ImmutableChunkInfo info, boolean sealed) {
    if (blocks.isEmpty()) {
      throw new IllegalArgumentException("cannot reconstruct an empty chunk (no blocks)");
    }
    return new Trio(chunkBytes(blocks), primaryBytes(blocks, info, sealed), secondaryBytes(blocks));
  }

  /** The {@code .chunk} file: the blocks' bodies concatenated in chain order. */
  public static byte[] chunkBytes(List<ImmutableBlock> blocks) {
    int total = 0;
    for (ImmutableBlock b : blocks) {
      total += b.bodyRef().length;
    }
    byte[] out = new byte[total];
    int pos = 0;
    for (ImmutableBlock b : blocks) {
      byte[] body = b.bodyRef();
      System.arraycopy(body, 0, out, pos, body.length);
      pos += body.length;
    }
    return out;
  }

  /** The {@code .secondary} file: one fixed 56-byte entry per block, in chain order. */
  public static byte[] secondaryBytes(List<ImmutableBlock> blocks) {
    ByteBuffer buf =
        ByteBuffer.allocate(blocks.size() * SECONDARY_ENTRY_SIZE).order(ByteOrder.BIG_ENDIAN);
    long blockOffset = 0;
    for (ImmutableBlock b : blocks) {
      byte[] hash = b.headerHashRef();
      if (hash.length != ImmutableBlock.HASH_SIZE) {
        throw new IllegalStateException("headerHash must be 32 bytes");
      }
      buf.putLong(blockOffset); // u64be blockOffset
      buf.putShort((short) b.headerOffset()); // u16be headerOffset
      buf.putShort((short) b.headerSize()); // u16be headerSize
      buf.putInt(b.crc32()); // u32be checksum (IEEE CRC-32)
      buf.put(hash); // 32-byte headerHash
      buf.putLong(b.blockOrEbbValue()); // u64be slot | epoch
      blockOffset += b.bodyRef().length;
    }
    return buf.array();
  }

  /**
   * The {@code .primary} file: version byte {@code 1} + big-endian {@code u32} secondary-offsets,
   * one per relative slot (plus the leading 0), with {@code backfill}/{@code backfillChunk} for the
   * empty slots. Reproduces {@code appendBlockImpl}'s per-block {@code backfill relSlot nextFree
   * currentOffset <> [currentOffset + entrySize]}, plus {@code startNewChunk}'s {@code
   * backfillChunk} when {@code sealed}.
   */
  public static byte[] primaryBytes(
      List<ImmutableBlock> blocks, ImmutableChunkInfo info, boolean sealed) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    out.write(PRIMARY_VERSION);
    writeOffset(out, 0); // the always-0 first offset (written when the file is created)

    long currentOffset = 0; // running SecondaryOffset (bytes into the .secondary file)
    long nextFreeRelSlot = 0; // next relative slot expected to be written
    long previousRelSlot = -1;
    for (ImmutableBlock b : blocks) {
      long relSlot = b.relativeSlotIndex(info);
      if (relSlot <= previousRelSlot) {
        throw new IllegalArgumentException(
            "blocks must be strictly increasing in relative slot: "
                + previousRelSlot
                + " -> "
                + relSlot);
      }
      if (relSlot > info.maxRelativeIndex()) {
        throw new IllegalArgumentException(
            "relative slot " + relSlot + " exceeds chunk max " + info.maxRelativeIndex());
      }
      long gap = relSlot - nextFreeRelSlot; // empty slots to backfill with the current offset
      for (long i = 0; i < gap; i++) {
        writeOffset(out, currentOffset);
      }
      currentOffset += SECONDARY_ENTRY_SIZE;
      writeOffset(out, currentOffset); // this filled slot's ending offset
      nextFreeRelSlot = relSlot + 1;
      previousRelSlot = relSlot;
    }

    // Sealed chunks are padded so the primary covers every relative slot up to the chunk's last
    // (backfillChunk): fill all slots INCLUDING the final one, repeating the last offset.
    if (sealed && nextFreeRelSlot <= info.maxRelativeIndex()) {
      long pad = info.maxRelativeIndex() - nextFreeRelSlot + 1;
      for (long i = 0; i < pad; i++) {
        writeOffset(out, currentOffset);
      }
    }
    return out.toByteArray();
  }

  private static void writeOffset(ByteArrayOutputStream out, long offset) {
    // A SecondaryOffset is a Word32 (putWord32be). A chunk's secondary index cannot exceed 4 GiB.
    if (offset < 0 || offset > 0xFFFFFFFFL) {
      throw new IllegalStateException("secondary offset out of u32 range: " + offset);
    }
    byte[] be =
        ByteBuffer.allocate(SECONDARY_OFFSET_SIZE)
            .order(ByteOrder.BIG_ENDIAN)
            .putInt((int) offset)
            .array();
    out.write(be, 0, SECONDARY_OFFSET_SIZE);
  }
}
