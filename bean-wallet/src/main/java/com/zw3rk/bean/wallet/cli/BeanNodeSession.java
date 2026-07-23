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
package com.zw3rk.bean.wallet.cli;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.network.protocols.era.Era;
import com.zw3rk.bean.network.protocols.n2c.NodeToClientSession;
import com.zw3rk.bean.wallet.core.CoinSelector;
import com.zw3rk.bean.wallet.core.ProtocolParams;
import com.zw3rk.bean.wallet.core.ProtocolParamsParser;
import com.zw3rk.bean.wallet.core.StakeInfo;
import com.zw3rk.bean.wallet.core.StakeInfoParser;
import com.zw3rk.bean.wallet.core.UtxoParser;
import com.zw3rk.bean.wallet.node.LocalStateQueryClient;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * The production {@link NodeSession}: a shared {@link NodeToClientSession} over the node's N2C Unix
 * socket, querying UTxOs via LocalStateQuery and submitting via LocalTxSubmission — exactly the
 * flow the proven {@code PoolRegMain} uses (Conway-shaped genTx; a Dijkstra tip reshapes at
 * admission).
 */
public final class BeanNodeSession implements NodeSession {

  private static final Logger LOG = Logger.getLogger(BeanNodeSession.class.getName());
  private static final HexFormat HEX = HexFormat.of();

  private final NodeToClientSession session;

  private BeanNodeSession(NodeToClientSession session) {
    this.session = session;
  }

  /** Connect and complete the N2C handshake; the magic must match the node's network. */
  public static BeanNodeSession connect(Path socket, long magic) throws IOException {
    return new BeanNodeSession(NodeToClientSession.connect(socket, magic));
  }

  @Override
  public List<CoinSelector.Utxo> utxosAt(byte[] addressBytes) {
    CborWriter set = new CborWriter().writeArrayHeader(1);
    set.writeBytes(addressBytes);
    return UtxoParser.parseUtxos(
        LocalStateQueryClient.query(
            session, LocalStateQueryClient.getUtxoByAddressQuery(set.toByteArray())));
  }

  @Override
  public Optional<ProtocolParams> protocolParams() {
    // Any failure — a protocol-level error (an older node with no GetCurrentPParams support) or a
    // malformed/unparseable reply — degrades to "unavailable" rather than propagating a raw
    // exception, so the CLI's auto-fee path can give one clear message ("pass --fee explicitly")
    // instead of a confusing stack trace for what is, from the wallet's perspective, one condition.
    try {
      byte[] result =
          LocalStateQueryClient.query(session, LocalStateQueryClient.getCurrentPParamsQuery());
      return Optional.of(ProtocolParamsParser.parse(result));
    } catch (RuntimeException e) {
      LOG.log(Level.FINE, "protocol-parameters query unavailable", e);
      return Optional.empty();
    }
  }

  @Override
  public List<StakeInfo> stakeInfo(List<byte[]> stakeKeyHashes) {
    byte[] result =
        LocalStateQueryClient.query(
            session,
            LocalStateQueryClient.getDelegationsAndRewardsQuery(credentialSetCbor(stakeKeyHashes)));
    Map<String, StakeInfo> byHash = StakeInfoParser.parse(result);
    List<StakeInfo> out = new ArrayList<>(stakeKeyHashes.size());
    for (byte[] hash : stakeKeyHashes) {
      out.add(byHash.getOrDefault(HEX.formatHex(hash), StakeInfo.UNREGISTERED));
    }
    return out;
  }

  /**
   * The {@code Set (Credential Staking)} query argument: a bare (untagged) array of {@code [0,
   * hash28]} key-hash credentials, in input order. No {@code 258} set tag and no canonical sort —
   * {@code GetFilteredDelegationsAndRewardAccounts} goes through the era-versioned decode path,
   * which tolerates both (see {@link LocalStateQueryClient#getDelegationsAndRewardsQuery}); this
   * mirrors {@link #utxosAt}'s bare address-set argument rather than reimplementing the stricter
   * cbor-sets-spec encoder node-app's server side uses for other staking queries.
   */
  private static byte[] credentialSetCbor(List<byte[]> stakeKeyHashes) {
    CborWriter w = new CborWriter().writeArrayHeader(stakeKeyHashes.size());
    for (byte[] hash : stakeKeyHashes) {
      w.writeArrayHeader(2).writeUInt(0).writeBytes(hash); // credType 0 = key hash
    }
    return w.toByteArray();
  }

  @Override
  public SubmitResult submit(byte[] fullTx) {
    // Wrap as the era-tagged genTx the N2C submit protocol carries (Conway telescope arm).
    byte[] genTx =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(Era.CONWAY.telescopeIndex())
            .writeEncoded(fullTx)
            .toByteArray();
    return switch (session.submit(genTx)) {
      case NodeToClientSession.SubmissionResult.Accepted accepted ->
          new SubmitResult(true, new byte[0]);
      case NodeToClientSession.SubmissionResult.Rejected rejected ->
          new SubmitResult(false, rejected.reasonCbor());
    };
  }

  @Override
  public void close() {
    session.close();
  }
}
