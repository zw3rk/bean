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
    // Single allocation: `[4, #6.24(bstr(block))]` — byte-identical to the writer path (tag 24 as
    // 0xD8 0x18, then the canonical byte-string head).
    int n = block.length;
    byte[] out = new byte[4 + uintSize(n) + n];
    out[0] = (byte) 0x82; // array(2)
    out[1] = (byte) MSG_BLOCK;
    out[2] = (byte) 0xD8; // tag(24)
    out[3] = (byte) 0x18;
    int pos = putBytesHead(out, 4, n);
    System.arraycopy(block, 0, out, pos, n);
    return out;
  }

  /** Canonical head size for the unsigned integer {@code v} (major type 0). */
  private static int uintSize(long v) {
    if (Long.compareUnsigned(v, 24L) < 0) {
      return 1;
    } else if (Long.compareUnsigned(v, 0xFFL) <= 0) {
      return 2;
    } else if (Long.compareUnsigned(v, 0xFFFFL) <= 0) {
      return 3;
    } else if (Long.compareUnsigned(v, 0xFFFFFFFFL) <= 0) {
      return 5;
    }
    return 9;
  }

  /**
   * Write the canonical byte-string head for {@code n} payload bytes (major type 2) at {@code pos};
   * returns the position after it.
   */
  private static int putBytesHead(byte[] out, int pos, int n) {
    long v = Integer.toUnsignedLong(n);
    if (Long.compareUnsigned(v, 24L) < 0) {
      out[pos] = (byte) (0x40 | v);
      return pos + 1;
    } else if (Long.compareUnsigned(v, 0xFFL) <= 0) {
      out[pos] = (byte) 0x58;
      out[pos + 1] = (byte) v;
      return pos + 2;
    } else if (Long.compareUnsigned(v, 0xFFFFL) <= 0) {
      out[pos] = (byte) 0x59;
      out[pos + 1] = (byte) (v >> 8);
      out[pos + 2] = (byte) v;
      return pos + 3;
    } else if (Long.compareUnsigned(v, 0xFFFFFFFFL) <= 0) {
      out[pos] = (byte) 0x5A;
      out[pos + 1] = (byte) (v >> 24);
      out[pos + 2] = (byte) (v >> 16);
      out[pos + 3] = (byte) (v >> 8);
      out[pos + 4] = (byte) v;
      return pos + 5;
    }
    out[pos] = (byte) 0x5B;
    out[pos + 1] = (byte) (v >> 56);
    out[pos + 2] = (byte) (v >> 48);
    out[pos + 3] = (byte) (v >> 40);
    out[pos + 4] = (byte) (v >> 32);
    out[pos + 5] = (byte) (v >> 24);
    out[pos + 6] = (byte) (v >> 16);
    out[pos + 7] = (byte) (v >> 8);
    out[pos + 8] = (byte) v;
    return pos + 9;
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
