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
package com.zw3rk.bean.node.localclient;

import com.zw3rk.bean.network.protocols.Tip;
import java.util.Optional;

/**
 * The node state {@link LocalStateQueryDispatcher} serves a local client from — the seam between
 * the (era-independent) query wire format and where the answers come from. Every method has a
 * default that yields the genesis/empty answer of a fresh, unsynced node, so a stub node ({@code
 * LocalNodeMain}) needs no implementation; a chain-following / snapshot-loaded node ({@code
 * FullNodeMain}) overrides them with its real chain tip, protocol parameters and UTxO.
 *
 * <p>The CBOR each method returns is the <em>inner</em> result item (the dispatcher adds the
 * QueryIfCurrent {@code [1, …]} envelope where applicable).
 */
public interface NodeQueryState {

  /** A genesis/empty state — every answer is the unsynced default. */
  NodeQueryState GENESIS = new NodeQueryState() {};

  /** The current chain tip ({@code (slot, hash, blockNo)}), or empty at origin (genesis). */
  default Optional<Tip> tip() {
    return Optional.empty();
  }

  /**
   * The protocol-parameters CBOR item for {@code GetCurrentPParams}, or {@code null} to use the
   * dispatcher's built-in deployed-Conway default (a synced node returns its ledger's real
   * pparams).
   */
  default byte[] protocolParametersCbor() {
    return null;
  }

  /**
   * The UTxO ({@code { [txid, ix] => txOut }} CBOR map) at the queried addresses, or {@code null}
   * for an empty set (an unfunded / no-ledger node holds none). {@code addressSetCbor} is the query
   * argument (a set of addresses) verbatim.
   */
  default byte[] utxoByAddressCbor(byte[] addressSetCbor) {
    return null;
  }

  /** The UTxO at the queried transaction inputs, or {@code null} for an empty set. */
  default byte[] utxoByTxInCbor(byte[] txInSetCbor) {
    return null;
  }

  /**
   * The {@code GetFilteredDelegationsAndRewardAccounts} result ({@code [delegations,
   * rewardAccounts]} CBOR) for the queried stake credentials, or {@code null} to answer
   * <em>empty</em> — i.e. none of them are registered. Empty is correct for a fresh registration
   * (what {@code transaction build} needs); a node that tracks the delegation/reward state can
   * return the real maps.
   */
  default byte[] delegationsAndRewardsCbor(byte[] stakeCredSetCbor) {
    return null;
  }

  /**
   * The {@code GetStakePools} result ({@code set<bytes28>} CBOR) — the registered pool key hashes,
   * or {@code null} for an empty set (an unsynced node / a node not tracking the pool state).
   * Source on a ledger-backed node: {@code LedgerState.registeredPoolIds()}.
   */
  default byte[] stakePoolsCbor() {
    return null;
  }

  /**
   * The {@code GetStakeDelegDeposits} result ({@code map<credential, coin>} CBOR) — the stake
   * deposit per queried registered credential, or {@code null} to answer an <em>empty</em> map
   * (none registered). {@code stakeCredSetCbor} is the query argument (a set of credentials)
   * verbatim. Source on a ledger-backed node: the keyDeposit pparam per {@code
   * LedgerState.isRegistered} credential.
   */
  default byte[] stakeDelegDepositsCbor(byte[] stakeCredSetCbor) {
    return null;
  }

  /**
   * The {@code GetStakePoolParams} result ({@code map<poolId, StakePoolParams>} CBOR) — the full
   * registration parameters of each queried, registered pool, or {@code null} for an empty map
   * (none known / unsynced). {@code poolIdSetCbor} is the query argument (a set of pool ids)
   * verbatim. Source on a ledger-backed node: {@code LedgerState.poolParametersOf} + {@code
   * poolVrfKeyHash}.
   */
  default byte[] poolParamsCbor(byte[] poolIdSetCbor) {
    return null;
  }

  /**
   * The {@code GetPoolState} result — the GetCBOR-wrapped {@code QueryPoolStateResult} (a CBOR byte
   * string holding {@code [registered, future, retiring, deposits]}), or {@code null} for the empty
   * form. {@code maybePoolIdSetCbor} is the inner {@code Maybe(set<poolId>)} filter ({@code null}
   * inside ⇒ all pools) verbatim.
   */
  default byte[] poolStateCbor(byte[] maybePoolIdSetCbor) {
    return null;
  }

  /**
   * The {@code GetStakeSnapshots} result — the GetCBOR-wrapped {@code StakeSnapshots} (a CBOR byte
   * string holding {@code [perPoolMarkSetGo, markTotal, setTotal, goTotal]}), or {@code null} for
   * the empty form. {@code maybePoolIdSetCbor} is the inner {@code Maybe(set<poolId>)} filter
   * verbatim.
   */
  default byte[] stakeSnapshotsCbor(byte[] maybePoolIdSetCbor) {
    return null;
  }

  /**
   * The {@code GetStakeDistribution2} result ({@code PoolDistr = [map<poolId,IndividualPoolStake>,
   * totalActiveStake]} CBOR) for the current epoch, or {@code null} for the empty form (no
   * distribution available / unsynced). Source on a ledger-backed node: {@code
   * LedgerState.poolDistributionForEpoch(currentEpoch)}.
   */
  default byte[] stakeDistributionCbor() {
    return null;
  }
}
