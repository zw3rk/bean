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
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.network.protocols.ProtocolException;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.ArrayList;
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
 * Transactions are addressed by their sequence index within the EB. The freshest-first fetch policy (M8.5) decides which outstanding offer to request next.
 *
 * <p><b>PIN-AT-BUILD (pre-freeze):</b> wire tags + mux id are bean's working convention (round-trip
 * tested). The real index requests use roaring-bitmap compression (digest §7); this uses a plain
 * index array for now. Re-pin against {@code ouroboros-network}.
 */
public sealed interface LeiosFetch {

  /** {@code [0, [*eb_hash]]} — request these EBs (with all the transactions they reference). */
  record MultiBlockRequest(List<byte[]> ebHashes) implements LeiosFetch {
    public MultiBlockRequest {
      ebHashes = copyOf(ebHashes);
    }
  }

  /** {@code [1, eb, [*tx]]} — one EB body and its referenced transactions (raw tx bytes). */
  record Block(EndorserBlock eb, List<byte[]> txs) implements LeiosFetch {
    public Block {
      txs = copyOf(txs);
    }
  }

  /** {@code [2]} — no more blocks for the multi-block request. */
  record NoMoreBlocks() implements LeiosFetch {}

  /** {@code [3, eb_hash, [*idx]]} — request specific transactions of an EB by sequence index. */
  record BlockTxsRequest(byte[] ebHash, List<Integer> indices) implements LeiosFetch {
    public BlockTxsRequest {
      ebHash = ebHash.clone();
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
    CborWriter w = new CborWriter();
    switch (this) {
      case MultiBlockRequest m -> {
        w.writeArrayHeader(2).writeUInt(0);
        writeByteList(w, m.ebHashes());
      }
      case Block m -> {
        w.writeArrayHeader(3).writeUInt(1);
        w.writeEncoded(m.eb().encode());
        writeByteList(w, m.txs());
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
        writeByteList(w, m.txs());
      }
      case Done ignored -> w.writeArrayHeader(1).writeUInt(5);
    }
    return w.toByteArray();
  }

  static LeiosFetch decode(byte[] bytes) {
    return decode(new CborReader(MemorySegment.ofArray(bytes)));
  }

  static LeiosFetch decode(CborReader r) {
    long n = r.readArrayHeader();
    int tag = (int) r.readUInt();
    return switch (tag) {
      case 0 -> requireArity(n, 2, new MultiBlockRequest(readByteList(r)));
      case 1 -> requireArity(n, 3, new Block(EndorserBlock.decode(r), readByteList(r)));
      case 2 -> requireArity(n, 1, new NoMoreBlocks());
      case 3 ->
          requireArity(
              n,
              3,
              new BlockTxsRequest(
                  r.readByteString().toArray(ValueLayout.JAVA_BYTE), readIntList(r)));
      case 4 -> requireArity(n, 2, new BlockTxs(readByteList(r)));
      case 5 -> requireArity(n, 1, new Done());
      default -> throw new ProtocolException("unexpected LeiosFetch tag " + tag);
    };
  }

  private static void writeByteList(CborWriter w, List<byte[]> items) {
    w.writeArrayHeader(items.size());
    for (byte[] b : items) {
      w.writeBytes(b);
    }
  }

  private static List<byte[]> readByteList(CborReader r) {
    long len = r.readArrayHeader();
    if (len < 0) {
      throw new CborException("indefinite-length list not supported in LeiosFetch");
    }
    List<byte[]> out = new ArrayList<>((int) Math.min(len, 1 << 16));
    for (long i = 0; i < len; i++) {
      out.add(r.readByteString().toArray(ValueLayout.JAVA_BYTE));
    }
    return out;
  }

  private static List<Integer> readIntList(CborReader r) {
    long len = r.readArrayHeader();
    if (len < 0) {
      throw new CborException("indefinite-length list not supported in LeiosFetch");
    }
    List<Integer> out = new ArrayList<>((int) Math.min(len, 1 << 16));
    for (long i = 0; i < len; i++) {
      out.add(Math.toIntExact(r.readUInt()));
    }
    return out;
  }

  private static List<byte[]> copyOf(List<byte[]> in) {
    List<byte[]> out = new ArrayList<>(in.size());
    for (byte[] b : in) {
      out.add(b.clone());
    }
    return List.copyOf(out);
  }

  private static LeiosFetch requireArity(long actual, long expected, LeiosFetch msg) {
    if (actual != expected) {
      throw new CborException("LeiosFetch arity " + actual + " != " + expected);
    }
    return msg;
  }
}
