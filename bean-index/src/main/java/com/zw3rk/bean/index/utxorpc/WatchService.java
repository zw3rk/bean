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
package com.zw3rk.bean.index.utxorpc;

import com.zw3rk.bean.index.Match;
import com.zw3rk.bean.index.Pattern;
import com.zw3rk.bean.index.QueryIndex;
import com.zw3rk.bean.index.ingest.ChainEvent;
import com.zw3rk.bean.index.ingest.ChainEventBus;
import com.zw3rk.bean.ledger.conway.api.LedgerIndexingProjection;
import java.util.Objects;
import java.util.function.Consumer;

/**
 * UtxoRPC {@code WatchService.WatchTx} (ADR-0011) — a reactive stream of newly-confirmed outputs
 * matching a {@link Pattern}, fed by the ingest {@link ChainEventBus}. On each rolled-forward block
 * it delivers that block's freshly-created outputs (resolved from the index, which has just applied
 * them) that match the predicate. The wire transport (gRPC server-stream / Connect) wraps this; the
 * matching + apply/undo semantics live here.
 */
public final class WatchService {

  private final QueryIndex index;
  private final ChainEventBus bus;

  public WatchService(QueryIndex index, ChainEventBus bus) {
    this.index = Objects.requireNonNull(index, "index");
    this.bus = Objects.requireNonNull(bus, "bus");
  }

  /**
   * Watch for created outputs matching {@code predicate}; {@code onMatch} is called per matching
   * output as blocks roll forward. The returned handle stops the watch when closed.
   */
  public AutoCloseable watchTx(Pattern predicate, Consumer<Match> onMatch) {
    Objects.requireNonNull(predicate, "predicate");
    Objects.requireNonNull(onMatch, "onMatch");
    return bus.subscribe(
        event -> {
          if (event instanceof ChainEvent.RollForward rollForward) {
            for (LedgerIndexingProjection.IndexingView transaction :
                rollForward.block().transactions()) {
              // index.createdBy(...) reads the index WITHOUT index.read(): safe only because bus
              // subscribers run synchronously on the single ingest/writer thread, after the write
              // lock is released and before the next apply — so no writer races this read. Depends
              // on
              // the single-writer + synchronous-publish invariant, not the read lock.
              for (Match m : index.createdBy(transaction.transaction().txId())) {
                if (predicate.matches(m)) {
                  onMatch.accept(m);
                }
              }
            }
          }
        });
  }
}
