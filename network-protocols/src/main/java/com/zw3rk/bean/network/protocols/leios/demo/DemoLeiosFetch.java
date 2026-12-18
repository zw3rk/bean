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
package com.zw3rk.bean.network.protocols.leios.demo;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.network.mux.Quarantine;
import com.zw3rk.bean.network.protocols.leios.LeiosResourceLimits;
import com.zw3rk.bean.network.protocols.leios.LeiosResourceLimits.WireGeneration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * The <b>LeiosFetch</b> mini-protocol of the live Leios testnet (mux id <b>19</b>) — the demo wire
 * of {@code LeiosDemoOnlyTestFetch} (ch1bo PR #2074). Pull EB bodies and their transactions by
 * {@link DemoPoint}. Tags ({@code [key, …]}):
 *
 * <pre>
 *   [0, point]                                MsgLeiosBlockRequest    (ask for an EB body)
 *   [1, eb]                                   MsgLeiosBlock           (eb = map { txHash => word32 })
 *   [2, point, bitmaps]                       MsgLeiosBlockTxsRequest (ask for specific txs)
 *   [3, point, bitmaps, [* tx]]               MsgLeiosBlockTxs        (tx = bytes(raw cbor))
 *   [9]                                       MsgDone
 * </pre>
 *
 * <b>TxBitmaps</b> select transactions by index: an indefinite CBOR map {@code { word16 chunk =>
 * word64 bitmap }} (upstream {@code encodeMapLenIndef … encodeBreak},
 * LeiosDemoOnlyTestFetch.hs:398-413) where — <b>MSB-first</b> — bit {@code 63-j} of a chunk's
 * bitmap selects tx index {@code chunk*64 + j}: the builder sets {@code Bits.bit (63 - r)} for
 * offset {@code r} and the reader pops {@code countLeadingZeros} ({@code popLeftmostOffset}),
 * LeiosDemoLogic.hs:202-208,478-486. (An earlier bean reading was LSB-first — self-consistent
 * bean↔bean and masked by full-chunk requests, but wrong against a stock peer for any partial
 * bitmap.) A zero bitmap is a protocol error upstream — never emit an empty chunk. Decoded with the
 * lenient {@link DemoCbor}; encoded with bean's canonical {@code CborWriter} (cborg's word16/word64
 * decoders accept canonical shorter ints). See {@code lode/research/leios/respin-wire-2026-07.md}.
 *
 * <p><b>Tag table and limits per wire generation.</b> The table above, and the {@code MAX_*}
 * constants below, are {@link WireGeneration#W36}: what {@link #encode()} and {@link
 * #decode(byte[])} speak. rc-2026w41 ({@link WireGeneration#W41}; ouroboros-consensus {@code
 * 5cc95f4c}, {@code LeiosDemoOnlyTestFetch.hs:299-328} encoder, {@code :346-395} decoder) renumbers
 * the tags from 0, with the same payloads:
 *
 * <pre>
 *   [0]                                       MsgDone   (still the consumer's)
 *   [1, point]                                MsgLeiosBlockRequest
 *   [2, eb]                                   MsgLeiosBlock
 *   [3, point, bitmaps]                       MsgLeiosBlockTxsRequest
 *   [4, point, bitmaps, [* tx]]               MsgLeiosBlockTxs
 * </pre>
 *
 * The W41 decoder accepts a tag only with its own list length, and applies the 600 kB ceiling
 * ({@link WireGeneration#W41}): 1 to 17,142 references per EB, at most 17,142 transactions per
 * reply, bitmap chunks below 268, and at most 660,000 / 550,000 bytes per {@code MsgLeiosBlock} /
 * {@code MsgLeiosBlockTxs}. A record is held only to the largest bound of any generation ({@link
 * LeiosResourceLimits#MAX_TXS_PER_EB_ANY_WIRE}); {@link #encode(WireGeneration)} and {@link
 * #decode(byte[], WireGeneration)} apply the generation's own. {@link #selectFirst} and {@link
 * #selectIndices} stay in the W36 domain.
 *
 * <p><b>W42 {@code MsgLeiosBlockTxs} has two shapes</b> on that same tag table. The tag pin
 * (ouroboros-consensus {@code 840e789b1cd112e161820a20d30d4546f30e6209}, {@code
 * LeiosDemoOnlyTestFetch.hs:319-323}, {@code encodeLeiosTx} at {@code LeiosDemoTypes.hs:1220-1222})
 * is {@code [4, [* #6.24(bytes)]]}. The published rc-2026w42 binary (consensus {@code
 * be822b1f5650135412dcb0be870642749682ff50}, {@code LeiosDemoOnlyTestFetch.hs:322-328}, {@code
 * encodeLeiosTx} {@code encodeBytes} at {@code LeiosDemoTypes.hs:1220-1222}) is {@code [4, point,
 * bitmaps, [* bytes]]}. {@code c1d3fb83d1980425f763dfab5371692bc61c5949} changes {@code
 * encodeLeiosTx} to {@code #6.24} at the same lines, but that revision already emits the length-2
 * reply, so the tag does not apply to the published shape. The request {@code [3, point, bitmaps]}
 * is the same text at {@code be822b1f} {@code :317-321} and {@code 840e789b} {@code :314-318}, so a
 * request does not say which reply to send. The node's {@link LeiosRelayStore} holds one {@link
 * LeiosFetchReplyShapes}, keyed by remote host, and answers in the shape that host used in its own
 * replies, defaulting to the tag pin.
 */
public sealed interface DemoLeiosFetch {

  /** Mux mini-protocol number on the testnet. */
  int MINI_PROTOCOL_ID = 19;

  /** Pinned upstream decoded-resource ceiling for one EB (W36). */
  int MAX_BLOCK_REFERENCES = LeiosResourceLimits.MAX_TXS_PER_EB;

  /** Pinned upstream decoded-resource ceiling for one EB transaction reply (W36). */
  int MAX_BLOCK_TRANSACTIONS = LeiosResourceLimits.MAX_TXS_PER_EB;

  /** Strictly ascending bitmap entries in the pinned upstream chunk domain (W36). */
  int MAX_BITMAPS = LeiosResourceLimits.MAX_BITMAP_ENTRIES;

  /** One transaction reference inside an EB: its hash and serialized byte size. */
  record TxRef(byte[] txHash, long txSize) {
    public TxRef {
      txHash = txHash.clone();
    }

    @Override
    public byte[] txHash() {
      return txHash;
    }

    @Override
    public boolean equals(Object o) {
      return o instanceof TxRef r && r.txSize == txSize && Arrays.equals(r.txHash, txHash);
    }

    @Override
    public int hashCode() {
      return 31 * Long.hashCode(txSize) + Arrays.hashCode(txHash);
    }
  }

  /**
   * A TxBitmaps entry: a chunk index and its 64-bit selection bitmap — MSB-first, bit {@code 63-j}
   * ⇒ tx index {@code chunk*64+j} (see the class doc).
   */
  record ChunkBitmap(int chunk, long bitmap) {}

  /** {@code [0, point]} — request the EB body at this point. */
  record BlockRequest(DemoPoint point) implements DemoLeiosFetch {}

  /**
   * {@code [1, { txHash => size }]} — the EB body: its ordered transaction references plus the
   * <b>verbatim</b> CBOR bytes of the {@code eb} map as received ({@code ebBytes}). The EB hash is
   * taken over those exact bytes (never a re-encoding), so they are preserved.
   */
  record Block(List<TxRef> references, byte[] ebBytes) implements DemoLeiosFetch {
    public Block {
      requireCollectionSize(
          references.size(),
          LeiosResourceLimits.MAX_TXS_PER_EB_ANY_WIRE,
          "LeiosFetch EB reference");
      references = List.copyOf(references);
      ebBytes = ebBytes.clone();
    }

    /** Construct from references alone, reconstructing the canonical testnet EB-body bytes. */
    public Block(List<TxRef> references) {
      this(references, encodeEbBody(references));
    }

    /** Total byte size of the referenced transactions. */
    public long totalTxBytes() {
      long sum = 0;
      for (TxRef r : references) {
        sum += r.txSize();
      }
      return sum;
    }

    /** WARNING: returns the internal array by reference; do not mutate. */
    @Override
    public byte[] ebBytes() {
      return ebBytes;
    }

    /**
     * The EB hash the testnet addresses this block by, using <b>upstream's rule</b>: {@code
     * Blake2b256} over a MINIMAL RE-ENCODING of the decoded {@code (txHash, size)} pairs, not over
     * the bytes as received.
     *
     * <p>That is what {@code hashLeiosEb = hashWith id . serialize' . encodeLeiosEb} computes, and
     * it can only be that: upstream's {@code LeiosEb} is a bare {@code Vector (TxHash, BytesSize)}
     * with no byte provenance — no {@code Annotator}, no byte span — so the received bytes are
     * discarded at decode and the hash is a function of the pairs alone.
     *
     * <p>Hashing {@link #ebBytes} verbatim agreed with this only by coincidence, for as long as
     * every sender happened to be minimal. Re-encoding makes us agree by CONSTRUCTION, and it
     * inherits upstream's tolerance: a body that arrives non-minimally encoded but whose re-encode
     * matches the announced hash is accepted, where hashing verbatim rejected it.
     */
    public byte[] computeEbHash() {
      return Blake2b.hash256(encodeEbBody(references));
    }
  }

  /**
   * Encode an EB body exactly as the testnet's {@code encodeLeiosEb} does — a definite CBOR map
   * {@code encodeMapLen N <> (encodeBytes txHash <> encodeWord32 size)*} in reference order.
   *
   * <p><b>The size is MINIMAL-width, not a fixed four bytes.</b> This encoder previously wrote
   * {@code 0x1a} plus four big-endian bytes for every size, on the belief that cborg's {@code
   * encodeWord32} was a non-canonical fixed-width form. It is not: {@code encodeWord32 = Encoding .
   * TkWord . fromIntegral} routes through {@code wordMP}, which emits 1/2/3/5 bytes by magnitude
   * (cborg 0.2.10.0, the version in the deployed build plan). Upstream agrees with itself on this —
   * its {@code cborIntBytesSize} table is 1/2/3/5 and {@code TkWord32} does not exist.
   *
   * <p>The fixed-width form produced a DIFFERENT EB hash from upstream for every transaction below
   * 65536 bytes, i.e. every real transaction. Because bean hashed verbatim wire bytes on both ends,
   * bean-to-bean round trips matched their own wrong hash and the divergence was invisible inside
   * our own fleet; only a Haskell peer fetching a bean-forged EB would see it, and it reacts by
   * calling {@code error} on the hash check, tearing down that peer's fetch client and connection.
   */
  static byte[] encodeEbBody(List<TxRef> references) {
    // Single pass into an exactly-sized array: the map head plus, per entry, the hash's bstr
    // head + bytes and the size's minimal-width uint head (cborg's wordMP). No writer, no copy.
    long total = uintHeadSize(references.size());
    for (TxRef r : references) {
      total += uintHeadSize(r.txHash().length) + r.txHash().length + uintHeadSize(r.txSize());
    }
    byte[] out = new byte[Math.toIntExact(total)];
    int pos = writeHead(out, 0, 5, references.size());
    for (TxRef r : references) {
      pos = writeHead(out, pos, 2, r.txHash().length);
      System.arraycopy(r.txHash(), 0, out, pos, r.txHash().length);
      pos += r.txHash().length;
      pos = writeHead(out, pos, 0, r.txSize()); // minimal width, matching cborg's wordMP
    }
    return out;
  }

  /** The shortest-form width of a non-negative uint head (mirrors CborWriter's table). */
  private static long uintHeadSize(long n) {
    if (n < 24) {
      return 1;
    }
    if (n <= 0xFFL) {
      return 2;
    }
    if (n <= 0xFFFFL) {
      return 3;
    }
    if (n <= 0xFFFFFFFFL) {
      return 5;
    }
    return 9;
  }

  /**
   * Write a shortest-form head for a non-negative argument (mirrors {@code
   * CborWriter.writeTypeAndArgument}, big-endian multi-byte arms).
   */
  private static int writeHead(byte[] out, int pos, int major, long arg) {
    int hi = major << 5;
    if (arg < 24) {
      out[pos++] = (byte) (hi | (int) arg);
    } else if (arg <= 0xFFL) {
      out[pos++] = (byte) (hi | 24);
      out[pos++] = (byte) arg;
    } else if (arg <= 0xFFFFL) {
      out[pos++] = (byte) (hi | 25);
      out[pos++] = (byte) (arg >>> 8);
      out[pos++] = (byte) arg;
    } else if (arg <= 0xFFFFFFFFL) {
      out[pos++] = (byte) (hi | 26);
      out[pos++] = (byte) (arg >>> 24);
      out[pos++] = (byte) (arg >>> 16);
      out[pos++] = (byte) (arg >>> 8);
      out[pos++] = (byte) arg;
    } else {
      out[pos++] = (byte) (hi | 27);
      for (int shift = 56; shift >= 0; shift -= 8) {
        out[pos++] = (byte) (arg >>> shift);
      }
    }
    return pos;
  }

  /**
   * The <b>announced</b> {@code announced_eb_size} of an EB (header field 11's second element) —
   * upstream's structured {@code leiosEbBytesSize} (LeiosDemoTypes.hs:634-649), NOT the byte length
   * of the (fixed-width) wire body: {@code cborIntBytesSize(n) + Σ(34 + cborIntBytesSize(txSize))}
   * where {@code cborIntBytesSize} is the MINIMAL uint head width (1/2/3/5 bytes) and 34 = a
   * 32-byte hash's bytestring encoding (2-byte head + 32).
   */
  public static long announcedEbSize(List<TxRef> references) {
    long size = cborIntBytesSize(references.size());
    for (TxRef r : references) {
      size += 34 + cborIntBytesSize(r.txSize());
    }
    return size;
  }

  /** Upstream {@code cborIntBytesSize}: the minimal CBOR uint encoding width incl. the head. */
  static long cborIntBytesSize(long n) {
    if (n < 24) {
      return 1;
    }
    if (n < 0x100) {
      return 2;
    }
    if (n < 0x10000) {
      return 3;
    }
    return 5;
  }

  /** {@code [2, point, bitmaps]} — request the EB's transactions selected by {@code bitmaps}. */
  record BlockTxsRequest(DemoPoint point, List<ChunkBitmap> bitmaps) implements DemoLeiosFetch {
    public BlockTxsRequest {
      validateBitmaps(bitmaps, LeiosResourceLimits.MAX_BITMAP_ENTRIES_ANY_WIRE);
      bitmaps = List.copyOf(bitmaps);
    }
  }

  /**
   * Which {@code MsgLeiosBlockTxs} layout a W42 peer speaks. W36 and W41 have only the echoed
   * layout; the enum still travels on those records so one encode path can tell them apart.
   */
  enum BlockTxsShape {
    /**
     * Tag pin {@code 840e789b} {@code LeiosDemoOnlyTestFetch.hs:319-323}: {@code [4, [*
     * #6.24(bytes)]]}. {@code encodeLeiosTx} is {@code LeiosDemoTypes.hs:1220-1222}.
     */
    TAG_PIN,

    /**
     * Published binary {@code be822b1f} {@code LeiosDemoOnlyTestFetch.hs:322-328}: {@code [4,
     * point, bitmaps, [* bytes]]}. {@code encodeLeiosTx} is plain {@code encodeBytes} at {@code
     * LeiosDemoTypes.hs:1220-1222}. {@code c1d3fb83}'s {@code #6.24} (same lines) is the length-2
     * reply, not this shape.
     */
    PUBLISHED
  }

  /**
   * The requested transactions. On W36 and W41 the message is {@code [key, point, bitmaps, [*
   * bstr]]}. On W42 the tag pin is {@code [4, [* #6.24(bytes)]]} ({@link BlockTxsShape#TAG_PIN}):
   * no echoed point or bitmaps, and each transaction is tag 24 around the bytes the EB reference
   * hashed. The published-binary shape ({@link BlockTxsShape#PUBLISHED}) still echoes the point and
   * the bitmaps and carries plain bytes. A tag-pin decode leaves {@code point} null and {@code
   * bitmaps} empty; the client pairs that list with its own outstanding request. A published decode
   * keeps the echo, and the client checks it against that request.
   */
  record BlockTxs(DemoPoint point, List<ChunkBitmap> bitmaps, List<byte[]> txs, BlockTxsShape shape)
      implements DemoLeiosFetch {

    /** A point selects {@link BlockTxsShape#PUBLISHED}; a null point selects the tag pin. */
    public BlockTxs(DemoPoint point, List<ChunkBitmap> bitmaps, List<byte[]> txs) {
      this(point, bitmaps, txs, point == null ? BlockTxsShape.TAG_PIN : BlockTxsShape.PUBLISHED);
    }

    public BlockTxs {
      if (shape == null) {
        throw new IllegalArgumentException("LeiosFetch BlockTxs shape");
      }
      validateBitmaps(bitmaps, LeiosResourceLimits.MAX_BITMAP_ENTRIES_ANY_WIRE);
      requireCollectionSize(
          txs.size(), LeiosResourceLimits.MAX_TXS_PER_EB_ANY_WIRE, "LeiosFetch transaction");
      bitmaps = List.copyOf(bitmaps);
      // The decode path hands over already-fresh bytes (marked by DecodedTxs): those are wrapped
      // without a second copy. Any other caller keeps the old deep-clone semantics.
      txs = copyOf(txs);
    }

    private static List<byte[]> copyOf(List<byte[]> txs) {
      if (txs instanceof DecodedTxs) {
        return List.copyOf(txs);
      }
      List<byte[]> copy = new ArrayList<>(txs.size());
      for (byte[] t : txs) {
        copy.add(t.clone());
      }
      return Collections.unmodifiableList(copy);
    }

    private static final class DecodedTxs extends ArrayList<byte[]> {
      DecodedTxs() {}

      DecodedTxs(int capacity) {
        super(capacity);
      }
    }
  }

  /**
   * Encode a {@code BlockTxs} reply without constructing the record (which deep-clones every tx):
   * the tx bytes are only read into the writer, never retained. Byte-identical to {@code new
   * BlockTxs(point, bitmaps, txs, shape).encode(wire)}.
   */
  static byte[] encodeBlockTxs(
      DemoPoint point,
      List<ChunkBitmap> bitmaps,
      List<byte[]> txs,
      BlockTxsShape shape,
      WireGeneration wire) {
    requireCollectionSize(txs.size(), wire.maxTxsPerEb(), "LeiosFetch transaction");
    if (wire.atLeast(WireGeneration.W49)) {
      // Same frozen-shape gates as BlockTxs.encode: tag pin only, non-empty.
      if (shape != BlockTxsShape.TAG_PIN) {
        throw new IllegalArgumentException(
            "LeiosFetch MsgLeiosBlockTxs on the W49 wire has the tag-pin shape only");
      }
      if (txs.isEmpty()) {
        throw new IllegalArgumentException(
            "LeiosFetch MsgLeiosBlockTxs on the W49 wire carries at least one transaction");
      }
    }
    int key = wire == WireGeneration.W36 ? 3 : 4;
    int total = 64 + bitmaps.size() * 16;
    for (byte[] tx : txs) {
      total += tx.length + 8;
    }
    CborWriter w = new CborWriter(total);
    if ((wire == WireGeneration.W42 || wire.atLeast(WireGeneration.W49))
        && shape == BlockTxsShape.TAG_PIN) {
      // 840e789b: definite list of #6.24(bytes), no echoed point or bitmaps.
      w.writeArrayHeader(2).writeUInt(key);
      w.writeArrayHeader(txs.size());
      for (byte[] tx : txs) {
        w.writeCborInCbor(tx);
      }
    } else {
      if (point == null) {
        throw new IllegalArgumentException(
            "LeiosFetch MsgLeiosBlockTxs on this shape echoes the request point");
      }
      w.writeArrayHeader(4).writeUInt(key);
      point.encode(w);
      encodeBitmaps(w, bitmaps, wire);
      w.writeArrayHeader(txs.size());
      for (byte[] tx : txs) {
        w.writeBytes(tx);
      }
    }
    return w.toByteArray();
  }

  /** {@code [9]} (W36) / {@code [0]} (W41) — end the protocol; the consumer sends it. */
  record Done() implements DemoLeiosFetch {}

  /** Select transaction indices {@code 0 .. count-1} for download (MSB-first within each chunk). */
  static List<ChunkBitmap> selectFirst(int count) {
    requireCollectionSize(count, MAX_BLOCK_TRANSACTIONS, "LeiosFetch transaction selection");
    // Pre-size for the chunk count; each full chunk's bitmap is -1L (all 64 bits) in O(1).
    List<ChunkBitmap> out = new ArrayList<>((count + 63) / 64);
    for (int chunk = 0; chunk * 64 < count; chunk++) {
      int base = chunk * 64;
      int remaining = count - base;
      long bitmap = remaining >= 64 ? -1L : (-1L << (64 - remaining)); // MSB-first top bits
      out.add(new ChunkBitmap(chunk, bitmap));
    }
    return out;
  }

  /**
   * Select an arbitrary set of transaction indices — the proactive-closure-pull form (request
   * exactly the still-missing txs). Chunks ascend; only non-empty chunks are emitted (a zero bitmap
   * is a protocol error upstream). Indices must be non-negative.
   */
  static List<ChunkBitmap> selectIndices(java.util.Collection<Integer> indices) {
    return selectIndices(indices, LeiosResourceLimits.WireGeneration.W36);
  }

  /**
   * {@link #selectIndices(java.util.Collection, LeiosResourceLimits.WireGeneration)} over a
   * primitive index array — no per-index boxing.
   */
  static List<ChunkBitmap> selectIndices(int[] indices, LeiosResourceLimits.WireGeneration wire) {
    int max = wire.maxTxsPerEb();
    // Validate every index first so a late out-of-range index throws before any bitmap exists.
    int maxIndex = -1;
    for (int index : indices) {
      if (index < 0 || index >= max) {
        throw new IllegalArgumentException("tx index must be in [0," + max + "): " + index);
      }
      if (index > maxIndex) {
        maxIndex = index;
      }
    }
    if (maxIndex < 0) {
      return List.of();
    }
    // One bit per index, MSB-first within each 64-index chunk, exactly as the merge above set.
    long[] words = new long[(maxIndex >>> 6) + 1];
    for (int index : indices) {
      words[index >>> 6] |= 1L << (63 - (index & 63));
    }
    int nonZero = 0;
    for (long word : words) {
      if (word != 0) {
        nonZero++;
      }
    }
    List<ChunkBitmap> out = new ArrayList<>(nonZero);
    for (int chunk = 0; chunk < words.length; chunk++) {
      if (words[chunk] != 0) {
        out.add(new ChunkBitmap(chunk, words[chunk]));
      }
    }
    return out;
  }

  static List<ChunkBitmap> selectIndices(
      java.util.Collection<Integer> indices, LeiosResourceLimits.WireGeneration wire) {
    int max = wire.maxTxsPerEb();
    // Validate every index first so a late out-of-range index throws before any bitmap exists.
    int maxIndex = -1;
    for (int index : indices) {
      if (index < 0 || index >= max) {
        throw new IllegalArgumentException("tx index must be in [0," + max + "): " + index);
      }
      if (index > maxIndex) {
        maxIndex = index;
      }
    }
    if (maxIndex < 0) {
      return List.of();
    }
    // One bit per index, MSB-first within each 64-index chunk, exactly as the merge above set.
    long[] words = new long[(maxIndex >>> 6) + 1];
    for (int index : indices) {
      words[index >>> 6] |= 1L << (63 - (index & 63));
    }
    int nonZero = 0;
    for (long word : words) {
      if (word != 0) {
        nonZero++;
      }
    }
    List<ChunkBitmap> out = new ArrayList<>(nonZero);
    for (int chunk = 0; chunk < words.length; chunk++) {
      if (words[chunk] != 0) {
        out.add(new ChunkBitmap(chunk, words[chunk]));
      }
    }
    return out;
  }

  /**
   * The transaction indices a {@code TxBitmaps} selects, ascending (per ascending-chunk input): bit
   * {@code 63-j} of chunk {@code c} ⇒ index {@code c*64+j} — the inverse of {@link #selectIndices}
   * and the order an upstream peer streams the selected txs in ({@code popLeftmostOffset} pops
   * offsets ascending within each chunk).
   */
  static List<Integer> selectedIndices(List<ChunkBitmap> bitmaps) {
    validateBitmaps(bitmaps, LeiosResourceLimits.MAX_BITMAP_ENTRIES_ANY_WIRE);
    int total = 0;
    for (ChunkBitmap cb : bitmaps) {
      total += Long.bitCount(cb.bitmap());
    }
    List<Integer> indices = new ArrayList<>(total);
    for (ChunkBitmap cb : bitmaps) {
      // Highest set bit first: bit 63-j of chunk c is index c*64+j, ascending per chunk.
      long bits = cb.bitmap();
      while (bits != 0) {
        int j = Long.numberOfLeadingZeros(bits);
        indices.add(cb.chunk() * 64 + j);
        bits &= ~Long.highestOneBit(bits);
      }
    }
    return indices;
  }

  /**
   * The {@link #selectedIndices} set as a packed array: the pull loop's size check and accept walk
   * the same indices without boxing one {@link Integer} per transaction.
   */
  static int[] selectedIndicesArray(List<ChunkBitmap> bitmaps) {
    validateBitmaps(bitmaps, LeiosResourceLimits.MAX_BITMAP_ENTRIES_ANY_WIRE);
    int total = 0;
    for (ChunkBitmap cb : bitmaps) {
      total += Long.bitCount(cb.bitmap());
    }
    int[] indices = new int[total];
    int p = 0;
    for (ChunkBitmap cb : bitmaps) {
      // Highest set bit first: bit 63-j of chunk c is index c*64+j, ascending per chunk.
      long bits = cb.bitmap();
      while (bits != 0) {
        int j = Long.numberOfLeadingZeros(bits);
        indices[p++] = cb.chunk() * 64 + j;
        bits &= ~Long.highestOneBit(bits);
      }
    }
    return indices;
  }

  /** Encode on the {@link WireGeneration#W36} table, the wire bean has always spoken. */
  default byte[] encode() {
    return encode(WireGeneration.W36);
  }

  /** Pre-size the {@link #encode} writer so the byte-carrying shapes never regrow. */
  private int encodeCapacity() {
    return switch (this) {
      case Block m -> 16 + m.ebBytes().length;
      case BlockTxs m -> {
        int total = 64 + m.bitmaps().size() * 16;
        for (byte[] tx : m.txs()) {
          total += tx.length + 8;
        }
        yield total;
      }
      default -> 64;
    };
  }

  /**
   * Encode on {@code wire}'s tag table, refusing what {@code wire}'s decoder would refuse by count:
   * the EB reference range, the reply's transaction count and the bitmap domain.
   */
  default byte[] encode(WireGeneration wire) {
    int key = key(this, wire);
    CborWriter w = new CborWriter(encodeCapacity());
    switch (this) {
      case BlockRequest m -> {
        w.writeArrayHeader(2).writeUInt(key);
        m.point().encode(w);
      }
      case Block m -> {
        requireReferenceCount(m.references().size(), wire);
        w.writeArrayHeader(2).writeUInt(key);
        if (wire.atLeast(WireGeneration.W49)) {
          // Frozen shape (leiosfetch.cddl): the EB travels CBOR-in-CBOR, so a server can serve
          // it without decoding. The verbatim map bytes stay the hashable bytes.
          w.writeCborInCbor(m.ebBytes());
        } else {
          w.writeEncoded(m.ebBytes()); // verbatim eb map — preserves the hashable bytes
        }
      }
      case BlockTxsRequest m -> {
        if (wire.atLeast(WireGeneration.W49) && m.bitmaps().isEmpty()) {
          // leiosfetch.cddl: 'txs_bitmap' MUST name at least one transaction offset.
          throw new IllegalArgumentException(
              "LeiosFetch MsgLeiosBlockTxsRequest on the W49 wire must name a transaction");
        }
        w.writeArrayHeader(3).writeUInt(key);
        m.point().encode(w);
        encodeBitmaps(w, m.bitmaps(), wire);
      }
      case BlockTxs m -> {
        requireCollectionSize(m.txs().size(), wire.maxTxsPerEb(), "LeiosFetch transaction");
        if (wire.atLeast(WireGeneration.W49)) {
          // Frozen shape: the tag pin only ([4, [* #6.24(bytes)]]), non-empty (leiosfetch.cddl
          // txs = [+tx]). The published-binary echo shape has no W49 encoding.
          if (m.shape() != BlockTxsShape.TAG_PIN) {
            throw new IllegalArgumentException(
                "LeiosFetch MsgLeiosBlockTxs on the W49 wire has the tag-pin shape only");
          }
          if (m.txs().isEmpty()) {
            throw new IllegalArgumentException(
                "LeiosFetch MsgLeiosBlockTxs on the W49 wire carries at least one transaction");
          }
        }
        if ((wire == WireGeneration.W42 || wire.atLeast(WireGeneration.W49))
            && m.shape() == BlockTxsShape.TAG_PIN) {
          // 840e789b LeiosDemoOnlyTestFetch.hs:319-323. Definite list; the decoder also
          // accepts indefinite. Each tx is #6.24(bytes) (encodeLeiosTx :1220-1222).
          w.writeArrayHeader(2).writeUInt(key);
          w.writeArrayHeader(m.txs().size());
          for (byte[] tx : m.txs()) {
            w.writeCborInCbor(tx);
          }
        } else {
          // W36/W41, and the W42 published shape (be822b1f :322-328): echo the point and
          // bitmaps, then plain encodeBytes (LeiosDemoTypes.hs:1220-1222 at that rev).
          if (m.point() == null) {
            throw new IllegalArgumentException(
                "LeiosFetch MsgLeiosBlockTxs on this shape echoes the request point");
          }
          w.writeArrayHeader(4).writeUInt(key);
          m.point().encode(w);
          encodeBitmaps(w, m.bitmaps(), wire);
          w.writeArrayHeader(m.txs().size());
          for (byte[] tx : m.txs()) {
            w.writeBytes(tx);
          }
        }
      }
      case Done ignored -> w.writeArrayHeader(1).writeUInt(key);
    }
    return w.toByteArray();
  }

  /**
   * {@code m}'s tag on {@code wire}'s table: W36 = ouroboros-consensus {@code 7db3f7c0} {@code
   * LeiosDemoOnlyTestFetch.hs:262-285} (kept at {@code cbd10033} {@code :275-298}); W41 = {@code
   * 5cc95f4c} {@code :305-328}; W49 keeps the W41 numbers (leiosfetch.cddl at ouroboros-consensus
   * {@code b7e5a9447}: {@code msgDone = 0} … {@code msgLeiosBlockTxs = 4}).
   */
  private static int key(DemoLeiosFetch m, WireGeneration wire) {
    return switch (wire) {
      case W36 ->
          switch (m) {
            case BlockRequest ignored -> 0;
            case Block ignored -> 1;
            case BlockTxsRequest ignored -> 2;
            case BlockTxs ignored -> 3;
            case Done ignored -> 9;
          };
      case W41, W42, W49 ->
          switch (m) {
            case Done ignored -> 0;
            case BlockRequest ignored -> 1;
            case Block ignored -> 2;
            case BlockTxsRequest ignored -> 3;
            case BlockTxs ignored -> 4;
          };
    };
  }

  /** Decode on the {@link WireGeneration#W36} table. */
  static DemoLeiosFetch decode(byte[] bytes) {
    try {
      return decode(new DemoCbor(bytes));
    } catch (RuntimeException refused) {
      throw Quarantine.attach(refused, bytes, null, null); // OWNER 2026-12-18: keep the bytes
    }
  }

  /** Decode on {@code wire}'s table, with {@code wire}'s limits. */
  static DemoLeiosFetch decode(byte[] bytes, WireGeneration wire) {
    try {
      return decode(new DemoCbor(bytes), wire);
    } catch (RuntimeException refused) {
      throw Quarantine.attach(refused, bytes, null, null); // OWNER 2026-12-18: keep the bytes
    }
  }

  /** Decode on the {@link WireGeneration#W36} table. */
  static DemoLeiosFetch decode(DemoCbor r) {
    return decode(r, WireGeneration.W36);
  }

  /**
   * Decode on {@code wire}'s table, with {@code wire}'s limits; a message larger than {@code wire}
   * allows for its kind is refused once read, as ouroboros-network's {@code runDecoderWithLimit}
   * refuses a message whose consumed bytes exceed the state's limit.
   */
  static DemoLeiosFetch decode(DemoCbor r, WireGeneration wire) {
    int start = r.position();
    DemoLeiosFetch message =
        switch (wire) {
          case W36 -> decodeW36(r);
          case W41 -> decodeW41(r);
          case W42 -> decodeW42(r);
          case W49 -> decodeW49(r);
        };
    requireMessageBytes(message, r.position() - start, wire);
    return message;
  }

  /**
   * W49 LeiosFetch (ouroboros-leios {@code b7e5a9447}, leiosfetch.cddl): the W41 tag table with
   * the frozen shapes. {@code MsgLeiosBlock} is {@code [2, #6.24(eb)]}; the request bitmap maps
   * chunk index to 8-byte bitstring and must name a transaction; {@code MsgLeiosBlockTxs} is the
   * non-empty tag pin only — the published-binary echo shape is refused.
   */
  private static DemoLeiosFetch decodeW49(DemoCbor r) {
    long length = r.readArrayLen();
    long key = r.readUInt();
    if (key == 4) {
      // leiosfetch.cddl: MsgLeiosBlockTxs is the tag pin [4, [* #6.24(bytes)]] only; the
      // published-binary echo shape [4, point, bitmaps, txs] has no W49 decoding.
      if (length != 2) {
        throw new IllegalStateException(
            "unexpected LeiosFetch key (4, length " + length + ") on the W49 wire");
      }
      return readBlockTxsW49(r);
    }
    if (length != w41Length(key)) {
      throw new IllegalStateException(
          "unexpected LeiosFetch key (" + key + ", length " + length + ") on the W49 wire");
    }
    return switch ((int) key) {
      case 0 -> new Done();
      case 1 -> new BlockRequest(DemoPoint.decode(r));
      case 2 -> readBlockW49(r);
      case 3 ->
          new BlockTxsRequest(
              DemoPoint.decode(r), decodeBitmaps(r, WireGeneration.W49));
      default -> throw new IllegalStateException("unexpected LeiosFetch key " + key);
    };
  }

  /**
   * The frozen {@code MsgLeiosBlock}: {@code [2, #6.24(eb)]}. The tag-24 payload is the verbatim
   * EB map bytes (they are what the hash is taken over); the references are validated out of
   * those bytes exactly as the ledger's {@code deserialiseEndorserBlock} validates them: at most
   * {@code maxEndorserBlockBytesSize} bytes, a non-empty map, no transaction named twice.
   */
  private static Block readBlockW49(DemoCbor r) {
    long tag = r.readTag();
    if (tag != 24) {
      throw new IllegalStateException(
          "LeiosFetch MsgLeiosBlock must be #6.24(eb), found tag " + tag);
    }
    byte[] ebBytes = r.readBytes();
    if (ebBytes.length > LeiosResourceLimits.W41_MAX_EB_BYTES) {
      throw new IllegalStateException(
          "LeiosFetch endorser block of "
              + ebBytes.length
              + " bytes exceeds "
              + LeiosResourceLimits.W41_MAX_EB_BYTES);
    }
    return readBlockBytes(ebBytes, WireGeneration.W49);
  }

  /**
   * The frozen {@code MsgLeiosBlockTxs}: the tag pin only ({@code [4, [* #6.24(bytes)]]}) and
   * non-empty (leiosfetch.cddl {@code txs = [+tx]}).
   */
  private static BlockTxs readBlockTxsW49(DemoCbor r) {
    BlockTxs txs = readBlockTxsTagPin(r, WireGeneration.W49);
    if (txs.txs().isEmpty()) {
      throw new IllegalStateException("LeiosFetch MsgLeiosBlockTxs carries no transactions");
    }
    return txs;
  }

  /** The W36 decoder, unchanged: it reads the tag and ignores the list length. */
  private static DemoLeiosFetch decodeW36(DemoCbor r) {
    r.readArrayLen();
    int key = Math.toIntExact(r.readUInt());
    return switch (key) {
      case 0 -> new BlockRequest(DemoPoint.decode(r));
      case 1 -> readBlock(r, WireGeneration.W36);
      case 2 -> new BlockTxsRequest(DemoPoint.decode(r), decodeBitmaps(r, WireGeneration.W36));
      case 3 -> readBlockTxs(r, WireGeneration.W36);
      case 9 -> new Done();
      default -> throw new IllegalStateException("unexpected LeiosFetch key " + key);
    };
  }

  /**
   * The W41 decoder: as upstream's ({@code 5cc95f4c} {@code LeiosDemoOnlyTestFetch.hs:346-395}), it
   * accepts a tag only with its own list length, and only a definite-length list.
   */
  private static DemoLeiosFetch decodeW41(DemoCbor r) {
    long length = r.readArrayLen();
    long key = r.readUInt();
    if (key == 4 && length == 2) {
      throw new IllegalStateException(
          "LeiosFetch MsgLeiosBlockTxs on the W41 wire has the W42 shape"
              + " [4, [* #6.24(bytes)]]. The peer's apparent generation is W42");
    }
    if (length != w41Length(key)) {
      throw new IllegalStateException(
          "unexpected LeiosFetch key (" + key + ", length " + length + ") on the W41 wire");
    }
    return switch ((int) key) {
      case 0 -> new Done();
      case 1 -> new BlockRequest(DemoPoint.decode(r));
      case 2 -> readBlock(r, WireGeneration.W41);
      case 3 -> new BlockTxsRequest(DemoPoint.decode(r), decodeBitmaps(r, WireGeneration.W41));
      case 4 -> readPublishedBlockTxs(r, WireGeneration.W41);
      default -> throw new IllegalStateException("unexpected LeiosFetch key " + key);
    };
  }

  /**
   * W42 LeiosFetch. The tag table is W41's. {@code MsgLeiosBlockTxs} is accepted in both shapes:
   * length 2 is the tag pin ({@code 840e789b} {@code LeiosDemoOnlyTestFetch.hs:319-323, 364-380}),
   * and length 4 is the published binary ({@code be822b1f} {@code :322-328} and the count check at
   * {@code :369-386}). Any other length is refused.
   */
  private static DemoLeiosFetch decodeW42(DemoCbor r) {
    long length = r.readArrayLen();
    long key = r.readUInt();
    if (key == 4) {
      if (length == 4) {
        return readPublishedBlockTxs(r, WireGeneration.W42);
      }
      if (length != 2) {
        throw new IllegalStateException(
            "unexpected LeiosFetch key (4, length " + length + ") on the W42 wire");
      }
      return readBlockTxsTagPin(r, WireGeneration.W42);
    }
    if (length != w41Length(key)) {
      throw new IllegalStateException(
          "unexpected LeiosFetch key (" + key + ", length " + length + ") on the W42 wire");
    }
    return switch ((int) key) {
      case 0 -> new Done();
      case 1 -> new BlockRequest(DemoPoint.decode(r));
      case 2 -> readBlock(r, WireGeneration.W42);
      case 3 -> new BlockTxsRequest(DemoPoint.decode(r), decodeBitmaps(r, WireGeneration.W42));
      default -> throw new IllegalStateException("unexpected LeiosFetch key " + key);
    };
  }

  /**
   * {@code [* #6.24(bytes)]}. A definite count above {@code wire}'s {@code maxTxsPerEb} is refused
   * before any transaction is read. An indefinite list is refused on the item that would pass that
   * limit, also before that item is read ({@code 840e789b} {@code LeiosDemoOnlyTestFetch.hs:364-380}).
   */
  private static BlockTxs readBlockTxsTagPin(DemoCbor r, WireGeneration wire) {
    int max = wire.maxTxsPerEb();
    long n = r.readArrayLen();
    List<byte[]> txs;
    if (n < 0) {
      txs = new BlockTxs.DecodedTxs();
      while (!r.tryBreak()) {
        if (txs.size() >= max) {
          throw new IllegalStateException(
              "MsgLeiosBlockTxs: tx count " + (txs.size() + 1) + " exceeds " + max);
        }
        txs.add(readTag24Bytes(r));
      }
    } else {
      if (n > max) {
        throw new IllegalStateException("MsgLeiosBlockTxs: tx count " + n + " exceeds " + max);
      }
      txs = new BlockTxs.DecodedTxs((int) n);
      for (long i = 0; i < n; i++) {
        txs.add(readTag24Bytes(r));
      }
    }
    return new BlockTxs(null, List.of(), txs, BlockTxsShape.TAG_PIN);
  }

  /**
   * Published-binary {@code MsgLeiosBlockTxs}: point, bitmaps, then plain bytes ({@code be822b1f}
   * {@code LeiosDemoOnlyTestFetch.hs:322-328}, {@code decodeLeiosTx} = {@code decodeBytes}). The tx
   * count must equal the bits set in the echoed bitmaps ({@code :378-385}), which is the check
   * {@code c1d3fb83} removed when the reply stopped echoing them. {@code #6.24} is not accepted
   * here: that change ({@code c1d3fb83} {@code LeiosDemoTypes.hs:1220-1222}) landed on the length-2
   * reply.
   */
  private static BlockTxs readPublishedBlockTxs(DemoCbor r, WireGeneration wire) {
    BlockTxs txs = readBlockTxs(r, wire);
    int bits = 0;
    for (ChunkBitmap cb : txs.bitmaps()) {
      bits += Long.bitCount(cb.bitmap());
    }
    if (txs.txs().size() != bits) {
      throw new IllegalStateException(
          "MsgLeiosBlockTxs: tx count "
              + txs.txs().size()
              + " does not match the "
              + bits
              + " txs in the bitmaps");
    }
    return txs;
  }

  /** {@code #6.24(bytes)}: the inner bytes are what the EB reference hashed. */
  private static byte[] readTag24Bytes(DemoCbor r) {
    long tag = r.readTag();
    if (tag != 24) {
      throw new IllegalStateException(
          "LeiosFetch transaction must be #6.24(bytes), got tag " + tag);
    }
    return r.readBytes();
  }

  /**
   * The list length W41 gives {@code key}, or -2 for a key it does not have (-1 is the reader's
   * indefinite-length marker, which no W41 message uses).
   */
  private static long w41Length(long key) {
    if (key >= 0 && key <= 4) {
      return key == 0 ? 1 : key <= 2 ? 2 : key;
    }
    return -2;
  }

  /** The {@code eb} payload of {@code MsgLeiosBlock}: {@code { txHash => size }}, verbatim. */
  private static Block readBlock(DemoCbor r, WireGeneration wire) {
    int ebStart = r.position(); // capture the verbatim eb-map bytes for hashing
    Block block = readBlockBytes(r, wire);
    return new Block(block.references(), r.slice(ebStart, r.position()));
  }

  /**
   * Parse EB references out of {@code r} (positioned at the map) or out of the verbatim {@code
   * ebBytes}. From W49 a transaction named twice is refused, as the ledger's {@code
   * deserialiseEndorserBlock} refuses it (the pre-freeze wire left that to the ledger rule).
   */
  private static Block readBlockBytes(DemoCbor r, WireGeneration wire) {
    long n = r.readMapLen(); // eb = map { txHash => size }
    requireDeclaredCount(n, wire.maxTxsPerEb(), "LeiosFetch EB reference");
    if (n < wire.minTxsPerEb()) {
      throw new IllegalStateException(
          "LeiosFetch EB reference count "
              + n
              + " not in ["
              + wire.minTxsPerEb()
              + ", "
              + wire.maxTxsPerEb()
              + "]");
    }
    boolean frozen = wire.atLeast(WireGeneration.W49);
    List<TxRef> refs = new ArrayList<>((int) Math.min(n, 1 << 16));
    java.util.Set<com.zw3rk.bean.crypto.BytesKey> seen =
        frozen ? new java.util.HashSet<>((int) Math.min(n, 1 << 16)) : null;
    for (long i = 0; i < n; i++) {
      byte[] hash = r.readBytes();
      if (hash.length != 32) {
        throw new IllegalStateException(
            "LeiosFetch transaction id must be exactly 32 bytes, got " + hash.length);
      }
      if (frozen && !seen.add(com.zw3rk.bean.crypto.BytesKey.of(hash))) {
        throw new IllegalStateException("LeiosFetch EB names a transaction twice");
      }
      long size = r.readUInt();
      if (size < 0 || size > 0xFFFF_FFFFL) {
        throw new IllegalStateException(
            "LeiosFetch EB reference size out of Word32 range: " + size);
      }
      refs.add(new TxRef(hash, size));
    }
    return new Block(refs, new byte[0]);
  }

  /** {@link #readBlockBytes(DemoCbor, WireGeneration)} over the verbatim EB map bytes. */
  private static Block readBlockBytes(byte[] ebBytes, WireGeneration wire) {
    Block parsed = readBlockBytes(new DemoCbor(ebBytes), wire);
    return new Block(parsed.references(), ebBytes);
  }

  /** The {@code point, bitmaps, [* tx]} payload of {@code MsgLeiosBlockTxs}. */
  private static BlockTxs readBlockTxs(DemoCbor r, WireGeneration wire) {
    DemoPoint p = DemoPoint.decode(r);
    List<ChunkBitmap> bitmaps = decodeBitmaps(r, wire);
    long n = r.readArrayLen();
    requireDeclaredCount(n, wire.maxTxsPerEb(), "LeiosFetch transaction");
    List<byte[]> txs = new BlockTxs.DecodedTxs((int) Math.min(n, 1 << 16));
    for (long i = 0; i < n; i++) {
      txs.add(r.readBytes()); // tx = bytes(raw cbor)
    }
    return new BlockTxs(p, bitmaps, txs);
  }

  /** {@code wire}'s EB reference range, on the encode side. */
  private static void requireReferenceCount(int count, WireGeneration wire) {
    requireCollectionSize(count, wire.maxTxsPerEb(), "LeiosFetch EB reference");
    if (count < wire.minTxsPerEb()) {
      throw new IllegalArgumentException(
          "LeiosFetch EB reference count "
              + count
              + " not in ["
              + wire.minTxsPerEb()
              + ", "
              + wire.maxTxsPerEb()
              + "]");
    }
  }

  /**
   * {@code wire}'s per-message byte limit: W41's {@code byteLimitsLeiosFetch} ({@code 5cc95f4c}
   * {@code LeiosDemoOnlyTestFetch.hs:234-246}) bounds {@code MsgLeiosBlock} and {@code
   * MsgLeiosBlockTxs}; W36 sets none here.
   */
  private static void requireMessageBytes(DemoLeiosFetch message, int bytes, WireGeneration wire) {
    int cap =
        switch (message) {
          case Block ignored -> wire.maxBlockMessageBytes();
          case BlockTxs ignored -> wire.maxBlockTxsMessageBytes();
          default -> LeiosResourceLimits.NO_MESSAGE_BYTE_CAP;
        };
    if (bytes > cap) {
      throw new IllegalStateException(
          "LeiosFetch "
              + message.getClass().getSimpleName()
              + " message of "
              + bytes
              + " bytes exceeds the "
              + wire
              + " limit of "
              + cap);
    }
  }

  /**
   * Encode TxBitmaps as an indefinite CBOR map. Chunk indices stay {@code word16} on every wire;
   * values are {@code word64} before W49 and the frozen 8-byte bitstring from W49 ({@code
   * txs_bitmap = {+ uint .size 2 => bytes .size 8}}, leiosfetch.cddl; consensus #2541). The map
   * stays indefinite-length, exactly as upstream's {@code encodeCbor} writes it.
   */
  private static void encodeBitmaps(CborWriter w, List<ChunkBitmap> bitmaps, WireGeneration wire) {
    validateBitmaps(bitmaps, wire.maxBitmapEntries());
    boolean frozen = wire.atLeast(WireGeneration.W49);
    w.beginIndefiniteMap();
    for (ChunkBitmap cb : bitmaps) {
      w.writeUInt(cb.chunk());
      if (frozen) {
        w.writeBytes(bitmapToBytes(cb.bitmap()));
      } else {
        w.writeUInt(cb.bitmap());
      }
    }
    w.writeBreak();
  }

  /** A chunk bitmap as the frozen 8 raw bytes, MSB-first (bit 63-j names offset chunk*64+j). */
  static byte[] bitmapToBytes(long bitmap) {
    byte[] out = new byte[8];
    for (int i = 0; i < 8; i++) {
      out[i] = (byte) (bitmap >>> (56 - 8 * i));
    }
    return out;
  }

  /** The inverse of {@link #bitmapToBytes}: exactly 8 bytes, big-endian. */
  static long bitmapFromBytes(byte[] bytes) {
    if (bytes.length != 8) {
      throw new IllegalStateException(
          "LeiosFetch bitmap chunk must be 8 bytes, got " + bytes.length);
    }
    long bitmap = 0;
    for (byte b : bytes) {
      bitmap = (bitmap << 8) | (b & 0xFFL);
    }
    return bitmap;
  }

  /**
   * Decode an indefinite (or definite) TxBitmaps map in {@code wire}'s domain: {@code { word16 =>
   * word64 }} before W49, {@code { word16 => bytes .size 8 }} from W49 (both map framings are
   * accepted on every wire, as upstream's {@code decodeCbor} accepts both). W49 additionally
   * refuses the empty map: a request MUST name at least one transaction offset.
   */
  private static List<ChunkBitmap> decodeBitmaps(DemoCbor r, WireGeneration wire) {
    int maxEntries = wire.maxBitmapEntries();
    boolean frozen = wire.atLeast(WireGeneration.W49);
    List<ChunkBitmap> out = new ArrayList<>();
    long n = r.readMapLen();
    if (n < 0) { // indefinite
      while (!r.tryBreak()) {
        if (out.size() >= maxEntries) {
          throw new IllegalStateException(
              "LeiosFetch bitmap limit exceeded: more than " + maxEntries);
        }
        addValidatedBitmap(
            out, Math.toIntExact(r.readUInt()), readBitmapValue(r, frozen), maxEntries);
      }
    } else {
      requireDeclaredCount(n, maxEntries, "LeiosFetch bitmap");
      for (long i = 0; i < n; i++) {
        addValidatedBitmap(
            out, Math.toIntExact(r.readUInt()), readBitmapValue(r, frozen), maxEntries);
      }
    }
    if (frozen && out.isEmpty()) {
      // leiosfetch.cddl: 'txs_bitmap' MUST name at least one transaction offset (upstream
      // decodeCbor's NoEntries for the empty map).
      throw new IllegalStateException("LeiosFetch bitmap must name at least one chunk");
    }
    if (frozen) {
      requireNoPaddingBits(out, wire.maxTxsPerEb());
    }
    return out;
  }

  /**
   * Upstream {@code SparseBitmap.decodeCbor} checks the final chunk at its remaining width,
   * including that its padding bits are clear: a bit naming an index at or past {@code maxTxs}
   * refuses the request. Bit {@code b} (0 = LSB) of chunk {@code c} names index {@code c * 64 + 63
   * - b}, so the low {@code 64 - valid} bits must be zero once fewer than 64 indices remain.
   */
  private static void requireNoPaddingBits(List<ChunkBitmap> bitmaps, int maxTxs) {
    for (ChunkBitmap cb : bitmaps) {
      long valid = (long) maxTxs - (long) cb.chunk() * 64L;
      if (valid <= 0 || (valid < 64 && (cb.bitmap() & ((1L << (64 - valid)) - 1L)) != 0)) {
        throw new IllegalStateException(
            "LeiosFetch bitmap chunk " + cb.chunk() + " names an index past " + maxTxs);
      }
    }
  }

  /** One bitmap value: a {@code word64} uint before W49, an 8-byte bitstring from W49. */
  private static long readBitmapValue(DemoCbor r, boolean frozen) {
    return frozen ? bitmapFromBytes(r.readBytes()) : r.readUInt();
  }

  private static void requireDeclaredCount(long count, int max, String label) {
    if (count < 0 || count > max) {
      throw new IllegalStateException(label + " limit exceeded: " + count + " > " + max);
    }
  }

  private static void requireCollectionSize(int count, int max, String label) {
    if (count < 0 || count > max) {
      throw new IllegalArgumentException(label + " limit exceeded: " + count + " > " + max);
    }
  }

  private static void addValidatedBitmap(
      List<ChunkBitmap> out, int chunk, long bitmap, int maxEntries) {
    validateBitmap(out.isEmpty() ? -1 : out.getLast().chunk(), chunk, bitmap, maxEntries);
    out.add(new ChunkBitmap(chunk, bitmap));
  }

  /** At most {@code maxEntries} nonzero bitmaps, chunks strictly ascending and below it. */
  private static void validateBitmaps(List<ChunkBitmap> bitmaps, int maxEntries) {
    requireCollectionSize(bitmaps.size(), maxEntries, "LeiosFetch bitmap");
    int previous = -1;
    for (ChunkBitmap bitmap : bitmaps) {
      validateBitmap(previous, bitmap.chunk(), bitmap.bitmap(), maxEntries);
      previous = bitmap.chunk();
    }
  }

  private static void validateBitmap(int previous, int chunk, long bitmap, int maxEntries) {
    int maxChunk = maxEntries - 1;
    if (bitmap == 0) {
      throw new IllegalStateException("LeiosFetch bitmap must be nonzero");
    }
    if (chunk < 0 || chunk > maxChunk) {
      throw new IllegalStateException(
          "LeiosFetch bitmap chunk limit exceeded: " + chunk + " > " + maxChunk);
    }
    if (chunk <= previous) {
      throw new IllegalStateException("LeiosFetch bitmap chunks must be strictly ascending");
    }
  }
}
