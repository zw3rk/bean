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
package com.zw3rk.bean.index.utxorpc;

import com.zw3rk.bean.index.IndexPoint;
import com.zw3rk.bean.index.Match;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * Binary protobuf (de)serialization of the UtxoRPC {@code v1alpha} request/response messages
 * bean-index serves (ADR-0011 — the binary transport for {@link UtxoRpcServer}). Field numbers are
 * the canonical {@code utxorpc/spec} wire tags. Responses lean on the {@code native_bytes} escape
 * hatch (field&nbsp;1 of {@code AnyChainBlock}/{@code AnyUtxoData}) to carry raw chain CBOR without
 * modeling the Cardano sub-messages.
 *
 * <pre>
 *   BlockRef        { uint64 slot=1; bytes hash=2; uint64 height=3; }
 *   TxoRef          { bytes hash=1; uint32 index=2; }
 *   AnyChainBlock   { bytes native_bytes=1; }            // raw era-tagged block CBOR
 *   AnyUtxoData     { bytes native_bytes=1; TxoRef txo_ref=2; }
 *   ReadTipResponse { BlockRef tip=1; }
 *   ReadUtxosRequest{ repeated TxoRef keys=1; }
 *   ReadUtxosResponse  { repeated AnyUtxoData items=1; }
 *   FetchBlockRequest  { repeated BlockRef ref=1; }
 *   FetchBlockResponse { repeated AnyChainBlock block=1; }
 *   DumpHistoryRequest { BlockRef start_token=2; uint32 max_items=3; } // note: no field 1
 *   DumpHistoryResponse{ repeated AnyChainBlock block=1; }
 * </pre>
 */
final class U5cProto {

  private U5cProto() {}

  // ---- requests ------------------------------------------------------------

  /** Decode {@code ReadUtxosRequest.keys} into txo refs. */
  static List<U5cTxoRef> decodeReadUtxosRequest(byte[] body) {
    List<U5cTxoRef> refs = new ArrayList<>();
    Protobuf.Reader r = new Protobuf.Reader(body);
    while (r.hasMore()) {
      long key = r.key();
      if (field(key) == 1 && wire(key) == 2) {
        refs.add(decodeTxoRef(r.lenBytes()));
      } else {
        r.skip(wire(key));
      }
    }
    return refs;
  }

  private static U5cTxoRef decodeTxoRef(byte[] body) {
    byte[] hash = new byte[0];
    long index = 0;
    Protobuf.Reader r = new Protobuf.Reader(body);
    while (r.hasMore()) {
      long key = r.key();
      if (field(key) == 1 && wire(key) == 2) {
        hash = r.lenBytes();
      } else if (field(key) == 2 && wire(key) == 0) {
        index = r.varint();
      } else {
        r.skip(wire(key));
      }
    }
    return new U5cTxoRef(hash, index);
  }

  /** Decode the block hashes from {@code FetchBlockRequest.ref} (repeated {@code BlockRef}). */
  static List<byte[]> decodeFetchBlockHashes(byte[] body) {
    List<byte[]> hashes = new ArrayList<>();
    Protobuf.Reader r = new Protobuf.Reader(body);
    while (r.hasMore()) {
      long key = r.key();
      if (field(key) == 1 && wire(key) == 2) {
        byte[] hash = blockRefHash(r.lenBytes());
        if (hash.length > 0) {
          hashes.add(hash);
        }
      } else {
        r.skip(wire(key));
      }
    }
    return hashes;
  }

  /** Decode {@code DumpHistoryRequest}: returns {@code [startHeight, maxItems]} (defaults 0, 0). */
  static long[] decodeDumpHistoryRequest(byte[] body) {
    long startHeight = 0;
    long maxItems = 0;
    Protobuf.Reader r = new Protobuf.Reader(body);
    while (r.hasMore()) {
      long key = r.key();
      if (field(key) == 2 && wire(key) == 2) { // start_token (BlockRef)
        startHeight = blockRefHeight(r.lenBytes());
      } else if (field(key) == 3 && wire(key) == 0) { // max_items
        maxItems = r.varint();
      } else {
        r.skip(wire(key));
      }
    }
    return new long[] {startHeight, maxItems};
  }

  private static byte[] blockRefHash(byte[] body) {
    byte[] hash = new byte[0];
    Protobuf.Reader r = new Protobuf.Reader(body);
    while (r.hasMore()) {
      long key = r.key();
      if (field(key) == 2 && wire(key) == 2) {
        hash = r.lenBytes();
      } else {
        r.skip(wire(key));
      }
    }
    return hash;
  }

  private static long blockRefHeight(byte[] body) {
    long height = 0;
    Protobuf.Reader r = new Protobuf.Reader(body);
    while (r.hasMore()) {
      long key = r.key();
      if (field(key) == 3 && wire(key) == 0) {
        height = r.varint();
      } else {
        r.skip(wire(key));
      }
    }
    return height;
  }

  // ---- responses -----------------------------------------------------------

  /** {@code ReadTipResponse { BlockRef tip = 1 }}. */
  static byte[] encodeReadTipResponse(Optional<IndexPoint> tip) {
    Protobuf msg = new Protobuf();
    tip.ifPresent(
        t -> msg.message(1, new Protobuf().varint(1, t.slot()).bytes(2, t.hash()).toByteArray()));
    return msg.toByteArray();
  }

  /**
   * {@code ReadUtxosResponse { repeated AnyUtxoData items = 1 }} — each carries its {@code
   * txo_ref}.
   */
  static byte[] encodeReadUtxosResponse(List<Match> matches) {
    Protobuf msg = new Protobuf();
    for (Match m : matches) {
      byte[] txoRef =
          new Protobuf().bytes(1, m.ref().txId()).varint(2, m.ref().index()).toByteArray();
      byte[] anyUtxo = new Protobuf().message(2, txoRef).toByteArray();
      msg.message(1, anyUtxo);
    }
    return msg.toByteArray();
  }

  /**
   * {@code FetchBlockResponse}/{@code DumpHistoryResponse { repeated AnyChainBlock block = 1 }} —
   * each block's raw era-tagged CBOR in {@code AnyChainBlock.native_bytes}.
   */
  static byte[] encodeBlockListResponse(List<byte[]> rawBlocks) {
    Protobuf msg = new Protobuf();
    for (byte[] block : rawBlocks) {
      msg.message(
          1, new Protobuf().bytes(1, block).toByteArray()); // AnyChainBlock { native_bytes = 1 }
    }
    return msg.toByteArray();
  }

  private static int field(long key) {
    return (int) (key >>> 3);
  }

  private static int wire(long key) {
    return (int) (key & 7);
  }
}
