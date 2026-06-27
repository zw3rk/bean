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

  /**
   * The {@code GetFilteredVoteDelegatees} result ({@code map<credential, DRep>} CBOR) — the DRep
   * each queried stake credential delegates its voting power to, or {@code null} to answer an
   * <em>empty</em> map. {@code stakeCredSetCbor} is the query argument (a set of credentials)
   * verbatim.
   *
   * <p><b>bean's live ledger query source ({@code LedgerState}) does not track per-credential vote
   * delegation</b> — the Conway vote-delegation certs (tags 9–12) are folded for the DRep stake
   * <em>distribution</em> ({@code GovernanceTracker}'s {@code VoteDelegationState}) but that map is
   * not on the query path, and {@code LedgerState} carries no staker→DRep map. So this answers the
   * empty map, which is correct for the common case (most stake credentials have no DRep
   * delegation) and lets {@code cardano-cli query stake-address-info} complete; it is
   * <em>incomplete</em> for a credential that has in fact delegated its vote (flagged for the I6
   * live cross-check). A node that wires the staker→DRep map into the query source can override.
   */
  default byte[] voteDelegateesCbor(byte[] stakeCredSetCbor) {
    return null;
  }

  /**
   * The {@code GetProposals} result ({@code seq<GovActionState>} CBOR) — the live governance
   * proposals (for the gov-action-deposit column), or {@code null} to answer an <em>empty</em>
   * sequence. {@code govActionIdSetCbor} is the query argument (a set of gov-action ids; {@code
   * cardano-cli} sends the empty set = "all") verbatim.
   *
   * <p><b>bean does not expose the full {@code GovActionState} structure on the query path.</b> Its
   * {@code LedgerState} tracks proposal <em>deposits</em> (id → deposit + return account + expiry,
   * for the boundary deposit refund) but not the heavy Conway {@code GovActionState} (procedure +
   * votes + ratification metadata) the wire reply needs. Re-deriving it would be new ledger
   * state-tracking, out of scope here, so this answers the empty sequence — a spec-valid,
   * shape-correct reply that lets {@code cardano-cli query stake-address-info} complete (the cli
   * tolerates an empty proposal set for an address with no proposals); a non-empty answer is left
   * for I6. A node that exposes the gov state can override.
   */
  default byte[] proposalsCbor(byte[] govActionIdSetCbor) {
    return null;
  }
}
