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
package com.zw3rk.bean.index;

import java.util.Objects;

/**
 * Where a transaction landed: {@code tx-id -> {slot, blockNo, blockIndex}} (ADR-0011, Tier&nbsp;1).
 * Backs tx-by-id lookups and UtxoRPC {@code ReadTx} location queries.
 *
 * <p><b>The raw tx body is deliberately NOT retained</b> (ADR-0021 #127). A from-genesis fold would
 * otherwise hold every transaction's body on the Java heap — ~6&nbsp;GB at preprod scale, tens of
 * GB on mainnet — and nothing serves it (the entity API returns the location + the
 * produced/consumed outputs, never the body). If a raw-tx surface is ever wanted, fetch the body on
 * demand from the settled block store ({@code BlockStore}) by {@code (blockNo, blockIndex)} rather
 * than caching it.
 */
public record TxRecord(IndexPoint point, long blockNo, int blockIndex) {

  public TxRecord {
    Objects.requireNonNull(point, "point");
    if (blockNo < 0 || blockIndex < 0) {
      throw new IllegalArgumentException("blockNo/blockIndex must be non-negative");
    }
  }

  public long slot() {
    return point.slot();
  }
}
