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
package com.zw3rk.bean.network.protocols.blockfetch;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.ProtocolException;
import com.zw3rk.bean.network.protocols.chainsync.ChainSync;
import java.lang.foreign.ValueLayout;

/**
 * Codec for the BlockFetch mini-protocol (id 3). Verified against block-fetch.cddl:
 *
 * <pre>
 *   msgRequestRange = [0, point, point]   ; inclusive range
 *   msgClientDone   = [1]
 *   msgStartBatch   = [2]
 *   msgNoBlocks     = [3]
 *   msgBlock        = [4, #6.24(bytes .cbor block)]
 *   msgBatchDone    = [5]
 * </pre>
 */
public final class BlockFetch {

  private BlockFetch() {}

  public static byte[] requestRange(Point from, Point to) {
    CborWriter w = new CborWriter();
    w.writeArrayHeader(3).writeUInt(0);
    ChainSync.writePoint(w, from);
    ChainSync.writePoint(w, to);
    return w.toByteArray();
  }

  public static byte[] clientDone() {
    return new CborWriter().writeArrayHeader(1).writeUInt(1).toByteArray();
  }

  // ----- encode (responder messages) -----

  public static byte[] startBatch() {
    return new CborWriter().writeArrayHeader(1).writeUInt(2).toByteArray();
  }

  public static byte[] noBlocks() {
    return new CborWriter().writeArrayHeader(1).writeUInt(3).toByteArray();
  }

  /** {@code block} is the era-tagged block bytes; sent wrapped as {@code #6.24(bytes)}. */
  public static byte[] block(byte[] block) {
    return new CborWriter().writeArrayHeader(2).writeUInt(4).writeCborInCbor(block).toByteArray();
  }

  public static byte[] batchDone() {
    return new CborWriter().writeArrayHeader(1).writeUInt(5).toByteArray();
  }

  // ----- decode (initiator requests, when we are the server) -----

  public static BlockFetchRequest decodeRequest(CborReader r) {
    long arity = r.readArrayHeader();
    long tag = r.readUInt();
    return switch ((int) tag) {
      case 0 -> {
        if (arity != 3) throw new ProtocolException(
            "RequestRange: expected arity 3, got " + arity);
        yield new BlockFetchRequest.RequestRange(ChainSync.readPoint(r), ChainSync.readPoint(r));
      }
      case 1 -> {
        if (arity != 1) throw new ProtocolException(
            "ClientDone: expected arity 1, got " + arity);
        yield new BlockFetchRequest.ClientDone();
      }
      default -> throw new ProtocolException("unexpected BlockFetch request tag " + tag);
    };
  }

  public static BlockFetchMessage decode(CborReader r) {
    long arity = r.readArrayHeader();
    long tag = r.readUInt();
    return switch ((int) tag) {
      case 2 -> {
        if (arity != 1) throw new ProtocolException(
            "StartBatch: expected arity 1, got " + arity);
        yield new BlockFetchMessage.StartBatch();
      }
      case 3 -> {
        if (arity != 1) throw new ProtocolException(
            "NoBlocks: expected arity 1, got " + arity);
        yield new BlockFetchMessage.NoBlocks();
      }
      case 4 -> {
        if (arity != 2) throw new ProtocolException(
            "Block: expected arity 2, got " + arity);
        yield new BlockFetchMessage.Block(r.readRawItem().toArray(ValueLayout.JAVA_BYTE));
      }
      case 5 -> {
        if (arity != 1) throw new ProtocolException(
            "BatchDone: expected arity 1, got " + arity);
        yield new BlockFetchMessage.BatchDone();
      }
      default -> throw new ProtocolException("unexpected BlockFetch message tag " + tag);
    };
  }
}
