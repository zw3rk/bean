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
package com.zw3rk.bean.wallet.node;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.network.protocols.ProtocolException;
import com.zw3rk.bean.network.protocols.era.Era;
import com.zw3rk.bean.network.protocols.n2c.NodeToClientSession;

/**
 * Wallet-specific LocalStateQuery CBOR builders and result mapping.
 *
 * <p>The shared {@link NodeToClientSession} owns the mini-protocol lifecycle. This class retains
 * the wallet's query shapes and maps a typed facade failure to the historical wallet exception.
 */
public final class LocalStateQueryClient {

  private LocalStateQueryClient() {}

  /** Run one wallet query through the owning session and preserve its opaque result bytes. */
  public static byte[] query(NodeToClientSession session, byte[] queryCbor) {
    return switch (session.query(queryCbor)) {
      case NodeToClientSession.QueryResult.Success success -> success.resultCbor();
      case NodeToClientSession.QueryResult.Failure failure ->
          throw new ProtocolException("query failed: " + failure.code());
    };
  }

  // --- Query builders ---

  public static byte[] getChainPointQuery() {
    return new CborWriter().writeArrayHeader(1).writeUInt(3).toByteArray();
  }

  public static byte[] getCurrentPParamsQuery() {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeArrayHeader(2)
        .writeUInt(Era.CONWAY.telescopeIndex()) // QueryIfCurrent era index
        .writeArrayHeader(1)
        .writeUInt(3)
        .toByteArray();
  }

  public static byte[] getUtxoByAddressQuery(byte[] addrSetCbor) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeArrayHeader(2)
        .writeUInt(Era.CONWAY.telescopeIndex()) // QueryIfCurrent era index
        .writeArrayHeader(2)
        .writeUInt(6) // GetUTxOByAddress query tag (not an era index)
        .writeEncoded(addrSetCbor)
        .toByteArray();
  }

  /**
   * {@code GetFilteredDelegationsAndRewardAccounts} (LSQ tag 10 — {@code query
   * stake-address-info}): reward balance + delegated pool for a set of stake credentials. {@code
   * stakeCredSetCbor} is the pre-encoded {@code Set (Credential Staking)} argument (see {@code
   * BeanNodeSession.credentialSetCbor}); the era-versioned decode path this query goes through
   * tolerates a bare (untagged) array, unlike the strict cbor-sets-spec queries (GetStakePoolParams
   * etc.) — {@code node-app}'s {@code StakingLsqQueries.credentialSet} javadoc.
   */
  public static byte[] getDelegationsAndRewardsQuery(byte[] stakeCredSetCbor) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeArrayHeader(2)
        .writeUInt(Era.CONWAY.telescopeIndex()) // QueryIfCurrent era index
        .writeArrayHeader(2)
        .writeUInt(10) // GetFilteredDelegationsAndRewardAccounts query tag
        .writeEncoded(stakeCredSetCbor)
        .toByteArray();
  }
}
