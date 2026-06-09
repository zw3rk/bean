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
package com.zw3rk.bean.wallet.node;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.network.mux.MuxChannel;
import com.zw3rk.bean.network.protocols.ProtocolException;
import com.zw3rk.bean.network.protocols.localstatequery.LocalStateQuery;
import com.zw3rk.bean.network.protocols.localstatequery.LocalStateQueryMessage;
import java.lang.foreign.MemorySegment;

/**
 * Stateful client for the LocalStateQuery mini-protocol (N2C protocol 7).
 * Supports multiple queries per Acquire cycle without sending Done prematurely.
 *
 * <p>Flow: acquire → (query → result → release → re-acquire)* → done
 */
public final class LocalStateQueryClient implements AutoCloseable {

  private final MuxChannel channel;

  public LocalStateQueryClient(MuxChannel channel) {
    this.channel = channel;
    acquire();
  }

  private void acquire() {
    channel.send(LocalStateQuery.acquireVolatileTip());
    System.out.println("[wallet] LocalStateQuery: sent Acquire, waiting for Acquired...");
    LocalStateQueryMessage msg = channel.receive(LocalStateQuery::decode);
    if (!(msg instanceof LocalStateQueryMessage.Acquired)) {
      throw new ProtocolException("expected Acquired, got " + msg);
    }
    System.out.println("[wallet] LocalStateQuery: got Acquired");
  }

  /**
   * Send a query and return the raw result bytes.
   * Re-acquires automatically if we were released.
   */
  public byte[] query(byte[] queryCbor) {
    System.out.printf("[wallet] LocalStateQuery: sending query (%d bytes)...%n", queryCbor.length);
    channel.send(LocalStateQuery.query(queryCbor));
    System.out.println("[wallet] LocalStateQuery: waiting for result...");
    LocalStateQueryMessage msg = channel.receive(LocalStateQuery::decode);
    System.out.printf("[wallet] LocalStateQuery: got %s%n", msg.getClass().getSimpleName());
    if (msg instanceof LocalStateQueryMessage.Failure f) {
      throw new ProtocolException("query failed: " + f.code());
    }
    if (!(msg instanceof LocalStateQueryMessage.Result r)) {
      throw new ProtocolException("expected Result, got " + msg);
    }
    byte[] resultCbor = r.resultCbor();
    System.out.printf("[wallet] LocalStateQuery: result %d bytes, releasing...%n", resultCbor.length);

    channel.send(LocalStateQuery.release());
    // Server does NOT reply to Release (goes back to Idle silently)
    System.out.println("[wallet] LocalStateQuery: released, re-acquiring...");
    acquire();
    return resultCbor;
  }

  @Override
  public void close() {
    // Release the current acquire (back to Idle) but do NOT send Done.
    // The server's LocalStateQuery handler stays alive, ready for the next Acquire.
    // The connection-level Mux.close() will tear down everything cleanly.
  }

  // --- Query builders ---

  public static byte[] getChainPointQuery() {
    return new CborWriter().writeArrayHeader(1).writeUInt(3).toByteArray();
  }

  public static byte[] getCurrentPParamsQuery() {
    return new CborWriter()
        .writeArrayHeader(2).writeUInt(0)
        .writeArrayHeader(2).writeUInt(0)
        .writeArrayHeader(2).writeUInt(6)
        .writeArrayHeader(1).writeUInt(3)
        .toByteArray();
  }

  public static byte[] getUtxoByAddressQuery(byte[] addrSetCbor) {
    return new CborWriter()
        .writeArrayHeader(2).writeUInt(0)
        .writeArrayHeader(2).writeUInt(0)
        .writeArrayHeader(2).writeUInt(6)
        .writeArrayHeader(2).writeUInt(6)
        .writeEncoded(addrSetCbor)
        .toByteArray();
  }
}
