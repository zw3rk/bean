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

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.network.protocols.ProtocolException;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.List;

/**
 * LeiosFetch request/response messages. The tx-index bitmap is deliberately opaque until the final
 * compressed bitmap encoding is pinned upstream.
 */
public sealed interface LeiosFetch {

  record MultiBlockRequest(List<byte[]> ebHashes) implements LeiosFetch {
    public MultiBlockRequest {
      ebHashes = LeiosCbor.copyHashList(ebHashes, "ebHashes");
    }

    @Override
    public List<byte[]> ebHashes() {
      return LeiosCbor.copyHashList(ebHashes, "ebHashes");
    }
  }

  record Block(EndorserBlock eb, List<byte[]> txs) implements LeiosFetch {
    public Block {
      txs = LeiosCbor.copyByteList(txs, "txs");
    }

    @Override
    public List<byte[]> txs() {
      return LeiosCbor.copyByteList(txs, "txs");
    }
  }

  record NoMoreBlocks() implements LeiosFetch {}

  record BlockTxsRequest(byte[] ebHash, byte[] txIndexesBitmap) implements LeiosFetch {
    public BlockTxsRequest {
      ebHash = LeiosCbor.requireHash32(ebHash, "ebHash");
      txIndexesBitmap = LeiosCbor.copyBytes(txIndexesBitmap, "txIndexesBitmap");
    }

    @Override
    public byte[] ebHash() {
      return ebHash.clone();
    }

    @Override
    public byte[] txIndexesBitmap() {
      return txIndexesBitmap.clone();
    }
  }

  record BlockTxs(List<byte[]> txs) implements LeiosFetch {
    public BlockTxs {
      txs = LeiosCbor.copyByteList(txs, "txs");
    }

    @Override
    public List<byte[]> txs() {
      return LeiosCbor.copyByteList(txs, "txs");
    }
  }

  record Done() implements LeiosFetch {}

  default byte[] encode() {
    CborWriter w = new CborWriter();
    switch (this) {
      case MultiBlockRequest request -> {
        w.writeArrayHeader(2).writeUInt(0);
        LeiosCbor.writeByteList(w, request.ebHashes());
      }
      case Block block -> {
        w.writeArrayHeader(3).writeUInt(1);
        w.writeEncoded(block.eb().encode());
        LeiosCbor.writeByteList(w, block.txs());
      }
      case NoMoreBlocks ignored -> w.writeArrayHeader(1).writeUInt(2);
      case BlockTxsRequest request ->
          w.writeArrayHeader(3)
              .writeUInt(3)
              .writeBytes(request.ebHash())
              .writeBytes(request.txIndexesBitmap());
      case BlockTxs txs -> {
        w.writeArrayHeader(2).writeUInt(4);
        LeiosCbor.writeByteList(w, txs.txs());
      }
      case Done ignored -> w.writeArrayHeader(1).writeUInt(5);
    }
    return w.toByteArray();
  }

  static LeiosFetch decode(byte[] bytes) {
    return decode(new CborReader(MemorySegment.ofArray(bytes)));
  }

  static LeiosFetch decode(CborReader r) {
    long arity = r.readArrayHeader();
    long tag = r.readUInt();
    return switch ((int) tag) {
      case 0 -> {
        LeiosCbor.requireArity(arity, 2, "MsgLeiosMultiBlockRequest");
        yield new MultiBlockRequest(LeiosCbor.readHashList(r, "ebHashes"));
      }
      case 1 -> {
        LeiosCbor.requireArity(arity, 3, "MsgLeiosBlock");
        yield new Block(EndorserBlock.decode(r), LeiosCbor.readByteList(r, "txs"));
      }
      case 2 -> {
        LeiosCbor.requireArity(arity, 1, "MsgLeiosNoMoreBlocks");
        yield new NoMoreBlocks();
      }
      case 3 -> {
        LeiosCbor.requireArity(arity, 3, "MsgLeiosBlockTxsRequest");
        yield new BlockTxsRequest(
            r.readByteString().toArray(ValueLayout.JAVA_BYTE),
            r.readByteString().toArray(ValueLayout.JAVA_BYTE));
      }
      case 4 -> {
        LeiosCbor.requireArity(arity, 2, "MsgLeiosBlockTxs");
        yield new BlockTxs(LeiosCbor.readByteList(r, "txs"));
      }
      case 5 -> {
        LeiosCbor.requireArity(arity, 1, "MsgDone");
        yield new Done();
      }
      default -> throw new ProtocolException("unexpected LeiosFetch tag " + tag);
    };
  }
}
