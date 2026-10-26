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
package com.zw3rk.bean.consensus.runtime;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.TxPartGrammar;
import com.zw3rk.bean.network.protocols.era.Era;
import java.lang.foreign.MemorySegment;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * Reads a cardano-node <b>ImmutableDB chunk</b> file — the on-disk format the genesis-replay path
 * ingests (genesis-sync plan M8.1). A {@code NNNNN.chunk} file is simply the era-tagged blocks of
 * that chunk stored back-to-back, each a self-delimiting CBOR item {@code [blockArm, eraBlock]}
 * (the HFC {@code cardanoBlock} union — the same shape BlockFetch carries inline). The companion
 * {@code .primary}/{@code .secondary} index files give slot→offset lookups; for a forward replay we
 * only need to stream blocks in order, so we iterate the chunk's CBOR items directly.
 *
 * <p>Pure + side-effect-free: it slices the chunk into block byte-ranges and tags each via the
 * {@link Era} registry by its {@code blockArm}. It does <em>not</em> decode block bodies — that is
 * the per-era codec's job; here we preserve the raw bytes (for hashing + handing to the era codec).
 */
public final class ImmutableChunk {

  private ImmutableChunk() {}

  /**
   * One chunk block's era arm, door-checked: era arms are {@code Word8}-sized upstream (0..8), so a
   * wider wire arm can never be honest — narrowing it unchecked would alias era {@code k} for every
   * consumer dispatching on the tag. The sibling splitter ({@code MultiEraReplay.decodeOne}) bounds
   * the raw arm the same way.
   */
  private static int readBlockArm(CborReader br) {
    long arm = br.readUInt();
    if (Long.compareUnsigned(arm, 8L) > 0) {
      throw new IllegalArgumentException(
          "chunk block arm out of range: " + Long.toUnsignedString(arm));
    }
    return (int) arm;
  }

  /** One block in a chunk: its {@code blockArm} era tag and its raw, verbatim CBOR bytes. */
  public record Block(int eraTag, byte[] raw) {
    public Block {
      raw = raw.clone();
    }

    /**
     * The era of this block, if the registry recognises its arm (Alonzo=5, Babbage=6, Conway=7…).
     */
    public Optional<Era> era() {
      return Era.forBlockArm(eraTag);
    }

    /** A defensive copy of the verbatim block bytes (the {@code [blockArm, eraBlock]} item). */
    public byte[] raw() {
      return raw.clone();
    }
  }

  /**
   * A <b>zero-copy</b> view of one block in a chunk: its {@code blockArm} era tag and a {@link
   * MemorySegment} slice aliasing the chunk's bytes (no per-block {@code byte[]} copy).
   *
   * <p>Unlike {@link Block} (which clones its bytes on construction <em>and</em> on every accessor
   * call — three full-block copies in the replay hot path), a {@code BlockSlice} points straight at
   * the chunk segment. The replay throughput path uses these to avoid the dominant decode-time
   * allocation. The trade-off: the slice aliases the backing chunk, so the chunk segment <b>must
   * stay alive</b> while the slice is read (it does — the replay holds the chunk for the whole
   * {@code applyChunk} call). For verbatim, owned bytes use {@link Block}.
   */
  public record BlockSlice(int eraTag, MemorySegment raw) {}

  /**
   * Iterate a chunk's blocks as <b>zero-copy slices</b> of {@code chunk}, in chain order — the
   * allocation-free counterpart to {@link #blocks(byte[])}. Wrap a chunk's bytes with {@code
   * MemorySegment.ofArray(...)} (itself zero-copy) and pass it here; each returned slice aliases
   * the chunk, which must outlive them.
   *
   * @throws IllegalArgumentException if the bytes are not a clean sequence of 2-element block items
   */
  public static List<BlockSlice> blockSlices(MemorySegment chunk) {
    List<BlockSlice> out = new ArrayList<>();
    try {
      CborReader r = new CborReader(chunk);
      while (r.hasRemaining()) {
        // zero-copy slice of one whole [blockArm, block] item, ending where the node's decoder
        // ends the block (WS75: a header-first record in a transaction part is not one CBOR item)
        long start = r.position();
        TxPartGrammar.skipEraBlock(r);
        MemorySegment raw = chunk.asSlice(start, r.position() - start);
        CborReader br = new CborReader(raw);
        if (br.readArrayHeader() != 2) {
          throw new IllegalArgumentException("chunk block is not a [blockArm, block] pair");
        }
        out.add(new BlockSlice(readBlockArm(br), raw));
      }
      return out;
    } catch (IllegalArgumentException e) {
      throw e;
    } catch (RuntimeException e) {
      throw new IllegalArgumentException("malformed ImmutableDB chunk", e);
    }
  }

  /**
   * Iterate every block in a chunk's bytes, in chain order. Each element holds the verbatim CBOR of
   * one {@code [blockArm, eraBlock]} item; concatenating them reproduces the input exactly.
   *
   * @throws IllegalArgumentException if the bytes are not a clean sequence of 2-element block items
   */
  public static List<Block> blocks(byte[] chunk) {
    List<Block> out = new ArrayList<>();
    try {
      CborReader r = new CborReader(MemorySegment.ofArray(chunk));
      while (r.hasRemaining()) {
        long start = r.position();
        TxPartGrammar.skipEraBlock(r); // one whole block, as the node frames it (WS75)
        byte[] raw = r.copyBytes(start, r.position());
        CborReader br = new CborReader(MemorySegment.ofArray(raw));
        if (br.readArrayHeader() != 2) {
          throw new IllegalArgumentException("chunk block is not a [blockArm, block] pair");
        }
        out.add(new Block(readBlockArm(br), raw));
      }
      return out;
    } catch (IllegalArgumentException e) {
      throw e;
    } catch (RuntimeException e) {
      throw new IllegalArgumentException("malformed ImmutableDB chunk", e);
    }
  }
}
