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
 * Codec for the BlockFetch mini-protocol (id 3). Verified against
 * block-fetch.cddl:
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

  public static BlockFetchMessage decode(CborReader r) {
    r.readArrayHeader();
    long tag = r.readUInt();
    return switch ((int) tag) {
      case 2 -> new BlockFetchMessage.StartBatch();
      case 3 -> new BlockFetchMessage.NoBlocks();
      // Capture the block item verbatim (may be tag-24-wrapped or bare).
      case 4 -> new BlockFetchMessage.Block(r.readRawItem().toArray(ValueLayout.JAVA_BYTE));
      case 5 -> new BlockFetchMessage.BatchDone();
      default -> throw new ProtocolException("unexpected BlockFetch message tag " + tag);
    };
  }
}
