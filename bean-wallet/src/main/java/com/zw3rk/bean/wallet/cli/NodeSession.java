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

import com.zw3rk.bean.wallet.core.CoinSelector;
import com.zw3rk.bean.wallet.core.ProtocolParams;
import com.zw3rk.bean.wallet.core.StakeInfo;
import java.util.List;
import java.util.Optional;

/**
 * The node surface the CLI commands need — a UTxO query, a protocol-parameters query (for
 * auto-fee), and a tx submit over N2C. The production implementation is {@link BeanNodeSession};
 * unit tests substitute a fake so command flows (dry-run never submits, braid submits in order,
 * rejection exits 2) are provable without a node.
 */
public interface NodeSession extends AutoCloseable {

  /** The live UTxOs at a raw (Bech32-decoded CIP-0019) address. */
  List<CoinSelector.Utxo> utxosAt(byte[] addressBytes);

  /**
   * The node's current fee parameters ({@code minFeeA}/{@code minFeeB}), for auto-fee. Empty when
   * unavailable — a query failure (e.g. an older node that doesn't serve {@code GetCurrentPParams})
   * or a malformed reply; callers must not guess a fallback value (a stale/wrong fee is silently
   * rejected on-chain, not caught at build time) and instead require an explicit {@code --fee}.
   */
  Optional<ProtocolParams> protocolParams();

  /**
   * Reward balance + delegation for a set of stake-credential key hashes (28 bytes each), queried
   * in <b>one</b> {@code GetFilteredDelegationsAndRewardAccounts} (LSQ tag 10) round trip. Returns
   * one {@link StakeInfo} per input hash, in the same order; a credential absent from the node's
   * reply (unregistered, undelegated) maps to {@link StakeInfo#UNREGISTERED} rather than an error —
   * callers must not treat that as a query failure.
   */
  List<StakeInfo> stakeInfo(List<byte[]> stakeKeyHashes);

  /** Submit a full signed transaction (Conway 4-element wire form); never throws on reject. */
  SubmitResult submit(byte[] fullTx);

  @Override
  void close();

  /** Accept/reject from LocalTxSubmission; {@code reasonCbor} is empty on accept. */
  record SubmitResult(boolean accepted, byte[] reasonCbor) {
    public SubmitResult {
      reasonCbor = reasonCbor == null ? new byte[0] : reasonCbor.clone();
    }
  }
}
