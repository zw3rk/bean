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
 * word64 bitmap }} where bit {@code j} of a chunk's bitmap selects tx index {@code chunk*64 + j}.
 * Decoded with the lenient {@link DemoCbor}; encoded with bean's canonical {@code CborWriter}.
 * PIN-AT-BUILD prototype wire; see {@code lode/research/leios/testnet-wire.md}.
 */
public sealed interface DemoLeiosFetch {

  /** Mux mini-protocol number on the testnet. */
  int MINI_PROTOCOL_ID = 19;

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
   * A TxBitmaps entry: a chunk index and its 64-bit selection bitmap (bit j ⇒ tx index chunk*64+j).
   */
  record ChunkBitmap(int chunk, long bitmap) {}

  /** {@code [0, point]} — request the EB body at this point. */
  record BlockRequest(DemoPoint point) implements DemoLeiosFetch {}

  /** {@code [1, { txHash => size }]} — the EB body: its ordered transaction references. */
  record Block(List<TxRef> references) implements DemoLeiosFetch {
    public Block {
      references = List.copyOf(references);
    }

    /** Total byte size of the referenced transactions. */
    public long totalTxBytes() {
      long sum = 0;
      for (TxRef r : references) {
        sum += r.txSize();
      }
      return sum;
    }
  }

  /** {@code [2, point, bitmaps]} — request the EB's transactions selected by {@code bitmaps}. */
  record BlockTxsRequest(DemoPoint point, List<ChunkBitmap> bitmaps) implements DemoLeiosFetch {
    public BlockTxsRequest {
      bitmaps = List.copyOf(bitmaps);
    }
  }

  /** {@code [3, point, bitmaps, [* tx]]} — the requested transactions (each raw tx CBOR bytes). */
  record BlockTxs(DemoPoint point, List<ChunkBitmap> bitmaps, List<byte[]> txs)
      implements DemoLeiosFetch {
    public BlockTxs {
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

  /** Select transaction indices {@code 0 .. count-1} for download (LSB-first within each chunk). */
  static List<ChunkBitmap> selectFirst(int count) {
    List<ChunkBitmap> out = new ArrayList<>();
    for (int chunk = 0; chunk * 64 < count; chunk++) {
      int base = chunk * 64;
      long bitmap = 0;
      for (int j = 0; j < 64 && base + j < count; j++) {
        bitmap |= 1L << j;
      }
      out.add(new ChunkBitmap(chunk, bitmap));
    }
    return out;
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
        w.writeMapHeader(m.references().size());
        for (TxRef r : m.references()) {
          w.writeBytes(r.txHash()).writeUInt(r.txSize());
        }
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
        long n = r.readMapLen(); // eb = map { txHash => size }
        List<TxRef> refs = new ArrayList<>((int) Math.min(n, 1 << 16));
        for (long i = 0; i < n; i++) {
          byte[] hash = r.readBytes();
          long size = r.readUInt();
          refs.add(new TxRef(hash, size));
        }
        yield new Block(refs);
      }
      case 2 -> new BlockTxsRequest(DemoPoint.decode(r), decodeBitmaps(r));
      case 3 -> {
        DemoPoint p = DemoPoint.decode(r);
        List<ChunkBitmap> bitmaps = decodeBitmaps(r);
        long n = r.readArrayLen();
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
        out.add(new ChunkBitmap(Math.toIntExact(r.readUInt()), r.readUInt()));
      }
    } else {
      for (long i = 0; i < n; i++) {
        out.add(new ChunkBitmap(Math.toIntExact(r.readUInt()), r.readUInt()));
      }
    }
    return out;
  }
}
