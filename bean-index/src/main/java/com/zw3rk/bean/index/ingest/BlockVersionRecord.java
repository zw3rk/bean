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
package com.zw3rk.bean.index.ingest;

import com.zw3rk.bean.index.IngestBlock;
import java.util.HexFormat;

/**
 * One row for the ClickHouse {@code sentry.block_version} table (task #70): the protocol version
 * carried in every block header, plus the block's identity fields. The table is populated by
 * {@link BlockVersionBackfill} scanning the settled {@code ImmutableDb} in block order — the
 * sentry event stream is forward-only, so historical data can only be recovered this way.
 *
 * <p>The column naming ({@code protocol_major}, {@code issuer_vkey_hash}) deliberately mirrors
 * the live {@code sentry.block_header_seen} view so that a ClickHouse UNION / JOIN query can
 * combine both surfaces into a continuous per-block protocol-version timeline. See the comment
 * in {@code sentry.block_version} in {@code config/sentry-clickhouse/schema.sql}.
 *
 * <p>{@link #toJson()} renders the record as a JSONEachRow object whose keys match the schema
 * columns exactly (same quoting and escaping convention as {@link
 * com.zw3rk.bean.index.cnt.PoolDimFeed.PoolDimRecord#toJson()}).
 */
public record BlockVersionRecord(
    String network,
    long blockNo,
    long slotNo,
    int protocolMajor,
    int protocolMinor,
    String issuerVkeyHash, // hex, 56 chars — Blake2b-224 of the cold vkey == pool id
    String blockHash) {    // hex, 64 chars — the block's chain-sync Point hash

  private static final HexFormat HEX = HexFormat.of();

  /**
   * Project an {@link IngestBlock} into a {@code block_version} row for the given network.
   *
   * <p>The issuer pool id and block hash are already captured on the {@code IngestBlock}: the
   * issuer is the Blake2b-224 of the cold vkey (28 raw bytes → 56 hex chars), and the hash is
   * the chain-sync Point hash (32 bytes → 64 hex chars).
   */
  public static BlockVersionRecord from(IngestBlock block, String network) {
    return new BlockVersionRecord(
        network,
        block.blockNo(),
        block.slot(),
        block.protoMajor(),
        block.protoMinor(),
        HEX.formatHex(block.issuerPoolId()),
        HEX.formatHex(block.point().hash()));
  }

  /**
   * Render this row as a ClickHouse JSONEachRow object. Column keys match {@code
   * sentry.block_version} exactly — no extra fields, no omissions — so the row can be pushed
   * directly via {@code INSERT INTO sentry.block_version FORMAT JSONEachRow}.
   */
  public String toJson() {
    // Pre-size: a typical row is ~250 chars (two 56/64-char hex strings + numerics).
    StringBuilder b = new StringBuilder(280).append('{');
    field(b, "network", network).append(',');
    b.append("\"block_no\":").append(blockNo).append(',');
    b.append("\"slot_no\":").append(slotNo).append(',');
    b.append("\"protocol_major\":").append(protocolMajor).append(',');
    b.append("\"protocol_minor\":").append(protocolMinor).append(',');
    field(b, "issuer_vkey_hash", issuerVkeyHash).append(',');
    field(b, "block_hash", blockHash);
    return b.append('}').toString();
  }

  // ── helpers ────────────────────────────────────────────────────────────────────────────────

  private static StringBuilder field(StringBuilder b, String key, String value) {
    b.append('"').append(key).append("\":\"");
    for (int i = 0; i < value.length(); i++) {
      char c = value.charAt(i);
      switch (c) {
        case '"' -> b.append("\\\"");
        case '\\' -> b.append("\\\\");
        case '\n' -> b.append("\\n");
        case '\r' -> b.append("\\r");
        case '\t' -> b.append("\\t");
        default -> {
          if (c < 0x20) {
            b.append(String.format("\\u%04x", (int) c));
          } else {
            b.append(c);
          }
        }
      }
    }
    b.append('"');
    return b;
  }
}
