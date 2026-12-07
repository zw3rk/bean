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
package com.zw3rk.bean.node.localclient;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.network.protocols.n2c.NodeToClientSession;
import java.lang.foreign.MemorySegment;
import java.nio.file.Path;
import java.util.HexFormat;

/**
 * Ask a running node for its tip over the Node-to-Client socket — the distribution's {@code
 * cardano-bean query-tip}, so a user (or a smoke test) can check a node without {@code
 * cardano-cli}.
 *
 * <p>It runs the N2C handshake and two LocalStateQuery top-level queries, {@code GetChainPoint}
 * ({@code [3]}) and {@code GetChainBlockNo} ({@code [2]}), against the volatile tip. Both are
 * served by {@link LocalStateQueryDispatcher} on every node mode, including {@code local-n2c},
 * which has no chain and answers the origin.
 *
 * <p>Usage: {@code NodeTipQueryMain --socket <path> [--magic <n>]} (default magic 2, Preview).
 * Prints one line, {@code N2C_TIP slot=<n> block=<n> hash=<hex>} or {@code N2C_TIP origin}, and
 * exits non-zero when the node cannot be reached or does not answer.
 */
public final class NodeTipQueryMain {

  private NodeTipQueryMain() {}

  /** The tip as the two queries report it; {@code slot < 0} is the origin. */
  record Tip(long slot, long blockNo, byte[] hash) {
    String line() {
      return slot < 0
          ? "N2C_TIP origin"
          : String.format(
              "N2C_TIP slot=%d block=%d hash=%s", slot, blockNo, HexFormat.of().formatHex(hash));
    }
  }

  public static void main(String[] args) throws Exception {
    Path socket = null;
    long magic = 2L;
    try {
      for (int i = 0; i < args.length; i++) {
        switch (args[i]) {
          case "--socket" -> socket = Path.of(value(args, ++i));
          case "--magic" -> magic = Long.parseLong(value(args, ++i));
          default -> throw new IllegalArgumentException("unknown argument: " + args[i]);
        }
      }
    } catch (IllegalArgumentException e) {
      // AD141: a trailing flag or a non-numeric magic is the usage error, not a stack trace.
      System.err.println("error: " + e.getMessage());
      socket = null;
    }
    if (socket == null) {
      System.err.println("usage: query-tip --socket PATH [--magic N]");
      System.exit(2);
      return;
    }
    System.out.println(query(socket, magic).line());
  }

  private static String value(String[] args, int i) {
    if (i >= args.length) {
      throw new IllegalArgumentException("missing value for " + args[args.length - 1]);
    }
    return args[i];
  }

  /**
   * Connect, query the chain point and block number, and close. The two replies come from two
   * queries; a tip that moves between them is a disagreement ({@link #decode}) and is asked again,
   * a few times, rather than reported as origin (AD140).
   */
  static Tip query(Path socket, long magic) throws Exception {
    try (NodeToClientSession session = NodeToClientSession.connect(socket, magic)) {
      IllegalStateException torn = null;
      for (int attempt = 0; attempt < 3; attempt++) {
        byte[] point = answer(session, new CborWriter().writeArrayHeader(1).writeUInt(3));
        byte[] blockNo = answer(session, new CborWriter().writeArrayHeader(1).writeUInt(2));
        try {
          return decode(point, blockNo);
        } catch (IllegalStateException e) {
          torn = e;
        }
      }
      throw torn;
    }
  }

  private static byte[] answer(NodeToClientSession session, CborWriter query) {
    return switch (session.query(query.toByteArray())) {
      case NodeToClientSession.QueryResult.Success success -> success.resultCbor();
      case NodeToClientSession.QueryResult.Failure failure ->
          throw new IllegalStateException(
              "the node did not answer the tip query: " + failure.stage() + " " + failure.code());
    };
  }

  /**
   * Decode {@code GetChainPoint} ({@code []} origin, else {@code [slot, hash]}) and {@code
   * GetChainBlockNo} ({@code [0]} origin, else {@code [1, blockNo]}).
   */
  static Tip decode(byte[] pointCbor, byte[] blockNoCbor) {
    CborReader point = new CborReader(MemorySegment.ofArray(pointCbor));
    long pointLen = point.readArrayHeader();
    CborReader blockNo = new CborReader(MemorySegment.ofArray(blockNoCbor));
    long blockLen = blockNo.readArrayHeader();
    long origin = blockNo.readUInt();
    if (pointLen == 0) {
      // AD140: origin only when the block-number reply says origin too ([0]); a tip that left
      // origin between the two queries answers [1, n] and is a disagreement, not origin.
      if (blockLen != 1 || origin != 0) {
        throw new IllegalStateException("malformed tip reply: the tip moved between the queries");
      }
      return new Tip(-1, -1, new byte[0]);
    }
    if (pointLen != 2 || blockLen != 2 || origin != 1) {
      throw new IllegalStateException("malformed tip reply");
    }
    long slot = point.readUInt();
    byte[] hash = point.readByteString().toArray(java.lang.foreign.ValueLayout.JAVA_BYTE);
    return new Tip(slot, blockNo.readUInt(), hash);
  }
}
