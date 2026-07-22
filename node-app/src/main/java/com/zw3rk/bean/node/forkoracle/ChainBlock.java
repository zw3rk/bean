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
package com.zw3rk.bean.node.forkoracle;

import java.util.Objects;

/**
 * One block observed by the sentry fleet's passive fork oracle, as reported by {@code GET
 * /v1/chain} — a single entry of the response's {@code blocks} array.
 *
 * <p>The oracle's window is bounded (typically the last few hundred slots); a {@link ChainBlock} is
 * only ever meaningful relative to the {@link ChainDag} built from the same fetch. {@code slot},
 * {@code blockNo}, and {@code firstSeenNs} arrive over the wire as JSON <b>strings</b> (they exceed
 * JS's safe-integer range) and are parsed with {@code Long.parseLong} by {@link SentryChainClient}
 * before this record is constructed — by the time a {@link ChainBlock} exists, every field is its
 * natural Java type.
 *
 * @param hash the block's hash (hex, no {@code 0x} prefix)
 * @param prevHash the predecessor block's hash — the DAG edge {@link ChainDag} walks
 * @param slot the slot number the block was forged in
 * @param blockNo the block's chain height
 * @param poolId the forging pool's issuer-vkey hash (28-byte hex)
 * @param firstSeenNs the first sentry-observed wall-clock timestamp, nanoseconds since epoch
 * @param sensors how many distinct sentries observed this block
 * @param bodySize the block body's byte size
 * @param ticker the forging pool's ticker, or {@code ""} if unknown
 * @param poolName the forging pool's display name, or {@code ""} if unknown
 */
public record ChainBlock(
    String hash,
    String prevHash,
    long slot,
    long blockNo,
    String poolId,
    long firstSeenNs,
    int sensors,
    long bodySize,
    String ticker,
    String poolName) {

  public ChainBlock {
    Objects.requireNonNull(hash, "hash");
    Objects.requireNonNull(prevHash, "prevHash");
    Objects.requireNonNull(poolId, "poolId");
    Objects.requireNonNull(ticker, "ticker");
    Objects.requireNonNull(poolName, "poolName");
  }
}
