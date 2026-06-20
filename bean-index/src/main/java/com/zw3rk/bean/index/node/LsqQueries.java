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
package com.zw3rk.bean.index.node;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.network.protocols.era.Era;

/**
 * LocalStateQuery (N2C protocol&nbsp;7) query encoders for the deployed Conway era (ADR-0011,
 * Tier&nbsp;2). A query is wrapped {@code BlockQuery → QueryIfCurrent → era → inner Shelley query}:
 * {@code [0, [0, [eraIndex, [tag]]]]} (no argument) or {@code [0, [0, [eraIndex, [tag, arg]]]]}
 * (one argument). The wrapping is verified against bean's own {@code LocalStateQueryDispatcher} and
 * the proven wallet client; the inner tags are the canonical Shelley/Conway {@code LedgerQuery}
 * wire tags ({@code Ouroboros.Consensus.Shelley.Ledger.Query}).
 *
 * <p>This is the client side of Tier-2: bean-index tracks the UTxO, not the ledger's
 * delegation/reward/stake state, so the reward amounts, live stake distribution, and pool set are
 * filled by querying a node (a stock cardano-node, or a co-located bean serving them).
 */
public final class LsqQueries {

  private LsqQueries() {}

  /** {@code GetCurrentPParams} — the deployed protocol parameters. */
  public static final int GET_CURRENT_PPARAMS = 3;

  /** {@code GetStakeDistribution} — the live stake distribution by pool ({@code PoolDistr}). */
  public static final int GET_STAKE_DISTRIBUTION = 5;

  /** {@code GetUTxOByAddress} — the UTxO at a set of addresses. */
  public static final int GET_UTXO_BY_ADDRESS = 6;

  /** {@code GetFilteredDelegationsAndRewardAccounts} — {@code [delegations, rewardAccounts]}. */
  public static final int GET_FILTERED_DELEGATIONS_AND_REWARDS = 10;

  /** {@code GetUTxOByTxIn} — the UTxO at a set of transaction inputs. */
  public static final int GET_UTXO_BY_TXIN = 15;

  /** {@code GetStakePools} — the set of registered stake-pool ids. */
  public static final int GET_STAKE_POOLS = 16;

  /** A no-argument QueryIfCurrent query: {@code [0, [0, [era, [tag]]]]}. */
  public static byte[] simple(int tag) {
    return wrap(tag).toByteArray();
  }

  /**
   * A QueryIfCurrent query carrying one pre-encoded CBOR argument: {@code [0, [0, [era, [tag,
   * arg]]]]}.
   */
  public static byte[] withArg(int tag, byte[] argCbor) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(0) // BlockQuery
        .writeArrayHeader(2)
        .writeUInt(0) // QueryIfCurrent
        .writeArrayHeader(2)
        .writeUInt(Era.CONWAY.telescopeIndex())
        .writeArrayHeader(2)
        .writeUInt(tag)
        .writeEncoded(argCbor)
        .toByteArray();
  }

  private static CborWriter wrap(int tag) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(0) // BlockQuery
        .writeArrayHeader(2)
        .writeUInt(0) // QueryIfCurrent
        .writeArrayHeader(2)
        .writeUInt(Era.CONWAY.telescopeIndex())
        .writeArrayHeader(1)
        .writeUInt(tag);
  }

  // ---- Named queries -------------------------------------------------------

  public static byte[] currentProtocolParameters() {
    return simple(GET_CURRENT_PPARAMS);
  }

  /** Live stake distribution by pool — Tier-2 stake distribution. */
  public static byte[] stakeDistribution() {
    return simple(GET_STAKE_DISTRIBUTION);
  }

  /** The registered stake-pool id set. */
  public static byte[] stakePools() {
    return simple(GET_STAKE_POOLS);
  }

  /**
   * Delegations + reward balances for a set of stake credentials — Tier-2 reward amounts. {@code
   * stakeCredentialSetCbor} is the CBOR set of credentials ({@code [credType, hash]}).
   */
  public static byte[] delegationsAndRewards(byte[] stakeCredentialSetCbor) {
    return withArg(GET_FILTERED_DELEGATIONS_AND_REWARDS, stakeCredentialSetCbor);
  }

  public static byte[] utxoByTxIn(byte[] txInSetCbor) {
    return withArg(GET_UTXO_BY_TXIN, txInSetCbor);
  }

  public static byte[] utxoByAddress(byte[] addressSetCbor) {
    return withArg(GET_UTXO_BY_ADDRESS, addressSetCbor);
  }
}
