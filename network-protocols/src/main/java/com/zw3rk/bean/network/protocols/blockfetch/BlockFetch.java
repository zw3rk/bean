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

  // BlockFetch message tags — the leading uint of each message array (mux mini-protocol 3). Named
  // here so the encoders and the decode switches share one definition.
  private static final int MSG_REQUEST_RANGE = 0;
  private static final int MSG_CLIENT_DONE = 1;
  private static final int MSG_START_BATCH = 2;
  private static final int MSG_NO_BLOCKS = 3;
  private static final int MSG_BLOCK = 4;
  private static final int MSG_BATCH_DONE = 5;

  public static byte[] requestRange(Point from, Point to) {
    CborWriter w = new CborWriter();
    w.writeArrayHeader(3).writeUInt(MSG_REQUEST_RANGE);
    ChainSync.writePoint(w, from);
    ChainSync.writePoint(w, to);
    return w.toByteArray();
  }

  public static byte[] clientDone() {
    return new CborWriter().writeArrayHeader(1).writeUInt(MSG_CLIENT_DONE).toByteArray();
  }

  // ----- encode (responder messages) -----

  public static byte[] startBatch() {
    return new CborWriter().writeArrayHeader(1).writeUInt(MSG_START_BATCH).toByteArray();
  }

  public static byte[] noBlocks() {
    return new CborWriter().writeArrayHeader(1).writeUInt(MSG_NO_BLOCKS).toByteArray();
  }

  /** {@code block} is the era-tagged block bytes; sent wrapped as {@code #6.24(bytes)}. */
  public static byte[] block(byte[] block) {
    // PERF-ALLOC-4-4: size for the array head + tag-24 wrapper + the block itself.
    return new CborWriter(block.length + 16)
        .writeArrayHeader(2)
        .writeUInt(MSG_BLOCK)
        .writeCborInCbor(block)
        .toByteArray();
  }

  public static byte[] batchDone() {
    return new CborWriter().writeArrayHeader(1).writeUInt(MSG_BATCH_DONE).toByteArray();
  }

  // ----- decode (initiator requests, when we are the server) -----

  public static BlockFetchRequest decodeRequest(CborReader r) {
    long arity = r.readArrayHeader();
    long tag = r.readUInt();
    // NET5-1: validate the 64-bit tag before narrowing: a tag >= 2^32 whose low 32 bits alias a
    // valid message must not truncate into dispatch.
    if (tag < 0 || tag > Integer.MAX_VALUE) {
      throw new ProtocolException(
          "unexpected BlockFetch request tag " + Long.toUnsignedString(tag));
    }
    return switch ((int) tag) {
      case MSG_REQUEST_RANGE -> {
        if (arity != 3) throw new ProtocolException("RequestRange: expected arity 3, got " + arity);
        yield new BlockFetchRequest.RequestRange(ChainSync.readPoint(r), ChainSync.readPoint(r));
      }
      case MSG_CLIENT_DONE -> {
        if (arity != 1) throw new ProtocolException("ClientDone: expected arity 1, got " + arity);
        yield new BlockFetchRequest.ClientDone();
      }
      default -> throw new ProtocolException("unexpected BlockFetch request tag " + tag);
    };
  }

  public static BlockFetchMessage decode(CborReader r) {
    long arity = r.readArrayHeader();
    long tag = r.readUInt();
    // NET5-1: validate the 64-bit tag before narrowing (see decodeRequest).
    if (tag < 0 || tag > Integer.MAX_VALUE) {
      throw new ProtocolException(
          "unexpected BlockFetch message tag " + Long.toUnsignedString(tag));
    }
    return switch ((int) tag) {
      case MSG_START_BATCH -> {
        if (arity != 1) throw new ProtocolException("StartBatch: expected arity 1, got " + arity);
        yield new BlockFetchMessage.StartBatch();
      }
      case MSG_NO_BLOCKS -> {
        if (arity != 1) throw new ProtocolException("NoBlocks: expected arity 1, got " + arity);
        yield new BlockFetchMessage.NoBlocks();
      }
      case MSG_BLOCK -> {
        if (arity != 2) throw new ProtocolException("Block: expected arity 2, got " + arity);
        yield new BlockFetchMessage.Block(r.readRawItem().toArray(ValueLayout.JAVA_BYTE));
      }
      case MSG_BATCH_DONE -> {
        if (arity != 1) throw new ProtocolException("BatchDone: expected arity 1, got " + arity);
        yield new BlockFetchMessage.BatchDone();
      }
      default -> throw new ProtocolException("unexpected BlockFetch message tag " + tag);
    };
  }
}
