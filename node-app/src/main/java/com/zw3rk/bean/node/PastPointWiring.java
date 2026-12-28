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
import com.zw3rk.bean.consensus.utxo.MultiForkUtxoSink;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.node.localclient.LocalStateQueryDispatcher;
import com.zw3rk.bean.node.localclient.NodeQueryState;
import com.zw3rk.bean.node.localclient.PastPointMetrics;
import com.zw3rk.bean.node.localclient.PastPointResolver;
import com.zw3rk.bean.storage.ChainDb;
import java.util.OptionalLong;
import java.util.function.Supplier;

/**
 * HC21: bind the LocalStateQuery past-point resolver once the ledger and governance trackers, the
 * UTxO pin source and the adoption ordering lock exist (after the follow sinks are composed).
 * With {@code -Dcardano.bean.n2c.lsq.pastPoints} off the dispatcher keeps its tip-only acquire; the
 * resolver is bound only for the opt-in shadow ({@code -Dcardano.bean.n2c.lsq.pastPointShadow}).
 * With neither, nothing is bound and the ledger journal records no typed priors.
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
      int securityParamK,
      // S4c (fold-l0): null-safe LiveLedger supplier for past-point session reads (read at
      // acquire time, once FollowSinkStage has built it).
      java.util.function.Supplier<com.zw3rk.bean.consensus.ledger.LiveLedger> liveLedger) {
    // The adoption ordering lock, computed before every early return: snapshotForSession captures
    // (era, tip, parameters) under it on every posture (past points served, shadowed or off), so
    // the binding goes to the dispatcher unconditionally when a coordinator exists.
    PastPointResolver.AdoptionOrdering ordering =
        adoption instanceof AdoptionSinkCoordinator coordinator
            ? new PastPointResolver.AdoptionOrdering() {
              @Override
              public <T> T run(Supplier<T> action) {
                return coordinator.underOrderingLock(action);
              }
            }
            : PastPointResolver.AdoptionOrdering.NONE;
    if (queries != null) {
      queries.bindAdoptionOrdering(ordering);
    }
    // Fixed at boot: the journal's typed priors must agree with whether a resolver can ever pin.
    boolean serving = Boolean.getBoolean(LocalStateQueryDispatcher.PAST_POINTS_PROPERTY);
    boolean shadow = !serving && Boolean.getBoolean(LocalStateQueryDispatcher.SHADOW_PROPERTY);
    PastPointMetrics.register(
        serving ? "serving" : shadow ? "shadow" : "off",
        ledger == null ? () -> 0 : ledger::pinCountLockFree,
        ledger == null ? () -> 0L : ledger::pinOverlayEntriesLockFree,
        ledger == null ? () -> false : ledger::recordsTypedPriors,
        utxo == null ? () -> 0L : () -> utxo.pinCount(),
        utxo == null ? () -> 0L : utxo::pinLogEntries,
        utxo == null ? () -> 0L : utxo::pinLogBytes);
    // N2: seed the ORIGIN anchors on every from-genesis boot, independent of the past-point
    // posture. While nothing is settled the ORIGIN anchor lets the ENFORCE gate judge a
    // genesis-based fork (H2); with typed priors off the seed publishes only the anchor, so
    // retainedPoints() stays empty and no LSQ pin becomes possible. Must run before the
    // disableTypedPriors calls below: seeding reports whether the anchor is now Origin, which
    // is only true while typed priors are still on.
    if (utxo != null && utxo.atGenesis() && ledger != null && ledger.seedOriginAnchor()) {
      if (governance != null) {
        governance.seedPointStateAnchor(com.zw3rk.bean.ledger.conway.LedgerPoint.ORIGIN);
      }
      LOG.log(
          System.Logger.Level.INFO,
          "lsq: from genesis — Origin is the past-point window's anchor for the first k blocks");
    }
    if (!serving && !shadow) {
      // The default: no resolver, no shadow, no typed priors — LocalStateQuery and the ledger
      // journal cost what they did before HC21.
      if (ledger != null) {
        ledger.disableTypedPriors();
      }
      LOG.log(
          System.Logger.Level.INFO,
          "lsq: past-point acquires off, shadow off: no resolver bound, typed priors off; acquires"
              + " stay tip-only (-D"
              + LocalStateQueryDispatcher.SHADOW_PROPERTY
              + "=true to count, -D"
              + LocalStateQueryDispatcher.PAST_POINTS_PROPERTY
              + "=true to serve)");
      return;
    }
    if (queries == null || liveQueryState == null || ledger == null || utxo == null) {
      if (ledger != null) {
        ledger.disableTypedPriors(); // nothing can pin: the priors would only cost
      }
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
            () -> serving);
    // F3: the window's anchor must keep its UTxO handle through every settle. R3-1: the settle
    // stops at the anchor's slot, which is the chain store's durable tip whenever the chain store
    // does not lead the ledger (quiet, and at shutdown), so the settled checkpoints still key to
    // the UTxO frontier.
    // HC21 Origin: on a from-genesis boot before its first block the window's anchor is Origin
    // (seeded above for every posture, as upstream's LedgerDB starts anchored at the genesis
    // state — ouroboros-consensus 0ce94ef21 V2.hs:86-89), so ImmutableTip and SpecificPoint []
    // acquire the genesis state for the first k blocks.
    ledger.publishPastPointWindow(securityParamK);
    utxo.retainPastPointWindow(ledger::pastPointAnchorSlotLockFree);
    resolver.bindLiveEra(queries::currentEra);
    // S4c (fold-l0 §1.1: PastPointResolver:386 → viewAt(p).readCore).
    resolver.bindLiveLedger(liveLedger);
    queries.bindPastPoints(resolver);
    LOG.log(
        System.Logger.Level.INFO,
        "lsq: past-point resolver bound (k "
            + securityParamK
            + ", "
            + (serving
                ? "past-point acquires ON"
                : "past-point acquires off, shadow counting (bounded: a capture is released"
                    + " once the tip moves)")
            + ")");
  }
}
