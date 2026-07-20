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
import com.zw3rk.bean.network.mux.MuxChannel;
import com.zw3rk.bean.network.protocols.ProtocolException;
import com.zw3rk.bean.network.protocols.era.Era;
import com.zw3rk.bean.network.protocols.localstatequery.LocalStateQuery;
import com.zw3rk.bean.network.protocols.localstatequery.LocalStateQueryMessage;
import java.util.logging.Logger;

/**
 * Stateful client for the LocalStateQuery mini-protocol (N2C protocol 7). Supports multiple queries
 * per Acquire cycle without sending Done prematurely.
 *
 * <p>Flow: acquire → (query → result → release → re-acquire)* → done
 */
public final class LocalStateQueryClient implements AutoCloseable {

  private static final Logger LOG = Logger.getLogger(LocalStateQueryClient.class.getName());

  private final MuxChannel channel;

  public LocalStateQueryClient(MuxChannel channel) {
    this.channel = channel;
    acquire();
  }

  private void acquire() {
    channel.send(LocalStateQuery.acquireVolatileTip());
    LOG.fine("sent Acquire, waiting for Acquired...");
    LocalStateQueryMessage msg = channel.receive(LocalStateQuery::decode);
    if (!(msg instanceof LocalStateQueryMessage.Acquired)) {
      throw new ProtocolException("expected Acquired, got " + msg);
    }
    LOG.fine("got Acquired");
  }

  /**
   * Send a query and return the raw result bytes. Re-acquires automatically if we were released.
   */
  public byte[] query(byte[] queryCbor) {
    LOG.fine(() -> String.format("sending query (%d bytes)...", queryCbor.length));
    channel.send(LocalStateQuery.query(queryCbor));
    LOG.fine("waiting for result...");
    LocalStateQueryMessage msg = channel.receive(LocalStateQuery::decode);
    LOG.fine(() -> "got " + msg.getClass().getSimpleName());
    if (msg instanceof LocalStateQueryMessage.Failure f) {
      throw new ProtocolException("query failed: " + f.code());
    }
    if (!(msg instanceof LocalStateQueryMessage.Result r)) {
      throw new ProtocolException("expected Result, got " + msg);
    }
    byte[] resultCbor = r.resultCbor();
    LOG.fine(() -> String.format("result %d bytes, releasing...", resultCbor.length));

    channel.send(LocalStateQuery.release());
    // Server does NOT reply to Release (goes back to Idle silently)
    LOG.fine("released, re-acquiring...");
    acquire();
    return resultCbor;
  }

  @Override
  public void close() {
    try {
      channel.send(LocalStateQuery.done());
    } catch (RuntimeException e) {
      // channel may already be closed — ignore
    }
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
