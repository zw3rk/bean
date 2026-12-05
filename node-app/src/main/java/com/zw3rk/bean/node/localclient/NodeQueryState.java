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

import com.zw3rk.bean.ledger.conway.PraosNonces;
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

  /** Protocol parameters in force at the acquired slot when this state keeps history. */
  default byte[] protocolParametersAtSlot(long slot) {
    return protocolParametersCbor();
  }

  /**
   * HC21: this query state answering at an acquired past point from {@code sources} instead of
   * the live state — the same encoders, pinned inputs. {@code null} when this state cannot answer
   * at a past point (a past-point acquire then fails closed).
   */
  default NodeQueryState atPoint(PointSources sources) {
    return null;
  }

  /**
   * HC21: the served protocol parameters (CBOR) that were in force in {@code epoch}, or the
   * current ones when no history is kept.
   */
  default byte[] protocolParametersInEpoch(long epoch) {
    return protocolParametersCbor();
  }

  /** The current chain tip ({@code (slot, hash, blockNo)}), or empty at origin (genesis). */
  default Optional<Tip> tip() {
    return Optional.empty();
  }

  /**
   * Whether the boot is still binding the ledger into this state (ZD82). A ledger-backed query that
   * arrives while it is pending is parked until the bind resolves, not answered from nothing. The
   * default is resolved: nothing to wait for.
   */
  default LedgerBindLatch ledgerBind() {
    return LedgerBindLatch.RESOLVED;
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

  /**
   * As {@link #utxoByAddressCbor(byte[])} for an N2C client that may hang up while the query
   * waits: {@code clientOpen} (cheap, non-blocking; {@code null} = always open) lets the source
   * drop the query without its full UTxO scan once the connection has closed. The default ignores
   * it.
   */
  default byte[] utxoByAddressCbor(
      byte[] addressSetCbor, java.util.function.BooleanSupplier clientOpen) {
    return utxoByAddressCbor(addressSetCbor);
  }

  /** The UTxO at the queried transaction inputs, or {@code null} for an empty set. */
  default byte[] utxoByTxInCbor(byte[] txInSetCbor) {
    return null;
  }

  /**
   * The <em>entire</em> UTxO ({@code GetUTxOWhole}) — bare {@code cardano-cli query utxo} with no
   * {@code --address}/{@code --tx-in} filter — or {@code null} for an empty map. Same map shape as
   * {@link #utxoByAddressCbor}/{@link #utxoByTxInCbor}, streamed in the stock encoding with memory
   * bounded to the reply plus the overlay/volatile window, never a second full in-memory copy of
   * the whole UTxO (WS82; {@code SnapshotUtxoLsm#utxoWholeCbor}). {@code null} by default since
   * dumping the whole UTxO needs a full-enumeration source most {@link NodeQueryState}
   * implementations do not yet expose (upstream flags this query "only suitable for debug/testing"
   * too).
   */
  default byte[] utxoWholeCbor() {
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
   * verbatim. Source on a ledger-backed node: the <b>actual deposit recorded at registration</b>
   * (cardano-ledger {@code lookupDepositDState}) — for a post-snapshot registration the explicit
   * deposit its Conway reg cert carried, and for a pre-snapshot one the deposit decoded from the
   * snapshot's {@code DState} ({@code LedgerState.seedStakeDeposits}); only a deprecated tag-0
   * registration (no deposit field) falls back to the current {@code keyDeposit} pparam.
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
   * The {@code GetStakePoolState} result (query tag 40), a {@code map<poolId,
   * QueryResultStakePoolState>} in the 14-field shape, or {@code null} for the empty map. Served
   * only while the armed generation is at least W42. {@code maybePoolIdSetCbor} is the list-encoded
   * {@code Maybe (Set poolId)} filter, and {@code includeDelegators} is the query's bool.
   *
   * <p>{@code null} means the reader cannot answer from retained state. The dispatcher refuses the
   * query. It does not substitute an empty map. A reader that has read the ledger and found no
   * matching pools returns the empty map itself.
   */
  default byte[] stakePoolStateCbor(byte[] maybePoolIdSetCbor, boolean includeDelegators) {
    return null;
  }

  /**
   * The {@code GetLeiosCommittee} result (query tag 41), {@code [current, StrictMaybe future]}.
   * Served only while the armed generation is at least W42. {@code null} means the reader has not
   * built the committee from the ledger (no snapshots, no governed size). The dispatcher refuses
   * the query. It does not substitute an empty set/mark committee.
   */
  default byte[] leiosCommitteeCbor() {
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
   * As {@link #stakeDistributionCbor()}, with the decoder-version-gated BLS-key field (WS87) each
   * {@code IndividualPoolStake} carries at decoder version ≥ 12 (Dijkstra) — cardano-ledger {@code
   * a8202cd7f3 libs/cardano-ledger-core/src/Cardano/Ledger/State/PoolDistr.hs:89-96}. {@code
   * dijkstra} is the query's own era arm (the caller's {@code QueryIfCurrent} envelope), not a
   * tracked tip era. The default delegates to {@link #stakeDistributionCbor()} (the Conway-only,
   * 3-field form) for an implementation that has not been updated for Dijkstra.
   */
  default byte[] stakeDistributionCbor(boolean dijkstra) {
    return stakeDistributionCbor();
  }

  /**
   * The deprecated {@code GetStakeDistribution} (tag 5) result: the consensus-copy {@code PoolDistr}
   * — a <em>bare</em> {@code map<poolId, [individualPoolStake, individualPoolStakeVrf]>} with no
   * trailing total (ouroboros-consensus {@code 0ce94ef21} {@code Shelley/Ledger/Query/Types.hs:
   * 32-37, :46-52, :63-67}, served for {@code GetStakeDistribution :: ... (PoolDistr
   * (ProtoCrypto proto))} at {@code Shelley/Ledger/Query.hs:164-165}). {@code null} answers the empty legacy form (the bare empty
   * map). The default is {@code null} (a stub / unsynced node answers empty); ledger-backed states
   * override this alongside {@link #stakeDistributionCbor()}.
   */
  default byte[] stakeDistributionLegacyCbor() {
    return null;
  }

  /**
   * The {@code GetPoolDistr2} result (GetCBOR inner tag 36) — the GetCBOR-wrapped {@code
   * QueryResultPoolDistr} (a CBOR byte string holding {@code [map<poolId, IndividualPoolStake>,
   * pdTotalActiveStake]}), or {@code null} for the empty form. {@code maybePoolIdSetCbor} is the
   * inner {@code Maybe(set<poolId>)} filter verbatim ({@code null} inside, or an empty set, ⇒ all
   * pools — upstream's {@code maybe Set.empty id} rule). Like {@link #poolStateCbor(byte[])}, the
   * returned bytes already carry the CBOR-in-CBOR (tag 24) framing.
   *
   * <p>The default is {@code null} (a stub / unsynced node answers the empty distribution);
   * ledger-backed states override this alongside {@link #stakeDistributionCbor()}.
   */
  default byte[] poolDistr2Cbor(byte[] maybePoolIdSetCbor, boolean dijkstra) {
    return null;
  }

  /**
   * The {@code GetPoolDistr} result (GetCBOR inner tag 21) — the GetCBOR-wrapped consensus-copy
   * {@code PoolDistr} (a CBOR byte string holding the bare {@code map<poolId,
   * [individualPoolStake, individualPoolStakeVrf]>}), or {@code null} for the empty form. {@code
   * maybePoolIdSetCbor} is the inner {@code Maybe(set<poolId>)} filter verbatim ({@code null}
   * inside, or an empty set, ⇒ all pools — upstream's {@code maybe Set.empty id} rule). The
   * default is {@code null} (a stub / unsynced node answers the empty distribution); ledger-backed
   * states override this alongside {@link #poolDistr2Cbor(byte[], boolean)}.
   */
  default byte[] poolDistr1Cbor(byte[] maybePoolIdSetCbor) {
    return null;
  }

  /**
   * The {@code GetFilteredVoteDelegatees} result ({@code map<credential, DRep>} CBOR) — the DRep
   * each queried stake credential delegates its voting power to, or {@code null} to answer an
   * <em>empty</em> map. {@code stakeCredSetCbor} is the query argument (a set of credentials)
   * verbatim.
   *
   * <p>The default (a stub / unsynced node) answers the empty map. A chain-following node ({@code
   * SnapshotNodeQueryState}) overrides this by reading the {@code GovernanceTracker}'s {@code
   * VoteDelegationState} (the staker→DRep map it already folds from the Conway vote-delegation
   * certs), domain-restricted to the queried credentials — the real, byte-exact answer.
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
   * <p>The default (a stub / unsynced node) answers the empty sequence. A chain-following node
   * ({@code SnapshotNodeQueryState}) overrides this to serve the <b>verbatim {@code GovActionState}
   * CBOR captured from the bootstrap snapshot's proposals omap</b> (byte-exact — including the
   * {@code gasProposedIn}/{@code gasExpiresAfter} fields), filtered to the proposals still
   * live-tabled by the followed chain (so an enacted/expired one is dropped), <b>then</b> the
   * proposals tabled by followed blocks after the snapshot — re-serialised byte-exactly from the
   * meta the live fold now records ({@code gasProposedIn} = the tabling epoch; {@code
   * gasExpiresAfter} = {@code gasProposedIn + govActionLifetime}; the verbatim {@code
   * gasProposalProcedure}; the live votes split into the three GovActionState vote maps). The reply
   * is therefore the <b>complete</b>, byte-exact set (cardano-ledger {@code proposalsActions =
   * OMap.toStrictSeq}, in insertion order — snapshot proposals first, then post-snapshot ones), not
   * a snapshot-only subset.
   */
  default byte[] proposalsCbor(byte[] govActionIdSetCbor) {
    return null;
  }

  /**
   * The {@code ocertCounters} field of {@code GetCBOR(DebugChainDepState)}'s {@code PraosState} —
   * {@code map<bytes28, uint64>} keyed by the issuer's cold-key hash (cardano-ledger's {@code
   * KeyHash 'BlockIssuer} — the SAME {@code Blake2b-224(issuer cold vkey)} identity {@link
   * com.zw3rk.bean.network.protocols.chainsync.BlockHeader#issuerVkeyHash} already computes)
   * to the highest operational-certificate issue number bean's adopted chain has recorded for that
   * pool, or {@code null} for the empty map (a fresh/unsynced node, or a follow mode that does not
   * yet track this — see {@code SettledNonceCheckpointer}). {@code cardano-cli query
   * kes-period-info} looks its own pool's cold-key hash up in this map to tell a
   * stale/rotated/skipped KES key from a current one.
   */
  default byte[] ocertCountersCbor() {
    return null;
  }

  /**
   * The live Praos nonce state ({@code epoch} / {@code evolving} / {@code candidate} / {@code lab}
   * / {@code lastEpochBlock}) for the SETTLED chain, or {@code null} when no nonce source is bound
   * (a stub, an unsynced node, or a follow mode that does not track this — see {@code
   * SettledNonceCheckpointer}). {@code cardano-cli query leadership-schedule --current} reads the
   * {@code epoch} nonce from {@code GetCBOR(DebugChainDepState)}'s {@code PraosState} to seed the
   * leader-value check, so a {@code null} here (served as {@code NeutralNonce} placeholders) can
   * only answer a schedule against the wrong randomness. Ledger-backed states override this; the
   * follow binds the checkpointer's live fold.
   */
  default PraosNonces chainNonces() {
    return null;
  }

  /**
   * The {@code GetCBOR(DebugEpochState)} result (tag 8, the whole epoch state {@code query
   * leadership-schedule --next} forecasts from), or {@code null} when not servable (a stub, an
   * unsynced node, or a follow mode whose splice inputs are not bound — the dispatcher then
   * refuses fail-closed with the splice's reason). Ledger-backed snapshot states override this;
   * per-session pinned states forward it to the live state.
   */
  default byte[] debugEpochStateCbor(boolean dijkstra) {
    return null;
  }

  /**
   * The streamed {@code GetCBOR(DebugEpochState)} form (R4/B2): write the full {@code [4,
   * [result]]} message bytes (MsgResult plus the QueryIfCurrent-success envelope, framing
   * included) to {@code out} with bounded heap and return true.
   * The default returns false without writing anything (the dispatcher then falls back to {@link
   * #debugEpochStateCbor}); ledger-backed snapshot states override this; per-session pinned
   * states forward it to the live state.
   *
   * @param clientOpen aborts a long scan when the N2C client is gone; null means open
   */
  default boolean debugEpochStateStreamed(
      boolean dijkstra,
      java.io.OutputStream out,
      java.util.function.BooleanSupplier clientOpen) {
    return false;
  }
}
