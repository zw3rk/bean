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
import com.zw3rk.bean.network.protocols.leios.LeiosResourceLimits;
import java.util.ArrayList;
import java.util.Arrays;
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
 */
public sealed interface DemoLeiosFetch {

  /** Mux mini-protocol number on the testnet. */
  int MINI_PROTOCOL_ID = 19;

  /** Pinned upstream decoded-resource ceiling for one EB. */
  int MAX_BLOCK_REFERENCES = LeiosResourceLimits.MAX_TXS_PER_EB;

  /** Pinned upstream decoded-resource ceiling for one EB transaction reply. */
  int MAX_BLOCK_TRANSACTIONS = LeiosResourceLimits.MAX_TXS_PER_EB;

  /** Strictly ascending bitmap entries in the pinned upstream chunk domain. */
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
      requireCollectionSize(references.size(), MAX_BLOCK_REFERENCES, "LeiosFetch EB reference");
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
    CborWriter w = new CborWriter();
    w.writeMapHeader(references.size());
    for (TxRef r : references) {
      w.writeBytes(r.txHash());
      w.writeUInt(r.txSize()); // minimal width, matching cborg's wordMP
    }
    return w.toByteArray();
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
  private static long cborIntBytesSize(long n) {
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
      validateBitmaps(bitmaps);
      bitmaps = List.copyOf(bitmaps);
    }
  }

  /** {@code [3, point, bitmaps, [* tx]]} — the requested transactions (each raw tx CBOR bytes). */
  record BlockTxs(DemoPoint point, List<ChunkBitmap> bitmaps, List<byte[]> txs)
      implements DemoLeiosFetch {
    public BlockTxs {
      validateBitmaps(bitmaps);
      requireCollectionSize(txs.size(), MAX_BLOCK_TRANSACTIONS, "LeiosFetch transaction");
      bitmaps = List.copyOf(bitmaps);
      List<byte[]> copy = new ArrayList<>(txs.size());
      for (byte[] t : txs) {
        copy.add(t.clone());
      }
      txs = List.copyOf(copy);
    }
  }

  /** {@code [9]} — end the protocol. */
  record Done() implements DemoLeiosFetch {}

  /** Select transaction indices {@code 0 .. count-1} for download (MSB-first within each chunk). */
  static List<ChunkBitmap> selectFirst(int count) {
    requireCollectionSize(count, MAX_BLOCK_TRANSACTIONS, "LeiosFetch transaction selection");
    List<ChunkBitmap> out = new ArrayList<>();
    for (int chunk = 0; chunk * 64 < count; chunk++) {
      int base = chunk * 64;
      long bitmap = 0;
      for (int j = 0; j < 64 && base + j < count; j++) {
        bitmap |= 1L << (63 - j); // MSB-first: index base+j is bit 63-j
      }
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
    java.util.TreeMap<Integer, Long> chunks = new java.util.TreeMap<>();
    for (int index : indices) {
      if (index < 0 || index >= MAX_BLOCK_TRANSACTIONS) {
        throw new IllegalArgumentException(
            "tx index must be in [0," + MAX_BLOCK_TRANSACTIONS + "): " + index);
      }
      chunks.merge(index >>> 6, 1L << (63 - (index & 63)), (a, b) -> a | b);
    }
    List<ChunkBitmap> out = new ArrayList<>(chunks.size());
    for (var e : chunks.entrySet()) {
      out.add(new ChunkBitmap(e.getKey(), e.getValue()));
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
    validateBitmaps(bitmaps);
    List<Integer> indices = new ArrayList<>();
    for (ChunkBitmap cb : bitmaps) {
      for (int j = 0; j < 64; j++) {
        if (((cb.bitmap() >>> (63 - j)) & 1L) != 0) {
          indices.add(cb.chunk() * 64 + j);
        }
      }
    }
    return indices;
  }

  default byte[] encode() {
    CborWriter w = new CborWriter();
    switch (this) {
      case BlockRequest m -> {
        w.writeArrayHeader(2).writeUInt(0);
        m.point().encode(w);
      }
      case Block m -> {
        w.writeArrayHeader(2).writeUInt(1);
        w.writeEncoded(m.ebBytes()); // verbatim eb map — preserves the hashable bytes
      }
      case BlockTxsRequest m -> {
        w.writeArrayHeader(3).writeUInt(2);
        m.point().encode(w);
        encodeBitmaps(w, m.bitmaps());
      }
      case BlockTxs m -> {
        w.writeArrayHeader(4).writeUInt(3);
        m.point().encode(w);
        encodeBitmaps(w, m.bitmaps());
        w.writeArrayHeader(m.txs().size());
        for (byte[] tx : m.txs()) {
          w.writeBytes(tx); // tx = bytes(raw cbor) — cbor-in-cbor
        }
      }
      case Done ignored -> w.writeArrayHeader(1).writeUInt(9);
    }
    return w.toByteArray();
  }

  static DemoLeiosFetch decode(byte[] bytes) {
    return decode(new DemoCbor(bytes));
  }

  static DemoLeiosFetch decode(DemoCbor r) {
    r.readArrayLen();
    int key = Math.toIntExact(r.readUInt());
    return switch (key) {
      case 0 -> new BlockRequest(DemoPoint.decode(r));
      case 1 -> {
        int ebStart = r.position(); // capture the verbatim eb-map bytes for hashing
        long n = r.readMapLen(); // eb = map { txHash => size }
        requireDeclaredCount(n, MAX_BLOCK_REFERENCES, "LeiosFetch EB reference");
        List<TxRef> refs = new ArrayList<>((int) Math.min(n, 1 << 16));
        for (long i = 0; i < n; i++) {
          byte[] hash = r.readBytes();
          if (hash.length != 32) {
            throw new IllegalStateException(
                "LeiosFetch transaction id must be exactly 32 bytes, got " + hash.length);
          }
          long size = r.readUInt();
          refs.add(new TxRef(hash, size));
        }
        yield new Block(refs, r.slice(ebStart, r.position()));
      }
      case 2 -> new BlockTxsRequest(DemoPoint.decode(r), decodeBitmaps(r));
      case 3 -> {
        DemoPoint p = DemoPoint.decode(r);
        List<ChunkBitmap> bitmaps = decodeBitmaps(r);
        long n = r.readArrayLen();
        requireDeclaredCount(n, MAX_BLOCK_TRANSACTIONS, "LeiosFetch transaction");
        List<byte[]> txs = new ArrayList<>((int) Math.min(n, 1 << 16));
        for (long i = 0; i < n; i++) {
          txs.add(r.readBytes()); // tx = bytes(raw cbor)
        }
        yield new BlockTxs(p, bitmaps, txs);
      }
      case 9 -> new Done();
      default -> throw new IllegalStateException("unexpected LeiosFetch key " + key);
    };
  }

  /** Encode TxBitmaps as an indefinite CBOR map {@code { word16 chunk => word64 bitmap }}. */
  private static void encodeBitmaps(CborWriter w, List<ChunkBitmap> bitmaps) {
    validateBitmaps(bitmaps);
    w.beginIndefiniteMap();
    for (ChunkBitmap cb : bitmaps) {
      w.writeUInt(cb.chunk()).writeUInt(cb.bitmap());
    }
    w.writeBreak();
  }

  /** Decode an indefinite (or definite) {@code { word16 => word64 }} TxBitmaps map. */
  private static List<ChunkBitmap> decodeBitmaps(DemoCbor r) {
    List<ChunkBitmap> out = new ArrayList<>();
    long n = r.readMapLen();
    if (n < 0) { // indefinite
      while (!r.tryBreak()) {
        if (out.size() >= MAX_BITMAPS) {
          throw new IllegalStateException(
              "LeiosFetch bitmap limit exceeded: more than " + MAX_BITMAPS);
        }
        addValidatedBitmap(out, Math.toIntExact(r.readUInt()), r.readUInt());
      }
    } else {
      requireDeclaredCount(n, MAX_BITMAPS, "LeiosFetch bitmap");
      for (long i = 0; i < n; i++) {
        addValidatedBitmap(out, Math.toIntExact(r.readUInt()), r.readUInt());
      }
    }
    return out;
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

  private static void addValidatedBitmap(List<ChunkBitmap> out, int chunk, long bitmap) {
    validateBitmap(out.isEmpty() ? -1 : out.getLast().chunk(), chunk, bitmap);
    out.add(new ChunkBitmap(chunk, bitmap));
  }

  private static void validateBitmaps(List<ChunkBitmap> bitmaps) {
    requireCollectionSize(bitmaps.size(), MAX_BITMAPS, "LeiosFetch bitmap");
    int previous = -1;
    for (ChunkBitmap bitmap : bitmaps) {
      validateBitmap(previous, bitmap.chunk(), bitmap.bitmap());
      previous = bitmap.chunk();
    }
  }

  private static void validateBitmap(int previous, int chunk, long bitmap) {
    if (bitmap == 0) {
      throw new IllegalStateException("LeiosFetch bitmap must be nonzero");
    }
    if (chunk < 0 || chunk > LeiosResourceLimits.MAX_BITMAP_CHUNK) {
      throw new IllegalStateException(
          "LeiosFetch bitmap chunk limit exceeded: "
              + chunk
              + " > "
              + LeiosResourceLimits.MAX_BITMAP_CHUNK);
    }
    if (chunk <= previous) {
      throw new IllegalStateException("LeiosFetch bitmap chunks must be strictly ascending");
    }
  }
}
