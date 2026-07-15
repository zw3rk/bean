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
package com.zw3rk.bean.index.http;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.index.Fixtures;
import com.zw3rk.bean.index.InMemoryIndex;
import com.zw3rk.bean.index.cnt.CardanoAddress;
import org.junit.jupiter.api.Test;

/**
 * INDEX-5 (finding C5): the Ogmios {@code queryLedgerState/utxo} batch inputs ({@code addresses} /
 * {@code outputReferences}) are unbounded arrays. An unauthenticated caller could demand fan-out
 * over an arbitrarily large batch (each element a full index read), allocating hundreds of MB and
 * stalling the writer. The batch size is now capped; an over-cap batch is rejected with a clear
 * {@code -32602} error <b>before</b> any index work.
 */
final class OgmiosUtxoBatchCapTest {

  private static final int OVER_CAP = 1001; // one past OgmiosRpc.MAX_UTXO_QUERY_BATCH (1000)

  private static OgmiosRpc rpc() {
    return new OgmiosRpc(new InMemoryIndex(), null, null);
  }

  private static String utxoRequest(String arrayField, String element, int count) {
    StringBuilder sb = new StringBuilder(64 + count * 16);
    sb.append("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"queryLedgerState/utxo\",\"params\":{\"")
        .append(arrayField)
        .append("\":[");
    for (int i = 0; i < count; i++) {
      if (i > 0) {
        sb.append(',');
      }
      sb.append(element);
    }
    return sb.append("]}}").toString();
  }

  @Test
  void oversizedAddressBatchRejectedBeforeWork() {
    String addr = "\"" + CardanoAddress.toBech32(Fixtures.baseAddress(0x01, 0x02)) + "\"";
    String resp = rpc().handleRequest(utxoRequest("addresses", addr, OVER_CAP));
    assertTrue(resp.contains("-32602"), resp);
    assertTrue(resp.contains("addresses"), resp);
    assertTrue(resp.contains("exceeds"), resp);
  }

  @Test
  void oversizedOutputReferenceBatchRejectedBeforeWork() {
    String ref = "{\"transaction\":{\"id\":\"00\"},\"index\":0}";
    String resp = rpc().handleRequest(utxoRequest("outputReferences", ref, OVER_CAP));
    assertTrue(resp.contains("-32602"), resp);
    assertTrue(resp.contains("outputReferences"), resp);
    assertTrue(resp.contains("exceeds"), resp);
  }

  @Test
  void atCapAddressBatchServed() {
    String addr = "\"" + CardanoAddress.toBech32(Fixtures.baseAddress(0x03, 0x04)) + "\"";
    // Exactly MAX_UTXO_QUERY_BATCH is allowed; over an empty index the result is an empty utxo set.
    String resp = rpc().handleRequest(utxoRequest("addresses", addr, 1000));
    assertFalse(resp.contains("-32602"), resp);
    assertTrue(resp.contains("\"result\""), resp);
  }
}
