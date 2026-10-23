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

import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.consensus.utxo.LiveUtxo;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.network.protocols.era.Era;
import com.zw3rk.bean.node.localclient.ChainNodeQueryState;
import com.zw3rk.bean.node.localclient.LocalStateQueryDispatcher;
import com.zw3rk.bean.node.localclient.NodeQueryState;
import com.zw3rk.bean.node.genesis.ShelleyGenesis;
import com.zw3rk.bean.node.localclient.SnapshotNodeQueryState;
import com.zw3rk.bean.node.relay.ChainDbChainReader;
import com.zw3rk.bean.storage.ChainDb;

/**
 * Node-to-client (N2C) query-dispatch wiring for {@link FullNodeMain}: the {@link
 * LocalStateQueryDispatcher} a {@code cardano-cli} talks to over the Unix socket, backed by the
 * snapshot-derived query state (real pparams + kept-current UTxO) or, on a snapshot-less net, the
 * chain-derived state serving {@code query utxo} from the same live overlay. Extracted verbatim
 * from the composition root (REUSE-3, 2026-07-13 deep review). The {@link
 * com.zw3rk.bean.node.localclient.NodeToClientServer} socket lifecycle stays in {@code
 * main()}'s try-with-resources; this builds only the query surface it serves.
 */
final class N2cWiring {
  private N2cWiring() {}

  /**
   * The N2C query surface. Exactly one of {@code snapshotQueryState} / {@code chainQueryState} is
   * non-null: the former with a loaded snapshot (it also feeds the governance + protocol-version
   * enactors in {@code main()}, hence its concrete type); the latter on the snapshot-less
   * (from-genesis / magic-164) path. Both are exposed as their concrete types so {@code main()} can
   * late-bind the live {@code LedgerStateTracker} into their staking queries (P1-a) once the
   * tracker is built. {@code queries} is the dispatcher handed to the NodeToClientServer.
   */
  record QueryDispatch(
      SnapshotNodeQueryState snapshotQueryState,
      ChainNodeQueryState chainQueryState,
      LocalStateQueryDispatcher queries) {}

  /**
   * Build the N2C query dispatcher. With a snapshot: serve tip/era/pparams/UTxO from the snapshot
   * state kept current by the follow loop. Snapshot-less (from-genesis, magic-164): serve {@code
   * query utxo} from the same live {@code snapshotUtxo} overlay the follow loop populates, with
   * tip/era chain-derived. The served era follows the chain tip (Dijkstra after the Conway→Dijkstra
   * fork) so a cardano-cli builds its tx in the current era the post-fork ledger accepts.
   */
  /**
   * As below, resolving {@code GetSystemStart} from the {@code SlotTime} magic table — correct for
   * the named public networks, and the historical behaviour for every other magic.
   */
  static QueryDispatch buildQueryDispatch(
      byte[] snapshotStateBytes,
      LiveUtxo snapshotUtxo,
      ChainDbChainReader reader,
      long magic,
      ChainDb chainDb) {
    return buildQueryDispatch(snapshotStateBytes, snapshotUtxo, reader, magic, chainDb, null);
  }

  static QueryDispatch buildQueryDispatch(
      byte[] snapshotStateBytes,
      LiveUtxo snapshotUtxo,
      ChainDbChainReader reader,
      long magic,
      ChainDb chainDb,
      Long systemStartMs) {
    return buildQueryDispatch(
        snapshotStateBytes, snapshotUtxo, reader, magic, chainDb, systemStartMs, null);
  }

  /**
   * WS91: as above, with an explicit genesis-derived {@code epochSchedule} override for a magic
   * {@link EpochSchedule#forMagic} does not name — see {@link
   * BootServices#n2cEpochSchedule}. {@code null} for the named public networks, where the per-magic
   * table is authoritative.
   */
  static QueryDispatch buildQueryDispatch(
      byte[] snapshotStateBytes,
      LiveUtxo snapshotUtxo,
      ChainDbChainReader reader,
      long magic,
      ChainDb chainDb,
      Long systemStartMs,
      EpochSchedule epochSchedule) {
    return buildQueryDispatch(
        snapshotStateBytes,
        snapshotUtxo,
        reader,
        magic,
        chainDb,
        systemStartMs,
        epochSchedule,
        null,
        null);
  }

  /**
   * As above, with the genesis forecast-horizon {@code safeFromTip} and Shelley slot length for a
   * magic the named tables do not cover ({@link BootServices#n2cSafeFromTip}).
   */
  static QueryDispatch buildQueryDispatch(
      byte[] snapshotStateBytes,
      LiveUtxo snapshotUtxo,
      ChainDbChainReader reader,
      long magic,
      ChainDb chainDb,
      Long systemStartMs,
      EpochSchedule epochSchedule,
      Long safeFromTipSlots,
      Long shelleySlotLengthMs) {
    return buildQueryDispatch(
        snapshotStateBytes,
        snapshotUtxo,
        reader,
        magic,
        chainDb,
        systemStartMs,
        epochSchedule,
        safeFromTipSlots,
        shelleySlotLengthMs,
        null);
  }

  /**
   * As above, with the loaded {@code shelley-genesis.json} so the dispatcher answers {@code
   * GetGenesisConfig} from the file instead of the named-network table.
   */
  static QueryDispatch buildQueryDispatch(
      byte[] snapshotStateBytes,
      LiveUtxo snapshotUtxo,
      ChainDbChainReader reader,
      long magic,
      ChainDb chainDb,
      Long systemStartMs,
      EpochSchedule epochSchedule,
      Long safeFromTipSlots,
      Long shelleySlotLengthMs,
      ShelleyGenesis shelleyGenesis) {
    SnapshotNodeQueryState snapshotQueryState =
        snapshotStateBytes != null
            ? new SnapshotNodeQueryState(snapshotStateBytes, snapshotUtxo, reader)
            : null;
    // From-genesis (snapshot-less, magic-164) path: there is no snapshot state to re-serve real
    // protocol parameters from, but the off-heap UTxO overlay IS populated by the follow loop — so
    // serve `query utxo` from that same live `snapshotUtxo` instance (not a second one), instead of
    // the empty default a bare ChainNodeQueryState used to return. tip/era stay chain-derived. Its
    // staking queries (tags 10/16/17) stay empty until `main()` binds the LedgerStateTracker
    // (P1-a).
    ChainNodeQueryState chainQueryState =
        snapshotQueryState != null ? null : new ChainNodeQueryState(reader, snapshotUtxo);
    NodeQueryState queryState = snapshotQueryState != null ? snapshotQueryState : chainQueryState;
    LocalStateQueryDispatcher queries =
        new LocalStateQueryDispatcher(
            magic,
            queryState,
            // The served era follows the chain tip — Dijkstra after the Conway→Dijkstra fork — so a
            // cardano-cli builds its tx (and its pparams/utxo queries) in the current era, which
            // the
            // post-fork ledger accepts (a Conway-era tx would be rejected as a mismatch).
            // A-ERA-FORGE: the Conway default (empty chain, or an unknown era index the follower
            // never stores) is harmless: it only picks the era a client builds its tx in, and a
            // wrong one makes the mempool refuse that tx. Failing here would break every N2C query.
            () ->
                chainDb
                    .tip()
                    .flatMap(b -> BlockHeader.decode(b.header()).era())
                    .orElse(Era.CONWAY),
            // The genesis systemStart for a magic SlotTime's table does not name (magic-164
            // leios); null for the named public networks, where that table is authoritative.
            systemStartMs,
            // WS91: likewise the genesis-derived epoch schedule for a magic EpochSchedule's table
            // does not name; null for the named public networks.
            epochSchedule,
            safeFromTipSlots,
            shelleySlotLengthMs,
            shelleyGenesis);
    return new QueryDispatch(snapshotQueryState, chainQueryState, queries);
  }
}
