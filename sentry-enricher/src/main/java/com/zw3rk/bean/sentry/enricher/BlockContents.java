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
package com.zw3rk.bean.sentry.enricher;

import java.util.List;

/**
 * The decoded contents of one captured block: the tx-ids it contains (the join key linking a block
 * to its transactions) and the structural facts the lightweight edge left blank ({@code tx_count}).
 * All hashes are lower-case hex. Rendered to {@code block_contents.jsonl}.
 *
 * @param blockHash the header hash (joins to {@code block_*_seen} events)
 * @param blockCborSha256 the content hash of the raw block (the object-store key)
 * @param slotNo the block's slot
 * @param blockNo the block height
 * @param txCount number of transactions
 * @param txIds the transaction ids, in block order
 */
public record BlockContents(
    String blockHash,
    String blockCborSha256,
    long slotNo,
    long blockNo,
    int txCount,
    List<String> txIds) {

  /** One JSON object on a line for {@code block_contents.jsonl} (hex fields need no escaping). */
  public String toJson() {
    StringBuilder b = new StringBuilder(128 + txIds.size() * 68);
    b.append("{\"block_hash\":\"").append(blockHash).append('"');
    b.append(",\"block_cbor_sha256\":\"").append(blockCborSha256).append('"');
    b.append(",\"slot_no\":").append(slotNo);
    b.append(",\"block_no\":").append(blockNo);
    b.append(",\"tx_count\":").append(txCount);
    b.append(",\"tx_ids\":[");
    for (int i = 0; i < txIds.size(); i++) {
      if (i > 0) {
        b.append(',');
      }
      b.append('"').append(txIds.get(i)).append('"');
    }
    return b.append("]}").toString();
  }
}
