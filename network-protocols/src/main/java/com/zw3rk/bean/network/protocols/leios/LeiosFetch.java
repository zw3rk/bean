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
package com.zw3rk.bean.network.protocols.leios;

import com.zw3rk.bean.cbor.CborException;
import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborSegments;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.network.protocols.ProtocolException;
import java.lang.foreign.MemorySegment;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * The <b>LeiosFetch</b> mini-protocol (CIP-0164 §7): the request/response by which a consumer pulls
 * large payloads — EB bodies and the transactions they reference. Two request shapes:
 *
 * <pre>
 *   StIdle --MsgMultiBlockRequest([eb_hash])--&gt; StMultiBlock
 *   StMultiBlock --MsgBlock(eb, [tx])--&gt; StMultiBlock   (one per requested EB)
 *   StMultiBlock --MsgNoMoreBlocks--&gt; StIdle
 *   StIdle --MsgBlockTxsRequest(eb_hash, [idx])--&gt; StBlockTxs
 *   StBlockTxs --MsgBlockTxs([tx])--&gt; StIdle
 *   StIdle --MsgDone--&gt; StDone
 * </pre>
 *
 * Transactions are addressed by their sequence index within the EB. The freshest-first fetch policy
 * (M8.5) decides which outstanding offer to request next.
 *
 * <p><b>PIN-AT-BUILD (pre-freeze):</b> wire tags + mux id are bean's working convention (round-trip
 * tested). The real index requests use roaring-bitmap compression (digest §7); this uses a plain
 * index array for now. Re-pin against {@code ouroboros-network}.
 */
public sealed interface LeiosFetch {

  /** {@code [0, [*eb_hash]]} — request these EBs (with all the transactions they reference). */
  record MultiBlockRequest(List<byte[]> ebHashes) implements LeiosFetch {
    // NOTE (SEC-E-4): the elements are deliberately NOT length-checked here — the exact-cap
    // regression pins wire acceptance of arbitrary byte-strings (unknown hashes simply miss at
    // lookup). The declared-count gate above is the allocation bound; the fixed 32-byte EB hash
    // IS enforced on every other ebHash field (BlockOffer/BlockTxsOffer/BlockTxsRequest and the
    // announce/vote/cert codecs).
    public MultiBlockRequest {
      ebHashes = copyOf(ebHashes);
    }
  }

  /** {@code [1, eb, [*tx]]} — one EB body and its referenced transactions (raw tx bytes). */
  record Block(EndorserBlock eb, List<byte[]> txs) implements LeiosFetch {
    public Block {
      txs = copyOf(txs);
    }

    private static final class DecodedByteList extends ArrayList<byte[]> {
      DecodedByteList(int capacity) {
        super(capacity);
      }
    }
  }

  /** {@code [2]} — no more blocks for the multi-block request. */
  record NoMoreBlocks() implements LeiosFetch {}

  /** {@code [3, eb_hash, [*idx]]} — request specific transactions of an EB by sequence index. */
  record BlockTxsRequest(byte[] ebHash, List<Integer> indices) implements LeiosFetch {
    public BlockTxsRequest {
      ebHash = LeiosCbor.requireHash32(ebHash, "eb_hash").clone();
      indices = List.copyOf(indices);
    }

    /** WARNING: returns the internal array by reference; do not mutate. */
    @Override
    public byte[] ebHash() {
      return ebHash;
    }
  }

  /** {@code [4, [*tx]]} — the requested transactions (raw tx bytes). */
  record BlockTxs(List<byte[]> txs) implements LeiosFetch {
    public BlockTxs {
      txs = copyOf(txs);
    }
  }

  /** {@code [5]} — consumer ends the protocol. */
  record Done() implements LeiosFetch {}

  default byte[] encode() {
    CborWriter w = new CborWriter(encodeCapacity());
    switch (this) {
      case MultiBlockRequest m -> {
        w.writeArrayHeader(2).writeUInt(0);
        LeiosCbor.writeByteList(w, m.ebHashes());
      }
      case Block m -> {
        w.writeArrayHeader(3).writeUInt(1);
        m.eb().encodeTo(w);
        LeiosCbor.writeByteList(w, m.txs());
      }
      case NoMoreBlocks ignored -> w.writeArrayHeader(1).writeUInt(2);
      case BlockTxsRequest m -> {
        w.writeArrayHeader(3).writeUInt(3).writeBytes(m.ebHash());
        w.writeArrayHeader(m.indices().size());
        for (int i : m.indices()) {
          w.writeUInt(i);
        }
      }
      case BlockTxs m -> {
        w.writeArrayHeader(2).writeUInt(4);
        LeiosCbor.writeByteList(w, m.txs());
      }
      case Done ignored -> w.writeArrayHeader(1).writeUInt(5);
    }
    return w.toByteArray();
  }

  /** Pre-size the {@link #encode} writer so the byte-carrying shapes never regrow. */
  private int encodeCapacity() {
    return switch (this) {
      case MultiBlockRequest m -> 16 + m.ebHashes().size() * 40;
      case Block m -> {
        // The EB body re-encodes from its references (see EndorserBlock.encode): one 32-byte hash
        // plus its size head per reference.
        int total = 32 + 9 + m.eb().references().size() * 39;
        for (byte[] tx : m.txs()) {
          total += tx.length + 8;
        }
        yield total;
      }
      case NoMoreBlocks ignored -> 8;
      case BlockTxsRequest m -> 64 + m.indices().size() * 4;
      case BlockTxs m -> {
        int total = 16;
        for (byte[] tx : m.txs()) {
          total += tx.length + 8;
        }
        yield total;
      }
      case Done ignored -> 8;
    };
  }

  static LeiosFetch decode(byte[] bytes) {
    return decode(new CborReader(MemorySegment.ofArray(bytes)));
  }

  static LeiosFetch decode(CborReader r) {
    long n = r.readArrayHeader();
    long tagRaw = r.readUInt();
    if (Long.compareUnsigned(tagRaw, 5L) > 0) {
      throw new ProtocolException("unexpected LeiosFetch tag " + Long.toUnsignedString(tagRaw));
    }
    int tag = (int) tagRaw;
    return switch (tag) {
      case 0 -> LeiosCbor.requireArity(n, 2, "LeiosFetch", new MultiBlockRequest(readByteList(r)));
      case 1 ->
          // NET14-1: Block bodies arrive off the wire — reject empty reference maps here
          // (upstream decodeLeiosEb rejects n < 1). The lenient EndorserBlock.decode stays for
          // the encode∘decode round-trip pinned by LeiosCodecTest.emptyEndorserBlockRoundTrips.
          LeiosCbor.requireArity(
              n, 3, "LeiosFetch", new Block(EndorserBlock.decodeNonEmpty(r), readByteList(r)));
      case 2 -> LeiosCbor.requireArity(n, 1, "LeiosFetch", new NoMoreBlocks());
      case 3 ->
          LeiosCbor.requireArity(
              n,
              3,
              "LeiosFetch",
              new BlockTxsRequest(CborSegments.bytes(r.readByteString()), readIntList(r)));
      case 4 -> LeiosCbor.requireArity(n, 2, "LeiosFetch", new BlockTxs(readByteList(r)));
      case 5 -> LeiosCbor.requireArity(n, 1, "LeiosFetch", new Done());
      default -> throw new ProtocolException("unexpected LeiosFetch tag " + tag);
    };
  }

  private static List<byte[]> readByteList(CborReader r) {
    long len = requireDeclaredCount(r.readArrayHeader(), "byte-string");
    List<byte[]> out = new Block.DecodedByteList((int) len);
    for (long i = 0; i < len; i++) {
      out.add(CborSegments.bytes(r.readByteString()));
    }
    return out;
  }

  private static List<Integer> readIntList(CborReader r) {
    long len = requireDeclaredCount(r.readArrayHeader(), "index");
    List<Integer> out = new ArrayList<>((int) len);
    for (long i = 0; i < len; i++) {
      out.add(LeiosCbor.readBoundedUInt(r, LeiosCbor.MAX_LIST_ITEMS, "index"));
    }
    return out;
  }

  /**
   * Gate a <b>peer-declared</b> list count before it drives an allocation or a loop bound — the
   * same order {@link LeiosCbor#MAX_LIST_ITEMS} and {@link EndorserBlock#decode} use. Capping only
   * the {@link ArrayList}'s initial capacity and then looping over the declared count is not a
   * bound: a hostile upstream declares {@code N} huge and follows it with a stream of 1-byte empty
   * byte-strings / small uints, so the list grows to {@code N} entries anyway (~400 MB at 2^24).
   * Worse, {@link CborReader}-based {@code MuxChannel.receive} re-runs this decoder from the
   * message start on <em>every</em> arriving SDU, so the oversized list is rebuilt once per SDU —
   * O(n²) CPU — long before the 16 MiB channel reassembly cap tears the channel down. A negative
   * count is CBOR's indefinite-length marker, which this codec does not accept.
   */
  private static long requireDeclaredCount(long count, String field) {
    if (count < 0) {
      throw new CborException("indefinite-length " + field + " list not supported in LeiosFetch");
    }
    if (count > LeiosCbor.MAX_LIST_ITEMS) {
      throw new ProtocolException(
          "LeiosFetch " + field + " list too large: " + count + " > " + LeiosCbor.MAX_LIST_ITEMS);
    }
    return count;
  }

  /**
   * Encode {@code [4, [*txs]]} without constructing a {@link BlockTxs} (which deep-clones every
   * {@code byte[]}). The tx bytes are only read into the writer, never retained, so the clone is
   * pure cost here.
   */
  static byte[] encodeBlockTxs(List<byte[]> txs) {
    int total = 16;
    for (byte[] tx : txs) {
      total += tx.length + 8;
    }
    CborWriter w = new CborWriter(total);
    w.writeArrayHeader(2).writeUInt(4);
    LeiosCbor.writeByteList(w, txs);
    return w.toByteArray();
  }

  private static List<byte[]> copyOf(List<byte[]> in) {
    if (in instanceof Block.DecodedByteList) {
      return List.copyOf(in);
    }
    List<byte[]> out = new ArrayList<>(in.size());
    for (byte[] b : in) {
      out.add(b.clone());
    }
    // `out` is already a fresh, fully-owned list: wrap it instead of copying it a second time.
    return Collections.unmodifiableList(out);
  }
}
