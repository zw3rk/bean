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
import java.util.List;

/**
 * The node surface the CLI commands need — a UTxO query and a tx submit over N2C. The production
 * implementation is {@link BeanNodeSession}; unit tests substitute a fake so command flows (dry-run
 * never submits, braid submits in order, rejection exits 2) are provable without a node.
 */
public interface NodeSession extends AutoCloseable {

  /** The live UTxOs at a raw (Bech32-decoded CIP-0019) address. */
  List<CoinSelector.Utxo> utxosAt(byte[] addressBytes);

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
