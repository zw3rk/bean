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
package com.zw3rk.bean.node;

import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.consensus.runtime.GovernanceTracker;
import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.node.localclient.LocalStateQueryDispatcher;
import com.zw3rk.bean.node.localclient.NodeQueryState;
import com.zw3rk.bean.node.localclient.PastPointResolver;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.storage.ChainDb;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.function.Supplier;

/**
 * HC21: bind the LocalStateQuery past-point resolver once the ledger and governance trackers, the
 * UTxO pin source and the adoption ordering lock exist (after the follow sinks are composed).
 * With {@code -Dcardano.bean.n2c.lsq.pastPoints} off the dispatcher keeps its tip-only acquire and
 * runs the resolver only in the shadow.
 */
final class PastPointWiring {

  private static final System.Logger LOG = System.getLogger(PastPointWiring.class.getName());

  private PastPointWiring() {}

  static void bind(
      LocalStateQueryDispatcher queries,
      NodeQueryState liveQueryState,
      com.zw3rk.bean.network.protocols.ChainReader reader,
      LedgerStateTracker ledger,
      GovernanceTracker governance,
      MultiForkUtxoSink utxo,
      ChainDb chainDb,
      BlockSink adoption,
      int securityParamK) {
    if (queries == null || liveQueryState == null || ledger == null || utxo == null) {
      LOG.log(
          System.Logger.Level.INFO,
          "lsq: past-point acquires unavailable (no "
              + (queries == null
                  ? "dispatcher"
                  : liveQueryState == null
                      ? "query state"
                      : ledger == null ? "ledger tracker" : "UTxO pin source")
              + "); acquires stay tip-only");
      return;
    }
    PastPointResolver.AdoptionOrdering ordering =
        adoption instanceof AdoptionSinkCoordinator coordinator
            ? new PastPointResolver.AdoptionOrdering() {
              @Override
              public <T> T run(Supplier<T> action) {
                return coordinator.underOrderingLock(action);
              }
            }
            : PastPointResolver.AdoptionOrdering.NONE;
    PastPointResolver resolver =
        new PastPointResolver(
            ledger,
            governance,
            point ->
                utxo.pin(point)
                    .map(pin -> new PastPointResolver.PinnedUtxo(pin, pin::close)),
            liveQueryState,
            reader,
            point ->
                chainDb
                    .getHeader(point.hash())
                    .map(h -> OptionalLong.of(h.blockNo()))
                    .orElse(OptionalLong.empty()),
            point ->
                chainDb.getHeader(point.hash()).flatMap(h -> BlockHeader.decode(h.header()).era()),
            ordering,
            securityParamK,
            () -> Boolean.getBoolean(LocalStateQueryDispatcher.PAST_POINTS_PROPERTY));
    queries.bindPastPoints(resolver);
    LOG.log(
        System.Logger.Level.INFO,
        "lsq: past-point resolver bound (k "
            + securityParamK
            + ", "
            + (Boolean.getBoolean(LocalStateQueryDispatcher.PAST_POINTS_PROPERTY)
                ? "past-point acquires ON"
                : "past-point acquires off, shadow counting")
            + ")");
  }
}
