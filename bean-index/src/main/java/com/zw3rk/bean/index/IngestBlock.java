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

import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import java.util.List;
import java.util.Objects;

/**
 * One block handed to the index for folding (ADR-0011, Tier&nbsp;0 ingest): its hash-bearing
 * {@link IndexPoint} (slot + block hash — the resume checkpoint and rollback anchor), its block
 * number, and its already-decoded, validity-tagged transactions ({@link ConwayBlockBody}). The
 * ingest driver (chain-sync / ImmutableDb backfill) produces these; the fold is pure with respect
 * to the network, so it is exercised directly in tests from synthetic {@link
 * ConwayBlockBody.BlockTransaction}s.
 */
public record IngestBlock(
    IndexPoint point, long blockNo, List<ConwayBlockBody.BlockTransaction> transactions) {

  public IngestBlock {
    Objects.requireNonNull(point, "point");
    Objects.requireNonNull(transactions, "transactions");
    if (blockNo < 0) {
      throw new IllegalArgumentException("blockNo must be non-negative: " + blockNo);
    }
    transactions = List.copyOf(transactions);
  }

  /** Convenience: wrap a decoded block body. */
  public IngestBlock(IndexPoint point, long blockNo, ConwayBlockBody body) {
    this(point, blockNo, body.transactions());
  }

  public long slot() {
    return point.slot();
  }
}
